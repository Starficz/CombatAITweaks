package org.starficz.combataitweaks.sim

import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.motion.*
import org.starficz.combataitweaks.sim.systems.*

// Unit tests for the mobility systems' model (sim/MobilitySystems.kt).

private fun jets() = SystemInfo(0f, 6f, 6f, 0f, 50f, id = "maneuveringjets", inTime = 1f, activeDur = 5f, outTime = 1f,
    cooldownDur = 5f)

private fun burn() = SystemInfo(0f, 7f, 11f, 0f, 100f, id = "burndrive", inTime = 2f, activeDur = 5f, outTime = 1f,
    cooldownDur = 10f, toggle = true)

private fun microburn() = SystemInfo(0f, 1f, 0.5f, 400f, 0f, id = "microburn", inTime = 0.5f, activeDur = 0.5f,
    outTime = 0.5f, charges = 2, maxCharges = 2, regen = 0.1f)

private fun view(maxSpeed: Float = 60f) = MobilityView().apply {
    this.maxSpeed = maxSpeed; acceleration = 40f; deceleration = 40f; maxTurnRate = 20f; turnAcceleration = 20f
    collisionRadius = 70f
}

private fun base() = EngineLimits(60f, 40f, 40f, 0.75f, 20f, 20f)

internal fun mobilityTests() {
    run {
        // the jets' quiet rule (W.java:98-112): no target, not engaged (no orders: never), over half speed, no threat
        val r = MobilityRun(jets(), MobilityKind.JETS, 0f)
        val v = view(); v.speed = 60f; v.vy = 60f; v.facing = 90f; v.desiredFacing = 90f; v.engaged = false
        check(r.wantsUse(v), "mobility: quiet jets with no target, not engaged, at speed")
        v.engaged = true
        check(!r.wantsUse(v), "mobility: an engaged ship doesn't take the quiet rule")
        v.engaged = false; v.targetDist = 3000f
        check(!r.wantsUse(v), "mobility: a system target blocks the quiet rule")
    }
    run {
        val r = MobilityRun(jets(), MobilityKind.JETS, 0f)
        check(r.ready(), "mobility: idle jets are ready")
        r.use()
        check(r.state == MobilityRun.State.IN, "mobility: use starts the charge-up")
        r.advance(0.5f)
        near(r.level(), 0.5f, 1e-4f, "mobility: effect level ramps over the charge-up")
        val l = r.limits(base())
        near(l.maxSpeed, 110f, 1e-3f, "mobility: jets +50 top speed while on")
        near(l.acceleration, 80f, 1e-3f, "mobility: jets +200% accel x level")
        r.advance(0.5f + 5f + 1f)
        check(r.state == MobilityRun.State.COOLDOWN, "mobility: in, active, out, then cooldown") { r.state.toString() }
        near(r.limits(base()).maxSpeed, 60f, 1e-3f, "mobility: no effect on cooldown")
        r.advance(5f)
        check(r.ready(), "mobility: ready again after the cooldown")
    }
    run {
        val r = MobilityRun(jets(), MobilityKind.JETS, 0f)
        val v = view().apply { facing = 0f; desiredFacing = 120f; flux = 0.3f }
        check(r.wantsUse(v), "mobility: jets for a turn of more than 90 degrees")
        v.desiredFacing = 20f
        check(!r.wantsUse(v), "mobility: no jets for a turn it makes in 1 s")
        v.desiredFacing = 60f
        check(r.wantsUse(v), "mobility: jets for a turn taking more than 2 s")
        v.desiredFacing = 0f; v.vx = 0f; v.vy = 0f; v.speed = 0f; v.desiredVx = 60f; v.desiredVy = 0f
        check(!r.wantsUse(v), "mobility: no jets for a speed change it makes in 1.5 s")
        v.vx = -50f; v.speed = 50f
        check(r.wantsUse(v), "mobility: jets when the wished velocity is opposite the actual one")
    }
    run {
        // burn drive: speed 260, reach = 2 x 260 x 0.5 + 5 x 260 + 70 = 1630
        val r = MobilityRun(burn(), MobilityKind.BURN, 0f)
        val v = view().apply { targetDist = 940f; targetOff = 5f; flux = 0.1f; targetBigger = true }
        check(r.wantsUse(v), "mobility: burn drive lunges at a bigger target within 0.25-0.7 of its reach")
        v.targetBigger = false
        check(!r.wantsUse(v), "mobility: no lunge at an equal target without a flux edge")
        v.targetDist = 1800f; v.targetOff = 20f
        check(r.wantsUse(v), "mobility: burn drive at a target beyond its reach within 30 degrees")
        v.flux = 0.8f
        check(!r.wantsUse(v), "mobility: no burn above 0.75 flux")
        v.flux = 0.1f; v.backOff = true
        check(!r.wantsUse(v), "mobility: no burn while backing off toward the target")
        v.backOff = false; v.pathSafe = false
        check(!r.wantsUse(v), "mobility: no burn with an ally in the path")
        v.pathSafe = true; v.angularVelocity = 15f
        check(!r.wantsUse(v), "mobility: no burn while turning")
        r.use()
        check(r.forward && r.noTurn && r.noShield, "mobility: a burning burn drive goes forward, no turning, no shield")
        r.advance(2f)
        near(r.limits(base()).maxSpeed, 260f, 1e-3f, "mobility: burn drive +200 top speed at full effect")
        r.advance(1f)
        v.angularVelocity = 0f; v.speed = 255f; v.closingSpeed = 10f
        check(!r.wantsStop(v), "mobility: the burn drive doesn't stop in its first 3 s active")
        r.advance(2.1f)
        // vanilla (A.java:642-655): the closing-speed rule is a turning drive's (combat_burn); a no-turn burn drive
        // stops when its target's bearing moved over 45 deg since the use
        check(!r.wantsStop(v), "mobility: a no-turn burn drive doesn't stop on the closing-speed rule")
        v.targetOff = 60f
        check(r.wantsStop(v), "mobility: it stops when its target's bearing moved over 45 deg since the use")
        r.stop()
        check(r.state == MobilityRun.State.OUT, "mobility: a stop goes to the charge-down")
    }
    run {
        val r = MobilityRun(microburn(), MobilityKind.MICROBURN, 0f)
        r.use(); r.advance(1.6f)
        check(r.charges == 1 && r.ready(), "mobility: microburn uses a charge and has another") { "${r.charges} ${r.state}" }
        near(r.limits(base()).acceleration, 120f, 1e-3f, "mobility: microburn's post-boost triples accel")
        r.use(); r.advance(1.6f)
        check(!r.ready(), "mobility: out of charges")
        r.advance(10f)
        check(r.ready(), "mobility: a charge regenerates in 10 s")
    }
    run {
        // a system AI's first evaluation after a snapshot: the residual life of its U(min, max) tracker interval
        check(trackerFirstEval(0f, 0.25f, 0.5f) == 0f, "systems: the first evaluation can be at once")
        check(kotlin.math.abs(trackerFirstEval(1f, 0.25f, 0.5f) - 0.5f) < 1e-4f, "systems: and at most the longest interval")
        check(kotlin.math.abs(trackerFirstEval(0.5f, 0.25f, 0.5f) - 0.1875f) < 1e-4f, "systems: median 0.1875 s for 0.25-0.5 s") {
            trackerFirstEval(0.5f, 0.25f, 0.5f).toString() }
        check(trackerFirstEval(0.5f, 0.5f, 1f) > trackerFirstEval(0.5f, 0.25f, 0.5f), "systems: a longer tracker waits longer")
    }
    run {
        // the microburn's forced evaluation (ifsuper.java:101-108): past 1 s of ready time, at the first settled step
        val r = MobilityRun(microburn(), MobilityKind.MICROBURN, 0f, 0f, 0.95f)
        check(!r.forcedDue(0.05f, true), "mobility: no forced evaluation before 1 s")
        check(!r.forcedDue(0.05f, true), "mobility: the clock passes 1 s on this step, firing on the next")
        check(!r.forcedDue(0.05f, false), "mobility: none while turning")
        check(r.forcedDue(0.05f, true), "mobility: the first settled step past 1 s evaluates")
        check(!r.forcedDue(0.05f, true), "mobility: then the clock restarts")
    }
}
