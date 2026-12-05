package com.example.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.ui.graphics.vector.ImageVector

/**
 * Owner-priority workspaces stay directly accessible in bottom navigation.
 * Remaining workspaces are reachable from More.
 */
sealed class DestinedFXScreen(val title: String, val purpose: String, val icon: ImageVector, val tag: String) {
    object Analyzer : DestinedFXScreen("Analyzer", "Build and validate an independent market plan", Icons.Default.ShowChart, "nav_tab_chart")
    object ImageAnalyzer : DestinedFXScreen("Image Analyzer", "Inspect chart screenshots with on-device evidence", Icons.Default.Image, "nav_tab_image_analyzer")
    object Strategies : DestinedFXScreen("Strategies", "Review deterministic strategy rules and coverage", Icons.Default.Architecture, "nav_tab_strategies")
    object Calendar : DestinedFXScreen("Calendar", "Verify sessions and economic event risk", Icons.Default.CalendarMonth, "nav_tab_calendar")
    object Bot : DestinedFXScreen("Bot", "Manage broker connectivity and execution gates", Icons.Default.SmartToy, "nav_tab_bot")
    object TradeReview : DestinedFXScreen("Trade Review", "Today's real MT5 profit-and-loss", Icons.Default.Assessment, "nav_tab_trade_review")
    object Chat : DestinedFXScreen("Chat", "Review assistant conversations and context", Icons.Default.Chat, "nav_tab_chat")
    object More : DestinedFXScreen("More", "Additional workspaces and disclosures", Icons.Default.MoreHoriz, "nav_tab_more")
    object Risk : DestinedFXScreen("Risk", "Calculate exposure within the safety rules", Icons.Default.Calculate, "nav_tab_risk")
    object About : DestinedFXScreen("About & Disclosure", "Understand data, safety, and product boundaries", Icons.Default.Info, "nav_tab_about")
    object Contact : DestinedFXScreen("Contact", "Get help and send product feedback", Icons.Default.Email, "nav_tab_contact")
    object Simulator : DestinedFXScreen("Simulator", "Run disconnected visual-only execution scenarios", Icons.Default.Science, "nav_tab_simulator")

    companion object {
        val primaryScreens: List<DestinedFXScreen>
            get() = listOf(Analyzer, Bot, TradeReview)

        val moreScreens: List<DestinedFXScreen>
            get() = listOf(ImageAnalyzer, Strategies, Calendar, Risk, Simulator, Chat, About, Contact)

        val allScreens: List<DestinedFXScreen>
            get() = listOf(Analyzer, Bot, TradeReview, Strategies, Calendar, More, Chat, ImageAnalyzer, Risk, Simulator, About, Contact)
    }
}
