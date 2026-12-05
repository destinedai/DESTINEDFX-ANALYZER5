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
import com.destinedfx.core.autobot.AccountMode
import com.destinedfx.core.autobot.AppNotification
import com.destinedfx.core.autobot.AutoBotSession
import com.destinedfx.core.autobot.BridgeMode
import com.destinedfx.core.autobot.NotificationCategory
import com.destinedfx.core.autobot.NotificationPrefs
import com.destinedfx.core.autobot.NotificationTarget
import com.destinedfx.core.autobot.NotificationTone
import com.destinedfx.core.autobot.ReviewSnapshot
import com.destinedfx.core.autobot.SessionSnapshot
import com.destinedfx.core.autobot.TimedLogin
import com.example.MainActivity
import com.example.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.ZoneId

/**
 * Process-wide owner of the SIMULATED auto bot. All session work runs on one serial dispatcher,
 * so the scan loop and UI actions never race; the UI only observes [snapshot] and [reviews].
 */
@OptIn(ExperimentalCoroutinesApi::class)
object AutoBotRuntime {
    const val EXTRA_TARGET = "dfx_notification_target"
    const val EVENTS_CHANNEL = "dfx_bot_events"
    private const val PREFS = "dfx_autobot"
    private const val KEY_WAS_RUNNING = "bot_was_running"
    private const val KEY_BRIDGE_MODE = "bridge_mode"
    private const val KEY_SOUND = "notif_sound"
    private const val KEY_VIBRATION = "notif_vibration"
    private const val KEY_CATEGORY_PREFIX = "notif_cat_"
    private const val RUNNING_TICK_MS = 5_000L / 17
    private const val IDLE_TICK_MS = 1_000L

    private val serial = Dispatchers.Default.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + serial)
    @Volatile private var appContext: Context? = null
    @Volatile private var serviceStarted = false

    val session = AutoBotSession(System.currentTimeMillis(), ZoneId.systemDefault(), onNotification = { deliver(it) })

    private val _snapshot = MutableStateFlow(session.snapshot(System.currentTimeMillis()))
    val snapshot: StateFlow<SessionSnapshot> = _snapshot.asStateFlow()
    private val _reviews = MutableStateFlow<Map<AccountMode, ReviewSnapshot>>(emptyMap())
    val reviews: StateFlow<Map<AccountMode, ReviewSnapshot>> = _reviews.asStateFlow()
    private val _notifications = MutableStateFlow<List<AppNotification>>(emptyList())
    val notifications: StateFlow<List<AppNotification>> = _notifications.asStateFlow()
    private val _prefs = MutableStateFlow(NotificationPrefs())
    val prefs: StateFlow<NotificationPrefs> = _prefs.asStateFlow()
    private val _bridgeMode = MutableStateFlow(BridgeMode.LIVE)
    val bridgeMode: StateFlow<BridgeMode> = _bridgeMode.asStateFlow()
    val pendingTarget = MutableStateFlow<NotificationTarget?>(null)

    @Synchronized
    fun init(context: Context) {
        if (appContext != null) return
        val ctx = context.applicationContext
        appContext = ctx
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        _bridgeMode.value = runCatching { BridgeMode.valueOf(sp.getString(KEY_BRIDGE_MODE, BridgeMode.LIVE.name)!!) }
            .getOrDefault(BridgeMode.LIVE)
        val loaded = NotificationPrefs(
            enabled = NotificationCategory.entries.associateWith { c -> sp.getBoolean(KEY_CATEGORY_PREFIX + c.name, NotificationPrefs().isOn(c)) },
            sound = sp.getBoolean(KEY_SOUND, true),
            vibration = sp.getBoolean(KEY_VIBRATION, true),
        )
        _prefs.value = loaded
        session.center.prefs = loaded
        session.center.addListener { _notifications.value = it }
        ensureChannels(ctx)
        if (sp.getBoolean(KEY_WAS_RUNNING, false)) {
            sp.edit().putBoolean(KEY_WAS_RUNNING, false).apply()
            session.postSystem(
                System.currentTimeMillis(), NotificationTone.WARNING,
                "Bot was stopped by system", "Android closed DestinedFX while the Auto Bot was running. Tap to restart.",
                NotificationTarget.BOT,
            )
        }
        scope.launch {
            while (isActive) {
                val now = System.currentTimeMillis()
                runCatching { session.tick(now) }
                publish(now)
                if (serviceStarted && !session.isRunning()) stopService(ctx)
                delay(if (session.isRunning()) RUNNING_TICK_MS else IDLE_TICK_MS)
            }
        }
    }

    fun isBotRunning(): Boolean = session.isRunning()

    fun setBridgeMode(mode: BridgeMode) {
        val ctx = appContext ?: return
        if (mode == _bridgeMode.value) return
        _bridgeMode.value = mode
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_BRIDGE_MODE, mode.name).apply()
        if (mode == BridgeMode.LIVE) scope.launch { session.stop(System.currentTimeMillis(), "Switched to LIVE MT5"); publish(System.currentTimeMillis()) }
    }

    suspend fun login(login: String, password: String, server: String, mode: AccountMode): TimedLogin = withContext(serial) {
        val now = System.currentTimeMillis()
        session.login(login, password, server, mode, now).also { publish(now) }
    }

    suspend fun logout() = withContext(serial) {
        val now = System.currentTimeMillis()
        session.logout(now)
        publish(now)
    }

    suspend fun start(context: Context): Boolean = withContext(serial) {
        val now = System.currentTimeMillis()
        val started = session.start(now)
        if (started) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_WAS_RUNNING, true).apply()
            runCatching { AutoBotForegroundService.start(context.applicationContext) }.onSuccess { serviceStarted = true }
        }
        publish(now)
        started
    }

    suspend fun stop() = withContext(serial) {
        val now = System.currentTimeMillis()
        session.stop(now)
        appContext?.let(::stopService)
        publish(now)
    }

    fun markRead(id: Long) = session.center.markRead(id)
    fun markAllRead() = session.center.markAllRead()
    fun delete(id: Long) = session.center.delete(id)
    fun clearAll() = session.center.clearAll()

    fun updatePrefs(prefs: NotificationPrefs) {
        _prefs.value = prefs
        session.center.prefs = prefs
        val editor = appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit() ?: return
        prefs.enabled.forEach { (c, on) -> editor.putBoolean(KEY_CATEGORY_PREFIX + c.name, on) }
        editor.putBoolean(KEY_SOUND, prefs.sound).putBoolean(KEY_VIBRATION, prefs.vibration).apply()
    }

    fun routeTo(targetName: String?) {
        pendingTarget.value = targetName?.let { runCatching { NotificationTarget.valueOf(it) }.getOrNull() } ?: return
    }

    private fun publish(now: Long) {
        _snapshot.value = session.snapshot(now)
        _reviews.value = AccountMode.entries.associateWith { session.review(it, now) }
    }

    private fun stopService(ctx: Context) {
        serviceStarted = false
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_WAS_RUNNING, false).apply()
        runCatching { AutoBotForegroundService.stop(ctx) }
    }

    private fun ensureChannels(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = ctx.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(EVENTS_CHANNEL, "Bot trades & alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Auto Bot opens/closes, MT5 login, signals, news and daily P/L"
            }
        )
        manager.createNotificationChannel(
            NotificationChannel(AutoBotForegroundService.CHANNEL, "Auto Bot running", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Ongoing notice while the Auto Bot scans in the background"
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
