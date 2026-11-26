package org.starficz.combataitweaks.oracle

// Offline only. The tactical oracle's actions (docs/oracle-design.md §4, milestone O2): one value per channel per CAT
// ship, the channels the vanilla-mimic flier ([org.starficz.combataitweaks.plan.MimicController]) can fly today:
// - stance: OWN (vanilla's own back-off rules), PRESS (vanilla's DO_NOT_BACK_OFF held), BACK (vanilla's BACK_OFF held);
// - target: an enemy ship held as an ordered target (§4.7, §6.2; a dead one is replaced by the nearest at once);
// - flux: NORMAL (vanilla's own), BLEED (shield held down), VENT (vent now);
// - system: OWN (vanilla's system AI), USE (a CAT-controlled mobility system on now).
// Every value is held from its decision point to the next (§6.3). The channels are indices into [OChannel]; O1's
// movement goals (§4.1-4.4) plug in later as more channels with their own actuator ([Actuator]).

import kotlin.math.hypot
import kotlin.math.max
import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.config.V4Tuning
import org.starficz.combataitweaks.plan.SysSearch
import org.starficz.combataitweaks.sim.VanillaSim
import org.starficz.combataitweaks.sim.model.DT
import org.starficz.combataitweaks.sim.model.ShieldKind
import org.starficz.combataitweaks.sim.model.Snapshot
import org.starficz.combataitweaks.sim.vanilla.liveTarget

/** The action channels, in action-array order. */
enum class OChannel(val key: String) { STANCE("st"), TARGET("tg"), FLUX("fx"), SYS("sy") }

/** Channel value codes (the target channel's codes are agent indices, -1: its own pick). */
object OCode {
    const val OWN = 0
    const val PRESS = 1
    const val BACK = 2
    const val NORMAL = 0
    const val BLEED = 1
    const val VENT = 2
    const val USE = 1
    val STANCE = arrayOf("own", "press", "back")
    val FLUX = arrayOf("normal", "bleed", "vent")
    val SYS = arrayOf("own", "use")
}

/**
 * One CAT ship's choices: per channel the values in prior order (value 0 first: the default), at the root ([root]:
 * what its state there allows) and at the tree's later decision points ([deep]: open-loop, what its kit allows; the
 * actuator's gates at the time decide the rest).
 */
internal class ShipSpace(val agent: Int, val id: String, val cluster: Int, val root: Array<IntArray>, val deep: Array<IntArray>,
                /** Enemy ids per target code (agent index -> id), for the output. */
                val targetIds: Map<Int, String>,
                /** Its target at the root (agent index, -1 none), the nearest enemy, and whether it was backing off. */
                val current: Int = -1, val nearest: Int = -1, val backing: Boolean = false)

/** A set of channels searched as one bandit (§4.9: coupled channels are one bandit; default each channel alone). */
class OGroup(val channels: IntArray) {
    val key: String get() = channels.joinToString("+") { OChannel.entries[it].key }

    /**
     * The group's arms over [values] (per channel, prior order): every combination, ordered by how many channels leave
     * their default, then by each channel's prior rank (so one-channel changes come before pairs).
     */
    fun arms(values: Array<IntArray>): List<IntArray> {
        val lists = channels.map { values[it] }
        val out = ArrayList<IntArray>()
        val ranks = ArrayList<IntArray>()
        fun rec(k: Int, cur: IntArray, rk: IntArray) {
            if (k == lists.size) { out += cur.clone(); ranks += rk.clone(); return }
            for ((r, v) in lists[k].withIndex()) { cur[k] = v; rk[k] = r; rec(k + 1, cur, rk) }
        }
        if (lists.any { it.isEmpty() }) return emptyList()
        rec(0, IntArray(lists.size), IntArray(lists.size))
        val order = out.indices.sortedWith(compareBy<Int>({ ranks[it].count { r -> r > 0 } }, { ranks[it].sum() }, { it }))
        return order.map { out[it] }
    }

    companion object {
        /** "st,tg,fx,sy" (default: each channel alone) or with "+" for coupled channels ("st+fx,tg,sy"). */
        fun parse(s: String?): List<OGroup> {
            val spec = s?.takeIf { it.isNotBlank() } ?: OChannel.entries.joinToString(",") { it.key }
            val groups = spec.split(',').map { g -> OGroup(g.split('+').map { k -> OChannel.entries.first { it.key == k.trim() }.ordinal }.toIntArray()) }
            val all = groups.flatMap { it.channels.toList() }
            require(all.sorted() == OChannel.entries.indices.toList()) { "oracle groups $spec: every channel exactly once" }
            return groups
        }
    }
}

/** The oracle's state at its root: the CAT ships' spaces, their clusters and each cluster's enemies. */
internal class OracleState(val ships: List<ShipSpace>, val clusters: Int, val clusterShips: List<IntArray>, val clusterEnemies: List<IntArray>,
                  /** Agent ids by index (the run's agent order: the same in every sim of the root). */
                  val ids: List<String>, val time: Float)

/** The root's state read off a run at its next step ([OracleState]), and the ships' choices on it. */
internal object OracleSpace {
    /** Most target candidates per ship (§4.7). */
    var maxTargets = 6

    fun build(run: VanillaSim.Run, cat: Set<String>): OracleState {
        val sim = run.sim
        val ag = sim.agents
        val live = ag.filter { it.id in cat && sim.alive(it) && it.aiOn && it.def != null && run.steer.mimicFlown(it) }
        val cl = clusters(sim, live)
        val nC = cl.values.maxOrNull()?.plus(1) ?: 0
        val ships = live.map { a -> space(run, a, cl[a.index]!!) }
        val members = (0 until nC).map { c -> ships.filter { it.cluster == c }.map { it.agent }.toIntArray() }
        val enemies = (0 until nC).map { c -> clusterEnemies(sim, members[c]) }
        return OracleState(ships, nC, members, enemies, ag.map { it.id }, run.next * DT)
    }

    private fun enemyOf(sim: VanillaSim, a: VanillaSim.Agent, e: VanillaSim.Agent) =
        e.owner != a.owner && e.owner in 0..1 && sim.alive(e) && e.info?.nonCombat != true

    private fun gap(a: VanillaSim.Agent, e: VanillaSim.Agent) =
        hypot(a.body.x - e.body.x, a.body.y - e.body.y) - a.ship.collisionRadius - e.ship.collisionRadius

    /** In [a]'s fight: within the longer gun reach plus [V4Tuning.v4ClusterTime] s of closing at both top speeds (v4's rule). */
    private fun near(a: VanillaSim.Agent, e: VanillaSim.Agent) =
        gap(a, e) <= max(a.ship.gunReach, e.ship.gunReach) + (a.lim.maxSpeed + e.lim.maxSpeed) * V4Tuning.v4ClusterTime

    /** Engagement clusters (§5.4, v4's rule): CAT ships sharing an enemy in their fight, single linkage; dense ids from 0. */
    fun clusters(sim: VanillaSim, live: List<VanillaSim.Agent>): Map<Int, Int> {
        val parent = IntArray(live.size) { it }
        fun find(x: Int): Int { var y = x; while (parent[y] != y) y = parent[y]; return y }
        val first = HashMap<Int, Int>()
        for ((i, a) in live.withIndex()) for (e in sim.agents) {
            if (!enemyOf(sim, a, e) || !near(a, e)) continue
            val k = first[e.index]
            if (k == null) first[e.index] = i else parent[find(i)] = find(k)
        }
        val dense = HashMap<Int, Int>()
        return live.withIndex().associate { (i, a) -> a.index to dense.getOrPut(find(i)) { dense.size } }
    }

    private fun clusterEnemies(sim: VanillaSim, members: IntArray): IntArray =
        sim.agents.filter { e -> members.any { m -> val a = sim.agents[m]; enemyOf(sim, a, e) && near(a, e) } }.map { it.index }.toIntArray()

    /** [a]'s current target: the captured live one at a snapshot's start, else the mimic's now (-1: none). */
    private fun current(run: VanillaSim.Run, a: VanillaSim.Agent): Int {
        val sim = run.sim
        val t = if (run.next == 0) sim.liveTarget(a) ?: -1 else a.target
        return if (t >= 0 && enemyOf(sim, a, sim.agents[t])) t else -1
    }

    /**
     * Target candidates (§4.7): the current target, the nearest, then every enemy in its fight by a hand score (gap over
     * its reach less its vulnerability: flux, hull lost, down), at most [maxTargets].
     */
    fun targets(run: VanillaSim.Run, a: VanillaSim.Agent): IntArray {
        val sim = run.sim
        val enemies = sim.agents.filter { enemyOf(sim, a, it) }
        if (enemies.isEmpty()) return intArrayOf(-1)
        val out = LinkedHashSet<Int>()
        current(run, a).takeIf { it >= 0 }?.let { out += it }
        out += enemies.minByOrNull { gap(a, it) }!!.index
        val reach = max(1f, a.ship.gunReach)
        fun vuln(e: VanillaSim.Agent): Float {
            val d = e.def ?: return 0f
            val hull = (e.stepper?.hull ?: d.hull) / max(1f, d.maxHull)
            return 0.5f * e.flux() + 0.5f * (1f - hull) + if (e.down()) 1f else 0f
        }
        for (e in enemies.filter { near(a, it) }.sortedBy { gap(a, it) / reach - vuln(it) }) { if (out.size >= maxTargets) break; out += e.index }
        return out.toIntArray()
    }

    private fun space(run: VanillaSim.Run, a: VanillaSim.Agent, cluster: Int): ShipSpace {
        val d = a.def!!
        val st = a.stepper
        val back = a.backingOff || run.next * DT < a.backOffFlagUntil
        val stance = if (back) intArrayOf(OCode.OWN, OCode.BACK, OCode.PRESS) else intArrayOf(OCode.OWN, OCode.PRESS, OCode.BACK)
        val tg = targets(run, a)
        val shield = d.shield != ShieldKind.NONE
        val free = !a.down()
        val flux = a.flux(); val hard = a.hard()
        val rootFlux = ArrayList<Int>().apply {
            add(OCode.NORMAL)
            if (free && shield && hard >= Tuning.bleedBranchFlux) add(OCode.BLEED)
            if (free && d.canVent && st != null && flux >= Tuning.ventBranchFlux) add(OCode.VENT)
        }.toIntArray()
        val deepFlux = ArrayList<Int>().apply { add(OCode.NORMAL); if (shield) add(OCode.BLEED); if (d.canVent) add(OCode.VENT) }.toIntArray()
        val mob = a.mob
        val controlled = mob != null && SysSearch.controlledKind(a.ship.system) != null
        val rootSys = if (controlled && free && mob!!.ready() && !mob.on) intArrayOf(OCode.OWN, OCode.USE) else intArrayOf(OCode.OWN)
        val deepSys = if (controlled) intArrayOf(OCode.OWN, OCode.USE) else intArrayOf(OCode.OWN)
        val ids = HashMap<Int, String>()
        for (t in tg) if (t >= 0) ids[t] = run.sim.agents[t].id
        val near = run.sim.agents.filter { enemyOf(run.sim, a, it) }.minByOrNull { gap(a, it) }?.index ?: -1
        if (near >= 0) ids[near] = run.sim.agents[near].id
        val cur = current(run, a)
        if (cur >= 0) ids[cur] = run.sim.agents[cur].id
        return ShipSpace(a.index, a.id, cluster, arrayOf(stance, tg, rootFlux, rootSys), arrayOf(stance, tg, deepFlux, deepSys), ids,
            cur, near, back)
    }

    /** [s] with [owner]'s ships (not fighters or modules, with a defence) as CAT's: a vanilla-vs-vanilla capture's side. */
    fun asCat(s: Snapshot, owner: Int): Snapshot = Snapshot(s.time, s.ships, s.params, s.targetingRadius, s.ownTargetRadius,
        s.inputs, s.ships.filter { it.owner == owner && !it.isFighter && !it.isModule && s.fullInputs().defenses.containsKey(it.id) }
            .mapTo(LinkedHashSet()) { it.id }, s.extraDefenses, s.extraPointDefense, s.settings, s.vanilla, s.mapHalfW, s.mapHalfH,
        s.obstacles, s.avoid0, s.avoid1, s.aitSettings, s.objectives)

    /** [s] with [steps] steps (a longer world from a captured state). */
    fun withSteps(s: Snapshot, steps: Int): Snapshot = Snapshot(s.time, s.ships, org.starficz.combataitweaks.sim.model.SimParams(steps),
        s.targetingRadius, s.ownTargetRadius, s.inputs, s.cat, s.extraDefenses, s.extraPointDefense, s.settings, s.vanilla,
        s.mapHalfW, s.mapHalfH, s.obstacles, s.avoid0, s.avoid1, s.aitSettings, s.objectives)
}

/** Flies one ship's action from a decision point to the next ([MimicActuator] today; O1's goal controller later). */
internal interface Actuator {
    /** [act] (codes per [OChannel]) on [a] in [run] from step [i] (its next step) held until step [end]. */
    fun apply(run: VanillaSim.Run, a: VanillaSim.Agent, act: IntArray, i: Int, end: Int)
}

/** The vanilla-mimic flier's actuator (offline only: the ship stays vanilla-flown, the action set as its orders and flags). */
internal object MimicActuator : Actuator {
    override fun apply(run: VanillaSim.Run, a: VanillaSim.Agent, act: IntArray, i: Int, end: Int) {
        val sim = run.sim
        val steer = run.steer
        if (!sim.alive(a) || !steer.mimicFlown(a)) return
        val te = end * DT
        when (act[OChannel.STANCE.ordinal]) {
            OCode.PRESS -> a.doNotBackOffUntil = max(a.doNotBackOffUntil, te)
            OCode.BACK -> a.backOffFlagUntil = max(a.backOffFlagUntil, te)
        }
        steer.mimicHold(a, act[OChannel.TARGET.ordinal], end, nearest = true)
        val st = a.stepper
        val d = a.def
        when (act[OChannel.FLUX.ordinal]) {
            OCode.BLEED -> if (d != null && d.shield != ShieldKind.NONE) steer.mimicBleedUntil(a, te)
            OCode.VENT -> if (st != null && d != null && d.canVent && !a.down() && st.flux >= Tuning.noFlux * st.maxFlux) st.vent()
        }
        if (act[OChannel.SYS.ordinal] == OCode.USE) steer.mimicUseSystem(a, i * DT)
    }
}
