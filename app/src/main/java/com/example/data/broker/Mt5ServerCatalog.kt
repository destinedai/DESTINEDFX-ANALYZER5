package com.example.data.broker

/**
 * Broker-published MT4/MT5 server labels used by the server picker.
 *
 * These are connection names, not credentials. Every label is either taken from the
 * broker's own published material, from the MetaQuotes broker registry, from a
 * measured server directory, or from the owner's already-working terminal.
 * Account-specific entities still exist; the picker lets the owner enter the exact
 * label from the broker dashboard when their entity is not listed.
 *
 * Platform matters: the DestinedFX terminal is MT5 (Wine). An MT4-only server
 * (e.g. FBS-Real-5) is catalogued so the owner can find their exact server, but
 * it can never sign in to the MT5 terminal — the login screen says so exactly
 * and never collects/sends the password for it. FBS-Demo and
 * FBSTradingSeychelles-Demo exist on both platforms; the account's own
 * platform decides, so those labels alone do not prove MT5.
 */
enum class TradingPlatform { MT4, MT5 }

data class Mt5ServerEntry(
    val label: String,
    val mode: LoginMode,
    val sourceUrl: String,
    val official: Boolean,
    val platforms: Set<TradingPlatform> = setOf(TradingPlatform.MT5),
) {
    val isMt4Only: Boolean get() = platforms == setOf(TradingPlatform.MT4)
}

object Mt5ServerCatalog {
    private const val DERIV_HELP = "https://deriv.com/help-centre-question/how-to-log-in-to-deriv-mt5-account"
    private const val HFM_CONNECT = "https://www.hfm.com/int/en/platforms/mt5-how-to-connect"
    private const val EXNESS_HELP = "https://get.exness.help/hc/en-us/articles/360012578619-Trading-account-login-and-server-details"
    private const val FBS_HOME = "https://fbs.com/"
    // Measured FBS MT4/MT5 server directory (30 servers, platform per row),
    // cross-checked against the MetaTrader API FBS directory (35 names:
    // FBS-Real-1..10 and FBSTradingSeychelles-Real-1..10 are MT4; the
    // unnumbered -Real/-Demo entity servers are MT5). Numbered FBS-Real-N
    // beyond the measured range is NOT catalogued as valid; a typed one is
    // still classified MT4-only by pattern below so it gets the exact
    // platform error instead of a doomed MT5 sign-in attempt.
    private const val FBS_DIRECTORY = "https://www.marginvps.com/fbs-vps/"
    private const val XS_DOWNLOAD = "https://www.xs.com/en/platforms/metatrader-5-desktop/"

    private fun demo(label: String, source: String, official: Boolean = true) =
        Mt5ServerEntry(label, LoginMode.DEMO, source, official)

    private fun live(label: String, source: String, official: Boolean = true) =
        Mt5ServerEntry(label, LoginMode.LIVE, source, official)

    private fun demoMt4(label: String, source: String) =
        Mt5ServerEntry(label, LoginMode.DEMO, source, official = false, platforms = setOf(TradingPlatform.MT4))

    private fun liveMt4(label: String, source: String) =
        Mt5ServerEntry(label, LoginMode.LIVE, source, official = false, platforms = setOf(TradingPlatform.MT4))

    private fun demoBoth(label: String, source: String) =
        Mt5ServerEntry(
            label, LoginMode.DEMO, source, official = true,
            platforms = setOf(TradingPlatform.MT4, TradingPlatform.MT5),
        )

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
            live("HFMarketsGlobal-Live21", HFM_CONNECT),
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
            // MT5 (FBS-Demo / Seychelles-Demo also exist on MT4).
            demoBoth("FBS-Demo", FBS_HOME),
            live("FBS-Real", FBS_HOME),
            demo("FBSTradestone-Demo", FBS_HOME),
            demo("FBSTradestone-Demo-01", FBS_HOME),
            live("FBSTradestone-Real", FBS_HOME),
            live("FBSTradestone-EU", FBS_HOME),
            demoBoth("FBSTradingSeychelles-Demo", FBS_HOME),
            live("FBSTradingSeychelles-Real", FBS_HOME),
            demo("FBSOceania-Demo", FBS_HOME),
            live("FBSOceania-Real", FBS_HOME),
            // MT4-only: catalogued for exact-server lookup; sign-in is
            // blocked with the exact platform error, password not sent.
            liveMt4("FBS-Real-1", FBS_DIRECTORY),
            liveMt4("FBS-Real-2", FBS_DIRECTORY),
            liveMt4("FBS-Real-3", FBS_DIRECTORY),
            liveMt4("FBS-Real-4", FBS_DIRECTORY),
            liveMt4("FBS-Real-5", FBS_DIRECTORY),
            liveMt4("FBS-Real-6", FBS_DIRECTORY),
            liveMt4("FBS-Real-7", FBS_DIRECTORY),
            liveMt4("FBS-Real-8", FBS_DIRECTORY),
            liveMt4("FBS-Real-9", FBS_DIRECTORY),
            liveMt4("FBS-Real-10", FBS_DIRECTORY),
            liveMt4("FBSTradingSeychelles-Real-1", FBS_DIRECTORY),
            liveMt4("FBSTradingSeychelles-Real-2", FBS_DIRECTORY),
            liveMt4("FBSTradingSeychelles-Real-3", FBS_DIRECTORY),
            liveMt4("FBSTradingSeychelles-Real-4", FBS_DIRECTORY),
            liveMt4("FBSTradingSeychelles-Real-5", FBS_DIRECTORY),
            liveMt4("FBSTradingSeychelles-Real-6", FBS_DIRECTORY),
            liveMt4("FBSTradingSeychelles-Real-7", FBS_DIRECTORY),
            liveMt4("FBSTradingSeychelles-Real-8", FBS_DIRECTORY),
            liveMt4("FBSTradingSeychelles-Real-9", FBS_DIRECTORY),
            liveMt4("FBSTradingSeychelles-Real-10", FBS_DIRECTORY),
            liveMt4("FBSOceania-Real-19", FBS_DIRECTORY),
            liveMt4("FBSTradestone-Real-1", FBS_DIRECTORY),
            liveMt4("FBSInc2-Real-19", FBS_DIRECTORY),
            demoMt4("FBSInc2-Demo2", FBS_DIRECTORY),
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

    fun entriesForMode(
        brand: String,
        mode: LoginMode,
        platform: TradingPlatform = TradingPlatform.MT5,
    ): List<Mt5ServerEntry> =
        forBroker(brand).filter { it.mode == mode && platform in it.platforms }

    /** MT5 labels by default: existing callers must never be offered an
     * MT4-only server as if it could sign in to the MT5 terminal. */
    fun labelsForMode(
        brand: String,
        mode: LoginMode,
        platform: TradingPlatform = TradingPlatform.MT5,
    ): List<String> = entriesForMode(brand, mode, platform).map { it.label }.distinct()

    /**
     * True when [server] is an MT4-only server for [brand]: catalogued
     * MT4-only, or a typed FBS numbered-Real label (FBS-Real-5,
     * FBSTradingSeychelles-Real-7, FBSOceania-Real-19, ...) which is MT4
     * by FBS naming even when the exact number is not catalogued. The
     * unnumbered MT5 labels (FBS-Real, FBS-Demo) never match.
     */
    fun isMt4OnlyServer(brand: String, server: String): Boolean {
        val label = server.trim()
        if (label.isBlank()) return false
        sourceFor(brand, label)?.let { return it.isMt4Only }
        if (brand.trim().uppercase() != "FBS") return false
        return Regex(
            "(?i)(FBS|FBSTradingSeychelles|FBSOceania|FBSTradestone|FBSInc2?)-Real-[0-9]{1,2}",
        ).matches(label) || label.equals("FBSInc2-Demo2", ignoreCase = true)
    }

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

    /**
     * Search the picker list for [brand]/[mode]/[platform]: blank query
     * returns the full list; otherwise case-insensitive substring match,
     * ignoring separators so "trial10", "MT5Real15" and "real-5" all find
     * their exact server in long lists (Exness Live, FBS MT4) without
     * scrolling. Never invents a label: results are catalogue rows only.
     */
    fun searchLabels(
        brand: String,
        mode: LoginMode,
        platform: TradingPlatform = TradingPlatform.MT5,
        query: String,
    ): List<String> {
        val labels = labelsForMode(brand, mode, platform)
        val needle = query.trim().lowercase().filter { it.isLetterOrDigit() }
        if (needle.isEmpty()) return labels
        return labels.filter { label ->
            label.lowercase().filter { it.isLetterOrDigit() }.contains(needle)
        }
    }

    fun allLabels(): List<String> = byBroker.values.flatten().map { it.label }.distinct()

    fun contains(brand: String, server: String): Boolean =
        forBroker(brand).any { it.label.equals(server.trim(), ignoreCase = true) }

    fun sourceFor(brand: String, server: String): Mt5ServerEntry? =
        forBroker(brand).firstOrNull { it.label.equals(server.trim(), ignoreCase = true) }
}
