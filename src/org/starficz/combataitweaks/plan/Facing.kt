package org.starficz.combataitweaks.plan

// Pure: no game API. The sim fills a [FacingShip] from its agent, the frame AI from the live ship; both call [Facing].

import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.sim.shortestRotation
import org.starficz.combataitweaks.sim.normalizeAngle
import org.starficz.combataitweaks.sim.weapons.leadTime

/**
 * One ship's facing inputs ([Facing.choose]): its weapons (non-PD, aimable), its shield, its turning and the fire that
 * reaches it by bearing, plus the choice's state (the hysteresis). Index-based so a sim step allocates nothing.
 */
class FacingShip(capacity: Int, threatCapacity: Int) {
    /** Weapons: slot centre (ship-local deg), arc, sustained dps, projectile speed (0: hitscan), turret deg/s, range. */
    var n = 0
        private set
    val slot = FloatArray(capacity)
    val arc = FloatArray(capacity)
    val dps = FloatArray(capacity)
    val speed = FloatArray(capacity)
    val turn = FloatArray(capacity)
    val range = FloatArray(capacity)
    /** Sum of [dps]. */
    var totalDps = 0f
        private set

    /** A front shield (its centre is the facing + [shieldOffset]): the only kind whose cover the facing sets. */
    var frontShield = false
    var shieldArc = 0f
    var shieldOffset = 0f
    var radius = 0f
    /** Degrees per second, and per second squared. */
    var maxTurnRate = 0f
    var turnAccel = 0f

    /** Fire reaching the ship: each source's bearing from the ship (deg) and its dps. */
    var nThreat = 0
        private set
    val threatBearing = FloatArray(threatCapacity)
    val threatDps = FloatArray(threatCapacity)

    /** The last choice as an offset from the target's bearing (NaN: none yet): kept unless another is clearly better. */
    var offset = Float.NaN
    /** The target the [offset] was chosen for (-1: none): a new target drops the hysteresis. */
    var forTarget = -1
    /** The goal facing mode the [offset] was chosen under ([GoalFacing]; -2 none yet): a new mode drops the hysteresis. */
    var mode = -2

    fun clearWeapons() { n = 0; totalDps = 0f }

    fun addWeapon(slot: Float, arc: Float, dps: Float, speed: Float, turn: Float, range: Float) {
        if (n >= this.slot.size || dps <= 0f) return
        this.slot[n] = slot; this.arc[n] = arc; this.dps[n] = dps; this.speed[n] = speed; this.turn[n] = turn
        this.range[n] = range
        totalDps += dps
        n++
    }

    fun clearThreats() { nThreat = 0 }

    fun addThreat(bearing: Float, dps: Float) {
        if (nThreat >= threatBearing.size || dps <= 0f) return
        threatBearing[nThreat] = bearing; threatDps[nThreat] = dps; nThreat++
    }

    /** Scratch: each weapon's lead bearing on the target this choice (world deg). */
    internal val lead = FloatArray(capacity)
    internal val inRange = BooleanArray(capacity)
}

/**
 * CAT's facing (docs: the 2026-11-20 facing plan; [Tuning.catFacing]): which way a ship points, as a scored choice like
 * [Steer]'s velocity. Candidate headings (every [Tuning.facingStep] deg around the target's bearing, each hardpoint's
 * exact lead aim, the heading that centres a front shield on the incoming fire and two between that and the best
 * weapon heading, the current facing and the last choice) are scored by their worth over the next [Tuning.facingWindow]
 * seconds: while the ship turns there it keeps its current heading's worth, then the new one's. A heading's worth is
 *
 *  - the weapons' dps on the plan target: a weapon counts when the bearing to its lead point (the sim's gunnery lead,
 *    [leadTime], at the weapon's projectile speed: hardpoint ships aim the nose at the intercept point) is inside its
 *    arc, widened by the target's angular size; a turret by the time it takes to slew there from its slot centre
 *    (1 - slew / window); only weapons in range count when any is, else all (pre-aim while closing);
 *  - less [Tuning.facingShield] x the incoming dps outside a front shield's arc centred there (omni shields turn on
 *    their own, shieldless and phase ships have none: the term is 0 for them, the user, 2026-11-20).
 *
 * The last choice (kept as an offset from the target's bearing, so it follows the target) wins unless another
 * candidate beats it by [Tuning.facingStick] x the ship's total dps: no thrash between near-equal headings.
 */
object Facing {
    /**
     * The heading (world deg) [s] should turn to, at ([x], [y]) moving ([vx], [vy]) facing [facing], for the target
     * [target] (an id the caller keeps stable) at ([tx], [ty]) moving ([tvx], [tvy]) with radius [tr]. Updates the
     * ship's hysteresis state.
     */
    fun choose(s: FacingShip, x: Float, y: Float, vx: Float, vy: Float, facing: Float,
               target: Int, tx: Float, ty: Float, tvx: Float, tvy: Float, tr: Float): Float {
        val dx = tx - x; val dy = ty - y
        val dist = max(1f, sqrt(dx * dx + dy * dy))
        val bearing = deg(atan2(dy, dx))
        prepare(s, dx, dy, dist, tvx - vx, tvy - vy, tr)
        val tol = deg(atan(0.75f * tr / dist))
        if (s.forTarget != target) { s.offset = Float.NaN; s.forTarget = target }
        val now = worth(s, facing, tol)
        // candidates: the last choice first (it holds unless beaten by the stick), then the rest
        val stick = Tuning.facingStick * max(1f, s.totalDps)
        var best = Float.NaN; var bestScore = -Float.MAX_VALUE
        if (!s.offset.isNaN()) { best = normalizeAngle(bearing + s.offset); bestScore = score(s, best, facing, now, tol) + stick }
        fun consider(h: Float) {
            val sc = score(s, h, facing, now, tol)
            if (sc > bestScore + 1e-3f) { bestScore = sc; best = normalizeAngle(h) }
        }
        consider(facing)
        val step = max(1f, Tuning.facingStep)
        var o = -180f
        var bestOff = bearing; var bestOffWorth = -Float.MAX_VALUE
        while (o < 180f) {
            val h = bearing + o
            consider(h)
            val w = offense(s, h, tol)
            if (w > bestOffWorth) { bestOffWorth = w; bestOff = h }
            o += step
        }
        // each narrow weapon's exact aim at its lead point (hardpoints: the nose on the intercept point)
        for (k in 0 until s.n) if (s.arc[k] < step) consider(s.lead[k] - s.slot[k])
        // the front shield centred on the incoming fire, and between that and the best weapon heading
        if (s.frontShield && s.nThreat > 0) {
            val c = threatCentre(s) - s.shieldOffset
            consider(c)
            val d = shortestRotation(c, bestOff)
            consider(c + d / 3f); consider(c + 2f * d / 3f)
        }
        s.offset = shortestRotation(bearing, best)
        return best
    }

    /** [choose]'s held heading between re-choices: the target's bearing + the last offset (NaN: none chosen yet). */
    fun held(s: FacingShip, x: Float, y: Float, tx: Float, ty: Float): Float =
        if (s.offset.isNaN()) Float.NaN else normalizeAngle(deg(atan2(ty - y, tx - x)) + s.offset)

    /** A heading's worth over the window: the current heading's until the turn there ends, then its own. */
    private fun score(s: FacingShip, h: Float, facing: Float, now: Float, tol: Float): Float {
        val window = max(0.1f, Tuning.facingWindow)
        val t = min(window, turnTime(abs(shortestRotation(facing, h)), s.maxTurnRate, s.turnAccel))
        return now * (t / window) + worth(s, h, tol) * (1f - t / window)
    }

    /** Weapons on the target at heading [h], less the front shield's exposure there. */
    internal fun worth(s: FacingShip, h: Float, tol: Float): Float = offense(s, h, tol) - Tuning.facingShield * exposed(s, h)

    /** The dps on the target at heading [h] ([prepare] first): see [Facing]. */
    internal fun offense(s: FacingShip, h: Float, tol: Float): Float {
        var any = false
        for (k in 0 until s.n) if (s.inRange[k]) { any = true; break }
        val window = max(0.1f, Tuning.facingWindow)
        var sum = 0f
        for (k in 0 until s.n) {
            if (any && !s.inRange[k]) continue
            val local = shortestRotation(h, s.lead[k])
            val off = abs(shortestRotation(s.slot[k], local))
            if (off > s.arc[k] / 2f + tol) continue
            val slew = if (s.turn[k] > 0f) min(off, s.arc[k] / 2f) / s.turn[k] else 0f
            sum += s.dps[k] * (1f - min(1f, slew / window))
        }
        return sum
    }

    /** Incoming dps outside a front shield's arc centred at heading [h] + its offset (0 without a front shield). */
    internal fun exposed(s: FacingShip, h: Float): Float {
        if (!s.frontShield) return 0f
        val centre = h + s.shieldOffset
        var sum = 0f
        for (k in 0 until s.nThreat) if (abs(shortestRotation(centre, s.threatBearing[k])) > s.shieldArc / 2f) sum += s.threatDps[k]
        return sum
    }

    /** The dps-weighted mean bearing of the incoming fire. */
    internal fun threatCentre(s: FacingShip): Float {
        var cx = 0f; var cy = 0f
        for (k in 0 until s.nThreat) {
            val r = Math.toRadians(s.threatBearing[k].toDouble())
            cx += cos(r).toFloat() * s.threatDps[k]; cy += sin(r).toFloat() * s.threatDps[k]
        }
        return deg(atan2(cy, cx))
    }

    /**
     * Each weapon's bearing to its lead point and whether the target is in its range: the sim's gunnery lead
     * ([leadTime]) at a true lead (accuracy 1), the gap less 0.75 x the radii, at the weapon's projectile speed.
     */
    private fun prepare(s: FacingShip, dx: Float, dy: Float, dist: Float, rvx: Float, rvy: Float, tr: Float) {
        val gap = max(0f, dist - 0.75f * (s.radius + tr))
        val closing = -(dx * rvx + dy * rvy) / dist
        for (k in 0 until s.n) {
            val sp = s.speed[k]
            val t = if (sp <= 0f) 0f else leadTime(gap, closing, sp, 1f)
            s.lead[k] = deg(atan2(dy + rvy * t, dx + rvx * t))
            s.inRange[k] = dist - tr <= s.range[k]
        }
    }

    /** Seconds to turn [angle] deg from rest at [accel] deg/s^2 up to [maxRate] deg/s, stopping there. */
    fun turnTime(angle: Float, maxRate: Float, accel: Float): Float {
        if (angle <= 0f) return 0f
        if (maxRate <= 0f || accel <= 0f) return Float.MAX_VALUE
        // accelerate to the cap and brake at the same rate: the cap is reached when angle >= rate^2 / accel
        return if (angle < maxRate * maxRate / accel) 2f * sqrt(angle / accel) else angle / maxRate + maxRate / accel
    }

    /**
     * The turn command toward [desired] this frame, as vanilla's facing controller gives it (N.java:1268-1299, RC4;
     * translation of obfuscated code): where the ship would stop if it braked now ([turnDecel]) is more than 1 deg off
     * [desired]: turn toward it (away from it when it would overshoot). 1: TURN_LEFT (facing grows), -1: TURN_RIGHT, 0:
     * none (the engine brakes the rotation itself).
     */
    fun turnCommand(facing: Float, angVel: Float, turnDecel: Float, desired: Float): Int {
        val w = abs(angVel)
        val tStop = if (turnDecel > 0f) w / turnDecel else 0f
        val stop = w * tStop - 0.5f * turnDecel * tStop * tStop
        val stopAt = facing + Math.signum(angVel) * stop
        if (abs(shortestRotation(stopAt, desired)) <= 1f) return 0
        var need = shortestRotation(facing, desired)
        if (Math.signum(angVel) == Math.signum(need) && stop > abs(need)) need = -need
        return if (need < 0f) -1 else 1
    }

    private fun deg(rad: Float): Float = Math.toDegrees(rad.toDouble()).toFloat()
}
