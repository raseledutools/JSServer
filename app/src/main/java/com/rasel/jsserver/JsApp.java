package com.rasel.jsserver;

import android.app.Application;
import android.os.Build;

/** Starts Firebase (for the push wake-up) in the main process, when assets/fcm.json is present. */
public class JsApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        try {
            if (Build.VERSION.SDK_INT >= 28 && !getPackageName().equals(Application.getProcessName())) return;   // not in :node
            PushWake.init(this);
        } catch (Throwable ignored) {
        }
    }
}
