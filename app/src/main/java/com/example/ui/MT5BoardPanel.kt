package com.example.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ui.theme.CardBorder
import com.example.ui.theme.DarkSurface
import com.example.ui.theme.DarkSurfaceVariant
import com.example.ui.theme.ElectricCyan
import com.example.ui.theme.LossRed
import com.example.ui.theme.ProfitGreen
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.WarningAmber
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sin

private data class DemoPosition(
    val id: String,
    val symbol: String,
    val side: String,
    val lot: Double,
    val open: Double,
    val sl: Double,
    val tp: Double,
    val swap: Double = 0.0,
)

private val pendingOrderTypes = listOf(
    "BUY_LIMIT", "SELL_LIMIT", "BUY_STOP", "SELL_STOP", "BUY_STOP_LIMIT", "SELL_STOP_LIMIT",
)

private data class DemoPendingOrder(
    val id: String,
    val symbol: String,
    val type: String,
    val lot: Double,
    val price: Double,
    val sl: Double,
    val tp: Double,
    val expiry: String,
)

internal fun pendingOrderTriggers(type: String, current: Double, price: Double): Boolean = when (type) {
    "BUY_LIMIT" -> current <= price
    "SELL_LIMIT" -> current >= price
    "BUY_STOP" -> current >= price
    "SELL_STOP" -> current <= price
    "BUY_STOP_LIMIT" -> current >= price
    "SELL_STOP_LIMIT" -> current <= price
    else -> false
}

private fun initialDemoPositions(): List<DemoPosition> = listOf(
    DemoPosition("D-1001", "EURUSD", "BUY", 0.10, 1.06700, 1.06400, 1.07300),
    DemoPosition("D-1002", "XAUUSD", "SELL", 0.05, 2405.00, 2420.00, 2375.00),
)

/**
 * MT5-style Board/Trade panel. This is deliberately a local simulation for Phase 1:
 * every action changes the visible state and appends a log line. It never claims a
 * broker fill. Real MT5 positions remain in the connected account section below.
 */
@Composable
fun MT5BoardPanel(viewModel: DestinedFXViewModel, modifier: Modifier = Modifier) {
    val tickers by viewModel.tickers.collectAsStateWithLifecycle()
    var balance by remember { mutableDoubleStateOf(10_000.00) }
    var positions by remember { mutableStateOf(initialDemoPositions()) }
    var selectedSymbol by remember { mutableStateOf("EURUSD") }
    var tradeLot by remember { mutableDoubleStateOf(0.10) }
    var tick by remember { mutableIntStateOf(0) }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var menuPosition by remember { mutableStateOf<DemoPosition?>(null) }
    var modifyPosition by remember { mutableStateOf<DemoPosition?>(null) }
    var partialPosition by remember { mutableStateOf<DemoPosition?>(null) }
    var pendingOrders by remember { mutableStateOf(listOf<DemoPendingOrder>()) }
    var showPendingTicket by remember { mutableStateOf(false) }
    var pendingMenu by remember { mutableStateOf<DemoPendingOrder?>(null) }
    var pendingModify by remember { mutableStateOf<DemoPendingOrder?>(null) }
    var pendingType by remember { mutableStateOf("BUY_LIMIT") }
    var pendingPriceText by remember { mutableStateOf("") }
    var pendingExpiryText by remember { mutableStateOf("GTC") }
    var pendingLotText by remember { mutableStateOf("0.10") }
    var pendingSlText by remember { mutableStateOf("") }
    var pendingTpText by remember { mutableStateOf("") }
    var logLines by remember { mutableStateOf(listOf("BOARD READY · local demo simulation")) }
    var notice by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000L)
            tick += 1
            nowMs = System.currentTimeMillis()
        }
    }

    fun tickerFor(symbol: String) = tickers[symbol]
        ?: tickers[symbol.replace("/", "")]
        ?: tickers.entries.firstOrNull { it.key.replace("/", "").equals(symbol.replace("/", ""), true) }?.value

    fun priceFor(symbol: String): Double {
        val ticker = tickerFor(symbol)
        val fresh = ticker != null && ticker.price.isFinite() && ticker.price > 0.0 &&
            nowMs - ticker.lastUpdateMillis in 0L..60_000L
        if (fresh) return ticker!!.price
        val base = when {
            symbol.contains("BTC", true) -> 14_000.00
            symbol.contains("XAU", true) -> 2_405.00
            symbol.contains("JPY", true) -> 150.00
            else -> 1.06700
        }
        return base * (1.0 + sin(tick / 7.0 + symbol.hashCode() % 11) * 0.0006)
    }

    fun isLive(symbol: String): Boolean {
        val ticker = tickerFor(symbol) ?: return false
        return ticker.price.isFinite() && ticker.price > 0.0 && nowMs - ticker.lastUpdateMillis in 0L..60_000L
    }

    fun profitOf(position: DemoPosition): Double {
        val current = priceFor(position.symbol)
        val diff = if (position.side == "BUY") current - position.open else position.open - current
        val multiplier = when {
            position.symbol.contains("BTC", true) -> 1.0
            position.symbol.contains("XAU", true) -> 100.0
            else -> 100_000.0
        }
        return diff * position.lot * multiplier + position.swap
    }

    fun marginOf(position: DemoPosition): Double {
        val notional = priceFor(position.symbol) * position.lot * when {
            position.symbol.contains("BTC", true) -> 1.0
            position.symbol.contains("XAU", true) -> 100.0
            else -> 100_000.0
        }
        return notional / 100.0
    }

    fun appendLog(line: String) {
        val time = java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(java.util.Date())
        logLines = (listOf("$time  $line") + logLines).take(20)
    }

    fun addPosition(side: String) {
        val price = priceFor(selectedSymbol)
        val risk = when {
            selectedSymbol.contains("BTC", true) -> price * 0.01
            selectedSymbol.contains("XAU", true) -> 8.0
            else -> 0.0030
        }
        val sl = if (side == "BUY") price - risk else price + risk
        val tp = if (side == "BUY") price + risk * 2.0 else price - risk * 2.0
        val id = "D-${System.currentTimeMillis().toString().takeLast(6)}"
        positions = positions + DemoPosition(id, selectedSymbol, side, tradeLot, price, sl, tp)
        notice = "$side $selectedSymbol ${String.format(Locale.US, "%.2f", tradeLot)} lot opened at ${fmt(price)}"
        appendLog("OPEN $side $selectedSymbol ${String.format(Locale.US, "%.2f", tradeLot)} @ ${fmt(price)}")
    }

    fun closePosition(position: DemoPosition) {
        val pnl = profitOf(position)
        balance += pnl
        positions = positions.filterNot { it.id == position.id }
        notice = "Closed ${position.symbol} ${position.side} · P/L ${money(pnl)}"
        appendLog("CLOSE ${position.symbol} ${position.side} ${position.id} · P/L ${money(pnl)}")
        menuPosition = null
    }

    fun modifyPosition(position: DemoPosition, newSl: Double, newTp: Double) {
        positions = positions.map { if (it.id == position.id) it.copy(sl = newSl, tp = newTp) else it }
        notice = "Modified ${position.symbol} · SL ${fmt(newSl)} · TP ${fmt(newTp)}"
        appendLog("MODIFY ${position.symbol} ${position.id} · SL ${fmt(newSl)} TP ${fmt(newTp)}")
        modifyPosition = null
    }

    fun partialClose(position: DemoPosition, closedLot: Double) {
        val fraction = (closedLot / position.lot).coerceIn(0.0, 1.0)
        if (fraction <= 0.0 || fraction >= 1.0) return
        val realized = profitOf(position) * fraction
        balance += realized
        positions = positions.map {
            if (it.id == position.id) it.copy(lot = it.lot - closedLot) else it
        }
        notice = "Partial close ${position.symbol} ${String.format(Locale.US, "%.2f", closedLot)} lot · P/L ${money(realized)}"
        appendLog("PARTIAL ${position.symbol} ${position.id} · ${String.format(Locale.US, "%.2f", closedLot)} lot · P/L ${money(realized)}")
        partialPosition = null
    }

    fun openPendingTicket() {
        val price = priceFor(selectedSymbol)
        pendingType = "BUY_LIMIT"
        pendingPriceText = fmt(price)
        pendingExpiryText = "GTC"
        pendingLotText = String.format(Locale.US, "%.2f", tradeLot)
        pendingSlText = ""
        pendingTpText = ""
        showPendingTicket = true
    }

    fun addPendingOrder() {
        val price = pendingPriceText.trim().toDoubleOrNull() ?: return
        val lot = pendingLotText.trim().toDoubleOrNull() ?: return
        if (price <= 0.0 || lot <= 0.0) return
        val sl = pendingSlText.trim().toDoubleOrNull() ?: 0.0
        val tp = pendingTpText.trim().toDoubleOrNull() ?: 0.0
        val id = "P-${System.currentTimeMillis().toString().takeLast(6)}"
        pendingOrders = pendingOrders + DemoPendingOrder(
            id = id, symbol = selectedSymbol, type = pendingType, lot = lot,
            price = price, sl = sl, tp = tp, expiry = pendingExpiryText.trim().ifBlank { "GTC" },
        )
        showPendingTicket = false
        notice = "$pendingType $selectedSymbol placed at ${fmt(price)}"
        appendLog("PENDING $pendingType $selectedSymbol ${String.format(Locale.US, "%.2f", lot)} @ ${fmt(price)}")
    }

    fun deletePending(order: DemoPendingOrder) {
        pendingOrders = pendingOrders.filterNot { it.id == order.id }
        notice = "Deleted pending ${order.type} ${order.symbol}"
        appendLog("DELETE PENDING ${order.type} ${order.symbol} ${order.id}")
        pendingMenu = null
    }

    fun updatePending(order: DemoPendingOrder, newPrice: Double, newLot: Double, newSl: Double, newTp: Double, newExpiry: String) {
        pendingOrders = pendingOrders.map {
            if (it.id == order.id) it.copy(price = newPrice, lot = newLot, sl = newSl, tp = newTp, expiry = newExpiry)
            else it
        }
        notice = "Modified pending ${order.type} ${order.symbol} @ ${fmt(newPrice)}"
        appendLog("MODIFY PENDING ${order.type} ${order.symbol} ${order.id} @ ${fmt(newPrice)}")
        pendingModify = null
    }

    fun pendingTriggered(order: DemoPendingOrder, current: Double): Boolean {
        if (order.expiry != "GTC") {
            val expiryMs = runCatching {
                java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).parse(order.expiry)?.time
            }.getOrNull()
            if (expiryMs != null && expiryMs < nowMs) return false
        }
        return pendingOrderTriggers(order.type, current, order.price)
    }

    LaunchedEffect(tick, pendingOrders, positions) {
        if (pendingOrders.isEmpty()) return@LaunchedEffect
        val remaining = mutableListOf<DemoPendingOrder>()
        pendingOrders.forEach { order ->
            val current = priceFor(order.symbol)
            val expired = order.expiry != "GTC" && runCatching {
                java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).parse(order.expiry)?.time
            }.getOrNull()?.let { it < nowMs } == true
            when {
                expired -> {
                    notice = "Expired pending ${order.type} ${order.symbol}"
                    appendLog("EXPIRED PENDING ${order.type} ${order.symbol} ${order.id}")
                }
                pendingTriggered(order, current) -> {
                    val side = if (order.type.startsWith("BUY")) "BUY" else "SELL"
                    positions = positions + DemoPosition(
                        id = "D-${System.currentTimeMillis().toString().takeLast(6)}",
                        symbol = order.symbol, side = side, lot = order.lot,
                        open = order.price, sl = order.sl, tp = order.tp,
                    )
                    notice = "Pending ${order.type} ${order.symbol} triggered → ${side} position"
                    appendLog("TRIGGER ${order.type} ${order.symbol} ${order.id} → ${side} @ ${fmt(order.price)}")
                }
                else -> remaining += order
            }
        }
        if (remaining.size != pendingOrders.size) pendingOrders = remaining
    }

    val totalProfit = positions.sumOf { profitOf(it) }
    val equity = balance + totalProfit
    val margin = positions.sumOf { marginOf(it) }
    val freeMargin = equity - margin
    val marginLevel = if (margin > 0.0) equity / margin * 100.0 else 0.0
    val liveCount = positions.count { isLive(it.symbol) }

    Card(
        modifier = modifier.fillMaxWidth().testTag("mt5_board_panel"),
        colors = CardDefaults.cardColors(containerColor = DarkSurface),
        shape = RoundedCornerShape(10.dp),
    ) {
        Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(tr("DEMO BOARD", "TABLEAU DÉMO", "TABLERO DEMO"), color = ElectricCyan, fontSize = 13.sp, fontWeight = FontWeight.Black)
                    Text(
                        tr("LOCAL SIMULATION · no broker order is sent", "SIMULATION LOCALE · aucun ordre courtier envoyé", "SIMULACIÓN LOCAL · no se envía orden al bróker"),
                        color = WarningAmber, fontSize = 9.sp,
                    )
                }
                Text(
                    if (liveCount > 0) tr("LIVE PRICES", "PRIX LIVE", "PRECIOS LIVE") else tr("MOCK PRICES", "PRIX MOCK", "PRECIOS MOCK"),
                    color = if (liveCount > 0) ProfitGreen else WarningAmber,
                    fontSize = 9.sp, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace,
                    modifier = Modifier.testTag("mt5_board_price_source"),
                )
            }

            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                BoardMetric(tr("BALANCE", "SOLDE", "SALDO"), money(balance), TextPrimary, "board_balance")
                BoardMetric(tr("EQUITY", "ÉQUITÉ", "CAPITAL"), money(equity), TextPrimary, "board_equity")
                BoardMetric(tr("MARGIN", "MARGE", "MARGEN"), money(margin), TextPrimary, "board_margin")
                BoardMetric(tr("FREE MARGIN", "MARGE LIBRE", "MARGEN LIBRE"), money(freeMargin), TextPrimary, "board_free_margin")
                BoardMetric(tr("MARGIN LEVEL", "NIVEAU DE MARGE", "NIVEL DE MARGEN"), if (margin > 0.0) String.format(Locale.US, "%.2f%%", marginLevel) else "—", if (margin > 0.0) ProfitGreen else TextSecondary, "board_margin_level")
            }

            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                listOf("EURUSD", "BTCUSD", "XAUUSD").forEach { symbol ->
                    FilterChip(
                        selected = selectedSymbol == symbol,
                        onClick = { selectedSymbol = symbol },
                        label = { Text(symbol, fontSize = 9.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace) },
                        modifier = Modifier.testTag("board_symbol_$symbol"),
                    )
                }
                TextButton(onClick = { tradeLot = (tradeLot - 0.01).coerceAtLeast(0.01) }, modifier = Modifier.testTag("board_lot_minus")) { Text("−", fontSize = 18.sp) }
                Text(String.format(Locale.US, "%.2f", tradeLot), color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace, modifier = Modifier.testTag("board_lot_value"))
                TextButton(onClick = { tradeLot = (tradeLot + 0.01).coerceAtMost(10.0) }, modifier = Modifier.testTag("board_lot_plus")) { Text("+", fontSize = 18.sp) }
                Text("${fmt(priceFor(selectedSymbol))} ${if (isLive(selectedSymbol)) "LIVE" else "MOCK"}", color = TextSecondary, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { addPosition("BUY") },
                    modifier = Modifier.weight(1f).height(46.dp).testTag("board_buy"),
                    colors = ButtonDefaults.buttonColors(containerColor = ProfitGreen, contentColor = Color.Black),
                ) { Text(tr("BUY", "ACHETER", "COMPRAR"), fontWeight = FontWeight.Black) }
                Button(
                    onClick = { addPosition("SELL") },
                    modifier = Modifier.weight(1f).height(46.dp).testTag("board_sell"),
                    colors = ButtonDefaults.buttonColors(containerColor = LossRed, contentColor = Color.White),
                ) { Text(tr("SELL", "VENDRE", "VENDER"), fontWeight = FontWeight.Black) }
            }
            Button(
                onClick = { openPendingTicket() },
                modifier = Modifier.fillMaxWidth().height(40.dp).testTag("board_pending"),
                colors = ButtonDefaults.buttonColors(containerColor = DarkSurfaceVariant, contentColor = ElectricCyan),
            ) { Text(tr("PENDING ORDER", "ORDRE EN ATTENTE", "ORDEN PENDIENTE"), fontWeight = FontWeight.Black, fontSize = 11.sp) }

            Text(
                tr("POSITIONS", "POSITIONS", "POSICIONES") + " (${positions.size}) · " +
                    tr("long-press a row for Close / Modify / Partial Close", "appui long pour Fermer / Modifier / Clôture partielle", "mantén pulsado para Cerrar / Modificar / Cierre parcial"),
                color = TextSecondary, fontSize = 9.sp,
            )

            if (positions.isEmpty()) {
                Text(tr("No open positions. Tap BUY or SELL to create a local demo position.", "Aucune position. Appuyez sur ACHETER ou VENDRE.", "Sin posiciones. Pulsa COMPRAR o VENDER."), color = TextMuted, fontSize = 10.sp)
            } else {
                Column(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                    Row(Modifier.width(850.dp).background(DarkSurfaceVariant).padding(vertical = 5.dp)) {
                        BoardCell(tr("SYMBOL", "SYMBOLE", "SÍMBOLO"), 82)
                        BoardCell(tr("SIDE", "SENS", "LADO"), 52)
                        BoardCell(tr("LOT", "LOT", "LOTE"), 52)
                        BoardCell(tr("OPEN", "OUVERTURE", "APERTURA"), 88)
                        BoardCell(tr("CURRENT", "ACTUEL", "ACTUAL"), 88)
                        BoardCell("SL", 88)
                        BoardCell("TP", 88)
                        BoardCell(tr("SWAP", "SWAP", "SWAP"), 58)
                        BoardCell(tr("PROFIT", "PROFIT", "BENEFICIO"), 88)
                    }
                    positions.forEachIndexed { index, position ->
                        val pnl = profitOf(position)
                        Row(
                            Modifier.width(850.dp)
                                .background(if (index % 2 == 0) DarkSurface else DarkSurfaceVariant.copy(alpha = 0.55f))
                                .pointerInput(position.id) {
                                    detectTapGestures(onLongPress = { menuPosition = position })
                                }
                                .padding(vertical = 7.dp)
                                .testTag("board_position_${position.id}"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            BoardCell(position.symbol, 82, TextPrimary, FontWeight.Bold)
                            BoardCell(position.side, 52, if (position.side == "BUY") ProfitGreen else LossRed, FontWeight.Bold)
                            BoardCell(String.format(Locale.US, "%.2f", position.lot), 52)
                            BoardCell(fmt(position.open), 88)
                            BoardCell(fmt(priceFor(position.symbol)), 88, if (isLive(position.symbol)) ProfitGreen else WarningAmber)
                            BoardCell(fmt(position.sl), 88, LossRed)
                            BoardCell(fmt(position.tp), 88, ProfitGreen)
                            BoardCell(String.format(Locale.US, "%.2f", position.swap), 58)
                            BoardCell(money(pnl), 88, if (pnl >= 0.0) ProfitGreen else LossRed, FontWeight.Bold)
                        }
                    }
                }
            }

            Text(
                tr("ORDERS", "ORDRES", "ÓRDENES") + " (${pendingOrders.size}) · " +
                    tr("long-press for Delete / Modify", "appui long pour Supprimer / Modifier", "mantén pulsado para Borrar / Modificar"),
                color = TextSecondary, fontSize = 9.sp,
            )
            if (pendingOrders.isEmpty()) {
                Text(tr("No pending orders.", "Aucun ordre en attente.", "Sin órdenes pendientes."), color = TextMuted, fontSize = 10.sp)
            } else {
                Column(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                    Row(Modifier.width(850.dp).background(DarkSurfaceVariant).padding(vertical = 5.dp)) {
                        BoardCell(tr("TYPE", "TYPE", "TIPO"), 130)
                        BoardCell(tr("SYMBOL", "SYMBOLE", "SÍMBOLO"), 82)
                        BoardCell(tr("PRICE", "PRIX", "PRECIO"), 92)
                        BoardCell(tr("LOT", "LOT", "LOTE"), 52)
                        BoardCell("SL", 88)
                        BoardCell("TP", 88)
                        BoardCell(tr("EXPIRY", "EXPIRATION", "VENCE"), 130)
                        BoardCell(tr("CURRENT", "ACTUEL", "ACTUAL"), 88)
                    }
                    pendingOrders.forEachIndexed { index, order ->
                        Row(
                            Modifier.width(850.dp)
                                .background(if (index % 2 == 0) DarkSurface else DarkSurfaceVariant.copy(alpha = 0.55f))
                                .pointerInput(order.id) { detectTapGestures(onLongPress = { pendingMenu = order }) }
                                .padding(vertical = 7.dp)
                                .testTag("board_pending_${order.id}"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            BoardCell(order.type, 130, ElectricCyan, FontWeight.Bold)
                            BoardCell(order.symbol, 82, TextPrimary)
                            BoardCell(fmt(order.price), 92)
                            BoardCell(String.format(Locale.US, "%.2f", order.lot), 52)
                            BoardCell(if (order.sl > 0.0) fmt(order.sl) else "—", 88, LossRed)
                            BoardCell(if (order.tp > 0.0) fmt(order.tp) else "—", 88, ProfitGreen)
                            BoardCell(order.expiry, 130)
                            BoardCell(fmt(priceFor(order.symbol)), 88, if (isLive(order.symbol)) ProfitGreen else WarningAmber)
                        }
                    }
                }
            }

            notice?.let { Text(it, color = ProfitGreen, fontSize = 10.sp, modifier = Modifier.testTag("board_notice")) }

            Card(colors = CardDefaults.cardColors(containerColor = DarkSurfaceVariant), shape = RoundedCornerShape(6.dp)) {
                Column(Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(tr("DEMO LOG", "JOURNAL DÉMO", "REGISTRO DEMO"), color = ElectricCyan, fontSize = 9.sp, fontWeight = FontWeight.Black)
                    logLines.take(5).forEach { Text(it, color = TextSecondary, fontSize = 9.sp, fontFamily = FontFamily.Monospace) }
                }
            }
        }
    }

    menuPosition?.let { position ->
        AlertDialog(
            onDismissRequest = { menuPosition = null },
            title = { Text("${position.symbol} · ${position.side} · ${String.format(Locale.US, "%.2f", position.lot)}", fontWeight = FontWeight.Black) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(tr("Open", "Ouverture", "Apertura") + " ${fmt(position.open)} · " + tr("Current", "Actuel", "Actual") + " ${fmt(priceFor(position.symbol))}", color = TextSecondary, fontSize = 11.sp)
                    Text("P/L ${money(profitOf(position))}", color = if (profitOf(position) >= 0.0) ProfitGreen else LossRed, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    Button(onClick = { closePosition(position) }, modifier = Modifier.fillMaxWidth().testTag("board_menu_close"), colors = ButtonDefaults.buttonColors(containerColor = LossRed)) { Text(tr("CLOSE", "FERMER", "CERRAR")) }
                    Button(onClick = { modifyPosition = position; menuPosition = null }, modifier = Modifier.fillMaxWidth().testTag("board_menu_modify"), colors = ButtonDefaults.buttonColors(containerColor = ElectricCyan, contentColor = Color.Black)) { Text(tr("MODIFY SL/TP", "MODIFIER SL/TP", "MODIFICAR SL/TP")) }
                    Button(onClick = { partialPosition = position; menuPosition = null }, modifier = Modifier.fillMaxWidth().testTag("board_menu_partial"), colors = ButtonDefaults.buttonColors(containerColor = WarningAmber, contentColor = Color.Black)) { Text(tr("PARTIAL CLOSE", "CLÔTURE PARTIELLE", "CIERRE PARCIAL")) }
                }
            },
            confirmButton = { TextButton(onClick = { menuPosition = null }) { Text(tr("CANCEL", "ANNULER", "CANCELAR")) } },
        )
    }

    modifyPosition?.let { position ->
        var slText by remember(position.id) { mutableStateOf(fmt(position.sl)) }
        var tpText by remember(position.id) { mutableStateOf(fmt(position.tp)) }
        val sl = slText.toDoubleOrNull()
        val tp = tpText.toDoubleOrNull()
        val valid = sl != null && tp != null && sl > 0.0 && tp > 0.0
        AlertDialog(
            onDismissRequest = { modifyPosition = null },
            title = { Text("${tr("MODIFY", "MODIFIER", "MODIFICAR")} ${position.symbol}", fontWeight = FontWeight.Black) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${tr("Entry", "Entrée", "Entrada")} ${fmt(position.open)} · ${tr("Current", "Actuel", "Actual")} ${fmt(priceFor(position.symbol))}", color = TextSecondary, fontSize = 11.sp)
                    OutlinedTextField(value = slText, onValueChange = { slText = it }, label = { Text("SL") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth().testTag("board_modify_sl"))
                    OutlinedTextField(value = tpText, onValueChange = { tpText = it }, label = { Text("TP") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth().testTag("board_modify_tp"))
                }
            },
            confirmButton = { TextButton(enabled = valid, onClick = { if (sl != null && tp != null) modifyPosition(position, sl, tp) }, modifier = Modifier.testTag("board_modify_confirm")) { Text(tr("SAVE", "ENREGISTRER", "GUARDAR")) } },
            dismissButton = { TextButton(onClick = { modifyPosition = null }) { Text(tr("CANCEL", "ANNULER", "CANCELAR")) } },
        )
    }

    partialPosition?.let { position ->
        var lotText by remember(position.id) { mutableStateOf(String.format(Locale.US, "%.2f", position.lot / 2.0)) }
        val lot = lotText.toDoubleOrNull()
        val valid = lot != null && lot > 0.0 && lot < position.lot
        AlertDialog(
            onDismissRequest = { partialPosition = null },
            title = { Text("${tr("PARTIAL CLOSE", "CLÔTURE PARTIELLE", "CIERRE PARCIAL")} ${position.symbol}", fontWeight = FontWeight.Black) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${tr("Open lot", "Lot ouvert", "Lote abierto")} ${String.format(Locale.US, "%.2f", position.lot)}", color = TextSecondary, fontSize = 11.sp)
                    OutlinedTextField(value = lotText, onValueChange = { lotText = it }, label = { Text(tr("LOT TO CLOSE", "LOT À FERMER", "LOTE A CERRAR")) }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth().testTag("board_partial_lot"))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(0.25, 0.50, 0.75).forEach { fraction ->
                            TextButton(onClick = { lotText = String.format(Locale.US, "%.2f", position.lot * fraction) }, modifier = Modifier.weight(1f)) { Text("${(fraction * 100).toInt()}%", fontSize = 10.sp) }
                        }
                    }
                }
            },
            confirmButton = { TextButton(enabled = valid, onClick = { if (lot != null) partialClose(position, lot) }, modifier = Modifier.testTag("board_partial_confirm")) { Text(tr("CLOSE", "FERMER", "CERRAR")) } },
            dismissButton = { TextButton(onClick = { partialPosition = null }) { Text(tr("CANCEL", "ANNULER", "CANCELAR")) } },
        )
    }

    if (showPendingTicket) {
        val price = pendingPriceText.toDoubleOrNull()
        val lot = pendingLotText.toDoubleOrNull()
        val valid = price != null && price > 0.0 && lot != null && lot > 0.0
        AlertDialog(
            onDismissRequest = { showPendingTicket = false },
            title = { Text(tr("PENDING ORDER", "ORDRE EN ATTENTE", "ORDEN PENDIENTE"), fontWeight = FontWeight.Black) },
            text = {
                Column(Modifier.height(420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("$selectedSymbol · ${fmt(priceFor(selectedSymbol))}", color = TextSecondary, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        pendingOrderTypes.forEach { type ->
                            FilterChip(
                                selected = pendingType == type,
                                onClick = { pendingType = type },
                                label = { Text(type.replace("_", " "), fontSize = 8.sp, fontWeight = FontWeight.Bold) },
                                modifier = Modifier.testTag("pending_type_$type"),
                            )
                        }
                    }
                    OutlinedTextField(value = pendingPriceText, onValueChange = { pendingPriceText = it }, label = { Text(tr("PRICE", "PRIX", "PRECIO")) }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth().testTag("pending_price"))
                    OutlinedTextField(value = pendingExpiryText, onValueChange = { pendingExpiryText = it }, label = { Text(tr("EXPIRY (GTC or yyyy-MM-dd HH:mm)", "EXPIRATION (GTC ou aaaa-MM-jj HH:mm)", "VENCE (GTC o aaaa-MM-dd HH:mm)")) }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("pending_expiry"))
                    OutlinedTextField(value = pendingLotText, onValueChange = { pendingLotText = it }, label = { Text(tr("VOLUME / LOT", "VOLUME / LOT", "VOLUMEN / LOTE")) }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth().testTag("pending_lot"))
                    OutlinedTextField(value = pendingSlText, onValueChange = { pendingSlText = it }, label = { Text("SL") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth().testTag("pending_sl"))
                    OutlinedTextField(value = pendingTpText, onValueChange = { pendingTpText = it }, label = { Text("TP") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth().testTag("pending_tp"))
                }
            },
            confirmButton = { TextButton(enabled = valid, onClick = { addPendingOrder() }, modifier = Modifier.testTag("pending_place")) { Text(tr("PLACE ORDER", "PLACER L'ORDRE", "COLOCAR ORDEN")) } },
            dismissButton = { TextButton(onClick = { showPendingTicket = false }) { Text(tr("CANCEL", "ANNULER", "CANCELAR")) } },
        )
    }

    pendingMenu?.let { order ->
        AlertDialog(
            onDismissRequest = { pendingMenu = null },
            title = { Text("${order.type.replace("_", " ")} · ${order.symbol}", fontWeight = FontWeight.Black) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${tr("Price", "Prix", "Precio")} ${fmt(order.price)} · ${tr("Lot", "Lot", "Lote")} ${String.format(Locale.US, "%.2f", order.lot)}", color = TextSecondary, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                    Text("${tr("Current", "Actuel", "Actual")} ${fmt(priceFor(order.symbol))} · ${tr("Expiry", "Expiration", "Vence")} ${order.expiry}", color = TextSecondary, fontSize = 10.sp)
                    Button(onClick = { deletePending(order) }, modifier = Modifier.fillMaxWidth().testTag("pending_menu_delete"), colors = ButtonDefaults.buttonColors(containerColor = LossRed)) { Text(tr("DELETE", "SUPPRIMER", "BORRAR")) }
                    Button(onClick = { pendingModify = order; pendingMenu = null }, modifier = Modifier.fillMaxWidth().testTag("pending_menu_modify"), colors = ButtonDefaults.buttonColors(containerColor = ElectricCyan, contentColor = Color.Black)) { Text(tr("MODIFY", "MODIFIER", "MODIFICAR")) }
                }
            },
            confirmButton = { TextButton(onClick = { pendingMenu = null }) { Text(tr("CANCEL", "ANNULER", "CANCELAR")) } },
        )
    }

    pendingModify?.let { order ->
        var priceText by remember(order.id) { mutableStateOf(fmt(order.price)) }
        var lotText by remember(order.id) { mutableStateOf(String.format(Locale.US, "%.2f", order.lot)) }
        var slText by remember(order.id) { mutableStateOf(if (order.sl > 0.0) fmt(order.sl) else "") }
        var tpText by remember(order.id) { mutableStateOf(if (order.tp > 0.0) fmt(order.tp) else "") }
        var expiryText by remember(order.id) { mutableStateOf(order.expiry) }
        val price = priceText.toDoubleOrNull()
        val lot = lotText.toDoubleOrNull()
        val valid = price != null && price > 0.0 && lot != null && lot > 0.0
        AlertDialog(
            onDismissRequest = { pendingModify = null },
            title = { Text("${tr("MODIFY", "MODIFIER", "MODIFICAR")} ${order.type.replace("_", " ")}", fontWeight = FontWeight.Black) },
            text = {
                Column(Modifier.height(360.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(value = priceText, onValueChange = { priceText = it }, label = { Text(tr("PRICE", "PRIX", "PRECIO")) }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth().testTag("pending_modify_price"))
                    OutlinedTextField(value = lotText, onValueChange = { lotText = it }, label = { Text(tr("VOLUME / LOT", "VOLUME / LOT", "VOLUMEN / LOTE")) }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth().testTag("pending_modify_lot"))
                    OutlinedTextField(value = slText, onValueChange = { slText = it }, label = { Text("SL") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = tpText, onValueChange = { tpText = it }, label = { Text("TP") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = expiryText, onValueChange = { expiryText = it }, label = { Text(tr("EXPIRY", "EXPIRATION", "VENCE")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = { TextButton(enabled = valid, onClick = { if (price != null && lot != null) updatePending(order, price, lot, slText.toDoubleOrNull() ?: 0.0, tpText.toDoubleOrNull() ?: 0.0, expiryText.ifBlank { "GTC" }) }, modifier = Modifier.testTag("pending_modify_confirm")) { Text(tr("SAVE", "ENREGISTRER", "GUARDAR")) } },
            dismissButton = { TextButton(onClick = { pendingModify = null }) { Text(tr("CANCEL", "ANNULER", "CANCELAR")) } },
        )
    }
}

@Composable
private fun BoardMetric(label: String, value: String, color: Color, tag: String) {
    Column(
        Modifier.width(116.dp).background(DarkSurfaceVariant, RoundedCornerShape(6.dp)).padding(8.dp).testTag(tag),
    ) {
        Text(label, color = TextMuted, fontSize = 8.sp, fontWeight = FontWeight.Bold)
        Text(value, color = color, fontSize = 16.sp, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun BoardCell(
    value: String,
    widthDp: Int,
    color: Color = TextSecondary,
    weight: FontWeight = FontWeight.Normal,
) {
    Text(
        value,
        modifier = Modifier.width(widthDp.dp).padding(horizontal = 4.dp),
        color = color,
        fontSize = 9.sp,
        fontWeight = weight,
        fontFamily = FontFamily.Monospace,
        textAlign = TextAlign.End,
        maxLines = 1,
    )
}

private fun fmt(value: Double): String = when {
    value >= 1_000.0 -> String.format(Locale.US, "%.2f", value)
    value >= 100.0 -> String.format(Locale.US, "%.2f", value)
    value >= 1.0 -> String.format(Locale.US, "%.5f", value)
    else -> String.format(Locale.US, "%.5f", value)
}

private fun money(value: Double): String = String.format(Locale.US, "%,.2f", value)
