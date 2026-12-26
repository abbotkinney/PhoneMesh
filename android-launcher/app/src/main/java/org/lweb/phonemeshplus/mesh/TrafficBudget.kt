package org.lweb.phonemeshplus.mesh

import java.util.ArrayDeque

data class PersistedTrafficCharge(val timestampMs: Long, val bytes: Long)

/** Persistence contract used to preserve the rolling TX budget across service/process restarts. */
interface TrafficBudgetPersistence {
    fun loadRecent(nowWallMs: Long, windowMs: Long): List<PersistedTrafficCharge>
    fun record(timestampWallMs: Long, bytes: Long)
    fun purgeBefore(cutoffWallMs: Long)
}

/**
 * Aggregate rolling-window TX budget. Charge each physical destination copy.
 * acquire() waits for capacity; never call it on the Android UI thread.
 * Monotonic time governs the live process; wall-clock timestamps restore charges after restart.
 */
class TrafficBudget(
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val clock: () -> Long = System::nanoTime,
    private val persistence: TrafficBudgetPersistence? = null,
    private val wallClock: () -> Long = System::currentTimeMillis
) {
    private data class Charge(val atMs: Long, val bytes: Long)
    private val charges = ArrayDeque<Charge>()
    private var used = 0L

    init {
        require(maxBytes > 0 && windowMs > 0)
        val wallNow = wallClock()
        val monoNow = clock() / 1_000_000L
        persistence?.loadRecent(wallNow, windowMs)?.sortedBy { it.timestampMs }?.forEach { stored ->
            val age = (wallNow - stored.timestampMs).coerceAtLeast(0)
            if (age < windowMs) {
                charges.addLast(Charge(monoNow - age, stored.bytes))
                used += stored.bytes
            }
        }
    }

    @Synchronized fun acquire(bytes: Long) {
        require(bytes in 1..maxBytes) { "A single transmission exceeds the complete window budget" }
        while (true) {
            val now = clock() / 1_000_000L
            expire(now)
            if (used + bytes <= maxBytes) {
                persistCharge(bytes)
                charges.addLast(Charge(now, bytes))
                used += bytes
                return
            }
            val first = charges.peekFirst() ?: error("Traffic budget accounting is inconsistent")
            val waitMs = (first.atMs + windowMs - now).coerceAtLeast(1)
            try { (this as java.lang.Object).wait(waitMs) }
            catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IllegalStateException("Interrupted while waiting for PhoneMesh TX budget", e)
            }
        }
    }

    @Synchronized fun tryAcquire(bytes: Long): Boolean {
        require(bytes in 1..maxBytes)
        val now = clock() / 1_000_000L
        expire(now)
        if (used + bytes > maxBytes) return false
        persistCharge(bytes)
        charges.addLast(Charge(now, bytes))
        used += bytes
        return true
    }

    @Synchronized fun bytesUsed(nowMs: Long = clock() / 1_000_000L): Long {
        expire(nowMs)
        return used
    }

    private fun persistCharge(bytes: Long) {
        try {
            val wallNow = wallClock()
            persistence?.record(wallNow, bytes)
            runCatching { persistence?.purgeBefore(wallNow - windowMs) }
        } catch (error: Exception) {
            throw IllegalStateException("PhoneMesh TX budget could not be persisted; transmission blocked", error)
        }
    }

    private fun expire(nowMs: Long) {
        while (charges.isNotEmpty() && nowMs - charges.peekFirst().atMs >= windowMs) used -= charges.removeFirst().bytes
        (this as java.lang.Object).notifyAll()
    }

    companion object {
        const val DEFAULT_MAX_BYTES = 32L * 1024L
        const val DEFAULT_WINDOW_MS = 20_000L
    }
}
