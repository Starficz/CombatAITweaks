# CAT v3: a frame AI and one fleet planner

Draft, 2026-11-17. This is a design from first principles, based on the user's outline. Nothing is built yet.
"v3" because `CombatAIv2` and `docs/v2-plan.md` already exist.

## 1. Why start over

The current AI grew one layer at a time, and each layer patched the one before:
- per-ship option forecasts (`predictor/`: CLOSE / HOLD / BACK_OFF branches);
- rule stacks in `decide/`;
- the commit plan, with sticky fallback and doom checks;
- the high-flux shield windows;
- steering vanilla through AI flags.

No single layer owns a decision, so a trace can't tell which one made a call. Run 36 showed what this costs:
- The forced back-off shields barely held. The shield was down for no deliberate reason 14% of the time in run 36,
  against 16% before.
- The high-flux choice flipped in 81% of consecutive episodes.

The closest ancestor of this design is `sim/Commit.kt`, which already bisects retreat times. v3 keeps that idea
and drops everything around it:

| Commit plan now | v3 |
|---|---|
| Runs beside the per-ship option forecasts, and MoveController blends the two | The only source of fleet decisions |
| Fallback is sticky until the ship has vented | Nothing is sticky; every sim re-derives everything |
| Doom check: a solo sim per ship in trouble | None. A ship whose bisection reaches "retreat now" and still overloads just retreats |
| Trouble means overload, hull loss, or a bad armor trade, for every ship | Shielded ships: overload. Shieldless ships: an unfavourable trade (§7.3) |
| Searches a vent offset on the way back (bisected and judged) | In the sim, a retreated ship vents in the first damage-free gap the previous sim showed, then advances. That vent is assumed, not judged (§5). Only the real vent ("vent now?") is tested, in the next sim |
| CAT paths precomputed by `World.fleet`, outside the coupled loop | CAT ships move inside the coupled loop, using the same steering function as the live ship |
| Starts over every batch | Warm-started from the last plan |
| Several worker threads | One planner thread |

## 2. Principles

1. **Two systems, two jobs.**
   - The *frame AI* runs on the main thread every frame. It owns what needs the newest information and affects only
     its own ship.
   - The *fleet planner* runs on one background thread. It owns what changes the situation for the whole fleet.
2. **The planner only decides fleet-level things.** For each ship: when it stops advancing (its retreat time), and
   whether it may vent now. Target choice is "closest" for now, and is the first candidate for the planner to search
   later.
3. **The frame AI treats the planner's output as ground truth.** It doesn't second-guess the plan with its own
   forecasts. It only adds what it can see this frame and the planner can't, such as a missile about to hit.
4. **Only the near term needs to be accurate.** The planner's output is a few numbers per ship. A forecast error at
   +8 s matters only if it changes what the ship does in the next second.
5. **Nothing is sticky.** A ship told to retreat on one sim can be told to advance on the next.
6. **No special cases up front.** No doom check or hull limit until traces show one is needed. The one exception is
   the trade rule for shieldless ships, which can't overload from hits, so "overload" says nothing about them.
7. **Pull in deliberately.** v3 code never imports `decide/` or `predictor/`. Each old part is read and reviewed
   before v3 uses it (§10).
8. **One writer per control.** Each control (movement, facing, shields, vent) has exactly one owner each frame, and
   a trace checks that what we commanded actually happened.

## 3. Overview

```
 main thread, every frame                          planner thread (one, back to back)
┌──────────────────────────────┐   snapshot     ┌────────────────────────────────────────┐
│ capture (when asked)         │ ─────────────▶ │ warm start: carry the plan forward     │
│                              │                │ sim 1:    validate the carried plan    │
│ frame AI, per CAT ship:      │                │ sims 2-k: bisect retreat times         │
│  steer(), shields, vent,     │ ◀───────────── │ sim k+1:  vent test for candidates     │
│  hand target to weapons      │ orders (atomic,│ publish after every sim                │
└──────────────────────────────┘  every sim)    └────────────────────────────────────────┘
```

- The planner pulls snapshots. When it starts a cycle, it asks for one, and the main thread captures it at the end
  of the next frame.
- At about 6 sims of about 12 ms each, that is a fresh snapshot every 80-150 ms (5-10 frames).

## 4. What the two systems share

**Snapshot** (main thread to planner): the full sim input at time `t_s`. This is today's `Snapshot` content:
- ships, weapons, defenses, missiles and shots in flight;
- vanilla AI state (personality, maneuver target, flags);
- map bounds.

It drops the commit schedules and adds each CAT ship's current order and vent state.

**Orders** (planner to main thread): one immutable object, swapped in through a `@Volatile` reference after every sim.

| Field (per CAT ship) | Meaning |
|---|---|
| `snapTime` | `t_s` of the snapshot the sim ran on |
| `target` | id of the enemy the planner had it advance on |
| `safeRetreat` | latest retreat time known not to overload, in seconds after `t_s` (∞: advancing for the whole horizon is fine) |
| `unsaveable` | it overloads even when it retreats now |
| `ventOk` | the vent test passed in this snapshot |
| `overloadAt` | predicted overload time under the published plan (for traces) |

## 5. One sim run

The coupled loop is today's `VanillaSim`: everyone decides, moves, fires and takes hits each step, with flux
feeding back. The step is `DT` = 0.05 s and the horizon is 10 s to start (Tuning's current default). Since only the
near term matters, a longer horizon would mostly cost time.

**Enemies** follow the vanilla-mimic rules exactly as now (`docs/vanilla-ai/`).

**CAT ships** follow a per-ship policy: `retreatAt` (seconds, or ∞) and `ventNow` (true or false).

- **Advance** (before `retreatAt`):
  - Target: the closest enemy non-fighter, by edge-to-edge distance, re-picked every 0.5 s of sim time.
  - Desired range: the ship's engagement range, i.e. the range its main DPS reaches. `Pursuit.approachDistance` is
    the candidate, reviewed when it's pulled in.
  - Moves with `steer()` (§6).
- **Retreat** (from `retreatAt`):
  - Moves away from the reach-weighted centroid of the enemies that can reach it, still through `steer()`, so it
    avoids obstacles.
  - Faces the nearest threat and keeps firing.
  - **Vents at its sim vent time** (below), then advances again once the vent is over and its shield is back up.
- **Shields:** always up, except while overloaded or venting.
  - Omni shields face the largest incoming source; front shields follow the ship's facing.
  - Hard flux doesn't dissipate while shields are up, unless a skill or hullmod says otherwise.
  - This is deliberately pessimistic. The frame AI drops shields when it's safe, and the planner doesn't model that.
- **Sim vent time.** It comes from the *previous* sim's record of what this ship took. The sim can't look ahead
  inside its own run, but the last run already shows when damage arrives.
  - It's the first time t ≥ `retreatAt` where the previous sim shows ~0 raw incoming damage over
    [t, t + vent length + raise time].
  - The vent length is the game's vent time for the ship's flux at t in that sim.
  - The 2 s rule applies: while any of the ship's weapons is in range of an enemy ship, a vent of 2 s or less is
    skipped and the next gap is used. Out of range there is no minimum.
  - No previous sim, or no gap within the horizon: no sim vent, and the ship stays retreated.
  - **This vent is assumed, not judged.** It's there so the sim fleet gets the ship back, which keeps its allies'
    retreat times honest. It isn't a real decision, so nothing validates it, and damage the ship takes during it
    isn't trouble.
- **Vent:** lasts as long as the game's vent time for that flux. Shields stay down until the vent ends plus the
  raise time. The ship keeps retreating during the vent and advances after it.
  - `ventNow` means the vent starts at t = 0 instead. This is the real-vent test (§7.2), and the only vent that's
    judged.
- **Friendly-fire hold (new, both sides).** Vanilla weapons hold fire when an ally is in the line
  (`docs/vanilla-ai/gunnery.md` §6). The sim leaves this out today (gunnery.md line 302). Without it the sim can't
  see firing-line problems, and those are half the reason movement is planned in the sim at all.
- **Outputs per CAT ship:**
  - the first overload time, or none within the horizon;
  - when its vent started and ended, if it vented, and the armor and hull it lost during the vent;
  - per step: shield flux taken, armor lost, hull lost, and raw incoming damage;
  - per step: what it has dealt (for the trade rule, §7.3);
  - whether it died.

## 6. Steering: one function for the sim and the live ship

`steer(self, view, order) -> (desired velocity, facing)` is pure. The sim calls it for each CAT ship every 0.25 s of
sim time. The frame AI calls it every frame with live state. Because both run the same code, the path the planner
assumed is the path the ship flies.

The algorithm picks among sampled velocities, the dynamic-window approach common in robot navigation, with a
velocity-obstacle collision check:

1. **Goal point:**
   - Advancing: the point on the desired-range ring around the target nearest to the ship, nudged sideways if an ally
     blocks the line from there to the target.
   - Retreating: a point well along the retreat direction.
2. **Candidates:** about 16 headings × 2 speeds, limited to velocities reachable in about 0.75 s under the ship's
   engine limits (`Motion.EngineLimits`).
3. **Score each candidate** by flying it in a straight line for 1.5 s, with everyone else at constant velocity:
   - A collision (sum of radii plus a margin) rules it out, or ranks it last if every candidate collides.
   - Penalty: its own line to its target passes through an ally.
   - Penalty: it crosses an ally's line to that ally's target.
   - Reward: closing on the goal point.
4. **Output:** the best velocity. `Motion.steerToVelocity` (sim) or engine commands (frame AI) carry it out.
   - Facing: toward the target, or a broadside angle for broadside hulls (the sim already models vanilla's
     broadside facing).

Why this over the alternatives:
- Potential fields get stuck in local minima and oscillate.
- ORCA assumes every agent cooperates in avoiding, and the enemies don't.
- Sampled velocities respect acceleration limits by construction, and they're easy to trace: we can log the winner
  and the runner-up.

Cost: about 32 candidates × about 40 nearby ships, for 15 CAT ships, re-steered every 5 steps over 200 steps, is
about 0.8M pair checks per sim, a few ms. Ships beyond 2 × (speed × 1.5 s + radii) are skipped. Fighters are ignored
as obstacles. Hulks and asteroids count.

## 7. The planner loop

### 7.1 State per CAT ship, kept across snapshots

Times are kept in **absolute game time**, so a warm start is just `rel = abs - t_s` (clamped at 0). There is no
shifting bookkeeping.

- `safe`: the latest retreat time known not to overload (∞: advancing for the whole horizon was fine; none: no
  evidence yet).
- `fail`: the earliest retreat time known to overload (none: no evidence).
- Evidence times for both. Evidence older than `E` (1.5 s to start) expires. That lets retreat times move later
  again when the situation improves, and earlier when it gets worse.
- `try`: the retreat time to test in the next sim.

### 7.2 One cycle

```
loop:
  s = take a snapshot                         # planner asks; main thread captures next frame
  expire old evidence; convert to times relative to t_s
  # sim 1: validate the carried plan as a whole
  run sim(s, retreatAt = safe_i, no vents); update brackets; publish
  # sims 2..k: bisect, every ship at once
  while some ship is unsettled and k < 8 and age(s) < 0.5 s:
      run sim(s, retreatAt = try_i); update brackets; publish
  # vent test (the real vent): ships whose damage-free gap starts now
  cands = ships with flux > 0 whose last sim shows ~0 raw incoming over [0, ventLength + raise],
          and that pass the 2 s rule (§5)
  if cands not empty:
      run sim(s, retreatAt = safe_i, ventNow = cands)
      ventOk_i = armor + hull lost during [0, ventEnd + raise] <= a small threshold; publish
```

There is no minimum flux for a vent. The only floor is the 2 s rule: a vent of 2 s or less is skipped while any of
the ship's weapons is in range of an enemy ship.

### 7.3 Trouble

Trouble is what the bisection pushes retreat times earlier to avoid. It only counts **until the ship's sim vent
starts** (§5). Once it's retreated and venting, it's known safe for the near term: anything after that (damage
during the assumed vent, a second overload after it advances again) is ignored. There's no second bisection for
that ship within a sim.

- **Shielded ships:** trouble is an overload.
- **Shieldless ships:** trouble is the first time the trade turns unfavourable:
  - **lost** = its armor + hull lost so far;
  - **dealt** = its credited share of every enemy's armor + hull lost so far, credited by raw damage delivered, plus
    the enemy's whole worth once it dies (the credit rule in today's `CommitPlanner.dealt`, to be reviewed);
  - trouble when lost > dealt × `tradeRatio` + `tradeSlack`, both tunable. Start at 1.0 and a small slack, so it
    doesn't trigger on the first stray hit before its guns land.
  - So a shieldless ship advances only while the trade is favourable. The bisection finds when to retreat before it
    turns unfavourable.

### 7.4 Bisection rules (the user's halving rule, written out)

"Trouble" below is §7.3's.

| This sim's try | Result | Update | Next try |
|---|---|---|---|
| ∞ | no trouble | `safe` = ∞ | ∞ (keep advancing) |
| ∞ | trouble at T | `fail` = T | T/2: retreat halfway to the trouble |
| finite t | no trouble | `safe` = t | (`safe` + `fail`)/2, or ∞ if there's no `fail` |
| finite t | trouble | `fail` = t | (`safe` + t)/2, where no `safe` counts as 0 (now) |
| t < 0.25 s | trouble | `unsaveable` | retreat now; keep testing t = 0 |

- If `safe` ≥ `fail`, the evidence contradicts itself (it is stale, or the ships are coupled): drop the older bound.
- A ship is settled when `fail` − `safe` ≤ max(0.25 s, 0.25 × `safe`). Precision matters only near now: whether
  the answer is 8 s or 9 s, the ship advances either way.

Example: advancing overloads at 10 s → try 5 s → it retreats, its sim vent starts at 7 s, and there's no overload
before then, so `safe` = 5 → try 7.5 s → overload → try 6.25 s → no trouble → settled at `safe` ≈ 6.25 s.
The ship advances. Each later cycle re-validates about 6.25 − elapsed, and the ship retreats once that drops below
1 s (§8).

### 7.5 Coupling

One sim tests every ship's try at once, and one ship's result depends on the others' tries: a ship turning back
moves enemy fire onto its neighbour. This is accepted. Sim 1 of each cycle re-checks the published plan as a whole,
so an inconsistency lasts at most one cycle.

### 7.6 Budget

- Today's sim costs about 12 ms per run under load (`docs/perf-vanilla-sim.md`). Steering adds a few ms.
- A cycle of 1 + about 4 + 1 sims is about 80-120 ms, so orders refresh roughly 8-12 times a second.
- Hard caps: 8 sims per snapshot, and a snapshot older than 0.5 s is replaced.

## 8. Orders: what the frame AI does with them

With `age = now − snapTime` and `retreatIn = safeRetreat − age`:

- **RETREAT** if `unsaveable`, or `retreatIn < buffer` (buffer = 1 s). Otherwise **ADVANCE**.
- **Vent** if `ventOk`, `age < 0.5 s`, and the frame veto (§9.3) passes.
- **No plan yet, or age > 2 s:** vanilla runs the ship (fallback).
- Nothing is sticky. The flip rate (ADVANCE ↔ RETREAT changes per minute) is traced from the start (§11).
  Hysteresis is added only if the traces show dithering.

## 9. Frame AI

### 9.1 What it owns

- **Movement:** `steer()` with live state, plus the planner's target and mode.
- **Facing.**
- **Shields:** up or down every frame from threats it can see now.
- **Vent trigger and veto.**
- **Ship target:** the planner's target, handed to vanilla so its weapon AIs aim at the same ship.

### 9.2 What it leaves to vanilla

- Weapon aiming and firing.
- Ship systems.
- Fighter wings and modules.
- Phase cloaks (until a later milestone).
- Fallback cases: a ship with no enemy within about 3000 plus its reach, the player's ship under manual control, and
  ships retreating from the battle.

### 9.3 Shields and the vent veto (instant data)

- **Shields up** if anything reaches the shield within raise time plus a margin: projectiles in flight on an
  intercept course, beams on the ship, missiles within reach. Otherwise **down**, because hard flux only dissipates
  with shields down.
- **Vent veto:** nothing in flight that reaches the ship within the vent window plus the raise time.

Both affect only this ship, which is why they live here and not in the planner.

### 9.4 Control mechanism

**Recommendation: a wrapper `ShipAIPlugin`.** It wraps vanilla's default AI (`createDefaultShipAI`): call
`vanilla.advance()`, then block or give commands for the controls v3 owns. That makes v3 the last writer by
construction. No AI flags are used as a steering channel; run 36 showed toggles and flags not holding.

- Command order and shield-toggle semantics need a decompile check (starsector-knowledge skill) in M0.
- M0 adds a **control audit** to the trace: commanded against actual shield state, thrust direction and venting,
  every record.

## 10. What to pull in from the current repo

Each part gets reviewed when it's pulled in. Nothing is used wholesale.

| Part | Plan |
|---|---|
| `sim/` damage and defense: `DamageModel`, `Armor`, `Defense` (`DefenseResolver` stepper), `Autofire`/`Volley`, `Missiles`, `PointDefense`, `Systems`, `Motion`, `SimMath` | Keep. Pure and unit-tested |
| `sim/VanillaSim.kt` (enemy side) | Keep the vanilla rules. Replace the CAT side: policy-driven, `steer()` inside the loop. Add the friendly-fire hold |
| `sim/Snapshot.kt`, `SnapshotCodec`, `tools/gen_snapshot_codec.py` | Keep, minus commit schedules, plus v3 order and vent state |
| `capture/*` | Keep. Measure capture cost on the main thread in M0 (never measured) |
| `runtime/FlightRecorder`, `TraceRecorder` (with the death-explosion fix), `HarnessHooks`, `CombatScan` | Keep. Add v3 trace fields |
| `tools/tune_run.py`, trace and report tools, `tools/replay/` | Keep. The runner gets a "v3 planner" mode |
| `sim/Pursuit.approachDistance` | Candidate for the desired range, after review |
| `sim/Field.kt` (`RetreatField`) | Not at first. Pulled in only if traces show simple retreats running into enemies |
| `sim/Commit.kt` | Replaced by §7. Its `judge` overload check is a reference |
| `CombatAIv2`, `decide/*`, `predictor/*`, `sim/Fleet.kt`, `World.fleet`/`branch`, `ShieldWindows`, `Engagement`, `Reaction`, most of `Tuning` | Left behind. They stay selectable for A/B until v3 beats run 34, then get deleted |

**Code layout:** a new package `org.starficz.combataitweaks.v3`, with subpackages:
- `plan`: the planner thread, brackets and orders;
- `steer`: shared and pure;
- `frame`: the frame AI and the wrapper plugin.

A launch switch (`-Dcat.ai=v3`) picks the AI, so the harness and the 7-seed rounds work unchanged.

## 11. How we'll know it works

**Offline** (the planner is pure, so the runner drives it on stored snapshots):
- sims per cycle, and how many cycles end settled;
- ms per sim;
- predicted against actual overload time under the published plan;
- flip rate across consecutive snapshots of one game.

**Trace fields**, per ship record:
- mode, `safe`, `fail`, `try`, `unsaveable`, `ventOk`, plan age;
- control audit (commanded against actual).

Per cycle: sims run, ms, settled or not.

**In game:** 7 seeds (2, 6, 8, 1, 4, 5, 12) against vanilla, compared with run 34, then trace analysis
(`docs/run36-analysis.md` style).

**Questions each milestone must answer:**
- How often do retreating ships overload anyway?
- How often do approved vents take damage?
- How often are allies' lines of fire blocked?

## 12. Milestones

| # | Build | Done when |
|---|---|---|
| M0 | `v3` switch; snapshot pull loop on one thread; wrapper plugin that passes vanilla through; control audit; timing | Games run under v3 with vanilla behaviour. Capture and sim ms measured. A forced-shields test holds 100% in the audit |
| M1 | `steer()`; CAT ships in the sim and the live ships both advance-only on the closest target; friendly-fire hold in the sim | Offline: sim CAT paths match the live paths for a few seconds. In game: no collisions or line-of-fire blocks from v3 steering in the trace. Expected to lose to vanilla; this is the baseline |
| M2 | Retreat bisection, warm start, RETREAT/ADVANCE orders; sim vents (retreated ships vent in the previous sim's first damage-free gap, then advance); the trade rule for shieldless ships | Offline convergence within the budget. 7 seeds against vanilla, compared with run 34 |
| M3 | Vent test plus frame vent with veto | Approved vents take ~no damage in traces |
| M4 | Frame-owned shields (instant threats) | Unexplained shield-down in contact ~0. Hard-flux recovery measured |
| M5 | Tune buffer, horizon, evidence expiry and thresholds; delete the old AI once v3 beats run 34 | — |

## 13. Open questions (with my recommendation)

1. **Several sims per snapshot, or one sim per fresh snapshot?** Several (§7.2). A deterministic sim on one snapshot
   gives the bisection consistent answers. One-per-snapshot is fresher, but it mixes real drift into each bisection
   step.
2. **Trouble beyond overload:** decided (the user). Shieldless ships use a trade rule and advance only while the
   trade is favourable (§7.3). Still open: `tradeRatio` and `tradeSlack`, and whether a share of a kill's worth
   should count before the kill lands. Phase ships stay with vanilla until later.
3. **Retreated ships in the sim:** decided (the user).
   - The problem: with shields always up, a retreated ship never drains hard flux, so it never comes back in the sim.
     Its allies then fight a ship short, overload early, and retreat too early.
   - The fix: the ship vents at the first damage-free gap the previous sim showed, then advances. The vent is
     assumed, not validated, and trouble stops counting once it starts (§5, §7.3).
4. **Hysteresis:** none to start (your call). Measure the flip rate first; run 36's flip problem is the warning.
5. **Is retreating earlier always safer?** Bisection assumes so. Retreating into a second enemy group breaks it, and
   evidence expiry plus the "drop the older bound" rule only limit the damage. If traces show it, test a couple of
   retreat directions per ship instead of one.
6. **Target choice:** closest for now. The frame AI keeps the planner's target until it dies, so the two don't
   disagree.
7. **Threads on the tuning machine:** one planner thread per game, so 6 games use 6 threads. That's fine with
   `cat.threads` gone.
8. **Vent thresholds:** decided (the user). There's no minimum flux or vent length, except that a vent must take
   longer than 2 s while any of the ship's weapons is in range of an enemy ship (§5). Still open: the damage
   threshold for the vent test, "≈ 0 armor and 0 hull" with a small epsilon for stray hits, tuned in M5.

## 14. Status

### M0 (2026-11-17): done

- **Switch:** `--set "ai=3"` gives CAT ships v3 (Tuning `ai`, read when a ship is attached). `v3ForceShields=1` is the
  audit test; `v3Move=0` leaves movement to vanilla.
- **Control mechanism (§9.4), settled by reading the decompiled game (starsector-knowledge skill, 0.98.5a-RC4):**
  - Each frame the engine first advances every ship's AI ("Advancing entity AI"), then each ship's `Ship.advance`:
    AdvanceableListeners, then queued commands whose type is blocked are dropped, then the rest are processed.
  - So whatever runs after vanilla's AI and blocks vanilla's command type before giving its own is the last writer.
  - A wrapper `ShipAIPlugin` around vanilla's AI is impossible: `BasicShipAI.advance` throws unless the ship's AI is
    that instance. v3's AI is a **subclass**, `V3ShipAI : BasicShipAI`, that runs `super.advance()` and then the
    frame AI. It's installed on the ship's first frame with the config of the AI the game gave it.
  - This likely explains run 36's 14% unexplained shield-down: the old `ShieldController` called `toggleOn()` but
    never blocked vanilla's toggle command, which was then processed after it.
- **Audit (listener version, forced shields, seeds 2 and 8):** every audited miss came in the first ~5 s of the round,
  while ships fly in to deploy with controls locked. After that: 0 misses in about 290k ship-frames.
- **Cost:** capture 0.4-0.6 ms average on the main thread (max 30-66 ms); one sim 6-7 ms average (max 144-238 ms) at a
  10 s horizon. Snapshots are now capped at 10 per game second.

### M1 (2026-11-17): code in, first smoke

- **Shared steering:** `sim/v3/Steer.kt` (pure, under `sim/` so the tests and the runner compile it), with unit
  tests. `sim/v3/Policy.kt` holds the per-run CAT policy (retreat times; M1: advance only).
- **In the sim:** `VanillaSim(catPolicy = ...)` moves CAT ships inside the loop (`CatSteering`): closest live enemy
  re-picked every 0.5 s, re-steered every 0.25 s, overloaded ships drift. `VanillaSimParams.friendlyFireHold` adds
  vanilla's line-of-fire hold (gunnery.md §6, simplified); off by default so the current AI's forecasts don't change.
  v3's planner and the runner's `v3` model turn it on.
- **Live:** the planner publishes each CAT ship's target and range; `V3ShipAI` (a `BasicShipAI` subclass) runs
  vanilla, then `FrameAI` flies `Steer` on the frame's positions with engine commands, blocking vanilla's movement
  commands. Shields, weapons and systems stay vanilla's.
- **Smoke (seeds 2 and 8, 120 s, before the friendly-fire hold):** no errors; v3's AI ran on every CAT ship (no
  stale AIs); v3 flew the ships in 99.7% of records; no two CAT ships came within 150 su of each other. ~10 planner
  cycles per game second, capture 0.6-0.9 ms, sim 7-10 ms. Hull lost, CAT / enemy: seed 2 0.66 / 0.18, seed 8
  0.37 / 0.14 — losing, as expected for advance-only with no retreats.
- **Not done yet:** the offline check (runner `v3` model against these traces), the 7-seed baseline.

### M2 (2026-11-17): code in, smoke, 7-seed run started

- **Pure parts:** `sim/v3/Bracket.kt` (the retreat-time search: halving rule, warm-start shift, 1.5 s evidence expiry,
  unsaveable below 0.25 s; unit-tested on the §7.4 example) and `sim/v3/Judge.kt` (trouble: overload for shielded
  ships, the trade rule for shieldless ones, counted only until the sim vent starts; the next sim vent: the first
  quiet gap in the last sim's incoming raw damage, with the 2 s in-range rule).
- **Sim:** `CatPolicy(retreatAt, ventAt)`; a CAT ship retreats from its retreat time, vents at its sim vent time
  (the stepper's scheduled vent), and advances again once the vent is over and its shield is back up.
- **Planner:** per snapshot, sim 1 checks the carried plan (each ship's safe time), then bisection sims until all
  settle or `v3MaxSims` (6) run; orders after every sim. Knobs: `v3Buffer` 1 s, `v3TradeRatio` 1, `v3TradeSlack`
  0.05, `v3MaxSims` 6, `v3Evidence` 1.5 s.
- **Frame AI:** RETREAT when unsaveable or the safe retreat time is less than `v3Buffer` away; the trace's `v3` field
  shows mode, seconds to retreat, and the search state. Real vents are still vanilla's (M3).
- **Smoke (seeds 2, 8, 120 s):** no errors; 1.2-1.9 sims per snapshot; retreating 15% of records; mode flips 8.1
  (seed 2) and 1.7 (seed 8) per ship-minute; unsaveable 1-2%. Hull lost CAT / enemy: seed 2 0.40 / 0.44 (M1
  0.66 / 0.18), seed 8 0.37 / 0.02 (M1 0.37 / 0.14). Single rounds: noise until the 7-seed run.
- **Offline M1 check (runner `v3` model on the M1 traces):** CAT position error 194 / 422 / 817 su at +2.5 / 5 /
  10 s (old model 301 / 599 / 1115); the sim overloads CAT ships ~3x as often as reality by +2.5 s (4.1% vs 1.4%).
  Causes are being analysed (docs/v3-m1-path-check.md).
- **M1 path check results (docs/v3-m1-path-check.md, agent):** most of the headline error wasn't v3 steering. The
  runner scored every owner-0 ship as CAT (phase hulls and `ox` dummies included, which vanilla flies) and counted
  the deploy fly-in. Now the runner groups CAT by the snapshot's own set (others: `own-vanilla`) and
  `REPLAY_FROM=<s>` skips early snapshots. v3-flown ships after 28 s: 44 / 123 su at +2.5 / 5 s (old model 212 / 394).
  The biggest remaining piece is the enemy's motion (vanilla ships err ~220 su at +2.5 s); Medusa's teleport isn't
  modelled for CAT ships.
- **Bug fixed:** `VanillaSim` ignored `InFlightShot.delay`, so a DEM drone's remaining beam ticks all landed in the
  first step (flux jumps to overload at ~0.1 s). The current AI's `fleetVanilla` sim had it too. Delayed shots now
  wait. The 7-seed run n37 started before this fix.
- **Still open:** the sim over-predicts CAT overloads (v3-flown ships, all snapshots: 3.7 / 9.0 / 14.1% by +2.5 / 5
  / 10 s vs 2.0 / 3.1 / 4.1% real). Real CAT shields were down ~20-31% of the time (vanilla's shield AI runs them
  live), the sim keeps them up; sim raw damage landed on CAT is also +18-29% high. This pessimism pulls M2's retreat
  times early.

### M3 (2026-11-17): code in, not yet run

- **Planner:** after the bisection sims, `ventTest`: ships with flux to vent (not venting or overloaded) whose last
  sim shows a quiet gap starting now (`Judge.ventGap(.., 0) == 0`, 2 s in-range rule included) vent at t = 0 in one
  more sim, everyone else on the published plan. `Judge.ventSafe`: armor lost while down (vent + raise) at most
  `v3VentArmor` (0.02) of the armor rating and at most 1 hull. Orders carry `ventOk`.
- **Frame AI (`v3Vent`=1):** v3 owns venting. Vanilla's `VENT_FLUX` is blocked every frame except when v3 vents (a
  block drops every queued command of its type, v3's own included). It vents on an approval from a snapshot under
  0.5 s old, unless the instant veto sees a hostile beam on the ship, a hostile missile that can reach it within
  the vent + raise + 0.25 s, or a hostile shot whose straight path passes within its radius + 30 in that window.
  Trace: `V` vented, `v` vetoed (sampled with the ship record).
- **n37 (M2, 7 seeds, before the DEM-beam fix):** 1 W / 4 L / 2 caps; hull lost CAT / enemy: seed 8 1.00 / 0.05,
  6 1.00 / 0.57, 4 1.00 / 0.65, 2 0.68 / 1.00, 1 0.52 / 0.95, 5 0.79 / 0.88, 12 1.00 / 0.49 (sums 6.0 / 4.6).
  M2 alone is clearly worse than vanilla. Analysis: docs/n37-analysis.md. n38 = M3 on the same seeds.

### M4 (2026-11-17): code in, not yet run

- **Frame AI (`v3Shields`=1):** the shield's on/off is v3's; facing stays vanilla's. Vanilla's toggle command is
  dropped every frame. Up when the instant check (`threatened`, the vent veto's) finds a threat within the raise time
  + 0.3 s; else down so hard flux drains; a raised shield stays up at least 0.5 s. The control audit counts frames
  the shield didn't match.
- **n38 (M3, 7 seeds):** 1 W / 4 L / 2 caps; hull lost CAT / enemy: 4 1.00 / 0.28, 6 1.00 / 0.39, 5 1.00 / 0.20,
  8 1.00 / 0.38, 2 0.61 / 1.00, 1 0.95 / 0.64, 12 0.95 / 0.63 (sums 6.5 / 3.5), worse than n37. Vents: v3 made
  62 vents at flux >= 0.3 (n37's vanilla: 53), 9 of them took > 1% hull (vanilla 1), plus ~760 pointless vents
  at flux < 0.1 lasting ~0.2 s (no minimum by design, left as is).

### Fixes after n37 / n38 (2026-11-17, in n39)

- **Facing back to vanilla** (`v3Facing`=0): v3 kept turning every ship to its target, so front shields missed side
  fire (arc-miss 0.25 of raw vs 0.13 for the same hulls on vanilla's side, n37-analysis). v3 now only translates;
  its thrust is worked out from the current facing. The sim's CAT ships still face their target.
- **Beams were invisible to the vent-gap search:** the sim's per-ship `raw` leaves beams out, so a "quiet gap" could
  be under beam fire. New `Result.rawAll` / `dealtAll` (every delivery); the gap search uses `rawAll`.
- **Shieldless trade rule** now raw taken vs raw landed on enemy ships, shields included (x `v3TradeRatio` + slack).
  Crediting only enemy armor/hull lost gave ships firing into shields no credit (n37: retreats at flux < 0.1,
  ~25 flips per ship-minute, 13 of 14 shieldless ships dead).
- **Trace:** the `v3p` record's sim count is `sims` (it was `k`, clashing with the record-type key).

### After n39 (2026-11-17)

- **n39 (M4 + the fixes above, 7 seeds):** all losses or caps far behind. Seed 2 0.24 enemy hull
  lost (lost at 169 s), seed 1 0.06 (172 s), 6 0.29, 4 0.40, 8 0.99 / 0.52 (cap), 5 0.96 / 0.56 (cap), 12 0.98 / 0.80 (cap). Seed 1's
  first 170 s: 326k raw on CAT armor vs 101k in n37. Cause: M4 raised the shield only for fire it could see in
  flight, so it dropped between volleys and the next shots (beams, close fire) landed before it was back up.
- **M4 shield rule now uses the planner (the user: "a job for the fleetwide predictor to pass more info"):** orders
  carry each CAT ship's predicted incoming raw fire per 0.25 s for 4 s (`Orders.incoming`, from that sim's
  `rawAll`). The shield is up when that prediction has fire landing within the raise time + 0.3 s (counted from the
  snapshot's age), or the instant check sees fire; else down. The vent veto stays instant-only (the 2 s rule).
- **Buffer 2 s** (`v3Buffer`, the user: rather than hysteresis; flips just read as a slower net speed).
- **Prediction trace:** every planner sim writes a `v3s` record (per CAT ship: retreat try, sim vent, trouble, vent
  start/end, overload, flux and hard flux every 1 s, position every 2 s, armor / hull lost; vent-test candidates and
  results). `tools/v3_timeline.py <trace folder> <ship>` lines each snapshot's last bisection sim up against what
  the ship did; `--deaths` lists ships that overloaded and died.

### n40 analysis (2026-11-17): shields from the planner, 2 s buffer, prediction trace

- **Results (7 seeds; the analysis below covers the first 6):** 6 losses and 1 cap. Enemy hull lost: seed 4 0.29, 2 0.72,
  6 0.40, 1 0.36, 5 0.31, 8 0.10 (cap, CAT 0.91), 12 0.68 (lost at 535 s).
- **Shields fixed:** raw landing on CAT armor (first 300 s, all seeds) is 0.44 of all raw on CAT, against 0.55 in n37
  and 0.54 in n39 (the enemy's: 0.40-0.49).
- **Damage output fell:** CAT ships landed 1015k raw on the enemy in the first 300 s against 1490k in n37, while
  taking 1675k (n37: 1741k). Not explained yet.
- **Overloads are seen coming:** of 139 overload onsets, 134 were predicted (within 2 s of the real time) in the
  15 s before; median warning 5.5 s, 81 with >= 4 s.
- **But the sim under-predicts fast flux climbs by about half:** where real flux rose > 0.2, the sim predicted
  0.18 of a real 0.32 rise at +2 s and 0.19 of 0.35 at +4 s (overall bias ~0). Example (seed 6 Sunder): from 147
  to 149 s the sim said advance-safe with flux reaching 0.3-0.6 in 4 s while the real flux reached 0.76-0.90;
  trouble appeared at 149.4 s, unsaveable at 151.9 s, overload at 154.9 s (predicted 153.0-155.6).
- **Warned overloads (102 with >= 2 s warning):** 37 were already unsaveable at the first warning; in 49 the planner
  published a finite safe retreat time and the ship still overloaded (the sim's optimism about the climb makes the
  retreat look safer than it is). Between warning and overload ships were unsaveable 49% of the time, retreating
  28%, advancing 22%; 6 vented.

### Manual gun fire in the sim (2026-11-17, in n41)

- **The gap (seed 6 Sunder, n40):** one Eagle landed ~4.4k raw on it over 150-155 s, 560-890 per second, at 0.33-0.43
  own flux. Replaying the 144.37 s snapshot, the sim's Eagle landed ~1.8k, in bursts, its flux sliding to 0.21:
  the autofire discipline (threshold 0.2 for a cruiser on a destroyer) switched its guns off, and the sim had no other
  way for them to fire. In the game the attack module fires a switched-off gun group by hand (missile-fire.md §0.2).
- **Fix:** `VanillaSimParams.manualGuns` (on): every 1 s while idle, not backing off, not down and no manual missile
  volley running, the best group (switched-off guns of one weapon type, by sustained DPS) that reaches the ship target
  and passes the flux-efficiency vote (§6) fires for up to 3 s, aborting when the vote fails, own flux reaches 0.97 or
  the target goes. Forced fire now respects the friendly-fire hold. The runner's `v3-noguns` model has it off.
- **Same case after the fix:** the sim's Eagle holds 0.32-0.40 flux (real 0.40-0.43). The sim's Sunder now climbs
  about 2 s early (0.94 at 151.4 s vs a real 0.47; both ~0.95 at 154.4 s); the sim also starts the fight ~1 s early.
- **Testing:** seed 12 (Luddic Church) dropped from the rounds (the user: the Invictus is too slow). n41 = this build
  on seeds 2, 6, 8, 1, 4, 5.

### Planner replayed offline (2026-11-17)

- **`sim/v3/Search.kt`:** the planner's search (warm start, bisection, vent test, the plan's own sim) is now pure and
  shared: the game's `Planner` calls it, and the runner's `v3plan` model replays it per stored snapshot (cold, until
  every ship settles, max 30 sims) and scores the published plan's sim. It also prints stability.
- **Runner scoring fix:** "overloaded by then" now counts new overloads only (a ship already overloaded at the
  snapshot counted in reality but never in the sim). Earlier overload comparisons from the runner (M1 check, the
  first n40 re-score) overstated the real rate.
- **n40 replayed (488 snapshots after 28 s), `v3plan`:**
  - CAT new overloads, sim / real: 2.0 / 2.1% at +2.5 s, 3.2 / 4.0% at +5, 4.8 / 5.3% at +7.5, 6.4 / 6.8% at +10.
  - Raw landed on CAT, sim / real: 435 / 440, 1110 / 863, 1859 / 1233, 2534 / 1640 (over by 1.3-1.5x from +5 s).
  - Enemy new overloads, sim / real: 1.2 / 0.3%, 2.2 / 0.7%, 3.2 / 1.0%, 3.8 / 1.2% (about 3x over: the sim thinks
    CAT fire overloads enemies far more than it does, so advancing looks better than it is).
  - Stability: all settled within 30 sims; sims to settle: 1 (171 snapshots), mostly 4-7, max 20; 129 of 488 needed
    more than the game's cap of 6. The published retreat time moved > 0.5 s 932 times over 2977 ship-snapshots during
    the searches. Plans: retreat now 13% of ship-snapshots, within 2 s 4.5%.
  - The advance-only `v3` model over-predicts CAT overloads (6.1 / 4.0% at +5 s), as expected without retreats.

### Enemy shield drops in the sim (2026-11-17)

- **Gap:** the sim's vanilla shield AI left out two drops (shields.md §2, §1.4.2): the overload-avoidance drop
  (`evalDrop`: take the fire on armor when the shield would overload within 1-3 s and the armor is still good) and
  the drop while backing off (DO_NOT_USE_FLUX). Enemies held shields into overloads (n40 replayed: 2.2 / 0.7% new
  enemy overloads at +5 s, sim / real).
- **Added** (`VanillaSimParams.shieldDrops`, on): both drops; the incoming shield-flux rate is the larger of the
  last second's landed hits and the next second's queued hits; a dangerous inbound volume (`bigShotInArc`: armor
  damage of all queued hits > half the armor rating and a quarter of the hull, or > 4x the rating) keeps the shield.
- **n40 replayed with `v3plan`:** enemy new overloads, sim / real: 0.1 / 0.3% at +2.5 s, 0.2 / 0.7% at +5, 0.2 / 1.0%
  at +7.5, 0.2 / 1.2% at +10 (without `bigShotInArc` it was 0.0%). Now under-predicted ~3-5x, smaller absolute error
  than before. CAT overloads unchanged and close (3.6 / 4.0% at +5 s). Raw landed on enemies still ~1.4x high at +5 s.
- **Not yet in a game run** (n41 started before it).

### Harness: dynamic speed under v3 (found 2026-11-17)

- `TuneBattleDriver`'s dynamic speed slows a CAT round while CAT's decision rate is under 9 per game second, but it
  counts `PredictorManager` batches, which v3 doesn't use (always 0). Every v3 round (n37-n41) was pinned at the floor:
  realx 0.44-0.45 (game seconds per real second), against 0.55-0.76 for the old AI in n34. So v3's planner has had
  ~2.3x the real time per game second it would get in normal play, and rounds took ~7x longer than at x3.
- **Fixed:** the harness's decision count is now the old predictor's batches plus v3's planner snapshots
  (`Planner.snapshotsTotal`, every battle of the session), for dynamic speed and the `batches=` rate. Not yet run.

### n41, first death (seed 1 Lasher `bbcef2f5`, died 190 s; CAT lost 3 ships by 196 s, the enemy its first at 253 s)

- **What happened:** advancing, shield up, flux all hard: 0.08 at 172.7 s -> 0.66 at 178.8 s. Hits: one Enforcer
  (`87358089`, 715-890 su away) landed 260-400 raw/s from 174 to 178.9 s, then a Legion ~710 at about 180 s. Retreat ordered
  at 177.9 s; the vent test passed at 178.95 and 179.28 s with 3 enemies within 1500 (the frame veto blocked it);
  overload at 181.1 s (flux 0.71 -> 0.99), overloaded ~8 s, hull 75% -> 3% at 188-189 s, dead at 190 s. While
  overloaded the planner published "advance, never retreat" (the sim counts new overloads only).
- **Planner's view (in game):** 173.2-177.4 s "advance, safe", flux at +4 s predicted 0.23-0.59 vs real 0.49-0.98.
- **Why, from the stored snapshots (171.73 and 176.92 s, replayed):** the sim's Enforcer never shoots the Lasher.
  - The real Enforcer's AI target was mostly a Centurion (`7e009616`), the Lasher only at 173.7-174.8 s; its HE and
    kinetic turrets (180 + 193 per s, 731 / 836 range) shot the Lasher anyway, 727-814 su away.
  - In the sim the Enforcer targets the Centurion, faces it within 1-3 deg at 566-674 su, every gun in range and arc,
    flux 0.10 -> 0.00, and fires nothing after the first second (not venting, not overloaded): the friendly-fire hold
    blocks it. With the hold off (`v3plan-noff`) it fires (flux 0.05-0.09) but still far less than the real one
    (0.16 -> 0.66 over the same 6 s).
  - The sim keeps the Lasher ~855 su from the Enforcer (real 715-790): just out of its kinetic turret's 836.
- **Open:** which ally the hold thinks is in the line; why the Enforcer fires so little even without the hold.
- **Root of the Enforcer's missing fire (debug hook: `REPLAY_DEBUG_SHIP` / `REPLAY_DEBUG_SNAP`, `sim/SimDebug.kt`):**
  1. The friendly-fire hold blocked the sim's Enforcer on every target: an enemy Lasher (`e543e3af`, steady
     frigate) sat 39-128 su off each line with a danger radius of 166-402 (ally radius x 1.1 + its top speed x
     flight time x 0.75; a fast frigate makes it large).
  2. That Lasher was 43-320 su from the Enforcer in the sim, ahead and to one side; really it was behind it and
     leaving, 147 -> 833 su by 177.7 s. The real Lasher backed straight off its target (the Centurion) while facing
     it: 838 -> 1320 su. The snapshot had vanilla's BACKING_OFF flag set on it.
  3. The sim did decide to back off (bad target, the whole 10 s) but its escape branch moves "sideways-away, 110 deg
     off the target, without the gap search" (only ~1/3 of the speed away), so the Lasher closed 858 -> 443 su on the
     advancing Centurion. Vanilla clamps that heading into the widest gap between threat arcs (movement.md §4.7:
     enemies within 1800 su padded by 200 + min(1000, threat range + distance), allies within 300 su); with the
     Centurion and other CAT ships ahead the gap is behind, so it goes straight back.
- **Likely wider effect:** every vanilla back-off in the sim stays too close, consistent with the sim's 150-390 su
  "too close" bias and the 1.3-1.5x over-predicted damage both ways at 5-10 s.

### Escape gap search and DO_NOT_USE_FLUX in the sim (2026-11-17)

- **Escape gap search** (`VanillaSimParams.escapeGaps`, on): movement.md §4.7 as specified (blocker arcs, widest
  gap, clamp to +- a quarter of its width, half for frigate targets; every 0.5-1 s or when the back-off changes).
  The seed 1 enemy Lasher now holds 700-870 su from the Centurion instead of closing to 443 (real: 838 -> 1320).
- **Mistake fixed (mine, earlier today):** the "backing off drops the shield" rule. DO_NOT_USE_FLUX comes only from
  the threat-flee maneuvers while not facing within 30 deg of the threat (shields.md §5.1), not the strafe's
  back-off; the real Enforcer backed off with its shield up taking hard flux. Now `doNotUseFlux` = backing off and
  facing > 30 deg from the target; it stops manual guns and missiles and drops an omni shield. Manual fire used to
  stop on any back-off.
- **The seed 1 Enforcer, 171.73 s snapshot, after these:** fired 10,883 in 10 s vs 11,147 real (before: ~3,700);
  flux 0.12 -> 0.60 vs 0.15 -> 0.71 real (before: 0.00-0.09).
- **Re-scored with `v3plan` (from 28 s):**
  - n40: CAT new overloads sim / real 3.6 / 4.0% at +5 s, 6.9 / 6.8% at +10; enemy 0.8 / 0.7%, 1.7 / 1.2%.
    Raw on CAT 1167 / 863 at +5, 2745 / 1640 at +10; on enemies 417 / 307, 894 / 607.
  - n41: CAT 3.7 / 3.7%, 6.8 / 6.1%; enemy 0.8 / 0.5%, 1.4 / 1.0%. Raw on CAT 1143 / 653 at +5, 2935 / 1262 at +10
    (1.75-2.3x); on enemies 366 / 288, 762 / 568.
  - Stability: all but one snapshot settled within 30 sims.
- **Next gap:** damage landing on CAT ships from +5 s (1.4-2.3x), with the sim's CAT ships 125-270 su closer to the
  enemy than reality.

### Burst weapons captured mid-burst (2026-11-17)

- **Found from the worst over-predicted CAT ship-snapshots (runner: `REPLAY_WORST=<n>`):** in n41 seed 6, three CAT
  ships had 100-168k raw predicted on them within 5 s against 0-7k real (e.g. `ada9138e` at 124.81 s: 167,917 vs
  7,031). The sim's enemy Executor (`02881cef`) fired 414 Locust missiles per launcher in 10 s (85,560 damage each);
  the real one fired 75 from both launchers.
- **Cause (capture):** `WeaponAPI.getRefireDelay()` is the weapon's current delay. Mid-burst it is the burst delay:
  the Locust (burst 30, burst delay 0.1 s, charge-down 5 s) was captured with cooldown 0.1 in 15 of 105 snapshots, and
  the live/spec refire ratio (0.1 / 5) shrank its burst delay to near zero. Every burst weapon caught mid-burst was
  affected, guns too.
- **Fix:** mid-burst (`isInBurst`) the cooldown is the spec's refire delay x the fire-rate ratio last seen out of a
  burst for that weapon (else 1). Applies to new captures only; stored n40/n41 snapshots keep the bad values.
- **n41 without those 20 ship-snapshots (all seed 6):** raw landed on CAT by +5 s, sim / real: 765 / 638 (1.2x;
  with them 1143 / 653). Per seed: 1 1396 / 1125, 2 363 / 391, 4 1002 / 715, 5 486 / 531, 6 775 / 592, 8 666 / 455.

### n42 (2026-11-17): all of the day's fixes, six seeds (no Church)

- **Results:** seed 6 lost at 153 s (enemy hull lost 0.30), 2 lost 163 s (0.12), 4 lost 156 s (0.17), 5 lost 277 s
  (0.15), 8 cap (CAT 0.92 / enemy 0.31), 1 cap (0.72 / 0.70). Much faster losses than n41.
- **Speed fix works:** 9.3-9.6 planner snapshots per game second; rounds at realx 0.62-1.02 (n41: 0.44).
- **First death, seed 6 Hammerhead `024c1c76` (dead ~15 s into the round):**
  - Fly-in 81.9-86.9 s at ~600 su/s, both fleets, ending 714-946 su apart for CAT's front three (Centurion,
    Brawler, Hammerhead). The planner can't see the fly-in: its sims move the ship at normal speed (position error
    900-1800 su at +4 s), flux at +4 s predicted 0.0-0.68 vs real 0.85-0.90.
  - After the fly-in the Hammerhead still moved toward the enemy at ~110 su/s (its top speed). Orders at
    87.1-88.4 s: retreat now, retreat, advance ("safe 3.18"), retreat. With that momentum it kept closing,
    946 -> 726 -> 505 -> 382 su (90.0 s); the Centurion in retreat mode closed 714 -> 185 su.
  - Unsaveable from 88.4 s (the sim: even retreating now overloads, which was right); overload 92.5 s; dead 98 s.
- **Retreats are slow in general (n42, records within 2000 su of an enemy, not overloaded):** median speed away
  from the nearest enemy in retreat mode 31-46 su/s (advance mode: -53 to +4), facing within 3-12 deg of the enemy
  (vanilla keeps the facing, so a retreat is thrust backwards).
- **Harness: the deploy burn (fixed, not yet run):** `deployAll` mid-battle is a reinforcement, so vanilla gave it the
  normal burn (6 s + 1) and both fleets flew ~3000 su each from lines 6000 apart. A battle's start uses the initial
  burn (1 s + 1; BattleCreationContext defaults, CombatFleetManager deploy). `deployVanilla` now sets the normal burn
  to the initial one for that call only, so the fleets should end ~3600 apart. Every run so far (n20 on) used the
  short distance.
- **Why "advance" after the fly-in (the seed 6 Hammerhead's `v3s` records):**
  - 87.12 s: every try (advance, retreat at 1.01 / 0.51 / 0.25 / 0.13 s) overloads at +2.03 s.
  - 87.23-87.74 s: the carried plan "retreat now" shows no trouble (one sim each, settled).
  - 87.84 s: "retreat now" fine again, but the search kept running for another ship's sake, and a settled bracket's
    `next()` with no failing time is "advance all along": that overloads at +6.36 s, so it bisected and found
    "retreat at 3.18 s" free of trouble (its flux peaks at 0.89 at +3 s and falls). Published, 3.18 > the 2 s buffer,
    so the frame AI advanced. 87.94 s: the same (try 3.08). 88.05 s: everything down to 0.19 s overloads
    (unsaveable). Real: flux 0.85-0.95 from 88 s, overload at 92.5 s.
  - So: a settled ship gets re-probed forward inside the same snapshot whenever another ship is unsettled, and the
    sim's "no overload" has no margin (0.89 counted as safe).

### Margin v2 and n43 (2026-11-17)

- Margin v2 (`sim/v3/Margin.kt`): only enemies whose AI targets the ship count toward the enemy event; own fire is the
  always-fire weapons (cheapest first within half the net dissipation) plus the largest same-type group; W stays 1 s.
  Built, 504 unit tests ok; not scored offline (the n42 traces live under the smoke work root, not the mod folder).
- n43 (`ai=3`, seeds 2,6,8,1,4,5), ships lost CAT / enemy: 2 Persean 9/4 draw (n42: 12/0 at 163 s), 6 Diktat 8/11
  draw (n42: 12/2 at 153 s; first v3 battle CAT is ahead), 8 TT 10/3 at 361 s (n42 9/2 draw), 1 Hegemony 16/2 at
  520 s (n42 13/10 draw), 4 pirates 14/4 at 361 s (n42 14/1 at 156 s), 5 Independents 18/8 at 452 s (n42 18/3 at
  277 s). Losses come 2-3x slower than n42 on four seeds.
- The first CAT death per seed (all while even or CAT ahead), traced per ship:
  - Seed 6 Brawler `9da00543` (ovl 131.98): retreated from 124.6; plan "retreat now" from 127, trouble flagged from
    127.97 but already unsaveable. Killer: enemy Sunder `e3840c71` (HEF on at 129.95) 460/1663/2967 raw/s at
    130-132 from ~890 with its 832-range energy gun. Published-plan sim: Sunder stalls at ~950 (Brawler's turn-away
    ~0.5 s sooner, +83 vs +63 su over 2 s) and never fires. A 50 su range knife-edge, plus HEF not modelled.
  - Seed 2 Brawler `6a8527f3` (ovl 198.29): soft flux only (hard 0): own fire (fw=2 191.7-197.3) plus enemy Sunder
    `3f8e208a` beams on the shield at 1140-1415. Sim predicted it: overload 198.0-198.4 from 193.4, flux +4 s within
    0.05. Planner had no lever: retreat-now and never both overload (try flips 0 / -1 each snapshot), sim vent only
    after the overload. Overloaded, then beams 840 hull/s (in `dmg` records; `hit` beam records undercount).
  - Seed 8 Omen `db2f0530` (ovl 226.81): enemy Odyssey's manual 1092-range energy gun (w16, 30 ammo) fired 5 shots
    (~750 raw) in reality, never in the sim (READY, 0 shots, 10 s); the sim Odyssey also backs off at flux 0.57 and
    drifts to 1500-2100. Predicted trouble 228.5 vs real overload 226.8: retreat came at 225.3, unsaveable.
  - Seed 8 Omen `9f2715a5` (died ~235.3, 36% hull): vented at 230.86 with a Harbinger at 590 (vent test ok); the sim
    Harbinger goes backOff + badTarget + silenced at t+1 and holds at 519, the real one fires ~92-raw pulses at 548
    (10/s). Same class as the n42 enemy Hammerhead back-off discrepancy.
  - Seed 1 Enforcer XIV `395b1e49` (died 276.95; overloads 256.53 and 270.65): plan "advance, no trouble" at
    249.99-252.5, then the ship's own Burn Drive (216-241 su/s) took it 940 -> 685 from a Grendel; the sim has no
    systems, so its Enforcer stays at ~920 and the Grendel never fires. Grendel (Ammo Feed: 1705/1468 raw/s, later
    2000-3000) overloads it in 3.5 s; retreat at ~50 su/s never escapes.
  - Seed 4 Hound `588334e5` (shieldless, died 179.94): 1-on-1 with a Mule; Hound dealt 12.4k raw, all on the Mule's
    shield (Mule hull untouched), took 5.2k on hull. Trade rule (raw vs raw) says favourable; retreat-now loses the
    trade (stops dealing, still taking), never-retreat wins it, so try flips 0 / -1 every snapshot and the Hound
    jitters at 435-615 until dead.
  - Seed 5 Eagle `44419b9b` (ovl ~197.0): 0.97-0.99 flux from before 190 under 3-4 Talons, "retreat now / U"
    throughout, away 20-92 su/s; Talon missiles tip it. Overloaded, a Venture's 750-HE missiles take the hull from
    1600-1740. From 202.42 the plan shows trouble none and the ship goes A while overloaded (an already-overloaded
    ship has no new overload in the sim).
- Classes: (1) ship systems, own (Burn Drive) and enemy (HEF, Ammo Feed); (2) enemy fire decisions: manual guns not
  fired, back-off/silenced where the real ship keeps firing; (3) the trade rule counts shield hits as dealt and is not
  monotone in retreat time; (4) unsaveable ships have no lever (no vent, no hold fire, no shield choice); (5) an
  overloaded ship reads as trouble-free; (6) trace: beam `hit` records undercount (`dmg` has it).

### Ship systems in the sim, part 1: mobility (2026-11-17)

- What was there: offensive systems via `SystemProfiles` (ammofeed x2 ballistic RoF / x0.5 flux, highenergyfocus
  +50% energy damage; enemies use them whenever ready and a boosted weapon could fire), defensive ones only if on at the
  snapshot, and mobility from vanilla's AI-hint averages (burn drive "+100") on a guessed rule (fire on a long approach
  or a flee) for enemies only. CAT ships never used a mobility system in the sim, though in game vanilla's system AI
  runs under V3ShipAI (the frame AI leaves systems alone): n43 seed 1's Enforcer burned in on vanilla's choice.
- Now (`sim/MobilitySystems.kt`, every ship, CAT included): maneuvering jets, plasma jets, burn drive, microburn from
  their stats scripts and decoded AIs (starsector-knowledge: classsuper, A, _c78):
  - state machine in/active/out/cooldown, charges and regen, effect level ramps; activation needs not venting or
    overloaded and the flux to pay; flux per second, forced off when it can't be paid;
  - effects: jets +50 top speed, accel/decel +200% x level, turn accel x(1+2 lvl)+30 lvl, max turn x2+15; burn drive
    +200 x lvl speed and accel, forced forward, no turning, strafing or shield; microburn +600 / +1200 x lvl, forced
    forward, no strafing, then 3 s of x3 accel and turning;
  - AIs every 0.25-0.5 s: jets on a turn > 90 degrees or > 2 s, a wished velocity opposite the actual one or > 2 s
    away, run mode at zero flux, a stuck back-off (5 s share > 0.8, hard flux not falling); burn drive / microburn
    with a steady heading and no equal-or-bigger ally ahead: a target beyond the dash's reach within 30 degrees, or a
    lunge at 0.25-0.7 of the reach within 10 degrees at a bigger target or at a smaller one / one it is behind with a
    0.2 flux edge; never above 0.75 flux or while backing off toward the target; the burn drive toggles off after 3 s
    when not closing at 20% of its speed. Not modelled: the missile-dodge triggers, obstacle and enemy-cluster checks.
  - CAT ships: the AI reads them as CAT moves them (CatSteering's wished velocity and facing; RETREAT counts as
    backing off).
- Capture: `SystemInfo` carries the spec id, timings, charges, live state and flux costs. Traces before this have no
  id, so their replays keep the hint model; scoring needs a new run.
- Also: Judge's trouble is 0 for a shielded ship already overloaded at the snapshot (n43 seed 5's Eagle read
  trouble-free while overloaded and advanced).
- Still to do: the weapon-boost AI's real rule (in range, half range, or half the weapons firing; flux <= 0.9) in
  place of "whenever ready", fast missile racks (cooldowns to 1 s for 0.25 max flux), damper field AI.

### Enemy firing choices: vanilla's autofire discipline (2026-11-17)

- n43 seed 8 Omen `db2f0530`: the real Odyssey `2c2f3f5b`, backing off at flux 0.54-0.70 (all hard), kept its
  1092-range energy gun (w16, 30 ammo) on autofire and hit the Omen at 800-920 (5 shots, ~750 raw). The sim's
  FireDiscipline (no bonus in the vanilla sim) switched w16 off above 0.2 flux, so it never fired.
- Vanilla's AutofireManagerV2 (shields.md §5.2) has what the sim left out; now in FireDiscipline (`vanilla = true`, the
  vanilla sim's `VanillaSimParams.vanillaAutofire`, default on): index order; budget share max(0.1, 0.5 - slope)
  (slope = flux level regression over 5 s); hard-flux mode (flux < 0.9 and all hard with the shield up, or shieldless;
  net > 0): share 2 and a weapon that still doesn't fit fires when a shot costs < 0.33 of the free flux; a firing
  weapon stays on while the slope is negative; threshold - 5 x slope, and +0.25 (own speed + 20 > the threat's,
  assumed true) whenever the target is at least the ship's size.
- Replay of snapshot 224.28: w16 now fires 5 shots (t+1.0-1.5), then turns off as soft flux appears; the Omen's sim
  flux at 226.3 is 0.56 (was 0.52; real 0.91). Still apart: the sim Odyssey backs off faster (2078 vs 1648 from its
  target at t+2) and the rest of the Omen's flux (the Odyssey's missiles) — not traced yet.
- Codec generator: a `""` default is now optional on decode (SystemInfo.id; older traces lack it).

### n44 (2026-11-18): mobility systems, vanilla autofire, overloaded = trouble

Ships lost CAT / enemy (n43 in brackets): 2 Persean 8/5 draw (9/4 draw); 6 Diktat 1/11 draw, CAT hull lost 0.15 vs
0.78 (8/11 draw); 8 TT 10/1 at 280 s (10/3 at 361 s); 1 Hegemony 14/6 draw (16/2 at 520 s); 4 pirates 10/12 draw
(14/4 at 361 s); 5 Independents 17/6 draw (18/8 at 452 s). Wiped on 1 seed of 6 (n43: 4); ahead on 2 (Diktat
by far, pirates). Tri-Tachyon got worse. Single runs per seed.

### n44 seed 8 (Tri-Tachyon), every CAT death traced (2026-11-18)

Trace times run 130 s ahead of the results' battle time (the meta record's t). CAT's phase ships (Shade, Harbingers)
run plain vanilla AI: no "v3" field (an earlier death list counted them as enemy losses; fixed to use `own`).
Order: Omens 905bcc64 / a58d4a48 ~202.8-202.95 (score 0-0), Shade 218, Harbinger 225, Fury 1094035d 268, Harbinger
285, Shrike 294, Odyssey 305, Medusa 327, (enemy Omen 357), Fury e943147d 410.
- Omen 905bcc64: killed by the enemy Omen's EMP Emitter arcs (~90 hull each) from 434-461, its shield dropped at flux
  0.37 (frame AI: no predicted fire). Sim: the enemy Omen holds at its 671 beam range, outside the emitter's reach;
  the real one sat at ~440 facing it. Never flagged.
- Omen a58d4a48: sat at 0.81 hard flux (shield up, no drain) after a 6-shot Shrike salvo at 192; stopped dead from
  199.4 (velocity frozen; EMP flameout? unverified); its own EMP Emitter (vanilla's system AI) added 500 flux at 201.7
  (0.92); a 10-shot Shrike salvo at 202.0 overloaded it. Sim: the Shrike's ammo gun fires 2 shots at ~199.3 then an
  8.7 s cooldown (real: 6 then 10 shots ~10 s apart), its microburn earlier and nearer; the sim Omen flew off.
- Shade / both Harbingers (vanilla AI): died nearly alone. After 200 s CAT's phase ships averaged 0.2-0.4 allies
  within 1500 vs 1.7-2.3 for the enemy's, enemy pressure about equal. They chased single targets far from the fleet
  (Shade ~5000 off vs the enemy Medusa); one Harbinger lost support as CAT v3 ships retreated.
- Fury 1094035d: speed pinned at 60 for 16 s after Harbinger EMP hits at 251 (flameout? unverified); hull 97 -> 31%
  in 258.5-261 from Harbinger fca89e57 at 420-575 hitting outside its shield arc. Sim: that Harbinger backs off
  (1072 vs real 587, flux to 0); the real one kept chasing.
- Shrike 952aaed0: fleeing south into enemy Fury a7493e9f, which turned in and microburned (538 su/s) to 370 and
  killed it. Sim: that Fury turns away to 3000.
- Odyssey 746856bf / Medusa / Fury e943147d (late, outnumbered): R and unsaveable 5-40 s before, overloads predicted
  4-7 s ahead. Medusa (313.6) and Fury (389.6) flipped to A for one snapshot just before being caught.
- Classes: (1) enemy engagement in the sim — hold range ignoring the EMP Emitter, back-offs/disengages where the real
  ship chases (Harbinger, Fury; n43's Harbinger and Odyssey, n42's Hammerhead), salvo timing of ammo guns; (2) CAT's
  vanilla phase ships isolated (3 of 10 losses); (3) EMP flameouts not modelled (two cases, unverified); (4) CAT ships'
  own systems fired by vanilla against the plan (the Omen's emitter at 0.81 flux); (5) the frame AI drops the shield
  under unpredicted fire (emitter arcs); (6) planner: an unsaveable ship's evidence clears every snapshot
  (fail <= 0 -> NONE), the search restarts at "never retreat", and when that sim is trouble-free (outcome not monotone
  in retreat time) the plan publishes advance for one snapshot.

### n44 trades and damage, all six seeds (2026-11-18)

Gunnery and fire volume are even: the share of projectile damage fired that landed is about the same on every seed
(CAT/enemy 38/42 %, 24/27, 68/69, 45/57, 77/77, 75/75), and shield pressure is comparable. The trades are lost on
conversion. CAT ships overload 2-7x as often (overloads CAT/enemy: 25/12, 26/5, 18/9, 28/4, 12/10, 11/3 for seeds
1, 2, 4, 5, 6, 8), and 42-84 % of the enemy's armor + hull damage lands on an overloaded CAT ship; only 8-16 % of
CAT's lands on overloaded enemies. CAT's damage comes from enemies that dropped their shield at high flux (vanilla's
release, 16-46 %) and from flanking (16-37 %).

120 of the 122 overloads of v3 ships began in R (retreat), which is only 25-40 % of ship-time: a median 5-11 s into
the retreat, often begun at flux 0-0.2, the nearest enemy still 500-1700 away. Ships overload repeatedly within one
retreat (Enforcer XIV `b2e8e071` 4x in 27 s). The frame AI's shield is up whenever fire reaches the ship (no high-flux
release, no overload-avoidance drop) and the safe-only vent never passes under fire, so a retreat that stays in range
ratchets its hard flux into an overload. CAT vents often but tiny (seed 5: 320 vents at an average 0.07 flux).

Tools: scratchpad `trades.py` (damage by side, delivery and the target's state at the hit; DEM drones share one id
across both fleets, so their hits are credited to the side opposite the target), `overloads.py`, `retreat_ovl.py`.

### Greedy vents, two branches (the user, 2026-11-18; replaced the same day by three branches below)

First cut: two extra sims per snapshot after the search, the published plan with every candidate's shield held vs all
of them venting at t = 0. The user's objection: the retreat search needs accurate numbers for the safe retreat time,
while a greedy vent needs the best flight path given the vent; one fixed plan can't serve both. The decision is two
variables, retreat time x vent. Because the plan is redone every snapshot only "vent now" needs deciding, so the vent
is binary and the space splits into one 1-D search per choice (enumerate the discrete choice, optimise the continuous
one in each branch, compare the optima). Second cut: hold and vent-now brackets, alternating per sim. Offline (n44
seeds 8 and 1, 6 sims): 50 of 490 ship-snapshots went greedy, mostly because venting let the ship keep advancing where
holding had it retreat now and still lose 1-5k; 78 of 174 snapshots unsettled.

(Correction, same day: the sim keeps a CAT ship's shield up whenever it can (`ShieldPlan.NORMAL`; vanilla's shield AI,
with its omni drop when fleeing, runs only for enemy ships), so the overload is modelled. It never drops it, so in the
sim a CAT ship's hard flux never drains, where the frame AI drops it between threats. Syncing the two: left for later.)

### Three branches, rounds, verification, workers (the user, 2026-11-18)

`Search` (sim/v3/Search.kt): per ship one retreat bracket per branch, carried across snapshots:
- `HOLD`: shield up whenever it can be (it can overload); the sim vent only in a quiet gap after retreating.
- `DROP` (`v3DropBranch`, shielded ships): as hold, and the shield also comes down by vanilla's overload-avoidance rule
  (the sim's `evalDrop`, shields.md §1.4.2; `CatPolicy.drop`). The frame AI applies the same rule live for ships flying
  it (`overloadDrop`: incoming = max(hard flux gained over the last second, the planner's predicted damage over the next
  second as shield flux); vanilla's "big volume inbound" exception left out; kept down >= 0.5 s; trace `D`).
- `VENT` (`v3GreedyVent`, flux to vent): vents at t = 0, judged on what follows (`Judge.ventTrouble`).

Rounds: one sim per branch pattern; in sim j ship i flies branch (i + j) mod (its branch count), unfinished branches
first, so each branch gets one try per round against a mix of the others' choices; results are applied in sim order
after the round, so decisions don't depend on the worker count. A branch is done once validated on the snapshot and
settled; rounds run until all are done or `v3MaxSims` (now 12). Each sim records armor + hull lost by the horizon's end
per branch and try (mean of repeats); a ship's favoured branch loses least at its own published retreat time.

Verification (`Search.verify`): a ship flies its chosen branch (carried; reset to hold when no longer available). A
favoured branch that differs is a candidate; candidates (largest claimed saving first) are packed one per cluster
(CAT ships within `v3ClusterRange` = 3000 of each other, single linkage) into up to `v3VerifySims` = 3 sims of the
published plan with them switched, run together with the plan's own sim. A switch is accepted when the candidate's
cluster loses less armor + hull than in the plan's sim (search in parallel, verify in pairs: Portfolio Greedy Search's
improvement step, scored fleet-wise within the cluster).

Workers (`v3Workers`, default 3): the planner thread runs one sim of a round or verification and `v3Workers - 1` pool
threads run the rest (idle threads time out); 1 runs them one after another. Same decisions either way; the A/B is
latency (orders age). Orders: `ventGreedy` (flying vent), `dropShield` (flying drop), retreat time and unsaveable of
the flown branch. Trace `v3s`: `kind` bis / base / verify / vent, per ship `br` (branch simmed) and `ch` (flown after
the sim), `vc` for verification candidates (accepted); the search string lists each branch (`*` flown, `+` favoured)
with its bracket and loss. Replay: `v3plan12` (12 sims), `REPLAY_WORKERS`, prints favoured / confirmed switches with
every branch's loss and the search + verify wall time per snapshot.

### n45 (2026-11-18): three branches, greedy vents punished; missiles at any target

n45-w1 (single planner thread, 12 sims): CAT overloads fell from 11-28 per seed to 1-12 and the enemy now overloads as
often, but CAT was wiped in seeds 1, 4 and 5. 120-227 greedy vents per seed (avg flux 0.14-0.24, ~1-2 s) lost
26k-73k armor + hull while venting, 32-70 % of all the enemy's armor + hull damage (n44: 0-5 % on venting ships);
safe vents stayed cheap. Latency was not the problem: orders went out a median 0.02-0.04 s after their snapshot
(p90 0.08-0.10 s), as in n44. In seed 4 the verify sims predicted 132k lost venting vs 210k holding; the real loss in
the 10 s after was 287k. Worst case: CAT Venture `be9ad293` vented 7.6 s at 0.84 flux, predicted 47 lost, lost 7,199,
nearly all a 5.5k HE salvo from an enemy Venture that in every sim kept its missiles on the Wayfarer it fought.

The sim's missile AI only evaluated the shooter's own target; vanilla's attack module scores every (group, enemy in
range) pair and fires the best (missile-fire.md §3-4). `shipMissiles` now does that (`VanillaSimParams.missileAnyTarget`,
default on): per pair the holds and gates as before, weight 3 per launcher x the type's modifier vs the target's shield
(HE x2 shield not facing us, x0.5 facing; KIN x2 facing; FRAG x0.25 facing), phase -2x, + 2x vs a high-flux or
long-defenceless shielded target in gun reach; best score, closer on a tie; the volley aims at that target through
`Volley.aimAt`. Offline on n45 seed 4: CAT hull lost at +10 s forecast 156 vs real 171 (own-target rule 150), mean
abs error 181 (172); the bad vent's decision snapshot (~208.6 s) wasn't recorded, so it can't be replayed exactly.
Traced games now also record the snapshot of every confirmed branch switch (at most one a second).

### n46 (2026-11-18): greedy vents still punished; the attack module and a live-target bug

n46 (missiles at any target, 3 workers): CAT overloads less than the enemy in every seed, but greedy vents still took
21k-81k armor + hull per seed (30-67 % of the enemy's armor + hull damage); CAT wiped in seeds 1 and 5. With the
switch snapshots, two bad vents replayed from their decision snapshot (seed 6):
- CAT Sunder `79c5f48a` (233.0): an enemy Sunder landed 5,633 in 3 s with its big energy gun; in the sim that gun
  never fired. The autofire discipline had it off (free flux under 10 s of its fire), and the manual gun plan was
  blocked: a missile volley sized to kill (3.3 s of a small kinetic missile) ran first, and manual guns only looked
  at the shooter's own target.
- CAT Hammerhead `269081d5` (337.4): an enemy Eagle landed 7,827 in 8 s; in the sim 1,447. The Eagle was on another
  target 2,900 away and vented. Cause: a bug. `pickManeuver` took the captured live target only when
  `maneuverLeft == 0`, but the step decrements it first, so every vanilla ship in every sim ignored its live target
  and picked fresh (a cruiser falls back to the nearest cruiser/capital). Fixed with a first-pick flag
  (`VanillaSimParams.firstPickLive`); the sim's Eagle then lands 7,812 on the venting Hammerhead.

The attack module (`VanillaSim.attackModule`, missile-fire.md §2-4) replaces the separate missile and manual-gun
steps: one plan at a time; every ~1 s every (group, enemy in range) pair is scored, missile groups (one missile type)
after their holds and gates, gun groups (one weapon type the discipline switched off, non-PD, using flux) when the
flux-efficiency vote passes; weight wS (S 1 / M 3 / L 7; mount size now captured, estimated from damage on older
snapshots) + 2 per launcher (+1 ballistic for guns), x2 hardpoint, x the type's modifier vs the target's shield,
phased -2x, missiles +2x vs a high-flux or long-defenceless shielded target in gun reach; best score, closer on a tie.
Volley sizing (§4.3): limited launchers fire enough to kill only a target worth it (low hull, heavy armor hit, shield
not facing us); kinetic 1 s (0.5 s, one shot vs low flux); else to the 3 s plan timeout; guns 3 s. A finished volley
re-selects at once. The Sunder case: the enemy now fires a 1 s missile burst then its guns, 4,577 raw on the venting
Sunder (real 5,633; before 1,188).

### Over-fire traced (2026-11-18, offline on n46 seed 6)

The replay's per-shooter tally (`fire by shooter`, sim vs real projectile + missile damage fired over (t+1, t+10]):
the sim fired 15.6M against a real 7.0M (2.2x), worst on destroyers and capitals. Two sim bugs fixed:
- Missile hold (a) compared the target's free flux with 1.25x the kill volley (n = hull / damage) instead of
  vanilla's shieldDmg (one shot per launcher with ammo, x the shield mults), and left out the dissipation during the
  flight; the sim almost never held (a CAT Sunder emptied Harpoons the real one held). Total 15.6M -> 13.1M.
- Missiles that can't be aimed (DO_NOT_AIM / GUIDED_POOR) autofired when they had over 20 rounds; vanilla never
  autofires such a group (missile-fire.md §1 eligible()), only its attack module does (Locusts: FRAG x0.25 vs a
  facing shield). `SimWeapon.aimHint` captures the hints (older snapshots: a guided launcher with over 20 rounds counts
  as not aimable). The Executors' Locusts had fired 12k per 10 s. Total -> 11.6M (1.66x real).
What's left is mostly positional: the sim's ships end 180-240 closer to the nearest enemy than real at +10 s (both
sides), so guns come into range seconds early (an enemy Sunder tracked its real distance to its target until +5 s,
then closed faster and fired 2.4k where the real one fired nothing).

### Closing traced (2026-11-18, offline on n46 seeds 6 and 4)

The replay's `closing` table (the sim's position error along the line to the nearest real enemy at +5 / +10 s, + =
closer): CAT frigates +206 / +332, destroyers +83 / +160, cruisers +39 / +21, capitals about 0; vanilla aggressive
frigates +131 / +262, cruisers +46 / +104, the rest within +-80. (The +600 / +1,200 rows for steady and own-vanilla
frigates are the harness's parked tugs, which the sim lets drive off: to exclude.)
- Not re-planning: CAT ships really spend LESS of the next 10 s in R than their plan at each record predicts (seed 6
  Centurions 0.64 vs 0.78, Eagles 0.35 vs 0.46; seeds 4 and 1 alike).
- One case, CAT Centurion `1a19d008` at 151.13: the sim holds it ~1,100 from its target Sunder; the real one, mostly
  in A, drifted to 1,814 by +10 s (its own error along the line grows from the first second; the Sunder's stays
  under 45). Sim and frame AI share `Steer.velocity`, the hold range (`Pursuit.approachDistance`) and the target rule,
  and `Drive.toward` blocks vanilla's opposite thrust, so the trace couldn't tell why. The ship's `v3` trace field now
  carries the frame AI's target, hold range, distance and desired velocity (`@<id> r<range> d<dist> v<vx>,<vy>`).

### n47 (2026-11-18): attack module, live targets, missile holds

CAT lost / enemy lost: seed 2 5/12 vs 12/12 (CAT won at 581 s), seed 6 9/12 vs 8/12, seed 8 8/10 vs 7/10, seed 1
9/16 vs 14/16, seed 4 11/14 vs 13/14, seed 5 18/18 vs 5/18 (wiped at 401 s). CAT overloads 1-5 per seed, the enemy
2-17. Greedy vents still cost 16k-67k armor + hull per seed (38-62 % of the enemy's armor + hull damage).

Steering traced with the new `v3` trace fields (target, hold range, distance, desired velocity): real CAT ships fly
well short of the desired velocity toward / away from their target (seed 6 Centurion advancing: desired 155 toward,
actual 40; retreating -119 vs -35; seed 1 Kite retreating -182 vs -40); the sim's ships fly it. One cause found: the
zero-flux boost. A snapshot's maxSpeed includes it when it is on (Centurion: 187 against a cruise speed of 137), and
the sim kept it all horizon; vanilla has it only while the flux level is at or below ZeroFluxMinimumFluxLevel (0 for
most ships), after 1 s there (FluxTracker.isEngineBoostActive; + its speed and 10 deg/s turn rate). The sim now
switches it each step on the ship's own flux (`VanillaSimParams.modelZeroFluxBoost`; `SimShip.zeroFluxBoost` /
`zeroFluxLevel` captured; older snapshots: maxSpeed - cruiseSpeed when it was on).

Boost model offline (n47 seeds 6 and 1, on vs off): closing at +10 s drops only 5-25 per group (CAT destroyers +305
vs +321, capitals +432 vs +440, vanilla reckless cruisers +344 vs +364); the sim still fires 1.64x the real damage.
The boost is not the main cause.

### Thrust controller (the user, 2026-11-18; sim/v3/Thrust.kt)

The frame AI's `Drive.toward` was a per-axis bang-bang (forward/back and strafe on the velocity error's components,
8 su/s deadzone, decelerate always blocked). Real ships flew well short of the desired velocity at vanilla's facing.
Now `Thrust.choose` plays every legal command combination ({accelerate, backwards, none} x {strafe left, right, none}
x {decelerate or not}; decelerate and backwards exclude each other) through vanilla's engine rules for one frame
(_c85.processCommands: accelerate + acceleration along the facing, backwards - deceleration, strafe + acceleration x
the hull's strafe factor at +-90, decelerate brakes along the velocity at the deceleration rate and snaps to zero under
1 su/s; after each thrust a speed at or over the max is pulled back by 2 x acceleration per second, not below it; with
no thrust command, the same) and gives the one whose next velocity is closest to the wanted one (fewer commands on a
tie), blocking every other thrust command (vanilla's queued ones too: one command per type per frame). Facing stays
vanilla's. Unit tests: ThrustTests.

### Wrecks and asteroids as obstacles (the user, 2026-11-18)

The frame AI's Steer view held only live ships, so wrecks and asteroids weren't avoided. They now enter it after the
ships with owner `SteerView.OBSTACLE` (100): Steer's collision check counts them like any ship; the retreat direction
and facing ignore them (only owners 0 and 1 are fled from), and lines of fire skip them (not the same owner). Asteroids
only within 4,000 of a v3 ship; the view holds up to 1,024. The planner's sim doesn't capture wrecks or asteroids, so
its CAT ships still don't avoid them. Unit tests: SteerTests (a wreck ahead is steered around; a retreat runs from the
enemy, not from an asteroid).

### n48 (2026-11-18): thrust controller, obstacles, zero-flux boost

CAT lost / enemy lost: seed 2 9/12 vs 6/12, seed 6 10/12 vs 7/12, seed 8 9/10 vs 3/10, seed 1 10/16 vs 11/16, seed 4
14/14 vs 6/14 (wiped at 471 s), seed 5 9/18 vs 17/18. Totals 61 vs 50 (n47: 60 vs 59); runs vary a lot seed by seed.
Advancing, real CAT ships now fly much closer to the desired velocity (seed 1 Centurions 97 of 132 toward the target,
n47 63 of 108; seed 6 Hammerheads 82 of 101, n47 68 of 121); retreating still short (Enforcers -32 of -98): backing
away while facing the enemy is deceleration-limited. Unattributed "other" damage on CAT ships (collisions, but also
death explosions) mostly fell. CAT overloads 2-9 per seed, the enemy 8-18. Greedy vents are still the main loss:
17k-71k armor + hull per seed while venting, 32-53 % of the enemy's armor + hull damage.

### Greedy vents replayed with the fixed sim (n48, 2026-11-18)

Four worst misses replayed from their decision snapshots: incoming fire is now in range for two (Condor: Enforcer XIV
4,903 sim vs 7,502 real; Venture: 5,807 vs 4,721), one still misses its shooter (Enforcer `3eb556ee`: a Wolf's beams
2,380 real, 96 sim), and the Legion `9436eee8` takes 13k in the sim from a cruiser that never hit it really. The game's
own predictions (verify sims) by hull only, which compares cleanly: seed 4 predicted 67.7k venting / 92.6k holding,
real 87.2k; seed 6 68.4k / 96.6k, real 96.2k (seed 1 overpredicts both). Ships that vented lost what the sim predicted
for holding: the vent branch is ~30 % optimistic. (Armor isn't comparable: the sim's lostAtEnd counts the worst region's
drop in rating units, the trace sums armor HP over the hull.)

Per source over 79 seed 6 greedy vents (replay REPLAY_VENTRAW against the trace, snapshot to +10 s): the sim put 786k
raw on the venting ships against a real 264k; shooters the sim missed added only 16k real. In the sim the shield
blocked 67 % (shield flux / potential flux); really only 40 % of the raw hit the shield: 33 % landed outside the arc of
a raised shield, 25 % during the vent, 3 % with the shield down. Candidate (unverified): the sim turns a CAT ship to
Steer's facing (its target), the game leaves facing to vanilla (v3Facing 0), and with front shields the facing decides
what the shield covers.

### Correction (2026-11-18): both greedy-vent findings above were method artefacts

Re-derived independently (two Sonnet agents, scripts in the session scratchpad agentA/ and agentB/):
- "33 % of the raw lands outside a raised shield's arc" was a stale-state artefact (shield state read from the previous
  ship record while it was really down or unfolding). With the shield state bracketed at each hit's time, real
  shield arcs and unfold times: genuine flanking is 1.5 % raw / 2.0 % armor+hull in seed 6's greedy-vent windows,
  2.9 % / 6.9 % in seed 4 (narrow 60-degree shields such as the Atlas), 0.8-4.3 % of raw over whole battles. Armor +
  hull on venting CAT ships comes from the vent itself (55-63 % in greedy windows), the shield unfolding after it
  (21-34 %), and toggling / shield down / overloads (5-25 %). Unshielded hits well inside a fully open arc are under
  1.5 % (mostly EMP arcs).
- "The vent branch is ~30 % optimistic on hull" reproduces only when the same ships' overlapping 10 s windows are
  counted again and again (45 % of vents repeat within a ship's window; seed 4's 133 vents come from 14 ships, one 26
  times). With non-overlapping windows (411 vents, six seeds) real / predicted-vent hull is 0.84 overall; excluding
  the Mora (see below) 1.21, with real / predicted-hold 0.84. The holding control (ships staying on hold) shows the
  same scatter (seeds 4 + 6: vent real/pred 1.29, CI 1.03-1.68; holding real/pred 1.33, CI 1.05-1.69): no vent-specific
  bias distinguishable from the sim's general noise. Real hull loss is zero for most windows, so totals are dominated
  by a few ships.
- Found on the way: in seed 1 the Mora's predicted hull lost is 10,000 in many verify / base / hold sims while it
  really lost 0-490: the sim has it dying (or a cap) - to trace.

### Sim vs reality, agent-traced (2026-11-18, n48 seed 1)

- Missed shooter (Enforcer `3eb556ee` vs the Wolf `bc31226e`, snapshot 229.94): the Wolf's system is the Displacer,
  which `mobilityKind` (MobilitySystems.kt) doesn't model, so it falls to the old hint model (VanillaSim `mobility()`):
  used whenever wanted and ready, ready again 0.5 s later, no charges / regen / vanilla conditions, 300 su per use.
  With a back-off flag up (probably `aheadOfFriends`, inferred) it hops away every 0.5 s: sim distance 1199 -> 2620
  in 4 s, real 1139-1219 (sst IDLE, beams firing at 1150-1200, mr 1257). Vanilla's Displacer AI (systems.md §10.2)
  hops only to travel far, retreat, escape a big hit or chase, 3 charges, 10 s regen. Any unmodelled system with
  burstPotential > 0 behaves like this.
- Invented shooter (Legion `9436eee8` vs the Grendel `8d6d21bd`, snapshot 370.73): the Grendel was phased at the
  snapshot, so its captured timeMult is 3.0 (phase time dilation) and the sim keeps it all horizon, uncloaked or not
  (dissipation ~1,960/s vs a real 1,000/s, movement and fire rate x3). And it uncloaks at once: `uncloakedAt` starts at
  -99 (VanillaSim:253), so the 2 s gate of the uncloak rule (:1347) is open, and `inReach` uses its missile reach. The
  real one stayed phased ~6 s more (flux rising 360/s x3), drifted to 1,800 and fired nothing; vanilla's uncloak
  (shields.md §4) needs 10-20 s (first) / 2-8 s since the last attack uncloak, the target within 30 deg, not critical.
  Chain: uncloak -> x3 dissipation -> back-off released -> advances and fires ~13k at the Legion. Seen on another phase
  ship too (c4f9164e); ~25-30 % of phase-ship snapshots in seeds 1 and 8 are taken phased.
- The Mora's 10,000 predicted hull (seed 1): a real predicted death, not a cap. Enemies with the burn drive (an
  enemy capital `a7506949`, Enforcer `cbfb4982`) dash at it in the sim at ~280-350 su/s (max speed + 200 burn + 50
  zero-flux boost) and land 4.9k-21k raw at point blank (sim distance 1716 -> 196 in 8 s; real 1719 -> 1966, system
  IDLE, real hits on the Mora 49-2,058 raw). Why the sim burns: the ships were really backing off; the snapshot's
  vanilla flags carry BACKING_OFF (the "backing off now" state; the capital's also DO_NOT_PURSUE), but the sim reads only
  BACK_OFF (VanillaSim:244), so it starts them not backing off and `burnWant`'s backing-off veto is off at t+0; target
  beyond reach and within 30 deg -> burn, then no turning for 2 + 5 s. Also missing from the sim's burn AI: vanilla's
  enemy-cone, missile-cone and `surrounded` vetoes (systems.md §9.2; `dashPathSafe` checks allies only). Unconfirmed by
  switching the systems off (the replay applies the snapshot's own tuning). The same "predicted near-full hull loss,
  real near zero" pattern appears in every seed (55-1,108 ship-snapshots), not yet attributed.
- Over-fire (n48 seed 4, 150-200 s): with every ship flown on its real path (`v-oracle-all`) the sim fires 1.06x the
  real damage (v3plan12 1.28x on the slice); missiles 451 vs 436 per window, guns 1,017 vs 1,067. So ~80 % of the
  over-fire is path divergence (ships in range in the sim that weren't really), not weapon logic. Traced: a reckless
  vanilla destroyer (31b0caf3) retargets in the sim at t+1.5 and charges a CAT ship while the real one kept its target
  to the north, flew away at 141 su/s and vented; a real reckless Hound strafed away at up to 268 su/s where the sim's
  held 400-480 from its target. Weapon-level leftovers (~6 %): a sim-only overload (target flux running 0.28 ahead of
  real) flips the missile overload rule into firing all Harpoons; fixed / slow guns keep firing ~12 deg off where the
  real ones stopped (aim tolerance for 5-deg mounts unchecked). Fire counting (FireControl.shoot vs the trace's fire
  record) is equivalent; the replay's fired window is (1, 10] s in the sim vs (t+1, t+10] real (a slight bias against
  the sim).
- Closing, vanilla side (seeds 1, 6): at the snapshot, target and hold range match the game (sim hold = real mr for
  10 of 14 enemies, same target for 12 of 14), and the hold formula matches movement.md §4.4. Found:
  1. The zero-flux boost model added today (`boostTick`) boosts a ship whose flux reads 0 with its shield up. The game
     resets the boost timer whenever flux rises above the zero-flux minimum (FluxTracker `increaseFlux`,
     String.java:405-425), and shield upkeep raises it every frame, so a shielded ship never gets the boost; in the
     trace, enemies at zero flux are boosted with the shield off (median 0.9 of the boost) and not with it on (0.0).
     Zero flux with the shield up is 21-33 % of enemy destroyer / frigate time: about a quarter to a third of the
     steady destroyers' +441 in seed 1. Traced: a steady Enforcer at real speed 62 (cruise) the whole 12 s, the sim's
     closing at ~95 su/s. Same in the sim's Defense: upkeep and dissipation in one step leave flux at 0.
  2. (partly a hypothesis) The sim lacks the strafe's sticky retreat: StrafeTargetManeuverV2:931-940 rule (c) keeps
     fluxDisadv while BACKING_OFF was set over half of the last 5 s and the nearest enemy's distance is opening
     (movement.md:205-206 marked [U]), plus the back-off branch's threatOfT term and the approach branch's inDanger gate
     (movement.md:283, 293). A steady Enforcer really turned away at 221.6 and opened 523 -> 1,324 while the sim's held
     ~520 and closed; what started the real retreat is not established.
  Also: the seed 1 Legion (capital, +762) is unexplained; real vanilla ships switch maneuver target about every 2 s.

### Vanilla sim closer to vanilla (2026-11-18, replayed on n48)
Each change is a `VanillaSimParams` switch (default on); `v3plan12-old` turns them all off.
- Zero-flux boost: off while flux rises (any increase above the minimum level resets vanilla's timer; shield upkeep does
  every frame), and the boost's +10 turn capped at half the captured rate (vanilla adds it before the turn multipliers).
- Phase: the cloak's x3 only while phased (snapshots taken phased used to keep it all horizon), phased top speed cut by
  hard flux (PhaseCloakStats: x 0.33 + 0.67 (1 - min(1, hard / 0.5))) in place of the old x2 speeds; vanilla's attack
  uncloak (rand 2-8 s since the last, target within 30 deg).
- Back-off: ships start backing off from the captured BACKING_OFF flag (the sim read only BACK_OFF); the strafe's sticky
  retreat (rule (c), StrafeTargetManeuverV2:931-940) on a StatHistory of BACKING_OFF and the nearest enemy's edge
  distance (sim/StatHistory.kt, vanilla's mean / regression-slope semantics).
- Burn drive: vanilla's path vetoes (enemy 30-deg cone to 3 x burning speed, the target counted; hostile missiles in a
  210-deg arc; `surrounded` with A.java's angle centroid->enemy vs enemy->ship, and the chasingFar exception off while
  backing off) and the toggle's own activation rules R1-R6 (A.java:375-605: `want`, the dangerous-target gate R2 on
  STRIKE weight, far1/far2 against 3 x speed, facing within 17.5 deg, DO_NOT_BACK_OFF 5 s on R3). The shared dash rule
  (any faced target beyond reach) burned 3-6x as often as reality.
- Displacer (sim/DisplacerSystem.kt): 3 charges, 0.1/s, the jump 300 along the velocity after IN 0.25 s, shield off
  through it, vanilla's retreat / defensive / flee / chase hops and destination check; CAT ships too (vanilla's system
  AI runs under V3ShipAI). Replaced the hint model, which hopped every half second (3.9 vs 0.6 real per 10 s).
- Replay: `system uses within 10 s per ship-snapshot` (sim vs the trace's off->on `sys` switches).

n48, all six seeds (+10 s, ship-snapshot weighted; `v3plan12` vs `-old`; seed 4 rerun with the boost-turn fix):
| | CAT hull sim / real | vanilla hull sim / real | position error CAT / vanilla | fire sim / real |
|---|---|---|---|---|
| all six, `-old` | 124 / 80 | 175 / 55 | 536 / 810 | 1.30 |
| all six, new | 83 / 80 | 146 / 55 | 516 / 751 | 1.17 |
| seed 1, `-old` -> new | 255 -> 112 / 89 | 250 -> 155 / 60 | 635 -> 569 / 828 -> 704 | 1.41 -> 1.09 |
| seed 8, `-old` -> new | 115 -> 78 / 150 | 29 -> 34 / 8 | 736 -> 712 / 1,609 -> 1,427 | 1.94 -> 1.98 |

Seeds 2, 4, 5 and 6 barely move (no burn drives or displacers in the fight). Uses per ship-snapshot within 10 s, new vs
real: burn drive CAT 0.21 vs 0.12 (old 0.40), vanilla 0.19 vs 0.06 (old 0.42); displacer vanilla 0.19 vs 0.53 (old
3.86), CAT 0.53 vs 1.43 (old 0); displacer_degraded 0.47-0.80 vs 0.74-0.90.

Still off (next): microburn (still the shared dash rule) 1.1 uses per 10 s vs 0.5-0.6 real; jets 0.30 vs 0.75
(CAT) and 0.49 vs 0.66; the displacer now under-used (CAT 0.53 vs 1.43, vanilla 0.19 vs 0.53: highThreat and the
incoming-damage / shield-coverage hop are not modelled); burn drive still 0.19 vs 0.06 for vanilla ships (FF danger,
hulks, asteroids, the bomber count and the dodge are not modelled); vanilla hull lost still ~2.7x real; fire 1.8-2x in
seeds 6 and 8; own-side vanilla ships 1,250-1,460 position error (unchanged by these fixes).

### Vanilla hull over-prediction traced: the Tempest's drone strike (2026-11-18, n48 seed 5)
Seed 5's vanilla excess (hull lost by +10 s 299 sim vs 84 real) sat on six steady carriers / long-range ships (Mora,
Venture, three Condors, a Manticore) that the sim killed and that really survived. Traced the Manticore at 488.44 (sim
4,710 hull lost, real 0): the CAT Tempest 1cecba9d landed 11,037 raw on it in the sim, 18 raw (beam ticks) really;
its guns fired only ~1.8k, the rest was its system. `drone_strike` (Termination Sequence) is captured as a generic
damaging system from its AI hints (1,200 damage at 400, range 1,500) and used whenever ready: cycle max(0.25 s, 1 s),
unlimited uses, no flux, so 1,200 every second. Vanilla (DroneStrikeStats, ai/system/dosuper.java): each use turns one
of at most 2 Terminator drones into the missile (drones come back at the bay's replacement rate), costs 600 flux, and
the AI fires only on a target score >= 5 and >= a threshold that rises with missing drones, slow replacement, own flux
and nearby missiles / fighters, and against a target not overloaded only with probability (flux - 0.75) x 4 x 0.25
(else a 1 s pause). With it switched off (`genericDroneStrike = false`): seed 5 vanilla hull 299 -> 83 (real 84); all
six seeds 147 -> 117 (real 55). Other seeds have no Tempest. Not yet: vanilla's drone strike rules.

### n49 (2026-11-18): vanilla-sim fixes + drone strike; first subagent wave
n49 (hull lost own / enemy, n48 in brackets): seed 8 0.55 / 1.00 win at 368 s (0.99 / 0.32); seed 6 0.23 / 1.00 win at
515 s (0.89 / 0.62); seed 4 0.63 / 0.84 (1.00 / 0.51, wiped); seed 2 0.56 / 0.91 (0.85 / 0.47); seed 5 0.92 / 0.56
(0.45 / 0.96); seed 1 0.92 / 0.39 (0.63 / 0.62). Totals 3.80 / 4.69 (4.81 / 3.50).
Subagent findings (one per gap) and what was done:
- Microburn: the sim ran the old shared dash rule (~98 % of its uses); vanilla's §8 rules need the flux edge `want`, far1
  with the radii, facing +-17.5 deg and the `ahead` strength test (allied weight in a 210-deg arc ahead of the end point vs
  2 x enemy weight within 1,750, the target excluded). Now `microburnWant` (switch `microburnRules`). Uses per 10 s
  1.1-1.4 -> 0.16-0.23 (real 0.34-0.50: now under; the dodge / retreat / order rules aren't modelled).
- Burn drive on CAT ships (sim 0.30 vs real 0.04): vanilla's system AI does run under V3ShipAI on its own inputs; the sim
  lacked the friendly-fire danger veto (N.java:404-506: allies near the dash path within a radius set by their speed,
  450-1,200 su); CAT ships cluster on the same targets. Now `ffDanger` in both burn kinds (`dashFfDanger`): 0.16 vs 0.05.
  The rest traced to sim enemies stopping where real ones keep fleeing (one ship, seed 1).
- Drone strike (now too rare, 0.03-0.17 vs 0.13-0.44): (1) vanilla's +3 term reads the target's damage in the last 10 s
  from before the snapshot; the sim's history started at zero, so first strikes (and the overload chains after them)
  never happen: new always-on `capture/DamageHistory` (hull + armor + shield damage) -> `SimDefense.recentDamage`, aged
  out over the forecast; (2) the own-target x2 never applied to CAT ships (a.target unset): now their steering target.
- Executor shield down (n49 seed 6): vanilla's autofire discipline is per weapon GROUP (summed flux/s; two 400 flux/s HE
  beams = one 800 flux/s group that fails the 10 s free-flux test), the sim decided per weapon: now per group
  (`SimWeapon.group` captured). Also found: the CAT eagle it fights closes in the sim but retreated really (+526 along the
  line), and the CAT Executor lands six beams in the sim vs two really (open); no front-shield facing blend in the sim.
Latest replay on n49 (group and damage-history captures absent there): vanilla hull 156 -> 147 (real 68), CAT 84 -> 80
(66), fire 1.20 -> 1.15. Second wave running: CAT closing, the six-beam over-fire, vanilla hull in seeds 2 / 4, jets and
microburn under-use.

### Second subagent wave and the system models by AI type (2026-11-18)
Findings and fixes (each a `VanillaSimParams` switch):
- Beam range (`FireControl`): vanilla fires a fade-less weapon (beams) over range > 300 only to range - 0.4 effR + effR
  (P.java:618-632); the sim used range + effR, so a CAT Executor held at its beams' edge fired six where the game fired
  the two forward-most (three fw 2<->6 crossings at ~1,857 su in the trace).
- Missiles (`missileVentVeto`, `missileShieldRaise`): vanilla doesn't vent while a dangerous hostile missile arrives
  within ventT + 2 + unfold (A.java:100-109, N.java:2761-2808, `MissileSim.threatCount`), and its shield AI raises for an
  incoming missile; the sim saw missiles only as they landed (n49 seed 2: ships vented / sat shield-off into DEM payloads).
- Jets (`downStopsSystem`): a vent or overload sends an active system to charge-down (99 of 115 short real jets phases);
  the turn-time term also for a ship not rotating. Open: vanilla's system AI on a CAT ship reads vanilla's shadow
  maneuver (wished heading/facing), not CAT's steering (a crude mimic closed half the CAT jets gap).
- Captured speed boost (`stripCapturedSystem`, `SimShip.engineClean`): a snapshot taken with a speed system on kept the
  boosted top speed all horizon and then added the system again (an Odyssey captured mid-microburn at 670 cruise).
  New captures strip the system's "<id> effect" modifiers; older ones are divided out (`MobilityRun.unapply`).
- Corner cheese (`cornerCheese`): the engine flags enemies of a cornered ship with BACK_OFF + BACK_OFF_MIN_RANGE 3,700
  every second (CombatEngine.checkCornerCheese, oO0O.java:303-322); captured STANDING_OFF_VS_SHIP_ON_MAP_BORDER now
  holds all horizon (153 of 296 seed 1 snapshots).
- Not changed: the strafe back-off dropping omni shields matches decisions.md (any back-off takes the flee branch); the
  seed 4 Atlas's real cause is the sim backing off (badTarget) where the real ship advanced, and a CAT Atlas's fire
  landing ~3x in the sim (open). FrameAI retreats `v3Buffer` (2 s) before the published time, the sim at it (design
  question). The replay's cold-start search publishes a later retreat than the in-game plan in ~20 % of ship-snapshots.
System models by AI type (the user: mods add systems with vanilla AI types): `SystemAiType` reads the spec's
getAiType() by reflection (its enum constants are the .system strings; the .system JSON only as a last resort; own AI
script -> CUSTOM) into `SystemInfo.aiType` / `SystemThreat.aiType`; `mobilityKind(info)` / `isDisplacer(info)` /
`isDroneStrike()` dispatch on it (vanilla ids only for older snapshots). Engine effects are learned per system from a
ship seen fully on (`EngineEffects`, the "<id> effect" modifiers) into `SystemInfo.engineMods` and used by
`MobilityRun.limits` / `activeSpeed` (vanilla numbers until learned); the BURN_DRIVE AI's non-burst case; displacer
range from the spec; the drone strike's drones / limit / range / missile speed from its DroneStrikeStatsAIInfoProvider.
Replay on n49 (AI types and learned effects absent there): vanilla hull 147 -> 135 (real 68), vanilla position error
741 -> 688, CAT 523 -> 507; fire 1.15.

### n50 / n51 (2026-11-18): AI-type captures, damper, EMP, shadow heading; hold range
n50 (hull lost own / enemy): seed 8 0.18 / 1.00 win at 299 s; seed 6 0.43 / 1.00 win at 455 s; seed 4 0.36 / 1.00 win
at 467 s; seed 2 0.92 / 0.49; seed 5 0.78 / 0.86; seed 1 0.65 / 0.78: totals 3.32 / 5.13 (n49 3.80 / 4.69).
n51 (+ damper, EMP AI, shadow heading, displacer PURSUING, vent time clause): seed 6 0.27 / 1.00 win at 418 s; seed 2
0.30 / 1.00 win at 453 s; seed 8 1.00 / 0.37 LOSS at 533 s; seed 5 0.83 / 0.90; seed 1 0.88 / 0.75; seed 4 0.85 / 0.54:
totals 4.13 / 4.56. Replay +10 s: CAT hull 69 / 77 real, vanilla 124 / 71 (n50 173 / 88), fire 1.12; seed 8 CAT
21 / 105 (the sim 5x optimistic for CAT in the lost battle: being traced).
Fixes this round (all `VanillaSimParams` switches):
- Damper field (`modelDamper`; Damper, damperAI; a dynamic defense-system slot in Defense.kt for a system used during
  the run): vanilla's use rules; then (subagent) bigShot needs an imminent hostile missile (O00O.java:97 missileDir) and
  `pressure` is per-second armor damage (damage / max(eta, 1 kinetic else 3), shots over 5 % max hull or 25 % hull) from
  outside the evaluated arc (shield's, else toward the target): vanilla damper uses 0.49 -> 0.04-0.35 vs 0.24-0.29 real.
- EMP emitter (`empAI`): vanilla's triggers (flux <= 0.9; a missile or fighter within 500; a non-phased ship whose
  engines lie within 500 and aren't behind its raised shield unless its flux > 0.95), its 500 flux and 5 s no-firing:
  CAT Omens 1.12 -> 0.44 (real 0.65-0.71), vanilla 0.72 -> 0.67-0.74 (0.73-0.78).
- Shadow heading (`catShadowHeading`): a CAT ship's system AI reads vanilla's maneuver wish, not CAT's steering (the
  game: BasicShipAI sets heading/facing, then the system AI, then CAT overrides the engines); `shadowStrafe` is the
  strafe's core move rule. CAT jets 0.29 -> 0.67 (real 0.76). PatchLib / plugin overrides to feed CAT's own heading were
  ruled out: the movement module's getters/setters are obfuscated with no unique shape (the user: no obf dependence).
- Displacer chase (`displacerPursuing`): vanilla ships take PURSUING from the maneuver pick's far branch (CAT ships keep
  the backing-off rule: a distance stand-in overshot 2x).
- Vent danger time clause (`ventCloseTime`, decisions.md §5.1): an enemy inside Rr reaching the inner ring before the
  vent ends also blocks it.
- CAT hold range (the user, from watching n51 seed 6): CAT's Executor held at 1,940 from the enemy Executor (hold 1,916)
  with its beams silent for ~60 s while nine CAT ships worked the target: the hold (engagement range + radii - 200) sat
  past vanilla's fire test for beams. `Pursuit.approachDistance` now caps the hold at the main group's real fire reach
  (`SimShip.fireRange` / `fireBeam`, `Engagement.fireRange`: range + mount offset, + 0.6 r for beams, + r otherwise)
  less 50. Takes effect from n52.
- Tally fix: the generic damaging-system path now records its uses (the EMP showed 0 before).
- n51 seed 8 (CAT lost; sim 5x optimistic for CAT, 21 vs 105), subagent: (1) omni shield facing (~35 %): vanilla aims
  at D.primary (threat-weighted) leaning to the second, turning ~14-20 deg/s; the sim snapped it to this step's top
  shooter. Now `omniAim` (`vanillaOmniAim`): threat = size weights of weapons in range x 1.05 (x0.25 when not on this
  ship), the lean, 100 / radius rad/s: seed 8 CAT 21 -> 31 (vanilla's aimed/firing gates on T.threat are not
  modelled). (2) vents (~30 %, medium): real CAT ships braked to a stop while venting and enemies closed / microburned
  in; the sim kept them retreating (open). (3) quantum disruptor (~20 %): now `Disruptor` / `disruptorAI`
  (`modelDisruptor`; While.java: on its target with flux + cost <= 0.85, wanted when the target is phased / phase or
  its shield covers us or allies are in a 120-deg cone toward it within 2,000; used within 500 x range bonus + 0.56 x
  radii; at full effect a 1 s base overload), captured as SystemInfo (AI type ACAUSAL_DISRUPTOR, range 500 x bonus).
- Vents (the user: "venting ships should retreat"): the sim's CatSteering keeps a CAT ship retreating from its retreat
  time until the vent and the shield's unfold are over, but FrameAI took its mode only from the latest plan, and
  replans during a vent could say "A inf": the ship stopped at its hold range and took the closing enemy's fire
  unshielded (n51 seed 8, Fury 3a91 at 286: 7.2k raw; 39 of 58 CAT vents). FrameAI now retreats while venting and
  until the shield's unfold time after (`Tuning.v3VentRetreat`, default 1). From n53.
- Clumping (the user): n51, CAT ships had an ally within 100 su edge to edge 23 % of the time (vanilla 6 %), within
  300 48 % (19 %); actual contact 0.2 % (vanilla 0.8 %): collision avoidance works, there's no spacing. The user: spacing
  in general isn't the issue, ships blocking each other's retreats are. `Steer.score` now charges RETREAT_COST (500)
  for a candidate within the radii + MARGIN of a retreating ally's path (its velocity over RETREAT_PATH 2.5 s, at 1 s
  and at the look-ahead); `SteerView.retreating` (frame AI: each v3 ship's last mode, vanilla ships' BACKING_OFF; sim:
  CatSteering mode / backingOff). Also: the "don't overshoot the goal" clamp no longer cancels a move when standing
  still is itself penalised (a ship parked on its goal could never step out of a path or a line of fire). From n53.
- Vent retreat reverted to off by default (`v3VentRetreat` 0) after n53a: CAT ships spent 41 % of records retreating
  (n52 26 %), 11 % only because of a vent (Condors: 557 vents). The user: vents never need a retreat of their own.
  Approved vents (`ventTest`) are tested in place on the published plan (no armor/hull loss while down), greedy vents
  (VENT branch) search their own retreat time, and vents during a planned retreat come after the retreat time anyway;
  the sim retreats only from the retreat time, so a forced retreat flies something the plan never checked.
- Search settling (n52 traces, 24,321 snapshots): 60 % settle before the 12-sim cap, 49 % in the first round (the
  carried hints confirmed as they are), mean 6.9 search sims; 87 % of ship x branch retreat tries never move within a
  snapshot. Of the capped snapshots 67 % hold a real bisection, 33 % only ships walking down to "unsaveable": `Bracket.shift`
  cleared the verdict and dropped the fail time once it reached 0, so each snapshot re-walked never -> half -> ... -> 0
  (a seed-5 hound for 544 s), with the same order (retreat now) every time. `Bracket.carried`: the verdict carries to
  the next snapshot, published as retreat-now, and its validation try is 0 (one sim re-confirms it; a clean retreat at
  0 clears it and the search moves later again). From n55 (after the n54 buffer A/B).
- Crowding (the user, n53: advancing ships clump too tightly): `Steer.score` charges a ship not retreating up to
  CROWD_COST (100) for ending the look-ahead within CROWD_GAP (200 su edge to edge, past MARGIN) of an ally, linear to 0
  at the gap: a light push (a line of fire costs 400, a retreat path 500). Same function in the sim. From n55.
- Dynamic speed (tuning harness, `TuneBattleDriver`): v3 rounds are now steered by the age of the orders in force (the
  worst over each game second; slowed x0.85 above cat.tune.maxAge, default 0.3 game s, sped up x1.08 under 2/3 of it)
  instead of snapshots per game second. The rate misread v3: settled snapshots end after a few sims and wait for the
  0.1 s snapshot floor, so steady phases read fast and pushed the speed up, while a snapshot that needs all its sims
  ran stale (n52 at x3: full cycle p50 0.03-0.07 s but p99 0.4-0.9 s; 13+-sim snapshots averaged 0.16-0.29 s). Old
  predictor rounds keep the rate rule. From n55.
- Retreat field in v3 (the user, after n54: "dont we retreat behind allies?": v3 didn't; v2's `RetreatField` was never
  ported to `Steer`). Retreating with the field filled (`SteerView.field`: gun reach + radius, size weight, closing
  within `retreatBufferSeconds`, cover = holding the line, hull level, death explosion), `Steer.velocity` scores each
  candidate's end point by the field (x FIELD_SCALE 1,000) instead of a goal distance: each enemy's gun reach (+ radius
  + 200) is a pit, except where an ally holding the line has its hull across the line from that enemy to the point
  and is closer to it (`Steer.shadow`, fading in over 300 su behind the ally: its shots hit the ally first), plus a
  faint pull away. v2's cover hill (worth up to a pit for being farther from an enemy than its nearest covering ally,
  anywhere) was dropped: the user, "with this check we probly dont need an actual field behind allies"; it also paid
  for standing beside an ally in the open. Beyond every enemy's reach plus its closing in the buffer the ship holds
  (v2's beyondBuffer). A damaged ship (hull < `retreatSpaceBelowHull`) treats its death explosion's reach from allies
  as a collision. Filled by FrameView (reach and closing cached 1 s per ship) and the sim's CatSteering
  (`VanillaSimParams.retreatField`), so the planner forecasts the retreat that is flown. From n55.
- Buffer A/B (n54a 2 s vs n54b 1 s, same build, seeds 1,2,4,5,8 replayed; n54a seed 6's trace broke at 5 s). CAT
  mean |sim - real| at +10 s, 2 s vs 1 s: position 460 / 442, hull lost 116 / 101, armor 67 / 56, raw taken 907 / 837,
  fired 1,830 / 1,761, landed 1,088 / 1,161, nearest enemy 372 / 348, flux 0.17 / 0.17, new overload wrong 3.8 / 3.2 %.
  Results: own / enemy hull lost 4.46 / 4.00 (1 win, 1 loss) vs 4.35 / 4.60 (2 wins). The tighter buffer didn't cost
  accuracy; `v3Buffer` default 1 s from n55 (the user). The replay now reports mean absolute error for every stat
  (the user: "we really should be doing average error for everything"; means hid offsetting errors: n52 CAT hull lost
  91 vs 73 on average, 104 error per forecast); `tools/ab_sum.py` judges A/Bs on it.
- Crowding cost replaced by an advancing-ally lane cost (from n56). The user saw ships freeze in place in n55, even in
  the fly-in: the symmetric crowding cost charged a ship for ending within 200 su of an ally at the look-ahead, with
  allies at constant velocity, so at the back of a moving pack standing still (the ships ahead pull away) beat moving
  on. The user: allies in the way are closer to the enemy and have movement to spare. `Steer.score` now charges
  LANE_COST (200) to a candidate within the radii + MARGIN of the lane of an advancing (not retreating) ally that has a
  target and is farther from it than this ship: the lane runs from the ally toward its target, max(LANE_MIN 600, its
  speed x 2.5 s) long, at most half way, checked at 1 s and the look-ahead. Only the ship in front pays, so the one
  behind keeps coming and the front one steps aside; no deadlock. Also still in n55: a retreating ship beyond every
  enemy's reach + closing holds still (the retreat field's stop), which can look like a freeze early in a battle.
- Vanilla AI probes in traces (test only; the user: obfuscated names are fine for testing if the code sits on a
  separate path and is never switched on in a release mod). CAT offers one inert hook,
  `TraceRecorder.extraShipFields` (null in play: one null check per ship record); the smoke check mod sets it
  (`native-smoke/live/check-mod/src/livecheck/VanillaProbes.java`, registered in TuneBattleDriver's static block).
  It reads `BasicShipAI.threatEvalAI` (readable field name, obfuscated type) through method handles and writes
  `"va":{"tt":<threat total>,"k":<2 + bravery>}` on each ship record: highThreat = tt > 0.5 k (the displacer's
  defensive hop and DO_NOT_VENT), someThreat = tt > 0.1 k (docs/vanilla-ai/systems.md header). Member names are
  from 0.98.5a-RC7 Windows (`ô00000()`, field `float`); a missing member turns the probe off with one log line.
  Tested in a 90 s traced round: 95 % of ship records carry it, both sides, k 7. Next probes on the same path as
  needed (drone-strike score/threshold, phase cloak state). Route B (PatchLib hooks on the system AIs) only if
  sampled state proves too coarse.
- Map-edge pit in the retreat field (from n57). n56's AI flags ("fl" on ship records, new) showed 70 % of real vanilla
  back-off time in runs >= 3 s carrying STANDING_OFF_VS_SHIP_ON_MAP_BORDER: the engine's checkCornerCheese
  (CombatEngine.java:3027, RC4) tells the enemy to back off to ~3,700 from a player-side non-frigate within 1,000 of
  a map edge or in a corner zone (isInCorner :3175; enemy outnumbering, the ship could be surrounded). CAT ships set it
  off by retreating to the edge (seed 8: a medusa at x 8,011 from t 330, the whole enemy fleet stood off ~60 s at a
  time; seeds 1, 2 alike), stalling battles. The sim captured the flag already. `Steer.edgePit`: depth 0..1 in the
  engine's zone (full inside, ramping over EDGE_MARGIN 500 before it), x EDGE_PIT 4 in the field; a retreating ship
  beyond the buffer holds only outside it. Frigates are never flagged, so no pit. Map size: SteerView.halfW/halfH
  from the engine (FrameView) and from Snapshot.mapHalfW/H (new, "mapW"/"mapH"; 0 in older snapshots = no pit).
- Trace additions for fighters (from n57; the user: "calculate fighter hp and weapons diverted/blocked to firing at
  fighters"): fighter ship records carry hp, mhp (max hull), ar (mean armor left per cell), sh (shield on); every hit
  on a fighter is an `fhit` record (src, del, raw, type, shield, w = weapon id), a kind of its own so ship-damage sums
  are unchanged; ship `hit` records also name the weapon (`w`). Vanilla autofire (gunnery.md §5): PD shoots missiles
  first, then fighters/ships by least turn; other guns take a fighter whenever the ship target is out of their
  range/arc and the fighter needs the least turn; shots are also absorbed by hostile fighters and missiles crossing
  their path. The sim has fighters only as bodies (no hit points, never targets), so all that fire goes at ships.
- Point defense fleet-wide (from n58; VanillaSimParams.fleetPd, replay A/B models v3plan12-ownpd and
  v-oracle-all-ownpd). n56 missile fates (agents/missiles56, exact joins of the trace's missile ids to their M hits):
  the sim's guidance is right (flying the sim's guided() on the real target path, 86-90 % of real guided missiles
  would hit, and only 4-15 % of those really miss), but real missiles die on the way far more: land share of resolved
  damage real vs sim locust/squall 0.66 / 0.90, torpedoes 0.36 / 0.60, harpoons 0.32 / 0.52, SRMs 0.40 / 0.64, MIRVs
  0.63 / 0.95. The sim's attrition was the target's own PD only; of 3,114 real guided missiles damaged on the way,
  45 % had only the target's PD in range, 11 % it and allies', 16 % only allies', 28 % no PD at all (likely fighters
  and guns: next). Now each ship with PD has one PdFire on its own path (silent while dead, venting, overloaded or
  phased), shared by all the missile sims of its side: every weapon engages one missile per step, whichever ship it is
  aimed at; a missile's hitpoints take the sum over defenders. Also found, open: the sim fires far fewer breach
  (0.15x) and pilum (0.26x) missiles and 3.3x the MIRVs; Hydra warheads start their DEM run ~1.5 s after the split
  in the game, 5 s in the sim; DEM drone beam raw in the trace reads ~12x low.
- Four n56 fixes (from n58; replay A/B models v3plan12-pre58 (all off), -nocand, -nospread):
  - Missile candidates (VanillaSimParams.missileCandidateCooldown): the attack module's candidates now need live ammo
    and cooldownRemaining <= 3 (missile-fire.md §4.4); the sim tested the captured ammo only, so a launcher in a 15 s
    cooldown won the pick and held the module for its 3 s timeout over and over (n56 seed 4, venture c55bc118:
    breach SRMs 119 sim vs 715 real launches; REPLAY_DEBUG showed w4 forced through COOLDOWN 14.7 -> 13.2 while both
    breach launchers sat held). Disabled weapons count as disabled only until their time runs out.
  - Armor-hit lanes (spreadHits; SimDefense.laneCells, new capture): hits from one direction rotate over five lanes
    across the hull (0, +-0.3, +-0.6 of its half-width seen from that ray) instead of one cell per ray (one cell took
    ~31 % more hull than the same real hits at their real points, agents/vanillahull54). Older snapshots spread over
    the neighbouring rays (+-15, +-30 deg).
  - Missile friendly-fire hold (missileFfHold; SimWeapon.friendlyFire, from each weapon's projectile
    collision class from the weapon spec, sim/weapons/CollisionRules): guided missiles that can hit allies hold on a blocked line like
    projectiles (n54b seed 4: a 30-missile frag salvo fired through an ally the real atlas held for).
  - Drone strike missile term (droneStrikeMissileFilter): vanilla's threat count within 10 s (MissileSim.threatCount)
    plus its heavy-missile count within 1,500 (MissileSim.heavyCount, N.Ô00000: damage >= 200, frag x 0.33, closing),
    not every missile within 1,500.
  Replay A/B on n56 (all six seeds, +10 s mean |sim - real|; n56 snapshots have no lane capture, so the armor spread
  ran on the neighbouring-ray fallback): vanilla hull error 130 -> 116 and bias 163 -> 143 (real 92), CAT hull error
  101 -> 96; almost all of it the armor spread (-nospread: 130 / 163). The candidate fix moved totals little; the
  drone strike's enemy uses went 0.48 -> 0.55 per 10 s (real 0.40), CAT's unchanged (0.32 vs 0.44).
- DEM trigger angle (from n58): DemInfo.triggerAngle (DEMScript skips the minimum delay once the DEM, seen from its
  target, is that far from its spawn point; DEMScript.java:232-245) and InFlightMissile.spawnX/Y (captured from
  MissileAPI.getSpawnLocation; sim launches and MIRV splits set their own). Hydra warheads (triggerAngle 30-60,
  minDelay 5) start their run ~1.5 s after the split in the game.
- Trace fix, beam raw damage (from n58 traces): beam hits are applied in 0.1 s ticks (trace gaps), each call DPS x
  dpsDuration. 2026-11-17 to -19 the recorder used the frame time and logged beam hit raw ~10-12x low (n57: shield
  flux / raw 9-25 for B and D hits against 0.2-1.7 for projectiles; the damage records' hull matched the ships' hp
  exactly), checked against the beam fire records that had the same frame-time error. Hits now use dpsDuration, beam
  fire accrues over game time. Real hull/armor (damage records) were never affected; real "raw landed" and "fired"
  with beams in n52-n57 traces are low on the beam part.
- Vanilla's threat evaluator, gated (from n59; VanillaSimParams.threatEval, replay A/B v3plan12-nothreat). n56/n57
  probe data (agents/threat57): 43 % of real displacer hops start at highThreat (tt > 0.5 k), hopping at 10.6-15.6
  per 10 s of ready time when highThreat against < 1 otherwise; the sim's in-reach rule covered ~2 %; DO_NOT_VENT
  tracks highThreat exactly (474 / 2). VanillaSim.threatTotal ports RC7 _c1.java (the per-enemy aimed-weapon sum and
  the size x (2 - share) normalisation; see its comment for what is left out), on the sim's live turret angles and
  firing cycles. It runs only for a ready displacer, at the displacer AI's 0.25-0.5 s interval (the user: don't pay
  for ports only 1-2 decisions use; ~5-10 us per call, about +2 % of a sim at most, none in most battles). The
  displacer's defensive hop is now vanilla's: highThreat, or threat > 0 and losing hull, or someThreat at flux > 0.8;
  highThreat also sets DO_NOT_VENT until the next evaluation + 0.5 s, and the captured DO_NOT_VENT holds only 0.5 s
  for displacer ships (it used to hold the whole horizon). Python port vs probe: correlation 0.92 (0.85 on displacer
  ships), highThreat precision 91-94 %, recall 70-83 %.
- CAT ships' vanilla AI config (from n59): V3ShipAI gets a clone of the game's ShipAIConfig with
  turnToFaceWithUndamagedArmor and forceAllowTurnToUndamagedArmorIncapOnly off (the user). Vanilla turns to spread
  damage over undamaged armor while its shield is down or it vents; CAT's drive already sets the facing whenever v3
  steers, so this only changes the frames vanilla flies the ship (no orders, stale orders, no target), and the sim never
  modelled the turn for CAT ships. Vanilla ships in the sim keep their captured best-facing offset (the turn as it
  stood at the snapshot), not a re-decided one.
- Start-of-battle freeze fixed (from n59; the user saw ships stop dead in the fly-in since n55). Bracket.settled()
  counted any safe retreat time as settled when no failing time was known; after a failing time aged out (1.5 s),
  the never-retreat probe never ran, shift() walked the safe time down to 0 snapshot by snapshot (validation
  re-confirming it), and the ship was ordered to retreat now with no trouble predicted; beyond the buffer the retreat
  field holds still. Now, with no failing time, only safe = NEVER is settled and validation tests advancing. The latch
  was seeded by the first snapshot: the capture kept the travel drive's fly-in boost (+600 top speed and acceleration,
  TravelDriveStats), so the sim flew the fleets together ~15 s early; the travel drive's effect is now stripped like
  the ship's own system (agents/freeze57: 23 of 25 early freezes in n57, R with the target 3,300-6,000 away).
- A/B results: fighter model (n57 seeds 1, 5, 8): CAT hull error 108 -> 99, raw taken 1,036 -> 969, landed 1,517 ->
  1,285, +2.5 % CPU: on. Threat evaluator: off by default (see VanillaSimParams.threatEval).
- Greedy vent and shield drop fixes (from n60; n59 audits agents/greedy59 and drop59). n59: 259 greedy vents, real
  armor+hull lost over +10 s 858 vs 465 predicted (31 % "bad", > 2x and > +200), 46 % of them on a believed saving
  under 5 % or 30; 41 % at flux under 10 %. The drop branch was flown 12 % of CAT ship time but held the shield down
  0.45 %, real loss 1,771 vs 1,152 predicted (33 % bad); h-branch overloads predicted 151 times, 8 real. Fixes:
  - Search.decideBest / verify: drop or vent must beat hold by switchMargin = max(150, 15 % of hold's loss), on the
    ship and (verify) on its cluster; back to hold needs no margin.
  - The vent-now branch is offered from VENT_MIN_FLUX 10 % flux (was Judge.NO_FLUX 2 %).
  - FrameAI greedy vents: vetoed when a hostile missile or fighter can reach the ship within the vent + unfold + margin
    (trace "g"); n59: a harpoon salvo (3.4k) and hoplon annihilator rockets (4k) landed on venting ships.
  - FrameAI drop: only when the planner's incoming over the next 3 s (DROP_HORIZON) would exceed the free flux
    (vanilla's big-volume exception as a total; n59: shields dropped mid-DEM-payload at a third of the flux bar, falcon
    4,240 hull), and after a drop ends no new one for DROP_REARM 3 s (n59: shields flickered every ~0.5 s under fire).
  Open: the sim's fighters/bombers on a venting ship (strike wings attack only their carrier's target), the sim's
  h-branch overload over-prediction, hull per raw on a cratered nose (fury, n59 seed 8: real 66 %, sim 28 %).
- Greedy vent veto narrowed (after n60; FrameAI.ventThreat, pure rules in sim/v3/VentThreat.kt, tests
  VentThreatTests; offline study agents/veto60). n60's veto (any hostile missile or fighter able to reach the ship in
  the vent + unfold + 0.25 s) fired on 515 ship records (122 vent attempts) with one greedy vent let through: 155 of
  them on missiles alone, 80 on fighters alone, 277 both, 3 neither. Now it sums the armor-hit damage (raw x the
  game's armor multiplier: HE 2, energy 1, kinetic 0.5, frag 0.25) of what heads for the ship and vetoes over
  max(2 x armor rating, 10 % max hull):
  - missiles still able to reach it within their remaining flight time (+ 0.5 s fade) that are guided at it, or
    unguided with a straight path within its radius + 80; a missile guided at another ship never counts; x 0.5
    (misses, allied PD: in n60 26-40 % of rockets, SRMs, bombs and locusts aimed at these ships landed against a raised
    shield and live PD, 73-100 % of pilums and breaches). Nothing is taken off for the ship's own PD: venting
    silences it;
  - fighters whose ship target is the ship (FighterAI sets it to its attack target), not returning, within top speed x
    window + weapon range: loaded ammo weapons in full except ANTI_FTR / PD / PD_ONLY ones (bombs, annihilator pods,
    torpedoes; talon swarmers and fragbombs don't count; an emptied pod counts nothing), guns dps x window x 0.5.
  Offline on the 515 n60 records (fighter targets aren't traced: "attacking" stood in by the fighter hitting the ship
  within [t-3, t+window]; a heading-at-it proxy gives the upper count): 113 records / 20 attempts still vetoed (proxy
  155 / 35); 95 on missiles alone (seed 2's DEM dragons/hydras on the pegasus, locust + breach salvos, piranha
  bombs), 14 on fighters alone, 4 together. 97 of the 113 really took over the threshold from missiles + fighters
  within the window with the shield up; 79 other records did too, mostly from missiles launched after the decision
  (two thirds of the missile damage landing in these windows was launched after it). The n59 cases: hammerhead
  a0aa7fa4 t887.9 (hoplon pods) 8.5x the threshold, eagle 7fae51cf t863.0 (bombs, rockets, hoplons) ~19x, t1170.0
  (12 LRMs guided at it + talons) 2.0x: still vetoed. Centurion d0ca4113 t203.5: not; its four harpoons were launched
  0.5-1.3 s after the decision (vanilla's vent-timing unlock, missile-fire.md §1 f), and n60's rule caught it only
  through LRMs 4 km away guided at other ships. Open: a launch-threat term (a hostile ship with loaded heavy missiles
  in range whose flight lands inside the vent) or the sim forecasting those launches.

### Sim CAT overloads: an empty vent ended zero-flux retreats (2026-11-19, replayed on n59 and n60)

- The planner's sim predicted CAT overloads that didn't happen (agents/drop59: hold-branch sims 151 predicted within
  10 s, 8 real; n56 replay ~4 % wrong, flux bias +0.08). The replay now dumps each CAT ship-snapshot's sim flux
  accounting (REPLAY_OVLDUMP=<file>: flux, hard flux, shield up, shield flux, own-fire flux, upkeep, raw, position per
  second; DefenseOutcome.fireFlux / upkeepFlux, new, detail runs only), joined to the traces offline. On n60 the excess
  sat in one group: ships retreating (R) at the snapshot with flux under 2 %: sim overloads within 10 s 93 of 833
  against 9 real, raw landed 1,686 vs 859, shield flux 1,753 vs 780, flux at +10 s 0.31 vs 0.07. Ships advancing
  were close at any flux (sim 74 overloads, real 90), so were retreats begun with flux (232 vs 243).
- Mechanism: Search.ventTimes gives every retreating ship a sim vent at the first quiet gap after its retreat time,
  and Judge.ventGap counts flux under NO_FLUX as a gap at once. CatSteering.mode advances a ship again once its vent
  is over plus the shield's raise, and with nothing to vent the vent "ends" two steps after it was due
  (CatSteering.move). A ship retreating at zero flux (for armor or hull, often unsaveable "U") turned back ~0.5-1 s
  into its sim retreat and flew into the fire, so every retreat try failed. The frame AI never ends a retreat on a
  vent (retreat = unsaveable or retreat time within the buffer; v3VentRetreat 0). Traced: n60 seed 1 kite 7d252683
  at 194.99 (hull 149, U): the real kite held ~1,365 from grendel 0ea73603 at flux 0, raw 0 over 10 s; the sim kite
  closed to 299 and overloaded at +8 s (position error +1,069 along the line), h and d losses NaN; 33 snapshots of
  that kite in a row looked the same. n59 seed 1 lasher a1c040b7 at 344.48 (the audit's case): sim flux 0.98 at
  +10 s against 0, closing from 1,840 to 700.
- Fix (VanillaSimParams.emptyVentKeepsRetreat, default on; replay model v3plan12-emptyvent = off): a CAT ship whose
  retreat begins under Judge.NO_FLUX keeps retreating after its planned vent, and the sim skips a scheduled CAT vent
  under NO_FLUX (the vent test's gate; DefenseResolver.Stepper ventMinFlux). Retreats begun with flux still end after
  a real vent (real n60 vents begun in R: 104 of 197 ships advanced again within 1-3 s). After: the kite stays at
  ~1,250, flux 0, error 122, h and d 0; the lasher's flux stays 0, h 0 (no drop switch). Unit test: EmptyVentTests.
- A/B, mean |sim - real| per CAT ship-snapshot at +10 s, off -> on. n60 (6 seeds, 8,050): position 412 -> 387, hull
  97 -> 84, armor 59 -> 56, raw landed 871 -> 762, nearest enemy 312 -> 296, flux 0.16 -> 0.14 (bias +0.02 -> 0.00),
  new overload wrong 5.3 -> 4.3 %; sim new overloads 395 -> 315 (real 342); R at zero flux 93 -> 24 (real 9); hull
  bias 87 / 85 -> 74 / 85; nearest-enemy bias +10 -> +65 (the sim ships now stay out where some real ones went back
  in). Vanilla ships: raw 784 -> 740, landed 1,204 -> 1,081, nearest 361 -> 337, hull 87 -> 87. n59 (10,769):
  position 413 -> 391, hull 129 -> 117, armor 89 -> 84, raw 1,119 -> 1,026, nearest 310 -> 288, flux 0.19 -> 0.17
  (bias +0.10 -> +0.07), wrong 6.1 -> 4.0 %, sim new overloads 730 -> 505 (real 92), R at zero flux 293 -> 93 (6).
  The planner's hold-branch retreat tries (new stderr tally "branch sims", per branch and try kind): overload
  predicted in 18.3 -> 16.4 % of ship-sims on n60 (precision 30.5 -> 33.5 %), 22.9 -> 19.2 % on n59 (3.0 -> 3.5 %);
  "advance all along" tries unchanged (a counterfactual: the audit's 151 / 8 mixed them in). CPU: same (n60 176 s vs
  179 s over six seeds, n59 260 s vs 261 s).
- Tried, off by default: VanillaSimParams.catShieldRule (model v3plan12-cshield): CAT shields as FrameAI.shields flies
  them (up for queued shots, missiles or a beam within the raise time + 0.3 s, or an enemy with the ship in gun reach
  + closing; held 0.5 s; else down, so hard flux drains and the zero-flux boost works). The sim kept CAT shields up
  87 % of the time against 45 % real; with the rule the shares match (zero-flux advancing ships 0.24 vs 0.29). n60:
  position 387 -> 375, nearest 296 -> 285, flux 0.142 -> 0.138, hull 84 -> 85, overloads 315 -> 311; n59: position
  391 -> 387, nearest 288 -> 279, hull 117 -> 117. Small gains, no overload effect; left off for the user. Raising it
  only for an enemy targeting the ship (catShieldTargetOnly, model v3plan12-cshieldtgt) cost hull accuracy (n60 90).
- Open: (1) n59 seed 1 lasher a1c040b7, 23 of n59's 92 remaining false overloads among zero-flux retreats: the sim's
  retreat field holds ~1,100 from its chaser, the real one fled along the map edge (x -7,360) until ~1,950-2,000
  and held there: the field's reach / closing inputs differ between FrameView and CatSteering (FrameView: max
  non-missile weapon range + radius, live maxSpeed). (2) n59 retreats begun at 2-30 % flux: sim 173 overloads vs 6
  real at equal raw (4,120 vs 4,386) but shield flux 3,783 vs 2,485: n59's frame-AI drop flicker took the fire on
  armor; on n60 (DROP_REARM) the same group is 48 vs 29. (3) Advancing ships: sim raw landed about half the real one
  (n60 885 vs 1,737 at 2-30 % flux) with the flux level right, offsetting errors to look at.

### Net value and target rules (the user, 2026-11-19)

The user: the goal is winning fights; maximise damage dealt as well as minimise damage taken, but "really penalize our
ships dying/losing hull. armor is a resource, but hull should be a buffer. and the player cares about ships not dying
way more." And shared target choice.

- Net value (`v3NetScore`, default on): a ship's value in a sim = dealt (`Judge.dealt` at the horizon's end: its raw
  share of each enemy's armor + hull lost, plus the enemy's worth when it dies) less its own cost (`Judge.ownCost`):
  `v3ArmorCost` 1 x armor lost (0.5 at first; the user, 2026-11-19: at least an even trade against enemy armor) (worst region, as before) + hull lost at `v3HullCost` 4 a point rising by `v3HullRamp`
  1 x the hull level missing (`Judge.hullCost`: the last point costs twice the first; all of a ship's hull 1.5 x flat)
  + `v3DeathCost` 3 x its worth (max hull x 3 + armor) when it dies within the horizon. An enemy's death credits 1 x
  its worth, ours costs 3 x plus the hull. `decideBest`: the best branch has the highest net value at its published
  retreat time; drop / vent must beat hold by `netMargin` (max(150, 15 % of hold's dealt + cost): the switch margin's
  floor and share in the new units, dealt being noisy since it depends on everyone else). `verify`: a switch is kept
  when its cluster's summed net value beats the plan's sim by `netMargin` of the cluster's dealt + cost (back to hold:
  any gain). 0: the armor + hull lost measure as before. Retreat times are unchanged: the bisection and its trouble
  rules (`Judge.trouble` / `ventTrouble`) set them; letting the net score set retreat times is a later step.
- Target rules (`v3TargetRules`, default on; `TargetRule`, sim/v3/Targeting.kt): each CAT ship flies a rule the sim
  re-applies every retarget step (`CatPolicy.rule`, `CatSteering.pickTarget`), after Churchill & Buro's Portfolio
  Greedy Search. Reach: an enemy's edge within weapon reach + 500 su (`RULE_REACH_MARGIN`: a few seconds' closing);
  none in reach: closest. `CLOSEST` (default, unchanged); `VULNERABLE` (3 down + 2 x flux level when shielded + 2 x
  hull missing - gap / reach); `QUICK_KILL` (least effective HP = hull + armor left + shield HP when up, over its own
  non-PD sustained dps, + time to close to reach: no overkill); `FOCUS` (effective HP over the summed dps of every
  CAT ship that reaches the enemy: the same numbers for everyone, so ships with overlapping reach converge). Rules other
  than closest favour the current target (and at t = 0 the previous snapshot's) a little (+0.5 / x0.8) so ships don't
  flip between near-equal targets.
- Rule search (`Search.verify`, with the branch verification): the rule is carried across snapshots like the branch.
  Each snapshot up to `v3RuleSims` = 2 sims (fewer when branch packs take the `v3Workers`, at least 1) each test one
  move per cluster: the whole cluster to focus together (one-ship moves can't find focus fire), one ship to another
  rule, or the whole cluster back to closest; rotated across snapshots (`ruleMoves`, `ruleCursor`). A move is kept
  when the cluster's net value beats the plan's own sim by `netMargin` (back to closest only: any gain;
  `ruleAccepted`); the best kept move per cluster, none in a cluster whose branch switched on the same snapshot. The
  frame AI flies `Search.targetOf` (the flown rule's t = 0 pick in the plan's sims); rule-test sims aren't published.
- Trace: the search string (`v3` per ship) ends `| tg c|v|q|f` (flown rule) and shows each branch's `net`; `v3s` has
  `kind` "rule" sims (`vc` on movers: kept), per ship `ru` (rule simmed), `rc` (flown after), `tg` (t = 0 target);
  `v3p` `rul` = ships on a rule other than closest; `Orders.rule`.
- CPU (scratch bench on n61 traced snapshots, 3 workers, 12-13 CAT ships a snapshot; other replays shared the CPU,
  times noisy): sims per snapshot 12.45 -> 14.8 (bisection 11.2-11.6 unchanged; verification 0.85-1.3 -> 2.1-2.2 with
  the net score, more favoured switches; + 1.15-1.3 rule sims); planner cycle 320-500 -> 280-490 ms, i.e. within the
  noise (the extra sims run alongside the verification's). Every snapshot now runs the plan's own sim (it used to only
  with a branch candidate). Rules kept on those snapshots: seed 6 one focus move (25 of 480 ship-snapshots on focus),
  seed 1 seven moves (q 19, v 16, f 7 of 798). Unit tests: NetValueTests.
- Open: an A/B in the game (`v3NetScore=0 v3TargetRules=0` against the defaults); a replay model running the rule
  search with the snapshots' real 1 s spacing; whether dealt should weigh enemy hull above armor as ours does.

### Strafing at range (the user, 2026-11-19, after n61)
- Why: the user saw ships stand still for about 0.5 s mid-combat. n61's traces (scratchpad `still.py`): 1,176 runs of
  0.2-1.5 s under 25 su/s (not venting or overloaded) over six seeds; 40 % advancing within 120 su of their hold
  range (Steer's goal was the nearest point on the range ring, so on it the goal was the ship itself and it stopped),
  23 % a flip between advance and retreat (the ship reverses through zero), 19 % retreating, 18 % advancing off the
  ring. None while vanilla flew the ship, so not stale orders. Vanilla strafes at range, and a still ship is the
  easiest to hit. The user: "we should always try and strafe".
- `Tuning.v3Strafe` (default 1): near the ring the goal runs ahead along it (`Steer.strafeGoal`): the ring point turned
  by `STRAFE_FRAC` (0.6) x top speed x `LOOK` of arc, plus the target's motion over the look-ahead; full within
  `STRAFE_FULL` (150 su) of the ring, fading out by `STRAFE_BAND` (600 su). The side (`strafeSide`): the way it already
  goes sideways relative to the target (over `STRAFE_KEEP`, 20 su/s), else away from allies within `STRAFE_ALLIES` of
  the target (spreads the line), else counter-clockwise; from positions and velocities only, so the sim and the live
  ship agree. When the best candidate that way is penalised (collision, line of fire, lane), the other way is scored
  too and taken if better. Shared Steer, so the planner's sims forecast the strafing.
- Unit tests: SteerTests "steer strafe: ..." (on the ring it strafes and faces the target, keeps its side, the side
  away from an ally, flips when blocked, the fade); the old "holds on the ring" checks run with strafing off.
- Open: the advance/retreat flip (23 %) needs hysteresis on the retreat call; check n63's traces with `still.py`.

### No near-empty vents; v3 in the harness's CAT check (2026-11-19, after n63)
- n63 (agents/vent63): 560 of 991 normal vents (`orders.ventOk`) started under 5 % flux and lasted ~0.28 s: shield
  down and guns silent for nothing, twice n61's 263. The planner and the sim already skipped vents under
  `Judge.NO_FLUX` (0.02: the vent test, the gap search, the sim's CAT vent gate, the zero-flux retreat rule), but the
  frame AI vented at any flux above 0. Now `NO_FLUX` is 0.05 and `FrameAI.shouldVent` uses it too, so the game and
  the sim agree on when a vent is worth starting. Greedy vents are unchanged (offered from `VENT_MIN_FLUX`, 0.10).
- The drop-shield branch stays on (the user, 2026-11-19): it's the only overload protection for a ship that can't get
  away. Its under-prediction (n63: real loss 1.9x the predicted) is still open: the "sim armor lost half the real"
  reading that seemed to explain it was a unit mismatch (worst region vs summed cells; see "Damage dealt
  over-forecast" below), so the cause lies elsewhere.
- TuneBattleDriver's "CAT ran on the player ships" check only looked for v2's `CombatAIv2` listener, so every v3
  round logged a false FAIL; it now also accepts a `V3ShipAI` ship AI.

### Damage dealt over-forecast (2026-11-19, replayed on n63 and n61)

- Most of the "2.4x" was the measurement. The trace drops the killing blow's damage record (TraceRecorder's
  DamageListener returned on `isHulk`; inferred: the killing call comes in on a hulk): of 111 n63 ships whose records end
  under half hull, 103 have a hit after their last record of at least half their hull, but the `dmg` records rarely
  reach it (9 of 22 seed 1 enemy deaths: no hull damage at all). agents/trade63 and the replay counted a death only
  when the recorded hull damage reached the hull, so real kills (worth max hull x 3 + armor each) were mostly missed.
  With deaths read from the records ending (under half hull, inside the window), the in-game trades (agents/dmg63
  trade2.py, same rows): n63 projected dealt 692 vs real 642 (+8 %; was 692 vs 293), closest rule 636 vs 641,
  non-closest rules 884 vs 644 (+37 %), own deaths 94 vs 84 (was 94 vs 13: the "7x" was the same artefact); n62
  630 vs 424 (+49 %). Fixed in TraceRecorder (the first call at zero hull is recorded; not yet flown).
- Armor "half the real on both sides" is units: the sim's armorLost is the worst region's drop (rating units), the
  trace's `ar` is the cells' sum. New `DefenseOutcome.armorHpLost` (the cells' sum, the trace's unit): n63 enemy armor
  sim 176 vs real 138 (sim worst region 59), n61 121 vs 77: the sim takes slightly more armor, not less. The main
  replay table's +10 s rows also drop every ship that really died in the window (its records end), so its vanilla
  hull lost (214 vs 155) compares survivors only.
- Replay dealt audit (tools/replay/DealtAudit.kt, printed by every v3plan model; REPLAY_DEALTDUMP=<file> for rows):
  per CAT ship-snapshot Judge.dealt in the search's records of its flown branch, the plan's own sim (planner units
  and armor points) and the trace's (raw share of each enemy's armor points + hull + worth on death); per enemy hull,
  armor points, deaths (real deaths kept) and raw by delivery. Before the fixes, n63 (8,974 ship-snapshots): dealt
  753 vs 655 (+15 %, abs 727), kill credit 474 vs 419, without kills 279 vs 235, raw landed on enemies 1,581 vs
  1,284; n61: 714 vs 477 (+50 %), enemy deaths 398 vs 167.
- Cause 1, beams (83 % of n63's CAT raw over-landing, 89 % of n61's): CAT beam raw on enemies sim 685 vs real 437
  (n63), 916 vs 465 (n61); projectiles +18 %, missiles under (121 vs 188). 63 % of the n63 beam excess came from IR
  Autolance ships (Pegasus, Falcon, Venture): Gunnery never took ammo from a burst beam, so a 0.1 s burst with no
  cooldown fired 500 dps for good (n63 seed 2 at 273.04: Pegasus 6783cc54's four autolances, 26,232 beam raw on the
  enemy Pegasus in 10 s against 1,989 real, the real one firing only its two gravitons, 2,009). And vanilla's
  USE_LESS_VS_SHIELDS latch (P.java:131-160, :559-575): on a shield covering the mount it holds at 75 % ammo or less,
  then waits for a full magazine; other non-PD regenerating weapons wait from one round for a third of the magazine.
  Fixes: `VanillaSimParams.burstBeamAmmo` (a burst uses a round) and `lessVsShields` (both latches;
  `SimWeapon.lessVsShields`, captured from the hint, older snapshots: a fragmentation burst beam with regenerating
  ammo, the IR Autolance), both on. Replay models v3plan12-nobbammo / -nolvs / -pre-dmg (both off).
- A/B, v3plan12-pre-dmg -> v3plan12 (6 seeds each), mean |sim - real| and bias:
  n63: CAT beam raw on enemies 685 -> 547 (real 437; abs 391 -> 270; lvs only 630, ammo only 603); all raw on enemies
  1,581 -> 1,444 (real 1,284; abs 986 -> 908); dealt 753 -> 720 (real 655; abs 727 -> 718), kill credit 474 -> 452
  (419); enemy hull 272 -> 263 (236; abs 192 -> 188), enemy raw abs 1,378 -> 1,277, deaths 409 -> 401 (300);
  vanilla hull (main table, survivors) 214 -> 205 (155; abs 178 -> 174). n61: beam 916 -> 733 (465; abs 572 ->
  412); raw 1,824 -> 1,642 (1,320; abs 1,172 -> 1,045); dealt 714 -> 696 (477; abs 668 -> 663); enemy hull 191 ->
  186 (136; abs 152 -> 151), raw abs 1,289 -> 1,176; vanilla hull 159 -> 154 (95; abs 147 -> 145). CAT fired /
  non-beam landed, position, flux: unchanged. CPU: 1,113 -> 1,077 s over the 12 seed replays (-3 %, fewer beam ticks).
- Cause 2, selection (winner's curse): `VanillaSimParams.rollSalt` re-sims the published plan under other rolls
  (model v3plan12-resim, 3 re-sims): plan - re-sim dealt +7 (n63) / +14 (n61) per ship-snapshot, +2 / +1 for kept
  rule moves: the sim's own roll noise is small, so the rule search's optimism is selection on model error, not on
  noise. In the game it is real: non-closest rules +37 % (n63; q +46 %, v +79 %, f +56 %) against closest -1 %; in
  the cold replay, rows on a kept rule 711 vs 591 real (n63), 712 vs 317 (n61), closest 644 vs 662 / 624 vs 495.
  Kept moves ride the sim's kills: kill credit is half the dealt and kill forecasts are poor one by one (n63: 401 sim
  deaths in the window, 300 real, 209 both; healthy ships over half hull 4.3 % sim vs 2.9 % real).
- Cause 3 (traced, not fixed): cascades. n63 seed 1 at 196.02, full-hull Enforcer 9f48b884: the sim lands 4,206 raw
  on it in 3 s (real 2,983; all on the shield, real 36 % on armor), its flux reaches 0.92 (real 0.48); over 0.5
  vanilla's STRIKE holds lift (missile-fire.md §4.5 h), so CAT Enforcer 498cae9f fires both Reapers at +3 s and again
  at +6 s on the overload: 11,601 raw from it vs 1,610 real (its one real Reaper launched at +7.6 s and missed), and a
  kill worth 18,900 that didn't happen. A +40 % raw error early becomes a kill through flux thresholds.
- Still open: CAT projectile fire +14 % and non-beam landing +30 % (n63 main table 2,958 / 1,689 vs 2,589 / 1,299)
  even on real paths (v-oracle-all: fired +15-20 % on 5 of 6 seeds), so fire discipline or target choice rather than
  motion; enemy kill over-forecast in n61 (2.4x); the rule search's selection bias (a kept move could need a second
  snapshot's confirmation, or the rule score could discount kill credit by its precision); the game's `fire` records
  log beam fire ~10x short (n63 CAT beam fired 98k vs 1.01M landed; the hits match shield flux). Unit tests:
  DamageDealtTests (695 ok).

### Trace writes charged once (2026-11-19, after n64)
- n64 seed 5: the game hit Starsector's write limit (524,288,000 characters per game process, counted on every write)
  in its server's second traced round; the trace stopped at 226 of 541 s and the result file was never written, so the
  queue waited on it until stopped by hand (result recovered from launch.log). Cause (agents/frame64): the timed flush
  (`TraceRecorder.FLUSH_EVERY`, 5 s) rewrote the same unfinished 900 KB part until it filled, charging about twice the
  trace's size; one traced round is 107-299 MB on disk. `TraceRecorder.flush` now writes the buffer as its own part and
  starts the next, so each character is charged once (smaller parts; readers sort `part_*.data` by name, still fine
  under 1,000 parts a round).

### Overloads in the net score, the drop rule shared, the final unsaveable check (2026-11-19, after n64)
- Audit (agents/ovl64, n64 44 CAT overloads, n63 51): the published plan saw the overload >= 3 s ahead in 24 of 44; 40
  of 44 ships were marked unsaveable (U) and already retreating. An overload cost nothing in `Judge.net`; at the
  planner's decisions 2-8 s ahead only 45 % of the overloaded seconds fell inside the 10 s horizon (agents/ovlfix
  calib2.py: 56 overloads the published plan saw, 31,400 real armor + hull lost past the horizon). U came from any
  search sim's "retreat now" try ending in trouble (other ships on rotated patterns; trouble includes the event
  margin), a median 5.4 s before the overload at flux 0.69. The sim's CAT drop ships ran vanilla's evalDrop while the
  frame AI ran its own gated rule.
- Overload cost (`Tuning.v3OverloadCost` 1; `Judge.overloadCost` inside `ownCost`, so `decideBest`, `verify` and the
  rule search all see it): for the overload's seconds past the horizon's end, T, exposure T x `v3OverloadExposure`
  (0.12) x the raw a second landing on the ship in the 2 s before the overload, `v3OverloadHullShare` (0.6) of it hull
  at the hull cost (ramp from the hull left at the horizon's end), the rest armor; plus lost fire T x `v3OverloadFire`
  (1) x its dealt a second while not overloaded. Calibration: real tail loss 31,400 vs 0.178 x pre-overload raw x T =
  45,800 (0.178 = the overloaded ships' loss per raw/s before over their whole overload), so 0.178 x 31,400 / 45,800 =
  0.12; hull share 0.62 of the overloaded loss. Not charged: seconds inside the horizon (the sim has them; it
  under-forecasts them, real/sim 1.47 over the horizon on those 56), death from the tail (one noisy estimate).
- Drop rule shared (`sim/v3/DropRule.kt`: `wants`, `Latch`, `Forecast`; `VanillaSimParams.catDropRule` on): the frame
  AI's overloadDrop and the sim's CAT drop ships run the same test (planner's incoming over the next 3 s >= free flux,
  tank < limit, level >= 0.2) and latch (0.5 s least down, 3 s re-arm; the sim never while overloaded or venting). The
  sim's "planner's incoming" is the raw on the ship in its last drop (else hold) sim, moved over by its age
  (`Search.dropForecast`), as the frame AI reads the newest orders; without one, the queued hits or the last second's
  raw going on. Replay model v3plan12-olddrop: the old rule.
- Final unsaveable check (`Tuning.v3FinalUCheck` 1, `Search.finalCheck` in `verify`, the user's design): each ship
  marked U (or carried) whose published try is "now" is re-checked on verification's base sim (the published plan's own
  sim, already run every snapshot while target rules are on; alone only when nothing else is to be tested): cleared
  (`Bracket.clearUnsaveable`) only when that sim shows no overload and no event-margin trouble over the whole horizon.
  A cleared ship keeps retreat-now this snapshot (validated by that sim) but leaves the orders' unsaveable set (the
  frame AI's unconditional retreat), and from the next snapshot its search tries later retreat times instead of
  re-testing "now" under the carried verdict.
- Replay A/B (12 seeds, n64 + n63, cold search per stored snapshot). Drop rule alone (switches off, olddrop -> new):
  drop-branch ship-snapshots n64 88: armor + hull by +10 s sim 917 -> 809 vs real 793 / 816, abs 821 -> 808, flux abs
  +5 s 0.169 -> 0.178; n63 48 -> 42: sim 537 -> 731 vs real 760 / 768, abs 446 -> 416, flux 0.206 -> 0.181; CAT all
  flux / hull / armor errors unchanged within 1 (n64 +10 s hull abs 76 -> 75). All three on vs drop rule alone: plan-sim
  overloads past the horizon n64 253 -> 212, n63 144 -> 118 (mean cost 2,100-3,100 each); CAT new overloads by +10 s
  n64 2.95 -> 2.50 % (real 2.00 %, wrong 3.86 -> 3.43 %), n63 1.80 -> 1.51 % (real 1.77 %, wrong 2.48 -> 2.27 %); CAT
  hull / armor / flux errors within 1; drop confirmed by verification up (n64 seed 1 61 -> 69); drop-branch ship-snapshots n64 102 (sim 793, real 744, abs
  796), n63 56 (sim 1,011, real 787, abs 747: over-forecast on the extra drops). U cleared: n64 23 of
  541 ship-snapshots, n63 10 of 358 (no carried verdicts in the cold replay). CPU per snapshot (1 worker): 604 -> 615
  (drop rule) -> 628 ms n64, 582 -> 593 -> 604 ms n63, about +2 % each; no extra sims (verification sims 953 -> 955).
- Risks: the cost charges phantom late overloads too (the sim predicted 2.5 % vs 2.0 % real on n64), pushing some
  ships to drop/vent; lost fire includes kill credit (lumpy); the replay can't show the carried-U effect. Unit tests:
  OverloadDropTests (726 ok).

### Flux trip (the user, 2026-11-19, after the n64 overload audit)
- Why: in n64 the flown plan saw only 24 of 44 CAT overloads 3 s or more ahead; the sim under-forecasts shield flux
  (predicted flux at the overload a median 0.79 vs 1.0 real), largely fire it can't see (salvos and wings launched
  after the snapshot, under-forecast guns; agents/ovl64). A frame-side check on real flux catches some of it.
- `sim/v3/FluxTrip.kt` (pure, unit-tested; fed by `FrameAI.shields`): real flux level every 0.1 s, and each
  snapshot's predicted flux path (`Orders.fluxPath`: the flown branch's sim of the snapshot, `Search.flownResult`, every
  0.25 s for 4 s). It trips when the real rise over the last `v3FluxTripWindow` (2 s) beats the rise the plan from the
  window's start predicted (that plan at most 1 s older than the window's start) by more than `v3FluxTripExcess` (0.2 of
  max flux) at `v3FluxTripFloor` (0.7) flux or more; then the shield is down `v3FluxTripDrop` (1.75 s), no new trip for
  `v3FluxTripRearm` (3 s) after. Trace code `T`. Switch `Tuning.v3FluxTrip` (default 1).
- The setting is the user's pick from the offline sweep (agents/fluxtrip, n63 + n64): it caught 23 of 44 / 21 of 51
  overloads with a median 1.6 s lead, 0.23-0.38 false alarms per shield-up ship-minute (28-38 % precision); as a ~2 s
  drop the false alarms cost about a quarter to a half of the overload damage caught; as a vent or retreat they'd cost
  more than they save, so it only drops the shield.
- The sim doesn't model it (it reacts to what the sim got wrong). Check n66's traces: trips, overloads after them, and
  damage during the drops vs the offline estimate.

- n66 (agents/vent66): 104 trips, 12 % followed by an overload within 6 s (offline 28-38 %), 0.57 false alarms per
  shield-up ship-minute; false alarms took ~35k extra armor + hull (one missile trips it, the rest of the salvo lands
  on the dropped shield's hull), and 12 of the run's 30 overloads came 1.5-6 s after a trip (delayed, not prevented,
  and larger). Default off (`v3FluxTrip` 0, the user, 2026-11-19). A rework would need: no drop with a salvo inbound,
  a vent or retreat after the trip rather than raising the shield into the same fire, and a new offline measure.

### Branch search: one deviation per cluster (the user's design, 2026-11-19, after n66)
- Why: the round-robin (in sim j ship i flies branch (i + j) mod its branch count) put about half the fleet on branches
  it doesn't fly in every search sim, and outcomes are bimodal on what the others fly. n66 seed 1's enforcer (8b17,
  snap 143.63) scored "lost 6900, net -93,600" on its flown drop branch from the one sim behind that try (five allies
  on drop branches they didn't fly, one venting) while all five sims of the plan (base, 3 verify, rule) showed it
  untouched, as it really was; trade audits found 14-35 such death-sized rows a run (scratchpad branchbug.py).
- `Search.run` (switch `Tuning.v3ClusterSearch`, default 1; 0 = the round-robin): rounds keep their size (the most
  branches a ship has). Sim 0 of a round flies every ship's chosen branch; in each other sim at most one ship per cluster
  (`clusters`, `v3ClusterRange`, as verify) flies another branch (`deviation`: unfinished first, then fewest tries this
  snapshot, then the ship and then the branch that deviated longest ago, both carried across snapshots; no pair twice a
  round). Ships of different clusters deviate in the same sim. Every branch keeps one retreat try per round, flown in all
  the round's sims (tries stay simultaneous).
- Clean evidence: a ship's result is clean when no cluster-mate flies a branch it doesn't fly in that sim. Only clean
  results move its brackets (`Bracket.update`, so the unsaveable mark too) and `lastBy` (vent gaps, drop forecast,
  `flownResult`). Records keep clean and other sums apart (`record`); `recAt` reads the clean mean when the try has
  one. In the search every record that decides is clean (chosen tries come from sim 0, deviations are clean for the
  deviator); the others are non-deviators in deviation sims and, from verification (`recordVerify`), the cluster-mates
  of a switch candidate and every ship of a cluster whose target rule a rule test moves. The plan's own sim is recorded
  clean for all. Verification's sims don't move brackets, and come after the branch choice: they correct what is read
  afterwards (the trace's search string, the trade and dealt audits).
- Replay A/B (`v3plan12` vs `v3plan12-rr`, cold search per snapshot, n65 / n66 x 6 seeds, 1045 / 1059 snapshots):
  sims per snapshot 13.3 -> 14.3-14.4 (search 10.1-10.2 -> 11.3-11.4); branches settled at the search's end 83-85 % ->
  70-73 %; CPU 603-617 -> 634-648 ms a snapshot; death-sized rows (net < -2 x worth, the plan's own sim alive), all
  branches after verification 257 / 414 -> 135 / 196, the flown branch 38 / 42 -> 28 / 31 (after the search, before
  verification, flown 51 / 56 -> 53 / 56: unchanged); favoured switches 665 / 768 -> 400 / 378, confirmed 169 / 205 ->
  112 / 114; flown branch changed on 1.3 / 1.7 % of CAT ship-snapshots (mostly drop or vent -> hold); dealt over-forecast
  plan 631 / 688 -> 614 / 656 (real 565 / 532), mean |search - real| 562 / 588 -> 549 / 578; CAT +10 s flux |err|
  0.131-0.134 and hull |err| 69-71 unchanged.
- Coverage: other-branch tries per (ship, branch) a snapshot, by cluster size 1 / 2-3 / 4-6 / 7+: new 3.7-3.9 / 2.5-2.6
  / 1.4 / 0.6-0.7, all clean; old 3.9-4.2 / 4.4 / 4.0-4.5 / 4.7-4.8 with 1.8 / 0.2-0.35 / 0.0 clean. Most CAT ships
  sit in one 7+ cluster (3000 range), so one deviation a sim is fleet-wide: one clean try per alternative a snapshot
  needs ~20 search sims there, the old four tries ~80. In game the rotation carries across snapshots (each alternative
  every ~2 snapshots at 12 sims); the cold replay shows the gap (the enforcer's drop and vent at 140.8 and 142.9 untried).
- Left: the flown branch's remaining death rows come from sim 0 (no branch deviations): what differs from the plan's
  sim is the others' retreat tries (mid-bisection, not published) and sim vents. Next steps to weigh: rank the plan's own
  sim above the search's, more search sims (the sim-speed work), a smaller cluster range for deviations only.

### Fight clusters, the coupling graph and the sim budget (the user, 2026-11-19)
- Why: with the ally radius most CAT ships shared one cluster, so one deviation a sim was fleet-wide. The user: "it
  should prob be centered around enemies and not allies".
- `Search.fightSets`: a CAT ship's fight is the enemy ships (not fighters or modules) within the longer of its and
  their reach (`v3FightGuns` 1: the guns, no missiles; a carrier's wing range counts) + both top speeds x `v3FightTime`
  (0 s), plus its previous plan's target and its vanilla maneuver target. Computed once a snapshot, O(CAT x ships).
- Fight clusters (`fightClusters`, `v3FightClusters` 1; 2 also for verification) are single linkage over shared enemies.
  They don't split the fleet: pooled over n65 + n66 (20,217 CAT ship-snapshots) 60-65 % of ships sit in 7+ ship
  clusters with any weapon (ally radius 57 %), 42-58 % with guns only. A line chains: each ship shares an enemy with
  the next.
- The coupling graph (`couplings`, `v3DevCoupling` 1, default): two ships are coupled when they share an enemy. In a
  search sim no two deviating ships are coupled (picked greedily in the rotation's order); a result is clean when no
  coupled ship deviates; verification's records use the same rule. It isn't closed under chains, so A and C deviate
  together when A - B and B - C are coupled. With guns and 0 s, 34 % of ships are coupled with 6 or more others and a sim holds 3.5
  deviations (ally radius 2.4).
- Verification keeps the ally-radius clusters: fight clusters were the same size (identical A/B numbers), and the
  coupling graph is no partition (packed candidates sharing a neighbour would score each other's switch).
- `v3DevPublished` (default 0): the ships not deviating fly their published retreat times in deviation sims. No gain:
  flown-branch death rows at decision time 58 / 71 with it, 51 / 63 without.
- A/B at 12 sims (n65 / n66), ally radius -> coupling (guns, 0 s): branches settled 72.7 / 70.3 % -> 77.0 / 77.2 %;
  ship-branch pairs reaching 7+ ships 6190 / 7519 -> 4169 / 3915; tries for those 0.66 / 0.59 -> 0.78 / 0.73; flown
  branch changed on 0.7 / 0.9 % of ship-snapshots; flown death rows at decision time 50 / 60 -> 51 / 63, after
  verification 26 / 34 -> 26 / 28; dealt, flux and hull errors unchanged; same CPU.
- Why the flown-branch death rows stay: REPLAY_DEATHDEBUG lists each row's sims. Of the clean sims at the published try
  95-97 % die (178-210 sims behind 110-129 rows a model); 74 % of those the judge found no trouble in (`Judge.trouble` doesn't
  count a death, so the dying try validates as safe); 79 % had others off their published tries. The same try with
  the others published (the plan's own sim) has the ship alive. Next steps to weigh: death within the horizon as
  trouble; value the flown branch by a plan-like sim (others at published).
- More sims (cold search, n65 + n66, 20,217 ship-snapshots; `v3plan12s` / `24s` / `48s` vs `96s`). The search uses
  14.2 / 21.9 / 27.2 / 28.2 sims a snapshot: everything settles by ~25 search sims, so 48 ~ 96. Agreement with 96:
  flown branch 98.4 / 99.4 / 99.8 %; target rule 94.8 / 97.6 / 99.8 %; retreat time 92.9 / 97.6 / 99.6 %; unsaveable
  98.3 / 99.8 / 100 %. Regret (the 96 search's net value of its choice less of the lower budget's) mean 97 / 17 / 3,
  p99 1504 / 0 / 0, > 500 on 1.6 / 0.4 / 0.1 %. Branches settled 77 / 93 / 99 / 100 %. Flown death rows at decision
  time 114 / 92 / 84 / 86. CAT +10 s hull |err| 69.9 / 67.5 / 67.3 / 67.2; flux 0.133 / 0.129 / 0.129 / 0.128; dealt
  plan |err| 604 / 597 / 598 / 596. CPU 145 / 219 / 286 / 300 ms a snapshot, single-threaded, after the hot-path work.
  Returns flatten past ~24: 12 -> 24 removes most of the regret, 24 -> 48 the rest.

### A death is trouble; 24 sims a snapshot (the user, 2026-11-19)
- The cluster agent's death-row debug (agents/cluster t1b): in 74 % of the clean search sims behind flown-branch
  death-sized scores the ship died with no "trouble" (`Judge.trouble` counted only an overload, the flux margin or the
  shieldless trade rule), so a retreat try in which it died validated as safe. Now `Judge.trouble` and `ventTrouble`
  also count the ship's death within the horizon (`Judge.deathTime`; hull within 1 of gone, as `ownCost` reads it),
  behind `Tuning.v3DeathTrouble` (default 1). The final unsaveable check (`Search.finalCheck`) re-runs the judge on the
  plan's own sim and now also needs the ship alive there to clear the verdict, so a death seen only in search sims
  (other ships off their published plan: 79 % of those rows) doesn't pin a ship to "can't be saved". Risk: phantom
  deaths (sims that flip between untouched and dead) make ships retreat earlier; watch the retreat share in n67.
- `v3MaxSims` 12 -> 24: the budget study (agents/cluster t2, n65 + n66 vs a 96-sim reference) had flown-branch
  agreement 98.4 / 99.4 / 99.8 % and mean regret 97 / 17 / 3 at 12 / 24 / 48 sims, settle 77 / 93 / 99 %, flattening
  past ~24; the same day the sims got ~3.3x faster (VanillaSim.run had been over the JIT's 8,000-byte limit and ran
  interpreted in the smoke games; agents/speed), so 24 now costs less than 12 did. Unit tests: JudgeTests "death".

### Bleed branches, CAT's shield rule in the sim, CAT's pursuit, the switch margin A/B (the user, 2026-11-20)
- **Branches** (`plan/Search.kt` `Branch`): `HOLD` "h" (CAT's shield rule), `BLEED_SHORT` "b" and `BLEED_LONG` "B"
  (the shield held down `Tuning.bleedShort` 1.5 s / `bleedLong` 3 s from the plan's start, then the rule again: hard
  flux drains while the guns keep firing and the shield comes back sooner than after a vent; vanilla's behaviour module
  bleeds the same way with DO_NOT_USE_SHIELDS), `VENT` "v" (vent at t = 0). The drop branch "d" is gone with
  `plan/DropRule.kt` (docs/vanilla-ai/retired-switches.md). The bleeds are offered to a free ship (not overloaded or
  venting) with a shield and hard flux >= `bleedBranchFlux` (0.05) of max; vent as before (flux >= `ventBranchFlux`).
  Each is valued by net value like the others and must beat hold by the switch margin.
- **Budget**: a round runs as many sims as the most branches a ship has: 4 with a hot shielded ship (hold, b, B, v),
  3 when no ship has the flux to vent, 2 for shieldless ships (hold, v). `maxSims` 24 = 6 rounds of 4 (8 of 3 before),
  every branch of every ship one retreat try a round; then verification (1 + up to `verifySims` 3 + `ruleSims` 2) and
  the vent test, outside the 24. Fewer retreat tries per branch at the same budget than with three branches; the
  rotation carries deviations across snapshots as before.
- **In game** (`FrameAI.shields`, `bleeding`): `Orders.bleed` (ship -> seconds) holds the shield down while
  `now - orders.snapTime` < the bleed; the plan is redone every snapshot, so a ship that stays on a bleed branch keeps
  bleeding. Trace: `vt` "B" while a bleed holds it down.
- **CAT's shield rule, shared** (`plan/CatShield.kt`; FrameAI.shields and the sim's `VanillaSim.catShield`): up when
  fire reaches the ship within the raise time + `shieldMargin` (`window`): seen fire (a beam on it; a missile within its
  top speed x the window + radius + `threatPad`; a shot whose straight path passes within radius + `threatPad`) or
  predicted fire (the planner's forecast, `binsAny` on the orders' 0.25 s bins); a raised shield held `minShieldUp`;
  else down. In the sim: the forecast is `CatShield.Forecast` (an earlier sim of the ship's branch, else hold, else any,
  moved over by its age, binned as the orders bin it; past its end the sim falls back to what it can see), the seen
  fire is a hit queued to land within the window, a beam hit in the last tick, the missile sims' live missiles and the
  snapshot's shots in flight. Before, CAT ships in the sim kept the shield up whenever they could (n60: 87 % up in the
  sim, 45 % real). Unlike the retired `catShieldRule` (2026-11-19) there is no "enemy in gun reach" stand-in: the
  forecast plays that part, as in game.
- **CAT's pursuit** (`Steer.pursuing`): the PURSUING flag vanilla's system AIs read (the phase displacer's and the
  teleporters' chase hops; Y.java:204, C.java:325, oo0O.java:162) is, for a CAT ship, its steering advancing on its
  target with the target beyond its gun reach + both radii. CAT ships use their systems through vanilla's system AI
  (V3ShipAI runs BasicShipAI.advance; the frame AI owns only shield, movement and vent), so the frame AI sets the flag
  by that rule after vanilla each frame (`FrameAI.move`; unset otherwise) and the sim's `catPursuing` reads the same
  (before: a stand-in, the target backing off). Vanilla's own pursuit maneuver (maneuvers/_c71) still sets the flag
  each frame before the system AI runs, so in game the flag is CAT's or vanilla's shadow pursuit's.
- **Switch margin A/B** (`Tuning.switchMarginOnce`, `keepsHold`): 0 (default, today's) charges the margin
  (`switchMinGain` 150, `switchGainShare` 0.15) twice for one switch, at the ship's best-branch pick and in the cluster's
  confirming sim; 1 charges it only in the cluster sim. Arm: `--set "switchMarginOnce=1 switchMinGain=75 switchGainShare=0.08"`.
- Unit tests: CatShieldTests (the shared rule, the sim's forecast against the orders' bins, the sim's shield and bleed
  timing, the bleed branches offered, the pursuit flag, the margin knob); ClusterSearchTests now with rounds of 4.
- **Safety Overrides / no vent rate** (`SimDefense.canVent`): Safety Overrides sets the vent rate mult to 0
  (data/hullmods/SafetyOverrides.java) and the engine then ignores any vent (FluxTracker.ventFlux returns while
  getVentRate() <= 0, obf combat/entities/ship/String.java:158-171; vanilla's vent module doesn't check, its command is
  a no-op). Detected by the captured vent rate, not the hullmod id: no VENT branch, no sim vent and no vent test for
  such a ship, FrameAI never vents it, and the sim's defence state ignores every vent request (CAT and vanilla).
- **Map edges** (`Steer.edgePit`): the frame AI's only edge rule is the steering's corner-cheese pit (the retreat
  field, RETREAT mode), and the sim's CAT steering calls the same `Steer.velocity` on the same map size
  (`engine.mapWidth / 2` in FrameView, `Snapshot.mapHalfW` in the sim) and hull weight: one implementation already.
  Its unit test found the pit flat inside the zone: a ship already in it had no gradient out, and the field's pull away
  from the enemy took it deeper into the corner (in game too). Now the pit deepens inside by `Tuning.edgeSlope` (0.25)
  per `edgeMargin` (0 = the flat floor). Vanilla's own border avoidance (BasicShipAI AVOIDING_BORDER) moves only
  vanilla ships; CAT's thrust is the frame AI's.
- **Advance lead** (`Steer.leadTime`, `Tuning.steerLead` 1 / 0 = before, `steerLeadCap` 2 s, `steerLeadMinClosing`
  50 su/s): advancing, the ring's centre is the target's position + its velocity x t, t = (distance - range) /
  max(own top speed + the target's speed toward the ship, the floor), at most the cap (vanilla's pursuit leads alike:
  maneuvers/super.java, `VanillaSim.leadBearing`). Only off the strafe band: near the ring the strafe goal's own
  look-ahead applies, as before. Facing unchanged (vanilla's). FrameAI.move and the sim's CatSteering.move both call
  `Steer.velocity`, so both change together. With 16 sampled headings the lead changes the flown heading only once the
  goal's bearing moves by about half a sector (11 deg).


### New defaults after the A/B round (the user, 2026-11-20)
- The A/B round of 2026-11-20 (6-seed traced runs; CAT hull lost / enemy lost): control 2.27 / 5.25, 4W 1L 1D; vent
  vetoes off 2.29 / 6.00, 6W; single switch margin 75 / 0.08 1.87 / 5.91, 5W 1D; event margin off 3.77 / 4.61, 4W 2L.
- Defaults now: `ventVetoes` 0 (the frame AI vents on every approval the planner gives), `switchMarginOnce` 1 with
  `switchMinGain` 75 and `switchGainShare` 0.08 (the margin is paid once, in the cluster's confirming sim). Unchanged:
  `marginEvents` 1 and `marginWindow` 1 s (off lost twice), `steerLead` 1.

### CAT facing in the sim: vanilla's (2026-11-20)
- In game the frame AI keeps vanilla's facing; in the sim CAT bodies turned to the steering's facing (at the target).
  Now `CatSteering.move` turns them to the shadow maneuver's facing (`shadowStrafe`, else the steering's as before),
  also during a forward mobility burn. The shadow's facing is vanilla's strafe's (strafeMove): the lead point plus the
  broadside offset (`broadsideOffset`, maneuvers.V), capped at 80 deg and down to 30 deg beyond the hold; while CAT
  pursues (`catPursuing`; otherwise the frame AI's DO_NOT_PURSUE keeps vanilla off its pursuit) a nose-on ship faces
  the pursuit's lead point at the pursuit's projectile speed. Left out: the front shield's cover shift and the crowded
  escape facing (vanilla's slow geometry isn't run for CAT ships). The shadow's heading (for the system AIs) is
  unchanged.
- Goldens (p5-bleed -> p5-facing, the 6 v3.5 baseline traces): +10 s CAT hull abs 59 -> 60, armor 43 -> 43, raw
  709 -> 699, flux 0.122 -> 0.122 (hold). The enemy side's forecast moved the wrong way: enemy deaths sim 411 -> 440
  (real 300), plan dealt sim 744 -> 787 (real 650), fired sim/real 1.180 -> 1.201: CAT ships (broadside ones most)
  bring more guns to bear in the sim now, which shows the existing dealt over-forecast more.

### CAT owns the PURSUING flag in game (2026-11-20)
- Before, `FrameAI.move` set PURSUING by `Steer.pursuing` after vanilla each frame, but vanilla's pursuit maneuver
  (maneuvers/super.java:213, its only setter) set it again each frame before the system AI read it. Now
  (`FrameAI.pursuitFlags`): CAT pursuing sets PURSUING and clears DO_NOT_PURSUE; not pursuing clears PURSUING and sets
  DO_NOT_PURSUE (refreshed each frame, the flags' default 0.5 s). DO_NOT_PURSUE's only reader is BasicShipAI's maneuver
  choice (var70, BasicShipAI.java:1321, RC7).
- The two pursuit picks that don't test var70 directly: :1561 is reached only when `!var176 || var70` is false, so it
  is gated after all (var176: a ship at least the target's size, the target opening, as fast - 50 or faster, beyond range, the nearest
  within the distance + 200, on a 75 % roll).
  :1583 is the pick for a target overloaded or venting with over 5 s left (var28), when the ship isn't backing off
  (var155) and is nose-on (maneuvers.V); it can happen for a CAT ship on any long overload or vent of vanilla's target.
  It doesn't matter: the three PURSUING readers (system/B.java:338, O.java:171, _c71.java:213, RC7) all accept that
  same condition (target overloaded or venting over 5 s) in place of PURSUING, so the flag changes no hop there. No
  flag vanilla checks on that path would do (BACK_OFF also changes the strafe), and no hook runs between the maneuver
  and the system AI, so it is left alone.
- A pursuit maneuver picked while CAT pursued lasts 1-3 s and keeps setting the flag after CAT's pursuit ends (for
  instance CAT turning to retreat far from its target). The frame AI clears the flag after vanilla each frame, so a flag
  found set after vanilla while CAT isn't pursuing is vanilla's maneuver: the first such frame after CAT's pursuit
  ended cancels vanilla's maneuver (`ShipAIPlugin.cancelCurrentManeuver`, a re-pick under DO_NOT_PURSUE), once per end
  of pursuit (a :1583 pick isn't cancelled again). One frame of vanilla's flag leaks to the system AI then.
- The sim already assumed CAT owns the flag (`catPursuing`) and, with the facing change above, that vanilla's pursuit
  is picked only while CAT pursues.

### Steering interpolation (2026-11-20; `Tuning.steerInterp` 1, 0 = before)
- `Steer.best` scored 33 samples (standing still, 16 headings x full / half speed) and flew the best as is: headings
  in 22.5 deg steps. Now the scores are kept (`SteerView.pScores`, no allocation) and a moving best is refined: the
  vertex of the parabola through its heading's and its two neighbours' scores (same speed) gives a heading offset
  within half a step; the parabola through standing still, half and full speed along its heading gives a speed within
  a quarter of the top speed of its own sample. The refined velocity is scored once (`scorePrepared`) and kept only if
  it scores at least as well as the best sample (the score has kinks: collision cones, lines of fire, the edge pit).
  Standing still as the best isn't refined. FrameAI.move and the sim's CatSteering both call `Steer.velocity`, so both
  change.
- Cost: one more candidate score (34 instead of 33) and a cos / sin per call; measured ~800-860 ns per
  `Steer.velocity` call either way (12 ships, an obstacle; within the noise, under +5 %).
- Unit tests (SteerTests): a far goal at 10 deg is flown at 9.97 deg (0 deg off); with `steerInterp` 0 the velocity is
  the best of the 33 samples exactly (with and without an obstacle).

### Flux trade tie-break (the user, 2026-11-20; `Tuning.fluxTieBreak` 1, 0 = before)
- Why: net value (armor + hull dealt less own cost) doesn't value shield pressure, and trouble only vetoes plans near
  our own limits, so two options that both deal no armor or hull and are both safe were a coin flip, or the idle one
  won because advancing costs a little armor.
- Secondary metric, the flux trade (`Judge.fluxTrade`): the shield flux a ship forced onto enemy shields over the
  horizon less its own flux gained (flux at the horizon's end less at the snapshot). The sim credits each hit a shield
  took (`DefenseResolver.applyHit`, the amount after the shooter's damage-to-shields mods) to the hit's source
  (`DefenseOutcome.shieldBy`, summed per shooter into `VanillaSim.Result.shieldFluxDealt`, hostile targets only).
  Hits on armor or hull aren't credited: the net value's dealt already counts them (`st.shieldFluxOf(h)`, the landing
  callback's number, is what the shield would take, whatever it did). Own flux gained counts at least 0: flux shed
  (dissipation, a vent) earns nothing (the user, 2026-11-20: counting it doubled the vents and bleeds that won ties with
  holding, 15 -> 32 and 27 -> 45 vents on base3 seeds 2 / 6). A cluster's trade is its CAT ships' sum.
- The rule (`fluxTie`): when both options are trouble-free and their net values are within `tieBand` (75, or
  `tieBandShare` 0.05 of the incumbent's dealt + cost when larger), the better flux trade wins; a change needs a trade
  better by `tieTradeMin` (50 flux) so the trade's own noise can't flip a tie back and forth. Otherwise net value
  decides as before. Applied wherever the planner compares options:
  - `decideBest` (`tieBest`): of the trouble-free branches tied with the net value's pick (each at its published retreat
    time), the best trade. The branch records now keep a flux trade sum and a count of results in trouble (`record`:
    fields 4, 5; the verification sims' records too).
  - `verify`'s branch switches (`switchesKept`) and target-rule moves (`keepRuleMoves`): the cluster's summed net value
    and trade in the switched sim against the plan's own; trouble-free: no CAT ship of the cluster in trouble in either
    (trouble judged per sim only when the switch is on, `judged`). A tie can keep the plan too (a switch back to hold with
    a tiny net gain and a worse trade stays). Rule moves kept on net value rank ahead of those kept on the trade.
- Statistics (`Search.tieBestShips`, `tieSwitch`, `tieRule`; the replay's `flux tie-break` line): how often the
  tie-break moved a favoured branch, and decided a switch or rule verdict against net value alone.
- Unit tests: FluxTradeTests (the sim's credit, shield up and down; the trade; the band; the tie rule).

### Safe retarget (the user, 2026-11-20; `Tuning.safeRetarget` 1, 0 = before)
- Why: about 6 % of CAT ship-time was a ship sitting still beyond its range, ~55-60 % of it while the plan had it
  retreating (advancing on its target too deadly), its guns idle. No target rule weighed danger, and a rule move
  tested for a retreating ship still retreated in the test sim, so "advance on a safer enemy" was never evaluated.
- The rule `TargetRule.SAFE` ("s"; `TargetScene.safety`): among the enemies the ship gets within weapon reach in
  `safeReachTime` (5 s) of closing at its top speed (`safeReach`), the least `killTime x (1 + safeDanger x danger /
  own dps)`; `danger` sums the dps of the OTHER live enemies that could reach the ship standing at its engagement range
  from that target (on the line from the target to the ship, the target's radius + the ship's reach from its centre;
  full when they reach it there, fading to 0 at `safeReachTime` s of their closing). Not one of `ruleMoves`: only the
  safe test gives it (a ship on it can move off by the usual rule moves).
- The test (`Search.verify`: `safePicks`, `keepSafe`, `safeVerdict`): per cluster one CAT ship the published plan has
  retreating now (published retreat time, after `resumeHeld`, within `retreatBuffer`: what the frame AI acts on), not
  venting, overloaded, on the vent branch or marked unsaveable (the one tested longest ago, then one out of every
  enemy's gun reach, then the lowest flux) flies SAFE and advances, its retreat time `safeAdvance` (3 s, as published:
  the sim's ship turns back `retreatBuffer` before it, as the frame AI would; >= the horizon: no retreat at all), in
  one more sim of the published plan, run with the verification's sims (one sim on top of them a snapshot). Why not
  the whole horizon (the user's first spec): replayed on base3 seed 2, 70 of 73 judged tests failed on the ship's own
  trouble, 51 of them within 0-4 s and mostly the event margin with the ship's flux near 0 (an enemy salvo within
  reach), none kept; the bracket would have had those ships retreat a few seconds later anyway. 3 s is the least
  advance the retreat hold (`retreatResume`) would let a retreating ship resume on. Kept when the ship has no
  trouble there, no ally of its cluster gets trouble the plan's own sim doesn't show, and the cluster's net value is not
  worse than the plan's by more than the tie band (`tieBand`); better by more than the band, kept; inside it the flux
  trade decides (`tieTradeMin`; with `fluxTieBreak` off, any net gain), so idling at a trade of ~0 loses to pressing a
  shield. One change a cluster: a branch switch first, then the safe retarget, then a rule move.
- Kept: the ship's rule becomes SAFE, its t = 0 target the test's (`Orders.target`), its retreat brackets restart with
  the test as their first evidence (safe = the test's retreat time: the next snapshot searches retreat times against
  the new target), its
  last sim of its branch is the test's (the shield forecast, vent gaps). The retreat hold (`retreatResume`,
  `resumeHeld`: a retreating ship stays "now" unless its new time is >= 3 s) would publish "now" again for a ship that
  was retreating, so the ship leaves `retreating`, and the next snapshot doesn't read its captured `catRetreating`
  (`released`: a capture taken before the frame AI saw the new orders would still show the retreat). The published
  retreat time is then the test's (beyond the buffer), so the frame AI advances on the published target (`FrameAI.move`: `retreatAt` beyond the
  buffer, not unsaveable). If the next snapshot's search finds advancing on it deadly after all, the retreat comes back
  on fresh evidence.
- Trace: `v3s` kind "safe" (`vc` on the candidate: kept), not published (as the rule tests); `tg s`. Statistics:
  `Search.safeStats` (candidates, out of reach, tested, verdicts by `SafeVerdict`); the replay's `safe retarget` line.
- Replayed (v3plan12, 1 worker, base3 seeds 2 / 6; both switches off -> on): safe tests 83 / 124 (of 229 / 149
  retreating candidates, 202 / 100 out of every enemy's gun reach), kept 11 / 45 (9 / 41 of them out of reach; 10 / 37
  inside the tie band on the flux trade); rejected on the ship's or a new ally trouble 41 / 30, worse 2 / 6, tied with no
  better trade 13 / 17. With the tie-break off (safe only) kept 2 / 14: inside the band net value alone rarely moves.
  Advancing the whole horizon (`safeAdvance` 20): kept 0 / 3. Plan dealt per CAT ship-snapshot 1030 -> 982 / 1037 ->
  1029 (safe only 1031 / 1040), CAT plan-sim hull lost 10.6 -> 10.7 / 8.3 -> 8.1 (safe only 10.6 / 7.7), armor 9.0 ->
  9.7 / 7.1 -> 7.7. CPU per snapshot 241 -> 251 / 293 -> 300 ms (+2-4 %; the replay's search is fresh each snapshot).
  The flux tie-break alone confirms about twice the vents and bleeds (seed 2 vent 15 -> 32, bleeds 5 -> 15; seed 6 vent
  27 -> 45, bleeds 19 -> 36): shedding flux counts as trade, so a vent tied with hold wins.
- Unit tests: SafeRetargetTests (the pick, danger, reach; the verdict; no rule move to SAFE; a whole search: a ship
  retreating from a gunship advances on a quiet shielded enemy instead, published advancing, and stays so on the next
  snapshot).

### Overkill diversion (the user, 2026-11-20; `Tuning.overkillDivert` 1, 0 = before)
- Why (the user): ships chased or piled onto an enemy their allies were already killing; divert the furthest allies
  with that target that aren't in range yet and have allies in front of them, keep the ones flanking or cutting it off.
- Doomed target (`Search.divertPicks`): in this snapshot's last search sim with every ship on its chosen branch
  (`lastPlanSim`: the plan's branches and rules at the search's retreat tries; read before verification's sims run, so
  they all still run at once), an enemy ship two or more CAT ships fly at (their t = 0 pick) that dies within the
  horizon (`Judge.deathTime`).
- Candidates (`divertCandidates`, pure): its assignees not yet in weapon reach of it (edge distance over
  `weaponReach`) with an ally ahead: a CAT ship assigned to it or already in reach of it, nearer the target, within
  `divertCone` (30 deg) of the line from the target to the candidate. The cone's apex is at the target, not the
  candidate: from the candidate any ally hugging the target falls inside a 30 deg cone whatever side it engages from,
  so a ship closing from the north would count an ally fighting on the east side as "ahead" and be diverted; seen from
  the target, "ahead" means on the candidate's own side. No separate flank-bearing test: a ship with no ally ahead on
  its side keeps its target. Furthest first; per cluster the furthest free one (not venting or overloaded, not
  diverted already) is tested.
- Test: one more sim of the published plan (with the verification's), the candidates flying `TargetRule.SAFE` and
  skipping their doomed enemy (`CatPolicy.avoid`: every rule's pick and the closest fallback skip it; retreat times as
  published). Kept (`keepDivert`) when the doomed enemy still dies in the test sim, no more than `divertSlip` (0.5 s)
  later than in the plan's own sim (when it dies there; "SLIPPED" otherwise), and then by the safe test's rule
  (`safeVerdict`: no trouble for the ship or new trouble for its allies, cluster net value within the tie band or
  better, the flux trade inside the band). One change a cluster: a branch switch, then a safe retarget, then a
  diversion, then a rule move.
- Kept: the ship flies SAFE with the enemy in `Search.avoid` (carried into every later sim of the plan, so the frame
  AI's `Orders.target` is the new pick); the diversion is dropped once that enemy no longer dies in the plan's sim, or
  leaves the field.
- Replayed (v3plan12, base3 seeds 2 / 6, everything else on; diversion only in brackets): doomed enemy-snapshots 51 / 97,
  candidates 71 / 49, tested 25 / 31, kept 5 / 3 (9 / 5), the enemy's death slipped 3 / 13 (6 / 16), tied with no better
  trade 7 / 7, trouble 2 / 1, skipped (cluster changed otherwise) 8 / 6. The kept ones' doomed enemy dies 0.03 / 0.27 s
  sooner (0.18 / 0.43). Plan dealt per CAT ship-snapshot 982 -> 976 / 1029 -> 1030 (off: 1030 -> 1032 / 1037 -> 1039).
  0.2 more sims a snapshot.
- Unit tests: OverkillDivertTests (in range, flankers, the cone and its knob, an in-range ally that flies elsewhere,
  furthest first; the sim skipping the doomed enemy under closest and safe).
