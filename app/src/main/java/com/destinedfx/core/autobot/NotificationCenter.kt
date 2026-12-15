package com.destinedfx.core.autobot

import java.time.Instant
import java.time.ZoneId
import java.util.Locale

enum class NotificationCategory(val label: String, val defaultOn: Boolean) {
    BOT_TRADES("Trades", true),
    BOT_SKIPS("Skipped setups (every 15 min)", false),
    LOGIN("MT5 login & connection", true),
    SIGNALS("Analyzer signals", true),
    NEWS("High-impact news", true),
    PROFIT_LOSS("Profit / loss", true),
    SYSTEM("System", true),
}

enum class NotificationTone { PROFIT, LOSS, WARNING, INFO }

enum class NotificationTarget { ANALYZER, BOT, TRADE_REVIEW, SETTINGS }

data class AppNotification(
    val id: Long,
    val timeMillis: Long,
    val category: NotificationCategory,
    val tone: NotificationTone,
    val title: String,
    val body: String,
    val target: NotificationTarget,
    val read: Boolean = false,
)

data class NotificationPrefs(
    val enabled: Map<NotificationCategory, Boolean> = NotificationCategory.entries.associateWith { it.defaultOn },
    val sound: Boolean = true,
    val vibration: Boolean = true,
) {
    fun isOn(category: NotificationCategory) = enabled[category] ?: category.defaultOn
    fun with(category: NotificationCategory, on: Boolean) = copy(enabled = enabled + (category to on))
}

/**
 * In-app notification inbox shared by every tab. [post] returns null when the user switched the
 * category off, so system notifications are only delivered for what the user wants.
 */
class NotificationCenter(private val maxItems: Int = 300) {
    private val items = ArrayList<AppNotification>()
    private var nextId = 1L
    private val listeners = ArrayList<(List<AppNotification>) -> Unit>()

    @Volatile var prefs: NotificationPrefs = NotificationPrefs()

    @Synchronized
    fun post(
        timeMillis: Long, category: NotificationCategory, tone: NotificationTone,
        title: String, body: String, target: NotificationTarget,
    ): AppNotification? {
        if (!prefs.isOn(category)) return null
        val n = AppNotification(nextId++, timeMillis, category, tone, title, body, target)
        items.add(0, n)
        while (items.size > maxItems) items.removeAt(items.lastIndex)
        publish()
        return n
    }

    @Synchronized fun all(): List<AppNotification> = items.toList()
    @Synchronized fun unreadCount(): Int = items.count { !it.read }
    @Synchronized fun markRead(id: Long) = update { if (it.id == id) it.copy(read = true) else it }
    @Synchronized fun markAllRead() = update { it.copy(read = true) }
    @Synchronized fun delete(id: Long) { items.removeAll { it.id == id }; publish() }
    @Synchronized fun clearAll() { items.clear(); publish() }

    @Synchronized
    fun grouped(nowMillis: Long, zone: ZoneId): List<Pair<String, List<AppNotification>>> {
        val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        return items.groupBy {
            when (Instant.ofEpochMilli(it.timeMillis).atZone(zone).toLocalDate()) {
                today -> "Today"
                today.minusDays(1) -> "Yesterday"
                else -> "Earlier"
            }
        }.toList().sortedBy { listOf("Today", "Yesterday", "Earlier").indexOf(it.first) }
    }

    @Synchronized
    fun addListener(listener: (List<AppNotification>) -> Unit) { listeners += listener; listener(items.toList()) }

    @Synchronized
    fun removeListener(listener: (List<AppNotification>) -> Unit) { listeners -= listener }

    private fun update(transform: (AppNotification) -> AppNotification) {
        for (i in items.indices) items[i] = transform(items[i])
        publish()
    }

    private fun publish() {
        val snapshot = items.toList()
        listeners.toList().forEach { runCatching { it(snapshot) } }
    }
}

/** Groups per-symbol skips into one notification per window so the inbox is never spammed every 5s. */
class SkipDigest(private val windowMillis: Long = 15 * 60 * 1000L) {
    private var windowStart: Long? = null
    private val bySymbol = LinkedHashMap<String, BotEvent.Skipped>()
    private var count = 0

    /** Returns a summary when the window that started before [event] has elapsed. */
    @Synchronized
    fun add(event: BotEvent.Skipped): String? {
        val start = windowStart ?: event.timeMillis.also { windowStart = it }
        val summary = if (event.timeMillis - start >= windowMillis && count > 0) flushText() else null
        if (summary != null) windowStart = event.timeMillis
        bySymbol[event.symbol] = event
        count++
        return summary
    }

    private fun flushText(): String {
        val top = bySymbol.values.take(3).joinToString("; ") { "${it.symbol}: ${it.reason}" }
        val text = "Skipped $count setups on ${bySymbol.size} pairs in the last ${windowMillis / 60_000} min. $top"
        bySymbol.clear(); count = 0
        return text
    }
}

/** Maps every bot event to the exact notification text the user sees. */
class BotEventNotifier(
    private val center: NotificationCenter,
    private val skipDigest: SkipDigest = SkipDigest(),
) {
    fun onEvent(event: BotEvent): AppNotification? = when (event) {
        is BotEvent.Started -> center.post(event.timeMillis, NotificationCategory.BOT_TRADES, NotificationTone.INFO,
            "Auto Trade started", "Scanning ${event.pairCount} pairs (${event.bridgeMode})", NotificationTarget.BOT)
        is BotEvent.Stopped -> center.post(event.timeMillis, NotificationCategory.BOT_TRADES, NotificationTone.WARNING,
            "Auto Trade stopped", event.reason, NotificationTarget.BOT)
        is BotEvent.Opened -> event.position.let { p ->
            center.post(event.timeMillis, NotificationCategory.BOT_TRADES, NotificationTone.INFO,
                "Trade opened ${p.side} ${p.symbol}",
                "Trade opened ${p.side} ${p.symbol} ${p.volume} @ ${AutoTraderEngine.px(p.entry)} - Ticket #${p.ticket} - Confidence ${p.confidence}%",
                NotificationTarget.BOT)
        }
        is BotEvent.Closed -> event.deal.let { d ->
            val profit = d.profit >= 0
            val amount = (if (profit) "+$" else "-$") + AutoTraderEngine.money(kotlin.math.abs(d.profit))
            val today = (if (event.todayProfit >= 0) "+$" else "-$") + AutoTraderEngine.money(kotlin.math.abs(event.todayProfit))
            center.post(event.timeMillis, NotificationCategory.BOT_TRADES, if (profit) NotificationTone.PROFIT else NotificationTone.LOSS,
                "Trade closed ${d.side} ${d.symbol} $amount on ${d.reason.label}",
                "Ticket #${d.ticket} - Trade closed: $amount - Today's P/L now $today", NotificationTarget.TRADE_REVIEW).also {
                if (event.newDailyHigh) center.post(event.timeMillis, NotificationCategory.PROFIT_LOSS, NotificationTone.PROFIT,
                    "New Daily High Profit", "Today's P/L reached $today", NotificationTarget.TRADE_REVIEW)
            }
        }
        is BotEvent.Skipped -> skipDigest.add(event)?.let {
            center.post(event.timeMillis, NotificationCategory.BOT_SKIPS, NotificationTone.WARNING, "Skipped setups (15 min)", it, NotificationTarget.BOT)
        }
        is BotEvent.Paused -> center.post(event.timeMillis, NotificationCategory.BOT_TRADES, NotificationTone.WARNING,
            "Auto Trade paused", "${event.losses} losses in a row, cooling 1h", NotificationTarget.BOT)
        is BotEvent.DailyProfitTargetHit -> center.post(event.timeMillis, NotificationCategory.PROFIT_LOSS, NotificationTone.PROFIT,
            "Daily Profit Target reached", "Auto Trade stopped. Today's P/L +$${AutoTraderEngine.money(event.todayProfit)}", NotificationTarget.TRADE_REVIEW)
        is BotEvent.DailyLossLimitHit -> center.post(event.timeMillis, NotificationCategory.PROFIT_LOSS, NotificationTone.LOSS,
            "Daily Loss Limit reached", "Auto Trade stopped. Today's P/L -$${AutoTraderEngine.money(kotlin.math.abs(event.todayProfit))}", NotificationTarget.TRADE_REVIEW)
        is BotEvent.Disconnected -> center.post(event.timeMillis, NotificationCategory.LOGIN, NotificationTone.LOSS,
            "MT5 Disconnected", "Waiting for connection. Auto Trade paused, no trades will be sent", NotificationTarget.BOT)
        is BotEvent.Reconnected -> center.post(event.timeMillis, NotificationCategory.LOGIN, NotificationTone.PROFIT,
            "MT5 Connected", "Scanning resumed", NotificationTarget.BOT)
        is BotEvent.SignalFound -> event.signal.let { s ->
            center.post(event.timeMillis, NotificationCategory.SIGNALS, NotificationTone.INFO,
                "New Signal: ${s.action} ${s.symbol} ${s.confidence}%",
                "Entry ${AutoTraderEngine.px(s.entry)} - ${s.reason}", NotificationTarget.ANALYZER)
        }
    }

    fun onLogin(timeMillis: Long, result: LoginResult): AppNotification? = when (result) {
        is LoginResult.Success -> center.post(timeMillis, NotificationCategory.LOGIN, NotificationTone.PROFIT,
            "Logged in to MT5",
            "${result.account.server} - ${result.account.mode} - Balance $${AutoTraderEngine.money(result.account.balance)}",
            NotificationTarget.BOT)
        is LoginResult.Failure -> center.post(timeMillis, NotificationCategory.LOGIN,
            NotificationTone.LOSS,
            if (result.reason == LoginFailure.MODE_MISMATCH) "Demo vs Real mismatch - switch?" else "MT5 login failed",
            result.reason.userMessage, NotificationTarget.SETTINGS)
    }
}

internal fun formatClock(millis: Long, zone: ZoneId): String =
    Instant.ofEpochMilli(millis).atZone(zone).toLocalTime().let { String.format(Locale.US, "%02d:%02d", it.hour, it.minute) }
