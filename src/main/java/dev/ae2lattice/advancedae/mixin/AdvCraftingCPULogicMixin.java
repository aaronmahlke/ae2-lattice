package dev.ae2lattice.advancedae.mixin;

import appeng.api.config.Actionable;
import appeng.api.crafting.IPatternDetails;
import appeng.api.networking.crafting.ICraftingProvider;
import appeng.api.networking.crafting.ICraftingSubmitResult;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.KeyCounter;
import dev.ae2lattice.Lattice;
import dev.ae2lattice.dev.Perf;
import dev.ae2lattice.server.LatticeTracker;
import net.pedroksl.advanced_ae.common.cluster.AdvCraftingCPU;
import net.pedroksl.advanced_ae.common.logic.AdvCraftingCPULogic;
import net.pedroksl.advanced_ae.common.logic.ExecutingCraftingJob;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * The same read-only observation as {@link dev.ae2lattice.mixin.CraftingCpuLogicMixin}, for AdvancedAE's copy of
 * that class. Optional (require = 0): if another mod is in the way, only the animations are missing.
 */
@Pseudo
@Mixin(value = AdvCraftingCPULogic.class, remap = false)
public abstract class AdvCraftingCPULogicMixin {
    @Shadow
    @Final
    AdvCraftingCPU cpu;

    @Shadow
    private ExecutingCraftingJob job;

    @Redirect(method = "executeCrafting", require = 0, at = @At(value = "INVOKE",
            target = "Lappeng/api/networking/crafting/ICraftingProvider;pushPattern(Lappeng/api/crafting/IPatternDetails;[Lappeng/api/stacks/KeyCounter;)Z"))
    private boolean ae2lattice$observePush(ICraftingProvider provider, IPatternDetails details, KeyCounter[] inputs) {
        boolean pushed = provider.pushPattern(details, inputs);
        if (pushed) {
            long t0 = Perf.ON ? System.nanoTime() : 0;
            try {
                LatticeTracker.pushed(cpu, job, details, provider);
            } catch (Throwable t) {
                Lattice.LOG.debug("Lattice: failed to record push", t);
            }
            if (Perf.ON) {
                Perf.hookNs += System.nanoTime() - t0;
                Perf.hookCalls++;
            }
        }
        return pushed;
    }

    @Inject(method = "trySubmitJob", require = 0, at = @At("RETURN"))
    private void ae2lattice$observeSubmit(CallbackInfoReturnable<ICraftingSubmitResult> cir) {
        try {
            var result = cir.getReturnValue();
            if (job == null || result == null || !result.successful()) return;
            LatticeTracker.submitted(cpu, job, ((AdvExecutingCraftingJobAccessor) job).ae2lattice$getTasks(),
                    task -> ((AdvTaskProgressAccessor) task).ae2lattice$getValue());
        } catch (Throwable t) {
            Lattice.LOG.debug("Lattice: failed to record a new job", t);
        }
    }

    @Inject(method = "finishJob", require = 0, at = @At("HEAD"))
    private void ae2lattice$observeFinish(boolean success, CallbackInfo ci) {
        if (job == null) return;
        try {
            var ja = (AdvExecutingCraftingJobAccessor) job;
            long elapsed = ((AdvCraftingCPULogic) (Object) this).getElapsedTimeTracker().getElapsedTime();
            LatticeTracker.finished(cpu, ((AdvCraftingCPUAccessor) cpu).ae2lattice$getCluster(), success,
                    ja.ae2lattice$getFinalOutput(), ja.ae2lattice$getRemainingAmount(), elapsed);
        } catch (Throwable t) {
            Lattice.LOG.debug("Lattice: failed to record job finish", t);
        }
    }

    @Inject(method = "insert", require = 0, at = @At("HEAD"))
    private void ae2lattice$observeReturn(AEKey what, long amount, Actionable mode, CallbackInfoReturnable<Long> cir) {
        if (mode != Actionable.MODULATE || what == null || job == null || amount <= 0) {
            return;
        }
        long t0 = Perf.ON ? System.nanoTime() : 0;
        try {
            long waiting = ((AdvExecutingCraftingJobAccessor) job).ae2lattice$getWaitingFor()
                    .extract(what, amount, Actionable.SIMULATE);
            if (waiting > 0) {
                LatticeTracker.returned(cpu, job, what, Math.min(waiting, amount));
            }
        } catch (Throwable t) {
            Lattice.LOG.debug("Lattice: failed to record return", t);
        }
        if (Perf.ON) {
            Perf.hookNs += System.nanoTime() - t0;
            Perf.hookCalls++;
        }
    }
}