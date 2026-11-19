# v3 M1: why sim CAT paths and overloads differ from the traces

Read-only check of the M1 smoke (seeds 2 and 8, 46 snapshots, `m1-replay.txt`). Method: ran a patched copy of the
replay runner (scratch only, nothing in the project changed) with experiment variants of the `v3` model and dumped
every record to CSV. The unmodified `v3` model reproduces the report exactly (194 / 422 / 817 su, 4.1% overloaded).
Variants: `pin` (target picked once at step 0, as orders.target is), `eo` (vanilla ships on their real paths, CAT still
simulated), `inst` (sim CAT ships take the desired velocity instantly), `nobs` (see Q2).

## Headline: most of the 194 su is not v3 steering at all

"CAT" in the replay is every owner-0 ship in the snapshot's `cat` set. The sim steers all of them with `Steer`, but live
v3 flies only some (`wantsCatAI` skips phase hulls; the `ox` dummies aren't tagged). Ranked by contribution to the
+2.5 s mean of 194 (n = 416):

| rank | cause | contribution to the 194 su | note |
|---|---|---|---|
| 1 | Phase ships `harbinger` x2 and `shade` (seed 8): vanilla flies them live, `Steer` in the sim | 81 su (42%) | err 348 su after 27 s (n=66), 1779 su in the early snapshots (n=6) |
| 2 | Fly-in at deploy, v3-flown ships: the 4 snapshots before ~27 s (CAT locked, ~600 su/s until about 26.4 s) | 48 su (25%) | 38 samples (9%), err 525 su |
| 3 | `ox` dummy ships (hold at +-9000,-9000 live; the sim flies each toward the other) | 36 su (19%) | err 331 su (n=46); nearest-enemy bias for them -393 |
| 4 | Genuine v3-flown CAT, after 27 s | 29 su (15%) | err 46 su mean, median 27 (n=260) |

(Rows sum to 194; phase and dummy rows include their own early snapshots.) At +5 s (422): phase 176, early flown 91,
dummy 77, flown-late 78. At +10 s the v3-flown after-27 s error is 296 su; the old `vanilla` model on the same ships
is 212 / 394 / 774 su at +2.5 / +5 / +10, so v3 steering is a real 4.6x improvement at +2.5 s once the harness ships
are excluded.

Vanilla ships have the same fly-in problem (1012 su at +2.5 s in the four early snapshots, 225 su after), so it is a
scoring/harness artifact, not CAT-specific. Recommend the report drop snapshots before ~27 s and drop `ox`, and that
the sim steer only ships live v3 actually flies (needs a "flown by v3" flag in the snapshot; phase ships should use
the vanilla-mimic branch).

## Q1: the v3-flown ships, after 27 s (46 su at +2.5 s, 126 at +5, 296 at +10)

Experiment results, mean position error on v3-flown CAT after 27 s:

| variant | +2.5 s | +5 s | +10 s |
|---|---|---|---|
| v3 (baseline) | 46 | 126 | 296 |
| (a) pin target to step-0 pick | 49 | 135 | 323 |
| (c) enemies on real paths | 31 | 65 | 114 |
| (b) instant velocity tracking | 53 | 138 | 319 |
| (a)+(c)+(b) | 41 | 89 | 186 |

- (a) Target choice: negligible, slightly negative. In the traces the live target (`mt`, the ship target v3 sets)
  equals the closest enemy (by centre distance, so a lower bound on a match) in 83% of 5,952 records and changes only
  93 times in total. Pinning to step 0 moves error by +3/+9/+27 su, so the 0.5 s re-pick isn't a problem. (Live it is
  effectively re-picked each planner cycle, ~0.1 s.)
- (b) Control mapping: not a cause. Making the sim ship track the desired velocity instantly makes it worse
  (53 vs 46), so the sim's acceleration-limited tracking is closer to reality than perfect tracking. Real ships:
  median |actual - desired| = 11 su/s, within 8 su/s (the deadzone) 18% of records, within 20 su/s 67%; when the
  desired velocity holds for 0.5 s and the error is above 40 su/s, the ship removes a median 30% of the error in 0.25 s
  and 59% in 0.5 s (p10-p90 at 0.5 s: 14-80%). Integrating the logged desired velocity over ~2.25 s against the
  real velocity gives a 29 su displacement (median 21, p90 46): the whole lag + deadzone effect is at most ~29 su
  and the sim carries its own acceleration lag too. No persistent overshoot: speed along the desired direction is
  0.89 of |desired| median (p10 0.45, p90 1.13). Frame AI inactive ("-") in 19 of 5,971 CAT records (0.3%).
- (c) Enemy motion error: the largest remaining piece. Vanilla ships are 225 su at +2.5 s (after 27 s) and 428 at
  +5 s, 5x the flown-CAT error, and they are what the CAT ships steer against. Flying them on real paths removes
  15 of 46 su (33%) at +2.5, 61 of 126 (48%) at +5, 182 of 296 (61%) at +10. The nearest-enemy bias (all CAT after 27 s)
  drops from -53/-155/-310 to -31/-80/-175 (about half). The flown-only bias after 27 s is -22 (+2.5 s) and -69 (+5 s),
  so the -142 headline bias is mostly the dummies (-393) and the early snapshots.
- (d) Other, from the traces:
  - Medusa (seed 8, `Steer` view has no mobility systems) teleports ~450 su per use (29 jumps in 140 s for two ships;
    implied speed 1800 su/s, system state IN/OUT). It is 22% of flown-late error at +2.5 s (118 su mean, n=22) and
    still 104 su with real enemies; only 2 ships, so ~6 su of the 194. The sim has no mobility-system use for CAT
    ships (`CatSteering.move` ignores `mobility()`).
  - Other systems don't matter: windows with an ACTIVE system have lower error (64 vs 146 su) and speeds there stay
    under 1.6x normal; Brawler/Monitor/Hammerhead/Sunder systems are ACTIVE 19-48% of the time at speeds 37-83 su/s.
    No burn-drive-like speed gain among the flown hulls except Medusa.
  - Unexplained residual with real enemies and instant tracking: ~13 su of mean at +2.5 s (median ~19 su after
    excluding Medusa), ~28 at +5 s. Candidates I did not isolate: facing/turn limits (the sim turns with
    `Motion.turnToward`, live uses a different rule), re-steering every 0.25 s on step-start positions vs every
    frame, collision radius and max speed differences (not checked against the snapshot values), allies' unmodelled
    avoidance, real collisions.
- Error is heavy-tailed: top 10% of v3-flown records are 41% of the error sum at +2.5 s; 10 records (Medusa jumps
  mostly) are 31% with real enemies.

## Q2: overload 4.1% sim vs 1.4% real at +2.5 s

Cause found: the in-flight DEM-drone beam ticks land all at once in the first step. About 80% of the gap.

- Of the 17 sim-predicted overloads at +2.5 s (all seed 2, all on v3-flown hulls: brawler, monitor, gryphon, sunder,
  hammerhead; 6 real overloads, 2 coincide), 9 start at 0.07-0.10 s, i.e. step 1, with flux jumping e.g. 0.43 -> 0.998
  of max in one step and `rawSum` = 0.
- `DamageCapture.captureDemDroneBeam` records a drone's remaining beam ticks as `InFlightShot`s with `delay = t`
  (10 dmg, strength 100, BEAM, soft flux), about 65 per snapshot. `VanillaSim` ignores `InFlightShot.delay` (no use in the
  file), so all the ticks land together in step 1, as ~1,000-2,500 flux onto a shield.
- Removing in-flight BEAM shots in the replay (`nobs`): CAT overloaded by +2.5 s drops from 4.1% to 1.9% (real 1.4%),
  5 s 6.9 -> 5.0% (real 2.5), 10 s 10.3 -> 9.0% (real 3.4). Position error is unchanged (192 vs 194). Honouring
  `delay` instead of dropping them should be the real fix (the beams are real damage, just spread over seconds).
- Caution for vanilla (enemy) ships: their sim overload rate was right at +2.5 s (1.7 vs 1.7) and becomes 0.2% with
  `nobs`, so the lump was masking an under-prediction there. Fix both sides together and re-score.
- The old `vanilla` model has the same 4.1% (same sim), so this is independent of v3's movement.

What's left at +5 s and +10 s (5.0 and 9.0% vs 2.5 and 3.4%), after removing the lump: 20 and 34 sim-only/mostly-sim
overloads. In their windows the real ships:
- never vented (0 of 20 at +5 s; 0 of 34 at +10 s). Vents happen in 14 of 403 CAT windows at +5 s (3.5%) and 24
  of 379 at +10 s (6.3%), none of them where the sim overloads, so the missing live vent is not a cause here;
- had shields down 31% of their non-overloaded records at +5 s (20% at +10 s) against 20% / 18% over all v3-flown
  windows, so vanilla's shield AI drops shields in roughly a fifth of the time and a third of the time in the exact
  windows where the sim overloads, and the sim keeps them up;
- got close but did not overload: median max flux 0.89 of capacity.
Raw damage landed on CAT ships is also higher in the sim: 259 vs 201 at +2.5 s (+29%), 446 vs 378 at +5 (+18%),
803 vs 752 at +10 (+7%).

## Could not determine

- Which of the unmodelled shield behaviour or the +18-29% raw damage drives the 5 s / 10 s overload gap: needs a
  variant that feeds the real shield-down windows into the sim (`shieldPolicy` exists but I didn't wire it).
- The ~13-28 su residual of v3-flown steering, and the collision radius / maxSpeed comparison against snapshot values.
- Whether live v3 really never flies phase hulls (traces show no `v3` field on harbinger/shade, matches
  `wantsCatAI`), and whether the fly-in lock explains all of the early-snapshot error (it clearly drives it: all CAT
  below 400 su/s only from t=26.4 / 27.0).
- Sample sizes are small: 22 and 24 snapshots, 6 real overloads at +2.5 s, 2 Medusas.

Scratch build and data: `C:\Users\starf\AppData\Local\Temp\claude\f6bed0e4ac42aa1f\3f519803-2e38-413f-93f2-ec28142ba8de\scratchpad\agent\`
(`proj` patched copy, `out*.csv`, `rep*.txt`, `*.py`).
