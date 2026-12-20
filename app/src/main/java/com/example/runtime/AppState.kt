package com.example.runtime

/**
 * Small process-wide UI state used to decide whether an incoming message needs
 * an in-app alert or a system notification.
 */
object AppState {
    @Volatile
    var isForeground: Boolean = false

    @Volatile
    var activeChatId: String? = null
}
