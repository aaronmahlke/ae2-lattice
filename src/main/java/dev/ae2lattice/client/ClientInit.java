package dev.ae2lattice.client;

import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.common.MinecraftForge;

public final class ClientInit {
    public static void init() {
        MinecraftForge.EVENT_BUS.register(TreeOverlay.class);
        MinecraftForge.EVENT_BUS.register(Highlighter.class);
        LatticeBench.init();
        MinecraftForge.EVENT_BUS.addListener((ClientPlayerNetworkEvent.LoggingOut e) -> ClientState.reset());
        net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext.get().getModEventBus().addListener(
                (net.minecraftforge.client.event.RegisterClientTooltipComponentFactoriesEvent e) ->
                        e.register(IconLine.class, IconLine.Client::new));
        // new textures, models or fonts: forget everything built from the old ones
        net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext.get().getModEventBus().addListener(
                (net.minecraftforge.client.event.RegisterClientReloadListenersEvent e) -> e.registerReloadListener(
                        (net.minecraft.server.packs.resources.ResourceManagerReloadListener) rm -> TreeOverlay.clearCache()));
    }

    private ClientInit() {}
}
