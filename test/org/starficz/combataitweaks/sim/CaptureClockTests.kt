package org.starficz.combataitweaks.sim

// Unit tests for the 2026-11-24 dev-split capture additions: the current maneuver's clock (VanillaInfo.maneuverElapsed,
// maneuverDuration), the AI flags' time left (VanillaInfo.flagLeft) and the projectile proximity fuse (SimWeapon /
// PdWeapon.fuseRange, fuseRadius). Each round-trips through the snapshot codec, and an older snapshot (no key)
// decodes to the default. Also: BackOffTraits captured with crOffset only keeps the old defaults.

import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.weapons.PdWeapon

private fun noKeys(json: String, vararg keys: String): String {
    var s = json
    for (k in keys) s = s.replace(Regex(""",?"$k":(null|true|false|"[^"]*"|\[[^\]]*\]|[-\dE.]+)"""), "")
    return s.replace("{,", "{")
}

internal fun captureClockTests() {
    val v = VanillaInfo(personality = "steady", recklessMode = false, weapons = emptyList(), threatRange = 1500f,
        projectileSpeed = 300f, automated = false, flags = listOf("BACK_OFF", "DO_NOT_VENT"), flagLeft = floatArrayOf(2.5f, 0.25f),
        maneuver = "StrafeTargetManeuverV2", maneuverElapsed = 1.25f, maneuverDuration = 3.5f)
    val vj = JsonW().also { SnapshotCodec.encVanillaInfo(it, v) }.sb.toString()
    val bv = SnapshotCodec.decVanillaInfo(JsonR(vj).parseObj())
    check(bv.flags == listOf("BACK_OFF", "DO_NOT_VENT") && bv.flagLeft.contentEquals(floatArrayOf(2.5f, 0.25f)) &&
        bv.maneuverElapsed == 1.25f && bv.maneuverDuration == 3.5f && bv.maneuver == "StrafeTargetManeuverV2",
        "capture clocks: maneuver clock and flag time left round-trip")
    val lv = SnapshotCodec.decVanillaInfo(JsonR(noKeys(vj, "flagLeft", "maneuverElapsed", "maneuverDuration")).parseObj())
    check(lv.flagLeft.isEmpty() && lv.maneuverElapsed == -1f && lv.maneuverDuration == -1f && lv.flags.size == 2,
        "capture clocks: an older vanilla info decodes to no clocks")

    val pd = PdWeapon(mountX = 0f, mountY = 0f, slotAngle = 0f, arc = 360f, turnRate = 90f, range = 600f, speed = 800f,
        spread = 5f, dps = 200f, inaccuracy = 1f, fuseRange = 35f, fuseRadius = 50f)
    val pj = JsonW().also { SnapshotCodec.encPdWeapon(it, pd) }.sb.toString()
    val bp = SnapshotCodec.decPdWeapon(JsonR(pj).parseObj())
    check(bp.fuseRange == 35f && bp.fuseRadius == 50f, "capture clocks: the PD weapon's proximity fuse round-trips")
    val lp = SnapshotCodec.decPdWeapon(JsonR(noKeys(pj, "fuseRange", "fuseRadius")).parseObj())
    check(lp.fuseRange == 0f && lp.fuseRadius == 0f && lp.range == 600f, "capture clocks: an older PD weapon has no fuse")

    val b = BackOffTraits(crOffset = 0.1f)
    check(b.crOffset == 0.1f && b.base == 0.8f && b.sizeStep == 0.15f && b.floor == 0.3f && !b.phase && b.onFlux && b.atAll,
        "capture clocks: back-off traits captured with crOffset only keep the defaults")
}
