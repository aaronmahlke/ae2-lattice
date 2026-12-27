package dev.ae2lattice.client;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import org.joml.Matrix4f;

import com.mojang.blaze3d.platform.Lighting;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;

import appeng.api.client.AEKeyRendering;
import appeng.api.stacks.AEItemKey;
import dev.ae2lattice.client.Cards.Budget;
import dev.ae2lattice.client.TreeModel.Edge;
import dev.ae2lattice.client.TreeModel.Node;
import dev.ae2lattice.client.TreeModel.Status;
import dev.ae2lattice.net.SnapshotData.MachineState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.item.ItemStack;

/**
 * Keeps the tree's lines, icons and text on the GPU. The tree is cut into tiles; after a server update only tiles whose
 * content really changed are rebuilt, and panning rebuilds nothing. Things that move (shaking cards of a step with a
 * problem, humming machines) all move together, so they're separate layers drawn with an offset. Icons are built once
 * for all zoom levels: a matrix per tile puts them in their place at any size, see {@link #iconMatrix}.
 */
final class GraphCache {
    /** One column wide, because {@link #iconMatrix} needs all cards of a tile to have the same x. */
    private static final int TILE_ROWS = 24, EDGES_PER_CHUNK = 512;

    /** Set if anything goes wrong while caching (e.g. an incompatible renderer mod): back to drawing everything live. */
    static boolean broken;

    static final String DEV_BREAK = dev.ae2lattice.dev.DevMode.ENABLED ? dev.ae2lattice.dev.DevMode.param("breakcache", "") : "";

    /** An icon that can't be cached (animated texture, enchanted, special renderer, durability bar, ...). */
    private record LiveIcon(ItemStack stack, float x, float y, float scale, int motion) {}

    private static final int STILL = 0, SHAKING = 1, HUMMING = 2;

    /** What a tile shows of one kind, and whether that's up to date. */
    private static final class Part {
        final Baked[] baked;
        List<Object> content;
        long checkedVersion = -1;

        Part(int count) {
            baked = new Baked[count];
            for (int i = 0; i < count; i++) baked[i] = new Baked();
        }

        void close() {
            for (var b : baked) b.close();
        }
    }

    private static final class Tile {
        final List<Node> nodes = new ArrayList<>();
        final int x, y;
        float x0 = Float.MAX_VALUE, y0 = Float.MAX_VALUE, x1 = -Float.MAX_VALUE, y1 = -Float.MAX_VALUE;
        /** [2 * motion + (0 = flat lighting, 1 = block lighting)] */
        final Part icons = new Part(4), machines = new Part(6);
        /** text and strip (of the machine): [0 = still, 1 = shaking] */
        final Part text = new Part(2), strip = new Part(2), labels = new Part(1);
        final List<Node> liveIcons = new ArrayList<>();
        /** fluids etc., drawn by AE2 */
        final List<Node> otherKeys = new ArrayList<>();
        final List<LiveIcon> liveMachines = new ArrayList<>();

        Tile(int x, int y) {
            this.x = x;
            this.y = y;
        }

        void close() {
            for (var p : new Part[] { icons, machines, text, strip, labels }) p.close();
        }
    }

    /** Lines into steps being worked on; into steps with work left; into finished steps. */
    static final int LINES_ACTIVE = 0, LINES_LIVE = 1, LINES_DONE = 2;

    private static final class EdgeChunk {
        final List<Edge> edges = new ArrayList<>();
        final Baked[] lines = { new Baked(), new Baked(), new Baked() };
        final float[] width = new float[3];
        byte[] group;
        int dirty = -1;
        long checkedVersion = -1;
        float x0 = Float.MAX_VALUE, y0 = Float.MAX_VALUE, x1 = -Float.MAX_VALUE, y1 = -Float.MAX_VALUE;
    }

    private final List<Tile> tiles = new ArrayList<>();
    private final List<EdgeChunk> chunks = new ArrayList<>();
    private final List<Tile> shown = new ArrayList<>();
    private final List<EdgeChunk> shownLines = new ArrayList<>();
    private final Matrix4f matrix = new Matrix4f();
    private long layout = -1;
    /** Models whose look never changes by itself. Cleared with the cache when resources reload. */
    private final Map<Object, Boolean> cacheable = new IdentityHashMap<>();

    void clear() {
        for (var t : tiles) t.close();
        for (var c : chunks) for (var l : c.lines) l.close();
        tiles.clear();
        chunks.clear();
        shown.clear();
        shownLines.clear();
        cacheable.clear();
        layout = -1;
    }

    private void newLayout(TreeModel model) {
        clear();
        layout = model.layoutId;
        Map<Long, Tile> byPos = new HashMap<>();
        int height = TILE_ROWS * TreeModel.ROW_H;
        for (var n : model.nodes) {
            int x = Math.round(n.x), row = Math.floorDiv(Math.round(n.y), height);
            var t = byPos.computeIfAbsent(((long) x << 32) ^ (row & 0xFFFFFFFFL), k -> {
                var tile = new Tile(x, row * height);
                tiles.add(tile);
                return tile;
            });
            t.nodes.add(n);
            if (!(n.key instanceof AEItemKey)) t.otherKeys.add(n);
            t.x0 = Math.min(t.x0, n.x - 3);
            t.y0 = Math.min(t.y0, n.y - 7);                                    // first line label sits above the card
            t.x1 = Math.max(t.x1, n.x + Math.max(TreeModel.NODE_W, TreeModel.COL_W) + 3); // labels right of the card
            t.y1 = Math.max(t.y1, n.y + TreeModel.NODE_H + TreeModel.CHIP_H + 2);
        }
        EdgeChunk c = null;
        for (var e : model.edges) {
            if (c == null || c.edges.size() >= EDGES_PER_CHUNK) chunks.add(c = new EdgeChunk());
            c.edges.add(e);
            for (var p : TreeOverlay.edgePath(e)) {
                c.x0 = Math.min(c.x0, p[0] - 1);
                c.y0 = Math.min(c.y0, p[1] - 1);
                c.x1 = Math.max(c.x1, p[0] + 5);
                c.y1 = Math.max(c.y1, p[1] + 5 + TreeModel.CHIP_H);
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // lines

    /** The same for all lines into a step, so it's only worked out once per step and server update. */
    static int lineGroup(TreeModel model, Edge e) {
        var to = e.to;
        if (to.linesVersion != model.version) {
            to.linesVersion = model.version;
            to.lines = !model.edgeLive(e) ? LINES_DONE : switch (model.statusNow(to)) {
                case CRAFTING, STALLED, QUEUED -> LINES_ACTIVE;
                default -> LINES_LIVE;
            };
        }
        return to.lines;
    }

    private void prepareLines(TreeModel model, float vx0, float vy0, float vx1, float vy1) {
        shownLines.clear();
        for (var c : chunks) {
            if (c.x1 < vx0 || c.x0 > vx1 || c.y1 < vy0 || c.y0 > vy1) continue;
            shownLines.add(c);
            if (c.checkedVersion == model.version) continue;
            c.checkedVersion = model.version;
            if (c.group == null) c.group = new byte[c.edges.size()];
            for (int i = 0; i < c.group.length; i++) {
                byte group = (byte) lineGroup(model, c.edges.get(i));
                if (group == c.group[i]) continue;
                c.dirty |= 1 << group | 1 << c.group[i];
                c.group[i] = group;
            }
        }
    }

    /** Uses the current shader colour; {@code growth} moves the lines' ends along with the cards' height. */
    void drawLines(GuiGraphics g, int group, float width, float growth) {
        g.flush();
        matrix.identity().m21(growth).m22(0);
        for (var c : shownLines) {
            if ((c.dirty >> group & 1) != 0 || c.width[group] != width) {
                c.dirty &= ~(1 << group);
                c.width[group] = width;
                c.lines[group].rebuild(false, buffers -> {
                    var b = buffers.getBuffer(RenderType.gui());
                    for (int i = 0; i < c.group.length; i++) {
                        if (c.group[i] == group) TreeOverlay.linePieces(b, IDENTITY, c.edges.get(i), width, TreeOverlay.lineColor(group));
                    }
                });
            }
            c.lines[group].draw(g, matrix, false);
        }
    }

    private static final Matrix4f IDENTITY = new Matrix4f();

    // ---------------------------------------------------------------------------------------------
    // cards

    /** Finds the tiles in view and rebuilds what changed in them. Call before the draw methods below. */
    void prepare(TreeModel model, Font font, ZoomLevel level, float pixel, float vx0, float vy0, float vx1, float vy1) {
        if (layout != model.layoutId) newLayout(model);
        prepareLines(model, vx0, vy0, vx1, vy1);
        if (DEV_BREAK.equals("prepare")) throw new IllegalStateException("broken on purpose");
        shown.clear();
        for (var t : tiles) {
            if (t.x1 < vx0 || t.x0 > vx1 || t.y1 < vy0 || t.y0 > vy1) continue;
            shown.add(t);
            // What is on its way out keeps the look it has. What is coming in is built a few tiles per frame (it starts
            // out transparent), and all of it once the level is reached.
            if (level.target == ZoomLevel.CLOSE) {
                if (due(t.strip, model, level)) prepareStrip(t, model, font);
                if (due(t.labels, model, level)) prepareLabels(t, model, font);
                if (due(t.machines, model, level)) prepareMachines(t, model, font);
            }
            if (level.target <= ZoomLevel.MEDIUM && due(t.text, model, level)) prepareText(t, model, font);
            if (level.target != ZoomLevel.VERY_FAR && due(t.icons, model, level)) prepareIcons(t, model, level);
        }
    }

    private static boolean due(Part p, TreeModel model, ZoomLevel level) {
        return p.checkedVersion != model.version && !(level.moving() && Budget.spent());
    }

    /** @return true if it has to be built again */
    private static boolean changed(Part p, TreeModel model, List<Object> content) {
        p.checkedVersion = model.version;
        if (content.equals(p.content)) return false;
        p.content = content;
        return true;
    }

    private static void prepareText(Tile t, TreeModel model, Font font) {
        var content = new ArrayList<Object>(t.nodes.size() * 5);
        for (var n : t.nodes) {
            TreeOverlay.view(model, font, n);
            content.add(n.status == Status.STALLED);
            content.add(n.status == Status.DONE);
            content.add(n.name);
            content.add(n.line1);
            content.add(n.line2);
        }
        if (!changed(t.text, model, content)) return;
        for (int i = 0; i < 2; i++) {
            boolean shaking = i == 1;
            t.text.baked[i].rebuild(false, buffers -> {
                var pose = new PoseStack();
                for (var n : t.nodes) {
                    if ((n.status == Status.STALLED) == shaking) TreeOverlay.nodeText(pose, buffers, font, n);
                }
            });
        }
    }

    private static void prepareStrip(Tile t, TreeModel model, Font font) {
        var content = new ArrayList<Object>(t.nodes.size() * 3);
        for (var n : t.nodes) {
            TreeOverlay.view(model, font, n);
            content.add(n.status == Status.STALLED);
            content.add(n.chip == null ? null : n.chipName);
            content.add(n.chip == null ? null : n.chipStatus);
        }
        if (!changed(t.strip, model, content)) return;
        for (int i = 0; i < 2; i++) {
            boolean shaking = i == 1;
            t.strip.baked[i].rebuild(false, buffers -> {
                var pose = new PoseStack();
                for (var n : t.nodes) {
                    if ((n.status == Status.STALLED) == shaking) TreeOverlay.stripText(pose, buffers, font, n);
                }
            });
        }
    }

    private static void prepareLabels(Tile t, TreeModel model, Font font) {
        var content = new ArrayList<Object>(t.nodes.size() * 2);
        for (var n : t.nodes) for (var e : n.out) content.add(TreeOverlay.edgeLabel(font, model, e));
        if (!changed(t.labels, model, content)) return;
        t.labels.baked[0].rebuild(false, buffers -> {
            var pose = new PoseStack();
            for (var n : t.nodes) for (var e : n.out) TreeOverlay.edgeLabelText(pose, buffers, font, model, e);
        });
    }

    private static boolean humming(Node n) {
        return n.chip != null && n.chipHere && n.chip.state() == MachineState.WORKING;
    }

    /** Flat icons are lit differently, so they're kept apart. */
    private static void bake(Part part, int index, List<LiveIcon> icons, int motion, @org.jetbrains.annotations.Nullable Tile scalable) {
        var mc = Minecraft.getInstance();
        for (int light = 0; light < 2; light++) {
            boolean blockLight = light == 1;
            part.baked[index + light].rebuild(true, buffers -> {
                var pose = new PoseStack();
                for (var i : icons) {
                    if (i.motion != motion) continue;
                    var model = mc.getItemRenderer().getModel(i.stack, mc.level, mc.player, 0);
                    if (model.usesBlockLight() != blockLight) continue;
                    pose.pushPose();
                    // z = the card's place in the tile, plus a little of the icon's own depth
                    if (scalable != null) {
                        pose.mulPoseMatrix(new Matrix4f().translation(0, 0, i.y - 7 - scalable.y).scale(1, 1, DEPTH).translate(0, 0, -150));
                    }
                    ItemBatch.renderIcon(mc, pose, buffers, i.stack, model, i.x, i.y, 0, i.scale);
                    pose.popPose();
                }
            });
        }
    }

    private static final float DEPTH = 0.05f, DEPTH_SCALE = 4;

    /**
     * Icons are built at 16x16 in their close-view place, with their card's y (within the tile) as z. So this one matrix
     * can scale every icon of the tile around its own middle and move it to where the zoom level wants it:
     * <pre>x' = s * x + (1 - s) * cardX + ...   y' = s * y + (1 - s) * cardY + ...</pre>
     * cardX is the same for the whole tile and cardY is z. What is left of the icon's depth is still enough to sort its
     * faces, and shifts them by less than half a pixel.
     */
    private Matrix4f iconMatrix(Tile t, ZoomLevel level, float shake) {
        float s = level.iconSize() / 16;
        return matrix.identity().m00(s).m11(s).m21(1 - s).m22(DEPTH_SCALE)
                .m30((1 - s) * t.x + level.iconX() - 12 * s + shake)
                .m31((1 - s) * t.y + level.iconY() - 15 * s)
                .m32(20); // in front of the cards
    }

    private void prepareIcons(Tile t, TreeModel model, ZoomLevel level) {
        var content = new ArrayList<Object>(t.nodes.size());
        for (var n : t.nodes) content.add(model.statusNow(n) == Status.STALLED);
        // only the close view shakes; elsewhere it doesn't matter which layer an icon is in
        if (t.icons.content != null && level.target != ZoomLevel.CLOSE) {
            t.icons.checkedVersion = model.version;
            return;
        }
        if (!changed(t.icons, model, content)) return;
        t.liveIcons.clear();
        List<LiveIcon> cached = new ArrayList<>();
        for (var n : t.nodes) {
            if (n.icon.isEmpty()) continue;
            if (canCache(n.icon)) {
                cached.add(new LiveIcon(n.icon, Math.round(n.x) + 4, Math.round(n.y) + 7, 1, n.status == Status.STALLED ? SHAKING : STILL));
            } else {
                t.liveIcons.add(n);
            }
        }
        for (int motion = 0; motion < 2; motion++) bake(t.icons, 2 * motion, cached, motion, t);
    }

    private void prepareMachines(Tile t, TreeModel model, Font font) {
        var content = new ArrayList<Object>(t.nodes.size() * 3);
        for (var n : t.nodes) {
            TreeOverlay.view(model, font, n);
            content.add(n.status == Status.STALLED);
            content.add(n.chip == null ? null : AEItemKey.of(n.chip.icon()));
            content.add(humming(n));
        }
        if (!changed(t.machines, model, content)) return;
        t.liveMachines.clear();
        List<LiveIcon> cached = new ArrayList<>();
        for (var n : t.nodes) {
            if (n.chip == null || n.chip.icon().isEmpty()) continue;
            var icon = new LiveIcon(n.chip.icon(), Math.round(n.x) + 7, Math.round(n.y) + TreeModel.NODE_H + 2, 0.625f,
                    n.status == Status.STALLED ? SHAKING : humming(n) ? HUMMING : STILL);
            (canCache(icon.stack) ? cached : t.liveMachines).add(icon);
        }
        for (int motion = 0; motion < 3; motion++) bake(t.machines, 2 * motion, cached, motion, null);
    }

    private boolean canCache(ItemStack stack) {
        if (stack.hasFoil() || ItemBatch.hasDecorations(stack)) return false;
        var mc = Minecraft.getInstance();
        var model = mc.getItemRenderer().getModel(stack, mc.level, mc.player, 0);
        // compasses, clocks & co pick another model depending on the situation
        var base = mc.getItemRenderer().getItemModelShaper().getItemModel(stack);
        if (!base.getOverrides().getOverrides().isEmpty()) return false;
        return cacheable.computeIfAbsent(model, k -> {
            if (model.isCustomRenderer()) return false;
            var rnd = RandomSource.create(42);
            for (var pass : model.getRenderPasses(stack, true)) {
                for (int d = 0; d <= 6; d++) {
                    for (var q : pass.getQuads(null, d == 6 ? null : Direction.values()[d], rnd)) {
                        if (q.getSprite().contents().getUniqueFrames().limit(2).count() > 1) return false; // animated texture
                    }
                }
            }
            return true;
        });
    }

    /** Fluids and icons that can't be cached. */
    void addLiveIcons(GuiGraphics g, ItemBatch batch, ZoomLevel level, float shake, float hum) {
        for (var t : shown) {
            for (var n : t.liveIcons) TreeOverlay.addIcon(batch, n, level, shake);
            for (var n : t.otherKeys) TreeOverlay.drawOtherKey(g, n, level, shake);
            if (level.details() <= 0) continue;
            for (var i : t.liveMachines) {
                float scale = i.scale * level.details();
                batch.add(i.stack, i.x + 8 * (i.scale - scale) + (i.motion == SHAKING ? shake : 0),
                        i.y + 8 * (i.scale - scale) + (i.motion == HUMMING ? hum : 0), 0, scale);
            }
        }
    }

    void drawIcons(GuiGraphics g, ZoomLevel level, float shake, float hum) {
        long t0 = dev.ae2lattice.dev.Perf.ON ? System.nanoTime() : 0;
        g.flush();
        float opacity = 1 - level.blocks(), machines = level.details();
        for (int light = 0; light < 2; light++) {
            if (light == 0) Lighting.setupForFlatItems();
            else Lighting.setupFor3DItems();
            for (var t : shown) {
                if (opacity > 0) {
                    RenderSystem.setShaderColor(1, 1, 1, opacity);
                    t.icons.baked[light].draw(g, iconMatrix(t, level, 0), opacity < 1);
                    if (DEV_BREAK.equals("draw")) throw new IllegalStateException("broken on purpose");
                    t.icons.baked[2 + light].draw(g, iconMatrix(t, level, shake), opacity < 1);
                }
                if (machines <= 0) continue;
                RenderSystem.setShaderColor(1, 1, 1, machines);
                t.machines.baked[light].draw(g, matrix.translation(0, 0, 0), machines < 1);
                t.machines.baked[2 + light].draw(g, matrix.translation(shake, 0, 0), machines < 1);
                t.machines.baked[4 + light].draw(g, matrix.translation(0, hum, 0), machines < 1);
            }
        }
        RenderSystem.setShaderColor(1, 1, 1, 1);
        Lighting.setupFor3DItems();
        if (dev.ae2lattice.dev.Perf.ON) ItemBatch.slow(t0, "the cached icons");
    }

    /** Uses the current shader colour. */
    void drawText(GuiGraphics g, float shake) {
        g.flush();
        for (var t : shown) {
            t.text.baked[0].draw(g, 0, 0);
            t.text.baked[1].draw(g, shake, 0);
        }
    }

    void drawStripText(GuiGraphics g, float shake) {
        g.flush();
        for (var t : shown) {
            t.strip.baked[0].draw(g, 0, 0);
            t.strip.baked[1].draw(g, shake, 0);
        }
    }

    void drawLabels(GuiGraphics g) {
        g.flush();
        for (var t : shown) t.labels.baked[0].draw(g, 0, 0);
    }
}
