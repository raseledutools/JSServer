package com.rasel.jsserver;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** File handling for the installed servers (UI process only). */
final class ServerStore {
    private ServerStore() {}

    static File root(Context c) {
        File r = new File(c.getFilesDir(), "servers");
        r.mkdirs();
        return r;
    }

    static File dirOf(Context c, String name) {
        return new File(root(c), name);
    }

    static File logOf(Context c, String name) {
        return new File(new File(c.getFilesDir(), "logs"), name + ".log");
    }

    static List<String> list(Context c) {
        List<String> out = new ArrayList<>();
        File[] fs = root(c).listFiles();
        if (fs != null) {
            for (File f : fs) if (f.isDirectory()) out.add(f.getName());
        }
        java.util.Collections.sort(out);
        return out;
    }

    static String sanitize(String n) {
        String s = n.replaceAll("[^\\p{L}\\p{N}._-]", "_");
        while (s.startsWith(".")) s = s.substring(1);
        if (s.isEmpty()) s = "server";
        return s.length() > 60 ? s.substring(0, 60) : s;
    }

    /** Copies the bundled chat server on first launch. */
    static void ensureBundled(Context c) throws IOException {
        File dir = dirOf(c, "chat");
        dir.mkdirs();
        // refresh the bundled server on every app update (data files are untouched)
        for (String f : new String[]{"server.js", "tel.js", "webpush.js", "ui.html"}) refresh(c, "chat/" + f, new File(dir, f));
        // optional Google Drive config baked in at build time
        File dj = new File(dir, "drive.json");
        boolean hasToken = false;
        if (dj.exists()) {
            try (FileInputStream fi = new FileInputStream(dj)) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] b = new byte[4096];
                int n;
                while ((n = fi.read(b)) > 0) bo.write(b, 0, n);
                hasToken = bo.toString("UTF-8").contains("refresh_token");
            } catch (IOException ignore) { }
        }
        if (!hasToken) {
            try (InputStream in = c.getAssets().open("chat/drive.json")) {
                copy(in, dj);
            } catch (IOException ignore) { }
        }
    }

    private static void refresh(Context c, String asset, File out) throws IOException {
        byte[] fresh;
        try (InputStream in = c.getAssets().open(asset)) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            fresh = bo.toByteArray();
        }
        boolean same = false;
        if (out.exists() && out.length() == fresh.length) {
            byte[] cur = new byte[fresh.length];
            try (FileInputStream fi = new FileInputStream(out)) {
                int off = 0, r;
                while (off < cur.length && (r = fi.read(cur, off, cur.length - off)) > 0) off += r;
                same = off == cur.length && Arrays.equals(cur, fresh);
            }
        }
        if (!same) {
            try (FileOutputStream fo = new FileOutputStream(out)) { fo.write(fresh); }
        }
    }

    /** Imports a .js or .zip picked by the user. Returns the server name. */
    static String importUri(Context c, Uri uri) throws IOException {
        String display = queryName(c, uri);
        if (display == null) display = uri.getLastPathSegment();
        if (display == null) display = "server.js";
        String lower = display.toLowerCase();
        int dot = display.lastIndexOf('.');
        String base = sanitize(dot > 0 ? display.substring(0, dot) : display);

        if (lower.endsWith(".zip")) {
            File dir = dirOf(c, base);
            dir.mkdirs();
            File tmp = new File(root(c), ".tmp-" + System.nanoTime());
            tmp.mkdirs();
            try (InputStream in = c.getContentResolver().openInputStream(uri)) {
                unzip(in, tmp);
                File[] top = tmp.listFiles();
                File src = tmp;
                if (top != null && top.length == 1 && top[0].isDirectory()) src = top[0]; // flatten single root folder
                copyTree(src, dir);
            } finally {
                deleteTree(tmp);
            }
            return base;
        } else if (lower.endsWith(".js") || lower.endsWith(".mjs") || lower.endsWith(".cjs")) {
            File dir = dirOf(c, base);
            dir.mkdirs();
            try (InputStream in = c.getContentResolver().openInputStream(uri)) {
                copy(in, new File(dir, sanitize(display)));
            }
            return base;
        }
        throw new IOException("শুধু .js বা .zip ফাইল নেওয়া যায়");
    }

    /** Finds the script to run: package.json "main", then common names, then any .js. */
    static String findEntry(File dir) {
        try {
            File pj = new File(dir, "package.json");
            if (pj.exists()) {
                String main = new JSONObject(readAll(pj)).optString("main", "");
                if (!main.isEmpty() && new File(dir, main).isFile()) return main;
            }
        } catch (Exception ignored) {
        }
        for (String n : new String[]{"server.js", "index.js", "main.js", "app.js"}) {
            if (new File(dir, n).isFile()) return n;
        }
        File[] js = dir.listFiles(f -> f.isFile() && f.getName().endsWith(".js"));
        if (js != null && js.length > 0) {
            Arrays.sort(js);
            return js[0].getName();
        }
        return null;
    }

    static String tail(File f, int maxChars) {
        try {
            String s = readAll(f);
            return s.length() > maxChars ? "…" + s.substring(s.length() - maxChars) : s;
        } catch (IOException e) {
            return "";
        }
    }

    // ---------------------------------------------------------------- helpers

    private static String queryName(Context c, Uri uri) {
        try (Cursor cur = c.getContentResolver().query(uri, null, null, null, null)) {
            if (cur != null && cur.moveToFirst()) {
                int i = cur.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (i >= 0) return cur.getString(i);
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static void unzip(InputStream in, File dest) throws IOException {
        String destPath = dest.getCanonicalPath() + File.separator;
        try (ZipInputStream zin = new ZipInputStream(in)) {
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                File out = new File(dest, e.getName());
                if (!out.getCanonicalPath().startsWith(destPath)) {
                    throw new IOException("zip এর ভেতরে নিরাপদ নয় এমন পথ আছে");
                }
                if (e.isDirectory()) {
                    out.mkdirs();
                } else {
                    out.getParentFile().mkdirs();
                    try (OutputStream os = new FileOutputStream(out)) {
                        byte[] buf = new byte[16384];
                        int n;
                        while ((n = zin.read(buf)) > 0) os.write(buf, 0, n);
                    }
                }
            }
        }
    }

    private static void copy(InputStream in, File dest) throws IOException {
        if (in == null) throw new IOException("ফাইল পড়া যায়নি");
        try (OutputStream os = new FileOutputStream(dest)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        }
    }

    private static void copyTree(File src, File dst) throws IOException {
        File[] fs = src.listFiles();
        if (fs == null) return;
        dst.mkdirs();
        for (File f : fs) {
            File t = new File(dst, f.getName());
            if (f.isDirectory()) {
                copyTree(f, t);
            } else {
                try (InputStream in = new FileInputStream(f)) {
                    copy(in, t);
                }
            }
        }
    }

    static void deleteTree(File f) {
        File[] fs = f.listFiles();
        if (fs != null) for (File c : fs) deleteTree(c);
        f.delete();
    }

    private static String readAll(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toString("UTF-8");
        }
    }
}
