package com.rasel.jsserver;

import android.content.Context;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.SystemClock;

/**
 * "Tit": a short beep on the server (camera) phone the moment somebody walks in front of the door camera.
 * Works in every mode (WebRTC, JPEG, battery safe). Plays on the alarm stream, so it is heard even when the phone is on silent;
 * the alarm volume is raised to at least 70% for the beep and put back after. Owner switch: "doorBeep" (on by default).
 */
final class DoorBeep {
    private static final long GAP_MS = 8000;               // one beep per entry, not again and again while he stands there
    private static long lastAt = 0;

    private DoorBeep() { }

    static void play(Context c) { play(c, false); }

    /** force = ignore the gap (the test button). */
    static void play(final Context c, boolean force) {
        long now = SystemClock.elapsedRealtime();
        synchronized (DoorBeep.class) {
            if (!force && lastAt != 0 && now - lastAt < GAP_MS) return;
            lastAt = now;
        }
        final Context app = c.getApplicationContext();
        new Thread(() -> {
            AudioManager am = null;
            int saved = -1;
            ToneGenerator tg = null;
            try {
                am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
                try {
                    int max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM);
                    saved = am.getStreamVolume(AudioManager.STREAM_ALARM);
                    int want = (int) Math.ceil(max * 0.7);
                    if (saved < want) am.setStreamVolume(AudioManager.STREAM_ALARM, want, 0);
                    else saved = -1;
                } catch (Throwable e) { saved = -1; }
                tg = new ToneGenerator(AudioManager.STREAM_ALARM, 100);
                tg.startTone(ToneGenerator.TONE_PROP_BEEP, 220);         // "tit"
                Thread.sleep(380);
            } catch (Throwable ignored) {
            } finally {
                try { if (tg != null) tg.release(); } catch (Throwable ignored) { }
                try { if (am != null && saved >= 0) am.setStreamVolume(AudioManager.STREAM_ALARM, saved, 0); } catch (Throwable ignored) { }
            }
        }, "cc-beep").start();
    }
}
