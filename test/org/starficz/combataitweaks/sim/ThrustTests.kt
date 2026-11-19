package org.starficz.combataitweaks.sim

// Unit tests for v3's thrust controller (sim/v3/Thrust.kt).

import org.starficz.combataitweaks.sim.v3.Thrust

internal fun thrustTests() {
    val dt = 1f / 60f
    val out = FloatArray(2)
    fun pick(vx: Float, vy: Float, facing: Float, wx: Float, wy: Float, strafe: Float = 1f) =
        Thrust.choose(vx, vy, facing, wx, wy, 100f, 80f, 150f, strafe, dt, out)

    check(pick(0f, 0f, 0f, 100f, 0f) == Thrust.ACCELERATE, "thrust: at rest, wanted ahead -> accelerate")
    check(pick(0f, 0f, 0f, -100f, 0f) == Thrust.BACKWARDS, "thrust: at rest, wanted behind -> backwards")
    check(pick(0f, 0f, 0f, 0f, 100f) == Thrust.LEFT, "thrust: at rest, wanted to the left (facing + 90) -> strafe left")
    check(pick(0f, 0f, 90f, 100f, 0f) == Thrust.RIGHT, "thrust: facing north, wanted east -> strafe right")
    check(pick(50f, 0f, 0f, 50f, 0f) == 0, "thrust: already at the wanted velocity -> no command")
    run {
        val c = pick(100f, 0f, 0f, 0f, 0f)
        check(c == Thrust.DECELERATE || c == Thrust.BACKWARDS, "thrust: moving, wanted still -> brake") { "$c" }
    }
    // diagonal ahead-left: forward and strafe together
    check(pick(0f, 0f, 0f, 100f, 100f) == Thrust.ACCELERATE or Thrust.LEFT, "thrust: wanted ahead-left -> accelerate + strafe left")
    // a capital strafes at 0.25: sideways it still strafes (the only way), and moving sideways it brakes it off
    check(pick(0f, 0f, 0f, 0f, 100f, strafe = 0.25f) == Thrust.LEFT, "thrust: capital, wanted to the left -> strafe left")
    // the speed cap: at max speed ahead, accelerating gains nothing past it
    Thrust.step(150f, 0f, 0f, Thrust.ACCELERATE, 100f, 80f, 150f, 1f, dt, out)
    near(out[0], 150f, 1e-3f, "thrust: accelerating at max speed stays at max speed")
    // over the max with no command: pulled back by 2 x accel per second
    Thrust.step(200f, 0f, 0f, 0, 100f, 80f, 150f, 1f, dt, out)
    near(out[0], 200f - 200f * dt, 1e-3f, "thrust: over the max, no command -> pulled back at 2 x accel")
    // decelerate snaps to zero under 1 su/s
    Thrust.step(1f, 0f, 0f, Thrust.DECELERATE, 100f, 80f, 150f, 1f, dt, out)
    near(out[0], 0f, 1e-6f, "thrust: decelerating a crawl stops it")
    // at max speed east, wanted north at max: it turns the velocity (strafe left, with braking or reversing east)
    run {
        val c = pick(150f, 0f, 0f, 0f, 150f)
        Thrust.step(150f, 0f, 0f, c, 100f, 80f, 150f, 1f, dt, out)
        val before = (150f - 0f) * (150f - 0f) + 150f * 150f
        val after = (out[0] - 0f) * (out[0] - 0f) + (out[1] - 150f) * (out[1] - 150f)
        check(c and Thrust.LEFT != 0 && after < before, "thrust: turning the velocity strafes toward it and closes the gap") { "$c" }
    }
}
