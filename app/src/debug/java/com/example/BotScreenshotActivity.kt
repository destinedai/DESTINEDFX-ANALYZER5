package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import com.example.ui.bot.BotAccountUi
import com.example.ui.bot.BotHistoryUi
import com.example.ui.bot.BotPositionUi
import com.example.ui.bot.BotQuoteUi
import com.example.ui.bot.BotTab
import com.example.ui.bot.BotTradingDashboard
import com.example.ui.bot.BotTradingUi
import com.example.ui.theme.DestinedFXTheme

/**
 * Debug-only host for emulator UI screenshots. Every value below is deterministic test data,
 * not a broker account and not a live MT5 feed.
 */
class BotScreenshotActivity : ComponentActivity() {
    private val tabState = mutableStateOf(BotTab.TRADE)
    private val ticketState = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val sample = sampleUi()
        setContent {
            DestinedFXTheme {
                BotTradingDashboard(
                    ui = sample,
                    initialTab = tabState.value,
                    initialShowTicket = ticketState.value,
                    previewBanner = "EMULATOR UI PREVIEW · TEST DATA — NOT A LIVE ACCOUNT",
                    onRefreshHistory = { sample.history },
                    onClosePosition = { "Close is disabled in this screenshot preview." },
                    onPlaceOrder = { _, _, _, _ -> "Order is disabled in this screenshot preview." },
                )
            }
        }
    }

    fun showTab(tab: BotTab) {
        ticketState.value = false
        tabState.value = tab
    }

    fun showTicket() {
        tabState.value = BotTab.TRADE
        ticketState.value = true
    }

    private fun sampleUi(): BotTradingUi = BotTradingUi(
        account = BotAccountUi(
            broker = "EXNESS",
            login = "TEST-0001",
            server = "Exness-MT5Trial9",
            mode = "DEMO",
            currency = "USD",
            balance = 10_000.00,
            equity = 10_035.50,
            margin = 120.00,
            freeMargin = 9_915.50,
            marginLevel = 8_362.92,
            leverage = 200,
            connected = true,
            profitToday = 35.50,
        ),
        positions = listOf(
            BotPositionUi(
                ticket = "50123456",
                symbol = "EURUSD",
                side = "BUY",
                volume = 0.10,
                openPrice = 1.06700,
                currentPrice = 1.07030,
                profit = 33.00,
                stopLoss = 1.06200,
                takeProfit = 1.07700,
                swap = 0.0,
                managedByBot = false,
            ),
        ),
        history = listOf(
            BotHistoryUi(
                ticket = "50123457",
                positionId = "50123450",
                symbol = "EURUSD",
                side = "BUY",
                volume = 0.10,
                openPrice = 1.06000,
                closePrice = 1.06600,
                profit = 60.00,
                openedAt = "2026.12.16 13:10:02",
                closedAt = "2026.12.16 14:22:10",
                comment = "DFX ict-silver-bullet",
            ),
            BotHistoryUi(
                ticket = "50123458",
                positionId = "50123451",
                symbol = "XAUUSD",
                side = "SELL",
                volume = 0.05,
                openPrice = 2_410.00,
                closePrice = 2_401.00,
                profit = 45.00,
                openedAt = "2026.12.16 09:04:11",
                closedAt = "2026.12.16 11:48:30",
                comment = "DFX manual",
            ),
        ),
        primarySymbol = "EURUSD",
        quote = BotQuoteUi(
            symbol = "EURUSD",
            bid = 1.07030,
            ask = 1.07040,
            digits = 5,
            timestampMs = System.currentTimeMillis(),
        ),
        secondarySymbols = listOf("XAUUSD"),
    )
}
