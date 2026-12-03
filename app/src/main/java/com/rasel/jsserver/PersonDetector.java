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

import java.util.Collections;

/**
 * Finds people in a picture, on the phone itself (no internet, nothing leaves the phone). Uses the small EfficientDet-Lite0 model
 * (COCO classes) that the build puts in assets/models/person.tflite, and keeps only the "person" class.
 * If the model or the library cannot start for any reason, count() returns -1 and the caller falls back to plain motion alarms.
 */
final class PersonDetector {
    private static final String MODEL = "models/person.tflite";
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
    synchronized int count(Bitmap src, boolean dark) {
        if (failed || src == null) return -1;
        try {
            if (det == null) {
                BaseOptions base = BaseOptions.builder().setModelAssetPath(MODEL).build();
                ObjectDetector.ObjectDetectorOptions o = ObjectDetector.ObjectDetectorOptions.builder()
                        .setBaseOptions(base)
                        .setRunningMode(RunningMode.IMAGE)
                        .setScoreThreshold(0.25f)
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
            if (b != src) b.recycle();
            if (r == null) return 0;
            float min = dark ? 0.30f : 0.40f;
            int n = 0;
            for (Detection d : r.detections()) {
                if (!d.categories().isEmpty() && d.categories().get(0).score() >= min) n++;
            }
            return n;
        } catch (Throwable e) {                 // missing model file, unsupported phone, out of memory ...
            failed = true;
            close();
            return -1;
        }
    }

    synchronized void close() {
        try { if (det != null) det.close(); } catch (Throwable ignored) { }
        det = null;
    }
}
