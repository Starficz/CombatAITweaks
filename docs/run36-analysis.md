# Run 36 analysis (2026-11-17)

Run `20261117-144146-n36-shields-windows`: run 34 settings plus `backOffShields=1 highFluxDefense=1`. Result 3 W / 3 L /
1 cap. Compared with run 34 (best, 4W/2L/1cap) and run 35 (phase/shieldless modelling only). Seven rounds per run, one
per seed: per-seed statements are anecdotal, pooled numbers are the useful ones. Scripts are in the session scratchpad
`r36/` (`common.py` loader/attribution, `q1.py`, `q1b.py`, `q2.py`, `q2b.py`, `q2c.py`, `q3.py`, `q4.py`). No game code touched.

## 0. Measurement rule (differs from the brief)

Damage on a ship that dies is cut at the ship's last `ship` record minus 0.4 s, applied identically to all runs. With the
"+0.05 s" rule, run 34/35 still carry death explosions (damage on CAT ships that later die, per round: 51.2k/69.6k at
+0.05, 33.5k/45.0k at -0.4, vs run 36 61.3k/58.6k). So +0.05 leaves about 18k (run 34) and 25k (run 35) of explosion in
CAT's total; run 36 only 2.7k. Net armor+hull per round, 7 seeds averaged, rule -0.4 s:

| run | CAT took | enemy took | CAT:enemy |
|---|---|---|---|
| 34 | 61.5k | 104.0k | 0.59 |
| 35 | 65.2k | 92.2k | 0.71 |
| 36 | **84.1k** | 90.0k | 0.93 |

(At +0.05 the figures are 79.2k/140.9k, 89.8k/110.9k, 86.8k/93.8k: the "76k/139k" in the brief matches this rule, which
flatters run 34's enemy damage and hurts its CAT damage in the same way. On the -0.4 rule run 36 is clearly worse than
run 34 on CAT damage, +37%, and enemy damage is -13%.)

## 1. backOffShields: effect on BACK_OFF

CAT ship-seconds per round (7-seed mean), shield-capable ships only (19 shieldless CAT ship-instances per run excluded for
the breakdown), BACK_OFF state, not venting:

| | run 34 | run 35 | run 36 |
|---|---|---|---|
| BACK_OFF ship-s/round (all ships) | 750 | 796 | 864 |
| shield on, all BACK_OFF ship-time | 54.8% | 65.3% | 57.7% |
| shield on, shield-capable ships (on / on+hf DROP) | 73.3% | 73.0% | 71.9% |
| shield off, no hf DROP ("other") | 22.5% | 22.4% | 20.2% |
| shield off by hf DROP window | 0 | 0 | 6.0% (+2.1% DROP with shield still on) |
| overloaded | 4.3% | 4.6% | 1.9% |
| BACK_OFF net dmg/round | 44.2k | 40.4k | 48.6k |
| dmg per BACK_OFF ship-s | 58.9 | 50.8 | 56.2 |
| dmg per ship-s, shield on / shield off other / overloaded | 19 / 110 / 416 | 25 / 106 / 214 | 24 / 134 / 169 |
| mean flux level in BACK_OFF | 0.30 | 0.38 | 0.29 |
| mean hard-flux level | 0.21 | 0.30 | 0.23 |

Findings (measured):
- The shield-on share in BACK_OFF did NOT rise (73% to 72% among shield-capable ships). 20% of BACK_OFF ship-time still has
  the shield down with no hf DROP, flux level mean 0.37 (median 0.29), not overloaded, not venting. These are short
  episodes (median 0.5 s, mean 0.76 s, 1279 episodes in run 36 vs 1042 in run 34), i.e. flicker rather than long gaps; 74% have
  system idle. Heavy contributors: enforcer 190 s, kite 79, sunder 63. The force-on code path (ShieldController line ~85)
  evidently is not winning against whatever turns the shield off, or `backingOff` is not true on those ticks. Not
  diagnosed from traces.
- Damage per BACK_OFF ship-second did not fall (58.9 / 50.8 / 56.2). Shield-off-other time is the expensive part
  (134 per s in run 36, 5.6x the shield-on rate).
- Overloads fell: CAT overload events per round 5.7 (34) / 8.1 (35) / 4.6 (36); BACK_OFF -> overload within 10 s of a
  BACK_OFF record: 7.0% in run 34 vs 3.4% in run 36 (2.1% on records without hf, 6.8% on records with hf). Damage taken while
  overloaded 19.9k / 14.1k / 4.5k per round. Overload deaths 23 / 31 / 18 (of 50 / 63 / 69 deaths). Cause cannot be split
  between the two switches (shield-up share did not move, so highFluxDefense/DROP/VENT choice is the likelier source).
- VENTING went the wrong way: VENT ship-s/round 276 / 265 / 251 (flat), but damage taken while venting 11.1k / 15.6k / 17.7k
  per round, 40 / 59 / 70 per vent-second (contact-only 50 / 89 / 104). Vent starts 107 / 108 / 105 per round (all ships, incl. brief
  vents).
- Total BACK_OFF damage is similar (44k vs 49k) but ADVANCE damage rose 2.3k to 12.4k (mostly seed 12, see 3.3).

## 2. highFluxDefense (hf)

`hf` is present on 7569 CAT records = 6.6% of CAT ship-time (1908 of 28745 ship-s); never on run 34/35 records. Counting
a run of consecutive same-choice records (gap <= 0.6 s) as an episode: 3457 episodes (ON 1533, DROP 1438, VENT 486), mean
duration 0.2-0.4 s. By state at start: ADVANCE 44%, BACK_OFF 53%. By seed: 5: 925, 1: 844, 2: 576, 6: 411, 12: 369, 4: 283, 8: 49.

### 2.1 Choice stability
Consecutive episodes of one ship less than 2 s apart: 2441, of which 1968 (81%) change choice. The choice flickers
ON / DROP / VENT roughly every 0.25-1 s. Typical doomed ship (omen, seed 8, last 10 s): all three forecast costs identical
(~2373 = its whole hull) and the pick alternates, shield toggling 1/0 each second. 411 episodes had all three costs
within 5% (>=1500): choice ON 219, VENT 101, DROP 91; 52% of those ships died within 20 s.
24% of DROP episodes (346 of 1438) had less than 5% forecast saving over ON, i.e. DROP chosen with no real gain.

### 2.2 Did the shield follow the windows?
Per hf record (0.25 s): DROP with a window starting now ("DROP_now", 1402 records): shield on in the same record 1.1%,
on at the next record 17.5% (the next plan's choice usually flips it). DROP with first window later: shield on 50.6%.
ON records: shield on 71.7% same record / 67.0% next (shield-capable and not, includes shieldless ships; ON is not a firm
guarantee either). VENT records: shield on 68%.
Over each DROP episode's 20 s: records inside the windows had the shield off 48.1% of the time (first window from t=0:
54.9%); records outside windows had it on 59.8%. Per-episode adherence <25% in 269, 25-75% in 822, >75% in 331 of 1422.
So windows are only partly executed, mostly because the plan is re-made every 0.25 s with a different choice (see 2.1),
not because the toggle fails (DROP_now 99% off immediately).

### 2.3 What happened afterwards (per episode, first record, 20 s after)

| choice | n | forecast of chosen option (mean/median) | actual cost over 20 s (armor + 3x hull; mean/median) | ratio mean | died <=20 s | overloaded within 10 s | vent started within 3 s |
|---|---|---|---|---|---|---|---|
| ON | 1533 | 5196 / 2375 | 2351 / 376 | 0.45 | 18.5% | 4.9% | 7.6% |
| DROP | 1438 | 3593 / 1069 | 2788 / 746 | 0.78 | 16.1% | 3.2% | 7.9% |
| VENT | 486 | 3513 / 1357 | 2829 / 1063 | 0.81 | 28.0% | 8.1% | 20.0% (5% already venting) |

- Forecast vs actual correlation is weak: ON 0.32, DROP 0.19, VENT 0.06. Sums: ON forecast 7.97M vs actual 3.60M,
  DROP 5.17M vs 4.01M, VENT 1.71M vs 1.38M.
- DROP episodes where the forecast promised at least 50% saving and ON cost was >= 1000 (439): forecast drop cost 1325,
  forecast ON 8730, actual 20 s cost 3364 (2.5x the forecast); 10% died. Winner's-curse pattern (min of noisy estimates);
  counterfactual ON cost is unobservable.
- Bins by forecast ON cost: <1000: n 1027, actual 1.6k, 13% die; 1k-5k: 1103, 1.8k, 29% die, overload 9%;
  5k-15k: 947, 3.7k, 20%; >=15k (ship-killing forecast): 380, 4.7k, 4% die, 0% overload. Forecasts at the 19000 cap
  (hull+armor wipeout) almost never happen: the forecast is cheaper or more pessimistic by 4x on the big end.
- VENT choice leads to an actual vent within 3 s only 20% of the time (the state machine owns venting; hf VENT does not
  command it), and those ships die 28% of the time within 20 s, highest of the three (VENT is chosen on higher-flux ships:
  mean flux level 0.41 vs 0.20).
- Overload within 10 s of an hf record: 4.9 / 3.2 / 8.1% for ON/DROP/VENT vs 2.1% on BACK_OFF records without hf and 7.0% on
  all BACK_OFF records in run 34. Overload warnings in the forecast are mostly NOT realized (3-8%).
- Ship-time cost: DROP-window shield-off BACK_OFF time is 42 s/round and took 7.3k dmg/round (175 per s, 201 in contact),
  15% of BACK_OFF damage in 6% of BACK_OFF time. Whether that was cheaper than keeping shields up cannot be determined
  from the traces.

## 3. The losses

Per seed (net armor+hull, deaths, end time):

| seed | run 34: CAT / enemy dmg, deaths CAT/enemy, end | run 36: CAT / enemy dmg, deaths CAT/enemy, end | CAT deaths before 120 s (34 / 36) |
|---|---|---|---|
| 1 | 92k / 145k, 10/14, 600 s (cap) | **149k / 135k, 15/13**, 593 s L | 1 / 4 |
| 2 | 94k / 47k, 11/10, 553 s L | 59k / 83k, 5/11, 463 s W | 3 / 1 |
| 4 | 47k / 107k, 7/13, 493 W | 35k / 96k, 3/13, 478 W | 2 / 0 |
| 5 | 28k / 113k, 3/17, 514 W | 70k / 93k, 13/15, 600 cap | 1 / 2 |
| 6 | 30k / 98k, 3/11, 256 W | 84k / 85k, 11/11, 514 W | 1 / 5 |
| 8 | **8.6k / 67k, 3/9, 300 W** | **58k / 32k, 9/7, 459 L** | 2 / 5 |
| 12 | 130k / 150k, 13/12, 555 L | 134k / 106k, 13/11, 414 L | 5 / 6 |

Run 36 improved seed 2 (W), but lost the margin everywhere else: seeds 5, 6, 8 were short wins in run 34 (CAT lost 3 or fewer,
at most 30k damage) and turned into losses of 9-13 ships.

### 3.1 Seed 8 (tritachyon, W 300 s in run 34, L 459 s in run 36: lost 10/10, killed 7)
Net per 60 s (CAT took / enemy took), CAT deaths:

| t | run 36 | CAT deaths (state at last record) |
|---|---|---|
| 0-60 | 9.4k / 1.7k | omen (BACK_OFF), shrike (BACK_OFF, was VENTING for 4 s) |
| 60-120 | 14.8k / 14.1k | harbinger, fury (BACK_OFF+OVL), shade (OVL) |
| 120-180 | 2.9k / 7.0k | omen (BACK_OFF) |
| 180-240 | 7.4k / 1.4k | |
| 240-300 | 13.3k / 7.4k | odyssey (BACK_OFF), harbinger |
| 300-420 | 3.6k / 0.3k | (stalemate: almost no damage either way) |
| 420-480 | 6.3k / 0.1k | fury (BACK_OFF+OVL) |

Run 34 for comparison: 3 CAT deaths total, 0 CAT deaths before 60 s, the first 60 s 3.7k / 5.8k, then 4.0k/10.2k and
enemy damage 17-20k per minute until the end.
Mechanism visible in run 36: the two earliest deaths are small hulls (omen 750 hp, shrike 2800 hp). Shrike moved to BACK_OFF
at 24 s at 20% flux, soft-vented at t=31.7 s with the enemy 400 units away and died within 4 s (hull 2742 to 3, -800/s)
while shield was off by VENTING. Omen reached BACK_OFF at 16 s with enemy 570 away, hf = ON/DROP/VENT alternating at equal
forecast cost 2373 (all-options-doomed), shield toggling between 1 and 0 each second, dead at 25 s. After 4 early losses CAT never
recovers; enemy survives with 10 of 10 minus 7 killed, hull 0.65. Sequence is traceable to opening losses, not to later overloads.
Is it the switches? The ships die in BACK_OFF with shield up/flickering or venting; the death of shrike is a vent decision
(unchanged by the new switches: ventGreedy/ventSafe path), the omen death is a "doomed" hf flicker with no effect on outcome.
Looks like opening-engagement noise (run 36 seed 8 enemy took 1.7k in 60 s vs 5.8k in run 34), not demonstrably the switches.

### 3.2 Seed 1 (hegemony, L 593 s: lost 16/16, killed 13; run 34 reached cap with lost 10, killed 14)
CAT took 48.5k in 60-120 s (run 34: 28.6k) with 3 BACK_OFF deaths (centurion, condor, centurion, two with shield down) and 3 more
in 180-300 s with OVL. Enemy damage per minute stays at 18-26k until 360 s, then collapses (2.9k, 0.6k, 2.0k at 420-600 s)
while CAT is already half dead; run 34 kept up 3-25k per minute. In run 36 seed 1 the CAT total damage taken
(149k) is 62% above run 34 (92k) with 5 more CAT deaths. Seed 1 had 844 hf episodes (second highest). CAT damage by
state: BACK_OFF 78.0k, VENT 43.8k (run 34: 55.1k, 9.6k), ADVANCE 5.6k. The VENT-state damage is the difference
(34k more): 3 CAT ships died VENTING (kite, gremlin, wolf) vs 1 in run 34. VENT damage rose in every seed with hf active.

### 3.3 Seed 12 (luddic_church, L both runs: run 34 555 s, run 36 414 s)
CAT 134k vs 130k, enemy 106k vs 150k, deaths 13/11 vs 13/12: slightly worse than run 34 on enemy damage, otherwise a
comparable loss. Notable: 49.4k of CAT's damage was taken by the Invictus (40k-hull, no shield recorded, st=ADVANCE
nearly the whole round, hp 40000 to 28000 over 330 s, finally died at 414 s); in run 34 this ship took 2.1k. This is a
capital carrier moving at 40 u/s inside enemy range in ADVANCE (1300-2200 units from the nearest enemy), unrelated to the two switches.
It inflates "ADVANCE damage" 2.3k to 12.4k overall (seed 12: 60.8k vs 3.2k). BACK_OFF deaths 9 in 13, 3 ADVANCE, 1 overloaded.

### 3.4 Is there a clear switch mechanism?
- Not for seed 8 and 12 (traced above: opening noise; Invictus positioning).
- Seed 1 shows a larger VENT-state damage increase (43.8k vs 9.6k) with hf active.
- Pooled across all 7 seeds VENT-state damage rose (11.1k / 15.6k / 17.7k per round) while overload damage fell
  (19.9k / 14.1k / 4.5k). Combined effect is net negative: CAT total damage +37%.
- Seeds 4 (3 lost vs 7) and 2 (5 lost vs 11) are good for run 36; seeds 1, 5, 6, 8 are bad: with 7 samples and chaotic
  divergence from the first contact, the seed-level swings (+-100% of damage) are larger than any single effect.

## 4. Deaths by state (CAT ships, state at the ship's last record)

| | run 34 | run 35 | run 36 |
|---|---|---|---|
| total CAT deaths (7 rounds) | 50 | 63 | 69 |
| BACK_OFF, not overloaded | 20 | 22 | 39 |
| BACK_OFF, overloaded | 23 | 31 | 17 |
| VENTING | 2 | 5 | 4 |
| ADVANCE | 2 | 1 | 5 |
| no state (carriers/phase/fallback) | 3 | 3 | 3 (+1 overloaded) |
| any overloaded at death | 23 | 31 | 18 |
| CAT overload events / round | 5.7 | 8.1 | 4.6 |
| enemy overload events / round | 11.3 | 11.6 | 9.9 |
| enemy deaths / round | 12.3 | 11.4 | 11.6 |
| CAT deaths / round | 7.1 | 8.9 | 9.9 |

Overload deaths dropped by a quarter, but plain BACK_OFF deaths almost doubled: ships now die in BACK_OFF with a
working shield and no overload (39 vs 20), i.e. shield-up/hf made overload deaths into ordinary deaths. The total CAT deaths per round rose from 7.1 to 9.9,
enemy deaths per round stayed at 11.6. Death shield-down: most BACK_OFF deaths at last record have the shield off.

## 5. Other observations
- The hf plan cost forecast over-predicts ON-cost 2x on average, and its minimum-selection means chosen DROP windows
  realize 2.5x the forecast when the promised saving is large.
- CAT's net-trade ratio went 0.59 to 0.93; enemy damage taken does fall in run 35/36 (104k to 92k/90k) alongside CAT
  taking more: in the opening and BACK_OFF fights CAT now trades about evenly.
- Enemy overload events per round went down (11.3 to 9.9), enemy overload damage (23.7k vs 37.0k per round): the enemy is
  being overloaded less, a guess is fewer CAT ships alive to overload them (not measured).
- 411 of 3457 episodes are "everything equal and the ship is dead anyway" (52% die within 20 s): hf flickering on
  doomed ships wastes toggles but cost nothing measurable.
- Seed 5 (cap, 600 s): lost 13 / killed 15, hf episodes 925 (the most), CAT dmg 70k vs 93k: balanced slugfest.

## Conclusions / suggested next steps

Measured facts:
1. Run 36 is worse than run 34 on the clean rule: CAT takes 84k vs 61.5k per round (+37%), enemy takes 90k vs 104k
   (-13%), CAT deaths 69 vs 50. Results 3W/3L/1cap vs 4W/2L/1cap.
2. backOffShields shows no effect: shield-on share of shield-capable BACK_OFF ship-time stayed 72-73%; 20% of it is
   still shield-down flicker (0.5 s episodes) with no overload and no hf DROP.
3. highFluxDefense fired on 6.6% of ship-time; its choice flips 81% of the time between consecutive plans <2 s apart;
   windows are followed only ~48-55%; forecast vs actual correlation 0.06-0.32; overload warnings realize in 3-8% of cases.
4. Overload count (-20% vs 34) and overload damage (-77%) improved; VENT-state damage (+60%) and BACK_OFF plain deaths
   (+95%) and ADVANCE damage (+10k, seed 12 Invictus) worsened.
5. Seed 8 and 12 failures do not trace to the switches; seed 1 loses 34k extra damage in the VENT state.

Guesses (not tested):
- The oscillating hf choice (ON/DROP/VENT with near-equal costs) should be damped: hysteresis (hold the chosen window plan for
  >= 1-2 s) or only DROP when the saving beats ON by a margin (e.g. >= 30%) and the forecast is not "everything doomed".
- Window cost forecast is over-optimistic for DROP (winner's curse): add a safety factor or require a bigger gap.
- Investigate why the forced shield-on in BACK_OFF leaves 20% shield-down flicker (compare `backingOff` argument on those
  ticks against the state in the trace; the vanilla AI may be toggling the shield off every frame between CAT's calls).
- Test the switches separately (backOffShields alone; highFluxDefense alone with hysteresis) before drawing conclusions
  about which one hurts VENT-state damage.
- Handle capitals/carriers (Invictus) so they stay out of the line of fire in ADVANCE (the 49k damage in seed 12).
- Run 34 stays the baseline to beat; seeds are noisy enough (7 rounds) that a 2-3 seed swing is not a signal.
