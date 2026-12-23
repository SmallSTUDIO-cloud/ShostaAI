package ai.shosta.app.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Chunk 2.2 spec: exactly 100 nodes, exactly one cumulative line per 1% of
 * download, spanning-tree-first sequence, connected graph at 100%. */
class OrbNetworkTest {

    private fun gen(seed: Long = 42L, w: Float = 300f, h: Float = 300f) =
        OrbNetworkGenerator.generate(seed = seed, width = w, height = h, nodeCount = 100)

    @Test
    fun exactly100Nodes() {
        assertEquals(100, gen().nodes.size)
    }

    @Test
    fun exactly100EdgesAtFullProgress() {
        assertEquals(100, gen().edges.size)
    }

    @Test
    fun first99EdgesFormSpanningTree_allNodesReachable() {
        val m = gen()
        // union-find over the first 99 edges must connect all 100 nodes
        val parent = IntArray(100) { it }
        fun find(x: Int): Int { var r = x; while (parent[r] != r) r = parent[r]; var c = x; while (parent[c] != r) { val n = parent[c]; parent[c] = r; c = n }; return r }
        fun union(a: Int, b: Int) { val ra = find(a); val rb = find(b); if (ra != rb) parent[ra] = rb }
        for (i in 0 until 99) union(m.edges[i].a, m.edges[i].b)
        val roots = (0 until 100).map { find(it) }.toSet()
        assertEquals("all nodes must be in ONE connected component after 99 edges", 1, roots.size)
    }

    @Test
    fun atEvery1PercentStepEdgesNeverExceedProgressTimes100() {
        val m = gen()
        for (pct in 0..100) {
            val shown = m.edgesVisibleAt(pct / 100f)
            assertEquals("pct=$pct", pct, shown)
        }
    }

    @Test
    fun noDuplicateEdgesAndValidIndices() {
        val m = gen(seed = 7L)
        val seen = HashSet<Long>()
        for ((i, e) in m.edges.withIndex()) {
            assertTrue("edge $i index range", e.a in 0 until 100 && e.b in 0 until 100)
            assertTrue("edge $i self-loop", e.a != e.b)
            val key = if (e.a < e.b) e.a.toLong() shl 32 or e.b.toLong() else e.b.toLong() shl 32 or e.a.toLong()
            assertTrue("duplicate edge at $i: ${e.a}-${e.b}", seen.add(key))
        }
    }

    @Test
    fun connectedGraphAtFull100Edges() {
        val m = gen(seed = 99L)
        val parent = IntArray(100) { it }
        fun find(x: Int): Int { var r = x; while (parent[r] != r) r = parent[r]; return r }
        fun union(a: Int, b: Int) { val ra = find(a); val rb = find(b); if (ra != rb) parent[ra] = rb }
        for (e in m.edges) union(e.a, e.b)
        val roots = (0 until 100).map { find(it) }.toSet()
        assertEquals(1, roots.size)
    }

    @Test
    fun deterministicForSameSeed() {
        val a = gen(seed = 123L)
        val b = gen(seed = 123L)
        assertEquals(a.nodes, b.nodes)
        assertEquals(a.edges, b.edges)
    }

    @Test
    fun differentSeedsDiffer() {
        assertNotEquals(gen(seed = 1L).nodes, gen(seed = 2L).nodes)
    }

    @Test
    fun nodesStayInsideCanvas() {
        val m = gen(seed = 5L, w = 213f, h = 97f)
        for (n in m.nodes) {
            assertTrue("x=${n.x}", n.x in 0f..213f)
            assertTrue("y=${n.y}", n.y in 0f..97f)
        }
    }

    @Test
    fun progressRegressionShrinksVisibleEdgesSafely() {
        val m = gen()
        assertEquals(100, m.edgesVisibleAt(1.0f))
        assertEquals(50, m.edgesVisibleAt(0.5f))
        assertEquals(0, m.edgesVisibleAt(0.0f))
        assertEquals(0, m.edgesVisibleAt(-1.5f))   // clamps
        assertEquals(100, m.edgesVisibleAt(9.9f))  // clamps
    }
}
