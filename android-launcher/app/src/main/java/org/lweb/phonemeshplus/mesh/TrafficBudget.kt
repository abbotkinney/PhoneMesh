package org.lweb.phonemeshplus.mesh

import java.util.ArrayDeque

/**
 * Aggregate rolling-window TX budget. Charge each physical destination copy.
 * acquire() waits for capacity; never call it on the Android UI thread.
 */
class TrafficBudget(
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val clock: () -> Long = System::nanoTime
) {
    private data class Charge(val atMs: Long, val bytes: Long)
    private val charges = ArrayDeque<Charge>()
    private var used = 0L
    init { require(maxBytes > 0 && windowMs > 0) }

    @Synchronized fun acquire(bytes: Long) {
        require(bytes in 1..maxBytes) { "A single transmission exceeds the complete window budget" }
        while (true) {
            val now = clock() / 1_000_000L
            expire(now)
            if (used + bytes <= maxBytes) {
                charges.addLast(Charge(now, bytes)); used += bytes; return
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
        charges.addLast(Charge(now, bytes)); used += bytes
        return true
    }

    @Synchronized fun bytesUsed(nowMs: Long = clock() / 1_000_000L): Long {
        expire(nowMs); return used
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
