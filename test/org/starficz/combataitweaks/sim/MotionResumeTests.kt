package org.starficz.combataitweaks.sim

// Unit tests for the motion lane's capture12 fixes (2026-11-24): the run's first pick resumes the captured maneuver's
// clock, captured AI flags last their captured time left, and the behaviour module's corner stand-off sets BACK_OFF.

import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.vanilla.capturedManeuverKind
import org.starficz.combataitweaks.sim.vanilla.cornerCheese
import org.starficz.combataitweaks.sim.vanilla.pickManeuver
import org.starficz.combataitweaks.sim.vanilla.resumeManeuver
import org.starficz.combataitweaks.sim.vanilla.simManeuverKind
import org.starficz.combataitweaks.sim.vanilla.stalledBackOff

internal fun motionResumeTests() {
    maneuverResumeTests()
    flagLeftTests()
    cornerBackOffTests()
    strafeResumeTests()
    stallWarmupTests()
    cornerSeedTests()
}

private fun resumeDef(id: String, own: Int, hc: HullClass, r: Float) = SimDefense(
    shipId = id, hullClass = hc, isDrone = false, collisionRadius = r, hitRadius = r, timeMult = 1f,
    shield = ShieldKind.NONE, shieldArc = 0f, shieldOffset = 0f, shieldOn = false, shieldActiveArc = 0f,
    unfoldTime = 0f, upkeep = 0f, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
    shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
    flux = 0f, hardFlux = 0f, maxFlux = 5000f, dissipation = 200f, hardFluxDissipationFraction = 0f,
    ventRate = 500f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
    kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
    armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = 6000f, maxHull = 6000f,
    modules = emptyList(), owner = own, system = null,
)

/** A vanilla destroyer "D" (owner 1) with [info], its captured target frigate "F" 900 east, on an 18,000 square map. */
private fun duel(info: VanillaInfo, mr: Float? = null, fx: Float = 900f): VanillaSim {
    val d = ship("D", owner = 1, hull = HullClass.DESTROYER, radius = 50f, maxSpeed = 60f, maneuverTarget = "F", maneuverRange = mr)
    val f = ship("F", owner = 0, x = fx, hull = HullClass.FRIGATE, radius = 50f)
    val snap = Snapshot(
        time = 100f, ships = listOf(d, f), params = SimParams(20), targetingRadius = emptyMap(), ownTargetRadius = emptyMap(),
        inputs = DamageInputs(emptyList(), emptyList(), emptyList(),
            mapOf("D" to resumeDef("D", 1, HullClass.DESTROYER, 50f), "F" to resumeDef("F", 0, HullClass.FRIGATE, 50f)), DamageRules()),
        cat = emptySet(), vanilla = mapOf("D" to info), mapHalfW = 9000f, mapHalfH = 9000f,
    )
    return VanillaSim(snap)
}

private fun info(maneuver: String = "", elapsed: Float = -1f, duration: Float = -1f, flags: List<String> = emptyList(),
                 flagLeft: FloatArray = FloatArray(0), strafe: StrafeState? = null) = VanillaInfo(
    personality = "steady", recklessMode = false,
    weapons = listOf(WeaponInfo(0, WeaponSize.MEDIUM, WeaponKind.BALLISTIC, false, 0f, 120f, 700f, 50f, true, false, false, false, 100f)),
    threatRange = 700f, projectileSpeed = 800f, automated = false, flags = flags, flagLeft = flagLeft, strength = 10f,
    deployedFor = 300f, maneuver = maneuver, maneuverElapsed = elapsed, maneuverDuration = duration, strafe = strafe)

private val NAME = mapOf('s' to "StrafeTargetManeuverV2", 'P' to "super", 'e' to "EscortTargetManeuverV3", 'm' to "ExploreManeuver")

private fun maneuverResumeTests() {
    check(capturedManeuverKind("StrafeTargetManeuverV2") == 's' && capturedManeuverKind("super") == 'P' &&
        capturedManeuverKind("ooOoOOOO") == 'm' && capturedManeuverKind("G") == null, "maneuver resume: captured class -> kind")
    // the kind the sim picks here, without a captured clock
    val probe = duel(info())
    val pd = probe.agents.first { it.id == "D" }
    with(probe) { pickManeuver(pd, 0f) }
    val kind = simManeuverKind(pd) ?: 's'
    val fresh = pd.maneuverLeft
    // the same kind captured, 1.0 of 2.5 s run: the first pick lasts the 1.5 s left (maneuvers/I.java:104-108, RC7)
    val same = duel(info(NAME.getValue(kind), 1f, 2.5f))
    val sd = same.agents.first { it.id == "D" }
    with(same) { pickManeuver(sd, 0f); resumeManeuver(sd) }
    near(sd.maneuverLeft, 1.5f, 1e-3f, "maneuver resume: the captured $kind's time left (fresh pick: $fresh)")
    // no clock captured: the fresh duration stands
    val none = duel(info(NAME.getValue(kind)))
    val nd = none.agents.first { it.id == "D" }
    with(none) { pickManeuver(nd, 0f); resumeManeuver(nd) }
    near(nd.maneuverLeft, fresh, 1e-3f, "maneuver resume: no captured clock, the fresh duration")
    // another kind captured (an escort without its escortee): not resumed
    val other = duel(info(if (kind == 'e') "ExploreManeuver" else "EscortTargetManeuverV3", 1f, 2.5f))
    val od = other.agents.first { it.id == "D" }
    with(other) { pickManeuver(od, 0f); resumeManeuver(od) }
    near(od.maneuverLeft, fresh, 1e-3f, "maneuver resume: a captured maneuver of another kind isn't forced")
}

private fun flagLeftTests() {
    // ShipwideAIFlags' time left as captured (flagLeft); -1 (unknown) falls back to the flag's default
    val sim = duel(info(flags = listOf("BACK_OFF", "DO_NOT_VENT", "AVOIDING_BORDER"), flagLeft = floatArrayOf(3.2f, -1f, 4f)))
    val d = sim.agents.first { it.id == "D" }
    near(d.backOffFlagUntil, 3.2f, 1e-4f, "flag left: a captured BACK_OFF lasts its captured 3.2 s, not 0.5")
    near(d.doNotVentUntil, 0.5f, 1e-4f, "flag left: unknown time left -> the 0.5 s default")
    near(d.borderUntil, 4f, 1e-4f, "flag left: AVOIDING_BORDER's captured time left")
    check(d.nonEssentialUntil < 0f, "flag left: a flag not set stays unset")
    // older snapshots without flagLeft
    val old = duel(info(flags = listOf("BACK_OFF")))
    near(old.agents.first { it.id == "D" }.backOffFlagUntil, 0.5f, 1e-4f, "flag left: no flagLeft captured -> 0.5 s")
}

/** A player-side cruiser "P" at ([x], [y]) and five enemy destroyers 2,000 north-east of it, on an 18,000 square map. */
private fun cornerScene(x: Float, y: Float): VanillaSim {
    val ships = listOf(ship("P", owner = 0, x = x, y = y, hull = HullClass.CRUISER, radius = 120f)) +
        (0 until 5).map { k -> ship("E$k", owner = 1, x = x + 1400f + 60f * k, y = y + 1400f - 60f * k, hull = HullClass.DESTROYER, radius = 60f) }
    val snap = Snapshot(
        time = 300f, ships = ships, params = SimParams(20), targetingRadius = emptyMap(), ownTargetRadius = emptyMap(),
        inputs = DamageInputs(emptyList(), emptyList(), emptyList(),
            ships.associate { it.id to resumeDef(it.id, it.owner, it.hullClass, it.collisionRadius) }, DamageRules()),
        cat = emptySet(), vanilla = emptyMap(), mapHalfW = 9000f, mapHalfH = 9000f,
    )
    return VanillaSim(snap)
}

private fun cornerBackOffTests() {
    // the behaviour module's tick (N.java:311-327, RC7): its target among the corner-cheese targets -> BACK_OFF and
    // BACK_OFF_MIN_RANGE 3,700 for 1 s
    val s = cornerScene(-8500f, -8500f)
    val e = s.agents.first { it.id == "E0" }
    with(s) { stalledBackOff(e, 1f) }
    check(e.backOffFlagUntil >= 2f - 1e-4f && e.backOffMinUntil >= 2f - 1e-4f && e.backOffMinRange == 3700f,
        "corner back-off: BACK_OFF + BACK_OFF_MIN_RANGE 3700 vs a corner-cheese target") {
        "until ${e.backOffFlagUntil}, min ${e.backOffMinRange} until ${e.backOffMinUntil}" }
    val m = cornerScene(0f, 0f)
    val em = m.agents.first { it.id == "E0" }
    with(m) { stalledBackOff(em, 1f) }
    check(em.backOffMinUntil < 0f, "corner back-off: none vs a target mid-map") { "min until ${em.backOffMinUntil}" }
}

// ---------------------------------------------------------------------------------------------- capture13 (round 15)

private fun strafeState(target: String, side: Float) = StrafeState(targetId = target, side = side, escapeHeading = Float.NaN,
    pickFlag = false, blockedBehind = false, armorCoin = false, shieldCovers = true)

private fun strafeResumeTests() {
    // a captured strafe with time left goes on as itself (maneuvers/I.java:104-108, RC7): its target, the range its
    // MANEUVER_RANGE_FROM_TARGET flag held less the radii, its side, and the time left, whatever the sim picked
    val sim = duel(info("StrafeTargetManeuverV2", 1f, 2.5f, strafe = strafeState("F", -1f)), mr = 600f)
    val d = sim.agents.first { it.id == "D" }
    with(sim) { pickManeuver(d, 0f); resumeManeuver(d) }
    check(simManeuverKind(d) == 's' && d.target == sim.agents.first { it.id == "F" }.index, "strafe resume: strafing its captured target")
    near(d.range, 500f, 1e-3f, "strafe resume: the captured range less the radii")
    check(d.sideCentroid == -1, "strafe resume: the captured side") { "side ${d.sideCentroid}" }
    near(d.maneuverLeft, 1.5f, 1e-3f, "strafe resume: the captured time left")
    // a captured escort with no friendly ship to escort: not forced
    val esc = duel(info("EscortTargetManeuverV3", 1f, 2.5f))
    val e = esc.agents.first { it.id == "D" }
    with(esc) { pickManeuver(e, 0f); resumeManeuver(e) }
    check(simManeuverKind(e) != 'e', "escort resume: no escortee, no escort")
}

private fun stallWarmupTests() {
    // the stall check (N.java:227-235, RC7): a target beyond its reach within 3000, flat range, no backing off. Within the
    // first 5 s (the prefilled statistics) only a BACK_OFF the snapshot had is renewed
    val fresh = duel(info(), fx = 1300f)
    val a = fresh.agents.first { it.id == "D" }
    with(fresh) { stalledBackOff(a, 1f) }
    check(a.backOffFlagUntil < 1f, "stall warmup: no new BACK_OFF from the prefill") { "until ${a.backOffFlagUntil}" }
    val later = duel(info(), fx = 1300f)
    val b = later.agents.first { it.id == "D" }
    with(later) { stalledBackOff(b, 6f) }
    check(b.backOffFlagUntil >= 7f - 1e-4f, "stall warmup: after 5 s the stall backs off") { "until ${b.backOffFlagUntil}" }
    val held = duel(info(flags = listOf("BACK_OFF"), flagLeft = floatArrayOf(0.2f)), fx = 1300f)
    val c = held.agents.first { it.id == "D" }
    with(held) { stalledBackOff(c, 1f) }
    check(c.backOffFlagUntil >= 2f - 1e-4f, "stall warmup: a captured BACK_OFF is renewed") { "until ${c.backOffFlagUntil}" }
}

/** Player ship "P" mid-map; enemies "E0" (STANDING_OFF vs P) and "E1" targeting [e1Target]. */
private fun cornerSeedScene(e1Target: String): VanillaSim {
    val ships = listOf(ship("P", owner = 0, hull = HullClass.CRUISER, radius = 120f),
        ship("E0", owner = 1, x = 2000f, hull = HullClass.DESTROYER, radius = 60f, maneuverTarget = "P"),
        ship("E1", owner = 1, x = 2000f, y = 400f, hull = HullClass.DESTROYER, radius = 60f, maneuverTarget = e1Target),
        ship("Q", owner = 0, x = 4000f, y = 4000f, hull = HullClass.CRUISER, radius = 120f))
    val snap = Snapshot(
        time = 300f, ships = ships, params = SimParams(20), targetingRadius = emptyMap(), ownTargetRadius = emptyMap(),
        inputs = DamageInputs(emptyList(), emptyList(), emptyList(),
            ships.associate { it.id to resumeDef(it.id, it.owner, it.hullClass, it.collisionRadius) }, DamageRules()),
        cat = emptySet(), vanilla = mapOf("E0" to info(flags = listOf("STANDING_OFF_VS_SHIP_ON_MAP_BORDER")), "E1" to info()),
        mapHalfW = 9000f, mapHalfH = 9000f,
    )
    return VanillaSim(snap)
}

private fun cornerSeedTests() {
    // a captured STANDING_OFF marks its target as the engine's corner-cheese target for 1-2 s (CombatEngine.java:3036-3113)
    val ok = cornerSeedScene("Q")
    check(with(ok) { cornerCheese(agents.first { it.id == "P" }, 0.1f) }, "corner seed: the stand-off's target is marked")
    // ... unless another ship of that side targets it without the flag (the module would have flagged it: the mark lapsed)
    val lapsed = cornerSeedScene("P")
    check(!with(lapsed) { cornerCheese(agents.first { it.id == "P" }, 0.1f) }, "corner seed: a ship on it without the flag -> lapsed")
}
