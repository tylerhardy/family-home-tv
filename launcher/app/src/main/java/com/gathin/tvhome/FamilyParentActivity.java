package com.gathin.tvhome;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * family: the parent area, opened from the Parent tile after the PIN. Everything a parent changes lives here so
 * nothing needs a rebuild: TV settings, the Play Store, every app, the free window, relock, input locks, the PIN.
 */
public class FamilyParentActivity extends Activity {
    /** The PIN opens the parent area for this long, so moving between its screens doesn't ask again. */
    private static final long SESSION_MS = 10 * 60_000L;
    private static long sessionFrom = -1;

    private static final int MAIN = 0, APPS = 1, APP_LOCKS = 2, WINDOW = 3, INPUTS = 4, THEMES = 5, FREE_NOW = 6, BEDTIME = 7, LIMITS = 8, CHILDREN = 9, HEALTH = 10, BACKGROUNDS = 11;
    /** Opened from the Backgrounds tile: only Backgrounds and Theme, without the PIN; Back leaves. */
    static final String EXTRA_BACKGROUNDS = "backgrounds_only";
    private boolean bgOnly;
    private static final int[] BG_MINUTES = {1, 5, 15, 60, 240, 1440};
    private static final int[] LIMIT_CHOICES = {0, 15, 30, 45, 60, 90, 120, 180};
    private static final int[] ACCESS_TEXT = {R.string.family_access_pin, R.string.family_access_free, R.string.family_access_always};
    private static final int[] RELOCK_CHOICES = {5, 15, 30, 60, 120, 240};
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("h:mm a", Locale.US);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEEE MMM d", Locale.US);

    /** The rules the screens edit: the household's (null), or one child's profile. */
    private FamilyStore store;
    private String editing;
    private int screen = MAIN, locksFrom = MAIN;
    private LinearLayout list;
    private TextView heading, pane;
    /** The screen's note, shown in the side pane when the focused row has no hint of its own. */
    private String screenNote = "";

    static void openSession() { sessionFrom = SystemClock.elapsedRealtime(); }

    static void closeSession() { sessionFrom = -1; }

    static boolean sessionOpen() {
        return sessionFrom >= 0 && SystemClock.elapsedRealtime() - sessionFrom < SESSION_MS;
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        store = FamilyStore.of(this, null);
        bgOnly = getIntent().getBooleanExtra(EXTRA_BACKGROUNDS, false);
        if (bgOnly) screen = BACKGROUNDS;
        float d = getResources().getDisplayMetrics().density;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(FamilyPinActivity.backdrop(this, 0xE6101418));
        int pad = Math.round(40 * d);
        root.setPadding(pad, Math.round(28 * d), pad, pad);
        heading = new TextView(this);
        heading.setTextColor(Color.WHITE);
        heading.setTextSize(30);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(heading);
        ScrollView scroll = new ScrollView(this);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(list);
        // The list on the left, and on the right what the focused row does (or the screen's note).
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.HORIZONTAL);
        body.addView(scroll, new LinearLayout.LayoutParams(Math.round(560 * d), ViewGroup.LayoutParams.MATCH_PARENT));
        pane = new TextView(this);
        pane.setTextColor(0xCCFFFFFF);
        pane.setTextSize(18);
        pane.setLineSpacing(0, 1.15f);
        LinearLayout.LayoutParams paneLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        paneLp.leftMargin = Math.round(48 * d);
        paneLp.topMargin = Math.round(8 * d);
        body.addView(pane, paneLp);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        lp.topMargin = Math.round(16 * d);
        root.addView(body, lp);
        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (bgOnly) {
            // What Home looks like is no rule: no PIN, and nothing past these two screens.
            if (screen != THEMES) screen = BACKGROUNDS;
            render();
            return;
        }
        if (!sessionOpen()) {
            startActivity(FamilyPinActivity.forParent(this));
            finish();
            return;
        }
        openSession();   // each visit keeps the session alive
        render();
        // At most once a day: a new build on offer shows as the update row the next time the list is drawn.
        FamilyUpdate.check(this, false, r -> {
            if (!isFinishing() && r instanceof FamilyUpdate.Offer && screen == MAIN) render();
        });
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (bgOnly) {
            if (screen == THEMES) {
                show(BACKGROUNDS);
            } else {
                finish();
            }
            return;
        }
        if (screen != MAIN) {
            screen = screen == APP_LOCKS ? locksFrom : MAIN;
            render();
            return;
        }
        super.onBackPressed();
    }

    // Screens -------------------------------------------------------------------------------------------------

    /** The screen last drawn, so a redraw of the same screen keeps the focus on the row just changed. */
    private int renderedScreen = -1;
    /** The row each screen last had focus on, so Back lands on the row that opened the sub-screen. */
    private final java.util.Map<Integer, Integer> lastRow = new java.util.HashMap<>();

    /** True while a Left or Right press runs: its redraw waits until the presses stop. */
    private boolean deferRender;
    private final Runnable renderNow = this::render;

    private void render() {
        if (deferRender) {
            // Redrawing on each press replaced the row under a quick second press, which was lost. The row's value
            // is read from the store on each press, so one redraw after the last is enough.
            list.removeCallbacks(renderNow);
            list.postDelayed(renderNow, 300);
            return;
        }
        if (renderedScreen >= 0 && list.getFocusedChild() != null) {
            lastRow.put(renderedScreen, list.indexOfChild(list.getFocusedChild()));
        }
        Integer remembered = lastRow.get(screen);
        int keep = remembered == null ? 0 : remembered;
        list.removeAllViews();
        screenNote = "";
        switch (screen) {
            case APPS: renderApps(); break;
            case APP_LOCKS: renderAppLocks(); break;
            case WINDOW: renderWindow(); break;
            case INPUTS: renderInputs(); break;
            case THEMES: renderThemes(); break;
            case FREE_NOW: renderFreeNow(); break;
            case BEDTIME: renderBedtime(); break;
            case LIMITS: renderLimits(); break;
            case CHILDREN: renderChildren(); break;
            case HEALTH: renderHealth(); break;
            case BACKGROUNDS: renderBackgrounds(); break;
            default: if (bgOnly) { finish(); return; } renderMain();
        }
        renderedScreen = screen;
        pane.setText(screenNote);
        // The remembered row, or the first focusable one after it (section titles and notes take no focus).
        for (int i = Math.min(keep, list.getChildCount() - 1); i >= 0 && i < list.getChildCount(); i++) {
            if (list.getChildAt(i).isFocusable() && list.getChildAt(i).requestFocus()) break;
        }
    }

    private void renderMain() {
        Map<String, String> kids = store.profiles();
        if (editing != null && !kids.containsKey(editing)) setEditing(null);
        heading.setText(editing == null ? getString(R.string.family_parent_title) : getString(R.string.family_parent_title_for, kids.get(editing)));
        section(getString(R.string.family_section_right_now));
        row(getString(store.lockedNow() ? R.string.family_parent_locked : R.string.family_parent_lock_now), () -> {
            store.setLockedNow(!store.lockedNow());
            render();
        }, getString(R.string.family_parent_lock_hint));
        row(getString(R.string.family_parent_free_now, freeNowText()), () -> show(FREE_NOW),
                getString(R.string.family_parent_free_now_hint));
        row(kids.isEmpty() ? getString(R.string.family_parent_children_none) : getString(R.string.family_parent_children, android.text.TextUtils.join(", ", kids.values())),
                () -> show(CHILDREN), getString(R.string.family_parent_children_hint));
        if (!kids.isEmpty()) {
            // The rule rows below it (app locks, bedtime hours, daily limits, input PINs) edit this profile's copy.
            row(editing == null ? getString(R.string.family_parent_rules_for_everyone) : getString(R.string.family_parent_rules_for, kids.get(editing)), () -> {
                java.util.List<String> order = new ArrayList<>();
                order.add(null);
                order.addAll(kids.keySet());
                setEditing(order.get((order.indexOf(editing) + 1) % order.size()));
                render();
            }, getString(R.string.family_parent_rules_for_hint));
        }
        section(getString(R.string.family_section_rules));
        row(getString(R.string.family_parent_app_locks), () -> showLocks(MAIN), getString(R.string.family_parent_app_locks_hint));
        row(getString(R.string.family_parent_free_time, windowText()), () -> show(WINDOW), getString(R.string.family_parent_free_time_hint));
        row(getString(R.string.family_parent_bedtime, bedText()), () -> show(BEDTIME), getString(R.string.family_parent_bedtime_hint));
        row(getString(R.string.family_parent_daily_limits, store.limits().size()), () -> show(LIMITS),
                getString(R.string.family_parent_daily_limits_hint));
        row(getString(R.string.family_parent_input_tiles), () -> show(INPUTS), getString(R.string.family_parent_input_tiles_hint));
        row(getString(R.string.family_parent_relock, store.relockMinutes()), () -> stepRelock(1),
                () -> stepRelock(-1), () -> stepRelock(1),
                getString(R.string.family_parent_relock_hint));
        section(getString(R.string.family_section_this_tv));
        int off = 0;
        for (FamilyHealth.Check k : FamilyHealth.checks(this)) if (!k.ok) off++;
        row(off == 0 ? getString(R.string.family_health_row_ok)
                        : getResources().getQuantityString(R.plurals.family_health_row_off, off, off),
                () -> show(HEALTH), getString(R.string.family_health_row_hint));
        row(getString(R.string.family_parent_restart), this::confirmRestart, getString(R.string.family_parent_restart_hint));
        row(getString(!store.restartWeekly() ? R.string.family_parent_restart_weekly_off
                : store.restartNightly() ? R.string.family_parent_restart_nightly_on : R.string.family_parent_restart_weekly_on), () -> {
            // Off, then Sundays, then every night, then off.
            if (!store.restartWeekly()) { store.setRestartNightly(false); store.setRestartWeekly(true); }
            else if (!store.restartNightly()) store.setRestartNightly(true);
            else { store.setRestartWeekly(false); store.setRestartNightly(false); }
            render();
        }, getString(R.string.family_parent_restart_weekly_hint));
        row(getString(R.string.family_parent_tv_settings), () -> open("com.android.tv.settings", new Intent(Settings.ACTION_SETTINGS)), null);
        row(getString(R.string.family_parent_play_store), () -> openApp("com.android.vending"), null);
        row(getString(R.string.family_parent_all_apps), () -> show(APPS), null);
        themeRow();
        row(getString(R.string.family_parent_backgrounds), () -> show(BACKGROUNDS), null);
        row(getString(R.string.family_parent_change_pin), () -> startActivity(FamilyPinActivity.forSet(this)),
                getString(R.string.family_parent_change_pin_hint));
        FamilyUpdate.Offer up = FamilyUpdate.offer(this);
        String hint = getString(FamilyCompanion.paired(this) ? R.string.family_update_hint_page : R.string.family_update_hint_github);
        if (up != null) {
            if (!FamilyUpdate.allowed(this)) hint = getString(R.string.family_update_not_allowed);
            row(getString(R.string.family_update_row_offer, up.name, FamilyUpdate.installedName(this)), this::installUpdate, hint);
        } else {
            row(getString(R.string.family_update_row_check, FamilyUpdate.installedName(this)), this::checkUpdate, hint);
        }
        row(getString(R.string.family_parent_launcher_settings), () -> startActivity(new Intent(this, LauncherSettingsActivity.class)), null);
        row(getString(R.string.family_parent_close), this::lockAndLeave, getString(R.string.family_parent_close_hint));
        screenNote = getString(R.string.family_parent_screen_note);
    }

    /** Restart the TV through its power menu, after a yes: a show that won't start is often the TV's audio service. */
    private void confirmRestart() {
        new android.app.AlertDialog.Builder(this).setTitle(R.string.family_restart_title)
                .setMessage(R.string.family_restart_message)
                .setPositiveButton(R.string.family_restart_button, (x, y) -> {
                    boolean started = FamilyGuardService.restart((ok, err) -> {
                        if (!ok) android.widget.Toast.makeText(this, err, android.widget.Toast.LENGTH_LONG).show();
                    });
                    if (!started) android.widget.Toast.makeText(this, R.string.family_restart_no_service,
                            android.widget.Toast.LENGTH_LONG).show();
                })
                .setNegativeButton(R.string.family_restart_cancel, null).show();
    }

    /** TV health: each protection, on or off, with Fix for the ones the TV can turn back on itself. */
    private void renderHealth() {
        heading.setText(R.string.family_health_title);
        List<FamilyHealth.Check> checks = FamilyHealth.checks(this);
        boolean anyFix = false;
        for (FamilyHealth.Check k : checks) if (!k.ok && FamilyHealth.fixable(this, k.id)) anyFix = true;
        if (anyFix) row(getString(R.string.family_health_fix_all), this::fixHealth, getString(R.string.family_health_fix_hint));
        for (FamilyHealth.Check k : checks) {
            String name = getString(healthName(k.id));
            Runnable action = k.ok ? () -> { }
                    : FamilyHealth.fixable(this, k.id) ? this::fixHealth
                    : FamilyHealth.PIN.equals(k.id) ? () -> startActivity(FamilyPinActivity.forSet(this))
                    : () -> { };
            row(getString(k.ok ? R.string.family_health_on : R.string.family_health_off, name), action,
                    getString(k.ok ? healthWhat(k.id) : healthHow(k.id)));
        }
        note(getString(R.string.family_health_note));
    }

    private void checkUpdate() {
        toast(getString(R.string.family_update_checking));
        FamilyUpdate.check(this, true, r -> {
            if (isFinishing()) return;
            if (r instanceof String) toast((String) r);
            else if (r == null) toast(getString(R.string.family_update_none));
            render();
        });
    }

    private void installUpdate() {
        if (!FamilyUpdate.allowed(this)) {
            toast(getString(R.string.family_update_not_allowed_short));
            return;
        }
        toast(getString(R.string.family_update_downloading));
        FamilyUpdate.install(this, err -> {
            if (err == null || isFinishing()) return;
            toast(err);
            if (screen == MAIN) render();
        });
    }

    private void toast(String text) {
        android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_LONG).show();
    }

    private void fixHealth() {
        boolean wrote = FamilyHealth.fix(this);
        android.widget.Toast.makeText(this, wrote ? R.string.family_health_fixed : R.string.family_health_nothing,
                android.widget.Toast.LENGTH_SHORT).show();
        // The system binds a service a moment after the list changes; look again then.
        list.postDelayed(this::render, 1500);
    }

    private static int healthName(String id) {
        switch (id) {
            case FamilyHealth.GATE: return R.string.family_health_gate;
            case FamilyHealth.HOME_KEY: return R.string.family_health_homekey;
            case FamilyHealth.MEDIA: return R.string.family_health_media;
            case FamilyHealth.PERMISSION: return R.string.family_health_perm;
            case FamilyHealth.HOME: return R.string.family_health_home;
            default: return R.string.family_health_pin;
        }
    }

    private static int healthWhat(String id) {
        switch (id) {
            case FamilyHealth.GATE: return R.string.family_health_gate_what;
            case FamilyHealth.HOME_KEY: return R.string.family_health_homekey_what;
            case FamilyHealth.MEDIA: return R.string.family_health_media_what;
            case FamilyHealth.PERMISSION: return R.string.family_health_perm_what;
            case FamilyHealth.HOME: return R.string.family_health_home_what;
            default: return R.string.family_health_pin_what;
        }
    }

    private int healthHow(String id) {
        if (FamilyHealth.fixable(this, id)) return R.string.family_health_how_fix;
        switch (id) {
            case FamilyHealth.PERMISSION: return R.string.family_health_perm_how;
            case FamilyHealth.HOME: return R.string.family_health_home_how;
            case FamilyHealth.PIN: return R.string.family_health_pin_how;
            default: return R.string.family_health_how_adb;
        }
    }

    private void setEditing(String profile) {
        editing = profile;
        store = FamilyStore.of(this, profile);
    }

    /** The children's profiles: add, rename, remove. Each starts as a copy of the household's rules. */
    private void renderChildren() {
        Map<String, String> kids = store.profiles();
        heading.setText(getString(R.string.family_children_title));
        for (Map.Entry<String, String> e : kids.entrySet()) {
            String id = e.getKey(), name = e.getValue();
            row(getString(R.string.family_children_row, store.avatar(id), name), () -> new android.app.AlertDialog.Builder(this)
                    .setTitle(name)
                    .setItems(new String[]{getString(R.string.family_children_rename), getString(R.string.family_children_remove, name)}, (dlg, which) -> {
                        if (which == 0) {
                            ask(getString(R.string.family_children_new_name, name), name, n -> {
                                store.renameProfile(id, n);
                                render();
                            });
                        } else {
                            new android.app.AlertDialog.Builder(this).setTitle(getString(R.string.family_children_remove_title, name))
                                    .setMessage(getString(R.string.family_children_remove_message))
                                    .setPositiveButton(getString(R.string.family_children_remove_button), (x, y) -> {
                                        store.removeProfile(id);
                                        if (id.equals(editing)) setEditing(null);
                                        render();
                                    })
                                    .setNegativeButton(getString(R.string.family_children_keep), null).show();
                        }
                    }).show());
        }
        for (Map.Entry<String, String> e : kids.entrySet()) {
            String id = e.getKey();
            row(getString(R.string.family_children_picture, e.getValue(), store.avatar(id)), () -> stepAvatar(id, 1),
                    () -> stepAvatar(id, -1), () -> stepAvatar(id, 1), getString(R.string.family_children_picture_hint));
        }
        if (kids.size() < FamilyStore.MAX_PROFILES) {
            row(getString(R.string.family_children_add), () -> ask(getString(R.string.family_children_name_title), "", n -> {
                if (store.addProfile(n) == null) heading.setText(getString(R.string.family_children_bad_name));
                else render();
            }));
        }
        note(getString(R.string.family_children_note));
    }

    /** A one-line text box in a dialog (the TV's keyboard opens for it). */
    private void ask(String title, String start, java.util.function.Consumer<String> done) {
        android.widget.EditText box = new android.widget.EditText(this);
        box.setSingleLine(true);
        box.setText(start);
        box.setSelection(start.length());
        box.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(24)});
        // A name: capital first letters, and the keyboard's own action key saves. On a TV the keyboard covers the
        // dialog's buttons, so without it a parent had to close the keyboard to reach Save.
        box.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PERSON_NAME
                | android.text.InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        box.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        Runnable save = () -> {
            String n = FamilyStore.cleanName(box.getText().toString());
            if (!n.isEmpty()) done.accept(n);
        };
        android.app.AlertDialog dialog = new android.app.AlertDialog.Builder(this).setTitle(title).setView(box)
                .setPositiveButton(getString(R.string.family_save), (dlg, which) -> save.run())
                .setNegativeButton(getString(R.string.family_cancel), null).create();
        box.setOnEditorActionListener((v, action, ev) -> {
            if (action != android.view.inputmethod.EditorInfo.IME_ACTION_DONE) return false;
            save.run();
            dialog.dismiss();
            return true;
        });
        dialog.show();
    }

    /** "until 4:35 PM", or "off". */
    private String freeNowText() {
        long until = store.bonusUntil();
        if (until <= System.currentTimeMillis()) return getString(R.string.family_off);
        return getString(R.string.family_free_until, CLOCK.format(java.time.Instant.ofEpochMilli(until).atZone(store.zone())));
    }

    /** Free time on the spot, after chores or homework: Free apps open without the PIN until it ends. */
    private void renderFreeNow() {
        heading.setText(getString(R.string.family_parent_free_now, freeNowText()));
        for (int minutes : new int[]{30, 60, 90, 120}) {
            String label = minutes < 60 ? getResources().getQuantityString(R.plurals.family_minutes, minutes, minutes)
                    : minutes % 60 == 0 ? getResources().getQuantityString(R.plurals.family_hours, minutes / 60, minutes / 60)
                    : getString(R.string.family_hours_fraction, String.valueOf(minutes / 60.0));
            row(getString(R.string.family_free_start, label, CLOCK.format(ZonedDateTime.now(store.zone()).plusMinutes(minutes))), () -> {
                store.setBonusUntil(System.currentTimeMillis() + minutes * 60_000L);
                show(MAIN);
            });
        }
        if (store.bonusUntil() > System.currentTimeMillis()) {
            row(getString(R.string.family_free_end_now), () -> {
                store.setBonusUntil(0);
                show(MAIN);
            });
        }
        note(getString(R.string.family_free_now_note));
    }

    private void renderApps() {
        heading.setText(getString(R.string.family_parent_all_apps));
        PackageManager pm = getPackageManager();
        for (ResolveInfo ri : leanbackApps()) {
            String pkg = ri.activityInfo.packageName;
            row(String.valueOf(ri.loadLabel(pm)), () -> openApp(pkg));
        }
    }

    private void renderWindow() {
        LocalTime start = store.windowStart(), end = store.windowEnd();
        if (start.equals(end)) {
            // No hours yet (the neutral build's default). The heading said "off" over a row saying ON.
            heading.setText(getString(R.string.family_window_no_hours));
            row(getString(R.string.family_window_set_default), () -> {
                store.setWindowOn(true);
                setWindow(LocalTime.of(15, 0), LocalTime.of(18, 0));
            });
            note(getString(R.string.family_window_note_unset));
            return;
        }
        heading.setText(getString(R.string.family_parent_free_time, windowText()));
        boolean on = store.windowOn();
        row(getString(on ? R.string.family_window_on : R.string.family_window_off), () -> {
            store.setWindowOn(!on);
            render();
        });
        if (on) {
            java.time.LocalDate skip = store.windowSkip(), next = store.window().nextStartDate(ZonedDateTime.now());
            if (skip != null && !skip.isBefore(java.time.LocalDate.now(store.zone()))) {
                row(getString(R.string.family_skipping_undo, DAY.format(skip)), () -> {
                    store.setWindowSkip(null);
                    render();
                });
            } else if (next != null) {
                row(getString(R.string.family_window_skip_next, DAY.format(next)), () -> {
                    store.setWindowSkip(next);
                    render();
                });
            }
        }
        timeRows("", store::windowStart, store::windowEnd, this::setWindow);
        weekendRows(getString(R.string.family_window_sat_sun), start, end, 15, store.windowWeekendStart(), store.windowWeekendEnd(),
                store::windowWeekendStart, store::windowWeekendEnd, store::setWindowWeekend);
        row(getString(R.string.family_window_apps_free, store.freeApps().size()), () -> showLocks(WINDOW));
        note(getString(store.windowWeekendStart() == null ? R.string.family_window_note_every : R.string.family_window_note_weekdays, store.zone().getId(), android.text.TextUtils.join(", ", store.warnings())));
    }

    /** "8:30 PM to 7:00 AM", with "(off)" or the night skipped; "off" when no hours are set. */
    private String bedText() {
        LocalTime s = store.bedStart(), e = store.bedEnd();
        if (s.equals(e)) return getString(R.string.family_off);
        String t = rangeText(s, e, store.bedWeekendStart(), store.bedWeekendEnd());
        if (!store.bedOn()) return getString(R.string.family_range_off, t);
        java.time.LocalDate skip = store.bedSkip();
        if (skip != null && !skip.isBefore(java.time.LocalDate.now(store.zone()))) {
            return getString(R.string.family_range_skipping, t, DateTimeFormatter.ofPattern("EEE", Locale.US).format(skip));
        }
        return t;
    }

    /** Bedtime: every night, everything asks for the PIN, as with Lock TV now. */
    private void renderBedtime() {
        heading.setText(editing == null ? getString(R.string.family_bed_heading, bedText()) : getString(R.string.family_bed_heading_for, store.profileName(editing), bedText()));
        LocalTime start = store.bedStart(), end = store.bedEnd();
        if (start.equals(end)) {
            row(getString(R.string.family_bed_set_default), () -> {
                store.setBedtime(LocalTime.of(20, 30), LocalTime.of(7, 0));
                render();
            });
            note(getString(R.string.family_bed_note_unset));
            return;
        }
        boolean on = store.bedOn();
        row(getString(on ? R.string.family_bed_on : R.string.family_bed_off), () -> {
            store.setBedOn(!on);
            render();
        });
        if (on) {
            java.time.LocalDate skip = store.bedSkip(), next = store.bedtime().nextStartDate(ZonedDateTime.now());
            if (skip != null && !skip.isBefore(java.time.LocalDate.now(store.zone()))) {
                row(getString(R.string.family_skipping_undo, DAY.format(skip)), () -> {
                    store.setBedSkip(null);
                    render();
                });
            } else if (next != null) {
                row(getString(R.string.family_bed_skip_next, DAY.format(next)), () -> {
                    store.setBedSkip(next);
                    render();
                });
            }
        }
        timeRows("", store::bedStart, store::bedEnd, this::setBed);
        boolean dim = store.bedDim();
        row(getString(dim ? R.string.family_bed_dim_on : R.string.family_bed_dim_off), () -> {
            store.setBedDim(!dim);
            render();
        });
        int off = store.bedOff();
        row(off == 0 ? getString(R.string.family_bed_tvoff_never) : getString(R.string.family_bed_tvoff_after, off), () -> {
            store.setBedOff(FamilyPolicy.nextBedOff(off));
            render();
        }, () -> {
            store.setBedOff(step(FamilyPolicy.BED_OFF_CHOICES, store.bedOff(), -1));
            render();
        }, () -> {
            store.setBedOff(step(FamilyPolicy.BED_OFF_CHOICES, store.bedOff(), 1));
            render();
        }, getString(R.string.family_bed_tvoff_hint));
        weekendRows(getString(R.string.family_bed_fri_sat), start, end, 15, store.bedWeekendStart(), store.bedWeekendEnd(),
                store::bedWeekendStart, store::bedWeekendEnd, store::setBedWeekend);
        row(getString(R.string.family_bed_clear), () -> setBed(LocalTime.MIDNIGHT, LocalTime.MIDNIGHT));
        boolean every = store.bedWeekendStart() == null;
        int noteRes = editing == null ? (every ? R.string.family_bed_note_every : R.string.family_bed_note_school) : (every ? R.string.family_bed_note_every_child : R.string.family_bed_note_school_child);
        note(getString(noteRes, store.zone().getId(), android.text.TextUtils.join(", ", store.warnings())));
    }

    /**
     * The weekend's own hours under a window's rows: one row to start them from the everyday hours, then the same
     * four nudges and a way back to "same as every day". Equal hours mean none on those days.
     */
    private void weekendRows(String days, LocalTime start, LocalTime end, int step, LocalTime ws, LocalTime we,
                             java.util.function.Supplier<LocalTime> wsNow, java.util.function.Supplier<LocalTime> weNow,
                             java.util.function.BiConsumer<LocalTime, LocalTime> set) {
        if (ws == null || we == null) {
            row(getString(R.string.family_weekend_same, days), () -> {
                set.accept(start, end);
                render();
            });
            return;
        }
        String now = ws.equals(we) ? getString(R.string.family_weekend_none) : getString(R.string.family_range, ws.format(CLOCK), we.format(CLOCK));
        row(getString(R.string.family_weekend_row, days, now), () -> {
            set.accept(null, null);
            render();
        });
        timeRows("    ", wsNow, weNow, (a, b) -> { set.accept(a, b); render(); });
    }

    /** Two rows, "Starts at" and "Ends at": Left and Right move each by 15 minutes, OK moves it later. */
    private void timeRows(String indent, java.util.function.Supplier<LocalTime> start,
                          java.util.function.Supplier<LocalTime> end, java.util.function.BiConsumer<LocalTime, LocalTime> set) {
        String hint = getString(R.string.family_time_hint);
        row(getString(R.string.family_time_starts, indent, start.get().format(CLOCK)), () -> set.accept(start.get().plusMinutes(15), end.get()),
                () -> set.accept(start.get().minusMinutes(15), end.get()),
                () -> set.accept(start.get().plusMinutes(15), end.get()), hint);
        row(getString(R.string.family_time_ends, indent, end.get().format(CLOCK)), () -> set.accept(start.get(), end.get().plusMinutes(15)),
                () -> set.accept(start.get(), end.get().minusMinutes(15)),
                () -> set.accept(start.get(), end.get().plusMinutes(15)), hint);
    }

    /** The choice one step from now in that direction, held at the ends; a value not among them starts at the first. */
    static int step(int[] choices, int now, int dir) {
        for (int i = 0; i < choices.length; i++) {
            if (choices[i] == now) return choices[Math.max(0, Math.min(choices.length - 1, i + dir))];
        }
        return choices[0];
    }

    /** "8:30 PM to 7:00 AM", with " · weekends 9:00 AM to 11:00 AM" when the weekend has its own hours. */
    private String rangeText(LocalTime s, LocalTime e, LocalTime ws, LocalTime we) {
        if (ws == null || we == null) return getString(R.string.family_range, s.format(CLOCK), e.format(CLOCK));
        return ws.equals(we) ? getString(R.string.family_range_none_weekend, s.format(CLOCK), e.format(CLOCK))
                : getString(R.string.family_range_weekend, s.format(CLOCK), e.format(CLOCK), ws.format(CLOCK), we.format(CLOCK));
    }

    private void setBed(LocalTime start, LocalTime end) {
        store.setBedtime(start, end);
        render();
    }

    /** Each app's daily limit; OK moves it to the next choice. Today's use shows beside it. */
    private void renderLimits() {
        heading.setText(editing == null ? getString(R.string.family_limits_heading) : getString(R.string.family_limits_heading_for, store.profileName(editing)));
        PackageManager pm = getPackageManager();
        Set<String> always = store.alwaysOpen();
        java.util.Map<String, Integer> limits = store.limits();
        java.util.Map<String, Long> used = store.usedToday();
        for (ResolveInfo ri : leanbackApps()) {
            String pkg = ri.activityInfo.packageName;
            if (always.contains(pkg)) continue;
            Integer limit = limits.get(pkg);
            Long sec = used.get(pkg);
            long u = sec == null ? 0 : sec / 60;
            String text = getString(R.string.family_label_value, ri.loadLabel(pm), limitText(limit, u));
            int now = limit == null ? 0 : limit;
            row(text, () -> setLimit(pkg, cycle(LIMIT_CHOICES, now)), () -> stepLimit(pkg, -1),
                    () -> stepLimit(pkg, 1), null);
        }
        java.util.Map<String, String> inputs = store.inputs();
        for (String[] t : FamilyTileActivity.INPUT_TILES) {
            if (inputs.get(t[0]) == null) continue;
            String key = FamilyPolicy.INPUT_KEY + t[0];
            Integer limit = limits.get(key);
            Long sec = used.get(key);
            long u = sec == null ? 0 : sec / 60;
            row(getString(R.string.family_label_value, FamilyTileActivity.label(this, t[0]), limitText(limit, u)),
                    () -> setLimit(key, cycle(LIMIT_CHOICES, limit == null ? 0 : limit)),
                    () -> stepLimit(key, -1), () -> stepLimit(key, 1), null);
        }
        note(getString(R.string.family_limits_note));
    }

    /** "no limit", or "1 h a day  (used up today)" / "1 h a day  (20 min used today)". */
    private String limitText(Integer limit, long u) {
        if (limit == null) return getString(R.string.family_limit_none);
        return u >= limit ? getString(R.string.family_limit_used_up, hm(limit)) : getString(R.string.family_limit_used, hm(limit), hm(u));
    }

    /** Same screen, same row: render() keeps the focused row's place. */
    private void setLimit(String key, int minutes) {
        store.setLimit(key, minutes);
        render();
    }

    private void stepLimit(String key, int dir) {
        Integer cur = store.limits().get(key);
        setLimit(key, step(LIMIT_CHOICES, cur == null ? 0 : cur, dir));
    }

    /** The next choice, round to the first: what OK does. */
    static int cycle(int[] choices, int now) {
        for (int i = 0; i < choices.length; i++) {
            if (choices[i] == now) return choices[(i + 1) % choices.length];
        }
        return choices[0];
    }

    private String hm(long m) {
        if (m < 60) return getString(R.string.family_duration_min, m);
        return m % 60 == 0 ? getString(R.string.family_duration_h, m / 60) : getString(R.string.family_duration_h_min, m / 60, m % 60);
    }

    /** Each app: PIN, free time, or always open; OK moves it to the next. */
    private void renderAppLocks() {
        heading.setText(editing == null ? getString(R.string.family_locks_heading) : getString(R.string.family_locks_heading_for, store.profileName(editing)));
        PackageManager pm = getPackageManager();
        Set<String> always = store.alwaysOpen();
        for (ResolveInfo ri : leanbackApps()) {
            String pkg = ri.activityInfo.packageName;
            if (always.contains(pkg)) continue;
            int access = store.access(pkg);
            row(getString(R.string.family_label_value, ri.loadLabel(pm), getString(ACCESS_TEXT[access])), () -> setAccess(pkg, (access + 1) % ACCESS_TEXT.length),
                    () -> setAccess(pkg, Math.max(0, store.access(pkg) - 1)),
                    () -> setAccess(pkg, Math.min(ACCESS_TEXT.length - 1, store.access(pkg) + 1)), null);
        }
        note(getString(R.string.family_locks_note));
    }

    private void stepAvatar(String id, int dir) {
        java.util.List<String> all = java.util.Arrays.asList(FamilyStore.AVATARS);
        int i = all.indexOf(store.avatar(id)), n = all.size();
        store.setAvatar(id, all.get(((i + dir) % n + n) % n));
        render();
    }

    private void setAccess(String pkg, int access) {
        store.setAccess(pkg, access);
        render();
    }

    /** The looks built into the app; picking one rewrites the theme and Home rebuilds when it next shows. */
    private void themeRow() {
        String look = FamilyLooks.current(this);
        row(getString(R.string.family_parent_theme, look == null ? getString(R.string.family_parent_theme_none) : FamilyLooks.label(look)), () -> show(THEMES),
                getString(R.string.family_parent_theme_hint));
    }

    /** Home's backgrounds: the theme's or the household's own pictures (added on the phone page), and how often. */
    private void renderBackgrounds() {
        heading.setText(R.string.family_parent_backgrounds);
        int n = FamilyBackgrounds.count(this);
        boolean mine = store.backgroundsMine();
        row(getString(mine ? R.string.family_bg_mine : R.string.family_bg_theme, n), () -> {
            if (n == 0) return;
            setBackgrounds(!mine, store.backgroundsMinutes());
        }, getString(n == 0 ? R.string.family_bg_none : R.string.family_bg_hint));
        int m = store.backgroundsMinutes();
        Runnable down = () -> setBackgrounds(store.backgroundsMine(), step(BG_MINUTES, store.backgroundsMinutes(), -1)),
                up = () -> setBackgrounds(store.backgroundsMine(), step(BG_MINUTES, store.backgroundsMinutes(), 1));
        row(getString(R.string.family_bg_every, m < 60 ? m + " min" : m / 60 + " h"), up, down, up, null);
        themeRow();
    }

    private void setBackgrounds(boolean mine, int minutes) {
        store.setBackgrounds(store.backgrounds(), mine, minutes);
        FamilyCompanion.localChange(this);
        FamilyBackgrounds.rebuildHome(this);
        render();
    }

    private void renderThemes() {
        heading.setText(getString(R.string.family_theme_heading));
        String current = FamilyLooks.current(this);
        for (String name : FamilyLooks.names(this)) {
            boolean on = name.equals(current);
            row((on ? "✓  " : "     ") + FamilyLooks.label(name), () -> {
                if (on) return;
                heading.setText(getString(R.string.family_theme_applying, FamilyLooks.label(name)));
                new Thread(() -> {
                    boolean ok = FamilyLooks.apply(this, name);
                    runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        if (screen == THEMES) render();
                        if (!ok) heading.setText(getString(R.string.family_theme_failed, FamilyLooks.label(name)));
                    });
                }, "family-look").start();
            });
        }
        note(getString(R.string.family_theme_note));
    }

    private void renderInputs() {
        heading.setText(editing == null ? getString(R.string.family_parent_input_tiles) : getString(R.string.family_inputs_heading_for, store.profileName(editing)));
        Set<String> locked = store.lockedInputs();
        Map<String, String> inputs = store.inputs();
        List<String[]> tv = FamilyTileActivity.tvInputs(this);
        for (String[] t : FamilyTileActivity.INPUT_TILES) {
            String key = t[0], label = FamilyTileActivity.label(this, key), suffix = inputs.get(key);
            // OK steps through: none, then each of the TV's inputs.
            row(getString(R.string.family_label_value, label, suffix == null ? getString(R.string.family_inputs_not_shown) : FamilyTileActivity.inputName(this, suffix)), () -> {
                int at = -1;
                for (int i = 0; i < tv.size(); i++) if (tv.get(i)[0].equals(suffix)) at = i;
                store.setInput(key, at + 1 < tv.size() ? tv.get(at + 1)[0] : null);
                render();
            });
            if (suffix != null) {
                boolean on = locked.contains(key);
                row(getString(on ? R.string.family_inputs_needs_pin_yes : R.string.family_inputs_needs_pin_no, label), () -> {
                    store.setInputLocked(key, !on);
                    render();
                });
            }
        }
        note(getString(R.string.family_inputs_note));
    }

    // Actions -------------------------------------------------------------------------------------------------

    private void showLocks(int from) {
        locksFrom = from;
        show(APP_LOCKS);
    }

    private void show(int s) {
        screen = s;
        render();
    }

    private void setWindow(LocalTime start, LocalTime end) {
        store.setWindow(start, end);
        render();
    }

    /** Relock time one choice up or down, held at the ends. */
    private void stepRelock(int dir) {
        store.setRelockMinutes(step(RELOCK_CHOICES, store.relockMinutes(), dir));
        render();
    }

    private void lockAndLeave() {
        FamilyGate.backHome();
        startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        finish();
    }

    private void openApp(String pkg) {
        Intent i = getPackageManager().getLeanbackLaunchIntentForPackage(pkg);
        if (i == null) i = getPackageManager().getLaunchIntentForPackage(pkg);
        if (i != null) open(pkg, i);
    }

    /** Opens a locked package from the parent area: the PIN was entered for this, so it is unlocked for the visit. */
    private void open(String pkg, Intent i) {
        FamilyGate.grant(pkg);
        try {
            startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException e) {
            FamilyGate.revoke(pkg);
        }
    }

    private String windowText() {
        LocalTime s = store.windowStart(), e = store.windowEnd();
        if (s.equals(e)) return getString(R.string.family_off);
        String t = rangeText(s, e, store.windowWeekendStart(), store.windowWeekendEnd());
        if (!store.windowOn()) return getString(R.string.family_range_off, t);
        java.time.LocalDate skip = store.windowSkip();
        if (skip != null && !skip.isBefore(java.time.LocalDate.now(store.zone()))) {
            return getString(R.string.family_range_skipping, t, DateTimeFormatter.ofPattern("EEE", Locale.US).format(skip));
        }
        return t;
    }

    private List<ResolveInfo> leanbackApps() {
        PackageManager pm = getPackageManager();
        List<ResolveInfo> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (ResolveInfo ri : pm.queryIntentActivities(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER), 0)) {
            String pkg = ri.activityInfo.packageName;
            if (pkg.equals(getPackageName()) || !seen.add(pkg)) continue;
            out.add(ri);
        }
        out.sort((a, b) -> String.valueOf(a.loadLabel(pm)).compareToIgnoreCase(String.valueOf(b.loadLabel(pm))));
        return out;
    }

    // Views ---------------------------------------------------------------------------------------------------

    private void row(String text, Runnable action) {
        row(text, action, null, null, null);
    }

    private void row(String text, Runnable action, String hint) {
        row(text, action, null, null, hint);
    }

    /**
     * A row: OK runs action. With left and right, the D-pad's Left and Right change the row's value (shown as
     * ‹ ›). The hint shows in the side pane while the row has focus; without one, the screen's note.
     */
    private void row(String text, Runnable action, Runnable left, Runnable right, String hint) {
        float d = getResources().getDisplayMetrics().density;
        Button b = new Button(this);
        b.setText(left != null || right != null ? "‹  " + text + "  ›" : text);
        if (left != null || right != null) {
            b.setOnKeyListener((v, code, e) -> {
                Runnable r = code == KeyEvent.KEYCODE_DPAD_LEFT ? left : code == KeyEvent.KEYCODE_DPAD_RIGHT ? right : null;
                if (r == null) return false;
                if (e.getAction() == KeyEvent.ACTION_DOWN) {
                    deferRender = true;
                    try {
                        r.run();
                    } finally {
                        deferRender = false;
                    }
                }
                return true;
            });
        }
        b.setOnFocusChangeListener((v, has) -> {
            if (has) pane.setText(hint != null ? hint : screenNote);
        });
        b.setAllCaps(false);
        b.setTextSize(20);
        b.setTextColor(Color.WHITE);
        b.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        int p = Math.round(18 * d);
        b.setPadding(p, 0, p, 0);
        b.setBackground(rowBackground(d));
        b.setOnClickListener(v -> action.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                Math.round(52 * d));
        lp.bottomMargin = Math.round(8 * d);
        list.addView(b, lp);
    }

    /** The screen's explanation, in the side pane. */
    private void note(String text) {
        screenNote = text;
    }

    /** A small title over a group of rows on the main screen. */
    private void section(String text) {
        float d = getResources().getDisplayMetrics().density;
        TextView t = new TextView(this);
        t.setText(text.toUpperCase(Locale.US));
        t.setTextColor(0x99FFFFFF);
        t.setTextSize(14);
        t.setLetterSpacing(0.12f);
        t.setFocusable(false);
        t.setPadding(Math.round(4 * d), list.getChildCount() == 0 ? 0 : Math.round(12 * d), 0, Math.round(6 * d));
        list.addView(t);
    }

    private static StateListDrawable rowBackground(float d) {
        GradientDrawable normal = new GradientDrawable();
        normal.setCornerRadius(12 * d);
        normal.setColor(0x22FFFFFF);
        GradientDrawable focused = new GradientDrawable();
        focused.setCornerRadius(12 * d);
        focused.setColor(0x66FFFFFF);
        focused.setStroke(Math.round(4 * d), 0xFFFFFFFF);
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused}, focused);
        s.addState(new int[]{}, normal);
        return s;
    }
}
