package org.starficz.combataitweaks.sim.vanilla

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.VanillaSim.Agent
import org.starficz.combataitweaks.sim.model.*

// Map objectives as vanilla plays them: the move-to maneuver the order response sends ships to a point with (capture,
// assault, control, defend, and every other move order), the objectives' capture state machine and ownership flips,
// the task conversions a flip causes and the nav buoys' top speed. Part of the vanilla-mimic sim ([VanillaSim]);
// translations of the RC7 decompile (obfuscated names), cited per function.

// ---------------------------------------------------------------------------------------------- the move-to maneuver

/**
 * The move-to maneuver's picture of the enemy (maneuvers ooOo, _c65.java:39-100, RC7), made when the maneuver starts
 * and every 0.5-1 s: the cluster picker's target, its nearest candidate and the candidates' size-weighted centroid
 * (OO0O.do); with no cluster pick, the nearest enemy within 2200 (OO0O.ø00000) stands for all three. [side]: which way
 * it slides around the centroid (+1 counter-clockwise), toward the destination's side of it.
 */
internal class MoveSteer {
    var next = 0f
    /** Target codes (agent index, -2 - fighter index; -1 none). */
    var tgt = -1
    var near = -1
    var cx = 0f
    var cy = 0f
    var side = 0f
    /** [moveAimPoint]'s output (per ship: sims run on several threads). */
    val aim = FloatArray(2)
}

/** [a]'s move-to steering state, made on first use. */
internal fun moveSteerOf(a: Agent): MoveSteer = a.moveSteer ?: MoveSteer().also { a.moveSteer = it }

/** A cluster-picker candidate ship (Maneuvers.clusterCand's rule): within 2200, at most two sizes smaller, or a destroyer. */
private fun VanillaSim.steerCand(a: Agent, e: Agent) = e.owner != a.owner && e.owner in 0..1 && alive(e) &&
    (e.ord() >= a.ord() - 2 || e.ship.hullClass == HullClass.DESTROYER) && dist(a, e) < 2200f

/**
 * The refresh (ooOo.private.new, _c65.java:39-100, RC7): OO0O.do's cluster (OO0O.java:1635-1866) gives the target, the
 * nearest candidate (not a drone) and the centroid; not a bad pick: [MoveSteer.side] is the closest turn from the
 * centroid's bearing of the ship to its bearing of the destination (_c65.java:47-55). A bad pick keeps the cluster's
 * own side, the turn from the bearing of the target to that of the centroid ([I]: vanilla recomputes it for a switched
 * target, OO0O.java:1834). No cluster pick: the nearest enemy (fighters too, not drones) within 2200, side 0.
 * Not modelled: the INTERCEPT order's target override (_c65.java:72-90) and dropping a retreating / non-combat target.
 */
internal fun VanillaSim.moveSteerRefresh(a: Agent, s: MoveSteer, time: Float) {
    s.tgt = -1; s.near = -1; s.side = 0f
    val b = a.body
    val pick = cluster(a, time)
    if (pick != null) {
        var sx = 0f; var sy = 0f; var sw = 0f; var nd = Float.MAX_VALUE
        for (e in agents) if (steerCand(a, e)) {
            val w = sizeNum(e)
            sx += e.body.x * w; sy += e.body.y * w; sw += w
            val d = dist(a, e)
            if (d < nd) { nd = d; s.near = e.index }
        }
        val small = a.ship.hullClass == HullClass.FRIGATE || a.ship.hullClass == HullClass.DESTROYER
        if (small) for (fk in fighterList.indices) if (clusterFighter(a, fk)) {
            val f = fighterList[fk].body
            sx += f.x; sy += f.y; sw += 1f
            val d = length(f.x - b.x, f.y - b.y)
            if (d < nd) { nd = d; s.near = -2 - fk }
        }
        if (sw <= 0f) return
        s.tgt = pick.first
        s.cx = sx / sw; s.cy = sy / sw
        s.side = if (!pick.second) turnDir(angleOf(b.x - s.cx, b.y - s.cy), angleOf(a.moveX - s.cx, a.moveY - s.cy))
            else tBody(s.tgt).let { t -> turnDir(angleOf(t.x - b.x, t.y - b.y), angleOf(s.cx - b.x, s.cy - b.y)) }
    } else {
        val n = nearestAnyEnemy(a, null)
        if (n == -1 || codeDist(a, n) > 2200f) return
        s.tgt = n
        val t = tBody(n)
        s.cx = t.x; s.cy = t.y
    }
    if (s.near == -1) s.near = s.tgt
}

/** Misc.getClosestTurnDirection / Utils.Ö00000(float, float): +1 turning counter-clockwise from [from] to [to], -1 the other way, 0 none. */
internal fun turnDir(from: Float, to: Float): Float {
    val r = shortestRotation(from, to)
    return if (r == 0f) 0f else if (r > 0f) 1f else -1f
}

/**
 * The move-to's heading with an enemy in its picture (ooOo.super, _c65.java:140-198, RC7): within 1000 of the point,
 * straight there; else (away from the centroid, weighted 1 - target distance / 5500, plus the slide toward [side] at
 * the rest, all dropped when the nearest is beyond 1500) + 0.5 x the way to the point (x 3 while avoiding the border).
 */
internal fun VanillaSim.moveSteerHeading(a: Agent, s: MoveSteer, time: Float): Float {
    val b = a.body
    val dx = a.moveX - b.x; val dy = a.moveY - b.y
    val d = length(dx, dy)
    if (d < 1000f) return angleOf(dx, dy)
    val t = tBody(s.tgt); val n = tBody(s.near)
    val w = (1f - length(t.x - b.x, t.y - b.y) / 5500f).coerceIn(0f, 1f)
    var ax = b.x - s.cx; var ay = b.y - s.cy
    val al = length(ax, ay)
    if (al > 0f) { ax = ax / al * w; ay = ay / al * w } else { ax = 0f; ay = 0f }
    if (s.side != 0f) {
        val p = Math.toRadians((angleOf(ax, ay) + 90f * s.side).toDouble())
        ax += cos(p).toFloat() * (1f - w); ay += sin(p).toFloat() * (1f - w)
    }
    if (length(n.x - b.x, n.y - b.y) > 1500f) { ax = 0f; ay = 0f }
    val m = if (time < a.borderUntil) 1.5f else 0.5f
    ax += dx / d * m; ay += dy / d * m
    return angleOf(ax, ay)
}

/**
 * Where the move-to aims within 2000 of its point with no enemy in its picture (OO0O.java:1010-1047 on the point, at
 * rest, RC7): the point, shifted against the ship's sideways drift by its velocity x min(10, 0.85 (distance - radius)
 * / closing speed (at least 20)) x (1 - |cos| of the drift to the bearing).
 */
internal fun VanillaSim.moveAimPoint(a: Agent, out: FloatArray) {
    val b = a.body
    val dx = a.moveX - b.x; val dy = a.moveY - b.y
    val d = length(dx, dy)
    out[0] = a.moveX; out[1] = a.moveY
    if (d >= 2000f || d <= 0f) return
    val ux = dx / d; val uy = dy / d
    var closing = b.vx * ux + b.vy * uy
    if (closing <= 10f) closing = 20f
    val sp = length(b.vx, b.vy)
    val side = if (sp > 0f) 1f - abs((-b.vx * ux - b.vy * uy) / sp) else 1f
    val k = min(10f, max(0f, (d - a.ship.collisionRadius) * 0.85f) / closing)
    out[0] = a.moveX - b.vx * side * k; out[1] = a.moveY - b.vy * side * k
}

/**
 * The move-to maneuver (ooOo, _c65.java, RC7) a move order runs for its 1-3 s. With an enemy in its picture
 * ([moveSteerRefresh]) it moves along [moveSteerHeading] facing that target (plus its broadside offset; vanilla's attack
 * module sweeps the offset for that point, AttackAIModule.java:2091-2120 [I]). Without: within 500 of the point it
 * brakes and faces the nearest enemy destroyer or bigger (OO0O.String, OO0O.java:684-713); farther it moves to
 * [moveAimPoint], facing that enemy when it is within its optimal range + 2500 and the ship moves at over half its top
 * speed, else the way it goes (_c65.java:222-306).
 */
internal fun VanillaSim.moveToSteer(a: Agent, time: Float) {
    val s = moveSteerOf(a)
    if (time >= s.next || (s.tgt != -1 && !codeAlive(s.tgt))) {
        moveSteerRefresh(a, s, time)
        s.next = time + 0.5f + 0.5f * roll(a, time, 41)
    }
    val dt = DT * a.tm()
    val cmd = strafeCmd
    cmd.fwd = false; cmd.back = false; cmd.left = false; cmd.right = false; cmd.decel = false; cmd.jetHeading = Float.NaN
    val b = a.body
    val d = length(a.moveX - b.x, a.moveY - b.y)
    val face: Float
    if (s.tgt != -1) {
        moveInDirection(a, moveSteerHeading(a, s, time), cmd)
        val t = tBody(s.tgt)
        face = angleOf(t.x - b.x, t.y - b.y) + a.broadside
    } else {
        val e = nearestEnemy(a, 3)
        if (d < 500f) {
            if (b.speed > 2f) cmd.decel = true
            face = if (e >= 0) angleOf(agents[e].body.x - b.x, agents[e].body.y - b.y) else b.facing
        } else {
            moveAimPoint(a, s.aim)
            val h = angleOf(s.aim[0] - b.x, s.aim[1] - b.y)
            moveInDirection(a, h, cmd)
            val opt = a.ranges?.gun ?: a.ship.weaponReach
            face = if (e >= 0 && dist(a, agents[e]) < opt + 2500f && b.speed > 0.5f * a.lim.maxSpeed)
                angleOf(agents[e].body.x - b.x, agents[e].body.y - b.y) else h
        }
    }
    a.backingOff = false
    mobility(a, time, d > 1500f)
    applyAndTurn(a, cmd, face, dt, time)
}
