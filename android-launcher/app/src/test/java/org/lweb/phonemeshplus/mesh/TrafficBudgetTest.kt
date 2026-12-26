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
    @Test fun restoresChargesAcrossBudgetInstances() {
        val persistence = MemoryPersistence()
        var monotonicNs = 1_000_000_000L
        var elapsedMs = 5_000L
        val first = TrafficBudget(clock = { monotonicNs }, persistence = persistence, wallClock = { elapsedMs })
        assertTrue(first.tryAcquire(20_000))
        val restarted = TrafficBudget(clock = { monotonicNs }, persistence = persistence, wallClock = { elapsedMs })
        assertFalse(restarted.tryAcquire(12_769))
        monotonicNs += 20_000_000_000L
        elapsedMs += 20_000L
        assertTrue(restarted.tryAcquire(12_769))
    }

    @Test fun persistenceFailureBlocksTransmission() {
        val broken = object : TrafficBudgetPersistence {
            override fun loadRecent(nowWallMs: Long, windowMs: Long) = emptyList<PersistedTrafficCharge>()
            override fun record(timestampWallMs: Long, bytes: Long) { error("disk full") }
            override fun purgeBefore(cutoffWallMs: Long) = Unit
        }
        val budget = TrafficBudget(persistence = broken)
        try { budget.tryAcquire(1); fail("Expected persistence failure") }
        catch (_: IllegalStateException) { }
        assertEquals(0L, budget.bytesUsed())
    }

    private class MemoryPersistence : TrafficBudgetPersistence {
        private val entries = mutableListOf<PersistedTrafficCharge>()
        override fun loadRecent(nowWallMs: Long, windowMs: Long): List<PersistedTrafficCharge> =
            entries.filter { it.timestampMs >= nowWallMs - windowMs }
        override fun record(timestampWallMs: Long, bytes: Long) {
            entries += PersistedTrafficCharge(timestampWallMs, bytes)
        }
        override fun purgeBefore(cutoffWallMs: Long) { entries.removeAll { it.timestampMs < cutoffWallMs } }
    }

    @Test fun rejectsTransmissionLargerThanWindow() {
        try { TrafficBudget().tryAcquire(32_769); fail("Expected rejection") }
        catch (_: IllegalArgumentException) { }
    }
}
