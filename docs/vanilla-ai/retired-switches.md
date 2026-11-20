# Retired vanilla-sim switches (v3.5)

Until v3.5 `VanillaSimParams` held these A/B switches for the vanilla-mimic sim. Each was settled at the value
below (the planner's: `friendlyFireHold` on, `threatEval` and `catShieldRule` off, the rest on); phase 3 made that
value plain code and deleted the other side (v3.5 decision 4). Their notes are kept here as evidence for the
vanilla audit (docs/v3.5-refactor-plan.md §5b); the code is in git before commit `v3.5 phase 3`.

| Switch | Kept | Note |
|---|---|---|
| `badTargetBackOff` | true | A target that isn't the exposed, facing enemy puts the strafe in back-off mode (decisions.md §2.1, §4.4). |
| `ventModule` | true | The vent module: ships vent when safe (decisions.md §5.1). |
| `repickInStrafe` | true | Re-pick the target inside a strafe every 0.5-1 s (decisions.md §1.2). |
| `shieldAi` | true | Vanilla's shield AI: threat-gated, omni drop at high flux, front can't raise above 0.8 (shields.md). |
| `safeVentHold` | true | The safe-vent hold just outside the target's reach (decisions.md §4.5). |
| `shieldCovers` | true | A second threat the shield can't cover blocks the approach and backs off (movement.md §4.3). |
| `aheadOfFriends` | true | Steady, cautious and timid ships back off when too far ahead of their friends (decisions.md §4.2). |
| `shipMissileAI` | true | Missiles that can't go on autofire (STRIKE, or 20 rounds or fewer) are fired by the ship AI's attack module: one group at a time, held while the target's shield can soak them, etc. (docs/vanilla-ai/missile-fire.md). |
| `phaseAi` | true | Phase cloaks run vanilla's phase AI (shields.md §4, simplified): phased ships take no hits and can't fire. |
| `shotsInFlight` | true | Projectiles already in flight at the snapshot fly on and hit the first hostile ship in their path. |
| `friendlyFireHold` | true (the planner ran it on; the class default was false) | Ships hold projectile fire when an ally is near the line to the target (gunnery.md §6, simplified: ship centres, no burst term, shields assumed up). Off by default (the current AI's forecasts); v3 turns it on. |
| `manualGuns` | true | The ship AI's attack module fires one gun group by hand when the autofire discipline has switched it off (missile-fire.md §0.2, §2, §5, §6): the switched-off guns keep firing at the ship target while the flux efficiency vote passes and own flux is under 0.97 (n40: without it the sim's Eagle landed ~40% of the real fire on a Sunder and the overload wasn't predicted). |
| `vanillaAutofire` | true | The autofire discipline's full vanilla rule (hard-flux mode, flux slope; [FireDiscipline]). |
| `missileAnyTarget` | true | Ship-AI missiles pick their (group, target) pair among every enemy in range, as vanilla; false: own target only. |
| `firstPickLive` | true | A vanilla ship's first pick in a sim takes its captured live target (false: the old behaviour, never). |
| `modelZeroFluxBoost` | true | The zero-flux boost comes and goes with each ship's flux (false: as captured, all horizon). |
| `stickyRetreat` | true | The strafe's sticky retreat, rule (c) of fluxDisadv (StrafeTargetManeuverV2:931-940). |
| `burnVetoes` | true | The burn drive's enemy-cone, missile-arc and surrounded vetoes (systems.md §9.2). |
| `modelDisplacer` | true | The phase displacer's own model (charges, delay, vanilla's use rules) instead of the hint model's hops. |
| `captureBackingOff` | true | Start backing off from the captured BACKING_OFF flag (false: the old start, never backing off). |
| `phaseDilation` | true | A phase ship's time mult follows its cloak (false: the captured time mult all horizon). |
| `chasingFar` | true | The burn drive's surround test skipped while chasing beyond MANEUVER_RANGE_FROM_TARGET + 100 (A.java:939-984). |
| `burnRules` | true | The burn drive toggle's own activation rules (A.java:375-605) instead of the shared dash rule. |
| `microburnRules` | true | The microburn's own activation rules (systems.md §8, _c78.java) instead of the shared dash rule. |
| `dashFfDanger` | true | The burn drives' friendly-fire danger veto (N.java:404-506: an ally near the dash path, by its speed). |
| `missileVentVeto` | true | No vent while a dangerous hostile missile arrives within the vent time (A.java:100-109). |
| `missileShieldRaise` | true | The shield AI raises for a missile flying at the ship due within its raise time + 1 s. |
| `downStopsSystem` | true | Venting / overloaded stops an active mobility system (straight to charge-down). |
| `stripCapturedSystem` | true | Older snapshots: divide a mobility system's effect out of the engine stats captured with it on. |
| `cornerCheese` | true | The engine's corner-cheese stand-off, captured, kept all horizon. |
| `modelDamper` | true | The damper field: vanilla's use rules and its effect (systems.md §3). |
| `catShadowHeading` | true | CAT ships' system AI reads vanilla's strafe's wished heading / facing (its shadow), not CAT's steering. |
| `empAI` | true | The EMP emitter on vanilla's EMP AI triggers, flux cost and no-firing (systems.md §4). |
| `displacerPursuing` | true | The displacer's chase hop takes vanilla's PURSUING (the pursuit maneuver), not a backing-off target. |
| `ventCloseTime` | true | The vent's danger scan also counts an enemy reaching the inner ring before the vent ends. |
| `vanillaOmniAim` | true | Omni shields aim like vanilla's (threat-weighted primary, lean, turn rate) instead of at this step's top shooter. |
| `modelDisruptor` | true | The quantum disruptor: vanilla's AI and its 1 s overload. |
| `fleetPd` | true | Point defense fleet-wide: every ship's PD engages the missiles aimed at its side, not only at itself. |
| `droneStrikeMissileFilter` | true | The drone strike's missile term counts vanilla's dangerous missiles, not every missile within 1,500. |
| `missileFfHold` | true | The friendly-fire hold covers guided missiles that can hit allies, not only projectiles. |
| `spreadHits` | true | Armor hits from one direction spread over lanes across the hull, not one cell per ray. |
| `missileCandidateCooldown` | true | The attack module's candidates: live ammo and cooldown <= 3 s (vanilla), not the captured ammo alone. |
| `threatEval` | false: the threat evaluator code deleted | Vanilla's threat evaluator for ready displacer ships: the high-threat hop and DO_NOT_VENT. Off (2026-11-19): on n56's displacer seeds it raised CAT's degraded-displacer hops from 0.37 to 1.36 per 10 s against 0.77 real (the sim's CAT ships sit closer to their enemies than the real ones, so highThreat fires more); the hull-drop clause wasn't it (1.32 without). Re-test once positions are closer to the game. |
| `threatHullDrop` | true | With [threatEval]: vanilla's "any threat and losing hull" hop clause too. |
| `fighterTargets` | true | Fighters as targets (hit points, death, refill), their PD in the fleet-wide missile defense, and blocking. |
| `retreatField` | true | CAT ships retreat on the retreat field (cover behind allies, hold beyond the buffer) as the frame AI does. |
| `emptyVentKeepsRetreat` | true | A CAT ship that starts its retreat with (almost) no flux (under Judge.NO_FLUX) keeps retreating after its planned vent (Search.ventTimes: at once, there being nothing to vent); false: the vent counts as over and it advances again after the shield's raise time. The frame AI never ends a retreat on a vent (retreat = unsaveable or retreat time within the buffer), and a zero-flux retreat is for armor or hull, which no vent fixes; the sim ship turned around ~1 s into its retreat and flew into the fire, so retreating "failed" (n60: retreating CAT ships at zero flux, sim overloads within 10 s 93 of 833 against 9 real). |
| `catShieldRule` | false: the rule deleted | CAT ships' shields as the frame AI flies them (FrameAI.shields, docs/v3-design.md §9.3): up when fire reaches the ship within its raise time + 0.3 s (queued shots, missiles, a beam on it, or an enemy with the ship in its gun reach + closing), held at least 0.5 s, else down so hard flux drains and the zero-flux boost works. False: up whenever it can be (real CAT shields are up ~45 % of the time, the sim's ~87 %). Off by default: replayed on n60 it matched the real shield time and moved positions a little closer (CAT pos error 387 -> 375, flux 0.142 -> 0.138) but hull error didn't improve (84 -> 85); see docs/v3-design.md §14 (sim CAT overloads). |
| `catShieldTargetOnly` | false: deleted with catShieldRule | With [catShieldRule]: only an enemy targeting the ship counts (worse on n60: CAT hull error 90). |
| `genericDroneStrike` | true | The drone strike (drone_strike: Tempest, Apex; known by its hints, 1200 at 400) as the generic damaging system (false: never used; a measurement switch). |
| `droneStrikeAI` | true | The drone strike on vanilla's rules (drones, flux, the DRONE_STRIKE AI) instead of the generic damaging system. |
| `shieldDrops` | true | Vanilla's overload-avoidance shield drop the sim's shield AI used to leave out (shields.md §1.4.2): take the fire on armor when the shield would overload within 1-3 s and the armor is still good. Without it the sim's enemies held their shields into overloads (n40: enemy overloads ~3x the real rate). |
| `escapeGaps` | true | The escape heading's gap search (movement.md §4.7): a backing-off ship's sideways-away heading is clamped into the widest gap between the threat arcs around it. Without it the sim's back-offs slid sideways, stayed in reach and sat across their allies' lines of fire (n41, seed 1: an enemy Lasher closed 858 -> 443 su while the real one backed straight off to 1320, and silenced its Enforcer through the friendly-fire hold). |
| `pdMissilesFirst` | true | PD weapons are held off ships while a hostile missile is within their range (gunnery.md §5). |
| `leadMiss` | true | A projectile is aimed at the target's lead point (its velocity at the shot) and hits only when the target is within its hit radius of that point on arrival: maneuvering ships make shots miss. |
| `fireMissiles` | true | Missile weapons fire at all (the runner's fire-gap experiments, docs/vanilla-ai/fire-gap-report.md). |
| `fireDiscipline` | true | Vanilla's flux discipline over the weapons; off: every weapon fires until the flux bar is full (experiments). |
| `burstBeamAmmo` | true | Burst beams use one round of ammo per burst (vanilla's IR Autolance: 40 charges at 2/s, Burst PD Laser: 4 at 0.5/s). The sim never took ammo from a burst beam, so a CAT Pegasus's four IR Autolances fired 500 dps each without a pause (n63 seed 2 at 273.04: 26,232 beam raw on the enemy Pegasus in 10 s against 1,989 real; IR Autolance ships were 63 % of n63's CAT beam over-landing, 2026-11-19). |
| `lessVsShields` | true | Vanilla's regenerating-ammo latches in autofire (P.java:131-175, :559-575): a USE_LESS_VS_SHIELDS weapon ([SimWeapon.lessVsShields]) holds on a shield that covers its ship unless its ammo is over 75 %, and once held waits for a full magazine; any other non-PD regenerating weapon that runs down to one round waits for a third of its magazine (or 5 rounds). |
| `catDropRule` | true | CAT drop-branch ships drop their shield by the frame AI's rule ([org.starficz.combataitweaks.sim.v3.DropRule]: the planner's incoming over the next 3 s must overload the shield, a drop lasts 0.5 s at least and re-arms after 3 s), on the planner's forecast ([org.starficz.combataitweaks.sim.v3.CatPolicy.incoming]); false: vanilla's looser evalDrop, which the frame AI never flew (before 2026-11-19: n63 and n64 drop-branch loss under-predicted ~30 %, agents/ovl64). |

## Retired planner and frame-AI switches (`Tuning`, v3.5 phase 3)

Settled at the value shown; the other side and its replay arms were deleted (the code is in git before `v3.5 phase 3`).
Old snapshots and run commands that still set them get a "unknown setting" warning and change nothing.

| Switch | Kept | What the kept side is |
|---|---|---|
| `ai` | 3 (v3) | the only AI since phase 1 |
| `v3ClusterSearch` | 1 | rounds with deviations, not the round-robin |
| `v3DevCoupling` | 1 | deviations by the coupling graph (no two deviators share an enemy) |
| `v3DevPublished` | 0 | deviation sims fly the round's tries |
| `v3FightClusters` | 0 | ally-radius clusters for verification and statistics |
| `v3FightGuns` | 1 | fight sets by gun reach (now `fightSets(guns = true)`) |
| `v3NetScore` | 1 | branches and switches by net value, not least lost |
| `v3TargetRules` | 1 | target rules searched |
| `v3FinalUCheck` | 1 | the final unsaveable check |
| `v3DeathTrouble` | 1 | a death in the sim is trouble |
| `v3OverloadCost` | 1 | the overload tail past the horizon in the own cost |
| `v3DropBranch`, `v3GreedyVent` | 1 | the drop and vent-now branches |
| `v3Strafe` | 1 | strafing on the ring |
| `v3Move`, `v3Vent`, `v3Shields` | 1 | the frame AI flies, vents and runs the shield |
| `v3ForceShields` | 0 | M0's shield-hold test, deleted |
| `v3Facing` | 0 | facing stays vanilla's (the frame AI's turn code deleted) |
| `v3VentRetreat` | 0 | no forced retreat while venting |
| `v3FluxTrip` (+ its 5 parameters) | 0 | the flux trip deleted (decision 2; its n66 numbers in docs/v3-design.md §14) |
| `fleetSystems` | 1 | ship systems modelled in the sim |
| `-Dcat.pd` | true | point defense captured and simulated |

The planner and frame AI's tunable values moved into `sim/Tuning.kt` as typed knobs at the same time; their keys lost
the `v3` prefix (`v3MaxSims` is `maxSims`), and the old keys still work (`Tuning.LEGACY`).

## The drop branch (retired 2026-11-20)

The user replaced the drop branch (`Branch.DROP`, trace "d": the shield also came down by the overload-avoidance rule,
`plan/DropRule.kt`, the frame AI's `overloadDrop` and the sim's `catDrop`) with two bleed branches (`Branch.BLEED_SHORT`
"b" and `BLEED_LONG` "B": shield held down 1.5 / 3 s from the plan's start, then CAT's shield rule;
docs/v3-design.md §14 "Bleed branches"). The drop rule had no use outside its branch (the frame AI ran it only for
ships in `Orders.dropShield`), so it went whole. Its knobs, now unknown settings:

| Knob | Default | What it was |
|---|---|---|
| `dropHorizon` | 3 | seconds of forecast fire a drop had to overload the shield within |
| `dropRearm` | 3 | seconds after a drop before another |
| `dropMinDown` | 0.5 | least time a drop held the shield down |
| `dropMinLevel` | 0.2 | no drop below this flux |
| `dropMinCover` | 1 | seconds of a window the drop forecast had to cover |

