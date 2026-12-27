package dev.ae2lattice.advancedae.mixin;

import java.util.HashMap;
import java.util.UUID;

import net.pedroksl.advanced_ae.common.cluster.AdvCraftingCPU;
import net.pedroksl.advanced_ae.common.cluster.AdvCraftingCPUCluster;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.gen.Accessor;

@Pseudo
@Mixin(value = AdvCraftingCPUCluster.class, remap = false)
public interface AdvCraftingCPUClusterAccessor {
    @Accessor("activeCpus")
    HashMap<UUID, AdvCraftingCPU> ae2lattice$getActiveCpus();
}