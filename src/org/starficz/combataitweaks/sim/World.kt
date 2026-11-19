package org.starficz.combataitweaks.sim

import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The predicted battlefield for one batch.
 *
 * The **base world** is simulated once: every ship keeps its current engine inputs for a few seconds, then coasts,
 * turning toward its nearest enemy. A **branch** re-simulates one protected ship doing one thing (its [OwnPlan]) while
 * every enemy that commits to killing it pursues it; everyone else is shared with the base world.
 *
 * @param targetingRadius distance from a ship's centre to the protected ship's edge, as vanilla measures it
 * (SettingsAPI.getTargetingRadius), keyed (protected ship id, other ship id). Missing pairs fall back to the protected
 * ship's collision radius.
 * @param ownTargetRadius the other way round: from the protected ship's centre to another ship's edge, keyed
 * (protected ship id, other ship id); only its targets are needed. Missing pairs fall back to the other's collision
 * radius.
 */
class World(
    val ships: List<SimShip>,
    val params: SimParams,
    private val targetingRadius: Map<String, Map<String, Float>> = emptyMap(),
    private val ownTargetRadius: Map<String, Map<String, Float>> = emptyMap(),
) {
    val byId: Map<String, SimShip> = ships.associateBy { it.id }
    private val roots = ships.filter { !it.isModule }
    private val modulesByParent = ships.filter { it.isModule }.groupBy { it.parentId!! }

    val base: Map<String, Timeline> = simulateBase()

    /** The range ship [id] closes to on [otherId] advancing (its engagement range, as the pursuit flies it). */
    fun approachRange(id: String, otherId: String): Float? {
        val p = byId[id] ?: return null
        val o = byId[otherId] ?: return null
        return Pursuit.approachDistance(p, ownTargetRadius[p.id]?.get(o.id) ?: o.collisionRadius)
    }

    private companion object {
        const val NEAREST_EVERY = 4
        /** P counts as an enemy's possible target when at most this much farther than its nearest other choice. */
        const val TARGET_MARGIN = 400f
        /** Re-picks checked (on base paths) every this many seconds over the first half of the commit window. */
        const val REPICK_EVERY = 2f
        /**
         * A standoff pushed farther than this beyond its target's own standoff range (another hostile behind the
         * ship) keeps the target's range instead: no point on the line is out of reach, so the sim shows the cost.
         */
        const val MAX_STANDOFF_PUSH = 1000f
        /** The fleet forecast re-picks every ship's nearest hostile this often (steps; 20 = 1 s). */
        const val FLEET_RETARGET_EVERY = 20
        /** The fleet forecast's nearest hostile per ship (its guns' preference) is refreshed this often (steps). */
        const val NEAREST_FIRE_EVERY = 5
    }

    /** A stable pseudo-random share in [0, 1) from [key]: staggers ships' re-picks the same way every batch. */
    private fun phase(key: String): Float = ((key.hashCode().toLong() and 0x7fffffffL) % 1000L) / 1000f

    /**
     * The hostile mover [k] picks: the nearest; with [sizePreference] (vanilla's pickers), a cruiser or capital takes
     * the nearest cruiser or capital when there is one. -1 when there is no hostile.
     */
    private fun nearestHostile(k: Int, movers: List<SimShip>, px: FloatArray, py: FloatArray, sizePreference: Boolean): Int {
        val big = sizePreference && (movers[k].hullClass == HullClass.CRUISER || movers[k].hullClass == HullClass.CAPITAL)
        var best = Float.MAX_VALUE; var pick = -1
        var bestBig = Float.MAX_VALUE; var pickBig = -1
        for (j in movers.indices) {
            if (movers[j].owner == movers[k].owner) continue
            val dx = px[j] - px[k]; val dy = py[j] - py[k]
            val d = dx * dx + dy * dy
            if (d < best) { best = d; pick = j }
            if (big && (movers[j].hullClass == HullClass.CRUISER || movers[j].hullClass == HullClass.CAPITAL) && d < bestBig) {
                bestBig = d; pickBig = j
            }
        }
        return if (pickBig >= 0) pickBig else pick
    }

    fun targetingRadius(protectedShip: SimShip, other: SimShip): Float =
        targetingRadius[protectedShip.id]?.get(other.id) ?: protectedShip.collisionRadius

    // ---------------------------------------------------------------------------------------------------------- base

    private fun simulateBase(): Map<String, Timeline> {
        val steps = params.steps
        val timelines = HashMap<String, Timeline>(ships.size * 2)
        ships.forEach { timelines[it.id] = Timeline(steps) }

        val rootTimelines = Array(roots.size) { timelines[roots[it].id]!! }
        val nearestOf = IntArray(roots.size) { -1 }
        val bodies = roots.map { Body(it) }
        val limits = roots.map { EngineLimits(it) }
        val accel = FloatArray(2)

        // facing targets: non-fighter, non-module ships
        val targetIdx = roots.indices.filter { !roots[it].isFighter }.toIntArray()

        for (i in 0 until steps) {
            val t = i * DT
            for (k in roots.indices) {
                val ship = roots[k]
                val dt = DT * ship.timeMult
                if (t < params.coastAfter) {
                    Motion.inputAccel(limits[k], bodies[k].facing, ship.engineForward, ship.engineBack,
                        ship.engineLeft, ship.engineRight, accel)
                    Motion.step(bodies[k], limits[k], accel[0], accel[1], false, dt)
                } else {
                    Motion.step(bodies[k], limits[k], 0f, 0f, false, dt)
                }
            }
            // each ship faces its nearest enemy, re-picked every NEAREST_EVERY steps (an O(n^2) search)
            val repick = i % NEAREST_EVERY == 0
            for (k in roots.indices) {
                val ship = roots[k]
                val body = bodies[k]
                if (repick) {
                    var best = Float.MAX_VALUE
                    nearestOf[k] = -1
                    for (j in targetIdx) {
                        if (roots[j].owner == ship.owner) continue
                        val dx = bodies[j].x - body.x
                        val dy = bodies[j].y - body.y
                        val d = dx * dx + dy * dy
                        if (d < best) { best = d; nearestOf[k] = j }
                    }
                }
                val nearest = nearestOf[k]
                val dt = DT * ship.timeMult
                if (nearest >= 0 && ship.turnAcceleration > 0f) {
                    Motion.turnToward(body, limits[k], angleOf(bodies[nearest].x - body.x, bodies[nearest].y - body.y), dt)
                } else {
                    Motion.damp(body, limits[k], dt)
                }
                val tl = rootTimelines[k]
                tl.x[i] = body.x; tl.y[i] = body.y; tl.facing[i] = body.facing
            }
        }
        for (root in roots) placeModules(root, timelines)
        return timelines
    }

    /** Writes the timelines of [parent]'s modules from the parent's timeline. */
    private fun placeModules(parent: SimShip, timelines: MutableMap<String, Timeline>) {
        val modules = modulesByParent[parent.id] ?: return
        val p = timelines[parent.id] ?: return
        for (module in modules) {
            val tl = timelines[module.id] ?: continue
            for (i in 0 until tl.steps) {
                val a = (p.facing[i] + module.moduleOffsetAngle) * DEG_TO_RAD
                tl.x[i] = p.x[i] + module.moduleOffsetDist * cos(a)
                tl.y[i] = p.y[i] + module.moduleOffsetDist * sin(a)
                tl.facing[i] = normalizeAngle(p.facing[i] + module.moduleFacingOffset)
            }
        }
    }

    // -------------------------------------------------------------------------------------------------------- fleet

    /**
     * The fleet forecast's movement (the "typical" case, next to each ship's worst case): every non-fighter ship, on
     * both sides, closes on its nearest hostile non-fighter, re-picked every [FLEET_RETARGET_EVERY] steps, as vanilla's
     * ships do when nothing else holds them. Each ship steps toward where its target was at the previous step, so the
     * order ships are moved in doesn't matter. Fighters keep their base paths; modules ride their parents.
     *
     * @param closingIds ships that close to their own engagement range ([Pursuit.approachDistance]: CAT's ships, whose
     * live maneuver range CAT's range flags distort); the rest close as vanilla does ([Pursuit.holdDistance]).
     * @param plans what a ship does instead of closing in: [FleetPlan.HOLD] brakes and keeps facing its nearest
     * hostile, [FleetPlan.BACK_OFF] backs straight away from it at full speed, facing it (as vanilla backs off). The
     * escape forecast (the danger call) has one ship backing off and its friends holding.
     */
    fun fleet(
        closingIds: Set<String>, plans: Map<String, FleetPlan> = emptyMap(),
        /** The commit plan's timelines (they override [plans] for their ships). */
        schedules: Map<String, Schedule> = emptyMap(),
    ): FleetMotion {
        val steps = params.steps
        val timelines = HashMap<String, Timeline>(base)
        val movers = roots.filter { !it.isFighter }
        val n = movers.size
        val pursuers = Array(n) { Pursuit.Pursuer(movers[it], 0f) }
        val brakes = Array(n) { EngineLimits(movers[it]) }
        val tls = Array(n) { Timeline(steps).also { t -> timelines[movers[it].id] = t } }
        val target = IntArray(n) { -1 }
        val indexOf = HashMap<String, Int>(n * 2).also { m -> for (k in 0 until n) m[movers[k].id] = k }
        // vanilla's targeting (fleetVanillaTargets): the step of each ship's next re-pick
        val nextPick = IntArray(n)
        val targetIds = HashMap<String, Array<String?>>(n * 2)
        for (k in 0 until n) targetIds[movers[k].id] = arrayOfNulls(steps)
        // each ship's nearest hostile, refreshed every NEAREST_FIRE_EVERY steps: whom its guns prefer
        val nearestIds = HashMap<String, Array<String?>>(n * 2)
        for (k in 0 until n) nearestIds[movers[k].id] = arrayOfNulls(steps)
        val nearestNow = IntArray(n) { -1 }
        // per ship, looked up once: its schedule, its plan, its target and nearest arrays
        val schOf = Array(n) { schedules[movers[it].id] }
        val planOf = Array(n) { plans[movers[it].id] }
        val targetArr = Array(n) { targetIds[movers[it].id]!! }
        val nearestArr = Array(n) { nearestIds[movers[it].id]!! }
        // where every ship was at the end of the previous step
        val px = FloatArray(n); val py = FloatArray(n); val pvx = FloatArray(n); val pvy = FloatArray(n)
        // the retreat field's ships (owners, reach and weights fixed; positions each step)
        val field = if (Tuning.fieldRetreat >= 0.5f) RetreatField.Ships(n).also { f ->
            for (k in 0 until n) {
                f.owner[k] = movers[k].owner
                f.reach[k] = movers[k].gunReach + movers[k].collisionRadius
                f.weight[k] = RetreatField.weight(movers[k].hullClass)
                f.closing[k] = RetreatField.closing(brakes[k].maxSpeed, movers[k].system, Tuning.retreatBufferSeconds)
                f.radius[k] = movers[k].collisionRadius
                f.hullLevel[k] = movers[k].hullLevel
                f.explosion[k] = movers[k].explosionRadius
            }
        } else null
        var fieldStep = -1

        for (i in 0 until steps) {
            val t = i * DT
            for (k in 0 until n) {
                val b = pursuers[k].body
                px[k] = b.x; py[k] = b.y; pvx[k] = b.vx; pvy[k] = b.vy
            }
            // who each ship targets. Vanilla (fleetVanillaTargets; BasicShipAI.pickManeuver, plan section 5.1, and the
            // 2026-11-16 traces: enemies kept shooting the ships the forecast had them drop): each ship starts on its
            // live target and keeps it until its next re-pick, every 2-4 s, staggered (vanilla re-picks when a
            // maneuver ends); a re-pick takes the nearest ship, cruisers and capitals the nearest cruiser or capital.
            // Otherwise: everyone's nearest hostile, re-picked every FLEET_RETARGET_EVERY steps
            val vanillaTargets = Tuning.fleetVanillaTargets >= 0.5f
            for (k in 0 until n) {
                val pick = if (vanillaTargets) {
                    if (i == 0) {
                        val live = movers[k].maneuverTargetId?.let { indexOf[it] }
                            ?.takeIf { movers[it].owner != movers[k].owner }
                        // on a live target it is partway through a maneuver: its first re-pick comes sooner
                        nextPick[k] = ((if (live != null) 1f + 2f * phase(movers[k].id) else 0f) / DT).toInt()
                        live ?: -2
                    } else -2
                } else if (i % FLEET_RETARGET_EVERY == 0) -3 else continue
                val chosen = when {
                    pick >= 0 -> pick
                    pick == -3 -> nearestHostile(k, movers, px, py, sizePreference = false)
                    i >= nextPick[k] -> {
                        nextPick[k] = i + ((2f + 2f * phase(movers[k].id + i)) / DT).toInt()
                        nearestHostile(k, movers, px, py, sizePreference = true)
                    }
                    else -> continue
                }
                run {
                    val pick = chosen
                    if (pick != target[k] && pick >= 0) {
                        val ship = movers[k]
                        val other = movers[pick]
                        pursuers[k].hold = if (ship.id in closingIds) {
                            Pursuit.approachDistance(ship, ownTargetRadius[ship.id]?.get(other.id) ?: other.collisionRadius)
                        } else {
                            Pursuit.holdDistance(ship, other, targetingRadius(other, ship))
                        }
                    }
                    if (pick >= 0) target[k] = pick
                }
            }
            for (k in 0 until n) {
                val j = target[k]
                val dt = DT * movers[k].timeMult
                val body = pursuers[k].body
                val sch = schOf[k]
                when (if (j < 0) null else sch?.plan(t) ?: planOf[k] ?: FleetPlan.CLOSE) {
                    FleetPlan.CLOSE -> pursuers[k].step(t, px[j], py[j], pvx[j], pvy[j])
                    FleetPlan.HOLD -> {
                        Motion.step(body, brakes[k], 0f, 0f, true, dt)
                        Motion.turnToward(body, brakes[k], angleOf(px[j] - body.x, py[j] - body.y) + movers[k].bestFacingOffset, dt)
                    }
                    FleetPlan.BACK_OFF -> {
                        // mobility systems (fleetSystems): fired to get clear while still inside the nearest enemy's reach
                        val lim = if (Tuning.fleetSystems >= 0.5f) {
                            val ddx = body.x - px[j]; val ddy = body.y - py[j]
                            val reach = movers[j].gunReach + movers[j].collisionRadius + movers[k].collisionRadius
                            pursuers[k].retreatLimits(t, ddx * ddx + ddy * ddy < reach * reach)
                        } else brakes[k]
                        val v = lim.maxSpeed
                        // positions for the field this step (and who covers), once per step
                        if (field != null && fieldStep != i) {
                            fieldStep = i
                            System.arraycopy(px, 0, field.x, 0, n); System.arraycopy(py, 0, field.y, 0, n)
                            System.arraycopy(pvx, 0, field.vx, 0, n); System.arraycopy(pvy, 0, field.vy, 0, n)
                            for (m in 0 until n) {
                                field.cover[m] = (schOf[m]?.plan(t) ?: planOf[m] ?: FleetPlan.CLOSE) != FleetPlan.BACK_OFF
                            }
                        }
                        // far enough (every enemy ship the buffer out of reach): hold there, facing its nearest
                        if (field != null && RetreatField.beyondBuffer(field, k, movers[k].collisionRadius)) {
                            Motion.step(body, brakes[k], 0f, 0f, true, dt)
                            Motion.turnToward(body, brakes[k], angleOf(px[j] - body.x, py[j] - body.y) + movers[k].bestFacingOffset, dt)
                        } else {
                        val dir = field?.let { f -> RetreatField.heading(f, k, v, movers[k].collisionRadius) }
                        val dx = dir?.get(0) ?: (body.x - px[j])
                        val dy = dir?.get(1) ?: (body.y - py[j])
                        val d = max(length(dx, dy), 1e-3f)
                        Motion.steerToVelocity(body, lim, dx / d * v, dy / d * v, dt)
                        Motion.turnToward(body, lim, angleOf(-dx, -dy) + movers[k].bestFacingOffset, dt)
                        if (Tuning.fleetSystems >= 0.5f) {
                            val jump = pursuers[k].burstStep(t, dt)
                            if (jump > 0f) { body.x += dx / d * jump; body.y += dy / d * jump }
                        }
                        }
                    }
                    null -> Motion.step(body, brakes[k], 0f, 0f, true, dt)
                }
                val b = pursuers[k].body
                val tl = tls[k]
                tl.x[i] = b.x; tl.y[i] = b.y; tl.facing[i] = b.facing
                targetArr[k][i] = if (j >= 0) movers[j].id else null
                if (i % NEAREST_FIRE_EVERY == 0) nearestNow[k] = nearestHostile(k, movers, px, py, sizePreference = false)
                nearestArr[k][i] = nearestNow[k].let { if (it >= 0) movers[it].id else null }
            }
        }
        for (root in movers) placeModules(root, timelines)
        return FleetMotion(timelines, targetIds, nearestIds)
    }

    // ------------------------------------------------------------------------------------------------------- branch

    /** Which enemies commit to killing [protectedShip], with the centre-to-centre range each closes to. */
    fun committedTo(protectedShip: SimShip): Map<SimShip, Float> {
        val result = LinkedHashMap<SimShip, Float>()
        for (enemy in roots) {
            val carrier = enemy.carrierId?.let { byId[it] }
            val tr = targetingRadius(protectedShip, enemy)
            if (enemy.owner == protectedShip.owner) continue
            if (!enemy.isFighter && !mayTarget(enemy, protectedShip)) continue
            if (Pursuit.commits(enemy, protectedShip, carrier, tr, params)) {
                result[enemy] = Pursuit.holdDistance(enemy, protectedShip, tr)
            }
        }
        return result
    }

    /**
     * Whether [p] is, or could become, [enemy]'s target within the commit window. Translation of obfuscated code:
     * vanilla's ship AI (BasicShipAI.pickManeuver and the pickers in combat.ai.N) re-picks its target each time a
     * maneuver ends (every 2-4 s): an order or target override first, else the nearest enemy ship (the first
     * picker prefers ships at most two sizes smaller within 2200 and can keep a flank target it is already on;
     * the fallbacks are all nearest-first). Flux and overloads change how hard it presses, not whom it picks.
     *
     * Conservative: its live target, or within [TARGET_MARGIN] of its nearest other enemy ship (any size) at the
     * snapshot or at a re-pick over the first half of the window, everyone on base paths.
     */
    fun mayTarget(enemy: SimShip, p: SimShip): Boolean {
        if (enemy.maneuverTargetId == p.id) return true
        val eTl = base[enemy.id] ?: return true
        val pTl = base[p.id] ?: return true
        val last = ((params.commitWindow / 2f) / DT).toInt().coerceIn(0, params.steps - 1)
        val every = (REPICK_EVERY / DT).toInt().coerceAtLeast(1)
        var i = -1
        while (i <= last) {
            val ex = if (i < 0) enemy.x else eTl.x[i]; val ey = if (i < 0) enemy.y else eTl.y[i]
            val px = if (i < 0) p.x else pTl.x[i]; val py = if (i < 0) p.y else pTl.y[i]
            val dp = length(px - ex, py - ey)
            var nearest = Float.MAX_VALUE
            for (other in roots) {
                if (other === p || other.owner == enemy.owner || other.isFighter) continue
                val oTl = base[other.id] ?: continue
                val ox = if (i < 0) other.x else oTl.x[i]; val oy = if (i < 0) other.y else oTl.y[i]
                val d = length(ox - ex, oy - ey)
                if (d < nearest) nearest = d
            }
            if (dp <= nearest + TARGET_MARGIN) return true
            i = if (i < 0) 0 else i + every
        }
        return false
    }

    /**
     * Re-simulates [protectedId] following [plan] while every committed enemy pursues it, backing off as in
     * [reactions] (plan §13.8). Returns the base world unchanged when the ship isn't in this world.
     */
    fun branch(protectedId: String, plan: OwnPlan, reactions: Map<String, Reaction> = emptyMap()): BranchResult {
        val p = byId[protectedId] ?: return BranchResult(base, emptyMap())
        if (p.isModule) return BranchResult(base, emptyMap())
        val steps = params.steps
        val committed = committedTo(p)
        val pursuers = committed.map { (ship, hold) ->
            val reaction = reactions[ship.id]?.takeIf { it.moves }
            if (reaction == null) Pursuit.Pursuer(ship, hold)
            else Pursuit.Pursuer(ship, hold, reaction = reaction,
                backOffHold = Pursuit.backOffDistance(ship, p, targetingRadius(p, ship)))
        }
        val committedIds = committed.keys.mapTo(HashSet()) { it.id }

        // hostile ships the protected ship can face that keep their base paths
        val otherHostiles = roots.filter { it.owner != p.owner && !it.isFighter && it.id !in committedIds }
            .map { base[it.id]!! }

        val phased = PhasedLimits(plan, EngineLimits(p))
        val pTimeline = Timeline(steps)
        val pursuerTimelines = pursuers.map { Timeline(steps) }

        // a Then plan does its first part, then its escape; each part is one of the simple plans
        val first = if (plan is OwnPlan.Then) plan.first else plan
        val after = (plan as? OwnPlan.Then)?.then
        val switchAt = (plan as? OwnPlan.Then)?.switchAt ?: Float.MAX_VALUE

        // the ship the plan moves relative to (approached, held off or backed away from), and where it is each step
        fun relativeTo(part: OwnPlan?) = when (part) {
            is OwnPlan.Approach -> part.targetId
            is OwnPlan.Standoff -> part.targetId
            is OwnPlan.BackAway -> part.fromId
            else -> null
        }
        val otherId = relativeTo(first) ?: relativeTo(after)
        val other = otherId?.let { byId[it] }?.takeIf { !it.isModule && it.id != p.id }
        val otherPursuer = other?.let { o -> pursuers.indexOfFirst { it.ship.id == o.id } } ?: -1
        val otherState = FloatArray(4)
        val closes = first is OwnPlan.Approach || first is OwnPlan.Standoff
        val ownRange = if (closes && other != null) {
            Pursuit.approachDistance(p, ownTargetRadius[p.id]?.get(other.id) ?: other.collisionRadius)
        } else 0f
        val approachRange = if (first is OwnPlan.Approach) ownRange else 0f
        // advancing and the standoff reuse the pursuit movement (arrive at the hold point, face with the best guns),
        // without the enemy-style system use: the protected ship's own system comes from the plan's phases
        val mover = if (closes && other != null) {
            Pursuit.Pursuer(p, ownRange, useSystem = false, limitsOverride = { t -> phased.at(t * p.timeMult) })
        } else null
        val standoff = if (first is OwnPlan.Standoff && other != null) {
            StandoffRange(p, other, ownRange, pursuers, committedIds)
        } else null
        var standoffRange = 0f
        val body = mover?.body ?: Body(p)

        for (i in 0 until steps) {
            val t = i * DT
            val dt = DT * p.timeMult
            val limits = phased.at(t * p.timeMult)
            if (other != null) {
                if (otherPursuer >= 0) {
                    val b = pursuers[otherPursuer].body
                    otherState[0] = b.x; otherState[1] = b.y; otherState[2] = b.vx; otherState[3] = b.vy
                } else stateOnTimeline(other, base[other.id]!!, i, otherState)
            }
            var faced = false
            when (val part = if (t < switchAt) first else after!!) {
                is OwnPlan.Hold -> Motion.step(body, limits, 0f, 0f, true, dt)
                is OwnPlan.Thrust -> thrust(body, limits, part.dirX, part.dirY, dt)
                is OwnPlan.BackAway ->
                    if (other != null) thrust(body, limits, body.x - otherState[0], body.y - otherState[1], dt)
                    else Motion.step(body, limits, 0f, 0f, true, dt)
                is OwnPlan.Approach, is OwnPlan.Standoff ->
                    if (mover != null) {
                        if (standoff != null) {
                            mover.hold = standoff.at(i, body, otherState[0], otherState[1])
                            if (i == 0) standoffRange = mover.hold
                        }
                        mover.step(t, otherState[0], otherState[1], otherState[2], otherState[3])
                        faced = true
                    } else Motion.step(body, limits, 0f, 0f, true, dt)
                is OwnPlan.Then -> Motion.step(body, limits, 0f, 0f, true, dt)   // not nested
            }

            for (k in pursuers.indices) pursuers[k].step(t, body.x, body.y, body.vx, body.vy)

            // the protected ship turns toward its nearest hostile (pursuers at their new positions, others on base paths)
            if (!faced) faceNearestHostile(p, body, limits, pursuers, otherHostiles, i, dt)

            pTimeline.x[i] = body.x; pTimeline.y[i] = body.y; pTimeline.facing[i] = body.facing
            for (k in pursuers.indices) {
                val pursuer = pursuers[k]
                val tl = pursuerTimelines[k]
                tl.x[i] = pursuer.body.x; tl.y[i] = pursuer.body.y; tl.facing[i] = pursuer.body.facing
            }
        }

        // copy-on-write: only the re-simulated ships and their modules get new timelines
        val timelines = HashMap(base)
        timelines[p.id] = pTimeline
        for ((k, pursuer) in pursuers.withIndex()) timelines[pursuer.ship.id] = pursuerTimelines[k]
        for (moved in listOf(p) + committed.keys) {
            modulesByParent[moved.id]?.forEach { timelines[it.id] = Timeline(steps) }
            placeModules(moved, timelines)
        }
        val clearRange = committed.keys.filter { !it.isFighter }
            .maxOfOrNull { Pursuit.clearDistance(it, p, targetingRadius(p, it), params) } ?: 0f
        return BranchResult(timelines, committed.mapKeys { it.key.id }, approachRange, clearRange, standoffRange)
    }

    /**
     * The standoff's range to its target each step (plan §13.4). On the line from the target through the ship: the
     * target's standoff distance ([Pursuit.standoffDistance]; nothing for a friendly or harmless target) or the
     * ship's own range [ownRange] if farther, pushed out until no other hostile non-fighter's gun reach covers the
     * point. Committed enemies are where they are in this branch, the rest on their base paths.
     */
    private inner class StandoffRange(
        private val p: SimShip, private val target: SimShip, private val ownRange: Float,
        pursuers: List<Pursuit.Pursuer>, committedIds: Set<String>,
    ) {
        private val targetRange = if (target.owner != p.owner && target.gunReach > 0f) {
            Pursuit.standoffDistance(target, targetingRadius(p, target))
        } else 0f
        private val chasers = pursuers.filter { !it.ship.isFighter && it.ship.id != target.id && it.ship.gunReach > 0f }
        private val chaserRanges = FloatArray(chasers.size) {
            Pursuit.standoffDistance(chasers[it].ship, targetingRadius(p, chasers[it].ship))
        }
        private val others = roots.filter {
            it.owner != p.owner && !it.isFighter && it.id != target.id && it.id !in committedIds && it.gunReach > 0f
        }
        private val otherRanges = FloatArray(others.size) { Pursuit.standoffDistance(others[it], targetingRadius(p, others[it])) }
        private val otherTimelines = others.map { base[it.id]!! }

        /** The range at step [i], with the ship at [body] and its target at (tx, ty). */
        fun at(i: Int, body: Body, tx: Float, ty: Float): Float {
            val want = max(ownRange, targetRange)
            var ux = body.x - tx; var uy = body.y - ty
            val len = length(ux, uy)
            if (len > 1f) { ux /= len; uy /= len } else { ux = 1f; uy = 0f }
            var d = want
            // each hostile rules out an interval of the line; a few passes settle overlapping ones
            for (pass in 0 until 3) {
                var moved = false
                for (k in chasers.indices) {
                    val b = chasers[k].body
                    val pushed = pushOut(d, ux, uy, b.x - tx, b.y - ty, chaserRanges[k])
                    if (pushed > d) { d = pushed; moved = true }
                }
                for (k in others.indices) {
                    val tl = otherTimelines[k]
                    val hx = if (i == 0) others[k].x else tl.x[i - 1]
                    val hy = if (i == 0) others[k].y else tl.y[i - 1]
                    val pushed = pushOut(d, ux, uy, hx - tx, hy - ty, otherRanges[k])
                    if (pushed > d) { d = pushed; moved = true }
                }
                if (!moved) break
            }
            return if (d > want + MAX_STANDOFF_PUSH) want else d
        }

        /**
         * The point at [d] along (ux, uy) from the target, moved outward past a hostile at (hx, hy) relative to the
         * target whose reach is [range]: the far root of |u d - h| = range when d lies inside, else d.
         */
        private fun pushOut(d: Float, ux: Float, uy: Float, hx: Float, hy: Float, range: Float): Float {
            val b = ux * hx + uy * hy
            val c = hx * hx + hy * hy - range * range
            val disc = b * b - c
            if (disc <= 0f) return d
            val root = sqrt(disc)
            return if (d > b - root && d < b + root) b + root else d
        }
    }

    /** Thrusts as hard as the engines allow toward world direction (dx, dy); brakes if it has no length. */
    private fun thrust(body: Body, limits: EngineLimits, dx: Float, dy: Float, dt: Float) {
        val len = length(dx, dy)
        if (len > 1e-3f) {
            val ux = dx / len; val uy = dy / len
            val a = Motion.maxAccelToward(limits, body.facing, ux, uy)
            Motion.step(body, limits, ux * a, uy * a, false, dt)
        } else {
            Motion.step(body, limits, 0f, 0f, true, dt)
        }
    }

    /** Turns [body] toward its nearest hostile: pursuers at their new positions, others on their base paths. */
    private fun faceNearestHostile(
        p: SimShip, body: Body, limits: EngineLimits, pursuers: List<Pursuit.Pursuer>, otherHostiles: List<Timeline>,
        i: Int, dt: Float,
    ) {
        var best = Float.MAX_VALUE
        var fx = 0f; var fy = 0f
        for (k in pursuers.indices) {
            val pursuer = pursuers[k]
            if (pursuer.ship.isFighter) continue
            val dx = pursuer.body.x - body.x; val dy = pursuer.body.y - body.y
            val d = dx * dx + dy * dy
            if (d < best) { best = d; fx = dx; fy = dy }
        }
        for (k in otherHostiles.indices) {
            val tl = otherHostiles[k]
            val dx = tl.x[i] - body.x; val dy = tl.y[i] - body.y
            val d = dx * dx + dy * dy
            if (d < best) { best = d; fx = dx; fy = dy }
        }
        if (best < Float.MAX_VALUE && p.turnAcceleration > 0f) Motion.turnToward(body, limits, angleOf(fx, fy), dt)
        else Motion.damp(body, limits, dt)
    }

    /**
     * Where [ship] is at the start of step [i] on its base timeline (frame i - 1, or the snapshot), with the velocity
     * of the step before, into out = (x, y, vx, vy).
     */
    private fun stateOnTimeline(ship: SimShip, tl: Timeline, i: Int, out: FloatArray) {
        if (i == 0) {
            out[0] = ship.x; out[1] = ship.y; out[2] = ship.vx; out[3] = ship.vy
            return
        }
        val px = if (i >= 2) tl.x[i - 2] else ship.x
        val py = if (i >= 2) tl.y[i - 2] else ship.y
        out[0] = tl.x[i - 1]; out[1] = tl.y[i - 1]
        out[2] = (tl.x[i - 1] - px) / DT; out[3] = (tl.y[i - 1] - py) / DT
    }

    /** The protected ship's engine limits over its plan's phases, built once per branch (looked up every step). */
    private class PhasedLimits(plan: OwnPlan, base: EngineLimits) {
        private val ends = FloatArray(plan.phases.size)
        private val limits = Array(plan.phases.size) { k ->
            val phase = plan.phases[k]
            EngineLimits(
                phase.maxSpeed ?: base.maxSpeed,
                phase.acceleration ?: base.acceleration,
                phase.deceleration ?: base.deceleration,
                base.strafeFactor, base.turnAcceleration, base.maxTurnRate,
            )
        }
        private val base = base

        init {
            var end = 0f
            for (k in plan.phases.indices) {
                end += plan.phases[k].duration
                ends[k] = end
            }
        }

        /** Limits at [shipTime] seconds into the plan (the ship's own base limits after the last phase). */
        fun at(shipTime: Float): EngineLimits {
            for (k in ends.indices) if (shipTime < ends[k]) return limits[k]
            return base
        }
    }
}
