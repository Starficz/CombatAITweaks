# Fire gap report: where the vanilla sim's extra damage comes from

2026-11-17. Data: run 31 (`tune-runs/20261117-103403-n31-pd-firecount`, 7 mirrors, 764 snapshots), model
`v-oracle-all` (every ship and module on its real recorded path), window 1–10 s after each snapshot. Shooters on
the vanilla side unless stated; the CAT side shows the same pattern (§1).

## Summary

The excess is a **missile** problem. Guns in the sim land *less* than in reality.

Per vanilla-side shooter window (1–10 s):

| | sim | real | sim − real |
|---|---|---|---|
| Missile damage launched in the window | 1265 | 354 | +911 |
| Missile damage landed on ships | 1079 | 113 | **+966** |
| Gun (non-beam projectile) damage fired | 409 | 956 | −547 |
| Gun damage landed on ships | 346 | 515 | **−169** |
| System damage with no recorded shot (Tempest) | 75 | 0 | +75 |
| All landed | 1501 | 628 | +873 |

Ranked causes of the +873 landed (sizes in landed raw damage per window; §4 has the method and confidence):

| # | Cause | Size | Share | Measured or estimated |
|---|---|---|---|---|
| 1 | Missiles launched far too often: every ready missile weapon fires at once, and keeps firing every cooldown until its ammo is gone. Harpoon 10–20× the real rate, Hammer 17×, Locust 9×, Reaper 2.5×, Annihilator 2× | ≈ +830 | 95% | launch rates measured; landed split estimated |
| 1a | of which: the first second after the snapshot (716 missile damage launched vs about 40 real) | ≈ +460 | 53% | measured (landing of first-second shots) |
| 1b | of which: over-launching through the window (1265 vs 354) | ≈ +370 | 42% | estimated (Shapley split with #2) |
| 2 | Missiles that launch land too often: 69% of launched damage vs 31% (guided) and 29% (rockets/torpedoes) in reality | ≈ +140 | 16% | fates measured; split estimated |
| 3 | Guns fire too little once the ship's flux is above 0.2 | −178 | −20% | measured |
| 4 | The Tempest's damage system (`systemThreat`) lands about 460 per Independent window; its drones really land about 12 | +75 | 9% | measured (Independent only) |
| 5 | Fire at ships already dead in reality (their path is held still after death) | ≈ +40 | ≈ 5% (overlaps 1–2) | measured |

There is a second error after the fire gap, in hull lost: the defences turn raw damage into hull 1.4–2.1× too
harshly.
- With missiles switched off and guns free, raw landed matches reality (815 vs 817), but hull lost is 154 vs 73.
- With missiles off only, hull lost is 86 vs 73.

So fixing fire alone leaves hull loss high (§5).

The fire volume ratio (1.28× on these windows; the runner's 1.33×) hides two opposite errors: missiles 3.6×
too much, guns 0.43×. The landing share (90% vs 48%) is 28 points first-second missiles landing inside the window,
4.5 points Tempest system hits that were never counted as fired, and the rest a missile/gun mix the sim gets wrong
(§3).

## Method

**Sim side.** A pure audit hook (`sim/FireAudit.kt`, null everywhere except the runner) records every shot of a
`VanillaSim` run: shooter, weapon index, target, mount-to-target distance, on-target flag, spread hit chance, and its
fate (landed, landed while the target's shield was up, missed the lead point, shot down by PD, expired, still
flying). It also records per shooter and step the flux level, overload or vent, landed damage split into missiles and
guns, landing from shots fired before the window, and landed damage per target. `REPLAY_AUDIT=<dir>` makes the
runner write `ships.csv`, `weapons.csv` (mode, damage type, size matched from `VanillaInfo`, ammo, flux, etc.),
`shots.csv` (window shots by shooter, weapon, target and 100-unit distance bin, with fates) and `persec.csv`.

**Real side.** From the trace part files:
- fired: `fire` records (each covers the second before it), centred on the sim's second;
- landed: `hit` records with `src` = shooter, every delivery except `B`;
- **missile launches** from `msl` records: launch time `t − ft`, damage per spec = median raw of the missile's `M`
  hits. Coverage check: 100% of `M` hit damage belongs to missiles that have `msl` records. MIRV parents
  (`type_1_lrm`, `hydra`, `type_1_mirv`, `sabot_srm`) are left out, as in the fire record. Canister flak (54 per
  window, lands 0) is kept apart;
- real gun fire = fire record − missile launches (a lower bound: see trace issue 1 in §7);
- missile fates per missile id:
  - "hit": it has an `M` hit;
  - "expired": its last record has `ft ≥ mft − 0.3`;
  - "vanished early": otherwise (PD, flares, fighters, collisions), with "had taken damage" as a PD hint.

**Windows.** A ship's window is counted when it has trace records at `t0` and `t0 + 10`, as in the runner. There are
8177 vanilla-side windows; 1492 of them are the harness's utility ships (`ox`), which never fire. Per-window numbers
below average over all 8177, so for combat ships alone multiply by 1.22; ratios and shares don't change.

The runner's own table averages only cells where the sim fired at all (3095 vs 2330). That leaves out about 4% of
real fire from ships the sim never fires with, which is why it shows 1.33× and these tables 1.28×. Both have the
same sim total.

**Scripts** (scratchpad, temporary): `py/extract.py` (trace → pickles), `py/build.py` (joins sim CSVs and trace per
shooter-second), and the analyses `py/a1.py`–`py/a8.py`.

## 1. Totals, guns vs missiles

Vanilla-side shooters, per window:

| | missiles fired sim / real | missiles landed sim / real | guns fired sim / real | guns landed sim / real | other landed sim |
|---|---|---|---|---|---|
| all | 1265 / 354 | 1079 / 113 | 409 / 956 | 346 / 515 | 75 |

CAT-side shooters (5350 windows) show the same pattern:

| | missiles fired sim / real | missiles landed sim / real | guns fired sim / real | guns landed sim / real | other landed sim |
|---|---|---|---|---|---|
| all | 1787 / 592 | 1455 / 163 | 644 / 1383 | 485 / 737 | 122 |

In the sim, 76% of fired damage is missiles; in reality 27%.

## 2. Fire volume

### 2.1 By second: the snapshot alpha strike

Sim fire per vanilla window, per second after the snapshot (fG guided, fR unguided missiles/rockets, fP guns, fD PD
guns):

| second | 0 | 1 | 2 | 3 | 4 | 5 | 6 | 7 | 8 | 9 |
|---|---|---|---|---|---|---|---|---|---|---|
| sim fG | 529 | 154 | 134 | 131 | 106 | 74 | 55 | 50 | 47 | 81 |
| sim fR | 187 | 67 | 61 | 46 | 50 | 39 | 51 | 41 | 40 | 40 |
| sim guns | 53 | 39 | 45 | 42 | 46 | 46 | 45 | 48 | 47 | 49 |
| real missiles | – | 40 | 41 | 39 | 36 | 39 | 42 | 40 | 41 | 36 |
| real guns | – | 104 | 104 | 94 | 113 | 110 | 110 | 104 | 100 | 116 |

- Real fire is flat: the snapshot is a random moment.
- The sim launches 716 missile damage in its first second: every missile weapon that is ready with ammo fires at
  once.
- It then launches about 3× the real rate, falling as ammo runs out. Spikes recur at seconds 9, 14 and 18 (cooldowns
  and reloads).
- 468 of the sim's 1501 landed per window come from shots fired in that first second, before the counted window.

### 2.2 By faction and hull

| faction | sim fired | real fired | ratio | share of the excess fire |
|---|---|---|---|---|
| Hegemony | 589 | 312 | 1.89 | 76% |
| Diktat | 236 | 108 | 2.19 | 35% |
| Tri-Tachyon | 98 | 74 | 1.32 | 7% |
| Persean | 161 | 139 | 1.16 | 6% |
| Independent | 131 | 141 | 0.92 | −3% |
| pirates | 146 | 161 | 0.90 | −4% |
| Luddic Church | 314 | 373 | 0.84 | −16% |

| shooter hull | sim fired | real fired | ratio |
|---|---|---|---|
| frigate | 364 | 189 | 1.92 |
| destroyer | 505 | 379 | 1.33 |
| cruiser | 388 | 331 | 1.17 |
| capital | 418 | 411 | 1.02 |

The faction ratios are net values. Every faction over-launches missiles and under-fires guns (§1 table by faction):

| faction | missiles fired sim / real | missiles landed sim / real | guns fired sim / real | guns landed sim / real |
|---|---|---|---|---|
| Hegemony | 440 / 83 | 437 / 34 | 148 / 230 | 130 / 104 |
| Luddic Church | 229 / 62 | 212 / 20 | 84 / 311 | 73 / 126 |
| Diktat | 209 / 30 | 220 / 10 | 28 / 78 | 24 / 75 |
| Persean | 140 / 88 | 2 / 3 | 21 / 51 | 18 / 33 |
| pirates | 93 / 38 | 100 / 22 | 53 / 123 | 46 / 91 |
| Independent | 107 / 37 | 72 / 19 | 24 / 105 | 19 / 37 |
| Tri-Tachyon | 47 / 16 | 37 / 6 | 51 / 58 | 36 / 49 |

### 2.3 By weapon: which missiles

Per window of that faction's vanilla ships. Sim weapons are identified by type, size, range and damage; real ones by
spec.

| faction | weapon (sim ≈ real spec) | sim launches / fired / landed | real launches / fired / landed |
|---|---|---|---|
| Hegemony | Harpoon (guided HE small, ~2400 range, 750–850) | 1.4 / 1070 / 710 | 0.07 / 54 / 26 |
| Hegemony | Annihilator (unguided HE 207) | 0.78 / 166 / 148 | 0.49 / 102 / 17 |
| Hegemony | Reaper (unguided HE 4133–4333) | 0.07 / 339 / 339 | 0.03 / 131 / 64 |
| Luddic Church | Hammer (unguided HE 1625) | 0.53 / 854 / 854 | 0.03 / 49 / 28 |
| Luddic Church | Annihilator | 1.79 / 370 / 364 | 0.80 / 166 / 25 |
| Luddic Church | Pilum (guided frag 500–517, MIRV 1) | ≈0.5 / ≈285 / ≈50 | 0.43 / 224 / 83 |
| Diktat | Locust (guided frag large 207) | 11.0 / 2269 / 2231 | 1.24 / 256 / 81 |
| Diktat | Harpoon | 0.89 / 717 / 518 | 0.09 / 75 / 45 |
| Persean | Hydra (MIRV 6) | ≈0.17 / ≈600 / ≈47 | 0.88 warheads / 442 / 13 |
| Persean | DEMs (Gazer, Dragon, Gorgon) | ≈0.5 / ≈520 / 0* | 0.23 / 317 / 4* |
| Tri-Tachyon | guided kinetic large 100 (Squall?) | 1.11 / 111 / 106 | squall 0.30 / 74 / 34 |

\* DEM payloads are beams, left out of "landed" on both sides.

- The big over-launchers are limited-ammo, flux-free missiles: Harpoon, Hammer, Reaper and Locust. That is exactly the
  class vanilla's `AutofireManagerV2` treats differently (`shields.md` §5.2):
  - `conserveAmmo` groups use the **inverted** threshold: they fire only when flux is above it;
  - STRIKE limited-ammo groups are not eligible for autofire at all: the ship AI fires them by hand;
  - missile-heavy groups are off.
- `FireDiscipline.toggle` instead enables every zero-flux weapon while flux < 0.95 (`Autofire.kt:152`). For missiles
  that means always.
- The sim shows no fighter-skip for ammo missiles either, but missiles only ever target ships in the sim.

### 2.4 By flux level (real shooter flux)

| real flux | missiles fired sim / real | guns fired sim / real | guns landed sim / real |
|---|---|---|---|
| 0.0–0.2 | 746 / 193 | 243 / 436 | 179 / 171 |
| 0.2–0.4 | 118 / 47 | 74 / 178 | 67 / 118 |
| 0.4–0.6 | 118 / 45 | 43 / 132 | 50 / 86 |
| 0.6–0.8 | 127 / 41 | 31 / 102 | 30 / 69 |
| 0.8–1.0 | 156 / 28 | 18 / 108 | 20 / 72 |

- **Missiles.**
  - Per shooter-second, the real launch rate rises about 2.5× from flux < 0.2 to flux 0.2–0.6. The inverted rule shows
    in the data, though it isn't a hard gate (manual fire).
  - The sim's rate is 2.5× the real one at low flux and about 4.5× at 0.8–1.0: the sim keeps launching at high flux.
- **Guns.**
  - At flux < 0.2 the sim lands as much gun damage as reality (179 vs 171).
  - Above 0.2 it lands 167 vs 345: the whole gun deficit (−178) is in ships under flux pressure.
  - Vanilla keeps guns on there through hard-flux mode (budget share 2.0 while shields hold the flux), the
    flux-slope term (−5 × slope, and "keep on while flux is falling") and burst protection. The sim's discipline
    (base 0.2 threshold, budget 0.5 × net) switches them off (`shields.md` §8.3, items 3–6).
  - The sim's flux isn't the cause: its flux bias is −0.04 at +10 s.

### 2.5 Range, fighters, vent and overload

Nearest enemy ship's surface distance over the shooter's max range:

| distance / max range | missiles fired sim / real | guns fired sim / real | guns landed sim / real |
|---|---|---|---|
| < 0.5 | 359 / 115 | 151 / 385 | 139 / 233 |
| 0.5–0.8 | 588 / 177 | 145 / 295 | 113 / 178 |
| 0.8–1.0 | 280 / 53 | 88 / 164 | 66 / 76 |
| 1.0–1.2 | 25 / 7 | 6 / 71 | 10 / 19 |
| > 1.2 | 14 / 3 | 18 / 40 | 18 / 9 |

- The missile excess is at mid range (0.5–1.0 of max range), where long-range missiles become usable.
- Real guns also fire beyond ship range (71 + 40 per window, landing 28): at fighters, missiles, or at range + effR.

Enemy fighters within the shooter's max range:

| | guns fired sim / real | guns landed sim / real | real gun landing share |
|---|---|---|---|
| no fighters, ship in range | 264 / 486 | 212 / 347 | 71% |
| fighters near, ship in range | 120 / 358 | 105 / 140 | 39% |
| fighters near, no ship in range | 3 / 57 | 4 / 3 | 5% |
| neither | 22 / 54 | 25 / 26 | 48% |

- With enemy fighters near, real gun landing drops 32 points, and 57 per window is pure anti-fighter fire.
- About 170 per window of real gun fire goes to fighters (measured as the drop; includes fighters screening shots).
- The sim fires none of this. It explains part of the real gun-fire surplus, not the sim's over-landing.

Vent and overload:

| | sim fired | real fired | sim landed | real landed |
|---|---|---|---|---|
| sim up, real venting or overloaded | 29 | 6 | 27 | 5 |
| sim venting or overloaded, real up | 12 | 57 | 131 | 20 |

The sim vents at other times than reality (+23 fire one way, −45 the other). Net fire effect ≈ −22 per window:
**not a cause**. The 131 landed while the sim is down is missiles launched earlier.

### 2.6 Accounting checks

- **Window alignment**: the runner's real window `(t0+1, t0+10]` of fire records and a window centred on the sim's
  seconds give the same real fire (1309 vs 1310 per window). No bias.
- **MIRVs** are counted the same on both sides: warheads, not parents.
  - Exception, a sim bug: unguided MIRV weapons (Sabot, "unguided kinetic mirv5") count 5 warheads as fired but land
    one warhead's damage as one projectile hit. Landing is about 10% of fired; small, about 20 per window.
  - Their projectile submunitions in guided MIRVs carry `sourceId = IN_FLIGHT`, so `landedBy` doesn't credit them
    to the shooter (the audit does).
- **Real fire undercount**: some real ships land more gun damage than their fire records show.
  - Examples: Harbinger 15346 landed vs 15063 fired; Diktat Eagles, Sunders and Executors land 96–100% of fire.
  - Likely cause: point-blank projectiles that spawn and hit inside one frame never appear in
    `engine.projectiles` when `recordFire` runs.
  - So real gun fire (956) is a lower bound. The landed numbers (hit records) are unaffected and are what this report
    ranks by.

## 3. Landing share (90% vs 48%)

### 3.1 Decomposition

Sim landed in the window 1501 per window, against 1674 fired in it:

| part | landed | points of the 90% |
|---|---|---|
| from shots fired in the first second (before the window) | 468 | 28 |
| system hits never counted as fired (Tempest 74, Omen 1) | 75 | 4.5 |
| from shots fired in the window, landing in it | 958 | 57 |

Shots fired in the window, eventual fate (to +20 s):

| sim | fired | off target | spread loss | lead miss | PD | expired | landed | landed share | on shield |
|---|---|---|---|---|---|---|---|---|---|
| guided missiles | 832 | 0% | 0% | 0% | 22% | 0% | 510 | 61% | 62% |
| unguided missiles, rockets, torpedoes | 434 | 2% | 0% | 0% | 0% | 0% | 365 | 84% | 72% |
| ballistic guns | 326 | 1% | 5% | 6% | 0% | 0% | 285 | 88% | 59% |
| energy guns | 60 | 1% | 0% | 24% | 0% | 0% | 45 | 75% | 70% |
| PD guns | 23 | 1% | 0% | 5% | 0% | 0% | 22 | 93% | 71% |
| all | 1674 | 1% | 1% | 2% | 11% | 0% | 1227 | 73% | 65% |

Real: missiles 113 / 354 = 32%; guns 515 / 956 ≤ 54% (fire is a lower bound); all 48%.

### 3.2 Missiles: why they land

Real missile fates, damage-weighted, vanilla shooters:

| | launched / window | hit a ship | expired | vanished early | had taken damage |
|---|---|---|---|---|---|
| guided | 254 | 31% | 14% | 55% | 50% |
| unguided (Annihilator, Reaper, Hammer) | 100 | 29% | 36% | 34% | 37% |

Per spec:
- annihilator 15–30% hit, about 50% expired;
- Reaper 44%, Hammer 58%;
- Harpoon 22–60%; Pilum second stage 17–86%;
- Locust 31%; hydra warheads 3%; Breach 80%.

In the sim:
- **Rockets and torpedoes never miss.** Unguided missiles are fired as projectiles with `Delivery.MISSILE`:
  - only the spread chance applies;
  - `leadMiss` only applies to `Delivery.PROJECTILE` (`VanillaSim` landing loop);
  - PD never engages them.

  Annihilator lands 96%, Hammer and Reaper 100%. Reality: 15–58%, with 36% of unguided damage flying to the end of
  its life.
- **Guided missiles**: PD kills 22% of the sim's guided damage, but 55% of real guided damage vanishes early (PD,
  flares, fighters, collisions with other missiles). The Locust is the extreme case: the sim lands 98%, PD takes 2%;
  reality lands 32%.
- Missiles hit shields more in the sim. Cruisers' shields take 87% of sim missile damage vs 52% real.

### 3.3 Guns

Gun landed by target class, vanilla shooters, per window:

| target | sim fired / landed (shield share) | real landed (shield share) |
|---|---|---|
| frigate | 128 / 92 (61%) | 99 (65%) |
| destroyer | 148 / 138 (64%) | 196 (63%) |
| cruiser | 69 / 63 (64%) | 126 (53%) |
| capital | 64 / 59 (49%) | 94 (34%) |

- The sim's gun deficit is against destroyers, cruisers and capitals. Against frigates it's about even.
- Gun landing by mount-to-target distance has the same shape in the sim as real hits by centre distance (most at
  400–1200).
- Lead miss and spread cost the sim's ballistic guns 11% and energy guns 24%.

### 3.4 The `gunnery.md` §9 hypotheses, tested

| §9 item | test | result |
|---|---|---|
| 1 fire accounting | flak explosions and MIRV parents are out of the trace since run 31; sim counts warheads | fixed. New issues: point-blank undercount (lower bound on real gun fire), unguided-MIRV sim bug (~20/window) |
| 2 fire at non-ships | real guns with fighters near land 39% vs 71%; 57/window of fire with only fighters in range | real, about 170/window of real gun fire, but it lowers *real* landing, not sim landing. PD gun fire at missiles is in real gun fire too (not separable) |
| 3 missiles that don't land | real fates above | **large**: real 31% / 29% hit vs sim 61% / 84% |
| 4 lead and dodging, hull ellipse | sim shield-down share of gun hits 36–51% vs real 35–66% by class; frigate landing penalty similar | **no sign of over-landing on shield-down targets for guns**; small for guns, which already under-land |
| 5 shots blocked | not separable from item 2 with these records | – |
| 6 overkill | sim damage on ships really dead at that time | 2.8% of vanilla shooters' sim landed (≈ 42/window), 5.5% for CAT shooters |
| 7 phased targets | not measured | – |
| 8 fade | not measured | – |

## 4. Ranked causes

Landed raw per vanilla window, total excess +873.

1. **Missile launch decisions (≈ +830, 95%)**, measured at the launch level.
   - **First-second alpha:** the first-second shots land 468 inside the window, ≈ 460 of it missiles. Real fire
     at that moment is about 40 missiles + 100 guns per second, steady.
   - **Steady over-launch:** inside the window the sim launches 1265 vs 354. The landed effect is ≈ +370, from a
     Shapley split with cause 2 over in-window missile shots: in-window landing 619 of 1265 (49%) vs real 113 of 354
     (32%).
   - **Root cause:** `FireDiscipline` treats flux-free weapons as always on, so limited-ammo missiles fire whenever a
     ship is in range and arc, from the first step.
2. **Missile hit model (≈ +140, 16%)**, fates measured, split estimated. Rockets and torpedoes can't miss, PD is the
   only way a guided missile fails, and PD kills too little (22% vs 55% vanished). After cause 1 is fixed this
   becomes the main remaining missile error: at real launch volume, the sim's 69% eventual landing share would still
   put missile landing at about 2.2× real.
3. **Gun under-fire at flux ≥ 0.2 (−178, −20%)**, measured. A discipline that is too strict for guns. It currently
   hides part of cause 1, and fixing cause 1 alone would leave the sim *under*-predicting gun damage.
4. **Tempest damage system (+75, 9%; Independent only)**, measured. `SystemThreat` lands about 460 per Independent
   window; the real Terminator drones land about 12. The real drone hits are credited to the drone, so they are
   outside the shooter's count anyway.
5. **Overkill on really-dead ships (≈ +42, overlaps 1–2)**, measured. In the oracle, a ship that died keeps its last
   position and keeps absorbing fire while the sim thinks it's alive. This is mostly an oracle artifact; the
   in-game forecast has no real death times.

Not causes (measured): window alignment; vent and overload timing (net −22 fire); fire at fighters (the sim never
fires at them; reality does, which lowers *real* landing only); hull ellipse and lead for guns.

Beyond landed damage: **the defences convert raw into hull 1.4–2.1× too harshly** (measured by the experiments in
§5). This is separate from the fire gap. It is why hull lost stays at about 2× real even when raw landed is matched,
so it is the next audit after the fire fixes.

## 5. Experiments

Runner-only switches (`VanillaSimParams.fireMissiles`, `fireDiscipline`, both default true, used only by the runner
models `v-oracle-all-nomsl`, `-nodisc`, `-nomsl-nodisc`). Run on the same code as the baseline row. Vanilla ships,
+10 s (CAT ships in brackets):

| model | hull lost, forecast / real | raw landed on them, forecast / real | hull per raw, forecast / real | overloaded by then, forecast / real |
|---|---|---|---|---|
| `v-oracle-all` | 192 / 73 (197 / 89) | 1526 / 817 (1892 / 924) | 0.126 / 0.089 | 2.2% / 1.8% |
| no missiles | 86 / 73 (75 / 89) | 535 / 817 (614 / 924) | 0.161 / 0.089 | 2.1% / 1.8% |
| no fire discipline | 287 / 73 (299 / 89) | 1711 / 817 (2098 / 924) | 0.168 / 0.089 | 5.2% / 1.8% |
| no missiles, no discipline | 154 / 73 (140 / 89) | 815 / 817 (949 / 924) | 0.189 / 0.089 | 5.1% / 1.8% |

The runner's "as shooter" columns aren't comparable across these rows: they average only over cells where the sim
fired.

- **Missiles carry most of the hull excess.** Taking every missile out brings hull lost from 192 to 86 (real 73).
  That is an upper bound for cause 1 + 2: a correct model still lands about 113 real missile damage.
- **Guns are held back.** With missiles out and guns free, raw landed matches reality (815 vs 817). The right gun
  discipline lies between the current one and none, as §2.4 shows.
- **The defences convert raw damage into hull 1.4–2.1× too harshly.**
  - With raw landed matched (815 vs 817), hull lost is still 154 vs 73.
  - With missiles out (guns only, kinetic-heavy, shields up 59–70% of the time), 0.161 hull per raw vs the real
    0.089. Reality includes HE missiles, so its own ratio would be *higher* for the same mix.
  - Part of the free-gun rows is overloads (5% vs 1.8%), but the missile-free row with discipline has no overload
    excess and still 1.8×.
  - This is a separate error in the damage-taking model (shield up or down, armor, hit location), shared with the
    in-game forecast. The plan's earlier "≈ 1.4× in the defences" is the same effect.

## 6. Recommended fixes, in order

1. **Missile discipline** (`Autofire.kt` `FireDiscipline`, `Volley`):
   - **Don't treat limited-ammo flux-free weapons as "cost 0, always on".** Implement `AutofireManagerV2`'s
     `conserveAmmo` inverted threshold: on only while flux > thr, off below thr − 0.1.
   - **Eligibility:** STRIKE limited-ammo groups (Reaper, Hammer, Atropos) never autofire; groups where ammo-limited
     missiles (≤ 20 ammo) outweigh the rest are off.
   - **Manual fire:** the ship AI's own missile use (`AttackAIModule`) isn't decoded. Until it is, calibrate it to the
     measured real launch rates per spec and per engaged ship (§2.3). For example: Harpoon ≈ 0.07–0.09 launches and
     Reaper ≈ 0.03 per 9 s window; Hammer ≈ 0.03; Locust ≈ 1.2 per Diktat window, not 11.
   - **Snapshot start:** a weapon that is ready at the snapshot must not launch just because it is ready. That falls
     out of the rule above; check the first-second fire after the change (target: flat, about 40 per second).
2. **Gun discipline at flux ≥ 0.2** (`FireDiscipline`, `shields.md` §8.3):
   - hard-flux mode (share 2.0 while flux ≈ hard flux and shields or phase are up, plus the 33% free-flux pass);
   - the flux-slope term (−5 × slope; keep firing while flux falls);
   - burst protection;
   - group order instead of cheapest-first.

   Do this together with fix 1: alone, fix 1 turns the +873 into roughly a −100 to −200 under-prediction.
3. **Missile hit model** (`FireControl.shoot`, `Missiles.kt`):
   - unguided missiles get the lead-point miss (Delivery MISSILE included) and an expiry when the target has moved;
   - PD must also engage rockets;
   - guided missiles need more attrition: flares, fighters as screens, and PD that sees all missiles, not only those
     aimed at the PD ship (`MissileSim` gives each target only its own PD).

   Target fates: guided ≈ 31% hit, unguided ≈ 29%.
4. **Defence conversion audit** (after 1–3): with raw landed matched, hull lost is still 2× real (§5).
   - Compare per hit: shield up or down at impact, armor cell, and hull taken.
   - Use the trace's `hit` + `dmg` pairs (same time and target) against the sim's `DefenseResolver` outcome for the
     same hits.
   - Suspects: shield-up time (the sim's shield AI); armor reduction and minimum-armor floor; hit location (the sim
     spreads hits by bearing, reality concentrates them).
5. **Tempest system threat:** cap the Terminator drones' damage (or model the drones as fighters). Check the other
   `systemThreat` users against `E` and `O` hits.
6. **Small ones:**
   - fly unguided-MIRV submunitions (Sabot);
   - credit MIRV projectile submunitions to their shooter;
   - in the runner, stop targeting ships after their real death time (runner only).
7. **Guns, later:** fire at fighters when no ship target is in range or arc, and PD fire at missiles counted as
   fired. That fixes the fire-volume comparison, not hull loss.

## 7. Trace records that would settle the estimates

1. **`proj` record at spawn**, for every new projectile and missile:
   - shooter, `weapon.id`, slot, spec id, damage;
   - the autofire target from `ship.getWeaponGroupFor(w).getAutofirePlugin(w)`: ship, fighter, missile, or none
     (manual).

   Also count projectiles first seen at hit time: in `modifyDamageTaken`, a `DamagingProjectileAPI` not yet in
   `counted` adds its damage to the shooter's fire. That fixes the point-blank undercount. This settles per-weapon
   fire volume, fire spent on fighters and missiles, and manual vs autofire missiles.
2. **`mend` record when a missile is removed:**
   - id, and why: hit ship, hit fighter, hit missile, killed (hp ≤ 0, by whom), expired or faded, flare-seduced;
   - plus missiles far from CAT ships: `msl` is only written within 3000 of a CAT ship, every 0.25 s.

   This settles the missile fate split, which is now inferred.
3. **`grp` record each second per AI ship:**
   - each weapon group's autofire on or off;
   - the selected (manual) group;
   - ammo per missile weapon;
   - `AutofireManagerV2`'s threshold and slope if reachable.

   This settles fixes 1 and 2 directly.
4. **Hits on fighters:** attach the same damage listener to fighters (or log projectile removal with what it hit).
   This settles fighter screening (`gunnery.md` §9.2 and §9.5).
5. **System damage credited to the mothership:** Terminator drones' missiles, and EMP arcs (`E`) with their source
   when it can be found. This settles cause 4 for all systems.

## 8. Code changed (instrumentation only)

- `sim/FireAudit.kt` (new): the per-shot audit.
- `sim/FireControl.kt`: `var audit: FireAudit?` (null in the game) and one `audit?.shot(...)` per shot or launch in
  `shoot`. `firedBy` is unchanged.
- `sim/Missiles.kt`: `var audit: FireAudit?`; `audit?.…` calls on missile hits, DEM payload hits, MIRV children and
  submunitions, PD kills and expiry.
- `sim/VanillaSim.kt`:
  - constructor param `audit: FireAudit? = null`, passed to sinks and missile sims;
  - `audit?.leadMiss` and `audit?.landed`;
  - per-step flux and down state when auditing;
  - experiment switches `VanillaSimParams.fireMissiles` and `fireDiscipline` (default true: no effect).
- `tools/replay/Replay.kt`:
  - `AuditWriter` (CSV output) under `REPLAY_AUDIT=<dir>` (model `REPLAY_AUDIT_MODEL`, default `v-oracle-all`);
  - three experiment models.

No game behaviour changed; the runner reproduces run 31 exactly (3095 / 2330, 2780 / 1141, hull 192 / 73). Unit tests:
472 ok.
