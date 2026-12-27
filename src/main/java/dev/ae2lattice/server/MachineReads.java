package dev.ae2lattice.server;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.jetbrains.annotations.Nullable;

import dev.ae2lattice.net.SnapshotData.InvGroup;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.Level;

/**
 * Reads each machine at most once per tick. One machine often serves many steps (and several players may be watching),
 * and it can't report anything different within the same tick. Server thread only.
 */
final class MachineReads {
    private static final Map<GlobalPos, MachineProbe.Reading> PROBES = new HashMap<>();
    private static final Map<GlobalPos, List<InvGroup>> INVENTORIES = new HashMap<>();
    private static long tick = Long.MIN_VALUE;

    static MachineProbe.Reading probe(@Nullable MinecraftServer server, ResourceKey<Level> dim, BlockPos pos) {
        newTick();
        var at = GlobalPos.of(dim, pos);
        var r = PROBES.get(at);
        if (r == null) PROBES.put(at, r = MachineProbe.probe(server, dim, pos));
        return r;
    }

    static List<InvGroup> inventory(@Nullable MinecraftServer server, ResourceKey<Level> dim, BlockPos pos) {
        newTick();
        var at = GlobalPos.of(dim, pos);
        var inv = INVENTORIES.get(at);
        if (inv == null) INVENTORIES.put(at, inv = InventoryReader.read(server, dim, pos));
        return inv;
    }

    private static void newTick() {
        long now = ServerHooks.tick();
        if (now != tick) {
            tick = now;
            PROBES.clear();
            INVENTORIES.clear();
        }
    }

    static void clear() {
        PROBES.clear();
        INVENTORIES.clear();
    }

    private MachineReads() {}
}
