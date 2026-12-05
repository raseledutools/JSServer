package com.rasel.jsserver;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/**
 * App-wide left sidebar (this is an APP feature, not part of the Telephone web page):
 * swipe in from the left edge of the screen to open it. Attach with AppDrawer.attach(activity) after setContentView.
 */
final class AppDrawer {
    private static final int BG = 0xFF0B1F21, FG = 0xFFEAF2F2, MUTED = 0xFF8FA9AB, ACCENT = 0xFF4CD6C0;

    private final Activity a;
    private final FrameLayout root;
    private FrameLayout layer;           // scrim + panel while open
    private View panel;

    private AppDrawer(Activity a, FrameLayout root) {
        this.a = a;
        this.root = root;
    }

    static void attach(final Activity a) {
        View c = a.findViewById(android.R.id.content);
        if (!(c instanceof FrameLayout)) return;
        final AppDrawer d = new AppDrawer(a, (FrameLayout) c);
        View edge = new View(a);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(d.dp(18), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START);
        d.root.addView(edge, lp);
        edge.setOnTouchListener(new View.OnTouchListener() {
            float x0;
            boolean fired;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        x0 = e.getRawX();
                        fired = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        if (!fired && e.getRawX() - x0 > d.dp(40)) {
                            fired = true;
                            d.open();
                        }
                        return true;
                    default:
                        return true;
                }
            }
        });
    }

    private int dp(int v) {
        return Math.round(v * a.getResources().getDisplayMetrics().density);
    }

    private void open() {
        if (layer != null) return;
        layer = new FrameLayout(a);
        layer.setBackgroundColor(0x88000000);
        layer.setClickable(true);
        layer.setOnClickListener(v -> close());

        LinearLayout p = new LinearLayout(a);
        p.setOrientation(LinearLayout.VERTICAL);
        p.setBackgroundColor(BG);
        p.setPadding(dp(18), dp(40), dp(18), dp(18));
        p.setClickable(true);
        panel = p;

        TextView title = text("JS Server", 20, FG, true);
        p.addView(title);
        TextView sub = text("অ্যাপের মেনু", 12, MUTED, false);
        p.addView(sub);
        p.addView(space(18));
        p.addView(item("⌨", "Terminal", "কমান্ড লিখে চালান (Termux এর মতো)", () -> openTerminal(false)));
        p.addView(space(10));
        p.addView(item("🐧", "Linux", "pkg install / apk add দিয়ে প্যাকেজ (Alpine)", () -> openTerminal(true)));

        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(dp(290), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START);
        layer.addView(p, plp);
        root.addView(layer, new FrameLayout.LayoutParams(-1, -1));
        p.setTranslationX(-dp(290));
        p.animate().translationX(0).setDuration(180).start();

        // swipe the panel back to the left to close
        p.setOnTouchListener(new View.OnTouchListener() {
            float x0;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                if (e.getActionMasked() == MotionEvent.ACTION_DOWN) x0 = e.getRawX();
                else if (e.getActionMasked() == MotionEvent.ACTION_MOVE && x0 - e.getRawX() > dp(60)) close();
                return false;
            }
        });
    }

    private void close() {
        if (layer == null) return;
        final View l = layer;
        layer = null;
        panel.animate().translationX(-dp(290)).setDuration(150).withEndAction(() -> root.removeView(l)).start();
    }

    private void openTerminal(final boolean linux) {
        close();
        final EditText pin = new EditText(a);
        pin.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        pin.setHint("Server পাসওয়ার্ড");
        new AlertDialog.Builder(a).setTitle("Terminal").setView(pin)
                .setPositiveButton("খুলুন", (dg, w) -> {
                    if (pin.getText().toString().trim().equals(ServerPass.get(a))) {
                        a.startActivity(new Intent(a, TerminalActivity.class).putExtra("linux", linux));
                    } else {
                        Toast.makeText(a, "পাসওয়ার্ড ভুল", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("বাতিল", null).show();
    }

    private View item(String icon, String name, String desc, final Runnable go) {
        LinearLayout row = new LinearLayout(a);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(12), dp(12), dp(12));
        GradientDrawable g = new GradientDrawable();
        g.setColor(0xFF173436);
        g.setCornerRadius(dp(12));
        row.setBackground(g);
        row.addView(text(icon, 22, ACCENT, false));
        LinearLayout col = new LinearLayout(a);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(12), 0, 0, 0);
        col.addView(text(name, 15, FG, true));
        col.addView(text(desc, 11, MUTED, false));
        row.addView(col);
        row.setOnClickListener(v -> go.run());
        return row;
    }

    private View space(int h) {
        View v = new View(a);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, dp(h)));
        return v;
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(a);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(t.getTypeface(), Typeface.BOLD);
        return t;
    }
}
