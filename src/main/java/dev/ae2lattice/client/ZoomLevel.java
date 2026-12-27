package dev.ae2lattice.client;

import dev.ae2lattice.Theme;

/**
 * How much of a card is shown, depending on how big it really is on screen: close (everything), medium (the same
 * card without the machine strip and line labels), far (icon on a strong colour), very far (just a block). Between two levels everything changes smoothly: {@link #at}
 * runs from one to the other, and all sizes and opacities are functions of it, so it can turn around at any time.
 */
final class ZoomLevel {
    static final int CLOSE = 0, MEDIUM = 1, FAR = 2, VERY_FAR = 3;

    /**
     * Screen pixels per tree unit (zoom x GUI scale) below which the next level starts. The same in both directions, so
     * scrolling back shows the same again; the zoom only changes in whole steps, so nothing can flicker at a limit.
     */
    private static final float[] LIMITS = { 1.4f, 0.76f, 0.34f };
    private static final float SECONDS = 0.22f;

    /** The level for the current zoom; {@link #at} is on its way there. */
    int target;
    /** 0..3, eased */
    float at;
    private float position;
    private long last;

    /** @param snap no animation */
    void update(float size, long now, boolean snap) {
        while (target < VERY_FAR && size < LIMITS[target]) target++;
        while (target > CLOSE && size >= LIMITS[target - 1]) target--;
        float left = target - position;
        // several levels at once take only a little longer than one
        float step = Math.max(0, Math.min(100, now - last)) / 1000f / SECONDS * Math.max(1, Math.abs(left));
        last = now;
        position = snap || Math.abs(left) <= step ? target : position + Math.copySign(step, left);
        ease();
    }

    /** Developer check: scrolling out and back in shows the same level at every step, wherever it starts. */
    static boolean sameBothWays() {
        for (float start = 0.5f; start < 9; start *= 1.003f) {
            var level = new ZoomLevel();
            var out = new int[40];
            float size = start;
            for (int i = 0; i < out.length; i++, size *= 1 / TreeOverlay.ZOOM_STEP) {
                level.update(size, i * 20L, false);
                out[i] = level.target;
            }
            for (int i = out.length - 1; i >= 0; i--) {
                size *= TreeOverlay.ZOOM_STEP;
                level.update(size, 2000 - i * 20L, false);
                if (level.target != out[i]) return false;
            }
        }
        return true;
    }

    /** Leaves out the levels before this one, if we're only passing through them. */
    void skipTo(int level) {
        if (position >= level || target < level) return;
        position = level;
        ease();
    }

    private void ease() {
        int from = Math.min(VERY_FAR - 1, (int) position);
        float t = position - from;
        at = from + t * t * (3 - 2 * t);
    }

    boolean moving() {
        return position != target;
    }

    // ---- everything below follows the approved mockup, except for the medium view

    /** 0 = close, 1 = any other level */
    float calm() {
        return clamp(at);
    }

    /** 0 = soft colours of the close view, 1 = strong ones */
    float strong() {
        return clamp(at - 1);
    }

    /** 1 = plain blocks */
    float blocks() {
        return clamp(at - 2);
    }

    /** Opacity of what only the close view has: the machine strip. */
    float details() {
        return clamp(1 - at * 1.6f);
    }

    float labels() {
        return clamp(1 - at * 1.5f);
    }

    /** Opacity of the card's own texts. */
    float texts() {
        return clamp(1 - (at - 1) * 1.6f);
    }

    /** By how much cards are taller than in the close view: they take the room of the machine strip. */
    float growth() {
        return TreeModel.CHIP_H * strong();
    }

    float iconSize() {
        return pick(16, 16, 33, 33);
    }

    /** Middle of the icon, from the card's top left corner. */
    float iconX() {
        return pick(12, 12, 60, 60);
    }

    float iconY() {
        return pick(15, 15, 18, 20);
    }

    /** How far finished steps are covered by the background colour. */
    float veil(Theme theme) {
        return (1 - theme.finishedOpacity) * calm();
    }

    private float pick(float close, float medium, float far, float veryFar) {
        if (at <= 1) return lerp(close, medium, at);
        return at <= 2 ? lerp(medium, far, at - 1) : lerp(far, veryFar, at - 2);
    }

    static float clamp(float v) {
        return Math.max(0, Math.min(1, v));
    }

    static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }
}
