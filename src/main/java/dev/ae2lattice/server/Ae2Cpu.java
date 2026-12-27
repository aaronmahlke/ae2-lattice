package dev.ae2lattice.server;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Map;
import java.util.Set;

import org.jetbrains.annotations.Nullable;

import appeng.api.crafting.IPatternDetails;
import appeng.api.networking.IGrid;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.GenericStack;
import appeng.api.stacks.KeyCounter;
import appeng.crafting.execution.CraftingCpuLogic;
import appeng.crafting.execution.ExecutingCraftingJob;
import appeng.crafting.inv.ListCraftingInventory;
import appeng.me.cluster.implementations.CraftingCPUCluster;
import dev.ae2lattice.mixin.CraftingCpuLogicAccessor;
import dev.ae2lattice.mixin.ExecutingCraftingJobAccessor;
import dev.ae2lattice.mixin.TaskProgressAccessor;
import net.minecraft.world.level.Level;

/** AE2's own crafting CPUs. */
record Ae2Cpu(CraftingCPUCluster cpu) implements CpuView {
    /** {@code long getPendingExternalInput(AEKey)}, only in AE2 forks that can start a job with items missing (uelm). */
    @Nullable
    private static final MethodHandle MISSING = findMissing();

    @Nullable
    private static MethodHandle findMissing() {
        try {
            return MethodHandles.publicLookup().findVirtual(CraftingCpuLogic.class, "getPendingExternalInput",
                    MethodType.methodType(long.class, AEKey.class));
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    @Override
    public long missing(AEKey key) {
        if (MISSING == null) return 0;
        try {
            return (long) MISSING.invokeExact(cpu.craftingLogic, key);
        } catch (Throwable t) {
            return 0;
        }
    }

    @Override
    public Object computer() {
        return cpu;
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
        return ((CraftingCpuLogicAccessor) (Object) cpu.craftingLogic).ae2lattice$getJob();
    }

    private ExecutingCraftingJobAccessor access() {
        return (ExecutingCraftingJobAccessor) (Object) job();
    }

    @Override
    public Map<IPatternDetails, ?> tasks() {
        return access().ae2lattice$getTasks();
    }

    @Override
    public long runs(Object task) {
        return ((TaskProgressAccessor) task).ae2lattice$getValue();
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
