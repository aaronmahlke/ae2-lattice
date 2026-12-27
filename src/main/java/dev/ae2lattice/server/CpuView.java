package dev.ae2lattice.server;

import java.util.Map;
import java.util.Set;

import org.jetbrains.annotations.Nullable;

import appeng.api.crafting.IPatternDetails;
import appeng.api.networking.IGrid;
import appeng.api.networking.crafting.ICraftingCPU;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.GenericStack;
import appeng.api.stacks.KeyCounter;
import appeng.crafting.inv.ListCraftingInventory;
import net.minecraft.world.level.Level;

/**
 * Read-only view of a crafting CPU. AE2's own CPUs and AdvancedAE's Quantum Computers do the same things with
 * unrelated classes; this is what the tree needs from either. Cheap to create, only calls straight through.
 */
public interface CpuView {
    /** The CPU itself, for comparing: two views of one CPU are different objects. */
    ICraftingCPU cpu();

    /** What is still there when the job is over: the CPU, or the Quantum Computer (it has one CPU per job). */
    Object computer();

    @Nullable
    IGrid grid();

    @Nullable
    Level level();

    /** The running job; everything below may only be used while there is one. */
    @Nullable
    Object job();

    /** Values are only good for {@link #runs}. */
    Map<IPatternDetails, ?> tasks();

    long runs(Object task);

    GenericStack finalOutput();

    long remainingAmount();

    long elapsedNanos();

    long startItems();

    long remainingItems();

    /** What the CPU holds. */
    ListCraftingInventory inventory();

    /** What the CPU expects back from machines. */
    ListCraftingInventory waitingList();

    long stored(AEKey key);

    long waitingFor(AEKey key);

    /** What the job was started without and still waits for. */
    default long missing(AEKey key) {
        return 0;
    }

    /** Slow (walks every task); only for checking our own numbers. */
    long pendingOutputs(AEKey key);

    void allWaitingFor(Set<AEKey> out);

    /** Slow (copies the whole job). */
    void allItems(KeyCounter out);
}
