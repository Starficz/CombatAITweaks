package org.starficz.combataitweaks.oracle

// Offline only. The draft-3 search's sim driver (brief B; decisions-1): one fleet decision from a root (a captured
// snapshot, or the battle harness's world), every CAT ship flown by the executor ([SearchActuator], its DirectAction)
// in every sim:
// 1. the root: the fleet's greedy focus assignment links ships into fights (decision F1); per fight its assignment
//    candidates, its ships' direction counts and channel options;
// 2. the danger probes (a veto only): all 8 directions not vetoed at the root, rotated over 8 sims per salt, plus an
//    all-attack baseline sim, [SearchConfig.probeSalts] salts; per ship its danger (own effective HP lost, a death);
// 3. the passes over each fight's joint incumbent plan ([PassSearch]), the rest of the budget;
// 4. at the decision on each [SearchConfig.salvoEvery] s boundary, the salvo test against the final plan ([SalvoTest]);
// 5. the root's DirectAction per ship (plus any salvo's launches), the decision log, the labels.
// In every sim, at each decision point: the assignment (the root: the plan's candidate; later: the fight's greedy
// recomputed from that sim's state, decision C3/F1), each ship's direction order and in-sim vetoes (the probes' at the
// root only, M7), its line's rank resolved (clamped to the last allowed, L3), the plan's channels; flown to the next
// point by the executor; at the horizon each fight's Lanchester value (§5.6) and the fleet's.
// No search runs here without the executor's sim side; nothing in this file runs on a stand-in.

import java.util.concurrent.ExecutorService
import kotlin.math.roundToInt
import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.plan.CatPolicy
import org.starficz.combataitweaks.plan.Cover
import org.starficz.combataitweaks.plan.DirectAction
import org.starficz.combataitweaks.plan.FireStance
import org.starficz.combataitweaks.plan.FluxMode
import org.starficz.combataitweaks.plan.MissileLaunch
import org.starficz.combataitweaks.plan.SysSearch
import org.starficz.combataitweaks.sim.VanillaSim
import org.starficz.combataitweaks.sim.VanillaSimParams
import org.starficz.combataitweaks.sim.model.DT
import org.starficz.combataitweaks.sim.model.ShieldKind
import org.starficz.combataitweaks.sim.model.Snapshot

/** Where a search decision starts: a run of it per salt, flown by [policy] (the executor's). */
internal interface SearchRoot {
    val snap: Snapshot
    fun start(salt: Int): RootRun
    /** A run at the root's step to read its state from (never stepped). */
    fun probe(): VanillaSim.Run
}

/** A captured snapshot as the root ([horizon] steps). */
internal class SnapSearchRoot(snap0: Snapshot, horizon: Int, private val policy: CatPolicy) : SearchRoot {
    override val snap: Snapshot = OracleSpace.withSteps(snap0, horizon)
    override fun start(salt: Int): RootRun {
        val r = VanillaSim(snap, VanillaSimParams(rollSalt = salt), catPolicy = policy).Run()
        return RootRun(r, 0) { h -> r.stepTo(minOf(h, r.sim.steps)); r.results() }
    }
    override fun probe(): VanillaSim.Run = VanillaSim(snap, VanillaSimParams(), catPolicy = policy).Run()
}

/** The battle harness's world now as the root: a planning fork per salt ([PlanFork]), [prep] the forecast's error. */
internal class WorldSearchRoot(private val world: VanillaSim.Run, override val snap: Snapshot, private val policy: CatPolicy,
                               private val prep: ((VanillaSim.Run, Int) -> Unit)? = null) : SearchRoot {
    override fun start(salt: Int): RootRun {
        val p = PlanFork.start(world, policy, salt, prep?.let { f -> { r: VanillaSim.Run -> f(r, salt) } })
        return RootRun(p.run, p.i0) { h -> p.results(h) }
    }
    override fun probe(): VanillaSim.Run = world
}

/** One fleet decision's result. */
internal class SearchDecision(val time: Float, val actions: Map<String, DirectAction>, val logs: List<String>, val labels: List<String>,
                              val sims: Int, val cpuNs: Long, val stops: Map<Int, String>)

internal class SearchDrive(private val cfg: SearchConfig, private val act: SearchActuator, private val root: SearchRoot,
                           private val pool: ExecutorService? = null) {
    private val probeRun = root.probe()
    private val sim = probeRun.sim
    private val ids = sim.agents.map { it.id }
    /** Gun dps (non-PD, non-missile, decision A1) for the assignment; the Lanchester value's own dps for the value. */
    private val gun = gunDps(root.snap, ids)
    private val lanDps = Lanchester.dpsOf(root.snap, ids)
    private val steps = { s: Float -> (s / DT).roundToInt() }

    /** The root's facts: fights, their candidates (targets as agents per ship), per ship its fight index. */
    private lateinit var fights: List<Fight>
    private lateinit var cands: List<List<Assignment>>
    private lateinit var fightShips: List<IntArray>
    private lateinit var fightEnemies: List<List<ShipView>>
    /** Probe vetoes at the root, per agent: the vetoed direction codes. */
    private val probeVeto = HashMap<Int, Set<Int>>()
    private lateinit var view0: SearchView

    fun view(run: VanillaSim.Run): SearchView = SearchView.of(run, gun, { act.controls(run, it) }, { act.bestDpsAngle(run, it) })

    /** The assignment input of [ships] on [enemies] in [run] (start times on the executor's "in range"). */
    private fun input(run: VanillaSim.Run, ships: List<ShipView>, enemies: List<ShipView>): AssignInput =
        Assign.input(ships, enemies) { a, e -> act.inRange(run, run.sim.agents[a.agent], run.sim.agents[e.agent]) }

    private fun enemiesOf(v: SearchView, side: Int) = v.ships.filter { it.alive && it.owner != side && it.owner in 0..1 }

    /** Step 1: fights from the fleet's greedy (F1); per fight the candidates over its own ships and enemies. */
    fun prepare() {
        val v = view(probeRun); view0 = v
        val ctl = v.controlled
        val side = ctl.firstOrNull()?.owner ?: 0
        val en = enemiesOf(v, side)
        val g = Assign.greedy(input(probeRun, ctl, en), cfg.assignHorizon)
        val links = HashMap<Int, Collection<Int>>()
        for ((i, s) in ctl.withIndex()) if (g.target[i] >= 0) links[s.agent] = listOf(en[g.target[i]].agent)
        fights = Fights.of(v, cfg.clusterTime, links)
        fightShips = fights.map { it.ships }
        fightEnemies = fights.map { f -> f.enemies.map { v.ship(it) }.filter { it.alive } }
        cands = fights.mapIndexed { k, f ->
            val ships = f.ships.map { v.ship(it) }
            val inp = input(probeRun, ships, fightEnemies[k])
            Assign.candidates(inp, cfg.assignHorizon, cfg.k, cfg.fastest)
        }
    }

    /** The target agent of fight [f]'s ship [k] under candidate [c] (-1: none). */
    private fun candTarget(f: Int, c: Int, k: Int): Int {
        val a = cands[f].getOrNull(c) ?: cands[f][0]
        val j = a.target[k]
        return if (j >= 0) fightEnemies[f][j].agent else -1
    }

    // ---- flying one sim

    /** Per fight per ship its target at node [d] of [run] ([v] its view). */
    private fun targets(run: VanillaSim.Run, v: SearchView, d: Int, plans: Array<FightPlan>): Array<IntArray> = Array(fights.size) { f ->
        val ships = fightShips[f]
        if (d == 0) IntArray(ships.size) { k -> candTarget(f, plans[f].assign, k) }
        else {
            // the fight's greedy from this sim's state (C3, F1); no live fight enemy left: every live enemy (always a target)
            val live = ships.map { v.ship(it) }
            val side = live.firstOrNull()?.owner ?: 0
            var en = fights[f].enemies.map { v.ship(it) }.filter { it.alive }
            if (en.isEmpty()) en = enemiesOf(v, side)
            val alive = live.filter { it.alive }
            val g = if (alive.isEmpty() || en.isEmpty()) null else Assign.greedy(input(run, alive, en), cfg.assignHorizon)
            IntArray(ships.size) { k -> val i = alive.indexOfFirst { it.agent == ships[k] }; if (g == null || i < 0 || g.target[i] < 0) -1 else en[g.target[i]].agent }
        }
    }

    /** The direction [a] flies at node [d]: its line's rank in its order's allowed directions ([plan]), clamped (L3). */
    private fun direction(v: SearchView, a: ShipView, t: ShipView, plan: ShipPlan, d: Int, f: Int, targetOf: (ShipView) -> Int): Moves.Allowed {
        val order = if (plan.released) Moves.releasedOrder(v, a, t, cfg.attackDirs, fights[f]) else Moves.attackOrder(a, t, cfg.attackDirs)
        val pv = if (d == 0) probeVeto[a.agent] else null
        return Moves.allowed(v, a, if (order.isEmpty()) Moves.closingOrder(a, t).copyOf(1) else order, cfg.stepLength(d), cfg.vetoDt, cfg.vetoPad,
            targetOf) { c -> if (pv != null && c in pv) Veto.PROBE else Veto.NONE }
    }

    private fun action(dir: Int, sp: ShipPlan, d: Int, target: String?): DirectAction = DirectAction().also { x ->
        x.move = Dir.move(dir); x.cover = sp.cover[d]; x.fire = sp.fire[d]; x.flux = sp.flux[d]; x.system = sp.sys[d]; x.target = target
    }

    /** Node [d]'s orders on [run]: every live controlled ship of every fight; [launches] by agent at the root. */
    private fun flyNode(run: VanillaSim.Run, d: Int, i: Int, end: Int, plans: Array<FightPlan>, launches: Map<Int, List<MissileLaunch>>?) {
        val v = view(run)
        val tg = targets(run, v, d, plans)
        val tgOf = HashMap<Int, Int>()
        for (f in fights.indices) for ((k, a) in fightShips[f].withIndex()) tgOf[a] = tg[f][k]
        val targetOf = { s: ShipView -> tgOf[s.agent] ?: s.target }
        for (f in fights.indices) for ((k, ag) in fightShips[f].withIndex()) {
            val a = run.sim.agents[ag]
            if (!run.sim.alive(a) || !v.has(ag)) continue
            val sv = v.ship(ag)
            var t = tg[f][k]
            if (t < 0 || !v.ship(t).alive) t = enemiesOf(v, sv.owner).minByOrNull { SearchView.gap(sv, it) }?.agent ?: -1
            val sp = plans[f].ships[k]
            val dir = when {
                sp.fixedDir >= 0 -> sp.fixedDir
                t < 0 -> Dir.F
                else -> direction(v, sv, v.ship(t), sp, d, f, targetOf).let { al -> al.allowed[minOf(sp.ranks[d], al.allowed.size - 1)] }
            }
            val x = action(dir, sp, d, if (t >= 0) ids[t] else null)
            if (d == 0) launches?.get(ag)?.let { x.launches += it }
            act.apply(run, a, x, i, end)
        }
    }

    /** One sim of [plans] under [salt] for [seconds] (the horizon, or the probes'); [launches] the salvo's. */
    fun sample(salt: Int, plans: Array<FightPlan>, seconds: Float = cfg.horizon, launches: Map<Int, List<MissileLaunch>>? = null): SimOut =
        sampleRun(salt, plans, seconds, launches).first

    private fun sampleRun(salt: Int, plans: Array<FightPlan>, seconds: Float, launches: Map<Int, List<MissileLaunch>>?): Pair<SimOut, VanillaSim.Run> {
        val mx = java.lang.management.ManagementFactory.getThreadMXBean()
        val c0 = mx.currentThreadCpuTime
        val rr = root.start(salt)
        val run = rr.run
        val c1 = mx.currentThreadCpuTime
        val s0 = strengths(run)
        val hp0 = DoubleArray(ids.size) { k -> Lanchester.agentHp(run, run.sim.agents[k]).toDouble() }
        val c2 = mx.currentThreadCpuTime
        val last = minOf(run.sim.steps, rr.i0 + steps(seconds))
        for (d in cfg.nodes.indices) {
            val i = rr.i0 + steps(cfg.nodes[d])
            if (i >= last) break
            run.stepTo(i)
            val end = minOf(last, rr.i0 + steps(if (d + 1 < cfg.nodes.size) cfg.nodes[d + 1] else seconds))
            flyNode(run, d, i, end, plans, launches)
        }
        run.stepTo(last)
        val c3 = mx.currentThreadCpuTime
        val s1 = strengths(run)
        val vals = DoubleArray(fights.size) { f -> Lanchester.delta(s0[2 * f], s0[2 * f + 1], s1[2 * f], s1[2 * f + 1]) }
        val fleet = Lanchester.delta(s0[2 * fights.size], s0[2 * fights.size + 1], s1[2 * fights.size], s1[2 * fights.size + 1])
        val lost = DoubleArray(ids.size) { k -> hp0[k] - Lanchester.agentHp(run, run.sim.agents[k]) }
        val died = BooleanArray(ids.size) { k -> !run.sim.alive(run.sim.agents[k]) }
        val c4 = mx.currentThreadCpuTime
        return SimOut(vals, fleet, hp0, lost, died, CpuSplit(c1 - c0, c3 - c2, (c2 - c1) + (c4 - c3), 0L)) to run
    }

    /** Per fight its ships' and enemies' strengths, then the fleet's (all controlled ships vs every enemy of the root). */
    private fun strengths(run: VanillaSim.Run): DoubleArray {
        val out = DoubleArray(2 * fights.size + 2)
        for (f in fights.indices) {
            out[2 * f] = Lanchester.strength(run, fights[f].ships, lanDps)
            out[2 * f + 1] = Lanchester.strength(run, fights[f].enemies, lanDps)
        }
        out[2 * fights.size] = Lanchester.strength(run, fights.flatMap { it.ships.toList() }.toIntArray(), lanDps)
        out[2 * fights.size + 1] = Lanchester.strength(run, fights.flatMap { it.enemies.toList() }.distinct().toIntArray(), lanDps)
        return out
    }

    /** The default plans (candidate 0, rank 0, default channels). */
    fun defaults(): Array<FightPlan> = Array(fights.size) { f -> FightPlan(0, Array(fightShips[f].size) { ShipPlan(cfg.nodes.size) }) }

    // ---- 2. probes

    /** The probes (P1-P3): sets [probeVeto]; per fight per ship the baseline's endangerment; the probe log; sims spent. */
    fun probes(saltBase: Int): Triple<List<DoubleArray>, List<ProbeLog>, Int> {
        val ships = fightShips.flatMap { it.toList() }
        val v = view0
        val tgOf = HashMap<Int, Int>()
        for (f in fights.indices) for (k in fightShips[f].indices) tgOf[fightShips[f][k]] = candTarget(f, 0, k)
        val dirs = ships.map { ag ->
            val a = v.ship(ag)
            (0 until Dir.N).filter { Moves.veto(v, a, it, cfg.stepLength(0), cfg.vetoDt, cfg.vetoPad) { s -> tgOf[s.agent] ?: s.target } == Veto.NONE }.toIntArray()
        }
        val rot = Probes.schedule(dirs, Dir.N)
        val stats = ships.map { Probes.ShipProbes() }
        val dSum = DoubleArray(ids.size); var dN = 0; var spent = 0
        for (q in 0 until cfg.probeSalts) {
            val salt = saltBase + q
            val jobs = ArrayList<() -> SimOut>()
            for (k in 0 until minOf(cfg.probeSims - 1, rot.size)) jobs += { sample(salt, probePlans(rot[k], ships), cfg.probeSeconds) }
            jobs += { sample(salt, defaults(), cfg.probeSeconds) }
            val outs = runAll(jobs)
            spent += outs.size
            for (k in 0 until outs.size - 1) for ((s, ag) in ships.withIndex()) {
                val dir = rot[k][s]; if (dir < 0) continue
                stats[s].add(dir, salt, -outs[k].hpLost[ag], outs[k].died[ag])
            }
            val base = outs.last()
            for (ag in ships) dSum[ag] += base.hpLost[ag] / maxOf(1e-9, base.hp0[ag])
            dN++
        }
        val logs = ArrayList<ProbeLog>()
        for ((s, ag) in ships.withIndex()) {
            val res = Probes.vetoes(stats[s], cfg.probeZ, cfg.probeDeathShare)
            probeVeto[ag] = res.filter { it.vetoed }.map { it.dir }.toSet()
            logs += ProbeLog(ids[ag], res)
        }
        val danger = fightShips.map { sh -> DoubleArray(sh.size) { dSum[sh[it]] / maxOf(1, dN) } }
        return Triple(danger, logs, spent)
    }

    private fun probePlans(dirs: IntArray, ships: List<Int>): Array<FightPlan> {
        val p = defaults()
        val at = HashMap<Int, Int>(); for ((s, ag) in ships.withIndex()) at[ag] = dirs[s]
        for (f in fights.indices) for ((k, ag) in fightShips[f].withIndex()) p[f].ships[k].fixedDir = at[ag] ?: -1
        return p
    }

    // ---- 1b. the root's options (after the probes' vetoes)

    /** Per fight its search facts at the root. */
    fun setups(): List<FightSetup> = fights.indices.map { f ->
        val v = view0
        val tgOf = HashMap<Int, Int>()
        for (g in fights.indices) for (k in fightShips[g].indices) tgOf[fightShips[g][k]] = candTarget(g, 0, k)
        val targetOf = { s: ShipView -> tgOf[s.agent] ?: s.target }
        val sh = fightShips[f]
        val atk = IntArray(sh.size); val rel = IntArray(sh.size)
        for ((k, ag) in sh.withIndex()) {
            val a = v.ship(ag); val t = candTarget(f, 0, k)
            if (t < 0) { atk[k] = 1; rel[k] = 1; continue }
            val p0 = ShipPlan(cfg.nodes.size)
            atk[k] = direction(v, a, v.ship(t), p0, 0, f, targetOf).allowed.size
            p0.released = true
            rel[k] = direction(v, a, v.ship(t), p0, 0, f, targetOf).allowed.size
        }
        FightSetup(f, sh.map { ids[it] }, sh, fights[f].enemies.size, cands[f].map { it.label }, atk, rel,
            Array(sh.size) { k -> channelOptions(sh[k], candTarget(f, 0, k)) })
    }

    /** One ship's channel values per node (the default first): impossible options filtered at the root, its kit's later. */
    private fun channelOptions(ag: Int, target: Int): Array<Array<IntArray>> {
        val a = sim.agents[ag]
        val d = a.def
        val shield = d != null && d.shield != ShieldKind.NONE
        val canVent = d != null && d.canVent && a.stepper != null
        val free = !a.down()
        val mob = a.mob
        val controlled = mob != null && SysSearch.controlledKind(a.ship.system) != null
        val cover3 = act.coverChoices(probeRun, a, if (target >= 0) ids[target] else null) == 3
        val fire = intArrayOf(FireStance.EFFICIENT.ordinal, FireStance.ALL.ordinal, FireStance.HOLD.ordinal)
        val cover = if (cover3) intArrayOf(Cover.MIDDLE.ordinal, Cover.LEFT.ordinal, Cover.RIGHT.ordinal) else intArrayOf(Cover.MIDDLE.ordinal)
        return Array(cfg.nodes.size) { n ->
            val flux = ArrayList<Int>().apply {
                add(FluxMode.SHIELD.ordinal)
                if (shield && (n > 0 || free)) add(FluxMode.BLEED.ordinal)
                if (canVent && (n > 0 || (free && a.flux() >= Tuning.noFlux))) add(FluxMode.VENT.ordinal)
            }.toIntArray()
            val sys = if (controlled && (n > 0 || (free && mob!!.ready() && !mob.on))) intArrayOf(0, 1) else intArrayOf(0)
            arrayOf(fire, flux, sys, cover)
        }
    }

    // ---- the decision

    /**
     * One fleet decision from [saltBase]: steps 1-5. [missiles]: the battle's missile books (null: no salvo test);
     * [salvoDue]: this decision is on a salvo boundary; [elapsed]: seconds since the battle's start.
     */
    fun decide(saltBase: Int, missiles: SalvoTest.Books? = null, salvoDue: Boolean = false, elapsed: Float = 0f): SearchDecision {
        val mx = java.lang.management.ManagementFactory.getThreadMXBean()
        val cpu0 = mx.currentThreadCpuTime
        val t0 = probeRun.next * DT
        prepare()
        if (fights.isEmpty()) return SearchDecision(t0, emptyMap(), emptyList(), emptyList(), 0, 0L, emptyMap())
        val (danger, probeLogs, spent) = probes(saltBase)
        val setups = setups()
        val ps = PassSearch(cfg, setups, cfg.sims, { salt, p -> sample(salt, p) }, pool)
        val procs = ps.run(saltBase + 1000, danger, spent)
        val plans = Array(fights.size) { procs[it].plan }
        val logs = ArrayList<String>()
        var sims = ps.sims
        val launches = HashMap<Int, MutableList<MissileLaunch>>()
        if (missiles != null && salvoDue) {
            val st = SalvoTest(cfg, this, missiles)
            sims += st.run(saltBase + 2000, plans, t0, elapsed, launches, logs)
        }
        val actions = rootActions(plans, launches)
        val decLogs = fights.indices.map { f -> decisionLog(f, setups[f], procs[f], probeLogs, ps, sims).json() }
        val labels = fights.indices.flatMap { f -> SearchLabels.lines(t0, setups[f], procs[f], actions, sims) }
        // CPU: the sims' own (fork, sim, value; every thread) plus this thread's bookkeeping
        val cpu = ps.cpu.fork + ps.cpu.sim + ps.cpu.value + ps.cpu.book
        return SearchDecision(t0, actions, decLogs + logs, labels, sims, maxOf(cpu, mx.currentThreadCpuTime - cpu0), fights.indices.associateWith { procs[it].stop })
    }

    /** The root's DirectAction per ship on the root state (deterministic), with [launches]. */
    private fun rootActions(plans: Array<FightPlan>, launches: Map<Int, List<MissileLaunch>>): Map<String, DirectAction> {
        val out = LinkedHashMap<String, DirectAction>()
        val v = view0
        val tg = targets(probeRun, v, 0, plans)
        val tgOf = HashMap<Int, Int>()
        for (f in fights.indices) for ((k, a) in fightShips[f].withIndex()) tgOf[a] = tg[f][k]
        val targetOf = { s: ShipView -> tgOf[s.agent] ?: s.target }
        for (f in fights.indices) for ((k, ag) in fightShips[f].withIndex()) {
            val sv = v.ship(ag); val t = tg[f][k]; val sp = plans[f].ships[k]
            val dir = if (t < 0) Dir.F else direction(v, sv, v.ship(t), sp, 0, f, targetOf).let { it.allowed[minOf(sp.ranks[0], it.allowed.size - 1)] }
            out[ids[ag]] = action(dir, sp, 0, if (t >= 0) ids[t] else null).also { x -> launches[ag]?.let { x.launches += it } }
        }
        return out
    }

    private fun decisionLog(f: Int, s: FightSetup, p: FightProc, probes: List<ProbeLog>, ps: PassSearch, sims: Int): DecisionLog {
        val v = view0
        val sh = fightShips[f]
        val sIds = sh.map { ids[it] }; val eIds = fightEnemies[f].map { it.id }
        val tgOf = HashMap<Int, Int>(); for ((k, a) in sh.withIndex()) tgOf[a] = candTarget(f, p.plan.assign, k)
        val lines = sh.indices.map { k ->
            val ag = sh[k]; val t = tgOf[ag] ?: -1
            val al = if (t < 0) null else direction(v, v.ship(ag), v.ship(t), p.plan.ships[k], 0, f) { x -> tgOf[x.agent] ?: x.target }
            LineLog(ids[ag], p.plan.ships[k].released, p.plan.ships[k].ranks, al?.order ?: IntArray(0), al?.allowed ?: IntArray(0),
                al?.vetoes?.withIndex()?.associate { it.index to it.value } ?: emptyMap(), p.lineRaces[k])
        }
        val bandits = p.chanRaces.map { c ->
            BanditLog(s.ids[c.ship], c.node, c.chan.key, if (c.winner >= 0) c.chan.name(c.alts[c.winner]) else c.chan.name(c.current),
                // the incumbent's value first (gain 0 on itself), then each alternative's paired gain on it
                listOf(BanditLog.ArmRow(c.chan.name(c.current), 0, 0, Double.NaN, 0.0, 0.0, 0.0, 0.0)) +
                    c.alts.indices.map { j -> BanditLog.ArmRow(c.chan.name(c.alts[j]), c.gains[j].n, c.gains[j].n, Double.NaN, c.gains[j].mean, c.gains[j].se,
                        c.gains[j].mean, c.gains[j].se) })
        }
        val pr = probes.filter { it.ship in sIds }
        return DecisionLog(probeRun.next * DT, f, sIds, eIds, cfg.describe(), cands[f].map { it to (sIds to eIds) }, cands[f][p.plan.assign].label,
            p.releases, lines, bandits, pr, p.value(), sims, ps.cpu, p.stops, p.passes, p.stop)
    }

    // ---- shared with the salvo test

    internal val actuator: SearchActuator get() = act
    internal val fightCount get() = fights.size
    internal fun fightAgents(f: Int): IntArray = fightShips[f]
    internal fun targetOf(f: Int, c: Int, k: Int): Int = candTarget(f, c, k)
    internal fun gunDpsOf(ag: Int): Float = gun[ag]
    internal val rootRun get() = probeRun
    internal fun id(ag: Int) = ids[ag]
    /** The slowest kill time of the plans' assignments (the missiles' expected rest of the battle). */
    internal fun slowestKill(plans: Array<FightPlan>): Double = fights.indices.maxOfOrNull { f ->
        val inp = input(probeRun, fightShips[f].map { view0.ship(it) }, fightEnemies[f])
        Assign.slowestKill(inp, cands[f].getOrNull(plans[f].assign) ?: cands[f][0])
    } ?: 0.0

    internal fun sampleWithRun(salt: Int, plans: Array<FightPlan>, launches: Map<Int, List<MissileLaunch>>?) = sampleRun(salt, plans, cfg.horizon, launches)

    internal fun <T> runAll(jobs: List<() -> T>): List<T> {
        val p = pool
        if (p == null || jobs.size <= 1) return jobs.map { it() }
        val fs = jobs.drop(1).map { j -> p.submit(java.util.concurrent.Callable { j() }) }
        val first = jobs[0]()
        return listOf(first) + fs.map { it.get() }
    }

    companion object {
        /** Each ship's gun dps (non-PD, non-missile sustained) by agent order of [ids]. */
        fun gunDps(snap: Snapshot, ids: List<String>): FloatArray {
            val m = snap.inputs.shooters.associate { sh -> sh.shipId to sh.weapons.filter { !it.pd && it.missile == null }.sumOf { it.sustainedDps.toDouble() }.toFloat() }
            return FloatArray(ids.size) { m[ids[it]] ?: 0f }
        }
    }
}
