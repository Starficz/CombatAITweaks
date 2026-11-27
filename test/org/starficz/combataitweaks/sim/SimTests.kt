package org.starficz.combataitweaks.sim

import kotlin.math.abs
import kotlin.math.min
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.motion.*

// Plain-JVM unit tests for the pure `sim` package. Run with test/run-unit-tests.ps1 (no game needed).

internal var passed = 0
internal var failed = 0

internal fun check(ok: Boolean, name: String, detail: () -> String = { "" }) {
    if (ok) passed++ else failed++
    println((if (ok) "ok    " else "FAIL  ") + name + (if (!ok) "  -- " + detail() else ""))
}

internal fun near(actual: Float, expected: Float, tolerance: Float, name: String) =
    check(abs(actual - expected) <= tolerance, name) { "expected $expected +- $tolerance, got $actual" }

internal fun ship(
    id: String, owner: Int = 0, x: Float = 0f, y: Float = 0f, vx: Float = 0f, vy: Float = 0f, facing: Float = 0f,
    hull: HullClass = HullClass.FRIGATE, radius: Float = 50f,
    maxSpeed: Float = 150f, accel: Float = 100f, decel: Float = 50f, turnAccel: Float = 60f, maxTurn: Float = 30f,
    reach: Float = 700f, engagement: Float = 700f, bestOffset: Float = 0f, system: SystemInfo? = null,
    silence: Float = 0f, parent: String? = null, offDist: Float = 0f, offAngle: Float = 0f,
    carrier: String? = null, wingRange: Float = 0f, maneuverTarget: String? = null, maneuverRange: Float? = null,
    gunReach: Float = reach, mass: Float = 0f, shipTarget: String? = null, objCapRange: Float = -1f, objCapRate: Float = -1f,
    navBonus: Float = -1f,
) = SimShip(
    id, owner, hull, radius, x, y, vx, vy, facing, 0f,
    maxSpeed, accel, decel, turnAccel, maxTurn, 1f, maxSpeed,
    silence, 0f, false, system,
    reach, engagement, bestOffset, maneuverTarget, maneuverRange,
    carrier, wingRange, parent, offDist, offAngle, 0f,
    gunReach = gunReach, mass = mass, shipTargetId = shipTarget, objCapRange = objCapRange, objCapRate = objCapRate, navBonus = navBonus,
)

private fun weapon(
    group: Int = 0, size: WeaponSize = WeaponSize.MEDIUM, kind: WeaponKind = WeaponKind.BALLISTIC,
    hardpoint: Boolean = false, angle: Float = 0f, arc: Float = 120f, range: Float = 700f, forward: Float = 50f,
    lowAmmo: Boolean = false, pd: Boolean = false, pdOnly: Boolean = false, dps: Float = 100f,
) = WeaponInfo(group, size, kind, hardpoint, angle, arc, range, forward, true, lowAmmo, pd, pdOnly, dps)

fun main() {
    // the tests read the sim's diagnostics (DefenseOutcome detail arrays, the shield audit): off in the game
    SimDebug.diagnostics = true
    kinematics()
    engagement()
    damage()
    steerTests()
    bracketTests()
    judgeTests()
    thrustTests()
    statHistoryTests()
    mobilityTests()
    systemTargetTests()
    burnAllyTests()
    backDirTests()
    ventThreatTests()
    emptyVentTests()
    netValueTests()
    damageDealtTests()
    overloadDropTests()
    catShieldTests()
    replanDropsTests()
    clusterSearchTests()
    tuningTests()
    missileVolleyTests()
    shieldBleedTests()
    missileDirTests()
    dangerScanTests()
    damageSideTests()
    weaponsLaneTests()
    phasePassTests()
    empPhaseTests()
    empSlotTests()
    missileCoverTests()
    ventDangerTests()
    policyTests()
    retreatResumeTests()
    attackLockTests()
    pdTurretTests()
    attackPlanTests()
    captureRuleTests()
    fluxTradeTests()
    safeRetargetTests()
    overkillDivertTests()
    facingTests()
    catMobilityTests()
    sysSearchTests()
    marginTests()
    vanillaMotionTests()
    fortressTests()
    burnResumeTests()
    slotDamperTests()
    damperDecisionTests()
    travelDriveGateTests()
    flareAndCollisionTests()
    captureGapTests()
    v4Tests()
    objectivesTests()
    captureFieldsTests()
    captureClockTests()
    captureStatsTests()
    captureAvoidTests()
    captureFlareTests()
    flareLureTests()
    motionResumeTests()
    shotFieldTests()
    pdShotTests()
    forkTests()
    oracleTests()
    directTests()
    println()
    println("UNIT TESTS: $passed ok, $failed failed")
    if (failed > 0) kotlin.system.exitProcess(1)
}

private fun kinematics() {
    val frigate = EngineLimits(maxSpeed = 300f, acceleration = 100f, deceleration = 50f, strafeFactor = 1f,
        turnAcceleration = 60f, maxTurnRate = 30f)
    near(Motion.maxAccelToward(frigate, 0f, 1f, 0f), 100f, 0.01f, "kinematics: forward thrust uses acceleration")
    near(Motion.maxAccelToward(frigate, 0f, -1f, 0f), 50f, 0.01f, "kinematics: backward thrust uses deceleration")
    val cruiser = EngineLimits(300f, 100f, 50f, HullClass.CRUISER.strafeFactor, 60f, 30f)
    near(Motion.maxAccelToward(cruiser, 0f, 0f, 1f), 50f, 0.01f, "kinematics: cruiser strafes at half acceleration")
    // 45 degrees on a frigate: both axes at their limit of 100, so the combined vector is 100 * sqrt(2)
    near(Motion.maxAccelToward(frigate, 0f, 0.70710677f, 0.70710677f), 141.42f, 0.5f, "kinematics: diagonal thrust saturates both axes")
    // facing matters: same world direction, ship turned around, is backwards thrust
    near(Motion.maxAccelToward(frigate, 180f, 1f, 0f), 50f, 0.01f, "kinematics: world direction is resolved against facing")

    // facing +x: full forward thrust is the acceleration along x, full reverse the deceleration against it
    val body = Body(0f, 0f, 0f, 0f, 0f, 0f)
    repeat(20) { Motion.step(body, frigate, frigate.acceleration, 0f, false, DT) }
    near(body.vx, 100f, 1f, "kinematics: 1 s of forward input reaches acceleration x 1 s")

    val back = Body(0f, 0f, 0f, 0f, 0f, 0f)
    repeat(20) { Motion.step(back, frigate, -frigate.deceleration, 0f, false, DT) }
    near(back.vx, -50f, 0.5f, "kinematics: 1 s of backward input reaches deceleration x 1 s")

    val fast = Body(0f, 0f, 400f, 0f, 0f, 0f)
    repeat(5) { Motion.step(fast, frigate, 0f, 0f, false, DT) }
    near(fast.speed, 350f, 0.5f, "kinematics: above max speed, speed bleeds at 2 x max(accel, decel)")
    repeat(40) { Motion.step(fast, frigate, 0f, 0f, false, DT) }
    near(fast.speed, 300f, 0.5f, "kinematics: bleed stops at max speed")

    val braking = Body(0f, 0f, 100f, 0f, 0f, 0f)
    repeat(20) { Motion.step(braking, frigate, 0f, 0f, true, DT) }
    near(braking.speed, 50f, 0.5f, "kinematics: braking removes deceleration x 1 s")

    val turner = Body(0f, 0f, 0f, 0f, 0f, 0f)
    repeat(400) { Motion.turnToward(turner, frigate, 90f, DT) }
    check(abs(shortestRotation(turner.facing, 90f)) < 1f && abs(turner.angularVelocity) < 1f,
        "kinematics: turn settles within 1 degree") { "facing ${turner.facing}, w ${turner.angularVelocity}" }
    var maxOvershoot = 0f
    val turner2 = Body(0f, 0f, 0f, 0f, 0f, 0f)
    repeat(400) { Motion.turnToward(turner2, frigate, 90f, DT); maxOvershoot = maxOf(maxOvershoot, shortestRotation(90f, turner2.facing)) }
    check(maxOvershoot < 3f, "kinematics: turn overshoots by under 3 degrees") { "overshoot $maxOvershoot" }
}

private fun engagement() {
    // forward guns: radius 100, mounted 50 forward -> forward offset 0.6*100 - 50 = 10
    val guns = listOf(weapon(range = 700f), weapon(range = 900f))
    near(Engagement.baseRange(guns, 100f), 690f, 0.01f, "engagement: shortest weapon of the group, less the mount offset")

    // a heavier missile group is primary, but vanilla caps the range at the best gun group's
    val mixed = listOf(
        weapon(group = 0, size = WeaponSize.LARGE, kind = WeaponKind.MISSILE, hardpoint = true, arc = 10f, range = 2500f),
        weapon(group = 1, size = WeaponSize.SMALL, range = 800f, forward = 60f),
    )
    near(Engagement.baseRange(mixed, 100f), 800f, 0.01f, "engagement: missile primary group is capped by gun range")

    val missilesOnly = listOf(weapon(kind = WeaponKind.MISSILE, range = 2500f, arc = 10f, hardpoint = true))
    near(Engagement.baseRange(missilesOnly, 100f), 2000f, 0.01f, "engagement: no gun group falls back to 2000")

    // broadside guns don't face forward: no mount offset
    val broadside = listOf(weapon(angle = 90f, arc = 60f, range = 900f), weapon(angle = 90f, arc = 60f, range = 1000f))
    near(Engagement.baseRange(broadside, 100f), 900f, 0.01f, "engagement: broadside group range without forward offset")

    // weights: large hardpoint ballistic = 7 * 2 + 1 = 15; small PD turret energy = 1 * 0.25
    near(Engagement.weight(weapon(size = WeaponSize.LARGE, hardpoint = true, arc = 10f)), 15f, 0.01f, "engagement: large hardpoint ballistic weight")
    near(Engagement.weight(weapon(size = WeaponSize.SMALL, kind = WeaponKind.ENERGY, pd = true)), 0.25f, 0.01f, "engagement: small PD weight")
    // a rear turret (arc 90 centred on 180) is 135 degrees off forward at its nearest edge
    near(Engagement.weight(weapon(size = WeaponSize.MEDIUM, kind = WeaponKind.ENERGY, angle = 180f, arc = 90f)), 3f * 45f / 180f, 0.01f,
        "engagement: off-forward weapons weigh less")

    // the heavier group wins primary even if it's shorter
    val twoGroups = listOf(
        weapon(group = 0, size = WeaponSize.LARGE, range = 600f),
        weapon(group = 1, size = WeaponSize.SMALL, range = 1200f),
    )
    near(Engagement.baseRange(twoGroups, 100f), 590f, 0.01f, "engagement: highest-scoring group sets the range")

    near(Engagement.weaponReach(listOf(weapon(range = 700f), weapon(range = 1200f, pdOnly = true))), 700f, 0.01f,
        "engagement: PD-only weapons don't count for reach")

    near(Engagement.bestFacingOffset(broadside), -90f, 0.01f, "facing: broadside guns on the left want the target on the left")
    near(Engagement.bestFacingOffset(guns), 0f, 0.01f, "facing: forward guns face the target")
}

