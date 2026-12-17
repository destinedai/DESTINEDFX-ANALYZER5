package com.example.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.ui.graphics.vector.ImageVector

/**
 * MT5-style bottom navigation: exactly four tabs.
 * Other workspaces stay in the class only so old references still compile.
 * They are not reachable from the UI.
 */
sealed class DestinedFXScreen(val title: String, val purpose: String, val icon: ImageVector, val tag: String) {
    object Home : DestinedFXScreen("Home", "CDA control centre", Icons.Default.Home, "nav_tab_home")
    object Brokers : DestinedFXScreen("Brokers", "Broker cards and LIVE/DEMO choice", Icons.Default.AccountBalance, "nav_tab_brokers")
    object Settings : DestinedFXScreen("Settings", "App and feed settings", Icons.Default.Settings, "nav_tab_settings")
    object Quotes : DestinedFXScreen("Quotes", "Live public quotes", Icons.Default.List, "nav_tab_quotes")
    object Charts : DestinedFXScreen("Charts", "Chart for the selected pair", Icons.Default.ShowChart, "nav_tab_charts")
    object Analyzer : DestinedFXScreen("Analyzer", "Chart analysis", Icons.Default.ShowChart, "nav_tab_chart")
    object ImageAnalyzer : DestinedFXScreen("Image Analyzer", "Inspect chart screenshots", Icons.Default.Image, "nav_tab_image_analyzer")
    object Strategies : DestinedFXScreen("Strategies", "Strategy rules", Icons.Default.Architecture, "nav_tab_strategies")
    object Calendar : DestinedFXScreen("Calendar", "Sessions and events", Icons.Default.CalendarMonth, "nav_tab_calendar")
    object Bot : DestinedFXScreen("Trade", "Broker account and live trading", Icons.Default.SmartToy, "nav_tab_trade")
    object TradeReview : DestinedFXScreen("History", "Closed trades and saved analysis", Icons.Default.Assessment, "nav_tab_history")
    object Chat : DestinedFXScreen("Chat", "Assistant conversations", Icons.Default.Chat, "nav_tab_chat")
    object More : DestinedFXScreen("More", "Additional workspaces", Icons.Default.MoreHoriz, "nav_tab_more")
    object Risk : DestinedFXScreen("Risk", "Risk calculator", Icons.Default.Calculate, "nav_tab_risk")
    object About : DestinedFXScreen("About & Disclosure", "Product boundaries", Icons.Default.Info, "nav_tab_about")
    object Contact : DestinedFXScreen("Contact", "Help and feedback", Icons.Default.Email, "nav_tab_contact")

    companion object {
        val primaryScreens: List<DestinedFXScreen>
            get() = listOf(Home, Brokers, Bot, Settings)

        val moreScreens: List<DestinedFXScreen>
            get() = emptyList()

        val allScreens: List<DestinedFXScreen>
            get() = primaryScreens
    }
}
