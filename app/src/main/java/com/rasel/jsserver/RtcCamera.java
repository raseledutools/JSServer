package com.rasel.jsserver;

import android.content.Context;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.media.AudioManager;
import android.os.Handler;
import android.util.Range;
import android.view.Surface;

import org.json.JSONArray;
import org.json.JSONObject;
import org.webrtc.Camera2Enumerator;
import org.webrtc.CameraVideoCapturer;
import org.webrtc.DataChannel;
import org.webrtc.DefaultVideoDecoderFactory;
import org.webrtc.DefaultVideoEncoderFactory;
import org.webrtc.EglBase;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.RtpParameters;
import org.webrtc.RtpSender;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;
import org.webrtc.SurfaceTextureHelper;
import org.webrtc.VideoSource;
import org.webrtc.VideoTrack;
import org.webrtc.audio.JavaAudioDeviceModule;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * CC camera over WebRTC. The phone films with Camera2 (hardware H.264/VP8 encoder) and every viewer gets its own
 * PeerConnection. Only the two small SDP messages travel through the local chat server (127.0.0.1):
 * GET /tel/cam/rtc/next gives the next viewer offer, POST /tel/cam/rtc/answer takes our answer back.
 * ICE candidates are not trickled: the answer is sent when gathering is complete (or after a few seconds).
 * Lives inside CameraService (foreground service, type camera), so it keeps filming with the screen off.
 */
final class RtcCamera {
    private static final int MAX_VIEWERS = 4;

    private final Context app;
    private final int port;
    private final boolean wantFront;
    private volatile boolean stopped = false;
    private volatile HttpURLConnection pollConn;              // the running long poll: stop() cuts it, so no old poller outlives this camera
    private volatile boolean front = false;
    boolean isFront() { return front; }

    private EglBase egl;
    private PeerConnectionFactory factory;
    private SurfaceTextureHelper helper;
    private CameraVideoCapturer capturer;
    private VideoSource source;
    private VideoTrack track;
    private CctvRecorder recorder;
    private JavaAudioDeviceModule adm;                     // plays the intercom voice (remote audio); the mic is never opened
    private Thread poller;
    private volatile String quality = "mid";
    private volatile boolean torchOn = false;
    private volatile boolean night = false;                  // dark scene: the camera requests extra exposure (see CameraService.lowLight)
    volatile boolean snapWanted = false;                   // CameraService asks for one colour picture (for the motion alert photo)
    volatile byte[] snapJpeg;
    volatile int snapRot;
    volatile MotionDetector motion;                        // set by CameraService before start(): looks at the live pictures for movement
    private final Set<String> audioPeers = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private boolean routed = false, oldSpeaker = false;
    private int oldMode = AudioManager.MODE_NORMAL;
    private final ExecutorService io = Executors.newCachedThreadPool();
    private final Map<String, PeerConnection> peers = new ConcurrentHashMap<>();

    RtcCamera(Context ctx, int port, boolean front) {
        this.app = ctx.getApplicationContext();
        this.port = port;
        this.wantFront = front;
    }

    /** Opens the camera and starts waiting for viewers. Returns false when the camera or WebRTC could not start. */
    boolean start() {
        try {
            PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(app).createInitializationOptions());
            egl = EglBase.create();
            try {
                adm = JavaAudioDeviceModule.builder(app).createAudioDeviceModule();
            } catch (Throwable e) {
                adm = null;
            }
            PeerConnectionFactory.Builder fb = PeerConnectionFactory.builder();
            if (adm != null) fb.setAudioDeviceModule(adm);
            factory = fb
                    .setVideoEncoderFactory(new DefaultVideoEncoderFactory(egl.getEglBaseContext(), true, true))
                    .setVideoDecoderFactory(new DefaultVideoDecoderFactory(egl.getEglBaseContext()))
                    .createPeerConnectionFactory();

            Camera2Enumerator en = new Camera2Enumerator(app);
            String name = null, any = null;
            for (String n : en.getDeviceNames()) {
                if (any == null) any = n;
                if (wantFront ? en.isFrontFacing(n) : en.isBackFacing(n)) {
                    name = n;
                    break;
                }
            }
            if (name == null) name = any;
            if (name == null) {
                stop();
                return false;
            }
            front = en.isFrontFacing(name);
            capturer = en.createCapturer(name, null);
            if (capturer == null) {
                stop();
                return false;
            }
            helper = SurfaceTextureHelper.create("cc-capture", egl.getEglBaseContext());
            source = factory.createVideoSource(false);
            capturer.initialize(helper, app, source.getCapturerObserver());
            capturer.startCapture(1280, 720, 20);          // 20 fps (was 30): fewer frames to scale, encode and stream = cooler phone; the recorder keeps ~10 fps
            track = factory.createVideoTrack("cc-video", source);
            if (CctvRecorder.ENABLED) {                 // CCTV: record this camera into 15 min files, uploaded to the CCTV group
                try {
                    recorder = new CctvRecorder(app, port);
                    recorder.start();
                    track.addSink(recorder);
                } catch (Throwable e) {
                    recorder = null;                    // recording must never stop the live view
                }
            }

            try {                                       // motion detection: a few pictures a second, never in the way of the video
                track.addSink(frame -> {
                    if (snapWanted && !stopped) {
                        snapWanted = false;
                        org.webrtc.VideoFrame.I420Buffer sb = null;
                        try {
                            sb = frame.getBuffer().toI420();
                            snapRot = frame.getRotation();
                            snapJpeg = i420ToJpeg(sb);
                        } catch (Throwable ignored) {
                        } finally {
                            if (sb != null) sb.release();
                        }
                    }
                    MotionDetector d = motion;
                    if (d == null || stopped || !d.wantFrame()) return;
                    org.webrtc.VideoFrame.I420Buffer b = null;
                    try {
                        b = frame.getBuffer().toI420();
                        d.feed(b.getDataY(), b.getStrideY(), 1, b.getWidth(), b.getHeight());
                    } catch (Throwable ignored) {
                    } finally {
                        if (b != null) b.release();
                    }
                });
            } catch (Throwable ignored) {
            }

            poller = new Thread(this::pollLoop, "cc-rtc-poll");
            poller.start();
            return true;
        } catch (Throwable e) {
            stop();
            return false;
        }
    }

    /** One colour picture as JPEG (not yet rotated upright; see snapRot). */
    private static byte[] i420ToJpeg(org.webrtc.VideoFrame.I420Buffer b) {
        int w = b.getWidth(), h = b.getHeight();
        byte[] nv = new byte[w * h * 3 / 2];
        java.nio.ByteBuffer y = b.getDataY(), u = b.getDataU(), v = b.getDataV();
        int ys = b.getStrideY(), us = b.getStrideU(), vs = b.getStrideV(), pos = 0;
        for (int row = 0; row < h; row++) {
            for (int col = 0; col < w; col++) nv[pos++] = y.get(row * ys + col);
        }
        for (int row = 0; row < h / 2; row++) {
            for (int col = 0; col < w / 2; col++) {
                nv[pos++] = v.get(row * vs + col);
                nv[pos++] = u.get(row * us + col);
            }
        }
        android.graphics.YuvImage yi = new android.graphics.YuvImage(nv, android.graphics.ImageFormat.NV21, w, h, null);
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream(96 * 1024);
        yi.compressToJpeg(new android.graphics.Rect(0, 0, w, h), 85, bo);
        return bo.toByteArray();
    }

    /** Stops everything. Blocks while the camera closes: call it from a background thread. */
    void stop() {
        if (stopped && factory == null) return;
        stopped = true;
        try { if (poller != null) poller.interrupt(); } catch (Throwable ignored) { }
        try { HttpURLConnection pc0 = pollConn; if (pc0 != null) pc0.disconnect(); } catch (Throwable ignored) { }   // the server forgets this poller at once
        if (torchOn) setTorch(false);
        routeSpeaker(false);
        try { if (track != null && recorder != null) track.removeSink(recorder); } catch (Throwable ignored) { }
        try { if (recorder != null) recorder.stop(); } catch (Throwable ignored) { }
        recorder = null;
        for (PeerConnection pc : peers.values()) {
            try { pc.close(); } catch (Throwable ignored) { }
            try { pc.dispose(); } catch (Throwable ignored) { }
        }
        peers.clear();
        try { if (capturer != null) capturer.stopCapture(); } catch (Throwable ignored) { }
        try { if (capturer != null) capturer.dispose(); } catch (Throwable ignored) { }
        try { if (track != null) track.dispose(); } catch (Throwable ignored) { }
        try { if (source != null) source.dispose(); } catch (Throwable ignored) { }
        try { if (helper != null) helper.dispose(); } catch (Throwable ignored) { }
        try { if (factory != null) factory.dispose(); } catch (Throwable ignored) { }
        try { if (adm != null) adm.release(); } catch (Throwable ignored) { }
        adm = null;
        try { if (egl != null) egl.release(); } catch (Throwable ignored) { }
        capturer = null;
        track = null;
        source = null;
        helper = null;
        factory = null;
        egl = null;
        io.shutdownNow();
    }

    // ---------------------------------------------------------------- settings from the server (owner controls)
    // CameraService polls the settings and hands them over here (also the ones that arrived before the camera was ready).

    void applyCfg(JSONObject j) {
        if (stopped) return;
        CctvRecorder r = recorder;
        if (r != null) r.setCfg(j);                                  // recording on/off, schedule, upload conditions
        boolean restarted = false;                                    // the camera session restarts: the light goes out
        String q = j.optString("quality", "mid");
        if (!q.equals(quality)) {
            quality = q;
            try {
                CameraVideoCapturer cap = capturer;
                if (cap != null) {
                    if ("low".equals(q)) cap.changeCaptureFormat(640, 360, 15);
                    else if ("high".equals(q)) cap.changeCaptureFormat(1920, 1080, 30);
                    else cap.changeCaptureFormat(1280, 720, 30);
                    restarted = true;
                }
            } catch (Throwable ignored) {
            }
        }
        String side = j.optString("side", "");
        if (side.length() > 0 && side.equals("front") != front) {
            try {
                CameraVideoCapturer cap = capturer;
                if (cap != null) {
                    cap.switchCamera(new CameraVideoCapturer.CameraSwitchHandler() {
                        @Override public void onCameraSwitchDone(boolean isFront) { front = isFront; }
                        @Override public void onCameraSwitchError(String e) { }
                    });
                    restarted = true;
                }
            } catch (Throwable ignored) {
            }
        }
        boolean torch = j.optBoolean("torch", false);
        if (torch != torchOn || (torch && restarted)) applyTorch(torch, restarted ? 2200 : 0);
    }

    private void applyTorch(final boolean on, final long delayMs) {
        new Thread(() -> {
            try { if (delayMs > 0) Thread.sleep(delayMs); } catch (InterruptedException e) { return; }
            if (stopped) return;
            boolean ok = setTorch(on);
            CameraService.postState(CameraService.portOr(port), torchOn, ok || !on);       // the viewer shows whether the light really came on
        }, "cc-torch").start();
    }

    private static Object fld(Object o, String name) throws Exception {
        Class<?> c = o.getClass();
        while (c != null) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(o);
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    /**
     * The light while WebRTC owns the camera: the running capture session gets a new repeating request with the torch flag.
     * (CameraManager.setTorchMode does not work on most phones while the camera is open.) Looks into WebRTC's Camera2 session
     * by name; if that ever changes it just returns false and the other way is tried.
     */
    private boolean torchViaSession(boolean on) {
        try {
            CameraVideoCapturer cap = capturer;
            if (cap == null) return false;
            Object sess = fld(cap, "currentSession");
            if (sess == null) return false;
            CameraDevice dev = (CameraDevice) fld(sess, "cameraDevice");
            CameraCaptureSession cs = (CameraCaptureSession) fld(sess, "captureSession");
            Surface surf = (Surface) fld(sess, "surface");
            Handler hd = (Handler) fld(sess, "cameraThreadHandler");
            CameraCharacteristics cc = (CameraCharacteristics) fld(sess, "cameraCharacteristics");
            if (dev == null || cs == null || surf == null) return false;
            CaptureRequest.Builder rb = dev.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
            rb.addTarget(surf);
            int fps = "low".equals(quality) ? 15 : 30;
            Range<Integer>[] rs = cc == null ? null : cc.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
            if (rs != null && rs.length > 0) {
                Range<Integer> best = rs[0];
                int bestScore = Integer.MAX_VALUE;
                for (Range<Integer> r : rs) {
                    int sc = Math.abs(r.getUpper() - fps) * 100 + Math.abs(r.getLower() - fps);
                    if (sc < bestScore) { bestScore = sc; best = r; }
                }
                rb.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, best);
            }
            rb.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            rb.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
            rb.set(CaptureRequest.FLASH_MODE, on ? CaptureRequest.FLASH_MODE_TORCH : CaptureRequest.FLASH_MODE_OFF);
            CameraService.lowLight(rb, cc, night, false);
            cs.setRepeatingRequest(rb.build(), null, hd);
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    /** Dark scene on / off: the running capture session gets the extra exposure (the light state stays as it is). */
    void setNight(boolean on) {
        night = on;
        if (stopped) return;
        final boolean t = torchOn;
        new Thread(() -> { try { torchViaSession(t); } catch (Throwable ignored) { } }, "cc-night").start();
    }

    /** Second way: the system torch switch (works only when the phone lets the torch run next to an open camera). */
    private boolean torchViaManager(boolean on) {
        try {
            CameraManager cm = (CameraManager) app.getSystemService(Context.CAMERA_SERVICE);
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics cc = cm.getCameraCharacteristics(id);
                Integer facing = cc.get(CameraCharacteristics.LENS_FACING);
                Boolean flash = cc.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK && Boolean.TRUE.equals(flash)) {
                    cm.setTorchMode(id, on);
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** true = the light now is as asked. The front camera has no light. */
    private boolean setTorch(boolean on) {
        if (front) {
            torchOn = false;
            return !on;
        }
        if (torchViaSession(on) || torchViaManager(on)) {
            torchOn = on;
            return true;
        }
        if (!on) torchOn = false;
        return !on;
    }

    /** Intercom voice should come out of the loudspeaker, not the earpiece. */
    private synchronized void routeSpeaker(boolean on) {
        try {
            AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
            if (on && !routed) {
                oldMode = am.getMode();
                oldSpeaker = am.isSpeakerphoneOn();
                am.setMode(AudioManager.MODE_IN_COMMUNICATION);
                am.setSpeakerphoneOn(true);
                routed = true;
            } else if (!on && routed) {
                am.setSpeakerphoneOn(oldSpeaker);
                am.setMode(oldMode);
                routed = false;
            }
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------- signalling through the local chat server

    private void pollLoop() {
        while (!stopped) {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL("http://127.0.0.1:" + CameraService.portOr(port) + "/tel/cam/rtc/next?side="
                        + (front ? "front" : "back")).openConnection();
                c.setConnectTimeout(2500);
                c.setReadTimeout(15000);
                pollConn = c;
                if (stopped) return;
                int code = c.getResponseCode();
                if (stopped) return;                                   // stopped while waiting: never touch the closed camera
                if (code == 200) {
                    JSONObject j = new JSONObject(readAll(c.getInputStream()));
                    if (stopped) { postAnswer(j.getString("id"), null); return; }
                    onOffer(j.getString("id"), j.getString("sdp"), j.optJSONArray("ice"));
                } else if (code != 204) {
                    Thread.sleep(1000);
                }
            } catch (InterruptedException ie) {
                return;
            } catch (Throwable e) {
                if (!stopped) {
                    try { Thread.sleep(800); } catch (InterruptedException ie) { return; }
                }
            } finally {
                if (c != null) c.disconnect();
            }
        }
    }

    private static String readAll(InputStream in) throws Exception {
        try (InputStream i = in) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = i.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toString("UTF-8");
        }
    }

    /** Sends our answer (sdp) or a failure (sdp == null) for this viewer. Never on the WebRTC signalling thread. */
    private void postAnswer(final String id, final String sdp) {
        try {
            io.execute(() -> {
                HttpURLConnection c = null;
                try {
                    JSONObject o = new JSONObject();
                    o.put("id", id);
                    if (sdp != null) o.put("sdp", sdp); else o.put("error", "fail");
                    byte[] body = o.toString().getBytes("UTF-8");
                    c = (HttpURLConnection) new URL("http://127.0.0.1:" + CameraService.portOr(port) + "/tel/cam/rtc/answer").openConnection();
                    c.setConnectTimeout(2500);
                    c.setReadTimeout(4000);
                    c.setDoOutput(true);
                    c.setRequestMethod("POST");
                    c.setRequestProperty("Content-Type", "application/json");
                    c.setFixedLengthStreamingMode(body.length);
                    try (OutputStream os = c.getOutputStream()) {
                        os.write(body);
                    }
                    c.getResponseCode();
                } catch (Throwable ignored) {
                } finally {
                    if (c != null) c.disconnect();
                }
            });
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------- one viewer = one PeerConnection

    private static class Sdp implements SdpObserver {
        @Override public void onCreateSuccess(SessionDescription d) { }
        @Override public void onSetSuccess() { }
        @Override public void onCreateFailure(String e) { }
        @Override public void onSetFailure(String e) { }
    }

    private List<PeerConnection.IceServer> iceServers(JSONArray ice) {
        List<PeerConnection.IceServer> out = new ArrayList<>();
        if (ice == null) return out;
        for (int i = 0; i < ice.length(); i++) {
            try {
                JSONObject o = ice.getJSONObject(i);
                List<String> urls = new ArrayList<>();
                Object u = o.opt("urls");
                if (u instanceof JSONArray) {
                    JSONArray a = (JSONArray) u;
                    for (int k = 0; k < a.length(); k++) urls.add(a.getString(k));
                } else if (u != null) {
                    urls.add(String.valueOf(u));
                }
                if (urls.isEmpty()) continue;
                PeerConnection.IceServer.Builder b = PeerConnection.IceServer.builder(urls);
                if (o.has("username")) b.setUsername(o.getString("username"));
                if (o.has("credential")) b.setPassword(o.getString("credential"));
                out.add(b.createIceServer());
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private void drop(final String id) {
        final PeerConnection pc = peers.remove(id);
        if (audioPeers.remove(id) && audioPeers.isEmpty()) routeSpeaker(false);
        if (pc == null) return;
        try {
            io.execute(() -> {                      // never close a connection from inside its own callback
                try { pc.close(); } catch (Throwable ignored) { }
                try { pc.dispose(); } catch (Throwable ignored) { }
            });
        } catch (Throwable ignored) {
        }
    }

    private void onOffer(final String id, String offerSdp, JSONArray ice) {
        if (stopped || factory == null || track == null) {
            postAnswer(id, null);
            return;
        }
        if (peers.size() >= MAX_VIEWERS) {
            postAnswer(id, null);
            return;
        }
        PeerConnection.RTCConfiguration cfg = new PeerConnection.RTCConfiguration(iceServers(ice));
        cfg.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
        cfg.continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE;

        final PeerConnection[] ref = new PeerConnection[1];
        final AtomicBoolean answered = new AtomicBoolean(false);
        final Runnable sendAnswer = () -> {
            PeerConnection p = ref[0];
            if (p == null || !answered.compareAndSet(false, true)) return;
            SessionDescription ld = p.getLocalDescription();
            postAnswer(id, ld == null ? null : ld.description);
        };

        PeerConnection pc = factory.createPeerConnection(cfg, new PeerConnection.Observer() {
            @Override public void onSignalingChange(PeerConnection.SignalingState s) { }
            @Override public void onIceConnectionChange(PeerConnection.IceConnectionState s) { }
            @Override public void onIceConnectionReceivingChange(boolean b) { }
            @Override public void onIceCandidate(IceCandidate c) { }
            @Override public void onIceCandidatesRemoved(IceCandidate[] c) { }
            @Override public void onAddStream(MediaStream s) { }
            @Override public void onRemoveStream(MediaStream s) { }
            @Override public void onDataChannel(DataChannel d) { }
            @Override public void onRenegotiationNeeded() { }

            @Override
            public void onIceGatheringChange(PeerConnection.IceGatheringState s) {
                if (s == PeerConnection.IceGatheringState.COMPLETE) sendAnswer.run();
            }

            @Override
            public void onConnectionChange(PeerConnection.PeerConnectionState s) {
                if (s == PeerConnection.PeerConnectionState.FAILED || s == PeerConnection.PeerConnectionState.CLOSED) {
                    drop(id);
                } else if (s == PeerConnection.PeerConnectionState.DISCONNECTED) {
                    try {
                        io.execute(() -> {           // a short drop may recover by itself; a long one frees the slot
                            try { Thread.sleep(10000); } catch (InterruptedException ie) { return; }
                            PeerConnection p = peers.get(id);
                            if (p != null && p.connectionState() == PeerConnection.PeerConnectionState.DISCONNECTED) drop(id);
                        });
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
        if (pc == null) {
            postAnswer(id, null);
            return;
        }
        ref[0] = pc;
        peers.put(id, pc);
        if (offerSdp.contains("m=audio")) {                      // the viewer brings its microphone: play it on the speaker
            audioPeers.add(id);
            routeSpeaker(true);
        }
        final PeerConnection conn = pc;

        conn.setRemoteDescription(new Sdp() {
            @Override
            public void onSetSuccess() {
                try {
                    RtpSender sender = conn.addTrack(track, Collections.singletonList("cc"));
                    capBitrate(sender);
                } catch (Throwable e) {
                    postAnswer(id, null);
                    drop(id);
                    return;
                }
                conn.createAnswer(new Sdp() {
                    @Override
                    public void onCreateSuccess(SessionDescription answer) {
                        conn.setLocalDescription(new Sdp() {
                            @Override
                            public void onSetSuccess() {
                                // gathering (with the TURN relay) finishes in a second or two; do not wait forever
                                try {
                                    io.execute(() -> {
                                        try { Thread.sleep(6000); } catch (InterruptedException ie) { return; }
                                        sendAnswer.run();
                                    });
                                } catch (Throwable ignored) {
                                }
                            }

                            @Override
                            public void onSetFailure(String e) {
                                postAnswer(id, null);
                                drop(id);
                            }
                        }, answer);
                    }

                    @Override
                    public void onCreateFailure(String e) {
                        postAnswer(id, null);
                        drop(id);
                    }
                }, new MediaConstraints());
            }

            @Override
            public void onSetFailure(String e) {
                postAnswer(id, null);
                drop(id);
            }
        }, new SessionDescription(SessionDescription.Type.OFFER, offerSdp));
    }

    /** WebRTC adapts to the network by itself; this only keeps one viewer from eating the whole uplink. */
    private static void capBitrate(RtpSender sender) {
        try {
            RtpParameters p = sender.getParameters();
            for (RtpParameters.Encoding e : p.encodings) e.maxBitrateBps = 2500000;
            sender.setParameters(p);
        } catch (Throwable ignored) {
        }
    }
}
