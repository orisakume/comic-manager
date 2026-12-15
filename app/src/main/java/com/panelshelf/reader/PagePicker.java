package com.panelshelf.reader;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;

final class PagePicker extends BaseAdapter {
    private final Context context;
    private final ComicSource source;
    private final ExecutorService worker;
    private final Set<Integer> marked;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final LruCache<Integer, Bitmap> thumbs = new LruCache<>(24);
    private final Set<Integer> pending = new HashSet<>();
    private final Set<Integer> failed = new HashSet<>();
    private boolean closed;

    PagePicker(Context context, ComicSource source, ExecutorService worker, List<Integer> marked) {
        this.context = context;
        this.source = source;
        this.worker = worker;
        this.marked = new HashSet<>(marked);
    }

    @Override public int getCount() { return source.pages.size(); }
    @Override public Integer getItem(int position) { return position; }
    @Override public long getItemId(int position) { return position; }

    @Override public View getView(int position, View recycled, ViewGroup parent) {
        Row row = recycled instanceof Row existing ? existing : new Row();
        row.title.setText("Page " + (position + 1) + (marked.contains(position) ? " · Bookmarked" : ""));
        Bitmap bitmap = thumbs.get(position);
        row.image.setImageBitmap(bitmap);
        if (bitmap == null && !closed && pending.size() < 4 && !failed.contains(position) && pending.add(position)) {
            worker.execute(() -> {
                Bitmap decoded = null;
                try { decoded = source.render(position, dp(70), 96 * 1024); }
                catch (Exception | OutOfMemoryError ignored) {}
                Bitmap result = decoded;
                main.post(() -> {
                    pending.remove(position);
                    if (closed) return;
                    if (result == null) failed.add(position);
                    else thumbs.put(position, result);
                    notifyDataSetChanged();
                });
            });
        }
        return row;
    }

    void close() { closed = true; thumbs.evictAll(); }

    private int dp(int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    private final class Row extends LinearLayout {
        final ImageView image;
        final TextView title;

        Row() {
            super(context);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(dp(16), dp(5), dp(16), dp(5));
            image = new ImageView(context);
            image.setScaleType(ImageView.ScaleType.FIT_CENTER);
            image.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            addView(image, new LayoutParams(dp(52), dp(68)));
            title = new TextView(context);
            title.setTextSize(15);
            title.setPadding(dp(14), 0, 0, 0);
            addView(title, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));
        }
    }
}