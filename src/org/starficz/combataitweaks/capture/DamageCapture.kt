package org.starficz.combataitweaks.capture

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.combat.CombatEngineAPI
import com.fs.starfarer.api.combat.DamageType
import com.fs.starfarer.api.combat.GuidedMissileAI
import com.fs.starfarer.api.combat.MissileAPI
import com.fs.starfarer.api.combat.MutableStat
import com.fs.starfarer.api.combat.ShieldAPI
import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.combat.ShipSystemAPI
import com.fs.starfarer.api.combat.StatBonus
import com.fs.starfarer.api.combat.WeaponAPI
import com.fs.starfarer.api.impl.campaign.ids.Stats
import com.fs.starfarer.api.impl.campaign.skills.CombatEndurance
import com.fs.starfarer.api.impl.campaign.skills.DamageControl
import com.fs.starfarer.api.impl.campaign.skills.EnergyWeaponMastery
import com.fs.starfarer.api.impl.campaign.skills.PolarizedArmor
import com.fs.starfarer.api.impl.campaign.skills.RangedSpecialization
import com.fs.starfarer.api.impl.hullmods.HighScatterAmp
import com.fs.starfarer.api.impl.hullmods.PDIntegration
import com.fs.starfarer.api.impl.combat.dem.DEMScript
import com.fs.starfarer.api.loading.BeamWeaponSpecAPI
import com.fs.starfarer.api.loading.MissileSpecAPI
import com.fs.starfarer.api.loading.ProjectileWeaponSpecAPI
import org.json.JSONObject
import org.lwjgl.util.vector.Vector2f
import org.starficz.combataitweaks.ReflectionUtils.get
import org.starficz.combataitweaks.ReflectionUtils.getFieldsMatching
import org.starficz.combataitweaks.sim.model.ArmorInfo
import org.starficz.combataitweaks.sim.model.CaptureMath
import org.starficz.combataitweaks.sim.model.Bonus
import org.starficz.combataitweaks.sim.model.IN_FLIGHT
import org.starficz.combataitweaks.sim.model.DamageInputs
import org.starficz.combataitweaks.sim.model.DamageKind
import org.starficz.combataitweaks.sim.model.DamageRules
import org.starficz.combataitweaks.sim.damage.DefenseResolver
import org.starficz.combataitweaks.sim.model.Delivery
import org.starficz.combataitweaks.sim.model.DemInfo
import org.starficz.combataitweaks.sim.model.DemState
import org.starficz.combataitweaks.sim.model.FireMode
import org.starficz.combataitweaks.sim.model.HullClass
import org.starficz.combataitweaks.sim.model.InFlightMissile
import org.starficz.combataitweaks.sim.model.InFlightShot
import org.starficz.combataitweaks.sim.model.MirvInfo
import org.starficz.combataitweaks.sim.model.MissileInfo
import org.starficz.combataitweaks.sim.weapons.CollisionRules
import org.starficz.combataitweaks.sim.weapons.PdWeapon
import org.starficz.combataitweaks.sim.weapons.TurretRate
import org.starficz.combataitweaks.sim.weapons.PointDefense
import org.starficz.combataitweaks.sim.model.ShieldKind
import org.starficz.combataitweaks.sim.model.SimDefense
import org.starficz.combataitweaks.sim.model.SimShooter
import org.starficz.combataitweaks.sim.model.SimWeapon
import org.starficz.combataitweaks.sim.model.SystemThreat
import org.starficz.combataitweaks.getOnTimeRemaining
import org.starficz.combataitweaks.sim.model.SubmunitionInfo
import org.starficz.combataitweaks.sim.systems.WeaponClass
import org.starficz.combataitweaks.sim.model.WeaponPhase
import org.starficz.combataitweaks.sim.systems.refireDelay
import com.fs.starfarer.api.loading.WeaponGroupType
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.weapons.*

/*
 * The damage half of a batch snapshot (plan §3): shooters, what's in flight, and the protected ships' defences.
 * Main thread only. Values are live: rate-of-fire, range and flux-cost stats are in the weapon getters; weapon damage
 * bonuses are added here the way fired shots get them (vanilla's computeExtraDamageComponents), because the
 * weapon's own damage object is the spec's.
 */

private val missileCache = HashMap<String, MissileInfo?>()
private val geometryCache = WeakHashMap<ShipAPI, Geometry>()

/** Per-ship armor-grid geometry and the cell hit from each direction; fixed for a ship's life. */
private class Geometry(
    val originX: Float, val originY: Float,
    val axisIX: Float, val axisIY: Float, val axisJX: Float, val axisJY: Float,
    var rayCells: IntArray? = null,
    var laneCells: IntArray? = null,
)

/** Enemy ships this close to a protected ship get their defences captured: its fire is resolved on them (§13.2). */
private const val TARGET_CAPTURE_RANGE = 4000f

fun CombatEngineAPI.captureDamage(protectedIds: Set<String>): DamageInputs {
    val rules = captureRules()
    val shooters = ArrayList<SimShooter>()
    val shots = ArrayList<InFlightShot>()
    val defenses = HashMap<String, SimDefense>()
    val protectedShips = ArrayList<ShipAPI>()

    for (ship in ships) {
        if (ship.hullSpec.hullId == "dem_drone") { captureDemDroneBeam(ship, shots); continue }
        if (!ship.isCapturedForPrediction()) continue
        ship.toShooter()?.let { shooters += it }
        if (ship.id in protectedIds && !ship.isStationModule) {
            defenses[ship.id] = ship.toDefense(withModules = true)
            protectedShips += ship
        }
    }
    // the ships near protected ships: enemies as targets of their fire (§13.2), and friendly ships without CAT for the
    // fleet forecast (FleetSim), where enemies shoot their nearest ship whoever controls it. Each ship's own branches
    // only read the other side's defences, so the friendly ones change nothing there
    for (ship in ships) {
        if (ship.id in defenses || ship.isFighter || ship.isStationModule || !ship.isCapturedForPrediction()) continue
        val near = protectedShips.any { p -> org.lazywizard.lazylib.MathUtils.isWithinRange(p, ship, TARGET_CAPTURE_RANGE) }
        if (near) defenses[ship.id] = ship.toDefense(withModules = true)
    }

    // point defense of every ship with captured defences: it shoots the missiles fired at it (plan §14)
    val shipById = ships.associateBy { it.id }
    val pointDefense = HashMap<String, PointDefense>()
    for (id in defenses.keys) shipById[id]?.capturePointDefense()?.let { pointDefense[id] = it }

    val missiles = ArrayList<InFlightMissile>()
    val flares = ArrayList<InFlightFlare>()
    val dev = org.starficz.combataitweaks.CatDevHooks.capture
    for (proj in projectiles) {
        if (proj.isFading || proj.isExpired) continue
        if (proj is MissileAPI) {
            if (!proj.isFlare) proj.toInFlight()?.let { missiles += it }
            else FlareCapture.of(proj)?.let { flares += it }
            continue
        }
        val speed = proj.velocity.length()
        if (speed < 1f) continue
        val range = proj.weapon?.range ?: proj.projectileSpec?.maxRange ?: 1000f
        val fade = proj.weapon?.projectileFadeRange ?: 200f
        val timeLeft = (range + fade) / speed - proj.elapsed
        if (timeLeft <= 0f) continue
        shots += InFlightShot(
            x = proj.location.x, y = proj.location.y, vx = proj.velocity.x, vy = proj.velocity.y, owner = proj.owner,
            damage = proj.damageAmount, hitStrength = proj.damageAmount, emp = proj.empAmount,
            kind = proj.damageType.toKind(), delivery = Delivery.PROJECTILE, softFlux = proj.damage?.isSoftFlux == true,
            timeLeft = timeLeft, sourceId = proj.source?.id ?: IN_FLIGHT,
            // dev-only (no sim reader): filled only when a dev mod captures them (CatDevHooks.capture)
            width = dev?.shotWidth(proj) ?: 0f, length = dev?.shotLength(proj) ?: 0f,
            weaponId = proj.weapon?.spec?.weaponId ?: dev?.shotWeaponId(proj) ?: "",
        )
    }
    return DamageInputs(shooters, shots, missiles, defenses, rules, pointDefense, flares)
}

private fun captureRules(): DamageRules {
    val types = DamageKind.entries.map { it.toType() }
    return DamageRules(
        shieldMult = FloatArray(types.size) { types[it].shieldMult },
        armorMult = FloatArray(types.size) { types[it].armorMult },
        hullMult = FloatArray(types.size) { types[it].hullMult },
        dpsToHitStrengthMult = runCatching { Global.getSettings().getFloat("dpsToHitStrengthMult") }.getOrDefault(0.5f),
    )
}

fun DamageType.toKind(): DamageKind = when (this) {
    DamageType.KINETIC -> DamageKind.KINETIC
    DamageType.HIGH_EXPLOSIVE -> DamageKind.HIGH_EXPLOSIVE
    DamageType.FRAGMENTATION -> DamageKind.FRAGMENTATION
    DamageType.ENERGY -> DamageKind.ENERGY
    else -> DamageKind.OTHER
}

private fun DamageKind.toType(): DamageType = when (this) {
    DamageKind.KINETIC -> DamageType.KINETIC
    DamageKind.HIGH_EXPLOSIVE -> DamageType.HIGH_EXPLOSIVE
    DamageKind.FRAGMENTATION -> DamageType.FRAGMENTATION
    DamageKind.ENERGY -> DamageType.ENERGY
    DamageKind.OTHER -> DamageType.OTHER
}

private fun MutableStat.value() = modifiedValue
private fun StatBonus.toBonus() = Bonus(percentMod, flatBonus, mult)

/** Converts a world point to this ship's local frame (facing +x). */
private fun ShipAPI.toLocal(p: Vector2f): Pair<Float, Float> {
    val dx = p.x - location.x; val dy = p.y - location.y
    val a = Math.toRadians(-facing.toDouble())
    val c = cos(a).toFloat(); val s = sin(a).toFloat()
    return (dx * c - dy * s) to (dx * s + dy * c)
}

// --------------------------------------------------------------------------------------------------------- shooters

private class FluxRing {
    val v = FloatArray(FireDiscipline.SLOPE_SAMPLES - 1)
    var head = 0
    var n = 0
    var lastT = -999f
}

private val fluxRings = WeakHashMap<ShipAPI, FluxRing>()

/** Samples this ship's flux level roughly every 0.5 s so [FireDiscipline] gets the live slope at step 0. */
private fun ShipAPI.sampleFluxHistory(): FloatArray {
    val now = Global.getCombatEngine()?.getTotalElapsedTime(false) ?: return FloatArray(0)
    val r = fluxRings.getOrPut(this) { FluxRing() }
    if (now < r.lastT - 1e-3f) { r.head = 0; r.n = 0; r.lastT = -999f }
    val out = FloatArray(r.n) { idx ->
        val pos = (r.head - r.n + idx + r.v.size) % r.v.size
        r.v[pos]
    }
    if (now - r.lastT >= FireDiscipline.EVERY_STEPS * DT) {
        r.v[r.head] = fluxLevel
        r.head = (r.head + 1) % r.v.size
        if (r.n < r.v.size) r.n++
        r.lastT = now
    }
    return out
}

/** Keeps flux-slope rings and learned system effects fresh when tracing a vanilla-only battle without CAT ships. */
fun CombatEngineAPI.tickCaptureHistory() {
    for (ship in ships) {
        if (!ship.isCapturedForPrediction() || ship.isFighter) continue
        SystemEffects.learn(ship)
        ship.sampleFluxHistory()
    }
}

private fun ShipAPI.toShooter(): SimShooter? {
    if (isHoldFire) return null
    // the system's effect on the weapons (plan §11b): weapons are captured with it off, plus its boost
    SystemEffects.learn(this)
    val profile = SystemProfiles.of(this)
    val weapons = allWeapons.mapNotNull { captureWeapon(it, weaponFactors(it, profile)) }
    val system = if (weapons.any { it.boost != null }) captureShooterSystem() else null
    val systemThreat = captureSystemThreat()
    if (weapons.isEmpty() && systemThreat == null) return null
    val tm = mutableStats.timeMult.modifiedValue.coerceAtLeast(0.01f)
    // timers in engine seconds: by the time mult without the phase cloak's (baseTimeMult)
    val engineTm = baseTimeMult()
    val silence = when {
        fluxTracker.isOverloaded -> fluxTracker.overloadTimeRemaining / engineTm
        fluxTracker.isVenting -> fluxTracker.timeToVent / engineTm
        else -> 0f
    }
    val stats = mutableStats
    // order of HullClass: FIGHTER, FRIGATE, DESTROYER, CRUISER, CAPITAL, OTHER
    val vsSize = floatArrayOf(
        stats.damageToFighters.value(), stats.damageToFrigates.value(), stats.damageToDestroyers.value(),
        stats.damageToCruisers.value(), stats.damageToCapital.value(), 1f,
    )
    val strength = stats.hitStrengthBonus
    val ewm = runCatching { hasListenerOfClass(EnergyWeaponMastery.EWMDamageDealtMod::class.java) }.getOrDefault(false)
    val groups = weaponGroupsCopy
    var autofireOn = if (groups.isEmpty()) -1 else 0
    if (autofireOn == 0) {
        for ((gi, g) in groups.withIndex()) if (gi < 31 && g.isAutofiring) autofireOn = autofireOn or (1 shl gi)
    }
    return SimShooter(
        shipId = id, owner = owner, flux = fluxTracker.currFlux, hardFlux = fluxTracker.hardFlux,
        maxFlux = fluxTracker.maxFlux, dissipation = stats.fluxDissipation.modifiedValue, timeMult = tm,
        silenceTime = silence, damageVsSize = vsSize, weapons = weapons, systemThreat = systemThreat, system = system,
        toShieldsMult = stats.damageToTargetShieldsMult.value(), toHullMult = stats.damageToTargetHullMult.value(),
        toWeaponsMult = stats.damageToTargetWeaponsMult.value(), toEnginesMult = stats.damageToTargetEnginesMult.value(),
        hitStrengthBonus = if (strength.percentMod == 0f && strength.flatBonus == 0f && strength.mult == 1f) null else strength.toBonus(),
        energyBonus = if (ewm) stats.energyWeaponFluxBasedBonusDamageMagnitude.value().coerceAtLeast(0f) else 0f,
        energyBonusMinLevel = stats.energyWeaponFluxBasedBonusDamageMinLevel.value(),
        rangedSpec = runCatching { hasListenerOfClass(RangedSpecialization.RangedSpecDamageDealtMod::class.java) }.getOrDefault(false),
        missileSpeed = stats.missileMaxSpeedBonus.toBonus(),
        missileHealth = stats.missileHealthBonus.toBonus(),
        missileAccel = stats.missileAccelerationBonus.toBonus(),
        missileTurnRate = stats.missileMaxTurnRateBonus.toBonus(),
        missileTurnAccel = stats.missileTurnAccelerationBonus.toBonus(),
        missileRange = stats.missileWeaponRangeBonus.toBonus(),
        aimAccuracy = 2f - stats.autofireAimAccuracy.modifiedValue.coerceIn(0f, 1f),
        pdBestLeading = stats.dynamic.getValue(Stats.PD_BEST_TARGET_LEADING, 0f) >= 1f,
        attackLocks = AttackLocks.of(this, engineTm),
        attackPlan = AttackPlanCapture.of(this, engineTm),
        autofireOn = autofireOn,
        fluxHistory = sampleFluxHistory(),
        idle = allWeapons.mapNotNull { captureIdleWeapon(it) },
        missileGuidance = stats.missileGuidance.modifiedValue,
        pdIgnoresFlares = stats.dynamic.getValue(Stats.PD_IGNORES_FLARES, 0f),
        eccmChance = stats.eccmChance.modifiedValue,
    )
}

/** A mounted weapon [captureWeapon] leaves out for being unusable, as vanilla's racks AI still weighs it. */
private fun ShipAPI.captureIdleWeapon(w: WeaponAPI): IdleWeapon? {
    if (w.isDecorative || w.slot.isDecorative || w.slot.isSystemSlot || w.type == WeaponAPI.WeaponType.SYSTEM ||
        w.type == WeaponAPI.WeaponType.LAUNCH_BAY) return null
    val unusable = w.isPermanentlyDisabled || w.hasAIHint(WeaponAPI.AIHints.PD_ONLY) ||
        (w.usesAmmo() && w.ammo <= 0 && w.ammoPerSecond <= 0f)
    if (!unusable) return null
    val cls = w.weaponClass()
    val rof = when (cls) {
        WeaponClass.BALLISTIC -> mutableStats.ballisticRoFMult.modifiedValue
        WeaponClass.ENERGY -> mutableStats.energyRoFMult.modifiedValue
        WeaponClass.MISSILE -> mutableStats.missileRoFMult.modifiedValue
        WeaponClass.OTHER -> 1f
    }.coerceAtLeast(0.01f)
    return IdleWeapon(
        op = opCost(w),
        pd = (w.hasAIHint(WeaponAPI.AIHints.PD) || w.hasAIHint(WeaponAPI.AIHints.PD_ONLY)) &&
            !w.hasAIHint(WeaponAPI.AIHints.PD_ALSO) && !w.hasAIHint(WeaponAPI.AIHints.STRIKE),
        strike = w.hasAIHint(WeaponAPI.AIHints.STRIKE),
        weaponClass = cls,
        cooldown = refireDelay(w.cooldown, rof),
        cooldownLeft = w.cooldownRemaining / rof,
    )
}

/**
 * Damage-dealt listeners that act the same on every shot of a weapon, folded into its captured damage: PD Integration
 * (+25 % for PD-hinted weapons, PDIntegration.PDIDamageDealtMod, RC7). High Scatter Amplifier's forced hard flux on
 * beams is [beamsHardFlux].
 */
private fun ShipAPI.pdBonus(w: WeaponAPI): Float =
    if (w.hasAIHint(WeaponAPI.AIHints.PD) &&
        runCatching { hasListenerOfClass(PDIntegration.PDIDamageDealtMod::class.java) }.getOrDefault(false))
        1f + PDIntegration.DAMAGE_BONUS_PERCENT / 100f else 1f

/** Weapons' OP costs, once per weapon (they don't change in combat). Main thread. */
private val opCache = java.util.WeakHashMap<WeaponAPI, Float>()

/** [w]'s ordnance point cost on this ship (WeaponSpecAPI.getOrdnancePointCost, captain and variant stats); -1 unknown. */
private fun ShipAPI.opCost(w: WeaponAPI): Float = opCache.getOrPut(w) {
    runCatching { w.spec.getOrdnancePointCost(captain?.stats, variant?.statsForOpCosts ?: mutableStats) }.getOrNull() ?: -1f
}

/** High Scatter Amplifier (HighScatterAmpDamageDealtMod, RC7): its beams deal hard flux on shields. */
private fun ShipAPI.beamsHardFlux(): Boolean =
    runCatching { hasListenerOfClass(HighScatterAmp.HighScatterAmpDamageDealtMod::class.java) }.getOrDefault(false)

/**
 * The ship system as a damage threat, when its AI hints give it threat damage (see [SystemThreat]); an EMP emitter
 * (AI type EMP: emp.system has no threat damage) always, its arcs' damage and EMP from its spec (systems/D.java:81-82).
 */
private fun ShipAPI.captureSystemThreat(): SystemThreat? {
    val sys = system ?: return null
    val spec = sys.specAPI
    val empEmitter = SystemAiType.of(spec) == "EMP"
    val hints = spec.aiHints2 ?: return null
    if (hints.threatDamage <= 0f && !empEmitter) return null
    // systems without ammo report a huge max ammo; treat anything plausible as a real ammo count
    val hasAmmo = sys.maxAmmo in 1..1000
    val reload = if (hasAmmo && sys.ammo <= 0) {
        if (sys.ammoPerSecond <= 0f) return null
        (1f - sys.ammoReloadProgress) / sys.ammoPerSecond
    } else 0f
    val readyIn = when (sys.state) {
        ShipSystemAPI.SystemState.IDLE -> 0f
        ShipSystemAPI.SystemState.COOLDOWN -> sys.cooldownRemaining
        else -> sys.getOnTimeRemaining() + sys.cooldown
    }
    val tm = baseTimeMult()
    // a drone strike (AI type DRONE_STRIKE: DroneStrikeStats and mods' scripts like it): each use turns one drone of
    // the launch bays' wing into the missile; its AI info provider gives the drones, their limit, the range and speed
    val aiType = SystemAiType.of(spec)
    val provider = sys.script as? com.fs.starfarer.api.impl.combat.DroneStrikeStatsAIInfoProvider
    val droneStrike = aiType == "DRONE_STRIKE" || (aiType.isEmpty() && spec.id == "drone_strike")
    var drones = -1
    var refit = 10f
    var maxDrones = 0
    if (droneStrike) {
        // (getMaxRange makes the script's weapon, which droneDamage reads)
        provider?.let { runCatching { it.getMaxRange(this) } }
        drones = provider?.let { runCatching { it.getDrones(this).size }.getOrNull() } ?: -1
        if (drones < 0) { drones = 0; for (bay in launchBaysCopy) { val w = bay.wing ?: continue; drones += w.wingMembers.size } }
        for (bay in launchBaysCopy) { val w = bay.wing ?: continue; refit = w.spec.refitTime }
        maxDrones = provider?.let { runCatching { it.maxDrones }.getOrNull() } ?: 2
    }
    return SystemThreat(
        readyIn = max(readyIn, reload) / tm,
        cycle = ((sys.chargeUpDur + sys.chargeActiveDur + sys.chargeDownDur + sys.cooldown) / tm).coerceAtLeast(1f),
        uses = if (hasAmmo) max(sys.ammo, 1) else Int.MAX_VALUE,
        // the drone strike's: its script's own missile weapon (the hint is vanilla's 1,200 for any drone strike)
        damage = if (empEmitter) spec.damage else if (droneStrike) SystemEffects.droneDamage(sys) ?: hints.threatDamage else hints.threatDamage,
        emp = spec.empDamage.coerceAtLeast(0f),
        kind = (spec.damageType ?: DamageType.ENERGY).toKind(),
        range = provider?.takeIf { droneStrike }?.let { runCatching { it.getMaxRange(this) }.getOrNull() } ?: spec.getThreatRange(mutableStats),
        arc = spec.threatArc.takeIf { it > 0f } ?: 360f,
        angle = spec.threatAngle,
        // (an EMP arc lands at once)
        speed = if (empEmitter) 100000f
            else provider?.takeIf { droneStrike }?.let { runCatching { it.missileSpeed }.getOrNull() }?.takeIf { it > 0f } ?: hints.threatSpeed,
        id = spec.id,
        fluxPerUse = sys.fluxPerUse,
        drones = drones,
        maxDrones = maxDrones,
        droneRefit = refit,
        replacementRate = sharedFighterReplacementRate,
        aiType = aiType,
        // the system's own clock (ship seconds), spec range and restrictions: the EMP emitter's and the drone strike's
        inTime = sys.chargeUpDur, activeDur = sys.chargeActiveDur, outTime = sys.chargeDownDur, cooldownDur = sys.cooldown,
        sysRange = runCatching { spec.getRange(mutableStats) }.getOrNull() ?: -1f,
        restrict = SystemSpecs.of(spec).restrict,
        slotForward = hullSpec.allWeaponSlotsCopy.filter { it.isSystemSlot }.map { it.location.x }.toFloatArray(),
        slotSide = hullSpec.allWeaponSlotsCopy.filter { it.isSystemSlot }.map { it.location.y }.toFloatArray(),
    )
}

/**
 * Multiplier vanilla adds to every shot this weapon fires: the ship's weapon-type damage stat, plus the beam stat for
 * beams, combined as one modifier (percent and flat summed, mults multiplied) on a base of 1.
 */
private fun ShipAPI.damageFactor(w: WeaponAPI): Float {
    var percent = 0f; var flat = 0f; var mult = 1f
    fun add(stat: MutableStat) { percent += stat.percentMod; flat += stat.flatMod; mult *= stat.mult }
    if (w.isBeam) add(mutableStats.beamWeaponDamageMult)
    when (w.type) {
        WeaponAPI.WeaponType.ENERGY -> add(mutableStats.energyWeaponDamageMult)
        WeaponAPI.WeaponType.BALLISTIC -> add(mutableStats.ballisticWeaponDamageMult)
        WeaponAPI.WeaponType.MISSILE -> add(mutableStats.missileWeaponDamageMult)
        else -> {}
    }
    return ((1f + percent / 100f + flat) * mult).coerceAtLeast(0f)
}

/**
 * One weapon, with its ship's system off: [sys] takes the system's part out of the live values and gives its boost.
 */
private fun ShipAPI.captureWeapon(w: WeaponAPI, sys: WeaponSystemFactors): SimWeapon? {
    // HIDDEN slots are real guns, only not drawn: nearly every fighter's (talon's vulcan and swarmer, broadsword's
    // lightmgs, hoplon's annihilators). Dropping them left ~92% of sim fighters unarmed (fighter raw 0.1M sim vs 3.5M
    // real, 6 seeds). A system slot belongs to the ship system's model. The SYSTEM AI hint is only the campaign's and
    // codex's (not for sale, not shown: CampaignEngine :1375, StarfarerSettings :1600, CodexData :352); combat never
    // reads it, and most fighter strike weapons carry it (swarmer_fighter, annihilator_fighter, sabot_fighter,
    // irpulse_fighter): excluding it (8eb87cb) left fighters' strike payloads out (base5: 21k raw on CAT ships in the
    // sim vs 1.12M real), as do real built-in guns (the Onslaught's thermal pulse cannons, the Mk.I's heavy
    // adjudicators). Systems' own weapons (flares, canister flak: the system file's weaponDataId) fire from SYSTEM
    // slots, and a SYSTEM-type weapon is out too (the campaign's test beside the hint); the EMP emitter, minelayers and
    // DEM payloads aren't mounted at all (scripts spawn them; the EMP emitter is a system threat).
    if (w.isDecorative || w.slot.isDecorative || w.slot.isSystemSlot || w.type == WeaponAPI.WeaponType.SYSTEM ||
        w.isPermanentlyDisabled) return null
    if (w.type == WeaponAPI.WeaponType.LAUNCH_BAY) return null
    if (w.hasAIHint(WeaponAPI.AIHints.PD_ONLY)) return null
    if (w.usesAmmo() && w.ammo <= 0 && w.ammoPerSecond <= 0f) return null
    val spec = w.spec
    val dev = org.starficz.combataitweaks.CatDevHooks.capture
    val dmg = w.damage ?: return null
    val tm = baseTimeMult()
    val factor = damageFactor(w) * pdBonus(w) / sys.damage.now
    val baseDamage = dmg.baseDamage
    if (baseDamage <= 0f && dmg.fluxComponent <= 0f) return null

    val missileSpec = spec.projectileSpec as? MissileSpecAPI
    val missile = missileSpec?.let { missileInfo(spec.weaponId, it) }
    val guided = missileSpec != null && w.hasAIHint(WeaponAPI.AIHints.DO_NOT_AIM)
    val mode = when {
        w.isBurstBeam -> FireMode.BURST_BEAM
        w.isBeam -> FireMode.BEAM
        guided -> FireMode.GUIDED_MISSILE
        else -> FireMode.PROJECTILE
    }
    val projSpec = spec as? ProjectileWeaponSpecAPI
    val beamSpec = spec as? BeamWeaponSpecAPI
    val specRefire = projSpec?.refireDelay ?: 0f
    // Timings come from the spec. The weapon's fire tracker is built from the spec's refire delay, burst delay and
    // charge time (ship/A/J.java:137-147, RC4) and keeps them; the ship's fire-rate stat runs its clock faster
    // ([rof] below). getRefireDelay() only reads the tracker timer's current length: the burst delay during a burst,
    // and left there by a mid-burst reset (trackers/_c87 øO0000) or a script's setRefireDelay (canister flak), until
    // the next burst ends. A ratio learned from it (before 2026-11-20) caught those transients and kept them: n41 a
    // Locust at 0.1 s for its 5 s cooldown; base3 seed 6 an eagle's needler at 1/91 of its cooldown (15,500 dps in the
    // sim, its own flux margin past the ship's cap, "unsaveable" at full hull for 3 minutes); base2 1,482 such
    // weapon-snapshots. No spec delay (a weapon type without one): the live value.
    val liveRefire = if (specRefire > 0f) specRefire else w.refireDelay
    // fire rate (translation of obfuscated code: the projectile and burst beam weapon trackers, combat.entities.ship.A.J
    // and A.G): the ship's fire-rate stat for the weapon's type isn't in getRefireDelay(); it runs the weapon's clock
    // faster (projectile weapons: charge, burst delay and cooldown; burst beams: the cooldown), never below
    // minRefireDelay ([refireDelay]). Without the system's part.
    val liveRof = when (sys.weaponClass) {
        WeaponClass.BALLISTIC -> mutableStats.ballisticRoFMult.modifiedValue
        WeaponClass.ENERGY -> mutableStats.energyRoFMult.modifiedValue
        WeaponClass.MISSILE -> mutableStats.missileRoFMult.modifiedValue
        WeaponClass.OTHER -> 1f
    }.coerceAtLeast(0.01f)
    val rof = liveRof / sys.rof.now
    val burst = if (w.isBeam) 1 else spec.burstSize.coerceAtLeast(1)
    val burstDelay = refireDelay(projSpec?.burstDelay ?: 0f, rof)
    // Burst beams ramp (translation of obfuscated code: the beam weapon tracker and BeamWeaponRay): brightness goes
    // 0 -> 1 linearly over the charge-up, holds for the burst, then 1 -> 0 over the charge-down, and damage scales
    // with brightness squared, so each ramp is worth a third of its length at full power. The sim fires at full power
    // only, so a burst gets that third of both ramps as full-power time, taken out of the charge-up wait and the
    // cooldown (vanilla's getCooldown() is charge-down + burst cooldown): the same cycle, the same sustained DPS.
    val rampUp = if (w.isBurstBeam) beamSpec?.chargeupTime ?: 0f else 0f
    val rampDown = if (w.isBurstBeam) beamSpec?.chargedownTime ?: 0f else 0f
    val chargeUp = when {
        w.isBurstBeam -> rampUp * 2f / 3f
        w.isBeam -> beamSpec?.chargeupTime ?: 0f
        else -> refireDelay(spec.chargeTime, rof)
    }
    val cooldown = when (mode) {
        FireMode.BEAM -> 0f
        FireMode.BURST_BEAM -> refireDelay((w.cooldown - rampDown / 3f).coerceAtLeast(0f), rof)
        else -> refireDelay(liveRefire, rof)
    }
    val burstDuration = if (w.isBurstBeam) (beamSpec?.burstDuration ?: 1f) + (rampUp + rampDown) / 3f else 0f

    // state now, in this ship's time
    var phase = WeaponPhase.READY
    var timeLeft = 0f
    var shotsLeft = 0
    when {
        w.isBeam && !w.isBurstBeam -> if (w.isFiring) phase = WeaponPhase.FIRING
        w.isBurstBeam -> {
            // a beam fading out: what is left of its ramp, brightness b falling to 0 over b x charge-down at
            // brightness squared, is b^3 x charge-down / 3 at full power (getChargeLevel() isn't the brightness
            // there; the live beam's is)
            val fading = w.beams?.maxOfOrNull { it.brightness } ?: 0f
            when {
                w.isFiring && w.burstFireTimeRemaining > 0f && !burstBeamChargingDown(w) -> {
                    phase = WeaponPhase.FIRING; timeLeft = w.burstFireTimeRemaining + rampDown / 3f
                }
                fading > 0.01f && rampDown > 0f -> {
                    phase = WeaponPhase.FIRING; timeLeft = fading * fading * fading * rampDown / 3f
                }
                w.cooldownRemaining > 0f -> { phase = WeaponPhase.COOLDOWN; timeLeft = w.cooldownRemaining / liveRof }
            }
        }
        w.isInBurst -> {
            phase = WeaponPhase.FIRING
            // getBurstFireTimeRemaining counts in the spec's burst delay, not the rate-of-fire-scaled one (weapons
            // lane r13: a ROF-boosted ship read wrong by the factor rof); kept as floor + 1 (the sim decodes one less)
            val specDelay = projSpec?.burstDelay ?: 0f
            shotsLeft = if (specDelay > 0f) (w.burstFireTimeRemaining / specDelay).toInt() + 1 else 1
            shotsLeft = shotsLeft.coerceIn(1, burst)
        }
        w.cooldownRemaining > 0f -> { phase = WeaponPhase.COOLDOWN; timeLeft = w.cooldownRemaining / liveRof }
        w.isFiring && w.chargeLevel > 0f && chargeUp > 0f -> {
            phase = WeaponPhase.CHARGING; timeLeft = chargeUp * (1f - w.chargeLevel)
        }
    }

    val damage = baseDamage * factor
    val speed = when {
        beamSpec != null -> beamSpec.beamSpeed
        missileSpec != null && !guided -> missileSpec.hullSpec?.engineSpec?.maxSpeed ?: w.projectileSpeed
        else -> w.projectileSpeed
    }.coerceAtLeast(100f)
    var spread = spec.maxSpread * mutableStats.maxRecoilMult.modifiedValue
    if (w.slot.isHardpoint) spread /= 2f
    val cycle = chargeUp + burstDelay * (burst - 1) + cooldown
    val sustained = when {
        mode == FireMode.BEAM -> damage
        mode == FireMode.BURST_BEAM -> damage * burstDuration / max(0.1f, burstDuration + chargeUp + cooldown)
        else -> damage * burst / max(0.1f, cycle)
    }
    val (mx, my) = toLocal(w.location)
    // its shots' collision class from the spec (a fighter's: collisionClassByFighter), what vanilla's AI reads; a
    // projectile spec the getter can't handle (a damaging explosion on a non-fighter casts wrongly, J.java:1212): unknown
    val collisionClass = runCatching { w.projectileCollisionClass }.getOrNull()?.name
    val (turnSteady, turnIdle) = turretRates(w)

    return SimWeapon(
        mountX = mx, mountY = my,
        slotAngle = w.arcFacing, arc = w.arc, turnRate = turnSteady, idleTurnRate = turnIdle,
        angle = org.starficz.combataitweaks.sim.shortestRotation(facing, w.currAngle),
        range = w.range / sys.range.now, mode = mode, damage = damage, emp = dmg.fluxComponent,
        kind = w.damageType.toKind(),
        softFlux = if (w.isBeam) !dmg.isForceHardFlux && !beamsHardFlux() else dmg.isSoftFlux,
        chargeUp = chargeUp, burstSize = burst, burstDelay = burstDelay, burstDuration = burstDuration,
        cooldown = cooldown, fluxCost = w.fluxCostToFire / sys.flux.now,
        phase = phase, phaseTimeLeft = timeLeft, shotsLeftInBurst = shotsLeft,
        disabledFor = if (w.isDisabled) w.disabledDuration / tm else 0f,
        ammo = if (w.usesAmmo()) w.ammo else -1, maxAmmo = w.maxAmmo, ammoPerSecond = w.ammoPerSecond,
        baseAmmo = if (w.usesAmmo()) spec.maxAmmo else -1,
        reloadSize = w.ammoTracker?.reloadSize ?: 0f,
        reloadProgress = if (w.usesAmmo()) w.ammoTracker?.reloadProgress ?: 0f else 0f,
        angleOffsets = (when {
            w.slot.isHidden -> spec.hiddenAngleOffsets
            w.slot.isHardpoint -> spec.hardpointAngleOffsets
            else -> spec.turretAngleOffsets
        } ?: emptyList()).toFloatArray(),
        speed = speed, spread = spread,
        // vanilla's conserve test: limited ammo that doesn't regenerate, not DO_NOT_CONSERVE (AttackAIModule.java:1792,
        // RC7; the capture used to count slow regeneration under 0.2/s too: audit autofire row 25)
        conservative = w.usesAmmo() && w.ammoPerSecond <= 0f && !w.hasAIHint(WeaponAPI.AIHints.DO_NOT_CONSERVE),
        noAim = guided, missile = missile, sustainedDps = sustained,
        strike = w.hasAIHint(WeaponAPI.AIHints.STRIKE), vsFrigates = w.hasAIHint(WeaponAPI.AIHints.USE_VS_FRIGATES),
        weaponClass = sys.weaponClass, boost = sys.boost(),
        pd = (w.hasAIHint(WeaponAPI.AIHints.PD) || w.hasAIHint(WeaponAPI.AIHints.PD_ONLY)) &&
            !w.hasAIHint(WeaponAPI.AIHints.PD_ALSO) && !w.hasAIHint(WeaponAPI.AIHints.STRIKE),
        size = when (w.size) { WeaponAPI.WeaponSize.SMALL -> 1; WeaponAPI.WeaponSize.MEDIUM -> 2; WeaponAPI.WeaponSize.LARGE -> 3; else -> 0 },
        hardpoint = w.slot.isHardpoint,
        op = opCost(w),
        aimHint = if (w.hasAIHint(WeaponAPI.AIHints.DO_NOT_AIM) || w.hasAIHint(WeaponAPI.AIHints.GUIDED_POOR)) 1 else 0,
        group = getWeaponGroupFor(w)?.let { g -> weaponGroupsCopy.indexOf(g) } ?: -1,
        weaponId = spec.weaponId ?: "",
        friendlyFire = CollisionRules.holdsForAllies(collisionClass),
        lessVsShields = w.hasAIHint(WeaponAPI.AIHints.USE_LESS_VS_SHIELDS),
        slotId = w.slot.id ?: "",
        antiFighter = w.hasAIHint(WeaponAPI.AIHints.ANTI_FTR),
        dangerous = w.hasAIHint(WeaponAPI.AIHints.DANGEROUS),
        bomb = w.hasAIHint(WeaponAPI.AIHints.BOMB),
        firesOneBurst = spec.hasTag("fires_one_burst"),
        hints = weaponHints(w, getWeaponGroupFor(w)?.type == WeaponGroupType.ALTERNATING),
        accBonus = spec.autofireAccBonus,
        chargeDown = if (w.isBeam && !w.isBurstBeam) beamSpec?.chargedownTime ?: 0f else 0f,
        fadeRange = if (w.isBeam) 0f else w.projectileFadeRange,
        minSpread = spec.minSpread * mutableStats.maxRecoilMult.modifiedValue * (if (w.slot.isHardpoint) 0.5f else 1f),
        spreadBuildup = spec.spreadBuildup * mutableStats.recoilPerShotMult.modifiedValue *
            (if (w.size == WeaponAPI.WeaponSize.SMALL) mutableStats.recoilPerShotMultSmallWeaponsOnly.modifiedValue else 1f) *
            (if (w.slot.isHardpoint) 0.5f else 1f),
        spreadDecay = spec.spreadDecayRate * mutableStats.recoilDecayMult.modifiedValue,
        spreadNow = w.currSpread,
        rampUp = if (w.isBurstBeam) rampUp else 0f, rampDown = if (w.isBurstBeam) rampDown else 0f,
        beamBurst = if (w.isBurstBeam) beamSpec?.burstDuration ?: 0f else 0f,
        doNotConserve = w.hasAIHint(WeaponAPI.AIHints.DO_NOT_CONSERVE),
        noManualFire = w.hasAIHint(WeaponAPI.AIHints.NO_MANUAL_FIRE),
        missileFf = missileSpec != null && CollisionRules.hitsAllies(collisionClass),
        aitAutofire = AitCapture.isEnabled() && AitCapture.isAitAutofire(this, w),
        // dev-only (no sim reader; the barrel read is per-weapon reflection): CatDevHooks.capture
        projWidth = dev?.projWidth(w) ?: 0f,
        projLength = dev?.projLength(w) ?: 0f,
        barrelMode = dev?.barrelMode(w) ?: "",
        barrelIndex = dev?.barrelIndex(w) ?: -1,
        fuseRange = proximityFuse(w)?.first ?: 0f,
        fuseRadius = proximityFuse(w)?.second ?: 0f,
        specFluxPerDam = runCatching { w.spec.derivedStats.fluxPerDam }.getOrNull() ?: -1f,
        // the burst delay now (the live fire rate, as phaseTimeLeft's cooldown): the timer runs on it
        burstNextShot = if (phase == WeaponPhase.FIRING && !w.isBeam) BurstTimerCapture.of(w, refireDelay(projSpec?.burstDelay ?: 0f, liveRof)) else -1f,
        spawnType = spawnTypeOf(w),
    )
}

/**
 * [w]'s turret turn rates (while cycling, while idle) as vanilla's tracker sets them ([TurretRate], C.java:47-77):
 * from the spec's rate and the ship's weapon turn rate bonus (beams: the beam one), not the live
 * WeaponAPI.getTurnRate(), which reads the tracker's current value (the idle 5x most of the time). A live rate that is
 * neither (nor 0: disabled) is a script's setTurnRateOverride, which wins over both.
 */
internal fun ShipAPI.turretRates(w: WeaponAPI): Pair<Float, Float> {
    val bonus = if (w.isBeam) mutableStats.beamWeaponTurnRateBonus else mutableStats.weaponTurnRateBonus
    val rate = bonus.computeEffective(w.spec.turnRate)
    val slot = w.slot
    val rotates = hullSpec?.hints?.contains(com.fs.starfarer.api.combat.ShipHullSpecAPI.ShipTypeHints.MISSILE_HARDPOINTS_ROTATE) == true &&
        abs(slot.angle) < 90f
    val locked = w.type == WeaponAPI.WeaponType.MISSILE && slot.isHardpoint && !rotates
    val fixed = !slot.isTurret && !slot.isHidden
    val noBoost = w.hasAIHint(WeaponAPI.AIHints.NO_TURN_RATE_BOOST_WHEN_IDLE)
    val steady = TurretRate.steady(rate, locked, fixed, noBoost)
    val idle = TurretRate.idle(rate, locked, fixed, noBoost)
    val live = w.turnRate
    fun near(a: Float, b: Float) = abs(a - b) <= 0.01f * max(1f, b)
    if (live > 0f && !w.isDisabled && !near(live, steady) && !near(live, idle)) return Pair(live, live)
    return Pair(steady, idle)
}

/** The [WeaponHint] bits of [w] (its AI hints the attack module reads, and its group's alternating mode). */
private fun weaponHints(w: WeaponAPI, alternating: Boolean): Int {
    var bits = if (alternating) WeaponHint.ALTERNATING else 0
    fun bit(h: WeaponAPI.AIHints, b: Int) { if (w.hasAIHint(h)) bits = bits or b }
    bit(WeaponAPI.AIHints.DO_NOT_AIM, WeaponHint.DO_NOT_AIM)
    bit(WeaponAPI.AIHints.GUIDED_POOR, WeaponHint.GUIDED_POOR)
    bit(WeaponAPI.AIHints.DO_NOT_CONSERVE, WeaponHint.DO_NOT_CONSERVE)
    bit(WeaponAPI.AIHints.CONSERVE_1, WeaponHint.CONSERVE_1)
    bit(WeaponAPI.AIHints.CONSERVE_2, WeaponHint.CONSERVE_2)
    bit(WeaponAPI.AIHints.CONSERVE_3, WeaponHint.CONSERVE_3)
    bit(WeaponAPI.AIHints.CONSERVE_4, WeaponHint.CONSERVE_4)
    bit(WeaponAPI.AIHints.CONSERVE_5, WeaponHint.CONSERVE_5)
    bit(WeaponAPI.AIHints.CONSERVE_ALL, WeaponHint.CONSERVE_ALL)
    bit(WeaponAPI.AIHints.CONSERVE_FOR_ANTI_ARMOR, WeaponHint.CONSERVE_FOR_ANTI_ARMOR)
    bit(WeaponAPI.AIHints.HEATSEEKER, WeaponHint.HEATSEEKER)
    bit(WeaponAPI.AIHints.ANTI_FTR, WeaponHint.ANTI_FTR)
    bit(WeaponAPI.AIHints.IMPORTANT, WeaponHint.IMPORTANT)
    bit(WeaponAPI.AIHints.NO_MANUAL_FIRE, WeaponHint.NO_MANUAL_FIRE)
    bit(WeaponAPI.AIHints.FIRE_WHEN_INEFFICIENT, WeaponHint.FIRE_WHEN_INEFFICIENT)
    bit(WeaponAPI.AIHints.BOMB, WeaponHint.BOMB)
    bit(WeaponAPI.AIHints.RANGE_FROM_SHIP_RADIUS, WeaponHint.RANGE_FROM_SHIP)
    bit(WeaponAPI.AIHints.RANGE_FROM_TARGETING_OVAL, WeaponHint.RANGE_FROM_SHIP)
    bit(WeaponAPI.AIHints.PD_ALSO, WeaponHint.PD_ALSO)
    bit(WeaponAPI.AIHints.MISSILE_SPREAD, WeaponHint.MISSILE_SPREAD)
    return bits
}

// --------------------------------------------------------------------------------------------------------- missiles

/** A missile spec's flight model, MIRV and DEM data; cached per [key] (specs don't change during a game). */
private fun missileInfo(key: String, spec: MissileSpecAPI): MissileInfo? = missileCache.getOrPut(key) {
    runCatching { buildMissileInfo(spec, null) }.getOrNull()
}

private fun buildMissileInfo(spec: MissileSpecAPI, live: MissileAPI?): MissileInfo {
    val engine = spec.hullSpec?.engineSpec
    val behavior = spec.behaviorJSON
    val mine = live?.isMine ?: (spec.typeString in MINE_TYPES)
    return MissileInfo(
        maxSpeed = live?.maxSpeed ?: engine?.maxSpeed ?: 500f,
        acceleration = live?.acceleration ?: engine?.acceleration ?: 1000f,
        maxTurnRate = live?.maxTurnRate ?: engine?.maxTurnRate ?: 0f,
        turnAcceleration = live?.turnAcceleration ?: engine?.turnAcceleration ?: 0f,
        launchSpeed = spec.launchSpeed,
        maxFlightTime = live?.maxFlightTime ?: spec.maxFlightTime,
        flameoutTime = spec.flameoutTime,
        fadeTime = spec.fadeTime,
        armingTime = spec.armingTime,
        noCollisionWhileFading = spec.isNoCollisionWhileFading,
        reduceDamageWhileFading = spec.isReduceDamageWhileFading,
        isMine = mine,
        mineRange = if (live != null && live.isMine) live.mineExplosionRange else 0f,
        mirv = behavior?.let { parseMirv(it, live) },
        dem = behavior?.let { parseDem(it) },
        hitpoints = live?.maxHitpoints ?: spec.hullSpec?.hitpoints ?: 0f,
        radius = live?.collisionRadius ?: spec.hullSpec?.collisionRadius?.takeIf { it > 0f } ?: 15f,
        aiType = spec.typeString ?: "",
        flameoutCollides = spec.afterFlameoutCollisionClass != com.fs.starfarer.api.combat.CollisionClass.NONE,
        dudChance = spec.dudProbabilityOnFlameout,
        mineTrigger = behavior?.takeIf { it.optString("behavior") == "PROXIMITY_FUSE" }?.optDouble("range", 0.0)?.toFloat() ?: 0f,
        mineDelay = behavior?.takeIf { it.optString("behavior") == "PROXIMITY_FUSE" }?.optDouble("delay", 0.0)?.toFloat() ?: 0f,
        shieldBonus = if (spec.onFireEffect is com.fs.starfarer.api.impl.combat.SquallOnFireEffect)
            com.fs.starfarer.api.impl.combat.SquallOnFireEffect.DAMAGE else 0f,
        spriteW = missileSprite(spec, live)?.first ?: 0f,
        spriteH = missileSprite(spec, live)?.second ?: 0f,
        hullId = org.starficz.combataitweaks.CatDevHooks.capture?.missileHullId(spec) ?: "",
    )
}

private val MINE_TYPES = setOf("BOMB", "BOMB_WITH_SLOW", "PHASE_CHARGE", "PHASE_MINE", "NO_AI")

/** Half the width of a DEMScript [min, max] roll (0 for a plain value). */
private fun JSONObject.half(key: String): Float {
    val arr = optJSONArray(key) ?: return 0f
    return if (arr.length() >= 2) ((arr.optDouble(1) - arr.optDouble(0)) / 2.0).toFloat() else 0f
}

/** DEMScript.getValue: a [min, max] array is rolled per missile; launchers get the midpoint. */
private fun JSONObject.rolled(key: String, default: Float): Float {
    val arr = optJSONArray(key)
    if (arr != null && arr.length() >= 2) return ((arr.optDouble(0) + arr.optDouble(1)) / 2.0).toFloat()
    return optDouble(key, default.toDouble()).toFloat()
}

private fun parseMirv(b: JSONObject, live: MissileAPI? = null): MirvInfo? {
    if (b.optString("behavior") != "MIRV") return null
    val projId = b.optString("projectileSpec", null) ?: return null
    val settings = Global.getSettings()
    val subMissile = runCatching { settings.getMissileSpec(projId) }.getOrNull()
    val subProj = if (subMissile == null) runCatching { settings.getProjectileSpec(projId) }.getOrNull() else null
    val kind = b.optString("damageType", null)?.let { runCatching { DamageType.valueOf(it) }.getOrNull() }
        ?: subMissile?.damage?.type ?: subProj?.damage?.type ?: DamageType.HIGH_EXPLOSIVE
    val baseDamage = subMissile?.damage?.baseDamage ?: subProj?.damage?.baseDamage ?: 0f
    val spreadSpeed = (b.optDouble("spreadSpeed", 0.0) + b.optDouble("spreadSpeedRange", 0.0) / 2.0).toFloat()
    val rawHp = b.optDouble("hitpoints", 0.0).toFloat()
    val mirvHp = if (rawHp > 0f && live?.source != null) {
        live.source.mutableStats.missileHealthBonus.computeEffective(rawHp)
    } else rawHp
    val sub = SubmunitionInfo(
        damage = if (b.has("damage")) b.optDouble("damage").toFloat() else baseDamage,
        emp = if (b.has("emp")) b.optDouble("emp").toFloat() else 0f,
        kind = kind.toKind(),
        missile = subMissile?.let { missileInfo("sub:$projId", it) },
        speed = spreadSpeed,
    )
    return MirvInfo(
        splitRange = (b.optDouble("splitRange", 500.0) + b.optDouble("splitRangeRange", 0.0) / 2.0).toFloat(),
        minTimeToSplit = b.optDouble("minTimeToSplit", 0.0).toFloat(),
        numShots = b.optInt("numShots", 1),
        arc = b.optDouble("arc", 0.0).toFloat(),
        arcOffset = b.optDouble("arcOffset", 0.0).toFloat(),
        spreadSpeed = spreadSpeed,
        evenSpread = b.optBoolean("evenSpread", false),
        sub = sub,
        projectileRange = b.optDouble("projectileRange", 300.0).toFloat(),
        splitRangeRange = b.optDouble("splitRangeRange", 0.0).toFloat(),
        spreadSpeedRange = b.optDouble("spreadSpeedRange", 0.0).toFloat(),
        spreadInaccuracy = b.optDouble("spreadInaccuracy", 0.0).toFloat(),
        canSplitEarly = b.optBoolean("canSplitEarly", false),
        hitpoints = mirvHp,
    )
}

private fun parseDem(b: JSONObject, script: DEMScript? = null): DemInfo? {
    if (b.optString("behavior") != "CUSTOM" || !b.has("triggerDistance")) return null
    // the payload as the DEM will fire it; spec values (the live weapon only exists once the drone fires)
    val payloadId = b.optString("payloadWeaponId", null)
    val payload = payloadId?.let { runCatching { Global.getSettings().getWeaponSpec(it) }.getOrNull() }
    val firingTime = b.optDouble("firingTime", 1.25).toFloat()
    val beam = payload as? BeamWeaponSpecAPI
    val trigger = b.rolled("triggerDistance", 500f)
    // the drone's targeting laser (DEMScript: targetingLaserId, fired during SIGNAL when its range > 0)
    val laser = b.optString("targetingLaserId", "").takeIf { it.isNotEmpty() }
        ?.let { runCatching { Global.getSettings().getWeaponSpec(it) }.getOrNull() }
    fun f(name: String, fallback: Float) = (script?.get(name = name) as? Float) ?: fallback
    // the payload beam's full-power time (the burst beam ramps, as captureWeapon's): vanilla's drone fires it once,
    // ramping up, holding for the burst, ramping down; continuous ones for the firing time after the charge-up
    val up = beam?.chargeupTime ?: 0f
    val down = beam?.chargedownTime ?: 0f
    val burst = beam?.burstDuration ?: 0f
    val start = up * 2f / 3f
    val duration = when {
        beam == null -> firingTime
        burst > 0f -> min(burst + (up + down) / 3f, firingTime + down / 3f)
        else -> max(0f, firingTime - start)
    }
    return DemInfo(
        minDelay = f("minDelayBeforeTriggering", b.rolled("minDelayBeforeTriggering", 1f)),
        triggerDistance = f("triggerDistance", trigger),
        preferredMin = f("preferredMinFireDistance", b.rolled("preferredMinFireDistance", 0f)),
        preferredMax = f("preferredMaxFireDistance", b.rolled("preferredMaxFireDistance", trigger)),
        turnRateBoost = b.optDouble("turnRateBoost", 100.0).toFloat(),
        targetingArc = b.optDouble("targetingLaserArc", 10.0).toFloat(),
        targetingTime = f("targetingTime", b.rolled("targetingTime", 1f)),
        firingTime = firingTime,
        allowedDriftFraction = b.optDouble("allowedDriftFraction", 0.33).toFloat(),
        payloadIsBeam = beam != null,
        payloadDamage = beam?.damagePerSecond ?: payload?.derivedStats?.burstDamage ?: 0f,
        payloadEmp = beam?.empPerSecond ?: 0f,
        payloadKind = (payload?.damageType ?: DamageType.ENERGY).toKind(),
        payloadSoftFlux = beam != null,
        payloadStart = if (beam != null) start else 0f,
        payloadDuration = duration,
        payloadRange = payload?.maxRange?.takeIf { it > 0f } ?: Float.MAX_VALUE,
        payloadCutWithMissile = !b.optBoolean("bombPumped", false),
        triggerAngle = if (b.has("triggerAngle")) f("triggerAngle", b.rolled("triggerAngle", 0f)) else 0f,
        rollHalf = if (script != null) FloatArray(0) else floatArrayOf(b.half("minDelayBeforeTriggering"),
            b.half("triggerDistance"), b.half("preferredMinFireDistance"), b.half("preferredMaxFireDistance"), b.half("targetingTime")),
        laserDps = laser?.derivedStats?.dps ?: 0f,
        laserBeams = if (laser == null) 0 else max(1, (b.optJSONArray("targetingLaserFireOffset")?.length() ?: 2) / 2),
        laserRange = if (laser == null) 0f else b.optDouble("targetingLaserRange", 0.0).toFloat(),
        // the drone's weapons' mount sizes and AI hints (the threat evaluator's weights, _c57.java:610-630, RC7)
        payloadSize = CaptureMath.sizeCode(payload?.size?.name),
        payloadHints = payload?.aiHints?.map { it.name }?.sorted() ?: emptyList(),
        laserSize = CaptureMath.sizeCode(laser?.size?.name),
        laserHints = laser?.aiHints?.map { it.name }?.sorted() ?: emptyList(),
    )
}

private fun MissileInfo.withDem(dem: DemInfo) = MissileInfo(
    maxSpeed, acceleration, maxTurnRate, turnAcceleration, launchSpeed, maxFlightTime, flameoutTime, fadeTime,
    armingTime, noCollisionWhileFading, reduceDamageWhileFading, isMine, mineRange, mirv, dem, hitpoints, radius,
    aiType, flameoutCollides, dudChance, mineTrigger, mineDelay,
)

private fun MissileAPI.toInFlight(): InFlightMissile? {
    val spec = spec ?: return null
    // a mine strike's mine: what its system's script made it (SystemEffects.learnMine)
    if (isMine) SystemEffects.learnMine(this)
    val ai = unwrappedMissileAI ?: missileAI
    var targetId = ((ai as? GuidedMissileAI)?.target as? ShipAPI)?.id
    var info = runCatching { buildMissileInfo(spec, this) }.getOrNull() ?: return null
    var demState = DemState.WAIT
    var demElapsed = 0f

    // a DEM that triggered runs DEMScript as its AI: read the values it rolled and where it is in its sequence
    if (ai is DEMScript && info.dem != null) {
        runCatching {
            (ai.get(name = "fireTarget") as? ShipAPI)?.let { targetId = it.id }
            (ai.get(name = "state") as? Enum<*>)?.let { demState = DemState.valueOf(it.name) }
            demElapsed = when (demState) {
                DemState.SIGNAL -> ai.get(name = "elapsedTargeting") as? Float ?: 0f
                DemState.FIRE -> ai.get(name = "elapsedFiring") as? Float ?: 0f
                else -> 0f
            }
            val rolled = spec.behaviorJSON?.let { parseDem(it, ai) }
            if (rolled != null) info = info.withDem(rolled)
        }
    }
    // a DEM done firing (or bomb-pumped already firing) has a disarmed or destroyed body and its active drone payload is
    // captured via captureDemDroneBeam; non-bombPumped DEMs firing (e.g. Hydra) keep an armed missile body that still
    // deals impact damage if it hits, so keep the body with payloadDamage/Emp zeroed to avoid double-counting the beam
    if (demState == DemState.DONE) return null
    if (demState == DemState.FIRE) {
        val d = info.dem ?: return null
        if (!d.payloadCutWithMissile) return null
        info = info.withDem(DemInfo(
            d.minDelay, d.triggerDistance, d.preferredMin, d.preferredMax, d.turnRateBoost, d.targetingArc,
            d.targetingTime, d.firingTime, d.allowedDriftFraction, d.payloadIsBeam, 0f, 0f, d.payloadKind,
            d.payloadSoftFlux, d.payloadStart, d.payloadDuration, d.payloadRange, d.payloadCutWithMissile,
            d.triggerAngle, d.rollHalf,
            // the laser's dps / beams / range stay dropped here as before (0: the threat evaluator's demEntry then
            // leaves the drone's idle laser out in FIRE); its size and hints, and the payload's, carry over
            payloadSize = d.payloadSize, payloadHints = d.payloadHints, laserSize = d.laserSize, laserHints = d.laserHints,
        ))
    }
    // a missile that can't turn (rockets, torpedoes) goes where it points, whatever its AI calls its target
    if (info.maxTurnRate <= 0f && info.dem == null) targetId = null
    return InFlightMissile(
        x = location.x, y = location.y, vx = velocity.x, vy = velocity.y, facing = facing,
        angularVelocity = angularVelocity, owner = owner, damage = damageAmount, emp = empAmount,
        kind = damageType.toKind(), softFlux = false, info = info, flightTime = flightTime, targetId = targetId,
        demState = demState, demElapsed = demElapsed, hitpoints = hitpoints, radius = collisionRadius,
        sourceId = source?.id ?: IN_FLIGHT,
        spawnX = spawnLocation?.x ?: Float.NaN, spawnY = spawnLocation?.y ?: Float.NaN,
        friendlyFire = CollisionRules.hitsAllies(collisionClass?.name),
        weaponId = weapon?.spec?.weaponId ?: org.starficz.combataitweaks.CatDevHooks.capture?.missileWeaponId(this) ?: "",
    )
}

/**
 * This ship's point defense (plan §14): its PD and PD_ONLY weapons (not STRIKE, not disabled, with ammo), aimed as
 * vanilla's autofire aims them (see [PdFire]). PD_ALSO weapons shoot ships first and are left out.
 */
/**
 * Defences and point defense of every ship [inputs] left out (fighters and station modules aside): a snapshot's full
 * fleet for the vanilla sim (docs/vanilla-sim-plan.md). Main thread.
 */
fun CombatEngineAPI.captureMissingDefenses(inputs: DamageInputs): Pair<Map<String, SimDefense>, Map<String, PointDefense>> {
    val defenses = HashMap<String, SimDefense>()
    val pd = HashMap<String, PointDefense>()
    for (ship in ships) {
        if (ship.id in inputs.defenses || ship.isFighter || ship.isStationModule || !ship.isCapturedForPrediction()) continue
        defenses[ship.id] = ship.toDefense(withModules = true)
        ship.capturePointDefense()?.let { pd[ship.id] = it }
    }
    return defenses to pd
}

/** The hull's mean width / 2 from its bounds (perimeter / 2π), or null without bounds. */
private fun ShipAPI.hullWidthRadius(): Float? {
    val segs = exactBounds?.origSegments ?: return null
    if (segs.isEmpty()) return null
    var p = 0f
    for (seg in segs) p += org.lazywizard.lazylib.MathUtils.getDistance(seg.p1, seg.p2)
    return (p / (2f * Math.PI.toFloat())).takeIf { it > 1f }
}

private fun ShipAPI.capturePointDefense(): PointDefense? {
    val stats = mutableStats
    val bestLeading = stats.dynamic.getValue(Stats.PD_BEST_TARGET_LEADING, 0f) >= 1f
    val baseK = 2f - stats.autofireAimAccuracy.modifiedValue.coerceIn(0f, 1f)
    val vsMissiles = stats.damageToMissiles.modifiedValue
    val list = ArrayList<PdWeapon>()
    for (w in allWeapons) {
        // HIDDEN slots count (fighters' guns), as in captureWeapon
        if (w.isDecorative || w.slot.isDecorative || w.slot.isSystemSlot || w.type == WeaponAPI.WeaponType.SYSTEM ||
            w.isPermanentlyDisabled || w.isDisabled) continue
        if (!(w.hasAIHint(WeaponAPI.AIHints.PD) || w.hasAIHint(WeaponAPI.AIHints.PD_ONLY))) continue
        if (w.hasAIHint(WeaponAPI.AIHints.STRIKE)) continue
        if (w.usesAmmo() && w.ammo <= 0) continue
        val derived = w.derivedStats ?: continue
        val dps = derived.sustainedDps.takeIf { it > 0f } ?: derived.dps
        val dpsVsMissiles = dps * damageFactor(w) * pdBonus(w) * vsMissiles
        if (dpsVsMissiles <= 0f) continue
        val (mx, my) = toLocal(w.location)
        var spread = w.spec.maxSpread * stats.maxRecoilMult.modifiedValue
        if (w.slot.isHardpoint) spread /= 2f
        val (turnSteady, turnIdle) = turretRates(w)
        list += PdWeapon(
            mountX = mx, mountY = my, slotAngle = w.arcFacing, arc = w.arc, turnRate = turnSteady, idleTurnRate = turnIdle,
            range = w.range,
            speed = if (w.isBeam) PdWeapon.BEAM_SPEED else w.projectileSpeed.coerceAtLeast(100f), spread = spread,
            dps = dpsVsMissiles,
            inaccuracy = if (bestLeading) 1f else (baseK - w.spec.autofireAccBonus).coerceAtLeast(1f),
            fluxPerSecond = derived.sustainedFluxPerSecond,
            fuseRange = proximityFuse(w)?.first ?: 0f,
            fuseRadius = proximityFuse(w)?.second ?: 0f,
            spawnType = spawnTypeOf(w),
            ignoresFlares = if (w.hasAIHint(WeaponAPI.AIHints.IGNORES_FLARES)) 1 else 0,
        )
    }
    return if (list.isEmpty()) null else PointDefense(list, collisionRadius)
}

/** Weapon spec id -> its projectile spec's spawn type name ([SimWeapon.spawnType]), "" for none. */
private val spawnTypeCache = HashMap<String, String>()

private fun spawnTypeOf(w: WeaponAPI): String {
    val id = w.spec?.weaponId ?: return ""
    return spawnTypeCache.getOrPut(id) {
        // missiles' specs are MissileSpecAPI (not a ProjectileSpecAPI): "" as for beams
        val proj = w.spec.projectileSpec as? com.fs.starfarer.api.loading.ProjectileSpecAPI
        runCatching { proj?.spawnType?.name }.getOrNull() ?: ""
    }
}

/** Weapon spec id -> its projectile's proximity fuse (range, explosion radius), null: none ([SimWeapon.fuseRange]). */
private val fuseCache = HashMap<String, Pair<Float, Float>?>()

private fun proximityFuse(w: WeaponAPI): Pair<Float, Float>? {
    val id = w.spec?.weaponId ?: return null
    if (fuseCache.containsKey(id)) return fuseCache[id]
    // missiles' fuses are MissileInfo.mineTrigger's; plain projectiles only here
    val proj = w.spec.projectileSpec as? com.fs.starfarer.api.loading.ProjectileSpecAPI
    val b = runCatching { proj?.behaviorJSON }.getOrNull()?.takeIf { it.optString("behavior") == "PROXIMITY_FUSE" }
    val fuse = b?.let { it.optDouble("range", 0.0).toFloat() to (it.optJSONObject("explosionSpec")?.optDouble("radius", 0.0)?.toFloat() ?: 0f) }
    fuseCache[id] = fuse
    return fuse
}

/**
 * A burst beam in its charge-down: vanilla's burst tracker resets its elapsed-in-burst clock when the burst ends
 * (trackers/E.java:76-81, RC7), so getBurstFireTimeRemaining() reads the full burst + charge-up again while isFiring()
 * stays true until the charge is off (ship/A/void.java:867, 1012). Full time left with the beam dimmed below full
 * brightness is the fade, not a new burst (brightness 0 with full time left: the first frame of firing).
 */
private fun burstBeamChargingDown(w: WeaponAPI): Boolean {
    val spec = w.spec as? BeamWeaponSpecAPI ?: return false
    val b = w.beams?.maxOfOrNull { it.brightness } ?: 0f
    return w.burstFireTimeRemaining >= spec.burstDuration + spec.chargeupTime - 1e-4f && b > 0f && b < 1f
}

/** A DEM drone firing its payload beam: the remaining ticks, along its facing. */
private fun captureDemDroneBeam(drone: ShipAPI, out: MutableList<InFlightShot>) {
    val payload = drone.allWeapons.find { it.slot.id == "WS 001" } ?: drone.allWeapons.firstOrNull() ?: return
    if (!payload.isBeam || !(payload.isFiring || payload.chargeLevel > 0f)) return
    // full-power time left: the rest of the burst and a third of the charge-down, or what the fade still holds
    // (b^3 x charge-down / 3, as captureWeapon's burst beams)
    val down = (payload.spec as? BeamWeaponSpecAPI)?.chargedownTime ?: 0f
    val fading = payload.beams?.maxOfOrNull { it.brightness } ?: 0f
    val remaining = when {
        !payload.isBurstBeam -> 0.5f
        payload.isFiring && payload.burstFireTimeRemaining > 0f && !burstBeamChargingDown(payload) ->
            payload.burstFireTimeRemaining + down / 3f
        else -> fading * fading * fading * down / 3f
    }
    if (remaining < 0.02f) return
    val dps = (payload.damage?.baseDamage ?: 0f) * drone.damageFactor(payload)
    val emp = payload.damage?.fluxComponent ?: 0f
    val a = Math.toRadians(drone.facing.toDouble())
    val speed = 10000f
    var t = 0f
    while (t < remaining) {
        val tick = minOf(0.1f, remaining - t)
        out += InFlightShot(
            x = payload.location.x, y = payload.location.y,
            vx = (cos(a) * speed).toFloat(), vy = (sin(a) * speed).toFloat(), owner = drone.owner,
            damage = dps * tick, hitStrength = dps, emp = emp * tick, kind = payload.damageType.toKind(),
            delivery = Delivery.BEAM, softFlux = payload.damage?.isForceHardFlux != true,
            timeLeft = payload.range / speed, delay = t,
        )
        t += tick
    }
}

// --------------------------------------------------------------------------------------------------------- defences

private fun ShipAPI.toDefense(withModules: Boolean): SimDefense {
    val stats = mutableStats
    val tracker = fluxTracker
    val s: ShieldAPI? = shield
    val shieldKind = when (s?.type) {
        ShieldAPI.ShieldType.FRONT -> ShieldKind.FRONT
        ShieldAPI.ShieldType.OMNI -> ShieldKind.OMNI
        else -> ShieldKind.NONE
    }
    // a system on now: the values below are with it off, its effect and restrictions go in [SimDefense.system]
    val activeSystem = activeDefenseSystem()
    val effectId = activeSystem?.specAPI?.id?.let { SystemProfiles.effectId(it) }
    fun MutableStat.off() = if (effectId == null) modifiedValue else valueWithout(effectId)
    val armor = captureArmor(effectId)
    val modules = if (withModules) childModulesCopy.filter { it.isAlive && !it.isHulk }.map { it.toDefense(false) }
                  else emptyList()
    val dissipation = stats.fluxDissipation.modifiedValue
    // skills and hullmods acting through listeners (top-level ships: modules have no officer)
    // EMP taken with the system off too (its factor goes in [DefenseSystem.empDamageTakenFactor])
    val emp = if (withModules) captureEmpTaken(effectId) else EmpTaken(stats.empDamageTakenMult.off(), 0f, -1f)
    val dc = if (withModules) captureDamageControl() else null
    val regen = if (withModules) captureRegen(Global.getCombatEngine()) else null
    val repairMax = stats.maxHullRepairFraction.value().coerceIn(0f, 1f)
    val comps = if (withModules) captureComponents(armor) else null
    return SimDefense(
        shipId = id,
        hullClass = when (hullSize) {
            ShipAPI.HullSize.FIGHTER -> HullClass.FIGHTER
            ShipAPI.HullSize.FRIGATE -> HullClass.FRIGATE
            ShipAPI.HullSize.DESTROYER -> HullClass.DESTROYER
            ShipAPI.HullSize.CRUISER -> HullClass.CRUISER
            ShipAPI.HullSize.CAPITAL_SHIP -> HullClass.CAPITAL
            else -> HullClass.OTHER
        },
        isDrone = isDrone,
        collisionRadius = collisionRadius,
        // a shield's circle when it has one; else the hull's mean width (bounds perimeter / 2π, Cauchy's formula for
        // a convex outline): the shield radius overstates what a shot can hit on a bare hull (2026-11-17)
        hitRadius = if (s == null || s.type == com.fs.starfarer.api.combat.ShieldAPI.ShieldType.NONE ||
            s.type == com.fs.starfarer.api.combat.ShieldAPI.ShieldType.PHASE) hullWidthRadius() ?: shieldRadiusEvenIfNoShield
            else shieldRadiusEvenIfNoShield,
        timeMult = stats.timeMult.modifiedValue.coerceAtLeast(0.01f),
        shield = shieldKind,
        shieldArc = s?.arc ?: 0f,
        shieldOffset = if (s != null) org.starficz.combataitweaks.sim.shortestRotation(facing, s.facing) else 0f,
        shieldOn = s?.isOn == true,
        shieldActiveArc = s?.activeArc ?: 0f,
        unfoldTime = s?.unfoldTime ?: 0f,
        shieldTurnRateMult = stats.shieldTurnRateMult.modifiedValue,
        upkeep = if (effectId == null) s?.upkeep ?: 0f else upkeepWithout(effectId),
        fluxPerDamage = s?.fluxPerPointOfDamage ?: 1f,
        shieldDamageTakenMult = stats.shieldDamageTakenMult.off(),
        shieldKindMult = floatArrayOf(
            stats.kineticShieldDamageTakenMult.value(), stats.highExplosiveShieldDamageTakenMult.value(),
            stats.fragmentationShieldDamageTakenMult.value(), stats.energyShieldDamageTakenMult.value(), 1f,
        ),
        shieldDeliveryMult = floatArrayOf(
            stats.projectileShieldDamageTakenMult.value(), stats.beamShieldDamageTakenMult.value(),
            stats.missileShieldDamageTakenMult.value(),
        ),
        flux = tracker.currFlux,
        hardFlux = tracker.hardFlux,
        maxFlux = tracker.maxFlux,
        dissipation = dissipation,
        hardFluxDissipationFraction = stats.hardFluxDissipationFraction.value(),
        ventRate = dissipation * 2f * stats.ventRateMult.value(),
        isVenting = tracker.isVenting,
        overloadLeft = if (tracker.isOverloaded) tracker.overloadTimeRemaining else 0f,
        overloadTimeMod = stats.overloadTimeMod.toBonus(),
        kindMult = floatArrayOf(
            stats.kineticDamageTakenMult.value(), stats.highExplosiveDamageTakenMult.value(),
            stats.fragmentationDamageTakenMult.value(), stats.energyDamageTakenMult.value(), 1f,
        ),
        deliveryMult = floatArrayOf(
            stats.projectileDamageTakenMult.value(), stats.beamDamageTakenMult.value(),
            stats.missileDamageTakenMult.value(),
        ),
        armor = armor,
        rayCells = rayCellsFor(armor),
        laneCells = laneCellsFor(armor),
        hull = hitpoints,
        maxHull = maxHitpoints,
        modules = modules,
        owner = owner,
        system = activeSystem?.let { captureDefenseSystem(it) },
        value = (fleetMember?.fleetPointCost ?: hullSpec?.fleetPoints ?: 1).toFloat().coerceAtLeast(1f),
        recentDamage = DamageHistory.recent(this),
        fit = if (withModules) org.starficz.combataitweaks.CatDevHooks.capture?.fit(this) else null,
        empTakenMult = emp.taken, empFluxCut = emp.cut, empFixedLevel = emp.fixed,
        dcThreshold = dc?.first ?: -1f, dcMult = dc?.second ?: 1f, dcCooldown = DamageControl.SECONDS_PER_PROC,
        dcSince = dc?.third ?: 3f,
        regenRate = regen?.first ?: 0f, regenLeft = regen?.second ?: 0f, regenMaxLevel = CombatEndurance.MAX_REGEN_LEVEL,
        repairRate = if (repairMax > 0f) stats.hullRepairRatePercentPerSecond.value() * 0.01f * maxHitpoints else 0f,
        repairMaxLevel = repairMax,
        compI = comps?.i ?: IntArray(0), compJ = comps?.j ?: IntArray(0), compHp = comps?.hp ?: FloatArray(0),
        compMaxHp = comps?.max ?: FloatArray(0), compRate = comps?.rate ?: FloatArray(0),
        compState = comps?.state ?: IntArray(0), compSlot = comps?.slot ?: emptyList(),
        compContribution = comps?.contribution ?: FloatArray(0),
        weaponTakenMult = stats.weaponDamageTakenMult.value(), engineTakenMult = stats.engineDamageTakenMult.value(),
        repairUnderFire = stats.dynamic.getValue(Stats.CAN_REPAIR_MODULES_UNDER_FIRE, 0f) > 0f,
    )
}


private class EmpTaken(val taken: Float, val cut: Float, val fixed: Float)

/**
 * EMP taken without Polarized Armor's live part, and that part (PolarizedArmorEffectMod.advance, RC7); without the
 * defence system on now ([effectId]: damper fields cut EMP taken too, DamperFieldStats.apply), which the defence
 * capture keeps as [DefenseSystem.empDamageTakenFactor].
 */
private fun ShipAPI.captureEmpTaken(effectId: String?): EmpTaken {
    val stat = mutableStats.empDamageTakenMult
    val pa = runCatching { getListeners(PolarizedArmor.PolarizedArmorEffectMod::class.java).firstOrNull() }.getOrNull()
        ?: return EmpTaken(if (effectId == null) stat.value() else stat.valueWithout(effectId), 0f, -1f)
    val modId = runCatching { pa.get(name = "id") as? String }.getOrNull()
    val shieldless = shield == null && hullSpec?.isPhase != true &&
        (phaseCloak == null || hullSpec?.hints?.contains(com.fs.starfarer.api.combat.ShipHullSpecAPI.ShipTypeHints.PHASE) != true)
    return EmpTaken(
        stat.valueWithout(listOfNotNull(modId, effectId)),
        PolarizedArmor.EMP_BONUS_PERCENT / 100f,
        if (shieldless) PolarizedArmor.NON_SHIELD_FLUX_LEVEL * 0.01f else -1f,
    )
}

/** Elite Damage Control's listener: (threshold, mult, seconds since its last proc), or null without it. */
private fun ShipAPI.captureDamageControl(): Triple<Float, Float, Float>? {
    val dc = runCatching { getListeners(DamageControl.DamageControlDamageTakenMod::class.java).firstOrNull() }.getOrNull()
        ?: return null
    val since = runCatching { dc.get(name = "sinceProc") as? Float }.getOrNull() ?: (DamageControl.SECONDS_PER_PROC + 1f)
    return Triple(DamageControl.ELITE_DAMAGE_THRESHOLD, 1f - DamageControl.ELITE_DAMAGE_REDUCTION_PERCENT / 100f, since)
}

/**
 * Elite Combat Endurance's listener: (hull per second, hull still to regen this battle), or null without it. Its
 * limit and what it already repaired as CombatEnduranceRegen.init reads them (the engine's custom data, per ship and
 * per captain) when it hasn't run yet.
 */
private fun ShipAPI.captureRegen(engine: CombatEngineAPI?): Pair<Float, Float>? {
    val ce = runCatching { getListeners(CombatEndurance.CombatEnduranceRegen::class.java).firstOrNull() }.getOrNull()
        ?: return null
    val inited = runCatching { ce.get(name = "inited") as? Boolean }.getOrNull() == true
    var limit = max(CombatEndurance.TOTAL_REGEN_MAX_POINTS, CombatEndurance.TOTAL_REGEN_MAX_HULL_FRACTION * maxHitpoints)
    var repaired = 0f
    if (inited) {
        runCatching { ce.get(name = "limit") as? Float }.getOrNull()?.let { limit = it }
        repaired = runCatching { ce.get(name = "repaired") as? Float }.getOrNull() ?: 0f
    } else if (engine != null) {
        val data = engine.customData
        (data["CombatEnduranceRegen_ " + id + "_repaired"] as? Float)?.let { repaired = max(repaired, it) }
        captain?.id?.let { cid -> (data["CombatEnduranceRegen_ " + cid + "_repaired"] as? Float)?.let { repaired = max(repaired, it) } }
    }
    return Pair(maxHitpoints * CombatEndurance.REGEN_RATE, max(0f, limit - repaired))
}

/** Seconds an engine takes to repair from disabled (the health tracker's; not readable from the API: unconfirmed). */
private const val ENGINE_REPAIR_SECONDS = 15f

private class Components(
    val i: IntArray, val j: IntArray, val hp: FloatArray, val max: FloatArray, val rate: FloatArray, val state: IntArray,
    val slot: List<String>, val contribution: FloatArray,
)

/**
 * Weapons and engines as damageable components (B.buildComponentMap B.java:84-130, health tracker ship/A.java, RC7):
 * each one's armor cell, unclamped like vanilla's getCellFor (B.java:196-202). A weapon's full repair takes 10 / 15 /
 * 20 s by size (+5 s on a hardpoint), engines [ENGINE_REPAIR_SECONDS], both x the combat repair time stats; a weapon
 * disabled now repairs at the rate its disabled duration shows.
 */
private fun ShipAPI.captureComponents(armor: ArmorInfo?): Components? {
    if (armor == null || variant?.hasTag("fx_drone") == true) return null
    val stats = mutableStats
    val wMult = stats.combatWeaponRepairTimeMult.value().coerceAtLeast(0.01f)
    val eMult = stats.combatEngineRepairTimeMult.value().coerceAtLeast(0.01f)
    val iList = ArrayList<Int>(); val jList = ArrayList<Int>()
    val hp = ArrayList<Float>(); val max = ArrayList<Float>(); val rate = ArrayList<Float>(); val state = ArrayList<Int>()
    val slot = ArrayList<String>(); val contribution = ArrayList<Float>()
    fun cell(world: Vector2f): Boolean {
        val (lx, ly) = toLocal(world)
        val px = lx - armor.originX; val py = ly - armor.originY
        val det = armor.axisIX * armor.axisJY - armor.axisIY * armor.axisJX
        if (det == 0f) return false
        iList += kotlin.math.floor((px * armor.axisJY - py * armor.axisJX) / det).toInt()
        jList += kotlin.math.floor((armor.axisIX * py - armor.axisIY * px) / det).toInt()
        return true
    }
    for (w in allWeapons) {
        if (w.slot.isDecorative || w.isDecorative || w.type == WeaponAPI.WeaponType.LAUNCH_BAY) continue
        val m = w.maxHealth
        if (m <= 0f || !cell(w.location)) continue
        val repair = when (w.size) { WeaponAPI.WeaponSize.SMALL -> 10f; WeaponAPI.WeaponSize.MEDIUM -> 15f; else -> 20f } +
            (if (w.slot.isHardpoint) 5f else 0f)
        val dur = if (w.isDisabled) w.disabledDuration else 0f
        val raw = if (dur > 0f && dur < 1e6f && w.currHealth < m) (m - w.currHealth) / dur else m / repair
        hp += w.currHealth; max += m; rate += raw / wMult
        state += when { w.isPermanentlyDisabled -> 2; w.isDisabled -> 1; else -> 0 }
        slot += w.slot.id ?: ""; contribution += -1f
    }
    for (e in engineController?.shipEngines ?: emptyList()) {
        val m = e.maxHitpoints
        if (m <= 0f || !cell(e.location)) continue
        hp += e.hitpoints; max += m; rate += m / ENGINE_REPAIR_SECONDS / eMult
        state += when { e.isPermanentlyDisabled -> 2; e.isDisabled -> 1; else -> 0 }
        slot += ""; contribution += if (e.isSystemActivated) 0f else e.contribution
    }
    if (hp.isEmpty()) return null
    return Components(iList.toIntArray(), jList.toIntArray(), hp.toFloatArray(), max.toFloatArray(), rate.toFloatArray(),
        state.toIntArray(), slot, contribution.toFloatArray())
}

private fun ShipAPI.geometry(): Geometry? {
    val grid = armorGrid ?: return null
    return geometryCache.getOrPut(this) {
        val (ox, oy) = toLocal(grid.getLocation(0, 0))
        val (ix, iy) = toLocal(grid.getLocation(1, 0))
        val (jx, jy) = toLocal(grid.getLocation(0, 1))
        Geometry(ox, oy, ix - ox, iy - oy, jx - ox, jy - oy)
    }
}

/** [effectId]: a system on now, whose modifiers are left out of the damage-taken mults. */
private fun ShipAPI.captureArmor(effectId: String? = null): ArmorInfo? {
    val grid = armorGrid ?: return null
    val cells = grid.grid ?: return null
    val w = cells.size
    if (w < 2) return null
    val h = cells[0].size
    if (h < 2) return null
    val flat = FloatArray(w * h)
    for (i in 0 until w) System.arraycopy(cells[i], 0, flat, i * h, h)
    val g = geometry() ?: return null
    val stats = mutableStats
    return ArmorInfo(
        width = w, height = h, cells = flat, rating = grid.armorRating,
        originX = g.originX, originY = g.originY, axisIX = g.axisIX, axisIY = g.axisIY, axisJX = g.axisJX, axisJY = g.axisJY,
        armorDamageTakenMult = effectId?.let { stats.armorDamageTakenMult.valueWithout(it) }
            ?: stats.armorDamageTakenMult.value(),
        kineticArmorDamageTakenMult = stats.kineticArmorDamageTakenMult.value(),
        effectiveArmorBonus = stats.effectiveArmorBonus.toBonus(),
        minArmorFraction = stats.minArmorFraction.value(),
        maxArmorDamageReduction = stats.maxArmorDamageReduction.value(),
        hullDamageTakenMult = effectId?.let { stats.hullDamageTakenMult.valueWithout(it) }
            ?: stats.hullDamageTakenMult.value(),
    )
}

private fun ShipAPI.laneCellsFor(armor: ArmorInfo?): IntArray {
    val g = geometry() ?: return IntArray(0)
    g.laneCells?.let { return it }
    val segments = exactBounds?.origSegments ?: emptyList()
    val quads = FloatArray(segments.size * 4)
    for ((k, seg) in segments.withIndex()) {
        quads[k * 4] = seg.p1.x; quads[k * 4 + 1] = seg.p1.y; quads[k * 4 + 2] = seg.p2.x; quads[k * 4 + 3] = seg.p2.y
    }
    val cells = DefenseResolver.laneCells(armor, quads)
    g.laneCells = cells
    return cells
}

private fun ShipAPI.rayCellsFor(armor: ArmorInfo?): IntArray {
    val g = geometry() ?: return DefenseResolver.rayCells(null, FloatArray(0), collisionRadius)
    g.rayCells?.let { return it }
    val segments = exactBounds?.origSegments ?: emptyList()
    val quads = FloatArray(segments.size * 4)
    for ((k, seg) in segments.withIndex()) {
        quads[k * 4] = seg.p1.x; quads[k * 4 + 1] = seg.p1.y; quads[k * 4 + 2] = seg.p2.x; quads[k * 4 + 3] = seg.p2.y
    }
    val cells = DefenseResolver.rayCells(armor, quads, collisionRadius * 0.7f)
    g.rayCells = cells
    return cells
}

/** A missile's sprite size (width, height): the live missile's sprite, else its hull spec's sprite; null: unknown. */
private fun missileSprite(spec: MissileSpecAPI, live: MissileAPI?): Pair<Float, Float>? = runCatching {
    live?.spriteAPI?.let { return@runCatching it.width to it.height }
    val hull = spec.hullSpec ?: return@runCatching null
    MissileSpriteSize.of(hull)
}.getOrNull()

/**
 * A missile hull spec's sprite size as vanilla sizes the missile's sprite (entities/Missile.java:267-270, RC7:
 * getHullSpec().getSpriteSpec(), its size, not the image's: the image size read until 2026-11-24 put the Annihilator
 * at 10x21 for its spec's 4x18, the Harpoon at 12x26 for 10x22). getSpriteSpec is public on the spec class but not in
 * the API (invoked by name); the sprite spec (loading/specs/o00O.java) holds 5 floats, in declaration order [0] the
 * width (`Ô00000`) and [1] the height (`o00000`), set together by Ò00000(w, h). A spec that doesn't match turns the
 * read off, logged once (null: the size is unknown, 0 in the snapshot). Cached per hull id. Main thread only.
 */
private object MissileSpriteSize {
    private val cache = HashMap<String, Pair<Float, Float>?>()
    private var broken = false

    fun of(hull: com.fs.starfarer.api.combat.ShipHullSpecAPI): Pair<Float, Float>? {
        if (broken) return null
        val id = hull.hullId ?: return null
        if (cache.containsKey(id)) return cache[id]
        val size = runCatching {
            val sprite = org.starficz.combataitweaks.ReflectionUtils.invoke(hull, "getSpriteSpec") ?: return@runCatching null
            val floats = sprite.javaClass.getFieldsMatching(type = Float::class.javaPrimitiveType)
                .filter { f -> runCatching { f.get(null) }.isFailure }
            if (floats.size != 5) error("${sprite.javaClass.name}: ${floats.size} float fields, not 5")
            (floats[0].get(sprite) as Float) to (floats[1].get(sprite) as Float)
        }.getOrElse {
            broken = true
            Global.getLogger(MissileSpriteSize::class.java).warn("CAT: missile sprite size capture off: $it")
            null
        }
        cache[id] = size
        return size
    }
}
