package com.example.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class UiErrorMessagesTest {
    @Test
    fun diagnosticStringsNeverBecomeVisibleErrorDetails() {
        val fallback = "DestinedFX is busy. Please try again."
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
            "Server not found: that is not the exact server for this account. Check the exact server and Demo/Live mode from your broker account, then tap SIGN IN again.",
            UiErrorMessages.brokerLogin("SERVER_NOT_FOUND")
        )
        assertEquals(
            "No internet or broker connection. Check your connection; DestinedFX will try again automatically.",
            UiErrorMessages.brokerLogin("NO_CONNECTION")
        )
    }
}
