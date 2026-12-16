/*
 * Native Android bottom navigation used by HamSeda's Compose navigation host.
 * The cells and Canvas icons follow Telegram's compact tab-bar proportions;
 * destinations remain HamSeda screens and callbacks.
 */
package com.hamseda.walkie.ui.telegram;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

public final class TelegramBottomNavigationView extends LinearLayout {
    public interface OnTabSelectedListener {
        void onTabSelected(int index);
    }

    private final Tab[] tabs = new Tab[3];
    private OnTabSelectedListener listener;
    private int selectedIndex;
    private String unreadText = "";
    private int backgroundColor = 0xffffffff;
    private int selectedColor = 0xff3390ec;
    private int inactiveColor = 0xff8a959e;

    public TelegramBottomNavigationView(Context context) {
        super(context);
        setOrientation(HORIZONTAL);
        setGravity(Gravity.CENTER_VERTICAL);
        setLayoutDirection(View.LAYOUT_DIRECTION_LOCALE);
        setMinimumHeight(dp(60));
        for (int i = 0; i < tabs.length; i++) {
            final int index = i;
            Tab tab = new Tab(context, i);
            tab.setOnClickListener(v -> {
                if (listener != null) listener.onTabSelected(index);
            });
            tabs[i] = tab;
            addView(tab, new LayoutParams(0, LayoutParams.MATCH_PARENT, 1f));
        }
        bind(0, "", new String[]{"Walkie", "Messages", "Files"}, backgroundColor, selectedColor, inactiveColor);
    }

    public void setOnTabSelectedListener(OnTabSelectedListener value) {
        listener = value;
    }

    public void bind(
        int selected,
        String unread,
        String[] labels,
        int surfaceColor,
        int activeColor,
        int mutedColor
    ) {
        selectedIndex = Math.max(0, Math.min(2, selected));
        unreadText = unread == null ? "" : unread;
        backgroundColor = surfaceColor;
        selectedColor = activeColor;
        inactiveColor = mutedColor;
        setBackgroundColor(surfaceColor);
        for (int i = 0; i < tabs.length; i++) {
            String label = labels != null && labels.length > i ? labels[i] : "";
            tabs[i].bind(label, i == selectedIndex, i == 1 ? unreadText : "", activeColor, mutedColor);
        }
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private final class Tab extends LinearLayout {
        private final IconView icon;
        private final TextView label;
        private final TextView badge;
        private final int kind;

        Tab(Context context, int index) {
            super(context);
            kind = index;
            setOrientation(VERTICAL);
            setGravity(Gravity.CENTER);
            setPadding(0, dp(4), 0, dp(3));
            FrameLayout iconFrame = new FrameLayout(context);
            LayoutParams iconFrameLp = new LayoutParams(dp(36), dp(30));
            addView(iconFrame, iconFrameLp);
            icon = new IconView(context, index);
            FrameLayout.LayoutParams iconLp = new FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER);
            iconFrame.addView(icon, iconLp);

            badge = new TextView(context);
            badge.setGravity(Gravity.CENTER);
            badge.setTextSize(9f);
            badge.setTextColor(0xffffffff);
            badge.setMinWidth(dp(16));
            badge.setPadding(dp(4), 0, dp(4), 0);
            GradientDrawable badgeBg = new GradientDrawable();
            badgeBg.setShape(GradientDrawable.OVAL);
            badgeBg.setColor(0xffe53935);
            badge.setBackground(badgeBg);
            FrameLayout.LayoutParams badgeLp = new FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(16), Gravity.TOP | Gravity.END);
            iconFrame.addView(badge, badgeLp);

            label = new TextView(context);
            label.setGravity(Gravity.CENTER);
            label.setSingleLine(true);
            label.setTextSize(11f);
            label.setIncludeFontPadding(false);
            LayoutParams labelLp = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
            labelLp.topMargin = dp(2);
            addView(label, labelLp);
        }

        void bind(String text, boolean selected, String unread, int active, int muted) {
            label.setText(text);
            label.setTextColor(selected ? active : muted);
            label.setTypeface(android.graphics.Typeface.create(
                "sans-serif" + (selected ? "-medium" : ""), android.graphics.Typeface.NORMAL
            ));
            icon.setColor(selected ? active : muted);
            if (unread != null && !unread.isEmpty()) {
                badge.setText(unread);
                badge.setVisibility(View.VISIBLE);
            } else {
                badge.setVisibility(View.GONE);
            }
            setContentDescription(text);
            setSelected(selected);
        }
    }

    private final class IconView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int kind;
        private int color = 0xff8a959e;
        private final float density;

        IconView(Context context, int iconKind) {
            super(context);
            kind = iconKind;
            density = context.getResources().getDisplayMetrics().density;
            paint.setStrokeWidth(1.9f * density);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStyle(Paint.Style.STROKE);
        }

        void setColor(int value) { color = value; invalidate(); }
        private float d(float value) { return value * density; }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            paint.setColor(color);
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            if (kind == 0) {
                paint.setStyle(Paint.Style.FILL);
                canvas.drawRoundRect(cx - d(3.2f), cy - d(9f), cx + d(3.2f), cy + d(4f), d(3.2f), d(3.2f), paint);
                paint.setStyle(Paint.Style.STROKE);
                Path micBase = new Path();
                micBase.moveTo(cx - d(7f), cy + d(1f));
                micBase.cubicTo(cx - d(7f), cy + d(7f), cx + d(7f), cy + d(7f), cx + d(7f), cy + d(1f));
                canvas.drawPath(micBase, paint);
                canvas.drawLine(cx, cy + d(7f), cx, cy + d(10f), paint);
                canvas.drawLine(cx - d(4f), cy + d(10f), cx + d(4f), cy + d(10f), paint);
            } else if (kind == 1) {
                RectF rect = new RectF(cx - d(9f), cy - d(7f), cx + d(9f), cy + d(6f));
                canvas.drawRoundRect(rect, d(3f), d(3f), paint);
                Path tail = new Path();
                tail.moveTo(cx - d(4f), cy + d(6f));
                tail.lineTo(cx - d(7f), cy + d(10f));
                tail.lineTo(cx + d(1f), cy + d(6f));
                canvas.drawPath(tail, paint);
            } else {
                Path folder = new Path();
                folder.moveTo(cx - d(10f), cy - d(6f));
                folder.lineTo(cx - d(2f), cy - d(6f));
                folder.lineTo(cx + d(1f), cy - d(3f));
                folder.lineTo(cx + d(10f), cy - d(3f));
                folder.lineTo(cx + d(9f), cy + d(8f));
                folder.lineTo(cx - d(10f), cy + d(8f));
                folder.close();
                canvas.drawPath(folder, paint);
                canvas.drawLine(cx - d(10f), cy - d(3f), cx + d(9f), cy - d(3f), paint);
            }
        }
    }
}
