package org.starficz.combataitweaks.sim

// Unit tests for the captured attack-module state (SimShooter.attackPlan -> Attack.kt atkResume): the plan round-trips
// through the snapshot codec (absent in older snapshots: null), and the sim takes it up on the module's first step: a
// WAIT holds the next selection until it ends, a FIRE plan keeps its aim clock, an unknown target starts fresh.

import org.starficz.combataitweaks.sim.model.*

private fun torpedo(group: Int = 1) = SimWeapon(
    mountX = 0f, mountY = 0f, slotAngle = 0f, arc = 30f, turnRate = 0f, angle = 0f, range = 1500f, mode = FireMode.GUIDED_MISSILE,
    damage = 1000f, emp = 0f, kind = DamageKind.HIGH_EXPLOSIVE, softFlux = false, chargeUp = 0f, burstSize = 1, burstDelay = 0f,
    burstDuration = 0f, cooldown = 10f, fluxCost = 0f, phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0,
    disabledFor = 0f, ammo = 10, maxAmmo = 10, ammoPerSecond = 0f, reloadSize = 0f, speed = 300f, spread = 0f,
    conservative = false, noAim = true, sustainedDps = 100f, group = group, weaponId = "torp", size = 2, hardpoint = true,
    aimHint = 1,
    missile = MissileInfo(maxSpeed = 300f, acceleration = 600f, maxTurnRate = 90f, turnAcceleration = 180f, launchSpeed = 50f,
        maxFlightTime = 8f, flameoutTime = 1f, fadeTime = 0.5f, armingTime = 0f, noCollisionWhileFading = false,
        reduceDamageWhileFading = true, aiType = "MISSILE"),
)

private fun planDefense(id: String, owner: Int, hull: HullClass) = SimDefense(
    shipId = id, hullClass = hull, isDrone = false, collisionRadius = 100f, hitRadius = 100f, timeMult = 1f,
    shield = ShieldKind.OMNI, shieldArc = 360f, shieldOffset = 0f, shieldOn = true, shieldActiveArc = 360f,
    unfoldTime = 0.5f, upkeep = 0f, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
    shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
    flux = 0f, hardFlux = 0f, maxFlux = 10000f, dissipation = 300f, hardFluxDissipationFraction = 0f,
    ventRate = 500f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
    kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
    armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = 8000f, maxHull = 8000f,
    modules = emptyList(), owner = owner, system = null,
)

private fun planSnap(plan: AttackPlan?): Snapshot {
    val s = ship("S", owner = 0, x = 0f, hull = HullClass.CRUISER, radius = 100f, maxSpeed = 0.01f, accel = 0.01f, decel = 0.01f,
        reach = 1500f, engagement = 1500f)
    val t = ship("T", owner = 1, x = 900f, facing = 180f, hull = HullClass.CRUISER, radius = 100f, maxSpeed = 0.01f,
        accel = 0.01f, decel = 0.01f, reach = 100f, engagement = 100f)
    val shooter = SimShooter("S", 0, 0f, 0f, 10000f, 300f, 1f, 0f, FloatArray(6) { 1f }, listOf(torpedo(), torpedo()),
        attackPlan = plan)
    fun vi() = VanillaInfo(personality = "steady", recklessMode = false, weapons = emptyList(), threatRange = 1500f,
        projectileSpeed = 300f, automated = false, flags = emptyList())
    return Snapshot(
        time = 100f, ships = listOf(s, t), params = SimParams(80), targetingRadius = emptyMap(), ownTargetRadius = emptyMap(),
        inputs = DamageInputs(listOf(shooter), emptyList(), emptyList(),
            mapOf("S" to planDefense("S", 0, HullClass.CRUISER), "T" to planDefense("T", 1, HullClass.CRUISER)), DamageRules()),
        cat = emptySet(), vanilla = mapOf("S" to vi(), "T" to vi()),
    )
}

/** Seconds into the run of the shooter's first launch (NaN: none). */
private fun firstLaunch(plan: AttackPlan?): Float {
    val fired = VanillaSim(planSnap(plan)).run()["S"]?.fired ?: return Float.NaN
    val i = fired.indexOfFirst { it > 0f }
    return if (i < 0) Float.NaN else (i + 1) * DT
}

internal fun attackPlanTests() {
    // the codec: every field round-trips; an older snapshot (no key) decodes to no plan
    val plan = AttackPlan(AttackPlan.FIRE, 1.25f, 3.5f, group = 1, targetId = "T", duration = 37.5f, elapsed = 1.2f,
        ammoAtStart = 30f, maxShots = 5f, aimTime = 0.5f, aimClock = 0.5f, speed = 187.5f, minRange = 1950f, burst = 0.1f,
        altIndex = 1, strike = true, allDoNotAim = true, friendlyFire = false, usesFlux = true, onTarget = 2f, offTarget = 0.3f,
        onTargetId = "T", pullTimer = 0.15f)
    val snap = planSnap(plan)
    val back = Snapshot.decode(snap.encode()).inputs.shooters[0].attackPlan
    check(back != null && back.state == AttackPlan.FIRE && back.timer == 1.25f && back.limit == 3.5f && back.group == 1 &&
        back.targetId == "T" && back.duration == 37.5f && back.elapsed == 1.2f && back.ammoAtStart == 30f && back.maxShots == 5f &&
        back.aimTime == 0.5f && back.aimClock == 0.5f && back.speed == 187.5f && back.minRange == 1950f && back.burst == 0.1f &&
        back.altIndex == 1 && back.strike && back.allDoNotAim && !back.friendlyFire && back.usesFlux && back.onTarget == 2f &&
        back.offTarget == 0.3f && back.onTargetId == "T" && back.pullTimer == 0.15f, "attack plan: every field round-trips")
    val unlimited = Snapshot.decode(planSnap(AttackPlan(AttackPlan.SELECT, 0f, 2f)).encode()).inputs.shooters[0].attackPlan
    check(unlimited != null && unlimited.maxShots == Float.MAX_VALUE && unlimited.duration == 0f && unlimited.targetId == null,
        "attack plan: no plan (SELECT) round-trips with an unlimited shot budget and no target")
    val legacy = Snapshot.decode(snap.encode().replace(Regex(""","attackPlan":\{[^}]*\}"""), "")).inputs.shooters[0]
    check(legacy.attackPlan == null, "attack plan: older snapshots (no key) carry no plan")

    // the sim: fresh, the module selects at once and launches within the first second
    val fresh = firstLaunch(null)
    check(!fresh.isNaN() && fresh <= 0.5f, "attack plan: uncaptured, the first volley comes at once") { "$fresh" }
    check(firstLaunch(AttackPlan(AttackPlan.SELECT, 0f, 2f)) == fresh, "attack plan: SELECT selects at once, as uncaptured")
    // WAIT with 1.5 s of its limit left: no selection, so no launch, before it ends
    val waited = firstLaunch(AttackPlan(AttackPlan.WAIT, 0.5f, 2f))
    check(!waited.isNaN() && waited >= 1.5f && waited <= 2.5f, "attack plan: a WAIT holds the next selection until it ends") { "$waited" }
    // FIRE at T with 2 s of aim time to go: the volley waits for the aim clock (a fresh plan of this group aims 0 s)
    val firePlan = AttackPlan(AttackPlan.FIRE, 0f, 5f, group = 1, targetId = "T", duration = 0.01f, ammoAtStart = 20f,
        maxShots = 2f, aimTime = 2f, aimClock = 0f, speed = 300f, minRange = 1500f, strike = false, allDoNotAim = true)
    val aimed = firstLaunch(firePlan)
    check(!aimed.isNaN() && aimed >= 2f && aimed <= 2.5f, "attack plan: a FIRE plan resumes with its aim clock") { "$aimed" }
    // ... and a captured aim clock that's done fires at once
    val done = firstLaunch(AttackPlan(AttackPlan.FIRE, 0f, 5f, group = 1, targetId = "T", duration = 0.01f, ammoAtStart = 20f,
        maxShots = 2f, aimTime = 2f, aimClock = 2f, speed = 300f, minRange = 1500f, allDoNotAim = true))
    check(!done.isNaN() && done <= 0.5f, "attack plan: a FIRE plan whose aim clock is done fires at once") { "$done" }
    // a plan whose target the sim doesn't have, or a group it doesn't have, starts fresh
    check(firstLaunch(AttackPlan(AttackPlan.FIRE, 0f, 5f, group = 1, targetId = "X", aimTime = 2f, maxShots = 2f)) == fresh,
        "attack plan: an unknown target starts fresh")
    check(firstLaunch(AttackPlan(AttackPlan.FIRE, 0f, 5f, group = 4, targetId = "T", aimTime = 2f, maxShots = 2f)) == fresh,
        "attack plan: an unknown group starts fresh")
}
