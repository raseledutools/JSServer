package com.rasel.jsserver;

import android.graphics.Bitmap;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import java.io.File;
import java.nio.ByteBuffer;
import java.util.List;

/**
 * Makes a short mp4 from a few still pictures taken around an alert (a few before and after it), using the phone's own H.264 encoder.
 * The pictures keep their real time distance, so the clip plays at normal speed (a picture every ~0.5 s: choppy, but you see
 * what happened before and after). Never throws: returns false when the phone cannot do it.
 */
final class AlertClip {
    private AlertClip() { }

    static boolean encode(List<Bitmap> frames, long[] tsMs, File out) {
        MediaCodec codec = null;
        MediaMuxer mux = null;
        boolean muxStarted = false, ok = false;
        try {
            if (frames == null || frames.size() < 2) return false;
            int w = frames.get(0).getWidth() & ~1, h = frames.get(0).getHeight() & ~1;
            if (w < 64 || h < 64) return false;
            MediaFormat f = MediaFormat.createVideoFormat("video/avc", w, h);
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            f.setInteger(MediaFormat.KEY_BIT_RATE, 700000);
            f.setInteger(MediaFormat.KEY_FRAME_RATE, 2);
            f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            codec = MediaCodec.createEncoderByType("video/avc");
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
            mux = new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int track = -1;
            MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
            long t0 = tsMs[0];
            int i = 0;
            boolean eosSent = false, done = false;
            long deadline = System.currentTimeMillis() + 60000;
            while (!done && System.currentTimeMillis() < deadline) {
                if (!eosSent) {
                    int ii = codec.dequeueInputBuffer(10000);
                    if (ii >= 0) {
                        if (i < frames.size()) {
                            Bitmap b = frames.get(i);
                            if (b.getWidth() != w || b.getHeight() != h) b = Bitmap.createScaledBitmap(b, w, h, true);
                            int[] px = new int[w * h];
                            b.getPixels(px, 0, w, 0, 0, w, h);
                            Image img = codec.getInputImage(ii);
                            if (img == null) return false;
                            fill(img, px, w, h);
                            codec.queueInputBuffer(ii, 0, w * h * 3 / 2, (tsMs[i] - t0) * 1000L, 0);
                            i++;
                        } else {
                            codec.queueInputBuffer(ii, 0, 0, (tsMs[tsMs.length - 1] - t0 + 500) * 1000L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            eosSent = true;
                        }
                    }
                }
                int oi = codec.dequeueOutputBuffer(bi, 10000);
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = mux.addTrack(codec.getOutputFormat());
                    mux.start();
                    muxStarted = true;
                } else if (oi >= 0) {
                    ByteBuffer ob = codec.getOutputBuffer(oi);
                    if ((bi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) bi.size = 0;
                    if (bi.size > 0 && muxStarted && ob != null) {
                        ob.position(bi.offset);
                        ob.limit(bi.offset + bi.size);
                        mux.writeSampleData(track, ob, bi);
                    }
                    codec.releaseOutputBuffer(oi, false);
                    if ((bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) done = true;
                }
            }
            ok = done && muxStarted;
        } catch (Throwable e) {
            ok = false;
        } finally {
            try { if (codec != null) { codec.stop(); codec.release(); } } catch (Throwable ignored) { }
            try { if (mux != null) { if (muxStarted) mux.stop(); mux.release(); } } catch (Throwable ignored) { ok = false; }
        }
        if (!ok) out.delete();
        return ok;
    }

    /** ARGB pixels -> the encoder's YUV 4:2:0 picture (any plane layout the phone uses). */
    private static void fill(Image img, int[] px, int w, int h) {
        Image.Plane[] pl = img.getPlanes();
        ByteBuffer yb = pl[0].getBuffer(), ub = pl[1].getBuffer(), vb = pl[2].getBuffer();
        int ys = pl[0].getRowStride(), us = pl[1].getRowStride(), vs = pl[2].getRowStride();
        int ups = pl[1].getPixelStride(), vps = pl[2].getPixelStride();
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int c = px[y * w + x];
                int r = (c >> 16) & 0xff, g = (c >> 8) & 0xff, b = c & 0xff;
                yb.put(y * ys + x, (byte) (((66 * r + 129 * g + 25 * b + 128) >> 8) + 16));
                if ((y & 1) == 0 && (x & 1) == 0) {
                    ub.put((y / 2) * us + (x / 2) * ups, (byte) (((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128));
                    vb.put((y / 2) * vs + (x / 2) * vps, (byte) (((112 * r - 94 * g - 18 * b + 128) >> 8) + 128));
                }
            }
        }
    }
}
