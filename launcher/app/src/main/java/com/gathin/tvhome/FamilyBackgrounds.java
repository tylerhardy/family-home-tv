package com.gathin.tvhome;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * family: the household's own pictures for Home, added on the companion page. The page sizes each to the screen and
 * the server keeps them; the settings list their ids, and this fetches the files into the app's own storage
 * (filesDir/family_backgrounds), apart from the look's wallpapers, so switching between the two keeps both.
 * Config shows them instead of the look's while the page says "Our pictures".
 */
final class FamilyBackgrounds {
    private static final String TAG = "FamilyBackgrounds", DIR = "family_backgrounds";
    /** Each picture the page sends is a 1920x1080 JPEG well under this; anything larger isn't one of ours. */
    private static final int MAX_BYTES = 3 * 1024 * 1024;

    private FamilyBackgrounds() { }

    static File dir(Context ctx) {
        return new File(ctx.getFilesDir(), DIR);
    }

    /** How many of the household's pictures are on the TV. */
    static int count(Context ctx) {
        String[] f = dir(ctx).list();
        return f == null ? 0 : f.length;
    }

    /** The pictures Home shows now: the household's, in the page's order, while chosen and on hand; else none. */
    static List<File> shown(Context ctx) {
        FamilyStore store = new FamilyStore(ctx);
        List<File> out = new ArrayList<>();
        if (!store.backgroundsMine()) return out;
        for (String id : store.backgrounds()) {
            File f = new File(dir(ctx), id + ".jpg");
            if (f.isFile() && f.length() > 0) out.add(f);
        }
        return out;
    }

    /**
     * Fetches the pictures the settings list and the TV lacks, and deletes the ones no longer listed. On the
     * companion's worker thread. When Home's pictures changed, asks Home to rebuild on its next resume.
     */
    static void sync(Context ctx, String base, String token) {
        FamilyStore store = new FamilyStore(ctx);
        List<String> ids = store.backgrounds();
        File dir = dir(ctx);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            Log.w(TAG, "can't make " + dir);
            return;
        }
        boolean changed = false;
        Set<String> keep = new HashSet<>();
        for (String id : ids) {
            keep.add(id + ".jpg");
            File f = new File(dir, id + ".jpg");
            if (f.isFile() && f.length() > 0) continue;
            if (fetch(base + "/tv/backgrounds/" + id + ".jpg", token, f)) changed = true;
        }
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (keep.contains(f.getName())) continue;
                if (f.delete()) changed = true;
            }
        }
        if (changed && store.backgroundsMine()) rebuildHome(ctx);
    }

    /** Home rebuilds with the new pictures on its next resume (Config re-reads them). */
    static void rebuildHome(Context ctx) {
        SharedPreferences choices = ctx.getSharedPreferences(Config.SETTINGS_NAME, Context.MODE_PRIVATE);
        choices.edit().putLong(Config.SETTINGS_REVISION_KEY, choices.getLong(Config.SETTINGS_REVISION_KEY, 0) + 1).apply();
    }

    private static boolean fetch(String url, String token, File to) {
        File tmp = new File(to.getParentFile(), to.getName() + ".tmp");
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(10_000);
            c.setReadTimeout(30_000);
            c.setRequestProperty("Authorization", "Bearer " + token);
            if (c.getResponseCode() != 200) {
                Log.w(TAG, "picture answered " + c.getResponseCode());
                return false;
            }
            int total = 0;
            byte[] buf = new byte[64 * 1024];
            try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(tmp)) {
                for (int n; (n = in.read(buf)) > 0; ) {
                    total += n;
                    if (total > MAX_BYTES) throw new java.io.IOException("too large");
                    out.write(buf, 0, n);
                }
            }
            if (!tmp.renameTo(to)) throw new java.io.IOException("can't write " + to);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "can't fetch a picture: " + e);
            if (tmp.exists() && !tmp.delete()) Log.w(TAG, "can't delete " + tmp);
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }
}
