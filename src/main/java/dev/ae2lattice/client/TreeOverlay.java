package dev.ae2lattice.client;

import java.lang.ref.WeakReference;
import net.minecraft.world.item.ItemStack;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import org.jetbrains.annotations.Nullable;

import appeng.api.client.AEKeyRendering;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.AmountFormat;
import appeng.client.gui.me.crafting.CraftingCPUScreen;
import appeng.menu.me.crafting.CraftingCPUMenu;
import appeng.menu.me.crafting.CraftingStatusMenu;
import dev.ae2lattice.LatticeConfig;
import dev.ae2lattice.Theme;
import dev.ae2lattice.client.TreeModel.Edge;
import dev.ae2lattice.client.TreeModel.Node;
import dev.ae2lattice.client.TreeModel.Status;
import dev.ae2lattice.net.SnapshotData;
import dev.ae2lattice.net.SnapshotData.MachineInfo;
import dev.ae2lattice.net.SnapshotData.MachineState;
import net.minecraft.ChatFormatting;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import net.minecraftforge.client.event.ScreenEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL11;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraftforge.eventbus.api.EventPriority;

/**
 * Draws the Lattice tree on top of AE2's crafting status screen. AE2's screen stays open underneath,
 * so its menu keeps syncing and all of its own behaviour is untouched.
 */
public final class TreeOverlay {
    /** Picked once per frame in {@link #updateTheme()}; everything drawn or cached uses this. */
    static Theme theme = Theme.LIGHT;
    /** Developer benchmark only ({@code theme=dark} in the marker file): used instead of the config, never saved. */
    @Nullable
    private static Theme benchTheme = !dev.ae2lattice.dev.DevMode.ENABLED ? null
            : switch (dev.ae2lattice.dev.DevMode.param("theme", "").toLowerCase(java.util.Locale.ROOT)) {
                case "dark" -> Theme.DARK;
                case "light" -> Theme.LIGHT;
                default -> null;
            };


    private static boolean treeMode;
    private static WeakReference<Screen> bound = new WeakReference<>(null);

    // camera (world units = GUI pixels at zoom 1)
    private static float camX, camY, zoom = 1f;
    private static boolean needFit = true;
    /** Zoomed out by at least this much on any job; further if that's what it takes to see all of it. */
    private static final float MIN_ZOOM = 0.05f, SMALLEST_ZOOM = 0.002f;
    /** One notch of the mouse wheel. */
    static final float ZOOM_STEP = 1.12f;
    private static final ZoomLevel level = new ZoomLevel();
    /** Another tree is about to be shown: start at its zoom level instead of moving there. */
    private static boolean snapLevel = true;
    private static boolean dragging, dragMoved;

    // layout rects, recomputed each frame
    private static int px0, py0, px1, py1, gx0, gy0, gx1, gy1, sideX1;
    private static final List<Hit> hits = new ArrayList<>();

    private record Hit(int x0, int y0, int x1, int y1, Runnable click, @Nullable List<Component> tooltip,
            @Nullable List<com.mojang.datafixers.util.Either<net.minecraft.network.chat.FormattedText,
                    net.minecraft.world.inventory.tooltip.TooltipComponent>> rich) {
        Hit(int x0, int y0, int x1, int y1, Runnable click, @Nullable List<Component> tooltip) {
            this(x0, y0, x1, y1, click, tooltip, null);
        }

        boolean contains(double x, double y) {
            return x >= x0 && x < x1 && y >= y0 && y < y1;
        }
    }

    private static final class Flyer {
        final AEKey key;
        final ItemStack icon; // empty for fluids etc.
        final Edge edge;
        final long start;
        final long dur;
        final boolean pop;
        final Node node;

        Flyer(AEKey key, @Nullable Edge edge, @Nullable Node node, long start, long dur, boolean pop) {
            this.key = key;
            this.icon = key instanceof AEItemKey ik ? ik.toStack() : ItemStack.EMPTY;
            this.edge = edge;
            this.node = node;
            this.start = start;
            this.dur = dur;
            this.pop = pop;
        }
    }

    private static final List<Flyer> flyers = new ArrayList<>();

    // ============================================================================================
    // screen lifecycle

    @SubscribeEvent
    public static void onInit(ScreenEvent.Init.Post e) {
        if (!(e.getScreen() instanceof CraftingCPUScreen<?> screen)) return;
        if (bound.get() != screen) {
            bound = new WeakReference<>(screen);
            treeMode = LatticeConfig.shouldOpenTree();
            needFit = snapLevel = true;
            flyers.clear();
        }
        ClientState.setSubscribed(treeMode);

        int bx = screen.getGuiLeft() + screen.getXSize() - 46;
        int by = screen.getGuiTop() - 16;
        if (by < 2) {
            bx = screen.width - 50;
            by = 2;
        }
        e.addListener(Button.builder(Component.literal("Tree"), b -> setTreeMode(true))
                .bounds(bx, by, 44, 14)
                .tooltip(net.minecraft.client.gui.components.Tooltip.create(
                        Component.literal("Show the Lattice crafting tree")))
                .build());
    }

    @SubscribeEvent
    public static void onClosing(ScreenEvent.Closing e) {
        if (e.getScreen() instanceof CraftingCPUScreen<?> && e.getScreen() == bound.get()) {
            ClientState.setSubscribed(false);
            clearCache();
        }
    }

    /** Frees everything cached on the graphics card (screen closed, resources reloaded). Render thread only. */
    static void clearCache() {
        cache.clear();
        cards.clear();
        dots.close();
        fineDots.close();
        dotStep = 0;
    }

    private static Theme autoTheme() {
        return DarkModeEverywhere.dark() ? Theme.DARK : Theme.LIGHT;
    }

    private static void updateTheme() {
        var t = benchTheme != null ? benchTheme : LatticeConfig.theme(autoTheme());
        if (t == theme) return;
        theme = t;
        // colours are baked into the cached graphics, formatting codes into the texts of cards
        clearCache();
        ClientState.MODEL.forgetTexts();
    }

    static void switchTheme() {
        var other = theme == Theme.DARK ? Theme.LIGHT : Theme.DARK;
        if (benchTheme != null) benchTheme = other;
        else LatticeConfig.setTheme(other, autoTheme());
    }

    private static void setTreeMode(boolean on) {
        treeMode = on;
        if (!on) clearCache();
        LatticeConfig.rememberView(on);
        ClientState.setSubscribed(on);
        if (on) needFit = snapLevel = true;
        flyers.clear();
    }

    // ---- developer benchmark (LatticeBench, only with -Dae2lattice.bench=true)
    static boolean benchActive, benchPan;
    /** Freezes all animations so two pictures can be compared exactly. */
    static long benchNow = -1;

    /** Zoom, and position within the tree (0..1). */
    static void benchCamera(float z, float fx, float fy) {
        var m = ClientState.MODEL;
        zoom = z;
        camX = m.minX + (m.maxX - m.minX) * fx - (gx1 - gx0) / zoom / 2;
        camY = m.minY + (m.maxY - m.minY) * fy - (gy1 - gy0) / zoom / 2;
    }

    /** Shows the step with the most inputs. */
    static void benchHub() {
        Node hub = null;
        for (var n : ClientState.MODEL.nodes) if (hub == null || n.in.size() > hub.in.size()) hub = n;
        if (hub == null) return;
        zoom = 0.6f;
        camX = hub.x - (gx1 - gx0) / zoom * 0.6f;
        camY = hub.y - (gy1 - gy0) / zoom / 2;
    }

    static String benchVisible() {
        return cards.visible().size() + " cards";
    }

    /** Shows the first item the job is missing. */
    static boolean benchMissing(float z) {
        var m = ClientState.MODEL;
        for (var n : m.nodes) {
            var ks = m.keys.get(n.key);
            if (ks == null || ks.missing() <= 0 || m.statusNow(n) != Status.STALLED) continue;
            zoom = z;
            camX = n.x - (gx1 - gx0) / zoom / 2;
            camY = n.y - (gy1 - gy0) / zoom / 2;
            return true;
        }
        return false;
    }

    static int benchHoverMisses() {
        return cards.hoverMisses(level, zoom);
    }

    static String benchLevel() {
        return new String[] { "close", "medium", "far", "very far" }[level.target] + " (zoom " + zoom + ")";
    }

    /** Same size on screen as {@code z} at GUI scale 2, like the mockup's zoom. */
    static void benchZoom(float z, float fx, float fy) {
        benchCamera((float) (z * 2 / Minecraft.getInstance().getWindow().getGuiScale()), fx, fy);
    }

    static void benchTree(boolean on) {
        if (treeMode != on) setTreeMode(on);
    }

    static void benchView(boolean fitAll) {
        needFit = fitAll;
        if (!fitAll) {
            var m = ClientState.MODEL;
            zoom = 1f;
            camX = (m.minX + m.maxX) / 2 - (gx1 - gx0) / 2f;
            camY = (m.minY + m.maxY) / 2 - (gy1 - gy0) / 2f;
        }
    }

    private static boolean active(Screen s) {
        if (benchActive && s instanceof LatticeBench.BenchScreen) return true;
        return treeMode && s instanceof CraftingCPUScreen<?> && s == bound.get();
    }

    /** True while the tree view is drawn over this screen (used by recipe-viewer integrations). */
    public static boolean isCovering(Screen s) {
        return active(s);
    }

    // ---- job-finished celebration (only when AE2 reports success while you're watching)
    private static final long CELEBRATE_MS = 1800;
    private static long celebratedId;
    private static long celebrateStart = Long.MIN_VALUE / 2;
    @Nullable
    private static SnapshotData.Finished celebrating;
    private static final List<float[]> confetti = new ArrayList<>(); // x, y, vx, vy, color, spin

    private static void maybeCelebrate(SnapshotData.Finished f) {
        if (f.id() == celebratedId) return;
        celebratedId = f.id();
        // only if it just happened (not when opening the screen on a job that finished minutes ago)
        if (!f.success() || f.ageTicks() > 60 || !LatticeConfig.CELEBRATE.get()) return;
        celebrating = f;
        celebrateStart = Util.getMillis();
        confetti.clear();
        var rnd = ThreadLocalRandom.current();
        int[] colors = { 0xFF00B4D8, 0xFFFFD54F, 0xFF66BB6A, 0xFFEF5350, 0xFFAB47BC, 0xFFFFFFFF };
        for (int i = 0; i < 60; i++) {
            double a = rnd.nextDouble() * Math.PI * 2, sp = 60 + rnd.nextDouble() * 140;
            confetti.add(new float[] { 0, 0, (float) (Math.cos(a) * sp), (float) (Math.sin(a) * sp - 120),
                    colors[rnd.nextInt(colors.length)], rnd.nextFloat() * 6 });
        }
        if (LatticeConfig.CELEBRATE_SOUND.get()) {
            Minecraft.getInstance().getSoundManager().play(net.minecraft.client.resources.sounds.SimpleSoundInstance
                    .forUI(net.minecraft.sounds.SoundEvents.UI_TOAST_CHALLENGE_COMPLETE, 1.0f, 0.5f));
        }
    }

    private static void drawCelebration(GuiGraphics g, Font font, SnapshotData.Finished f, long now) {
        float t = (now - celebrateStart) / (float) CELEBRATE_MS; // 0..1
        int cx = (gx0 + gx1) / 2, cy = (gy0 + gy1) / 2 - 10;
        float pop = t < 0.15f ? t / 0.15f : 1f;                 // grow in
        float fade = t > 0.8f ? 1 - (t - 0.8f) / 0.2f : 1f;     // fade out at the end
        float size = 64 * (0.6f + 0.4f * pop);
        float angle = (now - celebrateStart) * 0.25f;

        // confetti
        float secs = (now - celebrateStart) / 1000f;
        for (var p : confetti) {
            float x = cx + p[2] * secs, y = cy + p[3] * secs + 220 * secs * secs;
            int col = ((int) (fade * 255) << 24) | ((int) p[4] & 0xFFFFFF);
            int s = 2 + (int) (Math.abs(Math.sin(secs * 6 + p[5])) * 2);
            g.fill((int) x, (int) y, (int) x + s, (int) y + 2, col);
        }

        // the finished item, spinning in 3D
        var key = f.output().what();
        if (key instanceof appeng.api.stacks.AEItemKey ik) {
            renderSpinningItem(g, ik.toStack(), cx, cy, size, angle);
        } else {
            var pose = g.pose();
            pose.pushPose();
            pose.translate(cx - size / 2, cy - size / 2, 150);
            pose.scale(size / 16f, size / 16f, 1);
            AEKeyRendering.drawInGui(Minecraft.getInstance(), g, 0, 0, key);
            pose.popPose();
        }

        int alpha = Math.max(4, (int) (fade * 255)) << 24;
        String line1 = "✔ Crafted " + fmt(key, f.output().amount()) + "× "
                + theme.readable(key.getDisplayName().getString());
        String line2 = "in " + fmtDuration(TimeUnit.NANOSECONDS.toMillis(f.elapsedNanos()));
        g.drawString(font, line1, cx - font.width(line1) / 2, cy + (int) size / 2 + 10, alpha | theme.success & 0xFFFFFF, false);
        g.drawString(font, line2, cx - font.width(line2) / 2, cy + (int) size / 2 + 22, alpha | theme.message & 0xFFFFFF, false);
    }

    private static void renderSpinningItem(GuiGraphics g, net.minecraft.world.item.ItemStack stack, int cx, int cy,
            float size, float angleDeg) {
        var mc = Minecraft.getInstance();
        var model = mc.getItemRenderer().getModel(stack, mc.level, mc.player, 0);
        var pose = g.pose();
        pose.pushPose();
        pose.translate(cx, cy, 150);
        pose.scale(size, -size, size);
        pose.mulPose(com.mojang.math.Axis.YP.rotationDegrees(angleDeg));
        boolean flat = !model.usesBlockLight();
        if (flat) com.mojang.blaze3d.platform.Lighting.setupForFlatItems();
        mc.getItemRenderer().render(stack, net.minecraft.world.item.ItemDisplayContext.GUI, false, pose,
                g.bufferSource(), 15728880, net.minecraft.client.renderer.texture.OverlayTexture.NO_OVERLAY, model);
        g.flush();
        if (flat) com.mojang.blaze3d.platform.Lighting.setupFor3DItems();
        pose.popPose();
    }

    /** Calm summary card after a job: slowly spinning item, time, steps, machines used (click = highlight). */
    @Nullable
    private static List<Component> drawSummary(GuiGraphics g, Font font, SnapshotData.Finished f, long now, int mx, int my) {
        var key = f.output().what();
        String name = theme.readable(key.getDisplayName().getString());
        long total = f.output().amount(), done = total - f.remaining();
        String title = f.success() ? "✔ Crafted " + fmt(key, total) + "× " + name
                : "✖ Cancelled: " + fmt(key, done) + " / " + fmt(key, total) + " " + name;
        String[][] rows = {
                { "Time", fmtDuration(TimeUnit.NANOSECONDS.toMillis(f.elapsedNanos())) },
                { "Steps", String.valueOf(f.steps()) },
                { "Machines used", String.valueOf(f.machines().size()) } };
        int labelW = 0, valueW = 0;
        for (var r : rows) { labelW = Math.max(labelW, font.width(r[0])); valueW = Math.max(valueW, font.width(r[1])); }
        int iconArea = 56;
        int machinesW = Math.min(12, f.machines().size()) * 20;
        int textW = Math.max(font.width(title), Math.max(labelW + 10 + valueW, machinesW));
        int w = iconArea + textW + 22, h = 14 + 12 + rows.length * 11 + (f.machines().isEmpty() ? 0 : 24) + 10;
        int x = (gx0 + gx1 - w) / 2, y = (gy0 + gy1 - h) / 2 - 6;
        g.fill(x - 1, y - 1, x + w + 1, y + h + 1, theme.outline);
        bevel(g, x, y, x + w, y + h, theme.panel, theme.edgeLight, theme.edgeDark);

        var pose = g.pose();
        int ix = x + 8 + iconArea / 2, iy = y + h / 2;
        if (key instanceof appeng.api.stacks.AEItemKey ik) {
            float angle = f.success() ? now * 0.045f : 30f; // one turn every 8 s; cancelled stands still
            renderSpinningItem(g, ik.toStack(), ix, iy, 36, angle);
        } else {
            pose.pushPose();
            pose.translate(ix - 16, iy - 16, 150);
            pose.scale(2, 2, 1);
            AEKeyRendering.drawInGui(Minecraft.getInstance(), g, 0, 0, key);
            pose.popPose();
        }

        int tx = x + 12 + iconArea, ty = y + 10;
        g.drawString(font, title, tx, ty, f.success() ? theme.success : theme.cancelled, false);
        ty += 14;
        for (var r : rows) {
            g.drawString(font, r[0], tx, ty, theme.summaryLabel, false);
            g.drawString(font, r[1], tx + labelW + 10, ty, theme.summaryValue, false);
            ty += 11;
        }
        List<Component> tip = null;
        if (!f.machines().isEmpty()) {
            int sx = tx;
            ty += 3;
            for (int i = 0; i < Math.min(12, f.machines().size()); i++) {
                var m = f.machines().get(i);
                g.fill(sx, ty, sx + 18, ty + 18, theme.edgeDark);
                g.fill(sx + 1, ty + 1, sx + 18, ty + 18, theme.edgeLight);
                g.fill(sx + 1, ty + 1, sx + 17, ty + 17, theme.slot);
                g.renderItem(m.icon(), sx + 1, ty + 1);
                boolean hov = mx >= sx && mx < sx + 18 && my >= ty && my < ty + 18;
                if (hov) {
                    g.fill(sx + 1, ty + 1, sx + 17, ty + 17, theme.slotHover);
                    tip = List.of(m.name().copy().withStyle(ChatFormatting.WHITE),
                            Component.literal(m.pos().getX() + " " + m.pos().getY() + " " + m.pos().getZ())
                                    .withStyle(ChatFormatting.GRAY),
                            Component.literal("Click to highlight").withStyle(ChatFormatting.DARK_GRAY));
                }
                hits.add(new Hit(sx, ty, sx + 18, ty + 18,
                        () -> highlightAt(m.pos(), m.dimension(), m.name(), Screen.hasShiftDown()), null));
                sx += 20;
            }
        }
        String hint = "This CPU is free again · start a new craft or pick another CPU";
        g.drawString(font, hint, (gx0 + gx1 - font.width(hint)) / 2, y + h + 8, theme.summaryLabel, false);
        return tip;
    }

    private static String finishedSummary(SnapshotData.Finished f) {
        var key = f.output().what();
        String name = key.getDisplayName().getString();
        if (f.success()) {
            return "✔ Last job: crafted " + fmt(key, f.output().amount()) + "× " + name + " in "
                    + fmtDuration(TimeUnit.NANOSECONDS.toMillis(f.elapsedNanos()));
        }
        long done = f.output().amount() - f.remaining();
        return "✖ Last job cancelled: " + fmt(key, done) + " / " + fmt(key, f.output().amount()) + " " + name;
    }

    /** The first packets of a job are still coming in. */
    private static boolean opening;

    static void onSnapshot(SnapshotData d, boolean newJob) {
        if (!d.hasJob && d.finished != null && treeMode) maybeCelebrate(d.finished);
        if (newJob) {
            needFit = snapLevel = true;
            flyers.clear();
        }
        if (newJob) opening = true;
        else if (opening && d.moreStructure) needFit = snapLevel = true;
        else opening = false;
        var model = ClientState.MODEL;
        if (model.layoutChanged && needFit) model.layoutChanged = false;
        if (!LatticeConfig.ANIMATIONS.get() || !treeMode) return;
        long now = Util.getMillis();
        for (var ev : d.events) {
            Node n = model.byPattern.get(ev.patternId());
            if (n == null) continue;
            if (ev.push()) {
                // AE2 actually sent ingredients to this step's machine: each ingredient travels along its line.
                // This is the only thing that moves - one real transfer, one animation, no random delay.
                if (level.target == ZoomLevel.VERY_FAR) continue; // no lines, and items would be specks
                int perEdge = (int) Math.min(3, Math.max(1, ev.amount()));
                for (var edge : n.in) {
                    for (int i = 0; i < perEdge && flyers.size() < 120; i++) {
                        flyers.add(new Flyer(edge.key, edge, null, now + i * 70L, 300, false));
                    }
                }
            } else if (ev.key() != null) {
                // A machine handed its output back to AE2: just a short flash on that step.
                cards.flash(n, now + 300);
            }
        }
    }

    // ============================================================================================
    // rendering

    /** LOWEST priority = draw after other mods' screen overlays (FTB sidebar, JEI list, ...), then cover them. */
    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void onRender(ScreenEvent.Render.Post e) {
        if (!active(e.getScreen())) return;
        var g = e.getGuiGraphics();
        g.flush();
        // forget everything drawn so far depth-wise, so nothing underneath can poke through the tree view
        RenderSystem.clear(GL11.GL_DEPTH_BUFFER_BIT, Minecraft.ON_OSX);
        if (!dev.ae2lattice.dev.Perf.ON) {
            draw(e.getScreen(), g, e.getMouseX(), e.getMouseY());
            return;
        }
        if (benchPan) {
            // sweep back and forth across the whole tree (and up/down), like someone dragging around
            var m = ClientState.MODEL;
            double t = System.nanoTime() / 1e9;
            camX = (float) (m.minX + (m.maxX - m.minX - (gx1 - gx0) / zoom) * (0.5 + 0.5 * Math.sin(t * 0.7)));
            camY = (float) (m.minY + (m.maxY - m.minY - (gy1 - gy0) / zoom) * (0.5 + 0.5 * Math.sin(t * 0.43)));
        }
        long t0 = System.nanoTime();
        boolean noMouse = benchNow >= 0 || VideoBench.wanted();
        draw(e.getScreen(), g, noMouse ? -1 : e.getMouseX(), noMouse ? -1 : e.getMouseY());
        dev.ae2lattice.dev.Perf.addOverlay(System.nanoTime() - t0);
    }

    private static void draw(Screen screen, GuiGraphics g, int mx, int my) {
        updateTheme(); // looks at Dark Mode Everywhere, so before it is paused
        DarkModeEverywhere.paused(() -> {
            render(screen, g, mx, my);
            g.flush();
        });
    }

    private static void render(Screen screen, GuiGraphics g, int mx, int my) {
        var mc = Minecraft.getInstance();
        var font = mc.font;
        var model = ClientState.MODEL;
        long now = benchNow >= 0 ? benchNow : Util.getMillis();
        hits.clear();

        var pose = g.pose();
        pose.pushPose();
        pose.translate(0, 0, 400);

        dev.ae2lattice.dev.Perf.frameStart();
        int w = screen.width, h = screen.height;
        g.fill(0, 0, w, h, theme.dim);
        px0 = 6;
        py0 = 6;
        px1 = w - 6;
        py1 = h - 6;
        // Like AE2: a separate "Crafting CPUs" window on the left (terminal status only), main window on the right
        CraftingStatusMenu cpuMenu = screen instanceof CraftingCPUScreen<?> cs0
                && cs0.getMenu() instanceof CraftingStatusMenu sm0 ? sm0 : null;
        int mainX0 = px0;
        if (cpuMenu != null) {
            int lw = 100;
            g.fill(px0 - 1, py0 - 1, px0 + lw + 1, py1 + 1, theme.outline);
            bevel(g, px0, py0, px0 + lw, py1, theme.panel, theme.edgeLight, theme.edgeDark);
            mainX0 = px0 + lw + 4;
        }
        g.fill(mainX0 - 1, py0 - 1, px1 + 1, py1 + 1, theme.outline);
        bevel(g, mainX0, py0, px1, py1, theme.panel, theme.edgeLight, theme.edgeDark);

        // ---- header (main window)
        int bx = px1 - 8;
        bx = headerButton(g, font, bx, "Grid", mx, my, () -> setTreeMode(false),
                List.of(Component.literal("Back to AE2's grid view")));
        bx = headerButton(g, font, bx, "Fit", mx, my, () -> needFit = true,
                List.of(Component.literal("Fit the whole tree in view (F)")));
        bx = themeButton(g, bx, mx, my);
        if (screen instanceof CraftingCPUScreen<?> cs && model.hasJob) {
            CraftingCPUMenu menu = (CraftingCPUMenu) cs.getMenu();
            bx = headerButton(g, font, bx - 6, "Cancel", mx, my, menu::cancelCrafting,
                    List.of(Component.literal("Cancel this crafting job (same as AE2's Cancel)")
                            .withStyle(ChatFormatting.RED)));
        }
        int titleX = mainX0 + 8;
        g.drawString(font, title(model, font, bx - 3 - titleX), titleX, py0 + 7, theme.title, false);

        // ---- CPU list (terminal crafting status only)
        if (cpuMenu != null) drawAeCpuList(g, font, cpuMenu, px0 + 7, py0 + 7, py1 - 7, mx, my);
        sideX1 = mainX0 + 6;

        // ---- graph viewport
        gx0 = sideX1;
        gy0 = py0 + 22;
        gx1 = px1 - 6;
        gy1 = py1 - 18;
        bevel(g, gx0 - 1, gy0 - 1, gx1 + 1, gy1 + 1, theme.graph, theme.edgeDark, theme.edgeLight);
        if (model.hasJob && !model.nodes.isEmpty()) {
            if (needFit) fit(model);
            level.update((float) (zoom * mc.getWindow().getGuiScale()), now,
                    snapLevel || benchNow >= 0 || !LatticeConfig.ANIMATIONS.get());
            snapLevel = false;
        }
        g.drawManaged(() -> drawDots(g));
        dev.ae2lattice.dev.Perf.frameLap("window+dots");

        List<Component> tooltip = null;
        hoverPanel = null;
        g.enableScissor(gx0, gy0, gx1, gy1);
        if (!benchActive && !ClientState.serverHasLattice()) {
            centered(g, font, "Lattice isn't installed on this server.", theme.messageError);
            centered2(g, font, "The tree needs the mod on both server and client.");
        } else if (!model.hasJob && celebrating != null && now - celebrateStart < CELEBRATE_MS) {
            drawCelebration(g, font, celebrating, now);
        } else if (!model.hasJob && ClientState.lastFinished != null) {
            tooltip = drawSummary(g, font, ClientState.lastFinished, now, mx, my);
        } else if (!model.hasJob || model.nodes.isEmpty()) {
            if (!ClientState.receivedSinceSubscribe) {
                boolean slow = now - ClientState.subscribedAtMs > 3000;
                centered(g, font, "Waiting for the server…", theme.message);
                if (slow) centered2(g, font, "No data received yet. (If this stays, please send logs/latest.log)");
            } else if (model.hasJob) {
                centered(g, font, "The job has no steps to show yet…", theme.message);
            } else if (ClientState.lastEmptyReason == SnapshotData.EMPTY_NO_CPU) {
                centered(g, font, "No crafting CPU selected.", theme.message);
            } else {
                centered(g, font, "This CPU isn't crafting anything right now.", theme.message);
            }
        } else {
            List<Component>[] out = new List[1];
            g.drawManaged(() -> out[0] = drawGraph(g, font, model, mx, my, now));
            tooltip = out[0];
        }
        g.disableScissor();

        dev.ae2lattice.dev.Perf.frameLap("end graph");
        // ---- legend
        int lx = gx0;
        int ly = py1 - 13;
        float strong = model.hasJob ? level.strong() : 0; // same colours as the cards
        lx = legend(g, font, lx, ly, Cards.mix(theme.crafting, theme.farCrafting, strong), "In machine");
        lx = legend(g, font, lx, ly, Cards.mix(theme.queued, theme.farQueued, strong), "Queued");
        lx = legend(g, font, lx, ly, Cards.mix(theme.scheduled, theme.farScheduled, strong), "To do");
        lx = legend(g, font, lx, ly, Cards.mix(theme.available, theme.farAvailable, strong), "Ready in CPU");
        legend(g, font, lx, ly, Cards.mix(theme.stalled, theme.farStalled, strong), "Problem");
        String hint = "Drag · Scroll · Click machine";
        g.drawString(font, hint, px1 - 8 - font.width(hint), ly, theme.hint, false);

        // ---- tooltips (header/sidebar hits first, then graph)
        List<com.mojang.datafixers.util.Either<net.minecraft.network.chat.FormattedText,
                net.minecraft.world.inventory.tooltip.TooltipComponent>> rich = null;
        for (var hit : hits) {
            if (hit.contains(mx, my) && (hit.tooltip != null || hit.rich != null)) {
                tooltip = hit.tooltip;
                rich = hit.rich;
                break;
            }
        }
        if (rich != null) {
            g.renderComponentTooltipFromElements(font, rich, mx, my, ItemStack.EMPTY);
        } else if (hoverPanel != null) {
            drawMachinePanel(g, font, hoverPanel, mx, my, w, h);
        } else if (tooltip != null) {
            List<FormattedCharSequence> lines = new ArrayList<>();
            for (var c : tooltip) lines.add(c.getVisualOrderText());
            g.renderTooltip(font, lines, mx, my);
        }
        dev.ae2lattice.dev.Perf.frameLap("legend+tips");
        pose.popPose();
    }

    /** The longest version that fits next to the buttons; the running time and the warning are the last to go. */
    private static String title(TreeModel model, Font font, int room) {
        var d = model.last;
        if (!model.hasJob || d == null) return font.width("Crafting Status") <= room ? "Crafting Status" : "";
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(d.elapsedNanos) + (Util.getMillis() - model.lastUpdateMs);
        String time = fmtDuration(elapsedMs);
        boolean machine = model.anyProblem(), problem = machine || model.anyMissing();
        for (int form = 0; form < 4; form++) {
            String s = switch (form) {
                case 0, 1 -> "Crafting Status · running " + time;
                case 2 -> "running " + time;
                default -> time;
            };
            if (problem) s += theme.codeProblem + (form == 0 ? "  ⚠ " + (machine ? "machine problem" : "items missing") : "  ⚠");
            if (font.width(s) <= room) return s;
        }
        return problem && font.width("⚠") <= room ? theme.codeProblem + "⚠" : "";
    }

    private static final ItemBatch icons = new ItemBatch();
    private static final GraphCache cache = new GraphCache();
    private static final Cards cards = new Cards();

    /**
     * Draws everything of one kind together (boxes, then icons, then text): switching between them for every card is
     * what made big trees slow. Cards are one step closer than lines and line labels, so they still cover those.
     */
    private static List<Component> drawGraph(GuiGraphics g, Font font, TreeModel model, int mx, int my, long now) {
        var mc = Minecraft.getInstance();
        var pose = g.pose();
        // mx and my are whole GUI pixels, which can be more than a card when zoomed out
        var window = mc.getWindow();
        double exactX = mc.mouseHandler.xpos() * window.getGuiScaledWidth() / window.getScreenWidth();
        double exactY = mc.mouseHandler.ypos() * window.getGuiScaledHeight() / window.getScreenHeight();
        double wmx = ((Math.floor(exactX) == mx ? exactX : mx + 0.5) - gx0) / zoom + camX;
        double wmy = ((Math.floor(exactY) == my ? exactY : my + 0.5) - gy0) / zoom + camY;
        boolean mouseInGraph = mx >= gx0 && mx < gx1 && my >= gy0 && my < gy1;

        pose.pushPose();
        // whole screen pixels, so nothing shimmers while dragging
        double guiScale = mc.getWindow().getGuiScale();
        pose.translate(Math.round((gx0 - camX * zoom) * guiScale) / guiScale, Math.round((gy0 - camY * zoom) * guiScale) / guiScale, 0);
        pose.scale(zoom, zoom, 1);
        // Zoomed out, one unit is less than a screen pixel and thin things would randomly disappear.
        float pixel = (float) (1 / (zoom * guiScale));
        thin = Math.max(1, pixel * 1.01f);
        float lineWidth = lineWidth(pixel);

        // visible world rect (+ margin); anything outside is skipped
        float vx0 = (float) camX - 8, vy0 = (float) camY - 8;
        float vx1 = (float) (camX + (gx1 - gx0) / zoom) + 8, vy1 = (float) (camY + (gy1 - gy0) / zoom) + 8;

        Cards.Budget.start(benchNow >= 0);
        boolean fades = LatticeConfig.ANIMATIONS.get() && benchNow < 0 && now - model.structureMs > 1000;
        cards.prepare(model, now, fades, vx0, vy0, vx1, vy1);
        if (cards.many()) level.skipTo(ZoomLevel.FAR);
        boolean cached = !GraphCache.broken && LatticeConfig.CACHED_RENDERING.get();
        if (cached) {
            try {
                cache.prepare(model, font, level, pixel, vx0, vy0, vx1, vy1);
            } catch (Throwable t) {
                cacheFailed(t);
                cached = false;
            }
        }
        dev.ae2lattice.dev.Perf.frameLap("prepare");

        // lines
        float growth = level.growth();
        for (int group = 0; group < 3; group++) {
            int lines = group;
            if (!lineTint(lines)) continue;
            if (cached) {
                fromCache(() -> cache.drawLines(g, lines, lineWidth, growth));
            } else {
                var b = g.bufferSource().getBuffer(net.minecraft.client.renderer.RenderType.gui());
                var m = new org.joml.Matrix4f(pose.last().pose()).mul(new org.joml.Matrix4f().m21(growth).m22(0));
                for (var e : model.edges) {
                    if (GraphCache.lineGroup(model, e) == lines && !hidden(e, vx0, vy0, vx1, vy1)) linePieces(b, m, e, lineWidth, lineColor(lines));
                }
                RenderSystem.disableCull(); // see Baked.draw
                g.flush();
                RenderSystem.enableCull();
            }
        }
        noTint();
        dev.ae2lattice.dev.Perf.frameLap("lines");

        pose.pushPose();
        pose.translate(0, 0, 1);
        // cards of steps with a problem shake, working machines hum (only in the close view)
        float shake = Math.round(Math.sin(now / 35.0)) * (1 - level.calm()), hum = (float) Math.sin(now / 70.0) * 0.5f;
        cards.begin(g, level, cached, pixel);
        if (cached) fromCache(() -> cards.drawBoxes(now, shake));
        else cards.drawBoxes(now, shake);
        dev.ae2lattice.dev.Perf.frameLap("boxes");

        Node hover = mouseInGraph ? cards.at(wmx, wmy, level, zoom) : null;
        float details = level.details();
        // single cards are only looked at where they show details (or without the cache)
        List<Node> visible = details > 0 || !cached ? cards.visible() : List.of();
        Node hoverChip = null;
        if (!cached && level.texts() > 0) for (var n : visible) view(model, font, n);
        if (details > 0) {
            boolean here = mouseInGraph && level.target == ZoomLevel.CLOSE;
            RenderSystem.setShaderColor(1, 1, 1, details);
            for (var n : visible) if (drawChip(g, n, shake, here, wmx, wmy)) hoverChip = n;
            g.flush();
            noTint();
        }
        dev.ae2lattice.dev.Perf.frameLap("machine strips");

        // icons
        if (cached) {
            cache.addLiveIcons(g, icons, level, shake, hum);
            fromCache(() -> cache.drawIcons(g, level, shake, hum));
        } else {
            for (var n : visible) {
                if (n.icon.isEmpty()) drawOtherKey(g, n, level, shake);
                else addIcon(icons, n, level, shake);
                if (n.chip == null || details <= 0) continue;
                boolean humming = n.chipHere && n.chip.state() == MachineState.WORKING;
                float half = 5 * details; // half its size
                icons.add(n.chip.icon(), nodeX(n, shake) + 12 - half, Math.round(n.y) + TreeModel.NODE_H + 7 - half + (humming ? hum : 0), 0, half / 8);
            }
        }
        icons.draw(g);
        // Icons use depth to sort their own faces (and cached ones to be scaled). From here on, last drawn = on top.
        g.flush();
        RenderSystem.clear(GL11.GL_DEPTH_BUFFER_BIT, Minecraft.ON_OSX);
        dev.ae2lattice.dev.Perf.frameLap("icons");

        // text
        if (level.texts() > 0) {
            RenderSystem.setShaderColor(1, 1, 1, level.texts());
            if (cached) {
                fromCache(() -> cache.drawText(g, shake));
            } else {
                for (var n : visible) liveText(g, n, shake, () -> nodeText(pose, g.bufferSource(), font, n));
                g.flush();
            }
        }
        if (details > 0) {
            RenderSystem.setShaderColor(1, 1, 1, details);
            if (cached) {
                fromCache(() -> cache.drawStripText(g, shake));
            } else {
                for (var n : visible) liveText(g, n, shake, () -> stripText(pose, g.bufferSource(), font, n));
                g.flush();
            }
        }
        if (level.labels() > 0) {
            RenderSystem.setShaderColor(1, 1, 1, level.labels());
            if (cached) {
                fromCache(() -> cache.drawLabels(g));
            } else {
                for (var e : model.edges) {
                    if (!hidden(e, vx0, vy0, vx1, vy1)) edgeLabelText(pose, g.bufferSource(), font, model, e);
                }
                g.flush();
            }
        }
        noTint();
        dev.ae2lattice.dev.Perf.frameLap("text");

        if (cached) fromCache(() -> cards.drawHighlights(now));
        else cards.drawHighlights(now);
        if (hover != null && level.target != ZoomLevel.CLOSE) cards.drawOutline(hover);
        dev.ae2lattice.dev.Perf.frameLap("highlights");
        pose.popPose();
        // flyers
        drawFlyers(g, now, vx0, vy0, vx1, vy1);
        dev.ae2lattice.dev.Perf.frameLap("flyers");
        pose.popPose();
        if (hoverChip != null) {
            hoverPanel = new PanelRequest(hoverChip.chip, hoverChip.state, hoverChip.chipHere);
            registerChipClick(hoverChip.chip);
            return null;
        }
        return hover == null ? null : nodeTooltip(model, hover, hover.status);
    }

    private static void liveText(GuiGraphics g, Node n, float shake, Runnable text) {
        g.pose().pushPose();
        g.pose().translate(nodeX(n, shake) - Math.round(n.x), 0, 0);
        text.run();
        g.pose().popPose();
    }

    static int lineColor(int group) {
        return group == GraphCache.LINES_DONE ? theme.lineDone : theme.lineLive;
    }

    /** Lines into steps nobody is working on get pale from the medium view on. @return false if there's nothing to see */
    private static boolean lineTint(int group) {
        float calm = level.calm();
        if (group == GraphCache.LINES_ACTIVE) {
            RenderSystem.setShaderColor(1, 1, 1, ZoomLevel.lerp(1, 0.75f, calm));
            return true;
        }
        int from = lineColor(group), to = theme.linePale;
        float alpha = ZoomLevel.lerp(1, (to >>> 24) / (float) (from >>> 24), calm) * (1 - level.blocks());
        if (alpha <= 0) return false;
        RenderSystem.setShaderColor(tintTo(from >> 16 & 255, to >> 16 & 255, calm), tintTo(from >> 8 & 255, to >> 8 & 255, calm),
                tintTo(from & 255, to & 255, calm), alpha);
        return true;
    }

    /** The factor that turns {@code from} into {@code to}. */
    private static float tintTo(int from, int to, float t) {
        return ZoomLevel.lerp(1, to / (float) Math.max(1, from), t);
    }

    private static int nodeX(Node n, float shake) {
        return Math.round(n.x) + (n.status == Status.STALLED ? Math.round(shake) : 0);
    }

    /** An icon that is drawn anew every frame. Opacity doesn't work for all of them, so in the end they shrink. */
    static void addIcon(ItemBatch batch, Node n, ZoomLevel level, float shake) {
        float size = level.iconSize() * (1 - level.blocks());
        if (size <= 0.1f) return;
        batch.add(n.icon, nodeX(n, shake) + level.iconX() - size / 2, Math.round(n.y) + level.iconY() - size / 2, 0, size / 16);
    }

    /** Fluids etc. */
    static void drawOtherKey(GuiGraphics g, Node n, ZoomLevel level, float shake) {
        float size = level.iconSize() * (1 - level.blocks());
        if (size <= 0.1f) return;
        var pose = g.pose();
        pose.pushPose();
        pose.translate(nodeX(n, shake) + level.iconX() - size / 2, Math.round(n.y) + level.iconY() - size / 2, 0);
        pose.scale(size / 16, size / 16, 1);
        long t0 = dev.ae2lattice.dev.Perf.ON ? System.nanoTime() : 0;
        AEKeyRendering.drawInGui(Minecraft.getInstance(), g, 0, 0, n.key);
        if (dev.ae2lattice.dev.Perf.ON) ItemBatch.slow(t0, n.key);
        pose.popPose();
    }

    private static void cacheFailed(Throwable t) {
        dev.ae2lattice.Lattice.LOG.warn("Lattice: can't cache the tree's graphics, drawing it the slower way", t);
        GraphCache.broken = true;
        noTint();
        cache.clear();
        cards.freeMeshes();
    }

    /** If this fails, that part is missing for one frame; from the next one on everything is drawn live. */
    private static void fromCache(Runnable draw) {
        if (GraphCache.broken) return;
        try {
            draw.run();
        } catch (Throwable t) {
            cacheFailed(t);
            com.mojang.blaze3d.vertex.VertexBuffer.unbind();
            com.mojang.blaze3d.platform.Lighting.setupFor3DItems();
            RenderSystem.disableBlend();
            RenderSystem.defaultBlendFunc();
            RenderSystem.enableCull();
            RenderSystem.depthMask(true);
            RenderSystem.enableDepthTest();
        }
    }

    /** Width of a line that should look one pixel thin, in tree units (at least one screen pixel). */
    private static float thin = 1;

    /** Same for the connecting lines, in a few steps only: they're cached and rebuilt when it changes. */
    private static float lineWidth(float pixel) {
        if (pixel <= 1) return 1;
        for (float w : LINE_WIDTHS) if (w >= pixel * 1.01f) return w;
        return LINE_WIDTHS[LINE_WIDTHS.length - 1];
    }

    private static final float[] LINE_WIDTHS = { 1.25f, 1.5f, 1.75f, 2, 2.5f, 3, 3.5f, 4, 5, 6, 8, 10, 13, 16, 20, 26, 32, 40, 52, 64,
            80, 104, 128, 160, 208, 256, 320, 416, 512 };

    /** Like GuiGraphics.fill, but not limited to whole units. */
    static void rect(com.mojang.blaze3d.vertex.VertexConsumer b, org.joml.Matrix4f m, float x0, float y0, float x1, float y1, int color) {
        b.vertex(m, x0, y0, 0).color(color).endVertex();
        b.vertex(m, x0, y1, 0).color(color).endVertex();
        b.vertex(m, x1, y1, 0).color(color).endVertex();
        b.vertex(m, x1, y0, 0).color(color).endVertex();
    }

    /** The three pieces of a connecting line. Its ends have their port as z: the matrix moves them as the cards grow. */
    static void linePieces(com.mojang.blaze3d.vertex.VertexConsumer b, org.joml.Matrix4f m, Edge e, float width, int color) {
        var p = edgePath(e);
        int x1 = p[0][0], y1 = p[0][1], xm = p[1][0], y2 = p[2][1], x2 = p[3][0];
        piece(b, m, Math.min(x1, xm), y1, e.outPort, Math.max(x1, xm) + width, y1 + width, e.outPort, color);
        if (y1 <= y2) piece(b, m, xm, y1, e.outPort, xm + width, y2 + width, e.inPort, color);
        else piece(b, m, xm, y2, e.inPort, xm + width, y1 + width, e.outPort, color);
        piece(b, m, Math.min(xm, x2), y2, e.inPort, Math.max(xm, x2) + width, y2 + width, e.inPort, color);
    }

    private static void piece(com.mojang.blaze3d.vertex.VertexConsumer b, org.joml.Matrix4f m, float x0, float y0, float z0,
            float x1, float y1, float z1, int color) {
        b.vertex(m, x0, y0, z0).color(color).endVertex();
        b.vertex(m, x0, y1, z1).color(color).endVertex();
        b.vertex(m, x1, y1, z1).color(color).endVertex();
        b.vertex(m, x1, y0, z0).color(color).endVertex();
    }

   private static boolean hidden(Edge e, float vx0, float vy0, float vx1, float vy1) {
        return Math.max(e.from.x, e.to.x) + TreeModel.NODE_W < vx0 || Math.min(e.from.x, e.to.x) > vx1
                || Math.max(e.from.y, e.to.y) + TreeModel.NODE_H < vy0 || Math.min(e.from.y, e.to.y) > vy1;
    }

    /**
     * Elbow route from the source's right side to the target's left side. Every edge gets its own exit point on the
     * source and its own entry point on the target (spread over the box height), so no two lines share a segment.
     * Only depends on the layout, and a new layout creates new edges, so it's computed once.
     */
    static int[][] edgePath(Edge e) {
        if (e.path == null) e.path = computeEdgePath(e);
        return e.path;
    }

    private static final int MAX_LANES = 12; // 44 of the 65 pixels between two columns

    private static int[][] computeEdgePath(Edge e) {
        int H = TreeModel.NODE_H;
        // ports ordered by where the other card sits (top card -> top port), so neighbouring lines never cross
        int outIdx = 0, inIdx = 0;
        for (var o : e.from.out) if (o != e && (o.to.y < e.to.y || (o.to.y == e.to.y && o.to.x < e.to.x))) outIdx++;
        for (var o : e.to.in) if (o != e && (o.from.y < e.from.y || (o.from.y == e.from.y && o.from.x < e.from.x))) inIdx++;
        int outN = Math.max(1, e.from.out.size()), inN = Math.max(1, e.to.in.size());
        int x1 = (int) e.from.x + TreeModel.NODE_W, y1 = (int) e.from.y + H * (outIdx + 1) / (outN + 1);
        int x2 = (int) e.to.x, y2 = (int) e.to.y + H * (inIdx + 1) / (inN + 1);
        e.outPort = (outIdx + 1) / (outN + 1f);
        e.inPort = (inIdx + 1) / (inN + 1f);
        // vertical lane: sources above the card nest top-down, sources below nest bottom-up
        // (outermost source gets the lane closest to the card) -> lines into one card never cross
        float ty = e.to.y + H / 2f, sy = e.from.y + H / 2f;
        boolean above = sy < ty;
        int lane = 0, others = 0;
        for (var o : e.to.in) {
            if (o == e) continue;
            float oy = o.from.y + H / 2f;
            if ((oy < ty) != above) continue;
            others++;
            if (above ? oy < sy : oy > sy) lane++;
        }
        // 4 pixels apart; with lots of inputs, neighbouring lines share a lane so they all fit between the columns
        if (others >= MAX_LANES) lane = lane * (MAX_LANES - 1) / others;
        int xm = x2 - 8 - lane * 4;
        return new int[][] { { x1, y1 }, { xm, y1 }, { xm, y2 }, { x2, y2 } };
    }

    /** The amount written on a line, or null if the step it leads to doesn't need any more. */
    @Nullable
    static String edgeLabel(Font font, TreeModel model, Edge e) {
        long need = model.remainingNeed(e);
        if (need <= 0) return null;
        if (e.label == null || e.labelNeed != need) {
            var p = edgePath(e);
            String amount = e.key.formatAmount(need, AmountFormat.SLOT);
            String s = amount + " needed";
            float room = p[1][0] - p[0][0] - 6;
            e.label = font.width(s) * 0.55f > room ? amount + "×" : s;
            e.labelNeed = need;
        }
        return e.label;
    }

    static void edgeLabelText(com.mojang.blaze3d.vertex.PoseStack pose, net.minecraft.client.renderer.MultiBufferSource buffers,
            Font font, TreeModel model, Edge e) {
        String label = edgeLabel(font, model, e);
        if (label == null) return;
        // label sits on this edge's own first segment, right after the source - never shared with another edge
        var p = edgePath(e);
        text(pose, buffers, font, label, p[0][0] + 3, p[0][1] - 6, 0.55f, theme.lineLabel);
    }

    /** Like GuiGraphics.drawString, but into any buffer. */
    private static void text(com.mojang.blaze3d.vertex.PoseStack pose, net.minecraft.client.renderer.MultiBufferSource buffers,
            Font font, String s, float x, float y, float scale, int color) {
        pose.pushPose();
        pose.translate(x, y, 0);
        pose.scale(scale, scale, 1);
        font.drawInBatch(s, 0, 0, color, false, pose.last().pose(), buffers, Font.DisplayMode.NORMAL, 0, 15728880,
                font.isBidirectional());
        pose.popPose();
    }
    /** Everything about a card that only changes when the server sends an update; computed when first drawn after it. */
    static void view(TreeModel model, Font font, Node n) {
        if (n.viewVersion == model.version) return;
        n.viewVersion = model.version;
        Status st = model.statusNow(n);
        var s = n.state = model.state(n);
        var ks = model.keys.get(n.key);
        int W = TreeModel.NODE_W;
        if (n.name == null) {
            n.name = theme.readable(font.plainSubstrByWidth(n.key.getDisplayName().getString(), W - 26));
        }

        List<String> lines = new ArrayList<>(3);
        if (n == model.root && model.last != null && model.last.finalOutput != null) {
            long total = model.last.finalOutput.amount();
            lines.add("Done " + fmt(n.key, total - model.last.remainingAmount) + "/" + fmt(n.key, total));
        } else if (ks != null && ks.stored() > 0) {
            lines.add(fmt(n.key, ks.stored()) + " ready");
        }
        if (ks != null && ks.missing() > 0) lines.add(0, theme.codeProblem + fmt(n.key, ks.missing()) + " missing");
        long inMachines = s != null ? s.inMachines() : ks != null ? ks.active() : 0;
        var problem = model.hasProblem(s) ? s.problem() : null;
        if (problem != null) lines.add(theme.codeProblem + theme.readable(problemText(problem)));
        else if (inMachines > 0 && st == Status.QUEUED) lines.add(theme.codeWaiting + fmt(n.key, inMachines) + " queued");
        else if (inMachines > 0) lines.add(theme.codeWorking + fmt(n.key, inMachines) + " in machine");
        // Measured fact for machines we can't read: how long since anything came back.
        if (problem == null && s != null && s.inMachines() > 0 && s.progressing() == null
                && s.sinceOutputTicks() >= 600) {
            lines.add(theme.codeWaiting + "No output for " + fmtDuration(s.sinceOutputTicks() * 50L));
        }
        if (ks != null && ks.pending() > 0) lines.add(theme.codeWaiting + fmt(n.key, ks.pending()) + " to do");
        if (lines.isEmpty()) {
            if (!n.isLeaf()) lines.add(theme.codeFaint + "✔ Done");
            // Nothing of this item is in the CPU, in machines or scheduled. Say what that actually means:
            else if (model.consumersHaveRunsLeft(n)) lines.add(theme.codeWaiting + "Waiting for more"); // needed, but none here yet
            else if (model.consumersStillWorking(n)) lines.add(theme.codeFaint + "✔ All handed to next step");
            else lines.add(theme.codeFaint + "✔ All used");
        }
        n.line1 = lines.get(0);
        n.line2 = lines.size() > 1 ? lines.get(1) : null;

        // machine chip: show the machine with a problem first, otherwise the first one
        n.chipJam = problem != null;
        var m = n.chip = s == null || s.machines().isEmpty() ? null : problem != null ? problem : s.machines().get(0);
        if (m == null) return;
        // A machine runs one recipe at a time. Only show its progress on the step it's actually working on
        // (decided by the machine's own current recipe / input; falls back to AE2's count if it can't tell).
        n.chipHere = m.workingOnThisStep(s.inMachines());
        String status = theme.readable(chipStatus(m));
        if (!n.chipHere && m.state() == MachineState.WORKING) {
            // our items may be sitting in it, but it's processing something else right now
            status = s.inMachines() > 0 ? "§equeued" : "§7busy";
        }
        String more = s.machines().size() > 1 ? " §e+" + (s.machines().size() - 1) : "";
        // use all the space up to the status text; cut with "…" only if it really doesn't fit
        int total = (int) ((W - 12 - 14) / 0.6f);
        int statusW = font.width(status);
        int maxNameW = total - statusW - font.width(more) - 6;
        String mname = theme.readable(m.name().getString());
        if (font.width(mname) > maxNameW) {
            mname = font.plainSubstrByWidth(mname, Math.max(10, maxNameW - font.width("…"))).stripTrailing() + "…";
        }
        n.chipName = mname + more;
        n.chipStatus = status;
        n.chipStatusX = total - statusW - 2;
    }

    /** The machine strip's background and progress. @return true if the mouse is over it */
    private static boolean drawChip(GuiGraphics g, Node n, float shake, boolean mouse, double wmx, double wmy) {
        var m = n.chip;
        if (m == null) return false;
        int x = nodeX(n, shake), y = Math.round(n.y), H = TreeModel.NODE_H;
        int cx0 = x + 6, cy0 = y + H + 1, cx1 = x + TreeModel.NODE_W - 6, cy1 = cy0 + TreeModel.CHIP_H;
        boolean hover = mouse && wmx >= cx0 && wmx < cx1 && wmy >= cy0 && wmy < cy1;
        var b = g.bufferSource().getBuffer(net.minecraft.client.renderer.RenderType.gui());
        var pm = g.pose().last().pose();
        // starts below the card's border, however thick that is
        rect(b, pm, cx0, y + H + thin, cx1, cy1, hover ? theme.chipHover : n.chipJam ? theme.chipProblem : theme.chip);
        if (n.chipHere && m.state() == MachineState.WORKING && m.hasProgress()) {
            rect(b, pm, cx0, cy1 - thin, cx0 + (int) ((cx1 - cx0) * m.fraction()), cy1, theme.chipProgress);
        }
        return hover;
    }

    /** The card's own texts, without the shaking. */
    static void nodeText(com.mojang.blaze3d.vertex.PoseStack pose, net.minecraft.client.renderer.MultiBufferSource buffers,
            Font font, Node n) {
        int x = Math.round(n.x), y = Math.round(n.y);
        text(pose, buffers, font, n.name, x + 23, y + 4, 1, n.status == Status.DONE ? theme.cardNameDone : theme.cardName);
        text(pose, buffers, font, n.line1, x + 23, y + 14, 0.62f, theme.cardLine);
        if (n.line2 != null) text(pose, buffers, font, n.line2, x + 23, y + 14 + 6.2f, 0.62f, theme.cardLine);
    }

    /** The texts of the machine strip below the card. */
    static void stripText(com.mojang.blaze3d.vertex.PoseStack pose, net.minecraft.client.renderer.MultiBufferSource buffers,
            Font font, Node n) {
        int x = Math.round(n.x), y = Math.round(n.y);
        if (n.chip != null) {
            float cx = x + 6 + 13, cy = y + TreeModel.NODE_H + 1 + 3;
            text(pose, buffers, font, n.chipName, cx, cy, 0.6f, theme.chipName);
            text(pose, buffers, font, n.chipStatus, cx + n.chipStatusX * 0.6f, cy, 0.6f, theme.chipStatus);
        }
    }

    private static MachineInfo pendingChip;

    private record PanelRequest(MachineInfo machine, SnapshotData.PatternState step, boolean forThisStep) {}

    @Nullable
    private static PanelRequest hoverPanel;

    private static final int SLOT = 18;

    /** Compact machine panel: name + position, slots in one row (in → out), real progress, one status line. */
    private static void drawMachinePanel(GuiGraphics g, Font font, PanelRequest req, int mx, int my, int sw, int sh) {
        var m = req.machine();
        var pose = g.pose();
        // ---- measure
        var groups = m.inventory();
        boolean running = m.state() == MachineState.WORKING || m.state() == MachineState.WAITING;
        // Prefer EMI's own recipe box for the recipe the machine is running; fall back to our compact row.
        var emiBox = running ? dev.ae2lattice.client.compat.EmiRecipeView.get(m.recipeId()) : null;
        var recipe = running && emiBox == null ? m.recipe() : List.<SnapshotData.InvGroup>of();
        int emiW = emiBox != null ? emiBox.getWidth(font) : 0, emiH = emiBox != null ? emiBox.getHeight() : 0;
        int rowW = Math.max(Math.max(rowWidth(groups), rowWidth(recipe) + 52), emiW);
        String pos = m.pos().getX() + " " + m.pos().getY() + " " + m.pos().getZ();
        int headW = font.width(m.name()) + 6 + (int) (font.width(pos) * 0.75f);
        String statusLine = null;
        int statusColor = 0xFFFF7070;
        var problem = m.state().problem ? m : null;
        if (problem != null) statusLine = "⚠ " + problemText(problem);
        else if (req.step().servedBy() != null) {
            statusLine = "outputs go to " + req.step().servedBy().getString() + " first";
            statusColor = 0xFFFFE66D;
        } else if (m.target() == SnapshotData.Target.OTHER && m.state() == MachineState.WORKING) {
            statusLine = "making " + (m.busyWith().isEmpty() ? "another recipe" : m.busyWith().getHoverName().getString());
            statusColor = 0xFFFFE66D;
        }
        boolean bar = req.forThisStep() && m.state() == MachineState.WORKING && m.hasProgress();
        int w = Math.max(headW, Math.max(rowW, statusLine != null ? font.width(statusLine) : 0)) + 12;
        int h = 6 + 10 + (emiBox != null ? emiH + 4 : 0) + (recipe.isEmpty() ? 0 : SLOT + 4) + (groups.isEmpty() ? 0 : 7 + SLOT + 2)
                + (bar ? 6 : 0) + (statusLine != null ? 11 : 0) + 4;
        int x = mx + 12, y = my + 10;
        if (x + w > sw - 4) x = mx - 12 - w;
        if (y + h > sh - 4) y = sh - 4 - h;

        pose.pushPose();
        pose.translate(0, 0, 300);
        // Minecraft's own tooltip background (notched corners, purple gradient border)
        net.minecraft.client.gui.screens.inventory.tooltip.TooltipRenderUtil.renderTooltipBackground(
                g, x + 3, y + 3, w - 6, h - 6, 0);

        int cx = x + 6, cy = y + 5;
        g.drawString(font, m.name(), cx, cy, 0xFFFFFFFF, false);
        pose.pushPose();
        pose.translate(cx + font.width(m.name()) + 6, cy + 2, 0);
        pose.scale(0.75f, 0.75f, 1);
        g.drawString(font, pos, 0, 0, 0xFF888888, false);
        pose.popPose();
        cy += 11;

        if (emiBox != null) {
            // the recipe the machine is running, drawn by EMI exactly like its own hover box
            emiBox.renderImage(font, cx, cy, g);
            cy += emiH + 4;
        }
        if (!recipe.isEmpty()) {
            // the running recipe: GregTech already took these inputs out of the slots
            pose.pushPose();
            pose.translate(cx, cy + 6, 0);
            pose.scale(0.6f, 0.6f, 1);
            g.drawString(font, "processing", 0, 0, 0xFF66BB6A, false);
            pose.popPose();
            drawRow(g, font, recipe, cx + 52, cy, false);
            cy += SLOT + 4;
        }
        if (!groups.isEmpty()) {
            drawRow(g, font, groups, cx, cy, true);
            cy += 7 + SLOT + 2;
        }
        if (bar) {
            float frac = m.fraction();
            g.fill(cx, cy + 1, x + w - 6, cy + 3, 0xFF333333);
            g.fill(cx, cy + 1, cx + (int) ((x + w - 6 - cx) * frac), cy + 3, 0xFF66BB6A);
            cy += 6;
        }
        if (statusLine != null) g.drawString(font, statusLine, cx, cy + 1, statusColor, false);
        pose.popPose();
    }

    private static int rowWidth(List<SnapshotData.InvGroup> groups) {
        int w = 0;
        for (var gr : groups) w += groupWidth(gr) + 6;
        if (groups.stream().anyMatch(gr -> gr.kind().equals("out"))) w += 10;
        return w;
    }

    /** One row of groups: [in] [fuel] → [out]. Labels above the slots only for the real-slots row. */
    private static void drawRow(GuiGraphics g, Font font, List<SnapshotData.InvGroup> groups, int x, int y,
            boolean labels) {
        var pose = g.pose();
        int gx = x;
        int sy = labels ? y + 7 : y;
        boolean arrowDone = false;
        for (var gr : groups) {
            if (gr.kind().equals("out") && !arrowDone) {
                g.drawString(font, "→", gx, sy + 5, 0xFF888888, false);
                gx += 10;
                arrowDone = true;
            }
            if (labels) {
                pose.pushPose();
                pose.translate(gx, y, 0);
                pose.scale(0.6f, 0.6f, 1);
                g.drawString(font, gr.kind(), 0, 0, 0xFF888888, false);
                pose.popPose();
            }
            int sx = gx;
            for (var st : gr.items()) {
                boolean full = labels && gr.kind().equals("out") && st.getCount() >= st.getMaxStackSize();
                slot(g, sx, sy, full);
                g.renderItem(st, sx + 1, sy + 1);
                g.renderItemDecorations(font, st, sx + 1, sy + 1);
                sx += SLOT;
            }
            if (gr.emptySlots() > 0 && gr.items().size() < 9) {
                slot(g, sx, sy, false);
                sx += SLOT;
            }
            for (int i = 0; i < gr.fluids().size(); i++) {
                tank(g, font, sx, sy, gr.fluids().get(i), gr.fluidCapacity().get(i));
                sx += SLOT;
            }
            gx += groupWidth(gr) + 6;
        }
    }

    private static int groupWidth(SnapshotData.InvGroup gr) {
        int n = gr.items().size() + (gr.emptySlots() > 0 && gr.items().size() < 9 ? 1 : 0) + gr.fluids().size();
        return Math.max(1, n) * SLOT;
    }

    private static void slot(GuiGraphics g, int x, int y, boolean warn) {
        g.fill(x, y, x + SLOT, y + SLOT, warn ? 0xFFFF5555 : 0xFF373737);
        g.fill(x + 1, y + 1, x + SLOT, y + SLOT, warn ? 0xFFFF5555 : 0xFFFFFFFF);
        g.fill(x + 1, y + 1, x + SLOT - 1, y + SLOT - 1, 0xFF8B8B8B);
    }

    private static void tank(GuiGraphics g, Font font, int x, int y, net.minecraftforge.fluids.FluidStack fluid, int cap) {
        g.fill(x, y, x + SLOT, y + SLOT, 0xFF555555);
        g.fill(x + 1, y + 1, x + SLOT - 1, y + SLOT - 1, 0xFF222222);
        int color = net.minecraftforge.client.extensions.common.IClientFluidTypeExtensions.of(fluid.getFluid())
                .getTintColor(fluid) | 0xFF000000;
        float frac = cap > 0 ? Math.min(1f, fluid.getAmount() / (float) cap) : 1f;
        int fh = Math.max(1, (int) ((SLOT - 2) * frac));
        g.fill(x + 1, y + SLOT - 1 - fh, x + SLOT - 1, y + SLOT - 1, color);
        int mb = fluid.getAmount();
        String amt = mb >= 1000 ? (mb % 1000 == 0 ? (mb / 1000) + "B" : String.format("%.1fB", mb / 1000.0)) : mb + "";
        var pose = g.pose();
        pose.pushPose();
        pose.translate(x + SLOT - 1 - font.width(amt) * 0.5f, y + SLOT - 5, 200);
        pose.scale(0.5f, 0.5f, 1);
        g.drawString(font, amt, 0, 0, 0xFFFFFFFF, true);
        pose.popPose();
    }

    private static void registerChipClick(MachineInfo m) {
        pendingChip = m; // consumed by the click handler this frame
    }

    private static List<Component> nodeTooltip(TreeModel model, Node n, Status st) {
        var out = new ArrayList<Component>();
        out.add(n.key.getDisplayName().copy().withStyle(ChatFormatting.WHITE));
        var ks = model.keys.get(n.key);
        if (ks != null) {
            if (ks.missing() > 0) {
                out.add(Component.literal("⚠ " + fmt(n.key, ks.missing()) + " missing in ME storage").withStyle(ChatFormatting.RED));
            }
            if (ks.stored() > 0) out.add(Component.literal(fmt(n.key, ks.stored()) + " ready").withStyle(ChatFormatting.GRAY));
            if (ks.active() > 0) out.add(Component.literal(fmt(n.key, ks.active()) + " in machine").withStyle(ChatFormatting.GREEN));
            if (ks.pending() > 0) out.add(Component.literal(fmt(n.key, ks.pending()) + " to do").withStyle(ChatFormatting.GOLD));
        }
        var s = model.state(n);
        long finished = model.finishedRuns(n);
        if (finished >= 0) {
            out.add(Component.literal(finished + " of " + n.totalRuns + (n.totalRuns == 1 ? " run finished" : " runs finished"))
                    .withStyle(ChatFormatting.GRAY));
        }
        if (s != null) {
            if (s.servedBy() != null) {
                out.add(Component.literal("Waiting: AE2 gives these outputs to ").append(s.servedBy())
                        .append(" first").withStyle(ChatFormatting.YELLOW));
            }
            if (s.inMachines() > 0 && s.sinceOutputTicks() >= 20) {
                out.add(Component.literal("Last output: " + fmtDuration(s.sinceOutputTicks() * 50L) + " ago").withStyle(ChatFormatting.GRAY));
            }
            for (var m : s.machines()) {
                if (model.hasProblem(s) && m.state().problem) {
                    out.add(Component.literal("⚠ ").append(m.name()).append(": " + problemText(m)).withStyle(ChatFormatting.RED));
                }
            }
        } else if (n.isLeaf() && n != model.root) {
            out.add(Component.literal("Raw material, pulled from ME storage").withStyle(ChatFormatting.DARK_GRAY));
        }
        return out;
    }

    private static List<Component> chipTooltip(List<MachineInfo> ms) {
        var out = new ArrayList<Component>();
        for (int i = 0; i < Math.min(5, ms.size()); i++) {
            var m = ms.get(i);
            out.add(m.name().copy().withStyle(i == 0 ? ChatFormatting.WHITE : ChatFormatting.GRAY));
            out.add(Component.literal("  " + chipStatus(m)));
            if (m.target() == SnapshotData.Target.OTHER && m.state() == MachineState.WORKING) {
                var what = m.busyWith().isEmpty() ? Component.literal("other recipe") : m.busyWith().getHoverName();
                out.add(Component.literal("  making ").append(what).withStyle(ChatFormatting.YELLOW));
            }
            if (m.reason() != null) out.add(Component.literal("  ").append(m.reason()).withStyle(ChatFormatting.RED));
            out.add(Component.literal("  " + m.pos().getX() + ", " + m.pos().getY() + ", " + m.pos().getZ()
                    + "  (" + m.dimension().getPath() + ")").withStyle(ChatFormatting.DARK_GRAY));
        }
        if (ms.size() > 5) out.add(Component.literal("…and " + (ms.size() - 5) + " more").withStyle(ChatFormatting.DARK_GRAY));
        out.add(Component.literal("Click to highlight").withStyle(ChatFormatting.DARK_GRAY));
        return out;
    }

    /** Short status text, straight from what the machine reports. */
    private static String chipStatus(MachineInfo m) {
        return switch (m.state()) {
            case WORKING -> m.isPercent() ? "§a" + m.progress() + "%" : m.maxProgress() > 0
                    ? "§a" + secs(m.progress()) + " / " + secs(m.maxProgress()) + "s"
                    : "§aworking";
            case IDLE -> "§7idle";
            case WAITING -> "§c" + problemText(m);
            case SUSPENDED -> "§cswitched off";
            case NO_FUEL -> "§cno fuel";
            case OUTPUT_FULL -> "§coutput full";
            case INPUT_FULL -> "§einput full";
            case UNLOADED -> "§7not loaded";
            case UNKNOWN -> "§7(no status)";
        };
    }

    private static String problemText(MachineInfo m) {
        return switch (m.state()) {
            case WAITING -> m.reason() != null ? m.reason().getString() : "waiting";
            case SUSPENDED -> "switched off";
            case NO_FUEL -> "no fuel";
            case OUTPUT_FULL -> "output full";
            default -> m.state().name().toLowerCase();
        };
    }

    private static String secs(int ticks) {
        return String.format("%.1f", ticks / 20.0);
    }

    private static void drawFlyers(GuiGraphics g, long now, float vx0, float vy0, float vx1, float vy1) {
        var mc = Minecraft.getInstance();
        var pose = g.pose();
        var it = flyers.iterator();
        while (it.hasNext()) {
            var f = it.next();
            float t = (now - f.start) / (float) f.dur;
            if (t < 0) continue;
            if (t >= 1) {
                it.remove();
                continue;
            }
            if (level.target == ZoomLevel.VERY_FAR) continue;
            float px, py, scale;
            if (f.pop) {
                px = f.node.x + TreeModel.NODE_W - 8 + t * 14;
                py = f.node.y + 4 - t * 14;
                scale = 0.55f + 0.25f * (float) Math.sin(t * Math.PI);
            } else {
                // straight along the drawn line, no hop
                float te = t < 0.5f ? 2 * t * t : 1 - (float) Math.pow(-2 * t + 2, 2) / 2;
                float[] pt = along(edgePath(f.edge), te, f.edge.outPort * level.growth(), f.edge.inPort * level.growth());
                px = pt[0];
                py = pt[1];
                scale = 0.7f;
            }
            if (px < vx0 - 8 || px > vx1 + 8 || py < vy0 - 8 || py > vy1 + 8) continue;
            if (f.key instanceof AEItemKey) {
                icons.add(f.icon, px - 8 * scale, py - 8 * scale, 60, scale);
                continue;
            }
            pose.pushPose();
            pose.translate(px, py, 60);
            pose.scale(scale, scale, 1);
            AEKeyRendering.drawInGui(mc, g, -8, -8, f.key);
            pose.popPose();
        }
        icons.draw(g);
    }

    /** @param down1 how much lower the line starts (and ends: {@code down2}) because the cards are taller */
    private static float[] along(int[][] path, float t, float down1, float down2) {
        var p = new float[path.length][];
        for (int i = 0; i < p.length; i++) p[i] = new float[] { path[i][0], path[i][1] + (i < 2 ? down1 : down2) };
        float total = 0;
        float[] seg = new float[p.length - 1];
        for (int i = 0; i < seg.length; i++) {
            seg[i] = Math.abs(p[i + 1][0] - p[i][0]) + Math.abs(p[i + 1][1] - p[i][1]);
            total += seg[i];
        }
        float d = t * total;
        for (int i = 0; i < seg.length; i++) {
            if (d <= seg[i] || i == seg.length - 1) {
                float k = seg[i] == 0 ? 0 : Math.min(1, d / seg[i]);
                return new float[] { p[i][0] + (p[i + 1][0] - p[i][0]) * k, p[i][1] + (p[i + 1][1] - p[i][1]) * k };
            }
            d -= seg[i];
        }
        return p[p.length - 1];
    }

   /** Same info as AE2's own CPU tooltip: name, storage, co-processors, current job, progress + time. */
    private static List<com.mojang.datafixers.util.Either<net.minecraft.network.chat.FormattedText,
            net.minecraft.world.inventory.tooltip.TooltipComponent>> cpuTooltipRich(
            CraftingStatusMenu.CraftingCpuListEntry cpu, String name) {
        var out = new ArrayList<com.mojang.datafixers.util.Either<net.minecraft.network.chat.FormattedText,
                net.minecraft.world.inventory.tooltip.TooltipComponent>>();
        var lines = cpuTooltip(cpu, name);
        var job = cpu.currentJob();
        for (int i = 0; i < lines.size(); i++) {
            // the "Crafting N <item>" line gets the item's icon in front of it
            if (job != null && i == lines.size() - 2) out.add(com.mojang.datafixers.util.Either.right(new IconLine(job.what(), lines.get(i))));
            else out.add(com.mojang.datafixers.util.Either.left(lines.get(i)));
        }
        return out;
    }

    private static List<Component> cpuTooltip(CraftingStatusMenu.CraftingCpuListEntry cpu, String name) {
        final int num = 0x8C8CFF, bad = 0xFF4545;
        var out = new ArrayList<Component>();
        out.add(Component.literal(name));
        long kb = cpu.storage() / 1024;
        String storage = cpu.storage() % 1024 == 0 && kb > 0
                ? (kb >= 1024 && kb % 1024 == 0 ? (kb / 1024) + "M" : kb + "k") : String.valueOf(cpu.storage());
        out.add(Component.literal(storage).withStyle(s -> s.withColor(num))
                .append(Component.literal(" Storage").withStyle(ChatFormatting.GRAY)));
        if (cpu.coProcessors() > 0) {
            out.add(Component.literal(String.valueOf(cpu.coProcessors())).withStyle(s -> s.withColor(num))
                    .append(Component.literal(" Co-Processors").withStyle(ChatFormatting.GRAY)));
        }
        var job = cpu.currentJob();
        if (job != null) {
            out.add(Component.literal("Crafting ").withStyle(ChatFormatting.GRAY)
                    .append(Component.literal(fmt(job.what(), job.amount())).withStyle(s -> s.withColor(num)))
                    .append(Component.literal(" ").append(job.what().getDisplayName()).withStyle(ChatFormatting.GRAY)));
            out.add(Component.literal("Crafted ").withStyle(ChatFormatting.GRAY)
                    .append(Component.literal(String.format("%.2f%%", cpu.progress() * 100)).withStyle(s -> s.withColor(bad)))
                    .append(Component.literal(" in ").withStyle(ChatFormatting.GRAY))
                    .append(Component.literal(shortDuration(TimeUnit.NANOSECONDS.toMillis(cpu.elapsedTimeNanos())))
                            .withStyle(s -> s.withColor(num))));
        }
        return out;
    }

    private static String shortDuration(long ms) {
        long s = ms / 1000, h = s / 3600, m = (s / 60) % 60;
        if (h > 0) return h + "h" + m + "m";
        if (m > 0) return m + "m" + (s % 60) + "s";
        return (s % 60) + "s";
    }

    // ---- AE2's own CPU list, drawn exactly like appeng.client.gui.widgets.CPUSelectionList
    private static final net.minecraft.resources.ResourceLocation AE_STATES =
            new net.minecraft.resources.ResourceLocation("ae2", "textures/guis/states.png");
    private static final net.minecraft.resources.ResourceLocation CREATIVE_TABS =
            new net.minecraft.resources.ResourceLocation("textures/gui/container/creative_inventory/tabs.png");
    private static final int CPU_ROWS = 6;
    private static int cpuScroll;
    private static int cpuListX, cpuListY, cpuListW, cpuListH;

    /** AE2-style CPU list (no extra window frame), filling the side column from top to bottom. */
    private static void drawAeCpuList(GuiGraphics g, Font font, CraftingStatusMenu sm, int px, int py, int bottom,
            int mx, int my) {
        var mc = Minecraft.getInstance();
        var pose = g.pose();
        g.drawString(font, Component.translatable("gui.ae2.CraftingCPUs"), px + 1, py + 1, theme.cpuText, false);

        // sunken list box: rows (67 wide buttons) + scrollbar track, same look as AE2's texture
        int bx0 = px, by0 = py + 12, rowsW = 69, trackW = 14, bx1 = bx0 + 2 + rowsW + trackW, by1 = bottom;
        cpuListX = bx0; cpuListY = by0; cpuListW = bx1 - bx0; cpuListH = by1 - by0;
        g.fill(bx0, by0, bx1, by1, theme.edgeDark);                   // dark top/left edge
        g.fill(bx0 + 1, by0 + 1, bx1, by1, theme.edgeLight);          // light bottom/right edge
        int rx0 = bx0 + 1, ry0 = by0 + 1, rx1 = rx0 + rowsW, ry1 = by1 - 1;
        g.fill(rx0, ry0, rx1, ry1, theme.cpuRows);                    // rows background
        int rows = Math.max(1, (ry1 - ry0) / 23);
        for (int r = 1; r <= rows; r++) {
            int sy = ry0 + r * 23 - 1;
            if (sy < ry1) g.fill(rx0, sy, rx1, sy + 1, theme.cpuSeparator); // separator lines like AE2
        }
        int tx0 = rx1 + 1, tx1 = bx1 - 1;
        g.fill(tx0, ry0, tx1, ry1, theme.cpuTrack);                   // scrollbar track

        var all = sm.cpuList.cpus();
        int hidden = Math.max(0, all.size() - rows);
        cpuScroll = Math.max(0, Math.min(cpuScroll, hidden));
        int trackH = ry1 - ry0;
        int handleY = ry0 + (hidden == 0 ? 0 : (int) ((trackH - 15) * (cpuScroll / (float) hidden)));
        tint(theme.scrollerTint);
        g.blit(CREATIVE_TABS, tx0, handleY, hidden == 0 ? 244 : 232, 0, 12, 15, 256, 256);
        noTint();

        int x = rx0 + 1, y = ry0;
        int selected = sm.getSelectedCpuSerial();
        for (int i = cpuScroll; i < Math.min(all.size(), cpuScroll + rows); i++) {
            var cpu = all.get(i);
            boolean sel = cpu.serial() == selected;
            tint(sel ? theme.cpuTintSelected : theme.cpuTint);
            g.blit(AE_CPU_SELECTOR, x, y, 100, 0, 67, 22, 256, 256);
            noTint();

            String name = cpu.name() != null ? cpu.name().getString() : "CPU #" + cpu.serial();
            pose.pushPose();
            pose.translate(x + 3, y + 3, 0);
            pose.scale(0.8f, 0.8f, 1);
            g.drawString(font, fitted(font, theme.readable(name), (int) ((67 - 6) / 0.8f)), 0, 0, theme.cpuText, false);
            pose.popPose();

            // info bar at 60% scale, like AE2
            pose.pushPose();
            pose.translate(x + 2, y + 22 - 12, 0);
            pose.scale(0.6f, 0.6f, 1);
            int ix = 0;
            var job = cpu.currentJob();
            if (job != null) {
                greyIcon(g, ix, 48, 144);                                     // craft hammer
                ix += 16 + 2;
                String amt = job.what().formatAmount(job.amount(), AmountFormat.SLOT);
                g.drawString(font, amt, ix, 4, theme.cpuText, false);
                ix += font.width(amt) + 1;
                AEKeyRendering.drawInGui(mc, g, ix, 0, job.what());
            } else {
                g.blit(AE_STATES, ix, 0, 64, 64, 16, 16, 256, 256);           // storage level icon
                ix += 16 + 1;
                String st = formatStorage(cpu.storage());
                g.drawString(font, st, ix, 4, theme.cpuText, false);
                ix += font.width(st) + 1;
                if (cpu.coProcessors() > 0) {
                    greyIcon(g, ix, 64, 16);                                  // co-processor icon
                    ix += 16;
                    g.drawString(font, compact(cpu.coProcessors()), ix, 4, theme.cpuText, false);
                }
            }
            pose.popPose();
            if (job != null) {
                int progress = (int) (cpu.progress() * (67 - 1));
                g.fill(x + 1, y + 22 - 2, x + progress, y + 22 - 1, sel ? theme.cpuProgressSelected : theme.cpuProgress);
            }

            int serial = cpu.serial();
            hits.add(new Hit(x, y, x + 67, y + 22, () -> switchCpu(sm, serial), null, mx >= x && mx < x + 67 && my >= y && my < y + 22 ? cpuTooltipRich(cpu, name) : null));
            y += 22 + 1;
        }
    }

    /** One of AE2's dark grey icons, bright enough for the theme's CPU buttons. */
    private static void greyIcon(GuiGraphics g, int x, int u, int v) {
        float b = theme.cpuIconBrightness;
        RenderSystem.setShaderColor(b, b, b, 1);
        g.blit(AE_STATES, x, 0, u, v, 16, 16, 256, 256);
        noTint();
    }

    /** Multiplies the textures drawn next with this colour, until {@link #noTint()}. */
    private static void tint(int rgb) {
        RenderSystem.setShaderColor(((rgb >> 16) & 255) / 255f, ((rgb >> 8) & 255) / 255f, (rgb & 255) / 255f, 1);
    }

    private static void noTint() {
        RenderSystem.setShaderColor(1, 1, 1, 1);
    }

    static void switchCpu(CraftingStatusMenu sm, int serial) {
        if (serial == sm.getSelectedCpuSerial()) return; // already showing this CPU
        sm.selectCpu(serial);
        ClientState.MODEL.clear();
        ClientState.resubscribe(); // ask the server for the full tree of the new CPU
        needFit = snapLevel = true;
        flyers.clear();
    }

    private static String formatStorage(long bytes) {
        if (bytes >= 1_000_000_000) return compact(bytes); // some mods' CPUs report absurdly large numbers
        if (bytes >= 1_000_000) return String.format("%.2fM", bytes / 1_000_000.0);
        if (bytes >= 1_000) return String.format("%.2fK", bytes / 1_000.0);
        return String.valueOf(bytes);
    }

    /** Small numbers as they are, big ones shortened: 64, 9999, 12.5K, 2.15G, 9.22E */
    private static String compact(long n) {
        if (n < 10_000) return String.valueOf(n);
        double v = n;
        int unit = -1;
        while (v >= 1000 && unit < 5) {
            v /= 1000;
            unit++;
        }
        return String.format(v < 10 ? "%.2f" : v < 100 ? "%.1f" : "%.0f", v) + "KMGTPE".charAt(unit);
    }

    /** Cuts text that is wider than {@code width} and marks the cut with "…". */
    private static String fitted(Font font, String s, int width) {
        if (font.width(s) <= width) return s;
        return font.plainSubstrByWidth(s, Math.max(0, width - font.width("…"))).stripTrailing() + "…";
    }

    private static boolean overCpuList(double mx, double my) {
        return mx >= cpuListX && mx < cpuListX + cpuListW && my >= cpuListY && my < cpuListY + cpuListH;
    }

    // ============================================================================================
    // input

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onMousePressed(ScreenEvent.MouseButtonPressed.Pre e) {
        if (!active(e.getScreen())) return;
        e.setCanceled(true);
        double mx = e.getMouseX(), my = e.getMouseY();
        if (e.getButton() == GLFW.GLFW_MOUSE_BUTTON_LEFT) {
            for (var hit : hits) {
                if (hit.contains(mx, my) && hit.click != null) {
                    playClick();
                    hit.click.run();
                    return;
                }
            }
            if (pendingChip != null && inGraph(mx, my) && overChip(mx, my)) {
                highlight(pendingChip, Screen.hasShiftDown());
                return;
            }
        }
        if (inGraph(mx, my)) {
            dragging = true;
            dragMoved = false;
        }
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onMouseReleased(ScreenEvent.MouseButtonReleased.Pre e) {
        if (!active(e.getScreen())) return;
        e.setCanceled(true);
        dragging = false;
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onMouseDragged(ScreenEvent.MouseDragged.Pre e) {
        if (!active(e.getScreen())) return;
        e.setCanceled(true);
        if (dragging) {
            camX -= (float) (e.getDragX() / zoom);
            camY -= (float) (e.getDragY() / zoom);
            dragMoved = true;
        }
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onMouseScrolled(ScreenEvent.MouseScrolled.Pre e) {
        if (!active(e.getScreen())) return;
        e.setCanceled(true);
        double mx = e.getMouseX(), my = e.getMouseY();
        if (overCpuList(mx, my)) {
            cpuScroll += e.getScrollDelta() > 0 ? -1 : 1;
            return;
        }
        if (!inGraph(mx, my)) return;
        float nz = Math.max(minZoom(), Math.min(3f, zoom * (e.getScrollDelta() > 0 ? ZOOM_STEP : 1 / ZOOM_STEP)));
        // zoom around the cursor
        float wx = (float) ((mx - gx0) / zoom + camX), wy = (float) ((my - gy0) / zoom + camY);
        zoom = nz;
        camX = (float) (wx - (mx - gx0) / zoom);
        camY = (float) (wy - (my - gy0) / zoom);
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onKeyPressed(ScreenEvent.KeyPressed.Pre e) {
        if (!active(e.getScreen())) return;
        int key = e.getKeyCode();
        var mc = Minecraft.getInstance();
        if (key == GLFW.GLFW_KEY_ESCAPE || mc.options.keyInventory.matches(key, e.getScanCode())) return; // let it close
        e.setCanceled(true);
        if (key == GLFW.GLFW_KEY_F) needFit = true;
        if (key == GLFW.GLFW_KEY_G) setTreeMode(false);
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onCharTyped(ScreenEvent.CharacterTyped.Pre e) {
        if (active(e.getScreen())) e.setCanceled(true);
    }

    private static boolean inGraph(double x, double y) {
        return x >= gx0 && x < gx1 && y >= gy0 && y < gy1;
    }

    private static boolean overChip(double mx, double my) {
        if (level.target != ZoomLevel.CLOSE) return false; // no machines shown
        double wx = (mx - gx0) / zoom + camX, wy = (my - gy0) / zoom + camY;
        for (var n : ClientState.MODEL.nodes) {
            var s = ClientState.MODEL.state(n);
            if (s == null || s.machines().isEmpty()) continue;
            view(ClientState.MODEL, Minecraft.getInstance().font, n);
            int cx0 = Math.round(n.x) + 6, cy0 = Math.round(n.y) + TreeModel.NODE_H + 1;
            if (wx >= cx0 && wx < cx0 + TreeModel.NODE_W - 12 && wy >= cy0 && wy < cy0 + TreeModel.CHIP_H) {
                pendingChip = n.chip;
                return true;
            }
        }
        return false;
    }

    private static void highlight(MachineInfo m, boolean keepOpen) {
        highlightAt(m.pos(), m.dimension(), m.name(), keepOpen);
    }

    private static void highlightAt(net.minecraft.core.BlockPos pos, net.minecraft.resources.ResourceLocation dim,
            Component name, boolean keepOpen) {
        highlightImpl(new MachineInfo(pos, dim, ItemStack.EMPTY, name, MachineState.UNKNOWN, 0, 0, null,
                SnapshotData.Target.UNKNOWN, ItemStack.EMPTY, List.of(), List.of(), null), keepOpen);
    }

    private static void highlightImpl(MachineInfo m, boolean keepOpen) {
        var mc = Minecraft.getInstance();
        playClick();
        Highlighter.highlight(m.pos(), m.dimension(), LatticeConfig.HIGHLIGHT_SECONDS.get());
        if (mc.player != null) {
            var here = mc.level != null && mc.level.dimension().location().equals(m.dimension());
            var msg = Component.literal("[Lattice] ").withStyle(ChatFormatting.AQUA)
                    .append(m.name().copy().withStyle(ChatFormatting.WHITE))
                    .append(Component.literal(" at " + m.pos().getX() + ", " + m.pos().getY() + ", " + m.pos().getZ())
                            .withStyle(ChatFormatting.GRAY));
            if (here) {
                double dist = Math.sqrt(mc.player.blockPosition().distSqr(m.pos()));
                msg.append(Component.literal(" (" + (int) dist + " blocks)").withStyle(ChatFormatting.DARK_GRAY));
            } else {
                msg.append(Component.literal(" in " + m.dimension()).withStyle(ChatFormatting.YELLOW));
            }
            mc.player.displayClientMessage(msg, false);
            if (!keepOpen && LatticeConfig.CLOSE_ON_HIGHLIGHT.get()) mc.player.closeContainer();
        }
    }

    // ============================================================================================
    // helpers

    private static void fit(TreeModel m) {
        float bw = m.maxX - m.minX + 40, bh = m.maxY - m.minY + 40;
        float vw = gx1 - gx0, vh = gy1 - gy0;
        if (vw <= 0 || vh <= 0) return;
        zoom = Math.max(SMALLEST_ZOOM, Math.min(1.5f, Math.min(vw / bw, vh / bh)));
        camX = m.minX - 20 - (vw / zoom - bw) / 2;
        camY = m.minY - 20 - (vh / zoom - bh) / 2;
        needFit = false;
    }

    /** No need to go further than seeing the whole job with some space around it. */
    private static float minZoom() {
        var m = ClientState.MODEL;
        float all = Math.min((gx1 - gx0) / (m.maxX - m.minX + 40), (gy1 - gy0) / (m.maxY - m.minY + 40));
        return m.hasJob ? Math.max(SMALLEST_ZOOM, Math.min(MIN_ZOOM, all * 0.8f)) : MIN_ZOOM;
    }

    private static int headerButton(GuiGraphics g, Font font, int right, String label, int mx, int my,
            Runnable click, List<Component> tooltip) {
        int w = font.width(label) + 12;
        int x0 = right - w, y0 = py0 + 3, x1 = right, y1 = py0 + 18;
        boolean hov = mx >= x0 && mx < x1 && my >= y0 && my < y1;
        mcButton(g, x0, y0, w, y1 - y0, hov);
        g.drawString(font, label, x0 + (w - font.width(label)) / 2, y0 + (y1 - y0 - 8) / 2, hov ? theme.buttonTextHover : theme.buttonText, true);
        hits.add(new Hit(x0, y0, x1, y1, click, tooltip));
        return x0 - 3;
    }

    /** 9x9 pixels, one row per number. */
    private static final int[] MOON = { 0b001110000, 0b011100000, 0b111000000, 0b111000000, 0b111000000, 0b111100011,
            0b011111110, 0b001111100, 0 };
    private static final int[] SUN = { 0b000010000, 0b010000010, 0b000111000, 0b001111100, 0b101111101, 0b001111100,
            0b000111000, 0b010000010, 0b000010000 };

    private static final List<Component> TO_DARK = List.of(Component.literal("Switch to the dark theme"));
    private static final List<Component> TO_LIGHT = List.of(Component.literal("Switch to the light theme"));

    /** A symbol instead of a word: the header is tight in small windows. */
    private static int themeButton(GuiGraphics g, int right, int mx, int my) {
        int size = 15, x0 = right - size, y0 = py0 + 3;
        boolean hov = mx >= x0 && mx < right && my >= y0 && my < y0 + size;
        mcButton(g, x0, y0, size, size, hov);
        int[] symbol = theme == Theme.DARK ? SUN : MOON;
        int color = hov ? theme.buttonTextHover : theme.buttonText;
        g.drawManaged(() -> {
            pixels(g, symbol, x0 + 4, y0 + 4, (color & 0xFCFCFC) >> 2 | 0xFF000000); // shadow like Minecraft's text
            pixels(g, symbol, x0 + 3, y0 + 3, color);
        });
        hits.add(new Hit(x0, y0, right, y0 + size, TreeOverlay::switchTheme, theme == Theme.DARK ? TO_LIGHT : TO_DARK));
        return x0 - 3;
    }

    private static void pixels(GuiGraphics g, int[] rows, int x, int y, int color) {
        for (int r = 0; r < rows.length; r++) {
            for (int c = 0; c < 9; c++) {
                if ((rows[r] >> (8 - c) & 1) != 0) g.fill(x + c, y + r, x + c + 1, y + r + 1, color);
            }
        }
    }

    /** Minecraft's own button texture (gui/widgets.png), 9-sliced like vanilla buttons. */
    private static final net.minecraft.resources.ResourceLocation WIDGETS =
            new net.minecraft.resources.ResourceLocation("textures/gui/widgets.png");

    private static final net.minecraft.resources.ResourceLocation AE_CPU_SELECTOR =
            new net.minecraft.resources.ResourceLocation("ae2", "textures/guis/cpu_selector.png");

    private static void mcButton(GuiGraphics g, int x, int y, int w, int h, boolean highlighted) {
        tint(theme.buttonTint);
        g.blitNineSliced(WIDGETS, x, y, w, h, 20, 4, 200, 20, 0, highlighted ? 86 : 66);
        noTint();
    }

    private static int legend(GuiGraphics g, Font font, int x, int y, int color, String label) {
        g.fill(x, y, x + 10, y + 8, theme.legendBorder);
        g.fill(x + 1, y + 1, x + 9, y + 7, color);
        g.drawString(font, label, x + 13, y, theme.legendText, false);
        return x + 13 + font.width(label) + 10;
    }

    /**
     * Background dots, in screen pixels. Zooming out, every second one fades away, and when it's gone the spacing has
     * doubled: so there are always about as many.
     */
    private static void drawDots(GuiGraphics g) {
        double guiScale = Minecraft.getInstance().getWindow().getGuiScale();
        float size = (float) (zoom * guiScale), spacing = 20 * size;
        while (spacing < 22) spacing *= 2;
        float step = spacing, fine = ZoomLevel.clamp((step - 22) / 14);
        int dot = Math.round(Math.max(1, Math.min(2, size)));
        // The pattern repeats, so one sheet a bit bigger than the view is enough; it only shifts while dragging.
        // On big screens this is tens of thousands of dots.
        int cols = (int) ((gx1 - gx0) * guiScale / step) + 4, rows = (int) ((gy1 - gy0) * guiScale / step) + 4;
        double ox = Math.round(-camX * size), oy = Math.round(-camY * size);
        ox = Math.round(ox - Math.floor(ox / (2 * step)) * 2 * step) - Math.round(2 * step);
        oy = Math.round(oy - Math.floor(oy / (2 * step)) * 2 * step) - Math.round(2 * step);
        var pose = g.pose();
        pose.pushPose();
        pose.translate(gx0 + ox / guiScale, gy0 + oy / guiScale, 0);
        pose.scale((float) (1 / guiScale), (float) (1 / guiScale), 1);
        g.enableScissor(gx0, gy0, gx1, gy1);
        if (GraphCache.broken || !LatticeConfig.CACHED_RENDERING.get()) {
            for (int pass = 0; pass < 2; pass++) {
                if (pass == 1) RenderSystem.setShaderColor(1, 1, 1, fine);
                dots(g.bufferSource(), pose.last().pose(), step, cols, rows, dot, pass == 1);
                g.flush();
            }
        } else {
            fromCache(() -> {
                if (step != dotStep || dot != dotSize || cols != dotCols || rows != dotRows) {
                    var identity = new org.joml.Matrix4f();
                    dots.rebuild(false, buffers -> dots(buffers, identity, step, cols, rows, dot, false));
                    fineDots.rebuild(false, buffers -> dots(buffers, identity, step, cols, rows, dot, true));
                    dotStep = step;
                    dotSize = dot;
                    dotCols = cols;
                    dotRows = rows;
                }
                g.flush();
                dots.draw(g, 0, 0);
                RenderSystem.setShaderColor(1, 1, 1, fine);
                if (fine > 0) fineDots.draw(g, 0, 0);
            });
        }
        noTint();
        g.disableScissor();
        pose.popPose();
    }

    /** @param fine the ones that will be gone when the spacing has doubled, or the others */
    private static void dots(net.minecraft.client.renderer.MultiBufferSource buffers, org.joml.Matrix4f m, float step, int cols, int rows,
            int size, boolean fine) {
        var b = buffers.getBuffer(net.minecraft.client.renderer.RenderType.gui());
        for (int i = 0; i < cols; i++) for (int j = 0; j < rows; j++) {
            if (((i | j) & 1) != 0 != fine) continue;
            int x = Math.round(i * step), y = Math.round(j * step);
            rect(b, m, x, y, x + size, y + size, theme.dots);
        }
    }

    private static final Baked dots = new Baked(), fineDots = new Baked();
    private static float dotStep;
    private static int dotSize, dotCols, dotRows;

   private static void centered(GuiGraphics g, Font font, String s, int color) {
        g.drawString(font, s, (gx0 + gx1 - font.width(s)) / 2, (gy0 + gy1) / 2 - 8, color, false);
    }

    private static void centered2(GuiGraphics g, Font font, String s) {
        g.drawString(font, s, (gx0 + gx1 - font.width(s)) / 2, (gy0 + gy1) / 2 + 4, theme.message, false);
    }

    private static void bevel(GuiGraphics g, int x0, int y0, int x1, int y1, int fill, int tl, int br) {
        g.fill(x0, y0, x1, y1, br);
        g.fill(x0, y0, x1 - 1, y1 - 1, tl);
        g.fill(x0 + 1, y0 + 1, x1 - 1, y1 - 1, fill);
    }

    private static void line(GuiGraphics g, int x1, int y1, int x2, int y2, int col) {
        if (y1 == y2) g.fill(Math.min(x1, x2), y1, Math.max(x1, x2) + 1, y1 + 1, col);
        else g.fill(x1, Math.min(y1, y2), x1 + 1, Math.max(y1, y2) + 1, col);
    }

    private static void dashed(GuiGraphics g, int x1, int y1, int x2, int y2, int off, int col) {
        boolean horiz = y1 == y2;
        int a = horiz ? x1 : y1, b = horiz ? x2 : y2;
        int dir = b >= a ? 1 : -1;
        int len = Math.abs(b - a);
        for (int d = -off; d < len; d += 8) {
            int s0 = Math.max(0, d), s1 = Math.min(len, d + 5);
            if (s1 <= s0) continue;
            int p0 = a + dir * s0, p1 = a + dir * s1;
            if (horiz) g.fill(Math.min(p0, p1), y1 - 1, Math.max(p0, p1), y1 + 2, col);
            else g.fill(x1 - 1, Math.min(p0, p1), x1 + 2, Math.max(p0, p1), col);
        }
    }

    private static String fmt(AEKey key, long amount) {
        return key.formatAmount(amount, AmountFormat.SLOT);
    }

    private static String fmtDuration(long ms) {
        long s = ms / 1000;
        if (s < 60) return s + "s";
        if (s < 3600) return String.format("%d:%02d", s / 60, s % 60);
        return String.format("%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60);
    }

    private static String fmtDurationPrecise(long ms) {
        if (ms < 10_000) return String.format("%.1fs", ms / 1000.0);
        return fmtDuration(ms);
    }

    private static void playClick() {
        Minecraft.getInstance().getSoundManager().play(
                net.minecraft.client.resources.sounds.SimpleSoundInstance.forUI(
                        net.minecraft.sounds.SoundEvents.UI_BUTTON_CLICK, 1.0f));
    }

    private TreeOverlay() {}
}
