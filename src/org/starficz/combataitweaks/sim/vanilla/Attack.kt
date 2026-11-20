package org.starficz.combataitweaks.sim.vanilla

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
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

/**
 * One (group, target) evaluation of the attack module (AAM.java:727-1710), and the per-weapon temporaries of its
 * weapon loop: scratch, reused ([AttackState.cur], [AttackState.best]).
 */
internal class AttackEval {
    var group = -1; var agent = -1; var ti = -1; var d = 0f; var speed = Float.MAX_VALUE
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
    var ammo = 0; var uses = false; var overkill = false; var excess = 0f; var once1 = false
    var big = false; var useIt = false; var reserve = false; var kinHold = false; var hold = false

    fun reset(gi: Int, t: Agent, tIndex: Int, dist: Float) {
        group = gi; agent = t.index; ti = tIndex; d = dist
        score = 0f; dur = Float.MAX_VALUE; maxShots = Float.MAX_VALUE; aim = 0f
        count = 0; nInf = 0; speedSum = 0f; fluxCost = 0f; minRange = 10000f
        strike = false; once = false; noAim = false; ff = false; alt = -1
        altSum = 0f; altBest = 0f; altOnce = false; altNoAim = false; hasAmmo = false
    }
}

/** The target-level inputs of an evaluation (AAM.java:765-998, 907-919), shared by its groups. */
internal class AttackTarget {
    var r = 0f; var d = 0f; var hp = 0f; var maxHp = 0f; var rating = 0f; var armorNow = 0f
    var shielded = false; var omni = false; var phaseShip = false; var noDefences = false
    /** Shield on and facing us within max(30, arc) (var126), facing within 120 of its facing (var127), within arc + 130 (var128); we're within its front 120 (var129). */
    var facing = false; var front = false; var near = false; var inFront = false
    var closing = 0f; var crossing = 0f; var speed = 0f; var bearing = 0f
    var defenceless = 0f; var down = false; var flux = 0f; var fluxAvail = 0f; var hard = 0f
    var panic = false; var near61 = false; var near62 = false; var slow64 = false
    var seed = 0L
}

/**
 * Vanilla's attack module state for one ship ([VanillaSim.Gun.atk]; AttackAIModule.java, RC7): its weapon groups,
 * their lockouts, the plan it fires and its scratch.
 */
internal class AttackState(weapons: List<SimWeapon>) {
    /** The ship's weapon groups (by [SimWeapon.group]; older snapshots: by missile type or gun type), weapon indices. */
    val groups: Array<IntArray>
    /** Per group: its static flags ([G_NO_AIM]...). */
    val gflags: IntArray
    /** Per group: locked out until (vanilla's 3-6 s after a finished volley, AAM.java:413-417). */
    val lock: FloatArray
    /** The plan: its group (-1: none), target index in the gun's targets, timeout, duration, fire clock, aim time and clock. */
    var group = -1; var ti = -1; var until = 0f; var dur = 0f; var elapsed = 0f; var aim = 0f; var aimed = 0f
    var maxShots = Float.MAX_VALUE; var ammo0 = 0; var strike = false; var ff = false; var noAim = false
    /** The plan's group uses flux, and its weapons' mean projectile speed (MAX_VALUE: beams only). */
    var flux = false; var speed = Float.MAX_VALUE
    /** Alternating: the weapon the plan fires (-1: every weapon, or a same-weapon group's rotation), the rotation. */
    var alt = -1; var rot = 0
    /** Vanilla's alternating trigger pull timer (a module field: kept across plans), and the next selection. */
    var pull = 0.15f; var nextEval = 0f
    /** The primary group's and the best gun group's range (vanilla's øO0000 and String), whether it has a gun (Õo0000). */
    var primaryRange = -1f; var gunRange = 2000f; var hasGun = false
    /** Manual weapons (never autofired: [VanillaSim.Gun.manual]), set on first use. */
    var manual: BooleanArray? = null
    /** Per weapon, the attack module's aim target while it plans (-1: none). */
    val aimArr = IntArray(weapons.size) { -1 }
    val tgt = AttackTarget()
    var cur = AttackEval(); var best = AttackEval()

    init {
        val byGroup = java.util.TreeMap<Int, MutableList<Int>>()
        val byKey = LinkedHashMap<Any, MutableList<Int>>()
        for (k in weapons.indices) {
            val w = weapons[k]
            if (w.group >= 0) byGroup.getOrPut(w.group) { ArrayList() } += k
            else byKey.getOrPut(w.missile ?: "${w.mode}/${w.kind}/${w.damage}/${w.range}") { ArrayList() } += k
        }
        groups = (byGroup.values + byKey.values).map { it.toIntArray() }.toTypedArray()
        lock = FloatArray(groups.size) { -1f }
        gflags = IntArray(groups.size) { gi -> groupFlags(weapons, groups[gi]) }
    }

    companion object {
        /** Every weapon doNotAim-like (var15), a heatseeker (var29), one weapon type (var17), FF matters (var14), uses flux (var30), alternating. */
        const val G_NO_AIM = 1
        const val G_HEAT = 2
        const val G_SAME = 4
        const val G_FF = 8
        const val G_FLUX = 16
        const val G_ALT = 32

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
                else if (p.missile !== w.missile || p.damage != w.damage || p.range != w.range || p.mode != w.mode ||
                    p.kind != w.kind) f = f and G_SAME.inv()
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
 * its target gone, its group back on autofire or the flux-efficiency vote failing aborts (a 0.25-0.75 s wait);
 * DO_NOT_USE_FLUX, a phased target (flux-using plans, own flux over 0.3), the aim clock, an ally in the line, or the
 * group not lined up (most of its weight not aimed) skip the step; else the trigger is pulled (alternating
 * same-weapon groups: once every 0.2-0.3 s) and the fire clock runs. The volley ends when its clock reaches the
 * duration or its shots are spent (maxShots): the group is locked out 3-6 s and SELECT runs at once. Every lockout is
 * cleared while the plan's target stays overloaded or venting over 4 s. Vanilla runs this while the ship vents or is
 * overloaded too: its plans "fire" nothing then and still lock their groups out.
 */
internal fun VanillaSim.attackModule(g: Gun, a: Agent, time: Float, i: Int, missiles: Boolean, guns: Boolean) {
    java.util.Arrays.fill(g.force, false)
    val st = g.atk
    if (st.manual == null) st.manual = BooleanArray(g.shooter.weapons.size).also { m -> for (k in g.manual) m[k] = true }
    if (st.primaryRange < 0f) atkRanges(st, g.shooter.weapons, a.ship.collisionRadius)
    if (st.group >= 0) {
        val t = agents[g.planAgent]
        if (t.down() && max(t.overloadLeft(), t.ventLeft()) > 4f) java.util.Arrays.fill(st.lock, -1f)
        if (time >= st.until) {
            atkEnd(g, a, time, "timeout")
            st.nextEval = time
        } else {
            // DO_NOT_USE_FLUX skips the fire step only (AAM.java:234): the plan stays until it times out
            val vt = g.volley.shipTarget
            val own = if (vt >= 0) g.targetAgent?.getOrNull(vt) ?: -1 else if (a.cat) -1 else a.target
            if (doNotUseFlux(a, time, if (own >= 0) agents[own] else null)) return
            when (atkFire(g, a, t, time, i)) {
                0 -> return
                1 -> {
                    st.lock[st.group] = time + 3f + 3f * roll01(hash(a.id) + i, 7)
                    atkEnd(g, a, time, "done")
                    st.nextEval = time
                }
                else -> {
                    atkEnd(g, a, time, "abort")
                    st.nextEval = time + 0.5f * (0.5f + roll01(hash(a.id) + i, 11))
                }
            }
        }
    }
    if (time < st.nextEval) return
    atkSelect(g, a, time, i, missiles || guns, guns)
}

/** Ends [g]'s plan: its weapons back to autofire targeting. */
private fun VanillaSim.atkEnd(g: Gun, a: Agent, time: Float, why: String) {
    val st = g.atk
    if (SimDebug.ship?.let { a.id.startsWith(it) } == true) SimDebug.out("    atk t+%.2f %s plan group %d %s (fired %.2f of %.2f s)".format(
        time, a.id.take(8), st.group, why, st.elapsed, st.dur))
    st.group = -1
    java.util.Arrays.fill(st.aimArr, -1)
    g.volley.aimAt = null; g.volley.aimPending = true
}

/**
 * One FIRE step of [g]'s plan at [t] (AAM.java:297-432): 0 the plan goes on, 1 the volley is done, 2 aborted.
 * Approximated: the friendly-fire hold is the ship-to-target line ([lineOfFire], refreshed every [LOF_STEPS]), not
 * vanilla's group line then each weapon's; no hulks; DELAY_STRIKE_FIRE (a system AI's flag) isn't modelled.
 */
private fun VanillaSim.atkFire(g: Gun, a: Agent, t: Agent, time: Float, i: Int): Int {
    val st = g.atk
    if (!alive(t)) return 2
    if (!atkGroupOff(g, st.group)) return 2
    if (t.phased && a.flux() > 0.3f && st.flux) return 0
    if (!atkFluxOk(g, a, t, st.group, time)) return 2
    if (st.aimed < st.aim) { st.aimed += DT; return 0 }
    if (st.ff && st.ti >= 0 && g.blocked[st.ti]) return 0
    val ks = st.groups[st.group]
    val sameAlt = st.alt < 0 && (st.gflags[st.group] and (AttackState.G_ALT or AttackState.G_SAME)) ==
        (AttackState.G_ALT or AttackState.G_SAME)
    if (!atkReady(g, a, t, time, if (sameAlt) st.rot % ks.size else st.alt)) return 0
    var dt = DT
    if (sameAlt) {
        // one trigger pull every 0.2-0.3 s, 3 % of the frames skipped, each pull one frame of the volley clock
        if (roll01(hash(a.id) + i, 13) > 0.97f) return 0
        st.pull -= DT
        if (st.pull > 0f) return 0
        st.pull = 0.2f + 0.1f * roll01(hash(a.id) + i, 17)
        dt = FRAME
    }
    if (st.dur > 0f && st.maxShots > 0f) {
        val ws = g.shooter.weapons
        when {
            st.alt >= 0 -> g.force[ks[st.alt]] = true
            sameAlt -> {
                // the group's active weapon: the next one in turn that is ready
                var pick = -1
                for (j in ks.indices) {
                    val k = ks[(st.rot + j) % ks.size]
                    if (!ws[k].hint(WeaponHint.NO_MANUAL_FIRE) && g.volley.ammoLeft(k) != 0 && !g.volley.cycling(k)) { pick = k; st.rot = (st.rot + j + 1) % ks.size; break }
                }
                if (pick >= 0) g.force[pick] = true
            }
            else -> for (k in ks) if (!ws[k].hint(WeaponHint.NO_MANUAL_FIRE)) g.force[k] = true
        }
    }
    st.elapsed += dt
    return if (st.elapsed >= st.dur || st.ammo0 - atkAmmo(g, st.group) >= st.maxShots) 1 else 0
}

/** Ammo left in group [gi]'s ammo-using weapons (oOOO.java:53-77): a volley's maxShots counts what it spent. */
private fun atkAmmo(g: Gun, gi: Int): Int {
    var n = 0
    for (k in g.atk.groups[gi]) { val a = g.volley.ammoLeft(k); if (a >= 0) n += a }
    return n
}

/** Group [gi] isn't on autofire: one of its weapons is manual or switched off by the fire discipline. */
private fun atkGroupOff(g: Gun, gi: Int): Boolean {
    val m = g.atk.manual!!
    for (k in g.atk.groups[gi]) if (m[k] || !g.volley.autofireOn(k)) return true
    return false
}

/**
 * Vanilla's "group lined up" vote (AAM.java:447-563): the plan's weapons in reach of the lead point, weighted by size
 * (S 1, M 2, L 3), aimed (within the target's angular radius; a STRIKE plan a quarter of it, a missile hardpoint
 * plus its lateral offset, x2) against not aimed; fire only when aimed outweighs. An alternating group counts its
 * active weapon only ([active], its index in the group; -1: all). The sim's turrets are taken as tracking the
 * target within their arc (its own gunnery still aims each shot).
 */
private fun VanillaSim.atkReady(g: Gun, a: Agent, t: Agent, time: Float, active: Int): Boolean {
    val st = g.atk
    val ws = g.shooter.weapons
    val r = t.ship.collisionRadius
    // the lead point at the plan's mean projectile speed (vanilla's OO0O lead, simplified: relative velocity x flight)
    val lead = if (st.speed >= 100000f) 0f else min(3f, dist(a, t) / max(1f, st.speed))
    val px = t.body.x + (t.body.vx - a.body.vx) * lead; val py = t.body.y + (t.body.vy - a.body.vy) * lead
    val cf = cos(Math.toRadians(a.body.facing.toDouble())).toFloat(); val sf = sin(Math.toRadians(a.body.facing.toDouble())).toFloat()
    var ready = 0f; var not = 0f
    val ks = st.groups[st.group]
    for (j in ks.indices) {
        val k = ks[j]
        val w = ws[k]
        if (g.volley.ammoLeft(k) == 0 || w.hint(WeaponHint.NO_MANUAL_FIRE) || w.disabledFor > time) continue
        if (active >= 0 && j != active) continue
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
        if ((w.mode == FireMode.BEAM || w.mode == FireMode.BURST_BEAM) && range > 300f) range -= r * 0.4f
        if (!inA && st.noAim) { range *= 0.9f; inA = true }
        if (!inA || d > range + r * 0.75f) continue
        // a turret tracking the target within its arc: off only by how far the target is outside the arc
        val bearing = shortestRotation(a.body.facing + w.slotAngle, angleOf(px - mx, py - my))
        val off = if (st.noAim) 0f else max(0f, abs(bearing) - w.arc / 2f - margin)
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
 * SELECT (AAM.java:569-662): every (group not on autofire and not locked out, enemy ship within the farthest reach)
 * pair is evaluated ([atkEval]); the best score wins, the nearer on a tie. Flux-using groups only with [guns].
 */
private fun VanillaSim.atkSelect(g: Gun, a: Agent, time: Float, i: Int, others: Boolean, guns: Boolean) {
    val st = g.atk
    val ws = g.shooter.weapons
    var reach = 0f
    for (k in ws.indices) if (!ws[k].hint(WeaponHint.NO_MANUAL_FIRE) && g.volley.ammoLeft(k) != 0) reach = max(reach, ws[k].range)
    var any = false
    for (gi in st.groups.indices) if (atkCandidate(g, gi, time, others, guns)) { any = true; break }
    var found = false
    if (any) for (t in agents) {
        if (t.owner == a.owner || t.owner !in 0..1 || !alive(t)) continue
        val ti = g.index[t.id] ?: continue
        if (t.stepper == null || t.def == null) continue
        val d = dist(a, t)
        if (d - a.ship.collisionRadius - t.ship.collisionRadius > reach) continue
        atkTarget(g, a, t, d, i)
        for (gi in st.groups.indices) {
            if (!atkCandidate(g, gi, time, others, guns)) continue
            if (!atkEval(g, a, t, gi, ti, d, time, i)) continue
            val c = st.cur; val b = st.best
            if (!found || c.score > b.score || (c.score == b.score && (c.d - b.d).toInt() < 0)) {
                st.cur = b; st.best = c; found = true
            }
        }
    }
    if (!found) { st.nextEval = time + 1f; return }
    atkStart(g, a, time)
}

private fun atkCandidate(g: Gun, gi: Int, time: Float, others: Boolean, guns: Boolean): Boolean {
    val st = g.atk
    if (time < st.lock[gi] || !atkGroupOff(g, gi)) return false
    return if (st.gflags[gi] and AttackState.G_FLUX != 0) guns else others
}

/** Starts the plan in [AttackState.best]: FIRE until 3 s + its aim time (AAM.java:654-660). */
private fun VanillaSim.atkStart(g: Gun, a: Agent, time: Float) {
    val st = g.atk; val b = st.best
    st.group = b.group; st.ti = b.ti; g.planAgent = b.agent
    st.dur = b.dur; st.maxShots = b.maxShots; st.aim = b.aim; st.aimed = 0f; st.elapsed = 0f
    st.until = time + 3f + b.aim
    st.strike = b.strike; st.ff = b.ff; st.noAim = b.noAim; st.alt = b.alt; st.speed = b.speed
    st.flux = st.gflags[b.group] and AttackState.G_FLUX != 0
    st.ammo0 = atkAmmo(g, b.group)
    java.util.Arrays.fill(st.aimArr, -1)
    for (k in st.groups[b.group]) st.aimArr[k] = b.ti
    g.volley.aimAt = st.aimArr; g.volley.aimPending = true
    if (SimDebug.ship?.let { a.id.startsWith(it) } == true) SimDebug.out(
        "    atk t+%.2f %s plan group %d at %s: score %.1f dur %.2f maxShots %.0f aim %.2f".format(time, a.id.take(8),
            b.group, agents[b.agent].id.take(8), b.score, b.dur, b.maxShots, b.aim))
}

/**
 * The target-level inputs of SELECT's evaluations of [t] (AAM.java:765-806, 907-998): geometry, shield coverage,
 * crossing and closing speed, defenceless time, the shooter's panic, and near / very near (the closing roll).
 * Approximated: the shooter's armor toward the target is its armor less its worst regional loss (no armor
 * evaluator by bearing); the missile reload system's ammo is the snapshot's.
 */
private fun VanillaSim.atkTarget(g: Gun, a: Agent, t: Agent, d: Float, i: Int) {
    val tg = g.atk.tgt
    val st = t.stepper!!; val tdef = t.def!!
    tg.seed = rollHash(a, t, 0, i)
    tg.r = t.ship.collisionRadius; tg.d = d
    tg.hp = st.hull; tg.maxHp = tdef.maxHull; tg.rating = tdef.armor?.rating ?: 0f
    tg.armorNow = max(0f, tg.rating - st.armorLostMax)
    tg.shielded = tdef.shield != ShieldKind.NONE; tg.omni = tdef.shield == ShieldKind.OMNI
    tg.phaseShip = t.ship.isPhaseShip; tg.noDefences = !tg.shielded && !tg.phaseShip
    tg.flux = t.flux(); tg.hard = t.hard(); tg.fluxAvail = st.maxFlux - st.flux
    tg.down = t.down(); tg.defenceless = if (t.venting()) t.ventLeft() else t.overloadLeft()
    val dx = t.body.x - a.body.x; val dy = t.body.y - a.body.y
    val dl = max(1e-3f, length(dx, dy))
    tg.bearing = angleOf(dx, dy)
    val face = if (tg.omni && !t.omniNow.isNaN()) t.omniNow else t.body.facing + tdef.shieldOffset
    val on = tg.shielded && st.shieldUp
    tg.facing = on && inArc(face, max(30f, tdef.shieldArc), t.body.x, t.body.y, a.body.x, a.body.y)
    tg.front = on && abs(shortestRotation(t.body.facing, face)) <= 60f
    tg.near = on && inArc(face, tdef.shieldArc + 130f, t.body.x, t.body.y, a.body.x, a.body.y)
    tg.inFront = inArc(t.body.facing, 120f, t.body.x, t.body.y, a.body.x, a.body.y)
    // closing speed (OO0O.java:1054): the distance now less the distance a second on
    val rvx = t.body.vx - a.body.vx; val rvy = t.body.vy - a.body.vy
    tg.closing = dl - length(dx + rvx, dy + rvy)
    tg.speed = length(t.body.vx, t.body.vy)
    val rl = length(rvx, rvy)
    val dot = if (rl < 1e-3f) 0f else (dx * rvx + dy * rvy) / (dl * rl)
    tg.crossing = (1f - abs(dot)) * tg.speed
    // panic (var44)
    val aSt = a.stepper; val aDef = a.def
    val hull = aSt?.hull ?: 1f; val maxHull = max(1f, aDef?.maxHull ?: 1f)
    val rating = aDef?.armor?.rating ?: 0f
    val armorLow = rating > 0f && rating - (aSt?.armorLostMax ?: 0f) <= rating * 0.6f
    val defended = (aDef?.shield ?: ShieldKind.NONE) != ShieldKind.NONE || a.ship.isPhaseShip
    var panic = missilePanic(hull, maxHull, defended, a.ship.isPhaseShip, armorLow) || a.ship.missilePanic
    val sys = a.ship.system
    if (!panic && sys != null && sys.aiType == "AMMO_RELOAD" &&
        (sys.charges == Int.MAX_VALUE || sys.charges > 3 || (sys.charges > 1 && sys.regen > 0f))) {
        val cap = max(1f, aSt?.maxFlux ?: 1f)
        if (a.flux() + sys.fluxPerUse / cap + 0.75f * roll01(tg.seed, 1) < 0.75f) panic = true
    }
    tg.panic = panic
    // near / very near (var61 / var62), the closing roll (var64)
    val faster = a.ship.cruiseSpeed > t.ship.cruiseSpeed
    val edge = (d - a.ship.collisionRadius - tg.r) * (if (faster) 0.7f else 1f)
    val gs = g.atk
    if (gs.hasGun) { tg.near61 = edge < gs.gunRange * 0.8f; tg.near62 = edge < gs.gunRange * 0.5f }
    else { tg.near61 = edge < gs.primaryRange * 0.7f; tg.near62 = edge < gs.primaryRange * 0.4f }
    tg.slow64 = (if (faster) tg.closing + 10f else tg.closing - 10f) < roll01(tg.seed, 2) * 30f
}

/**
 * Evaluates group [gi] against [t] (AAM.java:727-1710) into [AttackState.cur]; false: no plan. The group pass and
 * the volley's duration (AAM.java:814-972), each weapon ([atkWeapon]), then alternating groups, the flux to fire,
 * the aim-time penalty and the flux-efficiency vote.
 */
private fun VanillaSim.atkEval(g: Gun, a: Agent, t: Agent, gi: Int, ti: Int, d: Float, time: Float, i: Int): Boolean {
    val st = g.atk; val e = st.cur; val tg = st.tgt
    val ws = g.shooter.weapons; val ks = st.groups[gi]; val fl = st.gflags[gi]
    e.reset(gi, t, ti, d)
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
            var s = volleyLessInFlight(shots.toInt(), missileHeavyAt(t, 3500f), tg.defenceless,
                t.ship.hullClass == HullClass.FRIGATE && tg.noDefences).toFloat()
            if (worth && !heat && s > 0f) {
                e.dur = s / minRof / ks.size + 0.01f
                if (fl and AttackState.G_ALT != 0) e.dur = min(e.dur, 1f)
                if (s <= 1f) e.dur = 0.01f
            } else e.dur = if (s > 0f) 0.01f else 0f
            if (s < 0f) s = 0f
            e.maxShots = s
        } else if (kinLow && same) e.dur = if (tg.flux < 0.25f) 0.01f else 0.5f
        else if (kin && same) e.dur = if (tg.flux < 0.25f) 0.01f else 1f
    }
    e.dur0 = e.dur
    for (j in ks.indices) {
        val k = ks[j]
        if (g.volley.ammoLeft(k) == 0) continue
        e.hasAmmo = true
        val w = ws[k]
        if (w.disabledFor > time || w.hint(WeaponHint.NO_MANUAL_FIRE) || g.volley.cooldownLeft(k) > 3f) continue
        atkWeapon(g, a, t, k, j, fl, time, i)
    }
    return atkFinish(g, a, t, gi, time)
}

/** AAM.java:1636-1708: alternating groups, the empty-group lockout, the flux to fire, the aim-time penalty, the vote. */
private fun VanillaSim.atkFinish(g: Gun, a: Agent, t: Agent, gi: Int, time: Float): Boolean {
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
    if (!atkFluxOk(g, a, t, gi, time)) return false
    return e.score > 0f
}

/**
 * One weapon of an evaluation (AAM.java:1000-1631): its reach (mount distance, arc + the target's angular size,
 * range + 0.75 x its radius; GUIDED_POOR side mounts 0.9 x range, fired like DO_NOT_AIM), its weight (size, +7
 * IMPORTANT, x2 hardpoint, +1 ballistic, +2 missile) by type against the shield facing us, the holds and rules
 * ([atkHold], [atkRules]), its aim time, and an alternating group's best weapon.
 */
private fun VanillaSim.atkWeapon(g: Gun, a: Agent, t: Agent, k: Int, j: Int, fl: Int, time: Float, i: Int) {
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
    var d71 = length(t.body.x - mx, t.body.y - my)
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
    if (!(e.noAimLike || inArc(a.body.facing + w.slotAngle, w.arc + margin, mx, my, t.body.x, t.body.y))) return
    if (d71 > w.range * rangeK + tg.r * 0.75f) return
    e.count++
    var wt = when (w.size) { 1 -> 1f; 2 -> 3f; 3 -> 7f; else -> sizeWeight(w) }
    if (w.hint(WeaponHint.IMPORTANT)) wt += 7f
    if (w.hardpoint) wt *= 2f
    if (w.weaponClass == WeaponClass.BALLISTIC) wt += 1f
    if (w.missile != null) wt += 2f
    wt *= when (w.kind) {
        DamageKind.HIGH_EXPLOSIVE -> if (tg.facing) 0.5f else 2f
        DamageKind.KINETIC -> if (tg.facing) 2f else 1f
        DamageKind.FRAGMENTATION -> if (tg.facing) 0.25f else 1f
        else -> 1f
    }
    e.wt = wt
    e.score += wt
    if (t.phased && tg.flux < 0.97f) e.score -= wt * 2f
    if (e.uses && w.ammoPerSecond * 100f >= w.maxAmmo && e.ammo <= w.maxAmmo * 0.1f && e.ammo < 5) e.score -= wt
    val info = w.missile
    e.travel = 0f; e.dissGain = 0f
    if (info != null) {
        e.travel = (d71 - tg.r) / max(1f, info.maxSpeed + tg.closing)
        if (!tg.down) e.dissGain = (t.def?.dissipation ?: 0f) * e.travel * 0.5f
    }
    e.overkill = info != null && tg.hp * 2f < w.damage
    e.excess = 0f
    if (w.hint(WeaponHint.CONSERVE_FOR_ANTI_ARMOR)) {
        e.excess = tg.armorNow - when (a.ship.hullClass) {
            HullClass.FIGHTER -> 0f; HullClass.FRIGATE -> 75f; HullClass.DESTROYER -> 150f; HullClass.CRUISER -> 200f
            HullClass.CAPITAL -> 300f; else -> 100f
        }
        if (!e.overkill) e.overkill = info != null && w.damage * min(3, e.ammo) >= e.excess
    }
    val seed = tg.seed + 977L * (k + 1)
    atkHold(g, a, t, k, seed)
    atkRules(g, a, t, k, seed)
    // aim time (var8): the turret's turn to the target from where it points now, + a long cooldown
    var off = 0f
    if (!allNoAim) {
        val bearing = angleOf(t.body.x - mx, t.body.y - my)
        off = max(0f, abs(shortestRotation(a.body.facing + atkAngle(g, a, k), bearing)) - margin)
    }
    var aim = if (w.turnRate > 0f) off / w.turnRate else if (off > 0f) 3f else 0f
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
private fun VanillaSim.atkHold(g: Gun, a: Agent, t: Agent, k: Int, seed: Long) {
    val st = g.atk; val e = st.cur; val tg = st.tgt
    val ws = g.shooter.weapons; val w = ws[k]; val tdef = t.def!!
    val missile = w.missile != null
    val dnc = w.hint(WeaponHint.DO_NOT_CONSERVE)
    val antiArmor = w.hint(WeaponHint.CONSERVE_FOR_ANTI_ARMOR)
    val nonKin = w.kind != DamageKind.KINETIC
    val limited = missile && e.ammo <= e.conserveAt && !dnc && e.uses
    var shieldDmg = 0f
    val sm = inputs.rules.shieldMult[w.kind.ordinal]
    for (q in st.groups[st.cur.group]) if (g.volley.ammoLeft(q) != 0) shieldDmg += ws[q].damage * sm
    var hold = limited && nonKin && tg.shielded &&
        (tg.fluxAvail + e.dissGain) / max(0.01f, tdef.fluxPerDamage) > shieldDmg * 1.25f &&
        (tg.near || tg.inFront || (e.dist > 400f + tg.r && (tg.omni || e.dist > 500f + tg.r)))
    if (tg.noDefences && !tg.down) {
        val p = if (antiArmor || dnc) 0f else 0.8f
        if (roll01(seed, 3) < p) hold = true
    }
    if (antiArmor) {
        val x = (e.excess / max(tg.rating, 1f)).coerceIn(0f, 1f)
        if (roll01(seed, 4) < 0.9f - x * x) { hold = true; e.score -= e.wt * 2f }
    }
    val bare = 0.05f + a.flux() * 0.15f + (if (t.ship.isModule) 0.25f else 0f)
    if (limited && !antiArmor && nonKin && t.ord() <= 2 && tg.noDefences && roll01(seed, 5) > bare) hold = true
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
        val exposed = !tg.shielded || (t.venting() && tg.defenceless > 4f) || (tg.omni && tg.front) ||
            (tdef.shield == ShieldKind.FRONT && (tdef.shieldArc < 270f || t.stepper?.shieldUp != true))
        hold = !(roll01(seed, 7) > 0.33f && exposed)
    }
    if (missile && (tg.flux > 0.5f || !tg.facing) && w.strike) hold = false
    e.hold = hold
}

/**
 * The rules after the hold (AAM.java:1347-1578): big target (var100), use it (var101), the STRIKE lateral limit and
 * minimum distance, the frigate reserve and its opportunity, the kinetic hold, USE_LESS_VS_SHIELDS, one shot
 * (STRIKE fire-once, phase targets), the hold / inefficiency / STRIKE score branch, the high-flux bonus and the
 * kinetic shield bonus.
 */
private fun VanillaSim.atkRules(g: Gun, a: Agent, t: Agent, k: Int, seed: Long) {
    val st = g.atk; val e = st.cur; val tg = st.tgt
    val w = g.shooter.weapons[k]; val tdef = t.def!!
    val missile = w.missile != null
    val dnc = w.hint(WeaponHint.DO_NOT_CONSERVE)
    val kinetic = w.kind == DamageKind.KINETIC
    val frigate = t.ship.hullClass == HullClass.FRIGATE
    val limited = missile && e.ammo <= e.conserveAt && !dnc && e.uses
    val wt = e.wt
    var big = t.ord() >= 3 || tg.panic || t.ship.isModule || (w.vsFrigates && frigate)
    val hullLevel = (a.stepper?.hull ?: 1f) / max(1f, a.def?.maxHull ?: 1f)
    val defended = (a.def?.shield ?: ShieldKind.NONE) != ShieldKind.NONE || a.ship.isPhaseShip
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
    var lat = if (w.vsFrigates) 100f else 10f + when (t.ship.hullClass) { HullClass.CRUISER -> 30f; HullClass.CAPITAL -> 20f; else -> 0f }
    if (missile) lat = max(tg.r * 0.5f - tg.crossing * e.travel, lat)
    var minD = 125f
    if (w.hint(WeaponHint.GUIDED_POOR) || e.noAimLike) { lat = 10000f; minD = 10000f }
    if (t.ship.isModule) { lat = 100f; minD = 100f }
    var reserve = frigate && missile && e.ammo <= 10 && w.ammoPerSecond <= 0f && !dnc && !e.noAimLike && !t.ship.isModule
    var hold = e.hold
    if (useIt) { hold = false; reserve = false }
    var kinHold = kinetic && !useIt && limited && (!tg.near61 || (tg.slow64 && !tg.near62) || !tg.near)
    if (a.ord() < t.ord() && (roll01(seed, 12) < 0.1f + a.flux() * 0.9f || a.flux() - 0.15f > tg.flux)) kinHold = true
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
    if (useIt || !missile || (e.once && frigate && !reserve && !hold) || (!hold && (tg.crossing <= 50f || e.noAimLike))) {
        if (!w.hint(WeaponHint.FIRE_WHEN_INEFFICIENT) && tg.facing &&
            tdef.fluxPerDamage * tdef.shieldDamageTakenMult * inputs.rules.shieldMult[w.kind.ordinal] <
                0.5f * (w.fluxCost / max(1f, w.damage)) &&
            tg.flux - 0.2f < a.flux() && a.flux() > 0.4f && a.hard() + 0.1f < a.flux()) {
            inefficient = true; e.score -= wt * 2f
        } else if (reserve) e.score -= wt * 2f
        else if (!w.strike || (big && tg.crossing <= lat && e.dist >= 125f + tg.r * 0.5f)) {
            if (w.strike) e.score += wt + 4f
            else if (e.overkill && roll01(seed, 14) < 0.93f) e.score -= wt
        } else e.score -= wt * 2f
    } else e.score -= wt * 2f
    if (missile && (big || !w.strike) && !kinetic && !w.hint(WeaponHint.HEATSEEKER) && tg.shielded &&
        (tg.flux > 0.75f || (tg.down && tg.defenceless > e.travel + 1f)) && ((tg.near61 && !tg.slow64) || tg.near62)) {
        e.score += wt * 2f
        if (w.hint(WeaponHint.CONSERVE_FOR_ANTI_ARMOR)) e.score += wt * 4f
    }
    if (kinetic && tg.facing && (big || !w.strike) && missile && !w.hint(WeaponHint.ANTI_FTR) &&
        ((frigate && !reserve) || !kinHold)) {
        if (!inefficient) e.score += wt * 2f
    } else if (kinetic && !useIt && limited) e.score -= wt
    e.once1 = once
}

/**
 * Vanilla's flux-efficiency vote on a plan (AAM.java:2190-2318): passes for a shieldless or station-module shooter,
 * a target overloaded or venting, or a shield not covering us; else fails when the free flux less the group's shot
 * (energy-using weapons; an alternating group one of them) is under 3 % of the max, and otherwise each weapon votes
 * by size (S 1, M 3, L 7): against when the target's shield takes its damage at less flux than the weapon spends
 * (scaled by own flux: 0.75 + flux + soft - free - the target's fill + personality; no soft flux: 1 - 10 x free;
 * USE_LESS_VS_SHIELDS off a full magazine always against; FIRE_WHEN_INEFFICIENT always for).
 */
internal fun VanillaSim.atkFluxOk(g: Gun, a: Agent, t: Agent, gi: Int, time: Float): Boolean {
    val st = a.stepper ?: return true
    val def = a.def ?: return true
    if (a.ship.isModule || def.shield == ShieldKind.NONE) return true
    val tst = t.stepper ?: return true
    val tdef = t.def ?: return true
    if (t.down()) return true
    if (tdef.shield == ShieldKind.NONE || !tst.shieldUp) return true
    val face = if (tdef.shield == ShieldKind.OMNI && !t.omniNow.isNaN()) t.omniNow else t.body.facing + tdef.shieldOffset
    if (!inArc(face, tdef.shieldArc, t.body.x, t.body.y, a.body.x, a.body.y)) return true
    val ws = g.shooter.weapons; val ks = g.atk.groups[gi]
    val maxF = max(1f, st.maxFlux)
    val level = st.flux / maxF
    var shot = 0f; var n = 0
    for (k in ks) {
        val w = ws[k]
        if (w.disabledFor > time || g.volley.ammoLeft(k) == 0 || w.fluxCost <= 0f || w.hint(WeaponHint.NO_MANUAL_FIRE)) continue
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
        if (w.disabledFor > time || ammo == 0 || w.hint(WeaponHint.NO_MANUAL_FIRE)) continue
        val sw = when (w.size) { 1 -> 1f; 2 -> 3f; 3 -> 7f; else -> sizeWeight(w) }
        val eff = tdef.fluxPerDamage * tdef.shieldDamageTakenMult * inputs.rules.shieldMult[w.kind.ordinal]
        var cost = (w.fluxCost / max(1f, w.damage)) * f
        if (w.lessVsShields && ammo >= 0 && (ammo < w.maxAmmo || ammo <= 1)) cost = 100f
        vote += if (!w.hint(WeaponHint.FIRE_WHEN_INEFFICIENT) && eff < cost) -sw else sw
    }
    return vote >= 0f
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
    val cf = cos(Math.toRadians(me.facing.toDouble())).toFloat(); val sf = sin(Math.toRadians(me.facing.toDouble())).toFloat()
    for (k in g.regen) {
        val w = ws[k]
        val ammo = g.volley.ammoLeft(k)
        if (w.lessVsShields) {
            var covers = false
            val t = g.volley.targetOf(k)
            val e = if (t >= 0) ta[t].let { if (it >= 0) agents[it] else null } else null
            val st = e?.stepper
            val d = e?.def
            if (e != null && st != null && d != null && st.shieldUp && !e.ship.isFighter && d.shield != ShieldKind.NONE) {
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
        if (!g.regenOk[k]) g.hold[k] = true
        else if (k !in g.pd && k !in g.manual) g.hold[k] = false
    }
    g.volley.hold = g.hold
}

/** [g]'s targets' agent indices (-1: a fighter), built once ([Gun.targetAgent]). */
internal fun VanillaSim.targetAgents(g: Gun, agentById: Map<String, Agent>): IntArray =
    g.targetAgent ?: IntArray(g.targets.size) { agentById[g.targets[it].target.shipId]?.index ?: -1 }
        .also { g.targetAgent = it }

/**
 * Vanilla's friendly-fire danger (OO0O.java:411-520, RC7), per target of [g]'s ship [a], from its centre to the
 * target's: an allied non-fighter ship near the line blocks when 1 - its distance to the line / its danger radius
 * > 0.1. Danger radius: 1.1 x its radius (x0.8 with its shield down) + its speed (max of top speed and speed + 20)
 * x (0.75 x the flight time + the longest FF burst), flight = min(3, distance / (closing speed + projectile
 * speed)). Allies past the line's reach, over 100 degrees off it, or behind the target within 20 degrees don't count.
 * Simplified: ship centres for mounts, one projectile speed per ship.
 */
internal fun VanillaSim.lineOfFire(g: Gun, a: Agent, agentById: Map<String, Agent>) {
    val ta = targetAgents(g, agentById)
    val speed = (a.info?.projectileSpeed ?: 1000f).coerceAtLeast(100f)
    var burst = 0f
    for (w in g.shooter.weapons) if (w.friendlyFire && w.missile == null) burst = max(burst, burstTime(w))
    for (t in g.targets.indices) {
        g.blocked[t] = false
        val tk = ta[t]
        if (tk < 0) continue
        val tg = agents[tk]
        val dx = tg.body.x - a.body.x; val dy = tg.body.y - a.body.y
        val len = length(dx, dy)
        if (len < 1f) continue
        val closing = len - length(dx + tg.body.vx - a.body.vx, dy + tg.body.vy - a.body.vy)
        val flight = min(3f, len / max(1f, closing + speed))
        val lineAng = angleOf(dx, dy)
        val reachT = len + tg.ship.collisionRadius
        for (e in agents) {
            if (e.owner != a.owner || e === a || e === tg || !alive(e) || e.ship.isFighter) continue
            val eR = e.ship.collisionRadius
            val ex = e.body.x - a.body.x; val ey = e.body.y - a.body.y
            val de = length(ex, ey)
            val eSpeed = max(e.ship.maxSpeed, e.body.speed + 20f)
            if (de > len + eR + eSpeed * flight) continue
            val off = abs(shortestRotation(lineAng, angleOf(ex, ey)))
            if (off > 100f) continue
            if (!tg.phased && de > reachT + eR && off < 20f) continue
            var dangerR = eR * 1.1f
            if (e.stepper?.shieldUp != true) dangerR *= 0.8f
            dangerR += flight * eSpeed * 0.75f + burst * eSpeed
            val d = sqrt(Steer.segmentDist2(e.body.x, e.body.y, a.body.x, a.body.y, tg.body.x, tg.body.y))
            if (1f - d / dangerR > 0.1f) {
                g.blocked[t] = true
                SimDebug.ship?.let { pre -> if (a.id.startsWith(pre)) SimDebug.out("    lof %s -> %s blocked by %s (%s): %.0f su off the line, danger radius %.0f".format(
                    a.id.take(8), tg.id.take(8), e.id.take(8), e.ship.hullClass, d, dangerR)) }
                break
            }
        }
    }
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
            g.volley.autofireOn(k), g.hold[k], t >= 0 && g.blocked[t], g.force[k], w.slotAngle, w.arc, rel, g.volley.debugWeapon(k)))
    }
    SimDebug.out(sb.toString())
}
