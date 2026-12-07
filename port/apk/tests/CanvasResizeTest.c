// Host C test; returns the failed check's line, or zero. No Android or game data needed.
#include "../native/common/ddcanvas.h"
#define CHECK(expr) do { if (!(expr)) return __LINE__; } while (0)
static float absf(float x) { return x < 0 ? -x : x; }

int main(void) {
    float c[6] = {0, 0, 1, 1, 1920, 1080};
    // Repeated inner -> cover -> inner changes, both full-Screen and 16:9 render sizes.
    const int sizes[][2] = {
        {2184,1968}, {2418,1080}, {2184,1968}, {2520,1080},
        {2184,1228}, {1920,1080}, {2184,1228},
        {1638,1476}, {1890,810}, {1638,1476}, {1092,984}, {1260,540}, {1092,984},
    };
    for (unsigned i = 0; i < sizeof sizes / sizeof *sizes; i++) {
        int w = sizes[i][0], h = sizes[i][1];
        CHECK(dd_canvas_resize(c, w, h, 0));
        CHECK(c[4] == 1920 && c[5] == 1080);
        CHECK(c[0] >= 0 && c[1] >= 0);
        float right = c[0] + c[4] * c[2], bottom = c[1] + c[5] * c[3];
        // All four corners stay within the new framebuffer, rather than the old inner-screen one.
        CHECK(right <= w + .01f && bottom <= h + .01f);
        CHECK(absf(right + c[0] - w) < .01f);
        CHECK(absf(bottom + c[1] - h) < .01f);
        CHECK(absf(c[2] - c[3]) < .001f);   // original integer rounding, no aspect-ratio expansion
        CHECK(dd_canvas_resize(c, w, h, 1));
        CHECK(c[4] == 1920 && c[5] == 1080);  // stretch never expands/reflows the logical UI
        CHECK(c[0] == 0 && c[1] == 0);
        CHECK(absf(c[4] * c[2] - w) < .01f);
        CHECK(absf(c[5] * c[3] - h) < .01f);
        // The inverse mapping used by the game's input must still round-trip at the screen edges.
        CHECK(absf(w / c[2] - 1920) < .01f);
        CHECK(absf(h / c[3] - 1080) < .01f);
    }
    CHECK(dd_canvas_resize(c, 2184, 1968, 0));
    CHECK(c[0] == 0 && c[1] == 370);  // original game's integer 2184x1228 fit, centred
    CHECK(dd_canvas_resize(c, 2418, 1080, 0));
    CHECK(c[0] == 249 && c[1] == 0);  // old 370px vertical offset must be discarded on fold
    CHECK(!dd_canvas_resize(c, 0, 1080, 0));
    CHECK(!dd_canvas_resize(c, 1920, 1, 1));
    c[5] = 1730;
    CHECK(!dd_canvas_resize(c, 2184, 1968, 0));  // never reinterpret a modified logical canvas
    CHECK(!dd_canvas_resize(c, 2184, 1968, 1));
    return 0;
}
