package com.panelshelf.reader;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.util.AtomicFile;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

final class LibraryStore {
    record PageFile(Uri uri, String name) {}
    record Comic(Uri uri, String name, String format, List<PageFile> images, String customTitle,
                 long size, long modified) {
        String title() {
            return customTitle == null ? originalTitle() : customTitle;
        }

        String originalTitle() {
            if (!images.isEmpty()) return name;
            int dot = name.lastIndexOf('.');
            return dot > 0 ? name.substring(0, dot) : name;
        }
    }

    static final class Library {
        final String id;
        String name;
        final Uri folder;
        final List<Uri> extra = new ArrayList<>();
        final List<Uri> extraFolders = new ArrayList<>();
        final Set<String> hidden = new HashSet<>();
        final List<String> order = new ArrayList<>();
        final LinkedHashMap<String, String> series = new LinkedHashMap<>();
        final LinkedHashMap<String, String> titles = new LinkedHashMap<>();
        float coverPosition;
        int listPosition;
        int listTop;

        Library(String id, String name, Uri folder) {
            this.id = id;
            this.name = name;
            this.folder = folder;
        }

        Library(String name, Uri folder) {
            this(UUID.randomUUID().toString(), name, folder);
        }
    }

    record Shelf(List<Comic> comics, boolean unavailable) {}
    private record Node(Uri uri, String id, String name, boolean directory) {}

    final List<Library> libraries = new ArrayList<>();
    final SharedPreferences prefs;
    private final AtomicFile index;
    private final ContentResolver resolver;

    LibraryStore(Context context) throws IOException, JSONException {
        index = new AtomicFile(new File(context.getFilesDir(), "libraries.json"));
        prefs = context.getSharedPreferences("reader", Context.MODE_PRIVATE);
        resolver = context.getContentResolver();
        if (!index.getBaseFile().exists()) return;
        libraries.addAll(decode(new JSONArray(new String(index.readFully(), StandardCharsets.UTF_8))));
    }

    static List<Library> decode(JSONArray records) throws JSONException {
        List<Library> decoded = new ArrayList<>();
        for (int i = 0; i < records.length(); i++) {
            JSONObject record = records.getJSONObject(i);
            Library library = new Library(record.getString("id"), record.getString("name"),
                    Uri.parse(record.getString("folder")));
            JSONArray extra = record.optJSONArray("extra");
            if (extra != null) {
                for (int j = 0; j < extra.length(); j++) library.extra.add(Uri.parse(extra.getString(j)));
            }
            JSONArray folders = record.optJSONArray("extraFolders");
            if (folders != null) for (int j = 0; j < folders.length(); j++) {
                Uri folder = Uri.parse(folders.getString(j));
                if (DocumentsContract.isTreeUri(folder)) library.extraFolders.add(folder);
            }
            JSONArray hidden = record.optJSONArray("hidden");
            if (hidden != null) {
                for (int j = 0; j < hidden.length(); j++) library.hidden.add(hidden.getString(j));
            }
            JSONArray order = record.optJSONArray("order");
            if (order != null) {
                for (int j = 0; j < order.length(); j++) library.order.add(order.getString(j));
            }
            JSONObject groups = record.optJSONObject("series");
            if (groups != null) groups.keys().forEachRemaining(key ->
                    library.series.put(key, groups.optString(key)));
            JSONObject titles = record.optJSONObject("titles");
            if (titles != null) titles.keys().forEachRemaining(key -> {
                String title = titles.optString(key).trim();
                if (!title.isEmpty()) library.titles.put(key, title);
            });
            if (!DocumentsContract.isTreeUri(library.folder)) throw new JSONException("Invalid library folder");
            decoded.add(library);
        }
        return decoded;
    }

    JSONArray encode() throws JSONException {
        JSONArray records = new JSONArray();
        for (Library library : libraries) {
            JSONArray extra = new JSONArray();
            for (Uri item : library.extra) extra.put(item.toString());
            JSONObject record = new JSONObject();
            record.put("id", library.id);
            record.put("name", library.name);
            record.put("folder", library.folder.toString());
            record.put("extra", extra);
            JSONArray folders = new JSONArray();
            for (Uri folder : library.extraFolders) folders.put(folder.toString());
            record.put("extraFolders", folders);
            record.put("hidden", new JSONArray(library.hidden));
            record.put("order", new JSONArray(library.order));
            record.put("series", new JSONObject(library.series));
            record.put("titles", new JSONObject(library.titles));
            records.put(record);
        }
        return records;
    }

    void save() throws IOException, JSONException {
        JSONArray records = encode();
        FileOutputStream out = index.startWrite();
        try {
            out.write(records.toString().getBytes(StandardCharsets.UTF_8));
            index.finishWrite(out);
        } catch (IOException error) {
            index.failWrite(out);
            throw error;
        }
    }

    Shelf scan(Library library) {
        Set<String> hidden = new HashSet<>(library.hidden);
        List<Uri> extra = new ArrayList<>(library.extra);
        LinkedHashMap<String, Comic> comics = new LinkedHashMap<>();
        boolean unavailable = false;
        List<Uri> folders = new ArrayList<>();
        folders.add(library.folder);
        folders.addAll(library.extraFolders);
        for (Uri tree : folders) {
            try {
                String id = DocumentsContract.getTreeDocumentId(tree);
                Uri root = DocumentsContract.buildDocumentUriUsingTree(tree, id);
                String name = displayName(root);
                ArrayDeque<Node> pending = new ArrayDeque<>();
                pending.add(new Node(root, id, name, true));
                Set<String> visited = new HashSet<>();
                while (!pending.isEmpty()) {
                    if (Thread.currentThread().isInterrupted()) return new Shelf(List.of(), false);
                    Node folder = pending.removeFirst();
                    if (!visited.add(folder.id)) continue;
                    List<PageFile> images = new ArrayList<>();
                    long imageSize = 0, imageModified = 0;
                    Uri childQuery = DocumentsContract.buildChildDocumentsUriUsingTree(tree, folder.id);
                    String[] columns = {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
                            Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED};
                    try (Cursor cursor = resolver.query(childQuery, columns, null, null, null)) {
                        if (cursor == null) throw new IOException("Folder is unavailable");
                        while (cursor.moveToNext()) {
                            String childId = cursor.getString(0);
                            String childName = cursor.getString(1);
                            if (childId == null || childName == null || childName.startsWith(".")) continue;
                            Uri child = DocumentsContract.buildDocumentUriUsingTree(tree, childId);
                            if (Document.MIME_TYPE_DIR.equals(cursor.getString(2))) {
                                pending.add(new Node(child, childId, childName, true));
                            } else if (isImage(childName)) {
                                images.add(new PageFile(child, childName));
                                imageSize += cursor.getLong(3);
                                imageModified = Math.max(imageModified, cursor.getLong(4));
                            } else {
                                addFile(comics, hidden, child, childName, cursor.getLong(3), cursor.getLong(4));
                            }
                        }
                    } catch (Exception error) {
                        unavailable = true;
                    }
                    if (!images.isEmpty() && !hidden.contains(key(folder.uri))) {
                        images.sort(Comparator.comparing(PageFile::name, LibraryStore::naturalCompare));
                        comics.putIfAbsent(key(folder.uri), new Comic(folder.uri, folder.name, "folder",
                                images, null, imageSize, imageModified));
                    }
                }
            } catch (Exception error) {
                unavailable = true;
            }
        }
        for (Uri uri : extra) {
            try (Cursor cursor = resolver.query(uri, new String[]{Document.COLUMN_DISPLAY_NAME,
                    Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED}, null, null, null)) {
                if (cursor == null || !cursor.moveToFirst()) throw new IOException("File is unavailable");
                addFile(comics, hidden, uri, cursor.getString(0), cursor.getLong(1), cursor.getLong(2));
            } catch (Exception error) {
                unavailable = true;
            }
        }
        List<Comic> result = new ArrayList<>(comics.values());
        result.sort(Comparator.comparing(Comic::title, LibraryStore::naturalCompare)
                .thenComparing(comic -> comic.uri().toString()));
        if (!library.order.isEmpty()) {
            java.util.Map<String, Integer> positions = new java.util.HashMap<>();
            for (int i = 0; i < library.order.size(); i++) positions.putIfAbsent(library.order.get(i), i);
            result.sort(Comparator.comparingInt(comic ->
                    positions.getOrDefault(key(comic.uri()), Integer.MAX_VALUE)));
        }
        result.replaceAll(comic -> {
            String title = library.titles.get(key(comic.uri()));
            return title == null ? comic : new Comic(comic.uri(), comic.name(), comic.format(), comic.images(),
                    title, comic.size(), comic.modified());
        });
        return new Shelf(result, unavailable);
    }

    String displayName(Uri uri) throws IOException {
        try (Cursor cursor = resolver.query(uri, new String[]{Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && cursor.getString(0) != null) {
                return cursor.getString(0);
            }
        }
        throw new IOException("File is unavailable");
    }

    private static void addFile(LinkedHashMap<String, Comic> comics, Set<String> hidden, Uri uri,
                                String name, long size, long modified) {
        if (name == null) return;
        String suffix = extension(name);
        if (supported(name) && !hidden.contains(key(uri))) {
            comics.putIfAbsent(key(uri), new Comic(uri, name, suffix, List.of(), null, size, modified));
        }
    }

    static boolean supported(String name) {
        return isImage(name) || switch (extension(name)) {
            case "cbz", "zip", "cbr", "rar", "cb7", "7z", "cbt", "tar", "tgz", "txz", "pdf", "epub" -> true;
            default -> name.toLowerCase(Locale.ROOT).endsWith(".tar.gz")
                    || name.toLowerCase(Locale.ROOT).endsWith(".tar.xz");
        };
    }

    static boolean isImage(String name) {
        return switch (extension(name)) {
            case "jpg", "jpeg", "png", "gif", "tif", "tiff", "bmp", "webp", "heif", "heic", "avif" -> true;
            default -> false;
        };
    }

    static String extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    static String key(Uri uri) {
        try {
            return uri.getAuthority() + ":" + DocumentsContract.getDocumentId(uri);
        } catch (IllegalArgumentException error) {
            return uri.toString();
        }
    }

    static int naturalCompare(String a, String b) {
        int x = 0, y = 0;
        while (x < a.length() && y < b.length()) {
            char left = a.charAt(x);
            char right = b.charAt(y);
            if (digit(left) && digit(right)) {
                int ex = x, ey = y;
                while (ex < a.length() && digit(a.charAt(ex))) ex++;
                while (ey < b.length() && digit(b.charAt(ey))) ey++;
                while (x + 1 < ex && a.charAt(x) == '0') x++;
                while (y + 1 < ey && b.charAt(y) == '0') y++;
                if (ex - x != ey - y) return Integer.compare(ex - x, ey - y);
                while (x < ex) {
                    int comparison = Character.compare(a.charAt(x++), b.charAt(y++));
                    if (comparison != 0) return comparison;
                }
            } else {
                int comparison = Character.compare(Character.toLowerCase(left), Character.toLowerCase(right));
                if (comparison != 0) return comparison;
                x++;
                y++;
            }
        }
        int remaining = Integer.compare(a.length() - x, b.length() - y);
        return remaining != 0 ? remaining : a.compareTo(b);
    }

    private static boolean digit(char value) {
        return value >= '0' && value <= '9';
    }
}
