package dev.ae2lattice.net;

import java.util.function.Supplier;

import dev.ae2lattice.Lattice;
import dev.ae2lattice.server.ServerHooks;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkEvent;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;

public final class LatticeNetwork {
    /** Bump whenever packet contents change, so mismatched client/server versions are caught on join. */
    private static final String PROTOCOL = "12";

    /** Optional on both sides: clients without Lattice can join servers with it and vice versa. */
    public static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
            new ResourceLocation(Lattice.MOD_ID, "main"),
            () -> PROTOCOL,
            NetworkRegistry.acceptMissingOr(PROTOCOL),
            NetworkRegistry.acceptMissingOr(PROTOCOL));

    public static void register() {
        CHANNEL.messageBuilder(SubscribePacket.class, 0, NetworkDirection.PLAY_TO_SERVER)
                .encoder(SubscribePacket::write)
                .decoder(SubscribePacket::read)
                .consumerMainThread(SubscribePacket::handle)
                .add();
        CHANNEL.messageBuilder(SnapshotPacket.class, 1, NetworkDirection.PLAY_TO_CLIENT)
                .encoder(SnapshotPacket::write)
                .decoder(SnapshotPacket::read)
                .consumerMainThread(SnapshotPacket::handle)
                .add();
    }

    public static void sendTo(ServerPlayer player, SnapshotData data) {
        CHANNEL.send(PacketDistributor.PLAYER.with(() -> player), new SnapshotPacket(data));
    }

    // ---------------------------------------------------------------------------------------------

    public record SubscribePacket(boolean subscribe) {
        void write(FriendlyByteBuf b) {
            b.writeBoolean(subscribe);
        }

        static SubscribePacket read(FriendlyByteBuf b) {
            return new SubscribePacket(b.readBoolean());
        }

        void handle(Supplier<NetworkEvent.Context> ctx) {
            var player = ctx.get().getSender();
            if (player != null) {
                ServerHooks.setSubscribed(player, subscribe);
            }
        }
    }

    public record SnapshotPacket(SnapshotData data) {
        void write(FriendlyByteBuf b) {
            if (!dev.ae2lattice.dev.Perf.ON) {
                data.write(b);
                return;
            }
            long t0 = System.nanoTime();
            int w0 = b.writerIndex();
            data.write(b);
            dev.ae2lattice.dev.Perf.addEncode(System.nanoTime() - t0, b.writerIndex() - w0);
        }

        static SnapshotPacket read(FriendlyByteBuf b) {
            if (!dev.ae2lattice.dev.Perf.ON) return new SnapshotPacket(SnapshotData.read(b));
            long t0 = System.nanoTime();
            int r0 = b.readerIndex();
            var p = new SnapshotPacket(SnapshotData.read(b));
            dev.ae2lattice.dev.Perf.addDecode(System.nanoTime() - t0, b.readerIndex() - r0);
            return p;
        }

        void handle(Supplier<NetworkEvent.Context> ctx) {
            DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                    () -> () -> dev.ae2lattice.client.ClientState.accept(data));
        }
    }

    private LatticeNetwork() {}
}
