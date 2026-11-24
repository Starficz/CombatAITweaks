package org.starficz.combataitweaks.sim.model

import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.systems.*

/** Simulation step in seconds. Frame i of a [Timeline] holds the state at (i + 1) * DT after the snapshot. */
const val DT = 0.05f

/** "Never within the horizon" for planned times (a retreat, a vent). */
const val NEVER = Float.MAX_VALUE

enum class HullClass(val strafeFactor: Float) {
    // strafe factors of the vanilla engine controller
    FIGHTER(0.75f), FRIGATE(1f), DESTROYER(0.75f), CRUISER(0.5f), CAPITAL(0.25f), OTHER(1f)
}

/**
 * A ship system as the movement model sees it: when it can next be used and how it moves the ship. Values come from
 * the system's AI hints ([ShipSystemSpecAPI.getAIHints2]) for enemies.
 */
class SystemInfo(
    /** Seconds until the system can be activated; 0 = now. Float.MAX_VALUE when it can't be used at all. */
    val readyIn: Float,
    /** Seconds the effect lasts once activated (charge up + active). */
    val activeTime: Float,
    /** Seconds from the end of the effect until it can be used again (charge down + cooldown). */
    val cooldown: Float,
    /** Distance the system can jump or dash (burn drive style), spread over [activeTime]. */
    val burstPotential: Float,
    /** Extra max speed while active. */
    val activeSpeedIncrease: Float,
    /** Seconds of the effect still to come when it is already on at the snapshot (charge up + active); 0 = off. */
    val activeLeft: Float = 0f,
    // The spec and live state, for the per-system model ([MobilityRun]); blank id (older traces): the hint model above.
    /** The system's spec id (maneuveringjets, burndrive, microburn, ...). */
    val id: String = "",
    /** Engine seconds of charge-up, active and charge-down of one use, and the cooldown after it. */
    val inTime: Float = 0f,
    val activeDur: Float = 0f,
    val outTime: Float = 0f,
    val cooldownDur: Float = 0f,
    /** A toggle (burn drive): its AI can end the active phase early. */
    val toggle: Boolean = false,
    /** Charges now and at most (Int.MAX_VALUE: none), charges regained per second, progress (0..1) to the next. */
    val charges: Int = Int.MAX_VALUE,
    val maxCharges: Int = Int.MAX_VALUE,
    val regen: Float = 0f,
    val regenProgress: Float = 0f,
    /** Live state at the snapshot: 0 idle, 1 in, 2 active, 3 out, 4 cooldown; and engine seconds left in it. */
    val state: Int = 0,
    val stateLeft: Float = 0f,
    /** Flux to activate (flat, already scaled to this ship) and per second while in/active. */
    val fluxPerUse: Float = 0f,
    val fluxPerSecond: Float = 0f,
    /** Vanilla's AI type of the system (its .system aiType: BURN_DRIVE, MANEUVERING_JETS, ...; "CUSTOM", "": unknown). */
    val aiType: String = "",
    /** The system's range for this ship (displacer jump distance...), 0: unknown. */
    val range: Float = 0f,
    /** Its learned effect on the engine stats ([flat, percent, mult] x max speed, accel, decel, turn accel, turn rate); null: unknown. */
    val engineMods: FloatArray? = null,
    // The system's own numbers (docs/vanilla-ai/system-sources.md). -1 / "" / false: unknown (older snapshots), the sim
    // then falls back to vanilla's values for the AI type.
    /** The spec's restrictions while its effect is on ([SysFlags] bits); -1 unknown. */
    val restrict: Int = -1,
    /** ShipSystemSpecAPI.getRandomRange (the teleporter AI's destination checks). */
    val randomRange: Float = -1f,
    /** ShipSystemSpecAPI.getWeaponTypes as [WeaponTypes] bits (reload and weapon-boost systems). */
    val weaponTypes: Int = -1,
    /** ShipSystemSpecAPI.getMinFractionToReload, isReloadBaseAmmoAmountOnly (fast missile racks, forge vats). */
    val minReload: Float = -1f,
    val reloadBaseOnly: Boolean = false,
    /** ShipSystemSpecAPI.getStatsScriptClassName ("" none or unknown). */
    val script: String = "",
    /** The hull spec's top speed (the burn AIs apply the stats script to fresh hull-spec stats for their dash speed). */
    val hullSpeed: Float = -1f,
    /**
     * The effect at full strength (effect level 1) on its own ship: hull, armor and shield damage taken, shield upkeep
     * and time mult factors; learned from a ship seen with it fully on, else the stats script's statics.
     */
    val hullTaken: Float = -1f,
    val armorTaken: Float = -1f,
    val shieldTaken: Float = -1f,
    val upkeepMult: Float = -1f,
    val timeMult: Float = -1f,
    /** Its full effect on others: the entropy amplifier's damage taken on its target, the targeting feed's fighter damage. */
    val targetMult: Float = -1f,
    /** The quantum disruptor's overload (base seconds: AcausalDisruptorStats.DISRUPTION_DUR). */
    val overload: Float = -1f,
    /**
     * The system's weapon (spec.getWeaponId: flares, canister flak): shots per use (burst size), its range, the
     * projectile's flight time and flameout, its behaviorSpec effectChance and effectRange (proximity fuse: range), the
     * damage per shot.
     */
    val wpnCount: Int = -1,
    val wpnRange: Float = -1f,
    val wpnFlight: Float = -1f,
    val wpnFlameout: Float = -1f,
    val wpnChance: Float = -1f,
    val wpnEffectRange: Float = -1f,
    val wpnDamage: Float = -1f,
    /**
     * The mine strike's mine: its fuse (MineStrikeStatsAIInfoProvider.getFuseTime), and from the first live mine the
     * ship laid: damage, explosion range, hitpoints, collision radius, lifetime.
     */
    val mineFuse: Float = -1f,
    val mineDamage: Float = -1f,
    val mineReach: Float = -1f,
    val mineHp: Float = -1f,
    val mineRadius: Float = -1f,
    val mineLive: Float = -1f,
    /**
     * Ship-relative mid-arc angles of the ship's SYSTEM weapon slots (flare launchers: vanilla's flare AI fires only at a
     * hostile missile within an arc of one of them, E.java:90-120); empty: none / unknown (older snapshots).
     */
    val slotAngles: FloatArray = FloatArray(0),
    /**
     * Ship-local positions of the same SYSTEM slots, forward and to port ([slotAngles]' order): e.g. the EMP emitter's
     * reach is measured from its slot (systems/D.java:182-230, about 35 su forward on an Omen); empty: unknown.
     */
    val slotForward: FloatArray = FloatArray(0),
    val slotSide: FloatArray = FloatArray(0),
) {
    /** Whether the spec has restriction [bit] ([SysFlags]); [fallback] for older snapshots. */
    fun flag(bit: Int, fallback: Boolean): Boolean = SysFlags.has(restrict, bit, fallback)

    /** The stats script's simple class name ("" unknown). */
    val scriptName: String get() = script.substringAfterLast('.')
}

/**
 * Bits of [SystemInfo.restrict] and [SystemThreat.restrict]: the system spec's restrictions while its effect is on
 * (ShipSystemSpecAPI is*Allowed, generatesHardFlux, isAlwaysAccelerate, isVulnerableChargeup / -down).
 */
object SysFlags {
    const val NO_SHIELD = 1
    const val NO_VENT = 2
    const val NO_FIRING = 4
    const val NO_TURN = 8
    const val NO_STRAFE = 16
    const val NO_ACCEL = 32
    const val ALWAYS_ACCEL = 64
    const val HARD_FLUX = 128
    const val VULN_IN = 256
    const val VULN_OUT = 512
    const val NO_DISSIPATION = 1024
    const val NO_HARD_DISSIPATION = 2048

    /** [bit] in [restrict]; [fallback] when it is unknown (-1). */
    fun has(restrict: Int, bit: Int, fallback: Boolean): Boolean = if (restrict < 0) fallback else (restrict and bit) != 0
}

/** Bits of [SystemInfo.weaponTypes] / [ShooterSystem.weaponTypes]: 1 shl WeaponClass.ordinal, [ANY] for a spec without a list. */
object WeaponTypes {
    const val ANY = 256

    /** Whether [types] holds [cls] ([fallback] when unknown: -1). */
    fun has(types: Int, cls: WeaponClass, fallback: Boolean): Boolean =
        if (types < 0) fallback else (types and ANY) != 0 || (types and (1 shl cls.ordinal)) != 0
}

/** Everything the movement model needs about one ship, captured once per batch. Immutable. */
class SimShip(
    val id: String,
    val owner: Int,
    val hullClass: HullClass,
    val collisionRadius: Float,

    val x: Float, val y: Float,
    val vx: Float, val vy: Float,
    val facing: Float,
    val angularVelocity: Float,

    /**
     * The engine stats (include the zero-flux boost while it is active), without engine damage (the sim cuts them by
     * its own engine state from the captured components) and the microburn's 3 s post-use boost since 2026-11-20;
     * before, the engine controller's effective values, engine damage included (counted twice) and 1 while the
     * engines were disabled.
     */
    val maxSpeed: Float,
    val acceleration: Float,
    val deceleration: Float,
    val turnAcceleration: Float,
    val maxTurnRate: Float,
    val timeMult: Float,
    /** Max speed without the zero-flux boost: what vanilla's threat evaluator calls cruise speed. */
    val cruiseSpeed: Float,

    /** Seconds until the ship can act again (venting or overloaded). It can still move meanwhile. */
    val silenceTime: Float,
    val hardFluxLevel: Float,
    /**
     * It has a phase slot (ShipAPI.getPhaseCloak() != null): what most of vanilla's AI checks read as a phase ship
     * (AttackAIModule.java:776, :1283-1289, N.java:105, OO0O.java:299, StrafeTargetManeuverV2.java:525, :828, RC7),
     * a damper in the slot (the Vanguard) included. Whether it cloaks: [VanillaInfo.phase]; the hull's own phase
     * flag: [reallyPhaseShip].
     */
    val isPhaseShip: Boolean,
    val system: SystemInfo?,

    /** Longest range of a weapon that can fire at ships (radii not included). */
    val weaponReach: Float,
    /** Range this ship tries to hold from a target, before radii (vanilla's weapon-group rule, see [Engagement]). */
    val engagementRange: Float,
    /** Facing relative to the bearing to its target that brings the most guns to bear, in degrees. */
    val bestFacingOffset: Float,
    /** Vanilla intent: the ship it is fighting and the centre-to-centre range it is holding, if any. */
    val maneuverTargetId: String?,
    val maneuverRange: Float?,

    /** Fighters only: their carrier, and how far from it the wing will engage. */
    val carrierId: String?,
    val wingRange: Float,

    /** Modules ride on their parent at a fixed offset. */
    val parentId: String?,
    val moduleOffsetDist: Float,
    val moduleOffsetAngle: Float,
    val moduleFacingOffset: Float,

    /** When its AI backs off under flux (VanillaSim's strafe reads its CR offset); null: never (fighters, modules, no AI). */
    val backOff: BackOffTraits? = null,
    /** Longest range of a non-missile weapon that can fire at ships: the reach a standoff keeps out of (plan §13.4). */
    val gunReach: Float = weaponReach,
    /** Hull left (0..1), and the radius of its death explosion (ShipAPI.getShipExplosionRadius; 0: unknown). */
    val hullLevel: Float = 1f,
    val explosionRadius: Float = 0f,
    /**
     * The zero-flux boost: its speed (-1: unknown, older snapshots: maxSpeed - cruiseSpeed when it was on, else none)
     * and the flux level at or below which it is on (ZeroFluxMinimumFluxLevel; 0 for most ships). [maxSpeed] and
     * [maxTurnRate] include it when it was on at the capture.
     */
    val zeroFluxBoost: Float = -1f,
    val zeroFluxLevel: Float = 0f,
    /**
     * The engine stats above are without the ship's own mobility system's effect (captured with it stripped); false
     * (older snapshots): taken as they were, a system on at the capture included, and [VanillaSim] divides it out.
     */
    val engineClean: Boolean = false,
    /** Where its main group really fires, centre to centre before the target's radius ([Engagement.fireRange]); -1: unknown. */
    val fireRange: Float = -1f,
    /** That group has a beam over 300 range (its reach is cut by 0.4 x the target's radius). */
    val fireBeam: Boolean = false,
    /** Hull points now (fighters: their hit points as targets); 0: unknown (older snapshots). */
    val hitpoints: Float = 0f,
    /**
     * Vanilla's attack module always panics with its missiles (AttackAIModule.java:805-806, RC7): the missile_reload
     * hullmod or the hull's ALWAYS_PANIC hint.
     */
    val missilePanic: Boolean = false,
    /** Combat readiness now (0..1); -1: unknown (older snapshots). */
    val cr: Float = -1f,
    /**
     * Its ship target (ShipAPI.getShipTarget: for vanilla's AI the attack module's last plan target, which autofire
     * prefers); null: none or unknown (older snapshots).
     */
    val shipTargetId: String? = null,
    /** Hidden from the other side by the fog of war at the capture (vanilla's attack module skips it). */
    val fogHidden: Boolean = false,
    /**
     * How far it reveals the fog for its side (the fog's updateVisibility, new/_c80.java:149-158, RC7: sightRadiusMod
     * on 3,000; a fighter reveals only while it leads its wing); 0: it reveals nothing (drones, modules); -1 unknown
     * (older snapshots: the captured visibility holds all horizon).
     */
    val sightRadius: Float = -1f,
    /**
     * Seconds it has left on the other side's seen-enemies list (CombatFleetManager.getSeenEnemies, a TimeoutTracker:
     * every frame a deployed enemy visible to the fog, or seen through a fighter, is topped up to 10 s (fighters,
     * frigates), 20 (destroyers), 30 (cruisers) or 120 (capitals); obf combat/CombatFleetManager.java:430-457, RC4).
     * 0: not on it (or older snapshots: unknown, read as not on it).
     */
    val seenLeft: Float = 0f,
    /** Its travel drive while on at the capture (deployment's fly-in: IN, ACTIVE or OUT); null: off, or older snapshots. */
    val travel: TravelDriveInfo? = null,
    /**
     * ShipAPI.isReallyPhaseShip: the hull spec is phase or has the PHASE hint (Ship.java:5477-5484, RC7), read by the
     * maneuvers' flux checks (StrafeTargetManeuverV2.java:524, O0oO.java:78, OoOO.java:104, RetreatManeuver.java:545,
     * EscortTargetManeuverV3.java:440). Not [isPhaseShip]: the Vanguard has a phase slot (its damper) but isn't.
     * Null: unknown (older snapshots; read [isPhaseShip]).
     */
    val reallyPhaseShip: Boolean? = null,
    /** ShipAPI.getMass (the collision module's "matters" test, CollisionAnalysisModule.java:153-165); 0: unknown (older snapshots). */
    val mass: Float = 0f,
    /**
     * The system in its phase slot when that isn't a phase cloak (the Vanguard's damper field: ship_data.csv shield
     * type PHASE, defense id damper), as [system] carries a ship system: vanilla runs that slot's AI from its spec's
     * aiType (BasicShipAI.java:118-119, RC7: DAMPER_FIELD's AI, not the cloak's). Null: none, a cloak, or older
     * snapshots.
     */
    val slotSystem: SystemInfo? = null,
    /**
     * Its reach and rate on battle objectives (entities/BattleObjective.java:117-127, RC7): it counts for an objective
     * within [objCapRange] + 200 (the dynamic ship_objective_cap_range_mod on base 500; the Electronic Warfare skill and
     * the like raise it) and its side caps at the best [objCapRate] among them (ship_objective_cap_rate_mult). -1:
     * unknown (older snapshots: 500 and 1).
     */
    val objCapRange: Float = -1f,
    val objCapRate: Float = -1f,
    /**
     * The nav buoys' (and Coordinated Maneuvers') top speed bonus in it now, percent: the max speed's percent mod
     * coord_maneuvers_bonus (CoordinatedManeuversScript.java:150), already inside [maxSpeed]; 0 none, -1 unknown (older
     * snapshots).
     */
    val navBonus: Float = -1f,
) {
    val isFighter get() = hullClass == HullClass.FIGHTER
    val isModule get() = parentId != null
    /** On the other side's seen-enemies list at the capture: visible to it then, or still on the list ([seenLeft]). */
    val seenAtCapture get() = !fogHidden || seenLeft > 0f
}

/**
 * A ship's travel drive (ShipAPI.getTravelDrive) on at the capture. TravelDriveStats (data/shipsystems/scripts) adds
 * +600 x effect level flat to max speed and acceleration while IN / ACTIVE; in OUT it drops the max speed bonus at once
 * but leaves the acceleration bonus as last applied, so a just-deployed ship sheds its fly-in speed fast. [SimShip]'s
 * engine stats leave the drive out ([SimShip.engineClean]); its share of each is here, as the stat's value with the
 * drive minus without (whatever the script: a mod's travel drive may use percent or mult).
 *
 * The drive is a toggle (traveldrive in ship_systems.csv: toggle, charge up 2, down 2, no active time) that the ship
 * itself runs on a timer, not the system's own clock: Ship.remainingDriveDur (obf combat/entities/Ship.java:241),
 * set at deployment by turnOnTravelDrive(dur) (Ship.java:1667-1675; CombatFleetManager.java:1114, :1129 give it the
 * fly-in distance's time + up to half again at random), counts down every frame the drive is on, IN included, and
 * when it runs out the ship toggles the drive off into OUT (Ship.java:1901-1939). It is also cut to 0 when the drive's
 * collision check (every 0.4-0.6 s) sees a ship or big asteroid ahead (:1905-1932), not modelled. So the ACTIVE time
 * here is from that timer ([driveLeft]); before 2026-11-23 (vv-capture4) it was the system's on time, 0 for a toggle.
 */
class TravelDriveInfo(
    /** 1 in, 2 active, 3 out (as [SystemInfo.state]). */
    val state: Int,
    /** ShipSystemAPI.getEffectLevel now (0..1). */
    val effectLevel: Float,
    /**
     * Seconds left in [state]: in, chargeUp x (1 - level); active, [driveLeft] (the timer that ends it); out,
     * chargeDown x level.
     */
    val stateLeft: Float,
    /** The spec's charge-up and charge-down seconds. */
    val inTime: Float,
    /**
     * ACTIVE seconds still to come at the capture: in IN, [driveLeft] less the IN left (at least 0); in ACTIVE,
     * [stateLeft]; in OUT, 0. Snapshots of vv-capture4 (no [driveLeft]): the spec's active seconds, 0.
     */
    val activeDur: Float,
    val outTime: Float,
    /** The drive's share of max speed, acceleration, deceleration, turn acceleration and turn rate now. */
    val speedAdd: Float,
    val accelAdd: Float,
    val decelAdd: Float,
    val turnAccelAdd: Float,
    val turnRateAdd: Float,
    /** Ship.remainingDriveDur raw (seconds of drive left, IN and ACTIVE; 0 in OUT); -1: unknown (vv-capture4 snapshots). */
    val driveLeft: Float = -1f,
)

/** Positions and facings over the prediction horizon. Frame i is (i + 1) * DT after the snapshot. */
class Timeline(val steps: Int) {
    val x = FloatArray(steps)
    val y = FloatArray(steps)
    val facing = FloatArray(steps)
}

class SimParams(
    /** Frames to simulate. */
    val steps: Int,
)

/**
 * A hulk on the field at the capture (ShipAPI.isHulk, not a fighter): where it is, its drift and collision radius,
 * and its hull size ordinal (HullSize: FRIGATE 2 .. CAPITAL 5). Vanilla's line-of-fire hulk checks (OO0O.java:527-600),
 * the threat evaluator's blocked entries (_c57.java:580) and the burn drives' hulk cones read them.
 */
class Obstacle(
    val x: Float,
    val y: Float,
    val vx: Float = 0f,
    val vy: Float = 0f,
    val radius: Float,
    val ord: Int = 2,
)
