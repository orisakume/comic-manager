package com.panelshelf.reader;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

final class ComicSource implements AutoCloseable {
    static { System.loadLibrary("panelshelf"); }

    private static native String[] unpack(String source, String destination, boolean coverOnly) throws IOException;
    private static native int tiffPages(String path);
    private static native long tiffSize(String path, int index);
    private static native boolean renderTiff(String path, int index, Bitmap target);

    record Page(File file, Uri uri, int width, int height, int index, String kind) {}
    private record ArchiveImage(String name, File file) {}
    private record EpubItem(String path, String type, String properties) {}
    private static final Pattern IMAGE_REFERENCE = Pattern.compile(
            "(?is)<(?:img|image)\\b[^>]*?\\s(?:src|(?:xlink:)?href)\\s*=\\s*(['\"])(.*?)\\1");

    private final Context context;
    private final File work;
    final List<Page> pages = new ArrayList<>();
    private PdfRenderer pdf;
    private ZipFile pageArchive;
    private final List<ZipEntry> archivedPages = new ArrayList<>();
    private long copiedBytes;
    private boolean closed;

    private ComicSource(Context context) throws IOException {
        this.context = context.getApplicationContext();
        work = Files.createTempDirectory(context.getCacheDir().toPath(), "comic-").toFile();
    }

    static ComicSource open(Context context, LibraryStore.Comic comic, boolean coverOnly) throws Exception {
        ComicSource book = new ComicSource(context);
        try {
            book.load(comic, coverOnly);
            if (book.pages.isEmpty()) throw new IOException("No readable image pages were found.");
            return book;
        } catch (Exception | OutOfMemoryError error) {
            book.close();
            throw error;
        }
    }

    private void load(LibraryStore.Comic comic, boolean coverOnly) throws Exception {
        if (!comic.images().isEmpty()) {
            for (LibraryStore.PageFile image : comic.images()) {
                checkInterrupted();
                bookImage(image.uri(), null, image.name(), coverOnly);
                if (coverOnly && !pages.isEmpty()) break;
            }
            return;
        }
        if (LibraryStore.isImage(comic.name())) {
            bookImage(comic.uri(), null, comic.name(), coverOnly);
            return;
        }
        boolean zip = !coverOnly && ("cbz".equals(comic.format()) || "zip".equals(comic.format()));
        if (zip && openZipDirectly(comic.uri())) return;
        File input = copy(comic.uri());
        if (zip && openZipPages(input)) return;
        if ("pdf".equals(comic.format())) {
            ParcelFileDescriptor descriptor = ParcelFileDescriptor.open(input, ParcelFileDescriptor.MODE_READ_ONLY);
            try {
                pdf = new PdfRenderer(descriptor);
            } catch (RuntimeException error) {
                descriptor.close();
                throw new IOException("This PDF could not be opened. It may be password protected.", error);
            }
            int count = coverOnly ? Math.min(1, pdf.getPageCount()) : pdf.getPageCount();
            for (int i = 0; i < count; i++) {
                checkInterrupted();
                try (PdfRenderer.Page page = pdf.openPage(i)) {
                    pages.add(new Page(null, null, page.getWidth(), page.getHeight(), i, "pdf"));
                }
            }
            return;
        }

        File output = new File(work, "pages");
        if (!output.mkdir()) throw new IOException("Could not prepare the page cache.");
        boolean epub = "epub".equals(comic.format());
        String[] names = unpack(input.getAbsolutePath(), output.getAbsolutePath(), coverOnly && !epub);
        List<ArchiveImage> images = new ArrayList<>();
        for (int i = 0; i < names.length; i++) {
            images.add(new ArchiveImage(names[i], new File(output, Integer.toString(i))));
        }
        images.sort(Comparator.comparing(ArchiveImage::name, LibraryStore::naturalCompare));
        if (epub) images = epubPages(input, images, coverOnly);
        for (ArchiveImage image : images) {
            checkInterrupted();
            bookImage(null, image.file(), image.name(), coverOnly);
            if (coverOnly && !pages.isEmpty()) break;
        }
        Files.deleteIfExists(input.toPath());
    }

    private boolean openZipDirectly(Uri uri) throws IOException {
        try (ParcelFileDescriptor descriptor = context.getContentResolver().openFileDescriptor(uri, "r")) {
            if (descriptor == null || descriptor.getStatSize() <= 0
                    || descriptor.getStatSize() > 4L * 1024 * 1024 * 1024) return false;
            return openZipPages(new File("/proc/self/fd/" + descriptor.getFd()));
        } catch (IOException error) {
            checkInterrupted();
            return false;
        }
    }

    private boolean openZipPages(File input) throws IOException {
        try (ZipFile zip = new ZipFile(input)) {
            List<? extends ZipEntry> images = zip.stream().filter(entry -> !entry.isDirectory()
                    && LibraryStore.isImage(entry.getName())).sorted(Comparator.comparing(
                    ZipEntry::getName, LibraryStore::naturalCompare)).collect(java.util.stream.Collectors.toList());
            if (images.isEmpty()) return false;
            List<Page> indexed = new ArrayList<>(images.size());
            long totalBytes = 0;
            for (ZipEntry entry : images) {
                checkInterrupted();
                long bytes = entry.getSize();
                if (bytes < 0 || bytes > 256L * 1024 * 1024) return false;
                totalBytes += bytes;
                if (totalBytes > 4L * 1024 * 1024 * 1024) return false;
                String extension = LibraryStore.extension(entry.getName());
                if ("tif".equals(extension) || "tiff".equals(extension)) return false;
                BitmapFactory.Options dimensions = new BitmapFactory.Options();
                dimensions.inJustDecodeBounds = true;
                try (InputStream stream = zip.getInputStream(entry)) {
                    BitmapFactory.decodeStream(stream, null, dimensions);
                }
                if (dimensions.outWidth <= 0 || dimensions.outHeight <= 0) return false;
                indexed.add(new Page(null, null, dimensions.outWidth, dimensions.outHeight, indexed.size(), "zip"));
            }
            pageArchive = new ZipFile(input);
            archivedPages.addAll(images);
            pages.addAll(indexed);
            return true;
        } catch (IOException | IllegalArgumentException error) {
            checkInterrupted();
            return false;
        }
    }

    private List<ArchiveImage> epubPages(File input, List<ArchiveImage> images, boolean coverOnly) throws Exception {
        Map<String, ArchiveImage> byPath = new HashMap<>();
        for (ArchiveImage image : images) byPath.put(image.name(), image);
        try (ZipFile zip = new ZipFile(input)) {
            ZipEntry container = zip.getEntry("META-INF/container.xml");
            if (container == null) throw new IOException("This EPUB has no package manifest.");
            String packagePath = null;
            try (InputStream stream = zip.getInputStream(container)) {
                XmlPullParser parser = parser(stream);
                for (int event = parser.next(); event != XmlPullParser.END_DOCUMENT; event = parser.next()) {
                    if (event == XmlPullParser.START_TAG && "rootfile".equals(parser.getName())) {
                        packagePath = parser.getAttributeValue(null, "full-path");
                        break;
                    }
                }
            }
            ZipEntry manifest = packagePath == null ? null : zip.getEntry(packagePath);
            if (manifest == null) throw new IOException("The EPUB package manifest is missing.");
            Map<String, EpubItem> items = new HashMap<>();
            List<String> spine = new ArrayList<>();
            String coverId = null;
            try (InputStream stream = zip.getInputStream(manifest)) {
                XmlPullParser parser = parser(stream);
                for (int event = parser.next(); event != XmlPullParser.END_DOCUMENT; event = parser.next()) {
                    if (event != XmlPullParser.START_TAG) continue;
                    switch (parser.getName()) {
                        case "item":
                            String properties = parser.getAttributeValue(null, "properties");
                            String path = resolveReference(packagePath, parser.getAttributeValue(null, "href"));
                            if (path != null) {
                                String id = parser.getAttributeValue(null, "id");
                                items.put(id, new EpubItem(path, parser.getAttributeValue(null, "media-type"),
                                        properties == null ? "" : properties));
                            }
                            break;
                        case "itemref":
                            spine.add(parser.getAttributeValue(null, "idref"));
                            break;
                        case "meta":
                            if ("cover".equals(parser.getAttributeValue(null, "name"))) {
                                coverId = parser.getAttributeValue(null, "content");
                            }
                            break;
                        default:
                            break;
                    }
                }
            }
            if (coverOnly) {
                for (EpubItem item : items.values()) {
                    if (List.of(item.properties().split("\\s+")).contains("cover-image") &&
                            byPath.containsKey(item.path())) return List.of(byPath.get(item.path()));
                }
                EpubItem cover = items.get(coverId);
                if (cover != null && byPath.containsKey(cover.path())) return List.of(byPath.get(cover.path()));
            }
            List<ArchiveImage> order = new ArrayList<>();
            for (String reference : spine) {
                checkInterrupted();
                EpubItem item = items.get(reference);
                if (item == null) continue;
                if (byPath.containsKey(item.path())) {
                    order.add(byPath.get(item.path()));
                    continue;
                }
                if (item.type() == null || !(item.type().contains("html") || item.type().contains("svg"))) continue;
                ZipEntry chapter = zip.getEntry(item.path());
                if (chapter == null) continue;
                try (InputStream stream = zip.getInputStream(chapter)) {
                    String markup = new String(readChapter(stream), StandardCharsets.UTF_8);
                    Matcher links = IMAGE_REFERENCE.matcher(markup);
                    while (links.find()) {
                        ArchiveImage image = byPath.get(resolveReference(item.path(), links.group(2)));
                        if (image != null) order.add(image);
                    }
                }
            }
            if (order.isEmpty()) throw new IOException("This EPUB has no image-based reading pages.");
            return order;
        }
    }

    private static byte[] readChapter(InputStream stream) throws IOException {
        java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int count;
        while ((count = stream.read(chunk)) != -1) {
            if (buffer.size() + count > 8 * 1024 * 1024) throw new IOException("An EPUB chapter is too large.");
            buffer.write(chunk, 0, count);
        }
        return buffer.toByteArray();
    }

    private static XmlPullParser parser(InputStream stream) throws Exception {
        XmlPullParser parser = Xml.newPullParser();
        parser.setInput(stream, null);
        return parser;
    }

    private static String resolveReference(String parent, String reference) {
        if (reference == null || reference.startsWith("/") || reference.contains(":")) return null;
        String relative = Uri.decode(reference.split("[?#]", 2)[0].replace("&amp;", "&"));
        if (relative.isEmpty()) return null;
        int slash = parent.lastIndexOf('/');
        try {
            return Paths.get(parent.substring(0, slash + 1) + relative).normalize().toString();
        } catch (IllegalArgumentException error) {
            return null;
        }
    }

    private File copy(Uri uri) throws IOException {
        File output = File.createTempFile("source-", ".bin", work);
        try (InputStream stream = context.getContentResolver().openInputStream(uri);
             FileOutputStream target = new FileOutputStream(output)) {
            if (stream == null) throw new IOException("The comic file is unavailable.");
            byte[] buffer = new byte[65536];
            int count;
            while ((count = stream.read(buffer)) != -1) {
                checkInterrupted();
                copiedBytes += count;
                if (copiedBytes > 4L * 1024 * 1024 * 1024) throw new IOException("The source exceeds the local cache limit.");
                target.write(buffer, 0, count);
            }
        }
        return output;
    }

    private void bookImage(Uri uri, File file, String name, boolean coverOnly) throws IOException {
        String kind = LibraryStore.extension(name);
        if ("tif".equals(kind) || "tiff".equals(kind)) {
            File local = file == null ? copy(uri) : file;
            String path = local.getAbsolutePath();
            int count = coverOnly ? Math.min(1, tiffPages(path)) : tiffPages(path);
            for (int i = 0; i < count; i++) {
                long size = tiffSize(path, i);
                int width = (int) (size >>> 32);
                int height = (int) size;
                if (width > 0 && height > 0) pages.add(new Page(local, null, width, height, i, "tiff"));
            }
            return;
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        try (InputStream stream = imageStream(file, uri)) {
            BitmapFactory.decodeStream(stream, null, options);
        }
        if (options.outWidth > 0 && options.outHeight > 0) {
            pages.add(new Page(file, uri, options.outWidth, options.outHeight, 0, kind));
        }
    }

    private InputStream imageStream(File file, Uri uri) throws IOException {
        InputStream stream = file == null ? context.getContentResolver().openInputStream(uri) : new FileInputStream(file);
        if (stream == null) throw new IOException("An image file is unavailable.");
        return stream;
    }

    Bitmap render(int position, int targetWidth) throws IOException {
        return render(position, targetWidth, 0);
    }

    synchronized Bitmap render(int position, int targetWidth, int maxBytes) throws IOException {
        if (closed) throw new IOException("The comic was closed.");
        Page page = pages.get(position);
        boolean isPdf = "pdf".equals(page.kind());
        float ratio = Math.min(isPdf ? 2800f / page.width() : 1f, Math.min(targetWidth / (float) page.width(),
                3600f / Math.max(page.width(), page.height())));
        if (maxBytes > 0) {
            double maxPixels = maxBytes / 4.0;
            ratio = Math.min(ratio, (float) Math.sqrt(maxPixels / ((double) page.width() * page.height())));
        }
        int width = Math.max(1, (int) (page.width() * ratio));
        int height = Math.max(1, (int) (page.height() * ratio));
        if (isPdf) {
            Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            bitmap.eraseColor(Color.WHITE);
            try (PdfRenderer.Page rendered = pdf.openPage(page.index())) {
                rendered.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                return bitmap;
            }
        }
        if ("tiff".equals(page.kind())) {
            Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            if (renderTiff(page.file().getAbsolutePath(), page.index(), bitmap)) return bitmap;
            bitmap.recycle();
            throw new IOException("Could not decode this TIFF page.");
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = 1;
        while (page.width() / (options.inSampleSize * 2L) >= width &&
                page.height() / (options.inSampleSize * 2L) >= height) {
            options.inSampleSize *= 2;
        }
        while (Math.max(page.width(), page.height()) / options.inSampleSize > 4800) options.inSampleSize *= 2;
        try (InputStream stream = "zip".equals(page.kind()) ? pageArchive.getInputStream(archivedPages.get(page.index()))
                : imageStream(page.file(), page.uri())) {
            Bitmap bitmap = BitmapFactory.decodeStream(stream, null, options);
            if (bitmap == null) throw new IOException("Could not decode this image page.");
            if (maxBytes > 0 && (bitmap.getWidth() > width || bitmap.getHeight() > height)) {
                Bitmap scaled = Bitmap.createScaledBitmap(bitmap, width, height, true);
                if (scaled != bitmap) bitmap.recycle();
                return scaled;
            }
            return bitmap;
        }
    }

    private static void checkInterrupted() throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new IOException("Opening cancelled.");
    }

    static void clear(File root) {
        File[] files = root.listFiles();
        if (files != null) for (File file : files) clear(file);
        root.delete();
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        if (pdf != null) pdf.close();
        if (pageArchive != null) {
            try { pageArchive.close(); } catch (IOException ignored) {}
        }
        clear(work);
    }
}
