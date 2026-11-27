package org.starficz.combataitweaks.plan

// Pure: no game API. Lives under sim/ so the unit tests and the detached runner compile it (docs/v3-design.md §6).

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import org.starficz.combataitweaks.sim.motion.RetreatField
import org.starficz.combataitweaks.config.Tuning
import kotlin.math.sin
import kotlin.math.sqrt
import org.starficz.combataitweaks.sim.model.*
/**
 * Everyone's motion at one moment, as [Steer] reads it: the sim fills it from its bodies, the frame AI from the live
 * ships. Index-based so a sim step allocates nothing. Fighters stay out (they aren't obstacles).
 */
class SteerView(capacity: Int) {
    var n = 0
        private set
    val x = FloatArray(capacity)
    val y = FloatArray(capacity)
    val vx = FloatArray(capacity)
    val vy = FloatArray(capacity)
    val r = FloatArray(capacity)
    /** Each ship's facing in degrees (NaN: unknown), used by retreat-flanking to orbit away from an enemy's front arc. */
    val facing = FloatArray(capacity) { Float.NaN }
    val owner = IntArray(capacity)
    /** Each ship's current target index, or -1: its line of fire, which allies keep out of. */
    val target = IntArray(capacity)
    /** Retreating (backing off): its path ahead, along its velocity, which allies keep out of. */
    val retreating = BooleanArray(capacity)
    /**
     * The retreat field's inputs ([field]; v2's [RetreatField], the user's 2026-11-16 design): gun reach plus radius,
     * size weight (0: not in the field: obstacles, fighters, ships not filled), how far it can close within the retreat
     * buffer, whether it covers its allies (holding the line: not retreating, venting or overloaded), hull level and
     * death explosion radius.
     */
    val reach = FloatArray(capacity)
    val weight = FloatArray(capacity)
    val closing = FloatArray(capacity)
    val cover = BooleanArray(capacity)
    val hullLevel = FloatArray(capacity)
    val explosion = FloatArray(capacity)
    /** Half the map's width and height (the map spans -half..half); 0: unknown, no map-edge pit. */
    var halfW = 0f
    var halfH = 0f
    /** Whether any ship's field inputs were filled: retreats then climb the field, else just go away from the enemies. */
    var hasField = false
        private set

    fun clear() { n = 0; hasField = false }

    /**
     * [Steer]'s per-ship terms that don't depend on the candidate velocity, for the ship being scored ([Steer.prepare]):
     * collision reach, squared centre distance, ally, the ally's lane (on, offset, squared pad), the retreating ally's
     * path (on, squared pad), the two lines of fire at 1 s (on, end points, squared threshold). Scratch: one ship's at a
     * time, filled before its candidates are scored (perf, 2026-11-19: the 33 candidates recomputed them per ship,
     * ~8 % of the planner's CPU in Steer.score).
     */
    internal val pReach = FloatArray(capacity)
    /** [Steer.best]'s candidate scores (standing still, then each heading at full, then at half speed). */
    internal val pScores = FloatArray(1 + 2 * Steer.HEADINGS)
    internal val pD2 = FloatArray(capacity)
    internal val pAlly = BooleanArray(capacity)
    /** Within reach of the look-ahead cull for every candidate; a non-ally no candidate can collide with (skipped). */
    internal val pNear = BooleanArray(capacity)
    internal val pSkip = BooleanArray(capacity)
    internal val pNoHit = BooleanArray(capacity)
    internal val pLane = BooleanArray(capacity)
    internal val pLaneUx = FloatArray(capacity)
    internal val pLaneUy = FloatArray(capacity)
    internal val pLanePad2 = FloatArray(capacity)
    internal val pRet = BooleanArray(capacity)
    internal val pRetPad2 = FloatArray(capacity)
    internal val pLineA = BooleanArray(capacity)
    internal val pLineAQx = FloatArray(capacity)
    internal val pLineAQy = FloatArray(capacity)
    internal val pLineAThr = FloatArray(capacity)
    internal val pLineB = BooleanArray(capacity)
    internal val pLineBAx = FloatArray(capacity)
    internal val pLineBAy = FloatArray(capacity)
    internal val pLineBTx = FloatArray(capacity)
    internal val pLineBTy = FloatArray(capacity)
    /** The scored ship's target at 1 s (its own line of fire's far end) and its own line threshold. */
    internal var pTx = 0f
    internal var pTy = 0f
    internal var pOwnThr = 0f

    /** Ship [k]'s retreat field inputs (see [reach]). */
    fun field(k: Int, reach: Float, weight: Float, closing: Float, cover: Boolean, hullLevel: Float, explosion: Float) {
        this.reach[k] = reach; this.weight[k] = weight; this.closing[k] = closing; this.cover[k] = cover
        this.hullLevel[k] = hullLevel; this.explosion[k] = explosion
        hasField = true
    }

    companion object {
        /** Owner of an obstacle (a wreck, an asteroid): [Steer] avoids colliding with it and otherwise ignores it. */
        const val OBSTACLE = 100
    }

    /** Adds a ship and returns its index. */
    fun add(x: Float, y: Float, vx: Float, vy: Float, r: Float, owner: Int, target: Int = -1): Int {
        val k = n++
        this.x[k] = x; this.y[k] = y; this.vx[k] = vx; this.vy[k] = vy; this.r[k] = r
        this.facing[k] = Float.NaN
        this.owner[k] = owner; this.target[k] = target; this.retreating[k] = false
        this.reach[k] = 0f; this.weight[k] = 0f; this.closing[k] = 0f; this.cover[k] = false
        this.hullLevel[k] = 1f; this.explosion[k] = 0f
        return k
    }
}

/** What the planner has a ship do (docs/v3-design.md §5). */
enum class SteerMode { ADVANCE, RETREAT }

/**
 * The one movement function for v3 (docs/v3-design.md §6): the sim calls it for its CAT ships, the frame AI for the
 * live ship, so the path the planner assumed is the path the ship flies.
 *
 * Sampled velocities (the dynamic-window approach) scored by flying each in a straight line for [Tuning.steerLook] seconds with
 * everyone else at constant velocity:
 * - a collision (radii + [Tuning.steerMargin]) ranks a candidate below every clear one, sooner worse;
 * - its own line of fire to its target passing through an ally costs [Tuning.lineCost], as does crossing an ally's line;
 * - standing in a retreating ally's path (its velocity over [Tuning.retreatPathTime] s) costs [Tuning.retreatPathCost]: ships used to
 *   block each other's retreats (the user, watching n51);
 * - standing in the lane of an advancing ally behind it (from the ally toward the ally's target, [Tuning.laneMin] long or
 *   its velocity over [Tuning.retreatPathTime] s, at most half way) costs [Tuning.laneCost]: the ship in front, nearer that target and
 *   slowing near its hold range, steps aside; the ship behind pays nothing and keeps coming (the user, n55: allies in
 *   the way are closer to the enemy and have movement to spare). It replaced a symmetric crowding cost (n55) that
 *   froze the ships at the back of a moving pack: standing still let the ships ahead pull away;
 * - otherwise closer to the goal point is better.
 * The goal: advancing, the point on the [range] ring around the target (where it will be when the ship arrives,
 * [leadTime]) nearest to the ship; near the ring
 * that point runs ahead along the ring ([strafeGoal]), so the ship strafes around its target at
 * range instead of stopping on it (the user, 2026-11-19: ships stood still for 0.2-1.5 s mid-combat, 40 % of them on
 * their hold range, n61; vanilla strafes there, and a still ship is the easiest to hit). Retreating with the
 * field filled ([SteerView.field]): the retreat field of v2 ([RetreatField], the user's 2026-11-16 design, ported
 * after n54 when the user noticed v3 never retreated behind allies) scores each candidate's end point instead of a
 * goal distance (x [Tuning.fieldScale]): out of every enemy's gun reach unless an ally holding the line stands in the
 * way of its guns (the user, after n54: no separate cover hill), a faint pull away; once beyond every enemy's reach plus its closing within the retreat buffer, the ship holds there. A
 * damaged ship (hull under [Tuning.retreatSpaceBelowHull]) keeps its death explosion's radius from its allies.
 * The map's edges and corners are a pit too ([edgePit]): vanilla's corner-cheese rule (CombatEngine.checkCornerCheese)
 * makes the whole enemy fleet stand off from a player-side non-frigate there, and the battle stalls (the user, n56: a
 * CAT medusa retreated to x 8,011 and the enemy stood off for most of the battle); a ship holds beyond the buffer
 * only outside it.
 * Without the field: a point far along the direction away from the enemies that are close (weighted by 1 / distance).
 */
object Steer {
    const val HEADINGS = 16
    private const val COLLIDE_COST = 100_000f
    private val SAMPLE_T = floatArrayOf(0.5f, 1.0f, 1.5f)
    private val RETREAT_T = floatArrayOf(1.0f, Tuning.steerLook)
    private val COS = FloatArray(HEADINGS) { cos(2.0 * Math.PI * it / HEADINGS).toFloat() }
    private val SIN = FloatArray(HEADINGS) { sin(2.0 * Math.PI * it / HEADINGS).toFloat() }

    /**
     * CAT's pursuit (the PURSUING flag vanilla's system AIs read: the phase displacer's and teleporters' chase hops),
     * from CAT's own plan: the ship's steering [advancing] on its target, and the target's centre [dist] beyond its gun
     * reach + own radius ([reach], [SteerView.reach]) + the target's radius ([targetRadius]). The frame AI sets the flag
     * by it (FrameAI.move); the sim's CAT ships read it (VanillaSim.catPursuing).
     */
    fun pursuing(advancing: Boolean, dist: Float, reach: Float, targetRadius: Float): Boolean =
        advancing && dist > reach + targetRadius

    /**
     * The desired velocity for ship [self] in [v], into [out] (vx, vy, facing in degrees).
     * @param target the ship it advances on (index into [v]), or -1.
     * @param range centre-to-centre distance it holds from [target] when advancing.
     * @param side the goal controller's strafe (advancing on a target): +1 counter-clockwise, -1 clockwise, always on and
     * never flipped; 0 (default): CAT's own rule ([strafeSide] near the ring, the other way round when blocked).
     */
    fun velocity(v: SteerView, self: Int, mode: SteerMode, target: Int, range: Float, maxSpeed: Float, out: FloatArray,
                 side: Float = 0f) {
        val sx = v.x[self]; val sy = v.y[self]
        // the goal point
        var gx = sx; var gy = sy
        var faceX = Float.NaN; var faceY = Float.NaN
        var field = false
        // strafing ([strafeGoal]): the side (+1 counter-clockwise, -1 clockwise; 0 none), its weight and the radial
        var strafe = 0f; var strafeW = 0f; var sdx = 0f; var sdy = 0f
        var retreatSafe = false; var flankTarget = -1; var flankRange = 0f
        val goal = FloatArray(2)
        if (mode == SteerMode.RETREAT && v.hasField && anyEnemy(v, self)) {
            // the retreat field: climb it when inside an enemy's reach/buffer, map edge pit, or ally pull; face the nearest enemy
            var nearest = Float.MAX_VALUE; var nearE = -1
            for (j in 0 until v.n) {
                if (v.owner[j] == v.owner[self] || v.owner[j] !in 0..1) continue
                val dx = v.x[j] - sx; val dy = v.y[j] - sy
                val d2 = dx * dx + dy * dy
                if (d2 < nearest) { nearest = d2; nearE = j; faceX = v.x[j]; faceY = v.y[j] }
            }
            if (!beyondBuffer(v, self) || edgePit(v, self, sx, sy) > 0f || allyPull(v, self, sx, sy) > 0f) {
                field = true
            } else if (Tuning.retreatFlank != 0f) {
                flankTarget = if (target >= 0 && v.owner[target] != v.owner[self] && v.owner[target] in 0..1) target else nearE
                if (flankTarget >= 0) {
                    var dx = sx - v.x[flankTarget]; var dy = sy - v.y[flankTarget]
                    val d = sqrt(dx * dx + dy * dy)
                    if (d > 1f) { dx /= d; dy /= d } else { dx = 1f; dy = 0f }
                    val safeBuf = v.reach[flankTarget] + v.r[self] + v.closing[flankTarget]
                    flankRange = max(d, safeBuf + Tuning.steerMargin)
                    strafe = retreatFlankSide(v, self, flankTarget, dx, dy)
                    strafeGoal(v, self, flankTarget, dx, dy, flankRange, strafe, maxSpeed, goal)
                    gx = goal[0]; gy = goal[1]
                    strafeW = 1f; sdx = dx; sdy = dy; retreatSafe = true
                }
            }
        } else if (mode == SteerMode.ADVANCE && target >= 0) {
            val tx = v.x[target]; val ty = v.y[target]
            var dx = sx - tx; var dy = sy - ty
            val d = sqrt(dx * dx + dy * dy)
            if (d > 1f) { dx /= d; dy /= d } else { dx = 1f; dy = 0f }
            gx = tx + dx * range; gy = ty + dy * range
            // the lead: the ring around where the target will be when the ship arrives ([leadTime]; 0: as before)
            val lead = leadTime(d, range, maxSpeed, v.vx[target] * dx + v.vy[target] * dy)
            if (lead > 0f) {
                val cx = tx + v.vx[target] * lead; val cy = ty + v.vy[target] * lead
                var lx = sx - cx; var ly = sy - cy
                val ld = sqrt(lx * lx + ly * ly)
                if (ld > 1f) { lx /= ld; ly /= ld } else { lx = dx; ly = dy }
                gx = cx + lx * range; gy = cy + ly * range
            }
            faceX = tx; faceY = ty
            val tLook = Tuning.steerLook
            val len = Tuning.strafeFrac * maxSpeed * tLook
            val rdx = sx - (tx + v.vx[target] * tLook); val rdy = sy - (ty + v.vy[target] * tLook)
            val rd = sqrt(rdx * rdx + rdy * rdy)
            val w = if (side != 0f) 1f else max(strafeWeight(d, range), if (len > 0f && abs(rd - range) < len) 1f else 0f)
            if (w > 0f) {
                strafe = if (side != 0f) side else strafeSide(v, self, target, dx, dy)
                strafeGoal(v, self, target, dx, dy, range, w * strafe, maxSpeed, goal)
                gx = goal[0]; gy = goal[1]
                strafeW = w; sdx = dx; sdy = dy
            }
        } else {
            var ax = 0f; var ay = 0f
            var nearest = Float.MAX_VALUE
            for (j in 0 until v.n) {
                // obstacles (wrecks, asteroids: owner [SteerView.OBSTACLE]) are only avoided, not fled from
                if (v.owner[j] == v.owner[self] || j == self || v.owner[j] !in 0..1) continue
                val dx = sx - v.x[j]; val dy = sy - v.y[j]
                val d2 = dx * dx + dy * dy
                if (d2 > Tuning.threatRange * Tuning.threatRange) continue
                val d = sqrt(d2).coerceAtLeast(1f)
                ax += dx / (d * d); ay += dy / (d * d)
                if (d < nearest) { nearest = d; faceX = v.x[j]; faceY = v.y[j] }
            }
            val a = sqrt(ax * ax + ay * ay)
            if (a > 0f) { gx = sx + ax / a * 3000f; gy = sy + ay / a * 3000f }
            if (mode == SteerMode.ADVANCE) { gx = sx; gy = sy }   // no target: hold
        }

        val pick = FloatArray(4)
        best(v, self, gx, gy, field, maxSpeed, pick, retreatSafe)
        // strafing into a collision, line of fire, lane, safety pit, or forced slow-down: try the other way round the ring
        if (strafe != 0f && side == 0f) {
            val tLook = Tuning.steerLook
            val gdNow = sqrt(sq(gx - v.x[self]) + sq(gy - v.y[self]))
            val pSpd = sqrt(pick[0] * pick[0] + pick[1] * pick[1])
            val blocked = pick[2] < -sqrt(sq(gx - v.x[self] - pick[0] * tLook) + sq(gy - v.y[self] - pick[1] * tLook)) - 1f ||
                (gdNow >= 0.95f * maxSpeed * tLook && pSpd < 0.85f * maxSpeed)
            if (blocked) {
                val alt = FloatArray(4)
                val stTarget = if (retreatSafe) flankTarget else target
                val stRange = if (retreatSafe) flankRange else range
                strafeGoal(v, self, stTarget, sdx, sdy, stRange, -strafeW * strafe, maxSpeed, goal)
                best(v, self, goal[0], goal[1], field, maxSpeed, alt, retreatSafe)
                if (alt[2] > pick[2]) { alt.copyInto(pick); gx = goal[0]; gy = goal[1] }
            }
        }
        var bvx = pick[0]; var bvy = pick[1]
        val stillScore = pick[3]
        // near the goal, don't overshoot it: slow to what reaches it in about a second; not when standing still is
        // itself penalised (in a retreating ally's path, a line of fire, a collision): the move is to get out
        val gdx = gx - sx; val gdy = gy - sy
        val gd = sqrt(gdx * gdx + gdy * gdy)
        val bs = sqrt(bvx * bvx + bvy * bvy)
        val stillPenalised = stillScore < -gd - 1f
        if (!field && !stillPenalised && bs > gd && bs > 1f) { bvx *= gd / bs; bvy *= gd / bs }
        out[0] = bvx; out[1] = bvy
        out[2] = if (faceX.isNaN()) Float.NaN else Math.toDegrees(atan2((faceY - sy).toDouble(), (faceX - sx).toDouble())).toFloat()
    }

    /**
     * The desired velocity for ship [self] toward the goal point ([gx], [gy]) into [out] (vx, vy, facing at ([faceX],
     * [faceY]) in degrees): [velocity]'s candidate scoring (collisions, lines of fire, lanes, a retreating ally's path)
     * and its slow-down near the goal, for a goal the caller chose (the goal controller's orbit, [GoalController.orbit]).
     */
    fun toward(v: SteerView, self: Int, gx: Float, gy: Float, faceX: Float, faceY: Float, maxSpeed: Float, out: FloatArray) {
        val sx = v.x[self]; val sy = v.y[self]
        val pick = FloatArray(4)
        best(v, self, gx, gy, false, maxSpeed, pick)
        var bvx = pick[0]; var bvy = pick[1]
        val gdx = gx - sx; val gdy = gy - sy
        val gd = sqrt(gdx * gdx + gdy * gdy)
        val bs = sqrt(bvx * bvx + bvy * bvy)
        if (pick[3] >= -gd - 1f && bs > gd && bs > 1f) { bvx *= gd / bs; bvy *= gd / bs }
        out[0] = bvx; out[1] = bvy
        out[2] = Math.toDegrees(atan2((faceY - sy).toDouble(), (faceX - sx).toDouble())).toFloat()
    }

    /**
     * The best candidate toward goal (gx, gy) into [out]: its vx, vy, score, and standing still's score. Candidates:
     * standing still, then each heading at full and half speed. [Tuning.steerInterp] 1 (2026-11-20) refines a moving
     * best between the samples: a parabola through its heading's and its two neighbours' scores (same speed) gives a
     * heading offset within half a step; one through standing still, half and full speed along its heading a speed
     * within a quarter of the top speed of its own; the refined velocity is scored once and kept if it scores at least
     * as well (the score isn't smooth everywhere: collision cones, lines of fire, the edge pit). 0: the best sample.
     */
    private fun best(v: SteerView, self: Int, gx: Float, gy: Float, field: Boolean, maxSpeed: Float, out: FloatArray,
                     retreatSafe: Boolean = false) {
        var bestScore = -Float.MAX_VALUE
        var bc = 0
        var bvx = 0f; var bvy = 0f
        val sc = v.pScores
        prepare(v, self, maxSpeed)
        for (c in 0..HEADINGS * 2) {
            val cvx: Float; val cvy: Float
            if (c == 0) { cvx = 0f; cvy = 0f } else {
                val h = (c - 1) % HEADINGS
                val sp = if (c <= HEADINGS) maxSpeed else maxSpeed * 0.5f
                cvx = COS[h] * sp; cvy = SIN[h] * sp
            }
            val s = scorePrepared(v, self, cvx, cvy, gx, gy, field, retreatSafe)
            sc[c] = s
            if (s > bestScore) { bestScore = s; bc = c; bvx = cvx; bvy = cvy }
        }
        if (Tuning.steerInterp != 0f && bc > 0) {
            val h = (bc - 1) % HEADINGS
            val tier = if (bc <= HEADINGS) 0 else HEADINGS     // offset of its speed's block
            val sm = sc[1 + tier + (h + HEADINGS - 1) % HEADINGS]; val sp = sc[1 + tier + (h + 1) % HEADINGS]
            val s0 = sc[bc]
            // the heading: the vertex of the parabola through (-1, sm), (0, s0), (1, sp), within half a step
            val hd = sm - 2f * s0 + sp
            val dh = if (hd < 0f && hd.isFinite()) (0.5f * (sm - sp) / hd).coerceIn(-0.5f, 0.5f) else 0f
            // the speed (share of the top speed): the parabola through (0, still), (0.5, half), (1, full) on its heading
            val a = sc[0]; val hs = sc[1 + HEADINGS + h]; val fs = sc[1 + h]
            val curv = 2f * a - 4f * hs + 2f * fs
            val lin = 4f * hs - 3f * a - fs
            val x0 = if (tier == 0) 1f else 0.5f
            val x = if (curv < 0f && curv.isFinite() && lin.isFinite()) (-lin / (2f * curv)).coerceIn(x0 - 0.25f, min(1f, x0 + 0.25f)) else x0
            if (dh != 0f || x != x0) {
                val ang = 2.0 * Math.PI * (h + dh) / HEADINGS
                val ivx = cos(ang).toFloat() * maxSpeed * x; val ivy = sin(ang).toFloat() * maxSpeed * x
                val s = scorePrepared(v, self, ivx, ivy, gx, gy, field, retreatSafe)
                if (s >= bestScore) { bestScore = s; bvx = ivx; bvy = ivy }
            }
        }
        out[0] = bvx; out[1] = bvy; out[2] = bestScore; out[3] = sc[0]
    }

    /**
     * Seconds ahead an advancing ship centres its ring on its target ([Tuning.steerLead]; 0: off, or already on or
     * inside the ring): the time to close the [d] - [range] gap at the closing speed, its own top speed [maxSpeed] plus
     * the target's speed toward it ([approach], negative when it runs), at least [Tuning.steerLeadMinClosing], at most
     * [Tuning.steerLeadCap]. Vanilla's pursuit leads the same way (maneuvers/super.java, VanillaSim.leadBearing: beyond
     * 3,000 an intercept at its own speed, lead time (dp - close x dp / spd) / spd with spd = closing + speed).
     * While strafing near the ring ([strafeWeight] > 0) the strafe goal's own look-ahead applies instead.
     */
    fun leadTime(d: Float, range: Float, maxSpeed: Float, approach: Float): Float {
        if (Tuning.steerLead == 0f || d <= range) return 0f
        val closing = max(maxSpeed + approach, Tuning.steerLeadMinClosing)
        return min((d - range) / closing, Tuning.steerLeadCap)
    }

    /** How much a ship [d] (centres) from its target strafes around its [range] ring: 1 within [Tuning.strafeFull], 0 past [Tuning.strafeBand]. */
    fun strafeWeight(d: Float, range: Float): Float {
        val off = abs(d - range)
        return ((Tuning.strafeBand - off) / (Tuning.strafeBand - Tuning.strafeFull)).coerceIn(0f, 1f)
    }

    /**
     * The way ship [self] strafes round [target] (+1 counter-clockwise, -1 clockwise), [dx], [dy] the unit vector from
     * the target to it: when allies are closer than [Tuning.strafeAllySpace] - [Tuning.strafeAllyBand] it strafes OUT
     * away from them (overriding [Tuning.strafeKeep]); when the nearest active ally is farther than
     * [Tuning.strafeAllySpace] + [Tuning.strafeAllyBand] it strafes IN toward it so the fight doesn't split; in the
     * comfort band it keeps its current tangential velocity when over [Tuning.strafeKeep] without dithering.
     */
    fun strafeSide(v: SteerView, self: Int, target: Int, dx: Float, dy: Float): Float {
        val sx = v.x[self]; val sy = v.y[self]; val own = v.owner[self]
        val near = max(0f, Tuning.strafeAllySpace - Tuning.strafeAllyBand)
        val far = Tuning.strafeAllySpace + Tuning.strafeAllyBand
        val near2 = near * near
        // unit CCW tangent around target: (-dy, dx)
        var closeSide = 0f
        var nearHoldIdx = -1; var nearHoldD2 = Float.MAX_VALUE
        var nearAnyIdx = -1; var nearAnyD2 = Float.MAX_VALUE
        for (a in 0 until v.n) {
            if (a == self || v.owner[a] != own) continue
            val ax = v.x[a] - sx; val ay = v.y[a] - sy
            val d2 = ax * ax + ay * ay
            if (d2 < nearAnyD2) { nearAnyD2 = d2; nearAnyIdx = a }
            if (!v.retreating[a] && d2 < nearHoldD2) { nearHoldD2 = d2; nearHoldIdx = a }
            if (d2 < near2 && d2 >= 1f) {
                val d = sqrt(d2)
                val tang = ax * -dy + ay * dx
                closeSide += (tang / d) * (1f - d / near)
            }
        }
        // too close to allies: fan out
        if (abs(closeSide) > 0.05f) return if (closeSide > 0f) -1f else 1f
        val nearIdx = if (nearHoldIdx >= 0) nearHoldIdx else nearAnyIdx
        val nearD = if (nearHoldIdx >= 0) sqrt(nearHoldD2) else if (nearAnyIdx >= 0) sqrt(nearAnyD2) else 0f
        // too far from allies: pull in so we don't split the fight
        if (nearIdx >= 0 && nearD > far) {
            val tang = (v.x[nearIdx] - sx) * -dy + (v.y[nearIdx] - sy) * dx
            if (abs(tang) > 0.1f * nearD) return if (tang > 0f) 1f else -1f
        }
        // comfort band / lone / radial tie: keep momentum, else bias toward ~strafeAllySpace
        val vt = (v.vx[self] - v.vx[target]) * -dy + (v.vy[self] - v.vy[target]) * dx
        if (abs(vt) > Tuning.strafeKeep) return if (vt > 0f) 1f else -1f
        if (nearIdx >= 0) {
            val tang = (v.x[nearIdx] - sx) * -dy + (v.y[nearIdx] - sy) * dx
            if (abs(tang) > 0.1f * nearD) {
                return if (nearD < Tuning.strafeAllySpace) { if (tang > 0f) -1f else 1f } else { if (tang > 0f) 1f else -1f }
            }
        }
        return 1f
    }

    /**
     * The strafing goal into [out]: advances along the future [range] ring around where [target] will be at
     * [Tuning.steerLook] so a ship on or near the ring reaches the goal at full [Tuning.strafeFrac] x [maxSpeed] instead
     * of decelerating on arrival; extends tangentially on tight rings (clamped at 60 deg so chords never cut inside).
     */
    fun strafeGoal(v: SteerView, self: Int, target: Int, dx: Float, dy: Float, range: Float, side: Float, maxSpeed: Float,
                   out: FloatArray) {
        val tLook = Tuning.steerLook
        val len = Tuning.strafeFrac * maxSpeed * tLook
        val w = abs(side)
        val sgn = if (side >= 0f) 1f else -1f
        val tcx = v.x[target] + v.vx[target] * tLook
        val tcy = v.y[target] + v.vy[target] * tLook
        val rx0 = v.x[self] - tcx; val ry0 = v.y[self] - tcy
        val rd = sqrt(rx0 * rx0 + ry0 * ry0)
        val ux = if (rd > 1f) rx0 / rd else dx
        val uy = if (rd > 1f) ry0 / rd else dy
        val aFull = if (rd > 1f && range > 1f && abs(rd - range) < len) {
            val cosTheta = ((rd * rd + range * range - len * len) / (2f * rd * range)).coerceIn(0.5f, 1f)
            kotlin.math.acos(cosTheta.toDouble()).toFloat()
        } else 0f
        val aBand = w * len / max(range, 100f)
        val a = sgn * min(1.0471976f, max(aFull, aBand))
        val c = cos(a); val s = sin(a)
        val prx = ux * c - uy * s; val pry = ux * s + uy * c
        val px = tcx + prx * range; val py = tcy + pry * range
        val ex = px - v.x[self]; val ey = py - v.y[self]
        val ed2 = ex * ex + ey * ey
        if (ed2 < len * len) {
            val ptx = -sgn * pry; val pty = sgn * prx
            val b = ex * ptx + ey * pty
            val k = -b + sqrt(max(0f, b * b + len * len - ed2))
            out[0] = px + ptx * k; out[1] = py + pty * k
        } else {
            out[0] = px; out[1] = py
        }
    }

    /**
     * Which way a safe-perimeter retreating ship ([self]) flanks around [target] (+1 CCW, -1 CW), [dx], [dy] the unit
     * vector from [target] to [self]: keeps ~1k ally spacing (fan out from close allies, pull in toward distant ones),
     * otherwise turns away from [target]'s frontal arc toward its rear, keeps momentum, and avoids other enemies.
     */
    fun retreatFlankSide(v: SteerView, self: Int, target: Int, dx: Float, dy: Float): Float {
        val sx = v.x[self]; val sy = v.y[self]; val own = v.owner[self]
        val near = max(0f, Tuning.strafeAllySpace - Tuning.strafeAllyBand)
        val far = Tuning.strafeAllySpace + Tuning.strafeAllyBand
        val near2 = near * near
        var closeSide = 0f
        var nearHoldIdx = -1; var nearHoldD2 = Float.MAX_VALUE
        var nearAnyIdx = -1; var nearAnyD2 = Float.MAX_VALUE
        for (a in 0 until v.n) {
            if (a == self || v.owner[a] != own) continue
            val ax = v.x[a] - sx; val ay = v.y[a] - sy
            val d2 = ax * ax + ay * ay
            if (d2 < nearAnyD2) { nearAnyD2 = d2; nearAnyIdx = a }
            if (!v.retreating[a] && d2 < nearHoldD2) { nearHoldD2 = d2; nearHoldIdx = a }
            if (d2 < near2 && d2 >= 1f) {
                val d = sqrt(d2)
                val tang = ax * -dy + ay * dx
                closeSide += (tang / d) * (1f - d / near)
            }
        }
        if (abs(closeSide) > 0.05f) return if (closeSide > 0f) -1f else 1f
        val nearIdx = if (nearHoldIdx >= 0) nearHoldIdx else nearAnyIdx
        val nearD = if (nearHoldIdx >= 0) sqrt(nearHoldD2) else if (nearAnyIdx >= 0) sqrt(nearAnyD2) else 0f
        if (nearIdx >= 0 && nearD > far) {
            val tang = (v.x[nearIdx] - sx) * -dy + (v.y[nearIdx] - sy) * dx
            if (abs(tang) > 0.1f * nearD) return if (tang > 0f) 1f else -1f
        }
        val tf = v.facing[target]
        if (!tf.isNaN()) {
            val rad = Math.toRadians(tf.toDouble())
            val fx = cos(rad).toFloat(); val fy = sin(rad).toFloat()
            if (dx * fx + dy * fy > -0.5f) {
                val cross = fx * dy - fy * dx
                if (abs(cross) > 0.1f) return if (cross > 0f) 1f else -1f
            }
        }
        val vt = (v.vx[self] - v.vx[target]) * -dy + (v.vy[self] - v.vy[target]) * dx
        if (abs(vt) > Tuning.strafeKeep) return if (vt > 0f) 1f else -1f
        var enemySide = 0f
        val thr2 = Tuning.threatRange * Tuning.threatRange
        for (e in 0 until v.n) {
            if (e == target || v.owner[e] == own || v.owner[e] !in 0..1) continue
            val ex = v.x[e] - sx; val ey = v.y[e] - sy
            val d2 = ex * ex + ey * ey
            if (d2 > thr2 || d2 < 1f) continue
            val d = sqrt(d2)
            val tang = ex * -dy + ey * dx
            enemySide += (tang / d) * (1f - d / Tuning.threatRange)
        }
        if (abs(enemySide) > 0.05f) return if (enemySide > 0f) -1f else 1f
        return 1f
    }

    /** One candidate's score (higher is better); [field]: the retreat field's value at its end, not the goal distance. */
    fun score(v: SteerView, self: Int, cvx: Float, cvy: Float, gx: Float, gy: Float, field: Boolean = false,
              retreatSafe: Boolean = false): Float {
        prepare(v, self, sqrt(cvx * cvx + cvy * cvy))
        return scorePrepared(v, self, cvx, cvy, gx, gy, field, retreatSafe)
    }

    /**
     * Fills [v]'s scratch ([SteerView.pReach] etc.) with ship [self]'s candidate-independent terms of [scorePrepared]:
     * the same expressions, evaluated once per ship instead of once per candidate. [maxCand]: the fastest candidate's
     * speed, for [SteerView.pSkip].
     */
    private fun prepare(v: SteerView, self: Int, maxCand: Float) {
        val sx = v.x[self]; val sy = v.y[self]; val sr = v.r[self]; val own = v.owner[self]
        // damaged and retreating: its death explosion's reach from every ally (RetreatField.overlap)
        val damaged = v.retreating[self] && v.hasField && v.hullLevel[self] < Tuning.retreatSpaceBelowHull && v.explosion[self] > 0f
        val t = 1f
        val tg = v.target[self]
        if (tg >= 0) { v.pTx = v.x[tg] + v.vx[tg] * t; v.pTy = v.y[tg] + v.vy[tg] * t }
        v.pOwnThr = sq(sr + Tuning.linePad)
        for (j in 0 until v.n) {
            if (j == self) continue
            var reach = sr + v.r[j] + Tuning.steerMargin
            if (damaged && v.owner[j] == own && v.weight[j] > 0f) reach = max(reach, v.explosion[self] + v.r[j])
            v.pReach[j] = reach
            val dx0 = v.x[j] - sx; val dy0 = v.y[j] - sy
            val d2 = dx0 * dx0 + dy0 * dy0
            v.pD2[j] = d2
            val ally = v.owner[j] == own
            v.pAlly[j] = ally
            // inside reach + Tuning.lineReach the look-ahead cull can't drop it, whatever the candidate (far >= that)
            val near = reach + Tuning.lineReach
            v.pNear[j] = d2 <= near * near
            // a non-ally only counts through a collision: none can happen within the look-ahead when it is farther than
            // reach + both top speeds x Tuning.steerLook (+ 10 su against float rounding), so it is skipped for every candidate
            val apart = reach + (sqrt(v.vx[j] * v.vx[j] + v.vy[j] * v.vy[j]) + maxCand) * Tuning.steerLook + 10f
            v.pSkip[j] = !ally && d2 > apart * apart
            // an ally that far can't collide either: only its lanes and lines are scored
            v.pNoHit[j] = d2 > apart * apart
            if (!ally) continue
            // an advancing ally's lane, when we're nearer its target than it is
            v.pLane[j] = false
            val jt = v.target[j]
            if (!v.retreating[self] && !v.retreating[j] && jt >= 0 && jt != self) {
                val lx = v.x[jt] - v.x[j]; val ly = v.y[jt] - v.y[j]
                val ld = sqrt(lx * lx + ly * ly)
                val mx = v.x[jt] - sx; val my = v.y[jt] - sy
                if (ld > 1f && mx * mx + my * my < ld * ld) {
                    val len = min(0.5f * ld, max(Tuning.laneMin, sqrt(v.vx[j] * v.vx[j] + v.vy[j] * v.vy[j]) * Tuning.retreatPathTime))
                    v.pLane[j] = true
                    v.pLaneUx[j] = lx / ld * len; v.pLaneUy[j] = ly / ld * len
                    val pad = sr + v.r[j] + Tuning.steerMargin
                    v.pLanePad2[j] = pad * pad
                }
            }
            // a retreating ally's path
            v.pRet[j] = false
            if (v.retreating[j] && !v.retreating[self]) {
                val jvx = v.vx[j]; val jvy = v.vy[j]
                if (jvx * jvx + jvy * jvy > 400f) {
                    val pad = sr + v.r[j] + Tuning.steerMargin
                    v.pRet[j] = true; v.pRetPad2[j] = pad * pad
                }
            }
            // lines of fire, at 1 s: an ally on ours, or us on an ally's
            v.pLineA[j] = tg >= 0 && tg != j
            if (v.pLineA[j]) {
                v.pLineAQx[j] = v.x[j] + v.vx[j] * t; v.pLineAQy[j] = v.y[j] + v.vy[j] * t
                v.pLineAThr[j] = sq(v.r[j] + Tuning.linePad)
            }
            val at = v.target[j]
            v.pLineB[j] = at >= 0 && at != self
            if (v.pLineB[j]) {
                v.pLineBAx[j] = v.x[j] + v.vx[j] * t; v.pLineBAy[j] = v.y[j] + v.vy[j] * t
                v.pLineBTx[j] = v.x[at] + v.vx[at] * t; v.pLineBTy[j] = v.y[at] + v.vy[at] * t
            }
        }
    }

    /** [score] on [prepare]'s scratch for [self] (same terms, in the same order). */
    private fun scorePrepared(v: SteerView, self: Int, cvx: Float, cvy: Float, gx: Float, gy: Float, field: Boolean,
                              retreatSafe: Boolean = false): Float {
        val sx = v.x[self]; val sy = v.y[self]
        var collideAt = Float.MAX_VALUE
        var lines = 0
        var blocks = 0
        var lanes = 0
        for (j in 0 until v.n) {
            if (j == self || v.pSkip[j]) continue
            val reach = v.pReach[j]
            // skip ships that can't come near within the look-ahead
            if (!v.pNear[j]) {
                val rel = sqrt((v.vx[j] - cvx) * (v.vx[j] - cvx) + (v.vy[j] - cvy) * (v.vy[j] - cvy))
                val far = reach + rel * Tuning.steerLook + Tuning.lineReach
                if (v.pD2[j] > far * far) continue
            }
            if (!v.pNoHit[j]) for (t in SAMPLE_T) {
                if (t >= collideAt) break
                val px = sx + cvx * t; val py = sy + cvy * t
                val qx = v.x[j] + v.vx[j] * t; val qy = v.y[j] + v.vy[j] * t
                val ex = px - qx; val ey = py - qy
                if (ex * ex + ey * ey < reach * reach) { collideAt = t; break }
            }
            if (!v.pAlly[j]) continue
            // an advancing ally's lane: step out of it, at 1 s and the look-ahead
            if (v.pLane[j]) {
                val ux = v.pLaneUx[j]; val uy = v.pLaneUy[j]; val pad2 = v.pLanePad2[j]
                for (tt in RETREAT_T) {
                    val ax = v.x[j] + v.vx[j] * tt; val ay = v.y[j] + v.vy[j] * tt
                    if (segmentDist2(sx + cvx * tt, sy + cvy * tt, ax, ay, ax + ux, ay + uy) < pad2) { lanes++; break }
                }
            }
            // a retreating ally's path (its velocity ahead): keep out of it, at 1 s and at the look-ahead
            if (v.pRet[j]) {
                val jvx = v.vx[j]; val jvy = v.vy[j]; val pad2 = v.pRetPad2[j]
                for (tt in RETREAT_T) {
                    val ax = v.x[j] + jvx * tt; val ay = v.y[j] + jvy * tt
                    val bx = ax + jvx * Tuning.retreatPathTime; val by = ay + jvy * Tuning.retreatPathTime
                    if (segmentDist2(sx + cvx * tt, sy + cvy * tt, ax, ay, bx, by) < pad2) { blocks++; break }
                }
            }
            // lines of fire, at 1 s: an ally on ours, or us on an ally's
            val t = 1f
            val px = sx + cvx * t; val py = sy + cvy * t
            if (v.pLineA[j] && segmentDist2(v.pLineAQx[j], v.pLineAQy[j], px, py, v.pTx, v.pTy) < v.pLineAThr[j]) lines++
            if (v.pLineB[j] && segmentDist2(px, py, v.pLineBAx[j], v.pLineBAy[j], v.pLineBTx[j], v.pLineBTy[j]) < v.pOwnThr) lines++
        }
        val endX = sx + cvx * Tuning.steerLook; val endY = sy + cvy * Tuning.steerLook
        val goal = if (field) Tuning.fieldScale * fieldValue(v, self, endX, endY)
            else {
                val ex = endX - gx; val ey = endY - gy
                -sqrt(ex * ex + ey * ey) - (if (retreatSafe) Tuning.fieldScale * retreatPenalty(v, self, endX, endY) else 0f)
            }
        var s = goal - Tuning.lineCost * lines - Tuning.retreatPathCost * blocks - Tuning.laneCost * lanes
        if (collideAt < Float.MAX_VALUE) s -= COLLIDE_COST * (Tuning.steerLook + 0.5f - collideAt)
        return s
    }

    private fun anyEnemy(v: SteerView, self: Int): Boolean {
        for (e in 0 until v.n) if (v.weight[e] > 0f && v.owner[e] != v.owner[self] && v.owner[e] in 0..1) return true
        return false
    }

    /** RetreatField.beyondBuffer: beyond every enemy's reach plus how far it closes within the retreat buffer. */
    fun beyondBuffer(v: SteerView, self: Int): Boolean {
        if (Tuning.retreatBufferSeconds <= 0f) return false
        for (e in 0 until v.n) {
            if (v.weight[e] <= 0f || v.owner[e] == v.owner[self] || v.owner[e] !in 0..1) continue
            val dx = v.x[self] - v.x[e]; val dy = v.y[self] - v.y[e]
            val safe = v.reach[e] + v.r[self] + v.closing[e]
            if (dx * dx + dy * dy < safe * safe) return false
        }
        return true
    }

    /**
     * The retreat field at (px, py) for [self] (higher is safer): per enemy (by size), its gun reach as a pit, except
     * where an ally holding the line stands in its way ([shadow]), and a faint pull away. v2's cover hill (worth up to a
     * pit for being farther from an enemy than the ally nearest it, anywhere) is gone (the user, after n54: with the
     * shadow check it isn't needed; it also paid for standing beside an ally, in the open).
     */
    fun fieldValue(v: SteerView, self: Int, px: Float, py: Float): Float {
        val own = v.owner[self]
        var s = 0f
        for (e in 0 until v.n) {
            val we = v.weight[e]
            if (we <= 0f || v.owner[e] == own || v.owner[e] !in 0..1) continue
            val dx = px - v.x[e]; val dy = py - v.y[e]
            val d = sqrt(dx * dx + dy * dy)
            val r = v.reach[e] + v.r[self] + RetreatField.MARGIN
            // its guns don't count behind an ally holding the line in their way (the user, after n54: its shots hit
            // the ally first): an ally whose hull crosses the line from the enemy to the point, closer to the enemy;
            // the pit fades over COVER_RAMP behind it
            if (d < r) s -= we * (r - d) / max(r, 1f) * (1f - shadow(v, self, e, px, py, d))
            s += we * 1e-4f * min(d, 4000f)
        }
        return s - Tuning.edgePit * edgePit(v, self, px, py) - allyPull(v, self, px, py)
    }

    /**
     * Safety cost (>= 0) at (px, py) for a retreat-flanking ship already outside [beyondBuffer]: penalises entering
     * any unshadowed enemy's gun reach or closing buffer, a map-edge pit, or drifting past [allyPull] so flanking never
     * steps back into danger.
     */
    fun retreatPenalty(v: SteerView, self: Int, px: Float, py: Float): Float {
        val own = v.owner[self]
        var pen = 0f
        for (e in 0 until v.n) {
            val we = v.weight[e]
            if (we <= 0f || v.owner[e] == own || v.owner[e] !in 0..1) continue
            val dx = px - v.x[e]; val dy = py - v.y[e]
            val d = sqrt(dx * dx + dy * dy)
            val r = v.reach[e] + v.r[self] + RetreatField.MARGIN
            val safe = max(r, v.reach[e] + v.r[self] + v.closing[e])
            if (d < safe) {
                val sh = shadow(v, self, e, px, py, d)
                pen += if (d < r) we * (1f + (r - d) / max(r, 1f)) * (1f - sh)
                    else 0.5f * we * (safe - d) / max(safe - r, 1f) * (1f - sh)
            }
        }
        return pen + Tuning.edgePit * edgePit(v, self, px, py) + allyPull(v, self, px, py)
    }

    /**
     * The retreat field's pull toward allies at (px, py) ([Tuning.retreatToAllies]): 0 within
     * [Tuning.retreatAllyComfort] of the nearest ally ship holding the line (any ally ship when none holds it), then
     * [Tuning.retreatAllyPull] per 1,000 su beyond; 0 with no ally ship in the field. A frigate's pit is 1 deep at its
     * centre, so the pull never outweighs being in reach. Before 2026-11-20 nothing pulled a retreat toward friends: 30 %
     * of retreat time had no ally ship within 2,000, and 33 % of those mostly-alone retreats died within 30 s after (9 %
     * near allies; base2 + base5 traces, 860 retreats).
     */
    fun allyPull(v: SteerView, self: Int, px: Float, py: Float): Float {
        if (Tuning.retreatToAllies == 0f) return 0f
        val own = v.owner[self]
        var holding = Float.MAX_VALUE; var any = Float.MAX_VALUE
        for (a in 0 until v.n) {
            if (a == self || v.owner[a] != own || v.weight[a] <= 0f) continue
            val dx = px - v.x[a]; val dy = py - v.y[a]
            val d2 = dx * dx + dy * dy
            if (d2 < any) any = d2
            if (!v.retreating[a] && d2 < holding) holding = d2
        }
        val d2 = if (holding < Float.MAX_VALUE) holding else any
        if (d2 == Float.MAX_VALUE) return 0f
        val gap = sqrt(d2) - Tuning.retreatAllyComfort
        return if (gap > 0f) Tuning.retreatAllyPull * gap / 1000f else 0f
    }

    /**
     * How deep (0..1) (px, py) lies in the zone where vanilla's corner-cheese rule would flag ship [self]
     * (CombatEngine.isInCorner, RC4 :3175-3201): within 1,000 of a map edge, or with its distances to the two nearest
     * edges summing under 2 x 1,750 (destroyers) / 2,000 (cruisers) / 2,500 (capitals); ramping in over
     * [Tuning.edgeMargin] before it to 1 at its boundary, and deeper inside by [Tuning.edgeSlope] per
     * [Tuning.edgeMargin] (2026-11-20: the pit was flat inside, so a ship already in it had no way out and the field's
     * pull away from the enemy took it deeper into the corner). 0 for frigates (never flagged) and when the map size
     * is unknown.
     */
    fun edgePit(v: SteerView, self: Int, px: Float, py: Float): Float {
        if (v.halfW <= 0f || v.halfH <= 0f || v.weight[self] <= 1f) return 0f
        val ex = v.halfW - abs(px); val ey = v.halfH - abs(py)
        val size = when { v.weight[self] >= 4f -> 2500f; v.weight[self] >= 3f -> 2000f; else -> 1750f }
        return max(pitDepth(1000f - min(ex, ey)), pitDepth(2f * size - (ex + ey)))
    }

    /** The pit's depth at [inside] su inside the corner-cheese zone (negative: outside it) ([edgePit]). */
    private fun pitDepth(inside: Float): Float {
        val ramp = ((inside + Tuning.edgeMargin) / Tuning.edgeMargin).coerceIn(0f, 1f)
        return ramp + Tuning.edgeSlope * max(0f, inside) / Tuning.edgeMargin
    }

    /**
     * How much of enemy [e]'s fire at (px, py), [d] from it, a covering ally of [self] takes (0..1): the most over the
     * allies whose hull crosses the line between them, by how far the point lies behind the ally ([RetreatField.COVER_RAMP]).
     */
    private fun shadow(v: SteerView, self: Int, e: Int, px: Float, py: Float, d: Float): Float {
        val own = v.owner[self]
        var best = 0f
        for (a in 0 until v.n) {
            if (a == self || v.owner[a] != own || v.weight[a] <= 0f || !v.cover[a]) continue
            val ax = v.x[a] - v.x[e]; val ay = v.y[a] - v.y[e]
            val behind = d - sqrt(ax * ax + ay * ay)
            if (behind <= 0f) continue
            if (segmentDist2(v.x[a], v.y[a], v.x[e], v.y[e], px, py) > v.r[a] * v.r[a]) continue
            best = max(best, min(1f, behind / RetreatField.COVER_RAMP))
            if (best >= 1f) break
        }
        return best
    }


    private fun sq(a: Float) = a * a

    /** Squared distance from point (px, py) to the segment (ax, ay)-(bx, by). */
    fun segmentDist2(px: Float, py: Float, ax: Float, ay: Float, bx: Float, by: Float): Float {
        val dx = bx - ax; val dy = by - ay
        val l2 = dx * dx + dy * dy
        var u = if (l2 > 0f) ((px - ax) * dx + (py - ay) * dy) / l2 else 0f
        u = u.coerceIn(0f, 1f)
        val cx = ax + dx * u - px; val cy = ay + dy * u - py
        return cx * cx + cy * cy
    }
}
