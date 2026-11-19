# n37 (v3 M2 vs vanilla, 7 seeds): where the CAT fleet loses

Read-only trace analysis, 2026-11-17. Scripts: `...\scratchpad\agent2\*.py`. All numbers are from the n37 traces unless
marked n34 (old AI's best run) or n20/n21v (vanilla). "arhl" = armor + hull damage taken (the `dmg` records' `ar` + `hl`).
"v3 ships" = CAT ships with a `v3` field (phase hulls such as harbinger/shade are vanilla-flown; they are excluded where noted).

## Result summary

| | wins | caps | losses | CAT hull lost (mean) | enemy hull lost (mean) |
|---|---|---|---|---|---|
| n37 v3 M2 | 1 (seed 2) | 2 (1, 5) | 4 (8, 6, 4, 12) | 0.86 | 0.66 |
| n34 old AI | 4 (8, 6, 4, 5) | 1 (1) | 2 (2, 12) | 0.53 | 0.94 |
| vanilla vs vanilla (n20/n21v) | 3 of 3 where they overlap won (8, 6, 12) | caps on 1, 2, 5 | seed 4 lost | seed 8 0.31, 6 0.29, 12 0.60 | |

Of the 7 seeds, v3 M2 loses seeds 8, 6, 12 that vanilla and n34 both won.

## Ranked causes of the losses

### 1. A retreat does not buy anything live, but the planner thinks it does (largest effect)
- Shielded retreat episodes (827 over 7 seeds, A to R/U and back): median length 1.5 s, flux at start 0.68 and at end 0.72,
  a vent in only 2.5% of them. With shields up (vanilla's shield AI) hard flux does not drain, and M3 (vent) is not
  running, so nothing resets. The sim assumes a vent in a quiet gap and shields always up; the live ship does neither.
- For episodes of 4 s or more, the distance to the nearest enemy changes by a median +128 su (25th percentile -72):
  they do not disengage. Median time advancing between two retreats of one ship: 1.5 s (p75 4.0 s). Flips A to
  non-A: 3.0 / 10.5 / 8.6 / 22.8 / 6.0 / 7.3 / 9.7 per ship-minute (seeds 8/6/4/12/2/1/5); shielded 7.9, shieldless 24.8.
- The result is vanilla-like exposure with no vanilla venting. In contact (enemy within 1500 su), shielded CAT ships:
  overloaded 2.4% (the vanilla enemy: 2.4%), flux > 0.8 for 16.6% (enemy 13.3%), venting 0.9% (enemy 0.8%; n34 CAT
  6-12%). So the retreat logic gives no overload reduction compared with the vanilla enemy fleet.
- Ships in R or U take 3x (R: 53 arhl/s) and 8x (U: 152) the damage per ship-second of ships in A (18), and hold 51% of all
  shielded-ship arhl taken (A 49%, R 21%, U 30%) in 18% of the time. 32 of 75 v3 deaths happened in R or U mode.
  (Part of that is selection: the retreat starts when fire is heavy.)

### 2. An overload is a death sentence, and the retreat comes too late to prevent it
- 61 overload onsets among shielded v3 ships; 39 (64%) of those ships died during the overload or within 3 s after.
  Overloaded time is only 1-5% of ship time but takes 19% of all CAT arhl (by seed 8 / 20 / 20 / 9 / 41 / 37 / 17% for
  seeds 8/6/4/12/2/1/5). 40 of 75 v3 deaths had an overload in their last 8 s.
- Lead time from the first R/U flag (of the last run before the overload) to the overload: median 1.8 s, p25 0.8 s,
  p10 0.2 s; 26 of 61 under 1.5 s, 5 with no flag at all, 27 of 61 were already U (unsaveable) at the start of the run.
  Median flux when flagged 0.82 (hard 0.76). Example (seed 6 sunder, 16-18 s): flux 46 to 7500 in 2.3 s (~3000 flux/s
  from one enemy sunder at 780-950 su), mode A/inf until flux 6851, R only at 16.44, overload at 17.7.
- Overloaded ships stay in the planner's modes (A for 71% of the 291 overloaded ship-seconds: A 208, R 52, U 31).
  The frame AI steers them like any other: an overloaded ship can still fly (engines work), and in A it keeps closing
  on its target (mean radial speed -3 to -45 su/s by seed). Seed 6's sunder spent 9 s overloaded in `A inf` from 1155 to
  719 su of the enemy before dying. Whether it should flee is a design call; the planner has no overloaded-ship state.

### 3. Facing: CAT shields cover the wrong arc more often than the enemy's
- Raw damage that lands on armor while the target's shield is up and it is not overloaded or venting (the fraction of
  shield-on raw damage that hit hull instead of the shield): CAT 0.25, enemy 0.13 (pooled, same hulls on both sides).
  By hull, CAT vs enemy: executor 0.58 vs 0.16, atlas2 0.49 vs 0.04, mule 0.54 vs 0.11, fury 0.13 vs 0.01,
  manticore 0.28 vs 0.06, eradicator 0.23 vs 0.11, omen 0.12 vs 0.01, venture 0.48 vs 0.28. Seeds 4/6/5/12/8 are the bad
  ones (0.42 / 0.32 / 0.31 / 0.24 / 0.18); n34 CAT in the same metric: 0.07-0.20.
- Likely cause (not proven): `Steer` sets facing toward the planner's target (retreat: the nearest enemy) and `Drive.turn`
  blocks vanilla's turn commands every frame, so a front-shield hull faces its target, not the enemy that is shooting it.
- Armor+hull taken by shielded v3 ships by state: shield on 23%, shield off (not overloaded) 30%, overloaded 19%, shieldless 28%.
  At the enemy's arc-miss rate the shield-on part would be about half (my estimate: roughly 70k of the 659k arhl).

### 4. Shieldless ships (14 of 91 v3 ships) dither and die (decides seed 12)
- 13 of 14 died. They take 185k of the 659k arhl (28%; seed 12: 166k of 205k, 81%). The trade rule sends them to R/U 30% of
  the time at flux 0: 240 of 251 of their episodes start below 0.1 flux; they flip 24.8 times per ship-minute (buffalo2 in
  seed 12: 107 episodes, mean 2.4 s). Retreat does not save them: 4 died in an episode, and damage in episodes is 25.7k.
- Seed 12 the CAT dealt 0.43x the enemy's raw damage (428k vs 990k); 8 of 13 deaths were shieldless ships with no overload.

### 5. Fewer guns early, and a looser fire concentration (Lanchester cascade; explains how a 5% enemy loss happens)
- Raw damage per ship-second is about equal (A mode 87-257 vs enemy 51-287 by seed), but the enemy keeps more ship-seconds:
  seed 8 1618 vs 1060, seed 12 3483 vs 2070, seed 6 2489 vs 1306, seed 5 6472 vs 4625.
- The enemy concentrates fire more in seeds 6/4/12 (Herfindahl of raw damage per 20 s over target ships: enemy 0.60 / 0.56 /
  0.75, CAT 0.35 / 0.42 / 0.43; top-target share 0.70/0.65/0.81 vs 0.49/0.53/0.56). Each v3 ship picks its own closest enemy.
- Early frigate losses are not v3-specific: the enemy also lost ships before 35 s in seeds 6, 4, 12, 2, 5. They do decide seed 8,
  where the enemy lost none.

## Q1. Where does the fleet lose (per seed)
Deaths of CAT major ships (hp >= 500): 79 (75 v3 + 4 phase/vanilla-flown). Of the 75 v3 deaths: overload in the last 8 s 40 (53%);
no overload, shield up at death 17; shieldless 13; no overload, shield down 5. Mode at death: A 43, U 18, R 14. No vent at death
in any (0 of 75). Nearest-enemy distance 0.3 s before death: median 846 su (p10 428, p90 1275, max 2307): always in contact.

| seed | deaths (s into battle) | overloaded in last 8 s | mode at death | note |
|---|---|---|---|---|
| 8 | 24, 28, 86, 109, 111, 112, 129, 149, 151 (enemy 0) | 1 of 6 v3 | R3 A2 U1 | 3 of the 9 are vanilla-flown phase ships |
| 6 | 27, 27, 30, 42, 69, 98, 103, 108, 143, 148, 207 | 8 of 11 | A8 U2 R1 | 3 ships dead by 30 s (flux 0.0 to 1.0 in 3-4 s, overloaded 9 s) |
| 4 | 24, 35, 54, 68, 82, 101, 107, 128, 150, 162, 166, 192, 219 | 7 of 13 | A6 U5 R2 | |
| 12 | 27, 65, 80, 85, 97, 97, 102, 130, 141, 161, 176, 206, 231 | 4 of 13 | A8 U5 | 8 shieldless |
| 2 | 31, 37, 61, 67, 73, 79, 148, 170, 225 (won) | 6 of 9 | A5 R4 | |
| 1 | 43, 152, 171, 189, 191, 218, 234, 297, 510 (cap) | 6 of 8 v3 | A4 U3 R1 | |
| 5 | 18, 40, 66, 76, 103, 152, 160, 165, 165, 257, 260, 273, 318, 363, 408 (cap) | 8 of 15 | A10 R3 U2 | |

Killers (damage in the last 6 s): the enemy's heavy hitters by projectile or beam: fury (seed 8: 89.6k of 181k raw on CAT),
odyssey, shrike; executor/eagle (seed 6); atlas2/venture (seed 4).

### Seed 8 timeline (battle time; trace t - 103.7)
- 0-8 s: deployment fly-in; the fleet closes from 4000 to about 1300 su in 10 s. v3 modes: `-` at start, A from 4 s.
- 8-30 s: contact at 500-1500 su. Both omens (750 hp, PD frigates, range ~520-550) advance into the whole enemy fleet; omen1 flips
  A/R/A from 12 s, flux 0.77-0.85 and dead at 24 s (fury projectiles 507, shrike beams 295, 1917 shield flux in 6 s);
  omen2 dead at 28 s (fury 410, 2940 shield flux) after A/U/A/R flips.
- 30-100 s: 8 CAT ships, A mode 88% of the time. Mean nearest-enemy distance 1200-1400 su, CAT mean flux rising 0.24 to 0.48
  (enemy 0.14-0.26), enemy HP stays at 97%. In the first 60 s raw damage is about equal (CAT 40k, enemy 57k) but armor+hull
  dealt is 3.5k vs 9.4k (CAT arc-miss while shielded 0.18 vs 0.08). Shade (phase, vanilla) dies at 86 s.
- 104-150 s: medusa (109), fury (111, flux 0.94-0.98 at 7% hull, `A inf`), harbinger (112), shrike (129, R from 5 s out, flux
  0.87-0.94), fury (149, U), harbinger (151). Only enemy damage of 5.8k armor+hull (5% of fleet HP) in total.
- 150-162 s: the Odyssey, alone, U/R flipping at flux 0.7-0.9, dies at 162.
- Compared with n34 on the same seed (win): there the fleet kept 2700-4800 su away from t=140 (flux 0.0-0.1) and the enemy lost
  53% by 160 s with CAT at 94%. v3 M2 stays in a close brawl from the first contact.

## Q2. Retreat behaviour
- Mode shares of v3 ship time (A / R / U), seeds 8/6/4/12/2/1/5: A 88/73/83/70/81/86/79%, R 9/17/8/15/17/12/11%, U 3/10/9/15/2/2/10%.
  '-' (vanilla in control): 0.01-0.1% (2-10 records per seed, only the first frames).
- Flux level at retreat start (shielded, 827 episodes): p10 0.0, p25 0.29, median 0.68, p75 0.81, p90 0.88 (hard flux median 0.57).
  By start flux: <0.2 177 episodes (89% with <50 damage, 1% overload), 0.2-0.4 66, 0.4-0.6 114, 0.6-0.8 233, >=0.8 237
  (14% overload during, 22% within 3 s after, 6% died; 59% took <50 damage).
- Too early: 243 shielded episodes (29%, 814 of 2954 retreat-seconds) start below 0.4 flux; only 8 of them overload within 3 s and 2
  die; 76-89% take <50 damage. 479 of 827 (58%) are under 3 s with <50 damage. Whether they were avoiding a real overload can't be
  shown from traces (the counterfactual is not observed).
- Too late: see cause 2: retreat flagged median 1.8 s before the overload, flux 0.82 at the flag; 237 episodes start at flux
  >= 0.8 and 56 of them overload during or just after (24%).
- Caught while retreating: 28 of 827 shielded episodes end in the ship's death; 115 (14%) have an overload in the episode or in 3 s
  after; those 115 hold 111k of the 252k arhl taken in retreat episodes.
- Sim over-prediction, quantified: sim 1 of each snapshot (the carried plan) predicts an overload within 10 s for 7.2% of ship-
  snapshots; real new overload onsets within 10 s: 3.4% (5.0% counting ships already overloaded): 2.1x. By seed (pred/actual):
  8 1.0x, 6 2.0x, 4 1.2x, 12 2.0x, 2 0.7x, 1 2.3x, 5 4.8x. The planner retreated (`ret`) 20% of ship-snapshots; real R+U time
  is 18%. I can't separate how much of the retreat count is due to this over-prediction versus a retreat that would have been needed.
- Planner health: ~9.5 snapshots/s, orders age mean 0.01-0.03 s (p95 0.04-0.10), sim mean 9-19 ms (p95 20-61 ms, max up to 1006 ms
  on seeds 8/4/1/5: occasional spikes). Sims per snapshot: 1 sim for 100% of snapshots, 2+ for 7-42% (seed 8 7%, seed 5 42%);
  6 sims (the cap) in 2-24%. Convergence is fine and the planner is not the bottleneck.

## Q3. Range, crowding, blocked fire
- Range: the A-mode ships fight at about their own reach. Nearest-enemy distance / the hull's own p90 hit distance (from `hit`
  records): median 0.90 / 0.90 / 0.98 / 1.02 / 1.00 / 1.07 / 1.09 (seeds 8/6/4/12/2/1/5). Share of A time in contact (< 3500 su)
  at more than 1.1x that distance: 11 / 9 / 32 / 41 / 33 / 46 / 49%; more than 1.5x: 6 / 2 / 12 / 17 / 10 / 23 / 23%. The larger shares
  are the long seeds (stalemate chases, below). The planner's range is not in the trace; this estimate is from outcomes.
- Crowding: no CAT pair came within 150 su of each other in any seed (0 of all records); pairs within 300 su: 0.7-6.8% of ship-records
  (highest seed 4). CAT friendly-fire raw damage 0.0-2.3% of CAT raw (seed 2 2.3%, others <= 0.9%). Whether v3 ships block each
  other's fire cannot be seen in the traces (no hold-fire record); there is no sign of it in damage totals.

## Q4. Anything else broken
- Frame AI in control: yes, `-` is negligible (see above); no stuck ships (A ships under 15 su/s with the enemy over 1800 su:
  0.1-0.65% of A records); nobody left the map (max |x|,|y| 8830-8940 on seeds 1/2/5/12; I did not check the actual map bound).
- Endgame chases (seeds 1, 5, 2): late A-mode ships at more than 3500 su from the nearest enemy: 4.7% seed 1 (almost all in
  minute 9), 3.9% seed 5, 15.5% seed 2 (minutes 3-4); 5-7.5% of seed 1/5 records at |x| or |y| > 8500 (the enemy remnants sit at
  the edge). Seed 1 at 590 s: two enforcers 10000 su away; the cap was the cause (CAT lost 0.52, enemy 0.95).
  The same cap shows in n34 seed 1 and n20 vanilla. Not a v3 regression, but wasted time.
- Phase hulls (shade, harbingers, gremlin/grendel) are vanilla-flown: in seed 8 they deal 41 raw/s against 119 for A-mode v3 ships and
  take 29% (15.9k of 54.5k) of the seed's armor+hull loss. Planned for later, so noted only.

## What I could not determine
- Whether a given early retreat was needed (no counterfactual in the traces); the over-prediction factor (2.1x on overloads) is
  measured, its share of the retreat count is not.
- The planner's range / target is not traced; range quality is estimated from hit distances. A direct trace field would settle it.
- Why the arc-miss is higher (facing is the leading hypothesis; shield AI state, turn rate and flux limits were not isolated).
- The effect of the vanilla shield AI (shield off 24.0% vs 24.6% of contact time for CAT vs the enemy, equal).
- Blocked firing lines (no trace field).
- Seed-to-seed variance: one round per seed, so single seeds are noisy; the pooled numbers above are the better evidence.
