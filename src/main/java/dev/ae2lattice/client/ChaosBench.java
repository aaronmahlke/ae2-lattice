package dev.ae2lattice.client;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import appeng.menu.me.crafting.CraftingStatusMenu;
import dev.ae2lattice.Lattice;
import dev.ae2lattice.dev.StressRig;
import dev.ae2lattice.server.ServerHooks;
import net.minecraft.client.Minecraft;

/**
 * Developer-only (bench marker mode=chaos): does everything to an open tree that could confuse it, and at every
 * checkpoint compares what the client shows with what the server thinks it sent.
 */
final class ChaosBench {
    /** @param until null = run {@code ticks} times; otherwise repeat until true (at most {@code ticks} times) */
    private record Step(String name, int ticks, Runnable each, java.util.function.BooleanSupplier until) {}

    private static final List<Step> STEPS = new ArrayList<>();
    private static final StringBuilder out = new StringBuilder("\n=== chaos " + java.time.LocalDateTime.now().withNano(0) + "\n");
    private static final Random rnd = new Random(7);
    private static int step, tick, failures;

    private static void run(String name, int ticks, Runnable each) {
        STEPS.add(new Step(name, ticks, each, null));
    }

    private static void waitFor(String name, int maxTicks, java.util.function.BooleanSupplier until) {
        STEPS.add(new Step(name, maxTicks, () -> {}, until));
    }

    private static void idle(int ticks) {
        run("", ticks, () -> {});
    }

    private static void server(String op) {
        run("server: " + op, 1, () -> {
            var server = Minecraft.getInstance().getSingleplayerServer();
            server.execute(() -> StressRig.chaos(op));
        });
    }

    private static void shot(String name) {
        run("", 1, () -> {
            var mc = Minecraft.getInstance();
            net.minecraft.client.Screenshot.grab(mc.gameDirectory, "lattice-chaos-" + name + ".png",
                    mc.getMainRenderTarget(), msg -> {});
        });
    }

    private static void expect(String what, java.util.function.BooleanSupplier ok) {
        run("", 1, () -> report(what, ok.getAsBoolean() ? null : "not the case"));
    }

    private static void report(String what, String problem) {
        if (problem != null) failures++;
        out.append(problem == null ? "  ok    " : "  FAIL  ").append(what).append(problem == null ? "" : ": " + problem).append('\n');
        Lattice.LOG.info("Lattice chaos: {} {}", what, problem == null ? "ok" : "FAILED: " + problem);
    }

    /** Stops updates, lets everything in flight arrive, then client and server must agree exactly. */
    private static void check(String after) {
        run("", 1, () -> ServerHooks.devPause = true);
        idle(15);
        run("", 1, () -> {
            var mc = Minecraft.getInstance();
            var m = ClientState.MODEL;
            String problem = GraphCache.broken == GraphCache.DEV_BREAK.isEmpty() && GraphCache.broken ? "the graphics cache gave up"
                    : ServerHooks.devCompare(mc.player.getUUID(), m.hasJob, m.jobUid, m.patterns, m.states, m.keys);
            report("client = server after " + after + " (" + m.states.size() + " steps)", problem);
            ServerHooks.devPause = false;
        });
        idle(5);
    }

    /** Smoothly out until the whole tree is visible and back in, over all levels. */
    private static void sweepZoom(int ticks) {
        double t = 0.5 - 0.5 * Math.cos(tick / (double) ticks * 2 * Math.PI);
        TreeOverlay.benchZoom((float) Math.exp(Math.log(1.1) * (1 - t) + Math.log(0.05) * t), 0.4f, 0.5f);
    }

    /** One look at every level, settled. */
    private static void levels(String when) {
        String[] names = { "close", "medium", "far", "veryfar" };
        float[] zooms = { 1, 0.52f, 0.27f, 0.1f };
        for (int i = 0; i < 4; i++) {
            float z = zooms[i];
            run("", 1, () -> TreeOverlay.benchZoom(z, 0.4f, 0.5f));
            idle(12);
            shot(when + "-" + names[i]);
            expect("the mouse finds every card (" + names[i] + ")", () -> TreeOverlay.benchHoverMisses() == 0);
        }
    }

    private static CraftingStatusMenu menu() {
        var mc = Minecraft.getInstance();
        return mc.player != null && mc.player.containerMenu instanceof CraftingStatusMenu sm ? sm : null;
    }

    private static void selectCpu(int index) {
        var sm = menu();
        if (sm == null || sm.cpuList.cpus().size() <= index) return;
        TreeOverlay.switchCpu(sm, sm.cpuList.cpus().get(index).serial());
    }

    private static int busyCpu() {
        var sm = menu();
        int best = 0;
        long most = -1;
        for (int i = 0; sm != null && i < sm.cpuList.cpus().size(); i++) {
            var job = sm.cpuList.cpus().get(i).currentJob();
            if (job != null && job.amount() > most) {
                most = job.amount();
                best = i;
            }
        }
        return best;
    }

    private static void reload() {
        var mc = Minecraft.getInstance();
        run("reload resources", 1, mc::reloadResourcePacks);
        idle(20);
        waitFor("reload done", 20 * 180, () -> mc.getOverlay() == null);
        idle(40);
    }

    /** The CPU with the small job, or any other one that isn't working on the big job. */
    private static int otherCpu() {
        var cpus = menu() == null ? List.<CraftingStatusMenu.CraftingCpuListEntry>of() : menu().cpuList.cpus();
        int big = busyCpu();
        for (int i = 0; i < cpus.size(); i++) if (i != big && cpus.get(i).currentJob() != null) return i;
        return big == 0 ? 1 : 0;
    }

    private static void plan() {
        var mc = Minecraft.getInstance();
        if (dev.ae2lattice.dev.DevMode.intParam("control", 0) != 0) {
            // is it the tree's fault if a reload runs out of memory? same reload, nothing of Lattice open
            run("close everything", 1, () -> {
                TreeOverlay.benchTree(false);
                mc.player.closeContainer();
            });
            idle(40);
            reload();
            expect("game survived a reload with the tree closed", () -> true);
            return;
        }
        idle(60);
        check("opening");
        run("", 1, () -> TreeOverlay.benchHub());
        idle(5);
        shot("hub");

        if (dev.ae2lattice.dev.DevMode.intParam("missing", 0) != 0) {
            expect("a missing item is shown", () -> TreeOverlay.benchMissing(1) && ClientState.MODEL.anyMissing());
            idle(12);
            shot("missing-close");
            run("", 1, () -> TreeOverlay.benchMissing(0.27f));
            idle(12);
            shot("missing-far");
            server("supply");
            idle(60);
            expect("nothing is missing once it's in storage", () -> !ClientState.MODEL.anyMissing());
            check("supplying a missing item");
        }
        server("names");
        idle(60);
        shot("cpu-names");
        server("unnames");

        run("toggle tree/grid every tick", 60, () -> TreeOverlay.benchTree(tick % 2 == 0));
        run("", 1, () -> TreeOverlay.benchTree(true));
        idle(20);
        check("toggling the view 60x");

        run("random zoom and pan", 200, () -> TreeOverlay.benchCamera(0.3f + rnd.nextFloat() * 2.7f, rnd.nextFloat(), rnd.nextFloat()));
        check("wild zooming");

        run("zoom through all levels", 160, () -> sweepZoom(80));
        run("jump over levels every 2 ticks", 80, () -> {
            if (tick % 2 == 0) TreeOverlay.benchZoom(new float[] { 1, 0.1f, 0.52f, 0.27f }[rnd.nextInt(4)], rnd.nextFloat(), rnd.nextFloat());
        });
        run("zoom out beyond the whole tree", 40, () -> TreeOverlay.benchCamera(0.05f / (1 + tick), 0.5f, 0.5f));
        check("zooming through all levels");
        expect("scrolling out and back in shows the same levels", ZoomLevel::sameBothWays);
        expect("every step knows its total", () -> ClientState.MODEL.patterns.values().stream().allMatch(p -> p.totalRuns() > 0));
        expect("no step finished more runs than it has", () -> ClientState.MODEL.nodes.stream()
                .allMatch(n -> ClientState.MODEL.finishedRuns(n) <= n.totalRuns));
        levels("running");
        run("", 1, () -> TreeOverlay.benchView(true));
        idle(12);
        shot("whole-tree");

        server("job2");
        idle(30);
        run("switch CPU while zooming", 120, () -> {
            sweepZoom(30);
            if (tick % 5 == 0) selectCpu(tick / 5 % 2);
        });
        idle(20);
        check("switching CPUs while zooming");
        run("switch CPU every 2 ticks", 80, () -> {
            int cpus = menu() == null ? 1 : Math.max(1, menu().cpuList.cpus().size());
            if (tick % 2 == 0) selectCpu(tick / 2 % cpus);
        });
        run("", 1, () -> selectCpu(otherCpu()));
        idle(20);
        check("switching CPUs 40x, small job");
        run("", 1, () -> selectCpu(busyCpu()));
        idle(20);
        check("switching back to the big job");
        expect("the big job is shown", () -> ClientState.MODEL.patterns.size() > 100);

        server("job2");
        waitFor("small job shows up", 200, () -> menu() != null && menu().cpuList.cpus().stream().filter(c -> c.currentJob() != null).count() > 1);
        run("", 1, () -> selectCpu(otherCpu()));
        waitFor("small job finishes", 1200, () -> ClientState.lastFinished != null);
        expect("finished job shows its summary", () -> ClientState.lastFinished != null && !ClientState.MODEL.hasJob);
        idle(60);
        shot("finished");
        run("", 1, () -> selectCpu(busyCpu()));
        idle(20);
        check("a job finishing");

        for (int scale : new int[] { 1, 4, 3, 2 }) {
            run("gui scale " + scale, 1, () -> {
                mc.options.guiScale().set(scale);
                mc.resizeDisplay();
            });
            idle(10);
        }
        run("small window", 1, () -> org.lwjgl.glfw.GLFW.glfwSetWindowSize(mc.getWindow().getWindow(), 640, 400));
        idle(20);
        run("big window", 1, () -> org.lwjgl.glfw.GLFW.glfwSetWindowSize(mc.getWindow().getWindow(), 1920, 1080));
        idle(20);
        check("resizing");

        if (dev.ae2lattice.dev.DevMode.intParam("reload", 1) != 0) {
            reload();
            shot("after-reload");
            check("reloading resource packs");
        }

        server("break");
        idle(160);
        check("breaking machines and providers");
        shot("broken");

        for (int i = 0; i < 6; i++) {
            run("close", 1, () -> mc.player.closeContainer());
            idle(1 + i * 3);
            server("open");
            waitFor("reopen", 100, () -> menu() != null);
            idle(i * 4);
        }
        idle(40);
        run("", 1, () -> selectCpu(busyCpu()));
        idle(20);
        check("closing and reopening 6x");

        server("cancel");
        idle(40);
        expect("cancelled job is gone", () -> !ClientState.MODEL.hasJob);
        check("cancelling");
        shot("cancelled");
    }

    /** @return true when done */
    static boolean tick() {
        if (STEPS.isEmpty()) plan();
        if (step >= STEPS.size()) {
            out.append(failures == 0 ? "  ALL GOOD" : "  " + failures + " FAILED").append('\n').append("  ")
                    .append(ServerHooks.devVerifyResult()).append('\n');
            return true;
        }
        var s = STEPS.get(step);
        if (tick == 0 && !s.name.isEmpty()) Lattice.LOG.info("Lattice chaos: {}", s.name);
        try {
            s.each.run();
        } catch (Throwable t) {
            Lattice.LOG.error("Lattice chaos: step failed", t);
            report(s.name.isEmpty() ? "step " + step : s.name, t.toString());
            tick = s.ticks;
        }
        tick++;
        boolean met = s.until != null && s.until.getAsBoolean();
        if (tick >= s.ticks || met) {
            if (s.until != null && !met) report(s.name, "didn't happen in time");
            tick = 0;
            step++;
        }
        return false;
    }

    static String result() {
        return out.toString();
    }

    private ChaosBench() {}
}
