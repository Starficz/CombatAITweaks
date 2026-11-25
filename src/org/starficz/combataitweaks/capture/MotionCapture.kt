package org.starficz.combataitweaks.capture

import com.fs.starfarer.api.impl.campaign.ids.Stats
import com.fs.starfarer.api.impl.campaign.skills.CoordinatedManeuversScript
import kotlin.math.max
import com.fs.starfarer.api.Global
import com.fs.starfarer.api.combat.CombatAssignmentType
import com.fs.starfarer.api.combat.CombatEngineAPI
import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.combat.ShipHullSpecAPI
import com.fs.starfarer.api.combat.ShipSystemAPI
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags
import com.fs.starfarer.api.combat.WeaponAPI
import com.fs.starfarer.api.util.Misc
import org.lazywizard.lazylib.MathUtils
import org.lazywizard.lazylib.ext.getAngle
import org.lazywizard.lazylib.ext.minus
import org.lazywizard.lazylib.ext.rotate
import org.starficz.combataitweaks.getOnTimeRemaining
import org.starficz.combataitweaks.capture.VanillaTarget
import org.starficz.combataitweaks.sim.model.BackOffTraits
import org.starficz.combataitweaks.sim.model.Engagement
import org.starficz.combataitweaks.sim.model.HullClass
import org.starficz.combataitweaks.sim.model.SimShip
import org.starficz.combataitweaks.sim.model.SystemInfo
import org.starficz.combataitweaks.sim.systems.mobilityKind
import org.starficz.combataitweaks.sim.model.WeaponInfo
import org.starficz.combataitweaks.sim.model.WeaponKind
import org.starficz.combataitweaks.sim.model.WeaponSize
import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.model.*
/** The movement half of a batch snapshot: every ship as the `sim` package sees it. */
class MotionCapture(
    val ships: List<SimShip>,
    /** Vanilla's targeting radius from each ship to each protected ship: (protected id, other id) -> radius. */
    val targetingRadius: Map<String, Map<String, Float>>,
    /** The other way round, for each protected ship's targets only: (protected id, target id) -> target's radius. */
    val ownTargetRadius: Map<String, Map<String, Float>> = emptyMap(),
)

/** Engine damage's modifier id on the engine stats (ship/_c85.java:54 ENGINE_DAMAGE_KEY, :437; RC4). */
private const val ENGINE_DAMAGE_PENALTY = "engine_damage_penalty"

/** The microburn's post-use boost's modifier id (MicroBurnStats.PBBoostPostSystemUse.BONUS_ID, data/shipsystems/scripts). */
private const val MICROBURN_POST_BOOST = "PBBoostPostSystemUse_bonus"

/**
 * Vanilla ships' targeting radii ([captureVanillaRadii]): toward this many of the nearest enemies each, besides its
 * maneuver and ship targets. A capture bound, not behaviour: vanilla re-picks targets within 2,200-2,700 su, and a
 * fight's ships hardly see more than this many enemies in reach.
 */
private const val RADII_NEAREST = 8

/** Toggle systems (burn drive toggle and the like) have no fixed active time; assume they stay on this long. */
private const val TOGGLE_ACTIVE_TIME = 10f

/** Same ship filter as the damage half of the capture, so both halves describe the same ships. */
fun ShipAPI.isCapturedForPrediction(): Boolean {
    if (hullSpec.hullId == "dem_drone") return false
    if (isShuttlePod || isHulk || !isAlive || isPiece) return false
    if (isFighter && (isLanding || isFinishedLanding || wing?.isReturning(this) == true)) return false
    return true
}

/**
 * Captures every ship for the movement model. Main thread only.
 * @param protectedIds ships predictions are requested for; targeting radii are measured to these.
 */
fun CombatEngineAPI.captureMotion(protectedIds: Set<String>): MotionCapture {
    val captured = ships.filter { it.isCapturedForPrediction() }
    val seen = arrayOf(seenEnemies(0), seenEnemies(1))
    val simShips = captured.map { it.toSimShip(if (it.owner in 0..1) seen[1 - it.owner] else emptyMap()) }

    val settings = Global.getSettings()
    val radii = HashMap<String, Map<String, Float>>()
    val ownRadii = HashMap<String, Map<String, Float>>()
    for (p in captured) {
        if (p.id !in protectedIds) continue
        radii[p.id] = captured.filter { it !== p }.associate { it.id to settings.getTargetingRadius(it.location, p, false) }
        // the ships CAT may advance on: vanilla's maneuver target and the ship target
        val maneuverTarget = VanillaTarget.of(p)
        ownRadii[p.id] = listOfNotNull(maneuverTarget, p.shipTarget).filter { it !== p }
            .associate { it.id to settings.getTargetingRadius(p.location, it, false) }
    }
    captureVanillaRadii(captured, radii)
    return MotionCapture(simShips, radii, ownRadii)
}

/**
 * Every vanilla ship's targeting radius toward its targets, into [radii] as (target id, observer id) -> radius, the
 * shape the sim's `radii(a, t)` reads (VanillaSim.kt: `targetingRadius[t.id][a.id]`, capped at t's collision radius
 * there, as OO0O.java:3260-3266, RC7). Vanilla's maneuvers hold their range plus the target's bounds reach toward
 * them (OO0O.java:3297-3381: the sprite's ellipse along the bearing + 10), not its collision radius; without these the
 * sim held every strafe of a vanilla ship ~27-29 su long (vv-capture3). Observers: the non-fighter ships (station
 * modules aside); targets: its maneuver target, its ship target and its [RADII_NEAREST] nearest non-fighter enemies.
 * Pairs already measured (toward CAT ships) are kept. Cost: at most observers x ([RADII_NEAREST] + 2) calls of
 * getTargetingRadius (closed form, no allocation), the entries a snapshot adds to its `targetingRadius`.
 * @return the calls made.
 */
internal fun captureVanillaRadii(captured: List<ShipAPI>, radii: HashMap<String, Map<String, Float>>): Int {
    val settings = Global.getSettings()
    val ships = captured.filter { !it.isFighter }
    val add = HashMap<String, HashMap<String, Float>>()
    var calls = 0
    for (a in ships) {
        if (a.isStationModule) continue
        val near = ships.filter { it.owner != a.owner && it.owner in 0..1 }
            .sortedBy { MathUtils.getDistanceSquared(it.location, a.location) }.take(RADII_NEAREST)
        val picks = LinkedHashSet<ShipAPI>(near)
        VanillaTarget.of(a)?.let { picks += it }
        a.shipTarget?.let { picks += it }
        for (t in picks) {
            if (t === a || t.isFighter || radii[t.id]?.containsKey(a.id) == true) continue
            add.getOrPut(t.id) { HashMap() }[a.id] = settings.getTargetingRadius(a.location, t, false)
            calls++
        }
    }
    for ((t, m) in add) radii[t] = radii[t]?.let { it + m } ?: m
    return calls
}

/**
 * Side [owner]'s seen-enemies list: enemy ship id -> seconds left on it (CombatFleetManager.getSeenEnemies, public
 * on the implementation, not in CombatFleetManagerAPI: obf combat/CombatFleetManager.java:426-457, RC4; a
 * TimeoutTracker of deployed fleet members). Empty when unreadable (another game version).
 */
private fun CombatEngineAPI.seenEnemies(owner: Int): Map<String, Float> {
    if (seenBroken) return emptyMap()
    val fm = getFleetManager(owner) ?: return emptyMap()
    return runCatching {
        @Suppress("UNCHECKED_CAST")
        val tracker = org.starficz.combataitweaks.ReflectionUtils.invoke(fm, "getSeenEnemies")
            as? com.fs.starfarer.api.util.TimeoutTracker<Any> ?: return emptyMap()
        val out = HashMap<String, Float>()
        for (item in tracker.items) {
            val id = (item as? com.fs.starfarer.api.combat.DeployedFleetMemberAPI)?.ship?.id ?: continue
            out[id] = tracker.getRemaining(item)
        }
        out
    }.getOrElse {
        seenBroken = true
        Global.getLogger(MotionCapture::class.java).warn("CAT: seen-enemies capture off: $it")
        emptyMap()
    }
}

/** The seen-enemies read failed once (another game version): stop trying. */
private var seenBroken = false

private fun ShipAPI.toSimShip(seen: Map<String, Float>): SimShip {
    val weapons = captureWeaponInfo()
    val parent = if (isStationModule) parentStation else null
    val flags = shipAI?.aiFlags
    val maneuverTarget = VanillaTarget.of(this)
    val maneuverRange = flags?.takeIf { it.hasFlag(AIFlags.MANEUVER_RANGE_FROM_TARGET) }
        ?.getCustom(AIFlags.MANEUVER_RANGE_FROM_TARGET) as? Float

    val silence = when {
        fluxTracker.isOverloaded -> fluxTracker.overloadTimeRemaining
        fluxTracker.isVenting -> fluxTracker.timeToVent
        else -> 0f
    }
    // the engine stats without the ship's own system's effect (a speed system on at the capture used to be kept as the
    // ship's top speed for the whole forecast and then added again: n49 seed 8, an Odyssey captured mid-microburn at
    // 670 cruise flew ~460 su/s in the sim)
    val ownEffect = system?.takeIf { it.isOn || it.effectLevel > 0f }?.specAPI?.id?.let { SystemProfiles.effectId(it) }
    // the travel drive too (deployment's fly-in: +600 top speed and acceleration, TravelDriveStats): kept at the first
    // snapshots, the sim flew the fleets together at fly-in speed, forecast contact ~15 s early and seeded the retreat
    // search with a false failing time (2026-11-19, agents/freeze57: the start-of-battle freezes)
    val travelEffect = travelDrive?.takeIf { it.isOn || it.effectLevel > 0f }?.specAPI?.id?.let { SystemProfiles.effectId(it) }
    // Always from the stats, never the engine controller's effective getters (ShipAPI.getMaxSpeed() & co.): those
    // include engine damage's "engine_damage_penalty" mult (1 - disabled share on all five stats,
    // ship/_c85.java:426-450), which the sim applies again from the captured engine components (Defense.engineMult),
    // and read 1 for everything while the engines are disabled (_c85.java:499-505). Left out too: the microburn's
    // post-use boost (MicroBurnStats.PBBoostPostSystemUse, its own id: +200 % acceleration, deceleration and turn
    // acceleration, +100 % turn rate for 3 s after each use, kept as the ship's agility for the whole forecast).
    val leftOut = listOfNotNull(ownEffect, travelEffect, ENGINE_DAMAGE_PENALTY, MICROBURN_POST_BOOST)
    // (the effective getters' floor of 1, _c85.java:522-544)
    fun com.fs.starfarer.api.combat.MutableStat.noSys(): Float = valueWithout(leftOut).coerceAtLeast(1f)
    var topSpeed = mutableStats.maxSpeed.noSys()
    // a fighter of a carrier pulling its fighters back keeps up with it (_c85.java:511-516; returning ones aren't captured)
    wing?.sourceShip?.takeIf { isFighter && it.isPullBackFighters }?.let { topSpeed = max(topSpeed, it.maxSpeed + 20f) }
    val cruise = if (isEngineBoostActive) topSpeed - mutableStats.zeroFluxSpeedBoost.modifiedValue else topSpeed

    val fire = Engagement.fireRange(weapons, collisionRadius)

    return SimShip(
        id = id,
        owner = owner,
        hullClass = when (hullSize) {
            ShipAPI.HullSize.FIGHTER -> HullClass.FIGHTER
            ShipAPI.HullSize.FRIGATE -> HullClass.FRIGATE
            ShipAPI.HullSize.DESTROYER -> HullClass.DESTROYER
            ShipAPI.HullSize.CRUISER -> HullClass.CRUISER
            ShipAPI.HullSize.CAPITAL_SHIP -> HullClass.CAPITAL
            else -> HullClass.OTHER
        },
        collisionRadius = collisionRadius,
        x = location.x, y = location.y,
        vx = velocity.x, vy = velocity.y,
        facing = facing,
        angularVelocity = angularVelocity,
        maxSpeed = topSpeed,
        acceleration = mutableStats.acceleration.noSys(),
        deceleration = mutableStats.deceleration.noSys(),
        turnAcceleration = mutableStats.turnAcceleration.noSys(),
        maxTurnRate = mutableStats.maxTurnRate.noSys(),
        timeMult = mutableStats.timeMult.modifiedValue,
        cruiseSpeed = cruise.coerceAtLeast(0f),
        engineClean = true,
        fireRange = if (fire[0] > 0f) fire[0] else -1f,
        fireBeam = fire[1] > 0f,
        hitpoints = hitpoints,
        silenceTime = silence,
        hardFluxLevel = hardFluxLevel,
        isPhaseShip = phaseCloak != null,
        system = system?.let { SystemEffects.learn(this); it.toSystemInfo(this) },
        weaponReach = Engagement.weaponReach(weapons),
        engagementRange = Engagement.baseRange(weapons, collisionRadius),
        bestFacingOffset = Engagement.bestFacingOffset(weapons),
        maneuverTargetId = maneuverTarget?.id,
        maneuverRange = maneuverRange,
        carrierId = wing?.sourceShip?.id,
        wingRange = wing?.range ?: 0f,
        parentId = parent?.id,
        moduleOffsetDist = parent?.let { MathUtils.getDistance(it.location, location) } ?: 0f,
        moduleOffsetAngle = parent?.let { Misc.normalizeAngle(it.location.getAngle(location) - it.facing) } ?: 0f,
        moduleFacingOffset = parent?.let { Misc.normalizeAngle(facing - it.facing) } ?: 0f,
        backOff = backOffTraits(),
        gunReach = Engagement.gunReach(weapons),
        hullLevel = hullLevel,
        explosionRadius = shipExplosionRadius,
        zeroFluxBoost = mutableStats.zeroFluxSpeedBoost.modifiedValue,
        zeroFluxLevel = mutableStats.zeroFluxMinimumFluxLevel.modifiedValue,
        missilePanic = variant?.hasHullMod("missile_reload") == true ||
            hullSpec?.hints?.contains(ShipHullSpecAPI.ShipTypeHints.ALWAYS_PANIC) == true,
        cr = currentCR,
        shipTargetId = shipTarget?.takeIf { it !== this && !it.isFighter }?.id,
        fogHidden = owner in 0..1 && Global.getCombatEngine()?.getFogOfWar(1 - owner)?.isVisible(this) == false,
        // (fighters: their own; the sim lets only its wing leaders reveal)
        sightRadius = if (isDrone || isStationModule) 0f else mutableStats.sightRadiusMod.computeEffective(3000f),
        seenLeft = seen[id] ?: 0f,
        travel = travelEffect?.let { captureTravel(it, leftOut) },
        reallyPhaseShip = isReallyPhaseShip,
        mass = mass,
        slotSystem = phaseCloak?.takeIf { realCloak() == null }?.toSystemInfo(this),
        objCapRange = mutableStats.dynamic.getValue(Stats.SHIP_OBJECTIVE_CAP_RANGE_MOD, 500f),
        objCapRate = mutableStats.dynamic.getValue(Stats.SHIP_OBJECTIVE_CAP_RATE_MULT),
        navBonus = mutableStats.maxSpeed.getPercentStatMod(CoordinatedManeuversScript.BONUS_ID)?.value ?: 0f,
    )
}

/**
 * Its phase slot's system when that is a phase cloak: one whose AI is the cloak's (aiType PHASE_CLOAK; vanilla builds
 * the slot's AI from it, BasicShipAI.java:118-119, RC7), or a mod's own AI on a spec flagged isPhaseCloak
 * (ship_systems.csv; vanilla's only cloak, phasecloak, sets it). Not the Vanguard's damper (DAMPER_FIELD).
 */
internal fun ShipAPI.realCloak(): ShipSystemAPI? = phaseCloak?.takeIf { c ->
    val spec = c.specAPI ?: return@takeIf false
    val ai = SystemAiType.of(spec)
    ai == "PHASE_CLOAK" || (ai != "DAMPER_FIELD" && spec.isPhaseCloak)
}

/**
 * The travel drive on now ([TravelDriveInfo]): its state and its share of each engine stat, the stat with the drive's
 * modifiers ([travelEffect]) minus without ([leftOut] holds them both). Null when the drive isn't in IN, ACTIVE or OUT.
 * Its ACTIVE time comes from the ship's drive timer ([driveTimeLeft]), not the system's clock: a toggle's on time
 * left is nothing past its charge-down, so ACTIVE read 0 s left and the sim slowed deploying ships ~1 s early.
 */
private fun ShipAPI.captureTravel(travelEffect: String, leftOut: List<String>): TravelDriveInfo? {
    val d = travelDrive ?: return null
    val st = when (d.state) {
        ShipSystemAPI.SystemState.IN -> 1
        ShipSystemAPI.SystemState.ACTIVE -> 2
        ShipSystemAPI.SystemState.OUT -> 3
        else -> return null
    }
    val keep = leftOut - travelEffect
    fun com.fs.starfarer.api.combat.MutableStat.add() = valueWithout(keep) - valueWithout(leftOut)
    val ms = mutableStats
    val drive = driveTimeLeft()
    val inLeft = d.chargeUpDur * (1f - d.effectLevel)
    // without the timer (unreadable): the system's own clock, as before
    val activeLeft = if (drive >= 0f) drive else (d.getOnTimeRemaining() - d.chargeDownDur).coerceAtLeast(0f)
    return TravelDriveInfo(
        state = st, effectLevel = d.effectLevel,
        stateLeft = when (st) {
            1 -> inLeft
            2 -> activeLeft
            else -> d.chargeDownDur * d.effectLevel
        },
        inTime = d.chargeUpDur,
        activeDur = when (st) {
            1 -> if (drive >= 0f) (drive - inLeft).coerceAtLeast(0f) else d.chargeActiveDur
            2 -> activeLeft
            else -> 0f
        },
        outTime = d.chargeDownDur,
        speedAdd = ms.maxSpeed.add(), accelAdd = ms.acceleration.add(), decelAdd = ms.deceleration.add(),
        turnAccelAdd = ms.turnAcceleration.add(), turnRateAdd = ms.maxTurnRate.add(),
        driveLeft = drive,
    )
}

/**
 * The ship's travel drive timer, Ship.remainingDriveDur (obf combat/entities/Ship.java:241; no API getter: only
 * turnOnTravelDrive(dur) / turnOffTravelDrive set it), by name on the implementation; -1 when unreadable (another
 * game version: off from then on, logged once).
 */
private fun ShipAPI.driveTimeLeft(): Float {
    if (driveBroken) return -1f
    return runCatching {
        val f = driveField ?: org.starficz.combataitweaks.ReflectionUtils.run {
            this@driveTimeLeft.getFieldsMatching(name = "remainingDriveDur", type = Float::class.javaPrimitiveType,
                searchSuperclass = true).single()
        }.also { driveField = it }
        (f.get(this) as Float).coerceAtLeast(0f)
    }.getOrElse {
        driveBroken = true
        Global.getLogger(MotionCapture::class.java).warn("CAT: travel drive timer capture off: $it")
        -1f
    }
}

private var driveField: org.starficz.combataitweaks.ReflectionUtils.ReflectedField? = null
private var driveBroken = false

/** The hulks on the field (not fighters or shuttle pods): the sim's line-of-fire, threat and burn-drive obstacles. */
fun CombatEngineAPI.captureHulks(): List<Obstacle> {
    val out = ArrayList<Obstacle>()
    for (s in ships) {
        if (!s.isHulk || s.isFighter || s.isShuttlePod) continue
        out += Obstacle(s.location.x, s.location.y, s.velocity.x, s.velocity.y, s.collisionRadius, s.hullSize.ordinal)
    }
    return out
}

/** Side [owner]'s AVOID task targets (its task managers' assignments of type AVOID on ships). */
fun CombatEngineAPI.captureAvoid(owner: Int): List<String> {
    val fm = getFleetManager(owner) ?: return emptyList()
    var out: ArrayList<String>? = null
    for (ally in booleanArrayOf(false, true)) {
        val tasks = runCatching { fm.getTaskManager(ally) }.getOrNull() ?: continue
        for (a in tasks.allAssignments) {
            if (a.type != CombatAssignmentType.AVOID) continue
            val id = (a.target as? com.fs.starfarer.api.combat.DeployedFleetMemberAPI)?.ship?.id ?: continue
            (out ?: ArrayList<String>().also { out = it }) += id
        }
    }
    return out ?: emptyList()
}

/**
 * When this ship's AI backs off under flux (plan §13.8); null for fighters, modules and ships without an AI (the
 * player's). Translation of obfuscated code (combat.ai.N and StrafeTargetManeuverV2):
 * - the personality is the AI config's override, else the captain's; full assault, an intercept order or a strike
 *   order (non-carriers) make it reckless;
 * - the CR offset grows as peak CR time runs out: (1 - min(1, peak time left / min(90, no-loss seconds))) x 0.4,
 *   + (0.6 - CR) x 0.4 once it is past peak; halved for cautious and timid, a quarter for phase ships.
 */
private fun ShipAPI.backOffTraits(): BackOffTraits? {
    if (isFighter || isStationModule) return null
    val ai = shipAI ?: return null
    val noLoss = minOf(90f, hullSpec.noCRLossSeconds)
    val peak = mutableStats.peakCRDuration.computeEffective(hullSpec.noCRLossTime)
    val left = maxOf(0f, peak - timeDeployedForCRReduction)
    var cr = if (noLoss > 0f) (1f - minOf(1f, left / noLoss)) * 0.4f else 0f
    // the personality only scales a non-zero offset: looked up only then
    if (cr > 0f) {
        cr += maxOf(0f, 0.6f - currentCR) * 0.4f
        val config = runCatching { ai.config }.getOrNull()
        var personality = config?.personalityOverride ?: captain?.personalityAPI?.id
        val tasks = Global.getCombatEngine()?.getFleetManager(owner)?.getTaskManager(isAlly)
        val order = tasks?.getAssignmentFor(this)?.type
        if (tasks?.isFullAssault == true || order == CombatAssignmentType.INTERCEPT ||
            (order == CombatAssignmentType.STRIKE && variant?.isCarrier != true)) {
            personality = "reckless"
        }
        if (personality == "cautious" || personality == "timid") cr *= 0.5f
    }
    if (phaseCloak != null) cr *= 0.25f

    // the sim reads crOffset only (Maneuvers.kt); the other traits keep their defaults
    return BackOffTraits(crOffset = cr)
}

/**
 * Only systems whose AI hints say they move the ship matter to the movement model. Vanilla's hints are averages
 * (burn drive says +100 where its script gives up to +200); they're what vanilla's own threat evaluator uses.
 */
/** A ship's mobility system as the movement model sees it. */
internal fun mobilityInfo(system: ShipSystemAPI): SystemInfo? = system.toSystemInfo(null)

private fun ShipSystemAPI.toSystemInfo(ship: ShipAPI?): SystemInfo? {
    val hints = specAPI.getAIHints2() ?: return null
    val burst = hints.burstMovementPotential
    val speed = hints.activeSpeedIncrease
    // the per-system models go by vanilla's AI type (a mod's system with a vanilla AI type runs that AI)
    val aiType = SystemAiType.of(specAPI)
    val modelled = aiType in MODELLED_AI_TYPES || mobilityKind(id) != null
    if (burst <= 0f && speed <= 0f && !modelled) return null
    // out of charges: usable again when the next one regenerates (as the damage capture's system threats); a burn
    // on its last charge is out of ammo while it runs, and used to read as never usable, the burn itself unseen
    val reload = if (isOutOfAmmo) {
        if (ammoPerSecond <= 0f) Float.MAX_VALUE else (1f - ammoReloadProgress) / ammoPerSecond
    } else 0f
    val on = state == ShipSystemAPI.SystemState.IN || state == ShipSystemAPI.SystemState.ACTIVE
    val readyIn = when (state) {
        ShipSystemAPI.SystemState.IDLE -> 0f
        ShipSystemAPI.SystemState.COOLDOWN -> cooldownRemaining
        else -> getOnTimeRemaining() + cooldown
    }
    val activeTime = (if (specAPI.isToggle) TOGGLE_ACTIVE_TIME else chargeUpDur + chargeActiveDur).coerceAtLeast(0.1f)
    val d = SystemSpecs.of(specAPI)
    val full = ship?.let { SystemEffects.full(it, this, aiType) }
    val mineAi = if (aiType == "MINE_STRIKE") script as? com.fs.starfarer.api.impl.combat.MineStrikeStatsAIInfoProvider else null
    val mine = if (aiType == "MINE_STRIKE") SystemEffects.mineOf(id) else null
    return SystemInfo(
        readyIn = max(readyIn, reload),
        activeTime = activeTime,
        cooldown = chargeDownDur + cooldown,
        burstPotential = burst,
        activeSpeedIncrease = speed,
        // already on at the snapshot: the charge-up and active time still to come (the charge-down doesn't move it)
        activeLeft = if (on) (getOnTimeRemaining() - chargeDownDur).coerceIn(0f, activeTime) else 0f,
        // the per-system model (sim/MobilitySystems.kt)
        id = id,
        inTime = chargeUpDur, activeDur = chargeActiveDur, outTime = chargeDownDur, cooldownDur = cooldown,
        toggle = specAPI.isToggle,
        charges = if (maxAmmo in 1..1000) ammo else Int.MAX_VALUE,
        maxCharges = if (maxAmmo in 1..1000) maxAmmo else Int.MAX_VALUE,
        regen = if (maxAmmo in 1..1000) ammoPerSecond else 0f,
        regenProgress = if (maxAmmo in 1..1000) ammoReloadProgress else 0f,
        state = when (state) {
            ShipSystemAPI.SystemState.IN -> 1
            ShipSystemAPI.SystemState.ACTIVE -> 2
            ShipSystemAPI.SystemState.OUT -> 3
            ShipSystemAPI.SystemState.COOLDOWN -> 4
            else -> 0
        },
        // effect level ramps linearly over the charge-up and charge-down
        stateLeft = when (state) {
            ShipSystemAPI.SystemState.IN -> chargeUpDur * (1f - effectLevel)
            ShipSystemAPI.SystemState.ACTIVE -> (getOnTimeRemaining() - chargeDownDur).coerceAtLeast(0f)
            ShipSystemAPI.SystemState.OUT -> chargeDownDur * effectLevel
            ShipSystemAPI.SystemState.COOLDOWN -> cooldownRemaining
            else -> 0f
        },
        fluxPerUse = fluxPerUse, fluxPerSecond = fluxPerSecond,
        slotAngles = ship?.allWeapons?.filter { it.slot?.isSystemSlot == true }?.map { it.slot.angle }?.toFloatArray() ?: FloatArray(0),
        slotForward = ship?.allWeapons?.filter { it.slot?.isSystemSlot == true }?.map { it.slot.location.x }?.toFloatArray() ?: FloatArray(0),
        slotSide = ship?.allWeapons?.filter { it.slot?.isSystemSlot == true }?.map { it.slot.location.y }?.toFloatArray() ?: FloatArray(0),
        aiType = aiType,
        // the reach the vanilla AI reads: the AIs' own statics (AcausalDisruptorStats / EntropyAmplifierStats.getMaxRange,
        // whatever the script), the mine strike's AI info provider (MineStrikeStats.getRange without one), else the spec's
        range = ship?.let { s -> when (aiType) {
            "ACAUSAL_DISRUPTOR" -> com.fs.starfarer.api.impl.combat.AcausalDisruptorStats.getMaxRange(s)
            "ENTROPY_AMPLIFIER" -> com.fs.starfarer.api.impl.combat.EntropyAmplifierStats.getMaxRange(s)
            "MINE_STRIKE" -> mineAi?.let { p -> runCatching { p.getMineRange(s) }.getOrNull() }
                ?: com.fs.starfarer.api.impl.combat.MineStrikeStats.getRange(s)
            else -> runCatching { specAPI.getRange(s.mutableStats) }.getOrNull()
        } } ?: 0f,
        engineMods = SystemEffects.engineOf(id),
        // the system's own numbers (docs/vanilla-ai/system-sources.md): its spec's, its full effect, its mine
        restrict = d.restrict, randomRange = d.randomRange, weaponTypes = d.weaponTypes, minReload = d.minReload,
        reloadBaseOnly = d.reloadBaseOnly, script = d.script,
        hullSpeed = ship?.hullSpec?.engineSpec?.maxSpeed ?: -1f,
        hullTaken = full?.hullTaken ?: -1f, armorTaken = full?.armorTaken ?: -1f, shieldTaken = full?.shieldTaken ?: -1f,
        upkeepMult = full?.upkeepMult ?: -1f, timeMult = full?.timeMult ?: -1f, targetMult = full?.targetMult ?: -1f,
        overload = full?.overload ?: -1f,
        wpnCount = d.wpnCount, wpnRange = d.wpnRange, wpnFlight = d.wpnFlight, wpnFlameout = d.wpnFlameout,
        wpnChance = d.wpnChance, wpnEffectRange = d.wpnEffectRange, wpnDamage = d.wpnDamage,
        mineFuse = mineAi?.let { p -> runCatching { p.fuseTime }.getOrNull() } ?: -1f,
        mineDamage = mine?.get(0) ?: -1f, mineReach = mine?.get(1) ?: -1f, mineHp = mine?.get(2) ?: -1f,
        mineRadius = mine?.get(3) ?: -1f,
        mineLive = if (d.script == com.fs.starfarer.api.impl.combat.MineStrikeStats::class.java.name)
            com.fs.starfarer.api.impl.combat.MineStrikeStats.LIVE_TIME else -1f,
    )
}

/** The AI types the sim has a model for (sim/MobilitySystems.kt, DisplacerSystem.kt). */
private val MODELLED_AI_TYPES = setOf("BURN_DRIVE", "BURN_DRIVE_TOGGLE", "MANEUVERING_JETS", "PHASE_DISPLACER", "DAMPER_FIELD", "ACAUSAL_DISRUPTOR",
    "FORTRESS_SHIELD", "PHASE_TELEPORTER_2", "PHASE_TELEPORTER", "ENTROPY_AMPLIFIER", "TEMPORAL_SHELL",
    // the support systems (sim/systems/SupportSystems.kt)
    "FLARE", "FLARE_JAMMER", "CANISTER_FLAK", "FAST_RELOAD", "AMMO_RELOAD", "MINE_STRIKE", "INTERDICTOR",
    "TARGETING_FEED", "RESERVE_DEPLOYMENT", "RECALL_DEVICE", "DRONE_LAUNCHER_PD", "DRONE_LAUNCHER_STANDARD")

/** Weapons as the engagement-range and facing rules see them (weapon groups only, as vanilla's scan does). */
private fun ShipAPI.captureWeaponInfo(): List<WeaponInfo> {
    val result = ArrayList<WeaponInfo>()
    for ((groupIndex, group) in weaponGroupsCopy.withIndex()) {
        for (w in group.weaponsCopy) {
            if (w.isDecorative || w.slot.isDecorative) continue
            val kind = when (w.type) {
                WeaponAPI.WeaponType.BALLISTIC -> WeaponKind.BALLISTIC
                WeaponAPI.WeaponType.ENERGY -> WeaponKind.ENERGY
                WeaponAPI.WeaponType.MISSILE -> WeaponKind.MISSILE
                else -> WeaponKind.OTHER
            }
            if (w.type == WeaponAPI.WeaponType.LAUNCH_BAY) continue
            val hasAmmo = !w.usesAmmo() || w.ammo > 0
            val burst = w.spec.burstSize.coerceAtLeast(1)
            val local = (w.location - location).rotate(-facing)
            result += WeaponInfo(
                group = groupIndex,
                size = when (w.size) {
                    WeaponAPI.WeaponSize.SMALL -> WeaponSize.SMALL
                    WeaponAPI.WeaponSize.LARGE -> WeaponSize.LARGE
                    else -> WeaponSize.MEDIUM
                },
                kind = kind,
                isHardpoint = w.slot.isHardpoint,
                slotAngle = w.slot.angle,
                arc = w.arc,
                range = w.range,
                slotForward = local.x,
                usable = hasAmmo && !w.hasAIHint(WeaponAPI.AIHints.NO_MANUAL_FIRE),
                lowAmmoMissile = kind == WeaponKind.MISSILE && w.usesAmmo() && w.ammo <= burst * 5 &&
                    !w.hasAIHint(WeaponAPI.AIHints.DO_NOT_CONSERVE),
                pd = w.hasAIHint(WeaponAPI.AIHints.PD),
                pdOnly = w.hasAIHint(WeaponAPI.AIHints.PD_ONLY),
                dps = w.derivedStats.dps,
                beam = w.isBeam,
                slotSide = local.y,
                pdAlso = w.hasAIHint(WeaponAPI.AIHints.PD_ALSO),
            )
        }
    }
    return result
}

/**
 * Every ship's vanilla AI inputs ([org.starficz.combataitweaks.sim.model.VanillaInfo]) for snapshots: the vanilla-mimic sim
 * runs each AI ship's decisions from them (docs/vanilla-sim-plan.md). Fighters and station modules are left out.
 * Main thread.
 */
fun CombatEngineAPI.captureVanilla(): Map<String, org.starficz.combataitweaks.sim.model.VanillaInfo> {
    val aitOn = AitCapture.isEnabled()
    val out = HashMap<String, org.starficz.combataitweaks.sim.model.VanillaInfo>()
    val flagNames = AIFlags.values()
    for (ship in ships) {
        if (ship.isFighter || ship.isStationModule || !ship.isAlive || ship.isHulk || !ship.isCapturedForPrediction()) continue
        val ai = ship.shipAI
        val config = ai?.let { runCatching { it.config }.getOrNull() }
        // the officer's personality, raw (the hard-flux threshold reads only this; decisions.md §4.4)
        val personality = config?.personalityOverride ?: ship.captain?.personalityAPI?.id ?: "steady"
        val tasks = getFleetManager(ship.owner)?.getTaskManager(ship.isAlly)
        val order = tasks?.getAssignmentFor(ship)?.type
        val reckless = (tasks?.isFullAssault == true || order == CombatAssignmentType.INTERCEPT ||
            (order == CombatAssignmentType.STRIKE && ship.variant?.isCarrier != true) || personality == "reckless")
        // threat range as the threat evaluator sees it: weapon range + projectile fade, guided-poor missiles aside
        var threat = 300f
        var speedSum = 0f; var speedN = 0
        for (w in ship.allWeapons) {
            if (w.isDecorative) continue
            val poor = w.type == WeaponAPI.WeaponType.MISSILE &&
                (w.hasAIHint(WeaponAPI.AIHints.GUIDED_POOR) || w.hasAIHint(WeaponAPI.AIHints.DO_NOT_AIM))
            if (!poor) threat = max(threat, w.range + if (w.isBeam) 0f else w.projectileFadeRange)
            if (w.type != WeaponAPI.WeaponType.MISSILE) {
                speedSum += if (w.isBeam) 10000f else w.projectileSpeed.coerceAtLeast(1f)
                speedN++
            }
        }
        val setFlags = ai?.aiFlags?.let { f -> flagNames.filter { f.hasFlag(it) } } ?: emptyList()
        val clock = ManeuverClockCapture.of(ship, ship.baseTimeMult())
        out[ship.id] = org.starficz.combataitweaks.sim.model.VanillaInfo(
            personality = personality,
            recklessMode = reckless && ship.variant?.hasHullMod("civgrade") != true,
            weapons = ship.captureWeaponInfo(),
            threatRange = threat,
            projectileSpeed = if (speedN > 0) speedSum / speedN else 10000f,
            automated = config?.backingOffWhileNotVentingAllowed == false,
            flags = setFlags.map { it.name },
            flagLeft = ai?.aiFlags?.let { FlagClockCapture.of(it, setFlags, ship.baseTimeMult()) } ?: FloatArray(0),
            phase = ship.realCloak()?.let { c ->
                // the cloak's own time-mult modifier (PhaseCloakStats.apply: timeMult.modifyMult(id, ...)) left out
                val baseTm = ship.baseTimeMult()
                // a cloak with its own stats script: its time mult as learned at full effect; PhaseCloakStats' otherwise
                val pcs = com.fs.starfarer.api.impl.combat.PhaseCloakStats::class.java
                val learnedTm = if (c.specAPI?.statsScriptClassName != pcs.name) SystemEffects.full(ship, c, "").timeMult else -1f
                val maxMult = if (learnedTm > 0f) learnedTm else com.fs.starfarer.api.impl.combat.PhaseCloakStats.getMaxTimeMult(ship.mutableStats)
                // PhaseCloakStats' speed cut (getSpeedMult): MIN_SPEED_MULT at the dynamic flux threshold on its base
                val fluxSpeed = com.fs.starfarer.api.impl.combat.PhaseCloakStats.FLUX_LEVEL_AFFECTS_SPEED
                org.starficz.combataitweaks.sim.model.PhaseInfo(c.fluxPerSecond, c.fluxPerUse, c.cooldown, c.cooldownRemaining, ship.isPhased,
                    baseTimeMult = baseTm, phasedTimeMult = baseTm * maxMult,
                    minSpeedMult = if (fluxSpeed) com.fs.starfarer.api.impl.combat.PhaseCloakStats.MIN_SPEED_MULT else 1f,
                    minSpeedFlux = ship.mutableStats.dynamic.getMod(com.fs.starfarer.api.impl.campaign.ids.Stats.PHASE_CLOAK_FLUX_LEVEL_FOR_MIN_SPEED_MOD)
                        .computeEffective(com.fs.starfarer.api.impl.combat.PhaseCloakStats.BASE_FLUX_LEVEL_FOR_MIN_SPEED),
                    hardFlux = c.specAPI?.generatesHardFlux() ?: true,
                    noHardDissipation = c.specAPI?.isHardDissipationAllowed?.not() ?: true)
            },
            // the system's threat hints (the threat evaluator's system threat), the phase AI's brawler tag, civilian
            sysThreatAmount = ship.system?.specAPI?.let { it.threatAmount } ?: 0f,
            sysThreatRange = ship.system?.specAPI?.let { it.getThreatRange(ship.mutableStats) } ?: 0f,
            sysThreatArc = ship.system?.specAPI?.let { it.threatArc } ?: 360f,
            sysThreatAngle = ship.system?.specAPI?.let { it.threatAngle } ?: 0f,
            phaseBrawler = ship.variant?.hullMods?.any { id ->
                runCatching { com.fs.starfarer.api.Global.getSettings().getHullModSpec(id)?.hasTag("phase_brawler") }.getOrNull() == true
            } == true,
            nonCombat = ship.isNonCombat(false),
            nonCombatOrders = ship.isNonCombat(true),
            retreating = ship.isRetreating,
            catRetreating = org.starficz.combataitweaks.frame.V3Ships.of(ship)?.retreatingNow == true,
            assignment = order?.name ?: "",
            assignmentTargetId = (tasks?.getAssignmentFor(ship)?.target as? com.fs.starfarer.api.combat.DeployedFleetMemberAPI)?.ship?.id,
            assignmentX = tasks?.getAssignmentFor(ship)?.target?.location?.x ?: Float.NaN,
            assignmentY = tasks?.getAssignmentFor(ship)?.target?.location?.y ?: Float.NaN,
            escortId = (ai?.aiFlags?.takeIf { it.hasFlag(AIFlags.ESCORT_OTHER_SHIP) }?.getCustom(AIFlags.ESCORT_OTHER_SHIP) as? ShipAPI)?.id,
            hullAtDeploy = ship.hullLevelAtDeployment,
            crSpent = run {
                // the admiral's CR retreat (BaseBattleStrategy.java:948-953, RC7): past peak time, losing CR, under half
                // its deployment CR and under the critical malfunction threshold
                val peak = ship.mutableStats.peakCRDuration.computeEffective(ship.hullSpec.noCRLossTime)
                val loss = ship.mutableStats.crLossPerSecondPercent.computeEffective(ship.hullSpec.getCRLossPerSecond(ship.mutableStats))
                peak < ship.timeDeployedForCRReduction && loss > 0f && ship.currentCR < 0.5f * ship.crAtDeployment &&
                    ship.currentCR < Global.getSettings().crPlugin.getCriticalMalfunctionThreshold(ship.mutableStats)
            },
            deployedFor = ship.timeDeployedForCRReduction,
            strength = getFleetManager(ship.owner)?.getDeployedFleetMember(ship)?.member?.memberStrength ?: -1f,
            fullAssault = tasks?.isFullAssault == true,
            enemyEscaping = getFleetManager(1 - ship.owner)?.let { f -> f.goal == com.fs.starfarer.api.fleet.FleetGoal.ESCAPE ||
                f.getTaskManager(false)?.isInFullRetreat == true } == true,
            forceEngage = !isSimulation && getFleetManager(ship.owner)?.isCanForceShipsToEngageWhenBattleClearlyLost == true,
            // command points left or the comm channel open (10 s after any CP spend: BaseBattleStrategy.java:480, 542),
            // and the battle lets the AI retreat at all: without BattleCreationContext.aiRetreatAllowed the admiral's
            // retreat delays never count down (BaseBattleStrategy.java:114-125, RC7), so no ship is ever sent back
            // (the tuning harness's battles: TuneBattle sets it false)
            canRetreat = context?.aiRetreatAllowed != false &&
                ((tasks?.commandPointsLeft ?: 0) > 0 || tasks?.isInFullRetreat == true || tasks?.commChannelOpen() == true),
            ownReserve = getFleetManager(ship.owner)?.reservesCopy?.sumOf { it.memberStrength.toDouble() }?.toFloat() ?: 0f,
            enemyReserve = getFleetManager(1 - ship.owner)?.reservesCopy?.sumOf { it.memberStrength.toDouble() }?.toFloat() ?: 0f,
            carrier = ship.variant?.isCarrier == true && ship.launchBaysCopy.size >= 0.66f * ship.numFighterBays,
            noAutoEscort = ship.hullSpec.hints.contains(com.fs.starfarer.api.combat.ShipHullSpecAPI.ShipTypeHints.NO_AUTO_ESCORT),
            bays = ship.captureBays(),
            pullBackFighters = if (ship.launchBaysCopy.isEmpty()) null else ship.isPullBackFighters,
            carrierTarget = ai?.aiFlags?.takeIf { it.hasFlag(AIFlags.CARRIER_FIGHTER_TARGET) }
                ?.let { (it.getCustom(AIFlags.CARRIER_FIGHTER_TARGET) as? ShipAPI)?.id },
            aitShipAi = if (aitOn) AitCapture.shipAiKind(ship) else "",
            aitHef = aitOn && AitCapture.isAitHef(ship),
            aitHullmods = if (aitOn) AitCapture.aitHullmods(ship) else emptyList(),
            burnAi = ship.system?.specAPI?.let { BurnAiCapture.of(ship, SystemAiType.of(it), ship.baseTimeMult()) },
            maneuver = ManeuverClockCapture.name(ship),
            maneuverElapsed = clock?.get(0) ?: -1f,
            maneuverDuration = clock?.get(1) ?: -1f,
            avoidingCollision = CollisionCapture.avoiding(ship),
            strafe = StrafeCapture.of(ship, ship.baseTimeMult()),
            aiRunning = ai != null && !(ship == playerShip && !isUIAutopilotOn),
            sinceLastDamage = ship.sinceLastDamageTaken,
            selectedGroup = ship.selectedGroupAPI?.let { g -> ship.weaponGroupsCopy.indexOf(g) } ?: -1,
            stats = ShipStatsCapture.of(ship, ship.baseTimeMult()),
            collision = CollisionCapture.of(ship, ship.baseTimeMult()),
        )
    }
    return out
}

/**
 * CombatTaskManager.isCommChannelOpen: public on the implementation, not in CombatTaskManagerAPI, so read by reflection
 * (ReflectionUtils caches the method; a failure reads as closed).
 */
private fun com.fs.starfarer.api.combat.CombatTaskManagerAPI.commChannelOpen(): Boolean =
    runCatching { org.starficz.combataitweaks.ReflectionUtils.invoke(this, "isCommChannelOpen") as? Boolean }.getOrNull() == true

/** Wing spec tags the fighter AI reads (FighterAI, AttackRunManeuver, maneuvers/M, EscortTargetManeuverV3; RC7), and ReserveWingStats'. */
private val FIGHTER_AI_TAGS = setOf("attack_at_an_angle", "keep_at_range", "leader_no_swarm", "wingmen_no_swarm",
    "rapid_reform", "match_leader_facing", "target_escort_target", "independent_of_carrier", "stay_in_front_of_ship",
    "rd_no_extra_craft")

/**
 * A carrier's bays with a wing, for the vanilla sim's bay and carrier models ([BayInfo]): the wing's role, size,
 * members flying (leader first), refit time (x fighterRefitTimeMult, B.java:161-162 RC7), the bay's rate, replacement
 * clock and fast replacements, and when each returning member lands.
 */
private fun ShipAPI.captureBays(): List<BayInfo> {
    val bays = launchBaysCopy
    if (bays.isEmpty()) return emptyList()
    val refitMult = mutableStats.fighterRefitTimeMult.modifiedValue
    val out = ArrayList<BayInfo>(bays.size)
    for (bay in bays) {
        val w = bay.wing ?: continue
        val leader = w.leader
        val members = w.wingMembers.filter { it.isAlive && !it.isHulk && it.isCapturedForPrediction() }
            .sortedBy { if (it === leader) 0 else 1 }.map { it.id }
        val returning = w.returning.mapNotNull { r ->
            val f = r.fighter ?: return@mapNotNull null
            if (!f.isAlive || f.isHulk) null
            else if (f.isLanding) 1.5f
            else MathUtils.getDistance(f.location, location) / max(50f, f.maxSpeed) + 3f
        }
        out += BayInfo(
            role = w.spec.role.name, size = w.spec.numFighters, members = members,
            refit = w.spec.refitTime * refitMult, rate = bay.currRate, nextIn = bay.timeUntilNextReplacement,
            fast = bay.fastReplacements, range = w.range, attackRunRange = w.spec.attackRunRange,
            returning = returning.toFloatArray(), wingId = w.wingId ?: "",
            formation = w.spec.formation?.name ?: "V", attackPositionOffset = w.spec.attackPositionOffset,
            tags = w.spec.tags.filter { it in FIGHTER_AI_TAGS },
        )
    }
    return out
}

/** The battle's objectives, ids by their order in the engine's list (stable for a battle). */
internal fun CombatEngineAPI.captureObjectives(): List<org.starficz.combataitweaks.sim.model.ObjectiveInfo> =
    (objectives ?: emptyList()).mapIndexed { i, o ->
        val c = ObjectiveCapture.of(o)
        org.starficz.combataitweaks.sim.model.ObjectiveInfo("obj$i", o.location.x, o.location.y, o.owner, o.type ?: "",
            progress = c?.progress ?: -1f, capTime = c?.capTime ?: -1f, capSide = c?.capSide ?: -1,
            capDir = c?.capDir ?: 0f, capRate = c?.capRate ?: -1f, checkIn = c?.checkIn ?: -1f)
    }
