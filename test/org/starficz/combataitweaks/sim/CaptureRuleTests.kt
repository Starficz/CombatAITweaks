package org.starficz.combataitweaks.sim

// Unit tests for the pure rules the capture reads vanilla's state through: the collision classes' friendly fire.

import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.vanilla.aitAllyBlocks
import org.starficz.combataitweaks.sim.weapons.CollisionRules
import org.starficz.combataitweaks.sim.weapons.TurretRate

internal fun captureRuleTests() {
    collisionRuleTests()
    turretRateTests()
    aitSnapshotRoundTripTests()
    aitGroupTests()
    aitFacingTests()
    aitTargetTests()
    aitLeadTests()
    aitDamageRuleTests()
    aitHefTests()
    aitStaggerTests()
    aitFfTests()
    aitPdTests()
    unguidedInFlightTests()
}

/** In-flight missiles without a target (RocketAI) fly on straight into the ship on their path (Missiles.unguidedSink). */
private fun unguidedInFlightTests() {
    fun defOf(id: String, own: Int) = SimDefense(
        shipId = id, hullClass = HullClass.CRUISER, isDrone = false, collisionRadius = 50f, hitRadius = 60f, timeMult = 1f,
        shield = ShieldKind.NONE, shieldArc = 0f, shieldOffset = 0f, shieldOn = false, shieldActiveArc = 0f,
        unfoldTime = 0f, upkeep = 0f, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
        shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
        flux = 0f, hardFlux = 0f, maxFlux = 5000f, dissipation = 200f, hardFluxDissipationFraction = 0f,
        ventRate = 500f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
        kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
        armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = 5000f, maxHull = 5000f,
        modules = emptyList(), owner = own, system = null,
    )
    val rocket = MissileInfo(
        maxSpeed = 400f, acceleration = 1000f, maxTurnRate = 0f, turnAcceleration = 0f, launchSpeed = 100f,
        maxFlightTime = 4f, flameoutTime = 1f, fadeTime = 0.5f, armingTime = 0f, noCollisionWhileFading = false,
        reduceDamageWhileFading = false, hitpoints = 0f, aiType = "ROCKET",
    )
    // a rocket of P's heading north at speed (no target): E2 (north) takes it, E1 (east, nearer the launcher) doesn't
    fun lost(facing: Float, vx: Float, vy: Float, x: Float, y: Float): Pair<Float, Float> {
        val snap = Snapshot(
            time = 0f, ships = listOf(ship("P", 0), ship("E1", 1, x = 500f, facing = 180f), ship("E2", 1, y = 900f, facing = 270f)),
            params = SimParams(100), targetingRadius = emptyMap(), ownTargetRadius = emptyMap(),
            inputs = DamageInputs(emptyList(), emptyList(),
                listOf(InFlightMissile(x, y, vx, vy, facing, 0f, 0, 300f, 0f, DamageKind.HIGH_EXPLOSIVE, false, rocket, 0.5f, null,
                    sourceId = "P")),
                mapOf("P" to defOf("P", 0), "E1" to defOf("E1", 1), "E2" to defOf("E2", 1))),
            cat = emptySet(), vanilla = emptyMap(),
        )
        val r = VanillaSim(snap).run()
        fun hull(id: String) = r[id]?.outcome?.hullLost?.last() ?: 0f
        return hull("E1") to hull("E2")
    }
    val north = lost(90f, 0f, 400f, 0f, 100f)
    check(north.first == 0f && north.second > 250f, "unguided in flight: a rocket flies on into the ship on its path") { "$north" }
    // still slow after launch (velocity sideways, facing east): it speeds up along its facing, into E1
    val east = lost(0f, 0f, 60f, 100f, 0f)
    check(east.first > 250f && east.second == 0f, "unguided in flight: a slow rocket goes the way it faces") { "$east" }
}

private fun aitPdTests() {
    val steps = 6
    val tl = Timeline(steps)
    val pdW = org.starficz.combataitweaks.sim.weapons.PdWeapon(
        mountX = 0f, mountY = 0f, slotAngle = 0f, arc = 180f, turnRate = 360f, range = 400f,
        speed = org.starficz.combataitweaks.sim.weapons.PdWeapon.BEAM_SPEED, spread = 0f, dps = 200f, inaccuracy = 1f,
    )
    val pd = org.starficz.combataitweaks.sim.weapons.PointDefense(listOf(pdW), 50f)
    // 1. Fringe range (+0.75 * fadeRange = 400 + 75 = 475): engages missile at 450 under aitPd=true, misses under aitPd=false
    val fireVan = org.starficz.combataitweaks.sim.weapons.PdFire(pd, tl, null, stepwise = true, aitPd = false)
    val tVan = fireVan.track(100f, 10f)!!
    tVan.engage(0, 450f, 0f, 0f, 0f, 0f, 0f)
    check(tVan.landingAt(1) == 0f, "aitPd off: PD weapon ignores missile beyond nominal range (450 > 400)")

    val fireAit = org.starficz.combataitweaks.sim.weapons.PdFire(
        pd, tl, null, stepwise = true, aitPd = true, fadeOf = floatArrayOf(100f),
    )
    val tAit = fireAit.track(100f, 10f)!!
    tAit.engage(0, 450f, 0f, 0f, 0f, 0f, 0f)
    check(tAit.landingAt(1) > 0f, "aitPd on: PD weapon engages missile within +0.75*fadeRange fringe (450 <= 475)")

    // 2. Deterministic best angle+distance selection: prefers closer aligned missile (200, 0) over off-axis far missile (350, 200)
    val firePick = org.starficz.combataitweaks.sim.weapons.PdFire(
        pd, tl, null, stepwise = true, aitPd = true, fadeOf = floatArrayOf(0f),
    )
    val mFar = firePick.track(100f, 10f)!!
    val mNear = firePick.track(100f, 10f)!!
    mFar.engage(0, 300f, 200f, 0f, 0f, 0f, 0f)
    mNear.engage(0, 200f, 0f, 0f, 0f, 0f, 0f)
    check(mNear.landingAt(1) > 0f && mFar.landingAt(1) == 0f,
        "aitPd: deterministically picks closest aligned missile over off-axis far missile")
}

private fun aitFfTests() {
    fun defOf(id: String, own: Int, shield: ShieldKind = ShieldKind.FRONT, r: Float = 50f, hitR: Float = 120f) = SimDefense(
        shipId = id, hullClass = HullClass.CRUISER, isDrone = false, collisionRadius = r, hitRadius = hitR, timeMult = 1f,
        shield = shield, shieldArc = 120f, shieldOffset = 0f, shieldOn = shield != ShieldKind.NONE, shieldActiveArc = 120f,
        unfoldTime = 0f, upkeep = 0f, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
        shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
        flux = 0f, hardFlux = 0f, maxFlux = 5000f, dissipation = 200f, hardFluxDissipationFraction = 0f,
        ventRate = 500f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
        kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
        armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = 1000f, maxHull = 1000f,
        modules = emptyList(), owner = own, system = null,
    )
    val plainBeam = SimWeapon(
        0f, 0f, 0f, 180f, 360f, 0f, 900f, FireMode.BEAM, 200f, 0f, DamageKind.ENERGY,
        softFlux = true, chargeUp = 0f, burstSize = 1, burstDelay = 0f, burstDuration = 0f, cooldown = 0f,
        fluxCost = 50f, phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0, disabledFor = 0f,
        ammo = -1, maxAmmo = -1, ammoPerSecond = 0f, reloadSize = 0f, speed = 1e6f, spread = 0f,
        conservative = false, noAim = false, missile = null, sustainedDps = 200f, group = 0, aitAutofire = true,
    )
    val projGun = SimWeapon(
        0f, 0f, 0f, 180f, 360f, 0f, 900f, FireMode.PROJECTILE, 200f, 0f, DamageKind.KINETIC,
        softFlux = false, chargeUp = 0f, burstSize = 1, burstDelay = 0f, burstDuration = 0f, cooldown = 1f,
        fluxCost = 50f, phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0, disabledFor = 0f,
        ammo = -1, maxAmmo = -1, ammoPerSecond = 0f, reloadSize = 0f, speed = 1000f, spread = 2f,
        conservative = false, noAim = false, missile = null, sustainedDps = 200f, group = 0, aitAutofire = true,
    )
    val pdFrag = SimWeapon(
        0f, 0f, 0f, 180f, 360f, 0f, 900f, FireMode.PROJECTILE, 50f, 0f, DamageKind.FRAGMENTATION,
        softFlux = false, chargeUp = 0f, burstSize = 1, burstDelay = 0f, burstDuration = 0f, cooldown = 0.5f,
        fluxCost = 10f, phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0, disabledFor = 0f,
        ammo = -1, maxAmmo = -1, ammoPerSecond = 0f, reloadSize = 0f, speed = 1000f, spread = 5f,
        conservative = false, noAim = false, missile = null, sustainedDps = 100f, pd = true, group = 0, aitAutofire = true,
    )
    // Shooter at (0,0) facing +x; ally at (200, 75) facing +x with hull r=50 (misses y=0 ray since 75 > 42.5) but shield hitR=120 (covers y=0)
    val sP = ship("P", owner = 0, x = 0f, y = 0f, facing = 0f)
    val sAlly = ship("A", owner = 0, x = 200f, y = 75f, facing = 0f, radius = 50f)
    val sEnemy = ship("E", owner = 1, x = 600f, y = 0f, facing = 180f, radius = 50f)
    val snap = Snapshot(
        time = 0f, ships = listOf(sP, sAlly, sEnemy), params = SimParams(5),
        targetingRadius = emptyMap(), ownTargetRadius = emptyMap(),
        inputs = DamageInputs(
            listOf(SimShooter("P", 0, 0f, 0f, 5000f, 200f, 1f, 0f, FloatArray(6) { 1f }, listOf(plainBeam, projGun, pdFrag))),
            emptyList(), emptyList(),
            mapOf("P" to defOf("P", 0), "A" to defOf("A", 0, ShieldKind.FRONT, 50f, 120f), "E" to defOf("E", 1)),
            DamageRules(),
        ),
        cat = setOf("P"), vanilla = emptyMap(),
    )
    val sim = VanillaSim(snap)
    val aP = sim.agents[0]
    // 1. Plain beam shooting past ally hull (y=75, r=50) and out through inside of ally's front shield (facing +x) is NOT blocked
    val beamBlocked = with(sim) {
        aitAllyBlocks(aP, 2, plainBeam, 0f, 0f, 0f, 600f, 0f, 50f, 600f, 0f, 0f, isPdTarget = false, allowBeamsThroughShields = true)
    }
    check(!beamBlocked, "aitFf: plain beam shoots past ally hull and out through inside of allied front shield")

    // 2. Projectile weapon IS blocked by the same ally's 120u shield radius
    val projBlocked = with(sim) {
        aitAllyBlocks(aP, 2, projGun, 0f, 0f, 0f, 600f, 0f, 50f, 600f, 0f, 0f, isPdTarget = false, allowBeamsThroughShields = true)
    }
    check(projBlocked, "aitFf: projectile weapon is blocked by ally shield arc")

    // 3. PD fragmentation firing at a close fighter (x=100, in front of ally at x=200) is allowed (allowPDFriendlyFire)
    val pdBlocked = with(sim) {
        aitAllyBlocks(aP, -1, pdFrag, 0f, 0f, 0f, 100f, 0f, 15f, 100f, 0f, 0f, isPdTarget = true, allowBeamsThroughShields = true)
    }
    check(!pdBlocked, "aitFf: PD fragmentation fires at fighter in front of distant ally")
}

private fun aitStaggerTests() {
    val steps = 30
    val shooterTl = Timeline(steps)
    val tgtTl = Timeline(steps).apply { java.util.Arrays.fill(x, 400f) }
    val def = SimDefense(
        shipId = "T", hullClass = HullClass.CRUISER, isDrone = false, collisionRadius = 50f, hitRadius = 50f, timeMult = 1f,
        shield = ShieldKind.NONE, shieldArc = 0f, shieldOffset = 0f, shieldOn = false, shieldActiveArc = 0f,
        unfoldTime = 0f, upkeep = 0f, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
        shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
        flux = 0f, hardFlux = 0f, maxFlux = 5000f, dissipation = 200f, hardFluxDissipationFraction = 0f,
        ventRate = 500f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
        kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
        armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = 1000f, maxHull = 1000f,
        modules = emptyList(), owner = 1, system = null,
    )
    fun plasmaGun() = SimWeapon(
        0f, 0f, 0f, 180f, 360f, 0f, 800f, FireMode.PROJECTILE, 100f, 0f, DamageKind.ENERGY,
        softFlux = false, chargeUp = 0f, burstSize = 1, burstDelay = 0f, burstDuration = 0f, cooldown = 1f,
        fluxCost = 10f, phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0, disabledFor = 0f,
        ammo = -1, maxAmmo = -1, ammoPerSecond = 0f, reloadSize = 0f, speed = 1000f, spread = 0f,
        conservative = false, noAim = false, missile = null, sustainedDps = 100f,
        group = 0, weaponId = "plasma", aitAutofire = true,
    )
    val gate = object : org.starficz.combataitweaks.sim.weapons.FluxGate {
        override fun silenced() = false
        override fun affords(cost: Float) = true
        override fun spend(cost: Float) {}
        override fun level() = 0f
        override fun available() = 5000f
    }
    val sh = SimShooter("P", 0, 0f, 0f, 5000f, 200f, 1f, 0f, FloatArray(6) { 1f }, listOf(plasmaGun(), plasmaGun()))
    val fc = org.starficz.combataitweaks.sim.weapons.FireControl(def, 1, tgtTl)
    val g = org.starficz.combataitweaks.sim.weapons.Gunnery(sh, shooterTl, aitStagger = true, staggerThreshold = 4.5f)
    g.step(0, gate, { fc })
    check(fc.hits.size == 1, "aitStagger: only 1 of 2 identical weapons fires at t=0")
    for (s in 1 until 10) g.step(s, gate, { fc })
    check(fc.hits.size == 1, "aitStagger: 2nd weapon waits until half-cycle (0.5s)")
    g.step(10, gate, { fc })
    check(fc.hits.size == 2, "aitStagger: 2nd weapon fires at half-cycle (step 10, t=0.5s)")
}

private fun aitHefTests() {
    fun tlAt(steps: Int, px: Float, py: Float) = Timeline(steps).apply {
        java.util.Arrays.fill(x, px); java.util.Arrays.fill(y, py); java.util.Arrays.fill(facing, 0f)
    }
    fun defShip(id: String, shield: ShieldKind = ShieldKind.NONE) = SimDefense(
        shipId = id, hullClass = HullClass.CRUISER, isDrone = false, collisionRadius = 50f, hitRadius = 50f, timeMult = 1f,
        shield = shield, shieldArc = if (shield == ShieldKind.NONE) 0f else 360f, shieldOffset = 0f,
        shieldOn = shield != ShieldKind.NONE, shieldActiveArc = if (shield == ShieldKind.NONE) 0f else 360f,
        unfoldTime = 0f, upkeep = 0f, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
        shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
        flux = 0f, hardFlux = 0f, maxFlux = 5000f, dissipation = 200f, hardFluxDissipationFraction = 0f,
        ventRate = 500f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
        kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
        armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = 1000f, maxHull = 1000f,
        modules = emptyList(), owner = 1, system = null,
    )
    val hefSys = org.starficz.combataitweaks.sim.systems.ShooterSystem(
        onLeft = 0f, chargeDown = 0.25f, onTime = 2.5f, cooldown = 10f, readyIn = 0f,
        charges = 1, maxCharges = 2, id = "highenergyfocus", chargeUp = 0.25f, aiType = "WEAPON_BOOST",
    )
    val boost = org.starficz.combataitweaks.sim.systems.WeaponBoost(damage = 1.5f)
    fun eGun(size: Int, kind: DamageKind, cd: Float = 1f, group: Int = 0) = SimWeapon(
        0f, 0f, 0f, 180f, 360f, 0f, 800f, FireMode.PROJECTILE, 200f, 0f, kind,
        softFlux = false, chargeUp = 0f, burstSize = 1, burstDelay = 0f, burstDuration = 0f, cooldown = cd,
        fluxCost = 10f, phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0, disabledFor = 0f,
        ammo = -1, maxAmmo = -1, ammoPerSecond = 0f, reloadSize = 0f, speed = 1000f, spread = 0f,
        conservative = false, noAim = false, missile = null, sustainedDps = 200f,
        weaponClass = org.starficz.combataitweaks.sim.systems.WeaponClass.ENERGY, boost = boost,
        size = size, group = group, aitAutofire = true,
    )
    val gate = object : org.starficz.combataitweaks.sim.weapons.FluxGate {
        override fun silenced() = false
        override fun affords(cost: Float) = true
        override fun spend(cost: Float) {}
        override fun level() = 0f
        override fun available() = 5000f
    }
    val steps = 8
    val shooterTl = tlAt(steps, 0f, 0f)
    val farTl = tlAt(steps, 2000f, 0f)
    val closeTl = tlAt(steps, 400f, 0f)

    // 1. Out-of-range idle weapons must NOT trigger HEF on step 0 even as target closes within 0.5x range at step 0 vs ready
    val idleSh = SimShooter("P", 0, 0f, 0f, 5000f, 200f, 1f, 0f, FloatArray(6) { 1f },
        listOf(eGun(3, DamageKind.ENERGY)), system = hefSys)
    val fcFar = org.starficz.combataitweaks.sim.weapons.FireControl(defShip("F", ShieldKind.NONE), 1, farTl)
    val gIdle = org.starficz.combataitweaks.sim.weapons.Gunnery(idleSh, shooterTl, autoUseSystem = true, aitHef = true)
    gIdle.step(0, gate, { fcFar })
    gIdle.step(1, gate, { fcFar })
    check(gIdle.boostUses == 0, "aitHef: stays off while energy weapons are idle")

    // 2. Last charge (charges=1, maxCharges=2): small gun firing HE vs shield (0x) + large inactive -> does NOT spend last charge
    val shLast = SimShooter("P", 0, 0f, 0f, 5000f, 200f, 1f, 0f, FloatArray(6) { 1f },
        listOf(eGun(1, DamageKind.ENERGY, group = 0), eGun(3, DamageKind.HIGH_EXPLOSIVE, group = 1)), system = hefSys)
    val fcShielded = org.starficz.combataitweaks.sim.weapons.FireControl(defShip("S", ShieldKind.OMNI), 1, closeTl)
    val gLast = org.starficz.combataitweaks.sim.weapons.Gunnery(shLast, shooterTl, autoUseSystem = true, aitHef = true)
    gLast.step(0, gate, { k -> if (k == 0) fcShielded else null })
    gLast.step(1, gate, { k -> if (k == 0) fcShielded else null })
    gLast.step(2, gate, { k -> if (k == 0) fcShielded else null })
    check(gLast.boostUses == 0, "aitHef: reserves last charge when only small gun is firing")

    // 3. Large weapon actively firing on valid target triggers HEF!
    val gGo = org.starficz.combataitweaks.sim.weapons.Gunnery(shLast, shooterTl, autoUseSystem = true, aitHef = true)
    val fcBare = org.starficz.combataitweaks.sim.weapons.FireControl(defShip("B", ShieldKind.NONE), 1, closeTl)
    gGo.step(0, gate, { k -> if (k == 1) fcBare else null })
    gGo.step(1, gate, { k -> if (k == 1) fcBare else null })
    check(gGo.boostUses == 1, "aitHef: triggers once largest energy weapon is actively firing on bare hull")
}

private fun aitDamageRuleTests() {
    fun tlAt(steps: Int, px: Float, py: Float) = Timeline(steps).apply {
        java.util.Arrays.fill(x, px); java.util.Arrays.fill(y, py); java.util.Arrays.fill(facing, 0f)
    }
    fun defShip(
        id: String, hc: HullClass = HullClass.CRUISER, shield: ShieldKind = ShieldKind.NONE,
        flux: Float = 0f, maxFlux: Float = 5000f,
    ) = SimDefense(
        shipId = id, hullClass = hc, isDrone = hc == HullClass.FIGHTER, collisionRadius = 50f, hitRadius = 50f, timeMult = 1f,
        shield = shield, shieldArc = if (shield == ShieldKind.NONE) 0f else 360f, shieldOffset = 0f,
        shieldOn = shield != ShieldKind.NONE, shieldActiveArc = if (shield == ShieldKind.NONE) 0f else 360f,
        unfoldTime = 0f, upkeep = 0f, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
        shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
        flux = flux, hardFlux = flux, maxFlux = maxFlux, dissipation = 200f, hardFluxDissipationFraction = 0f,
        ventRate = 500f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
        kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
        armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = 1000f, maxHull = 1000f,
        modules = emptyList(), owner = 1, system = null,
    )
    fun wSpec(
        weaponId: String = "", size: Int = 1, kind: DamageKind = DamageKind.KINETIC,
        ammo: Int = -1, maxAmmo: Int = -1, ammoPerSecond: Float = 0f, lessVsShields: Boolean = false,
        mode: FireMode = FireMode.PROJECTILE, cooldown: Float = 0.2f,
    ) = SimWeapon(
        0f, 0f, 0f, 180f, 360f, 0f, 900f, mode, 100f, 0f, kind,
        softFlux = mode == FireMode.BEAM, chargeUp = 0f, burstSize = 1, burstDelay = 0f, burstDuration = 0f, cooldown = cooldown,
        fluxCost = 10f, phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0, disabledFor = 0f,
        ammo = ammo, maxAmmo = maxAmmo, ammoPerSecond = ammoPerSecond, reloadSize = if (ammo >= 0) 1f else 0f,
        speed = 1000f, spread = 0f, conservative = false, noAim = false, missile = null, sustainedDps = 100f,
        size = size, lessVsShields = lessVsShields, weaponId = weaponId, aitAutofire = true,
    )
    val gate = object : org.starficz.combataitweaks.sim.weapons.FluxGate {
        override fun silenced() = false
        override fun affords(cost: Float) = true
        override fun spend(cost: Float) {}
        override fun level() = 0f
        override fun available() = 5000f
    }
    val steps = 5
    val shooterTl = tlAt(steps, 0f, 0f)
    val tgtTl = tlAt(steps, 500f, 0f)

    // 1. Needler / ammo kinetic holds on unshielded cruiser, fires on shielded cruiser, and Large fires on unshielded frigate
    val needler = wSpec(weaponId = "lightneedler", size = 1, kind = DamageKind.KINETIC, ammo = 10, maxAmmo = 10, ammoPerSecond = 1f)
    val heavyNeedler = wSpec(weaponId = "heavyneedler", size = 3, kind = DamageKind.KINETIC, ammo = 10, maxAmmo = 10, ammoPerSecond = 1f)
    val fcBareCruiser = org.starficz.combataitweaks.sim.weapons.FireControl(defShip("BC", HullClass.CRUISER, ShieldKind.NONE), 1, tgtTl)
    val fcShdCruiser = org.starficz.combataitweaks.sim.weapons.FireControl(defShip("SC", HullClass.CRUISER, ShieldKind.OMNI), 1, tgtTl)
    val fcBareFrig = org.starficz.combataitweaks.sim.weapons.FireControl(defShip("BF", HullClass.FRIGATE, ShieldKind.NONE), 1, tgtTl)
    org.starficz.combataitweaks.sim.weapons.Gunnery(
        SimShooter("P", 0, 0f, 0f, 5000f, 200f, 1f, 0f, FloatArray(6) { 1f }, listOf(needler, heavyNeedler)),
        shooterTl, aitDamageRules = true, aitNeedlerFix = true,
    ).step(0, gate, { k -> if (k == 0) fcBareCruiser else fcBareFrig })
    check(fcBareCruiser.hits.isEmpty() && fcBareFrig.hits.isNotEmpty(),
        "aitDamageRules: small needler holds on bare cruiser while large needler fires on bare frigate")

    org.starficz.combataitweaks.sim.weapons.Gunnery(
        SimShooter("P", 0, 0f, 0f, 5000f, 200f, 1f, 0f, FloatArray(6) { 1f }, listOf(needler)),
        shooterTl, aitDamageRules = true, aitNeedlerFix = true,
    ).step(0, gate, { fcShdCruiser })
    check(fcShdCruiser.hits.isNotEmpty(), "aitDamageRules: needler fires on shielded cruiser")

    // 2. Strict USE_LESS_VS_SHIELDS holds even at full regen magazine against shield; Finisher Beam holds against shield
    val blstr = wSpec(weaponId = "voidblaster", kind = DamageKind.ENERGY, ammo = 4, maxAmmo = 4, ammoPerSecond = 0.2f, lessVsShields = true)
    val tach = wSpec(weaponId = "tachyonlance", kind = DamageKind.ENERGY, mode = FireMode.BEAM)
    val fcShd2 = org.starficz.combataitweaks.sim.weapons.FireControl(defShip("S2", HullClass.CRUISER, ShieldKind.OMNI), 1, tgtTl)
    org.starficz.combataitweaks.sim.weapons.Gunnery(
        SimShooter("P", 0, 0f, 0f, 5000f, 200f, 1f, 0f, FloatArray(6) { 1f }, listOf(blstr, tach)),
        shooterTl, aitDamageRules = true, aitStrictLessVsShields = true, aitFinisherBeams = true,
    ).step(0, gate, { fcShd2 })
    check(fcShd2.hits.isEmpty(), "aitDamageRules: strict USE_LESS_VS_SHIELDS & finisher beam hold against raised shield")

    // 3. Phased rule: continuous non-conserving beam fires at phased target; cooldown > 5s weapon holds even at >0.9 flux
    val beam = wSpec(kind = DamageKind.ENERGY, mode = FireMode.BEAM, cooldown = 0f)
    val longCd = wSpec(kind = DamageKind.ENERGY, cooldown = 6f)
    val fcPhasedHigh = org.starficz.combataitweaks.sim.weapons.FireControl(
        defShip("PH", HullClass.CRUISER, ShieldKind.NONE, flux = 4800f, maxFlux = 5000f), 1, tgtTl,
    ).apply { phasedNow = true }
    org.starficz.combataitweaks.sim.weapons.Gunnery(
        SimShooter("P", 0, 0f, 0f, 5000f, 200f, 1f, 0f, FloatArray(6) { 1f }, listOf(beam, longCd)),
        shooterTl, aitDamageRules = true,
    ).run { step(0, gate, { fcPhasedHigh }); step(1, gate, { fcPhasedHigh }) }
    check(fcPhasedHigh.hits.any { it.delivery == Delivery.BEAM } && fcPhasedHigh.hits.none { it.delivery == Delivery.PROJECTILE },
        "aitDamageRules: plain beam fires at phased ship while >5s cooldown gun holds")
}

private fun aitLeadTests() {
    fun tlMove(steps: Int, x0: Float, y0: Float, vx: Float, vy: Float, pf: Float = 0f) = Timeline(steps).apply {
        for (s in 0 until steps) {
            x[s] = x0 + vx * s * org.starficz.combataitweaks.sim.model.DT
            y[s] = y0 + vy * s * org.starficz.combataitweaks.sim.model.DT
            facing[s] = pf
        }
    }
    fun defShip(id: String, shield: ShieldKind = ShieldKind.NONE, r: Float = 50f) = SimDefense(
        shipId = id, hullClass = HullClass.CRUISER, isDrone = false, collisionRadius = r, hitRadius = r, timeMult = 1f,
        shield = shield, shieldArc = if (shield == ShieldKind.NONE) 0f else 360f, shieldOffset = 0f,
        shieldOn = shield != ShieldKind.NONE, shieldActiveArc = if (shield == ShieldKind.NONE) 0f else 360f,
        unfoldTime = 0f, upkeep = 0f, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
        shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
        flux = 0f, hardFlux = 0f, maxFlux = 5000f, dissipation = 200f, hardFluxDissipationFraction = 0f,
        ventRate = 500f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
        kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
        armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = 1000f, maxHull = 1000f,
        modules = emptyList(), owner = 1, system = null,
    )
    fun gunSpec(range: Float = 800f, fadeRange: Float = 300f, speed: Float = 1000f, pd: Boolean = false, fluxCost: Float = 100f) = SimWeapon(
        0f, 0f, 0f, 180f, 360f, 0f, range, FireMode.PROJECTILE, 100f, 0f, DamageKind.KINETIC,
        softFlux = true, chargeUp = 0f, burstSize = 1, burstDelay = 0f, burstDuration = 0f, cooldown = 0.2f,
        fluxCost = fluxCost, phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0, disabledFor = 0f,
        ammo = -1, maxAmmo = -1, ammoPerSecond = 0f, reloadSize = 0f, speed = speed, spread = 0f,
        conservative = false, noAim = false, missile = null, sustainedDps = 500f, pd = pd,
        fadeRange = fadeRange, aitAutofire = true,
    )

    val steps = 10
    val shooterTl = tlMove(steps, 0f, 0f, 0f, 0f)
    // 1. Exact quadratic lead on a fast crossing target (accurate gunner: aimAccuracy=1f)
    val crossingTl = tlMove(steps, 600f, 0f, 0f, 400f)
    val fcCross = org.starficz.combataitweaks.sim.weapons.FireControl(defShip("C"), 1, crossingTl)
    val shLead = SimShooter("P", 0, 0f, 0f, 5000f, 200f, 1f, 0f, FloatArray(6) { 1f }, listOf(gunSpec()), aimAccuracy = 1f)
    val gAit = org.starficz.combataitweaks.sim.weapons.Gunnery(shLead, shooterTl, aitLead = true, hasShield = false)
    gAit.prepareSink(fcCross, 0, 0f, 0f)
    gAit.leadFor(0, shLead.weapons[0], 0f, 0f)
    // Exact t for P=(600,0), V=(0,400), speed=1000: sqrt(600^2 + (400t)^2) = 1000t -> 840000t^2 = 360000 -> t = 0.65465s -> y = 261.86
    near(gAit.leadY, 261.86f, 2f, "aitLead: exact quadratic intercept leads fast crossing target accurately")

    // 2. isHitInRange: unshielded allows fadeRange * 0.33f (800 + 99 = 899); shielded caps at w.range (800)
    // Center at 900 with radius 50 -> hit surface at 850 (> 800, <= 899)
    val farTl = tlMove(steps, 900f, 0f, 0f, 0f)
    val fcNoShield = org.starficz.combataitweaks.sim.weapons.FireControl(defShip("U", ShieldKind.NONE, 50f), 1, farTl)
    val fcShielded = org.starficz.combataitweaks.sim.weapons.FireControl(defShip("S", ShieldKind.OMNI, 50f), 1, farTl)
    val freeGate = object : org.starficz.combataitweaks.sim.weapons.FluxGate {
        override fun silenced() = false
        override fun affords(cost: Float) = true
        override fun spend(cost: Float) {}
        override fun level() = 0f
        override fun available() = 5000f
    }
    val gNoShield = org.starficz.combataitweaks.sim.weapons.Gunnery(shLead, shooterTl, aitLead = true, hasShield = false)
    gNoShield.step(0, freeGate, { fcNoShield })
    check(fcNoShield.hits.isNotEmpty(), "aitLead: non-conserving gun fires into fadeRange*0.33 against unshielded ship")
    val gShieldedTgt = org.starficz.combataitweaks.sim.weapons.Gunnery(shLead, shooterTl, aitLead = true, hasShield = false)
    gShieldedTgt.step(0, freeGate, { fcShielded })
    check(fcShielded.hits.isEmpty(), "aitLead: holds fire beyond weapon.range against raised shield")

    // 3. holdFireIfOverfluxed: 0.93 flux blocks non-PD weapon on shielded ship, allows PD or shieldless ship
    val nearTl = tlMove(steps, 500f, 0f, 0f, 0f)
    val highFluxGate = object : org.starficz.combataitweaks.sim.weapons.FluxGate {
        override fun silenced() = false
        override fun affords(cost: Float) = true
        override fun spend(cost: Float) {}
        override fun level() = 0.92f
        override fun available() = 400f
    }
    val shTwo = SimShooter("P", 0, 0f, 0f, 5000f, 200f, 1f, 0f, FloatArray(6) { 1f },
        listOf(gunSpec(pd = false, fluxCost = 100f), gunSpec(pd = true, fluxCost = 100f)), aimAccuracy = 1f)
    val fcMain = org.starficz.combataitweaks.sim.weapons.FireControl(defShip("M", ShieldKind.NONE, 50f), 1, nearTl)
    val fcPd = org.starficz.combataitweaks.sim.weapons.FireControl(defShip("P", ShieldKind.NONE, 50f), 1, nearTl)
    val gOverfluxShielded = org.starficz.combataitweaks.sim.weapons.Gunnery(shTwo, shooterTl, aitLead = true, hasShield = true)
    gOverfluxShielded.step(0, highFluxGate, { k -> if (k == 0) fcMain else fcPd })
    check(fcMain.hits.isEmpty() && fcPd.hits.isNotEmpty(), "aitLead: 0.93 overflux holds non-PD on shielded ship but allows PD")

    val fcUnshieldedShooter = org.starficz.combataitweaks.sim.weapons.FireControl(defShip("M2", ShieldKind.NONE, 50f), 1, nearTl)
    val gOverfluxNoShield = org.starficz.combataitweaks.sim.weapons.Gunnery(shTwo, shooterTl, aitLead = true, hasShield = false)
    gOverfluxNoShield.step(0, highFluxGate, { k -> if (k == 0) fcUnshieldedShooter else null })
    check(fcUnshieldedShooter.hits.isNotEmpty(), "aitLead: shieldless shooter is exempt from 0.93 overflux hold")
}

private fun aitTargetTests() {
    fun tlAt(steps: Int, px: Float, py: Float, pf: Float = 0f) = Timeline(steps).apply {
        java.util.Arrays.fill(x, px); java.util.Arrays.fill(y, py); java.util.Arrays.fill(facing, pf)
    }
    fun defOf(id: String, hc: HullClass, r: Float = 50f) = SimDefense(
        shipId = id, hullClass = hc, isDrone = hc == HullClass.FIGHTER, collisionRadius = r, hitRadius = r, timeMult = 1f,
        shield = ShieldKind.NONE, shieldArc = 0f, shieldOffset = 0f, shieldOn = false, shieldActiveArc = 0f,
        unfoldTime = 0f, upkeep = 0f, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
        shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
        flux = 0f, hardFlux = 0f, maxFlux = 5000f, dissipation = 200f, hardFluxDissipationFraction = 0f,
        ventRate = 500f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
        kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
        armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = 1000f, maxHull = 1000f,
        modules = emptyList(), owner = 1, system = null,
    )
    fun aitGun(
        arc: Float = 180f, hardpoint: Boolean = false, strike: Boolean = false, range: Float = 900f,
    ) = SimWeapon(
        0f, 0f, 0f, arc, 180f, 0f, range, FireMode.PROJECTILE, 100f, 0f, DamageKind.KINETIC,
        softFlux = true, chargeUp = 0f, burstSize = 1, burstDelay = 0f, burstDuration = 0f, cooldown = 2f,
        fluxCost = 10f, phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0, disabledFor = 0f,
        ammo = -1, maxAmmo = -1, ammoPerSecond = 0f, reloadSize = 0f, speed = 1000f, spread = 2f,
        conservative = false, noAim = false, missile = null, sustainedDps = 50f,
        strike = strike, vsFrigates = false, hardpoint = hardpoint, aitAutofire = true,
    )
    val gate = object : org.starficz.combataitweaks.sim.weapons.FluxGate {
        override fun silenced() = false
        override fun affords(cost: Float) = true
        override fun spend(cost: Float) {}
        override fun level() = 0f
        override fun available() = 1000f
    }
    val steps = 20
    val shooterTl = tlAt(steps, 0f, 0f, 0f)

    // 1. shipTarget wins over priority, and changing shipTarget switches off current within 0.5s
    val sh1 = SimShooter("P", 0, 0f, 0f, 5000f, 200f, 1f, 0f, FloatArray(6) { 1f }, listOf(aitGun()))
    val fcA = org.starficz.combataitweaks.sim.weapons.FireControl(defOf("A", HullClass.CRUISER), 1, tlAt(steps, 500f, 80f))
    val fcB = org.starficz.combataitweaks.sim.weapons.FireControl(defOf("B", HullClass.CRUISER), 1, tlAt(steps, 500f, -80f))
    val v1 = org.starficz.combataitweaks.sim.weapons.Volley(sh1, shooterTl, listOf(fcA, fcB), 0, aitTargets = true)
    v1.priority = 1
    v1.step(0, gate)
    check(v1.targetOf(0) == 0, "aitTargets: prefers shipTarget (0) over priority (1)")
    v1.shipTarget = 1; v1.priority = 0
    for (i in 1..12) v1.step(i, gate)
    check(v1.targetOf(0) == 1, "aitTargets: switches off current (0) onto new shipTarget (1)")

    // 2. STRIKE weapon targets FRIGATE under aitTargets = true, skips under aitTargets = false
    val shStrike = SimShooter("P", 0, 0f, 0f, 5000f, 200f, 1f, 0f, FloatArray(6) { 1f }, listOf(aitGun(strike = true)))
    val fcFrig = org.starficz.combataitweaks.sim.weapons.FireControl(defOf("F", HullClass.FRIGATE, 40f), 1, tlAt(steps, 500f, 0f))
    val vStrikeVan = org.starficz.combataitweaks.sim.weapons.Volley(shStrike, shooterTl, listOf(fcFrig), -1, aitTargets = false)
    vStrikeVan.step(0, gate)
    check(vStrikeVan.targetOf(0) == -1, "aitTargets off: STRIKE skips FRIGATE")
    val vStrikeAit = org.starficz.combataitweaks.sim.weapons.Volley(shStrike, shooterTl, listOf(fcFrig), -1, aitTargets = true)
    vStrikeAit.step(0, gate)
    check(vStrikeAit.targetOf(0) == 0, "aitTargets on: STRIKE engages FRIGATE")

    // 3. Hardpoint accepts off-arc shipTarget under aitTargets = true
    val shHp = SimShooter("P", 0, 0f, 0f, 5000f, 200f, 1f, 0f, FloatArray(6) { 1f }, listOf(aitGun(arc = 10f, hardpoint = true)))
    val fcSide = org.starficz.combataitweaks.sim.weapons.FireControl(defOf("S", HullClass.CRUISER), 1, tlAt(steps, 0f, 500f))
    val vHpVan = org.starficz.combataitweaks.sim.weapons.Volley(shHp, shooterTl, listOf(fcSide), 0, aitTargets = false)
    vHpVan.step(0, gate)
    check(vHpVan.targetOf(0) == -1, "aitTargets off: narrow hardpoint rejects off-arc shipTarget")
    val vHpAit = org.starficz.combataitweaks.sim.weapons.Volley(shHp, shooterTl, listOf(fcSide), 0, aitTargets = true)
    vHpAit.step(0, gate)
    check(vHpAit.targetOf(0) == 0, "aitTargets on: hardpoint accepts off-arc shipTarget")

    // 4. Non-PD weapon prefers an in-range ship even when a fighter is much closer and straight ahead
    val shTier = SimShooter("P", 0, 0f, 0f, 5000f, 200f, 1f, 0f, FloatArray(6) { 1f }, listOf(aitGun(arc = 360f)))
    val fcFtr = org.starficz.combataitweaks.sim.weapons.FireControl(defOf("FTR", HullClass.FIGHTER, 20f), 1, tlAt(steps, 200f, 0f))
    val fcShip = org.starficz.combataitweaks.sim.weapons.FireControl(defOf("CRU", HullClass.CRUISER, 60f), 1, tlAt(steps, -600f, 0f))
    val vTier = org.starficz.combataitweaks.sim.weapons.Volley(shTier, shooterTl, listOf(fcFtr, fcShip), -1, aitTargets = true)
    vTier.step(0, gate)
    check(vTier.targetOf(0) == 1, "aitTargets: non-PD prefers in-range ship (1) over closer fighter (0)")
}

private fun aitFacingTests() {
    val rightBroadside = SimWeapon(
        0f, 0f, -90f, 30f, 30f, -90f, 900f, FireMode.PROJECTILE, 300f, 0f, DamageKind.KINETIC,
        softFlux = true, chargeUp = 0f, burstSize = 1, burstDelay = 0f, burstDuration = 0f, cooldown = 1f,
        fluxCost = 100f, phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0, disabledFor = 0f,
        ammo = -1, maxAmmo = -1, ammoPerSecond = 0f, reloadSize = 0f, speed = 1000f, spread = 2f,
        conservative = false, noAim = false, missile = null, sustainedDps = 300f, hardpoint = false, group = 0,
    )
    val grpRight = org.starficz.combataitweaks.sim.vanilla.AitWeaponGroup(listOf(rightBroadside), -75f, 900f)
    // Target straight ahead at +x (bearing 0): putting right-side weapon (-75 local) on target -> ship faces +75 deg
    val fStationary = org.starficz.combataitweaks.sim.vanilla.computeAitGroupFacing(
        0f, 0f, 0f, 0f, 1.5f, 500f, 0f, 0f, 0f, 50f, grpRight,
    )
    near(org.starficz.combataitweaks.sim.shortestRotation(75f, fStationary), 0f, 16f,
        "aitFacing: right broadside turns ship ~+75 deg so broadside bears on target")

    // Stationary hardpoint nose gun against a target moving +y -> leads forward into +y
    val noseGun = SimWeapon(
        0f, 0f, 0f, 0f, 0f, 0f, 900f, FireMode.PROJECTILE, 300f, 0f, DamageKind.KINETIC,
        softFlux = true, chargeUp = 0f, burstSize = 1, burstDelay = 0f, burstDuration = 0f, cooldown = 1f,
        fluxCost = 100f, phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0, disabledFor = 0f,
        ammo = -1, maxAmmo = -1, ammoPerSecond = 0f, reloadSize = 0f, speed = 1000f, spread = 2f,
        conservative = false, noAim = false, missile = null, sustainedDps = 300f, hardpoint = true, group = 0,
    )
    val grpNose = org.starficz.combataitweaks.sim.vanilla.AitWeaponGroup(listOf(noseGun), 0f, 900f)
    val fLead = org.starficz.combataitweaks.sim.vanilla.computeAitGroupFacing(
        0f, 0f, 0f, 0f, 1f, 500f, 0f, 0f, 200f, 20f, grpNose,
    )
    check(fLead > 3f && fLead < 25f, "aitFacing: hardpoint nose gun leads moving target (facing=${"%.1f".format(fLead)})")
}

private fun aitGroupTests() {
    val gun = SimWeapon(
        0f, 0f, 0f, 90f, 40f, 0f, 700f, FireMode.PROJECTILE, 100f, 0f, DamageKind.KINETIC,
        softFlux = true, chargeUp = 0f, burstSize = 1, burstDelay = 0f, burstDuration = 0f, cooldown = 1f,
        fluxCost = 200f, phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0, disabledFor = 0f,
        ammo = -1, maxAmmo = -1, ammoPerSecond = 0f, reloadSize = 0f, speed = 800f, spread = 2f,
        conservative = false, noAim = false, missile = null, sustainedDps = 100f, group = 0,
    )
    val mslInfo = MissileInfo(400f, 200f, 60f, 60f, 100f, 5f, 5f, 0.5f, 0.1f, false, false, false, 0f, null, null, 100f, 10f)
    val limitedMissile = SimWeapon(
        0f, 0f, 0f, 90f, 0f, 0f, 800f, FireMode.PROJECTILE, 500f, 0f, DamageKind.HIGH_EXPLOSIVE,
        softFlux = true, chargeUp = 0f, burstSize = 1, burstDelay = 0f, burstDuration = 0f, cooldown = 2f,
        fluxCost = 0f, phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0, disabledFor = 0f,
        ammo = 4, maxAmmo = 4, ammoPerSecond = 0f, reloadSize = 0f, speed = 400f, spread = 0f,
        conservative = true, noAim = false, missile = mslInfo, sustainedDps = 250f, group = 1,
    )
    val pdMissile = SimWeapon(
        0f, 0f, 0f, 90f, 0f, 0f, 800f, FireMode.PROJECTILE, 100f, 0f, DamageKind.HIGH_EXPLOSIVE,
        softFlux = true, chargeUp = 0f, burstSize = 1, burstDelay = 0f, burstDuration = 0f, cooldown = 2f,
        fluxCost = 0f, phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0, disabledFor = 0f,
        ammo = 4, maxAmmo = 4, ammoPerSecond = 0f, reloadSize = 0f, speed = 400f, spread = 0f,
        conservative = true, noAim = false, missile = mslInfo, sustainedDps = 50f, pd = true, group = 2,
    )
    val gate = object : org.starficz.combataitweaks.sim.weapons.FluxGate {
        override fun silenced() = false
        override fun affords(cost: Float) = true
        override fun spend(cost: Float) {}
        override fun level() = 0.99f
        override fun available() = 10f
    }
    val ws = listOf(gun, limitedMissile, pdMissile)
    val enabled = BooleanArray(ws.size)
    org.starficz.combataitweaks.sim.weapons.FireDiscipline(HullClass.CRUISER, 200f, 0f, aitGroups = true)
        .toggle(ws, gate, HullClass.CRUISER, enabled, noFlux = true)
    check(enabled[0] && !enabled[1] && enabled[2],
        "aitGroups: gun stays ON even at high flux/noFlux, limited non-PD missile stays OFF, PD missile ON")

    val sh = SimShooter("S", 0, 0f, 0f, 5000f, 200f, 1f, 0f, FloatArray(6) { 1f }, ws)
    val tl = Timeline(10)
    val vAit = org.starficz.combataitweaks.sim.weapons.Volley(
        sh, tl, emptyList(), -1,
        org.starficz.combataitweaks.sim.weapons.FireDiscipline(HullClass.CRUISER, 200f, 0f, aitGroups = true),
    )
    val manual = vAit.manualNow(0)
    check(manual != null && manual.size == 1 && manual[0] == 1,
        "aitGroups: manualNow returns only the non-autofire limited missile group")
}

private fun aitSnapshotRoundTripTests() {
    val p = ship("P", owner = 0)
    val e = ship("E", owner = 1, x = 500f)
    val weapon = SimWeapon(
        0f, 0f, 0f, 90f, 40f, 0f, 700f, FireMode.PROJECTILE, 100f, 0f, DamageKind.KINETIC,
        softFlux = true, chargeUp = 0f, burstSize = 1, burstDelay = 0f, burstDuration = 0f, cooldown = 1f,
        fluxCost = 50f, phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0, disabledFor = 0f,
        ammo = -1, maxAmmo = -1, ammoPerSecond = 0f, reloadSize = 0f, speed = 800f, spread = 2f,
        conservative = false, noAim = false, missile = null, sustainedDps = 100f, aitAutofire = true,
    )
    val shooter = SimShooter("P", 0, 0f, 0f, 5000f, 200f, 1f, 0f, FloatArray(6) { 1f }, listOf(weapon))
    val def = SimDefense(
        shipId = "P", hullClass = HullClass.FRIGATE, isDrone = false, collisionRadius = 50f, hitRadius = 50f, timeMult = 1f,
        shield = ShieldKind.OMNI, shieldArc = 360f, shieldOffset = 0f, shieldOn = true, shieldActiveArc = 360f,
        unfoldTime = 0.5f, upkeep = 0f, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
        shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
        flux = 0f, hardFlux = 0f, maxFlux = 5000f, dissipation = 200f, hardFluxDissipationFraction = 0f,
        ventRate = 500f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
        kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
        armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = 1000f, maxHull = 1000f,
        modules = emptyList(), owner = 0, system = null,
    )
    val vi = VanillaInfo(
        personality = "aggressive", recklessMode = false, weapons = emptyList(), threatRange = 700f,
        projectileSpeed = 800f, automated = false, flags = emptyList(),
        aitShipAi = "ext", aitHef = true, aitHullmods = listOf("aitweaks_custom_ship_ai"),
    )
    val snap = Snapshot(
        time = 10f, ships = listOf(p, e), params = SimParams(20),
        targetingRadius = emptyMap(), ownTargetRadius = emptyMap(),
        inputs = DamageInputs(listOf(shooter), emptyList(), emptyList(), mapOf("P" to def, "E" to def), DamageRules()),
        cat = setOf("P"), vanilla = mapOf("P" to vi),
        aitSettings = mapOf("aitweaks_enable_fleet_cohesion_ai" to "true", "aitweaks_staggered_fire_threshold" to "4.5"),
    )
    val decoded = Snapshot.decode(snap.encode())
    val dv = decoded.vanilla["P"]!!
    check(dv.aitShipAi == "ext" && dv.aitHef && dv.aitHullmods == listOf("aitweaks_custom_ship_ai"),
        "ait snapshot: VanillaInfo AIT fields round-trip")
    check(decoded.inputs.shooters.first().weapons.first().aitAutofire,
        "ait snapshot: SimWeapon.aitAutofire round-trips")
    check(decoded.aitSettings["aitweaks_staggered_fire_threshold"] == "4.5" &&
        decoded.aitSettings["aitweaks_enable_fleet_cohesion_ai"] == "true",
        "ait snapshot: Snapshot.aitSettings round-trips")

    // omitting all AIT keys (older snapshots) decodes safely to defaults
    val legacyJson = snap.encode()
        .replace(Regex(""","aitSettings":\{[^}]*\}"""), "")
        .replace(""","aitShipAi":"ext","aitHef":true,"aitHullmods":["aitweaks_custom_ship_ai"]""", "")
        .replace(""","aitAutofire":true""", "")
    val legacy = Snapshot.decode(legacyJson)
    val lv = legacy.vanilla["P"]!!
    check(lv.aitShipAi == "" && !lv.aitHef && lv.aitHullmods.isEmpty() &&
        !legacy.inputs.shooters.first().weapons.first().aitAutofire && legacy.aitSettings.isEmpty(),
        "ait snapshot: missing AIT keys default cleanly")
}

private fun turretRateTests() {
    // a turret: its rate while cycling, 5x idle capped at 360
    near(TurretRate.steady(30f, false, false, false), 30f, 1e-4f, "turret rate: a turret cycles at its rate")
    near(TurretRate.idle(30f, false, false, false), 150f, 1e-4f, "turret rate: an idle turret turns 5x")
    near(TurretRate.idle(100f, false, false, false), 360f, 1e-4f, "turret rate: the idle boost caps at 360")
    near(TurretRate.idle(400f, false, false, false), 360f, 1e-4f, "turret rate: the cap holds even under the base rate")
    near(TurretRate.idle(30f, false, false, true), 30f, 1e-4f, "turret rate: NO_TURN_RATE_BOOST_WHEN_IDLE: no idle boost")
    // a hardpoint: a quarter, idle or not
    near(TurretRate.steady(40f, false, true, false), 10f, 1e-4f, "turret rate: a hardpoint turns at a quarter")
    near(TurretRate.idle(40f, false, true, false), 10f, 1e-4f, "turret rate: a hardpoint gets no idle boost")
    // a locked missile hardpoint doesn't turn
    near(TurretRate.steady(40f, true, true, false), 0f, 1e-4f, "turret rate: a missile hardpoint doesn't turn")
    near(TurretRate.idle(40f, true, true, false), 0f, 1e-4f, "turret rate: a missile hardpoint doesn't turn idle")
    // the rate now: idle unless cycling; older snapshots (idle 0): one rate
    near(TurretRate.now(30f, 150f, false), 150f, 1e-4f, "turret rate: not cycling, the idle rate")
    near(TurretRate.now(30f, 150f, true), 30f, 1e-4f, "turret rate: cycling, the steady rate")
    near(TurretRate.now(150f, 0f, false), 150f, 1e-4f, "turret rate: older snapshots keep their one rate")
}

private fun collisionRuleTests() {
    // the autofire hold (P.java:494-502): every class but the six it leaves out
    for (c in listOf("PROJECTILE_FF", "MISSILE_FF", "RAY", "HITS_SHIPS_AND_ASTEROIDS", "HITS_SHIPS_ONLY_FF"))
        check(CollisionRules.holdsForAllies(c), "collision: the friendly-fire hold applies to $c")
    for (c in listOf("RAY_FIGHTER", "PROJECTILE_FIGHTER", "MISSILE_NO_FF", "PROJECTILE_NO_FF", "HITS_SHIPS_ONLY_NO_FF", "NONE"))
        check(!CollisionRules.holdsForAllies(c), "collision: the friendly-fire hold leaves out $c")
    check(CollisionRules.holdsForAllies(null), "collision: an unknown class holds (as older snapshots)")
    // the collision table's any-owner rows with SHIP: beams and torpedoes hit allies, NO_FF and fighter shots don't
    for (c in listOf("PROJECTILE_FF", "MISSILE_FF", "RAY", "HITS_SHIPS_AND_ASTEROIDS", "HITS_SHIPS_ONLY_FF"))
        check(CollisionRules.hitsAllies(c), "collision: $c hits allies")
    for (c in listOf("RAY_FIGHTER", "PROJECTILE_FIGHTER", "MISSILE_NO_FF", "PROJECTILE_NO_FF", "HITS_SHIPS_ONLY_NO_FF", "NONE"))
        check(!CollisionRules.hitsAllies(c), "collision: $c passes through allies")
    check(!CollisionRules.hitsAllies(null), "collision: an unknown class doesn't hit allies")
}
