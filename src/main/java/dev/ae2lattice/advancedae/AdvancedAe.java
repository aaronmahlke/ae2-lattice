package dev.ae2lattice.advancedae;

import java.util.List;

import org.jetbrains.annotations.Nullable;

import appeng.me.service.CraftingService;
import appeng.menu.me.crafting.CraftingCPUMenu;
import dev.ae2lattice.Lattice;
import dev.ae2lattice.server.CpuView;

/** The only door to AdvancedAE support. Safe to use without the mod: nothing here refers to its classes. */
public final class AdvancedAe {
    private static volatile boolean active;

    /** Once at startup, so a version we don't understand is reported there and not in the middle of a craft. */
    public static void init() {
        if (!AdvancedAeMixinPlugin.installed()) return;
        var problem = AdvancedAeMixinPlugin.problem();
        if (problem == null) {
            try {
                QuantumCpu.check();
                active = true;
                Lattice.LOG.info("Lattice: AdvancedAE found, Quantum Computers are supported");
                return;
            } catch (Throwable t) {
                problem = String.valueOf(t.getCause() != null ? t.getCause() : t);
            }
        }
        Lattice.LOG.warn("Lattice: this AdvancedAE version isn't supported, the tree can't show jobs on Quantum "
                + "Computers ({}). AE2's own crafting CPUs are not affected.", problem);
    }

    /** The Quantum Computer CPU a crafting status menu shows; null if it shows one of AE2's own CPUs or none. */
    @Nullable
    public static CpuView selected(CraftingCPUMenu menu) {
        return active ? QuantumCpu.selected(menu) : null;
    }

    /** All Quantum Computer CPUs with a job, in the order they're offered returned items (after all of AE2's CPUs). */
    public static List<CpuView> cpus(CraftingService service) {
        return active ? QuantumCpu.all(service) : List.of();
    }

    private AdvancedAe() {}
}
