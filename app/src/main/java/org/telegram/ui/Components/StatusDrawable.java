/*
 * This is the source code of Telegram for Android v. 5.x.x.
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 *
 * Copyright Nikolai Kudashov, 2013-2018.
 *
 * HamSeda adaptation (2026-12-16):
 * - Kept the upstream StatusDrawable lifecycle contract.
 * - Replaced the Telegram-wide Choreographer scheduler with Drawable's own
 *   scheduleSelf/unscheduleSelf callback, rate-limited to approximately 30fps.
 * - This keeps animation scoped to the attached Android View and needs no
 *   Telegram account, notification center, or process-wide UI singleton.
 */

package org.telegram.ui.Components;

import android.graphics.drawable.Drawable;
import android.os.SystemClock;

public abstract class StatusDrawable extends Drawable {
    private static final long INVALIDATE_INTERVAL_MS = 33L;
    private final Runnable frameInvalidator = this::invalidateSelf;

    public abstract void start();

    public abstract void stop();

    public abstract void setIsChat(boolean value);

    public abstract void setColor(int color);

    public void invalidateLimited() {
        unscheduleSelf(frameInvalidator);
        scheduleSelf(frameInvalidator, SystemClock.uptimeMillis() + INVALIDATE_INTERVAL_MS);
    }

    protected final void stopLimitedInvalidation() {
        unscheduleSelf(frameInvalidator);
    }
}
