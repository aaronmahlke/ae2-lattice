package dev.ae2lattice.client;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.joml.Matrix4f;

import com.mojang.blaze3d.platform.Lighting;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;

import dev.ae2lattice.dev.Perf;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.Sheets;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.client.ItemDecoratorHandler;

/**
 * Draws many item icons with a handful of draw calls. GuiGraphics.renderItem sends everything to the GPU after every
 * single icon; here all icons that share the same lighting are collected and sent together. Same models, same
 * transforms, same picture.
 */
final class ItemBatch {
    private static final class Entry {
        ItemStack stack;
        BakedModel model;
        float x, y, z, scale;
    }

    private final List<Entry> entries = new ArrayList<>(); // reused between frames
    private int size;
    private MultiBufferSource.BufferSource buffers;

    /** Same place and size as GuiGraphics.renderItem(stack, 0, 0) after translate(x, y, z) and scale(scale). */
    void add(ItemStack stack, float x, float y, float z, float scale) {
        if (stack.isEmpty()) return;
        if (size == entries.size()) entries.add(new Entry());
        var e = entries.get(size++);
        e.stack = stack;
        e.x = x;
        e.y = y;
        e.z = z;
        e.scale = scale;
    }

    void draw(GuiGraphics g) {
        if (size == 0) return;
        if (buffers == null) {
            // draw order at the end of a batch: solid parts first, enchantment glint on top of them
            Map<RenderType, BufferBuilder> fixed = new LinkedHashMap<>();
            for (var type : List.of(Sheets.cutoutBlockSheet(), Sheets.translucentCullBlockSheet(),
                    RenderType.glintTranslucent(), RenderType.glint(), RenderType.glintDirect(),
                    RenderType.entityGlint(), RenderType.entityGlintDirect())) {
                fixed.put(type, new BufferBuilder(type.bufferSize()));
            }
            buffers = MultiBufferSource.immediateWithBuffers(fixed, new BufferBuilder(1536));
        }
        g.flush();
        var mc = Minecraft.getInstance();
        boolean anyFlat = false, any3d = false;
        for (int i = 0; i < size; i++) {
            var e = entries.get(i);
            e.model = mc.getItemRenderer().getModel(e.stack, mc.level, mc.player, 0);
            if (e.model.usesBlockLight()) any3d = true;
            else anyFlat = true;
        }
        try {
            if (anyFlat) {
                Lighting.setupForFlatItems();
                drawGroup(g, mc, false);
            }
            Lighting.setupFor3DItems();
            if (any3d) drawGroup(g, mc, true);
        } finally {
            Lighting.setupFor3DItems();
            RenderSystem.enableDepthTest();
        }
        for (int i = 0; i < size; i++) {
            var e = entries.get(i);
            decorations(g, mc, e);
            e.stack = null;
            e.model = null;
        }
        size = 0;
    }

    /** Developer benchmark only: names the icon behind a slow frame. */
    static void slow(long since, Object what) {
        long ns = System.nanoTime() - since;
        if (ns > 3_000_000) dev.ae2lattice.Lattice.LOG.info("Lattice slow icon: {} ms for {}", ns / 1e6, what);
    }

    private void drawGroup(GuiGraphics g, Minecraft mc, boolean blockLight) {
        var pose = g.pose();
        for (int i = 0; i < size; i++) {
            var e = entries.get(i);
            if (e.model.usesBlockLight() != blockLight) continue;
            long t0 = Perf.ON ? System.nanoTime() : 0;
            renderIcon(mc, pose, buffers, e.stack, e.model, e.x, e.y, e.z, e.scale);
            if (Perf.ON) slow(t0, e.stack.getItem());
        }
        long t0 = Perf.ON ? System.nanoTime() : 0;
        buffers.endBatch();
        if (Perf.ON) slow(t0, "sending " + size + " icons");
    }

    /** Exactly what GuiGraphics.renderItem(stack, 0, 0) does after translate(x, y, z) and scale(scale), minus the flush. */
    static void renderIcon(Minecraft mc, com.mojang.blaze3d.vertex.PoseStack pose, MultiBufferSource buffers, ItemStack stack,
            BakedModel model, float x, float y, float z, float scale) {
        pose.pushPose();
        pose.translate(x, y, z);
        pose.scale(scale, scale, 1);
        pose.translate(8, 8, 150);
        pose.mulPoseMatrix(new Matrix4f().scaling(1, -1, 1));
        pose.scale(16, 16, 16);
        mc.getItemRenderer().render(stack, ItemDisplayContext.GUI, false, pose, buffers, 15728880,
                OverlayTexture.NO_OVERLAY, model);
        pose.popPose();
    }

    static boolean hasDecorations(ItemStack stack) {
        return stack.isBarVisible() || ItemDecoratorHandler.of(stack) != ItemDecoratorHandler.of(ItemStack.EMPTY);
    }

    /** Durability/charge bars, cooldown and other mods' item overlays - only for the few items that have any. */
    private static void decorations(GuiGraphics g, Minecraft mc, Entry e) {
        boolean cooldown = mc.player != null && mc.player.getCooldowns().isOnCooldown(e.stack.getItem());
        if (!cooldown && !hasDecorations(e.stack)) return;
        var pose = g.pose();
        pose.pushPose();
        pose.translate(e.x, e.y, e.z);
        pose.scale(e.scale, e.scale, 1);
        g.renderItemDecorations(mc.font, e.stack, 0, 0, "");
        pose.popPose();
    }
}
