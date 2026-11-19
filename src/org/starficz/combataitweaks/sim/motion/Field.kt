package org.starficz.combataitweaks.sim.motion

import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import org.starficz.combataitweaks.config.*
import org.starficz.combataitweaks.sim.model.*

// Pure: no game API, compiled into the unit tests with the rest of `sim`.

/**
 * Where a retreating ship goes (the user's design, 2026-11-16): it climbs a field, one step ahead at a time.
 *
 * - Pits: every enemy's gun reach (its longest gun plus both radii, plus [MARGIN]), deeper toward the enemy.
 * - Hills: being behind an ally against an enemy, i.e. some ally is closer to that enemy than this point. Enemies
 *   target their nearest ship, so that enemy shoots the ally first. Allied guns don't count; cover does.
 *   Only allies holding the line cover ([Ships.cover]): one backing off, venting or overloaded is falling back
 *   too, and ships retreating behind it pile up behind each other (the user, 2026-11-16).
 * - Each enemy counts by its size ([weight]). A faint pull away from the enemies breaks ties out of reach and cover.
 * - No further than the buffer ([beyondBuffer], the user, 2026-11-16): once, holding there for
 *   [Tuning.retreatBufferSeconds], no enemy ship could bring its guns to bear (its reach plus both radii plus how far
 *   it can close in that time, its mobility system included: [closing]), the ship holds there instead of falling back
 *   on. Fighters and missiles chasing it are no reason to retreat far behind the line.
 *
 * - No collisions (the user, 2026-11-16): a direction whose step (half way or at its end) comes within both radii plus
 *   [CLEARANCE] of another ship where that ship will be (its velocity carried on), wrecks included, is blocked; the
 *   best unblocked direction wins (all blocked: the least overlap). CAT's retreat overrides vanilla's own avoidance.
 *   A damaged ship (hull under [Tuning.retreatSpaceBelowHull]) keeps its death explosion's radius from its allies
 *   instead (the user, 2026-11-16: hiding behind allies is fine, but not close enough to take them with it).
 *
 * The same function moves the ship in the fleet forecast ([World.fleet]) and in the game, so the plan forecasts the
 * retreat that is flown.
 */
object RetreatField {
    /** Directions tried each step. */
    const val HEADINGS = 16
    /** Extra distance beyond an enemy's reach that still counts as inside it. */
    const val MARGIN = 200f
    /** Distance behind the covering ally over which the cover ramps to full. */
    const val COVER_RAMP = 300f
    /** Lookahead: how far ahead each direction is tried, in seconds at the ship's top speed (at least [MIN_STEP]). */
    const val LOOKAHEAD = 1f
    const val MIN_STEP = 100f
    /** Gap kept between hulls when retreating past other ships. */
    const val CLEARANCE = 50f

    /** How much a ship counts, by size: a capital is a bigger threat (and cover) than a frigate. */
    fun weight(c: HullClass): Float = when (c) {
        HullClass.FRIGATE -> 1f
        HullClass.DESTROYER -> 2f
        HullClass.CRUISER -> 3f
        HullClass.CAPITAL -> 4f
        HullClass.FIGHTER -> 0f
        HullClass.OTHER -> 1f
    }

    /** The ships the field is made of: positions, owners, gun reach plus radius, weight (0: left out). */
    class Ships(val n: Int) {
        val x = FloatArray(n)
        val y = FloatArray(n)
        val owner = IntArray(n)
        val reach = FloatArray(n)
        val weight = FloatArray(n)
        /** Velocity and collision radius, for collision avoidance (every ship and wreck, weight 0 for wrecks). */
        val vx = FloatArray(n)
        val vy = FloatArray(n)
        val radius = FloatArray(n)
        /** Hull left (0..1) and death explosion radius, for the damaged ships' spacing. */
        val hullLevel = FloatArray(n) { 1f }
        val explosion = FloatArray(n)
        /** How far the ship can close on a still point within the retreat buffer ([closing]). */
        val closing = FloatArray(n)
        /** Whether the ship covers its allies: holding the line, not backing off, venting or overloaded. */
        val cover = BooleanArray(n) { true }
    }

    /** The field's value at (px, py) for ship [self] of [s] (higher is safer). */
    fun value(s: Ships, self: Int, px: Float, py: Float, selfRadius: Float): Float =
        value(s, self, px, py, selfRadius, coverDistances(s, self))

    /**
     * Per enemy: the distance from it to the nearest covering ally of ship [self] (not [self]), NaN when there is none
     * (or it isn't an enemy). It doesn't depend on the point tried, so [heading] works it out once for all directions.
     */
    private fun coverDistances(s: Ships, self: Int): FloatArray {
        val own = s.owner[self]
        val out = FloatArray(s.n) { Float.NaN }
        for (e in 0 until s.n) {
            if (s.weight[e] <= 0f || s.owner[e] == own) continue
            var nearestAlly = Float.MAX_VALUE
            for (a in 0 until s.n) {
                if (a == self || s.owner[a] != own || s.weight[a] <= 0f || !s.cover[a]) continue
                val ax = s.x[a] - s.x[e]; val ay = s.y[a] - s.y[e]
                nearestAlly = min(nearestAlly, ax * ax + ay * ay)
            }
            if (nearestAlly < Float.MAX_VALUE) out[e] = sqrt(nearestAlly)
        }
        return out
    }

    /**
     * Per enemy: a squared distance (with a 1% margin) beyond which [value]'s terms for it are all at their far limits:
     * out of its reach, fully covered when an ally covers, the tie pull capped. +Inf: none (never skipped).
     */
    private fun farLimits(s: Ships, self: Int, selfRadius: Float, cover: FloatArray): FloatArray {
        val own = s.owner[self]
        val out = FloatArray(s.n) { Float.POSITIVE_INFINITY }
        for (e in 0 until s.n) {
            if (s.weight[e] <= 0f || s.owner[e] == own) continue
            val r = s.reach[e] + selfRadius + MARGIN
            var m = max(r, 4000f)
            val ally = cover[e]
            if (!ally.isNaN()) m = max(m, ally + COVER_RAMP)
            if (!(m > 0f) || m.isInfinite()) continue
            val t = m * 1.01f
            out[e] = t * t
        }
        return out
    }

    private fun value(s: Ships, self: Int, px: Float, py: Float, selfRadius: Float, cover: FloatArray,
                      far: FloatArray? = null): Float {
        val own = s.owner[self]
        var v = 0f
        for (e in 0 until s.n) {
            val we = s.weight[e]
            if (we <= 0f || s.owner[e] == own) continue
            val dx = px - s.x[e]; val dy = py - s.y[e]
            val d2 = dx * dx + dy * dy
            if (far != null && d2 >= far[e]) {
                // far out (perf: no sqrt): the same sums as below at their limits, in the same order
                if (!cover[e].isNaN()) v += we * 1f
                v += we * 1e-4f * 4000f
                continue
            }
            val d = sqrt(d2)
            val r = s.reach[e] + selfRadius + MARGIN
            if (d < r) v -= we * (r - d) / max(r, 1f)
            // cover: an ally (not this ship) closer to this enemy than the point
            val ally = cover[e]
            if (!ally.isNaN()) {
                val behind = d - ally
                if (behind > 0f) v += we * min(1f, behind / COVER_RAMP)
            }
            v += we * 1e-4f * min(d, 4000f)
        }
        return v
    }

    /**
     * How deep ship [self]'s step (dx, dy) over [LOOKAHEAD] runs into another ship's keep-out (both radii plus
     * [CLEARANCE]), checked half way and at the end against where that ship will be then; 0 when clear.
     */
    fun overlap(s: Ships, self: Int, dx: Float, dy: Float, selfRadius: Float): Float {
        var worst = 0f
        val damaged = s.hullLevel[self] < Tuning.retreatSpaceBelowHull && s.explosion[self] > 0f
        for (a in 0 until s.n) {
            if (a == self) continue
            var keep = selfRadius + s.radius[a] + CLEARANCE
            // damaged: its death explosion's reach from every ally (the explosion is measured from its centre)
            if (damaged && s.owner[a] == s.owner[self] && s.weight[a] > 0f) keep = max(keep, s.explosion[self] + s.radius[a])
            // squared distances this far out have a sqrt over keep (sqrt is monotonic): no sqrt for far ships (perf)
            val far2 = keep * keep * 1.01f
            for (f in HALF_AND_END) {
                val ox = s.x[a] + s.vx[a] * LOOKAHEAD * f - (s.x[self] + dx * f)
                val oy = s.y[a] + s.vy[a] * LOOKAHEAD * f - (s.y[self] + dy * f)
                val d2 = ox * ox + oy * oy
                if (keep > 0f && d2 >= far2) continue
                val d = sqrt(d2)
                if (d < keep) worst = max(worst, keep - d)
            }
        }
        return worst
    }

    private val HALF_AND_END = floatArrayOf(0.5f, 1f)

    /**
     * How far a ship with top speed [speed] and mobility system [sys] can close on a still point in [seconds]: top
     * speed throughout (no time lost accelerating: the enemy's best case), plus its system if it is on or ready within
     * the time (the speed increase over its active time left in the window, and its burst distance).
     */
    fun closing(speed: Float, sys: SystemInfo?, seconds: Float): Float {
        var d = speed * seconds
        if (sys != null) {
            val on = sys.activeLeft > 0f
            val start = if (on) 0f else sys.readyIn
            if (start < seconds) {
                val active = if (on) sys.activeLeft else sys.activeTime
                d += sys.activeSpeedIncrease * min(active, seconds - start) + sys.burstPotential
            }
        }
        return d
    }

    /**
     * Whether ship [self] of [s] is beyond every enemy ship's reach plus how far it can close within the buffer
     * ([Ships.closing]): holding here for the buffer, nothing could fire on it. False when the buffer is off (0) or
     * there are no enemies.
     */
    fun beyondBuffer(s: Ships, self: Int, selfRadius: Float, bufferSeconds: Float = Tuning.retreatBufferSeconds): Boolean {
        if (bufferSeconds <= 0f) return false
        val own = s.owner[self]
        var any = false
        for (e in 0 until s.n) {
            if (s.weight[e] <= 0f || s.owner[e] == own) continue
            any = true
            val dx = s.x[self] - s.x[e]; val dy = s.y[self] - s.y[e]
            val safe = s.reach[e] + selfRadius + s.closing[e]
            if (dx * dx + dy * dy < safe * safe) return false
        }
        return any
    }

    /**
     * The direction (unit x, y) ship [self] of [s] retreats in: the best of [HEADINGS] directions, each tried one
     * [LOOKAHEAD] ahead at [speed]. Null when there's no enemy in the field.
     */
    fun heading(s: Ships, self: Int, speed: Float, selfRadius: Float): FloatArray? {
        if ((0 until s.n).none { s.weight[it] > 0f && s.owner[it] != s.owner[self] }) return null
        val step = max(MIN_STEP, speed * LOOKAHEAD)
        var best = -Float.MAX_VALUE
        var bestOverlap = Float.MAX_VALUE
        var bx = 0f; var by = 0f
        val cover = coverDistances(s, self)
        val far = farLimits(s, self, selfRadius, cover)
        for (k in 0 until HEADINGS) {
            val ux = HEADING_X[k]; val uy = HEADING_Y[k]
            val overlap = overlap(s, self, ux * step, uy * step, selfRadius)
            // a blocked direction is ranked by its overlap alone: its value is only kept (perf: not worked out
            // for every blocked direction)
            val blocked = overlap > 0f
            var v = if (blocked) 0f else value(s, self, s.x[self] + ux * step, s.y[self] + uy * step, selfRadius, cover, far)
            // unblocked directions first; among blocked ones (all of them), the least overlap
            val better = when {
                overlap <= 0f && bestOverlap > 0f -> true
                overlap > 0f && bestOverlap <= 0f -> false
                overlap > 0f -> overlap < bestOverlap
                else -> v > best
            }
            if (better) {
                if (blocked) v = value(s, self, s.x[self] + ux * step, s.y[self] + uy * step, selfRadius, cover, far)
                best = v; bestOverlap = overlap; bx = ux; by = uy
            }
        }
        return floatArrayOf(bx, by)
    }

    // the directions [heading] tries, as it computed them per call
    private val HEADING_X = FloatArray(HEADINGS) { k -> cos(k * (2.0 * Math.PI / HEADINGS)).toFloat() }
    private val HEADING_Y = FloatArray(HEADINGS) { k -> sin(k * (2.0 * Math.PI / HEADINGS)).toFloat() }
}
