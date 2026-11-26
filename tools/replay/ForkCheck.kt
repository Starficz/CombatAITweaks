package org.starficz.combataitweaks.replay

import java.io.File
import org.starficz.combataitweaks.oracle.SimFork
import org.starficz.combataitweaks.plan.CatPolicy
import org.starficz.combataitweaks.plan2.Options
import org.starficz.combataitweaks.sim.VanillaSimParams
import org.starficz.combataitweaks.sim.model.Snapshot

/**
 * The sim fork's proof on captured snapshots (model "fork-check", docs/oracle-design.md §10 E1): on every
 * REPLAY_FORK_EVERY-th snapshot (default 4), runs forked at steps REPLAY_FORK_AT (default 1,40,101,160) must go on
 * bit-identical to the original (every result field and the whole state), under the default CAT policy and, with
 * REPLAY_V4_MODEL, v4's default intents flown with its rollout stand-in (CAT steering, the stand-in's decisions).
 * A fork under a new salt (REPLAY_SALT + 1000) must run and diverge. One line per snapshot and policy to stderr.
 */
class ForkCheck : Model {
    override val name = "fork-check"
    private val every = System.getenv("REPLAY_FORK_EVERY")?.toIntOrNull() ?: 4
    private val at = System.getenv("REPLAY_FORK_AT")?.split(',')?.mapNotNull { it.trim().toIntOrNull() } ?: listOf(1, 40, 101, 160)
    private val salt = System.getenv("REPLAY_SALT")?.toIntOrNull() ?: 0
    private val model by lazy { System.getenv("REPLAY_V4_MODEL")?.takeIf { it.isNotBlank() }?.let { loadRolloutModel(File(it)) } }
    private var n = 0
    private val tot = IntArray(4)
    private val ms = ArrayList<Double>()

    override fun run(s: Snapshot): Map<String, ShipForecast> {
        if (n++ % every != 0) return emptyMap()
        val pols = ArrayList<Pair<String, () -> CatPolicy>>()
        pols += "default" to { CatPolicy() }
        val m = model
        if (m != null && s.cat.isNotEmpty()) pols += "v4" to { Options.build(s).also { it.model = m }.policy(emptyMap()) }
        val steps = s.params.steps
        for ((pn, pol) in pols) {
            val e = SimFork.e1(s, { VanillaSimParams(rollSalt = salt) }, pol, at.filter { it < steps })
            for (x in e) { tot[0]++; if (x.ok) tot[1]++; ms += x.forkMs }
            // a new salt from the fork on: runs, and the results move
            val a = SimFork.start(s, VanillaSimParams(rollSalt = salt), pol())
            a.stepTo(steps / 2)
            val b = SimFork.fork(a, salt = salt + 1000)
            a.stepTo(steps); b.stepTo(steps)
            val ra = a.results(); val rb = b.results()
            val moved = ra.keys.count { id -> SimFork.diffResults(mapOf(id to ra[id]!!), mapOf(id to rb[id]!!), 1).isNotEmpty() }
            val sane = rb.values.all { r -> r.timeline.x.all { it.isFinite() } && (r.outcome?.hullLost?.all { it.isFinite() && it >= -1e-3f } ?: true) }
            tot[2]++; if (moved > 0 && sane) tot[3]++
            System.err.println("forkcheck %.2f %s: %s | new salt: %d of %d ships moved, %s".format(s.time, pn,
                e.joinToString(" ") { x -> "@${x.at} ${if (x.ok) "same" else "DIFF"} (f${x.fighters} m${x.missilesLive} s${x.shotsLive}, %d objs %.1f ms)".format(x.copied, x.forkMs) +
                    (if (x.ok) "" else " results=" + x.results.take(3) + " state=" + x.state.take(3) + " ref=" + x.reference.take(3)) },
                moved, ra.size, if (sane) "sane" else "NOT SANE"))
        }
        return emptyMap()
    }

    fun report() {
        if (tot[0] == 0) return
        val sorted = ms.sorted()
        System.err.println("fork-check: %d forks, %d bit-identical; new-salt forks %d, %d moved and sane; fork ms mean %.1f p50 %.1f max %.1f".format(
            tot[0], tot[1], tot[2], tot[3], ms.average(), sorted[sorted.size / 2], sorted.last()))
    }
}

/**
 * The planning fork's check (model "plan-check"): on every REPLAY_FORK_EVERY-th snapshot with CAT ships, v4's draws
 * run as forks of a world started from the snapshot (a 600 s run, its step 0: [org.starficz.combataitweaks.oracle.PlanFork])
 * against the same draws as sims of the snapshot (Tactical's own path): per draw the whole results' differences and
 * every CAT ship's value (plan2 Score.ship); and a cold v4 decision both ways (intents, draws). Needs REPLAY_V4_MODEL
 * and REPLAY_V4_TERMINAL; runs with the sim's diagnostics off (as the game and the battle loop).
 */
class PlanCheck : Model {
    override val name = "plan-check"
    private val every = System.getenv("REPLAY_FORK_EVERY")?.toIntOrNull() ?: 4
    private val model by lazy { loadRolloutModel(File(System.getenv("REPLAY_V4_MODEL")!!)) }
    private val term by lazy { loadTerminalModel(File(System.getenv("REPLAY_V4_TERMINAL")!!)) }
    private var n = 0
    private val tot = IntArray(6)

    override fun run(s: Snapshot): Map<String, ShipForecast> {
        if (s.cat.isEmpty() || n++ % every != 0) return emptyMap()
        val diag = org.starficz.combataitweaks.sim.SimDebug.diagnostics
        org.starficz.combataitweaks.sim.SimDebug.diagnostics = false
        try {
            val opts = Options.build(s).also { it.model = model; it.terminal = term }
            val back = opts.ships.keys.associateWith { org.starficz.combataitweaks.plan2.Intent(org.starficz.combataitweaks.plan2.Stance.BACK) }
            val parts = ArrayList<String>()
            for ((iname, intents) in listOf("default" to emptyMap(), "back" to back)) for (salt in listOf(1, 2)) {
                val pol = opts.policy(intents)
                val ref = org.starficz.combataitweaks.sim.VanillaSim(s, VanillaSimParams(rollSalt = salt), catPolicy = pol).run()
                val world = SimFork.start(org.starficz.combataitweaks.oracle.Battle.worldSnapshot(s, 12000, s.cat), VanillaSimParams(rollSalt = salt), CatPolicy())
                val fr = org.starficz.combataitweaks.oracle.PlanFork.start(world, opts.policy(intents), salt).results(s.params.steps)
                val d = org.starficz.combataitweaks.oracle.valueDiff(ref, fr, 6)
                val vRef = opts.ships.keys.sumOf { org.starficz.combataitweaks.plan2.Score.ship(it, ref).value.toDouble() }
                val vFork = opts.ships.keys.sumOf { org.starficz.combataitweaks.plan2.Score.ship(it, fr).value.toDouble() }
                tot[0]++; if (vRef == vFork) tot[1]++; if (d.isEmpty()) tot[2]++
                parts += "%s/%d value %s (%.1f vs %.1f) diffs %d%s".format(iname, salt, if (vRef == vFork) "same" else "DIFF", vRef, vFork, d.size,
                    if (d.isEmpty()) "" else " " + d.take(3))
            }
            // a cold decision both ways, its draws under the world's salt (0: the per-ship rolls set at a run's start agree)
            val ta = org.starficz.combataitweaks.plan2.Tactical(v4Pool, carry = false, k = 1, saltBase = 0, model = model, terminal = term)
            val da = ta.run(s)
            val world = SimFork.start(org.starficz.combataitweaks.oracle.Battle.worldSnapshot(s, 12000, s.cat), VanillaSimParams(), CatPolicy())
            val tb = org.starficz.combataitweaks.plan2.Tactical(v4Pool, carry = false, k = 1, saltBase = 0, model = model, terminal = term)
            tb.prepare = { o -> o.simRun = { p, salt -> org.starficz.combataitweaks.oracle.PlanFork.start(world, p, salt).results(s.params.steps) } }
            val db = tb.run(org.starficz.combataitweaks.oracle.PlanFork.exportSnapshot(world, s))
            tot[3]++; if (da.intents == db.intents) tot[4]++; if (da.draws.contentEquals(db.draws)) tot[5]++
            System.err.println("plancheck %.2f: %s | decision intents %s draws %s (sims %d / %d)".format(s.time, parts.joinToString("; "),
                if (da.intents == db.intents) "same" else "DIFF", if (da.draws.contentEquals(db.draws)) "same" else "DIFF", da.sims, db.sims))
        } finally { org.starficz.combataitweaks.sim.SimDebug.diagnostics = diag }
        return emptyMap()
    }

    fun report() {
        if (tot[0] == 0) return
        System.err.println("plan-check: %d draws, values same %d, results identical %d; %d decisions, intents same %d, draws same %d".format(
            tot[0], tot[1], tot[2], tot[3], tot[4], tot[5]))
    }
}

/**
 * The fork's and the sim's cost (model "fork-bench", one thread's CPU): on every REPLAY_FORK_EVERY-th snapshot, after a
 * warm-up, REPLAY_BENCH_N (10) each of: a 10 s sim of the snapshot with CAT steering (the default policy), a fork of
 * that sim at 5 s, a planning fork of a 600 s world at its step 0 and run 10 s, and a fork of the world after 100 s.
 */
class ForkBench : Model {
    override val name = "fork-bench"
    private val every = System.getenv("REPLAY_FORK_EVERY")?.toIntOrNull() ?: 8
    private val reps = System.getenv("REPLAY_BENCH_N")?.toIntOrNull() ?: 10
    private var n = 0
    private val tm = java.lang.management.ManagementFactory.getThreadMXBean()
    private val acc = HashMap<String, ArrayList<Double>>()

    private fun cpu(name: String, f: () -> Unit) {
        // wall time of this thread's work (Windows' thread CPU clock ticks in 15.6 ms); the CPU's total in the report
        val c0 = tm.currentThreadCpuTime; val t0 = System.nanoTime(); f()
        acc.getOrPut(name) { ArrayList() } += (System.nanoTime() - t0) / 1e6
        acc.getOrPut("cpu:$name") { ArrayList() } += (tm.currentThreadCpuTime - c0) / 1e6
    }

    override fun run(s: Snapshot): Map<String, ShipForecast> {
        if (n++ % every != 0) return emptyMap()
        val diag = org.starficz.combataitweaks.sim.SimDebug.diagnostics
        org.starficz.combataitweaks.sim.SimDebug.diagnostics = false
        try {
            val world = SimFork.start(org.starficz.combataitweaks.oracle.Battle.worldSnapshot(s, 12000, s.cat, dropParked = true), VanillaSimParams(), CatPolicy())
            SimFork.shared(world.sim.snap)
            for (warm in 0..1) for (r in 0 until reps) {
                val tag = if (warm == 0) "warm-" else ""
                cpu("${tag}sim10") { org.starficz.combataitweaks.sim.VanillaSim(s, VanillaSimParams(), catPolicy = CatPolicy()).run() }
                val a = SimFork.start(s); a.stepTo(100)
                cpu("${tag}fork@5s") { SimFork.fork(a) }
                cpu("${tag}planfork+10s@0") { org.starficz.combataitweaks.oracle.PlanFork.start(world, CatPolicy(), 1).results(200) }
            }
            world.stepTo(2000)
            for (r in 0 until reps) {
                cpu("worldfork@100s") { SimFork.fork(world) }
                cpu("planfork+10s@100s") { org.starficz.combataitweaks.oracle.PlanFork.start(world, CatPolicy(), 1).results(200) }
            }
            System.err.println("forkbench %.2f: ships %d, fork objects %d".format(s.time, s.ships.size, SimFork.lastCopied.get()))
        } finally { org.starficz.combataitweaks.sim.SimDebug.diagnostics = diag }
        return emptyMap()
    }

    fun report() {
        for ((k, v) in acc.toSortedMap()) if (!k.contains("warm") && !k.startsWith("cpu:")) {
            val s = v.sorted()
            System.err.println("fork-bench %s: n %d, ms mean %.1f p50 %.1f p90 %.1f (thread CPU mean %.1f)".format(k, s.size, s.average(), s[s.size / 2],
                s[(s.size * 9) / 10], acc["cpu:$k"]!!.average()))
        }
    }
}
