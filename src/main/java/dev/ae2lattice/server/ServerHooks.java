package dev.ae2lattice.server;

import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import appeng.menu.me.crafting.CraftingCPUMenu;
import dev.ae2lattice.Lattice;
import dev.ae2lattice.LatticeConfig;
import dev.ae2lattice.advancedae.AdvancedAe;
import dev.ae2lattice.mixin.CraftingCPUMenuAccessor;
import dev.ae2lattice.net.LatticeNetwork;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.server.ServerLifecycleHooks;

public final class ServerHooks {
    private static long tick;

    /** Players that currently have the tree view open. */
    private static final Map<UUID, Subscription> SUBS = new HashMap<>();

    static final class Subscription {
        final String playerName;
        String lastLogged = "";

        Subscription(String playerName) {
            this.playerName = playerName;
        }

        /** Logs only when the state changes, so this never spams. */
        void logState(String state) {
            if (!state.equals(lastLogged)) {
                lastLogged = state;
                Lattice.LOG.debug("Lattice: tree view for {}: {}", playerName, state);
            }
        }

        /** AE2's CraftingCPUCluster or AdvancedAE's AdvCraftingCPU. */
        WeakReference<Object> cpu = new WeakReference<>(null);
        long jobUid;
        int structureVersion = -1;
        long eventSeq;
        long lastEmptySentTick = Long.MIN_VALUE / 2;
        /** What this viewer's client has, so only changes are sent. */
        final dev.ae2lattice.net.SnapshotDelta.Sent sent = new dev.ae2lattice.net.SnapshotDelta.Sent();
        long lastSentTick;
        @org.jetbrains.annotations.Nullable
        final dev.ae2lattice.net.SnapshotDelta.Mirror mirror =
                SnapshotBuilder.VERIFY ? new dev.ae2lattice.net.SnapshotDelta.Mirror() : null;
    }

    public static long tick() {
        return tick;
    }

    public static void setSubscribed(ServerPlayer player, boolean on) {
        if (on) {
            SUBS.put(player.getUUID(), new Subscription(player.getGameProfile().getName()));
            Lattice.LOG.debug("Lattice: {} opened the tree view (menu: {})", player.getGameProfile().getName(),
                    player.containerMenu.getClass().getSimpleName());
        } else {
            SUBS.remove(player.getUUID());
        }
    }

    @SubscribeEvent
    public static void onServerTick(TickEvent.ServerTickEvent e) {
        if (e.phase != TickEvent.Phase.END) return;
        tick++;
        if (SUBS.isEmpty() || devPause) return;
        int interval;
        try {
            interval = LatticeConfig.UPDATE_INTERVAL_TICKS.get();
        } catch (IllegalStateException notLoaded) {
            interval = 4;
        }
        if (tick % interval != 0) return;

        var server = ServerLifecycleHooks.getCurrentServer();
        if (server == null) return;
        long t0 = dev.ae2lattice.dev.Perf.ON ? System.nanoTime() : 0;
        tickSubscribers(server);
        if (dev.ae2lattice.dev.Perf.ON) dev.ae2lattice.dev.Perf.addServer(System.nanoTime() - t0);
    }

    private static void tickSubscribers(net.minecraft.server.MinecraftServer server) {
        var it = SUBS.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            ServerPlayer player = server.getPlayerList().getPlayer(entry.getKey());
            if (player == null) {
                it.remove();
                continue;
            }
            if (!(player.containerMenu instanceof CraftingCPUMenu menu)) {
                entry.getValue().logState("not in a crafting status menu ("
                        + player.containerMenu.getClass().getSimpleName() + ")");
                continue;
            }
            try {
                var cpu = ((CraftingCPUMenuAccessor) (Object) menu).ae2lattice$getCpu();
                long b0 = dev.ae2lattice.dev.Perf.ON ? System.nanoTime() : 0;
                // AE2's own field may still hold the CPU selected before the Quantum Computer, so ask that first
                var quantum = AdvancedAe.selected(menu);
                var data = quantum != null ? SnapshotBuilder.snapshot(quantum, entry.getValue())
                        : SnapshotBuilder.build(cpu, entry.getValue());
                if (dev.ae2lattice.dev.Perf.ON) dev.ae2lattice.dev.Perf.buildNs += System.nanoTime() - b0;
                if (data != null) for (var part : changes(entry.getValue(), data)) LatticeNetwork.sendTo(player, part);
                if (SnapshotBuilder.VERIFY) devSecondViewer(quantum != null ? quantum : cpu != null ? new Ae2Cpu(cpu) : null);
            } catch (Throwable t) {
                Lattice.LOG.warn("Lattice: failed to build snapshot", t);
                entry.setValue(new Subscription(player.getGameProfile().getName())); // start over with a complete one
            }
        }
    }

    private static java.util.List<dev.ae2lattice.net.SnapshotData> changes(Subscription sub, dev.ae2lattice.net.SnapshotData data) {
        var out = dev.ae2lattice.net.SnapshotDelta.split(sub.sent.next(data, data.newView, (int) (tick - sub.lastSentTick)));
        sub.lastSentTick = tick;
        if (sub.mirror != null) {
            var result = sub.mirror.check(out, data);
            if (result != null) Lattice.LOG.info("Lattice verify: {}", result);
            if (sub.mirror.wrong() > 0) devWrong = true;
            devChecked += data.states.size() + data.keys.size();
        }
        return out;
    }

    // ---- developer checks (see ChaosBench)
    public static volatile boolean devPause;
    private static boolean devWrong;
    private static long devChecked;
    private static Subscription devSecond;

    /** Someone else watching the same CPU: joins and leaves at random, gets updates at irregular times. */
    private static void devSecondViewer(@org.jetbrains.annotations.Nullable CpuView cpu) {
        var rnd = java.util.concurrent.ThreadLocalRandom.current();
        if (devSecond == null || rnd.nextInt(40) == 0) devSecond = new Subscription("second viewer");
        if (rnd.nextInt(3) != 0) return;
        var data = SnapshotBuilder.snapshot(cpu, devSecond);
        if (data != null) changes(devSecond, data);
    }

    public static String devVerifyResult() {
        return devChecked + " values compared for two viewers, " + (devWrong ? "SOME WRONG (see log)" : "0 wrong")
                + ", total runs of a step: " + SnapshotBuilder.wrongTotals + " wrong";
    }

    public static String devCompare(UUID player, boolean hasJob, long job,
            Map<Integer, dev.ae2lattice.net.SnapshotData.PatternInfo> patterns,
            Map<Integer, dev.ae2lattice.net.SnapshotData.PatternState> states,
            Map<appeng.api.stacks.AEKey, dev.ae2lattice.net.SnapshotData.KeyState> keys) {
        var sub = SUBS.get(player);
        return sub == null ? "not subscribed" : sub.sent.compare(hasJob, job, patterns, states, keys);
    }

    @SubscribeEvent
    public static void onLogout(PlayerEvent.PlayerLoggedOutEvent e) {
        SUBS.remove(e.getEntity().getUUID());
    }

    @SubscribeEvent
    public static void onServerStopped(ServerStoppedEvent e) {
        SUBS.clear();
        LatticeTracker.clear();
        MachineReads.clear();
        MachineResolver.clearCache();
    }

    private ServerHooks() {}
}
