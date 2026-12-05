package com.rasel.jsserver;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.Toast;

import android.os.ParcelFileDescriptor;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;

/**
 * Home screen of the app: the Telephone chat (same screen as the website, no server needed on this phone).
 * The menu has a "Server" entry; it asks for the password and then opens the server home page (MainActivity).
 */
public class ChatActivity extends Activity {
    private static final int REQ_FILE = 21, REQ_PERM = 22, REQ_CAM = 23;
    private static final String PAGE_HOST = "raseledutools.github.io";
    private static final String PAGE_URL = "https://" + PAGE_HOST + "/telephone/";

    /** true while this chat screen is alive and the server password was entered correctly. */
    static volatile boolean unlocked = false;

    private WebView web;
    private volatile boolean talkPending = false;                // set by the alert screen's talk button
    private static volatile String answerId = null;
    private static volatile long answerAt = 0;
    private ValueCallback<Uri[]> filePicker;
    private PermissionRequest pendingPerm;
    private LocalMedia media;
    private boolean camFront = false, camRtc = false;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        // native-UI mode: a plain tap on the app icon opens the native home instead of the web view
        Intent li = getIntent();
        if (getSharedPreferences("js", MODE_PRIVATE).getBoolean("ui_native", false) && li != null
                && Intent.ACTION_MAIN.equals(li.getAction()) && li.hasCategory(Intent.CATEGORY_LAUNCHER)) {
            startActivity(new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
            finish();
            return;
        }
        unlocked = false;
        talkPending = getIntent() != null && getIntent().getBooleanExtra("talk", false);   // opened by the alert screen's talk button

        // a phone that hosts the server keeps listening for "start" requests from the web page
        SharedPreferences prefs = getSharedPreferences("js", MODE_PRIVATE);
        if (prefs.getBoolean("remote", false)) {
            try {
                Intent ri = new Intent(this, RemoteService.class);
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(ri);
                else startService(ri);
            } catch (Exception ignored) {
            }
        }

        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 9);   // needed for the "new version" notification while the app is closed
        }
        callOverLock(getIntent());
        takeAnswer(getIntent());
        if (Build.VERSION.SDK_INT >= 23 && !android.provider.Settings.canDrawOverlays(this) && !getSharedPreferences("push", MODE_PRIVATE).getBoolean("ovlAsked", false)) {
            getSharedPreferences("push", MODE_PRIVATE).edit().putBoolean("ovlAsked", true).apply();
            try { startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName()))); } catch (Throwable ignored) { }   // lets an incoming call open its screen at once
        } else if (Build.VERSION.SDK_INT >= 34) {
            android.app.NotificationManager nmg = (android.app.NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (!nmg.canUseFullScreenIntent() && !getSharedPreferences("push", MODE_PRIVATE).getBoolean("fsiAsked", false)) {
                getSharedPreferences("push", MODE_PRIVATE).edit().putBoolean("fsiAsked", true).apply();
                try { startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:" + getPackageName()))); } catch (Throwable ignored) { }   // lets the call screen open over the lock screen
            }
        }
        UpdateReceiver.schedule(this);   // background update check keeps running even if the server page is never opened
        media = new LocalMedia(this);
        web = new WebView(this);
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);
        web.addJavascriptInterface(new Bridge(), "JSApp");
        web.setWebViewClient(new WebViewClient() {
            // the chat screen comes from the app itself, under the website's address, so the
            // chat server accepts it exactly like the website
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if ("GET".equals(r.getMethod()) && "https".equals(u.getScheme()) && PAGE_HOST.equals(u.getHost())) {
                    String p = u.getPath() == null ? "" : u.getPath();
                    if (p.startsWith("/_dl/")) return serveLocal(p.substring(5), r.getRequestHeaders());
                    // PDF viewer (pdf.js) is bundled in the app, so PDFs open inside the chat even offline
                    if (p.equals("/telephone/pdfjs/pdf.min.js") || p.equals("/telephone/pdfjs/pdf.worker.min.js")) {
                        try {
                            InputStream in = getAssets().open("chat/pdfjs/" + p.substring("/telephone/pdfjs/".length()));
                            Map<String, String> hh = new HashMap<>();
                            hh.put("Cache-Control", "max-age=86400");
                            return new WebResourceResponse("application/javascript", "UTF-8", 200, "OK", hh, in);
                        } catch (Exception ignored) {
                        }
                    }
                    if (p.equals("/telephone") || p.equals("/telephone/") || p.equals("/telephone/index.html")) {
                        try {
                            InputStream in = getAssets().open("chat/ui.html");
                            return new WebResourceResponse("text/html", "UTF-8", in);
                        } catch (Exception ignored) {
                        }
                    }
                }
                return null;
            }

            // links inside chat messages open in the browser, never inside this screen
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                String p = u.getPath() == null ? "" : u.getPath();
                if (PAGE_HOST.equals(u.getHost()) && p.startsWith("/telephone")) return false;
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, u));
                } catch (Exception ignored) {
                }
                return true;
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (filePicker != null) filePicker.onReceiveValue(null);
                filePicker = cb;
                try {
                    startActivityForResult(pickIntent(p), REQ_FILE);
                } catch (Exception e) {
                    filePicker = null;
                    return false;
                }
                return true;
            }

            @Override
            public void onPermissionRequest(final PermissionRequest r) {
                runOnUiThread(() -> askMedia(r));
            }
        });
        setContentView(web, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        AppDrawer.attach(this);
        web.loadUrl(PAGE_URL);
    }

    /** Called from the menu of the chat screen. */
    private final class Bridge {
        /** CC camera: true when the chat server runs on this phone (so this phone can be the camera). */
        @JavascriptInterface
        public boolean camAvail() { return CameraService.chatPort(ChatActivity.this) > 0; }

        @JavascriptInterface
        public boolean camRunning() { return CameraService.running; }

        @JavascriptInterface
        public void camStart(boolean front) { runOnUiThread(() -> startCam(front, false)); }

        /** Same, but shared as smooth WebRTC video instead of JPEG pictures. */
        @JavascriptInterface
        public void camStartRtc(boolean front) { runOnUiThread(() -> startCam(front, true)); }

        @JavascriptInterface
        public void camStop() { runOnUiThread(() -> stopService(new Intent(ChatActivity.this, CameraService.class))); }

        /** CCTV alert siren on this phone: on / off. */
        @JavascriptInterface
        public boolean sirenOn() { return Siren.enabled(ChatActivity.this); }

        @JavascriptInterface
        public void setSiren(boolean on) { Siren.setEnabled(ChatActivity.this, on); }

        @JavascriptInterface
        public boolean talkBtn() { return Siren.talk(ChatActivity.this); }

        @JavascriptInterface
        public void setTalkBtn(boolean on) { Siren.setTalk(ChatActivity.this, on); }

        /** True once after the alert screen's "talk" button opened the app: the page then opens the live camera with the microphone. */
        @JavascriptInterface
        public boolean takeTalk() { boolean t = talkPending; talkPending = false; return t; }

        @JavascriptInterface
        public boolean sirenBoost() { return Siren.boost(ChatActivity.this); }

        @JavascriptInterface
        public void setSirenBoost(boolean on) { Siren.setBoost(ChatActivity.this, on); }

        /** Seconds the siren rings (0 = until stopped). */
        @JavascriptInterface
        public int sirenSecs() { return Siren.secs(ChatActivity.this); }

        @JavascriptInterface
        public void setSirenSecs(int s) { Siren.setSecs(ChatActivity.this, s); }

        /** True when this (camera) phone has what is needed to switch the camera on from the controller. */
        @JavascriptInterface
        public boolean remoteCamReady() { return CamStartActivity.ready(ChatActivity.this); }

        @JavascriptInterface
        public void remoteCamSetup() { runOnUiThread(() -> startActivity(new Intent(ChatActivity.this, CamStartActivity.class).putExtra("setup", true))); }

        /** true when the whole app is set to open in the native UI */
        @JavascriptInterface
        public boolean nativeUi() { return getSharedPreferences("js", MODE_PRIVATE).getBoolean("ui_native", false); }

        /** switches the whole app to the native UI (the native home asks for the server password) */
        @JavascriptInterface
        public void switchToNative() {
            runOnUiThread(() -> {
                getSharedPreferences("js", MODE_PRIVATE).edit().putBoolean("ui_native", true).apply();
                startActivity(new Intent(ChatActivity.this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
                finish();
            });
        }

        @JavascriptInterface
        public void openServer() {
            runOnUiThread(ChatActivity.this::askServerPassword);
        }

        /** The page tells the app who is logged in and where the server is, so notifications work with the app closed. */
        @JavascriptInterface
        public void pushSession(String json) {
            PushService.saveSession(ChatActivity.this, json);
            PushService.ensure(ChatActivity.this);
        }

        /** Call id the person tapped "Answer" for in the notification ('' if none / older than a minute). */
        @JavascriptInterface
        public String answerId() {
            String a = answerId;
            return a != null && System.currentTimeMillis() - answerAt < 60000 ? a : "";
        }

        @JavascriptInterface
        public void answerDone() { answerId = null; }

        @JavascriptInterface
        public void pushLogout() { PushService.clearSession(ChatActivity.this); }

        @JavascriptInterface
        public String appVersion() { return Updater.installedName(ChatActivity.this); }

        /** Settings button: look for a newer release; if there is one, download it now (any network) and install by itself. */
        @JavascriptInterface
        public void checkUpdate() {
            runOnUiThread(() -> Updater.check(ChatActivity.this, (r, newer, err) -> {
                String msg;
                if (r == null) msg = "আপডেট খোঁজা যায়নি" + (err == null ? "" : ": " + err);
                else if (!newer) msg = "আপনি সর্বশেষ সংস্করণে আছেন (" + Updater.installedName(ChatActivity.this) + ")";
                else {
                    Updater.startDownload(ChatActivity.this, r, true);
                    msg = "নতুন সংস্করণ " + r.name() + " পাওয়া গেছে। ডাউনলোড শুরু হয়েছে, শেষে নিজে ইনস্টল হবে।";
                }
                if (web != null) web.evaluateJavascript("window.__upd&&window.__upd(" + JSONObject.quote(msg) + ")", null);
            }));
        }

        /** media saved on this phone (in the JSChat folder) */
        @JavascriptInterface
        public boolean dlHas(String id) { return media.exists(id); }

        @JavascriptInterface
        public boolean dlBusy(String id) { return media.isRunning(id); }

        @JavascriptInterface
        public void dlStart(String id, String url, String name, String kind, long size) {
            if (!url.startsWith("https://drive.usercontent.google.com/")) return;
            media.download(id, url, name, kind, size, (fid, pct, state) -> runOnUiThread(() -> {
                if (web != null) web.evaluateJavascript("window.__dl&&window.__dl('" + fid + "'," + pct + ",'" + state + "')", null);
            }));
        }

        @JavascriptInterface
        public void dlCancel(String id) { media.cancel(id); }

        @JavascriptInterface
        public boolean dlOpen(String id) {
            if (!media.exists(id)) return false;
            runOnUiThread(() -> media.view(ChatActivity.this, id));
            return true;
        }
    }

    /** https://PAGE_HOST/_dl/ID : the saved file, with byte ranges so the player can seek */
    private WebResourceResponse serveLocal(String id, Map<String, String> headers) {
        Map<String, String> h = new HashMap<>();
        h.put("Cache-Control", "no-store");
        h.put("Accept-Ranges", "bytes");
        try {
            if (!LocalMedia.validId(id)) throw new java.io.FileNotFoundException();
            ParcelFileDescriptor p = media.open(id);
            long len = p.getStatSize();
            if (len <= 0) { p.close(); throw new java.io.FileNotFoundException(); }
            long start = 0, end = len - 1;
            int code = 200; String reason = "OK";
            String range = null;
            for (Map.Entry<String, String> e : headers.entrySet()) if ("range".equalsIgnoreCase(e.getKey())) range = e.getValue();
            if (range != null) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("bytes=(\\d*)-(\\d*)").matcher(range);
                if (m.matches() && (!m.group(1).isEmpty() || !m.group(2).isEmpty())) {
                    if (!m.group(1).isEmpty()) {
                        start = Long.parseLong(m.group(1));
                        if (!m.group(2).isEmpty()) end = Math.min(Long.parseLong(m.group(2)), len - 1);
                    } else start = Math.max(0, len - Long.parseLong(m.group(2)));
                    if (start > end || start >= len) {
                        p.close();
                        h.put("Content-Range", "bytes */" + len);
                        return new WebResourceResponse("text/plain", "UTF-8", 416, "Range Not Satisfiable", h, new java.io.ByteArrayInputStream(new byte[0]));
                    }
                    code = 206; reason = "Partial Content";
                    h.put("Content-Range", "bytes " + start + "-" + end + "/" + len);
                }
            }
            h.put("Content-Length", String.valueOf(end - start + 1));
            return new WebResourceResponse(media.mimeOf(id), null, code, reason, h, LocalMedia.slice(p, start, end - start + 1));
        } catch (Exception e) {
            return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", h, new java.io.ByteArrayInputStream(new byte[0]));
        }
    }

    private void askServerPassword() {
        final EditText e = new EditText(this);
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        e.setHint("Password");
        new AlertDialog.Builder(this)
                .setTitle("Server")
                .setMessage("Server এ ঢুকতে password দিন")
                .setView(e)
                .setPositiveButton("ঢুকুন", (d, w) -> {
                    if (ServerPass.check(this, e.getText().toString())) {
                        unlocked = true;
                        startActivity(new Intent(this, MainActivity.class));
                    } else {
                        Toast.makeText(this, "ভুল password", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("বাতিল", null)
                .show();
    }

    /** Starts the CC camera service (asks for the camera permission first; Android only allows this while the app is on screen). */
    private void startCam(boolean front, boolean rtc) {
        camFront = front;
        camRtc = rtc;
        if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAM);
            return;
        }
        // finding the server is a network call: not allowed on the main thread
        new Thread(() -> {
            final int port = CameraService.chatPort(ChatActivity.this);
            runOnUiThread(() -> {
                if (port == 0) {
                    Toast.makeText(ChatActivity.this, "এই ফোনে chat সার্ভার চলছে না। Server পেজ থেকে চালু করুন", Toast.LENGTH_LONG).show();
                    return;
                }
                try {
                    Intent i = new Intent(ChatActivity.this, CameraService.class).putExtra("front", front).putExtra("rtc", rtc);
                    if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
                    else startService(i);
                    Toast.makeText(ChatActivity.this, "CC Camera চালু হচ্ছে…", Toast.LENGTH_SHORT).show();
                } catch (Throwable e) {
                    Toast.makeText(ChatActivity.this, "ক্যামেরা চালু করা যায়নি", Toast.LENGTH_LONG).show();
                }
            });
        }).start();
    }

    private void askMedia(PermissionRequest r) {
        List<String> need = new ArrayList<>();
        for (String res : r.getResources()) {
            if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(res)
                    && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
                need.add(Manifest.permission.CAMERA);
            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(res)
                    && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                need.add(Manifest.permission.RECORD_AUDIO);
        }
        if (need.isEmpty()) {
            r.grant(r.getResources());
            return;
        }
        if (pendingPerm != null) pendingPerm.deny();
        pendingPerm = r;
        requestPermissions(need.toArray(new String[0]), REQ_PERM);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code == REQ_CAM) {
            if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) startCam(camFront, camRtc);
            else Toast.makeText(this, "ক্যামেরার অনুমতি লাগবে", Toast.LENGTH_LONG).show();
            return;
        }
        if (code != REQ_PERM || pendingPerm == null) return;
        boolean ok = results.length > 0;
        for (int x : results) if (x != PackageManager.PERMISSION_GRANTED) ok = false;
        if (ok) pendingPerm.grant(pendingPerm.getResources());
        else pendingPerm.deny();
        pendingPerm = null;
    }

    /** The system file window, showing only the asked kind (photo / video / audio / anything), several files allowed. */
    private static Intent pickIntent(WebChromeClient.FileChooserParams p) {
        List<String> types = new ArrayList<>();
        String[] acc = p.getAcceptTypes();
        if (acc != null) for (String a : acc) for (String t : a.split(",")) if (t.trim().contains("/")) types.add(t.trim());
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(types.size() == 1 ? types.get(0) : "*/*");
        if (types.size() > 1) i.putExtra(Intent.EXTRA_MIME_TYPES, types.toArray(new String[0]));
        if (p.getMode() == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        return i;
    }

    /** Every chosen file: several come back as clip data, one as plain data. Null = nothing chosen. */
    private static Uri[] picked(int res, Intent data) {
        if (res != RESULT_OK || data == null) return null;
        List<Uri> out = new ArrayList<>();
        android.content.ClipData clip = data.getClipData();
        if (clip != null) for (int k = 0; k < clip.getItemCount(); k++) {
            Uri u = clip.getItemAt(k).getUri();
            if (u != null) out.add(u);
        }
        if (out.isEmpty() && data.getData() != null) out.add(data.getData());
        return out.isEmpty() ? null : out.toArray(new Uri[0]);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_FILE || filePicker == null) return;
        filePicker.onReceiveValue(picked(res, data));
        filePicker = null;
    }

    @Override
    protected void onResume() {
        super.onResume();
        PushService.appVisible = true;
        Siren.stop();                                  // opening the chat = the alert has been seen
        PushService.ensure(this);
        try {
            ((android.app.NotificationManager) getSystemService(NOTIFICATION_SERVICE)).cancelAll();   // what you just opened is no longer news
        } catch (Throwable ignored) { }
        // a new release is picked up the moment the app is opened (Wi-Fi + auto update: downloaded and installed by itself)
        new Thread(() -> {
            try { Updater.checkInBackground(getApplicationContext()); } catch (Throwable ignored) { }
        }).start();
    }

    @Override
    protected void onPause() {
        PushService.appVisible = false;
        super.onPause();
    }

    @Override
    protected void onStop() {
        if (Build.VERSION.SDK_INT >= 27) setShowWhenLocked(false);
        super.onStop();
    }

    /** Opened from an incoming-call notification: show over the lock screen and light the screen up. */
    private void callOverLock(Intent in) {
        if (in == null || !in.getBooleanExtra("call", false)) return;
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED | android.view.WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        }
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    /** "Answer" was tapped on the call notification: remember which call, and tell the page if it is already open. */
    private void takeAnswer(Intent in) {
        if (in == null || !in.hasExtra("answer")) return;
        answerId = in.getStringExtra("answer");
        answerAt = System.currentTimeMillis();
        in.removeExtra("answer");
        if (web != null) web.post(() -> web.evaluateJavascript("window.__answer&&window.__answer()", null));
    }

    @Override
    protected void onNewIntent(Intent in) {
        super.onNewIntent(in);
        setIntent(in);
        if (in != null && in.getBooleanExtra("talk", false)) {
            talkPending = true;
            in.removeExtra("talk");
            if (web != null) web.post(() -> web.evaluateJavascript("window.__talk&&window.__talk()", null));
        }
        callOverLock(in);
        takeAnswer(in);
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        unlocked = false;
        if (web != null) {
            ViewGroup p = (ViewGroup) web.getParent();
            if (p != null) p.removeView(web);
            web.destroy();
        }
        super.onDestroy();
    }
}
