package com.rasel.jsserver;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;

import java.net.HttpURLConnection;
import java.net.URL;

/**
 * "Offline work" support: knows whether this phone really reaches the internet (a small Google check, not just the Wi-Fi icon).
 * Runs only while the owner's "offline work" switch is on. Two misses in a row = down; one answer = up again. The camera app
 * reads {@link #up}: while it is false recordings stay on the phone and a person alert rings the siren here.
 */
final class NetWatch {
    interface Listener {
        void onDown();
        void onUp(long downMs, int detections);
    }

    static volatile boolean up = true;                 // true whenever the watch is not running
    static volatile int missed = 0;                    // person alerts while the internet was away

    private static final Object wake = new Object();
    private static Thread thread;
    private static volatile boolean run;
    private static volatile Listener listener;
    private static ConnectivityManager cm;
    private static ConnectivityManager.NetworkCallback cb;

    private NetWatch() { }

    /** Switch the watch on or off. Safe to call again and again with the same value. */
    static synchronized void enable(Context c, boolean on, Listener l) {
        if (on) {
            if (l != null) listener = l;
            if (thread != null && thread.isAlive()) return;
            run = true;
            try {
                cm = (ConnectivityManager) c.getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
                cb = new ConnectivityManager.NetworkCallback() {
                    @Override public void onAvailable(Network n) { poke(); }
                    @Override public void onLost(Network n) { poke(); }
                };
                cm.registerNetworkCallback(new NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), cb);
            } catch (Throwable ignored) {
                cb = null;
            }
            thread = new Thread(NetWatch::loop, "net-watch");
            thread.setDaemon(true);
            thread.start();
        } else if (thread != null) {
            run = false;
            try { if (cm != null && cb != null) cm.unregisterNetworkCallback(cb); } catch (Throwable ignored) { }
            cb = null;
            try { thread.interrupt(); } catch (Throwable ignored) { }
            thread = null;
            up = true;
            missed = 0;
        }
    }

    private static void poke() {
        synchronized (wake) { wake.notifyAll(); }
    }

    private static void loop() {
        int fails = 0;
        long downSince = 0;
        while (run) {
            boolean ok = check();
            Listener l = listener;
            if (ok) {
                fails = 0;
                if (!up) {
                    long d = System.currentTimeMillis() - downSince;
                    int m = missed;
                    up = true;
                    missed = 0;
                    try { if (l != null) l.onUp(d, m); } catch (Throwable ignored) { }
                }
            } else if (++fails >= 2 && up) {
                downSince = System.currentTimeMillis() - 6000;
                missed = 0;
                up = false;
                try { if (l != null) l.onDown(); } catch (Throwable ignored) { }
            }
            long ms = up ? (fails > 0 ? 3000 : 20000) : 5000;
            try {
                synchronized (wake) { wake.wait(ms); }
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** True when a Google "204" page answers: real internet, not a Wi-Fi without a way out or a login page. */
    private static boolean check() {
        String[] urls = {"https://connectivitycheck.gstatic.com/generate_204", "https://www.google.com/generate_204"};
        for (String u : urls) {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(u).openConnection();
                c.setConnectTimeout(3500);
                c.setReadTimeout(3500);
                c.setInstanceFollowRedirects(false);
                c.setUseCaches(false);
                if (c.getResponseCode() == 204) return true;
            } catch (Throwable ignored) {
            } finally {
                if (c != null) c.disconnect();
            }
        }
        return false;
    }
}
