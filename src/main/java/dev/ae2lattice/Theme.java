package dev.ae2lattice;

/**
 * Every colour of the tree view, light and dark side by side. Tooltips aren't here: they keep Minecraft's own (dark)
 * look in both themes. Used by the config, so it must not refer to client-only classes.
 */
public enum Theme {
    LIGHT, DARK;

    // windows
    public final int dim = pick(0xC0101418, 0xD80A0B0D);
    public final int outline = pick(0xFF000000, 0xFF000000);
    public final int panel = pick(0xFFC6C6C6, 0xFF292B2F);
    public final int edgeLight = pick(0xFFFFFFFF, 0xFF4A4D53);
    public final int edgeDark = pick(0xFF373737, 0xFF121315);
    public final int title = pick(0xFF3F3F3F, 0xFFDDDFE2);
    /** Hints and labels next to a value. */
    public final int hint = pick(0xFF606060, 0xFFA0A3A9);
    public final int legendText = pick(0xFF404040, 0xFFC8CACE);
    public final int legendBorder = pick(0xFF555555, 0xFF7A7E86);

    // buttons (Minecraft's texture, multiplied with the tint)
    public final int buttonTint = pick(0xFFFFFF, 0xA8A8AC);
    public final int buttonText = pick(0xFFE0E0E0, 0xFFE0E0E0);
    public final int buttonTextHover = pick(0xFFFFFFA0, 0xFFFFFFA0);

    // graph
    public final int graph = pick(0xFFDCDCDC, 0xFF191A1D);
    public final int dots = pick(0x21000000, 0x21FFFFFF);
    public final int lineLive = pick(0xFF5A5A5A, 0xFF7C8087);
    public final int lineDone = pick(0x66808080, 0x66808489);
    /** Zoomed out: lines into steps that aren't being worked on. */
    public final int linePale = pick(0x29808080, 0x29808489);
    public final int lineLabel = pick(0xFF303030, 0xFFDDDFE2);
    public final int message = pick(0xFF555555, 0xFFB4B7BC);
    public final int messageError = pick(0xFF8B0000, 0xFFFF8A80);

    // cards
    public final int crafting = pick(0xFFA3C795, 0xFF15452D);
    public final int queued = pick(0xFFD5DDB8, 0xFF40431F);
    public final int scheduled = pick(0xFFE8E4C5, 0xFF4E3521);
    public final int available = pick(0xFFDCDCDC, 0xFF3A3E46);
    public final int done = pick(0xFFC9C9C9, 0xFF26282B);
    public final int stalled = pick(0xFFE9A49C, 0xFF4E1D22);
    public final int cardBorder = pick(0xFF555555, 0xFF656971);
    public final int rootBorder = pick(0xFF1E1E1E, 0xFFC4C7CC);
    public final int stalledBorder = pick(0xFF990000, 0xFFE5534B);
    /** Flash when a machine hands something back; its alpha is where the flash starts. */
    public final int pulse = pick(0x90FFFFFF, 0x38FFFFFF);
    public final int cardName = pick(0xFF303030, 0xFFE6E7E9);
    public final int cardNameDone = pick(0xFF707070, 0xFFA0A3A9);
    public final int cardLine = pick(0xFF404040, 0xFFD0D2D5);

    // cards, zoomed far out: stronger, so the status is readable without any text
    public final int farCrafting = pick(0xFF60B04C, 0xFF2E9658);
    /** Halfway between crafting and to do. */
    public final int farQueued = pick(0xFF9FC171, 0xFF547545);
    public final int farScheduled = pick(0xFFDED296, 0xFF7A5432);
    public final int farAvailable = pick(0xFFD2D2D2, 0xFF464B54);
    public final int farDone = pick(0xFFBEBEBE, 0xFF34373C);
    public final int farStalled = pick(0xFFDE4234, 0xFFE03E3A);
    /** Finished steps step back when zoomed out. */
    public final float finishedOpacity = pick(0.55f, 0.6f);
    // progress of a step (finished runs of all runs)
    public final int barTrack = pick(0x2E000000, 0x24FFFFFF);
    public final int bar = pick(0xFF3F9A2F, 0xFF4FD07A);
    public final int barStalled = pick(0xFFB3261E, 0xFFFF6B60);

    // machine chips under the cards (always light text on dark)
    public final int chip = pick(0xFF3A3F45, 0xFF2C3036);
    public final int chipHover = pick(0xFF4F5AA0, 0xFF333D70);
    public final int chipProblem = pick(0xFF7A2020, 0xFF571B1B);
    public final int chipProgress = pick(0xFF66BB6A, 0xFF66BB6A);
    public final int chipName = pick(0xFFE8E8E8, 0xFFE8E8E8);
    public final int chipStatus = pick(0xFFAAAAAA, 0xFFAAAAAA);

    // summary and celebration after a job
    public final int success = pick(0xFF2E7D32, 0xFF81C784);
    public final int cancelled = pick(0xFF8B0000, 0xFFFF8A80);
    public final int summaryLabel = pick(0xFF707070, 0xFFA0A3A9);
    public final int summaryValue = pick(0xFF303030, 0xFFE6E7E9);
    public final int slot = pick(0xFF8B8B8B, 0xFF3D4046);
    public final int slotHover = pick(0x60FFFFFF, 0x40FFFFFF);

    // CPU list (AE2's and Minecraft's textures, multiplied with the tints)
    public final int cpuText = pick(0xFF404040, 0xFFDDDFE2);
    public final int cpuRows = pick(0xFFDCDCDC, 0xFF1F2023);
    public final int cpuSeparator = pick(0xFF8B8B8B, 0xFF121315);
    public final int cpuTrack = pick(0xFF8B8B8B, 0xFF17181A);
    public final int cpuTint = pick(0xFFFFFF, 0x42454C);
    public final int cpuTintSelected = pick(0x00B4D8, 0x0A5F74);
    public final int cpuProgress = pick(0xFF00B4D8, 0xFF00B4D8);
    public final int cpuProgressSelected = pick(0xFFFFFFFF, 0xFFE6E7E9);
    public final int scrollerTint = pick(0xFFFFFF, 0x80838A);
    /** AE2's hammer and co-processor icons are dark grey; above 1 brightens them. */
    public final float cpuIconBrightness = pick(1, 2);

    // formatting codes inside card texts
    public final String codeWorking = pick("§2", "§a");
    public final String codeWaiting = pick("§6", "§6");
    public final String codeProblem = pick("§4", "§c");
    public final String codeFaint = pick("§8", "§7");

    /**
     * Names of items, machines and CPUs can bring their own formatting codes. On dark cards the dark ones are swapped
     * for their bright counterparts; the light theme shows names as they are.
     */
    public String readable(String s) {
        if (this == LIGHT || s.indexOf('§') < 0) return s;
        var chars = s.toCharArray();
        for (int i = 0; i + 1 < chars.length; i++) {
            if (chars[i] != '§') continue;
            i++;
            chars[i] = switch (chars[i]) {
                case '0', '8' -> '7';
                case '1', '3', '9' -> 'b';
                case '2' -> 'a';
                case '4' -> 'c';
                case '5' -> 'd';
                default -> chars[i];
            };
        }
        return new String(chars);
    }

    private int pick(int light, int dark) {
        return ordinal() == 0 ? light : dark;
    }

    private float pick(float light, float dark) {
        return ordinal() == 0 ? light : dark;
    }

    private String pick(String light, String dark) {
        return ordinal() == 0 ? light : dark;
    }
}
