package org.starficz.combataitweaks.sim

import kotlin.math.abs
import kotlin.math.max
import org.starficz.combataitweaks.sim.damage.*
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.systems.*
import org.starficz.combataitweaks.sim.weapons.*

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
    maxHull: Float = hull, dcThreshold: Float = -1f, regenRate: Float = 0f, regenLeft: Float = 0f,
    comp: IntArray = IntArray(0), compHp: Float = 100f, compSlot: String = "W", compContribution: Float = -1f,
) = SimDefense(
    shipId = id, hullClass = hullClass, isDrone = false, collisionRadius = radius, hitRadius = radius, timeMult = 1f,
    shield = shield, shieldArc = arc, shieldOffset = 0f, shieldOn = shieldOn, shieldActiveArc = if (shieldOn) arc else 0f,
    unfoldTime = unfoldTime, upkeep = upkeep, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
    shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
    flux = flux, hardFlux = hard, maxFlux = maxFlux, dissipation = dissipation, hardFluxDissipationFraction = 0f,
    ventRate = ventRate, isVenting = venting, overloadLeft = overload, overloadTimeMod = Bonus.NONE,
    kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
    armor = armor, rayCells = DefenseResolver.rayCells(armor, squareBounds, 40f), hull = hull, maxHull = maxHull,
    modules = modules, owner = owner, system = system, laneCells = laneCells,
    dcThreshold = dcThreshold, dcMult = 0.4f, regenRate = regenRate, regenLeft = regenLeft,
    compI = if (comp.isEmpty()) IntArray(0) else intArrayOf(comp[0]), compJ = if (comp.isEmpty()) IntArray(0) else intArrayOf(comp[1]),
    compHp = if (comp.isEmpty()) FloatArray(0) else floatArrayOf(compHp), compMaxHp = if (comp.isEmpty()) FloatArray(0) else floatArrayOf(100f),
    compRate = if (comp.isEmpty()) FloatArray(0) else floatArrayOf(10f), compState = if (comp.isEmpty()) IntArray(0) else intArrayOf(0),
    compSlot = if (comp.isEmpty()) emptyList() else listOf(compSlot),
    compContribution = if (comp.isEmpty()) FloatArray(0) else floatArrayOf(compContribution),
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
    ownFire: ((Int, FluxGate) -> Unit)? = null,
) = DefenseResolver(def, rules, still(steps), FloatArray(steps) { Float.NaN }, emptyMap())
    .resolve(hits.sortedBy { it.time }, plan, ownFire)

/** Systems on at the snapshot on the defending ship (plan §11b): effect window, restrictions, flux. */
private fun defenseSystems() {
    // a damper: armor and hull damage x0.33 for 3.25 s more, 0.25 of it charge-down; no shield, vent or firing
    val damper = DefenseSystem(onLeft = 3.25f, chargeDown = 0.25f, shieldDamageTakenMult = 1f,
        armorDamageTakenMult = 0.33f, hullDamageTakenMult = 0.33f, upkeep = 0f,
        noShield = true, noVent = true, noFiring = true)
    // no shield and no armor: an energy hit of 100 goes straight to hull x the hull damage-taken mult
    val bare = defense(shield = ShieldKind.NONE, armor = null, system = damper)
    fun lost(time: Float) = resolve(bare, listOf(hit(time, 100f, DamageKind.ENERGY))).hullLost.last()
    near(lost(1f), 33f, 0.01f, "defense system: its effect counts while it is on")
    near(lost(3.1f), 100f, 0.01f, "defense system: the protected ship doesn't count on its charge-down")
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
    fun plannedLost(time: Float) = DefenseResolver(defense(shield = ShieldKind.NONE, armor = null),
        rules, still(200), FloatArray(200) { Float.NaN }, emptyMap(), ownSystem = SystemPlan(planned))
        .resolve(listOf(hit(time, 100f, DamageKind.ENERGY)), ShieldPlan.NORMAL).hullLost.last()
    near(plannedLost(0.1f), 100f, 0.01f, "defense system: a planned use protects only after its charge-up")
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
    // the trace credits an EMP arc (instant) to no shooter (del E, src null); a drone strike (travelling) to its ship
    val arcs = fire(sys(speed = 20000f))
    check(arcs.untraced(arcs.hits.first()) && !ready.untraced(ready.hits.first()), "system: an instant system's arc is untraced")
}

/** Skills, shooter stats and components acting through listeners (v3.5 4c damage port, RC7). */
private fun skillsAndComponents() {
    // elite Damage Control: the first hull hit after 2 s has its hull damage over 500 cut by 60 %
    val dc = defense(shield = ShieldKind.NONE, armor = null, hull = 5000f, dcThreshold = 500f)
    near(resolve(dc, listOf(hit(1f, 1000f, DamageKind.ENERGY))).hullLost.last(), 700f, 0.5f, "damage control: 500 + 40 % of the rest")
    near(resolve(dc, listOf(hit(1f, 1000f, DamageKind.ENERGY), hit(1.5f, 1000f, DamageKind.ENERGY))).hullLost.last(), 1700f, 0.5f,
        "damage control: once per 2 s")
    near(resolve(dc, listOf(hit(1f, 100f, DamageKind.ENERGY), hit(1.5f, 1000f, DamageKind.ENERGY))).hullLost.last(), 1100f, 0.5f,
        "damage control: a small hit spends the proc")
    // elite Combat Endurance: +10 hull per second up to 50 more (half the max hull to start)
    val ce = resolve(defense(shield = ShieldKind.NONE, armor = null, hull = 1000f, maxHull = 2000f, regenRate = 10f, regenLeft = 50f), emptyList())
    near(ce.hullLost[ce.at(2f)], -20f, 0.6f, "combat endurance: regen per second")
    near(ce.hullLost.last(), -50f, 0.01f, "combat endurance: up to its limit")
    // a weapon at the cell hits from +x land on (8, 5): a 400 energy hit disables it after the check delay, 10 s repair
    val armed = defense(shield = ShieldKind.NONE, comp = intArrayOf(8, 5))
    val st = DefenseResolver(armed, rules, still(400), FloatArray(400) { Float.NaN }, emptyMap()).Stepper(ShieldPlan.NORMAL)
    val slotted = listOf(gun().let { w -> SimWeapon(w.mountX, w.mountY, w.slotAngle, w.arc, w.turnRate, w.angle, w.range,
        w.mode, w.damage, w.emp, w.kind, w.softFlux, w.chargeUp, w.burstSize, w.burstDelay, w.burstDuration, w.cooldown,
        w.fluxCost, w.phase, w.phaseTimeLeft, w.shotsLeftInBurst, w.disabledFor, w.ammo, w.maxAmmo, w.ammoPerSecond,
        w.reloadSize, w.speed, w.spread, w.conservative, w.noAim, w.missile, w.sustainedDps, slotId = "W") })
    st.bindWeapons(slotted)
    val big = hit(1f, 400f, DamageKind.ENERGY)
    var downAt = -1f; var upAt = -1f
    for (i in 0 until 400) {
        st.step(i, { if (i == 20 && big.time >= 0f) big.also { big.time = -1f } else null })
        val t = (i + 1) * DT
        if (st.weaponDisabled(0) && downAt < 0f) downAt = t
        if (downAt > 0f && !st.weaponDisabled(0) && upAt < 0f) upAt = t
    }
    check(downAt in 1.4f..1.7f, "components: a weapon at 0 hp is disabled about half a second later") { "$downAt" }
    check(upAt - downAt in 9.8f..10.3f, "components: and repairs over its repair time") { "$downAt -> $upAt" }
    check(st.weaponsHit, "components: the stepper reports weapons hit")
    // EMP under a defence system with its own EMP factor (a damper: DefenseSystem.empDamageTakenFactor): 1 damage and
    // 2,000 EMP at the weapon's cell disable it without the system, not under a x0.01 one
    fun empDisables(sys: DefenseSystem?): Boolean {
        val es = DefenseResolver(defense(shield = ShieldKind.NONE, comp = intArrayOf(8, 5), system = sys), rules, still(100),
            FloatArray(100) { Float.NaN }, emptyMap()).Stepper(ShieldPlan.NORMAL)
        es.bindWeapons(slotted)
        val h = Hit(1f, 1f, 1f, 2000f, DamageKind.ENERGY, Delivery.PROJECTILE, false, false, 500f, 0f, "E")
        var down = false
        for (i in 0 until 60) {
            es.step(i, { if (i == 20 && h.time >= 0f) h.also { h.time = -1f } else null })
            if (es.weaponDisabled(0)) down = true
        }
        return down
    }
    fun empSys(factor: Float) = DefenseSystem(onLeft = 10f, chargeDown = 0f, shieldDamageTakenMult = 1f,
        armorDamageTakenMult = 1f, hullDamageTakenMult = 1f, upkeep = 0f, empDamageTakenFactor = factor)
    check(empDisables(null) && empDisables(empSys(1f)), "components: EMP disables a weapon")
    check(!empDisables(empSys(0.01f)), "components: a defence system's EMP factor counts while it is on")
    // engines: the only engine disabled flames the ship out
    val engine = defense(shield = ShieldKind.NONE, comp = intArrayOf(8, 5), compSlot = "", compContribution = 1f)
    val es = DefenseResolver(engine, rules, still(100), FloatArray(100) { Float.NaN }, emptyMap()).Stepper(ShieldPlan.NORMAL)
    val eh = hit(1f, 400f, DamageKind.ENERGY)
    for (i in 0 until 60) es.step(i, { if (i == 20 && eh.time >= 0f) eh.also { eh.time = -1f } else null })
    near(es.engineMult, 0f, 0.001f, "components: all engines down -> flamed out")
    // the shooter's damage to hull (+15 %) and to shields (+5 %)
    val mods = SourceMods.map(listOf(SimShooter("E", 1, 0f, 0f, 1000f, 100f, 1f, 0f, FloatArray(6) { 1f }, emptyList(),
        toHullMult = 1.15f, toShieldsMult = 1.05f)))
    val bare = defense(shield = ShieldKind.NONE, armor = null)
    val hullLost = DefenseResolver(bare, rules, still(200), FloatArray(200) { Float.NaN }, emptyMap(), sources = mods)
        .resolve(listOf(hit(1f, 100f, DamageKind.ENERGY)), ShieldPlan.NORMAL).hullLost.last()
    near(hullLost, 115f, 0.01f, "source mods: damage to hull")
    val sh = DefenseResolver(defense(dissipation = 0f), rules, still(200), FloatArray(200) { Float.NaN }, emptyMap(), sources = mods)
        .resolve(listOf(hit(1f, 100f, DamageKind.ENERGY)), ShieldPlan.NORMAL).flux.last()
    near(sh, 105f, 0.01f, "source mods: damage to shields")
    // the shield's OUT: dropped, it can't come back for 0.35 s
    val outSt = DefenseResolver(defense(unfoldTime = 0f), rules, still(100), FloatArray(100) { Float.NaN }, emptyMap()).Stepper(ShieldPlan.NORMAL)
    var backAt = -1f
    for (i in 0 until 60) {
        outSt.shieldDown = i in 10..10
        outSt.step(i, { null })
        if (i > 10 && outSt.shieldUp && backAt < 0f) backAt = (i + 1) * DT
    }
    check(backAt in 0.85f..0.95f, "shield OUT: back 0.35 s after the drop") { "$backAt" }
    // the phase cloak's flux (vanilla's phasecloak: hardFlux, noHardDissipation): 200 to cloak, 50/s phased, 1 s
    fun phased(hard: Boolean): DefenseResolver.Stepper {
        val ps = DefenseResolver(defense(shield = ShieldKind.NONE), rules, still(100), FloatArray(100) { Float.NaN }, emptyMap())
            .Stepper(ShieldPlan.NORMAL)
        ps.phased = true; ps.phaseUpkeep = 50f; ps.phaseHardFlux = hard; ps.phaseNoHardDissipation = hard
        ps.addFlux(200f, hard)
        for (i in 0 until 20) ps.step(i, { null })
        return ps
    }
    val hardPhase = phased(true)
    near(hardPhase.hardFlux, 250f, 1f, "phase cloak: its flux is hard flux and doesn't dissipate while phased")
    near(hardPhase.flux, 250f, 1f, "phase cloak: total flux = cost + upkeep, nothing dissipated")
    near(phased(false).flux, 150f, 1f, "phase cloak: a soft-flux cloak dissipates as usual")
}

internal fun damage() {
    skillsAndComponents()
    systemThreats()
    noFluxDiscipline()
    upkeepAfterHits()
    upkeepOverMax()
    mirvAndDemTests()
    firedCountTests()
    eccmMissileTests()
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
    autofire()
    spreadTracker()
    shieldFlicker()
    demPayload()
    systemBoosts()
    hullEllipse()
}

/**
 * Autofire's hull ellipse from the armor grid (OO0O.java:3321-3381, ship/B.java:55-62, RC7): a Grendel's grid (18 x 15
 * cells of 17.8, 7 cells behind its centre, 8 ahead, 9 each side) gives its sprite (178 long, centre 79 from the back,
 * 224 wide) to within half a cell: 98 ahead, 80 behind, 116 each side; seen from dead ahead its radius is the front
 * half + 10, from behind the back half + 10. The sim used the grid's own half-length (133) both ways.
 */
private fun hullEllipse() {
    val grid = ArmorInfo(width = 18, height = 15, cells = FloatArray(18 * 15) { 100f }, rating = 1500f,
        originX = -124.6f, originY = 160.2f, axisIX = 0f, axisIY = -17.8f, axisJX = 17.8f, axisJY = 0f,
        armorDamageTakenMult = 1f, kineticArmorDamageTakenMult = 1f, effectiveArmorBonus = Bonus.NONE,
        minArmorFraction = 0.05f, maxArmorDamageReduction = 0.85f, hullDamageTakenMult = 1f)
    val sp = FireControl.spriteFromGrid(grid)!!
    near(sp[0], 97.9f, 0.1f, "hull ellipse: front extent from the grid")
    near(sp[1], 80.1f, 0.1f, "hull ellipse: back extent from the grid")
    near(sp[2], 115.7f, 0.1f, "hull ellipse: left extent from the grid")
    near(sp[3], 115.7f, 0.1f, "hull ellipse: right extent from the grid")
    val def = SimDefense(
        shipId = "G", hullClass = HullClass.CRUISER, isDrone = false, collisionRadius = 143f, hitRadius = 123f, timeMult = 1f,
        shield = ShieldKind.NONE, shieldArc = 0f, shieldOffset = 0f, shieldOn = false, shieldActiveArc = 0f,
        unfoldTime = 0f, upkeep = 0f, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
        shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
        flux = 0f, hardFlux = 0f, maxFlux = 10000f, dissipation = 500f, hardFluxDissipationFraction = 0f,
        ventRate = 1000f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
        kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
        armor = grid, rayCells = IntArray(0), hull = 11000f, maxHull = 11000f, modules = emptyList(), owner = 1,
    )
    val fc = FireControl(def, 1, still(10))
    near(fc.effRadius(1000f, 0f, 0), 107.9f, 0.2f, "hull ellipse: seen from ahead, the front half + 10")
    near(fc.effRadius(-1000f, 0f, 0), 90.1f, 0.2f, "hull ellipse: seen from behind, the back half + 10")
    near(fc.effRadius(0f, 1000f, 0), 125.7f, 0.2f, "hull ellipse: seen from the side, the half-width + 10")
}

/**
 * Ship systems that boost their ship's weapons (plan §11b), an Accelerated Ammo Feeder-like one: fire rate x2 and flux
 * cost x0.5 for 7 s (1 s charge-up, 5 s active, 1 s charge-down, all counted at full), then 10 s cooldown. One gun
 * (100 damage, 1 s cooldown) 600 from a still target for 20 s: 21 shots without the system (at 0 s and every second
 * after). An enemy within half its range (350) uses it at once (vanilla's weapon-boost AI, R.java)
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
    val used = fireAt(shooter(gun(boost = feeder), system = aaf()), x = 350f)
    near(shots(used, 7f).toFloat(), 14f, 1f, "system boost: an enemy uses it at once: twice the fire rate while on")
    near(shots(used).toFloat(), 30f, 1.5f, "system boost: then plain fire through its cooldown, and again at 17 s")
    near(shots(fireAt(shooter(gun(boost = feeder), system = aaf(readyIn = 5f)), x = 350f)).toFloat(), 27.5f, 1.5f,
        "system boost: waits until it is ready (5 plain to 5 s, 14 boosted to 12 s, then about 8 plain)")
    near(shots(fireAt(shooter(gun(boost = feeder), system = aaf(charges = 2, cooldown = 0f)), x = 350f)).toFloat(), 27f, 1.5f,
        "system boost: no more uses than its charges, keeping the last of several (14 boosted, then 13 plain)")
    near(shots(fireAt(shooter(gun(boost = feeder), system = aaf(charges = 1, cooldown = 0f, regen = 0.1f)), x = 350f)).toFloat(),
        27f, 1.5f, "system boost: the last charge kept; used once a second is back, at 10 s (10 plain, 14 boosted, 3 plain)")
    near(shots(fireAt(shooter(gun(), system = aaf()), x = 350f)).toFloat(), 21f, 0.5f,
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
    near(shots(fireAt(shooter(gun(fluxCost = 100f, boost = feeder), maxFlux = 1000f, dissipation = 0f, system = toggle), x = 350f))
        .toFloat(), 20f, 0.5f, "system boost: twice the shots on half the flux cost")

    // vanilla's minRefireDelay: a Heavy Needler-like burst (10 shots 0.05 s apart, 4 s cooldown) keeps its burst rate
    // under x2 fire rate (0.025 s would be under the 0.05 s floor) and only its cooldown halves
    near(refireDelay(0.05f, 2f), 0.05f, 1e-6f, "fire rate: a delay at the floor isn't sped up")
    near(refireDelay(0.08f, 2f), 0.05f, 1e-6f, "fire rate: a delay is sped up to the floor at most")
    near(refireDelay(4f, 2f), 2f, 1e-6f, "fire rate: a longer delay is divided by the fire rate")
    near(refireDelay(1f, 0.5f), 2f, 1e-6f, "fire rate: a fire rate under 1 always slows it")
    val needler = fireAt(shooter(gun(damage = 50f, burst = 10, burstDelay = 0.05f, cooldown = 4f, boost = feeder),
        system = toggle), x = 350f, steps = 160)
    val firstBurst = needler.hits.sortedBy { it.time }.take(10)
    near(firstBurst.last().time - firstBurst.first().time, 0.45f, 0.01f, "fire rate: the burst keeps its 0.05 s spacing")
    // bursts start every 0.45 s burst + 2 s cooldown: 0, 2.45, 4.9 and 7.35 s within 8 s (plainly 0 and 4.45 s)
    near(needler.hits.size.toFloat(), 40f, 0.5f, "fire rate: only the cooldown halves (4 bursts in 8 s, not 2)")

    // damage, and range: a 500-range gun can't reach a target 600 away (550 with its radius) without the boost
    val hef = fireAt(shooter(gun(boost = WeaponBoost(damage = 1.5f)), system = toggle), x = 350f)
    check(hef.hits.isNotEmpty() && hef.hits.all { abs(it.damage - 150f) < 0.01f }, "system boost: damage x1.5 per hit")
    check(fireAt(shooter(gun(range = 500f, boost = WeaponBoost(range = 1.2f)))).hits.isEmpty(),
        "system boost: no shots out of range without its system")
    check(fireAt(shooter(gun(range = 500f, boost = WeaponBoost(range = 1.2f)), system = aaf(onLeft = 50f))).hits.isNotEmpty(),
        "system boost: a range boost puts a target in reach")
    // vanilla's weapon-boost AI (R.java:124-133): a still target 600 away, outside half of the 800 range, not
    // closing, and the gun mostly cooling down: not used
    near(shots(fireAt(shooter(gun(boost = feeder), system = aaf()))).toFloat(), 21f, 0.5f,
        "system boost: not used on a still target outside half its range")
    // its target is the ship AI's own (BasicShipAI.java:401-433 hands R.java the ship's target), not the weapons':
    // the gun shooting a ship 350 away while the ship's target sits 3,000 away, still: not used (21 plain shots);
    // the same ship as the ship's target: used at once (30)
    fun boostedBy(shipTargetNear: Boolean): Int {
        val near = FireControl(defense(), 0, still(400))
        val far = FireControl(defense(id = "F"), 0, still(400, x = -2650f))
        val s = shooter(gun(boost = feeder), system = aaf())
        val g = Gunnery(s, still(400, x = 350f, facing = 180f), autoUseSystem = true)
        g.shipSink = if (shipTargetNear) near else far
        val gate = ShooterFlux(s)
        for (i in 0 until 400) { gate.tick(i); g.step(i, gate, { near }) }
        return near.hits.size
    }
    near(boostedBy(false).toFloat(), 21f, 0.5f, "system boost: not used for a near weapon target when the ship's target is far")
    near(boostedBy(true).toFloat(), 30f, 1.5f, "system boost: used when the ship's own target is near")
}

/**
 * A DEM's payload (plan §14, the DEM audit): a Gorgon-like DEM 900 from a still target closes to its band, paints it
 * and fires. Its payload is a burst beam (800 DPS, 0.05 s charge-up, 0.9 s burst, 0.25 s charge-down), and damage
 * follows brightness squared, so it deals 800 × (0.9 + 0.3 / 3) = 800, as the trace's drone beam ticks show (a
 * ramp, then 80 per 0.1 s tick). The first model dealt the DPS for the whole 1.25 s firing time (1000).
 */
private fun demPayload() {
    fun payload(range: Float = 700f, pd: PointDefense? = null, bomb: Boolean = false, laserRange: Float = 0f): List<Hit> {
        val dem = DemInfo(
            minDelay = 0f, triggerDistance = 525f, preferredMin = 525f, preferredMax = 525f, turnRateBoost = 100f,
            targetingArc = 10f, targetingTime = 1f, firingTime = 1.25f, allowedDriftFraction = 0.33f,
            payloadIsBeam = true, payloadDamage = 800f, payloadEmp = 0f, payloadKind = DamageKind.ENERGY,
            payloadSoftFlux = true, payloadStart = 0.05f * 2f / 3f, payloadDuration = 0.9f + 0.3f / 3f,
            payloadRange = range, payloadCutWithMissile = !bomb, laserDps = 100f, laserBeams = 2, laserRange = laserRange,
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
    // the targeting laser (DEMScript.java:334-336): 2 x 100 DPS soft-flux energy for the 1 s of SIGNAL, within its range
    val painted = payload(laserRange = 900f)
    val laser = painted.sumOf { it.damage.toDouble() }.toFloat() - 800f
    near(laser, 200f, 10.01f, "DEM: the targeting laser paints 2 beams x 100 DPS for the targeting time")
    check(painted.first().delivery == Delivery.BEAM && painted.first().softFlux, "DEM: the laser is a soft-flux beam")
    near(payload(laserRange = 100f).sumOf { it.damage.toDouble() }.toFloat(), 800f, 1f, "DEM: no laser out of its range")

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

    // non-bombPumped DEM body stays armed through FIRE: closing inside the preferred min backs it away normally,
    // while already overlapping (or pushed into) the target deals its MISSILE impact hit and cuts remaining beam ticks;
    // a FIRE-captured body (payloadDamage=0, like Hydra after captureDemDroneBeam) deals only Delivery.MISSILE on contact
    fun fireBodyHits(x: Float, payloadDmg: Float): List<Hit> {
        val dem = DemInfo(
            minDelay = 0f, triggerDistance = 700f, preferredMin = 400f, preferredMax = 600f, turnRateBoost = 100f,
            targetingArc = 10f, targetingTime = 0f, firingTime = 1.25f, allowedDriftFraction = 0.33f,
            payloadIsBeam = true, payloadDamage = payloadDmg, payloadEmp = 0f, payloadKind = DamageKind.ENERGY,
            payloadSoftFlux = true, payloadStart = 0f, payloadDuration = 1.25f, payloadRange = 700f,
            payloadCutWithMissile = true,
        )
        val info = MissileInfo(maxSpeed = 200f, acceleration = 600f, maxTurnRate = 120f, turnAcceleration = 240f,
            launchSpeed = 75f, maxFlightTime = 10f, flameoutTime = 1f, fadeTime = 0.5f, armingTime = 0f,
            noCollisionWhileFading = false, reduceDamageWhileFading = true, dem = dem, hitpoints = 250f)
        val sim = MissileSim(defense(shieldOn = false), 0, still(200))
        sim.run(listOf(InFlightMissile(x, 0f, -200f, 0f, 180f, 0f, 1, 500f, 0f, DamageKind.ENERGY, false, info, 1f, "P",
            demState = DemState.FIRE, demElapsed = 0f)))
        return sim.hits
    }
    val rammed = fireBodyHits(60f, 800f)
    check(rammed.any { it.delivery == Delivery.MISSILE && it.damage == 500f } && rammed.none { it.delivery == Delivery.BEAM },
        "DEM: non-bombPumped body colliding in FIRE deals its MISSILE hit and cuts remaining beam ticks") { "$rammed" }
    val bodyOnly = fireBodyHits(60f, 0f)
    check(bodyOnly.size == 1 && bodyOnly[0].delivery == Delivery.MISSILE && bodyOnly[0].damage == 500f,
        "DEM: FIRE-captured non-bombPumped body (zeroed payload) deals only Delivery.MISSILE on contact") { "$bodyOnly" }
}

/** Shield flicker (plan §13.9): the shield-covered hit times. */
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
}

/**
 * The spread tracker decays only while the weapon is idle (trackers/J.java:31-44 with the cooldown tracker idle,
 * O0oO.java:805, 824): a heavy autocannon's bursts (3 x +3 deg, 1 s cooldown, decay 10 deg/s) build it to its max.
 */
private fun spreadTracker() {
    val w = SimWeapon(
        mountX = 0f, mountY = 0f, slotAngle = 0f, arc = 90f, turnRate = 90f, angle = 0f, range = 1000f,
        mode = FireMode.PROJECTILE, damage = 100f, emp = 0f, kind = DamageKind.KINETIC, softFlux = false, chargeUp = 0f,
        burstSize = 3, burstDelay = 0.2f, burstDuration = 0f, cooldown = 1f, fluxCost = 0f, phase = WeaponPhase.READY,
        phaseTimeLeft = 0f, shotsLeftInBurst = 0, disabledFor = 0f, ammo = -1, maxAmmo = 0, ammoPerSecond = 0f,
        reloadSize = 0f, speed = 800f, spread = 18f, conservative = false, noAim = false, missile = null,
        sustainedDps = 150f, minSpread = 0f, spreadBuildup = 3f, spreadDecay = 10f,
    )
    val a = FireControl(defense(id = "A", owner = 1), 1, still(200, x = 600f))
    val shooter = SimShooter("P", 0, 0f, 0f, 10000f, 100f, 1f, 0f, FloatArray(6) { 1f }, listOf(w))
    val v = Volley(shooter, still(200), listOf(a), 0)
    val gate = ShooterFlux(shooter)
    var last = -1f
    for (i in 0 until 200) { gate.tick(i); v.step(i, gate); last = a.shotSpread }
    check(last >= 17.9f, "spread tracker: sustained bursts reach the max spread (no decay in the cooldown)") { "$last" }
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
    // v3.5 4c: the shot lands at the target's rim (vanilla's effR, here the shield's 50 + 10), not its centre
    near(fc.hits.first().time, 0.54f, 0.01f, "fire: hits arrive after the travel time to the rim")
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

    // step-wise (the vanilla sim): a MIRV of projectile warheads (a Sabot) credits its hits to its launcher
    val sabotSub = SubmunitionInfo(200f, 0f, DamageKind.KINETIC, null, 1000f)
    val sabot = missileInfo(mirv = MirvInfo(600f, 0f, 5, 20f, 0f, 1000f, true, sabotSub))
    fun stepSabot(radius: Float) = MissileSim(defense(radius = radius), 0, still(400)).also { sim ->
        sim.launch(missile(1500f, info = sabot).let { m -> InFlightMissile(m.x, m.y, m.vx, m.vy, m.facing, 0f, 1, m.damage, 0f,
            m.kind, false, m.info, 0f, m.targetId, sourceId = "S") })
        for (i in 0 until 400) sim.advanceTo(i)
    }
    val stepMirv = stepSabot(radius = 200f)
    check(stepMirv.hits.size == 5 && stepMirv.hits.all { it.sourceId == "S" }, "mirv step-wise: projectile warheads' hits are the launcher's") {
        "${stepMirv.hits.size} ${stepMirv.hits.map { it.sourceId }}" }
    // ... and each flies straight from the split (MirvAI.java:238-264): split ~650 out, the +-10-degree outer pair
    // passes a 50-radius target (+10) ~110 to the side, the +-5-degree pair (~57) and the middle one hit
    val smallMirv = stepSabot(radius = 50f)
    check(smallMirv.hits.size == 3, "mirv step-wise: a projectile warhead off the target misses") { "${smallMirv.hits.size}" }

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
    // the step-wise engagement (the vanilla sim): the same ally shoots the light missile down as it flies step by step
    val stepPd = PdFire(beamPd, still(400, x = 300f, y = 150f), null, stepwise = true)
    val stepped = MissileSim(defense(), 0, still(400), fleetPd = listOf(stepPd))
    stepped.launch(light)
    for (i in 0 until 400) stepped.advanceTo(i)
    check(stepped.hits.isEmpty() && stepped.intercepted == 1, "pd step-wise: an ally's PD shoots down the missile") {
        "${stepped.hits.size} ${stepped.intercepted}" }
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
    // the read-only live view (the collision-avoidance scan): every live missile, as the sim flies it, unchanged
    var seen = 0; var nearX = Float.MAX_VALUE; var dmg = 0f
    counter.forEachLive { x, _, _, _, _, _, damage, _, _, _, _, _, _, _, _ -> seen++; nearX = minOf(nearX, x); dmg += damage }
    check(seen == 3 && nearX <= 1000f && abs(dmg - 1100f) < 0.01f, "missiles: the live view lists every live missile") {
        "$seen $nearX $dmg" }
    check(counter.heavyCount(0f, 0f, 1500f) == 1, "missiles: the live view changes nothing")
    // vanilla's Missile.isGuided (a GuidedMissileAI): by the spec's missile type; unknown: it turns
    fun typed(t: String, turn: Float = 120f) = MissileInfo(maxSpeed = 500f, acceleration = 1000f, maxTurnRate = turn,
        turnAcceleration = 240f, launchSpeed = 50f, maxFlightTime = 10f, flameoutTime = 1f, fadeTime = 0.5f, armingTime = 0f,
        noCollisionWhileFading = false, reduceDamageWhileFading = true, aiType = t)
    check(typed("MISSILE").isGuidedMissile() && typed("MIRV").isGuidedMissile() && typed("HEATSEEKER").isGuidedMissile() &&
        !typed("ROCKET").isGuidedMissile() && typed("").isGuidedMissile() && !typed("", turn = 0f).isGuidedMissile(),
        "missiles: guided as vanilla's AI types make them")
    var guided = 0
    var he = 0
    counter.forEachLive { _, _, _, _, _, _, _, _, _, _, _, _, _, g, k -> if (g) guided++; if (k == DamageKind.HIGH_EXPLOSIVE) he++ }
    val xy = FloatList(); val gl = FloatList()
    counter.liveTo(xy, gl)
    check(guided == 3 && he == 3 && gl.size == 3 && xy.size == 6, "missiles: the live view and list carry the guided flag")
}

/** Vanilla autofire under DO_NOT_USE_FLUX (AutofireManagerV2.java:88, :231): flux-using groups off, others untouched. */
private fun noFluxDiscipline() {
    val ws = listOf(gun(fluxCost = 50f), gun(fluxCost = 0f))
    val gate = object : FluxGate {
        override fun silenced() = false
        override fun affords(cost: Float) = true
        override fun spend(cost: Float) {}
        override fun level() = 0.1f
        override fun available() = 9000f
    }
    val on = BooleanArray(2) { true }
    FireDiscipline(HullClass.DESTROYER, 500f, 0f).toggle(ws, gate, null, on, noFlux = true)
    check(!on[0] && on[1], "discipline: DO_NOT_USE_FLUX switches a flux-using group off, keeps a free one on")
    val off = BooleanArray(2) { false }
    FireDiscipline(HullClass.DESTROYER, 500f, 0f).toggle(ws, gate, null, off, noFlux = true)
    check(!off[0] && !off[1], "discipline: DO_NOT_USE_FLUX turns nothing on")
    val normal = BooleanArray(2) { false }
    FireDiscipline(HullClass.DESTROYER, 500f, 0f).toggle(ws, gate, null, normal)
    check(normal[0], "discipline: without it, low flux turns the flux-using group on")
}

/** Vanilla charges no shield upkeep on a frame after a shield hit (G.java:613-615): 3 hit frames waive 3/60 s. */
private fun upkeepAfterHits() {
    val def = defense(upkeep = 60f, dissipation = 0f)
    val plain = resolve(def, emptyList(), steps = 20)
    // 3 hits of 0.5 on frames 0, 1 and 2 of the first step: +1.5 flux, 3 frames x 1 flux of upkeep waived
    val hits = listOf(0f, 0.017f, 0.034f).map { hit(it, 0.5f, DamageKind.ENERGY) }
    val hitRun = resolve(def, hits, steps = 20)
    near(hitRun.flux.last(), plain.flux.last() - 1.5f, 0.05f, "upkeep: waived on the frames after shield hits")
    // two hits on the same frame waive it once
    val same = resolve(def, listOf(hit(0f, 0.5f, DamageKind.ENERGY), hit(0.001f, 0.5f, DamageKind.ENERGY)), steps = 20)
    near(same.flux.last(), plain.flux.last() + 1f - 1f, 0.05f, "upkeep: hits on one frame waive one frame")
}

/** Upkeep that would pass the max flux turns the shield off, adding nothing (int.java:36-40). */
private fun upkeepOverMax() {
    val full = resolve(defense(upkeep = 100f, dissipation = 0f, flux = 998f, maxFlux = 1000f), emptyList(), steps = 4)
    near(full.flux[0], 998f, 0.01f, "upkeep: over the max -> no flux added")
    check(!full.shieldUp[0], "upkeep: over the max -> the shield goes off")
    val room = resolve(defense(upkeep = 100f, dissipation = 0f, flux = 900f, maxFlux = 1000f), emptyList(), steps = 4)
    near(room.flux[0], 905f, 0.01f, "upkeep: room under the max -> charged as before")

    // 1) zero-cooldown continuous BURST_BEAM (IR Autolance-like): full burst rate with no wasted 0.05s cooldown step
    val irGun = SimWeapon(
        mountX = 0f, mountY = 0f, slotAngle = 0f, arc = 360f, turnRate = 360f, angle = 0f, range = 1200f,
        mode = FireMode.BURST_BEAM, damage = 500f, emp = 0f, kind = DamageKind.FRAGMENTATION, softFlux = true,
        chargeUp = 0f, burstSize = 1, burstDelay = 0f, burstDuration = 0.1f, cooldown = 0f, fluxCost = 0f,
        phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0, disabledFor = 0f, ammo = 40, maxAmmo = 60,
        ammoPerSecond = 2f, reloadSize = 10f, speed = 1_000_000f, spread = 0f, conservative = false, noAim = false,
        missile = null, sustainedDps = 500f, beamBurst = 0.1f,
    )
    val irDef = defense(shieldOn = false, hull = 10_000f, armor = armorInfo(0f, 0f))
    val irTl = Timeline(20); irTl.x.fill(500f)
    val irFc = FireControl(irDef, 0, irTl)
    val irSh = shooter(irGun)
    irFc.fire(irSh, Timeline(20).also { /* stays at (0,0) */ })
    val irSum = irFc.hits.sumOf { it.damage.toDouble() }.toFloat()
    near(irSum, 500f, 30f, "burstBeam: zero-cooldown continuous BURST_BEAM deals full 500/s over 1s")

    // 2) FireDiscipline seeded fluxHistory + autofireOn keeps costly group ON while flux falls
    val irGroup = (0 until 4).map {
        gun(fluxCost = 15f, burstDuration = 0.1f, cooldown = 0f, mode = FireMode.BURST_BEAM).let { g0 ->
            SimWeapon(g0.mountX, g0.mountY, g0.slotAngle, g0.arc, g0.turnRate, g0.angle, g0.range, g0.mode,
                g0.damage, g0.emp, g0.kind, g0.softFlux, g0.chargeUp, g0.burstSize, g0.burstDelay, 0.1f, 0f,
                15f, WeaponPhase.READY, 0f, 0, 0f, 40, 60, 2f, 10f, 1_000_000f, 0f, false, false, null, 500f,
                group = 3)
        }
    }
    val fallGate = object : FluxGate {
        override fun silenced() = false
        override fun affords(cost: Float) = true
        override fun spend(cost: Float) {}
        override fun level() = 0.50f
        override fun available() = 7900f
    }
    val keepOn = BooleanArray(4) { true }
    FireDiscipline(HullClass.CAPITAL, 1000f, 200f,
        initialHistory = floatArrayOf(0.65f, 0.60f, 0.55f), knownAutofire = true)
        .toggle(irGroup, fallGate, HullClass.DESTROYER, keepOn)
    check(keepOn.all { it }, "discipline: seeded falling flux + autofireOn keeps high-cost group ON at 50% flux")
    val flatOff = BooleanArray(4) { true }
    FireDiscipline(HullClass.CAPITAL, 1000f, 200f)
        .toggle(irGroup, fallGate, HullClass.DESTROYER, flatOff)
    check(flatOff.none { it }, "discipline: without prior falling history, same group shuts OFF at step 0")

    // 3) Volley USE_LESS_VS_SHIELDS avoids switching off an unshielded target onto a shielded priority
    val irAntiArmor = SimWeapon(
        mountX = 0f, mountY = 0f, slotAngle = 0f, arc = 120f, turnRate = 360f, angle = 0f, range = 1600f,
        mode = FireMode.BURST_BEAM, damage = 500f, emp = 0f, kind = DamageKind.FRAGMENTATION, softFlux = true,
        chargeUp = 0f, burstSize = 1, burstDelay = 0f, burstDuration = 0.1f, cooldown = 0f, fluxCost = 15f,
        phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0, disabledFor = 0f, ammo = 30, maxAmmo = 60,
        ammoPerSecond = 2f, reloadSize = 10f, speed = 1_000_000f, spread = 0f, conservative = false, noAim = false,
        missile = null, sustainedDps = 500f, lessVsShields = true, beamBurst = 0.1f, group = 3,
    )
    val shieldedPri = FireControl(defense(id = "PRI", owner = 0, shieldOn = true, arc = 300f), 0,
        Timeline(10).also { it.x.fill(800f); it.y.fill(-200f); it.facing.fill(180f) })
    val unshieldedAlt = FireControl(defense(id = "ALT", owner = 0, shieldOn = false), 0,
        Timeline(10).also { it.x.fill(800f); it.y.fill(200f) })
    val vSh = SimShooter("PEG", 1, 0f, 0f, 15800f, 1000f, 1f, 0f, FloatArray(6) { 1f }, listOf(irAntiArmor))
    val vVolley = Volley(vSh, Timeline(10), listOf(shieldedPri, unshieldedAlt), shipTarget = 0)
    vVolley.priority = 0
    vVolley.step(0, fallGate)
    check(vVolley.targetOf(0) == 1, "volley: USE_LESS_VS_SHIELDS prefers unshielded target over shielded priority") {
        "picked target ${vVolley.targetOf(0)}"
    }

    // 4) GUIDED_POOR MIRV (sabot-like, mode=PROJECTILE, missile!=null) launches as InFlightMissile and splits
    val sabotSub = SubmunitionInfo(200f, 200f, DamageKind.KINETIC, null, 1250f)
    val sabotInfo = missileInfo(maxSpeed = 150f, turn = 150f, mirv = MirvInfo(450f, 0f, 5, 20f, 50f, 1250f, true, sabotSub, canSplitEarly = true))
        .let { m -> MissileInfo(m.maxSpeed, m.acceleration, m.maxTurnRate, m.turnAcceleration, m.launchSpeed,
            m.maxFlightTime, m.flameoutTime, m.fadeTime, m.armingTime, m.noCollisionWhileFading,
            m.reduceDamageWhileFading, m.isMine, m.mineRange, m.mirv, m.dem, m.hitpoints, m.radius, "MIRV") }
    val sabotWpn = gun(mode = FireMode.PROJECTILE, missile = sabotInfo, damage = 100f, ammo = 4, speed = 150f, range = 1200f)
    val sabotFc = FireControl(defense(shieldOn = false), 0, Timeline(10).also { it.x.fill(600f) })
    sabotFc.shoot(sabotWpn, shooter(sabotWpn), Timeline(10), 0, 0.05f, 0f, 0f, 0f, 600f, true, 1f)
    check(sabotFc.hits.isEmpty() && sabotFc.launched.size == 1 && sabotFc.launched[0].info.mirv != null &&
        sabotFc.launched[0].info.maxTurnRate > 0f,
        "guidedPoor: PROJECTILE MIRV spawns guided InFlightMissile instead of falling back to 100-dmg bullet")
    val sabotSim = MissileSim(defense(shieldOn = true, arc = 360f, maxFlux = 5000f, dissipation = 0f), 0, still(100))
    sabotSim.run(sabotFc.launched)
    near(sabotSim.hits.sumOf { it.damage.toDouble() }.toFloat(), 1000f, 1f,
        "guidedPoor: spawned MIRV splits into 5x200=1000 kinetic hits")

    // 5) GUIDED_POOR guided torpedo keeps turnRate; ROCKET keeps 0 turnRate
    val atroposBase = missileInfo(turn = 75f)
    val atroposInfo = MissileInfo(atroposBase.maxSpeed, atroposBase.acceleration, atroposBase.maxTurnRate,
        atroposBase.turnAcceleration, atroposBase.launchSpeed, atroposBase.maxFlightTime, atroposBase.flameoutTime,
        atroposBase.fadeTime, atroposBase.armingTime, atroposBase.noCollisionWhileFading,
        atroposBase.reduceDamageWhileFading, atroposBase.isMine, atroposBase.mineRange, null, null,
        atroposBase.hitpoints, atroposBase.radius, "MISSILE")
    val rocketInfo = MissileInfo(atroposBase.maxSpeed, atroposBase.acceleration, 30f,
        atroposBase.turnAcceleration, atroposBase.launchSpeed, atroposBase.maxFlightTime, atroposBase.flameoutTime,
        atroposBase.fadeTime, atroposBase.armingTime, atroposBase.noCollisionWhileFading,
        atroposBase.reduceDamageWhileFading, atroposBase.isMine, atroposBase.mineRange, null, null,
        atroposBase.hitpoints, atroposBase.radius, "ROCKET")
    val mixFc = FireControl(defense(shieldOn = false), 0, Timeline(10).also { it.x.fill(600f) })
    val atW = gun(mode = FireMode.PROJECTILE, missile = atroposInfo, damage = 1000f, ammo = 2)
    val rkW = gun(mode = FireMode.PROJECTILE, missile = rocketInfo, damage = 1500f, ammo = 2)
    mixFc.shoot(atW, shooter(atW), Timeline(10), 0, 0.05f, 0f, 0f, 0f, 600f, true, 1f)
    mixFc.shoot(rkW, shooter(rkW), Timeline(10), 0, 0.05f, 0f, 0f, 0f, 600f, true, 1f)
    check(mixFc.launched.size == 2 && mixFc.launched[0].info.maxTurnRate == 75f && mixFc.launched[1].info.maxTurnRate == 0f,
        "guidedPoor: MISSILE keeps turnRate=75 while ROCKET flattens to 0")

    // 6) Forced manual missile launch fires even when fast lateral target fails slow ballistic lead fits()
    val fastLateral = FireControl(defense(id = "FAST", owner = 0, shieldOn = false), 0,
        Timeline(10).also { tl -> for (k in 0 until 10) { tl.x[k] = 700f; tl.y[k] = (k + 1) * 220f * DT } })
    val hardpointSabot = gun(arc = 5f, speed = 150f, range = 1200f, missile = sabotInfo,
        mode = FireMode.PROJECTILE, damage = 100f, ammo = 4)
    val unforcedVolley = Volley(SimShooter("S", 1, 0f, 0f, 5000f, 500f, 1f, 0f, FloatArray(6) { 1f },
        listOf(hardpointSabot)), Timeline(10), listOf(fastLateral), shipTarget = 0)
    unforcedVolley.aimAt = intArrayOf(0); unforcedVolley.hold = booleanArrayOf(false); unforcedVolley.force = booleanArrayOf(false)
    unforcedVolley.step(0, fallGate)
    check(fastLateral.launched.isEmpty(), "forcedMissile: without force, tight hardpoint holds vs fast lateral target")
    val forcedVolley = Volley(SimShooter("S", 1, 0f, 0f, 5000f, 500f, 1f, 0f, FloatArray(6) { 1f },
        listOf(hardpointSabot)), Timeline(10), listOf(fastLateral), shipTarget = 0)
    forcedVolley.aimAt = intArrayOf(0); forcedVolley.hold = booleanArrayOf(false); forcedVolley.force = booleanArrayOf(true)
    forcedVolley.step(0, fallGate)
    check(fastLateral.launched.size == 1, "forcedMissile: force[k]=true launches tight hardpoint missile cleanly")
}

private fun mirvAndDemTests() {
    // 7) heavyCount keeps receding DEMs in WAIT (etaMod < 0) and relative-closing missiles, but drops receding DEMs in FIRE
    val demHeavy = DemInfo(
        minDelay = 1f, triggerDistance = 725f, preferredMin = 725f, preferredMax = 725f, turnRateBoost = 100f,
        targetingArc = 10f, targetingTime = 3f, firingTime = 1f, allowedDriftFraction = 0.33f,
        payloadIsBeam = true, payloadDamage = 8000f, payloadEmp = 0f, payloadKind = DamageKind.ENERGY,
        payloadSoftFlux = true, payloadDuration = 0.5f,
    )
    val demInfo = MissileInfo(maxSpeed = 150f, acceleration = 400f, maxTurnRate = 50f, turnAcceleration = 150f,
        launchSpeed = 0f, maxFlightTime = 12.5f, flameoutTime = 4f, fadeTime = 0.5f, armingTime = 0f,
        noCollisionWhileFading = false, reduceDamageWhileFading = false, isMine = false, mineRange = 0f,
        mirv = null, dem = demHeavy, hitpoints = 600f, radius = 12f, aiType = "MISSILE")
    val waitSim = MissileSim(defense(id = "P", shieldOn = false), 0, still(10))
    waitSim.launch(InFlightMissile(500f, 0f, -100f, 0f, 180f, 0f, 1, 4000f, 0f, DamageKind.ENERGY, true, demInfo, 1f, "P", demState = DemState.WAIT))
    check(waitSim.heavyCount(1000f, 0f, 3500f, 0f, 0f) == 1,
        "heavyCount: counts receding DEM while etaMod < 0 (DemState.WAIT)")
    val fireSim = MissileSim(defense(id = "P", shieldOn = false), 0, still(10))
    fireSim.launch(InFlightMissile(500f, 0f, -100f, 0f, 180f, 0f, 1, 4000f, 0f, DamageKind.ENERGY, true, demInfo, 1f, "P", demState = DemState.FIRE))
    check(fireSim.heavyCount(1000f, 0f, 3500f, 0f, 0f) == 0,
        "heavyCount: drops receding DEM once etaMod == 0 (DemState.FIRE)")
    // the motion lane's read API: live DEMs past their wait and still powered, with their laser and payload
    val demSeen = ArrayList<String>()
    val demSim = MissileSim(defense(id = "P", shieldOn = false), 0, still(10))
    demSim.launch(InFlightMissile(500f, 0f, -100f, 0f, 180f, 0f, 1, 4000f, 0f, DamageKind.ENERGY, true, demInfo, 1f, "P", demState = DemState.WAIT))
    demSim.launch(InFlightMissile(400f, 50f, 0f, 0f, 170f, 0f, 1, 4000f, 0f, DamageKind.ENERGY, true, demInfo, 2f, "P", demState = DemState.TURN_TO_TARGET))
    demSim.launch(InFlightMissile(300f, 0f, 0f, 0f, 180f, 0f, 1, 4000f, 0f, DamageKind.ENERGY, true, demInfo, 13f, "P", demState = DemState.SIGNAL))
    demSim.demFlights { v -> demSeen += "%.0f,%.0f,%.0f,%d,%s,%.0f,%b".format(v.x, v.y, v.facing, v.owner, v.state, v.payloadDamage, v.payloadIsBeam) }
    check(demSeen == listOf("400,50,170,1,TURN_TO_TARGET,8000,true"), "demFlights: one active powered DEM (not WAIT, not fizzling)") { demSeen.joinToString(";") }
    val relSim = MissileSim(defense(id = "P", shieldOn = false), 0, still(10))
    val stdInfo = missileInfo(turn = 75f)
    relSim.launch(InFlightMissile(500f, 0f, -100f, 0f, 180f, 0f, 1, 1000f, 0f, DamageKind.HIGH_EXPLOSIVE, false, stdInfo, 1f, "P"))
    check(relSim.heavyCount(1000f, 0f, 3500f, 0f, 0f) == 0 && relSim.heavyCount(1000f, 0f, 3500f, -200f, 0f) == 1,
        "heavyCount: uses relative closing speed with target velocity")
    // 7b) the kill volley's heavy count (OO0O.java:2753-2790): a guided missile only toward its AI target; a DEM past
    // WAIT (DEMScript's AI, not a GuidedMissileAI) toward every ship of the other side; own-side no-FF missiles never
    val volleySim = MissileSim(defense(id = "P", shieldOn = false), 0, still(10))
    volleySim.launch(InFlightMissile(500f, 0f, -100f, 0f, 180f, 0f, 1, 4000f, 0f, DamageKind.ENERGY, true, demInfo, 1f, "P", demState = DemState.WAIT))
    volleySim.launch(InFlightMissile(400f, 0f, -100f, 0f, 180f, 0f, 1, 4000f, 0f, DamageKind.ENERGY, true, demInfo, 2f, "P", demState = DemState.TURN_TO_TARGET))
    check(volleySim.heavyCountFor("P", 0, 1000f, 0f, 3500f, 0f, 0f) == 2 && volleySim.heavyCountFor("Q", 0, 1000f, 0f, 3500f, 0f, 0f) == 1,
        "heavyCountFor: a waiting DEM counts toward its target only, a triggered one toward any ship of the other side")
    check(volleySim.heavyCountFor("R", 1, 1000f, 0f, 3500f, 0f, 0f) == 0, "heavyCountFor: no own-side missile without friendly fire")
    val ffSim = MissileSim(defense(id = "P", shieldOn = false), 0, still(10))
    ffSim.launch(InFlightMissile(500f, 0f, 100f, 0f, 0f, 0f, 1, 1000f, 0f, DamageKind.HIGH_EXPLOSIVE, false,
        missileInfo(turn = 0f), 1f, null, friendlyFire = true))
    check(ffSim.heavyCountFor("R", 1, 1000f, 0f, 3500f, 0f, 0f) == 1 && ffSim.heavyCountFor("Q", 0, 1000f, 0f, 3500f, 0f, 0f) == 1,
        "heavyCountFor: an unguided friendly-fire rocket closing on a ship counts for either side")

    // 8) CIRCLE_TARGET curves around target instead of flying straight in (Hydra warheads)
    val circleInfo = MissileInfo(maxSpeed = 200f, acceleration = 400f, maxTurnRate = 200f, turnAcceleration = 800f,
        launchSpeed = 50f, maxFlightTime = 10f, flameoutTime = 4f, fadeTime = 0.5f, armingTime = 0f,
        noCollisionWhileFading = false, reduceDamageWhileFading = false, isMine = false, mineRange = 0f,
        mirv = null, dem = null, hitpoints = 50f, radius = 8f, aiType = "CIRCLE_TARGET")
    val circleTl = Timeline(40)
    val circleSim = MissileSim(defense(id = "P", shieldOn = false), 0, circleTl)
    val liveCircle = ArrayList<String>()
    circleSim.launch(InFlightMissile(400f, 0f, 0f, 150f, 90f, 0f, 1, 500f, 0f, DamageKind.ENERGY, false, circleInfo, 0.5f, "P"))
    for (step in 0 until 40) {
        circleSim.advanceTo(step)
        if (circleSim.hasLive()) {
            val out = org.starficz.combataitweaks.sim.FloatList()
            circleSim.liveTo(out)
            if (out.size >= 2) liveCircle += "${out[0]},${out[1]}"
        }
    }
    val lastPt = liveCircle.lastOrNull()?.split(",")?.map { it.toFloat() }
    val endAngleDeg = if (lastPt != null) kotlin.math.abs(Math.toDegrees(kotlin.math.atan2(lastPt[1].toDouble(), lastPt[0].toDouble()))) else 0.0
    check(circleSim.hits.isEmpty() && endAngleDeg >= 20.0,
        "circleTarget: orbits laterally around target instead of flying straight into nose (endDeg=$endAngleDeg)") {
        "hits=${circleSim.hits} last=$lastPt endDeg=$endAngleDeg"
    }

    // 9) MIRV missile submunitions inherit mirv.hitpoints (surviving light PD instead of 1 HP)
    val subOneHp = missileInfo(maxSpeed = 350f, hp = 1f)
    val mirvWithHp = MissileInfo(maxSpeed = 200f, acceleration = 400f, maxTurnRate = 100f, turnAcceleration = 200f,
        launchSpeed = 50f, maxFlightTime = 10f, flameoutTime = 4f, fadeTime = 0.5f, armingTime = 0f,
        noCollisionWhileFading = false, reduceDamageWhileFading = false, isMine = false, mineRange = 0f,
        mirv = MirvInfo(splitRange = 900f, minTimeToSplit = 0f, numShots = 4, arc = 20f, arcOffset = 0f,
            spreadSpeed = 200f, evenSpread = true, sub = SubmunitionInfo(500f, 0f, DamageKind.HIGH_EXPLOSIVE, subOneHp, 200f),
            hitpoints = 250f),
        dem = null, hitpoints = 400f, radius = 14f, aiType = "MIRV")
    val lightPd = PointDefense(listOf(pdGun(speed = PdWeapon.BEAM_SPEED, dps = 50f, range = 700f)), 50f)
    val mirvHpSim = MissileSim(defense(id = "P", shieldOn = false), 0, still(400), pd = lightPd)
    mirvHpSim.launch(InFlightMissile(800f, 0f, -200f, 0f, 180f, 0f, 1, 1500f, 0f, DamageKind.ENERGY, false, mirvWithHp, 0.5f, "P"))
    mirvHpSim.advanceTo(200)
    check(mirvHpSim.hits.size == 4 && mirvHpSim.intercepted == 0,
        "mirvHp: submunitions inherit mirv.hitpoints=250 and survive 50 DPS PD (hits=${mirvHpSim.hits.size}, int=${mirvHpSim.intercepted})") {
        "hits=${mirvHpSim.hits.size} intercepted=${mirvHpSim.intercepted}"
    }

    // 10) Legacy snapshot fallback when mirv.hitpoints == 0f and sub.missile.hitpoints == 1f
    val legacyMirvHigh = MissileInfo(maxSpeed = 200f, acceleration = 400f, maxTurnRate = 100f, turnAcceleration = 200f,
        launchSpeed = 50f, maxFlightTime = 10f, flameoutTime = 4f, fadeTime = 0.5f, armingTime = 0f,
        noCollisionWhileFading = false, reduceDamageWhileFading = false, isMine = false, mineRange = 0f,
        mirv = MirvInfo(splitRange = 900f, minTimeToSplit = 0f, numShots = 4, arc = 20f, arcOffset = 0f,
            spreadSpeed = 200f, evenSpread = true, sub = SubmunitionInfo(500f, 0f, DamageKind.HIGH_EXPLOSIVE, subOneHp, 200f),
            hitpoints = 0f),
        dem = null, hitpoints = 400f, radius = 14f, aiType = "MIRV")
    val legacyHighSim = MissileSim(defense(id = "P", shieldOn = false), 0, still(400), pd = lightPd)
    legacyHighSim.launch(InFlightMissile(800f, 0f, -200f, 0f, 180f, 0f, 1, 1500f, 0f, DamageKind.ENERGY, false, legacyMirvHigh, 0.5f, "P"))
    legacyHighSim.advanceTo(200)
    check(legacyHighSim.hits.size == 4 && legacyHighSim.intercepted == 0,
        "mirvHpLegacy: parent HP 400 fallback caps sub HP at 250 so children survive 50 DPS PD") {
        "hits=${legacyHighSim.hits.size} intercepted=${legacyHighSim.intercepted}"
    }
    val legacyMirvMed = MissileInfo(maxSpeed = 200f, acceleration = 400f, maxTurnRate = 100f, turnAcceleration = 200f,
        launchSpeed = 50f, maxFlightTime = 10f, flameoutTime = 4f, fadeTime = 0.5f, armingTime = 0f,
        noCollisionWhileFading = false, reduceDamageWhileFading = false, isMine = false, mineRange = 0f,
        mirv = MirvInfo(splitRange = 900f, minTimeToSplit = 0f, numShots = 2, arc = 10f, arcOffset = 0f,
            spreadSpeed = 200f, evenSpread = true, sub = SubmunitionInfo(500f, 0f, DamageKind.FRAGMENTATION, subOneHp, 200f),
            hitpoints = 0f),
        dem = null, hitpoints = 150f, radius = 14f, aiType = "MIRV")
    val medPd = PointDefense(listOf(pdGun(speed = PdWeapon.BEAM_SPEED, dps = 160f, range = 700f)), 50f)
    val legacyMedSim = MissileSim(defense(id = "P", shieldOn = false), 0, still(400), pd = medPd)
    legacyMedSim.launch(InFlightMissile(800f, 0f, -200f, 0f, 180f, 0f, 1, 1500f, 0f, DamageKind.FRAGMENTATION, false, legacyMirvMed, 0.5f, "P"))
    legacyMedSim.advanceTo(200)
    check(legacyMedSim.intercepted >= 1 && legacyMedSim.hits.size < 2,
        "mirvHpLegacy: parent HP 150 gives 150 HP submunitions (shot down under 160 DPS PD)") {
        "hits=${legacyMedSim.hits.size} intercepted=${legacyMedSim.intercepted}"
    }

    // 11) withBoost / FireControl applies missileHealth to parent & MIRV, missileSpeed to parent & subMissile
    val boostWpn = gun(mode = FireMode.GUIDED_MISSILE, missile = mirvWithHp, damage = 1500f, ammo = 4)
    val boostedShooter = SimShooter("S", 1, 0f, 0f, 5000f, 500f, 1f, 0f, FloatArray(6) { 1f },
        listOf(boostWpn), missileSpeed = Bonus(percent = 25f), missileHealth = Bonus(percent = 25f))
    val boostFc = FireControl(defense(shieldOn = false), 0, still(10))
    boostFc.shoot(boostWpn, boostedShooter, Timeline(10), 0, 0.05f, 0f, 0f, 0f, 800f, true, 1f)
    val launchedBoost = boostFc.launched.single().info
    near(launchedBoost.maxSpeed, 250f, 0.01f, "withBoost: parent maxSpeed +25%")
    near(launchedBoost.hitpoints, 500f, 0.01f, "withBoost: parent hitpoints +25%")
    near(launchedBoost.mirv!!.hitpoints, 312.5f, 0.01f, "withBoost: mirv.hitpoints +25%")
    near(launchedBoost.mirv!!.sub.missile!!.maxSpeed, 437.5f, 0.01f, "withBoost: sub.missile maxSpeed +25%")

    // 12) SnapshotCodec round-trip preserves MirvInfo.hitpoints and SimShooter.missileHealth
    val encoded = JsonW().also { SnapshotCodec.encSimShooter(it, boostedShooter) }.sb.toString()
    val decShooter = SnapshotCodec.decSimShooter(JsonR(encoded).parseObj())
    near(decShooter.missileHealth.percent, 25f, 0.01f, "codec: SimShooter.missileHealth round-trip")
    near(decShooter.weapons.single().missile!!.mirv!!.hitpoints, 250f, 0.01f, "codec: MirvInfo.hitpoints round-trip")
}

private fun eccmMissileTests() {
    val subWarhead = MissileInfo(
        maxSpeed = 200f, acceleration = 400f, maxTurnRate = 200f, turnAcceleration = 800f,
        launchSpeed = 50f, maxFlightTime = 10f, flameoutTime = 4f, fadeTime = 0.5f, armingTime = 0f,
        noCollisionWhileFading = false, reduceDamageWhileFading = false, isMine = false, mineRange = 0f,
        mirv = null, dem = null, hitpoints = 1f, radius = 8f, aiType = "CIRCLE_TARGET",
    )
    val hydraBase = MissileInfo(
        maxSpeed = 300f, acceleration = 500f, maxTurnRate = 150f, turnAcceleration = 600f,
        launchSpeed = 75f, maxFlightTime = 7f, flameoutTime = 4f, fadeTime = 0.5f, armingTime = 0f,
        noCollisionWhileFading = false, reduceDamageWhileFading = false, isMine = false, mineRange = 0f,
        mirv = MirvInfo(splitRange = 1025f, minTimeToSplit = 1f, numShots = 6, arc = 180f, arcOffset = 180f,
            spreadSpeed = 250f, evenSpread = true, sub = SubmunitionInfo(500f, 0f, DamageKind.ENERGY, subWarhead, 250f),
            hitpoints = 250f),
        dem = null, hitpoints = 400f, radius = 14f, aiType = "MIRV",
    )
    val mineInfo = MissileInfo(
        maxSpeed = 100f, acceleration = 200f, maxTurnRate = 90f, turnAcceleration = 180f,
        launchSpeed = 0f, maxFlightTime = 5f, flameoutTime = 1f, fadeTime = 0.5f, armingTime = 0f,
        noCollisionWhileFading = false, reduceDamageWhileFading = false, isMine = true, mineRange = 150f,
        hitpoints = 100f, radius = 12f, aiType = "PHASE_MINE",
    )

    // 1) Explicit bonuses apply to parent & sub.missile, while isMine stays unboosted
    val explBoosted = hydraBase.withBoost(
        speed = Bonus(percent = 25f), health = Bonus(percent = 25f),
        accel = Bonus(percent = 150f), turnRate = Bonus(percent = 50f),
        turnAccel = Bonus(percent = 150f), range = Bonus(mult = 0.8f),
    )
    near(explBoosted.maxSpeed, 375f, 0.01f, "eccm explicit: parent maxSpeed")
    near(explBoosted.acceleration, 1250f, 0.01f, "eccm explicit: parent accel")
    near(explBoosted.maxTurnRate, 225f, 0.01f, "eccm explicit: parent turnRate")
    near(explBoosted.turnAcceleration, 1500f, 0.01f, "eccm explicit: parent turnAccel")
    near(explBoosted.maxFlightTime, 5.6f, 0.01f, "eccm explicit: parent maxFlightTime")
    val explSub = explBoosted.mirv!!.sub.missile!!
    near(explSub.maxSpeed, 250f, 0.01f, "eccm explicit: sub maxSpeed")
    near(explSub.acceleration, 1000f, 0.01f, "eccm explicit: sub accel")
    near(explSub.maxTurnRate, 300f, 0.01f, "eccm explicit: sub turnRate")
    near(explSub.turnAcceleration, 2000f, 0.01f, "eccm explicit: sub turnAccel")
    near(explSub.maxFlightTime, 8.0f, 0.01f, "eccm explicit: sub maxFlightTime")
    val mineBoosted = mineInfo.withBoost(Bonus(25f), Bonus(25f), Bonus(150f), Bonus(50f), Bonus(150f), Bonus(mult = 0.8f))
    near(mineBoosted.maxSpeed, 100f, 0.01f, "eccm mine: maxSpeed untouched")
    near(mineBoosted.acceleration, 200f, 0.01f, "eccm mine: accel untouched")
    near(mineBoosted.maxFlightTime, 5f, 0.01f, "eccm mine: maxFlightTime untouched")

    // 2) Legacy ECCM fallback infers +150% accel, +50% turnRate, +150% turnAccel, 0.8x range when only missileSpeed >= 25%
    val w = gun(mode = FireMode.GUIDED_MISSILE, missile = hydraBase, damage = 1500f, ammo = 10)
    val legacyShooter = SimShooter("LEG", 1, 0f, 0f, 5000f, 500f, 1f, 0f, FloatArray(6) { 1f },
        listOf(w), missileSpeed = Bonus(percent = 25f), missileHealth = Bonus(percent = 25f))
    val legacyFc = FireControl(defense(shieldOn = false), 0, still(10))
    legacyFc.shoot(w, legacyShooter, Timeline(10), 0, 0.05f, 0f, 0f, 0f, 2000f, true, 1f)
    val legInfo = legacyFc.launched.single().info
    near(legInfo.acceleration, 1250f, 0.01f, "eccm legacy: inferred parent accel 1250")
    near(legInfo.maxTurnRate, 225f, 0.01f, "eccm legacy: inferred parent turnRate 225")
    near(legInfo.turnAcceleration, 1500f, 0.01f, "eccm legacy: inferred parent turnAccel 1500")
    near(legInfo.maxFlightTime, 5.6f, 0.01f, "eccm legacy: inferred parent maxFlightTime 5.6")
    near(legInfo.mirv!!.sub.missile!!.maxTurnRate, 300f, 0.01f, "eccm legacy: inferred sub turnRate 300")

    // 3) SnapshotCodec round-trip preserves all 4 engine/range bonuses
    val eccmShooter = SimShooter("ECCM", 1, 0f, 0f, 5000f, 500f, 1f, 0f, FloatArray(6) { 1f },
        listOf(w), missileSpeed = Bonus(percent = 25f), missileHealth = Bonus(percent = 25f),
        missileAccel = Bonus(percent = 150f), missileTurnRate = Bonus(percent = 50f),
        missileTurnAccel = Bonus(percent = 150f), missileRange = Bonus(mult = 0.8f))
    val encEccm = JsonW().also { SnapshotCodec.encSimShooter(it, eccmShooter) }.sb.toString()
    val decEccm = SnapshotCodec.decSimShooter(JsonR(encEccm).parseObj())
    near(decEccm.missileAccel.percent, 150f, 0.01f, "codec: missileAccel")
    near(decEccm.missileTurnRate.percent, 50f, 0.01f, "codec: missileTurnRate")
    near(decEccm.missileTurnAccel.percent, 150f, 0.01f, "codec: missileTurnAccel")
    near(decEccm.missileRange.mult, 0.8f, 0.001f, "codec: missileRange")

    // 4) Rear-launched ECCM Hydra MIRV (135 deg off target at 2100 u) splits faster (< 3.0s) than unboosted (> 3.2s)
    fun firstSplitAt(info: MissileInfo): Float {
        val mSim = MissileSim(defense(id = "T", shieldOn = false, radius = 220f), 0, still(160, x = 2100f))
        mSim.launch(InFlightMissile(0f, 0f, -53f, 53f, 135f, 0f, 1, 1500f, 0f, DamageKind.ENERGY, false, info, 0f, "T"))
        for (step in 0 until 120) {
            mSim.advanceTo(step)
            val b = org.starficz.combataitweaks.sim.FloatList()
            mSim.liveTo(b)
            if (b.size > 2) return (step + 1) * DT
        }
        return Float.MAX_VALUE
    }
    val plainSplitAt = firstSplitAt(hydraBase)
    val eccmSplitAt = firstSplitAt(explBoosted)
    check(eccmSplitAt in 0f..3.6f && eccmSplitAt + 1.0f <= plainSplitAt,
        "eccm split: 135-deg Hydra splits >=1s faster with ECCM ($eccmSplitAt) vs plain ($plainSplitAt)") {
        "eccmSplitAt=$eccmSplitAt plainSplitAt=$plainSplitAt"
    }
}

/**
 * The fire audit's count ([FireControl.firedBy], the replay's "fired" against the trace's fire records): each shot's
 * own damage, without the shooter's damage-vs-hull-size bonus (the trace counts a projectile's damageAmount when it
 * spawns; the bonus lands with the hit), and a MIRV's warheads when it splits, not the parent at launch.
 */
private fun firedCountTests() {
    // a gun with +20 % vs frigates (the protected ship is one): fired counts 100 a shot, the hit still lands 120
    val vs = FloatArray(6) { 1f }.also { it[HullClass.FRIGATE.ordinal] = 1.2f }
    val s = SimShooter("E", 1, 0f, 0f, 10000f, 100f, 1f, 0f, vs, listOf(gun()))
    val fc = FireControl(defense(), 0, still(40))
    val fired = HashMap<String, FloatArray>()
    fc.firedBy = fired
    fc.fire(s, still(40, x = 600f, facing = 180f))
    val shots = fc.hits.size
    near(fired["E"]?.sum() ?: 0f, 100f * shots, 0.01f, "fired: no damage-vs-size bonus in the fired count")
    check(shots > 0 && fc.hits.all { abs(it.damage - 120f) < 0.01f }, "fired: the hit keeps the damage-vs-size bonus") {
        "$shots hits ${fc.hits.map { it.damage }}"
    }

    // a MIRV (5 x 100) counts when it splits, against its shooter, and only once
    val sub = SubmunitionInfo(100f, 0f, DamageKind.HIGH_EXPLOSIVE, missileInfo(maxSpeed = 600f), 600f)
    val mirvInfo = missileInfo(mirv = MirvInfo(600f, 0f, 5, 20f, 0f, 50f, true, sub))
    val ms = MissileSim(defense(), 0, still(400))
    val split = HashMap<String, FloatArray>()
    ms.firedBy = split
    ms.run(listOf(InFlightMissile(1500f, 0f, 0f, 0f, 180f, 0f, 1, 1500f, 0f, DamageKind.HIGH_EXPLOSIVE, false, mirvInfo,
        0f, "P", sourceId = "M")))
    val row = split["M"]
    check(row != null && row.count { it > 0f } == 1, "fired: a MIRV's warheads count at one step, the split")
    near(row?.sum() ?: 0f, 500f, 0.01f, "fired: a MIRV counts its warheads' damage (5 x 100), not the parent's")
    check(row != null && row.indexOfFirst { it > 0f } > 0, "fired: the split comes after the launch") { "${row?.toList()}" }
}
