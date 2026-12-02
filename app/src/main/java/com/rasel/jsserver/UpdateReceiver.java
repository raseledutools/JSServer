package com.rasel.jsserver;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.SystemClock;

/**
 * Update check that keeps running with the app closed: a chain of setAndAllowWhileIdle() alarms
 * (no special permission), re-armed on app start, on boot and after the app is updated.
 */
public class UpdateReceiver extends BroadcastReceiver {
    static final String ACT_CHECK = "com.rasel.jsserver.UPDATE_CHECK";
    private static final long EVERY_MS = 3000L;   // TEST: 3 seconds. Normal value: 5 * 60 * 1000L

    private static final java.util.concurrent.atomic.AtomicBoolean BUSY = new java.util.concurrent.atomic.AtomicBoolean(false);

    @Override
    public void onReceive(Context ctx, Intent intent) {
        final Context app = ctx.getApplicationContext();
        schedule(app, EVERY_MS); // arm the next round first, whatever happens below
        PushService.ensure(app);   // boot / update / every tick: make sure message + call notifications are running
        if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction())) return;
        if (!BUSY.compareAndSet(false, true)) return;   // a check is still running: never pile them up
        final PendingResult pr = goAsync();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Updater.checkInBackground(app);
                } catch (Throwable ignored) {
                } finally {
                    BUSY.set(false);
                    pr.finish();
                }
            }
        }).start();
    }

    static void schedule(Context c) {
        schedule(c, EVERY_MS);
    }

    static void schedule(Context c, long delayMs) {
        try {
            AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            PendingIntent pi = PendingIntent.getBroadcast(c, 77,
                    new Intent(c, UpdateReceiver.class).setAction(ACT_CHECK),
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            long at = SystemClock.elapsedRealtime() + delayMs;
            if (Build.VERSION.SDK_INT >= 23) am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi);
            else am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi);
        } catch (Throwable ignored) {
        }
    }
}
