package com.example.data.broker

/**
 * Broker-published MT5 server labels used by the server picker.
 *
 * These are connection names, not credentials. Every label is either taken from the
 * broker's own published MT5 material, from the MetaQuotes broker registry, or from
 * the owner's already-working terminal. Account-specific entities still exist; the
 * picker lets the owner enter the exact label from the broker dashboard when their
 * entity is not listed.
 */
data class Mt5ServerEntry(
    val label: String,
    val mode: LoginMode,
    val sourceUrl: String,
    val official: Boolean,
)

object Mt5ServerCatalog {
    private const val DERIV_HELP = "https://deriv.com/help-centre-question/how-to-log-in-to-deriv-mt5-account"
    private const val HFM_CONNECT = "https://www.hfm.com/int/en/platforms/mt5-how-to-connect"
    private const val EXNESS_HELP = "https://get.exness.help/hc/en-us/articles/360012578619-Trading-account-login-and-server-details"
    private const val FBS_HOME = "https://fbs.com/"
    private const val XS_DOWNLOAD = "https://www.xs.com/en/platforms/metatrader-5-desktop/"

    private fun demo(label: String, source: String, official: Boolean = true) =
        Mt5ServerEntry(label, LoginMode.DEMO, source, official)

    private fun live(label: String, source: String, official: Boolean = true) =
        Mt5ServerEntry(label, LoginMode.LIVE, source, official)

    private val byBroker: Map<String, List<Mt5ServerEntry>> = mapOf(
        "DERIV" to listOf(
            demo("Deriv-Demo", DERIV_HELP),
            demo("DerivBVI-Demo", DERIV_HELP),
            live("Deriv-Server", DERIV_HELP),
            live("Deriv-Server-02", DERIV_HELP),
            live("DerivBVI-Server", DERIV_HELP),
            live("DerivBVI-Server-02", DERIV_HELP),
            live("DerivBVI-Server-03", DERIV_HELP),
        ),
        "HFM" to listOf(
            demo("HFMarketsGlobal-Demo", HFM_CONNECT),
            demo("HFMarketsGlobal-Demo3", HFM_CONNECT),
            demo("HFMarketsGlobal-Demo4", HFM_CONNECT),
            live("HFMarketsGlobal-Live1", HFM_CONNECT),
            live("HFMarketsGlobal-Live3", HFM_CONNECT),
            live("HFMarketsGlobal-Live4", HFM_CONNECT),
            live("HFMarketsGlobal-Live5", HFM_CONNECT),
            live("HFMarketsGlobal-Live7", HFM_CONNECT),
            live("HFMarketsGlobal-Live8", HFM_CONNECT),
            live("HFMarketsGlobal-Live9", HFM_CONNECT),
            live("HFMarketsGlobal-Live10", HFM_CONNECT),
            live("HFMarketsGlobal-Live11", HFM_CONNECT),
            live("HFMarketsGlobal-Live12", HFM_CONNECT),
            live("HFMarketsGlobal-Live13", HFM_CONNECT),
            live("HFMarketsGlobal-Live14", HFM_CONNECT),
            live("HFMarketsGlobal-Live15", HFM_CONNECT),
            live("HFMarketsGlobal-Live16", HFM_CONNECT),
            live("HFMarketsGlobal-Live17", HFM_CONNECT),
            live("HFMarketsGlobal-Live18", HFM_CONNECT),
            live("HFMarketsGlobal-Live19", HFM_CONNECT),
            live("HFMarketsGlobal-Live20", HFM_CONNECT),
            live("HFMarkets-Live1", HFM_CONNECT),
            live("HFMarketsSC-Live1", HFM_CONNECT),
            live("HFMarketsSA-Live1", HFM_CONNECT),
        ),
        "EXNESS" to listOf(
            demo("Exness-MT5Trial", EXNESS_HELP),
            demo("Exness-MT5Trial5", EXNESS_HELP),
            demo("Exness-MT5Trial9", EXNESS_HELP),
            // Proven on the owner's terminal 2026-12-25 (demo sign-in, $10,000).
            // Not verified on the Exness help page, so official=false. Trial6/7/8
            // are pattern-consistent guesses only and are deliberately NOT listed;
            // an unlisted exact server can be typed on the login screen instead.
            demo("Exness-MT5Trial10", EXNESS_HELP, official = false),
            demo("Exness-MT5Trial11", EXNESS_HELP),
            demo("Exness-MT5Trial12", EXNESS_HELP),
            demo("ExnessBV-MT5Trial2", EXNESS_HELP),
            demo("ExnessBV-MT5Trial5", EXNESS_HELP),
            demo("ExnessSC-MT5Trial2", EXNESS_HELP),
            demo("ExnessSC-MT5Trial5", EXNESS_HELP),
            demo("ExnessUK-Demo", EXNESS_HELP),
            demo("ExnessCY-Demo", EXNESS_HELP),
            live("Exness-MT5Real3", EXNESS_HELP),
            live("Exness-MT5Real7", EXNESS_HELP),
            live("Exness-MT5Real8", EXNESS_HELP),
            live("Exness-MT5Real10", EXNESS_HELP),
            live("Exness-MT5Real11", EXNESS_HELP),
            live("Exness-MT5Real12", EXNESS_HELP),
            live("Exness-MT5Real14", EXNESS_HELP),
            live("Exness-MT5Real15", EXNESS_HELP),
            live("ExnessBV-MT5Real4", EXNESS_HELP),
            live("ExnessBV-MT5Real7", EXNESS_HELP),
            live("ExnessBV-MT5Real10", EXNESS_HELP),
            live("ExnessBV-MT5Real11", EXNESS_HELP),
            live("ExnessBV-MT5Real12", EXNESS_HELP),
            live("ExnessBV-MT5Real14", EXNESS_HELP),
            live("ExnessBV-MT5Real15", EXNESS_HELP),
            live("ExnessSC-MT5Real4", EXNESS_HELP),
            live("ExnessSC-MT5Real7", EXNESS_HELP),
            live("ExnessSC-MT5Real9", EXNESS_HELP),
            live("ExnessSC-MT5Real10", EXNESS_HELP),
            live("ExnessSC-MT5Real11", EXNESS_HELP),
            live("ExnessSC-MT5Real12", EXNESS_HELP),
            live("ExnessSC-MT5Real14", EXNESS_HELP),
            live("ExnessSC-MT5Real15", EXNESS_HELP),
            live("ExnessMU-MT5Real2", EXNESS_HELP),
            live("ExnessMU-MT5Real3", EXNESS_HELP),
            live("ExnessMU-MT5Real4", EXNESS_HELP),
            live("ExnessMU-MT5Real5", EXNESS_HELP),
            live("ExnessMU-MT5Real10", EXNESS_HELP),
            live("ExnessMU-MT5Real11", EXNESS_HELP),
            live("ExnessMU-MT5Real12", EXNESS_HELP),
            live("ExnessMU-MT5Real14", EXNESS_HELP),
            live("ExnessMU-MT5Real15", EXNESS_HELP),
            live("ExnessUK-LP_Real1", EXNESS_HELP),
            live("ExnessCY-LP_Real1", EXNESS_HELP),
        ),
        "FBS" to listOf(
            demo("FBS-Demo", FBS_HOME),
            live("FBS-Real", FBS_HOME),
            demo("FBSTradestone-Demo", FBS_HOME),
            demo("FBSTradestone-Demo-01", FBS_HOME),
            live("FBSTradestone-Real", FBS_HOME),
            live("FBSTradestone-EU", FBS_HOME),
            demo("FBSTradingSeychelles-Demo", FBS_HOME),
            live("FBSTradingSeychelles-Real", FBS_HOME),
            demo("FBSOceania-Demo", FBS_HOME),
            live("FBSOceania-Real", FBS_HOME),
        ),
        "XS" to listOf(
            demo("XSFintech-DEMO", XS_DOWNLOAD),
            live("XSFintech-REAL-1", XS_DOWNLOAD),
            live("XSFintech-REAL-2", XS_DOWNLOAD),
            live("XSFintech-REAL-3", XS_DOWNLOAD),
            demo("XSMarkets-DEMO", XS_DOWNLOAD),
            live("XSMarkets-REAL-1", XS_DOWNLOAD),
        ),
    )

    fun forBroker(brand: String): List<Mt5ServerEntry> =
        byBroker[brand.trim().uppercase()].orEmpty()

    fun labelsForMode(brand: String, mode: LoginMode): List<String> =
        forBroker(brand).filter { it.mode == mode }.map { it.label }.distinct()

    /**
     * Server preselected on the login screen. Exness demo defaults to the
     * terminal-proven Exness-MT5Trial10, not the first catalog row; every
     * other broker/mode defaults to its first listed server. The exact
     * account server can still be picked or typed over this default.
     */
    fun defaultLabel(brand: String, mode: LoginMode): String {
        val labels = labelsForMode(brand, mode)
        if (brand.trim().uppercase() == "EXNESS" && mode == LoginMode.DEMO &&
            "Exness-MT5Trial10" in labels
        ) return "Exness-MT5Trial10"
        return labels.firstOrNull().orEmpty()
    }

    fun allLabels(): List<String> = byBroker.values.flatten().map { it.label }.distinct()

    fun contains(brand: String, server: String): Boolean =
        forBroker(brand).any { it.label.equals(server.trim(), ignoreCase = true) }

    fun sourceFor(brand: String, server: String): Mt5ServerEntry? =
        forBroker(brand).firstOrNull { it.label.equals(server.trim(), ignoreCase = true) }
}
