package com.rasel.jsserver;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Typeface;
import android.os.Bundle;
import android.system.Os;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.Toast;

import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.view.TerminalView;
import com.termux.view.TerminalViewClient;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileWriter;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;

/**
 * Real terminal (Termux's emulator + view): PTY shell, colours, vim / nano / htop style full-screen programs, pinch to zoom.
 * The commands come from busybox (shipped as libbusybox.so); packages (pkg / apt) are NOT available in this app.
 */
public class TerminalActivity extends Activity {
    private static final int BG = 0xFF0B1F21, FG = 0xFFD7F5EE, BAR = 0xFF173436;

    private TerminalView view;
    private TerminalSession session;
    private boolean ctrlOn, altOn;
    private Button ctrlBtn, altBtn;
    private int textPx;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        textPx = dp(14);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);

        view = new TerminalView(this, null);
        view.setTerminalViewClient(new ViewClient());
        view.setTextSize(textPx);
        view.setTypeface(Typeface.MONOSPACE);
        view.setKeepScreenOn(true);
        view.setFocusable(true);
        view.setFocusableInTouchMode(true);
        root.addView(view, new LinearLayout.LayoutParams(-1, 0, 1f));

        LinearLayout keys = new LinearLayout(this);
        keys.setOrientation(LinearLayout.HORIZONTAL);
        addKey(keys, "ESC", () -> w("\u001b"));
        addKey(keys, "TAB", () -> w("\t"));
        ctrlBtn = addKey(keys, "CTRL", () -> { ctrlOn = !ctrlOn; paintMods(); });
        altBtn = addKey(keys, "ALT", () -> { altOn = !altOn; paintMods(); });
        addKey(keys, "↑", () -> arrow('A'));
        addKey(keys, "↓", () -> arrow('B'));
        addKey(keys, "←", () -> arrow('D'));
        addKey(keys, "→", () -> arrow('C'));
        addKey(keys, "-", () -> w("-"));
        addKey(keys, "/", () -> w("/"));
        addKey(keys, "|", () -> w("|"));
        addKey(keys, "~", () -> w("~"));
        addKey(keys, "^C", () -> w("\u0003"));
        addKey(keys, "^D", () -> w("\u0004"));
        addKey(keys, "Paste", this::paste);
        addKey(keys, "⌨", this::showKeyboard);
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        hs.setBackgroundColor(BAR);
        hs.addView(keys);
        root.addView(hs, new LinearLayout.LayoutParams(-1, dp(44)));

        setContentView(root);
        if (getIntent().getBooleanExtra("linux", false)) ensureLinux();
        else startSession();
        view.requestFocus();
        view.post(this::showKeyboard);
    }

    private Button addKey(LinearLayout parent, String label, final Runnable r) {
        Button k = new Button(this);
        k.setText(label);
        k.setAllCaps(false);
        k.setTextColor(FG);
        k.setTextSize(13);
        k.setBackground(null);
        k.setMinWidth(dp(52));
        k.setMinimumWidth(dp(52));
        k.setOnClickListener(v -> r.run());
        parent.addView(k, new LinearLayout.LayoutParams(-2, dp(44)));
        return k;
    }

    private void paintMods() {
        ctrlBtn.setTextColor(ctrlOn ? 0xFF4CD6C0 : FG);
        altBtn.setTextColor(altOn ? 0xFF4CD6C0 : FG);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void showKeyboard() {
        view.requestFocus();
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.showSoftInput(view, 0);
    }

    private void w(String s) {
        if (session == null) return;
        byte[] d = s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        session.write(d, 0, d.length);
    }

    private void arrow(char c) {
        TerminalEmulator em = session == null ? null : session.getEmulator();
        boolean app = em != null && em.isCursorKeysApplicationMode();
        w((app ? "\u001bO" : "\u001b[") + c);
    }

    private void paste() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null || !cm.hasPrimaryClip()) return;
        CharSequence t = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
        if (t != null && session != null && session.getEmulator() != null) session.getEmulator().paste(t.toString());
    }

    private void startSession() {
        File home = new File(getFilesDir(), "home");
        File bin = new File(home, "bin");
        bin.mkdirs();
        String bb = getApplicationInfo().nativeLibraryDir + "/libbusybox.so";
        boolean haveBb = new File(bb).canExecute();
        if (haveBb) linkApplets(bb, bin);

        String shell;
        String[] args;
        List<String> env = new ArrayList<>();
        env.add("HOME=" + home.getAbsolutePath());
        env.add("TMPDIR=" + getCacheDir().getAbsolutePath());
        env.add("TERM=xterm-256color");
        env.add("COLORTERM=truecolor");
        env.add("LANG=en_US.UTF-8");
        env.add("PATH=" + bin.getAbsolutePath() + ":/system/bin:/system/xbin:/vendor/bin");
        if (haveBb) {
            File rc = new File(home, ".ashrc");
            try (FileWriter fw = new FileWriter(rc)) {
                fw.write("PS1='\\[\\e[36m\\]\\w\\[\\e[0m\\] $ '\nalias ll='ls -la'\nalias l='ls -a'\n");
            } catch (Exception ignored) {
            }
            env.add("ENV=" + rc.getAbsolutePath());
            shell = bb;
            args = new String[]{"busybox", "ash"};
        } else {
            env.add("PS1=$PWD $ ");
            shell = "/system/bin/sh";
            args = new String[]{"sh"};
        }
        session = new TerminalSession(shell, home.getAbsolutePath(), args, env.toArray(new String[0]), 3000, new SessionClient());
        view.attachSession(session);
        if (!haveBb) Toast.makeText(this, "busybox নেই: শুধু Android এর sh চলছে", Toast.LENGTH_LONG).show();
    }


    // ---------------------------------------------------------------- Linux (Alpine in proot): apk / pkg / apt style packages
    private File linuxDir() { return new File(getFilesDir(), "linux"); }
    private File rootfs() { return new File(linuxDir(), "root"); }

    private void ensureLinux() {
        String nl = getApplicationInfo().nativeLibraryDir;
        if (!new File(nl, "libproot.so").exists() || !new File(nl, "libbusybox.so").exists()) {
            Toast.makeText(this, "এই বিল্ডে proot নেই (শুধু arm ফোনে চলে)", Toast.LENGTH_LONG).show();
            startSession();
            return;
        }
        if (new File(linuxDir(), ".ok").exists()) { startLinux(); return; }
        runLinuxSetup();
    }

    private void runLinuxSetup() {
        final android.widget.TextView msg = new android.widget.TextView(this);
        msg.setPadding(dp(22), dp(14), dp(22), dp(6));
        msg.setText("Linux (Alpine) প্রথমবার নামানো হচ্ছে… (প্রায় ৪ MB, ইন্টারনেট লাগবে)");
        final android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this).setTitle("🐧 Linux সেটআপ").setView(msg).setCancelable(false).create();
        dlg.show();
        new Thread(() -> {
            try {
                installAlpine(t -> runOnUiThread(() -> msg.setText(t)));
                runOnUiThread(() -> { dlg.dismiss(); startLinux(); });
            } catch (final Exception e) {
                Log.e("Linux", "setup failed", e);
                runOnUiThread(() -> {
                    dlg.dismiss();
                    if (isFinishing()) return;
                    new android.app.AlertDialog.Builder(this).setTitle("Linux নামানো যায়নি")
                            .setMessage(String.valueOf(e.getMessage()) + "\n\nইন্টারনেট (Wi-Fi/ডাটা) চালু আছে কিনা দেখে আবার চেষ্টা করুন।")
                            .setCancelable(false)
                            .setPositiveButton("আবার চেষ্টা", (d, w) -> runLinuxSetup())
                            .setNegativeButton("সাধারণ Terminal", (d, w) -> startSession())
                            .show();
                });
            }
        }, "linux-setup").start();
    }

    private interface Say { void say(String t); }

    private static final String[] ALPINE_MIRRORS = {
            "https://dl-cdn.alpinelinux.org/alpine/latest-stable/releases/",
            "https://mirrors.edge.kernel.org/alpine/latest-stable/releases/",
            "https://uk.alpinelinux.org/alpine/latest-stable/releases/",
            "https://mirror.leaseweb.com/alpine/latest-stable/releases/"
    };

    /** GET with redirects (also http<->https), real status check, browser-like agent */
    private static java.net.HttpURLConnection httpGet(String url) throws Exception {
        for (int i = 0; i < 6; i++) {
            java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) JSServer");
            int code = c.getResponseCode();
            if (code >= 300 && code < 400 && c.getHeaderField("Location") != null) {
                url = new java.net.URL(new java.net.URL(url), c.getHeaderField("Location")).toString();
                c.disconnect();
                continue;
            }
            if (code != 200) { c.disconnect(); throw new Exception("HTTP " + code); }
            return c;
        }
        throw new Exception("অনেক redirect");
    }

    private static String readAll(java.net.HttpURLConnection c) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream()))) {
            String ln;
            while ((ln = r.readLine()) != null && sb.length() < 2000000) sb.append(ln).append('\n');
        }
        return sb.toString();
    }

    /** newest alpine-minirootfs file name on this mirror (yaml first, directory page second); throws with the REAL reason */
    private static String findRootfs(String base, String arch) throws Exception {
        String pat = "alpine-minirootfs-(\\d+\\.\\d+\\.\\d+)-" + arch + "\\.tar\\.gz";
        StringBuilder why = new StringBuilder();
        for (String page : new String[]{"latest-releases.yaml", ""}) {
            try {
                String txt = readAll(httpGet(base + page));
                java.util.regex.Matcher m = java.util.regex.Pattern.compile(pat).matcher(txt);
                String best = null; int[] bv = null;
                while (m.find()) {
                    String[] pr = m.group(1).split("\\.");
                    int[] v = {Integer.parseInt(pr[0]), Integer.parseInt(pr[1]), Integer.parseInt(pr[2])};
                    if (bv == null || v[0] > bv[0] || (v[0] == bv[0] && (v[1] > bv[1] || (v[1] == bv[1] && v[2] > bv[2])))) { bv = v; best = m.group(0); }
                }
                if (best != null) return best;
                why.append(page.isEmpty() ? "index" : "yaml").append(": ").append(txt.length()).append(" bytes, নাম নেই (").append(arch).append(") ");
            } catch (Exception e) {
                why.append(page.isEmpty() ? "index" : "yaml").append(": ").append(e.getClass().getSimpleName()).append(' ').append(e.getMessage()).append(' ');
            }
        }
        throw new Exception(why.toString().trim());
    }

    private void installAlpine(Say say) throws Exception {
        String abi = android.os.Build.SUPPORTED_ABIS[0];
        String arch = abi.startsWith("arm64") ? "aarch64" : "armv7";
        File tgz = new File(getCacheDir(), "alpine.tgz");
        StringBuilder errs = new StringBuilder();
        boolean got = false;
        for (String mirror : ALPINE_MIRRORS) {
            final String base = mirror + arch + "/";   // .../releases/<arch>/ holds latest-releases.yaml and the minirootfs files
            String host = mirror.substring(8, mirror.indexOf('/', 8));
            try {
                say.say(host + " এ যুক্ত হচ্ছে…");
                String file = null;
                try {
                    file = findRootfs(base, arch);
                } catch (Exception le) {
                    // listing unavailable: try well-known names directly
                    for (String v : new String[]{"3.22.2", "3.22.1", "3.22.0", "3.21.4", "3.21.3"}) {
                        try { httpGet(base + "alpine-minirootfs-" + v + "-" + arch + ".tar.gz").disconnect(); file = "alpine-minirootfs-" + v + "-" + arch + ".tar.gz"; break; } catch (Exception ignored) { }
                    }
                    if (file == null) throw le;
                }
                java.net.HttpURLConnection c = httpGet(base + file);
                long total = c.getContentLengthLong(), n0 = 0;
                try (java.io.InputStream in = c.getInputStream(); java.io.FileOutputStream fo = new java.io.FileOutputStream(tgz)) {
                    byte[] buf = new byte[32768];
                    int n;
                    long last = 0;
                    while ((n = in.read(buf)) > 0) {
                        fo.write(buf, 0, n);
                        n0 += n;
                        long now = System.currentTimeMillis();
                        if (now - last > 300) { last = now; say.say("নামছে… " + (n0 / 1024) + (total > 0 ? " / " + (total / 1024) : "") + " KB"); }
                    }
                }
                if (tgz.length() < 1000000 || (total > 0 && tgz.length() != total)) throw new Exception("ফাইল অসম্পূর্ণ (" + tgz.length() / 1024 + " KB)");
                got = true;
                break;
            } catch (Exception e) {
                errs.append(host).append(": ").append(e.getMessage()).append('\n');
                tgz.delete();
            }
        }
        if (!got) throw new Exception(errs.toString().trim());
        say.say("ফাইল খোলা হচ্ছে…");
        File root = rootfs();
        deleteAll(root);
        root.mkdirs();
        String bb = getApplicationInfo().nativeLibraryDir + "/libbusybox.so";
        // busybox picks the applet from its own file name, so call it through a link named "tar"
        File tb = new File(linuxDir(), "bin");
        tb.mkdirs();
        File tarLink = new File(tb, "tar");
        tarLink.delete();
        Os.symlink(bb, tarLink.getAbsolutePath());
        Process p = new ProcessBuilder(tarLink.getAbsolutePath(), "xzf", tgz.getAbsolutePath(), "-C", root.getAbsolutePath()).redirectErrorStream(true).start();
        StringBuilder log = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
            String ln;
            while ((ln = r.readLine()) != null) if (log.length() < 600) log.append(ln).append('\n');
        }
        int rc = p.waitFor();
        if (rc != 0 && !new File(root, "bin/busybox").exists()) throw new Exception("tar: " + log);   // chown-style warnings are fine, a missing system is not
        tgz.delete();
        new File(root, "etc").mkdirs();
        try (FileWriter fw = new FileWriter(new File(root, "etc/resolv.conf"))) { fw.write("nameserver 8.8.8.8\nnameserver 1.1.1.1\n"); }
        File pkg = new File(root, "usr/local/bin/pkg");
        pkg.getParentFile().mkdirs();
        try (FileWriter fw = new FileWriter(pkg)) {
            fw.write("#!/bin/sh\n# pkg / apt style front end for Alpine's apk\ncmd=\"$1\"; [ $# -gt 0 ] && shift\ncase \"$cmd\" in\n"
                    + "  install|add) apk update >/dev/null 2>&1; apk add \"$@\" ;;\n  remove|uninstall|purge) apk del \"$@\" ;;\n"
                    + "  update) apk update ;;\n  upgrade|full-upgrade) apk update && apk upgrade ;;\n  search) apk search \"$@\" ;;\n"
                    + "  list) apk list \"$@\" ;;\n  *) echo 'pkg install|remove|update|upgrade|search <name>' ;;\nesac\n");
        }
        pkg.setExecutable(true, false);
        File apt = new File(root, "usr/local/bin/apt");
        try (FileWriter fw = new FileWriter(apt)) { fw.write("#!/bin/sh\nexec pkg \"$@\"\n"); }
        apt.setExecutable(true, false);
        try (FileWriter fw = new FileWriter(new File(linuxDir(), ".ok"))) { fw.write("1"); }
    }

    private static void deleteAll(File f) {
        File[] k = f.listFiles();
        if (k != null) for (File x : k) { boolean link = false;
            try { link = !x.getCanonicalPath().equals(new File(x.getParentFile().getCanonicalFile(), x.getName()).getPath()); } catch (Exception ignored) { }
            if (!link && x.isDirectory()) deleteAll(x); x.delete(); }
        f.delete();
    }

    private void startLinux() {
        String nl = getApplicationInfo().nativeLibraryDir;
        File tmp = new File(linuxDir(), "tmp");
        tmp.mkdirs();
        List<String> env = new ArrayList<>();
        env.add("PROOT_TMP_DIR=" + tmp.getAbsolutePath());
        env.add("PROOT_LOADER=" + nl + "/libproot-loader.so");
        if (new File(nl, "libproot-loader32.so").exists()) env.add("PROOT_LOADER_32=" + nl + "/libproot-loader32.so");
        env.add("PROOT_NO_SECCOMP=1");
        env.add("HOME=/root");
        env.add("USER=root");
        env.add("TERM=xterm-256color");
        env.add("COLORTERM=truecolor");
        env.add("LANG=C.UTF-8");
        env.add("PATH=/usr/local/sbin:/usr/local/bin:/sbin:/bin:/usr/sbin:/usr/bin");
        String[] args = {"proot", "-0", "-r", rootfs().getAbsolutePath(), "-b", "/dev", "-b", "/proc", "-b", "/sys",
                "--link2symlink", "--kill-on-exit", "--tcsetsf2tcsets", "-w", "/root", "/bin/sh", "-l"};
        session = new TerminalSession(nl + "/libproot.so", getFilesDir().getAbsolutePath(), args, env.toArray(new String[0]), 3000, new SessionClient());
        view.attachSession(session);
        Toast.makeText(this, "Linux: pkg install <নাম> / apk add <নাম>", Toast.LENGTH_LONG).show();
    }

    /** one symlink per busybox applet in home/bin (ls, cat, vi, wget, tar ...) so they can be typed like normal commands */
    private void linkApplets(String bb, File bin) {
        try {
            File mark = new File(bin, ".linked");
            String stamp = bb + ":" + new File(bb).length();
            if (mark.exists()) {
                try (BufferedReader r = new BufferedReader(new java.io.FileReader(mark))) {
                    if (stamp.equals(r.readLine())) return;
                }
            }
            Process p = new ProcessBuilder(bb, "--list").redirectErrorStream(true).start();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String n;
                while ((n = r.readLine()) != null) {
                    n = n.trim();
                    if (n.isEmpty() || n.indexOf('/') >= 0) continue;
                    File l = new File(bin, n);
                    try {
                        if (l.exists()) l.delete();
                        Os.symlink(bb, l.getAbsolutePath());
                    } catch (Exception ignored) {
                    }
                }
            }
            try (FileWriter fw = new FileWriter(mark)) {
                fw.write(stamp);
            }
        } catch (Exception e) {
            Log.w("Terminal", "applet links: " + e);
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (session != null) session.finishIfRunning();
    }

    private class SessionClient implements TerminalSessionClient {
        @Override public void onTextChanged(TerminalSession s) { view.onScreenUpdated(); }
        @Override public void onTitleChanged(TerminalSession s) { }
        @Override public void onSessionFinished(TerminalSession s) { Toast.makeText(TerminalActivity.this, "Terminal বন্ধ হয়েছে", Toast.LENGTH_SHORT).show(); finish(); }
        @Override public void onCopyTextToClipboard(TerminalSession s, String text) {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("terminal", text));
        }
        @Override public void onPasteTextFromClipboard(TerminalSession s) { paste(); }
        @Override public void onBell(TerminalSession s) { }
        @Override public void onColorsChanged(TerminalSession s) { view.onScreenUpdated(); }
        @Override public void onTerminalCursorStateChange(boolean state) { }
        @Override public Integer getTerminalCursorStyle() { return null; }
        @Override public void logError(String tag, String m) { Log.e(tag, m); }
        @Override public void logWarn(String tag, String m) { Log.w(tag, m); }
        @Override public void logInfo(String tag, String m) { Log.i(tag, m); }
        @Override public void logDebug(String tag, String m) { Log.d(tag, m); }
        @Override public void logVerbose(String tag, String m) { Log.v(tag, m); }
        @Override public void logStackTraceWithMessage(String tag, String m, Exception e) { Log.e(tag, m, e); }
        @Override public void logStackTrace(String tag, Exception e) { Log.e(tag, "error", e); }
    }

    private class ViewClient implements TerminalViewClient {
        @Override public float onScale(float scale) {
            if (scale < 0.9f || scale > 1.1f) {
                textPx = Math.max(dp(8), Math.min(dp(32), textPx + (scale > 1f ? dp(1) : -dp(1))));
                view.setTextSize(textPx);
                return 1f;
            }
            return scale;
        }
        @Override public void onSingleTapUp(MotionEvent e) { showKeyboard(); }
        @Override public boolean shouldBackButtonBeMappedToEscape() { return false; }
        @Override public boolean shouldEnforceCharBasedInput() { return true; }
        @Override public boolean shouldUseCtrlSpaceWorkaround() { return false; }
        @Override public boolean isTerminalViewSelected() { return true; }
        @Override public void copyModeChanged(boolean copyMode) { }
        @Override public boolean onKeyDown(int keyCode, KeyEvent e, TerminalSession s) { return false; }
        @Override public boolean onKeyUp(int keyCode, KeyEvent e) { return false; }
        @Override public boolean onLongPress(MotionEvent event) { return false; }
        @Override public boolean readControlKey() { return ctrlOn; }
        @Override public boolean readAltKey() { return altOn; }
        @Override public boolean readShiftKey() { return false; }
        @Override public boolean readFnKey() { return false; }
        @Override public boolean onCodePoint(int codePoint, boolean ctrlDown, TerminalSession s) {
            if (ctrlOn || altOn) { ctrlOn = false; altOn = false; runOnUiThread(TerminalActivity.this::paintMods); }
            return false;
        }
        @Override public void onEmulatorSet() { }
        @Override public void logError(String tag, String m) { Log.e(tag, m); }
        @Override public void logWarn(String tag, String m) { Log.w(tag, m); }
        @Override public void logInfo(String tag, String m) { Log.i(tag, m); }
        @Override public void logDebug(String tag, String m) { Log.d(tag, m); }
        @Override public void logVerbose(String tag, String m) { Log.v(tag, m); }
        @Override public void logStackTraceWithMessage(String tag, String m, Exception e) { Log.e(tag, m, e); }
        @Override public void logStackTrace(String tag, Exception e) { Log.e(tag, "error", e); }
    }
}
