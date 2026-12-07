// Pause accounting for the game-facing SDL clock. Caller provides monotonic nanoseconds and
// serialises access. Duplicate lifecycle/surface messages must not add the same pause twice.
#pragma once
#include <stdint.h>

typedef struct {
    uint64_t since, excluded;
    int paused;
} dd_pause_clock;

static inline int dd_pause_required(int activity_paused, int surface_ready) {
    return activity_paused || !surface_ready;
}

static inline void dd_pause_set(dd_pause_clock *clock, int paused, uint64_t now) {
    paused = !!paused;
    if (paused == clock->paused)
        return;
    if (paused)
        clock->since = now;
    else
        clock->excluded += now - clock->since;
    clock->paused = paused;
}

static inline uint64_t dd_pause_time(const dd_pause_clock *clock, uint64_t now) {
    return (clock->paused ? clock->since : now) - clock->excluded;
}
