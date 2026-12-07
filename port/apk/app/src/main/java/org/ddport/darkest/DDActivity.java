package org.ddport.darkest;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Insets;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.hardware.input.InputManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.system.Os;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.StyleSpan;
import android.util.Log;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import javax.xml.parsers.DocumentBuilderFactory;

import org.json.JSONObject;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

/**
 * Runs the Linux x86_64 Darkest Dungeon in a child process (native/host: box64 + the game) and shows
 * its frames (native/ddview). The game can't run in this process: ART's heap occupies the fixed
 * addresses the game binary needs. Game data is never part of the APK: the app imports it from GOG's
 * Linux installer (and its DLC installers), or from the Steam zip that port/steam/get-steam-game.bat
 * makes, into getExternalFilesDir()/game (see importGame), and runs it through a private mirror (see
 * mirrorGame). The game's saves are in getFilesDir(); the launch screen exports them to a zip and
 * imports them from one (see unpackSaves), so they can outlive an uninstall and move between devices.
 * Mods come from zip, 7z or RAR files into the game's mods/ folder (see unpackMods).
 *
 * A launch screen comes first: Play, and rows that open pages for the game files, the mods, the save
 * file and the display (the resolution and frame rate; lower ones save battery). The intent extras
 * "height" and "fps" skip it.
 *
 * Touch works like a laptop trackpad by default: one finger moves the cursor, a tap clicks, a
 * two-finger tap right-clicks, tap then hold drags. In touch mode the finger is the mouse instead:
 * a tap clicks where it lands, sliding drags from where the finger touched, and holding it still or a
 * two-finger tap right-clicks. While the game's Escape menu shows its main list, a card picks between
 * the two modes and, in touch mode, whether the cursor shows and which right click counts (the choices
 * are kept). Back sends Escape. While the game wants text, the keyboard is up
 * and types into it; hardware keyboards always reach the game. While the trinket inventory or the
 * provisions are open, a Shift button holds Shift, which makes a click sell the trinket; anywhere,
 * zoom in shows it and zoom out hides it. In a dungeon outside a battle, two
 * arrow buttons hold Left or Right, which walks the party; the card can turn them off.
 * When the game finds an achievement done for the first time on this phone, a card says so for a few
 * seconds; the Escape menu also gets an Achievements button, which lists them all (see Achievements).
 * Four fingers held share the logs (see sendLogs).
 */
public class DDActivity extends Activity implements SurfaceHolder.Callback {
    private static final String TAG = "DDActivity";
    /**
     * Resolutions: a percentage of the largest 16:9 area that fits the screen, or of the whole screen
     * (the phone's own resolution and aspect ratio). Encoded as aspect * 1000 + percent (see
     * optionAspect and optionScale). The display scales the frames to the screen for free; lower
     * percentages save battery.
     */
    private static final int[] SCALES = { 100, 75, 50 };
    private static final int FIT_16_9 = ScreenResolution.FIT_16_9, SCREEN = ScreenResolution.SCREEN;
    private static final int DEFAULT_SCALE = 100;
    private static final int DEFAULT_RESOLUTION = encode(FIT_16_9, DEFAULT_SCALE);
    private static final int[] RESOLUTIONS = {
            encode(FIT_16_9, 100), encode(FIT_16_9, 75), encode(FIT_16_9, 50),
            encode(SCREEN, 100), encode(SCREEN, 75), encode(SCREEN, 50),
    };
    /** Frame rates that divide the 60 Hz refresh evenly: each frame stays up for whole refreshes. */
    private static final int[] FPS = { 60, 30, 20, 15 };
    private static final int SCANCODE_ESCAPE = 41;   // SDL_SCANCODE_ESCAPE
    private static final int PICK_INSTALLER = 1;     // request codes of the file pickers
    private static final int IMPORT_SAVES = 2, EXPORT_SAVES = 3, PICK_MODS = 4;
    private static final String SAVE_OPTIONS = "persist.options.json";   // the game's options, in the save folder
    private static final long SAVES_MAX_BYTES = 100_000_000;   // saves are a few MB; a bigger file isn't read
    private static final String NOT_SAVES =
            "That file isn't a zip of Darkest Dungeon saves: it has no profile_0, profile_1, … folder.";
    private static final String INSTALLER_GAME = "data/noarch/game/";   // the game folder inside the installer
    private static final String GAME_BINARY = "_linuxnosteam/darkest.bin.x86_64";   // in the game folder
    private static final String NOT_A_GAME_FILE =
            "That file isn't a Darkest Dungeon or DLC installer from GOG, or the Steam zip.";
    private static final String DAMAGED = "The file looks damaged or incomplete. Try copying it to the phone again.";
    private static final String PROJECT_FILE = "project.xml";   // marks a mod's folder
    private static final String NOT_A_MOD = "That file has no Darkest Dungeon mods in it: no folder in it has a project.xml "
            + "or the game's data folders (heroes, trinkets and so on).";
    private static final String NOT_AN_ARCHIVE = "That file isn't a zip, 7z or RAR archive.";
    private static final String ENCRYPTED = "That archive is password-protected, which this app can't open. Please unpack "
            + "it on a PC and zip the mod's folder.";
    // the project.xml fields the game's JSON reader takes (UGCProjectMetadata::ReadJSONFile), as strings
    // or as numbers; others (Tags, RemoveTags) are left out
    private static final List<String> PROJECT_STRINGS = Arrays.asList("Title", "ModDataPath", "PreviewIconFile",
            "ItemDescriptionShort", "ItemDescription", "UpdateDetails", "Language", "Visibility", "UploadMode");
    private static final List<String> PROJECT_NUMBERS = Arrays.asList("VersionMajor", "VersionMinor", "TargetBuild");
    private static final String MOD_FILES = "modfiles.txt";
    // colours of the launch and import screens
    private static final int BACKGROUND = 0xFF121214, CARD = 0xFF1D1D21, TEXT = 0xFFF2F2F2, MUTED = 0xFFA4A4AC,
            BUTTON = 0xFF2E2E35, ACCENT = 0xFFD9A441, ON_ACCENT = 0xFF1C1607, DIVIDER = 0xFF2A2A30,
            RIPPLE = 0x33FFFFFF;

    static {
        System.loadLibrary("ddview");
    }

    private static native int nativeStart(DDActivity activity, String socketName, int width, int height,
                                          int frameRefreshes);
    private static native void nativeSetResolution(int width, int height, int frameRefreshes);
    private static native void nativeSetPaused(boolean paused);
    private static native void nativeSetSurface(Object surface);
    private static native void nativeMoveCursor(float dx, float dy);
    private static native void nativeSetCursor(float x, float y);
    private static native void nativeShowCursor(boolean show);
    private static native void nativeButton(int button, boolean down);
    private static native void nativeKey(int scancode, boolean down);
    private static native void nativeText(int codePoint);
    private static native void nativePad(boolean connected);
    private static native void nativePadButton(int button, boolean down);
    private static native void nativePadAxis(int axis, int value);

    private Process gameProcess;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private int gameW, gameH;   // 0 until the game starts
    private int resolution = DEFAULT_RESOLUTION;   // aspect * 1000 + percent
    private int fixedHeight;                        // debug "height" extra: a fixed height instead
    private int frameRate = FPS[0];
    private boolean stretchImage;                  // original 16:9 layout stretched to fill the window
    private int viewW, viewH;                       // where the game is shown (16:9 band or whole window)
    private FrameLayout gameRoot;                   // the game screen's root, watched for size changes
    private int lastRootW, lastRootH;               // its last laid-out size
    private int lastRefreshes;                      // the last display refreshes per frame sent
    private boolean gameStarted;                    // nativeStart succeeded: a resize can be sent
    private boolean activityResumed;
    private GameView view;
    private boolean textInput;  // the game wants text: the keyboard is up
    private float lastClickY, lowestClickY;   // when the game asked for text, 0 (top) to 1 (see panAboveKeyboard)
    private Button shiftButton; // over the game while the trinket inventory is open (see onShiftScreen)
    private boolean shiftHeld;  // the Shift button holds Shift down in the game
    private Button walkLeft, walkRight;   // over the game while the party can walk (see onWalkScreen)
    private int walkHeld;       // the arrow key's scancode a walk button holds down in the game, 0: none
    private boolean walkScreen; // the party can walk (see onWalkScreen)
    private boolean walkButtons;      // the walk buttons show while it can (a choice on the controls card)
    private boolean touchMode;  // the finger is the mouse (see touch), not a trackpad (see trackpad)
    private boolean holdRightClick;   // touch mode: a finger held still right-clicks, not a two-finger tap
    private boolean touchCursor;      // touch mode: the cursor is drawn (the trackpad always draws it)
    private View controlsCard;  // over the game while its Escape menu shows its main list (see onMenuScreen)
    private Button trackpadButton, touchButton, holdButton, twoFingerButton;   // on the card: chosen ones amber
    private View touchOptions;  // on the card in touch mode: the cursor and how to right-click
    private TextView rightClickNote;   // under it: the chosen way's pros and cons
    private Achievements achievements;   // null until the game starts
    private View achievementsButton;   // with the controls card: opens the list
    private View achievementsList;     // over the game and its menu while open (see showAchievements)
    private LinearLayout achievementRows;
    private TextView achievementsCount;
    private boolean backClosedList;    // Back went down to close the list: its release isn't the game's
    private View popup;                // over the game for a few seconds per new achievement (see onAchievement)
    private TextView popupTitle, popupDescription;
    private final ArrayDeque<String[]> popups = new ArrayDeque<>();   // title and description, waiting their turn
    private static final long POPUP_MS = 5000;

    /** The launch screen's pages: the hub, and the page each of its rows opens. */
    private enum Page { HUB, GAME_FILES, MODS, SAVE_FILE, DISPLAY }

    private Page page = Page.HUB;   // the one the launch screen shows
    private View launchScreen;      // the launch screen while it is up (not a progress screen or the game)

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        try {
            recoverSaves();
        } catch (IOException e) {
            Log.e(TAG, "cannot recover the saves of an unfinished import", e);
        }
        Intent intent = getIntent();
        if (intent.hasExtra("height"))   // launch options ("args") only in debug builds: any app can send this
            start(preferredResolution(), intent.getIntExtra("fps", FPS[0]),
                    debuggable() ? intent.getStringExtra("args") : null, intent.getIntExtra("height", 0));
        else
            showLaunchScreen(null, null);
        hideSystemBars();   // needs the content view
    }

    /**
     * The launch screen: the hub, or the page of one of its rows (`page`), which Back closes. A message
     * from the last import or export, if any, opens in a dialog with the title given, over the page it
     * was started from.
     */
    private void showLaunchScreen(String dialogTitle, String dialogMessage) {
        boolean installed = gameBinary().exists();
        if (page == Page.MODS && !installed)   // mods need the game
            page = Page.HUB;
        Context c = new ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault);
        launchScreen = page == Page.HUB ? hub(c, installed) : page(c, installed);
        setContentView(launchScreen);
        if (dialogMessage != null)   // what the last import has to say
            new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle(dialogTitle)
                    .setMessage(dialogMessage)
                    .setPositiveButton(android.R.string.ok, null)
                    .show();
    }

    private void openPage(Page to) {
        page = to;
        showLaunchScreen(null, null);
    }

    /**
     * The hub: at the left a row per page, each with a one-line summary (Mods greyed out until the game is
     * imported); at the right the game, what is imported and Play, with the app's version
     * under them.
     */
    private View hub(Context c, boolean installed) {
        SharedPreferences prefs = getPreferences(MODE_PRIVATE);
        int option = preferredResolution(), fps = prefs.getInt("fps", FPS[0]);
        List<String> dlcs = installed ? imported().subList(1, imported().size()) : new ArrayList<>();
        int mods = installed ? installedMods().size() : 0;
        String store = gogGame() ? "GOG" : "Steam";

        LinearLayout rows = new LinearLayout(c);
        rows.setOrientation(LinearLayout.VERTICAL);
        rows.setBackground(rounded(c));
        rows.setClipToOutline(true);   // the rows' ripples keep to the card's corners
        addRow(rows, row(c, R.drawable.ic_game, "Game files",
                !installed ? "Not imported yet" : dlcs.isEmpty() ? store : store + " · " + String.join(", ", dlcs),
                Page.GAME_FILES));
        addRow(rows, installed
                ? row(c, R.drawable.ic_mods, "Mods", mods == 0 ? "None yet" : mods + " installed", Page.MODS)
                : offRow(c, R.drawable.ic_mods, "Mods", "Import the game first"));
        addRow(rows, row(c, R.drawable.ic_saves, "Save file", hasSaves() ? "Import or export" : "No saves yet",
                Page.SAVE_FILE));
        addRow(rows, row(c, R.drawable.ic_display, "Display", resolution(option) + " · " + fps + " FPS", Page.DISPLAY));

        LinearLayout game = column(c);
        TextView name = text(c, "Darkest Dungeon", 30, TEXT);
        name.setTypeface(null, Typeface.BOLD);
        game.addView(name, wrap());
        String summary = store;
        if (!dlcs.isEmpty())
            summary += " · " + dlcs.size() + " DLC";
        if (mods > 0)
            summary += " · " + mods + (mods == 1 ? " mod" : " mods");
        game.addView(text(c, installed ? summary : "Import the game to play.", 14, MUTED), below(c, 4));
        Button play = button(c, "Play", ACCENT, ON_ACCENT);
        play.setTextSize(20);
        play.setMinWidth(dp(c, 260));
        play.setMinHeight(dp(c, 56));
        play.setOnClickListener(b -> start(option, fps, null));
        play.setEnabled(installed);
        if (!installed) {
            play.setBackgroundTintList(ColorStateList.valueOf(BUTTON));
            play.setTextColor(MUTED);
        }
        game.addView(play, below(c, 20));
        FrameLayout right = new FrameLayout(c);   // the game in the middle, the app's version at the bottom right
        right.addView(game, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        if (debuggable() && installed) {
            // at the top right, debug builds only: the game's own launch option, no front end, straight into
            // the save in profile_0 (or -profile's), without the save list's checks (missing DLC, a corrupted
            // slot); see notes/todo.md
            Button direct = button(c, "Load save directly", BUTTON, TEXT);
            direct.setOnClickListener(b -> start(option, fps, "-skipfeflow"));
            right.addView(direct, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.END | Gravity.TOP));
        }
        right.addView(text(c, "v" + versionName(), 12, MUTED), new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.END | Gravity.BOTTOM));

        LinearLayout layout = new LinearLayout(c);
        layout.setBackgroundColor(BACKGROUND);
        layout.setPadding(dp(c, 24), dp(c, 16), dp(c, 24), dp(c, 12));
        layout.addView(rows, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1);
        lp.leftMargin = dp(c, 24);
        layout.addView(right, lp);
        return layout;
    }

    /** A hub row: an icon, the title with a one-line summary under it, and a chevron. It opens `to`. */
    private LinearLayout row(Context c, int icon, String title, String summary, Page to) {
        LinearLayout row = new LinearLayout(c);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(c, 18), 0, dp(c, 18), 0);
        row.setBackground(new RippleDrawable(ColorStateList.valueOf(RIPPLE), null, new ColorDrawable(CARD)));
        row.setOnClickListener(v -> openPage(to));
        LinearLayout.LayoutParams iconSize = new LinearLayout.LayoutParams(dp(c, 22), dp(c, 22));
        iconSize.rightMargin = dp(c, 14);
        row.addView(icon(c, icon, MUTED), iconSize);
        LinearLayout texts = new LinearLayout(c);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView t = text(c, title, 16, TEXT);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        texts.addView(t);
        TextView s = text(c, summary, 13, MUTED);
        s.setSingleLine();
        s.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(s, below(c, 2));
        row.addView(texts, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        row.addView(icon(c, R.drawable.ic_chevron, MUTED), new LinearLayout.LayoutParams(dp(c, 18), dp(c, 18)));
        return row;
    }

    /** A hub row that can't open yet, greyed out; its summary says why. */
    private LinearLayout offRow(Context c, int icon, String title, String summary) {
        LinearLayout row = row(c, icon, title, summary, null);
        row.setBackground(null);
        row.setOnClickListener(null);
        row.setClickable(false);
        for (int i = 0; i < row.getChildCount(); i++)
            row.getChildAt(i).setAlpha(0.4f);
        return row;
    }

    /** Adds a row to the hub's card, sharing its height with the others, after a divider if not the first. */
    private static void addRow(LinearLayout rows, View row) {
        if (rows.getChildCount() > 0)
            rows.addView(divider(rows.getContext()));
        rows.addView(row, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
    }

    private static View divider(Context c) {
        View line = new View(c);
        line.setBackgroundColor(DIVIDER);
        line.setLayoutParams(new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(c, 1)));
        return line;
    }

    private static ImageView icon(Context c, int drawable, int color) {
        ImageView v = new ImageView(c);
        v.setImageResource(drawable);
        v.setImageTintList(ColorStateList.valueOf(color));
        return v;
    }

    /**
     * A page of the launch screen: Back, its title and its action (if any) at the top, its content in a
     * card below.
     */
    private View page(Context c, boolean installed) {
        ImageButton back = new ImageButton(c);
        back.setImageResource(R.drawable.ic_back);
        back.setImageTintList(ColorStateList.valueOf(TEXT));
        back.setBackground(new RippleDrawable(ColorStateList.valueOf(RIPPLE), circle(CARD), null));
        back.setContentDescription("Back");
        back.setOnClickListener(v -> openPage(Page.HUB));
        LinearLayout top = new LinearLayout(c);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(back, new LinearLayout.LayoutParams(dp(c, 44), dp(c, 44)));

        LinearLayout card = card(c);
        String title;
        Button help = null, action = null;
        switch (page) {
            case GAME_FILES:
                title = "Game files";
                gameFilesPage(c, card, installed);
                action = button(c, installed ? "Add DLC" : "Import game", BUTTON, TEXT);
                action.setOnClickListener(b -> pickFiles());
                break;
            case MODS:
                title = "Mods";
                modsPage(c, card);
                help = helpButton(c, CARD, "How to get mods", this::explainMods);
                action = button(c, "Add mods", BUTTON, TEXT);
                action.setOnClickListener(b -> pickMods());
                break;
            case SAVE_FILE:
                title = "Save file";
                saveFilePage(c, card);
                break;
            default:
                title = "Display";
                displayPage(c, card);
        }
        TextView heading = heading(c, title);
        heading.setTextSize(22);
        LinearLayout.LayoutParams fill = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1);
        fill.leftMargin = dp(c, 12);
        top.addView(heading, fill);
        if (help != null) {
            LinearLayout.LayoutParams round = new LinearLayout.LayoutParams(dp(c, 44), dp(c, 44));
            round.rightMargin = dp(c, 12);
            top.addView(help, round);
        }
        if (action != null) {
            action.setMinWidth(dp(c, 170));
            top.addView(action, wrap());
        }
        ScrollView body = new ScrollView(c);   // as tall as its content, up to the screen: then it scrolls
        body.setBackground(rounded(c));
        body.setClipToOutline(true);
        body.addView(card);

        LinearLayout layout = new LinearLayout(c);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setBackgroundColor(BACKGROUND);
        layout.setPadding(dp(c, 24), dp(c, 16), dp(c, 24), dp(c, 16));
        layout.addView(top, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams under = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        under.topMargin = dp(c, 14);
        layout.addView(body, under);
        return layout;
    }

    /** A round button's background. */
    private static GradientDrawable circle(int color) {
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(color);
        return circle;
    }

    /** A round "?" on a `fill` circle; `description` is what TalkBack reads. */
    private static Button helpButton(Context c, int fill, String description, Runnable onClick) {
        Button help = new Button(c);
        help.setText("?");
        help.setTextSize(20);
        help.setTextColor(TEXT);
        help.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        help.setMinWidth(0);
        help.setMinimumWidth(0);
        help.setMinHeight(0);
        help.setMinimumHeight(0);
        help.setPadding(0, 0, 0, 0);
        help.setBackground(new RippleDrawable(ColorStateList.valueOf(RIPPLE), circle(fill), null));
        help.setContentDescription(description);
        help.setOnClickListener(b -> onClick.run());
        return help;
    }

    /** The Mods page's "?": how mods get onto the phone, from the Steam Workshop or from a site. */
    private void explainMods() {
        String subscribed = "If the game is installed on the PC, it can take the mods you subscribed to.";
        String message = "Add mods takes zip, 7z or RAR files, with one or more mods in each.\n\n"
                + "From the Steam Workshop (a Windows PC with Steam; the game doesn't need to be installed there):\n"
                + "•  Run get-steam-mods.bat from the Releases page while Steam is running and logged in.\n"
                + "•  " + subscribed + " Else, paste the Workshop links of the mods you want, one per line, "
                + "then an empty line.\n"
                + "•  It downloads them through Steam and packs them into darkest-dungeon-mods.zip next to it. "
                + "Copy that zip to the phone and pick it with Add mods.\n\n"
                + "From Nexus Mods and other sites: download the mod's file, on the phone or on a PC and copy it "
                + "over, and pick it with Add mods. Archives with a password or split into parts need to be "
                + "unpacked on a PC and zipped again.\n\n"
                + "Adding a mod that is already installed replaces it, so a newer version updates it.";
        SpannableString text = new SpannableString(message);
        int at = message.indexOf(subscribed);
        text.setSpan(new StyleSpan(Typeface.BOLD), at, at + subscribed.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Getting mods")
                .setMessage(text)
                .setNeutralButton("Releases page", (d, w) -> startActivity(new Intent(Intent.ACTION_VIEW,
                        Uri.parse("https://github.com/KatayR/darkest-dungeon-porter/releases"))))
                .setNegativeButton("Close", null)
                .show();
    }

    /** Game files: what is imported, or what the import takes while the game is missing. */
    private void gameFilesPage(Context c, LinearLayout card, boolean installed) {
        if (installed) {
            TextView title = text(c, "Imported", 12, MUTED);
            title.setAllCaps(true);
            title.setLetterSpacing(0.1f);
            card.addView(title);
            List<String> imported = imported();
            for (int i = 0; i < imported.size(); i++) {
                TextView item = text(c, "✓  " + imported.get(i), 16, TEXT);
                if (i > 0)   // the DLCs, after the game
                    item.setTypeface(null, Typeface.ITALIC);
                card.addView(item, below(c, 4));
            }
            card.addView(text(c, "Pick one or more of GOG's DLC installers.", 14, MUTED), below(c, 16));
        } else {
            card.addView(text(c, "Pick one of these:", 14, MUTED));
            card.addView(source(c, "GOG's Linux installer", "darkest_dungeon_…_linux_….sh"), below(c, 4));
            card.addView(source(c, "The Steam zip", "darkest-dungeon-steam.zip"), below(c, 4));
            card.addView(text(c, "For GOG, DLC installers can be picked together with the game. "
                    + "The Steam zip already has your DLCs.", 14, MUTED), below(c, 8));
        }
    }

    /** Mods: each installed mod by its title, two to a line. */
    private void modsPage(Context c, LinearLayout card) {
        List<Mod> mods = installedMods();
        if (mods.isEmpty())
            card.addView(text(c, "None yet. Add takes zip, 7z or RAR files with one or more mods in them.", 14, MUTED));
        for (int i = 0; i < mods.size(); i += 2) {
            if (i > 0)
                card.addView(divider(c));
            LinearLayout pair = new LinearLayout(c);
            for (int j = i; j < i + 2; j++) {
                TextView t = text(c, j < mods.size() ? mods.get(j).title : "", 16, TEXT);
                t.setPadding(0, dp(c, 10), 0, dp(c, 10));
                LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1);
                if (j == i)
                    half.rightMargin = dp(c, 32);
                pair.addView(t, half);
            }
            card.addView(pair, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));
        }
    }

    /** Save file: Import and Export side by side (Export only once there are saves), then the campaigns. */
    private void saveFilePage(Context c, LinearLayout card) {
        LinearLayout buttons = new LinearLayout(c);
        Button importSaves = button(c, "Import", BUTTON, TEXT);
        importSaves.setOnClickListener(b -> askImportSaves());
        Button exportSaves = button(c, "Export", BUTTON, TEXT);
        exportSaves.setOnClickListener(b -> pickExportFile());
        boolean hasSaves = hasSaves();
        exportSaves.setEnabled(hasSaves);
        if (!hasSaves)
            exportSaves.setTextColor(MUTED);
        for (Button b : new Button[] { importSaves, exportSaves }) {
            LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1);
            if (b == importSaves)
                half.rightMargin = dp(c, 8);
            buttons.addView(b, half);
        }
        card.addView(buttons, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        if (!hasSaves)
            card.addView(text(c, "No saves on this phone yet.", 14, MUTED), below(c, 12));
        else
            campaigns(c, card);
    }

    /**
     * Each campaign in the saves, a line each: its hamlet's name, then its week, play time and when it
     * was last saved (from profile_<n>/persist.game.json and persist.campaign_log.json, see SaveFile). A
     * profile without a hamlet (the Butcher's Circus) or that can't be read is left out.
     */
    private void campaigns(Context c, LinearLayout card) {
        File[] profiles = savesDir().listFiles(f -> f.getName().matches("profile_\\d+"));
        if (profiles == null)
            return;
        Arrays.sort(profiles, Comparator.comparingInt(f -> Integer.parseInt(f.getName().substring(8))));
        LinearLayout list = new LinearLayout(c);
        list.setOrientation(LinearLayout.VERTICAL);
        for (File profile : profiles) {
            File gameFile = new File(profile, "persist.game.json"), logFile = new File(profile, "persist.campaign_log.json");
            if (!gameFile.isFile())
                continue;
            String name;
            List<String> facts = new ArrayList<>();
            try {
                SaveFile game = new SaveFile(gameFile);
                name = game.string("base_root.estatename");
                if (name == null || name.isEmpty())
                    continue;
                int week = logFile.isFile() ? new SaveFile(logFile).integer("base_root.total_weeks", -1) : -1;
                if (week >= 0)
                    facts.add("Week " + week);
                float seconds = game.decimal("base_root.totalelapsed", -1);
                if (seconds >= 0)
                    facts.add(seconds >= 3600 ? (int) (seconds / 3600) + " h played" : (int) (seconds / 60) + " min played");
                String saved = game.string("base_root.date_time");
                if (saved != null)
                    facts.add("Last saved " + savedAt(saved));
            } catch (IOException e) {
                Log.w(TAG, "unreadable save in " + profile, e);
                continue;
            }
            if (list.getChildCount() > 0)
                list.addView(divider(c));
            LinearLayout row = new LinearLayout(c);
            row.setPadding(0, dp(c, 10), 0, dp(c, 10));
            TextView title = text(c, name, 16, TEXT);
            title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            row.addView(title, wrap());
            TextView details = text(c, String.join(" · ", facts), 14, MUTED);
            details.setSingleLine();
            details.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams rest = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1);
            rest.leftMargin = dp(c, 16);
            row.addView(details, rest);
            list.addView(row, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(c, 8);
        if (list.getChildCount() > 0)
            card.addView(list, lp);
    }

    /** A save's date_time ("2026-10-23 20:40:49") as "23 Oct 2026, 20:40"; as it is if it doesn't parse. */
    private static String savedAt(String dateTime) {
        try {
            return LocalDateTime.parse(dateTime, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US))
                    .format(DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", Locale.US));
        } catch (DateTimeParseException e) {
            return dateTime;
        }
    }

    /** Display: the resolution and frame rate, each kept as soon as it is picked. */
    private void displayPage(Context c, LinearLayout card) {
        SharedPreferences prefs = getPreferences(MODE_PRIVATE);
        Spinner scales = dropdown(c, this::resolution, RESOLUTIONS, preferredResolution());
        scales.setOnItemSelectedListener(keep(prefs, "resolution", RESOLUTIONS));
        Spinner rates = dropdown(c, f -> f + " FPS", FPS, prefs.getInt("fps", FPS[0]));
        rates.setOnItemSelectedListener(keep(prefs, "fps", FPS));
        card.addView(text(c, "Resolution (lower saves battery)", 14, MUTED));
        card.addView(scales, below(c, 4));
        card.addView(text(c, "Screen uses the display's resolution. The game normally adds its own 16:9 bars.",
                13, MUTED), below(c, 8));
        CheckBox stretch = new CheckBox(c);
        stretch.setText("Stretch image to fill screen");
        stretch.setChecked(prefs.getBoolean("stretchImage", false));
        stretch.setOnCheckedChangeListener((b, checked) ->
                prefs.edit().putBoolean("stretchImage", checked).apply());
        card.addView(stretch, below(c, 8));
        card.addView(text(c, "Unchecked: keep black bars and correct proportions. Checked: stretch the original "
                + "layout to fill the display. Applied on the next launch.", 13, MUTED), below(c, 4));
        card.addView(text(c, "Frame rate (lower saves battery)", 14, MUTED), below(c, 16));
        card.addView(rates, below(c, 4));
    }

    /** Keeps a dropdown's pick among `values` in the preferences under `key`. */
    private static AdapterView.OnItemSelectedListener keep(SharedPreferences prefs, String key, int[] values) {
        return new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                prefs.edit().putInt(key, values[position]).apply();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        };
    }

    private static int encode(int aspect, int scale) {
        return aspect * 1000 + scale;
    }

    private static int optionAspect(int option) {
        return option / 1000;
    }

    private static int optionScale(int option) {
        return option % 1000;
    }

    /** "16:9 · 100% (2184 × 1228)" or "Screen · 100% (2184 × 1968)": the render size on this screen. */
    private String resolution(int option) {
        int[] game = gameSize(option, 0);
        String aspect = optionAspect(option) == SCREEN ? "Screen" : "16:9";
        return aspect + " · " + optionScale(option) + "% (" + game[0] + " × " + game[1] + ")";
    }

    /** The saved resolution, or the one closest to the old fixed "height" setting (which it replaces). */
    private int preferredResolution() {
        SharedPreferences prefs = getPreferences(MODE_PRIVATE);
        int option = prefs.getInt("resolution", 0);
        if (option > 0)
            return option;
        int scale = prefs.getInt("scale", 0);
        if (scale <= 0) {
            int oldHeight = prefs.getInt("height", 0);
            int[] window = windowSize();
            scale = oldHeight > 0
                    ? ScreenResolution.nearestScale(oldHeight, window[0], window[1], SCALES)
                    : DEFAULT_SCALE;
        }
        option = encode(FIT_16_9, scale);
        prefs.edit().putInt("resolution", option).remove("scale").remove("height").apply();
        return option;
    }

    /** The window's size in pixels: the root view's once it is laid out, WindowMetrics before that. */
    private int[] windowSize() {
        if (gameRoot != null && gameRoot.getWidth() >= 2 && gameRoot.getHeight() >= 2)
            return new int[] { gameRoot.getWidth(), gameRoot.getHeight() };
        Rect bounds = getWindowManager().getCurrentWindowMetrics().getBounds();
        return new int[] { bounds.width(), bounds.height() };
    }

    private int[] gameSize(int option, int fixedHeight) {
        int[] window = windowSize();
        int aspect = fixedHeight > 0 ? FIT_16_9 : optionAspect(option);
        return ScreenResolution.game(window[0], window[1], optionScale(option), fixedHeight, aspect);
    }

    private int[] viewSize(int option) {
        int[] window = windowSize();
        int aspect = stretchImage ? SCREEN : fixedHeight > 0 ? FIT_16_9 : optionAspect(option);
        return ScreenResolution.view(window[0], window[1], aspect);
    }

    /** Display refreshes per game frame: each frame stays up for whole refreshes (see FPS). */
    private int refreshesFor(int fps) {
        return Math.max(1, Math.round(getDisplay().getRefreshRate() / fps));
    }

    /** The APK's versionName, as build.gradle sets it. */
    private String versionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {   // the running app's own package is always there
            throw new IllegalStateException(e);
        }
    }

    /** What is imported: the game (GOG's or Steam's) and its DLCs; empty while the game is missing. */
    private List<String> imported() {
        List<String> names = new ArrayList<>();
        if (!gameBinary().exists())
            return names;
        names.add(gogGame() ? "Darkest Dungeon (GOG)" : "Darkest Dungeon (Steam)");
        String[] dlcs = new File(gameDir(), "dlc").list();
        if (dlcs != null) {
            Arrays.sort(dlcs);
            for (String dlc : dlcs)
                names.add(dlcName(dlc));
        }
        return names;
    }

    /** Whether the imported game is GOG's (else Steam's). */
    private boolean gogGame() {
        return new File(gameDir(), "goggame-1450711444.info").exists();
    }

    /** The name of the DLC in dlc/<id>_<key>; an unknown key is shown with its words capitalised. */
    private static String dlcName(String folder) {
        String key = folder.replaceFirst("^\\d+_", "");
        switch (key) {
            case "musketeer": return "The Musketeer";
            case "crimson_court": return "The Crimson Court";
            case "shieldbreaker": return "The Shieldbreaker";
            case "color_of_madness": return "The Color of Madness";
            case "arena_mp": return "The Butcher's Circus";
            case "fires_edge": return "The Fire's Edge";
        }
        StringBuilder s = new StringBuilder();
        for (String word : key.split("_"))
            if (!word.isEmpty())
                s.append(s.length() > 0 ? " " : "").append(Character.toUpperCase(word.charAt(0))).append(word.substring(1));
        return s.toString();
    }

    /** A dropdown of the values' labels; `selected` (else the first) is shown. */
    private static Spinner dropdown(Context c, IntFunction<String> label, int[] values, int selected) {
        String[] labels = new String[values.length];
        int shown = 0;
        for (int i = 0; i < values.length; i++) {
            labels[i] = label.apply(values[i]);
            if (values[i] == selected)
                shown = i;
        }
        ArrayAdapter<String> adapter = new ArrayAdapter<String>(c, android.R.layout.simple_spinner_item, labels) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {   // the closed dropdown
                TextView t = (TextView) super.getView(position, convertView, parent);
                t.setTextSize(16);
                t.setTextColor(TEXT);
                t.setPadding(0, t.getPaddingTop(), t.getPaddingRight(), t.getPaddingBottom());
                return t;
            }
        };
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        Spinner spinner = new Spinner(c);
        spinner.setAdapter(adapter);
        spinner.setSelection(shown);
        return spinner;
    }

    private static int dp(Context c, float dp) {
        return Math.round(dp * c.getResources().getDisplayMetrics().density);
    }

    private static LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    /** Wrapped, `dp` below the view before it. */
    private static LinearLayout.LayoutParams below(Context c, float dp) {
        LinearLayout.LayoutParams lp = wrap();
        lp.topMargin = dp(c, dp);
        return lp;
    }

    private static TextView text(Context c, String text, float sp, int color) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setLineSpacing(0, 1.1f);
        return t;
    }

    /** A bullet naming something the import takes, with its file name in monospace under it. */
    private static LinearLayout source(Context c, String what, String file) {
        LinearLayout item = new LinearLayout(c);
        item.setOrientation(LinearLayout.VERTICAL);
        item.setPadding(dp(c, 8), 0, 0, 0);
        item.addView(text(c, "•  " + what, 14, TEXT));
        TextView name = text(c, file, 13, MUTED);
        name.setTypeface(Typeface.MONOSPACE);
        name.setPadding(dp(c, 18), 0, 0, 0);
        item.addView(name);
        return item;
    }

    private static TextView heading(Context c, String text) {
        TextView t = text(c, text, 20, TEXT);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    private static Button button(Context c, String text, int background, int color) {
        Button b = new Button(c);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(16);
        b.setTextColor(color);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setBackgroundTintList(ColorStateList.valueOf(background));
        b.setMinWidth(dp(c, 200));
        return b;
    }

    /** A card's content: views stacked from the top, left-aligned. */
    private static LinearLayout card(Context c) {
        LinearLayout card = new LinearLayout(c);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(c, 20), dp(c, 12), dp(c, 20), dp(c, 12));
        return card;
    }

    /** A card's background: a rounded panel. */
    private static GradientDrawable rounded(Context c) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(CARD);
        background.setCornerRadius(dp(c, 16));
        return background;
    }

    private static LinearLayout column(Context c) {
        LinearLayout layout = new LinearLayout(c);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setGravity(Gravity.CENTER);
        return layout;
    }

    /** The system file picker, for one or more installers or zips. */
    private void pickFiles() {
        startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), PICK_INSTALLER);
    }

    /** The system file picker, for one or more archives of mods. */
    private void pickMods() {
        startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), PICK_MODS);
    }

    /** What the save import takes and where to get it, then the system file picker for the zip. */
    private void askImportSaves() {
        String message = "Pick a zip of a Darkest Dungeon save folder, the folder that holds profile_0, "
                + "profile_1 and so on. The folder can be anywhere inside the zip.\n\n"
                + "From a Windows PC:\n"
                + "•  GOG: run get-saves.bat from the Releases page. It zips Documents\\Darkest into "
                + "darkest-dungeon-saves.zip next to it.\n"
                + "•  Steam: drop the folder Steam\\userdata\\<number>\\262060\\remote onto get-saves.bat.\n"
                + "•  Or zip the save folder yourself.\n\n"
                + "A zip made by Export works too. The game options on this phone are kept."
                + (hasSaves() ? "\n\nThis replaces the saves on this phone. Export them first to keep a copy." : "");
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Import saves")
                .setMessage(message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("Pick zip", (d, w) -> startActivityForResult(
                        new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"),
                        IMPORT_SAVES))
                .show();
    }

    /** The system file picker, for where the exported saves go. */
    private void pickExportFile() {
        startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/zip")
                .putExtra(Intent.EXTRA_TITLE, "darkest-dungeon-saves-" + LocalDate.now() + ".zip"), EXPORT_SAVES);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (resultCode != RESULT_OK || data == null)
            return;
        if (requestCode == IMPORT_SAVES && data.getData() != null)
            saveTask("Importing saves.", "Saves imported", "Couldn't import saves", () -> unpackSaves(data.getData()));
        if (requestCode == EXPORT_SAVES && data.getData() != null)
            saveTask("Exporting saves.", "Saves exported", "Couldn't export saves", () -> exportSaves(data.getData()));
        if (requestCode != PICK_INSTALLER && requestCode != PICK_MODS)
            return;
        List<Uri> files = new ArrayList<>();
        if (data.getClipData() != null)   // several files picked
            for (int i = 0; i < data.getClipData().getItemCount(); i++)
                files.add(data.getClipData().getItemAt(i).getUri());
        else if (data.getData() != null)
            files.add(data.getData());
        if (files.isEmpty())
            return;
        if (requestCode == PICK_MODS)
            saveTask("Adding mods.", "Mods added", "Couldn't add mods", () -> unpackMods(files));
        else
            importGame(files);
    }

    /** The message with a progress bar under it, in place of the launch screen while work runs. */
    private ProgressBar progressScreen(String message) {
        Context c = new ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault);
        ProgressBar bar = new ProgressBar(c, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setProgressTintList(ColorStateList.valueOf(ACCENT));
        bar.setIndeterminateTintList(ColorStateList.valueOf(ACCENT));
        LinearLayout layout = column(c);
        layout.setBackgroundColor(BACKGROUND);
        layout.addView(text(c, message, 16, TEXT), wrap());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(c, 360), LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(c, 16);
        layout.addView(bar, lp);
        setContentView(layout);
        return bar;
    }

    /**
     * Runs a save import or export, or a mod import, on a background thread behind a progress screen
     * (so Play can't start the game meanwhile), then opens the launch screen with its message, or with
     * why it failed.
     */
    private void saveTask(String busy, String doneTitle, String failedTitle, Callable<String> task) {
        progressScreen(busy).setIndeterminate(true);
        new Thread(() -> {
            try {
                String message = task.call();
                handler.post(() -> showLaunchScreen(doneTitle, message));
            } catch (Exception e) {
                Log.e(TAG, failedTitle, e);
                String why = e.getMessage() != null ? e.getMessage() : e.toString();
                handler.post(() -> showLaunchScreen(failedTitle, why));
            }
        }).start();
    }

    /** Unpacks the picked installers or zips on a background thread, showing the progress. */
    private void importGame(List<Uri> files) {
        ProgressBar bar = progressScreen("Importing. Please keep the app open until this finishes.");
        new Thread(() -> {
            try {
                String note = unpackGame(files, percent -> handler.post(() -> bar.setProgress(percent)));
                handler.post(() -> showLaunchScreen("Already imported", note));
            } catch (Exception e) {
                Log.e(TAG, "import failed", e);
                String why = e.getMessage() != null ? e.getMessage() : e.toString();
                handler.post(() -> showLaunchScreen("Couldn't import", why));
            }
        }).start();
    }

    /** Starts the game; `gameArgs`, if not null, are its launch options (DD_GAME_ARGS). */
    private void start(int option, int fps, String gameArgs) {
        start(option, fps, gameArgs, 0);
    }

    /** Starts the game; `fixedHeight` (the debug "height" extra) overrides the resolution when above 0. */
    private void start(int option, int fps, String gameArgs, int fixedHeight) {
        resolution = option;
        this.fixedHeight = fixedHeight;
        frameRate = fps;
        stretchImage = getPreferences(MODE_PRIVATE).getBoolean("stretchImage", false);
        int[] game = gameSize(option, fixedHeight);
        gameW = game[0];
        gameH = game[1];
        int[] shown = viewSize(option);
        viewW = shown[0];
        viewH = shown[1];
        Log.i(TAG, "Play: " + gameW + "x" + gameH + " at " + fps + " FPS ("
                + (fixedHeight > 0 ? "fixed height " + fixedHeight : resolution(option))
                + (gameArgs != null ? ", " + gameArgs : "") + ")");
        SharedPreferences prefs = getPreferences(MODE_PRIVATE);
        touchMode = prefs.getBoolean("touch", false);
        holdRightClick = prefs.getBoolean("holdRightClick", true);
        touchCursor = prefs.getBoolean("touchCursor", true);
        walkButtons = prefs.getBoolean("walkButtons", true);
        view = new GameView(this);
        view.setLayoutParams(new FrameLayout.LayoutParams(viewW, viewH, Gravity.CENTER));
        view.getHolder().setFixedSize(gameW, gameH);
        view.getHolder().addCallback(this);
        view.setOnTouchListener((v, e) -> onTouch(e));
        achievements = new Achievements(prefs, new File(gameDir(), "localization/achievements.string_table.xml"));
        achievements.addSaves(savesDir());   // done before: loading a campaign reports them again
        FrameLayout layout = new FrameLayout(this);
        layout.setBackgroundColor(0xFF000000);   // the bars beside a 16:9 game on a narrower screen
        layout.addView(view);
        layout.addView(shiftButton());   // over the game, not moved by panAboveKeyboard
        layout.addView(walkLeft = walkButton("◀︎", KeyEvent.KEYCODE_DPAD_LEFT, Gravity.START));
        layout.addView(walkRight = walkButton("▶︎", KeyEvent.KEYCODE_DPAD_RIGHT, Gravity.END));
        layout.addView(controlsCard());
        layout.addView(achievementsButton());
        layout.addView(achievementsList());
        layout.addView(popup());
        setContentView(layout);
        gameRoot = layout;
        layout.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            int w = right - left, h = bottom - top;
            if (gameStarted && (w != lastRootW || h != lastRootH)) {
                lastRootW = w;
                lastRootH = h;
                handler.post(this::applyScreenLayout);
            }
        });
        // the keyboard (and the bars that may show with it) cover the game rather than resizing it;
        // panAboveKeyboard moves it instead
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
        getWindow().setDecorFitsSystemWindows(false);
        view.setOnApplyWindowInsetsListener((v, insets) -> {
            panAboveKeyboard(insets.getInsets(WindowInsets.Type.ime()).bottom);
            return insets;
        });

        String socket = "ddport." + android.os.Process.myPid();
        int refreshes = refreshesFor(fps);
        if (nativeStart(this, socket, gameW, gameH, refreshes) != 0) {
            Log.e(TAG, "cannot start the frame receiver");
            return;
        }
        gameStarted = true;
        nativeSetPaused(!activityResumed);
        lastRootW = layout.getWidth();
        lastRootH = layout.getHeight();
        lastRefreshes = refreshes;
        applyScreenLayout();   // the laid-out size may differ from WindowMetrics by the bars
        nativeShowCursor(!touchMode || touchCursor);
        inputManager = getSystemService(InputManager.class);
        inputManager.registerInputDeviceListener(padListener, handler);
        checkPads();
        startGame(socket, gameArgs);
    }

    /**
     * Fits the game to the current window: a 16:9 band with black bars, or the whole window for the
     * Screen resolution, and a render size that is the chosen percentage of that. Called at start,
     * after a fold/unfold or a window resize, and on a display change.
     */
    private void applyScreenLayout() {
        if (!gameStarted || view == null)
            return;
        int[] window = windowSize();
        int[] game = gameSize(resolution, fixedHeight);
        int[] shown = viewSize(resolution);
        boolean gameChanged = game[0] != gameW || game[1] != gameH;
        boolean viewChanged = shown[0] != viewW || shown[1] != viewH;
        int refreshes = refreshesFor(frameRate);
        if (!gameChanged && !viewChanged && refreshes == lastRefreshes)
            return;
        if (viewChanged) {
            viewW = shown[0];
            viewH = shown[1];
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) view.getLayoutParams();
            lp.width = viewW;
            lp.height = viewH;
            view.setLayoutParams(lp);
        }
        if (gameChanged) {
            gameW = game[0];
            gameH = game[1];
            view.getHolder().setFixedSize(gameW, gameH);
        }
        if (gameChanged || refreshes != lastRefreshes) {
            lastRefreshes = refreshes;
            nativeSetResolution(gameW, gameH, refreshes);
        }
        Log.i(TAG, "screen " + window[0] + "x" + window[1] + ": game " + gameW + "x" + gameH
                + " shown at " + viewW + "x" + viewH + ", " + refreshes + " refreshes per frame");
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        hideSystemBars();
        if (gameStarted)
            handler.post(this::applyScreenLayout);
    }

    private void hideSystemBars() {
        WindowInsetsController c = getWindow().getInsetsController();
        if (c != null) {
            c.hide(WindowInsets.Type.systemBars());
            c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus)
            hideSystemBars();
    }

    private boolean debuggable() {
        return (getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
    }

    private void startGame(String socket, String gameArgs) {
        File home = getFilesDir();
        String nativeDir = getApplicationInfo().nativeLibraryDir;
        try {
            long t0 = SystemClock.elapsedRealtime();
            extractAssets("x64lib", new File(home, "x64lib"));
            if (!gameBinary().exists()) {
                Log.e(TAG, "game data missing: import it from the launch screen");
                return;
            }
            long t1 = SystemClock.elapsedRealtime();
            renameModFolders();
            long t2 = SystemClock.elapsedRealtime();
            File mirror = mirrorGame(gameDir(), new File(home, "game"));
            Log.i(TAG, "before the game: assets " + (t1 - t0) + " ms, mod folders " + (t2 - t1) + " ms, mirror "
                    + (SystemClock.elapsedRealtime() - t2) + " ms");
            ProcessBuilder pb = new ProcessBuilder(nativeDir + "/libddhost.so");
            pb.environment().put("DD_GAME_DIR", mirror.getAbsolutePath());
            pb.environment().put("DD_HOME", home.getAbsolutePath());
            pb.environment().put("DD_NATIVE_DIR", nativeDir);
            pb.environment().put("DD_SOCKET", socket);
            pb.environment().put("LD_LIBRARY_PATH", nativeDir);
            if (stretchImage)
                pb.environment().put("DD_STRETCH_IMAGE", "1");
            if (gameArgs != null)
                pb.environment().put("DD_GAME_ARGS", gameArgs);
            if (debuggable())
                pb.environment().put("DD_BENCH", "1");   // ddglue's load-time timeline (tag ddbench)
            pb.redirectErrorStream(true);
            pb.redirectOutput(new File(home, "dd.log"));
            gameProcess = pb.start();
            Log.i(TAG, "game process started");
            new Thread(() -> {
                try {
                    int code = gameProcess.waitFor();
                    Log.i(TAG, "game process exited with " + code);
                    // ddview serves one game per process: its socket and threads last until the
                    // process ends, which Android delays after an activity finishes, and Play in
                    // that process again couldn't listen on the socket. So the app process ends
                    // with the game, at once, and the next launch starts afresh.
                    handler.post(() -> {
                        finish();
                        android.os.Process.killProcess(android.os.Process.myPid());
                    });
                } catch (InterruptedException ignored) {
                }
            }).start();
        } catch (Exception e) {
            Log.e(TAG, "cannot start the game", e);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        activityResumed = true;
        if (gameStarted)
            nativeSetPaused(false);
    }

    @Override
    protected void onPause() {
        activityResumed = false;
        if (gameStarted) {
            holdShift(false);
            holdWalk(0);
            releaseMouse();
            nativeSetPaused(true);
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (inputManager != null)
            inputManager.unregisterInputDeviceListener(padListener);
        if (gameProcess != null)
            gameProcess.destroy();
        super.onDestroy();
    }

    // ---- surface ----
    @Override
    public void surfaceCreated(SurfaceHolder holder) {
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        nativeSetSurface(holder.getSurface());
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        nativeSetSurface(null);
        holdShift(false);   // nothing stays held while the game is away
        holdWalk(0);
        releaseMouse();
    }

    // ---- input ----
    private static final long TAP_MS = 200;       // longer than this is not a tap
    private static final float TAP_SLOP = 12;     // moving more than this (view pixels) is not a tap
    private static final float SPEED = 1.0f;      // cursor speed: game pixels per view pixel, scaled below
    private static final float PINCH_DP = 64;     // two fingers moving this much further apart or closer: a pinch
    private static final long LOGS_HOLD_MS = 2000;   // four fingers held this long: send the logs
    private float lastX, lastY, travel;
    private float pinchStart;                     // how far apart two fingers were when the second went down
    private long downTime, lastTapUp;
    private int maxFingers;
    private int finger;                           // touch mode: the pointer id of the first finger down
    private boolean dragging;                     // touch holds the left button down (see releaseMouse)
    private boolean pressDue;                     // touch mode: the first finger is down alone, not pressed yet
    private boolean pinched;
    private final Runnable held = () -> {         // touch mode: the finger stayed down, still (see touch)
        if (!pressDue)
            return;
        if (holdRightClick) {
            pressDue = false;                     // the rest of this touch does nothing
            nativeButton(3, true);                // a right click
            nativeButton(3, false);               // the game side keeps it pressed long enough
        } else
            press();
    };

    private boolean onTouch(MotionEvent e) {
        int action = e.getActionMasked();
        if (debuggable() && action != MotionEvent.ACTION_MOVE)   // the load-time timeline (see ddglue's ddbench)
            Log.i(TAG, "touch " + MotionEvent.actionToString(action) + " at " + (int) e.getX(e.getActionIndex())
                    + "," + (int) e.getY(e.getActionIndex()) + ", " + e.getPointerCount() + " finger(s)");
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP || action == MotionEvent.ACTION_CANCEL)
            handler.removeCallbacks(sendLogs);         // a finger lifted before the four were held long enough
        if (touchMode)
            touch(e);
        else
            trackpad(e);
        return true;
    }

    /**
     * Trackpad mode: one finger moves the cursor, a tap clicks, a two-finger tap right-clicks, tap then
     * hold drags.
     */
    private void trackpad(MotionEvent e) {
        View v = view != null ? view : getWindow().getDecorView();
        float scale = SPEED * gameW / Math.max(1, v.getWidth());
        switch (e.getActionMasked()) {
        case MotionEvent.ACTION_DOWN:
            touchStarts(e);
            // tap then touch again quickly: hold the button down and drag
            if (downTime - lastTapUp < TAP_MS) {
                dragging = true;
                nativeButton(1, true);
            }
            break;
        case MotionEvent.ACTION_POINTER_DOWN:
            fingerAdded(e);
            break;
        case MotionEvent.ACTION_MOVE:
            if (e.getPointerCount() == 1) {
                float dx = e.getX() - lastX, dy = e.getY() - lastY;
                travel += Math.abs(dx) + Math.abs(dy);
                nativeMoveCursor(dx * scale, dy * scale);
            } else
                pinch(e);
            lastX = e.getX();
            lastY = e.getY();
            break;
        case MotionEvent.ACTION_UP:
            boolean tap = e.getEventTime() - downTime < TAP_MS && travel < TAP_SLOP && !pinched;
            if (dragging) {
                dragging = false;
                nativeButton(1, false);
            } else if (tap) {
                int button = maxFingers >= 2 ? 3 : 1;   // two-finger tap = right click
                nativeButton(button, true);
                nativeButton(button, false);           // the game side keeps it pressed long enough
                lastTapUp = button == 1 ? e.getEventTime() : 0;
                if (textInput)
                    showKeyboard(true);                // back after Back hid it
            }
            break;
        case MotionEvent.ACTION_POINTER_UP:
            // a finger lifted: continue moving from wherever the remaining one is
            int keep = e.getActionIndex() == 0 ? 1 : 0;
            lastX = e.getX(keep);
            lastY = e.getY(keep);
            break;
        case MotionEvent.ACTION_CANCEL:
            releaseMouse();
            break;
        }
    }

    /**
     * Touch mode: the finger is the mouse. The cursor goes under it; a tap clicks, and sliding presses
     * the left button where the finger touched and drags until it lifts. A right click is, as picked on
     * the controls card, either the finger held still for a long press (the system's long-press time) or
     * a two-finger tap; with two-finger taps, a finger held still for TAP_MS presses the left button
     * instead. So the press waits until the finger moves, lifts or is held, and a second finger that
     * lands first makes a two-finger gesture (right click or pinch), with no left click.
     */
    private void touch(MotionEvent e) {
        switch (e.getActionMasked()) {
        case MotionEvent.ACTION_DOWN:
            touchStarts(e);
            finger = e.getPointerId(0);
            cursorTo(e, 0);
            pressDue = true;
            handler.postDelayed(held, holdRightClick ? ViewConfiguration.getLongPressTimeout() : TAP_MS);
            break;
        case MotionEvent.ACTION_POINTER_DOWN:
            if (pressDue)
                releaseMouse();                        // not a click: a two-finger gesture
            fingerAdded(e);
            break;
        case MotionEvent.ACTION_MOVE:
            int i = e.findPointerIndex(finger);
            if (dragging && i >= 0) {
                cursorTo(e, i);                        // only the pressing finger moves the mouse
            } else if (pressDue) {
                travel += Math.abs(e.getX() - lastX) + Math.abs(e.getY() - lastY);
                if (travel >= TAP_SLOP)
                    press();                           // where the finger was, before it moves on
                cursorTo(e, 0);
            } else if (!dragging && e.getPointerCount() >= 2)
                pinch(e);
            lastX = e.getX();
            lastY = e.getY();
            break;
        case MotionEvent.ACTION_POINTER_UP:
            if (e.getPointerId(e.getActionIndex()) == finger)
                releaseMouse();                        // the pressing finger lifted; the others do nothing
            break;
        case MotionEvent.ACTION_UP:
            boolean tap = e.getEventTime() - downTime < TAP_MS && travel < TAP_SLOP && !pinched;
            boolean clicked = pressDue || dragging;
            if (pressDue)
                press();                               // a tap: a click
            if (clicked)
                releaseMouse();                        // the game side keeps it pressed long enough
            else if (tap && maxFingers >= 2 && !holdRightClick) {
                nativeButton(3, true);                 // two-finger tap = right click
                nativeButton(3, false);
            }
            if (clicked && textInput)
                showKeyboard(true);                    // back after Back hid it
            break;
        case MotionEvent.ACTION_CANCEL:
            releaseMouse();
            break;
        }
    }

    /** The first finger touches: a new gesture. */
    private void touchStarts(MotionEvent e) {
        lastX = e.getX();
        lastY = e.getY();
        travel = 0;
        maxFingers = 1;
        pinched = false;
        downTime = e.getEventTime();
    }

    /** Another finger touches. */
    private void fingerAdded(MotionEvent e) {
        maxFingers = Math.max(maxFingers, e.getPointerCount());
        if (e.getPointerCount() == 2)
            pinchStart = spread(e);
        if (e.getPointerCount() == 4)
            handler.postDelayed(sendLogs, LOGS_HOLD_MS);
    }

    /** Two fingers moved apart or together: zoom in shows the Shift button, zoom out hides it, once per touch. */
    private void pinch(MotionEvent e) {
        if (!pinched && Math.abs(spread(e) - pinchStart) > dp(this, PINCH_DP)) {
            pinched = true;
            showShiftButton(spread(e) > pinchStart);
        }
    }

    /** How far apart the first two fingers are (view pixels). */
    private static float spread(MotionEvent e) {
        return (float) Math.hypot(e.getX(1) - e.getX(0), e.getY(1) - e.getY(0));
    }

    /** Touch mode: the cursor goes under pointer i. */
    private void cursorTo(MotionEvent e, int i) {
        nativeSetCursor(e.getX(i) * gameW / view.getWidth(), e.getY(i) * gameH / view.getHeight());
    }

    /** Touch mode: the waiting press goes to the game, where the cursor is. */
    private void press() {
        handler.removeCallbacks(held);
        pressDue = false;
        dragging = true;
        nativeButton(1, true);
    }

    /**
     * Lets go of the left button if touch holds it (a trackpad drag, a touch-mode press), and drops a
     * touch-mode press not sent yet.
     */
    private void releaseMouse() {
        handler.removeCallbacks(held);
        pressDue = false;
        if (dragging) {
            dragging = false;
            nativeButton(1, false);
        }
    }

    // ---- logs for bug reports ----
    private static final long DD_LOG_MAX_BYTES = 4_000_000;   // of dd.log, the end is kept
    private static final String LOGS_EMAIL = "rasitarslan@outlook.com";   // mail apps fill it in as the receiver

    /**
     * Four fingers held: write the device details, this app's logcat (both processes; an app reads
     * only its own) and the game's dd.log into one file, and open the share sheet with it, so a
     * report needs no adb.
     */
    private final Runnable sendLogs = () -> {
        Toast.makeText(this, "Collecting logs…", Toast.LENGTH_SHORT).show();
        String header = "Darkest Dungeon Porter " + versionName() + "\n"
                + Build.MANUFACTURER + " " + Build.MODEL + " (" + Build.DEVICE + "), Android " + Build.VERSION.RELEASE
                + " (API " + Build.VERSION.SDK_INT + "), SoC " + Build.SOC_MANUFACTURER + " " + Build.SOC_MODEL + "\n"
                + "Game " + gameW + "x" + gameH + ", screen " + getWindow().getDecorView().getWidth() + "x"
                + getWindow().getDecorView().getHeight() + " at " + getDisplay().getRefreshRate() + " Hz\n";
        new Thread(() -> {
            try {
                writeLogs(header, LogProvider.file(this));
                handler.post(() -> {
                    Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain")
                            .putExtra(Intent.EXTRA_STREAM, LogProvider.URI)
                            .putExtra(Intent.EXTRA_EMAIL, new String[] { LOGS_EMAIL })
                            .putExtra(Intent.EXTRA_SUBJECT, "Darkest Dungeon Porter " + versionName() + " logs, "
                                    + Build.MANUFACTURER + " " + Build.MODEL)
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    send.setClipData(ClipData.newRawUri(LogProvider.NAME, LogProvider.URI));
                    startActivity(Intent.createChooser(send, "Send the logs"));
                });
            } catch (Exception ex) {
                Log.e(TAG, "cannot collect the logs", ex);
                handler.post(() -> Toast.makeText(this, "Couldn't collect the logs: " + ex, Toast.LENGTH_LONG).show());
            }
        }).start();
    };

    private void writeLogs(String header, File out) throws Exception {
        try (OutputStream os = new BufferedOutputStream(new FileOutputStream(out))) {
            os.write(header.getBytes(StandardCharsets.UTF_8));
            os.write("\n==== logcat ====\n".getBytes(StandardCharsets.UTF_8));
            Process logcat = new ProcessBuilder("logcat", "-d", "-v", "threadtime").redirectErrorStream(true).start();
            try (InputStream in = logcat.getInputStream()) {
                copy(in, os);
            }
            logcat.waitFor();
            File ddLog = new File(getFilesDir(), "dd.log");
            os.write(("\n==== dd.log (" + ddLog.length() + " bytes) ====\n").getBytes(StandardCharsets.UTF_8));
            if (ddLog.exists())
                try (InputStream in = new FileInputStream(ddLog)) {
                    in.skip(Math.max(0, ddLog.length() - DD_LOG_MAX_BYTES));
                    copy(in, os);
                }
        }
    }

    // Keys from hardware keyboards and from the on-screen keyboard. Held keys repeat: the game
    // repeats Backspace, Delete and the arrows itself and ignores other repeats.
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (gameW == 0) {
            ViewGroup content = findViewById(android.R.id.content);
            if (keyCode == KeyEvent.KEYCODE_BACK && page != Page.HUB && content.getChildAt(0) == launchScreen) {
                openPage(Page.HUB);   // a page of the launch screen: Back goes to the hub
                return true;
            }
            return super.onKeyDown(keyCode, event);
        }
        if (padKey(keyCode, event, true))
            return true;
        if (keyCode == KeyEvent.KEYCODE_BACK && achievementsList.getVisibility() == View.VISIBLE) {
            achievementsList.setVisibility(View.GONE);   // the list closes; the game's menu stays
            backClosedList = true;
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.getRepeatCount() == 0)   // a held Back must not toggle the menu over and over
                nativeKey(SCANCODE_ESCAPE, true);
            return true;
        }
        if (typesText(event)) {
            nativeText(event.getUnicodeChar());
            return true;
        }
        int scancode = scancode(keyCode);
        if (scancode == 0)
            return super.onKeyDown(keyCode, event);
        nativeKey(scancode, true);
        return true;
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (gameW == 0)
            return super.onKeyUp(keyCode, event);
        if (padKey(keyCode, event, false))
            return true;
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (!backClosedList)
                nativeKey(SCANCODE_ESCAPE, false);
            backClosedList = false;
            return true;
        }
        if (typesText(event))
            return true;                       // typed when it went down
        int scancode = scancode(keyCode);
        if (scancode == 0)
            return super.onKeyUp(keyCode, event);
        nativeKey(scancode, false);
        return true;
    }

    /** While the game wants text, a key that types a character sends that character, not the key. */
    private boolean typesText(KeyEvent event) {
        int c = event.getUnicodeChar();   // negative for a dead key (an accent waiting for its letter)
        return textInput && c >= 0x20 && c != 0x7f;
    }

    /** The SDL scancode (SDL_scancode.h: the USB keyboard usage IDs) of an Android key, or 0. */
    private static int scancode(int keyCode) {
        if (keyCode >= KeyEvent.KEYCODE_A && keyCode <= KeyEvent.KEYCODE_Z)
            return 4 + keyCode - KeyEvent.KEYCODE_A;
        if (keyCode >= KeyEvent.KEYCODE_1 && keyCode <= KeyEvent.KEYCODE_9)
            return 30 + keyCode - KeyEvent.KEYCODE_1;
        if (keyCode >= KeyEvent.KEYCODE_F1 && keyCode <= KeyEvent.KEYCODE_F12)
            return 58 + keyCode - KeyEvent.KEYCODE_F1;
        switch (keyCode) {
        case KeyEvent.KEYCODE_0: return 39;
        case KeyEvent.KEYCODE_ENTER: return 40;
        case KeyEvent.KEYCODE_ESCAPE: return SCANCODE_ESCAPE;
        case KeyEvent.KEYCODE_DEL: return 42;            // Backspace
        case KeyEvent.KEYCODE_TAB: return 43;
        case KeyEvent.KEYCODE_SPACE: return 44;
        case KeyEvent.KEYCODE_MINUS: return 45;
        case KeyEvent.KEYCODE_EQUALS: return 46;
        case KeyEvent.KEYCODE_LEFT_BRACKET: return 47;
        case KeyEvent.KEYCODE_RIGHT_BRACKET: return 48;
        case KeyEvent.KEYCODE_BACKSLASH: return 49;
        case KeyEvent.KEYCODE_SEMICOLON: return 51;
        case KeyEvent.KEYCODE_APOSTROPHE: return 52;
        case KeyEvent.KEYCODE_GRAVE: return 53;
        case KeyEvent.KEYCODE_COMMA: return 54;
        case KeyEvent.KEYCODE_PERIOD: return 55;
        case KeyEvent.KEYCODE_SLASH: return 56;
        case KeyEvent.KEYCODE_INSERT: return 73;
        case KeyEvent.KEYCODE_MOVE_HOME: return 74;
        case KeyEvent.KEYCODE_PAGE_UP: return 75;
        case KeyEvent.KEYCODE_FORWARD_DEL: return 76;    // Delete
        case KeyEvent.KEYCODE_MOVE_END: return 77;
        case KeyEvent.KEYCODE_PAGE_DOWN: return 78;
        case KeyEvent.KEYCODE_DPAD_RIGHT: return 79;
        case KeyEvent.KEYCODE_DPAD_LEFT: return 80;
        case KeyEvent.KEYCODE_DPAD_DOWN: return 81;
        case KeyEvent.KEYCODE_DPAD_UP: return 82;
        case KeyEvent.KEYCODE_NUMPAD_ENTER: return 88;
        case KeyEvent.KEYCODE_CTRL_LEFT: return 224;
        case KeyEvent.KEYCODE_SHIFT_LEFT: return 225;
        case KeyEvent.KEYCODE_ALT_LEFT: return 226;
        case KeyEvent.KEYCODE_CTRL_RIGHT: return 228;
        case KeyEvent.KEYCODE_SHIFT_RIGHT: return 229;
        case KeyEvent.KEYCODE_ALT_RIGHT: return 230;
        default: return 0;
        }
    }

    private static final float FIELD_MARGIN = 0.07f;   // of the screen height: kept clear around a click

    private static void tapKey(int keyCode) {
        nativeKey(scancode(keyCode), true);
        nativeKey(scancode(keyCode), false);   // the game side keeps it pressed long enough
    }

    /** Called by ddview (on its render thread) when the game starts or stops wanting text. */
    private void onTextInput(boolean on, float lastClick, float lowestClick) {
        handler.post(() -> {
            textInput = on;
            lastClickY = lastClick;
            lowestClickY = lowestClick;
            if (on)   // a new field: a fresh connection, nothing left over from the last one
                getSystemService(InputMethodManager.class).restartInput(view);
            showKeyboard(on);
        });
    }

    private void showKeyboard(boolean show) {
        InputMethodManager imm = getSystemService(InputMethodManager.class);
        if (!show)
            imm.hideSoftInputFromWindow(view.getWindowToken(), 0);
        else if (view.requestFocus())   // the keyboard only serves the focused view
            imm.showSoftInput(view, 0);
    }

    /**
     * Slides the game up so the field being typed into stays above the keyboard (`keyboard` = its
     * height, 0 when hidden). The game doesn't say where its fields are, but the player clicked the
     * field just before: as the last click (a hero's name), or a little earlier and lower down (a save
     * slot, then the dialog that follows). So the lowest recent click goes just above the keyboard, as
     * long as the last click stays on screen.
     */
    private void panAboveKeyboard(int keyboard) {
        int h = view.getHeight();
        float lowestAbove = (lowestClickY + FIELD_MARGIN) * h - (h - keyboard);   // pan that shows the lowest
        float lastAtTop = (lastClickY - FIELD_MARGIN) * h;                       // most pan that shows the last
        float pan = Math.max(0, Math.min(lowestAbove, lastAtTop));
        view.setTranslationY(textInput && keyboard > 0 ? -pan : 0);
    }

    private static final float SHIFT_Y = 2 / 3f;        // of the screen height: the Shift button's middle
    private static final float SHIFT_TALLER = 1.25f;   // the Shift button's height, of a normal button's

    /**
     * The Shift button: in the trinket inventory, the game sells the trinket clicked while Shift is
     * held. A tap holds Shift, the next releases it. It keeps its own touches (they don't move the
     * cursor or click) and never takes focus from the game view, which the keyboard types into.
     */
    private Button shiftButton() {
        Context c = new ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault);
        shiftButton = button(c, "⇧ Shift", BUTTON, TEXT);
        shiftButton.setMinWidth(dp(c, 96));
        shiftButton.setAlpha(0.85f);
        shiftButton.setFocusable(false);
        shiftButton.setVisibility(View.GONE);
        shiftButton.setOnClickListener(b -> holdShift(!shiftHeld));
        // SHIFT_TALLER times a normal button's visible height (its background has transparent insets)
        shiftButton.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
        int height = shiftButton.getMeasuredHeight();
        Insets insets = shiftButton.getBackground().getOpticalInsets();
        height += Math.round((height - insets.top - insets.bottom) * (SHIFT_TALLER - 1));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
                height, Gravity.START | Gravity.CENTER_VERTICAL);
        lp.leftMargin = dp(c, 16);
        // centred vertically, then moved down so its middle sits at SHIFT_Y
        lp.topMargin = Math.round(getResources().getDisplayMetrics().heightPixels * (SHIFT_Y - 0.5f));
        shiftButton.setLayoutParams(lp);
        return shiftButton;
    }

    /** Holds Shift down in the game (the button turns amber) or releases it. */
    private void holdShift(boolean held) {
        if (held == shiftHeld)
            return;
        shiftHeld = held;
        nativeKey(scancode(KeyEvent.KEYCODE_SHIFT_LEFT), held);
        shiftButton.setBackgroundTintList(ColorStateList.valueOf(held ? ACCENT : BUTTON));
        shiftButton.setTextColor(held ? ON_ACCENT : TEXT);
    }

    /**
     * Called by ddview (on its render thread) when the trinket inventory or the provisions open or
     * close. Shift is released with them, so it never stays held where Shift-click does something else
     * (in a dungeon, it discards an item).
     */
    private void onShiftScreen(boolean open) {
        handler.post(() -> showShiftButton(open));
    }

    /**
     * Shows or hides the Shift button; hiding it releases Shift. Besides the game's panels, a pinch does
     * this anywhere in the game: zoom in (two fingers spreading apart) shows it, zoom out hides it.
     */
    private void showShiftButton(boolean show) {
        if (!show)
            holdShift(false);
        shiftButton.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    private static final float WALK_Y = 0.435f;   // of the screen height: the walk buttons' middle, beside the party
    private static final int WALK_HELD = 0xFF4A4A53;   // a walk button while it holds its key

    /**
     * A walk button: the game walks the party while Left or Right (keyCode) is held, which touch can't
     * do. It holds the key while it is touched. Like the Shift button, it keeps its own touches and
     * never takes focus from the game view.
     */
    private Button walkButton(String arrow, int keyCode, int side) {
        Context c = new ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault);
        Button b = button(c, arrow, BUTTON, TEXT);
        b.setTextSize(22);
        b.setAlpha(0.3f);
        b.setFocusable(false);
        b.setVisibility(View.GONE);
        int key = scancode(keyCode);
        b.setOnTouchListener((v, e) -> {
            switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                holdWalk(key);
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (walkHeld == key)   // the other button may have taken over
                    holdWalk(0);
                break;
            }
            return true;
        });
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(c, 56), dp(c, 94), side | Gravity.TOP);
        lp.leftMargin = lp.rightMargin = dp(c, 8);
        lp.topMargin = Math.round(getResources().getDisplayMetrics().heightPixels * WALK_Y) - lp.height / 2;
        b.setLayoutParams(lp);
        return b;
    }

    /** Holds an arrow key down in the game (its button turns lighter), releasing the one held before; 0 releases. */
    private void holdWalk(int key) {
        if (key == walkHeld)
            return;
        if (walkHeld != 0)
            nativeKey(walkHeld, false);
        walkHeld = key;
        if (key != 0)
            nativeKey(key, true);
        int left = scancode(KeyEvent.KEYCODE_DPAD_LEFT);
        walkLeft.setBackgroundTintList(ColorStateList.valueOf(key == left ? WALK_HELD : BUTTON));
        walkRight.setBackgroundTintList(ColorStateList.valueOf(key != 0 && key != left ? WALK_HELD : BUTTON));
    }

    /**
     * Called by ddview (on its render thread) when the party can start or stop walking: in a dungeon,
     * outside a battle.
     */
    private void onWalkScreen(boolean on) {
        handler.post(() -> {
            walkScreen = on;
            showWalk();
        });
    }

    /** The walk buttons show while the party can walk, unless the controls card turned them off; a held arrow is released with them. */
    private void showWalk() {
        boolean show = walkScreen && walkButtons;
        if (!show)
            holdWalk(0);
        walkLeft.setVisibility(show ? View.VISIBLE : View.GONE);
        walkRight.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    // the pros and cons of each way to right-click in touch mode, under its buttons on the controls card
    private static final String HOLD_NOTE = "+ One finger does everything.\n"
            + "− A tap held too long right-clicks.";
    private static final String TWO_FINGER_NOTE = "+ Right-clicks at once.\n"
            + "− Takes two fingers, and right-clicks under the one that touched first.";

    /**
     * The controls card, in the top-left corner while the game's Escape menu shows its main list:
     * Trackpad or Touch (see onTouch) and, in touch mode, whether the cursor shows and how to
     * right-click, with that way's pros and cons. Like the Shift button, it keeps its own touches (also
     * between its buttons) and never takes focus from the game view.
     */
    private View controlsCard() {
        Context c = new ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault);
        LinearLayout card = card(c);
        card.setBackground(rounded(c));
        card.setVisibility(View.GONE);
        card.setOnTouchListener((v, e) -> true);
        card.addView(heading(c, "Controls"));
        LinearLayout modes = new LinearLayout(c);
        modes.addView(trackpadButton = controlsButton(c, "Trackpad", v -> setTouchMode(false)));
        modes.addView(touchButton = controlsButton(c, "Touch", v -> setTouchMode(true)));
        card.addView(modes, below(c, 4));
        LinearLayout ways = new LinearLayout(c);
        ways.addView(holdButton = controlsButton(c, "Hold", v -> setHoldRightClick(true)));
        ways.addView(twoFingerButton = controlsButton(c, "Two-finger tap", v -> setHoldRightClick(false)));
        CheckBox cursor = checkBox(c, "Show cursor", touchCursor, this::setTouchCursor);
        LinearLayout touch = new LinearLayout(c);
        touch.setOrientation(LinearLayout.VERTICAL);
        touch.addView(cursor);
        touch.addView(text(c, "Right click", 14, MUTED), below(c, 8));
        touch.addView(ways, below(c, 4));
        rightClickNote = text(c, "", 14, MUTED);
        // the note wraps within the buttons' width rather than widening the card
        modes.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
        ways.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
        rightClickNote.setMaxWidth(Math.max(modes.getMeasuredWidth(), ways.getMeasuredWidth()));
        touch.addView(rightClickNote, below(c, 8));
        card.addView(touchOptions = touch, below(c, 8));
        card.addView(checkBox(c, "Walk buttons", walkButtons, this::setWalkButtons), below(c, 8));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START);
        lp.leftMargin = lp.topMargin = dp(c, 16);
        card.setLayoutParams(lp);
        showControls();
        return controlsCard = card;
    }

    private static CheckBox checkBox(Context c, String text, boolean checked, Consumer<Boolean> change) {
        CheckBox b = new CheckBox(c);
        b.setText(text);
        b.setTextSize(16);
        b.setTextColor(TEXT);
        b.setButtonTintList(ColorStateList.valueOf(ACCENT));
        b.setFocusable(false);
        b.setChecked(checked);
        b.setOnCheckedChangeListener((v, on) -> change.accept(on));
        return b;
    }

    private Button controlsButton(Context c, String text, View.OnClickListener click) {
        Button b = button(c, text, BUTTON, TEXT);
        b.setMinWidth(dp(c, 112));
        b.setFocusable(false);
        b.setOnClickListener(click);
        return b;
    }

    /** Picks touch mode (true) or the trackpad and keeps the choice; nothing the other mode held stays held. */
    private void setTouchMode(boolean touch) {
        releaseMouse();
        touchMode = touch;
        getPreferences(MODE_PRIVATE).edit().putBoolean("touch", touch).apply();
        nativeShowCursor(!touchMode || touchCursor);
        showControls();
    }

    /** Touch mode: shows the cursor (true) or hides it, and keeps the choice. */
    private void setTouchCursor(boolean show) {
        touchCursor = show;
        getPreferences(MODE_PRIVATE).edit().putBoolean("touchCursor", show).apply();
        nativeShowCursor(!touchMode || touchCursor);
    }

    /** Shows the walk buttons in a dungeon (true) or not, and keeps the choice. */
    private void setWalkButtons(boolean show) {
        walkButtons = show;
        getPreferences(MODE_PRIVATE).edit().putBoolean("walkButtons", show).apply();
        showWalk();
    }

    /** Touch mode: picks a held finger (true) or a two-finger tap to right-click, and keeps the choice. */
    private void setHoldRightClick(boolean hold) {
        releaseMouse();
        holdRightClick = hold;
        getPreferences(MODE_PRIVATE).edit().putBoolean("holdRightClick", hold).apply();
        showControls();
    }

    /** The chosen buttons are amber; the cursor and right-click choices show in touch mode only. */
    private void showControls() {
        showChosen(trackpadButton, !touchMode);
        showChosen(touchButton, touchMode);
        showChosen(holdButton, holdRightClick);
        showChosen(twoFingerButton, !holdRightClick);
        rightClickNote.setText(holdRightClick ? HOLD_NOTE : TWO_FINGER_NOTE);
        touchOptions.setVisibility(touchMode ? View.VISIBLE : View.GONE);
    }

    private static void showChosen(Button b, boolean chosen) {
        b.setBackgroundTintList(ColorStateList.valueOf(chosen ? ACCENT : BUTTON));
        b.setTextColor(chosen ? ON_ACCENT : TEXT);
    }

    /** Called by ddview (on its render thread) when the game's Escape menu starts or stops showing its main list. */
    private void onMenuScreen(boolean on) {
        handler.post(() -> {
            controlsCard.setVisibility(on ? View.VISIBLE : View.GONE);
            achievementsButton.setVisibility(on ? View.VISIBLE : View.GONE);
            if (!on)
                achievementsList.setVisibility(View.GONE);
        });
    }

    /** The Escape menu's Achievements button, top right; like the controls card, it never takes focus. */
    private View achievementsButton() {
        Context c = new ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault);
        Button b = controlsButton(c, "Achievements", v -> showAchievements());
        b.setVisibility(View.GONE);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END);
        lp.rightMargin = lp.topMargin = dp(c, 32);
        b.setLayoutParams(lp);
        return achievementsButton = b;
    }

    /**
     * The list of all achievements, over the game and its menu: a card with the count done and a Close
     * button, and the achievements by game and DLC, each with its description, done ones ticked. It
     * keeps every touch; Back and the menu closing close it too.
     */
    private View achievementsList() {
        Context c = new ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault);
        FrameLayout shade = new FrameLayout(c);
        shade.setBackgroundColor(0xB0000000);
        shade.setClickable(true);   // touches beside the card don't reach the game
        shade.setVisibility(View.GONE);
        LinearLayout card = card(c);
        card.setBackground(rounded(c));
        LinearLayout top = new LinearLayout(c);
        top.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout titles = new LinearLayout(c);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.addView(heading(c, "Achievements"));
        titles.addView(achievementsCount = text(c, "", 14, MUTED));
        top.addView(titles, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        top.addView(controlsButton(c, "Close", v -> shade.setVisibility(View.GONE)));
        card.addView(top, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        ScrollView scroll = new ScrollView(c);
        scroll.setFocusable(false);
        achievementRows = new LinearLayout(c);
        achievementRows.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(achievementRows);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1);
        scrollLp.topMargin = dp(c, 8);
        card.addView(scroll, scrollLp);
        int width = Math.min(dp(c, 640), getResources().getDisplayMetrics().widthPixels - dp(c, 32));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(width, FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER_HORIZONTAL);
        lp.topMargin = lp.bottomMargin = dp(c, 16);
        shade.addView(card, lp);
        return achievementsList = shade;
    }

    /** Fills the list from what is done now and opens it at the top. */
    private void showAchievements() {
        Context c = achievementRows.getContext();
        achievementRows.removeAllViews();
        String section = null;
        for (Achievements.Entry e : achievements.list()) {
            if (!e.section.equals(section)) {
                section = e.section;
                TextView heading = text(c, section, 14, ACCENT);
                heading.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                achievementRows.addView(heading, below(c, achievementRows.getChildCount() == 0 ? 4 : 16));
            }
            LinearLayout row = new LinearLayout(c);
            TextView mark = text(c, e.done ? "✓" : "", 16, ACCENT);
            mark.setWidth(dp(c, 24));
            row.addView(mark);
            LinearLayout words = new LinearLayout(c);
            words.setOrientation(LinearLayout.VERTICAL);
            words.addView(text(c, e.title, 16, e.done ? TEXT : MUTED));
            if (!e.description.isEmpty())
                words.addView(text(c, e.description, 14, MUTED));
            row.addView(words);
            achievementRows.addView(row, below(c, 8));
        }
        achievementsCount.setText(achievements.doneCount() + " of " + Achievements.COUNT + " done");
        ((ScrollView) achievementRows.getParent()).scrollTo(0, 0);
        achievementsList.setVisibility(View.VISIBLE);
    }

    /** The card that tells of a new achievement: top middle, over everything; taps go through it to the game. */
    private View popup() {
        Context c = new ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault);
        LinearLayout card = card(c);
        card.setBackground(rounded(c));
        card.setVisibility(View.GONE);
        card.addView(text(c, "Achievement unlocked", 14, ACCENT));
        card.addView(popupTitle = heading(c, ""));
        card.addView(popupDescription = text(c, "", 14, MUTED));
        popupTitle.setMaxWidth(dp(c, 480));
        popupDescription.setMaxWidth(dp(c, 480));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        lp.topMargin = dp(c, 16);
        card.setLayoutParams(lp);
        return popup = card;
    }

    /**
     * Called by ddview (on its render thread) for each achievement the game reports done. One done
     * before (in any campaign, or in the saves when the game started) is ignored; a new one pops up,
     * after any still waiting.
     */
    private void onAchievement(String id) {
        handler.post(() -> {
            String[] shown = achievements.reported(id);
            if (shown == null)
                return;
            Log.i(TAG, "achievement unlocked: " + id);
            popups.add(shown);
            if (popup.getVisibility() != View.VISIBLE)
                showNextPopup();
        });
    }

    private void showNextPopup() {
        String[] next = popups.poll();
        if (next == null) {
            popup.setVisibility(View.GONE);
            return;
        }
        popupTitle.setText(next[0]);
        popupDescription.setText(next[1]);
        popupDescription.setVisibility(next[1].isEmpty() ? View.GONE : View.VISIBLE);
        popup.setVisibility(View.VISIBLE);
        handler.postDelayed(this::showNextPopup, POPUP_MS);
    }

    /** The game's view, and the text field the on-screen keyboard types into. */
    private static class GameView extends SurfaceView {
        GameView(Context c) {
            super(c);
            setFocusable(true);
            setFocusableInTouchMode(true);
            setDefaultFocusHighlightEnabled(false);   // a key press would outline the whole game
        }

        @Override
        public boolean onCheckIsTextEditor() {
            return true;
        }

        @Override
        public InputConnection onCreateInputConnection(EditorInfo info) {
            // no autocorrect or suggestions, and no full-screen text box in landscape
            info.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD;
            info.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_FULLSCREEN
                    | EditorInfo.IME_ACTION_DONE;
            return new GameInputConnection(this);
        }
    }

    /**
     * Sends what the on-screen keyboard types to the game. It keeps no text itself, so the keyboard
     * sees an empty field and sends Backspace as a key. A word being composed (keyboards with
     * suggestions) goes to the game as it changes: Backspaces for what changed, then the new characters.
     */
    private static class GameInputConnection extends BaseInputConnection {
        private String composing = "";

        GameInputConnection(View view) {
            super(view, false);
        }

        /** Turns the game's copy of the composed text into `text`. */
        private void typeOver(CharSequence text) {
            String t = text.toString();
            int same = 0;
            while (same < composing.length() && same < t.length() && composing.charAt(same) == t.charAt(same))
                same++;
            if (same > 0 && Character.isHighSurrogate(composing.charAt(same - 1)))
                same--;   // keep both halves of a character together
            for (int n = composing.codePointCount(same, composing.length()); n > 0; n--)
                tapKey(KeyEvent.KEYCODE_DEL);
            t.substring(same).codePoints().forEach(c -> {
                if (c == '\n')
                    tapKey(KeyEvent.KEYCODE_ENTER);
                else
                    nativeText(c);
            });
        }

        @Override
        public boolean commitText(CharSequence text, int newCursorPosition) {
            typeOver(text);
            composing = "";
            return true;
        }

        @Override
        public boolean setComposingText(CharSequence text, int newCursorPosition) {
            typeOver(text);
            composing = text.toString();
            return true;
        }

        @Override
        public boolean finishComposingText() {
            composing = "";   // stays typed
            return true;
        }

        @Override
        public boolean deleteSurroundingText(int beforeLength, int afterLength) {
            for (int i = 0; i < beforeLength; i++)
                tapKey(KeyEvent.KEYCODE_DEL);
            for (int i = 0; i < afterLength; i++)
                tapKey(KeyEvent.KEYCODE_FORWARD_DEL);
            return true;
        }

        @Override
        public boolean performEditorAction(int editorAction) {
            tapKey(KeyEvent.KEYCODE_ENTER);   // Done
            return true;
        }
    }

    // ---- game controller ----
    // The game gets one controller, connected while any gamepad or joystick is: every such device
    // drives it. Buttons and axes use SDL's numbering (SDL_GameControllerButton, SDL_GameControllerAxis).
    private static final int PAD_DPAD_UP = 11, PAD_DPAD_DOWN = 12, PAD_DPAD_LEFT = 13, PAD_DPAD_RIGHT = 14;
    private static final int PAD_TRIGGER_LEFT = 4, PAD_TRIGGER_RIGHT = 5;
    private InputManager inputManager;
    private boolean padConnected;
    private final int[] padAxes = new int[6];   // the values last sent
    private int hatX, hatY;                     // the d-pad as last sent (-1, 0, 1)

    private final InputManager.InputDeviceListener padListener = new InputManager.InputDeviceListener() {
        @Override public void onInputDeviceAdded(int id) { checkPads(); }
        @Override public void onInputDeviceRemoved(int id) { checkPads(); }
        @Override public void onInputDeviceChanged(int id) { checkPads(); }
    };

    private static boolean isPad(InputDevice d) {
        if (d == null || d.isVirtual())
            return false;
        int sources = d.getSources();
        return (sources & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                || (sources & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
    }

    private void checkPads() {
        boolean any = false;
        for (int id : InputDevice.getDeviceIds())
            any |= isPad(InputDevice.getDevice(id));
        if (any == padConnected)
            return;
        padConnected = any;
        Arrays.fill(padAxes, 0);   // the game zeroes its state too
        hatX = hatY = 0;
        Log.i(TAG, "game controller " + (any ? "connected" : "disconnected"));
        nativePad(any);
    }

    /** The SDL_GameControllerButton of a controller key, or -1. */
    private static int padButton(int keyCode) {
        switch (keyCode) {
        case KeyEvent.KEYCODE_BUTTON_A: return 0;
        case KeyEvent.KEYCODE_BUTTON_B: return 1;
        case KeyEvent.KEYCODE_BUTTON_X: return 2;
        case KeyEvent.KEYCODE_BUTTON_Y: return 3;
        case KeyEvent.KEYCODE_BUTTON_SELECT: return 4;   // Back (View on Xbox controllers)
        case KeyEvent.KEYCODE_BUTTON_MODE: return 5;     // Guide
        case KeyEvent.KEYCODE_BUTTON_START: return 6;
        case KeyEvent.KEYCODE_BUTTON_THUMBL: return 7;
        case KeyEvent.KEYCODE_BUTTON_THUMBR: return 8;
        case KeyEvent.KEYCODE_BUTTON_L1: return 9;
        case KeyEvent.KEYCODE_BUTTON_R1: return 10;
        case KeyEvent.KEYCODE_DPAD_UP: return PAD_DPAD_UP;
        case KeyEvent.KEYCODE_DPAD_DOWN: return PAD_DPAD_DOWN;
        case KeyEvent.KEYCODE_DPAD_LEFT: return PAD_DPAD_LEFT;
        case KeyEvent.KEYCODE_DPAD_RIGHT: return PAD_DPAD_RIGHT;
        default: return -1;
        }
    }

    /** Sends a controller's key as its button (or trigger); false if the key is not a controller's. */
    private boolean padKey(int keyCode, KeyEvent event, boolean down) {
        InputDevice d = event.getDevice();
        if (!isPad(d))
            return false;
        int button = padButton(keyCode);
        int trigger = keyCode == KeyEvent.KEYCODE_BUTTON_L2 ? PAD_TRIGGER_LEFT
                : keyCode == KeyEvent.KEYCODE_BUTTON_R2 ? PAD_TRIGGER_RIGHT : -1;
        if (button < 0 && trigger < 0)
            return false;
        if (event.getRepeatCount() > 0)
            return true;
        if (button >= 0)
            nativePadButton(button, down);
        else if (d.getMotionRange(MotionEvent.AXIS_LTRIGGER) == null && d.getMotionRange(MotionEvent.AXIS_BRAKE) == null)
            padAxis(trigger, down ? 1 : 0);   // a digital trigger; analog ones come as axes
        return true;
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent e) {
        if (gameW == 0 || !e.isFromSource(InputDevice.SOURCE_JOYSTICK) || e.getActionMasked() != MotionEvent.ACTION_MOVE)
            return super.onGenericMotionEvent(e);
        padAxis(0, e.getAxisValue(MotionEvent.AXIS_X));
        padAxis(1, e.getAxisValue(MotionEvent.AXIS_Y));
        padAxis(2, e.getAxisValue(MotionEvent.AXIS_Z));
        padAxis(3, e.getAxisValue(MotionEvent.AXIS_RZ));
        // triggers come as LTRIGGER/RTRIGGER, BRAKE/GAS or both, depending on the controller
        padAxis(PAD_TRIGGER_LEFT, Math.max(e.getAxisValue(MotionEvent.AXIS_LTRIGGER), e.getAxisValue(MotionEvent.AXIS_BRAKE)));
        padAxis(PAD_TRIGGER_RIGHT, Math.max(e.getAxisValue(MotionEvent.AXIS_RTRIGGER), e.getAxisValue(MotionEvent.AXIS_GAS)));
        // a d-pad that reports as a hat; handling it here also stops Android making DPAD keys of it
        hatX = hat(hatX, Math.round(e.getAxisValue(MotionEvent.AXIS_HAT_X)), PAD_DPAD_LEFT, PAD_DPAD_RIGHT);
        hatY = hat(hatY, Math.round(e.getAxisValue(MotionEvent.AXIS_HAT_Y)), PAD_DPAD_UP, PAD_DPAD_DOWN);
        return true;
    }

    /** Sends an axis (-1..1, triggers 0..1) in SDL's range, if it changed. */
    private void padAxis(int axis, float v) {
        int value = Math.max(-32768, Math.min(32767, Math.round(v * 32767)));
        if (value == padAxes[axis])
            return;
        padAxes[axis] = value;
        nativePadAxis(axis, value);
    }

    /** Presses and releases d-pad buttons for a hat axis that moved from was to now (-1, 0, 1). */
    private static int hat(int was, int now, int negative, int positive) {
        if (now == was)
            return now;
        if (was != 0)
            nativePadButton(was < 0 ? negative : positive, false);
        if (now != 0)
            nativePadButton(now < 0 ? negative : positive, true);
        return now;
    }

    // ---- files ----
    private File gameDir() {
        return new File(getExternalFilesDir(null), "game");
    }

    private File gameBinary() {
        return new File(gameDir(), GAME_BINARY);
    }

    /** The game's mods: a folder per mod (see unpackMods). */
    private File modsDir() {
        return new File(gameDir(), "mods");
    }

    /** The game's save folder: ddglue's SDL_GetPrefPath("Red Hook Studios", "Darkest") under DD_HOME. */
    private File savesDir() {
        return new File(getFilesDir(), ".local/share/Red Hook Studios/Darkest");
    }

    private boolean hasSaves() {
        String[] names = savesDir().list();
        return names != null && names.length > 0;
    }

    /** Where unpackSaves keeps the replaced saves until the imported ones are in place. */
    private File replacedSaves() {
        return new File(savesDir().getParentFile(), "Darkest.before-import");
    }

    /**
     * Sorts out a save import the app was stopped in the middle of swapping: with Darkest/ in place
     * the import got through and the replaced saves are deleted; without it they are put back.
     */
    private void recoverSaves() throws IOException {
        File saves = savesDir(), replaced = replacedSaves();
        if (!replaced.exists())
            return;
        if (saves.exists())
            deleteTree(replaced);
        else if (!replaced.renameTo(saves))
            throw new IOException("Couldn't put the saves back: " + replaced + " → " + saves);
    }

    /** Zips the contents of the save folder (global.json, profile_0/… at the zip's root) into the picked file. */
    private String exportSaves(Uri file) throws Exception {
        Path saves = savesDir().toPath();
        int count = 0;
        try (OutputStream out = getContentResolver().openOutputStream(file, "w")) {
            if (out == null)
                throw new IOException("Couldn't write the file picked.");
            try (ZipOutputStream zip = new ZipOutputStream(new BufferedOutputStream(out, 1 << 16));
                 Stream<Path> paths = Files.walk(saves)) {
                for (Path p : (Iterable<Path>) paths.sorted()::iterator) {
                    if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                        continue;
                    ZipEntry e = new ZipEntry(saves.relativize(p).toString());
                    e.setTime(Files.getLastModifiedTime(p).toMillis());
                    zip.putNextEntry(e);
                    Files.copy(p, zip);
                    zip.closeEntry();
                    count++;
                }
            }
        } catch (Exception e) {
            try {   // no half-written zip that looks like saves
                DocumentsContract.deleteDocument(getContentResolver(), file);
            } catch (Exception ignored) {
            }
            throw e;
        }
        return count + " files were saved in the zip. To bring the saves back, for example after reinstalling "
                + "the app or on another phone, tap Import and pick it.";
    }

    /**
     * Replaces the saves with the save folder in the picked zip: the shallowest folder in it that holds
     * a profile_<n>/ folder, so a zip of a PC's save folder (in a folder of its own or not) works as
     * well as one from exportSaves. The zip is read twice, first for its names, then to unpack that
     * folder into Darkest.import/. The zip's persist.options.json (from a PC: its resolution and
     * fullscreen) is left out and the phone's own kept. Darkest/ then becomes Darkest.before-import/
     * and Darkest.import/ becomes Darkest/; recoverSaves finishes the swap if the app is stopped in it.
     */
    private String unpackSaves(Uri file) throws IOException {
        File saves = savesDir(), tmp = new File(saves.getParentFile(), "Darkest.import"), replaced = replacedSaves();
        recoverSaves();
        deleteTree(tmp);   // left by an import that didn't finish
        String root = null;
        try (FileChannel ch = open(file)) {
            if (ch.size() > SAVES_MAX_BYTES)
                throw new IOException(String.format(Locale.US,
                        "That file is too big to be saves (%.0f MB; saves are a few MB).", ch.size() / 1e6));
            List<String> names = new ArrayList<>();
            ZipInputStream zip = new ZipInputStream(new BufferedInputStream(Channels.newInputStream(ch), 1 << 16));
            for (ZipEntry e; (e = zip.getNextEntry()) != null; )
                names.add(entryName(e));
            root = saveRoot(names);

            ch.position(0);
            zip = new ZipInputStream(new BufferedInputStream(Channels.newInputStream(ch), 1 << 16));
            String base = tmp.getCanonicalPath() + "/";
            for (ZipEntry e; (e = zip.getNextEntry()) != null; ) {
                String name = entryName(e);
                if (!name.startsWith(root) || name.length() == root.length() || name.equals(root + SAVE_OPTIONS))
                    continue;
                File out = new File(tmp, name.substring(root.length()));
                if (!out.getCanonicalPath().startsWith(base))
                    throw new IOException("The zip looks damaged (unexpected file name: " + e.getName() + ").");
                if (name.endsWith("/")) {
                    out.mkdirs();
                    continue;
                }
                out.getParentFile().mkdirs();
                try (OutputStream o = new FileOutputStream(out)) {
                    copy(zip, o);
                }
                if (e.getTime() >= 0)
                    out.setLastModified(e.getTime());
            }
        } catch (ZipException e) {
            throw new IOException(root == null ? NOT_SAVES : DAMAGED, e);
        }
        File options = new File(saves, SAVE_OPTIONS);
        if (options.isFile())
            Files.copy(options.toPath(), new File(tmp, SAVE_OPTIONS).toPath(), StandardCopyOption.REPLACE_EXISTING);
        if (saves.exists() && !saves.renameTo(replaced))
            throw new IOException("Couldn't move the old saves aside: " + saves + " → " + replaced);
        if (!tmp.renameTo(saves)) {
            replaced.renameTo(saves);
            throw new IOException("Couldn't move the imported saves into place: " + tmp + " → " + saves);
        }
        deleteTree(replaced);
        return "Tap Play, and the campaigns are in the game's save list.";
    }

    private static String entryName(ZipEntry e) {
        return entryName(e.getName());
    }

    /** An archive entry's name with / between folders and no leading ./ or /, as Windows tools may write them. */
    private static String entryName(String name) {
        name = name.replace('\\', '/');
        while (name.startsWith("/") || name.startsWith("./"))
            name = name.substring(name.startsWith("/") ? 1 : 2);
        return name;
    }

    /**
     * The save folder among a zip's names, with a / at its end ("" for the zip's root): the shallowest
     * folder holding a profile_<n>/ folder. Two different ones at that depth are refused.
     */
    private static String saveRoot(List<String> names) throws IOException {
        List<String> roots = new ArrayList<>();   // those found at the smallest depth so far
        int depth = Integer.MAX_VALUE;
        for (String name : names) {
            String[] parts = name.split("/");
            for (int i = 0; i < parts.length - 1 && i <= depth; i++)   // folders only
                if (parts[i].matches("profile_\\d+")) {
                    String root = i == 0 ? "" : String.join("/", Arrays.asList(parts).subList(0, i)) + "/";
                    if (i < depth) {
                        roots.clear();
                        depth = i;
                    }
                    if (!roots.contains(root))
                        roots.add(root);
                    break;
                }
        }
        if (roots.isEmpty())
            throw new IOException(NOT_SAVES);
        if (roots.size() > 1)
            throw new IOException("That zip holds more than one save folder (" + names(roots)
                    + "). Please zip only the one to import.");
        return roots.get(0);
    }

    /** An installed mod: its folder in mods/ and its title (the folder's name if it has none). */
    private static final class Mod {
        final File dir;
        final String title;

        Mod(File dir, String title) {
            this.dir = dir;
            this.title = title;
        }
    }

    /** The folders in mods/ that hold a project.xml, by title. */
    private List<Mod> installedMods() {
        List<Mod> mods = new ArrayList<>();
        File[] dirs = modsDir().listFiles();
        if (dirs != null)
            for (File dir : dirs) {
                File project = new File(dir, PROJECT_FILE);
                if (!project.isFile())
                    continue;
                String title = "";
                try {
                    title = projectJson(project).optString("Title").trim();
                } catch (IOException e) {
                    Log.w(TAG, "unreadable " + project, e);
                }
                mods.add(new Mod(dir, title.isEmpty() ? dir.getName() : title));
            }
        mods.sort(Comparator.comparing(m -> m.title.toLowerCase(Locale.ROOT)));
        return mods;
    }

    /**
     * Renames each mod folder with a "." in its name (mods/<title>.json/, as this app named them before
     * patchModLoader) to its folderName. Saves know a mod by its title, not its folder.
     */
    private void renameModFolders() {
        for (Mod mod : installedMods()) {
            if (!mod.dir.getName().contains("."))
                continue;
            File dest = new File(modsDir(), folderName(mod.title));
            if (dest.exists() || !mod.dir.renameTo(dest))
                Log.w(TAG, "couldn't rename " + mod.dir + " to " + dest);
        }
    }

    /**
     * Adds the mods in the picked archives. A mod is a folder holding a project.xml (the archive's root
     * counts); one inside another is part of it. Each goes to mods/<title>/ (see folderName) with its
     * project.xml rewritten as JSON: the game's XML reader (UGCProjectMetadata::ReadXMLFile) drops every
     * value, so a mod read from XML has no title, and all such mods share one empty id in saves. Its JSON
     * reader works, and patchModLoader makes the game use it for every mod. An installed mod with the same
     * title or folder is replaced.
     * The archives are unpacked into mods.import/ first, so a half-unpacked mod never shows in the game.
     */
    private String unpackMods(List<Uri> files) throws IOException {
        File tmp = new File(gameDir().getParentFile(), "mods.import");
        deleteTree(tmp);   // left by an import that didn't finish
        try {
            List<File> unpacked = new ArrayList<>();
            List<String> fallbackTitles = new ArrayList<>();   // for a mod without a title
            for (Uri file : files)
                unpackModArchive(file, tmp, unpacked, fallbackTitles);
            List<String> added = new ArrayList<>();
            for (int i = 0; i < unpacked.size(); i++) {
                File dir = unpacked.get(i), project = new File(dir, PROJECT_FILE);
                JSONObject json = projectJson(project);
                String title = json.optString("Title").trim();
                if (title.isEmpty())
                    title = fallbackTitles.get(i);
                try {
                    json.put("Title", title);
                    if (!json.has("ModDataPath"))   // required by the game, though not used
                        json.put("ModDataPath", "");
                    Files.write(project.toPath(), json.toString(1).getBytes(StandardCharsets.UTF_8));
                } catch (org.json.JSONException e) {   // only for a non-finite number, which never comes
                    throw new IOException(e);
                }
                File modFiles = new File(dir, MOD_FILES);
                if (!modFiles.exists())
                    writeModFiles(dir, modFiles);
                String folder = folderName(title);
                for (Mod mod : installedMods())
                    if (mod.title.equals(title) || mod.dir.getName().equalsIgnoreCase(folder))
                        deleteTree(mod.dir);
                File dest = new File(modsDir(), folder);
                deleteTree(dest);   // a folder of that name without a project.xml
                modsDir().mkdirs();
                if (!dir.renameTo(dest))
                    throw new IOException("Couldn't move the mod into place: " + dir + " → " + dest);
                if (!added.contains(title))
                    added.add(title);
            }
            return names(added) + (added.size() > 1 ? " are" : " is") + " installed.";
        } finally {
            deleteTree(tmp);
        }
    }

    /**
     * Unpacks each mod in the picked archive (zip, 7z or RAR) into a new folder in tmp, adding the folders
     * to `unpacked` and the titles to give them if they have none to `fallbackTitles`. The archive is read
     * twice, first for its names, then to unpack. A mod's project.xml lands as project.xml whatever the case
     * of its name; macOS's __MACOSX/ folder is left out, and so are links.
     * An archive without any project.xml (as many Nexus mods come) holds mods made of the game's data
     * folders (see dataRoots). Each gets a project.xml, titled by the archive's name when it is the only
     * one or sits at the archive's root. Otherwise a mod's fallback title is its folder's name ("Mod" for
     * the archive's root).
     */
    private void unpackModArchive(Uri file, File tmp, List<File> unpacked, List<String> fallbackTitles)
            throws IOException {
        try (ParcelFileDescriptor fd = getContentResolver().openFileDescriptor(file, "r")) {
            List<String> names = new ArrayList<>();
            try (ArchiveInputStream in = new ArchiveInputStream(fd)) {
                for (String name; (name = in.nextEntry()) != null; )
                    names.add(entryName(name));
            } catch (ArchiveInputStream.ReadException e) {
                throw new IOException(e.encrypted ? ENCRYPTED : names.isEmpty() ? NOT_AN_ARCHIVE : DAMAGED, e);
            }
            List<String> roots = modRoots(names);
            boolean noProject = roots.isEmpty();
            if (noProject)
                roots = dataRoots(names);
            if (roots.isEmpty())
                throw new IOException(NOT_A_MOD);

            int first = unpacked.size();
            String archiveTitle = noProject ? archiveTitle(file) : "";
            for (String root : roots) {
                File dir = new File(tmp, Integer.toString(unpacked.size()));
                dir.mkdirs();
                unpacked.add(dir);
                String folder = root.isEmpty() ? "Mod"
                        : root.substring(root.lastIndexOf('/', root.length() - 2) + 1, root.length() - 1);
                boolean byArchive = !archiveTitle.isEmpty() && (roots.size() == 1 || root.isEmpty());
                fallbackTitles.add(byArchive ? archiveTitle : folder);
            }
            try (ArchiveInputStream in = new ArchiveInputStream(fd)) {
                for (String entry; (entry = in.nextEntry()) != null; ) {
                    String name = entryName(entry);
                    int r = 0;
                    while (r < roots.size() && !name.startsWith(roots.get(r)))
                        r++;
                    if (r == roots.size() || name.length() == roots.get(r).length() || name.startsWith("__MACOSX/")
                            || !in.isFile() && !in.isDirectory())
                        continue;
                    File dir = unpacked.get(first + r);
                    String rest = name.substring(roots.get(r).length());
                    File out = new File(dir, rest.equalsIgnoreCase(PROJECT_FILE) ? PROJECT_FILE : rest);
                    if (!out.getCanonicalPath().startsWith(dir.getCanonicalPath() + "/"))
                        throw new IOException("The archive looks damaged (unexpected file name: " + entry + ").");
                    if (in.isDirectory()) {
                        out.mkdirs();
                        continue;
                    }
                    if (in.isEncrypted())
                        throw new IOException(ENCRYPTED);
                    out.getParentFile().mkdirs();
                    try (OutputStream o = new FileOutputStream(out)) {
                        copy(in, o);
                    }
                    if (in.time() >= 0)
                        out.setLastModified(in.time());
                }
            } catch (ArchiveInputStream.ReadException e) {
                throw new IOException(e.encrypted ? ENCRYPTED : DAMAGED, e);
            }
            if (noProject)
                for (int i = first; i < unpacked.size(); i++)
                    Files.write(new File(unpacked.get(i), PROJECT_FILE).toPath(),
                            newProject().toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * A project.xml for a mod that came without one, with the values the game's mod uploader writes by
     * default; unpackMods sets its title.
     */
    private static JSONObject newProject() {
        JSONObject json = new JSONObject();
        try {
            for (String name : PROJECT_STRINGS)
                json.put(name, "");
            for (String name : PROJECT_NUMBERS)
                json.put(name, 0);
            json.put("PreviewIconFile", "preview_icon.png");
            json.put("Language", "english");
            json.put("Visibility", "private");
            json.put("UploadMode", "direct_upload");
        } catch (org.json.JSONException e) {   // only for a null name, which never comes
            throw new IllegalStateException(e);
        }
        return json;
    }

    /**
     * A picked file's name without its extension and without the "-<mod id>-<version>" Nexus adds to its
     * downloads ("Better Trinkets v2.03-76-v2-03.rar" is "Better Trinkets v2.03"), or "".
     */
    private String archiveTitle(Uri file) {
        String name = null;
        try (Cursor c = getContentResolver().query(file, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst())
                name = c.getString(0);
        } catch (RuntimeException e) {
            Log.w(TAG, "no name for " + file, e);
        }
        if (name == null)
            return "";
        return name.replaceFirst("\\.[^.]*$", "").replaceFirst("^(.+?)-\\d+(-v?\\d[0-9A-Za-z]*)*$", "$1").trim();
    }

    /** Writes the modfiles.txt the game's mods carry: a line per file, its path in the mod and its size. */
    private static void writeModFiles(File dir, File modFiles) throws IOException {
        Path root = dir.toPath();
        List<String> lines = new ArrayList<>();
        try (Stream<Path> files = Files.walk(root)) {
            for (Path f : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator)
                lines.add(root.relativize(f) + " " + Files.size(f));
        }
        lines.sort(null);
        Files.write(modFiles.toPath(), String.join("\n", lines).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * The mods among an archive's names: the folders holding a project.xml, with a / at their end ("" for
     * the archive's root), shallowest first. A project.xml inside a mod's folder is part of that mod.
     */
    private static List<String> modRoots(List<String> names) {
        List<String> found = new ArrayList<>();
        for (String name : names) {
            int slash = name.lastIndexOf('/');
            if (name.substring(slash + 1).equalsIgnoreCase(PROJECT_FILE) && !name.startsWith("__MACOSX/"))
                found.add(name.substring(0, slash + 1));
        }
        return outermost(found);
    }

    /**
     * The mods in an archive without a project.xml, as modRoots gives them: the folders holding one of the
     * game's own data folders (heroes/, trinkets/, dlc/ and the others in the imported game, in any case),
     * since a mod's files are laid out like the game's.
     */
    private List<String> dataRoots(List<String> names) {
        Set<String> gameFolders = new HashSet<>();
        gameFolders.add("dlc");   // there only once a DLC is imported
        File[] dirs = gameDir().listFiles(File::isDirectory);
        if (dirs != null)
            for (File d : dirs)
                if (!d.getName().equals("mods"))
                    gameFolders.add(d.getName().toLowerCase(Locale.ROOT));
        List<String> found = new ArrayList<>();
        for (String name : names) {
            if (name.startsWith("__MACOSX/"))
                continue;
            String[] parts = name.split("/");
            for (int i = 0; i < parts.length - 1; i++)   // folders only
                if (gameFolders.contains(parts[i].toLowerCase(Locale.ROOT))) {
                    found.add(i == 0 ? "" : String.join("/", Arrays.asList(parts).subList(0, i)) + "/");
                    break;
                }
        }
        return outermost(found);
    }

    /** The folders in `found` that aren't inside another of them, shallowest first, each once. */
    private static List<String> outermost(List<String> found) {
        found.sort(Comparator.comparingInt(String::length));
        List<String> roots = new ArrayList<>();
        outer:
        for (String root : found) {
            for (String r : roots)
                if (root.startsWith(r))
                    continue outer;
            roots.add(root);
        }
        return roots;
    }

    /**
     * A mod's project.xml as the JSON object the game's JSON reader takes: as it is if it is JSON already
     * (a mod this app added), else the <project> element's fields named in PROJECT_STRINGS and
     * PROJECT_NUMBERS (a number that doesn't parse becomes 0).
     */
    private static JSONObject projectJson(File project) throws IOException {
        byte[] bytes = Files.readAllBytes(project.toPath());
        String text = new String(bytes, StandardCharsets.UTF_8).replace("﻿", "").trim();
        try {
            if (text.startsWith("{"))
                return new JSONObject(text);
            Element root = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                    .parse(new ByteArrayInputStream(bytes)).getDocumentElement();
            if (!root.getNodeName().equals("project"))
                throw new IOException("A mod's project.xml has no <project> in it.");
            JSONObject json = new JSONObject();
            for (Node n = root.getFirstChild(); n != null; n = n.getNextSibling()) {
                String name = n.getNodeName();
                if (PROJECT_STRINGS.contains(name))
                    json.put(name, n.getTextContent());
                else if (PROJECT_NUMBERS.contains(name))
                    json.put(name, uint(n.getTextContent()));
            }
            return json;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {   // JSONException, SAXException, ParserConfigurationException
            throw new IOException("A mod's project.xml can't be read: " + e.getMessage(), e);
        }
    }

    /** text as a 32-bit unsigned number; 0 if it isn't one. */
    private static long uint(String text) {
        try {
            long n = Long.parseLong(text.trim());
            return n >= 0 && n <= 0xffffffffL ? n : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** A mod's title as a folder name: letters, digits and a few signs kept, others as _, at most 48 long. */
    private static String folderName(String title) {
        // no ".": the game names a curio's sprite by its path cut at the last "." twice (see patchModLoader)
        String name = title.replaceAll("[^A-Za-z0-9 _()-]", "_");
        if (name.length() > 48)   // the game keeps paths under mods/ in 256 characters
            name = name.substring(0, 48);
        name = name.trim();
        return name.isEmpty() ? "mod" : name;
    }

    /**
     * Unpacks the picked files into game.import/. With the game among them, its shaders are patched
     * and game.import/ is renamed to game/; with only DLCs, their folders are moved into the installed
     * game. So a half-finished import is never taken for the game or a DLC. GOG's Linux installers
     * (the game's and each DLC's) are a shell script followed by a zip that holds the files in
     * data/noarch/game/; the Steam zip holds the game at its root. Each zip is streamed from where it
     * starts in the file, never copied. A DLC installer whose DLC is imported already, or comes in
     * another picked file, is skipped. Returns a note on the DLCs skipped as imported already, or null.
     */
    private String unpackGame(List<Uri> files, IntConsumer progress) throws Exception {
        File game = gameDir(), tmp = new File(game.getParentFile(), "game.import");
        deleteTree(tmp);   // left by an import that didn't finish
        List<GameZip> zips = new ArrayList<>();
        int games = 0;
        for (Uri file : files)
            try (FileChannel ch = open(file)) {
                GameZip z = new GameZip(ch);
                zips.add(z);
                if (z.game)
                    games++;
                else if (z.dlcs.isEmpty())
                    throw new IOException(NOT_A_GAME_FILE);
            }
        boolean installed = gameBinary().exists();
        if (games > 1)
            throw new IOException("Please pick only one copy of the game.");
        if (installed && games > 0)
            throw new IOException("The game is already imported. To add DLCs, pick only their installers.");
        if (!installed && games == 0)
            throw new IOException("DLCs need the game. Please pick the game's installer along with them.");

        // the DLCs that will be there: those imported already, then the game's, then each DLC
        // installer's unless all of its DLCs are there already
        String[] importedDlcs = installed ? new File(game, "dlc").list() : null;
        List<String> imported = importedDlcs != null ? Arrays.asList(importedDlcs) : new ArrayList<>();
        List<String> there = new ArrayList<>(imported);
        for (GameZip z : zips)
            if (z.game)
                there.addAll(z.dlcs);
        boolean[] skip = new boolean[zips.size()];
        List<String> skipped = new ArrayList<>();   // the names of those imported already
        long need = 0, total = 0;
        for (int f = 0; f < zips.size(); f++) {
            GameZip z = zips.get(f);
            if (!z.game && there.containsAll(z.dlcs)) {
                skip[f] = true;
                for (String dlc : z.dlcs)
                    if (imported.contains(dlc) && !skipped.contains(dlcName(dlc)))
                        skipped.add(dlcName(dlc));
                continue;
            }
            there.addAll(z.dlcs);
            need += z.bytes;
            total += z.zipBytes;
        }
        String note = null;
        if (!skipped.isEmpty())
            note = total == 0
                    ? names(skipped) + (skipped.size() > 1 ? " are" : " is") + " already imported, so there was nothing new to add."
                    : names(skipped) + (skipped.size() > 1 ? " were already imported, so they were" : " was already imported, so it was") + " skipped.";
        if (total == 0)   // every pick was skipped
            return note;
        long free = game.getParentFile().getUsableSpace();
        if (free < need)
            throw new IOException(String.format(Locale.US,
                    "There isn't enough free space: this needs %.1f GB and %.1f GB is free.", need / 1e9, free / 1e9));

        String root = tmp.getCanonicalPath() + "/";
        long done = 0;   // zip bytes of the files already unpacked
        int shown = -1;
        for (int f = 0; f < files.size(); f++) {
            if (skip[f])
                continue;
            try (FileChannel ch = open(files.get(f))) {
                GameZip z = zips.get(f);
                ch.position(z.start);
                ZipInputStream zip = new ZipInputStream(new BufferedInputStream(Channels.newInputStream(ch), 1 << 16));
                for (ZipEntry e; (e = zip.getNextEntry()) != null; ) {
                    if (!e.getName().startsWith(z.prefix) || e.getName().equals(z.prefix))
                        continue;
                    File out = new File(tmp, e.getName().substring(z.prefix.length()));
                    if (!out.getCanonicalPath().startsWith(root))
                        throw new IOException("The installer looks damaged (unexpected file name: " + e.getName() + ").");
                    if (e.isDirectory()) {
                        out.mkdirs();
                        continue;
                    }
                    out.getParentFile().mkdirs();
                    try (OutputStream o = new FileOutputStream(out)) {
                        copy(zip, o);
                    }
                    if (e.getTime() >= 0)   // mirrorGame copies the binary again only when its time changes
                        out.setLastModified(e.getTime());
                    int percent = (int) (100 * (done + ch.position() - z.start) / total);
                    if (percent != shown)
                        progress.accept(shown = percent);
                }
                done += z.zipBytes;
            } catch (ZipException e) {   // GameZip took it as the game's, so its data is damaged
                throw new IOException(DAMAGED, e);
            }
        }
        if (installed) {
            moveInto(tmp, game, 1);   // dlc/ is merged, each DLC folder in it replaced
            deleteTree(tmp);
            return note;
        }
        patchShaders(tmp);
        deleteTree(game);   // only an incomplete copy can be here; saves live in getFilesDir()
        if (!tmp.renameTo(game))
            throw new IOException("Couldn't move the imported files into place: " + tmp + " → " + game);
        return note;
    }

    /** "A", "A and B", "A, B and C". */
    private static String names(List<String> names) {
        int last = names.size() - 1;
        return last == 0 ? names.get(0) : String.join(", ", names.subList(0, last)) + " and " + names.get(last);
    }

    private FileChannel open(Uri file) throws IOException {
        return new ParcelFileDescriptor.AutoCloseInputStream(getContentResolver().openFileDescriptor(file, "r"))
                .getChannel();
    }

    /** What a picked file holds, read from its zip's end record and central directory. */
    private static final class GameZip {
        long start;      // where the zip starts in the file
        long zipBytes;   // the zip's own size, from start to the end of the file
        String prefix;   // the game folder inside the zip
        long bytes;      // what the files under prefix unpack to
        boolean game;    // the game binary is under prefix
        List<String> dlcs = new ArrayList<>();   // the DLC folders under prefix/dlc/

        /**
         * The zip starts at 0 in a plain zip, or after what is in front of it. The end record counts
         * the central directory's offset from the zip's own start, and the directory ends at the
         * record. Past 4 GB a zip is zip64: its end record holds 0xffffffff, and the zip64 end record
         * (found through its locator, just before the end record) holds the real values. Python's
         * zipfile (python3 -m zipfile -c, for a Steam copy zipped on Linux) writes the zip64 records
         * already past 2 GB, with the real values still in the end record up to 4 GB, so a locator
         * in front of the end record means zip64 too. Only the Steam zip, a plain zip, can be that big.
         */
        GameZip(FileChannel ch) throws IOException {
            long size = ch.size();
            int len = (int) Math.min(size, 22 + 65535);   // the end record plus its longest comment
            ByteBuffer b = read(ch, size - len, len);
            int i = len - 22;
            while (i >= 0 && b.getInt(i) != 0x06054b50)
                i--;
            if (i < 0)
                throw new IOException(NOT_A_GAME_FILE);
            long end = size - len + i;
            long dirSize = b.getInt(i + 12) & 0xffffffffL, dirOffset = b.getInt(i + 16) & 0xffffffffL;
            boolean locator64 = end >= 20 && read(ch, end - 20, 4).getInt(0) == 0x07064b50;
            if (dirOffset == 0xffffffffL || locator64) {
                ByteBuffer locator = read(ch, end - 20, 20);
                if (locator.getInt(0) != 0x07064b50)
                    throw new IOException(DAMAGED);
                ByteBuffer end64 = read(ch, locator.getLong(8), 56);
                if (end64.getInt(0) != 0x06064b50)
                    throw new IOException(DAMAGED);
                dirSize = end64.getLong(40);
                dirOffset = end64.getLong(48);
                start = 0;
            } else
                start = end - dirSize - dirOffset;
            if (start < 0 || read(ch, start, 4).getInt(0) != 0x04034b50)
                throw new IOException(NOT_A_GAME_FILE);
            prefix = start > 0 ? INSTALLER_GAME : "";   // something in front of the zip: GOG's installer
            zipBytes = size - start;

            ByteBuffer dir = read(ch, start + dirOffset, (int) dirSize);
            for (i = 0; i + 46 <= dir.limit() && dir.getInt(i) == 0x02014b50; ) {
                int nameLen = dir.getShort(i + 28) & 0xffff, extraLen = dir.getShort(i + 30) & 0xffff;
                String name = new String(dir.array(), i + 46, nameLen, StandardCharsets.ISO_8859_1);
                long unpacked = dir.getInt(i + 24) & 0xffffffffL;
                if (unpacked == 0xffffffffL)   // the real size leads the zip64 extra field (id 1)
                    for (int x = i + 46 + nameLen; x + 12 <= i + 46 + nameLen + extraLen;
                         x += 4 + (dir.getShort(x + 2) & 0xffff))
                        if (dir.getShort(x) == 1) {
                            unpacked = dir.getLong(x + 4);
                            break;
                        }
                if (name.startsWith(prefix)) {
                    bytes += unpacked;
                    game |= name.equals(prefix + GAME_BINARY);
                    String dlc = name.startsWith(prefix + "dlc/") ? name.substring(prefix.length() + 4) : "";
                    if (dlc.indexOf('/') > 0 && !dlcs.contains(dlc = dlc.substring(0, dlc.indexOf('/'))))
                        dlcs.add(dlc);
                }
                i += 46 + nameLen + extraLen + (dir.getShort(i + 32) & 0xffff);
            }
        }
    }

    /** len bytes of the file from pos, little-endian. */
    private static ByteBuffer read(FileChannel ch, long pos, int len) throws IOException {
        ByteBuffer b = ByteBuffer.allocate(len).order(ByteOrder.LITTLE_ENDIAN);
        while (b.hasRemaining() && ch.read(b, pos + b.position()) > 0)
            ;
        if (b.hasRemaining())
            throw new IOException(DAMAGED);
        return b;
    }

    /** Moves src's entries into dest, replacing what is there; folders down to `merge` levels are merged instead. */
    private static void moveInto(File src, File dest, int merge) throws IOException {
        dest.mkdirs();
        for (File f : src.listFiles()) {
            File to = new File(dest, f.getName());
            if (merge > 0 && f.isDirectory())
                moveInto(f, to, merge - 1);
            else {
                deleteTree(to);
                if (!f.renameTo(to))
                    throw new IOException("Couldn't move the imported files into place: " + f + " → " + to);
            }
        }
    }

    /** Runs assets/patch-shaders.sh on the game folder: the game's GLSL 1.20 shaders as GLSL ES. */
    private void patchShaders(File game) throws Exception {
        File script = new File(getFilesDir(), "patch-shaders.sh");
        try (InputStream in = getAssets().open("patch-shaders.sh")) {
            Files.copy(in, script.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        Process p = new ProcessBuilder("/system/bin/sh", script.getPath(), game.getPath())
                .redirectErrorStream(true).start();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        copy(p.getInputStream(), out);
        if (p.waitFor() != 0)
            throw new IOException("Couldn't convert the game's shaders: " + out.toString().trim());
        Log.i(TAG, out.toString().trim());
    }

    /** Deletes dir and everything in it (symlinks themselves, never what they point to). */
    private static void deleteTree(File dir) throws IOException {
        if (!Files.exists(dir.toPath(), LinkOption.NOFOLLOW_LINKS))
            return;
        try (Stream<Path> paths = Files.walk(dir.toPath())) {
            for (Path p : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator)
                Files.delete(p);
        }
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[1 << 16];
        for (int n; (n = in.read(buf)) > 0; )
            out.write(buf, 0, n);
    }

    /**
     * External storage is not executable, and the game finds its data next to its binary
     * (_linuxnosteam/..). So the game runs from a private mirror of the game folder: a real
     * _linuxnosteam/ holding copies of the binary and lib64/, and symlinks to everything else.
     */
    private static File mirrorGame(File game, File mirror) throws Exception {
        link(game, mirror, "_linuxnosteam");
        File linux = new File(game, "_linuxnosteam");
        File mirrorLinux = new File(mirror, "_linuxnosteam");
        copyGameBinary(new File(linux, "darkest.bin.x86_64"), new File(mirrorLinux, "darkest.bin.x86_64"));
        File[] libs = new File(linux, "lib64").listFiles();
        if (libs != null)
            for (File lib : libs)
                copyIfChanged(lib, new File(mirrorLinux, "lib64/" + lib.getName()));
        link(linux, mirrorLinux, "darkest.bin.x86_64", "lib64");
        return mirror;
    }

    /** Symlinks every entry of dir into mirror, except the names given and names already there. */
    private static void link(File dir, File mirror, String... except) throws Exception {
        mirror.mkdirs();
        String[] names = dir.list();
        if (names == null)
            return;
        outer:
        for (String name : names) {
            for (String e : except)
                if (e.equals(name))
                    continue outer;
            // already there: our symlink, or a file the game wrote itself (it replaces some, like app.log)
            File l = new File(mirror, name);
            if (!Files.exists(l.toPath(), LinkOption.NOFOLLOW_LINKS))
                Os.symlink(new File(dir, name).getAbsolutePath(), l.getAbsolutePath());
        }
    }

    /** Copies src to dest (made executable) unless dest already has the same size and time. */
    private static void copyIfChanged(File src, File dest) throws Exception {
        if (!src.isFile() || (dest.length() == src.length() && dest.lastModified() == src.lastModified()))
            return;
        dest.getParentFile().mkdirs();
        Files.copy(src.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING);
        dest.setLastModified(src.lastModified());
        dest.setExecutable(true);
    }

    /**
     * Copies the game's binary to dest with patchModLoader applied, once per binary: dest.stamp holds the
     * source's size and time.
     */
    private static void copyGameBinary(File src, File dest) throws Exception {
        File stampFile = new File(dest.getPath() + ".stamp");
        String stamp = src.length() + " " + src.lastModified();
        if (dest.isFile() && stampFile.isFile() && stamp.equals(new String(Files.readAllBytes(stampFile.toPath()))))
            return;
        dest.getParentFile().mkdirs();
        Files.copy(src.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING);
        dest.setExecutable(true);
        patchModLoader(dest);
        Files.write(stampFile.toPath(), stamp.getBytes());
    }

    /**
     * Makes UGCProjectMetadata::Load read every mod's project.xml with the game's JSON reader. It takes
     * that reader only when the path holds ".json", and its XML reader drops every value (see unpackMods),
     * so mods once went to mods/<title>.json/. But the game names a curio's sprite by its .skel's path cut
     * at the last "." twice, so a "." in a mod's folder gave all its curios the folder's name. The patch
     * is the je after Load's strstr(path, ".json"), found by its bytes: in GOG's and Steam's builds alike.
     */
    private static void patchModLoader(File binary) throws IOException {
        //  be ????          mov   esi, ".json"
        //  4c 89 ff         mov   rdi, r15
        //  e8 ????????      call  strstr
        //  48 85 c0         test  rax, rax
        //  74 30            je    (the XML reader)    → 90 90
        //  48 89 df ...  e8 call  ReadJSONFile(rbx, r12, r14)
        final int[] code = { 0xbe, -1, -1, -1, -1, 0x4c, 0x89, 0xff, 0xe8, -1, -1, -1, -1, 0x48, 0x85, 0xc0,
                0x74, 0x30, 0x48, 0x89, 0xdf, 0x4c, 0x89, 0xe6, 0x4c, 0x89, 0xf2, 0xe8 };
        final int je = 16;
        try (FileChannel ch = FileChannel.open(binary.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            MappedByteBuffer b = ch.map(FileChannel.MapMode.READ_WRITE, 0, ch.size());
            int found = -1;
            outer:
            for (int i = 0, end = b.limit() - code.length; i <= end; i++) {
                for (int j = 0; j < code.length; j++)
                    if (code[j] >= 0 && (b.get(i + j) & 0xff) != code[j])
                        continue outer;
                if (found >= 0) {
                    Log.w(TAG, "mod loader not patched: its code is in the binary more than once");
                    return;
                }
                found = i;
            }
            if (found < 0) {
                Log.w(TAG, "mod loader not patched: its code isn't in the binary");
                return;
            }
            b.put(found + je, (byte) 0x90).put(found + je + 1, (byte) 0x90);
            b.force();
            Log.i(TAG, "mod loader patched at 0x" + Integer.toHexString(found + je));
        }
    }

    /** Copies assets/<dir>/* to dest once per installed APK version (tracked in dest/.stamp). */
    private void extractAssets(String dir, File dest) throws Exception {
        String stamp = Long.toString(getPackageManager().getPackageInfo(getPackageName(), 0).lastUpdateTime);
        File stampFile = new File(dest, ".stamp");
        if (stampFile.exists() && stamp.equals(new String(Files.readAllBytes(stampFile.toPath()))))
            return;
        dest.mkdirs();
        for (String name : getAssets().list(dir)) {
            try (InputStream in = getAssets().open(dir + "/" + name);
                 OutputStream out = new FileOutputStream(new File(dest, name))) {
                copy(in, out);
            }
        }
        Files.write(stampFile.toPath(), stamp.getBytes());
    }
}
