package org.lweb.phonemeshplus.adapters

import java.security.MessageDigest

/**
 * Multi-hop forwarding policy for the 14-byte RP13+MNP transport form.
 *
 * RP13 core bytes are fingerprinted and forwarded byte-for-byte unchanged.
 * Only MNP byte 13 is rewritten, with remainingHops decremented exactly once
 * before a relay copy is queued. The SQLite ledger and all fan-out queue
 * inserts commit atomically.
 */
interface Rp13HopReceiver {
    fun receive(
        wireFrame: ByteArray,
        nowUnix: Long,
        ledgerTtlSeconds: Long,
        targets: List<Rp13HopEngine.HopTarget>,
        shouldForward: (Rp13MnpContract.HopClass) -> Boolean,
        expectedResourceCid: String? = null,
        cidReady: (String) -> Boolean = { false }
    ): Rp13HopEngine.Result
}

class Rp13HopEngine(private val store: MeshSqliteStore) : Rp13HopReceiver {

    data class HopTarget(val peerId: String, val transport: String) {
        init { require(peerId.isNotBlank() && transport.isNotBlank()) }
    }

    enum class Status {
        QUEUED, ACCEPTED_LOCAL_ONLY, HOP_LIMIT_EXHAUSTED, DUPLICATE,
        RESOURCE_NOT_READY, ADMISSION_REJECTED, POLICY_BLOCKED
    }

    data class Result(
        val status: Status,
        val coreHashHex: String,
        val remainingHops: Int?,
        val queuedTargets: Int
    )

    /**
     * @param targets next-hop links selected by the authoritative topology/routing layer.
     * @param shouldForward class-specific routing authorization; direct unicast and
     * reverse ACK must be routed by topology, not flooded blindly.
     * @param expectedResourceCid CID resolved by the authoritative LWeb adapter
     * from an admitted semantic RP13 event/slot binding. Never pass an RID here.
     * @param cidReady verifies that exact CID is present locally and its bytes hash
     * to that CID. A missing, malformed, or unverified CID fails closed.
     */
    override fun receive(
        wireFrame: ByteArray,
        nowUnix: Long,
        ledgerTtlSeconds: Long,
        targets: List<HopTarget>,
        shouldForward: (Rp13MnpContract.HopClass) -> Boolean,
        expectedResourceCid: String?,
        cidReady: (String) -> Boolean
    ): Result {
        require(Rp13MnpContract.isValidWireFrame(wireFrame)) {
            "Hop engine accepts exactly 13-byte RP13 or 14-byte RP13+MNP"
        }
        require(nowUnix in 0L..0xffff_ffffL) { "Unix seconds must fit unsigned 32-bit ledger field" }
        require(ledgerTtlSeconds in 1L..0xffff_ffffL)
        require(nowUnix + ledgerTtlSeconds <= 0xffff_ffffL) { "Hop expiry must fit unsigned 32-bit ledger field" }
        val core = Rp13MnpContract.extractRp13(wireFrame)
        val hash = sha256Prefix16(core)
        val hashHex = hash.joinToString("") { "%02x".format(it.toInt() and 0xff) }

        // A plain 13-byte RP13 frame has no hop budget or forwarding class.
        // Deliver it to RP13 locally; do not create a dedupe ledger entry that
        // could suppress a later 14-byte MNP-wrapped copy of the same core.
        if (wireFrame.size == Rp13MnpContract.RP13_LEN) {
            return Result(Status.ACCEPTED_LOCAL_ONLY, hashHex, null, 0)
        }

        val bridge = Rp13MnpContract.MnpBridge.decode(wireFrame[13])
        if (bridge.hasResourceBlob) {
            val cid = expectedResourceCid?.lowercase()
            val validCid = cid != null && cid.matches(Regex("^[0-9a-f]{64}$"))
            val verified = validCid && runCatching { cidReady(cid!!) }.getOrDefault(false)
            if (!verified) {
                return Result(Status.RESOURCE_NOT_READY, hashHex, bridge.remainingHops, 0)
            }
        }

        val policyAllowsRelay = shouldForward(bridge.hopClass)
        if (!policyAllowsRelay) {
            // Do not consume the duplicate ledger for a route class that this
            // node cannot currently handle; the sender must be able to retry.
            return Result(Status.POLICY_BLOCKED, hashHex, bridge.remainingHops, 0)
        }
        val canRelay = bridge.remainingHops > 0
        val forwarded = if (canRelay) {
            val decremented = bridge.decrementForForwarding()
            Rp13MnpContract.attachMnpBridge(core, decremented)
        } else null

        val uniqueTargets = if (forwarded == null) emptyList()
            else targets.distinctBy { it.peerId to it.transport }

        val recorded = store.recordHopAndQueue(
            coreHash16 = hash,
            createdUnix = nowUnix,
            expiresUnix = nowUnix + ledgerTtlSeconds,
            remainingHops = bridge.remainingHops,
            priority = if (bridge.sosPriority) 1 else 0,
            hopClass = bridge.hopClass.wireValue,
            lastSeenUnix = nowUnix,
            targets = uniqueTargets.map { it.peerId to it.transport },
            outboundFrame = forwarded.takeIf { uniqueTargets.isNotEmpty() }
        )

        val status = when {
            !recorded -> Status.DUPLICATE
            bridge.remainingHops == 0 -> Status.HOP_LIMIT_EXHAUSTED
            uniqueTargets.isEmpty() -> Status.ACCEPTED_LOCAL_ONLY
            else -> Status.QUEUED
        }
        return Result(status, hashHex, bridge.remainingHops, if (recorded) uniqueTargets.size else 0)
    }

    private fun sha256Prefix16(core: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(core).copyOf(16)
}
