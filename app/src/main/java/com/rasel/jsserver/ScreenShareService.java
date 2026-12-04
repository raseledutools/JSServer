package com.rasel.jsserver;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.DisplayMetrics;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;

/**
 * Remote screen: shares this phone's screen with the controller and hands the controller's touches to
 * ControlAccessibilityService. Both parts follow the two switches on the Server page ("scr_share", "scr_input").
 * Pictures are only made while the controller is actually watching (the server tells us). Talks to the
 * chat server on 127.0.0.1 only: /tel/scr/push, /tel/scr/state, /tel/scr/poll.
 */
public class ScreenShareService extends Service {
    static final String ACTION_STOP = "com.rasel.jsserver.SCR_STOP";
    private static final String CHANNEL = "jsserver_screen";
    private static final int NOTIF = 61;
    private static final int MAX_SIDE = 960;           // longest side of the picture sent
    private static final int QUALITY = 55;
    private static final long FRAME_MS = 140;          // ~7 pictures a second while watched

    private static volatile boolean running = false;
    static boolean running() { return running; }

    private MediaProjection projection;
    private VirtualDisplay vd;
    private ImageReader reader;
    private HandlerThread ht;
    private Handler h;
    private volatile boolean stop = false, want = false;
    private volatile int port = 0;
    private int sw, sh, cw, ch;
    private long lastSent = 0;
    private boolean sending = false;
    private Bitmap bmp;
    private PowerManager.WakeLock wl;
    private SharedPreferences prefs;

    /** Starts (or refreshes) the service. data = the Android screen-capture permission result, or null for "input only". */
    static void start(Context c, int resultCode, Intent data) {
        Intent i = new Intent(c, ScreenShareService.class);
        if (data != null) {
            i.putExtra("rc", resultCode);
            i.putExtra("data", data);
        }
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
        else c.startService(i);
    }

    static void stopAll(Context c) {
        c.startService(new Intent(c, ScreenShareService.class).setAction(ACTION_STOP));
    }

    @Override
    public IBinder onBind(Intent i) { return null; }

    @Override
    public int onStartCommand(Intent in, int flags, int id) {
        prefs = getSharedPreferences("js", MODE_PRIVATE);
        if (in != null && ACTION_STOP.equals(in.getAction())) {
            shutdown();
            return START_NOT_STICKY;
        }
        final Intent data = in == null ? null : (Intent) in.getParcelableExtra("data");
        final int rc = in == null ? 0 : in.getIntExtra("rc", 0);
        boolean cap = data != null;
        notifyFg(cap);
        if (!running) {
            running = true;
            stop = false;
            ht = new HandlerThread("scr");
            ht.start();
            h = new Handler(ht.getLooper());
            try {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jsserver:screen");
                wl.acquire();
            } catch (Throwable ignored) {
            }
            Thread t = new Thread(this::pollLoop, "scr-poll");
            t.setDaemon(true);
            t.start();
        }
        if (cap) startCapture(rc, data);
        return START_NOT_STICKY;      // the screen permission cannot be restored after a kill: the switch must be turned on again
    }

    private void notifyFg(boolean capture) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Remote screen", NotificationManager.IMPORTANCE_LOW));
        }
        Intent stopI = new Intent(this, ScreenShareService.class).setAction(ACTION_STOP);
        android.app.PendingIntent pi = android.app.PendingIntent.getService(this, 61, stopI,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? android.app.PendingIntent.FLAG_IMMUTABLE : 0));
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        b.setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle("Remote control চালু")
                .setContentText((prefs.getBoolean("scr_share", false) ? "স্ক্রিন শেয়ার " : "") + (prefs.getBoolean("scr_input", false) ? "ইনপুট " : "") + "· বন্ধ করতে চাপুন")
                .setOngoing(true)
                .setContentIntent(pi);
        Notification n = b.build();
        try {
            if (capture && Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            } else if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIF, n);
            }
        } catch (Throwable e) {
            failShare("foreground: " + e.getClass().getSimpleName() + " " + e.getMessage());
        }
    }

    /** Remembers why sharing could not start (shown on the Server page and on the controller) and switches the share flag off. */
    private void failShare(String why) {
        if (why != null && why.length() > 160) why = why.substring(0, 160);
        prefs.edit().putBoolean("scr_share", false).putString("scr_err", why == null ? "" : why).apply();
        report();
    }

    // ---- capture ------------------------------------------------------------------------

    private void startCapture(int rc, Intent data) {
        h.post(() -> {
            try {
                releaseCapture();
                MediaProjectionManager m = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
                projection = m.getMediaProjection(rc, data);
                if (projection == null) throw new Exception("no projection");
                DisplayMetrics dm = getResources().getDisplayMetrics();
                sw = dm.widthPixels;
                sh = dm.heightPixels;
                float k = Math.min(1f, MAX_SIDE / (float) Math.max(sw, sh));
                cw = Math.max(2, Math.round(sw * k));
                ch = Math.max(2, Math.round(sh * k));
                reader = ImageReader.newInstance(cw, ch, PixelFormat.RGBA_8888, 2);
                if (Build.VERSION.SDK_INT >= 34) {                       // Android 14+: a callback must be registered before capturing
                    projection.registerCallback(new MediaProjection.Callback() {
                        @Override
                        public void onStop() {
                            prefs.edit().putBoolean("scr_share", false).apply();
                            h.post(ScreenShareService.this::releaseCapture);
                            report();
                        }
                    }, h);
                }
                vd = projection.createVirtualDisplay("jsserver-screen", cw, ch, dm.densityDpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, h);
                reader.setOnImageAvailableListener(rd -> onImage(rd), h);
                prefs.edit().putString("scr_err", "").apply();
                capAt = System.currentTimeMillis();
                h.removeCallbacks(tick);
                h.postDelayed(tick, 500);
                report();
            } catch (Throwable e) {
                releaseCapture();
                failShare("capture: " + e.getClass().getSimpleName() + " " + e.getMessage());
            }
        });
    }

    private void releaseCapture() {
        if (h != null) h.removeCallbacks(tick);
        try { if (reader != null) reader.setOnImageAvailableListener(null, null); } catch (Throwable ignored) { }
        try { if (vd != null) vd.release(); } catch (Throwable ignored) { }
        try { if (reader != null) reader.close(); } catch (Throwable ignored) { }
        try { if (projection != null) projection.stop(); } catch (Throwable ignored) { }
        vd = null; reader = null; projection = null; surfaceOn = true;
    }

    private long lastCopy = 0, capAt = 0;
    private int nudge = 0;

    private void onImage(ImageReader rd) {
        Image img = null;
        try {
            img = rd.acquireLatestImage();
            if (img == null) return;
            long now = System.currentTimeMillis();
            if (stop || !prefs.getBoolean("scr_share", false) || now - lastCopy < (want ? 90 : 3000)) return;   // nobody watching: almost no work
            Image.Plane pl = img.getPlanes()[0];
            ByteBuffer buf = pl.getBuffer();
            int bw = pl.getRowStride() / pl.getPixelStride();
            if (bmp == null || bmp.getWidth() != bw || bmp.getHeight() != ch) {
                if (bmp != null) bmp.recycle();
                bmp = Bitmap.createBitmap(bw, ch, Bitmap.Config.ARGB_8888);
            }
            bmp.copyPixelsFromBuffer(buf);       // always keep the newest picture: a still screen sends nothing new, so we resend this one
            lastCopy = now;
            if (want && !sending && now - lastSent >= FRAME_MS) sendBmp(now);
        } catch (Throwable ignored) {
        } finally {
            if (img != null) img.close();
        }
    }

    private void sendBmp(long now) {
        try {
            if (bmp == null) return;
            ByteArrayOutputStream bo = new ByteArrayOutputStream(60000);
            Bitmap out = bmp.getWidth() == cw ? bmp : Bitmap.createBitmap(bmp, 0, 0, cw, ch);
            out.compress(Bitmap.CompressFormat.JPEG, QUALITY, bo);
            if (out != bmp) out.recycle();
            lastSent = now;
            final byte[] jpg = bo.toByteArray();
            sending = true;
            new Thread(() -> { try { push(jpg); } finally { sending = false; } }, "scr-push").start();
        } catch (Throwable ignored) {
        }
    }

    /** Every half second: if the controller is watching but the screen did not change (so no new picture), send the last one again. */
    private boolean surfaceOn = true;
    private long lastWantAt = 0;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (stop || h == null) return;
            long now = System.currentTimeMillis();
            if (want) lastWantAt = now;
            try {
                // nobody watching for 5 s: stop the screen from being drawn into our buffer (saves GPU / CPU / battery); back on as soon as someone watches
                if (vd != null && reader != null) {
                    if (!want && surfaceOn && now - lastWantAt > 5000) {
                        vd.setSurface(null);
                        surfaceOn = false;
                    } else if (want && !surfaceOn) {
                        vd.setSurface(reader.getSurface());
                        surfaceOn = true;
                        vd.resize(cw, ch, getResources().getDisplayMetrics().densityDpi + ((nudge++ & 1) == 0 ? 1 : 0));   // forces a fresh picture
                    }
                }
            } catch (Throwable ignored) {
            }
            if (want && !sending && vd != null && surfaceOn && now - lastSent >= 900) {
                if (bmp == null && now - capAt > 2000) {          // Android sent no picture at all (still screen): poke the display so it draws again
                    try { vd.resize(cw, ch, getResources().getDisplayMetrics().densityDpi + ((nudge++ & 1) == 0 ? 1 : 0)); } catch (Throwable ignored) { }
                } else sendBmp(now);
            }
            h.postDelayed(this, want ? 500 : 1500);
        }
    };

    // ---- talking to the chat server (127.0.0.1) -------------------------------------------

    private int chatPort() {
        if (port > 0 && Slots.portOpen(port)) return port;
        port = CameraService.chatPort(this);
        return port;
    }

    private void push(byte[] jpg) {
        HttpURLConnection c = null;
        try {
            int p = chatPort();
            if (p == 0) return;
            c = (HttpURLConnection) new URL("http://127.0.0.1:" + p + "/tel/scr/push?w=" + sw + "&h=" + sh).openConnection();
            c.setConnectTimeout(3000);
            c.setReadTimeout(5000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(jpg.length);
            c.setRequestProperty("Content-Type", "image/jpeg");
            OutputStream o = c.getOutputStream();
            o.write(jpg);
            o.close();
            readWant(c);
        } catch (Throwable e) {
            port = 0;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private void readWant(HttpURLConnection c) {
        try {
            InputStream in = c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[512];
            int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            want = new JSONObject(bo.toString("UTF-8")).optBoolean("want", false);
        } catch (Throwable ignored) {
        }
    }

    private void postJson(String path, JSONObject o) {
        HttpURLConnection c = null;
        try {
            int p = chatPort();
            if (p == 0) return;
            byte[] body = o.toString().getBytes("UTF-8");
            c = (HttpURLConnection) new URL("http://127.0.0.1:" + p + path).openConnection();
            c.setConnectTimeout(3000);
            c.setReadTimeout(5000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            OutputStream out = c.getOutputStream();
            out.write(body);
            out.close();
            readWant(c);
        } catch (Throwable e) {
            port = 0;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** Tells the server what this phone allows right now (the controller can only use what is on). */
    private void report() {
        applyDim();
        new Thread(() -> {
            try {
                JSONObject o = new JSONObject();
                o.put("share", prefs.getBoolean("scr_share", false) && projection != null);
                o.put("input", prefs.getBoolean("scr_input", false));
                o.put("a11y", ControlAccessibilityService.enabled());
                o.put("dim", prefs.getBoolean("scr_dim", false) && ControlAccessibilityService.enabled());
                o.put("err", prefs.getString("scr_err", ""));
                o.put("w", sw);
                o.put("h", sh);
                postJson("/tel/scr/state", o);
            } catch (Throwable ignored) {
            }
        }, "scr-state").start();
    }

    /** Display "off": the screen stays on (so capture and touch keep working) but goes as dark as the phone allows. */
    private void applyDim() {
        ControlAccessibilityService.setDim(!stop && prefs.getBoolean("scr_dim", false) && (prefs.getBoolean("scr_share", false) || prefs.getBoolean("scr_input", false)));
    }

    private void pollLoop() {
        long lastReport = 0;
        while (!stop) {
            HttpURLConnection c = null;
            try {
                long now = System.currentTimeMillis();
                if (now - lastReport > 8000) {
                    lastReport = now;
                    report();
                }
                int p = chatPort();
                if (p == 0) {
                    Thread.sleep(3000);
                    continue;
                }
                c = (HttpURLConnection) new URL("http://127.0.0.1:" + p + "/tel/scr/poll").openConnection();
                c.setConnectTimeout(3000);
                c.setReadTimeout(20000);
                InputStream in = c.getInputStream();
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] b = new byte[2048];
                int n;
                while ((n = in.read(b)) > 0) bo.write(b, 0, n);
                JSONObject j = new JSONObject(bo.toString("UTF-8"));
                want = j.optBoolean("want", false);
                JSONArray a = j.optJSONArray("cmds");
                // commands are only carried out while the phone's input switch is on (checked again here, never trusted from the server)
                if (a != null && prefs.getBoolean("scr_input", false) && ControlAccessibilityService.enabled()) {
                    for (int i = 0; i < a.length(); i++) {
                        JSONObject cmd = a.getJSONObject(i);
                        if ("dim".equals(cmd.optString("t"))) {
                            prefs.edit().putBoolean("scr_dim", cmd.optBoolean("on", false)).apply();
                            applyDim();
                            report();
                        } else ControlAccessibilityService.run(cmd);
                    }
                }
                if (a == null || a.length() == 0) Thread.sleep(150);
            } catch (InterruptedException e) {
                return;
            } catch (Throwable e) {
                port = 0;
                try { Thread.sleep(2500); } catch (InterruptedException ie) { return; }
            } finally {
                if (c != null) c.disconnect();
            }
        }
    }

    private void shutdown() {
        stop = true;
        running = false;
        want = false;
        ControlAccessibilityService.setDim(false);
        try {
            JSONObject o = new JSONObject();
            o.put("share", false);
            o.put("input", false);
            new Thread(() -> postJson("/tel/scr/state", o)).start();
        } catch (Throwable ignored) {
        }
        if (h != null) h.post(this::releaseCapture); else releaseCapture();
        prefs.edit().putBoolean("scr_share", false).putBoolean("scr_input", false).apply();
        try { if (wl != null && wl.isHeld()) wl.release(); } catch (Throwable ignored) { }
        stopForeground(true);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        stop = true;
        running = false;
        ControlAccessibilityService.setDim(false);
        releaseCapture();
        try { if (ht != null) ht.quitSafely(); } catch (Throwable ignored) { }
        super.onDestroy();
    }
}
