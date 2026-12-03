package com.rasel.jsserver;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.WindowManager;
import android.widget.Toast;

/**
 * Switches the CC camera on when the controller asks for it. Android lets a camera service start only while the app is on
 * screen, so this see-through screen opens for a moment (also over the lock screen), starts {@link CameraService} and closes.
 * With "setup" it only collects the permissions needed for that.
 */
public class CamStartActivity extends Activity {
    static final int NOTE_ID = 7313;
    private static final int REQ = 61;

    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean setup, done, asked;

    /** Camera permission + "display over other apps" (lets the app open this screen from the background). */
    static boolean ready(Context c) {
        if (Build.VERSION.SDK_INT < 23) return true;
        return c.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED && Settings.canDrawOverlays(c);
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setup = getIntent().getBooleanExtra("setup", false);
        try {
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).cancel(NOTE_ID);
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (done) return;
        if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            if (!asked) {
                asked = true;
                report("perm");
                requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ);
            }
            return;
        }
        done = true;
        if (setup) {
            if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "\"Display over other apps\" চালু করুন", Toast.LENGTH_LONG).show();
                try {
                    startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
                } catch (Throwable ignored) {
                }
            } else {
                Toast.makeText(this, "সব অনুমতি দেওয়া আছে ✅", Toast.LENGTH_LONG).show();
            }
            finish();
            return;
        }
        if (CameraService.running) {
            finish();
            return;
        }
        try {
            Intent i = new Intent(this, CameraService.class)
                    .putExtra("front", getIntent().getBooleanExtra("front", false))
                    .putExtra("rtc", getIntent().getBooleanExtra("rtc", true));
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
            main.postDelayed(this::finish, 3000);          // stay visible until the service is in the foreground
        } catch (Throwable e) {
            report("fail");
            finish();
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code != REQ) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) onResume();
        else finish();
    }

    private void report(String err) {
        final int port = getIntent().getIntExtra("port", 0);
        if (port > 0) new Thread(() -> CamWake.report(port, err)).start();
    }
}
