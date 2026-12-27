package dev.ae2lattice.server;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.jetbrains.annotations.Nullable;

import appeng.api.networking.crafting.ICraftingProvider;
import appeng.api.parts.IPart;
import appeng.api.parts.IPartHost;
import appeng.core.definitions.AEBlocks;
import appeng.helpers.patternprovider.PatternContainer;
import appeng.helpers.patternprovider.PatternProviderLogic;
import appeng.helpers.patternprovider.PatternProviderLogicHost;
import dev.ae2lattice.mixin.PatternProviderLogicAccessor;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraftforge.common.capabilities.ForgeCapabilities;

/**
 * Figures out which block in the world a crafting provider is actually feeding.
 * Read-only: only looks at block states, block entities and capabilities.
 */
public final class MachineResolver {

    public record Target(BlockPos pos, ResourceKey<Level> dim, ItemStack icon, Component name) {}

    private record Resolved(List<Target> targets, long tick) {}

    private static final Map<ICraftingProvider, Resolved> RESOLVED = new java.util.WeakHashMap<>();

    /** For pushes, which happen many times per tick on big jobs: looks at the world again at most every 5 seconds. */
    static List<Target> resolveCached(ICraftingProvider provider, long now) {
        var r = RESOLVED.get(provider);
        if (r == null || now - r.tick > 100) {
            var targets = resolve(provider);
            // same result as before: keep the same list, so steps know nothing changed
            RESOLVED.put(provider, r = new Resolved(r != null && sameMachines(r.targets, targets) ? r.targets : targets, now));
        }
        return r.targets;
    }

    private static boolean sameMachines(List<Target> a, List<Target> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            var x = a.get(i);
            var y = b.get(i);
            if (!x.pos().equals(y.pos()) || x.dim() != y.dim() || !x.name().equals(y.name())
                    || !ItemStack.matches(x.icon(), y.icon())) return false;
        }
        return true;
    }

    static void clearCache() {
        RESOLVED.clear();
    }

    public static List<Target> resolve(ICraftingProvider provider) {
        var out = new ArrayList<Target>(2);
        try {
            Object host = hostOf(provider);
            if (host != null) {
                var ae2 = host instanceof PatternProviderLogicHost h ? h : null;
                Object hostBe = ae2 != null ? ae2.getBlockEntity() : invoke(host, "getBlockEntity");
                Object hostSides = ae2 != null ? ae2.getTargets() : invoke(host, "getTargets");
                if (!(hostBe instanceof BlockEntity be) || be.getLevel() == null || !(hostSides instanceof Collection<?> sides)) return out;
                Level level = be.getLevel();
                BlockPos pos = be.getBlockPos();
                var grid = ((PatternContainer) host).getGrid();
                Component ifaceName = null;
                for (Object o : sides) {
                    if (!(o instanceof Direction dir)) continue;
                    BlockPos adj = pos.relative(dir);
                    if (!level.isLoaded(adj)) continue;
                    BlockEntity abe = level.getBlockEntity(adj);
                    if (abe == null) continue;
                    var side = dir.getOpposite();
                    // provider -> ME interface of a subnet -> storage bus(es) -> the real machine
                    var iface = interfaceAt(abe, side);
                    if (iface != null) {
                        var name = customName(iface); // e.g. renamed in an anvil: "Kanthal EBF"
                        if (ifaceName == null) ifaceName = name;
                        out.addAll(throughSubnet(level, iface, name, grid));
                    }
                    if (NetworkBlocks.isNetworkBlock(abe)) continue; // cables, interfaces, ... aren't machines
                    boolean accepts = abe.getCapability(ForgeCapabilities.ITEM_HANDLER, side).isPresent()
                            || abe.getCapability(ForgeCapabilities.FLUID_HANDLER, side).isPresent();
                    if (!accepts) continue;
                    out.add(describe(level, followMultiblock(abe).orElse(adj)));
                }
                if (out.isEmpty()) out.add(describeProvider(host, be, ifaceName)); // no machine: the provider itself
            } else {
                // Non-AE2 providers, e.g. GregTech's ME Pattern Buffer (a multiblock part).
                var lvl = invoke(provider, "getLevel");
                var p = invoke(provider, "getPos");
                if (lvl instanceof Level level && p instanceof BlockPos pos) {
                    var ctrl = controllerOf(provider);
                    out.add(describe(level, ctrl != null ? ctrl : pos));
                }
            }
        } catch (Throwable ignored) {
            // never let observation break crafting
        }
        return out;
    }

    private static final Map<Class<?>, Optional<Field>> HOST_FIELDS = new ConcurrentHashMap<>();

    /**
     * The block entity or cable part a pattern provider belongs to; null for other kinds of providers. ExtendedAE,
     * MEGA Cells etc. use AE2's own provider logic. AdvancedAE has a copy of it, which keeps its host in a field of
     * the same name.
     */
    @Nullable
    private static Object hostOf(ICraftingProvider provider) {
        if (provider instanceof PatternProviderLogic ppl) return ((PatternProviderLogicAccessor) (Object) ppl).ae2lattice$getHost();
        var field = HOST_FIELDS.computeIfAbsent(provider.getClass(), k -> {
            for (Class<?> c = k; c != null && c != Object.class; c = c.getSuperclass()) {
                try {
                    var f = c.getDeclaredField("host");
                    f.setAccessible(true);
                    return Optional.of(f);
                } catch (Throwable ignored) {
                    // not in this class
                }
            }
            return Optional.empty();
        });
        if (field.isEmpty()) return null;
        try {
            return field.get().get(provider) instanceof PatternContainer host ? host : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** The ME interface (block, or part on the side facing the provider) next to a provider, if there is one. */
    @Nullable
    private static Object interfaceAt(BlockEntity adjacent, Direction faceTowardProvider) {
        Object candidate = adjacent;
        if (adjacent instanceof IPartHost ph) candidate = ph.getPart(faceTowardProvider);
        return candidate instanceof appeng.helpers.InterfaceLogicHost ? candidate : null;
    }

    /** Looking at more storage buses than this per provider isn't worth it. */
    private static final int MAX_BUSES = 256;

    /**
     * Subnet setups: the provider feeds an ME interface on a separate network, whose storage buses face the actual
     * machine (e.g. an EBF's input bus + fluid hatch). Follow that, read-only, to the blocks those buses face.
     * Buses facing more network (cables, interfaces, ...) or nothing don't lead to a machine and are left out.
     */
    private static List<Target> throughSubnet(Level level, Object iface, @Nullable Component ifaceName,
            @Nullable appeng.api.networking.IGrid providerGrid) {
        if (!(iface instanceof appeng.api.networking.security.IActionHost ah)) return List.of();
        var node = ah.getActionableNode();
        var grid = node == null ? null : node.getGrid();
        if (grid == null || grid == providerGrid) return List.of(); // same network: not a subnet setup
        var res = new java.util.LinkedHashMap<BlockPos, Target>();
        int looked = 0;
        search:
        for (var cls : grid.getMachineClasses()) {
            if (!appeng.parts.storagebus.StorageBusPart.class.isAssignableFrom(cls)) continue;
            for (var n : grid.getMachineNodes(cls)) {
                if (res.size() >= 8 || ++looked > MAX_BUSES) break search;
                if (!(n.getOwner() instanceof appeng.parts.storagebus.StorageBusPart bus)) continue;
                var busBe = bus.getBlockEntity();
                if (busBe == null || bus.getSide() == null) continue;
                BlockPos tpos = busBe.getBlockPos().relative(bus.getSide());
                if (!level.isLoaded(tpos)) continue;
                var tbe = level.getBlockEntity(tpos);
                if (tbe == null || NetworkBlocks.isNetworkBlock(tbe)) continue;
                BlockPos fin = followMultiblock(tbe).orElse(tpos);
                res.computeIfAbsent(fin.immutable(), p -> {
                    var t = describe(level, p);
                    return ifaceName != null ? new Target(t.pos(), t.dim(), t.icon(), ifaceName) : t;
                });
            }
        }
        return new ArrayList<>(res.values());
    }

    /**
     * The provider itself, for when there's no machine to show. Its name: given by the player, then the ME
     * interface's, then what AE2's pattern access terminal calls it, then the name of the block or part.
     */
    private static Target describeProvider(Object host, BlockEntity be, @Nullable Component ifaceName) {
        var level = be.getLevel();
        // a part's block is just "AE2 Cable and/or Bus"
        var self = host instanceof IPart part ? partTarget(level, be.getBlockPos(), part) : describe(level, be.getBlockPos());
        var custom = customName(host);
        if (custom == null) custom = ifaceName;
        if (custom != null) return new Target(self.pos(), self.dim(), self.icon(), custom);
        try {
            var group = ((PatternContainer) host).getTerminalGroup();
            if (group != null && group.icon() != null && group.name() != null) {
                var icon = group.icon().toStack();
                if (!icon.isEmpty() && !AEBlocks.CABLE_BUS.isSameAs(icon)) {
                    return new Target(self.pos(), self.dim(), icon, group.name());
                }
            }
        } catch (Throwable ignored) {
            // another mod's group: the provider's own name will do
        }
        return self;
    }

    private static Target partTarget(Level level, BlockPos pos, IPart part) {
        var icon = new ItemStack(part.getPartItem());
        return new Target(pos.immutable(), level.dimension(), icon, icon.getHoverName());
    }

    private static Target describe(Level level, BlockPos pos) {
        var state = level.getBlockState(pos);
        ItemStack icon;
        try {
            icon = state.getBlock().getCloneItemStack(level, pos, state);
        } catch (Throwable t) {
            icon = ItemStack.EMPTY;
        }
        if (icon.isEmpty()) icon = new ItemStack(state.getBlock());
        Component name = icon.isEmpty() ? state.getBlock().getName() : icon.getHoverName();
        // a custom (anvil) name on the block wins
        var custom = customName(level.getBlockEntity(pos));
        if (custom != null) name = custom;
        return new Target(pos.immutable(), level.dimension(), icon.copyWithCount(1), name);
    }

    /** Custom name given in an anvil (blocks, AE2 parts, GregTech machines), if any. */
    @Nullable
    private static Component customName(@Nullable Object o) {
        if (o == null) return null;
        if (o instanceof net.minecraft.world.Nameable n && n.hasCustomName()) return n.getCustomName();
        // AE2 parts / GT machines expose it without implementing Nameable
        if (invoke(o, "hasCustomName") instanceof Boolean b && b && invoke(o, "getCustomName") instanceof Component c) return c;
        var mm = invoke(o, "getMetaMachine");
        if (mm != null && invoke(mm, "hasCustomName") instanceof Boolean b2 && b2
                && invoke(mm, "getCustomName") instanceof Component c2) return c2;
        return null;
    }

    /** GregTech: if this block is a multiblock part, return the controller's position. */
    private static Optional<BlockPos> followMultiblock(BlockEntity be) {
        var mm = invoke(be, "getMetaMachine");
        if (mm == null) return Optional.empty();
        return Optional.ofNullable(controllerOf(mm));
    }

    @Nullable
    private static BlockPos controllerOf(Object machine) {
        var ctrls = invoke(machine, "getControllers");
        if (ctrls instanceof Collection<?> c && !c.isEmpty()) {
            Object ctrl = c.iterator().next();
            Object self = invoke(ctrl, "self");
            Object p = invoke(self != null ? self : ctrl, "getPos");
            if (p instanceof BlockPos bp) return bp;
        }
        return null;
    }

    private static final Map<String, Optional<Method>> METHODS = new ConcurrentHashMap<>();

    @Nullable
    private static Object invoke(@Nullable Object target, String name) {
        if (target == null) return null;
        var cls = target.getClass();
        var m = METHODS.computeIfAbsent(cls.getName() + "#" + name, k -> {
            try {
                return Optional.of(cls.getMethod(name));
            } catch (Throwable t) {
                return Optional.empty();
            }
        });
        if (m.isEmpty()) return null;
        try {
            return m.get().invoke(target);
        } catch (Throwable t) {
            return null;
        }
    }

    private MachineResolver() {}
}
