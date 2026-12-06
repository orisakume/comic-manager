package com.panelshelf.reader;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.ComposeShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.Bundle;
import android.util.LruCache;
import android.view.GestureDetector;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.OverScroller;

import java.util.ArrayList;
import java.util.Comparator;

final class CoverFlow extends View {
    interface Items {
        int count();
        String title(int index);
        Bitmap cover(int index);
        void positionChanged(float position);
        void open(int index);
    }

    private final Items items;
    private final int foreground;
    private final int background;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Matrix matrix = new Matrix();
    private final Matrix inverse = new Matrix();
    private final RectF rect = new RectF();
    private final RectF artwork = new RectF();
    private final Matrix reflectionMatrix = new Matrix();
    private final LruCache<Bitmap, Shader> reflections = new LruCache<>(10);
    private static final int[] PLACEHOLDER_COLORS = {
            0xff2b5670, 0xff664b84, 0xff397968, 0xff934c63, 0xff79694a
    };
    private static final Typeface PLACEHOLDER_TYPE = Typeface.create("sans-serif-condensed", Typeface.BOLD);
    private final RectF projected = new RectF();
    private final float[] touch = new float[2];
    private final ArrayList<Integer> slots = new ArrayList<>(7);
    private final GestureDetector gestures;
    private final OverScroller animation;
    private final float density;
    private float position;
    private int lastAnnounced = -1;
    private float downX, downY;
    private boolean horizontalDrag;

    CoverFlow(Context context, Items items, float initial, int foreground, int background) {
        super(context);
        this.items = items;
        this.foreground = foreground;
        this.background = background;
        this.density = getResources().getDisplayMetrics().density;
        position = Math.max(0, Math.min(initial, items.count() - 1));
        setFocusable(true);
        setClickable(true);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        animation = new OverScroller(context);
        gestures = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent event) {
                animation.forceFinished(true);
                return true;
            }

            @Override public boolean onScroll(MotionEvent start, MotionEvent end, float dx, float dy) {
                setPosition(clamp(position + dx / spacing()));
                return true;
            }

            @Override public boolean onFling(MotionEvent start, MotionEvent end, float vx, float vy) {
                animateTo(Math.round(position - vx / spacing() * .17f));
                return true;
            }

            @Override public boolean onSingleTapUp(MotionEvent event) {
                int index = hitCover(event.getX(), event.getY());
                if (index >= 0) {
                    setPosition(index);
                    performClick();
                }
                return true;
            }
        });
        updateDescription();
    }

    int selected() { return Math.round(position); }

    private float clamp(float value) {
        return Math.max(0, Math.min(value, items.count() - 1));
    }

    private float coverHeight() {
        return Math.min(getHeight() * .82f, Math.min(getWidth() * .86f, 460 * density));
    }

    private float coverWidth() { return coverHeight() * .70f; }

    private float spacing() { return Math.max(1, Math.min(getWidth() * .21f, coverWidth() * .75f)); }

    void jumpTo(int index) {
        animation.forceFinished(true);
        lastAnnounced = -1;
        setPosition(clamp(index));
        updateDescription();
    }

    void animateTo(int index) {
        int start = Math.round(position * 1000);
        int end = Math.round(clamp(index) * 1000);
        animation.startScroll(start, 0, end - start, 0, 310);
        postInvalidateOnAnimation();
    }

    private void setPosition(float value) {
        if (value != position) {
            position = value;
            items.positionChanged(value);
            updateDescription();
        }
        invalidate();
    }

    private void updateDescription() {
        int index = selected();
        if (index != lastAnnounced && items.count() > 0) {
            lastAnnounced = index;
            setContentDescription(items.title(index) + ", " + (index + 1) + " of " + items.count());
        }
    }

    @Override public void computeScroll() {
        if (animation.computeScrollOffset()) {
            setPosition(animation.getCurrX() / 1000f);
            postInvalidateOnAnimation();
        }
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            downX = event.getX();
            downY = event.getY();
            horizontalDrag = false;
            getParent().requestDisallowInterceptTouchEvent(true);
        } else if (action == MotionEvent.ACTION_MOVE && !horizontalDrag) {
            float horizontal = Math.abs(event.getX() - downX);
            float vertical = Math.abs(event.getY() - downY);
            if (horizontal > vertical && horizontal > 4 * density) {
                horizontalDrag = true;
            } else if (vertical >= horizontal && vertical > 4 * density) {
                getParent().requestDisallowInterceptTouchEvent(false);
                return true;
            }
        }
        gestures.onTouchEvent(event);
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            getParent().requestDisallowInterceptTouchEvent(false);
        }
        if ((event.getActionMasked() == MotionEvent.ACTION_UP ||
                event.getActionMasked() == MotionEvent.ACTION_CANCEL) && animation.isFinished()) {
            animateTo(selected());
        }
        return true;
    }

    @Override public boolean performClick() {
        super.performClick();
        if (items.count() == 0) return false;
        items.open(selected());
        return true;
    }

    @Override public boolean onKeyDown(int key, KeyEvent event) {
        if (key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_DPAD_RIGHT) {
            animateTo(selected() + (key == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 1));
            return true;
        }
        if (key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER) return performClick();
        return super.onKeyDown(key, event);
    }

    @Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        info.setScrollable(items.count() > 1);
        if (selected() > 0) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD);
        if (selected() < items.count() - 1) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
    }

    @Override public boolean performAccessibilityAction(int action, Bundle arguments) {
        if (action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD ||
                action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) {
            animateTo(selected() + (action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD ? -1 : 1));
            return true;
        }
        return super.performAccessibilityAction(action, arguments);
    }

    @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        reflections.evictAll();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float height = coverHeight(), width = coverWidth();
        if (height <= 1 || items.count() == 0) return;
        updateSlots();
        drawSlots(canvas, width, height, true);
        drawSlots(canvas, width, height, false);
    }

    private void drawSlots(Canvas canvas, float width, float height, boolean reflection) {
        for (int index : slots) {
            float distance = Math.abs(index - position);
            float opacity = Math.max(0, Math.min(1, (2.15f - distance) / .65f));
            int outer = canvas.save();
            transform(index, height);
            canvas.concat(matrix);
            drawCover(canvas, index, width, height, distance, opacity, reflection);
            canvas.restoreToCount(outer);
        }
    }

    private void updateSlots() {
        slots.clear();
        for (int i = Math.max(0, (int) Math.ceil(position - 2.15f));
                i <= Math.min(items.count() - 1, (int) Math.floor(position + 2.15f)); i++) {
            slots.add(i);
        }
        slots.sort(Comparator.comparingDouble((Integer index) -> Math.abs(index - position)).reversed());
    }

    private void transform(int index, float height) {
        float offset = index - position;
        float depth = Math.min(1, Math.abs(offset));
        float scaleY = 1f - .12f * depth;
        float scaleX = scaleY * (1f - .28f * depth);
        float center = getWidth() / 2f + offset * spacing();
        float base = (getHeight() + height * .85f) / 2f;
        matrix.setScale(scaleX, scaleY);
        matrix.postTranslate(center, base - height * scaleY / 2);

        float halfWidth = coverWidth() / 2;
        projected.set(-halfWidth, -height / 2, halfWidth, height / 2);
        matrix.mapRect(projected);
        float gutter = 12 * density;
        float adjustment = Math.max(gutter - projected.left,
                Math.min(0, getWidth() - gutter - projected.right));
        matrix.postTranslate(adjustment, 0);
    }
    private int hitCover(float x, float y) {
        float height = coverHeight(), width = coverWidth();
        updateSlots();
        for (int i = slots.size() - 1; i >= 0; i--) {
            int index = slots.get(i);
            if (Math.abs(index - position) > 1.9f) continue;
            transform(index, height);
            if (!matrix.invert(inverse)) continue;
            touch[0] = x;
            touch[1] = y;
            inverse.mapPoints(touch);
            if (Math.abs(touch[0]) <= width / 2 && Math.abs(touch[1]) <= height / 2) return index;
        }
        return -1;
    }

    private void drawCover(Canvas canvas, int index, float width, float height, float distance,
            float opacity, boolean reflection) {
        float left = -width / 2, top = -height / 2, right = width / 2, bottom = height / 2;
        Bitmap bitmap = items.cover(index);
        if (reflection) {
            if (bitmap != null) drawReflection(canvas, bitmap, width, height, opacity * (1 - .24f * Math.min(2, distance)));
            return;
        }
        rect.set(left, top, right, bottom);
        paint.setShader(null);
        if (bitmap != null) {
            paint.setColor(withOpacity(0xff182236, opacity));
            canvas.drawRect(rect, paint);
            float fit = Math.min(width / bitmap.getWidth(), height / bitmap.getHeight());
            float halfWidth = bitmap.getWidth() * fit / 2;
            float halfHeight = bitmap.getHeight() * fit / 2;
            artwork.set(-halfWidth, -halfHeight, halfWidth, halfHeight);
            paint.setColor(withOpacity(Color.WHITE, opacity));
            canvas.drawBitmap(bitmap, null, artwork, paint);
        } else {
            int tint = PLACEHOLDER_COLORS[index % PLACEHOLDER_COLORS.length];
            paint.setColor(withOpacity(Color.WHITE, opacity));
            paint.setShader(new LinearGradient(left, top, right, bottom, tint, 0xff17212d, Shader.TileMode.CLAMP));
            canvas.drawRect(rect, paint);
            paint.setShader(null);
            paint.setColor(withOpacity(0x44ffffff, opacity));
            paint.setStrokeWidth(width * .012f);
            for (int step = 0; step < 6; step++) {
                float inset = width * (.10f + .061f * step);
                canvas.drawLine(left + inset, top + height * .10f, right - width * .12f,
                        bottom - inset, paint);
            }
            paint.setColor(withOpacity(0xfff4f5ed, opacity));
            paint.setTypeface(PLACEHOLDER_TYPE);
            paint.setTextSize(width * .10f);
            String title = items.title(index);
            int count = paint.breakText(title, true, width * .78f, null);
            canvas.drawText(title, 0, count, left + width * .12f, bottom - height * .12f, paint);
        }
        if (distance > .02f) {
            int shade = (Math.min(156, Math.round(distance * 100)) << 24) | (background & 0x00ffffff);
            paint.setColor(withOpacity(shade, opacity));
            canvas.drawRect(rect, paint);
        }
        paint.setColor(withOpacity(0x39000000 | (foreground & 0x00ffffff), opacity));
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(density);
        canvas.drawRect(rect, paint);
        paint.setStyle(Paint.Style.FILL);
    }

    private void drawReflection(Canvas canvas, Bitmap bitmap, float width, float height, float opacity) {
        float fit = Math.min(width / bitmap.getWidth(), height / bitmap.getHeight());
        float halfWidth = bitmap.getWidth() * fit / 2;
        float halfHeight = bitmap.getHeight() * fit / 2;
        float top = height - halfHeight;
        float bottom = height * .65f;
        if (top >= bottom) return;
        Shader shader = reflections.get(bitmap);
        if (shader == null) {
            BitmapShader art = new BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            reflectionMatrix.setScale(fit, -fit);
            reflectionMatrix.postTranslate(-halfWidth, height + halfHeight);
            art.setLocalMatrix(reflectionMatrix);
            Shader fade = new LinearGradient(0, height / 2, 0, bottom, 0x38ffffff,
                    Color.TRANSPARENT, Shader.TileMode.CLAMP);
            shader = new ComposeShader(art, fade, PorterDuff.Mode.DST_IN);
            reflections.put(bitmap, shader);
        }
        paint.setColor(withOpacity(Color.WHITE, opacity));
        paint.setShader(shader);
        canvas.drawRect(-halfWidth, top, halfWidth, bottom, paint);
        paint.setShader(null);
    }

    private static int withOpacity(int color, float opacity) {
        return (color & 0x00ffffff) | (Math.round(Color.alpha(color) * opacity) << 24);
    }
}