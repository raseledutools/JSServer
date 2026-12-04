package com.rasel.jsserver;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;

import com.google.mediapipe.framework.image.BitmapImageBuilder;
import com.google.mediapipe.framework.image.MPImage;
import com.google.mediapipe.tasks.core.BaseOptions;
import com.google.mediapipe.tasks.vision.core.RunningMode;
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector;
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetectorResult;

import com.google.mediapipe.tasks.components.containers.Detection;

import com.google.mediapipe.tasks.vision.imageembedder.ImageEmbedder;
import com.google.mediapipe.tasks.vision.imageembedder.ImageEmbedderResult;

import android.graphics.RectF;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Finds people in a picture, on the phone itself (no internet, nothing leaves the phone). Uses the small EfficientDet-Lite0 model
 * (COCO classes) that the build puts in assets/models/person.tflite, and keeps only the "person" class.
 * If the model or the library cannot start for any reason, count() returns -1 and the caller falls back to plain motion alarms.
 */
final class PersonDetector {
    private static final String MODEL = "models/person.tflite";
    private static final String EMB_MODEL = "models/embedder.tflite";
    private static final int MAX_SIDE = 640;

    private final Context app;
    private ObjectDetector det;
    private boolean failed = false;

    PersonDetector(Context c) { this.app = c.getApplicationContext(); }

    /** Average brightness 0..255 of a picture (sampled, cheap). */
    static int meanLuma(Bitmap b) {
        if (b == null) return 128;
        int w = b.getWidth(), h = b.getHeight(), sx = Math.max(1, w / 48), sy = Math.max(1, h / 48);
        long sum = 0; int n = 0;
        for (int y = 0; y < h; y += sy) {
            for (int x = 0; x < w; x += sx) {
                int c = b.getPixel(x, y);
                sum += (((c >> 16) & 0xff) * 3 + ((c >> 8) & 0xff) * 6 + (c & 0xff)) / 10;
                n++;
            }
        }
        return n == 0 ? 128 : (int) (sum / n);
    }

    /** Dark picture -> brighter copy (gain up to 6x) so that both the person model and the owner can see something. Same bitmap if it is bright enough. */
    static Bitmap brighten(Bitmap src) {
        try {
            int m = Math.max(1, meanLuma(src));
            float gain = Math.max(1f, Math.min(6f, 110f / m));
            if (gain < 1.25f) return src;
            float off = Math.min(25f, (gain - 1f) * 4f);
            ColorMatrix cm = new ColorMatrix(new float[]{
                    gain, 0, 0, 0, off,
                    0, gain, 0, 0, off,
                    0, 0, gain, 0, off,
                    0, 0, 0, 1, 0});
            Bitmap out = Bitmap.createBitmap(src.getWidth(), src.getHeight(), Bitmap.Config.ARGB_8888);
            Paint pt = new Paint();
            pt.setColorFilter(new ColorMatrixColorFilter(cm));
            new Canvas(out).drawBitmap(src, 0, 0, pt);
            return out;
        } catch (Throwable e) {
            return src;
        }
    }

    /** People in the picture (0 = none), or -1 when detection is not available. Slow (~50-150 ms): never on the camera thread.
     *  dark = the scene is dark: the picture is brightened first and a lower score is accepted (people seen from behind or in shadow score low). */
    synchronized int count(Bitmap src, boolean dark) { return count(src, dark, dark ? 0.30f : 0.40f); }

    /** Highest person score of the last count() (also below the accepted threshold): a weak hit twice in a row still counts in person-only mode. */
    synchronized float lastMaxScore() { return lastMax; }
    synchronized boolean isFailed() { return failed; }
    private float lastMax = 0f;
    private volatile float zoneLo = 0f, zoneHi = 1f;               // only people whose middle is in this part of the picture width count

    /** lo..hi = part of the picture width (0..1) that is watched; 0,1 = everything. */
    void setZone(float lo, float hi) { zoneLo = lo; zoneHi = hi; }

    /** Same, with the lowest score that still counts as a person (lower = also people seen from behind / the side / only head and shoulders). */
    synchronized int count(Bitmap src, boolean dark, float min) {
        lastMax = 0f;
        if (failed || src == null) return -1;
        lastEmbs = new ArrayList<>();
        try {
            if (det == null) {
                BaseOptions base = BaseOptions.builder().setModelAssetPath(MODEL).build();
                ObjectDetector.ObjectDetectorOptions o = ObjectDetector.ObjectDetectorOptions.builder()
                        .setBaseOptions(base)
                        .setRunningMode(RunningMode.IMAGE)
                        .setScoreThreshold(0.12f)
                        .setMaxResults(10)
                        .setCategoryAllowlist(Collections.singletonList("person"))
                        .build();
                det = ObjectDetector.createFromOptions(app, o);
            }
            Bitmap b = src;
            int big = Math.max(src.getWidth(), src.getHeight());
            if (big > MAX_SIDE) {
                float k = MAX_SIDE / (float) big;
                b = Bitmap.createScaledBitmap(src, Math.max(1, Math.round(src.getWidth() * k)), Math.max(1, Math.round(src.getHeight() * k)), true);
            }
            if (dark) {
                Bitmap br = brighten(b);
                if (br != b) { if (b != src) b.recycle(); b = br; }
            }
            MPImage img = new BitmapImageBuilder(b).build();
            ObjectDetectorResult r = det.detect(img);
            lastEmbs = new ArrayList<>();
            if (r == null) { if (b != src) b.recycle(); return 0; }
            int n = 0;
            List<Detection> hits = new ArrayList<>();
            for (Detection d : r.detections()) {
                if (d.categories().isEmpty()) continue;
                float zx = (d.boundingBox().left + d.boundingBox().right) / 2f / Math.max(1, b.getWidth());
                if (zx < zoneLo || zx > zoneHi) continue;                  // outside the watched zone
                float sc = d.categories().get(0).score();
                if (sc > lastMax) lastMax = sc;
                if (sc >= min) { n++; hits.add(d); }
            }
            // biggest (= closest) person first; the owner names / allows that one from the photo
            Collections.sort(hits, (x, y) -> Float.compare(area(y.boundingBox()), area(x.boundingBox())));
            for (int i = 0; i < hits.size() && i < MAX_EMB; i++) {
                float[] e = embedCrop(b, hits.get(i).boundingBox());
                if (e == null) break;                                  // embedder not available: plain person count only
                lastEmbs.add(e);
            }
            if (b != src) b.recycle();
            return n;
        } catch (Throwable e) {                 // missing model file, unsupported phone, out of memory ...
            failed = true;
            close();
            return -1;
        }
    }

    // ---- who is it: appearance embedding of each person's crop (MobileNetV3, 1024 numbers, L2-normalised) ----

    static final int MAX_EMB = 3;
    static final float MATCH = 0.80f;                  // cosine similarity at or above this = same person
    private ImageEmbedder emb;
    private boolean embFailed = false;
    private List<float[]> lastEmbs = new ArrayList<>();

    private static float area(RectF r) { return Math.max(0f, r.width()) * Math.max(0f, r.height()); }

    /** Embeddings of the people found by the last count(), biggest first (may be shorter than the count, or empty). */
    synchronized List<float[]> lastEmbeddings() { return new ArrayList<>(lastEmbs); }

    private float[] embedCrop(Bitmap b, RectF r) {
        if (embFailed) return null;
        Bitmap crop = null;
        try {
            if (emb == null) {
                BaseOptions base = BaseOptions.builder().setModelAssetPath(EMB_MODEL).build();
                emb = ImageEmbedder.createFromOptions(app, ImageEmbedder.ImageEmbedderOptions.builder()
                        .setBaseOptions(base).setRunningMode(RunningMode.IMAGE).setL2Normalize(true).build());
            }
            int x = Math.max(0, Math.round(r.left)), y = Math.max(0, Math.round(r.top));
            int w = Math.min(b.getWidth() - x, Math.round(r.width())), h = Math.min(b.getHeight() - y, Math.round(r.height()));
            if (w < 24 || h < 24) return null;
            crop = Bitmap.createBitmap(b, x, y, w, h);
            ImageEmbedderResult er = emb.embed(new BitmapImageBuilder(crop).build());
            float[] v = er.embeddingResult().embeddings().get(0).floatEmbedding();
            return v == null || v.length == 0 ? null : v;
        } catch (Throwable e) {
            embFailed = true;                          // no model / unsupported phone: alarms keep working without names
            try { if (emb != null) emb.close(); } catch (Throwable ignored) { }
            emb = null;
            return null;
        } finally {
            if (crop != null && crop != b) crop.recycle();
        }
    }

    static double cosine(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length) return 0;
        double d = 0, na = 0, nb = 0;
        for (int i = 0; i < a.length; i++) { d += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i]; }
        return na == 0 || nb == 0 ? 0 : d / Math.sqrt(na * nb);
    }

    /** float embedding -> int8 (x127) -> Base64, ~1.4 KB. */
    static String pack(float[] v) {
        byte[] q = new byte[v.length];
        for (int i = 0; i < v.length; i++) q[i] = (byte) Math.max(-127, Math.min(127, Math.round(v[i] * 127f)));
        return android.util.Base64.encodeToString(q, android.util.Base64.NO_WRAP);
    }

    static float[] unpack(String s) {
        try {
            byte[] q = android.util.Base64.decode(s, android.util.Base64.NO_WRAP);
            float[] v = new float[q.length];
            for (int i = 0; i < q.length; i++) v[i] = q[i] / 127f;
            return v;
        } catch (Throwable e) {
            return null;
        }
    }

    synchronized void close() {
        try { if (det != null) det.close(); } catch (Throwable ignored) { }
        det = null;
        try { if (emb != null) emb.close(); } catch (Throwable ignored) { }
        emb = null;
    }
}
