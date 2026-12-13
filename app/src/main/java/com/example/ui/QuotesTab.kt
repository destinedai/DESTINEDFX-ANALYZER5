package com.example.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ui.theme.DarkBackground
import com.example.ui.theme.DarkSurface
import com.example.ui.theme.LossRed
import com.example.ui.theme.ProfitGreen
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import java.util.Locale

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
    // Public live feed only. A broker Bid/Ask never replaces a public price here.
    val tickers by viewModel.publicTickers.collectAsStateWithLifecycle()
    val snapshot by viewModel.managedMt5BridgeSnapshot.collectAsStateWithLifecycle()
    val brokerConnected = snapshot?.connected == true
    var search by remember { mutableStateOf("") }
    // Instant list filter. No network call happens while typing.
    val results = remember(search, watchlist) {
        val q = search.trim().uppercase(Locale.ROOT).replace("/", "").replace(" ", "")
        if (q.isEmpty()) emptyList()
        else quoteCatalog.filter { it.uppercase(Locale.ROOT).replace("/", "").contains(q) && it !in watchlist }
    }

    Column(Modifier.fillMaxSize().background(DarkBackground).testTag("quotes_tab")) {
        if (brokerConnected) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp)
                    .testTag("broker_connected_strip"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.size(8.dp).background(ProfitGreen, CircleShape))
                    Text("Broker Connected", color = ProfitGreen, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
                Text(
                    "Balance ${fmtMoney(snapshot?.balance)}",
                    color = TextPrimary, fontSize = 11.sp
                )
                Text(
                    "Equity ${fmtMoney(snapshot?.equity)}",
                    color = TextPrimary, fontSize = 11.sp
                )
            }
        }

        Row(
            Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = search,
                onValueChange = { search = it },
                label = { Text("Search pair") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = "Search") },
                singleLine = true,
                modifier = Modifier.weight(1f).testTag("quote_search_field")
            )
            IconButton(
                onClick = {
                    val first = results.firstOrNull() ?: search.trim().uppercase(Locale.ROOT)
                    if (first.isNotBlank()) { viewModel.addQuoteSymbol(first); search = "" }
                },
                modifier = Modifier.testTag("quote_add_button")
            ) {
                Icon(Icons.Default.Add, contentDescription = "Add pair", tint = TextPrimary)
            }
        }

        if (search.isNotBlank()) {
            LazyColumn(Modifier.fillMaxWidth()) {
                items(results) { symbol ->
                    Row(
                        Modifier.fillMaxWidth().clickable {
                            viewModel.addQuoteSymbol(symbol); search = ""
                        }.padding(horizontal = 14.dp, vertical = 10.dp)
                            .testTag("quote_result_$symbol"),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(symbol, color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        Box(Modifier.weight(1f))
                        Icon(Icons.Default.Add, contentDescription = "Add $symbol", tint = ProfitGreen)
                    }
                }
            }
        }

        LazyColumn(Modifier.fillMaxSize().testTag("quotes_list")) {
            items(watchlist, key = { it }) { symbol ->
                val ticker = tickers[symbol] ?: tickers[symbol.replace("/", "")]
                val live = ticker != null && ticker.isLive && ticker.bid != null && ticker.ask != null &&
                    ticker.bid!! > 0.0 && ticker.ask!! >= ticker.bid!!
                // A real last price stays on screen when the feed pauses. No fake value is used.
                val hasPrice = ticker?.bid?.let { it.isFinite() && it > 0.0 } == true &&
                    ticker?.ask?.let { it.isFinite() && it >= ticker!!.bid!! } == true
                val dismissState = rememberSwipeToDismissBoxState(
                    confirmValueChange = { value ->
                        if (value == SwipeToDismissBoxValue.EndToStart) {
                            viewModel.removeQuoteSymbol(symbol); true
                        } else false
                    }
                )
                SwipeToDismissBox(
                    state = dismissState,
                    enableDismissFromStartToEnd = false,
                    backgroundContent = {
                        Box(
                            Modifier.fillMaxSize().background(LossRed, RoundedCornerShape(6.dp))
                                .padding(horizontal = 14.dp),
                            contentAlignment = Alignment.CenterEnd
                        ) {
                            Text("Delete", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                ) {
                    Row(
                        Modifier.fillMaxWidth().background(DarkSurface)
                            .clickable { viewModel.selectQuoteSymbol(symbol) }
                            .padding(horizontal = 14.dp, vertical = 10.dp)
                            .testTag("quote_row_$symbol"),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1.2f)) {
                            Text(symbol, color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                            Text(
                                when {
                                    live -> "Bid ${formatQuotePrice(ticker!!.bid!!, symbol)}"
                                    hasPrice -> "Waiting... last real price"
                                    else -> "Waiting..."
                                },
                                color = TextSecondary, fontSize = 11.sp
                            )
                        }
                        Column(Modifier.weight(1f), horizontalAlignment = Alignment.End) {
                            Text(
                                if (hasPrice) formatQuotePrice(ticker!!.ask!!, symbol) else "—",
                                color = if (live) ProfitGreen else TextSecondary,
                                fontSize = 15.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace
                            )
                            Text(
                                if (hasPrice) String.format(Locale.US, "%.${quoteDigitsFor(symbol)}f", ticker!!.ask!! - ticker!!.bid!!) else "—",
                                color = TextSecondary, fontSize = 11.sp, fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                }
            }
            if (!brokerConnected) {
                item {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 14.dp)
                            .clickable { onOpenLogin() }.testTag("quotes_open_login"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(Modifier.size(8.dp).background(TextSecondary, CircleShape))
                        Text(
                            "Public live prices. Broker balance and trading need an MT5 login.",
                            color = TextSecondary, fontSize = 11.sp
                        )
                    }
                }
            }
        }
    }
}

private fun fmtMoney(value: Double?): String =
    if (value == null || !value.isFinite()) "—" else String.format(Locale.US, "%.2f", value)
