package org.lweb.phonemeshplus.mesh

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Retries durable packets while routes are available; final-recipient ACKs clear voice outbox rows. */
class MeshQueueDispatcher(private val store: MeshQueueStore, private val router: HopRouter) : AutoCloseable {
    @Volatile private var executor: ScheduledExecutorService = newExecutor()

    private fun newExecutor(): ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "PhoneMesh-queue").apply { isDaemon = true }
    }
    @Volatile private var started = false

    fun start() {
        if (started) return
        if (executor.isShutdown) executor = newExecutor()
        started = true
        executor.scheduleWithFixedDelay({ runCatching { drain() } }, 0, 5, TimeUnit.SECONDS)
    }

    fun enqueue(packet: MeshPacket, kind: QueueKind, messageId: String? = null, recipientHash: String? = null) {
        store.enqueue(packet, kind, messageId, recipientHash)
        if (started && !executor.isShutdown) runCatching { executor.execute { runCatching { drain() } } }
    }

    fun acknowledge(messageId: String, recipientHash: String) { store.acknowledge(messageId, recipientHash) }
    fun pendingCount(): Int = store.size()

    private fun drain() {
        val now = System.currentTimeMillis()
        store.due(now).forEach { item ->
            val packet = try { MeshPacketCodec.decode(item.rawPacket) } catch (_: Exception) {
                store.remove(item.rowId); return@forEach
            }
            val result = router.sendDeferred(packet)
            if (item.kind == QueueKind.RELAY && result.accepted) {
                store.remove(item.rowId)
            } else {
                val delay = if (result.accepted) RETRY_AFTER_ACCEPT_MS else RETRY_AFTER_FAILURE_MS
                store.markAttempt(item.rowId, now + delay)
            }
        }
    }

    override fun close() { executor.shutdownNow(); started = false }

    companion object {
        private const val RETRY_AFTER_ACCEPT_MS = 30_000L
        private const val RETRY_AFTER_FAILURE_MS = 5_000L
    }
}
