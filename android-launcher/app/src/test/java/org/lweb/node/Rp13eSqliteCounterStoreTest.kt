package org.lweb.node

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class Rp13eSqliteCounterStoreTest {
    @Test
    fun transmitAndReplayCountersSurviveStoreRecreation() {
        val context = RuntimeEnvironment.getApplication<Context>()
        context.deleteDatabase("rp13e-counters.db")

        val first = Rp13eSqliteCounterStore(context)
        assertEquals(1uL, first.nextSendCounter(1, 2, 7))
        assertEquals(2uL, first.nextSendCounter(1, 2, 7))
        assertTrue(first.acceptReceived(2, 1, 7, 2uL))
        first.close()

        val reopened = Rp13eSqliteCounterStore(context)
        assertEquals(3uL, reopened.nextSendCounter(1, 2, 7))
        assertFalse(reopened.acceptReceived(2, 1, 7, 2uL))
        assertTrue(reopened.acceptReceived(2, 1, 7, 3uL))
        reopened.close()
        context.deleteDatabase("rp13e-counters.db")
    }

    @Test
    fun transmitCounterCannotReturnToRetiredEpoch() {
        val context = RuntimeEnvironment.getApplication<Context>()
        context.deleteDatabase("rp13e-counters.db")
        val store = Rp13eSqliteCounterStore(context)
        assertEquals(1uL, store.nextSendCounter(1, 2, 8))
        try {
            store.nextSendCounter(1, 2, 7)
            throw AssertionError("retired epoch unexpectedly accepted")
        } catch (_: IllegalArgumentException) {
            // Expected: old key epochs cannot resume nonce allocation.
        } finally {
            store.close()
            context.deleteDatabase("rp13e-counters.db")
        }
    }
}
