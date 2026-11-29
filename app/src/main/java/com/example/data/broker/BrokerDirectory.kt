package com.example.data.broker

/**
 * Convenience names for common MT5 providers. This directory is not an allow-list:
 * any other broker can be entered manually and uses the same MT5 terminal route.
 * Exact server names are supplied by the user's own broker account.
 */
data class BrokerCompany(
    val brandId: String,
    val name: String,
    val servers: List<String> = emptyList()
)

object BrokerDirectory {
    /** FBS, Exness, HFM and actual Deriv MT5 accounts use the shared managed
     * terminal path. Deriv Options/Multipliers API accounts use a separate
     * native connector; selecting Deriv here means a real Deriv MT5 account.
     */
    val allBrokers: List<BrokerCompany> = listOf(
        BrokerCompany("FBS", "FBS Markets Inc."),
        BrokerCompany("EXNESS", "Exness"),
        BrokerCompany("HFM", "HF Markets (HFM)"),
        BrokerCompany("DERIV", "Deriv (MT5 account)"),
        BrokerCompany("XM", "XM"),
        BrokerCompany("FTMO", "FTMO"),
        BrokerCompany("IC_MARKETS", "IC Markets"),
        BrokerCompany("PEPPERSTONE", "Pepperstone"),
        BrokerCompany("OANDA", "OANDA")
    )

    fun byBrandId(brandId: String): BrokerCompany? {
        val normalized = brandId.trim().uppercase().replace(Regex("[^A-Z0-9]+"), "_").trim('_').take(40)
        if (normalized.isBlank()) return null
        return allBrokers.firstOrNull { it.brandId == normalized } ?: BrokerCompany(normalized, normalized.replace('_', ' '))
    }

    fun searchBrokers(query: String): List<BrokerCompany> {
        val q = query.trim().lowercase()
        if (q.isBlank()) return allBrokers
        return allBrokers.filter {
            it.name.lowercase().contains(q) || it.brandId.lowercase().contains(q)
        }
    }
}
