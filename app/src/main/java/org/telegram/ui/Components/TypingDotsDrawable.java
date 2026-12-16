/*
 * This is the source code of Telegram for Android v. 5.x.x.
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 *
 * Copyright Nikolai Kudashov, 2013-2018.
 *
 * HamSeda adaptation (2026-12-16):
 * - Preserved Telegram's three-dot scale animation, stagger, easing and geometry.
 * - Replaced Telegram account/NotificationCenter animation locks with the
 *   Drawable callback scheduler in StatusDrawable.
 * - Replaced AndroidUtilities density access with the narrow local density shim.
 * - The drawing instance is always self-contained and receives its tint from
 *   the HamSeda action-bar host; it has no Telegram Theme dependency.
 */

package org.telegram.ui.Components;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.view.animation.DecelerateInterpolator;

import com.hamseda.walkie.telegrambridge.TelegramUiAndroidUtilities;

public class TypingDotsDrawable extends StatusDrawable {
    private final float[] scales = new float[] {1.33f, 1.33f, 1.33f};
    private final float[] startTimes = new float[] {0, 150, 300};
    private final float[] elapsedTimes = new float[] {0, 0, 0};
    private final DecelerateInterpolator decelerateInterpolator = new DecelerateInterpolator();
    private final Paint currentPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private long lastUpdateTime;
    private boolean started;
    private boolean isChat;
    private float density = 1f;

    public TypingDotsDrawable(boolean createPaint) {
        density = TelegramUiAndroidUtilities.density();
        currentPaint.setStyle(Paint.Style.FILL);
    }

    public void setIgnoreAnimationLocks() {
        // Telegram used this to bypass its global animation lock. HamSeda has
        // no such global lock, so the local Drawable scheduler always advances.
    }

    @Override
    public void setColor(int color) {
        currentPaint.setColor(color);
        invalidateSelf();
    }

    @Override
    public void setIsChat(boolean value) {
        isChat = value;
        invalidateSelf();
    }

    private void update() {
        long newTime = System.currentTimeMillis();
        long dt = newTime - lastUpdateTime;
        lastUpdateTime = newTime;
        if (dt > 50) {
            dt = 50;
        }

        for (int a = 0; a < 3; a++) {
            elapsedTimes[a] += dt;
            float timeSinceStart = elapsedTimes[a] - startTimes[a];
            if (timeSinceStart > 0) {
                if (timeSinceStart <= 320) {
                    float diff = decelerateInterpolator.getInterpolation(timeSinceStart / 320.0f);
                    scales[a] = 1.33f + diff;
                } else if (timeSinceStart <= 640) {
                    float diff = decelerateInterpolator.getInterpolation((timeSinceStart - 320.0f) / 320.0f);
                    scales[a] = 1.33f + (1 - diff);
                } else if (timeSinceStart >= 800) {
                    elapsedTimes[a] = 0;
                    startTimes[a] = 0;
                    scales[a] = 1.33f;
                } else {
                    scales[a] = 1.33f;
                }
            } else {
                scales[a] = 1.33f;
            }
        }

        invalidateLimited();
    }

    @Override
    public void start() {
        if (started) {
            return;
        }
        lastUpdateTime = System.currentTimeMillis();
        started = true;
        invalidateSelf();
    }

    @Override
    public void stop() {
        started = false;
        stopLimitedInvalidation();
        for (int a = 0; a < 3; a++) {
            elapsedTimes[a] = 0;
            scales[a] = 1.33f;
        }
        startTimes[0] = 0;
        startTimes[1] = 150;
        startTimes[2] = 300;
        invalidateSelf();
    }

    @Override
    public void draw(Canvas canvas) {
        if (getBounds().isEmpty()) {
            return;
        }
        int x = getBounds().left;
        int y = (isChat
                ? TelegramUiAndroidUtilities.dp(8.5f)
                : TelegramUiAndroidUtilities.dp(9.3f)) + getBounds().top;

        canvas.drawCircle(x + TelegramUiAndroidUtilities.dp(3), y, scales[0] * density, currentPaint);
        canvas.drawCircle(x + TelegramUiAndroidUtilities.dp(9), y, scales[1] * density, currentPaint);
        canvas.drawCircle(x + TelegramUiAndroidUtilities.dp(15), y, scales[2] * density, currentPaint);

        if (started) {
            update();
        }
    }

    public boolean isStarted() {
        return started;
    }

    @Override
    public void setAlpha(int alpha) {
        currentPaint.setAlpha(Math.max(0, Math.min(255, alpha)));
        invalidateSelf();
    }

    @Override
    public void setColorFilter(ColorFilter colorFilter) {
        currentPaint.setColorFilter(colorFilter);
        invalidateSelf();
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }

    @Override
    public int getIntrinsicWidth() {
        return TelegramUiAndroidUtilities.dp(18);
    }

    @Override
    public int getIntrinsicHeight() {
        return TelegramUiAndroidUtilities.dp(18);
    }
}
