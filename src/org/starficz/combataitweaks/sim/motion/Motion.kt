package org.starficz.combataitweaks.sim.motion

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sin
import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.model.*

/** Mutable position, velocity and rotation of one ship while it is simulated. */
class Body(
    var x: Float, var y: Float,
    var vx: Float, var vy: Float,
    var facing: Float,
    var angularVelocity: Float,
) {
    constructor(ship: SimShip) : this(ship.x, ship.y, ship.vx, ship.vy, ship.facing, ship.angularVelocity)

    val speed get() = length(vx, vy)
}

/** Engine limits for one step, after mobility-system or profile overrides. */
class EngineLimits(
    val maxSpeed: Float,
    val acceleration: Float,
    val deceleration: Float,
    val strafeFactor: Float,
    val turnAcceleration: Float,
    val maxTurnRate: Float,
) {
    constructor(ship: SimShip) : this(
        ship.maxSpeed, ship.acceleration, ship.deceleration, ship.hullClass.strafeFactor,
        ship.turnAcceleration, ship.maxTurnRate,
    )
}

/**
 * Ship movement matching the vanilla engine controller (decompiled: the class implementing ShipEngineControllerAPI).
 * - forward thrust adds acceleration, backward thrust adds deceleration, strafing adds acceleration x strafe factor;
 * - braking pushes against the velocity at deceleration;
 * - above max speed, speed bleeds off at 2 x max(acceleration, deceleration) per second instead of being clamped.
 * All rates run on the ship's own clock (dt already scaled by its time mult).
 */
object Motion {

    /**
     * Largest acceleration available toward the unit world direction (ux, uy) for a ship facing [facing].
     * The direction is split into forward and lateral parts; the combined vector is scaled so neither axis exceeds
     * its limit.
     */
    fun maxAccelToward(limits: EngineLimits, facing: Float, ux: Float, uy: Float): Float {
        val rad = facing * DEG_TO_RAD
        val fx = cos(rad); val fy = sin(rad)
        val forward = ux * fx + uy * fy
        val lateral = -ux * fy + uy * fx
        val forwardLimit = if (forward >= 0f) limits.acceleration else limits.deceleration
        val lateralLimit = limits.acceleration * limits.strafeFactor
        val byForward = if (abs(forward) > 1e-4f) forwardLimit / abs(forward) else Float.MAX_VALUE
        val byLateral = if (abs(lateral) > 1e-4f) lateralLimit / abs(lateral) else Float.MAX_VALUE
        return min(byForward, byLateral)
    }

    /**
     * Advances [body] by [dt] seconds (already scaled by time mult) with world acceleration (ax, ay), or braking.
     */
    fun step(body: Body, limits: EngineLimits, ax: Float, ay: Float, brake: Boolean, dt: Float) {
        body.vx += ax * dt
        body.vy += ay * dt

        if (brake) {
            val speed = body.speed
            if (speed > 0f) {
                val dv = min(speed, limits.deceleration * dt)
                body.vx -= body.vx / speed * dv
                body.vy -= body.vy / speed * dv
            }
        }

        val speed = body.speed
        if (speed > limits.maxSpeed) {
            val bleed = min(speed - limits.maxSpeed, 2f * max(limits.acceleration, limits.deceleration) * dt)
            val newSpeed = speed - bleed
            body.vx *= newSpeed / speed
            body.vy *= newSpeed / speed
        }

        body.x += body.vx * dt
        body.y += body.vy * dt
    }

    /**
     * Thrusts so the velocity approaches (desiredVx, desiredVy) as fast as the engines allow without overshooting.
     */
    fun steerToVelocity(body: Body, limits: EngineLimits, desiredVx: Float, desiredVy: Float, dt: Float) {
        val dvx = desiredVx - body.vx
        val dvy = desiredVy - body.vy
        val dv = length(dvx, dvy)
        if (dv < 1f) {
            step(body, limits, 0f, 0f, false, dt)
            return
        }
        val ux = dvx / dv; val uy = dvy / dv
        val accel = min(Motion.maxAccelToward(limits, body.facing, ux, uy), dv / dt)
        step(body, limits, ux * accel, uy * accel, false, dt)
    }

    /**
     * Turns toward [targetFacing] at the ship's turn acceleration, braking early so it doesn't overshoot.
     */
    fun turnToward(body: Body, limits: EngineLimits, targetFacing: Float, dt: Float) {
        val needed = shortestRotation(body.facing, targetFacing)
        val turnAccel = limits.turnAcceleration
        if (turnAccel <= 0f) return
        val w = body.angularVelocity
        val stoppingDist = w * w / (2f * turnAccel)
        val movingToward = sign(needed) == sign(w) && abs(w) > 0.1f
        val change = turnAccel * dt
        body.angularVelocity = if (movingToward && abs(needed) <= stoppingDist) {
            if (abs(w) <= change) 0f else w - sign(w) * change
        } else {
            // close enough and nearly still: settle instead of oscillating
            if (abs(needed) < 0.5f && abs(w) <= change) needed / dt * 0.5f else w + sign(needed) * change
        }
        body.angularVelocity = body.angularVelocity.coerceIn(-limits.maxTurnRate, limits.maxTurnRate)
        body.facing = normalizeAngle(body.facing + body.angularVelocity * dt)
    }

    /** The map's push-back band inside each edge, the push's floor (CombatMap.advance, _c91.java:140-170, RC7). */
    const val MAP_EDGE_BAND = 200f
    const val MAP_PUSH_MIN = 25f

    /**
     * The map's push-back (CombatMap.advance, _c91.java:127-176, RC7), every frame for every ship not a hulk and not
     * leaving on its travel drive: within [MAP_EDGE_BAND] of an edge of the map (+-[halfW], +-[halfH]), its velocity
     * gains dt x p toward the map centre, p = max(max speed, 2 x acceleration, 25) (engines out: max(25, speed)); then,
     * at or over max(max speed, 25), it loses 2 p dt of speed, not below max speed. Real ships pile up 100-200 inside
     * the edge and almost never cross it (vv2: 4 of 87,000 ship-seconds beyond it; the sim, without this, 413).
     */
    fun mapPush(body: Body, limits: EngineLimits, halfW: Float, halfH: Float, dt: Float, enginesOut: Boolean) {
        if (halfW <= 0f || halfH <= 0f) return
        val x = body.x; val y = body.y
        if (x > -halfW + MAP_EDGE_BAND && x < halfW - MAP_EDGE_BAND && y > -halfH + MAP_EDGE_BAND && y < halfH - MAP_EDGE_BAND) return
        var p = max(max(limits.maxSpeed, 2f * limits.acceleration), MAP_PUSH_MIN)
        if (enginesOut) p = max(MAP_PUSH_MIN, body.speed)
        val d = length(x, y)
        if (d > 1e-3f) { body.vx -= x / d * p * dt; body.vy -= y / d * p * dt }
        val v = body.speed
        if (v >= max(limits.maxSpeed, MAP_PUSH_MIN)) {
            var cut = 2f * p * dt
            if (v - cut < limits.maxSpeed) cut = v - limits.maxSpeed
            body.vx *= (v - cut) / v; body.vy *= (v - cut) / v
        }
    }

    /**
     * The deployment travel drive on at the capture (TravelDriveStats, RC7: IN and ACTIVE add top speed and
     * acceleration x its level; OUT drops the top speed back but keeps the acceleration x its level while it runs
     * down): its captured shares, scaled from the level then to the level at [time] (IN ramps up over its charge-up,
     * ACTIVE holds 1, OUT ramps down over its charge-down), added to [lim]; nothing once OUT has ended.
     */
    fun travelLimits(tr: TravelDriveInfo, time: Float, lim: EngineLimits): EngineLimits {
        val lv0 = max(1e-3f, tr.effectLevel)
        // the time left in each state from the capture on
        val inLeft = if (tr.state == 1) tr.stateLeft else 0f
        val activeLeft = when (tr.state) { 1 -> tr.activeDur; 2 -> tr.stateLeft; else -> 0f }
        val outLeft = if (tr.state == 3) tr.stateLeft else tr.outTime
        var t = time
        val level: Float; val speedOn: Boolean
        if (t < inLeft) { level = 1f - (inLeft - t) / max(1e-3f, tr.inTime); speedOn = true }
        else {
            t -= inLeft
            if (t < activeLeft) { level = 1f; speedOn = true }
            else {
                t -= activeLeft
                if (t >= outLeft) return lim
                level = (outLeft - t) / max(1e-3f, tr.outTime); speedOn = false
            }
        }
        val k = level.coerceIn(0f, 1f) / lv0
        // (OUT: its captured speed share is already 0, the shares read now are the drive's full ones x lv0)
        return EngineLimits(lim.maxSpeed + if (speedOn) tr.speedAdd * k else 0f, lim.acceleration + tr.accelAdd * k,
            lim.deceleration + tr.decelAdd * k, lim.strafeFactor, lim.turnAcceleration + tr.turnAccelAdd * k,
            lim.maxTurnRate + tr.turnRateAdd * k)
    }

    /** Lets the rotation die down when there is nothing to turn toward. */
    fun damp(body: Body, limits: EngineLimits, dt: Float) {
        val w = body.angularVelocity
        val change = limits.turnAcceleration * dt
        body.angularVelocity = if (abs(w) <= change) 0f else w - sign(w) * change
        body.facing = normalizeAngle(body.facing + body.angularVelocity * dt)
    }
}
