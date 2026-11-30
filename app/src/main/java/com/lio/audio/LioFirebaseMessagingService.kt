package com.audio.lio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

class LioFirebaseMessagingService : FirebaseMessagingService() {

    companion object {
        private const val TAG = "LIO-AUDIO-FCM"
        private const val CHANNEL_ID = "lio_audio_incoming"
    }

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        // The token is an address for this app installation, not an account password.
        // It remains local until the device-pairing registry and server-side FCM sender
        // are configured. Never write service-account credentials into the Android app.
        getSharedPreferences("lio_audio_state", Context.MODE_PRIVATE)
            .edit()
            .putString("fcm_token", token)
            .apply()
        DevicePairingClient.registerDevice(this, token)
        Log.i(TAG, "FCM registration token refreshed")
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        val data = message.data
        if (data["type"] != "incoming_call") return

        val roomCode = data["roomCode"].orEmpty().trim().lowercase()
        if (!roomCode.matches(Regex(SignalingConfig.ROOM_CODE_PATTERN))) {
            Log.w(TAG, "Ignored incoming-call message with invalid room code")
            return
        }

        val callerLabel = data["callerLabel"].orEmpty().filter { it.code >= 32 && it.code != 127 }.take(48)
        showIncomingCallNotification(roomCode, callerLabel)
    }

    private fun showIncomingCallNotification(roomCode: String, callerLabel: String) {
        createNotificationChannel()

        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(SignalingConfig.EXTRA_PENDING_ROOM_CODE, roomCode)
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            roomCode.hashCode(),
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this).setPriority(Notification.PRIORITY_HIGH)
        }

        val notification = builder
            .setSmallIcon(R.drawable.ic_audio_notification)
            .setContentTitle(if (callerLabel.isBlank()) "LIO-AUDIO – Có lời mời kết nối" else "LIO-AUDIO – Cuộc gọi từ " + callerLabel)
            .setContentText("Nhấn để mở ứng dụng và tham gia kết nối âm thanh.")
            .setCategory(Notification.CATEGORY_CALL)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        getSystemService(NotificationManager::class.java)
            .notify(roomCode.hashCode(), notification)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Lời mời kết nối âm thanh",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Thông báo cuộc gọi LIO-AUDIO đến"
                setShowBadge(true)
            }
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(channel)
        }
    }
}
