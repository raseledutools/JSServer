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

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Home screen of the app: the Telephone chat (same screen as the website, no server needed on this phone).
 * The menu has a "Server" entry; it asks for the password and then opens the server home page (MainActivity).
 */
public class ChatActivity extends Activity {
    private static final int REQ_FILE = 21, REQ_PERM = 22;
    private static final String PAGE_HOST = "raseledutools.github.io";
    private static final String PAGE_URL = "https://" + PAGE_HOST + "/telephone/";
    private static final String SERVER_PASSWORD = "1111";

    /** true while this chat screen is alive and the server password was entered correctly. */
    static volatile boolean unlocked = false;

    private WebView web;
    private ValueCallback<Uri[]> filePicker;
    private PermissionRequest pendingPerm;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        unlocked = false;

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
                    startActivityForResult(p.createIntent(), REQ_FILE);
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
        web.loadUrl(PAGE_URL);
    }

    /** Called from the menu of the chat screen. */
    private final class Bridge {
        @JavascriptInterface
        public void openServer() {
            runOnUiThread(ChatActivity.this::askServerPassword);
        }
    }

    private void askServerPassword() {
        final EditText e = new EditText(this);
        e.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        e.setHint("Password");
        new AlertDialog.Builder(this)
                .setTitle("Server")
                .setMessage("Server এ ঢুকতে password দিন")
                .setView(e)
                .setPositiveButton("ঢুকুন", (d, w) -> {
                    if (SERVER_PASSWORD.equals(e.getText().toString().trim())) {
                        unlocked = true;
                        startActivity(new Intent(this, MainActivity.class));
                    } else {
                        Toast.makeText(this, "ভুল password", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("বাতিল", null)
                .show();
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
        if (code != REQ_PERM || pendingPerm == null) return;
        boolean ok = results.length > 0;
        for (int x : results) if (x != PackageManager.PERMISSION_GRANTED) ok = false;
        if (ok) pendingPerm.grant(pendingPerm.getResources());
        else pendingPerm.deny();
        pendingPerm = null;
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_FILE || filePicker == null) return;
        filePicker.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(res, data));
        filePicker = null;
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
