package org.starficz.combataitweaks.oracle

// Offline only. The tactical oracle (docs/oracle-design.md §5, §6; milestone O2): from a state (a captured snapshot,
// or the battle harness's running world), a forked tree over decision points 0 / interval / 2 x interval (depth
// configurable), each CAT ship's every channel group a bandit at every node (decoupled over ships and groups, §5.4;
// open-loop over roll salts, §5.2), joint actions sampled from them, every sample flown on to the horizon by the
// continuation (§6.1: iteration 0 the vanilla mimic, its own targeting) and valued per engagement cluster (§5.6:
// v4's per-ship value summed over the cluster plus the learned terminal value; the symmetric team value as a second
// label). Waves of samples share one roll salt (common random numbers among siblings); the race (§5.3) runs on every
// node after every wave. Cold start: nothing carried between decisions.
//
// Sims are not forked at decision points: a sample re-runs its prefix from the root under its salt (a fork costs
// more than the 1.5-3 s prefix it saves, O0's fork bench; the result is the same, E1). One sample serves every
// cluster's bandits at once (clusters don't interact within the horizon: v4's cluster rule, the reason §5.4 searches
// them apart).

import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import kotlin.math.roundToInt
import org.starficz.combataitweaks.plan.CatPolicy
import org.starficz.combataitweaks.plan.Judge
import org.starficz.combataitweaks.plan.MimicController
import org.starficz.combataitweaks.plan2.Score
import org.starficz.combataitweaks.plan2.TerminalFeatures
import org.starficz.combataitweaks.plan2.TerminalModel
import org.starficz.combataitweaks.sim.VanillaSim
import org.starficz.combataitweaks.sim.VanillaSimParams
import org.starficz.combataitweaks.sim.model.DT
import org.starficz.combataitweaks.sim.model.Snapshot

internal class OracleConfig(
    /** Decision points in the tree (0, interval, ...). */
    val depth: Int = 3,
    /** Seconds between decision points (each choice held that long). */
    val interval: Float = 1.5f,
    /** Seconds from the root to the terminal value. */
    val horizon: Float = 10f,
    /** Samples per fleet decision. */
    val sims: Int = 2000,
    /** Samples per wave (one roll salt). */
    val wave: Int = 16,
    val bandit: BanditConfig = BanditConfig(),
    val groups: List<OGroup> = OGroup.parse(null),
    /**
     * The search's objective: false, v4's loss-weighted value (§5.6, the default); true, the symmetric team value
     * (enemies' cost less own cost, REPLAY_ORACLE_VALUE=team). The other is kept as the second label either way.
     */
    val team: Boolean = false,
    /**
     * The search's objective is the Lanchester strength-ratio value (§5.6 draft 3, REPLAY_ORACLE_VALUE=lanchester:
     * Lanchester.kt), per cluster; the team value and the loss-weighted value are then both kept as second labels.
     */
    val lanchester: Boolean = false,
) {
    val iv: Int get() = (interval / DT).roundToInt()
    val h: Int get() = (horizon / DT).roundToInt()
    fun describe() = "depth=$depth interval=$interval horizon=$horizon sims=$sims wave=$wave groups=${groups.joinToString(",") { it.key }} " +
        "k0=${bandit.k0} widen=${bandit.widen} minSalts=${bandit.minSalts} z=${bandit.z} ucb=${bandit.ucb}" + (if (bandit.scaleFloor != 1.0) " scaleFloor=${bandit.scaleFloor}" else "") + (if (team) " value=team" else "") +
        (if (lanchester) " value=lanchester" else "")
}

/** A run of the root under one salt at the root's step, and its results from the root on ([h] steps). */
internal class RootRun(val run: VanillaSim.Run, val i0: Int, val results: (Int) -> Map<String, VanillaSim.Result>)

/** Where a decision starts. */
internal interface OracleRoot {
    /** Static ship data (owners, reach, worth) the terminal features read. */
    val snap: Snapshot
    val cat: Set<String>
    fun start(salt: Int): RootRun
    /** A run at the root's step to read its state from (never stepped). */
    fun probe(): VanillaSim.Run
}

/** The CAT side flown by the vanilla mimic (every oracle sim's policy: the actions go in as its orders and flags). */
val MIMIC_POLICY: CatPolicy get() = CatPolicy(controller = MimicController)

/** A captured snapshot as the root: a new sim of it per sample ([horizon] steps). */
internal class SnapRoot(snap0: Snapshot, horizon: Int) : OracleRoot {
    override val snap: Snapshot = OracleSpace.withSteps(snap0, horizon)
    override val cat: Set<String> = snap.cat
    override fun start(salt: Int): RootRun {
        val r = VanillaSim(snap, VanillaSimParams(rollSalt = salt), catPolicy = MIMIC_POLICY).Run()
        return RootRun(r, 0) { h -> r.stepTo(minOf(h, r.sim.steps)); r.results() }
    }
    override fun probe(): VanillaSim.Run = VanillaSim(snap, VanillaSimParams(), catPolicy = MIMIC_POLICY).Run()
}

/**
 * The battle harness's world now as the root: a planning fork of it per sample ([PlanFork]; the world mimic-flown);
 * [prep]: the fork's forecast error under its salt (the harness's noise and bias, ForecastError.kt; null: none).
 */
internal class WorldRoot(private val world: VanillaSim.Run, override val snap: Snapshot,
                         private val prep: ((VanillaSim.Run, Int) -> Unit)? = null) : OracleRoot {
    override val cat: Set<String> = snap.cat
    override fun start(salt: Int): RootRun {
        val p = PlanFork.start(world, MIMIC_POLICY, salt, prep?.let { f -> { r: VanillaSim.Run -> f(r, salt) } })
        return RootRun(p.run, p.i0) { h -> p.results(h) }
    }
    override fun probe(): VanillaSim.Run = world
}

/**
 * Beyond the tree's last decision point (§6.1). Iteration 0 ([MIMIC]): the vanilla mimic's own decisions, its own
 * targeting (the held target released at the tree's end). Iteration k: a policy re-deciding every [every] steps.
 */
internal fun interface Continuation {
    /** Flies [run] from step [from] (its next) to [to]; the CAT ships of [st]. */
    fun fly(run: VanillaSim.Run, st: OracleState, from: Int, to: Int, every: Int)

    companion object { val MIMIC = Continuation { _, _, _, _, _ -> } }
}

/** Iteration k's continuation: [policy] picks each live CAT ship's action at every decision point, [actuator] flies it. */
internal class PolicyContinuation(private val policy: (VanillaSim.Run, ShipSpace) -> IntArray, private val actuator: Actuator = MimicActuator) : Continuation {
    override fun fly(run: VanillaSim.Run, st: OracleState, from: Int, to: Int, every: Int) {
        var i = from
        while (i < to) {
            run.stepTo(i)
            for (s in st.ships) { val a = run.sim.agents[s.agent]; if (run.sim.alive(a)) actuator.apply(run, a, policy(run, s), i, minOf(to, i + every)) }
            i += every
        }
    }
}

/**
 * One explored arm at one node: its channel codes, visits, salts, mean value, paired advantage and gain on the node's
 * best; the second label's mean and gain; under the Lanchester value ([third]) also the loss-weighted value's.
 */
internal class ArmLabel(val codes: IntArray, val n: Int, val salts: Int, val mean: Double, val adv: Double, val advSe: Double,
               val gain: Double, val gainSe: Double, val team: Double, val teamGain: Double, val alive: Boolean, val dropped: Int,
               val third: Boolean = false, val net: Double = Double.NaN, val netGain: Double = Double.NaN)

/** One node's bandit: its depth, visits, best arm, explored arms. */
internal class NodeLabel(val depth: Int, val visits: Int, val best: Int, val arms: List<ArmLabel>) {
    val bestCodes: IntArray? get() = arms.getOrNull(best)?.codes
}

/** One channel group of one ship: the root node, then each later node along the chosen branch. */
internal class GroupLabel(val group: OGroup, val nodes: List<NodeLabel>)

/** One ship's label at one budget: its joint action at the root, its planned actions at the later decision points. */
internal class ShipLabel(val space: ShipSpace, val action: IntArray, val plan: List<IntArray>, val groups: List<GroupLabel>)

/** A fleet decision at one budget. */
internal class OracleDecision(val sims: Int, val cpuNs: Long, val wallNs: Long, val ships: List<ShipLabel>, val state: OracleState) {
    fun action(): Map<Int, IntArray> = ships.associate { it.space.agent to it.action }
}

internal class Oracle(val cfg: OracleConfig, private val pool: ExecutorService?, private val terminal: TerminalModel?,
             private val actuator: Actuator = MimicActuator, private val cont: Continuation = Continuation.MIMIC,
             /** A stand-in for [sample] (unit tests: a known value function); null: the sim. */
             private val sampler: ((OracleRoot, OracleState, Int, Array<IntArray>) -> DoubleArray)? = null) {
    private val nCh = OChannel.entries.size

    /**
     * One sample: [plan] (per ship of [st]: depth x channels codes) flown from [root] under [salt]; per cluster value
     * then team value (then, under [OracleConfig.lanchester], the Lanchester value).
     */
    fun sample(root: OracleRoot, st: OracleState, salt: Int, plan: Array<IntArray>, depth: Int = cfg.depth): DoubleArray {
        val rr = root.start(salt)
        val run = rr.run
        // the Lanchester value's sides at the run's start (its root step, before anything is flown)
        val dps = if (cfg.lanchester) Lanchester.dpsOf(root.snap, st.ids) else null
        val s0 = dps?.let { Lanchester.clusters(run, st, it, cfg.horizon) }
        val iv = cfg.iv
        for (d in 0 until depth) {
            val i = rr.i0 + d * iv
            // (a world near its end: a planning fork has fewer steps left than the tree)
            if (i >= run.sim.steps) break
            run.stepTo(i)
            for ((k, s) in st.ships.withIndex()) {
                val a = run.sim.agents[s.agent]
                if (run.sim.alive(a)) actuator.apply(run, a, plan[k].copyOfRange(d * nCh, d * nCh + nCh), i, i + iv)
            }
        }
        cont.fly(run, st, minOf(run.sim.steps, rr.i0 + depth * iv), minOf(run.sim.steps, rr.i0 + cfg.h), iv)
        val v = value(st, root.snap, rr.results(cfg.h))
        if (dps == null || s0 == null) return v
        // the run at the horizon now (results stepped it there)
        return v + Lanchester.deltas(s0, Lanchester.clusters(run, st, dps, cfg.horizon))
    }

    /** Per cluster: its CAT ships' v4 value plus its part of the terminal value; then per cluster the team value. */
    fun value(st: OracleState, snap: Snapshot, r: Map<String, VanillaSim.Result>): DoubleArray {
        val out = DoubleArray(2 * st.clusters)
        val tm = terminal
        val tShips = tm?.let { TerminalFeatures.ships(snap, r) }
        // the ids of [tShips] in order (TerminalFeatures.ships drops ships without results, a defence or an outcome)
        val tIds = if (tm == null) null else snap.ships.filter { s -> !s.isFighter && !s.isModule && s.owner in 0..1 &&
            r[s.id]?.let { it.defense != null && it.outcome != null } == true }.map { it.id }
        val own = st.ships.firstOrNull()?.let { s -> snap.ships.firstOrNull { it.id == s.id }?.owner } ?: 0
        for (c in 0 until st.clusters) {
            var v = 0.0; var team = 0.0
            for (m in st.clusterShips[c]) {
                val id = st.ids[m]
                v += Score.ship(id, r).value.toDouble()
                Judge.ownCost(id, r).takeIf { it.isFinite() }?.let { team -= it }
            }
            for (e in st.clusterEnemies[c]) Judge.ownCost(st.ids[e], r).takeIf { it.isFinite() }?.let { team += it }
            if (tm != null && tShips != null && tIds != null) {
                // the cluster's part of the fleet's terminal value: its CAT ships and its enemies (the model is linear in sums)
                val ids = HashSet<String>()
                for (m in st.clusterShips[c]) ids += st.ids[m]
                for (e in st.clusterEnemies[c]) ids += st.ids[e]
                v += tm.value(TerminalFeatures.vector(tShips.filterIndexed { k, _ -> tIds[k] in ids }, own))
            }
            out[c] = v; out[st.clusters + c] = team
        }
        return out
    }

    /** Runs [jobs] on the pool (the first on this thread); results in order, with the summed thread CPU. */
    private fun <T> runAll(jobs: List<() -> T>): Pair<List<T>, Long> {
        val mx = java.lang.management.ManagementFactory.getThreadMXBean()
        val cpu = java.util.concurrent.atomic.AtomicLong()
        val timed = jobs.map { j -> { val c0 = mx.currentThreadCpuTime; val r = j(); cpu.addAndGet(mx.currentThreadCpuTime - c0); r } }
        val p = pool
        if (p == null || timed.size <= 1) return timed.map { it() } to cpu.get()
        val fs = timed.drop(1).map { t -> p.submit(Callable { t() }) }
        val first = timed[0]()
        return (listOf(first) + fs.map { it.get() }) to cpu.get()
    }

    /**
     * The search from [root] (salts [saltBase], saltBase + 1, ...: one per wave), its decision at each budget of
     * [checkpoints] (samples; the last ends the search).
     */
    fun decide(root: OracleRoot, saltBase: Int, checkpoints: IntArray = intArrayOf(cfg.sims), state: OracleState? = null): List<OracleDecision> {
        val wall0 = System.nanoTime()
        val st = state ?: OracleSpace.build(root.probe(), root.cat)
        val groups = cfg.groups
        val trees = Array(st.ships.size) { s -> Array(groups.size) { g -> OBandit(groups[g].arms(st.ships[s].root), 0) } }
        val deep = Array(st.ships.size) { s -> Array(groups.size) { g -> groups[g].arms(st.ships[s].deep) } }
        val cps = checkpoints.sorted()
        val out = ArrayList<OracleDecision>()
        if (st.ships.isEmpty()) return cps.map { OracleDecision(0, 0L, 0L, emptyList(), st) }
        var sims = 0; var wave = 0; var cpu = 0L; var ci = 0
        while (ci < cps.size) {
            val salt = saltBase + wave
            val w = cfg.wave
            val plans = Array(w) { Array(st.ships.size) { IntArray(cfg.depth * nCh) } }
            val paths = Array(w) { Array(st.ships.size) { Array(groups.size) { arrayOfNulls<OBandit>(cfg.depth) } } }
            val arms = Array(w) { Array(st.ships.size) { Array(groups.size) { IntArray(cfg.depth) } } }
            for (j in 0 until w) for (s in st.ships.indices) for (g in groups.indices) {
                var b = trees[s][g]
                for (d in 0 until cfg.depth) {
                    val a = b.select(salt, cfg.bandit)
                    paths[j][s][g][d] = b; arms[j][s][g][d] = a
                    val codes = b.arms[a]
                    for ((q, ch) in groups[g].channels.withIndex()) plans[j][s][d * nCh + ch] = codes[q]
                    if (d + 1 < cfg.depth) b = b.child(a) { deep[s][g] }
                }
            }
            val smp = sampler
            val (vals, c) = runAll(plans.map { p -> { if (smp != null) smp(root, st, salt, p) else sample(root, st, salt, p) } })
            cpu += c
            for (j in 0 until w) for (s in st.ships.indices) {
                val cl = st.ships[s].cluster
                // the objective first (the race and the decision run on it), the other value as the second label
                // (Lanchester: the team value second, the loss-weighted value third)
                val nc = st.clusters
                val v = vals[j][if (cfg.lanchester) 2 * nc + cl else if (cfg.team) nc + cl else cl]
                val t = vals[j][if (cfg.lanchester) nc + cl else if (cfg.team) cl else nc + cl]
                val t2 = if (cfg.lanchester) vals[j][cl] else 0.0
                for (g in groups.indices) for (d in 0 until cfg.depth) paths[j][s][g][d]!!.record(arms[j][s][g][d], salt, v, t, t2)
            }
            for (s in st.ships.indices) for (g in groups.indices) trees[s][g].walk { it.race(cfg.bandit) }
            sims += w; wave++
            while (ci < cps.size && sims >= cps[ci]) { out += label(st, trees, sims, cpu, System.nanoTime() - wall0); ci++ }
        }
        return out
    }

    private fun armLabel(b: OBandit, a: Int, best: Int): ArmLabel {
        val adv = b.advantage(a); val g = b.gain(a, best); val tg = b.teamGain(a, best)
        if (!cfg.lanchester) return ArmLabel(b.arms[a], b.n[a], b.bySalt[a].size, b.mean(a), adv.mean, adv.se, g.mean, g.se, b.teamMean(a), tg.mean,
            b.alive[a], b.droppedAt[a])
        return ArmLabel(b.arms[a], b.n[a], b.bySalt[a].size, b.mean(a), adv.mean, adv.se, g.mean, g.se, b.teamMean(a), tg.mean,
            b.alive[a], b.droppedAt[a], true, b.thirdMean(a), b.thirdGain(a, best).mean)
    }

    private fun nodeLabel(b: OBandit): NodeLabel {
        val best = b.best(cfg.bandit)
        return NodeLabel(b.depth, b.visits, best, (0 until b.added).map { armLabel(b, it, best) })
    }

    /** The decision now: each ship's best root arm per group, and its planned arms down the chosen branch. */
    private fun label(st: OracleState, trees: Array<Array<OBandit>>, sims: Int, cpu: Long, wall: Long): OracleDecision {
        val ships = st.ships.mapIndexed { s, sp ->
            val action = IntArray(nCh)
            val plan = List(cfg.depth - 1) { IntArray(nCh) { -9 } }
            val gl = cfg.groups.mapIndexed { g, grp ->
                val nodes = ArrayList<NodeLabel>()
                var b: OBandit? = trees[s][g]
                var d = 0
                while (b != null) {
                    val nl = nodeLabel(b)
                    nodes += nl
                    val codes = nl.bestCodes
                    if (codes != null) for ((q, ch) in grp.channels.withIndex()) { if (d == 0) action[ch] = codes[q] else plan[d - 1][ch] = codes[q] }
                    b = if (nl.best >= 0) b.children[nl.best] else null
                    d++
                }
                GroupLabel(grp, nodes)
            }
            ShipLabel(sp, action, plan, gl)
        }
        return OracleDecision(sims, cpu, wall, ships, st)
    }

    /**
     * The value of a fixed joint action at the root ([action] per ship agent, absent: its default), held one interval
     * and then flown by the continuation, under each of [salts]: per salt, per cluster (the paired evaluation, §E5 c).
     */
    fun evaluate(root: OracleRoot, st: OracleState, action: Map<Int, IntArray>, salts: List<Int>): List<DoubleArray> {
        val plan = Array(st.ships.size) { k -> action[st.ships[k].agent] ?: IntArray(nCh) { c -> st.ships[k].root[c][0] } }
        return runAll(salts.map { s -> { sample(root, st, s, plan, depth = 1) } }).first
    }
}
