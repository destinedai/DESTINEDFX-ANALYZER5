package com.example.autobot

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.destinedfx.core.autobot.AppNotification
import com.destinedfx.core.autobot.NotificationCategory
import com.destinedfx.core.autobot.NotificationCenter
import com.destinedfx.core.autobot.NotificationPrefs
import com.destinedfx.core.autobot.NotificationTarget
import com.destinedfx.core.autobot.NotificationTone
import com.example.MainActivity
import com.example.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/**
 * Process-wide notification inbox for REAL events only: verified MT5 logins/failures, START/STOP
 * commands acknowledged by the paired EA, and broker-reported opens/closes. Nothing here generates
 * prices, balances, tickets or trades.
 */
object AutoBotRuntime {
    const val EXTRA_TARGET = "dfx_notification_target"
    const val EVENTS_CHANNEL = "dfx_bot_events"
    private const val PREFS = "dfx_autobot"
    private const val KEY_SOUND = "notif_sound"
    private const val KEY_VIBRATION = "notif_vibration"
    private const val KEY_CATEGORY_PREFIX = "notif_cat_"

    @Volatile private var appContext: Context? = null
    private val center = NotificationCenter()

    private val _notifications = MutableStateFlow<List<AppNotification>>(emptyList())
    val notifications: StateFlow<List<AppNotification>> = _notifications.asStateFlow()
    private val _prefs = MutableStateFlow(NotificationPrefs())
    val prefs: StateFlow<NotificationPrefs> = _prefs.asStateFlow()
    val pendingTarget = MutableStateFlow<NotificationTarget?>(null)

    @Synchronized
    fun init(context: Context) {
        if (appContext != null) return
        val ctx = context.applicationContext
        appContext = ctx
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val loaded = NotificationPrefs(
            enabled = NotificationCategory.entries.associateWith { c -> sp.getBoolean(KEY_CATEGORY_PREFIX + c.name, NotificationPrefs().isOn(c)) },
            sound = sp.getBoolean(KEY_SOUND, true),
            vibration = sp.getBoolean(KEY_VIBRATION, true),
        )
        _prefs.value = loaded
        center.prefs = loaded
        center.addListener { _notifications.value = it }
        ensureChannel(ctx)
    }

    /** Posts a real, already-verified event to the inbox and (if allowed) the system tray. */
    fun post(
        category: NotificationCategory,
        tone: NotificationTone,
        title: String,
        body: String,
        target: NotificationTarget,
        timeMillis: Long = System.currentTimeMillis(),
    ): AppNotification? = center.post(timeMillis, category, tone, title, body, target)?.also(::deliver)

    /**
     * Login audit journal entry. Login is masked to its last 4 digits; the password is never passed here.
     * [failureReason] null means the broker terminal verified the account.
     */
    fun loginAudit(broker: String, server: String, login: String, elapsedMs: Long, failureReason: String?, balanceText: String? = null) {
        val masked = "****" + login.filter(Char::isDigit).takeLast(4)
        val secs = String.format(Locale.US, "%.1f", elapsedMs / 1000.0)
        val attempt = "Login attempt: Broker $broker Server $server Login $masked"
        if (failureReason == null) {
            post(NotificationCategory.LOGIN, NotificationTone.PROFIT, "MT5 login SUCCESS",
                "$attempt - Result: SUCCESS in ${secs}s" + (balanceText?.let { " - Balance $it" } ?: ""), NotificationTarget.BOT)
        } else {
            post(NotificationCategory.LOGIN, NotificationTone.LOSS, "MT5 login FAILED",
                "$attempt - Result: FAILED after ${secs}s: $failureReason", NotificationTarget.BOT)
        }
    }

    fun markRead(id: Long) = center.markRead(id)
    fun markAllRead() = center.markAllRead()
    fun delete(id: Long) = center.delete(id)
    fun clearAll() = center.clearAll()

    fun updatePrefs(prefs: NotificationPrefs) {
        _prefs.value = prefs
        center.prefs = prefs
        val editor = appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit() ?: return
        prefs.enabled.forEach { (c, on) -> editor.putBoolean(KEY_CATEGORY_PREFIX + c.name, on) }
        editor.putBoolean(KEY_SOUND, prefs.sound).putBoolean(KEY_VIBRATION, prefs.vibration).apply()
    }

    fun routeTo(targetName: String?) {
        pendingTarget.value = targetName?.let { runCatching { NotificationTarget.valueOf(it) }.getOrNull() } ?: return
    }

    private fun ensureChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = ctx.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(EVENTS_CHANNEL, "Bot trades & alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Real MT5 bot opens/closes, MT5 login, signals, news and daily P/L"
            }
        )
    }

    private fun deliver(n: AppNotification) {
        val ctx = appContext ?: return
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val manager = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val prefs = _prefs.value
        val intent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_TARGET, n.target.name)
        }
        val pending = PendingIntent.getActivity(
            ctx, (n.id % 100_000).toInt(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val color = when (n.tone) {
            NotificationTone.PROFIT -> 0xFF26A69A.toInt()
            NotificationTone.LOSS -> 0xFFEF5350.toInt()
            NotificationTone.WARNING -> 0xFFF0B90B.toInt()
            NotificationTone.INFO -> 0xFF2962FF.toInt()
        }
        val builder = NotificationCompat.Builder(ctx, EVENTS_CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(n.title)
            .setContentText(n.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(n.body))
            .setColor(color)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setSilent(!prefs.sound)
        if (prefs.vibration) builder.setVibrate(longArrayOf(0, 160)) else builder.setVibrate(longArrayOf(0))
        try {
            manager.notify(7_000 + (n.id % 1_000).toInt(), builder.build())
        } catch (_: SecurityException) {
        }
    }
}
