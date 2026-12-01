package com.rasel.jsserver;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.ViewGroup;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;

/**
 * The Telephone chat screen inside the app (same ui.html the website uses),
 * loaded from the local chat server, so chat, calls, status, files all work without a browser.
 */
public class ChatActivity extends Activity {
    static final String EXTRA_PORT = "port";
    private static final int REQ_FILE = 21, REQ_PERM = 22;

    private final Handler h = new Handler(Looper.getMainLooper());
    private WebView web;
    private TextView status;
    private int port = 3000;
    private volatile boolean alive = true;
    private ValueCallback<Uri[]> filePicker;
    private PermissionRequest pendingPerm;
    private List<String> pendingAndroidPerms;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        port = getIntent().getIntExtra(EXTRA_PORT, 3000);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF12292B);

        web = new WebView(this);
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);
        web.setWebViewClient(new WebViewClient());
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
        web.setVisibility(android.view.View.INVISIBLE);
        root.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        status = new TextView(this);
        status.setTextColor(Color.WHITE);
        status.setTextSize(15);
        status.setGravity(Gravity.CENTER);
        status.setText("Telephone সার্ভার চালু হচ্ছে…");
        root.addView(status, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(root);
        waitForServer();
    }

    // the server may still be starting: try the port until it answers, then show the chat
    private void waitForServer() {
        new Thread(() -> {
            long end = System.currentTimeMillis() + 90000;
            while (alive && System.currentTimeMillis() < end) {
                try (Socket s = new Socket()) {
                    s.connect(new InetSocketAddress("127.0.0.1", port), 800);
                    h.post(() -> {
                        if (!alive) return;
                        status.setVisibility(android.view.View.GONE);
                        web.setVisibility(android.view.View.VISIBLE);
                        web.loadUrl("http://127.0.0.1:" + port + "/");
                    });
                    return;
                } catch (Exception e) {
                    try {
                        Thread.sleep(1200);
                    } catch (InterruptedException ie) {
                        return;
                    }
                }
            }
            h.post(() -> {
                if (alive) status.setText("সার্ভার চালু হয়নি। মূল স্ক্রিনে ফিরে লগ দেখুন।");
            });
        }, "chat-wait").start();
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
        pendingAndroidPerms = need;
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
        if (web != null && web.getVisibility() == android.view.View.VISIBLE && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        alive = false;
        if (web != null) {
            ((ViewGroup) web.getParent()).removeView(web);
            web.destroy();
        }
        super.onDestroy();
    }
}
