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
    public static final String ACTION_ARM = "com.rasel.jsserver.REMOTE_ARM";     // master key just turned on by hand: claim this phone as THE server phone
    public static final String ACTION_REBIND = "com.rasel.jsserver.REMOTE_REBIND"; // password / name changed: listen on the new Firebase node
    public static final String ACTION_FCM = "com.rasel.jsserver.REMOTE_FCM";     // push token changed: upload it again
    private static final String CHANNEL = "jsserver_remote";
    private static final String DB = "https://rasfocus-c746d-default-rtdb.firebaseio.com";
    private static final String KEY = "AIzaSyBcsyn2COOfawUn0MVvQsM08_FUdlDd8Mw"; // public web API key

    private volatile boolean stop = false;
    private volatile HttpURLConnection sse;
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
    private boolean justConnected = false;              // the next control value is the first one of this connection
    private volatile String publishedUrl = null;        // the link the web page currently has from us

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
        if (intent != null && ACTION_REBIND.equals(intent.getAction())) {
            String old = intent.getStringExtra("old");
            if (old != null && !old.isEmpty()) deleteOldAsync(old);
            if (started) {                       // already running: listen on the new node
                baselineSet = false;
                justConnected = false;
                HttpURLConnection s = sse;
                if (s != null) {
                    try {
                        s.disconnect();
                    } catch (Throwable ignored) {
                    }
                }
                publishMetaAsync();
                uploadFcmAsync();
                if (RemoteArm.isArmed(this)) claimHostAsync();
                return START_STICKY;
            }
        }
        final boolean doStart = intent != null && ACTION_START.equals(intent.getAction());
        final boolean viaPush = doStart && intent.getBooleanExtra("push", false);
        if (viaPush && RemoteArm.isArmed(this)) ackAsync(0, "push", "start");     // the page sees that the push woke this phone
        final boolean doArm = intent != null && ACTION_ARM.equals(intent.getAction());
        if (!RemoteArm.isArmed(this) && !RemoteArm.isKeyRemoteOk(this)) {
            // master key is off on this phone: never listen, never start anything (a controller phone stays a plain client)
            try {
                Notification off = buildNotification("মাস্টার চাবি বন্ধ");
                if (Build.VERSION.SDK_INT >= 34) startForeground(2, off, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
                else startForeground(2, off);
            } catch (Throwable ignored) {
            }
            stop = true;
            if (thread != null) thread.interrupt();
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (started) {
            if (intent != null && ACTION_FCM.equals(intent.getAction())) uploadFcmAsync();
            if (doArm) claimHostAsync();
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
        startHeartbeat();
        startHostWatch();
        uploadFcmAsync();
        publishMetaAsync();
        if (doArm) claimHostAsync();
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
                c = (HttpURLConnection) new URL(DB + B() + "/control.json" + authQ()).openConnection();
                sse = c;
                c.setRequestProperty("Accept", "text/event-stream");
                c.setConnectTimeout(15000);
                c.setReadTimeout(70000);
                if (c.getResponseCode() != 200) throw new Exception("http " + c.getResponseCode());
                justConnected = true;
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
        boolean first = justConnected;
        justConnected = false;
        if (!baselineSet) { // value present when the service started: not a request
            baselineSet = true;
            baseline = ts;
            return;
        }
        if (ts == 0 || ts == baseline) return;
        baseline = ts;
        // sent while the connection was down (phone asleep, network change): still obey it if it is recent
        if (first && Math.abs(System.currentTimeMillis() - ts) > 180000) return;
        final String cmd = cur.optString("cmd", "");     // "" start (old pages) | stop | off | server | both | keyon | keyoff
        final boolean armed = RemoteArm.isArmed(this);
        if (!armed && !RemoteArm.isKeyRemoteOk(this)) { ackAsync(ts, "unarmed", ""); shutDownUnarmed(); return; }   // master key off and no remote-key permission: obey nothing
        String pin = ServerPass.get(this);               // same number as the Server page password (default 1111)
        if (!sha256(pin).equalsIgnoreCase(cur.optString("h", ""))) { ackAsync(ts, "pin", ""); return; } // wrong PIN: ignore (but tell the page why)
        if ("keyon".equals(cmd)) {                       // controller gives the master key to this phone (through Firebase)
            RemoteArm.setArmed(this, true);
            claimHostAsync();
            publishMetaAsync();
            ackAsync(ts, "keyon", cmd);
            return;
        }
        if ("keyoff".equals(cmd)) {                      // controller takes the master key back
            RemoteArm.setArmed(this, false);
            prefs.edit().putBoolean("remote", false).apply();
            publishMetaAsync();
            ackAsync(ts, "keyoff", cmd);
            return;
        }
        if (!armed) { ackAsync(ts, "unarmed", cmd); return; }   // standby: only keyon / keyoff are accepted
        if (!isHost()) { ackAsync(ts, "nothost", cmd); return; }   // another phone holds the master key: this one stays quiet
        ackAsync(ts, "ok", cmd);                          // the page sees at once that this phone heard it
        new Thread(new Runnable() {
            @Override
            public void run() {
                if ("stop".equals(cmd)) stopServer();                       // server off (camera releases itself, comes back with the server)
                else if ("off".equals(cmd)) { stopCctv(); stopServer(); }   // server off AND CCTV off
                else if ("server".equals(cmd)) { startServer(false); stopCctv(); }   // server on, CCTV off
                else if ("both".equals(cmd)) { startServer(false); startCctv(); }    // server on + CCTV on
                else startServer(false);        // the page only asks when it could not reach the server: always restart
            }
        }, "remote-" + (cmd.isEmpty() ? "start" : cmd)).start();
    }

    // ---- master key: only the phone armed last by hand is "the server phone" ---------------------

    /** Master key switched off (or taken over by another phone): stop listening and never start anything again. */
    private void shutDownUnarmed() {
        stop = true;
        try {
            if (thread != null) thread.interrupt();
            stopForeground(true);
            stopSelf();
        } catch (Throwable ignored) {
        }
    }

    /** Id of the phone that holds the key (ONE for all servers: jsserver/host). null = network error, "" = nobody. */
    private String readHostId() {
        try {
            try {
                ensureToken();
            } catch (Exception ignored) {
            }
            HttpURLConnection c = (HttpURLConnection) new URL(DB + "/jsserver/host.json" + authQ()).openConnection();
            c.setConnectTimeout(10000);
            c.setReadTimeout(10000);
            if (c.getResponseCode() != 200) return null;
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            InputStream in = c.getInputStream();
            byte[] b = new byte[1024];
            int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            c.disconnect();
            String body = bo.toString("UTF-8").trim();
            if (body.isEmpty() || body.equals("null")) return "";
            return new JSONObject(body).optString("id", "");
        } catch (Throwable e) {
            return null;
        }
    }

    /** false only when Firebase says ANOTHER phone holds the key; this phone then gives its key up (and keeps listening for a new keyon). A network error does not block the owner's own phone. */
    private boolean isHost() {
        String id = readHostId();
        if (id == null || id.isEmpty() || id.equals(RemoteArm.deviceId(this))) return true;
        RemoteArm.setArmed(this, false);
        publishMetaAsync();
        return false;
    }

    /**
     * Only ONE phone (of all servers) holds the key at any time. Every 10 s:
     * - another phone took the key -> this one lets go by itself (seen twice in a row, so a claim in progress is not mistaken for a loss);
     * - this phone was the last key holder but its key is off (it was offline / restarted) and the network is back -> it takes the key again.
     */
    private void startHostWatch() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                boolean wasOk = false;
                int lost = 0;
                while (!stop) {
                    try {
                        String id = readHostId();
                        if (id != null) {
                            String me = RemoteArm.deviceId(RemoteService.this);
                            boolean armed = RemoteArm.isArmed(RemoteService.this);
                            if (!wasOk && !armed && id.equals(me)) {          // offline -> online: the last holder gets the key back
                                RemoteArm.setArmed(RemoteService.this, true);
                                publishMeta();
                                armed = true;
                            }
                            if (armed && !id.isEmpty() && !id.equals(me)) {
                                if (++lost >= 2) {
                                    lost = 0;
                                    RemoteArm.setArmed(RemoteService.this, false);
                                    prefs.edit().putBoolean("remote", false).apply();
                                    publishMeta();
                                }
                            } else {
                                lost = 0;
                                if (armed && id.isEmpty()) claimHostAsync();   // nobody holds it in Firebase: write this phone
                            }
                            wasOk = true;
                        } else {
                            wasOk = false;
                        }
                        Thread.sleep(10000);
                    } catch (InterruptedException e) {
                        return;
                    } catch (Throwable ignored) {
                    }
                }
            }
        }, "remote-hostwatch");
        t.setDaemon(true);
        t.start();
    }

    /** Writes this phone as the one and only server phone (retries a few times while the network comes up). */
    private void claimHostAsync() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                for (int i = 0; i < 8 && !stop && RemoteArm.isArmed(RemoteService.this); i++) {
                    try {
                        ensureToken();
                        JSONObject o = new JSONObject();
                        o.put("id", RemoteArm.deviceId(RemoteService.this));
                        o.put("sid", ServerPass.sid(RemoteService.this));
                        o.put("at", new JSONObject().put(".sv", "timestamp"));
                        HttpURLConnection c = (HttpURLConnection) new URL(DB + "/jsserver/host.json" + authQ()).openConnection();
                        c.setRequestMethod("PUT");
                        c.setConnectTimeout(15000);
                        c.setReadTimeout(15000);
                        c.setDoOutput(true);
                        c.setRequestProperty("Content-Type", "application/json");
                        OutputStream os = c.getOutputStream();
                        os.write(o.toString().getBytes("UTF-8"));
                        os.close();
                        int code = c.getResponseCode();
                        c.disconnect();
                        if (code == 200) return;
                    } catch (Throwable ignored) {
                    }
                    try {
                        Thread.sleep(5000);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        }, "remote-claim").start();
    }

    private void stopCctv() {
        try {
            startService(new Intent(this, CameraService.class).setAction(CameraService.ACTION_STOP));
        } catch (Throwable ignored) {
        }
    }

    private void startCctv() {
        try {
            if (CameraService.running) return;
            String nm = prefs.getString("remote_name", "chat");
            int pt = Slots.portOf(this, nm, 0);
            if (pt > 0 && portOpen(pt)) CamWake.open(this, pt, false, true);     // full-screen notification + activity, same as the controller's camera button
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

    // ---- heartbeat + answers: the page can tell "phone offline" from "wrong password" -------------

    /** Firebase node of THIS server: found by its password (see ServerPass.sid). */
    private String B() {
        return "/jsserver/s/" + ServerPass.sid(this);
    }

    /** Server name + key state, so the controller page can show which server it is talking to. */
    private void publishMeta() {
        try {
            putPath(B() + "/name.json", new JSONObject().put("name", ServerPass.name(this)));
            putPath(B() + "/key.json", new JSONObject().put("armed", RemoteArm.isArmed(this)).put("at", new JSONObject().put(".sv", "timestamp")));
        } catch (Throwable ignored) {
        }
    }

    private void publishMetaAsync() {
        new Thread(this::publishMeta, "remote-meta").start();
    }

    /** The password changed: the old Firebase node of this phone is removed. */
    private void deleteOldAsync(final String oldSid) {
        new Thread(() -> {
            try {
                if (!oldSid.matches("[0-9a-f]{20}")) return;
                try {
                    ensureToken();
                } catch (Exception ignored) {
                }
                HttpURLConnection c = (HttpURLConnection) new URL(DB + "/jsserver/s/" + oldSid + ".json" + authQ()).openConnection();
                c.setRequestMethod("DELETE");
                c.setConnectTimeout(10000);
                c.setReadTimeout(10000);
                c.getResponseCode();
                c.disconnect();
            } catch (Throwable ignored) {
            }
        }, "remote-del").start();
    }

    private void putPath(String path, JSONObject o) {
        try {
            try {
                ensureToken();
            } catch (Exception ignored) {
            }
            HttpURLConnection c = (HttpURLConnection) new URL(DB + path + authQ()).openConnection();
            c.setRequestMethod("PUT");
            c.setConnectTimeout(10000);
            c.setReadTimeout(10000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            OutputStream os = c.getOutputStream();
            os.write(o.toString().getBytes("UTF-8"));
            os.close();
            c.getResponseCode();
            c.disconnect();
        } catch (Throwable ignored) {
        }
    }

    private void ackAsync(final long ts, final String code, final String cmd) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    JSONObject o = new JSONObject();
                    o.put("ts", ts);
                    o.put("code", code);
                    o.put("cmd", cmd);
                    o.put("at", new JSONObject().put(".sv", "timestamp"));
                    putPath(B() + "/ack.json", o);
                } catch (Throwable ignored) {
                }
            }
        }, "remote-ack").start();
    }


    /** Gives the page's sender (worker) this phone's push address. Does nothing when push is not set up. */
    private void uploadFcmAsync() {
        new Thread(() -> {
            try {
                String t = PushWake.token(RemoteService.this);
                if (t == null || stop) return;
                JSONObject o = new JSONObject();
                o.put("token", t);
                o.put("id", RemoteArm.deviceId(RemoteService.this));
                o.put("at", new JSONObject().put(".sv", "timestamp"));
                putPath(B() + "/fcm.json", o);
            } catch (Throwable ignored) {
            }
        }, "remote-fcm").start();
    }

    private void startHeartbeat() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                while (!stop) {
                    try {
                        JSONObject o = new JSONObject();
                        o.put("at", new JSONObject().put(".sv", "timestamp"));
                        putPath(B() + "/hb.json", o);
                        publishMeta();
                        Thread.sleep(30000);
                    } catch (InterruptedException e) {
                        return;
                    } catch (Throwable ignored) {
                    }
                }
            }
        }, "remote-hb");
        t.setDaemon(true);
        t.start();
    }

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
                        if (!RemoteArm.isArmed(RemoteService.this)) {
                            if (!RemoteArm.isKeyRemoteOk(RemoteService.this)) { shutDownUnarmed(); return; }
                            continue;       // standby: only waiting for a keyon command
                        }
                        String nm = prefs.getString("remote_name", "chat");
                        if (Slots.slotOf(RemoteService.this, nm) < 0) { dead = 0; continue; }   // stopped on purpose / never started
                        if (portOpen(Slots.portOf(RemoteService.this, nm, 0))) { dead = 0; publishNewLink(nm); continue; }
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

    /** The free tunnel gets a NEW link whenever it reconnects: give it to the web page, or nobody can find this phone. */
    private synchronized void publishNewLink(String nm) {
        try {
            if (!Slots.tunnelOf(this, nm)) return;
            File uf = new File(new File(getFilesDir(), "tunnel"), nm + ".url");
            if (!uf.isFile()) return;
            String u = readFile(uf).trim();
            if (!u.startsWith("https://") || u.equals(publishedUrl) || !isHost()) return;
            lastUrl = u;
            putServer("online", u);              // on failure publishedUrl stays old, so it is tried again in 20 s
            notifyText(u);
        } catch (Throwable ignored) {
        }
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
            HttpURLConnection c = (HttpURLConnection) new URL(DB + B() + "/server.json" + authQ()).openConnection();
            c.setRequestMethod("PUT");
            c.setConnectTimeout(15000);
            c.setReadTimeout(15000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            OutputStream os = c.getOutputStream();
            os.write(o.toString().getBytes("UTF-8"));
            os.close();
            if (c.getResponseCode() == 200) publishedUrl = url;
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
