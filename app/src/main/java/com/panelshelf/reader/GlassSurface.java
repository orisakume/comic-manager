package com.panelshelf.reader;

import android.graphics.*;
import android.graphics.drawable.Drawable;

final class GlassSurface extends Drawable {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF panel = new RectF();
    private final float radius;
    private final int top, bottom, highlight, edge;
    private Shader fill, rim;

    GlassSurface(float radius, int top, int bottom, int highlight, int edge) {
        this.radius = radius;
        this.top = top;
        this.bottom = bottom;
        this.highlight = highlight;
        this.edge = edge;
    }

    @Override protected void onBoundsChange(Rect bounds) {
        panel.set(bounds);
        fill = new LinearGradient(bounds.left, bounds.top, bounds.right, bounds.bottom,
                top, bottom, Shader.TileMode.CLAMP);
        rim = new LinearGradient(bounds.left, bounds.top, bounds.right, bounds.bottom,
                new int[]{highlight, edge, edge, highlight},
                new float[]{0f, .44f, .82f, 1f}, Shader.TileMode.CLAMP);
    }

    @Override public void draw(Canvas canvas) {
        if (panel.isEmpty()) return;
        paint.setStyle(Paint.Style.FILL);
        paint.setShader(fill);
        canvas.drawRoundRect(panel, radius, radius, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(Math.max(1f, radius / 22f));
        paint.setShader(rim);
        float inset = paint.getStrokeWidth() / 2;
        canvas.drawRoundRect(panel.left + inset, panel.top + inset, panel.right - inset,
                panel.bottom - inset, radius - inset, radius - inset, paint);
    }

    @Override public void getOutline(Outline outline) { outline.setRoundRect(getBounds(), radius); }
    @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); invalidateSelf(); }
    @Override public void setColorFilter(ColorFilter colorFilter) {
        paint.setColorFilter(colorFilter);
        invalidateSelf();
    }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }

    static Drawable backdrop(boolean dark) {
        return new Drawable() {
            private final Paint imagePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
            private Bitmap backdrop;

            @Override protected void onBoundsChange(Rect bounds) {
                if (bounds.isEmpty()) return;
                // The gradients are soft and static, so rasterize them once at a small size.
                float scale = Math.min(1f, 480f / Math.min(bounds.width(), bounds.height()));
                int width = Math.max(1, Math.round(bounds.width() * scale));
                int height = Math.max(1, Math.round(bounds.height() * scale));
                if (backdrop != null && backdrop.getWidth() == width && backdrop.getHeight() == height) return;
                backdrop = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                Canvas canvas = new Canvas(backdrop);
                Paint glow = new Paint();
                canvas.drawColor(dark ? 0xff0b101a : 0xffedf2fc);
                glow.setShader(new RadialGradient(width * .06f, height * .14f, width * .93f,
                        dark ? 0xff1b3769 : 0xffcfdef9, Color.TRANSPARENT, Shader.TileMode.CLAMP));
                canvas.drawRect(0, 0, width, height, glow);
                glow.setShader(new RadialGradient(width * .98f, height * .43f, width * .82f,
                        dark ? 0xff121f41 : 0xffe2ebfa, Color.TRANSPARENT, Shader.TileMode.CLAMP));
                canvas.drawRect(0, 0, width, height, glow);
                if (!dark) {
                    glow.setShader(new RadialGradient(width * .22f, height * .92f, width * .92f,
                            0xfff3dce6, Color.TRANSPARENT, Shader.TileMode.CLAMP));
                    canvas.drawRect(0, 0, width, height, glow);
                }
                backdrop.prepareToDraw();
            }

            @Override public void draw(Canvas canvas) {
                if (backdrop != null) canvas.drawBitmap(backdrop, null, getBounds(), imagePaint);
            }

            @Override public void setAlpha(int alpha) { imagePaint.setAlpha(alpha); invalidateSelf(); }
            @Override public void setColorFilter(ColorFilter filter) {
                imagePaint.setColorFilter(filter);
                invalidateSelf();
            }
            @Override public int getOpacity() { return PixelFormat.OPAQUE; }
        };
    }
}
