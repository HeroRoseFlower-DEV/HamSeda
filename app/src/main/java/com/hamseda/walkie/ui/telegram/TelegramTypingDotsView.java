/*
 * HamSeda host for Telegram Android's adapted TypingDotsDrawable.
 * The view starts/stops the 30fps Drawable only while attached and typing.
 */
package com.hamseda.walkie.ui.telegram;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.view.View;

import com.hamseda.walkie.telegrambridge.TelegramUiAndroidUtilities;
import org.telegram.ui.Components.TypingDotsDrawable;

public final class TelegramTypingDotsView extends View {
    private final TypingDotsDrawable dotsDrawable;
    private boolean active;

    public TelegramTypingDotsView(Context context) {
        super(context);
        TelegramUiAndroidUtilities.initialize(context);
        dotsDrawable = new TypingDotsDrawable(true);
        dotsDrawable.setCallback(this);
        dotsDrawable.setIsChat(true);
        setWillNotDraw(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    public void setActive(boolean active, int color) {
        this.active = active;
        dotsDrawable.setColor(color);
        setVisibility(active ? VISIBLE : GONE);
        if (active && isAttachedToWindow()) {
            dotsDrawable.start();
        } else {
            dotsDrawable.stop();
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (active) {
            dotsDrawable.start();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        dotsDrawable.stop();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        dotsDrawable.setBounds(0, 0, getWidth(), getHeight());
        dotsDrawable.draw(canvas);
    }

    @Override
    protected boolean verifyDrawable(Drawable who) {
        return who == dotsDrawable || super.verifyDrawable(who);
    }

    @Override
    public void invalidateDrawable(Drawable drawable) {
        if (drawable == dotsDrawable) {
            invalidate();
        } else {
            super.invalidateDrawable(drawable);
        }
    }
}
