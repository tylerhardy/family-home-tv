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
            LOCKED_INPUTS = "locked_inputs", INPUTS = "inputs", LIMITS = "daily_limits", USAGE = "usage",
            USAGE_DAY = "usage_day", BED_START = "bed_start", BED_END = "bed_end", BED_ON = "bed_on", BED_SKIP = "bed_skip",
            WINDOW_WE_START = "window_we_start", WINDOW_WE_END = "window_we_end", BED_WE_START = "bed_we_start", BED_WE_END = "bed_we_end",
            EXTRA = "limit_extra", EXTRA_DAY = "limit_extra_day", BED_DIM = "bed_dim", BED_OFF = "bed_off",
            RESTART_WEEKLY = "restart_weekly", RESTART_NIGHTLY = "restart_nightly", RESTART_QUIET = "restart_quiet_until", RESTART_LAST = "restart_last",
            PROFILES = "profiles", PROFILE_NOW = "profile_now",
            BACKGROUNDS = "backgrounds", BACKGROUNDS_MINE = "backgrounds_mine", BACKGROUNDS_MINUTES = "backgrounds_minutes";
    /** The settings each child's profile holds its own copy of, stored as "key@id". Everything else is shared. */
    static final String[] PROFILE_RULES = {LIMITS, EXTRA, EXTRA_DAY, BED_START, BED_END, BED_WE_START, BED_WE_END,
            FREE_APPS, OPEN_APPS, LOCKED_INPUTS};
    static final int MAX_PROFILES = 6;

    private final Context ctx;
    private final SharedPreferences prefs;
    /** The profile whose rules and use this store reads and writes; null for the household's. */
    private final String scope;

    /** The rules in force now: the profile of whoever is watching, or the household's when nobody picked. */
    FamilyStore(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.prefs = this.ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE);
        this.scope = activeIn(prefs);
    }

    private FamilyStore(Context ctx, String scope) {
        this.ctx = ctx.getApplicationContext();
        this.prefs = this.ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE);
        this.scope = scope;
    }

    /** One profile's rules (null for the household's), whoever is watching: for the Parent area and the page. */
    static FamilyStore of(Context ctx, String profile) {
        return new FamilyStore(ctx, profile);
    }

    String scope() { return scope; }

    /** Where this store writes a per-profile setting or its use. */
    private String k(String key) { return scope == null ? key : key + "@" + scope; }

    /** Where it reads a per-profile rule: the profile's own copy, else the household's (a setting added later). */
    private String rk(String key) { return scope != null && prefs.contains(k(key)) ? k(key) : key; }

    // Profiles ------------------------------------------------------------------------------------------------

    /** The children's profiles, id to name, in the order they were added; empty means one profile, the household. */
    Map<String, String> profiles() { return profilesIn(prefs); }

    /** Children's pictures; the page's AVATARS and server.py's are the same list in the same order. */
    static final String[] AVATARS = {"🦊", "🐼", "🦁", "🐸", "🐙", "🦄", "🐯", "🐧"};

    /** The picture chosen for this child, or null for the one avatarFor picks. */
    String avatarChosen(String id) { return prefs.getString("avatar@" + id, null); }

    /** The child's picture: the one chosen, or one picked from the id (the page does the same sum). */
    String avatar(String id) {
        String a = avatarChosen(id);
        return a != null ? a : avatarFor(id);
    }

    static String avatarFor(String id) {
        int n = 0;
        for (int i = 0; i < id.length(); i++) n += id.charAt(i);
        return AVATARS[n % AVATARS.length];
    }

    void setAvatar(String id, String avatar) {
        if (avatar != null && !java.util.Arrays.asList(AVATARS).contains(avatar)) return;
        String now = avatarChosen(id);
        if (avatar == null ? now == null : avatar.equals(now)) return;
        if (avatar == null) prefs.edit().remove("avatar@" + id).apply();
        else prefs.edit().putString("avatar@" + id, avatar).apply();
        FamilyCompanion.localChange(ctx);
    }

    private static Map<String, String> profilesIn(SharedPreferences prefs) {
        Map<String, String> out = new LinkedHashMap<>();
        try {
            org.json.JSONArray a = new org.json.JSONArray(prefs.getString(PROFILES, "[]"));
            for (int i = 0; i < a.length(); i++) {
                org.json.JSONObject o = a.getJSONObject(i);
                out.put(o.getString("id"), o.getString("name"));
            }
        } catch (org.json.JSONException ignored) {
        }
        return out;
    }

    private static String activeIn(SharedPreferences prefs) {
        String id = prefs.getString(PROFILE_NOW, null);
        return id != null && profilesIn(prefs).containsKey(id) ? id : null;
    }

    /** Who is watching: a profile id, or null for nobody picked (the household's rules). */
    String activeProfile() { return activeIn(prefs); }

    String profileName(String id) { return id == null ? null : profiles().get(id); }

    void setActiveProfile(String id) {
        if (id == null || !profiles().containsKey(id)) prefs.edit().remove(PROFILE_NOW).apply();
        else prefs.edit().putString(PROFILE_NOW, id).apply();
    }

    private void saveProfiles(Map<String, String> profiles) {
        org.json.JSONArray a = new org.json.JSONArray();
        try {
            for (Map.Entry<String, String> e : profiles.entrySet()) {
                a.put(new org.json.JSONObject().put("id", e.getKey()).put("name", e.getValue()));
            }
        } catch (org.json.JSONException ignored) {
        }
        prefs.edit().putString(PROFILES, a.toString()).apply();
    }

    static String cleanName(String name) {
        String n = name == null ? "" : name.trim().replaceAll("\\s+", " ");
        return n.length() > 24 ? n.substring(0, 24).trim() : n;
    }

    /**
     * A new child's profile, starting as a copy of the household's rules so nothing loosens by adding one. Returns
     * its id, or null when the name is empty or there are already MAX_PROFILES.
     */
    String addProfile(String name) {
        return addProfile(null, name);
    }

    /** As addProfile(name), with an id from the page; an id already in use is refused. */
    String addProfile(String id, String name) {
        String n = cleanName(name);
        Map<String, String> all = profiles();
        if (n.isEmpty() || all.size() >= MAX_PROFILES || nameTaken(all, null, n)) return null;
        if (id == null) {
            do {
                id = Long.toString(Math.abs(new java.util.Random().nextLong()) % 2176782336L, 36);
            } while (all.containsKey(id));
        } else if (all.containsKey(id) || !id.matches("[a-z0-9]{1,12}")) {
            return null;
        }
        FamilyStore h = of(ctx, null);
        String p = "@" + id;
        LocalTime ws = h.bedWeekendStart(), we = h.bedWeekendEnd();
        prefs.edit().putString(LIMITS + p, prefs.getString(LIMITS, ""))
                .putString(BED_START + p, h.bedStart().toString()).putString(BED_END + p, h.bedEnd().toString())
                .putString(BED_WE_START + p, ws == null ? "" : ws.toString())
                .putString(BED_WE_END + p, we == null ? "" : we.toString())
                .putStringSet(FREE_APPS + p, new HashSet<>(h.freeApps()))
                .putStringSet(OPEN_APPS + p, new HashSet<>(h.openApps()))
                .putStringSet(LOCKED_INPUTS + p, new HashSet<>(h.lockedInputs())).apply();
        all.put(id, n);
        saveProfiles(all);
        FamilyTileActivity.syncInputTiles(ctx);
        FamilyCompanion.localChange(ctx);
        return id;
    }

    /** Two children can't share a name (the page and the server refuse it too), whatever the case. */
    private static boolean nameTaken(Map<String, String> all, String except, String name) {
        for (Map.Entry<String, String> e : all.entrySet()) {
            if (!e.getKey().equals(except) && e.getValue().equalsIgnoreCase(name)) return true;
        }
        return false;
    }

    void renameProfile(String id, String name) {
        String n = cleanName(name);
        Map<String, String> all = profiles();
        if (n.isEmpty() || !all.containsKey(id) || n.equals(all.get(id)) || nameTaken(all, id, n)) return;
        all.put(id, n);
        saveProfiles(all);
        FamilyCompanion.localChange(ctx);
    }

    /** Removes a child's profile with its rules and its use today. Whoever was watching as them falls back to the
     *  household's rules. */
    void removeProfile(String id) {
        Map<String, String> all = profiles();
        if (all.remove(id) == null) return;
        SharedPreferences.Editor e = prefs.edit();
        for (String key : PROFILE_RULES) e.remove(key + "@" + id);
        e.remove(USAGE + "@" + id).remove(USAGE_DAY + "@" + id).remove("avatar@" + id);
        if (id.equals(prefs.getString(PROFILE_NOW, null))) e.remove(PROFILE_NOW);
        e.apply();
        saveProfiles(all);
        FamilyTileActivity.syncInputTiles(ctx);
        FamilyCompanion.localChange(ctx);
    }

    // PIN -----------------------------------------------------------------------------------------------------

    boolean hasPin() { return prefs.contains(PIN_HASH); }

    /** Digits in the PIN, so the pad can submit on the last one; 0 before a PIN is set. */
    int pinLength() { return prefs.getInt(PIN_LENGTH, 0); }

    void setPin(String pin) {
        prefs.edit().putString(PIN_HASH, FamilyPin.hash(pin)).putInt(PIN_LENGTH, pin.length())
                .putInt(ATTEMPTS, 0).putLong(LOCKED_AT, 0).putInt(LOCKOUTS, 0).apply();
    }

    /** A new PIN from the companion app, already hashed there (FamilyPin.validHash); clears any lockout. */
    void setPinHash(String stored, int length) {
        prefs.edit().putString(PIN_HASH, stored).putInt(PIN_LENGTH, length)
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
                bonus > System.currentTimeMillis() ? java.time.Instant.ofEpochMilli(bonus) : null, lockedNow(),
                bedtime(), effectiveLimits(), usedToday());
    }

    /** Today's limits with any extra minutes a parent gave for today added on. */
    Map<String, Integer> effectiveLimits() {
        Map<String, Integer> out = limits(), extra = extraToday();
        for (Map.Entry<String, Integer> e : extra.entrySet()) {
            Integer base = out.get(e.getKey());
            if (base != null) out.put(e.getKey(), base + e.getValue());
        }
        return out;
    }

    /** The day the extra minutes are for, or null for none. */
    java.time.LocalDate extraDay() {
        String d = prefs.getString(k(EXTRA_DAY), null);
        try {
            return d == null ? null : java.time.LocalDate.parse(d);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Extra minutes on top of today's limits, by package; empty once the day they were given for has passed. */
    Map<String, Integer> extraToday() {
        Map<String, Integer> out = new LinkedHashMap<>();
        if (!today().equals(extraDay())) return out;
        for (Map.Entry<String, String> e : pairs(prefs.getString(k(EXTRA), "")).entrySet()) {
            try {
                int m = Integer.parseInt(e.getValue());
                if (m > 0) out.put(e.getKey(), m);
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }

    /** All the extra minutes as stored, with their day, for the page. */
    Map<String, Integer> extraStored() {
        Map<String, Integer> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : pairs(prefs.getString(k(EXTRA), "")).entrySet()) {
            try {
                out.put(e.getKey(), Integer.parseInt(e.getValue()));
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }

    void setExtra(java.time.LocalDate day, Map<String, Integer> minutes) {
        StringBuilder b = new StringBuilder();
        for (Map.Entry<String, Integer> e : minutes.entrySet()) {
            if (e.getValue() > 0) b.append(b.length() == 0 ? "" : ",").append(e.getKey()).append('=').append(e.getValue());
        }
        if (day == null || b.length() == 0) prefs.edit().remove(k(EXTRA)).remove(k(EXTRA_DAY)).apply();
        else prefs.edit().putString(k(EXTRA), b.toString()).putString(k(EXTRA_DAY), day.toString()).apply();
        FamilyCompanion.localChange(ctx);
    }

    // Daily limits --------------------------------------------------------------------------------------------

    /** Minutes a day, by package; an app without one isn't listed. */
    Map<String, Integer> limits() {
        Map<String, Integer> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : pairs(prefs.getString(rk(LIMITS), "")).entrySet()) {
            try {
                int m = Integer.parseInt(e.getValue());
                if (m > 0) out.put(e.getKey(), m);
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }

    /** Sets one app's daily limit in minutes; 0 removes it. */
    void setLimit(String pkg, int minutes) {
        Map<String, Integer> now = limits();
        if (minutes > 0) now.put(pkg, Math.min(minutes, 1440)); else now.remove(pkg);
        setLimits(now);
    }

    void setLimits(Map<String, Integer> limits) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Integer> e : limits.entrySet()) {
            if (e.getValue() == null || e.getValue() <= 0) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        prefs.edit().putString(k(LIMITS), sb.toString()).apply();
        FamilyCompanion.localChange(ctx);
    }

    /** Today's use in seconds by package, counted by the gatekeeper while the app is in front and the screen on. */
    Map<String, Long> usedToday() {
        Map<String, Long> out = new LinkedHashMap<>();
        if (!today().toString().equals(prefs.getString(k(USAGE_DAY), ""))) return out;
        for (Map.Entry<String, String> e : pairs(prefs.getString(k(USAGE), "")).entrySet()) {
            try {
                out.put(e.getKey(), Long.parseLong(e.getValue()));
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }

    /** Adds seconds to an app's use today; the first count on a new day starts the day afresh. */
    synchronized void addUsage(String pkg, long seconds) {
        if (pkg == null || seconds <= 0) return;
        Map<String, Long> used = usedToday();
        used.merge(pkg, seconds, Long::sum);
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Long> e : used.entrySet()) {
            if (sb.length() > 0) sb.append(',');
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        prefs.edit().putString(k(USAGE_DAY), today().toString()).putString(k(USAGE), sb.toString()).apply();
    }

    java.time.LocalDate today() {
        return java.time.ZonedDateTime.now(zone()).toLocalDate();
    }

    private static Map<String, String> pairs(String csv) {
        Map<String, String> out = new LinkedHashMap<>();
        if (csv != null && !csv.isEmpty()) for (String line : csv.split(",")) put(out, line);
        return out;
    }

    // Bedtime -------------------------------------------------------------------------------------------------

    /** Bedtime's hours; a start equal to the end means none set. */
    LocalTime bedStart() { return time(rk(BED_START), R.string.family_bed_start); }

    LocalTime bedEnd() { return time(rk(BED_END), R.string.family_bed_end); }

    void setBedtime(LocalTime start, LocalTime end) {
        prefs.edit().putString(k(BED_START), start.toString()).putString(k(BED_END), end.toString()).apply();
        FamilyCompanion.localChange(ctx);
    }

    boolean bedOn() { return prefs.getBoolean(BED_ON, true); }

    /** The wind-down: the screen dims over the last minutes before bedtime. */
    boolean bedDim() { return prefs.getBoolean(BED_DIM, true); }

    void setBedDim(boolean on) { prefs.edit().putBoolean(BED_DIM, on).apply(); FamilyCompanion.localChange(ctx); }

    /** Minutes after bedtime starts that the TV turns itself off (through the sleep timer); 0 for never. */
    int bedOff() { return prefs.getInt(BED_OFF, 0); }

    void setBedOff(int minutes) {
        prefs.edit().putInt(BED_OFF, Math.max(0, Math.min(minutes, 240))).apply();
        FamilyCompanion.localChange(ctx);
    }

    /** A restart once a week, early on Sunday while the screen is off: the TV's audio service wedges after days up. */
    boolean restartWeekly() { return prefs.getBoolean(RESTART_WEEKLY, false); }

    void setRestartWeekly(boolean on) { prefs.edit().putBoolean(RESTART_WEEKLY, on).apply(); FamilyCompanion.localChange(ctx); }

    /** With restartWeekly on: every night at 3, not only Sunday. */
    boolean restartNightly() { return prefs.getBoolean(RESTART_NIGHTLY, false); }

    void setRestartNightly(boolean on) { prefs.edit().putBoolean(RESTART_NIGHTLY, on).apply(); FamilyCompanion.localChange(ctx); }

    /** The household's own pictures for Home, as the page's ids in its order (FamilyBackgrounds). Set by the page. */
    java.util.List<String> backgrounds() {
        java.util.List<String> out = new java.util.ArrayList<>();
        try {
            org.json.JSONArray a = new org.json.JSONArray(prefs.getString(BACKGROUNDS, "[]"));
            for (int i = 0; i < a.length(); i++) out.add(a.getString(i));
        } catch (org.json.JSONException ignored) {
        }
        return out;
    }

    /** Whether Home shows those pictures instead of the look's wallpapers (both are kept). */
    boolean backgroundsMine() { return prefs.getBoolean(BACKGROUNDS_MINE, false); }

    /** How often Home moves to the next picture. */
    int backgroundsMinutes() { return prefs.getInt(BACKGROUNDS_MINUTES, 15); }

    /** From the page only, so no push back: the TV never changes them itself. */
    void setBackgrounds(java.util.List<String> ids, boolean mine, int minutes) {
        prefs.edit().putString(BACKGROUNDS, new org.json.JSONArray(ids).toString()).putBoolean(BACKGROUNDS_MINE, mine)
                .putInt(BACKGROUNDS_MINUTES, Math.max(1, Math.min(minutes, 1440))).apply();
    }

    /** Until this wall-clock time, a TV that comes back from a restart goes straight to standby (a scheduled one). */
    long restartQuietUntil() { return prefs.getLong(RESTART_QUIET, 0); }

    void setRestartQuietUntil(long at) { prefs.edit().putLong(RESTART_QUIET, at).commit(); }

    /** The date of the last scheduled restart, so one Sunday restarts once. */
    String restartLast() { return prefs.getString(RESTART_LAST, ""); }

    void setRestartLast(String day) { prefs.edit().putString(RESTART_LAST, day).commit(); }

    void setBedOn(boolean on) { prefs.edit().putBoolean(BED_ON, on).apply(); FamilyCompanion.localChange(ctx); }

    /** The one night skipped, by the date bedtime starts on; null for none. */
    java.time.LocalDate bedSkip() {
        String s = prefs.getString(BED_SKIP, null);
        try {
            return s == null ? null : java.time.LocalDate.parse(s);
        } catch (RuntimeException e) {
            return null;
        }
    }

    void setBedSkip(java.time.LocalDate d) {
        if (d == null) prefs.edit().remove(BED_SKIP).apply();
        else prefs.edit().putString(BED_SKIP, d.toString()).apply();
        FamilyCompanion.localChange(ctx);
    }

    /** Every night, with other hours on Friday and Saturday nights if the parent set them. */
    FamilyPolicy.Window bedtime() {
        return new FamilyPolicy.Window(bedStart(), bedEnd(), zone(), EnumSet.allOf(DayOfWeek.class), bedOn(), bedSkip())
                .withAlt(bedWeekendStart(), bedWeekendEnd(), FamilyPolicy.WEEKEND_NIGHTS);
    }

    /** Friday and Saturday nights' bedtime, or null for the same as every night. */
    LocalTime bedWeekendStart() { return pairOrNull(rk(BED_WE_START), rk(BED_WE_END))[0]; }

    LocalTime bedWeekendEnd() { return pairOrNull(rk(BED_WE_START), rk(BED_WE_END))[1]; }

    void setBedWeekend(LocalTime start, LocalTime end) {
        putPair(k(BED_WE_START), k(BED_WE_END), start, end);
    }

    /** Saturday and Sunday's free time, or null for the same as other days. */
    LocalTime windowWeekendStart() { return pairOrNull(WINDOW_WE_START, WINDOW_WE_END)[0]; }

    LocalTime windowWeekendEnd() { return pairOrNull(WINDOW_WE_START, WINDOW_WE_END)[1]; }

    void setWindowWeekend(LocalTime start, LocalTime end) {
        putPair(WINDOW_WE_START, WINDOW_WE_END, start, end);
    }

    private LocalTime optTime(String key) {
        String v = prefs.getString(key, null);
        try {
            return v == null ? null : LocalTime.parse(v);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private LocalTime[] pairOrNull(String a, String b) {
        LocalTime s = optTime(a), e = optTime(b);
        return s == null || e == null ? new LocalTime[]{null, null} : new LocalTime[]{s, e};
    }

    private void putPair(String a, String b, LocalTime start, LocalTime end) {
        // A profile keeps "" for "same hours every night", so it doesn't fall back to the household's weekend hours.
        if (start == null || end == null) {
            if (a.contains("@")) prefs.edit().putString(a, "").putString(b, "").apply();
            else prefs.edit().remove(a).remove(b).apply();
        }
        else prefs.edit().putString(a, start.toString()).putString(b, end.toString()).apply();
        FamilyCompanion.localChange(ctx);
    }

    // Free time now and Lock now ------------------------------------------------------------------------------

    /** When a free time started on the spot ends (epoch ms); 0 or past for none. */
    long bonusUntil() { return prefs.getLong(BONUS_UNTIL, 0); }

    /** The volume limit the gatekeeper holds the TV to now, 1..100, or 0 for none: the step in force, else the plain limit. */
    int volumeMax() { return FamilyPolicy.volumeCap(volumeBase(), volumeSteps(), LocalTime.now(zone())); }

    /** The plain volume limit (set from the companion page), used when there are no steps by time of day. */
    int volumeBase() { return prefs.getInt("volume_max", 0); }

    /** The volume steps by time of day as the page sent them: [{"from": "HH:MM", "max": n}], sorted. */
    String volumeStepsJson() { return prefs.getString("volume_steps", "[]"); }

    void setVolumeStepsJson(String json) {
        prefs.edit().putString("volume_steps", json == null ? "[]" : json).apply();
        FamilyCompanion.localChange(ctx);
    }

    /**
     * The level to turn the volume to now, or 0: once each time a step with "set" starts, or at the first call
     * during it (the screen was off when it started). The first call ever only notes the step, so an update or a
     * new schedule doesn't change the volume by itself.
     */
    int volumeToSet() {
        int[][] steps = volumeSteps();
        java.time.LocalDateTime now = java.time.LocalDateTime.now(zone());
        String start = FamilyPolicy.volumeStepStart(steps, now), seen = prefs.getString("volume_step_seen", null);
        if (start == null || start.equals(seen)) return 0;
        prefs.edit().putString("volume_step_seen", start).apply();
        if (seen == null) return 0;
        int[] st = steps[FamilyPolicy.volumeStep(steps, now.toLocalTime())];
        return st[2] == 1 ? st[1] : 0;
    }

    /** The steps as {minute of day, limit, 1 to turn the volume to it}; a step that doesn't parse is skipped. */
    int[][] volumeSteps() {
        java.util.List<int[]> out = new java.util.ArrayList<>();
        try {
            org.json.JSONArray a = new org.json.JSONArray(volumeStepsJson());
            for (int i = 0; i < a.length(); i++) {
                org.json.JSONObject o = a.optJSONObject(i);
                if (o == null) continue;
                try {
                    LocalTime at = LocalTime.parse(o.getString("from"));
                    int max = o.getInt("max");
                    if (max >= 1 && max <= 100) out.add(new int[]{at.getHour() * 60 + at.getMinute(), max, o.optBoolean("set") ? 1 : 0});
                } catch (Exception ignored) { }
            }
        } catch (org.json.JSONException ignored) { }
        out.sort((x, y) -> Integer.compare(x[0], y[0]));
        return out.toArray(new int[0][]);
    }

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
        return prefs.getStringSet(rk(FREE_APPS),
                new HashSet<>(Arrays.asList(ctx.getResources().getStringArray(R.array.family_free_apps))));
    }

    void setFreeApps(Set<String> apps) { prefs.edit().putStringSet(k(FREE_APPS), new HashSet<>(apps)).apply(); FamilyCompanion.localChange(ctx); }

    /**
     * Apps the parent made open at all times. Kept apart from alwaysOpen(), which the gatekeeper treats as
     * overlays that don't start a visit: one of these is an ordinary visit that never needs the PIN.
     */
    Set<String> openApps() {
        return prefs.getStringSet(rk(OPEN_APPS),
                new HashSet<>(Arrays.asList(ctx.getResources().getStringArray(R.array.family_open_apps))));
    }

    /** One app's access: PIN, free time, or always open. */
    void setAccess(String pkg, int access) {
        Set<String> free = new HashSet<>(freeApps()), open = new HashSet<>(openApps());
        free.remove(pkg);
        open.remove(pkg);
        if (access == ACCESS_FREE_TIME) free.add(pkg);
        if (access == ACCESS_OPEN) open.add(pkg);
        prefs.edit().putStringSet(k(FREE_APPS), free).putStringSet(k(OPEN_APPS), open).apply();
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
        return new FamilyPolicy.Window(windowStart(), windowEnd(), zone(), windowDays(), windowOn(), windowSkip())
                .withAlt(optTime(WINDOW_WE_START), optTime(WINDOW_WE_END), FamilyPolicy.WEEKEND_DAYS);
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
        return prefs.getStringSet(rk(LOCKED_INPUTS),
                new HashSet<>(Arrays.asList(ctx.getResources().getStringArray(R.array.family_locked_inputs))));
    }

    void setInputLocked(String key, boolean locked) {
        Set<String> s = new HashSet<>(lockedInputs());
        if (locked) s.add(key); else s.remove(key);
        prefs.edit().putStringSet(k(LOCKED_INPUTS), s).apply();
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
