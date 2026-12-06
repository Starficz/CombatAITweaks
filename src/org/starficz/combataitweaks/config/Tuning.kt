package org.starficz.combataitweaks.config

import kotlin.reflect.KProperty
import org.starficz.combataitweaks.sim.model.*

/**
 * Every CAT behaviour value, in one place (docs/v3.5-refactor-plan.md 4.4b; the user: "all the hardcoded values for
 * the fleet in one place, so we can tune them later, either exposing it to the player or just tuning ourselves").
 *
 * Each value is one [Knob]: a key, its default (what CAT ships with), a sane range, a group, and whether it may be
 * shown to players ([Knob.exposed]; the refit dialog will list those). Code reads them here each time
 * (`Tuning.maxSims`), never a copy, so a change takes effect from the next decision.
 *
 * Set at launch with `-Dcat.tune.<key>=<value>` (the harness's CAT_TUNE_SET), or while the game runs with [set] /
 * [apply] (the tuning server between rounds; a snapshot replays under its own [describe] string). Keys from before
 * v3.5 still work ([LEGACY]).
 *
 * Values are plain fields, not volatile: they are written on the game thread (launch, between rounds) and read by the
 * planner thread after a snapshot handoff and by its workers after an executor submit, both of which order the
 * write before the read; volatile reads can't be hoisted out of the steering's inner loops and cost 3.5 % of the
 * replay's CPU per snapshot (2026-11-19, three seeds, 2.4-5.2 %).
 *
 * Not here: game-fidelity numbers, vanilla's own AI and game rules the sim reproduces (they stay next to the code that
 * ports them, with their source), and structural constants (array sizes, cadences, keys).
 */
object Tuning {
    enum class Group(val title: String) {
        PLAN("The planner's search"),
        JUDGE("Judging a sim"),
        VALUE("Net value: what a plan is worth"),
        CALIBRATION("Calibration (fitted to data, not taste)"),
        TARGET("Target rules"),
        STEER("Steering (sim and frame AI)"),
        RETREAT("Retreating"),
        SHIELD("Shields and the bleed branches"),
        VENT("Venting"),
        FRAME("The frame AI"),
        SYSTEMS("Ship systems"),
        V4("v4's tactical layer (plan2; docs/v4-design.md §6)"),
        DIRECT("The executor (docs/oracle-design.md §4, draft 3)"),
    }

    /** One CAT behaviour value. [exposed]: safe to show players (the refit dialog, later). */
    class Knob internal constructor(
        val key: String, val default: Float, val min: Float, val max: Float, val group: Group, val exposed: Boolean,
    ) {
        var value: Float = default
            internal set
        operator fun getValue(thisRef: Any?, property: KProperty<*>): Float = value
    }

    private val byKey = LinkedHashMap<String, Knob>()

    internal fun knob(key: String, default: Float, min: Float, max: Float, group: Group, exposed: Boolean = false) =
        Knob(key, default, min, max, group, exposed).also {
            byKey[key] = it
            it.value = System.getProperty("cat.tune.$key")?.toFloatOrNull() ?: default
        }

    /** Every knob, in declaration order (by group). */
    val knobs: Collection<Knob> get() = byKey.values

    /** Every setting's key. */
    val names: Set<String> get() = byKey.keys

    // ---------------------------------------------------------------- The planner's search

    /** Prediction horizon H, seconds (docs/v3-design.md §7): how far ahead every sim runs. */
    val horizon by knob("horizon", 10f, 5f, 20f, Group.PLAN)
    /**
     * Most sims per snapshot (§7.2). 24 since 2026-11-19 (12 before): the budget study (agents/cluster t2, n65 + n66
     * against a 96-sim reference) had agreement on the flown branch 98.4 / 99.4 / 99.8 % and mean regret 97 / 17 / 3
     * at 12 / 24 / 48, branches settled 77 / 93 / 99 %, flattening past ~24; the sims got ~3.3x faster the same day
     * (agents/speed), so 24 now costs less than 12 did. A player's CPU budget: fewer sims plan worse, not slower.
     */
    val maxSims by knob("maxSims", 24f, 4f, 96f, Group.PLAN, exposed = true)
    /**
     * Sims run at once per round of the branch search (up to 4 branches) and for the verification sims (the planner
     * thread plus workers); 1 runs them one after another on the planner thread. The decisions don't depend on it,
     * only latency.
     */
    val workers by knob("workers", 4f, 1f, 8f, Group.PLAN, exposed = true)
    /** Most verification sims per snapshot (a branch switch is published only after one confirms it). */
    val verifySims by knob("verifySims", 3f, 1f, 8f, Group.PLAN)
    /** Most target-rule test sims per snapshot (run with the verification's sims; fewer when workers are busy). */
    val ruleSims by knob("ruleSims", 2f, 0f, 6f, Group.PLAN)
    /**
     * Seconds a retreat-search result stays valid across snapshots (§7.1; the
     * [org.starficz.combataitweaks.plan.Bracket]'s max age).
     */
    val evidence by knob("evidence", 1.5f, 0.5f, 5f, Group.PLAN)
    /** A retreat try this close to now (seconds) that still ends in trouble: the ship can't be saved by retreating. */
    val retreatNow by knob("retreatNow", 0.25f, 0.05f, 1f, Group.PLAN)
    /**
     * The retreat bisection stops once safe and failing tries are this close (seconds), or [retreatResolutionShare] of
     * the safe time.
     */
    val retreatResolution by knob("retreatResolution", 0.25f, 0.05f, 1f, Group.PLAN)
    /** The retreat bisection's relative resolution: this share of the safe try's time (see [retreatResolution]). */
    val retreatResolutionShare by knob("retreatResolutionShare", 0.25f, 0.05f, 1f, Group.PLAN)
    /**
     * A branch other than hold, a branch switch or a target-rule move must beat the incumbent's net value by at least
     * this (armor + hull points), and [switchGainShare] of the incumbent's numbers: the sims' noise can't flip a
     * choice (n59: 46 % of greedy vents and many drops rode a saving under 5 % or 30, and real losses were 1.5-2x the
     * prediction). 75 since 2026-11-20 (150 before), with [switchMarginOnce] on: the user's pick after the A/B round
     * of 2026-11-20 (see [switchMarginOnce]).
     */
    val switchMinGain by knob("switchMinGain", 75f, 0f, 1000f, Group.PLAN)
    /**
     * The share of the incumbent's dealt + own cost a switch must gain (with the floor [switchMinGain]). 0.08 since
     * 2026-11-20 (0.15 before), with [switchMarginOnce] on (see there).
     */
    val switchGainShare by knob("switchGainShare", 0.08f, 0f, 1f, Group.PLAN)
    /**
     * A/B switch: where a branch switch pays the margin ([switchMinGain], [switchGainShare]). 0 (before 2026-11-20):
     * twice, when each ship picks its best branch (it must beat hold by the margin) and again in the cluster's
     * confirming sim; 1 (default since 2026-11-20): once, in the cluster's confirming sim only (the best branch is the
     * highest net value), with the margin lowered to 75 / 0.08. The user's pick after the A/B round of 2026-11-20 (6-seed traced runs; CAT hull lost / enemy lost: control 2.27/5.25 4W 1L 1D; vent vetoes off 2.29/6.00 6W; single switch margin 75/0.08 1.87/5.91 5W 1D; event margin off 3.77/4.61 4W 2L).
     */
    val switchMarginOnce by knob("switchMarginOnce", 1f, 0f, 1f, Group.PLAN)
    /**
     * A/B switch: 1 (default, 2026-11-20) breaks near-ties in net value by the flux trade
     * ([org.starficz.combataitweaks.plan.fluxTie], [org.starficz.combataitweaks.plan.Judge.fluxTrade]: shield flux forced
     * onto enemy shields less own flux gained over the horizon) wherever the planner compares two options (a ship's
     * best branch, verification's branch switches, target-rule moves, the safe retarget): when both are trouble-free
     * and their net values are within [tieBand] / [tieBandShare] of each other, the better flux trade wins (by
     * [tieTradeMin] for a change). The user: net value doesn't count shield pressure, so two safe options that both
     * deal no armor or hull were a coin flip, or the idle one won because advancing costs a little armor. 0: net value
     * alone (before).
     */
    val fluxTieBreak by knob("fluxTieBreak", 1f, 0f, 1f, Group.PLAN)
    /**
     * The flux tie-break's band ([fluxTieBreak]): two options' net values are tied within this (armor + hull points),
     * or [tieBandShare] of the incumbent's dealt + own cost when larger. A first guess at the switch margin's floor.
     */
    val tieBand by knob("tieBand", 75f, 0f, 1000f, Group.PLAN)
    /** The flux tie-break's band as a share of the incumbent's dealt + own cost (see [tieBand]). */
    val tieBandShare by knob("tieBandShare", 0.05f, 0f, 1f, Group.PLAN)
    /**
     * Within the tie band a change must improve the flux trade by more than this (flux points over the horizon), so
     * the sims' noise in the trade can't flip a tied choice back and forth.
     */
    val tieTradeMin by knob("tieTradeMin", 50f, 0f, 2000f, Group.PLAN)
    /**
     * The vent-now branch is offered from this flux level (n59: vents under 10 % flux were 41 %, 0.1-0.9 s, no gain).
     */
    val ventBranchFlux by knob("ventBranchFlux", 0.1f, 0f, 0.5f, Group.PLAN)
    /** CAT ships within this of each other (single linkage) are one cluster for the verification's score. */
    val clusterRange by knob("clusterRange", 3000f, 500f, 10000f, Group.PLAN)
    /**
     * Fight sets (who a deviation reaches): the seconds of closing (both ships at top speed) added to the longer
     * reach.
     */
    val fightTime by knob("fightTime", 0f, 0f, 10f, Group.PLAN)
    /**
     * Fewest game seconds between snapshots. M0 measured ~0.5 ms per capture on the main thread, and with one sim per
     * snapshot the planner asked for one nearly every frame; this keeps it near 10 a second.
     */
    val snapshotInterval by knob("snapshotInterval", 0.1f, 0.02f, 1f, Group.PLAN)
    /**
     * A/B switch, the forecast's later re-plans ([org.starficz.combataitweaks.plan.ReplanDrops]; the user's design,
     * 2026-11-20): in game the planner re-plans every ~0.11 s and each new plan can start a vent (its vent test) and
     * renews a bleed branch's drop, while a sim forecasts one plan whose only deliberate drops were its own (one bleed
     * from t = 0, at most one sim vent). With it on, a sim's CAT ships decide again every [replanEvery] s of simulated
     * time from the forecast the snapshot's search already has: a vent when the vent test's quiet window holds on their
     * last hold sim's incoming raw, a bleed renewed while its hard flux lasts and the fire is no heavier than over the
     * drop the search chose. 1 (default): the sims of the published plan (verification, the vent test, the replay's plan
     * sim); 2: the search's tries too; 0: off (as before). Base5 (6 seeds, the plan's sim vs the trace, +10 s): CAT
     * vent time 2.9 % -> 6.0 % (real 6.6 %), vent starts 0.63 -> 2.11 a ship-minute (real 2.26), CAT hull lost 0.45 ->
     * 0.55 of real, CAT flux abs 0.125 -> 0.110.
     */
    val replanDrops by knob("replanDrops", 1f, 0f, 2f, Group.PLAN)
    /**
     * Seconds of simulated time between [replanDrops]' re-plan points: the planner's cadence in game (base5 seed 1's
     * planner snapshots: p10 / p50 / p90 0.10 / 0.11 / 0.25 s; [snapshotInterval] is its floor). Rounded to whole sim steps.
     */
    val replanEvery by knob("replanEvery", 0.1f, 0.05f, 2f, Group.PLAN)

    // ---------------------------------------------------------------- Judging a sim

    /** A shieldless ship is in trouble once it has lost more than this x what it dealt (+ [tradeSlack], §7.3). */
    val tradeRatio by knob("tradeRatio", 1f, 0.25f, 4f, Group.JUDGE)
    /** The shieldless trade rule's slack, as a share of the ship's own worth. */
    val tradeSlack by knob("tradeSlack", 0.05f, 0f, 0.5f, Group.JUDGE)
    /** A vent test fails once the vent loses more than this share of the armor rating (§7.2). */
    val ventArmor by knob("ventArmor", 0.02f, 0f, 0.2f, Group.JUDGE)
    /**
     * Below this flux level a vent isn't needed: the gap search returns the retreat time itself, the vent test and the
     * sim skip the vent, and the frame AI doesn't start one (FrameAI.shouldVent). 0.05 since n63 (0.02 before): 560 of
     * its 991 normal vents started under 5 % flux and lasted ~0.28 s.
     */
    val noFlux by knob("noFlux", 0.05f, 0f, 0.2f, Group.JUDGE)
    /** Raw damage over a vent window that still counts as "no incoming fire" (stray hits). */
    val quietRaw by knob("quietRaw", 50f, 0f, 500f, Group.JUDGE)
    /** In weapons range of an enemy ship, a vent must take longer than this (seconds; the user's 2 s guard). */
    val minVentInRange by knob("minVentInRange", 2f, 0f, 10f, Group.JUDGE)
    /**
     * The event margin's window (seconds, [org.starficz.combataitweaks.plan.Margin]): a shielded ship is in trouble
     * when one discrete event, mistimed by up to this, would overload it.
     */
    val marginWindow by knob("marginWindow", 1f, 0.25f, 3f, Group.JUDGE)
    /**
     * A/B switch: 1 judges shielded ships by the event margin ([org.starficz.combataitweaks.plan.Margin]); 0 by overload
     * alone (the replay's `v3plan-nomargin` arm). Stays on (with [marginWindow] 1 s) after the A/B round of 2026-11-20 (6-seed traced runs; CAT hull lost / enemy lost: control 2.27/5.25 4W 1L 1D; vent vetoes off 2.29/6.00 6W; single switch margin 75/0.08 1.87/5.91 5W 1D; event margin off 3.77/4.61 4W 2L): off lost twice.
     */
    val marginEvents by knob("marginEvents", 1f, 0f, 1f, Group.JUDGE)

    // ---------------------------------------------------------------- Net value: what a plan is worth

    /**
     * Cost per point of armor lost. The user: "armor is a resource" (spend it to deal damage), but trades should be at
     * least even against enemy armor (2026-11-19, after 0.5 "feels like it's throwing it away"): 1, the credit for a
     * point of enemy armor (both in the worst region's armor-rating units).
     */
    val armorCost by knob("armorCost", 1f, 0f, 4f, Group.VALUE, exposed = true)
    /**
     * Cost per point of hull lost, at full hull. The user: "really penalize our ships losing hull ... hull should be a
     * buffer": several times a point dealt.
     */
    val hullCost by knob("hullCost", 4f, 1f, 10f, Group.VALUE, exposed = true)
    /**
     * The hull cost rises by this x the hull level missing (a buffer running out): 1 makes the last point of hull cost
     * twice the first ([org.starficz.combataitweaks.plan.Judge.hullCost]); 0 a flat cost.
     */
    val hullRamp by knob("hullRamp", 1f, 0f, 4f, Group.VALUE)
    /**
     * Dying within the horizon costs this x the ship's worth (max hull x 3 + armor) on top of the hull. The user: "the
     * player cares about ships not dying way more" (an enemy's death credits 1 x its worth).
     */
    val deathCost by knob("deathCost", 3f, 0f, 10f, Group.VALUE, exposed = true)
    /**
     * The overload cost's lost fire past the horizon, as this x the ship's dealt per second not overloaded in the
     * horizon (an overloaded ship's guns are silent; the sim already charges the seconds inside the horizon).
     */
    val overloadFire by knob("overloadFire", 1f, 0f, 2f, Group.VALUE)

    // ---------------------------------------------------------------- Calibration (fitted to data, not taste)

    /**
     * Overload cost: armor + hull lost per overloaded second past the horizon, per raw damage a second landing on the
     * ship in the [overloadLookback] s before the overload. n63 + n64 (56 overloads the published plan saw 2-8 s
     * ahead): 31,400 real armor + hull lost past the horizon against 0.178 x pre-overload raw x tail seconds = 45,800,
     * so 0.178 x 31,400 / 45,800 = 0.12 (the overloaded ships' loss over their whole overload was 0.18 per raw/s
     * before: their enemies' fire falls off as they back away, 1,110 raw/s before vs 440 during).
     */
    val overloadExposure by knob("overloadExposure", 0.12f, 0f, 0.5f, Group.CALIBRATION)
    /** Overload cost: the share of that loss that is hull (the rest armor): 0.62 of n63 + n64's overloaded loss. */
    val overloadHullShare by knob("overloadHullShare", 0.6f, 0f, 1f, Group.CALIBRATION)
    /**
     * Seconds before an overload whose incoming fire sets the overload cost's exposure
     * ([org.starficz.combataitweaks.plan.Judge.overloadCost]; calib2.py's 2 s).
     */
    val overloadLookback by knob("overloadLookback", 2f, 0.5f, 5f, Group.CALIBRATION)
    /** An overload this early (seconds) reads its exposure from the run's first this many seconds instead. */
    val overloadMinLookback by knob("overloadMinLookback", 0.5f, 0.1f, 2f, Group.CALIBRATION)
    /**
     * The sim's CAT ships re-pick vanilla's own target ([org.starficz.combataitweaks.sim.vanilla.ShadowTarget]: what
     * vanilla faces while it has the facing) every this many seconds, with the sim's vanilla target pick. Vanilla re-picks
     * at each maneuver's end (2-8 s) and the strafe's slow update. Real CAT ships' vanilla target switched 0.064 times
     * per ship-second, median hold 6.5 s (base5 traces); base5 replays (enemy deaths sim / real 439): CAT's target 655,
     * re-pick 3 s 628, 6 s 622, and 6 s also had the lower plan dealt and enemy hull errors.
     */
    val shadowRepick by knob("shadowRepick", 6f, 0.5f, 20f, Group.CALIBRATION)
    /**
     * AI Tweaks compatibility: when a ship runs AI Tweaks' `ExtendedShipAI` (`aitShipAi == "ext"`, not CAT), its
     * [org.starficz.combataitweaks.sim.weapons.Autofire] group manager turns every weapon group onto autofire regardless
     * of flux, except limited-ammo missile groups without `DO_NOT_CONSERVE` (`AutofireManager.shouldAutofire`, v2.2.11).
     */
    val aitGroups by knob("aitGroups", 1f, 0f, 1f, Group.CALIBRATION)
    /**
     * AI Tweaks compatibility: when a ship runs AI Tweaks' `ExtendedShipAI` (`aitShipAi == "ext"`, not CAT), its
     * strafe, pursuit and escort maneuvers use [org.starficz.combataitweaks.sim.vanilla.AitFacing] to pick the
     * DPS-optimal weapon-group attack heading (`ExtendedShipAI.controlFacing`, v2.2.11).
     */
    val aitFacing by knob("aitFacing", 1f, 0f, 1f, Group.CALIBRATION)
    /**
     * AI Tweaks compatibility: when a weapon runs AI Tweaks' `AutofireAI` (`SimWeapon.aitAutofire`) and AI Tweaks is
     * active (`aitweaks_use_vanilla_ai != "true"`), its autofire target selection follows `SelectTarget` (`shipTarget`
     * priority, hardpoint off-arc tolerance on `shipTarget`, angle+distance scoring within 1.5x engagement range, no
     * strike frigate skip, 0.25-0.5s retarget interval) rather than vanilla's `pickTarget`.
     */
    val aitTargets by knob("aitTargets", 1f, 0f, 1f, Group.CALIBRATION)
    /**
     * AI Tweaks compatibility: when a weapon runs AI Tweaks' `AutofireAI` (`SimWeapon.aitAutofire`) and AI Tweaks is
     * active (`aitweaks_use_vanilla_ai != "true"`), uses AI Tweaks' exact quadratic intercept (`Projectile.intercept`
     * / `Beam.intercept`), ray hit/range test (`AnalyzeHit`, `isHitInRange`: fade range only unshielded non-conserving),
     * first-volley stabilization (`stabilizeOnTarget`), and `0.93` flux hold (`holdFireIfOverfluxed`).
     */
    val aitLead by knob("aitLead", 1f, 0f, 1f, Group.CALIBRATION)
    /**
     * AI Tweaks compatibility: when a weapon runs AI Tweaks' `AutofireAI` (`SimWeapon.aitAutofire`) and AI Tweaks is
     * active (`aitweaks_use_vanilla_ai != "true"`), applies AI Tweaks' `AttackRules` (`avoidPhased`, `conservePDAmmo`,
     * anti-shield needler fix on `lightneedler`/`heavyneedler`/ammo kinetics, strict `USE_LESS_VS_SHIELDS` +
     * `voidblaster` + Finisher Beam Protocol beams, without vanilla's 34%/80% ammo regen latches).
     */
    val aitDamageRules by knob("aitDamageRules", 1f, 0f, 1f, Group.CALIBRATION)
    /**
     * AI Tweaks compatibility: when a ship runs AI Tweaks' `HighEnergyFocus` system AI (`VanillaInfo.aitHef`) and
     * AI Tweaks is active (`aitweaks_use_vanilla_ai != "true"`), uses `HighEnergyFocus.shouldTriggerHEF` (peak energy
     * DPS threshold weighted by weapon size & damage type vs shields, active-fire check, last-charge reservation)
     * instead of vanilla's closing-range / flux-0.9 weapon-boost AI.
     */
    val aitHef by knob("aitHef", 1f, 0f, 1f, Group.CALIBRATION)
    /**
     * AI Tweaks compatibility: when a non-phase ship's projectile weapons run AI Tweaks' `AutofireAI`
     * (`SimWeapon.aitAutofire`) and AI Tweaks is active (`aitweaks_use_vanilla_ai != "true"`), synchronizes weapons of
     * the same `weaponId` into staggered firing mode when their cycle duration is at most
     * `aitweaks_staggered_fire_threshold` (default 4.5s; `SyncFire.kt`, v2.2.11).
     */
    val aitStagger by knob("aitStagger", 1f, 0f, 1f, Group.CALIBRATION)
    /**
     * AI Tweaks compatibility: when a weapon runs AI Tweaks' `AutofireAI` (`SimWeapon.aitAutofire`) and AI Tweaks is
     * active (`aitweaks_use_vanilla_ai != "true"`), uses AI Tweaks' friendly-fire check (`AnalyzeAllyHit.kt`,
     * `avoidFriendlyFire`, `allowPDFriendlyFire`: plain beams shoot out through allied shields when
     * `aitweaks_allow_beams_through_shields` is enabled, PD fragmentation/beams ignore allies behind fighter targets,
     * and projectiles check burst-swept ally shield arcs).
     */
    val aitFf by knob("aitFf", 1f, 0f, 1f, Group.CALIBRATION)
    /**
     * AI Tweaks compatibility: when a ship's PD weapons run AI Tweaks' `AutofireAI` and AI Tweaks is active
     * (`aitweaks_use_vanilla_ai != "true"`), uses AI Tweaks' missile PD targeting (`SelectTarget.selectMissile`,
     * `AutofireAI.kt:144-200, 415`: immediate retarget when a missile is destroyed, best angle+distance missile score
     * instead of random selection, and `+0.75 * fadeRange` missile engagement fringe).
     */
    val aitPd by knob("aitPd", 1f, 0f, 1f, Group.CALIBRATION)
    /**
     * Point defense per shot in the vanilla sim (PdShots.kt): PD weapons fire real projectiles (spread, travel, flak
     * fuses) and beam ticks that kill the missiles they meet; 0: the older expected-damage model (PdFire.hitChance).
     */
    val pdPerShot by knob("pdPerShot", 1f, 0f, 1f, Group.CALIBRATION)
    /**
     * Flares in the vanilla sim fly as entities (Flares.kt) that hostile point defense picks and shoots, as vanilla's
     * does (private.java:412-433); 0 (default): flares are only the decoy roll. Off until snapshots carry the flares in
     * flight (capture drops them): with sim-launched flares only, capture15's vulcans aimed 36 % of their missile-
     * defence shots at flares (real 32 %), but +10 s fired error rose 1.3 % and nothing else moved.
     */
    val pdFlares by knob("pdFlares", 0f, 0f, 1f, Group.CALIBRATION)
    /**
     * Per-shot PD projectiles collide as their segment (a MovingRay's tail-to-head, a ballistic shot's bounds:
     * [org.starficz.combataitweaks.sim.weapons.ShotTail]); 0: as a point.
     */
    val pdTail by knob("pdTail", 1f, 0f, 1f, Group.CALIBRATION)

    // ---------------------------------------------------------------- Target rules

    /**
     * The target rules' reach: an enemy counts when its edge is within the ship's weapon reach + this (su). 500 su is
     * a few seconds' closing for most hulls at combat speed: a target the ship can be shooting soon, not one across
     * the map (beyond it the rule falls back to closest).
     */
    val ruleReach by knob("ruleReach", 500f, 0f, 3000f, Group.TARGET)
    /** The vulnerable-target rule's weight for a target that is down (overloaded or venting). */
    val vulnDown by knob("vulnDown", 3f, 0f, 10f, Group.TARGET)
    /** The vulnerable-target rule's weight for the target's shield flux level (0..1). */
    val vulnFlux by knob("vulnFlux", 2f, 0f, 10f, Group.TARGET)
    /** The vulnerable-target rule's weight for the target's hull missing (0..1). */
    val vulnHull by knob("vulnHull", 2f, 0f, 10f, Group.TARGET)
    /**
     * The vulnerable-target rule: added for the current target, so a ship doesn't flip between two near-equal targets.
     */
    val vulnStick by knob("vulnStick", 0.5f, 0f, 3f, Group.TARGET)
    /** The time rules (quick kill, focus): the current target's time is scaled by this (stickiness). */
    val timeStick by knob("timeStick", 0.8f, 0.1f, 1f, Group.TARGET)
    /**
     * A/B switch: 1 (default, 2026-11-20) runs the safe retarget test ([org.starficz.combataitweaks.plan.Search.verify]):
     * a CAT ship the plan has retreating now (published retreat time within [retreatBuffer]; not venting or
     * overloaded), one per cluster a snapshot, flies [org.starficz.combataitweaks.plan.TargetRule.SAFE] and advances (its
     * retreat time [safeAdvance]) in one more sim of the published plan; kept when it and its cluster's allies get no new trouble and the cluster's net
     * value is not worse by more than the tie band ([tieBand]; within it the flux trade decides, [fluxTieBreak]): the
     * ship then flies the safe rule, advancing, with fresh retreat brackets. The user, 2026-11-20: ~6 % of CAT ship-time
     * was a ship parked beyond its range, mostly retreating from a target too deadly to advance on, its guns idle; no
     * rule weighed danger and a rule move tested for a retreating ship still retreated. 0: no such test (before).
     */
    val safeRetarget by knob("safeRetarget", 1f, 0f, 1f, Group.TARGET)
    /**
     * The safe rule's reach (seconds): targets the ship gets within its weapon reach in this many seconds' closing; the
     * other enemies count as danger from as far as they close in this long ([org.starficz.combataitweaks.plan.TargetScene.danger]).
     */
    val safeReachTime by knob("safeReachTime", 5f, 0.5f, 20f, Group.TARGET)
    /**
     * The safe rule's extra reach (seconds) added to [safeReachTime] when the ship's current target isn't being flanked
     * by any ally, fading continuously with the widest angle at the target to an ally in [flankReach] of it (full at
     * 0 deg / no ally, 0 at 180 deg opposite; [org.starficz.combataitweaks.plan.TargetScene.unflanked]).
     */
    val safeUnflankedTime by knob("safeUnflankedTime", 20f, 0f, 30f, Group.TARGET)
    /**
     * Main DPS range multiplier for an ally to count as flanking the current target
     * ([org.starficz.combataitweaks.plan.TargetScene.flankReach]): only combat ships (excluding pure carriers and
     * civilians, keeping battlecarriers) within this multiple of their main DPS engagement range (edge-to-edge) shrink
     * [safeUnflankedTime].
     */
    val safeFlankRange by knob("safeFlankRange", 1.2f, 0.5f, 2.5f, Group.TARGET)
    /**
     * The safe rule's weight of danger: a target's kill time is scaled by 1 + this x the other enemies' dps reaching
     * the ship there over its own dps ([org.starficz.combataitweaks.plan.TargetScene.safety]).
     */
    val safeDanger by knob("safeDanger", 1f, 0f, 10f, Group.TARGET)
    /**
     * The safe retarget test's retreat time (seconds from the snapshot, as published; the sim's ship turns back
     * [retreatBuffer] before it, as the frame AI does): the advance it must survive. At or past [horizon]: no retreat
     * at all. 3 = [retreatResume]: the least advance the retreat hold would let a retreating ship resume on (replayed
     * 2026-11-20: advancing the whole horizon, the event margin's trouble at 2-4 s rejected nearly every test).
     */
    val safeAdvance by knob("safeAdvance", 3f, 1f, 20f, Group.TARGET)
    /**
     * A/B switch: 1 (default, 2026-11-20) runs the overkill diversion test ([org.starficz.combataitweaks.plan.Search.verify]):
     * an enemy two or more CAT ships fly at that dies within the horizon in the plan's sim is doomed; of its assignees
     * not yet in weapon reach with an ally ahead on their approach ([divertCone]), the furthest, one per cluster a
     * snapshot, flies [org.starficz.combataitweaks.plan.TargetRule.SAFE] skipping that enemy in one more sim of the
     * published plan; kept by the safe test's rule (no new trouble, net value within the tie band, the flux trade
     * inside it) when the enemy still dies, no more than [divertSlip] later. The user, 2026-11-20: ships chased or piled
     * onto an enemy their allies were already killing. 0: no such test (before).
     */
    val overkillDivert by knob("overkillDivert", 1f, 0f, 1f, Group.TARGET)
    /**
     * The overkill diversion's "ally ahead" cone (degrees, half-angle) around the line from the doomed target to a
     * candidate (apex at the target): an ally nearer the target inside it means the candidate trails the pack; none, it
     * flanks and stays.
     */
    val divertCone by knob("divertCone", 30f, 5f, 90f, Group.TARGET)
    /** The overkill diversion: the doomed enemy's death may come at most this many seconds later in the test sim. */
    val divertSlip by knob("divertSlip", 0.5f, 0f, 5f, Group.TARGET)

    // ---------------------------------------------------------------- Steering (sim and frame AI)

    /** Steering: seconds each sampled velocity is flown ahead (everyone else at constant velocity) to score it. */
    val steerLook by knob("steerLook", 1.5f, 0.5f, 4f, Group.STEER)
    /** Steering: added to both radii for a collision, which ranks a candidate below every clear one. */
    val steerMargin by knob("steerMargin", 50f, 0f, 300f, Group.STEER)
    /** Steering: cost of its own line of fire to its target passing through an ally, or of crossing an ally's line. */
    val lineCost by knob("lineCost", 400f, 0f, 2000f, Group.STEER)
    /**
     * Steering: cost of standing in a retreating ally's path (ships used to block each other's retreats: the user,
     * n51).
     */
    val retreatPathCost by knob("retreatPathCost", 500f, 0f, 2000f, Group.STEER)
    /**
     * Steering: a retreating ally's path (and an advancing ally's lane at least) is its velocity over this many
     * seconds.
     */
    val retreatPathTime by knob("retreatPathTime", 2.5f, 0.5f, 6f, Group.STEER)
    /**
     * Steering: cost of standing in the lane of an advancing ally behind it (from the ally toward its target): the
     * ship in front steps aside, the one behind keeps coming (the user, n55).
     */
    val laneCost by knob("laneCost", 200f, 0f, 2000f, Group.STEER)
    /** Steering: an advancing ally's lane is at least this long (su), at most half way to its target. */
    val laneMin by knob("laneMin", 600f, 0f, 3000f, Group.STEER)
    /** Steering: distance units per unit of the retreat field (a frigate's whole pit is worth 1,000 su of goal). */
    val fieldScale by knob("fieldScale", 1000f, 100f, 5000f, Group.STEER)
    /**
     * Steering: the map-edge pit at full depth (a capital's whole enemy pit): vanilla's corner-cheese rule stalls the
     * battle when a CAT ship retreats into a corner (the user, n56).
     */
    val edgePit by knob("edgePit", 4f, 0f, 10f, Group.STEER)
    /** Steering: how far past the engine's corner zone the map-edge pit ramps in (su). */
    val edgeMargin by knob("edgeMargin", 500f, 0f, 3000f, Group.STEER)
    /**
     * Inside the corner-cheese zone the edge pit keeps deepening by this per [edgeMargin] su, so a retreating ship
     * already in it climbs out instead of sitting on a flat floor (0: the flat floor before 2026-11-20).
     */
    val edgeSlope by knob("edgeSlope", 0.25f, 0f, 2f, Group.STEER)
    /**
     * Strafing on the ring: the share of top speed the goal runs ahead along it (the user, n61: still ships are easy
     * to hit; 2026-11-21: spend full top speed whenever unobstructed).
     */
    val strafeFrac by knob("strafeFrac", 1f, 0f, 1f, Group.STEER)
    /**
     * Maximum weapon range (su) for a usable non-PD missile weapon to count as an SRM / torpedo when computing
     * CAT's advance hold range ([org.starficz.combataitweaks.sim.model.Engagement.fireRange]); longer-range missiles
     * (MRMs / LRMs) don't pull the ship closer unless it has no guns or SRMs.
     */
    val srmMaxRange by knob("srmMaxRange", 1600f, 500f, 4000f, Group.STEER)
    /** Strafing fades in from this far off the ring (centre distance minus the range, either way) ... */
    val strafeBand by knob("strafeBand", 600f, 0f, 3000f, Group.STEER)
    /** ... to full within this of it (su). */
    val strafeFull by knob("strafeFull", 150f, 0f, 1000f, Group.STEER)
    /**
     * A/B switch: 1 (default) centres an advancing ship's ring on where its target will be when the ship gets there
     * ([org.starficz.combataitweaks.plan.Steer.leadTime]: (distance - range) / closing speed, at most [steerLeadCap]),
     * so it intercepts crossing or fleeing targets instead of chasing a pursuit curve; 0: the ring on the target's
     * current position (before 2026-11-20). Stays on after the A/B round of 2026-11-20.
     */
    val steerLead by knob("steerLead", 1f, 0f, 1f, Group.STEER)
    /**
     * A/B switch: 1 (default since 2026-11-20) refines the steering's best sampled velocity between the 16 headings and
     * the three speeds ([org.starficz.combataitweaks.plan.Steer.best]: parabolas through the neighbouring scores, kept
     * only if the refined velocity scores at least as well); 0: the best sample as is (22.5 deg steps, before).
     */
    val steerInterp by knob("steerInterp", 1f, 0f, 1f, Group.STEER)
    /**
     * A/B switch: 0 (default) leaves vanilla's ship AI its own target; 1 hands it CAT's target each frame
     * (BasicShipAI.setTargetOverride, taken at its next target pick), so the facing, weapons and systems vanilla still
     * runs work on the ship the plan advances on, as the sim's CAT ships do. 0: vanilla picks its own (before; it
     * differed from CAT's in 16 % of records, and those ships faced ~50 deg off CAT's target). Off after the A/B round
     * of 2026-11-20 (6-seed traced runs, FP killed / lost: on 561/500 3W 2L 1D; off 730/281 5W 1L).
     */
    val catTargetOverride by knob("catTargetOverride", 0f, 0f, 1f, Group.STEER)
    /**
     * A/B switch: 1 has CAT own the facing of advancing ships ([org.starficz.combataitweaks.plan.Facing]: weapons on
     * the plan target, front shields on the incoming fire, a turning cost, hysteresis; the frame AI gives the turn
     * commands, the sim's CAT ships turn the same); 0 (default until a game A/B) leaves it to vanilla, which faces its
     * own target (the sim mirrors that: [org.starficz.combataitweaks.sim.vanilla.ShadowTarget]).
     */
    val catFacing by knob("catFacing", 0f, 0f, 1f, Group.STEER)
    /** The facing's look-ahead (s): a heading is worth its weapons' and shield's value over this, less the turn there. */
    val facingWindow by knob("facingWindow", 4f, 0.5f, 20f, Group.STEER)
    /** The facing's weight of incoming dps outside a front shield, against the dps its weapons put on the target. */
    val facingShield by knob("facingShield", 1f, 0f, 5f, Group.STEER)
    /** The facing keeps its last heading unless another scores this x its total dps better (hysteresis). */
    val facingStick by knob("facingStick", 0.05f, 0f, 1f, Group.STEER)
    /** The facing's candidate headings around the target's bearing are this many degrees apart. */
    val facingStep by knob("facingStep", 10f, 1f, 45f, Group.STEER)
    /** The advance's lead looks at most this many seconds ahead ([steerLead]). */
    val steerLeadCap by knob("steerLeadCap", 2f, 0f, 10f, Group.STEER)
    /** The advance's lead: the closing speed counts at least this (su/s), so a target running as fast stays capped. */
    val steerLeadMinClosing by knob("steerLeadMinClosing", 50f, 1f, 500f, Group.STEER)
    /** Relative sideways speed (su/s) above which the ship keeps strafing the way it already goes inside the ally comfort band. */
    val strafeKeep by knob("strafeKeep", 20f, 0f, 200f, Group.STEER)
    /** Desired separation (su) from allies while strafing around a target (~1k). */
    val strafeAllySpace by knob("strafeAllySpace", 1000f, 0f, 4000f, Group.STEER)
    /** Half-width (su) of the hysteresis band around [strafeAllySpace]: closer strafes out, farther strafes in. */
    val strafeAllyBand by knob("strafeAllyBand", 200f, 0f, 1000f, Group.STEER)
    /** Enemies within this centre distance push a retreat (without the retreat field). */
    val threatRange by knob("threatRange", 4000f, 1000f, 10000f, Group.STEER)
    /** Extra distance at which allies still matter for lines of fire (a line runs out to the target). */
    val lineReach by knob("lineReach", 3000f, 0f, 6000f, Group.STEER)
    /** Added to a ship's radius when testing whether a line of fire passes through it (su). */
    val linePad by knob("linePad", 30f, 0f, 200f, Group.STEER)

    // ---------------------------------------------------------------- Retreating

    /** Retreat once the planner's latest safe retreat time is less than this many seconds away (§8). */
    val retreatBuffer by knob("retreatBuffer", 1f, 0f, 5f, Group.RETREAT, exposed = true)
    /**
     * A ship the last plan had retreating keeps retreating (published "now") unless the new plan's retreat time is at
     * least this many seconds away; 0: off (the default). Without it the retreat flipped back and forth (0.22
     * flips per ship-second, a retreat's median 1 s: the next snapshot saw it safer and sent it back), while the sims
     * fly one plan and assume a retreat holds. The flip-backs' new retreat times: median 2.2 s, a quarter past 3.7 s,
     * 24 % never (base2 traces). 3 s cut the flips only to 0.16-0.28 and cost damage: off after the A/B round of
     * 2026-11-20 (FP killed / lost: 3 s 561/500 3W 2L 1D; off 653/364 4W 1L 1D).
     */
    val retreatResume by knob("retreatResume", 0f, 0f, 10f, Group.RETREAT)
    /**
     * A/B switch: 1 (default since 2026-11-20) pulls a retreat toward the nearest ally ship ([org.starficz.combataitweaks.plan.Steer.allyPull])
     * and keeps a ship far from every ally moving home instead of holding once out of the enemy's reach; 0: the field
     * as before (no pull toward friends; it parked wherever it cleared the enemy's reach).
     */
    val retreatToAllies by knob("retreatToAllies", 1f, 0f, 1f, Group.RETREAT)
    /**
     * A/B switch: 1 (default, 2026-11-21) has a retreating ship that is safely beyond every enemy's reach + closing
     * buffer (and outside map edges and ally pull) orbit/flank at full top speed along the safe perimeter around its
     * target / nearest enemy instead of parking still; 0: holds still once safe.
     */
    val retreatFlank by knob("retreatFlank", 1f, 0f, 1f, Group.RETREAT)
    /** The pull toward allies starts this far (su) from the nearest ally ship ([retreatToAllies]). */
    val retreatAllyComfort by knob("retreatAllyComfort", 2000f, 500f, 6000f, Group.RETREAT)
    /** The pull's strength per 1,000 su beyond [retreatAllyComfort], in the field's units (a frigate's pit is 1 deep). */
    val retreatAllyPull by knob("retreatAllyPull", 0.5f, 0f, 5f, Group.RETREAT)
    /**
     * The retreat field stops falling back once every enemy ship is this many seconds (at its top speed) out of reach;
     * 0: off.
     */
    val retreatBufferSeconds by knob("retreatBufferSeconds", 5f, 0f, 15f, Group.RETREAT)
    /** Below this hull level a retreating ship keeps its death explosion's radius from its allies. */
    val retreatSpaceBelowHull by knob("retreatSpaceBelowHull", 0.35f, 0f, 1f, Group.RETREAT)
    /**
     * Auto-retreat CAT ships when their CR drops below min([crRetreatMax], [crRetreatShare] x starting CR) (0: off).
     * Issues a free fighting retreat order once per ship per battle so the player can still cancel it.
     */
    val crRetreatMax by knob("crRetreatMax", 0.40f, 0f, 1f, Group.RETREAT, exposed = true)
    /** Fraction of deployment CR (`crAtDeployment`) for CAT's low-CR retreat threshold ([crRetreatMax]). */
    val crRetreatShare by knob("crRetreatShare", 0.50f, 0f, 1f, Group.RETREAT)

    /** Whether a ship at [currentCR] (deployed at [startingCR]) is below the low-CR retreat threshold. */
    fun crRetreat(currentCR: Float, startingCR: Float): Boolean =
        crRetreatMax > 0f && startingCR > 0f && currentCR < minOf(crRetreatMax, crRetreatShare * startingCR)

    // ---------------------------------------------------------------- Shields and the bleed branches

    /**
     * The short bleed branch ([org.starficz.combataitweaks.plan.Branch.BLEED_SHORT], trace "b"): seconds the shield is
     * held down from the plan's start (hard flux only drains with the shield down), then CAT's shield rule again. The
     * user, 2026-11-20 (replacing the drop branch): vanilla's behaviour module bleeds the same way (DO_NOT_USE_SHIELDS).
     */
    val bleedShort by knob("bleedShort", 1.5f, 0.25f, 10f, Group.SHIELD)
    /** The long bleed branch ([org.starficz.combataitweaks.plan.Branch.BLEED_LONG], trace "B"): see [bleedShort]. */
    val bleedLong by knob("bleedLong", 3f, 0.25f, 10f, Group.SHIELD)
    /**
     * The bleed branches are offered from this hard flux level (share of max flux): with no hard flux there is
     * nothing to bleed, and they would take two of every round's sims for nothing.
     */
    val bleedBranchFlux by knob("bleedBranchFlux", 0.05f, 0f, 0.5f, Group.SHIELD)
    /**
     * The shield rule's and the vent veto's seen fire: a shot counts when its straight path passes within the ship's
     * radius + this (su); a missile when within its top speed x the window + radius + this.
     */
    val threatPad by knob("threatPad", 30f, 0f, 300f, Group.SHIELD)
    /** Frame AI: seconds added to the shield's raise time when looking for threats. */
    val shieldMargin by knob("shieldMargin", 0.3f, 0f, 2f, Group.SHIELD)
    /** Frame AI: least time a raised shield stays up (against chatter). */
    val minShieldUp by knob("minShieldUp", 0.5f, 0f, 3f, Group.SHIELD)

    // ---------------------------------------------------------------- Venting

    /**
     * A/B switch: 1 keeps the frame AI's vent vetoes (a greedy vent's missile and fighter check, trace "g"; a planned
     * vent's threat check, trace "v"); 0 (default since 2026-11-20) vents on every approval the planner gives, with
     * neither veto. Off after the A/B round of 2026-11-20 (6-seed traced runs; CAT hull lost / enemy lost: control 2.27/5.25 4W 1L 1D; vent vetoes off 2.29/6.00 6W; single switch margin 75/0.08 1.87/5.91 5W 1D; event margin off 3.77/4.61 4W 2L).
     */
    val ventVetoes by knob("ventVetoes", 0f, 0f, 1f, Group.VENT)
    /** Vent veto: share of a missile's damage counted (some miss or are shot down by allies' PD). */
    val vetoMissileLand by knob("vetoMissileLand", 0.5f, 0f, 1f, Group.VENT)
    /**
     * Vent veto: share of a fighter gun's dps x the window counted (strafing runs keep it on target part of the time).
     */
    val vetoGunShare by knob("vetoGunShare", 0.5f, 0f, 1f, Group.VENT)
    /** Vent veto: the threshold is the larger of this x the armor rating and [vetoHullK] x the max hull. */
    val vetoArmorK by knob("vetoArmorK", 2f, 0f, 10f, Group.VENT)
    /** Vent veto: see [vetoArmorK]. */
    val vetoHullK by knob("vetoHullK", 0.1f, 0f, 1f, Group.VENT)
    /** Vent veto: an unguided missile's straight path counts as a hit within the ship's radius + this. */
    val vetoPathMargin by knob("vetoPathMargin", 50f, 0f, 300f, Group.VENT)
    /** Vent veto: seconds a missile flies on past its max flight time (its fade). */
    val vetoFade by knob("vetoFade", 0.5f, 0f, 2f, Group.VENT)
    /** Frame AI: seconds added to the vent window for the veto. */
    val vetoMargin by knob("vetoMargin", 0.25f, 0f, 2f, Group.VENT)
    /** Frame AI: a vent approval from a snapshot older than this (game seconds) isn't acted on. */
    val maxVentAge by knob("maxVentAge", 0.5f, 0.1f, 3f, Group.VENT)

    // ---------------------------------------------------------------- The frame AI

    /** Frame AI: orders older than this (game seconds) aren't flown; vanilla takes the ship. */
    val maxOrderAge by knob("maxOrderAge", 2f, 0.5f, 10f, Group.FRAME)
    /** Frame AI: game seconds a ship's reach and closing are kept before being worked out again. */
    val fieldRefresh by knob("fieldRefresh", 1f, 0.1f, 5f, Group.FRAME)
    /** Frame AI: how near a v3 ship an asteroid must be to count as an obstacle. */
    val asteroidRange by knob("asteroidRange", 4000f, 0f, 10000f, Group.FRAME)

    /** Keys from before v3.5 (snapshots and run commands carry them): old key -> knob key. */
    val LEGACY: Map<String, String> = buildLegacy()

    private fun buildLegacy(): Map<String, String> = mapOf(
        "v3MaxSims" to "maxSims",
        "v3Workers" to "workers",
        "v3VerifySims" to "verifySims",
        "v3RuleSims" to "ruleSims",
        "v3Evidence" to "evidence",
        "v3ClusterRange" to "clusterRange",
        "v3FightTime" to "fightTime",
        "v3TradeRatio" to "tradeRatio",
        "v3TradeSlack" to "tradeSlack",
        "v3VentArmor" to "ventArmor",
        "v3ArmorCost" to "armorCost",
        "v3HullCost" to "hullCost",
        "v3HullRamp" to "hullRamp",
        "v3DeathCost" to "deathCost",
        "v3OverloadFire" to "overloadFire",
        "v3OverloadExposure" to "overloadExposure",
        "v3OverloadHullShare" to "overloadHullShare",
        "v3Buffer" to "retreatBuffer",
    )

    init {
        SystemTuning.ensureRegistered()
        JudgeTuning.ensureRegistered()
        V4Tuning.ensureRegistered()
        DirectTuning.ensureRegistered()
        reset()
    }

    /** Back to the launch values: what CAT ships with, or `-Dcat.tune.<key>` (or its legacy key) where given. */
    fun reset() {
        val old = LEGACY.entries.associate { (o, n) -> n to o }
        for (k in byKey.values) {
            val prop = System.getProperty("cat.tune.${k.key}") ?: old[k.key]?.let { System.getProperty("cat.tune.$it") }
            k.value = prop?.toFloatOrNull() ?: k.default
        }
    }

    /** Sets one value by key (or legacy key); false for an unknown key (nothing changes). */
    fun set(name: String, value: Float): Boolean {
        val k = byKey[name] ?: LEGACY[name]?.let { byKey[it] } ?: return false
        k.value = value
        return true
    }

    /**
     * [reset], then the space-separated `key=value` pairs in [settings] on top (the tuneserver's job settings, a
     * snapshot's captured tuning). Returns the pairs it did not know or could not read; those change nothing (keys of
     * switches retired in v3.5 land here).
     */
    fun apply(settings: String): List<String> {
        reset()
        val bad = ArrayList<String>()
        for (pair in settings.trim().split(Regex("\\s+"))) {
            if (pair.isEmpty()) continue
            val k = pair.substringBefore('=')
            val v = pair.substringAfter('=', "").toFloatOrNull()
            if (v == null || !set(k, v)) bad += pair
        }
        return bad
    }

    /** Every setting with its value, for the run's log and the snapshots. */
    fun describe(): String = byKey.values.joinToString(" ") { "${it.key}=${it.value}" }
}
