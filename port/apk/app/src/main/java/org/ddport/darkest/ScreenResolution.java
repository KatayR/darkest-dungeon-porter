package org.ddport.darkest;

/**
 * The screen maths, kept free of Android so it can be tested on a PC.
 *
 * Two kinds of resolution are offered:
 * - 16:9, the game's own shape, in a centred band with black bars on a screen that isn't 16:9.
 * - Screen, which uses the phone's own resolution and aspect ratio, so it fills the display.
 *
 * Both are given as a percentage of the largest area of that shape that fits the window, and the
 * display scales the frames up to the screen for free. On a screen that is exactly 16:9 the two are
 * the same.
 */
final class ScreenResolution {
    static final int ASPECT_W = 16, ASPECT_H = 9;
    static final int FIT_16_9 = 0, SCREEN = 1;

    private ScreenResolution() {
    }

    /** The largest even-sized 16:9 area that fits in a windowW x windowH window. */
    static int[] fit(int windowW, int windowH) {
        if (windowW < 2 || windowH < 2)
            return new int[] { 1920, 1080 };
        if ((long) windowW * ASPECT_H >= (long) windowH * ASPECT_W) {   // wider than 16:9: height-bound
            int h = even(windowH);
            return new int[] { Math.max(2, even(h * ASPECT_W / ASPECT_H)), h };
        }
        int w = even(windowW);                                          // narrower: width-bound
        return new int[] { w, Math.max(2, even(w * ASPECT_H / ASPECT_W)) };
    }

    /**
     * Where the game is shown: a centred 16:9 band of the largest size that fits, or the whole
     * window for {@link #SCREEN}.
     */
    static int[] view(int windowW, int windowH, int aspect) {
        if (windowW < 2 || windowH < 2)
            return new int[] { 1920, 1080 };
        if (aspect == SCREEN)
            return new int[] { windowW, windowH };
        return fit(windowW, windowH);
    }

    /**
     * The game's render size: {@code scale} percent of the 16:9 fit or of the whole window, or a
     * fixed 16:9 height (the debug "height" extra), all even.
     */
    static int[] game(int windowW, int windowH, int scale, int fixedHeight, int aspect) {
        if (fixedHeight > 0) {
            int h = Math.max(2, even(fixedHeight));
            return new int[] { Math.max(2, even(h * ASPECT_W / ASPECT_H)), h };
        }
        if (windowW < 2 || windowH < 2)
            return new int[] { 1920, 1080 };
        int[] base = aspect == SCREEN ? new int[] { windowW, windowH } : fit(windowW, windowH);
        int s = Math.max(1, scale);
        return new int[] {
                Math.max(2, even(base[0] * s / 100)),
                Math.max(2, even(base[1] * s / 100)),
        };
    }

    /** The scale in {@code scales} whose 16:9 game height on this window is closest to {@code height}. */
    static int nearestScale(int height, int windowW, int windowH, int[] scales) {
        int[] fit = fit(windowW, windowH);
        int best = scales[0], bestDiff = Integer.MAX_VALUE;
        for (int scale : scales) {
            int diff = Math.abs(even(fit[1] * scale / 100) - height);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = scale;
            }
        }
        return best;
    }

    /** Rounds down to an even number (video buffers and scalers like even sizes). */
    static int even(int value) {
        return value & ~1;
    }
}
