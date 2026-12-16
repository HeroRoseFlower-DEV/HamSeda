/*
 * Adapted from Telegram for Android's MessageDrawable.
 * Original source: TMessagesProj/src/main/java/org/telegram/ui/ActionBar/MessageDrawable.java
 * Pinned upstream revision:
 * https://github.com/TelegramMessenger/Telegram-Android/blob/4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7/TMessagesProj/src/main/java/org/telegram/ui/ActionBar/MessageDrawable.java
 *
 * Telegram lists its official Android application under GNU GPL version 2 or later:
 * https://telegram.org/apps
 *
 * Modified on 2026-12-16 for HamSeda:
 * - Extracted the TYPE_TEXT generatePath geometry from MessageDrawable.
 * - Removed Telegram account/theme, wallpaper, gradient, bitmap/NinePatch and cache
 *   dependencies; this class only draws the rounded message body and tail.
 * - Replaced AndroidUtilities.dp / SharedConfig.bubbleRadius with density-aware
 *   17dp and 6dp geometry matching HamSeda's message style.
 * - Added a no-tail grouped-message path and a cached Path invalidated only when
 *   bounds or shape parameters change.
 * - Kept fill and subtle shadow paints local to this Drawable.
 *
 * This adapted source is distributed under GNU GPL version 2 or later, in
 * accordance with the upstream Android application's "GPL v. 2 or later"
 * license grant. See LICENSE.
 */
package com.hamseda.walkie.ui.telegram;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;

/**
 * Minimal, source-backed Telegram TYPE_TEXT bubble geometry.
 *
 * It deliberately does not own message text, timestamps, delivery status,
 * gestures or transport. Compose and HamSeda's message model keep those.
 */
public final class TelegramMessageBubbleDrawable extends Drawable {

    private static final float BUBBLE_RADIUS_DP = 17f;
    private static final float NEAR_RADIUS_DP = 6f;
    private static final float PADDING_DP = 2f;
    private static final float TAIL_INSET_DP = 8f;
    private static final float TAIL_TIP_INSET_DP = 2.6f;

    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF arcRect = new RectF();
    private final float density;

    private final boolean isOut;
    private final boolean isTopNear;
    private final boolean isBottomNear;
    private final boolean drawTail;

    private boolean pathDirty = true;
    private int drawableAlpha = 255;

    public TelegramMessageBubbleDrawable(
        boolean isOut,
        boolean isTopNear,
        boolean isBottomNear,
        boolean drawTail,
        int backgroundColor,
        int shadowColor,
        float density
    ) {
        this.isOut = isOut;
        this.isTopNear = isTopNear;
        this.isBottomNear = isBottomNear;
        this.drawTail = drawTail;
        this.density = Math.max(0.1f, density);

        fillPaint.setStyle(Paint.Style.FILL);
        fillPaint.setColor(backgroundColor);
        fillPaint.setAlpha(Color.alpha(backgroundColor));

        shadowPaint.setStyle(Paint.Style.FILL);
        shadowPaint.setColor(shadowColor);
        shadowPaint.setAlpha(Math.round(Color.alpha(shadowColor) * 0.11f));
    }

    private float dp(float value) {
        return value * density;
    }

    @Override
    protected void onBoundsChange(Rect bounds) {
        pathDirty = true;
    }

    @Override
    public void draw(Canvas canvas) {
        final Rect bounds = getBounds();
        if (bounds.isEmpty()) {
            return;
        }

        if (pathDirty) {
            generatePath(bounds);
            pathDirty = false;
        }

        final int save = canvas.save();
        canvas.translate(0f, dp(1f));
        canvas.drawPath(path, shadowPaint);
        canvas.restoreToCount(save);
        canvas.drawPath(path, fillPaint);
    }

    /**
     * Adapted from MessageDrawable.generatePath() for TYPE_TEXT. Telegram's
     * source uses AndroidUtilities.dp(2), SharedConfig.bubbleRadius,
     * nearRad=min(6,bubbleRadius), smallRad=dp(6), and an 83-degree tail arc.
     * Here density is injected and the near/bottom grouping flags are mapped
     * to HamSeda's message-run metadata.
     */
    private void generatePath(Rect bounds) {
        path.rewind();

        final float padding = dp(PADDING_DP);
        final float maxRadius = dp(BUBBLE_RADIUS_DP);
        final float nearRadius = Math.min(dp(NEAR_RADIUS_DP), maxRadius);
        final float smallRadius = dp(6f);
        final float radius = Math.min(maxRadius, Math.max(0f, (bounds.height() - padding) / 2f));
        final float bottomRadius = isBottomNear ? nearRadius : radius;
        final float topRadius = isTopNear ? nearRadius : radius;

        if (isOut) {
            // Outgoing: Telegram's tail is on the physical right.
            if (drawTail) {
                path.moveTo(bounds.right - dp(TAIL_TIP_INSET_DP), bounds.bottom - padding);
            } else {
                path.moveTo(bounds.right - dp(TAIL_INSET_DP) - bottomRadius, bounds.bottom - padding);
            }
            path.lineTo(bounds.left + padding + bottomRadius, bounds.bottom - padding);
            arcRect.set(
                bounds.left + padding,
                bounds.bottom - padding - bottomRadius * 2f,
                bounds.left + padding + bottomRadius * 2f,
                bounds.bottom - padding
            );
            path.arcTo(arcRect, 90f, 90f, false);

            path.lineTo(bounds.left + padding, bounds.top + padding + radius);
            arcRect.set(
                bounds.left + padding,
                bounds.top + padding,
                bounds.left + padding + radius * 2f,
                bounds.top + padding + radius * 2f
            );
            path.arcTo(arcRect, 180f, 90f, false);

            path.lineTo(bounds.right - dp(TAIL_INSET_DP) - topRadius, bounds.top + padding);
            arcRect.set(
                bounds.right - dp(TAIL_INSET_DP) - topRadius * 2f,
                bounds.top + padding,
                bounds.right - dp(TAIL_INSET_DP),
                bounds.top + padding + topRadius * 2f
            );
            path.arcTo(arcRect, 270f, 90f, false);

            if (drawTail) {
                path.lineTo(
                    bounds.right - dp(TAIL_INSET_DP),
                    bounds.bottom - padding - smallRadius - dp(3f)
                );
                arcRect.set(
                    bounds.right - dp(TAIL_INSET_DP),
                    bounds.bottom - padding - smallRadius * 2f - dp(9f),
                    bounds.right - dp(7f) + smallRadius * 2f,
                    bounds.bottom - padding - dp(1f)
                );
                path.arcTo(arcRect, 180f, -83f, false);
            } else {
                path.lineTo(
                    bounds.right - dp(TAIL_INSET_DP),
                    bounds.bottom - padding - bottomRadius
                );
                arcRect.set(
                    bounds.right - dp(TAIL_INSET_DP) - bottomRadius * 2f,
                    bounds.bottom - padding - bottomRadius * 2f,
                    bounds.right - dp(TAIL_INSET_DP),
                    bounds.bottom - padding
                );
                path.arcTo(arcRect, 0f, 90f, false);
            }
        } else {
            // Incoming: Telegram's tail is on the physical left.
            if (drawTail) {
                path.moveTo(bounds.left + dp(TAIL_TIP_INSET_DP), bounds.bottom - padding);
            } else {
                path.moveTo(bounds.left + dp(TAIL_INSET_DP) + bottomRadius, bounds.bottom - padding);
            }
            path.lineTo(bounds.right - padding - bottomRadius, bounds.bottom - padding);
            arcRect.set(
                bounds.right - padding - bottomRadius * 2f,
                bounds.bottom - padding - bottomRadius * 2f,
                bounds.right - padding,
                bounds.bottom - padding
            );
            path.arcTo(arcRect, 90f, -90f, false);

            path.lineTo(bounds.right - padding, bounds.top + padding + radius);
            arcRect.set(
                bounds.right - padding - radius * 2f,
                bounds.top + padding,
                bounds.right - padding,
                bounds.top + padding + radius * 2f
            );
            path.arcTo(arcRect, 0f, -90f, false);

            path.lineTo(bounds.left + dp(TAIL_INSET_DP) + topRadius, bounds.top + padding);
            arcRect.set(
                bounds.left + dp(TAIL_INSET_DP),
                bounds.top + padding,
                bounds.left + dp(TAIL_INSET_DP) + topRadius * 2f,
                bounds.top + padding + topRadius * 2f
            );
            path.arcTo(arcRect, 270f, -90f, false);

            if (drawTail) {
                path.lineTo(
                    bounds.left + dp(TAIL_INSET_DP),
                    bounds.bottom - padding - smallRadius - dp(3f)
                );
                arcRect.set(
                    bounds.left + dp(7f) - smallRadius * 2f,
                    bounds.bottom - padding - smallRadius * 2f - dp(9f),
                    bounds.left + dp(TAIL_INSET_DP),
                    bounds.bottom - padding - dp(1f)
                );
                path.arcTo(arcRect, 0f, 83f, false);
            } else {
                path.lineTo(
                    bounds.left + dp(TAIL_INSET_DP),
                    bounds.bottom - padding - bottomRadius
                );
                arcRect.set(
                    bounds.left + dp(TAIL_INSET_DP),
                    bounds.bottom - padding - bottomRadius * 2f,
                    bounds.left + dp(TAIL_INSET_DP) + bottomRadius * 2f,
                    bounds.bottom - padding
                );
                path.arcTo(arcRect, 180f, -90f, false);
            }
        }

        path.close();
    }

    @Override
    public void setAlpha(int alpha) {
        drawableAlpha = Math.max(0, Math.min(255, alpha));
        fillPaint.setAlpha(Math.round(Color.alpha(fillPaint.getColor()) * (drawableAlpha / 255f)));
        shadowPaint.setAlpha(Math.round(Color.alpha(shadowPaint.getColor()) * (drawableAlpha / 255f) * 0.11f));
        invalidateSelf();
    }

    @Override
    public void setColorFilter(ColorFilter colorFilter) {
        fillPaint.setColorFilter(colorFilter);
        shadowPaint.setColorFilter(colorFilter);
        invalidateSelf();
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}
