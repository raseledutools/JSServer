package com.rasel.jsserver;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Handler;
import android.os.Looper;

/**
 * Ambulance-style siren (two alternating tones, "hi-lo") for a CCTV person alert. The sound is made in code, so no sound file is needed.
 * It plays on the ALARM stream (so it is heard even when the phone is on silent / vibrate), with the alarm volume raised to the maximum
 * while it runs (the old volume is put back when it stops). It keeps going until stop() (button / opening the chat) or {@link #MAX_MS}.
 */
final class Siren {
    private static final int RATE = 22050;
    private static final long MAX_MS = 60000;

    private static AudioTrack track;
    private static Context app;
    private static int oldVol = -1;
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final Runnable autoStop = Siren::stop;

    private Siren() { }

    static synchronized boolean isOn() { return track != null; }

    static synchronized void start(Context c) {
        if (track != null) { main.removeCallbacks(autoStop); main.postDelayed(autoStop, MAX_MS); return; }
        try {
            app = c.getApplicationContext();
            AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
            oldVol = am.getStreamVolume(AudioManager.STREAM_ALARM);
            am.setStreamVolume(AudioManager.STREAM_ALARM, am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0);

            // one cycle: 0.45 s at 960 Hz, then 0.45 s at 770 Hz (a little 3rd harmonic makes it sharp and loud)
            int seg = (int) (RATE * 0.45);
            short[] pcm = new short[seg * 2];
            double[] hz = {960, 770};
            for (int s = 0; s < 2; s++) {
                for (int i = 0; i < seg; i++) {
                    double t = i / (double) RATE, ph = 2 * Math.PI * hz[s] * t;
                    double env = Math.min(1.0, Math.min(i, seg - 1 - i) / 200.0);     // short fade: no clicks between the tones
                    double v = (Math.sin(ph) + 0.35 * Math.sin(3 * ph)) / 1.35;
                    pcm[s * seg + i] = (short) (v * env * 30000);
                }
            }
            AudioTrack t = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                    .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(pcm.length * 2)
                    .build();
            t.write(pcm, 0, pcm.length);
            t.setLoopPoints(0, pcm.length, -1);
            t.play();
            track = t;
            main.postDelayed(autoStop, MAX_MS);
        } catch (Throwable e) {
            track = null;
            restoreVolume();
        }
    }

    static synchronized void stop() {
        main.removeCallbacks(autoStop);
        AudioTrack t = track;
        track = null;
        if (t != null) {
            try { t.stop(); } catch (Throwable ignored) { }
            try { t.release(); } catch (Throwable ignored) { }
        }
        restoreVolume();
    }

    private static void restoreVolume() {
        try {
            if (app != null && oldVol >= 0) {
                ((AudioManager) app.getSystemService(Context.AUDIO_SERVICE)).setStreamVolume(AudioManager.STREAM_ALARM, oldVol, 0);
            }
        } catch (Throwable ignored) {
        }
        oldVol = -1;
    }
}
