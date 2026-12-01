package com.rasel.jsserver;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.webkit.MimeTypeMap;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * WhatsApp-style media: a file from Google Drive is downloaded once into a folder on the phone
 * (Movies/JSChat, Music/JSChat or Download/JSChat), then played / opened from there, offline.
 * The folder entry is the file: if it is deleted from the folder, the chat shows "download" again.
 */
final class LocalMedia {
    interface Progress { void on(String id, int pct, String state); }   // state: p (progress), ok, err

    private final Context ctx;
    private final SharedPreferences sp;
    private final ExecutorService pool = Executors.newFixedThreadPool(2);
    private final Map<String, AtomicBoolean> running = new ConcurrentHashMap<>();

    LocalMedia(Context c) {
        ctx = c.getApplicationContext();
        sp = ctx.getSharedPreferences("localmedia", Context.MODE_PRIVATE);
    }

    static boolean validId(String id) { return id != null && id.matches("[A-Za-z0-9_-]{10,120}"); }

    // ---- is it on the phone (and still in the folder)? ----------------------------------------------------
    boolean exists(String id) {
        if (!validId(id) || sp.getString("u_" + id, null) == null) return false;
        try (ParcelFileDescriptor p = open(id)) { return p != null && p.getStatSize() > 0; }
        catch (Exception e) { return false; }
    }

    ParcelFileDescriptor open(String id) throws FileNotFoundException {
        String u = sp.getString("u_" + id, null);
        if (u == null) throw new FileNotFoundException(id);
        if (u.startsWith("content:")) {
            ParcelFileDescriptor p = ctx.getContentResolver().openFileDescriptor(Uri.parse(u), "r");
            if (p == null) throw new FileNotFoundException(id);
            return p;
        }
        return ParcelFileDescriptor.open(new File(u), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    String mimeOf(String id) { return sp.getString("m_" + id, "application/octet-stream"); }

    boolean isRunning(String id) { return running.containsKey(id); }

    void cancel(String id) { AtomicBoolean f = running.get(id); if (f != null) f.set(true); }

    /** open with another app (documents, or a video in an external player) */
    boolean view(Context from, String id) {
        try {
            String u = sp.getString("u_" + id, null);
            if (u == null || !exists(id)) return false;
            Uri uri = u.startsWith("content:") ? Uri.parse(u) : null;
            if (uri == null) return false;                      // old phones: app-private copy, no external viewer
            Intent i = new Intent(Intent.ACTION_VIEW).setDataAndType(uri, mimeOf(id))
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            from.startActivity(i);
            return true;
        } catch (Exception e) { return false; }
    }

    // ---- download -------------------------------------------------------------------------------------------
    private static final String UA = "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36";
    private static final int PARTS = 4;                      // parallel connections (a single stream rarely fills the link)
    private static final long PIECE = 4L * 1024 * 1024;      // each connection takes the next 4 MB piece: fast links take more

    void download(final String id, final String url, final String name, final String kind, final long size, final Progress cb) {
        if (!validId(id) || running.containsKey(id)) return;
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        running.put(id, cancelled);
        pool.execute(() -> {
            boolean ok = false;
            try {
                ok = fetch(id, url, name, kind, size, cb, cancelled, true);               // fast way: parallel byte ranges
                if (!ok && !cancelled.get()) ok = fetch(id, url, name, kind, size, cb, cancelled, false);   // old way: one stream
            } finally {
                running.remove(id);
                cb.on(id, ok ? 100 : 0, ok ? "ok" : "err");
            }
        });
    }

    private HttpURLConnection conn(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(20000); c.setReadTimeout(30000); c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", UA);
        return c;
    }

    /** total size if the server answers byte ranges (206), else -1 */
    private long probe(String url) {
        HttpURLConnection c = null;
        try {
            c = conn(url); c.setRequestProperty("Range", "bytes=0-0");
            if (c.getResponseCode() != 206) return -1;
            String ct = c.getContentType();
            if (ct != null && ct.toLowerCase(Locale.ROOT).startsWith("text/html")) return -1;
            String cr = c.getHeaderField("Content-Range");            // bytes 0-0/12345
            int sl = cr == null ? -1 : cr.lastIndexOf('/');
            if (sl < 0) return -1;
            return Long.parseLong(cr.substring(sl + 1).trim());
        } catch (Exception e) { return -1; }
        finally { if (c != null) c.disconnect(); }
    }

    /** bytes [from, to] into the file at the same position; a broken connection continues where it stopped */
    private void getRange(String url, FileChannel ch, long from, long to, AtomicLong done, AtomicBoolean cancelled) throws IOException {
        long pos = from; int tries = 0;
        byte[] buf = new byte[256 * 1024];
        while (pos <= to) {
            HttpURLConnection c = null;
            final long before = pos;
            try {
                c = conn(url); c.setRequestProperty("Range", "bytes=" + pos + "-" + to);
                if (c.getResponseCode() != 206) throw new IOException("range " + c.getResponseCode());
                try (InputStream in = c.getInputStream()) {
                    int n;
                    while (pos <= to && (n = in.read(buf)) > 0) {
                        if (cancelled.get()) throw new IOException("cancelled");
                        int w = (int) Math.min(n, to - pos + 1);
                        ByteBuffer bb = ByteBuffer.wrap(buf, 0, w);
                        while (bb.hasRemaining()) { int k = ch.write(bb, pos); pos += k; }
                        done.addAndGet(w);
                    }
                }
                if (pos <= to) throw new IOException("early end");        // closed before the piece was complete: counted as a failure, no endless reconnect loop
            } catch (IOException e) {
                if (cancelled.get()) throw e;
                if (pos > before) tries = 0;                              // it moved forward: failure count starts again
                if (++tries > 8) throw e;
                try { Thread.sleep(Math.min(500L * tries, 4000L)); } catch (InterruptedException ie) { throw new IOException("interrupted"); }
            } finally {
                if (c != null) c.disconnect();
            }
        }
    }

    private boolean fetch(final String id, final String url, final String name, final String kind, final long size,
                          final Progress cb, final AtomicBoolean cancelled, final boolean parallel) {
        Uri item = null; File outFile = null; boolean ok = false;
        HttpURLConnection c = null;
        try {
            long total;
            if (parallel) {
                total = probe(url);
                if (total < 2 * PIECE) return false;                 // no ranges / small file: the one-stream way
            } else {
                c = conn(url);
                if (c.getResponseCode() != 200) throw new IOException("http " + c.getResponseCode());
                String ct = c.getContentType();
                if (ct != null && ct.toLowerCase(Locale.ROOT).startsWith("text/html")) throw new IOException("drive page");
                total = c.getContentLengthLong() > 0 ? c.getContentLengthLong() : size;
            }

            String safe = safeName(name);
            String mime = guessMime(safe, kind);
            OutputStream out = null; FileChannel ch = null; java.io.Closeable closeMe = null;
            if (Build.VERSION.SDK_INT >= 29) {
                ContentResolver r = ctx.getContentResolver();
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, safe);
                v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, folderFor(mime) + "/JSChat");
                v.put(MediaStore.MediaColumns.IS_PENDING, 1);
                item = r.insert(collectionFor(mime), v);
                if (item == null) throw new IOException("no folder");
                if (parallel) {
                    ParcelFileDescriptor pfd = r.openFileDescriptor(item, "rw");
                    if (pfd == null) throw new IOException("no stream");
                    FileOutputStream fos = new FileOutputStream(pfd.getFileDescriptor());
                    ch = fos.getChannel();
                    final ParcelFileDescriptor keep = pfd;
                    closeMe = () -> { try { fos.close(); } finally { keep.close(); } };
                } else out = r.openOutputStream(item);
            } else {
                File dir = ctx.getExternalFilesDir("JSChat");
                if (dir == null) dir = new File(ctx.getFilesDir(), "JSChat");
                dir.mkdirs();
                outFile = uniqueFile(dir, safe);
                if (parallel) {
                    RandomAccessFile raf = new RandomAccessFile(outFile, "rw");
                    ch = raf.getChannel(); closeMe = raf;
                } else out = new FileOutputStream(outFile);
            }

            long done = 0;
            if (parallel) {
                final AtomicLong got = new AtomicLong(0);
                final AtomicLong next = new AtomicLong(0);
                final long tot = total, pieces = (total + PIECE - 1) / PIECE;
                final FileChannel fch = ch; final String u = url;
                final AtomicBoolean failed = new AtomicBoolean(false);
                final ExecutorService ex = Executors.newFixedThreadPool(PARTS);
                java.util.List<Future<Void>> fs = new java.util.ArrayList<>();
                try {
                    for (int t = 0; t < PARTS; t++) fs.add(ex.submit((Callable<Void>) () -> {
                        long k;
                        try {
                            while (!failed.get() && (k = next.getAndIncrement()) < pieces) {
                                long a = k * PIECE, b = Math.min(a + PIECE, tot) - 1;
                                getRange(u, fch, a, b, got, cancelled);
                            }
                        } catch (IOException e) { failed.set(true); ex.shutdownNow(); throw e; }
                        return null;
                    }));
                    ex.shutdown();
                    long lastT = 0; int lastPct = -1;
                    while (!ex.awaitTermination(300, TimeUnit.MILLISECONDS)) {
                        if (cancelled.get()) throw new IOException("cancelled");
                        int pct = (int) Math.min(99, got.get() * 100 / tot);
                        long now = System.currentTimeMillis();
                        if (pct != lastPct && now - lastT > 300) { lastPct = pct; lastT = now; cb.on(id, pct, "p"); }
                    }
                    for (Future<Void> f : fs) f.get();                   // a failed piece fails the whole download
                    done = got.get();
                    if (done < tot) throw new IOException("short");
                    ch.force(false);
                } catch (Exception e) {
                    ex.shutdownNow();
                    throw e instanceof IOException ? (IOException) e : new IOException(e);
                } finally {
                    try { closeMe.close(); } catch (Exception ignored) { }
                }
            } else {
                if (out == null) throw new IOException("no stream");
                byte[] buf = new byte[256 * 1024];
                long lastT = 0; int lastPct = -1, n;
                try (InputStream in = c.getInputStream(); OutputStream o = out) {
                    while ((n = in.read(buf)) > 0) {
                        if (cancelled.get()) throw new IOException("cancelled");
                        o.write(buf, 0, n);
                        done += n;
                        long now = System.currentTimeMillis();
                        int pct = total > 0 ? (int) Math.min(99, done * 100 / total) : 0;
                        if (pct != lastPct && now - lastT > 300) { lastPct = pct; lastT = now; cb.on(id, pct, "p"); }
                    }
                }
            }
            if (done == 0) throw new IOException("empty");
            String stored;
            if (item != null) {
                ContentValues v2 = new ContentValues();
                v2.put(MediaStore.MediaColumns.IS_PENDING, 0);
                ctx.getContentResolver().update(item, v2, null, null);
                stored = item.toString();
            } else stored = outFile.getAbsolutePath();
            sp.edit().putString("u_" + id, stored).putString("m_" + id, mime).apply();
            ok = true;
        } catch (Exception e) {
            ok = false;
        } finally {
            if (c != null) c.disconnect();
            if (!ok) {
                try { if (item != null) ctx.getContentResolver().delete(item, null, null); } catch (Exception ignored) { }
                if (outFile != null) //noinspection ResultOfMethodCallIgnored
                    outFile.delete();
            }
        }
        return ok;
    }

    // ---- helpers --------------------------------------------------------------------------------------------
    private static String safeName(String n) {
        String s = n == null ? "file" : n.replaceAll("[\\\\/:*?\"<>|\\x00-\\x1f]", "_").trim();
        if (s.isEmpty()) s = "file";
        return s.length() > 100 ? s.substring(s.length() - 100) : s;
    }

    private static String guessMime(String name, String kind) {
        int dot = name.lastIndexOf('.');
        String ext = dot >= 0 ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
        String m = ext.isEmpty() ? null : MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        if (m != null) return m;
        if ("video".equals(kind)) return "video/mp4";
        if ("audio".equals(kind)) return "audio/mpeg";
        return "application/octet-stream";
    }

    private static String folderFor(String mime) {
        if (mime.startsWith("video/")) return "Movies";
        if (mime.startsWith("audio/")) return "Music";
        return "Download";
    }

    @android.annotation.TargetApi(29)
    private static Uri collectionFor(String mime) {
        if (mime.startsWith("video/")) return MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
        if (mime.startsWith("audio/")) return MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
        return MediaStore.Downloads.EXTERNAL_CONTENT_URI;
    }

    private static File uniqueFile(File dir, String name) {
        File f = new File(dir, name);
        int i = 1;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name, ext = dot > 0 ? name.substring(dot) : "";
        while (f.exists()) f = new File(dir, base + " (" + (i++) + ")" + ext);
        return f;
    }

    /** bytes [start, start+len) of an open file, for the in-app player (byte ranges, seeking) */
    static InputStream slice(ParcelFileDescriptor p, long start, long len) throws IOException {
        final ParcelFileDescriptor.AutoCloseInputStream in = new ParcelFileDescriptor.AutoCloseInputStream(p);
        if (start > 0) in.getChannel().position(start);
        return new java.io.FilterInputStream(in) {
            long left = len;
            @Override public int read() throws IOException {
                if (left <= 0) return -1;
                int b = super.read(); if (b >= 0) left--; return b;
            }
            @Override public int read(byte[] b, int off, int l) throws IOException {
                if (left <= 0) return -1;
                int n = super.read(b, off, (int) Math.min(l, left)); if (n > 0) left -= n; return n;
            }
        };
    }
}
