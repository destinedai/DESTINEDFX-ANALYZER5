package com.example.data.market

data class SymbolInfo(
    val canonicalSymbol: String, // e.g. "EUR/USD"
    val pipPrecision: Int, // decimal places
    val pipSize: Double // e.g. 0.0001 or 0.01
)

object SymbolRegistry {
    private val registry = mapOf(
        "EUR/USD" to SymbolInfo("EUR/USD", 5, 0.0001),
        "GBP/USD" to SymbolInfo("GBP/USD", 5, 0.0001),
        "USD/JPY" to SymbolInfo("USD/JPY", 3, 0.01),
        "USD/CHF" to SymbolInfo("USD/CHF", 5, 0.0001),
        "AUD/USD" to SymbolInfo("AUD/USD", 5, 0.0001),
        "USD/CAD" to SymbolInfo("USD/CAD", 5, 0.0001),
        "NZD/USD" to SymbolInfo("NZD/USD", 5, 0.0001),
        "EUR/GBP" to SymbolInfo("EUR/GBP", 5, 0.0001),
        "EUR/JPY" to SymbolInfo("EUR/JPY", 3, 0.01),
        "GBP/JPY" to SymbolInfo("GBP/JPY", 3, 0.01),
        "XAU/USD" to SymbolInfo("XAU/USD", 2, 0.1),
        "XAG/USD" to SymbolInfo("XAG/USD", 3, 0.01),
        "SPX500" to SymbolInfo("SPX500", 2, 1.0),
        "NAS100" to SymbolInfo("NAS100", 2, 1.0),
        "DJ30" to SymbolInfo("DJ30", 2, 1.0),
        "BTC/USD" to SymbolInfo("BTC/USD", 2, 1.0),
        "ETH/USD" to SymbolInfo("ETH/USD", 2, 1.0),
        "USOIL" to SymbolInfo("USOIL", 2, 0.01),
        "EUR/AUD" to SymbolInfo("EUR/AUD", 5, 0.0001),
        "GBP/AUD" to SymbolInfo("GBP/AUD", 5, 0.0001),
        "AUD/JPY" to SymbolInfo("AUD/JPY", 3, 0.01),
        "CAD/JPY" to SymbolInfo("CAD/JPY", 3, 0.01),
        "CHF/JPY" to SymbolInfo("CHF/JPY", 3, 0.01),
        "USD/TRY" to SymbolInfo("USD/TRY", 5, 0.0001),
        "USD/ZAR" to SymbolInfo("USD/ZAR", 5, 0.0001),
        "USD/MXN" to SymbolInfo("USD/MXN", 5, 0.0001),
        "USD/SGD" to SymbolInfo("USD/SGD", 5, 0.0001),
        "EUR/TRY" to SymbolInfo("EUR/TRY", 5, 0.0001),
        "GBP/NZD" to SymbolInfo("GBP/NZD", 5, 0.0001),
        "XPT/USD" to SymbolInfo("XPT/USD", 2, 0.1),
        "XPD/USD" to SymbolInfo("XPD/USD", 2, 0.1),
        "FTSE100" to SymbolInfo("FTSE100", 2, 1.0),
        "DAX40" to SymbolInfo("DAX40", 2, 1.0),
        "BNB/USD" to SymbolInfo("BNB/USD", 2, 0.1),
        "SOL/USD" to SymbolInfo("SOL/USD", 2, 0.01),
        "XRP/USD" to SymbolInfo("XRP/USD", 4, 0.0001),
        "UKOIL" to SymbolInfo("UKOIL", 2, 0.01),
        "NATGAS" to SymbolInfo("NATGAS", 3, 0.001),
        "WHEAT" to SymbolInfo("WHEAT", 2, 0.01),
        "CORN" to SymbolInfo("CORN", 2, 0.01),
        "SOYBEANS" to SymbolInfo("SOYBEANS", 2, 0.01),
        "COFFEE" to SymbolInfo("COFFEE", 2, 0.01)
    )

    private val backgroundSymbols = listOf(
        "EUR/USD", "GBP/USD", "USD/JPY", "USD/CHF", "AUD/USD",
        "USD/CAD", "NZD/USD", "EUR/GBP", "EUR/JPY", "GBP/JPY",
        "XAU/USD", "XAG/USD", "SPX500", "NAS100", "DJ30",
        "BTC/USD", "ETH/USD", "BNB/USD", "SOL/USD", "XRP/USD"
    )

    fun getBackgroundSymbols(): List<String> = backgroundSymbols

    fun get(canonical: String): SymbolInfo {
        return registry[canonical] ?: registry.entries.firstOrNull { it.key.equals(canonical, true) }?.value
            ?: SymbolInfo(canonical, 5, 0.0001)
    }

    fun getAllCanonical(): List<String> = registry.keys.toList()




}
