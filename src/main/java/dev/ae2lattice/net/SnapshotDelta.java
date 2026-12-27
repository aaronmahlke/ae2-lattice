package dev.ae2lattice.net;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.jetbrains.annotations.Nullable;

import appeng.api.stacks.AEKey;
import dev.ae2lattice.net.SnapshotData.InvGroup;
import dev.ae2lattice.net.SnapshotData.KeyState;
import dev.ae2lattice.net.SnapshotData.MachineInfo;
import dev.ae2lattice.net.SnapshotData.MachineState;
import dev.ae2lattice.net.SnapshotData.PatternInfo;
import dev.ae2lattice.net.SnapshotData.PatternState;
import net.minecraft.world.item.ItemStack;

/**
 * Sends only what changed since the last snapshot. Some numbers change every tick in a predictable way (a running
 * machine's progress, the time since a step's last output), so both sides advance them the same way ({@link #advance})
 * and the server only sends a step again when reality differs from that prediction. The client therefore always ends
 * up with exactly the server's numbers - nothing is estimated.
 */
public final class SnapshotDelta {

    /** Server side: what one viewer's client currently has. */
    public static final class Sent {
        private long jobUid;
        private boolean valid;
        private final Map<Integer, PatternState> states = new HashMap<>();
        private final Map<AEKey, KeyState> keys = new HashMap<>();
        /** Total runs per step, as in the last structure sent. */
        private final Map<Integer, Long> totals = new HashMap<>();

        /** The client's data is gone or outdated: the next snapshot is sent completely. */
        public void reset() {
            valid = false;
            states.clear();
            keys.clear();
            totals.clear();
        }

        /** Developer check: is this exactly what the client has? @return what's wrong, or null */
        @Nullable
        public String compare(boolean hasJob, long clientJob, Map<Integer, PatternInfo> patterns, Map<Integer, PatternState> cs, Map<AEKey, KeyState> ck) {
            if (hasJob != valid) return "server " + (valid ? "sent a job" : "sent no job") + ", client " + (hasJob ? "has one" : "has none");
            if (!valid) return null;
            if (clientJob != jobUid) return "different job";
            if (cs.size() != states.size() || patterns.size() != states.size()) return cs.size() + " steps and " + patterns.size() + " patterns, server sent " + states.size();
            if (ck.size() != keys.size()) return ck.size() + " items, server sent " + keys.size();
            int wrong = 0;
            for (var s : states.values()) if (cs.get(s.id()) == null || !isPredicted(cs.get(s.id()), s, 0)) wrong++;
            for (var k : keys.values()) if (!k.equals(ck.get(k.key()))) wrong++;
            for (var p : patterns.values()) if (!Objects.equals(totals.get(p.id()), p.totalRuns())) wrong++;
            return wrong == 0 ? null : wrong + " values differ";
        }

        /** Turns a complete snapshot into the one to send. The complete one is not modified. */
        public SnapshotData next(SnapshotData full, boolean newView, int ticks) {
            if (!full.hasJob) {
                reset();
                return full;
            }
            if (newView || !valid || jobUid != full.jobUid) {
                reset();
                for (var s : full.states) states.put(s.id(), s);
                for (var k : full.keys) keys.put(k.key(), k);
                rememberTotals(full);
                jobUid = full.jobUid;
                valid = true;
                return full;
            }
            rememberTotals(full);
            var d = full.copyHeader();
            d.delta = true;
            d.ticks = ticks;
            for (var s : full.states) {
                var old = states.put(s.id(), s);
                if (old == null || !isPredicted(old, s, ticks)) d.states.add(s);
            }
            for (var k : full.keys) {
                var old = keys.get(k.key());
                if (old != null && old.stored() == k.stored() && old.active() == k.active()
                        && old.pending() == k.pending() && old.missing() == k.missing()) continue;
                keys.put(k.key(), k);
                d.keys.add(k);
            }
            if (keys.size() != full.keys.size()) {
                var present = new HashSet<AEKey>(full.keys.size() * 2);
                for (var k : full.keys) present.add(k.key());
                for (var it = keys.keySet().iterator(); it.hasNext();) {
                    var k = it.next();
                    if (present.contains(k)) continue;
                    d.removedKeys.add(k);
                    it.remove();
                }
            }
            return d;
        }

        private void rememberTotals(SnapshotData full) {
            if (full.structure == null) return;
            totals.clear();
            for (var p : full.structure) totals.put(p.id(), p.totalRuns());
        }
    }

    /** Minecraft refuses packets over 1 MiB. */
    private static final int MAX_BYTES = 600 * 1024;

    /** Cuts a snapshot that may be too big for one packet into several; applying them in order gives the same result. */
    public static List<SnapshotData> split(SnapshotData d) {
        int patterns = d.structure == null ? 0 : d.structure.size();
        // a step can take several KB (8 machines with full inventories), so only really small updates skip the measuring
        if (!d.hasJob || patterns + d.states.size() + d.keys.size() < 64) return List.of(d);
        var out = new ArrayList<SnapshotData>();
        var buf = new net.minecraft.network.FriendlyByteBuf(io.netty.buffer.Unpooled.buffer(MAX_BYTES + (64 << 10)));
        try {
            var part = d.copyHeader();
            part.delta = d.delta;
            part.ticks = d.ticks;
            part.removedKeys = d.removedKeys;
            if (d.structure != null) part.structure = new ArrayList<>();
            out.add(part);
            for (int i = 0; i < patterns; i++) {
                var p = d.structure.get(i);
                p.write(buf);
                if (buf.writerIndex() > MAX_BYTES && !part.structure.isEmpty()) {
                    out.add(part = nextPart(d));
                    part.structure = new ArrayList<>();
                    part.moreStructure = true;
                    buf.clear();
                    p.write(buf);
                }
                part.structure.add(p);
            }
            for (var s : d.states) {
                int before = buf.writerIndex();
                s.write(buf);
                if (buf.writerIndex() > MAX_BYTES && before > 0) {
                    out.add(part = nextPart(d));
                    buf.clear();
                    s.write(buf);
                }
                part.states.add(s);
            }
            for (var k : d.keys) {
                int before = buf.writerIndex();
                k.write(buf);
                if (buf.writerIndex() > MAX_BYTES && before > 0) {
                    out.add(part = nextPart(d));
                    buf.clear();
                    k.write(buf);
                }
                part.keys.add(k);
            }
        } finally {
            buf.release();
        }
        return out;
    }

    private static SnapshotData nextPart(SnapshotData d) {
        var part = d.copyHeader();
        part.structure = null;
        part.events = new ArrayList<>();
        part.delta = true;
        part.ticks = 0;
        return part;
    }

    /** Client side: bring the state we have up to date with a received snapshot. */
    public static void apply(SnapshotData d, Map<Integer, PatternState> states, Map<AEKey, KeyState> keys) {
        if (d.delta) {
            if (d.ticks > 0) states.replaceAll((id, s) -> advance(s, d.ticks));
            for (var k : d.removedKeys) keys.remove(k);
        } else {
            states.clear();
            keys.clear();
        }
        for (var s : d.states) states.put(s.id(), s);
        for (var k : d.keys) keys.put(k.key(), k);
    }

    // ---------------------------------------------------------------------------------------------
    // the shared prediction

    private static int since(PatternState s, int ticks) {
        return s.inMachines() > 0 ? (int) Math.min(Integer.MAX_VALUE, (long) s.sinceOutputTicks() + ticks)
                : s.sinceOutputTicks();
    }

    private static int progress(MachineInfo m, int ticks) {
        return m.state() == MachineState.WORKING && m.maxProgress() > 0
                ? (int) Math.min(Math.max(m.maxProgress(), m.progress()), (long) m.progress() + ticks) : m.progress();
    }

    private static PatternState advance(PatternState s, int ticks) {
        int since = since(s, ticks);
        List<MachineInfo> machines = s.machines();
        for (int i = 0; i < machines.size(); i++) {
            var m = machines.get(i);
            int p = progress(m, ticks);
            if (p == m.progress()) continue;
            if (machines == s.machines()) machines = new ArrayList<>(machines);
            machines.set(i, new MachineInfo(m.pos(), m.dimension(), m.icon(), m.name(), m.state(), p, m.maxProgress(),
                    m.reason(), m.target(), m.busyWith(), m.inventory(), m.recipe(), m.recipeId()));
        }
        if (since == s.sinceOutputTicks() && machines == s.machines()) return s;
        return new PatternState(s.id(), s.remainingRuns(), s.inMachines(), since, machines, s.servedBy());
    }

    /** Would the client, advancing {@code old} by {@code ticks}, end up with exactly {@code now}? */
    private static boolean isPredicted(PatternState old, PatternState now, int ticks) {
        if (old.remainingRuns() != now.remainingRuns() || old.inMachines() != now.inMachines()
                || since(old, ticks) != now.sinceOutputTicks() || old.machines().size() != now.machines().size()
                || !Objects.equals(old.servedBy(), now.servedBy())) return false;
        for (int i = 0; i < now.machines().size(); i++) {
            if (!isPredicted(old.machines().get(i), now.machines().get(i), ticks)) return false;
        }
        return true;
    }

    private static boolean isPredicted(MachineInfo old, MachineInfo now, int ticks) {
        return old.state() == now.state() && old.target() == now.target() && old.maxProgress() == now.maxProgress()
                && progress(old, ticks) == now.progress()
                && old.pos().equals(now.pos()) && old.dimension().equals(now.dimension())
                && Objects.equals(old.recipeId(), now.recipeId()) && Objects.equals(old.reason(), now.reason())
                && same(old.icon(), now.icon()) && same(old.busyWith(), now.busyWith())
                && (old.name() == now.name() || old.name().equals(now.name()))
                && same(old.inventory(), now.inventory()) && same(old.recipe(), now.recipe());
    }

    private static boolean same(ItemStack a, ItemStack b) {
        return a == b || ItemStack.matches(a, b);
    }

    private static boolean same(List<InvGroup> a, List<InvGroup> b) {
        if (a == b) return true;
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            var x = a.get(i);
            var y = b.get(i);
            if (x == y) continue;
            if (x.emptySlots() != y.emptySlots() || x.items().size() != y.items().size()
                    || x.fluids().size() != y.fluids().size() || !x.kind().equals(y.kind())
                    || !x.fluidCapacity().equals(y.fluidCapacity())) return false;
            for (int j = 0; j < x.items().size(); j++) if (!same(x.items().get(j), y.items().get(j))) return false;
            for (int j = 0; j < x.fluids().size(); j++) {
                if (!x.fluids().get(j).isFluidStackIdentical(y.fluids().get(j))) return false;
            }
        }
        return true;
    }

    // ---------------------------------------------------------------------------------------------
    // developer check

    /** Plays the client: decodes and applies every packet, then compares the result with the complete snapshot. */
    public static final class Mirror {
        private final Map<Integer, PatternState> states = new HashMap<>();
        private final Map<AEKey, KeyState> keys = new HashMap<>();
        private final Map<Integer, Long> totals = new HashMap<>();
        long checked, wrong;

        public long wrong() {
            return wrong;
        }

        public long checked() {
            return checked;
        }


        @Nullable
        public String check(List<SnapshotData> parts, SnapshotData full) {
            if (!full.hasJob) return null;
            int biggest = 0, sentSteps = 0, sentKeys = 0;
            for (var sent : parts) {
                var buf = new net.minecraft.network.FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
                sent.write(buf);
                biggest = Math.max(biggest, buf.writerIndex());
                var got = SnapshotData.read(buf);
                if (got.structure != null) {
                    if (!got.moreStructure) totals.clear();
                    for (var p : got.structure) totals.put(p.id(), p.totalRuns());
                }
                apply(got, states, keys);
                if (buf.readableBytes() != 0) wrong++;
                buf.release();
                sentSteps += sent.states.size();
                sentKeys += sent.keys.size();
            }
            if (totals.size() != full.states.size()) wrong++;
            if (full.structure != null) for (var p : full.structure) {
                checked++;
                if (!Objects.equals(totals.get(p.id()), p.totalRuns())) wrong++;
            }
            if (states.size() != full.states.size() || keys.size() != full.keys.size()) wrong++;
            for (var s : full.states) {
                checked++;
                var mine = states.get(s.id());
                if (mine == null || !isPredicted(mine, s, 0)) wrong++;
            }
            for (var k : full.keys) {
                checked++;
                if (!k.equals(keys.get(k.key()))) wrong++;
            }
            return "client copy vs full snapshot: " + checked + " checked, " + wrong + " wrong; this update: "
                    + sentSteps + " steps, " + sentKeys + " items in " + parts.size() + " packet(s), biggest " + biggest / 1024 + " KB";
        }
    }

    private SnapshotDelta() {}
}
