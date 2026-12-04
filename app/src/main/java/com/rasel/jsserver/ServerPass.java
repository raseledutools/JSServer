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

    static boolean check(Context c, String typed) {
        return typed != null && get(c).equals(typed.trim());
    }

    static void set(Context c, String pin) {
        c.getSharedPreferences("js", Context.MODE_PRIVATE).edit().putString("remote_pin", pin == null ? "" : pin.trim()).apply();
    }
}
