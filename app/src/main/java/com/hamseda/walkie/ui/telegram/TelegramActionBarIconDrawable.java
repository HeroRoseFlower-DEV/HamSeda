/*
 * Small ActionBar glyphs used by HamSeda's native Telegram UI host.
 * These are app-owned controls, not copied Telegram assets.
 */
package com.hamseda.walkie.ui.telegram;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;

public final class TelegramActionBarIconDrawable extends Drawable {
    public static final int SEARCH = 1;
    public static final int MORE = 2;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int kind;
    private int color = 0xff212121;

    public TelegramActionBarIconDrawable(int kind) {
        this.kind = kind;
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(2.0f);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
    }

    public void setColor(int value) {
        color = value;
        invalidateSelf();
    }

    @Override
    public void draw(Canvas canvas) {
        Rect bounds = getBounds();
        float cx = bounds.exactCenterX();
        float cy = bounds.exactCenterY();
        float scale = Math.min(bounds.width(), bounds.height()) / 24.0f;
        canvas.save();
        canvas.translate(cx, cy);
        canvas.scale(scale, scale);
        paint.setColor(color);
        if (kind == SEARCH) {
            canvas.drawCircle(-2.0f, -2.0f, 6.2f, paint);
            canvas.drawLine(2.6f, 2.6f, 8.0f, 8.0f, paint);
        } else {
            paint.setStyle(Paint.Style.FILL);
            canvas.drawCircle(0.0f, -6.0f, 1.8f, paint);
            canvas.drawCircle(0.0f, 0.0f, 1.8f, paint);
            canvas.drawCircle(0.0f, 6.0f, 1.8f, paint);
            paint.setStyle(Paint.Style.STROKE);
        }
        canvas.restore();
    }

    @Override public void setAlpha(int alpha) {
        paint.setAlpha(alpha);
        invalidateSelf();
    }

    @Override public void setColorFilter(ColorFilter filter) {
        paint.setColorFilter(filter);
        invalidateSelf();
    }

    @Override public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}
