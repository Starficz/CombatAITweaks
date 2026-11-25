package org.starficz.combataitweaks.sim.model

import org.starficz.combataitweaks.sim.*

// Pure: no game API.

/**
 * What the vanilla-mimic sim ([VanillaSim]) needs about one ship beyond [SimShip] and its defences, captured with
 * snapshots (docs/vanilla-sim-plan.md). Every rule that reads it is a translation of obfuscated code (game
 * 0.98.5a-RC4), specified in docs/vanilla-ai/.
 */
class VanillaInfo(
    /** The officer's personality, raw: reckless, aggressive, steady, cautious or timid (decisions.md §4.6). */
    val personality: String,
    /** Full assault, an intercept order, a strike order (non-carriers) or reckless: `recklessMode` (decisions.md). */
    val recklessMode: Boolean,
    /** Its weapons as the attack module ranks them (for the range set, [VanillaRanges]). */
    val weapons: List<WeaponInfo>,
    /** Its threat range as others' threat evaluators see it: max weapon range + projectile fade, at least 300. */
    val threatRange: Float,
    /** Projectile speed for its lead point (movement.md §3.4); large for beams. */
    val projectileSpeed: Float,
    /** Automated ships don't back off on flux (`backingOffWhileNotVentingAllowed` false). */
    val automated: Boolean,
    /** Live AI flags at the capture (ShipwideAIFlags names), e.g. DO_NOT_BACK_OFF, BACK_OFF, SAFE_VENT. */
    val flags: List<String>,
    /**
     * Seconds each of [flags] stays set, in the same order (ShipwideAIFlags' FlagData: its duration override, else
     * FLAG_DURATION 0.5 s, minus the time since it was last set; [org.starficz.combataitweaks.capture.FlagClockCapture]);
     * -1 unknown. Empty: older snapshots, no flags, or the capture is off (then 0.5 s from the capture is the guess).
     */
    val flagLeft: FloatArray = FloatArray(0),
    /**
     * Its phase cloak, or null (shields.md §4: vanilla's phase AI runs it for both sides). Only a cloak: a phase slot
     * with another system (the Vanguard's damper) is [SimShip.slotSystem]; snapshots before 2026-11-23 carry one for
     * it too (the cloak AI ran on Vanguards).
     */
    val phase: PhaseInfo? = null,
    /**
     * Its system's AI threat hints (threatAmount, threatRange for its stats, threatArc, threatAngle): the threat
     * evaluator's system threat (_c57.java:584-598); amount -1: unknown (older snapshots).
     */
    val sysThreatAmount: Float = -1f,
    val sysThreatRange: Float = 0f,
    val sysThreatArc: Float = 360f,
    val sysThreatAngle: Float = 0f,
    /** A hullmod tagged phase_brawler (the phase AI's brawler rules, null.java:56-64). */
    val phaseBrawler: Boolean = false,
    /** Ship.isNonCombat(false) and isNonCombat(true) (with its personality and orders, Ship.java:6047-6110). */
    val nonCombat: Boolean = false,
    val nonCombatOrders: Boolean = false,
    /** Retreating at the capture (ShipAPI.isRetreating: a retreat order, RetreatManeuver). */
    val retreating: Boolean = false,
    /** A CAT ship whose frame AI was steering a retreat at the capture (the planner's retreat resume margin). */
    val catRetreating: Boolean = false,
    /** Its assignment (CombatAssignmentType name, "" none) and that assignment's target ship (null: none / a location). */
    val assignment: String = "",
    val assignmentTargetId: String? = null,
    /** Its assignment target's location (AssignmentTargetAPI.getLocation: an objective, a waypoint, a ship); NaN none. */
    val assignmentX: Float = Float.NaN,
    val assignmentY: Float = Float.NaN,
    /** The ship it escorts at the capture (ESCORT_OTHER_SHIP's ship), null none. */
    val escortId: String? = null,
    /** Hull level at deployment; the admiral's CR retreat test at the capture (BaseBattleStrategy.java:948-953, RC7). */
    val hullAtDeploy: Float = 1f,
    val crSpent: Boolean = false,
    /** Seconds deployed (ShipAPI.getTimeDeployedForCRReduction). */
    val deployedFor: Float = 0f,
    /** Its fleet member's strength (FleetMemberAPI.getMemberStrength; -1 unknown): the threat evaluator, the admiral. */
    val strength: Float = -1f,
    /**
     * Its side: full assault; the enemy fleet's goal is ESCAPE (or in full retreat); "force ships to engage when the
     * battle is clearly lost" (not a simulation); retreat orders possible (command points left or the comm channel
     * open, AI retreat allowed); both sides' reserve strengths.
     */
    val fullAssault: Boolean = false,
    val enemyEscaping: Boolean = false,
    val forceEngage: Boolean = false,
    val canRetreat: Boolean = true,
    val ownReserve: Float = 0f,
    val enemyReserve: Float = 0f,
    /** Seen by the enemy side's fog of war at the capture. No sim reader: no longer captured (true), kept so older snapshots decode. */
    val visibleToEnemy: Boolean = true,
    /** A carrier for the AI (isCarrier, no NO_AUTO_ESCORT, bays >= 0.66 x its fighter bays); NO_AUTO_ESCORT itself. */
    val carrier: Boolean = false,
    val noAutoEscort: Boolean = false,
    /** Its fighter bays with a wing, in launch-bay order (carriers; empty: none, or older snapshots). */
    val bays: List<BayInfo> = emptyList(),
    /** Its fighters regroup around it (ShipAPI.isPullBackFighters); null: no bays, or older snapshots. */
    val pullBackFighters: Boolean? = null,
    /** Its carrier module's fighter target (AIFlags.CARRIER_FIGHTER_TARGET); null: none, or older snapshots. */
    val carrierTarget: String? = null,
    /** AI Tweaks ship AI on this ship: "ext" (ExtendedShipAI), "custom" (CustomShipAI), or "" (vanilla / CAT). */
    val aitShipAi: String = "",
    /** Ship system AI script is AI Tweaks' HighEnergyFocus. */
    val aitHef: Boolean = false,
    /** Installed `aitweaks_*` hullmods on this ship. */
    val aitHullmods: List<String> = emptyList(),
    /** Vanilla's burn drive AI's own state, for a BURN_DRIVE_TOGGLE system ([BurnAiState]); null: none, unreadable, or older snapshots. */
    val burnAi: BurnAiState? = null,
    /** Its AI's current maneuver's class (BasicShipAI.getCurrentManeuver, simple name, obfuscated for some); "" none or older snapshots. */
    val maneuver: String = "",
    /**
     * Its current maneuver's time run so far and its time limit, engine seconds (BasicShipAI.setManeuver's duration +-0.5
     * s, at least 0.5; the queue entry's clock, maneuvers/I.java:91-108, RC7; [org.starficz.combataitweaks.capture.ManeuverClockCapture]):
     * the AI picks a new maneuver once the time run passes the limit. -1: none, older snapshots, or the capture is off.
     */
    val maneuverElapsed: Float = -1f,
    val maneuverDuration: Float = -1f,
    /**
     * BasicShipAI's avoidingCollision at the capture (BasicShipAI.java:359-366, RC7): the flocking AI is steering clear
     * of a collision, so the maneuver doesn't steer this frame (:364); false also for older snapshots. No sim reader: no
     * longer captured (trace `avc` only).
     */
    val avoidingCollision: Boolean = false,
    /** Vanilla's strafe maneuver's hidden state while it runs one ([StrafeState]); null: another maneuver, unreadable, or older snapshots. */
    val strafe: StrafeState? = null,
    /**
     * Its ship AI runs this frame: it has one, and it isn't the player's ship with the autopilot off (the player flagship
     * in the tuning harness sits AI-less: decision log 2026-11-24, no BasicShipAI.advance for it). true for older snapshots.
     */
    val aiRunning: Boolean = true,
    /**
     * Seconds since it last took damage (ShipAPI.getSinceLastDamageTaken; the shield AIs' "damaged in the last 0.5 s"
     * signal, J.java:91, Q.java:85, and the vent module's, RC7). -1: older snapshots.
     */
    val sinceLastDamage: Float = -1f,
    /** Its selected weapon group's index in ship.weaponGroupsCopy (the attack AI's group-ready vote reads it, AttackAIModule.java:437-553, RC7). -1: none or older snapshots. */
    val selectedGroup: Int = -1,
)

/**
 * Vanilla's strafe maneuver (obf combat/ai/movement/maneuvers/StrafeTargetManeuverV2.java, RC7) between frames: no API
 * reads it. Times are engine seconds (its clocks run on the ship's time, divided by its base time mult as the attack
 * plan's).
 */
class StrafeState(
    /** Its target (`Öo0000`, re-picked by the slow update, :380-400); null: none. */
    val targetId: String?,
    /**
     * The side it orbits / escapes to (`ÔÓ0000`): from OO0O at construction and each slow update (:101, :383, :390),
     * else +-1 by the ship counts to either side (:451-461), 0 none.
     */
    val side: Float,
    /** The escape heading (`ØÒ0000`, :416, read at :1262 and :1388); NaN: none (Float.MAX_VALUE in vanilla). */
    val escapeHeading: Float,
    /** The turn direction override (`while.Object`, :1203-1205, :1231-1233); 0 none. No sim reader: not captured (trace `td` only). */
    val turnDir: Float = 0f,
    /** The re-pick's flag (`while.super`, from the pick at :385-388): the :1200 and :1220 branches need it false, :1259 runs when true. */
    val pickFlag: Boolean,
    /** Ships behind it within max(1500, distance + 500) (`class.Object`, :408-414): :1261-1262 escapes along [escapeHeading]. */
    val blockedBehind: Boolean,
    /** A shieldless, cloakless ship's coin (`ÔÔ0000 = random > 0.75`, :369): its turn-to-armor needs it (:525-526). */
    val armorCoin: Boolean,
    /** Turn its undamaged armor toward the threat (`ØÓ0000`, :499-545): flux / overload / hull checks; :1220 needs it false. No sim reader: not captured (trace `ta` only). */
    val turnToArmor: Boolean = false,
    /** Its shield covers the threats' spread (`õÔ0000`, :578-660); false: it can't face them all (:1200, :1220 need it true). */
    val shieldCovers: Boolean,
    /** The slow update's tracker (`interface.super`, 0.5-1 s, :380-381): seconds left and the current interval; -1 unknown (the interval: not captured, trace `si` only). */
    val slowLeft: Float = -1f,
    val slowInterval: Float = -1f,
    /** The orbit update's tracker (`new.new`, 1-2 units at 5x, :375-377: 0.2-0.4 s), in seconds; -1 unknown (the interval: not captured, trace `oi` only). */
    val orbitLeft: Float = -1f,
    val orbitInterval: Float = -1f,
)

/**
 * Vanilla's burn drive AI (obf combat/ai/system/A.java, RC7; the BURN_DRIVE_TOGGLE aiType: burndrive, combat_burn)
 * between frames: no API reads it.
 * Times are engine seconds (the AI's clocks run on the ship's time, divided by its base time mult as the attack plan's).
 */
class BurnAiState(
    /**
     * Seconds since the burn started (A.java:636 `ô00000 += amount` while the system is active; 0 when not). The
     * active checks run only past 3 s (:638), and a burn with no target ends past 10 s (:659).
     */
    val sinceOn: Float,
    /**
     * The angle (0..180) between its facing and the bearing to its maneuver target, taken at its last idle check
     * before the burn (A.java:391-393 `private`): a burn that can't turn ends once the target's bearing has moved
     * over 45 deg from it (:640-645).
     */
    val angleAtOn: Float,
    /**
     * The path ahead was not clear at that last idle check (A.java:341-342 `ÒO0000 = !clear`): a burn started clear
     * ends as soon as its path ahead isn't (:689-692); one started blocked doesn't.
     */
    val blockedAtOn: Boolean,
    /** Seconds its turn rate has stayed under max(5, turn accel / 2) (A.java:106-112 `Ö00000`): over 3 s and near top speed is a straight-line burn (:321). */
    val steady: Float,
    /**
     * The forced-check clock (A.java:115-122 `ÓO0000`, from 1): past 1 s and steady, the next frame checks at once.
     * No sim reader: no longer captured (-1), kept so older snapshots decode.
     */
    val checkClock: Float = -1f,
    /** The burn's top speed as its AI reckons it (A.java:73-78: the stats script at full effect on fresh hull stats). */
    val dashSpeed: Float,
)

/**
 * One of a carrier's fighter bays and its wing as captured (FighterLaunchBayAPI / FighterWingAPI; the game's wing
 * M.java and bay B.java, RC7): what the vanilla sim's bay and carrier models start from (sim/vanilla/Fighters.kt).
 */
class BayInfo(
    /** The wing's role (WingRole name): FIGHTER, BOMBER, INTERCEPTOR, ASSAULT or SUPPORT. */
    val role: String,
    /** Fighters in a full wing (FighterWingSpecAPI.getNumFighters). */
    val size: Int,
    /** Its members flying now (not returning or landing), the leader first. */
    val members: List<String>,
    /** Seconds to build one at rate 1: the wing's refit time x the carrier's fighterRefitTimeMult (B.java:161-162). */
    val refit: Float,
    /** The bay's replacement rate (B.getCurrRate; the carrier's shared rate is their mean, at least 0.3). */
    val rate: Float,
    /** Interval units left on the replacement under way (B.getTimeUntilNextReplacement; -1: none). */
    val nextIn: Float,
    /** Fast replacements banked (B.getFastReplacements: +1 per fighter that landed, B.java:499-503). */
    val fast: Int,
    /** The wing's engagement range from its carrier (FighterWingAPI.getRange) and its attack-run range. */
    val range: Float,
    val attackRunRange: Float,
    /** Seconds until each returning member lands (its distance / top speed + the 3 s landing; 1.5: landing now). */
    val returning: FloatArray = FloatArray(0),
    /** The wing's spec id (a template for a bay with no member flying: another carrier's wing of the same kind). */
    val wingId: String = "",
    /** Its formation (FormationType name: V, CLAW, BOX, DIAMOND) and attack position offset (FighterWingSpecAPI). */
    val formation: String = "V",
    val attackPositionOffset: Float = 0f,
    /** The wing spec's tags the fighter AI reads (attack_at_an_angle, keep_at_range, leader_no_swarm, ...). */
    val tags: List<String> = emptyList(),
)

/** A ship's phase cloak as captured: what it costs, its cooldown, and whether the ship is phased now. */
class PhaseInfo(
    val fluxPerSecond: Float,
    val fluxPerUse: Float,
    val cooldown: Float,
    val cooldownLeft: Float,
    val phasedNow: Boolean,
    /**
     * The ship's time mult without the cloak, and while fully phased (PhaseCloakStats: x getMaxTimeMult, 3 base);
     * -1: unknown (older snapshots: the captured time mult is divided by 3 when it was taken phased). The ship's,
     * its shooter's and its defence's captured timeMult include the cloak's dilation when taken phased.
     */
    val baseTimeMult: Float = -1f,
    val phasedTimeMult: Float = -1f,
    /**
     * PhaseCloakStats' speed cut: the top speed x [minSpeedMult] (MIN_SPEED_MULT) at hard flux [minSpeedFlux] (the
     * dynamic PHASE_CLOAK_FLUX_LEVEL_FOR_MIN_SPEED_MOD on BASE_FLUX_LEVEL_FOR_MIN_SPEED); 1 when FLUX_LEVEL_AFFECTS_SPEED
     * is off. -1 unknown (older snapshots: 0.33 at 0.5).
     */
    val minSpeedMult: Float = -1f,
    val minSpeedFlux: Float = -1f,
    /**
     * The cloak's spec (ship_systems.csv): its flux (per use and per second) is hard flux, and hard flux doesn't
     * dissipate while phased. Vanilla's phasecloak has both (older snapshots: both). The sim used to add it as soft
     * flux and dissipate it, so phased ships held no hard flux, never got [minSpeedMult]'s cut and flew at 3x full
     * speed (phase hulls 1.24-1.36x real speed).
     */
    val hardFlux: Boolean = true,
    val noHardDissipation: Boolean = true,
)

/** The attack module's range set (decisions.md §3.4), from [VanillaInfo.weapons]. */
class VanillaRanges(info: VanillaInfo, collisionRadius: Float) {
    /** min(primary, gun): CAT's engagement range ([Engagement.baseRange]). */
    val base = Engagement.baseRange(info.weapons, collisionRadius)
    /** The optimal non-missile range (getOptimalNonMissileRange): the pursuit's hold reads it. */
    val gun = Engagement.gunRange(info.weapons, collisionRadius)
    /** Shortest range of a usable non-PD weapon, missiles included, at most [base]. */
    val minWeapon: Float
    /** Longest non-missile weapon range. */
    val maxGun: Float
    /** Shortest range of a weapon that can point forward, at most 0.9 [maxGun] and [base]. */
    val shortestForward: Float
    /** Has a usable non-missile, non-PD weapon. */
    val hasGuns: Boolean
    /** Shortest usable missile range ([gun] without missiles): the attack module's missileRange (decisions.md §3.4). */
    val missile: Float = info.weapons.filter { it.usable && !it.pdOnly && it.kind == WeaponKind.MISSILE }
        .minOfOrNull { it.range } ?: Engagement.gunRange(info.weapons, collisionRadius)
    /** Longest range of anything (getMaxFiringRange). */
    val maxRange: Float = info.weapons.filter { it.usable }.maxOfOrNull { it.range } ?: 0f

    init {
        var minW = Float.MAX_VALUE; var maxG = 0f; var fwd = Float.MAX_VALUE; var guns = false
        for (w in info.weapons) {
            if (!w.usable) continue
            if (!w.pd && !w.pdOnly) minW = minOf(minW, w.range)
            if (w.kind != WeaponKind.MISSILE) {
                maxG = maxOf(maxG, w.range)
                if (!w.pd && !w.pdOnly) guns = true
            }
            val forward = kotlin.math.abs(shortestRotation(w.slotAngle, 0f)) <= w.arc / 2f
            if (forward && !w.pdOnly) fwd = minOf(fwd, w.range)
        }
        maxGun = if (maxG > 0f) maxG else base
        minWeapon = if (minW < Float.MAX_VALUE) minOf(minW, base) else base
        shortestForward = if (fwd < Float.MAX_VALUE) minOf(fwd, 0.9f * maxGun, base) else base
        hasGuns = guns
    }
}
