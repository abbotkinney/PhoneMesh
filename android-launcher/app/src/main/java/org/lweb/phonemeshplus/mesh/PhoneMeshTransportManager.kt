package org.lweb.phonemeshplus.mesh

/**
 * Owns the lifecycle of PhoneMesh transports attached to the native router.
 * A transport is considered active only after HopRouter.attach() returns.
 */
class PhoneMeshTransportManager(private val router: HopRouter) : AutoCloseable {
    private val owned = LinkedHashMap<String, MeshTransport>()
    private var closed = false

    @Synchronized
    fun attach(transport: MeshTransport) {
        check(!closed) { "Transport manager is closed" }
        require(!owned.containsKey(transport.transportId)) {
            "Duplicate managed transport: ${transport.transportId}"
        }
        router.attach(transport)
        owned[transport.transportId] = transport
    }

    @Synchronized
    fun detach(transportId: String) {
        if (owned.remove(transportId) != null) router.detach(transportId)
    }

    @Synchronized
    fun activeTransportIds(): List<String> = owned.keys.toList()

    /** Detaches current transports but leaves the manager reusable by a restarted service. */
    @Synchronized
    fun stop() {
        owned.keys.toList().forEach(router::detach)
        owned.clear()
    }

    @Synchronized
    override fun close() {
        if (closed) return
        stop()
        closed = true
    }
}
