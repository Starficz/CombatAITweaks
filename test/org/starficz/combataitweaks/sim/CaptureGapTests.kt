package org.starficz.combataitweaks.sim

// Unit tests for the vv-capture fields: vanilla ships' targeting radii (the sim's radii(a, t)), the seen-enemies
// time left (SimShip.seenLeft, seenAtCapture), the travel drive (SimShip.travel) and the burn drive AI's state
// (VanillaInfo.burnAi). Each round-trips through the snapshot codec, and an older snapshot (no key) decodes to the
// default: no radius (the collision radius), not on the list, no travel drive, no burn state.

import org.starficz.combataitweaks.sim.model.*

private fun gapSnap(a: SimShip, t: SimShip, radii: Map<String, Map<String, Float>>, burn: BurnAiState?): Snapshot {
    fun vi(b: BurnAiState?) = VanillaInfo(personality = "steady", recklessMode = false, weapons = emptyList(), threatRange = 1500f,
        projectileSpeed = 300f, automated = false, flags = emptyList(), burnAi = b)
    return Snapshot(
        time = 10f, ships = listOf(a, t), params = SimParams(20), targetingRadius = radii, ownTargetRadius = emptyMap(),
        inputs = DamageInputs(emptyList(), emptyList(), emptyList(), emptyMap(), DamageRules()),
        cat = emptySet(), vanilla = mapOf(a.id to vi(burn), t.id to vi(null)),
    )
}

private fun SimShip.with(seenLeft: Float, fogHidden: Boolean, travel: TravelDriveInfo?) = SimShip(
    id, owner, hullClass, collisionRadius, x, y, vx, vy, facing, angularVelocity, maxSpeed, acceleration, deceleration,
    turnAcceleration, maxTurnRate, timeMult, cruiseSpeed, silenceTime, hardFluxLevel, isPhaseShip, system, weaponReach,
    engagementRange, bestFacingOffset, maneuverTargetId, maneuverRange, carrierId, wingRange, parentId, moduleOffsetDist,
    moduleOffsetAngle, moduleFacingOffset, fogHidden = fogHidden, seenLeft = seenLeft, travel = travel,
    reallyPhaseShip = false, slotSystem = SystemInfo(readyIn = 0f, activeTime = 5f, cooldown = 12f, burstPotential = 0f,
        activeSpeedIncrease = 0f, id = "damper", aiType = "DAMPER_FIELD"),
)

internal fun captureGapTests() {
    val travel = TravelDriveInfo(state = 3, effectLevel = 0.4f, stateLeft = 0.8f, inTime = 0.5f, activeDur = 2f, outTime = 2f,
        speedAdd = 0f, accelAdd = 600f, decelAdd = 0f, turnAccelAdd = 0f, turnRateAdd = 0f, driveLeft = 1.5f)
    val burn = BurnAiState(sinceOn = 3.5f, angleAtOn = 12.5f, blockedAtOn = true, steady = 4.25f, checkClock = 0.75f, dashSpeed = 480f)
    val a = ship("A", owner = 0, x = 0f, radius = 60f).with(seenLeft = 17.5f, fogHidden = true, travel = travel)
    val t = ship("T", owner = 1, x = 1000f, radius = 120f)
    // vanilla's radius of T toward A (the bounds' reach along the bearing), smaller than T's collision radius
    val snap = gapSnap(a, t, mapOf("T" to mapOf("A" to 91f)), burn)
    val json = snap.encode()
    val back = Snapshot.decode(json)

    // the codec
    val ba = back.ships[0]
    check(ba.seenLeft == 17.5f && ba.fogHidden, "capture gaps: seenLeft round-trips")
    val bt = ba.travel
    check(bt != null && bt.state == 3 && bt.effectLevel == 0.4f && bt.stateLeft == 0.8f && bt.inTime == 0.5f &&
        bt.activeDur == 2f && bt.outTime == 2f && bt.speedAdd == 0f && bt.accelAdd == 600f && bt.decelAdd == 0f &&
        bt.turnAccelAdd == 0f && bt.turnRateAdd == 0f && bt.driveLeft == 1.5f, "capture gaps: the travel drive round-trips")
    // vv-capture4's travel drive (no drive timer): unknown, -1
    val noTimer = Snapshot.decode(json.replace(",\"driveLeft\":1.5", "")).ships[0].travel
    check(noTimer != null && noTimer.driveLeft == -1f && noTimer.accelAdd == 600f, "capture gaps: a travel drive without its timer decodes to -1")
    check(back.ships[1].travel == null && back.ships[1].seenLeft == 0f, "capture gaps: no travel drive, not seen round-trip")
    val bb = back.vanilla["A"]?.burnAi
    check(bb != null && bb.sinceOn == 3.5f && bb.angleAtOn == 12.5f && bb.blockedAtOn && bb.steady == 4.25f &&
        bb.checkClock == 0.75f && bb.dashSpeed == 480f, "capture gaps: the burn AI state round-trips")
    check(back.vanilla["T"]?.burnAi == null, "capture gaps: no burn AI state round-trips as none")
    check(back.targetingRadius["T"]?.get("A") == 91f, "capture gaps: vanilla targeting radii round-trip")
    check(ba.reallyPhaseShip == false && ba.slotSystem?.aiType == "DAMPER_FIELD" && ba.slotSystem?.id == "damper" &&
        ba.slotSystem?.cooldown == 12f, "capture gaps: the phase slot's damper and reallyPhaseShip round-trip")
    check(back.ships[1].reallyPhaseShip == null && back.ships[1].slotSystem == null, "capture gaps: no slot system round-trips as none")

    // older snapshots: no keys -> defaults
    val legacyJson = json.replace(Regex(""","seenLeft":[^,}]*"""), "").replace(Regex(""","travel":(null|\{[^}]*\})"""), "")
        .replace(Regex(""","burnAi":(null|\{[^}]*\})"""), "")
        .replace(Regex(""","reallyPhaseShip":(null|true|false)"""), "")
        .replace(Regex(""","slotSystem":(null|\{[^}]*\})"""), "")
    check(!legacyJson.contains("seenLeft") && !legacyJson.contains("\"travel\"") && !legacyJson.contains("burnAi"),
        "capture gaps: the legacy fixture has none of the new keys")
    val legacy = Snapshot.decode(legacyJson)
    check(!legacyJson.contains("slotSystem") && !legacyJson.contains("reallyPhaseShip"), "capture gaps: the legacy fixture has no slot keys")
    check(legacy.ships.all { it.seenLeft == 0f && it.travel == null && it.reallyPhaseShip == null && it.slotSystem == null } &&
        legacy.vanilla.values.all { it.burnAi == null },
        "capture gaps: older snapshots decode to not seen, no travel drive, no burn state")

    // the seen seed: hidden at the capture but still on the list reads as seen; hidden and off it, never seen
    check(ba.seenAtCapture, "capture gaps: hidden but on the seen list is seen at the capture")
    check(!legacy.ships[0].seenAtCapture, "capture gaps: hidden and not on the list (older snapshots) is not seen")
    check(back.ships[1].seenAtCapture, "capture gaps: visible at the capture is seen")

    // the sim's radii(a, t): a's radius + t's targeting radius toward a (capped at t's collision radius); a pair
    // without one falls back to the collision radius
    val sim = VanillaSim(back)
    val (sa, st) = sim.agents[0] to sim.agents[1]
    near(sim.radii(sa, st), 60f + 91f, 0.001f, "capture gaps: radii(a, t) uses the captured vanilla radius")
    near(sim.radii(st, sa), 120f + 60f, 0.001f, "capture gaps: radii without a captured radius falls back to collision")
    val capped = VanillaSim(gapSnap(a, t, mapOf("T" to mapOf("A" to 500f)), null))
    near(capped.radii(capped.agents[0], capped.agents[1]), 60f + 120f, 0.001f, "capture gaps: radii caps at the collision radius")
}
