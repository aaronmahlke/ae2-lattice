package dev.ae2lattice.dev;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import net.minecraftforge.fml.loading.FMLPaths;

/**
 * Developer-only switches (performance harness). Off for players: only on with -Dae2lattice.bench=true or when the
 * one-shot marker file {@code config/ae2lattice-bench} exists. The marker may contain {@code key=value} lines.
 */
public final class DevMode {
    public static final Path MARKER = FMLPaths.CONFIGDIR.get().resolve("ae2lattice-bench");
    public static final Properties PARAMS = new Properties();
    public static final boolean ENABLED;

    static {
        boolean on = Boolean.getBoolean("ae2lattice.bench");
        if (Files.exists(MARKER)) {
            on = true;
            try (var r = Files.newBufferedReader(MARKER)) {
                PARAMS.load(r);
            } catch (Exception ignored) {
            }
        }
        ENABLED = on;
    }

    public static String param(String key, String def) {
        var v = PARAMS.getProperty(key);
        if (v == null) v = System.getProperty("ae2lattice.bench." + key);
        return v == null ? def : v.trim();
    }

    public static int intParam(String key, int def) {
        try {
            return Integer.parseInt(param(key, String.valueOf(def)));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private DevMode() {}
}
