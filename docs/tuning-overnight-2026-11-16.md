# Overnight tuning, 2026-11-16

Unattended runs on the desktop's six persistent tuning servers (x3 speed, fps 180, vsync off), while the user slept.
All numbers are CAT minus vanilla on the same seeds (tools/tune_report.py): own loss (lower is better), enemy loss
(higher is better), exchange = enemy minus own (higher is better). FP-weighted hull shares, 60 FP a side, 240 game s.
Nothing here is committed.

## Before tonight (same evening)

| run | seeds | setting | own | enemy | exchange | notes |
|---|---|---|---|---|---|---|
| retarget | 24 | retargetOutOfRange=1 (now default) | -0.068 | +0.064 | +0.132 | target is the nearest 97% (was 54%) |
| retarget | 24 | retargetOutOfRange=0 | -0.030 | -0.049 | -0.019 | |
| fleetplan | 24 | fleetPlan=0 | -0.058 | +0.062 | +0.120 | same as retarget on |
| fleetplan | 24 | fleetPlan=1, single flips, armor/hull score | -0.048 | -0.013 | +0.035 | 9 ms/batch |
| fleetplan-groups | 24 | fleetPlan=0 | +0.058 | +0.024 | -0.034 | same build as above: run-to-run noise is large |
| fleetplan-groups | 24 | fleetPlan=1, group moves, armor/hull score | +0.040 | -0.059 | -0.099 | plan says hold 49%, 391 moves/round (churn) |

Run-to-run noise: the same setting (fleetPlan=0) gave +0.120 and -0.034 exchange on 24 seeds. Compare settings only
within one run (same vanilla rounds, same build), and use 48 seeds from here on.

## Tonight

### Run 1 (n1-ehp, 48 seeds, 02:34-03:25): the effective-HP score doesn't rescue the plan

| setting | own | enemy | exchange | plan says hold | moves/round |
|---|---|---|---|---|---|
| fleetPlan=0 | -0.036 | -0.003 | **+0.033** | | |
| fleetPlan=1 (groups, effective-HP score) | +0.015 | -0.038 | -0.053 | 44% | 436 |
| fleetPlan=1 fleetPlanScore=0 (groups, armor/hull score) | +0.006 | -0.048 | -0.054 | 46% | 349 |

Both plan variants lose ~0.09 exchange to plan off, and the score makes no difference. The plan says hold almost half
the time and takes a move nearly every 5 batches (churn). No rounds lost; the session got locked by the Parsec
disconnect (LogonUI running) but the running games carried on.

Suspected cause, a model/execution mismatch: in the fleet forecast HOLD brakes and fights from where the ship is
(World.fleet), but the HOLD state flies the STANDOFF option, just outside every enemy's reach, where it fights far
less. The plan picks hold for a fight that never happens. Fix to try (needs a rebuild): under the plan, HOLD holds
in place (the plain HOLD option, the range it had when it started holding).

Parsec disconnect check (03:30): with the session locked, a 7th game launched, loaded and passed the `example` group
(slots=7 for that test, back to 6 after). So restarting the servers for a rebuild works after a disconnect.

Built for run 3 (switches, defaults shown): `fleetPlanHoldInPlace=1` (the fix above) and `fleetPlanLock=2` (a ship
whose plan choice a move just changed stays out of the search for 2 s, against the churn).

### Run 3 (n3-holdinplace-vent, 48 seeds, 03:35-04:38): hold-in-place turns the plan from a loss to a wash; later venting looks good

| setting | own | enemy | exchange | vs plan off, paired (+- se) | plan says hold | moves/round |
|---|---|---|---|---|---|---|
| fleetPlan=0 (defaults) | +0.003 | -0.028 | -0.032 | | | |
| fleetPlan=1 (hold in place, lock 2 s) | -0.016 | +0.009 | +0.025 | +0.056 +- 0.046 | 46% | 199 |
| fleetPlan=1 fleetPlanLock=0 (hold in place) | +0.005 | +0.021 | +0.016 | +0.048 +- 0.048 | 42% | 443 |
| minVentLevel=0.4 (plan off) | -0.046 | +0.004 | **+0.050** | **+0.082 +- 0.038** | | |

Paired = CAT setting minus CAT plan-off on the same seed, which takes the vanilla noise out (se ~0.04 on 48 seeds,
against ~0.05 for CAT minus vanilla). For comparison, run 1's plan (stand-off HOLD) was -0.086 +- 0.042 against plan
off. So hold-in-place is worth about +0.14 to the plan (two runs, different builds, so roughly), and the plan is now
level with plan off, not better. The lock halves the moves (churn) without changing the result.

minVentLevel=0.4 (don't vent below 40% flux, was 20%) is the best so far, about 2 se. Fits the trace finding that CAT
vents 10% of contact time against vanilla's 2.4%. Run 4 checks it on fresh seeds (49-96) with a sweep.

### Run 4 (n4-ventlevel, fresh seeds 49-96, 04:39-05:58): later venting holds up, weaker

| setting | own | enemy | exchange | vs minVentLevel=0.2, paired (+- se) |
|---|---|---|---|---|
| minVentLevel=0.2 (default) | -0.022 | -0.037 | -0.015 | |
| minVentLevel=0.3 | -0.023 | -0.030 | -0.006 | +0.008 +- 0.053 |
| minVentLevel=0.4 | -0.023 | -0.000 | **+0.023** | +0.038 +- 0.063 |
| minVentLevel=0.55 | -0.006 | +0.002 | +0.008 | +0.022 +- 0.041 |
| minVentLevel=0.4 fleetPlan=1 | -0.000 | -0.016 | -0.015 | -0.001 +- 0.056 |

minVentLevel=0.4 is the best again, though by less. Pooling runs 3 and 4 (96 seeds, inverse-variance) gives about
+0.07 +- 0.03 exchange against 0.2. The plan adds nothing on top of it.

Built for run 5 (needs the rebuild, 06:00): `ventLevelInContact` (default 0, off). With an enemy ship within the
longest non-missile weapon's reach (to its edge), the ship doesn't vent below this flux level. Out of contact
minVentLevel alone applies, since venting there costs no firing time. 396 unit tests pass.

Run 5 (06:05, seeds 1-96, ~130 min): minVentLevel 0.2 / 0.4, ventLevelInContact 0.5 / 0.7.

### Run 5 (n5-ventcontact, seeds 1-96, 06:03-08:11): the vent result doesn't replicate

| setting | own | enemy | exchange | vs minVentLevel=0.2, paired (+- se) | seeds 1-48 | seeds 49-96 |
|---|---|---|---|---|---|---|
| minVentLevel=0.2 (default) | +0.004 | +0.013 | +0.008 | | | |
| minVentLevel=0.4 | +0.033 | -0.023 | -0.057 | -0.065 +- 0.033 | -0.132 +- 0.047 | +0.002 +- 0.043 |
| ventLevelInContact=0.5 | +0.018 | -0.009 | -0.027 | -0.035 +- 0.029 | -0.061 +- 0.043 | -0.010 +- 0.039 |
| ventLevelInContact=0.7 | +0.005 | +0.032 | +0.028 | +0.019 +- 0.032 | -0.038 +- 0.047 | +0.077 +- 0.043 |

minVentLevel=0.4 on seeds 1-48: +0.082 +- 0.038 in run 3, -0.132 +- 0.047 here. That's 3.5 of the quoted standard
errors apart, on the same seeds and settings. The only change is the build, which added ventLevelInContact; at 0 it
does nothing. Pooling runs 3-5 puts minVentLevel=0.4 at about +0.00 +- 0.02. **So the paired standard errors are too
small.** Either rounds drift with something other than the seed (server state, build, time in the run), or tonight's
many comparisons found a 3-sigma fluke. Nothing tonight beats the defaults reliably, except retargetOutOfRange, which
is a big, structural change (nearest target 97% against 54%).

Run 6 (08:12, seeds 97-144, CAT only): an A/A noise check. ventLevelInContact=0 against 0.01, which behave the same
(the 0.2 minVentLevel floor is higher), plus ventLevelInContact=0.7 again. If the A/A pair differs by more than its
quoted se, the noise is in the rounds themselves.

### Run 6 (stopped early) and the fix: a fresh combat engine every round

Run 6's A/A pair (two settings that behave the same), 12 seeds before it was stopped: -0.060 +- 0.090, per-seed sd
0.31. That's the round-to-round noise of a single fight (accuracy, micro positioning), the same size as every other
paired comparison tonight, and expected.

The user's diagnosis (08:20): the servers played every round in one combat engine for hours, and the engine isn't
built for that. CAT's predictor and caches, listeners, the fleet managers' lists and the engine clock's float precision
all carried over from round to round, and the drift between runs is a likely result. Fix (native-smoke check-mod):
after cat.tune.roundsPerBattle rounds (default 1), TuneBattleDriver ends the battle, and TuneBattle's campaign script
starts a fresh one with fresh fleets. The restart takes ~0.8 s, so it costs nothing to do it every round. The
warm-up round runs once per game (the JVM stays warm).

Also new, user's idea: `minVentSeconds` (default 0, off) forbids any vent shorter than that (flux / vent rate). A vent
under the engine's 2 s minVentTimeForWeaponReload gets no reload, so it only costs firing time. A duration fits that
better than a flux level. 398 unit tests pass.

Run 7 (08:31, seeds 1-48, fresh engines): ventLevelInContact=0 against 0.01 (the A/A pair, both plain defaults),
minVentSeconds=2, minVentSeconds=3.

### Run 7 (n7-fresh-aa-ventsecs, seeds 1-48, fresh engine every round, 08:31-09:34)

| setting | own | enemy | exchange | vs defaults, paired (+- se) |
|---|---|---|---|---|
| defaults (ventLevelInContact=0) | -0.035 | -0.022 | +0.013 | |
| ventLevelInContact=0.01 (behaves the same: the A/A pair) | -0.032 | -0.044 | -0.012 | -0.025 +- 0.045 |
| minVentSeconds=2 | -0.011 | -0.024 | -0.013 | -0.026 +- 0.050 |
| minVentSeconds=3 | +0.010 | -0.025 | -0.036 | -0.048 +- 0.053 |

The A/A pair is level within its se (per-seed sd 0.31, the single-fight noise), as it should be. A minimum vent
length doesn't help, at 2 s or 3 s. With 48 seeds the se is ~0.05, so only effects of about 0.1 show; smaller ones
need 96+ seeds.

## The commit plan (fleetPlan=2), built 08:40-09:00

The user's design, replacing the advance/hold plan search:

- **Everyone advances by default.** Every CAT ship that isn't falling back to vent closes to its best weapon range.
- **Each ship gets a timeline in the fleet forecast (sim/Commit.kt `Schedule`):** advance until its retreat time
  t_r, back off, vent at t_v (shield down, guns silent, flux draining at its vent rate, shield back up after), then
  advance again. A ship that never gets into trouble advances for the whole horizon.
- **Trouble** means an overload, or hull lost over `commitHullLoss` (2% of hull), before its vent. A vent is unsafe
  when hull is lost while it's down (vent plus shield raise; `commitVentHull`, 0 = any hull at all).
- **Joint bisection over the whole fleet (`CommitPlanner`).** One fleet forecast per round, with every ship's
  brackets updated together, since one ship turning back moves the enemy's fire onto another:
  - t_r is bracketed between the latest time known safe and the earliest known to end in trouble. Overloading at 5 s
    while advancing means trying 2.5 s; safe there means trying 3.75 s.
  - The vent's offset after t_r is bracketed between the latest unsafe and the earliest safe point, so a ship vents
    as close to danger as it safely can.
  - A safe time that a neighbour's move breaks starts over below it.
  - At most `commitRounds` (6) rounds, stopping early once every bracket is within `commitResolution` (0.25 s), plus
    one forecast of the settled plan.
- **Warm start:** each ship's settled times carry over to the next batch, shifted by the time that passed.
- **Margin:** a ship retreats (or vents) this frame once its planned time is within `commitMargin` (2) x the
  batch's latency (snapshot to landing) of now.
- **Sticky fall-back:** once a ship turns back, it stays out of the advance (t_r = 0, only its vent searched) until
  it has vented. It also rejoins if its flux drains below 5% or after `commitFallbackTimeout` (20 s).
- **Execution:**
  - MoveRule: ADVANCE or BACK_OFF straight from the order, with no switching delay.
  - VentController: vents at the planned time and never while advancing. While retreating, the old vent rule may
    still vent earlier where it's safe on the worst case.
  - The old safety, trade and flux tests and the hold choice are bypassed for planned ships. The ADVANCE~ "then
    escape" branches and the per-ship escape forecasts aren't run.
- **Reading the tune report for fleetPlan=2:** "told to hold" is the share of ship-batches told to fall back, and
  "moves per round" is the fleet forecasts the search ran per game round.

430 unit tests pass (scheduled vent, trouble test, both bisections, warm guesses, orders).

Smoke (09:39, six commit rounds): no exceptions. About 2-4 fleet forecasts per batch, batch time 10-17 ms (was 9).
Ships were told to fall back 4-25% of ship-batches.

Run 9 (09:42, seeds 1-96, ~105 min): fleetPlan=0 against fleetPlan=2 and fleetPlan=2 commitHullLoss=0.05.

### Run 9 (n9-commit, stopped at seed 30 of 96 for the doom-check build, 09:42-10:12)

| setting | own | enemy | exchange | vs defaults, paired (+- se) | wins |
|---|---|---|---|---|---|
| defaults (fleetPlan=0) | -0.010 | +0.022 | +0.032 | | 9/30 |
| fleetPlan=2 | +0.097 | +0.102 | +0.005 | -0.028 +- 0.057 | 10/30 |
| fleetPlan=2 commitHullLoss=0.05 | +0.079 | +0.150 | +0.071 | +0.039 +- 0.055 | 14/29 |

The commit plan makes fights much bloodier on both sides: about +0.08 to +0.10 own loss and +0.10 to +0.15 enemy
loss. The exchange is level within the se, and it wins more often (14 of 29 with the 5% hull trigger). The plan's "no
real HP loss" doesn't hold: ships take hull damage it didn't forecast. The user's diagnosis: there was no check that
retreating now even works. The bisection assumed retreat-now was safe.

**Doom check (commitDoomCheck=1, user's design, 10:10).** Per batch:
1. One fleet forecast with everyone advancing (the ships already falling back retreating, the venting ones venting).
2. A solo run, in parallel, for each ship in trouble there: it alone retreats now, the rest as in step 1, the
   enemies closing on and holding range with their nearest. Still in trouble means doomed: it retreats now, no
   bisection.
3. The bisection for the rest.

The first round is always the full advance now, so only vent offsets carry over between batches. A new TUNE field,
`doomed=`, gives the share of planned ship-batches found doomed. 430 unit tests pass.

Servers raised to 8 (user, 10:15: 3 GB each fits). Run 10 (10:20, seeds 1-96, 8 servers): fleetPlan=0 against
fleetPlan=2 commitDoomCheck=0 and fleetPlan=2 (doom check on).

### Harness changes, 10:15-10:35 (user's calls)

- **8 servers.** With no gap between battle starts, all 8 began a battle in the same second, and those rounds ran
  at 3.5-4.6 decisions per game second. With the 15 s battle gap kept (`--gap 15`, the default) and the rounds
  overlapping the restart cleared, 8 servers run at 8.2-8.9, the same as 6. Battle starts stay staggered.
- **Faster game startup** (the 5 s delays the user saw):
  - The runner polled the shared staging lock and the base-save lock every 5 s; now every 1 s (local edit to the
    installed smoke skill, `run-live-checks.sh`).
  - Every slot compiled the mod with kotlinc in turn (~20 s each). `stage_mod` (native-smoke/live/project.sh) now
    keeps the built jar in `work_root/OWNER/cat-jar-cache`, keyed by every source file's path, size and time plus
    the dependency arguments, and the other slots copy it. Slot 8 staged 3 s after slot 7.
- **The dispatcher picks up servers that start after a run began** (rescan every 30 s) and only sends rounds to live
  servers.
- **For the next launch, not active yet:** `-Dcat.threads=N` caps CAT's predictor worker threads (default: CPU
  threads - 2 = 14). The tuning groups default to 2 (`CAT_THREADS` overrides). At x3 a batch has ~33 ms of real time
  to land, so check the decision rate stays near 9 after the next restart.

Run 10 (n10-commit-doom-8, 10:24, seeds 1-96, 8 servers): fleetPlan=0 against fleetPlan=2 commitDoomCheck=0 and
fleetPlan=2.

### Run 10 (n10-commit-doom-8, 8 servers, stopped at seed 54 of 96 for the next build, 10:24-11:20)

| setting | own | enemy | exchange | vs defaults, paired (+- se) | won / lost / time cap |
|---|---|---|---|---|---|
| defaults (fleetPlan=0) | +0.019 | -0.068 | -0.087 | | 7 / 2 / 45 |
| fleetPlan=2 commitDoomCheck=0 | +0.159 | +0.045 | -0.115 | -0.032 +- 0.060 | 16 / 1 / 37 |
| fleetPlan=2 (doom check) | +0.074 | +0.054 | -0.021 | +0.065 +- 0.045 | 17 / 1 / 36 |

Doom check on against off, paired: own loss **-0.085 +- 0.027**, enemy +0.012 +- 0.029, exchange **+0.097 +- 0.048**.
The doom check is what makes the commit plan work: ships no longer advance into spots they can't get out of. 4.6% of
ship-batches were doomed. Against no plan the commit plan is ahead but not settled (+0.065 +- 0.045). Decision rate
8.7 on 8 servers in all three. Wins mislead (fights ended by trading); the exchange is the measure.

**Built for run 11 (11:00-11:20, the user's design calls):**
- **Vent fix:** under the commit plan, advancing ships never vented (my wiring). Now they fall through to the vent
  rule (`commitVentAdvance=1`), and `minVentSeconds` defaults to 2: vent whenever safe and the vent lasts >= 2 s.
- **Retreat field (`fieldRetreat=1`, sim/Field.kt `RetreatField`):** a retreating ship climbs a field, trying 16
  directions 1 s ahead each step.
  - Pits: each enemy's gun reach (plus radii and 200), deeper toward it.
  - Hills: being behind an ally against an enemy, i.e. some ally is closer to that enemy than the point, so it shoots
    the ally first. Allied guns don't count.
  - Weighted by hull size (1-4), with a faint pull away to break ties.
  - The same function moves the fleet forecast's retreat and the ship in the game (flown directly, also on the way
    back while venting), so the plan forecasts the retreat that's flown.
- **Trade rule (`commitTrade=1`):** shields are free (only an overload is trouble), hull is never traded
  (`commitHullLoss` 0.02 -> 0.005), and armor trades for armor: trouble once a ship has lost more armor (largest
  regional drop) than it has stripped from the enemy (credited share), plus `commitArmorSlack` (0.1) of its rating.
- 437 unit tests pass (field: away from reach, cover worth more, two-enemy case; trade rule).

### Run 11 at 40 seeds (n11-field-trade, 8 servers, 2 CAT threads, 11 s battle gap)

| setting | own | enemy | exchange | vs A, paired | vs the row above | won / lost / cap |
|---|---|---|---|---|---|---|
| A no plan (old defaults) | +0.002 | -0.007 | -0.009 | | | 6 / 0 / 34 |
| B commit, as in run 10 | +0.072 | +0.107 | +0.035 | +0.044 +- 0.043 | | 17 / 1 / 22 |
| C + vent fix | +0.082 | +0.086 | +0.004 | +0.013 +- 0.063 | -0.031 +- 0.060 | 11 / 1 / 28 |
| D + field retreat | +0.072 | +0.098 | +0.026 | +0.035 +- 0.054 | +0.022 +- 0.060 | 15 / 1 / 24 |
| E + trade rule | +0.083 | +0.082 | -0.001 | +0.008 +- 0.053 | -0.027 +- 0.057 | 11 / 0 / 29 |

None of the three changes shows a gain yet. The trade rule barely changes behaviour: falling back 16% (13-16%
without), doomed 3.5% (2.8-3.9%). Every commit variant still takes ~+0.08 own loss over vanilla. So the plan rarely
forecasts the hull loss the ships really take: the forecast misses damage, or the ships don't fly the plan.
Decision rate on 2 threads 7.8-8.3 (batches 20-26 ms of the ~33 ms budget at x3); tuning default raised to 4
threads for the next launch.

### The flight recorder (built 12:00-12:25; next launch)

Rounds can't be replayed, so the record has to be running when something happens (runtime/FlightRecorder.kt,
`-Dcat.flight=true`, on by default in test games via project.sh; `CAT_FLIGHT=false` turns it off).
- **Kept in memory, the last 15 s:**
  - every landed fleet forecast: schedules, plus each ship's forecast hull, armor and flux every 0.25 s and its
    overload time (from the lean sims, no detail mode);
  - every ship's state every 0.1 s: position, velocity, hull, armor share, flux, hard flux, venting, overloaded, CAT
    state;
  - CAT's move and vent decision lines when they change;
  - every hit's result: shield, armor and hull damage, and from whom.
- **The audit, always:** every 1 s per CAT ship, the forecast hull loss and overload over the next 3 s against what
  happened; and every ship backing off or venting, whether it got further from its nearest enemy over 1 s. Summed
  per round on the TUNE line (`audit=windows:forecast:actual:unforecast ov=forecast/actual/unforecast
  ret=closing/checks dumps=n`). tune_report prints it per setting.
- **Triggers write the buffer** to saves/common/cat_flight/<job id>_NN_<kind>. The dispatcher moves them to the run
  folder's flights/. Kinds:
  - `hull_unforecast`: more than 2% of max hull beyond the forecast in a window;
  - `overload_unforecast`;
  - `death`;
  - `retreat_closing`: a back-off that ended over 50 closer to the nearest enemy.

  At most one per ship and kind every 10 s, and 15 per round.

### Run 12 (patrol mix, flight recorder on; stopped for the line mix)

The recorder's first look:

- The forecast hull was far below the actual.
- There were 9-11 unforecast overloads per round.
- 55% of the unforecast hull came from shooters with no ship id: **fighters and drones, which the fleet forecast
  doesn't model.**
- 15 of 55 ships sat at zero flux (unshielded, or shields down).
- Ships flipped ADVANCE / BACK_OFF within 0.1-0.2 s in the dumps.

The patrol fleets (FleetFactoryV3 PATROL_LARGE at 60 FP) were mostly frigates, destroyers and civilian or support
hulls, with no capitals and no officers: not representative.

### Harness changes, 13:00-13:40 (user's calls)

- **Line mix** (`cat.tune.mix=line`, the default):
  - each side has 1 capital (a third cruiser when the faction has none), 2 cruisers, then destroyers and frigates in
    turn up to ~160 DP (`cat.tune.dp`);
  - no civilian hulls; drawn from TASK_FORCE fleets at 300 FP.
- **Mirror matches** (`cat.tune.mirror`, default on with the line mix): the enemy is the same fleet, built from the
  same random.
- **Spawn:** ±5000, 10000 apart (`cat.tune.spawn`). Frigates arrive first, then destroyers, so there is room to pull
  away. That is close to vanilla's 6000 standoff for no-objective battles plus the deployment depth, and below the
  13500 standoff of battles with objectives. Ships are spaced 800 apart.
- **Run 13 (stopped):** at x3 with these fleets, CAT's decision rate collapsed to 2.8-7.3 batches per game second.
- **Dynamic speed** (`cat.tune.dynamic`, default on):
  - CAT rounds run at most at x3;
  - over each game second, under 9 batches per game second → speed ×0.85, above 9.5 → ×1.08, floor 0.5;
  - the speed carries across rounds; `realx=` on the TUNE line.
- **CPU gate:** the dispatcher starts a round only while machine CPU over the last second is under 85% (`--cpu`), on
  top of the 5 s `--gap`.

### Run 14 (n14-line-dyn, 6 servers, 282 of 384 rounds: 70-71 seeds per setting, 12:56-17:07)

| setting | own | enemy | exchange vs vanilla | won / lost / cap |
|---|---|---|---|---|
| vanilla (both sides) | | | | 15 / 0 / 56 |
| A no plan | -0.019 | +0.049 | +0.067 | 6 / 0 / 65 |
| B commit, as in run 10 | +0.045 | +0.222 | **+0.177** (sd 0.29) | 21 / 0 / 49 |
| C commit, all of today's changes (shipped defaults) | +0.039 | +0.167 | +0.128 | 13 / 0 / 57 |

Paired comparisons:

- A − B: exchange −0.119 ± 0.037 (own −0.059 ± 0.019, enemy −0.178 ± 0.025);
- C − B: exchange −0.049 ± 0.039 (own −0.005 ± 0.021, enemy −0.054 ± 0.024).

On real fleets the commit plan is a clear gain: +0.12 exchange over no plan, about 3 SE. Today's changes together
(trade rule, 0.005 hull limit, venting while advancing, field retreat, 2 s minimum vent) cost about 0.05 of enemy
damage, with no survival gain.

Speed and the forecast audit:

- CAT ran at 9.5-9.6 batches per game second, 41-59 ms per batch, at a real speed of ~0.85 (min 0.52); CPU was at
  ~94%.
- The forecast now overestimates: hull per window forecast 0.007-0.009, actual 0.002-0.004.
- Still, 0.0016-0.0026 of hull per window was never forecast, and ~300 of ~420 overloads were unforecast.

**Two harness faults surfaced:**

1. **Every game crashed at ~4 h.** Starsector allows 524288000 characters of file writes per session; the dumps
   (~1 MB each, 698-704 per setting, 2.9 GB in all) used it up. The driver's next result write then threw a
   RuntimeException that writeCommon didn't catch. Fixes:
   - the recorder stops dumping past 300 M characters per session;
   - at most 5 dumps per round;
   - ship states every 0.2 s outside the last 3 s before the trigger;
   - writeCommon catches RuntimeException.
2. **The mirrors weren't even.** In vanilla-vs-vanilla rounds the player side won 15-0, with own hull 0.21 against
   0.52. Only the player side's ships went through clone + `FleetMember.setVariant` (stat recompute). Both sides now
   do, and run 15's vanilla rounds check it.

   CAT − vanilla comparisons stay fair, since CAT is always on the player side, cloned in both modes. Absolute
   numbers from run 14 carry the bias.

### Run 15 (n15-sym, 6 servers, seeds 1-48, launched 17:15)

Settings: vanilla; B (run-10 commit config); B + field retreat; C (shipped defaults, fleetPlan=2). Purpose:

- check that the mirror is now even;
- confirm B > C;
- see whether the field retreat helps on its own.

Stopped at 100 of 192 rounds (25-26 seeds per setting), 18:47.

**The mirror was still uneven:** in vanilla-vs-vanilla rounds the player side lost 0.20 of its hull against the
enemy's 0.57, with 3 wins and 0 losses. The cause was not the clone path. **The harness's base save was started on
Easy**, so the player's side took `easyPlayerDamageTakenMult` = 0.75 of the damage. Every tuning result so far had
CAT playing with 25% less damage taken; that rewards aggression. CAT-vs-vanilla deltas still compare like with like,
since both modes run on the player side.

Fix: TuneBattle.battle() sets the sector's difficulty to normal and both easy multipliers to 1 before every battle.

Interim results (on Easy, n = 25, deltas against B):

| setting | exchange vs vanilla | won / lost / cap |
|---|---|---|
| B commit, as in run 10 | +0.096 | 2 / 0 / 23 |
| B + field retreat | +0.220 | 6 / 0 / 19 |
| C (shipped defaults) | +0.076 | 3 / 0 / 22 |

Paired against B:

- B + field: exchange +0.124 ± 0.065 (own −0.046 ± 0.034, enemy +0.079 ± 0.041). The field retreat alone looks
  good: it loses less hull and deals more damage.
- C: −0.020 ± 0.055. On top of the field retreat, the rest of today's changes cost about 0.10 of enemy damage.

Lighter dumps: 125 per setting, 383 MB for 100 rounds.

### Run 16 (n16-normal, 6 servers, seeds 1-48, Normal difficulty, launched 18:50)

Same four settings as run 15.

### Flight-recorder analysis of run 15 (scratchpad flights.py, fighters.py, demhits.py, ventwin.py, ventstarts.py)

Sample: 81 trigger dumps (67 `hull_unforecast`, 12 `overload_unforecast`, 2 `death`), and every hit and state in their 15 s
buffers.

- **Unforecast hull is mostly DEM missiles, not fighters.** Damage tagged to "fighters" in run 12 and here is almost all
  `dem_drone`: the ship the game spawns for each DEM missile (Gazer, Dragonfire, Resonator), firing its beam. In the
  buffers, CAT's side takes 44% of its armor+hull from DEMs; the mirrored enemy takes 27%. Real fighters are small
  (talons, thunders).
  - The sim does model DEMs (Missiles.kt runs DEMScript's states), so the forecast is either getting them wrong or
    never seeing them.
  - Of the DEM armor+hull damage CAT ships took, 35% landed while they were overloaded and 30% while they were venting.
- **CAT vents too often, and at near-zero flux.** In the buffers, CAT's side started 424 vents against vanilla's 170:
  - 101 of CAT's vents started under 5% flux; vanilla never vents that low;
  - 133 started at 5-20% flux, against vanilla's 85.

  CAT ships took 30-37% of their armor+hull damage while venting. The commit plan's VENT order bypasses the vent
  rule's floors (VentController only needs flux over 2%), so even the shipped defaults (minVentSeconds 2) start vents
  under 5% flux. In the plan, a vent at near-zero flux lasts ~0 s, so the sim judges it safe. In the game the shields
  are down for the vent plus the shield raise.
- **Ships doomed at zero flux.** Several dumps at first contact (~30 s) show the plan with `r=0, vent=0, ve=0`: retreat
  and a zero-length vent, now, at 0-4% flux.
- **Overall the forecast overestimates.** Per 3 s window, hull loss was forecast at 0.0064-0.0092 and actually
  0.0030-0.0035. Still, 0.0025 per window was never forecast: the forecast puts loss in the wrong places.
- **Audit caveat:** windows open every 1 s and last 3 s, so each overload is counted in up to 3 windows, both forecast
  and actual. The ratios hold; the totals don't.

### Fixes from the analysis (19:00-19:20; 444 unit tests pass)

- **Vent safety counts armor** (the user: a safe vent takes no armor damage either). `CommitPlanner.judge`: a vent is
  unsafe if, from its start to its end plus the shield unfold, the ship loses more hull than `commitVentHull`, or now
  more armor than `max(1, armor rating × commitVentArmor)` (new, default 0).
- **No plan vent shorter than `commitMinVentSeconds`** (new, default 2; the user's ">2 s vent"). The schedule leaves out a
  vent whose flux at the vent time is under 2 s of venting. VentController drops a stale VENT order once the ship's
  `timeToVent` is below the same floor.
- **DEMs, traced through vanilla and the sim:**
  - DEMScript triggers within `triggerDistance` and holds between `preferredMin` and `preferredMax` (chasing a ship that
    backs off), then paints for `targetingTime` and fires its payload from a `dem_drone` for `firingTime`.
  - Our MissileSim follows the same states.
  - Capture reads each DEM's rolled values, state and target from DEMScript.
  - Launchers are guided (DO_NOT_AIM), so the forecast fires them, ammo included.
  - **The gap:** FleetSim left out every missile in flight at the snapshot ("they land within a second or two"). For a
    DEM that's wrong: a Gazer paints for 1 s, then beams for 10.5 s from 700-750 away; a Dragonfire paints for 3 s,
    then delivers 8000.
  - So a ship already being painted looked safe to vent, in the fleet forecast, the doom check and the bisection alike.
  - Now FleetSim runs each ship's incoming missiles in flight (by their target; no target: left out, so none is counted
    twice) through MissileSim with its launches. `fleetInFlight` (default 1) for A/B.
  - Left as is: shots in flight (short, no single target); a firing drone's continuous beam is captured as 0.5 s of
    shots in the per-ship sims, besides its missile's FIRE state (a small overlap).

### Run 17 (n17-ventdem, 6 servers, seeds 1-48, Normal difficulty, launched 19:20)

Run 16 stopped at 15 rounds for these fixes. Its 4 vanilla rounds: enemy − own hull 0.11 ± 0.07 (it was 0.36 on Easy).

All three settings are the run-10 commit config (B):

- B with the three fixes off (`commitMinVentSeconds=0 commitVentArmor=1e6 fleetInFlight=0`);
- B with the fixes;
- B with the fixes plus field retreat.

Plus vanilla rounds, which carry on the mirror check.
- **PD while venting** (the user asked whether the fleet forecast computes PD against the missiles): it does. Each
  ship's own PD shoots its incoming missiles in MissileSim, and a non-bomb-pumped DEM killed while firing loses the
  rest of its payload. But PdFire knew nothing of venting: the per-ship sims pass no PD for a venting ship, while
  FleetSim always passed it. So in the forecast, PD kept shooting DEMs through the very vents being judged.
  - Now PdFire takes a silent window: while venting at the snapshot (the rest of that vent), or the scheduled vent
    (`ventAt..ventEnd`).
  - Gated with `fleetInFlight` for the A/B.
  - Not modelled: allies' PD covering a ship; PD during forecast overloads.
  - 446 unit tests pass.

Run 17 was relaunched with this at 19:35.

### Harness and model changes from watching game 1 (19:40-20:10; 455 unit tests pass)

- **Tactical view on game 1** (`cat.tune.warroom`, default on for group `tuneserver`): `CombatState.showWarroom()`
  once per battle, through `runtime/HarnessHooks` (mod scripts can't use java.lang.reflect). The driver unpauses
  every frame anyway.
- **Vanilla deployment** (`cat.tune.vanillaDeploy`, default on with the line mix; the user: the left-to-right row isn't
  how vanilla deploys). Each round's ships go into their side's reserves, then `CombatFleetManager.deployAll(offset)`
  places them with vanilla's formation and initial burn. The offset is as in vanilla's CombatState with no deployment
  dialog (bytecode, a translation): `(map height - standoff) / 2`. Logged per round: map 18000 x 18000, standoff 6000,
  deploy line 6000 in from each edge, so the fleets start 6000 apart. Runs before this used the row at ±5000.
- **Only allies holding the line give cover** (the user: retreating ships shouldn't retreat behind other retreating
  ships). `RetreatField.Ships.cover`:
  - in the fleet sim, a ship whose plan this step is BACK_OFF doesn't cover;
  - in game, a ship doesn't cover if it is backing off (CAT's BACK_OFF or VENTING state, or vanilla's BACKING_OFF
    flag), venting, overloaded or retreating.
- **Retreat buffer** (`retreatBufferSeconds`, default 5; the user: retreating further isn't always safer, since fighters
  and missiles chase you and the ship ends up far behind the line for nothing). The field holds the ship once, holding
  there for 5 s, no enemy ship could bring its guns to bear: its gun reach plus both radii plus `RetreatField.closing`.
  That is top speed for the whole time, plus its mobility system if on or ready within the window (speed increase
  over its active time, plus burst), from the same capture as the movement model. Applies in game and in the fleet
  sim. Not counted: enemies' damage-system range (EMP emitter etc.).
- **Systems in the fleet forecast** (`fleetSystems`, default 1):
  - weapon-boost systems fire whenever ready and a boosted weapon could fire (Volley auto-use; it was snapshot-only);
  - damage systems each fire on the ship the shooter closes on, one use per cycle, not during its scheduled vent
    (`FireControl.systemHit`, shared with `fireSystem`);
  - ships backing off fire a speed or burst system while inside their nearest enemy's reach.

  Not done: defensive systems fired later in the forecast (damper, fortress shield). Only one already on at the
  snapshot counts.

### Run 18 (n18-sys-buffer, 6 servers, seeds 1-48, Normal, vanilla deploy, launched 20:10)

Run 17 and 17b were stopped early, as the harness changed under them. All three settings are the run-10 commit
config:

| arm | settings |
|---|---|
| old | field retreat off, every fix off (`commitMinVentSeconds=0 commitVentArmor=1e6 fleetInFlight=0 fleetSystems=0 retreatBufferSeconds=0`) |
| fixed | field retreat on, no buffer |
| fixed + buffer | field retreat on, 5 s buffer (defaults) |

Plus vanilla rounds, which carry on the mirror check.

### New model, detailed traces (21:00-22:00; the user's approach: no regression arms, few rounds, detailed traces)

Model changes, all on by default:
- Vents are safe-only (`ventSafeOnly`), with a 1 s buffer (`ventBuffer`). Every vent passes the single-ship check:
  advancing, retreating or a plan VENT order (a VENT order only marks the vent due). Plan vents aren't pulled early
  by the margin (`commitVentDirect=0`).
- Under the commit plan each ship predicts one branch: BACK_OFF with its vent, and none while venting. The approach
  range comes from the plan. Shields: CAT only flickers during BACK_OFF (no prediction otherwise: KEEP).
- Collision avoidance in the retreat field.
- The trace records the fleet forecast (`plan`, every 0.5 s: schedules, forecast hull/armor/flux, positions every
  0.25 s, and `why` per ship), with `trace_report.py`'s fleet section and `tools/retreat_episodes.py`.
- Mirrors draw from all 7 factions. Seeds 1, 2, 4, 5, 6, 8, 12 give Hegemony, Persean League, pirates, Independents,
  Diktat, Tri-Tachyon and Luddic Church.

**Run 20 bug (the user saw whole-fleet retreats):** seed 2 had 29 episodes of over 70% of CAT ships backing off at
once, and CAT was wiped out. Each episode followed a plan gap; 7% of the gaps between plans were 2 to 15 s.

- Cause: under the pruning, a venting or targetless ship sends an empty request. `predictOptions` then threw
  (`branches.first()` on none), cancelling the whole batch, the commit plan with it.
- With no fresh plan (`FLEET_MAX_AGE` 1 s) every ship lost its order. With only a BACK_OFF branch, the move rule
  could only back off.

Fixes:
- empty requests get empty results;
- one ship's failure no longer cancels the batch;
- a late plan is flown for up to half the horizon (5 s).

Run 20's CAT rounds are void. Run 21 reruns them; vanilla seeds 8 and 12 follow.

### Run 21 (n21-model-factions, CAT only, 7 factions, traced) and vanilla targeting

| seed | faction | CAT (result, time, own / enemy hull lost) | vanilla (runs 20/21) |
|---|---|---|---|
| 1 | Hegemony | won 496 s, 0.23 / 1.00 | cap, 0.59 / 0.84 |
| 2 | Persean League | won 467 s, 0.36 / 1.00 | cap, 0.54 / 0.69 |
| 4 | pirates | lost 514 s, 1.00 / 0.75 | lost 527 s, 1.00 / 0.41 |
| 5 | Independents | won 538 s, 0.46 / 1.00 | cap, 0.68 / 0.68 |
| 6 | Diktat | lost 511 s, 1.00 / 0.81 | won 228 s, 0.29 / 1.00 |
| 8 | Tri-Tachyon | won 431 s, 0.59 / 1.00 | won 252 s, 0.31 / 1.00 |
| 12 | Luddic Church | lost 507 s, 1.00 / 0.65 | won 280 s, 0.60 / 1.00 |

Traces of the losses (`retreat_episodes.py`, the fleet section of `trace_report.py`):

- **No more stale-plan retreats:** in every episode the newest plan was 0-0.5 s old.
- **Retreating ships keep getting shot.** The forecast caught 22,657 of 61,204 CAT hull lost (Diktat). The worst windows
  are ships with a retreat-now plan, forecast near 0, losing 2,800-6,000 hull per 3 s to the enemy ship of their
  size (Executor on Executor, Invictus on Invictus). At +5 s, enemies are more than 200 closer than forecast in
  13-25% of cases.
- **Luddic Church:** retreats on tiny forecast hull loss at low flux (`hull`, `doomed:hull`; 0.5% of current hull).
- **Diktat:** many ships sit in the sticky fall-back (`falling`) at flux around 0.5 and rarely vent.

**Vanilla targeting in the fleet forecast** (`fleetVanillaTargets`, default 1; plan section 5.1,
`BasicShipAI.pickManeuver`). The fleet forecast used to re-pick everyone's nearest hostile every 1 s. Now:

- each ship starts on its live target (`VanillaTarget`, which is CAT's target for CAT ships);
- it re-picks every 2-4 s, staggered (1-3 s after the snapshot when it already had a live target);
- a re-pick takes the nearest ship, and cruisers and capitals take the nearest cruiser or capital.

Fire follows the same targets. 463 unit tests pass. Run 22 (n22-vanilla-targets, CAT on the same 7 seeds, traced)
launched 22:40.

### Runs 22-24 and the trace analysis (22:30-23:45)

Results, CAT only, 7 faction seeds, traced (vanilla baselines from runs 20 and 21):

| seed | faction | run 22 (vanilla targeting) | run 23 (+ per-shooter traces) | run 24 (fire on nearest + spacing) | vanilla |
|---|---|---|---|---|---|
| 1 | Hegemony | won 395 s, 0.49 / 1.00 | won 476 s, 0.25 / 1.00 | won 589 s, 0.63 / 1.00 | cap, 0.59 / 0.84 |
| 2 | Persean League | lost 386 s, 1.00 / 0.19 | lost 338 s, 1.00 / 0.55 | lost 588 s, 1.00 / 0.73 | cap, 0.54 / 0.69 |
| 4 | pirates | won 319 s, 0.55 / 1.00 | cap, 0.99 / 0.61 | won 340 s, 0.24 / 1.00 | lost 527 s, 1.00 / 0.41 |
| 5 | Independents | lost 557 s, 1.00 / 0.52 | won 509 s, 0.57 / 1.00 | won 492 s, 0.60 / 1.00 | cap, 0.68 / 0.68 |
| 6 | Diktat | lost 116 s, 1.00 / 0.33 | lost 352 s, 1.00 / 0.81 | won 264 s, 0.63 / 1.00 | won 228 s, 0.29 / 1.00 |
| 8 | Tri-Tachyon | won 224 s, 0.33 / 1.00 | lost 401 s, 1.00 / 0.35 | won 246 s, 0.46 / 1.00 | won 252 s, 0.31 / 1.00 |
| 12 | Luddic Church | won 563 s, 0.92 / 1.00 | won 478 s, 0.70 / 1.00 | cap, 0.73 / 0.93 | won 280 s, 0.60 / 1.00 |

One round per seed swings a lot: judge changes by the traces, not by win counts.

**Model changes since run 21** (all on by default):

- `fleetVanillaTargets`: fleet forecast movement uses vanilla's maneuver pick (live target kept, re-picks every 2-4 s
  staggered, cruisers and capitals take the nearest cruiser or capital).
- `fleetFireNearest`: fleet forecast guns prefer each shooter's nearest hostile, refreshed every 0.25 s. Traces: 85-91%
  of real gunfire lands on the nearest enemy, against 67-83% on the forecast's main target.
- `retreatSpaceBelowHull` 0.35: a retreating ship below 35% hull keeps its death-explosion radius
  (`ShipAPI.getShipExplosionRadius`, captured as `SimShip.explosionRadius` and `hullLevel`) from allies.
- `ventCheckFleet` (built after run 24; first tested in run 26): the vent check uses a solo fleet forecast instead of
  the single-ship worst case. The ship retreats and vents now, everyone else flies the plan, only the enemies fire.
  The hull and armor lost up to vent end + unfold + `ventBuffer` go through `VentRule` with the same limits
  (`FleetOutlook.ventChecks`). It only runs for ships with a vent of at least 2 s and flux of at least 20%. Without a
  result, the worst case runs as before.
- Trace additions:
  - `plan` records carry `src`: forecast raw damage by shooter, top 6;
  - `fire` records: damage fired per ship per second (projectiles at launch, beams DPS x time x brightness);
  - `trace_report.py`: a fleet section (per-shooter, worst under-forecast windows), a fired-vs-landed section, and hits
    after a ship's last record (its own death explosion on its wreck) left out.
- New tools:
  - `tools/retreat_episodes.py`, `tools/vent_stats.py`, `tools/battle_stats.py`, `tools/flight_report.py`;
  - the subagent's scripts in `C:\Users\starf\AppData\Local\Temp\cat-trace-agent\` (common.py loader, ship stories,
    swarms, lulls, retreat decay and more).

**Findings from traces** (runs 22 and 23, plus a subagent deep dive on run 23's Persean League loss against vanilla's
own battle on the same fleets):

1. **CAT loses by turning fire into hull, not by firepower.** In 0-240 s, CAT lost 61.7k hull and armor against
   vanilla's player side at 16.6k. Raw fire taken was similar (643k vs 477k), and CAT dealt about 35% more hull
   damage. Where CAT's loss came from, against vanilla:
   - overloaded: 26.0k vs 7.6k;
   - shield down: 20.9k vs 6.1k;
   - outside the shield arc: 13.4k vs 2.8k.

   84k of the loss was in BACK_OFF, 3.5k in ADVANCE.
2. **Retreats don't break contact.** Ships enter BACK_OFF at low flux (median 0.07), and flux climbs during the
   retreat: 650-1120 raw/s for 25 s. Range opens about +150, against vanilla's +440, because the enemy chases (+22 vs
   +3) and aims at high-flux CAT ships about 2x. That fits vanilla pressing high-flux targets (`pickManeuver`, plan
   section 5.1); the forecast doesn't model it.
3. **The horizon matters.** Of 86 first-trouble verdicts, 47 were forecast 8-10 s out and 28 at 6-8 s; only 7 were
   doomed at first sight. Trouble shows up at the edge of the window, leaving too little warning. Hence run 25 (15 s).
4. **No lulls to vent.** Time at flux of 0.3 or more with no hits nearby: CAT 56 s, vanilla 345 s. Vanilla vents at
   about 0.5 flux, 1500-2000 from enemies, taking almost nothing. CAT vents at about 0.64 and takes 240-500 raw per vent.
   11 of 13 overloads came right after "no vent: unsafe", so the worst-case check is too harsh. Hence `ventCheckFleet`.
5. **The forecast lands about 3x the gunfire that really lands** (987k vs 337k raw on CAT ships), yet under-forecasts
   CAT hull loss.
   - Enemy positions and flux roughly match reality: enemies back away more than forecast (31-37% of the time vs
     14-23%), but the share within 900 is about the same. So the gap is in what lands: misses, blocking by other
     ships, beams. Fired-vs-landed records (from run 25 on) should show which.
   - The per-ship distribution is wrong: in 16% of ship-windows reality is about 2x the forecast, and those carry 25%
     of the damage. That's where overloads happen.
6. **Vanilla's shield AI drops the shield under fire at high flux**: about 30% of the time at 0.8+ flux, CAT's ships
   included, since vanilla controls their shields outside BACK_OFF. The forecast keeps shields up. The user's view:
   don't model vanilla's drop; better to keep CAT's own shields up so reality matches the model.
7. **DEM swarms only hurt high-flux ships**: at 0.7+ flux, CAT had 12 swarms, 6 overloads and 20.8k damage, against
   vanilla's 4, 1 and 3.7k.
8. **Forced ADVANCE drags support ships into the fight**: the Falcon and Gryphon spent 21-25% of the time within 1200,
   against 0-3% under vanilla, and both died early.
9. **Death explosions were mostly a counting artifact**: 95k of 107k was a ship's own explosion on its wreck (fixed in
   `trace_report`).

**Run 24 vent baseline** (`vent_stats.py`, 7 battles):

| | vents (median flux at start) | hull / armor lost in vents | caught out | overloads | hull lost overloaded |
|---|---|---|---|---|---|
| CAT | 353 (0.54) | 37.5k / 10.0k | 19 (5%) | 55 | 62.6k |
| vanilla | 258 (0.37) | 21.3k / 10.4k | 6 (2%) | 74 | 83.3k |

### In flight at 23:45

Queued back to back on the 7 seeds (2, 6, 8, 1, 4, 5, 12), CAT only, 600 s, traced, one change each against run 24:

- **run 25** (`n25-horizon15`): `horizon=15 ventCheckFleet=0`;
- **run 26** (`n26-ventfleet`): the fleet vent check at the 10 s horizon.

Logs are in the scratchpad (`n25.log`, `n26.log`). To read them:

- compare results with the table above;
- run `tools/vent_stats.py` on each run's traces, against the run 24 baseline (if run 26 is caught out much more than
  5%, blend the two vent checks);
- in `trace_report`, check the fleet and fired-vs-landed sections and the first-trouble timing (horizon).

**Queued model work** (the user's priorities):

1. Model vanilla's pursuit and pressing of high-flux and retreating targets in the fleet forecast (plan section 5.1),
   then, when a retreat won't break contact, consider alternatives: toward allies, vent now, or press.
2. Keep CAT's own shields up at high flux (override vanilla's drop) so the forecast's assumption holds.
3. Possibly don't force ADVANCE on slow or support hulls, or on outranged ships.
4. The terminal check (hard flux under 0.5 at the horizon's end) was proposed; it's less needed if the 15 s horizon
   works.

### Out-of-fight vents (23:45, not in runs 25 or 26)

The user: the 2 s minimum vent is for ships still in a fight (a vent too short to reload only costs firing time);
anything else can vent above about 5% flux. `ventLevelOutOfFight` (shipped 0.05): with no enemy ship within either
side's longest gun range (edge to edge), `VentRule` uses 5% as the flux floor, with no minimum vent length and no
Minimum Vent Flux floor (20%). In a fight, nothing changes. The vent still has to be safe. The fleet vent check now
runs for every ship above 5% flux. The servers running runs 25 and 26 started before this change, so it first plays
in run 27.

### Runs 25 and 26 (2026-11-17, 00:10)

| seed | faction | run 24 | run 25 (horizon 15, worst-case vent check) | run 26 (fleet vent check, horizon 10) |
|---|---|---|---|---|
| 1 | Hegemony | won 589 s, 0.63 / 1.00 | lost 477 s, 1.00 / 0.26 | cap, 0.74 / 0.70 |
| 2 | Persean League | lost 588 s, 1.00 / 0.73 | won 369 s, 0.44 / 1.00 | lost 325 s, 1.00 / 0.37 |
| 4 | pirates | won 340 s, 0.24 / 1.00 | lost 521 s, 1.00 / 0.55 | won 404 s, 0.66 / 1.00 |
| 5 | Independents | won 492 s, 0.60 / 1.00 | lost 534 s, 1.00 / 0.36 | won 533 s, 0.64 / 1.00 |
| 6 | Diktat | won 264 s, 0.63 / 1.00 | won 393 s, 0.88 / 1.00 | lost 437 s, 1.00 / 0.88 |
| 8 | Tri-Tachyon | won 246 s, 0.46 / 1.00 | won 415 s, 0.66 / 1.00 | won 249 s, 0.37 / 1.00 |
| 12 | Luddic Church | cap, 0.73 / 0.93 | cap, 0.96 / 0.96 | won 344 s, 0.72 / 1.00 |

Vents (`vent_stats.py`; note its hull totals include damage after a ship's death):

| | vents (median flux at start) | caught out | overloads | hull lost overloaded |
|---|---|---|---|---|
| run 24 | 353 (0.54) | 5% | 55 | 62.6k |
| run 25 | 296 (0.60) | 8% | 65 | 88.4k |
| run 26 | 498 (0.38) | 36% | 53 | 36.5k |

**Run 26's fleet vent check is far too permissive.** Every caught vent was CAT's own "VENT safe". Over all vents, the
check predicted 11k hull lost; 98k was lost (deaths excluded). Run 25's worst case predicted 7.6k against 7.4k real,
right in total but poor at telling which vents get caught.

Why (`scratchpad/vent_caught.py`, `vent_motion.py`, `vent_hits.py`, `fire_rule.py`, `mt_hold.py`):

- Venting ships do back away as the check assumes (about 72 su/s; range opens in about 80% of vents, 1100 to 1300), the
  same for caught and clean vents.
- On caught vents, 67% of the raw damage comes from enemies whose maneuver target is the venting ship (89% of caught
  vents are targeted at the start, against 70% of clean ones).
- **The forecast's guns fired at the wrong ship.** `fleetFireNearest` sent each gun at its shooter's nearest hostile.
  When a vanilla shooter's maneuver target isn't its nearest enemy, 51-72% of its gunfire lands on the maneuver target
  and only 25-42% on the nearest, at every range. Vanilla's autofire prefers the ship's own target in range and arc
  (plan section 13.1, rule 2), and `Autofire` already does that given the maneuver target. The earlier "85-91% on the
  nearest" came from the 89% of the time the two are the same ship. So in the check, a venting ship that backed off
  behind advancing allies lost its pressers' fire to them.
- Vanilla's maneuver targeting is modelled well: targets are held a median 5.8 s, and 93% of re-picks go to the
  nearest enemy.

**Changes for run 27** (`n27-firemt-blend`, all on by default):

- `fleetFireNearest` 0: the forecast's guns prefer the maneuver target (vanilla's autofire).
- `ventCheckBlend` 0.5: the vent is judged on half the fleet check plus half the single-ship worst case (the user: blend
  if too many get caught out). The vent trace line now ends with `[fleet h/a X/Y worst h/a X/Y]`, so the blend weight
  can be calibrated offline against what each vent really lost.
- `ventLevelOutOfFight` 0.05 (above).

### Run 27 (2026-11-17, 00:35): fire on the maneuver target, blended vent check, out-of-fight vents

| seed | faction | run 27 |
|---|---|---|
| 1 | Hegemony | won 497 s, 0.33 / 1.00 |
| 2 | Persean League | cap, 0.80 / 0.90 |
| 4 | pirates | cap, 0.81 / 0.92 |
| 5 | Independents | lost 507 s, 1.00 / 0.56 |
| 6 | Diktat | lost 312 s, 1.00 / 0.65 |
| 8 | Tri-Tachyon | lost 594 s, 1.00 / 0.78 |
| 12 | Luddic Church | won 417 s, 0.69 / 1.00 |

2 won, 3 lost, 2 time caps. Per round, CAT took 174k armor and hull against 162k in run 26, and dealt about the same.

**Vents are fixed:** 507 vents at median flux 0.37, 5% caught out, 11k hull lost venting (run 24: 37.5k). The blended
prediction matches reality in total: 9.6k hull predicted against 10.1k real.

**The loss moved to overloads:** 61 overloads, 101k hull lost overloaded (run 24: 62.6k, run 26: 36.5k). Of CAT's
armor and hull loss, 90% was taken in BACK_OFF and 42% while overloaded. (`scratchpad/overloads.py`,
`retreat_forecast.py`, `ovl_forecast.py`)

- **42 overloads after retreats (71k hull).** In the 10 s before, the median ship had been backing off for 7.8 s with
  2.1 enemies pressing it. Its flux went 0.24, 0.53, 0.78 while the nearest enemy closed from 1077 to 847. The plan 6 s
  earlier had already forecast the overload in most of these cases (flux 0.9+ or an overload 2-7 s out, `why falling`).
  The plan knew; retreating was its only answer, and it wasn't enough. Typical case: a slow ship (Condor, Eagle,
  Sunder, Enforcer) chased by a faster one (Tempest, Mora, Executor).
- **19 overloads in ADVANCE (30k hull)** with no warning. One shooter landed 5-10x its forecast fire (Fury on Fury,
  Sunder, Falcon, Wayfarer). The forecast thought that shooter wouldn't be on this ship. Forecast targets aren't
  traced, so the cause isn't pinned down yet.
- On average the forecast is pessimistic for retreating ships: at +7.5 s it expects flux 0.47 against 0.35 real, and
  real ships end 180 farther from the nearest enemy (they also move about 27% less than forecast).

**Next:**

1. When the plan's fallback retreat still overloads, forecast alternatives and take the cheapest: retreat toward
   allies (cover), vent now, or hold and fight back (queued item 1).
2. Trace the forecast's targets per ship, to find the ADVANCE blind spots.

## Run 28: 20 s horizon (no other change)

The user (2026-11-17): the "ok" to "doomed" retreats look like horizon issues (the trouble sat just past 10 s), so
try a 20 s horizon and compare the stats. Plan traces cover the full horizon (80 points at 0.25 s).
`--set "fleetPlan=2 horizon=20"`, folder `20261117-073637-n28-horizon20`.

| | run 27 (10 s) | run 28 (20 s) |
|---|---|---|
| won / lost / time cap | 2 / 3 / 2 | 3 / 3 / 1 |
| CAT armor+hull taken per round | 174k | 165k |
| enemy armor+hull taken per round | 197k | 193k |
| CAT taken per contact ship-second | 58.0 | 50.5 |
| overloads, hull lost overloaded | 61, 101k | 56, 69k |
| of which after retreats | 42, 71k | 37, 57k |
| vents, caught out, hull lost venting | 507, 22, 10k | 562, 36, 13k |
| plan verdict "ok" | 62% | 51% |
| ok to doomed in one batch | 239 | 294 |
| plans with a bisected retreat | 7.3% | 14.9% |
| plan latency mean / p90 | 0.035 / 0.084 s | 0.074 / 0.171 s |

Per seed (CAT lost / enemy lost): 1 won 0.47/1.00, 2 lost 1.00/0.58, 4 won 0.52/1.00, 5 won 0.46/1.00,
6 lost 1.00/0.70, 8 time cap 0.97/0.77, 12 lost 1.00/0.93.

Forecast against reality to 20 s (`forecast20.py`; reality includes the plan replanning, so long horizons drift):

- Ships backing off: the forecast flux rises 0.30 to 0.38 over 20 s while the real one falls 0.31 to 0.19.
  Forecast "overloaded by then" 32% at +20 s against 1.1% real.
- The forecast has them moving farther than they do (1545 against 979 at +20 s), yet has the nearest enemy closer
  (1175 against 1334). Forecast enemies chase harder than vanilla's.
- Ships advancing: the nearest enemy is forecast 300 closer than real by +15 s (1045 against 1352).
