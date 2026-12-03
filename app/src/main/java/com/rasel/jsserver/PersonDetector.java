package com.rasel.jsserver;

import android.content.Context;
import android.graphics.Bitmap;

import com.google.mediapipe.framework.image.BitmapImageBuilder;
import com.google.mediapipe.framework.image.MPImage;
import com.google.mediapipe.tasks.core.BaseOptions;
import com.google.mediapipe.tasks.vision.core.RunningMode;
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector;
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetectorResult;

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

    /** People in the picture (0 = none), or -1 when detection is not available. Slow (~50-150 ms): never on the camera thread. */
    synchronized int count(Bitmap src) {
        if (failed || src == null) return -1;
        try {
            if (det == null) {
                BaseOptions base = BaseOptions.builder().setModelAssetPath(MODEL).build();
                ObjectDetector.ObjectDetectorOptions o = ObjectDetector.ObjectDetectorOptions.builder()
                        .setBaseOptions(base)
                        .setRunningMode(RunningMode.IMAGE)
                        .setScoreThreshold(0.45f)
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
            MPImage img = new BitmapImageBuilder(b).build();
            ObjectDetectorResult r = det.detect(img);
            if (b != src) b.recycle();
            return r == null ? 0 : r.detections().size();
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
