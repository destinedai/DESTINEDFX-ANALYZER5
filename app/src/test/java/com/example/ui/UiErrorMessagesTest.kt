package com.example.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class UiErrorMessagesTest {
    @Test
    fun diagnosticStringsNeverBecomeVisibleErrorDetails() {
        val fallback = "DestinedFX is reconnecting. Please try again."
        listOf(
            "HTTP 500 NullPointerException",
            "HTTP 404",
            "Timeout while connecting",
            "java.lang.IllegalStateException: request failed",
            "BROKER_AUTH_INVALID",
            "Null",
            "500"
        ).forEach { raw ->
            assertEquals(fallback, UiErrorMessages.safeDetail(raw, fallback))
        }
    }

    @Test
    fun brokerLoginFailuresUseHumanGuidance() {
        assertEquals(
            "The broker could not verify this login. Check the account login and password.",
            UiErrorMessages.brokerLogin("WRONG_CREDENTIALS")
        )
        assertEquals(
            "The broker server name was not found. Check the exact DEMO or REAL server name.",
            UiErrorMessages.brokerLogin("SERVER_NOT_FOUND")
        )
        assertEquals(
            "No internet or broker connection. Check your connection; DestinedFX will reconnect automatically.",
            UiErrorMessages.brokerLogin("NO_CONNECTION")
        )
    }
}
