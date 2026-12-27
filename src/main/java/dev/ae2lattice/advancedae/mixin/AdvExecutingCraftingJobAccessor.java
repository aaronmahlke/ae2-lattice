package dev.ae2lattice.advancedae.mixin;

import java.util.Map;

import appeng.api.crafting.IPatternDetails;
import appeng.api.stacks.GenericStack;
import appeng.crafting.inv.ListCraftingInventory;
import net.pedroksl.advanced_ae.common.logic.ExecutingCraftingJob;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.gen.Accessor;

@Pseudo
@Mixin(value = ExecutingCraftingJob.class, remap = false)
public interface AdvExecutingCraftingJobAccessor {
    /** Values are ExecutingCraftingJob$TaskProgress (package-private) -> cast to {@link AdvTaskProgressAccessor}. */
    @Accessor("tasks")
    Map<IPatternDetails, Object> ae2lattice$getTasks();

    @Accessor("waitingFor")
    ListCraftingInventory ae2lattice$getWaitingFor();

    @Accessor("finalOutput")
    GenericStack ae2lattice$getFinalOutput();

    @Accessor("remainingAmount")
    long ae2lattice$getRemainingAmount();
}