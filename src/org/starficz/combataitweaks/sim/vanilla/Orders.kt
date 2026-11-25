package org.starficz.combataitweaks.sim.vanilla

import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.VanillaSim.Agent
import org.starficz.combataitweaks.sim.VanillaSim.Cmd
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.motion.*

// Orders and the fleet layer as they reach one vanilla ship: its assignment's escort / intercept target, the map
// border, the auto-escort, the admiral's per-ship retreat and the retreat maneuver, the behaviour module's "battle
// clearly lost", ship-ship collision avoidance and the broadside preference (maneuvers.V). Part of the vanilla-mimic sim
// ([VanillaSim]); translations of the RC7 decompile (obfuscated names), cited per function.

internal const val MV_ESCORT = 2
internal const val MV_MOVE = 3
internal const val MV_RETREAT = 4

/** The agent with id [id] on [owner]'s side (or any side when [owner] < 0), alive; -1 none. */
private fun VanillaSim.agentIndex(id: String?, owner: Int, enemy: Boolean): Int {
    if (id == null) return -1
    for (e in agents) if (e.id == id && alive(e) && (if (enemy) e.owner != owner else e.owner == owner)) return e.index
    return -1
}

/** Its assignment's target ship (INTERCEPT, or STRIKE for a non-carrier: the order response forces it, _c66.java). */
internal fun VanillaSim.orderTarget(a: Agent): Int {
    if (a.orderTarget == -2) {
        val inf = a.info
        val kind = inf?.assignment ?: ""
        a.orderTarget = if (kind == "INTERCEPT" || (kind == "STRIKE" && !inf!!.carrier)) agentIndex(inf?.assignmentTargetId, a.owner, true) else -1
    }
    return if (a.orderTarget >= 0 && alive(agents[a.orderTarget])) a.orderTarget else -1
}

/** The ship it is ordered to escort: ESCORT_OTHER_SHIP's, or an escort assignment's (light / medium / heavy). */
internal fun VanillaSim.orderEscortee(a: Agent): Int {
    if (a.orderEscort == -2) {
        val inf = a.info
        val esc = inf?.escortId ?: inf?.assignmentTargetId?.takeIf { inf.assignment.endsWith("_ESCORT") }
        a.orderEscort = agentIndex(esc, a.owner, false).takeIf { it != a.index } ?: -1
    }
    return if (a.orderEscort >= 0 && alive(agents[a.orderEscort])) a.orderEscort else -1
}

/**
 * pickManeuver's part before the target (BasicShipAI.java:707-860, RC7; the order response _c66.java, admiral.md
 * 6.2): a retreat order runs the retreat maneuver; the map border (outside the escort's 100) strafes the last target at
 * 1200 or heads for the centre with AVOIDING_BORDER; an ordered escort escorts within 2000, else moves to it; an
 * intercept beyond 2700 moves to its target. True when it set the maneuver. Before the border: the nearest AVOID task
 * target within 3500 sends it away ([avoidMove]); last, the order response's location orders ([taskMove]). Not
 * modelled: camp locations, MOVEMENT_DEST(_WHILE_SIDETRACKED).
 */
internal fun VanillaSim.pickOrders(a: Agent, time: Float): Boolean {
    a.mv = 0
    a.inPursuit = false
    if (a.retreatOrder) { a.mv = MV_RETREAT; a.maneuverLeft = 3f + jitter(a, 0f); return orderManeuver(a) }
    if (avoidMove(a, time)) return true
    val esc = orderEscortee(a)
    if (borderAvoid(a, time, esc >= 0)) return true
    if (esc >= 0) {
        val e = agents[esc]
        if (dist(a, e) < 2000f) setEscort(a, esc, 2f, time) else setMoveTo(a, e.body.x, e.body.y, 2f)
        return orderManeuver(a)
    }
    val it = orderTarget(a)
    if (it >= 0 && a.info?.assignment == "INTERCEPT" && dist(a, agents[it]) > 2700f) {
        setMoveTo(a, agents[it].body.x, agents[it].body.y, 2f)
        return orderManeuver(a)
    }
    return taskMove(a, time) && orderManeuver(a)
}

/**
 * The order response's maneuver comes with no target ship (_c66.java:98-478, RC7: every response that sets a maneuver
 * leaves its target null), so pickManeuver clears BasicShipAI.target before it sets it (BasicShipAI.java:832-835,
 * 862-864): [Agent.aiTarget] is none until the next pick that gets past the orders. The working [Agent.target] stays
 * (the systems, shields and guns read BasicShipAI.target, else MANEUVER_TARGET, else the ship target: BasicShipAI.java:
 * 403-416, OO0O.java:3280-3296). The move-to's own nearest enemy is only its MANEUVER_TARGET flag (_c65.java:108), the
 * captured target's fallback. capture16obj: tgt agreement .939, 500 "sim switched, real kept" in the move-to.
 */
private fun VanillaSim.orderManeuver(a: Agent): Boolean {
    a.orderNoTarget = true
    carrierOrderEscort(a)
    return true
}

/**
 * A carrier under an order escorts a ship on the same assignment before the order's own maneuver (BasicShipAI.java:
 * 838-860, OO0O.java:2385-2470 with no range cap, RC7): a carrier for the AI, not retreating, with an assignment (not an
 * intercept when reckless or aggressive), nobody escorting it; the nearest friendly ship its size or bigger, not a
 * phase ship, not non-combat, with no other escort, not a carrier escorting, on its assignment (type and target): an
 * escort of 3 s (2 + 1 for a carrier). capture16obj: Condors, Shepherds and Drovers escorting in reality (by
 * pickManeuver#5, L854) moved to the objective in the sim (27 mnv misses).
 */
private fun VanillaSim.carrierOrderEscort(a: Agent) {
    val inf = a.info ?: return
    if (!inf.carrier || inf.noAutoEscort || a.retreatOrder || inf.assignment.isEmpty()) return
    if (inf.assignment == "INTERCEPT" && (a.personality == "reckless" || a.aggressive)) return
    for (o in agents) if (o !== a && o.owner == a.owner && alive(o) && o.mv == MV_ESCORT && o.escortee == a.index) return
    var best = -1; var bestD = Float.MAX_VALUE
    for (x in agents) {
        if (x === a || x.owner != a.owner || !alive(x) || x.ship.isFighter || x.ord() < a.ord()) continue
        if ((x.ship.reallyPhaseShip ?: x.ship.isPhaseShip) || x.info?.nonCombat == true) continue
        if (x.mv == MV_ESCORT && x.escortee == a.index) continue
        val xi = x.info ?: continue
        if (xi.assignment != inf.assignment || xi.assignmentTargetId != inf.assignmentTargetId ||
            !(xi.assignmentX == inf.assignmentX || (xi.assignmentX.isNaN() && inf.assignmentX.isNaN())) ||
            !(xi.assignmentY == inf.assignmentY || (xi.assignmentY.isNaN() && inf.assignmentY.isNaN()))) continue
        if (xi.carrier && x.mv == MV_ESCORT) continue
        var escorts = 0
        for (o in agents) if (o !== a && o !== x && o.owner == a.owner && alive(o) && o.mv == MV_ESCORT && o.escortee == x.index) escorts++
        if (escorts >= 1) continue
        val d = dist(a, x)
        if (d < bestD) { bestD = d; best = x.index }
    }
    if (best >= 0) setEscort(a, best, 3f, 0f)
}

/** Location orders the order response moves a ship to (admiral.md 6.2; CombatAssignmentType names). */
private val MOVE_ORDERS = setOf("CAPTURE", "CONTROL", "ASSAULT", "DEFEND", "RALLY_TASK_FORCE", "RALLY_CARRIER",
    "RALLY_CIVILIAN", "RALLY_STRIKE_FORCE", "RALLY_FIGHTERS", "HARASS", "ENGAGE", "RECON")

/**
 * The order response's task orders with a location (oooO.taskResponse, admiral.md 6.2, RC7): DEFEND / CONTROL /
 * HARASS / ENGAGE with the nearest enemy to the target farther than this ship + 300, within 2000 of it and an enemy
 * within 3000: engaged (free fight). CAPTURE / ASSAULT go straight when it is the friendly nearest the objective, not
 * under high threat and the nearest enemy to it is farther than it + 500. Else, threatened (high threat, an active
 * threat, or some threat with an enemy within 1500 in the arc toward the target): with no blocker (an enemy its size
 * class or bigger in the 90 deg + arc toward the target within d + 1000) and 1500 or more to go it moves there (3 s),
 * else engaged; not threatened within 2000 with an enemy within 3000: engaged. A DEFEND on a ship within 2000 holds a
 * stand point 1000 + radii from it on the side away from the other defenders. Else a move to the target (1 s).
 * Inferred where the spec is ([I] there): the active-threat test and the arc's centre (the bearing to the target).
 */
private fun VanillaSim.taskMove(a: Agent, time: Float): Boolean {
    val inf = a.info ?: return false
    val kind = taskKind(a)
    if (kind !in MOVE_ORDERS || inf.assignmentX.isNaN()) return false
    val tx = inf.assignmentX; val ty = inf.assignmentY
    val d = length(tx - a.body.x, ty - a.body.y)
    var nearT = Float.MAX_VALUE; var nearA = Float.MAX_VALUE
    for (e in agents) {
        if (e.owner == a.owner || e.owner !in 0..1 || !alive(e)) continue
        nearT = min(nearT, length(e.body.x - tx, e.body.y - ty))
        nearA = min(nearA, dist(a, e))
    }
    // (the nearest enemy any kind, fighters too, not drones: OO0O.ø00000, _c66.java:253, 340)
    nearestAnyEnemy(a, null).takeIf { it <= -2 }?.let { nearA = min(nearA, codeDist(a, it)) }
    if ((kind == "DEFEND" || kind == "CONTROL" || kind == "HARASS" || kind == "ENGAGE") && nearT > d + 300f && d < 2000f && nearA < 3000f) return false
    val lvl = threatLevel(a)
    var direct = false
    if (kind == "CAPTURE" || kind == "ASSAULT") {
        var closest = true
        for (o in agents) if (o !== a && o.owner == a.owner && alive(o) && length(o.body.x - tx, o.body.y - ty) < d) { closest = false; break }
        // (not on an objective it already holds: _c66.java:299)
        direct = closest && lvl <= 0.5f && nearT > d + 500f && objectiveAt(tx, ty)?.owner != a.owner
    }
    if (!direct) {
        val vs = vsOf(a)
        val brg = angleOf(tx - a.body.x, ty - a.body.y)
        var inArc = false
        if (lvl > 0.1f) {
            val half = (210f - min(0.5f * a.lim.maxSpeed, 100f)) / 2f
            for (e in agents) if (e.owner != a.owner && e.owner in 0..1 && alive(e) && dist(a, e) < 1500f &&
                abs(shortestRotation(brg, angleOf(e.body.x - a.body.x, e.body.y - a.body.y))) <= half) { inArc = true; break }
        }
        val threatened = lvl > 0.5f || (vs.total > 0f && !vs.allPassiveA) || inArc
        if (threatened) {
            var blockers = 0
            if ((kind == "DEFEND" || kind == "ASSAULT" || kind == "CAPTURE" || kind == "CONTROL") && d <= 4000f) {
                val half = (90f + max(0f, 3000f - d) * 0.01f) / 2f
                val minOrd = if (a.ship.hullClass == HullClass.FRIGATE) a.ord() else max(a.ord(), 3)
                for (e in agents) if (e.owner != a.owner && e.owner in 0..1 && alive(e) && e.ord() >= minOrd && dist(a, e) < d + 1000f &&
                    abs(shortestRotation(brg, angleOf(e.body.x - a.body.x, e.body.y - a.body.y))) <= half) blockers++
            }
            if (d >= 1500f && blockers == 0) { setMoveTo(a, tx, ty, 3f); return true }
            return false
        } else if (d < 2000f) {
            // near the location the order caps the next target pick at 3000 (_c66.java:340-342, setMaxTargetRange)
            a.maxAttack = 3000f
            if (nearA < 3000f) return false
        }
    }
    var px = tx; var py = ty
    val ship = inf.assignmentTargetId?.let { id -> agents.firstOrNull { it.id == id && it.owner == a.owner } }
    if (kind == "DEFEND" && ship != null && d < 2000f) {
        // the stand point: away from the other defenders' (size-weighted) centroid
        var cx = 0f; var cy = 0f; var w = 0f
        for (o in agents) if (o !== a && o.owner == a.owner && alive(o) && o.info?.assignment == "DEFEND" && o.info.assignmentTargetId == ship.id) {
            cx += o.body.x * o.weight(); cy += o.body.y * o.weight(); w += o.weight()
        }
        if (w > 0f) {
            val ang = Math.toRadians(angleOf(a.body.x - cx / w, a.body.y - cy / w).toDouble())
            val r = 1000f + a.ship.collisionRadius + ship.ship.collisionRadius
            px = ship.body.x + cos(ang).toFloat() * r; py = ship.body.y + sin(ang).toFloat() * r
        }
    }
    setMoveTo(a, px, py, 1f)
    return true
}

/** Its side's AVOID task targets by agent index (the snapshot's [Snapshot.avoid0] / avoid1), resolved on first use. */
internal fun VanillaSim.avoided(owner: Int): BooleanArray? {
    if (owner !in 0..1) return null
    val ids = if (owner == 0) snap.avoid0 else snap.avoid1
    if (ids.isEmpty()) return null
    return avoidSets[owner] ?: BooleanArray(agents.size) { k -> agents[k].id in ids }.also { avoidSets[owner] = it }
}

/**
 * BasicShipAI's AVOID branch (BasicShipAI.java:707-766, RC7): the nearest enemy that is an AVOID task's target of its
 * side within 3500 sends it 2000 away from that ship (its bearing from it, +-45 deg rolled), or, with the nearest enemy
 * beyond 2500, to 2000 past that enemy on the line from the avoided ship; under a task order with a location, there
 * instead; a move for 3 s.
 */
private fun VanillaSim.avoidMove(a: Agent, time: Float): Boolean {
    val set = avoided(a.owner) ?: return false
    var best = -1; var bestD = 3500f
    for (e in agents) {
        if (!set[e.index] || e.owner == a.owner || !alive(e)) continue
        val d = dist(a, e)
        if (d < bestD) { bestD = d; best = e.index }
    }
    if (best < 0) return false
    val v = agents[best].body
    var ang = Math.toRadians((angleOf(a.body.x - v.x, a.body.y - v.y) + 90f * roll01(a, time, 31) - 45f).toDouble())
    var px = a.body.x + cos(ang).toFloat() * 2000f; var py = a.body.y + sin(ang).toFloat() * 2000f
    val ne = nearestEnemy(a, 0)
    if (ne >= 0 && dist(a, agents[ne]) > 2500f) {
        val nb = agents[ne].body
        ang = Math.toRadians(angleOf(nb.x - v.x, nb.y - v.y).toDouble())
        px = nb.x + cos(ang).toFloat() * 2000f; py = nb.y + sin(ang).toFloat() * 2000f
    }
    val inf = a.info
    if (inf != null && inf.assignment.isNotEmpty() && !inf.assignmentX.isNaN()) { px = inf.assignmentX; py = inf.assignmentY }
    setMoveTo(a, px, py, 3f)
    return true
}

/**
 * The map border (BasicShipAI.java:768-804, RC7): within max(500, half its longest gun + 300) of an edge (100 when
 * escorting), AVOIDING_BORDER for 5 s (2 escorting) and a strafe of its last target at 1200 for 5 s, or (no target) a
 * move to the map centre. Not when it may not avoid the border (DO_NOT_AVOID_BORDER).
 */
internal fun VanillaSim.borderAvoid(a: Agent, time: Float, escorting: Boolean): Boolean {
    val hw = snap.mapHalfW; val hh = snap.mapHalfH
    if (hw <= 0f || hh <= 0f || a.doNotAvoidBorder) return false
    var m = max(500f, (a.ranges?.maxGun ?: 0f) / 2f + 300f)
    var dur = 5f
    if (escorting) { m = 100f; dur = 2f }
    val x = a.body.x; val y = a.body.y
    if (x <= hw - m && x >= -hw + m && y <= hh - m && y >= -hh + m) return false
    a.borderUntil = time + dur
    // (its target, a fighter too: BasicShipAI.target)
    val t = tgtCode(a)
    if (t != -1 && codeAlive(t)) {
        a.badTarget = false
        a.ventStandoff = false
        setStrafe(a, 1200f, 5f, 0, codeDist(a, t), time)
    } else setMoveTo(a, 0f, 0f, 5f)
    return true
}

/**
 * The auto-escort (BasicShipAI.java:1011-1036, RC7; OO0O.java:2385-2488): no full assault, no intercept / strike order,
 * not retreating; a carrier, or a ship not reckless / aggressive that doesn't need help itself; then the nearest
 * bigger friendly (not a phase ship, within 1000 + radii, 2000 for a carrier) that needs help (after 20 s of combat:
 * overloaded / venting, flux over 0.9, hull under 0.25, a capital, or NEEDS_HELP), whose nearest smaller-or-equal
 * friendly not needing help is this ship, and nobody escorts this ship. 2 s (3 s for a carrier).
 */
internal fun VanillaSim.autoEscort(a: Agent, time: Float): Boolean {
    val inf = a.info ?: return false
    if (inf.fullAssault || inf.assignment == "INTERCEPT" || (inf.assignment == "STRIKE" && !inf.carrier)) return false
    val carrier = inf.carrier && !inf.noAutoEscort
    // (a reckless personality, not only reckless mode, and a non-combat ship: BasicShipAI.java:1013-1017)
    if (!carrier && (a.aggressive || a.personality == "reckless" || inf.nonCombatOrders || needsHelp(a, null, time))) return false
    if (carrier && inf.assignment == "SEARCH_AND_DESTROY") return false
    for (o in agents) if (o.owner == a.owner && o.mv == MV_ESCORT && o.escortee == a.index && alive(o)) return false
    var best = -1; var bestD = Float.MAX_VALUE
    for (x in agents) {
        // (the escortee's hull-spec phase flag, Ship.isPhaseShip: a Vanguard's damper slot doesn't count)
        if (x === a || x.owner != a.owner || !alive(x) || (x.ship.reallyPhaseShip ?: x.ship.isPhaseShip) || x.ord() < a.ord()) continue
        val d = dist(a, x)
        if (d > (if (carrier) 2000f else 1000f) + x.ship.collisionRadius + a.ship.collisionRadius) continue
        if (x.mv == MV_ESCORT && x.escortee == a.index) continue
        var ok = needsHelp(x, a, time)
        if (carrier) {
            var escorts = 0
            for (o in agents) if (o !== a && o.owner == a.owner && o.mv == MV_ESCORT && o.escortee == x.index && alive(o)) escorts++
            // not a non-combat ship (a carrier hull without COMBAT: a Condor), nor a carrier that is escorting itself
            // (OO0O.java:2423-2434; the 'void.super' there is N.oo0000 in the skill's decompile)
            if (escorts >= 1 || x.ord() + 1 < a.ord() || x.info?.nonCombat == true) continue
            if (x.info?.carrier == true && x.mv == MV_ESCORT) continue
            ok = true
        } else if (nearestHelper(x) != a.index) continue
        if (ok && d < bestD) { best = x.index; bestD = d }
    }
    if (best < 0 || (agents[best].ord() <= a.ord() && !carrier)) return false
    setEscort(a, best, if (carrier) 3f else 2f, time)
    return true
}

/** needsHelp (OO0O.java:2468-2487, RC7): after 20 s of combat, not asked by a reckless ship. */
internal fun VanillaSim.needsHelp(x: Agent, asker: Agent?, time: Float): Boolean {
    if (snap.time + time < 20f || asker?.reckless == true) return false
    return x.down() || x.flux() > 0.9f || hullLevelOf(x) < 0.25f || x.ship.hullClass == HullClass.CAPITAL ||
        (time < 0.5f && x.info?.flags?.contains("NEEDS_HELP") == true)
}

/** [x]'s nearest friendly at most its size within 1000 + radii that doesn't need help (OO0O.java:2489-2517). */
private fun VanillaSim.nearestHelper(x: Agent): Int {
    var best = -1; var bestD = Float.MAX_VALUE
    for (o in agents) {
        if (o === x || o.owner != x.owner || !alive(o) || o.ord() > x.ord()) continue
        val d = dist(x, o)
        if (d > 1000f + o.ship.collisionRadius + x.ship.collisionRadius || needsHelp(o, null, 0f)) continue
        if (d < bestD) { bestD = d; best = o.index }
    }
    return best
}

internal fun VanillaSim.setEscort(a: Agent, escortee: Int, dur: Float, time: Float) {
    a.mv = MV_ESCORT
    a.inPursuit = false
    a.escortee = escortee
    a.slotNext = 0f
    a.maneuverLeft = max(0.5f, dur + jitter(a, 0f))
}

internal fun VanillaSim.setMoveTo(a: Agent, x: Float, y: Float, dur: Float) {
    a.mv = MV_MOVE
    a.inPursuit = false
    a.moveX = x; a.moveY = y
    // a new move-to maneuver reads the enemy afresh (ooOo's constructor, _c65.java:31-37, RC7)
    a.moveSteer?.next = 0f
    a.maneuverLeft = max(0.5f, dur + jitter(a, 0f))
}

/**
 * The escort's threat (EscortTargetManeuverV3.Òo0000 / Öo0000, :1144-1294, RC7, on its 0.5-0.7 s refresh). Candidates:
 * enemy ships at most two sizes smaller (destroyers always) whose distance to the escort, less 0.7 x both radii, is
 * inside the larger of (its threat-evaluator entry's reach + 100; without one 700 + 200 per size above frigate) and its
 * longest gun + 100 (at least 500). Around the escortee each blocks its angular size; of the widest free gap (none: 90
 * deg behind the escortee) the edge nearer the escortee's rear (the centre when both are within 20 deg), switched to
 * the other edge when most of the escortee's other escorts are nearer this one; the threat is the candidate whose
 * bearing from the escortee is nearest that edge. Sets [Agent.escGapC] / [Agent.escGapW]. No candidate: the nearest
 * enemy, no gap. (Fighter wing leaders, vanilla's fallback candidates, are left out.) The sim took the candidate
 * nearest the escortee: capture10obj escorts sat 610 su off their real slots (spread 138), mostly in bearing.
 */
private fun VanillaSim.escortThreat(a: Agent, e: Agent, time: Float): Int {
    a.escGapC = Float.NaN; a.escGapW = 0f
    val reach = max(500f, (a.ranges?.gun ?: 0f) + 100f)
    val vs = vsOf(a)
    threatEval(a, time)
    val n = agents.size
    val cand = IntArray(n); var nc = 0
    for (o in agents) {
        if (o.owner == a.owner || o.owner !in 0..1 || !alive(o)) continue
        if (o.ord() < a.ord() - 2 && o.ship.hullClass != HullClass.DESTROYER) continue
        val r = if (vs.listed[o.index]) vs.reach[o.index] + 100f else 700f + (o.ord() - 2) * 200f
        if (dist(a, o) - 0.7f * (a.ship.collisionRadius + o.ship.collisionRadius) >= max(r, reach)) continue
        cand[nc++] = o.index
    }
    if (nc == 0) return nearestEnemy(a, 0)
    val cones = FloatArray(2 * nc)
    for (k in 0 until nc) {
        val o = agents[cand[k]]
        val d = max(1f, dist(o, e))
        cones[2 * k] = angleOf(o.body.x - e.body.x, o.body.y - e.body.y)
        cones[2 * k + 1] = Math.toDegrees((2f * o.ship.collisionRadius / d).toDouble()).toFloat()
    }
    val gap = widestFreeGap(cones) ?: floatArrayOf(e.body.facing + 180f, 90f)
    a.escGapC = gap[0]; a.escGapW = gap[1]
    val lo = gap[0] - gap[1] / 2f; val hi = gap[0] + gap[1] / 2f
    val rear = e.body.facing + 180f
    val dLo = abs(shortestRotation(lo, rear)); val dHi = abs(shortestRotation(hi, rear))
    var edge = if (dLo > dHi) hi else lo
    if (abs(dLo - dHi) < 20f) edge = gap[0]
    // the escortee's other escorts: most of them nearer one edge (in bearing from the escortee) send it to the other
    val mine = angleOf(a.body.x - e.body.x, a.body.y - e.body.y)
    val myLo = abs(shortestRotation(mine, lo)); val myHi = abs(shortestRotation(mine, hi))
    var nLo = 0f; var nHi = 0f
    for (o in agents) {
        if (o === a || o.owner != a.owner || !alive(o) || o.mv != MV_ESCORT || o.escortee != e.index) continue
        val b = angleOf(o.body.x - e.body.x, o.body.y - e.body.y)
        if (abs(shortestRotation(b, lo)) < myLo) nLo++
        if (abs(shortestRotation(b, hi)) < myHi) nHi++
    }
    val half = (nLo + nHi + 1f) / 2f
    if (nLo >= half) edge = hi
    if (nHi >= half) edge = lo
    var best = cand[0]; var bestDiff = Float.MAX_VALUE
    for (k in 0 until nc) {
        val diff = abs(shortestRotation(cones[2 * k], edge))
        if (diff < bestDiff) { bestDiff = diff; best = cand[k] }
    }
    return best
}

/**
 * The widest free arc between cones ([cones]: centre, width pairs in degrees; EscortTargetManeuverV3.Ò00000(List),
 * :1009-1069, RC7): (centre, width), null when the cones cover the whole circle.
 */
internal fun widestFreeGap(cones: FloatArray): FloatArray? {
    val m = cones.size / 2
    if (m == 0) return null
    val lo = FloatArray(m); val hi = FloatArray(m)
    for (k in 0 until m) {
        val w = min(360f, cones[2 * k + 1])
        lo[k] = normalizeAngle(cones[2 * k] - w / 2f); hi[k] = lo[k] + w
        if (w >= 360f) return null
    }
    val order = (0 until m).sortedBy { lo[it] }
    // merged covered runs on [lo0, lo0 + 360)
    val start = lo[order[0]]
    var bestC = Float.NaN; var bestW = 0f
    var end = hi[order[0]]
    for (idx in 1 until m) {
        val k = order[idx]
        if (lo[k] > end) {
            val w = lo[k] - end
            if (w > bestW) { bestW = w; bestC = end + w / 2f }
            end = hi[k]
        } else end = max(end, hi[k])
    }
    val wrap = start + 360f - end
    if (wrap > bestW) { bestW = wrap; bestC = end + wrap / 2f }
    return if (bestW > 0f) floatArrayOf(normalizeAngle(bestC), bestW) else null
}

/** Which way the escort places itself and keeps pace (EscortTargetManeuverV3.õo0000): toward its threat, else the escortee's facing. */
private fun VanillaSim.escortFacing(a: Agent, e: Agent): Float {
    val t = a.escThreat.takeIf { it >= 0 && alive(agents[it]) } ?: return e.body.facing
    return angleOf(agents[t].body.x - e.body.x, agents[t].body.y - e.body.y)
}

/**
 * The escort (EscortTargetManeuverV3.java, RC7): every 0.5-0.7 s its threat ([escortThreat]) and a slot around the
 * escortee ([pickSlot]); beyond 200 of the slot, full speed there ([escortRoute]); within 100, keep with the escortee
 * along the threat direction at its speed (brake when it is still). It faces its threat's bearing, else (within 1000 +
 * radii of the escortee) the escortee's facing, else the escortee. Not
 * modelled: slot hand-off between escorts.
 */
internal fun VanillaSim.escortMove(a: Agent, time: Float) {
    val e = agents[a.escortee]
    val dt = DT * a.tm()
    if (time >= a.slotNext) {
        a.slotNext = time + 0.5f + 0.2f * roll(a, time, 10)
        a.escThreat = escortThreat(a, e, time).let { t -> if (t >= 0) escortBlocker(a, agents[t]) else t }
        pickSlot(a, e, time)
    }
    val px = e.body.x + a.slotX; val py = e.body.y + a.slotY
    val dp = length(px - a.body.x, py - a.body.y)
    val cmd = strafeCmd
    cmd.fwd = false; cmd.back = false; cmd.left = false; cmd.right = false; cmd.decel = false
    // the heading the flocking AI holds for the jets AI (BasicShipAI.java:373, EscortTargetManeuverV3.String(), :118-172,
    // RC7): the way to its slot, every frame, near the slot too
    cmd.jetHeading = escortRoute(a, e, angleOf(px - a.body.x, py - a.body.y))
    val ef = escortFacing(a, e)
    if (dp > 200f) moveInDirection(a, escortRoute(a, e, angleOf(px - a.body.x, py - a.body.y)), cmd)
    else if (dp < 100f) {
        if (e.body.speed < 10f && a.body.speed > 5f) cmd.decel = true
        else {
            val er = Math.toRadians(ef.toDouble())
            if (cos(er).toFloat() * a.body.vx + sin(er).toFloat() * a.body.vy < e.body.speed) moveInDirection(a, ef, cmd)
        }
    }
    // it faces its threat's bearing (EscortTargetManeuverV3.java:118-170, 1051-1140, RC7: Oô0000 for the target it
    // keeps, the threat with its blocker; not the lead point, not only within reach of the escortee)
    val threat = a.escThreat.takeIf { it >= 0 && alive(agents[it]) }?.let { agents[it] }
    a.backingOff = time < a.backingOffUntil
    mobility(a, time, dp > 1500f)
    val idle = if (dist(a, e) <= radii(a, e) + 1000f) ef else angleOf(e.body.x - a.body.x, e.body.y - a.body.y)
    val face = aitOverrideFacing(a, e, threat?.let { angleOf(it.body.x - a.body.x, it.body.y - a.body.y) } ?: idle)
    applyAndTurn(a, cmd, face, dt, time, threat?.let { bearingRate(a, it) } ?: 0f)
}

/**
 * The ship in the way of [t] (EscortTargetManeuverV3.super(OoOO), :176-209, RC7): the nearest (by edge distance) enemy
 * ship nearer than [t] whose bearing lies within [t]'s and its angular sizes + 10 (+ up to 20 for how much nearer); [t]
 * when none.
 */
private fun VanillaSim.escortBlocker(a: Agent, t: Agent): Int {
    val d0 = max(1f, dist(a, t) - t.ship.collisionRadius - a.ship.collisionRadius)
    val s0 = min(150f, Math.toDegrees((t.ship.collisionRadius * 2f / d0).toDouble()).toFloat())
    val b0 = angleOf(t.body.x - a.body.x, t.body.y - a.body.y)
    var best = t.index; var bestD = Float.MAX_VALUE
    for (o in agents) {
        if (o === t || o.owner == a.owner || o.owner !in 0..1 || !alive(o) || o.ship.isFighter) continue
        val d = dist(a, o) - o.ship.collisionRadius - a.ship.collisionRadius
        if (d >= bestD || d >= d0) continue
        val s1 = min(150f, Math.toDegrees((o.ship.collisionRadius * 2f / max(1f, d)).toDouble()).toFloat())
        val arc = s0 + s1 + 10f + min(20f, max(0f, d0 - d) * 0.015f)
        if (abs(shortestRotation(b0, angleOf(o.body.x - a.body.x, o.body.y - a.body.y))) <= arc / 2f) { bestD = d; best = o.index }
    }
    return best
}

/**
 * The way to the slot (EscortTargetManeuverV3.Ò00000(float), :968-1004, RC7, ships): around the escortee and the line
 * ahead of it. The arc from its bearing to its far-ahead point's, widened by its angular size, is blocked; [wish] kept
 * inside the rest. The sim flew straight through the escortee to slots on its far side.
 */
internal fun VanillaSim.escortRoute(a: Agent, e: Agent, wish: Float): Float {
    val d = max(1f, dist(a, e))
    val toE = angleOf(e.body.x - a.body.x, e.body.y - a.body.y)
    val f = Math.toRadians(e.body.facing.toDouble())
    val ahead = angleOf(e.body.x + cos(f).toFloat() * 100000f - a.body.x, e.body.y + sin(f).toFloat() * 100000f - a.body.y)
    val turn = shortestRotation(toE, ahead)
    val centre = toE + turn * 0.5f
    val width = abs(turn) + Math.toDegrees((2f * e.ship.collisionRadius / d).toDouble()).toFloat()
    if (width >= 360f) return wish
    val gapC = centre + 180f; val gapW = 360f - width
    val off = shortestRotation(gapC, wish)
    return if (abs(off) <= gapW / 2f) wish else gapC + Math.signum(off) * gapW / 2f
}

/** The ship escort's 12 slot offsets from the threat direction, in vanilla's order (EscortTargetManeuverV3.java:420-432). */
private val SLOT_OFFSETS = floatArrayOf(135f, -135f, 105f, -105f, 45f, -45f, 15f, -15f, 75f, -75f, 165f, -165f)

/** OO0O.super(Ship, Vector2f, Vector2f, float) (OO0O.java:1481-1492): ([px], [py]) within [r] of ([cx], [cy]), or that point in the way there. */
internal fun slotBlocked(ax: Float, ay: Float, px: Float, py: Float, cx: Float, cy: Float, r: Float): Boolean {
    if (length(px - cx, py - cy) < r) return true
    val dc = max(100f, length(cx - ax, cy - ay))
    val dpp = max(100f, length(px - ax, py - ay))
    val arc = min(150f, Math.toDegrees((r * 2f / dc).toDouble()).toFloat())
    return dc < dpp && abs(shortestRotation(angleOf(cx - ax, cy - ay), angleOf(px - ax, py - ay))) <= arc / 2f
}

/**
 * The slot (EscortTargetManeuverV3.Óo0000, RC7, ships): 12 points around the escortee (+-15..165 deg off the threat
 * direction, at both radii + 400; 700 for a ship that is neither ordered to escort nor a carrier). Free ones: no
 * friendly destroyer-or-bigger (its size or bigger) within 500, the escortee (its radius + 150) not in the way and not
 * in front of it (the point the slot distance ahead of its facing, within the slot range). A ship holding back (a
 * carrier, non-combat, timid, flux over 0.9, overloaded / venting, BACK_OFF) takes the free slot farthest from its
 * threat; the others the free slot nearest the threat direction +-60 (+ 0.01 x its distance from the escort). None
 * free: the least occupied. With a threats' gap ([escortThreat]) both points are the threat's bearing kept inside it.
 * Not modelled: the hard-flux back-off.
 */
internal fun VanillaSim.pickSlot(a: Agent, e: Agent, time: Float) {
    val base = escortFacing(a, e)
    val assigned = orderEscortee(a) == e.index
    val carrier = a.info?.carrier == true && a.info.noAutoEscort != true
    val r0 = (if (assigned || carrier) 300f else 600f) + 100f + (if (a.ship.reallyPhaseShip ?: a.ship.isPhaseShip) 100f else 0f)
    val r = a.ship.collisionRadius + e.ship.collisionRadius + r0
    val ef = Math.toRadians(e.body.facing.toDouble())
    val fx = e.body.x + cos(ef).toFloat() * r; val fy = e.body.y + sin(ef).toFloat() * r
    val tIdx = a.escThreat.takeIf { it >= 0 && alive(agents[it]) }
    val back = carrier || a.info?.nonCombatOrders == true || a.personality == "timid" || a.flux() > 0.9f || a.down() ||
        time < a.backOffFlagUntil
    var p1 = Math.toRadians((base + 60f).toDouble()); var p2 = Math.toRadians((base - 60f).toDouble())
    // the threats' gap (EscortTargetManeuverV3.java:748-786, RC7): both points become the threat's bearing kept inside
    // the gap, narrowed by 90 deg (40 while the escortee is overloaded / venting over 2 s more: not for one holding
    // back), at least to half; holding back, the reference is 2,000 opposite the gap's centre instead of the threat
    var backRefX = Float.NaN; var backRefY = Float.NaN
    if (!a.escGapC.isNaN()) {
        val br = Math.toRadians((a.escGapC + 180f).toDouble())
        backRefX = e.body.x + cos(br).toFloat() * 2000f; backRefY = e.body.y + sin(br).toFloat() * 2000f
        if (tIdx != null) {
            val tight = !back && (e.overloadLeft() > 2f || (e.venting() && e.ventLeft() > 2f))
            val w = max(a.escGapW * 0.5f, a.escGapW - if (tight) 40f else 90f)
            val tb = angleOf(agents[tIdx].body.x - e.body.x, agents[tIdx].body.y - e.body.y)
            val off = shortestRotation(a.escGapC, tb)
            val ang = if (abs(off) <= w / 2f) tb else a.escGapC + Math.signum(off) * w / 2f
            p1 = Math.toRadians(ang.toDouble()); p2 = p1
        }
    }
    var pick = -1; var pickKey = Float.MAX_VALUE
    var fallback = 0; var fallbackOcc = Int.MAX_VALUE
    for (k in 0 until 12) {
        val ang = Math.toRadians((base + SLOT_OFFSETS[k]).toDouble())
        val gx = e.body.x + cos(ang).toFloat() * r; val gy = e.body.y + sin(ang).toFloat() * r
        var occ = 0
        for (o in agents) {
            if (o === a || o === e || o.owner != a.owner || !alive(o) || o.ord() < max(3, a.ord())) continue
            if (length(o.body.x - gx, o.body.y - gy) < 500f) occ++
        }
        if (occ < fallbackOcc) { fallbackOcc = occ; fallback = k }
        if (occ > 0 || slotBlocked(a.body.x, a.body.y, gx, gy, e.body.x, e.body.y, e.ship.collisionRadius + 150f) ||
            slotBlocked(a.body.x, a.body.y, gx, gy, fx, fy, r0)) continue
        val key = when {
            tIdx == null -> if (back) abs(k - 6).toFloat() else k.toFloat()
            back -> if (backRefX.isNaN()) -length(gx - agents[tIdx].body.x, gy - agents[tIdx].body.y)
                else -length(gx - backRefX, gy - backRefY)
            else -> min(length(gx - e.body.x - cos(p1).toFloat() * r, gy - e.body.y - sin(p1).toFloat() * r),
                length(gx - e.body.x - cos(p2).toFloat() * r, gy - e.body.y - sin(p2).toFloat() * r)) +
                0.01f * length(gx - a.body.x, gy - a.body.y)
        }
        if (key < pickKey) { pickKey = key; pick = k }
    }
    val ang = Math.toRadians((base + SLOT_OFFSETS[if (pick >= 0) pick else fallback]).toDouble())
    a.slotX = cos(ang).toFloat() * r; a.slotY = sin(ang).toFloat() * r
}

/** A move to a point (maneuvers ooOo, RC7): [moveToSteer] (Objectives.kt). */
internal fun VanillaSim.moveToMove(a: Agent, time: Float) = moveToSteer(a, time)

// ---------------------------------------------------------------------------------------------- retreat

/**
 * The admiral's per-ship retreat (BaseBattleStrategy.java:900-963, called every 0.75-1.25 s from the strategy tick,
 * D.java:56-71, RC7), for the AI side (owner 1; the player's side takes the player's orders): after its 20-40 s start
 * delay, with retreat orders possible, a ship out of ammo retreats; so does a hurt one (hull under hullFrac of its
 * max and under half its deployment level; hullFrac = 0.25 + 0.25 x min(1, own / enemy deployed + reserve strength))
 * or one past its CR (captured), when its local enemy share within 1500 is under 0.33.
 */
internal fun VanillaSim.admiralRetreat(a: Agent, time: Float) {
    val inf = a.info ?: return
    if (a.retreatOrder || a.owner != 1 || a.cat || !inf.canRetreat || inf.strength < 0f || snap.time + time < 30f) return
    var own = inf.ownReserve; var en = inf.enemyReserve
    var foeLocal = 0f; var ownLocal = 0.25f * deployedStrength(a)
    var bigEnemy = false
    for (e in agents) {
        if (e.owner !in 0..1 || !alive(e)) continue
        val s = deployedStrength(e) * (if (e.retreatOrder) 0.25f else 1f)
        if (e.owner == a.owner) own += s else { en += s; if (e.ord() >= 3) bigEnemy = true }
        if (e === a || dist(a, e) > 1500f) continue
        if (e.owner == a.owner) ownLocal += 0.25f * deployedStrength(e) else foeLocal += 0.25f * deployedStrength(e)
    }
    val st = a.stepper ?: return
    val maxHull = a.def?.maxHull ?: return
    if (outOfAmmo(a, bigEnemy)) { orderRetreat(a); return }
    val hullFrac = 0.25f + 0.25f * min(1f, own / max(1f, en))
    val hurt = st.hull < maxHull * hullFrac && hullLevelOf(a) < 0.5f * inf.hullAtDeploy
    if ((hurt || inf.crSpent) && foeLocal / (foeLocal + ownLocal) < 0.33f) orderRetreat(a)
}

private fun orderRetreat(a: Agent) { a.retreatOrder = true; a.maneuverLeft = 0f }

/**
 * Out of ammo (BaseBattleStrategy.java:965-988, RC7): every ammo weapon (STRIKE ones only vs destroyers or bigger, or
 * USE_VS_FRIGATES) at or under min(5 % of its max, 15) without regeneration, and at least two more of them than
 * unlimited weapons. Captured ammo (the run's spending isn't shared by the attack module).
 */
private fun VanillaSim.outOfAmmo(a: Agent, bigEnemy: Boolean): Boolean {
    val ws = a.shooter?.weapons ?: return false
    var ammoW = 0; var empty = 0; var inf = 0
    for (w in ws) {
        if (w.strike && !bigEnemy && !w.vsFrigates) continue
        if (w.ammo < 0) { inf++; continue }
        ammoW++
        if (w.ammo <= min(0.05f * w.maxAmmo, 15f) && w.ammoPerSecond <= 0f) empty++
    }
    return empty == ammoW && ammoW > 0 && inf + 2 <= ammoW
}

/**
 * The retreat maneuver (RetreatManeuver.java, RC7): toward its own map edge (side 1 up, side 0 down; the other way
 * when the enemy fleet escapes), bent into the free gap among enemies at least its size within 2000 and side edges
 * within 2500 (the gap holding the edge's direction when over 30 deg wide, else the widest; the edge direction kept
 * within a quarter of its width of its centre); the travel drive within 2000 of the edge, facing within 30 deg of it,
 * nothing big ahead (60 deg, 2500). A direct (admiral) retreat faces where it goes.
 */
internal fun VanillaSim.retreatMove(a: Agent, time: Float) {
    val dt = DT * a.tm()
    val up = (a.owner != 0) != (a.info?.enemyEscaping == true)
    val edge = if (up) 90f else 270f
    val hh = if (snap.mapHalfH > 0f) snap.mapHalfH else 10000f
    val toEdge = if (up) hh - a.body.y else a.body.y + hh
    val heading = retreatHeading(a, edge)
    val cmd = strafeCmd
    cmd.fwd = false; cmd.back = false; cmd.left = false; cmd.right = false; cmd.decel = false; cmd.jetHeading = Float.NaN
    if (!a.travel && toEdge < 2000f && abs(shortestRotation(a.body.facing, edge)) <= 30f &&
        enemyWeightIn(a, a.body.x, a.body.y, edge, 60f, 2500f, null) <= 0f) a.travel = true
    a.backingOff = time < a.backingOffUntil
    if (a.travel) {
        // the travel drive: it leaves along the edge direction at its burn speed
        cmd.fwd = true
        applyAndTurn(a, cmd, edge, dt, time)
        val r = Math.toRadians(edge.toDouble()); val v = max(a.body.speed, a.baseLim.maxSpeed + 600f)
        a.body.vx = cos(r).toFloat() * v; a.body.vy = sin(r).toFloat() * v
        return
    }
    moveInDirection(a, heading, cmd)
    applyAndTurn(a, cmd, heading, dt, time)
}

private fun VanillaSim.retreatHeading(a: Agent, edge: Float): Float {
    val blocked = BooleanArray(360)
    var any = false
    for (e in agents) {
        if (e.owner == a.owner || e.owner !in 0..1 || !alive(e) || e.ord() < a.ord()) continue
        val d = dist(a, e)
        if (d >= 2000f) continue
        val half = if (d <= e.ship.collisionRadius) 90f else Math.toDegrees(asin((e.ship.collisionRadius / d).toDouble())).toFloat()
        markArc(blocked, angleOf(e.body.x - a.body.x, e.body.y - a.body.y), half); any = true
    }
    val hw = snap.mapHalfW
    if (hw > 0f) {
        if (hw - a.body.x < 2500f) { markArc(blocked, 0f, 85f); any = true }
        if (a.body.x + hw < 2500f) { markArc(blocked, 180f, 85f); any = true }
    }
    if (!any) return edge
    var bestW = 0; var bestC = edge; var holdC = Float.NaN; var holdW = 0
    val start = (0 until 360).firstOrNull { blocked[it] } ?: return edge
    var run = 0; var from = 0
    for (j in 1..360) {
        val b = (start + j) % 360
        if (!blocked[b]) { if (run == 0) from = b; run++ }
        if ((blocked[b] || j == 360) && run > 0) {
            val c = normalizeAngle(from + run / 2f)
            if (run > bestW) { bestW = run; bestC = c }
            if (run > 30 && abs(shortestRotation(c, edge)) <= run / 2f) { holdC = c; holdW = run }
            run = 0
        }
    }
    if (bestW == 0) return edge
    val c = if (!holdC.isNaN()) holdC else bestC
    val w = if (!holdC.isNaN()) holdW else bestW
    return c + shortestRotation(c, edge).coerceIn(-0.25f * w, 0.25f * w)
}

private fun markArc(blocked: BooleanArray, centre: Float, half: Float) {
    val from = Math.floorMod((centre - half).toInt(), 360)
    val n = (2f * half).toInt().coerceIn(1, 360)
    for (j in 0 until n) blocked[(from + j) % 360] = true
}

/**
 * The behaviour module's "battle clearly lost" (N.java:165-196, RC7; every 0.25-0.75 s, not in a simulation, when
 * the side may force its ships to engage): DO_NOT_BACK_OFF for 1 s when the enemy's deployed strength is over 4 x
 * ours with 4 ships or fewer; or over 2 x ours, with the ships deployed 60 s or more over 0.75 x ours and 4 or fewer
 * deployed; or when its only deployed ship is this frigate. (Deployed fighter wings, which vanilla counts in the last
 * two, aren't agents.)
 */
internal fun VanillaSim.battleLost(a: Agent, time: Float) {
    val inf = a.info ?: return
    if (!inf.forceEngage) return
    var own = 0f; var en = 0f; var n = 0; var old = 0f
    for (e in agents) {
        if (e.owner !in 0..1 || !alive(e)) continue
        val s = deployedStrength(e) * (if (e.retreatOrder) 0.25f else 1f)
        if (e.owner != a.owner) { en += s; continue }
        own += s; n++
        if ((e.info?.deployedFor ?: 0f) + time >= 60f) old += deployedStrength(e)
    }
    val lost = (en > 4f * own && n <= 4) || (en > 2f * own && old > 0.75f * own && n <= 4) ||
        (en <= 2f * own && n == 1 && a.ship.hullClass == HullClass.FRIGATE)
    if (lost) a.doNotBackOffUntil = max(a.doNotBackOffUntil, time + 1f)
}

// ---------------------------------------------------------------------------------------------- collisions

/**
 * The captured collision avoidance goes on ([org.starficz.combataitweaks.sim.model.CollisionAvoidState]): each sticky
 * flag still set holds until its time since last set passes the window (CollisionAnalysisModule.java:516-534, RC7), so
 * the ship avoids (the maneuver doesn't steer, BasicShipAI.java:359-364) and checks every frame (:334-339) until the
 * last one drops, unless a check sets one again. Without the state (older snapshots): the captured flag for a check.
 */
internal fun VanillaSim.resumeAvoidance(a: Agent) {
    val inf = a.info ?: return
    val c = inf.collision
    var left = if (c == null && inf.avoidingCollision) DT else 0f
    if (c != null) {
        if (c.course) left = max(left, c.window - c.courseAge)
        if (c.body) left = max(left, c.window - c.bodyAge)
        if (c.missile) left = max(left, c.window - c.missileAge)
    }
    if (left > 0f) a.avoidUntil = max(a.avoidUntil, left)
}

/**
 * Ship-ship collision avoidance (CollisionAnalysisModule.java:70-547, BasicShipAI.java:492-539, RC7; movement.md 7),
 * checked every 0.05-0.08 s (every step while avoiding): ships within 2 x radius + 2000 at least its size (a frigate
 * ignores smaller frigates), not its maneuver target or escort chain; one closes at over -10 and reaches its radius
 * sum (+50) within tau = min(5, top speed / mean of acceleration and deceleration) -> avoiding for 0.25 tau more.
 */
internal fun VanillaSim.collisionCheck(a: Agent, time: Float) {
    if (time < a.avoidNext && time >= a.avoidUntil) return
    a.avoidNext = time + 0.15f
    val l = a.baseLim
    val tau = min(5f, l.maxSpeed / max(1f, 0.5f * (l.acceleration + l.deceleration)))
    val ax = a.body.x; val ay = a.body.y; val aR = a.ship.collisionRadius
    for (o in agents) {
        if (o === a || !alive(o) || o.index == a.target || !avoids(a, o)) continue
        val reach = aR + o.ship.collisionRadius
        val maxD = reach + 750f
        val dx = ax - o.body.x; val dy = ay - o.body.y
        if (abs(dx) > maxD || abs(dy) > maxD) continue
        val d2 = dx * dx + dy * dy
        if (d2 > maxD * maxD) continue
        val d = kotlin.math.sqrt(d2)
        val invD = 1f / max(1f, d)
        val closing = (dx * (o.body.vx - a.body.vx) + dy * (o.body.vy - a.body.vy)) * invD
        if (closing < -10f) continue
        val ttc = max(0f, d - reach) / max(1e-3f, closing)
        if (ttc < tau || d < reach + 50f) { a.avoidUntil = time + 0.25f * tau; return }
    }
    if (missileAvoidScan(a, tau)) a.avoidUntil = time + 0.25f * tau
}

/**
 * The missiles in the collision analysis (CollisionAnalysisModule.java:256-475, BasicShipAI.avoidMissiles, RC7): each
 * live hostile missile within radii + 1,250 that closes (or a waiting DEM: its time to fire, etaModifier - 3; its
 * standoff 2 x that x its top speed) counts when its time to the radii is under tau (a mine: 3 s, its blast range +
 * max(50, a quarter of it) added) or it is inside them + 50. A front shield takes one still over radii + 50 away and
 * over tau from its hull itself (no avoidance, no cone) and sees the rest from 10 x the radii. Each counted missile
 * blocks a cone from where it is to where it will be after min(tau, its time to contact) (x2 undefended or down),
 * widened by the radii's angular size, at most 170 deg. True when one triggers avoidance.
 */
/** Reusable visitor for [missileAvoidScan] (zero per-call lambda/ref allocation). */
internal class MissileAvoidScanner(private val sim: VanillaSim) : org.starficz.combataitweaks.sim.weapons.LiveMissileVisitor {
    private var a: Agent? = null
    private var vs: VsState? = null
    private var bx = 0f; private var by = 0f; private var bvx = 0f; private var bvy = 0f
    private var rs = 0f; private var tau0 = 0f
    private var front = false; private var noDef = false; private var omni = false; private var shieldUp = false
    private var shieldAt = 0f; private var shieldHalf = 0f
    private var trig = false

    fun scan(a: Agent, tau0: Float): Boolean {
        val ams = sim.activeMissiles
        val aOwn = a.owner
        if (ams != null && aOwn in 0..1 && ams.bySideN[aOwn] == 0) {
            a.vs?.let { it.avoidN = 0; it.avoidMissiles = false }
            return false
        }
        val vs = sim.vsOf(a)
        vs.avoidN = 0
        val b = a.body
        this.a = a; this.vs = vs; this.tau0 = tau0
        bx = b.x; by = b.y; bvx = b.vx; bvy = b.vy
        rs = a.ship.collisionRadius
        val def = a.def
        front = def?.shield == ShieldKind.FRONT
        noDef = def?.shield == ShieldKind.NONE && !a.ship.isPhaseShip
        omni = def?.shield == ShieldKind.OMNI
        shieldUp = a.stepper?.shieldUp == true
        shieldAt = if (omni && !vs.desired.isNaN()) vs.desired else b.facing + (def?.shieldOffset ?: 0f)
        shieldHalf = max(0f, (def?.shieldArc ?: 0f) - 10f) / 2f
        trig = false
        if (ams != null && aOwn in 0..1) {
            val n = ams.bySideN[aOwn]
            val list = ams.bySide[aOwn]
            val pad = rs + 1251f
            for (k in 0 until n) list[k]!!.forEachLiveNear(bx, by, pad, this)
        } else {
            val sims = sim.catMissileSims
            if (sims.isNotEmpty()) {
                val owners = sim.catMissileOwner
                val pad = rs + 1251f
                for (mk in sims.indices) if (owners[mk] == aOwn) sims[mk].forEachLiveNear(bx, by, pad, this)
            } else {
                sim.forEachHostileMissile(a, this)
            }
        }
        vs.avoidMissiles = trig
        return trig
    }

    override fun visit(
        x: Float, y: Float, vx: Float, vy: Float, radius: Float, owner: Int, damage: Float, maxSpeed: Float,
        etaModifier: Float, targetId: String?, isMine: Boolean, mineRange: Float, untilBlast: Float, isGuided: Boolean,
        kind: DamageKind,
    ) {
        var r = rs + radius
        if (isMine) r += mineRange + max(50f, mineRange * 0.25f)
        val dx = bx - x; val dy = by - y
        val maxD = r + 1250f
        if (abs(dx) > maxD + 1f || abs(dy) > maxD + 1f) return
        val d = length(dx, dy)
        if (d > maxD) return
        // the pre-filter (CollisionAnalysisModule.java:167-231)
        var edge = d - rs
        if (etaModifier < 0f) edge += etaModifier * max(maxSpeed, 50f) * 1.5f
        val edge0 = edge
        if (front && edge < 2000f) edge *= 0.25f
        if (edge > damage) return
        val a = a!!; val vs = vs!!
        var ignore = omni && a.flux() < 0.9f && a.ord() >= 4 && damage < 1000f
        val ux = dx / max(1f, d); val uy = dy / max(1f, d)
        val rvx = vx - bvx; val rvy = vy - bvy
        if (!ignore && shieldUp && !isMine) {
            val inArc = abs(shortestRotation(shieldAt, angleOf(-dx, -dy))) <= shieldHalf
            if (inArc) {
                val cost = (a.def?.fluxPerDamage ?: 1f) * (a.def?.shieldDamageTakenMult ?: 1f) * damage
                if (cost < 0.05f * a.fluxAvailable() && cost < 1000f) ignore = true
            } else {
                val opening = ux * rvx + uy * rvy
                if (opening < -rs * 0.1f && opening < -10f && edge0 > rs * 0.1f) ignore = true
            }
        }
        val tau = if (isMine) 3f else tau0
        val closing = ux * rvx + uy * rvy
        var eta = if (closing > 0f) max(0f, d - rs) / closing else Float.MAX_VALUE
        var dem = false
        var hold = r
        if (etaModifier < 0f) {
            val wait = etaModifier - 3f; val sp = max(maxSpeed, 50f)
            eta = (d - rs) / sp + wait; hold = -wait * sp * 2f; dem = true
        }
        var shieldTakes = ignore
        if (front) { if (d > hold + 50f && eta > tau) shieldTakes = true; hold *= 10f }
        val ttc = if (dem) eta else if (closing > 0f) max(0f, d - hold) / closing else Float.MAX_VALUE
        if ((closing >= -10f || dem) && (ttc < tau || d < hold + 50f) && !shieldTakes) {
            trig = true
            var k = min(tau, ttc)
            if (noDef || a.down()) k *= 2f
            val a0 = angleOf(-dx, -dy)
            val ex = x + rvx * k - bx; val ey = y + rvy * k - by
            val d1 = max(1f, length(ex, ey))
            val turn = shortestRotation(a0, angleOf(ex, ey))
            val h0 = min(180f, 360f * r / (6.28f * max(1f, d)))
            val h1 = min(180f, 360f * r / (6.28f * d1))
            val width = min(170f, abs(turn) + h0 + h1)
            val mid = a0 + turn / 2f + (if (d < d1) -1f else 1f) * Math.signum(turn) * (h1 - h0) / 2f
            if (vs.avoidN * 2 + 2 > vs.avoidCones.size) vs.avoidCones = vs.avoidCones.copyOf(vs.avoidCones.size * 2)
            vs.avoidCones[vs.avoidN * 2] = mid; vs.avoidCones[vs.avoidN * 2 + 1] = width; vs.avoidN++
        }
    }
}

internal fun VanillaSim.missileAvoidScan(a: Agent, tau0: Float): Boolean =
    (missileAvoidScanner ?: MissileAvoidScanner(this).also { missileAvoidScanner = it }).scan(a, tau0)

/**
 * The evasion heading while avoiding missiles (CollisionAnalysisModule.java:555-667, RC7, its last branch): in each free
 * gap its centre turned [skew] toward the wish, kept inside the gap; the one nearest the wish. No gap: the wish.
 */
internal fun missileEvasionHeading(blocked: BooleanArray, want: Float, skew: Float): Float {
    val n = blocked.size
    val start = (0 until n).firstOrNull { blocked[it] } ?: return want
    var best = want; var bestDiff = Float.MAX_VALUE
    var run = 0; var from = 0
    for (j in 1..n) {
        val k = (start + j) % n
        if (!blocked[k]) { if (run == 0) from = k; run++ }
        if ((blocked[k] || j == n) && run > 0) {
            val width = run * 360f / n
            val centre = from * 360f / n + width / 2f
            val h = centre + (Math.signum(shortestRotation(centre, want)) * skew).coerceIn(-width / 2f, width / 2f)
            val diff = abs(shortestRotation(h, want))
            if (diff < bestDiff) { bestDiff = diff; best = h }
            run = 0
        }
    }
    return best
}


/**
 * Which ships the collision module avoids (CollisionAnalysisModule.java:70-165, RC7): not its escort chain; one its size
 * or bigger, or a smaller one that "matters": its own mass at most 0.75 x the other's, or its hull under 2 x the
 * other's mass. Older snapshots (no mass): a frigate ignores smaller frigates, bigger ships ignore smaller ships.
 */
internal fun VanillaSim.avoids(a: Agent, o: Agent): Boolean {
    if (a.mv == MV_ESCORT && a.escortee == o.index) return false
    if (o.mv == MV_ESCORT && o.escortee == a.index) return false
    if (o.ord() >= a.ord() && a.ship.mass > 0f) return true
    if (a.ship.mass > 0f && o.ship.mass > 0f)
        return a.ship.mass <= 0.75f * o.ship.mass || (a.stepper?.hull ?: Float.MAX_VALUE) < 2f * o.ship.mass
    if (o.ord() < a.ord()) return false
    return !(a.ship.hullClass == HullClass.FRIGATE && o.ship.hullClass == HullClass.FRIGATE && o.ship.collisionRadius < a.ship.collisionRadius)
}

/**
 * While avoiding: the heading nearest to 3 x the maneuver's wished direction + the velocity's (CAM:553-665) outside
 * every avoided ship's cone (from where it is to where it will be after min(tau, time to collision), widened by its
 * angular size, at most 170 deg); the engines fly it at full speed, the facing stays the maneuver's.
 */
internal fun VanillaSim.avoidSteer(a: Agent, cmd: Cmd) {
    val b = a.body
    var fx = 0f; var sx = 0f
    if (cmd.fwd) fx += 1f; if (cmd.back) fx -= 1f; if (cmd.left) sx += 1f; if (cmd.right) sx -= 1f
    var wx: Float; var wy: Float
    if (fx != 0f || sx != 0f) {
        val h = Math.toRadians((b.facing + angleOf(fx, sx)).toDouble())
        wx = cos(h).toFloat(); wy = sin(h).toFloat()
    } else if (b.speed > 30f) { wx = b.vx / b.speed; wy = b.vy / b.speed }
    else { val h = Math.toRadians(b.facing.toDouble()); wx = cos(h).toFloat(); wy = sin(h).toFloat() }
    if (b.speed > 10f) { wx = 3f * wx + b.vx / b.speed; wy = 3f * wy + b.vy / b.speed }
    val want = angleOf(wx, wy)
    val l = a.baseLim
    val tau = min(5f, l.maxSpeed / max(1f, 0.5f * (l.acceleration + l.deceleration)))
    val blocked = BooleanArray(72)
    for (o in agents) {
        if (o === a || !alive(o) || o.index == a.target || !avoids(a, o)) continue
        val d = dist(a, o)
        val reach = a.ship.collisionRadius + o.ship.collisionRadius
        if (d > reach + 750f) continue
        val rvx = o.body.vx - b.vx; val rvy = o.body.vy - b.vy
        val ux = (b.x - o.body.x) / max(1f, d); val uy = (b.y - o.body.y) / max(1f, d)
        val closing = ux * rvx + uy * rvy
        val ttc = if (closing > 0f) max(0f, d - reach) / closing else tau
        val k = min(tau, ttc)
        val a0 = angleOf(o.body.x - b.x, o.body.y - b.y)
        val a1 = angleOf(o.body.x + rvx * k - b.x, o.body.y + rvy * k - b.y)
        val half = if (d <= reach) 90f else Math.toDegrees(asin((reach / d).toDouble())).toFloat()
        val span = shortestRotation(a0, a1)
        val lo = min(0f, span) - half; val hi = max(0f, span) + half
        val width = min(170f, hi - lo)
        var ang = a0 + lo
        var s = 0f
        while (s <= width) { blocked[Math.floorMod(((ang + s) / 5f).toInt(), 72)] = true; s += 5f }
    }
    val vs = vsOf(a)
    if (vs.avoidMissiles && vs.avoidN > 0) {
        // avoiding missiles: their cones too, then the evasion heading (45 deg toward the wish, 10 when down)
        for (c in 0 until vs.avoidN) {
            val w = vs.avoidCones[c * 2 + 1]; val from = vs.avoidCones[c * 2] - w / 2f
            var s = 0f
            while (s <= w) { blocked[Math.floorMod(((from + s) / 5f).toInt(), 72)] = true; s += 5f }
        }
        val heading = missileEvasionHeading(blocked, want, if (a.down()) 10f else 45f)
        cmd.fwd = false; cmd.back = false; cmd.left = false; cmd.right = false; cmd.decel = false; cmd.jetHeading = Float.NaN
        moveInDirection(a, heading, cmd)
        return
    }
    var best = -1; var bestDiff = Float.MAX_VALUE
    for (k in 0 until 72) {
        if (blocked[k]) continue
        val diff = abs(shortestRotation(want, k * 5f + 2.5f))
        if (diff < bestDiff) { bestDiff = diff; best = k }
    }
    val heading = if (best < 0) want else best * 5f + 2.5f
    cmd.fwd = false; cmd.back = false; cmd.left = false; cmd.right = false; cmd.decel = false; cmd.jetHeading = Float.NaN
    moveInDirection(a, heading, cmd)
}

// ---------------------------------------------------------------------------------------------- broadside

/**
 * The broadside preference (maneuvers/V.java:36-197, RC7), re-scored on the strafe's slow update: for directions every
 * 10 deg from the facing (not 100-260 deg off, front shields within their arc - 20), the weapons that can hit a point
 * at max(0.8 r, r - 0.75 radius) (r = optimal gun range - 100): enabled, with ammo, not DO_NOT_AIM / GUIDED_POOR
 * missiles; in arc + its angular size (+20 hardpoints) and range + 22.5 + radius (+300 within 15 deg of the nose);
 * weighted S1 M3 L7, PD turrets 0 (PD hardpoints x0.5), hardpoints x1.25. The best left and right directions against
 * the nose: 0 when the nose is within 0.5 of both or nothing scores; ties go to the rolled side. Returns the facing
 * offset from the bearing (minus V's direction), as the capture's best facing offset was.
 */
internal fun VanillaSim.broadsideOffset(a: Agent, time: Float): Float {
    val ws = a.shooter?.weapons ?: return a.ship.bestFacingOffset
    val r0 = (a.ranges?.gun ?: return a.ship.bestFacingOffset) - 100f
    // the sweep reads only the captured weapons, ranges and shield (fixed per run): scored once per ship
    val sc = a.broadsideScan ?: broadsideSweep(a, ws, r0).also { a.broadsideScan = it }
    val nose = sc[0]; val bestL = sc[1]; val dirL = sc[2]; val bestR = sc[3]; val dirR = sc[4]
    val v = when {
        nose >= bestL - 0.5f && nose >= bestR - 0.5f -> 0f
        bestL <= 0f && bestR <= 0f -> 0f
        bestL > bestR -> dirL
        bestR > bestL -> dirR - 360f
        else -> if (roll(a, (time / 45f).toInt() * 45f, 11) < 0.5f) dirL else dirR - 360f
    }
    return -v
}

/** [broadsideOffset]'s sweep: nose score, best left score and direction, best right score and direction. */
internal fun broadsideSweep(a: Agent, ws: List<SimWeapon>, r0: Float): FloatArray {
    val reach = max(0.8f * r0, r0 - 0.75f * a.ship.collisionRadius)
    val def = a.def
    val front = def?.shield == ShieldKind.FRONT
    var bestL = 0f; var dirL = 0f; var offL = Float.MAX_VALUE
    var bestR = 0f; var dirR = 0f; var offR = Float.MAX_VALUE
    var nose = 0f
    var rel = 0f
    while (rel < 360f) {
        val rear = if (front) rel > max(0f, def!!.shieldArc - 20f) / 2f && rel < 360f - max(0f, def.shieldArc - 20f) / 2f
            else rel > 100f && rel < 260f
        if (rel == 0f || !rear) {
            val px = cos(Math.toRadians(rel.toDouble())).toFloat() * reach
            val py = sin(Math.toRadians(rel.toDouble())).toFloat() * reach
            val s = broadsideScore(a, ws, px, py)
            if (rel == 0f) nose = s
            val off = min(rel, 360f - rel)
            if (rel < 180f && rel > 0f) { if (s > bestL || (s == bestL && off < offL)) { bestL = s; dirL = rel; offL = off } }
            else if (rel > 0f) { if (s > bestR || (s == bestR && off < offR)) { bestR = s; dirR = rel; offR = off } }
            // the nose counts on both sides (first and last direction of vanilla's sweep)
            if (rel == 0f) { bestL = s; dirL = 0f; offL = 0f; bestR = s; dirR = 360f; offR = 0f }
        }
        rel += 10f
    }
    return floatArrayOf(nose, bestL, dirL, bestR, dirR)
}

private fun broadsideScore(a: Agent, ws: List<SimWeapon>, px: Float, py: Float): Float {
    var score = 0f
    for (w in ws) {
        if (w.ammo == 0 || w.disabledFor > 0f) continue
        if (w.missile != null && w.aimHint == 1) continue
        val dx = px - w.mountX; val dy = py - w.mountY
        val d = max(1f, length(dx, dy))
        var ang = 2f * 30f / (2f * Math.PI.toFloat() * d) * 360f
        if (w.hardpoint) ang += 20f
        var rr = a.ship.collisionRadius
        if (abs(shortestRotation(w.slotAngle, 0f)) < 15f) rr += 300f
        if (abs(shortestRotation(w.slotAngle, angleOf(dx, dy))) > (w.arc + ang) / 2f || d > w.range + 22.5f + rr) continue
        var wt = when (w.size) { 3 -> 7f; 2 -> 3f; else -> 1f }
        if (w.pd) wt *= if (w.hardpoint) 0.5f else 0f
        if (w.hardpoint) wt *= 1.25f
        score += wt
    }
    return score
}
