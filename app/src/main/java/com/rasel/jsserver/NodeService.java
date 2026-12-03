package com.rasel.jsserver;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.Process;

import java.io.File;

public class NodeService extends Service {
    // one service class per slot, each declared in its own process in the manifest -> several servers at once
    public static class S1 extends NodeService { @Override int slot() { return 1; } }
    public static class S2 extends NodeService { @Override int slot() { return 2; } }
    public static class S3 extends NodeService { @Override int slot() { return 3; } }
    public static class S4 extends NodeService { @Override int slot() { return 4; } }

    int slot() {
        return 0;
    }

    public static final String ACTION_STOP = "com.rasel.jsserver.STOP";
    private static final String CHANNEL = "jsserver";

    private boolean started = false;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopForeground(true);
            Process.killProcess(Process.myPid()); // Node cannot be shut down cleanly: kill this process
            return START_NOT_STICKY;
        }
        if (intent == null || started) return START_NOT_STICKY;
        started = true;

        final String name = intent.getStringExtra("name");
        final String dir = intent.getStringExtra("dir");
        final String entry = intent.getStringExtra("entry");
        final int port = intent.getIntExtra("port", 3000);
        final boolean tunnel = intent.getBooleanExtra("tunnel", false);

        Notification n = buildNotification(name + " · port " + port);
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1 + slot(), n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(1 + slot(), n);
        }

        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jsserver:node" + slot()).acquire();
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            WifiManager.WifiLock wl = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "jsserver:wifi" + slot());
            wl.acquire();
        } catch (Exception ignored) {
        }

        final File logDir = new File(getFilesDir(), "logs");
        logDir.mkdirs();
        final String logPath = new File(logDir, name + ".log").getAbsolutePath();
        final String[] argv = {"node", new File(dir, entry).getAbsolutePath()};
        final String[] env = {
                "PORT=" + port,
                "HOME=" + getFilesDir().getAbsolutePath(),
                "TMPDIR=" + getCacheDir().getAbsolutePath(),
                "NODE_ENV=production"
        };

        Thread t = new Thread(null, new Runnable() {
            @Override
            public void run() {
                try {
                    NodeRunner.startNode(argv, env, logPath, dir);
                } catch (Throwable ignored) {
                }
                // script finished or crashed -> shut everything down
                Process.killProcess(Process.myPid());
            }
        }, "node-main", 4 * 1024 * 1024);
        t.start();
        CamWake.start(this, port);              // lets the controller switch the CC camera on

        if (tunnel) {
            final File urlFile = urlFileOf(name);
            urlFile.getParentFile().mkdirs();
            urlFile.delete();
            final String base = name + " · port " + port;
            new Tunnel().start(port, new Tunnel.Listener() {
                @Override
                public void onUrl(String url) {
                    try {
                        java.io.FileWriter w = new java.io.FileWriter(urlFile);
                        w.write(url);
                        w.close();
                    } catch (Exception ignored) {
                    }
                    notifyText(url);
                }

                @Override
                public void onDown() {
                    urlFile.delete();
                    notifyText(base);
                }
            });
        }

        return START_NOT_STICKY;
    }

    File urlFileOf(String name) {
        return new File(new File(getFilesDir(), "tunnel"), name + ".url");
    }

    private void notifyText(String text) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            nm.notify(1 + slot(), buildNotification(text));
        } catch (Exception ignored) {
        }
    }

    private Notification buildNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "JS Server", NotificationManager.IMPORTANCE_LOW));
        }
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        Intent stop = new Intent(this, getClass()).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1 + slot(), stop, PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        b.setContentTitle(slot() == 0 ? "JS Server চলছে" : "JS Server চলছে (" + (slot() + 1) + ")")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "বন্ধ করুন", stopPi);
        return b.build();
    }
}
