package dev.ae2lattice.dev;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.Future;

import com.mojang.brigadier.arguments.IntegerArgumentType;

import appeng.api.config.Actionable;
import appeng.api.crafting.PatternDetailsHelper;
import appeng.api.inventories.InternalInventory;
import appeng.api.networking.GridHelper;
import appeng.api.networking.IGridNode;
import appeng.api.networking.IGridNodeListener;
import appeng.api.networking.IManagedGridNode;
import appeng.api.networking.crafting.CalculationStrategy;
import appeng.api.networking.crafting.ICraftingPlan;
import appeng.api.networking.crafting.ICraftingProvider;
import appeng.api.networking.pathing.ChannelMode;
import appeng.api.networking.security.IActionHost;
import appeng.api.networking.security.IActionSource;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.GenericStack;
import appeng.api.stacks.KeyCounter;
import appeng.api.storage.IStorageProvider;
import appeng.api.storage.MEStorage;
import appeng.block.crafting.PatternProviderBlock;
import appeng.block.crafting.PushDirection;
import appeng.blockentity.AEBaseBlockEntity;
import appeng.blockentity.crafting.PatternProviderBlockEntity;
import appeng.blockentity.networking.CableBusBlockEntity;
import appeng.blockentity.storage.ChestBlockEntity;
import appeng.blockentity.storage.DriveBlockEntity;
import appeng.core.AEConfig;
import appeng.core.definitions.AEBlocks;
import appeng.core.definitions.AEItems;
import appeng.helpers.patternprovider.PatternContainer;
import appeng.me.cluster.implementations.CraftingCPUCluster;
import appeng.menu.MenuOpener;
import appeng.menu.locator.MenuLocators;
import appeng.menu.me.crafting.CraftingStatusMenu;
import appeng.parts.AEBasePart;
import dev.ae2lattice.Lattice;
import dev.ae2lattice.server.MachineResolver;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;

/**
 * Developer-only stress rig: builds a real AE2 network with thousands of processing patterns, each pattern provider
 * pushing into a real block below it (chests that a fake "machine" processes, furnaces and GregTech machines that
 * just hold the items), starts one huge crafting job and opens the crafting status screen for the player.
 * Never active for players (see {@link DevMode}).
 */
public final class StressRig {
    public static volatile String status = "idle";
    public static volatile boolean ready;
    public static volatile int expectedSteps;

    private static final boolean CHAOS = DevMode.param("mode", "").equals("chaos");

    /** Bench marker hub=N: three steps per layer get N inputs each. */
    private static final int HUB = DevMode.intParam("hub", 0);

    /** Bench marker slicing=1: the last few providers feed subnets, see {@link #buildSlice}. */
    private static final boolean SLICING = DevMode.intParam("slicing", 0) != 0;

    /** Bench marker quantum=1: jobs run on an AdvancedAE Quantum Computer; 2: only the big one, the small one on AE2's CPU. */
    private static final int QUANTUM = DevMode.intParam("quantum", 0);

    /** Bench marker missing=1 (needs an AE2 that can start such jobs): there are only two of one raw material. */
    private static final boolean MISSING = DevMode.intParam("missing", 0) != 0;
    @org.jetbrains.annotations.Nullable
    private static AEKey shortKey;
    private static long shortStock = 2;

    private static Rig rig;

    /** @param block the provider's block, null for a provider part on a cable */
    private record Slice(String what, Block block, String providerName, String interfaceName, boolean furnace,
            String expected) {}

    private record Pat(List<GenericStack> in, List<GenericStack> out) {}

    private static final class Machine {
        final BlockPos pos;
        final List<Pat> patterns = new ArrayList<>();
        final boolean fake;

        Machine(BlockPos pos, boolean fake) {
            this.pos = pos;
            this.fake = fake;
        }
    }

    private static final class Rig {
        ServerLevel level;
        ServerPlayer player;
        BlockPos origin;
        int steps;
        long qty;
        AEItemKey rootKey;
        Set<AEKey> leaves = new LinkedHashSet<>();
        final List<Machine> machines = new ArrayList<>();
        final List<BlockPos> providers = new ArrayList<>();
        final Map<BlockPos, Slice> slices = new java.util.LinkedHashMap<>();
        BlockPos terminal;
        IManagedGridNode source;
        int stage;
        int wait;
        Future<ICraftingPlan> calc;
        long tick;
        ChannelMode oldChannels;
    }

    @SubscribeEvent
    public static void onRegisterCommands(RegisterCommandsEvent e) {
        e.getDispatcher().register(Commands.literal("latticedev").requires(s -> s.hasPermission(2))
                .then(Commands.literal("stress").then(Commands.argument("steps", IntegerArgumentType.integer(1, 50000))
                        .executes(ctx -> {
                            start(ctx.getSource().getPlayerOrException(), IntegerArgumentType.getInteger(ctx, "steps"));
                            return 1;
                        }))));
    }

    /** Server thread. */
    public static void start(ServerPlayer player, int steps) {
        var r = new Rig();
        r.player = player;
        r.level = player.serverLevel();
        r.steps = steps;
        r.qty = DevMode.intParam("qty", 20000);
        int y = Math.min(r.level.getMaxBuildHeight() - 20, 200);
        r.origin = new BlockPos(player.getBlockX() + 8, y, player.getBlockZ() + 8);
        rig = r;
        ready = false;
        expectedSteps = steps;
        status = "building";
        try {
            build(r);
        } catch (Throwable t) {
            status = "failed: " + t;
            Lattice.LOG.error("Lattice stress rig: build failed", t);
            finish(); // restores AE2's channel mode
            rig = null;
        }
    }

    // ---------------------------------------------------------------------------------------------

    private static void build(Rig r) {
        var level = r.level;
        var rnd = new Random(DevMode.intParam("seed", 42));

        // distinct items: every registered item, in a fixed shuffled order; NBT-tagged paper if we run out
        List<Item> pool = new ArrayList<>();
        for (var it : BuiltInRegistries.ITEM) {
            if (it == Items.AIR) continue;
            try {
                var st = new ItemStack(it);
                if (st.isEmpty() || st.hasTag() || st.getMaxStackSize() < 64) continue;
            } catch (Throwable t) {
                continue;
            }
            pool.add(it);
        }
        pool.sort(Comparator.comparing(i -> BuiltInRegistries.ITEM.getKey(i).toString()));
        Collections.shuffle(pool, rnd);
        int leafCount = Math.max(16, r.steps / 12);
        List<AEItemKey> keys = new ArrayList<>();
        int need = r.steps + leafCount;
        for (int i = 0; i < need; i++) {
            if (i < pool.size()) {
                keys.add(AEItemKey.of(pool.get(i)));
            } else {
                var tag = new CompoundTag();
                tag.putInt("lattice_stress", i);
                var st = new ItemStack(Items.PAPER);
                st.setTag(tag);
                keys.add(AEItemKey.of(st));
            }
        }
        List<AEItemKey> leafKeys = keys.subList(r.steps, need);
        r.leaves.addAll(leafKeys);

        // ranks: 1, 2, 3, 5, 8, ... until all steps are placed
        List<List<Integer>> ranks = new ArrayList<>();
        int placed = 0;
        double size = 1;
        while (placed < r.steps) {
            int n = (int) Math.min(r.steps - placed, Math.max(1, Math.round(size)));
            var list = new ArrayList<Integer>(n);
            for (int i = 0; i < n; i++) list.add(placed + i);
            ranks.add(list);
            placed += n;
            size *= 1.6;
        }
        // inputs: every node of rank r+1 feeds at least one node of rank r, plus some extra links and leaves
        List<List<GenericStack>> inputs = new ArrayList<>();
        for (int i = 0; i < r.steps; i++) inputs.add(new ArrayList<>());
        for (int k = 0; k < ranks.size(); k++) {
            var cur = ranks.get(k);
            var next = k + 1 < ranks.size() ? ranks.get(k + 1) : null;
            if (next != null) {
                for (int child : next) {
                    int parent = cur.get(rnd.nextInt(cur.size()));
                    if (HUB > 0 && k >= 8 && child - next.get(0) < 3 * HUB) parent = cur.get((child - next.get(0)) / HUB);
                    if (CHAOS && k == 8 && child - next.get(0) < 90) parent = cur.get(0); // one step with lots of inputs
                    addInput(inputs.get(parent), keys.get(child), 1 + rnd.nextInt(2));
                }
                for (int parent : cur) {
                    // AE2 plans every shared branch separately, which explodes on huge jobs: no shared steps there
                    int extra = r.steps > 5000 || HUB > 0 ? 0 : rnd.nextInt(3);
                    for (int j = 0; j < extra; j++) {
                        addInput(inputs.get(parent), keys.get(next.get(rnd.nextInt(next.size()))), 1 + rnd.nextInt(2));
                    }
                }
            }
            for (int parent : cur) {
                if (next == null || rnd.nextInt(2) == 0) {
                    int nl = next == null ? 1 + rnd.nextInt(3) : 1;
                    for (int j = 0; j < nl; j++) addInput(inputs.get(parent), leafKeys.get(rnd.nextInt(leafKeys.size())), 1 + rnd.nextInt(3));
                }
            }
        }
        r.rootKey = keys.get(0);
        List<Pat> pats = new ArrayList<>();
        for (int i = 0; i < r.steps; i++) {
            var ins = inputs.get(i);
            if (ins.isEmpty()) addInput(ins, leafKeys.get(rnd.nextInt(leafKeys.size())), 1);
            long outAmt = i == 0 ? 1 : 2 + rnd.nextInt(3);
            pats.add(new Pat(List.copyOf(ins), List.of(new GenericStack(keys.get(i), outAmt))));
        }

        // ---- blocks
        int providers = (r.steps + 8) / 9;
        int width = (int) Math.ceil(Math.sqrt(providers));
        var ox = r.origin.getX();
        var oy = r.origin.getY();
        var oz = r.origin.getZ();
        Block gtMachine = gtBlock();
        BlockState providerState = AEBlocks.PATTERN_PROVIDER.block().defaultBlockState()
                .setValue(PatternProviderBlock.PUSH_DIRECTION, PushDirection.DOWN);
        var slices = SLICING ? slices() : List.<Slice>of();
        for (int p = 0; p < providers; p++) {
            int slice = providers - 1 - p;
            if (p > 0 && slice < slices.size()) {
                var at = new BlockPos(ox + slice * 5, oy, oz - 2);
                buildSlice(r, slices.get(slice), at);
                var m = new Machine(at.below(), false);
                r.machines.add(m);
                r.providers.add(at);
                r.slices.put(at, slices.get(slice));
                if (sliceHost(r, at) instanceof PatternContainer host) {
                    fillPatterns(host.getTerminalPatternInventory(), pats, p, m);
                }
                continue;
            }
            var pos = new BlockPos(ox + p % width, oy, oz + p / width);
            var below = pos.below();
            int kind = rnd.nextInt(10);
            Block machine = kind < 6 || (kind >= 8 && gtMachine == null) ? Blocks.CHEST
                    : kind < 8 ? Blocks.FURNACE : gtMachine;
            level.setBlock(below, machine.defaultBlockState(), 3);
            level.setBlock(pos, providerState, 3);
            var m = new Machine(below, machine == Blocks.CHEST);
            r.machines.add(m);
            r.providers.add(pos);
            if (level.getBlockEntity(pos) instanceof PatternProviderBlockEntity pp) {
                fillPatterns(pp.getLogic().getPatternInv(), pats, p, m);
                pp.getLogic().updatePatterns();
            }
        }
        // power + CPU (3x3x3: 18 x 256k storage, 9 co-processors) + a terminal to open the status screen from
        level.setBlock(new BlockPos(ox - 1, oy, oz), AEBlocks.CREATIVE_ENERGY_CELL.block().defaultBlockState(), 3);
        // CPU 4x4x4: 48 x 256k storage (~12.5M), 16 co-processors
        for (int dx = 0; dx < 4; dx++) for (int dy = 0; dy < 4; dy++) for (int dz = 0; dz < 4; dz++) {
            var b = dy == 1 ? AEBlocks.CRAFTING_ACCELERATOR.block() : AEBlocks.CRAFTING_STORAGE_256K.block();
            level.setBlock(new BlockPos(ox - 5 + dx, oy + dy, oz + dz), b.defaultBlockState(), 3);
        }
        if (CHAOS) for (int dx = 0; dx < 2; dx++) for (int dy = 0; dy < 2; dy++) for (int dz = 0; dz < 2; dz++) {
            level.setBlock(new BlockPos(ox + dx, oy + 1 + dy, oz + dz), AEBlocks.CRAFTING_STORAGE_256K.block().defaultBlockState(), 3);
        }
        if (QUANTUM > 0) command(r, String.format("setblock %d %d %d advanced_ae:quantum_core", ox + 2, oy + 1, oz)); // one core is a complete computer
        r.terminal = new BlockPos(ox - 1, oy, oz + 1);
        command(r, String.format("setblock %d %d %d ae2:cable_bus{cable:{id:\"ae2:fluix_glass_cable\"},up:{id:\"ae2:crafting_terminal\"}}",
                r.terminal.getX(), r.terminal.getY(), r.terminal.getZ()));
        // a glass floor to stand on, next to the rig
        for (int dx = -4; dx <= 4; dx++) for (int dz = -4; dz <= 4; dz++) {
            level.setBlock(new BlockPos(ox - 10 + dx, oy - 1, oz + dz), Blocks.GLASS.defaultBlockState(), 3);
        }
        command(r, "gamemode creative " + r.player.getGameProfile().getName());
        r.player.teleportTo(level, ox - 10 + 0.5, oy, oz + 0.5, -90f, 20f);
        r.oldChannels = AEConfig.instance().getChannelMode();
        AEConfig.instance().setChannelModel(ChannelMode.INFINITE);
        r.stage = 1;
        r.wait = 40;
        status = "built " + r.steps + " patterns on " + providers + " providers; waiting for the grid";
        Lattice.LOG.info("Lattice stress rig: {}", status);
    }

    private static void fillPatterns(InternalInventory inv, List<Pat> pats, int provider, Machine m) {
        for (int s = 0; s < 9; s++) {
            int idx = provider * 9 + s;
            if (idx >= pats.size()) break;
            var pat = pats.get(idx);
            var stack = PatternDetailsHelper.encodeProcessingPattern(
                    pat.in().toArray(new GenericStack[0]), pat.out().toArray(new GenericStack[0]));
            inv.setItemDirect(s, stack);
            m.patterns.add(pat);
        }
    }

    private static List<Slice> slices() {
        var block = AEBlocks.PATTERN_PROVIDER.block();
        var list = new ArrayList<Slice>();
        list.add(new Slice("renamed provider", block, "Slicing", null, false, "Slicing"));
        list.add(new Slice("renamed provider part", null, "Slicing (part)", null, false, "Slicing (part)"));
        list.add(new Slice("renamed interface", block, null, "Slicing (interface)", false, "Slicing (interface)"));
        list.add(new Slice("no names", block, null, null, false, "ME Interface, like in AE2's pattern access terminal"));
        list.add(new Slice("real machine", block, "Not shown", null, true, "Furnace"));
        for (var id : new String[] { "expatternprovider:ex_pattern_provider", "megacells:mega_pattern_provider",
                "advanced_ae:adv_pattern_provider" }) {
            var b = BuiltInRegistries.BLOCK.get(new ResourceLocation(id));
            if (b == Blocks.AIR || !b.defaultBlockState().hasProperty(PatternProviderBlock.PUSH_DIRECTION)) continue;
            list.add(new Slice(id, b, "Slicing " + id, null, false, "Slicing " + id));
        }
        return list;
    }

    /**
     * A provider on the main network pushing down into the ME interface of its own small network: a drive or ME chest
     * and storage buses which only face other cables (or one of them a furnace, then without any storage).
     */
    private static void buildSlice(Rig r, Slice s, BlockPos at) {
        var level = r.level;
        // the main network's cable, up to the rig's first provider
        for (int x = r.origin.getX(); x <= at.getX(); x++) {
            var c = new BlockPos(x, at.getY(), at.getZ() + 1);
            if (level.getBlockState(c).isAir()) cableBus(r, c, "");
        }
        if (s.block() != null) {
            level.setBlock(at, s.block().defaultBlockState()
                    .setValue(PatternProviderBlock.PUSH_DIRECTION, PushDirection.DOWN), 3);
            if (s.providerName() != null && level.getBlockEntity(at) instanceof AEBaseBlockEntity be) be.setName(s.providerName());
        } else {
            cableBus(r, at, ",down:{id:\"ae2:cable_pattern_provider\",customName:'{\"text\":\"" + s.providerName() + "\"}'}");
        }
        level.setBlock(at.below(), AEBlocks.INTERFACE.block().defaultBlockState(), 3);
        if (s.interfaceName() != null && level.getBlockEntity(at.below()) instanceof AEBaseBlockEntity be) be.setName(s.interfaceName());

        var hub = at.below(2);
        var bus = ":{id:\"ae2:storage_bus\"}";
        var energy = AEBlocks.CREATIVE_ENERGY_CELL.block().defaultBlockState();
        cableBus(r, hub.east(), ",west:{id:\"ae2:cable_interface\"}");
        cableBus(r, hub.north(), ",south:{id:\"ae2:cable_interface\"}");
        if (s.furnace()) {
            level.setBlock(hub.below(), Blocks.FURNACE.defaultBlockState(), 3);
            level.setBlock(hub.west(), energy, 3);
            cableBus(r, hub, ",east" + bus + ",north" + bus + ",down" + bus);
            return;
        }
        cableBus(r, hub.west(), ",east:{id:\"ae2:cable_interface\"}");
        var cell = AEItems.ITEM_CELL_256K.stack();
        level.setBlock(hub.below(), (s.block() == null ? AEBlocks.CHEST.block() : AEBlocks.DRIVE.block()).defaultBlockState(), 3);
        if (level.getBlockEntity(hub.below()) instanceof ChestBlockEntity chest) chest.setCell(cell);
        if (level.getBlockEntity(hub.below()) instanceof DriveBlockEntity drive) drive.getInternalInventory().setItemDirect(0, cell);
        level.setBlock(hub.below(2), energy, 3);
        cableBus(r, hub, ",east" + bus + ",north" + bus + ",west" + bus);
    }

    private static void cableBus(Rig r, BlockPos p, String parts) {
        command(r, "setblock " + p.getX() + " " + p.getY() + " " + p.getZ()
                + " ae2:cable_bus{cable:{id:\"ae2:fluix_glass_cable\"}" + parts + "}");
    }

    private static Object sliceHost(Rig r, BlockPos at) {
        var be = r.level.getBlockEntity(at);
        return be instanceof CableBusBlockEntity cb ? cb.getPart(Direction.DOWN) : be;
    }

    /** What the tree will show for each of the slicing=1 providers. */
    private static void logSlices(Rig r) {
        r.slices.forEach((at, s) -> {
            var node = sliceHost(r, at) instanceof IActionHost host ? host.getActionableNode() : null;
            var provider = node == null ? null : node.getService(ICraftingProvider.class);
            if (provider == null) {
                Lattice.LOG.error("Lattice slicing: {} at {}: no provider there", s.what(), at.toShortString());
                return;
            }
            var found = new StringBuilder();
            for (var t : MachineResolver.resolve(provider)) {
                found.append(" [").append(t.name().getString()).append(", icon ")
                        .append(BuiltInRegistries.ITEM.getKey(t.icon().getItem())).append(", at ")
                        .append(t.pos().toShortString()).append(']');
            }
            Lattice.LOG.info("Lattice slicing: {} at {} ->{} (expected: {})", s.what(), at.toShortString(), found, s.expected());
        });
    }

    private static void addInput(List<GenericStack> list, AEKey key, long amount) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).what().equals(key)) {
                list.set(i, new GenericStack(key, list.get(i).amount() + amount));
                return;
            }
        }
        list.add(new GenericStack(key, amount));
    }

    private static Block gtBlock() {
        for (var id : new String[] { "gtceu:lv_macerator", "gtceu:lv_electric_furnace", "gtceu:lv_assembler" }) {
            var b = BuiltInRegistries.BLOCK.get(new ResourceLocation(id));
            if (b != null && b != Blocks.AIR) return b;
        }
        return null;
    }

    private static void command(Rig r, String cmd) {
        var server = r.level.getServer();
        server.getCommands().performPrefixedCommand(server.createCommandSourceStack().withSuppressedOutput(), cmd);
    }

    // ---------------------------------------------------------------------------------------------

    @SubscribeEvent
    public static void onServerTick(TickEvent.ServerTickEvent e) {
        if (e.phase != TickEvent.Phase.END || rig == null) return;
        var r = rig;
        r.tick++;
        try {
            if (r.stage >= 5) processFakeMachines(r);
            if (chaosJob != null && chaosJob.getAsBoolean()) chaosJob = null;
            if (r.wait > 0) {
                r.wait--;
                return;
            }
            switch (r.stage) {
                case 1 -> connectSource(r);
                case 2 -> beginCalc(r);
                case 3 -> pollCalc(r);
                case 4 -> openMenu(r);
                case 5 -> selectCpu(r);
                default -> {}
            }
        } catch (Throwable t) {
            status = "failed: " + t;
            Lattice.LOG.error("Lattice stress rig failed", t);
            finish(); // restores AE2's channel mode
            rig = null;
        }
    }

    private static IGridNode providerNode(Rig r) {
        if (r.level.getBlockEntity(r.providers.get(0)) instanceof PatternProviderBlockEntity pp) {
            return pp.getMainNode().getNode();
        }
        return null;
    }

    private static void connectSource(Rig r) {
        var node = providerNode(r);
        if (node == null || node.getGrid() == null) {
            r.wait = 10;
            return;
        }
        for (var g : appeng.hooks.ticking.TickHandler.instance().getGridList()) g.getPathingService().repath();
        var leaves = r.leaves;
        if (MISSING) for (var k : leaves) shortKey = k;
        MEStorage source = new MEStorage() {
            @Override
            public long extract(AEKey what, long amount, Actionable mode, IActionSource src) {
                if (what.equals(shortKey)) {
                    amount = Math.min(amount, shortStock);
                    if (mode == Actionable.MODULATE) shortStock -= amount;
                }
                return leaves.contains(what) ? amount : 0;
            }

            @Override
            public void getAvailableStacks(KeyCounter out) {
                for (var k : leaves) out.add(k, k.equals(shortKey) ? shortStock : 1L << 40);
            }

            @Override
            public Component getDescription() {
                return Component.literal("Lattice stress source");
            }
        };
        IGridNodeListener<Object> listener = (owner, n) -> {};
        r.source = GridHelper.createManagedNode(new Object(), listener).setInWorldNode(false).setIdlePowerUsage(0)
                .addService(IStorageProvider.class, mounts -> mounts.mount(source));
        r.source.create(r.level, null);
        GridHelper.createConnection(r.source.getNode(), node);
        r.stage = 2;
        r.wait = 60;
        status = "source connected; waiting for patterns";
    }

    private static void beginCalc(Rig r) {
        var node = providerNode(r);
        var cs = node.getGrid().getCraftingService();
        if (!cs.isCraftable(r.rootKey)) {
            r.wait = 20;
            status = "waiting for the root pattern to register";
            return;
        }
        appeng.api.networking.security.IActionHost host = () -> node;
        var source = IActionSource.ofPlayer(r.player, host);
        r.calc = cs.beginCraftingCalculation(r.level, () -> source, r.rootKey, r.qty,
                CalculationStrategy.REPORT_MISSING_ITEMS);
        r.stage = 3;
        status = "calculating the job";
    }

    private static void pollCalc(Rig r) throws Exception {
        if (!r.calc.isDone()) return;
        var plan = r.calc.get();
        if (plan.simulation() && shortKey == null) {
            var missing = new StringBuilder();
            for (var e : plan.missingItems()) missing.append(' ').append(e.getKey()).append('x').append(e.getLongValue());
            status = "failed: plan is missing" + missing;
            Lattice.LOG.error("Lattice stress rig: {}", status);
            finish(); // restores AE2's channel mode
            rig = null;
            return;
        }
        var node = providerNode(r);
        var cs = node.getGrid().getCraftingService();
        appeng.api.networking.security.IActionHost host = () -> node;
        long budget = 48L * 256 * 1024 * 8 / 10;
        if (plan.bytes() > budget && r.qty > 1) {
            // too big for the CPU: scale the request down and plan again
            r.qty = Math.max(1, r.qty * budget / plan.bytes() * 9 / 10);
            Lattice.LOG.info("Lattice stress rig: {} bytes is too big, retrying with {}", plan.bytes(), r.qty);
            r.stage = 2;
            return;
        }
        if (QUANTUM > 0) {
            Lattice.LOG.info("Lattice stress rig: block at the computer's place: {}", r.level.getBlockState(r.origin.offset(2, 1, 0)));
            for (var cpu : cs.getCpus()) Lattice.LOG.info("Lattice stress rig: CPU {} storage {} busy {}", cpu.getClass().getSimpleName(), cpu.getAvailableStorage(), cpu.isBusy());
        }
        var src = IActionSource.ofPlayer(r.player, host);
        var res = QUANTUM > 0 ? submitToQuantum(r, plan, src)
                : shortKey != null ? submitWithMissing(cs, plan, src) : cs.submitJob(plan, null, null, false, src);
        if (!res.successful()) {
            status = "failed: submit " + res.errorCode() + " (" + plan.bytes() + " bytes)";
            Lattice.LOG.error("Lattice stress rig: {}", status);
            finish(); // restores AE2's channel mode
            rig = null;
            return;
        }
        Lattice.LOG.info("Lattice stress rig: job submitted, {} patterns, {} bytes", plan.patternTimes().size(), plan.bytes());
        logSlices(r);
        r.stage = 4;
        r.wait = 10;
        status = "job running";
    }

    private static appeng.api.networking.crafting.ICraftingSubmitResult submitWithMissing(Object service, ICraftingPlan plan, IActionSource src)
            throws Exception {
        for (var m : service.getClass().getMethods()) {
            if (!m.getName().equals("submitJob") || m.getParameterCount() != 6) continue;
            for (var mode : m.getParameterTypes()[5].getEnumConstants()) {
                if (mode.toString().equals("ALLOW_MISSING")) {
                    return (appeng.api.networking.crafting.ICraftingSubmitResult) m.invoke(service, plan, null, null, false, src, mode);
                }
            }
        }
        throw new NoSuchMethodException("this AE2 can't start jobs with items missing");
    }

    /** AE2 would pick any CPU that fits, so jobs go to the Quantum Computer directly, like AdvancedAE's own mixin does. */
    private static appeng.api.networking.crafting.ICraftingSubmitResult submitToQuantum(Rig r, ICraftingPlan plan, IActionSource src)
            throws Exception {
        var be = r.level.getBlockEntity(r.origin.offset(2, 1, 0));
        var computer = be.getClass().getMethod("getCluster").invoke(be);
        for (var m : computer.getClass().getMethods()) {
            if (m.getName().equals("submitJob") && m.getParameterCount() == 4) {
                return (appeng.api.networking.crafting.ICraftingSubmitResult) m.invoke(computer, providerNode(r).getGrid(), plan, src, null);
            }
        }
        throw new NoSuchMethodException("submitJob");
    }
    private static void openMenu(Rig r) {
        if (r.level.getBlockEntity(r.terminal) instanceof CableBusBlockEntity cb
                && cb.getPart(Direction.UP) instanceof AEBasePart part) {
            MenuOpener.open(CraftingStatusMenu.TYPE, r.player, MenuLocators.forPart(part));
        }
        r.stage = 5;
        r.wait = 10;
    }

    @SuppressWarnings("unchecked")
    private static void selectCpu(Rig r) throws Exception {
        if (ready) return;
        if (!(r.player.containerMenu instanceof CraftingStatusMenu sm)) {
            r.stage = 4;
            return;
        }
        var cs = providerNode(r).getGrid().getCraftingService();
        appeng.api.networking.crafting.ICraftingCPU busy = null;
        for (var cpu : cs.getCpus()) if (cpu.isBusy()) busy = cpu;
        if (busy != null) Lattice.LOG.info("Lattice stress rig: the job runs on a {}", busy.getClass().getSimpleName());
        var f = CraftingStatusMenu.class.getDeclaredField("cpuSerialMap");
        f.setAccessible(true);
        var map = (Map<Object, Integer>) f.get(sm);
        Integer serial = busy == null ? null : map.get(busy);
        if (serial == null) {
            r.wait = 5;
            return;
        }
        sm.selectCpu(serial);
        ready = true;
        status = "ready";
        Lattice.LOG.info("Lattice stress rig: ready (cpu serial {})", serial);
    }

    private static Object field(Object o, String name, Object value) throws Exception {
        var f = CraftingCPUCluster.class.getDeclaredField(name);
        f.setAccessible(true);
        var old = f.get(o);
        if (value != null) f.set(o, value);
        return old;
    }

    private static Object realStorage, realAccelerators;

    /** One nasty thing for {@code ChaosBench}. Server thread. */
    public static void chaos(String op) {
        var r = rig;
        if (r == null) return;
        try {
            var small = r.level.getBlockEntity(r.providers.get(0).above()) instanceof appeng.blockentity.crafting.CraftingBlockEntity c
                    ? c.getCluster() : null;
            var big = r.level.getBlockEntity(r.origin.offset(-5, 0, 0)) instanceof appeng.blockentity.crafting.CraftingBlockEntity c
                    ? c.getCluster() : null;
            switch (op) {
                case "names" -> {
                    for (var c : new CraftingCPUCluster[] { small, big }) {
                        field(c, "myName", Component.literal(c == big ? "Transfinite Compute Nexus" : "Omni-Computation Core of Doom"));
                    }
                    realStorage = field(small, "storage", Long.MAX_VALUE);
                    realAccelerators = field(small, "accelerator", Integer.MAX_VALUE);
                }
                case "unnames" -> {
                    field(small, "storage", realStorage);
                    field(small, "accelerator", realAccelerators);
                }
                case "job2" -> {
                    // something a chest-machine makes from raw materials only, so it finishes quickly
                    var node = providerNode(r);
                    var cs = node.getGrid().getCraftingService();
                    appeng.api.networking.security.IActionHost host = () -> node;
                    var src = IActionSource.ofPlayer(r.player, host);
                    for (var m : r.machines) for (var p : m.patterns) {
                        if (!m.fake || !p.in().stream().allMatch(i -> r.leaves.contains(i.what()) && !i.what().equals(shortKey))) continue;
                        var calc = cs.beginCraftingCalculation(r.level, () -> src, p.out().get(0).what(), 40,
                                CalculationStrategy.REPORT_MISSING_ITEMS);
                        chaosJob = () -> {
                            if (!calc.isDone()) return false;
                            try {
                                var res = QUANTUM == 1 ? submitToQuantum(r, calc.get(), src) : cs.submitJob(calc.get(), null, small, false, src);
                                Lattice.LOG.info("Lattice stress rig: small job submitted: {}", res.successful() ? "ok" : res.errorCode());
                            } catch (Exception e) {
                                Lattice.LOG.error("Lattice stress rig: small job failed", e);
                            }
                            return true;
                        };
                        return;
                    }
                }
                case "break" -> {
                    for (int i = 0; i < r.machines.size(); i++) {
                        if (i % 3 == 0) r.level.setBlock(r.machines.get(i).pos, Blocks.AIR.defaultBlockState(), 3);
                        if (i % 7 == 3) r.level.setBlock(r.providers.get(i), Blocks.AIR.defaultBlockState(), 3);
                        if (i % 5 == 1) r.level.setBlock(r.machines.get(i).pos, Blocks.BLAST_FURNACE.defaultBlockState(), 3);
                    }
                }
                case "supply" -> shortStock = 1L << 40;
                case "open" -> openMenu(r);
                case "cancel" -> {
                    for (var cpu : List.copyOf(providerNode(r).getGrid().getCraftingService().getCpus())) if (cpu.isBusy()) cpu.cancelJob();
                }
                default -> throw new IllegalArgumentException(op);
            }
        } catch (Throwable t) {
            Lattice.LOG.error("Lattice stress rig: chaos '{}' failed", op, t);
        }
    }

    private static java.util.function.BooleanSupplier chaosJob;

    /** Chests act as machines: every 40 ticks, whole input sets in a chest become the pattern's outputs. */
    private static void processFakeMachines(Rig r) {
        var node = providerNode(r);
        if (node == null || node.getGrid() == null) return;
        var storage = node.getGrid().getStorageService().getInventory();
        var src = IActionSource.empty();
        for (int i = 0; i < r.machines.size(); i++) {
            var m = r.machines.get(i);
            if (!m.fake || (r.tick + i) % 40 != 0) continue;
            if (!(r.level.getBlockEntity(m.pos) instanceof Container c) || c.isEmpty()) continue;
            Map<AEItemKey, Long> have = new HashMap<>();
            for (int s = 0; s < c.getContainerSize(); s++) {
                var st = c.getItem(s);
                if (!st.isEmpty()) have.merge(AEItemKey.of(st), (long) st.getCount(), Long::sum);
            }
            Map<AEItemKey, Long> use = new HashMap<>();
            for (var p : m.patterns) {
                long sets = Long.MAX_VALUE;
                for (var in : p.in()) {
                    long h = have.getOrDefault((AEItemKey) in.what(), 0L) - use.getOrDefault((AEItemKey) in.what(), 0L);
                    sets = Math.min(sets, h / in.amount());
                }
                if (sets <= 0 || sets == Long.MAX_VALUE) continue;
                for (var in : p.in()) use.merge((AEItemKey) in.what(), in.amount() * sets, Long::sum);
                for (var o : p.out()) storage.insert(o.what(), o.amount() * sets, Actionable.MODULATE, src);
            }
            if (use.isEmpty()) continue;
            for (int s = 0; s < c.getContainerSize() && !use.isEmpty(); s++) {
                var st = c.getItem(s);
                if (st.isEmpty()) continue;
                var k = AEItemKey.of(st);
                Long u = use.get(k);
                if (u == null) continue;
                int take = (int) Math.min(u, st.getCount());
                st.shrink(take);
                c.setItem(s, st.isEmpty() ? ItemStack.EMPTY : st);
                if (u - take <= 0) use.remove(k);
                else use.put(k, u - take);
            }
            c.setChanged();
        }
    }

    /** Called when the bench is done: put AE2's channel mode back. */
    public static void finish() {
        var r = rig;
        if (r != null && r.oldChannels != null) {
            AEConfig.instance().setChannelModel(r.oldChannels);
            AEConfig.instance().save();
        }
    }

    private StressRig() {}
}
