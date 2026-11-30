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
    private Thread thread;

    void start(final int port, final Listener l) {
        stop = false;
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                loop(port, l);
            }
        }, "tunnel");
        thread.setDaemon(true);
        thread.start();
    }

    void stop() {
        stop = true;
        if (thread != null) thread.interrupt();
    }

    private void loop(int port, Listener l) {
        int idx = 0;
        while (!stop) {
            Provider p = PROVIDERS[idx % PROVIDERS.length];
            boolean gotUrl = false;
            Session s = null;
            try {
                JSch j = new JSch();
                s = j.getSession(p.user, p.host, 22);
                s.setConfig("StrictHostKeyChecking", "no");
                s.setServerAliveInterval(20000);
                s.setServerAliveCountMax(3);
                s.connect(15000);
                s.setPortForwardingR("", 80, "127.0.0.1", port);

                ChannelShell ch = (ChannelShell) s.openChannel("shell");
                InputStream in = ch.getInputStream(); // must be taken before connect()
                ch.connect(10000);

                StringBuilder acc = new StringBuilder();
                byte[] buf = new byte[4096];
                int n;
                while (!stop && (n = in.read(buf)) > 0) {
                    acc.append(new String(buf, 0, n, "UTF-8"));
                    if (!gotUrl) {
                        Matcher m = p.url.matcher(acc);
                        if (m.find()) {
                            gotUrl = true;
                            l.onUrl(m.group());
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
            if (gotUrl) l.onDown();
            else idx++; // this provider failed: try the other one next
            try {
                Thread.sleep(gotUrl ? 3000 : 5000);
            } catch (InterruptedException e) {
                return;
            }
        }
    }
}
