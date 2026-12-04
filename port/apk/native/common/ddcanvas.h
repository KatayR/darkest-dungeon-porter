// Recompute the normal game's canvas mapping after its physical framebuffer changes.
// Preserve proportions with bars, or stretch the existing image when requested. In both cases
// the logical canvas stays 1920x1080: no experimental layout or projection changes.
#pragma once
#include <stdint.h>

static inline int dd_canvas_resize(float canvas[6], int w, int h, int stretch) {
    if (w < 2 || h < 2 || canvas[4] != 1920.f || canvas[5] != 1080.f)
        return 0;
    int fit_w = w, fit_h = h;
    if (!stretch) {
        fit_h = (int)((int64_t)w * 9 / 16);
        if (fit_h > h) {
            fit_h = h;
            fit_w = (int)((int64_t)h * 16 / 9);
        }
    }
    canvas[0] = (w - fit_w) * .5f;
    canvas[1] = (h - fit_h) * .5f;
    canvas[2] = fit_w / 1920.f;
    canvas[3] = fit_h / 1080.f;
    return 1;
}
