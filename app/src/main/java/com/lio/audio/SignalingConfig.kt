package com.audio.lio

internal object SignalingConfig {
    const val BASE_URL = "https://lio-audio-signal.botlio-lio.workers.dev"
    const val WEB_SOCKET_BASE_URL = "wss://lio-audio-signal.botlio-lio.workers.dev"
    const val ROOM_CODE_LENGTH = 64
    const val ROOM_CODE_PATTERN = "^[a-f0-9]{64}$"
    const val EXTRA_PENDING_ROOM_CODE = "pending_room_code"
}
