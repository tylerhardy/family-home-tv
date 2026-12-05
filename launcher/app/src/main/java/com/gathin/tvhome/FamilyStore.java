package com.gathin.tvhome;

import android.content.Context;
import android.content.SharedPreferences;

import java.time.DayOfWeek;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * family: the parent's settings and the PIN, in the app's private preferences. Defaults come from
 * res/values/family.xml until the parent area changes a value.
 */
final class FamilyStore {
    private static final String FILE = "family";
    private static final String PIN_HASH = "pin_hash", PIN_LENGTH = "pin_length";
    private static final String ATTEMPTS = "attempts", LOCKED_AT = "locked_at", LOCKOUTS = "lockouts";
    static final String BONUS_UNTIL = "bonus_until", LOCKED_NOW = "locked_now";
    static final String FREE_APPS = "free_apps", OPEN_APPS = "open_apps", WINDOW_START = "window_start", WINDOW_END = "window_end",
            WINDOW_DAYS = "window_days", WINDOW_ON = "window_on", WINDOW_SKIP = "window_skip", WARNINGS = "window_warnings", RELOCK = "relock_standby_minutes",
            LOCKED_INPUTS = "locked_inputs", INPUTS = "inputs";

    private final Context ctx;
    private final SharedPreferences prefs;

    FamilyStore(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.prefs = this.ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    // PIN -----------------------------------------------------------------------------------------------------

    boolean hasPin() { return prefs.contains(PIN_HASH); }

    /** Digits in the PIN, so the pad can submit on the last one; 0 before a PIN is set. */
    int pinLength() { return prefs.getInt(PIN_LENGTH, 0); }

    void setPin(String pin) {
        prefs.edit().putString(PIN_HASH, FamilyPin.hash(pin)).putInt(PIN_LENGTH, pin.length())
                .putInt(ATTEMPTS, 0).putLong(LOCKED_AT, 0).putInt(LOCKOUTS, 0).apply();
    }

    /** Milliseconds of lockout left after too many wrong PINs. */
    long lockoutLeft() {
        return FamilyPin.lockoutLeft(prefs.getLong(LOCKED_AT, 0), FamilyPin.lockoutMs(prefs.getInt(LOCKOUTS, 0)),
                System.currentTimeMillis());
    }

    /**
     * Checks a PIN, counting wrong ones. The fifth wrong one starts a 1-minute lockout; after that, each wrong PIN
     * starts another, twice as long, up to 5 minutes (FamilyPin.lockoutMs). A right PIN clears it all.
     */
    boolean check(String pin) {
        if (lockoutLeft() > 0) return false;
        if (FamilyPin.verify(pin, prefs.getString(PIN_HASH, null))) {
            prefs.edit().putInt(ATTEMPTS, 0).putLong(LOCKED_AT, 0).putInt(LOCKOUTS, 0).apply();
            return true;
        }
        int lockouts = prefs.getInt(LOCKOUTS, 0);
        int attempts = prefs.getInt(ATTEMPTS, 0) + 1;
        SharedPreferences.Editor e = prefs.edit();
        if (lockouts > 0 || attempts >= FamilyPin.MAX_ATTEMPTS) {
            e.putInt(ATTEMPTS, 0).putInt(LOCKOUTS, lockouts + 1).putLong(LOCKED_AT, System.currentTimeMillis());
        } else {
            e.putInt(ATTEMPTS, attempts);
        }
        e.apply();
        return false;
    }

    // Policy --------------------------------------------------------------------------------------------------

    /** The rule set: the system's always-open packages plus the apps the parent made always open. */
    FamilyPolicy policy() {
        long bonus = bonusUntil();
        return new FamilyPolicy(alwaysOpen(), openApps(), freeApps(), window(),
                bonus > System.currentTimeMillis() ? java.time.Instant.ofEpochMilli(bonus) : null, lockedNow());
    }

    // Free time now and Lock now ------------------------------------------------------------------------------

    /** When a free time started on the spot ends (epoch ms); 0 or past for none. */
    long bonusUntil() { return prefs.getLong(BONUS_UNTIL, 0); }

    /** The volume limit the gatekeeper holds the TV to, 1..100, or 0 for none (set from the companion page). */
    int volumeMax() { return prefs.getInt("volume_max", 0); }

    void setVolumeMax(int v) {
        prefs.edit().putInt("volume_max", Math.max(0, Math.min(100, v))).apply();
        FamilyCompanion.localChange(ctx);
    }

    /** Sleep timer: when the gatekeeper turns the TV off (epoch ms), or 0. */
    long sleepAt() { return prefs.getLong("sleep_at", 0); }

    void setSleepAt(long epochMs) {
        prefs.edit().putLong("sleep_at", Math.max(0, epochMs)).apply();
        FamilyCompanion.localChange(ctx);
    }

    void setBonusUntil(long epochMs) {
        prefs.edit().putLong(BONUS_UNTIL, Math.max(0, epochMs)).apply();
        FamilyCompanion.localChange(ctx);
    }

    boolean lockedNow() { return prefs.getBoolean(LOCKED_NOW, false); }

    /** Locking also ends every PIN unlock under way, so a show already open is covered on the next check. */
    void setLockedNow(boolean on) {
        prefs.edit().putBoolean(LOCKED_NOW, on).apply();
        if (on) FamilyGate.revokeAll();
        FamilyCompanion.localChange(ctx);
    }

    Set<String> alwaysOpen() {
        Set<String> s = new HashSet<>(Arrays.asList(ctx.getResources().getStringArray(R.array.family_always_open)));
        s.add(ctx.getPackageName());
        return s;
    }

    Set<String> freeApps() {
        return prefs.getStringSet(FREE_APPS,
                new HashSet<>(Arrays.asList(ctx.getResources().getStringArray(R.array.family_free_apps))));
    }

    void setFreeApps(Set<String> apps) { prefs.edit().putStringSet(FREE_APPS, new HashSet<>(apps)).apply(); FamilyCompanion.localChange(ctx); }

    /**
     * Apps the parent made open at all times. Kept apart from alwaysOpen(), which the gatekeeper treats as
     * overlays that don't start a visit: one of these is an ordinary visit that never needs the PIN.
     */
    Set<String> openApps() {
        return prefs.getStringSet(OPEN_APPS,
                new HashSet<>(Arrays.asList(ctx.getResources().getStringArray(R.array.family_open_apps))));
    }

    /** One app's access: PIN, free time, or always open. */
    void setAccess(String pkg, int access) {
        Set<String> free = new HashSet<>(freeApps()), open = new HashSet<>(openApps());
        free.remove(pkg);
        open.remove(pkg);
        if (access == ACCESS_FREE_TIME) free.add(pkg);
        if (access == ACCESS_OPEN) open.add(pkg);
        prefs.edit().putStringSet(FREE_APPS, free).putStringSet(OPEN_APPS, open).apply();
        FamilyCompanion.localChange(ctx);
    }

    static final int ACCESS_PIN = 0, ACCESS_FREE_TIME = 1, ACCESS_OPEN = 2;

    int access(String pkg) {
        if (openApps().contains(pkg)) return ACCESS_OPEN;
        return freeApps().contains(pkg) ? ACCESS_FREE_TIME : ACCESS_PIN;
    }

    LocalTime windowStart() { return time(WINDOW_START, R.string.family_window_start); }

    LocalTime windowEnd() { return time(WINDOW_END, R.string.family_window_end); }

    void setWindow(LocalTime start, LocalTime end) {
        prefs.edit().putString(WINDOW_START, start.toString()).putString(WINDOW_END, end.toString()).apply();
        FamilyCompanion.localChange(ctx);
    }

    Set<DayOfWeek> windowDays() {
        Set<DayOfWeek> days = EnumSet.noneOf(DayOfWeek.class);
        for (int d : ints(prefs.getString(WINDOW_DAYS, ctx.getString(R.string.family_window_days)))) {
            if (d >= 1 && d <= 7) days.add(DayOfWeek.of(d));
        }
        return days;
    }

    void setWindowDays(Set<DayOfWeek> days) {
        StringBuilder b = new StringBuilder();
        for (DayOfWeek d : days) b.append(b.length() == 0 ? "" : ",").append(d.getValue());
        prefs.edit().putString(WINDOW_DAYS, b.toString()).apply();
    }

    ZoneId zone() {
        try {
            return ZoneId.of(ctx.getString(R.string.family_window_zone));
        } catch (RuntimeException e) {
            return ZoneId.systemDefault();
        }
    }

    /** The parent's on/off switch for free time; the times are kept while it is off. */
    boolean windowOn() { return prefs.getBoolean(WINDOW_ON, true); }

    void setWindowOn(boolean on) { prefs.edit().putBoolean(WINDOW_ON, on).apply(); FamilyCompanion.localChange(ctx); }

    /** The one free-time morning that is skipped, by its start date; null for none. */
    java.time.LocalDate windowSkip() {
        String s = prefs.getString(WINDOW_SKIP, null);
        try {
            return s == null ? null : java.time.LocalDate.parse(s);
        } catch (RuntimeException e) {
            return null;
        }
    }

    void setWindowSkip(java.time.LocalDate d) {
        if (d == null) prefs.edit().remove(WINDOW_SKIP).apply();
        else prefs.edit().putString(WINDOW_SKIP, d.toString()).apply();
        FamilyCompanion.localChange(ctx);
    }

    FamilyPolicy.Window window() {
        return new FamilyPolicy.Window(windowStart(), windowEnd(), zone(), windowDays(), windowOn(), windowSkip());
    }

    /** Minutes before the window's end at which a warning shows, largest first. */
    List<Integer> warnings() {
        List<Integer> out = new ArrayList<>();
        for (int m : ints(prefs.getString(WARNINGS, ctx.getString(R.string.family_window_warnings)))) {
            if (m > 0) out.add(m);
        }
        out.sort((a, b) -> Integer.compare(b, a));
        return out;
    }

    int relockMinutes() {
        return prefs.getInt(RELOCK, ctx.getResources().getInteger(R.integer.family_relock_standby_minutes));
    }

    void setRelockMinutes(int minutes) { prefs.edit().putInt(RELOCK, minutes).apply(); FamilyCompanion.localChange(ctx); }

    // Inputs --------------------------------------------------------------------------------------------------

    /**
     * Tile key ("xbox") to TV input id suffix ("HW15"), in tile order: what the parent chose in the Parent area or
     * on the page, else family_inputs. A tile with no input is left out (and hidden from Home).
     */
    Map<String, String> inputs() {
        Map<String, String> out = new LinkedHashMap<>();
        String saved = prefs.getString(INPUTS, null);
        if (saved != null) {
            for (String line : saved.split(",")) put(out, line);
            return out;
        }
        for (String line : ctx.getResources().getStringArray(R.array.family_inputs)) put(out, line);
        return out;
    }

    private static void put(Map<String, String> out, String line) {
        int eq = line.indexOf('=');
        if (eq > 0 && eq < line.length() - 1) out.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
    }

    /** Points a tile at an input (its id suffix), or at none with null. Keeps the tile order of FamilyTileActivity. */
    void setInput(String key, String suffix) {
        Map<String, String> now = inputs();
        StringBuilder sb = new StringBuilder();
        for (String[] t : FamilyTileActivity.INPUT_TILES) {
            String v = t[0].equals(key) ? suffix : now.get(t[0]);
            if (v == null || v.isEmpty()) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(t[0]).append('=').append(v);
        }
        prefs.edit().putString(INPUTS, sb.toString()).apply();
        FamilyTileActivity.syncInputTiles(ctx);
        FamilyCompanion.reportSoon(ctx);
        FamilyCompanion.localChange(ctx);
    }

    Set<String> lockedInputs() {
        return prefs.getStringSet(LOCKED_INPUTS,
                new HashSet<>(Arrays.asList(ctx.getResources().getStringArray(R.array.family_locked_inputs))));
    }

    void setInputLocked(String key, boolean locked) {
        Set<String> s = new HashSet<>(lockedInputs());
        if (locked) s.add(key); else s.remove(key);
        prefs.edit().putStringSet(LOCKED_INPUTS, s).apply();
        FamilyCompanion.localChange(ctx);
    }

    // ---------------------------------------------------------------------------------------------------------

    private LocalTime time(String key, int defRes) {
        try {
            return LocalTime.parse(prefs.getString(key, ctx.getString(defRes)));
        } catch (RuntimeException e) {
            return LocalTime.parse(ctx.getString(defRes));
        }
    }

    static List<Integer> ints(String csv) {
        List<Integer> out = new ArrayList<>();
        if (csv == null) return out;
        for (String p : csv.split(",")) {
            try {
                out.add(Integer.parseInt(p.trim()));
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }
}
