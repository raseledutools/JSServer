package com.rasel.jsserver;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * The one number that opens the Server page on this phone AND is the controller's PIN (same value, same place).
 * Default is 1111 until it is changed from the Server page.
 */
final class ServerPass {
    static final String DEFAULT = "1111";
    private ServerPass() {}

    static String get(Context c) {
        SharedPreferences p = c.getSharedPreferences("js", Context.MODE_PRIVATE);
        String v = p.getString("remote_pin", "");
        return v == null || v.trim().isEmpty() ? DEFAULT : v.trim();
    }

    /** Id of this server in Firebase (jsserver/s/<id>): made from the password, so the password alone finds exactly this server. */
    static String sid(Context c) {
        return RemoteService.sha256("sid:" + get(c)).substring(0, 20);
    }

    static String name(Context c) {
        String v = c.getSharedPreferences("js", Context.MODE_PRIVATE).getString("server_name", "");
        return v == null || v.trim().isEmpty() ? "সার্ভার" : v.trim();
    }

    static void setName(Context c, String n) {
        c.getSharedPreferences("js", Context.MODE_PRIVATE).edit().putString("server_name", n == null ? "" : n.trim()).apply();
    }

    static boolean check(Context c, String typed) {
        return typed != null && get(c).equals(typed.trim());
    }

    static void set(Context c, String pin) {
        c.getSharedPreferences("js", Context.MODE_PRIVATE).edit().putString("remote_pin", pin == null ? "" : pin.trim()).apply();
    }
}
