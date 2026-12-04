package com.rasel.jsserver;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.provider.Settings;

import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Runs beside the chat server (server process): asks it every few seconds whether the controller wants the CC camera
 * switched on, and then opens {@link CamStartActivity}.
 */
final class CamWake {
    private static final String CHANNEL = "cam_start";

    private CamWake() { }

    static void start(Context c, int port) {
        final Context app = c.getApplicationContext();
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(3000);
                } catch (InterruptedException e) {
                    return;
                }
                try {
                    JSONObject j = ask(port);
                    if (j != null && j.optBoolean("start", false)) open(app, port, j.optBoolean("front", false), j.optBoolean("rtc", true));
                    if (j != null) phone(app, port, j.optJSONArray("phone"));
                } catch (Throwable ignored) {
                }
            }
        }, "cam-wake");
        t.setDaemon(true);
        t.start();
    }

    private static JSONObject ask(int port) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/tel/cam/wake").openConnection();
        try {
            c.setConnectTimeout(1000);
            c.setReadTimeout(3000);
            if (c.getResponseCode() != 200) return null;
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[256];
                int n;
                while ((n = in.read(buf)) > 0 && bo.size() < 2048) bo.write(buf, 0, n);
                return new JSONObject(bo.toString("UTF-8"));
            }
        } finally {
            c.disconnect();
        }
    }

    /** Commands the owner gave to Helper for this phone (flashlight, find-my-phone). The result is reported back to the server. */
    private static void phone(Context c, int port, JSONArray list) {
        if (list == null) return;
        for (int i = 0; i < list.length() && i < 5; i++) {
            JSONObject o = list.optJSONObject(i);
            if (o == null || !o.has("on")) continue;
            String cmd = o.optString("c", "");
            boolean on = o.optBoolean("on", false);
            try {
                if ("torch".equals(cmd)) {
                    String err = torch(c, on);
                    post(port, err == null ? new JSONObject().put("phoneTorch", on).put("phoneErr", "") : new JSONObject().put("phoneErr", err));
                } else if ("ring".equals(cmd)) {
                    if (on) Siren.startFind(c); else Siren.stop();
                    post(port, new JSONObject().put("phoneErr", ""));
                }
            } catch (Throwable ignored) {
            }
        }
    }

    /** Switches the flashlight of the back camera. Returns null when done, else a short reason. */
    private static String torch(Context c, boolean on) {
        try {
            CameraManager cm = (CameraManager) c.getSystemService(Context.CAMERA_SERVICE);
            String id = null;
            for (String s : cm.getCameraIdList()) {
                CameraCharacteristics cc = cm.getCameraCharacteristics(s);
                Boolean fl = cc.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                Integer face = cc.get(CameraCharacteristics.LENS_FACING);
                if (Boolean.TRUE.equals(fl) && face != null && face == CameraCharacteristics.LENS_FACING_BACK) { id = s; break; }
            }
            if (id == null) return "no_flash";
            cm.setTorchMode(id, on);
            return null;
        } catch (CameraAccessException e) {
            return e.getReason() == CameraAccessException.CAMERA_IN_USE || e.getReason() == CameraAccessException.MAX_CAMERAS_IN_USE ? "camera_in_use" : "camera_error";
        } catch (Throwable e) {
            return "error";
        }
    }

    private static void post(int port, JSONObject body) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/tel/cam/state").openConnection();
            c.setConnectTimeout(1000);
            c.setReadTimeout(3000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            try (OutputStream o = c.getOutputStream()) {
                o.write(body.toString().getBytes("UTF-8"));
            }
            c.getResponseCode();
            c.disconnect();
        } catch (Throwable ignored) {
        }
    }

    /** Tells the controller why the camera may not come on. Network call. */
    static void report(int port, String err) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/tel/cam/state").openConnection();
            c.setConnectTimeout(1000);
            c.setReadTimeout(3000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            try (OutputStream o = c.getOutputStream()) {
                o.write(new JSONObject().put("startErr", err).toString().getBytes("UTF-8"));
            }
            c.getResponseCode();
            c.disconnect();
        } catch (Throwable ignored) {
        }
    }

    private static void open(Context c, int port, boolean front, boolean rtc) {
        Intent i = new Intent(c, CamStartActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra("port", port).putExtra("front", front).putExtra("rtc", rtc);
        // full-screen notification: opens the screen on a locked phone, or can be tapped by hand
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(CHANNEL, "CC Camera চালুর অনুরোধ", NotificationManager.IMPORTANCE_HIGH);
                ch.setSound(null, null);
                nm.createNotificationChannel(ch);
                b = new Notification.Builder(c, CHANNEL);
            } else {
                b = new Notification.Builder(c).setPriority(Notification.PRIORITY_MAX);
            }
            PendingIntent pi = PendingIntent.getActivity(c, 61, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            b.setSmallIcon(android.R.drawable.ic_menu_camera).setContentTitle("CC Camera চালুর অনুরোধ")
                    .setContentText("চালু না হলে এখানে চাপুন").setContentIntent(pi).setFullScreenIntent(pi, true).setAutoCancel(true);
            if (Build.VERSION.SDK_INT >= 26) b.setTimeoutAfter(60000);
            nm.notify(CamStartActivity.NOTE_ID, b.build());
        } catch (Throwable ignored) {
        }
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(c)) report(port, "overlay");
        try {
            c.startActivity(i);
        } catch (Throwable ignored) {
        }
    }
}
