# Greedy vents in run 33: where the forecast missed

Source: run 33 traces (7 seeds), 752 CAT vents: 318 greedy ("VENT greedy: vent X < plan Y [fleet h/a H/A worst h/a H/A]"),
434 normal ("VENT safe ..."). Scripts: `gv_extract.py`, `gv_extract2.py`, `gv_extract3.py`, `gv_a1.py` ... `gv_a10.py` in the
scratchpad (pickles `gv.pkl`, `gv2.pkl`, `gv3.pkl`). No code was changed, no game run.

Definitions. A vent window is vent start to vent end + 1 s. "Caught" = hull lost in the window > 2% of max hull or armor
lost > 300 (the same as `vent_caught.py`; reproduces 172/318 = 54% greedy, 19/434 = 4% normal). "Measured" = read
directly from the traces; "estimated" = derived with an assumption, said where.

What the `vt` numbers mean (from `PredictorManager.ventChecks`): `vent X`/`plan Y` are hull x 3 + armor lost over the full
horizon. `fleet h/a` is the vent-now forecast's hull/armor lost until vent end + unfold + 1 s buffer, i.e. the number that
is directly comparable with the real window. `worst h/a` is the single-ship worst case (every enemy that could commit
does). Note: the "~3.4k hull forecast in total" in the brief matches the mean per-vent cost (hull x 3 + armor, mean 3609
over the caught vents), not hull. Summed `fleet h` over the caught vents is 124k hull, against 173k real.

## Headline

1. The forecast was not blind in aggregate: where it predicted hull loss (>= 50 hull, 102 caught vents) it predicted 124k
   against 125k real. The vents are bad because greedy accepts vents whose own forecast loses a lot, so long as the plan
   forecast is higher (`vent < plan`), and because 70 caught vents (41% of caught, 48k hull, 28% of the loss) had a vent
   forecast of about zero (320 hull in total) and lost 48k.
2. Greedy fires when the ship is already in a fight it is losing. Caught ships had median hull 80% (clean 100%), 42% had
   already lost hull in the 3 s before (clean 20%), and 24 of the 27 deaths were ships under 90% hull.
3. Enemies do not rush the venting ship, and the forecast's enemy positions are right. The damage is continued fire from
   the shooters that were already engaged, at about 1100-1400 range, on a ship whose shield has just been dropped by the
   vent, retreating slowly. The vent costs the shield; the forecast knew that; what it misses is that fire does not stop.
4. The strongest guard available at decision time is the `worst h/a` already printed in the vt line (see section 5).

## 1. What the greedy decision saw

| | greedy caught (172) | greedy clean (146) | normal caught (19) | normal clean (415) |
|---|---|---|---|---|
| hull lost / armor lost in window | 173.8k / 91.5k | 1.5k / 9.8k | 8.1k / 4.7k | 1.4k / 3.0k |
| died during vent | 24 | 3 | 0 | 2 |
| flux level, median | 0.46 | 0.36 | 0.43 | 0.16 |
| hull / max hull, median | 0.80 | 1.00 | 0.93 | 1.00 |
| state before: BACK_OFF / ADVANCE | 115 / 57 | 69 / 77 | 11 / 8 | 159 / 248 (+8 other) |
| nearest enemy, median | 972 | 1073 | 1332 | 1487 |
| enemies targeting it at start (mt), mean | 2.1 | 1.75 | 1.8 | 0.8 |
| any / 2+ targeting | 97% / 58% | 89% / 58% | 89% / 47% | 51% / 22% |
| vent length, median (mean) | 3.1 mean | 2.7 mean | 2.8 med | 1.0 med |
| shield up on the record before | 88% | 90% | n/a | 61% |
| incoming raw in the 3 s before, mean | 1737 | 1135 | ~ | 616 |
| hull lost in the 3 s before, mean (any) | 117 (42%) | 15 (20%) | 52 (13%) | 52 (13%) |
| missiles in flight at it at start | 28% of vents | 19% | 32% | 16% |
| greedy cost: vent / plan, median | 1597 / 4073 | 74 / 2102 | | |
| `fleet h` (forecast hull to vent end), sum | 124k | 19k | | |
| `worst h` >= 1000 | 70% | 40% | | |

Notes. The clean greedy vents are mostly ships at full hull with the vent forecast at about zero (78% have `fleet h` = 0,
caught: 32%). Normal vents are a different population: fight context is absent (median 0.8 targeters, nearest enemy
1487, 16% flux), they are the "nothing can reach me" vents. Greedy vents are in contact: 89-97% have a targeter at the
start and the median nearest enemy is 1000.

Caught rate by greedy buckets (measured): hull fraction < 0.25: 58%, 0.25-0.5: 73%, 0.5-0.75: 75%, 0.75-0.9: 62%,
>= 0.9: 42%. Flux < 0.2: 32%, > 0.5: 62-72%. Vent length < 3 s: 47%, 3-5 s: 63%, 5-7 s: 72%. Vent cost (the forecast's
own number) < 100: 32%, 300-3000: 66%, > 3000: 74%. Targeted by nobody: 24% (n = 21), by one: 59%.
The 27 greedy deaths cost 42k hull; 24 are caught vents. The loss is concentrated: the worst 20 vents are 49% of all
greedy hull loss, the worst 50 are 74%. Only 69 distinct ships made the 318 greedy vents (57 of them more than once,
up to 19 times each).

## 2. What hit it during the vent (caught greedy vents, window)

Delivery, by raw damage (484k raw): projectiles 75%, missiles 18% (205 hits), "other" 5% (63 hits, 23k raw: 10
big HE hits of 1850 raw with no source ship, probably explosions, plus 47 small energy hits), beams 1%, DEM 1%, energy 1%.
91% of hits land unshielded (the vent drops the shield). Estimated hull attribution (raw weighted by unshielded):
projectiles ~105k, missiles ~32k, other ~10k, rest ~25k (beam weighting is unreliable, take beams as ~1-5k).
Damage type of the raw: kinetic 49%, HE 31%, energy 15%, fragmentation 6%.

Shooters (measured). The median caught vent has one shooter that provides 100% of the raw damage; 103 of 172 vents have
one shooter, 39 have two, 28 have three or more. The top shooter is a destroyer in 85 vents, cruiser 37, frigate 28,
capital 22. By raw share, shooter size: destroyer 34%, capital 31%, cruiser 22%, frigate 9%, fighter 4%. 89% of the
raw damage came from shooters that already had the ship as their target (mt == it) when the vent started; 11% from
others. In the forecast-zero group (70 vents) 17% came from non-targeters and 8% from fighters, 19% from missiles.
86-90% of the raw came from shooters the plan record already listed as damage sources for that ship. So the shooters
are the expected ones; the forecast's problem is how much they fire, not who.

Timing (measured). Hull lost by seconds since vent start: 0-1 s 20%, 1-2 s 31%, 2-3 s 15%, after 3 s 34%. The first
hull/armor damage arrives a median 0.06 s after the vent starts (91% in the first second). 92% of the hull loss is
during the vent and 8% in the +1 s after it ends. Missiles arrive late: the median missile hit is 3.0 s after the vent
start and 71% are after 2 s, so they are mostly new launches at an unshielded target, not shots already in flight.
Estimated already-in-flight share: projectile hits that land before (shooter distance / 800 u/s) take about 26% of the
window raw (clean: 32%), so roughly a quarter of the incoming is pre-committed, three quarters is new fire. 28% of
vents had a missile in flight at it at the start (they hold 18k of 87k missile raw, i.e. about 20% of the missile damage).
Shooter distance at the hit: median 1132 (10th percentile 440, 90th 1919). The raw rate per second:
before the vent 579/s (76% shielded), during the vent 678/s (9% shielded). Hull rate: 39/s before, 243/s during
(measured, 6x). So the fire volume stays about the same; what changes is that the shield stops taking it.

## 3. How the enemies moved

Measured on the shooters that targeted the ship at the start (all greedy vents):

| | caught | clean |
|---|---|---|
| targeter distance at start / +2 s / +4 s / +6 s | 1209 / 1223 / 1296 / 1367 | 1271 / 1370 / 1486 / 1517 |
| closing speed start..+4 s (negative = opening) | -16 | -39 |
| closing speed in the 2 s before | +12 | 0 |
| nearest enemy at start / +2 / +4 s | 972 / 1026 / 1111 | 1073 / 1162 / 1230 |
| own speed at start, median | 70 | 74 |

No rush: targeters keep roughly their distance, and drift away slowly. Even for vents of 4 s or more (63 vents, 80k hull,
45% of the loss, caught 68%) the closing speed is -11 over the first 4 s and -27 over 6 s. The vanilla "rush a ship
venting > 4 s" rule is therefore not what costs hull here (vents are short, mean 3.1 s, and shooters already sit in range).
The enemies simply stay in range of a ship that is retreating at 40-60 u/s of net separation.

Forecast against reality (plan records, nearest batch before the vent, enemies that targeted the ship, plan r = 0 for
the median vent so the plan already retreats from now):
- Distance targeter to ship: plan median 1307 / 1357 / 1387 at +2 / +4 / +6 s, real 1312 / 1361 / 1409; signed error
  median 2 / -4 / 2 for the caught vents. The positions are good (the clean vents are off by -39 / -114 / -103, the
  plan having the enemies closer than they were, same bias as run 28).
- Own retreat: the plan moves the ship 162 / 327 / 472 over 2 / 4 / 6 s, reality 130 / 260 / 352. The real retreat is 20-25%
  shorter than planned. That is a real bias but small against an enemy that is 1300 away; enemy moves: real 172 / 322 /
  427, plan 184 / 359 / 504.
- Enemy position error (magnitude, plan vs real at +4 s): median 223, 90th percentile 664, same for caught, clean and normal.

So the movement forecast is not where the vents were lost (the vent-now schedule itself was not recorded, but the plan
that retreats at once tracks reality closely).

## 4. Where the forecast missed, ranked

The plan records are the flying-the-plan forecast and the vt line carries the vent-now forecast at the vent end. Totals
over the 172 caught vents (hull in the window: real 173.8k, forecast `fleet h` 124k):

| # | cause | evidence | hull share | status |
|---|---|---|---|---|
| 1 | Greedy accepts vents that the vent forecast itself says are costly, because the plan is forecast to be worse. 102 caught vents had `fleet h` >= 50: forecast 124k, real 125k (ratio 1.01). Plan cost over 20 s is 1.0M for caught (225k hull) | the forecast is right about the vent; the wrong side may be the plan side, which is overestimated ~1.7x generally; with a 1.7x plan haircut a part of these would not pass `vent < plan`. | 72% (125k) of caught hull | measured that vent forecast was accurate; the plan overestimate is the known 1.7x, not measured here |
| 2 | Vent forecast ~zero, reality not. 70 caught vents with `fleet h` < 50: forecast 320 total, real 48.4k hull + 31.8k armor | the shooters were in the plan (86%), at 1368 median distance, 78% projectiles, 19% missiles, 17% from non-targeters, 8% fighters; own retreat 20-25% shorter than planned; hits at 3651 p90 distance (long reach) | 28% (48k) | measured size; the mechanism inside the sim is NOT established (no replay of the vent-now schedule), candidates below |
| 3 | Missiles launched during the vent (ship-AI-fired missiles, not modelled yet) | 205 missile hits, 71% after 2 s, 18% of raw, ~32k hull estimated; 124 of the caught vents had no missile in flight at the start and still took 17% of raw as missiles | ~18% (~32k) of all caught, spread over causes 1 and 2 | measured raw share, hull share estimated |
| 4 | Shield back-up and the loss of shield during the vent | 88% had the shield up before, 9% of window raw is shielded; 92% of hull loss is inside the vent, 8% in the +1 s after; so "shield back up too late" is minor | 8% (14k) in the +1 s after vent end | measured |
| 5 | Greedy fires when already in deep trouble | hull < 0.75: 108 vents, 70% caught, 78k hull (45% of all greedy loss); hull < 0.9 holds 24 of the 27 deaths; hull lost in the previous 3 s: 117 vs 15 | overlaps 1 and 2 | measured, this is selection not a forecast error: the same fire would have hit it without a vent |
| 6 | Shots already in flight | ~26% of window raw is projectile hits that land before distance/800 s; the clean vents are at 32%, so it does not separate caught from clean | ~26% of the damage, unavoidable by any vent | estimated |
| 7 | Vent length | vents of 4+ s: 20% of vents, 45% of the hull; vent < 3 s caught 47%, 5-7 s 72%; but this is partly selection (more flux = longer vent = bigger fight) | not separable | measured buckets |
| 8 | Enemies rushing a helpless ship | not seen: closing speed -16 u/s, targeters 1300 away at +4 s | ~0 | measured |
| 9 | Wrong targeting, new shooters | 89% of raw from shooters already targeting it; 11% new | <= 11% | measured |

Two more facts about the tail. After the window the caught ships lose a further 303k hull in the next 10 s (clean: 51k).
The vent forecast's tail (vent cost minus the cost to vent end) is 209k cost units in total for caught, the real 10 s
after the window alone is 909k cost units (3 x hull). The forecast says "after the vent you are out of it"; for these
ships it never was. The plan forecast of 225k hull for 20 s is below what actually happened in window + 10 s (477k),
though these ships were selected as the ones in trouble, so this shows selection, not a forecast bias to fix.

What does not explain it: movement, enemy positions, who shoots, the shield timing. What does: (a) the vent turns 76%
shielded fire into 9% shielded fire for 3-4 s while the same shooters keep firing at about 1300; (b) 41% of the caught
vents had a vent forecast of about zero damage when reality was 700 hull per vent on average (48k / 70); the likely
reasons, not yet verified, are range-edge hits (the sim has a ship at 1300+ out of range, some weapon reaches), missiles
launched at the unshielded target, and the 20-25% too-short real retreat.

## 5. Recommendations for the greedy rule (measured on run 33, all gates use numbers already in the vt line)

The best separator is `worst h/a`, the single-ship worst case the user judged too harsh for the normal rule. As a guard
on top of `vent < plan` it works (greedy caught rate by worst hull: 0: 14%; 1-300: 31%; 300-1000: 50%; 1000-3000: 65%;
>= 3000: 70%).

| rule (on top of `vent < plan`) | kept vents | clean kept (of 146) | caught kept | hull lost kept (of 175k) | armor lost kept | deaths kept (of 27) |
|---|---|---|---|---|---|---|
| none (run 33) | 318 | 146 | 172 | 175.3k (100%) | 91.5k+9.8k | 27 |
| worst hull < 1000 | 138 | 87 (60%) | 51 | 19.7k (11%) | 28.5k | 16 |
| worst hull < 1000 and hull >= 0.75 max | 86 | 65 (45%) | 21 | 9.0k (5%) | 23.9k | 2 |
| **worst hull < 1000 and hull >= 0.9 max** | 73 | 58 (40%) | 15 | 7.1k (4%) | 20.9k | 2 |
| worst hull < 500 and hull >= 0.9 | 56 | 50 (34%) | 6 | 3.2k (2%) | 9.9k | 0 |
| worst hull < 300 and hull >= 0.9 | 48 | 43 (29%) | 5 | 3.0k (2%) | 8.7k | 0 |
| worst hull < 2000 and hull >= 0.9 | 89 | 67 (46%) | 22 | 9.7k (6%) | 24.6k | 3 |
| worst hull < 20% of max hull and hull >= 0.9 | 67 | 54 (37%) | 13 | 9.3k (5%) | 25.9k | 0 |

Single gates for comparison, all weaker: hull >= 0.9 only: 165 kept, 69 caught, 67.6k hull; `fleet h` < 50 only: 193 kept,
70 caught, 49k hull, 6 deaths; no hull lost in the last 3 s: 216 kept, 99 caught, 84k; nothing hit in the last 1 s
(pre-vent raw <= 0): 41 kept, 11 caught, 9k hull (too few vents); fewer than two targeters, state ADVANCE, flux < 0.5,
distance > 1200: each keeps 41-60% caught.

Suggested change, in order:
1. Gate greedy on `worst hull < 1000` (or about 20% of max hull) and hull >= 0.9 of max. It keeps 40% of the clean vents
   (58 of 146) and 4% of the hull loss (7.1k of 175k); the caught rate of the kept vents is 21%, the first-order result
   moves hull lost in vents from 175k to 7k and the deaths from 27 to 2. If more clean vents must be kept, relax the
   hull gate to 0.75 (65 clean, 9k hull, still 2 deaths) before relaxing the worst-case gate.
2. Optionally also require `fleet h` < 50 and `fleet a` < 200 (vent forecast says safe). On top of the worst-case gate it adds little (65 kept, 54 clean, 11 caught, 4.8k hull); the worst-case gate is what covers the 70 forecast-zero vents.
3. Abort a greedy vent when it is going wrong (not tested in a run): hull lost in the vent above 2% of max hull. Upper
   bound on what that could save is 43% of all greedy hull loss (75k) if damage stopped 1 s after the trigger, 33% at a
   5% trigger; the real saving is smaller because the shooters stay engaged. The 1% trigger fires in 162 of 318 vents.
4. To make the vent-now forecast trustworthy beyond that, record the ventChecks forecast itself (per-shooter raw by
   time) in the plan record and replay it on the snapshots, so the 70 forecast-zero vents can be dissected. The
   missile fire from ship AI (`docs/vanilla-ai/missile-fire.md`) belongs in it: 18% of the raw in caught vents.
5. Do not widen the rule to ships that are being shot: 21 greedy vents with no targeter had a 24% caught rate, with
   one targeter 59%, with three or more 64%.

## Caveats

- Hull lost in the window is not a counterfactual: some of it would have been taken without the vent. The only
  counterfactual-free fact is that normal vents in contact lose almost nothing (4% caught).
- Window and caught definition come from `vent_caught.py`; the 8% after-vent loss is inside the window by definition.
- Shooter hull size is the maximum hit points seen for that ship; the 2500 / 7000 / 15000 cuts are approximate for
  frigate / destroyer / cruiser / capital.
- The vent-now forecast is only known through the vt line; the claim that the plan's enemy positions match reality
  concerns the flying-the-plan forecast.
