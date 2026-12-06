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
import android.widget.Switch;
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
    private Switch tunnelCb;
    private Switch autoCb;
    private Switch shareBox;
    private ScrollView sv;
    private LinearLayout body;
    private String page = "home";
    private boolean ready = false;                      // UI is built (false while the native password is asked)
    private static volatile boolean nativeAuth = false; // password accepted in native-UI mode
    private TextView badgeServer, badgeScreen, badgeUpdate;
    private final java.util.HashMap<String, LinearLayout> pages = new java.util.HashMap<>();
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
            updateBadges();
            h.postDelayed(this, 2000);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (!ChatActivity.unlocked && !nativeAuth && !getIntent().getBooleanExtra("update", false)) {
            if (!getSharedPreferences("js", MODE_PRIVATE).getBoolean("ui_native", false)) {
                startActivity(new Intent(this, ChatActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
                finish();
                return;
            }
            // native-UI mode: ask the server password here instead of in the web view
            getWindow().setStatusBarColor(BG);
            getWindow().setNavigationBarColor(BG);
            View blank = new View(this);
            blank.setBackgroundColor(BG);
            setContentView(blank);
            askNativePassword();
            return;
        }
        prefs = getSharedPreferences("js", MODE_PRIVATE);
        try {
            ServerStore.ensureBundled(this);
        } catch (Exception ignored) {
        }
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);

        sv = new ScrollView(this);
        sv.setBackgroundColor(BG);
        sv.setFillViewport(true);
        body = vbox();
        body.setPadding(dp(16), dp(24), dp(16), dp(32));
        sv.addView(body);

        // ================= HOME =================
        LinearLayout home = vbox();
        pages.put("home", home);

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
        home.addView(head, lp());

        // status card (tap = copy link)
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
        home.addView(sc, top(16));

        updBtn = btn("", ACCENT, BG, v -> startUpdate());
        updBtn.setVisibility(View.GONE);
        home.addView(updBtn, top(10));

        // whole-app UI mode: native (this screen) or the web view
        home.addView(section("অ্যাপের UI"), top(22));
        LinearLayout cUi = card();
        final Switch nativeCb = toggleRow(cUi, "নেটিভ UI (পুরো অ্যাপ)", "বন্ধ করলে পুরো অ্যাপ আগের ওয়েব ভিউ সিস্টেমে ফিরবে");
        nativeCb.setChecked(prefs.getBoolean("ui_native", false));
        nativeCb.setOnCheckedChangeListener((cb, on) -> {
            prefs.edit().putBoolean("ui_native", on).apply();
            if (!on) {
                nativeAuth = false;
                startActivity(new Intent(this, ChatActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
                finish();
            } else {
                toast("নেটিভ UI চালু। এখন থেকে অ্যাপ আইকনে চাপলে এই স্ক্রিন খুলবে");
            }
        });
        cUi.addView(divider());
        cUi.addView(navRow("💬", "চ্যাট, কল ও মিডিয়া", "ওয়েব ভিউতে খোলে (এগুলো এখনো নেটিভ নয়)", null,
                () -> startActivity(new Intent(this, ChatActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP))));
        home.addView(cUi, lp());

        // quick control: server / CCTV mode
        home.addView(section("দ্রুত নিয়ন্ত্রণ"), top(22));
        modeSrv = btn("🖥 শুধু সার্ভার চালু (CCTV বন্ধ)", CARD, FG, v -> setCctvMode(1));
        modeOff = btn("⏻ সার্ভার বন্ধ (CCTV-ও বন্ধ)", CARD, FG, v -> setCctvMode(0));
        modeBoth = btn("🖥📹 সার্ভার + CCTV দুটোই চালু", CARD, FG, v -> setCctvMode(2));
        modeNote = text("", 12, MUTED, false);
        home.addView(modeSrv, lp());
        home.addView(modeOff, top(8));
        home.addView(modeBoth, top(8));
        home.addView(modeNote, top(6));

        // navigation to the separate pages
        home.addView(section("সেটিংস"), top(22));
        LinearLayout nav1 = card();
        badgeServer = badge();
        nav1.addView(navRow("🌐", "সার্ভার ও নেটওয়ার্ক", "Port, বাইরের লিংক, রিমোট চালু, পাসওয়ার্ড", badgeServer, () -> showPage("server")));
        nav1.addView(divider());
        badgeScreen = badge();
        nav1.addView(navRow("🖥", "রিমোট স্ক্রিন", "স্ক্রিন শেয়ার, টাচ ইনপুট, ডিসপ্লে অফ", badgeScreen, () -> showPage("screen")));
        nav1.addView(divider());
        badgeUpdate = badge();
        nav1.addView(navRow("🔄", "আপডেট ও ব্যাকআপ", "অটো আপডেট, Google Drive, Backup", badgeUpdate, () -> showPage("update")));
        home.addView(nav1, lp());

        home.addView(section("আরও"), top(22));
        LinearLayout nav2 = card();
        nav2.addView(navRow("📂", "আপনার সার্ভারগুলো", "চালু/বন্ধ, ফাইল যোগ, Telephone সার্ভার", null, () -> showPage("servers")));
        nav2.addView(divider());
        nav2.addView(navRow("🧰", "টুলস", "ব্রাউজার, লগ, লিংক শেয়ার, ব্যাটারি", null, () -> showPage("tools")));
        home.addView(nav2, lp());

        home.addView(btn("← Telephone চ্যাটে ফিরুন", CARD, FG, v -> startActivity(new Intent(this, ChatActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP))), top(18));

        // ================= PAGE: server & network =================
        LinearLayout pServer = newPage("server", "সার্ভার ও নেটওয়ার্ক");
        pServer.addView(section("কানেকশন"), top(8));
        LinearLayout c1 = card();

        LinearLayout portRow = hbox();
        portRow.setGravity(Gravity.CENTER_VERTICAL);
        portRow.addView(text("Port", 14, FG, false), new LinearLayout.LayoutParams(0, -2, 1f));
        portEdit = field("3000");
        portEdit.setInputType(InputType.TYPE_CLASS_NUMBER);
        portEdit.setText(prefs.getString("port", "3000"));
        portEdit.setGravity(Gravity.CENTER);
        portRow.addView(portEdit, new LinearLayout.LayoutParams(dp(96), -2));
        c1.addView(portRow, lp());
        c1.addView(divider());

        tunnelCb = toggleRow(c1, "বাইরের লিংক", "মোবাইল ডাটাতেও কাজ করবে");
        tunnelCb.setChecked(prefs.getBoolean("tunnel", true));
        c1.addView(divider());

        final Switch remoteCb = toggleRow(c1, "🔑 মাস্টার চাবি (এই ফোন সার্ভার)", "হাতে একবার অন না করলে Controller কিছুই করতে পারবে না");
        remoteSw = remoteCb;
        syncRemote = true;
        remoteCb.setChecked(RemoteArm.isArmed(this));
        syncRemote = false;
        pServer.addView(c1, lp());

        pServer.addView(section("পাসওয়ার্ড"), top(20));
        LinearLayout c2 = card();
        final EditText nameEdit = field("সার্ভারের নাম (যেমন: দোকান-১)");
        nameEdit.setText(ServerPass.name(this));
        c2.addView(nameEdit, lp());
        final EditText pinEdit = field("Server পাসওয়ার্ড = Controller PIN (ডিফল্ট 1111)");
        pinEdit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        pinEdit.setText(ServerPass.get(this));
        c2.addView(pinEdit, lp());
        c2.addView(btn("নাম ও পাসওয়ার্ড সেভ করুন", BG, ACCENT, v -> {
            String np = pinEdit.getText().toString().trim();
            String nn = nameEdit.getText().toString().trim();
            if (nn.isEmpty()) { toast("সার্ভারের একটা নাম দিন"); return; }
            if (np.length() < 4) { toast("কমপক্ষে ৪ অক্ষরের পাসওয়ার্ড দিন"); return; }
            String oldSid = ServerPass.sid(this);
            ServerPass.set(this, np);
            ServerPass.setName(this, nn);
            String newSid = ServerPass.sid(this);
            startService(new Intent(this, RemoteService.class).setAction(RemoteService.ACTION_REBIND).putExtra("old", oldSid.equals(newSid) ? "" : oldSid));
            toast("সেভ হয়েছে। Controller এ এই পাসওয়ার্ড দিলেই এই সার্ভারে যুক্ত হবে");
        }), top(10));
        pServer.addView(c2, lp());

        pServer.addView(section("কন্ট্রোলার নম্বর"), top(20));
        LinearLayout cc = card();
        ctlBox = vbox();
        cc.addView(ctlBox, lp());
        final EditText ctlName = field("নাম (যেমন: আব্বু)");
        cc.addView(ctlName, top(10));
        final EditText ctlNum = field("নম্বর (যেমন: 01XXXXXXXXX)");
        ctlNum.setInputType(InputType.TYPE_CLASS_PHONE);
        cc.addView(ctlNum, top(8));
        cc.addView(btn("➕ কন্ট্রোলার যোগ করুন", BG, ACCENT, v -> {
            String num = ctlNum.getText().toString().trim();
            if (num.replaceAll("\\D", "").length() < 6) { toast("সঠিক নম্বর দিন"); return; }
            try {
                JSONObject a = new JSONObject().put("num", num).put("name", ctlName.getText().toString().trim());
                ctlCall(new JSONObject().put("add", a));
                ctlNum.setText("");
                ctlName.setText("");
            } catch (Exception e) { toast("সমস্যা হয়েছে"); }
        }), top(10));
        cc.addView(text("একাধিক নম্বর দেওয়া যাবে। এই নম্বর দিয়ে চ্যাটে লগইন করলে সে কন্ট্রোলার হবে: CCTV গ্রুপ (আগের সব মেসেজসহ), CCTV কন্ট্রোল, স্ক্রিন ও সেটিং পাবে। এখানে না দেওয়া নম্বর কন্ট্রোলার হতে পারে না।", 12, MUTED, false), top(8));
        pServer.addView(cc, lp());
        ctlCall(null);

        remoteCb.setOnCheckedChangeListener((cb, on) -> {
            if (syncRemote) return;
            if (!on) {
                RemoteArm.setArmed(this, false);
                prefs.edit().putBoolean("remote", false).apply();
                if (!RemoteArm.isKeyRemoteOk(this)) startService(new Intent(this, RemoteService.class).setAction(RemoteService.ACTION_STOP));
                updateBadges();
                return;
            }
            final String pin0 = pinEdit.getText().toString().trim();
            final String pin = pin0.isEmpty() ? ServerPass.DEFAULT : pin0;
            if (pin.length() < 4) {
                toast("কমপক্ষে ৪ অক্ষরের PIN দিন");
                setRemoteSwitch(false);
                return;
            }
            new AlertDialog.Builder(this)
                    .setTitle("🔑 মাস্টার চাবি")
                    .setMessage("এই ফোনই সার্ভার ফোন হবে। শুধু এই ফোন Controller এর চালু/বন্ধ নির্দেশ মানবে। আগে চাবি দেওয়া অন্য কোনো ফোন থাকলে সেটা নিজে থেকে বন্ধ হয়ে যাবে।\n\nএই ফোনেই কি সার্ভার চালাতে চান?")
                    .setPositiveButton("হ্যাঁ, চালু করুন", (d, w) -> {
                        String oldSid = ServerPass.sid(this);
                        ServerPass.set(this, pin);
                        if (!oldSid.equals(ServerPass.sid(this))) startService(new Intent(this, RemoteService.class).setAction(RemoteService.ACTION_REBIND).putExtra("old", oldSid));
                        RemoteArm.setArmed(this, true);
                        Intent ri = new Intent(this, RemoteService.class).setAction(RemoteService.ACTION_ARM);
                        if (Build.VERSION.SDK_INT >= 26) startForegroundService(ri);
                        else startService(ri);
                        updateBadges();
                        askBatteryExemption();
                    })
                    .setNegativeButton("বাতিল", (d, w) -> setRemoteSwitch(false))
                    .setOnCancelListener(d -> setRemoteSwitch(false))
                    .show();
        });
        if (RemoteArm.isArmed(this) || RemoteArm.isKeyRemoteOk(this)) {
            Intent ri = new Intent(this, RemoteService.class);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(ri);
            else startService(ri);
        }

        // ================= PAGE: remote screen =================
        LinearLayout pScreen = newPage("screen", "রিমোট স্ক্রিন");
        pScreen.addView(section("Controller যা করতে পারবে"), top(8));
        LinearLayout c3 = card();
        final Switch shareCb = toggleRow(c3, "স্ক্রিন শেয়ার", "Controller এই ফোনের স্ক্রিন লাইভ দেখবে");
        shareBox = shareCb;
        syncScr = true;
        shareCb.setChecked(prefs.getBoolean("scr_share", false) && ScreenShareService.running());
        syncScr = false;
        scrNote = text("", 12, DANGER, false);
        scrNote.setVisibility(View.GONE);
        c3.addView(scrNote, top(2));
        c3.addView(divider());
        final Switch inputCb = toggleRow(c3, "ইনপুট দিতে দিন", "Controller টাচ, টাইপ, Back/Home করতে পারবে");
        inputCb.setChecked(prefs.getBoolean("scr_input", false) && ControlAccessibilityService.enabled());
        c3.addView(divider());
        final Switch dimCb = toggleRow(c3, "ডিসপ্লে অফ রাখুন", "স্ক্রিন কালো দেখাবে, তবু সব কাজ চলবে");
        dimCb.setChecked(prefs.getBoolean("scr_dim", false));
        pScreen.addView(c3, lp());

        pScreen.addView(text("টাচ ইনপুট ও ডিসপ্লে অফ চালাতে Accessibility তে \"JS Server Remote Control\" চালু থাকতে হবে।", 12, MUTED, false), top(10));
        pScreen.addView(btn("Accessibility সেটিংস খুলুন", CARD, ACCENT, v -> startActivity(new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))), top(10));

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
                toast("Accessibility তে \"JS Server Remote Control\" চালু করে ফিরে এসে আবার অন করুন");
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

        // ================= PAGE: update & backup =================
        LinearLayout pUpdate = newPage("update", "আপডেট ও ব্যাকআপ");
        pUpdate.addView(section("আপডেট"), top(8));
        LinearLayout c4 = card();
        autoCb = toggleRow(c4, "Wi-Fi তে অটো আপডেট", "নতুন ভার্সন এলে নিজে থেকে নামাবে");
        autoCb.setChecked(prefs.getBoolean("autoUpdate", true));
        autoCb.setOnCheckedChangeListener((btn, on) -> prefs.edit().putBoolean("autoUpdate", on).apply());
        c4.addView(btn("আপডেট খুঁজুন", BG, FG, v -> checkUpdate(true)), top(10));
        pUpdate.addView(c4, lp());

        pUpdate.addView(section("ব্যাকআপ"), top(20));
        LinearLayout c5 = card();
        c5.addView(btn("Google Drive যুক্ত", BG, FG, v -> driveConnect()), lp());
        c5.addView(btn("☁ Backup (JSON + সব ফাইল Drive এ)", BG, ACCENT, v -> backupNow()), top(8));
        pUpdate.addView(c5, lp());

        // ================= PAGE: servers =================
        LinearLayout pServers = newPage("servers", "আপনার সার্ভারগুলো");
        pServers.addView(btn("Telephone সার্ভার চালু (পেজে লিংক যাবে)", ACCENT, BG, v -> startTelephone()), top(8));
        pServers.addView(btn("＋ .js / .zip যোগ করুন", CARD, ACCENT, v -> pick()), top(8));
        pServers.addView(section("চলমান ও সংরক্ষিত"), top(20));
        listBox = vbox();
        pServers.addView(listBox, lp());
        pServers.addView(btn("■ সব সার্ভার বন্ধ করুন", DANGER, Color.WHITE, v -> stopServer()), top(16));

        // ================= PAGE: tools =================
        LinearLayout pTools = newPage("tools", "টুলস");
        pTools.addView(section("দ্রুত টুলস"), top(8));
        pTools.addView(pair(btn("ব্রাউজারে খুলুন", CARD, FG, v -> openBrowser()), btn("লগ", CARD, FG, v -> showLog())), lp());
        pTools.addView(pair(btn("লিংক শেয়ার", CARD, FG, v -> shareLink()), btn("ব্যাটারি", CARD, FG, v -> batterySettings())), top(8));

        setContentView(sv);
        showPage(page);
        ready = true;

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
        if (!ready) return;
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
        if (!ready) return;
        setRemoteSwitch(RemoteArm.isArmed(this));     // another phone may have taken the master key meanwhile
        updateBadges();
        if (RemoteArm.isArmed(this)) askBatteryExemption();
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
        if (!RemoteArm.isArmed(this)) {
            toast("আগে Server পেজে \"🔑 মাস্টার চাবি\" অন করুন");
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

    private Switch remoteSw;
    private boolean syncRemote = false;

    private void setRemoteSwitch(boolean on) {
        if (remoteSw == null) return;
        syncRemote = true;
        remoteSw.setChecked(on);
        syncRemote = false;
    }

    // Start the chat server with a public link and publish that link to the Telephone web page.
    private void startTelephone() {
        if (!RemoteArm.isArmed(this)) {      // a phone without the master key is never the server phone
            toast("আগে Server পেজে \"🔑 মাস্টার চাবি\" অন করুন");
            return;
        }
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
        return localCall(method, port, path, null);
    }

    private String localCall(String method, int port, String path, String body) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + path).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(5000);
        c.setReadTimeout(20000);
        if ("POST".equals(method)) {
            c.setDoOutput(true);
            if (body != null) c.setRequestProperty("Content-Type", "application/json");
            java.io.OutputStream os = c.getOutputStream();
            if (body != null) os.write(body.getBytes("UTF-8"));
            os.close();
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

    private LinearLayout ctlBox;

    /** controllers kept by the chat server on this phone: body == null reads the list, otherwise {add:{num,name}} / {del:num} */
    private void ctlCall(final JSONObject body) {
        if (Slots.slotOf(this, "chat") < 0) {
            ctlBox.removeAllViews();
            ctlBox.addView(text("সার্ভার চালু করলে এখানে কন্ট্রোলার দেখাবে ও যোগ করা যাবে।", 13, MUTED, false), lp());
            if (body != null) toast("আগে chat সার্ভার চালু করুন।");
            return;
        }
        final int p = Slots.portOf(this, "chat", port());
        io.execute(() -> {
            try {
                String r = body == null ? localCall("GET", p, "/tel/ctl") : localCall("POST", p, "/tel/ctl", body.toString());
                final JSONObject o = new JSONObject(r);
                runOnUiThread(() -> showControllers(o));
            } catch (Exception e) {
                runOnUiThread(() -> toast("কন্ট্রোলার সেভ/লোড হয়নি। সার্ভার চালু আছে কি দেখুন।"));
            }
        });
    }

    private void showControllers(JSONObject o) {
        ctlBox.removeAllViews();
        org.json.JSONArray a = o.optJSONArray("list");
        if (a == null || a.length() == 0) {
            String f = o.optString("first", "");
            ctlBox.addView(text("কোনো কন্ট্রোলার নেই — নিচে নম্বর যোগ না করলে CCTV ও কন্ট্রোল কেউ পাবে না।", 14, FG, false), lp());
            return;
        }
        for (int i = 0; i < a.length(); i++) {
            final JSONObject c = a.optJSONObject(i);
            if (c == null) continue;
            LinearLayout row = hbox();
            row.setGravity(Gravity.CENTER_VERTICAL);
            String nm = c.optString("name", "");
            row.addView(text((nm.isEmpty() ? "" : nm + "  ·  ") + c.optString("num"), 14, FG, false), new LinearLayout.LayoutParams(0, -2, 1f));
            row.addView(btn("✕", BG, ACCENT, v -> {
                try { ctlCall(new JSONObject().put("del", c.optString("num"))); } catch (Exception ignored) { }
            }), new LinearLayout.LayoutParams(dp(56), -2));
            ctlBox.addView(row, lp());
        }
    }

    private void openBrowser() {
        int p = prefs.getInt("runningPort", port());
        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("http://127.0.0.1:" + p)));
    }

    private boolean askedBattery = false;

    /** A server phone must not be put to sleep by Android: ask once per visit until the owner allows it. */
    private void askBatteryExemption() {
        if (askedBattery || Build.VERSION.SDK_INT < 23) return;
        try {
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm.isIgnoringBatteryOptimizations(getPackageName())) return;
            askedBattery = true;
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName())));
        } catch (Exception ignored) {
        }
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

    /** one on/off row: title + small description on the left, switch on the right */
    private Switch toggleRow(LinearLayout parent, String title, String desc) {
        LinearLayout row = hbox();
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(10), 0, dp(10));
        LinearLayout t = vbox();
        t.addView(text(title, 14, FG, true));
        if (desc != null && !desc.isEmpty()) {
            TextView d = text(desc, 12, MUTED, false);
            d.setPadding(0, dp(2), 0, 0);
            t.addView(d);
        }
        row.addView(t, new LinearLayout.LayoutParams(0, -2, 1f));
        final Switch sw = new Switch(this);
        int[][] st = {{android.R.attr.state_checked}, {}};
        sw.setThumbTintList(new android.content.res.ColorStateList(st, new int[]{ACCENT, MUTED}));
        sw.setTrackTintList(new android.content.res.ColorStateList(st, new int[]{0x66F4B942, 0x55000000}));
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(-2, -2);
        sp.leftMargin = dp(12);
        row.addView(sw, sp);
        row.setBackground(rowRipple());
        row.setOnClickListener(v -> sw.toggle());
        parent.addView(row, lp());
        return sw;
    }

    private android.graphics.drawable.Drawable rowRipple() {
        return new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x22FFFFFF), null, new android.graphics.drawable.ColorDrawable(0xFFFFFFFF));
    }

    /** small status pill on a home menu row; hidden while empty */
    private TextView badge() {
        TextView b = text("", 11, BG, true);
        b.setPadding(dp(8), dp(2), dp(8), dp(2));
        b.setBackground(round(OK, 10));
        b.setVisibility(View.GONE);
        return b;
    }

    private void setBadge(TextView b, String txt, int color) {
        if (b == null) return;
        if (txt == null || txt.isEmpty()) { b.setVisibility(View.GONE); return; }
        b.setText(txt);
        b.setBackground(round(color, 10));
        b.setVisibility(View.VISIBLE);
    }

    private void updateBadges() {
        try {
            String srv = "";
            if (RemoteArm.isArmed(this)) srv = "চাবি ✓";
            setBadge(badgeServer, srv, OK);
            boolean share = prefs.getBoolean("scr_share", false) && ScreenShareService.running();
            boolean input = prefs.getBoolean("scr_input", false) && ControlAccessibilityService.enabled();
            setBadge(badgeScreen, share && input ? "শেয়ার + ইনপুট" : share ? "শেয়ার ✓" : input ? "ইনপুট ✓" : "", OK);
            setBadge(badgeUpdate, latestNewer ? "নতুন ভার্সন" : "", ACCENT);
        } catch (Throwable ignored) {
        }
    }

    /** rounded card that groups related rows */
    private LinearLayout card() {
        LinearLayout c = vbox();
        c.setPadding(dp(16), dp(6), dp(16), dp(14));
        c.setBackground(round(CARD, 16));
        return c;
    }

    private View divider() {
        View v = new View(this);
        v.setBackgroundColor(0x22FFFFFF);
        v.setLayoutParams(new LinearLayout.LayoutParams(-1, dp(1)));
        return v;
    }

    /** menu row on the home page that opens a sub page */
    private View navRow(String icon, String title, String sub, TextView badge, final Runnable go) {
        LinearLayout row = hbox();
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(12), 0, dp(12));
        TextView ic = text(icon, 20, FG, false);
        ic.setGravity(Gravity.CENTER);
        row.addView(ic, new LinearLayout.LayoutParams(dp(36), -2));
        LinearLayout t = vbox();
        t.addView(text(title, 15, FG, true));
        TextView d = text(sub, 12, MUTED, false);
        d.setPadding(0, dp(2), 0, 0);
        t.addView(d);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(0, -2, 1f);
        tp.leftMargin = dp(6);
        row.addView(t, tp);
        if (badge != null) row.addView(badge);
        TextView chev = text("›", 24, MUTED, true);
        chev.setPadding(dp(8), 0, 0, 0);
        row.addView(chev);
        row.setBackground(rowRipple());
        row.setOnClickListener(v -> go.run());
        return row;
    }

    /** a sub page with a back arrow and a title; shown with showPage(id) */
    private LinearLayout newPage(String id, String title) {
        LinearLayout p = vbox();
        LinearLayout bar = hbox();
        bar.setGravity(Gravity.CENTER_VERTICAL);
        TextView back = text("←", 24, ACCENT, true);
        back.setPadding(dp(10), dp(6), dp(14), dp(6));
        back.setBackground(rowRipple());
        back.setOnClickListener(v -> showPage("home"));
        bar.addView(back);
        bar.addView(text(title, 20, FG, true));
        p.addView(bar, lp());
        pages.put(id, p);
        return p;
    }

    private void askNativePassword() {
        final EditText e = new EditText(this);
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        e.setHint("Password");
        new AlertDialog.Builder(this)
                .setTitle("Server")
                .setMessage("অ্যাপে ঢুকতে password দিন")
                .setView(e)
                .setCancelable(false)
                .setPositiveButton("ঢুকুন", (d, w) -> {
                    if (ServerPass.check(this, e.getText().toString())) {
                        nativeAuth = true;
                        recreate();
                    } else {
                        toast("ভুল password");
                        askNativePassword();
                    }
                })
                .setNegativeButton("বের হন", (d, w) -> finish())
                .show();
    }

    @Override
    protected void onDestroy() {
        if (isFinishing()) nativeAuth = false;
        super.onDestroy();
    }

    private void showPage(String id) {
        LinearLayout p = pages.get(id);
        if (p == null) { id = "home"; p = pages.get("home"); }
        body.removeAllViews();
        body.addView(p, lp());
        page = id;
        sv.scrollTo(0, 0);
        body.setAlpha(0f);
        body.animate().alpha(1f).setDuration(140).start();
        updateBadges();
    }

    @Override
    public void onBackPressed() {
        if (!"home".equals(page)) { showPage("home"); return; }
        super.onBackPressed();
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
