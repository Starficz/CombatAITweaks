# Run 34 analysis (2026-11-17)

Run `20261117-124455-n34-shipmsl-spacing-greedygate`, compared with run 33 (`...114922-n33-combined`, spacing off,
greedy vents ungated) and where noted run 31. Settings: fleetPlan=2 horizon=20 fleetVanilla=1 advanceSpacing=1
ventGreedy=1 (gate). Seven rounds, one per seed, so every per-seed statement is anecdotal; the pooled numbers are the
useful ones. Scripts are in the session scratchpad (`n34.py` loader with pickle cache, `tl.py`, `deaths.py`,
`episodes.py`, `finalbo.py`, `spacing.py`, `forecast.py`, `shoff*.py`, `ovl2.py`, `fireeff.py`, ...); no game code was
touched.

## 0. A measurement problem first: death explosions

Every ship that dies receives a burst of `O`-delivery hits and `dmg` records in its last 0.4 s: its own death
explosion (22 of 22 deaths in seed 2 have it, mean 8.2k raw; hits tagged `O` on ships that do not die within 1 s total
only about 1.5k raw per seed). These are counted in `armor+hull taken` by `battle_stats.py` and the flight recorder,
on both sides, and they are about half of the total.

armor+hull taken per round, 7 seeds averaged:

| | CAT net | CAT explosion | enemy net | enemy explosion |
|---|---|---|---|---|
| run 34 | **61.5k** | 68.4k | **104.0k** | 137.2k |
| run 33 | 86.8k | 90.8k | 93.7k | 122.6k |

- The headline 122k / 222k are therefore ~half artifact. The real improvement is CAT -29% (87k to 61k), enemy +11%.
  Net trade CAT:enemy 0.59 (run 33: 0.93).
- Anything in `battle_stats` split by state (the "BACK_OFF 80% of damage", "overloaded 37%") is inflated, because a
  ship that dies overloaded or backing off gets its explosion booked to that state. Corrected shares of CAT's 61.5k
  below (section 1).
- All numbers below exclude `dmg` records within 0.4 s of a ship's last record and all `O` hits.
- Fix: drop them in `FlightRecorder`/`TraceRecorder` (skip damage to a ship with hull <= 0, or tag it).

## 1. The losses and the time cap

### 1.1 What CAT's damage looks like overall (run 34, per round, net)

| CAT state at the hit | armor+hull | share | contact ship-s | per ship-s |
|---|---|---|---|---|
| ADVANCE | 2.3k | 4% | 2049 | 1.1 |
| BACK_OFF | 34.3k | **56%** | 668 | 51 |
| VENTING (any vent) | 11.1k | 18% | 212 | 52 |
| overloaded | 10.0k | 16% | 15 | 676 |
| no CAT state (phase/carriers) | 3.8k | 6% | 171 | 22 |

Run 33 for reference: BACK_OFF 27.0k, **vent 42.8k** (the ungated greedy vents), overload 5.3k, ADVANCE 6.7k. So the
gate removed 31.7k of vent damage per round (-74%), and BACK_OFF and overload damage went up (34.3k, 10.0k): CAT now
survives more ships long enough to die backing off.

CAT fires as much as vanilla: raw damage fired per contact ship-second (enemy within 1500) ADVANCE 280, BACK_OFF 307,
vent 89, vanilla 294. No fire-volume deficit; the difference is in what arrives, and in who gets killed.

### 1.2 Seed 2 (Persean League, lost, 554 s, CAT 12/12 dead, enemy 10 of 12 dead, 2 enemy ships alive at 0.68 hull)

Net armor+hull per 60 s and deaths (explosions excluded; `-` = no CAT state, enemy; `+OVL` overloaded at its last
record):

| t (s) | CAT took | enemy took | CAT deaths | enemy deaths |
|---|---|---|---|---|
| 0-60 | 11.7k | 8.1k | | brawler, brawler |
| 60-120 | 13.5k | 2.6k | brawler(BACK+OVL), brawler(BACK), monitor(BACK) | sunder |
| 120-180 | 5.2k | 14.4k | brawler(BACK+OVL), sunder(BACK+OVL), sunder(BACK+OVL) | |
| 180-240 | 8.4k | 6.5k | | brawler, sunder |
| 240-300 | 7.3k | 2.6k | hammerhead(BACK+OVL), falcon(BACK+OVL) | |
| 300-360 | 10.9k | 1.4k | sunder(BACK+OVL), gryphon(BACK+OVL) | hammerhead |
| 360-420 | 0 | 8.0k | | hammerhead, sunder, monitor |
| 420-600 | 1.5k, 13.2k, 22.0k | 1.2k, 1.8k, 0.2k | hammerhead(BACK) | gryphon |

- **The fight was lost between 60 and 150 s**: CAT lost 6 of 12 (all frigates/destroyers: 3 brawlers, monitor, 2
  sunders) while the enemy lost 1. Net damage in 60-120 s was 13.5k against 2.6k. By 150 s it was 6 v 9.
- **8 of 12 CAT deaths were overloaded at the last record** (12 CAT overloads in the round, 8 died in them; run 33: 6
  and 3). Enemy: 9 overloads, 7 died.
- **Shields blocked less for CAT here than for the enemy**: projectile raw taken CAT 141k (67% shielded), enemy 162k
  (84% shielded). In the other six seeds CAT's shielded share was equal or higher than the enemy's (seed 1: 62% v 39%,
  seed 5: 74% v 41%). Seed 2 is the only seed where the enemy shields better.
- Delivery (raw, CAT took / enemy took): projectiles 141k / 162k, DEM 28k / 22k, beams 20k / 18k, missiles 3k / 10k. The
  DEM/beam parts are symmetric; the gap is shield efficiency on projectiles (about 47k unshielded for CAT, 26k for the
  enemy) and the early frigate losses.
- The last CAT ship (pegasus, 17000 hp) fought 1 v 2-4 for 190 s and took 35k net in the last 120 s.
- States 60-180 s: ADVANCE 72-79%, BACK_OFF 12-27%, vent 6-18%; median nearest-enemy distance both sides about
  1700 u. The fleets stood off at about 1700 and lost ships one at a time.

### 1.3 Seed 12 (Luddic Church, lost, 566 s, CAT 14/14 dead, enemy 12 of 14 dead at 0.97 hull)

| t (s) | CAT took | enemy took | CAT deaths | enemy deaths |
|---|---|---|---|---|
| 0-60 | 9.1k | 29.5k | buffalo2(ADVANCE), buffalo2(BACK) | 4 buffalo2, cerberus |
| 60-120 | 26.4k | 23.3k | hound, buffalo2, manticore(BACK+OVL) | hound, buffalo2, eradicator |
| 120-180 | 11.9k | 22.7k | cerberus, lasher(OVL), shepherd(OVL), eradicator(OVL) | vanguard |
| 180-300 | 22.8k | 21.4k | vanguard | lasher, manticore |
| 300-420 | 9.0k | 14.2k | buffalo2, buffalo2 | eradicator |
| 420-600 | 51.2k | 39.2k | eradicator | |

- **It was an even fight that CAT lost in the last duel.** Net taken CAT 130k, enemy 150k. It was 7 v 7 at 120 s,
  5 v 5 at 160 s, 5 v 3 at 260 s (CAT ahead), then CAT lost 3 more ships in 300-440 s for 1 enemy, and from 440 s it
  was CAT's invictus (40000 hp) against the enemy's invictus + shepherd; the CAT invictus died with the enemy one at 4360
  hp.
- All CAT ships had `pers=aggressive`; 9 of 13 deaths were backing off without an overload, 2 overloaded.
- Raw shielded share is low for both sides (CAT 24%, enemy 13%): Luddic hulls (buffalo2, hound, lasher...) mostly have no
  shield, so it is an armor/hull exchange. CAT's raw delivered (797k) beat the enemy's (703k) and the landed/fired
  ratio is higher (0.57 v 0.44); damage fired per ship-second was lower (497 v 633).
- The plan's `doomed` share was the highest of the seven rounds (0.156, others 0.01-0.06): the doom check sent many
  ships back early, in a fight where trade was even.
- This is close to a coin flip (final enemy ship at 4360 hp). Do not read a mechanism into it beyond "no edge".

### 1.4 Seed 1 (Hegemony, time cap at 600 s, CAT 7/16 alive 0.55 hull, enemy 4/16 alive 0.90 hull)

| t (s) | CAT took | enemy took | CAT deaths | enemy deaths |
|---|---|---|---|---|
| 60-120 | 28.6k | 39.2k | enforcer(BACK+OVL) | gremlin, mora, condor |
| 120-180 | 13.8k | 8.8k | kite, enforcer, condor (all BACK+OVL) | lasher |
| 180-300 | 19.4k | 30.5k | centurion(VENT) | 2 enforcers |
| 300-420 | 15.0k | 36.4k | gremlin, lasher, enforcer | 5 |
| 420-600 | 13.5k | 23.6k | wolf, grendel | grendel, 2 centurions |

- CAT won the damage race (net 92k v 145k; raw landed 971k v 650k) and led 6-8 ships to 3-5 for the last 250 s.
- **The cap is a mop-up problem.** From 420 s on, CAT's 6-8 ships sat at about 1500-1800 u from an enemy legion (18000 hp,
  full), two centurions and a wolf. In the last 100 s the enemy legion lost only 9k hp. The ADVANCE ships had mean speed
  57 u/s (legion 39), `mr` (weapon reach) 740-1500 against target distance 1250-1700, and `mv` was "ADVANCE (no
  option)" throughout: CAT hands over to vanilla's standoff. 25-57% of ship-time in 420-480 s was VANILLA_FALLBACK at
  4-7k from the enemy.
- Mop-up (enemy <= 3 ships alive) lasted, run 34 (run 33): seed 4 190 s (41), seed 5 135 s (70), seed 8 157 s (no phase),
  seed 6 100 s (no phase), seed 12 311 s (69), seed 2 156 s. Total 1112 s of the 3284 s of battle time (34%) at about 20-95
  u/s closing, median nearest-enemy distance 1500-2100. Wins are slow: run 34's four wins took 300/256/494/514 s.

## 2. CAT deaths

51 CAT ships died (47 with a CAT state; 3 ships with no CAT state: gremlin and grendel in seed 1, harbinger in seed 8, 1
of the 51 excluded for end-of-round reasons). Per seed: 12:13, 2:12, 1:10, 4:7, 5:3, 6:3, 8:3. Per delivery in the last
10 s (raw, unshielded part only is in section 3): projectiles dominate (about 70%), missiles about 25%, beams/DEM small
except seed 2.

### 2.1 Grouping by where the last 10 s of armor+hull came from

| cause | n | notes |
|---|---|---|
| backing off, not overloaded | 27 (53%) | 21 had a single shooter; ships already low (median 0.42 hp at -10 s); mean 1.2k armor+hull in the last 10 s, so slow bleeding |
| overloaded | 11 (22%) | median 0.86 hp at -10 s, overloaded 0-9 s before death, mean 3.3k in last 10 s; 6 of 11 had an overload forecast at -5 s |
| mixed or negligible damage | 6 (12%) | dies at the very end of a stretch (final alpha lands in the last 0.4 s, which is excluded) |
| no CAT state | 3 | gremlin/grendel/harbinger |
| venting | 2 (1 greedy) | centurion s1, omen s8 |
| advancing | 2 | wolf (seed 1, 1.2k from missiles), buffalo2 (seed 12) |

Almost every death (95%) is in BACK_OFF or VENTING; ADVANCE deaths are exceptional. At the first time hull fell below
75%, 29 of 47 were in BACK_OFF (no overload), 7 in BACK_OFF overloaded, 8 venting.

### 2.2 The fatal retreat (last non-ADVANCE stretch before death, 47 ships)

- Median length **9 s** (p25 5, p75 19); 11 stretches were >= 20 s (up to 73 s).
- Hull at the start of the stretch: **21 ships >= 0.8** (healthy), 7 between 0.5 and 0.8, **19 < 0.5**.
- Healthy group (21): median 12.6 s to death, 14 had an overload in the stretch, 5 vented, mean 1.7 enemies within
  1500, 4.2k armor+hull taken, 8 of them lived through retreats of >= 20 s (mule 68 s, gryphon 73 s, shrike 73 s,
  eradicator 59 s...). Plan reason at entry (1 s before): overload 5, ok 8, hull 4, armor 4.
- Hurt group (19): median 6.3 s, mean 548 armor+hull: small hulls (sunder, buffalo2, hammerhead, brawler, omen) finishing
  off what the earlier fight began. Likely unavoidable.
- Over all 47: **one enemy ship delivered >= 10% of the unshielded raw in 29 deaths, two in 7, three or more in 4**
  (median top-shooter share of unshielded raw 100%). **Retreating ships are killed by 1-2 shooters, not swarmed.**
  Mean enemies within 1500 at the start 1.3, at death 1.3, median nearest-enemy distance 1050 / 1083: the retreat does
  not open the range.
- In the stretches (non-overloaded, non-venting records) the shield was **off 34% of the time** (see 3.2); 27 of 47 had
  an overload inside the stretch, 7 a vent.
- Plan reason at 5 s before death (48 ships with a CAT state): `falling` 25, `doomed:...` 11, `ok` 6, `overload` 3, `hull` 2,
  `armor` 1 (`falling` is the sticky "already falling back"). Forecast overload at -5 s: 20 of 48. Forecast hull loss >= 40% of hp at 10 s before death: 53% of the plan
  rows, >= 80%: 48%. Cases with plan reason `ok` at entry (16 of 47) are surprises.

### 2.3 Overloads (40 CAT overload events, 7 seeds; run 33: 35)

- 37 of 40 began in BACK_OFF, 3 in states with no CAT state; none while advancing or venting. **23 of 40 (58%) ended in
  death** (run 33: 13 of 35). Mean 4.2 s. Enemy: 79 overloads, 43 deaths in them.
- Foreseen: 20 of 40 had a forecast overload (0-8 s) in the plan 3 s earlier, 14 had one 8 s earlier. Half are
  surprises at 3 s.
- Overload is how most CAT ships end, not how most ships suffer: 15 contact ship-s per round overloaded, but 16% of
  net damage and 11 of 47 causes.

### 2.4 Back-off episodes (what BACK_OFF is)

2495 episodes (356 per round): **80% last < 3 s, median 0.5 s** (1564 episodes <= 1 s, 3.0k armor+hull in total),
2084 end in ADVANCE, 359 in VENTING, 44 in death. These flickers are cheap in damage but are a constant
ADVANCE/BACK_OFF flip (about one flip per 9 ship-seconds of advance) that vanilla's maneuvers react to.
- Trigger text (`mv`): `BACK_OFF ovl Ns` 722 episodes **158k armor+hull inside them (54% of the 291k that fall in
  episodes)**, `BACK_OFF hull` 626 (92k), `BACK_OFF cost flux` 717 (20k), `ADVANCE(fleet) ovl` 73 (16k).
- 44 episodes >= 15 s carry 97.5k (33%) and kill 10 ships.
- Forecast overloads from BACK_OFF ships materialised in 22% of cases (309 of 1386 at +10 s), so most `ovl` back-offs are
  "overload avoided or never coming". There is no way to see which from the trace.

## 3. Where backing off hurts

### 3.1 Damage by delivery (raw, seven seeds)

| side | projectiles | missiles | beams | DEM | shielded |
|---|---|---|---|---|---|
| CAT took | 2.04M | 524k | 40k (+ seed 2) | 28k | 24-75% by seed |
| enemy took | 2.85M | 690k | 56k | 22k | 13-77% by seed |

Per seed shielded share, CAT v enemy: s1 59/40, s2 62/77, s4 70/47, s5 75/43, s6 70/47, s8 75/50, s12 24/13. CAT
shields better than vanilla in 6 of 7 seeds, by a wide margin where vanilla ships stay in the fight; seed 2 is the
exception.

### 3.2 Shield off while backing off

Shield-owning hulls in BACK_OFF, not overloaded or venting (run 34, 7 rounds):

| shield | ship-s | armor+hull | per ship-s | shield damage taken |
|---|---|---|---|---|
| on | 2854 | 55.9k | 19.6 | 1.08M |
| **off** | 876 | **97.1k** | **111** | 8k |

- Vanilla's own ships: shield on 14.9/ship-s, off 35.1/ship-s.
- 204 of those off ship-s are CAT's own shield flicker (`shd`): **1 armor+hull damage in total**. The flicker works.
- The other **672 ship-s are vanilla's shield AI dropping the shield: 97.1k armor+hull, 145 per ship-s**. By interval
  start: flux >= 0.8: 216 intervals, 252 ship-s, **65.5k (260/ship-s)**; flux 0.5-0.8: 115 intervals, 24.5k; flux < 0.5:
  598 intervals, 7.3k (20/ship-s, harmless). Interval lengths: 627 under 0.6 s (22k), 182 of 0.6-1.5 s (25k), 80 of
  1.5-3 s (28k), 31 of 3-6 s (19k), 9 of 6-12 s (2k).
- Interpretation (consistent with `docs/vanilla-ai/shields.md` §2: `fluxConserve` drops the shield at free flux < 20%;
  an omni shield is dropped when the desired facing is out of the active arc): ships backing off at high flux have their
  shield dropped by vanilla and keep being shot. **97.1k / 7 = 13.9k per round = 23% of all CAT net damage; 9.4k of it
  at flux >= 0.8.**
- Shieldless hulls (11 of CAT's 47 deaths; seed 12 mostly) take 66 armor+hull per ship-s backing off against 2.8
  advancing.

## 4. Advance spacing

### 4.1 How often each reason fires

ADVANCE records only (the trace field `sp` is also present on records in other states; see the stale-label note):

| reason | records | share of ADVANCE | episodes | median episode | total |
|---|---|---|---|---|---|
| ally in the path | 13687 | 19.4% | 538 | 3.5 s | 4230 s |
| too close and closing | 6023 | 8.5% | 1288 | 0.25 s | 2338 s |
| in an ally's line of fire | 2369 | 3.4% | 257 | 2.5 s | 1285 s |
| wreck in the path | 1816 | 2.6% | 67 | 4.5 s | 520 s |
| any | 23895 | **33.8%** | 2150 | 1.0 s (mean 3.9, p90 9.2) | |

- **Stale label**: the caller's 33.5k records (ally 18.0k, too close 8.7k, line 4.5k, wreck 2.3k) include 9.6k in other
  states (VANILLA_FALLBACK 5292, BACK_OFF 2982, VENTING 1324). `advanceSpacing()` is only called in ADVANCE
  (MoveController:359), so those are labels that stay in the custom data after the state changes (trace cosmetic; the
  strafe stops). Clear the key when the state leaves ADVANCE.
- 571 of 2150 episodes change reason inside (ally X then ally Y, or ally in path then too close).

### 4.2 Does it help?

Geometric measure from the traces for both runs (hull collision radii from the `.ship` files):

| | run 33 (off) | run 34 (on) |
|---|---|---|
| ADVANCE records with an ally on the line to the target (+50) | 30.5% | 23.9% |
| ADVANCE records too close and closing (ally radii + 150) | 13.3% | 8.3% |
| ally pairs overlapping (distance < sum of radii), pair-s per round | 38 (0.20%) | **10 (0.05%)** |
| ally pairs within +150 | 2.30% | 1.76% |
| `O` (collision etc.) raw on CAT per round, excl. death explosions | 13.1k | **7.4k** |
| friendly-fire raw per round (CAT on CAT) | 2.2k | **1.6k** (vanilla's 7.5k) |
| CAT landed / fired raw, mean of seeds | 0.646 | 0.667 |

Collisions down 3.7x, `O` damage down 44%, friendly fire down 30%. Landed/fired is a coarse measure of blocked shots
and moves +0.02.

### 4.3 Does it cost?

- **Closing speed toward the target** (ADVANCE ships whose target is an enemy; positive = closing). With spacing
  reason v without, same run 34: far (>1500) 67.6 v 69.1, mid (1000-1500) 58.9 v 65.3, near (<1000) 67.0 v 69.4. Run 33
  for comparison: 62.8, 56.6, 58.3. Run 34's overall closing rate is not worse than run 33; the within-run 6 u/s gap in
  the mid band is the only visible cost. Mean speed with reason is 12-15% lower (89 v 102 far), because rule 1 blocks
  forward thrust.
- **Long episodes**: 204 episodes >= 10 s, **5000 ship-s total = 28% of all ADVANCE ship-s**. Only 8 of them moved
  less than 300 u (106 ship-s), so ships are not stuck, they are strafing along a long track. 12 of the top 25 end with
  the target farther away than at the start (e.g. condor 134 s, target 403 to 8246 u; venture 115 s, 3031 to 7343):
  these are mop-up chases in seeds 4 and 5 where 8-16 CAT ships chase 1-3 enemies and "too close to sunder" / "ally in the
  path" fires for 100+ s. In those two seeds the spacing share of ADVANCE time in the mop-up is 28-39%.
- Rule 2 fires whenever any ally lies within radius + 50 of the straight line to the target at any distance: 19% of
  advance time. With more ships than enemies (mop-up) every ship is "in the path" of another.
- No evidence of oscillation within an episode beyond the reason changes above; no evidence of fleet separation
  (ADVANCE speeds with and without reason both 40-120 u/s).

Net: spacing does what it was built for (collisions, friendly fire) with no visible price in closing speed. Its
biggest effect on the result is probably zero or slightly positive; wins were not slower than in run 33 for a spacing
reason (the mop-up length comes from standoff, see 1.4).

## 5. Forecast accuracy in game (CAT ships, plan records, snapshot time vs what followed)

Per plan-ship row (every plan batch, every CAT ship; hull and armor in points, 0.25 s steps, "actual" = net, explosions
excluded). Run 34 (run 33 in brackets):

| state at plan | +5 s hull fc / actual | +10 s hull fc / actual | +20 s hull fc / actual |
|---|---|---|---|
| ALL | 65.6 / 38.6 (62.5 / 70.0) | 135.8 / 77.4 (127.2 / 140.2) | 312.7 / 151.7 (292.7 / 278.8) |
| ADVANCE | 1.7 / 7.8 (1.6 / 22.0) | 19.8 / 30.8 (20.4 / 70.1) | 107.1 / 81.8 (101.3 / 176.5) |
| BACK_OFF | 248.5 / 151.6 (191.8 / 193.3) | 444.5 / 261.4 (347.9 / 355.3) | 757 / 416 (592 / 558) |
| VENT | 45 / 32 (176 / 205) | 136 / 52 (283 / 260) | 648 / 211 (801 / 540) |
| overloaded | 1040 / 721 (366 / 386) | 1148 / 1192 (391 / 549) | 1315 / 1482 (559 / 632) |

- **Forecast is unchanged between runs; the world changed.** Run 33's aggregate forecast was about right (62 v 70 at +5);
  in run 34 the real damage halved (fewer, shorter vents; more kills) and the forecast now **overstates by 1.7-2.1x**.
  Armor is under-forecast by 1.5-1.8x in both runs (fc 20 v 30 at +5 s; 36 v 61 at +10).
- ADVANCE ships take **4.5x** the forecast hull loss at +5 s (13.7x in run 33): the forecast sees a quiet advance and a
  ship that then gets shot. BACK_OFF is over-forecast (+64% at +5 s, run 33 +-0).
- **Calibration by forecast bin** (+10 s): forecast 0: actual 32.2 hull, 0.7% die; 1-50: actual 105; 50-200: fc 110, actual
  244; 200-500: fc 329 / actual 252; 500-1500: fc 916 / actual 315; >=1500: fc 3618 / actual 1036. The high forecast bins
  overstate 3-3.5x, partly because CAT reacts to them (75% of rows with forecast >= 80% of hp survived the window). The low
  bins understate 2-4x.
- Deaths foreseen: of rows where the ship died within 10 s (913 rows, about 37 deaths), forecast loss >= 80% of hp in
  48% (run 33: 29%), forecast overload in the window in 30% (run 33: 14%). Better than run 33. A forecast of >= 80% hp
  loss is wrong 74% of the time (ship survives), as in run 33.
- **Overload forecast at +10 s** (0 <= ov <= 10): positive in 1988 rows, right in 342 (17%; run 33: 13%); missed 366
  (excluding ships already overloaded, whose `ov` is -1): recall 48% (run 33: 19%).
- Flux: mean error forecast minus real is small (+0.00 at 5 s, +0.02 at 10 s, +0.05 at 20 s); +0.15 / +0.47 in overload.
- **Positions**: median error of the planned own path 279 u at +5 s and 618 u at +10 s (run 33: 273 / 605). A
  constant-velocity extrapolation of the current ship does better than the plan:

| state | +5 s plan / const-vel / stay | +10 s plan / const-vel / stay |
|---|---|---|
| ADVANCE | 300 / **185** / 406 | 640 / **505** / 703 |
| BACK_OFF | 250 / 213 / 403 | 641 / 607 / 680 |
| VENT | **214** / 254 / 270 | **578** / 792 / 523 |
| overloaded | **58** / 73 / 224 | **263** / 372 / 340 |

  Run 33 had the same shape (ADVANCE +5 s 272 / 173 / 368). The vanilla sim's own-ship motion for advancing ships is
  worse than coasting; this fits the earlier note that vanilla ships over-pursue.

## 6. What to fix next, ranked

Impacts are estimated from the numbers above (per round, net armor+hull = 61.5k taken, 104k dealt), not simulated.

1. **Fix the damage statistic** (exclude hits and `dmg` on a ship in its last 0.4 s / at hull <= 0; maybe record
   `hl` remaining). Zero game impact, but every tuning decision based on "armor+hull taken", per-state shares and
   the overload share is distorted: half the number is explosion. Do first, re-derive run 31-33 numbers.
2. **Shield-off while backing off at high flux** (13.9k/round = 23% of CAT's net damage; 9.4k at flux >= 0.8). The
   candidates: (a) start BACK_OFF or the vent earlier so the ship leaves flux 0.8; (b) in back-off, set
   `KEEP_SHIELDS_ON` / clear `fluxConserve` (a drop only helps if no shot arrives in 2-3 s, the shield-hit prediction
   already exists, `ShieldController`) when the plan shows incoming fire; (c) reduce the `BACK_OFF ovl` trigger's hard
   flux exposure. Halving this: about -5 to -7k/round (-10%) and fewer overload deaths (23 of 40 overloads end in
   death). Verify first which shield AI path produces the 672 off ship-s (vanilla `fluxConserve` v misaligned omni v
   `oO0O` hard-flux drop); the trace has only `sh`, add `shr` (reason) for vanilla-owned drops if it can be read.
3. **Retreats do not open the range and the retreater is chased by one ship.** 47 deaths, 29 with a single shooter, 21
   started the final retreat healthy (>= 0.8 hull), median 12.6 s to die; nearest enemy 1050 at entry, 1083 at death.
   Either don't retreat early (when the forecast is `ok`/overload only; the fight at full hull is worth more than a
   retreat that the pursuer wins) or retreat toward the fleet (allies shoot the pursuer: `RetreatField` already
   considers allies; check why it fails for 1-2 pursuers). Expected: up to 21 ships x partial credit; a 5-10% fewer
   deaths is plausible (2-5 ships over 7 rounds), no way to estimate better.
4. **Mop-up and standoff**: 1112 s of mop-up (34% of battle time) at 20-95 u/s closing; seed 1 reached the cap with 6 ships against 3-4
   enemies, 6/7 other rounds won/lost. When the enemy has <= 3 ships or CAT outnumbers 2:1 and the plan has no
   forecast damage, ADVANCE should close to 0.8 x the shortest weapon range of the group (CAT currently returns "no
   option" and leaves vanilla's standoff). Expected: finish the time cap (seed 1: +1 win per 7 rounds, i.e.
   +14% win rate here), 100-190 s shorter wins, also fewer rounds that end in mop-up deaths.
5. **Overload prediction at 3 s before** (50% of CAT overloads are surprises; ADVANCE-state forecasts under-state
   hull loss 4.5x at +5 s). The weak spot is the vanilla-model damage on new shooters/missile launches (greedy-vent
   analysis: 18% of raw from new launches). Candidate: add a floor for forecast hull loss per target class
   (e.g. +X per enemy within weapon range + reach of fleet), or feed actual last-5-s damage rate into the plan as a
   prior. Expected: modest (better vent/escape timing), maybe -3% damage.
6. **Own-ship position model for ADVANCE** (plan 300 u error at +5 s v 185 for coasting). Blend the vanilla-sim path
   with a constant-velocity extrapolation for the first 5 s (or fix over-pursuit), as the commit plan's damage
   timing depends on it. Expected: better ADVANCE forecasts; the effect on results is small and indirect.
7. **Advance spacing**: keep. Small changes: only apply rule 2 for allies within about 600 u (it fires for allies
   1500+ away, 19% of ADVANCE time and 5000 ship-s in 204 long episodes), skip rule 2 when CAT outnumbers the enemy and
   the target is at the stall range (mop-up), reset the label when the state leaves ADVANCE. Expected: a few percent of
   closing speed in mop-up; collisions/friendly fire gains stay.
8. **BACK_OFF/ADVANCE flicker** (1564 back-off episodes <= 1 s): add 1 s hysteresis (stay in ADVANCE unless a
   trigger persists 0.5 s, or stay in BACK_OFF 1.5 s once chosen). The flickers cost only 3k armor+hull in total, so
   expected effect is small and mostly on path smoothness.
9. **Keep the vent gate** (vent damage 42.8k to 11.1k/round; vents 153 greedy + 549 rule). The remaining 11.1k (18% of
   damage) is 212 ship-s at 52/ship-s, the same per-second rate as BACK_OFF, so vents are no longer a special loss.

## Summary

Run 34's gain is real but smaller than the headline: about half of "armor+hull taken" is the dying ship's own death
explosion; net, CAT took 61.5k per round (run 33: 86.8k) and dealt 104k (93.7k). The greedy-vent gate cut vent
damage from 42.8k to 11.1k per round. Seed 2 was lost in 60-150 s (6 CAT frigates/destroyers against 1 enemy, 8 of 12
deaths overloaded; CAT's shields blocked 67% of projectiles against the enemy's 84%); seed 12 was an even fight lost in
the final invictus duel; seed 1 (time cap) was won on damage but 6-8 CAT ships stood off at 1500-1700 u from a legion
for 150 s. Of 51 CAT deaths 95% happen in BACK_OFF or venting; 21 of 47 started their final retreat at >= 80% hull,
29 were killed by a single enemy shooter, nearest-enemy distance does not grow during the retreat. Shield-off while
backing off (vanilla dropping it at flux >= 0.8) takes 13.9k per round, 23% of CAT's net damage. Advance spacing fires
on 34% of advance time, cuts ally collisions 3.7x and friendly fire 30%, costs no measurable closing speed, but
produces 204 episodes >= 10 s in mop-up chases. The in-game forecast overstates hull loss 1.7-2x (run 33: 1.0x),
under-forecasts ADVANCE ships 4.5x at 5 s, forecasts 48% of overloads, and its own-ship path is worse than
constant-velocity extrapolation in ADVANCE (300 v 185 u at 5 s). Next: fix the statistic, shield-off at high flux in
back-off, retreat that fails against one chaser, mop-up closing.
