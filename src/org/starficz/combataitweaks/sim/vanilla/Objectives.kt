package org.starficz.combataitweaks.sim.vanilla

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.VanillaSim.Agent
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.motion.EngineLimits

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

// ---------------------------------------------------------------------------------------------- capture and ownership

/** Seconds to capture, every type (data/config/battle_objectives.json captureTime: nav_buoy, sensor_array, comm_relay). */
internal const val OBJ_CAP_TIME = 10f
/** BattleObjective.CAP_RANGE (the default ship_objective_cap_range_mod), counted to the ship's centre + 200. */
internal const val OBJ_CAP_RANGE = 500f
/** Seconds from an ownership change to the task manager's next reassign (every 0.5-1 s, admiral.md 5.2): its mean. */
internal const val OBJ_REASSIGN_DELAY = 0.75f

/**
 * One objective's capture state (BattleObjective, entities/BattleObjective.java, RC7): [owner] (0 / 1, 100 neutral),
 * the side capturing it ([capOwner]), [progress] toward [capTime] and its direction, the controlling side's rate and
 * the 1 s interval tracker's time to its next count: from the snapshot when captured (ObjectiveInfo.progress and on),
 * else a held objective starts captured, a neutral one at 0, the tracker at a rolled phase. [convertAt]: when the task
 * manager next sees an ownership change (-1 none).
 */
internal class ObjState(val id: String, val x: Float, val y: Float, val type: String, owner0: Int, phase: Float) {
    var owner = owner0
    var capOwner = owner0
    var capTime = OBJ_CAP_TIME
    var progress = if (owner0 == 100) 0f else OBJ_CAP_TIME
    var dir = 0f
    var rate = 1f
    var tick = phase
    var convertAt = -1f

    /** Starts from [o]'s captured state (BattleObjective's capProgress, capOwner, capDir, controllerCapRate, capIntervalTracker). */
    fun load(o: ObjectiveInfo) {
        if (o.progress < 0f || o.capTime <= 0f) return
        capTime = o.capTime; progress = o.progress; capOwner = if (o.capSide in 0..1) o.capSide else 100
        dir = o.capDir
        if (o.capRate > 0f) rate = o.capRate
        if (o.checkIn >= 0f) tick = o.checkIn
    }
}

/** An ownership change the sim forecast: objective [id] went from [from] to [to] (0 / 1, 100 neutral) at [time] s. */
class ObjectiveFlip(val id: String, val time: Float, val from: Int, val to: Int)

/** The snapshot's objectives as capture states; the interval tracker's random start (BattleObjective.java:58) rolled per objective. */
internal fun VanillaSim.objectiveStates(): Array<ObjState> = Array(snap.objectives.size) { k ->
    val o = snap.objectives[k]
    ObjState(o.id, o.x, o.y, o.type, o.owner, (hash(o.id) % 1000) / 1000f).also { it.load(o) }
}

/**
 * The capture state machine (BattleObjective.advance, entities/BattleObjective.java:85-170, RC7), every sim step: each
 * 1 s the side with ships (not fighters, drones or shuttles) within the cap range + 200 and none of the other's
 * controls it (both or none: neither). A side other than the owner (or neutral, or progress part way) moves the
 * progress: a fresh capture starts at 0 for the controller; the capturing side pushes it up, the other down; nobody
 * there lets it settle back (down while neutral, up while held). Under 0 the objective turns neutral, past the
 * capture time the capturer's. A ship counts within its cap range + 200 (ship_objective_cap_range_mod, 500 base; the
 * Electronic Warfare skill +500) and the controlling side caps at the best cap rate among its counted ships, at least 1
 * (ship_objective_cap_rate_mult, EW x5; ElectronicWarfare.java:100-104). Each change is logged
 * ([VanillaSim.objectiveFlips]) and sets the task conversion ([objectiveTasks]) for the next reassign.
 */
internal fun VanillaSim.objectivesStep(time: Float) {
    val objs = objStates
    if (objs.isEmpty()) return
    for (o in objs) {
        o.tick -= DT
        if (o.tick <= 0f) {
            o.tick += 1f
            var n0 = 0; var n1 = 0; var r0 = 1f; var r1 = 1f
            for (a in agents) {
                if (!alive(a) || a.owner !in 0..1) continue
                val range = if (a.ship.objCapRange >= 0f) a.ship.objCapRange else OBJ_CAP_RANGE
                if (length(a.body.x - o.x, a.body.y - o.y) >= range + 200f) continue
                val rate = if (a.ship.objCapRate >= 0f) a.ship.objCapRate else 1f
                if (a.owner == 0) { n0++; r0 = max(r0, rate) } else { n1++; r1 = max(r1, rate) }
            }
            val c = if (n0 > 0 && n1 == 0) 0 else if (n1 > 0 && n0 == 0) 1 else 100
            if (c != 100) o.rate = if (c == 0) r0 else r1
            o.dir = if (o.owner != c || c == 100 || (o.progress > 0f && o.progress < o.capTime)) when {
                o.capOwner == 100 && c != 100 -> { o.capOwner = c; o.progress = 0f; 1f }
                c != 100 -> if (c == o.capOwner) 1f else -1f
                o.progress > 0f && o.progress < o.capTime -> if (o.owner == 100) -1f else 1f
                else -> 0f
            } else 0f
        }
        o.progress += DT * o.dir * o.rate
        val from = o.owner
        if (o.progress < 0f) {
            o.owner = 100; o.capOwner = 100; o.progress = 0f; o.dir = 0f
        } else if (o.progress > o.capTime) {
            o.progress = o.capTime; o.owner = o.capOwner; o.dir = 0f
        }
        if (o.owner != from) {
            objectiveFlips += ObjectiveFlip(o.id, time + DT, from, o.owner)
            if (o.type == NAV_BUOY) navBuoyFlip(from, o.owner)
            o.convertAt = time + DT + OBJ_REASSIGN_DELAY
        }
        if (o.convertAt in 0f..time) { o.convertAt = -1f; objectiveTasks(o) }
    }
}

/** The objective at ([x], [y]) (an assignment's target location), or null. */
internal fun VanillaSim.objectiveAt(x: Float, y: Float): ObjState? {
    for (o in objStates) if (abs(o.x - x) < 1f && abs(o.y - y) < 1f) return o
    return null
}

/** [a]'s task now: the snapshot's assignment, or what an ownership change turned it into ([objectiveTasks]). */
internal fun taskKind(a: Agent): String = a.task ?: a.info?.assignment ?: ""

/**
 * The task manager's conversions on an ownership change (CombatTaskManager.java:729-759, RC7), for the ships on a task
 * on [o]: ASSAULT on an objective now its own -> DEFEND, DEFEND on one it no longer holds -> ASSAULT, CAPTURE on its
 * own -> CONTROL, CONTROL on one it lost -> CAPTURE. A CONTROL task's capacity is the weight of the enemy ships within
 * 3000 of the objective (frigate 1, destroyer 2, cruiser 3, capital 4; o0OO.java:28-82, admiral.md 5.3): with none
 * the capturers are released (no order). [I]: the refill keeps every assignee (vanilla refills by ETA up to capacity).
 */
internal fun VanillaSim.objectiveTasks(o: ObjState) {
    for (a in agents) {
        if (!alive(a)) continue
        val inf = a.info ?: continue
        if (inf.assignmentX.isNaN() || abs(inf.assignmentX - o.x) >= 1f || abs(inf.assignmentY - o.y) >= 1f) continue
        val mine = o.owner == a.owner
        when (taskKind(a)) {
            "ASSAULT" -> if (mine) a.task = "DEFEND"
            "DEFEND" -> if (!mine) a.task = "ASSAULT"
            "CAPTURE" -> if (mine) a.task = if (enemyWeightNear(a.owner, o.x, o.y, 3000f) > 0f) "CONTROL" else ""
            "CONTROL" -> if (!mine) a.task = "CAPTURE"
        }
    }
}

/** The task manager's weight (frigate 1, destroyer 2, cruiser 3, capital 4) of [owner]'s enemies within [r] of ([x], [y]). */
internal fun VanillaSim.enemyWeightNear(owner: Int, x: Float, y: Float, r: Float): Float {
    var w = 0f
    for (e in agents) {
        if (e.owner == owner || e.owner !in 0..1 || !alive(e) || length(e.body.x - x, e.body.y - y) >= r) continue
        w += when (e.ship.hullClass) { HullClass.CAPITAL -> 4f; HullClass.CRUISER -> 3f; HullClass.DESTROYER -> 2f; else -> 1f }
    }
    return w
}

// ---------------------------------------------------------------------------------------------- nav buoys

/** BattleObjectives.NAV_BUOY. */
internal const val NAV_BUOY = "nav_buoy"
/** CoordinatedManeuversScript.PER_BUOY: top speed percent per nav buoy held. */
internal const val NAV_PER_BUOY = 5f
/** CoordinatedManeuversScript.BASE_MAXIMUM: the bonus's cap (the commanders' COORDINATED_MANEUVERS_MAX adds to it). */
internal const val NAV_MAX = 20f

/**
 * A nav buoy changed hands (CoordinatedManeuversScript.updateForSide, every frame): the side that lost it drops
 * [NAV_PER_BUOY] percent of top speed, the side that took it gains it, capped at [NAV_MAX] (or the captured bonus if
 * above). Every ship of a side has the same bonus (includeSelf, :133-148), a percent mod on max speed: the cruise and
 * boosted limits scale by (1 + new / 100) / (1 + old / 100) ([I]: other percent mods on max speed are folded in).
 */
internal fun VanillaSim.navBuoyFlip(from: Int, to: Int) {
    for (a in agents) {
        if (a.navBonus < 0f || a.ship.isFighter || (a.owner != from && a.owner != to) || a.owner !in 0..1) continue
        val old = a.navBonus
        val nb = if (a.owner == to) min(max(NAV_MAX, old), old + NAV_PER_BUOY) else max(0f, old - NAV_PER_BUOY)
        if (nb == old) continue
        val f = (1f + nb / 100f) / (1f + old / 100f)
        a.navBonus = nb
        val boosted = a.baseLim === a.boostedLim
        val c = a.cruiseLim; val bl = a.boostedLim
        a.cruiseLim = EngineLimits(c.maxSpeed * f, c.acceleration, c.deceleration, c.strafeFactor, c.turnAcceleration, c.maxTurnRate)
        a.boostedLim = EngineLimits(bl.maxSpeed - c.maxSpeed + a.cruiseLim.maxSpeed, bl.acceleration, bl.deceleration, bl.strafeFactor,
            bl.turnAcceleration, bl.maxTurnRate)
        a.baseLim = if (boosted) a.boostedLim else a.cruiseLim
    }
}
