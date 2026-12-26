package org.lweb.phonemeshplus.mesh

import org.junit.Assert.*
import org.junit.Test

class TrafficBudgetTest {
    @Test fun enforcesAggregateRollingWindowLimit() {
        var nowNs = 0L
        val budget = TrafficBudget(clock = { nowNs })
        assertTrue(budget.tryAcquire(20_000))
        assertFalse(budget.tryAcquire(12_769))
        nowNs = 20_000_000_000L
        assertTrue(budget.tryAcquire(12_769))
        assertEquals(12_769L, budget.bytesUsed())
    }
    @Test fun rejectsTransmissionLargerThanWindow() {
        try { TrafficBudget().tryAcquire(32_769); fail("Expected rejection") }
        catch (_: IllegalArgumentException) { }
    }
}
