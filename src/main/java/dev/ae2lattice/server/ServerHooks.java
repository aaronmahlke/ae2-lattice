package dev.ae2lattice.server;

import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import appeng.me.cluster.implementations.CraftingCPUCluster;
import appeng.menu.me.crafting.CraftingCPUMenu;
import dev.ae2lattice.Lattice;
import dev.ae2lattice.LatticeConfig;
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

        WeakReference<CraftingCPUCluster> cpu = new WeakReference<>(null);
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
        if (SUBS.isEmpty()) return;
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
        if (dev.ae2lattice.dev.Perf.ON) dev.ae2lattice.dev.Perf.serverTickNs += System.nanoTime() - t0;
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
                var data = SnapshotBuilder.build(cpu, entry.getValue());
                if (dev.ae2lattice.dev.Perf.ON) dev.ae2lattice.dev.Perf.buildNs += System.nanoTime() - b0;
                if (data != null) {
                    var sub = entry.getValue();
                    var out = dev.ae2lattice.net.SnapshotDelta.split(
                            sub.sent.next(data, data.newView, (int) (tick - sub.lastSentTick)));
                    sub.lastSentTick = tick;
                    if (sub.mirror != null) {
                        var result = sub.mirror.check(out, data);
                        if (result != null) Lattice.LOG.info("Lattice verify: {}", result);
                    }
                    for (var part : out) LatticeNetwork.sendTo(player, part);
                }
            } catch (Throwable t) {
                Lattice.LOG.warn("Lattice: failed to build snapshot", t);
                entry.setValue(new Subscription(player.getGameProfile().getName())); // start over with a complete one
            }
        }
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
