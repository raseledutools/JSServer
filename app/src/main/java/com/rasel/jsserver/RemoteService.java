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
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.security.MessageDigest;

/**
 * Listens to Firebase Realtime Database (REST + server-sent events, no SDK) and starts the
 * server + public tunnel when the fixed web page asks for it. Runs in the main process.
 * Paths: jsserver/control (page -> phone), jsserver/server (phone -> page).
 */
public class RemoteService extends Service {
    public static final String ACTION_STOP = "com.rasel.jsserver.REMOTE_STOP";
    public static final String ACTION_START = "com.rasel.jsserver.REMOTE_START"; // from the app button
    private static final String CHANNEL = "jsserver_remote";
    private static final String DB = "https://rasfocus-c746d-default-rtdb.firebaseio.com";
    private static final String KEY = "AIzaSyBcsyn2COOfawUn0MVvQsM08_FUdlDd8Mw"; // public web API key

    private volatile boolean stop = false;
    private boolean started = false;
    private Thread thread;
    private SharedPreferences prefs;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private String idToken, refreshToken;
    private long tokenExp = 0;
    private long lastStart = 0;
    private String lastUrl = null;
    private boolean baselineSet = false;
    private long baseline = 0;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stop = true;
            if (thread != null) thread.interrupt();
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        final boolean doStart = intent != null && ACTION_START.equals(intent.getAction());
        if (started) {
            if (doStart) launchStart();
            return START_STICKY;
        }
        started = true;
        prefs = getSharedPreferences("js", MODE_PRIVATE);

        Notification n = buildNotification("দূর থেকে চালু করার জন্য অপেক্ষা করছে");
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(2, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(2, n);
        }
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jsserver:remote").acquire();
        } catch (Exception ignored) {
        }
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                loop();
            }
        }, "remote-listener");
        thread.setDaemon(true);
        thread.start();
        startWatchdog();
        if (doStart) launchStart();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        stop = true;
        super.onDestroy();
    }

    // ---- listener ------------------------------------------------------------------------

    private void loop() {
        int backoff = 3000;
        while (!stop) {
            HttpURLConnection c = null;
            try {
                try {
                    ensureToken();
                } catch (Exception e) {
                    idToken = null; // anonymous sign-in unavailable: continue without auth (works if rules allow)
                }
                baselineSet = false;
                c = (HttpURLConnection) new URL(DB + "/jsserver/control.json" + authQ()).openConnection();
                c.setRequestProperty("Accept", "text/event-stream");
                c.setConnectTimeout(15000);
                c.setReadTimeout(70000);
                if (c.getResponseCode() != 200) throw new Exception("http " + c.getResponseCode());
                BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
                JSONObject cur = new JSONObject();
                String ev = "", line;
                while (!stop && (line = r.readLine()) != null) {
                    if (line.startsWith("event:")) {
                        ev = line.substring(6).trim();
                    } else if (line.startsWith("data:")) {
                        String data = line.substring(5).trim();
                        if (ev.equals("auth_revoked") || ev.equals("cancel")) break;
                        if (!ev.equals("put") && !ev.equals("patch")) continue;
                        backoff = 3000;
                        JSONObject d = new JSONObject(data);
                        String p = d.optString("path", "/");
                        Object val = d.opt("data");
                        if (p.equals("/")) {
                            if (ev.equals("put")) cur = (val instanceof JSONObject) ? (JSONObject) val : new JSONObject();
                            else if (val instanceof JSONObject) merge(cur, (JSONObject) val);
                        } else {
                            cur.put(p.substring(1), val);
                        }
                        onControl(cur);
                    }
                }
            } catch (Throwable e) {
                // reconnect below
            } finally {
                try {
                    if (c != null) c.disconnect();
                } catch (Throwable ignored) {
                }
            }
            if (stop) return;
            try {
                Thread.sleep(backoff);
            } catch (InterruptedException e) {
                return;
            }
            backoff = Math.min(backoff * 2, 30000);
        }
    }

    private static void merge(JSONObject a, JSONObject b) throws Exception {
        java.util.Iterator<String> it = b.keys();
        while (it.hasNext()) {
            String k = it.next();
            a.put(k, b.get(k));
        }
    }

    private void onControl(JSONObject cur) {
        long ts = cur.optLong("ts", 0);
        if (!baselineSet) { // value present when we connected: not a request
            baselineSet = true;
            baseline = ts;
            return;
        }
        if (ts == 0 || ts == baseline) return;
        baseline = ts;
        String pin = ServerPass.get(this);               // same number as the Server page password (default 1111)
        if (!sha256(pin).equalsIgnoreCase(cur.optString("h", ""))) return; // wrong PIN: ignore
        final String cmd = cur.optString("cmd", "");
        new Thread(new Runnable() {
            @Override
            public void run() {
                switch (cmd) {
                    case "stop":        // server only off (same PIN as for starting)
                        stopServer();
                        break;
                    case "stopall":     // server + CC camera (CCTV) off
                        stopCamera();
                        stopServer();
                        break;
                    case "camstop":     // CC camera (CCTV) only off
                        stopCamera();
                        break;
                    case "camstart":    // CC camera (CCTV) only on (the server must be running)
                        startCamera();
                        break;
                    case "startall":    // server + CC camera on
                        startServer(false);
                        startCamera();
                        break;
                    default:            // the page only asks when it could not reach the server: always restart
                        startServer(false);
                }
            }
        }, "remote-" + (cmd.isEmpty() ? "start" : cmd)).start();
    }

    /** Releases the CC camera and stops its service (the controller can start it again with camstart / startall). */
    private void stopCamera() {
        try {
            stopService(new Intent(this, CameraService.class));
            notifyText("CCTV বন্ধ (দূর থেকে বন্ধ করা হয়েছে)");
        } catch (Throwable ignored) {
        }
    }

    /** Opens the camera start screen once the server port is up (Android allows a camera service only from a visible screen). */
    private void startCamera() {
        try {
            String nm = prefs.getString("remote_name", "chat");
            int port = Slots.portOf(this, nm, Integer.parseInt(prefs.getString("port", "3000")));
            for (int i = 0; i < 60 && !portOpen(port); i++) Thread.sleep(1000);   // wait for the server (up to 60 s)
            if (!portOpen(port) || CameraService.running) return;
            CamWake.open(this, port, false, true);
            notifyText("CCTV চালু হচ্ছে (দূর থেকে চালু করা হয়েছে)");
        } catch (Throwable ignored) {
        }
    }

    /** Switches the chat server off on purpose (the CC camera releases itself and comes back with the server). The watchdog leaves it off; the controller can start it again. */
    private synchronized void stopServer() {
        try {
            // The CC camera service is NOT stopped here: Android only lets a camera service start while the app is on screen, so a
            // stopped one could not come back by itself. It notices the missing server (CameraService.serverWatch), releases the
            // camera, and starts it again as soon as the server is back.
            String nm = prefs.getString("remote_name", "chat");
            lastUrl = null;
            lastStart = 0;
            Slots.stop(this, nm);
            if (nm.equals(prefs.getString("running", ""))) prefs.edit().putString("running", "").apply();
            try {
                new File(new File(getFilesDir(), "tunnel"), nm + ".url").delete();      // never publish the link of a stopped run
            } catch (Throwable ignored) {
            }
            putServer("stopped", null);
            notifyText("সার্ভার বন্ধ (দূর থেকে বন্ধ করা হয়েছে)");
        } catch (Throwable e) {
            putServer("error", null);
        }
    }

    // ---- start the server and publish the new link --------------------------------------

    /** Keeps the server up: if it was started (and not stopped on purpose) but its port stays dead, start it again. */
    private void startWatchdog() {
        Thread w = new Thread(new Runnable() {
            @Override
            public void run() {
                int dead = 0;
                while (!stop) {
                    try {
                        Thread.sleep(20000);
                    } catch (InterruptedException e) {
                        return;
                    }
                    try {
                        String nm = prefs.getString("remote_name", "chat");
                        if (Slots.slotOf(RemoteService.this, nm) < 0) { dead = 0; continue; }   // stopped on purpose / never started
                        if (portOpen(Slots.portOf(RemoteService.this, nm, 0))) { dead = 0; continue; }
                        if (System.currentTimeMillis() - lastStart < 90000) continue;           // still starting
                        if (++dead >= 2) {
                            dead = 0;
                            lastUrl = null;
                            startServer(true);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        }, "remote-watchdog");
        w.setDaemon(true);
        w.start();
    }

    private void launchStart() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                startServer(true);
            }
        }, "app-start").start();
    }

    private static boolean portOpen(int port) {
        try (java.net.Socket s = new java.net.Socket()) {
            s.connect(new java.net.InetSocketAddress("127.0.0.1", port), 800);
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    /** The link of a server that is really up (port open and the link answers from outside), else null. */
    private String healthyUrl() {
        try {
            String nm = prefs.getString("remote_name", "chat");
            int pt = Slots.portOf(this, nm, Integer.parseInt(prefs.getString("port", "3000")));
            File uf = new File(new File(getFilesDir(), "tunnel"), nm + ".url");
            if (Slots.slotOf(this, nm) < 0 || !Slots.tunnelOf(this, nm) || !uf.isFile() || !portOpen(pt)) return null;
            String u = readFile(uf).trim();
            if (!u.startsWith("https://")) return null;
            java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(u + "/tel/ping").openConnection();
            c.setConnectTimeout(6000);
            c.setReadTimeout(6000);
            int code = c.getResponseCode();
            c.disconnect();
            return code == 200 ? u : null;
        } catch (Throwable e) {
            return null;
        }
    }

    private synchronized void startServer(boolean reuse) {
        long now = System.currentTimeMillis();
        String healthy = healthyUrl();          // already up and reachable: never restart a working server because a page could not reach it once
        if (healthy != null) {
            lastUrl = healthy;
            lastStart = now;
            putServer("online", healthy);
            return;
        }
        if (now - lastStart < 60000 && lastUrl != null) { // clicked again within a minute: reuse
            putServer("online", lastUrl);
            return;
        }
        if (reuse) { // started from the app and already running with a link: just tell the page
            try {
                String nm = prefs.getString("remote_name", "chat");
                int pt = Integer.parseInt(prefs.getString("port", "3000"));
                File uf = new File(new File(getFilesDir(), "tunnel"), nm + ".url");
                pt = Slots.portOf(this, nm, pt);
                if (Slots.slotOf(this, nm) >= 0 && Slots.tunnelOf(this, nm)
                        && uf.isFile() && portOpen(pt)) {
                    String u = readFile(uf).trim();
                    if (u.startsWith("https://")) {
                        lastUrl = u;
                        lastStart = System.currentTimeMillis();
                        putServer("online", u);
                        notifyText(u);
                        return;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        lastStart = now;
        lastUrl = null;
        putServer("starting", null);
        try {
            final String name = prefs.getString("remote_name", "chat");
            int wantPort = Integer.parseInt(prefs.getString("port", "3000"));
            ServerStore.ensureBundled(this);
            final File dir = ServerStore.dirOf(this, name);
            final String entry = ServerStore.findEntry(dir);
            if (entry == null) {
                putServer("error", null);
                return;
            }
            final File urlFile = new File(new File(getFilesDir(), "tunnel"), name + ".url");
            urlFile.getParentFile().mkdirs();
            urlFile.delete();                       // never publish the link of an earlier run
            final int old = Slots.portOf(this, name, wantPort);
            if (Slots.stop(this, name)) {           // only an older run of THIS server is stopped; other servers keep running
                long wait = System.currentTimeMillis() + 4000;
                while (portOpen(old) && System.currentTimeMillis() < wait) Thread.sleep(100);
                Thread.sleep(700);
            }
            final int port = Slots.freePort(this, name, wantPort);
            if (!Slots.start(this, name, dir, entry, port, true)) {
                putServer("error", null);
                return;
            }
            prefs.edit().putString("running", name).putInt("runningPort", port).putBoolean("runningTunnel", true).apply();

            long until = System.currentTimeMillis() + 120000;
            while (!stop && System.currentTimeMillis() < until) {
                Thread.sleep(300);
                if (urlFile.isFile()) {
                    String u = readFile(urlFile).trim();
                    if (u.startsWith("https://")) {
                        lastUrl = u;
                        putServer("online", u);
                        notifyText(u);
                        return;
                    }
                }
            }
            putServer("error", null);
        } catch (Throwable e) {
            putServer("error", null);
        }
    }

    private void putServer(String state, String url) {
        try {
            ensureToken();
        } catch (Exception ignored) {
        }
        try {
            JSONObject o = new JSONObject();
            o.put("state", state);
            if (url != null) o.put("url", url);
            o.put("at", new JSONObject().put(".sv", "timestamp"));
            HttpURLConnection c = (HttpURLConnection) new URL(DB + "/jsserver/server.json" + authQ()).openConnection();
            c.setRequestMethod("PUT");
            c.setConnectTimeout(15000);
            c.setReadTimeout(15000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            OutputStream os = c.getOutputStream();
            os.write(o.toString().getBytes("UTF-8"));
            os.close();
            c.getResponseCode();
            c.disconnect();
        } catch (Exception ignored) {
        }
    }

    // ---- anonymous Firebase Auth over REST ------------------------------------------------

    private String authQ() throws Exception {
        return idToken == null ? "" : "?auth=" + URLEncoder.encode(idToken, "UTF-8");
    }

    private void ensureToken() throws Exception {
        if (idToken != null && System.currentTimeMillis() < tokenExp - 120000) return;
        long now = System.currentTimeMillis();
        try {
            if (refreshToken != null) {
                JSONObject r = post("https://securetoken.googleapis.com/v1/token?key=" + KEY,
                        "grant_type=refresh_token&refresh_token=" + URLEncoder.encode(refreshToken, "UTF-8"),
                        "application/x-www-form-urlencoded");
                idToken = r.getString("id_token");
                refreshToken = r.optString("refresh_token", refreshToken);
                tokenExp = now + Long.parseLong(r.optString("expires_in", "3600")) * 1000;
            } else {
                JSONObject r = post("https://identitytoolkit.googleapis.com/v1/accounts:signUp?key=" + KEY,
                        "{\"returnSecureToken\":true}", "application/json");
                idToken = r.getString("idToken");
                refreshToken = r.getString("refreshToken");
                tokenExp = now + Long.parseLong(r.optString("expiresIn", "3600")) * 1000;
            }
        } catch (Exception e) {
            refreshToken = null; // next time: fresh anonymous sign-in
            throw e;
        }
    }

    private static JSONObject post(String url, String body, String type) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(15000);
        c.setReadTimeout(15000);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", type);
        OutputStream os = c.getOutputStream();
        os.write(body.getBytes("UTF-8"));
        os.close();
        if (c.getResponseCode() != 200) throw new Exception("http " + c.getResponseCode());
        InputStream in = c.getInputStream();
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        byte[] b = new byte[4096];
        int n;
        while ((n = in.read(b)) > 0) bo.write(b, 0, n);
        c.disconnect();
        return new JSONObject(bo.toString("UTF-8"));
    }

    // ---- helpers --------------------------------------------------------------------------

    static String sha256(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte x : d) sb.append(String.format("%02x", x));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static String readFile(File f) throws Exception {
        java.io.FileInputStream in = new java.io.FileInputStream(f);
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        byte[] b = new byte[2048];
        int n;
        while ((n = in.read(b)) > 0) bo.write(b, 0, n);
        in.close();
        return bo.toString("UTF-8");
    }

    private void notifyText(final String text) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                try {
                    ((NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE)).notify(2, buildNotification(text));
                } catch (Exception ignored) {
                }
            }
        });
    }

    private Notification buildNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Remote start", NotificationManager.IMPORTANCE_LOW));
        }
        PendingIntent open = PendingIntent.getActivity(this, 2, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stopPi = PendingIntent.getService(this, 3,
                new Intent(this, RemoteService.class).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        b.setContentTitle("দূর থেকে চালু: অন")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "বন্ধ করুন", stopPi);
        return b.build();
    }
}
