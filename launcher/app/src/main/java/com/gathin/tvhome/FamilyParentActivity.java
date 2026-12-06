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

    private static final int MAIN = 0, APPS = 1, APP_LOCKS = 2, WINDOW = 3, INPUTS = 4, THEMES = 5, FREE_NOW = 6, BEDTIME = 7, LIMITS = 8, CHILDREN = 9;
    private static final int[] LIMIT_CHOICES = {0, 15, 30, 45, 60, 90, 120, 180};
    private static final String[] ACCESS_TEXT = {"PIN", "free time", "always open"};
    private static final int[] RELOCK_CHOICES = {5, 15, 30, 60, 120, 240};
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("h:mm a", Locale.US);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEEE MMM d", Locale.US);

    /** The rules the screens edit: the household's (null), or one child's profile. */
    private FamilyStore store;
    private String editing;
    private int screen = MAIN, locksFrom = MAIN;
    private LinearLayout list;
    private TextView heading;

    static void openSession() { sessionFrom = SystemClock.elapsedRealtime(); }

    static void closeSession() { sessionFrom = -1; }

    static boolean sessionOpen() {
        return sessionFrom >= 0 && SystemClock.elapsedRealtime() - sessionFrom < SESSION_MS;
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        store = FamilyStore.of(this, null);
        float d = getResources().getDisplayMetrics().density;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF101418);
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
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(Math.round(560 * d), 0, 1f);
        lp.topMargin = Math.round(16 * d);
        root.addView(scroll, lp);
        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!sessionOpen()) {
            startActivity(FamilyPinActivity.forParent(this));
            finish();
            return;
        }
        openSession();   // each visit keeps the session alive
        render();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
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

    private void render() {
        if (renderedScreen >= 0 && list.getFocusedChild() != null) {
            lastRow.put(renderedScreen, list.indexOfChild(list.getFocusedChild()));
        }
        Integer remembered = lastRow.get(screen);
        int keep = remembered == null ? 0 : remembered;
        list.removeAllViews();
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
            default: renderMain();
        }
        renderedScreen = screen;
        if (list.getChildCount() > 0) list.getChildAt(Math.min(keep, list.getChildCount() - 1)).requestFocus();
    }

    private void renderMain() {
        Map<String, String> kids = store.profiles();
        if (editing != null && !kids.containsKey(editing)) setEditing(null);
        heading.setText(editing == null ? "Parent" : "Parent · rules for " + kids.get(editing));
        row("TV settings", () -> open("com.android.tv.settings", new Intent(Settings.ACTION_SETTINGS)));
        row("Play Store", () -> openApp("com.android.vending"));
        row("All apps", () -> show(APPS));
        row(store.lockedNow() ? "TV is LOCKED: everything asks for the PIN  (unlock)" : "Lock TV now", () -> {
            store.setLockedNow(!store.lockedNow());
            render();
        });
        row("Children: " + (kids.isEmpty() ? "none, one set of rules for everyone" : android.text.TextUtils.join(", ", kids.values())),
                () -> show(CHILDREN));
        if (!kids.isEmpty()) {
            // The four rows below it (app locks, bedtime hours, daily limits, input PINs) edit this profile's copy.
            row("Rules for: " + (editing == null ? "Everyone" : kids.get(editing)) + "  (change)", () -> {
                java.util.List<String> order = new ArrayList<>();
                order.add(null);
                order.addAll(kids.keySet());
                setEditing(order.get((order.indexOf(editing) + 1) % order.size()));
                render();
            });
        }
        row("Free time now: " + freeNowText(), () -> show(FREE_NOW));
        row("Free time: " + windowText(), () -> show(WINDOW));
        row("App locks", () -> showLocks(MAIN));
        row("Bedtime: " + bedText(), () -> show(BEDTIME));
        row("Daily limits (" + store.limits().size() + ")", () -> show(LIMITS));
        row("Relock after standby: " + store.relockMinutes() + " min", this::cycleRelock);
        row("Input tiles", () -> show(INPUTS));
        row("Change PIN", () -> startActivity(FamilyPinActivity.forSet(this)));
        String look = FamilyLooks.current(this);
        row("Theme: " + (look == null ? "none" : FamilyLooks.label(look)), () -> show(THEMES));
        row("Launcher settings", () -> startActivity(new Intent(this, LauncherSettingsActivity.class)));
        row("Lock and go Home", this::lockAndLeave);
    }

    private void setEditing(String profile) {
        editing = profile;
        store = FamilyStore.of(this, profile);
    }

    /** The children's profiles: add, rename, remove. Each starts as a copy of the household's rules. */
    private void renderChildren() {
        Map<String, String> kids = store.profiles();
        heading.setText("Children");
        for (Map.Entry<String, String> e : kids.entrySet()) {
            String id = e.getKey(), name = e.getValue();
            row(name + "  (rename or remove)", () -> new android.app.AlertDialog.Builder(this)
                    .setTitle(name)
                    .setItems(new String[]{"Rename", "Remove " + name}, (dlg, which) -> {
                        if (which == 0) {
                            ask("New name for " + name, name, n -> {
                                store.renameProfile(id, n);
                                render();
                            });
                        } else {
                            new android.app.AlertDialog.Builder(this).setTitle("Remove " + name + "?")
                                    .setMessage("Their limits, bedtime hours and app locks go too.")
                                    .setPositiveButton("Remove", (x, y) -> {
                                        store.removeProfile(id);
                                        if (id.equals(editing)) setEditing(null);
                                        render();
                                    })
                                    .setNegativeButton("Keep", null).show();
                        }
                    }).show());
        }
        if (kids.size() < FamilyStore.MAX_PROFILES) {
            row("Add a child", () -> ask("Child's name", "", n -> {
                if (store.addProfile(n) == null) heading.setText("Children: that name can't be used");
                else render();
            }));
        }
        note("With children here, the TV asks Who's watching? when it wakes after a standby (the relock time), and a"
                + " Who's watching tile appears on Home. Each child has their own daily limits, bedtime hours, app locks"
                + " and input PINs, starting as a copy of the household's; pick whose rules to change with Rules for."
                + " Everyone, or nobody picked, uses the household's. Free time, Lock now and the PIN are shared.");
    }

    /** A one-line text box in a dialog (the TV's keyboard opens for it). */
    private void ask(String title, String start, java.util.function.Consumer<String> done) {
        android.widget.EditText box = new android.widget.EditText(this);
        box.setSingleLine(true);
        box.setText(start);
        box.setSelection(start.length());
        box.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(24)});
        new android.app.AlertDialog.Builder(this).setTitle(title).setView(box)
                .setPositiveButton("Save", (dlg, which) -> {
                    String n = FamilyStore.cleanName(box.getText().toString());
                    if (!n.isEmpty()) done.accept(n);
                })
                .setNegativeButton("Cancel", null).show();
    }

    /** "until 4:35 PM", or "off". */
    private String freeNowText() {
        long until = store.bonusUntil();
        if (until <= System.currentTimeMillis()) return "off";
        return "until " + CLOCK.format(java.time.Instant.ofEpochMilli(until).atZone(store.zone()));
    }

    /** Free time on the spot, after chores or homework: Free apps open without the PIN until it ends. */
    private void renderFreeNow() {
        heading.setText("Free time now: " + freeNowText());
        for (int minutes : new int[]{30, 60, 90, 120}) {
            String label = minutes < 60 ? minutes + " minutes" : (minutes / 60.0 + " hours").replace(".0 hours", " hours").replace("1 hours", "1 hour");
            row("Start: " + label + " (until " + CLOCK.format(ZonedDateTime.now(store.zone()).plusMinutes(minutes)) + ")", () -> {
                store.setBonusUntil(System.currentTimeMillis() + minutes * 60_000L);
                show(MAIN);
            });
        }
        if (store.bonusUntil() > System.currentTimeMillis()) {
            row("End it now", () -> {
                store.setBonusUntil(0);
                show(MAIN);
            });
        }
        note("Apps set to Free open without the PIN until it ends, with the usual warnings before the end.");
    }

    private void renderApps() {
        heading.setText("All apps");
        PackageManager pm = getPackageManager();
        for (ResolveInfo ri : leanbackApps()) {
            String pkg = ri.activityInfo.packageName;
            row(String.valueOf(ri.loadLabel(pm)), () -> openApp(pkg));
        }
    }

    private void renderWindow() {
        heading.setText("Free time " + windowText());
        LocalTime start = store.windowStart(), end = store.windowEnd();
        boolean on = store.windowOn();
        row(on ? "Free time is ON  (turn off)" : "Free time is OFF  (turn on)", () -> {
            store.setWindowOn(!on);
            render();
        });
        if (on) {
            java.time.LocalDate skip = store.windowSkip(), next = store.window().nextStartDate(ZonedDateTime.now());
            if (skip != null && !skip.isBefore(java.time.LocalDate.now(store.zone()))) {
                row("Skipping " + DAY.format(skip) + "  (undo)", () -> {
                    store.setWindowSkip(null);
                    render();
                });
            } else if (next != null) {
                row("Skip the next free time (" + DAY.format(next) + ")", () -> {
                    store.setWindowSkip(next);
                    render();
                });
            }
        }
        row("Start earlier (" + start.minusMinutes(30).format(CLOCK) + ")", () -> setWindow(start.minusMinutes(30), end));
        row("Start later (" + start.plusMinutes(30).format(CLOCK) + ")", () -> setWindow(start.plusMinutes(30), end));
        row("End earlier (" + end.minusMinutes(30).format(CLOCK) + ")", () -> setWindow(start, end.minusMinutes(30)));
        row("End later (" + end.plusMinutes(30).format(CLOCK) + ")", () -> setWindow(start, end.plusMinutes(30)));
        weekendRows("Saturday and Sunday", start, end, 30, store.windowWeekendStart(), store.windowWeekendEnd(),
                store::setWindowWeekend);
        row("Apps free in this time (" + store.freeApps().size() + ")", () -> showLocks(WINDOW));
        note((store.windowWeekendStart() == null ? "Every day, " : "Weekdays, and other hours on weekends, ") + store.zone().getId() + ". Warnings " + android.text.TextUtils.join(", ", store.warnings()) + " minutes before the end.");
    }

    /** "8:30 PM to 7:00 AM", with "(off)" or the night skipped; "off" when no hours are set. */
    private String bedText() {
        LocalTime s = store.bedStart(), e = store.bedEnd();
        if (s.equals(e)) return "off";
        String t = s.format(CLOCK) + " to " + e.format(CLOCK) + weekendText(store.bedWeekendStart(), store.bedWeekendEnd());
        if (!store.bedOn()) return t + " (off)";
        java.time.LocalDate skip = store.bedSkip();
        if (skip != null && !skip.isBefore(java.time.LocalDate.now(store.zone()))) {
            return t + " (skipping " + DateTimeFormatter.ofPattern("EEE", Locale.US).format(skip) + ")";
        }
        return t;
    }

    /** Bedtime: every night, everything asks for the PIN, as with Lock TV now. */
    private void renderBedtime() {
        heading.setText("Bedtime" + forWhom() + ": " + bedText());
        LocalTime start = store.bedStart(), end = store.bedEnd();
        if (start.equals(end)) {
            row("Set bedtime: 8:30 PM to 7:00 AM", () -> {
                store.setBedtime(LocalTime.of(20, 30), LocalTime.of(7, 0));
                render();
            });
            note("Every night, everything asks for the PIN from bedtime until morning. Change the hours after.");
            return;
        }
        boolean on = store.bedOn();
        row(on ? "Bedtime is ON  (turn off)" : "Bedtime is OFF  (turn on)", () -> {
            store.setBedOn(!on);
            render();
        });
        if (on) {
            java.time.LocalDate skip = store.bedSkip(), next = store.bedtime().nextStartDate(ZonedDateTime.now());
            if (skip != null && !skip.isBefore(java.time.LocalDate.now(store.zone()))) {
                row("Skipping " + DAY.format(skip) + "  (undo)", () -> {
                    store.setBedSkip(null);
                    render();
                });
            } else if (next != null) {
                row("Skip the next bedtime (" + DAY.format(next) + ")", () -> {
                    store.setBedSkip(next);
                    render();
                });
            }
        }
        row("Start earlier (" + start.minusMinutes(15).format(CLOCK) + ")", () -> setBed(start.minusMinutes(15), end));
        row("Start later (" + start.plusMinutes(15).format(CLOCK) + ")", () -> setBed(start.plusMinutes(15), end));
        row("End earlier (" + end.minusMinutes(15).format(CLOCK) + ")", () -> setBed(start, end.minusMinutes(15)));
        row("End later (" + end.plusMinutes(15).format(CLOCK) + ")", () -> setBed(start, end.plusMinutes(15)));
        boolean dim = store.bedDim();
        row("Dim the screen before bedtime: " + (dim ? "on" : "off"), () -> {
            store.setBedDim(!dim);
            render();
        });
        weekendRows("Friday and Saturday nights", start, end, 15, store.bedWeekendStart(), store.bedWeekendEnd(),
                store::setBedWeekend);
        row("No bedtime (clear the hours)", () -> setBed(LocalTime.MIDNIGHT, LocalTime.MIDNIGHT));
        note((store.bedWeekendStart() == null ? "Every night, " : "School nights, and other hours on Friday and Saturday, ") + store.zone().getId() + ". Everything asks for the PIN, Always open apps and the inputs too; "
                + "a PIN unlock from before ends when it starts. Warnings " + android.text.TextUtils.join(", ", store.warnings())
                + " minutes ahead." + (editing == null ? "" : " The hours are this child's; on and off, the skip and the dimming are everyone's."));
    }

    /**
     * The weekend's own hours under a window's rows: one row to start them from the everyday hours, then the same
     * four nudges and a way back to "same as every day". Equal hours mean none on those days.
     */
    private void weekendRows(String days, LocalTime start, LocalTime end, int step, LocalTime ws, LocalTime we,
                             java.util.function.BiConsumer<LocalTime, LocalTime> set) {
        if (ws == null || we == null) {
            row(days + ": same hours  (change)", () -> {
                set.accept(start, end);
                render();
            });
            return;
        }
        String now = ws.equals(we) ? "none" : ws.format(CLOCK) + " to " + we.format(CLOCK);
        row(days + ": " + now + "  (same as every day)", () -> {
            set.accept(null, null);
            render();
        });
        row("    Start earlier (" + ws.minusMinutes(step).format(CLOCK) + ")", () -> { set.accept(ws.minusMinutes(step), we); render(); });
        row("    Start later (" + ws.plusMinutes(step).format(CLOCK) + ")", () -> { set.accept(ws.plusMinutes(step), we); render(); });
        row("    End earlier (" + we.minusMinutes(step).format(CLOCK) + ")", () -> { set.accept(ws, we.minusMinutes(step)); render(); });
        row("    End later (" + we.plusMinutes(step).format(CLOCK) + ")", () -> { set.accept(ws, we.plusMinutes(step)); render(); });
    }

    /** " · weekends 9:00 AM to 11:00 AM" when the weekend has its own hours. */
    private static String weekendText(LocalTime ws, LocalTime we) {
        if (ws == null || we == null) return "";
        return ws.equals(we) ? " · none on weekends" : " · weekends " + ws.format(CLOCK) + " to " + we.format(CLOCK);
    }

    private void setBed(LocalTime start, LocalTime end) {
        store.setBedtime(start, end);
        render();
    }

    /** Each app's daily limit; OK moves it to the next choice. Today's use shows beside it. */
    private void renderLimits() {
        heading.setText("Daily limits" + forWhom());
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
            String text = ri.loadLabel(pm) + ": " + (limit == null ? "no limit"
                    : hm(limit) + " a day  (" + (u >= limit ? "used up today" : hm(u) + " used today") + ")");
            row(text, () -> {
                int now = limit == null ? 0 : limit, next = LIMIT_CHOICES[0];
                for (int i = 0; i < LIMIT_CHOICES.length; i++) {
                    if (LIMIT_CHOICES[i] == now) next = LIMIT_CHOICES[(i + 1) % LIMIT_CHOICES.length];
                }
                store.setLimit(pkg, next);
                render();
                focusRow(pkg);
            });
        }
        java.util.Map<String, String> inputs = store.inputs();
        for (String[] t : FamilyTileActivity.INPUT_TILES) {
            if (inputs.get(t[0]) == null) continue;
            String key = FamilyPolicy.INPUT_KEY + t[0];
            Integer limit = limits.get(key);
            Long sec = used.get(key);
            long u = sec == null ? 0 : sec / 60;
            row(FamilyTileActivity.label(this, t[0]) + ": " + (limit == null ? "no limit"
                    : hm(limit) + " a day  (" + (u >= limit ? "used up today" : hm(u) + " used today") + ")"), () -> {
                int now = limit == null ? 0 : limit, next = LIMIT_CHOICES[0];
                for (int i = 0; i < LIMIT_CHOICES.length; i++) {
                    if (LIMIT_CHOICES[i] == now) next = LIMIT_CHOICES[(i + 1) % LIMIT_CHOICES.length];
                }
                store.setLimit(key, next);
                render();
            });
        }
        note("When an app's time for the day is used up, it asks for the PIN, even an Always open app. The time counts "
                + "while the app is on screen, and the day starts at midnight.");
    }

    /** " for Sam" while editing a child's rules. */
    private String forWhom() {
        return editing == null ? "" : " for " + store.profileName(editing);
    }

    private static String hm(long m) {
        if (m < 60) return m + " min";
        return m / 60 + " h" + (m % 60 == 0 ? "" : " " + m % 60 + " min");
    }

    /** Each app: PIN, free time, or always open; OK moves it to the next. */
    private void renderAppLocks() {
        heading.setText("App locks" + forWhom());
        PackageManager pm = getPackageManager();
        Set<String> always = store.alwaysOpen();
        for (ResolveInfo ri : leanbackApps()) {
            String pkg = ri.activityInfo.packageName;
            if (always.contains(pkg)) continue;
            int access = store.access(pkg);
            row(ri.loadLabel(pm) + ": " + ACCESS_TEXT[access], () -> {
                store.setAccess(pkg, (access + 1) % ACCESS_TEXT.length);
                render();
                focusRow(pkg);
            });
        }
        note("PIN: always asks. Free time: open in the free window, PIN otherwise. Always open: never asks.");
    }

    /** The looks built into the app; picking one rewrites the theme and Home rebuilds when it next shows. */
    private void renderThemes() {
        heading.setText("Theme");
        String current = FamilyLooks.current(this);
        for (String name : FamilyLooks.names(this)) {
            boolean on = name.equals(current);
            row((on ? "✓  " : "     ") + FamilyLooks.label(name), () -> {
                if (on) return;
                heading.setText("Theme: applying " + FamilyLooks.label(name) + "…");
                new Thread(() -> {
                    boolean ok = FamilyLooks.apply(this, name);
                    runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        if (screen == THEMES) render();
                        if (!ok) heading.setText("Theme: couldn't apply " + FamilyLooks.label(name));
                    });
                }, "family-look").start();
            });
        }
        note("Changes the wallpaper, colours and clock. The tiles, PIN rules and remote buttons stay as they are."
                + " Home shows the new look when you go back to it.");
    }

    private void renderInputs() {
        heading.setText("Input tiles" + forWhom());
        Set<String> locked = store.lockedInputs();
        Map<String, String> inputs = store.inputs();
        List<String[]> tv = FamilyTileActivity.tvInputs(this);
        for (String[] t : FamilyTileActivity.INPUT_TILES) {
            String key = t[0], label = FamilyTileActivity.label(this, key), suffix = inputs.get(key);
            // OK steps through: none, then each of the TV's inputs.
            row(label + ": " + (suffix == null ? "not shown" : FamilyTileActivity.inputName(this, suffix)), () -> {
                int at = -1;
                for (int i = 0; i < tv.size(); i++) if (tv.get(i)[0].equals(suffix)) at = i;
                store.setInput(key, at + 1 < tv.size() ? tv.get(at + 1)[0] : null);
                render();
            });
            if (suffix != null) {
                boolean on = locked.contains(key);
                row("    " + label + " needs the PIN: " + (on ? "yes" : "no"), () -> {
                    store.setInputLocked(key, !on);
                    render();
                });
            }
        }
        note("Each tile on Home opens one of the TV's inputs. OK on a tile's line moves it to the next input, then to"
                + " not shown. A tile that isn't shown is hidden from Home.");
    }

    // Actions -------------------------------------------------------------------------------------------------

    private void showLocks(int from) {
        locksFrom = from;
        show(APP_LOCKS);
    }

    /** After a re-render, keeps focus on the row just changed rather than jumping to the top. */
    private void focusRow(String pkg) {
        List<ResolveInfo> apps = leanbackApps();
        Set<String> always = store.alwaysOpen();
        int i = 0;
        for (ResolveInfo ri : apps) {
            String p = ri.activityInfo.packageName;
            if (always.contains(p)) continue;
            if (p.equals(pkg) && i < list.getChildCount()) {
                list.getChildAt(i).requestFocus();
                return;
            }
            i++;
        }
    }

    private void show(int s) {
        screen = s;
        render();
    }

    private void setWindow(LocalTime start, LocalTime end) {
        store.setWindow(start, end);
        render();
    }

    private void cycleRelock() {
        int now = store.relockMinutes(), next = RELOCK_CHOICES[0];
        for (int i = 0; i < RELOCK_CHOICES.length; i++) {
            if (RELOCK_CHOICES[i] == now) next = RELOCK_CHOICES[(i + 1) % RELOCK_CHOICES.length];
        }
        store.setRelockMinutes(next);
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
        if (s.equals(e)) return "off";
        String t = s.format(CLOCK) + " to " + e.format(CLOCK) + weekendText(store.windowWeekendStart(), store.windowWeekendEnd());
        if (!store.windowOn()) return t + " (off)";
        java.time.LocalDate skip = store.windowSkip();
        if (skip != null && !skip.isBefore(java.time.LocalDate.now(store.zone()))) {
            return t + " (skipping " + DateTimeFormatter.ofPattern("EEE", Locale.US).format(skip) + ")";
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
        float d = getResources().getDisplayMetrics().density;
        Button b = new Button(this);
        b.setText(text);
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

    private void note(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(0xB3FFFFFF);
        t.setTextSize(16);
        t.setFocusable(false);
        list.addView(t);
    }

    private static StateListDrawable rowBackground(float d) {
        GradientDrawable normal = new GradientDrawable();
        normal.setCornerRadius(12 * d);
        normal.setColor(0x22FFFFFF);
        GradientDrawable focused = new GradientDrawable();
        focused.setCornerRadius(12 * d);
        focused.setColor(0x55FFFFFF);
        focused.setStroke(Math.round(3 * d), 0xFF6EC1FF);
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused}, focused);
        s.addState(new int[]{}, normal);
        return s;
    }
}
