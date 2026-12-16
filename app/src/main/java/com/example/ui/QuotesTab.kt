package com.example.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ui.theme.CardBorder
import com.example.ui.theme.DarkBackground
import com.example.ui.theme.DarkSurface
import com.example.ui.theme.DarkSurfaceVariant
import com.example.ui.theme.ElectricCyan
import com.example.ui.theme.LossRed
import com.example.ui.theme.ProfitGreen
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.WarningAmber
import java.util.Locale

/** The six MT5 default pairs a fresh install shows. */
internal val mt5DefaultQuotes = listOf("EUR/USD", "GBP/USD", "USD/JPY", "XAU/USD", "BTC/USD", "ETH/USD")

private val quoteCatalog = listOf(
    "EUR/USD", "GBP/USD", "USD/JPY", "USD/CHF", "AUD/USD", "USD/CAD", "NZD/USD",
    "EUR/GBP", "EUR/JPY", "GBP/JPY", "AUD/JPY", "EUR/AUD", "EUR/CAD", "EUR/CHF",
    "GBP/CHF", "GBP/AUD", "GBP/CAD", "CAD/JPY", "CHF/JPY", "USD/TRY", "USD/ZAR",
    "USD/MXN", "USD/SGD", "EUR/TRY", "GBP/NZD",
    "XAU/USD", "XAG/USD", "XPT/USD", "XPD/USD", "USOIL", "UKOIL", "NATGAS",
    "SPX500", "NAS100", "DJ30", "FTSE100", "DAX40",
    "BTC/USD", "ETH/USD", "BNB/USD", "SOL/USD", "XRP/USD"
)

internal fun quoteDigitsFor(symbol: String): Int {
    val s = symbol.uppercase(Locale.ROOT)
    return when {
        s.contains("JPY") -> 3
        s.startsWith("XAU") || s.startsWith("XAG") || s.startsWith("BTC") || s.startsWith("ETH") -> 2
        s in setOf("US30", "US100", "SPX500", "NAS100", "DJ30", "FTSE100", "DAX40") -> 2
        s.startsWith("XRP") || s.startsWith("SOL") -> 4
        else -> 5
    }
}

internal fun formatQuotePrice(value: Double, symbol: String): String =
    String.format(Locale.US, "%.${quoteDigitsFor(symbol)}f", value)

@Composable
fun QuotesTab(viewModel: DestinedFXViewModel, onOpenLogin: () -> Unit = {}) {
    val watchlist by viewModel.quotesWatchlist.collectAsStateWithLifecycle()
    // Quotes show the authenticated MT5 quote when one is fresh, otherwise the public
    // live feed. Both are real feeds; the row always says which one supplied the price.
    val tickers by viewModel.tickers.collectAsStateWithLifecycle()
    val snapshot by viewModel.managedMt5BridgeSnapshot.collectAsStateWithLifecycle()
    val brokerConnected = snapshot?.connected == true
    var search by remember { mutableStateOf("") }
    var sortMode by remember { mutableStateOf("DEFAULT") }
    var actionSymbol by remember { mutableStateOf<String?>(null) }
    var detailSymbol by remember { mutableStateOf<String?>(null) }
    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }

    LaunchedEffect(Unit) {
        while (true) {
            nowMs = System.currentTimeMillis()
            kotlinx.coroutines.delay(1_000L)
        }
    }

    // Last seen ask per symbol, used only to colour a price that moved up or down.
    val lastAsk = remember { mutableStateMapOf<String, Double>() }
    val direction = remember { mutableStateMapOf<String, Int>() }
    LaunchedEffect(tickers) {
        tickers.forEach { (symbol, ticker) ->
            val ask = ticker.ask?.takeIf { it.isFinite() && it > 0.0 } ?: return@forEach
            val previous = lastAsk[symbol]
            if (previous != null && ask != previous) direction[symbol] = if (ask > previous) 1 else -1
            lastAsk[symbol] = ask
        }
    }

    val query = search.trim().uppercase(Locale.ROOT).replace("/", "").replace(" ", "")
    val matches = remember(query) {
        if (query.isEmpty()) emptyList()
        else quoteCatalog.filter { it.uppercase(Locale.ROOT).replace("/", "").contains(query) }
    }
    val displayWatchlist = remember(watchlist, tickers, sortMode) {
        when (sortMode) {
            "SYMBOL" -> watchlist.sorted()
            "CHANGE" -> watchlist.sortedByDescending { tickers[it]?.takeIf { t -> t.hasVerifiedChange }?.changePercent ?: Double.NEGATIVE_INFINITY }
            else -> watchlist
        }
    }

    Column(Modifier.fillMaxSize().background(DarkBackground).testTag("quotes_tab")) {
        OutlinedTextField(
            value = search,
            onValueChange = { search = it },
            label = { Text("Search pair") },
            placeholder = { Text("Type a pair, for example EURUSD") },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = "Search") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp)
                .testTag("quote_search_field")
        )

        // MT5 quote table header. Tap the sort icon to cycle the real rows.
        Row(
            Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("SYMBOL", color = TextMuted, fontSize = 9.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1.5f))
            Text("BID", color = TextMuted, fontSize = 9.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f), textAlign = TextAlign.End)
            Text("ASK", color = TextMuted, fontSize = 9.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f), textAlign = TextAlign.End)
            Text("CHANGE", color = TextMuted, fontSize = 9.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1.1f), textAlign = TextAlign.End)
            IconButton(
                onClick = {
                    sortMode = when (sortMode) {
                        "DEFAULT" -> "SYMBOL"
                        "SYMBOL" -> "CHANGE"
                        else -> "DEFAULT"
                    }
                },
                modifier = Modifier.size(28.dp).testTag("quotes_sort_button")
            ) {
                Icon(Icons.Default.SwapVert, contentDescription = "Sort quotes", tint = ElectricCyan, modifier = Modifier.size(18.dp))
            }
        }
        HorizontalDivider(color = CardBorder)

        if (query.isNotEmpty()) {
            // Search result list. Tap a row to add or remove it from the list.
            if (matches.isEmpty()) {
                Text(
                    "No pair found for \"${search.trim()}\".",
                    color = TextSecondary, fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 16.dp)
                )
            } else {
                LazyColumn(Modifier.fillMaxSize().testTag("quote_search_results")) {
                    items(matches, key = { it }) { symbol ->
                        val inList = symbol in watchlist
                        Row(
                            Modifier.fillMaxWidth().background(DarkSurface)
                                .clickable {
                                    if (inList) viewModel.removeQuoteSymbol(symbol)
                                    else viewModel.addQuoteSymbol(symbol)
                                }
                                .padding(horizontal = 14.dp, vertical = 12.dp)
                                .testTag("quote_search_row_$symbol"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(symbol, color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    if (inList) "Added" else "Add",
                                    color = if (inList) ProfitGreen else ElectricCyan,
                                    fontSize = 11.sp, fontWeight = FontWeight.Bold
                                )
                                Icon(
                                    if (inList) Icons.Default.Check else Icons.Default.Add,
                                    contentDescription = if (inList) "Remove pair" else "Add pair",
                                    tint = if (inList) ProfitGreen else ElectricCyan,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                        HorizontalDivider(color = CardBorder)
                    }
                }
            }
            return@Column
        }

        val anyLive = watchlist.any { symbol ->
            val t = tickers[symbol] ?: tickers[symbol.replace("/", "")]
            t?.let { it.bid != null && it.ask != null && it.isLive && nowMs - it.lastUpdateMillis in 0..15_000L } == true
        }
        if (!anyLive) {
            Text(
                "No connection / stale quotes. Prices stay blank until a real feed answers.",
                color = WarningAmber, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                    .testTag("quotes_connecting")
            )
        }

        LazyColumn(Modifier.fillMaxSize().testTag("quotes_list")) {
            items(displayWatchlist, key = { it }) { symbol ->
                val ticker = tickers[symbol] ?: tickers[symbol.replace("/", "")]
                val bid = ticker?.bid?.takeIf { it.isFinite() && it > 0.0 }
                val ask = ticker?.ask?.takeIf { it.isFinite() && it > 0.0 }
                val ageMs = ticker?.lastUpdateMillis?.let { nowMs - it } ?: Long.MAX_VALUE
                val live = bid != null && ask != null && ask >= bid && ageMs in 0..15_000L
                val spread = if (ask != null && bid != null) ask - bid else null
                val change = ticker?.takeIf { it.hasVerifiedChange && it.changePercent.isFinite() }?.changePercent
                val move = direction[symbol] ?: 0
                val priceColor = when {
                    !live -> TextSecondary
                    move > 0 -> ProfitGreen
                    move < 0 -> LossRed
                    else -> TextPrimary
                }
                val source = if (ticker?.source == "MT5_TERMINAL") "MT5" else "PUBLIC"
                val ageLabel = when {
                    ticker == null -> "No connection"
                    ageMs !in 0..15_000L -> "STALE"
                    ageMs < 1_000L -> "now"
                    else -> "${ageMs / 1_000L}s"
                }
                Row(
                    Modifier.fillMaxWidth().background(DarkSurface)
                        .pointerInput(symbol) {
                            detectTapGestures(
                                onTap = { viewModel.selectQuoteSymbol(symbol) },
                                onLongPress = { actionSymbol = symbol }
                            )
                        }
                        .padding(horizontal = 14.dp, vertical = 11.dp)
                        .testTag("quote_row_$symbol"),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1.5f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(symbol, color = TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        Text(
                            (spread?.let { "spread ${formatQuotePrice(it, symbol)}" } ?: "no quote") +
                                " · $source · $ageLabel",
                            color = if (live) TextMuted else WarningAmber,
                            fontSize = 9.sp, fontFamily = FontFamily.Monospace
                        )
                    }
                    Text(
                        bid?.let { formatQuotePrice(it, symbol) } ?: "—",
                        color = priceColor, fontSize = 15.sp, fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace, textAlign = TextAlign.End,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        ask?.let { formatQuotePrice(it, symbol) } ?: "—",
                        color = priceColor, fontSize = 15.sp, fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace, textAlign = TextAlign.End,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        change?.let { String.format(Locale.US, "%+.2f%%", it) } ?: "—",
                        color = when {
                            change == null -> TextSecondary
                            change > 0.0 -> ProfitGreen
                            change < 0.0 -> LossRed
                            else -> TextPrimary
                        },
                        fontSize = 11.sp, fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace, textAlign = TextAlign.End,
                        modifier = Modifier.weight(1.1f)
                    )
                }
                HorizontalDivider(color = CardBorder)
            }
            if (!brokerConnected) {
                item {
                    Box(
                        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp)
                            .clickable { onOpenLogin() }.testTag("quotes_open_login")
                    ) {
                        Text(
                            "Public live prices. Tap Trade to log in for your real balance.",
                            color = TextSecondary, fontSize = 11.sp
                        )
                    }
                }
            }
        }
    }

    actionSymbol?.let { symbol ->
        val ticker = tickers[symbol] ?: tickers[symbol.replace("/", "")]
        AlertDialog(
            onDismissRequest = { actionSymbol = null },
            title = { Text(symbol, fontWeight = FontWeight.Black) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Bid ${ticker?.bid?.let { formatQuotePrice(it, symbol) } ?: "—"} · Ask ${ticker?.ask?.let { formatQuotePrice(it, symbol) } ?: "—"}", fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                    Text("Source ${if (ticker?.source == "MT5_TERMINAL") "MT5 terminal" else "public feed"}", fontSize = 11.sp, color = TextSecondary)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TextButton(onClick = {
                            actionSymbol = null
                            viewModel.selectBotTicker(symbol)
                            viewModel.selectScreen(DestinedFXScreen.Bot)
                        }) { Text("TRADE") }
                        TextButton(onClick = {
                            actionSymbol = null
                            viewModel.selectQuoteSymbol(symbol)
                        }) { Text("CHART") }
                        TextButton(onClick = {
                            detailSymbol = symbol
                            actionSymbol = null
                        }) { Text("DETAILS") }
                    }
                    TextButton(onClick = {
                        viewModel.removeQuoteSymbol(symbol)
                        actionSymbol = null
                    }) {
                        Icon(Icons.Default.Delete, contentDescription = null, tint = LossRed, modifier = Modifier.size(16.dp))
                        Text(" REMOVE FROM WATCHLIST", color = LossRed, fontSize = 11.sp)
                    }
                }
            },
            confirmButton = { TextButton(onClick = { actionSymbol = null }) { Text("CLOSE") } }
        )
    }

    detailSymbol?.let { symbol ->
        val ticker = tickers[symbol] ?: tickers[symbol.replace("/", "")]
        val bid = ticker?.bid
        val ask = ticker?.ask
        AlertDialog(
            onDismissRequest = { detailSymbol = null },
            title = { Text("$symbol details", fontWeight = FontWeight.Black) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Bid: ${bid?.let { formatQuotePrice(it, symbol) } ?: "—"}", fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                    Text("Ask: ${ask?.let { formatQuotePrice(it, symbol) } ?: "—"}", fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                    Text("Spread: ${if (bid != null && ask != null) formatQuotePrice(abs(ask - bid), symbol) else "—"}", fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                    Text("Change: ${ticker?.takeIf { it.hasVerifiedChange }?.changePercent?.let { String.format(Locale.US, "%+.2f%%", it) } ?: "—"}", fontSize = 12.sp)
                    Text("Last update: ${ticker?.lastUpdateMillis?.let { java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(java.util.Date(it)) } ?: "—"}", fontSize = 12.sp)
                    Text("Source: ${if (ticker?.source == "MT5_TERMINAL") "MT5 terminal" else "public feed"}", fontSize = 12.sp)
                    Text("State: ${if (ticker?.isLive == true) "live" else "stale / no connection"}", fontSize = 12.sp, color = if (ticker?.isLive == true) ProfitGreen else WarningAmber)
                }
            },
            confirmButton = { TextButton(onClick = { detailSymbol = null }) { Text("CLOSE") } }
        )
    }
}

private fun fmtMoney(value: Double?): String =
    if (value == null || !value.isFinite()) "—" else String.format(Locale.US, "%.2f", value)
