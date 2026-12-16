/*
 * Adapted from Telegram for Android's BackDrawable.
 * Original: TMessagesProj/src/main/java/org/telegram/ui/ActionBar/BackDrawable.java
 * Upstream revision: 4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7
 * Copyright Nikolai Kudashov, 2013-2018.
 *
 * The original file is licensed under GNU GPL v. 2 or later.
 * Adaptation: AndroidUtilities.dp/lerp are replaced with a Context density;
 * the drawable is namespaced for HamSeda and keeps only arrow/close animation.
 * Distributed under GNU GPL-3.0-only; see the repository LICENSE.
 */
package com.hamseda.walkie.ui.telegram;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;
import android.os.SystemClock;
import android.view.animation.DecelerateInterpolator;

public final class TelegramBackDrawable extends Drawable {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final DecelerateInterpolator interpolator = new DecelerateInterpolator();
    private final float density;
    private final boolean alwaysClose;

    private long lastFrameTime;
    private float finalRotation;
    private float currentRotation;
    private int currentAnimationTime;
    private float animationTime = 300f;
    private boolean reverseAngle;
    private int color = Color.BLACK;
    private int rotatedColor = 0xff757575;
    private int arrowRotation;

    public TelegramBackDrawable(Context context, boolean close) {
        density = context.getResources().getDisplayMetrics().density;
        alwaysClose = close;
        paint.setStrokeWidth(dp(2f));
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStyle(Paint.Style.STROKE);
    }

    private float dp(float value) {
        return value * density;
    }

    private static float lerp(float from, float to, float progress) {
        return from + (to - from) * progress;
    }

    private static int blend(int from, int to, float amount) {
        float t = Math.max(0f, Math.min(1f, amount));
        int a = Math.round(Color.alpha(from) + (Color.alpha(to) - Color.alpha(from)) * t);
        int r = Math.round(Color.red(from) + (Color.red(to) - Color.red(from)) * t);
        int g = Math.round(Color.green(from) + (Color.green(to) - Color.green(from)) * t);
        int b = Math.round(Color.blue(from) + (Color.blue(to) - Color.blue(from)) * t);
        return Color.argb(a, r, g, b);
    }

    public void setColor(int value) {
        color = value;
        invalidateSelf();
    }

    public void setRotatedColor(int value) {
        rotatedColor = value;
        invalidateSelf();
    }

    public void setArrowRotation(int degrees) {
        arrowRotation = degrees;
        invalidateSelf();
    }

    public void setAnimationTime(float value) {
        animationTime = Math.max(1f, value);
    }

    public void setRotation(float rotation, boolean animated) {
        float target = Math.max(0f, Math.min(1f, rotation));
        if (currentRotation >= 1f) {
            reverseAngle = true;
        } else if (currentRotation <= 0f) {
            reverseAngle = false;
        }
        if (animated) {
            currentAnimationTime = currentRotation < target
                ? (int) (currentRotation * animationTime)
                : (int) ((1f - currentRotation) * animationTime);
            lastFrameTime = SystemClock.uptimeMillis();
            finalRotation = target;
        } else {
            finalRotation = target;
            currentRotation = target;
            lastFrameTime = 0L;
        }
        invalidateSelf();
    }

    @Override
    public void draw(Canvas canvas) {
        if (currentRotation != finalRotation) {
            if (lastFrameTime != 0L) {
                long delta = SystemClock.uptimeMillis() - lastFrameTime;
                currentAnimationTime += (int) Math.min(delta, 48L);
                if (currentAnimationTime >= animationTime) {
                    currentRotation = finalRotation;
                } else if (currentRotation < finalRotation) {
                    currentRotation = interpolator.getInterpolation(currentAnimationTime / animationTime) * finalRotation;
                } else {
                    currentRotation = 1f - interpolator.getInterpolation(currentAnimationTime / animationTime);
                }
            }
            lastFrameTime = SystemClock.uptimeMillis();
            if (currentRotation != finalRotation) invalidateSelf();
        }

        paint.setColor(blend(color, rotatedColor, currentRotation));
        canvas.save();
        canvas.translate(getIntrinsicWidth() / 2f, getIntrinsicHeight() / 2f);
        if (arrowRotation != 0) canvas.rotate(arrowRotation);
        canvas.translate(-dp(0.66f), 0f);
        float rotation = currentRotation;
        if (!alwaysClose) {
            canvas.rotate(currentRotation * (reverseAngle ? -225f : 135f));
        } else {
            canvas.rotate(135f + currentRotation * (reverseAngle ? -180f : 180f));
            rotation = 1f;
        }
        canvas.drawLine(
            dp(lerp(-6.75f, -8f, rotation)),
            0f,
            dp(8f) - (paint.getStrokeWidth() / 2f) * (1f - rotation),
            0f,
            paint
        );
        float startYDiff = dp(-0.25f);
        float endYDiff = dp(lerp(7f, 8f, rotation)) - (paint.getStrokeWidth() / 4f) * (1f - rotation);
        float startXDiff = dp(lerp(-7.25f, 0f, rotation));
        canvas.drawLine(startXDiff, -startYDiff, 0f, -endYDiff, paint);
        canvas.drawLine(startXDiff, startYDiff, 0f, endYDiff, paint);
        canvas.restore();
    }

    @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); invalidateSelf(); }
    @Override public void setColorFilter(ColorFilter filter) { paint.setColorFilter(filter); invalidateSelf(); }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    @Override public int getIntrinsicWidth() { return Math.round(dp(24f)); }
    @Override public int getIntrinsicHeight() { return Math.round(dp(24f)); }
}
