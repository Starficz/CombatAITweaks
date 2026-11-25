package org.starficz.combataitweaks.plan2

// Pure: no game API. What each CAT ship may intend on one snapshot (docs/v4-design.md §6.1), its engagement cluster
// (§6.2), and the CatPolicy that flies a set of intents inside VanillaSim.

import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.config.V4Tuning
import org.starficz.combataitweaks.plan.CatIntents
import org.starficz.combataitweaks.plan.CatPolicy
import org.starficz.combataitweaks.plan.RolloutChoice
import org.starficz.combataitweaks.plan.RolloutState
import org.starficz.combataitweaks.plan.SysAction
import org.starficz.combataitweaks.plan.SysOrder
import org.starficz.combataitweaks.plan.SysSearch
import org.starficz.combataitweaks.plan.TargetRule
import org.starficz.combataitweaks.plan.TargetScene
import org.starficz.combataitweaks.sim.model.ShieldKind
import org.starficz.combataitweaks.sim.model.SimShip
import org.starficz.combataitweaks.sim.model.Snapshot
import org.starficz.combataitweaks.sim.motion.Pursuit

/** One CAT ship's choices on a snapshot. */
class ShipOptions(
    val id: String,
    /** Target candidates (enemy ids, best first: nearest, vulnerable, focus, quick kill); the nearest is first. */
    val targets: List<String>,
    /** Stand-off (su) the hold stance keeps per target id; absent: hold offers nothing over press for that target. */
    val holdStandoff: Map<String, Float>,
    val canBleed: Boolean,
    val canVent: Boolean,
    val canUseSys: Boolean,
    /** The contingency's hull floor (hull level) for a ship that doesn't back off. */
    val hullFloor: Float,
    /** Every live enemy ship (not fighters or modules): a carried or given target stays valid while in here. */
    val enemies: Set<String> = emptySet(),
) {
    /** The nearest enemy at the snapshot (what a null target flies first); null: no enemy. */
    val nearest: String? get() = targets.firstOrNull()
    /** The hold stance's stand-off for [intent]'s target (its nearest when null); null: hold not offered. */
    fun standoff(target: String?): Float? = (target ?: nearest)?.let { holdStandoff[it] }
}

/** Every CAT ship's options and cluster on one snapshot. */
class Options(val snap: Snapshot, val ships: Map<String, ShipOptions>, val cluster: Map<String, Int>) {
    /** The rollout continuation's stand-in (null: the intent all horizon, the contingency alone: M0). */
    var model: RolloutModel? = null
    /** The learned terminal value added to every draw's fleet value at the forecast's end; null: none. */
    var terminal: TerminalModel? = null
    /** The in-rollout re-decision's switch model ([V4Tuning.v4ReDecide]); null: none. */
    var switchModel: SwitchModel? = null
    /**
     * Each CAT ship's incoming fire as the last decision forecast it (CAT's shield rule reads it, as the frame AI reads
     * the published orders; the re-plan vents read it too, [V4Tuning.v4Forecast]); empty: the sim's own hits only.
     */
    var incoming: Map<String, org.starficz.combataitweaks.plan.CatShield.Forecast> = emptyMap()
    /** Seconds each ship has held its stance before the snapshot (the stand-in's "since"). */
    var since: Map<String, Float> = emptyMap()
    /**
     * The low-level controller the sims fly CAT ships by (docs/v4-design.md §8.1): CAT's steering; the replay's
     * REPLAY_V4_CTRL may pick the offline vanilla-mimic stand-in.
     */
    var controller: org.starficz.combataitweaks.plan.ShipController = org.starficz.combataitweaks.plan.CatSteerController
    /** The fleet layer's goal target per CAT ship (plan2 Fleet: a reassigned ship's new enemy), always a target candidate. */
    var goalTarget: Map<String, String> = emptyMap()
    /** The per-battle calibration's damage scale on what lands on each side (plan2 Calibration, §6.5); null: none. */
    var takenScale: FloatArray? = null

    /** Cluster -> its CAT ships, sorted. */
    val members: Map<Int, List<String>> = cluster.entries.groupBy({ it.value }, { it.key }).mapValues { it.value.sorted() }

    /**
     * [i] made valid on this snapshot: a target no longer alive goes back to the nearest (a live one is kept, in the
     * candidates or not: the current target is always a candidate), an option no longer offered to the default.
     */
    fun normalize(id: String, i: Intent?): Intent {
        val o = ships[id] ?: return Intent()
        val x = i ?: return Intent()
        val target = x.target?.takeIf { it in o.enemies }
        val stance = if (x.stance == Stance.HOLD && o.standoff(target) == null) Stance.PRESS else x.stance
        val flux = when (x.flux) {
            FluxUse.BLEED -> if (o.canBleed) FluxUse.BLEED else FluxUse.NORMAL
            FluxUse.VENT -> if (o.canVent) FluxUse.VENT else FluxUse.NORMAL
            FluxUse.NORMAL -> FluxUse.NORMAL
        }
        val sys = if (x.sys == SysUse.USE && o.canUseSys) SysUse.USE else SysUse.HOLD
        val backAt = if (stance != Stance.BACK && V4Tuning.v4BackTimes != 0f && x.backAt > 0f) x.backAt else -1f
        return Intent(stance, target, flux, sys, backAt)
    }

    /** Every one-part change of [cur] that [id] may take. */
    fun alternatives(id: String, cur: Intent): List<Candidate> {
        val o = ships[id] ?: return emptyList()
        val out = ArrayList<Candidate>()
        for (s in Stance.entries) if (s != cur.stance && (s != Stance.HOLD || o.standoff(cur.target) != null))
            out += Candidate(id, cur.copy(stance = s, backAt = if (s == Stance.BACK) -1f else cur.backAt), Part.STANCE)
        // the back-off timing (v4BackTimes): the stance until t, then back off; or no timed back-off
        if (V4Tuning.v4BackTimes != 0f && cur.stance != Stance.BACK) {
            for (t in V4Tuning.BACK_TIMES) if (t != cur.backAt) out += Candidate(id, cur.copy(backAt = t), Part.STANCE)
            if (cur.backAt >= 0f) out += Candidate(id, cur.copy(backAt = -1f), Part.STANCE)
        }
        // a null target flies the nearest first: the explicit nearest isn't a change
        val now = cur.target ?: o.nearest
        val goal = goalTarget[id]?.takeIf { it in o.enemies && it !in o.targets }
        for (t in if (goal != null) o.targets + goal else o.targets) if (t != now) {
            val st = if (cur.stance == Stance.HOLD && o.standoff(t) == null) Stance.PRESS else cur.stance
            out += Candidate(id, cur.copy(target = t, stance = st), Part.TARGET)
        }
        for (f in FluxUse.entries) if (f != cur.flux && (f == FluxUse.NORMAL || (f == FluxUse.BLEED && o.canBleed) ||
                (f == FluxUse.VENT && o.canVent))) out += Candidate(id, cur.copy(flux = f), Part.FLUX)
        if (o.canUseSys || cur.sys == SysUse.USE)
            out += Candidate(id, cur.copy(sys = if (cur.sys == SysUse.USE) SysUse.HOLD else SysUse.USE), Part.SYS)
        return out
    }

    /**
     * The CatPolicy that flies [intents] (absent CAT ships: the default intent) in VanillaSim: each intent for the
     * first [V4Tuning.v4Window] s, then the [model]'s continuation at every decision point; [log] records what the
     * rollout saw.
     */
    fun policy(intents: Map<String, Intent>, log: RolloutLog? = null,
               ctlLog: ((org.starficz.combataitweaks.plan.ControlRecord) -> Unit)? = null,
               /** The replay's switch data ([V4Tuning.v4ReDecide]'s labels): true when it set [RolloutChoice] itself. */
               override: ((String, RolloutState, RolloutChoice) -> Boolean)? = null): CatPolicy {
        val retreat = HashMap<String, Float>(); val bleed = HashMap<String, Float>()
        val vent = HashSet<String>(); val sys = HashMap<String, SysOrder>()
        val pin = HashMap<String, String>(); val stand = HashMap<String, Float>(); val floor = HashMap<String, Float>()
        for ((id, o) in ships) {
            val i = intents[id] ?: Intent()
            if (i.stance == Stance.BACK) retreat[id] = 0f
            else if (i.backAt > 0f) retreat[id] = i.backAt
            if (i.stance != Stance.BACK || model != null) floor[id] = o.hullFloor
            if (i.stance == Stance.HOLD) o.standoff(i.target)?.let { stand[id] = it }
            i.target?.let { pin[id] = it }
            when (i.flux) {
                FluxUse.BLEED -> bleed[id] = V4Tuning.v4Bleed
                FluxUse.VENT -> vent += id
                FluxUse.NORMAL -> {}
            }
            if (o.canUseSys) sys[id] = SysOrder(if (i.sys == SysUse.USE) SysAction.USE else SysAction.HOLD, snap.time)
        }
        val m = model
        val window = V4Tuning.v4Window
        val since = since
        val sw = switchModel?.takeIf { V4Tuning.v4ReDecide > 0f }
        val every = V4Tuning.v4ReDecide
        val margin = V4Tuning.v4ReMargin
        val hooks = object : CatIntents {
            override fun pinned(id: String) = pin[id]
            override fun standoff(id: String) = stand[id] ?: 0f
            override fun hullFloor(id: String) = floor[id] ?: Float.NaN
            override fun since(id: String) = since[id] ?: 0f
            override fun rollout(id: String, s: RolloutState, out: RolloutChoice): Boolean {
                log?.see(id, s)
                if (override != null && override(id, s, out)) return true
                if (m == null || s.time < window - 1e-3f) return false
                m.decide(s, out)
                if (sw != null) {
                    val k = (s.time - window) / every
                    if (kotlin.math.abs(k - kotlin.math.round(k)) < 1e-3f) sw.redecide(s, out, margin)
                }
                return true
            }
        }
        val fc = incoming
        return CatPolicy(retreatAt = retreat, bleed = bleed, ventNow = vent, sysOrders = sys, intents = hooks, incoming = fc,
            holdForecast = fc, replan = fc.isNotEmpty(), controller = controller, controlLog = ctlLog, window = window)
    }

    companion object {
        fun build(snap: Snapshot): Options {
            val byId = snap.ships.associateBy { it.id }
            val scene = scene(snap)
            val idx = snap.ships.withIndex().associate { (i, s) -> s.id to i }
            val ships = HashMap<String, ShipOptions>()
            for (id in snap.cat) {
                val sh = byId[id] ?: continue
                ships[id] = shipOptions(snap, sh, byId, scene, idx[id]!!)
            }
            return Options(snap, ships, clusters(snap, byId))
        }

        private fun shipOptions(snap: Snapshot, sh: SimShip, byId: Map<String, SimShip>, sc: TargetScene, s: Int): ShipOptions {
            val d = snap.fullInputs().defenses[sh.id]
            var near = -1; var nearG = Float.MAX_VALUE
            for (e in 0 until sc.n) if (sc.hostile(s, e)) { val g = sc.gap(s, e); if (g < nearG) { nearG = g; near = e } }
            val picks = LinkedHashSet<String>()
            if (near >= 0) picks += snap.ships[near].id
            for (rule in listOf(TargetRule.VULNERABLE, TargetRule.FOCUS, TargetRule.QUICK_KILL)) {
                val e = sc.pick(rule, s, -1)
                if (e >= 0) picks += snap.ships[e].id
            }
            val targets = picks.take(V4Tuning.v4Targets.toInt())
            val enemies = (0 until sc.n).filter { sc.hostile(s, it) }.mapTo(HashSet()) { snap.ships[it].id }
            val hold = HashMap<String, Float>()
            for (t in enemies) holdStandoff(sh, byId[t] ?: continue)?.let { hold[t] = it }
            val free = d != null && !d.isVenting && d.overloadLeft <= 0f
            val canBleed = free && d!!.shield != ShieldKind.NONE && d.hardFlux >= Tuning.bleedBranchFlux * d.maxFlux
            val canVent = free && d!!.canVent && d.flux >= Tuning.ventBranchFlux * d.maxFlux
            val sys = sh.system
            val canSys = free && sys != null && SysSearch.controlledKind(sys) != null && sys.state == 0 && sys.readyIn <= 0f &&
                !(sys.maxCharges in 1..1000 && sys.charges <= 0)
            val level = if (d != null) d.hull / max(1f, d.maxHull) else 1f
            return ShipOptions(sh.id, targets, hold, canBleed, canVent, canSys, min(V4Tuning.v4HullFloor, level - V4Tuning.v4HullDrop),
                enemies)
        }

        /**
         * The hold stance's stand-off from [t] for [sh]: its current centre distance beyond its approach range, capped
         * where its guns stop reaching; null when under [V4Tuning.v4HoldMin] (hold would fly as press).
         */
        fun holdStandoff(sh: SimShip, t: SimShip): Float? {
            val approach = Pursuit.approachDistance(sh, t.collisionRadius)
            val maxGun = sh.gunReach + sh.collisionRadius + t.collisionRadius
            val d = hypot(t.x - sh.x, t.y - sh.y)
            val s = min(d, maxGun) - approach
            return if (s >= V4Tuning.v4HoldMin) s else null
        }

        /** The ships as the target rules see them at the snapshot (indices: [Snapshot.ships]). */
        fun scene(snap: Snapshot): TargetScene {
            val sc = TargetScene(snap.ships.size)
            val defs = snap.fullInputs().defenses
            val dps = snap.inputs.shooters.associate { sh -> sh.shipId to sh.weapons.filter { !it.pd }.sumOf { it.sustainedDps.toDouble() }.toFloat() }
            for ((k, s) in snap.ships.withIndex()) {
                val d = defs[s.id]
                sc.x[k] = s.x; sc.y[k] = s.y; sc.radius[k] = s.collisionRadius; sc.owner[k] = s.owner
                sc.alive[k] = !s.isFighter && !s.isModule && (d == null || d.hull > 0f)
                sc.down[k] = d != null && (d.isVenting || d.overloadLeft > 0f)
                sc.shielded[k] = d != null && d.shield != ShieldKind.NONE
                sc.flux[k] = if (d != null) d.flux / max(1f, d.maxFlux) else s.hardFluxLevel
                sc.hullLevel[k] = if (d != null) d.hull / max(1f, d.maxHull) else 1f
                sc.effHp[k] = if (d == null) 1f else TargetScene.effectiveHp(d.hull, d.armor?.rating ?: 0f, sc.shielded[k], sc.down[k],
                    d.maxFlux - d.flux, d.fluxPerDamage * d.shieldDamageTakenMult)
                sc.reach[k] = s.weaponReach; sc.dps[k] = dps[s.id] ?: 0f; sc.speed[k] = s.maxSpeed
                sc.engage[k] = if (s.weaponReach > 0f) s.engagementRange else 0f
                sc.combat[k] = snap.vanilla[s.id]?.nonCombat != true
                sc.cat[k] = s.id in snap.cat
            }
            sc.prepare()
            return sc
        }

        /**
         * Engagement clusters (§6.2): CAT ships sharing an enemy ship within the longer of the two's gun reach plus
         * [V4Tuning.v4ClusterTime] s of closing at both top speeds, single linkage. A ship with no enemy near is alone.
         */
        fun clusters(snap: Snapshot, byId: Map<String, SimShip>): Map<String, Int> {
            val ids = snap.cat.filter { it in byId }.sorted()
            val parent = IntArray(ids.size) { it }
            fun find(x: Int): Int { var y = x; while (parent[y] != y) y = parent[y]; return y }
            val enemies = snap.ships.filter { !it.isFighter && !it.isModule && it.owner in 0..1 }
            val first = HashMap<String, Int>()
            for ((i, id) in ids.withIndex()) {
                val a = byId[id]!!
                for (e in enemies) {
                    if (e.owner == a.owner) continue
                    val gap = hypot(a.x - e.x, a.y - e.y) - a.collisionRadius - e.collisionRadius
                    if (gap > max(a.gunReach, e.gunReach) + (a.maxSpeed + e.maxSpeed) * V4Tuning.v4ClusterTime) continue
                    val k = first[e.id]
                    if (k == null) first[e.id] = i else parent[find(i)] = find(k)
                }
            }
            return ids.withIndex().associate { (i, id) -> id to find(i) }
        }
    }
}
