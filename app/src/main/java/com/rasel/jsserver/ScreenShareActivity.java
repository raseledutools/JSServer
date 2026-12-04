package com.rasel.jsserver;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.widget.Toast;

/** See-through screen that asks Android's "start recording / casting your screen" question, then starts ScreenShareService. */
public class ScreenShareActivity extends Activity {
    private static final int REQ = 61;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        try {
            MediaProjectionManager m = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            startActivityForResult(m.createScreenCaptureIntent(), REQ);
        } catch (Throwable e) {
            Toast.makeText(this, "স্ক্রিন শেয়ার শুরু করা যায়নি", Toast.LENGTH_LONG).show();
            getSharedPreferences("js", MODE_PRIVATE).edit().putBoolean("scr_share", false).apply();
            finish();
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ && res == RESULT_OK && data != null) {
            ScreenShareService.start(this, res, data);
        } else {
            getSharedPreferences("js", MODE_PRIVATE).edit().putBoolean("scr_share", false).putString("scr_err", "Android এর স্ক্রিন রেকর্ড অনুমতি দেওয়া হয়নি").apply();
            Toast.makeText(this, "অনুমতি দেওয়া হয়নি, স্ক্রিন শেয়ার বন্ধ", Toast.LENGTH_LONG).show();
        }
        finish();
    }
}
