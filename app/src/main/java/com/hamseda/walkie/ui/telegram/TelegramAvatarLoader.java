/*
 * Local-only asynchronous avatar loader for native Telegram-derived cells.
 * No network access; images stay inside HamSeda's app-private storage.
 */
package com.hamseda.walkie.ui.telegram;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.LruCache;
import android.widget.ImageView;
import android.widget.TextView;
import android.view.View;

import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class TelegramAvatarLoader {
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();
    private static final LruCache<String, Bitmap> CACHE = new LruCache<String, Bitmap>(3 * 1024 * 1024) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return Math.max(1, value.getByteCount());
        }
    };

    private TelegramAvatarLoader() {}

    static void bind(ImageView image, TextView placeholder, String path, int placeholderColor) {
        placeholder.setBackgroundColor(placeholderColor);
        image.setImageDrawable(null);
        image.setVisibility(View.INVISIBLE);
        placeholder.setVisibility(View.VISIBLE);

        if (path == null || path.trim().isEmpty()) {
            image.setTag(null);
            image.setVisibility(View.GONE);
            return;
        }

        image.setTag(path);
        Bitmap cached = CACHE.get(path);
        if (cached != null) {
            image.setImageBitmap(cached);
            image.setVisibility(View.VISIBLE);
            placeholder.setVisibility(View.GONE);
            return;
        }

        EXECUTOR.execute(() -> {
            Bitmap bitmap = decode(path);
            if (bitmap == null) return;
            CACHE.put(path, bitmap);
            image.post(() -> {
                Object current = image.getTag();
                if (path.equals(current)) {
                    image.setImageBitmap(bitmap);
                    image.setVisibility(View.VISIBLE);
                    placeholder.setVisibility(View.GONE);
                }
            });
        });
    }

    private static Bitmap decode(String path) {
        File file = new File(path);
        if (!file.isFile()) return null;

        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(path, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;

        int sample = 1;
        while (bounds.outWidth / sample > 160 || bounds.outHeight / sample > 160) {
            sample *= 2;
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        options.inPreferredConfig = Bitmap.Config.RGB_565;
        try {
            return BitmapFactory.decodeFile(path, options);
        } catch (OutOfMemoryError error) {
            return null;
        }
    }
}
