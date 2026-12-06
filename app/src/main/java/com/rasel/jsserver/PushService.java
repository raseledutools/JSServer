package com.rasel.jsserver;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.HashSet;
import java.util.Set;

/**
 * Message + call notifications while the app is closed or the phone is locked.
 * It keeps the same long-poll the chat page uses (/tel/sync?wait=1) running in a foreground service, and turns new
 * messages into notifications and a ringing full-screen notification for incoming calls.
 */
public class PushService extends Service {
    static final String ACT_DECLINE = "com.rasel.jsserver.PUSH_DECLINE";
    static final String ACT_SIREN_STOP = "com.rasel.jsserver.SIREN_STOP";
    private static final String CH_SERVICE = "push_service", CH_MSG = "push_msg", CH_CALL = "push_call", CH_ALERT = "push_alert2";
    private static final int ID_SERVICE = 90, ID_CALL = 91;

    /** true while the chat screen is on top: the page itself shows messages and the call screen then */
    static volatile boolean appVisible = false;

    private volatile boolean running = false;
    private volatile Thread worker;
    private PowerManager.WakeLock wl;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Set<String> seen = new HashSet<>();
    private volatile String ringingId = null;

    // ------------------------------------------------------------------ control

    /** Called by the page (JSApp.pushSession) with {base, token, me, dev, rt, key, db}. */
    static void saveSession(Context c, String json) {
        c.getSharedPreferences("push", MODE_PRIVATE).edit().putString("session", json).apply();
    }

    static void clearSession(Context c) {
        c.getSharedPreferences("push", MODE_PRIVATE).edit().remove("session").apply();
        try {
            c.stopService(new Intent(c, PushService.class));
        } catch (Throwable ignored) {
        }
    }

    /** Starts the service if somebody is logged in. Safe to call as often as needed. */
    static void ensure(Context c) {
        try {
            if (c.getSharedPreferences("push", MODE_PRIVATE).getString("session", null) == null) return;
            Intent i = new Intent(c, PushService.class);
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        } catch (Throwable ignored) {   // Android may refuse a background start: the next app open / boot starts it
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startAsForeground();
        if (intent != null && ACT_SIREN_STOP.equals(intent.getAction())) Siren.stop();
        if (intent != null && ACT_DECLINE.equals(intent.getAction())) {
            final String id = intent.getStringExtra("id");
            cancelCall();
            if (id != null) new Thread(() -> post("/tel/call", "{\"id\":" + JSONObject.quote(id) + ",\"ans\":2}")).start();
        }
        if (!running) {
            running = true;
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jsserver:push");
            wl.setReferenceCounted(false);
            wl.acquire();
            worker = new Thread(this::loop, "push-loop");
            worker.setDaemon(true);
            worker.start();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        if (worker != null) worker.interrupt();
        try {
            if (wl != null && wl.isHeld()) wl.release();
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    private void startAsForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(CH_SERVICE, "Telephone (background)", NotificationManager.IMPORTANCE_MIN));
        }
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CH_SERVICE) : new Notification.Builder(this);
        b.setSmallIcon(android.R.drawable.stat_notify_chat).setContentTitle("Telephone").setContentText("নতুন মেসেজ ও কলের জন্য প্রস্তুত")
                .setOngoing(true).setContentIntent(openApp(false, null));
        if (Build.VERSION.SDK_INT < 26) b.setPriority(Notification.PRIORITY_MIN);
        Notification n = b.build();
        if (Build.VERSION.SDK_INT >= 34) startForeground(ID_SERVICE, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else startForeground(ID_SERVICE, n);
    }

    // ------------------------------------------------------------------ polling

    private JSONObject session() {
        try {
            String s = getSharedPreferences("push", MODE_PRIVATE).getString("session", null);
            return s == null ? null : new JSONObject(s);
        } catch (Throwable e) {
            return null;
        }
    }

    private void loop() {
        long rev = 0;
        String epoch = "";
        int fails = 0;
        while (running) {
            JSONObject s = session();
            if (s == null) {                       // logged out
                stopSelf();
                return;
            }
            String base = s.optString("base", "");
            try {
                if (base.isEmpty()) throw new Exception("no base");
                String url = base + "/tel/sync?since=" + rev + "&epoch=" + URLEncoder.encode(epoch, "UTF-8")
                        + "&sig=999999999&wait=1&dev=push";
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(30000);
                c.setRequestProperty("Authorization", "Bearer " + s.optString("token", ""));
                int code = c.getResponseCode();
                if (code == 401) {                 // login expired on the server
                    c.disconnect();
                    clearSession(this);
                    return;
                }
                if (code != 200) throw new Exception("http " + code);
                JSONObject d = new JSONObject(readAll(c));
                c.disconnect();
                fails = 0;
                boolean first = epoch.isEmpty() || d.optBoolean("full", false);
                epoch = d.optString("epoch", epoch);
                rev = d.optLong("rev", rev);
                handle(d, s.optString("me", ""), first);
            } catch (Throwable e) {
                if (!running) return;
                fails++;
                if (fails >= 2) refreshBase(s);        // the phone's link changes on every restart: ask Firebase
                try {
                    Thread.sleep(Math.min(30000, 2000L * fails));
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }
    }

    private static String readAll(HttpURLConnection c) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
        }
        return sb.toString();
    }

    /** New link from Firebase (same place the page looks at). */
    private void refreshBase(JSONObject s) {
        try {
            String db = s.optString("db", ""), key = s.optString("key", ""), rt = s.optString("rt", "");
            String sid = s.optString("sid", "");
            if (db.isEmpty() || key.isEmpty() || rt.isEmpty() || !sid.matches("[0-9a-f]{20}")) return;
            HttpURLConnection c = (HttpURLConnection) new URL("https://securetoken.googleapis.com/v1/token?key=" + key).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(15000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            try (OutputStream o = c.getOutputStream()) {
                o.write(("grant_type=refresh_token&refresh_token=" + URLEncoder.encode(rt, "UTF-8")).getBytes("UTF-8"));
            }
            if (c.getResponseCode() != 200) return;
            String idToken = new JSONObject(readAll(c)).optString("id_token", "");
            c.disconnect();
            if (idToken.isEmpty()) return;
            HttpURLConnection g = (HttpURLConnection) new URL(db + "/jsserver/s/" + sid + "/server.json?auth=" + URLEncoder.encode(idToken, "UTF-8")).openConnection();
            g.setConnectTimeout(15000);
            g.setReadTimeout(15000);
            if (g.getResponseCode() != 200) return;
            JSONObject srv = new JSONObject(readAll(g));
            g.disconnect();
            String u = srv.optString("url", "");
            if (u.startsWith("https://") && !u.equals(s.optString("base", ""))) {
                s.put("base", u.replaceAll("/+$", ""));
                saveSession(this, s.toString());
            }
        } catch (Throwable ignored) {
        }
    }

    private void post(String path, String body) {
        try {
            JSONObject s = session();
            if (s == null) return;
            HttpURLConnection c = (HttpURLConnection) new URL(s.optString("base", "") + path).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(15000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("Authorization", "Bearer " + s.optString("token", ""));
            try (OutputStream o = c.getOutputStream()) {
                o.write(body.getBytes("UTF-8"));
            }
            c.getResponseCode();
            c.disconnect();
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------ what to show

    private void handle(JSONObject d, String me, boolean first) throws Exception {
        JSONArray msgs = d.optJSONArray("msgs");
        JSONArray users = d.optJSONArray("users");
        JSONArray groups = d.optJSONArray("groups");
        if (msgs == null) return;
        long now = System.currentTimeMillis(), skew = d.optLong("now", now) - now;
        for (int i = 0; i < msgs.length(); i++) {
            JSONObject m = msgs.getJSONObject(i);
            String id = m.optString("id", "");
            String from = m.optString("from", "");
            long age = now + skew - m.optLong("ts", 0);

            // a call that stopped ringing (answered / declined / cancelled)
            if ("call".equals(m.optString("type")) && id.equals(ringingId) && m.optInt("ans", 0) != 0) {
                cancelCall();
                continue;
            }
            if (from.equals(me) || m.optBoolean("del", false)) continue;
            if (seen.contains(id + ":" + m.optInt("ans", 0)) ) continue;

            if ("call".equals(m.optString("type"))) {
                if (m.optInt("ans", 0) == 0 && me.equals(m.optString("to")) && age < 40000 && !appVisible) {
                    seen.add(id + ":0");
                    showCall(m, nameOf(users, from));
                }
                continue;
            }
            if (first || age > 5 * 60000) { seen.add(id + ":0"); continue; }     // history, not news
            seen.add(id + ":0");
            if (appVisible && !m.optBoolean("alert", false)) continue;     // a CCTV motion alert always shows
            JSONArray read = m.optJSONArray("read");
            boolean readByMe = false;
            for (int k = 0; read != null && k < read.length(); k++) if (me.equals(read.optString(k))) readByMe = true;
            if (readByMe) continue;
            String to = m.optString("to", "");
            String title = nameOf(users, from);
            if (to.startsWith("g_")) title = groupName(groups, to) + " · " + title;
            showMessage(m, to.startsWith("g_") ? to : from, title);
        }
        if (seen.size() > 600) seen.clear();
    }

    private static String nameOf(JSONArray users, String num) {
        for (int i = 0; users != null && i < users.length(); i++) {
            JSONObject u = users.optJSONObject(i);
            if (u != null && num.equals(u.optString("num"))) {
                String n = u.optString("name", "");
                return n.isEmpty() ? num : n;
            }
        }
        return num;
    }

    private static String groupName(JSONArray groups, String id) {
        for (int i = 0; groups != null && i < groups.length(); i++) {
            JSONObject g = groups.optJSONObject(i);
            if (g != null && id.equals(g.optString("id"))) return g.optString("name", "Group");
        }
        return "Group";
    }

    private static String preview(JSONObject m) {
        String t = m.optString("text", "").trim();
        String type = m.optString("type", "");
        JSONObject f = m.optJSONObject("file");
        String label = "image".equals(type) ? "📷 Photo" : "video".equals(type) ? "🎬 Video" : "audio".equals(type) ? "🎤 Voice message"
                : f != null ? "📎 " + f.optString("name", "File") : "";
        if (!label.isEmpty() && !t.isEmpty()) return label + " " + t;
        return !label.isEmpty() ? label : (t.isEmpty() ? "নতুন মেসেজ" : t);
    }

    private PendingIntent openApp(boolean call, String peer) {
        Intent i = new Intent(this, ChatActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("call", call);
        if (peer != null) i.putExtra("peer", peer);
        return PendingIntent.getActivity(this, call ? 31 : 30, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private void showMessage(JSONObject m, String chat, String title) {
        try {
            final boolean alert = m.optBoolean("alert", false);          // CCTV motion alert: loud, pops up, shows on the lock screen
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            String chId = alert ? CH_ALERT : CH_MSG;
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(chId, alert ? "CCTV alerts" : "Messages", NotificationManager.IMPORTANCE_HIGH);
                ch.enableVibration(true);
                if (alert) {
                    ch.setVibrationPattern(new long[]{0, 500, 250, 500, 250, 800});
                    ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
                    ch.setSound(null, null);                             // the siren (Siren.java) is the sound
                    ch.setBypassDnd(true);
                }
                nm.createNotificationChannel(ch);
            }
            // CCTV alert on the controller phone: siren + full-screen picture (over the lock screen, app closed or not).
            // The camera phone itself only gets the normal notification.
            final boolean loud = alert && !CameraService.running;
            final boolean siren = loud && Siren.enabled(this) && !m.optBoolean("nosiren", false);   // also off when the CCTV battery safe option 'siren' is off          // owner may switch the siren off on this phone
            Bitmap bm = "image".equals(m.optString("type")) ? picture(m, alert) : null;      // photos show inside the pop-up
            Intent ai = new Intent(this, AlertActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra("text", m.optString("text", "")).putExtra("chat", chat);
            if (alert && bm != null) ai.putExtra("img", new java.io.File(getCacheDir(), "alert.jpg").getAbsolutePath());
            PendingIntent alertPi = PendingIntent.getActivity(this, 40, ai, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, chId) : new Notification.Builder(this);
            b.setSmallIcon(android.R.drawable.stat_notify_chat).setContentTitle(title).setContentText(preview(m))
                    .setStyle(new Notification.BigTextStyle().bigText(preview(m)))
                    .setAutoCancel(true).setCategory(alert ? Notification.CATEGORY_ALARM : Notification.CATEGORY_MESSAGE)
                    .setVisibility(alert ? Notification.VISIBILITY_PUBLIC : Notification.VISIBILITY_PRIVATE)
                    .setContentIntent(alert ? alertPi : openApp(false, chat)).setWhen(m.optLong("ts", System.currentTimeMillis())).setShowWhen(true);
            if (bm != null) {                                            // expanded notification = the whole photo
                b.setLargeIcon(bm).setStyle(new Notification.BigPictureStyle().bigPicture(bm).setSummaryText(preview(m)));
            }
            if (loud) {
                Intent st = new Intent(this, PushService.class).setAction(ACT_SIREN_STOP);
                PendingIntent stPi = PendingIntent.getService(this, 41, st, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                b.setFullScreenIntent(alertPi, true).setPriority(Notification.PRIORITY_MAX).setDeleteIntent(stPi);
                if (siren) b.addAction(new Notification.Action.Builder(null, "🔇 সাইরেন বন্ধ", stPi).build());
            }
            if (Build.VERSION.SDK_INT < 26) b.setPriority(Notification.PRIORITY_HIGH).setDefaults(Notification.DEFAULT_ALL);
            nm.notify(1000 + Math.abs(chat.hashCode() % 5000), b.build());
            if (loud) {
                if (siren) Siren.start(this);
                if (Build.VERSION.SDK_INT < 23 || android.provider.Settings.canDrawOverlays(this)) {   // phone in use: open the full screen right away
                    try { startActivity(ai); } catch (Throwable ignored) { }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** The photo of a message, shrunk for the notification. An alert's photo is also kept as cache/alert.jpg for the full-screen page. Null if not reachable. */
    private Bitmap picture(JSONObject m, boolean alert) {
        try {
            JSONObject f = m.optJSONObject("file"), s = session();
            if (f == null || s == null) return null;
            String stored = f.optString("stored", "");
            if (stored.isEmpty()) return null;
            HttpURLConnection c = (HttpURLConnection) new URL(s.optString("base", "") + "/files/" + URLEncoder.encode(stored, "UTF-8").replace("+", "%20")).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(12000);
            if (c.getResponseCode() != 200) return null;
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int r;
            try (java.io.InputStream in = c.getInputStream()) {
                while ((r = in.read(buf)) > 0) {
                    bo.write(buf, 0, r);
                    if (bo.size() > 15 * 1024 * 1024) { c.disconnect(); return null; }
                }
            }
            c.disconnect();
            byte[] jpg = bo.toByteArray();
            if (alert) {
                try (java.io.FileOutputStream fo = new java.io.FileOutputStream(new java.io.File(getCacheDir(), "alert.jpg"))) { fo.write(jpg); }
            }
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(jpg, 0, jpg.length, o);
            o.inSampleSize = 1;                                          // a full camera photo is too big for a notification
            while (Math.max(o.outWidth, o.outHeight) / o.inSampleSize > 1280) o.inSampleSize *= 2;
            o.inJustDecodeBounds = false;
            return BitmapFactory.decodeByteArray(jpg, 0, jpg.length, o);
        } catch (Throwable e) {
            return null;
        }
    }

    private void showCall(JSONObject m, String who) {
        try {
            final String id = m.optString("id", "");
            ringingId = id;
            boolean video = "video".equals(m.optString("text"));
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(CH_CALL, "Incoming calls", NotificationManager.IMPORTANCE_HIGH);
                Uri ring = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE);
                ch.setSound(ring, new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
                ch.enableVibration(true);
                ch.setVibrationPattern(new long[]{0, 800, 600, 800, 600, 800});
                ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
                nm.createNotificationChannel(ch);
            }
            Intent dec = new Intent(this, PushService.class).setAction(ACT_DECLINE).putExtra("id", id);
            PendingIntent decPi = PendingIntent.getService(this, 32, dec, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            PendingIntent open = openApp(true, m.optString("from", ""));
            // "Answer": the page connects the call at once, no second ring
            PendingIntent answerPi = PendingIntent.getActivity(this, 33,
                    new Intent(this, ChatActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                            .putExtra("call", true).putExtra("answer", id).putExtra("peer", m.optString("from", "")),
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CH_CALL) : new Notification.Builder(this);
            b.setSmallIcon(android.R.drawable.sym_action_call).setContentTitle(who)
                    .setContentText("Incoming " + (video ? "video" : "voice") + " call")
                    .setCategory(Notification.CATEGORY_CALL).setOngoing(true).setAutoCancel(true)
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                    .setContentIntent(open).setFullScreenIntent(open, true)
                    .addAction(new Notification.Action.Builder(null, "Decline", decPi).build())
                    .addAction(new Notification.Action.Builder(null, "Answer", answerPi).build());
            if (Build.VERSION.SDK_INT < 26) {
                b.setPriority(Notification.PRIORITY_MAX).setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)).setVibrate(new long[]{0, 800, 600, 800});
            }
            nm.notify(ID_CALL, b.build());
            // with "display over other apps" allowed Android lets us open the call screen straight away (the page then rings; the notification is removed)
            if (Build.VERSION.SDK_INT < 23 || android.provider.Settings.canDrawOverlays(this)) {
                try {
                    startActivity(new Intent(this, ChatActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                            .putExtra("call", true).putExtra("peer", m.optString("from", "")));
                } catch (Throwable ignored) {
                }
            }
            main.postDelayed(() -> { if (id.equals(ringingId)) cancelCall(); }, 40000);   // the page stops ringing after 40 s as well
        } catch (Throwable ignored) {
        }
    }

    private void cancelCall() {
        ringingId = null;
        try {
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).cancel(ID_CALL);
        } catch (Throwable ignored) {
        }
    }
}
