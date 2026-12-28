package com.example.data.trade

import android.Manifest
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
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Real Bridge events become real Android notifications.
 *
 * Transport: authenticated polling of GET /v1/app/notifications/history. No FCM project or
 * server key is required, and it works on every device. The poller only posts events that the
 * Bridge already delivered or attempted, and it never invents an event.
 */
object BridgeNotificationChannels {
    const val TRADES = "destinedfx_trades"
    const val TERMINAL = "destinedfx_terminal"
    const val ACCOUNT = "destinedfx_account"
    const val ERRORS = "destinedfx_errors"
    const val RISK = "destinedfx_risk"

    fun ensure(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(TRADES, "Trades", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Trade opened and closed, with real profit and loss"
                enableVibration(true)
            }
        )
        manager.createNotificationChannel(
            NotificationChannel(TERMINAL, "Terminal and connection", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "MT5 connected, disconnected and connection warnings"
            }
        )
        manager.createNotificationChannel(
            NotificationChannel(ACCOUNT, "Account and ready", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Account ready and login updates"
            }
        )
        manager.createNotificationChannel(
            NotificationChannel(ERRORS, "Errors", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Failed jobs, revocation and backend errors"
                enableVibration(true)
            }
        )
        manager.createNotificationChannel(
            NotificationChannel(RISK, "Risk", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Daily-loss and risk-cap breaches"
                enableVibration(true)
            }
        )
    }

    fun canPost(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    fun channelFor(event: String): String = when {
        event.startsWith("trade.") -> TRADES
        event.startsWith("analysis.") -> TRADES
        event.startsWith("terminal.") -> TERMINAL
        event.startsWith("risk.") -> RISK
        event.startsWith("job.") || event.startsWith("pairing.revoked") -> ERRORS
        else -> ACCOUNT
    }

    fun titleFor(event: String): String = when (event) {
        "pairing.created" -> "Account linked"
        "account.enrolled" -> "Account ready"
        "worker.ready" -> "MT5 ready"
        "job.failed" -> "Setup failed"
        "terminal.claimed" -> "MT5 account active"
        "terminal.connected" -> "MT5 connected"
        "terminal.disconnected" -> "MT5 disconnected"
        "terminal.heartbeat_stale" -> "MT5 connection slow"
        "trade.opened" -> "Trade opened"
        "trade.closed" -> "Trade closed"
        "trade.tp_hit" -> "Take profit hit"
        "trade.sl_hit" -> "Stop loss hit"
        "bot.started" -> "Bot started"
        "bot.stopped" -> "Bot stopped"
        "analysis.signal" -> "New analyzer signal"
        "pairing.revoked" -> "Account unlinked"
        "live.authorized" -> "Live trading confirmed"
        "risk.daily_loss_breach" -> "Risk limit reached"
        else -> event.replace('.', ' ').replaceFirstChar { it.uppercase() }
    }
}

class BridgeNotificationPoller(
    private val context: Context,
    private val client: MT5RemoteBridgeClient,
) {
    private val prefs = context.getSharedPreferences("destinedfx_bridge_notifications", Context.MODE_PRIVATE)

    /** Returns the number of new events posted. Safe to call repeatedly. */
    suspend fun pollOnce(): Int {
        if (!polling.compareAndSet(false, true)) return 0
        try {
            return pollOnceLocked()
        } finally {
            polling.set(false)
        }
    }

    private suspend fun pollOnceLocked(): Int {
        if (!BridgeNotificationChannels.canPost(context)) return 0
        val payload = runCatching { client.notificationHistory(50) }.getOrNull() ?: return 0
        val events = payload.optJSONArray("events") ?: return 0
        val lastSeen = prefs.getLong(KEY_LAST_EVENT_ID, 0L)
        var cursor = lastSeen
        var maxSeen = lastSeen
        var posted = 0
        // Newest first: walk backwards so the oldest new event is posted first.
        for (index in events.length() - 1 downTo 0) {
            val event = events.optJSONObject(index) ?: continue
            val id = event.optLong("id", 0L)
            if (id <= 0L) continue
            if (id > maxSeen) maxSeen = id
            if (id <= cursor) continue
            if (lastSeen == 0L) continue // first run: record the cursor, do not replay history
            // A failed post must not advance the cursor, or the event is lost forever.
            if (!post(event)) break
            cursor = id
            posted += 1
        }
        val saved = if (lastSeen == 0L) maxSeen else cursor
        prefs.edit().putLong(KEY_LAST_EVENT_ID, saved).apply()
        return posted
    }

    private fun post(event: JSONObject): Boolean {
        if (!BridgeNotificationChannels.canPost(context)) return false
        val name = event.optString("event")
        val body = event.optJSONObject("payload") ?: JSONObject()
        val channel = BridgeNotificationChannels.channelFor(name)
        val text = describe(name, body)
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(
                com.example.autobot.AutoBotRuntime.EXTRA_TARGET,
                when {
                    name.startsWith("analysis.") -> "ANALYZER"
                    name.startsWith("trade.") -> "TRADE_REVIEW"
                    else -> "BOT"
                },
            )
        }
        val pending = PendingIntent.getActivity(
            context, event.optInt("id", 0),
            intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_stat_destinedfx)
            .setContentTitle(BridgeNotificationChannels.titleFor(name))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(pending)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
        if (channel == BridgeNotificationChannels.TRADES || channel == BridgeNotificationChannels.RISK) {
            builder.setDefaults(NotificationCompat.DEFAULT_ALL)
        }
        return runCatching {
            NotificationManagerCompat.from(context).notify(event.optInt("id", 0), builder.build())
            true
        }.getOrDefault(false)
    }

    private fun describe(name: String, payload: JSONObject): String {
        val parts = mutableListOf<String>()
        fun add(label: String, key: String) {
            val value = payload.optString(key)
            if (value.isNotBlank() && value != "null") parts += "$label $value"
        }
        add("Login", "login")
        add("Symbol", "symbol")
        add("Direction", "direction")
        add("Volume", "volume")
        add("Entry", "entry")
        add("Stop", "stop_loss")
        add("Target", "take_profit")
        add("R:R", "reward_to_risk")
        add("Confidence", "confidence")
        add("Profit", "profit")
        add("Reason", "close_reason")
        add("Server", "server")
        add("Status", "status")
        add("Error", "error_code")
        add("Age", "heartbeat_age_seconds")
        if (name == "terminal.heartbeat_stale" && parts.isNotEmpty()) parts[parts.lastIndex] += "s"
        return if (parts.isEmpty()) "Open DestinedFX for details." else parts.joinToString(" · ")
    }

    companion object {
        private val polling = AtomicBoolean(false)
        private const val KEY_LAST_EVENT_ID = "last_event_id"
        private const val TEST_NOTIFICATION_ID = 990001

        /** Posts a real local notification through the same channel and permission path. */
        fun postTest(context: Context): Boolean {
            if (!BridgeNotificationChannels.canPost(context)) return false
            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(com.example.autobot.AutoBotRuntime.EXTRA_TARGET, "BOT")
            }
            val pending = PendingIntent.getActivity(
                context, TEST_NOTIFICATION_ID, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val builder = NotificationCompat.Builder(context, BridgeNotificationChannels.ACCOUNT)
                .setSmallIcon(R.drawable.ic_stat_destinedfx)
                .setContentTitle("DestinedFX notifications working")
                .setContentText("Trade, bot, TP/SL and MT5 alerts will appear here.")
                .setStyle(NotificationCompat.BigTextStyle().bigText(
                    "Trade, bot, TP/SL and MT5 alerts will appear here. " +
                        "This is a real notification from the installed app."
                ))
                .setAutoCancel(true)
                .setContentIntent(pending)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
            return runCatching {
                NotificationManagerCompat.from(context).notify(TEST_NOTIFICATION_ID, builder.build())
                true
            }.getOrDefault(false)
        }
    }
}
