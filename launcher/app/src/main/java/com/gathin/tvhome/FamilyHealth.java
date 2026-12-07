package com.gathin.tvhome;

import android.Manifest;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.PowerManager;
import android.provider.Settings;

import org.json.JSONArray;

import java.util.ArrayList;
import java.util.List;

/**
 * family: TV health, what keeps the rules working and whether it is on. The Parent area lists it with a Fix, and the
 * gatekeeper reports what is off to the companion app, which alerts on a change. Each check reads the system's own
 * settings, so a protection turned off in Settings, by a force stop, or by a firmware update shows here.
 *
 * Fix needs WRITE_SECURE_SETTINGS (granted once over ADB at setup): it puts the gatekeeper, the Home-button helper
 * and the media listener back on their lists. Without it, or for Home and the PIN, the Parent area says what to do.
 */
final class FamilyHealth {
    static final String GATE = "gate", HOME_KEY = "homekey", MEDIA = "media", PERMISSION = "perm", HOME = "home",
            PIN = "pin";

    /** One check: its id (as the page knows it) and whether it is on. */
    static final class Check {
        final String id;
        final boolean ok;

        Check(String id, boolean ok) {
            this.id = id;
            this.ok = ok;
        }
    }

    private FamilyHealth() {
    }

    static List<Check> checks(Context c) {
        ContentResolver cr = c.getContentResolver();
        List<Check> out = new ArrayList<>();
        String a11y = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        boolean a11yOn = Settings.Secure.getInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1;
        out.add(new Check(GATE, a11yOn && listed(a11y, new ComponentName(c, FamilyGuardService.class))));
        // The Home-button helper steps out during standby when that is opted in (GuardKeep); only judge it awake.
        PowerManager power = c.getSystemService(PowerManager.class);
        boolean awake = power == null || power.isInteractive();
        if (awake || !GuardKeep.offInStandby(c)) {
            out.add(new Check(HOME_KEY, a11yOn && listed(a11y, new ComponentName(c, HomeKeyService.class))));
        }
        out.add(new Check(MEDIA, listed(Settings.Secure.getString(cr, "enabled_notification_listeners"),
                new ComponentName(c, FamilyMediaListener.class))));
        out.add(new Check(PERMISSION, canFix(c)));
        out.add(new Check(HOME, isHome(c)));
        out.add(new Check(PIN, new FamilyStore(c).hasPin()));
        return out;
    }

    /** The ids that are off, for the page (an empty array: all on). */
    static JSONArray off(Context c) {
        JSONArray a = new JSONArray();
        for (Check k : checks(c)) if (!k.ok) a.put(k.id);
        return a;
    }

    static boolean allOk(Context c) {
        for (Check k : checks(c)) if (!k.ok) return false;
        return true;
    }

    static boolean canFix(Context c) {
        return c.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED;
    }

    /** Whether Fix can turn this check back on from the TV. */
    static boolean fixable(Context c, String id) {
        return canFix(c) && (GATE.equals(id) || HOME_KEY.equals(id) || MEDIA.equals(id));
    }

    /** Puts the gatekeeper, the Home-button helper and the media listener back on; true if anything was written. */
    static boolean fix(Context c) {
        if (!canFix(c)) return false;
        ContentResolver cr = c.getContentResolver();
        boolean wrote = false;
        try {
            String a11y = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            String with = withAdded(withAdded(a11y, new ComponentName(c, FamilyGuardService.class)),
                    new ComponentName(c, HomeKeyService.class));
            if (!with.equals(a11y == null ? "" : a11y)) {
                Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, with);
                wrote = true;
            }
            if (Settings.Secure.getInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0) != 1) {
                Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1);
                wrote = true;
            }
            String nl = Settings.Secure.getString(cr, "enabled_notification_listeners");
            String nlWith = withAdded(nl, new ComponentName(c, FamilyMediaListener.class));
            if (!nlWith.equals(nl == null ? "" : nl)) {
                Settings.Secure.putString(cr, "enabled_notification_listeners", nlWith);
                wrote = true;
            }
        } catch (RuntimeException ignored) {
            // The settings are the system's; a refusal leaves things as they were, and the list still says so.
        }
        return wrote;
    }

    private static boolean isHome(Context c) {
        ResolveInfo r = c.getPackageManager().resolveActivity(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY);
        return r != null && r.activityInfo != null && c.getPackageName().equals(r.activityInfo.packageName);
    }

    static boolean listed(String list, ComponentName name) {
        if (list == null) return false;
        for (String entry : list.split(":")) {
            if (name.equals(ComponentName.unflattenFromString(entry))) return true;
        }
        return false;
    }

    static String withAdded(String list, ComponentName name) {
        String now = list == null || list.equals("null") ? "" : list;
        if (listed(now, name)) return now;
        return now.isEmpty() ? name.flattenToShortString() : now + ":" + name.flattenToShortString();
    }
}
