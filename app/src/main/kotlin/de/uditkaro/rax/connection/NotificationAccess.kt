package de.uditkaro.rax.connection

import android.app.Application
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Whether Rax may post its alerts. From Android 13 that is the notification permission, and before
 * it a switch in system settings, and in both the alerts' own channel can be turned off. The user can
 * change these in system settings at any time, or from a notification in the shade.
 */
class NotificationAccess(private val app: Application) {
    private val _allowed = MutableStateFlow(check())
    val allowed: StateFlow<Boolean> = _allowed.asStateFlow()

    init {
        // Android says when the user blocks or unblocks Rax or one of its channels, which they can do from
        // the shade without opening Rax.
        val filter = IntentFilter().apply {
            addAction(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED)
            addAction(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = refresh()
        }
        ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    /** Reads it again, after a request or a return from system settings. */
    fun refresh() {
        _allowed.value = check()
    }

    private fun check(): Boolean {
        val manager = NotificationManagerCompat.from(app)
        // Before Alerts makes the channel there is none, and a new channel is on.
        val channel = manager.getNotificationChannel(Alerts.CHANNEL_ALERTS)
        return manager.areNotificationsEnabled() && channel?.importance != NotificationManager.IMPORTANCE_NONE
    }
}
