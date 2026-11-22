package org.starficz.combataitweaks.sim

// Unit tests for active search mobility system control (plan/SysSearch.kt, Search.kt verify integration,
// SystemsAI.kt order execution): verdicts, reserve charges & coupled packing, suicidal burn veto, retreat
// TURN_AND_BURN approval, active Burn Drive STOP, and Displacer single-shot execution.

import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.plan.Branch
import org.starficz.combataitweaks.plan.CatMobilityKind
import org.starficz.combataitweaks.plan.CatPolicy
import org.starficz.combataitweaks.plan.Search
import org.starficz.combataitweaks.plan.SysAction
import org.starficz.combataitweaks.plan.SysCand
import org.starficz.combataitweaks.plan.SysOrder
import org.starficz.combataitweaks.plan.SysSearch
import org.starficz.combataitweaks.plan.SysVerdict
import org.starficz.combataitweaks.sim.model.*

private fun sysDefense(
    id: String, owner: Int, hull: HullClass = HullClass.CRUISER, shieldOn: Boolean = true,
    hullHp: Float = 4000f, maxFlux: Float = 8000f, flux: Float = 0f, hardFlux: Float = 0f,
    dissipation: Float = 400f, shield: ShieldKind = ShieldKind.FRONT,
) = SimDefense(
    shipId = id, hullClass = hull, isDrone = false, collisionRadius = 70f, hitRadius = 70f, timeMult = 1f,
    shield = if (shieldOn) shield else ShieldKind.NONE, shieldArc = if (shield == ShieldKind.OMNI) 360f else 180f,
    shieldOffset = 0f, shieldOn = shieldOn, shieldActiveArc = if (shieldOn) 180f else 0f, unfoldTime = 0.5f, upkeep = 0f,
    fluxPerDamage = 1f, shieldDamageTakenMult = 1f, shieldKindMult = FloatArray(5) { 1f },
    shieldDeliveryMult = FloatArray(3) { 1f }, flux = flux, hardFlux = hardFlux, maxFlux = maxFlux,
    dissipation = dissipation, hardFluxDissipationFraction = 0f, ventRate = 800f, isVenting = false,
    overloadLeft = 0f, overloadTimeMod = Bonus.NONE, kindMult = FloatArray(5) { 1f },
    deliveryMult = FloatArray(3) { 1f }, armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 },
    hull = hullHp, maxHull = hullHp, modules = emptyList(), owner = owner, system = null,
)

private fun heavyGun(dps: Float = 4000f, range: Float = 800f) = SimWeapon(
    mountX = 0f, mountY = 0f, slotAngle = 0f, arc = 360f, turnRate = 360f, angle = 0f, range = range,
    mode = FireMode.PROJECTILE, damage = dps * 0.25f, emp = 0f, kind = DamageKind.KINETIC,
    softFlux = false, chargeUp = 0f, burstSize = 1, burstDelay = 0f, burstDuration = 0f,
    cooldown = 0.25f, fluxCost = 0f, phase = WeaponPhase.READY, phaseTimeLeft = 0f,
    shotsLeftInBurst = 0, disabledFor = 0f, ammo = -1, maxAmmo = -1, ammoPerSecond = 0f,
    reloadSize = 0f, speed = 1200f, spread = 0f, conservative = false, noAim = false,
    missile = null, sustainedDps = dps, group = 0, aitAutofire = true,
)

private fun microburnInfo(charges: Int = 2, maxCharges: Int = 2) = SystemInfo(
    0f, 1f, 0.5f, 400f, 0f, id = "microburn", aiType = "BURN_DRIVE",
    inTime = 0.5f, activeDur = 0.5f, outTime = 0.5f, charges = charges, maxCharges = maxCharges,
    regen = 0.1f, script = "com.fs.starfarer.api.impl.combat.MicroBurnStats",
)

private fun burnOnInfo() = SystemInfo(
    0f, 5f, 11f, 0f, 200f, activeLeft = 4f, id = "burndrive", aiType = "BURN_DRIVE_TOGGLE",
    inTime = 2f, activeDur = 5f, outTime = 1f, cooldownDur = 10f, toggle = true, state = 2, stateLeft = 4f,
    restrict = SysFlags.NO_TURN or SysFlags.NO_SHIELD or SysFlags.ALWAYS_ACCEL or SysFlags.NO_STRAFE or SysFlags.NO_ACCEL,
    script = "com.fs.starfarer.api.impl.combat.BurnDriveStats",
)

private fun displacerInfo(charges: Int = 3, maxCharges: Int = 3) = SystemInfo(
    0f, 0.25f, 0.25f, 300f, 0f, id = "displacer", aiType = "PHASE_DISPLACER",
    inTime = 0.25f, outTime = 0.25f, charges = charges, maxCharges = maxCharges, regen = 0.1f,
    range = 300f, restrict = 0,
)

private fun shooter(id: String, dps: Float = 4000f, range: Float = 800f, ship: SimShip) = SimShooter(
    shipId = id, owner = ship.owner, flux = 0f, hardFlux = 0f, maxFlux = 20000f, dissipation = 1000f,
    timeMult = 1f, silenceTime = 0f, damageVsSize = FloatArray(6) { 1f },
    weapons = listOf(heavyGun(dps, range)),
)

internal fun sysSearchTests() {
    try {
        Tuning.reset()
        testSysVerdicts()
        testReserveAndPacking()
        testSuicidalBurnRejected()
        testRetreatTurnAndBurnApproved()
        testActiveBurnStopApproved()
        testDisplacerSingleShot()
    } finally {
        Tuning.reset()
    }
}

private fun testSysVerdicts() {
    val spend = SysCand("P", SysOrder(SysAction.USE, 0f), 2, CatMobilityKind.MICROBURN, free = false, fullCharges = true)
    // Trouble clears on survival rescue
    check(
        SysSearch.verdict(spend, baseTrouble = 3f, candTrouble = -1f, baseDead = false, candDead = false,
            alliesOk = true, baseNet = -500.0, candNet = 0.0, baseTrade = 0.0, candTrade = 0.0,
            scale = 2000f, transitDelta = 0f) == SysVerdict.KEPT_SURVIVE,
        "sys-search verdict: survival rescue approved when trouble clears",
    )
    // Offensive hard veto when ship or ally gets into trouble
    check(
        SysSearch.verdict(spend, baseTrouble = -1f, candTrouble = 4f, baseDead = false, candDead = false,
            alliesOk = true, baseNet = 1000.0, candNet = 5000.0, baseTrade = 0.0, candTrade = 0.0,
            scale = 2000f, transitDelta = 0f) == SysVerdict.TROUBLE,
        "sys-search verdict: vetoes offensive use that puts ship into trouble",
    )
    check(
        SysSearch.verdict(spend, baseTrouble = -1f, candTrouble = -1f, baseDead = false, candDead = false,
            alliesOk = false, baseNet = 1000.0, candNet = 5000.0, baseTrade = 0.0, candTrade = 0.0,
            scale = 2000f, transitDelta = 0f) == SysVerdict.TROUBLE,
        "sys-search verdict: vetoes offensive use that puts coupled ally into trouble",
    )
    // Out-of-contact transit closing gain approved for full-charge / burn / free jets when trouble-free
    check(
        SysSearch.verdict(spend, baseTrouble = -1f, candTrouble = -1f, baseDead = false, candDead = false,
            alliesOk = true, baseNet = 0.0, candNet = 0.0, baseTrade = 0.0, candTrade = 0.0,
            scale = 0f, transitDelta = 250f) == SysVerdict.KEPT_TRANSIT,
        "sys-search verdict: approves out-of-contact transit dash on sufficient closing gain",
    )
    // Free jets win on flux-trade tie-break inside net band
    val freeJets = SysCand("P", SysOrder(SysAction.USE, 0f), 4, CatMobilityKind.JETS, free = true, fullCharges = true)
    check(
        SysSearch.verdict(freeJets, baseTrouble = -1f, candTrouble = -1f, baseDead = false, candDead = false,
            alliesOk = true, baseNet = 1000.0, candNet = 995.0, baseTrade = 100.0, candTrade = 500.0,
            scale = 5000f, transitDelta = 0f) == SysVerdict.KEPT_TRADE,
        "sys-search verdict: free jets win on flux trade within net band",
    )
    // Active Burn Drive STOP wins cleanly when net improves
    val stopBurn = SysCand("P", SysOrder(SysAction.STOP, 0f), 0, CatMobilityKind.BURN, free = true, fullCharges = false)
    check(
        SysSearch.verdict(stopBurn, baseTrouble = -1f, candTrouble = -1f, baseDead = false, candDead = false,
            alliesOk = true, baseNet = -100.0, candNet = 400.0, baseTrade = 0.0, candTrade = 0.0,
            scale = 1000f, transitDelta = 0f) == SysVerdict.KEPT_STOP,
        "sys-search verdict: STOP approves net gain",
    )
    // Carried TURN_AND_BURN abort approved when base would trouble or net improves cleanly
    val abort = SysCand("P", SysOrder(SysAction.HOLD, 0f), 0, CatMobilityKind.MICROBURN, free = true, fullCharges = false, isAbort = true)
    check(
        SysSearch.verdict(abort, baseTrouble = 2f, candTrouble = -1f, baseDead = false, candDead = false,
            alliesOk = true, baseNet = 0.0, candNet = 100.0, baseTrade = 0.0, candTrade = 0.0,
            scale = 1000f, transitDelta = 0f) == SysVerdict.KEPT_ABORT,
        "sys-search verdict: abort cancels carried TURN_AND_BURN when trouble clears",
    )
}

private fun testReserveAndPacking() {
    // 1-charge reserve: P has 1/2 microburn charges advancing (blocked), Q has 3/3 displacer charges advancing (picked)
    val ships = listOf(
        ship("P", 0, x = 0f, y = 0f, vx = 100f, facing = 0f, hull = HullClass.CRUISER, maxSpeed = 120f, system = microburnInfo(1, 2), gunReach = 700f),
        ship("Q", 0, x = 0f, y = 6000f, vx = 100f, facing = 0f, hull = HullClass.FRIGATE, maxSpeed = 150f, system = displacerInfo(3, 3), gunReach = 600f),
        ship("E1", 1, x = 1800f, y = 0f, facing = 180f, hull = HullClass.CRUISER, maxSpeed = 0f),
        ship("E2", 1, x = 1800f, y = 6000f, facing = 180f, hull = HullClass.FRIGATE, maxSpeed = 0f),
    )
    val defs = mapOf(
        "P" to sysDefense("P", 0), "Q" to sysDefense("Q", 0, HullClass.FRIGATE),
        "E1" to sysDefense("E1", 1), "E2" to sysDefense("E2", 1, HullClass.FRIGATE),
    )
    val snap = Snapshot(0f, ships, SimParams(200), emptyMap(), emptyMap(),
        DamageInputs(emptyList(), emptyList(), emptyList(), defs), setOf("P", "Q"))
    val byId = ships.associateBy { it.id }
    val tested = HashMap<String, Long>()
    var clk = 0L
    val advPacks = SysSearch.picks(snap, byId, mapOf("P" to Branch.HOLD, "Q" to Branch.HOLD),
        retreating = emptySet(), unsaveable = emptySet(), lastPlanSim = null,
        targets = mapOf("P" to "E1", "Q" to "E2"), carriedSys = emptyMap(),
        coupled = mapOf("P" to emptySet(), "Q" to emptySet()),
        lastTested = tested, clock = { ++clk }, maxSims = 2)
    val advIds = advPacks.flatten().map { it.id }.toSet()
    check("P" !in advIds && "Q" in advIds, "sys-search reserve: 1/2 charges held back on safe advance, 3/3 picked") { "$advIds" }

    // Same 1/2 charge ship retreating/troubled, uncoupled with Q -> both pack into 1 sim!
    val retPacks = SysSearch.picks(snap, byId, mapOf("P" to Branch.HOLD, "Q" to Branch.HOLD),
        retreating = setOf("P"), unsaveable = setOf("P"), lastPlanSim = null,
        targets = mapOf("P" to "E1", "Q" to "E2"), carriedSys = emptyMap(),
        coupled = mapOf("P" to emptySet(), "Q" to emptySet()),
        lastTested = tested, clock = { ++clk }, maxSims = 2)
    check(retPacks.size == 1 && retPacks[0].map { it.id }.toSet() == setOf("P", "Q"),
        "sys-search packing: uncoupled P (TURN_AND_BURN) and Q pack into 1 sim") { "${retPacks.map { it.map { c -> c.id to c.order.action } }}" }

    // Coupled P and Q -> split across 2 sims
    val coupledPacks = SysSearch.picks(snap, byId, mapOf("P" to Branch.HOLD, "Q" to Branch.HOLD),
        retreating = setOf("P"), unsaveable = setOf("P"), lastPlanSim = null,
        targets = mapOf("P" to "E1", "Q" to "E2"), carriedSys = emptyMap(),
        coupled = mapOf("P" to setOf("Q"), "Q" to setOf("P")),
        lastTested = tested, clock = { ++clk }, maxSims = 2)
    check(coupledPacks.size == 2, "sys-search packing: coupled ships split across separate sims") { "packs=${coupledPacks.size}" }
}

private fun testSuicidalBurnRejected() {
    // Fury holds outside stationary E's short-range blasters (base safe); burning forward rockets into lethal fire
    val p = ship("P", 0, x = 0f, y = 0f, vx = 90f, facing = 0f, hull = HullClass.CRUISER, maxSpeed = 110f,
        system = microburnInfo(1, 1), gunReach = 950f, engagement = 950f)
    val e = ship("E", 1, x = 1350f, y = 0f, facing = 180f, hull = HullClass.CAPITAL, maxSpeed = 0f, gunReach = 650f)
    val defs = mapOf(
        "P" to sysDefense("P", 0, HullClass.CRUISER, maxFlux = 5000f, flux = 1500f, dissipation = 200f),
        "E" to sysDefense("E", 1, HullClass.CAPITAL, hullHp = 20000f, maxFlux = 20000f),
    )
    val snap = Snapshot(0f, listOf(p, e), SimParams(200), emptyMap(), emptyMap(),
        DamageInputs(listOf(shooter("E", dps = 3500f, range = 650f, ship = e)), emptyList(), emptyList(), defs), setOf("P"))
    val s = Search(useMargin = false)
    val steps = ArrayList<Search.Step>()
    s.run(snap, 8)
    s.verify(snap, 100) { steps += it }
    val b = steps.firstOrNull { it.kind == "base" }?.results?.get("P")
    val sysStep = steps.firstOrNull { it.kind == "sys" }?.results?.get("P")
    val ord = s.sysOrders()["P"]
    check(ord == null || ord.action == SysAction.HOLD,
        "sys-search e2e: rejects suicidal advance Plasma Burn into lethal enemy fire") {
        "got $ord stats=${s.sysStats} baseOv=${b?.outcome?.overloadStart} baseX=${b?.timeline?.x?.last()} sysOv=${sysStep?.outcome?.overloadStart} sysX=${sysStep?.timeline?.x?.last()} sysStarts=${sysStep?.sysStarts}"
    }
}

private fun testRetreatTurnAndBurnApproved() {
    // Omni-shielded retreating Fury facing +x (0 deg) toward faster hunter E (+x); E catches and overloads P in base,
    // while TURN_AND_BURN turns around (180 deg) and Plasma Burns away safely.
    val p = ship("P", 0, x = 0f, y = 0f, vx = -90f, facing = 0f, hull = HullClass.CRUISER, maxSpeed = 110f,
        turnAccel = 180f, maxTurn = 90f, system = microburnInfo(1, 1), gunReach = 700f)
    val e = ship("E", 1, x = 650f, y = 0f, facing = 180f, hull = HullClass.CRUISER, maxSpeed = 180f, gunReach = 850f)
    val defs = mapOf(
        "P" to sysDefense("P", 0, HullClass.CRUISER, maxFlux = 5000f, flux = 2000f, hardFlux = 1500f, dissipation = 200f, shield = ShieldKind.OMNI),
        "E" to sysDefense("E", 1, HullClass.CRUISER, hullHp = 15000f, maxFlux = 15000f),
    )
    val snap = Snapshot(0f, listOf(p, e), SimParams(200), emptyMap(), emptyMap(),
        DamageInputs(listOf(shooter("E", dps = 2000f, range = 850f, ship = e)), emptyList(), emptyList(), defs), setOf("P"))
    val s = Search(useMargin = false)
    val steps = ArrayList<Search.Step>()
    s.run(snap, 12)
    s.verify(snap, 100) { steps += it }
    val b = steps.firstOrNull { it.kind == "base" }?.results?.get("P")
    val sysStep = steps.firstOrNull { it.kind == "sys" }?.results?.get("P")
    val ord = s.sysOrders()["P"]
    check(ord?.action == SysAction.TURN_AND_BURN,
        "sys-search e2e: approves TURN_AND_BURN when retreating ship must turn around to Plasma Burn out of overload") {
        "got $ord stats=${s.sysStats} baseOv=${b?.outcome?.overloadStart} baseHull=${b?.outcome?.hullLost?.last()} baseX=${b?.timeline?.x?.last()} sysOv=${sysStep?.outcome?.overloadStart} sysHull=${sysStep?.outcome?.hullLost?.last()} sysX=${sysStep?.timeline?.x?.last()} sysStarts=${sysStep?.sysStarts}"
    }
}

private fun testActiveBurnStopApproved() {
    // Destroyer actively Burn Driving toward unarmed E1 (x=1300) while off-axis E2 (x=900, y=260, dashClear perp > pad)
    // fires 800 DPS at range 700. With P dissipation=1200 P can easily shield-tank E2 (Search keeps ADVANCE at never),
    // but in base Burn Drive keeps P unshielded through E2's reach taking heavy hull damage; STOP raises shield & saves hull.
    val p = ship("P", 0, x = 0f, y = 0f, vx = 300f, facing = 0f, hull = HullClass.DESTROYER, maxSpeed = 300f,
        accel = 300f, system = burnOnInfo(), gunReach = 500f, engagement = 500f)
    val e1 = ship("E1", 1, x = 1140f, y = 0f, facing = 180f, hull = HullClass.FRIGATE, maxSpeed = 0f, gunReach = 400f)
    val e2 = ship("E2", 1, x = 1150f, y = 260f, facing = 180f, hull = HullClass.CRUISER, maxSpeed = 0f, gunReach = 850f)
    val defs = mapOf(
        "P" to sysDefense("P", 0, HullClass.DESTROYER, hullHp = 4000f, maxFlux = 10000f, flux = 0f, dissipation = 1200f, shield = ShieldKind.OMNI),
        "E1" to sysDefense("E1", 1, HullClass.FRIGATE, hullHp = 25000f, maxFlux = 10000f),
        "E2" to sysDefense("E2", 1, HullClass.CRUISER, hullHp = 20000f, maxFlux = 20000f),
    )
    val snap = Snapshot(0f, listOf(p, e1, e2), SimParams(200), emptyMap(), emptyMap(),
        DamageInputs(listOf(
            shooter("P", dps = 1200f, range = 1050f, ship = p),
            shooter("E2", dps = 800f, range = 950f, ship = e2),
        ), emptyList(), emptyList(), defs), setOf("P"))
    val s = Search(useMargin = false)
    val steps = ArrayList<Search.Step>()
    s.run(snap, 12)
    s.verify(snap, 100) { steps += it }
    val b = steps.firstOrNull { it.kind == "base" }?.results?.get("P")
    val sysStep = steps.firstOrNull { it.kind == "sys" }?.results?.get("P")
    val ord = s.sysOrders()["P"]
    check(ord?.action == SysAction.STOP,
        "sys-search e2e: approves STOP on active Burn Drive plowing into heavy fire") {
        "got $ord stats=${s.sysStats} baseOv=${b?.outcome?.overloadStart} baseHull=${b?.outcome?.hullLost?.last()} baseX=${b?.timeline?.x?.last()} sysOv=${sysStep?.outcome?.overloadStart} sysHull=${sysStep?.outcome?.hullLost?.last()} sysX=${sysStep?.timeline?.x?.last()}"
    }
}

private fun testDisplacerSingleShot() {
    val disp = displacerInfo(charges = 3, maxCharges = 3)
    val ships = listOf(
        ship("P", 0, x = 0f, y = 0f, vx = -140f, facing = 180f, hull = HullClass.DESTROYER, maxSpeed = 150f, system = disp, gunReach = 700f),
        ship("E", 1, x = 800f, y = 0f, facing = 180f, hull = HullClass.CRUISER, maxSpeed = 0f, gunReach = 800f),
    )
    val defs = mapOf(
        "P" to sysDefense("P", 0, HullClass.DESTROYER),
        "E" to sysDefense("E", 1, HullClass.CRUISER, hullHp = 20000f),
    )
    val snap = Snapshot(0f, ships, SimParams(40), emptyMap(), emptyMap(),
        DamageInputs(emptyList(), emptyList(), emptyList(), defs), setOf("P"))

    val rHold = VanillaSim(snap, VanillaSimParams(), catPolicy = CatPolicy(retreatAt = mapOf("P" to 0f))).run()["P"]!!
    check(rHold.sysStarts.isEmpty(), "sys-search sim: Displacer with HOLD/no order never fires reactively") { "${rHold.sysStarts}" }

    val rUse = VanillaSim(
        snap,
        VanillaSimParams(),
        catPolicy = CatPolicy(retreatAt = mapOf("P" to 0f), sysOrders = mapOf("P" to SysOrder(SysAction.USE, 0f))),
    ).run()["P"]!!
    check(rUse.sysStarts.size == 1 && rUse.timeline.x.last() < -350f,
        "sys-search sim: Displacer with USE fires exactly once (no double-tap)") { "${rUse.sysStarts}, x=${rUse.timeline.x.last()}" }
}
