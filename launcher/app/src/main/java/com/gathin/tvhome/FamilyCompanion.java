package com.gathin.tvhome;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * family: the TV half of the companion web app (family/companion/). The TV pulls its settings from the server; nothing
 * on the TV listens for connections. Each sync either pushes a change the parent made on the TV, or pulls the
 * server's document when its revision is newer than the one last applied. Last write wins.
 *
 * The address and token arrive once as companion.json in the app's external files dir (adb writes it, see
 * family/tools/companion-pair.sh); they move into private preferences and the file is deleted.
 */
final class FamilyCompanion {
    private static final String TAG = "FamilyCompanion";
    private static final String PREFS = "family", URL_KEY = "companion_url", TOKEN = "companion_token",
            REV = "companion_rev", DIRTY = "companion_dirty", FIELDS_SENT = "companion_fields_sent", REPORTED = "companion_reported2",
            MESSAGE = "companion_message";
    private static final long REPORT_MS = 60 * 60_000L;
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    /** Set while a pulled document is being applied, so those writes aren't pushed straight back. */
    private static volatile boolean applying;

    /** Told when a pulled document changed the rules (the gatekeeper, Home's padlocks, an open PIN screen), and
     *  handed messages from the page (the gatekeeper shows them). Called on the sync thread. */
    interface Listener {
        void onRulesChanged();

        default void onMessage(String text) {}

        /** The page asked for a screenshot; the gatekeeper takes it and calls {@link #snapshot}. */
        default void onSnapshot(long id) {}

        /** A command from the page (home, off, on, volume, mute, unmute, input); answer with commandDone. */
        default void onCommand(long id, String action, String value) {}
    }

    private static final java.util.List<Listener> LISTENERS = new java.util.concurrent.CopyOnWriteArrayList<>();

    static void addListener(Listener l) {
        if (!LISTENERS.contains(l)) LISTENERS.add(l);
    }

    static void removeListener(Listener l) {
        LISTENERS.remove(l);
    }

    private FamilyCompanion() {}

    /** A setting changed on the TV: push it now. */
    /** The next sync reports the app and input lists again, rather than waiting for the hour. */
    static void reportSoon(Context ctx) {
        prefs(ctx).edit().remove(REPORTED).apply();
    }

    static void localChange(Context ctx) {
        if (applying) return;
        prefs(ctx).edit().putBoolean(DIRTY, true).apply();
        sync(ctx);
    }

    // The open request -----------------------------------------------------------------------------------------

    /** Holds GET /tv/wait open; the server answers the moment the page changes something, so a change on the
     *  phone reaches the TV in about a second rather than at the next timer sync. */
    private static Thread waiter;

    static synchronized void startWaiting(Context ctx) {
        if (waiter != null) return;
        Context app = ctx.getApplicationContext();
        waiter = new Thread(() -> waitLoop(app), "companion-wait");
        waiter.setDaemon(true);
        waiter.start();
    }

    static synchronized void stopWaiting() {
        if (waiter != null) waiter.interrupt();
        waiter = null;
    }

    private static void waitLoop(Context ctx) {
        long v = -1, lastSnap = 0, lastCmd = 0;
        Thread me = Thread.currentThread();
        while (!me.isInterrupted()) {
            try {
                SharedPreferences p = prefs(ctx);
                String base = p.getString(URL_KEY, null), token = p.getString(TOKEN, null);
                if (base == null || token == null) {
                    Thread.sleep(60_000);   // not paired yet; the timer's sync reads the pairing file
                    continue;
                }
                Reply r = call(base + "/tv/wait?v=" + v, "GET", token, null, 60_000);
                if (r.code != 200) {
                    Thread.sleep(15_000);
                    continue;
                }
                JSONObject j = new JSONObject(r.body);
                long now = j.getLong("v"), snap = j.optLong("snap", 0);
                if (now != v) {
                    v = now;
                    sync(ctx);
                }
                JSONObject cmd = j.optJSONObject("cmd");
                if (cmd != null && cmd.optLong("id") != lastCmd) {
                    lastCmd = cmd.optLong("id");
                    String value = cmd.isNull("value") ? null : String.valueOf(cmd.get("value"));
                    for (Listener l : LISTENERS) l.onCommand(lastCmd, cmd.optString("action"), value);
                }
                if (snap != 0 && snap != lastSnap) {
                    lastSnap = snap;
                    for (Listener l : LISTENERS) l.onSnapshot(snap);
                }
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                Log.w(TAG, "wait: " + e);
                try {
                    Thread.sleep(10_000);
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }
    }

    // Status, events, snapshots --------------------------------------------------------------------------------

    /** What is on screen now (the gatekeeper sends it when it changes, and once a minute). */
    static void status(Context ctx, JSONObject status) {
        send(ctx, "/tv/status", status);
    }

    /** The outcome of a page command, for the page's toast. */
    static void commandDone(Context ctx, long id, boolean ok, String error) {
        try {
            JSONObject j = new JSONObject().put("ok", ok);
            if (error != null) j.put("error", error);
            send(ctx, "/tv/command?id=" + id, j);
        } catch (Exception e) {
            Log.w(TAG, "command: " + e);
        }
    }

    /** Something the activity log should show: "unlock", "lockout" or "parent". */
    static void event(Context ctx, String kind, String label, Integer minutes) {
        try {
            JSONObject j = new JSONObject().put("kind", kind).put("label", label);
            if (minutes != null) j.put("minutes", (int) minutes);
            send(ctx, "/tv/event", j);
        } catch (Exception e) {
            Log.w(TAG, "event: " + e);
        }
    }

    private static void send(Context ctx, String path, JSONObject body) {
        Context app = ctx.getApplicationContext();
        WORKER.execute(() -> {
            try {
                SharedPreferences p = prefs(app);
                String base = p.getString(URL_KEY, null), token = p.getString(TOKEN, null);
                if (base != null && token != null) call(base + path, "PUT", token, body);
            } catch (Exception e) {
                Log.w(TAG, path + ": " + e);
            }
        });
    }

    /** Uploads a screenshot (a JPEG) for the page's request id, or the reason there is none. Off the main thread. */
    static void snapshot(Context ctx, long id, byte[] jpeg, boolean dark, String label, String error) {
        Context app = ctx.getApplicationContext();
        WORKER.execute(() -> {
            try {
                SharedPreferences p = prefs(app);
                String base = p.getString(URL_KEY, null), token = p.getString(TOKEN, null);
                if (base == null || token == null) return;
                String url = base + "/tv/snapshot?id=" + id
                        + (error == null ? "" : "&error=" + java.net.URLEncoder.encode(error, "UTF-8"));
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                try {
                    c.setConnectTimeout(10_000);
                    c.setReadTimeout(20_000);
                    c.setRequestMethod("PUT");
                    c.setRequestProperty("Authorization", "Bearer " + token);
                    c.setRequestProperty("Content-Type", "image/jpeg");
                    c.setRequestProperty("X-Protected", dark ? "1" : "0");
                    if (label != null) c.setRequestProperty("X-Label", java.net.URLEncoder.encode(label, "UTF-8"));
                    byte[] body = jpeg == null ? new byte[0] : jpeg;
                    c.setDoOutput(true);
                    c.setFixedLengthStreamingMode(body.length);
                    try (OutputStream out = c.getOutputStream()) {
                        out.write(body);
                    }
                    int code = c.getResponseCode();
                    Log.i(TAG, "snapshot " + id + " uploaded: " + code + (error == null ? "" : " (" + error + ")"));
                } finally {
                    c.disconnect();
                }
            } catch (Exception e) {
                Log.w(TAG, "snapshot upload: " + e);
            }
        });
    }

    /** One sync, off the main thread. Called from the gatekeeper's timer. */
    static void sync(Context ctx) {
        Context app = ctx.getApplicationContext();
        WORKER.execute(() -> {
            try {
                syncNow(app);
            } catch (Exception e) {
                Log.w(TAG, "sync failed: " + e);
            }
        });
    }

    private static void syncNow(Context ctx) throws Exception {
        importPairing(ctx);
        SharedPreferences p = prefs(ctx);
        String base = p.getString(URL_KEY, null), token = p.getString(TOKEN, null);
        if (base == null || token == null) return;
        long now = System.currentTimeMillis();
        if (now - p.getLong(REPORTED, 0) > REPORT_MS) {
            if (call(base + "/tv/report", "PUT", token, report(ctx)).code == 200) {
                p.edit().putLong(REPORTED, now).apply();
            }
        }
        long code = FamilyUpdate.installedCode(ctx);
        if (p.getLong("companion_code", 0) != code) {
            // After an update, fetch the whole document once: a setting this version knows and the last one didn't
            // (volume_steps in 1.3.6) may sit at a revision the old version already applied. The page wins over a
            // change the old version hadn't sent, so this version's defaults never overwrite the page's values.
            p.edit().putLong("companion_code", code).putLong(REV, -1).putBoolean(DIRTY, false).apply();
        }
        if (!p.getBoolean(FIELDS_SENT, false)) {
            // Once, after the update that added input tiles, daily limits and bedtime: the server has never heard them.
            p.edit().putBoolean(FIELDS_SENT, true).putBoolean(DIRTY, true).apply();
        }
        if (p.getBoolean(DIRTY, false)) {
            JSONObject body = new JSONObject().put("settings", local(ctx));
            Reply r = call(base + "/tv/settings", "PUT", token, body);
            if (r.code == 200) {
                p.edit().putLong(REV, new JSONObject(r.body).getLong("rev")).putBoolean(DIRTY, false).apply();
                Log.i(TAG, "pushed the TV's settings");
            }
            return;
        }
        Reply r = call(base + "/tv/settings?rev=" + p.getLong(REV, -1), "GET", token, null);
        if (r.code == 200) {
            JSONObject doc = new JSONObject(r.body);
            apply(ctx, doc.getJSONObject("settings"));
            p.edit().putLong(REV, doc.getLong("rev")).apply();
            Log.i(TAG, "applied revision " + doc.getLong("rev"));
            FamilyBackgrounds.sync(ctx, base, token);   // before the listeners, so Home rebuilds with the pictures there
            for (Listener l : LISTENERS) l.onRulesChanged();
        } else {
            FamilyBackgrounds.sync(ctx, base, token);   // a picture that failed to arrive: tried again (cheap when none)
        }
        pullMessage(ctx, base, token);
    }

    /** A message typed on the page ("Dinner in 5 minutes"), shown once over whatever is on screen. */
    private static void pullMessage(Context ctx, String base, String token) throws Exception {
        SharedPreferences p = prefs(ctx);
        Reply r = call(base + "/tv/message?after=" + p.getLong(MESSAGE, 0), "GET", token, null);
        if (r.code != 200) return;
        JSONObject m = new JSONObject(r.body);
        p.edit().putLong(MESSAGE, m.getLong("id")).apply();
        // A message older than five minutes (the TV was off) would only confuse; it is marked read, not shown.
        if (m.optLong("age", 0) > 300) return;
        String text = m.getString("text");
        for (Listener l : LISTENERS) l.onMessage(text);
    }

    /** The page's address (no trailing slash) and the TV's token, or null before pairing; for FamilyUpdate. */
    static String[] pairing(Context ctx) {
        SharedPreferences p = prefs(ctx);
        String url = p.getString(URL_KEY, null), token = p.getString(TOKEN, null);
        return url == null || token == null ? null : new String[]{url.replaceAll("/+$", ""), token};
    }

    /** True once the TV has the server's address and token. */
    static boolean paired(Context ctx) {
        SharedPreferences p = prefs(ctx);
        return p.getString(URL_KEY, null) != null && p.getString(TOKEN, null) != null;
    }

    /** A PIN screen is open (asked false), or the child pressed Ask a parent (asked true, which pings the parent).
     *  Blocking: call it off the main thread. The HTTP code, or -1. */
    static int ask(Context ctx, String id, String pkg, String label, boolean asked, String reason) {
        SharedPreferences p = prefs(ctx);
        try {
            return call(p.getString(URL_KEY, "") + "/tv/ask", "PUT", p.getString(TOKEN, ""),
                    new JSONObject().put("id", id).put("pkg", pkg).put("label", label).put("asked", asked)
                            .put("reason", reason == null ? JSONObject.NULL : reason)
                            .put("who", who(ctx))).code;
        } catch (Exception e) {
            Log.w(TAG, "ask failed: " + e);
            return -1;
        }
    }

    /** The name of whoever is watching, or JSON null when nobody picked. */
    static Object who(Context ctx) {
        FamilyStore s = new FamilyStore(ctx);
        String n = s.profileName(s.activeProfile());
        return n == null ? JSONObject.NULL : n;
    }

    /** The PIN screen closed: the page stops offering Allow. Blocking. */
    static void cancelAsk(Context ctx, String id) {
        SharedPreferences p = prefs(ctx);
        try {
            call(p.getString(URL_KEY, "") + "/tv/ask?id=" + id, "DELETE", p.getString(TOKEN, ""), null);
        } catch (Exception e) {
            Log.w(TAG, "cancel failed: " + e);
        }
    }

    /** pending, allowed, denied, used or expired; null if the server can't be reached. Blocking. */
    /** The page's answer: {"state": pending|allowed|denied|used|expired, "minutes": n for a timed Allow}; null
     *  when the server can't be reached. */
    static JSONObject askState(Context ctx, String id) {
        SharedPreferences p = prefs(ctx);
        try {
            Reply r = call(p.getString(URL_KEY, "") + "/tv/ask?id=" + id, "GET", p.getString(TOKEN, ""), null);
            return r.code == 200 ? new JSONObject(r.body) : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** companion.json from adb: {"url": "https://...", "token": "..."}; read once, then deleted. */
    private static void importPairing(Context ctx) {
        File dir = Config.dir(ctx);
        File f = dir == null ? null : new File(dir, "companion.json");
        if (f == null || !f.isFile()) return;
        try (InputStream in = new FileInputStream(f)) {
            JSONObject j = new JSONObject(new String(readAll(in), StandardCharsets.UTF_8));
            String url = j.getString("url").replaceAll("/+$", ""), token = j.getString("token");
            if (!url.startsWith("https://") && !url.startsWith("http://")) throw new IllegalArgumentException("url");
            // A new pairing starts from the TV's settings: the next sync pushes them, so a blank or stale server
            // document never overwrites what the parent set on the TV, and the page shows the real locks.
            prefs(ctx).edit().putString(URL_KEY, url).putString(TOKEN, token).putLong(REV, -1)
                    .putBoolean(DIRTY, true).putLong(REPORTED, 0).putLong(MESSAGE, 0).apply();
            Log.i(TAG, "paired with " + url);
        } catch (Exception e) {
            Log.w(TAG, "companion.json unreadable: " + e);
        }
        if (!f.delete()) Log.w(TAG, "can't delete companion.json");
    }

    /** The TV's settings as the server's document. */
    static JSONObject local(Context ctx) throws Exception {
        FamilyStore store = FamilyStore.of(ctx, null);
        JSONObject s = new JSONObject();
        s.put("window_on", store.windowOn());
        LocalDate skip = store.windowSkip();
        s.put("window_skip", skip == null ? JSONObject.NULL : skip.toString());
        s.put("window_start", store.windowStart().toString());
        s.put("window_end", store.windowEnd().toString());
        s.put("relock_minutes", store.relockMinutes());
        Set<String> apps = leanbackPackages(ctx);
        rulesOut(store, apps, s);
        String look = FamilyLooks.current(ctx);
        s.put("look", look == null ? JSONObject.NULL : look);
        long bonus = store.bonusUntil();
        s.put("bonus_until", bonus > System.currentTimeMillis()
                ? java.time.Instant.ofEpochMilli(bonus).toString() : JSONObject.NULL);
        s.put("locked", store.lockedNow());
        s.put("volume_max", store.volumeBase() > 0 ? store.volumeBase() : JSONObject.NULL);
        try { s.put("volume_steps", new JSONArray(store.volumeStepsJson())); } catch (org.json.JSONException e) { s.put("volume_steps", new JSONArray()); }
        long sleep = store.sleepAt();
        s.put("sleep_at", sleep > System.currentTimeMillis()
                ? java.time.Instant.ofEpochMilli(sleep).toString() : JSONObject.NULL);
        JSONObject tiles = new JSONObject();
        Map<String, String> inputs = store.inputs();
        Set<String> lockedInputs = store.lockedInputs();
        for (String[] t : FamilyTileActivity.INPUT_TILES) {
            String in = inputs.get(t[0]);
            tiles.put(t[0], new JSONObject().put("input", in == null ? JSONObject.NULL : in)
                    .put("pin", lockedInputs.contains(t[0])));
        }
        s.put("inputs", tiles);
        s.put("bed_on", store.bedOn());
        s.put("bed_dim", store.bedDim());
        s.put("bed_off", store.bedOff());
        s.put("restart_weekly", store.restartWeekly());
        s.put("restart_nightly", store.restartNightly());
        s.put("backgrounds", new JSONArray(store.backgrounds()));
        s.put("background_source", store.backgroundsMine() ? "mine" : "look");
        s.put("background_minutes", store.backgroundsMinutes());
        LocalDate bedSkip = store.bedSkip();
        s.put("bed_skip", bedSkip == null ? JSONObject.NULL : bedSkip.toString());
        s.put("window_weekend", hours(store.windowWeekendStart(), store.windowWeekendEnd()));
        JSONArray profiles = new JSONArray();
        for (Map.Entry<String, String> e : store.profiles().entrySet()) {
            FamilyStore ps = FamilyStore.of(ctx, e.getKey());
            String av = store.avatarChosen(e.getKey());
            JSONObject p = new JSONObject().put("id", e.getKey()).put("name", e.getValue())
                    .put("avatar", av == null ? JSONObject.NULL : av);
            rulesOut(ps, apps, p);
            JSONObject pins = new JSONObject();
            Set<String> locked = ps.lockedInputs();
            for (String[] t : FamilyTileActivity.INPUT_TILES) pins.put(t[0], locked.contains(t[0]));
            p.put("pins", pins);
            profiles.put(p);
        }
        s.put("profiles", profiles);
        return s;
    }

    /** The rules a child's profile has its own copy of, from one store (a profile's, or the household's). */
    private static void rulesOut(FamilyStore store, Set<String> apps, JSONObject s) throws Exception {
        JSONObject access = new JSONObject();
        Set<String> always = store.alwaysOpen();
        for (String pkg : apps) {
            if (!always.contains(pkg)) access.put(pkg, ACCESS[store.access(pkg)]);
        }
        s.put("access", access);
        JSONObject limits = new JSONObject();
        for (Map.Entry<String, Integer> e : store.limits().entrySet()) limits.put(e.getKey(), e.getValue());
        s.put("limits", limits);
        s.put("bed_start", store.bedStart().toString());
        s.put("bed_end", store.bedEnd().toString());
        s.put("bed_weekend", hours(store.bedWeekendStart(), store.bedWeekendEnd()));
        java.time.LocalDate xd = store.extraDay();
        if (xd == null) {
            s.put("limit_extra", JSONObject.NULL);
        } else {
            JSONObject xm = new JSONObject();
            for (Map.Entry<String, Integer> e : store.extraStored().entrySet()) xm.put(e.getKey(), e.getValue());
            s.put("limit_extra", new JSONObject().put("day", xd.toString()).put("minutes", xm));
        }
    }

    /** Applies those rules to one store. A field left out keeps the store's value. */
    private static void rulesIn(FamilyStore store, JSONObject s) throws Exception {
        JSONObject access = s.optJSONObject("access");
        if (access != null) {
            Set<String> always = store.alwaysOpen();
            for (Iterator<String> it = access.keys(); it.hasNext(); ) {
                String pkg = it.next();
                int a = indexOf(access.getString(pkg));
                if (a >= 0 && !always.contains(pkg) && store.access(pkg) != a) store.setAccess(pkg, a);
            }
        }
        JSONObject limits = s.optJSONObject("limits");
        if (limits != null) {
            Map<String, Integer> want = new java.util.LinkedHashMap<>();
            for (Iterator<String> it = limits.keys(); it.hasNext(); ) {
                String pkg = it.next();
                int m = limits.optInt(pkg, 0);
                if (m > 0) want.put(pkg, m);
            }
            if (!want.equals(store.limits())) store.setLimits(want);
        }
        if (s.has("bed_start") && s.has("bed_end")) {
            LocalTime bs = LocalTime.parse(s.getString("bed_start")), be = LocalTime.parse(s.getString("bed_end"));
            if (!bs.equals(store.bedStart()) || !be.equals(store.bedEnd())) store.setBedtime(bs, be);
        }
        if (s.has("bed_weekend")) {
            LocalTime[] h = hours(s, "bed_weekend");
            if (!same(h[0], store.bedWeekendStart()) || !same(h[1], store.bedWeekendEnd())) {
                store.setBedWeekend(h[0], h[1]);
            }
        }
        if (s.has("limit_extra")) {
            JSONObject x = s.optJSONObject("limit_extra");
            java.time.LocalDate day = x == null ? null : LocalDate.parse(x.getString("day"));
            Map<String, Integer> want = new java.util.LinkedHashMap<>();
            JSONObject xm = x == null ? null : x.optJSONObject("minutes");
            if (xm != null) {
                for (Iterator<String> it = xm.keys(); it.hasNext(); ) {
                    String pkg = it.next();
                    int m = xm.optInt(pkg, 0);
                    if (m > 0) want.put(pkg, m);
                }
            }
            if (want.isEmpty()) day = null;
            boolean same = day == null ? store.extraDay() == null
                    : day.equals(store.extraDay()) && want.equals(store.extraStored());
            if (!same) store.setExtra(day, want);
        }
    }

    /** The page's list of children: adds, renames and removes profiles to match, then applies each one's rules. */
    private static void profilesIn(Context ctx, FamilyStore store, JSONArray list) throws Exception {
        Map<String, String> have = store.profiles();
        Set<String> keep = new HashSet<>();
        for (int i = 0; i < list.length(); i++) {
            JSONObject p = list.optJSONObject(i);
            if (p == null) continue;
            String id = p.optString("id"), name = p.optString("name");
            if (!have.containsKey(id)) {
                if (store.addProfile(id, name) == null) continue;
            } else {
                store.renameProfile(id, name);
            }
            keep.add(id);
            if (p.has("avatar")) store.setAvatar(id, p.isNull("avatar") ? null : p.optString("avatar"));
            FamilyStore ps = FamilyStore.of(ctx, id);
            rulesIn(ps, p);
            JSONObject pins = p.optJSONObject("pins");
            if (pins != null) {
                for (String[] t : FamilyTileActivity.INPUT_TILES) {
                    if (!pins.has(t[0])) continue;
                    boolean pin = pins.optBoolean(t[0], false);
                    if (pin != ps.lockedInputs().contains(t[0])) ps.setInputLocked(t[0], pin);
                }
            }
        }
        for (String id : have.keySet()) if (!keep.contains(id)) store.removeProfile(id);
    }

    private static final String[] ACCESS = {"pin", "free", "open"};

    /** {"start", "end"} for a pair of hours, or JSON null for none. */
    private static Object hours(LocalTime start, LocalTime end) throws Exception {
        return start == null || end == null ? JSONObject.NULL
                : new JSONObject().put("start", start.toString()).put("end", end.toString());
    }

    /** The pair in a {"start", "end"} object, or {null, null} for JSON null. */
    private static LocalTime[] hours(JSONObject s, String key) {
        JSONObject h = s.optJSONObject(key);
        if (h == null) return new LocalTime[]{null, null};
        return new LocalTime[]{LocalTime.parse(h.optString("start")), LocalTime.parse(h.optString("end"))};
    }

    private static boolean same(LocalTime a, LocalTime b) {
        return a == null ? b == null : a.equals(b);
    }

    /** Applies the server's document. A field it leaves out keeps the TV's value. */
    static void apply(Context ctx, JSONObject s) throws Exception {
        FamilyStore store = FamilyStore.of(ctx, null);
        applying = true;
        try {
            if (s.has("window_on")) store.setWindowOn(s.getBoolean("window_on"));
            if (s.has("window_skip")) {
                store.setWindowSkip(s.isNull("window_skip") ? null : LocalDate.parse(s.getString("window_skip")));
            }
            if (s.has("window_start") && s.has("window_end")) {
                store.setWindow(LocalTime.parse(s.getString("window_start")), LocalTime.parse(s.getString("window_end")));
            }
            if (s.has("relock_minutes")) store.setRelockMinutes(s.getInt("relock_minutes"));
            rulesIn(store, s);
            if (s.has("bonus_until")) {
                long bonus = s.isNull("bonus_until") ? 0
                        : java.time.Instant.parse(s.getString("bonus_until")).toEpochMilli();
                if (bonus != store.bonusUntil()) store.setBonusUntil(bonus);
            }
            if (s.has("locked") && s.getBoolean("locked") != store.lockedNow()) store.setLockedNow(s.getBoolean("locked"));
            if (s.has("volume_max")) {
                int vm = s.isNull("volume_max") ? 0 : s.getInt("volume_max");
                if (vm != store.volumeBase()) store.setVolumeMax(vm);
            }
            if (s.has("volume_steps")) {
                JSONArray vs = s.optJSONArray("volume_steps");
                String json = vs == null ? "[]" : vs.toString();
                if (!json.equals(store.volumeStepsJson())) store.setVolumeStepsJson(json);
            }
            if (s.has("sleep_at")) {
                long at = s.isNull("sleep_at") ? 0 : java.time.Instant.parse(s.getString("sleep_at")).toEpochMilli();
                if (at != store.sleepAt()) store.setSleepAt(at);
            }
            JSONObject tiles = s.optJSONObject("inputs");
            if (tiles != null) {
                for (String[] t : FamilyTileActivity.INPUT_TILES) {
                    JSONObject tile = tiles.optJSONObject(t[0]);
                    if (tile == null) continue;
                    String in = tile.isNull("input") ? null : tile.optString("input", null);
                    String now = store.inputs().get(t[0]);
                    if (in == null ? now != null : !in.equals(now)) store.setInput(t[0], in);
                    boolean pin = tile.optBoolean("pin", false);
                    if (pin != store.lockedInputs().contains(t[0])) store.setInputLocked(t[0], pin);
                }
            }
            if (s.has("bed_on") && s.getBoolean("bed_on") != store.bedOn()) store.setBedOn(s.getBoolean("bed_on"));
            if (s.has("bed_dim") && s.getBoolean("bed_dim") != store.bedDim()) store.setBedDim(s.getBoolean("bed_dim"));
            if (s.has("bed_off") && s.optInt("bed_off", 0) != store.bedOff()) store.setBedOff(s.optInt("bed_off", 0));
            if (s.has("restart_weekly") && s.getBoolean("restart_weekly") != store.restartWeekly()) store.setRestartWeekly(s.getBoolean("restart_weekly"));
            if (s.has("restart_nightly") && s.getBoolean("restart_nightly") != store.restartNightly()) store.setRestartNightly(s.getBoolean("restart_nightly"));
            if (s.has("backgrounds")) {
                JSONArray a = s.getJSONArray("backgrounds");
                java.util.List<String> ids = new java.util.ArrayList<>();
                for (int i = 0; i < a.length(); i++) ids.add(a.getString(i));
                boolean mine = "mine".equals(s.optString("background_source", "look"));
                int minutes = s.optInt("background_minutes", 15);
                if (!ids.equals(store.backgrounds()) || mine != store.backgroundsMine() || minutes != store.backgroundsMinutes()) {
                    store.setBackgrounds(ids, mine, minutes);
                    FamilyBackgrounds.rebuildHome(ctx);
                }
            }
            if (s.has("bed_skip")) {
                LocalDate bk = s.isNull("bed_skip") ? null : LocalDate.parse(s.getString("bed_skip"));
                if (bk == null ? store.bedSkip() != null : !bk.equals(store.bedSkip())) store.setBedSkip(bk);
            }
            if (s.has("window_weekend")) {
                LocalTime[] h = hours(s, "window_weekend");
                if (!same(h[0], store.windowWeekendStart()) || !same(h[1], store.windowWeekendEnd())) {
                    store.setWindowWeekend(h[0], h[1]);
                }
            }
            JSONArray profiles = s.optJSONArray("profiles");
            if (profiles != null) profilesIn(ctx, store, profiles);
            String look = s.isNull("look") ? null : s.optString("look", null);
            if (look != null && !look.equals(FamilyLooks.current(ctx)) && FamilyLooks.names(ctx).contains(look)) {
                FamilyLooks.apply(ctx, look);
            }
        } finally {
            applying = false;
        }
    }

    private static int indexOf(String access) {
        for (int i = 0; i < ACCESS.length; i++) if (ACCESS[i].equals(access)) return i;
        return -1;
    }

    /** What the page needs to list: the apps by name, which never need the PIN, and the built-in themes. */
    private static JSONObject report(Context ctx) throws Exception {
        PackageManager pm = ctx.getPackageManager();
        Set<String> always = FamilyStore.of(ctx, null).alwaysOpen();
        JSONArray apps = new JSONArray();
        Set<String> seen = new HashSet<>();
        for (ResolveInfo ri : pm.queryIntentActivities(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER), 0)) {
            String pkg = ri.activityInfo.packageName;
            if (pkg.equals(ctx.getPackageName()) || !seen.add(pkg)) continue;
            apps.put(new JSONObject().put("pkg", pkg).put("label", String.valueOf(ri.loadLabel(pm)))
                    .put("always", always.contains(pkg)));
        }
        JSONArray inputs = new JSONArray();
        inputs.put(new JSONObject().put("key", "live").put("label", "Live TV (antenna)"));
        for (String key : FamilyStore.of(ctx, null).inputs().keySet()) {
            inputs.put(new JSONObject().put("key", key).put("label", FamilyTileActivity.label(ctx, key)));
        }
        // The TV's own panels the remote's Menu and Input keys open, where the set has them (TCL); the server
        // sends the plain key otherwise.
        JSONArray panels = new JSONArray();
        if (hasService(pm, FamilyGuardService.menuPanel())) panels.put("menu");
        if (hasService(pm, FamilyGuardService.inputPanel())) panels.put("sources");
        // The TV's own inputs, so the page can point a tile at one.
        JSONArray tvInputs = new JSONArray();
        for (String[] in : FamilyTileActivity.tvInputs(ctx)) {
            tvInputs.put(new JSONObject().put("id", in[0]).put("label", in[1]));
        }
        return new JSONObject().put("apps", apps).put("looks", new JSONArray(FamilyLooks.names(ctx)))
                .put("inputs", inputs).put("panels", panels).put("tv_inputs", tvInputs).put("tiles", tiles(ctx));
    }

    /** All four input tile slots by name, shown or not. */
    private static JSONArray tiles(Context ctx) throws Exception {
        JSONArray out = new JSONArray();
        for (String[] t : FamilyTileActivity.INPUT_TILES) {
            out.put(new JSONObject().put("key", t[0]).put("label", FamilyTileActivity.label(ctx, t[0])));
        }
        return out;
    }

    private static boolean hasService(PackageManager pm, Intent i) {
        return pm.resolveService(i, 0) != null;
    }

    private static Set<String> leanbackPackages(Context ctx) {
        Set<String> out = new HashSet<>();
        for (ResolveInfo ri : ctx.getPackageManager().queryIntentActivities(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER), 0)) {
            if (!ri.activityInfo.packageName.equals(ctx.getPackageName())) out.add(ri.activityInfo.packageName);
        }
        return out;
    }

    private static final class Reply {
        final int code;
        final String body;

        Reply(int code, String body) {
            this.code = code;
            this.body = body;
        }
    }

    private static Reply call(String url, String method, String token, JSONObject body) throws Exception {
        return call(url, method, token, body, 10_000);
    }

    private static Reply call(String url, String method, String token, JSONObject body, int readMs)
            throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(10_000);
            c.setReadTimeout(readMs);
            c.setRequestMethod(method);
            c.setRequestProperty("Authorization", "Bearer " + token);
            if (body != null) {
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                try (OutputStream out = c.getOutputStream()) {
                    out.write(bytes);
                }
            }
            int code = c.getResponseCode();
            String text = "";
            if (code == 200) {
                try (InputStream in = c.getInputStream()) {
                    text = new String(readAll(in), StandardCharsets.UTF_8);
                }
            } else if (code != 204) {
                Log.w(TAG, method + " " + url.replaceAll("\\?.*", "") + " answered " + code);
            }
            return new Reply(code, text);
        } finally {
            c.disconnect();
        }
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static byte[] readAll(InputStream in) throws java.io.IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16 * 1024];
        for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
        return out.toByteArray();
    }
}
