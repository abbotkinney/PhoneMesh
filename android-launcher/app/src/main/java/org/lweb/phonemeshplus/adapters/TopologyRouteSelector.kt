package org.lweb.phonemeshplus.adapters

import kotlin.math.pow

/**
 * Kotlin port of RP13's lweb/map/topology-core.js route policy.
 *
 * The shared topology remains the source of truth. This class only selects a
 * next hop for an explicitly supplied destination; it never derives a
 * destination from an arbitrary RP13 opcode or treats discovery as authority.
 */
object TopologyRouteSelector {
    data class Node(val id: String)

    data class Link(
        val id: String,
        val from: String,
        val to: String,
        val directed: Boolean = false,
        val evidenceGrade: String? = null,
        val kind: String? = null,
        val evidence: String? = null,
        val live: Boolean = false,
        val radioAssumed: Boolean? = null,
        val lastSeenMs: Long? = null,
        val seenSeconds: Double? = null,
        val km: Double? = null
    )

    data class Snapshot(val nodes: List<Node>, val links: List<Link>)

    data class Route(
        val nodes: List<String>,
        val links: List<String>,
        val cost: Double,
        val firstHopNodeId: Int
    )

    private data class Evidence(val confidence: Double, val halfLifeMs: Double)

    private val evidenceRules = mapOf(
        "A" to Evidence(1.00, 5.0 * 60 * 1000),
        "B" to Evidence(0.90, 60.0 * 60 * 1000),
        "C" to Evidence(0.70, 6.0 * 60 * 60 * 1000),
        "D" to Evidence(0.42, 24.0 * 60 * 60 * 1000),
        "E" to Evidence(0.20, 6.0 * 60 * 60 * 1000)
    )

    private fun grade(link: Link): String = when {
        link.evidenceGrade?.let { it in evidenceRules } == true -> link.evidenceGrade!!
        link.kind == "observed" || link.evidence == "observed" -> if (link.live) "A" else "B"
        link.kind == "reported" || link.evidence == "reported" -> "C"
        link.kind == "inferred" || link.evidence == "inferred" || link.kind == "prediction" ->
            if (link.radioAssumed == false) "D" else "E"
        else -> "E"
    }

    private fun confidence(link: Link, nowMs: Long): Double {
        val rule = evidenceRules.getValue(grade(link))
        val seenMs = link.lastSeenMs?.toDouble() ?: link.seenSeconds
            ?.takeIf { it.isFinite() }
            ?.times(1000.0)
        if (seenMs == null || !seenMs.isFinite()) return 0.0
        val age = (nowMs.toDouble() - seenMs).coerceAtLeast(0.0)
        return (rule.confidence * 0.5.pow(age / rule.halfLifeMs)).coerceIn(0.0, 1.0)
    }

    /**
     * Returns a route only when the first graph hop is an actually connected
     * RP13 peer. Node IDs are expected in the shared graph form "rp13:<u16>".
     * Stale edges use the same 0.12 confidence cutoff as topology-core.js.
     */
    fun findRoute(
        snapshot: Snapshot,
        startNodeId: String,
        destinationNodeId: String,
        connectedPeerNodeIds: Set<Int>,
        nowMs: Long
    ): Route? {
        val nodeIds = snapshot.nodes.map { it.id }.toSet()
        if (startNodeId !in nodeIds || destinationNodeId !in nodeIds) return null
        if (startNodeId == destinationNodeId) return null

        data class Step(val node: String, val link: Link, val cost: Double)
        val adjacency = nodeIds.associateWith { mutableListOf<Step>() }

        for (link in snapshot.links) {
            if (link.from !in nodeIds || link.to !in nodeIds || link.from == link.to) continue
            val confidence = confidence(link, nowMs)
            if (confidence < 0.12) continue
            val distance = link.km?.takeIf { it.isFinite() } ?: 0.0
            val edgeCost = distance + 4.0 + (1.0 - confidence) * 40.0
            adjacency[link.from]?.add(Step(link.to, link, edgeCost))
            if (!link.directed) adjacency[link.to]?.add(Step(link.from, link, edgeCost))
        }

        val distances = mutableMapOf(startNodeId to 0.0)
        val previous = mutableMapOf<String, Pair<String, Link>>()
        val completed = mutableSetOf<String>()

        while (true) {
            val current = distances.entries
                .asSequence()
                .filter { it.key !in completed }
                .minByOrNull { it.value } ?: break
            val node = current.key
            if (node == destinationNodeId) break
            completed.add(node)

            for (step in adjacency[node].orEmpty()) {
                val candidate = current.value + step.cost
                if (candidate < (distances[step.node] ?: Double.POSITIVE_INFINITY)) {
                    distances[step.node] = candidate
                    previous[step.node] = node to step.link
                }
            }
        }

        val totalCost = distances[destinationNodeId] ?: return null
        val routeNodes = mutableListOf(destinationNodeId)
        val routeLinks = mutableListOf<String>()
        var cursor = destinationNodeId
        while (cursor != startNodeId) {
            val prior = previous[cursor] ?: return null
            routeLinks.add(prior.second.id)
            cursor = prior.first
            routeNodes.add(cursor)
        }
        routeNodes.reverse()
        routeLinks.reverse()

        val firstHop = routeNodes.getOrNull(1) ?: return null
        val peerId = firstHop.removePrefix("rp13:").toIntOrNull()
            ?.takeIf { it in 1..65534 } ?: return null
        if (peerId !in connectedPeerNodeIds) return null

        return Route(routeNodes, routeLinks, totalCost, peerId)
    }
}
