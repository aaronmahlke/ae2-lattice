package dev.ae2lattice.server;

import java.util.Map;
import java.util.WeakHashMap;

import org.jetbrains.annotations.Nullable;

import appeng.api.crafting.IPatternDetails;
import appeng.api.networking.crafting.ICraftingProvider;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.GenericStack;
import appeng.me.cluster.implementations.CraftingCPUCluster;
import dev.ae2lattice.mixin.CraftingCpuLogicAccessor;
import dev.ae2lattice.mixin.ExecutingCraftingJobAccessor;
import dev.ae2lattice.mixin.TaskProgressAccessor;

/** Entry point for the mixin hooks. Server thread only. */
public final class LatticeTracker {
    /** By CPU: AE2's CraftingCPUCluster or AdvancedAE's AdvCraftingCPU. */
    private static final Map<Object, JobTrack> TRACKS = new WeakHashMap<>();

    @Nullable
    public static JobTrack get(CraftingCPUCluster cpu) {
        return get(cpu, ((CraftingCpuLogicAccessor) (Object) cpu.craftingLogic).ae2lattice$getJob());
    }

    @Nullable
    static JobTrack get(Object cpu, @Nullable Object job) {
        if (job == null) {
            TRACKS.remove(cpu);
            return null;
        }
        var jt = TRACKS.get(cpu);
        if (jt == null || jt.job.get() != job) {
            jt = new JobTrack(job);
            TRACKS.put(cpu, jt);
        }
        return jt;
    }

    /** AE2 just accepted a new job and hasn't handed out anything yet: the only moment its total runs are known. */
    public static void onSubmit(CraftingCPUCluster cpu) {
        var jt = get(cpu);
        var job = jt == null ? null : (ExecutingCraftingJobAccessor) (Object) jt.job.get();
        if (job == null) return;
        for (var e : job.ae2lattice$getTasks().entrySet()) {
            jt.total(e.getKey(), ((TaskProgressAccessor) e.getValue()).ae2lattice$getValue());
        }
    }

    public static void onPush(CraftingCPUCluster cpu, IPatternDetails details, ICraftingProvider provider) {
        var jt = get(cpu);
        if (jt != null) jt.onPush(details, provider);
    }

    public static void onReturn(CraftingCPUCluster cpu, AEKey what, long amount) {
        var jt = get(cpu);
        if (jt != null) jt.onReturn(what, amount);
    }

    // ---- the same for CPUs that aren't AE2's

    public static <T> void submitted(Object cpu, Object job, Map<IPatternDetails, T> tasks, java.util.function.ToLongFunction<T> runs) {
        var jt = get(cpu, job);
        if (jt == null) return;
        for (var e : tasks.entrySet()) jt.total(e.getKey(), runs.applyAsLong(e.getValue()));
    }

    public static void pushed(Object cpu, Object job, IPatternDetails details, ICraftingProvider provider) {
        var jt = get(cpu, job);
        if (jt != null) jt.onPush(details, provider);
    }

    public static void returned(Object cpu, Object job, AEKey what, long amount) {
        var jt = get(cpu, job);
        if (jt != null) jt.onReturn(what, amount);
    }

    /**
     * @param computer what the CPU belongs to. A Quantum Computer's CPU is gone after its job, so the result is
     *                 also remembered for the computer: its "free space" entry in the CPU list then shows it.
     */
    public static void finished(Object cpu, Object computer, boolean success, @Nullable GenericStack output,
            long remaining, long elapsedNanos) {
        var fin = result(cpu, success, output, remaining, elapsedNanos);
        if (fin == null) return;
        FINISHED.put(cpu, fin);
        FINISHED.put(computer, fin);
    }

    /** What the last job on a CPU ended with, as reported by AE2 at the moment it finished. */
    public record Finished(long id, boolean success, GenericStack output, long remaining, long elapsedNanos,
            long tick, int steps, java.util.List<dev.ae2lattice.net.SnapshotData.UsedMachine> machines) {}

    /** By CPU or Quantum Computer. */
    private static final Map<Object, Finished> FINISHED = new WeakHashMap<>();

    public static void onFinish(CraftingCPUCluster cpu, boolean success, @Nullable GenericStack output,
            long remaining, long elapsedNanos) {
        var fin = result(cpu, success, output, remaining, elapsedNanos);
        if (fin != null) FINISHED.put(cpu, fin);
    }

    @Nullable
    private static Finished result(Object cpu, boolean success, @Nullable GenericStack output, long remaining,
            long elapsedNanos) {
        if (output == null) return null;
        int steps = 0;
        var machines = new java.util.LinkedHashMap<String, dev.ae2lattice.net.SnapshotData.UsedMachine>();
        var jt = TRACKS.get(cpu);
        if (jt != null) {
            steps = jt.patterns.size();
            for (var pt : jt.patterns.values()) for (var m : pt.machines.values()) {
                if (!m.used || machines.size() >= 12) continue;
                machines.putIfAbsent(m.dim.location() + "@" + m.pos.asLong(),
                        new dev.ae2lattice.net.SnapshotData.UsedMachine(m.icon, m.name, m.pos, m.dim.location()));
            }
        }
        return new Finished(java.util.concurrent.ThreadLocalRandom.current().nextLong(), success, output,
                remaining, elapsedNanos, ServerHooks.tick(), steps, java.util.List.copyOf(machines.values()));
    }

    @Nullable
    static Finished lastFinished(CpuView cpu) {
        var fin = FINISHED.get(cpu.cpu());
        return fin != null ? fin : FINISHED.get(cpu.computer());
    }

    static void clear() {
        TRACKS.clear();
        FINISHED.clear();
    }

    private LatticeTracker() {}
}
