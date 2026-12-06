package com.rasel.jsserver;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.SystemClock;

/**
 * Door chime (soft three-note bell) on the server (camera) phone the moment a PERSON walks in front of the door camera (never for plain movement).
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

    /** A soft three-note bell chime (G - C - E, going up) that rings out: pleasant, but compressed hard so it carries as loud as the speaker can. */
    private static short[] build() {
        final double[] notes = {783.99, 1046.5, 1318.5};              // G5, C6, E6
        final double[] start = {0.0, 0.20, 0.40};                     // seconds
        double[] mix = new double[RATE * 18 / 10];                    // 1.8 s
        for (int k = 0; k < notes.length; k++) {
            int from = (int) (start[k] * RATE);
            for (int i = 0; from + i < mix.length; i++) {
                double s = (double) i / RATE;
                double env = Math.min(1, s / 0.004) * Math.exp(-2.6 * s);           // quick strike, long smooth ring
                double hz = notes[k];
                double w = Math.sin(2 * Math.PI * hz * s)                            // bell: fundamental + soft overtones
                        + 0.45 * Math.sin(2 * Math.PI * hz * 2.0 * s)
                        + 0.18 * Math.sin(2 * Math.PI * hz * 3.0 * s)
                        + 0.10 * Math.sin(2 * Math.PI * hz * 2.76 * s) * Math.exp(-5 * s);
                mix[from + i] += w * env * (k == notes.length - 1 ? 1.15 : 1.0);   // the last note is the accent
            }
        }
        short[] out = new short[mix.length];
        double norm = Math.tanh(2.2);
        for (int i = 0; i < mix.length; i++) {
            double fade = Math.min(1, (mix.length - i) / (RATE * 0.12));            // no click at the end
            out[i] = (short) (Math.tanh(2.2 * mix[i] * 0.55) / norm * fade * 0.97 * 32767);   // soft limiter: loud but not harsh
        }
        return out;
    }
}
