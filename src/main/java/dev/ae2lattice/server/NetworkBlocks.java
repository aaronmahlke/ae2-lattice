package dev.ae2lattice.server;

import org.jetbrains.annotations.Nullable;

import appeng.api.implementations.blockentities.IChestOrDrive;
import appeng.api.implementations.blockentities.ICraftingMachine;
import appeng.api.implementations.blockentities.IWirelessAccessPoint;
import appeng.api.parts.IPartHost;
import appeng.api.storage.IStorageProvider;
import appeng.blockentity.crafting.CraftingBlockEntity;
import appeng.blockentity.misc.CellWorkbenchBlockEntity;
import appeng.blockentity.networking.ControllerBlockEntity;
import appeng.blockentity.networking.CreativeEnergyCellBlockEntity;
import appeng.blockentity.networking.CrystalResonanceGeneratorBlockEntity;
import appeng.blockentity.networking.EnergyAcceptorBlockEntity;
import appeng.blockentity.networking.EnergyCellBlockEntity;
import appeng.blockentity.qnb.QuantumBridgeBlockEntity;
import appeng.blockentity.spatial.SpatialAnchorBlockEntity;
import appeng.blockentity.spatial.SpatialIOPortBlockEntity;
import appeng.blockentity.spatial.SpatialPylonBlockEntity;
import appeng.blockentity.storage.IOPortBlockEntity;
import appeng.helpers.InterfaceLogicHost;
import appeng.helpers.patternprovider.PatternContainer;
import net.minecraft.world.level.block.entity.BlockEntity;

/**
 * Tells AE2 network blocks, which only store or move items, from machines. Goes by AE2's types, so blocks of other
 * mods that build on them (ExtendedAE, MEGA Cells, ...) count too. AE2's real machines (molecular assembler,
 * inscriber, charger, ...) are not in here.
 */
final class NetworkBlocks {

    static boolean isNetworkBlock(@Nullable BlockEntity be) {
        if (be == null || be instanceof ICraftingMachine) return false;
        return be instanceof IPartHost // cables and everything attached to them
                || be instanceof InterfaceLogicHost
                || be instanceof PatternContainer // pattern providers
                || be instanceof IChestOrDrive || be instanceof IStorageProvider
                || be instanceof ControllerBlockEntity
                || be instanceof EnergyCellBlockEntity || be instanceof CreativeEnergyCellBlockEntity
                || be instanceof EnergyAcceptorBlockEntity || be instanceof CrystalResonanceGeneratorBlockEntity
                || be instanceof CraftingBlockEntity
                || be instanceof IWirelessAccessPoint || be instanceof QuantumBridgeBlockEntity
                || be instanceof IOPortBlockEntity || be instanceof CellWorkbenchBlockEntity
                || be instanceof SpatialIOPortBlockEntity || be instanceof SpatialPylonBlockEntity
                || be instanceof SpatialAnchorBlockEntity;
    }

    private NetworkBlocks() {}
}
