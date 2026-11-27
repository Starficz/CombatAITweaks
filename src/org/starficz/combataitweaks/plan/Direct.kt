package org.starficz.combataitweaks.plan

// Pure: no game API. The executor's rules (controller #4, docs/oracle-design.md §4 draft 3, brief A), shared by the
// sim's CatSteering and the game's FrameAI so both fly a [DirectAction] the same way.

import org.starficz.combataitweaks.config.DirectTuning
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

private fun norm180(a: Float): Float { var x = a % 360f; if (x >= 180f) x -= 360f; if (x < -180f) x += 360f; return x }

/**
 * The best-dps angle (§4.2, brief assumption 3): the offset from the nose that puts the most dps of the ship's non-PD,
 * non-missile weapons on a target, from their arcs (the user). A weapon covers the closed arc slot ± arc/2 (360: all
 * round). Ties (the user): the centre of the widest arc at the best level. Computed once per ship per battle; the sim
 * and the game call this with the same weapons.
 */
object BestDps {
    class Result(val offset: Float, val width: Float, val dps: Float)

    fun of(n: Int, slotAngle: FloatArray, arc: FloatArray, dps: FloatArray): Result {
        var base = 0f
        val lo = FloatArray(n); val hi = FloatArray(n); val w = FloatArray(n)
        var m = 0
        for (k in 0 until n) {
            if (dps[k] <= 0f) continue
            if (arc[k] >= 360f) { base += dps[k]; continue }
            lo[m] = norm180(slotAngle[k] - arc[k] / 2f); hi[m] = norm180(slotAngle[k] + arc[k] / 2f); w[m] = dps[k]; m++
        }
        if (m == 0) return Result(0f, 360f, base)
        // the boundaries round the circle, sorted, unique
        val b = FloatArray(2 * m)
        for (j in 0 until m) { b[2 * j] = lo[j]; b[2 * j + 1] = hi[j] }
        b.sort()
        var u = 0
        for (j in b.indices) if (u == 0 || b[j] - b[u - 1] > 1e-4f) b[u++] = b[j]
        // elements: point b[i] (even 2i), then the open gap (b[i], b[i+1]) (odd 2i+1); the last gap wraps
        val ne = 2 * u
        val level = FloatArray(ne); val start = FloatArray(ne); val len = FloatArray(ne)
        for (i in 0 until u) {
            val next = if (i + 1 < u) b[i + 1] else b[0] + 360f
            level[2 * i] = base + cover(b[i], m, lo, hi, w); start[2 * i] = b[i]; len[2 * i] = 0f
            val mid = (b[i] + next) / 2f
            level[2 * i + 1] = base + cover(norm180(mid), m, lo, hi, w); start[2 * i + 1] = b[i]; len[2 * i + 1] = next - b[i]
        }
        var best = Float.NEGATIVE_INFINITY
        for (e in 0 until ne) if (level[e] > best) best = level[e]
        val atBest = BooleanArray(ne) { abs(level[it] - best) <= 1e-3f }
        if (atBest.all { it }) return Result(0f, 360f, best)
        // runs of best elements, circularly, from an element that isn't at the best level
        var first = 0
        while (atBest[first]) first++
        var bestW = -1f; var bestC = 0f
        var e = 0
        while (e < ne) {
            val idx = (first + e) % ne
            if (!atBest[idx]) { e++; continue }
            val s = start[idx]
            var width = 0f
            var f = e
            while (f < ne && atBest[(first + f) % ne]) { width += len[(first + f) % ne]; f++ }
            if (width > bestW + 1e-4f) { bestW = width; bestC = norm180(s + width / 2f) }
            e = f
        }
        return Result(bestC, bestW, best)
    }

    private fun cover(a: Float, m: Int, lo: FloatArray, hi: FloatArray, w: FloatArray): Float {
        var s = 0f
        for (j in 0 until m) {
            val inside = if (lo[j] <= hi[j]) a >= lo[j] - 1e-4f && a <= hi[j] + 1e-4f else a >= lo[j] - 1e-4f || a <= hi[j] + 1e-4f
            if (inside) s += w[j]
        }
        return s
    }
}

/**
 * The facing rule (§4.2, the user's answers 2026-11-27): which way the nose points, given the best-dps [offset].
 * - no enemy in range: the focus target at the best-dps angle;
 * - 1 in range: it, at the best-dps angle;
 * - 2 or more spanning less than [spreadArc] (the front shield's arc; no front shield: the best-dps arc's width): the
 *   middle of their span;
 * - wider: [Cover] LEFT puts the span's left end (counter-clockwise, seen from the ship) at the arc's left edge, RIGHT
 *   the right end at the right edge, MIDDLE the middle.
 * The aim direction is where the best-dps angle points; the nose heading is that less [offset]. NaN: nothing to face.
 */
object DirectFacing {
    fun heading(sx: Float, sy: Float, offset: Float, spreadArc: Float, n: Int, ex: FloatArray, ey: FloatArray,
                inRange: BooleanArray, focusX: Float, focusY: Float, cover: Cover, scratch: FloatArray): Float {
        var c = 0
        for (k in 0 until n) if (inRange[k]) scratch[c++] = bearing(sx, sy, ex[k], ey[k])
        val aim = when (c) {
            0 -> if (focusX.isNaN()) return Float.NaN else bearing(sx, sy, focusX, focusY)
            1 -> scratch[0]
            else -> spanAim(scratch, c, spreadArc, cover)
        }
        return norm180(aim - offset)
    }

    /** The aim over [c] bearings in [b] (sorted in place): the smallest arc holding them all, then the cover rule. */
    fun spanAim(b: FloatArray, c: Int, spreadArc: Float, cover: Cover): Float {
        java.util.Arrays.sort(b, 0, c)
        // the largest gap between neighbours (circular): the span is the rest, starting after it
        var gap = b[0] + 360f - b[c - 1]; var startIdx = 0
        for (k in 1 until c) { val g = b[k] - b[k - 1]; if (g > gap) { gap = g; startIdx = k } }
        val span = 360f - gap
        val right = b[startIdx]
        val left = right + span
        val middle = right + span / 2f
        if (span < spreadArc) return norm180(middle)
        return norm180(when (cover) {
            Cover.LEFT -> left - spreadArc / 2f
            Cover.RIGHT -> right + spreadArc / 2f
            Cover.MIDDLE -> middle
        })
    }

    /** In range for the facing rule (brief assumption 4): centre distance within range + both radii - the buffer. */
    fun inRange(dist: Float, range: Float, selfRadius: Float, radius: Float): Boolean =
        dist <= range + selfRadius + radius - DirectTuning.directRangeBuffer

    fun bearing(sx: Float, sy: Float, x: Float, y: Float): Float = Math.toDegrees(atan2((y - sy).toDouble(), (x - sx).toDouble())).toFloat()
}

/**
 * Exact thrust angles (the user, 2026-11-27): a [MoveDir] is a true angle off the nose; the engines give forward
 * (acceleration), backwards (deceleration) and strafe (acceleration x the hull's strafe factor) at full strength only,
 * so the controller modulates them over frames (duty cycles) so the time-averaged acceleration points at the angle.
 * [duty]: the duty on each axis (the axis that limits runs at 1, the other at the share that sets the angle). The game
 * turns the duties into per-frame commands ([frame], a sigma-delta on frame time); the sim, stepping 0.05 s, applies the
 * duty-weighted acceleration ([accel]): the same average.
 */
object ThrustPwm {
    /** Into [out]: [0] the longitudinal duty (+ forward, - backwards), [1] the lateral (+ left, - right), each in -1..1. */
    fun duty(angle: Float, accel: Float, decel: Float, strafe: Float, out: FloatArray) {
        val r = Math.toRadians(angle.toDouble())
        val c = cos(r).toFloat(); val s = sin(r).toFloat()
        val lonMax = if (c >= 0f) accel else decel
        val latMax = accel * strafe
        if (abs(c) < 1e-4f || lonMax <= 0f) { out[0] = 0f; out[1] = if (s >= 0f) 1f else -1f; return }
        if (abs(s) < 1e-4f || latMax <= 0f) { out[0] = if (c >= 0f) 1f else -1f; out[1] = 0f; return }
        val rl = abs(c) / lonMax; val rt = abs(s) / latMax
        val m = max(rl, rt)
        out[0] = Math.copySign(rl / m, c); out[1] = Math.copySign(rt / m, s)
    }

    /** The time-averaged acceleration in the world frame (into [out]) for [duty] at [facing] (the sim's step). */
    fun accel(duty: FloatArray, facing: Float, accel: Float, decel: Float, strafe: Float, out: FloatArray) {
        val r = Math.toRadians(facing.toDouble())
        val fx = cos(r).toFloat(); val fy = sin(r).toFloat()
        val lon = duty[0] * if (duty[0] >= 0f) accel else decel
        val lat = duty[1] * accel * strafe
        out[0] = fx * lon - fy * lat; out[1] = fy * lon + fx * lat
    }

    /** Per-axis accumulators of the modulation (one per ship). */
    class State { var lon = 0f; var lat = 0f; fun reset() { lon = 0f; lat = 0f } }

    /**
     * This frame's engine commands ([Thrust] bits) for [duty] over a frame of [dt] s: each axis fires when its
     * accumulated on-time is ahead of the frame time it has had (a sigma-delta), so the long-run share is the duty.
     */
    fun frame(st: State, duty: FloatArray, dt: Float): Int {
        var bits = 0
        st.lon += abs(duty[0]) * dt
        if (st.lon > 0f && duty[0] != 0f) { bits = bits or if (duty[0] > 0f) Thrust.ACCELERATE else Thrust.BACKWARDS; st.lon -= dt }
        st.lat += abs(duty[1]) * dt
        if (st.lat > 0f && duty[1] != 0f) { bits = bits or if (duty[1] > 0f) Thrust.LEFT else Thrust.RIGHT; st.lat -= dt }
        return bits
    }
}

/**
 * The fire roles a CAT ship's weapons are regrouped into once (the user, 2026-11-27):
 * - 1 [ALWAYS]: point defense and flux-free non-PD guns (always on autofire; PD-capable guns such as the heavy
 *   machine gun count as guns);
 * - 2 [EFFICIENT]: flux-using guns efficient against the enemy fleet's mean shield (or hull, no shielded enemy);
 * - 3 [INEFFICIENT]: the other flux-using guns;
 * - 4 [MISSILE]: missiles, never on autofire, fired only by launch commands.
 * Stances: ALL = 1 + 2 + 3, EFFICIENT = 1 + 2, HOLD = 1.
 */
enum class FireRole {
    ALWAYS, EFFICIENT, INEFFICIENT, MISSILE;

    /** On autofire under [stance]. */
    fun on(stance: FireStance): Boolean = when (this) {
        ALWAYS -> true
        EFFICIENT -> stance != FireStance.HOLD
        INEFFICIENT -> stance == FireStance.ALL
        MISSILE -> false
    }
}

/**
 * The enemy fleet's mean shield, per damage kind (the hosts' kind order: kinetic, high explosive, fragmentation,
 * energy, other) and delivery (projectile, beam, missile): the enemy shield flux per point of damage, each shielded
 * enemy's damage-type shield multiplier x its shield damage-taken stats for the kind, the delivery and shields x its
 * shield's flux per damage, averaged over the shielded enemies (unweighted). [shielded] 0: no shielded enemy (the hull
 * rule decides).
 */
class FleetShield {
    val flux = FloatArray(KINDS * DELIVERIES)
    var shielded = 0
        private set

    /** Adds one shielded enemy. [kindMult]: the damage type's shield multiplier x its kind taken mult, per kind. */
    fun add(kindMult: FloatArray, deliveryMult: FloatArray, takenMult: Float, fluxPerDamage: Float) {
        for (k in 0 until KINDS) for (d in 0 until DELIVERIES)
            flux[k * DELIVERIES + d] += kindMult[k] * deliveryMult[d] * takenMult * fluxPerDamage
        shielded++
    }

    /** The mean shield flux per damage for [kind] and [delivery] (NaN: no shielded enemy). */
    fun mean(kind: Int, delivery: Int): Float = if (shielded == 0) Float.NaN else flux[kind * DELIVERIES + delivery] / shielded

    companion object {
        const val KINDS = 5
        const val DELIVERIES = 3
        const val PROJECTILE = 0
        const val BEAM = 1
        const val MISSILE = 2
    }
}

object FireRoles {
    /**
     * A weapon's role. [pd]: point defense (the hosts' PD test: PD or PD_ONLY, not PD_ALSO, not STRIKE); [missile]: it
     * fires missiles; [fluxCost]: flux to fire (0: flux-free); [specFluxPerDam]: its spec's flux per damage (<= 0
     * unknown: efficient); [kind], [delivery]: as [FleetShield].
     */
    fun of(pd: Boolean, missile: Boolean, fluxCost: Float, specFluxPerDam: Float, kind: Int, delivery: Int, fleet: FleetShield): FireRole = when {
        missile -> FireRole.MISSILE
        pd || fluxCost <= 0f -> FireRole.ALWAYS
        efficient(specFluxPerDam, kind, delivery, fleet) -> FireRole.EFFICIENT
        else -> FireRole.INEFFICIENT
    }

    fun efficient(specFluxPerDam: Float, kind: Int, delivery: Int, fleet: FleetShield): Boolean {
        if (specFluxPerDam <= 0f) return true
        if (fleet.shielded == 0) return 1f / specFluxPerDam >= DirectTuning.directEffHull
        return fleet.mean(kind, delivery) / specFluxPerDam >= DirectTuning.directEffShield
    }

    /**
     * The regroup layout: the roles present, in role order, one group each ([FireRole.ordinal] -> group slot, -1 role
     * absent). Groups are taken from the ship's existing ones first; the game adds a group when it has fewer.
     */
    fun layout(roles: Array<FireRole>): IntArray {
        val present = BooleanArray(FireRole.entries.size)
        for (r in roles) present[r.ordinal] = true
        var g = 0
        return IntArray(present.size) { if (present[it]) g++ else -1 }
    }
}

/**
 * Missile launches on command (§4.3b, the user's Q7 answer): from [DirectTuning.directAimLead] s before its time the
 * launch's aim point is held; at its time it fires at the first frame the weapon can; not able within
 * [DirectTuning.directLateWindow] s it is dropped. Both late fires and drops are logged by the hosts.
 */
object Launches {
    const val WAIT = 0
    const val AIM = 1
    const val FIRE = 2
    const val DROP = 3

    /** What a pending launch due at [time] does now ([now]); [ready]: the weapon can fire this frame. */
    fun decide(now: Float, time: Float, ready: Boolean): Int = when {
        now < time - DirectTuning.directAimLead -> WAIT
        now < time -> AIM
        ready -> FIRE
        now - time > DirectTuning.directLateWindow -> DROP
        else -> AIM
    }

    /** The aim point toward [x], [y] moving at [vx], [vy] for a shot at [speed] from [sx], [sy] (first-order lead); into [out]. */
    fun lead(sx: Float, sy: Float, x: Float, y: Float, vx: Float, vy: Float, speed: Float, out: FloatArray) {
        val d = sqrt((x - sx) * (x - sx) + (y - sy) * (y - sy))
        val t = if (speed > 0f) d / speed else 0f
        out[0] = x + vx * t; out[1] = y + vy * t
    }
}

/**
 * The emergency override (the user, 2026-11-27): the search vetoes directions into a collision; the controller also
 * takes over when a collision (straight lines at the current velocities) is under [DirectTuning.directCollideTime] s
 * away, thrusting the direction nearest straight away from the obstacle. Logged by the hosts.
 */
object CollisionGuard {
    /** Seconds until two circles moving in straight lines touch (0: touching now; +inf: never). */
    fun contact(sx: Float, sy: Float, svx: Float, svy: Float, sr: Float, ox: Float, oy: Float, ovx: Float, ovy: Float, or: Float): Float {
        val px = ox - sx; val py = oy - sy
        val vx = ovx - svx; val vy = ovy - svy
        val r = sr + or
        val c = px * px + py * py - r * r
        if (c <= 0f) return 0f
        val a = vx * vx + vy * vy
        val b = px * vx + py * vy
        if (b >= 0f || a <= 1e-6f) return Float.POSITIVE_INFINITY
        val disc = b * b - a * c
        if (disc < 0f) return Float.POSITIVE_INFINITY
        return (-b - sqrt(disc)) / a
    }

    /** The direction (relative to [facing]) nearest pointing from the obstacle at ([ox], [oy]) away, from ([sx], [sy]). */
    fun escape(facing: Float, sx: Float, sy: Float, ox: Float, oy: Float): MoveDir {
        val away = DirectFacing.bearing(ox, oy, sx, sy)
        val rel = norm180(away - facing)
        val k = Math.floorMod(Math.round(rel / 45f), 8)
        return MoveDir.entries[k]
    }
}

/**
 * One CAT ship's executor state (the host owns one per ship): its action, its best-dps angle, its weapons' roles, the
 * thrust modulation, its launches, and the per-call inputs the host fills (enemies, others for the collision guard).
 */
class DirectShip(val id: String) {
    var action = DirectAction()
        private set
    /** Host time the action was set; [fresh]: its one-shot parts (vent, system) still to do. */
    var since = 0f
        private set
    var fresh = false
    /** The best-dps angle and its arc's width ([BestDps]); NaN until the host computes it. */
    var offset = Float.NaN
    var dpsWidth = 360f
    /** Its gun range for the facing's in-range test (the longest non-PD, non-missile weapon). */
    var gunRange = 0f
    /** Per weapon (host order): its fire role; null: not regrouped (the player's flagship). */
    var roles: Array<FireRole>? = null
    val pwm = ThrustPwm.State()
    val duty = FloatArray(2)
    /** The direction flown this frame (the action's, or the emergency override's). */
    var flown = MoveDir.FORWARD
    var overrides = 0
    /** Launch states (index into [DirectAction.launches]): 0 pending, 1 fired, 2 dropped. */
    var launchState = IntArray(0)
    var launchFiredAt = FloatArray(0)

    // per-call inputs (the host fills them; [n] enemies)
    var n = 0
    var ex = FloatArray(16); var ey = FloatArray(16); var inRange = BooleanArray(16)
    val scratch = FloatArray(64)

    fun ensure(cap: Int) {
        if (ex.size >= cap) return
        ex = FloatArray(cap); ey = FloatArray(cap); inRange = BooleanArray(cap)
    }

    /** Adds a launch to the action under way (the parity test's scheduled launches). */
    fun addLaunch(l: MissileLaunch) {
        action.launches += l
        launchState = launchState.copyOf(action.launches.size); launchFiredAt = launchFiredAt.copyOf(action.launches.size).also { it[it.size - 1] = Float.NaN }
    }

    /** A new action from the search at host time [time]: resets the modulation and the launches. */
    fun set(a: DirectAction, time: Float) {
        action = a; since = time; fresh = true
        pwm.reset()
        launchState = IntArray(a.launches.size); launchFiredAt = FloatArray(a.launches.size) { Float.NaN }
    }
}

/**
 * Controller #4 (brief A): flies the oracle's draft-3 [DirectAction]s, identically in the sim and the game. Per call it
 * gives the facing ([ControlCommands.heading], the facing rule), the thrust ([ControlCommands.thrust] for the game's
 * frame, [DirectShip.duty] for the sim's step), the shield for a bleed (0 down; [ControlCommands.LEAVE] CAT's rule),
 * the vent and the system at the action's start, and the stance's roles ([ControlCommands.groups]: bit per
 * [FireRole.ordinal] on autofire). Launches, the focus target and regrouping are the hosts' (they own the weapons).
 */
object DirectController : ShipController {
    override val name = "direct"
    override val flyDirect: Boolean get() = true

    override fun control(inp: ControlInput, out: ControlCommands) {
        out.reset()
        val d = inp.direct ?: return
        val act = d.action
        out.heading = DirectFacing.heading(inp.selfX, inp.selfY, if (d.offset.isNaN()) 0f else d.offset, inp.spreadArc, d.n,
            d.ex, d.ey, d.inRange, inp.focusX, inp.focusY, act.cover, d.scratch)
        var dir = act.move
        if (inp.contact < DirectTuning.directCollideTime) {
            dir = CollisionGuard.escape(inp.facing, inp.selfX, inp.selfY, inp.contactX, inp.contactY)
            d.overrides++
        }
        d.flown = dir
        ThrustPwm.duty(dir.angle, inp.accel, inp.decel, inp.strafe, d.duty)
        out.thrust = ThrustPwm.frame(d.pwm, d.duty, inp.dt)
        out.shield = if (act.flux == FluxMode.BLEED) 0 else ControlCommands.LEAVE
        if (d.fresh) {
            if (act.flux == FluxMode.VENT) out.vent = 1
            out.system = if (act.system) 1 else 0
            d.fresh = false
        }
        var mask = 0
        for (r in FireRole.entries) if (r.on(act.fire)) mask = mask or (1 shl r.ordinal)
        out.groups = mask
    }
}
