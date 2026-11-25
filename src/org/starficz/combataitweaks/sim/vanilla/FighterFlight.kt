package org.starficz.combataitweaks.sim.vanilla

import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.VanillaSim.Agent
import org.starficz.combataitweaks.sim.VanillaSim.Fighter
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.motion.*

// How the vanilla sim's fighters fly (sim/vanilla/Fighters.kt has the wings, bays, carriers and targets). Ported from
// the RC7 decompile (com.fs.starfarer.combat.ai): movement/maneuvers/AttackRunManeuver (the run, the pass, the
// angled approach, leader_no_swarm, arrival matching with the carrier's other wings), R (the leader's spread from
// other wings and from its carrier's line of fire), movement/maneuvers/EscortTargetManeuverV3 (the fighter escort:
// its slots, the threat it intercepts, support wings' stand-off), movement/maneuvers/M (wingmen: formation slots,
// swarming, the smooth follower SmoothMovementModuleCombatCopy) and FighterWingFormation.

/** Move toward [ang] at [speed] (the engine AI's heading and speed). */
internal fun moveAt(f: Fighter, ang: Float, speed: Float, dt: Float = DT) {
    val rad = ang * DEG_TO_RAD
    Motion.steerToVelocity(f.body, f.lim, cos(rad) * speed, sin(rad) * speed, dt)
}

/** No movement command this step: it drifts on (or brakes). */
internal fun coast(f: Fighter, brake: Boolean, dt: Float = DT) = Motion.step(f.body, f.lim, 0f, 0f, brake, dt)

/** The heading of unit([a]) + unit([b]) x [k] (a spread or a nudge added to a heading). */
internal fun blend(a: Float, b: Float, k: Float): Float {
    val ra = a * DEG_TO_RAD; val rb = b * DEG_TO_RAD
    return angleOf(cos(ra) + cos(rb) * k, sin(ra) + sin(rb) * k)
}

/** A wing's leader: retreat (to its side's edge), escort its ship, or its attack run; its spread first. */
internal fun VanillaSim.flyLeader(f: Fighter, w: Wing, time: Float, dt: Float = DT) {
    spreadStep(w, f, time)
    when {
        w.mode == FLY_RETREAT || (w.mode == FLY_ESCORT && (w.escort < 0 || !alive(agents[w.escort]))) -> {
            f.target = -1
            val ang = if (f.ship.owner == 0) 270f else 90f
            moveAt(f, ang, f.lim.maxSpeed, dt)
            Motion.turnToward(f.body, f.lim, ang, dt)
        }
        w.mode == FLY_ESCORT -> escortFly(f, w, agents[w.escort], time, dt)
        else -> attackRun(f, w, time, dt)
    }
}

/**
 * The leader's spread (ai/R.java:34-130, RC7), every 0.25-0.5 s: away from its side's other wings' leaders within
 * 300 (weight 1 - d / 300) and from the line from its carrier to its target within 300; the weight is the largest.
 * When it has spread out it rests 2-4 s (FINISHED_SPREADING).
 */
internal fun VanillaSim.spreadStep(w: Wing, l: Fighter, time: Float) {
    if (time < w.spreadQuietUntil) { w.spreadOn = false; return }
    if (time < w.spreadNext) return
    w.spreadNext = time + 0.25f + 0.25f * w.draw()
    var sx = 0f; var sy = 0f; var wmax = 0f
    for (o in wingList) {
        if (o === w) continue
        val l2 = o.leader ?: continue
        if (l2.dead || l2.ship.owner != l.ship.owner) continue
        val dx = l.body.x - l2.body.x; val dy = l.body.y - l2.body.y
        val d = length(dx, dy)
        if (d > 300f || d < 1e-3f) continue
        val k = 1f - d / 300f
        wmax = max(wmax, k); sx += dx / d * k; sy += dy / d * k
    }
    val c = w.carrier
    val mt = if (w.mode == FLY_ATTACK) w.target else w.escTarget
    if (c != null && mt != -1 && tAlive(mt)) {
        val tb = tBody(mt)
        val ex = tb.x - c.body.x; val ey = tb.y - c.body.y
        val len2 = ex * ex + ey * ey
        val u = if (len2 < 1e-6f) 0f else (((l.body.x - c.body.x) * ex + (l.body.y - c.body.y) * ey) / len2).coerceIn(0f, 1f)
        val dx = l.body.x - (c.body.x + ex * u); val dy = l.body.y - (c.body.y + ey * u)
        val d = length(dx, dy)
        if (d < 300f && d > 1e-3f) { val k = 1f - d / 300f; wmax = max(wmax, k); sx += dx / d * k; sy += dy / d * k }
    }
    if (length(sx, sy) < 0.1f) {
        if (w.spreadOn) w.spreadQuietUntil = time + 2f + 2f * w.draw()
        w.spreadOn = false
    } else { w.spreadOn = true; w.spreadW = wmax; w.spreadAngle = angleOf(sx, sy) }
}

/** The part of [t]'s velocity toward [b] (OO0O.Ò00000(Vector2f, Vector2f, Vector2f, Vector2f): its closing speed). */
internal fun closingOf(t: Body, b: Body): Float {
    val dx = b.x - t.x; val dy = b.y - t.y
    val d = length(dx, dy)
    return if (d < 1e-3f) 0f else (t.vx * dx + t.vy * dy) / d
}

/** A leader's speed toward [t] for the arrival matching: (max(10, top speed) + t's closing) x (1 - off-heading / 180); -1 under 10. */
internal fun approachSpeed(l: Fighter, t: Body): Float {
    var v = max(10f, l.lim.maxSpeed) + closingOf(t, l.body)
    if (v < 10f) return -1f
    val heading = if (l.body.speed < 10f) l.body.facing else angleOf(l.body.vx, l.body.vy)
    v *= 1f - min(180f, abs(shortestRotation(angleOf(t.x - l.body.x, t.y - l.body.y), heading))) / 180f
    return v
}

/**
 * Arrival matching (AttackRunManeuver.super.new, AttackRunManeuver.java:65-172, RC7), every 0.25-0.5 s while 1,000 or
 * more from the target: a wing that would reach the 1,000 + attack-offset line before one of its carrier's other
 * wings on a run slows to arrive with it (at least 75, less the target's closing speed).
 */
internal fun VanillaSim.arrivalStep(w: Wing, l: Fighter, time: Float) {
    if (time < w.capNext) return
    w.capNext = time + 0.25f + 0.25f * w.draw()
    w.capOn = false; w.cap = 1000f
    val t = w.target
    val c = w.carrier ?: return
    if (t == -1 || !alive(c) || w.role == ROLE_SUPPORT) return
    val cf = carriers[c.index] ?: return
    val tb = tBody(t); val tr = tRadius(t)
    val d3 = length(l.body.x - tb.x, l.body.y - tb.y) - tr
    if (d3 < 1000f) return
    val v6 = approachSpeed(l, tb)
    if (v6 < 0f) return
    var best = 10000f; var behind = false
    for (o in cf.wings) {
        if (o === w || o.role == ROLE_SUPPORT || o.mode != FLY_ATTACK) continue
        val l2 = o.leader ?: continue
        if (l2.returning) continue
        val v21 = approachSpeed(l2, tb)
        if (v21 < 0f) continue
        val d35 = length(l2.body.x - tb.x, l2.body.y - tb.y) - tr
        val t25 = (d3 - 1000f - w.attackOffset) / v6
        val t26 = (d35 - 1000f - o.attackOffset) / v21
        if (t25 < t26) { behind = true; best = min(best, (d3 - 1000f - w.attackOffset) / t26) }
    }
    best = max(75f, best - closingOf(tb, l.body))
    w.capOn = behind && best < v6
    if (w.capOn) w.cap = best
}

/**
 * AttackRunManeuver (AttackRunManeuver.java:174-414, RC7) for the leader: at full speed for the target or its lead
 * point when closing (relative velocity within ~70 degrees of the line), facing it; within 50 + its radius the pass
 * (POST_ATTACK_RUN, 1-2 s): on along its velocity while turning to face the target, then round again. The spread
 * bends the approach (not inside the run range) and the pass; attack_at_an_angle aims beside the target,
 * leader_no_swarm turns away after a close pass; the arrival matching caps its speed.
 */
internal fun VanillaSim.attackRun(f: Fighter, w: Wing, time: Float, dt: Float = DT) {
    val tgt = w.target
    if (tgt == -1 || !tAlive(tgt)) { coast(f, true, dt); f.target = -1; return }
    arrivalStep(w, f, time)
    f.target = tgt
    val tb = tBody(tgt); val r = tRadius(tgt)
    val fx = f.body.x; val fy = f.body.y
    val dx = tb.x - fx; val dy = tb.y - fy
    val d = length(dx, dy)
    var ax = tb.x; var ay = tb.y
    val rvx = f.body.vx - tb.vx; val rvy = f.body.vy - tb.vy
    val rv = length(rvx, rvy)
    if (d > 1f && rv > 1f && (dx * rvx + dy * rvy) / (d * rv) > 0.33f) {
        // the lead point at 1,000/s (no attacking group: AttackRunManeuver.java:254-272), unless it strays over 0.75 d
        val tt = d / 1000f
        val lx = tb.x + tb.vx * tt; val ly = tb.y + tb.vy * tt
        if (length(lx - tb.x, ly - tb.y) <= 0.75f * d) { ax = lx; ay = ly }
    }
    w.inRun = d < w.attackRunRange + 0.75f * r
    if (time >= f.postRunUntil && d < 50f + r) f.postRunUntil = time + 1f + fighterDraw(f.seed, f.draws++)
    val capF = if (w.capOn && w.cap < f.lim.maxSpeed) w.cap / f.lim.maxSpeed else 1f
    var face = angleOf(ax - fx, ay - fy)
    var move: Float
    if (time < f.postRunUntil) {
        move = if (f.body.speed > 1f) angleOf(f.body.vx, f.body.vy) else face
        if (w.spreadOn && w.spreadW > 0.1f) move = blend(move, w.spreadAngle, w.spreadW * 1.5f * capF)
    } else {
        val side = if (w.atAngle) (f.minRange - 200f + 0.5f * r).coerceIn(0f, 2000f) else 0.01f
        if (w.atAngle && d < w.attackRunRange * 2f + 0.75f * r) face = angledApproach(f, w, ax, ay, side)
        if (w.leaderNoSwarm) face = noSwarm(f, w, d, face, side, time)
        move = face
        if (w.spreadOn && w.spreadW > 0f && !w.inRun) {
            move = blend(angleOf(ax - fx, ay - fy), w.spreadAngle, w.spreadW * 1.5f * capF)
            face = move
        }
    }
    moveAt(f, move, if (w.capOn) min(f.lim.maxSpeed, w.cap) else f.lim.maxSpeed, dt)
    // over the matched speed: slowed by 2 x its acceleration a second (AttackRunManeuver.java:396-403)
    val s = f.body.speed
    if (s > w.cap) { val ns = max(w.cap, s - f.lim.acceleration * dt * 2f); f.body.vx *= ns / s; f.body.vy *= ns / s }
    Motion.turnToward(f.body, f.lim, face, dt)
}

/**
 * attack_at_an_angle (AttackRunManeuver.java:288-328): aim at one of the two points [side] from the aim point at the
 * angle that grazes it (keep_at_range: up to 45 degrees less as the gap shrinks), the one nearer where it is headed
 * (5 s on); a BOX formation shifts it 100.
 */
internal fun angledApproach(f: Fighter, w: Wing, ax: Float, ay: Float, side: Float): Float {
    val d = length(f.body.x - ax, f.body.y - ay)
    var k = side / max(1f, d)
    var over = 0f
    if (k > 1f) { over = k - 1f; k = 1f }
    if (k < 0f) k = 0f
    var ang = asin(k) * RAD_TO_DEG
    if (w.keepAtRange) ang -= min(45f, over * 45f)
    val base = angleOf(f.body.x - ax, f.body.y - ay)
    val r1 = (base + ang) * DEG_TO_RAD; val r2 = (base - ang) * DEG_TO_RAD
    var px = ax + cos(r1) * side; var py = ay + sin(r1) * side
    val qx = ax + cos(r2) * side; val qy = ay + sin(r2) * side
    val hx = ax + f.body.vx * 5f; val hy = ay + f.body.vy * 5f
    if (length(hx - qx, hy - qy) < length(hx - px, hy - py)) { px = qx; py = qy }
    if (w.formation == FORM_BOX) {
        val rb = (f.body.facing - 90f) * DEG_TO_RAD
        px += -100f * cos(rb); py += -100f * sin(rb)
    }
    return angleOf(px - f.body.x, py - f.body.y)
}

/**
 * leader_no_swarm (AttackRunManeuver.java:332-368): close to the target it holds its heading for d / speed (1-10 s,
 * WING_NEAR_ENEMY), then turns away for attack-run range / speed + 2 s (WING_SHOULD_GET_SOME_DISTANCE: facing
 * 45-180 degrees off the target, more the closer it is).
 */
internal fun noSwarm(f: Fighter, w: Wing, d: Float, face: Float, side: Float, time: Float): Float {
    val near = time < w.nearUntil; val was = time < w.wasNearUntil; val far = time < w.distUntil
    if (!near && !was && !far) {
        if (d < side + 200f) {
            val t = (d / max(1f, f.lim.maxSpeed)).coerceIn(1f, 10f)
            w.nearUntil = time + t; w.wasNearUntil = time + t + 1f
        }
    } else if (!near && was && !far) {
        w.distUntil = time + w.attackRunRange / max(1f, f.lim.maxSpeed) + 2f
    } else if (far) {
        val k = (1f - (d - w.attackRunRange) / max(1f, w.attackRunRange / 2f)).coerceIn(0f, 1f)
        return face + 180f * (0.25f + 0.75f * k)
    } else if (near && f.body.speed > 1f) return angleOf(f.body.vx, f.body.vy)
    return face
}

/**
 * The fighters pull back to rebuild (OO0O.Óo0000, OO0O.java:63-115): their carrier pulls back and they are bombers,
 * or its rate is 0.5 or less, or under 0.9 with the wing short (2-3: under 2, 4: 3, 5: 4, 6: 5).
 */
internal fun VanillaSim.regrouping(w: Wing): Boolean {
    val c = w.carrier ?: return false
    val cf = carriers[c.index] ?: return false
    if (!cf.pullBack) return false
    if (w.bomber && w.range > 0f) return true
    val r = sharedRate(cf)
    if (r <= 0.5f) return true
    if (r > 0.9f) return false
    val m = w.flying
    return when (w.size) { 2, 3 -> m < 2; 4 -> m < 3; 5 -> m < 4; 6 -> m < 5; else -> false }
}

/** Escort slot [k] of 12 around [e] (EscortTargetManeuverV3.java:397-505): 30 degrees apart from its facing, out to its radii + 200 at the sides. */
internal fun slotX(w: Wing, e: Agent, k: Int, radii: Float): Float = e.body.x + slotOff(w, k, radii, true)
internal fun slotY(w: Wing, e: Agent, k: Int, radii: Float): Float = e.body.y + slotOff(w, k, radii, false)
internal fun slotOff(w: Wing, k: Int, radii: Float, x: Boolean): Float {
    val deg = (k * 30) % 360
    val off = min(deg, 360 - deg).toFloat()
    val d = radii + 200f * min(1f, off / 90f)
    val rad = (w.escFacing + k * 30f) * DEG_TO_RAD
    return (if (x) cos(rad) else sin(rad)) * d
}

/**
 * The escort's refresh (EscortTargetManeuverV3, every 0.5-0.7 s; Òo0000 / Öo0000 / Óo0000, :214-231, :393-836,
 * :1145-1313): the enemy it sets its facing by (simplified: the nearest of Öo0000's candidates, ships within their
 * reach before fighter leaders, else the nearest ship); the threat it guards against (an enemy fighter within
 * 1,200 (support 2,000) + radii of the escorted ship, else the nearest enemy to it there; target_escort_target
 * support: the escorted ship's carrier target); and its slot: next to the nearest slot to the threat (bombers and
 * fighters regrouping: the farthest), a random one with an enemy within 1,500, else the nearest to 60 degrees either
 * side of its facing (40 with the escorted ship down), bombers and regrouping fighters the farthest from the enemy.
 */
internal fun VanillaSim.escortRefresh(w: Wing, l: Fighter, e: Agent, time: Float) {
    w.escNext = time + 0.5f + 0.2f * w.draw()
    val foe = 1 - l.ship.owner
    val radii = l.ship.collisionRadius + e.ship.collisionRadius
    val ref = escortRef(l, foe)
    w.escRef = ref
    w.escFacing = if (ref != -1) { val b = tBody(ref); angleOf(b.x - e.body.x, b.y - e.body.y) } else e.body.facing
    val supportish = w.role == ROLE_SUPPORT || w.range <= 0f
    val r1 = (if (supportish) 2000f else 1200f) + radii
    var thr = nearestFighterTo(e.body.x, e.body.y, foe, r1)
    if (thr == -1) {
        val x = nearestAny(l.body.x, l.body.y, foe)
        if (x != -1) {
            val b = tBody(x)
            if (length(b.x - l.body.x, b.y - l.body.y) <= r1 && length(b.x - e.body.x, b.y - e.body.y) <= r1) thr = x
        }
    }
    if (supportish && w.targetEscortTarget) {
        val ecf = carriers[e.index]
        val ct = if (ecf != null && ecf.target >= 0) ecf.target else carrierOwnTarget(e)
        if (ct >= 0 && agents[ct].owner != e.owner && dist(e, agents[ct]) < r1) thr = ct
    }
    w.escThreat = thr
    val near = nearestAny(e.body.x, e.body.y, foe).let { it != -1 && tBody(it).let { b -> length(b.x - e.body.x, b.y - e.body.y) < 1500f } }
    val back = (w.bomber && w.range > 0f) || regrouping(w)
    var k: Int
    if (thr != -1) k = slotBy(w, e, radii, tBody(thr), !back)
    else if (near) {
        if (!back) {
            if (w.escRandom < 0 || length(slotX(w, e, w.escRandom, radii) - l.body.x, slotY(w, e, w.escRandom, radii) - l.body.y) < 50f)
                w.escRandom = (w.draw() * 12f).toInt().coerceIn(0, 11)
            k = w.escRandom
        } else k = 6
    } else if (back) {
        val n = nearestAny(l.body.x, l.body.y, foe)
        k = if (n != -1) slotBy(w, e, radii, tBody(n), false) else 6
    } else k = slotBeside(w, e, l, radii)
    w.escSlotX = slotX(w, e, k, radii) - e.body.x
    w.escSlotY = slotY(w, e, k, radii) - e.body.y
}

/** The second-nearest slot to [b] ([second]) or the farthest. */
internal fun slotBy(w: Wing, e: Agent, radii: Float, b: Body, second: Boolean): Int {
    var k1 = -1; var d1 = Float.MAX_VALUE; var k2 = -1; var d2 = Float.MAX_VALUE; var kf = 0; var df = -1f
    for (k in 0 until 12) {
        val d = length(slotX(w, e, k, radii) - b.x, slotY(w, e, k, radii) - b.y)
        if (d < d1) { k2 = k1; d2 = d1; k1 = k; d1 = d } else if (d < d2) { k2 = k; d2 = d }
        if (d > df) { df = d; kf = k }
    }
    return if (second) max(0, k2) else kf
}

/** The slot nearest to 60 degrees either side of the escort's facing (40 with the escorted ship down over 2 s), ties by its distance. */
internal fun slotBeside(w: Wing, e: Agent, l: Fighter, radii: Float): Int {
    val a = if (max(e.overloadLeft(), if (e.venting()) e.ventLeft() else 0f) > 2f) 40f else 60f
    val r = 200f + radii
    val ra = (w.escFacing + a) * DEG_TO_RAD; val rb = (w.escFacing - a) * DEG_TO_RAD
    val px = e.body.x + cos(ra) * r; val py = e.body.y + sin(ra) * r
    val qx = e.body.x + cos(rb) * r; val qy = e.body.y + sin(rb) * r
    var best = 0; var bestS = Float.MAX_VALUE
    for (k in 0 until 12) {
        val sx = slotX(w, e, k, radii); val sy = slotY(w, e, k, radii)
        val s = min(length(sx - px, sy - py), length(sx - qx, sy - qy)) + 0.01f * length(l.body.x - sx, l.body.y - sy)
        if (s < bestS) { bestS = s; best = k }
    }
    return best
}

/**
 * The escort's enemy (EscortTargetManeuverV3.Öo0000, simplified to the nearest): enemy ships whose surface (0.7 x
 * radii) is within the larger of their threat range + 100 and its optimal range + 100 (at least 500), else enemy
 * fighter leaders so near, else the nearest enemy ship (OO0O.String). A target code; -1: none.
 */
internal fun VanillaSim.escortRef(l: Fighter, foe: Int): Int {
    if (foe != 0 && foe != 1) return -1
    val band = max(500f, l.optRange + 100f)
    var best = -1; var bestD = Float.MAX_VALUE
    for (q in 0 until fighterFoeN[foe]) {
        val s = agents[fighterFoes[foe][q]]
        val d = dist2(l, s.body) - 0.7f * (l.ship.collisionRadius + s.ship.collisionRadius)
        if (d < max(s.threatRange() + 100f, band) && d < bestD) { bestD = d; best = s.index }
    }
    if (best != -1) return best
    for (w in wingList) {
        val l2 = w.leader ?: continue
        if (l2.dead || l2.ship.owner != foe) continue
        val d = dist2(l, l2.body) - 0.7f * (l.ship.collisionRadius + l2.ship.collisionRadius)
        if (d < max(700f - 200f, band) && d < bestD) { bestD = d; best = -2 - l2.index }
    }
    if (best != -1) return best
    return nearestShipTo(l.body.x, l.body.y, foe, 0)
}

internal fun dist2(f: Fighter, b: Body) = length(b.x - f.body.x, b.y - f.body.y)

/**
 * A nearer enemy ship in the way to [t] (EscortTargetManeuverV3.super(OoOO), :178-212): within the angle both
 * subtend (+10, + up to 20 for the gap), nearer to its surface; else [t].
 */
internal fun VanillaSim.blockedBy(f: Fighter, t: Int): Int {
    val tb = tBody(t)
    val gap = dist2(f, tb) - tRadius(t) - f.ship.collisionRadius
    if (gap <= 1f) return t
    val foe = 1 - f.ship.owner
    if (foe != 0 && foe != 1) return t
    val a3 = min(150f, tRadius(t) * 2f / gap * RAD_TO_DEG)
    val ang = angleOf(tb.x - f.body.x, tb.y - f.body.y)
    var best = t; var bestD = Float.MAX_VALUE
    for (q in 0 until fighterFoeN[foe]) {
        val s = agents[fighterFoes[foe][q]]
        if (s.index == t) continue
        val g = dist2(f, s.body) - s.ship.collisionRadius - f.ship.collisionRadius
        if (g >= gap || g >= bestD || g <= 1f) continue
        val arc = a3 + min(150f, s.ship.collisionRadius * 2f / g * RAD_TO_DEG) + 10f + min(20f, max(0f, gap - g) * 0.015f)
        if (abs(shortestRotation(ang, angleOf(s.body.x - f.body.x, s.body.y - f.body.y))) <= arc / 2f) { bestD = g; best = s.index }
    }
    return best
}

/**
 * The fighter escort (EscortTargetManeuverV3.Ó00000, :234-387, RC7) for the leader: it faces what it guards against
 * (the threat, else the escort's enemy, any nearer ship in the way); a fighter wing (not support, not regrouping)
 * goes for it once it comes within 700 + radii of the escorted ship; support wings stand off (keep within a third
 * of the gap to it, back off when nearer than its range); else to its slot (full speed over 100 away or spreading,
 * matching the escorted ship within 50).
 */
internal fun VanillaSim.escortFly(f: Fighter, w: Wing, e: Agent, time: Float, dt: Float = DT) {
    f.target = -1
    if (time >= w.escNext) escortRefresh(w, f, e, time)
    val radii = f.ship.collisionRadius + e.ship.collisionRadius
    var t = if (w.escThreat != -1 && tAlive(w.escThreat)) w.escThreat else -1
    if (t == -1 && w.escRef != -1 && tAlive(w.escRef)) t = w.escRef
    if (t >= 0) t = blockedBy(f, t)
    w.escTarget = t
    val de = dist2(f, e.body)
    val face = if (t != -1) { val b = tBody(t); angleOf(b.x - f.body.x, b.y - f.body.y) }
        else if (de <= radii + 200f) w.escFacing else angleOf(e.body.x - f.body.x, e.body.y - f.body.y)
    val supportish = w.role == ROLE_SUPPORT || w.range <= 0f
    if (t != -1 && !supportish && !regrouping(w)) {
        val b = tBody(t)
        if (length(b.x - e.body.x, b.y - e.body.y) < 700f + radii) { approach(f, t, dt); return }
    }
    Motion.turnToward(f.body, f.lim, face, dt)
    if (t != -1 && supportish && !e.down() && !w.stayInFront && standOff(f, w, e, t, dt)) return
    val sx = e.body.x + w.escSlotX; val sy = e.body.y + w.escSlotY
    val ds = length(sx - f.body.x, sy - f.body.y)
    val spread = w.spreadOn && w.spreadW > 0.5f
    if (ds > 100f || spread) {
        var mv = angleOf(sx - f.body.x, sy - f.body.y)
        if (spread) mv = blend(mv, w.spreadAngle, w.spreadW * 1.5f)
        moveAt(f, mv, f.lim.maxSpeed, dt)
    } else if (ds < 50f) {
        if (e.body.speed < 10f && f.body.speed > 5f) coast(f, true, dt) else moveAt(f, w.escFacing, e.body.speed, dt)
    } else coast(f, false, dt)
}

/** Support wings' stand-off (EscortTargetManeuverV3.java:333-365): back to the escorted ship, along the spread, or away from [t]. */
internal fun VanillaSim.standOff(f: Fighter, w: Wing, e: Agent, t: Int, dt: Float = DT): Boolean {
    val b = tBody(t)
    val keep = f.optRange + 0.75f * tRadius(t)
    val distT = dist2(f, b); val det = length(b.x - e.body.x, b.y - e.body.y); val dfe = dist2(f, e.body)
    if (dfe > det * 0.33f) { moveAt(f, angleOf(e.body.x - f.body.x, e.body.y - f.body.y), f.lim.maxSpeed, dt); return true }
    if (w.spreadOn && w.spreadW > 0.5f && abs(shortestRotation(angleOf(f.body.x - b.x, f.body.y - b.y), w.spreadAngle)) < 120f) {
        moveAt(f, w.spreadAngle, f.lim.maxSpeed, dt); return true
    }
    if (distT < keep - 100f || (distT < det + 100f && distT < keep + 1000f)) {
        moveAt(f, angleOf(f.body.x - b.x, f.body.y - b.y), f.lim.maxSpeed, dt); return true
    }
    return false
}

/**
 * Going for an escort threat (EscortTargetManeuverV3.String.super, :854-891): at full speed for its lead point (at its
 * own top speed), offset to the side of the enemy ships' centre by the angle that passes its optimal range + a
 * quarter of the target's radius away (+60 once inside it, none beyond 1.5 x); facing it from within that + 200.
 */
internal fun VanillaSim.approach(f: Fighter, t: Int, dt: Float = DT) {
    val b = tBody(t)
    val keep = f.optRange + 0.25f * tRadius(t)
    val tt = dist2(f, b) / max(1f, f.lim.maxSpeed)
    val lx = b.x + b.vx * tt; val ly = b.y + b.vy * tt
    val d5 = length(lx - f.body.x, ly - f.body.y)
    val a6 = angleOf(lx - f.body.x, ly - f.body.y)
    var a9 = asin((keep / max(1e-3f, sqrt(keep * keep + d5 * d5))).coerceIn(0f, 1f)) * RAD_TO_DEG
    if (d5 < keep) a9 += 60f else if (d5 > keep * 1.5f) a9 = 0f
    val heading = a6 + sideSign(f, b) * a9
    moveAt(f, heading, f.lim.maxSpeed, dt)
    Motion.turnToward(f.body, f.lim, if (d5 < keep + 200f) a6 else heading, dt)
}

/**
 * Which way to circle a target (OO0O.super(Ship, OoOO, boolean), OO0O.java:1970-2028): toward the size-weighted centre
 * of the enemy ships within 2,200 (1 if it lies counter-clockwise of the target, within 180 degrees), -1 without one
 * (fewer than two ships).
 */
internal fun VanillaSim.sideSign(f: Fighter, b: Body): Float {
    val foe = 1 - f.ship.owner
    if (foe != 0 && foe != 1) return -1f
    var n = 0; var sw = 0f; var cx = 0f; var cy = 0f
    for (q in 0 until fighterFoeN[foe]) {
        val s = agents[fighterFoes[foe][q]]
        if (dist2(f, s.body) >= 2200f) continue
        val k = when (s.ship.hullClass) { HullClass.DESTROYER -> 2f; HullClass.CRUISER -> 3f; HullClass.CAPITAL -> 4f; else -> 1f }
        n++; sw += k; cx += s.body.x * k; cy += s.body.y * k
    }
    if (n < 2 || sw <= 0f) return -1f
    val a5 = normalizeAngle(angleOf(b.x - f.body.x, b.y - f.body.y))
    val a6 = normalizeAngle(angleOf(cx / sw - f.body.x, cy / sw - f.body.y))
    var d = a6 - a5
    if (d < 0f) d += 360f
    return if (d == 0f || d == 360f) -1f else if (d < 180f) 1f else -1f
}

/**
 * A wingman (maneuvers/M.java, RC7): its formation slot behind the leader (FighterWingFormation: V, CLAW, BOX or
 * DIAMOND, 4 leader radii apart), followed by the smooth mover SmoothMovementModuleCombatCopy (top speed the
 * leader's + 50, rapid_reform faster), which sets its velocity. Every 0.25-0.5 s (x4 target_escort_target) it picks
 * a swarm target near its slot: an enemy fighter, a ship (frigate or bigger), the leader's target (bombers: only it,
 * while the leader is on its run); within its range + 150 (+500 bombers) + half the target's radius + the role's swarm
 * distance (bombers 0, fighters 200, interceptors 500, assault 75, support 100; none with wingmen_no_swarm or while
 * regrouping), it faces it and moves up to that distance from its slot toward the ring at 0.75 x its optimal range.
 */
internal fun VanillaSim.flyWingman(f: Fighter, w: Wing, lead: Fighter?, time: Float, dt: Float = DT) {
    if (lead == null) { coast(f, true, dt); return }
    val heading = if (lead.body.speed <= 1f || w.bomber) lead.body.facing else angleOf(lead.body.vx, lead.body.vy)
    formationSlot(w, f.slot, 4f * lead.ship.collisionRadius, heading)
    val px = lead.body.x + w.tmpX; val py = lead.body.y + w.tmpY
    var swarm = when (w.role) { ROLE_BOMBER -> 0f; ROLE_INTERCEPTOR -> 500f; ROLE_ASSAULT -> 75f; ROLE_SUPPORT -> 100f; else -> 200f }
    if (w.wingmenNoSwarm || regrouping(w)) swarm = 0f
    if (time >= f.swarmNext) {
        f.swarmNext = time + (0.25f + 0.25f * fighterDraw(f.seed, f.draws++)) / (if (w.targetEscortTarget) 4f else 1f)
        f.swarm = pickSwarm(f, w, px, py, swarm)
    }
    f.target = if (w.mode == FLY_ATTACK) w.target else -1
    val s = if (f.swarm != -1 && tAlive(f.swarm)) f.swarm else -1
    var tx = px; var ty = py; var tvx = lead.body.vx; var tvy = lead.body.vy
    val face: Float
    if (s == -1 || w.matchLeaderFacing) {
        val ds = length(px - f.body.x, py - f.body.y)
        face = if (ds > swarm + 300f && ds > 20f) angleOf(px - f.body.x, py - f.body.y) else lead.body.facing
    } else {
        val b = tBody(s)
        face = angleOf(b.x - f.body.x, b.y - f.body.y)
        if (swarm > 0f) {
            val sr = tRadius(s)
            val ring = 0.75f * f.optRange + 0.75f * sr
            val d9 = length(b.x - px, b.y - py)
            if (d9 <= f.optRange + sr + swarm && ringPoint(px, py, min(swarm, d9), b.x, b.y, ring, f.body.x, f.body.y, w)) {
                tx = w.tmpX; ty = w.tmpY; tvx = f.body.vx; tvy = f.body.vy
            }
        }
    }
    follow(f, tx, ty, tvx, tvy, max(f.lim.maxSpeed, lead.lim.maxSpeed + 50f + if (w.rapidReform) 0.33f * f.lim.maxSpeed else 0f),
        f.lim.acceleration * if (w.rapidReform) 1.25f else 1f, dt)
    Motion.turnToward(f.body, f.lim, face, dt)
}

/** A wingman's swarm target near its slot (maneuvers/M.String.new, M.java:152-198), a target code; -1: none. */
internal fun VanillaSim.pickSwarm(f: Fighter, w: Wing, px: Float, py: Float, swarm: Float): Int {
    val reach = (f.gun?.shooter?.maxRange ?: f.optRange) + 150f + if (w.bomber) 500f else 0f
    val cur = f.swarm
    if (cur != -1 && tAlive(cur) && length(tBody(cur).x - px, tBody(cur).y - py) < reach + 0.5f * tRadius(cur)) return cur
    val foe = 1 - f.ship.owner
    val leaderT = if (w.mode == FLY_ATTACK && w.target != -1 && tAlive(w.target) && (!w.bomber || w.inRun)) w.target else -1
    for (k in 0 until 3) {
        val c = when {
            w.bomber -> if (k == 0) leaderT else -1
            w.targetEscortTarget -> when (k) { 0 -> leaderT; 1 -> nearestFighterTo(px, py, foe, 5000f); else -> nearShip(px, py, foe) }
            else -> when (k) { 0 -> nearestFighterTo(px, py, foe, 5000f); 1 -> nearShip(px, py, foe); else -> leaderT }
        }
        if (c == -1) continue
        val b = tBody(c)
        if (length(b.x - px, b.y - py) <= reach + 0.5f * tRadius(c) + swarm) return c
    }
    return -1
}

/** The nearest enemy ship (frigate or bigger) within 5,000 of (x, y). */
internal fun VanillaSim.nearShip(x: Float, y: Float, foe: Int): Int {
    val s = nearestShipTo(x, y, foe, 2)
    return if (s >= 0 && length(agents[s].body.x - x, agents[s].body.y - y) <= 5000f) s else -1
}

/**
 * Where the circle of radius [r1] round the slot meets the ring of radius [r2] round the target, the point nearer
 * the fighter (com.fs.util.A circle intersection); into [Wing.tmpX] / [Wing.tmpY]; false: they don't meet.
 */
internal fun ringPoint(ax: Float, ay: Float, r1: Float, bx: Float, by: Float, r2: Float, fx: Float, fy: Float, w: Wing): Boolean {
    val dx = bx - ax; val dy = by - ay
    val d = length(dx, dy)
    if (d < 1e-3f || d > r1 + r2 || d < abs(r1 - r2)) return false
    val a = (r1 * r1 - r2 * r2 + d * d) / (2f * d)
    val h = sqrt(max(0f, r1 * r1 - a * a))
    val mx = ax + a * dx / d; val my = ay + a * dy / d
    val ox = -dy / d * h; val oy = dx / d * h
    val p1x = mx + ox; val p1y = my + oy; val p2x = mx - ox; val p2y = my - oy
    if (length(p1x - fx, p1y - fy) <= length(p2x - fx, p2y - fy)) { w.tmpX = p1x; w.tmpY = p1y } else { w.tmpX = p2x; w.tmpY = p2y }
    return true
}

/** Formation slot [k]'s offset from the leader (FighterWingFormation.getFormationOffset), [sp] apart, into [Wing.tmpX] / [Wing.tmpY]. */
internal fun formationSlot(w: Wing, k: Int, sp: Float, heading: Float) {
    if (k <= 0) { w.tmpX = 0f; w.tmpY = 0f; return }
    var fwd = 0f; var left = 0f
    when (w.formation) {
        FORM_DIAMOND -> {
            val d = sp / 1.41f
            when (k) {
                1 -> { fwd = -d; left = d }; 2 -> { fwd = -d; left = -d }; 3 -> { fwd = -2f * d }
                4 -> { fwd = -2f * d; left = 2f * d }; 5 -> { fwd = -2f * d; left = -2f * d }
                6 -> { fwd = -3f * d; left = d }; 7 -> { fwd = -3f * d; left = -d }; 8 -> { fwd = -4f * d }
            }
        }
        FORM_BOX -> when (k) {
            1 -> left = -sp; 2 -> fwd = -sp; 3 -> { fwd = -sp; left = -sp }; 4 -> left = -2f * sp
            5 -> { fwd = -sp; left = -2f * sp }; 6 -> fwd = -2f * sp; 7 -> { fwd = -2f * sp; left = -sp }
            8 -> { fwd = -2f * sp; left = -2f * sp }; 9 -> left = -3f * sp; 10 -> { fwd = -sp; left = -3f * sp }
            11 -> { fwd = -2f * sp; left = -3f * sp }
        }
        else -> {
            // V: +-130 degrees, CLAW: +-(90 - 15 x rank), rank x the spacing out
            val rank = (k + 1) / 2
            val s = if (k % 2 == 1) 1f else -1f
            val a = if (w.formation == FORM_CLAW) 90f * s - rank * s * 15f else 130f * s
            val r = (heading + a) * DEG_TO_RAD
            w.tmpX = cos(r) * sp * rank; w.tmpY = sin(r) * sp * rank
            return
        }
    }
    val r = heading * DEG_TO_RAD
    val c = cos(r); val sn = sin(r)
    w.tmpX = fwd * c - left * sn; w.tmpY = fwd * sn + left * c
}

/**
 * SmoothMovementModuleCombatCopy.advance (smooth cap): accelerate (at most [acc]) toward 3 x the gap to (tx, ty) plus
 * the velocity gap to (tvx, tvy) scaled by its catch-up time + 0.75; over [top] it eases down (at least 50/s); the
 * fighter takes its velocity and moves with it (maneuvers/M.java:299-321).
 */
internal fun follow(f: Fighter, tx: Float, ty: Float, tvx: Float, tvy: Float, top: Float, acc: Float, dt: Float = DT) {
    val b = f.body
    var sx = (tx - b.x) * 3f; var sy = (ty - b.y) * 3f
    var wx = tvx - b.vx; var wy = tvy - b.vy
    val k = (if (acc > 0f) length(wx, wy) / acc else 0f) + 0.75f
    wx *= k; wy *= k
    sx += wx; sy += wy
    val sl = length(sx, sy)
    var mag = sl / (dt * dt)
    if (mag > acc) mag = acc
    if (sl > 1e-6f && acc > 0f) { b.vx += sx / sl * mag * dt; b.vy += sy / sl * mag * dt }
    val v = b.speed
    if (v >= top && v > 0f) {
        var dec = max(max(v - top, 50f), 2f * mag)
        if (dec * dt > v - top) dec = (v - top) / dt
        b.vx -= b.vx / v * dec * dt; b.vy -= b.vy / v * dec * dt
    }
    b.x += b.vx * dt; b.y += b.vy * dt
}

/**
 * Home to land (HeadToTargetWhileAvoidingEnemiesManeuver, then the landing maneuver O.java: within 200 of its landing
 * spot it lands, 3 s): it is out of the fight from there ([Fighter.landAt]). Its carrier lost: it stops returning.
 */
internal fun VanillaSim.flyHome(f: Fighter, w: Wing, time: Float, dt: Float = DT) {
    f.target = -1
    val c = w.carrier
    if (c == null || !alive(c)) { f.returning = false; return }
    val dx = c.body.x - f.body.x; val dy = c.body.y - f.body.y
    val d = length(dx, dy)
    if (d < 200f + 0.5f * c.ship.collisionRadius) {
        f.dead = true; f.sink.gone = true; f.queue.clear(); f.holdFire = true
        f.landAt = time + 3f
        return
    }
    steerTo(f, c.body.x, c.body.y, c.body.vx, c.body.vy, angleOf(dx, dy), dt)
}

/** Toward ([px], [py]) moving with ([vx], [vy]) (closing at up to 2/s of the gap, top speed at most), facing [face]. */
internal fun steerTo(f: Fighter, px: Float, py: Float, vx: Float, vy: Float, face: Float, dt: Float = DT) {
    var dvx = vx + (px - f.body.x) * 2f
    var dvy = vy + (py - f.body.y) * 2f
    val s = length(dvx, dvy)
    val v = f.lim.maxSpeed
    if (s > v) { dvx *= v / s; dvy *= v / s }
    Motion.steerToVelocity(f.body, f.lim, dvx, dvy, dt)
    Motion.turnToward(f.body, f.lim, face, dt)
}
