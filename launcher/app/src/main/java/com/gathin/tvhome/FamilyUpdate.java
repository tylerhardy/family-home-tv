package com.gathin.tvhome;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * family: the launcher updates itself, only when a parent presses Install in the Parent area and then on Android's
 * own install prompt. Where it looks: the paired companion app (GET /tv/update, which offers whatever the household put
 * in its update folder), or, on a TV without a page, this project's public GitHub releases (family_update_repo).
 *
 * An update is refused unless its SHA-256 matches what was offered and it is signed with the same certificate as the
 * running launcher (Android would refuse a different one anyway; checking first gives a plain message instead).
 * Checking runs at most once a day on its own, and only reads: nothing is downloaded until Install.
 */
final class FamilyUpdate {
    private static final String TAG = "FamilyUpdate";
    private static final String PREFS = "family_update", OFFER = "offer", CHECKED = "checked";
    private static final long DAY_MS = 24 * 60 * 60_000L;
    /** Far more than a release's JSON or an APK ever is; a reply past this is not read any further. */
    private static final long MAX_JSON = 1 << 20, MAX_APK = 64L << 20;
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    static final String ACTION_DONE = "com.gathin.tvhome.UPDATE_DONE";

    /** A newer build on offer: version name and code, where to fetch it, its SHA-256, and whether from the page. */
    static final class Offer {
        final String name, url, sha256;
        final long code;
        final boolean page;

        Offer(String name, long code, String url, String sha256, boolean page) {
            this.name = name;
            this.code = code;
            this.url = url;
            this.sha256 = sha256;
            this.page = page;
        }

        JSONObject json() throws Exception {
            return new JSONObject().put("name", name).put("code", code).put("url", url).put("sha256", sha256)
                    .put("page", page);
        }

        static Offer of(JSONObject j) {
            return new Offer(j.optString("name"), j.optLong("code"), j.optString("url"), j.optString("sha256"),
                    j.optBoolean("page"));
        }
    }

    private FamilyUpdate() {
    }

    /** The version code a release tag gives (release.yml's rule), or -1 for a tag that isn't vMAJOR.MINOR.PATCH. */
    static long codeOf(String tag) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("v?(\\d+)\\.(\\d+)\\.(\\d+)").matcher(tag == null ? "" : tag);
        if (!m.matches()) return -1;
        long a = Long.parseLong(m.group(1)), b = Long.parseLong(m.group(2)), c = Long.parseLong(m.group(3));
        if (b > 99 || c > 99) return -1;
        return 100000 + a * 10000 + b * 100 + c;
    }

    /** The offer last found, if it is still newer than what is installed. */
    static Offer offer(Context ctx) {
        try {
            String s = prefs(ctx).getString(OFFER, null);
            if (s == null) return null;
            Offer o = Offer.of(new JSONObject(s));
            return o.code > installedCode(ctx) ? o : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** Looks for an update off the main thread: once a day from a paired TV's own page, and from GitHub only when a
     *  parent asks (now), so an unpaired launcher reaches the network only then; done (on the main thread) gets the
     *  offer, or null when there is none, or the error text. */
    static void check(Context ctx, boolean now, Consumer<Object> done) {
        Context app = ctx.getApplicationContext();
        SharedPreferences p = prefs(app);
        boolean due = System.currentTimeMillis() - p.getLong(CHECKED, 0) >= DAY_MS;
        if (!now && (!due || FamilyCompanion.pairing(app) == null)) {
            if (done != null) done.accept(offer(app));
            return;
        }
        WORKER.execute(() -> {
            Object result;
            try {
                Offer o = find(app);
                p.edit().putLong(CHECKED, System.currentTimeMillis())
                        .putString(OFFER, o == null ? null : o.json().toString()).apply();
                result = o != null && o.code > installedCode(app) ? o : null;
            } catch (Exception e) {
                Log.w(TAG, "check: " + e);
                result = app.getString(R.string.family_update_check_failed);
            }
            Object r = result;
            if (done != null) new Handler(Looper.getMainLooper()).post(() -> done.accept(r));
        });
    }

    private static Offer find(Context ctx) throws Exception {
        String[] page = FamilyCompanion.pairing(ctx);
        if (page != null) {
            HttpURLConnection c = open(page[0] + "/tv/update", page[1]);
            try {
                int code = c.getResponseCode();
                if (code == 204 || code == 404) return null;   // nothing offered, or a page older than updates
                if (code != 200) throw new java.io.IOException("page answered " + code);
                JSONObject j = new JSONObject(read(c.getInputStream(), MAX_JSON));
                return new Offer(j.getString("name"), j.getLong("code"), page[0] + "/tv/update.apk",
                        j.getString("sha256"), true);
            } finally {
                c.disconnect();
            }
        }
        String repo = ctx.getString(R.string.family_update_repo);
        if (repo.isEmpty()) return null;
        JSONObject rel = new JSONObject(get("https://api.github.com/repos/" + repo + "/releases/latest"));
        String tag = rel.getString("tag_name");
        long code = codeOf(tag);
        if (code < 0) return null;
        String apkName = "family-home-tv-" + tag + ".apk", apkUrl = null, sumsUrl = null;
        JSONArray assets = rel.getJSONArray("assets");
        for (int i = 0; i < assets.length(); i++) {
            JSONObject a = assets.getJSONObject(i);
            if (apkName.equals(a.optString("name"))) apkUrl = a.optString("browser_download_url");
            if ("SHA256SUMS".equals(a.optString("name"))) sumsUrl = a.optString("browser_download_url");
        }
        if (apkUrl == null || sumsUrl == null) return null;
        String sha = null;
        for (String line : get(sumsUrl).split("\n")) {
            String[] f = line.trim().split("\\s+\\*?");
            if (f.length == 2 && f[1].equals(apkName)) sha = f[0].toLowerCase(java.util.Locale.US);
        }
        return sha == null ? null : new Offer(tag.replaceFirst("^v", ""), code, apkUrl, sha, false);
    }

    /** Asks the source again (the offer saved by the daily check may be stale), downloads what it offers, checks it,
     *  and hands it to Android's installer, which asks before installing. done gets null once the prompt is up, or
     *  the error text; on the main thread. */
    static void install(Context ctx, Consumer<String> done) {
        Context app = ctx.getApplicationContext();
        WORKER.execute(() -> {
            String err = null;
            File f = new File(app.getCacheDir(), "update.apk");
            try {
                Offer o = find(app);
                prefs(app).edit().putLong(CHECKED, System.currentTimeMillis())
                        .putString(OFFER, o == null ? null : o.json().toString()).apply();
                if (o == null || o.code <= installedCode(app)) {
                    new Handler(Looper.getMainLooper()).post(() -> done.accept(app.getString(R.string.family_update_none)));
                    return;
                }
                String[] page = o.page ? FamilyCompanion.pairing(app) : null;
                if (o.page && page == null) throw new IllegalStateException("not paired");
                HttpURLConnection c = open(o.url, page == null ? null : page[1]);
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(f)) {
                    if (c.getResponseCode() != 200) throw new java.io.IOException("download answered " + c.getResponseCode());
                    byte[] buf = new byte[64 * 1024];
                    long total = 0;
                    for (int n; (n = in.read(buf)) > 0; ) {
                        total += n;
                        if (total > MAX_APK) throw new java.io.IOException("too large");
                        md.update(buf, 0, n);
                        out.write(buf, 0, n);
                    }
                } finally {
                    c.disconnect();
                }
                if (!hex(md.digest()).equals(o.sha256)) {
                    err = app.getString(R.string.family_update_bad_sum);
                } else if (!sameSigner(app, f)) {
                    err = app.getString(R.string.family_update_bad_signer);
                } else if (archiveCode(app, f) != o.code) {
                    err = app.getString(R.string.family_update_wrong_version);
                } else {
                    commit(app, f);
                }
            } catch (Exception e) {
                Log.w(TAG, "install: " + e);
                err = app.getString(R.string.family_update_download_failed);
            }
            if (err != null) f.delete();
            String r = err;
            new Handler(Looper.getMainLooper()).post(() -> done.accept(r));
        });
    }

    /** Whether Android lets this launcher install apps (the "install unknown apps" switch, set once at setup). */
    static boolean allowed(Context ctx) {
        return ctx.getPackageManager().canRequestPackageInstalls();
    }

    private static void commit(Context ctx, File apk) throws Exception {
        PackageInstaller pi = ctx.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams sp = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        sp.setAppPackageName(ctx.getPackageName());
        // Android 12+ installs an update to the app doing the installing without its prompt, once that app installed
        // itself the last time (installer of record); before that, or on older Android, the prompt still shows.
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            sp.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        }
        int id = pi.createSession(sp);
        try (PackageInstaller.Session s = pi.openSession(id)) {
            try (InputStream in = new FileInputStream(apk); OutputStream out = s.openWrite("update.apk", 0, apk.length())) {
                byte[] buf = new byte[64 * 1024];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                s.fsync(out);
            }
            Intent i = new Intent(ctx, Done.class).setAction(ACTION_DONE);
            PendingIntent pend = PendingIntent.getBroadcast(ctx, id, i,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
            s.commit(pend.getIntentSender());
        }
    }

    /** The installer's answer: it needs the parent's yes (shows Android's prompt), or it finished. */
    private static final String[] KNOWN_INSTALLERS = {"com.google.android.packageinstaller", "com.android.packageinstaller"};

    public static final class Done extends BroadcastReceiver {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm != null) {
                    // Android's own "update this app?" for this launcher: let it through the PIN for two minutes, or an
                    // update the companion app started, with no parent session on the TV, sits under the PIN.
                    android.content.pm.ResolveInfo r = ctx.getPackageManager().resolveActivity(confirm, 0);
                    String installer = r != null && r.activityInfo != null ? r.activityInfo.packageName : null;
                    for (String pkg : installer != null ? new String[] {installer} : KNOWN_INSTALLERS) {
                        FamilyGate.passInstaller(pkg, 120_000);
                    }
                    ctx.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                }
            } else if (status != PackageInstaller.STATUS_SUCCESS) {
                Log.w(TAG, "installer: " + status + " " + intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE));
                new File(ctx.getCacheDir(), "update.apk").delete();
                android.widget.Toast.makeText(ctx, R.string.family_update_not_installed, android.widget.Toast.LENGTH_LONG).show();
            }
        }
    }

    @SuppressWarnings("deprecation")   // GET_SIGNATURES is the only way before Android 9
    private static boolean sameSigner(Context ctx, File apk) throws Exception {
        PackageManager pm = ctx.getPackageManager();
        boolean p = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P;
        int flag = p ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
        PackageInfo mine = pm.getPackageInfo(ctx.getPackageName(), flag);
        PackageInfo theirs = pm.getPackageArchiveInfo(apk.getPath(), flag);
        if (theirs == null || !ctx.getPackageName().equals(theirs.packageName)) return false;
        Signature[] a, b;
        if (p) {
            if (theirs.signingInfo == null || mine.signingInfo == null) return false;
            a = mine.signingInfo.getApkContentsSigners();
            b = theirs.signingInfo.getApkContentsSigners();
        } else {
            a = mine.signatures;
            b = theirs.signatures;
        }
        return a != null && b != null && a.length > 0 && Arrays.equals(a, b);
    }

    /** The version code inside a downloaded APK, or -1 when Android can't read it. */
    private static long archiveCode(Context ctx, File apk) {
        PackageInfo i = ctx.getPackageManager().getPackageArchiveInfo(apk.getPath(), 0);
        if (i == null) return -1;
        return android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P ? i.getLongVersionCode() : versionCode(i);
    }

    static long installedCode(Context ctx) {
        try {
            PackageInfo i = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P ? i.getLongVersionCode() : versionCode(i);
        } catch (PackageManager.NameNotFoundException e) {
            return Long.MAX_VALUE;
        }
    }

    @SuppressWarnings("deprecation")
    private static long versionCode(PackageInfo i) {
        return i.versionCode;
    }

    static String installedName(Context ctx) {
        try {
            return ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return "?";
        }
    }

    private static HttpURLConnection open(String url, String token) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10_000);
        c.setReadTimeout(30_000);
        c.setRequestProperty("Accept", "application/json, application/octet-stream");
        if (token != null) c.setRequestProperty("Authorization", "Bearer " + token);
        return c;
    }

    private static String get(String url) throws Exception {
        HttpURLConnection c = open(url, null);
        try {
            if (c.getResponseCode() != 200) throw new java.io.IOException(url + " answered " + c.getResponseCode());
            return read(c.getInputStream(), MAX_JSON);
        } finally {
            c.disconnect();
        }
    }

    private static String read(InputStream in, long max) throws java.io.IOException {
        try (InputStream i = in) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16 * 1024];
            for (int n; (n = i.read(buf)) > 0; ) {
                out.write(buf, 0, n);
                if (out.size() > max) throw new java.io.IOException("reply too large");
            }
            return out.toString("UTF-8");
        }
    }

    static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format(java.util.Locale.US, "%02x", x));
        return s.toString();
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
