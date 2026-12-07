package com.rasel.jsserver;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.os.SystemClock;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;

import java.util.Locale;

/**
 * Spoken warning on the CCTV (server) phone itself: when a person who is not allowed walks in front of the camera, the phone says
 * a loud warning in Bangla (the alarm volume is raised to the maximum while it speaks and put back after). Owner switch: "voice".
 * Needs a Bangla voice in the phone's text-to-speech (Google TTS: bn-BD / bn-IN); without one it speaks English so it is never silent.
 * Recording and the normal alert are not touched: this only adds the voice.
 */
final class VoiceWarn {
    private static final long GAP_MS = 20000;                  // not again and again while he stands there
    private static final String[] BN = {
            "সতর্কতা! সতর্কতা! আপনি অনুমতি ছাড়া এই ঘরে প্রবেশ করেছেন। এখানকার সবকিছু ক্যামেরায় রেকর্ড হচ্ছে। এখনই বেরিয়ে যান।",
            "সাবধান! এখানে অচেনা মানুষ ঢুকেছে। আপনার ছবি ও ভিডিও রেকর্ড করা হচ্ছে। মালিককে জানানো হয়েছে। দয়া করে এখনই চলে যান।",
    };
    private static final String EN = "Warning! Warning! You have entered without permission. Everything here is being recorded. Leave immediately.";

    private static TextToSpeech tts;
    private static boolean ready = false, bn = false, pending = false;
    private static long lastAt = 0;
    private static int idx = 0, savedVol = -1;
    private static AudioManager am;
    private static Context app;
    private static String mine = "";
    private static boolean offlineNow = false, offVoiceSet = false;

    private VoiceWarn() { }

    /** Loads the voice in advance (when the switch is turned on), so the first warning does not wait for the speech engine to start. */
    static synchronized void prepare(Context c) {
        app = c.getApplicationContext();
        if (tts == null) { pending = false; init(); }
    }

    /** custom = the sentence the owner wrote in the controller's CCTV settings (empty = the built-in warnings). */
    static void speak(Context c, String custom) {
        speak(c, custom, false);
    }

    /** offline = the internet is away: only a voice that is installed on the phone is used (a network voice would stay silent). */
    static synchronized void speak(Context c, String custom, boolean offline) {
        offlineNow = offline;
        long now = SystemClock.elapsedRealtime();
        if (now - lastAt < GAP_MS) return;
        lastAt = now;
        mine = custom == null ? "" : custom.trim();
        app = c.getApplicationContext();
        if (tts == null) { pending = true; init(); return; }
        if (ready) say(); else pending = true;
    }

    private static void init() {
        try {
            tts = new TextToSpeech(app, st -> {
                synchronized (VoiceWarn.class) {
                    if (st != TextToSpeech.SUCCESS || tts == null) { tts = null; return; }
                    bn = setLang(new Locale("bn", "BD")) || setLang(new Locale("bn", "IN"));
                    if (!bn) setLang(Locale.US);
                    try {
                        tts.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
                        tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                            @Override public void onStart(String id) { }
                            @Override public void onDone(String id) { restoreVolume(); }
                            @Override public void onError(String id) { restoreVolume(); }
                        });
                    } catch (Throwable ignored) { }
                    ready = true;
                    if (pending) { pending = false; say(); }
                }
            });
        } catch (Throwable e) {
            tts = null;
        }
    }

    private static boolean setLang(Locale l) {
        try {
            int r = tts.isLanguageAvailable(l);
            if (r >= TextToSpeech.LANG_AVAILABLE) return tts.setLanguage(l) >= TextToSpeech.LANG_AVAILABLE;
        } catch (Throwable ignored) { }
        return false;
    }

    private static void say() {
        try {
            boostVolume();
            boolean b = bn;
            if (offlineNow) {
                b = pickOffline();
                offVoiceSet = true;
            } else if (offVoiceSet) {                                   // back online: the normal voice again
                offVoiceSet = false;
                bn = setLang(new Locale("bn", "BD")) || setLang(new Locale("bn", "IN"));
                if (!bn) setLang(Locale.US);
                b = bn;
            }
            String t = b ? BN[idx++ % BN.length] : EN;
            if (mine.length() > 0 && (b || !mine.matches(".*[\\u0980-\\u09FF].*"))) t = mine;   // own words (Bangla text needs a Bangla voice)
            tts.speak(t, TextToSpeech.QUEUE_FLUSH, null, "vw1");
            tts.speak(t, TextToSpeech.QUEUE_ADD, null, "vw2");      // said twice, so it is heard even when the first words are missed
        } catch (Throwable e) {
            restoreVolume();
        }
    }

    /** Chooses an installed voice (needs no internet): Bangla if there is one, else English. true = Bangla. */
    private static boolean pickOffline() {
        try {
            java.util.Set<android.speech.tts.Voice> vs = tts.getVoices();
            android.speech.tts.Voice bnV = null, enV = null;
            if (vs != null) {
                for (android.speech.tts.Voice v : vs) {
                    if (v.isNetworkConnectionRequired()) continue;
                    java.util.Set<String> f = v.getFeatures();
                    if (f != null && f.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)) continue;
                    String lang = v.getLocale().getLanguage();
                    if ("bn".equals(lang) && bnV == null) bnV = v;
                    else if ("en".equals(lang) && enV == null) enV = v;
                }
            }
            if (bnV != null) { tts.setVoice(bnV); return true; }
            if (enV != null) tts.setVoice(enV);
        } catch (Throwable ignored) { }
        return false;
    }

    private static void boostVolume() {
        try {
            if (am == null) am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
            if (am != null && savedVol < 0) {
                savedVol = am.getStreamVolume(AudioManager.STREAM_ALARM);
                am.setStreamVolume(AudioManager.STREAM_ALARM, am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0);
            }
        } catch (Throwable ignored) { }
    }

    private static synchronized void restoreVolume() {
        try {
            if (tts != null && tts.isSpeaking()) return;           // the second sentence is still coming
            if (am != null && savedVol >= 0) { am.setStreamVolume(AudioManager.STREAM_ALARM, savedVol, 0); }
        } catch (Throwable ignored) { }
        savedVol = -1;
    }

    static synchronized void stop() {
        try { if (tts != null) { tts.stop(); tts.shutdown(); } } catch (Throwable ignored) { }
        tts = null; ready = false; pending = false;
        restoreVolume();
    }
}
