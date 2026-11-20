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
    /** Its fighter bays with a wing, in launch-bay order (carriers; empty: none, or older snapshots). */
    val bays: List<BayInfo> = emptyList(),
    /** Its fighters regroup around it (ShipAPI.isPullBackFighters); null: no bays, or older snapshots. */
    val pullBackFighters: Boolean? = null,
    /** Its carrier module's fighter target (AIFlags.CARRIER_FIGHTER_TARGET); null: none, or older snapshots. */
    val carrierTarget: String? = null,
    /** Its fleet assignment (CombatAssignmentType name) and that assignment's ship, if any; null: none or unknown. */
    val assignment: String? = null,
    val assignmentTarget: String? = null,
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
)

/** The attack module's range set (decisions.md §3.4), from [VanillaInfo.weapons]. */
class VanillaRanges(info: VanillaInfo, collisionRadius: Float) {
    /** min(primary, gun): CAT's engagement range ([Engagement.baseRange]). */
    val base = Engagement.baseRange(info.weapons, collisionRadius)
    /** Shortest range of a usable non-PD weapon, missiles included, at most [base]. */
    val minWeapon: Float
    /** Longest non-missile weapon range. */
    val maxGun: Float
    /** Shortest range of a weapon that can point forward, at most 0.9 [maxGun] and [base]. */
    val shortestForward: Float
    /** Has a usable non-missile, non-PD weapon. */
    val hasGuns: Boolean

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
