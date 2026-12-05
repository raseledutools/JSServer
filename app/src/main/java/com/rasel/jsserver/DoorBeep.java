package com.rasel.jsserver;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.SystemClock;

/**
 * Door chime ("ding-dong", like a shop door sensor) on the server (camera) phone the moment somebody walks in front of the door camera.
 * Works in every mode (WebRTC, JPEG, battery safe). Plays on the alarm stream, so it is heard even when the phone is on silent;
 * the alarm volume is raised to the maximum for the chime and put back after. Owner switch: "doorBeep" (on by default).
 */
final class DoorBeep {
    private static final long GAP_MS = 8000;               // one chime per entry, not again and again while he stands there
    private static final int RATE = 44100;
    private static long lastAt = 0;
    private static final Object PLAYING = new Object();    // two chimes at once would lose the saved volume
    private static short[] chime;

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
            synchronized (PLAYING) { ring(app); }
        }, "cc-beep").start();
    }

    private static void ring(Context app) {
        AudioManager am = null;
        int saved = -1;
        AudioTrack t = null;
        try {
            am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
            try {
                int max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM);
                saved = am.getStreamVolume(AudioManager.STREAM_ALARM);
                if (saved < max) am.setStreamVolume(AudioManager.STREAM_ALARM, max, 0);
                else saved = -1;
            } catch (Throwable e) { saved = -1; }
            if (chime == null) chime = build();
            t = new AudioTrack(
                    new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build(),
                    new AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
                    chime.length * 2, AudioTrack.MODE_STATIC, AudioManager.AUDIO_SESSION_ID_GENERATE);
            t.write(chime, 0, chime.length);
            t.play();
            Thread.sleep(chime.length * 1000L / RATE + 150);
        } catch (Throwable ignored) {
        } finally {
            try { if (t != null) t.release(); } catch (Throwable ignored) { }
            try { if (am != null && saved >= 0) am.setStreamVolume(AudioManager.STREAM_ALARM, saved, 0); } catch (Throwable ignored) { }
        }
    }

    /** "ding" (high) then "dong" (lower), each ringing out like a bell. */
    private static short[] build() {
        short[] out = new short[RATE * 17 / 10];                          // 1.7 s
        add(out, 0, RATE * 6 / 10, 1318.5);                               // ding: E6
        add(out, RATE / 2, out.length - RATE / 2, 1046.5);                // dong: C6
        return out;
    }

    private static void add(short[] out, int from, int len, double hz) {
        for (int i = 0; i < len && from + i < out.length; i++) {
            double s = (double) i / RATE;
            double env = Math.min(1, s / 0.005) * Math.exp(-1.6 * s) * Math.min(1, (len - i) / (RATE * 0.05));
            double w = Math.sin(2 * Math.PI * hz * s) + 0.5 * Math.sin(4 * Math.PI * hz * s) + 0.25 * Math.sin(6 * Math.PI * hz * s);
            double v = out[from + i] / 32767.0 + Math.tanh(2.5 * w) * env;      // driven hard: a phone speaker carries it farther
            out[from + i] = (short) (Math.max(-1, Math.min(1, v)) * 32767);
        }
    }
}
