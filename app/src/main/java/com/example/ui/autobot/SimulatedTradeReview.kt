package com.example.ui.autobot

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.destinedfx.core.autobot.AccountMode
import com.destinedfx.core.autobot.AutoTraderEngine
import com.destinedfx.core.autobot.EquityPoint
import com.example.autobot.AutoBotRuntime
import com.example.ui.theme.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Trade Review for the SIMULATED bridge: only today's broker deals for the selected mode, never mixed. */
@Composable
fun SimulatedTradeReview(onOpenBot: () -> Unit) {
    val reviews by AutoBotRuntime.reviews.collectAsStateWithLifecycle()
    val active by AutoBotRuntime.snapshot.collectAsStateWithLifecycle()
    var mode by remember { mutableStateOf(active.activeMode ?: AccountMode.DEMO) }
    val snap = reviews[mode]
    val time = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }

    LazyColumn(
        Modifier.fillMaxSize().background(DarkBackground).testTag("sim_trade_review"),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item { BridgeModeSwitch() }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(AccountMode.REAL, AccountMode.DEMO).forEach { m ->
                    FilterChip(selected = mode == m, onClick = { mode = m }, label = { Text(m.name) },
                        modifier = Modifier.testTag("review_mode_${m.name.lowercase()}"))
                }
            }
        }
        when {
            snap == null || !snap.loggedIn -> item {
                Section("Login to MT5") {
                    Text("Log in to a SIMULATED ${mode.name} account in the Bot tab to see today's trades.", color = TextSecondary, fontSize = 14.sp)
                    Button(onClick = onOpenBot, modifier = Modifier.testTag("review_open_bot")) { Text("Open Bot tab") }
                }
            }
            else -> {
                val r = snap.review!!
                item {
                    Section("Today - ${mode.name}") {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Stat("Total P/L today", signedMoney(r.realisedProfit), Modifier.weight(1f),
                                tint = if (r.realisedProfit >= 0) ProfitGreen else LossRed, tag = "review_total_pl")
                            Stat("Open P/L", signedMoney(r.floatingProfit), Modifier.weight(1f),
                                tint = if (r.floatingProfit >= 0) ProfitGreen else LossRed)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Stat("Trades", r.closed.size.toString(), Modifier.weight(1f))
                            Stat("Wins", r.wins.toString(), Modifier.weight(1f), tint = ProfitGreen)
                            Stat("Losses", r.losses.toString(), Modifier.weight(1f), tint = LossRed)
                            Stat("Win rate", "${r.winRatePercent}%", Modifier.weight(1f))
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Stat("Biggest win", r.closed.maxOfOrNull { it.profit }?.takeIf { it > 0 }?.let(::signedMoney) ?: "-", Modifier.weight(1f), tint = ProfitGreen)
                            Stat("Biggest loss", r.closed.minOfOrNull { it.profit }?.takeIf { it < 0 }?.let(::signedMoney) ?: "-", Modifier.weight(1f), tint = LossRed)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Stat("Balance", snap.balance?.let { "$" + AutoTraderEngine.money(it) } ?: "-", Modifier.weight(1f))
                            Stat("Matches balance", if (snap.matchesBalance) "YES" else "Checking...", Modifier.weight(1f),
                                tint = if (snap.matchesBalance) ProfitGreen else GoldWaiting, tag = "review_matches_balance")
                        }
                    }
                }
                if (r.isEmpty) {
                    item { Section("Trades") { Text(r.emptyMessage, color = TextSecondary, fontSize = 14.sp, modifier = Modifier.testTag("review_empty")) } }
                } else {
                    if (r.equityCurve.size >= 2) item { Section("Equity curve (today)") { EquityCurve(r.equityCurve) } }
                    item {
                        Section("Trades") {
                            r.open.forEach { p ->
                                Text("${time.format(Date(p.openedAtMillis))} ${p.symbol} ${p.side} ${p.volume}  ${fmt(p.entry)} -> open  #${p.ticket}",
                                    color = GoldWaiting, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                            }
                            r.closed.asReversed().forEach { d ->
                                Text("${time.format(Date(d.closedAtMillis))} ${d.symbol} ${d.side} ${d.volume}  ${fmt(d.entry)} -> ${fmt(d.exit)}  ${signedMoney(d.profit)}  #${d.ticket}",
                                    color = if (d.profit >= 0) ProfitGreen else LossRed, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EquityCurve(points: List<EquityPoint>) {
    val values = listOf(0.0) + points.map { it.cumulativeProfit }
    val min = values.min()
    val max = values.max()
    val line = if (values.last() >= 0) ProfitGreen else LossRed
    Canvas(Modifier.fillMaxWidth().height(120.dp).clip(RoundedCornerShape(8.dp)).background(ChartBackground)) {
        val range = (max - min).takeIf { it > 0 } ?: 1.0
        fun y(v: Double) = (size.height - ((v - min) / range * size.height)).toFloat()
        val step = size.width / (values.size - 1)
        drawLine(ChartGrid, Offset(0f, y(0.0)), Offset(size.width, y(0.0)), 1f)
        for (i in 1 until values.size) {
            drawLine(line, Offset((i - 1) * step, y(values[i - 1])), Offset(i * step, y(values[i])), 4f)
        }
    }
}
