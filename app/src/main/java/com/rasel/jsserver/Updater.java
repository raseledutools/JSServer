package com.rasel.jsserver;

import android.app.DownloadManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.database.Cursor;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Auto update from GitHub Releases (same scheme as the Rajib Tutorial app):
 * release tag "v<N>" = versionCode, asset JSServer.apk. A newer tag => notification + in-app banner;
 * on Wi-Fi the APK is downloaded in the background and handed to the system installer.
 * Runs in the main (UI) process only.
 */
final class Updater {
    private Updater() {}

    static final String OWNER = "raseledutools";
    static final String REPO = "JSServer";
    static final String REPO_URL = "https://github.com/" + OWNER + "/" + REPO;
    static final String APK_ASSET = "JSServer.apk";
    static final String APK_FILE = "JSServer-update.apk";

    private static final String CHANNEL = "jsserver_update";
    private static final int NOTIF_AVAILABLE = 2001, NOTIF_INSTALL = 2002;
    private static final String PREFS = "js_update";

    static final class Release {
        String tag = "";
        int code = 0;
        String apkUrl = "";

        String name() {
            return "1." + code;
        }
    }

    interface Callback {
        /** main thread. r == null on error (err says why). newer = r.code > installed. */
        void onResult(Release r, boolean newer, String err);
    }

    // ---------------------------------------------------------------- versions

    static int installedCode(Context c) {
        try {
            PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return Build.VERSION.SDK_INT >= 28 ? (int) pi.getLongVersionCode() : pi.versionCode;
        } catch (Exception e) {
            return 0;
        }
    }

    static String installedName(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    static int codeOf(String tag) {
        try {
            return Integer.parseInt(tag.replaceAll("[^0-9]", ""));
        } catch (Exception e) {
            return 0;
        }
    }

    static boolean autoEnabled(Context c) {
        return c.getSharedPreferences("js", Context.MODE_PRIVATE).getBoolean("autoUpdate", true);
    }

    // ---------------------------------------------------------------- latest release

    /** Blocking. 1) github.com redirect (no API rate limit)  2) api.github.com fallback. */
    static Release fetchLatest() throws Exception {
        String why;
        try {
            HttpURLConnection h = (HttpURLConnection) new URL(REPO_URL + "/releases/latest").openConnection();
            h.setInstanceFollowRedirects(false);
            h.setConnectTimeout(10000);
            h.setReadTimeout(10000);
            int code = h.getResponseCode();
            String loc = h.getHeaderField("Location");
            h.disconnect();
            if (code >= 300 && code < 400 && loc != null && loc.contains("/tag/")) {
                String tag = loc.substring(loc.lastIndexOf("/tag/") + 5);
                int q = tag.indexOf('?');
                if (q >= 0) tag = tag.substring(0, q);
                Release r = new Release();
                r.tag = tag;
                r.code = codeOf(tag);
                r.apkUrl = REPO_URL + "/releases/download/" + tag + "/" + APK_ASSET;
                return r;
            }
            why = code == 404 ? "রিলিজ পাওয়া যায়নি" : "HTTP " + code;
        } catch (Exception e) {
            why = e.getClass().getSimpleName();
        }
        HttpURLConnection c = (HttpURLConnection) new URL("https://api.github.com/repos/" + OWNER + "/" + REPO + "/releases/latest").openConnection();
        c.setRequestProperty("Accept", "application/vnd.github.v3+json");
        c.setConnectTimeout(10000);
        c.setReadTimeout(10000);
        int code = c.getResponseCode();
        if (code != 200) throw new Exception(why + " / API " + code);
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream()))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
        } finally {
            c.disconnect();
        }
        JSONObject j = new JSONObject(sb.toString());
        Release r = new Release();
        r.tag = j.getString("tag_name");
        r.code = codeOf(r.tag);
        JSONArray as = j.optJSONArray("assets");
        if (as != null) {
            for (int i = 0; i < as.length(); i++) {
                JSONObject a = as.getJSONObject(i);
                if (a.getString("name").endsWith(".apk")) {
                    r.apkUrl = a.getString("browser_download_url");
                    break;
                }
            }
        }
        return r;
    }

    /** For the UI: check now, result on the main thread. */
    static void check(final Context c, final Callback cb) {
        final Context app = c.getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                Release r = null;
                String err = null;
                try {
                    r = fetchLatest();
                    if (r.code == 0 || r.apkUrl.isEmpty()) {
                        r = null;
                        err = "রিলিজে APK পাওয়া যায়নি";
                    }
                } catch (Exception e) {
                    err = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                }
                final Release fr = r;
                final String fe = err;
                final boolean newer = fr != null && fr.code > installedCode(app);
                new Handler(Looper.getMainLooper()).post(new Runnable() {
                    @Override
                    public void run() {
                        cb.onResult(fr, newer, fe);
                    }
                });
            }
        }).start();
    }

    /**
     * Background check (alarm / boot). Blocking: never call on the main thread.
     * Notifies once per release and, on Wi-Fi with auto-update on, downloads + installs by itself.
     * Returns false only when the network lookup failed.
     */
    static boolean checkInBackground(Context c) {
        try {
            Release r = fetchLatest();
            if (r.code <= installedCode(c) || r.apkUrl.isEmpty()) return true;
            if (autoEnabled(c) && unmetered(c)) startDownload(c, r, false);
            SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            if (!r.tag.equals(p.getString("notifiedTag", ""))) {
                notifyAvailable(c, r);
                p.edit().putString("notifiedTag", r.tag).apply();
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    static boolean unmetered(Context c) {
        try {
            ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
            Network n = cm.getActiveNetwork();
            if (n == null) return false;
            NetworkCapabilities nc = cm.getNetworkCapabilities(n);
            return nc != null && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
        } catch (Exception e) {
            return false;
        }
    }

    // ---------------------------------------------------------------- download

    static File apkFile(Context c) {
        File d = c.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (d == null) d = c.getCacheDir();
        d.mkdirs();
        return new File(d, APK_FILE);
    }

    /** DownloadManager status of the current update download, or -1 if none. */
    static int downloadStatus(Context c) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        long id = p.getLong("dlId", -1);
        if (id < 0) return -1;
        DownloadManager dm = (DownloadManager) c.getSystemService(Context.DOWNLOAD_SERVICE);
        try (Cursor cur = dm.query(new DownloadManager.Query().setFilterById(id))) {
            if (cur != null && cur.moveToFirst()) {
                return cur.getInt(cur.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
            }
        } catch (Exception ignored) {
        }
        return -1;
    }

    /** 0..100 while downloading, -1 otherwise. */
    static int downloadPercent(Context c) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        long id = p.getLong("dlId", -1);
        if (id < 0) return -1;
        DownloadManager dm = (DownloadManager) c.getSystemService(Context.DOWNLOAD_SERVICE);
        try (Cursor cur = dm.query(new DownloadManager.Query().setFilterById(id))) {
            if (cur != null && cur.moveToFirst()) {
                int st = cur.getInt(cur.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
                if (st == DownloadManager.STATUS_RUNNING || st == DownloadManager.STATUS_PAUSED || st == DownloadManager.STATUS_PENDING) {
                    long tot = cur.getLong(cur.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES));
                    long got = cur.getLong(cur.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR));
                    return tot > 0 ? (int) (got * 100 / tot) : 0;
                }
            }
        } catch (Exception ignored) {
        }
        return -1;
    }

    /** Starts (or reuses) the download of release r. allowMetered=false => Wi-Fi only. */
    static void startDownload(Context c, Release r, boolean allowMetered) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        int st = downloadStatus(c);
        if (p.getInt("dlCode", 0) == r.code) {
            if (st == DownloadManager.STATUS_RUNNING || st == DownloadManager.STATUS_PENDING || st == DownloadManager.STATUS_PAUSED) return;
            if (st == DownloadManager.STATUS_SUCCESSFUL && apkFile(c).length() > 100000) {
                if (installDue(c, r.code, allowMetered)) installAsync(c);   // a background check must not start the install again every few seconds
                return;
            }
        }
        apkFile(c).delete();
        DownloadManager dm = (DownloadManager) c.getSystemService(Context.DOWNLOAD_SERVICE);
        DownloadManager.Request rq = new DownloadManager.Request(Uri.parse(r.apkUrl))
                .setTitle("JS Server " + r.name())
                .setDescription("আপডেট ডাউনলোড হচ্ছে…")
                .setDestinationInExternalFilesDir(c, Environment.DIRECTORY_DOWNLOADS, APK_FILE)
                .setMimeType("application/vnd.android.package-archive")
                .setAllowedOverMetered(allowMetered)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE);
        long id = dm.enqueue(rq);
        p.edit().putLong("dlId", id).putInt("dlCode", r.code).apply();
    }

    public static class DownloadDone extends BroadcastReceiver {
        @Override
        public void onReceive(final Context ctx, Intent intent) {
            long id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1);
            SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            if (id < 0 || id != p.getLong("dlId", -2)) return;
            if (downloadStatus(ctx) != DownloadManager.STATUS_SUCCESSFUL) return;
            installDue(ctx, p.getInt("dlCode", 0), true);
            installAsync(ctx.getApplicationContext());
        }
    }

    // ---------------------------------------------------------------- install

    /** true = go ahead and install. The same release is tried again only after 30 minutes, unless the person asked (force). */
    private static synchronized boolean installDue(Context c, int code, boolean force) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        long now = System.currentTimeMillis();
        if (!force && p.getInt("tryCode", 0) == code && now - p.getLong("tryAt", 0) < 30 * 60 * 1000L) return false;
        p.edit().putInt("tryCode", code).putLong("tryAt", now).apply();
        return true;
    }

    static void installAsync(final Context c) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    install(c);
                } catch (Throwable t) {
                    notifyText(c, NOTIF_INSTALL, "আপডেট ইনস্টল হয়নি", String.valueOf(t.getMessage()), openAppIntent(c, true));
                }
            }
        }).start();
    }

    private static void install(Context c) throws Exception {
        File apk = apkFile(c);
        if (!apk.exists() || apk.length() < 100000) throw new Exception("আপডেট ফাইল পাওয়া যায়নি");
        PackageInfo info = c.getPackageManager().getPackageArchiveInfo(apk.getAbsolutePath(), 0);
        if (info == null) throw new Exception("আপডেট ফাইলটি নষ্ট");
        int code = Build.VERSION.SDK_INT >= 28 ? (int) info.getLongVersionCode() : info.versionCode;
        if (code <= installedCode(c)) {
            apk.delete();
            return;
        }
        if (Build.VERSION.SDK_INT >= 26 && !c.getPackageManager().canRequestPackageInstalls()) {
            notifyText(c, NOTIF_INSTALL, "আপডেট ডাউনলোড হয়েছে",
                    "ট্যাপ করে \"অজানা অ্যাপ ইনস্টল\" অনুমতি দিন", openAppIntent(c, true));
            return;
        }
        PackageInstaller pi = c.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams sp = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        sp.setAppPackageName(c.getPackageName());
        if (Build.VERSION.SDK_INT >= 31) sp.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        int id = pi.createSession(sp);
        PackageInstaller.Session s = pi.openSession(id);
        try {
            try (OutputStream out = s.openWrite("update.apk", 0, apk.length()); InputStream in = new FileInputStream(apk)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                s.fsync(out);
            }
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            PendingIntent pend = PendingIntent.getBroadcast(c, id, new Intent(c, InstallResult.class), flags);
            s.commit(pend.getIntentSender());
        } catch (Exception e) {
            s.abandon();
            throw e;
        } finally {
            s.close();
        }
    }

    /** The system's answer to the install session. */
    public static class InstallResult extends BroadcastReceiver {
        @SuppressWarnings({"deprecation", "unchecked"})
        @Override
        public void onReceive(Context c, Intent i) {
            int st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, -1);
            if (st == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent confirm = Build.VERSION.SDK_INT >= 33
                        ? i.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class)
                        : (Intent) i.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm == null) return;
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try {
                    c.startActivity(confirm); // opens at once if the app is on screen
                } catch (Throwable ignored) {
                }
                PendingIntent pend = PendingIntent.getActivity(c, 11, confirm, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                notifyText(c, NOTIF_INSTALL, "JS Server আপডেট তৈরি", "ইনস্টল করতে ট্যাপ করুন", pend);
            } else if (st != PackageInstaller.STATUS_SUCCESS) {
                String msg = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                notifyText(c, NOTIF_INSTALL, "আপডেট ইনস্টল হয়নি", msg == null ? "আবার চেষ্টা করুন" : msg, openAppIntent(c, true));
            }
        }
    }

    // ---------------------------------------------------------------- notifications

    private static PendingIntent openAppIntent(Context c, boolean update) {
        Intent i = new Intent(c, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("update", update);
        return PendingIntent.getActivity(c, update ? 21 : 20, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    static void notifyAvailable(Context c, Release r) {
        notifyText(c, NOTIF_AVAILABLE, "JS Server " + r.name() + " এসেছে", "ট্যাপ করে আপডেট করুন", openAppIntent(c, true));
    }

    private static synchronized void notifyText(Context c, int id, String title, String text, PendingIntent pi) {
        try {
            SharedPreferences np = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String sig = title + "|" + text;
            long nowMs = System.currentTimeMillis();
            if (sig.equals(np.getString("nsig" + id, "")) && nowMs - np.getLong("nat" + id, 0) < 6 * 3600 * 1000L) return;   // already shown: never repeat
            np.edit().putString("nsig" + id, sig).putLong("nat" + id, nowMs).apply();
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(new NotificationChannel(CHANNEL, "App updates", NotificationManager.IMPORTANCE_HIGH));
            }
            Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(c, CHANNEL) : new Notification.Builder(c);
            b.setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(true)
                    .setContentIntent(pi);
            if (Build.VERSION.SDK_INT < 26) b.setPriority(Notification.PRIORITY_HIGH);
            nm.notify(id, b.build());
        } catch (Throwable ignored) {
        }
    }
}
