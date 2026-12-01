package com.rasel.jsserver;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;

/**
 * Several servers at once: Node can only start once per process, so every running server gets its own
 * slot = its own service in its own process (:node, :node1 ... :node4).
 */
final class Slots {
    static final int MAX = 5;

    private Slots() {
    }

    static Class<?> cls(int slot) {
        switch (slot) {
            case 1: return NodeService.S1.class;
            case 2: return NodeService.S2.class;
            case 3: return NodeService.S3.class;
            case 4: return NodeService.S4.class;
            default: return NodeService.class;
        }
    }

    private static SharedPreferences sp(Context c) {
        return c.getSharedPreferences("slots", Context.MODE_PRIVATE);
    }

    static String nameOf(Context c, int slot) {
        return sp(c).getString("n" + slot, "");
    }

    static int slotOf(Context c, String name) {
        for (int i = 0; i < MAX; i++) if (name.equals(nameOf(c, i))) return i;
        return -1;
    }

    static int portOf(Context c, String name, int fallback) {
        int s = slotOf(c, name);
        return s < 0 ? fallback : sp(c).getInt("p" + s, fallback);
    }

    static boolean tunnelOf(Context c, String name) {
        int s = slotOf(c, name);
        return s >= 0 && sp(c).getBoolean("t" + s, false);
    }

    static boolean portOpen(int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", port), 400);
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    /** Names registered in a slot (they may still be starting, or may have crashed: check the port). */
    static List<String> names(Context c) {
        List<String> l = new ArrayList<>();
        for (int i = 0; i < MAX; i++) {
            String n = nameOf(c, i);
            if (!n.isEmpty()) l.add(n);
        }
        return l;
    }

    /** The slot this server should use: its own, else a free one, else one whose server has died. -1 = all busy. */
    static int allocate(Context c, String name) {
        int s = slotOf(c, name);
        if (s >= 0) return s;
        for (int i = 0; i < MAX; i++) if (nameOf(c, i).isEmpty()) return i;
        for (int i = 0; i < MAX; i++) if (!portOpen(sp(c).getInt("p" + i, 0))) return i;
        return -1;
    }

    /** Wanted port, or the next one not used by another running server. */
    static int freePort(Context c, String name, int want) {
        int p = want;
        for (int guard = 0; guard < 200; guard++, p++) {
            if (p > 65535) p = 1024;
            boolean used = false;
            for (int i = 0; i < MAX; i++) {
                if (!nameOf(c, i).isEmpty() && !name.equals(nameOf(c, i)) && sp(c).getInt("p" + i, 0) == p) used = true;
            }
            if (!used) return p;
        }
        return want;
    }

    /** Stops the server of this name (kills only its own process); returns true if there was one. */
    static boolean stop(Context c, String name) {
        int s = slotOf(c, name);
        if (s < 0) return false;
        c.startService(new Intent(c, cls(s)).setAction(NodeService.ACTION_STOP));
        sp(c).edit().remove("n" + s).remove("p" + s).remove("t" + s).apply();
        return true;
    }

    static void stopAll(Context c) {
        for (String n : names(c)) stop(c, n);
    }

    /** Registers and starts. The caller has already stopped an older run of the same name and waited a moment. */
    static boolean start(Context c, String name, java.io.File dir, String entry, int port, boolean tunnel) {
        int s = allocate(c, name);
        if (s < 0) return false;
        sp(c).edit().putString("n" + s, name).putInt("p" + s, port).putBoolean("t" + s, tunnel).apply();
        Intent i = new Intent(c, cls(s))
                .putExtra("name", name)
                .putExtra("dir", dir.getAbsolutePath())
                .putExtra("entry", entry)
                .putExtra("port", port)
                .putExtra("tunnel", tunnel);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
        else c.startService(i);
        return true;
    }
}
