package com.gathin.tvhome;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;

import java.time.ZonedDateTime;
import java.util.HashMap;
import java.util.Map;

/**
 * family: the one place that answers "does this need the PIN right now?" and remembers PIN unlocks.
 *
 * An unlock is for one package and one visit: it is granted when the PIN is entered and taken away when that
 * package leaves the foreground for Home or another app (the gatekeeper and Home's onResume end it). A standby
 * keeps it for up to the relock time. Unlocks live in memory, so a reboot locks everything again, which is the safe
 * direction. A parent's Allow for a while is also saved with the boot it was given in (restoreTimed), so a launcher
 * update or a restart of this process doesn't end it early, but a reboot still does.
 */
final class FamilyGate {
    private static final Map<String, Long> unlocked = new HashMap<>();
    /** Unlocks a parent allowed from the page for a while: when each ends, even mid-visit. */
    private static final Map<String, Long> until = new HashMap<>();
    /** When the screen last went off while something was unlocked; 0 while it is on. */
    private static long screenOffAt;

    private FamilyGate() { }

    static boolean needsPin(Context ctx, String pkg) {
        if (pkg == null) return false;
        if (isUnlocked(ctx, pkg)) return false;
        return new FamilyStore(ctx).policy().needsPin(pkg, ZonedDateTime.now());
    }

    /** For a tile's lock badge: locked unless always open or inside the free window. Unlocks don't count. */
    static boolean showsLock(Context ctx, String pkg) {
        return new FamilyStore(ctx).policy().needsPin(pkg, ZonedDateTime.now());
    }

    static synchronized void grant(String pkg) {
        // A PIN or a handoff on top of an Allow for a while keeps its time: a handoff back to the allowed app
        // turned "1 hour" into one visit (found on the emulator, 2026-12-15).
        boolean timed = timedNow(pkg);
        unlocked.put(pkg, System.currentTimeMillis());
        if (!timed) until.remove(pkg);
    }

    /** An unlock that also ends after ms (the gatekeeper's next tick covers the app again). */
    static synchronized void grantFor(String pkg, long ms) {
        unlocked.put(pkg, System.currentTimeMillis());
        until.put(pkg, System.currentTimeMillis() + ms);
        saveTimed();
    }

    /** An unlock granted by the PIN (or a handoff) less than ms ago. */
    static synchronized boolean grantedWithin(String pkg, long ms) {
        Long at = unlocked.get(pkg);
        return at != null && System.currentTimeMillis() - at < ms;
    }

    static synchronized void revoke(String pkg) {
        unlocked.remove(pkg);
        if (until.remove(pkg) != null) saveTimed();
    }

    static synchronized void revokeAll() {
        unlocked.clear();
        until.clear();
        lastEnded = null;
        saveTimed();
    }

    /** How long another app may be in front before the visit it interrupted is really over. */
    static final long BLIP_MS = 2_000;
    /** The visit another app just interrupted, and its unlock, kept BLIP_MS in case that app was only a blip. */
    private static String lastEnded;
    private static long lastEndedAt, lastEndedGrant;

    /**
     * Another app (or Google's home) came to the front of pkg's visit. A parent's Allow for a while lasts its time
     * whatever comes to the front: "1 hour" ended when a second app flashed up for half a second (one streaming
     * app over another, then two PIN screens, 2026-12-15). Any other unlock ends, but resumeVisit gives it back if
     * pkg returns within BLIP_MS.
     */
    static synchronized void endVisit(String pkg) {
        if (pkg == null || timedNow(pkg)) return;
        Long at = unlocked.remove(pkg);
        until.remove(pkg);
        // The blip's own visit ends too when the first app comes back; with no unlock it leaves the first one's.
        if (at == null) return;
        lastEnded = pkg;
        lastEndedGrant = at;
        lastEndedAt = android.os.SystemClock.uptimeMillis();
    }

    /** pkg is in front again: its unlock is back if another app only flashed up in between. */
    static synchronized boolean resumeVisit(String pkg) {
        if (pkg == null || !pkg.equals(lastEnded)) return false;
        boolean blip = android.os.SystemClock.uptimeMillis() - lastEndedAt < BLIP_MS;
        lastEnded = null;
        if (blip) unlocked.put(pkg, lastEndedGrant);
        return blip;
    }

    private static boolean timedNow(String pkg) {
        Long end = until.get(pkg);
        return end != null && end > System.currentTimeMillis() && unlocked.containsKey(pkg);
    }

    private static android.content.SharedPreferences saved;
    private static final String TIMED = "timed", BOOT = "boot";

    /** The boot this is: an Allow saved in another boot is gone, as a reboot ends every unlock. */
    private static int bootCount(Context ctx) {
        return android.provider.Settings.Global.getInt(ctx.getContentResolver(),
                android.provider.Settings.Global.BOOT_COUNT, -1);
    }

    /** At the gatekeeper's start: the Allows for a while given in this boot that haven't ended. */
    static synchronized void restoreTimed(Context ctx) {
        saved = ctx.getApplicationContext().getSharedPreferences("family_gate", Context.MODE_PRIVATE);
        int boot = bootCount(ctx);
        if (boot < 0 || saved.getInt(BOOT, -2) != boot) {
            saved.edit().putInt(BOOT, boot).remove(TIMED).apply();
            return;
        }
        long now = System.currentTimeMillis();
        try {
            org.json.JSONObject j = new org.json.JSONObject(saved.getString(TIMED, "{}"));
            for (java.util.Iterator<String> it = j.keys(); it.hasNext(); ) {
                String pkg = it.next();
                long end = j.getLong(pkg);
                if (end > now) {
                    unlocked.put(pkg, now);
                    until.put(pkg, end);
                }
            }
        } catch (org.json.JSONException e) {
            saved.edit().remove(TIMED).apply();
        }
    }

    private static void saveTimed() {
        if (saved == null) return;
        org.json.JSONObject j = new org.json.JSONObject();
        long now = System.currentTimeMillis();
        try {
            for (Map.Entry<String, Long> e : until.entrySet()) {
                if (e.getValue() > now && unlocked.containsKey(e.getKey())) j.put(e.getKey(), (long) e.getValue());
            }
        } catch (org.json.JSONException ignored) {
            // a package name and a number always fit
        }
        saved.edit().putString(TIMED, j.toString()).apply();
    }

    /** Home is in front: every unlock ends, and so does the parent session. */
    static void backHome() {
        backHome(false);
    }

    /**
     * Home is in front. keepSettings: except the Settings unlock, because Home only surfaced under one of TCL's
     * Settings panels (FamilyGuardService.settingsOnScreen): TCL's Settings draws its menus as panels over whatever
     * is behind and closes its own screen, so Home comes back mid-visit. Ending that unlock put the PIN screen back
     * after a right PIN, then under the Sound panel (2026-12-12). The gatekeeper ends it once no Settings window is
     * left (FamilyGuardService.endSettingsVisit).
     */
    static synchronized void backHome(boolean keepSettings) {
        Long at = unlocked.get(FamilyGuardService.TV_SETTINGS);
        // An Allow for a while from the page lasts its time, Home or not: "1 hour" read as a visit, which a
        // panel over Home or a trip Home ended at once (2026-12-12). Bedtime and a long standby still end it.
        Map<String, Long> timed = new HashMap<>();
        long now = System.currentTimeMillis();
        for (Map.Entry<String, Long> e : until.entrySet()) {
            if (e.getValue() > now && unlocked.containsKey(e.getKey())) timed.put(e.getKey(), e.getValue());
        }
        Map<String, Long> grantedAt = new HashMap<>(unlocked);
        revokeAll();
        for (Map.Entry<String, Long> e : timed.entrySet()) {
            unlocked.put(e.getKey(), grantedAt.get(e.getKey()));
            until.put(e.getKey(), e.getValue());
        }
        saveTimed();
        if (keepSettings && at != null) unlocked.put(FamilyGuardService.TV_SETTINGS, at);
        FamilyParentActivity.closeSession();
    }

    /** An Allow from the page for a while that hasn't ended. */
    static synchronized boolean timed(String pkg) {
        Long end = until.get(pkg);
        return end != null && end > System.currentTimeMillis() && unlocked.containsKey(pkg);
    }

    /** Android's installer while it shows this launcher's own update, and until when: Home ending every unlock
     *  (backHome) mustn't end this, as the installer opens through a trampoline that briefly brings Home back. */
    private static final java.util.Map<String, Long> installerPass = new java.util.HashMap<>();

    static synchronized void passInstaller(String pkg, long ms) {
        installerPass.put(pkg, System.currentTimeMillis() + ms);
    }

    static synchronized boolean isUnlocked(Context ctx, String pkg) {
        Long pass = installerPass.get(pkg);
        if (pass != null) {
            if (System.currentTimeMillis() < pass) return true;
            installerPass.remove(pkg);
        }
        expireAfterStandby(ctx);
        Long end = until.get(pkg);
        if (end != null && System.currentTimeMillis() >= end) revoke(pkg);
        return unlocked.containsKey(pkg);
    }

    static synchronized void screenOff() {
        screenOffAt = System.currentTimeMillis();
    }

    /** Screen back on: an unlock survives a standby shorter than the relock time. True when the standby was as
     *  long as that, so the gatekeeper also forgets who was watching. */
    static synchronized boolean screenOn(Context ctx) {
        boolean longStandby = screenOffAt != 0
                && System.currentTimeMillis() - screenOffAt >= new FamilyStore(ctx).relockMinutes() * 60_000L;
        expireAfterStandby(ctx);
        screenOffAt = 0;
        return longStandby;
    }

    private static void expireAfterStandby(Context ctx) {
        if (screenOffAt == 0) return;
        long limit = new FamilyStore(ctx).relockMinutes() * 60_000L;
        if (System.currentTimeMillis() - screenOffAt >= limit) revokeAll();
    }

    /**
     * Starts the intent if the package is open; otherwise shows the PIN pad, which grants the package and starts
     * the intent when the PIN is right. Returns true when the PIN pad took over.
     */
    static boolean launch(Context ctx, String pkg, Intent intent) {
        if (!needsPin(ctx, pkg)) return false;
        ctx.startActivity(FamilyPinActivity.forLaunch(ctx, pkg, intent));
        return true;
    }

    static String pkgOf(Intent intent) {
        if (intent == null) return null;
        ComponentName c = intent.getComponent();
        if (c != null) return c.getPackageName();
        return intent.getPackage();
    }
}
