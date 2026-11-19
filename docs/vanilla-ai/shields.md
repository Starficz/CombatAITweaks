# Vanilla ship AI: shields, phase cloak and flux (implementable spec)

Source: starsector-knowledge skill (`C:\Users\starf\.claude\skills\starsector-knowledge`), game **0.98.5a-RC4**
(the user runs RC7: relocate by grep if numbers drift). Everything below that cites `obf/` is a **translation of
obfuscated code**. Obfuscated identifiers are given only so the citation can be found; never put them in mod code.
Paths are skill paths (`obf/...` = `com.fs.starfarer...` with the prefix stripped). `path:line` = this build.

Legend: **[V]** verified by reading the code. **[I]** inferred (meaning of an obfuscated member deduced from use).
**[?]** not decoded / not verified.

Conventions used in the pseudocode:
- `ord(size)`: `ShipAPI.HullSize` ordinal: DEFAULT 0, FIGHTER 1, FRIGATE 2, DESTROYER 3, CRUISER 4, CAPITAL_SHIP 5
  (`api/combat/ShipAPI.java:27-33`).
- `freeFlux = maxFlux - currFlux` (`Ship.getEnergy()` and `getFluxAvailable()` both return this,
  `obf/combat/entities/Ship.java:3887-3889`, `:3911-3913`) [V]. `fluxLevel = curr/max`, `hardFluxLevel = hard/max`.
- `withinArc(center, arcWidth, angle)`: |angle - center| <= arcWidth / 2 (full arc width, half each side)
  (`obf/prototype/Utils.java:285-295`) [V].
- Damage-type multipliers (shield, armor) in this build: KINETIC 2.0/0.5, HE 0.5/2.0, FRAG 0.25/0.25, ENERGY 1/1
  (`api/combat/DamageType.java:9-13`) [V].

---

## 0. Which controller runs (who owns the shield)

`BasicShipAI` constructor (`obf/combat/ai/BasicShipAI.java:119-155`) [V]:

```
if hullSpec.shieldSpec.type == PHASE:
    shieldAI = wrapper around phaseCloak.spec.createSystemAI(...)       // §4; class Stringsuper -> F
    (BasicShipAI sets F's "use phase cloak" flag = true, :121-123)
elif shield.type == OMNI:  shieldAI = OmniShieldAI   (class `if`,   obf/combat/ai/if.java)    // §2
elif shield.type == FRONT: shieldAI = FrontShieldAI  (class `o00O`, obf/combat/ai/o00O.java)  // §3
```

Per-frame order inside `BasicShipAI.advance` (`BasicShipAI.java:295-431`) [V]:
1. `threatEvalAI` (class `D`) update (`:295`) — re-evaluates every 0.25–0.5 s (§1.2).
2. maneuver / collision checks; `flockingAI` collision analysis refreshed every 0.0501–0.0835 s (`:326-346`).
3. vent module (`:348`, out of scope), **behaviour module `oO0O` (`:353`) — can set/clear `DO_NOT_USE_SHIELDS` (§2.6)**.
4. attack AI (`:397`; includes `AutofireManagerV2`, §5.2).
5. **`shieldAI.advance(dt, threatEval, missileDir, collisionDir, target)` (`:417-419`)**.
6. ship's own `eval` (class `C`, separate instance, 360° scan) (`:421`).
7. system AI (`:422-431`).

The AI acts through one command, `TOGGLE_SHIELD_OR_PHASE_CLOAK` (obfuscated `Ship.oo.super.super`,
mapping at `Ship.java:5943-5944`) [V], plus `ship.getMouseTarget()` (omni facing) and `shield.forceFacing(angle)`.
There is no "set shield on" — every AI call is a toggle.

`OmniShieldControlAI` (`obf/combat/ai/OmniShieldControlAI.java`) is **only the player's auto-omni-shield helper**
(created at `obf/combat/CombatState.java:1579`). It wraps the same omni AI with a "player mode" flag. Not used by AI
ships; ignore for the sim.

---

## 1. Shared inputs to the shield / phase AIs

### 1.1 Shield mechanics the AI relies on (engine side) [V]

Class `void` = the shield (`obf/combat/systems/void.java`), its charge tracker `I`
(`obf/combat/entities/ship/trackers/I.java`), state machine `return`
(`obf/combat/entities/ship/trackers/return.java`), facing tracker `super`
(`obf/combat/entities/ship/trackers/super.java`).

```
unfoldTime = 2*PI*radius * arc/360 / (100 * shieldUnfoldRateMult)      // void.java:119-127
if FRONT: unfoldTime /= 2                                               //   (arc = arc after shieldArcBonus)
turnRate (omni, deg/s) = toDegrees(100 * shieldTurnRateMult / radius)  // void.java:109
```

States (tracker `return`, built as `new return(0, 0.35, ...)`, `I.java:22`): OFF(idle) -> IN (0 s) -> ACTIVE ->
OUT (**0.35 s**) -> OFF.
- A raise goes straight to ACTIVE in the same frame. A toggle-off goes to OUT; **the shield blocks nothing from that
  frame** (`isOn()` = IN or ACTIVE, `I.java:73-76`) and **cannot be raised again until OUT has elapsed (0.35 s)**
  (`return.java:24-41`, the `Object=false` flag blocks re-raise during OUT). AI raises only when `isIdle()` (= OFF).
- Unfold: fraction += dt / unfoldTime while ACTIVE, reset to 0 in OFF (`I.java:46-58`). Active arc = arc × fraction
  (`void.java:480-482`).
- **Upkeep**: charged only while ACTIVE, as soft flux, `upkeep × dt` (`I.java:46-48`). `deductEnergy` =
  `okToHaveShieldOn && (shieldWasHitSinceLastAdvance || increaseFlux(upkeep*dt, failIfOverMax=true, hard=false))`
  (`void.java:609-611`, `Ship.java:4056-4058`, `ship/String.java:404-412`). Consequences:
  - **No upkeep on a frame that follows a shield hit** (the hit flag is cleared after the deduction,
    `void.java:199-200`, set in `shieldHit` `:240-241`). Under continuous fire upkeep is effectively zero.
  - If upkeep would push flux over max, the shield turns off (`I.java:49-52`).
- Facing (omni): each frame `shield.advance(..., mouseTarget, dt)` (`Ship.java:2193-2200`) turns the shield toward the
  mouse target at `max(turnRate, |ship angular velocity| - 5)` deg/s, no overshoot (`super.java:94-133`). The offset
  is ship-relative, so it rotates with the hull for free. `forceFacing(a)` snaps it (`void.java:288-290`,
  `super.java:179-182`). Front shield: facing = ship facing.
- Hard flux (for reference; flux tracker `obf/combat/entities/ship/String.java:311-341`): dissipation removes soft flux
  first; when it reaches the hard level, hard flux drains only if the shield is off, else only
  `hardFluxDissipationFraction` of it. Matches CAT's `Defense.kt` advance.

### 1.2 Threat evaluator `D` (`obf/combat/ai/D.java`) [V except where marked]

Re-evaluated every **0.25–0.5 s** (randomized, `D.java:55-56`, `:94-96`). For each enemy, non-hulk ship within
10 000 (fighters 3 000; station modules only if active) (`:438-453`) it builds an entry `T` with:
`T.threat` (float), `T.reach` (max weapon reach, >= 300), `T.passive` (bool, starts true).

Accessors used by the shield AIs:
- `threatTotal = Σ T.threat / norm` (`:223-225`), `norm` = size factor × (2 − clamp(enemyStrengthShare within 1500))
  (`:388-421`). Size factor switch-map values {1, 0.5, 0.5, 0.75, 1.25, 2}; mapping to hull sizes **[?]**
  (switch-map table not in the decomp; likely DEFAULT 1, FIGHTER 0.5, FRIGATE 0.5, DESTROYER 0.75, CRUISER 1.25,
  CAPITAL 2). Only `threatTotal > 0` matters for shields, so `norm` can be ignored.
- `primary` = entry with the highest `T.threat` (`:262-272`).
- `allPassive_A` = every entry passive, **true if none** (`:278-286`) — used by omni.
- `allPassive_B` = every entry passive, **false if none** (field set in the scan, `:433-457`) — used by front/phase.
- `highThreat` = `threatTotal > bravery_k × 0.5` where `bravery_k = 2 + officer bravery` (default 7) (`:65-81`,
  `:231-233`).
- Only entries with `T.threat > 0` are kept (`:444-449`).

Per-enemy threat `T` (`D.java:486-816`), simplified to what decides `threat > 0` and `passive`:

```
T.threat = 0; T.passive = true
if enemy low hull (hp <= 300 + 250*(ord(enemy)-1) + 2*(its eval armor+shield dps)) and dist < myR + its explosion radius + 100:
    T.threat = 4*(ord(enemy)-1); T.passive = false          // explosion danger (:506-509)
if enemy venting/overloaded with > 7 s left, or controls locked: return (threat = explosion part only) (:518-526)
if a hulk blocks the line enemy->me (N.o00000(..., true), "Checking if ship hulks are in the way", N.java:524+):
    return (threat = explosion part only)                    (:546, :808-812)
system: if enemy system cooldownRemaining < 3 and spec.threatAmount > 0 and dist < threatRange + radii (+400 if I have a
    FRONT shield) and I am within its threatArc around facing+threatAngle:
    T.threat += threatAmount; T.passive = false              (:549-563)
for each weapon of the enemy (groups 0..6):
    w = {S:1, M:2, L:4} [I: switch map]; + 4*(ord(me)-1) if STRIKE or DANGEROUS; x5 if PD vs interceptor fighter me;
        x0.25 for missiles that are not STRIKE/DANGEROUS
    reach = (range + fadeRange[non-beam, non-poorly-guided]) x k   (+150 if enemy is a fighter, +250 more if my shield
        is FRONT); k = 1.05 (beams 1.0); if my shield is FRONT: k += 2*closingSpeed/range  (:602-668)
    aimSlack = (30 if my shield is FRONT else 10) + 20 if enemy phased/unphasing
               + (turret turnRate [non-hardpoint, arc>10] + |enemy turnRate|) * max(0, 2 - dist/projSpeed)   (:603-649)
    if dist <= reach + radii, has ammo, not disabled, and (I'm not a frigate/fighter, or the weapon is a non-missile
       (or ANTI_FTR) not STRIKE/DANGEROUS (or USE_VS_FRIGATES)):
        if (my shield arc length < 250 units or DO_NOT_AIM or slot arc+15+aimSlack covers me)
           and (DO_NOT_AIM or current weapon angle within 20 + myAngularSize + aimSlack of me):
            if not firing: w *= 0.25; elif firing but not within 2*angSize+10 of me: w *= 0.5*0.25
            T.threat += w
            if non-missile non-BOMB, or (missile with maxAmmo >= (sizeOrd+1)*10 and reach <= 2000),
               or bomber wing aiming at me, or flight time < 1 s:  T.passive = false
beam discount: if my shield is up-able (not overloaded/venting, fluxLevel < 0.5) and
    (dissipation - upkeep)*fluxPerDamage > Σ beam shield damage:  T.threat -= 0.8 * beamThreat   (:784-795)
T.reach = max(T.reach, 300)
```

For a sim: an enemy is an **active threat** to ship S when it has at least one non-missile, non-BOMB, non-disabled
weapon in reach of S whose mount can cover S and whose barrel currently points near S (or a system threat in
range). `threatTotal > 0` = at least one such enemy (any weight). Weapons not firing still count (×0.25).

### 1.3 Collision analysis: `missileDir` and `collisionDir`

From `CollisionAnalysisModule` (`obf/combat/ai/collisions/CollisionAnalysisModule.java`), exposed through the flocking
AI (`obf/combat/ai/movement/oOOO.java:137-143`). Refreshed every 0.05–0.08 s; each vector persists for
`T_look × 0.25` after its last refresh (`:505-547`), where `T_look = min(5, maxSpeed / ((accel+decel)/2))`
(`:687-695`) [V].

- **`missileDir`** = unit vector from S toward the most dangerous hostile missile/mine that is "imminent"
  (`:412-425`) [V]. Missile considered (`:165-229`):
  ```
  d = dist(S, missile) - S.radius  (- 1.5*etaMod*speed if etaModifier < 0)
  if S has a FRONT shield and d < 2000: d *= 0.25
  consider only if d <= missile damage (computeDamageDealt)      // damage acts as a range!
  ```
  then (`:263-412`): `R = S.radius + missile.radius` (front shield: `R *= 10` for this test, `:383-389`), closing speed
  `v = dot(dirMissileToS, missileVel - S.vel)`; `eta = max(0, centerDist - R)/v`; imminent if
  `(eta < T_look or centerDist < R+50)` **and** `(centerDist < R or eta < 2)`. Among imminent missiles keep the max of
  `max(0, 5 - eta) * damage`. Set regardless of whether the ship will dodge it. Own/friendly no-FF missiles skipped
  (`BasicShipAI.java:553-578`).
- **`collisionDir`** = unit vector from S toward a ship/asteroid it is about to hit (`centerDist < R` or eta < 2 s), only
  for obstacles that matter (heavier ×0.75, or hp < 2×their mass, station, locked) (`:151-163`, `:426-440`).
- `missileStale` = no missile was imminent on the previous analysis pass (`if()` getter, `:485-487`, `:401-403`,
  `:516-517`) [I].

### 1.4 Shield-side evaluator `C` ("eval", `obf/combat/ai/C.java`)

Each shield AI owns a `C(ship, flags)` with range 2500 and **strict danger test on** (`Ö00000(true)`;
`if.java:36-37`, `o00O.java:27-28`). Updated every **0.05–0.1 s** (`C.java:121-143`) [V]:

```
evalDrop = shieldDropEval(missileDir, collisionDir)       // §1.4.2, "return.super", getter ÕO0000()
if the drop eval did not reach its projectile scan:  run a 360° projectile scan (2500) only to refresh hasIncoming
```

Outputs used by the shield AIs:
- `evalDrop` — "shield would overload too soon: take it on armor" (§1.4.2).
- `bigShotInArc` (`Õ00000()`) — a dangerous projectile volume is inbound inside the evaluated arc.
- `hasIncoming` (`String()`) — any qualifying projectile/missile inbound (360° or arc scan). Sets flag
  `HAS_INCOMING_DAMAGE` (`:503-515`).
- `minEta` (`ø00000()`) — earliest ETA among qualifying projectiles in the arc. **Only refreshed when the drop eval
  reaches its last branch** (`:268`); otherwise stale (initial 1000) [V]. In particular at fluxLevel < 0.2 it is not
  refreshed.

#### 1.4.1 Projectile scan (`C.java:402-666`) [V]

Objects within `range` (2500): missiles (always), ballistic/plasma projectiles and non-DPS rays **only if** from a
missile, or `damage × armorMult > 25% of current hp`, or `> 5% of max hp` (small shots are ignored). Hostile, or
friendly with FF collision class; not own shots; mines included.

```
for each object o:
    if arc < 360 and o not within arc around evalFacing (seen from S): skip
    v = dot(dir o->S, o.vel - S.vel); if guided at S and agile: v = max(v, 0.5|o.vel|)
    if v <= 1 and dist > S.radius: skip
    eta = max(0, dist - S.radius)/v + etaModifier;  if eta > maxEta: skip
    if not (guided at S) and etaModifier >= 0 and closest-approach distance > 1.25*S.radius: skip
    minEta = min(minEta, eta)
    t = max(1, dist/v + etaModifier); prox = 1 - min(1, t/5)   (missiles with etaMod<0: 0.5+0.5*prox)
    armorDmg = damage*prox*armorMult*armorReduction(armor at that bearing) + fluxComponent*prox
    dps[type] += damage / max(t, 1 if KINETIC else 3)            // feeds §1.4.2
    total += armorDmg
hasIncoming = total > 0
dangerous(total) = (total > armorRating*0.5 && total > hp*0.25) || total > armorRating*4      // strict (shield AIs)
                 =  total > armorRating*0.5 || total > hp*0.25                                  // non-strict (others)
```
(`:386-392` for the thresholds.)

#### 1.4.2 Drop evaluation (`C.java:220-372`) [V]

```
evalDrop = false
if no shield: return
if fluxLevel < 0.2: return                                     // (flag "public" is false for shield AIs)
evalFacing = shield.facing
if shield off and OMNI:  evalFacing = angle(missileDir) or angle to primary threat or angle(collisionDir); none -> return
if shield off and FRONT: need missileDir or primary or collisionDir, else return; evalFacing = ship.facing
arc = max(20, shield.activeArc)
if dangerous(projectile scan in [evalFacing, arc], maxEta=1e5):  bigShotInArc = true; return  (evalDrop stays false)
bigShotInArc = false; minEta = scan's min eta
weaponScan(evalFacing, arc, 2500, lookahead=1.0 s)              // §1.4.3, adds to dps[type]
shieldFluxRate = (HE*0.5 + E*1 + Ebeam*1 + FRAG*0.25 + KIN*2) * fluxPerDamage * shieldDamageTakenMult
armorArc = mean armor-evaluator sample over [evalFacing, arc]   (obf/combat/ai/new.java:134-155) [I: per-direction armor]
lowHull  = hp < 150*ord(size)
a  = max(0, armorArc/armorRating - 0.5) * 2                     // 0 when half the armor is gone
tank = (freeFlux + softFlux * min(1, 1 - fluxLevel)) / shieldFluxRate   (10000 if rate 0)
if lowHull and (a < 0.2 or FRONT): return                       // never drop: nothing left to tank with
if a - 0.2 < 1 - fluxLevel and tank > ord(size): return         // armor not clearly better than free flux: keep
hullDps = Σ dps[type]*hullMult*hullDamageTakenMult; hullDps -= a*armorRating; hullDps *= hullDps/max(1, hullDps + a*armorRating); clamp >= 0
timeToDie = hp / max(hullDps, 1)
limit = 2 (frigate 1, capital 3); x0.5 if civilian (isNonCombat(true)); if timeToDie < 3: limit = max(limit*0.25, limit - (3 - timeToDie))
if a "fires_one_burst" weapon is mid-burst with remaining r < limit: limit = r + 0.25
if tank < limit:  evalDrop = true; set flag NEEDS_HELP
```

#### 1.4.3 Incoming weapon DPS scan (`C.java:688-930`) [V]

Shield-AI settings: only **currently firing**, **non-missile** weapons; lookahead 1.0 s (or the phase/system
cooldown if the ship's cloak/system is a phase-type system); EMP counted. For each enemy ship within 2500 not
venting/overloaded longer than the lookahead: each firing weapon in `range (+150 non-beam) + radii` whose current angle
is within `S's angular size + 0.5*(enemy turn rate + weapon turn rate)` of S, whose slot arc can reach, and which lies
inside S's evaluated arc; skip a weapon reloading longer than the lookahead whose last shot already arrived. Adds its
**sustained DPS** to `dps[type]` and EMP/s; tracks `fires_one_burst` remaining time.

---

## 2. Omni shield AI (class `if`, `obf/combat/ai/if.java:51-308`) [V]

Constants: `holdTime = ord(size)` s (frigate 2, destroyer 3, cruiser 4, capital 5) (`:34`); `raiseTime` = the shield
charge tracker's unfold time captured at construction (`:37`; `I.java:25-27`) — **[?]** whether it is the true
unfold time or the tracker's initial value `2*PI*r*baseArc/360/100` depends on whether the shield advanced before
the AI was built. State: `fluxHoldTimer` (`õO0000`), `quietTimer` (`ØO0000`, effectively dead, see note).

```
every frame:
if overloaded or venting: fluxHoldTimer = 0; return
if flag DO_NOT_USE_SHIELDS: if shield.on: TOGGLE (off); return
eval.update(dt, D, missileDir, collisionDir)                    // §1.4
if eval.evalDrop and shield.on: TOGGLE (off); fluxHoldTimer = 0; return
keep = shield.on and flag KEEP_SHIELDS_ON
if flag DO_NOT_USE_FLUX: if shield.on and !keep: TOGGLE (off); return

if missileDir != null and missileStale and threatTotal > 0: missileDir = null
threatSignal = (threatTotal > 0 and !allPassive_A)
            or missileDir != null or collisionDir != null
            or ship.sinceLastDamageTaken <= 0.5
            or (eval.hasIncoming and eval.minEta < raiseTime + 1)
if !threatSignal and shield.on and !keep: TOGGLE (off); fluxHoldTimer = 0; return     // drop at once

// pick the ship to face
aimShip = D.primary?.ship
if aimShip out of its reach (dist > primary.reach + radii + 100):
    best = highest-threat non-passive entry within its own reach + radii + 100
    if best: aimShip = best.ship               // (the "else null" branch can never fire: aimShip stays primary)
closePhaser = aimShip is phased and ((frigate and dist - 0.75*radii < 700) or (destroyer and < 400))

wantUp = !eval.evalDrop and threatSignal                        // algebraic reduction of :154-169
fluxConserve = false
if fluxLevel > 0.5:
    fluxHoldTimer += dt
    if aimShip != null:
        lim = 0.1 if missileDir != null else 0.2
        if freeFlux < maxFlux*lim and fluxHoldTimer > holdTime: wantUp = false; fluxConserve = true
else: fluxHoldTimer = 0

if shield.on or wantUp: set desired facing (§2.1) -> ship.mouseTarget

lowHull = hp < 150*ord(size)
misaligned = wantUp and desired angle NOT within (tol + activeArc) of shield.facing
    tol = 120; if aimShip phased: tol = 10 and (closePhaser: activeArc := max(activeArc, 30))
if shield.on and !(lowHull and threatSignal) and !keep:
    if wantUp:             if misaligned: TOGGLE (off)     // re-raised >= 0.35 s later, snapped to the new facing
    elif fluxConserve:     TOGGLE (off)
elif shield.idle and (wantUp or (lowHull and threatSignal)):
    TOGGLE (on, mouse target); shield.forceFacing(desired angle); fluxHoldTimer = 0
```

Plain-language summary:
- Up whenever there is any threat signal and the flux evaluator does not say "this would overload", down the same
  frame the signal disappears. Threat signals persist through D's 0.25–0.5 s cadence, the 0.5 s damage window and the
  `T_look/4` persistence of missile/collision vectors.
- **High-flux release**: once flux has stayed above 50 % for `ord(size)` seconds since the last raise, the shield is
  dropped (and not raised) while flux is above **80 %** (90 % with a missile inbound).
- **Overload avoidance**: `evalDrop` (§1.4.2) drops it when the time-to-overload under current incoming fire is below
  1–3 s and armor in that arc is clearly better than the remaining flux.
- **Low hull** (hp < 150 × ord): with any threat signal the shield is raised and never dropped by these rules
  (only `evalDrop`, overload, vent, flags).
- **Raise snaps**: the omni shield is forced to the desired facing on raise; full arc only after `unfoldTime`.
- Note: the `quietTimer` 1 s linger (`:274-289`) is unreachable — every path that would use it is pre-empted by the
  immediate drop at `:92-95` [V by reading; not tested in game].

### 2.1 Omni facing (`if.java:194-253`) [V]

```
if missileDir == null or (!eval.bigShotInArc and D.highThreat):
    if aimShip != null:
        a = angle(S -> aimShip)
        second = among other D entries (all, passive too) the one with the highest threat; b = angle(S -> second)
        if second exists:
            half = (activeArc - 10) * 0.6
            a = a + min(half, |b - a|) * 0.5 * sign(turn a->b)      // lean toward the 2nd threat, at most half of `half`
        target point = S + unit(a) * dist(S, aimShip)
    elif missileDir:  face missileDir
    elif collisionDir: face collisionDir
    elif shield.on:   nearest enemy within 1000 (N.return(ship,1000)) else straight ahead
else:  face missileDir           // a missile is coming and (a big shot is inbound in the arc, or threat is not high)
```

---

## 3. Front shield AI (class `o00O`, `obf/combat/ai/o00O.java:39-139`) [V]

Constants: `capacity = getFluxCapacity()` at construction (`:21`), `raiseTime` as in §2 (`:30`), linger 0.5 s
(`:50`). State: `onTimer` (`öo0000`), `fluxTimer` (`interface.super`).

```
every frame:
if overloaded or venting: onTimer = fluxTimer = 0; return
if DO_NOT_USE_SHIELDS: if shield.on: TOGGLE (off); return
eval.update(...)
if eval.evalDrop and shield.on: TOGGLE (off); fluxTimer = 0; return
if shield.on and KEEP_SHIELDS_ON: return
onTimer = shield.on ? onTimer + dt : 0
if DO_NOT_USE_FLUX: if shield.on: TOGGLE (off); return
active   = threatTotal > 0 and !allPassive_B
imminent = (eval.hasIncoming and eval.minEta < raiseTime + 1) or sinceLastDamageTaken <= 0.5
signal   = active or imminent or missileDir != null or collisionDir != null
if shield.on and !signal and onTimer > 0.5: TOGGLE (off); return              // 0.5 s linger after last signal
if !shield.on or signal: onTimer = 0
lowHull = hp < 50*ord(size)
if (freeFlux >= 0.2*capacity or lowHull) and shield.idle:
    if signal: TOGGLE (on)
elif freeFlux/capacity < 0.5:
    fluxTimer += dt
    if (freeFlux < 0.2*capacity or lowHull) and fluxTimer > 3 and !signal and shield.on: TOGGLE (off); fluxTimer = 0
elif shield.on and allPassive_B and no missile/collision and !imminent: TOGGLE (off)
```

Summary and differences from omni:
- Up on any signal, down 0.5 s after the last one.
- **Cannot be raised above 80 % flux** (unless hull < 50 × ord), but there is **no high-flux release** once up:
  only `evalDrop`, overload and the flags drop it.
- **No `evalDrop` guard on raise**: if `evalDrop` is true while the shield is down, the AI raises it and the next
  eval tick (≤0.1 s) drops it again — a possible oscillation **[as decoded; not verified in game]**.
- Missiles count much earlier for front shields (§1.3: ×0.25 distance, ×10 radius).
- Retreat-specific logic exists but is dead code (`var13` forced false, `:81-88`).

---

## 4. Phase cloak AI (class `Stringsuper` -> `F`, `obf/combat/ai/system/Stringsuper.java`, `obf/combat/ai/F.java`)

Created from the cloak spec's `aiType` (PHASE_CLOAK, `data/shipsystems/phasecloak.system`) via
`M.createSystemAI` (`obf/loading/specs/M.java:922-1005`); the enum-to-class mapping is by obfuscated names, so the
link PHASE_CLOAK -> `Stringsuper` is **[I]** from `BasicShipAI.java:120-123` (it casts the cloak AI to `Stringsuper`).
`F` uses its own `C` eval with range 5000, **non-strict** danger test.

Every action is a **toggle** (`F.java:637-658`), rate-limited to one per 0.5 s. Decisions run every 0.1–0.2 s
(`:36`, `:97-98`). In the text, CLOAK = toggle while uncloaked, UNCLOAK = toggle while cloaked.

```
(F.java:73-635) [V]
if defense disabled: return
cloaked = cloak state IN or ACTIVE; if state OUT: return
if cloaked and STAY_PHASED: return
if cloaked: set DO_NOT_VENT
if DO_NOT_USE_FLUX and cloaked: UNCLOAK
--- every 0.1-0.2 s ---
travel = (!engaged and dist to a move-order target > 1000 and (threatTotal <= 0 or allPassive_A))
      or (no target and !engaged and (phased or speed > 0.5*max) and (threatTotal <= 0 or allPassive_A))
if travel or retreating:
    if !cloaked and hardFluxLevel == 0: CLOAK; return              // cloak to travel
    if cloaked and travel and hardFluxLevel > 0.25 and no missile/collision: UNCLOAK; return
    if cloaked and travel: return
brawler = hullmod tag "phase_brawler" or (not frigate and target size >= own) or own size >= cruiser
if brawler:   (weights S1 M4 L8 over non-decorative weapons)
    reloading = weight of weapons with cooldownRemaining >= 0.7 or regen ammo not full / total weight
    firing    = any non-PD weapon in burst or firing with cooldown 0
    soft = fluxLevel - hardFluxLevel; burstFlux = Σ burstDamage*fluxPerDamage
    if !cloaked and cloak ready:
        if (fluxLevel >= 0.95 and soft > 0.1) or (fluxLevel >= 0.85 and soft > 0.1 and !firing) or (!firing and reloading > 0.49):
            STAY_PHASED 0.25 s, PHASE_BRAWLER_DUMPING_FLUX 0.5 s; CLOAK; return
    elif cloaked and ((DUMPING and soft > 0.03 and freeFlux < 1.25*burstFlux) or (reloading > 0 and hardFluxLevel < 0.8 and soft > 0.03)):
        set STAY_PHASED, DUMPING; return                            // stay cloaked to bleed soft flux / reload
eval: assume all enemy weapons fire if cloaked; burst mode; full 360 eval with projectile horizon = cooldown + 1 s
bigShot = eval.bigShotIn360; armorDps, hullDps from the eval; armor = armor toward primary threat (90° arc)
if eval.minEta > cooldownRemaining + 0.2 and !phased: bigShot-for-danger = false, armorDps = hullDps = 0
critical = armorDps > 3*armor or ((hullDps > 0.2hp and hullLevel < 0.75) or hullDps > 0.33hp) and (!behindTarget or hullLevel < 0.25)
           (cleared in some "phased behind target > 3 s" cases, :315-348)  -> flag IN_CRITICAL_DPS_DANGER
danger = bigShot or armorDps > 0.5*armor or (lowHull[hp<150*ord] and armorDps > 0.125*armor) or near an exploding target
far    = dist(target) - (myR + 0.75*targetR) > 1.2 * attackAI engagement range (AttackAIModule.õ00000, :2045) [I]
cantAfford = freeFlux < fluxPerUse + 0.5*cloakFluxPerSec  (or, cloaked, < 0.5*fluxPerSec); latch until freeFlux >= 2*fluxPerUse + 2*fluxPerSec
if !cantAfford and (!latch or bigShot or lowHull):
    if cloaked or bigShot or far or sinceAttackUncloak >= 2 s or hullDps > 0.5hp:
        if !cloaked and danger: CLOAK
        elif cloaked or danger or no system or system off or system tracker value >= 0.5 [?]:
            if !cloaked and armorDps > 0.125*armor and far and phaseSpeedMult > 0.7: CLOAK
            elif !cloaked and collisionDir and (far or lowHull) and fluxLevel < 0.8: CLOAK
            elif !cloaked and attackRunApproach (far, target not closing, hardFlux < 25% of the speed-penalty level): CLOAK
            elif cloaked and !bigShot and !far and target within 30° of aim and no explosion/overlap
                 and sinceAttackUncloak > rand(10-20 first, then 2-8) and !critical and !attackRun:  UNCLOAK (attack)
            elif cloaked and target overloaded > 3 s / venting > 4 s and !danger and !far and target within ±30°: UNCLOAK
            elif cloaked and !danger and armorDps <= 0.125*armor and !closeAttackRun and target within ±30° and no missile: UNCLOAK
            elif cloaked and no target and !danger: UNCLOAK
else: if cantAfford: latch = true;  if cloaked: UNCLOAK
```

The PHASE_ATTACK_RUN / BACK_OFF flag logic (`:357-473`) steers movement (other agents' scope); it only gates
uncloaking as shown. A separate rule in the behaviour module vents while phased with hard flux > 0.3 (`oO0O.java:111-145`,
vent scope).

---

## 5. Firing and flux in the AI's own decisions

### 5.1 What links firing to shields

There is **no rule that holds fire to keep flux for the shield** in the shield AIs. The links are indirect [V]:
- `AutofireManagerV2` thresholds (§5.2) cap flux spent on guns, and its budget is
  `dissipation − shield upkeep (if on) − cloak flux/s (if on) − system flux/s (if on)`.
- `DO_NOT_USE_FLUX` (set by the threat-flee maneuver `G`, `obf/combat/ai/movement/maneuvers/G.java:75-81`, while not
  facing within 30° of the threat; and maneuver `if`, `movement/maneuvers/if.java:30-33`) turns **flux-using** weapon
  groups off and drops shields (omni unless `KEEP_SHIELDS_ON`) / cloaks.
- Per-shot: `P.shouldFire` refuses when `fluxCostToFire > freeFlux` (`P.java:533`).

### 5.2 `AutofireManagerV2` (`obf/combat/ai/attack/AutofireManagerV2.java:36-231`) [V]

Per weapon group (group metadata from `AttackAIModule.java:1752-1953`): `fluxPS` = Σ derived fluxPerSecond (PD
weapons: mean of burst and sustained flux/s); `hasPD`; `usesFlux` (any weapon with energy/flux cost);
`conserveAmmo` (limited, non-regenerating ammo and not DO_NOT_CONSERVE).

```
every 0.4-0.7 s:
if ship.holdFire: toggle hold fire off
slope = linear-regression slope of fluxLevel over the last 5 s (ship statistics, sampled every 0.75-1.25 s;
        obf/combat/entities/oooO.java:34-41, super.java:44-90)
net = dissipation - (shield on ? upkeep : 0) - (cloak on ? cloakFluxPS : 0) - (system on ? systemFluxPS : 0)
hardMode = (fluxLevel < 0.9 and fluxLevel <= hardFluxLevel + 0.01 and net > 0 and (shield on or phased))
        or (fluxLevel < 0.9 and no shield and not a phase ship and net > 0)
spent = 0
for each group in GROUP INDEX ORDER (the sort at :71-76 sorts an empty list: no-op):
    if DO_NOT_USE_FLUX: if firingAtWill and usesFlux: OFF; continue
    must = hasPD and (missileDir != null or fluxLevel < 0.95)
    if group autofiring and >= 50% (S1/M2/L4 weight) of its weapons are mid-burst (burst>1) or burst beams firing: must = true
    if must: ON; spent += fluxPS; continue
    share = hardMode ? 2.0 : max(0.1, 0.5 - slope)
    fits = !usesFlux or fluxPS < (net - spent) * share
    if hardMode and !fits: fits = fluxLevel < 0.9 and Σ per-shot flux cost < 0.33*freeFlux
    inverted = conserveAmmo and !usesFlux                  // e.g. limited missiles
    if !fits and DO_NOT_AUTOFIRE_NON_ESSENTIAL_GROUPS: if firingAtWill and usesFlux: OFF; continue
    if !eligible(group): OFF; continue                     // see below
    if fits and !inverted: ON; spent += fluxPS; continue
    secs = fluxPS > 0 ? freeFlux/fluxPS * (hasPD ? 1.5 : 1) : 30
    if secs < 10: OFF; continue
    if firingAtWill and slope < 0: keep ON; spent += fluxPS; continue
    thr = 0.2
    big = D.primary (biggest threat), sizes use parent station if a module
    if big and ord(big) >= ord(me):
        d = max(0, ord(me) - ord(big) + 1); thr += 0.07*d
        if me.maxSpeed + 20 > big.maxSpeed or big is fighter: thr += 0.25
    thr = max(0, thr - 5*slope)
    if fluxLevel > thr:                   inverted ? ON : OFF
    elif fluxLevel < max(0.05, thr-0.1):  inverted ? OFF : ON (spent += fluxPS)
eligible(group) (:233-302): false if any STRIKE weapon with ammo and regen < 0.05/s; else weigh weapons with ammo
    (S1 M3 L7): "ok" = PD, non-missile, or missile with ammo > 20 and aimable, or NO_MANUAL_FIRE; eligible iff ok >= rest and ok > 0
```

Note: `inverted` groups (limited-ammo flux-free, typically missiles) fire **only when flux is above the threshold**,
i.e. when the ship is under pressure.

### 5.3 Autofire AI per weapon (`P`, `obf/combat/ai/P.java`) — verification of CAT §13.1 [V]

- **Retarget cadence**: a per-weapon timer, not 0.25–0.5 s. While it has a target: `(0.5 + rand*0.5) × f` with
  f = 0.25 small or PD, 0.5 medium, 1.0 large (0.125–0.25 / 0.25–0.5 / 0.5–1.0 s); without a target 0.05–0.1 s
  (`:48-57`, `:108-115`). The 0.25–0.5 s tracker (`:35`, `:96-99`) only refreshes the friendly-line-of-fire checks.
- **Keep current target** only if it is valid **and currently aimed at** (`o00000(30)` ignores its argument and
  includes the aim test, `:183`, `:603-660`) — there is no 30° slack. If kept but the ship target differs and is in
  range and arc (margin `1.75 r / (2 PI d) * 360` full width), switch to the ship target (`:184-199`, `:354-385`).
- **Search** (`:229-352`): PD/PD_ONLY (not PD_ALSO, not STRIKE): random missile in range (range + missile radius) and
  slot arc + 15 first. PD weapons with regenerating ammo ≤ 10 not full: no ship targets (unless ANTI_FTR: fighters
  only). Ships within range×2+50: skip fighters for STRIKE (unless PD/PD_ONLY/ANTI_FTR), skip fighters for ammo
  missiles (unless DO_NOT_AIM/PD/ANTI_FTR), skip frigates for STRIKE without USE_VS_FRIGATES (stations excepted).
  In range if `dist(mount, center) <= range + effRadius`; lead point inside slot arc + angular margin (DO_NOT_AIM
  ignores arc). Ship target wins when in range and arc; else least turn from the current barrel angle. PD_ALSO:
  missiles only after no ship.
- **Fire** (`shouldFire`, `:527-583`; aim/range `:603-660`): state "aimed" (rechecked every frame until aimed, then
  held until the next retarget); no friendly/hulk in the line (`:475-525`); `fluxCostToFire <= freeFlux`;
  range: `dist(mount, lead) <= range' + effR`, `range' = range - 0.4*effR` if fadeRange <= 0 and range > 300; aim
  tolerance `|barrel - lead| <= 0.75*effR/(2 PI d)*360 + extraArcForAI/2` (large burst weapons also project ship
  rotation over the burst). Phased target: never with ammo weapons or cooldown >= 5 s; AI ships fire only if
  soft flux <= 0.1 and free flux >= 4 × (shot cost / max flux). `USE_LESS_VS_SHIELDS`: hold while the target's shield
  covers the mount and ammo <= 1 or <= 75 % (entry gate 80 %/100 % hysteresis, `:131-161`). Regen-ammo non-PD:
  stop at ammo <= 1, resume at >= 34 % or >= 5 or maxAmmo < 12 (`:162-174`).

---

## 6. Things that set shield flags (outside the shield AIs)

- **Behaviour module `oO0O` — dropping the shield to bleed hard flux** (`obf/combat/ai/oO0O.java:55-155`) [V; stat
  meanings I]:
  ```
  every frame (before the shield AI):
  if (hp < 150*ord and threatTotal > 0) or missileDir or eval360.bigShot (non-strict) or
     eval360.hullDps > hp*(0.01 + 0.01*avgArmorFraction):    clear DO_NOT_USE_SHIELDS  (first three also skip below)
  every 0.25-0.75 s, over the last 5 s of ship statistics:
     backingOff95 = mean of BACKING_OFF indicator > 0.95
     hardNotFalling = slope(hardFluxLevel) > -0.02/s and hardFluxLevel > 0.03
     opening20 / opening5 = slope(distance to nearest enemy frigate+ within 3000) > 20 / > 5 per s
     X = hp*(0.01 + 0.01*avgArmorFraction)
     quiet = !(eval360.hullDps > X) and !(damage taken per s, 5 s mean > X) and !bigShot/missile
             and no hostile missile (dmg >= 5% armor and meaningful) would arrive within T  (N.java:2761-2808),
             T = shield unfoldTime (x0.25 omni; 2 s without shield)
     if no phase cloak and has shield and not skipped:
        if backingOff95 and (hardNotFalling or (shield off and flux > 0.01)) and !opening20 and quiet: DO_NOT_USE_SHIELDS 1 s
        elif opening5 and (same flux condition) and quiet:                                         DO_NOT_USE_SHIELDS 1 s
        elif !quiet: clear
  ```
  i.e. vanilla drops shields to dissipate hard flux only while **backing off / opening the range** with nothing able
  to hit it within the shield raise time.
- `KEEP_SHIELDS_ON`: a fortress-shield-type system AI while its system is on and flux < 0.95
  (`obf/combat/ai/system/_c81.java:83-85`, class `oooo`; identity **[I]**); Neural Link script for the player.
- `DO_NOT_USE_SHIELDS`: ConvulsiveLunge system AI (`api/impl/combat/dweller/ConvulsiveLungeSystemAI.java:102`).
- `DO_NOT_USE_FLUX`: flee maneuvers (§5.1).

## 7. Ship system AIs (broad hint list only)

- Each system's AI comes from its `aiType` in `data/shipsystems/*.system`, built by `M.createSystemAI`
  (`obf/loading/specs/M.java:922-1005`; CUSTOM uses the spec's `ShipSystemAIScript`). Called every frame after the
  shield AI with `(dt, missileDir, collisionDir, target)` (`BasicShipAI.java:422-431`).
- Broad classes by aiType (`data/shipsystems`):
  - movement: BURN_DRIVE (microburn, nova_burst), BURN_DRIVE_TOGGLE (burndrive, combat_burn), MANEUVERING_JETS
    (maneuveringjets, plasmajets), PHASE_DISPLACER (displacer*, skimmer_drone, energy_conversion),
    PHASE_TELEPORTER_2, TEMPORAL_SHELL.
  - defence / flux: FORTRESS_SHIELD, DAMPER_FIELD (damper, damper_omega), FLARE / FLARE_JAMMER, DRONE_LAUNCHER_PD,
    PHASE_CLOAK, ENTROPY_AMPLIFIER (offensive debuff), EMP, CANISTER_FLAK.
  - offence: WEAPON_BOOST (ammofeed), TARGETING_FEED, FAST_RELOAD, AMMO_RELOAD, HIGH_ENERGY_FOCUS (commented aiType
    in its file), LIDAR_ARRAY, MINE_STRIKE, DRONE_STRIKE, INTERDICTOR, ACAUSAL_DISRUPTOR, MOTE_ATTRACTOR.
  - NONE: traveldrive, orion_device, incursion_mode, etc.
- Systems feed the **threat evaluator** through their spec AI hints (`threatAmount/Range/Arc/Angle`,
  `isThreatOnlyWhenCloseToActive`; `api/combat/ShipSystemSpecAPI.java:16-28`): counted when the enemy's system
  cooldownRemaining < 3 s (`D.java:549-563`), and as extra incoming DPS in `C` (`C.java:731-757`).
- Many system AIs set `DO_NOT_VENT` while their system runs (grep `setFlag(AIFlags.DO_NOT_VENT` in
  `obf/combat/ai/system/`).
- Mapping individual obfuscated system-AI classes to aiType names was **not decoded** (enum constant names are
  obfuscated; `M.java:1054-1087`).

---

## 8. Where CAT's model differs from vanilla

### 8.1 Shields (`sim/Defense.kt`, plan §13.9)
1. **CAT `ShieldPlan.NORMAL` = up whenever possible.** Vanilla drops the shield the moment no threat signal remains
   (omni) or 0.5 s after (front), so shields are down between engagements and come up only with an enemy weapon in
   reach and pointing near the ship, a missile/shot inbound, or damage in the last 0.5 s (§2, §3).
2. **Omni high-flux release missing**: vanilla omni drops (and won't raise) above 80 % flux (90 % with a missile
   inbound) once flux has been above 50 % for `ord(size)` s.
3. **Front raise gate missing**: vanilla front shields can't be raised above 80 % flux (hull < 50 × ord excepted).
4. **Overload-avoidance drop (`evalDrop`) missing** (§1.4.2): drops the shield when time-to-overload under current
   fire < 1–3 s and arc armor is clearly better than the free flux; never with low hull and bare armor.
5. **Re-raise latency**: vanilla can't re-raise for 0.35 s after a drop (OUT state); omni misalignment beyond
   activeArc/2 + 60° (+5° vs a phased target) causes a deliberate drop and re-raise.
6. **Omni facing**: snap to the desired angle on raise, then turn at `toDeg(100·mult/r)` deg/s; desired = the
   primary threat, leaned by `min((activeArc−10)·0.6, gap)·0.5` toward the second-biggest threat; the missile
   direction overrides in some cases (§2.1). CAT keeps the omni offset or takes a branch-supplied facing.
7. **Upkeep**: vanilla charges no upkeep on a frame that follows a shield hit (§1.1); CAT charges it every step
   while up. Over-max upkeep turns the shield off in vanilla.
8. **CAT §13.9 shield flicker is CAT's own design, not vanilla.** Vanilla's only hard-flux drop is §6 (backing off /
   opening range with nothing inbound, 1 s flag). CAT's note that vanilla's own check clears its flag "under low
   hull and threat" is incomplete: `oO0O` also clears it every frame for an inbound missile direction, a big
   inbound shot (non-strict 360° eval) or eval hull DPS > hp·(0.01+0.01·armorFrac), and at its interval when any
   missile could land within the raise time. `oO0O` runs before the shield AI in the same frame (§0).

### 8.2 Autofire target choice (plan §13.1, `Volley`)
1. Retarget period is per weapon size (0.125–0.25 / 0.25–0.5 / 0.5–1.0 s; 0.05–0.1 s with no target), not 0.25–0.5 s.
2. The current target is kept only while the barrel is **aimed** at it (no 30° slack).
3. Arc margin for acquisition is `1.75·r/(2πd)·360` full width (≈ 0.875 r/d rad each side) vs CAT's `asin(r/d)`;
   slightly narrower in vanilla. Fire tolerance is `0.75 r/(2πd)·360` + extraArcForAI/2.
4. Phased-target rule is concrete (§5.3), not "mostly".
Otherwise §13.1 is correct (PD order, STRIKE/frigate/fighter filters, range − 0.4 r, friendly line check, flux check,
USE_LESS_VS_SHIELDS at 75 %).

### 8.3 Fire discipline (plan §13.5a, `FireDiscipline`)
1. **No cost sort**: vanilla processes groups in group-index order (the comparator sorts an empty list).
2. **"Groups that cost no flux fire while flux < 0.95" is wrong**: that rule is for groups **containing a PD weapon**
   (and they fire at any flux while a missile is inbound). Flux-free groups simply always fit the budget — except
   limited-ammo flux-free groups (missiles), which use the **inverted** threshold (fire only above it).
3. Budget share is `max(0.1, 0.5 − fluxLevelSlope)`, 2.0 in hard-flux mode (plus a "shot cost < 33 % of free flux"
   pass); net dissipation also subtracts cloak and system flux/s when on.
4. **"− 5 × recent damage" is wrong**: it is **− 5 × the slope of flux level over the last 5 s** (per second). The
   same slope keeps an already-firing group on whenever flux is falling.
5. Size and speed terms use the **biggest threat** (`D.primary`), not the ship target, and the +0.25 applies only
   when that threat is at least the ship's size and the ship is faster (`own max speed + 20 > theirs`) or it is a
   fighter; CAT's `bonus` for enemies applies it always.
6. Missing: burst protection (≥ 50 % mid-burst stays on), the eligibility test (STRIKE limited-ammo groups never
   autofire; missile-heavy groups off), `DO_NOT_USE_FLUX`, `DO_NOT_AUTOFIRE_NON_ESSENTIAL_GROUPS`, PD 10 s × 1.5.
7. CAT lets enemies "fire everything until full"; vanilla enemies run the same discipline.

---

## 9. Not decoded / not verified
- Size-factor switch maps in `D` (threat normaliser, weapon weights) — values read, size mapping inferred.
- `raiseTime` captured at AI construction: true unfold time vs the tracker's initial value (§2).
- Armor-evaluator samples (`obf/combat/ai/new.java`): averaged per-direction values; how they are filled not read.
- Phase AI: the system-tracker gate (`getSystem().getChargeTracker().ö00000() < 0.5`, `F.java:579-583`), the attack-run
  probability and the `AttackAIModule.õ00000()` range meaning are only partly decoded.
- `oO0O` statistics: series identity verified (`oooO.java`), "mean" is Σ samples / summed interval (≈ per-second
  average for damage, ≈ mean level for indicators).
- System-AI class ↔ aiType mapping.
- No in-game test was run for any of this; the front-shield raise/drop oscillation and the dead omni linger are
  reading-only conclusions.
