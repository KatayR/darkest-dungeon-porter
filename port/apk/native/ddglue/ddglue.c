// libddglue.so: sits between box64's wrapped SDL2 and the real SDL2 in the game process (libddhost).
// Its SONAME is libSDL2-2.0.so.0, the name box64 opens; anything not defined here resolves through
// its DT_NEEDED libSDL2.so. The real SDL runs its offscreen video driver (this process has no Java
// side), and this file supplies what the game needs from a real window:
// - GL: an EGL pbuffer with a GLES 2 context, gl4es (libGL.so) on top for the game's desktop GL.
// - Frames: at each swap the pbuffer is copied into one of DD_BUFFERS AHardwareBuffers shared
//   with the app (ddview), which shows it. A buffer is reused once the app releases it, so the
//   app's vsync paces the game. Native fences order the GPU work of both sides (../common/ddfence.h).
// - Window/display size: the size the app asked for (DD_SURFACE).
// - Frame rate: the app shows a frame at most every c refreshes (DD_SURFACE c, 1 = every refresh),
//   and a swap waits until the previous frame is on screen, so the game never draws frames nobody sees.
// - Input: mouse/key/focus messages from the app become SDL events. A press and its release are never
//   delivered in the same game frame (the game would miss the click or key; see sdl-tapfix/tapfix.c).
// - Controller: SDL's joystick subsystem needs Java, so it stays off and this file is the game's one
//   controller: the app's DD_PAD messages become SDL controller events, and the game's controller
//   calls answer from the state those events left (no rumble).
// - Text: SDL_StartTextInput/SDL_StopTextInput open and close the app's keyboard. A typed character
//   becomes SDL_TEXTINPUT plus a press of TEXT_KEY: the game's text fields insert the last text
//   received only when a printable key goes down, one character per frame.
// - Cursor: the game's colour cursors go to the app, which draws them over the frame.
// - Shift screen: the app shows a Shift button while the trinket inventory (Shift-click sells there) or
//   the provisions are open; the panels' state is read from the game's memory (see "the game's state").
// - Walk screen: the app shows arrow buttons, which hold Left/Right, while the party is in a dungeon
//   and not in a battle; read from the game's memory the same way.
// - Menu screen: the app shows its controls card (trackpad or touch) while the game's Escape menu
//   shows its main list; read from the game's memory the same way.
// - Achievements: the game's own tracker reports each completed achievement to this file, which tells
//   the app (see "achievements").
// - Entry points that would reach SDL's Java side on Android (joystick/haptic/sensor init, pref
//   path, message box, URL, opening files).
// Protocol: ../common/ddproto.h.
#define _GNU_SOURCE   // process_vm_readv
#include "SDL.h"
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>
#include <GLES2/gl2ext.h>
#include <android/hardware_buffer.h>
#include <android/log.h>
#include <dirent.h>
#include <dlfcn.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/uio.h>
#include <time.h>
#include <unistd.h>
#include "../common/ddcanvas.h"
#include "../common/ddpause.h"
#include "gl4esinit.h"
#include "../common/ddfence.h"
#include "../common/ddproto.h"

#define LOG(...) __android_log_print(ANDROID_LOG_INFO, "ddglue", __VA_ARGS__)

void gl4es_pre_swap(void);
void gl4es_post_swap(void);

// ---- real SDL functions that this file overrides ----
static struct {
    int (*Init)(Uint32);
    int (*InitSubSystem)(Uint32);
    SDL_Window *(*CreateWindow)(const char *, int, int, int, int, Uint32);
    int (*PollEvent)(SDL_Event *);
    SDL_bool (*SetHint)(const char *, const char *);
} real;

static void init_real(void) {
    if (real.PollEvent)
        return;
    void *sdl = dlopen("libSDL2.so", RTLD_NOW | RTLD_NOLOAD);
    if (!sdl) {
        LOG("cannot find the real libSDL2.so: %s", dlerror());
        abort();
    }
    real.Init = dlsym(sdl, "SDL_Init");
    real.InitSubSystem = dlsym(sdl, "SDL_InitSubSystem");
    real.CreateWindow = dlsym(sdl, "SDL_CreateWindow");
    real.SetHint = dlsym(sdl, "SDL_SetHint");
    real.PollEvent = dlsym(sdl, "SDL_PollEvent");   // last: init_real is done once it is set
}

// ---- connection to the app ----
static int sock = -1;
static volatile int width, height;
static volatile int refreshes = 1;   // display refreshes per game frame (DD_SURFACE c)
static int pending_w, pending_h, pending_refreshes;   // a DD_SURFACE not applied yet (see next_event)
static int resize_pending;
static int generation = 1;  // of the shared buffers; the app echoes it in DD_RELEASE
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t changed = PTHREAD_COND_INITIALIZER;
static int game_paused = 1;   // initial lifecycle state arrives with the surface size
static dd_pause_clock game_clock;
static uint64_t clock_origin;
static int clock_started;
static void (*pause_audio)(int);
static int buffer_free[DD_BUFFERS];
static int buffer_fence[DD_BUFFERS] = { -1, -1, -1 };   // from DD_RELEASE: the app's GPU is done reading
#define INPUT_MAX 256
static dd_msg input[INPUT_MAX];   // ring buffer of input messages not yet turned into events
static int in_head, in_len;

static uint64_t monotonic_ns(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (uint64_t)t.tv_sec * 1000000000ULL + t.tv_nsec;
}

static uint64_t game_time_locked(void) {
    uint64_t now = dd_pause_time(&game_clock, monotonic_ns());
    if (!clock_started) {
        clock_origin = now;
        clock_started = 1;
    }
    return now;
}

// Keep the game from treating time spent in the background as one enormous frame on return.
// Both SDL timer APIs use the same virtual clock; real waits and audio callbacks remain live.
Uint64 SDL_GetPerformanceFrequency(void) {
    return 1000000000ULL;
}

Uint64 SDL_GetPerformanceCounter(void) {
    pthread_mutex_lock(&lock);
    uint64_t now = game_time_locked();
    pthread_mutex_unlock(&lock);
    return now;
}

Uint64 SDL_GetTicks64(void) {
    pthread_mutex_lock(&lock);
    uint64_t now = game_time_locked();
    uint64_t ticks = (now - clock_origin) / 1000000ULL;
    pthread_mutex_unlock(&lock);
    return ticks;
}

Uint32 SDL_GetTicks(void) {
    return (Uint32)SDL_GetTicks64();
}

static void wait_game_active(void) {
    pthread_mutex_lock(&lock);
    while (game_paused)
        pthread_cond_wait(&changed, &lock);
    pthread_mutex_unlock(&lock);
}
// pressed after each typed character (see the file comment): a key no keyboard has, so no game
// hotkey reacts to it, with a printable keycode, so text fields insert the character
#define TEXT_KEY     SDL_SCANCODE_INTERNATIONAL1
#define TEXT_KEY_SYM SDLK_a

static void send_msg(int type, int a, int b, int c, int d) {
    dd_msg m = { type, a, b, c, d };
    dd_send(sock, &m, -1);
}

static void *reader(void *arg) {
    (void)arg;
    dd_msg m;
    int fence;
    while (dd_recv(sock, &m, &fence) == sizeof m) {
        pthread_mutex_lock(&lock);
        switch (m.type) {
        case DD_PAUSE: {
            int paused = !!m.a;
            dd_pause_set(&game_clock, paused, monotonic_ns());
            if (pause_audio)
                pause_audio(paused);
            if (game_paused != paused)
                LOG("game loop and audio %s (in-memory session)", paused ? "paused" : "resumed");
            game_paused = paused;
            break;
        }
        case DD_SURFACE:
            if (!width) {   // the first one, before the GL context: the size everything starts at
                width = m.a;
                height = m.b;
                refreshes = m.c > 1 ? m.c : 1;
            } else {
                // applied at the next event poll, on the game's GL thread (see next_event)
                // Always keep the latest request: folding back can cancel a queued resize.
                pending_w = m.a;
                pending_h = m.b;
                pending_refreshes = m.c > 1 ? m.c : 1;
                resize_pending = 1;
            }
            break;
        case DD_RELEASE:
            // a release from the buffers before a resize must not free a buffer of the new ones
            if (m.a >= 0 && m.a < DD_BUFFERS && m.b == generation) {
                buffer_free[m.a] = 1;
                if (buffer_fence[m.a] >= 0)
                    close(buffer_fence[m.a]);
                buffer_fence[m.a] = fence;
                fence = -1;
            }
            break;
        case DD_TEXT:   // the character, then its key down and up; all or nothing
            if (in_len + 3 <= INPUT_MAX) {
                input[(in_head + in_len++) % INPUT_MAX] = m;
                input[(in_head + in_len++) % INPUT_MAX] = (dd_msg){ DD_KEY, TEXT_KEY, 1, 0, 0 };
                input[(in_head + in_len++) % INPUT_MAX] = (dd_msg){ DD_KEY, TEXT_KEY, 0, 0, 0 };
            }
            break;
        default:
            if (in_len < INPUT_MAX)
                input[(in_head + in_len++) % INPUT_MAX] = m;
        }
        if (fence >= 0)
            close(fence);   // only DD_RELEASE carries one
        pthread_cond_broadcast(&changed);
        pthread_mutex_unlock(&lock);
    }
    LOG("app connection closed");
    exit(0);
}

// connects on first use and waits until the app has said how big the game should render
static void connect_app(void) {
    if (sock >= 0)
        return;
    init_real();
    const char *fd = getenv("DD_SOCKET_FD");
    if (!fd) {
        LOG("DD_SOCKET_FD not set");
        abort();
    }
    sock = atoi(fd);
    pause_audio = dlsym(RTLD_DEFAULT, "ddaudio_set_paused");
    if (!pause_audio)
        LOG("background audio control unavailable: %s", dlerror());
    pthread_t t;
    pthread_create(&t, NULL, reader, NULL);
    pthread_mutex_lock(&lock);
    while (!width)
        pthread_cond_wait(&changed, &lock);
    pthread_mutex_unlock(&lock);
    LOG("app surface %dx%d, %d refreshes per frame", width, height, refreshes);
}

// ---- benchmark ----
// With DD_BENCH (set by debuggable builds), a timeline for load-time work under the tag ddbench:
// the presses the game receives, frames that took over STALL_MS, and once a second what the process
// did (frames, CPU by thread, bytes read, major page faults). logcat's timestamps place each line.
#define BENCH(...) do { if (bench) __android_log_print(ANDROID_LOG_INFO, "ddbench", __VA_ARGS__); } while (0)
#define STALL_MS    100
#define MAX_THREADS 256
static int bench;
static unsigned bench_frames, bench_longest;   // since the last sample; set at each swap

typedef struct {
    int tid;
    unsigned long long ticks;   // user + system
    char name[16];
} thread_cpu;

// a /proc stat file's CPU ticks, major faults and name (the thread's, for a task)
static int read_stat(const char *path, unsigned long long *ticks, unsigned long *majflt, char name[16]) {
    char buf[512];
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0)
        return -1;
    ssize_t n = read(fd, buf, sizeof buf - 1);
    close(fd);
    if (n <= 0)
        return -1;
    buf[n] = 0;
    char *open_paren = strchr(buf, '('), *close_paren = strrchr(buf, ')');
    if (!open_paren || !close_paren)
        return -1;
    if (name) {
        size_t len = close_paren - open_paren - 1;
        if (len > 15)
            len = 15;
        memcpy(name, open_paren + 1, len);
        name[len] = 0;
    }
    // after the name: state ppid pgrp session tty_nr tpgid flags minflt cminflt majflt cmajflt utime stime
    unsigned long long utime, stime;
    unsigned long faults;
    if (sscanf(close_paren + 2, "%*c %*d %*d %*d %*d %*d %*u %*lu %*lu %lu %*lu %llu %llu",
               &faults, &utime, &stime) != 3)
        return -1;
    *ticks = utime + stime;
    if (majflt)
        *majflt = faults;
    return 0;
}

// /proc/self/io: bytes read by any read call, bytes read from storage, number of read calls
static void read_io(unsigned long long *rchar, unsigned long long *disk, unsigned long long *calls) {
    FILE *f = fopen("/proc/self/io", "re");
    char line[128];
    *rchar = *disk = *calls = 0;
    if (!f)
        return;
    while (fgets(line, sizeof line, f)) {
        sscanf(line, "rchar: %llu", rchar);
        sscanf(line, "read_bytes: %llu", disk);
        sscanf(line, "syscr: %llu", calls);
    }
    fclose(f);
}

static int read_threads(thread_cpu *t) {
    DIR *dir = opendir("/proc/self/task");
    if (!dir)
        return 0;
    int n = 0;
    struct dirent *d;
    char path[64];
    while (n < MAX_THREADS && (d = readdir(dir))) {
        if (d->d_name[0] == '.')
            continue;
        t[n].tid = atoi(d->d_name);
        snprintf(path, sizeof path, "/proc/self/task/%s/stat", d->d_name);
        if (read_stat(path, &t[n].ticks, NULL, t[n].name) == 0)
            n++;
    }
    closedir(dir);
    return n;
}

static double seconds(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec + ts.tv_nsec / 1e9;
}

static void *sampler(void *arg) {
    (void)arg;
    static thread_cpu prev[MAX_THREADS], cur[MAX_THREADS];
    double hz = sysconf(_SC_CLK_TCK), since = seconds();
    unsigned long long ticks0 = 0, ticks, rchar0, disk0, calls0, rchar, disk, calls;
    unsigned long majflt0 = 0, majflt;
    int nprev = read_threads(prev);
    read_stat("/proc/self/stat", &ticks0, &majflt0, NULL);
    read_io(&rchar0, &disk0, &calls0);
    for (;;) {
        sleep(1);
        double now = seconds(), span = (now - since) * hz / 100;   // ticks in 1% of a core
        since = now;
        unsigned frames = __atomic_exchange_n(&bench_frames, 0, __ATOMIC_RELAXED);
        unsigned longest = __atomic_exchange_n(&bench_longest, 0, __ATOMIC_RELAXED);
        if (read_stat("/proc/self/stat", &ticks, &majflt, NULL) != 0)
            continue;
        read_io(&rchar, &disk, &calls);
        int ncur = read_threads(cur);
        // the three threads that used the most CPU in this second
        char top[160] = "";
        unsigned long long used[MAX_THREADS];
        for (int i = 0; i < ncur; i++) {
            used[i] = cur[i].ticks;
            for (int j = 0; j < nprev; j++)
                if (prev[j].tid == cur[i].tid) {
                    used[i] -= prev[j].ticks;
                    break;
                }
        }
        for (int k = 0; k < 3; k++) {
            int best = -1;
            for (int i = 0; i < ncur; i++)
                if (used[i] && (best < 0 || used[i] > used[best]))
                    best = i;
            if (best < 0)
                break;
            size_t len = strlen(top);
            snprintf(top + len, sizeof top - len, "%s%s %.0f%%", k ? ", " : "", cur[best].name, used[best] / span);
            used[best] = 0;
        }
        BENCH("frames %u (longest %u ms), cpu %.0f%% (%s), read %.1f MB (%.1f MB from storage) in %llu calls, "
              "%lu major faults", frames, longest, (ticks - ticks0) / span, top, (rchar - rchar0) / 1e6,
              (disk - disk0) / 1e6, calls - calls0, majflt - majflt0);
        memcpy(prev, cur, ncur * sizeof *cur);
        nprev = ncur;
        ticks0 = ticks;
        majflt0 = majflt;
        rchar0 = rchar;
        disk0 = disk;
        calls0 = calls;
    }
    return NULL;
}

__attribute__((constructor)) static void bench_start(void) {
    bench = getenv("DD_BENCH") != NULL;
    if (!bench)
        return;
    BENCH("glue loaded");
    pthread_t t;
    pthread_create(&t, NULL, sampler, NULL);
}

// at each swap: the first frame, and frames that took long
static void bench_frame(void) {
    static Uint32 last;
    if (!bench)
        return;
    Uint32 now = SDL_GetTicks(), took = now - last;
    if (!last)
        BENCH("first frame");
    else if (took > STALL_MS)
        BENCH("stall: a frame took %u ms", took);
    if (last) {
        Uint32 longest = __atomic_load_n(&bench_longest, __ATOMIC_RELAXED);
        while (took > longest && !__atomic_compare_exchange_n(&bench_longest, &longest, took, 0,
                                                              __ATOMIC_RELAXED, __ATOMIC_RELAXED))
            ;
    }
    __atomic_add_fetch(&bench_frames, 1, __ATOMIC_RELAXED);
    last = now;
}

// a press the game receives
static void bench_press(const SDL_Event *e) {
    if (!bench)
        return;
    if (e->type == SDL_MOUSEBUTTONDOWN)
        BENCH("press: mouse button %d at %d,%d", e->button.button, e->button.x, e->button.y);
    else if (e->type == SDL_KEYDOWN)
        BENCH("press: key %s", SDL_GetScancodeName(e->key.keysym.scancode));
    else if (e->type == SDL_CONTROLLERBUTTONDOWN)
        BENCH("press: controller %s", SDL_GameControllerGetStringForButton(e->cbutton.button));
}

// ---- subsystems ----
// On Android these talk to SDL's Java side, which this process doesn't have. Controllers come from
// the app instead (see "controller" below).
#define NEEDS_JAVA (SDL_INIT_JOYSTICK | SDL_INIT_GAMECONTROLLER | SDL_INIT_HAPTIC | SDL_INIT_SENSOR)

int SDL_Init(Uint32 flags) {
    BENCH("game calls SDL_Init");
    init_real();
    SDL_SetMainReady();   // done by SDL's Java side on Android; without it audio init refuses
    return real.Init(flags & ~NEEDS_JAVA);
}

int SDL_InitSubSystem(Uint32 flags) {
    init_real();
    SDL_SetMainReady();
    return real.InitSubSystem(flags & ~NEEDS_JAVA);
}

// ---- display and window ----
static SDL_Window *the_window;

int SDL_GetNumVideoDisplays(void) {
    return 1;
}

int SDL_GetDisplayBounds(int display, SDL_Rect *rect) {
    (void)display;
    connect_app();
    rect->x = rect->y = 0;
    rect->w = width;
    rect->h = height;
    return 0;
}

static int display_mode(SDL_DisplayMode *mode) {
    connect_app();
    mode->format = SDL_PIXELFORMAT_RGB888;
    mode->w = width;
    mode->h = height;
    mode->refresh_rate = 60;
    mode->driverdata = NULL;
    return 0;
}
int SDL_GetDesktopDisplayMode(int display, SDL_DisplayMode *mode) { (void)display; return display_mode(mode); }
int SDL_GetCurrentDisplayMode(int display, SDL_DisplayMode *mode) { (void)display; return display_mode(mode); }

SDL_Window *SDL_CreateWindow(const char *title, int x, int y, int w, int h, Uint32 flags) {
    connect_app();
    LOG("game creates a %dx%d window (flags 0x%x), rendering at %dx%d", w, h, flags, width, height);
    // the offscreen driver can't do GL on Android: the window is only bookkeeping, GL is ours
    // the offscreen driver never focuses a window: focus comes from the app (DD_FOCUS)
    the_window = real.CreateWindow(title, x, y, width, height, flags & ~SDL_WINDOW_OPENGL);
    return the_window;
}

void SDL_GetWindowSize(SDL_Window *window, int *w, int *h) {
    (void)window;
    if (w) *w = width;
    if (h) *h = height;
}

// ---- the game's state (Shift and walk buttons, controls card) ----
// The game binary sits at its fixed addresses in this process and keeps its symbols, so the state
// behind the app's buttons is read the way the game's own code reads it. The offsets differ between
// builds (GOG 26186 keeps the trinket panel at +0x2fe0, GOG 27988 and Steam 28212 at +0x2f70), so each
// is taken from the instruction that uses it in the game's code; a build whose code there differs in
// anything else never gets that button. The offsets below are those of 27988 and 28212.
// - The trinket inventory and the provisions (Shift button): the game sells a trinket on Shift-click
//   while the inventory is open, which touch can't do. Read like TownDisplay::GetIsRealmInventoryVisible
//   and GetIsProvisionSelectVisible: TownDisplay::s_Instance (NULL outside the hamlet), the panel at
//   +0x2f70 (provisions: +0x2888), and its state (UI::Panel::Base::GetIsActive: the int at +0x38):
//   0 closed, 1-4 opening or open, 5-7 closing.
// - Walking (arrow buttons): in a dungeon the party walks while Left or Right is held, outside a battle.
//   Read like Raid::IsInBattle: Raid::s_Instance (NULL outside a dungeon), the battle at +0x4778, and
//   its state (Battle::GetState: the int at +0x248), 0 outside a battle. The raid already exists while
//   its loading screen shows, so that is read too, like LoadingScreen::GetIsActive:
//   LoadingScreen::s_Instance and the byte at +0x2cc (set by StartScreen, cleared by FinishScreen).
// - The Escape menu (controls card): every screen (the six classes derived from UI::Screen::Base, each
//   with an s_Instance that is NULL while it doesn't exist) has its menu panel at +0x708
//   (UI::Screen::Base::IsMenuActive), with the panel state above. The menu's page is the int at +0x60
//   (UI::Panel::Menu::IsInChildPanelState): 0 its main list, 1 Options, 2-4 panels over the main list.
//   The card shows with the main list only, so it never covers the others.
static char **town_display;   // &TownDisplay::s_Instance; NULL: no Shift button
static char **raid;           // &Raid::s_Instance; NULL: no walk buttons
static char **loading;        // &LoadingScreen::s_Instance (set with raid)
static char **screens[6];     // each screen's &s_Instance; [0] NULL: no controls card
static long trinkets_state;   // the trinket panel's state in TownDisplay (panel + its state); 0: none
static long provisions_state;   // the provision panel's state in TownDisplay; 0: none
static long battle_state_in_raid;   // the battle's state in Raid (battle + its state)
static long loading_flag;     // the loading screen's active byte in LoadingScreen
static long menu_state;       // the menu panel's state in a screen (menu + its state)
static long menu_page;        // the menu's page in a screen (menu + its page)
// the benchmark's screen line (bench_screen), from the same symbols and code:
// - the front end (title, splashes, save list): FrontEndDisplay::s_Instance and its state, the int at +0x1b38
//   (FrontEndDisplay::IsPastStart), named by FrontEndDisplay::ToString's table of 11 names;
// - dialogs (ConfirmDialog::System::s_Instance): a queue of entries, the first one shown, shown while not
//   empty (GetIsEntriesInQueue): a deque in Steam 28212 (its finish at +0x30 against its start at +0x10), a
//   vector in GOG 27987 (its begin at +0 against its end at +8). An entry holds its parameters at +8
//   (ENTRY_PARAMETERS: ShowEntry reads the answers at +0x208 in both builds): first the text (512 chars),
//   the answers a vector at +0x200 (PushEntryInternal), 0x128 bytes each, text first;
// - a video (VideoScreen::s_Instance);
// - the loading screen (above) done, which then waits for a click before a dungeon: the byte at +0x2c5
//   (set by LoadingScreen::DoneLoading), and whether it loads the hamlet: the byte at +0x2d0
//   (LoadingScreen::IsLoadingToHamlet), which finishes by itself.
static char **front_end, **video, **dialogs;
static long loading_done, loading_hamlet;
#define ENTRY_PARAMETERS 8
static long front_end_state, dialog_front, dialog_back, dialog_answers, answer_size;   // front: the shown entry
static const char *const *front_end_names;
static long front_end_count;

// the offset in the instruction at addr in the game's code, whose bytes are those of the template
// except the offset's own (size bytes at at, little-endian); -1 if the code there differs
static long code_offset(const unsigned char *f, const Elf64_Shdr *text, Elf64_Addr addr,
                        const unsigned char *bytes, size_t len, size_t at, size_t size) {
    if (addr < text->sh_addr || addr + len > text->sh_addr + text->sh_size)
        return -1;
    const unsigned char *code = f + text->sh_offset + (addr - text->sh_addr);
    if (memcmp(code, bytes, at) || memcmp(code + at + size, bytes + at + size, len - at - size))
        return -1;
    long offset = 0;
    for (size_t i = size; i--;)
        offset = offset << 8 | code[at + i];
    return offset;
}

// ---- achievements ----
// The game's achievement tracker runs in this build too. For each completed achievement,
// Achievements::Evaluate and EvaluateRetroactive ask the platform object
// (UserServicesInterface::g_UserServicesInterface) HasAchievement(id), and only on yes call
// SetAchievementCompleted(id) and stop checking that one. In this build that object is a
// DefaultUserServices, whose HasAchievement says no, so nothing is ever reported (Steam builds say yes).
// Its vtable slot for HasAchievement is pointed at the game's own SDL_SetHint@plt, which box64 bridges
// to SDL_SetHint below with the same two pointer arguments; that one tells the app and says yes, so the
// game goes on as on Steam (SetAchievementCompleted stays the empty stub). Only that pointer in the
// game's memory changes: no game instruction, nothing on disk, nothing the game saves. Nothing but
// those two functions calls the slot, and each only after Achievement::IsComplete (checked on GOG
// 26186, GOG 27988 and Steam 28212). Loading a campaign reports everything it has done; the app keeps
// those from popping up.
#define HAS_ACHIEVEMENT_SLOT 0x30   // in the vtable: offset-to-top, typeinfo, then the slot at +0x20
static void **user_services;   // &UserServicesInterface::g_UserServicesInterface; NULL: no achievements

// the address of the game's PLT stub for its import `name` (the jmp through that import's GOT slot), or 0
static Elf64_Addr plt_stub(const unsigned char *f, const Elf64_Shdr *sh, int count, const char *section_names,
                           const char *name) {
    const Elf64_Shdr *rela = NULL, *plt = NULL;
    for (int i = 0; i < count; i++)
        if (!strcmp(section_names + sh[i].sh_name, ".rela.plt"))
            rela = &sh[i];
        else if (!strcmp(section_names + sh[i].sh_name, ".plt"))
            plt = &sh[i];
    if (!rela || !plt)
        return 0;
    const Elf64_Shdr *dynsym = &sh[rela->sh_link];
    const Elf64_Sym *sym = (const Elf64_Sym *)(f + dynsym->sh_offset);
    const char *names = (const char *)f + sh[dynsym->sh_link].sh_offset;
    const Elf64_Rela *r = (const Elf64_Rela *)(f + rela->sh_offset);
    Elf64_Addr got = 0;
    for (size_t i = 0; i < rela->sh_size / sizeof *r && !got; i++)
        if (!strcmp(names + sym[ELF64_R_SYM(r[i].r_info)].st_name, name))
            got = r[i].r_offset;
    const unsigned char *code = f + plt->sh_offset;
    for (size_t o = 0; got && o + 6 <= plt->sh_size; o++)   // jmp *rel32(%rip): ff 25 rel32
        if (code[o] == 0xff && code[o + 1] == 0x25) {
            int32_t rel;
            memcpy(&rel, code + o + 2, sizeof rel);
            if (plt->sh_addr + o + 6 + rel == got)
                return plt->sh_addr + o;
        }
    return 0;
}

// the protection of the page holding addr in this process (PROT_* bits), or -1
static int page_prot(uintptr_t addr) {
    FILE *maps = fopen("/proc/self/maps", "re");
    if (!maps)
        return -1;
    char line[512];
    int prot = -1;
    while (prot < 0 && fgets(line, sizeof line, maps)) {
        unsigned long long start, end;
        char perms[5];
        if (sscanf(line, "%llx-%llx %4s", &start, &end, perms) == 3 && addr >= start && addr < end)
            prot = (perms[0] == 'r' ? PROT_READ : 0) | (perms[1] == 'w' ? PROT_WRITE : 0) |
                   (perms[2] == 'x' ? PROT_EXEC : 0);
    }
    fclose(maps);
    return prot;
}

// The engine caches display size, canvas-to-display mapping and its default viewport at start.
// SDL resize events alone don't refresh these; shrinking only the EGL surface clips the old frame.
static float *game_canvas, *game_display;
static int *game_viewport;
static int stretch_image, canvas_mapping_ready;

static void update_game_canvas(void) {
    if (!game_canvas || !game_display || !game_viewport)
        return;
    game_display[0] = width;
    game_display[1] = height;
    game_viewport[0] = game_viewport[1] = 0;
    game_viewport[2] = width;
    game_viewport[3] = height;
    if (!dd_canvas_resize(game_canvas, width, height, stretch_image)) {
        canvas_mapping_ready = 0;
        LOG("engine display resized; canvas not initialised or unexpected logical size %.1fx%.1f",
            game_canvas[4], game_canvas[5]);
        return;
    }
    canvas_mapping_ready = 1;
    LOG("engine canvas: display %dx%d, position %.1f,%.1f, scale %.4f,%.4f (logical 1920x1080)",
        width, height, game_canvas[0], game_canvas[1], game_canvas[2], game_canvas[3]);
}

// Verify RIP-relative instructions that expose the layout, not just symbol names. Offsets and
// addresses may differ between builds; an unfamiliar layout is left untouched.
static int game_reference(const unsigned char *f, const Elf64_Shdr *text, Elf64_Addr instruction,
                          const unsigned char *prefix, size_t n, Elf64_Addr target) {
    if (!text || instruction < text->sh_addr || n + 4 > text->sh_size
            || instruction - text->sh_addr > text->sh_size - n - 4)
        return 0;
    const unsigned char *p = f + text->sh_offset + instruction - text->sh_addr;
    int32_t displacement;
    memcpy(&displacement, p + n, 4);
    return !memcmp(p, prefix, n) && instruction + n + 4 + displacement == target;
}

static int game_writable(Elf64_Addr address, size_t size) {
    if (!address)
        return 0;
    int first = page_prot(address), last = page_prot(address + size - 1);
    return first >= 0 && last >= 0 && (first & PROT_WRITE) && (last & PROT_WRITE);
}

static void find_canvas_state(const unsigned char *f, const Elf64_Shdr *text, Elf64_Addr canvas,
                              Elf64_Addr display, Elf64_Addr viewport, Elf64_Addr set_canvas,
                              Elf64_Addr get_display, Elf64_Addr default_viewport) {
    static const unsigned char position[] = { 0xf2,0x0f,0x11,0x05 };
    static const unsigned char logical[] = { 0x48,0x89,0x05 };
    static const unsigned char scale[] = { 0x0f,0x13,0x05 };
    static const unsigned char size_load[] = { 0xf3,0x0f,0x10,0x05 };
    static const unsigned char viewport_load[] = { 0x66,0x0f,0x6f,0x05 };
    if (!set_canvas || !get_display || !default_viewport
            || !game_writable(canvas, 24) || !game_writable(display, 16) || !game_writable(viewport, 16)
            || !game_reference(f, text, set_canvas + 4, position, sizeof position, canvas)
            || !game_reference(f, text, set_canvas + 15, logical, sizeof logical, canvas + 16)
            || !game_reference(f, text, set_canvas + 34, scale, sizeof scale, canvas + 8)
            || !game_reference(f, text, get_display, size_load, sizeof size_load, display)
            || !game_reference(f, text, default_viewport, viewport_load, sizeof viewport_load, viewport)) {
        LOG("engine canvas resize unavailable: unrecognised cached display/canvas/viewport layout");
        return;
    }
    game_canvas = (float *)canvas;
    game_display = (float *)display;
    game_viewport = (int *)viewport;
    const char *stretch = getenv("DD_STRETCH_IMAGE");
    stretch_image = stretch && !strcmp(stretch, "1");
    LOG("engine canvas resize: cached display, canvas and default viewport recognised");
}

// points DefaultUserServices' HasAchievement slot at SDL_SetHint@plt, after checking that the slot and
// the function in it are this build's "no" (xor %eax,%eax; ret)
static void hook_achievements(Elf64_Addr vtable, Elf64_Addr has, Elf64_Addr services, Elf64_Addr hint_stub) {
    static const unsigned char no[] = { 0x31, 0xc0, 0xc3 };
    if (!vtable || !has || !services) {
        LOG("no achievements: the game binary lacks their symbols");
        return;
    }
    if (!hint_stub) {
        LOG("no achievements: the game binary has no SDL_SetHint stub");
        return;
    }
    Elf64_Addr *slot = (Elf64_Addr *)(vtable + HAS_ACHIEVEMENT_SLOT);
    if (*slot != has || memcmp((const void *)has, no, sizeof no)) {
        LOG("no achievements: this game build answers HasAchievement differently");
        return;
    }
    long page_size = sysconf(_SC_PAGESIZE);
    void *page = (void *)((uintptr_t)slot & ~(uintptr_t)(page_size - 1));
    int prot = page_prot((uintptr_t)slot);
    if (prot < 0 || mprotect(page, page_size, prot | PROT_WRITE) != 0) {
        LOG("no achievements: cannot write the game's vtable: %s", prot < 0 ? "not mapped" : strerror(errno));
        return;
    }
    user_services = (void **)services;   // before the slot, so the first call is already recognised
    *slot = hint_stub;
    mprotect(page, page_size, prot);
    LOG("achievements: DefaultUserServices::HasAchievement (slot at 0x%llx) now reaches SDL_SetHint@plt at "
        "0x%llx; the services object is at 0x%llx", (unsigned long long)(uintptr_t)slot,
        (unsigned long long)hint_stub, (unsigned long long)services);
}

// HasAchievement(services, id) arrives here (see above); anything else goes on to SDL
SDL_bool SDL_SetHint(const char *name, const char *value) {
    if (user_services && name && (const void *)name == *user_services) {
        size_t n = value ? strnlen(value, 127) : 0;
        if (n) {
            LOG("achievement done: %.*s", (int)n, value);
            send_msg(DD_ACHIEVEMENT, (int)n, 0, 0, 0);
            send(sock, value, n, MSG_NOSIGNAL);
        }
        return SDL_TRUE;
    }
    init_real();
    return real.SetHint(name, value);
}

// finds TownDisplay::s_Instance, Raid::s_Instance, LoadingScreen::s_Instance and the screens' s_Instance
// in the game binary's symbols and reads the offsets above from the game's code; hooks the achievements
static void find_game_state(void) {
    static int looked;
    if (looked)
        return;
    looked = 1;
    const char *base = getenv("DD_BASE_PATH");
    char path[1024];
    snprintf(path, sizeof path, "%sdarkest.bin.x86_64", base ? base : "./");
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    struct stat st;
    if (fd < 0 || fstat(fd, &st) != 0) {
        LOG("no Shift or walk buttons, controls card or achievements: cannot open %s: %s", path, strerror(errno));
        if (fd >= 0)
            close(fd);
        return;
    }
    const unsigned char *f = mmap(NULL, st.st_size, PROT_READ, MAP_PRIVATE, fd, 0);
    close(fd);
    if (f == MAP_FAILED) {
        LOG("no Shift or walk buttons, controls card or achievements: cannot map %s: %s", path, strerror(errno));
        return;
    }
    // box64 runs this very file, so it is a valid ELF
    const Elf64_Ehdr *eh = (const Elf64_Ehdr *)f;
    const Elf64_Shdr *sh = (const Elf64_Shdr *)(f + eh->e_shoff);
    const char *section_names = (const char *)f + sh[eh->e_shstrndx].sh_offset;
    const Elf64_Shdr *symtab = NULL, *text = NULL;
    for (int i = 0; i < eh->e_shnum; i++)
        if (sh[i].sh_type == SHT_SYMTAB)
            symtab = &sh[i];
        else if (!strcmp(section_names + sh[i].sh_name, ".text"))
            text = &sh[i];
    Elf64_Addr past_start = 0, to_string = 0, dialog_instance = 0, in_queue = 0, push_entry = 0, done_loading = 0,
               to_hamlet = 0;
    Elf64_Addr canvas = 0, display = 0, viewport = 0, set_canvas = 0, get_display = 0, default_viewport = 0;
    Elf64_Addr instance = 0, visible = 0, provisions_visible = 0, active = 0, raid_instance = 0, in_battle = 0, battle_state = 0,
               loading_instance = 0, loading_active = 0, menu_active = 0, child_page = 0, services_vtable = 0,
               has_achievement = 0, services = 0;
    // the screens with an Escape menu, in the order of screens[]
    static const char *const screen_names[] = {
        "_ZN6TownUI6Screen11TownDisplay10s_InstanceE", "_ZN6RaidUI6Screen11RaidDisplay10s_InstanceE",
        "_ZN13RaidResultsUI6Screen18RaidResultsDisplay10s_InstanceE",
        "_ZN12FrontEndFlow6Screen15FrontEndDisplay10s_InstanceE",
        "_ZN10GameOverUI6Screen15GameOverDisplay10s_InstanceE", "_ZN11VideoScreen10s_InstanceE",
    };
    Elf64_Addr screen_instance[sizeof screens / sizeof *screens] = { 0 };
    if (symtab && text) {
        const Elf64_Sym *sym = (const Elf64_Sym *)(f + symtab->sh_offset);
        const char *names = (const char *)f + sh[symtab->sh_link].sh_offset;
        for (size_t i = 0; i < symtab->sh_size / sizeof *sym; i++) {
            const char *s = names + sym[i].st_name;
            if (!strcmp(s, "_Z15plinthSetCanvasRK4vec2S1_S1_"))
                set_canvas = sym[i].st_value;
            else if (!strcmp(s, "_Z20plinthGetDisplaySizeRfS_"))
                get_display = sym[i].st_value;
            else if (!strcmp(s, "_Z20SetToDefaultViewportv"))
                default_viewport = sym[i].st_value;
            else if (!strcmp(s, "glstate") && sym[i].st_size >= 16)
                viewport = sym[i].st_value;
            else if (!strcmp(s, "_ZL8s_Canvas") && sym[i].st_size == 24)
                canvas = sym[i].st_value;
            else if (!strcmp(s, "_ZL12s_WindowInfo") && sym[i].st_size == 16)
                display = sym[i].st_value;
            for (size_t k = 0; k < sizeof screens / sizeof *screens; k++)
                if (!strcmp(s, screen_names[k]))
                    screen_instance[k] = sym[i].st_value;
            if (!strcmp(s, "_ZN6TownUI6Screen11TownDisplay10s_InstanceE"))
                instance = sym[i].st_value;
            else if (!strcmp(s, "_ZNK6TownUI6Screen11TownDisplay26GetIsRealmInventoryVisibleEb"))
                visible = sym[i].st_value;
            else if (!strcmp(s, "_ZNK6TownUI6Screen11TownDisplay27GetIsProvisionSelectVisibleEv"))
                provisions_visible = sym[i].st_value;
            else if (!strcmp(s, "_ZNK2UI5Panel4Base11GetIsActiveEv"))
                active = sym[i].st_value;
            else if (!strcmp(s, "_ZN4Raid10s_InstanceE"))
                raid_instance = sym[i].st_value;
            else if (!strcmp(s, "_ZNK4Raid10IsInBattleEv"))
                in_battle = sym[i].st_value;
            else if (!strcmp(s, "_ZNK6Battle8GetStateEv"))
                battle_state = sym[i].st_value;
            else if (!strcmp(s, "_ZN13LoadingScreen10s_InstanceE"))
                loading_instance = sym[i].st_value;
            else if (!strcmp(s, "_ZNK13LoadingScreen11GetIsActiveEv"))
                loading_active = sym[i].st_value;
            else if (!strcmp(s, "_ZNK2UI6Screen4Base12IsMenuActiveEv"))
                menu_active = sym[i].st_value;
            else if (!strcmp(s, "_ZNK2UI5Panel4Menu19IsInChildPanelStateEv"))
                child_page = sym[i].st_value;
            else if (!strcmp(s, "_ZN13LoadingScreen11DoneLoadingEv"))
                done_loading = sym[i].st_value;
            else if (!strcmp(s, "_ZNK13LoadingScreen17IsLoadingToHamletEv"))
                to_hamlet = sym[i].st_value;
            else if (!strcmp(s, "_ZN12FrontEndFlow6Screen15FrontEndDisplay11IsPastStartEv"))
                past_start = sym[i].st_value;
            else if (!strcmp(s, "_ZNK12FrontEndFlow6Screen15FrontEndDisplay8ToStringENS1_6States6eStateE"))
                to_string = sym[i].st_value;
            else if (!strcmp(s, "_ZN13ConfirmDialog6System10s_InstanceE"))
                dialog_instance = sym[i].st_value;
            else if (!strcmp(s, "_ZN13ConfirmDialog6System19GetIsEntriesInQueueEv"))
                in_queue = sym[i].st_value;
            else if (!strcmp(s, "_ZN13ConfirmDialog6System17PushEntryInternalERKNS_15EntryParametersE"))
                push_entry = sym[i].st_value;
            else if (!strcmp(s, "_ZTV19DefaultUserServices"))
                services_vtable = sym[i].st_value;
            else if (!strcmp(s, "_ZNK19DefaultUserServices14HasAchievementEPKc"))
                has_achievement = sym[i].st_value;
            else if (!strcmp(s, "_ZN21UserServicesInterface23g_UserServicesInterfaceE"))
                services = sym[i].st_value;
        }
    }
    // the instructions that read the state, with 27988's offsets (any offset matches)
    static const unsigned char add_panel[] = { 0x48, 0x81, 0xc7, 0x70, 0x2f, 0x00, 0x00 };    // add $0x2f70,%rdi
    static const unsigned char add_provisions[] = { 0x48, 0x81, 0xc7, 0x88, 0x28, 0x00, 0x00 };   // add $0x2888,%rdi
    static const unsigned char cmp_state[] = { 0x83, 0x7f, 0x38, 0x00 };                      // cmpl $0,0x38(%rdi)
    static const unsigned char add_battle[] = { 0x48, 0x81, 0xc7, 0x78, 0x47, 0x00, 0x00 };   // add $0x4778,%rdi
    static const unsigned char mov_state[] = { 0x8b, 0x87, 0x48, 0x02, 0x00, 0x00 };          // mov 0x248(%rdi),%eax
    static const unsigned char movzb_loading[] = { 0x0f, 0xb6, 0x87, 0xcc, 0x02, 0x00, 0x00 };   // movzbl 0x2cc(%rdi),%eax
    static const unsigned char add_menu[] = { 0x48, 0x81, 0xc7, 0x08, 0x07, 0x00, 0x00 };     // add $0x708,%rdi
    // mov 0x60(%rdi),%eax; add $-2,%eax; cmp $3,%eax (pages 2-4 are the panels over the main list)
    static const unsigned char mov_page[] = { 0x8b, 0x47, 0x60, 0x83, 0xc0, 0xfe, 0x83, 0xf8, 0x03 };
#define CODE_OFFSET(addr, bytes, at, size) code_offset(f, text, addr, bytes, sizeof bytes, at, size)
    long panel = -1, provisions = -1, panel_state = -1, battle = -1, state = -1, flag = -1, menu = -1, page = -1;
    if (active)
        panel_state = CODE_OFFSET(active, cmp_state, 2, 1);
    if (instance && visible)
        panel = CODE_OFFSET(visible + 8, add_panel, 3, 4);
    if (instance && provisions_visible)
        provisions = CODE_OFFSET(provisions_visible, add_provisions, 3, 4);
    if (raid_instance && in_battle && battle_state && loading_instance && loading_active) {
        battle = CODE_OFFSET(in_battle + 1, add_battle, 3, 4);   // +1: push %rax
        state = CODE_OFFSET(battle_state, mov_state, 2, 4);
        flag = CODE_OFFSET(loading_active, movzb_loading, 3, 4);
    }
    if (menu_active && child_page) {
        menu = CODE_OFFSET(menu_active, add_menu, 3, 4);
        page = CODE_OFFSET(child_page, mov_page, 2, 1);
    }
    if (bench) {   // the templates hold Steam 28212's offsets; GOG 27987 has the same but for the dialog queue
        static const unsigned char cmp_past_start[] = { 0x83, 0xbf, 0x38, 0x1b, 0x00, 0x00, 0x06 };   // cmpl $6,0x1b38(%rdi)
        static const unsigned char cmp_states[] = { 0x83, 0xfe, 0x0b };                               // cmp $0xb,%esi
        static const unsigned char mov_names[] = { 0x48, 0x8b, 0x04, 0xc5, 0x50, 0xb4, 0x91, 0x01 };   // mov 0x191b450(,%rax,8),%rax
        static const unsigned char mov_back[] = { 0x48, 0x8b, 0x47, 0x30 };                           // mov 0x30(%rdi),%rax
        static const unsigned char cmp_front[] = { 0x48, 0x3b, 0x47, 0x10 };                          // cmp 0x10(%rdi),%rax
        static const unsigned char mov_begin[] = { 0x48, 0x8b, 0x07 };                                // mov (%rdi),%rax
        static const unsigned char cmp_end[] = { 0x48, 0x3b, 0x47, 0x08 };                            // cmp 0x8(%rdi),%rax
        static const unsigned char mov_answers[] = { 0x49, 0x8b, 0x8e, 0x00, 0x02, 0x00, 0x00 };      // mov 0x200(%r14),%rcx
        static const unsigned char imul_answer[] = { 0x48, 0x69, 0xd0, 0x28, 0x01, 0x00, 0x00 };      // imul $0x128,%rax,%rdx
        long state = -1, count = -1, names = -1, back = -1, front = -1;
        if (screen_instance[3] && past_start && to_string) {
            state = CODE_OFFSET(past_start, cmp_past_start, 2, 4);
            count = CODE_OFFSET(to_string, cmp_states, 2, 1);
            names = CODE_OFFSET(to_string + 7, mov_names, 4, 4);   // after the cmp and jae, mov %esi,%eax
        }
        if (state < 0 || count <= 0 || names <= 0)
            BENCH("no front end in the screen lines: this game build reads it differently");
        else {
            front_end = (char **)screen_instance[3];
            front_end_state = state;
            front_end_names = (const char *const *)names;
            front_end_count = count;
        }
        if (dialog_instance && in_queue) {
            back = CODE_OFFSET(in_queue, mov_back, 3, 1);   // a deque: its finish, then its start
            front = CODE_OFFSET(in_queue + 4, cmp_front, 3, 1);
            if (back < 0 || front < 0) {   // a vector: its begin, then its end
                front = CODE_OFFSET(in_queue, mov_begin, 3, 0);
                back = CODE_OFFSET(in_queue + 3, cmp_end, 3, 1);
            }
        }
        if (back < 0 || front < 0)
            BENCH("no dialogs in the screen lines: this game build reads them differently");
        else {
            dialogs = (char **)dialog_instance;
            dialog_front = front;
            dialog_back = back;
            if (push_entry) {   // without them, a dialog's text alone
                dialog_answers = CODE_OFFSET(push_entry + 0x56, mov_answers, 3, 4);
                answer_size = CODE_OFFSET(push_entry + 0xc1, imul_answer, 3, 4);
            }
        }
        video = (char **)screen_instance[5];
        static const unsigned char movb_done[] = { 0xc6, 0x87, 0xc5, 0x02, 0x00, 0x00, 0x01 };   // movb $1,0x2c5(%rdi)
        static const unsigned char movzb_hamlet[] = { 0x0f, 0xb6, 0x87, 0xd0, 0x02, 0x00, 0x00 };  // movzbl 0x2d0(%rdi),%eax
        long done = done_loading ? CODE_OFFSET(done_loading, movb_done, 2, 4) : -1;
        long hamlet = to_hamlet ? CODE_OFFSET(to_hamlet, movzb_hamlet, 3, 4) : -1;
        if (done < 0 || hamlet < 0)
            BENCH("no loading screen's end in the screen lines: this game build reads it differently");
        else {
            loading_done = done;
            loading_hamlet = hamlet;
        }
    }
#undef CODE_OFFSET
    int all_screens = 1;
    for (size_t k = 0; k < sizeof screens / sizeof *screens; k++)
        all_screens &= screen_instance[k] != 0;
    if (!instance || !visible || !active)
        LOG("no Shift button in the trinket inventory: the game binary lacks its symbols");
    else if (panel < 0 || panel_state < 0)
        LOG("no Shift button in the trinket inventory: this game build reads it differently");
    else {
        town_display = (char **)instance;
        trinkets_state = panel + panel_state;
        LOG("trinket inventory: TownDisplay::s_Instance at 0x%llx, the panel at +0x%lx, its state at +0x%lx",
            (unsigned long long)instance, panel, panel_state);
    }
    if (!instance || !provisions_visible || !active)
        LOG("no Shift button in the provisions: the game binary lacks their symbols");
    else if (provisions < 0 || panel_state < 0)
        LOG("no Shift button in the provisions: this game build reads them differently");
    else {
        town_display = (char **)instance;
        provisions_state = provisions + panel_state;
        LOG("provisions: TownDisplay::s_Instance at 0x%llx, the panel at +0x%lx, its state at +0x%lx",
            (unsigned long long)instance, provisions, panel_state);
    }
    if (!raid_instance || !in_battle || !battle_state || !loading_instance || !loading_active)
        LOG("no walk buttons: the game binary lacks the dungeon's symbols");
    else if (battle < 0 || state < 0 || flag < 0)
        LOG("no walk buttons: this game build reads the battle or loading state differently");
    else {
        raid = (char **)raid_instance;
        loading = (char **)loading_instance;
        battle_state_in_raid = battle + state;
        loading_flag = flag;
        LOG("dungeon: Raid::s_Instance at 0x%llx, the battle at +0x%lx, its state at +0x%lx; "
            "LoadingScreen::s_Instance at 0x%llx, its flag at +0x%lx",
            (unsigned long long)raid_instance, battle, state, (unsigned long long)loading_instance, flag);
    }
    if (!all_screens || !menu_active || !child_page || !active)
        LOG("no controls card: the game binary lacks the Escape menu's symbols");
    else if (menu < 0 || page < 0 || panel_state < 0)
        LOG("no controls card: this game build reads the Escape menu differently");
    else {
        for (size_t k = 0; k < sizeof screens / sizeof *screens; k++)
            screens[k] = (char **)screen_instance[k];
        menu_state = menu + panel_state;
        menu_page = menu + page;
        LOG("Escape menu: the screens' s_Instance at 0x%llx 0x%llx 0x%llx 0x%llx 0x%llx 0x%llx, the menu at "
            "+0x%lx, its state at +0x%lx, its page at +0x%lx",
            (unsigned long long)screen_instance[0], (unsigned long long)screen_instance[1],
            (unsigned long long)screen_instance[2], (unsigned long long)screen_instance[3],
            (unsigned long long)screen_instance[4], (unsigned long long)screen_instance[5], menu, panel_state, page);
    }
    hook_achievements(services_vtable, has_achievement, services,
                      plt_stub(f, sh, eh->e_shnum, section_names, "SDL_SetHint"));
    if (eh->e_type == ET_EXEC && eh->e_machine == EM_X86_64)
        find_canvas_state(f, text, canvas, display, viewport, set_canvas, get_display, default_viewport);
    munmap((void *)f, st.st_size);
}

// whether the panel whose state is at offset state in a screen is opening or open (0: no such panel)
static int panel_open(const char *screen, long state) {
    int s = state ? *(const int *)(screen + state) : 0;
    return s >= 1 && s <= 4;
}

// tells the app when the trinket inventory or the provisions open or close, when the party can start or
// stop walking (in a dungeon, outside a battle and its loading screen), and when the Escape menu's main
// list shows or goes; at each swap, on the game's thread
static void check_game_state(void) {
    static int looked, open, walk, menu;
    if (!looked) {
        looked = 1;
        find_game_state();
    }
    // At the first swap Darkest::Start has initialised the normal logical canvas. Change only
    // its physical mapping, including display-to-canvas input conversion; never the UI layout.
    if (stretch_image && !canvas_mapping_ready)
        update_game_canvas();
    if (town_display) {
        char *town = *town_display;
        int now = town && (panel_open(town, trinkets_state) || panel_open(town, provisions_state));
        if (now != open) {
            open = now;
            LOG("Shift button %s", open ? "shown" : "hidden");
            send_msg(DD_SHIFT_SCREEN, open, 0, 0, 0);
        }
    }
    if (raid) {
        char *r = *raid, *l = *loading;
        int now = r && *(int *)(r + battle_state_in_raid) == 0 && !(l && l[loading_flag]);
        if (now != walk) {
            walk = now;
            LOG("walk buttons %s", walk ? "shown" : "hidden");
            send_msg(DD_WALK_SCREEN, walk, 0, 0, 0);
        }
    }
    if (screens[0]) {
        int now = 0;
        for (size_t k = 0; k < sizeof screens / sizeof *screens && !now; k++) {
            char *s = *screens[k];
            now = s && panel_open(s, menu_state) && *(int *)(s + menu_page) == 0;
        }
        if (now != menu) {
            menu = now;
            LOG("controls card %s", menu ? "shown" : "hidden");
            send_msg(DD_MENU_SCREEN, menu, 0, 0, 0);
        }
    }
}

// copies len bytes of the game's memory; -1 instead of a crash if any of it isn't mapped
static int safe_read(const void *addr, void *buf, size_t len) {
    struct iovec local = { buf, len }, remote = { (void *)addr, len };
    return process_vm_readv(getpid(), &local, 1, &remote, 1, 0) == (ssize_t)len ? 0 : -1;
}

// appends up to max chars of a game string at addr to line, control characters as spaces;
// "?" if it can't be read
static void append_text(char *line, size_t size, const char *addr, size_t max) {
    char text[128];
    if (max > sizeof text - 1)
        max = sizeof text - 1;
    if (safe_read(addr, text, max) != 0) {
        strlcat(line, "?", size);
        return;
    }
    text[max] = 0;
    size_t n = strlen(line);
    for (size_t i = 0; text[i] && n + 1 < size; i++)
        line[n++] = (unsigned char)text[i] < ' ' ? ' ' : text[i];
    line[n] = 0;
}

// with DD_BENCH, a ddbench line "screen: ..." whenever what shows changes: loading, dungeon, hamlet or the
// front end's state, then a video and a dialog with its text and answers. notes/bench/flow.py taps by it.
static void bench_screen(void) {
    static char last[640];
    char line[640] = "";
    char *l = loading ? *loading : NULL;
    if (l && l[loading_flag])
        snprintf(line, sizeof line, "loading%s%s", loading_hamlet && l[loading_hamlet] ? " to the hamlet" : "",
                 loading_done && l[loading_done] ? ", done" : "");
    else if (raid && *raid)
        strcpy(line, "dungeon");
    else if (town_display && *town_display)
        strcpy(line, "hamlet");
    else if (front_end && *front_end) {
        int s = *(int *)(*front_end + front_end_state);
        snprintf(line, sizeof line, "front end %s", s >= 0 && s < front_end_count ? front_end_names[s] : "?");
    }
    if (video && *video)
        strcat(line, ", video");
    char *system = dialogs ? *dialogs : NULL;
    if (system && *(char **)(system + dialog_back) != *(char **)(system + dialog_front)) {
        // read with safe_read: a wrong offset must not crash the game
        const char *entry = *(char **)(system + dialog_front) + ENTRY_PARAMETERS, *answers[2];
        strcat(line, ", dialog \"");
        append_text(line, sizeof line, entry, 100);
        strcat(line, "\"");
        if (dialog_answers > 0 && answer_size > 0) {
            if (safe_read(entry + dialog_answers, answers, sizeof answers) != 0 || answers[1] < answers[0]
                    || (answers[1] - answers[0]) % answer_size || (answers[1] - answers[0]) / answer_size > 8)
                strcat(line, ": (answers unreadable)");
            else
                for (const char *a = answers[0]; a < answers[1] && a < answers[0] + 4 * answer_size; a += answer_size) {
                    strcat(line, a == answers[0] ? ": " : " | ");
                    append_text(line, sizeof line - 8, a, 60);
                }
        }
    }
    if (strcmp(line, last)) {
        strcpy(last, line);
        BENCH("screen: %s", line[0] ? line : "none");
    }
}

// ---- GL ----
static EGLDisplay dpy = EGL_NO_DISPLAY;
static EGLConfig config;
static EGLContext ctx = EGL_NO_CONTEXT;
static EGLSurface pbuf = EGL_NO_SURFACE;
static GLuint tex[DD_BUFFERS];
static AHardwareBuffer *ahb[DD_BUFFERS];
static EGLImageKHR img[DD_BUFFERS];
static PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC get_client_buffer;
static PFNEGLCREATEIMAGEKHRPROC create_image;
static PFNEGLDESTROYIMAGEKHRPROC destroy_image;
static PFNGLEGLIMAGETARGETTEXTURE2DOESPROC target_texture;
static struct {   // raw GLES (libGLESv2), not gl4es's same-named desktop-GL functions
    void (*GetIntegerv)(GLenum, GLint *);
    void (*ActiveTexture)(GLenum);
    void (*BindTexture)(GLenum, GLuint);
    void (*BindFramebuffer)(GLenum, GLuint);
    void (*GenTextures)(GLsizei, GLuint *);
    void (*DeleteTextures)(GLsizei, const GLuint *);
    void (*TexParameteri)(GLenum, GLenum, GLint);
    void (*CopyTexSubImage2D)(GLenum, GLint, GLint, GLint, GLint, GLint, GLsizei, GLsizei);
    void (*Flush)(void);
    void (*Finish)(void);
} gles;
static void *libgles;

static void *gles_proc(const char *name) {
    void *p = dlsym(libgles, name);
    return p ? p : (void *)eglGetProcAddress(name);
}

static void main_fb_size(int *w, int *h) {
    *w = width;
    *h = height;
}

// drops the buffers of the previous size (the app drops its own on DD_BUFFERS_MSG)
static void destroy_buffers(void) {
    for (int i = 0; i < DD_BUFFERS; i++) {
        if (tex[i]) {
            gles.DeleteTextures(1, &tex[i]);
            tex[i] = 0;
        }
        if (img[i]) {
            if (destroy_image)
                destroy_image(dpy, img[i]);
            img[i] = 0;
        }
        if (ahb[i]) {
            AHardwareBuffer_release(ahb[i]);
            ahb[i] = NULL;
        }
    }
}

static void create_buffers(int gen) {
    AHardwareBuffer_Desc desc = {
        .width = width, .height = height, .layers = 1, .format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM,
        .usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT,
    };
    GLint old;
    gles.GetIntegerv(GL_TEXTURE_BINDING_2D, &old);
    gles.GenTextures(DD_BUFFERS, tex);
    for (int i = 0; i < DD_BUFFERS; i++) {
        if (AHardwareBuffer_allocate(&desc, &ahb[i]) != 0) {
            LOG("AHardwareBuffer_allocate failed");
            abort();
        }
        const EGLint attrs[] = { EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE };
        img[i] = create_image(dpy, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, get_client_buffer(ahb[i]), attrs);
        gles.BindTexture(GL_TEXTURE_2D, tex[i]);
        gles.TexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        gles.TexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        target_texture(GL_TEXTURE_2D, img[i]);
        buffer_free[i] = 1;
    }
    gles.BindTexture(GL_TEXTURE_2D, old);
    send_msg(DD_BUFFERS_MSG, DD_BUFFERS, width, height, gen);
    for (int i = 0; i < DD_BUFFERS; i++)
        AHardwareBuffer_sendHandleToUnixSocket(ahb[i], sock);
    LOG("%d shared %dx%d buffers (generation %d) sent to the app", DD_BUFFERS, width, height, gen);
}

// makes a pbuffer of w x h current; 0 if the driver refuses it
static int make_pbuffer(int w, int h) {
    eglMakeCurrent(dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    if (pbuf != EGL_NO_SURFACE) {
        eglDestroySurface(dpy, pbuf);
        pbuf = EGL_NO_SURFACE;
    }
    const EGLint pattrs[] = { EGL_WIDTH, w, EGL_HEIGHT, h, EGL_NONE };
    pbuf = eglCreatePbufferSurface(dpy, config, pattrs);
    return pbuf != EGL_NO_SURFACE && eglMakeCurrent(dpy, pbuf, pbuf, ctx);
}

// the game thread's resize: a new pbuffer and new shared buffers, then the game gets a resize event.
// 1 if the buffers were recreated, so the game should get the event; 0 if only the rate changed.
static int resize_gl(int w, int h, int r) {
    int old_w = width, old_h = height;
    if (w == old_w && h == old_h) {
        pthread_mutex_lock(&lock);
        refreshes = r;
        pthread_mutex_unlock(&lock);
        return 0;
    }
    if (ctx == EGL_NO_CONTEXT) {   // before the GL context: it will be made at this size
        pthread_mutex_lock(&lock);
        width = w;
        height = h;
        refreshes = r;
        pthread_mutex_unlock(&lock);
        return 0;
    }
    find_game_state();   // a fold may arrive before the first swap discovers the cached engine state
    if (!make_pbuffer(w, h)) {
        LOG("cannot resize the pbuffer to %dx%d: 0x%x", w, h, eglGetError());
        if (!make_pbuffer(old_w, old_h)) {
            LOG("cannot restore the %dx%d pbuffer", old_w, old_h);
            exit(1);
        }
        return 0;
    }
    pthread_mutex_lock(&lock);
    width = w;
    height = h;
    refreshes = r;
    generation++;
    int gen = generation;
    for (int i = 0; i < DD_BUFFERS; i++) {
        buffer_free[i] = 1;
        if (buffer_fence[i] >= 0)
            close(buffer_fence[i]);
        buffer_fence[i] = -1;
    }
    pthread_cond_broadcast(&changed);
    pthread_mutex_unlock(&lock);
    destroy_buffers();
    create_buffers(gen);
    update_game_canvas();
    // Keep gl4es's viewport cache in sync too. Offscreen render targets retain their own size;
    // when the game next binds framebuffer 0 it reads the refreshed display dimensions above.
    GLint framebuffer;
    gles.GetIntegerv(GL_FRAMEBUFFER_BINDING, &framebuffer);
    if (!framebuffer) {
        void (*viewport)(GLint, GLint, GLsizei, GLsizei) = gl4es_GetProcAddress("glViewport");
        if (viewport)
            viewport(0, 0, width, height);
    }
    LOG("resized to %dx%d (generation %d)", w, h, gen);
    return 1;
}

// applies a DD_SURFACE the reader left for the game thread; 1 if the size changed and the game
// should get the resize events
static int apply_resize(void) {
    int w, h, r;
    pthread_mutex_lock(&lock);
    if (!resize_pending) {
        pthread_mutex_unlock(&lock);
        return 0;
    }
    w = pending_w;
    h = pending_h;
    r = pending_refreshes;
    resize_pending = 0;
    pthread_mutex_unlock(&lock);
    return resize_gl(w, h, r);
}

// the framebuffer the game asked for (SDL_GL_GetAttribute would query GL, which isn't there yet)
static int depth, stencil;

int SDL_GL_SetAttribute(SDL_GLattr attr, int value) {
    if (attr == SDL_GL_DEPTH_SIZE)
        depth = value;
    else if (attr == SDL_GL_STENCIL_SIZE)
        stencil = value;
    return 0;
}

int SDL_GL_LoadLibrary(const char *path) {
    (void)path;
    return 0;
}

SDL_GLContext SDL_GL_CreateContext(SDL_Window *window) {
    (void)window;
    connect_app();
    if (ctx != EGL_NO_CONTEXT)
        return ctx;   // the game only needs one; it is already current
    libgles = dlopen("libGLESv2.so", RTLD_NOW);
#define GET(f) gles.f = gles_proc("gl" #f)
    GET(GetIntegerv); GET(ActiveTexture); GET(BindTexture); GET(BindFramebuffer);
    GET(GenTextures); GET(DeleteTextures); GET(TexParameteri); GET(CopyTexSubImage2D);
    GET(Flush); GET(Finish);
#undef GET
    get_client_buffer = (void *)eglGetProcAddress("eglGetNativeClientBufferANDROID");
    create_image = (void *)eglGetProcAddress("eglCreateImageKHR");
    destroy_image = (void *)eglGetProcAddress("eglDestroyImageKHR");
    target_texture = (void *)eglGetProcAddress("glEGLImageTargetTexture2DOES");
    if (!get_client_buffer || !create_image || !destroy_image || !target_texture) {
        LOG("EGL image functions missing");
        return NULL;
    }
    dpy = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    eglInitialize(dpy, NULL, NULL);
    dd_fence_init();
    const EGLint attrs[] = { EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
                             EGL_DEPTH_SIZE, depth, EGL_STENCIL_SIZE, stencil,
                             EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT, EGL_NONE };
    EGLint n = 0;
    if (!eglChooseConfig(dpy, attrs, &config, 1, &n) || n < 1) {
        LOG("no EGL config (depth %d stencil %d)", depth, stencil);
        return NULL;
    }
    const EGLint pattrs[] = { EGL_WIDTH, width, EGL_HEIGHT, height, EGL_NONE };
    pbuf = eglCreatePbufferSurface(dpy, config, pattrs);
    const EGLint cattrs[] = { EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE };
    ctx = eglCreateContext(dpy, config, EGL_NO_CONTEXT, cattrs);
    if (pbuf == EGL_NO_SURFACE || ctx == EGL_NO_CONTEXT || !eglMakeCurrent(dpy, pbuf, pbuf, ctx)) {
        LOG("EGL setup failed: 0x%x", eglGetError());
        return NULL;
    }
    set_getprocaddress(gles_proc);
    set_getmainfbsize(main_fb_size);
    initialize_gl4es();
    create_buffers(generation);
    LOG("GLES 2 context %dx%d (depth %d stencil %d), gl4es initialised", width, height, depth, stencil);
    return ctx;
}

int SDL_GL_MakeCurrent(SDL_Window *window, SDL_GLContext context) {
    (void)window;
    return eglMakeCurrent(dpy, context ? pbuf : EGL_NO_SURFACE, context ? pbuf : EGL_NO_SURFACE,
                          context ? ctx : EGL_NO_CONTEXT) ? 0 : -1;
}

SDL_GLContext SDL_GL_GetCurrentContext(void) {
    return eglGetCurrentContext() == EGL_NO_CONTEXT ? NULL : ctx;
}

SDL_Window *SDL_GL_GetCurrentWindow(void) {
    return the_window;
}

void SDL_GL_DeleteContext(SDL_GLContext context) {
    (void)context;   // lives as long as the process
}

void *SDL_GL_GetProcAddress(const char *proc) {
    return gl4es_GetProcAddress(proc);
}

void SDL_GL_GetDrawableSize(SDL_Window *window, int *w, int *h) {
    SDL_GetWindowSize(window, w, h);
}

int SDL_GL_SetSwapInterval(int interval) {
    (void)interval;   // the app presents with vsync
    return 0;
}

int SDL_GL_GetSwapInterval(void) {
    return 1;
}

void SDL_GL_SwapWindow(SDL_Window *window) {
    (void)window;
    wait_game_active();
    check_game_state();
    if (bench)
        bench_screen();
    gl4es_pre_swap();
    // a free buffer, and the previous frame on screen (the app then holds only that one)
    int i = 0, need = DD_BUFFERS - 1;
    pthread_mutex_lock(&lock);
    for (;;) {
        while (game_paused)
            pthread_cond_wait(&changed, &lock);
        int nfree = 0;
        for (int j = 0; j < DD_BUFFERS; j++)
            if (buffer_free[j]) {
                nfree++;
                i = j;
            }
        if (nfree >= need)
            break;
        pthread_cond_wait(&changed, &lock);
    }
    buffer_free[i] = 0;
    int released = buffer_fence[i];
    buffer_fence[i] = -1;
    pthread_mutex_unlock(&lock);
    dd_fence_wait(dpy, released);   // the copy below runs once the app's GPU has read the old frame

    // copy the finished frame into the shared buffer, leaving gl4es's view of the GL state intact
    GLint fb, active, bound;
    gles.GetIntegerv(GL_FRAMEBUFFER_BINDING, &fb);
    gles.GetIntegerv(GL_ACTIVE_TEXTURE, &active);
    gles.ActiveTexture(GL_TEXTURE0);
    gles.GetIntegerv(GL_TEXTURE_BINDING_2D, &bound);
    gles.BindFramebuffer(GL_FRAMEBUFFER, 0);
    gles.BindTexture(GL_TEXTURE_2D, tex[i]);
    gles.CopyTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, 0, 0, width, height);
    gles.BindTexture(GL_TEXTURE_2D, bound);
    gles.ActiveTexture(active);
    gles.BindFramebuffer(GL_FRAMEBUFFER, fb);
    // the app's GPU waits for the copy; without a fence, wait for it here
    int done = dd_fence_make(dpy, gles.Flush);
    if (done < 0) {
        static int logged;
        if (!logged++)
            LOG("no native fence: glFinish at every swap");
        gles.Finish();
    }
    dd_msg m = { DD_PRESENT, i, generation, 0, 0 };
    dd_send(sock, &m, done);
    if (done >= 0)
        close(done);
    gl4es_post_swap();
    bench_frame();

    static Uint32 since;
    static int frames;
    Uint32 now = SDL_GetTicks();
    frames++;
    if (!since)
        since = now;
    else if (now - since >= 1000) {
        LOG("fps %.1f", frames * 1000.0f / (now - since));
        frames = 0;
        since = now;
    }
}

// ---- input ----
// Events come first from the real SDL (window/quit events), then from the app's messages.
static Uint32 buttons;   // SDL_BUTTON_LMASK etc.
static int mouse_x, mouse_y;

static SDL_Event second;   // the other half of a message that becomes two events
static int has_second;
static SDL_Event resize_second;   // SDL_WINDOWEVENT_SIZE_CHANGED after SDL_WINDOWEVENT_RESIZED
static int has_resize_second;

static int next_event(SDL_Event *e) {
    if (has_second) {
        *e = second;
        has_second = 0;
        return 1;
    }
    if (has_resize_second) {
        *e = resize_second;
        has_resize_second = 0;
        return 1;
    }
    if (apply_resize()) {
        // the game thread: the pbuffer and shared buffers are new, and the game gets the resize it
        // would get from a window manager. Some engines act on RESIZED, others on SIZE_CHANGED.
        Uint32 id = the_window ? SDL_GetWindowID(the_window) : 0;
        memset(e, 0, sizeof *e);
        e->type = SDL_WINDOWEVENT;
        e->window.windowID = id;
        e->window.event = SDL_WINDOWEVENT_RESIZED;
        e->window.data1 = width;
        e->window.data2 = height;
        e->common.timestamp = SDL_GetTicks();
        resize_second = *e;
        resize_second.window.event = SDL_WINDOWEVENT_SIZE_CHANGED;
        has_resize_second = 1;
        return 1;
    }
    if (real.PollEvent(e))
        return 1;
    pthread_mutex_lock(&lock);
    if (!in_len) {
        pthread_mutex_unlock(&lock);
        return 0;
    }
    dd_msg m = input[in_head];
    in_head = (in_head + 1) % INPUT_MAX;
    in_len--;
    pthread_mutex_unlock(&lock);

    memset(e, 0, sizeof *e);
    Uint32 id = the_window ? SDL_GetWindowID(the_window) : 0;
    switch (m.type) {
    case DD_MOUSE_MOVE:
        e->type = SDL_MOUSEMOTION;
        e->motion.windowID = id;
        e->motion.state = buttons;
        e->motion.xrel = m.a - mouse_x;
        e->motion.yrel = m.b - mouse_y;
        e->motion.x = mouse_x = m.a;
        e->motion.y = mouse_y = m.b;
        break;
    case DD_MOUSE_BUTTON:
        e->type = m.b ? SDL_MOUSEBUTTONDOWN : SDL_MOUSEBUTTONUP;
        e->button.windowID = id;
        e->button.button = m.a;
        e->button.state = m.b ? SDL_PRESSED : SDL_RELEASED;
        e->button.clicks = 1;
        e->button.x = mouse_x;
        e->button.y = mouse_y;
        if (m.b)
            buttons |= SDL_BUTTON(m.a);
        else
            buttons &= ~SDL_BUTTON(m.a);
        break;
    case DD_FOCUS:
        e->type = SDL_WINDOWEVENT;
        e->window.windowID = id;
        e->window.event = m.a ? SDL_WINDOWEVENT_FOCUS_GAINED : SDL_WINDOWEVENT_FOCUS_LOST;
        break;
    case DD_KEY:
        e->type = m.b ? SDL_KEYDOWN : SDL_KEYUP;
        e->key.windowID = id;
        e->key.state = m.b ? SDL_PRESSED : SDL_RELEASED;
        e->key.keysym.scancode = m.a;
        e->key.keysym.sym = m.a == TEXT_KEY ? TEXT_KEY_SYM : SDL_GetKeyFromScancode(m.a);
        break;
    case DD_TEXT: {   // one code point as UTF-8
        unsigned c = m.a;
        char *t = e->text.text;
        if (c < 0x80) {
            t[0] = c;
        } else if (c < 0x800) {
            t[0] = 0xC0 | c >> 6;
            t[1] = 0x80 | (c & 0x3F);
        } else if (c < 0x10000) {
            t[0] = 0xE0 | c >> 12;
            t[1] = 0x80 | (c >> 6 & 0x3F);
            t[2] = 0x80 | (c & 0x3F);
        } else {
            t[0] = 0xF0 | c >> 18;
            t[1] = 0x80 | (c >> 12 & 0x3F);
            t[2] = 0x80 | (c >> 6 & 0x3F);
            t[3] = 0x80 | (c & 0x3F);
        }
        e->type = SDL_TEXTINPUT;
        e->text.windowID = id;
        break;
    }
    case DD_PAD:   // as in SDL: a joystick event, then a controller one, both for device 0
        LOG("controller %s", m.a ? "connected" : "disconnected");
        e->type = m.a ? SDL_JOYDEVICEADDED : SDL_JOYDEVICEREMOVED;
        second.cdevice.type = m.a ? SDL_CONTROLLERDEVICEADDED : SDL_CONTROLLERDEVICEREMOVED;
        second.cdevice.timestamp = SDL_GetTicks();
        second.cdevice.which = 0;
        has_second = 1;
        break;
    case DD_PAD_BUTTON:
        if (m.a < 0 || m.a >= SDL_CONTROLLER_BUTTON_MAX)
            return next_event(e);
        e->type = m.b ? SDL_CONTROLLERBUTTONDOWN : SDL_CONTROLLERBUTTONUP;
        e->cbutton.button = m.a;
        e->cbutton.state = m.b ? SDL_PRESSED : SDL_RELEASED;
        break;
    case DD_PAD_AXIS:
        if (m.a < 0 || m.a >= SDL_CONTROLLER_AXIS_MAX)
            return next_event(e);
        e->type = SDL_CONTROLLERAXISMOTION;
        e->caxis.axis = m.a;
        e->caxis.value = m.b;
        break;
    default:
        return next_event(e);
    }
    e->common.timestamp = SDL_GetTicks();
    return 1;
}

// ---- controller ----
// One controller, device 0, whose handles are these addresses. Its state changes as its events reach
// the game, so polling it agrees with the events. Every call that takes a handle is answered here:
// the real SDL never sees one. SDL_GameControllerEventState and SDL_GameControllerUpdate stay SDL's
// (they only set event states, and update nothing without the joystick subsystem).
static char pad_handle, pad_joystick;
static int pad_attached;
static Uint8 pad_buttons[SDL_CONTROLLER_BUTTON_MAX];
static Sint16 pad_axes[SDL_CONTROLLER_AXIS_MAX];
#define PAD ((SDL_GameController *)&pad_handle)

// applies a controller event to the state; 1 if the game ignores events of its type
static int pad_event(const SDL_Event *e) {
    switch (e->type) {
    case SDL_JOYDEVICEADDED:
    case SDL_CONTROLLERDEVICEADDED:
        pad_attached = 1;
        break;
    case SDL_JOYDEVICEREMOVED:
    case SDL_CONTROLLERDEVICEREMOVED:
        pad_attached = 0;
        memset(pad_buttons, 0, sizeof pad_buttons);
        memset(pad_axes, 0, sizeof pad_axes);
        break;
    case SDL_CONTROLLERBUTTONDOWN:
    case SDL_CONTROLLERBUTTONUP:
        pad_buttons[e->cbutton.button] = e->cbutton.state;
        break;
    case SDL_CONTROLLERAXISMOTION:
        pad_axes[e->caxis.axis] = e->caxis.value;
        break;
    default:
        return 0;
    }
    return SDL_EventState(e->type, SDL_QUERY) == SDL_IGNORE;
}

int SDL_NumJoysticks(void) {
    return pad_attached;
}

SDL_bool SDL_IsGameController(int index) {
    return index == 0 && pad_attached;
}

SDL_GameController *SDL_GameControllerOpen(int index) {
    if (!SDL_IsGameController(index)) {
        SDL_SetError("There are %d joysticks available", pad_attached);
        return NULL;
    }
    LOG("game opens the controller");
    return PAD;
}

void SDL_GameControllerClose(SDL_GameController *c) {
    (void)c;
}

SDL_bool SDL_GameControllerGetAttached(SDL_GameController *c) {
    return c == PAD && pad_attached;
}

Uint8 SDL_GameControllerGetButton(SDL_GameController *c, SDL_GameControllerButton b) {
    return c == PAD && b >= 0 && b < SDL_CONTROLLER_BUTTON_MAX ? pad_buttons[b] : 0;
}

Sint16 SDL_GameControllerGetAxis(SDL_GameController *c, SDL_GameControllerAxis a) {
    return c == PAD && a >= 0 && a < SDL_CONTROLLER_AXIS_MAX ? pad_axes[a] : 0;
}

SDL_Joystick *SDL_GameControllerGetJoystick(SDL_GameController *c) {
    return c == PAD ? (SDL_Joystick *)&pad_joystick : NULL;
}

int SDL_JoystickIsHaptic(SDL_Joystick *j) {
    (void)j;
    return 0;
}

SDL_Haptic *SDL_HapticOpenFromJoystick(SDL_Joystick *j) {
    (void)j;
    SDL_SetError("Haptic: Joystick isn't a haptic device.");
    return NULL;
}

// ---- polling ----
// tapfix (see port/phone/sdl-tapfix/tapfix.c): the game folds events into per-frame state, so a
// press and release drained in the same frame cancel out. A release that arrives in the frame of
// its press is parked (with everything after it) until MIN_FRAMES frames and MIN_HOLD_MS passed.
// Keys and controller buttons too: Android sends a tapped Back's down and up together.
#define QUEUE_MAX   256
#define MAX_BUTTONS 8
// mouse buttons, then keys by scancode, then controller buttons
#define MAX_PRESS   (MAX_BUTTONS + SDL_NUM_SCANCODES + SDL_CONTROLLER_BUTTON_MAX)
#define MIN_FRAMES  2
#define MIN_HOLD_MS 60
static SDL_Event queue[QUEUE_MAX];
static int q_head, q_len;
static unsigned frame;                   // number of times SDL_PollEvent returned 0
static int down[MAX_PRESS];
static unsigned press_frame[MAX_PRESS];
static Uint32 press_ms[MAX_PRESS];
static int held = -1;                    // press whose release sits at the queue head, or -1

// the down[] index of a press or release event, or -1
static int press_of(const SDL_Event *e) {
    if (e->type == SDL_MOUSEBUTTONDOWN || e->type == SDL_MOUSEBUTTONUP)
        return e->button.button < MAX_BUTTONS ? e->button.button : -1;
    if (e->type == SDL_KEYDOWN || e->type == SDL_KEYUP)
        return e->key.keysym.scancode < SDL_NUM_SCANCODES ? MAX_BUTTONS + (int)e->key.keysym.scancode : -1;
    if (e->type == SDL_CONTROLLERBUTTONDOWN || e->type == SDL_CONTROLLERBUTTONUP)
        return MAX_BUTTONS + SDL_NUM_SCANCODES + e->cbutton.button;   // checked in next_event
    return -1;
}

static int end_frame(void) {
    frame++;
    return 0;
}

// the next event for the game, after tapfix
static int next_for_game(SDL_Event *ev) {
    if (held >= 0) {
        SDL_Event e;
        while (q_len < QUEUE_MAX && next_event(&e))
            queue[(q_head + q_len++) % QUEUE_MAX] = e;
        if (frame - press_frame[held] < MIN_FRAMES || SDL_GetTicks() - press_ms[held] < MIN_HOLD_MS)
            return end_frame();
        held = -1;
    }
    SDL_Event e;
    if (q_len > 0) {
        e = queue[q_head];
        q_head = (q_head + 1) % QUEUE_MAX;
        q_len--;
    } else if (!next_event(&e))
        return end_frame();

    int b = press_of(&e);
    if (b >= 0) {
        if (e.type == SDL_MOUSEBUTTONDOWN || e.type == SDL_KEYDOWN || e.type == SDL_CONTROLLERBUTTONDOWN) {
            down[b] = 1;
            press_frame[b] = frame;
            press_ms[b] = SDL_GetTicks();
        } else if (down[b] && press_frame[b] == frame) {
            q_head = (q_head + QUEUE_MAX - 1) % QUEUE_MAX;   // park it at the front
            queue[q_head] = e;
            q_len++;
            held = b;
            return end_frame();
        } else {
            down[b] = 0;
        }
    }
    *ev = e;
    return 1;
}

int SDL_PollEvent(SDL_Event *ev) {
    connect_app();
    wait_game_active();
    if (!ev) {
        if (held < 0 && q_len > 0)
            return 1;
        SDL_Event e;
        if (!next_event(&e))
            return 0;
        queue[(q_head + q_len++) % QUEUE_MAX] = e;   // keep it for the next real poll
        return 1;
    }
    while (next_for_game(ev))
        if (!pad_event(ev)) {
            bench_press(ev);
            return 1;
        }
    return 0;
}

// as in SDL: the keyboard shows only if the hint allows it. SDL's own video init starts text input
// with the hint off, so the keyboard doesn't pop up at launch.
void SDL_StartTextInput(void) {
    if (!SDL_GetHintBoolean(SDL_HINT_ENABLE_SCREEN_KEYBOARD, SDL_TRUE))
        return;
    connect_app();
    send_msg(DD_TEXT_INPUT, 1, 0, 0, 0);
}

void SDL_StopTextInput(void) {
    connect_app();
    send_msg(DD_TEXT_INPUT, 0, 0, 0, 0);
}

void SDL_WarpMouseInWindow(SDL_Window *window, int x, int y) {
    (void)window;
    connect_app();
    send_msg(DD_WARP, x, y, 0, 0);
    dd_msg m = { DD_MOUSE_MOVE, x, y, 0, 0 };   // SDL reports a warp as motion too
    pthread_mutex_lock(&lock);
    if (in_len < INPUT_MAX)
        input[(in_head + in_len++) % INPUT_MAX] = m;
    pthread_mutex_unlock(&lock);
}

// ---- cursor ----
typedef struct {
    int w, h, hx, hy;
    void *rgba;
} Cursor;
static Cursor *current_cursor;
static int cursor_shown = 1;

SDL_Cursor *SDL_CreateColorCursor(SDL_Surface *surface, int hot_x, int hot_y) {
    SDL_Surface *s = SDL_ConvertSurfaceFormat(surface, SDL_PIXELFORMAT_RGBA32, 0);
    if (!s)
        return NULL;
    Cursor *c = malloc(sizeof *c);
    c->w = s->w;
    c->h = s->h;
    c->hx = hot_x;
    c->hy = hot_y;
    c->rgba = malloc((size_t)s->w * s->h * 4);
    for (int y = 0; y < s->h; y++)
        memcpy((char *)c->rgba + (size_t)y * s->w * 4, (char *)s->pixels + (size_t)y * s->pitch, (size_t)s->w * 4);
    SDL_FreeSurface(s);
    return (SDL_Cursor *)c;
}

void SDL_SetCursor(SDL_Cursor *cursor) {
    connect_app();
    Cursor *c = cursor ? (Cursor *)cursor : current_cursor;
    if (!c)
        return;
    current_cursor = c;
    send_msg(DD_CURSOR, c->w, c->h, c->hx, c->hy);
    send(sock, c->rgba, (size_t)c->w * c->h * 4, MSG_NOSIGNAL);
}

void SDL_FreeCursor(SDL_Cursor *cursor) {
    Cursor *c = (Cursor *)cursor;
    if (!c)
        return;
    if (c == current_cursor)
        current_cursor = NULL;
    free(c->rgba);
    free(c);
}

int SDL_ShowCursor(int toggle) {
    if (toggle != SDL_QUERY) {
        connect_app();
        cursor_shown = toggle == SDL_ENABLE;
        send_msg(DD_CURSOR_SHOW, cursor_shown, 0, 0, 0);
    }
    return cursor_shown ? SDL_ENABLE : SDL_DISABLE;
}

// ---- files, paths and things that would need SDL's Java side ----
// SDL on Android opens relative (or missing) files through Java's asset manager: plain files here
SDL_RWops *SDL_RWFromFile(const char *file, const char *mode) {
    FILE *fp = fopen(file, mode);
    if (!fp) {
        SDL_SetError("Couldn't open %s: %s", file, strerror(errno));
        return NULL;
    }
    return SDL_RWFromFP(fp, SDL_TRUE);
}

char *SDL_GetBasePath(void) {
    const char *base = getenv("DD_BASE_PATH");
    return SDL_strdup(base ? base : "./");
}

char *SDL_GetPrefPath(const char *org, const char *app) {
    // same place SDL picks on Linux: $HOME/.local/share/<org>/<app>/
    char path[1024];
    snprintf(path, sizeof path, "%s/.local/share/%s/%s/", getenv("HOME"), org ? org : "", app ? app : "");
    for (char *p = path + 1; *p; p++)
        if (*p == '/') {
            *p = 0;
            mkdir(path, 0700);
            *p = '/';
        }
    return SDL_strdup(path);
}

int SDL_ShowSimpleMessageBox(Uint32 flags, const char *title, const char *message, SDL_Window *window) {
    (void)flags; (void)window;
    LOG("message box: %s: %s", title, message);
    fprintf(stderr, "message box: %s: %s\n", title, message);
    return 0;
}

int SDL_OpenURL(const char *url) {
    LOG("game wants to open %s (ignored)", url);
    return 0;
}
