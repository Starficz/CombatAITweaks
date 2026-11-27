package org.starficz.combataitweaks.oracle

// Offline only. The draft-3 search's orchestrator (user, 2026-11-27, decisions-1 "no fixed pipeline"):
// - one joint incumbent plan per fight per decision: the assignment, every ship's line, the releases, and every fire /
//   flux / system / facing choice ([FightPlan]);
// - every candidate is raced against the full current incumbent, everything else as it stands, paired under shared
//   salts ([PairedRace]); an accepted change is an improvement given all the other current choices;
// - passes over the plan: assignment -> movement lines (one ship at a time, most endangered first) -> releases ->
//   fire / flux / system / facing; repeated until a full pass changes nothing, or the budget is spent;
// - dirty tracking: an accepted change marks what it can affect, and later passes re-race only the marked items
//   ([FightProc.onAssign], [FightProc.onLine], [FightProc.onChannel] hold the rules; STATE.md lists them);
// - each decision starts cold.
// Fights are searched independently but share sims: each sim flies one variant of every fight's plan and each fight
// reads its own value (fights don't interact within the horizon: v4's cluster rule, as O2's search did). Sim 0 of a
// round flies every fight's race base; sim j its j-th live challenger (a fight with fewer flies its base there).
// Nothing here runs a sim: [sampler] does (SearchDrive.kt, the executor's flight; the unit tests a known function).

import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import org.starficz.combataitweaks.plan.Cover
import org.starficz.combataitweaks.plan.FireStance
import org.starficz.combataitweaks.plan.FluxMode

/** The per-ship, per-node channels raced as one item each (their values as ordinals: FireStance, FluxMode, system 0/1, Cover). */
internal enum class Chan(val key: String) { FIRE("fire"), FLUX("flux"), SYS("sys"), COVER("cover");
    fun name(v: Int): String = when (this) {
        FIRE -> FireStance.entries[v].name; FLUX -> FluxMode.entries[v].name; SYS -> if (v == 1) "USE" else "HOLD"; COVER -> Cover.entries[v].name }
}

/** One ship's part of a plan: its line (a rank per node), released or not, and its channels per node. */
internal class ShipPlan(val nodes: Int) {
    var ranks = IntArray(nodes)
    var released = false
    /** Probes only: one absolute direction ([Dir] code) held the whole run; -1: the line. */
    var fixedDir = -1
    val fire = Array(nodes) { FireStance.EFFICIENT }
    val flux = Array(nodes) { FluxMode.SHIELD }
    val sys = BooleanArray(nodes)
    val cover = Array(nodes) { Cover.MIDDLE }

    fun copy(): ShipPlan = ShipPlan(nodes).also { c ->
        c.ranks = ranks.copyOf(); c.released = released; c.fixedDir = fixedDir
        fire.copyInto(c.fire); flux.copyInto(c.flux); sys.copyInto(c.sys); cover.copyInto(c.cover)
    }

    fun get(ch: Chan, d: Int): Int = when (ch) {
        Chan.FIRE -> fire[d].ordinal; Chan.FLUX -> flux[d].ordinal; Chan.SYS -> if (sys[d]) 1 else 0; Chan.COVER -> cover[d].ordinal }

    fun set(ch: Chan, d: Int, v: Int) {
        when (ch) {
            Chan.FIRE -> fire[d] = FireStance.entries[v]
            Chan.FLUX -> flux[d] = FluxMode.entries[v]
            Chan.SYS -> sys[d] = v == 1
            Chan.COVER -> cover[d] = Cover.entries[v]
        }
    }
}

/** One fight's plan: its assignment candidate and its ships' parts. */
internal class FightPlan(var assign: Int, val ships: Array<ShipPlan>) {
    fun copy(): FightPlan = FightPlan(assign, Array(ships.size) { ships[it].copy() })
}

/** One fight's search facts at the root. */
internal class FightSetup(
    val index: Int,
    /** Its controlled ships' ids and agent indices, in plan order. */
    val ids: List<String>,
    val agents: IntArray,
    /** Its enemies' count (the state bucket). */
    val enemies: Int,
    /** Assignment candidates' labels (index = FightPlan.assign). */
    val assignLabels: List<String>,
    /** Per ship: ranks open attacking and released (the root's allowed counts, at least 1). */
    val attackOptions: IntArray, val releasedOptions: IntArray,
    /** Per ship, per node, per [Chan]: the values open (ordinals), the default first. */
    val options: Array<Array<Array<IntArray>>>,
) {
    val n get() = ids.size
}

/** One sim's outcome: per fight its value, the fleet's value, and per agent its effective HP at the start, lost, and death. */
internal class SimOut(val fight: DoubleArray, val fleet: Double, val hp0: DoubleArray, val hpLost: DoubleArray, val died: BooleanArray,
                      val cpu: CpuSplit = CpuSplit())

/** One race: [arms] against [base], each paired under shared salts. */
internal class RaceReq(val fight: Int, val what: String, val state: String, val base: FightPlan, val arms: List<FightPlan>, cfg: SearchConfig,
                       /** [base] is the fight's incumbent (its sims feed the endangerment). */
                       val baseIsIncumbent: Boolean) {
    val races = arms.map { PairedRace(cfg) }
    val ends = Array(arms.size) { RaceEnd.RUNNING }
    var sims = 0
    /** The accepted arm (the largest gain among the winners), -1: none. */
    var winner = -1
        private set

    fun live(): List<Int> = ends.indices.filter { ends[it] == RaceEnd.RUNNING }

    fun update() { for (k in arms.indices) if (ends[k] == RaceEnd.RUNNING) ends[k] = races[k].verdict() }

    fun finish(budgetOut: Boolean) {
        for (k in arms.indices) if (ends[k] == RaceEnd.RUNNING) ends[k] = if (budgetOut) RaceEnd.BUDGET else races[k].verdict(false)
        var best = Double.NEGATIVE_INFINITY
        for (k in arms.indices) if (ends[k] == RaceEnd.WON) { val g = races[k].gain().mean; if (g > best) { best = g; winner = k } }
    }
}

/** One pass of one fight: what was dirty at its start, what it changed. */
internal class PassLog(val pass: Int, val dirty: List<String>) { val changes = ArrayList<String>() }

/** One channel item's race, for the log and the labels. */
internal class ChanRace(val ship: Int, val node: Int, val chan: Chan, val current: Int, val alts: List<Int>, val ends: List<RaceEnd>,
                        val gains: List<Paired>, val winner: Int)

internal class PassSearch(private val cfg: SearchConfig, private val setups: List<FightSetup>, private val budget: Int,
                          private val sampler: (Int, Array<FightPlan>) -> SimOut, private val pool: ExecutorService? = null) {
    /** Sims spent (probes included when passed to [run]). */
    var sims = 0
        private set
    var budgetOut = false
        private set
    val cpu = CpuSplit()

    /** The passes from [saltBase] (a new salt per round); [danger0] per fight per ship the starting endangerment; [spent] sims so far. */
    fun run(saltBase: Int, danger0: List<DoubleArray>?, spent: Int = 0): List<FightProc> {
        sims = spent
        val procs = setups.mapIndexed { f, s -> FightProc(s, cfg, this, danger0?.getOrNull(f)) }
        val its = procs.map { it.process().iterator() }
        val reqs = arrayOfNulls<RaceReq>(procs.size)
        for (f in procs.indices) reqs[f] = next(its[f])
        var round = 0
        while (reqs.any { it != null }) {
            if (sims >= budget) {
                budgetOut = true
                for (f in reqs.indices) reqs[f]?.let { it.finish(true); reqs[f] = next(its[f]) }
                continue
            }
            round(saltBase + round++, procs, reqs, its)
        }
        return procs
    }

    private fun next(it: Iterator<RaceReq>): RaceReq? = if (it.hasNext()) it.next() else null

    private fun round(salt: Int, procs: List<FightProc>, reqs: Array<RaceReq?>, its: List<Iterator<RaceReq>>) {
        val live = reqs.map { it?.live() ?: emptyList() }
        val width = 1 + live.maxOf { it.size }
        val plans = List(width) { j -> Array(procs.size) { f ->
            val r = reqs[f]
            if (r == null) procs[f].plan else if (j == 0) r.base else live[f].getOrNull(j - 1)?.let { r.arms[it] } ?: r.base } }
        val mx = java.lang.management.ManagementFactory.getThreadMXBean()
        val c0 = mx.currentThreadCpuTime
        val outs = runAll(plans.map { p -> { sampler(salt, p) } })
        // bookkeeping: this thread's CPU less the sim it ran itself (the first job)
        cpu.book += maxOf(0L, mx.currentThreadCpuTime - c0 - (outs[0].cpu.fork + outs[0].cpu.sim + outs[0].cpu.value))
        sims += width
        for (o in outs) { cpu.fork += o.cpu.fork; cpu.sim += o.cpu.sim; cpu.value += o.cpu.value; cpu.book += o.cpu.book }
        for (f in procs.indices) {
            val r = reqs[f] ?: continue
            val base = outs[0].fight[f]
            for ((j, k) in live[f].withIndex()) { r.races[k].addIncumbent(salt, base); r.races[k].addChallenger(salt, outs[j + 1].fight[f]) }
            r.sims += 1 + live[f].size
            if (r.baseIsIncumbent) procs[f].observe(outs[0])
            r.update()
            if (r.live().isEmpty()) { r.finish(false); reqs[f] = next(its[f]) }
        }
    }

    private fun <T> runAll(jobs: List<() -> T>): List<T> {
        val p = pool
        if (p == null || jobs.size <= 1) return jobs.map { it() }
        val fs = jobs.drop(1).map { j -> p.submit(Callable { j() }) }
        val first = jobs[0]()
        return listOf(first) + fs.map { it.get() }
    }
}

/** A fight-size bucket for the stop reasons' state type (decision O2). */
internal fun sizeBucket(n: Int): String = when { n <= 1 -> "1"; n <= 3 -> "2-3"; n <= 7 -> "4-7"; else -> "8+" }

/** One fight's passes over its joint incumbent plan (a coroutine yielding races; [PassSearch] runs them). */
internal class FightProc(val s: FightSetup, private val cfg: SearchConfig, private val eng: PassSearch, danger0: DoubleArray?) {
    private val n = s.n
    private val nodes = cfg.nodes.size
    var plan = FightPlan(0, Array(n) { ShipPlan(cfg.nodes.size) })
        private set
    private var dirtyAssign = true
    private val dirtyLine = BooleanArray(n) { true }
    private val tested = BooleanArray(n)
    private val dirtyCh = Array(n) { Array(nodes) { BooleanArray(Chan.entries.size) { true } } }
    val passes = ArrayList<PassLog>()
    /** converged / budget / passes (the pass cap). */
    var stop = "converged"
        private set
    val lineRaces = Array(n) { ArrayList<LineRace>() }
    val chanRaces = ArrayList<ChanRace>()
    val releases = ArrayList<ReleaseLog>()
    val stops = ArrayList<Stop>()
    private val d0 = danger0?.copyOf() ?: DoubleArray(n)
    private val dSum = DoubleArray(n)
    private var dN = 0

    /** Endangerment now (§5.4.3, decision R3): effective HP lost / effective HP at the root, mean over the incumbent's sims since it last changed. */
    fun danger(): DoubleArray = if (dN == 0) d0.copyOf() else DoubleArray(n) { dSum[it] / dN }

    private var vSum = 0.0
    private var vSum2 = 0.0

    fun observe(o: SimOut) {
        for (k in 0 until n) { val a = s.agents[k]; dSum[k] += o.hpLost[a] / maxOf(1e-9, o.hp0[a]) }
        dN++
        val v = o.fight[s.index]; vSum += v; vSum2 += v * v
    }

    /** The incumbent's value: mean ± SE over its sims since it last changed (one per salt). */
    fun value(): Paired {
        if (dN == 0) return Paired(Double.NaN, Double.NaN, 0)
        val m = vSum / dN
        val sd = if (dN < 2) Double.NaN else kotlin.math.sqrt(maxOf(0.0, (vSum2 - dN * m * m) / (dN - 1)))
        return Paired(m, sd / kotlin.math.sqrt(dN.toDouble()), dN)
    }

    private fun accept(p: FightPlan) { plan = p; dSum.fill(0.0); dN = 0; vSum = 0.0; vSum2 = 0.0 }

    /** Most endangered first. */
    private fun order(): IntArray { val d = danger(); return (0 until n).sortedWith(compareBy<Int>({ -d[it] }, { it })).toIntArray() }

    // the dependency rules (decisions-1 item 4; the ones marked "ours" are reported as unsure)
    /** A new assignment: every line in the fight (released ships' lines included). */
    private fun onAssign() { dirtyLine.fill(true) }

    /**
     * A line or release change of ship [k]: the other ships' lines in the fight; the kill times of their focus
     * targets, read as the assignment item (its candidates are judged on them); ours: [k]'s own channel items.
     */
    private fun onLine(k: Int) {
        for (j in 0 until n) if (j != k) dirtyLine[j] = true
        dirtyAssign = true
        for (d in 0 until nodes) dirtyCh[k][d].fill(true)
    }

    /** A ship's own fire / flux / system / facing change: that ship's line. */
    private fun onChannel(k: Int) { dirtyLine[k] = true }

    private fun dirtyItems(): List<String> {
        val out = ArrayList<String>()
        if (dirtyAssign && s.assignLabels.size > 1) out += "assign"
        for (k in 0 until n) if (dirtyLine[k]) out += "line " + s.ids[k]
        for (k in 0 until n) if (!tested[k]) out += "release " + s.ids[k]
        var c = 0
        for (k in 0 until n) for (d in 0 until nodes) for (x in dirtyCh[k][d]) if (x) c++
        if (c > 0) out += "channels $c"
        return out
    }

    fun process(): Sequence<RaceReq> = sequence { passLoop() }

    private suspend fun SequenceScope<RaceReq>.passLoop() {
        while (true) {
            val log = PassLog(passes.size + 1, dirtyItems())
            passes += log
            assignPhase(log)
            linePhase(log)
            releasePhase(log)
            channelPhase(log)
            if (eng.budgetOut) { stop = "budget"; return }
            if (log.changes.isEmpty()) { stop = "converged"; return }
            if (passes.size >= cfg.maxPasses) { stop = "passes"; return }
        }
    }

    private fun state(node: Int, chan: String) = "f${sizeBucket(n)}v${sizeBucket(s.enemies)} n$node $chan"

    private suspend fun SequenceScope<RaceReq>.race(what: String, node: Int, chan: String, base: FightPlan, arms: List<FightPlan>): RaceReq? {
        if (eng.budgetOut || arms.isEmpty()) return null
        val r = RaceReq(s.index, what, state(node, chan), base, arms, cfg, base === plan)
        yield(r)
        for (k in arms.indices) { val g = r.races[k].gain(); stops += Stop(if (arms.size > 1) "$what #$k" else what, r.ends[k], g.mean, g.se, g.n, r.state) }
        return r
    }

    private suspend fun SequenceScope<RaceReq>.assignPhase(log: PassLog) {
        if (!dirtyAssign) return
        dirtyAssign = false
        val alts = s.assignLabels.indices.filter { it != plan.assign }
        val arms = alts.map { c -> plan.copy().also { it.assign = c } }
        val r = race("assign", 0, "assign", plan, arms) ?: return
        if (r.winner >= 0) { accept(arms[r.winner]); log.changes += "assign " + s.assignLabels[alts[r.winner]]; onAssign() }
    }

    private suspend fun SequenceScope<RaceReq>.linePhase(log: PassLog) {
        for (k in order()) {
            if (eng.budgetOut) return
            if (!dirtyLine[k]) continue
            dirtyLine[k] = false
            val opts = if (plan.ships[k].released) s.releasedOptions[k] else s.attackOptions[k]
            val (_, changed) = sweep(k, opts, plan, true)
            if (changed) { log.changes += "line " + s.ids[k] + " " + plan.ships[k].ranks.joinToString(""); onLine(k) }
        }
    }

    /**
     * One aggressive-first depth-first sweep of ship [k]'s line from [start] ([live]: on the incumbent, each win
     * accepted at once; else on a trial plan); the plan it ends with and whether it changed.
     */
    private suspend fun SequenceScope<RaceReq>.sweep(k: Int, opts: Int, start: FightPlan, live: Boolean): Pair<FightPlan, Boolean> {
        val ls = LineSearch(nodes, IntArray(nodes) { opts }, incumbentSuffix = true, start = start.ships[k].ranks)
        var cur = start; var changed = false
        while (true) {
            val c = ls.next() ?: break
            val (node, rank) = ls.trying()
            val arm = cur.copy().also { it.ships[k].ranks = c.copyOf() }
            val r = race("line " + s.ids[k] + " n$node r$rank" + (if (live) "" else " rel"), node, "line", cur, listOf(arm)) ?: break
            ls.resolve(c, r.ends[0], r.races[0].gain(), r.sims)
            if (r.winner == 0) { cur = arm; changed = true; if (live) accept(arm) }
        }
        lineRaces[k] += ls.races
        return cur to changed
    }

    /** Each ship tested once per decision (decision C5), most endangered first; a kept release stays. */
    private suspend fun SequenceScope<RaceReq>.releasePhase(log: PassLog) {
        for (k in order()) {
            if (eng.budgetOut) return
            if (tested[k] || plan.ships[k].released) continue
            tested[k] = true
            // the released search starts from rank 0 of the 8-direction order (decision C6), on a trial plan
            val start = plan.copy().also { it.ships[k].released = true; it.ships[k].ranks = IntArray(nodes) }
            val (best, _) = sweep(k, s.releasedOptions[k], start, false)
            if (eng.budgetOut) return
            // kept only if it beats keep-attacking (the incumbent) by more than replaceZ SE on replaceMinSalts salts
            val r = race("release " + s.ids[k], 0, "release", plan, listOf(best)) ?: return
            val g = r.races[0].gain()
            val kept = r.winner == 0
            releases += ReleaseLog(s.ids[k], danger()[k], r.ends[0], g.mean, g.se, g.n, kept)
            if (kept) { accept(best); log.changes += "release " + s.ids[k] + " " + best.ships[k].ranks.joinToString(""); onLine(k) }
        }
    }

    private suspend fun SequenceScope<RaceReq>.channelPhase(log: PassLog) {
        for (k in order()) for (d in 0 until nodes) for (ch in Chan.entries) {
            if (eng.budgetOut) return
            if (!dirtyCh[k][d][ch.ordinal]) continue
            dirtyCh[k][d][ch.ordinal] = false
            val cur = plan.ships[k].get(ch, d)
            val alts = s.options[k][d][ch.ordinal].filter { it != cur }
            if (alts.isEmpty()) continue
            val arms = alts.map { v -> plan.copy().also { it.ships[k].set(ch, d, v) } }
            val r = race(ch.key + " " + s.ids[k] + " n$d", d, ch.key, plan, arms) ?: return
            chanRaces += ChanRace(k, d, ch, cur, alts, r.ends.toList(), r.races.map { it.gain() }, r.winner)
            if (r.winner >= 0) {
                accept(arms[r.winner]); log.changes += ch.key + " " + s.ids[k] + " n$d " + ch.name(alts[r.winner]); onChannel(k)
            }
        }
    }
}
