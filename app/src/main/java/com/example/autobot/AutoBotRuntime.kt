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

    /**
     * Posts a real, already-verified event to the inbox and the system tray.
     * Returns false when the category is off, the permission is missing, or the tray rejected it.
     */
    fun post(
        category: NotificationCategory,
        tone: NotificationTone,
        title: String,
        body: String,
        target: NotificationTarget,
        timeMillis: Long = System.currentTimeMillis(),
    ): Boolean {
        val notification = center.post(timeMillis, category, tone, title, body, target) ?: return false
        return deliver(notification)
    }

    /**
     * Login audit journal entry. Login is masked to its last 4 digits; the password is never passed here.
     * [failureReason] null means the broker terminal verified the account.
     */
    fun loginAudit(
        broker: String, server: String, login: String, elapsedMs: Long, failureReason: String?,
        balanceText: String? = null, startedAtMillis: Long = System.currentTimeMillis() - elapsedMs,
        balanceElapsedMs: Long? = null,
    ) {
        val masked = "****" + login.filter(Char::isDigit).takeLast(4)
        val attempt = "Login attempt: Broker $broker Server $server Login $masked - Started ${clock(startedAtMillis)} - " +
            "Finished ${clock(startedAtMillis + elapsedMs)} - Took ${secs(elapsedMs)}s"
        val line = if (failureReason == null) {
            "$attempt - Result: SUCCESS" + (balanceText?.let { " - Balance $it fetched in ${secs(balanceElapsedMs ?: elapsedMs)}s" } ?: " - Balance not reported")
        } else {
            "$attempt - Result: FAILED: $failureReason"
        }
        record(JournalKind.LOGIN, line, overBudget = elapsedMs > LOGIN_BUDGET_MS)
        if (failureReason == null) {
            post(NotificationCategory.LOGIN, NotificationTone.PROFIT, "MT5 login SUCCESS", line, NotificationTarget.BOT)
        } else {
            post(NotificationCategory.LOGIN, NotificationTone.LOSS, "MT5 login FAILED", line, NotificationTarget.BOT)
        }
    }

    // ---- Measurement journal: every line goes to Logcat (tag DFX_PERF) and the in-app Journal. ----

    enum class JournalKind { LOGIN, SPEED, BOT, BACKGROUND, MATCH }

    data class JournalLine(val timeMillis: Long, val kind: JournalKind, val text: String, val overBudget: Boolean)

    const val PERF_TAG = "DFX_PERF"
    const val LOGIN_BUDGET_MS = 5_000L
    const val CHART_BUDGET_MS = 2_000L
    const val TAB_BUDGET_MS = 500L
    const val COLD_BUDGET_MS = 2_000L
    const val WARM_BUDGET_MS = 1_000L
    private const val JOURNAL_LIMIT = 300

    private val _journal = MutableStateFlow<List<JournalLine>>(emptyList())
    val journal: StateFlow<List<JournalLine>> = _journal.asStateFlow()

    @Synchronized
    fun record(kind: JournalKind, text: String, overBudget: Boolean = false, timeMillis: Long = System.currentTimeMillis()) {
        val line = JournalLine(timeMillis, kind, text, overBudget)
        _journal.value = (listOf(line) + _journal.value).take(JOURNAL_LIMIT)
        val logLine = "[${kind.name}] $text" + if (overBudget) " (OVER BUDGET)" else ""
        runCatching { android.util.Log.i(PERF_TAG, logLine) }
    }

    /** Records "<label> took X.XXs" against a budget, e.g. "Chart load XAUUSD M15 took 0.84s (budget 2.0s)". */
    fun timing(label: String, elapsedMs: Long, budgetMs: Long) {
        record(JournalKind.SPEED, "$label took ${secs(elapsedMs)}s (budget ${secs(budgetMs)}s)", overBudget = elapsedMs > budgetMs)
    }

    fun journalText(kind: JournalKind? = null): String = _journal.value
        .filter { kind == null || it.kind == kind }
        .asReversed()
        .joinToString("\n") { "${clock(it.timeMillis)} [${it.kind.name}] ${it.text}" + if (it.overBudget) " (OVER BUDGET)" else "" }

    fun secs(ms: Long): String = String.format(Locale.US, "%.2f", ms / 1000.0)

    private fun clock(millis: Long): String =
        java.text.SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(java.util.Date(millis))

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
            NotificationChannel(EVENTS_CHANNEL, "Trades & alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Real MT5 bot opens/closes, MT5 login, signals, news and daily P/L"
            }
        )
    }

    private fun deliver(n: AppNotification): Boolean {
        val ctx = appContext ?: return false
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return false
        val manager = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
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
        return try {
            manager.notify(7_000 + (n.id % 1_000).toInt(), builder.build())
            true
        } catch (_: SecurityException) {
            false
        }
    }
}
