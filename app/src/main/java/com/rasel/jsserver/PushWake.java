package com.rasel.jsserver;

import android.content.Context;

import com.google.android.gms.tasks.Tasks;
import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;
import com.google.firebase.messaging.FirebaseMessaging;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;

/**
 * "Server on by push notification": an FCM high-priority message wakes this phone even when the app is closed,
 * and RemoteService then starts the chat server. Works only when assets/fcm.json exists (CI writes it from the FCM_JSON secret):
 * {"appId":"1:...:android:...","projectId":"rasfocus-c746d","senderId":"...","apiKey":"(optional)"}.
 * Without that file everything here does nothing.
 */
final class PushWake {
    private PushWake() { }

    static synchronized boolean init(Context c) {
        try {
            if (!FirebaseApp.getApps(c).isEmpty()) return true;
            InputStream in = c.getAssets().open("fcm.json");
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[1024];
            int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            in.close();
            JSONObject j = new JSONObject(bo.toString("UTF-8"));
            FirebaseOptions o = new FirebaseOptions.Builder()
                    .setApiKey(j.optString("apiKey", "AIzaSyBcsyn2COOfawUn0MVvQsM08_FUdlDd8Mw"))
                    .setApplicationId(j.getString("appId"))
                    .setProjectId(j.getString("projectId"))
                    .setGcmSenderId(j.optString("senderId", ""))
                    .build();
            FirebaseApp.initializeApp(c.getApplicationContext(), o);
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    /** Blocking: call from a worker thread. null when push is not set up or the token is not ready. */
    static String token(Context c) {
        if (!init(c)) return null;
        try {
            return Tasks.await(FirebaseMessaging.getInstance().getToken(), 20, TimeUnit.SECONDS);
        } catch (Throwable e) {
            return null;
        }
    }
}
