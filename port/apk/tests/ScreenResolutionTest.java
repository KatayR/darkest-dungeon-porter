package org.ddport.darkest;

import java.util.Arrays;

/**
 * Checks ScreenResolution on a PC, without Android. Run with:
 *   javac -d out ScreenResolution.java ScreenResolutionTest.java
 *   java -cp out org.ddport.darkest.ScreenResolutionTest
 *
 * Example foldable phone sizes: 2520x1080 on the cover and about 2184x1968 unfolded.
 */
public final class ScreenResolutionTest {
    private static int checks;

    private ScreenResolutionTest() {
    }

    public static void main(String[] args) {
        int[] scales = { 100, 75, 50 };

        // the largest 16:9 area that fits: height-bound on the wide cover, width-bound unfolded
        assertSize("cover 16:9 fit", 1920, 1080, ScreenResolution.fit(2520, 1080));
        assertSize("inner 16:9 fit", 2184, 1228, ScreenResolution.fit(2184, 1968));
        assertSize("exact 16:9 fit", 1920, 1080, ScreenResolution.fit(1920, 1080));

        // where the game is shown: a centred 16:9 band, or the whole screen
        assertSize("cover 16:9 view", 1920, 1080, ScreenResolution.view(2520, 1080, ScreenResolution.FIT_16_9));
        assertSize("cover screen view", 2520, 1080, ScreenResolution.view(2520, 1080, ScreenResolution.SCREEN));
        assertSize("inner 16:9 view", 2184, 1228, ScreenResolution.view(2184, 1968, ScreenResolution.FIT_16_9));
        assertSize("inner screen view", 2184, 1968, ScreenResolution.view(2184, 1968, ScreenResolution.SCREEN));

        // 16:9 render sizes: percentages of the fit, even
        assertSize("cover 16:9 100%", 1920, 1080,
                ScreenResolution.game(2520, 1080, 100, 0, ScreenResolution.FIT_16_9));
        assertSize("cover 16:9 75%", 1440, 810,
                ScreenResolution.game(2520, 1080, 75, 0, ScreenResolution.FIT_16_9));
        assertSize("cover 16:9 50%", 960, 540,
                ScreenResolution.game(2520, 1080, 50, 0, ScreenResolution.FIT_16_9));
        assertSize("inner 16:9 100%", 2184, 1228,
                ScreenResolution.game(2184, 1968, 100, 0, ScreenResolution.FIT_16_9));
        assertSize("inner 16:9 75%", 1638, 920,
                ScreenResolution.game(2184, 1968, 75, 0, ScreenResolution.FIT_16_9));
        assertSize("inner 16:9 50%", 1092, 614,
                ScreenResolution.game(2184, 1968, 50, 0, ScreenResolution.FIT_16_9));

        // screen-ratio render sizes: percentages of the whole screen, so the game fills it
        assertSize("cover screen 100%", 2520, 1080,
                ScreenResolution.game(2520, 1080, 100, 0, ScreenResolution.SCREEN));
        assertSize("cover screen 75%", 1890, 810,
                ScreenResolution.game(2520, 1080, 75, 0, ScreenResolution.SCREEN));
        assertSize("cover screen 50%", 1260, 540,
                ScreenResolution.game(2520, 1080, 50, 0, ScreenResolution.SCREEN));
        assertSize("inner screen 100%", 2184, 1968,
                ScreenResolution.game(2184, 1968, 100, 0, ScreenResolution.SCREEN));
        assertSize("inner screen 75%", 1638, 1476,
                ScreenResolution.game(2184, 1968, 75, 0, ScreenResolution.SCREEN));
        assertSize("inner screen 50%", 1092, 984,
                ScreenResolution.game(2184, 1968, 50, 0, ScreenResolution.SCREEN));

        // the debug "height" extra stays 16:9 whatever the screen
        assertSize("fixed 1080", 1920, 1080,
                ScreenResolution.game(2184, 1968, 50, 1080, ScreenResolution.SCREEN));
        assertSize("fixed 540", 960, 540,
                ScreenResolution.game(2520, 1080, 100, 540, ScreenResolution.FIT_16_9));

        // old fixed heights map to the nearest 16:9 percentage
        check("1080 -> 100 on cover", 100, ScreenResolution.nearestScale(1080, 2520, 1080, scales));
        check("720 -> 75 on cover", 75, ScreenResolution.nearestScale(720, 2520, 1080, scales));
        check("540 -> 50 on cover", 50, ScreenResolution.nearestScale(540, 2520, 1080, scales));
        check("1080 -> 100 unfolded", 100, ScreenResolution.nearestScale(1080, 2184, 1968, scales));
        check("720 -> 50 unfolded", 50, ScreenResolution.nearestScale(720, 2184, 1968, scales));

        // even sizes, and a fallback before a window exists
        check("even 2184", 2184, ScreenResolution.even(2184));
        check("even 1228", 1228, ScreenResolution.even(1228));
        check("even 7", 6, ScreenResolution.even(7));
        assertSize("no window fit", 1920, 1080, ScreenResolution.fit(1, 1));
        assertSize("no window game", 1920, 1080,
                ScreenResolution.game(1, 1, 100, 0, ScreenResolution.SCREEN));

        System.out.println(checks + " checks passed");
    }

    private static void assertSize(String what, int w, int h, int[] got) {
        check(what + " width", w, got[0]);
        check(what + " height", h, got[1]);
    }

    private static void check(String what, int want, int got) {
        checks++;
        if (want != got)
            throw new AssertionError(what + ": want " + want + ", got " + got
                    + " (array " + Arrays.toString(new int[] { want, got }) + ")");
    }
}
