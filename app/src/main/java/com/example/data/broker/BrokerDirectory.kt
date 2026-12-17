package com.example.data.broker

/**
 * Supported MT5 broker brands only. A brand selection is a user-declared
 * connection route, never proof that the terminal is connected to that broker.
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
    // The selector is exactly these five, in this order. Any other broker is entered through
    // "Manual / Custom Server" as free text and is never added to this list.
    val allBrokers: List<BrokerCompany> = listOf(
        BrokerCompany("DERIV", "Deriv (MT5 account)"),
        BrokerCompany("EXNESS", "Exness"),
        BrokerCompany("FBS", "FBS Markets Inc."),
        BrokerCompany("HFM", "HF Markets (HFM)"),
        BrokerCompany("XS", "XS"),
    )

    const val NOT_SUPPORTED =
        "Not supported - Use Deriv / Exness / FBS / HFM / XS or Manual Custom Server"

    fun byBrandId(brandId: String): BrokerCompany? =
        allBrokers.firstOrNull { it.brandId == brandId.trim().uppercase() }

    fun searchBrokers(query: String): List<BrokerCompany> {
        val q = query.trim().lowercase()
        if (q.isBlank()) return allBrokers
        return allBrokers.filter {
            it.name.lowercase().contains(q) || it.brandId.lowercase().contains(q)
        }
    }
}
