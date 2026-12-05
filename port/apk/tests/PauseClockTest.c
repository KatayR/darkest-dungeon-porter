// Host C tests. Nonzero exit code is the failed check's line.
#include "../native/common/ddpause.h"
#define CHECK(expr) do { if (!(expr)) return __LINE__; } while (0)

int main(void) {
    CHECK(dd_pause_required(1, 0));
    CHECK(dd_pause_required(1, 1));
    CHECK(dd_pause_required(0, 0));
    CHECK(!dd_pause_required(0, 1));
    // Resume before the surface returns must remain paused; surface return must not override onPause.
    CHECK(dd_pause_required(0, 0) && !dd_pause_required(0, 1));
    CHECK(dd_pause_required(1, 0) && dd_pause_required(1, 1));
    dd_pause_clock clock = {0};
    CHECK(dd_pause_time(&clock, 100) == 100);
    dd_pause_set(&clock, 1, 100);
    CHECK(dd_pause_time(&clock, 200) == 100);
    dd_pause_set(&clock, 1, 300);  // duplicate pause must not move the frozen time
    CHECK(dd_pause_time(&clock, 999) == 100);
    dd_pause_set(&clock, 0, 1000);
    CHECK(dd_pause_time(&clock, 1000) == 100);  // no resume delta spike
    CHECK(dd_pause_time(&clock, 1010) == 110);
    dd_pause_set(&clock, 0, 1020);
    CHECK(dd_pause_time(&clock, 1030) == 130);
    dd_pause_set(&clock, 1, 1050);
    CHECK(dd_pause_time(&clock, 5000) == 150);
    dd_pause_set(&clock, 0, 5050);
    CHECK(dd_pause_time(&clock, 5060) == 160);
    uint64_t raw = 5060, active = 160;
    for (unsigned i = 0; i < 100; i++) {
        raw += 17; active += 17;
        dd_pause_set(&clock, 1, raw);
        CHECK(dd_pause_time(&clock, raw + 123456789) == active);
        raw += 123456789;
        dd_pause_set(&clock, 0, raw);
        CHECK(dd_pause_time(&clock, raw) == active);
    }
    return 0;
}
