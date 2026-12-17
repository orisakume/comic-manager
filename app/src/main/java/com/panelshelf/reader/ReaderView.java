package com.panelshelf.reader;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Bundle;
import android.util.LruCache;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.OverScroller;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;

final class ReaderView extends View {
    interface Listener {
        void pageChanged(int page);
        void toggleControls();
    }

    private record Rendered(Bitmap bitmap, int requestedWidth) {}
    private final ComicSource source;
    private final ExecutorService worker;
    private final Listener listener;
    private final float density;
    private final float[] boundaries;
    private final OverScroller fling;
    private final ScaleGestureDetector pinch;
    private final GestureDetector gestures;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final RectF rect = new RectF();
    private static final int MIB = 1024 * 1024;
    private static final int PRELOAD_PAGES = 4;
    private final Set<Integer> failed = new HashSet<>();
    private final Set<Integer> failedDetails = new HashSet<>();
    private final LruCache<Integer, Rendered> cache = pageCache(56 * MIB);
    private final LruCache<Integer, Rendered> details = pageCache(24 * MIB);
    private boolean renderPosted;
    private final Runnable loadPages = () -> {
        renderPosted = false;
        scheduleRender();
    };
    private boolean forward = true;

    private static LruCache<Integer, Rendered> pageCache(int size) {
        return new LruCache<>(size) {
            @Override protected int sizeOf(Integer key, Rendered value) {
                return value.bitmap.getAllocationByteCount();
            }
        };
    }
    private float x;
    private float y;
    private float zoom = 1;
    private int current;
    private final int initialPage;
    private boolean rtl;
    private float downX, downY;
    private boolean scalingGesture;
    private boolean doubleTapZoom = true;
    private boolean rendering;
    private boolean released;

    ReaderView(Context context, ComicSource source, ExecutorService worker, int start,
               Bitmap firstPage, int firstPageWidth, Listener listener) {
        super(context);
        this.source = source;
        this.worker = worker;
        this.listener = listener;
        this.density = getResources().getDisplayMetrics().density;
        boundaries = new float[source.pages.size() + 1];
        initialPage = Math.min(source.pages.size() - 1, Math.max(0, start));
        current = initialPage;
        if (firstPage != null) cache.put(initialPage, new Rendered(firstPage, firstPageWidth));
        setFocusable(true);
        setClickable(true);
        setContentDescription("Comic pages");
        fling = new OverScroller(context);
        pinch = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScaleBegin(ScaleGestureDetector detector) {
                fling.forceFinished(true);
                scalingGesture = true;
                return true;
            }

            @Override public boolean onScale(ScaleGestureDetector detector) {
                zoomAt(zoom * detector.getScaleFactor(), detector.getFocusX(), detector.getFocusY());
                return true;
            }

            @Override public void onScaleEnd(ScaleGestureDetector detector) {
                requestPages();
            }
        });
        pinch.setQuickScaleEnabled(false);
        gestures = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent event) {
                fling.forceFinished(true);
                return true;
            }

            @Override public boolean onScroll(MotionEvent start, MotionEvent end, float dx, float dy) {
                if (!scalingGesture && (!rtl || zoom > 1.01f)) move(x + dx, y + dy);
                return true;
            }

            @Override public boolean onFling(MotionEvent start, MotionEvent end, float vx, float vy) {
                if (!rtl && !scalingGesture) {
                    fling.fling(Math.round(x), Math.round(y), (int) -vx, (int) -vy, 0,
                            (int) maxX(), 0, (int) maxY());
                    postInvalidateOnAnimation();
                }
                return true;
            }

            @Override public boolean onSingleTapConfirmed(MotionEvent event) {
                if (!scalingGesture) performClick();
                return true;
            }

            @Override public boolean onDoubleTap(MotionEvent event) {
                if (doubleTapZoom && !scalingGesture) zoomAt(zoom > 1.1f ? 1 : 2.25f, event.getX(), event.getY());
                return true;
            }
        });
    }

    int page() { return current; }

    void setRtl(boolean enabled) {
        if (rtl == enabled) return;
        rtl = enabled;
        if (getWidth() > 0) jumpTo(current);
    }

    void jumpTo(int page) {
        int target = Math.max(0, Math.min(source.pages.size() - 1, page));
        fling.forceFinished(true);
        forward = target >= current;
        zoom = 1;
        x = 0;
        y = rtl ? 0 : Math.min(maxY(), boundaries[target] * zoom);
        setPage(target);
        requestPages();
        invalidate();
    }

    private void setPage(int page) {
        if (page != current) {
            current = page;
            listener.pageChanged(current);
        }
    }
    void setDoubleTapZoom(boolean enabled) { doubleTapZoom = enabled; }

    @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        if (width == oldWidth && oldWidth > 0) {
            move(x, y);
            return;
        }
        int page = oldWidth > 0 ? pageAt(y / zoom) : initialPage;
        float fraction = oldWidth > 0
                ? (y / zoom - boundaries[page]) / (boundaries[page + 1] - boundaries[page])
                : 0;
        for (int i = 0; i < source.pages.size(); i++) {
            ComicSource.Page image = source.pages.get(i);
            boundaries[i + 1] = boundaries[i] + width * (image.height() / (float) image.width()) + 5 * density;
        }
        fling.forceFinished(true);
        if (rtl) {
            move(x, y);
        } else if (oldWidth == 0) {
            jumpTo(initialPage);
        } else {
            move(x, (boundaries[page] + fraction * (boundaries[page + 1] - boundaries[page])) * zoom);
        }
    }

    private float maxX() { return Math.max(0, getWidth() * (zoom - 1)); }

    private float maxY() {
        float content = rtl ? getHeight() : boundaries[boundaries.length - 1];
        return Math.max(0, content * zoom - getHeight());
    }

    private int pageAt(float point) {
        int low = 0, high = boundaries.length - 1;
        while (high - low > 1) {
            int mid = (low + high) / 2;
            if (boundaries[mid] <= point) low = mid;
            else high = mid;
        }
        return low;
    }

    private void zoomAt(float target, float focalX, float focalY) {
        float next = Math.max(1f, Math.min(5f, target));
        float ratio = next / zoom;
        zoom = next;
        move((x + focalX) * ratio - focalX, (y + focalY) * ratio - focalY);
    }

    private void move(float horizontal, float vertical) {
        x = Math.max(0, Math.min(maxX(), horizontal));
        float previousY = y;
        y = Math.max(0, Math.min(maxY(), vertical));
        if (Math.abs(y - previousY) > 1) forward = y > previousY;
        float probe = y <= 1 ? 0 : (y + getHeight() * .5f) / zoom;
        int page = pageAt(probe);
        if (y > 1 && y >= maxY() - 1) page = source.pages.size() - 1;
        if (!rtl) setPage(page);
        postInvalidateOnAnimation();
        requestPages();
    }

    @Override public void computeScroll() {
        if (fling.computeScrollOffset()) {
            move(fling.getCurrX(), fling.getCurrY());
            postInvalidateOnAnimation();
        }
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            scalingGesture = false;
            downX = event.getX();
            downY = event.getY();
        }
        if (event.getPointerCount() > 1 && !scalingGesture) {
            MotionEvent cancel = MotionEvent.obtain(event);
            cancel.setAction(MotionEvent.ACTION_CANCEL);
            gestures.onTouchEvent(cancel);
            cancel.recycle();
            scalingGesture = true;
        }
        pinch.onTouchEvent(event);
        if (!scalingGesture) gestures.onTouchEvent(event);
        if (rtl && !scalingGesture && zoom <= 1.01f && event.getActionMasked() == MotionEvent.ACTION_UP) {
            float delta = event.getX() - downX;
            if (Math.abs(delta) > 36 * density && Math.abs(delta) > Math.abs(event.getY() - downY)) {
                jumpTo(current + (delta > 0 ? 1 : -1));
            }
        }
        return true;
    }

    @Override public boolean performClick() {
        super.performClick();
        listener.toggleControls();
        return true;
    }

    @Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        info.setScrollable(true);
        info.setText("Page " + (current + 1) + " of " + source.pages.size());
        if (rtl ? current > 0 : y > 0) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD);
        if (rtl ? current + 1 < source.pages.size() : y < maxY()) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
    }

    @Override public boolean performAccessibilityAction(int action, Bundle arguments) {
        if (action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD ||
                action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) {
            int direction = action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD ? 1 : -1;
            if (rtl) jumpTo(current + direction);
            else move(x, y + getHeight() * .85f * direction);
            return true;
        }
        return super.performAccessibilityAction(action, arguments);
    }

    @Override protected void onDraw(Canvas canvas) {
        canvas.drawColor(0xff080b0d);
        if (released || getWidth() == 0) return;
        int first = firstVisiblePage();
        int last = lastVisiblePage();
        for (int i = first; i <= last; i++) {
            float top = boundaries[i] * zoom - y;
            float bottom = (boundaries[i + 1] - 5 * density) * zoom - y;
            if (rtl) {
                ComicSource.Page page = source.pages.get(i);
                float fit = Math.min(getWidth() / (float) page.width(), getHeight() / (float) page.height()) * zoom;
                float width = page.width() * fit;
                float height = page.height() * fit;
                float left = (getWidth() * zoom - width) / 2 - x;
                top = (getHeight() * zoom - height) / 2 - y;
                bottom = top + height;
                rect.set(left, top, left + width, bottom);
            } else {
                rect.set(-x, top, getWidth() * zoom - x, bottom);
            }
            Rendered base = cache.get(i);
            Rendered loaded = zoom >= 1.7f ? details.get(i) : null;
            if (loaded == null) loaded = base;
            if (loaded != null) {
                canvas.drawBitmap(loaded.bitmap, null, rect, paint);
            } else {
                paint.setColor(0xff13191c);
                canvas.drawRect(rect, paint);
                paint.setColor(0xffc3d0d3);
                paint.setTextSize(14 * density);
                paint.setTextAlign(Paint.Align.CENTER);
                if (failed.contains(i) && Math.min(getHeight(), bottom) - Math.max(0, top) > 30 * density) {
                    String label = "Could not read page " + (i + 1);
                    float baseline = (Math.max(0, top) + Math.min(getHeight(), bottom)) / 2;
                    canvas.drawText(label, getWidth() / 2f, baseline, paint);
                }
            }
        }
    }

    private int firstVisiblePage() { return rtl ? current : pageAt(y / zoom); }
    private int lastVisiblePage() { return rtl ? current : pageAt((y + getHeight()) / zoom); }

    private void requestPages() {
        if (!rendering && !renderPosted && !released) {
            renderPosted = true;
            postOnAnimation(loadPages);
        }
    }

    private void scheduleRender() {
        if (released || rendering || getWidth() <= 0 || getHeight() <= 0) return;
        int first = firstVisiblePage();
        int last = lastVisiblePage();
        int width = Math.min(getWidth(), 2600);

        for (int i = first; i <= last; i++) {
            if (queueBase(i, width)) return;
        }
        for (int distance = 1; distance <= PRELOAD_PAGES; distance++) {
            int ahead = last + distance;
            int behind = first - distance;
            if (queueBase(forward ? ahead : behind, width) ||
                    queueBase(forward ? behind : ahead, width)) return;
        }
        if (zoom < 1.7f || pinch.isInProgress() || !fling.isFinished()) return;
        int sharpWidth = Math.min(2600, width * 2);
        if (sharpWidth <= width) return;
        for (int i = first; i <= last; i++) {
            Rendered sharp = details.get(i);
            if ((sharp == null || sharp.requestedWidth < sharpWidth) &&
                    !failed.contains(i) && !failedDetails.contains(i)) {
                render(i, sharpWidth, true);
                return;
            }
        }
    }

    private boolean queueBase(int page, int width) {
        if (page < 0 || page >= source.pages.size() || failed.contains(page) || cache.get(page) != null) {
            return false;
        }
        render(page, width, false);
        return true;
    }

    private void render(int page, int width, boolean sharp) {
        rendering = true;
        worker.execute(() -> {
            Bitmap bitmap;
            try {
                bitmap = source.render(page, width, (sharp ? 8 : 4) * MIB);
                bitmap.prepareToDraw();
            } catch (Exception | OutOfMemoryError error) {
                bitmap = null;
            }
            Bitmap result = bitmap;
            post(() -> {
                if (released) return;
                rendering = false;
                if (result != null) {
                    (sharp ? details : cache).put(page, new Rendered(result, width));
                } else {
                    (sharp ? failedDetails : failed).add(page);
                }
                if (page >= firstVisiblePage() && page <= lastVisiblePage()) {
                    postInvalidateOnAnimation();
                }
                scheduleRender();
            });
        });
    }

    void release() {
        released = true;
        removeCallbacks(loadPages);
        cache.evictAll();
        details.evictAll();
        worker.execute(source::close);
    }
}
