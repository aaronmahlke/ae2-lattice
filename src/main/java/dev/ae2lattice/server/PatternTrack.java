package dev.ae2lattice.server;

import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import appeng.api.crafting.IPatternDetails;
import appeng.api.networking.crafting.ICraftingProvider;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.GenericStack;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;

/**
 * What Lattice has observed about one pattern in one job: which machines it went to, and when output last came
 * back. The actual state (in machines / scheduled / stored) always comes from AE2, and machine state from the
 * machine itself.
 */
public final class PatternTrack {
    public final int id;
    public final IPatternDetails details;
    /** Oldest first. Used to attribute returned items to the right pattern (for animations). */
    final ArrayDeque<InFlight> inflight = new ArrayDeque<>();
    final Map<String, MachineSlot> machines = new LinkedHashMap<>();
    long lastScanTick = Long.MIN_VALUE / 2;
    /** Last time output came back (or when the current wait started). Measured, not estimated. */
    long lastOutputTick;
    /** How often the job runs this step altogether; 0 = unknown, see JobTrack.total(). */
    long totalRuns;
    /** Runs we saw being handed out. Only for the developer check of {@link #totalRuns}. */
    long pushes;

    static final class InFlight {
        final PatternTrack owner;
        final long tick;
        /** no longer counted (see SnapshotBuilder), but may still sit in JobTrack's queues */
        boolean dropped;
        final Map<AEKey, Long> remaining = new HashMap<>();

        InFlight(PatternTrack owner, long tick) {
            this.owner = owner;
            this.tick = tick;
        }

        boolean done() {
            for (long v : remaining.values()) if (v > 0) return false;
            return true;
        }
    }

    static final class MachineSlot {
        final BlockPos pos;
        final ResourceKey<Level> dim;
        final ItemStack icon;
        final Component name;
        WeakReference<ICraftingProvider> provider;
        /** true once AE2 actually pushed this pattern to it (not just "could") */
        boolean used;

        MachineSlot(BlockPos pos, ResourceKey<Level> dim, ItemStack icon, Component name, ICraftingProvider provider) {
            this.pos = pos;
            this.dim = dim;
            this.icon = icon;
            this.name = name;
            this.provider = new WeakReference<>(provider);
        }
    }

    PatternTrack(int id, IPatternDetails details, long now) {
        this.id = id;
        this.details = details;
        this.lastOutputTick = now;
    }

    boolean produces(AEKey key) {
        for (GenericStack o : details.getOutputs()) if (o != null && o.what().equals(key)) return true;
        return false;
    }

    InFlight pushed(long now) {
        var f = new InFlight(this, now);
        for (GenericStack o : details.getOutputs()) {
            if (o != null) f.remaining.merge(o.what(), o.amount(), Long::sum);
        }
        inflight.addLast(f);
        while (inflight.size() > 4096) inflight.pollFirst().dropped = true;
        return f;
    }

    void dropInflight() {
        for (var f : inflight) f.dropped = true;
        inflight.clear();
    }

    // positions of this step's outputs in JobTrack.keys
    int[] outputKeys;
    long[] outputAmounts;

    /** What the last push did, so pushing the same step to the same place again costs nothing. */
    private Object lastTargets, lastProvider;

    void pushedTo(java.util.List<MachineResolver.Target> targets, ICraftingProvider provider) {
        if (lastTargets == targets && lastProvider == provider) return;
        for (var t : targets) addMachine(t, provider, true);
        lastTargets = targets;
        lastProvider = provider;
    }
    void returned(long now) {
        lastOutputTick = now;
    }

    void addMachine(MachineResolver.Target t, ICraftingProvider provider, boolean used) {
        String k = t.dim().location() + "@" + t.pos().asLong();
        var slot = machines.get(k);
        if (slot == null) {
            if (machines.size() >= 8) return;
            slot = new MachineSlot(t.pos(), t.dim(), t.icon(), t.name(), provider);
            machines.put(k, slot);
        } else {
            slot.provider = new WeakReference<>(provider);
        }
        slot.used |= used;
    }
}
