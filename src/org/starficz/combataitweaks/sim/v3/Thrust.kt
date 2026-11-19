package org.starficz.combataitweaks.sim.v3

// Pure: no game API (the frame AI turns its choice into ship commands; the unit tests check it).

import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * v3's thrust controller: which engine commands bring the ship's velocity closest to a desired one this frame, at its
 * current facing (the facing stays vanilla's). Every legal combination of {accelerate, backwards, none} x {strafe left,
 * right, none} x {decelerate or not} is played through vanilla's engine rules for one frame and the closest wins
 * (fewer commands on a tie). Replaces the per-axis bang-bang ([org.starficz.combataitweaks.v3.frame.Drive] before:
 * n47 traces showed real ships flying well short of the desired velocity, e.g. a Centurion asked for 155 toward its
 * target and making 40).
 *
 * Vanilla's engine (obf/combat/entities/ship/_c85.java processCommands, Ship.java advance):
 * - accelerate: + acceleration along the facing; backwards: - deceleration along it; strafe: + acceleration x the
 *   hull's strafe factor (frigate 1, destroyer 0.75, cruiser 0.5, capital 0.25) at +-90 deg; after each, a speed at or
 *   over the maximum is pulled back by 2 x acceleration per second (backwards: the larger of the two), not below it;
 * - decelerate: brakes along the velocity at the deceleration rate, to zero under 1 su/s;
 * - no thrust command and over the maximum: pulled back by 2 x acceleration per second;
 * - one command of each type per frame; decelerate and backwards exclude each other.
 */
object Thrust {
    const val ACCELERATE = 1
    const val BACKWARDS = 2
    const val LEFT = 4
    const val RIGHT = 8
    const val DECELERATE = 16

    private val COMBOS: IntArray = run {
        val out = ArrayList<Int>()
        for (lon in intArrayOf(0, ACCELERATE, BACKWARDS)) for (lat in intArrayOf(0, LEFT, RIGHT)) for (brake in intArrayOf(0, DECELERATE)) {
            if (lon == BACKWARDS && brake != 0) continue
            out += lon or lat or brake
        }
        out.sortedBy { Integer.bitCount(it) }.toIntArray()
    }

    /**
     * The commands (a bit set of [ACCELERATE], [BACKWARDS], [LEFT], [RIGHT], [DECELERATE]) whose next velocity is
     * closest to ([wantX], [wantY]). [facing] in degrees; [dt] the frame's time (ship time).
     */
    fun choose(vx: Float, vy: Float, facing: Float, wantX: Float, wantY: Float, accel: Float, decel: Float,
               maxSpeed: Float, strafe: Float, dt: Float, out: FloatArray = FloatArray(2)): Int {
        var best = 0; var bestErr = Float.MAX_VALUE
        for (c in COMBOS) {
            step(vx, vy, facing, c, accel, decel, maxSpeed, strafe, dt, out)
            val ex = out[0] - wantX; val ey = out[1] - wantY
            val err = ex * ex + ey * ey
            // strictly better: ties keep the combination with fewer commands (sorted first)
            if (err < bestErr - 1e-6f) { bestErr = err; best = c }
        }
        return best
    }

    /** One frame of vanilla's engine with [commands] from ([vx], [vy]); the new velocity into [out]. */
    fun step(vx: Float, vy: Float, facing: Float, commands: Int, accel: Float, decel: Float, maxSpeed: Float,
             strafe: Float, dt: Float, out: FloatArray) {
        val rad = Math.toRadians(facing.toDouble())
        val fx = cos(rad).toFloat(); val fy = sin(rad).toFloat()
        var x = vx; var y = vy
        fun cap(rate: Float) {
            val s = sqrt(x * x + y * y)
            if (s >= maxSpeed && s > 0f) {
                var cut = rate * 2f * dt
                if (s - cut < maxSpeed) cut = s - maxSpeed
                x *= (s - cut) / s; y *= (s - cut) / s
            }
        }
        if (commands and ACCELERATE != 0) { x += fx * accel * dt; y += fy * accel * dt; cap(max(accel, decel)) }
        if (commands and BACKWARDS != 0) { x -= fx * decel * dt; y -= fy * decel * dt; cap(max(accel, decel)) }
        // left of facing is facing + 90
        if (commands and LEFT != 0) { x += -fy * accel * strafe * dt; y += fx * accel * strafe * dt; cap(accel) }
        if (commands and RIGHT != 0) { x -= -fy * accel * strafe * dt; y -= fx * accel * strafe * dt; cap(accel) }
        if (commands and DECELERATE != 0) {
            val s = sqrt(x * x + y * y)
            if (s > 0f) {
                val b = decel * dt
                x -= x / s * b; y -= y / s * b
                cap(accel)
                val s2 = sqrt(x * x + y * y)
                if (s2 <= 1f || s2 < b) { x = 0f; y = 0f }
            }
        }
        if (commands and (ACCELERATE or BACKWARDS or LEFT or RIGHT or DECELERATE) == 0) cap(accel)
        out[0] = x; out[1] = y
    }
}
