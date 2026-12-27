package dev.ae2lattice.client;

import java.lang.reflect.Field;
import java.util.List;

import org.jetbrains.annotations.Nullable;

import dev.ae2lattice.Lattice;
import dev.ae2lattice.dev.DevMode;
import net.minecraftforge.fml.ModList;

/**
 * The mod "Dark Mode Everywhere" darkens GUI textures and turns dark text white, which doesn't suit a view with its own
 * dark theme (white text on light cards). So it pauses while the tree is drawn. Its list of exceptions wouldn't help:
 * for text it only ever sees Minecraft's own Font class, not who is drawing.
 */
final class DarkModeEverywhere {
    /** The selected dark shader, null = off. Null field = mod not installed, or a version we don't know. */
    @Nullable
    private static final Field SELECTED = find();

    @Nullable
    private static Field find() {
        if (!ModList.get().isLoaded("darkmodeeverywhere")) return null;
        try {
            var proxy = Class.forName("com.buuz135.darkmodeeverywhere.ClientProxy");
            var field = proxy.getField("SELECTED_SHADER_VALUE");
            field.set(null, field.get(null)); // fails here and not while drawing, if it ever can't be changed
            if (DevMode.ENABLED && DevMode.intParam("dme", 0) > 0) {
                field.set(null, ((List<?>) proxy.getField("SHADER_VALUES").get(null)).get(DevMode.intParam("dme", 0)));
            }
            Lattice.LOG.info("Lattice: Dark Mode Everywhere found, the tree view follows it");
            return field;
        } catch (Throwable t) {
            Lattice.LOG.warn("Lattice: this version of Dark Mode Everywhere isn't supported, colours may look off", t);
            return null;
        }
    }

    /** Whether the player has its dark mode switched on. */
    static boolean dark() {
        return get() != null;
    }

    /** Runs {@code draw} without Dark Mode Everywhere's recolouring. Render thread only. */
    static void paused(Runnable draw) {
        var shader = get();
        if (shader == null) {
            draw.run();
            return;
        }
        set(null);
        try {
            draw.run();
        } finally {
            set(shader);
        }
    }

    @Nullable
    private static Object get() {
        try {
            return SELECTED == null ? null : SELECTED.get(null);
        } catch (IllegalAccessException e) {
            return null; // can't happen, find() tried it
        }
    }

    private static void set(@Nullable Object shader) {
        try {
            SELECTED.set(null, shader);
        } catch (IllegalAccessException ignored) {
            // can't happen, find() tried it
        }
    }

    private DarkModeEverywhere() {}
}
