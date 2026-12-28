package com.example

import com.example.data.broker.AccountDeepLinkParser
import com.example.data.broker.PendingAccountSelection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AccountDeepLinkTest {
    @Test
    fun parsesTelegramAccountPickerLink() {
        assertEquals(
            PendingAccountSelection("DERIV", "LIVE", "Deriv-Server"),
            AccountDeepLinkParser.parse(
                "destinedfx://account?broker=DERIV&mode=LIVE&server=Deriv-Server"
            ),
        )
        assertEquals(
            "EXNESS_DEMO",
            AccountDeepLinkParser.parse(
                "destinedfx://account?broker=EXNESS&mode=DEMO&server=Exness-MT5Trial10"
            )?.profile,
        )
        // FBS demo/live parse as selections opening the secure sign-in form.
        assertEquals(
            PendingAccountSelection("FBS", "DEMO", "FBS-Demo"),
            AccountDeepLinkParser.parse(
                "destinedfx://account?broker=FBS&mode=DEMO&server=FBS-Demo"
            ),
        )
        assertEquals(
            PendingAccountSelection("FBS", "LIVE", "FBS-Real"),
            AccountDeepLinkParser.parse(
                "destinedfx://account?broker=FBS&mode=LIVE&server=FBS-Real"
            ),
        )
    }

    @Test
    fun normalizesBrokerAndModeCaseAndDecodesServer() {
        assertEquals(
            PendingAccountSelection("HFM", "DEMO", "HFMarketsGlobal-Demo"),
            AccountDeepLinkParser.parse(
                "destinedfx://account?broker=hfm&mode=demo&server=HFMarketsGlobal%2DDemo"
            ),
        )
    }

    @Test
    fun rejectsCredentialAndUnknownParameters() {
        val base = "destinedfx://account?broker=DERIV&mode=LIVE&server=Deriv-Server"
        assertNull(AccountDeepLinkParser.parse("$base&login=12345678"))
        assertNull(AccountDeepLinkParser.parse("$base&password=secret"))
        assertNull(AccountDeepLinkParser.parse("$base&token=secret"))
        assertNull(AccountDeepLinkParser.parse("$base&source=telegram"))
        assertNull(
            AccountDeepLinkParser.parse(
                "destinedfx://account?broker=DERIV&broker=HFM&mode=LIVE&server=Deriv-Server"
            )
        )
    }

    @Test
    fun rejectsBadBrokerModeAndServer() {
        assertNull(
            AccountDeepLinkParser.parse(
                "destinedfx://account?broker=XS&mode=DEMO&server=XSFintech-DEMO"
            )
        )
        assertNull(
            AccountDeepLinkParser.parse(
                "destinedfx://account?broker=DERIV&mode=REAL&server=Deriv-Server"
            )
        )
        // Missing a required parameter.
        assertNull(AccountDeepLinkParser.parse("destinedfx://account?broker=DERIV&mode=LIVE"))
        // Server: spaces, port suffix, slash and over-length are all invalid.
        assertNull(
            AccountDeepLinkParser.parse(
                "destinedfx://account?broker=DERIV&mode=LIVE&server=Deriv%20Server"
            )
        )
        assertNull(
            AccountDeepLinkParser.parse(
                "destinedfx://account?broker=DERIV&mode=LIVE&server=Deriv-Server%3A443"
            )
        )
        assertNull(
            AccountDeepLinkParser.parse(
                "destinedfx://account?broker=DERIV&mode=LIVE&server=Deriv%2FServer"
            )
        )
        assertNull(
            AccountDeepLinkParser.parse(
                "destinedfx://account?broker=DERIV&mode=LIVE&server=" + "A".repeat(129)
            )
        )
    }

    @Test
    fun rejectsWrongSchemeHostAndSmuggledParts() {
        assertNull(
            AccountDeepLinkParser.parse(
                "https://account?broker=DERIV&mode=LIVE&server=Deriv-Server"
            )
        )
        assertNull(
            AccountDeepLinkParser.parse(
                "destinedfx://pair?broker=DERIV&mode=LIVE&server=Deriv-Server"
            )
        )
        assertNull(
            AccountDeepLinkParser.parse(
                "destinedfx://account.evil.example?broker=DERIV&mode=LIVE&server=Deriv-Server"
            )
        )
        assertNull(
            AccountDeepLinkParser.parse(
                "destinedfx://account/login?broker=DERIV&mode=LIVE&server=Deriv-Server"
            )
        )
        assertNull(
            AccountDeepLinkParser.parse(
                "destinedfx://account?broker=DERIV&mode=LIVE&server=Deriv-Server#fragment"
            )
        )
        assertNull(AccountDeepLinkParser.parse(""))
        assertNull(AccountDeepLinkParser.parse("not a link"))
    }
}
