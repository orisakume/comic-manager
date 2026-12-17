package com.panelshelf.reader;

import android.content.SharedPreferences;
import android.net.Uri;
import android.provider.DocumentsContract;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class ReadingData {
    private static final String[] PREFIXES = {"page:", "total:", "recent:", "marks:", "mode:", "finished:", "favorite:", "added:"};
    private final SharedPreferences prefs;

    ReadingData(SharedPreferences prefs) { this.prefs = prefs; }

    int page(String key) { return prefs.getInt("page:" + key, 0); }
    int total(String key) { return prefs.getInt("total:" + key, 0); }
    long recent(String key) { return prefs.getLong("recent:" + key, 0); }
    long added(String key) { return prefs.getLong("added:" + key, 0); }

    void recordAdded(List<LibraryStore.Comic> comics) {
        SharedPreferences.Editor edit = null;
        long now = System.currentTimeMillis();
        for (LibraryStore.Comic comic : comics) {
            String key = "added:" + LibraryStore.key(comic.uri());
            if (prefs.contains(key)) continue;
            if (edit == null) edit = prefs.edit();
            edit.putLong(key, now);
        }
        if (edit != null) edit.apply();
    }
    boolean finished(String key) { return prefs.getBoolean("finished:" + key, false); }
    boolean favorite(String key) { return prefs.getBoolean("favorite:" + key, false); }
    void toggleFavorite(String key) {
        prefs.edit().putBoolean("favorite:" + key, !favorite(key)).apply();
    }
    boolean rtl(String key) { return prefs.getBoolean("mode:" + key, prefs.getBoolean("defaultRtl", false)); }

    void progress(String key, int page, int count, boolean recordVisit, boolean completed) {
        SharedPreferences.Editor edit = prefs.edit().putInt("page:" + key, page).putInt("total:" + key, count);
        if (recordVisit) edit.putLong("recent:" + key, System.currentTimeMillis());
        if (completed) edit.putBoolean("finished:" + key, true);
        edit.apply();
    }

    List<Integer> bookmarks(String key) {
        List<Integer> pages = new ArrayList<>();
        try {
            JSONArray entries = new JSONArray(prefs.getString("marks:" + key, "[]"));
            for (int i = 0; i < entries.length(); i++) {
                int page = entries.optInt(i, -1);
                if (page >= 0) pages.add(page);
            }
        } catch (JSONException ignored) {}
        return pages;
    }

    boolean toggleBookmark(String key, int page) {
        List<Integer> pages = bookmarks(key);
        boolean added = !pages.remove(Integer.valueOf(page));
        if (added) pages.add(page);
        pages.sort(Integer::compare);
        prefs.edit().putString("marks:" + key, new JSONArray(pages).toString()).apply();
        return added;
    }

    JSONObject exportState() throws JSONException {
        JSONObject result = new JSONObject();
        for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
            if (prefix(entry.getKey()) != null) result.put(entry.getKey(), entry.getValue());
        }
        return result;
    }

    void importState(JSONObject saved) {
        SharedPreferences.Editor edit = prefs.edit();
        saved.keys().forEachRemaining(key -> put(edit, key, saved.opt(key)));
        edit.apply();
    }

    void reconnect(Uri oldFolder, Uri newFolder) {
        SharedPreferences.Editor edit = prefs.edit();
        for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
            String prefix = prefix(entry.getKey());
            if (prefix == null) continue;
            String oldKey = entry.getKey().substring(prefix.length());
            String newKey = remap(oldKey, oldFolder, newFolder);
            if (!oldKey.equals(newKey) && !prefs.contains(prefix + newKey)) {
                put(edit, prefix + newKey, entry.getValue());
            }
        }
        edit.apply();
    }

    static String remap(String key, Uri oldFolder, Uri newFolder) {
        String oldRoot = oldFolder.getAuthority() + ":" + DocumentsContract.getTreeDocumentId(oldFolder);
        String newRoot = newFolder.getAuthority() + ":" + DocumentsContract.getTreeDocumentId(newFolder);
        if (key.equals(oldRoot)) return newRoot;
        String prefix = oldRoot.endsWith(":") ? oldRoot : oldRoot + "/";
        if (!key.startsWith(prefix)) return key;
        return newRoot + (newRoot.endsWith(":") ? "" : "/") + key.substring(prefix.length());
    }

    private static String prefix(String key) {
        for (String prefix : PREFIXES) if (key.startsWith(prefix)) return prefix;
        return null;
    }

    private static void put(SharedPreferences.Editor edit, String key, Object value) {
        String prefix = prefix(key);
        if (prefix == null) return;
        switch (prefix) {
            case "page:", "total:" -> { if (value instanceof Number n && n.intValue() >= 0) edit.putInt(key, n.intValue()); }
            case "recent:", "added:" -> { if (value instanceof Number n && n.longValue() >= 0) edit.putLong(key, n.longValue()); }
            case "mode:", "finished:", "favorite:" -> { if (value instanceof Boolean enabled) edit.putBoolean(key, enabled); }
            case "marks:" -> { if (value instanceof String marks) edit.putString(key, marks); }
            default -> {}
        }
    }
}
