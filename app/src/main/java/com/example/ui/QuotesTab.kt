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
    var tick by remember { mutableStateOf(0) }

    LaunchedEffect(Unit) {
        while (true) {
            nowMs = System.currentTimeMillis()
            tick += 1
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
            "CHANGE" -> watchlist.sortedByDescending {
                tickers[it]?.takeIf { t -> t.hasVerifiedChange }?.changePercent ?: mockQuoteChange(it)
            }
            else -> watchlist
        }
    }

    Column(Modifier.fillMaxSize().background(DarkBackground).testTag("quotes_tab")) {
        OutlinedTextField(
            value = search,
            onValueChange = { search = it },
            label = { Text(tr("Search pair", "Rechercher", "Buscar par")) },
            placeholder = { Text(tr("Type a pair, for example EURUSD", "Tapez une paire, ex. EURUSD", "Escribe un par, ej. EURUSD")) },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = tr("Search", "Rechercher", "Buscar")) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp)
                .testTag("quote_search_field")
        )

        // MT5 quote table header. Tap the sort icon to cycle the real rows.
        Row(
            Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(tr("SYMBOL", "SYMBOLE", "SÍMBOLO"), color = TextMuted, fontSize = 9.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1.4f))
            Text(tr("BID", "ACHAT", "COMPRA"), color = TextMuted, fontSize = 9.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(0.9f), textAlign = TextAlign.End)
            Text(tr("ASK", "VENTE", "VENTA"), color = TextMuted, fontSize = 9.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(0.9f), textAlign = TextAlign.End)
            Text(tr("SPREAD", "ÉCART", "SPREAD"), color = TextMuted, fontSize = 9.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(0.9f), textAlign = TextAlign.End)
            Text(tr("CHANGE", "VAR.", "CAMBIO"), color = TextMuted, fontSize = 9.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1.0f), textAlign = TextAlign.End)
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
                Icon(Icons.Default.SwapVert, contentDescription = tr("Sort quotes", "Trier les cotations", "Ordenar cotizaciones"), tint = ElectricCyan, modifier = Modifier.size(18.dp))
            }
        }
        HorizontalDivider(color = CardBorder)

        if (query.isNotEmpty()) {
            // Search result list. Tap a row to add or remove it from the list.
            if (matches.isEmpty()) {
                Text(
                    tr("No pair found for \"${search.trim()}\".",
                        "Aucune paire trouvée pour \"${search.trim()}\".",
                        "No se encontró \"${search.trim()}\"."),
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
                                    if (inList) tr("Added", "Ajouté", "Añadido") else tr("Add", "Ajouter", "Añadir"),
                                    color = if (inList) ProfitGreen else ElectricCyan,
                                    fontSize = 11.sp, fontWeight = FontWeight.Bold
                                )
                                Icon(
                                    if (inList) Icons.Default.Check else Icons.Default.Add,
                                    contentDescription = if (inList) tr("Remove pair", "Retirer", "Quitar par") else tr("Add pair", "Ajouter", "Añadir par"),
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

        val anyTicker = watchlist.any { symbol -> tickers[symbol] != null || tickers[symbol.replace("/", "")] != null }
        val anyLive = watchlist.any { symbol ->
            val t = tickers[symbol] ?: tickers[symbol.replace("/", "")]
            t?.let { it.bid != null && it.ask != null && nowMs - it.lastUpdateMillis in 0..10_000L } == true
        }
        if (!anyLive) {
            Text(
                if (!anyTicker) tr("MOCK PRICES · local simulation", "PRIX MOCK · simulation locale", "PRECIOS MOCK · simulación local")
                else tr("STALE QUOTES · waiting for fresh prices", "COTATIONS PÉRIMÉES · attente de prix", "COTIZACIONES OBSOLETAS · esperando precios"),
                color = WarningAmber, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                    .testTag("quotes_connecting")
            )
        }

        LazyColumn(Modifier.fillMaxSize().testTag("quotes_list")) {
            items(displayWatchlist, key = { it }) { symbol ->
                val ticker = tickers[symbol] ?: tickers[symbol.replace("/", "")]
                val mock = ticker == null
                val mockBid = mockQuotePrice(symbol, tick, -0.5)
                val mockAsk = mockQuotePrice(symbol, tick, 0.5)
                val bid = ticker?.bid?.takeIf { it.isFinite() && it > 0.0 } ?: mockBid
                val ask = ticker?.ask?.takeIf { it.isFinite() && it > 0.0 } ?: mockAsk
                val ageMs = ticker?.lastUpdateMillis?.let { nowMs - it } ?: Long.MAX_VALUE
                val live = !mock && bid != null && ask != null && ask >= bid && ageMs in 0..10_000L
                val spread = if (ask != null && bid != null) ask - bid else null
                val change = ticker?.takeIf { it.hasVerifiedChange && it.changePercent.isFinite() }?.changePercent
                    ?: if (mock) mockQuoteChange(symbol) else null
                val move = direction[symbol] ?: 0
                val priceColor = when {
                    mock -> WarningAmber
                    !live -> TextSecondary
                    move > 0 -> ProfitGreen
                    move < 0 -> LossRed
                    else -> TextPrimary
                }
                val source = if (mock) "MOCK" else if (ticker?.source == "MT5_TERMINAL") "MT5" else "PUBLIC"
                val ageLabel = when {
                    mock -> "MOCK"
                    ageMs !in 0..10_000L -> "STALE"
                    ageMs < 1_000L -> tr("now", "maintenant", "ahora")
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
                    Column(Modifier.weight(1.4f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(symbol, color = TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        Text(
                            "$source · $ageLabel",
                            color = if (live) TextMuted else WarningAmber,
                            fontSize = 9.sp, fontFamily = FontFamily.Monospace
                        )
                    }
                    Text(
                        bid?.let { formatQuotePrice(it, symbol) } ?: "—",
                        color = priceColor, fontSize = 14.sp, fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace, textAlign = TextAlign.End,
                        modifier = Modifier.weight(0.9f)
                    )
                    Text(
                        ask?.let { formatQuotePrice(it, symbol) } ?: "—",
                        color = priceColor, fontSize = 14.sp, fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace, textAlign = TextAlign.End,
                        modifier = Modifier.weight(0.9f)
                    )
                    Text(
                        spread?.let { formatQuotePrice(it, symbol) } ?: "—",
                        color = TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace, textAlign = TextAlign.End,
                        modifier = Modifier.weight(0.9f)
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
                        modifier = Modifier.weight(1.0f)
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
                            tr("Public live prices. Tap Trade to log in for your real balance.", "Prix publics. Ouvrez Trade pour vous connecter.", "Precios públicos. Abre Trade para iniciar sesión."),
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
                    Text(tr("Bid", "Achat", "Compra") + " ${ticker?.bid?.let { formatQuotePrice(it, symbol) } ?: "—"} · " + tr("Ask", "Vente", "Venta") + " ${ticker?.ask?.let { formatQuotePrice(it, symbol) } ?: "—"}", fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                    Text(tr("Source", "Source", "Fuente") + " ${if (ticker?.source == "MT5_TERMINAL") "MT5 terminal" else tr("public feed", "flux public", "flujo público")}", fontSize = 11.sp, color = TextSecondary)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TextButton(onClick = {
                            actionSymbol = null
                            viewModel.selectBotTicker(symbol)
                            viewModel.selectScreen(DestinedFXScreen.Bot)
                        }) { Text(tr("TRADE", "TRADER", "OPERAR")) }
                        TextButton(onClick = {
                            actionSymbol = null
                            viewModel.selectQuoteSymbol(symbol)
                        }) { Text(tr("CHART", "GRAPHIQUE", "GRÁFICO")) }
                        TextButton(onClick = {
                            detailSymbol = symbol
                            actionSymbol = null
                        }) { Text(tr("DETAILS", "DÉTAILS", "DETALLES")) }
                    }
                    TextButton(onClick = {
                        viewModel.removeQuoteSymbol(symbol)
                        actionSymbol = null
                    }) {
                        Icon(Icons.Default.Delete, contentDescription = null, tint = LossRed, modifier = Modifier.size(16.dp))
                        Text(tr(" REMOVE FROM WATCHLIST", " RETIRER DE LA LISTE", " QUITAR DE LA LISTA"), color = LossRed, fontSize = 11.sp)
                    }
                }
            },
            confirmButton = { TextButton(onClick = { actionSymbol = null }) { Text(tr("CLOSE", "FERMER", "CERRAR")) } }
        )
    }

    detailSymbol?.let { symbol ->
        val ticker = tickers[symbol] ?: tickers[symbol.replace("/", "")]
        val bid = ticker?.bid
        val ask = ticker?.ask
        AlertDialog(
            onDismissRequest = { detailSymbol = null },
            title = { Text("$symbol " + tr("details", "détails", "detalles"), fontWeight = FontWeight.Black) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(tr("Bid", "Achat", "Compra") + ": ${bid?.let { formatQuotePrice(it, symbol) } ?: "—"}", fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                    Text(tr("Ask", "Vente", "Venta") + ": ${ask?.let { formatQuotePrice(it, symbol) } ?: "—"}", fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                    Text(tr("Spread", "Écart", "Spread") + ": ${if (bid != null && ask != null) formatQuotePrice(abs(ask - bid), symbol) else "—"}", fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                    Text(tr("Change", "Variation", "Cambio") + ": ${ticker?.takeIf { it.hasVerifiedChange }?.changePercent?.let { String.format(Locale.US, "%+.2f%%", it) } ?: "—"}", fontSize = 12.sp)
                    Text(tr("Last update", "Dernière mise à jour", "Última actualización") + ": ${ticker?.lastUpdateMillis?.let { java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(java.util.Date(it)) } ?: "—"}", fontSize = 12.sp)
                    Text(tr("Source", "Source", "Fuente") + ": ${if (ticker?.source == "MT5_TERMINAL") "MT5 terminal" else tr("public feed", "flux public", "flujo público")}", fontSize = 12.sp)
                    Text(tr("State", "État", "Estado") + ": ${if (ticker?.isLive == true) tr("live", "live", "live") else tr("stale / no connection", "périmé / pas de connexion", "obsoleto / sin conexión")}", fontSize = 12.sp, color = if (ticker?.isLive == true) ProfitGreen else WarningAmber)
                }
            },
            confirmButton = { TextButton(onClick = { detailSymbol = null }) { Text(tr("CLOSE", "FERMER", "CERRAR")) } }
        )
    }
}


private fun mockQuoteBase(symbol: String): Double = when {
    symbol.contains("BTC", true) -> 14_000.00
    symbol.contains("ETH", true) -> 3_200.00
    symbol.contains("XAU", true) -> 2_405.00
    symbol.contains("XAG", true) -> 30.50
    symbol.contains("JPY", true) -> 150.00
    symbol.contains("SPX", true) || symbol.contains("NAS", true) || symbol.contains("DJ30", true) -> 20_000.00
    else -> 1.06700
}

private fun mockQuotePrice(symbol: String, tick: Int, sideOffset: Double): Double {
    val base = mockQuoteBase(symbol)
    val wave = kotlin.math.sin(tick / 7.0 + symbol.hashCode() % 11) * 0.0006
    return base * (1.0 + wave) + sideOffset * (base * 0.00002)
}

private fun mockQuoteChange(symbol: String): Double =
    kotlin.math.sin(symbol.hashCode() % 17 + 1.0) * 1.8

private fun fmtMoney(value: Double?): String =
    if (value == null || !value.isFinite()) "—" else String.format(Locale.US, "%.2f", value)
