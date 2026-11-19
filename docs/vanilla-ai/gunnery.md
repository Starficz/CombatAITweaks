# Vanilla gunnery: spread, autofire aim, targets, and why shots miss (implementable spec)

Source: starsector-knowledge skill (`C:\Users\starf\.claude\skills\starsector-knowledge`), game **0.98.5a-RC4**
(the user runs RC7; relocate by grep if line numbers drift). Everything citing `obf/` is a **translation of
obfuscated code**. Obfuscated identifiers appear only so the citation can be found; never put them in mod code.
Paths are skill paths (`obf/...` = `com.fs.starfarer...` with the prefix stripped; `api/...` = `com.fs.starfarer.api...`).

Legend: **[V]** verified by reading the code. **[I]** inferred (meaning of an obfuscated member deduced from use).
**[?]** not decoded / not verified. **[E]** estimate (numbers from reasoning or a toy Monte Carlo, not from a trace).

Classes involved (real names where they exist):
- Autofire AI: `com.fs.starfarer.combat.ai.P implements AutofireAIPlugin` (`obf/combat/ai/P.java`). One per weapon.
- Lead, effective radius, line-of-fire helpers: `com.fs.starfarer.combat.ai.N` (`obf/combat/ai/N.java`).
- Projectile weapon: `com.fs.starfarer.combat.entities.ship.A.J` (`obf/combat/entities/ship/A/J.java`).
- Spread ("recoil") tracker: `com.fs.starfarer.combat.entities.ship.trackers.J` (`obf/combat/entities/ship/trackers/J.java`).
- Fire-cycle tracker: `trackers.OoOO…` (on disk `obf/combat/entities/ship/trackers/_c87.java`) over the state
  machine `trackers.return` (`.../trackers/return.java`); states enum `trackers.E` (`.../trackers/E.java`).
- Turret facing: `trackers.super` (`.../trackers/super.java`).
- Projectiles: `BallisticProjectile` (`obf/combat/entities/BallisticProjectile.java`), range/fade tracker
  `entities.OoOO…` (on disk `obf/combat/entities/_c82.java`), `ProximityFuseAI` (`obf/combat/ai/ProximityFuseAI.java`).
- Group driver: `com.fs.starfarer.combat.systems.WeaponGroup` (`obf/combat/systems/WeaponGroup.java`).

---

## 1. Weapon spread [V]

Spec values (`data/weapons/weapon_data.csv` columns `min spread`, `max spread`, `spread/shot`,
`spread decay/sec`; **blank = 0**, loader `obf/loading/WeaponSpreadsheetLoader.java:131-134`). The `.wpn` files
have no weapon-spread keys (their `"spread"` is muzzle-flash spread).

Tracker built per weapon with `(min, max, buildup, decay, isTurret, shipStats)` (`ship/A/J.java:175-177`).
Translation of `trackers/J.java`:

```
constructor (:17-28):
    if hardpoint (not turret): max *= 0.5; min *= 0.5
    spread = 0                     // field default; raised to the floor on the first idle frame
    offset = 0

onShot()  (:61-81)   // called for every projectile (see "offset timing" below)
    perShot = recoilPerShotMult × (SMALL weapon ? recoilPerShotMultSmallWeaponsOnly : 1)
    spread += buildup × perShot × (hardpoint ? 0.5 : 1)
    spread  = min(spread, max × maxRecoilMult)
    offset  = uniform(-spread/2, +spread/2)          // Math.random() * spread - spread/2

advance(dt, idle) (:30-43)   // called every frame from the weapon advance, ship/A/J.java:823
    if idle:
        spread -= decay × dt × recoilDecayMult
        spread  = max(spread, min × maxRecoilMult)
        if |offset| > spread/2: offset = sign(offset) × spread/2
```

- **Distribution: uniform** across the full cone `[-spread/2, +spread/2]`, in degrees, added to the barrel angle
  (`ship/A/J.java:317`: shot angle = turret angle + offset + barrel angle offset).
- **Offset timing**: `fireProjectile` reads the stored offset first (`ship/A/J.java:317`, `:325`, `:331`) and only then
  fires the shot, whose `onShot()` (`:376`) adds buildup and draws a new offset. So shot N flies with the offset drawn
  at shot N-1 (clamped by any decay since); the very first shot of a fresh weapon flies dead straight. LINKED
  barrels with `separateRecoilForLinkedBarrels` and DUAL-type barrels re-read it between barrels (`:324-333`).
- **Decay only while the weapon is IDLE** (`advance(dt, state == IDLE)`, `ship/A/J.java:804`, `:823`). States from
  the cycle tracker (`trackers/E.java`; meaning from `_c87.java:135-144`, `return.java:25-69`) [I for the names]:
  `Õ00000` = IDLE, `Ò00000` = CHARGEUP, `Ó00000` = ACTIVE (shot fired), `String` = COOLDOWN (refire delay /
  burst delay). No decay during chargeup, the burst or the cooldown. A weapon held on the trigger passes through
  IDLE only at the end of the frame in which its cooldown ends, i.e. **one frame of decay per cycle**.
  Consequence: **under sustained autofire, spread sits at `max × maxRecoilMult`** after `max/buildup` shots
  (heavy mauler 5 shots, heavy AC 6, light AC 4, chaingun 20). It only falls back during real pauses.
- Hardpoints: min, max and buildup all halved.
- Modifiers: `MaxRecoilMult`, `RecoilPerShotMult`, `RecoilPerShotMultSmallWeaponsOnly`, `RecoilDecayMult` (ship
  stats). Gunnery Implants: max recoil, recoil per shot and recoil decay each ×0.75
  (`api/impl/campaign/skills/GunneryImplants.java:50-55`).

Common values (full cone, degrees, turret): heavy mauler 0/5 +1 /10 s⁻¹; heavy AC 0/18 +3 /10; light AC 0/8 +2 /15;
light dual AC 0/20 +3 /9; chaingun 0/20 +1 /10; vulcan 0/15 +1 /15; arbalest 0/15 +5 /10; mark IX 0/15 +2 /10;
hellbore 0/10 +5 /10; heavy needler 1/10 +0.5 /5; flak 0/10 +2 /10; ion pulser 3/20 +1 /4; autopulse 0/10 +1 /5;
devastator 5/30 +5 /5. **Zero spread** (blank): mass drivers, hypervelocity driver, gauss, railgun, pulse/heavy
blaster, ion cannon, IR pulse, plasma cannon, kinetic blaster, etc.

**Our model**: `capture/DamageCapture.kt:345-346` uses `maxSpread × maxRecoilMult`, halved for hardpoints — **matches
the saturated state**; the uniform-cone hit chance in `FireControl.shoot` matches the distribution. Not a cause of
over-landing (slightly pessimistic for the first shots of a burst).

---

## 2. Projectile range, fade, and how far autofire reaches [V]

`BallisticProjectile` (`BallisticProjectile.java:86-96`, `:139-158`) with tracker `_c82.java:35-70`:

```
flightTime = range' / speed,   range' = weaponRange × (1 - shotRangeVariance × rand)   (variance only for
             projectiles whose behaviorSpec sets it; else range' = the weapon's modified range)
while elapsed < flightTime: full damage
then fade: f += dt / fadeTime (fadeTime from the .proj; typical 0.1-0.5 s); the shot keeps flying
damage multiplier = (1 - f)²;  while fading the damage is SOFT flux;  expired when f reaches 1
```
- Fading shots still hit, at reduced damage. Landed "raw" in our traces includes the multiplier
  (`DamageAPI.getDamage()` = base × modifiers × multiplier, `obf/combat/E/return.java:102-104`).
- Proximity-fuse shells (flak, dual flak, devastator, canister flak, others with `PROXIMITY_FUSE`) **always detonate**:
  near a hostile ship/fighter/missile, or as soon as they start fading if nothing was hit
  (`ProximityFuseAI.java:69-113`). The shell is removed and a separate `DamagingExplosion` is spawned with the
  shell's damage (edge damage = base/2) (`:115-128`).

Autofire range tests (`P.java`), all from the **weapon mount**, with `effR` = effective target radius (§3.3):
- target search: ships with `dist(mount, target center) <= range + effR` (`P.java:306-315`);
- fire: `dist(mount, lead point) <= range'' + effR`, `range'' = range - 0.4 × effR` **only** if the weapon's
  projectile fade range is 0 and range > 300 (`P.java:619-628`). Fade range = `fadeTime × projSpeed` for
  projectile and missile specs (`ship/A/J.java:282-298`), so **nearly every gun fires out to range + effR**
  (the −0.4 rule mostly applies to hitscan-speed shots and zero-fade specs [I]).
- With `effR` ≈ distance from the target's center to its near surface + 10, a shot fired at the limit reaches the
  surface ~10 units into its fade: almost full damage. **Fade is a small loss** (§9, item 8).

---

## 3. Autofire aim point (lead) [V]

### 3.1 Lead formula

`P.getTarget()` = `N.o00000(ship, target, projSpeed, false, timeOnTarget, autofireAccBonus)` (`P.java:585-589`),
translated from `N.java:3038-3151` (statics at `N.java:54-57`):

```
acc = ship.getAimAccuracy()                          // 1.5 if no ship (N.java:3054-3061)
if timeOnTarget > 0:  acc = max(1, acc - timeOnTarget / 15)
acc = max(1, acc - weapon.autofireAccBonus)          // csv column autofireAccBonus: blank (0) for every vanilla weapon
S = shooter SHIP (center, velocity), T = target (center, velocity, collision radius)
d = |T - S| - 0.75 × (S.collisionRadius + T.collisionRadius),  >= 0
relV  = T.vel - S.vel                                // projectiles inherit the ship's velocity (ship/A/J.java:396)
c     = dot(unit(S - T), relV)                       // closing speed along the line (N.java:397-402)
vEff  = (c + projSpeed) × acc;   if vEff <= 10: vEff = 20
t     = (d - c × acc × d / vEff) / vEff  = d × projSpeed / (acc × (c + projSpeed)²)     // clamp [0, 10]
aim   = T.center + relV × t
```
- **Lead fraction = 1/acc**: `acc > 1` scales the effective projectile speed up, so the AI leads only `1/acc` of
  the way. Note the closing-speed term is not the exact intercept (exact: `d/(c+v)`; this: `d·v/(c+v)²`).
- `d` is measured from the **ship's** center minus 0.75 × both collision radii, not from the mount to the target's
  surface; for a big shooter it under-estimates the flight distance (more under-lead) [V formula; size I].
- `timeOnTarget` (`P.java:75-93`): seconds this weapon's AI has had the **same target** while the weapon was cycling
  (`isFiring()` = any state but IDLE, `ship/A/J.java:1289-1291`); reset on a target change or after > 3 s without
  firing. Lead becomes perfect after `(acc - 1) × 15` s of continuous fire at one target (6.75 s at CR 70%).
- PD and PD_ONLY (not STRIKE) weapons on a ship with dynamic stat `pd_best_target_leading >= 1` use
  timeOnTarget = 10000 (perfect lead) (`P.java:220-227`).
- Missiles as shooters have their own branch (`N.java:3104-3118`); not relevant for ship weapons.

### 3.2 `getAimAccuracy` values [V]

`Ship.getAimAccuracy() = 2 - clamp(stats.autofireAimAccuracy, 0, 1)` (`obf/combat/entities/Ship.java:1319-1321`);
base stat 0 (`obf/combat/entities/ship/E.java:154`). Contributions:
- CR: `+ max(0, 1.5 × CR - 0.5)` (`api/impl/combat/CRPluginImpl.java:256-258`, applied `:356-357`);
- Gunnery Implants (piloted ship, level 1): `+1.0` (`GunneryImplants.java:77-80`; `data/characters/skills/gunnery_implants.skill`);
- Strike Commander / Wing Commander +1.0 / +0.5 and Fighter Uplink +0.5 — fighters only [I from the skill files];
- Terminator core +1, dweller/threat hulls +1 (`TerminatorCore.java:30`, `BaseDwellerShipCreator.java:32`, `ThreatHullmod.java:48`).

| CR | stat | acc | lead fraction (time on target 0) |
|---|---|---|---|
| 1.00 | 1.00 | 1.00 | 100% |
| 0.85 | 0.775 | 1.225 | 82% |
| 0.70 | 0.55 | 1.45 | 69% |
| 0.60 | 0.40 | 1.60 | 63% |
| ≤ 0.33 | 0 | 2.00 | 50% |
| any + Gunnery Implants | ≥ 1 | 1.00 | 100% |

So: a ship with **no officer skill at 70% CR leads 69 %** of the way on a fresh target, rising linearly to 100 % over
6.75 s of firing at it. With Gunnery Implants it leads perfectly. (Ship's unused field `aimAccuracy = 1.6F`,
`Ship.java:162`, is not what the AI reads.)

### 3.3 Effective target radius `effR` (`N.java:3265-3351`) [V]

```
if target is not a Ship: effR = collisionRadius
if strict (all P callers pass true) and the target's shield is ON and the shooter point is inside the shield's
   active arc and the line point->ship center crosses the shield rim (±10° chord):  effR = |center - shield rim point| + 10
else: ellipse from the SPRITE: semi-axis along the hull a = min(spriteHeight/2, collisionRadius) (+/- sprite center
      offset), across b = a × spriteWidth/spriteHeight (+/- offset);  effR = ellipse radius toward the shooter + 10
```
Examples (sprite half-length / half-width vs shield radius): Wolf 48/26 vs 70; Lasher 48/34 vs 64; Hammerhead
≈62/45 vs 85; Enforcer 68/68 vs 96; Eagle 109/84 vs 155; Onslaught 192/144 vs 240. The hull **polygon** inside the
sprite is smaller still.

### 3.4 Turret tracking [V]

The weapon's turret turns toward `P.getTarget()` (passed each frame by `WeaponGroup.advanceAuto`,
`WeaponGroup.java:289-312`) at `max(turnRate, |ship angular velocity| - 5)` deg/s when the ship's rotation works
against it, else `turnRate`, clamped to the slot arc (`trackers/super.java:94-150`). Hardpoints only pivot inside
their small arc; the ship's facing does the rest.

---

## 4. Firing condition [V]

`P.shouldFire()` (`P.java:527-583`) is true only when all hold:
1. **Aim latch** is set (state `new`). Each frame, while the AI has a target but is not yet latched, it latches when
   `aimed()` (below) is true (`:101-106`; for PD weapons only when the target is a missile). On every retarget tick
   the latch is cleared and re-tested at once (`:108-125`). **Once latched it is not re-tested until the next
   retarget tick** (0.125–0.25 s small/PD, 0.25–0.5 s medium, 0.5–1.0 s large; `:48-57`, `:108-115`), so the gun
   keeps firing even if the barrel drifts off (it normally keeps tracking).
2. No hulk in the line and no friendly-fire danger (flags refreshed every 0.25–0.5 s and on target change, §6).
3. `fluxCostToFire <= fluxAvailable`.
4. Phased target: never for ammo weapons or cooldown ≥ 5 s; an AI ship otherwise fires **only if**
   `fluxLevel - hardFluxLevel <= 0.1` and `1 - fluxLevel >= 4 × shotCost/maxFlux` (`:536-552`). Those shots pass
   through (phased ships do not collide) [I: collision side not read].
5. `USE_LESS_VS_SHIELDS`: hold while the target's shield covers the mount and ammo ≤ 1 or ≤ 75 % (`:559-575`).
6. Regen-ammo latch (`for` flag, `:131-175`).
7. Ship not on hold fire (`WeaponGroup.java:303`).

`aimed()` (`P.java:603-660`):
```
lead = getTarget();  effR = effR(mount, target);  D = |mount - lead|
tol  = 0.75 × effR / D  (radians; written 1.5×effR×0.5/(2πD)×360 degrees)  + extraArcForAI / 2  (degrees)
inArc = DO_NOT_AIM or lead within slot arc widened by 2×tol
inRange = D <= range'' + effR            (§2)
err = |barrel angle - angle(mount -> lead)|
large burst weapons (LARGE, burst damage > 0, burst < 10 s): also project the ship's rotation over the
    remaining burst (≤ 3 s) beyond the turret's turn rate; err = max(err, projected err)
aimed = inArc and inRange and (DO_NOT_AIM or err <= tol)
```
So the barrel may point **up to 75 % of the target's effective half-width** off the lead point and still start
firing; `extraArcForAI` is 25° for the PD energy guns (shock repeater, inimical emanation) and 360 for voltaic
discharge, blank elsewhere.

---

## 5. Targets: what autofire shoots at [V]

Retarget (`P.java:182-210`) on the per-weapon timer:
1. Keep the current target if it is still valid (not hulk, not removed/expired, visible, hostile) **and** `aimed()`,
   and (for PD weapons) it is a missile. Then, if the ship's own target (`getShipTarget`) is a different enemy,
   inside this weapon's range and arc (§5.1 test), switch to it (PD weapons instead re-search).
2. Otherwise search (`:229-352`):
   - **PD / PD_ONLY weapons (not PD_ALSO, not STRIKE): missiles first** — a **random** hostile missile with
     collision class ≠ NONE, lead point within `range + missile radius` and slot arc + 15°; flares skipped only with
     `IGNORES_FLARES` or ship stat `pd_ignores_flares` (`:387-449`). If one is found, stop.
   - PD_ONLY without ANTI_FTR: no ship targets at all. PD weapons with regenerating ammo (reload size ≤ 1) at ≤ 10
     shots and not full: no ship targets, unless ANTI_FTR (then fighters/drones only) (`:242-254`).
   - **Ships** (fighters included) within a box of `range × 2 + 50` around the mount: hostile, targetable, visible
     in fog of war, not shuttle pods, not hulks, not neutral (owner 100). Skip fighters (collision class FIGHTER)
     for STRIKE weapons (unless PD/PD_ONLY/ANTI_FTR) and for ammo-limited MISSILE weapons (unless DO_NOT_AIM/PD/
     PD_ONLY/ANTI_FTR); skip frigates for STRIKE without USE_VS_FRIGATES (station modules excepted) (`:274-305`).
   - Candidate if `dist(mount, center) <= range + effR` and the lead point lies within the slot arc widened by
     `1.75 × effR / dist` rad (DO_NOT_AIM ignores the arc) (`:306-324`).
   - **The ship target wins immediately** when it qualifies; otherwise the candidate needing the **least turn from
     the barrel's current angle** (`:326-336`). There is **no preference for ships over fighters**.
   - PD_ALSO (heavy MG, devastator, rift lightning): missiles only when no ship qualified (`:342-344`).

Consequences:
- **Non-PD guns shoot fighters** whenever the ship target is out of that gun's range/arc and a fighter needs less
  turn than any other ship. Fighters screening in front of ships are usually the least-turn choice. How much fire
  this is cannot be read from code (needs a trace, §10).
- **PD guns spend their fire on missiles first**, then fighters/ships by least turn.
- Asteroids and hulks are **never chosen** as targets (hulks excluded `:304`; asteroids aren't in the ship grid).
- Ship-level manual fire (the AI's non-autofire selected group, e.g. STRIKE missiles kept off autofire by
  `AutofireManagerV2` eligibility) is aimed by `AttackAIModule` with the same lead function and `getAimAccuracy`
  but without the time-on-target term (`obf/combat/ai/attack/AttackAIModule.java:290-400`) [V call; details ?].

---

## 6. Holding fire for the line of fire [V]

Refreshed every 0.25–0.5 s (`IntervalTracker(0.25, 0.5)`, `P.java:35`, `:95-99`) and on target change
(`P.java:475-525`). Line = mount → mount + barrelDir × range when aimed, else mount → lead point.

- **Hulk in the way** (`N.java:524-593`, profiler label "Checking if ship hulks are in the way"): any non-fighter hulk
  (not a station module) or untargetable ship, other than shooter and target, no farther than the target plus its
  radius: blocked if its exact bounds hit the line in front of the target, or if its center is within
  `0.8 × R` (shield off; `1.0 × R` shield on) of the line with danger `1 - dist/that > 0.1`.
- **Friendly-fire danger** (`N.java:404-502`), only for projectile collision classes that can hit friends (not
  `*_NO_FF`, not fighter-only, not NONE), range = weapon range (+150 non-beam): for each allied non-fighter ship
  (not shooter/target; modules of the same station handled by `do_not_fire_through`):
  ```
  flight = min(3, lineLength / (closing + projSpeed));  vA = max(ally maxSpeed, |ally vel| + 20, hull max speed)
  consider if within range + allyR + vA×flight, roughly in front (< 100° off the line), and not behind the target
     (an ally beyond target dist + target R + ally R within 20° is ignored, unless the target is a fighter or phased)
  dangerR = allyR × 1.1 (× 0.8 if ally shield off) + flight × vA × 0.75 + burstDuration × vA
  danger  = 1 - (distance of ally center to the line segment) / dangerR
  hold fire if max danger > 0.1
  ```
  For a mauler at 900 (flight ~1 s, burst ~0.6 s) next to an ally at 90 speed: dangerR ≈ R + 120. This **holds fire**
  (lowers fired), it does not cause misses. Allied fighters are ignored.

---

## 7. What a fired shot can hit instead of its target [V matrix; owner rule I]

Collision pairs (`obf/combat/E/A.java:38-83`): `PROJECTILE_FF`/`PROJECTILE_NO_FF` collide with SHIP, FIGHTER,
MISSILE_FF, MISSILE_NO_FF and ASTEROID; missiles collide with ships, fighters, other missiles and asteroids. The pair
flag (`OoOO.o.Ó00000` vs `.new`, `obf/combat/E/OoOO.java:49`, `:71-74`) reads as "any owner" vs "hostile only" [I]:
PROJECTILE_FF hits ships of **any** owner and asteroids; fighters and missiles only if hostile.

So a shot aimed at a ship is absorbed by: **hostile missiles and fighters crossing its path**, any ship in the path
(allies included for FF projectiles — the trace counts those as "own side"), hulks (the hulk check runs only every
0.25–0.5 s and only for hulks nearer than the target), and asteroids. A flak shell detonates on the first hostile
missile/fighter/ship it passes within its fuse range.

---

## 8. What our model does (for comparison)

`sim/Autofire.kt` (`Volley`) and `sim/FireControl.kt` (`Gunnery`, `FireControl.shoot`):
- Targets: **ships only** (fighters/missiles are not targets); ship target first, else current, else least turn;
  retarget every 0.4 s.
- Turret aims at the **target center** each step; "aimed" = within `asin(hitRadius/d) + 1°` of the center, where
  `hitRadius = shieldRadiusEvenIfNoShield` (`DamageCapture.kt:638`). Range: `dist(mount, center) <= range + hitRadius`.
- Each shot lands at `time + dist/speed` with chance `min(1, hitRadius / (d·tan(spread/2)))`: the target's future
  position is implicitly known — **perfect lead, no dodging**, and the target is always a **circle of shield radius**.
- No friendly-fire hold, no hulk hold, no blocking by missiles/fighters/ships/asteroids, no fade, no overkill
  (shots arriving after the target died), phased targets skipped.
- `firedBy` counts `w.damage` once per shot (`FireControl.kt:218`).

---

## 9. Why our model lands too much (ranked)

Reality: ~38 % of fired projectile+missile damage lands on enemy ships; model: ~91 %. Ranked by my best estimate of
the share of real **fired** damage each accounts for. All sizes are **[E]**: the code fixes the rules, not the
battle mix, and the current trace records cannot separate them (§10).

1. **The trace's "fired" over-counts some weapons (accounting, not gunnery).** `TraceRecorder.recordFire`
   (`src/.../runtime/TraceRecorder.kt:141-161`) adds `damageAmount` of every new object in
   `engine.getProjectiles()`, which is every `DamagingProjectileAPI` (`CombatEngine.java:2556-2558`):
   - each **proximity-fuse shell counts twice**: the shell, then its `DamagingExplosion` with the same damage
     (`ProximityFuseAI.java:115-128`), and every flak/devastator shell explodes (§2). Max landing 50 % of what is
     recorded for flak, dual flak, devastator, canister flak and other `PROXIMITY_FUSE` shots;
   - **MIRV** parents count plus every child: sabot 100 + 5×200, Hurricane 500 + 7×500, Hydra 1500 + 6×500
     (`data/weapons/proj/sabot_srm.proj`, `type_1_mirv.proj`, `hydra.proj`; csv `damage/shot`); the parent never lands.
   - The model counts each shot once, so "same total fired" means the model actually fires more real damage.
   Size: **5–15 points** of the gap, most in flak-heavy fleets (Hegemony, Luddic Church, pirates). Cheap to check.
2. **Fire aimed at non-ships.** PD weapons pick missiles first; every non-PD gun picks a fighter when the ship target
   is out of its range/arc and the fighter needs the least turn (§5). Flak/devastator shells spent on missiles and
   fighters land nothing on ships. The model fires all of it at ships. Size: **10–25 points** in fights with
   carriers or missile-heavy enemies, **3–8** otherwise.
3. **Missiles that don't land.** Missiles are a large share of fired damage (Hammer/Harpoon/Reaper/Atropos/Sabot
   volleys of 750–4000), and they are shot down by PD (§5: PD prefers them), hit by gunfire passing through (§7),
   decoyed by flares, collide with fighters/missiles, or miss and expire. Our `Missiles.kt`/`PointDefense.kt` model
   PD, but not flares, fighter screens or collisions with other missiles. Size: **8–20 points** (depends entirely on
   the missile share of fired damage).
4. **Lead error plus dodging vs small ships (geometry).** Vanilla aims at a lead point built from the *current*
   velocity, leads only `1/acc` of the way (69 % at CR 70 %, no skill; perfect after 6.75 s on the same target or
   with Gunnery Implants), measures flight distance from the ship center (more under-lead), and lets the barrel be
   0.75 × effR off. Targets accelerate during the flight (frigates 110–220 u/s², Wolf/Tempest/Omen). And
   **without shields toward the shooter the target is the hull** (sprite ellipse, polygon smaller), 0.4–0.7× the
   shield radius the model uses. A toy Monte Carlo (`scratchpad/mc.py`; 60 % shield-up share, half-random lateral
   speed and jink, 0.6–1.0 × range; script `C:\Users\starf\AppData\Local\Temp\claude\f6bed0e4ac42aa1f\3f519803-2e38-413f-93f2-ec28142ba8de\scratchpad\mc.py`, temporary) gives real-vs-model hit rates of about: vs frigates 54–84 % vs 70–100 %;
   vs destroyers 67–96 % vs 85–100 %; vs cruisers/capitals ≈ equal. Size: **3–10 points** fleet-wide (more in frigate
   swarms; the time-on-target ramp keeps the lead part small in long duels).
5. **Shots blocked in the path** by enemy fighters and missiles (counted fired, never landed on a ship), hulks
   (checked only every 0.25–0.5 s and only nearer than the target) and asteroids. Shots into allies show up as
   "own side" in the report, not as misses. Size: **2–6 points**.
6. **Overkill and target loss**: shots and missiles in flight when the target dies hit the wreck or fly on past it.
   `trace_report.py` leaves out hits after a ship's last record, so damage landing on a fresh hulk is likely not
   counted as landed [?]. Separately, the aim latch keeps a gun firing for up to one retarget period after the aim
   was last checked (§4.1).
   Size: **1–4 points**.
7. **Fire at phased ships** (§4.4): cheap shots continue when the AI ship is at low soft flux; all pass through.
   Size: **~0 outside Tri-Tachyon / phase-heavy fleets, 2–5 points with them**.
8. **Fade at max range**: shots at the very edge land with `(1-f)²` damage; the AI reaches only ~10 units into the
   fade (§2). Size: **≤ 2 points**.
9. Spread: already modelled correctly at the saturated value (§1); the only error is the target size in item 4.

Rough tally: 1 + 2 + 3 + 4 + 5–8 ≈ 30–60 points, in line with the 91 % → 38 % gap; items 1–3 should dominate.

What to change in the model (order): (a) fix the accounting first (item 1) so the gap is measured right;
(b) let autofire choose fighters and, for PD, missiles, and charge that fire to them; (c) use the hull ellipse
(`effR` rule, §3.3) whenever the target's shield is off or doesn't face the shooter, and an under-lead/jink miss
term for frigates and destroyers (lateral error `(1 - 1/acc_eff)·v⊥·T + ½·a⊥·T²`, `acc_eff = max(1, acc - tOnTarget/15)`);
(d) the FF and hulk holds (they cut fire, not hits).

---

## 10. Checks a trace can settle (suggested records)

For each new projectile/missile at spawn: `p.projectileSpecId`, `p.weapon.id`, class (`DamagingExplosion`,
MIRV child — `ProjectileSpawnType`/`isFromMissile` [?]), and the weapon's autofire target via
`ship.getWeaponGroupFor(w).getAutofirePlugin(w).getTargetShip()/getTargetMissile()` (API:
`WeaponGroupAPI.getAutofirePlugin`, `AutofireAIPlugin.getTargetShip/getTargetMissile`): ship / fighter / missile /
none (manual group). Then split "fired" by target type and drop explosions and MIRV parents. Missiles: record the end
(hit ship / hit fighter or missile / killed by PD / expired) from `msl` records.

---

## 11. Not decoded / not verified
- The `OoOO.o` collision-owner enum meaning ("any owner" vs "hostile only") is inferred from FF/NO_FF naming.
- Barrel-mode enum names (`N.o.Õ00000` LINKED with per-barrel loop, `Object` DUAL-like, `Ô00000`/`Ò00000` alternating
  variants) are inferred from `fireProjectile` (`ship/A/J.java:317-339`).
- Projectile `fadeTime` default when a .proj omits it; which energy shots use `PlasmaShot`/`MovingRay` and their fade.
- Missile AI (guidance error, flare seduction, ECCM) — not read here.
- `AttackAIModule` manual-fire timing and its float passed as the time-on-target argument (`AttackAIModule.java:239`,
  `:310`) — not decoded.
- Whether hits on a hulk are recorded by the trace listener — not checked.
- No in-game test; all estimates in §9 are reasoning plus a toy Monte Carlo, not trace measurements.
