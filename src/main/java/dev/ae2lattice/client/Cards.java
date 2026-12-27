package dev.ae2lattice.client;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexConsumer;

import dev.ae2lattice.client.TreeModel.Node;
import dev.ae2lattice.client.TreeModel.Status;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.RenderType;

/**
 * The boxes of the cards: border, background, progress, and what makes finished and stuck steps stand out. Cards are
 * grouped into chunks. Per chunk and layer the shapes are built once and stay on the GPU; between zoom levels only the
 * layers' opacity and one matrix change ({@link ZoomLevel}). Without the cache the same shapes are drawn directly, so
 * both look the same.
 */
final class Cards {
    private static final int BORDER = 0, CARD = 1, STRONG = 2, FILL = 3, BAR = 4, VEIL = 5, GLOW_SIDES = 6, GLOW_TOP = 7,
            GLOW_BOTTOM = 8, LAYERS = 9;
    /** Like BORDER, but only the outline; for blending over a finished card. */
    private static final int FRAME = 9;

    private static final int CARDS_PER_CHUNK = 256;
    /** With more cards than this in view, levels that are only passed through are left out. */
    private static final int MANY_CARDS = 4000;
    private static final long FADE_MS = 300;
    private static final int MAX_FADES = 1000;

    // what a card looks like, in one number: status, flags, progress
    private static final int STATUS = 7, FINISHED = 8, ROOT = 16, PROGRESS = 32, PROGRESS_SHIFT = 8, PROGRESS_STEPS = 128;
    private static final Status[] STATUSES = Status.values();

    /** Half the height of the smallest area that reacts to the mouse, in GUI pixels: cards smaller than that reach a bit further. */
    private static final float REACH = 4;

    static final class Chunk {
        final Node[] nodes;
        final int[] codes;
        final Baked[] meshes = new Baked[LAYERS];
        /** screen pixel size (and glow size) each mesh was built for */
        final float[] builtFor = new float[LAYERS];
        final int[] builtCorner = new int[LAYERS];
        int dirty = -1;
        long version = -1, shownAt = Long.MIN_VALUE / 2;
        int stuck;
        float x0 = Float.MAX_VALUE, y0 = Float.MAX_VALUE, x1 = -Float.MAX_VALUE, y1 = -Float.MAX_VALUE;

        Chunk(Node[] nodes) {
            this.nodes = nodes;
            codes = new int[nodes.length];
            for (int i = 0; i < LAYERS; i++) meshes[i] = new Baked();
            for (var n : nodes) {
                n.chunk = this;
                x0 = Math.min(x0, n.x);
                y0 = Math.min(y0, n.y);
                x1 = Math.max(x1, n.x + TreeModel.NODE_W);
                y1 = Math.max(y1, n.y + TreeModel.NODE_H + TreeModel.CHIP_H);
            }
        }
    }

    /** Receives rectangles; z holds how much a corner takes part in the current matrix' movement. */
    private static final class Quads {
        VertexConsumer to;
        @Nullable
        Matrix4f matrix;
        float dx;
        float alpha = 1;

        void rect(float x0, float y0, float z0, float x1, float y1, float z1, int color) {
            quad(x0, y0, x1, y1, z0, z1, z1, z0, color);
        }

        void quad(float x0, float y0, float x1, float y1, float topLeft, float bottomLeft, float bottomRight, float topRight, int color) {
            if (alpha < 1) color = Math.round((color >>> 24) * alpha) << 24 | color & 0xFFFFFF;
            vertex(x0 + dx, y0, topLeft, color);
            vertex(x0 + dx, y1, bottomLeft, color);
            vertex(x1 + dx, y1, bottomRight, color);
            vertex(x1 + dx, y0, topRight, color);
        }

        private void vertex(float x, float y, float z, int color) {
            (matrix == null ? to.vertex(x, y, z) : to.vertex(matrix, x, y, z)).color(color).endVertex();
        }
    }

    private final List<Chunk> chunks = new ArrayList<>(), shown = new ArrayList<>();
    private final List<Node> fading = new ArrayList<>(), flashing = new ArrayList<>();
    /** Cards in view; only filled where single cards are needed. */
    private final List<Node> visible = new ArrayList<>();
    private final Quads quads = new Quads();
    private final Matrix4f morph = new Matrix4f(), total = new Matrix4f();
    private long layout = -1;
    private int shownCards, shownStuck;
    private float vx0, vy0, vx1, vy1;

    // for the current frame
    private GuiGraphics g;
    private ZoomLevel level;
    private boolean cached;
    private float pixel;
    private int corner;

    void clear() {
        for (var c : chunks) for (var m : c.meshes) m.close();
        for (var n : fading) n.fading = false;
        chunks.clear();
        shown.clear();
        fading.clear();
        flashing.clear();
        visible.clear();
        layout = -1;
    }

    /** The cache doesn't work here: gives back what it holds on the graphics card. */
    void freeMeshes() {
        for (var c : chunks) {
            for (var m : c.meshes) m.close();
            c.dirty = -1;
        }
    }

    /** A machine handed something back to AE2: short flash on that step. */
    void flash(Node n, long until) {
        if (n.pulseUntil == 0) flashing.add(n);
        n.pulseUntil = until;
    }

    // ---------------------------------------------------------------------------------------------
    // what do the cards look like right now?

    private void newLayout(TreeModel model) {
        clear();
        layout = model.layoutId;
        var sorted = model.nodes.toArray(new Node[0]);
        Arrays.sort(sorted, Comparator.<Node>comparingDouble(n -> n.x).thenComparingDouble(n -> n.y));
        for (int i = 0; i < sorted.length; i += CARDS_PER_CHUNK) {
            chunks.add(new Chunk(Arrays.copyOfRange(sorted, i, Math.min(sorted.length, i + CARDS_PER_CHUNK))));
        }
    }

    private static int code(TreeModel model, Node n) {
        var st = model.statusNow(n);
        int c = st.ordinal();
        if (n == model.root) c |= ROOT;
        // a step whose items are only waiting to be used has nothing left to do either
        if (st == Status.DONE || st == Status.AVAILABLE && !n.isLeaf()) return c | FINISHED;
        long done = model.finishedRuns(n);
        // rounded down: only a finished step looks complete
        return done < 0 ? c : c | PROGRESS | (int) (done * (double) PROGRESS_STEPS / n.totalRuns) << PROGRESS_SHIFT;
    }

    /**
     * Finds the chunks in view and what changed in them. Doesn't draw anything.
     *
     * @param fades let changes of status fade instead of switching
     */
    void prepare(TreeModel model, long now, boolean fades, float vx0, float vy0, float vx1, float vy1) {
        if (layout != model.layoutId) newLayout(model);
        this.vx0 = vx0;
        this.vy0 = vy0;
        this.vx1 = vx1;
        this.vy1 = vy1;
        for (int i = fading.size() - 1; i >= 0; i--) {
            var n = fading.get(i);
            if (fades && now - n.fadeStart < FADE_MS) continue;
            n.fading = false;
            n.chunk.dirty |= 1 << VEIL | 1 << GLOW_SIDES | 1 << GLOW_TOP | 1 << GLOW_BOTTOM;
            fading.set(i, fading.get(fading.size() - 1));
            fading.remove(fading.size() - 1);
        }
        shown.clear();
        shownCards = shownStuck = 0;
        for (var c : chunks) {
            if (c.x1 < vx0 || c.x0 > vx1 || c.y1 < vy0 || c.y0 > vy1) continue;
            shown.add(c);
            // what happened while a card was out of sight doesn't need to be shown
            if (c.version != model.version) check(c, model, now, fades && now - c.shownAt < 1000);
            c.shownAt = now;
            shownCards += c.nodes.length;
            shownStuck += c.stuck;
        }
    }

    private void check(Chunk c, TreeModel model, long now, boolean fades) {
        boolean first = c.version < 0;
        c.version = model.version;
        c.stuck = 0;
        for (int i = 0; i < c.nodes.length; i++) {
            int code = code(model, c.nodes[i]), old = c.codes[i];
            if ((code & STATUS) == Status.STALLED.ordinal()) c.stuck++;
            if (code == old) continue;
            c.codes[i] = code;
            if ((code & (STATUS | FINISHED | ROOT)) == (old & (STATUS | FINISHED | ROOT))) {
                c.dirty |= 1 << FILL | 1 << BAR;
                continue;
            }
            c.dirty = -1;
            if (fades && !first && fading.size() < MAX_FADES) startFade(c.nodes[i], old, now);
        }
    }

    private void startFade(Node n, int from, long now) {
        // changed again while still fading: go on from the look that's closer to what is on screen
        if (!n.fading || now - n.fadeStart > FADE_MS / 2) n.fadeFrom = from;
        n.fadeStart = now;
        if (n.fading) return;
        n.fading = true;
        fading.add(n);
    }

    private static int codeOf(Node n) {
        var c = n.chunk;
        // sorted by column, then from top to bottom
        int lo = 0, hi = c.nodes.length - 1;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            var m = c.nodes[mid];
            if (m.x < n.x || m.x == n.x && m.y < n.y) lo = mid + 1;
            else hi = mid;
        }
        while (c.nodes[lo] != n) lo++; // only if two cards are at the same place
        return c.codes[lo];
    }

    /** Lots of cards at once: don't build looks that are only there for a moment. */
    boolean many() {
        return shownCards > MANY_CARDS;
    }

    int shownCards() {
        return shownCards;
    }

    /** The single cards in view. The list is reused. */
    List<Node> visible() {
        visible.clear();
        for (var c : shown) for (var n : c.nodes) {
            if (n.x + TreeModel.NODE_W < vx0 || n.x > vx1 || n.y + TreeModel.NODE_H + TreeModel.CHIP_H < vy0 || n.y > vy1) continue;
            visible.add(n);
        }
        return visible;
    }

    /** The card at this place of the tree. Where cards are tiny, otherwise the closest one within a few pixels. */
    @Nullable
    Node at(double x, double y, ZoomLevel lv, float zoom) {
        float height = TreeModel.NODE_H + lv.growth();
        double reach = Math.max(0, REACH / zoom - height / 2);
        Node best = null;
        double bestDist = reach * reach;
        for (var c : shown) {
            if (x < c.x0 - reach || x > c.x1 + reach || y < c.y0 - reach || y > c.y1 + reach) continue;
            for (var n : c.nodes) {
                double dx = Math.max(0, Math.max(n.x - x, x - n.x - TreeModel.NODE_W));
                double dy = Math.max(0, Math.max(n.y - y, y - n.y - height));
                if (dx == 0 && dy == 0) return n; // right under the mouse
                double dist = dx * dx + dy * dy;
                if (dist >= bestDist) continue;
                bestDist = dist;
                best = n;
            }
        }
        return best;
    }

    /** Developer check: how many cards in view aren't found when pointing at them, or just next to them. */
    int hoverMisses(ZoomLevel lv, float zoom) {
        int wrong = 0;
        float height = TreeModel.NODE_H + lv.growth();
        double beside = Math.max(0, REACH / zoom - height / 2) / 2;
        for (var n : visible()) {
            double y = n.y + height / 2;
            if (at(n.x + 1, n.y + 1, lv, zoom) != n || at(n.x + TreeModel.NODE_W / 2.0, y, lv, zoom) != n
                    || at(n.x + TreeModel.NODE_W - 1, n.y + height - 1, lv, zoom) != n
                    || beside > 0 && beside < 30 && at(n.x + TreeModel.NODE_W + beside, y, lv, zoom) != n) wrong++;
        }
        return wrong;
    }
    // ---------------------------------------------------------------------------------------------
    // drawing

    /** @param pixel size of a screen pixel in tree units */
    void begin(GuiGraphics g, ZoomLevel level, boolean cached, float pixel) {
        this.g = g;
        this.level = level;
        this.cached = cached;
        this.pixel = pixel;
        corner = Math.max(2, 2 * level.target);
    }

    /** Backgrounds and progress. */
    void drawBoxes(long now, float shake) {
        // cards of steps with a problem shake in the close view, where there are never many
        boolean direct = cached && shake != 0 && shownStuck > 0 && visible().size() <= 600;
        if (direct) cached = false;
        grow(level.growth());
        float strong = level.strong(), blocks = level.blocks();
        layer(BORDER, 1 - blocks, shake);
        if (strong < 1) layer(CARD, 1, shake);
        layer(STRONG, strong, shake);
        layer(FILL, blocks, shake);
        if (!fading.isEmpty()) {
            openQuads();
            for (var n : fading) {
                quads.alpha = 1 - faded(n, now);
                quads.dx = stalled(codeOf(n)) ? shake : 0;
                fade(n, FRAME, 1 - blocks);
                fade(n, CARD, strong < 1 ? 1 : 0);
                fade(n, STRONG, strong);
                fade(n, FILL, blocks);
            }
            closeQuads();
        }
        layer(BAR, strong * (1 - blocks), shake);
        if (!fading.isEmpty() && strong > 0 && blocks < 1) {
            openQuads();
            for (var n : fading) {
                if ((codeOf(n) & PROGRESS) != 0) continue;
                quads.alpha = 1 - faded(n, now);
                fade(n, BAR, strong * (1 - blocks));
            }
            closeQuads();
        }
        drawFlashes(now, 1 - blocks, shake);
        if (direct) cached = true;
    }

    /** Finished steps step back, stuck ones glow. Call after icons and texts. */
    void drawHighlights(long now) {
        grow(level.growth());
        float veil = level.veil(TreeOverlay.theme);
        layer(VEIL, veil, 0);
        if (!fading.isEmpty() && veil > 0) {
            openQuads();
            for (var n : fading) {
                float t = faded(n, now);
                float weight = ((n.fadeFrom & FINISHED) != 0 ? 1 - t : 0) + ((codeOf(n) & FINISHED) != 0 ? t : 0);
                if (weight <= 0) continue;
                quads.alpha = weight * veil;
                emit(VEIL, n, FINISHED);
            }
            closeQuads();
        }

        // built for cards at their full height, so it waits until they (almost) are
        float visibleGlow = ZoomLevel.clamp((level.at - 1.5f) * 2);
        if (visibleGlow <= 0) return;
        float pulse = 0.5f + 0.5f * (float) Math.sin(now / 260.0);
        float alpha = (0.28f + 0.22f * pulse) * visibleGlow;
        float size = (ZoomLevel.lerp(2, 6, ZoomLevel.clamp((level.at - 1) / 2)) + 2 * pulse) * pixel;
        // the card may still be growing
        float bottom = level.growth() - TreeModel.CHIP_H;
        morph.identity().m20(size).m22(0);
        glow(GLOW_SIDES, alpha, now);
        morph.identity().m21(size).m22(0);
        glow(GLOW_TOP, alpha, now);
        morph.identity().m21(size).m22(0).m31(bottom);
        glow(GLOW_BOTTOM, alpha, now);
    }

    private void glow(int layer, float alpha, long now) {
        if (shownStuck > 0) layer(layer, alpha, 0);
        if (fading.isEmpty()) return;
        openQuads();
        for (var n : fading) {
            float t = faded(n, now);
            float weight = (stalled(n.fadeFrom) ? 1 - t : 0) + (stalled(codeOf(n)) ? t : 0);
            if (weight <= 0) continue;
            quads.alpha = weight * alpha;
            emit(layer, n, Status.STALLED.ordinal());
        }
        closeQuads();
    }

    /** Outline of the card under the mouse, where cards are small. */
    void drawOutline(Node n) {
        grow(level.growth());
        openQuads();
        quads.rect(n.x - 3 * pixel, n.y - 3 * pixel, 0, n.x + TreeModel.NODE_W + 3 * pixel, n.y - pixel, 0, TreeOverlay.theme.rootBorder);
        float bottom = n.y + Math.max(pixel, TreeModel.NODE_H + TreeModel.CHIP_H) - TreeModel.CHIP_H;
        quads.rect(n.x - 3 * pixel, bottom + pixel, 1, n.x + TreeModel.NODE_W + 3 * pixel, bottom + 3 * pixel, 1, TreeOverlay.theme.rootBorder);
        quads.rect(n.x - 3 * pixel, n.y - pixel, 0, n.x - pixel, bottom + pixel, 1, TreeOverlay.theme.rootBorder);
        quads.rect(n.x + TreeModel.NODE_W + pixel, n.y - pixel, 0, n.x + TreeModel.NODE_W + 3 * pixel, bottom + pixel, 1, TreeOverlay.theme.rootBorder);
        closeQuads();
    }

    private void drawFlashes(long now, float alpha, float shake) {
        if (flashing.isEmpty()) return;
        openQuads();
        for (int i = flashing.size() - 1; i >= 0; i--) {
            var n = flashing.get(i);
            if (now >= n.pulseUntil || n.chunk == null) {
                n.pulseUntil = 0;
                flashing.set(i, flashing.get(flashing.size() - 1));
                flashing.remove(flashing.size() - 1);
                continue;
            }
            quads.alpha = Math.min(1, alpha * (n.pulseUntil - now) / 300f);
            quads.dx = n.status == Status.STALLED ? shake : 0;
            if (quads.alpha > 0) {
                quads.rect(n.x, n.y, 0, n.x + TreeModel.NODE_W, n.y + TreeModel.NODE_H, 1, TreeOverlay.theme.pulse);
            }
        }
        closeQuads();
    }

    private static float faded(Node n, long now) {
        return ZoomLevel.clamp((now - n.fadeStart) / (float) FADE_MS);
    }

    private static boolean stalled(int code) {
        return (code & STATUS) == Status.STALLED.ordinal();
    }

    /** The look a card had before, on top of the new one. */
    private void fade(Node n, int layer, float alpha) {
        if (alpha <= 0) return;
        float before = quads.alpha;
        quads.alpha *= alpha;
        emit(layer, n, n.fadeFrom);
        quads.alpha = before;
    }

    /** Everything built with z = 1 moves down by {@code h}. */
    private void grow(float h) {
        morph.identity().m21(h).m22(0);
    }

    private void openQuads() {
        quads.to = g.bufferSource().getBuffer(RenderType.gui());
        quads.matrix = total.set(g.pose().last().pose()).mul(morph);
    }

    private void closeQuads() {
        g.flush();
        quads.alpha = 1;
        quads.dx = 0;
    }

    private void layer(int layer, float alpha, float shake) {
        if (alpha <= 0.004f) return;
        g.flush();
        RenderSystem.setShaderColor(1, 1, 1, alpha);
        if (cached) {
            for (var c : shown) mesh(c, layer).draw(g, morph, false);
        } else {
            openQuads();
            for (var c : shown) for (int i = 0; i < c.nodes.length; i++) {
                var n = c.nodes[i];
                if (n.x + TreeModel.NODE_W < vx0 || n.x > vx1 || n.y + TreeModel.NODE_H + TreeModel.CHIP_H < vy0 || n.y > vy1) continue;
                if (layer >= VEIL && n.fading) continue;
                quads.dx = stalled(c.codes[i]) ? shake : 0;
                emit(layer, n, c.codes[i]);
            }
            closeQuads();
        }
        RenderSystem.setShaderColor(1, 1, 1, 1);
    }

    private Baked mesh(Chunk c, int layer) {
        var mesh = c.meshes[layer];
        boolean changed = (c.dirty >> layer & 1) != 0;
        // zooming only makes borders etc. a fraction of a pixel too thick or thin: that can wait a frame or two
        boolean resized = c.builtFor[layer] != pixel || layer >= GLOW_SIDES && c.builtCorner[layer] != corner;
        if (!changed && !(resized && (mesh.isEmpty() || !Budget.spent()))) return mesh;
        c.dirty &= ~(1 << layer);
        c.builtFor[layer] = pixel;
        c.builtCorner[layer] = corner;
        mesh.rebuild(false, buffers -> {
            quads.to = buffers.getBuffer(RenderType.gui());
            quads.matrix = null;
            for (int i = 0; i < c.nodes.length; i++) {
                if (layer < VEIL || !c.nodes[i].fading) emit(layer, c.nodes[i], c.codes[i]);
            }
        });
        return mesh;
    }

    // ---------------------------------------------------------------------------------------------
    // the shapes

    /** Whole screen pixels, at least {@code min} of them, in tree units. */
    private float pixels(float size, int min) {
        return Math.max(min, Math.round(size / pixel)) * pixel;
    }

    private void emit(int layer, Node n, int code) {
        var theme = TreeOverlay.theme;
        var st = STATUSES[code & STATUS];
        float x = Math.round(n.x / pixel) * pixel, y = Math.round(n.y / pixel) * pixel;
        float x1 = x + pixels(TreeModel.NODE_W, 1);
        // where the bottom is in the close view; z = 1 moves it down as the card grows
        float y1 = y + pixels(TreeModel.NODE_H + TreeModel.CHIP_H, 1) - TreeModel.CHIP_H;
        switch (layer) {
            case BORDER -> {
                float b = border(code);
                quads.rect(x - b, y - b, 0, x1 + b, y1 + b, 1, borderColor(code));
            }
            case FRAME -> {
                float b = border(code);
                int color = borderColor(code);
                quads.rect(x - b, y - b, 0, x1 + b, y, 0, color);
                quads.rect(x - b, y1, 1, x1 + b, y1 + b, 1, color);
                quads.rect(x - b, y, 0, x, y1, 1, color);
                quads.rect(x1, y, 0, x1 + b, y1, 1, color);
            }
            case CARD -> quads.rect(x, y, 0, x1, y1, 1, switch (st) {
                case CRAFTING -> theme.crafting;
                case QUEUED -> theme.queued;
                case SCHEDULED -> theme.scheduled;
                case STALLED -> theme.stalled;
                case AVAILABLE -> theme.available;
                case DONE -> theme.done;
            });
            case STRONG -> quads.rect(x, y, 0, x1, y1, 1, strongColor(st));
            case FILL -> {
                // very far: the block itself is the progress bar. Without a known total it stays in its plain colour.
                if ((code & PROGRESS) == 0 || st == Status.STALLED) return;
                if (st != Status.SCHEDULED) quads.rect(x, y, 0, x1, y1, 1, mix(strongColor(st), theme.farScheduled, 0.75f));
                float w = pixels((x1 - x) * progress(code), 0);
                if (w > 0) quads.rect(x, y, 0, x + w, y1, 1, theme.farCrafting);
            }
            case BAR -> {
                if ((code & PROGRESS) == 0) return;
                float bottom = y1 - pixels(2, 1), top = bottom - pixels(4, 2);
                float bx = x + pixels(5, 1), w = x1 - pixels(5, 1) - bx;
                quads.rect(bx, top, 1, bx + w, bottom, 1, theme.barTrack);
                float done = pixels(w * progress(code), 0);
                if (done > 0) quads.rect(bx, top, 1, bx + done, bottom, 1, st == Status.STALLED ? theme.barStalled : theme.bar);
            }
            case VEIL -> {
                if ((code & FINISHED) == 0) return;
                float b = border(code);
                quads.rect(x - b, y - b, 0, x1 + b, y1 + b, 1, theme.graph);
            }
            // The glow's outer edge moves with the pulse. The sides reach around the corners.
            case GLOW_SIDES -> {
                if (st != Status.STALLED) return;
                float c = corner * pixel, top = y - c, bottom = y1 + TreeModel.CHIP_H + c;
                quads.quad(x, top, x, bottom, -1, -1, 0, 0, theme.farStalled);
                quads.quad(x1, top, x1, bottom, 0, 0, 1, 1, theme.farStalled);
            }
            case GLOW_TOP -> {
                if (st == Status.STALLED) quads.rect(x, y, -1, x1, y, 0, theme.farStalled);
            }
            case GLOW_BOTTOM -> {
                float bottom = y1 + TreeModel.CHIP_H;
                if (st == Status.STALLED) quads.rect(x, bottom, 0, x1, bottom, 1, theme.farStalled);
            }
            default -> throw new IllegalArgumentException();
        }
    }

    private float border(int code) {
        return pixels((code & ROOT) != 0 ? 2 : 1, (code & ROOT) != 0 ? 2 : 1);
    }

    private static int borderColor(int code) {
        var theme = TreeOverlay.theme;
        return stalled(code) ? theme.stalledBorder : (code & ROOT) != 0 ? theme.rootBorder : theme.cardBorder;
    }

    private static float progress(int code) {
        return (code >> PROGRESS_SHIFT) / (float) PROGRESS_STEPS;
    }

    static int strongColor(Status st) {
        var theme = TreeOverlay.theme;
        return switch (st) {
            case CRAFTING -> theme.farCrafting;
            case QUEUED -> theme.farQueued;
            case SCHEDULED -> theme.farScheduled;
            case STALLED -> theme.farStalled;
            case AVAILABLE -> theme.farAvailable;
            case DONE -> theme.farDone;
        };
    }

    static int mix(int a, int b, float t) {
        int out = 0;
        for (int shift = 0; shift < 32; shift += 8) {
            out |= Math.round(ZoomLevel.lerp(a >>> shift & 255, b >>> shift & 255, t)) << shift;
        }
        return out;
    }

    /**
     * How long building graphics that can wait may take per frame. While zooming, sizes and icons are caught up over a few
     * frames instead of causing one long one.
     */
    static final class Budget {
        private static final long NS = 3_000_000;
        private static long end;

        static void start(boolean unlimited) {
            end = unlimited ? Long.MAX_VALUE : System.nanoTime() + NS;
        }

        static boolean spent() {
            return end != Long.MAX_VALUE && System.nanoTime() > end;
        }

        private Budget() {}
    }
}
