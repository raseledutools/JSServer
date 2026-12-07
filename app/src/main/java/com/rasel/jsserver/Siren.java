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
 * It plays on the MEDIA stream and follows the phone's media volume; only when the owner switches "boost" on is the volume raised to
 * the maximum while it rings (and put back after). It rings for the chosen time (5 / 10 / 30 s or until stopped) and can be
 * switched off for this phone in the Telephone menu.
 */
final class Siren {
    private static final int RATE = 22050;
    private static final long CAP_MS = 5 * 60 * 1000;          // "until stopped" still ends after 5 minutes
    private static int savedVol = -1;                           // media volume before the boost
    private static AudioManager boosted;

    private static AudioTrack track;
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final Runnable autoStop = Siren::stop;

    private Siren() { }

    static synchronized boolean isOn() { return track != null; }

    static boolean enabled(Context c) { return c.getSharedPreferences("siren", Context.MODE_PRIVATE).getBoolean("on", true); }

    static boolean boost(Context c) { return c.getSharedPreferences("siren", Context.MODE_PRIVATE).getBoolean("boost", false); }
    static void setBoost(Context c, boolean on) { c.getSharedPreferences("siren", Context.MODE_PRIVATE).edit().putBoolean("boost", on).apply(); }
    /** Seconds the siren rings: 5, 10, 30, or 0 = until it is stopped by hand. */
    static int secs(Context c) { return c.getSharedPreferences("siren", Context.MODE_PRIVATE).getInt("secs", 5); }
    static void setSecs(Context c, int s) { c.getSharedPreferences("siren", Context.MODE_PRIVATE).edit().putInt("secs", s == 0 ? 0 : Math.max(3, Math.min(120, s))).apply(); }

    /** "Talk" button on the full-screen alert (opens the live camera with the microphone on). */
    static boolean talk(Context c) { return c.getSharedPreferences("siren", Context.MODE_PRIVATE).getBoolean("talk", false); }
    static void setTalk(Context c, boolean on) { c.getSharedPreferences("siren", Context.MODE_PRIVATE).edit().putBoolean("talk", on).apply(); }

    static void setEnabled(Context c, boolean on) {
        c.getSharedPreferences("siren", Context.MODE_PRIVATE).edit().putBoolean("on", on).apply();
        if (!on) stop();
    }

    static synchronized void start(Context c) {
        start(c, false);
    }

    /** Helper command "find my phone": rings for one minute, loud, even when the CCTV siren is switched off. */
    static synchronized void startFind(Context c) {
        start(c, true, 60000L);
    }

    /** Offline work: nobody can be told while the internet is away, so the camera phone itself rings (loud, `ms` long). */
    static synchronized void startLocal(Context c, long ms) {
        start(c, true, ms);
    }

    private static synchronized void start(Context c, boolean find) {
        start(c, find, 0L);
    }

    private static synchronized void start(Context c, boolean find, long forMs) {
        if (track != null || (!find && !enabled(c))) return;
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
            if (find || boost(c)) {                                              // owner wants it loud whatever the media volume is: raised now, put back on stop
                try {
                    AudioManager am = (AudioManager) c.getApplicationContext().getSystemService(Context.AUDIO_SERVICE);
                    if (am != null && savedVol < 0) {
                        savedVol = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                        boosted = am;
                        am.setStreamVolume(AudioManager.STREAM_MUSIC, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC), 0);
                    }
                } catch (Throwable ignored) { }
            }
            t.play();
            track = t;
            int sc = secs(c);
            main.postDelayed(autoStop, forMs > 0 ? forMs : find ? 60000L : sc <= 0 ? CAP_MS : sc * 1000L);
        } catch (Throwable e) {
            track = null;
        }
    }

    static synchronized void stop() {
        main.removeCallbacks(autoStop);
        if (savedVol >= 0 && boosted != null) {
            try { boosted.setStreamVolume(AudioManager.STREAM_MUSIC, savedVol, 0); } catch (Throwable ignored) { }
        }
        savedVol = -1;
        boosted = null;
        AudioTrack t = track;
        track = null;
        if (t != null) {
            try { t.stop(); } catch (Throwable ignored) { }
            try { t.release(); } catch (Throwable ignored) { }
        }
    }
}
