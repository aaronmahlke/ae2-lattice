package dev.ae2lattice.mixin;

import appeng.api.config.Actionable;
import appeng.api.crafting.IPatternDetails;
import appeng.api.networking.crafting.ICraftingProvider;
import appeng.api.networking.crafting.ICraftingSubmitResult;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.KeyCounter;
import appeng.crafting.execution.CraftingCpuLogic;
import appeng.crafting.execution.ExecutingCraftingJob;
import appeng.me.cluster.implementations.CraftingCPUCluster;
import dev.ae2lattice.Lattice;
import dev.ae2lattice.server.LatticeTracker;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Read-only observation of the crafting CPU. Never changes what AE2 does:
 * the redirect calls the original pushPattern and returns its result untouched.
 */
@Mixin(value = CraftingCpuLogic.class, remap = false)
public abstract class CraftingCpuLogicMixin {
    @Shadow
    @Final
    CraftingCPUCluster cluster;

    @Shadow
    private ExecutingCraftingJob job;

    @Redirect(method = "executeCrafting", at = @At(value = "INVOKE",
            target = "Lappeng/api/networking/crafting/ICraftingProvider;pushPattern(Lappeng/api/crafting/IPatternDetails;[Lappeng/api/stacks/KeyCounter;)Z"))
    private boolean ae2lattice$observePush(ICraftingProvider provider, IPatternDetails details, KeyCounter[] inputs) {
        boolean pushed = provider.pushPattern(details, inputs);
        if (pushed) {
            long t0 = dev.ae2lattice.dev.Perf.ON ? System.nanoTime() : 0;
            try {
                LatticeTracker.onPush(cluster, details, provider);
            } catch (Throwable t) {
                Lattice.LOG.debug("Lattice: failed to record push", t);
            }
            if (dev.ae2lattice.dev.Perf.ON) {
                dev.ae2lattice.dev.Perf.hookNs += System.nanoTime() - t0;
                dev.ae2lattice.dev.Perf.hookCalls++;
            }
        }
        return pushed;
    }

    /**
     * AE2 accepted a new job: note how often each step will run. If this can't be hooked, no progress bars are shown.
     * The * is for AE2 forks (uelm) with several versions of this method, one calling the other; noting it twice is harmless.
     */
    @Inject(method = "trySubmitJob*", at = @At("RETURN"), require = 0)
    private void ae2lattice$observeSubmit(CallbackInfoReturnable<ICraftingSubmitResult> cir) {
        try {
            var result = cir.getReturnValue();
            if (job != null && result != null && result.successful()) LatticeTracker.onSubmit(cluster);
        } catch (Throwable t) {
            Lattice.LOG.debug("Lattice: failed to record a new job", t);
        }
    }

    /** AE2 is finishing the job (success = crafted everything, false = cancelled). Just take a note. */
    @Inject(method = "finishJob", at = @At("HEAD"))
    private void ae2lattice$observeFinish(boolean success, org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        if (job == null) return;
        try {
            var ja = (ExecutingCraftingJobAccessor) job;
            long elapsed = ((CraftingCpuLogic) (Object) this).getElapsedTimeTracker().getElapsedTime();
            LatticeTracker.onFinish(cluster, success, ja.ae2lattice$getFinalOutput(),
                    ja.ae2lattice$getRemainingAmount(), elapsed);
        } catch (Throwable t) {
            Lattice.LOG.debug("Lattice: failed to record job finish", t);
        }
    }

    @Inject(method = "insert", at = @At("HEAD"))
    private void ae2lattice$observeReturn(AEKey what, long amount, Actionable mode, CallbackInfoReturnable<Long> cir) {
        if (mode != Actionable.MODULATE || what == null || job == null || amount <= 0) {
            return;
        }
        long t0 = dev.ae2lattice.dev.Perf.ON ? System.nanoTime() : 0;
        try {
            long waiting = ((ExecutingCraftingJobAccessor) job).ae2lattice$getWaitingFor()
                    .extract(what, amount, Actionable.SIMULATE);
            if (waiting > 0) {
                LatticeTracker.onReturn(cluster, what, Math.min(waiting, amount));
            }
        } catch (Throwable t) {
            Lattice.LOG.debug("Lattice: failed to record return", t);
        }
        if (dev.ae2lattice.dev.Perf.ON) {
            dev.ae2lattice.dev.Perf.hookNs += System.nanoTime() - t0;
            dev.ae2lattice.dev.Perf.hookCalls++;
        }
    }
}
