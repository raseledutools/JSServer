package com.rasel.jsserver;

import android.content.Intent;
import android.os.Build;

import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;

import java.util.Map;

/** Receives the wake-up push. Only the server phone (master key on) obeys, and only with the right server password hash. */
public class PushWakeService extends FirebaseMessagingService {
    @Override
    public void onMessageReceived(RemoteMessage m) {
        try {
            if (!RemoteArm.isArmed(this)) return;
            Map<String, String> d = m.getData();
            String h = d.get("h");
            if (h == null || !RemoteService.sha256(ServerPass.get(this)).equalsIgnoreCase(h)) return;   // wrong password: ignore
            Intent i = new Intent(this, RemoteService.class).setAction(RemoteService.ACTION_START).putExtra("push", true);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onNewToken(String token) {
        try {
            if (!RemoteArm.isArmed(this)) return;
            Intent i = new Intent(this, RemoteService.class).setAction(RemoteService.ACTION_FCM);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
        } catch (Throwable ignored) {
        }
    }
}
