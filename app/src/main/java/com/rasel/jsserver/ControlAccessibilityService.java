package com.rasel.jsserver;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.os.Bundle;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONObject;

/**
 * Carries out the controller's touches / keys / typing on this phone. Only used when the phone's own
 * "Controller কে ইনপুট দিন" switch is on (checked in ScreenShareService before anything is handed over).
 * Coordinates arrive as 0..1 of the screen.
 */
public class ControlAccessibilityService extends AccessibilityService {
    static volatile ControlAccessibilityService inst;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        inst = this;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent e) { }

    @Override
    public void onInterrupt() { }

    @Override
    public boolean onUnbind(android.content.Intent i) {
        inst = null;
        return super.onUnbind(i);
    }

    @Override
    public void onDestroy() {
        setDim(false);
        inst = null;
        super.onDestroy();
    }

    static boolean enabled() { return inst != null; }

    private android.view.View dimView;

    /** A 1x1 see-through window that asks Android for the lowest screen brightness and keeps the screen awake. The picture stays untouched (so the screen share still shows everything). */
    static void setDim(final boolean on) {
        final ControlAccessibilityService s = inst;
        if (s == null) return;
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
            try {
                android.view.WindowManager wm = (android.view.WindowManager) s.getSystemService(WINDOW_SERVICE);
                if (on && s.dimView == null) {
                    android.view.WindowManager.LayoutParams lp = new android.view.WindowManager.LayoutParams(1, 1,
                            android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                            android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                                    | android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                            android.graphics.PixelFormat.TRANSLUCENT);
                    lp.gravity = android.view.Gravity.TOP | android.view.Gravity.START;
                    lp.screenBrightness = 0f;
                    android.view.View v = new android.view.View(s);
                    wm.addView(v, lp);
                    s.dimView = v;
                } else if (!on && s.dimView != null) {
                    wm.removeView(s.dimView);
                    s.dimView = null;
                }
            } catch (Throwable ignored) {
            }
        });
    }

    /** Runs one command from the controller. Safe to call from any thread. */
    static void run(JSONObject c) {
        ControlAccessibilityService s = inst;
        if (s == null) return;
        try {
            String t = c.optString("t", "");
            android.util.DisplayMetrics dm = s.getResources().getDisplayMetrics();
            int W = dm.widthPixels, H = dm.heightPixels;
            if (t.equals("tap")) {
                s.stroke(c.optDouble("x") * W, c.optDouble("y") * H, c.optDouble("x") * W, c.optDouble("y") * H, 60);
            } else if (t.equals("long")) {
                s.stroke(c.optDouble("x") * W, c.optDouble("y") * H, c.optDouble("x") * W, c.optDouble("y") * H, 700);
            } else if (t.equals("swipe")) {
                s.stroke(c.optDouble("x1") * W, c.optDouble("y1") * H, c.optDouble("x2") * W, c.optDouble("y2") * H, c.optLong("ms", 250));
            } else if (t.equals("key")) {
                String k = c.optString("k", "");
                if (k.equals("back")) s.performGlobalAction(GLOBAL_ACTION_BACK);
                else if (k.equals("home")) s.performGlobalAction(GLOBAL_ACTION_HOME);
                else if (k.equals("recents")) s.performGlobalAction(GLOBAL_ACTION_RECENTS);
                else if (k.equals("notif")) s.performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS);
                else if (k.equals("lock") && android.os.Build.VERSION.SDK_INT >= 28) s.performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN);
            } else if (t.equals("text")) {
                s.typeText(c.optString("s", ""), c.optBoolean("del", false));
            }
        } catch (Throwable ignored) {
        }
    }

    private void stroke(double x1, double y1, double x2, double y2, long ms) {
        Path p = new Path();
        p.moveTo((float) x1, (float) y1);
        if (x1 != x2 || y1 != y2) p.lineTo((float) x2, (float) y2);
        else p.lineTo((float) x1 + 0.5f, (float) y1);               // a zero-length path is not accepted as a tap on some phones
        GestureDescription.Builder b = new GestureDescription.Builder();
        b.addStroke(new GestureDescription.StrokeDescription(p, 0, Math.max(1, ms)));
        dispatchGesture(b.build(), null, null);
    }

    /** Appends text to the focused input field (or removes the last character when del is true). */
    private void typeText(String add, boolean del) {
        AccessibilityNodeInfo n = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (n == null) return;
        CharSequence cur = n.getText();
        String now = cur == null ? "" : cur.toString();
        if (android.os.Build.VERSION.SDK_INT >= 26 && n.isShowingHintText()) now = "";
        String next = del ? (now.isEmpty() ? "" : now.substring(0, now.length() - 1)) : now + add;
        Bundle a = new Bundle();
        a.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, next);
        n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, a);
        n.recycle();
    }
}
