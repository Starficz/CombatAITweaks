# Vanilla-mimic fleet sim: plan

Asked for 2026-11-17 (the user): "make a new fleetwide sim where we mimic what vanilla actually does, advance, press and
back-off decision making all included. Read the decomp and build a detached model that can ingest the snapshots and
run this sim."

## Why

Run 28 (20 s horizon) showed the fleet forecast's bias grows with time (`tuning-overnight-2026-11-16.md`, "Run 28"):
- Backing-off CAT ships: forecast flux rises 0.30 → 0.38 over 20 s, while the real flux falls 0.31 → 0.19. Forecast
  "overloaded by +20 s" is 32%, against 1.1% real.
- The forecast puts the nearest enemy about 300 closer than reality by +15 s, both for advancing and for retreating
  ships.

The cause is structural. `World.fleet` → `FleetSim.run` → `DefenseResolver` are three passes with no feedback:
1. Movement for the whole horizon first. Every ship closes on its target, presses in a fixed 200, and leads an
   intercept point.
2. Fire along those fixed paths.
3. Damage last.

So vanilla ships never back off on flux, never vent, never react to what happens to them, and keep firing while
overloaded.

## The specs (translations of obfuscated code, game 0.98.5a-RC4; the user runs RC7)

`docs/vanilla-ai/` holds four specs, each rule with its decomp citation:
- `decisions.md`: main loop, target choice, maneuver choice, back-off flags, venting, orders.
- `movement.md`: the strafe maneuver's motion, engine physics, facing, collision avoidance.
- `shields.md`: shield raise and drop, phase, fire discipline corrections.
- `admiral.md`: the fleet-level AI.

**Corrections to CAT's existing notes:**
- Pressing in is 0–50 for steady, cautious and timid ships (CAT: always 200). There's no intercept lead and no
  velocity matching. Inside the hold band, ships orbit instead of parking.
- When flux allows, a ship closes to its *shortest* non-PD weapon range (the PRESS rule).
- Back-off has many triggers, not only hard flux over a threshold: relative flux, a "bad target", a second threat
  outside shield coverage, overload or venting, too far ahead of friends.
- In back-off mode, frigates and destroyers flee at any range. Cruisers and capitals flee only inside their hold
  distance.
- The vent rule has no flux threshold above 0.1. A ship vents when nothing dangerous can reach it within the vent
  time and it isn't firing.
- Shields are threat-gated. The fire discipline translation has several errors (`shields.md`).
- The attack mode is forced to the default every frame (`BasicShipAI.java:238-240`), so mode B and the back-away
  maneuver are dead code.

## Architecture

Everything new is pure Kotlin in `sim` (no game API), so the unit tests and the detached runner compile it.

1. **Snapshot** (`sim/Snapshot.kt`): a JSON codec for one batch's full input.
   - `World` ships, `DamageInputs` (shooters, weapons, defenses, missiles, PD, rules), and targeting radii.
   - Per-ship vanilla state the sim needs: personality, hull size, live AI flags, maneuver target and range,
     weapon range set, fleet strengths, map bounds.
   - CAT's commit schedules at that moment.
   - Written in traced games through `SettingsAPI.writeTextFileToCommon` (the game blocks file I/O), every N s,
     into the trace folder.
2. **Coupled sim** (`sim/VanillaSim.kt` and helpers). One loop at `DT`; every ship, every step:
   1. Decide on vanilla's timers: target re-pick (the cluster picker, every 0.5–1 s inside a strafe), maneuver end
      (2/3/5/8 s), range R (§3.4), back-off flags (§4), vent module (§5, every 0.5–1 s), shields (threat-gated).
   2. Move: strafe motion (`movement.md` §4.5), thrust along facing, orbit strafe, flee branch, facing with the
      broadside cap.
   3. Fire: the existing `Volley` with a live flux gate (the ship's real simulated flux, silenced while
      overloaded or venting).
   4. Take hits: a step-wise `DefenseResolver` (the existing per-step body, made incremental), so flux, hard flux,
      overload and armor feed back into step 1.

   CAT ships fly their commit schedules as now; only side 1 runs the vanilla rules. Later CAT can use the same
   sim for its forecast.
3. **Detached runner** (`tools/replay/`, built like the unit tests): loads snapshots, runs the vanilla sim and the
   current `FleetSim` side by side, and scores both against the trace that followed:
   - per ship at +2.5 … +20 s: position error, nearest-enemy distance, flux, hard flux, hull and armor lost,
     overloaded or venting;
   - split by side (CAT / vanilla) and by state (advancing / backing off / venting).

   One accuracy table per change, no game needed.

## Phases

1. Snapshot capture plus the runner, replaying through the *current* `FleetSim`. This proves the pipeline
   reproduces the in-game forecast and gives the baseline error.
2. The coupled loop with the core rules:
   - cluster target picker;
   - range R with PRESS, threat cap and −100;
   - press-in by flux and personality;
   - strafe band and orbit;
   - back-off on hard flux, relative flux and bad target, with the frigate/destroyer flee;
   - vent module V1 and V2 with the danger scan;
   - threat-gated shields;
   - overload and vent silencing;
   - helpless-target rush.
3. Refinements as the scores direct: escape heading gaps, `shieldCovers`, too-far-ahead-of-friends,
   battle-clearly-lost, auto-escort, admiral full assault, the fire discipline corrections, collision avoidance.

## Open questions

- Unknowable in a snapshot: random rolls (maneuver durations, strafe coin flips), the remaining time of the current
  maneuver, and vanilla's rolling statistics (5 s averages). The sim uses midpoints or stable per-ship pseudo-random
  values; the runner shows how much that costs.
- RC4 vs RC7: constants to spot-check in traces (2200 picker range, thresholds).
- Whether every ship has captured defenses in the fleet forecast. The sim needs all of them.

## Progress

**2026-11-17, phase 1 done:**
- **Snapshots.** `sim/Snapshot.kt`, with the codec generated from the constructors by
  `tools/gen_snapshot_codec.py` (rerun it after changing an input class).
  - Written by `TraceRecorder.recordSnapshot` every 5 s in traced commit-plan games, as `snap_NNN_K.data` chunks.
  - Contents: the batch inputs, the schedules, the tuning settings, defenses for ships the batch didn't capture,
    and (from run 30) every ship's `VanillaInfo`.
- **Runner.** `tools/replay.ps1 <trace folders>` scores the models `current`, `coast`, `vanilla` and
  `vanilla-nobad` against the trace.
  - It once took the first folder as its build directory and wiped two trace folders. They were restored from the
    slots' `saves/common/cat_trace`; parameters are now named-only, and the build refuses to wipe anything but its
    own output.
- **Pipeline check.** On run 29, 147 batches also have an in-game plan record. The replayed forecast matches the
  game's own to within 0.7 units (rounding).

**Baseline, run 29 (696 snapshots, `current` model):**

| | +5 s | +10 s | +20 s |
|---|---|---|---|
| Vanilla ships, position error: current / coast | 493 / 303 | 1022 / 765 | 2011 / 1753 |
| Vanilla ships, nearest-enemy bias (current) | −187 | −302 | −422 |
| Vanilla ships, hull lost: forecast / real | 154 / 63 | 404 / 113 | 845 / 188 |
| Vanilla ships, overloaded by then: forecast / real | 3.6% / 1.7% | 8.9% / 2.2% | 18.4% / 3.0% |
| CAT backing off, hull lost: forecast / real | 224 / 123 | 626 / 197 | 1468 / 300 |

The current motion is worse than every ship simply keeping its velocity, and the forecast loses 3–4× the real
hull. That's the bar for the vanilla sim.

**Phase 2 v1:** `sim/VanillaSim.kt` (the coupled loop) and `sim/VanillaModel.kt` (`VanillaInfo`, `VanillaRanges`).
The defense resolver is now step-wise (`DefenseResolver.Stepper`); `resolve()` loops it and is unchanged
(472 tests pass).

**First vanilla sim scores, run 30 (614 snapshots).** Pipeline check: 144 batches match to within 0.7.

Vanilla ships:

| | +5 s | +10 s | +20 s |
|---|---|---|---|
| Position error: coast / current / vanilla | 313 / 499 / **396** | 790 / 1011 / **792** | 1792 / 1943 / **1525** |
| Nearest-enemy bias: current / vanilla | −227 / **−88** | −364 / **−111** | −477 / **−177** |
| Flux abs error: current / vanilla | 0.10 / **0.09** | 0.18 / **0.14** | 0.29 / **0.19** |
| Hull lost: current / vanilla / real | 201 / 167 / 65 | 497 / 346 / 108 | 1001 / 539 / 186 |
| Overloaded by then: current / vanilla / real | 4.5 / 3.4 / 2.1% | 10.1 / 4.9 / 2.7% | 19.1 / 6.6 / 3.7% |

CAT ships backing off, overloaded by +20 s: current 32.5%, vanilla 12.9%, real 7.3%.

- The literal bad-target back-off scores better than leaving it out on every row (`vanilla-nobad`), so it stays.
- Still open: forecast hull loss is about 3× the real loss. Likely causes are missiles landing whole with no point
  defense, every shot hitting, and no shield drops. Positions are only as good as coast at 10 s.

**2026-11-17, all behavior in (the user: "let's get all the behaviour in first").**

Ported from the current forecast:
- step-wise missiles with guidance, MIRVs, DEMs and point defense (`MissileSim.launch`/`advanceTo`; `run()` is
  unchanged);
- damage systems on the shooter's target, and mobility systems on long approaches and on flees inside an enemy's
  reach;
- fighters flying with their wing around their carrier's target and firing;
- omni shields turning to the step's strongest fire (`FireControl.omniFacingAt`);
- modules riding their parent.

Added from the specs, each switchable in `VanillaSimParams` and ablated in the runner:
- the shield AI;
- the safe-vent hold;
- shield coverage;
- too-far-ahead-of-friends;
- the strafe side;
- the sideways-away escape heading (without the gap search);
- lead-point misses.

Run 30, vanilla ships, +20 s:

| | value | real |
|---|---|---|
| Overloaded by then: current / vanilla | 19.1% / **4.2%** | 3.7% |
| Nearest-enemy bias: current / vanilla | −403 / **−200** | – |
| Hull lost: current / vanilla | 1001 / 542 | 186 |

What each rule does:
- **Shield AI:** brings overloads from 7.0% to 4.6%.
- **Bad-target back-off:** helps on every row.
- **Ahead-of-friends:** a small gain.
- **Coverage and the safe-vent hold:** almost no effect in these fights.
- **Lead-point misses:** −1% hull.

**Where the hull overestimate comes from (oracles in the runner):**
- `v-oracle` flies CAT ships on their real paths, and `v-oracle-all` flies every ship on its real path.
- With every ship where it really was (+10 s, vanilla ships), hull lost is still 325 against 108 real. So it isn't
  motion: the damage model overestimates, and that model is shared with the in-game forecast.
- Split by raw damage landed (projectiles and missiles; beam records aren't comparable):
  - raw landed is 2192 against 1029 real, about **2.1× too much fire landing**;
  - converting raw damage into hull loses another **≈1.4×** in the defenses (shields and armor).
- Real fired-to-landed for projectiles and missiles is 36–37% on both sides. That includes point defense and fire
  at fighters, so it isn't a pure ship-on-ship hit rate.
- Suspects for the 2.1×:
  - the fire discipline errors listed in `vanilla-ai/shields.md` (no cheapest-first ordering, the PD 0.95 rule,
    the flux-slope term, limited-ammo groups firing only above the threshold);
  - the hit model (spread is in, target maneuvering only via lead misses).
- Motion still matters too: with CAT on its real paths, vanilla ships end up 268 too close at +10 s, so they still
  over-pursue.

**2026-11-17, fire audit with corrected counts (run 31, 764 snapshots).**

Trace changes:
- Each shot is counted once: no flak or Devastator explosions as second shots, no MIRV parents.
- Beam hits use the frame time (they were about 10× too large).
- DEM drone beams are tagged `D`. The drone still gives no shooter ID.
- `O` hits are about 950 HE each on hull, likely ship explosions; not checked.

Vanilla ships as shooters, every ship on its real path (`v-oracle-all`), 1–10 s:

| | fired | landed on ships | landed share |
|---|---|---|---|
| sim | 3095 | 2780 | 90% |
| real | 2330 | 1141 | 49% |

- The sim fires about **1.33× too much**: fire control does matter once the counts are right.
- It lands about **1.8× too large a share**.
- Together that's 2.4× the landed damage, and hull lost of 192 against 73.
- The PD-missiles-first rule (`pdMissilesFirst`) makes no measurable difference (2780 against 2788 without it).
- Next suspects:
  - fire volume: the fire discipline errors in `vanilla-ai/shields.md`;
  - landed share: the gunnery spec's §9 causes 2 (guns on fighters), 4 (lead fraction `1/acc`, hull ellipse when the
    shield isn't covering) and 5 (blocking).

**2026-11-17, run 32: the vanilla sim live in the commit plan** (`fleetVanilla=1`, otherwise the settings of
runs 28–31; built before the missile fix and before the performance work).

- **Results:** 2 won (seeds 6, 1), 3 lost (8, 2, 12), 2 time caps (4, 5). Runs 28–31 pooled: 12 won, 6 lost,
  10 time caps of 28.
- **CAT armor+hull taken** per round 187k (run 31: 173k); per contact ship-second 59.7 (run 31: 50.4).
- **Enemy taken** about the same, 168k.
- **Plan latency** mean 0.10–0.33 s per seed, p90 up to 0.64 s, max up to 5.2 s (old forecast: about 0.07 s).
- **Verdict:** no visible gain, and possibly worse. Seven rounds can't tell, and this forecast still overestimated
  damage about 3×.

**Missile fire fix** (`FireDiscipline`, shared by both forecasts): limited-ammo flux-free weapons use vanilla's
inverted threshold (on only above it, off below threshold − 0.1, off at the first toggle in between).

Run 31 snapshots, +10 s, hull lost:

| | before | after | real |
|---|---|---|---|
| vanilla sim, vanilla ships | 242 | 161 | 73 |
| every ship on its real path | 192 | 135 | 73 |
| current model, vanilla ships | 355 | 218 | 90 |
| current model, CAT ships | 276 | 183 | 99 |

- Raw damage landed (real paths): 1526 → 1005, against 817 real. Fire volume is now slightly under reality.
- What's left is mainly the defenses' raw-to-hull conversion (fire-gap report: about 2×).
- Not yet in: missiles off autofire fired by the ship AI's attack module (being decoded); rockets that can't miss.

**2026-11-17, run 33: everything combined.** Settings: `fleetVanilla=1 ventGreedy=1`, both missile fixes, the
speedups, horizon 20.

- **Results:** 4 won (4, 5, 1, 12; seed 12 with CAT at 0.98 lost), 3 lost (8, 6, 2), 0 time caps (runs 28–31 had 10
  in 28 rounds).
- **Damage per round:** CAT took 166k armor+hull (run 31: 173k, run 32: 187k). The enemy took **195k** (168k in both).
- **Overloads:** CAT's armor+hull taken while overloaded fell to 15% (31–37%).
- **Plan latency:** mean 0.093 s, p90 0.19 s (run 32: 0.10–0.33 s mean). The speedups hold.

**Greedy vents are harmful as built:**

| | vents | caught out | hull lost venting | died venting |
|---|---|---|---|---|
| greedy | 318 | 172 (54%) | 175k | 27 |
| rule | 434 | 19 (4%) | 9.5k | 2 |

- Venting took 45% of all CAT armor+hull taken.
- The greedy check fires when the plan's forecast looks bad, i.e. in danger. Its vent-now forecast misses most of
  what lands during the vent: caught greedy vents were forecast at 3.4k hull and lost 182k.

## Status (2026-11-17, before a context compaction)

**In flight:**
- **Run 34** `n34-shipmsl-spacing`, `--set "fleetPlan=2 horizon=20 fleetVanilla=1 advanceSpacing=1"`, greedy off. When
  it finishes, compare with runs 31–33:
  - results and battle stats (`tools/battle_stats.py <run folder>`);
  - plan latency;
  - advance spacing: how often each case fired, from the `sp` field on ship records ("too close to X", "ally/wreck
    X in the path", "in X's line of fire");
  - vents (`scratchpad/vent_caught.py`).
- **Sonnet subagent:** where greedy vents missed (run 33). Report goes to `docs/greedy-vent-misses.md`.

**Built today, all uncommitted:**
- **Vanilla sim:** `sim/VanillaSim.kt`, `sim/VanillaModel.kt`. Switches in `VanillaSimParams`, all on: badTarget,
  vent module, re-pick, shield AI, safe-vent hold, covers, ahead-of-friends, lead misses, PD missiles first,
  shipMissileAI, shots in flight, fireMissiles, fireDiscipline.
- **Snapshots:** `sim/Snapshot.kt`, the generated `sim/SnapshotCodec.kt` (`tools/gen_snapshot_codec.py`; missing
  keys take literal defaults), `sim/Json.kt`. Written every 5 s by `TraceRecorder.recordSnapshot`.
- **Runner:** `tools/replay/Replay.kt`, `tools/replay.ps1`.
  - Models: current, coast, vanilla, the v-* ablations, v-oracle (CAT on real paths), v-oracle-all (every ship on
    real paths).
  - `REPLAY_MODELS=a,b` filters models; `REPLAY_AUDIT=<dir>` writes per-shot CSVs (`sim/FireAudit.kt`).
- **Step-wise engine pieces:**
  - `DefenseResolver.Stepper` (`resolve()` unchanged);
  - `MissileSim.launch`/`advanceTo`/`nearestLive`;
  - `FireControl.omniFacingAt` and `firedBy`;
  - `Volley.hold`/`force`.
- **Missile fixes:**
  - `FireDiscipline`: limited-ammo flux-free weapons use the inverted threshold. Shared with the in-game current
    forecast.
  - `FireControl.shoot`: unguided missiles fly straight through `MissileSim`.
  - VanillaSim `shipMissiles`: ship-AI missile fire.
  - `SimWeapon.pd` flag.
- **In game:**
  - `Tuning.fleetVanilla` puts the vanilla sim in the commit plan, via `forecast()` in `PredictorManager.commitPlan`
    (vanilla input captured each batch).
  - `Tuning.ventGreedy` (harmful as built, keep 0).
  - `Tuning.advanceSpacing` (`MoveController.advanceSpacing`).
- **Trace:**
  - beam hits use the frame time;
  - DEM beams are tagged `D` (still no shooter ID);
  - shots are counted once (no proximity explosions, no MIRV parents);
  - `sp` field for spacing.
- **Speedups** (`docs/perf-vanilla-sim.md`): `RetreatField.heading` and others, results identical.
- **Harness:** the warm-up round is 30 s (`TuneBattleDriver`).
- **Docs:** `docs/vanilla-ai/` has decisions, movement, shields, admiral, gunnery, missile-fire and
  fire-gap-report.

**Forecast accuracy now** (run 31 snapshots, +10 s hull lost, forecast vs real):
- vanilla sim: 125 vs 73 for vanilla ships, 128 vs 89 for CAT ships;
- every ship on its real path: 116 vs 73. Raw landed 887 vs 817, so the damage arriving is about right.

**Next:**
1. **Damage taking.** Shields and armor convert raw damage into hull about 1.5–2× too harshly
   (`fire-gap-report.md`). This is the main remaining forecast error.
2. **Greedy vents.** Fix per the subagent's report, or drop.
3. **Motion.** Vanilla ships still over-pursue: with CAT ships on their real paths, vanilla ships are about 270 too
   close at +10 s.
4. **Review the combined diff before any commit.** Three subagents edited `VanillaSim.kt`, `FireControl.kt`,
   `Autofire.kt`, `Missiles.kt`, `Field.kt`, `World.kt`, `Replay.kt` and `PredictorManager.kt`. Commit only when the
   user asks.

**Greedy-vent analysis done** (`docs/greedy-vent-misses.md`, Sonnet subagent, run 33):
- **Where the forecast saw damage, it was right.** 102 caught vents had a forecast of 50+ hull: forecast 124k, real
  125k. Greedy took them anyway because the plan forecast was worse. (My earlier "forecast 3.4k" was a misread metric.)
- **Where it didn't, it badly missed.** 70 caught vents had a near-zero forecast and lost 48k hull (28% of the
  loss). Cause unknown: the vent-now forecast isn't recorded.
- **Enemies don't rush.** Targeters stay about 1300 away.
- **Losing the shield is the cost.** 76% of incoming fire was shielded before the vent, 9% during it.
- **Who shot:** 89% from shooters already engaged; 18% of raw came from missiles, mostly new launches.
- **Greedy vents when already losing.** Median hull 0.80 caught vs 1.00 clean; 24 of 27 deaths below 90% hull.
- **Recommended gate:** worst-case vent hull < 1000 and own hull ≥ 0.9. On run 33 that keeps 58 of 146 clean vents
  and 15 caught: 175k → 7k hull lost, 27 → 2 deaths. Alternatively, record the vent-now forecast to dissect the 70
  near-zero misses.

**2026-11-17, run 34: the best run so far.** Settings: `fleetVanilla=1 advanceSpacing=1 ventGreedy=1` with the gate
(hull ≥ 0.9, vent-now loss < 0.5 × hull), all three missile fixes, in-flight shots, the speedups, horizon 20.

- **Results:** 4 won (8: CAT lost 0.25; 6: 0.25; 4: 0.46; 5: 0.18), 2 lost (2, 12), 1 time cap (seed 1: CAT lost
  0.55, enemy lost 0.90).
- **Damage per round:** CAT took 122k armor+hull (run 33: 166k, run 31: 173k). The enemy took **222k** (run 33:
  195k, run 31: 168k). Per contact ship-second, CAT 39.0 against the enemy's 85.3.
- **Vents:**
  - greedy: 153, 31% caught out, 16k hull lost venting, 1 death (run 33: 175k, 27);
  - rule: 549, 3% caught out, 11k hull, 3 deaths.
- **Plan latency:** mean 0.074 s, p90 0.14 s.
- **Advance spacing**, 0.25 s ship records with a reason: ally in path 18.0k, too close 8.7k, in an ally's line of
  fire 4.5k, wreck in path 2.3k. It fires a lot.
- **Caveat:** several changes landed together, and seven rounds is a small sample.

**2026-11-17, phase and shieldless ships** (built after run 34, not yet in a game):
- **Capture:**
  - `PhaseInfo` (cloak flux/s, flux per use, cooldown, cooldown left, phased now) in `VanillaInfo.phase`.
  - Shieldless and phase ships get `hitRadius` = the hull's mean width (bounds perimeter / 2π) instead of the
    shield radius. This is shared with the in-game current forecast.
- **`DefenseResolver.Stepper`:** `phased` (hits pass through, no fire, no shield) and `phaseUpkeep` flux/s;
  `addFlux` for the cost per use.
- **VanillaSim `phaseAi`** (`VanillaSimParams.phaseAi`; runner ablation `v-nophase`). It runs vanilla's phase AI
  (shields.md §4, simplified) for both sides:
  - cloak to travel, in danger, to close on a far target, or to dump soft flux;
  - uncloak to attack, on a helpless target, or when it can't afford the cloak (vanilla's latch);
  - phased ships fly at double speed.
- Old snapshots have no `PhaseInfo`, so phase can only be scored on snapshots from the next run.

**2026-11-17, after run 35 started:**
- **`tools/tune_run.py`:** one command for runs.
  - `run`: clean stop, build check, launch, health checks (slots not ready after `--boot` s get replacements, up to
    `--retries`), queue on the servers that are ready (at least `--min`), and a watchdog that replaces gone or stalled
    servers mid-run.
  - `stop`: cancels queues, kills its launchers, ends every slot game and verifies.
  - `status`.

  Use it instead of the hand sequence from now on (it hasn't run a full cycle yet).
- **`Tuning.backOffShields`** (`ShieldController`, from `CombatAIv2.tick`): while BACK_OFF or DISENGAGE, keep the
  shield up (KEEP_SHIELDS_ON, DO_NOT_USE_SHIELDS cleared, `toggleOn` if off), unless CAT is flickering it, or the ship
  is venting, overloaded or phased. From `docs/run34-analysis.md`: vanilla's shield AI dropping it at high flux cost
  about 23% of CAT's net damage.
- **Run 34 analysis** (`docs/run34-analysis.md`):
  - about half of "armor+hull taken" is death explosions (fix the statistic);
  - 95% of deaths come while backing off or venting; 29 of 51 were killed by a single chaser;
  - advance spacing cut ally overlap 3.7× and friendly fire 30%.
- **`Tuning.highFluxDefense`** (with `highFluxMark` 0.7, `shieldDropAbove` 0.85, `shieldRaiseBelow` 0.5). The user
  (2026-11-17): with shields forced on, model the choice at high flux between a periodic shield drop, a vent and
  riding to an overload.
  - **Forecast:** at flux ≥ 0.7, each CAT ship with a shield gets one extra vanilla-sim forecast with a shield-drop
    cycle (`VanillaSim` `shieldPolicy`: down above 0.85, up below 0.5).
  - **Compared, as hull × 3 + armor over the horizon:**
    - shield on: the plan's final forecast, with CAT shields up;
    - the drop cycle;
    - venting now: the greedy vent check's horizon numbers, so it needs `ventGreedy=1`.
  - **Published** as `FleetOutlook.defenseChoice` ("ON|DROP|VENT on X drop Y vent Z", trace field `hf`).
  - **Acted on:**
    - DROP: `ShieldController` runs the cycle, overriding the forced-on rule;
    - VENT: `VentController` vents, through the greedy gate (hull ≥ 0.9, vent-now loss < half hull), blockers and the
      minimum vent length.
- **Shield-drop windows replace the fixed cycle** (the user: "find the cheapest windows, taking shield fold times
  into account, where we drain enough flux that we can survive"). `sim/ShieldWindows.kt` (unit-tested).
  - **Trigger:** only CAT ships the shield-on forecast has overloading.
  - **Finder:** in 0.25 s bins up to the overload:
    - saving = shield flux absorbed + upkeep;
    - cost = absorbed flux as raw damage on armor;
    - a window counts as down until its end + the shield's unfold time;
    - the greedy best saving/cost windows (≥ 0.5 s, not overlapping) are taken until the flux at the overload is
      under 95% of max.
  - **Verify and refine:** a forecast with those windows; if it still overloads, find more on that forecast (up to
    2 passes).
  - **Choose:** compared with shield-on and vent-now. `FleetOutlook.shieldWindows` carries the times;
    `ShieldController` drops inside them, from the plan's snapshot. Trace `hf` shows "DROP on X drop Y vent Z w a,b,...".
  - CAT ships' steppers keep per-step shield flux (detail mode) for the finder.
  - `shieldDropAbove`, `shieldRaiseBelow`, `shieldDropMinSeconds` and `highFluxMark` are now unused.

**Run 35** (run 34's settings plus the phase AI model and hull-width hit radius; five servers):
- **Results:** 3 won (1 Hegemony 0.34 lost; 5 Independents 0.19; 12 Luddic Church 0.63), 1 lost (6 Diktat),
  3 time caps (8 Tri-Tachyon 0.94/0.50, 2 Persean League 0.95/0.85, 4 pirates 0.81/0.89).
- **Damage per round:** CAT took 138k (run 34: 122k), the enemy 200k (run 34: 222k). Per contact ship-second:
  46 against 70.
- **Verdict:** slightly behind run 34 and well ahead of run 33. Within seed noise for one change. These totals still
  include death explosions (run34-analysis).

## Status (2026-11-17, second compaction)

- **Runs so far:** run 35 is done and analyzed above. Run 34 is still the best (`docs/run34-analysis.md`).
- **Servers:** run 35's five servers (slots 1–4, 6) may still be up. `python tools/tune_run.py stop` ends them
  cleanly.
- **Next, waiting on the user's go-ahead: run 36.**
  `python tools/tune_run.py run --seeds 2,6,8,1,4,5,12 --set "fleetPlan=2 horizon=20 fleetVanilla=1 advanceSpacing=1 ventGreedy=1 backOffShields=1 highFluxDefense=1" --label n36-shields-windows --trace`
  - It's the first real use of `tune_run.py`; `run` and `stop` haven't been exercised yet.
  - Analyze it with:
    - the `hf` trace field (shield windows chosen and their costs);
    - shields in BACK_OFF (run34-analysis said vanilla's drop cost about 23% of net damage);
    - overloads per round;
    - a Sonnet subagent for the deep dive.
- **Built and untested in game:** `backOffShields`, `highFluxDefense` with `ShieldWindows`, `tune_run.py`.
- **Known to do:**
  - the death-explosion inflation in `battle_stats.py`;
  - DEM drone beams still have no shooter ID;
  - the damage-taking conversion (about 1.5–2×);
  - vanilla over-pursuit in the forecast;
  - review the combined diff before any commit (several agents edited the sim files); commit only when asked.

### Death explosions fixed (2026-11-17, before run 36)

`FlightRecorder` (battle summary, `battle_stats.py`) and `TraceRecorder` (`hit`/`dmg` lines) no longer record damage to
a ship after its killing blow: its own death explosion (~10 `O` hits of ~1k raw at +0.2 s) and the wreck being shot.
The killing blow still counts. `Replay.kt` caps older traces' `dmg` at the ship's last record + 0.05 s. Runs 36+ are
clean as recorded; runs <= 35 need that correction. Net per round on the same rule (damage up to the last record):
run 34 CAT 76k / enemy 139k (old count 130k / 241k), run 35 CAT 90k / enemy 109k (146k / 219k).

### Run 36 (2026-11-17): backOffShields + highFluxDefense — worse than run 34

3 W / 3 L / 1 cap. Net per round (death explosions cut, run36-analysis.md rule) CAT taken / enemy taken: run 34 61.5k /
104k, run 35 65k / 92k, run 36 84k / 90k; CAT deaths 50 / 63 / 69. Details: `docs/run36-analysis.md`.
- backOffShields did not do what it says: in contact, BACK_OFF with the shield down and no deliberate reason (not CAT's
  flicker `shd`, not an hf DROP, not overloaded/venting) is 14% of records (run 34: 16%). Cause not found yet.
- highFluxDefense: the choice flips (81% of consecutive episodes < 2 s apart differ), windows are only half followed
  because re-planning moves them, forecast cost vs actual correlates 0.06-0.32.
Run 34's settings stay the baseline.
