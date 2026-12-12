package com.rasel.jsserver;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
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

import org.json.JSONObject;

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
    private final Object lock = new Object();
    private volatile byte[] latest = null;               // newest picture; the sender thread always takes the newest one
    private Thread sender, viewerThread;
    private volatile boolean stopped = false;
    private volatile int viewers = 1;
    private volatile int quality = 55;              // JPEG quality and picture gap adapt to how congested the viewers' network is
    private volatile long frameGap = 40;
    private volatile int port = 0;
    private long lastSent = 0;
    private int rotation = 90;
    private boolean front = false;
    private boolean rtcMode = false;                 // true: smooth WebRTC video instead of JPEG pictures
    private volatile RtcCamera rtcCam;

    // --- owner controls (from the server's settings, see cfgLoop) ---
    private int gen = 0;                                  // JPEG pipeline generation: a restart makes the old threads / callbacks quit
    private volatile boolean torch = false;               // JPEG mode: light wanted
    private volatile boolean jpegFlash = false;           // the open camera has a light
    private volatile String qPreset = "mid";              // JPEG picture size: low 320x240, mid 640x480, high 1280x720
    private CaptureRequest.Builder jpegReq;
    private Thread cfgThread;
    private volatile JSONObject lastCfg;
    private String reqSide = "", reqQ = "mid", reqMode = "";
    private final AtomicBoolean switching = new AtomicBoolean(false);
    private volatile boolean autoPaused = false;          // paused by us because the chat server is gone (resumes by itself when it is back)
    private Thread watchThread;
    /** Port of the chat server right now (it may be restarted on another port; everything that talks to it reads this). */
    static volatile int livePort = 0;
    static int portOr(int fallback) { return livePort > 0 ? livePort : fallback; }
    private volatile boolean paused = false;              // owner switched the camera off from the controller (the service stays, the camera is released)

    // --- battery safe mode (owner switch "batterySafe"): no live picture at all, ONE thread (safeLoop) instead of five loops, only
    //     "person seen -> photo + clip (5 s before / 5 s after) in the CCTV group"; other apps are kept asleep ---
    private volatile boolean safe = false;
    private volatile int loopGen = 0;                     // every start of the loops gets a new number; older loops end by themselves
    private Thread safeThread;
    private final Object safeWake = new Object();
    private volatile boolean motionPending = false;
    private volatile boolean sfFast = false;              // safe mode option: high detection / fast response (checks more often, more sensitive)
    private volatile long clipAt = 0, clipDueAt = 0;      // safe mode: when the alert was, when its 5 s 'after' part is complete
    private volatile int cfgCode = 0;
    private volatile boolean serverGone = false;
    private long safeRev = 0, lastFreeze = 0;
    private int jpegRetries = 0;

    // --- motion alarm: movement in front of the camera -> alert message in the CCTV group, light on (settings: see applyMotionCfg) ---
    private final MotionDetector motionDet = new MotionDetector(this::onMotion);
    private volatile boolean motionTorchWanted = true;    // owner: light on when something moves
    private volatile boolean motionTorchActive = false;   // the light is on because of movement right now
    private volatile long lastMotionAt = 0;
    private volatile int motionHold = 3;                  // seconds the light stays on after it was switched on by a detection
    private volatile long torchOnAt = 0, torchOffAt = 0;  // when the detection light went on / off (no blinking: a pause before it may light again)
    private volatile String voiceText = "";                    // owner's own warning sentence (empty = built-in)
    private volatile boolean voiceWarn = false;               // the camera phone itself speaks a loud Bangla warning for a person who is not allowed
    private volatile long peopleCacheAt = 0;
    private volatile org.json.JSONArray peopleCache = null;   // last named / allowed list that was read from the chat server
    private volatile long lastKnownPost = 0;
    private volatile boolean offlineWork = false, offlineSiren = true, offlineVoice = true, offlineLight = true, offlineChime = true;
    private boolean off() { return offlineWork && !NetWatch.up; }                     // the internet is away and the owner uses offline work
    private boolean voiceOn() { return voiceWarn || (off() && offlineVoice); }         // offline switches: ON = done while offline, OFF = the normal setting decides
    private boolean torchWanted() { return motionTorchWanted || (off() && offlineLight); }
    private boolean chimeOn() { return doorBeepOn || (off() && offlineChime); }
    //   // "offline work": when the internet is away the siren rings on this phone (people only)
    private volatile long lastLocalSirenAt = 0;
    private final NetWatch.Listener netListener = new NetWatch.Listener() {
        @Override public void onDown() { }                                   // nothing to do: CctvRecorder keeps recording and keeps its files, the siren rings here
        @Override public void onUp(long downMs, int detections) { backOnline(downMs, detections); }
    };              // last quiet photo of an allowed person
    private volatile boolean torchWantedNow = false;
    private long lastMotionPost = 0;
    private Thread motionThread;
    private volatile boolean motionPerson = true;          // owner: alarm only when a person is seen (else any movement)
    private volatile boolean motionPhoto = true;           // owner: send a photo with the alert
    private volatile boolean detPerson = false;            // owner's mode: false = movement (then person check), true = person-only scan (no movement needed)
    // door traffic: how many people came in / went out, reported every hour (normal modes only: it needs the continuous look)
    private volatile boolean trafficOn = true;
    private volatile String trafficIn = "near";                // the movement that means "came in": near (towards the camera) / far / lr / rl
    private final Object tLock = new Object();
    private int tN = 0, hIn = 0, hOut = 0, hUnk = 0, dIn = 0, dOut = 0, hourKey = -1, dayKey = -1;
    private long tFirstT = 0, tLastT = 0;
    private float tFirstCx = 0, tLastCx = 0, tFirstA = 0, tLastA = 0;
    private volatile long reportDone = 0;
    private Thread trafficThread;
    private volatile boolean doorBeepOn = true;            // owner: "tit" beep + a kept copy of the picture when somebody enters (every mode)
    private volatile long testDone = 0;                    // owner's test button: the newest test request already answered
    private volatile boolean detOn = true;                 // owner: detection switched on
    private volatile String detSens = "mid";
    private Thread personThread;
    private volatile boolean stranger = false, lineCross = false, lineLR = true, loiter = false, objAnimal = false, objVehicle = false, objBag = false;
    private volatile int loiterSecs = 20;
    private float prevCx = -1f;                            // line cross: where the biggest person was a moment ago
    private long prevCxT = 0, presenceStart = 0, presenceLast = 0, bagSince = 0, bagLastSeen = 0;
    private boolean loiterDone = false, bagDone = false;
    private float bagX = -1f, bagY = -1f;
    private final long[] objSeen = new long[2];            // last time an animal / a vehicle was seen
    private volatile boolean photoBox = false, photoMulti = false, clipOn = false, devWarn = false;
    private volatile long gapMs = 60000;                   // like the server's motionGap: extra photos / clips are made at most this often
    private final java.util.ArrayList<Object[]> clipRing = new java.util.ArrayList<>();   // {Bitmap small picture, Long time}: the last ~15 s
    private Thread clipThread;
    private final AtomicBoolean clipBusy = new AtomicBoolean(false), extraBusy = new AtomicBoolean(false);
    private long lastClipAt = 0, lastExtraAt = 0;
    private int devTick = 0, lastBatt = 100;
    private int wifiState = -1;                             // -1 unknown, 1 Wi-Fi, 0 no Wi-Fi
    private volatile boolean dSched = false;               // detection only inside a time window
    private volatile int dFromMin = 22 * 60, dToMin = 6 * 60;
    private int beepWeak = 0; private long beepWeakAt = 0;      // chime: doubtful person hits in a row
    private int scanWeak = 0;                              // person-only scan: weak hits in a row
    private final ExecutorService motionExec = Executors.newSingleThreadExecutor();   // person check + photo upload, never on the camera thread
    private final AtomicBoolean checking = new AtomicBoolean(false);
    private PersonDetector personDet;
    private volatile boolean night = false;               // the scene is dark: extra exposure, brighter photos, light first
    private volatile long latestAt = 0;                   // when `latest` was last made
    private volatile boolean snapNow = false;             // JPEG mode: the next picture must be made right now (alert photo)
    private CameraCharacteristics jpegCc;
    private long lastCheck = 0;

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

    /** Start id of the chat server process (changes when it is restarted), empty for an older server, null = no answer. */
    private static String pingBoot(int port) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/tel/ping").openConnection();
            c.setConnectTimeout(800);
            c.setReadTimeout(1500);
            if (c.getResponseCode() != 200) return null;
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[256];
                int n;
                while ((n = in.read(buf)) > 0 && bo.size() < 2048) bo.write(buf, 0, n);
                String t = bo.toString("UTF-8");
                if (!t.contains("\"tel\":1")) return null;
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"boot\":\"([^\"]*)\"").matcher(t);
                return m.find() ? m.group(1) : "";
            }
        } catch (Throwable e) {
            return null;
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
        rtcMode = intent != null && intent.getBooleanExtra("rtc", false);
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
                .setContentTitle(paused ? "CC Camera বন্ধ (অপেক্ষায়)" : "CC Camera চালু")
                .setContentText(paused ? (autoPaused ? "সার্ভার বন্ধ। সার্ভার চালু হলে ক্যামেরা নিজে থেকে চালু হবে"
                        : "ক্যামেরা বন্ধ আছে। কন্ট্রোলার থেকে আবার চালু করা যাবে")
                        : "এই ফোনের ক্যামেরা অন্য ফোনে লাইভ দেখা যাচ্ছে")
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

    private void openCamera() {
        try {
            port = chatPort(this);
            if (port == 0) {
                stopSelf();
                return;
            }
            livePort = port;
            testDone = System.currentTimeMillis();                  // only test clicks made from now on
            reportDone = testDone;
            postJson(port, "/tel/cam/state", "{\"reset\":true}");        // a fresh start is never 'paused' (the owner may have left it so)
            JSONObject c0 = fetchCfg(0, false);                       // battery safe mode must be known before the camera opens
            if (c0 != null) {
                lastCfg = c0;
                safeRev = c0.optLong("rev", 0);
                if (c0.optBoolean("batterySafe", false)) { safe = true; rtcMode = false; qPreset = "mid"; applyMotionCfg(c0); }
            }
            startLoops();
            if (rtcMode) {                              // WebRTC does its own camera handling (RtcCamera)
                if (!startRtc()) stopSelf();
            } else {
                startJpeg();
                if (safe) postJson(port, "/tel/cam/state", "{\"safe\":true}");
            }
            reportMode(false, null);
        } catch (Throwable e) {
            stopSelf();
        }
    }

    /** Normal mode: five loops (server watch, settings, light/night, person scan, clip pictures). Safe mode: only safeLoop. */
    private void startLoops() {
        final int lg = ++loopGen;
        if (safe) {
            safeThread = new Thread(() -> safeLoop(lg), "cc-safe");
            safeThread.start();
            return;
        }
        watchThread = new Thread(() -> serverWatch(lg), "cc-watch");
        watchThread.start();
        cfgThread = new Thread(() -> cfgLoop(lg), "cc-cfg");
        cfgThread.start();
        motionThread = new Thread(() -> motionLoop(lg), "cc-motion");
        motionThread.start();
        personThread = new Thread(() -> personLoop(lg), "cc-person");
        personThread.start();
        clipThread = new Thread(() -> clipLoop(lg), "cc-clip-buf");
        clipThread.start();
        trafficThread = new Thread(() -> trafficLoop(lg), "cc-traffic");
        trafficThread.start();
    }

    private void stopLoops() {
        loopGen++;
        Thread[] ts = { watchThread, cfgThread, motionThread, personThread, clipThread, safeThread, trafficThread };
        for (Thread t : ts) { try { if (t != null) t.interrupt(); } catch (Throwable ignored) { } }
        synchronized (safeWake) { safeWake.notifyAll(); }
    }

    private boolean startRtc() {
        RtcCamera rc = new RtcCamera(this, port, front);
        rc.motion = motionDet;
        motionDet.mute(3000);
        if (!rc.start()) return false;
        rtcCam = rc;
        if (stopped) {                              // the service was stopped while the camera was opening
            rtcCam = null;
            rc.stop();
            return true;
        }
        JSONObject lc = lastCfg;
        if (lc != null) rc.applyCfg(lc);            // settings that arrived while the camera was starting
        return true;
    }

    /** Opens the camera for JPEG pictures (own Camera2 pipeline, so light / side / size are fully under control). */
    @SuppressWarnings("MissingPermission")
    private void startJpeg() throws Exception {
        final int g = ++gen;
        motionDet.mute(3000);
        latest = null;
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
        jpegCc = cc;
        Boolean fl = cc.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
        jpegFlash = Boolean.TRUE.equals(fl) && !front;
        long maxArea = "low".equals(qPreset) ? 320L * 240L : "high".equals(qPreset) ? 1280L * 720L : 640L * 480L;
        StreamConfigurationMap map = cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size size = new Size(640, 480);
        if (map != null) {
            Size[] sizes = map.getOutputSizes(ImageFormat.YUV_420_888);
            long best = 0;
            if (sizes != null) {
                for (Size sz : sizes) {                    // biggest picture up to the chosen size: smooth even on mobile data
                    long a = (long) sz.getWidth() * sz.getHeight();
                    if (a <= maxArea && a > best) { best = a; size = sz; }
                }
            }
        }
        if (!safe) {                                   // safe mode: nothing is streamed, so no sender / viewer threads
            sender = new Thread(() -> sendLoop(g), "cc-send");
            sender.start();
            viewerThread = new Thread(() -> viewerLoop(g), "cc-viewers");
            viewerThread.start();
        }
        reader = ImageReader.newInstance(size.getWidth(), size.getHeight(), ImageFormat.YUV_420_888, 2);
        reader.setOnImageAvailableListener(this::onFrame, handler);
        cm.openCamera(id, new CameraDevice.StateCallback() {
            @Override
            public void onOpened(CameraDevice d) {
                if (stopped || gen != g) { d.close(); return; }
                device = d;
                startSession(g);
            }

            @Override
            public void onDisconnected(CameraDevice d) {
                d.close();
                if (!stopped && gen == g) jpegFail(g);
            }

            @Override
            public void onError(CameraDevice d, int e) {
                d.close();
                if (!stopped && gen == g) jpegFail(g);
            }
        }, handler);
    }

    /** Closes the JPEG camera and its threads (the service itself and the notification stay). */
    private void stopJpeg() {
        gen++;
        synchronized (lock) {
            latest = null;
            lock.notifyAll();
        }
        try { if (viewerThread != null) viewerThread.interrupt(); } catch (Throwable ignored) { }
        try { if (session != null) session.close(); } catch (Throwable ignored) { }
        try { if (device != null) device.close(); } catch (Throwable ignored) { }
        try { if (reader != null) reader.close(); } catch (Throwable ignored) { }
        session = null;
        device = null;
        reader = null;
        jpegReq = null;
    }

    @SuppressWarnings("deprecation")
    private void startSession(final int g) {
        try {
            final CaptureRequest.Builder rb = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            rb.addTarget(reader.getSurface());
            rb.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            rb.set(CaptureRequest.FLASH_MODE, torch && jpegFlash ? CaptureRequest.FLASH_MODE_TORCH : CaptureRequest.FLASH_MODE_OFF);
            if (safe) lowFps(rb, jpegCc);
            lowLight(rb, jpegCc, night, true);
            jpegReq = rb;
            device.createCaptureSession(Collections.singletonList(reader.getSurface()), new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession s) {
                    if (stopped || gen != g) { s.close(); return; }
                    session = s;
                    try {
                        s.setRepeatingRequest(rb.build(), null, handler);
                        jpegRetries = 0;
                        if (torch) postState(port, jpegFlash, jpegFlash);
                    } catch (Throwable e) {
                        jpegFail(g);
                    }
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession s) {
                    if (!stopped && gen == g) jpegFail(g);
                }
            }, handler);
        } catch (Throwable e) {
            if (!stopped && gen == g) jpegFail(g);
        }
    }

    /** Battery safe mode: the slowest frame rate (about 8-15 pictures/s at most) is plenty for movement detection. */
    private static void lowFps(CaptureRequest.Builder rb, CameraCharacteristics cc) {
        try {
            if (cc == null) return;
            android.util.Range<Integer>[] rs = cc.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
            android.util.Range<Integer> best = null;
            if (rs != null) {
                for (android.util.Range<Integer> x : rs) {
                    if (x.getUpper() >= 8 && x.getUpper() <= 15 && (best == null || x.getUpper() < best.getUpper()
                            || (x.getUpper() == best.getUpper() && x.getLower() < best.getLower()))) best = x;
                }
            }
            if (best != null) rb.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, best);
        } catch (Throwable ignored) { }
    }

    /** The JPEG camera broke (busy right after a mode switch, lost, ...): reopen it a few times before giving up. Never kills the service at the first error. */
    private void jpegFail(final int g) {
        if (stopped || gen != g || paused) return;
        if (jpegRetries >= 3) { stopSelf(); return; }
        jpegRetries++;
        if (!runExclusive(() -> {
            stopJpeg();
            sleepQuietly(1200L * jpegRetries);
            if (!stopped && !paused && !rtcMode && !openMode(false)) {
                final int gg = gen;
                handler.postDelayed(() -> jpegFail(gg), 500);       // still no camera: next try (3 at most, then the service ends)
            }
        })) {
            handler.postDelayed(() -> jpegFail(g), 1500);         // another change is running: look again in a moment
        }
    }


    // ---------------------------------------------------------------- motion alarm

    private void applyMotionCfg(JSONObject j) {
        boolean on = j.optBoolean("motion", true);
        detOn = on;
        doorBeepOn = j.optBoolean("doorBeep", true);
        trafficOn = j.optBoolean("traffic", true);
        { String ti = j.optString("trafficIn", "near"); trafficIn = ("far".equals(ti) || "lr".equals(ti) || "rl".equals(ti)) ? ti : "near"; }
        photoBox = j.optBoolean("photoBox", false);
        photoMulti = j.optBoolean("photoMulti", false);
        clipOn = j.optBoolean("clip", false);
        offlineWork = j.optBoolean("offlineWork", false);
        offlineSiren = j.optBoolean("offlineSiren", true);
        offlineVoice = j.optBoolean("offlineVoice", true);
        offlineLight = j.optBoolean("offlineLight", true);
        offlineChime = j.optBoolean("offlineChime", true);
        NetWatch.enable(getApplicationContext(), offlineWork, netListener);
        devWarn = j.optBoolean("devWarn", false);
        gapMs = Math.max(10, Math.min(600, j.optInt("motionGap", 60))) * 1000L;
        stranger = j.optBoolean("stranger", false);
        voiceWarn = j.optBoolean("voice", false);
        voiceText = j.optString("voiceText", "");
        if ((voiceWarn || (offlineWork && offlineVoice)) && !safe) VoiceWarn.prepare(getApplicationContext());
        lineCross = j.optBoolean("lineCross", false);
        lineLR = !"rl".equals(j.optString("lineDir", "lr"));
        loiter = j.optBoolean("loiter", false);
        loiterSecs = Math.max(5, Math.min(300, j.optInt("loiterSecs", 20)));
        objAnimal = j.optBoolean("objAnimal", false);
        objVehicle = j.optBoolean("objVehicle", false);
        objBag = j.optBoolean("objBag", false);
        dSched = j.optBoolean("dSched", false);
        dFromMin = hhmm(j.optString("dFrom", "22:00"), 22 * 60);
        dToMin = hhmm(j.optString("dTo", "06:00"), 6 * 60);
        if (j.optBoolean("zone", false)) {
            String zp = j.optString("zonePart", "left");
            pd().setZone("left".equals(zp) ? 0f : "center".equals(zp) ? 0.333f : 0.667f, "left".equals(zp) ? 0.333f : "center".equals(zp) ? 0.667f : 1f);
        } else if (personDet != null) {
            personDet.setZone(0f, 1f);
        }
        detPerson = "person".equals(j.optString("detMode", "motion"));
        detSens = j.optString("motionSens", "mid");
        motionDet.setSensitivity(detSens);
        motionDet.setEnabled(detActive());
        motionTorchWanted = j.optBoolean("motionTorch", true);
        motionHold = Math.max(3, Math.min(300, j.optInt("motionHold", 3)));
        motionPerson = j.optBoolean("motionPerson", true);
        motionPhoto = j.optBoolean("motionPhoto", true);
        if (safe) {                                   // battery safe mode: 'person -> photo (+ clip)'; the extras are owner options (sf*)
            voiceWarn = j.optBoolean("sfVoice", false);
            if (voiceWarn || (offlineWork && offlineVoice)) VoiceWarn.prepare(getApplicationContext());
            motionTorchWanted = j.optBoolean("sfFlash", false);
            photoBox = j.optBoolean("sfBox", false);
            clipOn = j.optBoolean("sfClip", true);
            sfFast = j.optBoolean("sfFast", false);
            photoMulti = false;
            motionPerson = true; motionPhoto = true; detPerson = false; detOn = true;
            loiter = false; lineCross = false; objAnimal = false; objVehicle = false; objBag = false; devWarn = false;
            if (sfFast) { detSens = "high"; motionDet.setSensitivity("high"); gapMs = Math.min(gapMs, 15000L); }
            motionDet.setEnabled(detActive());
            on = true;
        }
        if ((!on || !torchWanted()) && motionTorchActive) {          // switched off from the controller while the light is on
            motionTorchActive = false;
            JSONObject lc = lastCfg;
            if (lc != null) { final JSONObject f = lc; new Thread(() -> applyCfg(f), "cc-motion-off").start(); }
        }
    }

    private synchronized PersonDetector pd() {
        if (personDet == null) personDet = new PersonDetector(this);
        return personDet;
    }

    /** The alert photo as JPEG bytes (brightened when it is dark and no light helped), null if there is no picture. */
    private byte[] jpegOf(Bitmap bmp, boolean dark) { return jpegOf(bmp, dark, true); }

    /** Box around every person + date and time on the picture (switch: photoBox). boxes = false for a picture the boxes do not belong to. */
    private Bitmap overlay(Bitmap src, boolean boxes) {
        try {
            Bitmap m = src.copy(Bitmap.Config.ARGB_8888, true);
            if (m == null) return src;
            android.graphics.Canvas cv = new android.graphics.Canvas(m);
            int w = m.getWidth(), h = m.getHeight();
            if (boxes) {
                android.graphics.Paint p = new android.graphics.Paint();
                p.setStyle(android.graphics.Paint.Style.STROKE);
                p.setStrokeWidth(Math.max(3f, w / 160f));
                p.setColor(0xFFFF2222);
                for (android.graphics.RectF r : pd().lastBoxes()) cv.drawRect(r.left * w, r.top * h, r.right * w, r.bottom * h, p);
            }
            java.text.SimpleDateFormat df = new java.text.SimpleDateFormat("dd/MM/yyyy hh:mm:ss a", java.util.Locale.US);
            df.setTimeZone(java.util.TimeZone.getTimeZone("Asia/Dhaka"));
            String t = df.format(new java.util.Date());
            android.graphics.Paint tp = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            tp.setTextSize(Math.max(18f, h / 26f));
            tp.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            float tw = tp.measureText(t), th = tp.getTextSize();
            android.graphics.Paint bg = new android.graphics.Paint();
            bg.setColor(0xAA000000);
            cv.drawRect(8f, h - th - 18f, tw + 24f, h - 6f, bg);
            tp.setColor(0xFFFFFFFF);
            cv.drawText(t, 16f, h - 14f, tp);
            return m;
        } catch (Throwable e) {
            return src;
        }
    }

    private byte[] jpegOf(Bitmap bmp, boolean dark, boolean boxes) {
        if (bmp == null) return null;
        try {
            Bitmap out = bmp;
            if (dark && !motionTorchActive) out = PersonDetector.brighten(bmp);   // no light: at least make the dark photo visible
            if (photoBox) out = overlay(out, boxes);
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream(96 * 1024);
            out.compress(Bitmap.CompressFormat.JPEG, 85, bo);
            return bo.toByteArray();
        } catch (Throwable e) {
            return null;
        }
    }

    /** A special alert (loiter / object ...) with its own text: photo + message, on its own thread. */
    private void postKind(Bitmap bmp, String kind, String txt, boolean dark) {
        final byte[] jpg = motionPhoto ? jpegOf(bmp, dark) : null;
        final int fport = port;
        final String fk = kind, ft = txt;
        new Thread(() -> postAlert(fport, 0, jpg, "", null, fk, ft), "cc-alert2").start();
        afterAlert(dark);
    }

    /** After an alert: two more photos a moment later (switch: photoMulti) and a short clip of the seconds before and after (switch: clip). */
    private void afterAlert(final boolean dark) {
        final long now = SystemClock.elapsedRealtime();
        if (safe) {                                                      // clip is cut by the safe loop when its 5 s 'after' part is complete
            if (clipOn && clipDueAt == 0 && now - lastClipAt >= gapMs) {
                lastClipAt = now; clipAt = now; clipDueAt = now + 5000;
                synchronized (safeWake) { safeWake.notifyAll(); }
            }
            return;
        }
        if (photoMulti && now - lastExtraAt >= gapMs && extraBusy.compareAndSet(false, true)) {
            lastExtraAt = now;
            new Thread(() -> {
                try {
                    for (int i = 0; i < 2 && !stopped; i++) {
                        sleepQuietly(700);
                        Bitmap b = snapshot();
                        byte[] jpg = jpegOf(b, dark, false);
                        if (jpg != null) postAlert(port, 0, jpg, "", null, "extra", "");
                    }
                } catch (Throwable ignored) {
                } finally {
                    extraBusy.set(false);
                }
            }, "cc-extra").start();
        }
        if (clipOn && now - lastClipAt >= gapMs && clipBusy.compareAndSet(false, true)) {
            lastClipAt = now;
            new Thread(() -> makeClip(now), "cc-clip").start();
        }
    }

    /** Keeps a small picture every ~0.5 s (the last ~15 s) while the clip switch is on. */
    private void clipLoop(final int lg) {
        while (!stopped && loopGen == lg) {
            try {
                Thread.sleep(motionDet.sinceActivityMs() > 5000 ? 1000 : 500);   // quiet room: half the picture grabs
                if (!clipOn || paused || !detActive()) {
                    synchronized (clipRing) { clipRing.clear(); }
                    continue;
                }
                Bitmap b = snapshot();
                if (b == null) continue;
                int w = Math.min(480, b.getWidth()) & ~1;
                int h = (int) ((long) b.getHeight() * w / Math.max(1, b.getWidth())) & ~1;
                Bitmap s = (w == b.getWidth() && h == b.getHeight()) ? b : Bitmap.createScaledBitmap(b, w, h, true);
                synchronized (clipRing) {
                    clipRing.add(new Object[]{s, SystemClock.elapsedRealtime()});
                    while (clipRing.size() > 30) clipRing.remove(0);
                }
            } catch (InterruptedException e) {
                return;
            } catch (Throwable ignored) {
            }
        }
    }

    /** 6 s before the alert + 8 s after it, as one mp4 in the CCTV group. */
    private void makeClip(long at) {
        java.io.File out = null;
        try {
            sleepQuietly(8000);
            java.util.ArrayList<Bitmap> fr = new java.util.ArrayList<>();
            java.util.ArrayList<Long> ts = new java.util.ArrayList<>();
            synchronized (clipRing) {
                for (Object[] o : clipRing) {
                    long t = (Long) o[1];
                    if (t >= at - 6000 && t <= at + 8500) { fr.add((Bitmap) o[0]); ts.add(t); }
                }
            }
            if (fr.size() < 4 || stopped) return;
            long[] tl = new long[ts.size()];
            for (int i = 0; i < tl.length; i++) tl[i] = ts.get(i);
            out = new java.io.File(getCacheDir(), "alertclip_" + System.currentTimeMillis() + ".mp4");
            if (!AlertClip.encode(fr, tl, out)) return;
            postClip(port, out);
        } catch (Throwable ignored) {
        } finally {
            if (out != null) out.delete();
            clipBusy.set(false);
        }
    }

    /** The clip goes to the same place as the recordings: a video message in the CCTV group. */
    private static void postClip(int p, java.io.File f) { postClip(p, f, 6, 8); }

    private static void postClip(int p, java.io.File f, int pre, int post) {
        if (p <= 0) return;
        HttpURLConnection c = null;
        try {
            String name = f.getName();
            java.text.SimpleDateFormat df = new java.text.SimpleDateFormat("hh:mm:ss a", java.util.Locale.US);
            df.setTimeZone(java.util.TimeZone.getTimeZone("Asia/Dhaka"));
            String cap = "🎞️ অ্যালার্মের ক্লিপ (আগের " + pre + " + পরের " + post + " সেকেন্ড) " + df.format(new java.util.Date());
            c = (HttpURLConnection) new URL("http://127.0.0.1:" + p + "/tel/cam/rec?name=" + java.net.URLEncoder.encode(name, "UTF-8")
                    + "&cid=" + name.replace(".mp4", "") + "&caption=" + java.net.URLEncoder.encode(cap, "UTF-8")).openConnection();
            c.setConnectTimeout(3000);
            c.setReadTimeout(120000);
            c.setDoOutput(true);
            c.setRequestMethod("POST");
            c.setRequestProperty("Content-Type", "video/mp4");
            c.setFixedLengthStreamingMode(f.length());
            try (java.io.InputStream in = new java.io.FileInputStream(f); java.io.OutputStream os = c.getOutputStream()) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            }
            c.getResponseCode();
        } catch (Throwable ignored) {
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** Battery low / Wi-Fi lost warning for the controller (switch: devWarn). Runs every ~30 s. */
    private void checkDevice() {
        try {
            android.content.Intent bi = registerReceiver(null, new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED));
            if (bi != null) {
                int lv = bi.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1), sc = bi.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100);
                boolean plugged = bi.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) != 0;
                int pct = lv < 0 ? -1 : lv * 100 / Math.max(1, sc);
                if (pct >= 0) {
                    if (plugged || pct > 25) lastBatt = 100;
                    else if ((pct <= 10 && lastBatt > 10) || (pct <= 20 && lastBatt > 20)) {
                        lastBatt = pct;
                        sysWarn("🔋 ক্যামেরা ফোনের ব্যাটারি " + pct + "% (চার্জে নেই)");
                    }
                }
            }
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            android.net.Network nw = cm == null ? null : cm.getActiveNetwork();
            android.net.NetworkCapabilities nc = nw == null || cm == null ? null : cm.getNetworkCapabilities(nw);
            int wifi = nc != null && nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ? 1 : 0;
            if (wifiState == 1 && wifi == 0) sysWarn(nc == null ? "📶 ক্যামেরা ফোনের নেট সংযোগ চলে গেছে" : "📶 ওয়াই-ফাই চলে গেছে, ক্যামেরা ফোন এখন মোবাইল ডেটায় চলছে");
            wifiState = wifi;
        } catch (Throwable ignored) {
        }
    }

    /** The internet is back: the Drive queue forgets its waiting times, held recordings go out now, and the CCTV group gets one summary. */
    private void backOnline(long downMs, int detections) {
        try {
            java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL("http://127.0.0.1:" + portOr(port) + "/tel/cam/netup").openConnection();
            c.setConnectTimeout(1500);
            c.setReadTimeout(4000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.getOutputStream().close();
            c.getResponseCode();
            c.disconnect();
        } catch (Throwable ignored) {
        }
        CctvRecorder.netBack();
        int waiting = CctvRecorder.waitingCount(getApplicationContext()), gone = CctvRecorder.takeDropped();
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("HH:mm", java.util.Locale.US);
        long now = System.currentTimeMillis();
        sysWarn("📶 নেট ফিরেছে (ছিল না " + f.format(new java.util.Date(now - downMs)) + "–" + f.format(new java.util.Date(now)) + ")"
                + (detections > 0 ? ", " + detections + "বার মানুষ ধরা পড়েছিল" : "")
                + (waiting > 0 ? " · " + waiting + "টি ভিডিও আপলোড হচ্ছে" : "")
                + (gone > 0 ? " · জায়গার সীমা পূর্ণ হওয়ায় " + gone + "টি পুরনো ভিডিও মুছে গেছে" : ""));
    }

    private void sysWarn(final String text) {
        final int fport = port;
        new Thread(() -> postAlert(fport, 0, null, "", null, "sys", text), "cc-sys").start();
    }

    /** Animals / vehicles / a bag left behind (only when no person is in the picture). Each is its own switch. */
    private void handleObjects(Bitmap bmp, boolean scan, boolean dark) {
        if (bmp == null || !(objAnimal || objVehicle || objBag)) return;
        long now = SystemClock.elapsedRealtime();
        String what = null;
        if (objAnimal && personDet.lastAnimals() > 0) {
            if (now - objSeen[0] > 30000) what = "🐾 জীবজন্তু (বিড়াল/কুকুর) ধরা পড়েছে";     // only when it newly appears
            objSeen[0] = now;
        }
        if (objVehicle && personDet.lastVehicles() > 0) {
            if (what == null && now - objSeen[1] > 30000) what = "🚗 গাড়ি / মোটরসাইকেল ধরা পড়েছে";
            objSeen[1] = now;
        }
        if (scan && objBag) {
            if (personDet.lastBags() > 0) {
                float bx = personDet.lastBagX(), by = personDet.lastBagY();
                bagLastSeen = now;
                if (bagSince == 0 || Math.abs(bx - bagX) > 0.08f || Math.abs(by - bagY) > 0.08f) { bagX = bx; bagY = by; bagSince = now; bagDone = false; }
                else if (!bagDone && now - bagSince >= 20000) { bagDone = true; if (what == null) what = "🎒 ব্যাগ / প্যাকেজ রেখে যাওয়া হয়েছে"; }
            } else if (now - bagLastSeen > 5000) {
                bagSince = 0;
            }
        }
        if (what != null) postKind(bmp, "object", what, dark);
    }

    private static int hhmm(String s, int def) {
        try {
            String[] p = s.split(":");
            return Integer.parseInt(p[0]) * 60 + Integer.parseInt(p[1]);
        } catch (Throwable e) {
            return def;
        }
    }

    /** Detection is on, and (if the owner set a time window) the phone's clock is inside it. */
    private boolean detActive() {
        if (!detOn) return false;
        if (!dSched) return true;
        java.util.Calendar c = java.util.Calendar.getInstance();
        int now = c.get(java.util.Calendar.HOUR_OF_DAY) * 60 + c.get(java.util.Calendar.MINUTE);
        return dFromMin <= dToMin ? (now >= dFromMin && now < dToMin) : (now >= dFromMin || now < dToMin);
    }

    /** Called from the camera thread when something moved (two pictures in a row). Must be quick: the real work runs on motionExec. */
    private void onMotion() {
        if (stopped || paused) return;
        if (safe) {                                                      // the one safe loop does the looking (no extra thread)
            if (SystemClock.elapsedRealtime() - lastCheck < 600) return;
            motionPending = true;
            synchronized (safeWake) { safeWake.notifyAll(); }
            return;
        }
        if (detPerson && !(personDet != null && personDet.isFailed())) return;   // person-only mode: personLoop does the looking (movement alone is not enough)
        long now = SystemClock.elapsedRealtime();
        if (now - lastCheck < 600) return;                               // look at most every 0.6 s while things keep moving
        if (!checking.compareAndSet(false, true)) return;
        lastCheck = now;
        try {
            motionExec.execute(() -> {
                try { checkMotion(); } catch (Throwable ignored) { } finally { checking.set(false); }
            });
        } catch (Throwable e) {
            checking.set(false);
        }
    }

    /** Something moved: is it a person (if the owner wants that)? If so: photo + alert message + light.
     *  In the dark the light goes on FIRST (so the photo is not black), the picture is brightened for the person check, and a miss is
     *  tried again a moment later, because a person seen from behind or in shadow is easy to lose in one dark picture. */
    private void checkMotion() { detect(false); }

    /** Lowest person score that counts. Lower in person-only mode and with high sensitivity: people seen from behind, from the side or
     *  only head / shoulders score low, and being missed is worse than a false alarm. Dark pictures are noisier, so a little lower still. */
    /** A clear person chimes at once; a doubtful one (hanging clothes can look like a person) must be seen twice within 6 s. */
    private boolean beepConfirmed(float score, float pm) {
        if (score >= pm * 1.3f) { beepWeak = 0; return true; }
        long now = SystemClock.elapsedRealtime();
        if (now - beepWeakAt > 6000) beepWeak = 0;
        beepWeakAt = now;
        if (++beepWeak >= 2) { beepWeak = 0; return true; }
        return false;
    }

    private float personMin(boolean scan, boolean dark) {
        float base = scan ? ("high".equals(detSens) ? 0.20f : "low".equals(detSens) ? 0.34f : 0.26f)
                          : ("high".equals(detSens) ? 0.28f : "low".equals(detSens) ? 0.42f : 0.34f);
        return dark ? base - 0.04f : base;
    }

    /** Person-only mode: looks at the live picture all the time (no movement needed), so someone walking past is caught too. */
    private void personLoop(final int lg) {
        while (!stopped && loopGen == lg) {
            try {
                long t0 = SystemClock.elapsedRealtime();
                if (!detPerson || !detActive() || paused || (personDet != null && personDet.isFailed())) {
                    scanWeak = 0;
                    Thread.sleep(400);
                    continue;
                }
                if (checking.compareAndSet(false, true)) {
                    try { detect(true); } catch (Throwable ignored) { } finally { checking.set(false); }
                }
                long el = SystemClock.elapsedRealtime() - t0;
                long gap = scanGapMs();
                if (el < gap) Thread.sleep(gap - el);
            } catch (InterruptedException e) {
                return;
            } catch (Throwable ignored) {
            }
        }
    }

    /** Pause between two person-only scans. Fast (8/s) while something moves or a person was just seen; a quiet room is only looked at
     *  about once a second (the heavy model is what heats the phone and drains the battery); slower still when the phone is hot. */
    private long scanGapMs() {
        long gap = 120;
        long now = SystemClock.elapsedRealtime();
        if (motionDet.sinceActivityMs() > 5000 && now - lastMotionAt > 8000 && now - lastMotionPost > 8000) gap = 450;
        try {
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                int th = pm == null ? 0 : pm.getCurrentThermalStatus();
                if (th >= PowerManager.THERMAL_STATUS_SEVERE) gap = Math.max(gap, 1500);
                else if (th >= PowerManager.THERMAL_STATUS_MODERATE) gap = Math.max(gap, 500);
            }
        } catch (Throwable ignored) { }
        return gap;
    }

    /** scan = person-only mode (called by personLoop), else called after movement. */
    private void detect(boolean scan) {
        if (stopped || paused) return;
        boolean dark = night || motionDet.meanLuma() < 55;
        RtcCamera rcam = rtcCam;
        boolean lightPossible = torchWanted() && (rtcMode ? (rcam != null && !rcam.isFront()) : jpegFlash);
        boolean lightJustOn = false;
        if (!scan && dark && lightPossible && !motionTorchActive && SystemClock.elapsedRealtime() - torchOffAt > 10000) {
            motionTorchActive = true;                                    // light before the photo
            torchOnAt = SystemClock.elapsedRealtime();
            lightJustOn = true;
            lastMotionAt = SystemClock.elapsedRealtime();
            JSONObject lc = lastCfg;
            if (lc != null) applyCfg(lc);
            sleepQuietly(300);                                           // exposure follows the light while the first picture is taken
        }
        Bitmap bmp = null;
        int people = 0;                                                  // 0 = unknown (plain motion)
        java.util.List<float[]> embs = new java.util.ArrayList<>();      // who is in the picture (for naming / allowing it later)
        String names = "";                                               // people the owner has named
        boolean crossed = false;                                         // person-only + line cross: just crossed the line
        boolean known = false;                                           // only allowed people: quiet photo with the name, no siren
        String kind = "", txt = "";                                      // what kind of alert this is (server: own message gap, own text)
        if (scan || motionPerson || motionPhoto) bmp = snapshot();
        if (scan || motionPerson) {
            pd();
            personDet.setBody("high".equals(detSens) ? 0.035f : "low".equals(detSens) ? 0.08f : 0.05f,      // only a big part of a body counts, not a hand or an arm
                    "high".equals(detSens) ? 0.22f : "low".equals(detSens) ? 0.36f : 0.28f);
            float pm = personMin(scan, dark);
            int n = bmp != null ? personDet.count(bmp, dark, pm) : -1;
            if (scan && n > 0 && trafficOn) trackTraffic(personDet.lastCx(), personDet.lastArea(), SystemClock.elapsedRealtime());
            if (scan) {
                if (n <= 0) {
                    if (n == 0) handleObjects(bmp, true, dark);
                    // a weak 'maybe a person' in two scans in a row counts as a person (head / back / side view)
                    if (n == 0 && personDet.lastMaxScore() >= pm * 0.6f && ++scanWeak >= 2) { n = 1; scanWeak = 0; }
                    else { if (n == 0 && personDet.lastMaxScore() < pm * 0.6f) scanWeak = 0; return; }
                } else {
                    scanWeak = 0;
                }
                final long t0 = SystemClock.elapsedRealtime();
                if (loiter) {                                            // somebody stays in front of the camera
                    if (t0 - presenceLast > 2500) { presenceStart = t0; loiterDone = false; }
                    presenceLast = t0;
                    if (!loiterDone && t0 - presenceStart >= loiterSecs * 1000L) {
                        loiterDone = true;
                        postKind(bmp, "loiter", "⏱️ কেউ " + loiterSecs + " সেকেন্ডের বেশি ধরে ক্যামেরার সামনে আছে", dark);
                    }
                }
                if (lineCross) {                                         // only a person crossing the middle line (in the chosen direction) raises the alarm
                    float cx = personDet.lastCx();
                    if (cx >= 0f) {
                        if (prevCx >= 0f && t0 - prevCxT < 1500) crossed = lineLR ? (prevCx < 0.5f && cx >= 0.5f) : (prevCx > 0.5f && cx <= 0.5f);
                        prevCx = cx;
                        prevCxT = t0;
                    }
                    if (!crossed) return;
                }
                if (!crossed && t0 - lastMotionPost < 4000) {            // already reported: just keep the light on while he stays
                    lastMotionAt = t0;
                    return;
                }
            }
            for (int retry = 0; !scan && dark && n == 0 && retry < 2 && !stopped; retry++) {
                sleepQuietly(safe && sfFast ? 120 : 250);
                Bitmap b2 = snapshot();
                if (b2 == null) break;
                int n2 = personDet.count(b2, true, pm);
                bmp = b2;
                n = n2;
            }
            if (n == 0) {
                handleObjects(bmp, false, dark);
                if (dark && !lightPossible && !safe) {
                    // too dark for the model to trust and no light to help: an unnoticed intruder is worse than a false alarm -> plain motion alarm
                } else {
                    if (lightJustOn) torchOnAt = SystemClock.elapsedRealtime() - motionHold * 1000L + 3000;   // not a person: light off again in ~3 s
                    return;                                              // a cat, a shadow, a curtain ...: no alarm
                }
            }
            if (n > 0 && chimeOn() && beepConfirmed(personDet.lastMaxScore(), pm)) DoorBeep.play(getApplicationContext());          // chime at once for a clear person (a doubtful hit must repeat): before the face wait, photo and upload
            if (n > 0 && voiceOn()) earlyVoice(n);                      // speak NOW; the best-photo wait below no longer delays the voice
            if (n > 0 && !personDet.faceUnavailable()) {                 // best shot: a picture with the face if one comes in ~2.5 s, else the big-body-part one
                boolean face = personDet.hasFace(bmp, dark);
                long wEnd = SystemClock.elapsedRealtime() + (safe && sfFast ? 300 : 1000);   // safe + fast: send sooner (the photo is always the full frame, never cropped)
                while (!face && !stopped && SystemClock.elapsedRealtime() < wEnd) {
                    sleepQuietly(120);
                    Bitmap b2 = snapshot();
                    if (b2 == null) continue;
                    if (personDet.hasFace(b2, dark)) {
                        int n2 = personDet.count(b2, dark, pm);          // boxes + who-is-it for THIS picture
                        if (n2 > 0) { bmp = b2; n = n2; face = true; }
                        break;
                    }
                }
                if (!face && n > 0) { int n3 = personDet.count(bmp, dark, pm); if (n3 > 0) n = n3; }   // keep the body picture's boxes / embeddings
            }
            if (safe && n < 0) {                                         // battery safe mode: ONLY a confirmed person raises an alert (no model / no picture = quiet)
                if (lightJustOn) torchOnAt = SystemClock.elapsedRealtime() - motionHold * 1000L + 3000;
                return;
            }
            if (n > 0) people = n;                                       // -1 (no model / no picture): plain motion alarm as before
            if (n > 0) {
                embs = personDet.lastEmbeddings();
                if (!embs.isEmpty()) {
                    // named / allowed people (set by the owner from the CCTV group photo): allowed ones raise no alarm, named ones are called by name
                    int allowed = 0, matched = 0;
                    java.util.LinkedHashSet<String> nm = new java.util.LinkedHashSet<>();
                    java.util.LinkedHashSet<String> okNames = new java.util.LinkedHashSet<>();
                    org.json.JSONArray known0 = people();
                    for (float[] e : embs) {
                        org.json.JSONObject best = null; double bs = PersonDetector.MATCH;
                        for (int i = 0; known0 != null && i < known0.length(); i++) {
                            org.json.JSONObject k = known0.optJSONObject(i);
                            org.json.JSONArray ks = k == null ? null : k.optJSONArray("e");
                            for (int j = 0; ks != null && j < ks.length(); j++) {
                                double s = PersonDetector.cosine(e, PersonDetector.unpack(ks.optString(j)));
                                if (s >= bs) { bs = s; best = k; }
                            }
                        }
                        if (best == null) continue;
                        matched++;
                        if (best.optBoolean("a", false)) {
                            allowed++;
                            if (best.optString("n", "").length() > 0) okNames.add(best.optString("n"));
                        } else if (best.optString("n", "").length() > 0) nm.add(best.optString("n"));
                    }
                    if (allowed >= n) {                                  // only allowed people: a quiet photo with the name, NO siren
                        final long tk = SystemClock.elapsedRealtime();
                        if (tk - lastKnownPost < Math.max(gapMs, 30000L)) {      // told already: not again and again while he stands there
                            if (lightJustOn) torchOnAt = tk - motionHold * 1000L + 3000;
                            return;
                        }
                        lastKnownPost = tk;
                        known = true;
                        people = n;
                        names = android.text.TextUtils.join(", ", okNames);
                        kind = "known";
                        txt = names.length() > 0 ? "✅ " + names + " ক্যামেরার সামনে এসেছেন" : "✅ চেনা (allowed) ব্যক্তি ক্যামেরার সামনে এসেছেন";
                    } else {
                        people = n - allowed;
                        names = android.text.TextUtils.join(", ", nm);
                        int unknown = embs.size() - matched;             // nobody the owner has named or allowed
                        if (stranger && known0 != null && known0.length() > 0 && unknown > 0) {
                            kind = "stranger";
                            txt = "⚠️ অচেনা মানুষ ধরা পড়েছে" + (unknown > 1 ? " (" + unknown + " জন)" : "");
                        }
                    }
                }
            }
        }
        if (voiceOn() && people > 0 && !known) VoiceWarn.speak(getApplicationContext(), voiceText, off());   // loud Bangla warning from this phone (recording goes on as usual)
        final long now = SystemClock.elapsedRealtime();
        lastMotionAt = now;                                              // keeps the light on while the person is there
        if (crossed) { kind = "cross"; txt = "🚶 কেউ লাইন পার হয়েছে (" + (lineLR ? "বাম→ডান" : "ডান→বাম") + ")"; }
        if (crossed || now - lastMotionPost > 4000) {                    // the server sends one message per motionGap anyway
            lastMotionPost = now;
            byte[] jpg = motionPhoto ? jpegOf(bmp, dark) : null;
            // plain movement (no person seen: a curtain, hanging clothes, a shadow ...) never chimes: the chime is for people only
            final byte[] keepJ = chimeOn() && people > 0 ? (jpg != null ? jpg : (bmp != null ? jpegOf(bmp, dark, false) : null)) : null;   // kept on this phone
            final Context kctx = getApplicationContext();
            final byte[] fj = jpg; final int fp = people; final String fn = names; final java.util.List<float[]> fe = jpg != null ? embs : null; final int fport = port;
            final String fk = kind, ft = txt;
            if (offlineWork && !NetWatch.up && people > 0) {                 // nobody can be told now: count it, and ring here (not for an allowed person)
                NetWatch.missed++;
                if (offlineSiren && !known && now - lastLocalSirenAt > 30000) { lastLocalSirenAt = now; Siren.startLocal(getApplicationContext(), 20000L); }
            }
            new Thread(() -> { if (keepJ != null) EntryPhotos.save(kctx, keepJ); postAlert(fport, fp, fj, fn, fe, fk, ft); }, "cc-alert").start();   // upload does not hold up the next look
            if (!known) afterAlert(dark);                                // an allowed person: one photo is enough
        }
        if (torchWanted() && !motionTorchActive && now - torchOffAt > 10000) {
            motionTorchActive = true;
            torchOnAt = now;
            final JSONObject lc = lastCfg;
            if (lc != null) applyCfg(lc);
        }
    }

    /** Extra exposure + longer exposure time for dark scenes (and back to normal in the light). Shared by the JPEG and the WebRTC camera. */
    static void lowLight(CaptureRequest.Builder rb, CameraCharacteristics cc, boolean on, boolean slowFps) {
        try {
            if (cc == null) return;
            android.util.Range<Integer> r = cc.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
            android.util.Rational st = cc.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
            if (r != null && st != null && st.floatValue() > 0f) {
                int idx = on ? Math.round(2.0f / st.floatValue()) : 0;   // about +2 EV in the dark
                rb.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, Math.max(r.getLower(), Math.min(r.getUpper(), idx)));
            }
            if (on && slowFps) {                                         // pictures only: a slower frame rate lets the sensor collect more light
                android.util.Range<Integer>[] rs = cc.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
                android.util.Range<Integer> best = null;
                if (rs != null) {
                    for (android.util.Range<Integer> x : rs) {
                        if (x.getUpper() >= 8 && x.getUpper() <= 15 && (best == null || x.getUpper() > best.getUpper()
                                || (x.getUpper() == best.getUpper() && x.getLower() < best.getLower()))) best = x;
                    }
                }
                if (best != null) rb.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, best);
            }
            if (on) {
                int[] nr = cc.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES);
                if (nr != null) {
                    for (int m : nr) {
                        if (m == CaptureRequest.NOISE_REDUCTION_MODE_FAST) { rb.set(CaptureRequest.NOISE_REDUCTION_MODE, m); break; }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** The scene got dark (or bright again): the running camera gets the new exposure settings. */
    private void applyNight(final boolean on) {
        night = on;
        RtcCamera rc = rtcCam;
        if (rtcMode) {
            if (rc != null) rc.setNight(on);
            return;
        }
        Handler hd = handler;
        if (hd == null) return;
        hd.post(() -> {
            try {
                CaptureRequest.Builder rb = jpegReq;
                CameraCaptureSession se = session;
                if (rb == null || se == null) return;
                lowLight(rb, jpegCc, on, true);
                se.setRepeatingRequest(rb.build(), null, handler);
            } catch (Throwable ignored) {
            }
        });
    }

    /** One colour picture of the camera right now, upright. Null when none is available. */
    private Bitmap snapshot() {
        try {
            byte[] jpg;
            int rot;
            if (rtcMode) {
                RtcCamera rc = rtcCam;
                if (rc == null) return null;
                rc.snapJpeg = null;
                rc.snapWanted = true;
                long end = SystemClock.elapsedRealtime() + 1500;
                while (rc.snapJpeg == null && SystemClock.elapsedRealtime() < end) Thread.sleep(40);
                jpg = rc.snapJpeg;
                rot = rc.snapRot;
            } else {
                long t0 = SystemClock.elapsedRealtime();
                snapNow = true;                                  // a picture of this very moment, not the one from up to 2.5 s ago
                while (latestAt < t0 && SystemClock.elapsedRealtime() < t0 + 1200) Thread.sleep(30);
                synchronized (lock) { jpg = latest; }
                rot = rotation;
            }
            if (jpg == null) return null;
            Bitmap b = BitmapFactory.decodeByteArray(jpg, 0, jpg.length);
            if (b == null || rot % 360 == 0) return b;
            Matrix m = new Matrix();
            m.postRotate(rot);
            return Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
        } catch (Throwable e) {
            return null;
        }
    }

    /** The named / allowed list, from a short-lived cache (no HTTP wait on every alarm; refreshed every 8 s, last good list if the server is busy). */
    private org.json.JSONArray people() {
        long t = SystemClock.elapsedRealtime();
        org.json.JSONArray c = peopleCache;
        if (c != null && t - peopleCacheAt < 8000) return c;
        org.json.JSONArray f = fetchPeople(port);
        if (f != null) { peopleCache = f; peopleCacheAt = t; return f; }
        return c;
    }

    /** Voice warning the moment a person is seen: before the face wait, the photo and the upload. Allowed people are skipped (checked on the phone, no network). */
    private void earlyVoice(int n) {
        try {
            java.util.List<float[]> es = personDet.lastEmbeddings();
            org.json.JSONArray kn = people();
            int allowed = 0;
            for (float[] e : es) {
                org.json.JSONObject best = null; double bs = PersonDetector.MATCH;
                for (int i = 0; kn != null && i < kn.length(); i++) {
                    org.json.JSONObject k = kn.optJSONObject(i);
                    org.json.JSONArray ks = k == null ? null : k.optJSONArray("e");
                    for (int j = 0; ks != null && j < ks.length(); j++) {
                        double sc = PersonDetector.cosine(e, PersonDetector.unpack(ks.optString(j)));
                        if (sc >= bs) { bs = sc; best = k; }
                    }
                }
                if (best != null && best.optBoolean("a", false)) allowed++;
            }
            if (allowed < n) VoiceWarn.speak(getApplicationContext(), voiceText, off());
        } catch (Throwable ignored) { }
    }

    /** Named / allowed people kept by the chat server (this phone): [{n: name, a: allowed, e: [base64 embeddings]}], null when unavailable. Blocking. */
    private static org.json.JSONArray fetchPeople(int p) {
        if (p <= 0) return null;
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("http://127.0.0.1:" + p + "/tel/cam/people").openConnection();
            c.setConnectTimeout(1500);
            c.setReadTimeout(3000);
            if (c.getResponseCode() != 200) return null;
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int r;
            java.io.InputStream in = c.getInputStream();
            while ((r = in.read(buf)) > 0) bo.write(buf, 0, r);
            return new org.json.JSONArray(bo.toString("UTF-8"));
        } catch (Throwable e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** Tells the chat server (this phone) about the alert: with a JPEG body it becomes a photo message in the CCTV group.
     *  names = people the owner named (shown in the text); embs = appearance of the people in the photo, so the owner can name / allow them. Blocking: not on the main thread. */
    private static void postAlert(int p, int people, byte[] jpg, String names, java.util.List<float[]> embs, String kind, String txt) {
        if (p <= 0) return;
        HttpURLConnection c = null;
        try {
            byte[] b = jpg != null ? jpg : "{}".getBytes("UTF-8");
            String q = "n=" + Math.max(0, people);
            if (names != null && names.length() > 0) q += "&names=" + java.net.URLEncoder.encode(names, "UTF-8");
            if (kind != null && kind.length() > 0) q += "&kind=" + kind;
            if (txt != null && txt.length() > 0) q += "&txt=" + java.net.URLEncoder.encode(txt, "UTF-8");
            c = (HttpURLConnection) new URL("http://127.0.0.1:" + p + "/tel/cam/motion?" + q).openConnection();
            if (embs != null && !embs.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                for (float[] e : embs) { if (sb.length() > 0) sb.append(','); sb.append(PersonDetector.pack(e)); }
                c.setRequestProperty("X-Emb", sb.toString());
            }
            c.setConnectTimeout(2000);
            c.setReadTimeout(15000);
            c.setDoOutput(true);
            c.setRequestMethod("POST");
            c.setRequestProperty("Content-Type", jpg != null ? "image/jpeg" : "application/json");
            c.setFixedLengthStreamingMode(b.length);
            c.getOutputStream().write(b);
            c.getResponseCode();
        } catch (Throwable ignored) {
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** Switches the light off again when nothing has moved for the hold time. */
    private void motionLoop(final int lg) {
        while (!stopped && loopGen == lg) {
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                return;
            }
            if (dSched) motionDet.setEnabled(detActive());                   // the time window opens / closes
            if (devWarn && ++devTick >= 30) { devTick = 0; checkDevice(); }
            int m = motionDet.meanLuma();                                   // hysteresis: dark below 45, light again above 70
            if (!night && m < 45 && !motionTorchActive) applyNight(true);
            else if (night && m > 70 && !motionTorchActive) applyNight(false);
            if (motionTorchActive && SystemClock.elapsedRealtime() - torchOnAt > motionHold * 1000L) {      // 3 s after the detection (default)
                motionTorchActive = false;
                torchOffAt = SystemClock.elapsedRealtime();
                JSONObject lc = lastCfg;
                if (lc != null) applyCfg(lc);
            }
        }
    }

    // ---------------------------------------------------------------- battery safe mode

    /** Settings without a long wait (server answers 204 when nothing changed). null = unchanged or no answer; cfgCode tells which (0 = no answer). */
    private JSONObject fetchCfg(long rev, boolean noWait) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/tel/cam/cfg?rev=" + rev + (noWait ? "&wait=0" : "")).openConnection();
            c.setConnectTimeout(2500);
            c.setReadTimeout(5000);
            int code = c.getResponseCode();
            cfgCode = code;
            if (code != 200) return null;
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                byte[] buf = new byte[2048];
                int n;
                while ((n = in.read(buf)) > 0 && bo.size() < 65536) bo.write(buf, 0, n);
            }
            return new JSONObject(bo.toString("UTF-8"));
        } catch (Throwable e) {
            cfgCode = 0;
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** Owner switched battery safe mode on: JPEG camera without any streaming threads, then the one safe loop. */
    private void enterSafe() {
        if (safe || stopped) return;
        runExclusive(() -> {
            if (safe || stopped) return;
            reportMode(true, null);
            stopLoops();
            qPreset = "mid"; reqQ = "mid";
            torch = false; motionTorchActive = false;
            safe = true;
            reqMode = "jpeg";                                            // safe mode is JPEG: a later settings check must not think a mode change is pending
            if (paused) {
                rtcMode = false;
                resumeCam();
            } else if (rtcMode) {
                switchMode(false);
            } else {
                stopJpeg();
                sleepQuietly(500);
                if (!stopped) startJpeg();
            }
            if (stopped) return;
            postJson(port, "/tel/cam/state", "{\"safe\":true}");
            reportMode(false, null);
            JSONObject lc = lastCfg;
            if (lc != null) { safeRev = lc.optLong("rev", 0); applyMotionCfg(lc); }
            startLoops();
        });
    }

    /** Owner switched it off: the camera restarts with the live-picture threads and the five normal loops come back. */
    private void leaveSafe() {
        if (!safe || stopped) return;
        runExclusive(() -> {
            if (!safe || stopped) return;
            stopLoops();
            safe = false;
            postJson(port, "/tel/cam/state", "{\"safe\":false}");
            reportMode(true, null);
            JSONObject lc = lastCfg;
            String q = lc == null ? "mid" : lc.optString("quality", "mid");
            qPreset = q; reqQ = q;
            final boolean wantRtc = lc != null && "rtc".equals(lc.optString("mode", ""));
            if (!paused) {
                if (wantRtc && !rtcMode) {                              // controller wants smooth WebRTC video: switch straight to it
                    switchMode(true);
                    reqMode = "rtc";
                } else if (!rtcMode) {
                    stopJpeg();
                    sleepQuietly(500);
                    if (!stopped) startJpeg();
                    reqMode = "jpeg";
                }
            }
            reportMode(false, null);
            startLoops();
        });
    }

    /** The ONE thread of battery safe mode: settings, server check, light level, picture ring for the clip, person check, clip, app freeze. */
    private void safeLoop(final int lg) {
        long lastCfgAt = 0, lastRingAt = 0;
        int misses = 0;
        while (!stopped && loopGen == lg) {
            try {
                long now = SystemClock.elapsedRealtime();
                if (now - lastCfgAt >= 3000) {                                  // settings + is the chat server still there?
                    lastCfgAt = now;
                    JSONObject j = fetchCfg(safeRev, true);
                    if (cfgCode == 0) {
                        if (++misses >= 2) {
                            int p = chatPort(this);
                            if (p > 0) { if (p != port) { port = p; livePort = p; } misses = 0; serverGone = false; }
                            else serverGone = true;
                        }
                    } else {
                        misses = 0;
                        serverGone = false;
                    }
                    if (j != null) {
                        safeRev = j.optLong("rev", safeRev);
                        lastCfg = j;
                        if (!j.optBoolean("batterySafe", false)) leaveSafe();      // the loop ends itself when the new loops start
                        else { applyMotionCfg(j); checkTest(j); }
                    }
                }
                boolean active = !paused && !serverGone && detActive();
                if (dSched) motionDet.setEnabled(detActive());
                if (!active) {
                    synchronized (clipRing) { clipRing.clear(); }
                    motionPending = false;
                    clipDueAt = 0;
                } else {
                    int m = motionDet.meanLuma();                                // dark room: more exposure (same rule as the normal mode)
                    if (!night && m < 45) applyNight(true);
                    else if (night && m > 70) applyNight(false);
                    boolean hot = now - lastMotionAt < 10000 || motionDet.sinceActivityMs() < 3000 || clipDueAt > 0;
                    if (now - lastRingAt >= (hot ? (sfFast ? 120 : 250) : (sfFast ? 500 : 1000))) { lastRingAt = now; safeRing(); }      // the last seconds, for the clip
                    if (motionPending) {
                        motionPending = false;
                        lastCheck = SystemClock.elapsedRealtime();
                        if (checking.compareAndSet(false, true)) {
                            try { detect(false); } catch (Throwable ignored) { } finally { checking.set(false); }
                        }
                    }
                    if (clipDueAt > 0 && SystemClock.elapsedRealtime() >= clipDueAt) {
                        long at = clipAt;
                        clipDueAt = 0;
                        safeClip(at);
                    }
                }
                now = SystemClock.elapsedRealtime();
                if (motionTorchActive && now - torchOnAt > motionHold * 1000L) {      // flash option: light off again after the hold time
                    motionTorchActive = false;
                    torchOffAt = now;
                    JSONObject lc = lastCfg;
                    if (lc != null) applyCfg(lc);
                }
                if (now - lastFreeze >= 180000) { lastFreeze = now; freezeOthers(); }
                long tick = active && (now - lastMotionAt < 10000 || clipDueAt > 0 || motionTorchActive) ? (sfFast ? 120 : 250) : (sfFast ? 400 : 1000);
                synchronized (safeWake) { if (!motionPending && !stopped && loopGen == lg) safeWake.wait(tick); }
            } catch (InterruptedException e) {
                return;
            } catch (Throwable ignored) {
                sleepQuietly(1000);
            }
        }
    }

    /** A small picture for the clip ring: every second while quiet, 4 per second around an alert. Old ones (> 12 s) are dropped. */
    private void safeRing() {
        Bitmap b = snapshot();
        if (b == null) return;
        int w = Math.min(480, b.getWidth()) & ~1;
        int h = (int) ((long) b.getHeight() * w / Math.max(1, b.getWidth())) & ~1;
        Bitmap s = (w == b.getWidth() && h == b.getHeight()) ? b : Bitmap.createScaledBitmap(b, w, h, true);
        long t = SystemClock.elapsedRealtime();
        synchronized (clipRing) {
            clipRing.add(new Object[]{s, t});
            while (!clipRing.isEmpty() && t - (Long) clipRing.get(0)[1] > 12000) clipRing.remove(0);
            while (clipRing.size() > 48) clipRing.remove(0);
        }
    }

    /** 5 s before + 5 s after the alert as one mp4 in the CCTV group (the 5 s after are already in the ring when this is called). */
    private void safeClip(long at) {
        java.io.File out = null;
        try {
            java.util.ArrayList<Bitmap> fr = new java.util.ArrayList<>();
            java.util.ArrayList<Long> ts = new java.util.ArrayList<>();
            synchronized (clipRing) {
                for (Object[] o : clipRing) {
                    long t = (Long) o[1];
                    if (t >= at - 5000 && t <= at + 5300) { fr.add((Bitmap) o[0]); ts.add(t); }
                }
            }
            if (fr.size() < 4 || stopped) return;
            long[] tl = new long[ts.size()];
            for (int i = 0; i < tl.length; i++) tl[i] = ts.get(i);
            out = new java.io.File(getCacheDir(), "alertclip_" + System.currentTimeMillis() + ".mp4");
            if (!AlertClip.encode(fr, tl, out)) return;
            postClip(port, out, 5, 5);
        } catch (Throwable ignored) {
        } finally {
            if (out != null) out.delete();
        }
    }

    /** Keeps the phone's other apps asleep: every few minutes their background processes are stopped (Android does not let an app do
     *  more than that without root). System apps (phone, messages, keyboard ...) and this app are left alone. */
    private void freezeOthers() {
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
            if (am == null) return;
            Intent li = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            java.util.HashSet<String> done = new java.util.HashSet<>();
            for (android.content.pm.ResolveInfo ri : getPackageManager().queryIntentActivities(li, 0)) {
                android.content.pm.ApplicationInfo ai = ri.activityInfo == null ? null : ri.activityInfo.applicationInfo;
                if (ai == null || ai.packageName.equals(getPackageName())) continue;
                if ((ai.flags & android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0) continue;
                if (done.add(ai.packageName)) am.killBackgroundProcesses(ai.packageName);
            }
        } catch (Throwable ignored) { }
    }

    // ---------------------------------------------------------------- owner controls

    /** Tells the chat server what this phone really did (light on? possible?). The viewer shows it. Never on the main thread. */
    static void postState(final int port, final boolean torchOn, final boolean torchOk) {
        if (port <= 0) return;
        new Thread(() -> {
            HttpURLConnection c = null;
            try {
                byte[] body = ("{\"torch\":" + torchOn + ",\"torchOk\":" + torchOk + "}").getBytes("UTF-8");
                c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/tel/cam/state").openConnection();
                c.setConnectTimeout(1500);
                c.setReadTimeout(1500);
                c.setDoOutput(true);
                c.setRequestMethod("POST");
                c.setRequestProperty("Content-Type", "application/json");
                c.setFixedLengthStreamingMode(body.length);
                c.getOutputStream().write(body);
                c.getResponseCode();
            } catch (Throwable ignored) {
            } finally {
                if (c != null) c.disconnect();
            }
        }, "cc-state").start();
    }

    /** Long poll of the owner's settings (the server answers at once on a change, else after ~20 s). Runs in both modes. */
    private void cfgLoop(final int lg) {
        long rev = 0;
        while (!stopped && loopGen == lg) {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/tel/cam/cfg?rev=" + rev).openConnection();
                c.setConnectTimeout(2500);
                c.setReadTimeout(30000);
                if (c.getResponseCode() == 200) {
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    try (InputStream in = c.getInputStream()) {
                        byte[] buf = new byte[2048];
                        int n;
                        while ((n = in.read(buf)) > 0 && bo.size() < 65536) bo.write(buf, 0, n);
                    }
                    JSONObject j = new JSONObject(bo.toString("UTF-8"));
                    if (loopGen != lg) return;                        // a newer set of loops took over meanwhile
                    rev = j.optLong("rev", rev);
                    lastCfg = j;
                    applyCfg(j);
                } else {
                    Thread.sleep(2000);
                }
            } catch (InterruptedException ie) {
                return;
            } catch (Throwable e) {
                if (!stopped) {
                    try { Thread.sleep(2000); } catch (InterruptedException ie) { return; }
                }
            } finally {
                if (c != null) c.disconnect();
            }
        }
    }

    private void applyCfg(JSONObject j0) {
        if (stopped) return;
        checkTest(j0);
        if (safe) return;                                         // battery safe mode: safeLoop reads the settings itself
        if (j0.optBoolean("batterySafe", false)) { enterSafe(); return; }
        applyMotionCfg(j0);
        JSONObject j = j0;
        if (motionTorchActive && !j0.optBoolean("torch", false)) {       // the light that movement switched on survives other setting changes
            try { j = new JSONObject(j0.toString()); j.put("torch", true); } catch (Throwable ignored) { j = j0; }
        }
        boolean tw = j.optBoolean("torch", false);
        if (tw != torchWantedNow) {                                      // the light changes the picture: do not take that for movement
            torchWantedNow = tw;
            motionDet.mute(4000);
        }
        final boolean wantOn = j.optBoolean("camOn", true);
        if (wantOn == paused) {                                   // the owner switched the camera off / on from the controller
            runExclusive(() -> { if (wantOn) resumeCam(); else pauseCam(); });
            return;                                               // (busy: asked again when the running change is over)
        }
        if (paused) return;
        RtcCamera rc = rtcCam;
        if (rc != null) rc.applyCfg(j);                          // WebRTC: recording, schedule, side, size, light ...
        String mode = j.optString("mode", "");
        if (!mode.equals(reqMode) && ("rtc".equals(mode) || "jpeg".equals(mode))) {
            final boolean toRtc = "rtc".equals(mode);
            if (toRtc == rtcMode) {
                reqMode = mode;
            } else if (runExclusive(() -> switchMode(toRtc))) {
                reqMode = mode;
                return;
            } else {
                return;                                          // busy: asked again when the running change is over
            }
        }
        if (!rtcMode) applyJpegCfg(j);
    }

    private void applyJpegCfg(JSONObject j) {
        String q = j.optString("quality", "mid");
        String side = j.optString("side", "");
        boolean t = j.optBoolean("torch", false);
        boolean newQ = !q.equals(reqQ);
        boolean newSide = !side.equals(reqSide);
        final boolean wantFront = "front".equals(side);
        boolean sideChange = newSide && side.length() > 0 && wantFront != front;
        if (newQ || sideChange) {
            final String fq = q;
            final boolean ff = sideChange ? wantFront : front;
            if (runExclusive(() -> {
                stopJpeg();
                qPreset = fq;
                front = ff;
                torch = j.optBoolean("torch", false) && !ff;
                sleepQuietly(500);                                // let the camera hardware settle
                if (!stopped) startJpeg();
            })) {
                reqQ = q;
                reqSide = side;
            }
            return;
        }
        reqSide = side;
        if (t != torch) jpegTorch(t);
    }

    /** JPEG mode: light on / off on the running camera (a new repeating request, no restart). */
    private void jpegTorch(final boolean on) {
        torch = on;
        Handler hd = handler;
        if (hd == null) return;
        hd.post(() -> {
            boolean ok = false;
            try {
                CaptureRequest.Builder rb = jpegReq;
                CameraCaptureSession s = session;
                if (rb != null && s != null && jpegFlash) {
                    rb.set(CaptureRequest.FLASH_MODE, on ? CaptureRequest.FLASH_MODE_TORCH : CaptureRequest.FLASH_MODE_OFF);
                    s.setRepeatingRequest(rb.build(), null, handler);
                    ok = true;
                }
            } catch (Throwable ignored) {
            }
            postState(port, on && ok, ok || !on);
        });
    }

    /**
     * Follows the chat server. When it is turned off (from the controller or the app) nobody can watch: the camera is released and the
     * service waits. When the server is back (maybe on another port, always with fresh settings) the camera starts again by itself,
     * unless the owner had switched it off. The service itself is never stopped, because Android only lets a camera service
     * be started while the app is on screen.
     */
    private void serverWatch(final int lg) {
        int misses = 0;
        while (!stopped && loopGen == lg) {
            try { Thread.sleep(4000); } catch (InterruptedException e) { return; }
            if (pingBoot(port) == null) {
                misses++;
                if (misses >= 2) {                                   // gone for ~8 s
                    int p = chatPort(this);                          // maybe it came back on another port
                    if (p > 0) {
                        if (p != port) { port = p; livePort = p; }
                        misses = 0;
                    } else if (!paused && !autoPaused) {
                        autoPaused = true;
                        if (!runExclusive(() -> pauseCam())) autoPaused = false;      // busy: the next round asks again
                    }
                }
                continue;
            }
            misses = 0;
            if (autoPaused && paused) {                               // the server is back
                sleepQuietly(1800);                                   // its own settings (camera on / off) arrive first
                JSONObject lc = lastCfg;
                autoPaused = false;
                if (lc != null && !stopped) applyCfg(lc);             // camOn decides: on = resume, off = stay paused
            } else if (autoPaused) {
                autoPaused = false;
            }
        }
    }

    private static void sleepQuietly(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }

    /** One change at a time, on its own thread (closing a camera can take a moment). false = busy right now. */
    private interface Job {
        void run() throws Exception;
    }

    private boolean runExclusive(final Job r) {
        if (!switching.compareAndSet(false, true)) return false;
        new Thread(() -> {
            try {
                r.run();
            } catch (Throwable e) {
                if (!stopped) stopSelf();
            } finally {
                switching.set(false);
                JSONObject lc = lastCfg;
                if (lc != null && !stopped) applyCfg(lc);       // a change that came while this one ran
            }
        }, "cc-mode").start();
        return true;
    }

    /** Releases the camera (WebRTC or JPEG) but keeps the service, the notification and the settings poll: the owner can switch it on again. */
    private void pauseCam() {
        if (stopped || paused) return;
        if (rtcMode) {
            RtcCamera rc = rtcCam;
            rtcCam = null;
            if (rc != null) {
                front = rc.isFront();
                rc.stop();
            }
        } else {
            stopJpeg();
        }
        torch = false;
        paused = true;
        try { startForegroundNow(); } catch (Throwable ignored) { }
        postOff(port);                                           // watchers see "camera off" at once
    }

    private void resumeCam() throws Exception {
        if (stopped || !paused) return;
        sleepQuietly(600);                                       // let the camera hardware settle
        if (stopped) return;
        paused = false;
        autoPaused = false;
        try { startForegroundNow(); } catch (Throwable ignored) { }
        jpegRetries = 0;
        boolean ok;
        try {
            if (rtcMode) ok = startRtc();
            else { startJpeg(); ok = true; }
        } catch (Throwable e) {
            ok = false;
        }
        if (!ok && !stopped) {                                   // could not reopen: stay paused (the owner can try again) instead of dying
            paused = true;
            postOff(port);
        } else if (!stopped) {
            reportMode(false, null);
        }
    }

    /** One try of a sharing mode: true = running. Never throws. */
    private boolean openMode(boolean rtc) {
        try {
            if (rtc) return startRtc();
            startJpeg();
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    /** The owner picked the other way of sharing: WebRTC video <-> JPEG pictures. Same service, same notification. */
    private void switchMode(boolean toRtc) throws Exception {
        if (stopped || paused || toRtc == rtcMode) return;
        reportMode(true, null);                                  // controller: "switching..." (and still the old mode)
        final boolean wasRtc = rtcMode;
        boolean f = front;
        if (wasRtc) {
            RtcCamera rc = rtcCam;
            rtcCam = null;
            if (rc != null) {
                f = rc.isFront();
                rc.stop();
            }
        } else {
            stopJpeg();
        }
        front = f;
        torch = false;
        postOff(port);                                           // the server forgets the old stream at once (watchers reconnect)
        sleepQuietly(900);                                       // let the camera hardware settle
        if (stopped) return;
        rtcMode = toRtc;
        jpegRetries = 0;
        boolean ok = false;
        for (int i = 0; i < 2 && !ok && !stopped; i++) {         // the camera can still be busy for a moment: try twice
            if (i > 0) { teardownMode(toRtc); sleepQuietly(1200); }
            ok = openMode(toRtc);
        }
        if (!ok && !stopped) {                                   // the new mode will not start: go back to the old one, the service keeps living
            teardownMode(toRtc);
            sleepQuietly(1200);
            rtcMode = wasRtc;
            reqMode = wasRtc ? "rtc" : "jpeg";                   // what really runs: no endless retry of the failed mode
            ok = openMode(wasRtc);
            if (ok) { reportMode(false, toRtc ? "rtc" : "jpeg"); return; }   // controller: "could not start X, still on Y"
        }
        if (!ok && !stopped) { stopSelf(); return; }             // not even the old mode comes back: nothing left to run
        if (!stopped) reportMode(false, null);
    }

    /** Closes whatever a failed start left open, so the next try begins clean. */
    private void teardownMode(boolean rtc) {
        try {
            if (rtc) {
                RtcCamera rc = rtcCam;
                rtcCam = null;
                if (rc != null) rc.stop();
            } else {
                stopJpeg();
            }
        } catch (Throwable ignored) {
        }
    }

    /** The owner's test button (any mode, safe mode too): one picture of this very moment goes to the CCTV group at once. */
    private void checkTest(JSONObject j) {
        long r = j.optLong("reportSeq", 0);
        if (r > reportDone) { reportDone = r; new Thread(this::sendTrafficNow, "cc-report").start(); }
        long t = j.optLong("testSeq", 0);
        if (t <= testDone) return;
        testDone = t;
        new Thread(this::sendTest, "cc-test").start();
    }

    // ---------------------------------------------------------------- door traffic (in / out per hour)

    /** Looks at the door only while something moves (saves battery); person-only mode already scans all the time and feeds trackTraffic itself. */
    private void trafficLoop(final int lg) {
        while (!stopped && loopGen == lg) {
            try {
                trafficHourly();
                long now = SystemClock.elapsedRealtime();
                boolean active = trafficOn && !paused && !safe && detActive() && !(personDet != null && personDet.isFailed());
                if (!active) { endStaleTrack(now); Thread.sleep(1000); continue; }
                boolean tracking;
                synchronized (tLock) { tracking = tN > 0 && now - tLastT < 3000; }
                if (!detPerson && (motionDet.sinceActivityMs() < 4000 || tracking) && checking.compareAndSet(false, true)) {
                    try { scanTraffic(); } finally { checking.set(false); }
                    endStaleTrack(SystemClock.elapsedRealtime());
                    Thread.sleep(120);
                } else {
                    endStaleTrack(now);
                    Thread.sleep(detPerson ? 500 : 250);
                }
            } catch (InterruptedException e) {
                return;
            } catch (Throwable ignored) {
                sleepQuietly(500);
            }
        }
    }

    private void scanTraffic() {
        Bitmap b = snapshot();
        if (b == null) return;
        boolean dark = night || motionDet.meanLuma() < 55;
        pd();
        personDet.setBody("high".equals(detSens) ? 0.035f : "low".equals(detSens) ? 0.08f : 0.05f,
                "high".equals(detSens) ? 0.22f : "low".equals(detSens) ? 0.36f : 0.28f);
        int n = personDet.count(b, dark, personMin(true, dark));
        if (n > 0) trackTraffic(personDet.lastCx(), personDet.lastArea(), SystemClock.elapsedRealtime());
    }

    /** One look at the biggest person: a walk is a series of looks (less than 2.5 s apart); when it ends, its direction is judged. */
    private void trackTraffic(float cx, float area, long t) {
        if (cx < 0f || area <= 0f) return;
        synchronized (tLock) {
            if (tN > 0 && t - tLastT > 2500) finishTrackLocked();
            if (tN == 0) { tFirstT = t; tFirstCx = cx; tFirstA = area; }
            tN++; tLastT = t; tLastCx = cx; tLastA = area;
        }
    }

    private void endStaleTrack(long now) {
        synchronized (tLock) { if (tN > 0 && now - tLastT > 2500) finishTrackLocked(); }
    }

    private void finishTrackLocked() {
        if (tN >= 3 && tLastT - tFirstT >= 600) {
            boolean depth = "near".equals(trafficIn) || "far".equals(trafficIn);
            String mv = "";
            if (depth) {
                float ratio = tLastA / Math.max(1e-4f, tFirstA);
                if (ratio >= 1.35f) mv = "near"; else if (ratio <= 0.74f) mv = "far";
            } else {
                float dx = tLastCx - tFirstCx;
                if (dx >= 0.25f) mv = "lr"; else if (dx <= -0.25f) mv = "rl";
            }
            if (mv.isEmpty()) hUnk++;
            else if (mv.equals(trafficIn)) { hIn++; dIn++; }
            else { hOut++; dOut++; }
        }
        tN = 0;
    }

    private static String hourLabel(java.util.Calendar c) {
        return new java.text.SimpleDateFormat("h a", java.util.Locale.US).format(c.getTime());
    }

    private static String trafficText(String span, int in, int out, int unk, int dayIn, int dayOut) {
        return "📊 ঘণ্টার হিসাব (" + span + "): ঢুকেছেন " + in + " জন, বেরিয়েছেন " + out + " জন"
                + (unk > 0 ? ", দিক বোঝা যায়নি " + unk + " জন" : "")
                + " | আজ মোট: ঢুকেছেন " + dayIn + ", বেরিয়েছেন " + dayOut;
    }

    /** At every full hour: the hour that has just ended goes to the CCTV group, then the hour counters start from zero. */
    private void trafficHourly() {
        java.util.Calendar c = java.util.Calendar.getInstance();
        int dk = c.get(java.util.Calendar.YEAR) * 400 + c.get(java.util.Calendar.DAY_OF_YEAR);
        int hk = dk * 24 + c.get(java.util.Calendar.HOUR_OF_DAY);
        String text = null;
        synchronized (tLock) {
            if (hourKey < 0) { hourKey = hk; dayKey = dk; return; }
            if (hk == hourKey) return;
            if (tN > 0) finishTrackLocked();
            java.util.Calendar p = (java.util.Calendar) c.clone();
            p.add(java.util.Calendar.HOUR_OF_DAY, -1);
            text = trafficText(hourLabel(p) + " – " + hourLabel(c), hIn, hOut, hUnk, dIn, dOut);
            hIn = hOut = hUnk = 0;
            hourKey = hk;
            if (dk != dayKey) { dIn = dOut = 0; dayKey = dk; }
        }
        if (trafficOn && !paused && !safe) {
            final String fx = text; final int fport = port;
            new Thread(() -> postAlert(fport, 0, null, "", null, "report", fx), "cc-traffic-post").start();
        }
    }

    /** The owner's button: the count of this hour so far, right now (the hour counters keep running). */
    private void sendTrafficNow() {
        try {
            String text;
            if (safe) text = "🔋 ব্যাটারি সেফ মোডে আসা-যাওয়ার হিসাব বন্ধ থাকে (ব্যাটারি বাঁচাতে)। WebRTC বা JPEG মোডে চালু করুন";
            else if (!trafficOn) text = "📊 আসা-যাওয়ার হিসাব বন্ধ আছে (সেটিংয়ে চালু করুন)";
            else {
                java.util.Calendar c = java.util.Calendar.getInstance();
                synchronized (tLock) {
                    if (tN > 0 && SystemClock.elapsedRealtime() - tLastT > 2500) finishTrackLocked();
                    text = trafficText(hourLabel(c) + " থেকে এখন পর্যন্ত", hIn, hOut, hUnk, dIn, dOut);
                }
            }
            postAlert(port, 0, null, "", null, "report", text);
            postJson(port, "/tel/cam/state", "{\"testOk\":true}");
        } catch (Throwable e) {
            postJson(port, "/tel/cam/state", "{\"testErr\":\"error\"}");
        }
    }

    private void sendTest() {
        try {
            if (paused || stopped) { postJson(port, "/tel/cam/state", "{\"testErr\":\"camera off\"}"); return; }
            Bitmap b = snapshot();
            boolean dark = night || motionDet.meanLuma() < 55;
            byte[] jpg = b != null ? jpegOf(b, dark, false) : null;
            if (jpg == null) { postJson(port, "/tel/cam/state", "{\"testErr\":\"no picture\"}"); return; }
            if (doorBeepOn) DoorBeep.play(getApplicationContext(), true);            // you also hear that the phone is alive
            postAlert(port, 0, jpg, "", null, "test", "🧪 টেস্ট ছবি (" + (safe ? "সেফ" : rtcMode ? "WebRTC" : "JPEG") + " মোড)");
            postJson(port, "/tel/cam/state", "{\"testOk\":true}");
        } catch (Throwable e) {
            postJson(port, "/tel/cam/state", "{\"testErr\":\"error\"}");
        }
    }

    /** Tells the server which mode REALLY runs (rtc / jpeg / safe) so the controller shows the truth, not just the wish.
     *  err = the mode that could not be started (the controller then drops that wish and shows a message). */
    private void reportMode(boolean switching, String err) {
        final String m = safe ? "safe" : (rtcMode ? "rtc" : "jpeg");
        postJson(port, "/tel/cam/state", "{\"mode\":\"" + m + "\",\"switching\":" + switching
                + (err != null ? ",\"modeErr\":\"" + err + "\"" : "") + "}");
    }

    private static void postJson(int p, String path, String body) {
        if (p <= 0) return;
        HttpURLConnection c = null;
        try {
            byte[] b = body.getBytes("UTF-8");
            c = (HttpURLConnection) new URL("http://127.0.0.1:" + p + path).openConnection();
            c.setConnectTimeout(1500);
            c.setReadTimeout(1500);
            c.setDoOutput(true);
            c.setRequestMethod("POST");
            c.setRequestProperty("Content-Type", "application/json");
            c.setFixedLengthStreamingMode(b.length);
            c.getOutputStream().write(b);
            c.getResponseCode();
        } catch (Throwable ignored) {
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** Tells the chat server the camera is off / changed (blocks a moment: call it from a background thread). */
    private static void postOff(int p) {
        if (p <= 0) return;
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
    }

    private void onFrame(ImageReader r) {
        Image im = null;
        try {
            im = r.acquireLatestImage();
            if (im == null || stopped) return;
            if (motionDet.wantFrame()) {                    // Y plane = brightness; a few looks a second are enough
                try {
                    Image.Plane yp = im.getPlanes()[0];
                    motionDet.feed(yp.getBuffer(), yp.getRowStride(), yp.getPixelStride(), im.getWidth(), im.getHeight());
                } catch (Throwable ignored) {
                }
            }
            long now = SystemClock.elapsedRealtime();
            long gap = safe ? 3600000L : viewers > 0 ? frameGap : 2500;      // up to ~25 pictures/s while someone watches, almost idle otherwise
            if (now - lastSent < gap && !snapNow) return;
            snapNow = false;
            lastSent = now;
            byte[] jpg = toJpeg(im, quality);
            synchronized (lock) {
                latest = jpg;
                latestAt = now;
                lock.notifyAll();
            }
        } catch (Throwable ignored) {
        } finally {
            if (im != null) im.close();
        }
    }

    /** True when the U and V planes share memory as V,U,V,U (NV21): then the V plane can be copied as it is. */
    private static boolean interleavedVU(ByteBuffer u, ByteBuffer v, int rs, int w, int h) {
        try {
            int start = (h / 4) * rs;
            int n = Math.min(32, w / 2 - 1);
            for (int i = 0; i < n; i++) {
                if (u.get(start + 2 * i) != v.get(start + 2 * i + 1)) return false;
            }
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    /** YUV_420_888 -> NV21 -> JPEG. */
    private static byte[] toJpeg(Image im, int quality) {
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
        if (ps == 2 && p[2].getPixelStride() == 2 && interleavedVU(u, v, rs, w, h)) {
            // the usual case: the V plane already holds V,U,V,U... which is exactly NV21 (fast row copies)
            for (int row = 0; row < h / 2; row++) {
                int start = row * rs;
                int len = Math.min(w, v.limit() - start);
                v.position(start);
                v.get(nv, pos, len);
                if (len < w) nv[pos + w - 1] = u.get(start + w - 2);   // the very last byte is missing from the V buffer
                pos += w;
            }
        } else {
            for (int row = 0; row < h / 2; row++) {
                for (int col = 0; col < w / 2; col++) {
                    int idx = row * rs + col * ps;
                    nv[pos++] = v.get(idx);
                    nv[pos++] = u.get(idx);
                }
            }
        }
        YuvImage yi = new YuvImage(nv, ImageFormat.NV21, w, h, null);
        ByteArrayOutputStream bos = new ByteArrayOutputStream(48 * 1024);
        yi.compressToJpeg(new Rect(0, 0, w, h), quality, bos);
        return bos.toByteArray();
    }

    /** One streaming upload to the local chat server; frames are [u32 length][u16 rotation][u8 side][jpeg]. Reconnects by itself. */
    private void sendLoop(final int g) {
        while (!stopped && gen == g) {
            HttpURLConnection c = null;
            OutputStream o = null;
            try {
                c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/tel/cam/push").openConnection();
                c.setConnectTimeout(2500);
                c.setDoOutput(true);
                c.setRequestMethod("POST");
                c.setRequestProperty("Content-Type", "application/x-cam");
                c.setChunkedStreamingMode(0);
                o = c.getOutputStream();
                byte[] last = null;
                while (!stopped && gen == g) {
                    byte[] jpg;
                    synchronized (lock) {
                        while (!stopped && gen == g && latest == last) lock.wait(2000);
                        if (stopped || gen != g) break;
                        jpg = latest;
                    }
                    last = jpg;
                    ByteBuffer hd = ByteBuffer.allocate(7);
                    hd.putInt(jpg.length).putShort((short) rotation).put((byte) (front ? 1 : 0));
                    o.write(hd.array());
                    o.write(jpg);
                    o.flush();
                }
            } catch (Throwable e) {
                if (!stopped && gen == g) {
                    try { Thread.sleep(700); } catch (InterruptedException ie) { return; }
                }
            } finally {
                try { if (o != null) o.close(); } catch (Throwable ignored) { }
                if (c != null) c.disconnect();
            }
        }
    }

    /** Share of pictures the server had to hold back because a viewer was behind: smaller/slower pictures when high, richer when low. */
    private void adapt(double cong) {
        if (cong > 0.30) {
            quality = Math.max(30, quality - 8);
            frameGap = Math.min(220, frameGap + 30);
        } else if (cong < 0.08) {
            quality = Math.min(60, quality + 3);
            frameGap = Math.max(40, frameGap - 8);
        }
    }

    /** Asks the server now and then how many phones are watching (nobody watching = almost no pictures). */
    private void viewerLoop(final int g) {
        while (!stopped && gen == g) {
            try {
                Thread.sleep(2000);
            } catch (InterruptedException e) {
                return;
            }
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/tel/cam/viewers").openConnection();
                c.setConnectTimeout(1500);
                c.setReadTimeout(1500);
                if (c.getResponseCode() == 200) {
                    try (InputStream in = c.getInputStream()) {
                        ByteArrayOutputStream bo = new ByteArrayOutputStream();
                        byte[] buf = new byte[128];
                        int n;
                        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                        String body = bo.toString("UTF-8");
                        int i = body.indexOf("\"v\":");
                        if (i >= 0) {
                            int j = i + 4, k = j;
                            while (k < body.length() && Character.isDigit(body.charAt(k))) k++;
                            if (k > j) viewers = Integer.parseInt(body.substring(j, k));
                        }
                        int ci = body.indexOf("\"cong\":");
                        if (ci >= 0 && viewers > 0) {
                            int j = ci + 7, k = j;
                            while (k < body.length() && (Character.isDigit(body.charAt(k)) || body.charAt(k) == '.')) k++;
                            if (k > j) adapt(Double.parseDouble(body.substring(j, k)));
                        }
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (c != null) c.disconnect();
            }
        }
    }

    @Override
    public void onDestroy() {
        VoiceWarn.stop();
        stopped = true;
        running = false;
        synchronized (lock) {
            lock.notifyAll();
        }
        gen++;
        livePort = 0;
        try { if (viewerThread != null) viewerThread.interrupt(); } catch (Throwable ignored) { }
        try { if (cfgThread != null) cfgThread.interrupt(); } catch (Throwable ignored) { }
        try { if (watchThread != null) watchThread.interrupt(); } catch (Throwable ignored) { }
        try { if (motionThread != null) motionThread.interrupt(); } catch (Throwable ignored) { }
        try { if (personThread != null) personThread.interrupt(); } catch (Throwable ignored) { }
        try { if (clipThread != null) clipThread.interrupt(); } catch (Throwable ignored) { }
        NetWatch.enable(getApplicationContext(), false, null);
        try { if (safeThread != null) safeThread.interrupt(); } catch (Throwable ignored) { }
        synchronized (safeWake) { safeWake.notifyAll(); }
        try { motionExec.shutdownNow(); } catch (Throwable ignored) { }
        try { if (personDet != null) personDet.close(); } catch (Throwable ignored) { }
        final RtcCamera rc = rtcCam;
        rtcCam = null;
        if (rc != null) new Thread(rc::stop, "cc-rtc-stop").start();       // closing the camera can take a moment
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
                    c = (HttpURLConnection) new URL("http://127.0.0.1:" + p + "/tel/cam/off?end=1").openConnection();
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
        super.onDestroy();
    }
}
