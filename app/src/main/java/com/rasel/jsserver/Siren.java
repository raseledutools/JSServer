package com.rasel.jsserver;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Handler;
import android.os.Looper;

/**
 * Ambulance-style siren (two alternating tones, "hi-lo") for a CCTV person alert. The sound is made in code, so no sound file is needed.
 * It plays on the MEDIA stream and follows the phone's media volume (the volume is never changed). It rings for {@link #MAX_MS}
 * and can be switched off for this phone in the Telephone menu.
 */
final class Siren {
    private static final int RATE = 22050;
    private static final long MAX_MS = 5000;

    private static AudioTrack track;
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final Runnable autoStop = Siren::stop;

    private Siren() { }

    static synchronized boolean isOn() { return track != null; }

    static boolean enabled(Context c) { return c.getSharedPreferences("siren", Context.MODE_PRIVATE).getBoolean("on", true); }

    static void setEnabled(Context c, boolean on) {
        c.getSharedPreferences("siren", Context.MODE_PRIVATE).edit().putBoolean("on", on).apply();
        if (!on) stop();
    }

    static synchronized void start(Context c) {
        if (track != null || !enabled(c)) return;
        try {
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
                    .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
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
    }
}
