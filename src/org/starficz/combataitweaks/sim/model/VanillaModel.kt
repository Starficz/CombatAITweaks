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
    /** Its phase cloak, or null (shields.md §4: vanilla's phase AI runs it for both sides). */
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
    /** Its assignment (CombatAssignmentType name, "" none) and that assignment's target ship (null: none / a location). */
    val assignment: String = "",
    val assignmentTargetId: String? = null,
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
    /** Seen by the enemy side's fog of war at the capture. */
    val visibleToEnemy: Boolean = true,
    /** A carrier for the AI (isCarrier, no NO_AUTO_ESCORT, bays >= 0.66 x its fighter bays); NO_AUTO_ESCORT itself. */
    val carrier: Boolean = false,
    val noAutoEscort: Boolean = false,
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
