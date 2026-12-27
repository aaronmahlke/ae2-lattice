package dev.ae2lattice.server;

import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import appeng.api.crafting.IPatternDetails;
import appeng.api.networking.crafting.ICraftingProvider;
import appeng.api.stacks.AEKey;
import appeng.crafting.execution.ExecutingCraftingJob;
import dev.ae2lattice.net.SnapshotData.Event;

/** Lattice's record of one running job on one CPU. */
public final class JobTrack {
    final WeakReference<ExecutingCraftingJob> job;
    public final long uid = ThreadLocalRandom.current().nextLong();
    final Map<IPatternDetails, PatternTrack> patterns = new LinkedHashMap<>();
    private int nextId;
    int structureVersion;

    private record SeqEvent(long seq, long tick, Event event) {}

    private final ArrayDeque<SeqEvent> events = new ArrayDeque<>();
    private long lastSeq;

    JobTrack(ExecutingCraftingJob job) {
        this.job = new WeakReference<>(job);
    }

    PatternTrack track(IPatternDetails d) {
        var pt = patterns.get(d);
        if (pt == null) {
            pt = new PatternTrack(nextId++, d, ServerHooks.tick());
            pt.totalRuns = totals.getOrDefault(d, 0L);
            patterns.put(d, pt);
            index(pt);
            structureVersion++;
        }
        return pt;
    }

    /**
     * Runs per step at the moment AE2 accepted the job, before anything was handed out. Stays empty for a job that was
     * already running when we first saw it (server restarted, CPU rebuilt): what it had done by then is unknown.
     */
    private final Map<IPatternDetails, Long> totals = new java.util.HashMap<>();

    void total(IPatternDetails d, long runs) {
        totals.put(d, runs);
    }

    /** Every item the job's steps make or use, in a fixed order; positions never change. */
    final List<AEKey> keys = new ArrayList<>();
    private final it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap<AEKey> keyIndex =
            new it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap<>();
    /** The first step making an item. */
    final Map<AEKey, PatternTrack> producers = new java.util.HashMap<>();
    /** Pushes that still expect an item, oldest first. */
    private final Map<AEKey, ArrayDeque<PatternTrack.InFlight>> waiting = new java.util.HashMap<>();

    /** Items in the CPU that no step makes or uses, from AE2's complete (but slow to get) list; refreshed every second. */
    java.util.Set<AEKey> otherKeys = java.util.Set.of();
    long otherKeysTick = Long.MIN_VALUE / 2;

    private int keyIndex(AEKey key) {
        int i = keyIndex.getOrDefault(key, -1);
        if (i < 0) {
            keyIndex.put(key, i = keys.size());
            keys.add(key);
        }
        return i;
    }

    boolean hasKey(AEKey key) {
        return keyIndex.containsKey(key);
    }

    private void index(PatternTrack pt) {
        var outs = pt.details.getOutputs();
        int n = 0;
        for (var o : outs) if (o != null) n++;
        pt.outputKeys = new int[n];
        pt.outputAmounts = new long[n];
        n = 0;
        for (var o : outs) {
            if (o == null) continue;
            pt.outputKeys[n] = keyIndex(o.what());
            pt.outputAmounts[n++] = o.amount();
            producers.putIfAbsent(o.what(), pt);
        }
        for (var in : pt.details.getInputs()) {
            var poss = in.getPossibleInputs();
            if (poss.length > 0) keyIndex(poss[0].what());
        }
    }

    @org.jetbrains.annotations.Nullable
    private static PatternTrack.InFlight oldest(ArrayDeque<PatternTrack.InFlight> queue, AEKey key) {
        while (true) {
            var f = queue.peekFirst();
            if (f == null || (!f.dropped && f.remaining.getOrDefault(key, 0L) > 0)) return f;
            queue.pollFirst();
        }
    }

    void onPush(IPatternDetails d, ICraftingProvider provider) {
        long now = ServerHooks.tick();
        var pt = track(d);
        pt.pushes++;
        var f = pt.pushed(now);
        for (var key : f.remaining.keySet()) {
            var queue = waiting.computeIfAbsent(key, k -> new ArrayDeque<>());
            oldest(queue, key); // drops finished entries, so queues can't grow forever
            queue.addLast(f);
            // finished ones can sit behind a push that never returns: sweep at 8192, 16384, ...
            if (queue.size() >= 8192 && Integer.bitCount(queue.size()) == 1) queue.removeIf(x -> x.dropped || x.done());
        }
        pt.pushedTo(MachineResolver.resolveCached(provider, now), provider);
        addEvent(new Event(pt.id, true, null, 1), now);
    }

    void onReturn(AEKey what, long amount) {
        long now = ServerHooks.tick();
        long left = amount;
        int guard = 0;
        while (left > 0 && guard++ < 10_000) {
            // the oldest push that still expects this item
            var queue = waiting.get(what);
            PatternTrack.InFlight bestF = queue == null ? null : oldest(queue, what);
            PatternTrack best = bestF == null ? null : bestF.owner;
            long bestNeed = bestF == null ? 0 : bestF.remaining.get(what);
            if (best == null) {
                // Nothing we saw being pushed (e.g. the job was running before a restart):
                // attribute it to whichever pattern produces this item.
                PatternTrack producer = producers.get(what);
                if (producer != null) producer.returned(now);
                addEvent(new Event(producer != null ? producer.id : -1, false, what, left), now);
                return;
            }
            long take = Math.min(left, bestNeed);
            bestF.remaining.put(what, bestNeed - take);
            left -= take;
            if (bestF.done()) best.inflight.remove(bestF);
            best.returned(now);
            addEvent(new Event(best.id, false, what, take), now);
        }
    }

    private void addEvent(Event e, long now) {
        var last = events.peekLast();
        if (last != null && last.tick == now && last.event.patternId() == e.patternId()
                && last.event.push() == e.push() && java.util.Objects.equals(last.event.key(), e.key())) {
            events.pollLast();
            e = new Event(e.patternId(), e.push(), e.key(), last.event.amount() + e.amount());
            events.addLast(new SeqEvent(last.seq, now, e));
            return;
        }
        events.addLast(new SeqEvent(++lastSeq, now, e));
        while (events.size() > 1024 || (!events.isEmpty() && now - events.peekFirst().tick > 200)) {
            events.pollFirst();
        }
    }

    long lastSeq() {
        return lastSeq;
    }

    List<Event> eventsSince(long seq) {
        var out = new ArrayList<Event>();
        for (var e : events) if (e.seq > seq) out.add(e.event);
        return out;
    }
}
