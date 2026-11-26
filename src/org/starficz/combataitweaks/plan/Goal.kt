package org.starficz.combataitweaks.plan

// Pure: no game API. The oracle's tactical action space (docs/oracle-design.md §4.1-4.4) and the controller that flies
// it (#3, §4.10), shared by the sim's CAT steering (VanillaSim.CatSteering) and the frame AI (FrameAI) like
// [CatSteerController].

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt
import org.starficz.combataitweaks.config.GoalTuning
import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.sim.normalizeAngle
import org.starficz.combataitweaks.sim.shortestRotation

/**
 * One ship's tactical goal (§4.1-4.4): where to be relative to its target ([band], [side], [disengage]), which way to
 * point ([face]), what to fire ([fire]) and how its shield rule leans ([shield]). The target itself is the host's
 * (the policy's pick, [ControlIntent.target]). Immutable; [code] names it in logs and files ([parse] reads it back).
 */
class TacticalGoal(
    /** [APPROACH], [MID], [EDGE], [OUT]; [NONE]: the stance at the host's range ([ControlIntent.stance], as CAT's steering). */
    val band: Int,
    /** [DIRECT], [L45], [R45], [L90], [R90], [REAR] (bearings in the target's frame: its facing is 0, left positive). */
    val side: Int = DIRECT,
    /** Only for [OUT]: [ALLIES] (CAT's retreat field: out of every enemy's reach, toward allies) or [AWAY] from the target. */
    val disengage: Int = ALLIES,
    /** [NOSE], [SHIELD], [BROAD_L], [BROAD_R]; [FACE_HOST]: the host's facing (vanilla's, or catFacing). */
    val face: Int = FACE_HOST,
    /** [FIRE_ALL], [FIRE_HOLD_FLUX], [FIRE_HOLD]. */
    val fire: Int = FIRE_ALL,
    /** [SHIELD_DEFAULT] (CAT's rule), [SHIELD_AGGRESSIVE], [SHIELD_CONSERVATIVE]. */
    val shield: Int = SHIELD_DEFAULT,
) {
    /** Writes this goal into [i]'s goal fields (the target and stance are the host's). */
    fun applyTo(i: ControlIntent) {
        i.band = band; i.side = side; i.disengage = disengage; i.face = face; i.fire = fire; i.shieldPosture = shield
    }

    /** "b<band>s<side>d<disengage>f<face>w<fire>p<shield>", e.g. "b0s3d0f-1w0p0" (press, orbit left 90). */
    val code: String get() = "b${band}s${side}d${disengage}f${face}w${fire}p${shield}"

    override fun toString() = code
    override fun equals(other: Any?) = other is TacticalGoal && other.code == code
    override fun hashCode() = code.hashCode()

    companion object {
        const val NONE = -1
        const val APPROACH = 0
        const val MID = 1
        const val EDGE = 2
        const val OUT = 3

        const val DIRECT = 0
        const val L45 = 1
        const val R45 = 2
        const val L90 = 3
        const val R90 = 4
        const val REAR = 5

        const val ALLIES = 0
        const val AWAY = 1

        const val FACE_HOST = -1
        const val NOSE = 0
        const val SHIELD = 1
        const val BROAD_L = 2
        const val BROAD_R = 3

        const val FIRE_ALL = 0
        const val FIRE_HOLD_FLUX = 1
        const val FIRE_HOLD = 2

        const val SHIELD_DEFAULT = 0
        const val SHIELD_AGGRESSIVE = 1
        const val SHIELD_CONSERVATIVE = 2

        private val CODE = Regex("b(-?\\d)s(\\d)d(\\d)f(-?\\d)w(\\d)p(\\d)")

        /** The goal [code] names (null: not a goal code). */
        fun parse(code: String): TacticalGoal? {
            val m = CODE.matchEntire(code.trim()) ?: return null
            val v = m.groupValues.drop(1).map { it.toInt() }
            return TacticalGoal(v[0], v[1], v[2], v[3], v[4], v[5])
        }

        /** The parity test's goal (GoalTuning's goalTest* knobs). */
        fun fromTuning(): TacticalGoal {
            val b = GoalTuning.goalTestBand.toInt(); val s = GoalTuning.goalTestSide.toInt()
            val d = GoalTuning.goalTestDisengage.toInt(); val f = GoalTuning.goalTestFacing.toInt()
            val w = GoalTuning.goalTestFire.toInt(); val p = GoalTuning.goalTestShield.toInt()
            val c = tuned
            if (c != null && c.band == b && c.side == s && c.disengage == d && c.face == f && c.fire == w && c.shield == p) return c
            return TacticalGoal(b, s, d, f, w, p).also { tuned = it }
        }
        /** [fromTuning]'s last goal (the frame AI asks every frame). */
        @Volatile private var tuned: TacticalGoal? = null

        /**
         * Every movement goal (§4.1): 3 in-reach bands x 6 sides, the out-of-reach band away from the target x 6 sides,
         * and out of reach toward allies (CAT's retreat; side doesn't apply): 25. Facing, fire and shield host-default.
         */
        val MOVES: List<TacticalGoal> = (APPROACH..EDGE).flatMap { b -> (DIRECT..REAR).map { s -> TacticalGoal(b, s) } } +
            (DIRECT..REAR).map { s -> TacticalGoal(OUT, s, AWAY) } + TacticalGoal(OUT, DIRECT, ALLIES)

        /** The bearing (deg, target frame) a side holds; NaN for [DIRECT] (no bearing: straight in on the current line). */
        fun bearingOf(side: Int): Float = when (side) {
            L45 -> 45f; R45 -> -45f; L90 -> 90f; R90 -> -90f; REAR -> 180f; else -> Float.NaN
        }
    }
}

/**
 * Implementation #3 (docs/oracle-design.md §4.10): flies a [TacticalGoal] ([ControlIntent]'s goal fields). Movement through
 * [Steer] (its collision avoidance, lines of fire, lanes and retreat field stay as they are, §4.8):
 * - no band ([TacticalGoal.NONE]): exactly [CatSteerController] (press / hold at [ControlInput.range], back off);
 * - [TacticalGoal.OUT] toward allies: CAT's back-off ([SteerMode.RETREAT], the retreat field), as [ControlIntent.BACK];
 * - a band straight in ([TacticalGoal.DIRECT]): CAT's press ([SteerMode.ADVANCE], strafing at the ring) at the band's range
 *   ([bandRange]); [TacticalGoal.APPROACH] is today's press;
 * - a band at a bearing: [orbit] round the target at the band's range to the bearing in the target's frame.
 * The facing mode is [GoalFacing]'s heading on the host's [FacingShip] ([ControlCommands.facing]); fire discipline and
 * shield posture are passed on ([ControlCommands.fire], [ControlCommands.shieldPosture]) for the hosts' own rules
 * ([FireHold], [CatShield]'s posture forms).
 */
object GoalController : ShipController {
    override val name = "goal"
    override val flyGoals = true

    override fun control(inp: ControlInput, out: ControlCommands) {
        out.reset()
        val v = inp.view ?: return
        val g = inp.intent
        val buf = inp.scratch
        move(v, inp, g, buf)
        out.vx = buf[0]; out.vy = buf[1]; out.heading = buf[2]
        val t = g.target
        val s = inp.facingShip
        if (g.face != TacticalGoal.FACE_HOST && t >= 0 && s != null) {
            val self = inp.self
            out.facing = GoalFacing.heading(g.face, s, v.x[self], v.y[self], v.vx[self], v.vy[self], v.facing[self],
                inp.targetKey, v.x[t], v.y[t], v.vx[t], v.vy[t], v.r[t], inp.chooseFacing)
        }
        out.fire = g.fire
        out.shieldPosture = g.shieldPosture
    }

    /** The desired velocity and steering facing into [out] (vx, vy, deg) for [g]. */
    private fun move(v: SteerView, inp: ControlInput, g: ControlIntent, out: FloatArray) {
        val self = inp.self; val t = g.target
        when {
            g.band == TacticalGoal.NONE -> Steer.velocity(v, self, if (g.stance == ControlIntent.BACK) SteerMode.RETREAT else SteerMode.ADVANCE,
                t, inp.range, inp.maxSpeed, out)
            t < 0 || (g.band == TacticalGoal.OUT && g.disengage == TacticalGoal.ALLIES) ->
                Steer.velocity(v, self, if (g.band == TacticalGoal.OUT) SteerMode.RETREAT else SteerMode.ADVANCE, t, inp.range, inp.maxSpeed, out)
            else -> {
                val r = bandRange(g.band, v, self, t, inp.approach)
                val b = TacticalGoal.bearingOf(g.side)
                when {
                    !b.isNaN() && !v.facing[t].isNaN() -> orbit(v, self, t, r, b, inp.maxSpeed, out)
                    // out of reach away from the target, straight: out along its own bearing, held there
                    g.band == TacticalGoal.OUT -> orbit(v, self, t, r, Float.NaN, inp.maxSpeed, out)
                    else -> Steer.velocity(v, self, SteerMode.ADVANCE, t, r, inp.maxSpeed, out)
                }
            }
        }
    }

    /** Whether ship [self] flies [band] as a retreat (its path kept clear, CAT's back-off flags): the out-of-reach band. */
    fun retreats(band: Int): Boolean = band == TacticalGoal.OUT

    /**
     * The centre distance [band] holds from target [t] for [self] in [v] ([approach]: its approach range on [t],
     * Pursuit.approachDistance as the hosts resolve it):
     * - approach: [approach];
     * - edge: own gun reach + radius ([SteerView.reach]) + the target's radius, less [GoalTuning.goalEdgeIn], no closer
     *   than the approach;
     * - mid: half way between;
     * - out: the target's gun reach + its radius + own radius + [GoalTuning.goalOutMargin], no closer than the edge.
     */
    fun bandRange(band: Int, v: SteerView, self: Int, t: Int, approach: Float): Float {
        val edge = max(approach, v.reach[self] + v.r[t] - GoalTuning.goalEdgeIn)
        return when (band) {
            TacticalGoal.APPROACH -> approach
            TacticalGoal.MID -> 0.5f * (approach + edge)
            TacticalGoal.EDGE -> edge
            else -> max(edge, v.reach[t] + v.r[self] + GoalTuning.goalOutMargin)
        }
    }

    /**
     * Flying round target [t] at centre distance [range] to [bearing] (deg) in the target's frame (its facing 0, left
     * positive; NaN: holding its own bearing, straight in or out), into [out]. More than a strafe step (the arc
     * [Tuning.strafeFrac] x top speed covers in [Tuning.steerLook] s) round from it: CAT's strafe round the ring the
     * way to the bearing ([Steer.strafeGoal]). Nearer: a velocity field in the target's frame,
     * not a point on the ring (a ship chasing a ring point ahead of it spirals inside the ring): along the ring the
     * arc still to go, across it the range error, each closed in [GoalTuning.goalArrive] s, the range first (within
     * [GoalTuning.goalRingBand] of the ring at most [GoalTuning.goalRadialShare] of the top speed) and the arc with the
     * speed left (together at most the top speed), plus the target's own velocity; the short way round (near a tie for the rear arc, [GoalTuning.goalRearTie],
     * the way it already moves). [Steer.toward] flies the point that velocity reaches in [Tuning.steerLook] s, with
     * its collision avoidance and lines of fire. Faces the target.
     */
    fun orbit(v: SteerView, self: Int, t: Int, range: Float, bearing: Float, maxSpeed: Float, out: FloatArray) {
        val dx = v.x[self] - v.x[t]; val dy = v.y[self] - v.y[t]
        val r = max(1f, sqrt(dx * dx + dy * dy))
        val ux = dx / r; val uy = dy / r
        var d = 0f
        if (!bearing.isNaN()) {
            d = shortestRotation(deg(atan2(dy, dx)), normalizeAngle(v.facing[t] + bearing))
            if (abs(d) > 180f - GoalTuning.goalRearTie) {
                // either way round is about as short: keep its way round (tangential velocity relative to the target)
                val vt = (v.vx[self] - v.vx[t]) * -uy + (v.vy[self] - v.vy[t]) * ux
                d = if (vt < 0f) -abs(d) else abs(d)
            }
        }
        val look = Tuning.steerLook
        // far round the ring from the bearing: CAT's own strafe round the ring ([Steer.strafeGoal], as its press
        // strafes at range: the whole top speed along the ring), the way to the bearing
        if (abs(Math.toRadians(d.toDouble()).toFloat()) * range > Tuning.strafeFrac * maxSpeed * look) {
            val goal = FloatArray(2)
            Steer.strafeGoal(v, self, t, ux, uy, range, if (d > 0f) 1f else -1f, maxSpeed, goal)
            Steer.toward(v, self, goal[0], goal[1], v.x[t], v.y[t], maxSpeed, out)
            return
        }
        val k = 1f / GoalTuning.goalArrive
        // the range first (the ring is where the band holds it), the arc gets the speed left; near the ring the range
        // takes at most a share of the top speed, so it goes round while it closes the last of the gap
        val cap = if (abs(range - r) <= GoalTuning.goalRingBand) GoalTuning.goalRadialShare * maxSpeed else maxSpeed
        val vr = ((range - r) * k).coerceIn(-cap, cap)
        val left = sqrt(max(0f, maxSpeed * maxSpeed - vr * vr))
        val vt = (Math.toRadians(d.toDouble()).toFloat() * range * k).coerceIn(-left, left)
        val wx = v.vx[t] + ux * vr - uy * vt; val wy = v.vy[t] + uy * vr + ux * vt
        Steer.toward(v, self, v.x[self] + wx * look, v.y[self] + wy * look, v.x[t], v.y[t], maxSpeed, out)
    }

    private fun deg(rad: Float): Float = Math.toDegrees(rad.toDouble()).toFloat()
}

/**
 * The goal's facing modes (§4.2) on a [FacingShip] (the hosts' CAT facing inputs: weapons, front shield, incoming fire
 * by bearing), re-chosen at the steering's cadence ([choose]) and held between as an offset from the target's bearing
 * ([FacingShip.offset], as [Facing.held]):
 * - [TacticalGoal.NOSE]: CAT's facing ([Facing.choose]: the weapons on the target, a front shield's cover of the fire);
 * - [TacticalGoal.SHIELD]: a front shield centred on the incoming fire ([Facing]'s threat centre; none: on the target), else NOSE;
 * - [TacticalGoal.BROAD_L] / [TacticalGoal.BROAD_R]: the target on the side-arc weapons of that side (slot centres at least
 *   [GoalTuning.goalBroadMin] off nose and tail, dps-weighted), else NOSE ([hasBroadside] says which ships may).
 * NaN: no heading (no weapons to aim and no shield to turn): the host's facing.
 */
object GoalFacing {
    fun heading(mode: Int, s: FacingShip, x: Float, y: Float, vx: Float, vy: Float, facing: Float,
                key: Int, tx: Float, ty: Float, tvx: Float, tvy: Float, tr: Float, choose: Boolean): Float {
        if (s.mode != mode) { s.mode = mode; s.offset = Float.NaN }
        val m = effective(mode, s)
        if (m == TacticalGoal.NOSE) {
            if (s.n == 0) return Float.NaN
            if (!choose && s.forTarget == key && !s.offset.isNaN()) return Facing.held(s, x, y, tx, ty)
            return Facing.choose(s, x, y, vx, vy, facing, key, tx, ty, tvx, tvy, tr)
        }
        if (!choose && s.forTarget == key && !s.offset.isNaN()) return Facing.held(s, x, y, tx, ty)
        val bearing = Math.toDegrees(atan2((ty - y).toDouble(), (tx - x).toDouble())).toFloat()
        val h = if (m == TacticalGoal.SHIELD) (if (s.nThreat > 0) Facing.threatCentre(s) else bearing) - s.shieldOffset
            else bearing - sideSlot(s, if (m == TacticalGoal.BROAD_L) 1f else -1f)
        s.forTarget = key
        s.offset = shortestRotation(bearing, h)
        return normalizeAngle(h)
    }

    /** The mode flown: [mode], or [TacticalGoal.NOSE] when the ship can't (no front shield, no side-arc weapons that side). */
    fun effective(mode: Int, s: FacingShip): Int = when (mode) {
        TacticalGoal.SHIELD -> if (s.frontShield) TacticalGoal.SHIELD else TacticalGoal.NOSE
        TacticalGoal.BROAD_L -> if (hasBroadside(s, 1f)) mode else TacticalGoal.NOSE
        TacticalGoal.BROAD_R -> if (hasBroadside(s, -1f)) mode else TacticalGoal.NOSE
        else -> TacticalGoal.NOSE
    }

    /** Whether [s] has side-arc weapons on side [sign] (+1 left, -1 right): slot centres off nose and tail. */
    fun hasBroadside(s: FacingShip, sign: Float): Boolean {
        for (k in 0 until s.n) if (onSide(s.slot[k], sign)) return true
        return false
    }

    /** The dps-weighted slot centre (ship-local deg) of [s]'s side-arc weapons on side [sign]. */
    private fun sideSlot(s: FacingShip, sign: Float): Float {
        var cx = 0f; var cy = 0f
        for (k in 0 until s.n) {
            if (!onSide(s.slot[k], sign)) continue
            val r = Math.toRadians(s.slot[k].toDouble())
            cx += cos(r).toFloat() * s.dps[k]; cy += sin(r).toFloat() * s.dps[k]
        }
        return Math.toDegrees(atan2(cy.toDouble(), cx.toDouble())).toFloat()
    }

    private fun onSide(slot: Float, sign: Float): Boolean {
        val a = shortestRotation(0f, slot) * sign
        return a >= GoalTuning.goalBroadMin && a <= 180f - GoalTuning.goalBroadMin
    }
}

/**
 * Fire discipline (§4.3) per weapon, as both hosts apply it: a held weapon starts no shot this frame / step (the game:
 * WeaponAPI.setForceNoFireOneFrame each frame; the sim: the weapon's engage gate, as the lidar's hold). PD weapons
 * stay with their rule (§4.8). [FIRE_HOLD]: every flux-using weapon; [FIRE_HOLD_FLUX]: those whose spec flux per
 * damage ([fluxPerDam]; unknown: negative, never held) is at least [GoalTuning.goalFluxyRatio].
 */
object FireHold {
    fun held(mode: Int, pd: Boolean, fluxCost: Float, fluxPerDam: Float): Boolean = when (mode) {
        TacticalGoal.FIRE_HOLD -> !pd && fluxCost > 0f
        TacticalGoal.FIRE_HOLD_FLUX -> !pd && fluxCost > 0f && fluxPerDam >= 0f && fluxPerDam >= GoalTuning.goalFluxyRatio
        else -> false
    }
}
