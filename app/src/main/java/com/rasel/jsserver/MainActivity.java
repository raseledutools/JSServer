package com.rasel.jsserver;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import org.json.JSONObject;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final int REQ_PICK = 1;
    private static final int REQ_NOTIF = 2;

    private static final int BG = 0xFF12292B, CARD = 0xFF1E3F42, ACCENT = 0xFFF4B942,
            FG = 0xFFEAF2F2, MUTED = 0xFF8FA9AB, DANGER = 0xFFE5646E;

    private SharedPreferences prefs;
    private TextView status;
    private EditText portEdit;
    private CheckBox tunnelCb;
    private CheckBox autoCb;
    private Button updBtn;
    private Updater.Release latest;
    private boolean latestNewer = false;
    private boolean pendingUpdateTap = false;
    private long lastUpdateCheck = 0;
    private LinearLayout listBox;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private String lastSig = "";
    private long startedAt = 0;

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            refresh();
            updateBtnText();
            h.postDelayed(this, 2000);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (!ChatActivity.unlocked && !getIntent().getBooleanExtra("update", false)) {
            startActivity(new Intent(this, ChatActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
            finish();
            return;
        }
        prefs = getSharedPreferences("js", MODE_PRIVATE);
        try {
            ServerStore.ensureBundled(this);
        } catch (Exception ignored) {
        }
        getWindow().setStatusBarColor(BG);

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(BG);
        LinearLayout root = vbox();
        root.setPadding(dp(16), dp(24), dp(16), dp(32));
        sv.addView(root);

        root.addView(text("JS Server", 26, FG, true));
        root.addView(text("ফোনেই .js সার্ভার চালান, Termux ছাড়া", 13, MUTED, false));
        root.addView(text("সংস্করণ " + Updater.installedName(this), 12, MUTED, false));

        status = text("", 15, FG, false);
        status.setPadding(dp(14), dp(14), dp(14), dp(14));
        status.setBackground(round(CARD, 14));
        status.setOnClickListener(v -> copyLink());
        LinearLayout.LayoutParams sp = lp();
        sp.topMargin = dp(16);
        root.addView(status, sp);

        updBtn = btn("", ACCENT, BG, v -> startUpdate());
        updBtn.setVisibility(View.GONE);
        LinearLayout.LayoutParams ubp = lp();
        ubp.topMargin = dp(8);
        root.addView(updBtn, ubp);

        LinearLayout portRow = hbox();
        portRow.setGravity(Gravity.CENTER_VERTICAL);
        portRow.addView(text("Port", 14, MUTED, false));
        portEdit = new EditText(this);
        portEdit.setInputType(InputType.TYPE_CLASS_NUMBER);
        portEdit.setText(prefs.getString("port", "3000"));
        portEdit.setTextColor(FG);
        portEdit.setMinEms(5);
        LinearLayout.LayoutParams pe = new LinearLayout.LayoutParams(-2, -2);
        pe.leftMargin = dp(10);
        portRow.addView(portEdit, pe);
        LinearLayout.LayoutParams prp = lp();
        prp.topMargin = dp(8);
        root.addView(portRow, prp);

        tunnelCb = new CheckBox(this);
        tunnelCb.setText("বাইরের লিংক চালু রাখুন (মোবাইল ডাটাতেও কাজ করবে)");
        tunnelCb.setTextColor(FG);
        tunnelCb.setTextSize(14);
        tunnelCb.setChecked(prefs.getBoolean("tunnel", true));
        LinearLayout.LayoutParams tcp = lp();
        tcp.topMargin = dp(4);
        root.addView(tunnelCb, tcp);

        final CheckBox remoteCb = new CheckBox(this);
        remoteCb.setText("ওয়েব পেজ থেকে দূর থেকে চালু (Firebase)");
        remoteCb.setTextColor(FG);
        remoteCb.setTextSize(14);
        remoteCb.setChecked(prefs.getBoolean("remote", false));
        LinearLayout.LayoutParams rcp = lp();
        rcp.topMargin = dp(4);
        root.addView(remoteCb, rcp);

        final EditText pinEdit = new EditText(this);
        pinEdit.setHint("PIN (পেজেও একই দিতে হবে)");
        pinEdit.setHintTextColor(MUTED);
        pinEdit.setTextColor(FG);
        pinEdit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        pinEdit.setText(prefs.getString("remote_pin", ""));
        root.addView(pinEdit, lp());

        remoteCb.setOnCheckedChangeListener((cb, on) -> {
            String pin = pinEdit.getText().toString().trim();
            if (on && pin.length() < 4) {
                toast("কমপক্ষে ৪ অক্ষরের PIN দিন");
                remoteCb.setChecked(false);
                return;
            }
            prefs.edit().putBoolean("remote", on).putString("remote_pin", pin).apply();
            Intent ri = new Intent(this, RemoteService.class);
            if (on) {
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(ri);
                else startService(ri);
            } else {
                startService(ri.setAction(RemoteService.ACTION_STOP));
            }
        });
        if (prefs.getBoolean("remote", false)) {
            Intent ri = new Intent(this, RemoteService.class);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(ri);
            else startService(ri);
        }

        autoCb = new CheckBox(this);
        autoCb.setText("Wi-Fi তে অটো আপডেট");
        autoCb.setTextColor(FG);
        autoCb.setTextSize(14);
        autoCb.setChecked(prefs.getBoolean("autoUpdate", true));
        autoCb.setOnCheckedChangeListener((btn, on) -> prefs.edit().putBoolean("autoUpdate", on).apply());
        root.addView(autoCb, lp());

        LinearLayout r1 = hbox();
        r1.addView(btn("＋ .js / .zip যোগ করুন", ACCENT, BG, v -> pick()), weight());
        r1.addView(btn("বন্ধ করুন", DANGER, Color.WHITE, v -> stopServer()), weight());
        LinearLayout.LayoutParams r1p = lp();
        r1p.topMargin = dp(8);
        root.addView(r1, r1p);

        LinearLayout r2 = hbox();
        r2.addView(btn("ব্রাউজারে খুলুন", CARD, FG, v -> openBrowser()), weight());
        r2.addView(btn("লগ", CARD, FG, v -> showLog()), weight());
        r2.addView(btn("ব্যাটারি", CARD, FG, v -> batterySettings()), weight());
        root.addView(r2, lp());

        LinearLayout r3 = hbox();
        r3.addView(btn("লিংক শেয়ার করুন", CARD, FG, v -> shareLink()), weight());
        r3.addView(btn("আপডেট খুঁজুন", CARD, FG, v -> checkUpdate(true)), weight());
        root.addView(r3, lp());

        LinearLayout r4 = hbox();
        r4.addView(btn("Telephone সার্ভার চালু (পেজে লিংক যাবে)", ACCENT, BG, v -> startTelephone()), weight());
        root.addView(r4, lp());

        LinearLayout r4b = hbox();
        r4b.addView(btn("← Telephone চ্যাটে ফিরুন", CARD, FG, v -> startActivity(new Intent(this, ChatActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP))), weight());
        root.addView(r4b, lp());

        LinearLayout r5 = hbox();
        r5.addView(btn("Google Drive যুক্ত করুন", CARD, FG, v -> driveConnect()), weight());
        r5.addView(btn("☁ Backup (সব Drive এ)", ACCENT, BG, v -> backupNow()), weight());
        root.addView(r5, lp());

        LinearLayout r6 = hbox();
        r6.addView(btn("☁ Backup (JSON + সব ফাইল Drive এ)", ACCENT, BG, v -> backupNow()), weight());
        root.addView(r6, lp());

        TextView t = text("আপনার সার্ভারগুলো", 14, MUTED, true);
        LinearLayout.LayoutParams tp = lp();
        tp.topMargin = dp(20);
        root.addView(t, tp);

        listBox = vbox();
        root.addView(listBox, lp());

        setContentView(sv);

        UpdateReceiver.schedule(this); // keep the background update check alive
        handleIntent(getIntent());

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_NOTIF);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    private void handleIntent(Intent in) {
        if (in != null && in.getBooleanExtra("update", false)) {
            in.removeExtra("update");
            pendingUpdateTap = true;
            checkUpdate(false);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        h.post(poll);
        if (System.currentTimeMillis() - lastUpdateCheck > 120000) checkUpdate(false);
    }

    @Override
    protected void onPause() {
        super.onPause();
        h.removeCallbacks(poll);
    }

    // ------------------------------------------------------------ actions

    private int port() {
        try {
            int p = Integer.parseInt(portEdit.getText().toString().trim());
            if (p >= 1024 && p <= 65535) return p;
        } catch (Exception ignored) {
        }
        toast("Port ১০২৪–৬৫৫৩৫ এর মধ্যে দিন, ৩০০০ ধরা হলো");
        portEdit.setText("3000");
        return 3000;
    }

    private void startServer(final String name) {
        final int port = port();
        final boolean tunnel = tunnelCb.isChecked();
        prefs.edit().putString("port", String.valueOf(port)).putBoolean("tunnel", tunnel).apply();
        File dir = ServerStore.dirOf(this, name);
        final String entry = ServerStore.findEntry(dir);
        if (entry == null) {
            toast("কোনো .js ফাইল পাওয়া যায়নি");
            return;
        }
        // always restart in a fresh process (Node can only start once per process)
        final boolean wasRunning = !prefs.getString("running", "").isEmpty();
        if (wasRunning) startService(new Intent(this, NodeService.class).setAction(NodeService.ACTION_STOP));
        h.postDelayed(() -> {
            Intent i = new Intent(this, NodeService.class)
                    .putExtra("name", name)
                    .putExtra("dir", dir.getAbsolutePath())
                    .putExtra("entry", entry)
                    .putExtra("port", port)
                    .putExtra("tunnel", tunnel);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
            prefs.edit().putString("running", name).putInt("runningPort", port).putBoolean("runningTunnel", tunnel).apply();
            startedAt = System.currentTimeMillis();
            lastSig = "";
            refresh();
        }, wasRunning ? 700 : 0);
    }

    private void stopServer() {
        startService(new Intent(this, NodeService.class).setAction(NodeService.ACTION_STOP));
        prefs.edit().putString("running", "").apply();
        startedAt = 0;
        lastSig = "";
        h.postDelayed(this::refresh, 900);
    }

    private void pick() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        startActivityForResult(i, REQ_PICK);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_PICK || res != RESULT_OK || data == null || data.getData() == null) return;
        final Uri uri = data.getData();
        io.execute(() -> {
            try {
                final String n = ServerStore.importUri(this, uri);
                runOnUiThread(() -> {
                    toast("যোগ হয়েছে: " + n);
                    lastSig = "";
                    refresh();
                });
            } catch (Exception e) {
                runOnUiThread(() -> toast("ব্যর্থ: " + e.getMessage()));
            }
        });
    }

    // Start the chat server with a public link and publish that link to the Telephone web page.
    private void startTelephone() {
        prefs.edit().putString("port", String.valueOf(port())).apply();
        Intent ri = new Intent(this, RemoteService.class).setAction(RemoteService.ACTION_START);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(ri);
        else startService(ri);
        toast("চালু হচ্ছে… লিংক তৈরি হলে পেজে চলে যাবে।");
    }

    // One-time Google login for Drive storage. Needs the "chat" server running; the login page is served by it.
    private void driveConnect() {
        String cfg = "";
        try {
            File dj = new File(ServerStore.dirOf(this, "chat"), "drive.json");
            if (dj.isFile()) {
                java.io.FileInputStream in = new java.io.FileInputStream(dj);
                java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                byte[] b = new byte[2048];
                int n;
                while ((n = in.read(b)) > 0) bo.write(b, 0, n);
                in.close();
                cfg = bo.toString("UTF-8");
            }
        } catch (Exception ignored) {
        }
        if (!cfg.contains("client_id")) {
            toast("drive.json নেই। GitHub secret DRIVE_JSON দিয়ে APK আবার build করুন।");
            return;
        }
        if (!"chat".equals(prefs.getString("running", ""))) {
            toast("আগে নিচের তালিকা থেকে chat সার্ভার চালু করুন।");
            return;
        }
        if (cfg.contains("refresh_token")) toast("Drive আগেই যুক্ত আছে। আবার লগইন করা হচ্ছে।");
        int p = prefs.getInt("runningPort", port());
        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("http://127.0.0.1:" + p + "/drive-setup")));
    }

    // "Backup": every file still on this phone goes to Drive, then the chat data (JSON) is saved there too.
    // The chat keeps working: it shows the media from Drive, so the phone is empty but the users notice nothing.
    private String localCall(String method, int p, String path) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + p + path).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(5000);
        c.setReadTimeout(15000);
        try (InputStream in = c.getInputStream()) {
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] b = new byte[2048];
            int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            return bo.toString("UTF-8");
        } finally {
            c.disconnect();
        }
    }

    private void backupNow() {
        if (!"chat".equals(prefs.getString("running", ""))) {
            toast("আগে chat সার্ভার চালু করুন।");
            return;
        }
        final int p = prefs.getInt("runningPort", port());
        final TextView tv = new TextView(this);
        tv.setPadding(dp(20), dp(16), dp(20), dp(8));
        tv.setTextSize(15);
        tv.setText("শুরু হচ্ছে…");
        final AlertDialog d = new AlertDialog.Builder(this).setTitle("☁ Backup").setView(tv)
                .setPositiveButton("বন্ধ করুন (পেছনে চলবে)", null).create();
        final boolean[] alive = {true};
        d.setOnDismissListener(x -> alive[0] = false);
        d.show();
        new Thread(() -> {
            try {
                long at0 = new JSONObject(localCall("POST", p, "/backup-now")).optLong("at", 0);
                while (alive[0]) {
                    Thread.sleep(1000);
                    final JSONObject o = new JSONObject(localCall("GET", p, "/backup-status"));
                    final boolean running = o.optBoolean("running");
                    final boolean finished = !running && o.optLong("at", 0) != at0;
                    final String step = o.optString("step");
                    final int total = o.optInt("total"), left = o.optInt("left"), local = o.optInt("local");
                    final String msg;
                    if (finished) {
                        msg = o.optBoolean("ok")
                                ? "✅ সব Drive এ গেছে।\nচ্যাট ডাটা (JSON) ও ফাইল Drive এ সেভ হয়েছে। ফোনে এখন মিডিয়া ফাইল: " + local + "টি।\nইউজাররা আগের মতোই সব দেখতে পারবে, Drive থেকে আসবে।"
                                : "❌ " + o.optString("msg", "হয়নি");
                    } else if ("json".equals(step)) {
                        msg = "চ্যাট ডাটা (JSON) Drive এ যাচ্ছে…";
                    } else if ("clean".equals(step)) {
                        msg = "ফোন পরিষ্কার হচ্ছে…";
                    } else {
                        msg = total == 0 ? "ফাইল দেখা হচ্ছে…" : "ফাইল Drive এ যাচ্ছে: " + (total - left) + " / " + total + "\n(বড় ভিডিও হলে সময় লাগবে)";
                    }
                    runOnUiThread(() -> {
                        tv.setText(msg);
                        if (finished) d.getButton(AlertDialog.BUTTON_POSITIVE).setText("ঠিক আছে");
                    });
                    if (finished) break;
                }
            } catch (Exception e) {
                runOnUiThread(() -> tv.setText("❌ সার্ভারের সাথে যোগাযোগ হয়নি। chat সার্ভার চালু আছে কি দেখুন।"));
            }
        }).start();
    }

    // "Backup": every file still on this phone goes to Drive, then the chat data (JSON) is saved there. The phone is left without media.
    private String localCall(String method, int port, String path) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + path).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(5000);
        c.setReadTimeout(20000);
        if ("POST".equals(method)) {
            c.setDoOutput(true);
            c.getOutputStream().close();
        }
        try (InputStream in = c.getInputStream()) {
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] b = new byte[4096];
            int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            return bo.toString("UTF-8");
        } finally {
            c.disconnect();
        }
    }

    private void backupNow() {
        if (!"chat".equals(prefs.getString("running", ""))) {
            toast("আগে chat সার্ভার চালু করুন।");
            return;
        }
        final int p = prefs.getInt("runningPort", port());
        final TextView msg = text("শুরু হচ্ছে…", 15, FG, false);
        msg.setPadding(dp(22), dp(14), dp(22), dp(6));
        final AtomicBoolean closed = new AtomicBoolean(false);
        AlertDialog dlg = new AlertDialog.Builder(this).setTitle("☁ Backup").setView(msg)
                .setPositiveButton("বন্ধ করুন", null).create();
        dlg.setOnDismissListener(d -> closed.set(true));
        dlg.show();
        new Thread(() -> {
            try {
                JSONObject st = new JSONObject(localCall("POST", p, "/backup-now"));
                if (!st.optBoolean("drive", false)) {
                    final String m = "❌ Drive যুক্ত নেই। আগে \"Google Drive যুক্ত করুন\" চাপুন।";
                    runOnUiThread(() -> msg.setText(m));
                    return;
                }
                while (!closed.get()) {
                    Thread.sleep(1000);
                    st = new JSONObject(localCall("GET", p, "/backup-status"));
                    String step = st.optString("step", "");
                    String text;
                    boolean done = "done".equals(step) && !st.optBoolean("running", false);
                    if (done) {
                        text = st.optBoolean("ok", false)
                                ? "✅ হয়ে গেছে।\nচ্যাটের JSON ও সব ফাইল Drive এ আছে।\nফোনে মিডিয়া বাকি: " + st.optInt("local", 0) + "টি ফাইল"
                                : "❌ সম্পূর্ণ হয়নি।\n" + st.optString("msg", "");
                    } else if ("json".equals(step)) {
                        text = "চ্যাটের JSON Drive এ সেভ হচ্ছে…";
                    } else if ("clean".equals(step)) {
                        text = "ফোন পরিষ্কার হচ্ছে…";
                    } else {
                        text = "ফাইল Drive এ যাচ্ছে…\nবাকি: " + st.optInt("left", 0) + " / মোট: " + st.optInt("total", 0);
                    }
                    final String shown = text;
                    runOnUiThread(() -> msg.setText(shown));
                    if (done) return;
                }
            } catch (Exception e) {
                final String m = "❌ সার্ভারের সাথে যোগাযোগ হয়নি। chat সার্ভার চালু আছে কি দেখুন।";
                runOnUiThread(() -> msg.setText(m));
            }
        }).start();
    }

    private void openBrowser() {
        int p = prefs.getInt("runningPort", port());
        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("http://127.0.0.1:" + p)));
    }

    private void batterySettings() {
        try {
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        } catch (Exception e) {
            startActivity(new Intent(Settings.ACTION_SETTINGS));
        }
        toast("JS Server খুঁজে \"Don't optimize\" / \"No restrictions\" দিন");
    }

    private void showLog() {
        String name = prefs.getString("running", "");
        if (name.isEmpty()) {
            List<String> l = ServerStore.list(this);
            if (l.isEmpty()) return;
            name = l.get(0);
        }
        String log = ServerStore.tail(ServerStore.logOf(this, name), 6000);
        TextView tv = text(log.isEmpty() ? "(লগ খালি)" : log, 12, FG, false);
        tv.setTextIsSelectable(true);
        tv.setPadding(dp(16), dp(12), dp(16), dp(12));
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        new AlertDialog.Builder(this).setTitle("লগ: " + name).setView(sv)
                .setPositiveButton("ঠিক আছে", null).show();
    }

    /** Public (tunnel) link written by the service, or null. */
    private String publicUrl() {
        try {
            String name = prefs.getString("running", "");
            if (name.isEmpty()) return null;
            File f = new File(new File(getFilesDir(), "tunnel"), name + ".url");
            if (!f.exists()) return null;
            String s = ServerStore.tail(f, 300).trim();
            return s.isEmpty() ? null : s;
        } catch (Exception e) {
            return null;
        }
    }

    private String bestLink() {
        String pub = publicUrl();
        if (pub != null) return pub;
        List<String> urls = urls(prefs.getInt("runningPort", 3000));
        return urls.isEmpty() ? null : urls.get(0).split(" ")[0];
    }

    private void copyLink() {
        String link = bestLink();
        if (link == null) return;
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText("link", link));
        toast("কপি হয়েছে: " + link);
    }

    private void shareLink() {
        String link = bestLink();
        if (link == null) return;
        Intent i = new Intent(Intent.ACTION_SEND);
        i.setType("text/plain");
        i.putExtra(Intent.EXTRA_TEXT, link);
        startActivity(Intent.createChooser(i, "লিংক শেয়ার করুন"));
    }

    // ------------------------------------------------------------ update

    private void checkUpdate(final boolean manual) {
        lastUpdateCheck = System.currentTimeMillis();
        Updater.check(this, (r, newer, err) -> {
            if (err != null) {
                if (manual) toast("আপডেট চেক ব্যর্থ: " + err);
                return;
            }
            latest = r;
            latestNewer = newer;
            updateBtnText();
            if (!newer && manual) toast("সর্বশেষ সংস্করণ চলছে (" + Updater.installedName(this) + ")");
            if (newer && pendingUpdateTap) {
                pendingUpdateTap = false;
                startUpdate();
            }
        });
    }

    private void updateBtnText() {
        if (updBtn == null) return;
        if (latest == null || !latestNewer) {
            updBtn.setVisibility(View.GONE);
            return;
        }
        int pct = Updater.downloadPercent(this);
        updBtn.setText(pct >= 0
                ? "ডাউনলোড হচ্ছে " + pct + "%…"
                : "⬆ নতুন সংস্করণ " + latest.name() + " — আপডেট করুন");
        updBtn.setVisibility(View.VISIBLE);
    }

    private void startUpdate() {
        if (latest == null || !latestNewer) return;
        if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
            } catch (Exception ignored) {
            }
            toast("এই অ্যাপকে অনুমতি দিয়ে ফিরে এসে আবার \"আপডেট করুন\" চাপুন");
            return;
        }
        Updater.startDownload(this, latest, true);
        toast("আপডেট ডাউনলোড শুরু হয়েছে");
        updateBtnText();
    }

    // ------------------------------------------------------------ state

    private void refresh() {
        final int p = prefs.getInt("runningPort", 3000);
        io.execute(() -> {
            final boolean up = isUp(p);
            runOnUiThread(() -> render(up, p));
        });
    }

    private boolean isUp(int p) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", p), 400);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void render(boolean up, int p) {
        String running = prefs.getString("running", "");
        boolean starting = !up && !running.isEmpty() && System.currentTimeMillis() - startedAt < 8000;
        StringBuilder sb = new StringBuilder();
        if (up) {
            sb.append("● চলছে");
            if (!running.isEmpty()) sb.append(" — ").append(running);
            if (prefs.getBoolean("runningTunnel", false)) {
                String pub = publicUrl();
                if (pub != null) sb.append("\n\n🌐 বাইরের লিংক (মোবাইল ডাটাতেও চলবে):\n").append(pub);
                else sb.append("\n\n🌐 বাইরের লিংক তৈরি হচ্ছে…");
            }
            sb.append("\n\nএকই WiFi-তে:");
            for (String u : urls(p)) sb.append("\n").append(u);
            sb.append("\n(ট্যাপ করলে লিংক কপি হবে)");
        } else if (starting) {
            sb.append("◌ চালু হচ্ছে…");
        } else if (!running.isEmpty()) {
            sb.append("○ বন্ধ — সার্ভার থেমে গেছে, \"লগ\" দেখুন");
        } else {
            sb.append("○ বন্ধ আছে");
        }
        status.setText(sb.toString());

        List<String> names = ServerStore.list(this);
        String sig = names + "|" + up + "|" + running;
        if (sig.equals(lastSig)) return;
        lastSig = sig;
        listBox.removeAllViews();
        for (final String n : names) {
            boolean isRunning = up && n.equals(running);
            LinearLayout row = hbox();
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(14), dp(8), dp(8), dp(8));
            row.setBackground(round(CARD, 12));
            TextView nm = text((isRunning ? "● " : "") + n, 15, isRunning ? ACCENT : FG, false);
            row.addView(nm, new LinearLayout.LayoutParams(0, -2, 1f));
            row.addView(btn(isRunning ? "রিস্টার্ট" : "চালু", ACCENT, BG, v -> startServer(n)), new LinearLayout.LayoutParams(-2, -2));
            row.addView(btn("মুছুন", BG, DANGER, v -> confirmDelete(n)), new LinearLayout.LayoutParams(-2, -2));
            LinearLayout.LayoutParams rp = lp();
            rp.topMargin = dp(8);
            listBox.addView(row, rp);
        }
        if (names.isEmpty()) listBox.addView(text("কোনো সার্ভার নেই। ওপরের বাটনে .js যোগ করুন।", 13, MUTED, false));
    }

    private void confirmDelete(final String name) {
        new AlertDialog.Builder(this)
                .setTitle("\"" + name + "\" মুছবেন?")
                .setMessage("এর সব ডাটা (মেসেজ, আপলোড করা ফাইল) চিরতরে মুছে যাবে।")
                .setPositiveButton("মুছুন", (d, w) -> {
                    if (name.equals(prefs.getString("running", ""))) stopServer();
                    ServerStore.deleteTree(ServerStore.dirOf(this, name));
                    lastSig = "";
                    refresh();
                })
                .setNegativeButton("না", null).show();
    }

    private List<String> urls(int p) {
        List<String> out = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        out.add("http://" + a.getHostAddress() + ":" + p);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        out.add("http://127.0.0.1:" + p + "  (এই ফোনে)");
        return out;
    }

    // ------------------------------------------------------------ view helpers

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    private LinearLayout vbox() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    private LinearLayout hbox() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        return l;
    }

    private LinearLayout.LayoutParams lp() {
        return new LinearLayout.LayoutParams(-1, -2);
    }

    private LinearLayout.LayoutParams weight() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, -2, 1f);
        p.rightMargin = dp(6);
        return p;
    }

    private GradientDrawable round(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(t.getTypeface(), android.graphics.Typeface.BOLD);
        return t;
    }

    private Button btn(String s, int bg, int fg, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextColor(fg);
        b.setTextSize(13);
        b.setBackground(round(bg, 10));
        b.setOnClickListener(l);
        return b;
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }
}
