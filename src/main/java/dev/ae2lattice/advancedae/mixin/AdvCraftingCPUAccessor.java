package dev.ae2lattice.advancedae.mixin;

import net.pedroksl.advanced_ae.common.cluster.AdvCraftingCPU;
import net.pedroksl.advanced_ae.common.cluster.AdvCraftingCPUCluster;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.gen.Accessor;

@Pseudo
@Mixin(value = AdvCraftingCPU.class, remap = false)
public interface AdvCraftingCPUAccessor {
    @Accessor("cluster")
    AdvCraftingCPUCluster ae2lattice$getCluster();
}