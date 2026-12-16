/*
 * Adapted from Telegram for Android v. 5.x.x.
 * Original source file: TMessagesProj/src/main/java/org/telegram/ui/Cells/DividerCell.java
 * Original source:
 * https://github.com/TelegramMessenger/Telegram-Android/blob/4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7/TMessagesProj/src/main/java/org/telegram/ui/Cells/DividerCell.java
 *
 * Original copyright: Nikolai Kudashov, 2013-2018.
 * Original license: GNU GPL v. 2 or later.
 *
 * Modified on 2026-12-16 for HamSeda:
 * - Renamed and moved into the HamSeda namespace.
 * - Replaced Telegram theme lookups with an injected divider color.
 * - Removed Telegram-specific vertical padding so this view fits HamSeda's
 *   one-pixel conversation-list separators.
 *
 * This adapted copy is distributed under GNU GPL v3.0-only, as permitted by
 * the original "v. 2 or later" license notice. See the repository LICENSE.
 */
package com.hamseda.walkie.ui.telegram;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;

/**
 * Telegram's original lightweight custom divider view, adapted for HamSeda.
 * The view intentionally owns only drawing and measurement; Compose supplies
 * its width, height, color and surrounding layout.
 */
public final class TelegramDividerCell extends View {

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

    public TelegramDividerCell(Context context, int dividerColor) {
        super(context);
        paint.setColor(dividerColor);
        setPadding(0, 0, 0, 0);
    }

    public void setDividerColor(int color) {
        if (paint.getColor() != color) {
            paint.setColor(color);
            invalidate();
        }
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        setMeasuredDimension(
            MeasureSpec.getSize(widthMeasureSpec),
            getPaddingTop() + getPaddingBottom() + 1
        );
    }

    @Override
    protected void onDraw(Canvas canvas) {
        canvas.drawLine(
            getPaddingLeft(),
            getPaddingTop(),
            getWidth() - getPaddingRight(),
            getPaddingTop(),
            paint
        );
    }
}
