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
            FG = 0xFFEAF2F2, MUTED = 0xFF8FA9AB, DANGER = 0xFFE5646E, OK = 0xFF4CD68A, FIELD = 0xFF173436;

    private SharedPreferences prefs;
    private TextView status;
    private TextView statusTitle;
    private EditText portEdit;
    private CheckBox tunnelCb;
    private CheckBox autoCb;
    private CheckBox shareBox;
    private TextView scrNote;
    private boolean syncScr = false;
    private Button updBtn;
    private Button modeSrv, modeOff, modeBoth;           // server / CCTV mode buttons
    private TextView modeNote;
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
        getWindow().setNavigationBarColor(BG);

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(BG);
        LinearLayout root = vbox();
        root.setPadding(dp(16), dp(24), dp(16), dp(32));
        sv.addView(root);

        // ---- header
        LinearLayout head = hbox();
        head.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout ht = vbox();
        ht.addView(text("JS Server", 26, FG, true));
        ht.addView(text("ফোনেই .js সার্ভার চালান, Termux ছাড়া", 13, MUTED, false));
        head.addView(ht, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView ver = text("v" + Updater.installedName(this), 12, ACCENT, true);
        ver.setPadding(dp(12), dp(5), dp(12), dp(5));
        ver.setBackground(round(CARD, 20));
        head.addView(ver);
        root.addView(head, lp());

        // ---- status card (tap = copy link)
        LinearLayout sc = vbox();
        sc.setPadding(dp(16), dp(14), dp(16), dp(14));
        sc.setBackground(round(CARD, 16));
        sc.setOnClickListener(v -> copyLink());
        statusTitle = text("", 17, FG, true);
        status = text("", 13, MUTED, false);
        status.setLineSpacing(0, 1.15f);
        sc.addView(statusTitle, lp());
        LinearLayout.LayoutParams stp = lp();
        stp.topMargin = dp(6);
        sc.addView(status, stp);
        root.addView(sc, top(16));

        updBtn = btn("", ACCENT, BG, v -> startUpdate());
        updBtn.setVisibility(View.GONE);
        root.addView(updBtn, top(10));

        // ---- settings card
        root.addView(section("সেটিংস"), top(22));
        LinearLayout set = vbox();
        set.setPadding(dp(16), dp(12), dp(16), dp(12));
        set.setBackground(round(CARD, 16));

        LinearLayout portRow = hbox();
        portRow.setGravity(Gravity.CENTER_VERTICAL);
        portRow.addView(text("Port", 14, FG, false), new LinearLayout.LayoutParams(0, -2, 1f));
        portEdit = field("3000");
        portEdit.setInputType(InputType.TYPE_CLASS_NUMBER);
        portEdit.setText(prefs.getString("port", "3000"));
        portEdit.setGravity(Gravity.CENTER);
        portRow.addView(portEdit, new LinearLayout.LayoutParams(dp(96), -2));
        set.addView(portRow, lp());

        tunnelCb = check("বাইরের লিংক চালু রাখুন (মোবাইল ডাটাতেও কাজ করবে)");
        tunnelCb.setChecked(prefs.getBoolean("tunnel", true));
        set.addView(tunnelCb, top(6));

        final CheckBox remoteCb = check("ওয়েব পেজ থেকে দূর থেকে চালু (Firebase)");
        remoteCb.setChecked(prefs.getBoolean("remote", false));
        set.addView(remoteCb, top(2));

        final EditText pinEdit = field("Server পাসওয়ার্ড = Controller PIN (ডিফল্ট 1111)");
        pinEdit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        pinEdit.setText(ServerPass.get(this));
        set.addView(pinEdit, top(6));

        remoteCb.setOnCheckedChangeListener((cb, on) -> {
            String pin = pinEdit.getText().toString().trim();
            if (pin.isEmpty()) pin = ServerPass.DEFAULT;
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

        set.addView(btn("পাসওয়ার্ড সেভ করুন", CARD, ACCENT, v -> {
            String np = pinEdit.getText().toString().trim();
            if (np.length() < 4) { toast("কমপক্ষে ৪ অক্ষরের পাসওয়ার্ড দিন"); return; }
            ServerPass.set(this, np);
            toast("সেভ হয়েছে। Controller এও এই নম্বর দিতে হবে");
        }), top(6));

        // ---- remote screen: controller sees this screen live / touches it (both off until switched on here)
        final CheckBox shareCb = check("স্ক্রিন শেয়ার (Controller লাইভ দেখবে)");
        shareBox = shareCb;
        syncScr = true;
        shareCb.setChecked(prefs.getBoolean("scr_share", false) && ScreenShareService.running());
        syncScr = false;
        scrNote = text("", 12, DANGER, false);
        scrNote.setVisibility(View.GONE);
        final CheckBox inputCb = check("Controller কে ইনপুট দিতে দিন (টাচ, টাইপ, Back/Home)");
        inputCb.setChecked(prefs.getBoolean("scr_input", false) && ControlAccessibilityService.enabled());
        final CheckBox dimCb = check("ডিসপ্লে অফ রাখুন (স্ক্রিন কালো দেখাবে, তবু সব কাজ চলবে)");
        dimCb.setChecked(prefs.getBoolean("scr_dim", false));
        set.addView(shareCb, top(10));
        set.addView(scrNote, top(2));
        set.addView(inputCb, top(2));
        set.addView(dimCb, top(2));
        dimCb.setOnCheckedChangeListener((cb, on) -> {
            if (on && !ControlAccessibilityService.enabled()) {
                prefs.edit().putBoolean("scr_dim", false).apply();
                dimCb.setChecked(false);
                toast("আগে Accessibility তে \"JS Server Remote Control\" চালু করুন");
                startActivity(new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS));
                return;
            }
            prefs.edit().putBoolean("scr_dim", on).apply();
            ControlAccessibilityService.setDim(on && (prefs.getBoolean("scr_share", false) || prefs.getBoolean("scr_input", false)));
        });
        shareCb.setOnCheckedChangeListener((cb, on) -> {
            if (syncScr) return;
            prefs.edit().putString("scr_err", "").apply();
            prefs.edit().putBoolean("scr_share", on).apply();
            if (on) {
                startActivity(new Intent(this, ScreenShareActivity.class));          // Android asks for permission, then the service starts
            } else if (prefs.getBoolean("scr_input", false)) {
                ScreenShareService.start(this, 0, null);                              // input stays: restart without capture
            } else {
                ScreenShareService.stopAll(this);
            }
        });
        inputCb.setOnCheckedChangeListener((cb, on) -> {
            if (on && !ControlAccessibilityService.enabled()) {
                prefs.edit().putBoolean("scr_input", false).apply();
                inputCb.setChecked(false);
                toast("Accessibility তে \"JS Server Remote Control\" চালু করে ফিরে এসে আবার টিক দিন");
                startActivity(new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS));
                return;
            }
            prefs.edit().putBoolean("scr_input", on).apply();
            if (on) {
                ScreenShareService.start(this, 0, null);
            } else if (!prefs.getBoolean("scr_share", false)) {
                ScreenShareService.stopAll(this);
            } else {
                ScreenShareService.start(this, 0, null);                              // refresh the report
            }
        });

        autoCb = check("Wi-Fi তে অটো আপডেট");
        autoCb.setChecked(prefs.getBoolean("autoUpdate", true));
        autoCb.setOnCheckedChangeListener((btn, on) -> prefs.edit().putBoolean("autoUpdate", on).apply());
        set.addView(autoCb, top(2));
        root.addView(set, lp());

        // ---- server / CCTV mode: only server (CCTV off) / everything off / server + CCTV both on
        root.addView(section("সার্ভার ও CCTV"), top(22));
        modeSrv = btn("🖥 শুধু সার্ভার চালু (CCTV বন্ধ)", CARD, FG, v -> setCctvMode(1));
        modeOff = btn("⏻ সার্ভার বন্ধ (CCTV-ও বন্ধ)", CARD, FG, v -> setCctvMode(0));
        modeBoth = btn("🖥📹 সার্ভার + CCTV দুটোই চালু", CARD, FG, v -> setCctvMode(2));
        modeNote = text("", 12, MUTED, false);
        root.addView(modeSrv, lp());
        root.addView(modeOff, top(8));
        root.addView(modeBoth, top(8));
        root.addView(modeNote, top(6));

        // ---- actions
        root.addView(section("অ্যাকশন"), top(22));
        root.addView(btn("Telephone সার্ভার চালু (পেজে লিংক যাবে)", ACCENT, BG, v -> startTelephone()), lp());
        root.addView(btn("＋ .js / .zip যোগ করুন", CARD, ACCENT, v -> pick()), top(8));
        root.addView(btn("← Telephone চ্যাটে ফিরুন", CARD, FG, v -> startActivity(new Intent(this, ChatActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP))), top(8));

        root.addView(section("টুলস"), top(22));
        root.addView(pair(btn("ব্রাউজারে খুলুন", CARD, FG, v -> openBrowser()), btn("লগ", CARD, FG, v -> showLog())), lp());
        root.addView(pair(btn("লিংক শেয়ার", CARD, FG, v -> shareLink()), btn("ব্যাটারি", CARD, FG, v -> batterySettings())), top(8));
        root.addView(pair(btn("Google Drive যুক্ত", CARD, FG, v -> driveConnect()), btn("আপডেট খুঁজুন", CARD, FG, v -> checkUpdate(true))), top(8));
        root.addView(btn("☁ Backup (JSON + সব ফাইল Drive এ)", CARD, ACCENT, v -> backupNow()), top(8));
        root.addView(btn("■ সব সার্ভার বন্ধ করুন", DANGER, Color.WHITE, v -> stopServer()), top(8));

        root.addView(section("আপনার সার্ভারগুলো"), top(22));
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
        if (shareBox != null) {                       // the real state may differ from the tick (permission refused, service stopped, error)
            syncScr = true;
            shareBox.setChecked(prefs.getBoolean("scr_share", false) && ScreenShareService.running());
            syncScr = false;
            String er = prefs.getString("scr_err", "");
            scrNote.setText(er.isEmpty() ? "" : "স্ক্রিন শেয়ার চালু হয়নি: " + er);
            scrNote.setVisibility(er.isEmpty() ? View.GONE : View.VISIBLE);
        }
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
        final int want = port();
        final boolean tunnel = tunnelCb.isChecked();
        File dir = ServerStore.dirOf(this, name);
        final String entry = ServerStore.findEntry(dir);
        if (entry == null) {
            toast("কোনো .js ফাইল পাওয়া যায়নি");
            return;
        }
        if (Slots.slotOf(this, name) < 0 && Slots.allocate(this, name) < 0) {
            toast("একসাথে সর্বোচ্চ " + Slots.MAX + "টি সার্ভার চলে। আগে একটা বন্ধ করুন।");
            return;
        }
        // several servers can run together, each needs its own port
        final int port = Slots.freePort(this, name, want);
        if (port != want) {
            portEdit.setText(String.valueOf(port));
            toast("Port " + want + " অন্য সার্ভার ব্যবহার করছে, " + port + " দেওয়া হলো");
        }
        prefs.edit().putString("port", String.valueOf(port)).putBoolean("tunnel", tunnel).apply();
        // only THIS server is restarted (fresh process: Node can only start once per process); the others keep running
        final boolean wasRunning = Slots.stop(this, name);
        h.postDelayed(() -> {
            Slots.start(this, name, dir, entry, port, tunnel);
            prefs.edit().putString("running", name).putInt("runningPort", port).putBoolean("runningTunnel", tunnel).apply();
            startedAt = System.currentTimeMillis();
            lastSig = "";
            refresh();
        }, wasRunning ? 700 : 0);
    }

    /** Server / CCTV mode: 0 = everything off, 1 = server on + CCTV off, 2 = server and CCTV both on. */
    private void setCctvMode(final int mode) {
        if (mode == 0) {
            stopCctv();
            stopServer();
            toast("সার্ভার ও CCTV বন্ধ");
            return;
        }
        io.execute(() -> {
            final boolean up = Slots.slotOf(this, "chat") >= 0 && Slots.portOpen(Slots.portOf(this, "chat", 0));
            runOnUiThread(() -> {
                if (!up) startTelephone();
                if (mode == 1) {
                    stopCctv();
                    toast("সার্ভার চালু, CCTV বন্ধ");
                } else {
                    toast(up ? "CCTV চালু হচ্ছে…" : "সার্ভার চালু হচ্ছে, তারপর CCTV…");
                    h.postDelayed(this::startCctv, up ? 300 : 7000);       // the camera needs the server to be there first
                }
                h.postDelayed(this::refresh, 1200);
            });
        });
    }

    private void stopCctv() {
        try {
            startService(new Intent(this, CameraService.class).setAction(CameraService.ACTION_STOP));
        } catch (Throwable ignored) {
        }
    }

    private void startCctv() {
        if (CameraService.running) return;
        try {
            startActivity(new Intent(this, CamStartActivity.class).putExtra("front", false).putExtra("rtc", true));
        } catch (Throwable e) {
            toast("CCTV চালু করা যায়নি");
        }
    }

    /** Stops every running server. */
    private void stopServer() {
        Slots.stopAll(this);
        prefs.edit().putString("running", "").apply();
        startedAt = 0;
        lastSig = "";
        h.postDelayed(this::refresh, 900);
    }

    /** Stops one server, the others keep running. */
    private void stopServer(String name) {
        Slots.stop(this, name);
        if (name.equals(prefs.getString("running", ""))) prefs.edit().putString("running", "").apply();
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
        if (Slots.slotOf(this, "chat") < 0) {
            toast("আগে নিচের তালিকা থেকে chat সার্ভার চালু করুন।");
            return;
        }
        if (cfg.contains("refresh_token")) toast("Drive আগেই যুক্ত আছে। আবার লগইন করা হচ্ছে।");
        int p = Slots.portOf(this, "chat", port());
        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("http://127.0.0.1:" + p + "/drive-setup")));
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
        if (Slots.slotOf(this, "chat") < 0) {
            toast("আগে chat সার্ভার চালু করুন।");
            return;
        }
        final int p = Slots.portOf(this, "chat", port());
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
        return publicUrl(prefs.getString("running", ""));
    }

    private String publicUrl(String name) {
        try {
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
        io.execute(() -> {
            final java.util.LinkedHashMap<String, Boolean> up = new java.util.LinkedHashMap<>();
            for (String n : Slots.names(this)) up.put(n, Slots.portOpen(Slots.portOf(this, n, 0)));
            runOnUiThread(() -> render(up));
        });
    }

    private void render(java.util.Map<String, Boolean> up) {
        boolean starting = System.currentTimeMillis() - startedAt < 8000;
        int live = 0;
        for (boolean v : up.values()) if (v) live++;
        StringBuilder sb = new StringBuilder();
        for (java.util.Map.Entry<String, Boolean> e : up.entrySet()) {
            String n = e.getKey();
            int p = Slots.portOf(this, n, 0);
            if (sb.length() > 0) sb.append("\n\n");
            if (e.getValue()) {
                sb.append("● ").append(n).append("  ·  port ").append(p);
                if (Slots.tunnelOf(this, n)) {
                    String pub = publicUrl(n);
                    sb.append("\n🌐 ").append(pub != null ? pub : "বাইরের লিংক তৈরি হচ্ছে…");
                }
                for (String u : urls(p)) sb.append("\n").append(u);
            } else if (starting) {
                sb.append("◌ ").append(n).append(" চালু হচ্ছে…");
            } else {
                sb.append("○ ").append(n).append(" থেমে গেছে, \"লগ\" দেখুন");
            }
        }
        if (up.isEmpty()) {
            statusTitle.setText("○ কোনো সার্ভার চলছে না");
            statusTitle.setTextColor(FG);
            status.setText("নিচের তালিকা থেকে \"চালু\" চাপুন।");
        } else {
            statusTitle.setText(live > 0 ? "● " + live + "টি সার্ভার চলছে" : (starting ? "◌ চালু হচ্ছে…" : "○ সার্ভার থেমে গেছে"));
            statusTitle.setTextColor(live > 0 ? OK : FG);
            status.setText(sb.toString() + (live > 0 ? "\n\n(কার্ডে ট্যাপ করলে লিংক কপি হবে)" : ""));
        }

        boolean srvUp = Boolean.TRUE.equals(up.get("chat")), camUp = CameraService.running;
        styleMode(modeSrv, srvUp && !camUp);
        styleMode(modeOff, !srvUp && !camUp);
        styleMode(modeBoth, srvUp && camUp);
        if (modeNote != null) modeNote.setText("এখন: " + (srvUp ? "সার্ভার চালু" : "সার্ভার বন্ধ") + " · " + (camUp ? "CCTV চালু" : "CCTV বন্ধ"));

        List<String> names = ServerStore.list(this);
        String sig = names + "|" + up + "|" + starting;
        if (sig.equals(lastSig)) return;
        lastSig = sig;
        listBox.removeAllViews();
        for (final String n : names) {
            boolean isRunning = Boolean.TRUE.equals(up.get(n));
            LinearLayout row = hbox();
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(14), dp(10), dp(10), dp(10));
            row.setBackground(round(CARD, 14));
            LinearLayout info = vbox();
            info.addView(text((isRunning ? "● " : "○ ") + n, 15, isRunning ? OK : FG, true));
            info.addView(text(isRunning ? "port " + Slots.portOf(this, n, 0) + " · চলছে" : "বন্ধ", 12, MUTED, false));
            row.addView(info, new LinearLayout.LayoutParams(0, -2, 1f));
            row.addView(chip(isRunning ? "রিস্টার্ট" : "চালু", ACCENT, BG, v -> startServer(n)), chipLp());
            if (isRunning) row.addView(chip("বন্ধ", BG, DANGER, v -> stopServer(n)), chipLp());
            row.addView(chip("মুছুন", BG, DANGER, v -> confirmDelete(n)), chipLp());
            listBox.addView(row, top(8));
        }
        if (names.isEmpty()) listBox.addView(text("কোনো সার্ভার নেই। ওপরের \"＋ .js / .zip যোগ করুন\" চাপুন।", 13, MUTED, false));
    }

    private void confirmDelete(final String name) {
        new AlertDialog.Builder(this)
                .setTitle("\"" + name + "\" মুছবেন?")
                .setMessage("এর সব ডাটা (মেসেজ, আপলোড করা ফাইল) চিরতরে মুছে যাবে।")
                .setPositiveButton("মুছুন", (d, w) -> {
                    if (Slots.slotOf(this, name) >= 0) stopServer(name);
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
        b.setTextSize(14);
        b.setTypeface(b.getTypeface(), android.graphics.Typeface.BOLD);
        b.setMinHeight(dp(48));
        b.setMinimumHeight(dp(48));
        b.setPadding(dp(14), dp(8), dp(14), dp(8));
        b.setStateListAnimator(null);
        b.setBackground(ripple(bg, 12));
        b.setOnClickListener(l);
        return b;
    }

    private void styleMode(Button b, boolean on) {
        if (b == null) return;
        b.setBackground(ripple(on ? ACCENT : CARD, 12));
        b.setTextColor(on ? BG : FG);
    }

    /** small button for the server rows */
    private Button chip(String s, int bg, int fg, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextColor(fg);
        b.setTextSize(12.5f);
        b.setMinHeight(dp(36));
        b.setMinimumHeight(dp(36));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(12), 0, dp(12), 0);
        b.setStateListAnimator(null);
        b.setBackground(ripple(bg, 10));
        b.setOnClickListener(l);
        return b;
    }

    private LinearLayout.LayoutParams chipLp() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-2, dp(36));
        p.leftMargin = dp(6);
        return p;
    }

    private android.graphics.drawable.Drawable ripple(int color, int radiusDp) {
        return new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x33FFFFFF), round(color, radiusDp), null);
    }

    private LinearLayout.LayoutParams top(int topDp) {
        LinearLayout.LayoutParams p = lp();
        p.topMargin = dp(topDp);
        return p;
    }

    private TextView section(String s) {
        TextView t = text(s.toUpperCase(), 12, MUTED, true);
        t.setLetterSpacing(0.08f);
        t.setPadding(dp(4), 0, 0, dp(8));
        return t;
    }

    private EditText field(String hint) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setHintTextColor(MUTED);
        e.setTextColor(FG);
        e.setTextSize(14);
        e.setSingleLine(true);
        e.setPadding(dp(12), dp(10), dp(12), dp(10));
        e.setBackground(round(FIELD, 10));
        return e;
    }

    private CheckBox check(String label) {
        CheckBox c = new CheckBox(this);
        c.setText(label);
        c.setTextColor(FG);
        c.setTextSize(14);
        c.setButtonTintList(android.content.res.ColorStateList.valueOf(ACCENT));
        return c;
    }

    /** two buttons side by side with a gap */
    private LinearLayout pair(View a, View b) {
        LinearLayout r = hbox();
        LinearLayout.LayoutParams pa = new LinearLayout.LayoutParams(0, -2, 1f);
        pa.rightMargin = dp(4);
        LinearLayout.LayoutParams pb = new LinearLayout.LayoutParams(0, -2, 1f);
        pb.leftMargin = dp(4);
        r.addView(a, pa);
        r.addView(b, pb);
        return r;
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }
}
