package dev.ae2lattice.client;

import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.GenericStack;
import appeng.client.gui.me.crafting.CraftingCPUScreen;
import dev.ae2lattice.Lattice;
import dev.ae2lattice.dev.DevMode;
import dev.ae2lattice.dev.Perf;
import dev.ae2lattice.dev.StressRig;
import dev.ae2lattice.net.SnapshotData;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;

import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * Developer-only benchmark. Off unless started with -Dae2lattice.bench=true or the marker file exists (see DevMode).
 * <ul>
 * <li>{@code mode=synthetic} (default): a fake job on a bench screen, client drawing only.</li>
 * <li>{@code mode=world}: in a singleplayer world, builds a real AE2 stress rig ({@link StressRig}) with
 * {@code steps} patterns, opens the crafting status screen and measures server and client cost in several views.</li>
 * </ul>
 * Results are appended to {@code lattice-perf.txt} in the game directory, then the game quits.
 */
public final class LatticeBench {
    public static final boolean ENABLED = DevMode.ENABLED;

    private static boolean started;
    private static int waitTicks;

    public static void init() {
        if (!ENABLED) return;
        try {
            Files.deleteIfExists(DevMode.MARKER);
        } catch (Exception ignored) {
        }
        boolean world = !DevMode.param("mode", "synthetic").equals("synthetic");
        MinecraftForge.EVENT_BUS.addListener((TickEvent.RenderTickEvent e) -> {
            if (e.phase == TickEvent.Phase.START) Frames.frame();
        });
        if (world) {
            MinecraftForge.EVENT_BUS.addListener((TickEvent.ClientTickEvent e) -> {
                if (e.phase == TickEvent.Phase.END) WorldBench.tick();
            });
            return;
        }
        MinecraftForge.EVENT_BUS.addListener((TickEvent.ClientTickEvent e) -> {
            if (e.phase != TickEvent.Phase.END || started) return;
            var mc = Minecraft.getInstance();
            if (mc.getOverlay() != null) return;                     // still loading
            waitTicks++;
            if (mc.screen instanceof TitleScreen || waitTicks > 20 * 120) {
                started = true;
                mc.setScreen(new BenchScreen());
            }
        });
    }

    // ---------------------------------------------------------------------------------------------
    // frame time recording

    static final class Frames {
        static long last;
        static long[] buf = new long[1 << 16];
        static int n;
        static boolean recording;

        static void frame() {
            long now = System.nanoTime();
            if (recording && last != 0 && n < buf.length) buf[n++] = now - last;
            last = now;
        }

        static void start() {
            n = 0;
            recording = true;
        }

        static long[] stop() {
            recording = false;
            var a = Arrays.copyOf(buf, n);
            Arrays.sort(a);
            return a;
        }

        static double pct(long[] a, double p) {
            if (a.length == 0) return 0;
            return a[Math.min(a.length - 1, (int) Math.floor(p * (a.length - 1)))] / 1e6;
        }
    }

    private static void applyBenchOptions() {
        var mc = Minecraft.getInstance();
        mc.options.enableVsync().set(false);
        mc.getWindow().updateVsync(false);
        mc.options.framerateLimit().set(260);
        mc.getWindow().setFramerateLimit(260);
        mc.options.pauseOnLostFocus = false;
        int bw = DevMode.intParam("w", 1920), bh = DevMode.intParam("h", 1080);
        org.lwjgl.glfw.GLFW.glfwSetWindowSize(mc.getWindow().getWindow(), bw, bh);
        mc.options.guiScale().set(DevMode.intParam("gui", 2));
        mc.resizeDisplay();
    }

    private static void write(String text) {
        var mc = Minecraft.getInstance();
        try {
            Files.writeString(mc.gameDirectory.toPath().resolve("lattice-perf.txt"), text,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ex) {
            Lattice.LOG.warn("Lattice bench: couldn't write result", ex);
        }
        Lattice.LOG.info("Lattice bench result:\n{}", text);
    }

    // ---------------------------------------------------------------------------------------------
    // world mode

    static final class WorldBench {
        private static final String[] NAMES = { "grid view (tree closed)", "tree, fit all", "tree, 100%", "tree, 100% panning", "tree, at the biggest step",
                "medium", "far", "very far, whole tree", "changing levels" };
        /** Zooms of the last phase (at GUI scale 2), 0 = the whole tree. Passes every limit in both directions, and all at once. */
        private static final float[] LEVELS = { 1, 0.52f, 0.27f, 0.1f, 0.27f, 0.52f, 1, 0, 0.52f, 0 };
        /** Half of the changes come while the one before is still moving. */
        private static final int[] LEVEL_TICKS = { 12, 3 };
        private static int levelIndex, levelWait;

        private static void changeLevel() {
            if (--levelWait > 0) return;
            float z = LEVELS[levelIndex % LEVELS.length];
            levelWait = LEVEL_TICKS[levelIndex / LEVELS.length % 2];
            levelIndex++;
            if (z == 0) TreeOverlay.benchView(true);
            else TreeOverlay.benchZoom(z, 0.3f, 0.5f);
        }
        private static final long WARM_NS = 4_000_000_000L;
        private static final long MEASURE_NS = (long) (DevMode.intParam("seconds", 15) * 1e9);
        private static int state, ticks, phase = -1, lastCount = -1, stableTicks;
        private static long phaseStart, serverTick0, measureStart;
        private static boolean measuring;
        private static final StringBuilder out = new StringBuilder();

        static void tick() {
            var mc = Minecraft.getInstance();
            ticks++;
            switch (state) {
                case 0 -> {
                    if (mc.level == null || mc.player == null || mc.getSingleplayerServer() == null) return;
                    if (ticks < 100) return;
                    applyBenchOptions();
                    int steps = DevMode.intParam("steps", 1000);
                    var server = mc.getSingleplayerServer();
                    var uuid = mc.player.getUUID();
                    server.execute(() -> StressRig.start(server.getPlayerList().getPlayer(uuid), steps));
                    state = 1;
                    ticks = 0;
                }
                case 1 -> {
                    if (ticks % 100 == 0) Lattice.LOG.info("Lattice bench: rig status: {}", StressRig.status);
                    if (StressRig.status.startsWith("failed") || ticks > 20 * 60 * 10) {
                        write("FAILED: " + StressRig.status + "\n");
                        finish();
                        return;
                    }
                    if (!StressRig.ready || !(mc.screen instanceof CraftingCPUScreen<?>)) return;
                    TreeOverlay.benchTree(true);
                    var m = ClientState.MODEL;
                    // wait until AE2 has pushed into most steps once (structure grows as steps are first seen)
                    if (!m.hasJob) return;
                    if (m.patterns.size() != lastCount) {
                        lastCount = m.patterns.size();
                        stableTicks = 0;
                        return;
                    }
                    if (++stableTicks < 100 && m.patterns.size() < StressRig.expectedSteps) return;
                    if (DevMode.param("mode", "").equals("chaos")) {
                        state = 3;
                        return;
                    }
                    if (VideoBench.wanted()) {
                        state = 4;
                        return;
                    }
                    out.append("\n=== ").append(DevMode.param("label", "run")).append("  ")
                            .append(java.time.LocalDateTime.now().withNano(0)).append('\n')
                            .append("steps ").append(StressRig.expectedSteps).append(" (")
                            .append(m.patterns.size()).append(" in tree), cards ").append(m.nodes.size())
                            .append(", lines ").append(m.edges.size()).append(", window ")
                            .append(mc.getWindow().getWidth()).append('x').append(mc.getWindow().getHeight())
                            .append(" gui ").append(mc.getWindow().getGuiScale()).append('\n');
                    out.append(String.format("%-26s %7s %7s %7s %7s %7s | %8s %8s %8s %8s | %8s %8s %8s %8s %8s%n",
                            "phase", "fps", "avg", "p50", "p99", "max", "overlay", "ovl max", "apply/s", "decode/s",
                            "srv/tick", "build/t", "enc/t", "hooks/t", "KB/pkt"));
                    state = 2;
                    nextPhase();
                }
                case 2 -> {
                    var server = mc.getSingleplayerServer();
                    long now = System.nanoTime();
                    if (phase == 8) changeLevel();
                    if (!measuring && now - phaseStart > WARM_NS) {
                        measuring = true;
                        Perf.reset();
                        Frames.start();
                        measureStart = now;
                        serverTick0 = server.getTickCount();
                    } else if (measuring && now - measureStart > MEASURE_NS) {
                        var a = Frames.stop();
                        double secs = (now - measureStart) / 1e9;
                        long ticksRun = Math.max(1, server.getTickCount() - serverTick0);
                        double sum = 0;
                        for (long v : a) sum += v;
                        out.append(String.format("%-26s %7.1f %7.2f %7.2f %7.2f %7.2f | %8.3f %8.2f %8.2f %8.2f | %8.3f %8.3f %8.3f %8.3f %8.1f%n",
                                NAMES[phase], a.length / secs, a.length == 0 ? 0 : sum / a.length / 1e6,
                                Frames.pct(a, 0.5), Frames.pct(a, 0.99), Frames.pct(a, 1.0),
                                a.length == 0 ? 0 : Perf.overlayNs / 1e6 / a.length, Perf.overlayMaxNs / 1e6,
                                Perf.applyNs / 1e6 / secs, Perf.decodeNs / 1e6 / secs,
                                Perf.serverTickNs / 1e6 / ticksRun, Perf.buildNs / 1e6 / ticksRun,
                                Perf.encodeNs / 1e6 / ticksRun, Perf.hookNs / 1e6 / ticksRun,
                                Perf.packetsSent == 0 ? 0 : Perf.bytesSent / 1024.0 / Perf.packetsSent));
                        // to compare the picture before/after a change
                        net.minecraft.client.Screenshot.grab(mc.gameDirectory, "lattice-"
                                + DevMode.param("label", "run").replaceAll("[^A-Za-z0-9]+", "_") + "-" + phase + ".png",
                                mc.getMainRenderTarget(), msg -> {});
                        out.append("      level: ").append(TreeOverlay.benchLevel()).append('\n');
                        if (Perf.SECTIONS) out.append(Perf.sections(ticksRun)).append(Perf.frameSections(Math.max(1, a.length)))
                                .append("    visible: ").append(TreeOverlay.benchVisible()).append('\n');
                        out.append(String.format("      worst single server tick: %.1f ms%n", Perf.serverMaxNs / 1e6));
                        net.minecraft.client.Screenshot.grab(mc.gameDirectory, "lattice-view-" + DevMode.param("side", "x") + "-" + phase + ".png", mc.getMainRenderTarget(), msg -> {});
                        Lattice.LOG.info("Lattice bench: {} done", NAMES[phase]);
                        nextPhase();
                    }
                }
                case 3 -> {
                    if (!ChaosBench.tick()) return;
                    write(ChaosBench.result());
                    finish();
                }
                case 4 -> {
                    if (!VideoBench.tick()) return;
                    write("video done: " + DevMode.param("video", "") + "\n");
                    finish();
                }
                case 5 -> opening();
                default -> {}
            }
        }

        private static int openTick;

        /** Closes and opens the tree five times: how bad is the hitch? */
        private static void opening() {
            int c = openTick++ % 80;
            if (c == 0) TreeOverlay.benchTree(false);
            if (c == 39) {
                Perf.reset();
                Frames.start();
                TreeOverlay.benchTree(true);
            }
            if (c == 79) {
                var a = Frames.stop();
                out.append(String.format("opening the tree: worst frame %.1f ms, worst server tick %.1f ms%n", Frames.pct(a, 1.0), Perf.serverMaxNs / 1e6));
                if (openTick >= 400) {
                    state = 6;
                    write(out.toString());
                    finish();
                }
            }
        }

        private static void nextPhase() {
            phase++;
            measuring = false;
            phaseStart = System.nanoTime();
            if (phase >= NAMES.length) {
                state = 5;
                return;
            }
            TreeOverlay.benchTree(phase != 0);
            TreeOverlay.benchPan = phase == 3;
            if (phase >= 1) TreeOverlay.benchView(phase == 1);
            if (phase == 4) TreeOverlay.benchHub();
            if (phase == 5) TreeOverlay.benchZoom(0.52f, 0.3f, 0.5f);
            if (phase == 6) TreeOverlay.benchZoom(0.27f, 0.3f, 0.5f);
            if (phase == 7) TreeOverlay.benchView(true);
        }

        private static void finish() {
            state = 99;
            var mc = Minecraft.getInstance();
            var server = mc.getSingleplayerServer();
            if (server != null) server.execute(StressRig::finish);
            mc.execute(mc::stop);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // synthetic mode (client drawing only)

    private static final boolean[] FIT = { true, false, true, false };
    private static final boolean[] LIVE = { true, true, false, false };
    private static final String[] NAMES = { "live zoomed out", "live 100%", "cached zoomed out", "cached 100%" };
    private static final long WARMUP_NS = 2_000_000_000L, MEASURE_NS = 6_000_000_000L;

    static final class BenchScreen extends Screen {
        private int phase = -1;
        private long phaseStart, frames;
        private final StringBuilder out = new StringBuilder();
        private int initFrames;

        BenchScreen() {
            super(Component.literal("Lattice bench"));
        }

        @Override
        protected void init() {
            if (phase >= 0 || initFrames > 0) return;
            initFrames = 1;
            applyBenchOptions();
            ClientState.accept(syntheticJob(DevMode.intParam("size", 1)));
            TreeOverlay.benchActive = true;
            out.append("\n=== synthetic ").append(DevMode.param("label", "run")).append('\n')
                    .append("tree: ").append(ClientState.MODEL.nodes.size()).append(" cards, ")
                    .append(ClientState.MODEL.edges.size()).append(" lines (menu FPS is capped at 60: ms/frame is the number)\n");
        }

        private void next() {
            phase++;
            if (phase >= FIT.length) {
                finish();
                return;
            }
            TreeOverlay.benchView(FIT[phase]);
            TreeOverlay.benchNow = 123_456;
            GraphCache.broken = LIVE[phase];
            phaseStart = System.nanoTime();
            frames = 0;
            Perf.reset();
        }

        @Override
        public void render(GuiGraphics g, int mx, int my, float pt) {
            if (phase < 0) {
                if (initFrames > 0 && ++initFrames > 30) next();
                return;
            }
            if (phase >= FIT.length) return;
            long t = System.nanoTime() - phaseStart;
            if (t > WARMUP_NS) frames++;
            else Perf.overlayNs = 0;
            if (t > WARMUP_NS + MEASURE_NS) {
                String line = String.format("%-20s tree drawing %7.3f ms/frame%n", NAMES[phase],
                        frames == 0 ? 0 : Perf.overlayNs / 1e6 / frames);
                out.append(line);
                var mc = Minecraft.getInstance();
                net.minecraft.client.Screenshot.grab(mc.gameDirectory, "lattice-pixels-" + DevMode.param("label", "run")
                        .replaceAll("[^A-Za-z0-9]+", "_") + "-" + phase + ".png", mc.getMainRenderTarget(), msg -> {});
                next();
            }
        }

        private void finish() {
            TreeOverlay.benchActive = false;
            write(out.toString());
            Minecraft.getInstance().stop();
        }

        @Override
        public boolean shouldCloseOnEsc() {
            return false;
        }
    }

    /** A deterministic fake job shaped like a GregTech circuit tree; {@code scale} multiplies its width. */
    private static SnapshotData syntheticJob(int scale) {
        var rnd = new Random(42);
        List<Item> pool = new ArrayList<>();
        for (var it : BuiltInRegistries.ITEM) if (it != Items.AIR) pool.add(it);
        int[] perRank = {18, 20, 22, 18, 12, 8, 4, 2, 1};
        for (int i = 0; i < perRank.length - 1; i++) perRank[i] *= Math.max(1, scale);
        int next = 0;
        var d = new SnapshotData();
        d.hasJob = true;
        d.jobUid = 4242;
        d.structure = new ArrayList<>();
        List<AEItemKey> prev = new ArrayList<>();
        for (int i = 0; i < 16 * Math.max(1, scale); i++) prev.add(AEItemKey.of(pool.get(next++ % pool.size())));
        int id = 0;
        AEItemKey last = null;
        for (int r = 0; r < perRank.length; r++) {
            List<AEItemKey> made = new ArrayList<>();
            for (int k = 0; k < perRank[r]; k++) {
                var outKey = AEItemKey.of(pool.get(next++ % pool.size()));
                List<GenericStack> ins = new ArrayList<>();
                int nIn = r == perRank.length - 1 ? Math.min(prev.size(), 40) : 2 + rnd.nextInt(3);
                for (int j = 0; j < nIn && j < prev.size(); j++) {
                    var in = r == perRank.length - 1 ? prev.get(j) : prev.get(rnd.nextInt(prev.size()));
                    if (ins.stream().noneMatch(s -> s.what().equals(in))) ins.add(new GenericStack(in, 1 + rnd.nextInt(16)));
                }
                d.structure.add(new SnapshotData.PatternInfo(id, List.of(new GenericStack(outKey, 1)), ins, id % 7 == 0 ? 0 : 10 + id % 5));
                boolean busy = rnd.nextInt(3) == 0;
                var m = new SnapshotData.MachineInfo(new BlockPos(id, 64, 0), Level.OVERWORLD.location(),
                        new ItemStack(Items.BLAST_FURNACE), Component.literal("Electric Blast Furnace EBF"),
                        busy ? SnapshotData.MachineState.WORKING : SnapshotData.MachineState.IDLE,
                        busy ? 40 + rnd.nextInt(100) : 0, busy ? 200 : 0, null,
                        SnapshotData.Target.THIS_STEP, ItemStack.EMPTY, List.of(), List.of(), null);
                d.states.add(new SnapshotData.PatternState(id, 1 + rnd.nextInt(8), busy ? 2 : 0, 0, List.of(m), null));
                d.keys.add(new SnapshotData.KeyState(outKey, rnd.nextInt(4), busy ? 2 : 0, rnd.nextInt(6)));
                made.add(outKey);
                last = outKey;
                id++;
            }
            if (r < 2) prev.addAll(made);
            else prev = made;
        }
        d.finalOutput = new GenericStack(last, 1);
        d.remainingAmount = 1;
        return d;
    }

    private LatticeBench() {}
}
