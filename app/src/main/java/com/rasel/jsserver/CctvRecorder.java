package com.rasel.jsserver;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.HandlerThread;

import org.json.JSONObject;

import org.webrtc.VideoFrame;
import org.webrtc.VideoSink;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * CCTV recording. Hooked on the WebRTC camera track (RtcCamera): every frame is scaled down to ~640 wide, ~10 fps, stamped with the
 * exact date and time, and written by the hardware H.264 encoder into 60 minute mp4 segments in the app's private folder.
 * Each finished segment (schedule window over, 15 min full, camera stopped, or leftovers at the next start) is posted at once
 * to the local chat server (POST 127.0.0.1 /tel/cam/rec). The server puts each one into the "CCTV" group and moves it to
 * Drive; the phone copy is deleted as soon as the server has accepted it.
 */
final class CctvRecorder implements VideoSink {
    /** Master switch for recording. */
    static final boolean ENABLED = true;

    private static final int MAX_W = 640;
    private static final int FPS = 10;
    private static final int BITRATE = 450000;                         // ~200 MB per hour
    private static final long SEGMENT_MS = 60L * 60 * 1000;            // one file per hour; a schedule shorter than that gives one file as long as the schedule
    private static final long UPLOAD_EVERY_MS = 30L * 60 * 1000;         // safety look-around; every finished segment wakes the uploader at once
    private static final long RETRY_MS = 10L * 60 * 1000;               // server / network not ready: try again later
    private static final long MIN_FREE_BYTES = 500L * 1024 * 1024;      // below this the oldest recordings on the phone are deleted
    private static final Object UP_LOCK = new Object();
    private static volatile String uploadingName = "";                  // the file being sent now: never deleted to make room
    private static volatile CctvRecorder current;                       // the running recorder (for NetWatch: internet is back, send now)
    private static volatile int dropped = 0;                            // old recordings deleted because the offline storage limit was reached
    private volatile boolean cfgOffline = false;                        // "offline work": keep recording and keep the files while the internet is away
    private volatile boolean cfgOffRec = true, cfgOffHold = true;       // offline: keep recording whatever the schedule says / keep the files here until the internet is back
    private volatile int cfgCapGB = 5;                                  // ... up to this many GB

    private final Context app;
    private final File dir;
    private final int port;

    // settings, followed from the server (RtcCamera passes them in setCfg)
    private volatile boolean cfgRec = true, cfgSched = false, cfgWifi = true, cfgCharging = false;
    private volatile boolean cfgReady = false;                          // no recording until the owner's settings (schedule!) have arrived
    private final Object upWake = new Object();
    private boolean kick = false;
    private volatile int schedFrom = 22 * 60, schedTo = 6 * 60;         // minutes after midnight, phone time
    private volatile boolean open = false;                               // a segment is being written
    private final AtomicBoolean closing = new AtomicBoolean(false);

    private volatile boolean stopped = false;
    private HandlerThread thread;
    private volatile Handler handler;
    private Thread uploader;
    private final AtomicBoolean busy = new AtomicBoolean(false);
    private long lastNs = 0;

    // encoder state: only touched on the "cc-rec" thread (and in stop() through that thread)
    private MediaCodec codec;
    private MediaMuxer muxer;
    private int track = -1;
    private boolean muxStarted = false, wrote = false;
    private File partFile;
    private String segName;
    private long segStartMs, firstNs, lastPtsUs, failUntil = 0;
    private int segW, segH, rot;
    private double segAspect;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

    // the exact date and time written into the picture (phone clock), redrawn once a second
    private final SimpleDateFormat stampFmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
    private long stampSec = -1;
    private int stampW, stampH, stampDispW;
    private byte[] stampA, stampY;

    CctvRecorder(Context ctx, int port) {
        this.app = ctx.getApplicationContext();
        this.dir = new File(app.getFilesDir(), "cctv");
        this.port = port;
    }

    private static int minutes(String hhmm, int def) {
        try {
            String[] p = hhmm.split(":");
            return Integer.parseInt(p[0]) * 60 + Integer.parseInt(p[1]);
        } catch (Throwable e) {
            return def;
        }
    }

    /** New settings from the server: recording on/off, time window, upload conditions. */
    void setCfg(JSONObject j) {
        cfgRec = j.optBoolean("rec", true);
        cfgReady = true;
        cfgSched = j.optBoolean("sched", false);
        schedFrom = minutes(j.optString("from", "22:00"), 22 * 60);
        schedTo = minutes(j.optString("to", "06:00"), 6 * 60);
        cfgWifi = j.optBoolean("upWifi", true);
        cfgCharging = j.optBoolean("upCharging", false);
        cfgOffline = j.optBoolean("offlineWork", false);
        cfgOffRec = j.optBoolean("offlineRecord", true);
        cfgOffHold = j.optBoolean("offlineHold", true);
        cfgCapGB = Math.max(1, Math.min(64, j.optInt("offlineCapGB", 5)));
    }

    /** Recording is on, and (when a schedule is set) the phone clock is inside the window. */
    private boolean shouldRecord() {
        if (cfgOffline && cfgOffRec && !NetWatch.up) return true;   // internet away: record whatever the schedule says, nothing may be missed
        if (!cfgReady || !cfgRec) return false;
        if (!cfgSched) return true;
        Calendar c = Calendar.getInstance();
        int m = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE);
        int a = schedFrom, b = schedTo;
        if (a == b) return true;
        return a < b ? (m >= a && m < b) : (m >= a || m < b);       // the window may run over midnight
    }

    /** Upload conditions: Wi-Fi (not metered) and / or charging, as set by the owner. */
    private boolean uploadAllowed() {
        if (cfgOffline && cfgOffHold && !NetWatch.up) return false; // internet away: the files stay on this phone, NetWatch wakes the upload when it is back
        try {
            if (cfgWifi) {
                ConnectivityManager cm = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
                Network n = cm.getActiveNetwork();
                NetworkCapabilities nc = n == null ? null : cm.getNetworkCapabilities(n);
                if (nc == null || !nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) return false;
            }
            if (cfgCharging) {
                Intent b = app.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
                if (b == null || b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) == 0) return false;
            }
        } catch (Throwable e) {
            return true;                                            // cannot tell: do not hold the footage back for ever
        }
        return true;
    }

    /** Phone storage low: delete the oldest recordings (not the one being sent) until there is room again. */
    private void ensureSpace() {
        if (cfgOffline) {                                           // the owner's limit for what may pile up on the phone: oldest go first
            long cap = cfgCapGB * 1024L * 1024L * 1024L;
            File[] mp = dir.listFiles((d, n) -> n.endsWith(".mp4"));
            if (mp != null) {
                Arrays.sort(mp);
                long total = 0;
                for (File f : mp) total += f.length();
                for (File f : mp) {
                    if (total <= cap) break;
                    if (f.getName().equals(uploadingName)) continue;
                    total -= f.length();
                    if (f.delete()) dropped++;
                }
            }
        }
        if (dir.getUsableSpace() >= MIN_FREE_BYTES) return;
        File[] old = dir.listFiles((d, n) -> n.endsWith(".mp4") || n.endsWith(".bad"));
        if (old != null) {
            Arrays.sort(old);
            for (File f : old) {
                if (dir.getUsableSpace() >= MIN_FREE_BYTES) break;
                if (f.getName().equals(uploadingName)) continue;
                f.delete();
            }
        }
        if (dir.getUsableSpace() < MIN_FREE_BYTES) throw new IllegalStateException("storage full");
    }

    void start() {
        current = this;
        dir.mkdirs();
        File[] old = dir.listFiles((d, n) -> n.endsWith(".part"));        // unfinished files of a crashed run cannot be played
        if (old != null) for (File f : old) f.delete();
        thread = new HandlerThread("cc-rec");
        thread.start();
        handler = new Handler(thread.getLooper());
        uploader = new Thread(this::uploadLoop, "cc-rec-up");
        uploader.start();
    }

    /** Closes the running segment and uploads what is finished. Blocks a moment: call it from a background thread. */
    void stop() {
        if (stopped) return;
        stopped = true;
        if (current == this) current = null;
        try { if (uploader != null) uploader.interrupt(); } catch (Throwable ignored) { }
        Handler h = handler;
        if (h != null) {
            final CountDownLatch done = new CountDownLatch(1);
            try {
                h.post(() -> {
                    try { if (codec != null) finishSegment(); } catch (Throwable ignored) { }
                    done.countDown();
                });
                done.await(8, TimeUnit.SECONDS);
            } catch (Throwable ignored) {
            }
        }
        try { if (thread != null) thread.quitSafely(); } catch (Throwable ignored) { }
        handler = null;
        thread = null;
        Thread flush = new Thread(this::uploadAll, "cc-rec-flush");       // anything not sent now goes out at the next start
        flush.start();
    }

    // ---------------------------------------------------------------- frames in

    @Override
    public void onFrame(VideoFrame frame) {
        if (stopped) return;
        long ts = frame.getTimestampNs();
        if (lastNs != 0 && ts - lastNs < 1000000000L / FPS - 5000000L) return;     // ~10 pictures a second is plenty for CCTV
        if (!shouldRecord()) {                                                     // switched off, or outside the schedule
            Handler hh = handler;
            if (open && hh != null && closing.compareAndSet(false, true)) {
                try {
                    hh.post(() -> {
                        try { if (codec != null) finishSegment(); } catch (Throwable ignored) { }
                        closing.set(false);
                    });
                } catch (Throwable e) {
                    closing.set(false);
                }
            }
            return;
        }
        if (!busy.compareAndSet(false, true)) return;                              // still busy with the previous one
        lastNs = ts;
        final Handler h = handler;
        if (h == null) {
            busy.set(false);
            return;
        }
        frame.retain();
        final VideoFrame f = frame;
        try {
            h.post(() -> {
                try {
                    encode(f);
                } catch (Throwable e) {
                    abortSegment();
                } finally {
                    f.release();
                    busy.set(false);
                }
            });
        } catch (Throwable e) {
            f.release();
            busy.set(false);
        }
    }

    private void encode(VideoFrame frame) throws Exception {
        long nowMs = System.currentTimeMillis();
        if (nowMs < failUntil) return;
        if (codec != null && nowMs - segStartMs >= SEGMENT_MS) finishSegment();

        VideoFrame.Buffer src = frame.getBuffer();
        if (codec != null) {                                           // camera switched (rotation) or other picture shape: new file
            int fr = ((frame.getRotation() % 360) + 360) % 360;
            double asp = (double) src.getWidth() / src.getHeight();
            if (fr != rot || Math.abs(asp - segAspect) > 0.02) finishSegment();
        }
        if (codec == null) startSegment(src.getWidth(), src.getHeight(), frame.getRotation(), frame.getTimestampNs());

        VideoFrame.Buffer scaled = src.cropAndScale(0, 0, src.getWidth(), src.getHeight(), segW, segH);
        VideoFrame.I420Buffer i420 = scaled.toI420();
        try {
            int idx = codec.dequeueInputBuffer(50000);
            if (idx >= 0) {
                Image img = codec.getInputImage(idx);
                if (img == null) throw new IllegalStateException("no input image");
                Image.Plane[] p = img.getPlanes();
                copyPlane(i420.getDataY(), i420.getStrideY(), p[0], segW, segH);
                copyPlane(i420.getDataU(), i420.getStrideU(), p[1], segW / 2, segH / 2);
                copyPlane(i420.getDataV(), i420.getStrideV(), p[2], segW / 2, segH / 2);
                try { stampTime(p, nowMs); } catch (Throwable ignored) { }      // never lose the picture because of the clock text
                long us = Math.max(0, (frame.getTimestampNs() - firstNs) / 1000);
                lastPtsUs = us;
                codec.queueInputBuffer(idx, 0, segW * segH * 3 / 2, us, 0);
            }
        } finally {
            i420.release();
            scaled.release();
        }
        drain(false);
    }

    /** Renders the clock text once a second: upright text, white with a black edge (alpha + luma per pixel). */
    private void buildStamp(long nowMs, int dispW) {
        String text = stampFmt.format(new Date(nowMs));
        float size = Math.max(12f, dispW / 26f);
        Paint pt = new Paint(Paint.ANTI_ALIAS_FLAG);
        pt.setTypeface(Typeface.MONOSPACE);
        pt.setTextSize(size);
        Paint.FontMetrics fm = pt.getFontMetrics();
        int w = (int) Math.ceil(pt.measureText(text)) + 6, h = (int) Math.ceil(fm.descent - fm.ascent) + 4;
        Bitmap bm = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(bm);
        pt.setStyle(Paint.Style.STROKE);
        pt.setStrokeWidth(Math.max(2f, size / 8f));
        pt.setColor(Color.BLACK);
        cv.drawText(text, 3, 2 - fm.ascent, pt);
        pt.setStyle(Paint.Style.FILL);
        pt.setColor(Color.WHITE);
        cv.drawText(text, 3, 2 - fm.ascent, pt);
        int[] px = new int[w * h];
        bm.getPixels(px, 0, w, 0, 0, w, h);
        bm.recycle();
        byte[] a = new byte[w * h], y = new byte[w * h];
        for (int i = 0; i < px.length; i++) {
            a[i] = (byte) (px[i] >>> 24);
            y[i] = (byte) (16 + ((px[i] >> 16) & 255) * 219 / 255);
        }
        stampA = a;
        stampY = y;
        stampW = w;
        stampH = h;
    }

    /** Writes the clock into the top-left corner of the picture as the viewer will see it (the file is stored unrotated, players rotate it). */
    private void stampTime(Image.Plane[] p, long nowMs) {
        boolean side = rot == 90 || rot == 270;
        int dispW = side ? segH : segW, dispH = side ? segW : segH;
        long sec = nowMs / 1000;
        if (sec != stampSec || dispW != stampDispW || stampA == null) {
            buildStamp(nowMs, dispW);
            stampSec = sec;
            stampDispW = dispW;
        }
        ByteBuffer yb = p[0].getBuffer(), ub = p[1].getBuffer(), vb = p[2].getBuffer();
        int yrs = p[0].getRowStride(), yps = p[0].getPixelStride();
        int urs = p[1].getRowStride(), ups = p[1].getPixelStride();
        int vrs = p[2].getRowStride(), vps = p[2].getPixelStride();
        for (int oy = 0; oy < stampH; oy++) {
            int dy = 6 + oy;
            if (dy >= dispH) break;
            for (int ox = 0; ox < stampW; ox++) {
                int dx = 6 + ox;
                if (dx >= dispW) break;
                int i = oy * stampW + ox, a = stampA[i] & 255;
                if (a == 0) continue;
                int sx, sy;                                          // where this displayed pixel sits in the stored picture
                if (rot == 90) { sx = dy; sy = segH - 1 - dx; }
                else if (rot == 180) { sx = segW - 1 - dx; sy = segH - 1 - dy; }
                else if (rot == 270) { sx = segW - 1 - dy; sy = dx; }
                else { sx = dx; sy = dy; }
                if (sx < 0 || sy < 0 || sx >= segW || sy >= segH) continue;
                int yi = sy * yrs + sx * yps;
                int d = yb.get(yi) & 255;
                yb.put(yi, (byte) ((d * (255 - a) + (stampY[i] & 255) * a) / 255));
                if (a > 96 && (sx & 1) == 0 && (sy & 1) == 0) {      // grey chroma under the letters: no colour fringes
                    ub.put((sy / 2) * urs + (sx / 2) * ups, (byte) 128);
                    vb.put((sy / 2) * vrs + (sx / 2) * vps, (byte) 128);
                }
            }
        }
    }

    private static void copyPlane(ByteBuffer srcBuf, int srcStride, Image.Plane dstPlane, int w, int h) {
        ByteBuffer src = srcBuf.duplicate();
        ByteBuffer dst = dstPlane.getBuffer();
        int rs = dstPlane.getRowStride(), ps = dstPlane.getPixelStride();
        byte[] row = new byte[w];
        for (int y = 0; y < h; y++) {
            src.position(y * srcStride);
            src.get(row, 0, w);
            if (ps == 1) {
                dst.position(y * rs);
                dst.put(row, 0, w);
            } else {
                int base = y * rs;
                for (int x = 0; x < w; x++) dst.put(base + x * ps, row[x]);
            }
        }
    }

    // ---------------------------------------------------------------- segments

    private void startSegment(int srcW, int srcH, int rotation, long tsNs) throws Exception {
        ensureSpace();
        int w = Math.min(MAX_W, srcW) & ~1;
        int h = (int) ((long) srcH * w / srcW) & ~1;
        segW = Math.max(16, w);
        segH = Math.max(16, h);
        segAspect = (double) srcW / srcH;
        rot = ((rotation % 360) + 360) % 360;
        firstNs = tsNs;
        lastPtsUs = 0;
        segStartMs = System.currentTimeMillis();
        segName = "cctv_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".mp4";
        partFile = new File(dir, segName + ".part");

        MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, segW, segH);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        f.setInteger(MediaFormat.KEY_BIT_RATE, BITRATE);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        codec.start();
        muxer = new MediaMuxer(partFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        track = -1;
        muxStarted = false;
        wrote = false;
        open = true;
    }

    /** Pulls finished pictures out of the encoder into the mp4 file. */
    private void drain(boolean eos) {
        int spins = 0;
        while (codec != null) {
            int idx = codec.dequeueOutputBuffer(info, eos ? 10000 : 0);
            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!eos || ++spins > 50) return;
                continue;
            }
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                track = muxer.addTrack(codec.getOutputFormat());
                muxer.setOrientationHint(rot);                    // the picture is stored as the sensor sees it; players rotate it
                muxer.start();
                muxStarted = true;
                continue;
            }
            if (idx < 0) continue;
            ByteBuffer out = codec.getOutputBuffer(idx);
            if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0;
            if (out != null && info.size > 0 && muxStarted) {
                out.position(info.offset);
                out.limit(info.offset + info.size);
                muxer.writeSampleData(track, out, info);
                wrote = true;
            }
            codec.releaseOutputBuffer(idx, false);
            if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return;
        }
    }

    /** Ends the running segment; a good file becomes cctv_*.mp4 (ready to upload), a broken one is deleted. */
    private void finishSegment() {
        File part = partFile;
        String name = segName;
        try {
            int idx = codec.dequeueInputBuffer(100000);
            if (idx >= 0) codec.queueInputBuffer(idx, 0, 0, lastPtsUs + 1000, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            drain(true);
        } catch (Throwable ignored) {
        }
        boolean good = release();
        if (good && part != null && part.length() > 0) {
            if (part.renameTo(new File(dir, name))) kickUpload();          // finished: send it to the CCTV group right away
            else part.delete();
        } else if (part != null) {
            part.delete();
        }
        partFile = null;
    }

    private void abortSegment() {
        try { release(); } catch (Throwable ignored) { }
        try { if (partFile != null) partFile.delete(); } catch (Throwable ignored) { }
        partFile = null;
        failUntil = System.currentTimeMillis() + 60000;           // do not retry on every picture
    }

    /** Closes codec and muxer. true when the mp4 was finalised with at least one picture in it. */
    private boolean release() {
        boolean good = false;
        try { if (codec != null) codec.stop(); } catch (Throwable ignored) { }
        try { if (codec != null) codec.release(); } catch (Throwable ignored) { }
        try {
            if (muxer != null) {
                if (muxStarted) {
                    muxer.stop();
                    good = wrote;
                }
                muxer.release();
            }
        } catch (Throwable ignored) {
        }
        codec = null;
        muxer = null;
        muxStarted = false;
        open = false;
        return good;
    }

    // ---------------------------------------------------------------- upload to the local chat server

    private void uploadLoop() {
        long wait = 30000;                        // leftovers of an earlier run go first
        while (!stopped) {
            synchronized (upWake) {
                if (!kick) {
                    try { upWake.wait(wait); } catch (InterruptedException ie) { return; }
                }
                kick = false;
            }
            if (stopped) return;
            wait = uploadAll() ? UPLOAD_EVERY_MS : RETRY_MS;
        }
    }

    /** The internet is back (NetWatch): send the held recordings now, not at the next look-around. */
    static void netBack() {
        CctvRecorder r = current;
        if (r != null) r.kickUpload();
    }

    /** How many finished recordings wait on this phone. */
    static int waitingCount(Context c) {
        try {
            File[] f = new File(c.getFilesDir(), "cctv").listFiles((d, n) -> n.endsWith(".mp4"));
            return f == null ? 0 : f.length;
        } catch (Throwable e) {
            return 0;
        }
    }

    /** Recordings deleted for the storage limit since the last call. */
    static int takeDropped() {
        int d = dropped;
        dropped = 0;
        return d;
    }

    private void kickUpload() {
        synchronized (upWake) {
            kick = true;
            upWake.notifyAll();
        }
    }

    /** Sends every finished segment, oldest first. false = something is left for a later try. */
    private boolean uploadAll() {
        if (!uploadAllowed()) return false;                    // wait for Wi-Fi / charger, look again in 10 minutes
        synchronized (UP_LOCK) {
            File[] files = dir.listFiles((d, n) -> n.endsWith(".mp4"));
            if (files == null || files.length == 0) return true;
            Arrays.sort(files);                   // the names carry the time
            for (File f : files) {
                if (!uploadOne(f)) return false;
            }
            return true;
        }
    }

    private static String caption(String name, long endMs) {
        // cctv_20261202_141500.mp4 (last written 15:15) -> "CCTV 2026-12-02 14:15 – 15:15"
        try {
            String d = name.substring(5, 13), t = name.substring(14, 20);
            String end = endMs > 0 ? " – " + new SimpleDateFormat("HH:mm", Locale.US).format(new Date(endMs)) : "";
            return "CCTV " + d.substring(0, 4) + "-" + d.substring(4, 6) + "-" + d.substring(6, 8)
                    + " " + t.substring(0, 2) + ":" + t.substring(2, 4) + end;
        } catch (Throwable e) {
            return "CCTV";
        }
    }

    private boolean uploadOne(File f) {
        HttpURLConnection c = null;
        try {
            String name = f.getName();
            uploadingName = name;
            String cid = "rec_" + name.substring(0, name.length() - 4);       // same file sent twice is posted once
            URL url = new URL("http://127.0.0.1:" + CameraService.portOr(port) + "/tel/cam/rec?name=" + URLEncoder.encode(name, "UTF-8")
                    + "&cid=" + cid + "&caption=" + URLEncoder.encode(caption(name, f.lastModified()), "UTF-8"));
            c = (HttpURLConnection) url.openConnection();
            c.setConnectTimeout(3000);
            c.setReadTimeout(120000);
            c.setDoOutput(true);
            c.setRequestMethod("POST");
            c.setRequestProperty("Content-Type", "video/mp4");
            c.setFixedLengthStreamingMode(f.length());
            try (InputStream in = new FileInputStream(f); OutputStream os = c.getOutputStream()) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            }
            int code = c.getResponseCode();
            if (code == 200) {
                f.delete();
                return true;
            }
            if (code == 400 || code == 413) {                     // the server will never take this one: keep it aside, do not block the rest
                f.renameTo(new File(f.getParentFile(), f.getName() + ".bad"));
                return true;
            }
            return false;                                         // 409 (no chat user yet), 5xx ...: try again later
        } catch (Throwable e) {
            return false;
        } finally {
            uploadingName = "";
            if (c != null) c.disconnect();
        }
    }
}
