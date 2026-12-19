package com.parakeet.voicekeyboard.work

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.ForegroundInfo
import androidx.work.WorkManager
import com.parakeet.voicekeyboard.R
import com.parakeet.voicekeyboard.model.ModelInstaller
import com.parakeet.voicekeyboard.model.ParakeetModelSpec
import com.parakeet.voicekeyboard.ui.MainActivity
import java.util.UUID

/** Notifications for model downloads. Every call is safe when notifications are switched off. */
class DownloadNotifications(private val context: Context) {

    init {
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = context.getString(R.string.notif_channel_desc)
            setShowBadge(false)
        }
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    private fun openAppIntent(): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        return PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /** The ongoing notification shown while the download runs. [total] is -1 when unknown. */
    fun foregroundInfo(
        workId: UUID,
        spec: ParakeetModelSpec,
        phase: ModelInstaller.Phase,
        done: Long,
        total: Long,
    ): ForegroundInfo {
        val title = when (phase) {
            ModelInstaller.Phase.UNPACKING, ModelInstaller.Phase.FINISHING ->
                context.getString(R.string.notif_unpacking, spec.displayName)
            else -> context.getString(R.string.notif_downloading, spec.displayName)
        }
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(title)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(openAppIntent())
            .addAction(
                0,
                context.getString(R.string.notif_cancel),
                WorkManager.getInstance(context).createCancelPendingIntent(workId),
            )
        if (total > 0 && done >= 0) {
            val percent = ((done * 100L) / total).toInt().coerceIn(0, 100)
            builder.setProgress(100, percent, false)
            builder.setContentText("$percent%")
        } else {
            builder.setProgress(0, 0, true)
        }
        val notification: Notification = builder.build()
        return if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(NOTIFICATION_PROGRESS, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_PROGRESS, notification)
        }
    }

    fun showDone(spec: ParakeetModelSpec) {
        show(context.getString(R.string.notif_done, spec.displayName), null)
    }

    fun showFailed(spec: ParakeetModelSpec, reason: String) {
        show(spec.displayName, context.getString(R.string.notif_failed, reason))
    }

    private fun show(title: String, text: String?) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        try {
            val n = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_mic)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setContentIntent(openAppIntent())
                .build()
            NotificationManagerCompat.from(context).notify(NOTIFICATION_RESULT, n)
        } catch (_: SecurityException) {
        }
    }

    companion object {
        const val CHANNEL_ID = "model_downloads"
        const val NOTIFICATION_PROGRESS = 4001
        const val NOTIFICATION_RESULT = 4002
    }
}
