package dev.ae2lattice.server;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.jetbrains.annotations.Nullable;

import appeng.api.networking.crafting.ICraftingCPU;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import net.minecraft.world.item.ItemStack;
import appeng.api.stacks.GenericStack;
import appeng.api.stacks.KeyCounter;
import appeng.me.cluster.implementations.CraftingCPUCluster;
import appeng.me.service.CraftingService;
import dev.ae2lattice.advancedae.AdvancedAe;
import dev.ae2lattice.dev.Perf;
import dev.ae2lattice.net.SnapshotData;
import dev.ae2lattice.net.SnapshotData.KeyState;
import dev.ae2lattice.net.SnapshotData.MachineInfo;
import dev.ae2lattice.net.SnapshotData.MachineState;
import dev.ae2lattice.net.SnapshotData.PatternInfo;
import dev.ae2lattice.net.SnapshotData.PatternState;

final class SnapshotBuilder {

    @Nullable
    static SnapshotData build(@Nullable CraftingCPUCluster cpu, ServerHooks.Subscription sub) {
        return snapshot(cpu == null ? null : new Ae2Cpu(cpu), sub);
    }

    @Nullable
    static SnapshotData snapshot(@Nullable CpuView cpu, ServerHooks.Subscription sub) {
        long now = ServerHooks.tick();
        var job = cpu == null ? null : cpu.job();
        if (cpu == null || job == null) {
            sub.cpu = new WeakReference<>(cpu == null ? null : cpu.cpu());
            sub.jobUid = 0;
            sub.structureVersion = -1;
            // "no job" only needs to be repeated occasionally
            if (now - sub.lastEmptySentTick < 20) return null;
            sub.lastEmptySentTick = now;
            var empty = new SnapshotData();
            empty.emptyReason = cpu == null ? SnapshotData.EMPTY_NO_CPU : SnapshotData.EMPTY_NO_JOB;
            var fin = cpu == null ? null : LatticeTracker.lastFinished(cpu);
            if (fin != null && now - fin.tick() < 20 * 60 * 30) { // remember it for 30 minutes
                empty.finished = new SnapshotData.Finished(fin.id(), fin.success(), fin.output(), fin.remaining(),
                        fin.elapsedNanos(), (int) Math.min(Integer.MAX_VALUE, now - fin.tick()), fin.steps(),
                        fin.machines());
            }
            sub.logState(cpu == null ? "no CPU selected" : "CPU has no job");
            return empty;
        }
        sub.lastEmptySentTick = Long.MIN_VALUE / 2;

        var jt = LatticeTracker.get(cpu.cpu(), job);
        if (jt == null) return null;

        Perf.lapStart();
        var tasks = cpu.tasks();
        for (var d : tasks.keySet()) jt.track(d);
        Perf.lap("track");
        var service = cpu.grid() != null && cpu.grid().getCraftingService() instanceof CraftingService cs ? cs : null;
        recoverUnseenSteps(cpu, service, jt);
        Perf.lap("recover");

        var d = new SnapshotData();
        d.hasJob = true;
        d.jobUid = jt.uid;
        d.structureVersion = jt.structureVersion;
        d.finalOutput = cpu.finalOutput();
        d.remainingAmount = cpu.remainingAmount();
        d.elapsedNanos = cpu.elapsedNanos();
        d.startItems = cpu.startItems();
        d.remainingItems = cpu.remainingItems();

        boolean newView = sub.cpu.get() != cpu.cpu() || sub.jobUid != jt.uid;
        if (newView || sub.structureVersion != jt.structureVersion) {
            var structure = new ArrayList<PatternInfo>(jt.patterns.size());
            for (var pt : jt.patterns.values()) structure.add(describe(pt));
            d.structure = structure;
            sub.structureVersion = jt.structureVersion;
        }
        d.newView = newView;
        if (newView) {
            sub.cpu = new WeakReference<>(cpu.cpu());
            sub.jobUid = jt.uid;
            sub.eventSeq = jt.lastSeq(); // don't replay history on open
        }

        var server = cpu.level() != null ? cpu.level().getServer() : null;
        List<CpuView> quantumCpus = service == null ? List.of() : AdvancedAe.cpus(service);
        // Same numbers as cpu.pendingOutputs(k), but that walks every task for every key (steps x keys).
        // Adding them up while going through the steps keeps huge jobs cheap (every task is a tracked step, see above).
        long[] pending = new long[jt.keys.size()];
        Perf.lap("structure");
        for (var pt : jt.patterns.values()) {
            var tp = tasks.get(pt.details);
            long remainingRuns = tp == null ? 0 : cpu.runs(tp);

            if (VERIFY && pt.totalRuns != 0 && pt.totalRuns != remainingRuns + pt.pushes) wrongTotals++;
            if (remainingRuns != 0) {
                for (int i = 0; i < pt.outputKeys.length; i++) pending[pt.outputKeys[i]] += pt.outputAmounts[i] * remainingRuns;
            }

            // AE2's own bookkeeping: how much of this step's output is currently out in machines.
            var primary = pt.details.getPrimaryOutput();
            long inMachines = primary == null ? 0 : cpu.waitingFor(primary.what());
            if (inMachines <= 0) {
                pt.dropInflight(); // nothing can be in flight; drop stale attribution data
                pt.lastOutputTick = now; // the "no output since" clock only runs while something is out
            }

            if ((pt.machines.isEmpty() && now - pt.lastScanTick > 100) || now - pt.lastScanTick > 1200) {
                pt.lastScanTick = now;
                scanProviders(service, pt);
            }

            Perf.lap("scan");
            // Which CPU does AE2 hand this item's outputs to next? (its own order: first CPU still waiting for it)
            var servedBy = primary == null || inMachines <= 0 ? null
                    : firstWaitingCpu(service, quantumCpus, primary.what());
            boolean otherCpuFirst = servedBy != null && servedBy != cpu.cpu();

            Perf.lap("firstCpu");
            // Ask each machine about itself. Nothing here is estimated.
            var machines = new ArrayList<MachineInfo>(pt.machines.size());
            for (var m : pt.machines.values()) {
                var r = MachineReads.probe(server, m.dim, m.pos);
                Perf.lap("probe");
                var state = r.state();
                var prov = m.provider.get();
                // The pattern provider holding items it couldn't insert is a fact about the provider, not a guess.
                if ((state == MachineState.IDLE || state == MachineState.UNKNOWN) && prov != null && prov.isBusy()) {
                    state = MachineState.INPUT_FULL;
                }
                var target = targetOf(pt, r);
                // The machine may be running exactly this recipe - but if AE2 gives the result to another CPU
                // first, it's not working for *this* CPU.
                if (otherCpuFirst && target != SnapshotData.Target.OTHER) target = SnapshotData.Target.OTHER;
                var busyWith = ItemStack.EMPTY;
                if (target == SnapshotData.Target.OTHER) {
                    if (!r.making().isEmpty()) busyWith = new ItemStack(r.making().iterator().next());
                    else if (r.consuming() != null) busyWith = new ItemStack(r.consuming());
                }
                Perf.lap("target");
                // Slot contents only for steps that still have work (keeps packets small on big jobs).
                var inv = (inMachines > 0 || remainingRuns > 0)
                        ? MachineReads.inventory(server, m.dim, m.pos) : List.<SnapshotData.InvGroup>of();
                Perf.lap("inventory");
                machines.add(new MachineInfo(m.pos, m.dim.location(), m.icon, m.name, state,
                        r.progress(), r.maxProgress(), r.reason(), target, busyWith, inv,
                        (inMachines > 0 || remainingRuns > 0) ? r.recipe() : List.<SnapshotData.InvGroup>of(),
                        r.recipeId()));
            }

            long since = inMachines > 0 ? now - pt.lastOutputTick : 0;
            d.states.add(new PatternState(pt.id, remainingRuns, inMachines,
                    (int) Math.min(Integer.MAX_VALUE, since), machines,
                    otherCpuFirst ? cpuName(servedBy) : null));
        }

        Perf.lap("keyset");
        // Items in the CPU that no step makes or uses. Building AE2's complete list is slow (it copies the whole job),
        // so the parts that matter are read directly and the complete list is only a once-per-second safety net.
        if (now - jt.otherKeysTick >= 20) {
            jt.otherKeysTick = now;
            var all = new KeyCounter();
            cpu.allItems(all);
            Set<AEKey> other = new LinkedHashSet<>();
            for (var e : all) if (!jt.hasKey(e.getKey())) other.add(e.getKey());
            jt.otherKeys = other;
        }
        Set<AEKey> extra = new LinkedHashSet<>(jt.otherKeys);
        for (var e : cpu.inventory().list) if (!jt.hasKey(e.getKey())) extra.add(e.getKey());
        for (var e : cpu.waitingList().list) if (!jt.hasKey(e.getKey())) extra.add(e.getKey());
        if (d.finalOutput != null && !jt.hasKey(d.finalOutput.what())) extra.add(d.finalOutput.what());
        Perf.lap("items");
        for (int i = 0; i < pending.length; i++) {
            var k = jt.keys.get(i);
            d.keys.add(new KeyState(k, cpu.stored(k), cpu.waitingFor(k), pending[i], cpu.missing(k)));
        }
        for (var k : extra) if (!jt.hasKey(k)) d.keys.add(new KeyState(k, cpu.stored(k), cpu.waitingFor(k), 0, cpu.missing(k)));
        Perf.lap("amounts");
        if (VERIFY) verifyPending(cpu, d);

        d.events = jt.eventsSince(sub.eventSeq);
        sub.eventSeq = jt.lastSeq();
        sub.logState("job running, " + jt.patterns.size() + " pattern(s), output "
                + (d.finalOutput != null ? d.finalOutput.what().getId() : "?"));
        return d;
    }

    /** Developer check (bench marker with verify=1): our numbers must equal AE2's own. Slow, never on for players. */
    static final boolean VERIFY = dev.ae2lattice.dev.DevMode.ENABLED
            && dev.ae2lattice.dev.DevMode.intParam("verify", 0) != 0;
    private static long verified, mismatched;
    /** Steps whose total isn't what is left plus what we saw being handed out. */
    static long wrongTotals;

    private static void verifyPending(CpuView cpu, SnapshotData d) {
        for (var k : d.keys) {
            verified++;
            if (k.pending() != cpu.pendingOutputs(k.key())) mismatched++;
        }
        dev.ae2lattice.Lattice.LOG.info("Lattice verify: pending outputs {} checked, {} mismatched", verified, mismatched);
    }

    /**
     * Mirrors AE2's CraftingService.insertIntoCpus: returned items go to the first CPU (in its set order) waiting.
     * AdvancedAE replaces that method with one that goes through its own CPUs after all of AE2's.
     */
    @Nullable
    private static ICraftingCPU firstWaitingCpu(@Nullable CraftingService cs, List<CpuView> quantumCpus, AEKey key) {
        if (cs == null) return null;
        for (var c : ((dev.ae2lattice.mixin.CraftingServiceAccessor) (Object) cs).ae2lattice$getCpus()) {
            if (c.craftingLogic.getWaitingFor(key) > 0) return c;
        }
        for (int i = 0; i < quantumCpus.size(); i++) {
            if (quantumCpus.get(i).waitingFor(key) > 0) return quantumCpus.get(i).cpu();
        }
        return null;
    }

    private static net.minecraft.network.chat.Component cpuName(ICraftingCPU c) {
        var n = c.getName();
        return n != null ? n : net.minecraft.network.chat.Component.literal("another CPU");
    }

    /**
     * Is the machine's current work this step's? Compares the machine's own current recipe outputs (GregTech) or
     * current input item (furnace) with this pattern. UNKNOWN if the machine doesn't tell us.
     */
    private static SnapshotData.Target targetOf(PatternTrack pt, MachineProbe.Reading r) {
        if (!r.making().isEmpty()) {
            for (var o : pt.details.getOutputs()) {
                if (o != null && o.what() instanceof AEItemKey ik && r.making().contains(ik.getItem())) {
                    return SnapshotData.Target.THIS_STEP;
                }
            }
            return SnapshotData.Target.OTHER;
        }
        if (r.consuming() != null) {
            for (var in : pt.details.getInputs()) {
                for (var poss : in.getPossibleInputs()) {
                    if (poss.what() instanceof AEItemKey ik && ik.getItem() == r.consuming()) {
                        return SnapshotData.Target.THIS_STEP;
                    }
                }
            }
            return SnapshotData.Target.OTHER;
        }
        return SnapshotData.Target.UNKNOWN;
    }

    private static PatternInfo describe(PatternTrack pt) {
        List<GenericStack> outs = new ArrayList<>();
        for (var o : pt.details.getOutputs()) if (o != null) outs.add(o);
        List<GenericStack> ins = new ArrayList<>();
        for (var in : pt.details.getInputs()) {
            var poss = in.getPossibleInputs();
            if (poss.length == 0) continue;
            ins.add(new GenericStack(poss[0].what(), poss[0].amount() * in.getMultiplier()));
        }
        return new PatternInfo(pt.id, outs, ins, pt.totalRuns);
    }

    /**
     * Steps whose runs were all handed out before we started watching (e.g. after a restart) are no longer in
     * AE2's task list and were never seen being pushed. But if AE2 is still waiting for their output, they're
     * clearly part of this job - ask AE2 which pattern makes that item.
     */
    private static void recoverUnseenSteps(CpuView cpu, @Nullable CraftingService cs, JobTrack jt) {
        if (cs == null) return;
        var waiting = new java.util.HashSet<AEKey>();
        cpu.allWaitingFor(waiting);
        if (waiting.isEmpty()) return;
        for (var key : waiting) {
            if (jt.producers.containsKey(key)) continue;
            for (var pattern : cs.getCraftingFor(key)) {
                jt.track(pattern);
                break;
            }
        }
    }

    /** Before a pattern has ever been pushed we can still show where it *would* go. */
    private static void scanProviders(@Nullable CraftingService cs, PatternTrack pt) {
        if (cs == null) return;
        int n = 0;
        for (var provider : cs.getProviders(pt.details)) {
            for (var t : MachineResolver.resolve(provider)) pt.addMachine(t, provider, false);
            if (++n >= 4) break;
        }
    }

    private SnapshotBuilder() {}
}
