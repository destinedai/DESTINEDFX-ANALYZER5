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
}
