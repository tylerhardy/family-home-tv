package com.gathin.tvhome;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.AssetManager;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * family: the theme switcher. The looks are upstream themes built into the app (assets/family_looks, filled by
 * family/tools/sync-looks.sh from family/looks.txt). Applying one writes the theme files tools/theme.sh would push:
 * the family base config with the look's keys over it, minus the keys that carry the family setup, plus the look's
 * wallpapers. Home rebuilds on its next resume.
 */
final class FamilyLooks {
    private static final String TAG = "FamilyLooks";
    private static final String ASSETS = "family_looks", PREFS = "family", CURRENT = "look", STAMP = "look_stamp";

    /** Keys a look may not change: the tiles and their order, the remote and Live TV setup, the menus. The layout
     *  (dock, columns, rows) is the look's, as upstream's themes are made for it (owner, 2026-12-03). */
    static final Set<String> FAMILY_KEYS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "dock_apps", "hidden_apps",
            "app_labels", "app_banners", "live_tv_package", "launch_actions", "app_keys", "input_key_keycodes",
            "settings_key_keycodes", "settings_key_panel", "key_filter", "consume_volume_keys",
            "volume_pauses_filter", "gamepad_passthrough", "restore_key_services", "stock_home_redirect",
            // the app library stays on in every look (Cinematic turns it off); the owner wants it
            "app_library", "module_cards", "always_show_names")));

    private FamilyLooks() {}

    /** True when a look's key is taken; false when the family base keeps its own value. */
    static boolean lookMaySet(String key) { return !FAMILY_KEYS.contains(key); }

    /** The looks built into the app, default first. */
    static List<String> names(Context ctx) {
        List<String> out = new ArrayList<>();
        try (InputStream in = ctx.getAssets().open(ASSETS + "/index.txt")) {
            for (String line : new String(readAll(in), StandardCharsets.UTF_8).split("\n")) {
                if (!line.trim().isEmpty()) out.add(line.trim());
            }
        } catch (IOException e) {
            Log.w(TAG, "no looks built in", e);
        }
        return out;
    }

    /** "ambient-glass" reads "Ambient glass". */
    static String label(String name) {
        String s = name.replace('-', ' ').replace('_', ' ');
        return s.isEmpty() ? s : s.substring(0, 1).toUpperCase(Locale.US) + s.substring(1);
    }

    /** The look last applied, or null if none has been. */
    static String current(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(CURRENT, null);
    }

    /**
     * At start: the default look on a TV that never had one, or the current look again when an update changed
     * the built-in base or that look, so a new build shows on Home without a trip to Parent > Theme.
     */
    static void refresh(Context ctx) {
        List<String> names = names(ctx);
        if (names.isEmpty()) return;
        String look = current(ctx);
        if (look == null || !names.contains(look)) look = names.get(0);
        else if (stamp(ctx, look).equals(appliedStamp(ctx))) return;
        String name = look;
        new Thread(() -> apply(ctx, name), "family-look").start();
    }

    /** The built-in base and look, as a short fingerprint of their config files. */
    private static String stamp(Context ctx, String name) {
        try {
            AssetManager a = ctx.getAssets();
            String s = asset(a, ASSETS + "/base.json") + "\n" + asset(a, ASSETS + "/" + name + "/config.json");
            return Integer.toHexString(s.hashCode());
        } catch (IOException e) {
            return "";
        }
    }

    private static String appliedStamp(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(STAMP, "");
    }

    /** Writes the look into the theme directory and asks Home to rebuild. False if anything failed. */
    static synchronized boolean apply(Context ctx, String name) {
        Context app = ctx.getApplicationContext();
        File dir = Config.dir(app);
        if (dir == null) return false;
        AssetManager assets = app.getAssets();
        try {
            JSONObject merged = new JSONObject(asset(assets, ASSETS + "/base.json"));
            JSONObject look = new JSONObject(asset(assets, ASSETS + "/" + name + "/config.json"));
            for (Iterator<String> it = look.keys(); it.hasNext(); ) {
                String key = it.next();
                if (lookMaySet(key)) merged.put(key, look.get(key));
            }
            // Old pictures out first, so a look without a wallpaper.jpg doesn't show the last one's.
            delete(new File(dir, Config.WALLPAPER_NAME));
            File walls = new File(dir, ThemeFiles.WALLPAPERS);
            File[] old = walls.listFiles();
            if (old != null) for (File f : old) delete(f);
            String[] files = assets.list(ASSETS + "/" + name);
            if (files != null && Arrays.asList(files).contains(Config.WALLPAPER_NAME)) {
                copy(assets, ASSETS + "/" + name + "/" + Config.WALLPAPER_NAME, new File(dir, Config.WALLPAPER_NAME));
            }
            String[] pictures = assets.list(ASSETS + "/" + name + "/" + ThemeFiles.WALLPAPERS);
            if (pictures != null && pictures.length > 0) {
                if (!walls.isDirectory() && !walls.mkdirs()) throw new IOException("can't make " + walls);
                for (String p : pictures) {
                    copy(assets, ASSETS + "/" + name + "/" + ThemeFiles.WALLPAPERS + "/" + p, new File(walls, p));
                }
            }
            write(new File(dir, Config.FILE_NAME), merged.toString(2).getBytes(StandardCharsets.UTF_8));
            // A new revision token makes Config drop the on-TV layout choices made under the last theme.
            write(new File(dir, "theme_revision"),
                    UUID.randomUUID().toString().substring(0, 12).getBytes(StandardCharsets.US_ASCII));
            SharedPreferences choices = app.getSharedPreferences(Config.SETTINGS_NAME, Context.MODE_PRIVATE);
            choices.edit().putLong(Config.SETTINGS_REVISION_KEY, choices.getLong(Config.SETTINGS_REVISION_KEY, 0) + 1)
                    .apply();
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(CURRENT, name)
                    .putString(STAMP, stamp(app, name)).apply();
            FamilyCompanion.localChange(app);
            Log.i(TAG, "applied " + name);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "could not apply " + name, e);
            return false;
        }
    }

    private static String asset(AssetManager assets, String path) throws IOException {
        try (InputStream in = assets.open(path)) {
            return new String(readAll(in), StandardCharsets.UTF_8);
        }
    }

    private static void copy(AssetManager assets, String path, File to) throws IOException {
        try (InputStream in = assets.open(path)) {
            write(to, readAll(in));
        }
    }

    private static void write(File to, byte[] bytes) throws IOException {
        File tmp = new File(to.getParentFile(), to.getName() + ".tmp");
        try (OutputStream out = new FileOutputStream(tmp)) {
            out.write(bytes);
        }
        if (!tmp.renameTo(to)) throw new IOException("can't write " + to);
    }

    private static void delete(File f) {
        if (f.isFile() && !f.delete()) Log.w(TAG, "can't delete " + f);
    }

    private static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[64 * 1024];
        for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
        return out.toByteArray();
    }
}
