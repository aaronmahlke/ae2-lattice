package dev.ae2lattice.client;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import com.mojang.blaze3d.platform.Lighting;
import com.mojang.blaze3d.vertex.PoseStack;

import appeng.api.stacks.AEItemKey;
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
 * content really changed are rebuilt, and panning or zooming rebuilds nothing. Things that move (shaking cards of a
 * step with a problem, humming machines) all move together, so they're separate layers drawn with an offset.
 */
final class GraphCache {
    private static final int TILE_COLS = 3, TILE_ROWS = 10, EDGES_PER_CHUNK = 512;

    /** Set if anything goes wrong while caching (e.g. an incompatible renderer mod): back to drawing everything live. */
    static boolean broken;

    static final String DEV_BREAK = dev.ae2lattice.dev.DevMode.ENABLED ? dev.ae2lattice.dev.DevMode.param("breakcache", "") : "";

    /** An icon that can't be cached (animated texture, enchanted, special renderer, durability bar, ...). */
    private record LiveIcon(ItemStack stack, float x, float y, float scale, int motion) {}

    private static final int STILL = 0, SHAKING = 1, HUMMING = 2;

    private static final class Tile {
        final List<Node> nodes = new ArrayList<>();
        float x0 = Float.MAX_VALUE, y0 = Float.MAX_VALUE, x1 = -Float.MAX_VALUE, y1 = -Float.MAX_VALUE;
        long checkedVersion = -1;
        int checkedDetail = -1;
        List<Object> iconContent = List.of(), textContent = List.of();
        /** [motion][0 = flat lighting, 1 = block lighting] */
        final Baked[][] icons = { { new Baked(), new Baked() }, { new Baked(), new Baked() }, { new Baked(), new Baked() } };
        final Baked[] text = { new Baked(), new Baked() };
        final Baked labels = new Baked();
        final List<LiveIcon> live = new ArrayList<>();

        void close() {
            for (var pair : icons) for (var b : pair) b.close();
            for (var b : text) b.close();
            labels.close();
        }
    }

    private static final class EdgeChunk {
        final List<Edge> edges = new ArrayList<>();
        final Baked lines = new Baked();
        boolean[] live;
        long checkedVersion = -1;
        float x0 = Float.MAX_VALUE, y0 = Float.MAX_VALUE, x1 = -Float.MAX_VALUE, y1 = -Float.MAX_VALUE;
    }

    private final List<Tile> tiles = new ArrayList<>();
    private final List<EdgeChunk> chunks = new ArrayList<>();
    private final List<Tile> shown = new ArrayList<>();
    private final List<EdgeChunk> shownLines = new ArrayList<>();
    private long layout = -1;
    /** Models whose look never changes by itself. Cleared with the cache when resources reload. */
    private final Map<Object, Boolean> cacheable = new IdentityHashMap<>();

    void clear() {
        for (var t : tiles) t.close();
        for (var c : chunks) c.lines.close();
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
        for (var n : model.nodes) {
            long cx = (long) Math.floor(n.x / (TILE_COLS * TreeModel.COL_W)), cy = (long) Math.floor(n.y / (TILE_ROWS * TreeModel.ROW_H));
            var t = byPos.computeIfAbsent((cx << 32) ^ (cy & 0xFFFFFFFFL), k -> {
                var tile = new Tile();
                tiles.add(tile);
                return tile;
            });
            t.nodes.add(n);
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
                c.x1 = Math.max(c.x1, p[0] + 2);
                c.y1 = Math.max(c.y1, p[1] + 2);
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // lines

    private void prepareLines(TreeModel model, float vx0, float vy0, float vx1, float vy1) {
        shownLines.clear();
        for (var c : chunks) {
            if (c.x1 < vx0 || c.x0 > vx1 || c.y1 < vy0 || c.y0 > vy1) continue;
            shownLines.add(c);
            if (c.checkedVersion != model.version) {
                c.checkedVersion = model.version;
                boolean changed = c.live == null;
                if (changed) c.live = new boolean[c.edges.size()];
                for (int i = 0; i < c.live.length; i++) {
                    boolean live = model.edgeLive(c.edges.get(i));
                    changed |= live != c.live[i];
                    c.live[i] = live;
                }
                if (changed) c.lines.rebuild(false, buffers -> bakeLines(c, buffers));
            }
        }
    }

    void drawLines(GuiGraphics g) {
        g.flush();
        for (var c : shownLines) c.lines.draw(g, 0, 0);
    }

    private static void bakeLines(EdgeChunk c, MultiBufferSource buffers) {
        var b = buffers.getBuffer(RenderType.gui());
        for (int i = 0; i < c.live.length; i++) {
            var p = TreeOverlay.edgePath(c.edges.get(i));
            int col = c.live[i] ? TreeOverlay.theme.lineLive : TreeOverlay.theme.lineDone;
            for (int j = 0; j < 3; j++) {
                // same rectangles as TreeOverlay.line()
                int ax = Math.min(p[j][0], p[j + 1][0]), bx = Math.max(p[j][0], p[j + 1][0]) + 1;
                int ay = Math.min(p[j][1], p[j + 1][1]), by = Math.max(p[j][1], p[j + 1][1]) + 1;
                b.vertex(ax, ay, 0).color(col).endVertex();
                b.vertex(ax, by, 0).color(col).endVertex();
                b.vertex(bx, by, 0).color(col).endVertex();
                b.vertex(bx, ay, 0).color(col).endVertex();
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // cards

    /** Finds the tiles in view and rebuilds what changed in them. Call before the draw methods below. */
    void prepare(TreeModel model, Font font, int detail, float vx0, float vy0, float vx1, float vy1) {
        if (layout != model.layoutId) newLayout(model);
        prepareLines(model, vx0, vy0, vx1, vy1);
        if (DEV_BREAK.equals("prepare")) throw new IllegalStateException("broken on purpose");
        shown.clear();
        for (var t : tiles) {
            if (t.x1 < vx0 || t.x0 > vx1 || t.y1 < vy0 || t.y0 > vy1) continue;
            shown.add(t);
            if (t.checkedVersion == model.version && t.checkedDetail == detail) continue;
            t.checkedVersion = model.version;
            t.checkedDetail = detail;
            var icons = new ArrayList<Object>(t.nodes.size() * 3);
            var text = new ArrayList<Object>(t.nodes.size() * 8);
            text.add(detail);
            for (var n : t.nodes) {
                TreeOverlay.view(model, font, n);
                boolean shaking = n.status == Status.STALLED;
                icons.add(shaking);
                icons.add(n.chip == null ? null : AEItemKey.of(n.chip.icon()));
                icons.add(humming(n));
                text.add(shaking);
                text.add(n.status == Status.DONE);
                text.add(n.name);
                text.add(n.line1);
                text.add(n.line2);
                text.add(n.chipName);
                text.add(n.chip == null ? null : n.chipStatus);
                if ((detail & TreeOverlay.DETAIL_LABELS) != 0) {
                    for (var e : n.out) text.add(TreeOverlay.edgeLabel(font, model, e));
                }
            }
            if (!icons.equals(t.iconContent)) {
                t.iconContent = icons;
                bakeIcons(t);
            }
            if (!text.equals(t.textContent)) {
                t.textContent = text;
                for (int i = 0; i < 2; i++) {
                    boolean shaking = i == 1;
                    t.text[i].rebuild(false, buffers -> {
                        var pose = new PoseStack();
                        for (var n : t.nodes) {
                            if ((n.status == Status.STALLED) == shaking) TreeOverlay.nodeText(pose, buffers, font, n, detail);
                        }
                    });
                }
                t.labels.rebuild(false, buffers -> {
                    if ((detail & TreeOverlay.DETAIL_LABELS) == 0) return;
                    var pose = new PoseStack();
                    for (var n : t.nodes) for (var e : n.out) TreeOverlay.edgeLabelText(pose, buffers, font, model, e);
                });
            }
        }
    }

    private static boolean humming(Node n) {
        return n.chip != null && n.chipHere && n.chip.state() == MachineState.WORKING;
    }

    private void bakeIcons(Tile t) {
        t.live.clear();
        List<LiveIcon> cached = new ArrayList<>();
        for (var n : t.nodes) {
            int x = Math.round(n.x), y = Math.round(n.y);
            int motion = n.status == Status.STALLED ? SHAKING : STILL;
            if (n.key instanceof AEItemKey) sortIcon(t, cached, new LiveIcon(n.icon, x + 4, y + 7, 1, motion));
            if (n.chip != null) {
                sortIcon(t, cached, new LiveIcon(n.chip.icon(), x + 7, y + TreeModel.NODE_H + 2, 0.625f,
                        motion == SHAKING ? SHAKING : humming(n) ? HUMMING : STILL));
            }
        }
        var mc = Minecraft.getInstance();
        for (int motion = 0; motion < 3; motion++) for (int light = 0; light < 2; light++) {
            int m = motion;
            boolean blockLight = light == 1;
            t.icons[motion][light].rebuild(true, buffers -> {
                var pose = new PoseStack();
                for (var i : cached) {
                    if (i.motion != m) continue;
                    var model = mc.getItemRenderer().getModel(i.stack, mc.level, mc.player, 0);
                    if (model.usesBlockLight() == blockLight) {
                        ItemBatch.renderIcon(mc, pose, buffers, i.stack, model, i.x, i.y, 0, i.scale);
                    }
                }
            });
        }
    }

    private void sortIcon(Tile t, List<LiveIcon> cached, LiveIcon icon) {
        if (icon.stack.isEmpty()) return;
        (canCache(icon.stack) ? cached : t.live).add(icon);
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

    /** Icons that can't be cached. */
    void addLiveIcons(ItemBatch batch, float shake, float hum) {
        for (var t : shown) for (var i : t.live) {
            batch.add(i.stack, i.x + (i.motion == SHAKING ? shake : 0), i.y + (i.motion == HUMMING ? hum : 0), 0, i.scale);
        }
    }

    void drawIcons(GuiGraphics g, float shake, float hum) {
        g.flush();
        for (int light = 0; light < 2; light++) {
            if (light == 0) Lighting.setupForFlatItems();
            else Lighting.setupFor3DItems();
            for (var t : shown) {
                t.icons[STILL][light].draw(g, 0, 0);
                if (DEV_BREAK.equals("draw")) throw new IllegalStateException("broken on purpose");
                t.icons[SHAKING][light].draw(g, shake, 0);
                t.icons[HUMMING][light].draw(g, 0, hum);
            }
        }
    }

    void drawText(GuiGraphics g, float shake) {
        g.flush();
        for (var t : shown) {
            t.text[0].draw(g, 0, 0);
            t.text[1].draw(g, shake, 0);
        }
    }

    void drawLabels(GuiGraphics g) {
        g.flush();
        for (var t : shown) t.labels.draw(g, 0, 0);
    }
}
