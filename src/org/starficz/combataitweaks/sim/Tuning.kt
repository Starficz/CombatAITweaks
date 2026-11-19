package org.starficz.combataitweaks.sim

/**
 * The values tuning works on (plan milestone 6). Each starts as the value CAT ships with, overridable at launch with
 * `-Dcat.tune.<name>=<value>` (the `tunebattle` group's CAT_TUNE_SET), and can be changed while the game runs with
 * [set] / [apply] (the `tuneserver` group, between rounds). Values are volatile: CAT's predictor workers read them.
 * Everything that uses one reads it here each time, never a copy, so a change takes effect from the next decision.
 */
object Tuning {
    /** What CAT ships with, by name, in [describe]'s order. */
    private val SHIPPED = linkedMapOf(
        "horizon" to 10f, "reactionTime" to 0.7f, "hullWeight" to 3f, "systemGain" to 0.8f, "systemMinSaving" to 50f,
        "defenseBuffer" to 0.35f, "minVentLevel" to 0.2f, "maxArmorDamageLevelToVent" to 0.1f,
        "maxHullDamageLevelToVent" to 0.05f, "stopVentingBelowHullLevel" to 0.5f, "maxFluxLevelRaiseToHarass" to 0.3f,
        "reengageIfFluxDropsBelowLevel" to 0.4f, "forceAdvanceIfFluxBelowLevel" to 0.7f,
        "backoffIfFluxAboveLevel" to 0.85f, "backoffIfHardfluxAboveLevel" to 0.75f,
        "advanceNeedsTrade" to 1f, "advanceNeedsFlux" to 1f, "maxHullDamageLevelToMove" to -1f,
        // the fleet forecasts by default (2026-11-15): only timid and cautious officers lean on the worst case
        "fleetForecast" to 1f, "worstCaseTimid" to 1f, "worstCaseCautious" to 0.5f, "worstCaseSteady" to 0f,
        "worstCaseAggressive" to 0f, "worstCaseReckless" to 0f,
        "retargetOutOfRange" to 1f, "ventLevelInContact" to 0f, "minVentSeconds" to 2f,
        "commitRounds" to 6f, "commitResolution" to 0.25f, "commitHullLoss" to 0.005f, "commitVentHull" to 0f,
        "commitVentArmor" to 0f, "commitMinVentSeconds" to 2f, "fleetInFlight" to 1f, "retreatBufferSeconds" to 5f,
        "fleetSystems" to 1f, "ventSafeOnly" to 1f, "ventBuffer" to 1f, "commitVentDirect" to 0f,
        "fleetVanillaTargets" to 1f, "fleetFireNearest" to 0f, "retreatSpaceBelowHull" to 0.35f,
        "ventCheckFleet" to 1f, "ventLevelOutOfFight" to 0.05f, "ventCheckBlend" to 0.5f,
        "commitMargin" to 2f, "commitFallbackTimeout" to 20f, "commitDoomCheck" to 1f, "fleetVanilla" to 0f, "ventGreedy" to 0f, "advanceSpacing" to 0f, "ventGreedyMinHull" to 0.9f, "ventGreedyMaxLoss" to 0.5f, "backOffShields" to 0f, "highFluxDefense" to 0f, "highFluxMark" to 0.8f, "shieldDropAbove" to 0.85f,
        "shieldRaiseBelow" to 0.8f, "shieldDropMinSeconds" to 1f,
        "commitTrade" to 1f, "commitArmorSlack" to 0.1f, "commitVentAdvance" to 1f, "fieldRetreat" to 1f,
        "fleetPlan" to 0f, "fleetPlanOwnWeight" to 1f, "fleetPlanMargin" to 100f, "fleetPlanGroupRange" to 2000f,
        "fleetPlanScore" to 1f, "fleetPlanMarginKill" to 0.2f, "fleetPlanHoldInPlace" to 1f, "fleetPlanLock" to 2f,
        // v3 (docs/v3-design.md): which AI CAT ships get, and M0's control-audit test
        "ai" to 2f, "v3ForceShields" to 0f, "v3Move" to 1f, "v3Buffer" to 1f, "v3TradeRatio" to 1f, "v3TradeSlack" to 0.05f, "v3MaxSims" to 24f, "v3Evidence" to 1.5f, "v3VentArmor" to 0.02f, "v3Vent" to 1f, "v3Shields" to 1f, "v3Facing" to 0f, "v3GreedyVent" to 1f, "v3DropBranch" to 1f, "v3Workers" to 3f, "v3VerifySims" to 3f, "v3ClusterRange" to 3000f, "v3VentRetreat" to 0f,
        // net value and target rules (the user, 2026-11-19; docs/v3-design.md §14)
        "v3NetScore" to 1f, "v3ArmorCost" to 1f, "v3HullCost" to 4f, "v3HullRamp" to 1f, "v3DeathCost" to 3f, "v3TargetRules" to 1f, "v3RuleSims" to 2f,
        // strafing at range (the user, 2026-11-19; docs/v3-design.md §14)
        "v3Strafe" to 1f,
        // overloads in the net score, the final unsaveable check (2026-11-19; docs/v3-design.md §14)
        "v3OverloadCost" to 1f, "v3OverloadExposure" to 0.12f, "v3OverloadHullShare" to 0.6f, "v3OverloadFire" to 1f,
        "v3FinalUCheck" to 1f,
        "v3DeathTrouble" to 1f,
        // the branch search's deviations one ship per cluster (the user, 2026-11-19; docs/v3-design.md §14)
        "v3ClusterSearch" to 1f, "v3FightClusters" to 0f, "v3FightTime" to 0f, "v3FightGuns" to 1f, "v3DevCoupling" to 1f, "v3DevPublished" to 0f,
        // the frame's flux trip (the user, 2026-11-19; agents/fluxtrip)
        "v3FluxTrip" to 0f, "v3FluxTripWindow" to 2f, "v3FluxTripExcess" to 0.2f, "v3FluxTripFloor" to 0.7f,
        "v3FluxTripDrop" to 1.75f, "v3FluxTripRearm" to 3f,
    )

    /** Every setting's name. */
    val names: Set<String> get() = SHIPPED.keys

    /** Prediction horizon H, seconds (plan §7; also the commit window, §5.1). */
    @Volatile var horizon = 0f; private set
    /** τ: how long an option is kept up before the ship can turn around (plan §8.2, `then escape`). */
    @Volatile var reactionTime = 0f; private set
    /** Cost of hull against armor in an option's cost (hull x this + armor). */
    @Volatile var hullWeight = 0f; private set
    /** A system or defensive variant must cost at most this share of the plain option, and save [systemMinSaving]. */
    @Volatile var systemGain = 0f; private set
    @Volatile var systemMinSaving = 0f; private set
    /** Margin for mispredicted hit times when the defensive system is used as late as possible. */
    @Volatile var defenseBuffer = 0f; private set

    // the per-ship config's defaults (CombatAIConfig; a ship's own saved config wins)
    @Volatile var minVentLevel = 0f; private set
    @Volatile var maxArmorDamageLevelToVent = 0f; private set
    @Volatile var maxHullDamageLevelToVent = 0f; private set
    @Volatile var stopVentingBelowHullLevel = 0f; private set
    @Volatile var maxFluxLevelRaiseToHarass = 0f; private set
    @Volatile var reengageIfFluxDropsBelowLevel = 0f; private set
    @Volatile var forceAdvanceIfFluxBelowLevel = 0f; private set
    @Volatile var backoffIfFluxAboveLevel = 0f; private set
    @Volatile var backoffIfHardfluxAboveLevel = 0f; private set

    // the "advance unless unsafe" experiment (2026-11-15): each ADVANCE test can be switched off (0) to see what it
    // costs against vanilla; 1 keeps it
    /** ADVANCE must trade favourably (MoveRule.favourable) on the worst case. */
    @Volatile var advanceNeedsTrade = 0f; private set
    /**
     * ADVANCE must end the horizon under the flux limits on the worst case. Off: only the ship's current flux counts
     * (over the back-off level it doesn't advance), so it advances until it has to back off and vent.
     */
    @Volatile var advanceNeedsFlux = 0f; private set
    /**
     * Hull a movement option may lose over the horizon and still be ok, as a share of max hull. Below 0: the vent's
     * limit (maxHullDamageLevelToVent, and next to nothing below stopVentingBelowHullLevel), as before.
     */
    @Volatile var maxHullDamageLevelToMove = 0f; private set

    /** Run the fleet forecast ([FleetSim]: everyone on their nearest enemy) each batch and blend it into ADVANCE. */
    @Volatile var fleetForecast = 0f; private set
    /**
     * How much a ship of each officer personality trusts its worst case over the fleet forecast when deciding to
     * advance (1: worst case only, today's CAT; 0: fleet forecast only). Ships without an officer count as steady.
     */
    @Volatile var worstCaseTimid = 0f; private set
    @Volatile var worstCaseCautious = 0f; private set
    @Volatile var worstCaseSteady = 0f; private set
    @Volatile var worstCaseAggressive = 0f; private set
    @Volatile var worstCaseReckless = 0f; private set

    /**
     * 1: a ship whose target is out of its guns' reach (longest non-missile weapon range, to the target's edge) takes
     * the nearest enemy instead, when that one is closer. 0: keep vanilla's attack target / the ship target (before
     * 2026-11-16: the first target stuck, since CAT hands it back to vanilla every frame).
     */
    @Volatile var retargetOutOfRange = 0f; private set
    /**
     * Flux level below which a ship with an enemy in its guns' reach doesn't vent (venting stops its guns); out of
     * contact minVentLevel alone applies. 0: off (minVentLevel everywhere).
     */
    @Volatile var ventLevelInContact = 0f; private set
    /**
     * No vent shorter than this (game seconds: flux / vent rate). A vent under the engine's minVentTimeForWeaponReload
     * (2 s) gets no reload out of it, so short vents only cost firing time. 0: off.
     */
    @Volatile var minVentSeconds = 0f; private set
    /** fleetPlan = 2 (the commit plan, [CommitPlanner]): fleet forecasts per batch at most (bisection rounds). */
    @Volatile var commitRounds = 0f; private set
    /** The commit plan's bisection stops when a bracket is narrower than this (seconds). */
    @Volatile var commitResolution = 0f; private set
    /** Hull lost (share of current hull) that sends a ship back in the commit plan, like an overload. */
    @Volatile var commitHullLoss = 0f; private set
    /** Hull lost while venting (share of current hull, at least 1 point) that makes a vent unsafe. */
    @Volatile var commitVentHull = 0f; private set
    /** Armor lost while venting (share of the armor rating, at least 1 point) that makes a vent unsafe. */
    @Volatile var commitVentArmor = 0f; private set
    /** The commit plan schedules no vent shorter than this (seconds of venting at the flux it would vent). */
    @Volatile var commitMinVentSeconds = 0f; private set
    /** The fleet forecast counts missiles in flight at the snapshot on the ship they target (DEMs above all). */
    @Volatile var fleetInFlight = 0f; private set
    /** The retreat field stops falling back once every enemy ship is this many seconds (at its top speed) out of reach; 0: off. */
    @Volatile var retreatBufferSeconds = 0f; private set
    /** The fleet forecast uses systems: weapon boosts when ready, damage systems, mobility systems backing off. */
    @Volatile var fleetSystems = 0f; private set
    /** Vent only when safe on the single-ship branches (no "better than staying" vents); the user, 2026-11-16. */
    @Volatile var ventSafeOnly = 0f; private set
    /** Seconds of buffer after the vent and the shield raise in every vent-safety window (at least the config's). */
    @Volatile var ventBuffer = 0f; private set
    /** Old commit vents (for A/B): a VENT order vents at once, no single-ship check, and comes the margin early. */
    @Volatile var commitVentDirect = 0f; private set
    /** The fleet forecast targets as vanilla does: live target kept, re-picks every 2-4 s, size preference. */
    @Volatile var fleetVanillaTargets = 0f; private set
    /**
     * The fleet forecast's guns prefer each shooter's nearest hostile instead of its maneuver target. Off by default
     * (2026-11-17): vanilla's autofire prefers the ship's own target when it is in range and arc, and the traces agree.
     * When a vanilla ship's maneuver target isn't its nearest enemy, 51-72% of its gunfire lands on the maneuver
     * target and 25-42% on the nearest. That case is a backed-off or venting ship still being pressed.
     */
    @Volatile var fleetFireNearest = 0f; private set
    /** Below this hull level a retreating ship keeps its death explosion's radius from its allies. */
    @Volatile var retreatSpaceBelowHull = 0f; private set
    /** Vents judged on the fleet forecast (retreat and vent now, vanilla's default targeting), not the worst case. */
    @Volatile var ventCheckFleet = 0f; private set
    /**
     * Out of a fight (no enemy ship within either side's gun reach), a ship vents above this flux level, with no
     * minimum vent length and no Minimum Vent Flux floor: the 2 s minimum (minVentSeconds) is for ships still in a
     * fight, where a vent too short to reload costs firing time (the user, 2026-11-16). 0: off.
     */
    @Volatile var ventLevelOutOfFight = 0f; private set
    /**
     * With the fleet vent check (ventCheckFleet), the hull and armor a vent is judged on blend the fleet check's
     * (weight 1 - this) with the single-ship worst case's (weight this). Run 26 (fleet check alone): 36% of vents
     * caught out, against 5% on the worst case (the user, 2026-11-16: blend them if too many get caught out).
     */
    @Volatile var ventCheckBlend = 0f; private set
    /** Slack for the commit plan being late: this many times the batch's latency (snapshot to landing). */
    @Volatile var commitMargin = 0f; private set
    /** A ship falling back to vent rejoins after this many seconds even if it hasn't vented. */
    @Volatile var commitFallbackTimeout = 0f; private set
    /**
     * 1: before the bisection, each ship's doom check: it alone retreats now (the rest advance, the enemies on their
     * nearest). Still in trouble: doomed, it retreats now, no bisection. 0: off.
     */
    @Volatile var commitDoomCheck = 0f; private set
    /**
     * 1: the commit plan's fleet forecasts run the vanilla-mimic sim ([VanillaSim], docs/vanilla-sim-plan.md) in place
     * of [FleetSim]: enemies decide, move, fire and take hits step by step as vanilla's AI does. 0: [FleetSim].
     */
    @Volatile var fleetVanilla = 0f; private set
    /**
     * 1: greedy vents (the user, 2026-11-17). A ship vents when the forecast has it losing less over the horizon by
     * venting now than by flying the plan: the vent check (everyone firing) against the plan's final forecast,
     * hull x [hullWeight] + armor. It overrides the safety limits, not the blockers or the minimum vent length.
     */
    @Volatile var ventGreedy = 0f; private set
    /**
     * 1: advancing ships keep out of each other's way (the user, 2026-11-17: "a basic let's not collide or block each
     * other"): a sideways strafe on top of vanilla's when an ally or wreck is in the path to the target, an ally is
     * too close and closing, or the ship sits in an ally's line of fire (MoveController.advanceSpacing).
     */
    @Volatile var advanceSpacing = 0f; private set
    /**
     * Greedy vents only at or above this hull level, and only when the vent-now forecast loses less than
     * [ventGreedyMaxLoss] of the ship's current hull by the vent's end (docs/greedy-vent-misses.md, run 33: greedy vents
     * by damaged ships and by ships the forecast saw dying were most of the 175k hull lost and 27 deaths).
     */
    @Volatile var ventGreedyMinHull = 0f; private set
    @Volatile var ventGreedyMaxLoss = 0f; private set
    /**
     * 1: while backing off, CAT keeps the shield up (KEEP_SHIELDS_ON, DO_NOT_USE_SHIELDS cleared, raised if off)
     * unless it is flickering it itself, venting, overloaded or phased (docs/run34-analysis.md: vanilla's shield AI
     * dropped it at high flux during back-offs, about 23% of CAT's net damage).
     */
    @Volatile var backOffShields = 0f; private set
    /**
     * 1: at flux >= [highFluxMark] the commit plan compares three ways through the horizon for each CAT ship (the
     * user, 2026-11-17, with shields forced on in back-offs): shield on (the plan's own forecast), a shield-drop cycle
     * (down above [shieldDropAbove] flux, up below [shieldRaiseBelow]: armor tanks while hard flux drains) and venting
     * now; the cheapest (hull x hullWeight + armor) is what the ship does (ShieldController, VentController).
     */
    @Volatile var highFluxDefense = 0f; private set
    @Volatile var highFluxMark = 0f; private set
    @Volatile var shieldDropAbove = 0f; private set
    @Volatile var shieldRaiseBelow = 0f; private set
    /** The drop cycle's opening drop lasts at least this long (the user, 2026-11-17: raise again below 0.8). */
    @Volatile var shieldDropMinSeconds = 0f; private set
    /**
     * 1: the commit plan's trade rule. Shields are free (only an overload is trouble), hull is never traded
     * ([commitHullLoss], near zero), and armor must trade: trouble once a ship has lost more armor than it has dealt
     * ([CommitPlanner.dealt]: armor stripped, hull and kills, its credited share), plus [commitArmorSlack] of its
     * armor rating. 0: overload or
     * hull loss only.
     */
    @Volatile var commitTrade = 0f; private set
    @Volatile var commitArmorSlack = 0f; private set
    /** 1: ships the commit plan has advancing still vent when the vent rule finds it safe; 0: they never vent. */
    @Volatile var commitVentAdvance = 0f; private set
    /**
     * 1: a retreating ship climbs [RetreatField] (out of the enemies' reach, behind its allies), in the fleet
     * forecast and in the game; 0: straight away from its target.
     */
    @Volatile var fieldRetreat = 0f; private set

    /**
     * 1: advance or hold by the fleet plan ([FleetPlanner]: one-flip local search over the CAT ships' advance/hold
     * choices, scored on the whole fleet), in place of each ship's own trade test; the danger call still decides
     * whether it's safe. Needs [fleetForecast]. 2: the commit plan ([CommitPlanner]): every ship advances, and the
     * fleet forecast bisects when each must turn back and where on the way back it vents.
     */
    @Volatile var fleetPlan = 0f; private set
    /** fleetPlan 1: the advance/hold plan search. */
    fun planSearch() = fleetPlan >= 0.5f && fleetPlan < 1.5f && fleetForecast >= 0.5f
    /** fleetPlan 2: the commit plan. */
    fun commitPlan() = fleetPlan >= 1.5f && fleetForecast >= 0.5f
    /** How much the fleet's own armor and hull loss counts against the enemies' in the plan's score. */
    @Volatile var fleetPlanOwnWeight = 0f; private set
    /** A flip must raise the plan's score by more than this (cost units: hull x hullWeight + armor). */
    @Volatile var fleetPlanMargin = 0f; private set
    /** A ship's group in the plan search: its side's ships within this range of it, moved together. */
    @Volatile var fleetPlanGroupRange = 0f; private set
    /**
     * The plan's score: 1, each ship's share of its effective HP lost (shield HP from its free flux, armor, hull) times
     * its fleet points; 0, armor and hull lost in the cost unit (no shields, margin [fleetPlanMargin]).
     */
    @Volatile var fleetPlanScore = 0f; private set
    /** The margin with [fleetPlanScore] 1, in fleet points killed (0.2 = a fifth of a 1-point ship, 2% of a 10). */
    @Volatile var fleetPlanMarginKill = 0f; private set
    /**
     * 1: a ship the plan tells to hold holds where it is (the plain HOLD option), as the plan's forecast has it; 0:
     * it flies the standoff, just outside every enemy's reach, as HOLD does without the plan.
     */
    @Volatile var fleetPlanHoldInPlace = 0f; private set
    /** Seconds a ship's plan choice stays put after a move changed it (against the plan flipping back and forth). */
    @Volatile var fleetPlanLock = 0f; private set
    /** Read by nothing since v3.5 (v3 is the only AI); kept until the settings cleanup so runs passing ai=3 still parse. */
    @Volatile var ai = 0f; private set
    /** v3 M0 test: 1 forces every v3 ship's shield on (except overloaded or venting), to prove the override holds. */
    @Volatile var v3ForceShields = 0f; private set
    /** v3: 1 the frame AI flies the ship with the shared steering (M1); 0 vanilla moves it (M0's pass-through). */
    @Volatile var v3Move = 0f; private set
    /** v3: retreat once the planner's safe retreat time is less than this many seconds away (§8). */
    @Volatile var v3Buffer = 0f; private set
    /** v3: a shieldless ship is in trouble once it has lost more than this x what it dealt (+ slack, §7.3). */
    @Volatile var v3TradeRatio = 0f; private set
    /** v3: the trade rule's slack, as a share of the ship's own worth. */
    @Volatile var v3TradeSlack = 0f; private set
    /**
     * v3: most sims per snapshot (§7.2). 24 since 2026-11-19 (12 before): the budget study (agents/cluster t2, n65 + n66
     * against a 96-sim reference) had agreement on the flown branch 98.4 / 99.4 / 99.8 % and mean regret 97 / 17 / 3 at
     * 12 / 24 / 48, branches settled 77 / 93 / 99 %, flattening past ~24; the sims got ~3.3x faster the same day
     * (agents/speed), so 24 now costs less than 12 did.
     */
    @Volatile var v3MaxSims = 0f; private set
    /** v3: seconds a retreat-search result stays valid (§7.1). */
    @Volatile var v3Evidence = 0f; private set
    /** v3: a vent test fails once the vent loses more than this share of the armor rating (§7.2). */
    @Volatile var v3VentArmor = 0f; private set
    /** v3: 1 the frame AI owns venting (vanilla's vent commands are blocked; M3); 0 vanilla vents. */
    @Volatile var v3Vent = 0f; private set
    /** v3: 1 the frame AI owns the shield's on/off on instant threats (M4); 0 vanilla's shield AI. */
    @Volatile var v3Shields = 0f; private set
    /** v3: 1 the frame AI turns the ship to the steering's facing (its target); 0 vanilla keeps the facing. */
    @Volatile var v3Facing = 0f; private set
    /**
     * v3: 1 greedy vents (the user, 2026-11-18): the retreat search runs two branches per ship with flux to vent, hold
     * and vent now ([org.starficz.combataitweaks.sim.v3.Search]); a ship vents when its vent branch, at its own safe
     * retreat time, ends the horizon with less armor + hull lost than its hold branch. The frame AI's threat veto
     * doesn't apply to those (they are vents under fire by design). 0: hold branch only (safe vents only).
     */
    @Volatile var v3GreedyVent = 0f; private set
    /** v3: 1 the search's drop branch (shield up with vanilla's overload-avoidance drop); 0 hold and vent only. */
    @Volatile var v3DropBranch = 0f; private set
    /**
     * v3: sims run at once per round of the branch search and for the verification sims (the planner thread plus
     * workers); 1 runs them one after another on the planner thread. The decisions don't depend on it, only latency.
     */
    @Volatile var v3Workers = 0f; private set
    /** v3: most verification sims per snapshot (a branch switch is published only after one confirms it). */
    @Volatile var v3VerifySims = 0f; private set
    /** v3: CAT ships within this of each other (single linkage) are one cluster for the verification's score. */
    @Volatile var v3ClusterRange = 0f; private set
    /** v3: a venting ship retreats until the vent and its shield's unfold are over (the frame AI; the sim assumes it). */
    @Volatile var v3VentRetreat = 0f; private set
    /**
     * v3 (the user, 2026-11-19: "the goal is winning fights"): 1 the search scores a plan by each ship's net value,
     * dealt less its own cost ([org.starficz.combataitweaks.sim.v3.Judge.net]): the best branch and the verification's
     * cluster test maximise damage dealt as well as minimise damage taken. 0: armor + hull lost alone (before 2026-11-19).
     * Retreat times still come from the trouble rules either way.
     */
    @Volatile var v3NetScore = 0f; private set
    /**
     * v3 net value: cost per point of armor lost. The user: "armor is a resource" (spend it to deal damage), but trades
     * should be at least even against enemy armor (2026-11-19, after 0.5 "feels like it's throwing it away"): 1, the
     * credit for a point of enemy armor (both in the worst region's armor-rating units).
     */
    @Volatile var v3ArmorCost = 0f; private set
    /**
     * v3 net value: cost per point of hull lost, at full hull. The user: "really penalize our ships losing hull ...
     * hull should be a buffer": several times a point dealt.
     */
    @Volatile var v3HullCost = 0f; private set
    /**
     * v3 net value: the hull cost rises by this x the hull level missing (a buffer running out): 1 makes the last
     * point of hull cost twice the first ([org.starficz.combataitweaks.sim.v3.Judge.hullCost]); 0 a flat cost.
     */
    @Volatile var v3HullRamp = 0f; private set
    /**
     * v3 net value: dying within the horizon costs this x the ship's worth (max hull x 3 + armor) on top of the hull.
     * The user: "the player cares about ships not dying way more" (an enemy's death credits 1 x its worth).
     */
    @Volatile var v3DeathCost = 0f; private set
    /**
     * v3: 1 each CAT ship flies a target rule (closest, vulnerable, quick kill, focus;
     * [org.starficz.combataitweaks.sim.v3.TargetRule]) the search changes one move at a time when the cluster's net
     * value gains by a margin; 0 every ship flies at its closest enemy (before 2026-11-19).
     */
    @Volatile var v3TargetRules = 0f; private set
    /** v3: most target-rule test sims per snapshot (run with the verification's sims; fewer when workers are busy). */
    @Volatile var v3RuleSims = 0f; private set
    /**
     * v3: 1 an advancing ship near its hold range strafes around its target along the range ring (Steer.strafeGoal);
     * 0 it stops on the ring (before 2026-11-19: n61 ships stood still for 0.2-1.5 s at range).
     */
    @Volatile var v3Strafe = 0f; private set
    /**
     * v3 net value: 1 a CAT ship that overloads within the horizon pays for the part of the overload past the horizon's
     * end ([org.starficz.combataitweaks.sim.v3.Judge.overloadCost]): the sim sees the overload's first seconds, not the
     * rest (overloads last ~7 s, up to 15; at the planner's decision 2-8 s ahead only 45 % of the overload's seconds
     * fall inside the 10 s horizon, n63 + n64, agents/ovlfix calib2.py), so holding into an overload scored as cheap as
     * not overloading. 0: no overload cost (before 2026-11-19).
     */
    /**
     * v3 frame: 1 a CAT ship whose real flux rose over the last [v3FluxTripWindow] s by more than [v3FluxTripExcess] of
     * max flux above what its flown plan predicted, at [v3FluxTripFloor] flux or more, drops its shield for
     * [v3FluxTripDrop] s (no new trip for [v3FluxTripRearm] s after): a safety net for fire the forecast can't see
     * (salvos and wings launched after the snapshot, under-forecast guns). Measured on n63/n64 traces (agents/fluxtrip):
     * W 2 s, X 0.2, floor 0.7 caught 23 of 44 / 21 of 51 overloads with a median 1.6 s lead, 0.23-0.38 false alarms per
     * shield-up ship-minute; as a ~2 s drop the false alarms cost about a quarter to a half of the overload damage
     * caught (as a vent or retreat they'd cost more than they save). The user chose that setting, 2026-11-19.
     * 0: off. The sim doesn't model it (it reacts to what the sim got wrong).
     * Default 0 since n66 (the user, 2026-11-19): in the game 12 % of trips came before an overload (offline 28-38 %),
     * 0.57 false alarms per shield-up ship-minute; the false alarms took ~35k extra armor + hull, mostly missile salvos
     * landing on the dropped shield, and the overloads it caught were only delayed (agents/vent66).
     */
    @Volatile var v3FluxTrip = 0f; private set
    @Volatile var v3FluxTripWindow = 0f; private set
    @Volatile var v3FluxTripExcess = 0f; private set
    @Volatile var v3FluxTripFloor = 0f; private set
    @Volatile var v3FluxTripDrop = 0f; private set
    @Volatile var v3FluxTripRearm = 0f; private set
    /**
     * v3: 1 a CAT ship's death within the horizon counts as trouble for its retreat search ([org.starficz.combataitweaks
     * .sim.v3.Judge.trouble]), so a try in which it dies isn't validated as safe; 0 only overloads / the flux margin /
     * the shieldless trade rule (before 2026-11-19; the user approved the change after agents/cluster t1b).
     */
    @Volatile var v3DeathTrouble = 0f; private set
    @Volatile var v3OverloadCost = 0f; private set
    /**
     * v3 overload cost: armor + hull lost per overloaded second past the horizon, per raw damage a second landing on
     * the ship in the 2 s before the overload. n63 + n64 (56 overloads the published plan saw 2-8 s ahead): 31,400 real
     * armor + hull lost past the horizon against 0.178 x pre-overload raw x tail seconds = 45,800, so 0.178 x
     * 31,400 / 45,800 = 0.12 (the overloaded ships' loss over their whole overload was 0.18 per raw/s before: their
     * enemies' fire falls off as they back away, 1,110 raw/s before vs 440 during).
     */
    @Volatile var v3OverloadExposure = 0f; private set
    /** v3 overload cost: the share of that loss that is hull (the rest armor): 0.62 of n63 + n64's overloaded loss. */
    @Volatile var v3OverloadHullShare = 0f; private set
    /**
     * v3 overload cost: the fire lost past the horizon, as this x the ship's dealt per second not overloaded in the
     * horizon (an overloaded ship's guns are silent; the sim already charges the seconds inside the horizon).
     */
    @Volatile var v3OverloadFire = 0f; private set
    /**
     * v3 (the user's design, 2026-11-19): 1 after the search, each ship marked unsaveable is re-checked on the published
     * plan's own sim (verification's base sim, this ship retreating now): no overload and no event-margin trouble there
     * clears the mark ([org.starficz.combataitweaks.sim.v3.Search.verify]); 0 the mark from any search sim stands.
     */
    @Volatile var v3FinalUCheck = 0f; private set
    /**
     * v3 (the user's design, 2026-11-19; docs/v3-design.md §14 "Branch search: one deviation per cluster"): 1 in each
     * search sim at most one ship per cluster of CAT ships ([v3ClusterRange]) flies a branch other than its chosen one,
     * rotated, and a ship's branch records and retreat brackets read only sims where its cluster-mates flew their chosen
     * branches ([org.starficz.combataitweaks.sim.v3.Search]); 0 the round-robin before it (in sim j ship i flies branch
     * (i + j) mod its branch count, so about half the fleet flies a branch it doesn't fly: n66 seed 1's enforcer scored
     * "dead" on its flown drop branch from one such sim while all five sims of the plan showed it untouched).
     */
    @Volatile var v3ClusterSearch = 0f; private set
    /**
     * v3 (the user, 2026-11-19: "it should prob be centered around enemies and not allies"; docs/v3-design.md §14
     * "Fight clusters"): 1 the branch search's deviation clusters ([v3ClusterSearch]) are CAT ships sharing an enemy
     * they can reach or that can reach them within [v3FightTime] s of closing
     * ([org.starficz.combataitweaks.sim.v3.Search.fightClusters]); 2 verification packs and scores its switches by them
     * too; 0 CAT ships within [v3ClusterRange] of each other (before).
     */
    @Volatile var v3FightClusters = 0f; private set
    /** v3 fight clusters: the seconds of closing (both ships at top speed) added to the longer reach. */
    @Volatile var v3FightTime = 0f; private set
    /** v3 fight clusters: 1 reach is the guns' (no missiles), as a carrier's wing range; 0 any weapon's. */
    @Volatile var v3FightGuns = 0f; private set
    /**
     * v3 ([v3ClusterSearch]): 1 the branch search's deviations go by the coupling graph
     * ([org.starficz.combataitweaks.sim.v3.Search.couplings]): in a sim no two deviating ships share an enemy (their
     * fights, [v3FightTime], [v3FightGuns]), and a result is clean when no deviator shares one with the ship; 0 by
     * clusters ([v3FightClusters]).
     */
    @Volatile var v3DevCoupling = 0f; private set
    /**
     * v3 ([v3ClusterSearch]): 1 in the branch search's deviation sims the ships not deviating fly their published
     * retreat times, so a deviation is judged against the plan (each round's first sim still carries the retreat
     * bisection); 0 they fly their round's bisection try, as in the round's first sim.
     */
    @Volatile var v3DevPublished = 0f; private set

    /** The worst-case weight for an officer personality id (timid, cautious, steady, aggressive, reckless). */
    fun worstCaseWeight(personality: String?): Float = when (personality) {
        "timid" -> worstCaseTimid
        "cautious" -> worstCaseCautious
        "aggressive" -> worstCaseAggressive
        "reckless" -> worstCaseReckless
        else -> worstCaseSteady
    }

    init {
        reset()
    }

    /** Back to the launch values: what CAT ships with, or `-Dcat.tune.<name>` where given. */
    fun reset() {
        for ((name, shipped) in SHIPPED) set(name, System.getProperty("cat.tune.$name")?.toFloatOrNull() ?: shipped)
    }

    /** Sets one value by name; false for an unknown name (nothing changes). */
    fun set(name: String, value: Float): Boolean {
        when (name) {
            "horizon" -> horizon = value
            "reactionTime" -> reactionTime = value
            "hullWeight" -> hullWeight = value
            "systemGain" -> systemGain = value
            "systemMinSaving" -> systemMinSaving = value
            "defenseBuffer" -> defenseBuffer = value
            "minVentLevel" -> minVentLevel = value
            "maxArmorDamageLevelToVent" -> maxArmorDamageLevelToVent = value
            "maxHullDamageLevelToVent" -> maxHullDamageLevelToVent = value
            "stopVentingBelowHullLevel" -> stopVentingBelowHullLevel = value
            "maxFluxLevelRaiseToHarass" -> maxFluxLevelRaiseToHarass = value
            "reengageIfFluxDropsBelowLevel" -> reengageIfFluxDropsBelowLevel = value
            "forceAdvanceIfFluxBelowLevel" -> forceAdvanceIfFluxBelowLevel = value
            "backoffIfFluxAboveLevel" -> backoffIfFluxAboveLevel = value
            "backoffIfHardfluxAboveLevel" -> backoffIfHardfluxAboveLevel = value
            "advanceNeedsTrade" -> advanceNeedsTrade = value
            "advanceNeedsFlux" -> advanceNeedsFlux = value
            "maxHullDamageLevelToMove" -> maxHullDamageLevelToMove = value
            "fleetForecast" -> fleetForecast = value
            "worstCaseTimid" -> worstCaseTimid = value
            "worstCaseCautious" -> worstCaseCautious = value
            "worstCaseSteady" -> worstCaseSteady = value
            "worstCaseAggressive" -> worstCaseAggressive = value
            "worstCaseReckless" -> worstCaseReckless = value
            "retargetOutOfRange" -> retargetOutOfRange = value
            "ventLevelInContact" -> ventLevelInContact = value
            "minVentSeconds" -> minVentSeconds = value
            "commitRounds" -> commitRounds = value
            "commitResolution" -> commitResolution = value
            "commitHullLoss" -> commitHullLoss = value
            "commitVentHull" -> commitVentHull = value
            "commitVentArmor" -> commitVentArmor = value
            "commitMinVentSeconds" -> commitMinVentSeconds = value
            "fleetInFlight" -> fleetInFlight = value
            "retreatBufferSeconds" -> retreatBufferSeconds = value
            "fleetSystems" -> fleetSystems = value
            "ventSafeOnly" -> ventSafeOnly = value
            "ventBuffer" -> ventBuffer = value
            "commitVentDirect" -> commitVentDirect = value
            "fleetVanillaTargets" -> fleetVanillaTargets = value
            "fleetFireNearest" -> fleetFireNearest = value
            "retreatSpaceBelowHull" -> retreatSpaceBelowHull = value
            "ventCheckFleet" -> ventCheckFleet = value
            "ventLevelOutOfFight" -> ventLevelOutOfFight = value
            "ventCheckBlend" -> ventCheckBlend = value
            "commitMargin" -> commitMargin = value
            "commitFallbackTimeout" -> commitFallbackTimeout = value
            "commitDoomCheck" -> commitDoomCheck = value
            "fleetVanilla" -> fleetVanilla = value
            "ventGreedy" -> ventGreedy = value
            "advanceSpacing" -> advanceSpacing = value
            "ventGreedyMinHull" -> ventGreedyMinHull = value
            "ventGreedyMaxLoss" -> ventGreedyMaxLoss = value
            "backOffShields" -> backOffShields = value
            "highFluxDefense" -> highFluxDefense = value
            "highFluxMark" -> highFluxMark = value
            "shieldDropAbove" -> shieldDropAbove = value
            "shieldRaiseBelow" -> shieldRaiseBelow = value
            "shieldDropMinSeconds" -> shieldDropMinSeconds = value
            "commitTrade" -> commitTrade = value
            "commitArmorSlack" -> commitArmorSlack = value
            "commitVentAdvance" -> commitVentAdvance = value
            "fieldRetreat" -> fieldRetreat = value
            "fleetPlan" -> fleetPlan = value
            "fleetPlanOwnWeight" -> fleetPlanOwnWeight = value
            "fleetPlanMargin" -> fleetPlanMargin = value
            "fleetPlanGroupRange" -> fleetPlanGroupRange = value
            "fleetPlanScore" -> fleetPlanScore = value
            "fleetPlanMarginKill" -> fleetPlanMarginKill = value
            "fleetPlanHoldInPlace" -> fleetPlanHoldInPlace = value
            "fleetPlanLock" -> fleetPlanLock = value
            "ai" -> ai = value
            "v3ForceShields" -> v3ForceShields = value
            "v3Move" -> v3Move = value
            "v3Buffer" -> v3Buffer = value
            "v3TradeRatio" -> v3TradeRatio = value
            "v3TradeSlack" -> v3TradeSlack = value
            "v3MaxSims" -> v3MaxSims = value
            "v3Evidence" -> v3Evidence = value
            "v3VentArmor" -> v3VentArmor = value
            "v3Vent" -> v3Vent = value
            "v3Shields" -> v3Shields = value
            "v3Facing" -> v3Facing = value
            "v3GreedyVent" -> v3GreedyVent = value
            "v3DropBranch" -> v3DropBranch = value
            "v3Workers" -> v3Workers = value
            "v3VerifySims" -> v3VerifySims = value
            "v3ClusterRange" -> v3ClusterRange = value
            "v3VentRetreat" -> v3VentRetreat = value
            "v3NetScore" -> v3NetScore = value
            "v3ArmorCost" -> v3ArmorCost = value
            "v3HullCost" -> v3HullCost = value
            "v3HullRamp" -> v3HullRamp = value
            "v3DeathCost" -> v3DeathCost = value
            "v3TargetRules" -> v3TargetRules = value
            "v3RuleSims" -> v3RuleSims = value
            "v3Strafe" -> v3Strafe = value
            "v3FluxTrip" -> v3FluxTrip = value
            "v3FluxTripWindow" -> v3FluxTripWindow = value
            "v3FluxTripExcess" -> v3FluxTripExcess = value
            "v3FluxTripFloor" -> v3FluxTripFloor = value
            "v3FluxTripDrop" -> v3FluxTripDrop = value
            "v3FluxTripRearm" -> v3FluxTripRearm = value
            "v3DeathTrouble" -> v3DeathTrouble = value
            "v3OverloadCost" -> v3OverloadCost = value
            "v3OverloadExposure" -> v3OverloadExposure = value
            "v3OverloadHullShare" -> v3OverloadHullShare = value
            "v3OverloadFire" -> v3OverloadFire = value
            "v3FinalUCheck" -> v3FinalUCheck = value
            "v3ClusterSearch" -> v3ClusterSearch = value
            "v3FightClusters" -> v3FightClusters = value
            "v3FightTime" -> v3FightTime = value
            "v3FightGuns" -> v3FightGuns = value
            "v3DevCoupling" -> v3DevCoupling = value
            "v3DevPublished" -> v3DevPublished = value
            else -> return false
        }
        return true
    }

    /**
     * [reset], then the space-separated `name=value` pairs in [settings] on top (the tuneserver's job settings).
     * Returns the names it did not know or could not read; those change nothing.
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

    /** Every setting with its value, for the run's log. */
    fun describe(): String = listOf(
        "horizon" to horizon, "reactionTime" to reactionTime, "hullWeight" to hullWeight, "systemGain" to systemGain,
        "systemMinSaving" to systemMinSaving, "defenseBuffer" to defenseBuffer, "minVentLevel" to minVentLevel,
        "maxArmorDamageLevelToVent" to maxArmorDamageLevelToVent, "maxHullDamageLevelToVent" to maxHullDamageLevelToVent,
        "stopVentingBelowHullLevel" to stopVentingBelowHullLevel, "maxFluxLevelRaiseToHarass" to maxFluxLevelRaiseToHarass,
        "reengageIfFluxDropsBelowLevel" to reengageIfFluxDropsBelowLevel,
        "forceAdvanceIfFluxBelowLevel" to forceAdvanceIfFluxBelowLevel, "backoffIfFluxAboveLevel" to backoffIfFluxAboveLevel,
        "backoffIfHardfluxAboveLevel" to backoffIfHardfluxAboveLevel,
        "advanceNeedsTrade" to advanceNeedsTrade, "advanceNeedsFlux" to advanceNeedsFlux,
        "maxHullDamageLevelToMove" to maxHullDamageLevelToMove, "fleetForecast" to fleetForecast,
        "worstCaseTimid" to worstCaseTimid, "worstCaseCautious" to worstCaseCautious, "worstCaseSteady" to worstCaseSteady,
        "worstCaseAggressive" to worstCaseAggressive, "worstCaseReckless" to worstCaseReckless,
        "retargetOutOfRange" to retargetOutOfRange, "ventLevelInContact" to ventLevelInContact, "minVentSeconds" to minVentSeconds,
        "commitRounds" to commitRounds, "commitResolution" to commitResolution, "commitHullLoss" to commitHullLoss,
        "commitVentHull" to commitVentHull, "commitVentArmor" to commitVentArmor,
        "commitMinVentSeconds" to commitMinVentSeconds, "fleetInFlight" to fleetInFlight, "retreatBufferSeconds" to retreatBufferSeconds,
        "fleetSystems" to fleetSystems, "ventSafeOnly" to ventSafeOnly, "ventBuffer" to ventBuffer,
        "commitVentDirect" to commitVentDirect, "fleetVanillaTargets" to fleetVanillaTargets,
        "fleetFireNearest" to fleetFireNearest, "retreatSpaceBelowHull" to retreatSpaceBelowHull,
        "ventCheckFleet" to ventCheckFleet, "ventLevelOutOfFight" to ventLevelOutOfFight,
        "ventCheckBlend" to ventCheckBlend, "commitMargin" to commitMargin, "commitFallbackTimeout" to commitFallbackTimeout,
        "commitDoomCheck" to commitDoomCheck, "fleetVanilla" to fleetVanilla, "ventGreedy" to ventGreedy, "advanceSpacing" to advanceSpacing, "ventGreedyMinHull" to ventGreedyMinHull,
        "ventGreedyMaxLoss" to ventGreedyMaxLoss, "backOffShields" to backOffShields,
        "highFluxDefense" to highFluxDefense, "highFluxMark" to highFluxMark, "shieldDropAbove" to shieldDropAbove,
        "shieldRaiseBelow" to shieldRaiseBelow, "shieldDropMinSeconds" to shieldDropMinSeconds, "commitTrade" to commitTrade, "commitArmorSlack" to commitArmorSlack,
        "commitVentAdvance" to commitVentAdvance, "fieldRetreat" to fieldRetreat, "fleetPlan" to fleetPlan,
        "fleetPlanOwnWeight" to fleetPlanOwnWeight, "fleetPlanMargin" to fleetPlanMargin,
        "fleetPlanGroupRange" to fleetPlanGroupRange, "fleetPlanScore" to fleetPlanScore,
        "fleetPlanMarginKill" to fleetPlanMarginKill, "fleetPlanHoldInPlace" to fleetPlanHoldInPlace,
        "fleetPlanLock" to fleetPlanLock, "ai" to ai, "v3ForceShields" to v3ForceShields, "v3Move" to v3Move, "v3Buffer" to v3Buffer, "v3TradeRatio" to v3TradeRatio, "v3TradeSlack" to v3TradeSlack, "v3MaxSims" to v3MaxSims, "v3Evidence" to v3Evidence, "v3VentArmor" to v3VentArmor, "v3Vent" to v3Vent, "v3Shields" to v3Shields, "v3Facing" to v3Facing, "v3GreedyVent" to v3GreedyVent, "v3DropBranch" to v3DropBranch, "v3Workers" to v3Workers, "v3VerifySims" to v3VerifySims, "v3ClusterRange" to v3ClusterRange, "v3VentRetreat" to v3VentRetreat,
        "v3NetScore" to v3NetScore, "v3ArmorCost" to v3ArmorCost, "v3HullCost" to v3HullCost, "v3HullRamp" to v3HullRamp,
        "v3DeathCost" to v3DeathCost, "v3TargetRules" to v3TargetRules, "v3RuleSims" to v3RuleSims, "v3Strafe" to v3Strafe,
        "v3FluxTrip" to v3FluxTrip, "v3FluxTripWindow" to v3FluxTripWindow, "v3FluxTripExcess" to v3FluxTripExcess,
        "v3FluxTripFloor" to v3FluxTripFloor, "v3FluxTripDrop" to v3FluxTripDrop, "v3FluxTripRearm" to v3FluxTripRearm, "v3DeathTrouble" to v3DeathTrouble, "v3OverloadCost" to v3OverloadCost, "v3OverloadExposure" to v3OverloadExposure,
        "v3OverloadHullShare" to v3OverloadHullShare, "v3OverloadFire" to v3OverloadFire, "v3FinalUCheck" to v3FinalUCheck,
        "v3ClusterSearch" to v3ClusterSearch, "v3FightClusters" to v3FightClusters, "v3FightTime" to v3FightTime, "v3FightGuns" to v3FightGuns, "v3DevCoupling" to v3DevCoupling,
        "v3DevPublished" to v3DevPublished,
    ).joinToString(" ") { (k, v) -> "$k=$v" }
}
