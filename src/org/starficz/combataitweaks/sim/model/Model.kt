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
)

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

    /** Engine controller's effective values (include the zero-flux boost while it is active). */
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
) {
    val isFighter get() = hullClass == HullClass.FIGHTER
    val isModule get() = parentId != null
}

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
