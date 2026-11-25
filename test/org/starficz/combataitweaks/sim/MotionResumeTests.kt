package org.starficz.combataitweaks.sim

// Unit tests for the motion lane's capture12 fixes (2026-11-24): the run's first pick resumes the captured maneuver's
// clock, captured AI flags last their captured time left, and the behaviour module's corner stand-off sets BACK_OFF.

import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.vanilla.capturedManeuverKind
import org.starficz.combataitweaks.sim.vanilla.cornerCheese
import org.starficz.combataitweaks.sim.vanilla.pickManeuver
import org.starficz.combataitweaks.sim.vanilla.resumeManeuver
import org.starficz.combataitweaks.sim.vanilla.sampleStats
import org.starficz.combataitweaks.sim.vanilla.demEntry
import org.starficz.combataitweaks.sim.vanilla.vsOf
import org.starficz.combataitweaks.sim.weapons.MissileSim
import org.starficz.combataitweaks.sim.vanilla.simManeuverKind
import org.starficz.combataitweaks.sim.vanilla.stalledBackOff
import org.starficz.combataitweaks.sim.vanilla.resumeAvoidance

internal fun motionResumeTests() {
    maneuverResumeTests()
    flagLeftTests()
    cornerBackOffTests()
    strafeResumeTests()
    stallWarmupTests()
    cornerSeedTests()
    statsResumeTests()
    demEntryTests()
    captureRound3Tests()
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
                 flagLeft: FloatArray = FloatArray(0), strafe: StrafeState? = null, stats: StatHistoryState? = null) = VanillaInfo(
    personality = "steady", recklessMode = false,
    weapons = listOf(WeaponInfo(0, WeaponSize.MEDIUM, WeaponKind.BALLISTIC, false, 0f, 120f, 700f, 50f, true, false, false, false, 100f)),
    threatRange = 700f, projectileSpeed = 800f, automated = false, flags = flags, flagLeft = flagLeft, strength = 10f,
    deployedFor = 300f, maneuver = maneuver, maneuverElapsed = elapsed, maneuverDuration = duration, strafe = strafe, stats = stats)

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

/** [n] captured statistics samples of 1 s: never backing off, the nearest enemy [edge] away, [taken] damage each. */
private fun stats(n: Int, edge: Float = 1150f, taken: Float = 0f, nextIn: Float = 0.4f, pending: Float = 0f) = StatHistoryState(
    dur = FloatArray(n) { 1f }, backing = FloatArray(n), nearest = FloatArray(n) { edge }, flux = FloatArray(n),
    hard = FloatArray(n), taken = FloatArray(n) { taken }, dealt = FloatArray(n), nextIn = nextIn, takenPending = pending)

private fun statsResumeTests() {
    // the captured statistics (VanillaInfo.stats, I.java:33-83, RC7) resume the histories: real samples, no prefill,
    // the next sample when vanilla's tracker takes it, with the pending damage in it
    val sim = duel(info(stats = stats(12, taken = 40f, pending = 30f)), fx = 1300f)
    val a = sim.agents.first { it.id == "D" }
    with(sim) { sampleStats(a, 0f) }
    check(a.backingHist.size == 12 && a.takenHist.size == 12, "stats resume: the 12 captured samples, no prefill") { "${a.backingHist.size}" }
    near(a.takenHist.mean(5f), 40f, 1e-3f, "stats resume: the captured taken series")
    near(a.nextStat, 0.4f, 1e-4f, "stats resume: the next sample at the tracker's time left")
    with(sim) { sampleStats(a, 0.4f) }
    check(a.takenHist.size == 13, "stats resume: one sample at 0.4 s")
    // the newest sample holds the damage pending at the capture (nothing landed since): 30 over its 1 s
    near(a.takenHist.mean(0.5f), 30f, 1e-3f, "stats resume: the pending damage goes into the next sample")
    // empty buffers (statistics not sampled yet): start empty
    val empty = duel(info(stats = stats(0)))
    val e = empty.agents.first { it.id == "D" }
    with(empty) { sampleStats(e, 0f) }
    check(e.backingHist.size == 0, "stats resume: empty captured buffers, no prefill")
    // the stall check (N.java:100, RC7) waits for a full nearest-enemy series (20 samples), then needs no warmup
    val full = duel(info(stats = stats(20)), fx = 1300f)
    val f = full.agents.first { it.id == "D" }
    with(full) { sampleStats(f, 0f); stalledBackOff(f, 1f) }
    check(f.backOffFlagUntil >= 2f - 1e-4f, "stats resume: a full flat series stalls at once") { "until ${f.backOffFlagUntil}" }
    val part = duel(info(stats = stats(12)), fx = 1300f)
    val p = part.agents.first { it.id == "D" }
    with(part) { sampleStats(p, 0f); stalledBackOff(p, 1f) }
    check(p.backOffFlagUntil < 1f, "stats resume: 12 samples, no stall") { "until ${p.backOffFlagUntil}" }
    // a ship venting at the capture keeps SAFE_VENT (the strafe's safe-vent hold) for its captured time left
    val sv = duel(info(flags = listOf("SAFE_VENT", "HARASS_MOVE_IN"), flagLeft = floatArrayOf(3f, 2f)))
    val v = sv.agents.first { it.id == "D" }
    near(v.safeVentUntil, 3f, 1e-4f, "flag left: SAFE_VENT's captured time left")
    near(v.harassMoveInUntil, 2f, 1e-4f, "flag left: HARASS_MOVE_IN's captured time left")
}

private fun demEntryTests() {
    // a hostile DEM's drone in the threat evaluator (DEMScript.java:262-289, _c57.java:462-464, 600-830, RC7)
    fun weight(state: DemState, dx: Float, facing: Float = 180f): Float {
        val sim = duel(info())
        val a = sim.agents.first { it.id == "D" }
        val v = MissileSim.DemView().apply {
            x = dx; y = 0f; this.facing = facing; owner = 0; this.state = state
            laserRange = 0f; payloadRange = 700f; payloadDamage = 500f; payloadIsBeam = true
        }
        return with(sim) { val vs = vsOf(a); vs.demW = 0f; demEntry(a, vs, v); vs.demW }
    }
    near(weight(DemState.FIRE, 500f), 2f, 1e-4f, "dem entry: its payload firing at the ship weighs its medium mount")
    near(weight(DemState.SIGNAL, 500f), 0.5f, 1e-4f, "dem entry: the payload not firing yet x 0.25 (the laser out of reach)")
    near(weight(DemState.FIRE, 500f, facing = 90f), 0.25f, 1e-4f, "dem entry: firing off the ship x 0.5, then as not firing")
    near(weight(DemState.FIRE, 1200f), 0f, 1e-4f, "dem entry: beyond its reach (700 + 150 + radii)")
    near(weight(DemState.SIGNAL, 100f), 1.5f, 1e-4f, "dem entry: within 150 the targeting laser fires (1) besides the payload (0.5)")
}

// ---------------------------------------------------------------------------------------------- capture15 (round 17)

private fun captureRound3Tests() {
    // the strafe resumes its captured orbit side, flip latch and offensive coin (StrafeTargetManeuverV2.java:151-152,
    // 352-361, RC7) instead of rolling them at construction
    fun resumed(st: StrafeState): VanillaSim.Agent {
        val sim = duel(info("StrafeTargetManeuverV2", 1f, 2.5f, strafe = st), mr = 600f)
        val d = sim.agents.first { it.id == "D" }
        with(sim) { pickManeuver(d, 0f); resumeManeuver(d) }
        return d
    }
    val base = strafeState("F", 1f)
    fun st(side: Float, flipped: Boolean, coin: Int) = StrafeState(base.targetId, base.side, base.escapeHeading, pickFlag = false,
        blockedBehind = false, armorCoin = false, shieldCovers = true, orbitSide = side, orbitFlipped = flipped, offenseCoin = coin)
    val r1 = resumed(st(-1f, true, 1))
    check(r1.orbitSide == -1 && r1.orbitFlipped && r1.offenseCoin, "strafe seed: captured orbit side -1, latched, coin true")
    val r2 = resumed(st(1f, false, 0))
    check(r2.orbitSide == 1 && !r2.orbitFlipped && !r2.offenseCoin, "strafe seed: captured orbit side +1, unlatched, coin false")

    // collision avoidance resumes until its last sticky flag's age passes the window (CollisionAnalysisModule.java:516-534)
    fun avoidUntil(c: CollisionAvoidState?, avc: Boolean): Float {
        val inf = VanillaInfo(personality = "steady", recklessMode = false, weapons = emptyList(), threatRange = 700f,
            projectileSpeed = 800f, automated = false, flags = emptyList(), avoidingCollision = avc, collision = c)
        val sim = duel(inf)
        val d = sim.agents.first { it.id == "D" }
        with(sim) { resumeAvoidance(d) }
        return d.avoidUntil
    }
    near(avoidUntil(CollisionAvoidState(0.4f, course = true, courseAge = 0.1f, body = false, bodyAge = 9f, missile = true,
        missileAge = 0.3f), true), 0.3f, 1e-5f, "avoid resume: the freshest flag holds window - age")
    check(avoidUntil(CollisionAvoidState(0.4f, false, 9f, false, 9f, missile = false, missileAge = 9f), false) < 0f,
        "avoid resume: no flag set, not avoiding")
    near(avoidUntil(null, true), DT, 1e-6f, "avoid resume: older snapshot avoiding: one check")

    // a DEM drone weapon weighs its mount (S1 M2 L4) + 4 x (hull size - 1) with STRIKE / DANGEROUS (_c57.java:608-630)
    val sim = duel(info())
    val a = sim.agents.first { it.id == "D" }
    val v = MissileSim.DemView().apply {
        x = 500f; y = 0f; facing = 180f; owner = 0; state = DemState.FIRE
        laserRange = 0f; payloadRange = 700f; payloadDamage = 500f; payloadIsBeam = true; payloadSize = 3; payloadStrike = true
    }
    near(with(sim) { val vs = vsOf(a); vs.demW = 0f; demEntry(a, vs, v); vs.demW }, 4f + 4f * 2f, 1e-4f,
        "dem entry: a large DANGEROUS payload at a destroyer weighs 4 + 8")
    near(demMountWeightOf(1), 1f, 0f, "dem entry: a small mount weighs 1")
}

private fun demMountWeightOf(m: Int) = org.starficz.combataitweaks.sim.vanilla.demMountWeight(m)
