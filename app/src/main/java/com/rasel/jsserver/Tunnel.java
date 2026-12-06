package com.rasel.jsserver;

import com.jcraft.jsch.ChannelShell;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.Session;

import java.io.InputStream;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Public HTTPS link through a free SSH reverse tunnel (no account needed).
 * Pure Java, so it works inside an app. Used only in the :node process.
 */
final class Tunnel {
    interface Listener {
        void onUrl(String url);

        void onDown();
    }

    private static final class Provider {
        final String host, user;
        final Pattern url;

        Provider(String host, String user, String regex) {
            this.host = host;
            this.user = user;
            this.url = Pattern.compile(regex);
        }
    }

    private static final Provider[] PROVIDERS = {
            new Provider("localhost.run", "nokey", "https://[a-z0-9]+\\.lhr\\.life"),
            new Provider("serveo.net", "serveo", "https://[a-z0-9-]+\\.(?:serveousercontent\\.com|serveo\\.net)")
    };

    private volatile boolean stop = false;
    private final Object lock = new Object();
    private int owner = -1;               // provider that currently holds the public link
    private final java.util.List<Thread> threads = new java.util.ArrayList<Thread>();

    void start(final int port, final Listener l) {
        stop = false;
        owner = -1;
        // every provider connects at the same time: whichever gives a link first is used,
        // so one slow or broken provider no longer delays the start
        for (int i = 0; i < PROVIDERS.length; i++) {
            final int idx = i;
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    loop(port, l, idx);
                }
            }, "tunnel-" + PROVIDERS[i].host);
            t.setDaemon(true);
            threads.add(t);
            t.start();
        }
    }

    void stop() {
        stop = true;
        for (Thread t : threads) t.interrupt();
    }

    private boolean sleepMs(long ms) {
        try {
            Thread.sleep(ms);
            return true;
        } catch (InterruptedException e) {
            return false;
        }
    }


    /**
     * A free tunnel can stay "connected" over SSH while its public link is already dead (the provider dropped or rotated it).
     * Ask the public link itself every 30 s; after 3 misses in a row close the session so the loop reconnects with a fresh link.
     */
    private void watchLink(final Session s, final String url, final int idx) {
        Thread w = new Thread(new Runnable() {
            @Override
            public void run() {
                int miss = 0;
                while (!stop) {
                    if (!sleepMs(30000)) return;
                    if (!s.isConnected()) return;
                    if (pingOk(url)) {
                        miss = 0;
                    } else if (++miss >= 3) {
                        try {
                            s.disconnect();
                        } catch (Throwable ignored) {
                        }
                        return;
                    }
                }
            }
        }, "tunnel-watch-" + PROVIDERS[idx].host);
        w.setDaemon(true);
        w.start();
    }

    private static boolean pingOk(String url) {
        java.net.HttpURLConnection c = null;
        try {
            c = (java.net.HttpURLConnection) new java.net.URL(url + "/tel/ping").openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(8000);
            return c.getResponseCode() == 200;
        } catch (Throwable e) {
            return false;
        } finally {
            try {
                if (c != null) c.disconnect();
            } catch (Throwable ignored) {
            }
        }
    }

    private void loop(int port, Listener l, int idx) {
        Provider p = PROVIDERS[idx];
        while (!stop) {
            // another provider holds the link: wait until it drops
            while (!stop && owner != -1 && owner != idx) {
                if (!sleepMs(500)) return;
            }
            if (stop) return;
            boolean gotUrl = false, lost = false;
            Session s = null;
            Session sFinal = null;
            try {
                JSch j = new JSch();
                s = j.getSession(p.user, p.host, 22);
                s.setConfig("StrictHostKeyChecking", "no");
                s.setServerAliveInterval(20000);
                s.setServerAliveCountMax(3);
                s.connect(10000);
                sFinal = s;
                s.setPortForwardingR("", 80, "127.0.0.1", port);

                ChannelShell ch = (ChannelShell) s.openChannel("shell");
                InputStream in = ch.getInputStream(); // must be taken before connect()
                ch.connect(8000);

                StringBuilder acc = new StringBuilder();
                byte[] buf = new byte[4096];
                int n;
                while (!stop && !lost && (n = in.read(buf)) > 0) {
                    acc.append(new String(buf, 0, n, "UTF-8"));
                    if (!gotUrl) {
                        Matcher m = p.url.matcher(acc);
                        if (m.find()) {
                            synchronized (lock) {
                                if (owner == -1 || owner == idx) {
                                    owner = idx;
                                    gotUrl = true;
                                    l.onUrl(m.group());
                                    watchLink(sFinal, m.group(), idx);
                                } else {
                                    lost = true; // the other provider was faster: let go of this one
                                }
                            }
                        }
                    }
                    if (acc.length() > 20000) acc.delete(0, acc.length() - 5000);
                }
            } catch (Throwable ignored) {
                // fall through: reconnect
            } finally {
                try {
                    if (s != null) s.disconnect();
                } catch (Throwable ignored) {
                }
            }
            if (gotUrl) {
                synchronized (lock) {
                    if (owner == idx) owner = -1;
                }
                l.onDown();
            }
            if (!sleepMs(gotUrl ? 2000 : lost ? 500 : 3000)) return;
        }
    }
}
