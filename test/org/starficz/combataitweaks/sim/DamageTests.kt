package org.starficz.combataitweaks.sim

import org.starficz.combataitweaks.decide.MoveRule
import org.starficz.combataitweaks.decide.ShieldInputs
import org.starficz.combataitweaks.decide.ShieldRule
import org.starficz.combataitweaks.decide.Trade
import kotlin.math.abs
import kotlin.math.max

// Unit tests for the damage half of `sim` (plan §10, armor and damage rows). Hand values are worked out in comments.

private val rules = DamageRules()

/** A 10 x 10 grid of 10-unit cells centred on the ship, every cell at rating / 15 (vanilla's full cell). */
private fun armorInfo(rating: Float = 150f, filled: Float = rating / 15f, w: Int = 10, h: Int = 10) = ArmorInfo(
    width = w, height = h, cells = FloatArray(w * h) { filled }, rating = rating,
    originX = -w * 5f, originY = -h * 5f, axisIX = 10f, axisIY = 0f, axisJX = 0f, axisJY = 10f,
    armorDamageTakenMult = 1f, kineticArmorDamageTakenMult = 1f, effectiveArmorBonus = Bonus.NONE,
    minArmorFraction = 0.05f, maxArmorDamageReduction = 0.85f, hullDamageTakenMult = 1f,
)

/** A square ship +-40 around its centre. */
private val squareBounds = floatArrayOf(40f, -40f, 40f, 40f, 40f, 40f, -40f, 40f, -40f, 40f, -40f, -40f, -40f, -40f, 40f, -40f)

private fun defense(
    shield: ShieldKind = ShieldKind.FRONT, arc: Float = 90f, shieldOn: Boolean = true, unfoldTime: Float = 0.5f,
    flux: Float = 0f, hard: Float = 0f, maxFlux: Float = 1000f, dissipation: Float = 100f, ventRate: Float = 250f,
    venting: Boolean = false, overload: Float = 0f, upkeep: Float = 0f, armor: ArmorInfo? = armorInfo(),
    hull: Float = 1000f, hullClass: HullClass = HullClass.FRIGATE, modules: List<SimDefense> = emptyList(),
    id: String = "P", radius: Float = 50f, owner: Int = 0, system: DefenseSystem? = null,
    laneCells: IntArray = IntArray(0),
) = SimDefense(
    shipId = id, hullClass = hullClass, isDrone = false, collisionRadius = radius, hitRadius = radius, timeMult = 1f,
    shield = shield, shieldArc = arc, shieldOffset = 0f, shieldOn = shieldOn, shieldActiveArc = if (shieldOn) arc else 0f,
    unfoldTime = unfoldTime, upkeep = upkeep, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
    shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
    flux = flux, hardFlux = hard, maxFlux = maxFlux, dissipation = dissipation, hardFluxDissipationFraction = 0f,
    ventRate = ventRate, isVenting = venting, overloadLeft = overload, overloadTimeMod = Bonus.NONE,
    kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
    armor = armor, rayCells = DefenseResolver.rayCells(armor, squareBounds, 40f), hull = hull, maxHull = hull,
    modules = modules, owner = owner, system = system, laneCells = laneCells,
)

private fun still(steps: Int = 200, x: Float = 0f, y: Float = 0f, facing: Float = 0f) = Timeline(steps).apply {
    for (i in 0 until steps) { this.x[i] = x; this.y[i] = y; this.facing[i] = facing }
}

private fun hit(
    time: Float, damage: Float, kind: DamageKind, fromX: Float = 500f, fromY: Float = 0f,
    delivery: Delivery = Delivery.PROJECTILE, soft: Boolean = false, conservative: Boolean = false,
    strength: Float = damage,
) = Hit(time, damage, strength, 0f, kind, delivery, soft, conservative, fromX, fromY, "E")

private fun resolve(
    def: SimDefense, hits: List<Hit>, plan: ShieldPlan = ShieldPlan.NORMAL, steps: Int = 200,
    systemWorstCase: Boolean = false, ownFire: ((Int, FluxGate) -> Unit)? = null,
) = DefenseResolver(def, rules, still(steps), FloatArray(steps) { Float.NaN }, emptyMap(), systemWorstCase = systemWorstCase)
    .resolve(hits.sortedBy { it.time }, plan, ownFire)

/** Systems on at the snapshot on the defending ship (plan §11b): effect window, restrictions, flux. */
private fun defenseSystems() {
    // a damper: armor and hull damage x0.33 for 3.25 s more, 0.25 of it charge-down; no shield, vent or firing
    val damper = DefenseSystem(onLeft = 3.25f, chargeDown = 0.25f, shieldDamageTakenMult = 1f,
        armorDamageTakenMult = 0.33f, hullDamageTakenMult = 0.33f, upkeep = 0f,
        noShield = true, noVent = true, noFiring = true)
    // no shield and no armor: an energy hit of 100 goes straight to hull x the hull damage-taken mult
    val bare = defense(shield = ShieldKind.NONE, armor = null, system = damper)
    fun lost(time: Float, worst: Boolean = false) =
        resolve(bare, listOf(hit(time, 100f, DamageKind.ENERGY)), systemWorstCase = worst).hullLost.last()
    near(lost(1f), 33f, 0.01f, "defense system: its effect counts while it is on")
    near(lost(3.1f), 100f, 0.01f, "defense system: the protected ship doesn't count on its charge-down")
    near(lost(3.1f, worst = true), 33f, 0.01f, "defense system: an enemy's counts to the end (worst case)")
    near(lost(4f), 100f, 0.01f, "defense system: no effect once it ends")
    // with armor: the grid's armor and hull mults are the system's
    val armored = defense(shield = ShieldKind.NONE, system = damper)
    val plainArmor = defense(shield = ShieldKind.NONE)
    val withSys = resolve(armored, listOf(hit(1f, 400f, DamageKind.ENERGY))).armorLost.last()
    val without = resolve(plainArmor, listOf(hit(1f, 400f, DamageKind.ENERGY))).armorLost.last()
    check(withSys < without * 0.5f, "defense system: armor takes less under the damper") { "$withSys vs $without" }

    // the shield is blocked while the system is on, and unfolds from nothing after it (0.5 s unfold)
    val shielded = defense(shieldOn = false, system = DefenseSystem(onLeft = 2f, chargeDown = 0f,
        shieldDamageTakenMult = 1f, armorDamageTakenMult = 1f, hullDamageTakenMult = 1f, upkeep = 0f, noShield = true))
    val early = resolve(shielded, listOf(hit(1f, 100f, DamageKind.ENERGY)))
    near(early.flux[early.at(1.05f)], 0f, 0.01f, "defense system: no shield while it forbids one")
    check(early.armorLost.last() > 0f, "defense system: the hit lands on armor instead")
    val late = resolve(shielded, listOf(hit(2.8f, 100f, DamageKind.ENERGY)))
    check(late.armorLost.last() == 0f && late.flux[late.at(3f)] > 50f, "defense system: the shield is back after it") {
        "armor ${late.armorLost.last()} flux ${late.flux[late.at(3f)]}"
    }

    // a vent ordered under a no-vent system starts when the system ends: 500 flux, dissipation 100, vent 250
    val noVent = DefenseSystem(onLeft = 1f, chargeDown = 0f, shieldDamageTakenMult = 1f, armorDamageTakenMult = 1f,
        hullDamageTakenMult = 1f, upkeep = 0f, noVent = true)
    val held = resolve(defense(flux = 500f, system = noVent), emptyList(), ShieldPlan.VENT_NOW)
    near(held.flux[held.at(1f)], 400f, 1f, "defense system: dissipation only until it allows the vent")
    near(held.flux[held.at(2f)], 150f, 13f, "defense system: then the vent")
    val free = resolve(defense(flux = 500f), emptyList(), ShieldPlan.VENT_NOW)
    near(free.flux[free.at(1f)], 250f, 1f, "defense system: without it the vent starts at once")
    check(held.shieldUp.none { it }, "defense system: no shield while the vent waits")

    // a fortress-like toggle: shield damage x0.1, no upkeep (the plain shield's upkeep is 50)
    val fortress = DefenseSystem(onLeft = Float.MAX_VALUE, chargeDown = 1.5f, shieldDamageTakenMult = 0.1f,
        armorDamageTakenMult = 1f, hullDamageTakenMult = 1f, upkeep = 0f, noFiring = true)
    val fort = resolve(defense(upkeep = 50f, dissipation = 0f, system = fortress), listOf(hit(1f, 100f, DamageKind.ENERGY)))
    near(fort.shieldFlux.last(), 10f, 0.01f, "defense system: the shield takes the system's mult")
    near(fort.flux.last(), 10f, 0.01f, "defense system: the system's upkeep replaces the shield's")

    // the system's own flux while on: 50 hard flux per second for 2 s
    val costly = DefenseSystem(onLeft = 2f, chargeDown = 0f, shieldDamageTakenMult = 1f, armorDamageTakenMult = 1f,
        hullDamageTakenMult = 1f, upkeep = 0f, fluxPerSecond = 50f, hardFlux = true)
    val cost = resolve(defense(shield = ShieldKind.NONE, dissipation = 0f, system = costly), emptyList())
    near(cost.flux.last(), 100f, 1f, "defense system: its flux per second while on")
    near(cost.hardFlux.last(), 100f, 1f, "defense system: hard flux when the spec says so")

    // no firing while a no-firing system is on (the damper: 3.25 s = 65 steps)
    var firing = 0
    resolve(defense(system = damper), emptyList(), ownFire = { _, gate -> if (!gate.silenced()) firing++ })
    check(abs(firing - (200 - 65)) <= 1, "defense system: the ship's own weapons are silenced while it is on") { "$firing" }

    // a planned use (+DEFENSE): the effect only after its charge-up (0.25 s here), for the protected ship
    val planned = damper.let { DefenseSystem(3.5f, 0.25f, 1f, 0.33f, 0.33f, 0f, noShield = true, noVent = true,
        noFiring = true, effectFrom = 0.25f) }
    fun plannedLost(time: Float, worst: Boolean = false) = DefenseResolver(defense(shield = ShieldKind.NONE, armor = null),
        rules, still(200), FloatArray(200) { Float.NaN }, emptyMap(), systemWorstCase = worst, ownSystem = SystemPlan(planned))
        .resolve(listOf(hit(time, 100f, DamageKind.ENERGY)), ShieldPlan.NORMAL).hullLost.last()
    near(plannedLost(0.1f), 100f, 0.01f, "defense system: a planned use protects only after its charge-up")
    near(plannedLost(0.1f, worst = true), 33f, 0.01f, "defense system: an enemy's from the start (worst case)")
    near(plannedLost(1f), 33f, 0.01f, "defense system: the branch's planned use replaces the captured system")
    // a branch keeping it off: SystemPlan(null) drops a captured system
    val dropped = DefenseResolver(bare, rules, still(200), FloatArray(200) { Float.NaN }, emptyMap(), ownSystem = SystemPlan(null))
        .resolve(listOf(hit(1f, 100f, DamageKind.ENERGY)), ShieldPlan.NORMAL).hullLost.last()
    near(dropped, 100f, 0.01f, "defense system: a branch without it leaves out the captured one")
    // turning a toggle off now: its restrictions last its charge-down, its effect none (protected ship)
    val turningOff = fortress.endingIn(1.5f)
    val off = resolve(defense(upkeep = 50f, dissipation = 0f, system = turningOff), listOf(hit(1f, 100f, DamageKind.ENERGY)))
    near(off.shieldFlux.last(), 100f, 0.01f, "defense system: a toggle turning off protects no more")
}

private fun gun(
    damage: Float = 100f, range: Float = 800f, arc: Float = 30f, cooldown: Float = 1f, burst: Int = 1,
    burstDelay: Float = 0.1f, fluxCost: Float = 0f, ammo: Int = -1, mode: FireMode = FireMode.PROJECTILE,
    speed: Float = 1000f, chargeUp: Float = 0f, burstDuration: Float = 0f, conservative: Boolean = false,
    missile: MissileInfo? = null, noAim: Boolean = false, boost: WeaponBoost? = null,
) = SimWeapon(
    mountX = 0f, mountY = 0f, slotAngle = 0f, arc = arc, turnRate = 90f, angle = 0f, range = range, mode = mode,
    damage = damage, emp = 0f, kind = DamageKind.ENERGY, softFlux = mode != FireMode.PROJECTILE && missile == null,
    chargeUp = chargeUp, burstSize = burst, burstDelay = burstDelay, burstDuration = burstDuration,
    cooldown = cooldown, fluxCost = fluxCost, phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0,
    disabledFor = 0f, ammo = ammo, maxAmmo = ammo.coerceAtLeast(0), ammoPerSecond = 0f, reloadSize = 0f,
    speed = speed, spread = 0f, conservative = conservative, noAim = noAim, missile = missile, sustainedDps = damage,
    boost = boost,
)

private fun shooter(
    vararg weapons: SimWeapon, flux: Float = 0f, maxFlux: Float = 10000f, dissipation: Float = 100f,
    silence: Float = 0f, id: String = "E", system: ShooterSystem? = null,
) = SimShooter(id, 1, flux, 0f, maxFlux, dissipation, 1f, silence, FloatArray(6) { 1f }, weapons.toList(), system = system)

/** Fires one shooter sitting at (x, 0) facing the protected ship at the origin, for [steps] steps. */
private fun fireAt(s: SimShooter, x: Float = 600f, steps: Int = 400, def: SimDefense = defense()): FireControl {
    val fc = FireControl(def, 0, still(steps))
    fc.fire(s, still(steps, x = x, facing = 180f))
    return fc
}

private fun missileInfo(
    maxSpeed: Float = 500f, accel: Float = 1000f, turn: Float = 120f, flight: Float = 10f, mirv: MirvInfo? = null,
    hp: Float = 0f,
) = MissileInfo(
    maxSpeed = maxSpeed, acceleration = accel, maxTurnRate = turn, turnAcceleration = turn * 2f, launchSpeed = 50f,
    maxFlightTime = flight, flameoutTime = 1f, fadeTime = 0.5f, armingTime = 0f,
    noCollisionWhileFading = false, reduceDamageWhileFading = true, mirv = mirv, hitpoints = hp,
)

private fun missile(
    x: Float, y: Float = 0f, vx: Float = 0f, vy: Float = 0f, facing: Float = 180f, info: MissileInfo = missileInfo(),
    damage: Float = 500f, target: String? = "P",
) = InFlightMissile(x, y, vx, vy, facing, 0f, 1, damage, 0f, DamageKind.HIGH_EXPLOSIVE, false, info, 0f, target)

/** Ship systems that deal damage (drone strike, EMP emitter), from their AI hints. */
private fun systemThreats() {
    // a weaponless shooter 1000 away facing the target, its 1200-damage system ready, range 1500, speed 500
    fun sys(readyIn: Float = 0f, cycle: Float = 20f, uses: Int = Int.MAX_VALUE, arc: Float = 360f, angle: Float = 0f,
            range: Float = 1500f, speed: Float = 500f) =
        SimShooter("E", 1, 0f, 0f, 1000f, 100f, 1f, 0f, FloatArray(6) { 1f }, emptyList(),
            SystemThreat(readyIn, cycle, uses, 1200f, 0f, DamageKind.ENERGY, range, arc, angle, speed))
    fun fire(s: SimShooter, x: Float = 1000f, facing: Float = 180f): FireControl {
        val fc = FireControl(defense(), 0, still(200))
        fc.fireSystem(s, still(200, x = x, facing = facing))
        return fc
    }
    val ready = fire(sys())
    check(ready.hits.size == 1, "system: one hit per use within the horizon") { "${ready.hits.size}" }
    // used at the first step (0.05 s), travel (1000 - 50) / 500 = 1.9 s
    near(ready.hits.first().time, 0.05f + 1.9f, 0.01f, "system: arrives after the travel at its threat speed")
    near(ready.hits.first().damage, 1200f, 0.01f, "system: one hit of its threat damage")
    check(ready.hits.first().delivery == Delivery.MISSILE, "system: a travelling threat hits as a missile")
    near(fire(sys(readyIn = 3f)).hits.first().time, 3f + 1.9f, 0.06f, "system: waits until it is ready")
    check(fire(sys(range = 800f)).hits.isEmpty(), "system: nothing outside its threat range (+ the target's radius)")
    check(fire(sys(arc = 90f), facing = 0f).hits.isEmpty(), "system: nothing outside its threat arc")
    check(fire(sys(arc = 90f, angle = 180f), facing = 0f).hits.size == 1, "system: the arc is centred on facing + threat angle")
    check(fire(sys(cycle = 4f)).hits.size == 3, "system: used again after each cycle") { "${fire(sys(cycle = 4f)).hits.size}" }
    check(fire(sys(cycle = 4f, uses = 1)).hits.size == 1, "system: no more uses than its ammo")
    near(fire(sys(speed = 20000f)).hits.first().time, 0.05f, 0.001f, "system: an instant threat lands when used")
}

internal fun damage() {
    systemThreats()
    defenseSystems()
    var worst = 0.0
    for (i in 0 until 3600) {
        val a = i * Math.PI / 1800.0
        for (r in floatArrayOf(0.5f, 7f, 3000f)) {
            val x = (Math.cos(a) * r).toFloat(); val y = (Math.sin(a) * r).toFloat()
            var d = abs(fastAtan2(y, x) - Math.atan2(y.toDouble(), x.toDouble()))
            if (d > Math.PI) d = 2 * Math.PI - d
            worst = maxOf(worst, d)
        }
    }
    check(worst < 0.002, "math: fast atan2 within 0.002 rad of Math.atan2") { "worst $worst" }
    armor()
    shields()
    fireControl()
    missiles()
    pointDefense()
    endToEnd()
    autofire()
    ownFire()
    tradeRule()
    reactions()
    shieldFlicker()
    standoffTrade()
    leanRuns()
    tradeScenarios()
    fleetForecast()
    commitPlan()
    ventPursuit()
    demPayload()
    systemBoosts()
}

/**
 * Ship systems that boost their ship's weapons (plan §11b), an Accelerated Ammo Feeder-like one: fire rate x2 and flux
 * cost x0.5 for 7 s (1 s charge-up, 5 s active, 1 s charge-down, all counted at full), then 10 s cooldown. One gun
 * (100 damage, 1 s cooldown) 600 from a still target for 20 s: 21 shots without the system (at 0 s and every second
 * after). An enemy uses it at once
 * (2 shots a second until 7 s: 14), again at 17 s (6 more), and fires plainly in between (10): 30.
 */
private fun systemBoosts() {
    val feeder = WeaponBoost(rof = 2f, flux = 0.5f)
    fun aaf(onLeft: Float = 0f, readyIn: Float = 0f, charges: Int = Int.MAX_VALUE, cooldown: Float = 10f,
            onTime: Float = 7f, regen: Float = 0f) =
        ShooterSystem(onLeft = onLeft, chargeDown = 1f, onTime = onTime, cooldown = cooldown, readyIn = readyIn,
            charges = charges, maxCharges = if (charges == Int.MAX_VALUE) charges else 3, regen = regen)
    fun shots(fc: FireControl, until: Float = 99f) = fc.hits.count { it.time < until }

    near(shots(fireAt(shooter(gun()))).toFloat(), 21f, 0.5f, "system boost: 21 shots without a system")
    val used = fireAt(shooter(gun(boost = feeder), system = aaf()))
    near(shots(used, 7f).toFloat(), 14f, 1f, "system boost: an enemy uses it at once: twice the fire rate while on")
    near(shots(used).toFloat(), 30f, 1.5f, "system boost: then plain fire through its cooldown, and again at 17 s")
    near(shots(fireAt(shooter(gun(boost = feeder), system = aaf(readyIn = 5f)))).toFloat(), 27.5f, 1.5f,
        "system boost: waits until it is ready (5 plain to 5 s, 14 boosted to 12 s, then about 8 plain)")
    near(shots(fireAt(shooter(gun(boost = feeder), system = aaf(charges = 1, cooldown = 0f)))).toFloat(), 27f, 1.5f,
        "system boost: no more uses than its charges (14 boosted, then 13 plain)")
    near(shots(fireAt(shooter(gun(boost = feeder), system = aaf(charges = 0, cooldown = 0f, regen = 0.1f)))).toFloat(),
        27f, 1.5f, "system boost: a charge regenerating (0.1/s) is used once back, at 10 s (10 plain, 14 boosted, 3 plain)")
    near(shots(fireAt(shooter(gun(), system = aaf()))).toFloat(), 21f, 0.5f,
        "system boost: a system that boosts none of the weapons changes nothing")

    // the protected ship's own fire (autofire, Volley): vanilla decides its system, so only a use already on counts,
    // without its charge-down: on 3 s at the snapshot, 1 s of it charge-down: 2 s boosted (4 shots), then 18 plain
    fun volley(sys: ShooterSystem): Int {
        val fc = FireControl(defense(id = "T", owner = 1), 1, still(400))
        val s = SimShooter("P", 0, 0f, 0f, 10000f, 100f, 1f, 0f, FloatArray(6) { 1f }, listOf(gun(boost = feeder)),
            system = sys)
        val tl = still(400, x = 600f, facing = 180f)
        val v = Volley(s, tl, listOf(fc), 0)
        val gate = ShooterFlux(s)
        for (i in 0 until 400) { gate.tick(i); v.step(i, gate) }
        return fc.hits.size
    }
    near(volley(aaf()).toFloat(), 21f, 0.5f, "system boost: own fire doesn't count on using the system")
    near(volley(aaf(onLeft = 3f, readyIn = 13f)).toFloat(), 22f, 1f, "system boost: own fire counts a use already on")

    // flux: 100 per shot on 1000 max flux, no dissipation: 10 shots plain, 20 with the cost halved (a toggle: always on)
    val toggle = aaf(onTime = Float.MAX_VALUE)
    near(shots(fireAt(shooter(gun(fluxCost = 100f), maxFlux = 1000f, dissipation = 0f))).toFloat(), 10f, 0.5f,
        "system boost: 10 shots on the flux plainly")
    near(shots(fireAt(shooter(gun(fluxCost = 100f, boost = feeder), maxFlux = 1000f, dissipation = 0f, system = toggle)))
        .toFloat(), 20f, 0.5f, "system boost: twice the shots on half the flux cost")

    // vanilla's minRefireDelay: a Heavy Needler-like burst (10 shots 0.05 s apart, 4 s cooldown) keeps its burst rate
    // under x2 fire rate (0.025 s would be under the 0.05 s floor) and only its cooldown halves
    near(refireDelay(0.05f, 2f), 0.05f, 1e-6f, "fire rate: a delay at the floor isn't sped up")
    near(refireDelay(0.08f, 2f), 0.05f, 1e-6f, "fire rate: a delay is sped up to the floor at most")
    near(refireDelay(4f, 2f), 2f, 1e-6f, "fire rate: a longer delay is divided by the fire rate")
    near(refireDelay(1f, 0.5f), 2f, 1e-6f, "fire rate: a fire rate under 1 always slows it")
    val needler = fireAt(shooter(gun(damage = 50f, burst = 10, burstDelay = 0.05f, cooldown = 4f, boost = feeder),
        system = toggle), steps = 160)
    val firstBurst = needler.hits.sortedBy { it.time }.take(10)
    near(firstBurst.last().time - firstBurst.first().time, 0.45f, 0.01f, "fire rate: the burst keeps its 0.05 s spacing")
    // bursts start every 0.45 s burst + 2 s cooldown: 0, 2.45, 4.9 and 7.35 s within 8 s (plainly 0 and 4.45 s)
    near(needler.hits.size.toFloat(), 40f, 0.5f, "fire rate: only the cooldown halves (4 bursts in 8 s, not 2)")

    // damage, and range: a 500-range gun can't reach a target 600 away (550 with its radius) without the boost
    val hef = fireAt(shooter(gun(boost = WeaponBoost(damage = 1.5f)), system = toggle))
    check(hef.hits.isNotEmpty() && hef.hits.all { abs(it.damage - 150f) < 0.01f }, "system boost: damage x1.5 per hit")
    check(fireAt(shooter(gun(range = 500f, boost = WeaponBoost(range = 1.2f)))).hits.isEmpty(),
        "system boost: no shots out of range without its system")
    check(fireAt(shooter(gun(range = 500f, boost = WeaponBoost(range = 1.2f)), system = aaf())).hits.isNotEmpty(),
        "system boost: a range boost puts a target in reach, and the enemy uses it for that")
}

/**
 * A DEM's payload (plan §14, the DEM audit): a Gorgon-like DEM 900 from a still target closes to its band, paints it
 * and fires. Its payload is a burst beam (800 DPS, 0.05 s charge-up, 0.9 s burst, 0.25 s charge-down), and damage
 * follows brightness squared, so it deals 800 × (0.9 + 0.3 / 3) = 800, as the trace's drone beam ticks show (a
 * ramp, then 80 per 0.1 s tick). The first model dealt the DPS for the whole 1.25 s firing time (1000).
 */
private fun demPayload() {
    fun payload(range: Float = 700f, pd: PointDefense? = null, bomb: Boolean = false): List<Hit> {
        val dem = DemInfo(
            minDelay = 0f, triggerDistance = 525f, preferredMin = 525f, preferredMax = 525f, turnRateBoost = 100f,
            targetingArc = 10f, targetingTime = 1f, firingTime = 1.25f, allowedDriftFraction = 0.33f,
            payloadIsBeam = true, payloadDamage = 800f, payloadEmp = 0f, payloadKind = DamageKind.ENERGY,
            payloadSoftFlux = true, payloadStart = 0.05f * 2f / 3f, payloadDuration = 0.9f + 0.3f / 3f,
            payloadRange = range, payloadCutWithMissile = !bomb,
        )
        val info = MissileInfo(maxSpeed = 300f, acceleration = 600f, maxTurnRate = 120f, turnAcceleration = 240f,
            launchSpeed = 75f, maxFlightTime = 6f, flameoutTime = 1f, fadeTime = 0.5f, armingTime = 0f,
            noCollisionWhileFading = false, reduceDamageWhileFading = true, dem = dem, hitpoints = 250f)
        val sim = MissileSim(defense(shieldOn = false), 0, still(200), pd = pd)
        sim.run(listOf(InFlightMissile(900f, 0f, -300f, 0f, 180f, 0f, 1, 800f, 0f, DamageKind.ENERGY, true, info, 1f, "P")))
        return sim.hits
    }
    val hits = payload()
    near(hits.sumOf { it.damage.toDouble() }.toFloat(), 800f, 1f, "DEM: a burst beam payload deals its burst with the ramps' third")
    check(hits.all { it.delivery == Delivery.BEAM && it.damage <= 80.01f }, "DEM: the payload comes in beam ticks") {
        hits.joinToString { String.format("%.1f", it.damage) }
    }
    check(payload(range = 300f).isEmpty(), "DEM: a payload out of its range from the target's edge deals nothing")

    // point defense on the DEM holding station 560-600 from the target's edge (a 120 DPS PD beam reaching 700):
    // vanilla removes the drone when the missile dies while firing, so the payload is cut; a bomb-pumped DEM's missile
    // is gone at once and its drone fires on
    fun sum(h: List<Hit>) = h.sumOf { it.damage.toDouble() }.toFloat()
    val pd = PointDefense(listOf(pdGun(speed = PdWeapon.BEAM_SPEED, dps = 120f, range = 700f)), 50f)
    val cut = sum(payload(pd = pd))
    check(cut > 0f && cut < 700f, "DEM: point defense killing it while it fires cuts the payload") { "$cut" }
    near(sum(payload(pd = pd, bomb = true)), 800f, 1f, "DEM: a bomb-pumped payload isn't cut by killing the missile")

    // the trigger angle (DEMScript, from n58): a DEM 53 deg (seen from the target) off where it spawned skips its 5 s
    // minimum delay; without the angle setting, or without a known spawn point, it waits it out
    fun firstHit(angle: Float, spawnX: Float, spawnY: Float): Float {
        val dem = DemInfo(
            minDelay = 5f, triggerDistance = 525f, preferredMin = 400f, preferredMax = 525f, turnRateBoost = 100f,
            targetingArc = 10f, targetingTime = 0f, firingTime = 1.25f, allowedDriftFraction = 0.33f,
            payloadIsBeam = true, payloadDamage = 800f, payloadEmp = 0f, payloadKind = DamageKind.ENERGY,
            payloadSoftFlux = true, payloadDuration = 1f, triggerAngle = angle,
        )
        val info = MissileInfo(maxSpeed = 200f, acceleration = 600f, maxTurnRate = 200f, turnAcceleration = 800f,
            launchSpeed = 75f, maxFlightTime = 10f, flameoutTime = 1f, fadeTime = 0.5f, armingTime = 0f,
            noCollisionWhileFading = false, reduceDamageWhileFading = true, dem = dem, hitpoints = 250f)
        val sim = MissileSim(defense(shieldOn = false), 0, still(200))
        sim.run(listOf(InFlightMissile(300f, 400f, 0f, 0f, 233f, 0f, 1, 800f, 0f, DamageKind.ENERGY, true, info, 0.5f, "P",
            spawnX = spawnX, spawnY = spawnY)))
        return sim.hits.minOfOrNull { it.time } ?: Float.MAX_VALUE
    }
    val early = firstHit(30f, 900f, 0f)
    val waits = firstHit(0f, 900f, 0f)
    val unknown = firstHit(30f, Float.NaN, Float.NaN)
    // (without the trigger the DEM, still waiting, flies into the target ~2.4 s later: no early payload)
    check(early < 1f && waits > 2f && unknown > 2f, "DEM: the trigger angle skips the minimum delay") { "$early $waits $unknown" }
}

/**
 * The Hound vent from `aibattle` (plan §14, vent pursuit), at the trace's snapshot (122.82 s, shifted to put the
 * Hound at the origin): a Hound (no shield, 185 speed) at high flux backs off venting from a steady Shrike 637 away,
 * closing at about 120, with Plasma Burn (burst 400, 1 s with the charge-up, 0.5 s cooldown) and a Heavy Blaster
 * (500 energy, 600 range). Vanilla burned in and landed two hits. The capture had read the burn, started on the
 * Shrike's last charge, as "out of ammo, never usable", and the burn itself not at all: the prediction then had the
 * Shrike fall behind.
 */
private fun ventPursuit() {
    // hull lost within the 3.9 s vent window, backing off venting
    fun ventLoss(system: SystemInfo): Float {
        val steps = 200
        val p = ship("P", owner = 0, vx = -171f, vy = -81f, facing = 342f, radius = 55f, maxSpeed = 185f,
            accel = 150f, decel = 120f, reach = 600f, engagement = 600f)
        val e = ship("E", owner = 1, x = 578f, y = -268f, vx = -89f, vy = 80f, facing = 154f, hull = HullClass.DESTROYER,
            radius = 70f, maxSpeed = 120f, accel = 80f, decel = 60f, reach = 600f, engagement = 600f,
            maneuverTarget = "P", maneuverRange = 458f, system = system)
        val branch = World(listOf(p, e), SimParams(steps)).branch("P", OwnPlan.BackAway("E"))
        val blaster = gun(damage = 500f, range = 600f, arc = 10f, cooldown = 1.25f, fluxCost = 720f, speed = 1000f)
        val inputs = DamageInputs(listOf(shooter(blaster, flux = 3567f, maxFlux = 8000f, dissipation = 350f)),
            emptyList(), emptyList(),
            mapOf("P" to defense(shield = ShieldKind.NONE, shieldOn = false, flux = 1850f, maxFlux = 2000f,
                ventRate = 470f, hull = 2000f, armor = armorInfo(rating = 400f))))
        val vent = DamageSim.run("P", 0, branch.timelines, inputs, withVent = true)!!.ventNow!!
        return vent.hullLost[(3.9f / DT).toInt()]
    }
    val unusable = ventLoss(SystemInfo(Float.MAX_VALUE, 1f, 0.5f, 400f, 0f))
    val ready = ventLoss(SystemInfo(0f, 1f, 0.5f, 400f, 0f))
    // the snapshot just after the burn started: 0.9 s of it left, the next charge in 9 s
    val burning = ventLoss(SystemInfo(9.9f, 1f, 0.5f, 400f, 0f, activeLeft = 0.9f))
    check(unusable < 100f, "vent pursuit: without its burn the Shrike falls behind the venting Hound") { "$unusable" }
    check(ready > 300f, "vent pursuit: with Plasma Burn ready it catches the venting Hound") { "$ready" }
    check(burning > 300f, "vent pursuit: a burn already on at the snapshot catches it too") { "$burning" }
}

/** One side of a trade scenario: motion, guns and defences. */
private class Side(val ship: SimShip, val shooter: SimShooter, val defense: SimDefense)

/** The fleet forecast ([FleetSim]) for [sides]: everyone on their nearest enemy, owner 0 closing as CAT's ships do. */
private fun fleetOf(vararg sides: Side): FleetResult {
    val world = World(sides.map { it.ship }, SimParams(200))
    val inputs = DamageInputs(sides.map { it.shooter }, emptyList(), emptyList(), sides.associate { it.ship.id to it.defense })
    return FleetSim.run(world.fleet(sides.filter { it.ship.owner == 0 }.map { it.ship.id }.toSet()), inputs)
}

/**
 * The fleet forecast (one joint simulation, everyone on their nearest enemy): each enemy's fire lands once, on whoever
 * it shoots, and what a target loses is credited to its attackers by the raw damage each delivered.
 */
private fun fleetForecast() {
    fun e() = side("E", 1, 1300f, hull = 3000f, maxFlux = 6000f, dissipation = 300f, guns = 2, gunDamage = 200f)
    fun p() = side("P", 0, 0f, hull = 2000f, maxFlux = 3000f, dissipation = 150f, guns = 2, gunDamage = 200f)
    // Q stands between P and E, so it's E's nearest
    fun q() = side("Q", 0, 300f, hull = 2000f, maxFlux = 3000f, dissipation = 150f, guns = 2, gunDamage = 200f)

    val alone = fleetOf(p(), e())
    val pair = fleetOf(p(), q(), e())

    // vanilla's targeting in the fleet forecast: an enemy capital E re-picks the nearest cruiser or capital (Q), not the
    // nearer frigate (P); a live target is kept until its re-pick (1-3 s in), then the same rule
    run {
        fun targets(eLive: String?): Array<String?> {
            val ships = listOf(ship("Q", 0, x = 0f, hull = HullClass.CAPITAL, radius = 200f),
                ship("P", 0, x = 900f), ship("E", 1, x = 1600f, facing = 180f, hull = HullClass.CAPITAL, radius = 200f,
                    maneuverTarget = eLive))
            return World(ships, SimParams(200)).fleet(setOf("P", "Q")).targetOf["E"]!!
        }
        check(targets(null)[0] == "Q", "targets: a capital re-picks the nearest cruiser or capital, past a nearer frigate")
        val live = targets("P")
        check(live[10] == "P" && live[199] == "Q", "targets: a live target is kept until the re-pick, then the size rule") {
            "${live[10]} ${live[199]}" }
        Tuning.set("fleetVanillaTargets", 0f)
        check(targets(null)[0] == "P", "targets: without vanilla's targeting, everyone's nearest")
        Tuning.reset()
    }

    // systems in the fleet forecast (fleetSystems): E's damage system (1200, range 1500, every 20 s) lands on P, the
    // ship it closes on; off, it doesn't
    run {
        val base = e()
        val sysE = Side(base.ship, SimShooter("E", 1, 0f, 0f, 6000f, 300f, 1f, 0f, FloatArray(6) { 1f },
            base.shooter.weapons, SystemThreat(0f, 20f, Int.MAX_VALUE, 1200f, 0f, DamageKind.ENERGY, 1500f, 360f, 0f, 10000f)),
            base.defense)
        fun rawOnP() = fleetOf(p(), sysE).ships["P"]!!.rawBySource["E"] ?: 0f
        Tuning.set("fleetSystems", 0f)
        val off = rawOnP()
        Tuning.set("fleetSystems", 1f)
        val on = rawOnP()
        Tuning.reset()
        near(on - off, 1200f, 1f, "fleet systems: a damage system is used once per cycle on the ship it closes on")
    }

    // a DEM already in flight at the snapshot, painting P (a Gazer-like continuous beam, 100 DPS for 10 s): the fleet
    // forecast counts it on P, its target, and on no one else
    run {
        val dem = DemInfo(
            minDelay = 0f, triggerDistance = 825f, preferredMin = 725f, preferredMax = 825f, turnRateBoost = 100f,
            targetingArc = 10f, targetingTime = 1f, firingTime = 10.5f, allowedDriftFraction = 0.33f,
            payloadIsBeam = true, payloadDamage = 100f, payloadEmp = 0f, payloadKind = DamageKind.ENERGY,
            payloadSoftFlux = true, payloadStart = 0f, payloadDuration = 10f, payloadRange = 1000f,
            payloadCutWithMissile = true,
        )
        val info = MissileInfo(maxSpeed = 300f, acceleration = 600f, maxTurnRate = 120f, turnAcceleration = 240f,
            launchSpeed = 75f, maxFlightTime = 6f, flameoutTime = 1f, fadeTime = 0.5f, armingTime = 0f,
            noCollisionWhileFading = false, reduceDamageWhileFading = true, dem = dem, hitpoints = 250f)
        val gazer = InFlightMissile(0f, -780f, 0f, 0f, 90f, 0f, 1, 200f, 0f, DamageKind.ENERGY, true, info, 1f, "P",
            demState = DemState.FIRE, demElapsed = 0f)
        val sides = listOf(p(), q(), e())
        val world = World(sides.map { it.ship }, SimParams(200))
        fun withMissiles(ms: List<InFlightMissile>) = FleetSim.run(world.fleet(setOf("P", "Q")), DamageInputs(
            sides.map { it.shooter }, emptyList(), ms, sides.associate { it.ship.id to it.defense }))
        val without = withMissiles(emptyList())
        val with = withMissiles(listOf(gazer))
        fun total(r: FleetResult, id: String) = r.ships[id]!!.rawBySource.values.sum()
        check(total(with, "P") - total(without, "P") > 500f,
            "fleet: a DEM in flight painting P lands on P") { "${total(with, "P")} vs ${total(without, "P")}" }
        check(kotlin.math.abs(total(with, "Q") - total(without, "Q")) < 1f, "fleet: and on no one else") {
            "${total(with, "Q")} vs ${total(without, "Q")}" }

        // snapshots (docs/vanilla-sim-plan.md): this batch through JSON and back replays to the same forecast
        val inputs = DamageInputs(sides.map { it.shooter }, emptyList(), listOf(gazer), sides.associate { it.ship.id to it.defense })
        val snap = Snapshot(12.5f, sides.map { it.ship }, SimParams(200), emptyMap(), emptyMap(), inputs, setOf("P", "Q"),
            falling = setOf("Q"), schedules = mapOf("P" to Schedule(2f, 4f, 6.5f), "Q" to Schedule(0f)))
        val text = snap.encode()
        val back = Snapshot.decode(text)
        check(back.encode() == text, "snapshot: encode, decode, encode gives the same text")
        check(back.schedules["P"]?.ventEnd == 6.5f && back.schedules["Q"]?.ventAt == NEVER && back.falling == setOf("Q"),
            "snapshot: schedules and the falling set survive")
        val a = FleetSim.run(snap.world().fleet(snap.cat, schedules = snap.schedules), snap.inputs, schedules = snap.schedules)
        val b = FleetSim.run(back.world().fleet(back.cat, schedules = back.schedules), back.inputs, schedules = back.schedules)
        val same = a.ships.keys == b.ships.keys && a.ships.all { (id, s) ->
            val o = b.ships[id]!!.outcome
            s.outcome.hullLost.contentEquals(o.hullLost) && s.outcome.flux.contentEquals(o.flux) &&
                s.rawBySource == b.ships[id]!!.rawBySource
        }
        check(same, "snapshot: the decoded batch replays to the same fleet forecast")

        // shield windows: heavy fire 2-4 s and 8-10 s, a lull 4-8 s, overloading at 10 s -> the windows sit in the lull
        run {
            val n = 400
            val shieldFlux = FloatArray(n); val fluxArr = FloatArray(n)
            var acc = 0f
            for (i in 0 until n) {
                val t = (i + 1) * DT
                if (t in 2f..4f || t in 8f..10f) acc += 40f
                shieldFlux[i] = acc
                fluxArr[i] = kotlin.math.min(10000f, acc)
            }
            val w = ShieldWindows.find(fluxArr, shieldFlux, overloadStart = 10f, maxFlux = 10000f, upkeep = 200f,
                fluxPerDamage = 1f, unfoldTime = 0.5f)
            check(w != null && w.isNotEmpty(), "shield windows: an overload ahead gets drop windows") { "$w" }
            if (w != null) {
                var allInLull = true
                var k2 = 0
                while (k2 + 1 < w.size) { if (w[k2] < 4f || w[k2 + 1] + 0.5f > 8.01f) allInLull = false; k2 += 2 }
                check(allInLull, "shield windows: dropped in the lull, back up before the next burst") { w.joinToString() }
                check(ShieldWindows.down(w, w[0] + 0.01f), "shield windows: down() inside a window")
            }
            check(ShieldWindows.find(fluxArr, shieldFlux, overloadStart = -1f, maxFlux = 10000f, upkeep = 200f,
                fluxPerDamage = 1f, unfoldTime = 0.5f) == null, "shield windows: no overload, no windows")
        }
    }
    fun rawFromE(r: FleetResult, id: String) = r.ships[id]?.rawBySource?.get("E") ?: 0f
    val aloneP = rawFromE(alone, "P")
    check(aloneP > 0f, "fleet: alone against E, P takes E's fire") { "raw $aloneP" }
    // E has one set of guns: two targets split its fire, they don't double it (each ship's worst case counts all of it).
    // Same geometry for the comparison: Q alone where it stands in the pair, so E is in range for as long
    val aloneQ = rawFromE(fleetOf(q(), e()), "Q")
    val pairTotal = rawFromE(pair, "P") + rawFromE(pair, "Q")
    check(pairTotal <= aloneQ * 1.3f && pairTotal >= aloneQ * 0.7f,
        "fleet: E's fire lands once, split over P and Q, not on each") { "Q alone $aloneQ, P + Q $pairTotal" }
    check(rawFromE(pair, "P") < aloneP * 0.6f, "fleet: with Q in front (E's nearest), P takes much less than alone") {
        "P with Q ${rawFromE(pair, "P")}, alone $aloneP" }

    // credit: a hit ship's attackers' shares add up to the whole
    for ((id, s) in pair.ships) {
        if (s.rawBySource.isEmpty()) continue
        val sum = s.rawBySource.keys.sumOf { s.creditOf(it).toDouble() }.toFloat()
        near(sum, 1f, 1e-4f, "fleet: $id's loss is credited exactly once over its attackers")
    }
    // and P's and Q's dealt shares together are E's whole loss
    val outlook = org.starficz.combataitweaks.predictor.FleetOutlook(0f, pair)
    val dealt = (outlook.trade("P", 0f)?.dealtDamage ?: 0f) + (outlook.trade("Q", 0f)?.dealtDamage ?: 0f)
    val eLoss = outlook.trade("E", 0f)?.takenDamage ?: 0f
    near(dealt, eLoss, 1e-3f, "fleet: the two ships' dealt shares sum to E's loss (no double counting)")
    val opt = outlook.advanceOption("P", 0f, 3000f)
    check(opt != null && opt.kind == org.starficz.combataitweaks.decide.MoveKind.ADVANCE && opt.name == "ADVANCE(fleet)",
        "fleet: each ship reads its forecast as an ADVANCE option") { "$opt" }

    // the fleet plan's score: what the enemies lose minus (weight x) what the side loses; first in the cost unit
    // (armor and hull only), then as shares of effective HP (shield HP from free flux, armor, hull) x fleet points
    val pl = pair.ships["P"]!!; val ql = pair.ships["Q"]!!; val el = pair.ships["E"]!!
    Tuning.set("fleetPlanScore", 0f)
    near(FleetPlanner.score(pair, 0, 1f), FleetPlanner.lost(el) - FleetPlanner.lost(pl) - FleetPlanner.lost(ql), 1e-2f,
        "plan: side 0's score is E's loss minus P's and Q's")
    near(FleetPlanner.score(pair, 1, 2f), FleetPlanner.lost(pl) + FleetPlanner.lost(ql) - 2f * FleetPlanner.lost(el), 1e-2f,
        "plan: the own-loss weight scales the side's own loss only")
    Tuning.set("fleetPlanScore", 1f)
    near(FleetPlanner.score(pair, 0, 1f), FleetPlanner.killShare(el) - FleetPlanner.killShare(pl) - FleetPlanner.killShare(ql),
        1e-4f, "plan (effective HP): side 0's score is E's kill share minus P's and Q's (all worth 1)")
    // the same shield hits (all blocked, no armor or hull lost) are a bigger share of a ship that's nearly out of flux
    val fresh = defense(flux = 0f, maxFlux = 3000f, dissipation = 0f, id = "F", owner = 1)
    val pressed = defense(flux = 2000f, maxFlux = 3000f, dissipation = 0f, id = "F", owner = 1)
    check(pressed.shieldHp < fresh.shieldHp && defense(shield = ShieldKind.NONE).shieldHp == 0f,
        "plan (effective HP): shield HP is the free flux; no shield, none") { "${fresh.shieldHp} ${pressed.shieldHp}" }
    val blocked = List(5) { hit(0.5f + it * 0.5f, 100f, DamageKind.ENERGY) }
    val freshOut = resolve(fresh, blocked); val pressedOut = resolve(pressed, blocked)
    check(freshOut.shieldFluxEnd > 0f && freshOut.hullLost.last() == 0f && freshOut.armorLost.last() == 0f,
        "plan (effective HP): the shield flux taken is kept in lean runs too") { "shield flux ${freshOut.shieldFluxEnd}" }
    val freshShare = FleetPlanner.killShare(FleetShip(fresh, freshOut, emptyMap()))
    val pressedShare = FleetPlanner.killShare(FleetShip(pressed, pressedOut, emptyMap()))
    check(freshShare > 0f && pressedShare > freshShare,
        "plan (effective HP): shield hits count, and count for more on a ship low on free flux") { "fresh $freshShare, pressed $pressedShare" }
    Tuning.reset()
    // the best move: the larger gain over the base, and only above the margin
    val mp = PlanMove(0, mapOf("P" to FleetPlan.HOLD), "flip")
    val mq = PlanMove(0, mapOf("Q" to FleetPlan.HOLD), "flip")
    val gains = mapOf(mp to alone, mq to pair).mapValues { FleetPlanner.score(it.value, 0, 1f) - FleetPlanner.score(pair, 0, 1f) }
    val pick = FleetPlanner.bestMove(pair, listOf(mp to alone, mq to pair), 1f, -1e9f)
    check(pick?.first === gains.maxByOrNull { it.value }?.key, "plan: the move taken is the one that gains most") { "$pick $gains" }
    check(FleetPlanner.bestMove(pair, listOf(mq to pair), 1f, 0f) == null,
        "plan: a move that changes nothing isn't taken (margin)")

    // the candidates: everyone holding (the trap single flips can't leave) -> each ship alone, and the group together;
    // a ship far off isn't in the others' group, and moves already listed aren't repeated
    val pos = mapOf("a" to (0f to 0f), "b" to (500f to 0f), "c" to (900f to 0f), "far" to (9000f to 0f))
    val allHold = pos.keys.associateWith { FleetPlan.HOLD }
    val cands = FleetPlanner.moves(allHold, pos.keys.toList(), { 0 }, { pos[it] }, 2000f)
    check(cands.count { it.label == "flip" } == 4, "plan moves: every ship flipped alone") { cands.map { it.changes }.toString() }
    check(cands.any { it.changes == mapOf("a" to FleetPlan.CLOSE, "b" to FleetPlan.CLOSE, "c" to FleetPlan.CLOSE) },
        "plan moves: the nearby group advances together, without the far ship") { cands.map { it.changes }.toString() }
    check(cands.any { it.label == "all" && it.changes.size == 4 }, "plan moves: the whole line advances") {
        cands.map { it.changes }.toString() }
    check(cands.map { it.changes }.toSet().size == cands.size, "plan moves: no move listed twice")
    check(cands.none { m -> m.changes.all { (id, to) -> allHold[id] == to } }, "plan moves: none that changes nothing")
    check(FleetPlanner.flip(FleetPlan.CLOSE) == FleetPlan.HOLD && FleetPlanner.flip(FleetPlan.HOLD) == FleetPlan.CLOSE,
        "plan: a flip swaps advance and hold")

    // the escape forecast (the danger call): P backs off, Q holds, E closes on its nearest
    val sides = listOf(p(), q(), e())
    val world = World(sides.map { it.ship }, SimParams(200))
    val escapeMotion = world.fleet(setOf("P", "Q"), mapOf("P" to FleetPlan.BACK_OFF, "Q" to FleetPlan.HOLD))
    val pTl = escapeMotion.timelines["P"]!!
    val qTl = escapeMotion.timelines["Q"]!!
    check(pTl.x[199] < -300f, "escape: the ship backing off moves away from the enemy") { "P x ${pTl.x[199]}" }
    check(kotlin.math.abs(qTl.x[199] - 300f) < 60f, "escape: its friends hold where they are") { "Q x ${qTl.x[199]}" }
    val inputs = DamageInputs(sides.map { it.shooter }, emptyList(), emptyList(), sides.associate { it.ship.id to it.defense })
    val escape = FleetSim.run(escapeMotion, inputs, firing = setOf(1), resolve = setOf("P"))
    check(escape.ships.keys == setOf("P"), "escape: only the ship backing off is resolved") { "${escape.ships.keys}" }
    val escOpt = org.starficz.combataitweaks.predictor.FleetOutlook(0f, pair, mapOf("P" to escape)).escapeOption("P", 0f, 3000f)
    check(escOpt != null && escOpt.kind == org.starficz.combataitweaks.decide.MoveKind.BACK_OFF,
        "escape: each ship reads its danger call as a BACK_OFF option") { "$escOpt" }
    check((escape.ships["P"]?.rawBySource?.get("E") ?: 0f) < rawFromE(alone, "P"),
        "escape: backing off behind a holding friend takes less than facing E alone") {
        "escape ${escape.ships["P"]?.rawBySource}, alone ${rawFromE(alone, "P")}" }
}

private fun side(
    id: String, owner: Int, x: Float, hull: Float, maxFlux: Float, dissipation: Float, guns: Int, gunDamage: Float,
) = Side(
    ship("id".replace("id", id), owner = owner, x = x, facing = if (owner == 0) 0f else 180f, reach = 700f,
        engagement = 700f),
    SimShooter(id, owner, 0f, 0f, maxFlux, dissipation, 1f, 0f, FloatArray(6) { 1f },
        List(guns) { gun(damage = gunDamage, range = 700f, arc = 90f, cooldown = 0.5f, fluxCost = gunDamage) }),
    defense(id = id, owner = owner, maxFlux = maxFlux, dissipation = dissipation, hull = hull),
)

/**
 * The movement decision for P against one enemy E, through the real prediction path: the options MoveController
 * asks for, each branch's damage with reactions ([DamageSim.branch]), read through [DamageOutlook] as the decisions
 * read it, decided by [MoveRule] with the default config's limits.
 */
private fun decideAgainst(p: Side, e: Side): Pair<org.starficz.combataitweaks.decide.MoveChoice, List<org.starficz.combataitweaks.decide.MoveOption>> {
    val world = World(listOf(p.ship, e.ship), SimParams(200))
    val inputs = DamageInputs(listOf(p.shooter, e.shooter), emptyList(), emptyList(),
        mapOf(p.ship.id to p.defense, e.ship.id to e.defense))
    val away = OwnPlan.Thrust(p.ship.x - e.ship.x, p.ship.y - e.ship.y)
    val requests = listOf(
        Triple("HOLD", OwnPlan.Hold() as OwnPlan, true),
        Triple("STANDOFF", OwnPlan.Standoff(e.ship.id), false),
        Triple("BACK_OFF", OwnPlan.BackAway(e.ship.id), true),
        Triple("ADVANCE~", OwnPlan.Then(OwnPlan.Approach(e.ship.id), 0.7f, away), false),
        Triple("ADVANCE", OwnPlan.Approach(e.ship.id), false),
    )
    val own = OwnFire(e.ship.id, true)
    val options = requests.mapNotNull { (name, plan, vent) ->
        val predicted = DamageSim.branch(world, p.ship.id, plan, world.branch(p.ship.id, plan), inputs, vent, own)
        val kind = when {
            name.startsWith("ADVANCE") -> org.starficz.combataitweaks.decide.MoveKind.ADVANCE
            name.startsWith("BACK_OFF") -> org.starficz.combataitweaks.decide.MoveKind.BACK_OFF
            else -> org.starficz.combataitweaks.decide.MoveKind.HOLD
        }
        org.starficz.combataitweaks.predictor.DamageOutlook(0f, predicted.damage)
            .moveOption(name, kind, false, 0f, p.defense.maxFlux, name.contains("~"), standoff = name == "STANDOFF")
    }
    return MoveRule.decide(org.starficz.combataitweaks.decide.MoveInputs(
        options = options, venting = false, ventOption = null, fluxLevel = 0f,
        hullLimit = p.defense.maxHull * 0.05f, previous = null, advanceGap = 0f,
        forceAdvanceIfFluxBelowLevel = 0.7f, backoffIfFluxAboveLevel = 0.85f, backoffIfHardfluxAboveLevel = 0.75f,
        reengageIfFluxDropsBelowLevel = 0.4f, maxFluxLevelRaiseToHarass = 0.3f,
    )) to options
}

/**
 * Plan §13.6, the trade scenarios: P (2000 hull, 3000 flux, 150 dissipation, two 200 DPS guns) 1300 from one enemy,
 * both front shields, both guns 700:
 * - a weaker enemy (half of everything) -> ADVANCE;
 * - a stronger one (double everything) -> no ADVANCE;
 * - an equal one -> ADVANCE on the flux trade, from either side.
 */
private fun tradeScenarios() {
    fun p() = side("P", 0, 0f, 2000f, 3000f, 150f, 2, 100f)
    val weaker = decideAgainst(p(), side("E", 1, 1300f, 1000f, 1500f, 75f, 1, 100f)).first
    check(weaker.state == org.starficz.combataitweaks.decide.MoveState.ADVANCE, "trade: a weaker enemy -> ADVANCE") { weaker.reason }
    val stronger = decideAgainst(p(), side("E", 1, 1300f, 4000f, 6000f, 300f, 4, 100f)).first
    check(stronger.state != org.starficz.combataitweaks.decide.MoveState.ADVANCE, "trade: a stronger enemy -> no ADVANCE") { stronger.reason }
    // the trade alone: the same guns on a tankier ship (double flux pool and dissipation). Advancing is safe, but
    // it puts less of the enemy's flux bar on it than it takes off its own
    val (tank, tankOptions) = decideAgainst(p(), side("E", 1, 1300f, 4000f, 6000f, 300f, 2, 100f))
    val tankAdvance = tankOptions.first { it.name == "ADVANCE" }
    check(tankAdvance.overloadsIn < 0f && tankOptions.first { it.name == "ADVANCE~" }.let { MoveRule.ok(it, 100f) },
        "trade: advancing on the tank is safe (the case tests the trade, not safety)") { tank.reason }
    check(tank.state != org.starficz.combataitweaks.decide.MoveState.ADVANCE && !MoveRule.favourable(tankAdvance.trade),
        "trade: a tankier enemy with the same guns -> no ADVANCE (the flux trade loses)") { tank.reason }
    val (equal, equalOptions) = decideAgainst(p(), side("E", 1, 1300f, 2000f, 3000f, 150f, 2, 100f))
    check(equal.state == org.starficz.combataitweaks.decide.MoveState.ADVANCE, "trade: an equal enemy -> ADVANCE") { equal.reason }
    // shields take everything early on, so it is the flux trade that engages: no damage share yet, flux even or better
    val t = equalOptions.first { it.name == "ADVANCE" }.trade!!
    check(t.dealtDamage < MoveRule.TRADE_EPS && t.takenDamage < MoveRule.TRADE_EPS && t.dealtFlux >= t.takenFlux && t.takenFlux > 0.1f,
        "trade: the equal fight engages on the flux trade") { equal.reason }
    // the other side of the same fight: E's view of P
    val mirrored = decideAgainst(side("E", 0, 1300f, 2000f, 3000f, 150f, 2, 100f).let {
        Side(ship("E", owner = 0, x = 1300f, facing = 180f, reach = 700f, engagement = 700f), it.shooter, it.defense)
    }, side("P", 1, 0f, 2000f, 3000f, 150f, 2, 100f).let {
        Side(ship("P", owner = 1, x = 0f, facing = 0f, reach = 700f, engagement = 700f), it.shooter, it.defense)
    })
    check(mirrored.first.state == org.starficz.combataitweaks.decide.MoveState.ADVANCE, "trade: and the equal enemy engages too") { mirrored.first.reason }
}

/**
 * A lean run (scratch hits and arrays, no detail arrays) predicts exactly what a full one does, also on a reused
 * scratch: front and omni shields (the threat ranking and facing), beams, guns and missiles.
 */
private fun leanRuns() {
    for (kind in listOf(ShieldKind.FRONT, ShieldKind.OMNI)) {
        val tag = kind.name.lowercase()
        val p = ship("P", owner = 0, maxSpeed = 0f, accel = 0f, decel = 0f, turnAccel = 0f, maxTurn = 0f)
        val e = ship("E", owner = 1, x = 600f, facing = 180f, maxSpeed = 0f, accel = 0f, decel = 0f, engagement = 500f,
            reach = 800f)
        val branch = World(listOf(p, e), SimParams(200)).branch("P", OwnPlan.Hold())
        val pShooter = SimShooter("P", 0, 0f, 0f, 1000f, 100f, 1f, 0f, FloatArray(6) { 1f },
            listOf(gun(range = 800f, arc = 60f, fluxCost = 30f),
                gun(mode = FireMode.GUIDED_MISSILE, missile = missileInfo(), ammo = 3, noAim = true)))
        val inputs = DamageInputs(listOf(shooter(gun(damage = 150f, range = 800f, arc = 60f, mode = FireMode.BEAM),
            gun(range = 800f, arc = 60f, cooldown = 0.5f),
            gun(mode = FireMode.GUIDED_MISSILE, missile = missileInfo(), ammo = 3, noAim = true)), pShooter),
            emptyList(), emptyList(),
            mapOf("P" to defense(maxFlux = 3000f, shield = kind), "E" to defense(id = "E", owner = 1, shield = kind)))
        val own = OwnFire("E", true)
        val full = DamageSim.run("P", 0, branch.timelines, inputs, withVent = true, own = own)!!
        val pool = Scratch()
        val lean = DamageSim.run("P", 0, branch.timelines, inputs, withVent = true, own = own, pool = pool)!!
        pool.reset()
        val reused = DamageSim.run("P", 0, branch.timelines, inputs, withVent = true, own = own, pool = pool)!!
        fun same(a: DefenseOutcome, b: DefenseOutcome) = a.flux.contentEquals(b.flux) && a.hardFlux.contentEquals(b.hardFlux) &&
            a.hullLost.contentEquals(b.hullLost) && a.armorLost.contentEquals(b.armorLost) && a.overloadStart == b.overloadStart
        check(full.hits.size > 50 && lean.hits.isEmpty(), "lean $tag: a lean run keeps no hits") { "${full.hits.size} ${lean.hits.size}" }
        check(full.dealt!!.isNotEmpty() && full.dealt!![0].outcome.armorLost[199] + full.dealt!![0].outcome.flux[199] > 0f,
            "lean $tag: the ship's fire lands (the case tests something)")
        for ((name, r) in listOf("lean" to lean, "reused scratch" to reused)) {
            check(same(full.normal, r.normal) && same(full.ventNow!!, r.ventNow!!), "lean $tag: $name predicts the same as a full run")
            check(full.dealt!!.size == r.dealt!!.size && full.dealt!!.indices.all { same(full.dealt!![it].outcome, r.dealt!![it].outcome) },
                "lean $tag: $name deals the same")
            check(full.normal.shieldHitTimes.toList().take(5) == r.normal.shieldHitTimes.toList().take(5),
                "lean $tag: $name has the same shield hit times")
        }
        near(lean.normal.potentialFluxEnd, full.normal.potentialFlux[199], 1e-3f, "lean $tag: the end potential flux is kept")
        check(lean.normal.shieldUp.isEmpty() && full.normal.shieldUp.size == 200, "lean $tag: no detail arrays")
    }
}

/** Plan §13.6: P outranging a slow enemy holds at standoff, deals damage and takes none. */
private fun standoffTrade() {
    val p = ship("P", owner = 0, engagement = 900f, reach = 900f, maxSpeed = 200f, accel = 200f, decel = 200f)
    val e = ship("E", owner = 1, x = 1200f, facing = 180f, reach = 500f, engagement = 500f, maxSpeed = 100f, accel = 100f,
        decel = 100f)
    val branch = World(listOf(p, e), SimParams(200)).branch("P", OwnPlan.Standoff("E"))
    check("E" in branch.committed, "standoff trade: the enemy commits")
    val pShooter = SimShooter("P", 0, 0f, 0f, 1000f, 100f, 1f, 0f, FloatArray(6) { 1f },
        listOf(gun(range = 900f, arc = 60f, cooldown = 0.5f)))
    val inputs = DamageInputs(listOf(shooter(gun(range = 500f, arc = 60f, cooldown = 0.5f)), pShooter),
        emptyList(), emptyList(), mapOf("P" to defense(shieldOn = false, shield = ShieldKind.NONE),
            "E" to defense(id = "E", owner = 1, shieldOn = false, shield = ShieldKind.NONE)))
    val r = DamageSim.run("P", 0, branch.timelines, inputs, withVent = false, own = OwnFire("E", true))
    val end = 199
    check(r != null && r.normal.hullLost[end] == 0f && r.normal.armorLost[end] == 0f,
        "standoff trade: out of reach, the ship takes nothing") { "hull ${r?.normal?.hullLost?.get(end)} armor ${r?.normal?.armorLost?.get(end)}" }
    val dealt = r?.dealt?.firstOrNull()?.outcome
    check(dealt != null && dealt.armorLost[end] + dealt.hullLost[end] > 0f,
        "standoff trade: and deals damage (kiting)") { "${dealt?.armorLost?.get(end)} ${dealt?.hullLost?.get(end)}" }
}

/** Shield flicker (plan §13.9): the shield-covered hit times, and the drop rule. */
private fun shieldFlicker() {
    // a front shield facing +x: a hit from the front is covered, one from behind isn't
    val o = resolve(defense(), listOf(
        hit(1f, 100f, DamageKind.KINETIC),
        hit(2f, 100f, DamageKind.KINETIC, fromX = -500f),
        hit(3f, 100f, DamageKind.KINETIC, conservative = true),
    ))
    check(o.shieldHitTimes.toList() == listOf(1f, 3f), "flicker: covered hits recorded, held conservative ones too, rear not") {
        "${o.shieldHitTimes.toList()}"
    }

    // a ship with plenty to drain: 1000 flux, 400 of it hard, dissipation 300, upkeep 150
    fun drop(next: Float?, window: Float = 0.7f, live: String? = null, blocked: String? = null) =
        ShieldRule.decide(ShieldInputs(next, window, live, blocked, 1000f, 400f, 5000f, 300f, 150f)).drop
    check(drop(Float.MAX_VALUE), "flicker: nothing predicted -> drop")
    check(drop(1.5f), "flicker: next shield hit 0.8 s after the window -> drop (gains 120)")
    check(!drop(1.0f), "flicker: only 0.3 s down -> keep (gains 45, under 1% of max flux)")
    check(!drop(0.6f), "flicker: next shield hit within the window -> keep")
    check(!drop(null), "flicker: no prediction -> keep")
    check(!drop(5f, live = "beam"), "flicker: a live threat -> keep")
    check(!drop(5f, blocked = "overloaded"), "flicker: blocked -> keep")

    // the gain: 2 s down drains min(1000, 600) = 600; up drains soft only, min(600, 150 x 2) = 300 -> 300
    near(ShieldRule.gain(ShieldInputs(null, 0.7f, null, null, 1000f, 400f, 5000f, 300f, 150f), 2f), 300f, 0.5f,
        "flicker: gain = drained down - drained up (upkeep and hard flux)")
    // no hard flux, little soft flux: it drains just as well with the shield up -> nothing to gain
    check(!ShieldRule.decide(ShieldInputs(Float.MAX_VALUE, 0.7f, null, null, 100f, 0f, 3500f, 250f, 100f)).drop,
        "flicker: little soft flux and good net dissipation -> keep")
    // no hard flux but upkeep slows draining a full bar: worth dropping
    check(ShieldRule.decide(ShieldInputs(Float.MAX_VALUE, 0.7f, null, null, 2000f, 0f, 3500f, 250f, 100f)).drop,
        "flicker: soft flux only, but upkeep slows its drain -> drop")
    // upkeep over dissipation: flux rises with the shield up
    near(ShieldRule.gain(ShieldInputs(null, 0.7f, null, null, 0f, 0f, 3500f, 50f, 100f), 1f), 50f, 0.5f,
        "flicker: upkeep over dissipation counts as flux saved")
}

/** Autofire target choice (plan §13.1): ship target first, else least turn; STRIKE skips frigates. */
private fun autofire() {
    // P at the origin facing +x; A straight ahead at 500, B at 600 up 200 (about 18 degrees off), both in a 90 arc
    fun run(weapon: SimWeapon, shipTarget: Int, bX: Float = 600f, aClass: HullClass = HullClass.FRIGATE): Pair<Int, Int> {
        val a = FireControl(defense(id = "A", owner = 1, hullClass = aClass), 1, still(200, x = 500f))
        val b = FireControl(defense(id = "B", owner = 1, hullClass = HullClass.DESTROYER), 1, still(200, x = bX, y = 200f))
        val shooter = SimShooter("P", 0, 0f, 0f, 10000f, 100f, 1f, 0f, FloatArray(6) { 1f }, listOf(weapon))
        val v = Volley(shooter, still(200), listOf(a, b), shipTarget)
        val gate = ShooterFlux(shooter)
        for (i in 0 until 200) { gate.tick(i); v.step(i, gate) }
        return a.hits.size to b.hits.size
    }
    val g = gun(range = 800f, arc = 90f)
    val least = run(g, -1)
    check(least.first > 0 && least.second == 0, "autofire: no ship target -> the one needing the least turn") { "$least" }
    val ship = run(g, 1)
    check(ship.first == 0 && ship.second > 0, "autofire: the ship's target when in range and arc") { "$ship" }
    val outOfRange = run(g, 1, bX = 1500f)
    check(outOfRange.first > 0 && outOfRange.second == 0, "autofire: the ship's target out of range -> another") {
        "$outOfRange"
    }
    val strike = gun(range = 800f, arc = 90f).let {
        SimWeapon(it.mountX, it.mountY, it.slotAngle, it.arc, it.turnRate, it.angle, it.range, it.mode, it.damage,
            it.emp, it.kind, it.softFlux, it.chargeUp, it.burstSize, it.burstDelay, it.burstDuration, it.cooldown,
            it.fluxCost, it.phase, it.phaseTimeLeft, it.shotsLeftInBurst, it.disabledFor, it.ammo, it.maxAmmo,
            it.ammoPerSecond, it.reloadSize, it.speed, it.spread, it.conservative, it.noAim, it.missile,
            it.sustainedDps, strike = true)
    }
    val s = run(strike, -1)
    check(s.first == 0 && s.second > 0, "autofire: STRIKE skips the frigate") { "$s" }
    val sd = run(strike, -1, aClass = HullClass.DESTROYER)
    check(sd.first > 0, "autofire: STRIKE takes a destroyer") { "$sd" }
}

/** The ship's own fire on its own flux (plan §13.2): shots stop when the flux bar can't take them. */
private fun ownFire() {
    // no dissipation, max 1000, 300 flux a shot every 0.5 s: three shots fit, the fourth doesn't
    val def = defense(maxFlux = 1000f, dissipation = 0f)
    val target = FireControl(defense(id = "A", owner = 1), 1, still(200, x = 500f))
    val shooter = SimShooter("P", 0, 0f, 0f, 1000f, 0f, 1f, 0f, FloatArray(6) { 1f },
        listOf(gun(range = 800f, arc = 90f, cooldown = 0.5f, fluxCost = 300f)))
    val v = Volley(shooter, still(200), listOf(target), 0)
    val out = DefenseResolver(def, rules, still(200), FloatArray(200) { Float.NaN }, emptyMap())
        .resolve(emptyList(), ShieldPlan.NORMAL, { i, gate -> v.step(i, gate) })
    check(target.hits.size == 3, "own fire: fires until the flux bar is full") { "${target.hits.size}" }
    near(out.flux[199], 900f, 1f, "own fire: its firing flux stays on the ship")

    // overloaded: nothing fires
    val overloaded = defense(maxFlux = 1000f, dissipation = 0f, overload = 20f)
    val t2 = FireControl(defense(id = "A", owner = 1), 1, still(200, x = 500f))
    val v2 = Volley(shooter, still(200), listOf(t2), 0)
    DefenseResolver(overloaded, rules, still(200), FloatArray(200) { Float.NaN }, emptyMap())
        .resolve(emptyList(), ShieldPlan.NORMAL, { i, gate -> v2.step(i, gate) })
    check(t2.hits.isEmpty(), "own fire: nothing fires while overloaded")

    // vanilla's fire discipline: max 1000, dissipation 50. An 80 flux/s gun (over half the dissipation) stops near
    // 0.2 flux; a 20 flux/s one (within half) keeps firing
    fun disciplined(fluxCost: Float): Pair<Int, Float> {
        val d = defense(maxFlux = 1000f, dissipation = 50f)
        val t = FireControl(defense(id = "A", owner = 1), 1, still(200, x = 500f))
        val sh = SimShooter("P", 0, 0f, 0f, 1000f, 50f, 1f, 0f, FloatArray(6) { 1f },
            listOf(gun(range = 800f, arc = 90f, cooldown = 0.25f, fluxCost = fluxCost)))
        val v = Volley(sh, still(200), listOf(t), 0, FireDiscipline(HullClass.FRIGATE, 50f, 0f))
        val o = DefenseResolver(d, rules, still(200), FloatArray(200) { Float.NaN }, emptyMap())
            .resolve(emptyList(), ShieldPlan.NORMAL, { i, gate -> v.step(i, gate) })
        return t.hits.size to o.flux.max()
    }
    val costly = disciplined(20f)   // 80 flux/s, net +30/s
    check(costly.second < 0.25f * 1000f, "discipline: a flux-hungry gun stops near the 0.2 threshold") { "${costly.second}" }
    check(costly.first > 0, "discipline: it fires while flux is low") { "${costly.first}" }
    val neutral = disciplined(5f)   // 20 flux/s, under half the dissipation
    check(neutral.first >= 38, "discipline: a flux-neutral gun fires all the time") { "${neutral.first}" }

    // a whole branch: P fires at E while E fires back; E's outcome is resolved for the trade
    val p = ship("P", owner = 0, maxSpeed = 0f, accel = 0f, decel = 0f, turnAccel = 0f, maxTurn = 0f)
    val e = ship("E", owner = 1, x = 700f, facing = 180f, maxSpeed = 0f, accel = 0f, decel = 0f, engagement = 500f,
        reach = 800f)
    val world = World(listOf(p, e), SimParams(200))
    val branch = world.branch("P", OwnPlan.Hold())
    val pShooter = SimShooter("P", 0, 0f, 0f, 1000f, 100f, 1f, 0f, FloatArray(6) { 1f },
        listOf(gun(range = 800f, arc = 60f, fluxCost = 50f)))
    val inputs = DamageInputs(listOf(shooter(gun(range = 800f, arc = 60f, fluxCost = 50f)), pShooter),
        emptyList(), emptyList(), mapOf("P" to defense(maxFlux = 5000f), "E" to defense(id = "E", owner = 1)))
    val r = DamageSim.run("P", 0, branch.timelines, inputs, withVent = false, own = OwnFire("E", true))
    check(r != null && r.dealt != null && r.dealt!!.size == 1, "trade: the enemy it fires at is resolved") {
        "${r?.dealt?.size}"
    }
    val dealt = r?.dealt?.firstOrNull() ?: return
    check(dealt.outcome.flux[199] > 0f, "trade: its shield takes the ship's fire")
    val noTrade = DamageSim.run("P", 0, branch.timelines, inputs, withVent = false, own = OwnFire("E", false))
    check(noTrade?.dealt == null, "trade: not resolved unless asked for")
    check(noTrade != null && abs(noTrade.normal.flux[199] - r.normal.flux[199]) < 1f,
        "trade: the ship's own firing flux is on it either way")
    val noOwn = DamageSim.run("P", 0, branch.timelines, inputs, withVent = false)
    check(noOwn != null && noOwn.normal.flux[199] < r.normal.flux[199],
        "trade: without its own fire the ship ends with less flux") { "${noOwn?.normal?.flux?.get(199)} vs ${r.normal.flux[199]}" }
}

/** Enemies backing off under the ship's fire, and going quiet while overloaded (plan §13.8). */
private fun reactions() {
    // thresholds, as vanilla's StrafeTargetManeuverV2
    fun traits(personality: String, phase: Boolean = false, cr: Float = 0f, onFlux: Boolean = true) =
        BackOffTraits.forPersonality(personality).let { (b, s, f) -> BackOffTraits(b, s, f, phase, cr, onFlux, true) }
    near(traits("steady").hardFluxThreshold(HullClass.FRIGATE, HullClass.FRIGATE), 0.5f, 1e-4f,
        "back-off: steady vs its own size at 0.5")
    near(traits("steady").hardFluxThreshold(HullClass.FRIGATE, HullClass.CRUISER), 0.2f, 1e-4f,
        "back-off: steady frigate vs a cruiser drops to its 0.2 floor")
    near(traits("aggressive").hardFluxThreshold(HullClass.FRIGATE, HullClass.CAPITAL), 0.35f, 1e-4f,
        "back-off: aggressive frigate vs a capital 0.8 - 3 x 0.15")
    near(traits("steady").hardFluxThreshold(HullClass.CRUISER, HullClass.FRIGATE), 0.5f, 1e-4f,
        "back-off: a smaller target doesn't lower it")
    near(traits("cautious", phase = true, cr = 0.1f).hardFluxThreshold(HullClass.FRIGATE, HullClass.FRIGATE), 0.5f,
        1e-4f, "back-off: phase + 0.1 and the CR offset")

    // a whole branch: P holds and fires at E, a steady frigate closing in; E's shield fills with hard flux
    val steps = 200
    fun run(eTraits: BackOffTraits?, eSilence: Float = 0f, target: String? = "P"): Triple<World, BranchResult, DamageResult?> {
        val p = ship("P", owner = 0, maxSpeed = 0f, accel = 0f, decel = 0f, turnAccel = 0f, maxTurn = 0f, reach = 800f)
        val e = ship("E", owner = 1, x = 900f, facing = 180f, engagement = 500f, reach = 600f, maxSpeed = 120f,
            accel = 200f, decel = 200f, backOff = eTraits, silence = eSilence, maneuverTarget = target)
        val world = World(listOf(p, e), SimParams(steps))
        val branch = world.branch("P", OwnPlan.Hold())
        val pShooter = SimShooter("P", 0, 0f, 0f, 1000f, 100f, 1f, 0f, FloatArray(6) { 1f },
            listOf(gun(damage = 100f, range = 800f, arc = 60f, cooldown = 0.2f)))
        val inputs = DamageInputs(listOf(shooter(gun(range = 600f, arc = 60f, cooldown = 0.5f)), pShooter),
            emptyList(), emptyList(), mapOf("P" to defense(maxFlux = 5000f), "E" to defense(id = "E", owner = 1)))
        return Triple(world, branch, DamageSim.run("P", 0, branch.timelines, inputs, withVent = false,
            own = OwnFire("E", true)))
    }
    val (world, branch, first) = run(traits("steady"))
    val coupling = if (first != null) Reactions.find(world, "P", branch.committed.keys, first) else Coupling.NONE
    val found = coupling.reactions
    val r = found["E"]
    check(r != null && r.cause == Reaction.Cause.FLUX && !r.retreat && r.from > 0f,
        "back-off: a frigate past its hard flux threshold stops pressing in (no retreat)") { "${r?.cause} ${r?.from}" }
    if (r != null && first != null) {
        val hardAt = first.dealt!!.first().outcome.let { it.hardFlux[it.at(r.from)] / 1000f }
        check(hardAt > 0.5f, "back-off: it starts where its hard flux passes 0.5") { "$hardAt" }
        val again = world.branch("P", OwnPlan.Hold(), found)
        fun dist(b: BranchResult, i: Int) = b.timelines["E"]!!.let { length(it.x[i], it.y[i]) }
        // pursuing it holds 500 + radii - 200 = 400; backing off, its engagement range + radii = 600
        near(dist(branch, steps - 1), 400f, 60f, "back-off: pursuing, it presses in to 400")
        near(dist(again, steps - 1), 600f, 60f, "back-off: backing off, it holds 600 without pressing in")
    }

    // fighting another ship: it would back off from that one, so no move predicted
    val (w4, b4, d4) = run(traits("steady"), target = null)
    val other = if (d4 != null) Reactions.find(w4, "P", b4.committed.keys, d4).reactions["E"] else null
    check(other == null || !other.moves, "back-off: not when its target is another ship") { "${other?.cause}" }

    // automated ships (no back-off while not venting) and DO_NOT_BACK_OFF: no reaction on flux
    val (w2, b2, d2) = run(traits("steady", onFlux = false))
    val auto = if (d2 != null) Reactions.find(w2, "P", b2.committed.keys, d2).reactions["E"] else null
    check(d2 != null && auto?.cause != Reaction.Cause.FLUX, "back-off: automated ships don't back off on flux") {
        "${auto?.cause}"
    }
    check(auto == null || auto.cause == Reaction.Cause.OVERLOAD, "back-off: only once they overload")

    // the ship overloaded with 3 s more to go: enemies press instead
    if (first != null) {
        val overloaded = DefenseOutcome(steps).apply { overloadStart = 0f; overloadDuration = 10f }
        val pressed = DamageResult(first.hits, overloaded, null, first.omniFacing, first.defense, first.dealt)
        val late = Reactions.find(world, "P", branch.committed.keys, pressed).reactions["E"]
        check(late == null || late.cause != Reaction.Cause.FLUX || late.from >= 7f - 1e-3f,
            "back-off: not on flux while the ship stays overloaded 3 s more") { "${late?.cause} ${late?.from}" }
    }

    // overloaded for 3 s ("in danger"): a frigate retreats, at any range
    val (w3, _, _) = run(traits("steady"))
    val danger = Reaction(Reaction.Cause.OVERLOAD, 0f, 3f, true, true, Float.MAX_VALUE, 0f, 3f)
    val back = w3.branch("P", OwnPlan.Hold(), mapOf("E" to danger)).timelines["E"]!!
    val at3 = (3f / DT).toInt() - 1
    check(length(back.x[at3], back.y[at3]) > 900f, "back-off: retreating, it ends farther than it started") {
        "${length(back.x[at3], back.y[at3])}"
    }

    check(coupling.pressure["E"]?.let { it.max() > 100f } == true, "pressure: the hard flux P put on E is passed on") {
        "${coupling.pressure["E"]?.max()}"
    }

    // enemies fire under vanilla's discipline: a 40 flux/s gun, starting at 400 of 1000 flux with no dissipation, vs a
    // frigate like itself, stops near 0.2 + 0.07 + 0.25 (slower target) = 0.52; pressure on its flux bar stops it
    // sooner
    fun enemyFlux(pressure: FloatArray?): Pair<Int, Float> {
        val fc = FireControl(defense(), 0, still(200))
        val s = shooter(gun(cooldown = 0.25f, fluxCost = 10f), flux = 400f, maxFlux = 1000f, dissipation = 0f)
        fc.fire(s, still(200, x = 600f, facing = 180f), discipline = FireDiscipline(HullClass.FRIGATE, 0f, 0f,
            FireDiscipline.SLOWER_TARGET), pressure = pressure)
        var f = 400f; var peak = 0f
        for (v in fc.firingFlux["E"]!!) { f += v; peak = max(peak, f) }
        return fc.hits.size to peak
    }
    val calm = enemyFlux(null)
    check(calm.second in 480f..650f, "enemy discipline: stops near 0.52 flux") { "${calm.second}" }
    val pressedHard = enemyFlux(FloatArray(200) { 400f })
    check(pressedHard.first < calm.first, "enemy discipline: pressure on its shield makes it fire less") {
        "${pressedHard.first} vs ${calm.first}"
    }

    // venting, the ship can't defend itself: the vent outcome has enemies fire everything, the normal one doesn't
    run {
        val p = ship("P", owner = 0, maxSpeed = 0f, accel = 0f, decel = 0f, turnAccel = 0f, maxTurn = 0f)
        val e = ship("E", owner = 1, x = 600f, facing = 180f, maxSpeed = 0f, accel = 0f, decel = 0f)
        val world = World(listOf(p, e), SimParams(steps))
        val b = world.branch("P", OwnPlan.Hold())
        val costly = shooter(gun(range = 800f, arc = 60f, cooldown = 0.25f, fluxCost = 50f), flux = 400f,
            maxFlux = 1000f, dissipation = 0f)
        val inputs = DamageInputs(listOf(costly), emptyList(), emptyList(),
            mapOf("P" to defense(maxFlux = 100000f, hull = 100000f, armor = null)))
        val d = DamageSim.run("P", 0, b.timelines, inputs, withVent = true)!!
        val ventOnDisciplined = DefenseResolver(d.defense, rules, b.timelines["P"]!!, d.omniFacing, emptyMap())
            .resolve(d.hits, ShieldPlan.VENT_NOW)
        check(d.ventNow!!.hullLost[steps - 1] > ventOnDisciplined.hullLost[steps - 1] * 1.3f,
            "vent: enemies fire everything at a venting ship") {
            "${d.ventNow!!.hullLost[steps - 1]} vs ${ventOnDisciplined.hullLost[steps - 1]}"
        }
    }

    // an overloaded enemy's weapons go quiet
    val quiet = Reaction(Reaction.Cause.OVERLOAD, 1f, 3f, true, true, Float.MAX_VALUE, 1f, 3f)
    val fc = FireControl(defense(), 0, still(200))
    fc.fire(shooter(gun(cooldown = 0.25f, speed = 1000f)), still(200, x = 600f, facing = 180f), quiet)
    check(fc.hits.none { it.time - 0.6f > 1.1f && it.time - 0.6f < 2.9f },
        "quiet: no shots while overloaded") { fc.hits.joinToString { "%.2f".format(it.time) } }
    check(fc.hits.any { it.time > 3.5f }, "quiet: fires again after")
}

/** The trade rule (plan §13.3). */
private fun tradeRule() {
    check(MoveRule.favourable(null), "trade rule: not predicted -> favourable")
    check(MoveRule.favourable(Trade(0f, 0f, 0f, 0f)), "trade rule: taking nothing is free")
    check(MoveRule.favourable(Trade(0.10f, 0.05f, 0f, 0.3f)), "trade rule: more damage share dealt than taken")
    check(!MoveRule.favourable(Trade(0.05f, 0.10f, 0.2f, 0.3f)), "trade rule: losing both ways -> no")
    check(MoveRule.favourable(Trade(0f, 0f, 0.30f, 0.30f)), "trade rule: an even flux trade is enough")
    check(!MoveRule.favourable(Trade(0f, 0f, 0.2f, 0.4f)), "trade rule: losing the flux trade -> no")
}

private fun armor() {
    val g = ArmorGrid(armorInfo(), rules)
    near(g.armorAround(5, 5), 150f, 0.01f, "armor: a full grid sums to the armor rating")

    // HE 500 dmg / 500 strength: m = 2, so 1000 vs armor 150 -> reduction 150 / 1150 = 0.1304, 869.6 through.
    // Inner cells get 57.97 (overflow 47.97 x 9 = 431.7), outer 28.99 (overflow 18.99 x 12 = 227.9).
    // Overflow 659.6 x hull mult (1 / m = 0.5) = 329.8 hull.
    near(g.hit(5, 5, 500f, 500f, DamageKind.HIGH_EXPLOSIVE, beam = false), 329.8f, 0.5f,
        "armor: HE hit overflows to hull at hull mult / armor mult")
    near(g.cells[g.index(5, 5)], 0f, 1e-4f, "armor: the hit cell is stripped")

    // kinetic 500: m = 0.5, 250 vs 150 -> reduction 0.375, 156.25 through; inner 10.42 (overflow 0.417 x 9 = 3.75),
    // outer 5.21 (none). Hull = 3.75 x (1 / 0.5) = 7.5.
    val k = ArmorGrid(armorInfo(), rules)
    near(k.hit(5, 5, 500f, 500f, DamageKind.KINETIC, beam = false), 7.5f, 0.05f,
        "armor: kinetic barely gets through full armor")

    // stripped grid: armor floored at 150 x 0.05 = 7.5. HE 100: 200 vs 7.5 -> reduction 0.0361, 192.77 all overflow.
    val bare = ArmorGrid(armorInfo(filled = 0f), rules)
    near(bare.hit(5, 5, 100f, 100f, DamageKind.HIGH_EXPLOSIVE, beam = false), 96.39f, 0.05f,
        "armor: minimum armor still blocks a little on a stripped grid")

    // beam: hit strength = DPS x 0.5, so a 100 DPS energy beam tick of 10 is 10 vs 150 at strength 50
    // -> reduction min(150 / 200, 0.85) = 0.75, 2.5 through, nothing to hull
    val b = ArmorGrid(armorInfo(), rules)
    near(b.hit(5, 5, 10f, 100f, DamageKind.ENERGY, beam = true), 0f, 1e-4f, "armor: weak beam ticks don't reach hull")
    near(b.lastArmorDamage, 2.5f, 0.01f, "armor: beam hit strength is DPS x dpsToHitStrengthMult")

    // huge armor: reduction caps at 0.85
    val thick = ArmorGrid(armorInfo(rating = 15000f), rules)
    thick.hit(5, 5, 100f, 100f, DamageKind.ENERGY, beam = false)
    near(thick.lastArmorDamage, 15f, 0.01f, "armor: damage reduction caps at maxArmorDamageReduction")

    // a hit at the grid edge spills its off-grid share straight to hull
    val edge = ArmorGrid(armorInfo(), rules)
    check(edge.hit(0, 0, 50f, 50f, DamageKind.ENERGY, beam = false) > 0f, "armor: off-grid shares go to hull")

    val cell = ArmorGrid.cellAt(armorInfo(), 35f, 0f)
    check(cell != null && cell / 10 == 8 && cell % 10 == 5, "armor: cellAt maps ship-local points to cells") { "$cell" }
    val rays = DefenseResolver.rayCells(armorInfo(), squareBounds, 40f)
    val front = rays[DefenseResolver.rayIndex(0f)]
    val back = rays[DefenseResolver.rayIndex(180f)]
    check(front / 10 == 8 && back / 10 == 1, "armor: hits from the front land on front cells, from behind on rear ones") {
        "front $front back $back"
    }
    // lanes (from n58): hits from the front spread across the front face, one row of cells, five different columns
    val lanes = DefenseResolver.laneCells(armorInfo(), squareBounds)
    val k0 = DefenseResolver.rayIndex(0f)
    val frontLanes = (0 until SimDefense.LANES).map { lanes[k0 * SimDefense.LANES + it] }
    check(frontLanes.all { it >= 0 && it / 10 == 8 } && frontLanes.map { it % 10 }.toSet().size == SimDefense.LANES,
        "armor lanes: hits from the front spread over five front cells") { "$frontLanes" }
    // in a run: ten hits from the front take less hull with the spread than piled on one cell
    val thin = { spread: Boolean ->
        val d = defense(shield = ShieldKind.NONE, armor = armorInfo(rating = 300f), hull = 5000f, laneCells = lanes)
        val r = DefenseResolver(d, rules, still(200), FloatArray(200) { Float.NaN }, emptyMap(), spreadHits = spread)
        val hits = (0 until 10).map { hit(0.05f + it * 0.1f, 400f, DamageKind.HIGH_EXPLOSIVE) }
        r.resolve(hits, ShieldPlan.NORMAL).hullLost[199]
    }
    val piled = thin(false); val spreadOut = thin(true)
    check(spreadOut < piled, "armor lanes: spreading the hits takes less hull than one cell") { "spread $spreadOut piled $piled" }
}

private fun shields() {
    // kinetic 100 on the shield: 100 x 2 = 200 hard flux; hard flux doesn't dissipate with the shield up
    val k = resolve(defense(), listOf(hit(0.01f, 100f, DamageKind.KINETIC)))
    near(k.flux[0], 200f, 0.01f, "shield: kinetic does double flux")
    near(k.flux[40], 200f, 0.01f, "shield: hard flux stays while the shield is up")
    near(k.hullLost[199], 0f, 0f, "shield: blocked hits do nothing to hull")

    // a soft-flux beam tick dissipates
    val soft = resolve(defense(), listOf(hit(0.01f, 100f, DamageKind.ENERGY, delivery = Delivery.BEAM, soft = true)))
    near(soft.flux[0], 95f, 0.01f, "shield: soft flux dissipates at once")
    near(soft.hardFlux[0], 0f, 0f, "shield: beam flux is soft")

    // from behind the front shield: armor
    val rear = resolve(defense(), listOf(hit(0.01f, 500f, DamageKind.HIGH_EXPLOSIVE, fromX = -500f)))
    check(rear.armorLost[199] > 0f && rear.flux[0] == 0f, "shield: hits outside the arc land on armor") {
        "armor ${rear.armorLost[199]} flux ${rear.flux[0]}"
    }

    // overload: 900 + 200 = 1100 > 1000, overflow 100 -> frigate 4 + 100 / 25 = 8 s
    val over = resolve(defense(flux = 900f, hard = 900f),
        listOf(hit(0.01f, 100f, DamageKind.KINETIC), hit(1f, 500f, DamageKind.HIGH_EXPLOSIVE)))
    near(over.overloadStart, 0.01f, 0.001f, "shield: overload starts when flux passes max")
    near(over.overloadDuration, 8f, 0.01f, "shield: overload time is hull base plus overflow / 25")
    check(over.armorLost[199] > 0f, "shield: hits during an overload land on armor")
    near(over.flux[over.at(5f)], 1000f - 50f * 5f, 1f, "shield: flux drains at half dissipation while overloaded")

    // venting: the shield is down until the vent ends (500 flux at 250 / s = 2 s)
    val hits = listOf(hit(1f, 500f, DamageKind.HIGH_EXPLOSIVE), hit(3f, 500f, DamageKind.HIGH_EXPLOSIVE))
    val vent = resolve(defense(flux = 500f), hits, ShieldPlan.VENT_NOW)
    val stay = resolve(defense(flux = 500f), hits, ShieldPlan.NORMAL)
    near(vent.flux[vent.at(2f)], 0f, 1f, "vent: flux drains at the vent rate")
    check(vent.armorLost[vent.at(2f)] > 0f && stay.armorLost[199] == 0f, "vent: hits while venting land on armor")
    check(!vent.shieldUp[vent.at(3f)] && vent.hullLost[199] > vent.hullLost[vent.at(2f)],
        "vent: the shield stays down for the whole horizon (the decision measures its own window)")
    // a snapshot taken at 0 flux still vents: the live flux may have risen since
    val zero = resolve(defense(flux = 0f), hits, ShieldPlan.VENT_NOW)
    check(zero.armorLost[zero.at(2f)] > 0f, "vent: venting from a 0-flux snapshot still drops the shield")

    // conservative shots wait for the shield to drop, then land
    val held = resolve(defense(), listOf(hit(0.5f, 500f, DamageKind.HIGH_EXPLOSIVE, conservative = true)))
    near(held.armorLost[199], 0f, 0f, "conservative: held while the shield covers it")
    near(held.potentialFlux[199], 0f, 0f, "conservative: not counted as shield flux")
    val released = resolve(defense(flux = 950f, hard = 950f), listOf(
        hit(0.5f, 500f, DamageKind.HIGH_EXPLOSIVE, conservative = true), hit(1f, 100f, DamageKind.KINETIC)))
    check(released.armorLost[199] > 0f, "conservative: fires once the shield drops") { "${released.armorLost[199]}" }

    // unfolding: shield off, 0.5 s to unfold a 90 degree arc; at 0.1 s the arc is 18, a hit 40 degrees off misses it
    val unfold = resolve(defense(shieldOn = false),
        listOf(hit(0.1f, 500f, DamageKind.HIGH_EXPLOSIVE, fromX = 383f, fromY = 321f)))
    check(unfold.armorLost[199] > 0f, "shield: a shield still unfolding covers only part of its arc")

    // no shield: everything on armor
    val bare = resolve(defense(shield = ShieldKind.NONE), listOf(hit(0.01f, 500f, DamageKind.HIGH_EXPLOSIVE)))
    check(bare.armorLost[199] > 0f && bare.flux[0] == 0f, "shield: shieldless ships take hits on armor")

    // a module between the shooter and the ship takes the hit
    val module = defense(id = "M", shield = ShieldKind.NONE, radius = 40f)
    val withModule = defense(shield = ShieldKind.NONE, modules = listOf(module))
    val moduleTimeline = still(200, x = 80f)
    val m = DefenseResolver(withModule, rules, still(200), FloatArray(200) { Float.NaN }, mapOf("M" to moduleTimeline))
        .resolve(listOf(hit(0.01f, 2000f, DamageKind.HIGH_EXPLOSIVE)), ShieldPlan.NORMAL)
    check(m.moduleHullLost[199] > 0f && m.hullLost[199] == 0f && m.armorLost[199] == 0f,
        "modules: a module in the way takes the hit") { "module ${m.moduleHullLost[199]} hull ${m.hullLost[199]}" }
}

private fun fireControl() {
    // 100 per shot every 1 s: shots at t = 0, 1, ... 20 (21), 600 away at speed 1000 = 0.6 s travel
    val fc = fireAt(shooter(gun()))
    check(fc.hits.size == 21, "fire: refire delay sets the rate") { "${fc.hits.size} hits" }
    near(fc.hits.first().time, 0.6f, 0.01f, "fire: hits arrive after the travel time")
    near(fc.hits.sumOf { it.damage.toDouble() }.toFloat(), 2100f, 0.1f, "fire: damage per shot is kept")

    check(fireAt(shooter(gun()), x = 2000f).hits.isEmpty(), "fire: out of range never fires")
    check(fireAt(shooter(gun(ammo = 3))).hits.size == 3, "fire: stops when out of ammo")

    // 100 flux per shot, 300 max, 10 dissipation: 3 shots, then one per 10 s
    val capped = fireAt(shooter(gun(fluxCost = 100f, cooldown = 0.1f), maxFlux = 300f, dissipation = 10f))
    check(capped.hits.size in 4..6, "fire: the flux budget limits sustained fire") { "${capped.hits.size} hits" }

    val silenced = fireAt(shooter(gun(), silence = 5f))
    check(silenced.hits.first().time >= 5f, "fire: no shots while overloaded or venting") { "${silenced.hits.first().time}" }

    // a 100 DPS beam for 20 s: about 2000 in 0.1 s ticks
    val beam = fireAt(shooter(gun(mode = FireMode.BEAM, speed = 10000f, cooldown = 0f)))
    near(beam.hits.sumOf { it.damage.toDouble() }.toFloat(), 2000f, 30f, "fire: beams deal DPS over time")
    check(beam.hits.all { it.delivery == Delivery.BEAM && it.softFlux && it.hitStrength == 100f },
        "fire: beam ticks are soft flux with DPS as hit strength")

    // burst beam: 1 s bursts of 100 DPS, 1 s cooldown -> about half the time
    val burst = fireAt(shooter(gun(mode = FireMode.BURST_BEAM, speed = 10000f, burstDuration = 1f, cooldown = 1f)))
    near(burst.hits.sumOf { it.damage.toDouble() }.toFloat(), 1000f, 60f, "fire: burst beams fire for their burst")

    // a turret 90 degrees off target needs a second to turn at 90 deg/s
    val turret = SimShooter("E", 1, 0f, 0f, 10000f, 100f, 1f, 0f, FloatArray(6) { 1f }, listOf(SimWeapon(
        0f, 0f, 0f, 360f, 90f, 90f, 800f, FireMode.PROJECTILE, 100f, 0f, DamageKind.ENERGY, false, 0f, 1, 0.1f, 0f,
        1f, 0f, WeaponPhase.READY, 0f, 0, 0f, -1, 0, 0f, 0f, 1000f, 0f, false, false, null, 100f)))
    val turned = fireAt(turret)
    check(turned.hits.first().time > 1.4f, "fire: turrets turn onto the target first") { "${turned.hits.first().time}" }

    // threat ranking for omni shields
    val omni = fireAt(shooter(gun()), def = defense(shield = ShieldKind.OMNI))
    near(omni.omniFacing(120f)[10], 0f, 0.01f, "fire: an omni shield faces the only shooter")

    // guided missiles launch into the missile simulation
    val launcher = fireAt(shooter(gun(mode = FireMode.GUIDED_MISSILE, missile = missileInfo(), ammo = 2, noAim = true)))
    check(launcher.launched.size == 2 && launcher.hits.isEmpty(), "fire: missile launchers launch missiles")
    val rockets = fireAt(shooter(gun(missile = missileInfo(), speed = 500f)))
    // unguided rockets fly too (2026-11-17): launched into the missile simulation without turning, so they can miss
    check(rockets.launched.isNotEmpty() && rockets.hits.isEmpty() && rockets.launched.all { it.info.maxTurnRate == 0f },
        "fire: unguided rockets launch as straight-flying missiles")
}

private fun missiles() {
    // a guided missile 1000 away at 500 max speed: about 2 s to the 65 unit contact radius
    val ms = MissileSim(defense(), 0, still(400))
    ms.run(listOf(missile(1000f)))
    check(ms.hits.size == 1, "missile: a guided missile hits a still target")
    near(ms.hits.first().time, 1.95f, 0.3f, "missile: arrival time from speed and acceleration")
    // the nearest-missile bearing feeds the omni shield facing, so only omni shields track it
    val omni = MissileSim(defense(shield = ShieldKind.OMNI), 0, still(400))
    omni.run(listOf(missile(1000f)))
    check(!omni.missileBearing[5].isNaN() || !omni.missileBearing[30].isNaN(), "missile: incoming missiles are tracked (omni shields)")
    check(ms.missileBearing.isEmpty(), "missile: not tracked for a front shield (nothing reads it)")

    // a moving target: lead pursuit still connects
    val moving = Timeline(400).apply { for (i in 0 until 400) { x[i] = 0f; y[i] = (i + 1) * DT * 150f; facing[i] = 90f } }
    val lead = MissileSim(defense(), 0, moving)
    lead.run(listOf(missile(1000f, info = missileInfo(maxSpeed = 400f))))
    check(lead.hits.size == 1, "missile: lead pursuit catches a crossing target")

    // missiles aimed at someone else are ignored; friendly ones too
    val other = MissileSim(defense(), 0, still(400))
    other.run(listOf(missile(1000f, target = "X"), missile(1000f).let {
        InFlightMissile(it.x, it.y, it.vx, it.vy, it.facing, 0f, 0, 500f, 0f, it.kind, false, it.info, 0f, "P")
    }))
    check(other.hits.isEmpty(), "missile: other targets and friendly missiles are ignored")

    // an unguided rocket (no turning, no target) flying straight at the ship
    val rocketInfo = MissileInfo(400f, 500f, 0f, 0f, 50f, 3f, 3f, 0.5f, 0.5f, false, false)
    val rocket = MissileSim(defense(), 0, still(200))
    rocket.run(listOf(InFlightMissile(0f, 1100f, 0f, -50f, 270f, 0f, 1, 4000f, 0f, DamageKind.HIGH_EXPLOSIVE, false,
        rocketInfo, 0.1f, null)))
    check(rocket.hits.size == 1, "missile: an unguided rocket on course hits") { "${rocket.hits.size}" }

    // MIRV: splits within split range + radius, five guided submunitions all hit
    val sub = SubmunitionInfo(100f, 0f, DamageKind.HIGH_EXPLOSIVE, missileInfo(maxSpeed = 600f), 600f)
    val mirvInfo = missileInfo(mirv = MirvInfo(600f, 0f, 5, 20f, 0f, 50f, true, sub))
    val mirv = MissileSim(defense(), 0, still(400))
    mirv.run(listOf(missile(1500f, info = mirvInfo)))
    check(mirv.hits.size == 5 && mirv.hits.all { it.damage == 100f }, "mirv: splits into its submunitions") {
        "${mirv.hits.size} hits ${mirv.hits.map { it.damage }}"
    }

    // MIRV facing away (just launched sideways) doesn't split until it turns
    val sideways = MissileSim(defense(), 0, still(400))
    sideways.run(listOf(missile(500f, facing = 90f, info = mirvInfo)))
    check(sideways.hits.size == 5, "mirv: splits once it faces the target")

    // projectiles in flight
    val shots = MissileSim(defense(), 0, still(100))
    shots.shoot(listOf(
        InFlightShot(500f, 0f, -1000f, 0f, 1, 100f, 100f, 0f, DamageKind.KINETIC, Delivery.PROJECTILE, false, 1f),
        InFlightShot(500f, 200f, -1000f, 0f, 1, 100f, 100f, 0f, DamageKind.KINETIC, Delivery.PROJECTILE, false, 1f),
        InFlightShot(500f, 0f, -1000f, 0f, 1, 100f, 100f, 0f, DamageKind.KINETIC, Delivery.PROJECTILE, false, 0.2f),
    ))
    check(shots.hits.size == 1, "shots: only the one on course and in range hits") { "${shots.hits.size}" }
    near(shots.hits.first().time, 0.44f, 0.02f, "shots: hit time where it meets the hit circle")
    near(shots.hits.first().fromX, 60f, 2f, "shots: the hit comes from the side it arrives on")
}

private fun endToEnd() {
    val p = ship("P", owner = 0, maxSpeed = 0f, accel = 0f, decel = 0f, turnAccel = 0f, maxTurn = 0f)
    val e = ship("E", owner = 1, x = 900f, facing = 180f, engagement = 500f, reach = 800f)
    val world = World(listOf(p, e), SimParams(200))
    val branch = world.branch("P", OwnPlan.Hold())
    val inputs = DamageInputs(listOf(shooter(gun(range = 800f, arc = 60f))), emptyList(), emptyList(),
        mapOf("P" to defense(flux = 500f)))
    val result = DamageSim.run("P", 0, branch.timelines, inputs, withVent = true)
    check(result != null && result.hits.isNotEmpty(), "damage: a committed enemy closes and shoots") {
        "${result?.hits?.size}"
    }
    if (result == null) return
    check(result.normal.flux[199] > 0f, "damage: the shield takes its fire")
    check(result.ventNow != null && result.ventNow!!.armorLost[199] > 0f,
        "damage: venting instead puts the same fire on armor")
    check(result.hits.zipWithNext().all { (a, b) -> a.time <= b.time }, "damage: hits are in time order")
    check(abs(result.hits.first().fromX - 500f) < 400f, "damage: hits come from where the shooter is")
}

private fun pdGun(
    speed: Float = 1000f, spread: Float = 0f, dps: Float = 200f, range: Float = 600f, arc: Float = 360f,
    slotAngle: Float = 0f, turnRate: Float = 180f, k: Float = 2f,
) = PdWeapon(0f, 0f, slotAngle, arc, turnRate, range, speed, spread, dps, k)

/** Point defense against missiles (plan §14): vanilla's lead and its misses, the budget, the vent. */
private fun pointDefense() {
    val out = FloatArray(1)
    // head on: a missile 500 out flying straight at the ship. Under-leading along the line of sight doesn't matter
    val headOn = PdFire.hitChance(pdGun(), 2f, 0f, 0f, 0f, 0f, 0f, 0f, 50f, 500f, 0f, -400f, 0f, 0f, 0f, 15f, out)
    check(headOn > 0.99f, "pd: a missile flying straight in is hit, even with vanilla's poor lead") { "$headOn" }
    // crossing at 400 across the line of sight, 500 from the mount, the ship's centre 40 behind it (vanilla leads
    // from the centre, less 0.75 x both radii): k = 2 leads by about half, k = 1 about the true intercept
    val crossBad = PdFire.hitChance(pdGun(), 2f, 0f, 0f, -40f, 0f, 0f, 0f, 50f, 500f, 0f, 0f, 400f, 0f, 0f, 15f, out)
    val crossGood = PdFire.hitChance(pdGun(), 1f, 0f, 0f, -40f, 0f, 0f, 0f, 50f, 500f, 0f, 0f, 400f, 0f, 0f, 15f, out)
    check(crossBad < 0.01f && crossGood > 0.99f,
        "pd: a crossing missile is missed with vanilla's default lead (k = 2), hit with best leading") { "$crossBad $crossGood" }
    // a missile accelerating across isn't led for its acceleration, even with best leading
    val accel = PdFire.hitChance(pdGun(speed = 600f), 1f, 0f, 0f, 0f, 0f, 0f, 0f, 50f, 500f, 0f, 0f, 200f, 0f, 1500f, 15f, out)
    check(accel < 0.5f, "pd: acceleration isn't led") { "$accel" }
    // spread spreads the chance over the cone: 10 degrees at 500 is a cone 87 wide against a 40 wide target
    val spread = PdFire.hitChance(pdGun(spread = 10f), 1f, 0f, 0f, 0f, 0f, 0f, 0f, 50f, 500f, 0f, -400f, 0f, 0f, 0f, 15f, out)
    near(spread, 40f / (2f * 500f * 1000f / 1400f * kotlin.math.tan(5f * DEG_TO_RAD)), 0.08f, "pd: spread lowers the chance by width")
    // beams hit while the turret tracks; a slow turret against a fast crossing missile doesn't
    val beam = PdFire.hitChance(pdGun(speed = PdWeapon.BEAM_SPEED), 2f, 0f, 0f, 0f, 0f, 0f, 0f, 50f, 300f, 0f, 0f, 400f, 0f, 0f, 15f, out)
    val slowBeam = PdFire.hitChance(pdGun(speed = PdWeapon.BEAM_SPEED, turnRate = 20f), 2f, 0f, 0f, 0f, 0f, 0f, 0f, 50f, 300f, 0f, 0f, 400f, 0f, 0f, 15f, out)
    check(beam == 1f && slowBeam < 0.3f, "pd: beams hit while the turret can track") { "$beam $slowBeam" }

    // a missile run: a guided missile (100 hp) from 1500 at a still ship with a 200 DPS PD beam, 600 range
    fun run(pd: PointDefense?, vararg ms: InFlightMissile): MissileSim =
        MissileSim(defense(), 0, still(400), pd = pd).also { it.run(ms.toList()) }
    val beamPd = PointDefense(listOf(pdGun(speed = PdWeapon.BEAM_SPEED)), 50f)
    val light = missile(1500f, info = missileInfo(hp = 100f))
    check(run(null, light).hits.size == 1, "pd: without PD the missile hits")
    val shot = run(beamPd, light)
    check(shot.hits.isEmpty() && shot.intercepted == 1, "pd: a light missile is shot down") { "${shot.hits.size} ${shot.intercepted}" }
    // venting (the fleet forecast's vents): its PD is silent, so the same missile gets through
    val venting = MissileSim(defense(), 0, still(400), pd = beamPd, pdOff = 0f to 20f).also { it.run(listOf(light)) }
    check(venting.hits.size == 1, "pd: silent while the ship vents, the light missile gets through")
    val after = MissileSim(defense(), 0, still(400), pd = beamPd, pdOff = 0f to 0.5f).also { it.run(listOf(light)) }
    check(after.hits.isEmpty(), "pd: a vent over before the missile arrives doesn't matter")
    val torpedo = run(beamPd, missile(1500f, info = missileInfo(hp = 2000f)))
    check(torpedo.hits.size == 1, "pd: a heavy missile gets through")
    val behind = run(PointDefense(listOf(pdGun(speed = PdWeapon.BEAM_SPEED, slotAngle = 180f, arc = 90f)), 50f), light)
    check(behind.hits.size == 1, "pd: a weapon facing the other way doesn't help")
    // one weapon, two missiles side by side: it engages one at a time, and the second gets through
    val pair = run(beamPd, missile(1500f, y = -40f, info = missileInfo(hp = 150f)), missile(1500f, y = 40f, info = missileInfo(hp = 150f)))
    check(pair.intercepted == 1 && pair.hits.size == 1, "pd: one weapon engages one missile at a time") { "${pair.intercepted} ${pair.hits.size}" }

    // fleet-wide PD (the vanilla sim, from n57): a target with no PD of its own, an ally with a PD beam 300 off the path
    val allyPd = PdFire(beamPd, still(400, x = 300f, y = 150f), null)
    val covered = MissileSim(defense(), 0, still(400), fleetPd = listOf(allyPd)).also { it.run(listOf(light)) }
    check(covered.hits.isEmpty() && covered.intercepted == 1, "pd fleet: an ally's PD shoots down a missile aimed at a ship without PD") {
        "${covered.hits.size} ${covered.intercepted}" }
    val bare = MissileSim(defense(), 0, still(400), fleetPd = emptyList()).also { it.run(listOf(light)) }
    check(bare.hits.size == 1, "pd fleet: no defender with PD: the missile hits")
    // its fire is shared: two ships' missile sims, one missile each, the same single-weapon ally between them
    val sharedPd = PdFire(beamPd, still(400, x = 300f, y = 0f), null)
    val a1 = MissileSim(defense(), 0, still(400, y = -40f), fleetPd = listOf(sharedPd)).also { it.run(listOf(missile(1500f, y = -40f, info = missileInfo(hp = 150f)))) }
    val a2 = MissileSim(defense(), 0, still(400, y = 40f), fleetPd = listOf(sharedPd)).also { it.run(listOf(missile(1500f, y = 40f, info = missileInfo(hp = 150f)))) }
    check(a1.intercepted + a2.intercepted == 1, "pd fleet: one ally weapon engages one missile at a time across targets") {
        "${a1.intercepted} ${a2.intercepted}" }
    // a defender that is down (dead, venting, overloaded, phased) is silent
    val downPd = PdFire(beamPd, still(400, x = 300f, y = 150f), null, silent = { true })
    val through = MissileSim(defense(), 0, still(400), fleetPd = listOf(downPd)).also { it.run(listOf(light)) }
    check(through.hits.size == 1, "pd fleet: a silent defender doesn't fire")

    // vanilla's heavy-missile count (the drone strike's missile term, from n58): damage >= 200 (frag x 0.33), closing
    val counter = MissileSim(defense(), 0, still(400))
    counter.launch(missile(1000f, info = missileInfo(hp = 100f), damage = 500f))
    counter.launch(missile(1000f, y = 30f, info = missileInfo(hp = 100f), damage = 100f))
    counter.launch(missile(2000f, y = -30f, info = missileInfo(hp = 100f), damage = 500f))
    counter.advanceTo(0)
    check(counter.heavyCount(0f, 0f, 1500f) == 1, "missiles: the heavy count takes only damage >= 200 within range") {
        "${counter.heavyCount(0f, 0f, 1500f)}" }

    // in a damage run: P's PD stops the missile, except in the vent-now run (venting, nothing fires)
    val p = ship("P", owner = 0, maxSpeed = 0f, accel = 0f, decel = 0f, turnAccel = 0f, maxTurn = 0f)
    val branch = World(listOf(p), SimParams(200)).branch("P", OwnPlan.Hold())
    fun inputs(pd: Map<String, PointDefense>) = DamageInputs(emptyList(), emptyList(),
        listOf(missile(1500f, info = missileInfo(hp = 100f), damage = 500f)), mapOf("P" to defense(maxFlux = 5000f)),
        pointDefense = pd)
    val withPd = DamageSim.run("P", 0, branch.timelines, inputs(mapOf("P" to beamPd)), withVent = true)!!
    val noPd = DamageSim.run("P", 0, branch.timelines, inputs(emptyMap()), withVent = true)!!
    check(withPd.hits.isEmpty() && noPd.hits.size == 1, "pd: the ship's PD stops the missile in its damage run")
    check(withPd.ventNow!!.armorLost[199] > 0f && withPd.ventNow!!.armorLost[199] == noPd.ventNow!!.armorLost[199],
        "pd: not while venting") { "${withPd.ventNow!!.armorLost[199]} ${noPd.ventNow!!.armorLost[199]}" }
}


/** The commit plan (sim/Commit.kt): the scheduled vent, the trouble test, the bisection and the orders. */
private fun commitPlan() {
    // a vent at 1 s: 500 flux, dissipation 100 -> 400 at 1 s, then 250/s -> empty about 1.6 s later
    val def = defense(flux = 500f)
    val v = DefenseResolver(def, rules, still(), FloatArray(200) { Float.NaN }, emptyMap())
        .resolve(emptyList(), ShieldPlan.NORMAL, ventAt = 1f)
    near(v.flux[v.at(0.9f)], 410f, 2f, "commit: before its vent the ship only dissipates")
    near(v.ventStart, 1f, 0.06f, "commit: the scheduled vent starts on time")
    near(v.ventEnd, 2.6f, 0.11f, "commit: and ends when the flux is gone")
    check(!v.shieldUp[v.at(2f)] && v.shieldUp[v.at(3.5f)], "commit: shield down while venting, back up after")
    near(v.flux[v.at(3f)], 0f, 1f, "commit: no flux after the vent")

    // trouble: an overload, or hull lost over the limit, before the vent
    val o = DefenseOutcome(200)
    o.overloadStart = 5f
    near(CommitPlanner.judge(o, Schedule(), 20f, 1f, 0.5f, 10f).trouble, 5f, 0.001f, "commit: an overload is trouble")
    check(CommitPlanner.judge(o, Schedule(1f, 4f, 6f), 20f, 1f, 0.5f, 10f).trouble < 0f,
        "commit: an overload after the vent starts isn't (the next plan's)")
    val h = DefenseOutcome(200)
    for (i in 59 until 200) h.hullLost[i] = 50f
    near(CommitPlanner.judge(h, Schedule(), 20f, 1f, 0.5f, 10f).trouble, 3f, 0.001f, "commit: hull loss is trouble")
    check(CommitPlanner.judge(h, Schedule(), 60f, 1f, 0.5f, 10f).trouble < 0f, "commit: within the hull limit isn't")
    h.ventEnd = 3.2f
    check(CommitPlanner.judge(h, Schedule(1f, 2f, 3.2f), 100f, 1f, 0.5f, 10f).ventSafe == false,
        "commit: hull lost while venting -> the vent is unsafe")
    h.ventEnd = 2f
    check(CommitPlanner.judge(h, Schedule(0f, 0.5f, 2f), 100f, 1f, 0.5f, 10f).ventSafe == true,
        "commit: a vent done (and the shield up) before the hit is safe")
    val ah = DefenseOutcome(200)
    for (i in 29 until 200) ah.armorLost[i] = 40f
    ah.ventEnd = 2f
    check(CommitPlanner.judge(ah, Schedule(0f, 1f, 2f), 100f, 1f, 0.5f, 10f).ventSafe == false,
        "commit: armor lost while venting -> the vent is unsafe")
    check(CommitPlanner.judge(ah, Schedule(0f, 1f, 2f), 100f, 1f, 0.5f, 10f, ventArmorLimit = 50f).ventSafe == true,
        "commit: armor within the vent's armor limit is fine")

    // the retreat bisection: overload at 5 -> retreat at 2.5; safe -> 3.75; trouble -> 3.125 ... settles on the safe
    val a = CommitPlanner.Ship("A", false, NEVER, 0f)
    CommitPlanner.update(a, CommitPlanner.Judged(5f, null), 0.25f, 10f)
    near(a.rTry, 2.5f, 0.001f, "commit: overloads at 5 s advancing -> tries retreating at 2.5 s")
    CommitPlanner.update(a, CommitPlanner.Judged(-1f, null), 0.25f, 10f)
    near(a.rTry, 3.75f, 0.001f, "commit: safe at 2.5 -> tries later, 3.75")
    CommitPlanner.update(a, CommitPlanner.Judged(4.5f, null), 0.25f, 10f)
    near(a.rTry, 3.125f, 0.001f, "commit: trouble at 3.75 -> 3.125")
    repeat(3) { CommitPlanner.update(a, CommitPlanner.Judged(-1f, null), 0.25f, 10f) }
    check(CommitPlanner.settled(listOf(a), 0.25f), "commit: settles within the resolution") { "lo ${a.rLo} hi ${a.rHi}" }
    check(a.retreat() >= 3.125f && a.retreat() < 3.75f, "commit: on the latest safe time") { "${a.retreat()}" }
    // a neighbour's retreat moved the fire onto it: its safe time no longer is -> starts over below it
    val b = CommitPlanner.Ship("B", false, 2f, 0f)
    CommitPlanner.update(b, CommitPlanner.Judged(-1f, null), 0.25f, 10f)
    near(b.rLo, 2f, 0.001f, "commit: a warm guess that's safe becomes the low end")
    check(b.rTry >= NEVER, "commit: then tries advancing on")
    CommitPlanner.update(b, CommitPlanner.Judged(4f, null), 0.25f, 10f)
    near(b.rTry, 3f, 0.001f, "commit: trouble at 4 advancing -> between 2 and 4")
    CommitPlanner.update(b, CommitPlanner.Judged(2.8f, null), 0.25f, 10f)
    CommitPlanner.update(b, CommitPlanner.Judged(2.1f, null), 0.25f, 10f)
    CommitPlanner.update(b, CommitPlanner.Judged(2.1f, null), 0.25f, 10f)
    near(b.rTry, 2f, 0.001f, "commit: settled on its safe time")
    CommitPlanner.update(b, CommitPlanner.Judged(1.9f, null), 0.25f, 10f)
    check(b.rLo == 0f && b.rTry < 2f, "commit: its old safe time fails -> searches below it") { "lo ${b.rLo} try ${b.rTry}" }
    // never in trouble: advances the whole horizon, one round
    val c = CommitPlanner.Ship("C", false, NEVER, 0f)
    CommitPlanner.update(c, CommitPlanner.Judged(-1f, null), 0.25f, 10f)
    check(c.retreat() >= NEVER && CommitPlanner.settled(listOf(c), 0.25f), "commit: no trouble -> advances, settled")

    // the vent bisection (a ship falling back: retreat now, vent as early as is safe)
    val f = CommitPlanner.Ship("F", true, 3f, 0f)
    check(f.rTry == 0f, "commit: a ship falling back retreats now")
    CommitPlanner.update(f, CommitPlanner.Judged(-1f, false), 0.25f, 10f)
    near(f.vTry, 5f, 0.001f, "commit: venting at once unsafe -> tries halfway to the horizon")
    CommitPlanner.update(f, CommitPlanner.Judged(-1f, true), 0.25f, 10f)
    near(f.vTry, 2.5f, 0.001f, "commit: safe at 5 -> tries earlier, 2.5")
    repeat(5) { CommitPlanner.update(f, CommitPlanner.Judged(-1f, f.vTry >= 1.6f), 0.25f, 10f) }
    check(f.ventOffset() >= 1.6f && f.ventOffset() < 1.9f, "commit: settles on the earliest safe vent") {
        "${f.ventOffset()}" }
    Tuning.set("commitMinVentSeconds", 2f)
    val sch = CommitPlanner.schedule(f, 600f, 300f, final = true)
    near(sch.ventEnd - sch.ventAt, 2f, 0.001f, "commit: the vent lasts flux / vent rate")
    check(CommitPlanner.schedule(f, 300f, 300f, final = true).ventAt >= NEVER,
        "commit: no vent shorter than commitMinVentSeconds (1 s of flux here)")
    Tuning.reset()

    // orders, with the margin for the plan being late
    val plan = Schedule(0.3f, 2f, 4f)
    check(CommitPlanner.order(plan, 0.05f, 0.2f, false) == CommitOrder.ADVANCE, "commit: retreat not due yet -> advance")
    check(CommitPlanner.order(plan, 0.15f, 0.2f, false) == CommitOrder.RETREAT, "commit: due within the margin -> retreat")
    check(CommitPlanner.order(Schedule(), 0.1f, 0.2f, true) == CommitOrder.RETREAT, "commit: falling back is sticky")
    check(CommitPlanner.order(plan, 1.9f, 0.2f, true) == CommitOrder.VENT, "commit: vent due -> vent")
    check(CommitPlanner.order(plan, 1.9f, 0.2f, true, ventMargin = 0f) == CommitOrder.RETREAT,
        "commit: no vent margin -> not due until its forecast time, still falling back")
    check(CommitPlanner.order(plan, 2.0f, 0.2f, true, ventMargin = 0f) == CommitOrder.VENT, "commit: due at its time -> vent")
    check(plan.plan(1f) == FleetPlan.BACK_OFF && plan.plan(5f) == FleetPlan.CLOSE && plan.plan(0.1f) == FleetPlan.CLOSE,
        "commit: the schedule closes, backs off through the vent, then closes again")

    // the trade rule: armor lost beyond what it stripped from them (plus slack) is trouble
    val ar = DefenseOutcome(200)
    for (i in 49 until 200) ar.armorLost[i] = 200f
    near(CommitPlanner.judge(ar, Schedule(), 1000f, 1f, 0.5f, 10f, FloatArray(200), 50f).trouble, 2.5f, 0.001f,
        "trade: armor lost for nothing is trouble")
    check(CommitPlanner.judge(ar, Schedule(), 1000f, 1f, 0.5f, 10f, FloatArray(200) { 180f }, 50f).trouble < 0f,
        "trade: armor for (nearly) as much of theirs isn't")
    check(CommitPlanner.judge(ar, Schedule(), 1000f, 1f, 0.5f, 10f).trouble < 0f, "trade: off -> armor doesn't count")
    // dealt: an armorless enemy with 100 hull left that dies at 2 s, all of it ours -> hull and the kill count
    val mine = FleetShip(defense(id = "P", owner = 0), DefenseOutcome(200), emptyMap())
    val wreck = DefenseOutcome(200).also { o -> for (i in 39 until 200) o.hullLost[i] = 100f }
    val foe = FleetShip(defense(id = "E", owner = 1, hull = 100f, armor = null), wreck, mapOf("P" to 500f))
    val dl = CommitPlanner.dealt(mapOf("P" to mine, "E" to foe), "P")!!
    check(dl[10] == 0f && dl[60] >= 100f + foe.defense.worth - 1f, "trade: hull and a kill count as dealt, no armor needed") {
        "${dl[10]} ${dl[60]}" }
    check(CommitPlanner.judge(ar, Schedule(), 1000f, 1f, 0.5f, 10f, dl, 50f).trouble < 0f,
        "trade: armor spent on that kill isn't trouble")

    // the retreat field: out of reach, behind allies
    fun field(vararg ships: FloatArray): RetreatField.Ships {
        val f = RetreatField.Ships(ships.size)
        for ((k, v) in ships.withIndex()) {
            f.x[k] = v[0]; f.y[k] = v[1]; f.owner[k] = v[2].toInt(); f.reach[k] = v[3]; f.weight[k] = v[4]
        }
        return f
    }
    // self (0) at 500 east of an enemy (1) with 600 reach: retreats east
    val away = field(floatArrayOf(500f, 0f, 0f, 500f, 1f), floatArrayOf(0f, 0f, 1f, 600f, 1f))
    val ha = RetreatField.heading(away, 0, 200f, 50f)!!
    check(ha[0] > 0.9f, "field: inside an enemy's reach -> straight away from it") { "${ha.toList()}" }
    // cover: the same point is worth more with an ally between it and the enemy
    val covered = field(floatArrayOf(0f, 1200f, 0f, 500f, 1f), floatArrayOf(0f, 0f, 1f, 300f, 1f),
        floatArrayOf(0f, 700f, 0f, 500f, 1f))
    val bare = field(floatArrayOf(0f, 1200f, 0f, 500f, 1f), floatArrayOf(0f, 0f, 1f, 300f, 1f),
        floatArrayOf(0f, 700f, 0f, 500f, 0f))
    check(RetreatField.value(covered, 0, 0f, 1200f, 50f) > RetreatField.value(bare, 0, 0f, 1200f, 50f) + 0.5f,
        "field: behind an ally (it is nearer the enemy) is safer")
    // two enemies (A west, B east), an ally close to A: covered against A already, it retreats away from B (up and
    // west) rather than straight up, to get behind the ally against B too
    val side = field(floatArrayOf(500f, 600f, 0f, 500f, 1f), floatArrayOf(0f, 0f, 1f, 300f, 1f),
        floatArrayOf(1000f, 0f, 1f, 300f, 1f), floatArrayOf(100f, 500f, 0f, 500f, 1f))
    val hs = RetreatField.heading(side, 0, 300f, 50f)!!
    check(hs[0] < -0.2f && hs[1] > 0.2f, "field: away from the uncovered enemy, into the ally's cover") { "${hs.toList()}" }
    check(RetreatField.heading(field(floatArrayOf(0f, 0f, 0f, 500f, 1f)), 0, 200f, 50f) == null,
        "field: no enemies -> no direction")
    // an ally that is itself falling back gives no cover: the same point is worth no more than with no ally
    val fallingBack = field(floatArrayOf(0f, 1200f, 0f, 500f, 1f), floatArrayOf(0f, 0f, 1f, 300f, 1f),
        floatArrayOf(0f, 700f, 0f, 500f, 1f)).also { it.cover[2] = false }
    near(RetreatField.value(fallingBack, 0, 0f, 1200f, 50f), RetreatField.value(bare, 0, 0f, 1200f, 50f), 1e-4f,
        "field: an ally backing off covers no one")
    // the retreat buffer: an enemy with 600 reach at 100 speed, 5 s -> 600 + 50 + 500 = 1150 from it is far enough
    fun lone(dist: Float) = field(floatArrayOf(dist, 0f, 0f, 500f, 1f), floatArrayOf(0f, 0f, 1f, 600f, 1f))
        .also { it.closing[1] = RetreatField.closing(100f, null, 5f) }
    check(!RetreatField.beyondBuffer(lone(1000f), 0, 50f, 5f), "buffer: inside reach + 5 s of its speed -> keep falling back")
    check(RetreatField.beyondBuffer(lone(1200f), 0, 50f, 5f), "buffer: beyond it -> hold there")
    check(!RetreatField.beyondBuffer(lone(5000f), 0, 50f, 0f), "buffer: 0 turns it off")
    // collisions: retreating east from an enemy west, with an ally parked right behind (east): it goes around
    val blockedEast = field(floatArrayOf(0f, 0f, 0f, 500f, 1f), floatArrayOf(-600f, 0f, 1f, 700f, 1f),
        floatArrayOf(250f, 0f, 0f, 500f, 1f)).also { f -> for (k in 0 until f.n) f.radius[k] = 80f }
    val around = RetreatField.heading(blockedEast, 0, 200f, 80f)!!
    check(RetreatField.overlap(blockedEast, 0, around[0] * 200f, around[1] * 200f, 80f) <= 0f && kotlin.math.abs(around[1]) > 0.3f,
        "field: never retreats into an ally behind it, goes around") { "${around.toList()}" }
    // a wreck (weight 0, no side) blocks too
    val hulk = field(floatArrayOf(0f, 0f, 0f, 500f, 1f), floatArrayOf(-600f, 0f, 1f, 700f, 1f),
        floatArrayOf(250f, 0f, -1f, 0f, 0f)).also { f -> for (k in 0 until f.n) f.radius[k] = 80f }
    check(RetreatField.overlap(hulk, 0, 200f, 0f, 80f) > 0f, "field: a wreck in the way blocks")
    // spacing: an ally 600 away is clear for a healthy ship, too close for a damaged one with a 700 explosion radius
    val spaced = field(floatArrayOf(0f, 0f, 0f, 500f, 1f), floatArrayOf(-3000f, 0f, 1f, 700f, 1f),
        floatArrayOf(0f, 600f, 0f, 500f, 1f)).also { f -> for (k in 0 until f.n) { f.radius[k] = 80f; f.explosion[k] = 700f } }
    check(RetreatField.overlap(spaced, 0, 0f, 0f, 80f) <= 0f, "spacing: a healthy ship can sit 600 from an ally")
    spaced.hullLevel[0] = 0.2f
    check(RetreatField.overlap(spaced, 0, 0f, 0f, 80f) > 0f, "spacing: a damaged one keeps its explosion radius from allies")
    check(RetreatField.overlap(spaced, 0, 0f, -400f, 80f) <= 0f, "spacing: moving out of it clears")
    // its mobility system counts: a burn (+300 speed for 3 s, ready in 1 s) closes 500 + 900 more; a burst of 800 too
    near(RetreatField.closing(100f, SystemInfo(1f, 3f, 10f, 0f, 300f), 5f), 1400f, 0.1f, "buffer: a speed system ready in time adds its boost")
    near(RetreatField.closing(100f, SystemInfo(4f, 3f, 10f, 0f, 300f), 5f), 800f, 0.1f, "buffer: only the part of it within the time")
    near(RetreatField.closing(100f, SystemInfo(0f, 1f, 10f, 800f, 0f), 5f), 1300f, 0.1f, "buffer: a burst system adds its jump")
    near(RetreatField.closing(100f, SystemInfo(9f, 3f, 10f, 800f, 300f), 5f), 500f, 0.1f, "buffer: not ready within the time: nothing")
}
