package com.audio.lio

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/** Incoming-call push alerts are disabled. Calls remain available by manually entering a room code. */
class LioFirebaseMessagingService : FirebaseMessagingService() {
    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        // Ignore all FCM messages.
    }

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        // Do not persist or register FCM tokens.
    }
}
