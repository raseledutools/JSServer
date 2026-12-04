package com.rasel.jsserver;

import java.nio.ByteBuffer;

/**
 * Cheap motion detection on the camera phone. The picture's brightness (Y plane) is reduced to a 32 x 24 grid of averages and compared
 * with the previous grid. A slow overall brightness change (clouds, auto exposure, the torch) is removed first, so only real
 * movement in some part of the picture counts. Sampling is limited to ~8 grids per second: practically no CPU or battery use.
 */
final class MotionDetector {
    interface Listener { void onMotion(); }

    private static final int GW = 32, GH = 24, CELLS = GW * GH;
    private static final long STEP_MS = 120;

    private final Listener listener;
    private final int[] prev = new int[CELLS], cur = new int[CELLS];
    private boolean havePrev = false;
    private long lastGrid = 0, mutedUntil = 0;
    private int hits = 0;
    private volatile int cellDiff = 14, minCells = 14;          // sensitivity (see setSensitivity)
    private volatile boolean enabled = false;                 // off until the owner's settings arrive
    private volatile int mean = 128;                          // brightness of the last grid 0..255: the camera service reads it to know it is dark

    MotionDetector(Listener l) { this.listener = l; }

    /** "low" = only big movement, "mid", "high" = even small movement. */
    void setSensitivity(String s) {
        if ("high".equals(s)) { cellDiff = 8; minCells = 6; }
        else if ("low".equals(s)) { cellDiff = 22; minCells = 40; }
        else { cellDiff = 14; minCells = 14; }
    }

    /** Brightness (0..255) of the last picture that was looked at. */
    int meanLuma() { return mean; }

    void setEnabled(boolean on) {
        if (enabled && !on) reset();
        enabled = on;
    }

    /** Ignore pictures for a while (light switched on / off, camera restarted) and forget the old picture. */
    synchronized void mute(long ms) {
        mutedUntil = System.currentTimeMillis() + ms;
        havePrev = false;
        hits = 0;
    }

    synchronized void reset() {
        havePrev = false;
        hits = 0;
    }

    private volatile long lastActivity = 0;
    /** Milliseconds since the picture last changed noticeably (a quiet room = a big number). */
    long sinceActivityMs() { return System.currentTimeMillis() - lastActivity; }

    /** True when it is time to look at the next picture (so the caller can skip the work for the other frames). */
    boolean wantFrame() {
        if (!enabled) return false;
        long now = System.currentTimeMillis();
        return now >= mutedUntil && now - lastGrid >= STEP_MS;
    }

    /** y = luma plane (position 0 = first pixel), rowStride bytes per row, pixelStride bytes between pixels (1 for Y planes). */
    void feed(ByteBuffer y, int rowStride, int pixelStride, int w, int h) {
        if (!enabled || w < GW || h < GH) return;
        long now = System.currentTimeMillis();
        boolean fire = false;
        synchronized (this) {
            if (now < mutedUntil || now - lastGrid < STEP_MS) return;
            lastGrid = now;
            int cw = w / GW, ch = h / GH;
            if (cw < 1 || ch < 1) return;
            int sx = Math.max(1, cw / 4), sy = Math.max(1, ch / 4);      // a few samples per cell are enough
            long total = 0;
            try {
                for (int gy = 0; gy < GH; gy++) {
                    for (int gx = 0; gx < GW; gx++) {
                        int sum = 0, n = 0;
                        int y0 = gy * ch, x0 = gx * cw;
                        for (int yy = y0; yy < y0 + ch; yy += sy) {
                            int row = yy * rowStride;
                            for (int xx = x0; xx < x0 + cw; xx += sx) {
                                sum += y.get(row + xx * pixelStride) & 0xff;
                                n++;
                            }
                        }
                        int v = n > 0 ? sum / n : 0;
                        cur[gy * GW + gx] = v;
                        total += v;
                    }
                }
            } catch (Throwable e) {                                      // a buffer that is smaller than it claims: skip this picture
                return;
            }
            int mean = (int) (total / CELLS);
            this.mean = mean;
            if (!havePrev) {
                System.arraycopy(cur, 0, prev, 0, CELLS);
                prevMean = mean;
                havePrev = true;
                return;
            }
            int shift = mean - prevMean;                                  // whole-picture brightness change: not movement
            // in the dark the picture is weak (small differences): look for smaller changes, the 8x8 averaging keeps the noise down
            int changed = 0, dl = mean < 60 ? Math.max(4, cellDiff * Math.max(35, mean + 10) / 100) : cellDiff;
            for (int i = 0; i < CELLS; i++) {
                int d = cur[i] - prev[i] - shift;
                if (d < 0) d = -d;
                if (d >= dl) changed++;
            }
            System.arraycopy(cur, 0, prev, 0, CELLS);
            prevMean = mean;
            // a flash of the whole picture (changed almost everywhere) is a light / exposure jump, not a person
            boolean motion = changed >= minCells && changed < CELLS * 0.85;
            boolean strong = motion && changed >= minCells * 2;          // big movement: no need to wait for a second picture
            if (changed >= Math.max(3, minCells / 3)) lastActivity = System.currentTimeMillis();   // even a weak change: something is going on
            hits = motion ? hits + 1 : 0;
            if (hits >= 2 || strong) {                                    // two pictures in a row (or one clearly big change): ignores a single flicker
                hits = 0;
                fire = true;
            }
        }
        if (fire) {
            try { listener.onMotion(); } catch (Throwable ignored) { }
        }
    }

    private int prevMean = 0;
}
