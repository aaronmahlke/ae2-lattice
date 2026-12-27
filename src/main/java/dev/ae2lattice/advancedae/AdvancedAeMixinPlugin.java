package dev.ae2lattice.advancedae;

import java.nio.file.Files;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.jetbrains.annotations.Nullable;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import net.minecraftforge.fml.loading.LoadingModList;

/**
 * Applies the AdvancedAE mixins only if the mod is installed and everything they and {@link QuantumCpu} use is
 * there. Looks at the class files itself, because a mixin that doesn't fit would fill the log with errors.
 */
public final class AdvancedAeMixinPlugin implements IMixinConfigPlugin {
    private static final String MOD_ID = "advanced_ae";
    private static final String PKG = "net/pedroksl/advanced_ae/common/";
    private static final String CPU = PKG + "cluster/AdvCraftingCPU", CLUSTER = CPU + "Cluster";
    private static final String LOGIC = PKG + "logic/AdvCraftingCPULogic", JOB = PKG + "logic/ExecutingCraftingJob";
    private static final String TIME = PKG + "logic/ElapsedTimeTracker";
    private static final String KEY = "Lappeng/api/stacks/AEKey;", INV = "Lappeng/crafting/inv/ListCraftingInventory;";

    /** Class name, then its members as name + descriptor. */
    private static final String[][] NEEDED = {
            { CPU, "craftingLogic:L" + LOGIC + ";", "cluster:L" + CLUSTER + ";",
                    "getGrid()Lappeng/api/networking/IGrid;", "getLevel()Lnet/minecraft/world/level/Level;" },
            { CLUSTER, "activeCpus:Ljava/util/HashMap;" },
            { LOGIC, "cpu:L" + CPU + ";", "job:L" + JOB + ";", "hasJob()Z", "finishJob(Z)V",
                    "executeCrafting(ILappeng/me/service/CraftingService;Lappeng/api/networking/energy/IEnergyService;"
                            + "Lnet/minecraft/world/level/Level;)I",
                    "insert(" + KEY + "JLappeng/api/config/Actionable;)J", "getElapsedTimeTracker()L" + TIME + ";",
                    "getInventory()" + INV, "getStored(" + KEY + ")J", "getWaitingFor(" + KEY + ")J",
                    "getPendingOutputs(" + KEY + ")J", "getAllWaitingFor(Ljava/util/Set;)V",
                    "getAllItems(Lappeng/api/stacks/KeyCounter;)V" },
            { JOB, "tasks:Ljava/util/Map;", "waitingFor:" + INV, "finalOutput:Lappeng/api/stacks/GenericStack;",
                    "remainingAmount:J" },
            { JOB + "$TaskProgress", "value:J" },
            { TIME, "getElapsedTime()J", "getStartItemCount()J", "getRemainingItemCount()J" },
    };

    private static boolean checked;
    @Nullable
    private static String problem;

    static boolean installed() {
        return LoadingModList.get().getModFileById(MOD_ID) != null;
    }

    /** What's missing in the installed AdvancedAE, or null if it's all there. */
    @Nullable
    static synchronized String problem() {
        if (!checked) {
            checked = true;
            problem = findProblem();
        }
        return problem;
    }

    @Nullable
    private static String findProblem() {
        try {
            var file = LoadingModList.get().getModFileById(MOD_ID).getFile();
            for (var needed : NEEDED) {
                var path = file.findResource(needed[0] + ".class");
                if (!Files.exists(path)) return "no class " + needed[0];
                var node = new ClassNode();
                try (var in = Files.newInputStream(path)) {
                    new ClassReader(in).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                }
                var members = new HashSet<String>();
                for (var f : node.fields) members.add(f.name + ":" + f.desc);
                for (var m : node.methods) members.add(m.name + m.desc);
                for (int i = 1; i < needed.length; i++) {
                    if (!members.contains(needed[i])) return "no " + needed[i] + " in " + needed[0];
                }
            }
            return null;
        } catch (Throwable t) {
            return t.toString();
        }
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        return installed() && problem() == null;
    }

    @Override
    public void onLoad(String mixinPackage) {}

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}
}
