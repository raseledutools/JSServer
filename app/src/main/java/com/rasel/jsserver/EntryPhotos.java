package com.rasel.jsserver;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;

/**
 * Every picture of somebody entering is also kept on the server phone itself (besides the CCTV group), in every mode:
 * Android/data/com.rasel.jsserver/files/entry_photos/entry_YYYYMMDD_HHMMSS.jpg. The newest KEEP pictures are kept.
 */
final class EntryPhotos {
    private static final int KEEP = 1000;

    private EntryPhotos() { }

    static synchronized void save(Context c, byte[] jpg) {
        if (jpg == null || jpg.length == 0) return;
        try {
            Context app = c.getApplicationContext();
            File dir = app.getExternalFilesDir("entry_photos");
            if (dir == null) dir = new File(app.getFilesDir(), "entry_photos");
            if (!dir.exists() && !dir.mkdirs()) return;
            String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            File f = new File(dir, "entry_" + stamp + ".jpg");
            for (int i = 1; f.exists() && i < 100; i++) f = new File(dir, "entry_" + stamp + "_" + i + ".jpg");
            try (FileOutputStream o = new FileOutputStream(f)) { o.write(jpg); }
            File[] all = dir.listFiles();
            if (all != null && all.length > KEEP) {
                Arrays.sort(all, (a, b) -> a.getName().compareTo(b.getName()));
                for (int i = 0; i < all.length - KEEP; i++) { try { all[i].delete(); } catch (Throwable ignored) { } }
            }
        } catch (Throwable ignored) {
        }
    }
}
