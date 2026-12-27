package dev.ae2lattice.client;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import org.joml.Matrix4f;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexSorting;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;

/** Geometry that is built once and stays on the GPU; drawing it again only needs a new camera matrix. */
final class Baked implements AutoCloseable {
    private record Part(RenderType type, VertexBuffer buffer) {}

    /** BufferBuilders hold native memory that is never given back, so a few are reused forever. */
    private static final ArrayDeque<BufferBuilder> POOL = new ArrayDeque<>();

    private final List<Part> parts = new ArrayList<>();

    /** Collects everything drawn into it, separately for each render type. */
    private static final class Recorder implements MultiBufferSource {
        final Map<RenderType, BufferBuilder> builders = new LinkedHashMap<>();

        @Override
        public VertexConsumer getBuffer(RenderType type) {
            return builders.computeIfAbsent(type, t -> {
                var b = POOL.isEmpty() ? new BufferBuilder(1 << 16) : POOL.pop();
                b.begin(t.mode(), t.format());
                return b;
            });
        }
    }

    /** @param sort sort quads back to front (item models with translucent parts need it) */
    void rebuild(boolean sort, Consumer<MultiBufferSource> content) {
        close();
        var recorder = new Recorder();
        content.accept(recorder); // if this throws, the half-filled builders are simply dropped
        for (var e : recorder.builders.entrySet()) {
            var builder = e.getValue();
            if (sort && e.getKey().mode() == VertexFormat.Mode.QUADS) {
                builder.setQuadSorting(VertexSorting.ORTHOGRAPHIC_Z);
            }
            var data = builder.endOrDiscardIfEmpty();
            if (data != null) {
                var vb = new VertexBuffer(VertexBuffer.Usage.DYNAMIC);
                vb.bind();
                vb.upload(data);
                parts.add(new Part(e.getKey(), vb));
            }
            POOL.push(builder);
        }
        VertexBuffer.unbind();
    }

    /** Draws at the current pose, moved by (dx, dy). Anything queued in {@code g} must have been flushed before. */
    void draw(GuiGraphics g, float dx, float dy) {
        if (parts.isEmpty()) return;
        var matrix = new Matrix4f(RenderSystem.getModelViewMatrix()).mul(g.pose().last().pose()).translate(dx, dy, 0);
        for (var p : parts) {
            p.type.setupRenderState();
            p.buffer.bind();
            p.buffer.drawWithShader(matrix, RenderSystem.getProjectionMatrix(), RenderSystem.getShader());
            p.type.clearRenderState();
        }
        VertexBuffer.unbind();
        RenderSystem.enableDepthTest(); // like GuiGraphics.flush()
    }

    @Override
    public void close() {
        for (var p : parts) p.buffer.close();
        parts.clear();
    }
}
