package org.starficz.combataitweaks.sim

// Unit tests for CAT-owned directional mobility control (plan/CatMobility.kt, config/SystemTuning.kt,
// sim/vanilla/SystemsAI.kt): API/hint-driven rules, 1-charge retreat reserve, shieldless vs shielded Burn Drive
// behavior, immediate toggle-off on Burn Drive, modded ranges/hints, and end-to-end VanillaSim runs.

import org.starficz.combataitweaks.config.SystemTuning
import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.plan.CatMobility
import org.starficz.combataitweaks.plan.CatMobilityAction
import org.starficz.combataitweaks.plan.CatMobilityInput
import org.starficz.combataitweaks.plan.CatMobilityKind
import org.starficz.combataitweaks.plan.CatPolicy
import org.starficz.combataitweaks.plan.SteerMode
import org.starficz.combataitweaks.plan.SteerView
import org.starficz.combataitweaks.sim.model.*

private fun defShip(
    id: String, owner: Int, hull: HullClass = HullClass.FRIGATE, shieldOn: Boolean = true,
    hullHp: Float = 2000f, maxFlux: Float = 4000f, flux: Float = 0f,
) = SimDefense(
    shipId = id, hullClass = hull, isDrone = false, collisionRadius = 50f, hitRadius = 50f, timeMult = 1f,
    shield = if (shieldOn) ShieldKind.OMNI else ShieldKind.NONE, shieldArc = 360f, shieldOffset = 0f, shieldOn = shieldOn,
    shieldActiveArc = if (shieldOn) 360f else 0f, unfoldTime = 0.5f, upkeep = 0f, fluxPerDamage = 1f,
    shieldDamageTakenMult = 1f, shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
    flux = flux, hardFlux = 0f, maxFlux = maxFlux, dissipation = 100f, hardFluxDissipationFraction = 0f,
    ventRate = 500f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
    kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
    armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = hullHp, maxHull = hullHp,
    modules = emptyList(), owner = owner, system = null,
)

private fun twoShipView(
    px: Float = 0f, py: Float = 0f, pvx: Float = 0f, pvy: Float = 0f, pWeight: Float = 2f,
    ex: Float = 2000f, ey: Float = 0f, eReach: Float = 700f, eWeight: Float = 4f, eHull: Float = 1f,
): SteerView {
    val v = SteerView(16)
    v.add(px, py, pvx, pvy, 50f, 0, target = 1)
    v.facing[0] = 0f
    v.field(0, 700f, pWeight, 200f, cover = true, hullLevel = 1f, explosion = 0f)
    v.add(ex, ey, 0f, 0f, 80f, 1, target = 0)
    v.facing[1] = 180f
    v.field(1, eReach, eWeight, 200f, cover = true, hullLevel = eHull, explosion = 200f)
    return v
}

private fun baseInput(kind: CatMobilityKind) = CatMobilityInput().apply {
    this.kind = kind
    mode = SteerMode.ADVANCE
    range = 700f
    desVx = 150f
    desVy = 0f
    facing = 0f
    angVel = 0f
    curMaxSpeed = 150f
    maxTurnRate = 40f
    flux = 0.1f
    maxFlux = 4000f
    hasShield = true
    shieldUp = true
    down = false
    threatened = false
    targetDown = false
    on = false
    ready = true
    charges = Int.MAX_VALUE
    maxCharges = Int.MAX_VALUE
    fluxPerUse = 0f
    fluxPerSecond = 0f
    inTime = 0.5f
    activeDur = 0.5f
    outTime = 0.5f
    dashSpeed = 300f
    burstDist = 400f
    turnAllowed = true
    noShield = false
}

internal fun catMobilityTests() {
    try {
        Tuning.reset()
        testTuningRegistration()
        Tuning.set("catMobility", 1f)
        testJets()
        testMicroburn()
        testBurnDrive()
        testDisplacer()
        testVanillaSimIntegration()
    } finally {
        Tuning.reset()
    }
}

private fun testTuningRegistration() {
    check("catMobility" in Tuning.names, "sys-mob: SystemTuning knobs registered in Tuning.names")
    check(Tuning.knobs.any { it.key == "catMobility" && it.group == Tuning.Group.SYSTEMS },
        "sys-mob: catMobility belongs to Tuning.Group.SYSTEMS")
    check(SystemTuning.catMobility == 2f, "sys-mob: catMobility defaults to 2")
    Tuning.set("catMobility", 0f)
    check(SystemTuning.catMobility == 0f, "sys-mob: Tuning.set updates SystemTuning")
    Tuning.set("catMobility", 1f)
    check(SystemTuning.catMobility == 1f, "sys-mob: Tuning.set updates SystemTuning to reactive")
    Tuning.reset()
    check(SystemTuning.catMobility == 2f, "sys-mob: Tuning.reset restores SystemTuning")
}

private fun testJets() {
    val v = twoShipView(ex = 1200f)
    val inp = baseInput(CatMobilityKind.JETS)
    check(CatMobility.decide(v, 0, 1, inp) == CatMobilityAction.USE,
        "sys-mob jets: zero-flux jets fire while maneuvering at speed")

    // Modded flux-costly jets obey flux guard and maneuver delta threshold
    inp.fluxPerUse = 1000f; inp.flux = 0.6f // 0.6 + 1000/4000 = 0.85 > 0.75
    check(CatMobility.decide(v, 0, 1, inp) == CatMobilityAction.HOLD,
        "sys-mob jets: flux-costly jets hold above max flux limit")
    inp.flux = 0.1f; inp.desVx = 90f; v.vx[0] = 90f; v.x[1] = 750f // in range, facing aligned, small dv
    check(CatMobility.decide(v, 0, 1, inp) == CatMobilityAction.HOLD,
        "sys-mob jets: flux-costly jets save flux when already settled in range")
    inp.mode = SteerMode.RETREAT; inp.desVx = -120f
    check(CatMobility.decide(v, 0, 1, inp) == CatMobilityAction.USE,
        "sys-mob jets: flux-costly jets fire on active retreat")
}

private fun testMicroburn() {
    val v = twoShipView(ex = 2000f)
    val inp = baseInput(CatMobilityKind.MICROBURN).apply { charges = 2; maxCharges = 2; burstDist = 400f }
    check(CatMobility.decide(v, 0, 1, inp) == CatMobilityAction.USE,
        "sys-mob microburn: fires on aligned long gap close with 2 charges")

    // Misaligned sideways flank -> must NOT fire forward burst into wrong vector
    inp.desVx = 0f; inp.desVy = 150f
    check(CatMobility.decide(v, 0, 1, inp) == CatMobilityAction.HOLD,
        "sys-mob microburn: holds when desired steer vector diverges past alignment cone")

    // 1-charge retreat reserve: on advance mid-range flanking with 1 charge left, keep reserve
    inp.desVx = 150f; inp.desVy = 0f; v.x[1] = 1050f; inp.charges = 1; inp.flux = 0.45f
    check(CatMobility.decide(v, 0, 1, inp) == CatMobilityAction.HOLD,
        "sys-mob microburn: reserves last charge for retreat during advance")

    // On retreat inside enemy reach (x=650 < reach+closing+r=950), spend that reserved last charge to escape
    inp.mode = SteerMode.RETREAT; inp.facing = 180f; inp.desVx = -150f; inp.charges = 1; v.x[1] = 650f
    check(CatMobility.decide(v, 0, 1, inp) == CatMobilityAction.USE,
        "sys-mob microburn: spends reserved last charge to escape enemy danger on retreat")

    // Obstacle in swept corridor vetoes burst
    inp.mode = SteerMode.ADVANCE; inp.facing = 0f; inp.desVx = 150f; inp.charges = 2; v.x[1] = 2000f
    v.add(220f, 0f, 0f, 0f, 50f, SteerView.OBSTACLE)
    check(CatMobility.decide(v, 0, 1, inp) == CatMobilityAction.HOLD,
        "sys-mob microburn: vetoes corridor blocked by wreck or asteroid")

    // Dying enemy about to explode vetoes dash into explosion radius
    v.clear()
    val vBoom = twoShipView(ex = 2500f)
    vBoom.add(350f, 120f, 0f, 0f, 60f, 1)
    vBoom.field(2, 700f, 4f, 100f, cover = false, hullLevel = 0.2f, explosion = 220f)
    check(CatMobility.decide(vBoom, 0, 1, inp) == CatMobilityAction.HOLD,
        "sys-mob microburn: vetoes dash through dying ship explosion zone")
}

private fun testBurnDrive() {
    val v = twoShipView(ex = 2200f)
    val inp = baseInput(CatMobilityKind.BURN).apply {
        inTime = 2f; activeDur = 5f; outTime = 1f; dashSpeed = 260f; burstDist = 0f
        turnAllowed = false; noShield = true
    }
    check(CatMobility.decide(v, 0, 1, inp) == CatMobilityAction.USE,
        "sys-mob burn: starts long advance burn when clear and unthreatened")

    // Shielded noShield ship under threat won't start Burn Drive; shieldless ship burns through minor fire!
    inp.threatened = true; inp.hasShield = true
    check(CatMobility.decide(v, 0, 1, inp) == CatMobilityAction.HOLD,
        "sys-mob burn: shielded noShield ship holds Burn Drive under active fire")
    inp.hasShield = false
    check(CatMobility.decide(v, 0, 1, inp) == CatMobilityAction.USE,
        "sys-mob burn: shieldless noShield ship burns through minor fire")

    // Immediate early stop on retreat flip (no 3s vanilla wait)
    inp.hasShield = true; inp.threatened = false; inp.on = true; inp.mode = SteerMode.RETREAT
    inp.desVx = -200f; inp.desVy = 0f; v.vx[0] = 260f
    check(CatMobility.decide(v, 0, 1, inp) == CatMobilityAction.USE,
        "sys-mob burn: toggles off immediately when CAT flips to retreat while facing enemy")

    // Early stop when reaching firing range + braking margin
    inp.mode = SteerMode.ADVANCE; inp.desVx = 260f; v.x[1] = 800f // 700 + 0.5*1*260 = 830
    check(CatMobility.decide(v, 0, 1, inp) == CatMobilityAction.USE,
        "sys-mob burn: toggles off at braking distance instead of overshooting target")

    // Retreat burn when facing away reduces danger
    inp.on = false; inp.mode = SteerMode.RETREAT; inp.facing = 180f; inp.desVx = -150f; v.vx[0] = 0f; v.x[1] = 650f
    check(CatMobility.decide(v, 0, 1, inp) == CatMobilityAction.USE,
        "sys-mob burn: starts retreat burn when facing away into safer space")
}

private fun testDisplacer() {
    // 3-charge skimmer: charges 3 and 2 advance/flank freely; charge 1 reserved for retreat/dodge
    val v = twoShipView(ex = 1600f)
    val inp = baseInput(CatMobilityKind.DISPLACER).apply {
        charges = 3; maxCharges = 3; burstDist = 300f; noShield = true
    }
    check(CatMobility.decide(v, 0, 1, inp) == CatMobilityAction.USE,
        "sys-mob displacer: 3-charge skimmer hops aggressively at full charges")
    inp.charges = 2
    check(CatMobility.decide(v, 0, 1, inp) == CatMobilityAction.USE,
        "sys-mob displacer: still hops with 2 charges left")
    inp.charges = 1; v.x[1] = 900f
    check(CatMobility.decide(v, 0, 1, inp) == CatMobilityAction.HOLD,
        "sys-mob displacer: reserves 1st charge for retreat/emergency on normal advance")

    // Emergency defensive dodge spends reserved last charge when strafing laterally (no danger increase) and shield down
    v.vy[0] = 150f
    inp.threatened = true; inp.shieldUp = false
    check(CatMobility.decide(v, 0, 1, inp) == CatMobilityAction.USE,
        "sys-mob displacer: emergency dodge spends reserved charge when shield is down under threat")
    v.vy[0] = 0f

    // Retreat escape spends last charge when moving along retreat vector
    inp.threatened = false; inp.shieldUp = true; inp.mode = SteerMode.RETREAT
    inp.facing = 180f; inp.desVx = -150f; v.vx[0] = -140f; v.x[1] = 650f
    check(CatMobility.decide(v, 0, 1, inp) == CatMobilityAction.USE,
        "sys-mob displacer: retreat hop spends last charge along aligned retreat velocity")

    // Destination check respects ally line of fire and modded jump range (500 su from SystemInfo.range)
    val vAlly = twoShipView(ex = 2000f)
    vAlly.add(400f, -350f, 0f, 0f, 50f, 0)
    vAlly.facing[2] = 75f // pointing right across (500, 0) within 15 deg and 500 su
    val modInp = baseInput(CatMobilityKind.DISPLACER).apply {
        charges = 3; maxCharges = 3; burstDist = 500f; noShield = true
    }
    check(CatMobility.decide(vAlly, 0, 1, modInp) == CatMobilityAction.HOLD,
        "sys-mob displacer: respects modded hop range and ally line-of-fire veto")
}

private fun testVanillaSimIntegration() {
    // 1) Burn Drive active at snapshot stops quickly when CAT policy orders retreat at t=0
    val burnOn = SystemInfo(0f, 5f, 11f, 0f, 200f, activeLeft = 4f, id = "burndrive", aiType = "BURN_DRIVE_TOGGLE",
        inTime = 2f, activeDur = 5f, outTime = 1f, cooldownDur = 10f, toggle = true, state = 2, stateLeft = 4f,
        restrict = SysFlags.NO_TURN or SysFlags.NO_SHIELD or SysFlags.ALWAYS_ACCEL or SysFlags.NO_STRAFE or SysFlags.NO_ACCEL,
        script = "com.fs.starfarer.api.impl.combat.BurnDriveStats")
    val burnShips = listOf(
        ship("P", 0, x = 0f, y = 0f, vx = 260f, facing = 0f, hull = HullClass.DESTROYER, maxSpeed = 60f, system = burnOn, gunReach = 700f),
        ship("E", 1, x = 900f, y = 0f, facing = 180f, hull = HullClass.CRUISER, maxSpeed = 0f),
    )
    val burnDefs = mapOf("P" to defShip("P", 0, HullClass.DESTROYER),
        "E" to defShip("E", 1, HullClass.CRUISER, hullHp = 20000f))
    val burnSnap = Snapshot(0f, burnShips, SimParams(20), emptyMap(), emptyMap(),
        DamageInputs(emptyList(), emptyList(), emptyList(), burnDefs), setOf("P"))

    Tuning.set("catMobility", 1f)
    val rCatBurn = VanillaSim(burnSnap, VanillaSimParams(), catPolicy = CatPolicy(retreatAt = mapOf("P" to 0f))).run()["P"]!!
    val xAt1sCat = rCatBurn.timeline.x.last()
    Tuning.set("catMobility", 0f)
    val rVanBurn = VanillaSim(burnSnap, VanillaSimParams(), catPolicy = CatPolicy(retreatAt = mapOf("P" to 0f))).run()["P"]!!
    val xAt1sVan = rVanBurn.timeline.x.last()
    Tuning.set("catMobility", 1f)
    check(xAt1sCat < xAt1sVan - 40f,
        "sys-mob sim: Burn Drive aborts early on retreat instead of plowing forward ($xAt1sCat vs $xAt1sVan)")

    // 2) Microburn fires on aligned chase, holds on sideways maneuver
    val mb = SystemInfo(0f, 1f, 0.5f, 450f, 0f, id = "microburn", aiType = "BURN_DRIVE",
        inTime = 0.5f, activeDur = 0.5f, outTime = 0.5f, charges = 2, maxCharges = 2, regen = 0.1f,
        script = "com.fs.starfarer.api.impl.combat.MicroBurnStats")
    val chaseShips = listOf(
        ship("P", 0, x = 0f, y = 0f, vx = 150f, facing = 0f, hull = HullClass.CRUISER, maxSpeed = 150f, system = mb, gunReach = 700f),
        ship("E", 1, x = 2200f, y = 0f, facing = 180f, hull = HullClass.CRUISER, maxSpeed = 0f),
    )
    val chaseDefs = mapOf("P" to defShip("P", 0, HullClass.CRUISER),
        "E" to defShip("E", 1, HullClass.CRUISER, hullHp = 20000f))
    val chaseSnap = Snapshot(0f, chaseShips, SimParams(40), emptyMap(), emptyMap(),
        DamageInputs(emptyList(), emptyList(), emptyList(), chaseDefs), setOf("P"))
    val rChase = VanillaSim(chaseSnap, VanillaSimParams(), catPolicy = CatPolicy()).run()["P"]!!
    check(rChase.sysStarts.isNotEmpty(), "sys-mob sim: aligned Microburn fires to close long gap") { "${rChase.sysStarts}" }

    val sideShips = listOf(
        ship("P", 0, x = 0f, y = 0f, vx = 0f, vy = 150f, facing = 0f, hull = HullClass.CRUISER, maxSpeed = 150f, system = mb, gunReach = 700f),
        ship("E", 1, x = 750f, y = 0f, facing = 180f, hull = HullClass.CRUISER, maxSpeed = 0f),
    )
    val sideSnap = Snapshot(0f, sideShips, SimParams(20), emptyMap(), emptyMap(),
        DamageInputs(emptyList(), emptyList(), emptyList(), chaseDefs), setOf("P"))
    val rSide = VanillaSim(sideSnap, VanillaSimParams(), catPolicy = CatPolicy()).run()["P"]!!
    check(rSide.sysStarts.isEmpty(), "sys-mob sim: misaligned Microburn holds while orbiting sideways") { "${rSide.sysStarts}" }

    // 3) Displacer retreat hop executes along retreat velocity
    val disp = SystemInfo(0f, 0.25f, 0.25f, 300f, 0f, id = "displacer", aiType = "PHASE_DISPLACER",
        inTime = 0.25f, outTime = 0.25f, charges = 3, maxCharges = 3, regen = 0.1f, range = 300f,
        restrict = 0)
    val dispShips = listOf(
        ship("P", 0, x = 0f, y = 0f, vx = -140f, facing = 180f, hull = HullClass.DESTROYER, maxSpeed = 150f, system = disp, gunReach = 700f),
        ship("E", 1, x = 600f, y = 0f, facing = 180f, hull = HullClass.CRUISER, maxSpeed = 0f, gunReach = 900f),
    )
    val dispDefs = mapOf("P" to defShip("P", 0, HullClass.DESTROYER),
        "E" to defShip("E", 1, HullClass.CRUISER, hullHp = 20000f))
    val dispSnap = Snapshot(0f, dispShips, SimParams(20), emptyMap(), emptyMap(),
        DamageInputs(emptyList(), emptyList(), emptyList(), dispDefs), setOf("P"))
    val rDisp = VanillaSim(dispSnap, VanillaSimParams(), catPolicy = CatPolicy(retreatAt = mapOf("P" to 0f))).run()["P"]!!
    check(rDisp.sysStarts.isNotEmpty() && rDisp.timeline.x[19] < -350f,
        "sys-mob sim: Phase Displacer hops away on aligned retreat (${rDisp.sysStarts}, x=${rDisp.timeline.x[19]})")
}
