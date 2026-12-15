package com.gathin.tvhome;

import android.accessibilityservice.AccessibilityService;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.widget.TextView;

import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * family: the gatekeeper. Home's tiles ask for the PIN, but an app can also come forward from a remote button,
 * voice, Recents, a cast or a deep link. This service watches which app is in front and covers a locked one with
 * the PIN pad, wherever it came from. It also ends an unlock when its visit ends, warns before the free window
 * closes and covers the free apps when it does, and relocks after a long standby.
 *
 * It is an AccessibilityService because that is the one way a third-party app on Android TV is told which window
 * is in front. It reads package and class names only, never window content.
 */
public class FamilyGuardService extends AccessibilityService {
    private static final String TAG = "FamilyGuard";
    private static final long TICK_MS = 15_000;
    /** TCL's current-source setting: the hardware device id of the input on screen (HDMI 15-18, tuner 2). */
    static final String TCL_INPUT_SETTING = "tcl_sys_tv_input_current_device_id";
    /** Our own screens that change how the launcher behaves: the parent PIN opens them. */
    private static final Set<String> PARENT_SCREENS = new HashSet<>(Arrays.asList(
            LauncherSettingsActivity.class.getName(), HomeSettingsActivity.class.getName()));

    private final Handler handler = new Handler(Looper.getMainLooper());
    /** The running gatekeeper, so the Who's watching screen can hand it a change of profile. */
    private static volatile FamilyGuardService live;
    private String frontPkg, frontClass;
    /** The package whose visit is under way: an unlock ends when another app takes the front. */
    private String visitPkg;
    /** Warnings already shown, by key, so each shows once. */
    private final Set<String> warned = new HashSet<>();
    /** The app whose use is being counted (in front, screen on) and since when, in elapsedRealtime. */
    private String countPkg;
    private long countSince;
    /** Bedtime was on at the last check: its start ends every PIN unlock, as Lock now does. */
    private boolean wasBedtime;
    private TextView warning;
    /** The wind-down dimmer before bedtime, while it is up. */
    private View dimmer;
    private final Runnable hideTask = this::hideWarning;
    private boolean inputUnreadableLogged;
    /** TCL Channel's player showed during this TV app visit: input 21 is its streams, not a cast or no input. */
    private boolean channelSeen;
    /** A visit that starts this soon after a PIN entry inherits the unlock: an app handing over to its next screen. */
    private static final long HANDOFF_MS = 5_000;
    /** Packages that are parts of the TV app's one player: one visit, one unlock. */
    private static final Set<String> TV_PARTS = new HashSet<>(Arrays.asList(
            "com.tcl.channelplus", "com.tcl.tvinput"));
    static final String TCL_CHANNEL = "com.tcl.channelplus";
    static final String TV_SETTINGS = "com.android.tv.settings";
    /** TCL screens that Settings opens (System update is com.tcl.ttvs, "TCSCore"): one visit with Settings. */
    private static final Set<String> SETTINGS_PARTS = new HashSet<>(Arrays.asList(
            "com.tcl.ttvs", "com.tcl.UpdatePeripheral", "com.tcl.onlinesupport", "com.tcl.hearaid",
            "com.tcl.autopair", "com.tcl.useragreement", "com.tcl.factory.view", "com.mediatek.network"));
    static final String GOOGLE_TV_HOME = "com.google.android.apps.tv.launcherx";
    /** Plain Android TV's launcher, home on sets without Google TV (the emulator, older TVs). */
    static final String ANDROID_TV_HOME = "com.google.android.tvlauncher";

    /** A stock home screen: never covered, it ends a visit like ours (what it opens is checked). */
    static boolean stockHome(String pkg) {
        return GOOGLE_TV_HOME.equals(pkg) || ANDROID_TV_HOME.equals(pkg);
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            endSettingsVisit();
            check("tick");
            // The open request (FamilyCompanion.startWaiting) brings the page's changes at once; this is the net
            // under it, once a minute, and the status report's heartbeat.
            if (++ticks % 4 == 0) FamilyCompanion.sync(FamilyGuardService.this);
            reportStatus();
            stepVolume();
            holdVolume();
            checkSleep();
            weeklyRestart();
            windDown();
            handler.postDelayed(this, TICK_MS);
        }
    };

    private int ticks;
    /** An update the companion app asked for, waiting for the TV to be off or on Home (the command's id), or -1. */
    private long updateCmd = -1;
    /** Just after an update, until this uptime: another app's task surfacing (the update ended ours) goes Home
     *  instead of getting the PIN cover, which a leftover installer prompt got on the TV (2026-12-06). */
    private long homeUntil;

    private final BroadcastReceiver screen = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            statusSoon(500);
            countUsage();
            if (Intent.ACTION_SCREEN_OFF.equals(i.getAction())) {
                FamilyGate.screenOff();
                FamilyParentActivity.closeSession();
                handler.postDelayed(FamilyGuardService.this::tryUpdate, 2_000);
            } else {
                // After a standby as long as the relock time, whoever was watching may not be: back to the
                // household's rules, and the children's names on screen if there are profiles.
                if (FamilyGate.screenOn(c)) {
                    FamilyStore st = new FamilyStore(c);
                    st.setActiveProfile(null);
                    if (!st.profiles().isEmpty()) handler.postDelayed(() -> FamilyWhoActivity.show(c), 1500);
                }
                // What was in front when the screen went off may have closed in the dark without a window event:
                // ask the active window again (learnFront checks it), as after a restart.
                frontPkg = null;
                frontClass = null;
                handler.postDelayed(FamilyGuardService.this::learnFront, 1_000);
                handler.postDelayed(FamilyGuardService.this::learnFront, 3_000);   // no-op once one has answered
            }
        }
    };

    private ContentObserver inputObserver;

    private final FamilyCompanion.Listener companion = new FamilyCompanion.Listener() {
        @Override
        public void onRulesChanged() {
            handler.post(() -> check("companion"));
        }

        @Override
        public void onMessage(String text) {
            handler.post(() -> showMessage(text));
        }

        @Override
        public void onSnapshot(long id) {
            handler.post(() -> snapshot(id));
        }

        @Override
        public void onCommand(long id, String action, String value) {
            handler.post(() -> runCommand(id, action, value));
        }
    };

    // Companion page: commands, the volume limit, the sleep timer -----------------------------------------------

    private android.media.AudioManager audio() {
        return (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
    }

    private boolean screenOn() {
        return ((android.os.PowerManager) getSystemService(POWER_SERVICE)).isInteractive();
    }

    /**
     * The update the companion app asked for, once nobody is watching: the screen is off, or Home is in front with no
     * app open. Installing restarts the launcher and with it this service, so it never cuts into a show.
     */
    private void tryUpdate() {
        if (updateCmd < 0) return;
        if (screenOn() && !(getPackageName().equals(frontPkg) && visitPkg == null)) {
            Log.i(TAG, "update waits for the TV to be off or on Home");
            return;
        }
        long id = updateCmd;
        updateCmd = -1;
        if (!FamilyUpdate.allowed(this)) {
            done(id, false, getString(R.string.family_update_not_allowed_short));
            return;
        }
        Log.i(TAG, "update starts");
        FamilyUpdate.install(this, err -> done(id, err == null, err));
    }

    /** A page command. Parent-initiated, so an input opens without the PIN. Answers the page with the outcome. */
    private void runCommand(long id, String action, String value) {
        Log.i(TAG, "command " + action + (value == null || "pin".equals(action) ? "" : " " + value));
        android.media.AudioManager am = audio();
        int ui = android.media.AudioManager.FLAG_SHOW_UI;
        try {
            switch (action) {
                case "update":
                    updateCmd = id;
                    tryUpdate();
                    return;
                case "home":
                    performGlobalAction(GLOBAL_ACTION_HOME);
                    done(id, true, null);
                    break;
                case "off":
                    turnOff();
                    handler.postDelayed(() -> done(id, !screenOn(), screenOn() ? "The TV stayed on" : null), 3000);
                    return;
                case "on":
                    if (screenOn()) {
                        done(id, true, "The TV was already on");
                        return;
                    }
                    wake();
                    handler.postDelayed(() -> done(id, screenOn(), screenOn() ? null : "The TV didn't wake"), 2500);
                    return;
                case "volume": {
                    int want = Integer.parseInt(value), cap = new FamilyStore(this).volumeMax();
                    int v = cap > 0 ? Math.min(want, cap) : want;
                    if (am.isStreamMute(android.media.AudioManager.STREAM_MUSIC)) {
                        am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC,
                                android.media.AudioManager.ADJUST_UNMUTE, 0);
                    }
                    am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, v, ui);
                    done(id, true, v < want ? "Held to the limit, " + cap : null);
                    break;
                }
                case "mute":
                case "unmute":
                    am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, "mute".equals(action)
                            ? android.media.AudioManager.ADJUST_MUTE : android.media.AudioManager.ADJUST_UNMUTE, ui);
                    done(id, true, null);
                    break;
                case "input":
                    done(id, openInput(value), null);
                    break;
                case "menu":       // the remote's Menu key: TCL's quick settings panel (the system does this for the key)
                    FamilyGate.grant(TV_SETTINGS);
                    startTclService(menuPanel());
                    done(id, true, null);
                    break;
                case "sources":    // the remote's Input key: TCL's quick panel, opened on its input list
                    startTclService(inputPanel());
                    done(id, true, null);
                    break;
                case "restart":    // the TV's own power menu, Restart: clears a wedged audio service (2026-12-11)
                    restartTv(false, (ok, err) -> done(id, ok, err));
                    return;
                case "profile": {  // who is watching, set from the page; "" for nobody (the household's rules)
                    FamilyStore st = new FamilyStore(this);
                    String want = value == null || value.isEmpty() ? null : value;
                    if (want != null && !st.profiles().containsKey(want)) {
                        done(id, false, "No such child on the TV");
                        return;
                    }
                    switchTo(want);
                    done(id, true, null);
                    break;
                }
                case "pin": {      // a forgotten PIN reset from the companion app: "length:iterations:salt:hash"
                    int colon = value == null ? -1 : value.indexOf(':');
                    int length = colon > 0 ? Integer.parseInt(value.substring(0, colon)) : 0;
                    String stored = colon > 0 ? value.substring(colon + 1) : null;
                    if (length < FamilyPin.MIN_LENGTH || length > FamilyPin.MAX_LENGTH || !FamilyPin.validHash(stored)) {
                        done(id, false, "The TV couldn't read the new PIN");
                        return;
                    }
                    new FamilyStore(this).setPinHash(stored, length);
                    android.widget.Toast.makeText(this, R.string.family_guard_pin_changed,
                            android.widget.Toast.LENGTH_LONG).show();
                    done(id, true, "The TV has the new PIN");
                    break;
                }
                default:
                    done(id, false, "Unknown command");
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "command " + action + ": " + e);
            done(id, false, "The TV couldn't do that");
        }
        statusSoon(1500);
    }

    /** TCL's quick settings panel, which the remote's Menu key opens. */
    static Intent menuPanel() {
        return new Intent("com.tcl.settings.SHOW_WINDOW").setComponent(new android.content.ComponentName(
                TV_SETTINGS, "com.tcl.settings.ShowWindowService")).putExtra("Type", "quicksettings");
    }

    /** TCL's quick panel opened on its input list, which the remote's Input key opens. */
    static Intent inputPanel() {
        return new Intent("com.tcl.quickpanel.show.window").setComponent(new android.content.ComponentName(
                "com.tcl.suspension", "com.tcl.suspension.DismissService")).putExtra("openInput", true);
    }

    /** TCL's panels are services of system apps; an app in the background can only start them in the foreground. */
    private void startTclService(Intent i) {
        if (!screenOn()) wake();
        try {
            if (startService(i) == null) throw new IllegalStateException("not found: " + i.getComponent());
        } catch (IllegalStateException e) {
            if (android.os.Build.VERSION.SDK_INT < 26 || e.getMessage() != null && e.getMessage().startsWith("not found")) throw e;
            startForegroundService(i);
        }
    }

    private void done(long id, boolean ok, String error) {
        FamilyCompanion.commandDone(this, id, ok, error);
        statusSoon(1000);
    }

    /** Live TV (the antenna) or one of the input tiles' inputs, without the PIN: a parent chose it. */
    private boolean openInput(String key) {
        Intent i;
        if ("live".equals(key)) {
            i = getPackageManager().getLeanbackLaunchIntentForPackage(FamilyTileActivity.TV_APP);
            if (i == null) i = getPackageManager().getLaunchIntentForPackage(FamilyTileActivity.TV_APP);
            if (i == null) return false;
            FamilyGate.grant(FamilyTileActivity.TV_APP);
        } else {
            String suffix = new FamilyStore(this).inputs().get(key);
            String inputId = suffix == null ? null : FamilyTileActivity.findInput(this, suffix);
            if (inputId == null) return false;
            i = FamilyTileActivity.inputIntent(inputId);
            FamilyGate.grant(FamilyTileActivity.TV_APP_INPUT);
        }
        if (!screenOn()) wake();
        startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        return true;
    }

    /** Standby, as the remote's power button would: the accessibility service's lock-screen action. */
    private void turnOff() {
        if (android.os.Build.VERSION.SDK_INT >= 28) performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN);
    }

    @SuppressWarnings("deprecation")
    private void wake() {
        android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
        android.os.PowerManager.WakeLock wl = pm.newWakeLock(android.os.PowerManager.FULL_WAKE_LOCK
                | android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP, "family:wake");
        wl.acquire(3000);
    }

    /** A volume step set to "turn the volume to it" has started: once, while the screen is on (or when it next is). */
    private void stepVolume() {
        if (!screenOn()) return;
        int to = new FamilyStore(this).volumeToSet();
        if (to <= 0) return;
        audio().setStreamVolume(android.media.AudioManager.STREAM_MUSIC, to, android.media.AudioManager.FLAG_SHOW_UI);
        Log.i(TAG, "volume step: set to " + to);
    }

    /** Pulls the volume back to the limit (the remote, or an app, raised it). */
    private void holdVolume() {
        int cap = new FamilyStore(this).volumeMax();
        if (cap <= 0) return;
        android.media.AudioManager am = audio();
        if (am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) > cap) {
            am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, cap, android.media.AudioManager.FLAG_SHOW_UI);
            Log.i(TAG, "volume held to " + cap);
        }
    }

    private final BroadcastReceiver volume = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            handler.post(FamilyGuardService.this::holdVolume);
            statusSoon(1000);
        }
    };

    /** Bedtime just started with the screen on: the sleep timer turns the TV off after the parent's minutes,
     *  with its usual warnings, unless a parent already set an earlier one. The page shows it and can cancel it. */
    private void bedOff() {
        FamilyStore store = new FamilyStore(this);
        int m = store.bedOff();
        if (m <= 0 || !screenOn()) return;
        long at = System.currentTimeMillis() + m * 60_000L, cur = store.sleepAt();
        if (cur > System.currentTimeMillis() && cur <= at) return;
        Log.i(TAG, "bedtime: off in " + m + " min");
        store.setSleepAt(at);
    }

    private String sleepWarned;

    /** The sleep timer: warnings 5 and 1 minutes ahead, then standby. A time long past (the TV was off) is dropped. */
    private void checkSleep() {
        FamilyStore store = new FamilyStore(this);
        long at = store.sleepAt();
        if (at <= 0) return;
        long left = at - System.currentTimeMillis();
        if (left <= 0) {
            store.setSleepAt(0);
            if (left > -10 * 60_000L && screenOn()) {
                Log.i(TAG, "sleep timer: off");
                turnOff();
            }
            return;
        }
        int m = (int) ((left + 59_999) / 60_000);
        if ((m == 5 || m == 1) && screenOn()) {
            String key = at + "/" + m;
            if (!key.equals(sleepWarned)) {
                sleepWarned = key;
                showWarning(getResources().getQuantityString(R.plurals.family_guard_sleep_warning, m, m), 15_000);
            }
        }
    }

    // Restart: through the TV's own power menu ------------------------------------------------------------------

    /** The power menu's Restart button on TCL's Google TV (its system UI's own dialog). Labels are the fallback. */
    private static final String[] RESTART_IDS = {"com.android.systemui:id/ac_restart_layout",
            "com.android.systemui:id/restart"};
    /** Only a button in the system's own windows is ever pressed, never one in an app. */
    private static final Set<String> SYSTEM_UI = new HashSet<>(Arrays.asList("com.android.systemui", "android"));
    private boolean restarting;

    /** From the Parent area. False when the service isn't running (nothing happened). */
    static boolean restart(java.util.function.BiConsumer<Boolean, String> done) {
        FamilyGuardService g = live;
        if (g == null) return false;
        g.restartTv(false, done);
        return true;
    }

    /**
     * Restarts the TV the way a parent would by hand: opens its power menu and presses Restart. An app can't reboot
     * Android itself (REBOOT is a system permission), but the accessibility service may open the power menu and press
     * one of its buttons. If the button isn't found, the menu stays open for the remote. With the screen off before
     * (or {@code quiet}), the TV goes back to standby once it is up again.
     */
    private void restartTv(boolean quiet, java.util.function.BiConsumer<Boolean, String> done) {
        if (restarting) {
            done.accept(false, "A restart is already under way");
            return;
        }
        restarting = true;
        boolean wasOn = screenOn();
        if (!wasOn) wake();
        handler.postDelayed(() -> {
            if (!performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)) {
                restarting = false;
                done.accept(false, "The TV didn't open its power menu");
                return;
            }
            pressRestart(quiet || !wasOn, wasOn, done, 0);
        }, wasOn ? 0 : 2_000);
    }

    private void pressRestart(boolean quiet, boolean wasOn, java.util.function.BiConsumer<Boolean, String> done, int tries) {
        android.view.accessibility.AccessibilityNodeInfo button = restartButton();
        if (button == null) {
            if (tries < 12) {
                handler.postDelayed(() -> pressRestart(quiet, wasOn, done, tries + 1), 500);
                return;
            }
            restarting = false;
            Log.w(TAG, "restart: no Restart button in the power menu");
            if (!wasOn) {          // nobody is there to use the remote: close the menu, back to standby
                performGlobalAction(GLOBAL_ACTION_BACK);
                turnOff();
                done.accept(false, "The TV's power menu had no Restart button the launcher knows");
            } else {
                done.accept(false, "The power menu is open on the TV: choose Restart with the remote");
            }
            return;
        }
        Log.i(TAG, "restart: pressing " + button.getViewIdResourceName() + " \"" + button.getText() + "\"");
        FamilyStore st = new FamilyStore(this);
        if (quiet) st.setRestartQuietUntil(System.currentTimeMillis() + 15 * 60_000L);
        if (!button.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)) {
            restarting = false;
            st.setRestartQuietUntil(0);
            done.accept(false, "The TV didn't take the press on Restart: choose it with the remote");
            return;
        }
        done.accept(true, null);
        // Still running a minute later: the press didn't restart it (a confirmation, say). Let a parent try again.
        handler.postDelayed(() -> {
            restarting = false;
            st.setRestartQuietUntil(0);
            Log.w(TAG, "restart: still up a minute after pressing Restart");
        }, 60_000);
    }

    /** How long after the PIN a Settings unlock stands without a Settings window: its first panel can take a moment. */
    private static final long SETTINGS_PANEL_MS = 5_000;

    /**
     * Whether Settings (or a TCL screen it opens) has a window on screen. TCL's Settings menus are panels drawn over
     * whatever is behind, so Home can be in front while one shows. Reads each window's package name only, on the
     * main display: TCL keeps a hidden Settings window on a second one (2026-12-11), which would never let it end. Also true
     * just after the PIN opened Settings, before its first panel is up (Home surfaced 0.1 s after it, 2026-12-12).
     */
    static boolean settingsOnScreen() {
        FamilyGuardService s = live;
        if (FamilyGate.grantedWithin(TV_SETTINGS, SETTINGS_PANEL_MS)) return true;
        return s != null && s.settingsWindow();
    }

    private boolean settingsWindow() {
        try {
            for (android.view.accessibility.AccessibilityWindowInfo w : getWindows()) {
                android.view.accessibility.AccessibilityNodeInfo r = w.getRoot();
                if (r == null || r.getPackageName() == null) continue;
                String p = r.getPackageName().toString();
                if (TV_SETTINGS.equals(p) || SETTINGS_PARTS.contains(p)) return true;
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "settings windows: " + e);
        }
        return false;
    }

    /**
     * Each tick: once no Settings window is left, the visit is over. Its PIN unlock ends (an Allow for a while lasts
     * its time), and Settings stops counting as in front: Home can come back without a window event, and the tick
     * then covered Home with the Settings PIN (2026-12-12 09:07).
     */
    private void endSettingsVisit() {
        if (!screenOn() || settingsOnScreen()) return;
        if (TV_SETTINGS.equals(frontPkg)) {
            Log.i(TAG, "settings closed: no longer in front");
            frontPkg = null;
            frontClass = null;
            if (TV_SETTINGS.equals(visitPkg)) visitPkg = null;
        }
        if (FamilyGate.isUnlocked(this, TV_SETTINGS) && !FamilyGate.timed(TV_SETTINGS)) {
            Log.i(TAG, "settings closed: its unlock ends");
            FamilyGate.revoke(TV_SETTINGS);
        }
    }

    /** Restart in the system's power menu: by TCL's view id, else by the label the system UI or Android uses. */
    private android.view.accessibility.AccessibilityNodeInfo restartButton() {
        List<android.view.accessibility.AccessibilityNodeInfo> roots = new java.util.ArrayList<>();
        try {
            for (android.view.accessibility.AccessibilityWindowInfo w : getWindows()) {
                android.view.accessibility.AccessibilityNodeInfo r = w.getRoot();
                if (r != null) roots.add(r);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "restart: windows: " + e);
        }
        android.view.accessibility.AccessibilityNodeInfo active = getRootInActiveWindow();
        if (active != null) roots.add(active);
        List<String> labels = restartLabels();
        for (android.view.accessibility.AccessibilityNodeInfo root : roots) {
            if (!SYSTEM_UI.contains(String.valueOf(root.getPackageName()))) continue;
            for (String id : RESTART_IDS) {
                for (android.view.accessibility.AccessibilityNodeInfo n : root.findAccessibilityNodeInfosByViewId(id)) {
                    android.view.accessibility.AccessibilityNodeInfo c = clickable(n);
                    if (c != null) return c;
                }
            }
            for (String label : labels) {
                for (android.view.accessibility.AccessibilityNodeInfo n : root.findAccessibilityNodeInfosByText(label)) {
                    CharSequence t = n.getText() != null ? n.getText() : n.getContentDescription();
                    if (t == null || !label.equalsIgnoreCase(t.toString().trim())) continue;
                    android.view.accessibility.AccessibilityNodeInfo c = clickable(n);
                    if (c != null) return c;
                }
            }
        }
        return null;
    }

    /** The node, or the nearest parent that takes a click (a label inside a button). */
    private static android.view.accessibility.AccessibilityNodeInfo clickable(android.view.accessibility.AccessibilityNodeInfo n) {
        for (int i = 0; n != null && i < 4; i++, n = n.getParent()) {
            if (n.isClickable() && n.isEnabled()) return n;
        }
        return null;
    }

    /** "Restart" in the TV's language: the system UI's own string, Android's power-menu string, then English. */
    private List<String> restartLabels() {
        List<String> out = new java.util.ArrayList<>();
        try {
            android.content.res.Resources r = getPackageManager().getResourcesForApplication("com.android.systemui");
            int id = r.getIdentifier("restart", "string", "com.android.systemui");
            if (id != 0) out.add(r.getString(id));
        } catch (Exception e) {
            Log.w(TAG, "restart: system UI label: " + e);
        }
        android.content.res.Resources sys = android.content.res.Resources.getSystem();
        int id = sys.getIdentifier("global_action_restart", "string", "android");
        if (id != 0) out.add(sys.getString(id));
        out.add("Restart");
        out.add("Reboot");
        return out;
    }

    /** The weekly restart: Sunday between 3 and 4 a.m., once, only while the screen is off and after 12 h up. */
    private void weeklyRestart() {
        FamilyStore st = new FamilyStore(this);
        if (!st.restartWeekly() || restarting) return;
        ZonedDateTime now = ZonedDateTime.now();
        boolean nightly = st.restartNightly();
        FamilyPolicy.WeeklyRestart w = FamilyPolicy.weeklyRestart(now, st.restartLast(), screenOn(),
                SystemClock.elapsedRealtime(), nightly);
        if (w == FamilyPolicy.WeeklyRestart.WAIT) return;
        st.setRestartLast(now.toLocalDate().toString());
        if (w == FamilyPolicy.WeeklyRestart.SKIP) {
            Log.i(TAG, "weekly restart: skipped, the TV restarted in the last 12 h");
            return;
        }
        Log.i(TAG, "weekly restart");
        FamilyCompanion.event(this, "restart", nightly ? "nightly" : "weekly", null);
        restartTv(true, (ok, err) -> {
            if (!ok) {
                Log.w(TAG, "weekly restart: " + err);
                FamilyCompanion.event(this, "restart", "failed: " + err, null);
            }
        });
    }

    // Companion page: status and snapshots ----------------------------------------------------------------------

    private String lastStatus;
    private long lastStatusAt;
    private final Runnable statusTask = this::reportStatus;

    /** After a window change, a moment later, so the new app's media session is up. */
    private void statusSoon(long ms) {
        handler.removeCallbacks(statusTask);
        handler.postDelayed(statusTask, ms);
    }

    /** Tells the page what is on screen when that changed, and at least once a minute while it hasn't. */
    private void reportStatus() {
        if (!FamilyCompanion.paired(this)) return;
        try {
            boolean on = ((android.os.PowerManager) getSystemService(POWER_SERVICE)).isInteractive();
            org.json.JSONObject j = new org.json.JSONObject().put("screen", on);
            if (on && frontPkg != null) {
                j.put("pkg", frontPkg).put("label", frontLabel());
                FamilyMedia.Now m = FamilyMedia.now(this, frontPkg);
                if (m != null) j.put("title", m.title).put("sub", m.sub).put("playing", m.playing);
                android.media.AudioManager am = audio();
                j.put("volume", am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC))
                        .put("muted", am.isStreamMute(android.media.AudioManager.STREAM_MUSIC));
            }
            // Today's minutes of each app with a daily limit, for the page's "23 of 60 min": whoever is watching
            // in "used", and everyone's in "used_by" ("_" for the household), with who is watching now.
            FamilyStore store = new FamilyStore(this);
            String who = store.activeProfile();
            j.put("profile", who == null ? org.json.JSONObject.NULL : who);
            org.json.JSONObject by = new org.json.JSONObject();
            java.util.List<String> scopes = new java.util.ArrayList<>();
            scopes.add(null);
            scopes.addAll(store.profiles().keySet());
            for (String scope : scopes) {
                FamilyStore ps = FamilyStore.of(this, scope);
                java.util.Map<String, Integer> limits = ps.limits();
                if (limits.isEmpty()) continue;
                java.util.Map<String, Long> used = ps.usedToday();
                org.json.JSONObject u = new org.json.JSONObject();
                for (String pkg : limits.keySet()) {
                    Long sec = used.get(pkg);
                    u.put(pkg, sec == null ? 0 : sec / 60);
                }
                by.put(scope == null ? "_" : scope, u);
                if (scope == null ? who == null : scope.equals(who)) j.put("used", u);
            }
            if (by.length() > 0) j.put("used_by", by);
            j.put("health", FamilyHealth.off(this));   // what is off (TV health), for the page and its alert
            j.put("version", FamilyUpdate.installedName(this));   // which launcher runs, for the page's TV tab
            j.put("code", FamilyUpdate.installedCode(this));
            String s = j.toString();
            long now = android.os.SystemClock.elapsedRealtime();
            if (s.equals(lastStatus) && now - lastStatusAt < 60_000) return;
            lastStatus = s;
            lastStatusAt = now;
            FamilyCompanion.status(this, j);
        } catch (Exception e) {
            Log.w(TAG, "status: " + e);
        }
    }

    private String lastSourceLogged;

    /** android.os.SystemProperties is hidden but readable; empty when this firmware refuses it (as HomeKeyService). */
    private static String systemProperty(String key) {
        try {
            Object value = Class.forName("android.os.SystemProperties").getMethod("get", String.class).invoke(null, key);
            return value == null ? "" : value.toString();
        } catch (ReflectiveOperationException | RuntimeException e) {
            return "";
        }
    }

    /** The front app as a parent would name it. */
    private String frontLabel() {
        String pkg = frontPkg;
        if (pkg.equals(getPackageName())) {
            String c = frontClass == null ? "" : frontClass;
            if (c.endsWith(".FamilyPinActivity")) return "PIN screen";
            if (c.endsWith(".FamilyParentActivity")) return "Parent area";
            if (c.endsWith(".ClockActivity")) return "Clock (idle)";
            return "Home";
        }
        if (GOOGLE_TV_HOME.equals(pkg)) return "Google TV home";
        if (ANDROID_TV_HOME.equals(pkg)) return "Android TV home";
        if (FamilyTileActivity.TV_APP.equals(pkg)) {
            String in = inputKey();
            if (in != null) return label(in);
            String source = systemProperty("persist.sys.curInput");
            String named = FamilyPolicy.sourceLabel(source);
            if (!source.equals(lastSourceLogged)) {
                Log.i(TAG, "TV source: [" + source + "] named " + named);
                lastSourceLogged = source;
            }
            return named != null ? named : "Live TV or an input";
        }
        try {
            android.content.pm.PackageManager pm = getPackageManager();
            return String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)));
        } catch (Exception e) {
            return pkg;
        }
    }

    /** The page's Snapshot: a screenshot of what is on screen, scaled down, as a JPEG. */
    private void snapshot(long id) {
        String label = frontPkg == null ? null : frontLabel();
        if (!((android.os.PowerManager) getSystemService(POWER_SERVICE)).isInteractive()) {
            FamilyCompanion.snapshot(this, id, null, false, label, "The TV screen is off");
            return;
        }
        if (android.os.Build.VERSION.SDK_INT < 30) {
            FamilyCompanion.snapshot(this, id, null, false, label, "This TV can't take screenshots");
            return;
        }
        shoot(id, label);
    }

    @android.annotation.TargetApi(30)
    private void shoot(long id, String label) {
        takeScreenshot(android.view.Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
            @Override
            public void onSuccess(ScreenshotResult r) {
                new Thread(() -> encode(id, r, label), "family-snapshot").start();
            }

            @Override
            public void onFailure(int code) {
                Log.w(TAG, "screenshot failed: " + code);
                FamilyCompanion.snapshot(FamilyGuardService.this, id, null, false, label,
                        "The TV couldn't take a screenshot (code " + code + ")");
            }
        });
    }

    @android.annotation.TargetApi(30)
    private void encode(long id, ScreenshotResult r, String label) {
        android.hardware.HardwareBuffer hb = r.getHardwareBuffer();
        try {
            android.graphics.Bitmap hw = android.graphics.Bitmap.wrapHardwareBuffer(hb, r.getColorSpace());
            if (hw == null) throw new IllegalStateException("no bitmap");
            android.graphics.Bitmap sw = hw.copy(android.graphics.Bitmap.Config.ARGB_8888, false);
            hw.recycle();
            int w = FamilySnap.WIDTH, h = Math.round(sw.getHeight() * (float) w / sw.getWidth());
            android.graphics.Bitmap small = android.graphics.Bitmap.createScaledBitmap(sw, w, h, true);
            if (small != sw) sw.recycle();
            int[] px = new int[w * h];
            small.getPixels(px, 0, w, 0, 0, w, h);
            int[] sample = new int[px.length / 97 + 1];
            for (int i = 0, k = 0; i < px.length && k < sample.length; i += 97, k++) sample[k] = px[i];
            boolean dark = FamilySnap.mostlyBlack(sample);
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            small.compress(android.graphics.Bitmap.CompressFormat.JPEG, 75, out);
            small.recycle();
            FamilyCompanion.snapshot(this, id, out.toByteArray(), dark, label, null);
        } catch (Exception e) {
            Log.w(TAG, "snapshot: " + e);
            FamilyCompanion.snapshot(this, id, null, false, label, "The TV couldn't encode the screenshot");
        } finally {
            hb.close();
        }
    }

    /** Hands the screen to another profile: the time so far counts for the one before, then the rules change. */
    void switchTo(String profile) {
        countUsage();
        new FamilyStore(this).setActiveProfile(profile);
        warned.clear();
        FamilyCompanion.event(this, "who", FamilyStore.of(this, null).profileName(profile), null);
        statusSoon(300);
        check("profile");
    }

    /** From the Who's watching screen, on the main thread: through the gatekeeper when it runs. */
    static void switchProfile(Context ctx, String profile) {
        FamilyGuardService g = live;
        if (g != null) g.switchTo(profile);
        else new FamilyStore(ctx).setActiveProfile(profile);
    }

    @Override
    protected void onServiceConnected() {
        // A reconnect can bring a new instance while the old one's listener is still registered, and each one then
        // ran every command from the page (an update started three times on the TV, 2026-12-06).
        FamilyGuardService old = live;
        if (old != null && old != this) FamilyCompanion.removeListener(old.companion);
        live = this;
        // A restart (a reboot, an update) can't know who is in front of the TV: the household's rules until picked.
        new FamilyStore(this).setActiveProfile(null);
        FamilyLooks.refresh(this);   // the default theme on a new TV; the current one again after an update
        FamilyGate.restoreTimed(this);   // an Allow for a while outlives an update, not a reboot
        FamilyCompanion.addListener(companion);
        FamilyCompanion.sync(this);
        FamilyCompanion.startWaiting(this);
        super.onServiceConnected();
        ServiceRepair.connected(this, getClass());   // put back after a force stop, like upstream's key helpers
        IntentFilter f = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SCREEN_ON);
        registerReceiver(screen, f);
        registerReceiver(volume, new IntentFilter("android.media.VOLUME_CHANGED_ACTION"));
        inputObserver = new ContentObserver(handler) {
            @Override
            public void onChange(boolean selfChange) {
                // Leaving the TV app also changes the input (to 21, none); let the next window event land first.
                handler.postDelayed(() -> {
                    if (FamilyTileActivity.TV_APP.equals(frontPkg)) check("input changed");
                }, 1500);
            }
        };
        try {
            getContentResolver().registerContentObserver(Settings.Secure.getUriFor(TCL_INPUT_SETTING), false,
                    inputObserver);
        } catch (RuntimeException e) {
            Log.w(TAG, "can't watch the TV input setting: " + e);
        }
        // Back from a restart the launcher asked for while the screen was off (the weekly one, or one from the page
        // at night): the TV boots with the screen on, so put it back in standby.
        FamilyStore rs = new FamilyStore(this);
        long quiet = rs.restartQuietUntil();
        if (quiet > 0) {
            rs.setRestartQuietUntil(0);
            if (System.currentTimeMillis() < quiet) handler.postDelayed(() -> {
                if (screenOn()) {
                    Log.i(TAG, "back from a restart with the screen off before it: standby");
                    turnOff();
                }
            }, 20_000);
        }
        wasBedtime = new FamilyStore(this).policy().bedtimeNow(ZonedDateTime.now());
        handler.postDelayed(tick, TICK_MS);
        handler.postDelayed(this::learnFront, 1_000);
        // An update ends every task of ours, Home included, so the TV would wake to whatever app was open before,
        // behind the PIN. It only installs from Home or with the screen off, so Home is where it was.
        SharedPreferences seen = getSharedPreferences("family_guard", MODE_PRIVATE);
        long code = FamilyUpdate.installedCode(this), last = seen.getLong("code", code);
        seen.edit().putLong("code", code).apply();
        if (code != last) {
            Log.i(TAG, "updated from " + last + "; back to Home");
            homeUntil = android.os.SystemClock.uptimeMillis() + 5_000;
            startActivity(new Intent(this, MainActivity.class).setAction(Intent.ACTION_MAIN)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
        }
        Log.i(TAG, "connected; TV input reads " + currentDeviceId());
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent e) {
        if (e.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || e.getPackageName() == null) return;
        countUsage();   // the time so far belongs to what was in front before this window
        String pkg = e.getPackageName().toString();
        if (android.os.SystemClock.uptimeMillis() < homeUntil && !pkg.equals(getPackageName()) && !stockHome(pkg)
                && !"com.android.systemui".equals(pkg)) {
            Log.i(TAG, "after the update, " + pkg + " surfaced; Home instead");
            startActivity(new Intent(this, MainActivity.class).setAction(Intent.ACTION_MAIN)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
            return;
        }
        boolean channelWindow = TCL_CHANNEL.equals(pkg);
        if (TV_PARTS.contains(pkg)) pkg = FamilyTileActivity.TV_APP;
        if (SETTINGS_PARTS.contains(pkg)) pkg = TV_SETTINGS;
        if (FamilyTileActivity.TV_APP.equals(pkg) && !pkg.equals(frontPkg)) {
            tvSettleUntil = SystemClock.uptimeMillis() + TV_SETTLE_MS;
        }
        String cls = e.getClassName() == null ? null : e.getClassName().toString();
        FamilyStore store = new FamilyStore(this);
        if (store.alwaysOpen().contains(pkg) && !pkg.equals(getPackageName())) return;   // overlays: no visit
        if (stockHome(pkg)) {
            // Google TV's launcher routes the remote's app buttons, so it is never covered (that put our PIN, then
            // Google's profile PIN, in front of a free app). Like our Home it ends the visit; what it opens is checked.
            if (visitPkg != null) {
                Log.i(TAG, "visit to " + visitPkg + " ended by " + pkg);
                FamilyGate.endVisit(visitPkg);
                FamilyGate.revoke(FamilyTileActivity.TV_APP_INPUT);
            }
            visitPkg = null;
            channelSeen = false;
            frontPkg = pkg;
            frontClass = cls;
            statusSoon(2000);
            return;
        }
        if (pkg.equals(getPackageName())) {
            // Our PIN pad and tiles sit over the visit; Home ends it (MainActivity.onResume revokes).
            if (MainActivity.class.getName().equals(cls)) {
                visitPkg = null;
                channelSeen = false;
            }
            // A waiting update goes once Home or its idle clock is in front with no app open (tryUpdate checks).
            if (updateCmd >= 0) handler.postDelayed(this::tryUpdate, 2_000);
            if (cls == null || !cls.startsWith(getPackageName())) return;   // a popup inside our app
        } else if (visitPkg != null && !visitPkg.equals(pkg)) {
            boolean handoff = FamilyGate.grantedWithin(visitPkg, HANDOFF_MS);
            Log.i(TAG, "visit to " + visitPkg + " ended by " + pkg + (handoff ? " (handoff)" : ""));
            FamilyGate.endVisit(visitPkg);
            FamilyGate.revoke(FamilyTileActivity.TV_APP_INPUT);
            if (handoff) FamilyGate.grant(pkg);
            visitPkg = null;
            channelSeen = false;
        }
        if (!pkg.equals(getPackageName())) {
            if (visitPkg == null) channelSeen = false;   // a new visit starts clean
            visitPkg = pkg;
            // Back within FamilyGate.BLIP_MS of another app flashing up: the same visit, no second PIN.
            if (FamilyGate.resumeVisit(pkg)) Log.i(TAG, "visit to " + pkg + " resumed after a blip");
        }
        if (channelWindow) channelSeen = true;
        frontPkg = pkg;
        frontClass = cls;
        statusSoon(2000);
        check("window");
    }

    /**
     * After an update, a crash or a turn-off-and-on of the service, no window event says what is already in front,
     * so a locked app kept playing until the next app opened. Ask once for the active window's package (its name
     * only; this is the one use of canRetrieveWindowContent) and treat it as a new visit, which fails closed.
     */
    private void learnFront() {
        if (frontPkg != null) return;
        android.view.accessibility.AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null || root.getPackageName() == null) return;
        String pkg = root.getPackageName().toString();
        Log.i(TAG, "in front at start: " + pkg);
        if (TV_PARTS.contains(pkg)) pkg = FamilyTileActivity.TV_APP;
        frontPkg = pkg;
        if (!pkg.equals(getPackageName()) && !stockHome(pkg)
                && !new FamilyStore(this).alwaysOpen().contains(pkg)) {
            visitPkg = pkg;
        }
        check("start");
    }

    /** Covers the app in front if it needs the PIN now, and shows the free window's warnings. */
    private void check(String why) {
        countUsage();
        boolean bed = new FamilyStore(this).policy().bedtimeNow(ZonedDateTime.now());
        if (bed && !wasBedtime) {
            Log.i(TAG, "bedtime: every unlock ends");
            FamilyGate.revokeAll();
            bedOff();
        }
        wasBedtime = bed;
        // Nothing to cover while the screen is off. A window that shows as the set goes into standby (TCL's own
        // Settings part) was otherwise covered again on every tick all night, and the TV woke to its PIN screen.
        if (!screenOn()) return;
        String pkg = frontPkg;
        if (pkg == null) return;
        if (pkg.equals(getPackageName())) {
            if (PARENT_SCREENS.contains(frontClass) && !FamilyParentActivity.sessionOpen()) {
                cover(pkg, why);
            }
            return;
        }
        if (FamilyParentActivity.sessionOpen() || stockHome(pkg)) return;
        FamilyStore store = new FamilyStore(this);
        if (store.alwaysOpen().contains(pkg)) return;
        if (FamilyTileActivity.TV_APP.equals(pkg)) {
            checkTvApp(store, why);
            return;
        }
        if (FamilyGate.needsPin(this, pkg)) {
            cover(pkg, why);
            return;
        }
        warnAhead(store, pkg);
    }

    /**
     * Counts the app in front toward today's use: the seconds since the last count go to the app counted then, and
     * counting moves to what is in front now, while the screen is on and the app is in front of its own visit (not
     * under our PIN pad or Home). Called before anything changes what is in front, and on every check.
     */
    private void countUsage() {
        long now = SystemClock.elapsedRealtime();
        if (countPkg != null) {
            long seconds = (now - countSince) / 1000;
            if (seconds > 0) {
                new FamilyStore(this).addUsage(countPkg, seconds);
                countSince += seconds * 1000;
            }
        }
        String pkg = frontPkg != null && frontPkg.equals(visitPkg) && screenOn() ? frontPkg : null;
        if (FamilyTileActivity.TV_APP.equals(pkg)) {
            String in = inputKey();
            if (in != null) pkg = in;   // an input with a tile counts on its own; Live TV stays the TV app's
        }
        if (pkg == null ? countPkg != null : !pkg.equals(countPkg)) {
            countPkg = pkg;
            countSince = now;
        }
    }

    /**
     * The TV app plays the HDMI inputs and Live TV (antenna and TCL Channel) alike, so its lock depends on the input
     * on screen: an open HDMI input plays freely, Live TV needs the PIN unless it was unlocked for this visit.
     */
    private void checkTvApp(FamilyStore store, String why) {
        String tv = FamilyTileActivity.TV_APP;
        if (FamilyGate.isUnlocked(this, tv)) return;
        // Lock now and bedtime take every input, the open ones too.
        FamilyPolicy policy = store.policy();
        if (policy.locked || policy.bedtimeNow(ZonedDateTime.now())) {
            cover(tv, why + (policy.locked ? " (locked)" : " (bedtime)"));
            return;
        }
        String in = inputKey();
        if (in != null && policy.overLimit(in)) {
            cover(tv, why + " (limit " + in + ")", in);
            return;
        }
        if (!warnBedtime(store, policy, ZonedDateTime.now()) && in != null) warnLimit(store, policy, in);
        Boolean open = inputOpen(store);
        if (Boolean.TRUE.equals(open)) return;
        // Unreadable: trust an input tile opened this visit rather than cover a game console.
        if (open == null && FamilyGate.isUnlocked(this, FamilyTileActivity.TV_APP_INPUT)) return;
        // The TV app's window shows before the TV has switched to what opened it, so the input still read as the
        // last one: AirPlay from a phone got the PIN for Live TV (2026-12-14). Read it again once it has settled.
        long wait = tvSettleUntil - SystemClock.uptimeMillis();
        if (wait > 0) {
            handler.removeCallbacks(tvSettled);
            handler.postDelayed(tvSettled, wait);
            return;
        }
        cover(tv, why + " (input " + currentDeviceId() + ")");
    }

    /** Until this uptime, the TV app just came to the front and its input may not have switched yet. */
    private long tvSettleUntil;
    private static final long TV_SETTLE_MS = 2_000;
    private final Runnable tvSettled = () -> {
        if (FamilyTileActivity.TV_APP.equals(frontPkg)) check("settled");
    };

    /**
     * True for an open HDMI input or a cast, false for Live TV or a locked input, null when unreadable. TCL reports
     * the hardware device id: HDMI 15-18 and the tuner 2. Everything without hardware reads 21: TCL Channel, AirPlay
     * and no input at all, so 21 counts as Live TV only once TCL Channel's own player has shown in this visit.
     */
    /** The usage and limit key of the input tile on screen ("tvinput.xbox"), or null for Live TV or no tile. */
    private String inputKey() {
        String id = currentDeviceId();
        if (id == null) return null;
        for (java.util.Map.Entry<String, String> e : new FamilyStore(this).inputs().entrySet()) {
            if (("HW" + id).equals(e.getValue())) return FamilyPolicy.INPUT_KEY + e.getKey();
        }
        return null;
    }

    private Boolean inputOpen(FamilyStore store) {
        String id = currentDeviceId();
        if (id == null) return null;
        if ("21".equals(id)) return !channelSeen;
        Set<String> locked = store.lockedInputs();
        for (java.util.Map.Entry<String, String> in : store.inputs().entrySet()) {
            if (in.getValue().equals("HW" + id)) return !locked.contains(in.getKey());
        }
        return false;
    }

    private String currentDeviceId() {
        try {
            String v = Settings.Secure.getString(getContentResolver(), TCL_INPUT_SETTING);
            return v == null || v.trim().isEmpty() ? null : v.trim();
        } catch (RuntimeException e) {
            if (!inputUnreadableLogged) Log.w(TAG, "TV input setting unreadable: " + e);
            inputUnreadableLogged = true;
            return null;
        }
    }

    private void cover(String pkg, String why) {
        cover(pkg, why, null);
    }

    private void cover(String pkg, String why, String key) {
        // A window event from the app can arrive after our PIN screen's own, leaving the app "in front" here while
        // the PIN screen already covers it; each tick then stacked another cover on it.
        if (FamilyPinActivity.showingFor(pkg)) return;
        Log.i(TAG, "cover " + pkg + " " + frontClass + " (" + why + ")");
        hideWarning();
        startActivity(FamilyPinActivity.forCover(this, pkg, key));
    }

    // Free-window warnings ------------------------------------------------------------------------------------

    /** The banners ahead of a lock: bedtime, the app's daily limit, then the end of free time; one per check. */
    private void warnAhead(FamilyStore store, String pkg) {
        FamilyPolicy policy = store.policy();
        ZonedDateTime now = ZonedDateTime.now();
        if (warnBedtime(store, policy, now)) return;
        if (warnLimit(store, policy, pkg)) return;
        warnIfEnding(store, policy, pkg, now);
    }

    /** At each warning minute before bedtime, whatever is on. */
    private boolean warnBedtime(FamilyStore store, FamilyPolicy policy, ZonedDateTime now) {
        long left = policy.bedtimeMinutesAway(now);
        if (left < 0) return false;
        return warnAt(store, left, "bed/" + now.toLocalDate(), m -> getResources().getQuantityString(R.plurals.family_guard_bed_warning, m, m));
    }

    /** At each warning minute before an app's daily limit runs out, unless it was opened with the PIN. */
    private boolean warnLimit(FamilyStore store, FamilyPolicy policy, String pkg) {
        if (FamilyGate.isUnlocked(this, pkg)) return false;
        long seconds = policy.limitSecondsLeft(pkg);
        if (seconds <= 0) return false;
        LocalDate day = store.today();
        String app = label(pkg);
        return warnAt(store, (seconds + 59) / 60, "limit/" + pkg + "/" + day,
                m -> getResources().getQuantityString(R.plurals.family_guard_limit_warning, m, m, app));
    }

    /** An app open only because of free time (the window or Free time now) gets a banner at each warning minute
     *  before free time ends. */
    private void warnIfEnding(FamilyStore store, FamilyPolicy policy, String pkg, ZonedDateTime now) {
        if (FamilyGate.isUnlocked(this, pkg)) return;   // unlocked with the PIN: the window's end doesn't apply
        if (!policy.freeOnlyByWindow(pkg, now)) return;
        long left = policy.freeMinutesLeft(now);
        // A Free time now gets its own key, so it warns even on a day the window already warned.
        String key = policy.bonusMinutesLeft(now) == left ? "bonus" + store.bonusUntil() : "free/" + now.toLocalDate();
        warnAt(store, left, key, m -> getResources().getQuantityString(R.plurals.family_guard_free_warning, m, m));
    }

    /** Shows the banner for the warning minute that minutesLeft falls on, once per key; true when one applies. */
    private boolean warnAt(FamilyStore store, long minutesLeft, String key, java.util.function.IntFunction<String> text) {
        for (int m : store.warnings()) {
            if (minutesLeft <= m && minutesLeft > m - 1) {
                String k = key + "/" + m;
                if (warned.add(k)) {
                    if (warned.size() > 100) {
                        warned.clear();
                        warned.add(k);
                    }
                    Log.i(TAG, "warning " + k);
                    showWarning(text.apply(m));
                }
                return true;
            }
        }
        return false;
    }

    private String label(String pkg) {
        if (pkg.startsWith(FamilyPolicy.INPUT_KEY)) {
            return FamilyTileActivity.label(this, pkg.substring(FamilyPolicy.INPUT_KEY.length()));
        }
        try {
            android.content.pm.PackageManager pm = getPackageManager();
            return String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)));
        } catch (Exception e) {
            return pkg;
        }
    }

    /** A message from the parent's page: the warning banner, held longer. */
    private void showMessage(String text) {
        Log.i(TAG, "message from the page");
        showWarning(text, 30_000);
    }

    private void showWarning(String text) {
        showWarning(text, 10_000);
    }

    private void showWarning(String text, long ms) {
        hideWarning();
        WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        float d = getResources().getDisplayMetrics().density;
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(Color.WHITE);
        t.setTextSize(26);
        int p = Math.round(20 * d);
        t.setPadding(p * 2, p, p * 2, p);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(16 * d);
        bg.setColor(0xE6202830);
        t.setBackground(bg);
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        lp.y = Math.round(48 * d);
        try {
            wm.addView(t, lp);
            warning = t;
            chime();
            handler.removeCallbacks(hideTask);
            handler.postDelayed(hideTask, ms);
        } catch (RuntimeException e) {
            Log.w(TAG, "warning not shown: " + e);
        }
    }

    /** A short double beep at the TV's own media volume, so the warning is heard over a show. */
    private void chime() {
        try {
            android.media.ToneGenerator tone =
                    new android.media.ToneGenerator(android.media.AudioManager.STREAM_MUSIC, 80);
            tone.startTone(android.media.ToneGenerator.TONE_PROP_BEEP2, 400);
            handler.postDelayed(tone::release, 1_000);
        } catch (RuntimeException e) {
            Log.w(TAG, "no chime: " + e);
        }
    }

    /**
     * The last minutes before bedtime dim the screen a little more each minute, so the end doesn't come as a
     * surprise; bedtime's own cover then takes over. Off when the parent turned it off or no bedtime is near.
     */
    private void windDown() {
        FamilyStore store = new FamilyStore(this);
        float alpha = store.bedDim() && screenOn()
                ? FamilyPolicy.windDownAlpha(store.policy().bedtimeMinutesAway(ZonedDateTime.now())) : 0f;
        WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (alpha <= 0f) {
            if (dimmer != null) {
                try {
                    wm.removeView(dimmer);
                } catch (RuntimeException ignored) {
                }
                dimmer = null;
                Log.i(TAG, "wind-down off");
            }
            return;
        }
        if (dimmer == null) {
            View v = new View(this);
            v.setBackgroundColor(Color.BLACK);
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            try {
                wm.addView(v, lp);
                dimmer = v;
                Log.i(TAG, "wind-down on");
            } catch (RuntimeException e) {
                Log.w(TAG, "wind-down not shown: " + e);
                return;
            }
        }
        dimmer.setAlpha(alpha);
    }

    private void hideWarning() {
        if (warning == null) return;
        try {
            ((WindowManager) getSystemService(WINDOW_SERVICE)).removeView(warning);
        } catch (RuntimeException ignored) {
        }
        warning = null;
    }

    @Override
    public void onInterrupt() { }

    @Override
    public void onDestroy() {
        if (live == this) live = null;
        FamilyCompanion.removeListener(companion);
        FamilyCompanion.stopWaiting();
        handler.removeCallbacksAndMessages(null);
        hideWarning();
        try {
            unregisterReceiver(screen);
            unregisterReceiver(volume);
        } catch (RuntimeException ignored) {
        }
        if (inputObserver != null) getContentResolver().unregisterContentObserver(inputObserver);
        // No ServiceRepair.disconnected: the record stays, so Home turns the gatekeeper back on if it was turned
        // off. Turning it off for good is a parent job over ADB (family/README.md).
        super.onDestroy();
    }
}
