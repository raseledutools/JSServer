package com.rasel.jsserver;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A simple terminal: a real /system/bin/sh on this phone, you type commands and see the output.
 * (No full-screen programs like vim / htop and no graphics: the shell runs over pipes, not a pseudo terminal.)
 */
public class TerminalActivity extends Activity {
    private static final int BG = 0xFF0B1F21, FG = 0xFFD7F5EE, BAR = 0xFF173436;
    private static final int MAX_CHARS = 120000;

    private TextView out;
    private ScrollView scroll;
    private EditText input;
    private Process sh;
    private OutputStream shIn;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final StringBuilder buf = new StringBuilder();
    private final List<String> history = new ArrayList<>();
    private int hpos = 0;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);

        out = new TextView(this);
        out.setTypeface(Typeface.MONOSPACE);
        out.setTextSize(12.5f);
        out.setTextColor(FG);
        out.setTextIsSelectable(true);
        out.setPadding(dp(8), dp(8), dp(8), dp(8));
        scroll = new ScrollView(this);
        scroll.addView(out);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1f));

        // extra keys, like Termux
        LinearLayout keys = new LinearLayout(this);
        keys.setOrientation(LinearLayout.HORIZONTAL);
        keys.setBackgroundColor(BAR);
        addKey(keys, "ESC", () -> send("\u001b"));
        addKey(keys, "TAB", () -> input.getText().insert(input.getSelectionStart(), "\t"));
        addKey(keys, "^C", this::ctrlC);
        addKey(keys, "^D", () -> send("\u0004"));
        addKey(keys, "↑", () -> histMove(-1));
        addKey(keys, "↓", () -> histMove(1));
        addKey(keys, "←", () -> input.setSelection(Math.max(0, input.getSelectionStart() - 1)));
        addKey(keys, "→", () -> input.setSelection(Math.min(input.length(), input.getSelectionStart() + 1)));
        addKey(keys, "-", () -> input.getText().insert(input.getSelectionStart(), "-"));
        addKey(keys, "/", () -> input.getText().insert(input.getSelectionStart(), "/"));
        addKey(keys, "|", () -> input.getText().insert(input.getSelectionStart(), "|"));
        addKey(keys, "Paste", this::paste);
        addKey(keys, "Clear", () -> { buf.setLength(0); out.setText(""); });
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        hs.setBackgroundColor(BAR);
        hs.addView(keys);
        root.addView(hs, new LinearLayout.LayoutParams(-1, dp(44)));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackgroundColor(BAR);
        TextView pr = new TextView(this);
        pr.setText(" $ ");
        pr.setTypeface(Typeface.MONOSPACE);
        pr.setTextColor(0xFF4CD6C0);
        row.addView(pr);
        input = new EditText(this);
        input.setTypeface(Typeface.MONOSPACE);
        input.setTextSize(14);
        input.setTextColor(Color.WHITE);
        input.setBackground(null);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        input.setImeOptions(EditorInfo.IME_ACTION_SEND | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        input.setOnEditorActionListener((v, id, ev) -> { submit(); return true; });
        input.setOnKeyListener((v, code, ev) -> {
            if (code == KeyEvent.KEYCODE_ENTER && ev.getAction() == KeyEvent.ACTION_DOWN) { submit(); return true; }
            return false;
        });
        row.addView(input, new LinearLayout.LayoutParams(0, -2, 1f));
        Button go = new Button(this);
        go.setText("⏎");
        go.setOnClickListener(v -> submit());
        row.addView(go, new LinearLayout.LayoutParams(dp(60), dp(44)));
        root.addView(row, new LinearLayout.LayoutParams(-1, -2));

        setContentView(root);
        input.requestFocus();
        startShell();
    }

    private void addKey(LinearLayout parent, String label, final Runnable r) {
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
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void startShell() {
        try {
            File home = new File(getFilesDir(), "home");
            home.mkdirs();
            ProcessBuilder pb = new ProcessBuilder("/system/bin/sh");
            pb.directory(home);
            pb.redirectErrorStream(true);
            Map<String, String> env = pb.environment();
            env.put("HOME", home.getAbsolutePath());
            env.put("TMPDIR", getCacheDir().getAbsolutePath());
            env.put("TERM", "dumb");
            env.put("PATH", new File(home, "bin").getAbsolutePath() + ":/system/bin:/system/xbin:/vendor/bin");
            new File(home, "bin").mkdirs();
            sh = pb.start();
            shIn = sh.getOutputStream();
            final InputStream is = sh.getInputStream();
            new Thread(() -> {
                byte[] bb = new byte[4096];
                try {
                    int n;
                    while ((n = is.read(bb)) > 0) append(new String(bb, 0, n, "UTF-8"));
                } catch (Exception ignored) {
                }
                append("\n[shell বন্ধ হয়েছে। আবার চালু করতে Terminal বন্ধ করে খুলুন]\n");
            }, "term-read").start();
            append("JS Server Terminal (sh)\nহোম: " + home.getAbsolutePath() + "\n\n");
            send("export PS1='$PWD $ '; cd \"$HOME\"; echo ready\n");
        } catch (Exception e) {
            append("শেল চালু হয়নি: " + e.getMessage() + "\n");
        }
    }

    private void send(String s) {
        try {
            if (shIn != null) {
                shIn.write(s.getBytes("UTF-8"));
                shIn.flush();
            }
        } catch (Exception e) {
            append("\n[লেখা যায়নি: " + e.getMessage() + "]\n");
        }
    }

    private void submit() {
        String line = input.getText().toString();
        input.setText("");
        if (!line.trim().isEmpty()) {
            history.add(line);
            if (history.size() > 200) history.remove(0);
        }
        hpos = history.size();
        append(line + "\n");                 // sh over pipes does not echo what we type
        send(line + "\n");
    }

    private void histMove(int d) {
        if (history.isEmpty()) return;
        hpos = Math.max(0, Math.min(history.size(), hpos + d));
        input.setText(hpos >= history.size() ? "" : history.get(hpos));
        input.setSelection(input.length());
    }

    /** Ctrl-C: sends SIGINT to what the shell is running (pkill -INT -P <shell pid>) */
    private void ctrlC() {
        try {
            java.lang.reflect.Field f = sh.getClass().getDeclaredField("pid");
            f.setAccessible(true);
            int pid = f.getInt(sh);
            Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c", "pkill -INT -P " + pid + " 2>/dev/null || kill -INT $(ps -A -o PID,PPID | while read a b; do [ \"$b\" = " + pid + " ] && echo $a; done) 2>/dev/null"});
            append("^C\n");
        } catch (Throwable t) {
            append("^C (এই ফোনে থামানো গেল না)\n");
        }
    }

    private void paste() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null || !cm.hasPrimaryClip()) return;
        ClipData.Item it = cm.getPrimaryClip().getItemAt(0);
        CharSequence t = it.coerceToText(this);
        if (t != null) input.getText().insert(input.getSelectionStart(), t);
    }

    private static final java.util.regex.Pattern ANSI = java.util.regex.Pattern.compile("\u001B\\[[0-9;?]*[ -/]*[@-~]|\u001B\\][^\u0007]*\u0007|\r");

    private void append(final String raw) {
        final String s = ANSI.matcher(raw).replaceAll("");
        ui.post(() -> {
            buf.append(s);
            if (buf.length() > MAX_CHARS) buf.delete(0, buf.length() - MAX_CHARS);
            out.setText(buf);
            scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
        });
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        try {
            if (sh != null) sh.destroy();
        } catch (Throwable ignored) {
        }
    }
}
