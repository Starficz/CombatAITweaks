package org.starficz.combataitweaks.sim

// Unit tests for the 2026-11-25 (round 4) capture additions: the flares in flight (DamageInputs.flares, InFlightFlare)
// with their seeding into the run's FlareField (seedFlares, pdFlares only), and the projectile spawn type on SimWeapon
// and PdWeapon with ShotTail preferring it over its weapon-id list. Each field round-trips through the snapshot codec,
// and an older snapshot (no key) decodes to the default that means "older".

import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.weapons.FlareKind
import org.starficz.combataitweaks.sim.weapons.PdWeapon
import org.starficz.combataitweaks.sim.weapons.ShotTail
import org.starficz.combataitweaks.sim.weapons.seedFlares

private fun stripKeys(json: String, vararg keys: String): String {
    var s = json
    for (k in keys) s = s.replace(Regex(""",?"$k":(null|true|false|"[^"]*"|\{[^}]*\}|\[[^\]]*\]|[-\dE.]+|NaN)"""), "")
    return s.replace("{,", "{")
}

private fun flare(x: Float = 100f, targetId: String? = "T", roll: Float = 0.3f, flight: Float = 1f, fizzle: Float = 0f,
                  jammer: Boolean = true) = InFlightFlare(
    x = x, y = 20f, vx = -50f, vy = 10f, owner = 0, specId = "flare_fighter", weaponId = "", hitpoints = 420f,
    maxHitpoints = 500f, radius = 5f, flightTime = flight, maxFlightTime = 6f, sinceFizzle = fizzle, flameout = 1f,
    maxSpeed = 200f, accel = 750f, sourceId = "F1", jammer = jammer, targetId = targetId, roll = roll)

private fun fDef(id: String, own: Int) = SimDefense(
    shipId = id, hullClass = HullClass.DESTROYER, isDrone = false, collisionRadius = 50f, hitRadius = 60f, timeMult = 1f,
    shield = ShieldKind.NONE, shieldArc = 0f, shieldOffset = 0f, shieldOn = false, shieldActiveArc = 0f,
    unfoldTime = 0f, upkeep = 0f, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
    shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
    flux = 0f, hardFlux = 0f, maxFlux = 5000f, dissipation = 200f, hardFluxDissipationFraction = 0f,
    ventRate = 500f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
    kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
    armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = 6000f, maxHull = 6000f,
    modules = emptyList(), owner = own, system = null,
)

internal fun captureFlareTests() {
    // the flare round-trips inside DamageInputs; an older snapshot has none
    val di = DamageInputs(emptyList(), emptyList(), emptyList(), emptyMap(), DamageRules(),
        flares = listOf(flare(), flare(x = -5f, targetId = null, roll = -1f, fizzle = 0.25f, jammer = false)))
    val dj = JsonW().also { SnapshotCodec.encDamageInputs(it, di) }.sb.toString()
    val bd = SnapshotCodec.decDamageInputs(JsonR(dj).parseObj())
    val f0 = bd.flares.getOrNull(0); val f1 = bd.flares.getOrNull(1)
    check(bd.flares.size == 2 && f0 != null && f0.x == 100f && f0.y == 20f && f0.vx == -50f && f0.vy == 10f && f0.owner == 0 &&
        f0.specId == "flare_fighter" && f0.hitpoints == 420f && f0.maxHitpoints == 500f && f0.radius == 5f &&
        f0.flightTime == 1f && f0.maxFlightTime == 6f && f0.sinceFizzle == 0f && f0.flameout == 1f && f0.maxSpeed == 200f &&
        f0.accel == 750f && f0.sourceId == "F1" && f0.jammer && f0.targetId == "T" && f0.roll == 0.3f,
        "capture flares: a jammer flare round-trips")
    check(f1 != null && f1.targetId == null && f1.roll == -1f && !f1.jammer && f1.sinceFizzle == 0.25f,
        "capture flares: a flare without a target round-trips")
    val od = SnapshotCodec.decDamageInputs(JsonR(dj.replace(Regex(""","flares":\[.*\]"""), "")).parseObj())
    check(od.flares.isEmpty(), "capture flares: an older snapshot decodes to no flares")
    val fj = JsonW().also { SnapshotCodec.encInFlightFlare(it, flare()) }.sb.toString()
    val of = SnapshotCodec.decInFlightFlare(JsonR(stripKeys(fj, "targetId", "roll")).parseObj())
    check(of.targetId == null && of.roll == -1f && of.jammer, "capture flares: a flare without its jammer state: no target, roll unread")

    // seeding a FlareField: out from t = 0, powered for the rest of its flight time, then its flameout
    val ff = org.starficz.combataitweaks.sim.weapons.FlareField()
    ff.seed(flare(flight = 2f), 3, 135f, 0.3f)
    check(ff.n == 1 && ff.live(0, DT) && ff.live(0, 5f) && !ff.live(0, 5.05f), "capture flares: a seeded flare is live from step 0 to its flameout's end")
    near(ff.tPow[0], 4f, 1e-5f, "capture flares: powered for its flight time left")
    check(ff.hp[0] == 420f && ff.vx[0] == -50f && ff.target[0] == 3 && ff.ring[0] == 135f && ff.side[0] == -1f && ff.jammer[0],
        "capture flares: hitpoints, velocity, target, ring and side as captured")
    ff.seed(flare(flight = 6.5f, fizzle = 0.5f), -1, 0f, 0.7f)
    check(ff.n == 2 && ff.tPow[1] == 0f && ff.live(1, 0.45f) && !ff.live(1, 0.55f) && ff.side[1] == 1f,
        "capture flares: a fizzling flare is unpowered and gone at the rest of its flameout")
    ff.seed(flare(fizzle = 1.2f), -1, 0f, 0.7f)
    check(ff.n == 2, "capture flares: a flare past its flameout is not seeded")
    check(FlareKind.ofSpec("flare_fighter") === FlareKind.FIGHTER && FlareKind.ofSpec("flare_seeker") === FlareKind.SEEKER &&
        FlareKind.ofSpec("x") === FlareKind.STANDARD, "capture flares: kinds by projectile spec id")

    // seeding a run: only with pdFlares on; a jammer's target becomes its agent and ring
    val ships = listOf(ship("F", owner = 0), ship("T", owner = 1, x = 300f, hull = HullClass.DESTROYER))
    val snap = Snapshot(
        time = 100f, ships = ships, params = SimParams(1), targetingRadius = emptyMap(), ownTargetRadius = emptyMap(),
        inputs = DamageInputs(emptyList(), emptyList(), emptyList(), ships.associate { it.id to fDef(it.id, it.owner) },
            DamageRules(), flares = listOf(flare(), flare(targetId = "gone", roll = -1f))),
        cat = emptySet(), vanilla = emptyMap(), mapHalfW = 9000f, mapHalfH = 9000f,
    )
    val sim = VanillaSim(snap)
    val before = Tuning.pdFlares
    try {
        Tuning.set("pdFlares", 0f)
        sim.seedFlares(snap.inputs.flares)
        check(sim.shotField.pd.flares.n == 0, "capture flares: pdFlares 0 seeds nothing")
        Tuning.set("pdFlares", 1f)
        sim.seedFlares(snap.inputs.flares)
        val fl = sim.shotField.pd.flares
        val t = sim.agents.first { it.id == "T" }
        check(fl.n == 2 && fl.target[0] == t.index && fl.ring[0] == 60f + FlareKind.RING_PAD && fl.side[0] == -1f,
            "capture flares: a jammer orbits its captured target's agent at its hit radius + 75")
        check(fl.target[1] == -1 && fl.ring[1] == 0f && (fl.side[1] == 1f || fl.side[1] == -1f),
            "capture flares: an unknown target: none, and a rolled side")
    } finally { Tuning.set("pdFlares", before) }

    // the spawn type on SimWeapon and PdWeapon, and ShotTail preferring it
    val w = SimWeapon(
        mountX = 0f, mountY = 0f, slotAngle = 0f, arc = 30f, turnRate = 90f, angle = 0f, range = 700f, mode = FireMode.PROJECTILE,
        damage = 100f, emp = 0f, kind = DamageKind.KINETIC, softFlux = false, chargeUp = 0f, burstSize = 1, burstDelay = 0f,
        burstDuration = 0f, cooldown = 1f, fluxCost = 0f, phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0,
        disabledFor = 0f, ammo = -1, maxAmmo = 0, ammoPerSecond = 0f, reloadSize = 0f, speed = 900f, spread = 0f,
        conservative = false, noAim = false, missile = null, sustainedDps = 100f, spawnType = "BALLISTIC_AS_BEAM",
    )
    val wj = JsonW().also { SnapshotCodec.encSimWeapon(it, w) }.sb.toString()
    check(SnapshotCodec.decSimWeapon(JsonR(wj).parseObj()).spawnType == "BALLISTIC_AS_BEAM", "capture spawn: the weapon's spawn type round-trips")
    check(SnapshotCodec.decSimWeapon(JsonR(stripKeys(wj, "spawnType")).parseObj()).spawnType == "", "capture spawn: an older weapon has none")
    val pd = PdWeapon(mountX = 0f, mountY = 0f, slotAngle = 0f, arc = 360f, turnRate = 90f, range = 600f, speed = 800f,
        spread = 5f, dps = 200f, inaccuracy = 1f, spawnType = "BALLISTIC")
    val pj = JsonW().also { SnapshotCodec.encPdWeapon(it, pd) }.sb.toString()
    check(SnapshotCodec.decPdWeapon(JsonR(pj).parseObj()).spawnType == "BALLISTIC", "capture spawn: the PD weapon's spawn type round-trips")
    check(SnapshotCodec.decPdWeapon(JsonR(stripKeys(pj, "spawnType")).parseObj()).spawnType == "", "capture spawn: an older PD weapon has none")
    near(ShotTail.of("flak", 800f, 30f, 3.5f, "BALLISTIC_AS_BEAM"), 30f, 1e-4f, "capture spawn: a captured ray type wins over the id list")
    near(ShotTail.of("vulcan", 800f, 20f, 10f, "BALLISTIC"), 80f, 1e-4f, "capture spawn: a captured ballistic type wins over the id list")
    near(ShotTail.of("vulcan", 800f, 30f, 3.5f, "PLASMA"), 80f, 1e-4f, "capture spawn: plasma collides as its bounds")
    near(ShotTail.of("vulcan", 800f, 30f, 3.5f, ""), 30f, 1e-4f, "capture spawn: unknown type falls back to the id list")
    near(ShotTail.of("vulcan", 800f, 30f, 3.5f, "MISSILE"), 30f, 1e-4f, "capture spawn: a non-projectile type falls back too")
}
