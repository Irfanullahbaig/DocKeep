package com.dockeep.app.notifications

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.dockeep.app.MainActivity
import com.dockeep.app.R
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * Push messages sent from the Firebase console (Messaging → New campaign).
 *
 * Every release install joins the [TOPIC_ALL_USERS] topic, so a campaign targeted at that topic
 * reaches all users. Debug installs join [TOPIC_DEBUG] instead, so test messages never reach real
 * users. Nothing about the user's documents is sent to Firebase; only an anonymous device token.
 */
object PushNotifications {
    const val CHANNEL_ID = "dockeep_announcements"
    const val TOPIC_ALL_USERS = "all_users"
    const val TOPIC_DEBUG = "debug_users"
    private const val TAG = "DocKeepPush"

    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.push_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = context.getString(R.string.push_channel_description)
        }
        manager.createNotificationChannel(channel)
    }

    /** Joins the broadcast topic. Safe to call on every app start; Firebase retries offline. */
    fun subscribe(context: Context) {
        val messaging = FirebaseMessaging.getInstance()
        val topic = if (isDebuggable(context)) TOPIC_DEBUG else TOPIC_ALL_USERS
        messaging.subscribeToTopic(topic)
            .addOnFailureListener { Log.w(TAG, "Could not subscribe to $topic", it) }
        if (isDebuggable(context)) {
            // Paste this token into "Send test message" in the Firebase console.
            messaging.token.addOnSuccessListener { Log.d(TAG, "FCM token: $it") }
        }
    }

    fun show(context: Context, title: String?, body: String?) {
        if (title.isNullOrBlank() && body.isNullOrBlank()) return
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        ensureChannel(context)
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            context,
            1,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_dockeep)
            .setContentTitle(title ?: context.getString(R.string.app_name))
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        runCatching {
            NotificationManagerCompat.from(context)
                .notify(System.currentTimeMillis().toInt(), notification)
        }
    }

    private fun isDebuggable(context: Context): Boolean =
        (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
}

/**
 * When DocKeep is in the background, Android shows console notifications by itself, using the
 * default channel and icon from the manifest. This service handles the case where DocKeep is open.
 */
class DocKeepMessagingService : FirebaseMessagingService() {
    override fun onMessageReceived(message: RemoteMessage) {
        val title = message.notification?.title ?: message.data["title"]
        val body = message.notification?.body ?: message.data["body"]
        PushNotifications.show(applicationContext, title, body)
    }

    override fun onNewToken(token: String) {
        // Topic subscriptions follow the token, but re-subscribing after a token change is cheap
        // and covers reinstalls and restored devices.
        PushNotifications.subscribe(applicationContext)
    }
}
