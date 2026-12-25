package org.lweb.phonemeshplus.adapters

import org.junit.Assert.*
import org.junit.Test

class TopologyRouteSelectorTest {
    private val now = 1_800_000_000_000L

    private fun link(
        id: String, from: String, to: String, grade: String = "A",
        directed: Boolean = false, ageMs: Long = 0L, km: Double = 0.0
    ) = TopologyRouteSelector.Link(
        id = id, from = from, to = to, directed = directed,
        evidenceGrade = grade, lastSeenMs = now - ageMs, km = km
    )

    @Test fun choosesLowestCostFreshPathAndReturnsOnlyConnectedFirstHop() {
        val graph = TopologyRouteSelector.Snapshot(
            nodes = listOf("rp13:1", "rp13:2", "rp13:3", "rp13:4").map { TopologyRouteSelector.Node(it) },
            links = listOf(
                link("direct-expensive", "rp13:1", "rp13:4", km = 100.0),
                link("via-2-a", "rp13:1", "rp13:2"),
                link("via-2-b", "rp13:2", "rp13:4")
            )
        )
        val route = TopologyRouteSelector.findRoute(
            graph, "rp13:1", "rp13:4", setOf(2), now
        )
        assertNotNull(route)
        assertEquals(listOf("rp13:1", "rp13:2", "rp13:4"), route!!.nodes)
        assertEquals(2, route.firstHopNodeId)
    }

    @Test fun excludesStaleEdgesUsingSharedConfidenceThreshold() {
        val graph = TopologyRouteSelector.Snapshot(
            nodes = listOf("rp13:1", "rp13:2").map { TopologyRouteSelector.Node(it) },
            links = listOf(link("stale", "rp13:1", "rp13:2", grade = "A", ageMs = 60L * 60 * 1000))
        )
        assertNull(TopologyRouteSelector.findRoute(graph, "rp13:1", "rp13:2", setOf(2), now))
    }

    @Test fun respectsDirectedLinksUnlessExplicitlyBidirectional() {
        val nodes = listOf("rp13:1", "rp13:2").map { TopologyRouteSelector.Node(it) }
        val directed = TopologyRouteSelector.Snapshot(nodes, listOf(link("one-way", "rp13:1", "rp13:2")))
        val reverse = TopologyRouteSelector.Snapshot(nodes, listOf(link("one-way", "rp13:1", "rp13:2", directed = true)))
        val bidirectional = TopologyRouteSelector.Snapshot(nodes, listOf(link("two-way", "rp13:1", "rp13:2", directed = false)))
        assertNotNull(TopologyRouteSelector.findRoute(directed, "rp13:1", "rp13:2", setOf(2), now))
        assertNull(TopologyRouteSelector.findRoute(reverse, "rp13:2", "rp13:1", setOf(1), now))
        assertNotNull(TopologyRouteSelector.findRoute(bidirectional, "rp13:2", "rp13:1", setOf(1), now))
    }

    @Test fun refusesRouteWhenFirstHopHasNoLiveTransportBinding() {
        val graph = TopologyRouteSelector.Snapshot(
            nodes = listOf("rp13:1", "rp13:2", "rp13:3").map { TopologyRouteSelector.Node(it) },
            links = listOf(link("a", "rp13:1", "rp13:2"), link("b", "rp13:2", "rp13:3"))
        )
        assertNull(TopologyRouteSelector.findRoute(graph, "rp13:1", "rp13:3", emptySet(), now))
    }

    @Test fun refusesUnknownAndSelfDestinations() {
        val graph = TopologyRouteSelector.Snapshot(
            nodes = listOf(TopologyRouteSelector.Node("rp13:1")),
            links = emptyList()
        )
        assertNull(TopologyRouteSelector.findRoute(graph, "rp13:1", "rp13:99", setOf(99), now))
        assertNull(TopologyRouteSelector.findRoute(graph, "rp13:1", "rp13:1", setOf(1), now))
    }
}
