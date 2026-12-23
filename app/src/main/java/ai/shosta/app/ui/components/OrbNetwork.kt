package ai.shosta.app.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/** Plain 2D point in unitless canvas coordinates; JVM-testable. */
data class Vec2(val x: Float, val y: Float)

data class OrbEdge(val a: Int, val b: Int)

data class OrbNetworkModel(val nodes: List<Vec2>, val edges: List<OrbEdge>) {
    val edgeCount: Int get() = edges.size
}

/**
 * Deterministic generator for the signature "connecting your AI" network.
 *
 * Guarantees (covered by unit tests):
 *  - exactly [nodeCount] nodes (default 100), none overlapping the canvas
 *  - at full progress: exactly [nodeCount] edges; the first 99 form a
 *    spanning tree (every node reachable), the last is one added cross-link
 *  - never duplicate edges; never invalid indices; nodes stay inside the
 *    given canvas box
 *  - organic, evenly distributed placement (sunflower/phyllotaxis + seeded
 *    radial jitter). NOT a grid and NOT a random messy cluster
 *  - fully deterministic for a given seed
 *
 * @param width  canvas width in px (unitless; the component scales as needed)
 * @param height canvas height in px
 */
object OrbNetworkGenerator {

    private const val GOLDEN_ANGLE = 2.39996322972865332f // radians (~137.5 deg)

    fun generate(seed: Long, width: Float, height: Float, nodeCount: Int = 100): OrbNetworkModel {
        require(width > 0f && height > 0f) { "canvas must be non-empty" }
        require(nodeCount >= 2) { "need at least 2 nodes" }

        // ---- 1) sunflower placement --------------------------------------
        val rng = Random(seed)
        val cx = width / 2f
        val cy = height / 2f
        val rx = width * 0.42f
        val ry = height * 0.42f
        val nodes = ArrayList<Vec2>(nodeCount)
        for (i in 0 until nodeCount) {
            val frac = (i + 0.5f) / nodeCount
            val r = sqrt(frac)
            val theta = i * GOLDEN_ANGLE + rng.nextFloat() * 0.12f
            // independent x/y radii + small deterministic jitter -> organic
            val jitter = (rng.nextFloat() - 0.5f) * 0.10f * (0.5f + frac)
            val px = cx + cos(theta) * (rx * (r + jitter))
            val py = cy + sin(theta) * (ry * (r + jitter))
            nodes += Vec2(px.coerceIn(0f, width), py.coerceIn(0f, height))
        }

        // ---- 2) spanning tree via Prim over distance, seeded tie-break ----
        val inTree = BooleanArray(nodeCount)
        val chosen = ArrayList<OrbEdge>(nodeCount)
        inTree[0] = true
        val tieBreak = LongArray(nodeCount) { idx -> rng.nextLong() }
        fun edgeKey(a: Int, b: Int) = if (a < b) a.toLong() shl 32 or b.toLong() else b.toLong() shl 32 or a.toLong()
        val used = HashSet<Long>(nodeCount * 2)
        while (chosen.size < nodeCount - 1) {
            var bestA = -1
            var bestB = -1
            var bestDist = Float.MAX_VALUE
            var bestKey = Long.MAX_VALUE
            for (a in 0 until nodeCount) {
                if (!inTree[a]) continue
                for (b in 0 until nodeCount) {
                    if (inTree[b]) continue
                    val dx = nodes[a].x - nodes[b].x
                    val dy = nodes[a].y - nodes[b].y
                    val d = dx * dx + dy * dy
                    val key = tieBreak[a] xor tieBreak[b]
                    if (d < bestDist || (d == bestDist && key < bestKey)) {
                        bestDist = d
                        bestKey = key
                        bestA = a
                        bestB = b
                    }
                }
            }
            chosen += OrbEdge(bestA, bestB)
            used += edgeKey(bestA, bestB)
            inTree[bestB] = true
        }

        // ---- 3) one final cross-link spanning largest leftover gap --------
        var cross: OrbEdge? = null
        var crossDist = -1f
        for (a in 0 until nodeCount) for (b in a + 1 until nodeCount) {
            if (used.contains(edgeKey(a, b))) continue
            val dx = nodes[a].x - nodes[b].x
            val dy = nodes[a].y - nodes[b].y
            val d = dx * dx + dy * dy
            if (d > crossDist) { crossDist = d; cross = OrbEdge(a, b) }
        }
        if (cross != null) chosen += cross

        return OrbNetworkModel(nodes, chosen)
    }
}

/** Edges that should be visible at [progress] (0..1); 100 max. */
fun OrbNetworkModel.edgesVisibleAt(progress: Float): Int =
    // +epsilon protects the exact x/100 boundaries against float rounding
    floor(progress.coerceIn(0f, 1f) * edges.size + 1e-4f).toInt().coerceIn(0, edges.size)

@Composable
fun OrbNetwork(
    progress: Float, // 0f..1f — bound to REAL download bytes
    modifier: Modifier = Modifier,
    seed: Long = 0x5EEDL,
    animate: Boolean = true,
    baseColor: Color = Color(0xFF2563EB),
    nodeColor: Color = Color(0xFF3B82F6),
) {
    var dims by remember { androidx.compose.runtime.mutableStateOf(0f to 0f) }
    val density = LocalDensity.current

    // Clock advances only when animation is enabled (reduced-motion = fully static).
    // plain mutableStateOf(Float) kept for compiler-version safety
    val clock = remember { androidx.compose.runtime.mutableStateOf(0f) }
    androidx.compose.runtime.LaunchedEffect(animate) {
        while (true) {
            if (animate) {
                clock.value += 0.016f
                kotlinx.coroutines.delay(16)
            } else {
                kotlinx.coroutines.delay(1000) // idle cheaply; static frame
            }
        }
    }
    val time = if (animate) clock.value else 0f

    // Layout depends only on canvas size + seed → generated once per size change.
    val model = remember(seed, dims) {
        val (w, h) = dims
        if (w <= 0f || h <= 0f) null else OrbNetworkGenerator.generate(seed, w, h, 100)
    }

    val nodeRadiusPx = with(density) { 4.2.dp.toPx() }
    val lineWidthPx = with(density) { 1.6.dp.toPx() }

    Box(
        modifier.fillMaxSize().onGloballyPositioned { coords ->
            val sz = coords.size
            val w = sz.width.toFloat()
            val h = sz.height.toFloat()
            if (w != dims.first || h != dims.second) dims = w to h
        },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val m = model ?: return@Canvas
            val visible = m.edgesVisibleAt(progress)

            // connections first (behind nodes)
            drawEdges(m, visible, lineWidthPx, baseColor, time)

            // nodes: hover amplitude is deliberately tiny (organic, not jittery)
            for ((i, n) in m.nodes.withIndex()) {
                val hoverX = if (animate) sin(time * 1.7f + i * 0.9f) * 1.6f + cos(time * 1.1f + i * 1.7f) * 1.4f else 0f
                val hoverY = if (animate) cos(time * 1.3f + i * 2.1f) * 1.5f else 0f
                val px = n.x + hoverX
                val py = n.y + hoverY
                val r = nodeRadiusPx * (0.9f + 0.18f * sin(time * 2.1f + i * 0.53f))
                drawCircle(
                    brush = Brush.radialGradient(
                        0.0f to nodeColor.copy(alpha = 1f),
                        0.65f to nodeColor.copy(alpha = 0.95f),
                        1.0f to nodeColor.copy(alpha = 0.55f),
                        center = Offset(px, py),
                        radius = r * 2.6f,
                    ),
                    radius = r,
                    center = Offset(px, py),
                )
            }
        }
    }
}

private fun DrawScope.drawEdges(
    model: OrbNetworkModel,
    visible: Int,
    widthPx: Float,
    color: Color,
    time: Float,
) {
    for (i in 0 until visible) {
        val e = model.edges[i]
        val a = model.nodes[e.a]
        val b = model.nodes[e.b]
        val pulse = 0.62f + 0.33f * sin(time * 2.0f + i * 0.35f)
        drawLine(
            color = color.copy(alpha = pulse),
            start = Offset(a.x, a.y),
            end = Offset(b.x, b.y),
            strokeWidth = widthPx,
            cap = androidx.compose.ui.graphics.StrokeCap.Round,
        )
    }
}
