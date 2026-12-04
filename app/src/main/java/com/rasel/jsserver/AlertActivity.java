package com.rasel.jsserver;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Full-screen CCTV alert: opens over the lock screen (screen turned on) with the photo of the person that was seen, the message,
 * a button that stops the siren and a button that opens the chat. Started by the alert notification's full-screen intent
 * (and directly when "display over other apps" is allowed), so it shows even when the app is closed and the phone is locked.
 */
public class AlertActivity extends Activity {
    private ImageView pic;
    private TextView txt;
    private Button stop;
    private String chat = "";
    private final Runnable hideStop = () -> { if (!Siren.isOn()) stop.setVisibility(View.GONE); };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD);


        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);

        TextView head = new TextView(this);
        head.setText("🚨 CCTV অ্যালার্ম");
        head.setTextColor(Color.WHITE);
        head.setTextSize(22);
        head.setTypeface(Typeface.DEFAULT_BOLD);
        head.setGravity(Gravity.CENTER);
        head.setBackgroundColor(0xFFC62828);
        head.setPadding(24, 48, 24, 24);
        root.addView(head, new LinearLayout.LayoutParams(-1, -2));

        pic = new ImageView(this);
        pic.setScaleType(ImageView.ScaleType.FIT_CENTER);
        root.addView(pic, new LinearLayout.LayoutParams(-1, 0, 1f));

        txt = new TextView(this);
        txt.setTextColor(Color.WHITE);
        txt.setTextSize(18);
        txt.setGravity(Gravity.CENTER);
        txt.setPadding(24, 16, 24, 16);
        root.addView(txt, new LinearLayout.LayoutParams(-1, -2));

        stop = new Button(this);
        stop.setText("🔇 সাইরেন বন্ধ করুন");
        stop.setTextSize(18);
        stop.setOnClickListener(v -> { Siren.stop(); stop.setVisibility(View.GONE); });
        root.addView(stop, new LinearLayout.LayoutParams(-1, -2));

        Button open = new Button(this);
        open.setText("চ্যাট খুলুন");
        open.setOnClickListener(v -> {
            Siren.stop();
            startActivity(new Intent(this, ChatActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra("peer", chat));
            finish();
        });
        root.addView(open, new LinearLayout.LayoutParams(-1, -2));

        if (Siren.talk(this)) {
            Button talk = new Button(this);
            talk.setText("🎙 কথা বলুন (ইন্টারকম)");
            talk.setOnClickListener(v -> {
                Siren.stop();
                startActivity(new Intent(this, ChatActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        .putExtra("peer", chat).putExtra("talk", true));
                finish();
            });
            root.addView(talk, new LinearLayout.LayoutParams(-1, -2));
        }

        Button close = new Button(this);
        close.setText("বন্ধ করুন");
        close.setOnClickListener(v -> { Siren.stop(); finish(); });
        root.addView(close, new LinearLayout.LayoutParams(-1, -2));

        setContentView(root);
        show(getIntent());
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        setIntent(i);
        show(i);                                   // a newer alert replaces the one on screen
    }

    private void show(Intent i) {
        chat = i.getStringExtra("chat") == null ? "" : i.getStringExtra("chat");
        txt.setText(i.getStringExtra("text") == null ? "" : i.getStringExtra("text"));
        stop.setVisibility(Siren.isOn() ? View.VISIBLE : View.GONE);
        stop.removeCallbacks(hideStop);
        int sc = Siren.secs(this);
        stop.postDelayed(hideStop, (sc <= 0 ? 300 : sc) * 1000L + 500);   // the siren ends by itself after the chosen time
        pic.setImageBitmap(null);
        String path = i.getStringExtra("img");
        if (path != null) {
            Bitmap bm = null;
            try { bm = BitmapFactory.decodeFile(path); } catch (Throwable ignored) { }
            if (bm != null) pic.setImageBitmap(bm);
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
    }
}
