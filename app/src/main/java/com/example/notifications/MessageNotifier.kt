package com.example.notifications

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.data.database.MessageEntity

/**
 * Local Android notifications for incoming messages. No server or internet is
 * needed; notifications are emitted by the running mesh process (foreground
 * service) and work while the app is in the background.
 */
object MessageNotifier {
    const val CHANNEL_ID = "zunga_messages"
    const val EXTRA_CHAT_ID = "zunga_chat_id"
    const val EXTRA_CHAT_NAME = "zunga_chat_name"
    const val EXTRA_IS_GROUP = "zunga_is_group"

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) != null) return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Mensagens",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Novas mensagens recebidas pela rede mesh offline"
            }
            manager.createNotificationChannel(channel)
        }
    }

    fun notifyIncoming(
        context: Context,
        message: MessageEntity,
        chatId: String,
        chatName: String,
        isGroup: Boolean
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        ensureChannel(context)
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return

        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_CHAT_ID, chatId)
            putExtra(EXTRA_CHAT_NAME, chatName)
            putExtra(EXTRA_IS_GROUP, isGroup)
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            chatId.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val title = if (isGroup) "Canal público • ${message.senderName}" else message.senderName
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(message.content)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message.content))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .setWhen(message.timestamp)
            .build()

        try {
            manager.notify(chatId.hashCode(), notification)
        } catch (_: SecurityException) {
        }
    }

    fun cancel(context: Context, chatId: String) {
        try {
            NotificationManagerCompat.from(context).cancel(chatId.hashCode())
        } catch (_: SecurityException) {
        }
    }
}
