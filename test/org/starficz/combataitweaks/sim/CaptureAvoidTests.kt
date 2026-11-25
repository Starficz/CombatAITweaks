package org.starficz.combataitweaks.sim

// Unit tests for the 2026-11-25 (round 3) capture additions: the strafe's orbit side, flip latch and offensive coin
// (StrafeState), the collision avoidance's carried-over state (VanillaInfo.collision, CollisionAvoidState) with its
// pure helpers (CaptureMath), and the DEM drone weapons' sizes and hints (DemInfo). Each round-trips through the
// snapshot codec, and an older snapshot (no key) decodes to the default that means "older".

import org.starficz.combataitweaks.sim.model.*

private fun dropKeys(json: String, vararg keys: String): String {
    var s = json
    for (k in keys) s = s.replace(Regex(""",?"$k":(null|true|false|"[^"]*"|\{[^}]*\}|\[[^\]]*\]|[-\dE.]+|NaN)"""), "")
    return s.replace("{,", "{")
}

private fun vinfo(strafe: StrafeState? = null, collision: CollisionAvoidState? = null, avc: Boolean = false) = VanillaInfo(
    personality = "steady", recklessMode = false, weapons = emptyList(), threatRange = 1500f, projectileSpeed = 300f,
    automated = false, flags = emptyList(), avoidingCollision = avc, strafe = strafe, collision = collision)

private fun encV(v: VanillaInfo) = JsonW().also { SnapshotCodec.encVanillaInfo(it, v) }.sb.toString()
private fun decV(s: String) = SnapshotCodec.decVanillaInfo(JsonR(s).parseObj())

internal fun captureAvoidTests() {
    // the helpers: the hold is a quarter of the base on the ship's clock; NaN (no acceleration) holds nothing
    near(CaptureMath.collisionWindow(2f, 1f), 0.5f, 1e-6f, "capture avoid: hold window = base / 4")
    near(CaptureMath.collisionWindow(2f, 2f), 0.25f, 1e-6f, "capture avoid: a time-boosted ship's window is shorter in engine seconds")
    check(CaptureMath.collisionWindow(Float.NaN, 1f) == 0f && CaptureMath.collisionWindow(4f, 0f) == 1f, "capture avoid: NaN base -> 0, time mult 0 -> 1")
    check(CaptureMath.collisionHoldPlausible(0f) && CaptureMath.collisionHoldPlausible(5f) && CaptureMath.collisionHoldPlausible(Float.NaN),
        "capture avoid: hold base 0..5 or NaN is plausible")
    check(!CaptureMath.collisionHoldPlausible(-1f) && !CaptureMath.collisionHoldPlausible(90f), "capture avoid: a heading-like float is not")
    check(CaptureMath.sizeCode("SMALL") == 1 && CaptureMath.sizeCode("MEDIUM") == 2 && CaptureMath.sizeCode("LARGE") == 3 &&
        CaptureMath.sizeCode(null) == 0 && CaptureMath.sizeCode("HUGE") == 0, "capture avoid: weapon size codes")

    // the strafe's orbit side, flip latch and offensive coin
    val st = StrafeState(targetId = "T", side = 1f, escapeHeading = Float.NaN, pickFlag = false, blockedBehind = false,
        armorCoin = false, shieldCovers = true, orbitSide = -1f, orbitFlipped = true, offenseCoin = 1)
    val sj = encV(vinfo(strafe = st))
    val bs = decV(sj).strafe
    check(bs != null && bs.orbitSide == -1f && bs.orbitFlipped && bs.offenseCoin == 1 && bs.side == 1f,
        "capture avoid: the strafe's orbit side, latch and coin round-trip")
    val coin0 = decV(encV(vinfo(strafe = StrafeState("T", 0f, Float.NaN, pickFlag = true, blockedBehind = false,
        armorCoin = false, shieldCovers = false, offenseCoin = 0)))).strafe
    check(coin0 != null && coin0.offenseCoin == 0 && coin0.orbitSide == 0f && !coin0.orbitFlipped, "capture avoid: a false coin round-trips as 0")
    val olds = decV(sj.replace(Regex(""","orbitSide":[-\d.E]+,"orbitFlipped":(true|false),"offenseCoin":-?\d+"""), "")).strafe
    check(olds != null && olds.orbitSide == 0f && !olds.orbitFlipped && olds.offenseCoin == -1 && olds.targetId == "T",
        "capture avoid: an older strafe decodes to no orbit side, unflipped, unknown coin")

    // the collision avoidance state
    val ca = CollisionAvoidState(window = 0.4f, course = true, courseAge = 0.05f, body = true, bodyAge = 0.1f,
        bodyDirX = 0.6f, bodyDirY = -0.8f, bodyId = "S2", missile = false, missileAge = 3.5f, missileClear = false)
    val cj = encV(vinfo(collision = ca, avc = true))
    val bv = decV(cj)
    val bc = bv.collision
    check(bv.avoidingCollision && bc != null && bc.window == 0.4f && bc.course && bc.courseAge == 0.05f && bc.body &&
        bc.bodyAge == 0.1f && bc.bodyDirX == 0.6f && bc.bodyDirY == -0.8f && bc.bodyId == "S2" && !bc.missile &&
        bc.missileAge == 3.5f && bc.missileDirX.isNaN() && bc.missileDirY.isNaN() && !bc.missileClear,
        "capture avoid: the collision state round-trips (no missile direction -> NaN)")
    val none = decV(encV(vinfo(collision = CollisionAvoidState(0.3f, false, 9f, false, 9f, missile = true, missileAge = 0f,
        missileDirX = -1f, missileDirY = 0f)))).collision
    check(none != null && none.bodyId == null && none.bodyDirX.isNaN() && none.missile && none.missileDirX == -1f && none.missileClear,
        "capture avoid: a missile-only avoidance round-trips without a body")
    val oldv = decV(dropKeys(cj, "collision"))
    check(oldv.collision == null && oldv.avoidingCollision, "capture avoid: an older vanilla info decodes to no collision state")

    // the DEM drone weapons' sizes and hints
    val dem = DemInfo(minDelay = 0f, triggerDistance = 525f, preferredMin = 525f, preferredMax = 525f, turnRateBoost = 100f,
        targetingArc = 10f, targetingTime = 1f, firingTime = 1.25f, allowedDriftFraction = 0.33f, payloadIsBeam = true,
        payloadDamage = 800f, payloadEmp = 0f, payloadKind = DamageKind.ENERGY, payloadSoftFlux = true,
        payloadSize = 3, payloadHints = listOf("DANGEROUS", "STRIKE"), laserSize = 1, laserHints = listOf("PD"))
    val dj = JsonW().also { SnapshotCodec.encDemInfo(it, dem) }.sb.toString()
    val bd = SnapshotCodec.decDemInfo(JsonR(dj).parseObj())
    check(bd.payloadSize == 3 && bd.payloadHints == listOf("DANGEROUS", "STRIKE") && bd.laserSize == 1 && bd.laserHints == listOf("PD"),
        "capture avoid: the DEM drone weapons' sizes and hints round-trip")
    val od = SnapshotCodec.decDemInfo(JsonR(dropKeys(dj, "payloadSize", "payloadHints", "laserSize", "laserHints")).parseObj())
    check(od.payloadSize == 0 && od.payloadHints.isEmpty() && od.laserSize == 0 && od.laserHints.isEmpty() && od.payloadDamage == 800f,
        "capture avoid: an older DEM decodes to unknown sizes and no hints")
}
