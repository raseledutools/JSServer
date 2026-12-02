package com.rasel.jsserver;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Size;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * CC camera: this phone (the server phone) films and posts JPEG frames to its own chat server
 * (127.0.0.1, /tel/cam/push); every other phone watches them from the Telephone menu.
 * Runs as a foreground service (type camera) so it keeps filming with the screen off.
 */
public class CameraService extends Service {
    static final String ACTION_STOP = "com.rasel.jsserver.CAM_STOP";
    private static final String CHANNEL = "cam";
    private static final int NOTE_ID = 7312;

    /** true while the camera service is alive (same process as the chat screen). */
    static volatile boolean running = false;

    private HandlerThread thread;
    private Handler handler;
    private CameraDevice device;
    private CameraCaptureSession session;
    private ImageReader reader;
    private PowerManager.WakeLock wake;
    private final ExecutorService net = Executors.newSingleThreadExecutor();
    private final AtomicBoolean sending = new AtomicBoolean(false);
    private volatile boolean stopped = false;
    private volatile int viewers = 1;
    private volatile int port = 0;
    private long lastSent = 0;
    private int rotation = 90;
    private boolean front = false;

    /** True if a Telephone chat server answers on this port. Network call: never on the main thread. */
    private static boolean pingTel(int port) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/tel/ping").openConnection();
            c.setConnectTimeout(800);
            c.setReadTimeout(1500);
            if (c.getResponseCode() != 200) return false;
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[256];
                int n;
                while ((n = in.read(buf)) > 0 && bo.size() < 2048) bo.write(buf, 0, n);
                return bo.toString("UTF-8").contains("\"tel\":1");
            }
        } catch (Throwable e) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /**
     * Port of the Telephone chat server running on this phone, or 0. Looks at every registered server
     * (whatever its name) and takes the one that answers /tel/ping. Must run on a background thread.
     */
    static int chatPort(Context c) {
        for (String name : Slots.names(c)) {
            int p = Slots.portOf(c, name, 0);
            if (p > 0 && Slots.portOpen(p) && pingTel(p)) return p;
        }
        return pingTel(3000) ? 3000 : 0;
    }

    @Override
    public IBinder onBind(Intent i) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            startForegroundNow();                  // must happen every time the service is started this way
        } catch (Throwable e) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (running) return START_NOT_STICKY;      // already filming
        running = true;
        front = intent != null && intent.getBooleanExtra("front", false);
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jsserver:cam");
            wake.setReferenceCounted(false);
            wake.acquire();
        } catch (Throwable ignored) {
        }
        thread = new HandlerThread("cc-camera");
        thread.start();
        handler = new Handler(thread.getLooper());
        handler.post(this::openCamera);
        return START_NOT_STICKY;
    }

    private void startForegroundNow() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "CC Camera", NotificationManager.IMPORTANCE_LOW));
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }
        int pf = Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0;
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, ChatActivity.class), pf);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, CameraService.class).setAction(ACTION_STOP), pf);
        b.setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle("CC Camera চালু")
                .setContentText("এই ফোনের ক্যামেরা অন্য ফোনে লাইভ দেখা যাচ্ছে")
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "বন্ধ করুন", stop);
        Notification n = b.build();
        if (Build.VERSION.SDK_INT >= 30) startForeground(NOTE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
        else startForeground(NOTE_ID, n);
    }

    private String pickCamera(CameraManager cm) throws CameraAccessException {
        String any = null;
        for (String id : cm.getCameraIdList()) {
            CameraCharacteristics cc = cm.getCameraCharacteristics(id);
            Integer facing = cc.get(CameraCharacteristics.LENS_FACING);
            if (facing == null) continue;
            if (any == null) any = id;
            if (front && facing == CameraCharacteristics.LENS_FACING_FRONT) return id;
            if (!front && facing == CameraCharacteristics.LENS_FACING_BACK) return id;
        }
        return any;
    }

    @SuppressWarnings("MissingPermission")
    private void openCamera() {
        try {
            port = chatPort(this);
            if (port == 0) {
                stopSelf();
                return;
            }
            CameraManager cm = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
            String id = pickCamera(cm);
            if (id == null) {
                stopSelf();
                return;
            }
            CameraCharacteristics cc = cm.getCameraCharacteristics(id);
            Integer so = cc.get(CameraCharacteristics.SENSOR_ORIENTATION);
            rotation = so == null ? 90 : so;
            Integer facing = cc.get(CameraCharacteristics.LENS_FACING);
            front = facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT;
            StreamConfigurationMap map = cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size size = new Size(640, 480);
            if (map != null) {
                Size[] sizes = map.getOutputSizes(ImageFormat.YUV_420_888);
                long best = 0;
                if (sizes != null) {
                    for (Size s : sizes) {                    // biggest picture up to about 960x720 (keeps the stream light)
                        long a = (long) s.getWidth() * s.getHeight();
                        if (a <= 960L * 720L && a > best) { best = a; size = s; }
                    }
                }
            }
            reader = ImageReader.newInstance(size.getWidth(), size.getHeight(), ImageFormat.YUV_420_888, 2);
            reader.setOnImageAvailableListener(this::onFrame, handler);
            cm.openCamera(id, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice d) {
                    if (stopped) { d.close(); return; }
                    device = d;
                    startSession();
                }

                @Override
                public void onDisconnected(CameraDevice d) {
                    d.close();
                    stopSelf();
                }

                @Override
                public void onError(CameraDevice d, int e) {
                    d.close();
                    stopSelf();
                }
            }, handler);
        } catch (Throwable e) {
            stopSelf();
        }
    }

    @SuppressWarnings("deprecation")
    private void startSession() {
        try {
            final CaptureRequest.Builder rb = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            rb.addTarget(reader.getSurface());
            rb.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            device.createCaptureSession(Collections.singletonList(reader.getSurface()), new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession s) {
                    if (stopped) { s.close(); return; }
                    session = s;
                    try {
                        s.setRepeatingRequest(rb.build(), null, handler);
                    } catch (Throwable e) {
                        stopSelf();
                    }
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession s) {
                    stopSelf();
                }
            }, handler);
        } catch (Throwable e) {
            stopSelf();
        }
    }

    private void onFrame(ImageReader r) {
        Image im = null;
        try {
            im = r.acquireLatestImage();
            if (im == null || stopped) return;
            long now = SystemClock.elapsedRealtime();
            long gap = viewers > 0 ? 200 : 2500;           // ~5 pictures/s while someone watches, almost idle otherwise
            if (now - lastSent < gap || sending.get()) return;
            lastSent = now;
            final byte[] jpg = toJpeg(im);
            final int w = im.getWidth(), h = im.getHeight();
            sending.set(true);
            net.execute(() -> {
                try {
                    post(jpg, w, h);
                } finally {
                    sending.set(false);
                }
            });
        } catch (Throwable ignored) {
        } finally {
            if (im != null) im.close();
        }
    }

    /** YUV_420_888 -> NV21 -> JPEG. */
    private static byte[] toJpeg(Image im) {
        int w = im.getWidth(), h = im.getHeight();
        Image.Plane[] p = im.getPlanes();
        byte[] nv = new byte[w * h * 3 / 2];
        ByteBuffer y = p[0].getBuffer();
        int ys = p[0].getRowStride();
        int pos = 0;
        for (int row = 0; row < h; row++) {
            y.position(row * ys);
            y.get(nv, pos, w);
            pos += w;
        }
        ByteBuffer u = p[1].getBuffer(), v = p[2].getBuffer();
        int rs = p[1].getRowStride(), ps = p[1].getPixelStride();
        for (int row = 0; row < h / 2; row++) {
            for (int col = 0; col < w / 2; col++) {
                int idx = row * rs + col * ps;
                nv[pos++] = v.get(idx);
                nv[pos++] = u.get(idx);
            }
        }
        YuvImage yi = new YuvImage(nv, ImageFormat.NV21, w, h, null);
        ByteArrayOutputStream bos = new ByteArrayOutputStream(48 * 1024);
        yi.compressToJpeg(new Rect(0, 0, w, h), 60, bos);
        return bos.toByteArray();
    }

    private void post(byte[] jpg, int w, int h) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/tel/cam/push").openConnection();
            c.setConnectTimeout(2500);
            c.setReadTimeout(4000);
            c.setDoOutput(true);
            c.setRequestMethod("POST");
            c.setRequestProperty("Content-Type", "image/jpeg");
            c.setRequestProperty("X-Rot", String.valueOf(rotation));
            c.setRequestProperty("X-W", String.valueOf(w));
            c.setRequestProperty("X-H", String.valueOf(h));
            c.setRequestProperty("X-Cam", front ? "front" : "back");
            c.setFixedLengthStreamingMode(jpg.length);
            try (OutputStream o = c.getOutputStream()) {
                o.write(jpg);
            }
            if (c.getResponseCode() == 200) {
                try (InputStream in = c.getInputStream()) {
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    byte[] buf = new byte[256];
                    int n;
                    while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                    String body = bo.toString("UTF-8");
                    int i = body.indexOf("\"v\":");
                    if (i >= 0) {
                        int j = i + 4, k = j;
                        while (k < body.length() && Character.isDigit(body.charAt(k))) k++;
                        if (k > j) viewers = Integer.parseInt(body.substring(j, k));
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) c.disconnect();
        }
    }

    @Override
    public void onDestroy() {
        stopped = true;
        running = false;
        try { if (session != null) session.close(); } catch (Throwable ignored) { }
        try { if (device != null) device.close(); } catch (Throwable ignored) { }
        try { if (reader != null) reader.close(); } catch (Throwable ignored) { }
        try { if (thread != null) thread.quitSafely(); } catch (Throwable ignored) { }
        try { if (wake != null && wake.isHeld()) wake.release(); } catch (Throwable ignored) { }
        final int p = port;
        if (p > 0) {
            Thread t = new Thread(() -> {                    // tell the server right away, so watchers see "camera off"
                HttpURLConnection c = null;
                try {
                    c = (HttpURLConnection) new URL("http://127.0.0.1:" + p + "/tel/cam/off").openConnection();
                    c.setConnectTimeout(1500);
                    c.setReadTimeout(1500);
                    c.setDoOutput(true);
                    c.setRequestMethod("POST");
                    c.setFixedLengthStreamingMode(0);
                    c.getResponseCode();
                } catch (Throwable ignored) {
                } finally {
                    if (c != null) c.disconnect();
                }
            });
            t.start();
            try { t.join(1800); } catch (InterruptedException ignored) { }
        }
        net.shutdown();
        super.onDestroy();
    }
}
