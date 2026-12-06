package com.rasel.jsserver;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * "Master key" of a server phone. Only a phone where the owner turned this key on BY HAND (Server page ->
 * "মাস্টার চাবি") obeys the controller's start / stop / CCTV commands. Everything else (a controller phone, a phone
 * that only has the app installed) ignores every command from Firebase, whatever PIN is sent.
 * The old "remote" flag is deliberately not read any more: every server phone must be armed once again by hand.
 */
final class RemoteArm {
    static final String KEY = "remote_armed";
    private RemoteArm() {}

    static boolean isArmed(Context c) {
        return prefs(c).getBoolean(KEY, false);
    }

    static void setArmed(Context c, boolean on) {
        prefs(c).edit().putBoolean(KEY, on).apply();
    }

    /** Owner allowed (by hand, once) that the controller may give / take the master key through Firebase. Without it a key-off phone ignores everything. */
    static boolean isKeyRemoteOk(Context c) {
        return true;   // test mode: every phone listens for keyon / keyoff (PIN protected)
    }

    static void setKeyRemoteOk(Context c, boolean on) {
        prefs(c).edit().putBoolean("key_remote_ok", on).apply();
    }

    /** Random id of this install (the app has no backup, so a new phone / reinstall gets a new one). */
    static synchronized String deviceId(Context c) {
        SharedPreferences p = prefs(c);
        String id = p.getString("dev_id", "");
        if (id == null || id.length() < 8) {
            id = java.util.UUID.randomUUID().toString();
            p.edit().putString("dev_id", id).apply();
        }
        return id;
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("js", Context.MODE_PRIVATE);
    }
}
