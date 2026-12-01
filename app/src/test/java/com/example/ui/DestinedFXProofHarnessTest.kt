package com.example.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DestinedFXProofHarnessTest {
    @Test
    fun mockProofRunsTenIndependentChecksAndAllPass() {
        val checks = DestinedFXProofHarness.runMock()
        assertEquals(10, checks.size)
        assertEquals((1..10).toList(), checks.map { it.number })
        checks.forEach { check ->
            assertTrue("Proof ${check.number} failed: ${check.name} · ${check.detail}", check.passed)
        }
    }
    @Test
    fun realProofNeverPassesWithoutVerifiedLiveMt5() {
        assertEquals("REAL NOT CONNECTED YET - MOCK PASS",
            DestinedFXProofHarness.realProofLabel(liveMt5IdentityVerified = false, mockPassed = true))
        assertEquals("REAL NOT CONNECTED YET - MOCK FAIL",
            DestinedFXProofHarness.realProofLabel(liveMt5IdentityVerified = false, mockPassed = false))
        assertEquals("REAL PASS",
            DestinedFXProofHarness.realProofLabel(liveMt5IdentityVerified = true, mockPassed = true))
    }

}
