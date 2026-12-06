package com.panelshelf.reader;

import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.provider.DocumentsContract.Document;
import android.util.AtomicFile;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Comparator;

final class CoverCache {
    private static final long MAX_BYTES = 32L * 1024 * 1024;
    private static final int MAX_FILES = 160;
    private static final String[] METADATA = {Document.COLUMN_LAST_MODIFIED, Document.COLUMN_SIZE};

    private CoverCache() {}

    static Bitmap load(Context context, LibraryStore.Comic comic, int width) throws Exception {
        File target = cacheFile(context, comic, width);
        if (target != null) {
            Bitmap hit = BitmapFactory.decodeFile(target.getPath());
            if (hit != null) {
                target.setLastModified(System.currentTimeMillis());
                return hit;
            }
        }
        Bitmap bitmap;
        try (ComicSource source = ComicSource.open(context, comic, true)) {
            bitmap = source.render(0, width);
        }
        if (target != null) store(target, bitmap);
        return bitmap;
    }

    private static File cacheFile(Context context, LibraryStore.Comic comic, int width) {
        Uri source = comic.images().isEmpty() ? comic.uri() : comic.images().get(0).uri();
        try (Cursor cursor = context.getContentResolver().query(source, METADATA, null, null, null)) {
            if (cursor == null || !cursor.moveToFirst() || cursor.isNull(0) || cursor.isNull(1) ||
                    cursor.getLong(0) <= 0) return null;
            String stamp = source + "|" + cursor.getLong(0) + "|" + cursor.getLong(1) + "|" + width;
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(stamp.getBytes(StandardCharsets.UTF_8));
            String filename = android.util.Base64.encodeToString(hash, android.util.Base64.URL_SAFE |
                    android.util.Base64.NO_WRAP | android.util.Base64.NO_PADDING);
            return new File(new File(context.getCacheDir(), "covers"), filename + ".webp");
        } catch (Exception ignored) {
            return null;
        }
    }

    private static synchronized void store(File target, Bitmap bitmap) {
        AtomicFile entry = new AtomicFile(target);
        FileOutputStream output = null;
        try {
            output = entry.startWrite();
            if (bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, 86, output)) {
                entry.finishWrite(output);
                output = null;
                trim(target.getParentFile());
            }
        } catch (Exception ignored) {
            // The in-memory bitmap is still usable when the disk cache is unavailable.
        } finally {
            if (output != null) entry.failWrite(output);
        }
    }

    private static void trim(File directory) {
        File[] files = directory.listFiles((parent, name) -> name.endsWith(".webp"));
        if (files == null) return;
        long bytes = 0;
        for (File file : files) bytes += file.length();
        if (files.length <= MAX_FILES && bytes <= MAX_BYTES) return;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified));
        for (int i = 0; i < files.length && (files.length - i > MAX_FILES || bytes > MAX_BYTES); i++) {
            long length = files[i].length();
            if (files[i].delete()) bytes -= length;
        }
    }
}