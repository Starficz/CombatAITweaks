package org.starficz.combataitweaks.sim

// The damage-dealt fixes (docs/v3-design.md §14 "Damage dealt over-forecast", 2026-11-19): burst beams use ammo
// (VanillaSimParams.burstBeamAmmo), vanilla's regenerating-ammo latches (lessVsShields), the outcome's armor points
// (DefenseOutcome.armorHpLost) and the roll salt (rollSalt).

private fun dealtDefense(id: String, owner: Int, shieldOn: Boolean, armor: ArmorInfo? = null) = SimDefense(
    shipId = id, hullClass = HullClass.CRUISER, isDrone = false, collisionRadius = 100f, hitRadius = 100f, timeMult = 1f,
    shield = if (shieldOn) ShieldKind.OMNI else ShieldKind.NONE, shieldArc = 360f, shieldOffset = 0f, shieldOn = shieldOn,
    shieldActiveArc = if (shieldOn) 360f else 0f, unfoldTime = 0.5f, upkeep = 0f, fluxPerDamage = 0.001f,
    shieldDamageTakenMult = 1f, shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
    flux = 0f, hardFlux = 0f, maxFlux = 100000f, dissipation = 0f, hardFluxDissipationFraction = 0f,
    ventRate = 500f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
    kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
    armor = armor, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = 100000f, maxHull = 100000f,
    modules = emptyList(), owner = owner, system = null,
)

/** An IR-Autolance-like burst beam: 500 dps in 0.1 s bursts, no cooldown, [ammo] of 40, 2 a second in tens. */
private fun autolance(ammo: Int = 40, lessVsShields: Boolean = true) = SimWeapon(
    mountX = 0f, mountY = 0f, slotAngle = 0f, arc = 360f, turnRate = 360f, angle = 0f, range = 1000f,
    mode = FireMode.BURST_BEAM, damage = 500f, emp = 0f, kind = DamageKind.FRAGMENTATION, softFlux = true,
    chargeUp = 0f, burstSize = 1, burstDelay = 0f, burstDuration = 0.1f, cooldown = 0f, fluxCost = 0f,
    phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0, disabledFor = 0f, ammo = ammo, maxAmmo = 40,
    ammoPerSecond = 2f, reloadSize = 10f, speed = 1_000_000f, spread = 0f, conservative = false, noAim = false,
    missile = null, sustainedDps = 500f, lessVsShields = lessVsShields,
)

internal fun damageDealtTests() {
    // a parked shooter S 600 from a parked cruiser T (hull 100,000, shield up all round when [shieldOn]), 10 s
    fun raw(shieldOn: Boolean, params: VanillaSimParams, lvs: Boolean = true, salt: Int = 0): Float {
        val s = ship("S", owner = 1, x = 600f, facing = 180f, maxSpeed = 0f, hull = HullClass.CRUISER, radius = 100f)
        val t = ship("T", owner = 0, x = 0f, maxSpeed = 0f, hull = HullClass.CRUISER, radius = 100f)
        val shooter = SimShooter("S", 1, 0f, 0f, 100000f, 1000f, 1f, 0f, FloatArray(6) { 1f }, listOf(autolance(lessVsShields = lvs)))
        val inputs = DamageInputs(listOf(shooter), emptyList(), emptyList(),
            mapOf("S" to dealtDefense("S", 1, false), "T" to dealtDefense("T", 0, shieldOn)))
        val snap = Snapshot(0f, listOf(s, t), SimParams(200), emptyMap(), emptyMap(), inputs, emptySet())
        val r = VanillaSim(snap, params.apply { rollSalt = salt }).run()
        return r["T"]!!.rawBy["S"] ?: 0f
    }
    fun p(ammo: Boolean = true, lvs: Boolean = true) = VanillaSimParams(friendlyFireHold = true).apply { burstBeamAmmo = ammo; lessVsShields = lvs }
    // old: no ammo use, 500 dps for 10 s (less the first step)
    val old = raw(false, p(ammo = false, lvs = false))
    check(old > 4500f, "burst beam ammo: off, it fires 500 dps without a pause") { "$old" }
    // with ammo: 40 bursts of 50 + 2 a second (in tens) over 10 s: at most 60 bursts = 3,000
    val bare = raw(false, p())
    check(bare in 2400f..3050f, "burst beam ammo: on, its 40 rounds and their regeneration limit it") { "$bare" }
    // on a shield that covers it: from full down to 75 %, then a wait for a full magazine (tens every 5 s): ~3 dumps
    val shielded = raw(true, p())
    check(shielded in 900f..1700f, "less vs shields: held at 75 % ammo on a shield until full again") { "$shielded" }
    val noHint = raw(true, p(), lvs = false)
    check(noHint > shielded + 800f, "less vs shields: a weapon without the hint keeps firing on the shield") { "$noHint vs $shielded" }
    val off = raw(true, p(lvs = false))
    check(off > shielded + 800f, "less vs shields: the switch off fires as before") { "$off vs $shielded" }

    // armor points: one 100 energy hit (40 through the armor, none to hull)'s cells sum, against the worst region's drop (about 0.8 of it)
    val armor = ArmorInfo(width = 10, height = 10, cells = FloatArray(100) { 10f }, rating = 150f, originX = -50f,
        originY = -50f, axisIX = 10f, axisIY = 0f, axisJX = 0f, axisJY = 10f, armorDamageTakenMult = 1f,
        kineticArmorDamageTakenMult = 1f, effectiveArmorBonus = Bonus.NONE, minArmorFraction = 0.05f,
        maxArmorDamageReduction = 0.85f, hullDamageTakenMult = 1f)
    val def = dealtDefense("P", 0, false, armor).let { d ->
        SimDefense(shipId = d.shipId, hullClass = d.hullClass, isDrone = false, collisionRadius = 50f, hitRadius = 50f,
            timeMult = 1f, shield = ShieldKind.NONE, shieldArc = 0f, shieldOffset = 0f, shieldOn = false, shieldActiveArc = 0f,
            unfoldTime = 0f, upkeep = 0f, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
            shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f }, flux = 0f, hardFlux = 0f,
            maxFlux = 1000f, dissipation = 0f, hardFluxDissipationFraction = 0f, ventRate = 500f, isVenting = false,
            overloadLeft = 0f, overloadTimeMod = Bonus.NONE, kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
            armor = armor, rayCells = IntArray(SimDefense.RAYS) { 55 }, hull = 1000f, maxHull = 1000f,
            modules = emptyList(), owner = 0, system = null)
    }
    val tl = Timeline(40).apply { for (i in 0 until 40) { x[i] = 0f; y[i] = 0f; facing[i] = 0f } }
    val out = DefenseResolver(def, DamageRules(), tl, FloatArray(40) { Float.NaN }, emptyMap())
        .resolve(listOf(Hit(0.5f, 100f, 100f, 0f, DamageKind.ENERGY, Delivery.PROJECTILE, false, false, 500f, 0f, "E")), ShieldPlan.NORMAL)
    val pts = out.armorHpLost.last(); val reg = out.armorLost.last()
    check(pts > 0f && out.hullLost.last() == 0f, "armor points: a hit the armor absorbs counts its cells' loss") { "pts $pts hull ${out.hullLost.last()}" }
    near(reg / pts, 0.8f, 0.02f, "armor points: the worst region's drop is 0.8 of the cells' sum for one hit")

    // the roll salt: the same scenario's rolls differ, the default is the game's
    check(raw(true, p(), salt = 0) == shielded, "roll salt: 0 reproduces the default run")
}
