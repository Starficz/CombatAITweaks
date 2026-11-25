# CAT v4: a fleet layer, a tactical layer, and decisions judged under noise

Draft, 2026-11-24. A redesign of CAT's planning, written after v3 / v3.5 and the vanilla-vs-vanilla sim loop. Nothing
is built yet. The vanilla sim, the capture and the frame AI carry over; the planner (`plan/`, `planner/`) is replaced.

## 1. Why v4

v3 replaced a stack of per-ship layers with one fleet planner that bisects retreat times (docs/v3-design.md). It
worked, and then it grew one mechanism per problem:
- retreat brackets with bisection, warm-started across snapshots;
- four shield / vent branches (hold, short bleed, long bleed, vent) with a deviation rotation;
- a separate verify stage, then rule sims for target choice;
- a vent test, a system search, a safe-retarget test, an overkill diversion;
- a net margin, a tie band and a flux tie-break so noise can't flip a choice;
- about 120 tuning knobs.

Each one patches a symptom of two root problems:
1. **No single notion of a decision.** Retreat is a time, flux use is a branch, target is a rule, a system has its
   own search, and a ship leaving a bad fight is a special test. Each needs its own search and its own acceptance rule.
2. **Every option is judged on one random draw.** All sims run with roll salt 0. The planner keeps the option whose
   single forecast came out best, so it keeps the lucky ones (the winner's curse, measured by the `v3plan12-resim`
   replay, docs/v3-design.md §14 "Damage dealt over-forecast"). Margins and verification were added to resist that,
   but a deterministic forecast can't show risk: an option that loses a ship in one draw out of four looks safe.

And four things v3 doesn't account for at all:
3. **Ship orders.** The player's assignments to CAT ships (defend, escort, intercept, capture, retreat) are ignored by
   the planner and the frame AI.
4. **Retreating ships.** The sim flies ships already retreating at the snapshot, but doesn't predict retreat starts,
   and the score doesn't know what a retreat is worth (an escaping enemy is not a kill; an own ship that escapes is
   saved, not lost).
5. **Leaving unwinnable fights.** Peeling a ship off a wall it can't break, to do something useful elsewhere, is done by
   the safe-retarget, overkill-diversion and `safeAdvance` add-ons. A 10 s forecast can say "this fight is bad"; it
   can't propose what is better.
6. **Objectives.** Capture points (nav buoys, sensor arrays, comm relays) and their bonuses aren't modelled.

What the vanilla-vs-vanilla loop taught (memory `cat-vanilla-vs-vanilla`, 2026-11-23/24):
- The sim's +10 s position error is about 450 units; about 240 of it is the sim's own chaos (two runs of the same
  snapshot under different salts differ that much), the rest is model error.
- Model error is partly biased, not random: landed damage runs 13-22% over real, mostly because the targets' sim
  motion is easier to hit than real motion. More salts don't average a bias away.

## 2. What carries over, what retires

| Part | v4 |
|---|---|
| `sim/` (VanillaSim, vanilla mimic, weapons, damage, systems) | Kept. The forecasting engine; the vanilla-vs-vanilla loop stays its fidelity harness |
| `capture/`, `Snapshot`, `SnapshotCodec`, trace | Kept, plus objective, order and retreat fields (§9) |
| Frame AI (`frame/`), `Steer`, CAT policy in the sim | Kept. Same steering in game and in the sim; it now reads goals and orders (§8) |
| `plan/Search.kt`, `Bracket`, `Margin`, `ReplanDrops`, `Judge`, `SysSearch`, most of `Targeting` | Retired, replaced by the tactical layer (§6) |
| `planner/Planner.kt` thread and publish | Rewritten around the two layers; the snapshot / orders hand-off pattern stays |
| Loss weighting (dealt − cost; armor cheap, hull expensive, deaths worst) | Kept as the core of the value (§7) |
| Fleet pooling design (pool allies' dealt damage, allies in ADVANCE / HOLD) | Becomes the fleet layer's value of a ship (§5.5) |

## 3. Principles

1. **One decision model.** Every choice a CAT ship makes is an *intent* from one small action set (§6.1). Leaving a
   fight, venting, retargeting and using a system are all intents, judged the same way.
2. **Two horizons, two layers.** Minutes-scale choices (which fight, which objective, obey which order, retreat) belong
   to the *fleet layer*. Seconds-scale choices (stance, target, flux, system) belong to the *tactical layer*. The
   frame AI keeps per-frame control.
3. **Judge under noise.** Every comparison runs the candidates under the same K roll salts and scores the mean and the
   bad draws (§6.3). One statistical acceptance rule replaces margins, tie bands and verification.
4. **Model error is fixed or priced, never ignored.** Known biases are fixed in the sim (the vanilla loop). The rest is
   covered by explicit perturbation so the risk term reflects reality, not just the sim's own chaos (§6.4).
5. **Only the near term must be accurate.** The tactical layer publishes what each ship does in the next second or
   two. A forecast error at +8 s matters only if it changes that.
6. **Nothing is sticky; everything is re-planned.** Each snapshot re-derives intents from the incumbent plan (warm
   start), and a switch needs evidence beyond noise.
7. **Few knobs.** Behaviour comes from the value function and the action set. Target: about 15 tuning knobs, each with
   a measured reason.
8. **Measure decisions offline first.** Decision quality (regret under fresh salts, §11) is measured on replays before
   any game run; win rate decides last.

## 4. Overview

```
 main thread, every frame              fleet layer (every ~2-3 s)          tactical layer (every snapshot)
┌──────────────────────────┐  snap   ┌──────────────────────────────┐    ┌────────────────────────────────────┐
│ capture (when asked)     │ ──────▶ │ fights, balance of power,    │    │ per cluster: incumbent intents      │
│                          │         │ orders, objectives, retreats │──▶ │ candidates (one ship changed each)  │
│ frame AI per CAT ship:   │         │ ⇒ goal per CAT ship          │goal│ rollouts: candidates × K salts      │
│  steer, shields, vent,   │         │ ⇒ value terms (points, cover)│    │ paired score: mean − risk           │
│  weapons; follows intent │ ◀────── │                              │ ◀──│ "goal unwinnable" ⇒ reassign        │
└──────────────────────────┘ orders  └──────────────────────────────┘    └────────────────────────────────────┘
```

- Both layers run on the planner side. The fleet layer is cheap (rules and scoring, a few sims at most); the tactical
  layer spends the sim budget.
- Orders reach the frame AI as one immutable object, swapped after each tactical decision, as in v3.

## 5. Fleet layer

Runs every 2-3 s, or at once when the tactical layer flags a goal as unwinnable. Its output per CAT ship is a **goal**
and a few **value terms** the tactical layer adds to its score.

### 5.1 Goals

| Goal | Meaning for the tactical layer |
|---|---|
| `ENGAGE(cluster)` | Fight in this cluster; stance and target are free within it |
| `HOLD_AREA(point, radius)` | Stay within reach of a point (an objective, a defended ship's position) |
| `ESCORT(ship)` | Stay with a friendly ship; threats to it are candidate targets first |
| `HUNT(ship)` | An ordered or chosen target is always a candidate and is favoured |
| `TRANSIT(point)` | Move to a fight or an objective; fight only what blocks the way |
| `RETREAT` | Leave the map; only retreat-compatible intents |

### 5.2 Orders

The player's assignment for a CAT ship sets its goal:
- defend / escort → `ESCORT` or `HOLD_AREA`;
- intercept / strike → `HUNT`;
- capture / assault / control → `TRANSIT` then `HOLD_AREA` on the point;
- full assault → `ENGAGE`, no retreat stance unless death is near certain;
- retreat / direct retreat → `RETREAT`.

Orders are **soft, with a high bar** (open question 1): the tactical layer may break an order only when every
compliant intent shows a death or overload risk above a threshold, and the trace records each break with its reason.
Vanilla's own order response (Orders.kt, `_c66.java`) is the reference for how far "soft" goes for vanilla ships; CAT
should be at least as obedient.

### 5.3 Retreats

- **Predicting starts.** Vanilla ships start retreating on orders, fleet withdrawal and low combat readiness. The sim
  ports those rules (§9), so the tactical layer sees enemies about to leave.
- **Valuing them.** An enemy that leaves the map is worth part of its value to us, not a kill (it is out of this
  battle, not destroyed). An own ship that escapes is saved: its remaining hull counts, not its loss. Covering an own
  retreating ship (keeping enemies off it) is a value term.
- **Not chasing.** A retreating enemy is a candidate target only while it can be caught before its map edge.

### 5.4 Leaving fights and reassigning (the walls)

- The fleet layer keeps, per fight cluster, a **balance of power** (fleet points, flux headroom, hull, damage rate in
  the last sims) and whether CAT is making progress there (enemy hull and armor lost per second vs own).
- A ship is **freed** when its fight is walled (no progress, rising cost) or already won (overkill: the fight ends
  without it).
- A freed ship gets the best alternative goal by a cheap score: a weak point in another fight, an exposed enemy, a free
  objective, or covering a retreat. Travel time and the risk of disengaging count against it.
- The tactical layer then judges the move like any intent: leaving is the `back off` / `transit` stance, and its
  rollouts show whether disengaging is safe. This replaces the safe-retarget test, the overkill diversion and
  `safeAdvance`.

### 5.5 Fleet value of a ship (pooling)

The user's pooling design (memory `cat-fleet-pooling`): a ship's worth is what it adds to the fleet, not its own trade.
The fleet layer values a ship's damage by the cluster's pooled dealt damage it enables, and returns it once, so allies
in ADVANCE / HOLD share credit instead of each ship hoarding safe trades.

### 5.6 Objectives

- Snapshot: each objective's position, type, owner, capture progress and capturing side (§9).
- Sim: capture progress from ships in range, as vanilla computes it.
- Value: holding a point is worth its bonus over the remaining battle (nav buoy speed, sensor range, comm relay
  command points), discounted; a point about to flip is worth defending.
- The fleet layer sends freed ships (§5.4) to points as one of the alternatives. An unwinnable wall is often best left
  for a free point.

### 5.7 Feedback from the tactical layer

Each tactical cycle publishes, per cluster and per CAT ship:
- the expected trade, risk and death probability under the chosen intents (from its K draws);
- the best alternative's value (what the runner-up candidate scored);
- progress: enemy hull and armor lost per second against our own, over the horizon;
- an "unwinnable" flag (every candidate's score below a floor, or a death in most draws).

The fleet layer keeps 20-30 s of this history per engagement. It reads it for the walls and reassignment (§5.4: a wall is
no progress and rising cost over that window, not one bad forecast) and for enemy tendencies (an enemy that keeps
retreating, one that keeps pressing).

## 6. Tactical layer

### 6.1 Intents (the action set)

Each CAT ship's intent, held until the next decision (about 1 s):

| Part | Values |
|---|---|
| Stance | press, hold range, back off |
| Target | 2-4 candidates: current, nearest, most vulnerable, allies' focus, the goal's target |
| Flux | normal, bleed (shield down to drain hard flux), vent now |
| System | use now, hold |

- Retreat is the `back off` stance chosen at every re-plan, not a bisected time.
- **Rollout continuation.** In the sim, a candidate intent is flown only for the first decision window
  (`v4Window`, 1 s). After that each CAT ship follows a cheap stand-in for what v4 would choose later, decided every
  0.5 s: a learned multinomial logistic model (plan2 `RolloutModel`; stance and flux softmaxes, a system logistic, a
  conditional logit over target candidates) on the ship's own state (flux, hull, armor, incoming raw over the last
  1.5 s, the threat on it, its target's state, its stance and how long it has held it). It is fitted offline
  (tools/v4/fit_rollout.py) on v4's own and its reference search's published intents, and refitted on the decisions
  made under it until agreement and regret settle. Why: M0 flew the intent all horizon with a contingency alone (back
  off after an overload or under a hull floor); pressing then looked suicidal, and v4 backed off with 34 % of ships
  against v3's 9 % (M0, p6 captures).
  - **M1 result (2026-11-24, p6 captures, 539 measured snapshots a round):** the stand-in fitted on v4's published
    stances is stance persistence: on held-out seeds it never predicts a change (v4 changes stance at 8.5 % of
    ship-snapshots; aggregating the states of five rounds, DAgger-style, and up-weighting change rows 10x gives
    predicted changes with 11 % precision, the base rate). v4's warm-started stance changes depend on its search
    history, not on the ship's state, so "stance unchanged" is the ceiling of +2 / +4 s consistency (r1: 88.8 / 82.4 %
    vs 88.9 / 82.5 %). Cold-search labels (no warm start) are a function of the state but come from a search that
    covers a quarter of the candidates at 48 sims: they press 87 % of the time, and a stand-in fitted on them
    mismatches warm v4 (consistency 47 %, regret +0.12 of the ref-default gap). Kept: the r1 stand-in (persistence for
    stance, a learned flux / system / target part).
- **The back-off share is the press stance's fault (M1 diagnostic, tools/replay/V4BackDiag.kt).** v4 backs off with
  34-37 % of ships against v3's 9 %, and the 480-sim reference with 30 %: the value, not the search, wants it. For the
  ships v4 backs off, under fresh salts: pressing instead loses 6,300 fleet value at 10 s and 10,800 at 20 s (better
  in 29 % / 36 %); a symmetric value (every enemy's cost at CAT's own weights) changes little (-3,500); pressing a whole
  cluster's backers together is no better per ship (not a coordination trap); enemy flux and overloads barely move
  (+0.13 ships' worth of flux). But the same ships **flown by vanilla's AI** (the mimic) lose only 1,235 against backing
  off and beat it in 44-49 % of draws. Raw taken / dealt over 10 s: press 5,107 / 1,658, vanilla 1,761 / 1,094, back
  1,305 / 541. CAT's press (close to the approach range, Pursuit) walks into fire; vanilla's maneuver strafes at its
  range and backs off on its own flux. Both sides of the same vanilla-vs-vanilla captures back off ~33 % in the sim, as
  if they were CAT: pressing is bad for whoever presses, because press is badly flown.
  **Proposed fix:** a fourth stance, **fight as vanilla** (the ship's own BasicShipAI maneuver for the window; in the sim
  the mimic flies it, in the frame AI CAT hands the ship's movement back to vanilla), and press re-specified as
  "vanilla's maneuver at a shorter range" rather than Pursuit's approach. The default intent becomes fight-as-vanilla.
- **Contingency.** An overload begun in the run or hull under the floor backs the ship off for the rest of the run,
  over the stand-in: the emergency branch.
- The goal filters the set: `RETREAT` allows only back off; `HOLD_AREA` forbids stances that leave the area; and so
  on.
- Everything finer (aim, shield facing, steering, firing) is deterministic policy, identical in the sim and in the
  frame AI.

### 6.2 Search

- Split CAT ships into **engagement clusters** (ships that share enemies within weapon reach plus a margin). Clusters
  only let one pass change several ships at once; they are **not scored independently**. Every candidate is judged on
  the whole fleet's value, paired draw by draw: a change reaches other clusters through the enemy fire it frees or
  draws (M0, p6 seed 2 at 57.3 s: one ship backing off moved a death onto a ship of another cluster, and per-cluster
  scoring forecast a 38,000 gain that fresh salts didn't show). Ships a change doesn't touch give the same value under
  the same salt, so whole-fleet scoring costs no noise. When a pass changes more than one cluster, the combined intents
  are simmed again and kept only if they score at least as well as the best single change.
- Per cluster, start from the incumbent intents (carried from the last snapshot, adjusted by any new goal).
- **Coordinate ascent:** each candidate changes one ship's intent. All candidates of a pass, under all K salts, run in
  parallel on the worker pool. The best change that passes the acceptance rule (§6.3) is applied; then the next pass,
  until the budget runs out or nothing passes.
- Order candidates by expected gain: ships in trouble first, then ships whose last pass had a near-miss.

### 6.3 Judging under noise

- **Shared salts.** The incumbent and every candidate run under the same K salts (K = 3-4 to start). Draw by draw, they
  share the same luck in everything the change doesn't touch, so the paired difference is far less noisy than either
  score.
- **Score.** `mean(value) − λ · risk`, where risk is the mean of the worst draw's shortfall, plus explicit penalties for
  the share of draws with a death or an overload (deaths priced as in the loss weighting).
- **Acceptance.** A candidate replaces the incumbent when its paired gain is positive in at least K−1 of K draws and
  the mean gain beats the paired spread (a one-sided test). That one rule replaces `switchMinGain`, `switchGainShare`,
  `tieBand`, the flux tie-break and the verify stage.
- **Adaptive K.** When a candidate is close to passing, or a draw shows a death, add salts for that pair before
  deciding.

### 6.4 Model error

Salts only cover the sim's own randomness. Model error is handled two ways:
1. **Fix biases in the sim** through the vanilla-vs-vanilla loop (landed damage, target evasion, routes).
2. **Perturb what is known to be uncertain:** each salt also jitters enemy target choices and headings within the
   measured error (from the vanilla loop's per-hull numbers). The risk term then covers the real spread, not the
   sim's alone. The jitter size is calibrated so the sim's salt spread matches the real error.

### 6.5 Per-battle bias calibration

Each forecast is compared with what happened 10 s later (the snapshots already in hand). Running corrections are kept
per side and per engagement: a landed-damage scale (sim landed vs real, by delivery) and an evasion factor (sim vs real
miss share on moving targets). They scale the sim's damage in later forecasts of that battle, and the risk jitter
(§6.4) widens where the residuals are large. The vanilla-vs-vanilla loop fixes what is systematic across battles; this
covers what is specific to one battle (its ships, loadouts and officers).

## 7. Value

One value function, used by both layers:
- **Horizon value:** dealt − cost over the 10 s rollout, with the user's weights (armor cheap, hull expensive, deaths
  worst; memory `cat-loss-weighting`), pooled per cluster (§5.5).
- **Terminal value:** the state at +10 s, valued by a regression learned from real futures, not hand weights. This
  stops moves that look good at 10 s and fail at 12 s.
  - The pairing tool (tools/v4/futures.py) pairs each real captured snapshot with what really happened after it in
    the trace: own and enemy hull, armor and flux lost, deaths and damage dealt over the next 20 / 40 / 60 s,
    discounted, per side and per cluster.
  - V(state) is fitted on those outcomes with the stand-in's feature style (flux, hard flux, hull, armor, threat,
    support, exposure; per ship, summed per side), holding out whole seeds; its held-out error is reported against
    the hand-weighted term.
  - Data: the vanilla-vs-vanilla captures with either side as "own" (vv-capture7, vv-capture8) and the v3.5 CAT runs.
  - It is real ground truth, unlike the stand-in (§6.1), which imitates v4. Score adds V at the forecast's end.
  - **M1 result:** held-out R^2 0.35 at 60 s (hand weights 0.11). With it on (r1T against r1, same stand-in), regret
    as a share of the reference-default gap 0.25 vs 0.31 (paired on the same snapshots; the two objectives differ, so
    this is indicative), v4 ahead of v3 under v3's own continuation in 70 % of snapshots (56 % without), back-off
    share 33.8 % (36.9 %). Kept on.
- **Incoming-fire forecast and re-plan vents** (`v4Forecast`, §6.1 sims): regret 0.21 vs 0.27 with it off (paired
  diff -0.066 +- 0.029, n 490), the fresh draws within twice the salt noise of the reference 49 % vs 37 %. Recommended
  on (the knob's default is still 0 until the coordinator flips it).
- **Adaptive K** (`v4AdaptK` 2) at 48 sims: no gain (+0.025 +- 0.023): its extra salts cost candidates.
- **Fleet terms:** objective control (§5.6), covering retreats (§5.3), escaped enemies (§5.3), order compliance
  (§5.2).
- About 5-8 weights. They are fitted from captures where possible (which terminal states preceded deaths), else tuned
  by win rate.

## 8. Frame AI

Unchanged in what it owns (steering, shields, vent execution, weapons each frame). Its movement now goes through the
controller seam (§8.1, `plan/Controller.kt`), the same call the sim's CAT steering makes. Changes:
- it reads the intent (stance, target, flux, system) instead of a retreat time, a branch and rules;
- it reads the goal for movement between fights (`TRANSIT`, `HOLD_AREA`, `ESCORT`, `RETREAT`);
- it keeps reacting to what only it can see this frame (a missile about to hit, a shield flip).

### 8.1 Learned micro-controller (decided 2026-11-24)

The frame AI's low-level control becomes a learned policy instead of hand rules or a vanilla-maneuver override.
- **Outputs per frame (small set):**
  - engine commands: accelerate, backwards, strafe left/right, turn left/right, decelerate;
  - shield on/off and facing;
  - system use;
  - vent;
  - fire groups.
- **Inputs:**
  - the ship and field state;
  - the time in the current state, maneuver elapsed/duration, AI flag expiries;
  - the planner's forecast: incoming damage by direction and time, salvo arrivals, overload timing, enemy positions
    at +2-4 s.
- **One controller.** The same policy runs in the frame AI and in the sim.

**Noise, and how each kind is handled:**
1. **Vanilla's own randomness:** the same state can lead to different actions. The model predicts calibrated
   probabilities, not an argmax. The ceiling on imitation accuracy is the sim-vs-sim decision agreement under other
   salts.
2. **Noisy forecast features:** a single sim draw has a wide spread. Run the K shared salts and feed each forecast
   feature as mean and spread; the spread is itself an uncertainty input.
3. **Correlated frames:** many frames hold few decisions.
   - Validate with group k-fold by seed and battle, never by frame.
   - Sample at decision points, or model switching directly (the hazard model below).
   - Include the time in the current state as an input.

**Techniques, in order of value:**
- **Gradient-boosted trees (LightGBM/XGBoost), one head per output:** classifiers for the discrete outputs,
  regressors for the continuous ones (Huber loss). They suit vanilla's if/else thresholds and missing features; use
  monotonic constraints where the sign is known (more incoming flux never lowers P(shield on)).
- **Hazard formulation for switches:** predict P(switch this frame | state, time in state) instead of the state
  itself. This targets the decision-diff finding that the sim changes its mind where reality holds.
- **Regularised logistic regression with spline features:** the baseline. If the boosted trees don't clearly beat
  it, the features are the problem.
- **Shallow decision trees (depth 4-6) as rule extraction** on vanilla's decisions. They feed the fidelity loop too:
  where the tree's rule differs from the sim's code, there's a mimic bug.
- **Feature analysis:**
  - permutation importance and SHAP on the boosted models;
  - partial-dependence plots;
  - a feature that is too good usually leaks the future.
- **Bagging and ensembles** (random forests, seed-averaged boosted models) to cut variance under label noise.

**Pipeline:**
1. The PatchLib decision logger (`.devtools/decisionlog`, local only) records vanilla's per-frame commands and the
   feature vector; the sim mimic gives the same for free.
2. Behaviour cloning: a baseline that matches vanilla.
3. Improvement with sim labels:
   - advantage-weighted regression, with samples weighted by sim-estimated advantage over the other actions;
   - fitted Q iteration with trees (tree-based batch RL; Ernst et al. 2005) for the small action set;
   - cross-entropy method for the controller's few tunable parameters.
4. Candidates are always compared under common random numbers (the same salts). That is the biggest variance cut and
   matters more than the learner.

No GPU is needed at this data size. The vanilla mimic stays the baseline to beat; v4's search keeps choosing the
intents and parameters.

**The seam, built (M2 structure, 2026-11-24; `plan/Controller.kt`):**
- `ShipController.control(ControlInput, ControlCommands)`. In: `ControlIntent` (stance press / hold / back, target,
  flux, system, goal code) and the ship and field state (`SteerView` + self, hold range, top speed, flux, hull,
  shield / vent / overload / system state, time in stance). Out, per frame: desired velocity and facing, engine bits
  (`Thrust`), turn, shield on/off and facing, vent, system, fire groups. Every channel has a "leave" value: the host's
  own rule decides it.
- Both hosts call it: the frame AI (`FrameAI.move`, through `Controllers.inGame`, which refuses offline-only
  controllers) and the sim's CAT steering (`VanillaSim.CatSteering.move`). The sims pick it per run
  (`CatPolicy.controller`, `Options.controller`).
- **#1 `CatSteerController`:** today's press / hold / back steering (`Steer.velocity` on the host's view), engines only.
  The shield, vent, system and weapons rules stay in their hosts for now (CAT's shield rule, the vent and mobility
  orders, autofire); a learned policy takes them over channel by channel. Proof that the seam changes nothing: the
  M1-config replay before and after the change gives the same numbers on every snapshot (§12 status).
- **#2 `MimicController`, offline only:** the vanilla mimic flies the intent. The ship goes to the mimic's own AI
  (it isn't a CAT agent in the run); its target is held as an ordered target and, under back off, vanilla's back-off
  flag is set for the decision window (`v4Window`); the intent's vent, bleed and system are applied at t = 0; after the
  window vanilla decides (the stand-in's continuation is vanilla). Selected by the replay's `REPLAY_V4_CTRL=mimic`;
  never the game's.
- **The learner's record:** `ControlRecord` (snapshot time, ship, sim time, controller, intent, the
  `ControlFeatures.NAMES` vector, and the commands: engine bits, turn, shield, vent start, system start, fire groups).
  The sim logs one per ship every 0.25 s behind `REPLAY_V4_CTRLLOG` (off by default; reads only). Sim commands are read
  off the motion over the step (`Thrust.choose` from the velocity before to the one after), not given by the code:
  the PatchLib logger will record the game's own. Not in the features yet: the planner's forecast of enemy positions
  at +2-4 s and the mean / spread over the K salts (§8.1 noise 2); fire groups aren't recorded (-1).

## 9. Sim and capture work

| Need | Where | Notes |
|---|---|---|
| Objective state (position, type, owner, capture progress, capturing side) | capture, snapshot | One new game capture needed |
| Objective capture rules and bonuses | sim | Vanilla's capture timing; bonuses as stat effects |
| CAT ships' own assignments | capture | Already captured for vanilla ships (`VanillaInfo.assignment`) |
| Retreat starts (orders, fleet withdrawal, low CR) | sim, vanilla mimic | Validated in the vanilla-vs-vanilla loop, like any vanilla behaviour |
| Ships leaving the map | sim | Removed when they reach their edge; counted as escaped, not destroyed |
| Fleet-level state (deployment points, command points, reinforcements) | capture | Needed for objective value and long fights; later |
| Model-error jitter sizes | vanilla-loop tools | Per hull from the per-hull error tables |

Retreat starts and objective capture are vanilla behaviours too, so they go into the vanilla-vs-vanilla loop's
queues before v4 relies on them.

## 10. Budget

- A full sim is about 200 steps of 0.05 s over the whole field. The cost scales with candidates × K × clusters.
- **Planning per cluster** shrinks each sim: ships outside the cluster and its reach are frozen or flown by a cheap
  model.
- **A lower-detail mode** for far ships (no per-shot weapons, averaged damage) may be needed to afford K = 3-4.
- The budget per snapshot sets the number of coordinate passes, not which mechanisms run. Measure sims per second on
  the smoke machine before choosing K and the pass count.
- **M1 budget study** (offline, p6, learned stand-in + terminal value, K 3; regret as a share of the reference-default
  gap, paired on 506 snapshots):

  | v4Sims | regret | within 2 noise of ref | curse | stance flips | v4 ahead of v3 (v3's continuation) |
  |---|---|---|---|---|---|
  | 24 | 0.45 | 25 % | 0.11 | 6.3 % | 63 % |
  | 48 (default) | 0.29 | 37 % | 0.15 | 10.3 % | 70 % |
  | 96 | 0.15 | 57 % | 0.20 | 15.8 % | 77 % |
  | 192 | 0.13 | 61 % | 0.24 | 19.3 % | 78 % |

  The knee is near 96 sims. More search also flips stances more and raises the curse (more candidates tried, the
  best one's forecast more inflated). The reference converges: at 480 or 960 sims it stops after about 250 (nothing
  passes), and 960 changes regret by -0.001 +- 0.001. Whether 96 sims a snapshot fit the frame budget is still to be
  measured on the smoke machine.

## 11. Measuring

1. **Offline decision quality** on CAT captures, no game runs:
   - **regret:** each published intent scored under fresh salts against the best alternative found by a large search;
   - **winner's curse:** forecast gain at publish vs gain under fresh salts (the `v3plan12-resim` measurement);
   - **stability:** how often a ship's intent flips between consecutive snapshots without its situation changing.
2. **Fidelity** stays the vanilla-vs-vanilla loop's job.
3. **Win rate** against vanilla on the usual seeds, then against v3.5 CAT, decides.

## 12. Migration

| Step | Content | Done when |
|---|---|---|
| M0 | `plan2/` package behind a switch; intents, one cluster, K salts, coordinate ascent; frame AI reads intents | Runs offline on CAT captures; regret and curse measured against v3.5 |
| M1 | Rollout continuation (learned stand-in), acceptance rule, adaptive K, learned terminal value (§7), incoming-fire forecast and re-plan vents in the sims, budget study | Offline regret below v3.5's in both continuations; no new deaths in replays. **Status 2026-11-24:** offline regret below v3.5's in both continuations (v4 ahead of v3 under v3's own continuation in 70-78 % of snapshots, by +4,500 to +7,200); stand-in = persistence (§6.1); terminal value and v4Forecast help, adaptive K doesn't at 48 sims; the back-off share (34 %) traced to the press stance's flying (§6.1), fix proposed, not built; "no new deaths" not yet checked |
| M2 | Fleet layer: clusters, balance of power, freeing and reassigning ships; the tactical → fleet feedback channel and its history (§5.7); per-battle bias calibration (§6.5) | Replaces safe-retarget / divert; win rate ≥ v3.5  **Status 2026-11-24 (structure, offline, untuned):** the controller seam (§8.1) with CAT's steering (#1, proved identical: 539 of 539 measured p6 snapshots and every feature file unchanged) and the mimic stand-in (#2, `REPLAY_V4_CTRL=mimic`); the learner's record (`REPLAY_V4_CTRLLOG`); plan2 `Fleet.kt`: per-cluster feedback from the published intents' K draws, engagement history (25 s, followed by shared enemies), balance of power, walls (walled / won) freeing ships, reassignment as a goal target the tactical layer judges as a candidate, per-side calibration of landed damage (`REPLAY_V4_FLEET`, `REPLAY_V4_CALIB`). M1's "no new deaths": CAT deaths per fresh draw v4 0.051 against v3 0.191 (v4's continuation) and 0.062 against 0.092 (v3's); v4 has more deaths than v3 in 11 (23) of 539 snapshots. First M2 round (p6, mimic stand-in, paired 410 snapshots, fleet + calibration against the stand-in alone): nregret 0.425 vs 0.412 ±0.030 (no gain), v4 ahead of v3 under v3's continuation 68 % vs 73 %, CAT deaths per draw 0.080 vs 0.076; per battle 54-125 fleet cycles, 121 walls and 76 won fights over the six seeds freed 335 ships, the next decision took 189 of the 351 goals' targets. Calibration: even per ship, the 10 s forecast's |ln real / sim| is 2.9-3.6 and the scale doesn't reduce it; parked behind REPLAY_V4_CALIB (off) until a better sample (longer windows need longer sims) |
| M3 | Orders and goals | CAT ships follow assignments; breaks traced and justified |
| M4 | Retreats (starts, values, chasing) | Vanilla-loop retreat starts within noise; escaped enemies valued |
| M5 | Objectives (capture state, sim, value) | New capture; points contested as vanilla does |
| M6 | Model-error jitter calibrated; v3 planner removed | Win rate above v3.5 on all seeds |

The v3.5 planner stays the default until v4 beats it.

**v4 in the game (2026-11-25, behind `v4Live`, default 0).** With `v4Live=1` the battle's planner runs plan2's tactical
search (plan2 `Live.kt`, `V4Live`) on its own thread (`CAT-v4-search`, the sims on the planner's pool: `workers` 4
threads in all) with the r1T configuration: the rollout stand-in `rollout-r1.json` and the terminal value `terminal.json`,
shipped in `data/config/combataitweaks/v4/` and read by the game's loader (planner `V4Game`, plan2 `ModelJson`:
bit-identical to the offline reader). A search starts on the first snapshot at least `v4Every` (0.5 s) after the last
search's snapshot, once the last one has finished; every snapshot (0.1 s) re-publishes the held intents as the frame AI's
orders: back off as a retreat, the intent's target (else the nearest now), the approach range plus the hold stance's
stand-off, the bleed left, the vent within `maxVentAge` of the decision's first publication, the system order once, the
decision's first draw as the incoming forecast moved to the snapshot. v3.5 keeps the CR retreats, the captures and the
dev hooks; the fleet layer and the calibration stay off. Offline check (replay model `v4-live`, p6, 1,077 snapshots):
the in-game path publishes the same intents, sims and planning draws as V4Measure's v4 on every snapshot, and its orders
agree with the sim's reading of the intents on all 11,285 ship-snapshots. Cost of one search (45 sims, 4 threads, three
replays at once on 16 cores): mean 258 ms wall, p50 198, p90 493, p99 1,209; 101 / 255 / 354 ms with up to 6 / 7-12 /
13+ CAT ships. At the tuning games' x3 that is a decision every ~0.8 s of game time (p90 1.5 s); at x1 `v4Every` binds.

## 13. Open questions (with my recommendation)

1. **How strictly do CAT ships obey orders?** Recommendation: soft with a high bar (§5.2): break only when every
   compliant intent risks death or overload, and trace every break.
2. **Re-plan cadence.** Recommendation: every snapshot, with an intent held at least 1 s unless trouble appears.
3. **Retreat as an intent or a rule?** Recommendation: an intent (the back-off stance) plus the goal `RETREAT` for
   orders and fleet decisions; no separate timing search.
4. **K and the sim budget.** Recommendation: K = 3 with adaptive extra draws, sized after measuring sims per second;
   add the lower-detail far-ship mode only if K = 3 doesn't fit.
5. **Risk weight λ.** Recommendation: start from the loss weighting's death price; fit on offline regret, then win
   rate.
6. **Fleet-layer scoring: rules or sims?** Recommendation: rules and the balance-of-power numbers first, with one sim
   per candidate reassignment only when two goals are close.
