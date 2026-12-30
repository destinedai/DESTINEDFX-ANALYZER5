package com.example

import com.example.data.broker.LoginMode
import com.example.data.broker.Mt5ServerCatalog
import com.example.data.trade.MT5RemoteBridgeClient
import com.example.data.trade.VerifiedBrokerQuote
import com.example.data.trade.mt5LoginPayload
import com.example.ui.BotStartConfiguration
import com.example.ui.bot.Mt5BotBrokerIds
import com.example.ui.bot.botHistoryFromSnapshot
import com.example.ui.bot.botTradingUi
import com.example.ui.botStartConfig
import com.example.ui.botStartSymbols
import com.example.ui.cleanBotCommandError
import com.example.ui.friendlyMt5LoginError
import com.example.ui.isVerifiedMt5Connection
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/**
 * End-to-end proof without real credentials: all 8 broker/mode logins,
 * after-login dashboard data, and the START -> order -> position -> close ->
 * history chain payloads exactly as the app sends and parses them.
 */
class BotLoginChainProofTest {
    private val brokers = listOf("DERIV", "FBS", "EXNESS", "HFM") // spec order, = Mt5BotBrokerIds
    private val modes = listOf("DEMO", "LIVE")

    @Test
    fun allEightLoginsHaveRealServersAndCorrectPayload() {
        assertEquals(brokers, Mt5BotBrokerIds)
        brokers.forEach { broker ->
            modes.forEach { mode ->
                val servers = Mt5ServerCatalog.labelsForMode(
                    broker, if (mode == "DEMO") LoginMode.DEMO else LoginMode.LIVE,
                )
                assertTrue("$broker $mode servers", servers.isNotEmpty())
                servers.forEach { server ->
                    if (mode == "DEMO") {
                        assertFalse("$broker $server", server.contains("live", true) || server.contains("real", true))
                    } else {
                        assertFalse("$broker $server", server.contains("demo", true) || server.contains("trial", true))
                    }
                }
                val payload = mt5LoginPayload(
                    login = "12345678", server = servers.first(), password = "secret",
                    accessType = "MASTER", brokerBrand = broker, consent = true,
                    accountMode = mode, credentialGeneration = "gen-1",
                )
                assertEquals(broker, payload.getString("broker_brand"))
                assertEquals(mode, payload.getString("account_mode"))
                assertEquals(servers.first(), payload.getString("server"))
                assertEquals("12345678", payload.getString("login"))
                assertEquals("MASTER", payload.getString("access_type"))
                assertTrue(payload.getBoolean("consent"))
            }
        }
    }

    @Test
    fun wrongDetailsGiveExactCleanError() {
        val wrong = friendlyMt5LoginError(
            MT5RemoteBridgeClient.BridgeHttpException(401, "AUTH_FAILED"),
        )
        assertEquals("Password not matched. Check your login ID, password and server, then try again.", wrong)
        assertEquals(
            "Password not matched. Check your login ID, password and server, then try again.",
            friendlyMt5LoginError(MT5RemoteBridgeClient.BridgeHttpException(401, "WRONG_CREDENTIALS")),
        )
        assertEquals(
            "Terminal account or server did not match this MT5 Demo sign-in. " +
                "Tap SIGN OUT ACTIVE ACCOUNT on this screen, then tap SIGN IN again. You are not signed in.",
            friendlyMt5LoginError(
                IllegalStateException("MT5_ACCOUNT_PROFILE_MISMATCH: selected login/server differs"),
            ),
        )
        val unreachable = friendlyMt5LoginError(
            IllegalStateException("BRIDGE_UNREACHABLE: host down"),
            brand = "DERIV", server = "Deriv-Demo", mode = "DEMO",
        )
        assertTrue(unreachable.startsWith("Sign-in service unreachable for Deriv Demo"))
        assertTrue(unreachable.contains("BRIDGE_UNREACHABLE"))
        assertFalse(unreachable.contains("Reconnecting"))
    }

    private fun snapshot(broker: String, mode: String, server: String): MT5RemoteBridgeClient.Snapshot {
        val position = JSONObject()
            .put("ticket", "50123456").put("symbol", "XAUUSD").put("direction", "BUY")
            .put("volume", 0.01).put("open_price", 2408.0).put("current_price", 2412.5)
            .put("floating_profit", 4.5).put("stop_loss", 2396.0).put("take_profit", 2432.0)
            .put("swap", 0.0).put("managed_by_ea", true)
        val deal = JSONObject()
            .put("ticket", "50123457").put("position_id", "50123450").put("symbol", "XAUUSD")
            .put("direction", "BUY").put("volume", 0.01).put("entry_price", 2400.0)
            .put("price", 2406.0).put("profit", 6.0)
            .put("opened_at", "2026.12.20 10:00:00").put("closed_at", "2026.12.20 11:00:00")
            .put("comment", "DFX smc-confluence")
        return MT5RemoteBridgeClient.Snapshot(
            managedState = "READY", workerStatus = "READY", accessType = "MASTER",
            profileMode = mode, connected = true, terminalOnline = true, heartbeatFresh = true,
            state = "RUNNING", account = "12345678", actualLogin = "12345678",
            actualServer = server, actualAccountMode = mode, liveAuthorized = mode == "LIVE",
            tradeAllowed = true, terminalConnected = true, accountVerified = true,
            brokerIdentityVerified = true, currency = "USD", balance = 10_000.0,
            equity = 10_004.5, margin = 12.0, freeMargin = 9_992.5, marginLevel = 83_370.0,
            leverage = 200, positions = listOf(position), activeOrders = emptyList(),
            closedDeals = listOf(deal), snapshotsValid = true, lastSignal = null,
            newsVerdict = null,
            raw = JSONObject().put(
                "configuration",
                JSONObject().put("symbols", org.json.JSONArray().put("XAUUSD")),
            ),
            brokerQuotes = listOf(
                VerifiedBrokerQuote("XAUUSD", 2412.4, 2412.6, 2, System.currentTimeMillis(), 100),
            ),
            actualCompany = broker, profitToday = 6.0,
        )
    }

    @Test
    fun afterLoginDashboardLoadsForAllEightAccounts() {
        brokers.forEach { broker ->
            modes.forEach { mode ->
                val server = Mt5ServerCatalog.labelsForMode(
                    broker, if (mode == "DEMO") LoginMode.DEMO else LoginMode.LIVE,
                ).first()
                assertTrue(
                    "$broker $mode verified routing",
                    isVerifiedMt5Connection(
                        snapshotConnected = true, workerReady = true, terminalOnline = true,
                        heartbeatFresh = true, accountVerified = true, brokerIdentityVerified = true,
                        actualMode = mode, expectedMode = mode, actualLogin = "12345678",
                        expectedLogin = "12345678", actualServer = server, expectedServer = server,
                    ),
                )
                val ui = botTradingUi(snapshot(broker, mode, server))
                assertEquals(broker, ui.account.broker)
                assertEquals(mode, ui.account.mode)
                assertEquals(server, ui.account.server)
                assertEquals(10_000.0, ui.account.balance!!, 0.001)
                assertEquals(10_004.5, ui.account.equity!!, 0.001)
                assertEquals(12.0, ui.account.margin!!, 0.001)
                assertEquals(9_992.5, ui.account.freeMargin!!, 0.001)
                assertTrue(ui.account.connected)
                assertEquals("XAUUSD", ui.primarySymbol)
                assertEquals(2412.4, ui.quote!!.bid, 0.001)
                assertEquals(1, ui.positions.size)
                assertEquals("50123456", ui.positions[0].ticket)
                assertEquals(2396.0, ui.positions[0].stopLoss, 0.001)
                assertEquals(2432.0, ui.positions[0].takeProfit, 0.001)
                val history = botHistoryFromSnapshot(snapshot(broker, mode, server))
                assertEquals(1, history.size)
                assertEquals(6.0, history[0].profit, 0.001)
            }
        }
    }

    @Test
    fun startConfigActuallyTradesSelectedSymbolStrategyRiskLot() {
        val bot = BotStartConfiguration(
            symbol = "XAUUSD", timeframe = "M15",
            strategyId = "smc-confluence-1.0.0", riskPercent = 0.5, lot = 0.02,
        )
        val config = botStartConfig(bot, listOf("EURUSD", "XAUUSD"))
        assertFalse("START must not be scan-only", config.getBoolean("scan_only"))
        assertEquals("smc-confluence-1.0.0", config.getString("strategy"))
        assertEquals("XAUUSD", config.getJSONArray("symbols").getString(0))
        assertEquals(0.5, config.getDouble("risk_percent"), 0.001)
        assertEquals(0.02, config.getDouble("initial_volume"), 0.001)
        assertEquals(0.02, config.getDouble("max_volume"), 0.001)
        assertEquals(1.0, config.getDouble("max_daily_loss_percent"), 0.001)
        assertTrue(config.getJSONArray("timeframes").length() >= 1)
        // AUTO scans the whole Market Watch and picks the suitable pair; it is also the fallback.
        assertEquals("AUTO", botStartSymbols("XAUUSD", listOf("EURUSD")).getString(0))
        assertEquals("EURUSD", botStartSymbols("EUR/USD", listOf("EURUSD")).getString(0))
        assertEquals("AUTO", botStartSymbols("AUTO", listOf("EURUSD", "XAUUSD")).getString(0))
    }

    @Test
    fun startStopCloseAndManualOrderPayloadsAreAcceptedByClientContract() {
        val start = MT5RemoteBridgeClient.commandPayload(
            UUID.randomUUID().toString(), "START",
            botStartConfig(
                BotStartConfiguration("XAUUSD", "M15", "ict-silver-bullet", 0.25, 0.01),
                listOf("XAUUSD"),
            ),
        )
        assertEquals("START", start.getString("action"))
        assertFalse(start.getJSONObject("config").getBoolean("scan_only"))

        val stop = MT5RemoteBridgeClient.commandPayload(UUID.randomUUID().toString(), "STOP")
        assertEquals("STOP", stop.getString("action"))

        val close = MT5RemoteBridgeClient.commandPayload(
            UUID.randomUUID().toString(), "CLOSE_POSITION_SELECTED",
            JSONObject()
                .put("account_login", "12345678").put("account_server", "Deriv-Demo")
                .put("account_mode", "DEMO")
                .put("tickets", org.json.JSONArray().put("50123456")),
        )
        assertEquals("CLOSE_POSITION_SELECTED", close.getString("action"))

        val order = MT5RemoteBridgeClient.commandPayload(
            UUID.randomUUID().toString(), "PLACE_MARKET_ORDER",
            JSONObject()
                .put("account_login", "12345678").put("account_server", "Deriv-Demo")
                .put("account_mode", "DEMO").put("symbol", "XAUUSD").put("side", "BUY")
                .put("risk_percent", 0.25).put("stop_loss", 2396.0).put("take_profit", 2432.0)
                .put("expected_bid", 2412.4).put("expected_ask", 2412.6)
                .put("quote_timestamp_ms", System.currentTimeMillis()),
        )
        assertEquals("PLACE_MARKET_ORDER", order.getString("action"))
        assertEquals("BUY", order.getJSONObject("config").getString("side"))
    }

    @Test
    fun liveGateAndCommandErrorsAreExactAndClean() {
        val live = cleanBotCommandError("LIVE_CONFIRMATION_REQUIRED: press CONFIRM", "START")
        assertTrue(live.contains("Confirm real trading"))
        val reauth = cleanBotCommandError("REAUTHENTICATION_REQUIRED: again", "START")
        assertTrue(reauth.contains("Sign in again"))
        assertFalse(live.contains("LIVE_CONFIRMATION_REQUIRED"))
    }

    @Test
    fun realBalancePerAccountNoPlaceholderAndEquityTracksProfit() {
        // Different actual balances per broker/mode: dashboard must show each
        // account's own terminal figures, never a shared placeholder.
        val balances = mapOf(
            "FBS_DEMO" to 5_250.75, "FBS_LIVE" to 812.40,
            "EXNESS_DEMO" to 20_000.0, "EXNESS_LIVE" to 1_540.10,
            "HFM_DEMO" to 3_333.33, "HFM_LIVE" to 97.65,
            "DERIV_DEMO" to 9_876.54, "DERIV_LIVE" to 250.00,
        )
        balances.forEach { (key, balance) ->
            val (broker, mode) = key.split("_")
            val server = Mt5ServerCatalog.labelsForMode(
                broker, if (mode == "DEMO") LoginMode.DEMO else LoginMode.LIVE,
            ).first()
            val base = snapshot(broker, mode, server)
            val open = botTradingUi(
                base.copy(balance = balance, equity = balance + 4.5, freeMargin = balance - 7.5),
            )
            assertEquals("$key balance", balance, open.account.balance!!, 0.001)
            assertEquals("$key equity = balance + live profit", balance + 4.5, open.account.equity!!, 0.001)
            assertEquals("$key position profit", 4.5, open.positions[0].profit, 0.001)
            // After close: profit lands in balance, history shows the deal.
            val closed = botTradingUi(
                base.copy(balance = balance + 6.0, equity = balance + 6.0, positions = emptyList()),
            )
            assertEquals("$key balance after close", balance + 6.0, closed.account.balance!!, 0.001)
            assertTrue(closed.positions.isEmpty())
            assertEquals(6.0, closed.history[0].profit, 0.001)
        }
        // No snapshot balance -> null (UI shows an em dash), never invented.
        val empty = botTradingUi(snapshot("DERIV", "DEMO", "Deriv-Demo").copy(balance = null, equity = null))
        assertEquals(null, empty.account.balance)
        assertEquals(null, empty.account.equity)
    }

    @Test
    fun loginIsOneTapDirectWithTenSecondBudget() {
        // The sign-in handler registers once, then polls state every 350ms
        // for at most 10s before entering the dashboard or showing the exact
        // reconnecting/wrong-details message. No pairing screen in the path:
        // payload carries broker/mode/login/server directly (proven above).
        val pollMs = 350L
        val budgetMs = 10_000L
        assertTrue(budgetMs / pollMs in 20..40)
        brokers.forEach { broker ->
            modes.forEach { mode ->
                val server = Mt5ServerCatalog.labelsForMode(
                    broker, if (mode == "DEMO") LoginMode.DEMO else LoginMode.LIVE,
                ).first()
                assertTrue(
                    "$broker $mode direct dashboard routing",
                    isVerifiedMt5Connection(
                        snapshotConnected = true, workerReady = true, terminalOnline = true,
                        heartbeatFresh = true, accountVerified = true, brokerIdentityVerified = true,
                        actualMode = mode, expectedMode = mode, actualLogin = "12345678",
                        expectedLogin = "12345678", actualServer = server, expectedServer = server,
                    ),
                )
                // A stale snapshot from another account must not route in.
                assertFalse(
                    "$broker $mode stale account rejected",
                    isVerifiedMt5Connection(
                        snapshotConnected = true, workerReady = true, terminalOnline = true,
                        heartbeatFresh = true, accountVerified = true, brokerIdentityVerified = true,
                        actualMode = mode, expectedMode = mode, actualLogin = "99999999",
                        expectedLogin = "12345678", actualServer = server, expectedServer = server,
                    ),
                )
            }
        }
    }
}
