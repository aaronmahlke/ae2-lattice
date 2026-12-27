package dev.ae2lattice.advancedae;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jetbrains.annotations.Nullable;

import appeng.api.crafting.IPatternDetails;
import appeng.api.networking.IGrid;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.GenericStack;
import appeng.api.stacks.KeyCounter;
import appeng.crafting.inv.ListCraftingInventory;
import appeng.me.service.CraftingService;
import appeng.menu.me.crafting.CraftingCPUMenu;
import dev.ae2lattice.advancedae.mixin.AdvCraftingCPUAccessor;
import dev.ae2lattice.advancedae.mixin.AdvCraftingCPUClusterAccessor;
import dev.ae2lattice.advancedae.mixin.AdvCraftingCPULogicAccessor;
import dev.ae2lattice.advancedae.mixin.AdvExecutingCraftingJobAccessor;
import dev.ae2lattice.advancedae.mixin.AdvTaskProgressAccessor;
import dev.ae2lattice.server.CpuView;
import net.minecraft.world.level.Level;
import net.pedroksl.advanced_ae.common.cluster.AdvCraftingCPU;
import net.pedroksl.advanced_ae.common.cluster.AdvCraftingCPUCluster;
import net.pedroksl.advanced_ae.common.logic.AdvCraftingCPULogic;
import net.pedroksl.advanced_ae.common.logic.ExecutingCraftingJob;

/**
 * A CPU of AdvancedAE's Quantum Computer. Its logic is a copy of AE2's, including its own ExecutingCraftingJob.
 * Uses AdvancedAE's classes directly, so only {@link AdvancedAe} may touch this, and only if the mod is there.
 */
record QuantumCpu(AdvCraftingCPU cpu) implements CpuView {
    // Fields AdvancedAE's mixins add to AE2's classes: no accessor mixin can count on those, so look them up once.
    private static final MethodHandle SELECTED = getter(CraftingCPUMenu.class, "advancedAE$advCpu", AdvCraftingCPU.class);
    private static final MethodHandle CLUSTERS = getter(CraftingService.class, "advancedAE$advCraftingCPUClusters", Set.class);

    private static MethodHandle getter(Class<?> owner, String name, Class<?> type) {
        try {
            var f = owner.getDeclaredField(name);
            f.setAccessible(true);
            return MethodHandles.lookup().unreflectGetter(f).asType(MethodType.methodType(type, owner));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Fails if something is missing or a mixin wasn't applied. */
    static void check() {
        if (SELECTED == null || CLUSTERS == null
                || !AdvCraftingCPULogicAccessor.class.isAssignableFrom(AdvCraftingCPULogic.class)
                || !AdvCraftingCPUAccessor.class.isAssignableFrom(AdvCraftingCPU.class)
                || !AdvCraftingCPUClusterAccessor.class.isAssignableFrom(AdvCraftingCPUCluster.class)
                || !AdvExecutingCraftingJobAccessor.class.isAssignableFrom(ExecutingCraftingJob.class)) {
            throw new IllegalStateException("mixins not applied");
        }
    }

    @Nullable
    static CpuView selected(CraftingCPUMenu menu) {
        AdvCraftingCPU cpu;
        try {
            cpu = (AdvCraftingCPU) SELECTED.invokeExact(menu);
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        }
        return cpu == null ? null : new QuantumCpu(cpu);
    }

    /**
     * Same order as AdvancedAE's insertIntoCpus. Reads the map instead of calling getActiveCPUs(), because that
     * also starts removing CPUs whose job is done, and we only watch.
     */
    static List<CpuView> all(CraftingService service) {
        Set<?> clusters;
        try {
            clusters = (Set<?>) (Set) CLUSTERS.invokeExact(service);
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        }
        var out = new ArrayList<CpuView>();
        for (var c : clusters) {
            if (c == null) continue;
            for (var cpu : ((AdvCraftingCPUClusterAccessor) c).ae2lattice$getActiveCpus().values()) {
                if (cpu.craftingLogic.hasJob()) out.add(new QuantumCpu(cpu));
            }
        }
        return out;
    }

    @Override
    public Object computer() {
        return ((AdvCraftingCPUAccessor) cpu).ae2lattice$getCluster();
    }

    @Override
    public IGrid grid() {
        return cpu.getGrid();
    }

    @Override
    public Level level() {
        return cpu.getLevel();
    }

    @Override
    public ExecutingCraftingJob job() {
        return ((AdvCraftingCPULogicAccessor) cpu.craftingLogic).ae2lattice$getJob();
    }

    private AdvExecutingCraftingJobAccessor access() {
        return (AdvExecutingCraftingJobAccessor) job();
    }

    @Override
    public Map<IPatternDetails, ?> tasks() {
        return access().ae2lattice$getTasks();
    }

    @Override
    public long runs(Object task) {
        return ((AdvTaskProgressAccessor) task).ae2lattice$getValue();
    }

    @Override
    public GenericStack finalOutput() {
        return access().ae2lattice$getFinalOutput();
    }

    @Override
    public long remainingAmount() {
        return access().ae2lattice$getRemainingAmount();
    }

    @Override
    public long elapsedNanos() {
        return cpu.craftingLogic.getElapsedTimeTracker().getElapsedTime();
    }

    @Override
    public long startItems() {
        return cpu.craftingLogic.getElapsedTimeTracker().getStartItemCount();
    }

    @Override
    public long remainingItems() {
        return cpu.craftingLogic.getElapsedTimeTracker().getRemainingItemCount();
    }

    @Override
    public ListCraftingInventory inventory() {
        return cpu.craftingLogic.getInventory();
    }

    @Override
    public ListCraftingInventory waitingList() {
        return access().ae2lattice$getWaitingFor();
    }

    @Override
    public long stored(AEKey key) {
        return cpu.craftingLogic.getStored(key);
    }

    @Override
    public long waitingFor(AEKey key) {
        return cpu.craftingLogic.getWaitingFor(key);
    }

    @Override
    public long pendingOutputs(AEKey key) {
        return cpu.craftingLogic.getPendingOutputs(key);
    }

    @Override
    public void allWaitingFor(Set<AEKey> out) {
        cpu.craftingLogic.getAllWaitingFor(out);
    }

    @Override
    public void allItems(KeyCounter out) {
        cpu.craftingLogic.getAllItems(out);
    }
}
