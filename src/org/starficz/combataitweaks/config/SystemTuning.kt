package org.starficz.combataitweaks.config

import org.starficz.combataitweaks.config.Tuning.Group
import org.starficz.combataitweaks.config.Tuning.knob

/**
 * Behaviour values for CAT's directional ship-system control (`Group.SYSTEMS`), kept in a separate initializer so
 * [Tuning]'s `<clinit>` stays well under HotSpot's huge-method limit while still registering every knob in [Tuning.knobs].
 */
object SystemTuning {
    /**
     * A/B switch: 0 leaves directional mobility ship systems (`MANEUVERING_JETS`, `BURN_DRIVE`, `BURN_DRIVE_TOGGLE`,
     * `PHASE_DISPLACER`) to vanilla's system AIs; 1 uses reactive [org.starficz.combataitweaks.plan.CatMobility];
     * 2 (default) uses active search sims in `Search.verify` commanding `t = 0` actions via `Orders.sysOrder`.
     */
    val catMobility by knob("catMobility", 2f, 0f, 2f, Group.SYSTEMS)

    /** Max packed counterfactual mobility-system verification sims per snapshot when `catMobility >= 2`. */
    val sysSearchSims by knob("sysSearchSims", 3f, 0f, 6f, Group.SYSTEMS)

    /**
     * A/B switch: when non-zero and `catMobility >= 2`, CAT ships advancing at `t = 0` use reactive [CatMobility]
     * escape burns/hops/jets in `VanillaSim` once they enter a future retreat (`t >= retreatAt >= Tuning.retreatNow`).
     */
    val sysFutureRetreat by knob("sysFutureRetreat", 1f, 0f, 1f, Group.SYSTEMS)

    /** Multiplier on `netMargin(scale)` required to spend a charge/cooldown/flux-costly system offensively. */
    val sysSpendMarginMult by knob("sysSpendMarginMult", 1f, 0f, 3f, Group.SYSTEMS)

    /** Minimum end-of-horizon closing distance gain (su) to approve out-of-contact transit activation. */
    val sysTransitGain by knob("sysTransitGain", 150f, 0f, 600f, Group.SYSTEMS)

    /** Maximum seconds a carried `TURN_AND_BURN` intent remains armed across snapshots before expiring. */
    val sysTurnBurnMaxWait by knob("sysTurnBurnMaxWait", 2.5f, 0.5f, 5f, Group.SYSTEMS)

    /** Non-zero also tests `TURN_AND_BURN` candidates while advancing (default 0: retreat or in-trouble only). */
    val sysAdvanceTurnBurn by knob("sysAdvanceTurnBurn", 0f, 0f, 1f, Group.SYSTEMS)

    /** Keeps `USE_SYSTEM` blocked on stale orders up to `maxOrderAge * sysStaleBlockMult` when `catMobility >= 2`. */
    val sysStaleBlockMult by knob("sysStaleBlockMult", 3f, 1f, 10f, Group.SYSTEMS)

    /** Extra collision clearance (su) added to `selfR + otherR` in dash corridor and displacer destination checks. */
    val mobPad by knob("mobPad", 45f, 0f, 200f, Group.SYSTEMS)

    /** Lookahead window (s) for the `threatened` check in burn-drive and displacer decisions. */
    val mobThreatWindow by knob("mobThreatWindow", 1f, 0.2f, 3f, Group.SYSTEMS)

    /** Max flux fraction (including `fluxPerUse`) to fire flux-costly Maneuvering/Plasma Jets. */
    val mobJetsMaxFlux by knob("mobJetsMaxFlux", 0.75f, 0.2f, 1f, Group.SYSTEMS)

    /** Target distance beyond hold `range` (su) that triggers closing Maneuvering/Plasma Jets. */
    val mobJetsClosePad by knob("mobJetsClosePad", 100f, 0f, 500f, Group.SYSTEMS)

    /** Desired-minus-current velocity magnitude over `curMaxSpeed` that triggers flux-costly jets. */
    val mobJetsDvFrac by knob("mobJetsDvFrac", 0.45f, 0.1f, 1.5f, Group.SYSTEMS)

    /** Off-target facing angle or velocity-heading delta (deg) triggering flux-costly jets. */
    val mobJetsTurnDeg by knob("mobJetsTurnDeg", 50f, 10f, 180f, Group.SYSTEMS)

    /** Max flux fraction (including `fluxPerUse`) to activate Burn Drive / Microburn / Displacer. */
    val mobBurnMaxFlux by knob("mobBurnMaxFlux", 0.80f, 0.2f, 1f, Group.SYSTEMS)

    /** Max angle (deg) between ship facing and desired velocity to fire Microburn while advancing. */
    val mobMicroAlignDeg by knob("mobMicroAlignDeg", 30f, 5f, 90f, Group.SYSTEMS)

    /** Max angle (deg) between ship facing and desired velocity to fire Microburn while retreating. */
    val mobMicroRetreatAlignDeg by knob("mobMicroRetreatAlignDeg", 35f, 5f, 90f, Group.SYSTEMS)

    /** Minimum post-burst / post-hop distance to target as a fraction of hold `range` (prevents melee overshoot). */
    val mobMicroMinRangeFrac by knob("mobMicroMinRangeFrac", 0.55f, 0.1f, 1f, Group.SYSTEMS)

    /** Allowed increase in normalized non-target enemy crossfire danger when dashing/hopping on advance. */
    val mobMicroCrossfireSlack by knob("mobMicroCrossfireSlack", 0.25f, 0f, 2f, Group.SYSTEMS)

    /** Max angle (deg) between ship facing and desired velocity to start a no-turn Burn Drive. */
    val mobBurnAlignDeg by knob("mobBurnAlignDeg", 20f, 5f, 60f, Group.SYSTEMS)

    /** Max angle (deg) between ship facing and desired velocity to start a turning Burn Drive (`combat_burn`). */
    val mobCombatBurnAlignDeg by knob("mobCombatBurnAlignDeg", 30f, 5f, 90f, Group.SYSTEMS)

    /** Angle divergence (deg) from desired velocity that triggers immediate Burn Drive toggle-off (+15 when `turnAllowed`). */
    val mobBurnStopDeg by knob("mobBurnStopDeg", 45f, 15f, 120f, Group.SYSTEMS)

    /** Minimum distance beyond hold `range` (su) before starting a long-range Burn Drive advance. */
    val mobBurnMinGap by knob("mobBurnMinGap", 400f, 100f, 1500f, Group.SYSTEMS)

    /** Flux threshold above which a shielded `noShield` ship will still Burn Drive away while threatened. */
    val mobBurnRetreatShieldFlux by knob("mobBurnRetreatShieldFlux", 0.85f, 0.3f, 1f, Group.SYSTEMS)

    /** Max angle (deg) between movement direction and desired velocity for advance Phase Skimmer / Displacer hops. */
    val mobDispAlignDeg by knob("mobDispAlignDeg", 25f, 5f, 60f, Group.SYSTEMS)

    /** Max angle (deg) between movement direction and desired velocity for retreat Phase Skimmer / Displacer hops. */
    val mobDispRetreatAlignDeg by knob("mobDispRetreatAlignDeg", 35f, 5f, 90f, Group.SYSTEMS)

    /** Max flux fraction for offensive Phase Skimmer / Displacer advance hops. */
    val mobDispAdvanceMaxFlux by knob("mobDispAdvanceMaxFlux", 0.50f, 0.1f, 1f, Group.SYSTEMS)

    /** Flux threshold for emergency defensive Phase Skimmer / Displacer dodge while threatened. */
    val mobDispEmergencyFlux by knob("mobDispEmergencyFlux", 0.80f, 0.3f, 1f, Group.SYSTEMS)

    /** Distance ahead of an ally's nose (su, within 15 deg) where Phase Skimmer / Displacer destinations are vetoed. */
    val mobDispAllyLineRange by knob("mobDispAllyLineRange", 500f, 0f, 1500f, Group.SYSTEMS)

    /** Ensures `SystemTuning`'s knobs are registered in [Tuning] when [Tuning] initializes first. */
    internal fun ensureRegistered() {}
}
