package org.starficz.combataitweaks.sim.vanilla

import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.plan.Steer
import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.VanillaSim.Agent
import org.starficz.combataitweaks.sim.VanillaSim.Gun
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.motion.*
import org.starficz.combataitweaks.sim.systems.WeaponClass
import org.starficz.combataitweaks.sim.weapons.*

// The attack module and its missile holds, regenerating-ammo latches and friendly-fire lines (docs/vanilla-ai/missile-fire.md, gunnery.md).
// Part of the vanilla-mimic sim ([VanillaSim]): extension functions on it, the per-ship state in [AttackState].
// Translation of obfuscated code: RC7 com.fs.starfarer.combat.ai.attack.AttackAIModule ("AAM" below) and its plan
// class oOOO; line numbers are RC7's.

/** One sim step in game frames: vanilla's alternating trigger pull adds one frame (1/60 s) to the volley clock. */
private const val FRAME = 1f / 60f

/** Vanilla's arc test (Utils.java:237, RC7): the bearing from (fx, fy) to (tx, ty) within [arc] / 2 of [mid]. */
private fun inArc(mid: Float, arc: Float, fx: Float, fy: Float, tx: Float, ty: Float): Boolean {
    if (arc >= 360f) return true
    val dx = tx - fx; val dy = ty - fy
    if (dx == 0f && dy == 0f) return false
    return abs(shortestRotation(mid, angleOf(dx, dy))) <= arc / 2f
}

/** A deterministic roll in [0, 1) from [seed] and [salt]: vanilla's Math.random(), seeded per ship, target and step. */
internal fun roll01(seed: Long, salt: Int): Float {
    var h = seed * -0x61c8864680b583ebL + salt * 0x5851F42D4C957F2DL
    h = (h xor (h ushr 31)) * -0x40a7b892e31b1a47L
    h = h xor (h ushr 29)
    return (h ushr 40).toInt() / 16777216f
}

/** Vanilla's weight by mount size in the attack module's scores (S 1, M 3, L 7; older snapshots: from the damage). */
internal fun sizeWeight(w: SimWeapon): Float = when (w.size) {
    1 -> 1f; 2 -> 3f; 3 -> 7f
    else -> {
        val x = if (w.missile != null) w.damage * max(1, w.burstSize) else w.sustainedDps
        val (m, l) = if (w.missile != null) 300f to 1000f else 120f to 350f
        if (x < m) 1f else if (x < l) 3f else 7f
    }
}

/** Shots per second (vanilla's derived getRoF). */
private fun rof(w: SimWeapon): Float =
    max(1, w.burstSize) / max(0.1f, w.chargeUp + w.burstDelay * (w.burstSize - 1) + w.cooldown)

/** Vanilla's getBurstFireDuration: a burst beam's burst, a projectile weapon's burst delays. */
private fun burstTime(w: SimWeapon): Float =
    if (w.mode == FireMode.BURST_BEAM) w.burstDuration else w.burstDelay * max(0, w.burstSize - 1)

private fun isBeam(w: SimWeapon) = w.mode == FireMode.BEAM || w.mode == FireMode.BURST_BEAM

/**
 * getProjectileFadeRange() <= 0 (O0oO.java:281-297, RC7: fade time x speed; 0 for beams and hitscan): the group-ready
 * vote's range cut (AAM.java:527). Older snapshots without [SimWeapon.fadeRange]: beams only.
 */
internal fun noFade(w: SimWeapon) = if (w.fadeRange >= 0f) w.fadeRange <= 0f else isBeam(w)

/**
 * One (group, target) evaluation of the attack module (AAM.java:727-1710), and the per-weapon temporaries of its
 * weapon loop: scratch, reused ([AttackState.cur], [AttackState.best]).
 */
internal class AttackEval {
    /** Its group, target (an agent, or a fighter in [VanillaSim.fighterList]), the target's index in the gun's targets, distance. */
    var group = -1; var agent = -1; var fighter = -1; var ti = -1; var d = 0f; var speed = Float.MAX_VALUE
    /** The plan: score, fire duration, maxShots, aim time, weapons in reach, beams (speed > 100000), speed sum, flux to fire. */
    var score = 0f; var dur = Float.MAX_VALUE; var maxShots = Float.MAX_VALUE; var aim = 0f
    var count = 0; var nInf = 0; var speedSum = 0f; var fluxCost = 0f; var minRange = 10000f
    /** STRIKE in the group, one shot (var22), doNotAim-like (var15 / var24), FF matters, alternating best weapon. */
    var strike = false; var once = false; var noAim = false; var ff = false; var alt = -1
    var altSum = 0f; var altBest = 0f; var altOnce = false; var altNoAim = false
    /** The duration set by the group pass (var131), and whether any weapon has ammo (vanilla's var58 inverted). */
    var dur0 = Float.MAX_VALUE; var hasAmmo = false
    // per weapon (the weapon loop's locals)
    var wt = 0f; var travel = 0f; var dissGain = 0f; var dist = 0f; var noAimLike = false; var conserveAt = 0f
    var ammo = 0; var uses = false; var overkill = false; var excess = 0f; var once1 = false; var hold = false

    fun reset(gi: Int, tg: AttackTarget, tIndex: Int) {
        group = gi; agent = tg.agent; fighter = tg.fighter; ti = tIndex; d = tg.d
        score = 0f; dur = Float.MAX_VALUE; maxShots = Float.MAX_VALUE; aim = 0f
        count = 0; nInf = 0; speedSum = 0f; fluxCost = 0f; minRange = 10000f
        strike = false; once = false; noAim = false; ff = false; alt = -1
        altSum = 0f; altBest = 0f; altOnce = false; altNoAim = false; hasAmmo = false
    }
}

/** The target-level inputs of an evaluation (AAM.java:765-998, 907-919), shared by its groups. */
internal class AttackTarget {
    /** An agent's index, or (-1) a fighter's index in [VanillaSim.fighterList]. */
    var agent = -1; var fighter = -1
    var x = 0f; var y = 0f; var vx = 0f; var vy = 0f; var facingDeg = 0f
    var r = 0f; var d = 0f; var hp = 0f; var maxHp = 0f; var rating = 0f; var armorFace = 0f
    var ord = 2; var hullClass = HullClass.OTHER; var isFighter = false; var module = false; var phased = false
    var venting = false; var diss = 0f; var fluxPerDamage = 1f; var shieldTaken = 1f; var shieldArc = 0f
    var shieldUp = false; var heavy = 0
    var shielded = false; var omni = false; var frontShield = false; var phaseShip = false; var noDefences = false
    /** Shield on and facing us within max(30, arc) (var126), facing within 120 of its facing (var127), within arc + 130 (var128); we're within its front 120 (var129). */
    var facing = false; var front = false; var near = false; var inFront = false
    var closing = 0f; var crossing = 0f; var speed = 0f; var bearing = 0f
    var defenceless = 0f; var down = false; var flux = 0f; var fluxAvail = 0f; var hard = 0f
    var panic = false; var near61 = false; var near62 = false; var slow64 = false
    var seed = 0L
}

/**
 * Vanilla's attack module state for one ship ([VanillaSim.Gun.atk]; AttackAIModule.java, RC7): its weapon groups,
 * their lockouts, the plan it fires, its ship target, the friendly-fire holds and its scratch.
 */
internal class AttackGroupTemplate(val groups: Array<IntArray>, val gflags: IntArray)

internal class AttackState private constructor(
    weapons: List<SimWeapon>, locks: FloatArray, tpl: AttackGroupTemplate,
) {
    constructor(weapons: List<SimWeapon>, locks: FloatArray = FloatArray(0)) : this(weapons, locks, buildTemplate(weapons))
    constructor(shooter: SimShooter) : this(shooter.weapons, shooter.attackLocks, templateFor(shooter))

    /** The ship's weapon groups (by [SimWeapon.group]; older snapshots: by missile type or gun type), weapon indices. */
    val groups: Array<IntArray> = tpl.groups
    /** Per group: its static flags ([G_NO_AIM]...). */
    val gflags: IntArray = tpl.gflags
    /** Per group: locked out until (vanilla's 3-6 s after a finished volley, AAM.java:413-417). */
    val lock: FloatArray = FloatArray(groups.size) { gi ->
        val g = weapons[groups[gi][0]].group
        if (g in locks.indices && locks[g] > 0f) locks[g] else -1f
    }
    /** The plan: its group (-1: none), target index in the gun's targets, timeout, duration, fire clock, aim time and clock. */
    var group = -1; var ti = -1; var until = 0f; var dur = 0f; var elapsed = 0f; var aim = 0f; var aimed = 0f
    var maxShots = Float.MAX_VALUE; var ammo0 = 0; var strike = false; var ff = false; var noAim = false
    /** The plan's fighter target ([VanillaSim.fighterList] index; -1: a ship, [VanillaSim.Gun.planAgent]). */
    var fighter = -1
    /** The plan's group uses flux, its weapons' mean projectile speed (MAX_VALUE: beams only), longest burst, least range. */
    var flux = false; var speed = Float.MAX_VALUE; var burst = 0f; var minRange = 0f
    /** Alternating: the weapon the plan fires (-1: every weapon, or a same-weapon group's rotation), the rotation. */
    var alt = -1; var rot = 0
    /** Vanilla's alternating trigger pull timer (a module field: kept across plans), and the next selection. */
    var pull = 0.15f; var nextEval = 0f
    /** The captured plan ([SimShooter.attackPlan]) has been taken up ([atkResume], on the module's first step). */
    var resumed = false
    /**
     * The ship's selected weapon group (an index in [groups]; -1: none of them, or not known): a plan's start selects
     * its group (AAM.java:658), an empty selection the best one by [atkNullPick] (:603, :664-713). A selected group on
     * autofire is "override active" (WeaponGroup.isOverrideActive): a plan on it goes on (:306) and it stays a
     * candidate (:731).
     */
    var selected = -1
    /**
     * The module's firing clock on its plan target (AAM.java:170-194, RC7): seconds the fire command went out (each
     * frame after one that gave it), zeroed on a new plan target or after 3 s without firing. It sharpens the plan's
     * lead (OO0O.java:3104-3115: accuracy less it / 15). Not captured: 0 at the snapshot.
     */
    var fireTime = 0f; var idleTime = 0f; var fireTarget = -1; var firedNow = false
    /**
     * The ship target (an index in the gun's targets; -1 none; -2 not set yet): vanilla's AI sets it only here, to the
     * plan's target while it fires, and clears it on an abort; autofire prefers it (AAM.java:294, :308).
     */
    var shipTarget = -2
    /** The primary group's and the best gun group's range (vanilla's øO0000 and String), whether it has a gun (Õo0000). */
    var primaryRange = -1f; var gunRange = 2000f; var hasGun = false
    /** Manual weapons (never autofired: [VanillaSim.Gun.manual]), set on first use. */
    var manual: BooleanArray? = null
    /** Per weapon, the attack module's aim target while it plans (-1: none). */
    val aimArr = IntArray(weapons.size) { -1 }
    /** Per weapon: an ally or a hulk in its line of fire ([lineOfFire]); held for it ([ffHolds]); hold rewritten each step by another rule. */
    val lof = BooleanArray(weapons.size)
    val ffHeld = BooleanArray(weapons.size)
    var anyLof = false
    var anyFfHeld = false
    var forceDirty = false
    var fresh: BooleanArray? = null
    val tgt = AttackTarget()
    var cur = AttackEval(); var best = AttackEval()

    companion object {
        private fun templateFor(shooter: SimShooter): AttackGroupTemplate {
            (shooter.attackGroupsCache as? AttackGroupTemplate)?.let { return it }
            val t = buildTemplate(shooter.weapons)
            shooter.attackGroupsCache = t
            return t
        }

        private fun buildTemplate(weapons: List<SimWeapon>): AttackGroupTemplate {
            val byGroup = java.util.TreeMap<Int, MutableList<Int>>()
            val byKey = LinkedHashMap<Any, MutableList<Int>>()
            for (k in weapons.indices) {
                val w = weapons[k]
                if (w.group >= 0) byGroup.getOrPut(w.group) { ArrayList() } += k
                else byKey.getOrPut(w.missile ?: "${w.mode}/${w.kind}/${w.damage}/${w.range}") { ArrayList() } += k
            }
            val groups = (byGroup.values + byKey.values).map { it.toIntArray() }.toTypedArray()
            val gflags = IntArray(groups.size) { gi -> groupFlags(weapons, groups[gi]) }
            return AttackGroupTemplate(groups, gflags)
        }
        /** [atkNullPick]'s choice over [groups] of [ws] ([auto]: whether a group is on autofire). */
        fun nullPick(groups: Array<IntArray>, ws: List<SimWeapon>, auto: (Int) -> Boolean): Int = nullPickOf(groups, ws, auto)

        /** Every weapon doNotAim-like (var15), a heatseeker (var29), one weapon type (var17), FF matters (var14), uses flux (var30), alternating. */
        const val G_NO_AIM = 1
        const val G_HEAT = 2
        const val G_SAME = 4
        const val G_FF = 8
        const val G_FLUX = 16
        const val G_ALT = 32

        /**
         * One weapon type, as vanilla's group pass tests it (AttackAIModule.java:861: the same weapon id). Older snapshots
         * (no id): mode, damage kind and damage, missile or not, ammo and range within 5 %. Before 2026-11-20 the
         * missiles were compared by reference: every decoded weapon has its own MissileInfo, so no missile group was
         * ever "one type" and its volley was never sized (a Pegasus's two Dragon pods: 3.45 launches per 10 s vs 0.72
         * real, fired again after each fast missile racks reset).
         */
        fun sameWeapon(a: SimWeapon, b: SimWeapon): Boolean {
            if (a.weaponId.isNotEmpty() && b.weaponId.isNotEmpty()) return a.weaponId == b.weaponId
            return a.mode == b.mode && a.kind == b.kind && a.damage == b.damage && (a.missile == null) == (b.missile == null) &&
                a.maxAmmo == b.maxAmmo && kotlin.math.abs(a.range - b.range) <= 0.05f * kotlin.math.max(a.range, b.range)
        }

        /** The group pass's static flags (AAM.java:814-893). */
        fun groupFlags(ws: List<SimWeapon>, ks: IntArray): Int {
            var f = G_NO_AIM or G_SAME
            var first: SimWeapon? = null
            for (k in ks) {
                val w = ws[k]
                if (w.hint(WeaponHint.ALTERNATING)) f = f or G_ALT
                if (w.hint(WeaponHint.NO_MANUAL_FIRE)) continue
                if (!w.hint(WeaponHint.DO_NOT_AIM) && !poorSide(w)) f = f and G_NO_AIM.inv()
                if (w.hint(WeaponHint.HEATSEEKER)) f = f or G_HEAT
                if (w.fluxCost > 0f) f = f or G_FLUX
                if (w.friendlyFire) f = f or G_FF
                val p = first
                if (p == null) first = w
                else if (!sameWeapon(p, w)) f = f and G_SAME.inv()
            }
            return f
        }

        /** A GUIDED_POOR missile mounted over 5 degrees off the bow (var52 / var73): it fires like DO_NOT_AIM. */
        fun poorSide(w: SimWeapon) = w.missile != null && abs(w.slotAngle) > 5f && w.hint(WeaponHint.GUIDED_POOR)
    }
}

/**
 * Vanilla's attack module (AAM.java:155-445, RC7): ONE plan at a time over the ship's weapon groups that aren't on
 * autofire (manual missile groups and groups the autofire discipline switched off). SELECT runs whenever no plan is
 * on: no candidate waits 1 s; a candidate starts FIRE, which times out after 3 s + its aim time. Each step of FIRE:
 * its target gone, its group back on autofire or the flux-efficiency vote failing aborts (a 0.25-0.75 s wait, the
 * ship target cleared); DO_NOT_USE_FLUX, a phased target (flux-using plans, own flux over 0.3), the aim clock, a hulk
 * or an ally in the line, or the group not lined up (most of its weight not aimed) skip the step; else the trigger is
 * pulled (alternating same-weapon groups: once every 0.2-0.3 s) and the fire clock runs. The volley ends when its
 * clock reaches the duration or its shots are spent (maxShots): the group is locked out 3-6 s and SELECT runs at
 * once. Every lockout is cleared while the plan's target stays overloaded or venting over 4 s. Vanilla runs this
 * while the ship vents or is overloaded too: its plans "fire" nothing then and still lock their groups out. A ship
 * the vanilla AI flies gets its autofire priority target from here ([AttackState.shipTarget]).
 */
internal fun VanillaSim.attackModule(g: Gun, a: Agent, time: Float, i: Int, missiles: Boolean, guns: Boolean, dt: Float = DT) {
    val st = g.atk
    if (st.forceDirty) { java.util.Arrays.fill(g.force, false); st.forceDirty = false }
    if (st.group < 0 && st.resumed && time < st.nextEval && st.fireTime == 0f && st.shipTarget < 0 && SimDebug.attackLog == null) return
    SimDebug.attackLog?.let { log -> if (i % 10 == 0) atkLog(log, g, a, i) }
    if (st.manual == null) st.manual = BooleanArray(g.shooter.weapons.size).also { m -> for (k in g.manual) m[k] = true }
    if (st.primaryRange < 0f) atkRanges(st, g.shooter.weapons, a.ship.collisionRadius)
    // the ship target: the snapshot's at first; cleared once it's gone (BasicShipAI.java:272-274)
    if (!st.resumed) { st.resumed = true; atkResume(g, a, time) }
    atkFireClock(st, dt)
    if (st.shipTarget == -2) atkShipTarget(g, a, a.ship.shipTargetId?.let { g.index[it] } ?: -1)
    else if (st.shipTarget >= 0 && g.targets[st.shipTarget].gone) atkShipTarget(g, a, -1)
    if (st.group >= 0) {
        if (atkTargetDown(st, g) && atkTargetDefenceless(st, g) > 4f) java.util.Arrays.fill(st.lock, -1f)
        if (time >= st.until) {
            atkEnd(g, a, time, "timeout")
            st.nextEval = time
        } else {
            // DO_NOT_USE_FLUX skips the fire step only (AAM.java:234): the plan stays until it times out
            val vt = g.volley.shipTarget
            val own = if (vt >= 0) g.targetAgent?.getOrNull(vt) ?: -1 else if (a.cat) -1 else a.target
            if (doNotUseFlux(a, time, if (own >= 0) agents[own] else null)) return
            when (atkFire(g, a, time, i, dt)) {
                0 -> return
                1 -> {
                    st.lock[st.group] = time + 3f + 3f * roll01(hash(a.id) + i, 7)
                    atkEnd(g, a, time, "done")
                    st.nextEval = time
                }
                else -> {
                    atkEnd(g, a, time, "abort")
                    atkShipTarget(g, a, -1)
                    st.nextEval = time + 0.5f * (0.5f + roll01(hash(a.id) + i, 11))
                }
            }
        }
    }
    if (time < st.nextEval) return
    atkSelect(g, a, time, i, missiles || guns, guns)
}

/** [SimDebug.attackLog]: the plan now, as "weapon group:target id prefix" ("-": none). */
private fun VanillaSim.atkLog(log: HashMap<String, Array<String?>>, g: Gun, a: Agent, i: Int) {
    val st = g.atk
    val row = log.getOrPut(a.id) { arrayOfNulls(steps / 10 + 1) }
    val k = i / 10
    if (k >= row.size) return
    row[k] = if (st.group < 0) "-" else {
        val wg = g.shooter.weapons[st.groups[st.group][0]].group
        val tid = if (st.fighter >= 0) fighterList[st.fighter].ship.id else if (g.planAgent >= 0) agents[g.planAgent].id else "?"
        "$wg:${tid.take(8)}"
    }
}

/**
 * The attack module as captured ([SimShooter.attackPlan]; [org.starficz.combataitweaks.capture.AttackPlanCapture]),
 * taken up on its first step: in FIRE, its plan goes on (same group and target, fire clock, duration, ammo at the start
 * and shot budget, aim time and clock, flags, and what is left of its 3 s + aim time window: the state timer's limit
 * less the timer, AAM.java:257-273); in WAIT, the next selection when the wait ends; SELECT selects at once. Without a
 * capture (older snapshots), or with a plan whose group or target the sim doesn't have, the module starts fresh: a
 * selection at once. Before 2026-11-23 every snapshot started fresh, so one taken mid-volley got a new window and shot
 * budget: a Pegasus fired a second Dragonfire volley there that the real plan's timeout cut off (vv-capture2 seed 2).
 */
private fun VanillaSim.atkResume(g: Gun, a: Agent, time: Float) {
    val st = g.atk
    val sel = atkCapturedSelection(g, a)
    if (sel >= -1) st.selected = sel
    val p = inputs.shooterById[a.id]?.attackPlan
    if (SimDebug.ship?.let { a.id.startsWith(it) } == true) SimDebug.out("    atk resume %s selected %d (captured %d) plan %s group %d".format(
        a.id.take(8), st.selected, a.info?.selectedGroup ?: -9, p?.state, p?.group ?: -9))
    if (p == null) return
    val left = max(0f, p.limit - p.timer)
    st.pull = p.pullTimer
    when (p.state) {
        AttackPlan.WAIT -> st.nextEval = time + left
        AttackPlan.FIRE -> {
            val id = p.targetId ?: return
            val ti = g.index[id] ?: return
            var gi = -1
            for (k in st.groups.indices) if (g.shooter.weapons[st.groups[k][0]].group == p.group) { gi = k; break }
            if (gi < 0) return
            val agent = agents.firstOrNull { it.id == id }?.index ?: -1
            val fighter = if (agent >= 0) -1 else fighterList.indexOfFirst { it.ship.id == id }
            if (agent < 0 && fighter < 0) return
            st.group = gi; st.ti = ti; g.planAgent = agent; st.fighter = fighter
            // the plan's start selected its group (AAM.java:658); older snapshots don't capture the selection
            if (sel < -1) st.selected = gi
            st.dur = p.duration; st.maxShots = p.maxShots; st.aim = p.aimTime; st.aimed = p.aimClock; st.elapsed = p.elapsed
            st.until = time + left
            st.strike = p.strike; st.ff = p.friendlyFire; st.noAim = p.allDoNotAim; st.alt = p.altIndex
            st.speed = p.speed; st.minRange = p.minRange; st.flux = p.usesFlux; st.burst = p.burst
            st.ammo0 = p.ammoAtStart.toInt()
            java.util.Arrays.fill(st.aimArr, -1)
            for (k in st.groups[gi]) st.aimArr[k] = ti
            g.volley.aimAt = st.aimArr; g.volley.aimPending = true
        }
    }
}

/**
 * The captured selected weapon group ([org.starficz.combataitweaks.sim.model.VanillaInfo.selectedGroup]) as an index in
 * [AttackState.groups]: -1 none (or a group the sim doesn't have), -2 not captured (older snapshots).
 */
private fun VanillaSim.atkCapturedSelection(g: Gun, a: Agent): Int {
    val info = a.info ?: return -2
    if (info.selectedGroup < 0) return if (info.stats != null || info.sinceLastDamage >= 0f) -1 else -2
    val st = g.atk
    for (k in st.groups.indices) if (g.shooter.weapons[st.groups[k][0]].group == info.selectedGroup) return k
    return -1
}

/** Sets [g]'s ship target ([AttackState.shipTarget]) and, for a ship the vanilla AI flies, autofire's priority target. */
private fun atkShipTarget(g: Gun, a: Agent, ti: Int) {
    g.atk.shipTarget = ti
    if (!a.cat) g.volley.priority = ti
}

private fun VanillaSim.atkTargetDown(st: AttackState, g: Gun): Boolean =
    st.fighter < 0 && g.planAgent >= 0 && agents[g.planAgent].down()

private fun VanillaSim.atkTargetDefenceless(st: AttackState, g: Gun): Float =
    if (st.fighter >= 0 || g.planAgent < 0) 0f else agents[g.planAgent].let { max(it.overloadLeft(), it.ventLeft()) }

/** Ends [g]'s plan: its weapons back to autofire targeting. */
private fun VanillaSim.atkEnd(g: Gun, a: Agent, time: Float, why: String) {
    val st = g.atk
    if (SimDebug.ship?.let { a.id.startsWith(it) } == true) SimDebug.out("    atk t+%.2f %s plan group %d %s (fired %.2f of %.2f s)".format(
        time, a.id.take(8), st.group, why, st.elapsed, st.dur))
    // the decision diff (DecisionLog, off elsewhere): why the plan ended; an abort's cause by elimination (atkFire's 2s)
    DecisionLog.out?.let { decisionEvent(a, time, "atk-" + if (why != "abort") why
        else if (atkBody(g) == null) "abort:gone" else if (!atkGroupOn(g, st.group)) "abort:auto" else "abort:flux") }
    st.group = -1
    java.util.Arrays.fill(st.aimArr, -1)
    g.volley.aimAt = null; g.volley.aimPending = true
}

/** The plan target's body (a ship or a fighter), null once it is dead. */
private fun VanillaSim.atkBody(g: Gun): Body? {
    val st = g.atk
    if (st.fighter >= 0) return fighterList[st.fighter].takeIf { !it.dead }?.body
    return agents[g.planAgent].takeIf { alive(it) }?.body
}

/**
 * One FIRE step of [g]'s plan (AAM.java:297-432): 0 the plan goes on, 1 the volley is done, 2 aborted. The line of
 * fire: a hulk on the ship-to-lead-point line skips the step (:331); with FF-capable weapons, an ally danger over 0.1
 * on that line (any, for STRIKE) has each weapon checked along its own line ([lineOfFire]), any blocked skips (:332-386).
 * DELAY_STRIKE_FIRE (a disruptor's or entropy amplifier's AI, [Agent.delayStrikeFireUntil]) skips a STRIKE plan's step (:310).
 */
private fun VanillaSim.atkFire(g: Gun, a: Agent, time: Float, i: Int, stepDt: Float): Int {
    val st = g.atk
    val tb = atkBody(g) ?: return 2
    if (!atkGroupOn(g, st.group)) return 2
    atkShipTarget(g, a, st.ti)
    val t = if (st.fighter < 0) agents[g.planAgent] else null
    if (t != null && t.phased && a.flux() > 0.3f && st.flux) return 0
    if (st.strike && time < a.delayStrikeFireUntil) return 0
    if (!atkFluxOk(g, a, t, st.group, time)) return 2
    if (st.aimed < st.aim) { st.aimed += stepDt; return 0 }
    val r = if (t != null) t.ship.collisionRadius else fighterList[st.fighter].ship.collisionRadius
    // the plan's lead point (AAM.java:318-321, OO0O.java:3103-3183): none while the shot can't gain on the target
    // ((closing + speed) x accuracy under 100, only in this step: OO0O.null), the fire step skipped
    val sx = a.body.x - tb.x; val sy = a.body.y - tb.y
    val cd = max(1e-3f, length(sx, sy))
    val closing = (sx * (tb.vx - a.body.vx) + sy * (tb.vy - a.body.vy)) / cd
    val acc = atkAccuracy(a, st)
    if (atkNoLead(closing, st.speed, acc)) return 0
    val lead = if (st.speed >= 100000f) 0f else leadTime(max(0f, cd - 0.75f * (a.ship.collisionRadius + r)), closing, st.speed, acc)
    val px = tb.x + (tb.vx - a.body.vx) * lead; val py = tb.y + (tb.vy - a.body.vy) * lead
    val skip = t?.index ?: -1
    if (hulkBlocks(a, skip, a.body.x, a.body.y, px, py, tb.x, tb.y, r)) return 0
    val ks = st.groups[st.group]
    val ws = g.shooter.weapons
    if (st.ff) {
        var anyLof = false
        for (k in ks) if (!ws[k].hint(WeaponHint.NO_MANUAL_FIRE) && st.lof[k]) { anyLof = true; break }
        if (anyLof) {
            val loose = t == null || t.phased
            val danger = ffDanger(a, skip, a.body.x, a.body.y, px, py, tb.x, tb.y, r, tb.vx, tb.vy, loose, st.speed, st.burst, st.minRange)
            if (danger > 0.1f || (st.strike && danger > 0f)) return 0
        }
    }
    val sameAlt = st.alt < 0 && (st.gflags[st.group] and (AttackState.G_ALT or AttackState.G_SAME)) ==
        (AttackState.G_ALT or AttackState.G_SAME)
    if (!atkReady(g, a, px, py, r, time, if (sameAlt) st.rot % ks.size else st.alt)) return 0
    var dt = stepDt
    if (sameAlt) {
        // one trigger pull every 0.2-0.3 s, 3 % of the frames skipped, each pull one frame of the volley clock
        if (roll01(hash(a.id) + i, 13) > 0.97f) return 0
        st.pull -= stepDt
        if (st.pull > 0f) return 0
        st.pull = 0.2f + 0.1f * roll01(hash(a.id) + i, 17)
        dt = FRAME
    }
    if (st.dur > 0f && st.maxShots > 0f) {
        when {
            st.alt >= 0 -> { g.force[ks[st.alt]] = true; st.forceDirty = true }
            sameAlt -> {
                // the group's active weapon: the next one in turn that is ready
                var pick = -1
                for (j in ks.indices) {
                    val k = ks[(st.rot + j) % ks.size]
                    if (!ws[k].hint(WeaponHint.NO_MANUAL_FIRE) && g.volley.ammoLeft(k) != 0 && !g.volley.cycling(k)) { pick = k; st.rot = (st.rot + j + 1) % ks.size; break }
                }
                if (pick >= 0) { g.force[pick] = true; st.forceDirty = true }
            }
            else -> for (k in ks) if (!ws[k].hint(WeaponHint.NO_MANUAL_FIRE)) { g.force[k] = true; st.forceDirty = true }
        }
        st.firedNow = true
    }
    st.elapsed += dt
    return if (st.elapsed >= st.dur || st.ammo0 - atkAmmo(g, st.group) >= st.maxShots) 1 else 0
}

/** [AttackState.fireTime]'s step (AAM.java:170-194): the last step's fire command counts; a new plan target restarts it. */
private fun atkFireClock(st: AttackState, dt: Float) {
    val tgt = if (st.group >= 0) st.ti else -1
    if (tgt >= 0 && tgt != st.fireTarget) { st.fireTarget = tgt; st.fireTime = 0f; st.idleTime = 0f }
    if (st.firedNow) { st.fireTime += dt; st.idleTime = 0f } else st.idleTime += dt
    if (st.idleTime > 3f) { st.fireTime = 0f; st.idleTime = 0f; st.fireTarget = -1 }
    st.firedNow = false
}

/** The plan lead's accuracy (OO0O.java:3086-3121): the ship's aim accuracy (1.5 unknown) less the firing clock / 15, at least 1. */
private fun VanillaSim.atkAccuracy(a: Agent, st: AttackState): Float {
    val raw = inputs.shooterById[a.id]?.aimAccuracy ?: 0f
    return max(1f, (if (raw > 0f) raw else 1.5f) - st.fireTime / 15f)
}

/**
 * No plan lead point (OO0O.java:3160-3162 under OO0O.null, set by the fire step alone, AAM.java:319-321): the shot's
 * speed plus the target's closing speed, times the accuracy, under 100 (a slow missile at a target running away).
 */
internal fun atkNoLead(closing: Float, speed: Float, acc: Float): Boolean = speed < 100000f && (closing + speed) * acc < 100f

/** Ammo left in group [gi]'s ammo-using weapons (oOOO.java:53-77): a volley's maxShots counts what it spent. */
private fun atkAmmo(g: Gun, gi: Int): Int {
    var n = 0
    for (k in g.atk.groups[gi]) { val a = g.volley.ammoLeft(k); if (a >= 0) n += a }
    return n
}

/** Group [gi] isn't on autofire: one of its weapons is manual or switched off by the fire discipline. */
/**
 * Whether the attack module may fire group [gi] (AAM.java:306, :731): off autofire ([atkGroupOff]), or the selected
 * group ([AttackState.selected]: its override is active). The sim used the first alone, so a captured plan whose group
 * the autofire manager had put back on autofire aborted on its first step (capture10: about 270 of the 337 step-0
 * aborts, which the decision log filed as the flux vote).
 */
private fun atkGroupOn(g: Gun, gi: Int): Boolean = gi == g.atk.selected || atkGroupOff(g, gi)

/**
 * The group vanilla selects when a selection finds nothing (AAM.java:664-713): over its groups 0-6 in order, weighing
 * each by its manual-fire weapons (S 1, M 4, L 8), 1000 + that off autofire, 1000 - it on autofire; a missing group
 * scores 1000 when the best so far is none or on autofire. Returns its index in [AttackState.groups], -1: none.
 */
internal fun atkNullPick(g: Gun): Int = AttackState.nullPick(g.atk.groups, g.shooter.weapons) { !atkGroupOff(g, it) }

/** [atkNullPick] over [groups] of [ws], [auto] telling a group on autofire. */
internal fun nullPickOf(groups: Array<IntArray>, ws: List<SimWeapon>, auto0: (Int) -> Boolean): Int {
    var best = -1; var bestScore = 0f; var any = false; var bestAuto = false
    for (n in 0 until 7) {
        var gi = -1
        for (q in groups.indices) if (ws[groups[q][0]].group == n) { gi = q; break }
        if (gi >= 0) {
            var wt = 0f
            for (k in groups[gi]) if (!ws[k].hint(WeaponHint.NO_MANUAL_FIRE)) wt += when (ws[k].size) { 2 -> 4f; 3 -> 8f; else -> 1f }
            val auto = auto0(gi)
            val score = if (auto) 1000f - wt else 1000f + wt
            if (!any || score > bestScore) { best = gi; bestScore = score; bestAuto = auto; any = true }
        } else if (best < 0 || bestAuto) { best = -1; bestScore = 1000f; bestAuto = false; any = true }
    }
    return best
}

private fun atkGroupOff(g: Gun, gi: Int): Boolean {
    val m = g.atk.manual!!
    for (k in g.atk.groups[gi]) if (m[k] || !g.volley.autofireOn(k)) return true
    return false
}

/**
 * Vanilla's "group lined up" vote (AAM.java:447-563): the plan's weapons in reach of the lead point (px, py),
 * weighted by size (S 1, M 2, L 3), aimed (its barrel's live angle, [Volley.angle], within the target's angular radius
 * [r]; a STRIKE plan a quarter of it, a missile hardpoint plus its lateral offset) against not aimed; fire only when
 * aimed outweighs. An alternating group counts its active weapon only ([active], its index in the group; -1: all).
 * Disabled weapons don't vote.
 */
private fun VanillaSim.atkReady(g: Gun, a: Agent, px: Float, py: Float, r: Float, time: Float, active: Int): Boolean {
    val st = g.atk
    val ws = g.shooter.weapons
    val cf = cos(Math.toRadians(a.body.facing.toDouble())).toFloat(); val sf = sin(Math.toRadians(a.body.facing.toDouble())).toFloat()
    var ready = 0f; var not = 0f
    if (st.selected < 0) return false
    val ks = st.groups[st.selected]
    val act = if (st.selected == st.group) active else -1
    for (j in ks.indices) {
        val k = ks[j]
        val w = ws[k]
        if (g.volley.ammoLeft(k) == 0 || w.hint(WeaponHint.NO_MANUAL_FIRE) || g.volley.isDisabled(k, time)) continue
        if (act >= 0 && j != act) continue
        val fromShip = w.hint(WeaponHint.RANGE_FROM_SHIP)
        val mx = if (fromShip) a.body.x else a.body.x + w.mountX * cf - w.mountY * sf
        val my = if (fromShip) a.body.y else a.body.y + w.mountX * sf + w.mountY * cf
        var d = length(px - mx, py - my)
        if (fromShip) d -= a.ship.collisionRadius
        val sw = (w.size.coerceIn(1, 3)).toFloat()
        val k15 = if (st.strike) 0.25f else 1f
        var k17 = 1f; var side = 0f
        if (w.hardpoint && w.missile != null) { side = min(r * 0.5f, abs(w.mountY * 0.6f)); k17 = 2f }
        val margin = (k15 * r + side) / (2f * Math.PI.toFloat() * max(1f, d)) * 360f
        var inA = inArc(a.body.facing + w.slotAngle, w.arc + margin * k17, mx, my, px, py)
        var range = w.range
        if (noFade(w) && range > 300f) range -= r * 0.4f
        if (!inA && st.noAim) { range *= 0.9f; inA = true }
        if (!inA || d > range + r * 0.75f) continue
        // the barrel's live angle against the bearing to the lead point, less the margin (AAM.java:536-541)
        val off = if (st.noAim) 0f else max(0f, abs(shortestRotation(a.body.facing + g.volley.angle(k), angleOf(px - mx, py - my))) - margin)
        if (off > 0f) not += sw else ready += sw
    }
    return ready > not
}

/** The primary and best gun groups' ranges (AAM.java:1740-2039, float()), from the snapshot's weapons. */
private fun atkRanges(st: AttackState, ws: List<SimWeapon>, radius: Float) {
    var bestScore = 0f; var primary = 0f; var bestGun = 0f; var gun = -1f
    for (ks in st.groups) {
        var score = 0f; var range = 10000f; var missilesOnly = true; var n = 0
        for (k in ks) {
            val w = ws[k]
            if (w.ammo == 0 || w.hint(WeaponHint.NO_MANUAL_FIRE)) continue
            n++
            if (w.missile == null) missilesOnly = false
            if (w.missile == null && (!w.pd || w.arc <= 10f)) st.hasGun = true
            var wt = sizeWeight(w) * (if (w.hardpoint) 2f else 1f)
            if (w.weaponClass == WeaponClass.BALLISTIC) wt += 1f
            if (w.missile != null) wt += 2f
            if (w.pd) wt *= 0.25f
            var fwd = 0f
            val forward = abs(shortestRotation(w.slotAngle, 0f)) <= w.arc / 2f
            if (!forward) {
                val off = abs(shortestRotation(w.slotAngle + shortestRotation(w.slotAngle, 0f).coerceIn(-w.arc / 2f, w.arc / 2f), 0f))
                wt *= (if (w.pd) 0.5f else 1f) * (180f - off) / 180f
            } else fwd = max(0f, radius * 0.6f - w.mountX)
            if (w.range < range) range = max(100f, w.range - fwd)
            if (w.missile != null && w.ammo >= 0 && w.ammo <= max(1, w.burstSize) * 5 && !w.hint(WeaponHint.DO_NOT_CONSERVE)) wt -= 2f * wt
            score += wt
        }
        if (n == 0) range = 0f
        if (score > bestScore || (score == bestScore && range < primary)) { bestScore = score; primary = range }
        if (!missilesOnly && score > bestGun) { bestGun = score; gun = range }
    }
    st.primaryRange = primary
    st.gunRange = if (gun < 0f) 2000f else gun
}

/**
 * SELECT (AAM.java:569-662): every (group not on autofire and not locked out, enemy within the farthest reach and
 * not hidden by the fog of war now: [updateFog]) pair is evaluated ([atkEval]); the best score wins, the nearer on a
 * tie; plans against fighters only when no ship has one (they sort last). Flux-using groups only with [guns].
 */
private fun VanillaSim.atkSelect(g: Gun, a: Agent, time: Float, i: Int, others: Boolean, guns: Boolean) {
    val st = g.atk
    val ws = g.shooter.weapons
    var reach = 0f
    for (k in ws.indices) if (!ws[k].hint(WeaponHint.NO_MANUAL_FIRE) && g.volley.ammoLeft(k) != 0) reach = max(reach, ws[k].range)
    var any = false
    for (gi in st.groups.indices) if (atkCandidate(g, gi, time, others, guns)) { any = true; break }
    var found = false
    val byAgent = g.indexByAgent ?: IntArray(agents.size) { g.index[agents[it].id] ?: -1 }.also { g.indexByAgent = it }
    if (any) for (t in agents) {
        if (t.owner == a.owner || t.owner !in 0..1 || !alive(t) || t.hidden) continue
        val ti = byAgent[t.index]
        if (ti < 0) continue
        if (t.stepper == null || t.def == null) continue
        val d = dist(a, t)
        if (d - a.ship.collisionRadius - t.ship.collisionRadius > reach) continue
        atkTargetShip(g, a, t, d, i)
        if (atkGroups(g, a, ti, time, others, guns, found)) found = true
    }
    if (any && !found) for (fi in fighterList.indices) {
        val f = fighterList[fi]
        if (f.dead || f.ship.owner == a.owner || f.ship.owner !in 0..1 || f.hidden) continue
        val byF = g.indexByFighterShip ?: IntArray(fighterList.size) { g.index[fighterList[it].ship.id] ?: -1 }.also { g.indexByFighterShip = it }
        val ti = byF[fi]
        if (ti < 0) continue
        val d = length(f.body.x - a.body.x, f.body.y - a.body.y)
        if (d - a.ship.collisionRadius - f.ship.collisionRadius > reach) continue
        atkTargetFighter(g, a, fi, d, i)
        if (atkGroups(g, a, ti, time, others, guns, found)) found = true
    }
    if (!found) { st.nextEval = time + 1f; st.selected = atkNullPick(g); return }
    atkStart(g, a, time)
}

/** Evaluates [g]'s candidate groups against the target in [AttackState.tgt]; true when one beat the best so far. */
private fun VanillaSim.atkGroups(g: Gun, a: Agent, ti: Int, time: Float, others: Boolean, guns: Boolean, found0: Boolean): Boolean {
    val st = g.atk
    var found = found0; var beat = false
    for (gi in st.groups.indices) {
        if (!atkCandidate(g, gi, time, others, guns)) continue
        if (!atkEval(g, a, gi, ti, time)) continue
        val c = st.cur; val b = st.best
        if (!found || c.score > b.score || (c.score == b.score && (c.d - b.d).toInt() < 0)) {
            st.cur = b; st.best = c; found = true; beat = true
        }
    }
    return beat
}

private fun atkCandidate(g: Gun, gi: Int, time: Float, others: Boolean, guns: Boolean): Boolean {
    val st = g.atk
    if (time < st.lock[gi] || !atkGroupOn(g, gi)) return false
    return if (st.gflags[gi] and AttackState.G_FLUX != 0) guns else others
}

/** Starts the plan in [AttackState.best]: FIRE until 3 s + its aim time (AAM.java:654-660). */
private fun VanillaSim.atkStart(g: Gun, a: Agent, time: Float) {
    val st = g.atk; val b = st.best
    val ws = g.shooter.weapons
    st.group = b.group; st.ti = b.ti; g.planAgent = b.agent; st.fighter = b.fighter
    st.selected = b.group
    st.dur = b.dur; st.maxShots = b.maxShots; st.aim = b.aim; st.aimed = 0f; st.elapsed = 0f
    st.until = time + 3f + b.aim
    st.strike = b.strike; st.ff = b.ff; st.noAim = b.noAim; st.alt = b.alt; st.speed = b.speed; st.minRange = b.minRange
    st.flux = st.gflags[b.group] and AttackState.G_FLUX != 0
    st.burst = 0f
    for (k in st.groups[b.group]) if (!ws[k].hint(WeaponHint.NO_MANUAL_FIRE)) st.burst = max(st.burst, burstTime(ws[k]))
    st.ammo0 = atkAmmo(g, b.group)
    java.util.Arrays.fill(st.aimArr, -1)
    for (k in st.groups[b.group]) st.aimArr[k] = b.ti
    g.volley.aimAt = st.aimArr; g.volley.aimPending = true
    if (SimDebug.ship?.let { a.id.startsWith(it) } == true) SimDebug.out(
        "    atk t+%.2f %s plan group %d at %s: score %.1f dur %.2f maxShots %.0f aim %.2f".format(time, a.id.take(8),
            b.group, g.targets[b.ti].target.shipId.take(8), b.score, b.dur, b.maxShots, b.aim))
}

/**
 * The target-level inputs of SELECT's evaluations of ship [t] (AAM.java:765-806, 907-919): its state, shield
 * coverage, its armor ([armorToward]: the mean of its front and the side facing us) and the in-flight heavy missiles;
 * then [atkTargetCommon].
 */
private fun VanillaSim.atkTargetShip(g: Gun, a: Agent, t: Agent, d: Float, i: Int) {
    val tg = g.atk.tgt
    val st = t.stepper!!; val tdef = t.def!!
    tg.agent = t.index; tg.fighter = -1
    tg.seed = rollHash(a, t, 0, i)
    tg.x = t.body.x; tg.y = t.body.y; tg.vx = t.body.vx; tg.vy = t.body.vy; tg.facingDeg = t.body.facing
    tg.r = t.ship.collisionRadius; tg.d = d
    tg.ord = t.ord(); tg.hullClass = t.ship.hullClass; tg.isFighter = false; tg.module = t.ship.isModule
    tg.phased = t.phased; tg.venting = t.venting()
    tg.hp = st.hull; tg.maxHp = tdef.maxHull; tg.rating = tdef.armor?.rating ?: 0f
    tg.diss = tdef.dissipation; tg.fluxPerDamage = tdef.fluxPerDamage; tg.shieldTaken = tdef.shieldDamageTakenMult
    tg.shieldArc = tdef.shieldArc; tg.shieldUp = st.shieldUp
    tg.shielded = tdef.shield != ShieldKind.NONE; tg.omni = tdef.shield == ShieldKind.OMNI
    tg.frontShield = tdef.shield == ShieldKind.FRONT
    tg.phaseShip = t.ship.isPhaseShip; tg.noDefences = !tg.shielded && !tg.phaseShip
    tg.flux = t.flux(); tg.hard = t.hard(); tg.fluxAvail = st.maxFlux - st.flux
    tg.down = t.down(); tg.defenceless = if (t.venting()) t.ventLeft() else t.overloadLeft()
    val bearing = angleOf(tg.x - a.body.x, tg.y - a.body.y)
    val armor = tdef.armor; val cells = st.armorCells
    tg.armorFace = if (armor == null || cells == null) tg.rating else
        (armorArc(armor, cells, 0f, 90f, t) + armorArc(armor, cells, bearing + 180f - tg.facingDeg, 90f, t)) / 2f
    tg.heavy = missileHeavyAt(t, 3500f)
    val on = tg.shielded && st.shieldUp
    val face = if (tg.omni && !t.omniNow.isNaN()) t.omniNow else t.body.facing + tdef.shieldOffset
    tg.facing = on && inArc(face, max(30f, tdef.shieldArc), tg.x, tg.y, a.body.x, a.body.y)
    tg.front = on && abs(shortestRotation(t.body.facing, face)) <= 60f
    tg.near = on && inArc(face, tdef.shieldArc + 130f, tg.x, tg.y, a.body.x, a.body.y)
    atkTargetCommon(g, a, t.ship.cruiseSpeed, i)
}

/** The target-level inputs for fighter [fi] of [VanillaSim.fighterList]: no shield, flux or armor; [atkTargetCommon]. */
private fun VanillaSim.atkTargetFighter(g: Gun, a: Agent, fi: Int, d: Float, i: Int) {
    val tg = g.atk.tgt
    val f = fighterList[fi]
    tg.agent = -1; tg.fighter = fi
    tg.seed = (hash(a.id) * 1_000_003L + f.ship.id.hashCode()) * 31L + i
    tg.x = f.body.x; tg.y = f.body.y; tg.vx = f.body.vx; tg.vy = f.body.vy; tg.facingDeg = f.body.facing
    tg.r = f.ship.collisionRadius; tg.d = d
    tg.ord = 1; tg.hullClass = HullClass.FIGHTER; tg.isFighter = true; tg.module = false
    tg.phased = false; tg.venting = false
    tg.hp = f.hp; tg.maxHp = f.maxHp; tg.rating = 0f; tg.armorFace = 0f
    tg.diss = 0f; tg.fluxPerDamage = 1f; tg.shieldTaken = 1f; tg.shieldArc = 0f; tg.shieldUp = false
    tg.shielded = false; tg.omni = false; tg.frontShield = false; tg.phaseShip = false; tg.noDefences = true
    tg.flux = 0f; tg.hard = 0f; tg.fluxAvail = 0f; tg.down = false; tg.defenceless = 0f; tg.heavy = 0
    tg.facing = false; tg.front = false; tg.near = false
    atkTargetCommon(g, a, f.ship.cruiseSpeed, i)
}

/**
 * The target inputs common to ships and fighters (AAM.java:765-806, 915, 978-998): we're in its front 120 degrees,
 * closing and crossing speed, the shooter's panic (its armor toward the target from [armorToward]; never against a
 * fighter except missile_reload / ALWAYS_PANIC; the ammo-reload system roll with the snapshot's charges), and near /
 * very near with the closing roll.
 */
private fun VanillaSim.atkTargetCommon(g: Gun, a: Agent, tCruise: Float, i: Int) {
    val tg = g.atk.tgt
    val dx = tg.x - a.body.x; val dy = tg.y - a.body.y
    val dl = max(1e-3f, length(dx, dy))
    tg.bearing = angleOf(dx, dy)
    tg.inFront = inArc(tg.facingDeg, 120f, tg.x, tg.y, a.body.x, a.body.y)
    // closing speed (OO0O.java:1054): the distance now less the distance a second on
    val rvx = tg.vx - a.body.vx; val rvy = tg.vy - a.body.vy
    tg.closing = dl - length(dx + rvx, dy + rvy)
    tg.speed = length(tg.vx, tg.vy)
    val rl = length(rvx, rvy)
    val dot = if (rl < 1e-3f) 0f else (dx * rvx + dy * rvy) / (dl * rl)
    tg.crossing = (1f - abs(dot)) * tg.speed
    val aSt = a.stepper; val aDef = a.def
    val hull = aSt?.hull ?: 1f; val maxHull = max(1f, aDef?.maxHull ?: 1f)
    val rating = aDef?.armor?.rating ?: 0f
    val armor = aDef?.armor; val cells = aSt?.armorCells
    val armorLow = rating > 0f && armor != null && cells != null &&
        armorArc(armor, cells, tg.bearing - a.body.facing, 90f, a) <= rating * 0.6f
    // var42 reads the phase slot (getPhaseCloak), the 3/4-hull rule the hull spec (isPhaseShip): a Vanguard's damper
    // slot counts as a defence but doesn't make it a phase ship
    val defended = (aDef?.shield ?: ShieldKind.NONE) != ShieldKind.NONE || a.ship.isPhaseShip
    var panic = missilePanic(hull, maxHull, defended, specPhase(a.ship.isPhaseShip, a.ship.reallyPhaseShip), armorLow) && !tg.isFighter
    val sys = a.ship.system
    if (!panic && !tg.isFighter && sys != null && sys.aiType == "AMMO_RELOAD" &&
        (sys.charges == Int.MAX_VALUE || sys.charges > 3 || (sys.charges > 1 && sys.regen > 0f))) {
        val cap = max(1f, aSt?.maxFlux ?: 1f)
        if (a.flux() + sys.fluxPerUse / cap + 0.75f * roll01(tg.seed, 1) < 0.75f) panic = true
    }
    tg.panic = panic || a.ship.missilePanic
    val faster = a.ship.cruiseSpeed > tCruise
    val edge = (tg.d - a.ship.collisionRadius - tg.r) * (if (faster) 0.7f else 1f)
    val gs = g.atk
    if (gs.hasGun) { tg.near61 = edge < gs.gunRange * 0.8f; tg.near62 = edge < gs.gunRange * 0.5f }
    else { tg.near61 = edge < gs.primaryRange * 0.7f; tg.near62 = edge < gs.primaryRange * 0.4f }
    tg.slow64 = (if (faster) tg.closing + 10f else tg.closing - 10f) < roll01(tg.seed, 2) * 30f
}

/**
 * Vanilla's armor evaluator (A.java:89-158, RC7) on a live grid, the one implementation every module reads (the attack
 * module, the threat evaluator's and the phase / shield AIs' scans: [armorToward]): [info]'s [cells] binned by bearing
 * from the ship's centre into 18 sectors of 20 degrees, each its cells' mean fraction of a cell's full armor (rating /
 * 15) x the rating (no cells: the rating); the mean of the sectors over [arc] from ship-local [local] - arc / 2.
 * Vanilla refreshes its sectors every 0.2-0.4 s; this reads them live.
 */
internal fun VanillaSim.armorArc(info: ArmorInfo, cells: FloatArray, local: Float, arc: Float, owner: Agent? = null): Float {
    val sec = armorSectorsOf(info)
    val sum: FloatArray; val n: IntArray
    // (perf) the owner's live grid: its sector sums are kept until a hit changes the grid (its version)
    val grid = owner?.stepper?.armorGrid
    if (owner != null && grid != null && grid.cells === cells && grid.info === info) {
        sum = owner.armorSum; n = owner.armorSumN
        if (owner.armorSumGrid !== grid || owner.armorSumVer != grid.version) {
            armorSums(info, cells, sec, sum, n)
            owner.armorSumGrid = grid; owner.armorSumVer = grid.version
        }
    } else { sum = armorSectorSum; n = armorSectorN; armorSums(info, cells, sec, sum, n) }
    val steps = (arc / 20f).toInt()
    var total = 0f
    for (s in 0..steps) {
        val b = min(17, (normalizeAngle(local - arc / 2f + s * 20f) / 20f).toInt())
        total += if (n[b] <= 0) info.rating else sum[b] / n[b] * info.rating
    }
    return total / (steps + 1f)
}

/** Each cell's 20 deg sector of the hull (cached once on [ArmorInfo] across sims). */
private fun VanillaSim.armorSectorsOf(info: ArmorInfo): IntArray {
    info.sectorsCache?.let { return it }
    val out = IntArray(info.width * info.height) { c ->
        val ci = c / info.height; val cj = c % info.height
        val x = info.originX + (ci + 0.5f) * info.axisIX + (cj + 0.5f) * info.axisJX
        val y = info.originY + (ci + 0.5f) * info.axisIY + (cj + 0.5f) * info.axisJY
        min(17, (normalizeAngle(angleOf(x, y)) / 20f).toInt())
    }
    info.sectorsCache = out
    return out
}

/** [armorArc]'s per-sector sums of [cells] (as fractions of a full cell) and counts into [sum] and [n]. */
private fun armorSums(info: ArmorInfo, cells: FloatArray, sec: IntArray, sum: FloatArray, n: IntArray) {
    java.util.Arrays.fill(sum, 0f); java.util.Arrays.fill(n, 0)
    val full = max(1e-3f, info.rating / 15f)
    for (c in sec.indices) { sum[sec[c]] += cells[c] / full; n[sec[c]]++ }
}

/**
 * Evaluates group [gi] against the target in [AttackState.tgt] (AAM.java:727-1710) into [AttackState.cur]; false:
 * no plan. The group pass and the volley's duration (AAM.java:814-972), each weapon ([atkWeapon]), then alternating
 * groups, the flux to fire, the aim-time penalty and the flux-efficiency vote.
 */
private fun VanillaSim.atkEval(g: Gun, a: Agent, gi: Int, ti: Int, time: Float): Boolean {
    val st = g.atk; val e = st.cur; val tg = st.tgt
    val ws = g.shooter.weapons; val ks = st.groups[gi]; val fl = st.gflags[gi]
    e.reset(gi, tg, ti)
    e.noAim = fl and AttackState.G_NO_AIM != 0
    e.ff = fl and AttackState.G_FF != 0
    var small = true; var shots = Float.MAX_VALUE; var minRof = 1000f
    var worth = false; var kin = false; var kinLow = false
    for (k in ks) {
        val w = ws[k]
        if (w.hint(WeaponHint.NO_MANUAL_FIRE)) continue
        val ammo = g.volley.ammoLeft(k)
        small = small && w.missile != null && ammo in 0..20
        shots = min(shots, tg.hp / max(w.damage, 1f))
        minRof = min(minRof, rof(w))
        if (w.missile != null) {
            worth = worth || tg.hp < w.damage * 30f || tg.hp < tg.maxHp * 0.5f ||
                w.damage * inputs.rules.armorMult[w.kind.ordinal] > tg.rating * 0.5f || tg.noDefences
            if (w.kind == DamageKind.KINETIC) { kin = true; if (tg.fluxAvail * 4f < w.damage) kinLow = true }
        }
    }
    shots = max(1f, ceil(shots))
    if (!tg.near && tg.shielded) worth = true
    val same = fl and AttackState.G_SAME != 0
    val heat = fl and AttackState.G_HEAT != 0
    if (!tg.panic && small) {
        if ((heat || worth) && same) {
            var s = volleyLessInFlight(shots.toInt(), tg.heavy, tg.defenceless,
                tg.hullClass == HullClass.FRIGATE && tg.noDefences).toFloat()
            if (worth && !heat && s > 0f) {
                e.dur = s / minRof / ks.size + 0.01f
                if (fl and AttackState.G_ALT != 0) e.dur = min(e.dur, 1f)
                if (s <= 1f) e.dur = 0.01f
            } else e.dur = if (s > 0f) 0.01f else 0f
            if (s < 0f) s = 0f
            e.maxShots = s
        } else if (kinLow && same) e.dur = if (tg.isFighter || tg.flux < 0.25f) 0.01f else 0.5f
        else if (kin && same) e.dur = if (tg.isFighter || tg.flux < 0.25f) 0.01f else 1f
    }
    e.dur0 = e.dur
    for (j in ks.indices) {
        val k = ks[j]
        if (g.volley.ammoLeft(k) == 0) continue
        e.hasAmmo = true
        val w = ws[k]
        if (g.volley.isDisabled(k, time) || w.hint(WeaponHint.NO_MANUAL_FIRE) || g.volley.cooldownLeft(k) > 3f) continue
        atkWeapon(g, a, k, j, fl)
    }
    return atkFinish(g, a, gi, time)
}

/** AAM.java:1636-1708: alternating groups, the empty-group lockout, the flux to fire, the aim-time penalty, the vote. */
private fun VanillaSim.atkFinish(g: Gun, a: Agent, gi: Int, time: Float): Boolean {
    val st = g.atk; val e = st.cur
    val ws = g.shooter.weapons; val ks = st.groups[gi]; val fl = st.gflags[gi]
    val alt = fl and AttackState.G_ALT != 0
    if (alt && e.alt >= 0 && fl and AttackState.G_SAME == 0) {
        val w = ws[ks[e.alt]]
        e.noAim = e.altNoAim
        e.fluxCost = w.fluxCost
        if (w.hint(WeaponHint.HEATSEEKER) && !st.tgt.panic) e.dur = 0.01f
        e.ff = w.friendlyFire
        if (e.altOnce) e.dur = 0.01f
        e.score = e.altBest
    } else {
        if (alt && e.alt >= 0) e.fluxCost = ws[ks[e.alt]].fluxCost
        e.alt = -1
        if (e.once) e.dur = 0.01f
    }
    if (!e.hasAmmo && time >= st.lock[gi]) st.lock[gi] = time + 3f + 3f * roll01(st.tgt.seed, 40 + gi)
    if (e.score <= 0f || e.dur <= 0f) return false
    val maxFlux = a.stepper?.maxFlux ?: return false
    var margin = 200f
    if (e.fluxCost + margin > maxFlux && e.fluxCost <= maxFlux) margin = (maxFlux - e.fluxCost) / 2f
    val avail = a.fluxAvailable()
    if (e.fluxCost > 0f && (e.fluxCost + margin > avail || (e.fluxCost + margin > maxFlux && e.fluxCost > avail))) return false
    if (e.count == 0) return false
    e.speed = if (e.nInf < e.count) e.speedSum / (e.count - e.nInf) else Float.MAX_VALUE
    e.score -= e.aim * 2f
    if (!atkFluxOk(g, a, if (e.agent >= 0) agents[e.agent] else null, gi, time)) return false
    return e.score > 0f
}

/**
 * One weapon of an evaluation (AAM.java:1000-1631): its reach (mount distance, arc + the target's angular size,
 * range + 0.75 x its radius; GUIDED_POOR side mounts 0.9 x range, fired like DO_NOT_AIM), its weight (size, +7
 * IMPORTANT, x2 hardpoint, +1 ballistic, +2 missile, x0.2 against a fighter) by type against the shield facing us, the
 * holds and rules ([atkHold], [atkRules]), its aim time, and an alternating group's best weapon. The missile's
 * speed carries the ship's missile speed bonus (:1170-1176).
 */
private fun VanillaSim.atkWeapon(g: Gun, a: Agent, k: Int, j: Int, fl: Int) {
    val st = g.atk; val e = st.cur; val tg = st.tgt
    val w = g.shooter.weapons[k]
    if (w.strike) e.strike = true
    val ammo = g.volley.ammoLeft(k)
    e.uses = ammo >= 0; e.ammo = if (ammo >= 0) ammo else Int.MAX_VALUE
    val burst = max(1, w.burstSize).toFloat()
    e.conserveAt = if (!e.uses) 0f else burst * when {
        w.hint(WeaponHint.CONSERVE_1) -> 1f; w.hint(WeaponHint.CONSERVE_2) -> 2f; w.hint(WeaponHint.CONSERVE_3) -> 3f
        w.hint(WeaponHint.CONSERVE_4) -> 4f; w.hint(WeaponHint.CONSERVE_5) -> 5f; w.hint(WeaponHint.CONSERVE_ALL) -> 10000f
        else -> 9f
    }
    val fromShip = w.hint(WeaponHint.RANGE_FROM_SHIP)
    val cf = cos(Math.toRadians(a.body.facing.toDouble())).toFloat(); val sf = sin(Math.toRadians(a.body.facing.toDouble())).toFloat()
    val mx = if (fromShip) a.body.x else a.body.x + w.mountX * cf - w.mountY * sf
    val my = if (fromShip) a.body.y else a.body.y + w.mountX * sf + w.mountY * cf
    var d71 = length(tg.x - mx, tg.y - my)
    if (fromShip) d71 -= a.ship.collisionRadius
    e.dist = d71
    val poor = AttackState.poorSide(w)
    val alt = fl and AttackState.G_ALT != 0
    val allNoAim = fl and AttackState.G_NO_AIM != 0
    e.noAimLike = (w.hint(WeaponHint.DO_NOT_AIM) || poor) && (alt || allNoAim)
    var rangeK = 1f
    if (poor && d71 > tg.r + a.ship.collisionRadius + 400f) { e.noAimLike = alt || allNoAim; rangeK = 0.9f }
    var margin = (2f * tg.r / (2f * Math.PI.toFloat() * max(1f, d71)) * 360f).coerceIn(0f, 180f)
    if (w.arc <= 10f) margin *= 0.5f
    if (!(e.noAimLike || inArc(a.body.facing + w.slotAngle, w.arc + margin, mx, my, tg.x, tg.y))) return
    if (d71 > w.range * rangeK + tg.r * 0.75f) return
    e.count++
    var wt = when (w.size) { 1 -> 1f; 2 -> 3f; 3 -> 7f; else -> sizeWeight(w) }
    if (w.hint(WeaponHint.IMPORTANT)) wt += 7f
    if (w.hardpoint) wt *= 2f
    if (w.weaponClass == WeaponClass.BALLISTIC) wt += 1f
    if (w.missile != null) wt += 2f
    if (tg.isFighter) wt *= 0.2f
    wt *= when (w.kind) {
        DamageKind.HIGH_EXPLOSIVE -> if (tg.facing) 0.5f else 2f
        DamageKind.KINETIC -> if (tg.facing) 2f else 1f
        DamageKind.FRAGMENTATION -> if (tg.facing) 0.25f else 1f
        else -> 1f
    }
    e.wt = wt
    e.score += wt
    if (tg.phased && tg.flux < 0.97f) e.score -= wt * 2f
    if (e.uses && w.ammoPerSecond * 100f >= w.maxAmmo && e.ammo <= w.maxAmmo * 0.1f && e.ammo < 5) e.score -= wt
    val info = w.missile
    e.travel = 0f; e.dissGain = 0f
    if (info != null) {
        e.travel = (d71 - tg.r) / max(1f, g.shooter.missileSpeed.apply(info.maxSpeed) + tg.closing)
        if (!tg.down) e.dissGain = tg.diss * e.travel * 0.5f
    }
    e.overkill = info != null && tg.hp * 2f < w.damage
    e.excess = 0f
    if (w.hint(WeaponHint.CONSERVE_FOR_ANTI_ARMOR)) {
        e.excess = tg.armorFace - when (a.ship.hullClass) {
            HullClass.FIGHTER -> 0f; HullClass.FRIGATE -> 75f; HullClass.DESTROYER -> 150f; HullClass.CRUISER -> 200f
            HullClass.CAPITAL -> 300f; else -> 100f
        }
        if (!e.overkill) e.overkill = info != null && w.damage * min(3, e.ammo) >= e.excess
    }
    val seed = tg.seed + 977L * (k + 1)
    atkHold(g, a, k, seed)
    atkRules(g, a, k, seed)
    // aim time (var8): the turret's turn to the target from where it points now, + a long cooldown
    var off = 0f
    if (!allNoAim) {
        val bearing = angleOf(tg.x - mx, tg.y - my)
        off = max(0f, abs(shortestRotation(a.body.facing + atkAngle(g, a, k), bearing)) - margin)
    }
    // the turret's current rate (WeaponAPI.getTurnRate: the idle 5x while not cycling, TurretRate)
    val rate = TurretRate.now(w.turnRate, w.idleTurnRate, g.volley.cycling(k))
    var aim = if (rate > 0f) off / rate else if (off > 0f) 3f else 0f
    val cd = g.volley.cooldownLeft(k)
    if (cd > 2f) aim += cd
    if (aim > e.aim) e.aim = aim
    e.fluxCost += w.fluxCost
    if (w.speed > 100000f) e.nInf++ else e.speedSum += w.speed
    if (w.range * rangeK < e.minRange) e.minRange = w.range * rangeK
    if (alt) {
        val gain = e.score - e.altSum
        e.altSum = e.score
        if (gain > e.altBest) { e.altBest = gain; e.altOnce = e.once1; e.alt = j; e.altNoAim = e.noAimLike }
    }
}

/**
 * Weapon [k]'s current aim, ship-local: the sim's turret tracks its autofire target within its arc (no target yet:
 * its slot's centre). An approximation of vanilla's getCurrAngle for the aim time.
 */
private fun VanillaSim.atkAngle(g: Gun, a: Agent, k: Int): Float {
    val w = g.shooter.weapons[k]
    val tk = g.volley.targetOf(k)
    val ag = if (tk >= 0) g.targetAgent?.getOrNull(tk) ?: -1 else -1
    if (ag < 0) return w.slotAngle
    val o = agents[ag]
    val local = shortestRotation(a.body.facing, angleOf(o.body.x - a.body.x, o.body.y - a.body.y))
    return w.slotAngle + shortestRotation(w.slotAngle, local).coerceIn(-w.arc / 2f, w.arc / 2f)
}

/**
 * The hold (var147, AAM.java:1219-1341): (a) the shield can soak 1.25 x the group's shot (the evaluated weapon's type),
 * counting what it dissipates while the missiles fly; (b) no shield or cloak: 80 %; (c) CONSERVE_FOR_ANTI_ARMOR:
 * 0.9 - (armor excess / rating)^2, and -2 x weight; (d) a bare frigate; (e) a phase ship under 0.9 flux; (f) overloaded
 * or venting: only when it lands in time (and a volley that would land late is shortened); (g) heatseekers fire at
 * exposed targets 67 % of the time; STRIKE isn't held against high flux or a shield not facing us.
 */
private fun VanillaSim.atkHold(g: Gun, a: Agent, k: Int, seed: Long) {
    val st = g.atk; val e = st.cur; val tg = st.tgt
    val ws = g.shooter.weapons; val w = ws[k]
    val missile = w.missile != null
    val dnc = w.hint(WeaponHint.DO_NOT_CONSERVE)
    val antiArmor = w.hint(WeaponHint.CONSERVE_FOR_ANTI_ARMOR)
    val nonKin = w.kind != DamageKind.KINETIC
    val limited = missile && e.ammo <= e.conserveAt && !dnc && e.uses
    var shieldDmg = 0f
    val sm = inputs.rules.shieldMult[w.kind.ordinal]
    for (q in st.groups[e.group]) if (g.volley.ammoLeft(q) != 0) shieldDmg += ws[q].damage * sm
    var hold = limited && nonKin && tg.shielded &&
        (tg.fluxAvail + e.dissGain) / max(0.01f, tg.fluxPerDamage) > shieldDmg * 1.25f &&
        (tg.near || tg.inFront || (e.dist > 400f + tg.r && (tg.omni || e.dist > 500f + tg.r)))
    if (tg.noDefences && !tg.down) {
        val p = if (antiArmor || dnc) 0f else 0.8f
        if (roll01(seed, 3) < p) hold = true
    }
    if (antiArmor && !tg.isFighter) {
        val x = (e.excess / max(tg.rating, 1f)).coerceIn(0f, 1f)
        if (roll01(seed, 4) < 0.9f - x * x) { hold = true; e.score -= e.wt * 2f }
    }
    val bare = 0.05f + a.flux() * 0.15f + (if (tg.module) 0.25f else 0f)
    if (limited && !antiArmor && nonKin && tg.ord <= 2 && tg.noDefences && roll01(seed, 5) > bare) hold = true
    if (tg.phaseShip && tg.flux < 0.9f && limited) hold = true
    if (tg.down && missile) {
        val left = max(1f, tg.defenceless)
        if (e.travel > left - 1f) hold = true
        else {
            if (e.travel > left - 2.5f) e.dur = e.dur0 * 0.25f + roll01(seed, 6) * 0.75f
            hold = false
        }
    }
    if (w.hint(WeaponHint.HEATSEEKER)) {
        // exposed: no shield, venting over 4 s, an omni shield turned to its front, or a front shield under 270
        // degrees or not unfolded (vanilla's activeArc < 45)
        val exposed = !tg.shielded || (tg.venting && tg.defenceless > 4f) || (tg.omni && tg.front) ||
            (tg.frontShield && (tg.shieldArc < 270f || !tg.shieldUp))
        hold = !(roll01(seed, 7) > 0.33f && exposed)
    }
    if (missile && (tg.flux > 0.5f || !tg.facing) && w.strike) hold = false
    e.hold = hold
}

/**
 * The rules after the hold (AAM.java:1347-1578): big target (var100), use it (var101), the STRIKE lateral limit and
 * minimum distance, the frigate reserve and its opportunity, the kinetic hold, USE_LESS_VS_SHIELDS, one shot
 * (STRIKE fire-once, phase targets), the hold / inefficiency / STRIKE score branch, the high-flux bonus and the
 * kinetic shield bonus. Fighter targets: only ANTI_FTR weapons make them big or pass the fire branch.
 */
private fun VanillaSim.atkRules(g: Gun, a: Agent, k: Int, seed: Long) {
    val st = g.atk; val e = st.cur; val tg = st.tgt
    val w = g.shooter.weapons[k]
    val missile = w.missile != null
    val dnc = w.hint(WeaponHint.DO_NOT_CONSERVE)
    val antiFtr = w.hint(WeaponHint.ANTI_FTR)
    val kinetic = w.kind == DamageKind.KINETIC
    val frigate = tg.hullClass == HullClass.FRIGATE
    val limited = missile && e.ammo <= e.conserveAt && !dnc && e.uses
    val wt = e.wt
    var big = tg.ord >= 3 || tg.panic || tg.module || (w.vsFrigates && frigate) || (antiFtr && tg.isFighter)
    val hullLevel = (a.stepper?.hull ?: 1f) / max(1f, a.def?.maxHull ?: 1f)
    val defended = useItDefended((a.def?.shield ?: ShieldKind.NONE) != ShieldKind.NONE, a.ship.isPhaseShip, a.ship.reallyPhaseShip)
    val useIt = (e.uses && w.maxAmmo > 0 && useMissilesUp(tg.panic, e.ammo, w.maxAmmo, hullLevel, a.hard(), defended,
        roll01(seed, 8))) || tg.panic
    if (frigate) {
        val hp = a.stepper?.hull ?: 1f
        val bar = max((a.def?.maxHull ?: 1f) * 0.75f, 1000f)
        if (hp < bar) {
            big = big || roll01(seed, 9) < 1f - hp / bar
            big = big || roll01(seed, 10) < 0.05f + a.flux() * 0.15f
        }
        val cr = a.ship.cr
        if (cr in 0f..0.2f) big = big || roll01(seed, 11) < 0.05f + (0.2f - cr)
    }
    var lat = if (w.vsFrigates) 100f else 10f + when (tg.hullClass) { HullClass.CRUISER -> 30f; HullClass.CAPITAL -> 20f; else -> 0f }
    if (missile) lat = max(tg.r * 0.5f - tg.crossing * e.travel, lat)
    var minD = 125f
    if (w.hint(WeaponHint.GUIDED_POOR) || e.noAimLike) { lat = 10000f; minD = 10000f }
    if (tg.module) { lat = 100f; minD = 100f }
    var reserve = frigate && missile && e.ammo <= 10 && w.ammoPerSecond <= 0f && !dnc && !e.noAimLike && !tg.module
    var hold = e.hold
    if (useIt) { hold = false; reserve = false }
    var kinHold = kinetic && !useIt && limited && (!tg.near61 || (tg.slow64 && !tg.near62) || !tg.near)
    if (a.ord() < tg.ord && (roll01(seed, 12) < 0.1f + a.flux() * 0.9f || a.flux() - 0.15f > tg.flux)) kinHold = true
    if (dnc || !e.uses) kinHold = false
    var once = false
    if (!kinHold && reserve && roll01(seed, 13) > 0.5f && tg.speed < 150f && tg.crossing < minD &&
        (big || !w.strike) && ((tg.near61 && !tg.slow64) || tg.near62)) {
        reserve = false; e.once = true; once = true; e.score += wt
    }
    if (w.lessVsShields && !tg.facing && (big || !w.strike)) {
        e.score += wt * 2f
        if (tg.defenceless > 1f) e.score += wt
    }
    if (w.strike && big && missile && strikeOneShot(e.ammo, !dnc, false, tg.defenceless, e.travel)) { e.once = true; once = true }
    if (limited && !hold && tg.phaseShip && tg.hard < 0.9f) e.once = true
    if (useIt) { e.once = false; once = false }
    if (e.noAimLike) lat = 10000f
    var inefficient = false
    if (useIt || !missile || (e.once && frigate && !reserve && !hold) ||
        (!hold && (tg.crossing <= 50f || e.noAimLike) && (!tg.isFighter || antiFtr))) {
        if (!w.hint(WeaponHint.FIRE_WHEN_INEFFICIENT) && tg.facing &&
            tg.fluxPerDamage * tg.shieldTaken * inputs.rules.shieldMult[w.kind.ordinal] < 0.5f * fluxPerDam(w) &&
            tg.flux - 0.2f < a.flux() && a.flux() > 0.4f && a.hard() + 0.1f < a.flux()) {
            inefficient = true; e.score -= wt * 2f
        } else if (reserve) e.score -= wt * 2f
        else if (!w.strike || (big && tg.crossing <= lat && e.dist >= 125f + tg.r * 0.5f)) {
            if (w.strike) e.score += wt + 4f
            else if (e.overkill && roll01(seed, 14) < 0.93f) e.score -= wt
        } else e.score -= wt * 2f
    } else e.score -= wt * 2f
    if (missile && (big || !w.strike) && !kinetic && !w.hint(WeaponHint.HEATSEEKER) && (!tg.isFighter || antiFtr) &&
        tg.shielded && (tg.flux > 0.75f || (tg.down && tg.defenceless > e.travel + 1f)) && ((tg.near61 && !tg.slow64) || tg.near62)) {
        e.score += wt * 2f
        if (w.hint(WeaponHint.CONSERVE_FOR_ANTI_ARMOR)) e.score += wt * 4f
    }
    if (kinetic && tg.facing && (big || !w.strike) && !tg.isFighter && missile && !antiFtr &&
        ((frigate && !reserve) || !kinHold)) {
        if (!inefficient) e.score += wt * 2f
    } else if (kinetic && !useIt && limited) e.score -= wt
    e.once1 = once
}

/**
 * Vanilla's flux-efficiency vote on a plan (AAM.java:2190-2318): passes for a shieldless or station-module shooter,
 * a target that is a fighter ([t] null) or overloaded or venting, or a shield not covering us; else fails when the
 * free flux less the group's shot (energy-using weapons; an alternating group one of them) is under 3 % of the max,
 * and otherwise each weapon votes by size (S 1, M 3, L 7): against when the target's shield takes its damage at less
 * flux than the weapon spends (scaled by own flux: 0.75 + flux + soft - free - the target's fill + personality; no
 * soft flux: 1 - 10 x free; USE_LESS_VS_SHIELDS off a full magazine always against; FIRE_WHEN_INEFFICIENT always for).
 */
internal fun VanillaSim.atkFluxOk(g: Gun, a: Agent, t: Agent?, gi: Int, time: Float): Boolean {
    val st = a.stepper ?: return true
    val def = a.def ?: return true
    if (a.ship.isModule || def.shield == ShieldKind.NONE) return true
    if (t == null) return true
    val tst = t.stepper ?: return true
    val tdef = t.def ?: return true
    if (t.down()) return true
    if (tdef.shield == ShieldKind.NONE || !tst.shieldUp) return true
    val face = if (tdef.shield == ShieldKind.OMNI && !t.omniNow.isNaN()) t.omniNow else t.body.facing + tdef.shieldOffset
    // the shield's ACTIVE arc (AAM.java:2210, RC7): one still unfolding covers less; the sim took the full arc, so it
    // aborted plans on a shield just raised that vanilla fired through (capture12 decision log: votes "notFacing")
    if (!inArc(face, tst.activeArc, t.body.x, t.body.y, a.body.x, a.body.y)) return true
    val ws = g.shooter.weapons; val ks = g.atk.groups[gi]
    val maxF = max(1f, st.maxFlux)
    val level = st.flux / maxF
    var shot = 0f; var n = 0
    for (k in ks) {
        val w = ws[k]
        if (g.volley.isDisabled(k, time) || g.volley.ammoLeft(k) == 0 || w.fluxCost <= 0f || w.hint(WeaponHint.NO_MANUAL_FIRE)) continue
        shot += w.fluxCost; n++
    }
    shot /= maxF
    if (g.atk.gflags[gi] and AttackState.G_ALT != 0 && n > 0) shot /= n
    val free = 1f - level - shot
    if (free < 0.03f) return false
    val pers = when (a.personality) { "reckless" -> -0.2f; "aggressive" -> -0.1f; "cautious" -> 0.1f; "timid" -> 0.2f; else -> 0f }
    val soft = max(0f, level - st.hardFlux / maxF)
    val fill = max(0f, 1f - (tst.maxFlux - tst.flux) / maxF)
    val f = if (soft <= 0f) max(0f, 1f - 10f * free) else 0.75f + level + (soft - free) - fill + pers
    var vote = 0f
    for (k in ks) {
        val w = ws[k]
        val ammo = g.volley.ammoLeft(k)
        if (g.volley.isDisabled(k, time) || ammo == 0 || w.hint(WeaponHint.NO_MANUAL_FIRE)) continue
        val sw = when (w.size) { 1 -> 1f; 2 -> 3f; 3 -> 7f; else -> sizeWeight(w) }
        val eff = tdef.fluxPerDamage * tdef.shieldDamageTakenMult * inputs.rules.shieldMult[w.kind.ordinal]
        var cost = fluxPerDam(w) * f
        if (w.lessVsShields && ammo >= 0 && (ammo < w.maxAmmo || ammo <= 1)) cost = 100f
        vote += if (!w.hint(WeaponHint.FIRE_WHEN_INEFFICIENT) && eff < cost) -sw else sw
    }
    return vote >= 0f
}

/**
 * The weapon spec's flux per damage (WeaponSpreadsheetLoader.java:346, :362, :414, RC7): a burst's flux over its
 * damage. [SimWeapon.fluxCost] is per burst (per second for beams) and [SimWeapon.damage] per shot (per second for
 * beams), so a projectile weapon's is the burst's flux over burstSize shots, a burst beam's over its burst's damage.
 * Before 2026-11-24 the sim divided a burst's flux by one shot's damage: a Heavy Autocannon (burst 3) voted at 2.7
 * flux per damage instead of 0.9, against every Kinetic-vs-shield plan (capture12: most of the step-0 flux aborts).
 * The capture's [SimWeapon.specFluxPerDam] when it has one: vanilla reads the base spec (getSpec().getDerivedStats()
 * .getFluxPerDam(), AAM.java:1522, :2294), where the fallback's live values carry the ship's modifiers (capture13: 3
 * Wolf tactical laser plans aborted on the flux vote at step 0 that the game kept).
 */
internal fun fluxPerDam(w: SimWeapon): Float = if (w.specFluxPerDam >= 0f) w.specFluxPerDam else when (w.mode) {
    FireMode.BEAM -> w.fluxCost / max(1f, w.damage)
    FireMode.BURST_BEAM -> w.fluxCost / max(1f, w.damage * max(0.1f, w.burstDuration))
    else -> w.fluxCost / max(1f, w.damage * max(1, w.burstSize))
}

/**
 * Vanilla's kill volley less the heavy missiles already flying at the target (AttackAIModule.java:921-934, RC7):
 * [shots] to kill minus the [heavy] missiles in flight at it (x0.75, at least 1, when it stays defenceless more than
 * 2 s: [defenceless] its vent or overload time left), at most 2 at a frigate without shield or phase cloak
 * ([bareFrigate]). 0 or less: what is flying already kills it, so no volley.
 */
internal fun volleyLessInFlight(shots: Int, heavy: Int, defenceless: Float, bareFrigate: Boolean): Int {
    var inFlight = heavy
    if (inFlight > 0 && defenceless > 2f) inFlight = max(1, floor(inFlight * 0.75f).toInt())
    var s = shots - inFlight
    if (bareFrigate) s = min(2, s)
    return s
}

/**
 * Vanilla's one-shot torpedo (AttackAIModule.java:1477-1486, RC7): a STRIKE launcher that conserves ammo, with 5 or
 * fewer rounds, fires once at a target that won't still be defenceless when it lands ([defenceless] its vent or
 * overload time left, [travel] the missile's flight time), unless the ship is using its missiles up ([useIt]).
 * (The caller has already required a big target: vanilla's var100.)
 */
internal fun strikeOneShot(ammo: Int, conservative: Boolean, useIt: Boolean, defenceless: Float, travel: Float): Boolean =
    conservative && !useIt && ammo in 0..5 && defenceless < travel

/**
 * Vanilla's missile panic (AttackAIModule.java:773-806, var44, RC7): the shooter's hull under min(500, half its
 * max); or neither shield nor phase cloak ([defended]) with half its hull gone or its armor toward the target down
 * to 60 % ([armorLow]); or a phase ship under 3/4. (The caller adds the missile reload system's roll, the
 * missile_reload hullmod and ALWAYS_PANIC.)
 */
internal fun missilePanic(hull: Float, maxHull: Float, defended: Boolean, phase: Boolean, armorLow: Boolean = false): Boolean {
    val level = hull / max(1f, maxHull)
    return hull < min(500f, maxHull * 0.5f) || (!defended && (level < 0.5f || armorLow)) || (phase && level < 0.75f)
}

/**
 * Vanilla's Ship.isPhaseShip() (Ship.java:5473-5475, RC7): the hull spec is phase, i.e. the PHASE hint or a "phasecloak"
 * defense (O00o.java:812-813). A phase slot holding another system (the Vanguard's damper: [phaseSlot]) isn't; older
 * snapshots without [reallyPhaseShip] read the slot.
 */
internal fun specPhase(phaseSlot: Boolean, reallyPhaseShip: Boolean?): Boolean = reallyPhaseShip ?: phaseSlot

/**
 * The use-it rule's "defended" (AttackAIModule.java:1360, var103, RC7): a shield, or a phase slot on a ship that is a
 * phase ship by its hull spec ([specPhase]). A Vanguard (damper in the slot, no shield) is not.
 */
internal fun useItDefended(shield: Boolean, phaseSlot: Boolean, reallyPhaseShip: Boolean?): Boolean =
    shield || (phaseSlot && specPhase(phaseSlot, reallyPhaseShip))

/**
 * Vanilla's use-it (AttackAIModule.java:1353-1371, var101, RC7): fire the missiles freely (no holds, no one-shot) in
 * [panic], or when the launcher's ammo fraction is above 1.5x the shooter's [hullLevel] or, for a shielded or phase
 * ship ([defended]), above 0.75x the hull level + (1.5 - [hardFluxLevel]) / 2. The last round only on a 10 % [roll].
 */
internal fun useMissilesUp(panic: Boolean, ammo: Int, maxAmmo: Int, hullLevel: Float, hardFluxLevel: Float,
                           defended: Boolean, roll: Float): Boolean {
    if (panic) return true
    if (ammo < 0 || maxAmmo <= 0) return false
    if (ammo <= 1 && roll >= 0.1f) return false
    val frac = ammo.toFloat() / maxAmmo
    var bar = hullLevel * 1.5f
    if (defended) bar = min(bar, bar * 0.5f + (1.5f - hardFluxLevel) * 0.5f)
    return frac > bar
}

/**
 * Vanilla autofire's ammo latches (private.java:134-181, :571-584, RC7), on [g]'s hold flags this step: a
 * USE_LESS_VS_SHIELDS weapon whose target's shield is up and covers its mount stops at 80 % ammo or less (one
 * round) and waits for a full magazine (without regenerating ammo it never fires on that shield); other
 * regenerating weapons (not PD, not DO_NOT_CONSERVE) stop at one round and wait for a third (or 5 rounds, or always
 * when the magazine is under 12).
 */
internal fun VanillaSim.regenHolds(g: Gun, me: Body?, i: Int, agentById: Map<String, Agent>) {
    me ?: return
    val ws = g.shooter.weapons
    val ta = targetAgents(g, agentById)
    var trig = false
    var cf = 1f; var sf = 0f
    val skipAit = Tuning.aitDamageRules != 0f && aitActiveSetting
    for (k in g.regen) {
        val w = ws[k]
        if (skipAit && w.aitAutofire) continue
        val ammo = g.volley.ammoLeft(k)
        var covers = false
        if (w.lessVsShields) {
            val t = g.volley.targetOf(k)
            val e = if (t >= 0) ta[t].let { if (it >= 0) agents[it] else null } else null
            val st = e?.stepper
            val d = e?.def
            if (e != null && st != null && d != null && st.shieldUp && !e.ship.isFighter && d.shield != ShieldKind.NONE) {
                if (!trig) {
                    val rad = Math.toRadians(me.facing.toDouble())
                    cf = cos(rad).toFloat(); sf = sin(rad).toFloat()
                    trig = true
                }
                val face = if (d.shield == ShieldKind.OMNI && !e.omniNow.isNaN()) e.omniNow else e.body.facing + d.shieldOffset
                val mx = me.x + w.mountX * cf - w.mountY * sf; val my = me.y + w.mountX * sf + w.mountY * cf
                covers = inArc(face, d.shieldArc, e.body.x, e.body.y, mx, my)
            }
            if (!covers) g.regenOk[k] = true
            else if (ammo < 0 || w.ammoPerSecond <= 0f) g.regenOk[k] = false
            else {
                if (ammo <= 1 || ammo <= 0.8f * w.maxAmmo) g.regenOk[k] = false
                if (!g.regenOk[k] && ammo >= w.maxAmmo) g.regenOk[k] = true
            }
        } else if (ammo >= 0) {
            if (ammo <= 1) g.regenOk[k] = false
            if (!g.regenOk[k] && (ammo >= 0.34f * w.maxAmmo || ammo >= 5 || w.maxAmmo < 12)) g.regenOk[k] = true
        }
        // plus shouldFire's own hold at 75 % on a covering shield (private.java:581, RC7)
        if (!g.regenOk[k] || (covers && ammo >= 0 && (ammo <= 1 || ammo <= 0.75f * w.maxAmmo))) g.hold[k] = true
        else if (k !in g.pd && k !in g.manual) g.hold[k] = false
    }
    g.volley.hold = g.hold
}

/** [g]'s targets' agent indices (-1: a fighter), built once ([Gun.targetAgent]). */
internal fun VanillaSim.targetAgents(g: Gun, agentById: Map<String, Agent>): IntArray =
    g.targetAgent ?: (g.sharedTargetAgent ?: IntArray(g.targets.size) { agentById[g.targets[it].target.shipId]?.index ?: -1 })
        .also { g.targetAgent = it }

/** [e] is [a]'s own station: its parent, one of its modules, or a sibling module (vanilla fires through them, OO0O.java:445-466). */
private fun related(a: Agent, e: Agent): Boolean =
    // (perf) neither is a module: none of the id comparisons can hold
    (a.ship.parentId != null || e.ship.parentId != null) &&
        (e.ship.parentId == a.id || a.ship.parentId == e.id || (a.ship.parentId != null && a.ship.parentId == e.ship.parentId))

/**
 * Vanilla's friendly-fire danger (OO0O.java:411-520, RC7) of the line (fx, fy) -> (tx, ty) of [a]'s weapon at a target
 * centred at (cx, cy), radius [cr], velocity (tvx, tvy), agent index [skip] (-1: a fighter): the most of 1 - an
 * ally's distance to the line / its danger radius. Danger radius: 1.1 x its radius (x0.8 with its shield down) + its
 * speed (max of top speed and speed + 20) x (0.75 x flight + [burst]), flight = min(3, line length / (closing speed
 * + [speed])). Allies farther than [range] + their radius + speed x flight, over 100 degrees off the line, or past
 * the target within 20 degrees (unless [loose]: a fighter or phased target, with a burst or a projectile) don't count;
 * nor fighters or the ship's own station.
 */
private fun VanillaSim.ffDanger(a: Agent, skip: Int, fx: Float, fy: Float, tx: Float, ty: Float, cx: Float, cy: Float,
                                cr: Float, tvx: Float, tvy: Float, loose: Boolean, speed: Float, burst: Float, range: Float): Float {
    val len = length(tx - fx, ty - fy)
    val sx = a.body.x - cx; val sy = a.body.y - cy
    val sl = max(1e-3f, length(sx, sy))
    val closing = (sx * (tvx - a.body.vx) + sy * (tvy - a.body.vy)) / sl
    val flight = min(3f, len / max(1e-3f, closing + speed))
    val past = length(cx - fx, cy - fy) + cr
    val lineAng = angleOf(tx - fx, ty - fy)
    val loose2 = loose && (burst >= 1f || speed < 10000f)
    var worst = 0f
    for (e in agents) {
        if (e.owner != a.owner || e === a || e.index == skip || e.ship.isFighter || !alive(e) || related(a, e)) continue
        val eR = e.ship.collisionRadius
        val ex = e.body.x - fx; val ey = e.body.y - fy
        val de = length(ex, ey)
        val eSpeed = max(e.ship.maxSpeed, e.body.speed + 20f)
        if (de > range + eR + eSpeed * flight) continue
        val off = abs(shortestRotation(lineAng, angleOf(ex, ey)))
        if (off > 100f) continue
        if (!loose2 && de > past + eR && off < 20f) continue
        var dangerR = eR * 1.1f
        if (e.stepper?.shieldUp != true) dangerR *= 0.8f
        dangerR += flight * eSpeed * 0.75f + burst * eSpeed
        val d = sqrt(Steer.segmentDist2(e.body.x, e.body.y, fx, fy, tx, ty))
        if (d < dangerR) worst = max(worst, 1f - d / dangerR)
    }
    return worst
}

/**
 * Vanilla's hulk check (OO0O.java:527-600, RC7): a ship that died in the sim (vanilla keeps hulks in the way; they
 * drift where they died) on the line (fx, fy) -> (tx, ty) toward a target at (cx, cy), radius [cr], no farther than
 * the target + its radius: blocked when the line passes within 0.8 x its radius (a hulk has no shield) and its edge
 * comes before the target's (less the target's radius), or 1 - distance / that radius > 0.1 with the hulk nearer
 * than the target. Simplified: radii for the exact bounds. The hulks already on the field at the capture count too
 * ([capturedHulkBlocks]).
 */
internal fun VanillaSim.hulkBlocks(a: Agent, skip: Int, fx: Float, fy: Float, tx: Float, ty: Float,
                                  cx: Float, cy: Float, cr: Float): Boolean {
    val toT = length(cx - fx, cy - fy)
    val toT2cr = toT - cr - cr
    for (e in agents) {
        if (alive(e) || e === a || e.index == skip || e.ship.isFighter || related(a, e)) continue
        val eR = e.ship.collisionRadius
        val dx = e.body.x - fx; val dy = e.body.y - fy
        val lim = toT + eR
        if (abs(dx) > lim || abs(dy) > lim) continue
        val de2 = dx * dx + dy * dy
        if (de2 > lim * lim) continue
        val hr = eR * 0.8f
        val sd2 = Steer.segmentDist2(e.body.x, e.body.y, fx, fy, tx, ty)
        if (sd2 >= hr * hr) continue
        val de = sqrt(de2)
        if (de > lim) continue
        if (de - eR < toT2cr) return true
        if (de <= toT && 1f - sqrt(sd2) / hr > 0.1f) return true
    }
    return capturedHulkBlocks(fx, fy, tx, ty, cx, cy, cr)
}

/**
 * AI Tweaks' friendly-fire check (`AnalyzeAllyHit.kt`, `avoidFriendlyFire`, `allowPDFriendlyFire`, v2.2.11):
 * - Plain beams with [allowBeamsThroughShields] check exact ray-shield (from outside only) and ray-hull collision;
 * - PD fragmentation or plain beam firing at a fighter/missile ignores allies farther than the target;
 * - Other weapons check whether the weapon's sweep over its burst overlaps any ally's burst-swept shield/hull arc + spread.
 */
internal fun VanillaSim.aitAllyBlocks(
    a: Agent, skip: Int, w: SimWeapon, worldAng: Float, mx: Float, my: Float,
    cx: Float, cy: Float, cr: Float, dt: Float, tvx: Float, tvy: Float,
    isPdTarget: Boolean, allowBeamsThroughShields: Boolean,
): Boolean {
    val isBeam = w.mode == FireMode.BEAM || w.mode == FireMode.BURST_BEAM
    val plainBeam = w.mode == FireMode.BEAM && w.ammo < 0 && w.cooldown <= 5f
    val allowPdFf = w.pd && isPdTarget && (w.kind == DamageKind.FRAGMENTATION || plainBeam)
    val engRange = w.range + max(0f, w.fadeRange) * 0.33f
    val rawAcc = inputs.shooterById[a.id]?.aimAccuracy ?: 0f
    val acc = max(1f, (if (rawAcc > 0f) rawAcc else 1.5f) - w.accBonus)
    val spd = if (isBeam) 1e7f else max(1f, w.speed * acc)
    val expectedRange = run {
        if (isBeam) max(0f, dt - cr)
        else {
            val rvx = (tvx - a.body.vx) / spd; val rvy = (tvy - a.body.vy) / spd
            val px = cx - mx; val py = cy - my
            if (px * px + py * py <= cr * cr) 0f
            else {
                val qa = rvx * rvx + rvy * rvy - 1f
                val qb = 2f * (px * rvx + py * rvy - cr)
                val qc = px * px + py * py - cr * cr
                val disc = qb * qb - 4f * qa * qc
                if (abs(qa) < 1e-6f) (if (abs(qb) > 1e-6f) max(0f, -qc / qb) else max(0f, dt - cr))
                else if (disc < 0f) Float.POSITIVE_INFINITY
                else {
                    val sd = sqrt(disc)
                    val x1 = (-qb + sd) / (2f * qa); val x2 = (-qb - sd) / (2f * qa)
                    when {
                        x1 < 0f && x2 < 0f -> Float.POSITIVE_INFINITY
                        x2 < 0f -> x1
                        x1 < 0f -> x2
                        else -> min(x1, x2)
                    }
                }
            }
        }
    }
    val ux = cos(worldAng * DEG_TO_RAD); val uy = sin(worldAng * DEG_TO_RAD)
    val burstEnd = if (w.mode == FireMode.BEAM) 0f
        else if (w.mode == FireMode.BURST_BEAM) w.burstDuration + w.rampUp + w.rampDown
        else w.chargeUp + burstTime(w)

    fun solveFlight(px: Float, py: Float, vx: Float, vy: Float): Float {
        if (isBeam) return 0f
        val rvx = vx / spd; val rvy = vy / spd
        val qa = rvx * rvx + rvy * rvy - 1f
        val qb = 2f * (px * rvx + py * rvy)
        val qc = px * px + py * py
        if (abs(qa) < 1e-6f) return if (abs(qb) > 1e-6f && -qc / qb >= 0f) -qc / qb else 1e7f
        val disc = qb * qb - 4f * qa * qc
        if (disc < 0f) return 1e7f
        val sd = sqrt(disc)
        val x1 = (-qb + sd) / (2f * qa); val x2 = (-qb - sd) / (2f * qa)
        return when {
            x1 < 0f && x2 < 0f -> 1e7f
            x2 < 0f -> x1
            x1 < 0f -> x2
            else -> min(x1, x2)
        }
    }

    val tEndAng = run {
        val rvx = tvx - a.body.vx; val rvy = tvy - a.body.vy
        val px = cx - mx + rvx * burstEnd; val py = cy - my + rvy * burstEnd
        val fd = solveFlight(px, py, rvx, rvy)
        angleOf(px + rvx * (fd / spd), py + rvy * (fd / spd))
    }
    val dEnemy = shortestRotation(worldAng, tEndAng)
    val enemyMid = normalizeAngle(worldAng + dEnemy * 0.5f)
    val enemyHalf = abs(dEnemy) * 0.5f

    for (e in agents) {
        if (e.owner != a.owner || e === a || e.index == skip || e.ship.isFighter || !alive(e) || related(a, e)) continue
        if (plainBeam && allowBeamsThroughShields) {
            val px = mx - e.body.x; val py = my - e.body.y
            var hitDist = Float.NaN
            val ed = e.def
            if (ed != null && ed.shield != ShieldKind.NONE && e.stepper?.shieldUp == true) {
                val sr = ed.hitRadius
                if (px * px + py * py > sr * sr) {
                    val b = 2f * (px * ux + py * uy)
                    val c = px * px + py * py - sr * sr
                    val disc = b * b - 4f * c
                    if (disc >= 0f) {
                        val sd = (-b - sqrt(disc)) * 0.5f
                        if (sd >= 0f) {
                            val face = if (ed.shield == ShieldKind.OMNI && !e.omniNow.isNaN()) e.omniNow
                                else e.body.facing + ed.shieldOffset
                            if (abs(shortestRotation(face, angleOf(px + ux * sd, py + uy * sd))) <= ed.shieldArc * 0.5f) {
                                hitDist = sd
                            }
                        }
                    }
                }
            }
            if (hitDist.isNaN()) {
                val hr = e.ship.collisionRadius * 0.85f
                val b = 2f * (px * ux + py * uy)
                val c = px * px + py * py - hr * hr
                val disc = b * b - 4f * c
                if (disc >= 0f) {
                    val hd = (-b - sqrt(disc)) * 0.5f
                    if (hd >= 0f) hitDist = hd
                }
            }
            if (!hitDist.isNaN() && hitDist <= engRange && (hitDist < expectedRange || !allowPdFf)) return true
            continue
        }
        val allyR = if (e.def != null && e.def.shield != ShieldKind.NONE) e.def.hitRadius else e.ship.collisionRadius
        val ex = e.body.x - mx; val ey = e.body.y - my
        val evx = e.body.vx - a.body.vx; val evy = e.body.vy - a.body.vy
        val allyRange = run {
            if (isBeam) max(0f, length(ex, ey) - allyR)
            else if (ex * ex + ey * ey <= allyR * allyR) 0f
            else {
                val rvx = evx / spd; val rvy = evy / spd
                val qa = rvx * rvx + rvy * rvy - 1f
                val qb = 2f * (ex * rvx + ey * rvy - allyR)
                val qc = ex * ex + ey * ey - allyR * allyR
                val disc = qb * qb - 4f * qa * qc
                if (abs(qa) < 1e-6f) (if (abs(qb) > 1e-6f) max(0f, -qc / qb) else max(0f, length(ex, ey) - allyR))
                else if (disc < 0f) Float.POSITIVE_INFINITY
                else {
                    val sd = sqrt(disc)
                    val x1 = (-qb + sd) / (2f * qa); val x2 = (-qb - sd) / (2f * qa)
                    when {
                        x1 < 0f && x2 < 0f -> Float.POSITIVE_INFINITY
                        x2 < 0f -> x1
                        x1 < 0f -> x2
                        else -> min(x1, x2)
                    }
                }
            }
        }
        if (allyRange > engRange) continue
        if (allyRange >= expectedRange && allowPdFf) continue

        fun interceptArc(px: Float, py: Float): Pair<Float, Float> {
            val d = length(px, py)
            if (d <= allyR) return Pair(0f, 180f)
            if (isBeam) {
                val h = atan(allyR / sqrt(d * d - allyR * allyR)) * RAD_TO_DEG
                return Pair(angleOf(px, py), h)
            }
            val r2 = allyR * allyR
            val hx = d - r2 / d
            val rad = d * d - hx * hx - r2
            val hy = if (rad > 0f) sqrt(rad) else 0f
            val c = px / d; val s = py / d
            val t1x = hx * c - hy * s; val t1y = hx * s + hy * c
            val t2x = hx * c + hy * s; val t2y = hx * s - hy * c
            val fd1 = solveFlight(t1x, t1y, evx, evy)
            val fd2 = solveFlight(t2x, t2y, evx, evy)
            val ang1 = angleOf(t1x + evx * (fd1 / spd), t1y + evy * (fd1 / spd))
            val ang2 = angleOf(t2x + evx * (fd2 / spd), t2y + evy * (fd2 / spd))
            val diff = shortestRotation(ang1, ang2)
            return Pair(normalizeAngle(ang1 + diff * 0.5f), abs(diff) * 0.5f)
        }

        val (m0, h0) = interceptArc(ex, ey)
        val (m1, h1) = interceptArc(ex + evx * burstEnd, ey + evy * burstEnd)
        val dAlly = shortestRotation(m0, m1)
        val offLen = abs(dAlly)
        val unionAngle = offLen + h0 + h1
        val allyMid: Float
        val allyHalf: Float
        when {
            unionAngle >= 360f -> { allyMid = m0; allyHalf = 180f }
            offLen + h0 <= h1 -> { allyMid = m1; allyHalf = h1 }
            offLen + h1 <= h0 -> { allyMid = m0; allyHalf = h0 }
            else -> {
                val sgn = if (dAlly >= 0f) 1f else -1f
                allyMid = normalizeAngle(m0 + (dAlly + (h1 - h0) * sgn) * 0.5f)
                allyHalf = unionAngle * 0.5f
            }
        }
        val totalAllyHalf = min(180f, allyHalf + (w.spread + 2f) * 0.5f)
        if (abs(shortestRotation(allyMid, enemyMid)) <= totalAllyHalf + enemyHalf) return true
    }
    return false
}

/**
 * Autofire's line-of-fire holds (private.java:480-530, RC7), per weapon of [g]'s ship [a] at its current target:
 * along its barrel (its live angle, [Volley.angle]) to its range when the target is in reach, else to the target: a hulk on it ([hulkBlocks]) holds any weapon; an ally danger over 0.1 ([ffDanger]: its own speed and
 * burst, range + 150 for non-beams) holds a weapon whose shots hit allies. Written to [AttackState.lof], applied each
 * step by [ffHolds] and read by the attack module's fire step.
 */
internal fun VanillaSim.lineOfFire(g: Gun, a: Agent, agentById: Map<String, Agent>, i: Int) {
    val ta = targetAgents(g, agentById)
    val ff = g.atk.lof
    val ws = g.shooter.weapons
    val cf = cos(Math.toRadians(a.body.facing.toDouble())).toFloat(); val sf = sin(Math.toRadians(a.body.facing.toDouble())).toFloat()
    var anyBlocked = false
    for (k in ws.indices) {
        ff[k] = false
        val w = ws[k]
        val tk = g.volley.targetOf(k)
        if (tk < 0) continue
        val fc = g.targets[tk]
        if (fc.gone) continue
        val ag = ta[tk]
        val tgA = if (ag >= 0) agents[ag] else null
        val cx = fc.targetTimeline.x[i]; val cy = fc.targetTimeline.y[i]
        val cr = tgA?.ship?.collisionRadius ?: fc.target.hitRadius
        val fromShip = w.hint(WeaponHint.RANGE_FROM_SHIP)
        val mx = if (fromShip) a.body.x else a.body.x + w.mountX * cf - w.mountY * sf
        val my = if (fromShip) a.body.y else a.body.y + w.mountX * sf + w.mountY * cf
        val dt = length(cx - mx, cy - my)
        var tx = cx; var ty = cy
        if (dt <= w.range + cr && dt > 1f) {
            // in reach: the barrel's line to its full range (private.java:484-486)
            val ang = Math.toRadians((a.body.facing + g.volley.angle(k)).toDouble())
            tx = mx + cos(ang).toFloat() * w.range; ty = my + sin(ang).toFloat() * w.range
        }
        if (hulkBlocks(a, ag, mx, my, tx, ty, cx, cy, cr)) { ff[k] = true; anyBlocked = true; continue }
        if (!w.friendlyFire) continue
        val tvx = tgA?.body?.vx ?: 0f; val tvy = tgA?.body?.vy ?: 0f
        val useAitFf = Tuning.aitFf != 0f && w.aitAutofire && aitActiveSetting
        val blocked = if (useAitFf) {
            aitAllyBlocks(a, ag, w, a.body.facing + g.volley.angle(k), mx, my, cx, cy, cr, dt, tvx, tvy,
                fc.target.hullClass == HullClass.FIGHTER, aitBeamsThroughShieldsSetting)
        } else {
            var range = w.range + (if (isBeam(w)) 0f else 150f)
            if (fromShip) range += a.ship.collisionRadius
            val loose = tgA == null || tgA.phased
            ffDanger(a, ag, mx, my, tx, ty, cx, cy, cr, tvx, tvy, loose, w.speed, burstTime(w), range) > 0.1f
        }
        if (blocked) {
            ff[k] = true
            anyBlocked = true
            SimDebug.ship?.let { pre -> if (a.id.startsWith(pre)) SimDebug.out("    lof %s w%d -> %s blocked".format(
                a.id.take(8), k, fc.target.shipId.take(8))) }
        }
    }
    g.atk.anyLof = anyBlocked
}

/**
 * Applies [lineOfFire]'s holds to [g]'s hold flags each step: a blocked weapon is held; a weapon no other rule
 * rewrites each step (PD, manual, ammo latches do) is released once its line clears.
 */
internal fun ffHolds(g: Gun) {
    val st = g.atk
    if (!st.anyLof && !st.anyFfHeld) return
    val fresh = st.fresh ?: BooleanArray(g.shooter.weapons.size).also { f ->
        for (k in g.pd) f[k] = true
        for (k in g.manual) f[k] = true
        for (k in g.regen) f[k] = true
        st.fresh = f
    }
    var touched = false
    var stillHeld = false
    for (k in st.lof.indices) {
        if (st.lof[k]) { g.hold[k] = true; st.ffHeld[k] = true; touched = true; stillHeld = true }
        else if (st.ffHeld[k]) {
            st.ffHeld[k] = false
            if (!fresh[k]) g.hold[k] = false
            touched = true
        }
    }
    st.anyFfHeld = stillHeld
    if (touched) g.volley.hold = g.hold
}

/** [SimDebug]: one line per weapon of [a]'s gun [g]: target, autofire, hold, line blocked, forced. */
internal fun VanillaSim.debugGuns(g: Gun, a: Agent, time: Float) {
    val ws = g.shooter.weapons
    val sb = StringBuilder("  t+%.1f %s flux %.2f silenced %s backingOff %s shipTarget %s".format(time, a.id.take(8),
        a.flux(), g.gate.silenced(), a.backingOff,
        g.volley.shipTarget.takeIf { it >= 0 }?.let { g.targets[it].target.shipId.take(8) } ?: "-"))
    for (k in ws.indices) {
        val w = ws[k]
        val t = g.volley.targetOf(k)
        val tid = if (t >= 0) g.targets[t].target.shipId.take(8) else "-"
        val d = if (t >= 0) g.targetAgent?.getOrNull(t)?.let { if (it >= 0) "%.0f".format(dist(a, agents[it])) else "?" } ?: "?" else "-"
        val rel = if (t >= 0) g.targetAgent?.getOrNull(t)?.takeIf { it >= 0 }?.let { ti ->
            "%.0f".format(shortestRotation(a.body.facing + w.slotAngle, angleOf(agents[ti].body.x - a.body.x, agents[ti].body.y - a.body.y))) } ?: "?" else "-"
        sb.append("\n      w%d %s %s r%.0f -> %s @%s auto=%s hold=%s blocked=%s force=%s | slot %.0f arc %.0f, target off slot %s, %s".format(k, w.mode, w.kind, w.range, tid, d,
            g.volley.autofireOn(k), g.hold[k], g.atk.lof[k], g.force[k], w.slotAngle, w.arc, rel, g.volley.debugWeapon(k)))
    }
    SimDebug.out(sb.toString())
}
