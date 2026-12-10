package com.hamseda.walkie.transfer

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.hamseda.walkie.MainActivity
import com.hamseda.walkie.R

/**
 * Alerts the receiver even when HamSeda is not in the foreground.
 * The notification contains no file data and only opens the local review UI.
 */
internal object FileTransferNotification {
    private const val CHANNEL_ID = "incoming_file_offers"
    private const val NOTIFICATION_ID = 2701

    fun show(context: Context, offer: IncomingFileOffer) {
        val app = context.applicationContext
        try {
            val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        app.getString(R.string.file_transfer_notification_channel),
                        NotificationManager.IMPORTANCE_HIGH,
                    ).apply {
                        description = app.getString(R.string.file_transfer_notification_channel_desc)
                        lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
                    },
                )
            }
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return
            }

            val intent = Intent(app, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(MainActivity.EXTRA_OPEN_FILE_REQUESTS, true)
            }
            val pendingIntent = PendingIntent.getActivity(
                app,
                NOTIFICATION_ID,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val text = app.getString(
                R.string.file_transfer_notification_text,
                offer.senderAlias,
                offer.files.size,
                formatBytes(offer.totalSizeBytes),
            )
            val notification = android.app.Notification.Builder(app, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(app.getString(R.string.file_transfer_notification_title))
                .setContentText(text)
                .setStyle(android.app.Notification.BigTextStyle().bigText(text))
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .setVisibility(android.app.Notification.VISIBILITY_PRIVATE)
                .setOnlyAlertOnce(true)
                .build()
            manager.notify(NOTIFICATION_ID, notification)
        } catch (error: SecurityException) {
            android.util.Log.w("FileTransferNotification", "notification permission is unavailable", error)
        } catch (error: Exception) {
            android.util.Log.w("FileTransferNotification", "could not show incoming offer notification", error)
        }
    }

    fun cancel(context: Context) {
        runCatching {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.cancel(NOTIFICATION_ID)
        }
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> String.format(java.util.Locale.ROOT, "%.1f KB", bytes / 1024.0)
        bytes < 1024L * 1024L * 1024L -> String.format(java.util.Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0))
        else -> String.format(java.util.Locale.ROOT, "%.1f GB", bytes / (1024.0 * 1024.0 * 1024.0))
    }
}
