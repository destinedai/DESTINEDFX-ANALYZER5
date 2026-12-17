package com.example

import com.example.ui.pendingOrderTriggers
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingOrderTriggerTest {
    @Test fun buyLimitTriggersAtOrBelowPrice() {
        assertTrue(pendingOrderTriggers("BUY_LIMIT", 1.0700, 1.0700))
        assertTrue(pendingOrderTriggers("BUY_LIMIT", 1.0699, 1.0700))
        assertFalse(pendingOrderTriggers("BUY_LIMIT", 1.0701, 1.0700))
    }

    @Test fun sellLimitTriggersAtOrAbovePrice() {
        assertTrue(pendingOrderTriggers("SELL_LIMIT", 1.0700, 1.0700))
        assertTrue(pendingOrderTriggers("SELL_LIMIT", 1.0701, 1.0700))
        assertFalse(pendingOrderTriggers("SELL_LIMIT", 1.0699, 1.0700))
    }

    @Test fun stopOrdersTriggerOnBreakout() {
        assertTrue(pendingOrderTriggers("BUY_STOP", 1.0701, 1.0700))
        assertFalse(pendingOrderTriggers("BUY_STOP", 1.0699, 1.0700))
        assertTrue(pendingOrderTriggers("SELL_STOP", 1.0699, 1.0700))
        assertFalse(pendingOrderTriggers("SELL_STOP", 1.0701, 1.0700))
    }

    @Test fun stopLimitOrdersUseTheStopSideForLocalDemo() {
        assertTrue(pendingOrderTriggers("BUY_STOP_LIMIT", 1.0701, 1.0700))
        assertTrue(pendingOrderTriggers("SELL_STOP_LIMIT", 1.0699, 1.0700))
    }
}
