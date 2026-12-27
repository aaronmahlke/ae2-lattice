package dev.ae2lattice.client;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.WritableByteChannel;
import java.util.concurrent.ArrayBlockingQueue;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.system.MemoryUtil;

import dev.ae2lattice.Lattice;
import dev.ae2lattice.dev.DevMode;
import dev.ae2lattice.dev.Perf;
import net.minecraft.client.Minecraft;
import net.minecraftforge.client.event.ScreenEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.EventPriority;

/**
 * Developer-only (bench marker video=file.mp4, ffmpeg=path): films the tree with a fixed camera path and live numbers.
 * Frames are read from the game itself and piped to ffmpeg in real time, so stutter shows up as stutter.
 */
final class VideoBench {
    /** camera=levels: through all zoom levels and back, once in each theme, without numbers. */
    private static final boolean LEVELS = DevMode.param("camera", "").equals("levels");
    private static final int FPS = LEVELS ? 60 : 30;
    /** Seconds and zoom (at GUI scale 2); in between it zooms evenly. */
    private static final double[][] PATH = { { 0, 1 }, { 1.5, 1 }, { 2.7, 0.5 }, { 4.2, 0.5 }, { 5.2, 0.27 }, { 6.7, 0.27 },
            { 7.9, 0.11 }, { 9.4, 0.11 }, { 12.4, 1 }, { 13.5, 1 } };
    private static final double LOOP = PATH[PATH.length - 1][0], LENGTH = LEVELS ? 2 * LOOP : 24;
    private static boolean switched;
    private static long repeated;

    private record Frame(ByteBuffer pixels, int times) {}

    private static boolean started, done;
    private static Process ffmpeg;
    private static int w, h;
    private static long start, written;
    private static final ArrayBlockingQueue<ByteBuffer> free = new ArrayBlockingQueue<>(6);
    private static final ArrayBlockingQueue<Frame> full = new ArrayBlockingQueue<>(8);
    private static Thread writer;

    // numbers on screen
    private static long statAt, statFrames, statServerNs, statTicks, statBytes, statOverlayNs;
    private static String[] lines = { "", "", "", "", "" };

    static boolean wanted() {
        return !DevMode.param("video", "").isEmpty();
    }

    /** Client tick. @return true when the film is finished */
    static boolean tick() {
        if (started) return done;
        started = true;
        try {
            var target = Minecraft.getInstance().getMainRenderTarget();
            w = target.width;
            h = target.height;
            var out = new File(DevMode.param("video", ""));
            out.getParentFile().mkdirs();
            ffmpeg = new ProcessBuilder(DevMode.param("ffmpeg", "ffmpeg"), "-y", "-loglevel", "error", "-f", "rawvideo", "-pix_fmt", "rgba",
                    "-s", w + "x" + h, "-r", String.valueOf(FPS), "-i", "-", "-vf", "vflip,crop=trunc(iw/2)*2:trunc(ih/2)*2",
                    "-c:v", "libx264", "-preset", "veryfast", "-crf", "20", "-pix_fmt", "yuv420p", "-movflags", "+faststart",
                    out.getPath()).redirectErrorStream(true).redirectOutput(new File(out.getPath() + ".log")).start();
            for (int i = 0; i < 6; i++) free.add(MemoryUtil.memAlloc(w * h * 4));
            writer = new Thread(VideoBench::write, "Lattice video");
            writer.start();
        } catch (Exception e) {
            Lattice.LOG.error("Lattice video: can't start", e);
            return done = true;
        }
        start = statAt = System.nanoTime();
        MinecraftForge.EVENT_BUS.addListener((TickEvent.RenderTickEvent e) -> {
            if (done) return;
            if (e.phase == TickEvent.Phase.START) camera();
            else capture();
        });
        MinecraftForge.EVENT_BUS.addListener(EventPriority.LOWEST, (ScreenEvent.Render.Post e) -> {
            if (!done && !LEVELS) numbers(e.getGuiGraphics());
        });
        return false;
    }

    private static double seconds() {
        return (System.nanoTime() - start) / 1e9;
    }

    private static float ease(double t) {
        t = Math.max(0, Math.min(1, t));
        return (float) (t * t * (3 - 2 * t));
    }

    /** zoomed out - zoom in - pan around - zoom out */
    private static void camera() {
        double t = seconds();
        if (LEVELS) {
            if (t >= LOOP && !switched) {
                switched = true;
                TreeOverlay.switchTheme();
            }
            t %= LOOP;
            int i = 1;
            while (i < PATH.length - 1 && t > PATH[i][0]) i++;
            double[] a = PATH[i - 1], b = PATH[i];
            float part = ease((t - a[0]) / (b[0] - a[0]));
            TreeOverlay.benchZoom((float) (a[1] * Math.pow(b[1] / a[1], part)), 0.5f, 0.5f);
            return;
        }
        float near = ease((t - 5) / 3) - ease((t - 18) / 3);
        double pan = Math.max(0, Math.min(10, t - 8));
        TreeOverlay.benchCamera(0.3f + 0.7f * near, 0.38f + 0.14f * (float) Math.sin(pan * Math.PI / 5),
                0.5f + 0.02f * (float) Math.sin(pan * Math.PI / 2.5));
    }

    private static void numbers(net.minecraft.client.gui.GuiGraphics g) {
        var mc = Minecraft.getInstance();
        long now = System.nanoTime();
        statFrames++;
        if (now - statAt > 500_000_000L && mc.getSingleplayerServer() != null) {
            double secs = (now - statAt) / 1e9;
            long ticks = mc.getSingleplayerServer().getTickCount();
            lines = new String[] { DevMode.param("title", "Lattice") + "  -  " + ClientState.MODEL.patterns.size() + " steps",
                    String.format(java.util.Locale.ROOT, "Drawing the tree: %.1f ms per frame", (Perf.overlayNs - statOverlayNs) / 1e6 / statFrames),
                    String.format(java.util.Locale.ROOT, "Server, per tick: %.1f ms", (Perf.serverTickNs - statServerNs) / 1e6 / Math.max(1, ticks - statTicks)),
                    String.format(java.util.Locale.ROOT, "Network: %.0f KB/s", (Perf.bytesSent - statBytes) / 1024.0 / secs),
                    String.format(java.util.Locale.ROOT, "FPS while filming: %.0f", statFrames / secs) };
            statAt = now;
            statFrames = 0;
            statServerNs = Perf.serverTickNs;
            statTicks = ticks;
            statBytes = Perf.bytesSent;
            statOverlayNs = Perf.overlayNs;
        }
        var pose = g.pose();
        pose.pushPose();
        pose.translate(128, 38, 900);
        pose.scale(1.5f, 1.5f, 1);
        int width = 0;
        for (var s : lines) width = Math.max(width, mc.font.width(s));
        g.fill(-5, -5, width + 6, 58, 0xE0101418);
        for (int i = 0; i < lines.length; i++) g.drawString(mc.font, lines[i], 0, i * 11, i == 0 ? 0xFFFFD54F : 0xFFFFFFFF, false);
        pose.popPose();
        g.flush();
    }

    private static void capture() {
        if (seconds() > LENGTH) {
            done = true;
            Lattice.LOG.info("Lattice video: {} frames, {} of them repeats", written, repeated);
            try {
                full.put(new Frame(null, 0));
                writer.join(60_000);
            } catch (InterruptedException ignored) {
            }
            return;
        }
        long due = (long) (seconds() * FPS) + 1;
        var target = Minecraft.getInstance().getMainRenderTarget();
        if (due <= written || target.width != w || target.height != h) return;
        var buf = free.poll();
        if (buf == null) return; // ffmpeg is behind; the next frame fills the gap
        buf.clear();
        target.bindWrite(false);
        GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, 0);
        GL11.glPixelStorei(GL11.GL_PACK_ROW_LENGTH, 0);
        GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT, 1);
        GL11.glReadPixels(0, 0, w, h, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, buf);
        full.add(new Frame(buf, (int) (due - written)));
        repeated += due - written - 1;
        written = due;
    }

    private static void write() {
        try (WritableByteChannel out = Channels.newChannel(ffmpeg.getOutputStream())) {
            while (true) {
                var f = full.take();
                if (f.pixels == null) break;
                for (int i = 0; i < f.times; i++) {
                    f.pixels.rewind();
                    while (f.pixels.hasRemaining()) out.write(f.pixels);
                }
                free.add(f.pixels);
            }
        } catch (Exception e) {
            Lattice.LOG.error("Lattice video: writing failed", e);
            done = true;
            return;
        }
        try {
            Lattice.LOG.info("Lattice video: ffmpeg exit {}", ffmpeg.waitFor());
        } catch (InterruptedException ignored) {
        }
    }

    private VideoBench() {}
}
