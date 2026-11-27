package org.starficz.combataitweaks.oracle

// Offline only (oracle-speed). The tactical oracle's per-decision diagnostics (OracleConfig.diag, REPLAY_ORACLE_DIAG):
// where a decision's time goes (each sample's phases: the root's start, i.e. a new sim or a planning fork of the world;
// the tree's decision points; the continuation; the results; the value; and the search's own bookkeeping on the
// calling thread), the process's CPU and GC beside it, and per root node (ship x channel group) its trace over the
// waves (best arm, live and explored arms, every other live arm's paired gain on the best with its standard error),
// so stopping rules can be replayed offline. Never changes a decision.

import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicLongArray

internal class OracleDiag(private val ships: Int, private val groups: Int) {
    companion object {
        /** The sample phases' names, in [phases] order (wall ns summed over the threads; the last: samples). */
        val PHASES = listOf("start", "tree", "cont", "results", "value")
        /** The bookkeeping's names, in [book] order (wall ns on the calling thread). */
        val BOOK = listOf("select", "record", "race", "settle", "label")

        fun processCpu(): Long = (ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean)?.processCpuTime ?: -1L
        fun gcMs(): Long = ManagementFactory.getGarbageCollectorMXBeans().sumOf { maxOf(0L, it.collectionTime) }
    }

    val phases = AtomicLongArray(PHASES.size + 1)
    val book = LongArray(BOOK.size)
    var sampleWall = 0L
    var stopped = "budget"
    val frozenAt = IntArray(ships * groups) { -1 }
    private val proc0 = processCpu()
    private val gc0 = gcMs()
    private val wall0 = System.nanoTime()
    /** Per root node, its per-wave trace as JSON array items. */
    private val traces = Array(ships * groups) { StringBuilder() }
    private var waves = 0

    /** After a wave's race: every root node's state now. */
    fun wave(trees: Array<Array<OBandit>>, c: BanditConfig) {
        for (s in 0 until ships) for (g in 0 until groups) {
            val b = trees[s][g]
            val sb = traces[s * groups + g]
            if (waves > 0) sb.append(',')
            val best = b.best(c)
            sb.append('[').append(best).append(',').append(b.liveCount()).append(',').append(b.added).append(",[")
            var first = true
            if (best >= 0) for (a in 0 until b.added) {
                if (a == best || !b.alive[a]) continue
                val gn = b.gain(a, best)
                if (gn.n < 2) continue
                if (!first) sb.append(','); first = false
                sb.append('[').append(a).append(',').append(r1(gn.mean)).append(',').append(r1(gn.se)).append(',').append(gn.n).append(']')
            }
            sb.append("]]")
        }
        waves++
    }

    private fun r1(v: Double) = if (v.isNaN() || v.isInfinite()) "null" else (Math.round(v * 10.0) / 10.0).toString()

    /** The diagnostics as they stand at [sims] samples. */
    fun snapshot(sims: Int, trees: Array<Array<OBandit>>): Snap {
        val nodes = (0 until ships * groups).map { k ->
            val b = trees[k / groups][k % groups]
            var deep = 0; var deepVisits = 0L
            b.walk { if (it !== b) { deep++; deepVisits += it.visits } }
            NodeDiag(k / groups, k % groups, b.size, b.added, b.liveCount(), b.size - b.liveCount() - (b.size - b.added), b.revived,
                frozenAt[k], deep, deepVisits, IntArray(b.added) { b.n[it] }, IntArray(b.added) { b.droppedAt[it] }, traces[k].toString())
        }
        return Snap(sims, LongArray(phases.length()) { phases.get(it) }, book.clone(), sampleWall, stopped, processCpu() - proc0, gcMs() - gc0,
            System.nanoTime() - wall0, waves, nodes)
    }

    class NodeDiag(val ship: Int, val group: Int, val size: Int, val added: Int, val alive: Int, val dropped: Int, val revived: Int,
                   val frozenAt: Int, val deepNodes: Int, val deepVisits: Long, val n: IntArray, val droppedAt: IntArray, val trace: String)

    class Snap(val sims: Int, val phases: LongArray, val book: LongArray, val sampleWall: Long, val stopped: String, val procCpu: Long,
               val gcMs: Long, val wall: Long, val waves: Int, val nodes: List<NodeDiag>)
}
