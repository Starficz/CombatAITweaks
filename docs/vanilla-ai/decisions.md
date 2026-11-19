# Vanilla ship AI: decision layer (spec for a pure re-implementation)

**Everything below is a translation of obfuscated code** from the starsector-knowledge skill, game build
**0.98.5a-RC4** (the user runs RC7; obfuscated class, method and field names, and line numbers, can differ there; relocate by
grepping the string constants and literals quoted here). Citations are `skill-path:line`, where the skill root is
`C:\Users\starf\.claude\skills\starsector-knowledge`. Real class names are given; single-letter and `o/O/0` names
are obfuscated and must never appear in mod code.

Classes involved (real package `com.fs.starfarer.combat.ai` unless noted):

| Role | Real class | Skill path |
|---|---|---|
| Ship AI main loop, `pickManeuver` | `BasicShipAI` | `obf/combat/ai/BasicShipAI.java` |
| Static helpers: target pickers, counts, personality | `N` (obf) | `obf/combat/ai/N.java` |
| **Vent module** (CAT called this the "threat evaluator") | `A` (obf) | `obf/combat/ai/A.java` |
| **Threat evaluator** (`getThreatEvaluator()`) | `D` (obf) | `obf/combat/ai/D.java` |
| Incoming-damage evaluator (`getEval()`) | `C` (obf) | `obf/combat/ai/C.java` |
| Behavior module (back-off rules, DO_NOT_BACK_OFF, shields-down) | `oO0O` (obf) | `obf/combat/ai/oO0O.java` |
| Order response module | `oooO` (obf) | `obf/combat/ai/oooO.java` |
| Maneuver sequence (durations) | `movement.maneuvers.I` (obf) | `obf/combat/ai/movement/maneuvers/I.java` |
| Strafe maneuver (back-off *decision* part only) | `movement.maneuvers.StrafeTargetManeuverV2` | `obf/combat/ai/movement/maneuvers/StrafeTargetManeuverV2.java` |
| Pursue maneuver | `movement.maneuvers.oOOO` (obf) | `obf/combat/ai/movement/maneuvers/_c71.java` |
| Weapon ranges | `attack.AttackAIModule` | `obf/combat/ai/attack/AttackAIModule.java` |
| Per-ship rolling statistics | `com.fs.starfarer.combat.entities.oooO` (obf) | `obf/combat/entities/oooO.java` |
| Time series (avg / slope) | `com.fs.starfarer.combat.entities.super` (obf) | `obf/combat/entities/super.java` |

Conventions used below:
- `ord(x)` = `HullSize.ordinal()`: DEFAULT 0, FIGHTER 1, FRIGATE 2, DESTROYER 3, CRUISER 4, CAPITAL_SHIP 5
  (`api/combat/ShipAPI.java:27`).
- `weight(x)` ("size weight", `N.o00000(Ship)` → `N.Ò00000(Ship,true)`, `obf/combat/ai/N.java:2952-2989`):
  fighter 1, frigate 1, destroyer 2, cruiser 4, capital 8; ×0.25 if `isNonCombat(false)`; ×0.1 drone; 0.1 for a
  `DroneAI`. (The switch map is missing from the decomp; the case→size order was confirmed from the
  `smaller/larger` helpers at `N.java:2625-2661`, which use the same map.)
- `personality(s)` = `ShipAIConfig.personalityOverride` if set, else `ship.getPersonality()` (`N.java:3475-3486`).
- `recklessMode(s)` (`N.ÔO0000`, `N.java:3528-3537`) = (fleet in full assault ∨ ship has an INTERCEPT order ∨ STRIKE
  order on a non-carrier ∨ personality reckless) ∧ ¬`isNonCombat(true)`.
- `radii(s,t)` = `s.collisionRadius + min(targetingRadius(t from s.location), t.collisionRadius)`
  (`N.java:3228-3236`; targeting radius is the sprite-ellipse radius toward the viewer, `N.java:3265+`).
- `disabled(t, a, b)` = `t` overloaded with more than `a` s left, or venting with more than `b` s left.
- Flags: `setFlag(f)` lasts 0.5 s; `setFlag(f, d)` lasts `d` s **only when the flag is new**; re-setting an existing flag
  just resets its timer to 0 and keeps the original duration (`api/combat/ShipwideAIFlags.java:148-200`, `FLAG_DURATION
  = 0.5`). **There is no `IN_DANGER` AIFlag in this build** (enum at `ShipwideAIFlags.java:9-120`).

---

## 1. Main loop (`BasicShipAI.advance`, `BasicShipAI.java:253-449`)

Every frame, in this order:

```
1. if ship.target (weapon target) is hulk/expired: clear it                                   :269-271
2. if MANEUVER_TARGET is hulk/expired/piece and current maneuver is Strafe/Pursue/`return`:
       clear maneuver sequence  (forces pickManeuver at step 13)                              :273-283
3. aiFlags.advance(dt)                                                                         :287
   pickAttackModeIfNeeded(dt)  -> no effect: attackMode is always forced to Ô00000 ("default") :192-241
4. threat response  = threatEval.Ó00000(dt)   [D, interval 0.25–0.5 s, randomized start]       :295, D.java:55-56,83-221
   (null for fixed-location / station-slot ships). BIGGEST_THREAT flag 0.1 s = biggest threat. :300-303
   if not retreating and response != null:
       response.maneuver == null: if current maneuver is `Y` and Y.angle <= 90 -> cancel it    :307-318
       else if current maneuver != last response: setManeuver(response)                        :319-322
5. sequence.advance(dt)   (maneuver runs; ends on timeout or target hulk, see §3.6)             :325
6. collision checks every 0.0501–0.0835 s (every frame while avoiding):                        :78, 326-346
   mine-trigger proximity flag, ship collisions, missiles, asteroids (movement layer, out of scope)
7. ventModule.advance(dt, target)      [A, interval 0.5–1.0 s]                                  :348
8. fighterPullbackModule (carriers)    [E]                                                      :349-351
9. behaviorModule.advance(dt)          [oO0O, interval 0.25–0.75 s]                             :353
10. maneuver direct control OR flocking + engine AI (movement, out of scope)                    :354-394
11. attackAI, shieldAI, eval (C, interval 0.05–0.1 s), ship system AI                          :396-431
12. (nothing)
13. if sequence is empty: pickManeuver()                                                        :433-435
```

So a new decision (`pickManeuver`) happens only when the current maneuver times out, its target dies, the
threat response replaces it, or `cancelCurrentManeuver()` is called (`BasicShipAI.java:603-606`). If
`pickManeuver` finds no target it sets nothing and is re-run the next frame.

### 1.1 Maneuver duration (`setManeuver`, `BasicShipAI.java:613-621`; sequence `I.java:94-120`)

```
duration = base + uniform(-0.5, +0.5);  if duration < 0.5: duration = 0.5
maneuver ends when elapsed > duration, or its target (Strafe / Pursue) is a hulk
on end of a Strafe / Pursue / AttackRun: MANEUVER_TARGET := its target for 1 s       (I.java:48-52)
```

The base durations used by `pickManeuver` are listed per branch in §3. **CAT's "2–4 s" is wrong in general**: most
fleet-fight strafes are 2 s (1.5–2.5), but the "alone with the target" strafe is **8 s (7.5–8.5)** or 5 s, pursuits
1.5 s / 3 s / 1–2 s, flux holds 3 s, explore 2–4 s.

### 1.2 Target re-pick *inside* a strafe (CAT missed this)

`StrafeTargetManeuverV2.o00000(dt)` (`StrafeTargetManeuverV2.java:370-405`), every 0.5–1.0 s
(`IntervalTracker(0.5, 1.0)`, `:47`):

```
if ai.keepTarget()  (forceTarget: order target / targetOverride):  only recompute strafe side
else:
    MANEUVER_TARGET := current target, 1 s            (refreshed every 0.5–1 s -> effectively continuous)
    pick = clusterPicker(ship)                         (§2.1)
    badTarget = false
    if pick != null:  target := pick.target; badTarget := pick.badTarget      (target CAN change mid-maneuver)
    radii and hold range recomputed for the new target
```

Consequences for CAT:
- `BasicShipAI.target` (the field `VanillaTarget.kt` reads first) is only written by `pickManeuver`; after an in-strafe
  switch it is **stale** for the rest of the maneuver (up to ~8.5 s).
- `MANEUVER_TARGET` is **not** "only set for 1 s as a maneuver changes" (VanillaTarget.kt doc comment): a running
  strafe refreshes it every 0.5–1 s with the target it had *before* the re-pick, so it lags a switch by one interval.
  When `keepTarget()` is true it is not refreshed (expires after 1 s) — then the field is right.
- Recommended order for `VanillaTarget.of`: `MANEUVER_TARGET` if present, else the `target` field. (The exact live
  value is the current maneuver's target, `getCurrentManeuver()` then the maneuver's `o00000()` → `Öo0000`,
  `StrafeTargetManeuverV2.java:673-675`, but that needs obfuscated-name reflection; not recommended.)

---

## 2. Target choice

### 2.1 Cluster picker (`N.oO0000(ship)` → `N.o00000(ship, N.oo.new, false, null)`, `N.java:1620-1860`)

```
interceptTarget = ship's INTERCEPT order target if surface distance < 2950          :1638-1656
candidates = enemy ships e (owner != ship.owner, owner != 100) with
    not hulk, not shuttle pod, not ignored, targetable
    fighters: only wing leaders, not retreating; skip if within its carrier's radius+700 and carrier pulls fighters back;
              skip if ship is a frigate and (dist - ship.radius) < 750, or a destroyer and < 1250
    drones: never candidates
    ord(e) >= ord(ship) - 2  OR e is a destroyer OR e is a station module      (so cruisers ignore fighters,
                                                                                capitals ignore frigates and fighters)
    not a "module_hull_bar_only" station module
    center distance < 2200                                                     :1663-1715
if no candidates:            return interceptTarget (badTarget=false) or null
if exactly one candidate:    return interceptTarget or **null** (-> fallbacks below pick, usually the same ship)
centroid = Σ e.loc·sizeNum(e) / Σ sizeNum(e)      (Misc.getSizeNum)
for each candidate e:
    exposed(e) = for every other candidate e2: dot(unit(centroid - e), unit(e2 - e)) > 0
                 (no other candidate lies "outside" e)
    minDot(e)  = smallest such dot (only fully computed when exposed)
    nearest    = nearest non-drone candidate
    facing     = among exposed e: the one minimizing angleDiff(angle(centroid -> e), angle(e -> ship))
                 (the exposed ship on our side of the enemy group)
result.target = facing; result.nearest = nearest; result.badTarget = (minDot(nearest) < 0.5)
if not AVOIDING_BORDER and facing != MANEUVER_TARGET and nearest != facing:
    result.target = nearest; result.badTarget = true (false if both are modules of the same station)
if recklessMode(ship): badTarget = false
if interceptTarget: target = interceptTarget, badTarget = false
```

So: **the target is the nearest qualifying enemy within 2200, except that a ship already on the exposed, facing
enemy keeps it.** `badTarget` is true whenever the target is not that exposed facing ship (or it is, but another
enemy sits more than ~60° off its centroid direction). `badTarget` matters a lot: it makes the strafe back off (§4.4).

### 2.2 `pickManeuver` target order (`BasicShipAI.java:806-934`)

```
forceTarget = false; badTarget = false
orders = orderResponse.ö00000()                    (§6; null = "free to fight")
if orders != null:
    if targetOverride valid:                        target = targetOverride; forceTarget = true
    elif orders.targetShip has modules:             target = module picker (N.o00000(ship,new,false,ship)); forceTarget
    elif orders.targetShip targetable:              target = it; forceTarget = true
    else:                                           free pick (below)
    carrier auto-escort per assignment (§3.2)
    if orders.maneuver != null: setManeuver(orders.maneuver, orders.duration); return
if free pick:
    pick = clusterPicker(ship)
    if pick: target = pick.target; badTarget = pick.badTarget
    else:
        if cruiser or capital: target = nearest enemy cruiser/capital (not AVOID-task targets),
                               dropped if dist > maxFiringRange + 500                         N.java:648-675
        if target == null:
            frigate:  target = nearest enemy ship incl. fighters, not drones, within maxAttackRange (N.java:753-777,912-922)
                      if it is a fighter within its carrier's radius+700 and the carrier pulls fighters back:
                      target = nearest non-fighter enemy                                       N.java:617-646
            others:   target = nearest non-fighter enemy (any size)
            drop if dist > maxAttackRange; then nearest fighter (dropped if > maxAttackRange)   N.java:936-959
        if target == null: nearest enemy incl. fighters within maxAttackRange (no AVOID filter)
    if targetOverride valid: target = targetOverride; forceTarget = true
    if target not alive / not in engine: target = null
targetOverride = null              <- one-shot: ShipAIPlugin.setTargetOverride lasts ONE pick      :928
if target not visible (fog, and not among seen enemies): ExploreManeuver, 2 + U(0,2) s; return     :929-934
maxAttackRange = +inf      (it is 3000 only during this pick when an assignment < 2000 away had an enemy within 3000,
                            oooO.java:327-335)
if target == null: return (re-pick next frame)
```

"AVOID filter" (`N.Object(ship,e)`, `N.java:220-261`): skip enemies that are targets of an AVOID task, unless the ship is
retreating, is ordered to avoid exactly that one, or has an escort order.

**CAT correction (§5.1 of v2-plan):** the 2200 picker's size rule is right, but (a) destroyers are always included,
fighters are wing leaders only and excluded when close (frigate 750 / destroyer 1250 surface distance); (b) with only
one candidate it returns null and the fallback runs — for a cruiser/capital the fallback is the nearest cruiser/capital
within max range + 500, which can be a *different, farther* ship than the lone frigate inside 2200; (c) the "flank
target it is already on" is precisely "the exposed ship facing us, if it is already MANEUVER_TARGET"; (d) the target can
switch every 0.5–1 s inside the strafe (§1.2), not only every 2–4 s.

---

## 3. Maneuver choice (`pickManeuver` after the target, `BasicShipAI.java:628-1596`)

### 3.1 Pre-target branches (checked first, in order)

| Condition | Maneuver | Base duration | Cite |
|---|---|---|---|
| fixed location | hold (`maneuvers.private`) | 3 | :630-631 |
| station slot | station maneuver `OOOo` + target picked as in §2.2 | 3 | :632-691 |
| an AVOID task target within 3500 (nearest), and orders are not retreat / state `Ó00000` | move away: point 2000 out, bearing away ±45° random (relative to nearest enemy if that is > 2500 away); or the order's location | 3 | :707-766 |
| not retreat-ordered, no DO_NOT_AVOID_BORDER, within `max(500, maxGunRange/2 + 300)` of a map edge (100 if escorting) | AVOIDING_BORDER flag 5 s (2 s escort); strafe target at range 1200 (or move to map centre) | 5 | :768-804 |
| orders give a maneuver (move-to, escort, retreat …) | that maneuver | order's | :855-858 |

### 3.2 Auto-escort (`BasicShipAI.java:1011-1036`, picker `N.Òo0000` `N.java:2349-2455`)

```
eligible = !fullAssault && !interceptOrder && !strikeOrder(non-carrier or COMBAT hint) && !retreating
           && ( (!isNonCombat(true) && personality not reckless/aggressive && !recklessMode && !needsHelp(ship))
                || carrier(>=66% bays, no NO_AUTO_ESCORT) )
           && !(carrier with SEARCH_AND_DESTROY assignment) && !MOVEMENT_DEST flag
escortee = nearest friendly X with: not fighter/drone/module/phase, ord(X) >= ord(ship),
           center dist <= 1000 (2000 carrier) + radii, needsHelp(X), X not already escorting ship,
           non-carrier: ship is X's nearest smaller-or-equal friendly within 1000+radii that does not itself need help;
           and nobody is currently escorting ship
needsHelp(X) (N.public, :2436-2455) = combat time >= 20 s && !recklessMode(asker) &&
           (X overloaded/venting || engines disabled || X.flux > 0.9 || X.hull < 0.25 || X is a CAPITAL || NEEDS_HELP flag)
if escortee and (ord(escortee) > ord(ship) or carrier): EscortTargetManeuverV3, 2 s (3 carrier); return
```

Note: after 20 s every capital "needs help", so the nearest smaller steady/cautious/timid friendly within ~1000 of a
capital escorts it. NEEDS_HELP is set by the threat evaluator (§5.2) and by `C` when the shield is about to fail
(`C.java:352-365`).

### 3.3 Inputs computed for the target (`BasicShipAI.java:941-1090`)

```
selfNC = ship.isNonCombat(true); selfNC2 = ship.isNonCombat(false); tgtNC = target.isNonCombat(false)
harass = (direct order HARASS) or (assignment HARASS)                                          :947-964
recon  = direct order RECON (unused afterwards)
aggr   = personality aggressive; reck = reckless; rMode = recklessMode(ship)
intercept = INTERCEPT order; strike = STRIKE order && (!carrier || COMBAT hint)
if (cautious|timid|selfNC2) && (selfNC2 || !tgtNC) && !aggr && !reck && !rMode && ord(ship) <= ord(target): harass = true
pressHard = (aggr|reck|rMode) && !selfNC2  -> harass = false                                   :986-989
if !config.backingOffWhileNotVentingAllowed: harass = false   (automated ships, see §4.6)
dist = |ship - target|
tgtDown   = disabled(target, 5, 5)                    (overloaded or venting > 5 s left)
selfDown  = ship overloaded or venting
selfHigh  = ship.fluxLevel > 0.7
fluxAdv   = ship.fluxAvailable >= target.fluxAvailable      (absolute flux capacity left)
tgtHigh   = target.fluxLevel > 0.8
smaller   = ord(ship) < ord(target)
r         = radii(ship, target)
friendsBlocking = # friendly non-fighter ships (ord >= own-2, bomber or module) within ±45° of the bearing to the
                  target and within dist                                                       N.java:2693-2719
friendsBeyond  = # friendly non-fighter ships within ±30° of the bearing, farther than dist + their radii, < 3000
behind   = dot(unit(ship - target), target.facingVec) < -0.25        (we are behind the target)
tThreat  = threatRange(target) (§5.2, D.Oo.Õ00000: max weapon range + projectile fade, ≥ 300)
```

### 3.4 Desired range `R` (passed to the strafe as its "range"; the hold distance is `R + r`, §4.3)

Ranges from `AttackAIModule` (`AttackAIModule.java:1720-2019`, recomputed continuously):

| Name | Getter | Meaning |
|---|---|---|
| primaryRange | `Ó00000()` | range of the best-scoring weapon group (CAT §5.2 steps 1–3 are right) |
| gunRange | `õ00000()` | range of the best-scoring group that is not missiles-only (2000 if none) |
| maxGunRange | `Oo0000()` | longest non-missile weapon range |
| **minWeaponRange** | `private()` | **shortest** non-PD weapon range (missiles included), ≤ system threat range (threat > 4), ≤ gunRange |
| shortestForward | `super.super()` | shortest range among weapons able to point forward, ≤ 0.9·maxGunRange, ≤ system threat range, ≤ gunRange |
| missileRange | `String()` | shortest missile range (gunRange if none) |
| hasGuns | `ÕO0000()` | has a non-missile, non-PD (or narrow-arc PD) weapon |
| maxRange | `do()` | longest range of anything |

```
R = attackingGroup != null ? attackingGroup.range : primaryRange       (attackingGroup range: not decoded)   :1053-1057
defensive = (steady|cautious|timid|selfNC2) && (selfNC2 || !tgtNC) && !aggr && !reck && !rMode && !intercept  :1060-1067
missileBoat = !hasGuns && missileRange > minWeaponRange && defensive
if R > gunRange && !missileBoat: R = gunRange
if missileBoat && system threat > 0 covering forward: R = min(R, 0.75·(sysThreatRange − 0.75·radius))
PRESS: if !selfDown && hasGuns && (tgtDown || (!selfHigh && (fluxAdv || tgtHigh))):  R = minWeaponRange   :1086-1088
R = min(R, tThreat + 200)                                                                      :1090-1091
if harass && !selfNC:                                                                           :1092-1121
    if !HARASS_MOVE_IN and behind and friendsBeyond > 0: set HARASS_MOVE_IN for 3 + ord(ship) s
    if HARASS_MOVE_IN: R = max(maxGunRange, R); harass = false
    else:              R = tThreat + clamp(0.7·(maxGunRange − tThreat), 50, 200)   (200 if maxGunRange <= tThreat)
if pressHard: R = max(100, min(max(0.7·shortestForward, shortestForward − 200), R))             :1123-1128
if carrier && !hasGuns: f = min(missileRange, strikeWingRange·0.9 (min 1500));                 :1130-1146
    R = f > gunRange ? (defensive ? max(1500, 0.8f) : 0.8f) : 2000
if !pressHard && !harass: R -= 100                                                              :1148-1150
```

(`HARASS_MOVE_IN_COOLDOWN` is read but never set anywhere in this build.)

**CAT correction (§5.2):** the PRESS line is the big one — whenever the ship is not overloaded/venting, has guns, its
flux ≤ 0.7, and it has at least as much flux capacity left as the target (or the target is above 0.8, or the target is
overloaded/venting > 5 s), it closes to its **shortest non-PD weapon range**, not "min(primary, gun)". The range is
also capped at the target's threat range + 200, reduced by 100 for non-aggressive ships, and clamped to the shortest
forward weapon for aggressive/reckless/reckless-mode ships. The "up to 200 closer" press-in of CAT step 7 exists, but
is applied later inside the strafe (§4.3) and is ×0.25 for steady/cautious/timid.

### 3.5 Branch order after `R` (`BasicShipAI.java:1152-1590`)

`var1` below is the last constructor argument of `StrafeTargetManeuverV2` ("allow vent stand-off", stored as
`interface.new`; false for harass and noncombat ships; only effect decoded: enables the SAFE_VENT stand-off of §4.5).
`Strafe(range, side?)` = `StrafeTargetManeuverV2(ship, target, badTarget, 0, range, …)`.

```
B1  friendsBlocking > 0:                                                                         :1168-1202
      sides: friendly weight in 179° half-arcs left/right within 2·radius+500 (+300 cruiser, +700 capital)
      if selfNC: R = tThreat + r + 1200 (≤ wing range); var1 = false
      if left != right: Strafe(R, side toward the larger weight), 2 s; return
      if dist < R + 1000: Strafe(R), 2 s; return
B2  if selfNC && !tgtNC: R = tThreat + r + 1200 (≤ wing range); var1 = false                     :1209-1217
B3  FLUX HOLD: selfHigh && (!fluxAdv || smaller) && !tgtDown: Strafe(R), 3 s; return             :1219-1224
B4  SELF DOWN: selfDown: Strafe(max(R, dist − 200 − r)), 3 s; return                              :1226-1232
    keepDistance (var155) = R > tThreat > 0 (we outrange it)                                      :1234-1269
        false if tgtDown; true if selfNC && (!tgtNC || target is a carrier and we are not);
        false if !selfNC && (tgtNC || target retreating); true if harass; false if rMode; true if BACK_OFF flag
    enemyAhead = enemy weight (no fighters/modules) in 120° arc toward target within dist + 1000
    friendAhead = friendly weight (no fighters/modules, excl. self) in 150° arc toward target within dist + 1500
    if friendAhead <= 0: behind = false
B5  CAUTIOUS ADVANCE (var64) =                                                                    :1279-1305
        (enemyAhead > friendAhead + max(5, weight(ship)) && dist < max(tThreat, R) + r + 750)
     || any enemy weight in the 170° rear arc within max(1500, dist + 500)
     || (any enemy other than target, no fighters/modules, within max(1500, dist+500) of the target in the 190° arc
         facing us) && dist < max(2000, 2R)
     || eval.Õ00000()          (C: incoming damage the shield cannot cover; not fully decoded)
     ; false if rMode
    if B5: Strafe(max(R, dist − 200 − r)), 2 s; return
    (in a multi-ship fight B5 is the common case: the hold distance creeps in by ≤ 200 + r per 1.5–2.5 s pick)
    if rMode: intercept = true
    V = aim-offset helper (maneuvers.V); turnOk = !V.Õ00000()    (exact meaning not decoded)      :1311-1313
    noPursue = DO_NOT_PURSUE || BACK_OFF                                                          :1314-1315
    (ALLOW_OLD_STRAFE = false, so the big guard at :1316-1328 is always true; :1587-1590 is dead)
B6  target within 60° of our facing && dist < max(tThreat, R) + r + 1500:                         :1329-1346
      sides as in B1; if they differ: Strafe(max(R, dist − 200 − r), side), 2 s; return
B7  if !tgtDown:
      FAR = dist > R + r + min(R, 1000)
      if FAR:
         escaping = enemy fleet goal ESCAPE; separating = target's closing rate < 0
         if !noPursue && (behind || (target frigate && !keepDistance && (U<0.5 || escaping))
                          || (threat <= 3.5 && (separating || ship not frigate || escaping))):     :1364-1386
             Pursue (maneuvers.oOOO, speed factor 1, or 0.25 if keepDistance && dist < R+r+500)
               — or, if turnOk, Strafe(max(200, 0.5R));  duration 3 s if target frigate && !keepDistance, else 1.5 s
         else: Strafe(max(R, min(tThreat + 500, dist − 300 − r))), 2 s                          :1388-1411
      NEAR (not FAR):
         chaseFleeing = ord(ship) >= ord(target) && target moving backward (dot(vel̂, facing) < −0.1)
                 && target.maxSpeed + 50 > ship.maxSpeed && enemyAhead <= weight(target)
                 && dist > R + r && target == nearest enemy (≥ frigate) within dist + 200 && U > 0.25   :1417-1423
         if chaseFleeing && !noPursue: Pursue, 1 + U(0,1) s; return                              :1555-1560
         if PHASE_ATTACK_RUN or PHASE_ATTACK_RUN_IN_GOOD_SPOT: Strafe(R), 3 s; return             :1454, 1548-1552
         fast = maxSpeed > 100 + U(0,50)
         if !noPursue && U <= 0.33 && fast && dist − r >= 250 && no front shield && not capital:
             Strafe(R), 5 s                                                                       :1495-1499
         else: Strafe(R), 8 s                                                                     :1503-1507
B8  if tgtDown:                                                                                   :1563-1584
      keepDistance or turnOk: Strafe(max(200, 0.5R)), 2 s;  else Pursue, 2 s
```

All other branches in the decomp (`attackMode` `new`/`Ó00000`, maneuvers `H`, `if`, `oOOo`, `return`) are unreachable
in this build because `attackMode` is forced to the default at `BasicShipAI.java:238-240`, `ALLOW_OLD_STRAFE` is false
and `var78/var80/var173` are hard-coded false.

CAT's notion of "harass mode" maps to §3.4's harass block plus `keepDistance`; vanilla has no separate harass maneuver.
`AttackRunManeuver` and `RetreatManeuver` are never chosen by `pickManeuver` (RetreatManeuver comes only from a retreat
order, §6).

---

## 4. Back-off and press decisions

### 4.1 Who sets the flags

| Flag | Set by | Condition | Duration | Cite |
|---|---|---|---|---|
| BACK_OFF | vent module A | flux > 0.7 continuously for T (T = U(4,10) s, re-rolled whenever flux ≤ 0.7) && hull ≥ 150·ord && threat ≤ 3.5 && hard flux > 0.5 && not avoiding collision | 0.5 s (re-set every 0.5–1 s) | A.java:43-48, 437-441 |
| BACK_OFF | behavior oO0O, "too far ahead of friends" | §4.2 | 1 s | oO0O.java:235-301 |
| BACK_OFF | behavior oO0O, "stalled outside range" | §4.2 | 1 + U(0,5) s | oO0O.java:220-233 |
| BACK_OFF (+MIN_RANGE 3700 + max(0, wingRange−1500), STANDING_OFF_VS_SHIP_ON_MAP_BORDER) | oO0O | target (or its carrier) is an engine "corner cheese" target | 1 s | oO0O.java:303-322 |
| BACK_OFF | StrafeTargetManeuverV2 | eval sees incoming damage outside the shield arc it can cover | 0.1 s | StrafeTargetManeuverV2.java:637-639 |
| BACK_OFF | phase cloak AI `F` | phase ship (out of scope) | 2 + U(0,2) | F.java:386 |
| DO_NOT_BACK_OFF | oO0O, "battle clearly lost" (fleet flag `isCanForceShipsToEngageWhenBattleClearlyLost`, not simulation) | enemy strength > 4× own and ≤ 4 own ships; or > 2× and strength of own ships deployed ≥ 60 s > 0.75× own and ≤ 4 deployed; or own side has 1 ship deployed and it is a frigate | 1 s | oO0O.java:158-192 |
| DO_NOT_BACK_OFF + DO_NOT_BACK_OFF_EVEN_WHILE_VENTING | vent module A | on venting with no danger at all and vent time < 3 s | vent time | A.java:350-353, 411-414 |
| DO_NOT_BACK_OFF | system AI `system.A` | system-specific | 5 | system/A.java:570 |
| BACKING_OFF, DO_NOT_PURSUE | StrafeTargetManeuverV2 | while it is in back-off mode (§4.4) | 0.5 s | :1032-1035 |
| BACKING_OFF | maneuver `if` | (unreachable from pickManeuver) | 0.5 | if.java:46 |
| MANEUVER_RANGE_FROM_TARGET | Strafe (hold distance, §4.3); Pursue (`max(0.75·optimal + 0.75·(r1+r2), its range)`, ≤ 1000 + …) | 0.5 s, refreshed every frame | StrafeTargetManeuverV2.java:1163; _c71.java:241-252 |
| HARASS_MOVE_IN | pickManeuver | §3.4 | 3 + ord | :1093-1100 |
| SAFE_VENT, SAFE_FROM_DANGER_TIME | vent module A | §5 | vent time / 1 s | A.java:387-397, 432 |
| NEEDS_HELP | threat eval D; eval C | §5.2; shield about to fail | 0.5 | D.java:206-211; C.java:364 |

Readers: BACK_OFF → `keepDistance` and `noPursue` in pickManeuver (§3.5) and back-off mode in the strafe (§4.4);
DO_NOT_BACK_OFF cancels the strafe's back-off and relative-flux retreat (§4.4).

### 4.2 Behavior-module back-off rules (`oO0O.o00000`, interval 0.25–0.75 s)

Statistics are sampled every 0.75–1.25 s into 20-sample series (`entities/oooO.java:25-84`); `avg(series, 5 s)` =
Σ samples / Σ sample durations over the last ~5 s, `slope` = least-squares slope (`entities/super.java:45-90`).
Series: BACKING_OFF fraction, distance to nearest enemy ≥ frigate within 3000 (minus 0.75·radii, capped 3000), hard
flux, damage taken, damage dealt.

`tgt` (`oO0O.java:749-756`) = ship's weapon target if any, else MANEUVER_TARGET, else nearest non-fighter enemy.

**Stalled-outside-range** (`:220-233`):
```
if tgt && avg(BACKING_OFF,5s) < 0.01 && series full (20 samples) && −2 < slope(nearestDist,5s) < 5
   && enemy fleet not ESCAPE / full retreat
   && maxRange + targetingRadius(tgt, incl. shield) + 0.75·radius + 100 < dist(tgt) < 3000:
       BACK_OFF for 1 + U(0,5) s
```
(Purpose unclear from code; read literally: a ship sitting still just out of range backs off. Verify in traces.)

**Too-far-ahead-of-friends** (`:235-301`):
```
lowHull = hitpoints < 150·ord(ship)
if tgt && ((personality not aggressive/reckless after recklessMode mapping) || lowHull)
   && !(we are behind tgt: dot(unit(ship−tgt), tgt.facing) < −0.67, or tgt's fleet escaping and dot < 0)
   && ship not phase && our enemy fleet not escaping/full retreat && tgt not fighter
   && ord(ship) < ord(tgt) && (tgt is combat || ship noncombat)
   && !disabled(tgt, 3, 4) && !(tgt phased && tgt.flux > 0.8)
   && tgtSpeed < ship.effectiveMaxSpeed + 30       (tgtSpeed = cruise ×2 if phase & hardFlux<0.2, + system avg speed)
   && !(avgDealt(5s) > 3·avgTaken(5s) && avgDealt > 33·ord(tgt) && !lowHull):
       for each own deployed non-fighter ally a ≠ ship, alive, combat, not escorting ship, whose target is null or tgt,
           with |a − tgt| <= 4000:   d_a = |a − tgt| − a.maxGunRange ;  weighted by weight(a)
       mine = |ship − tgt| − ship.maxGunRange
       T = 300 (cautious 100, timid 10); ×0.5 if no shield and no phase cloak
       if Σw > 0 and avg(d_a) − mine > T and avg(d_a) > T:  BACK_OFF 1 s
```
Applies to steady, cautious and timid ships (and anyone at low hull) facing a bigger target that is not running away.

### 4.3 Hold distance inside the strafe (`StrafeTargetManeuverV2.java:96-98, 1050-1086, 1130-1163`)

```
hold = R + r                                       (null.Object; R from §3.5)
if not backing off (§4.4) and not vent stand-off:
    press = 200 · min(1, max(0, tgt.flux − ship.flux) · k)                 N.java:112-141
        k = 4 if tgt noncombat & ship combat; 0 if ship noncombat & tgt combat;
            else by ord(tgt) − ord(ship): ≤0 → 4, 1 → 2, ≥2 → 1
    press ×= 0.25 for timid, cautious, steady
    hold = max(200 + r, R + r − press)
if tgt.hullLevel < 0.35: hold = max(hold, ship.radius + (explosionRadius(tgt) + X·(1 − hull/0.35))·s)
    X = 400 if tgt closing faster than 20 and (no shield, shield off or flux > 0.95) else 200;
    s = 0.5 + 0.5·flux if shield on, else 1
BACK_OFF_MIN_RANGE / BACK_OFF_MAX_RANGE flags clamp hold
station target (not overloaded): hold = min(R + r, max(300 + r, 0.75(R + r)))  unless ordered against it
MANEUVER_RANGE_FROM_TARGET := hold (0.5 s)
```

### 4.4 Back-off mode and relative-flux retreat (`StrafeTargetManeuverV2.Ô00000`, `:849-1035`) — decoded

Evaluated every frame the strafe runs.

```
tgtDisabled = disabled(tgt, 3, 4) || (tgt phased && tgt.flux > 0.8)
crOff = crOffset(ship) (N.ô00000, N.java:3508-3526):
        rem = max(0, peakCRduration − timeDeployedForCR); base = min(90, noCRLossSeconds)
        o = (1 − min(1, rem/base))·0.4 ; if o > 0: o += max(0, 0.6 − CR)·0.4 ; ×0.5 for cautious/timid
        ×0.25 more for phase ships
thr = hardFluxThreshold(ship, tgt) (static o00000(Ship,Ship,bool,bool), :778-842)
        base / per-size step / floor by personality (personality only — NOT recklessMode):
            reckless 0.8/0.05/0.5, aggressive 0.8/0.15/0.3, steady 0.5/0.15/0.2, cautious & timid 0.3/0.15/0.1,
            other 0.5/0.15/0.2
        thr = max(floor, base − step·(ord(tgt) − ord(ship)))  if tgt is larger (size diff = 0 if tgt noncombat & ship combat)
        phase cloak: thr = min(thr + 0.1, 0.8); PHASE_ATTACK_RUN_IN_GOOD_SPOT: +0.25 (≤0.8); PHASE_ATTACK_RUN: +0.25 (≤0.8)
thr += crOff
if INTERCEPT order and tgt is the intercept target: thr = min(0.85, thr + 0.2)

backOff = BACK_OFF flag
if (ship.flux > 0.9 + 0.2·crOff || ship.hardFlux > thr) && !tgtDisabled: backOff = true
backOff |= badTarget                                           (§2.1 — CAT missed this)

relFlux = false                                                (CAT's "condition not decoded")
if tgt && !tgtDisabled:
    if ship.flux > tgt.flux + 0.1 + crOff && ship.flux > 0.5 + crOff:                                  relFlux = true
    smallTgt = (ord(tgt) < ord(ship) || tgt noncombat) && ship combat
    if ship.hardFlux > tgt.hardFlux + 0.25 + crOff && !smallTgt && ship.flux > tgt.flux + 0.1
       && (!PHASE_ATTACK_RUN || ship.hardFlux > 0.5):                                                    relFlux = true
    hysteresis: if avg(BACKING_OFF, 5 s) > 0.5 && (slope(nearestDist,10 s) > 0 || slope(nearestDist,2 s) > 0)
       && !smallTgt && ship.flux > 0.015 (0.05 carrier not pulling fighters back)
       && (ship.hardFlux > tgt.hardFlux || ship.hardFlux < 0.2):                                         relFlux = true
    if PHASE_ATTACK_RUN_IN_GOOD_SPOT: relFlux = false
enemyBehind = any enemy (ord ≥ own−2, destroyer, bomber or module; wing leaders) in the 150° arc centred on our
              rear within max(1500, dist + 500)          (`class.Object`, recomputed every 0.5–1 s, :151-162, 407-413)
shieldCovers = shield arc can cover both the target and the biggest other threat (õÔ0000, :558-665; true w/o threats)
if enemyBehind && !recklessMode:  backOff |= !shieldCovers;  backOff |= relFlux          <- THE CONDITION
if !config.backingOffWhileNotVentingAllowed && !overloaded/venting: backOff = false
backOff |= (overloaded or venting) && !DO_NOT_BACK_OFF
if tgt is a station && recklessMode: backOff = relFlux = false
if DO_NOT_BACK_OFF: backOff = relFlux = false
ventStandOff (§4.5) -> backOff = relFlux = false
phase ship, not capital, not overloaded/venting, dist > hold/2: ventStandOff-like override (no back-off)  :1025-1027
if (backOff || relFlux) && !override && !stationTarget: set DO_NOT_PURSUE, BACKING_OFF
```

What each causes (decision summary; the motion itself is the movement agent's scope):
- `backOff` (any cause: flux threshold, BACK_OFF flag, badTarget, overload/vent) removes the press-in (hold = R + r)
  and selects the movement branch by `:1164-1170`:
  ```
  normal = ventStandOff
        || (!backOff && (!overloadedOrVenting || (DO_NOT_BACK_OFF_EVEN_WHILE_VENTING && dist >= explosionClear + 100)))
        || (dist >= hold && ship is not a frigate and not a destroyer)
  else -> FLEE: thrust away (back-off direction if an enemy is behind / badTarget / !shieldCovers, else directly
          away from the target ±15°)                                                        :1382-1405
  ```
  So in back-off mode **frigates and destroyers flee at any range**; cruisers and capitals flee only inside R + r and
  otherwise close to R + r. This contradicts CAT §13.8's reading ("a flux back-off holds range") and its steady-Shrike
  trace; a likely explanation for the trace is a DO_NOT_BACK_OFF source (e.g. the "battle clearly lost" rule of §4.1,
  which fires constantly in small battles with ≤ 4 ships deployed and a 2–4× strength gap) or the Shrike's maneuver
  not being a strafe on the CAT ship. Verify with a trace that logs DO_NOT_BACK_OFF and BACKING_OFF.
- In the normal branch, `relFlux`, `badTarget`, `!shieldCovers` and the armor-turn flag block approaching
  (`:1197, 1217`) and trigger the "move away" sub-branch (`:1256-1271`, unless DO_NOT_BACK_OFF; also taken when closer
  than hold − 100 or, once there, whenever the target threatens us): if the target is more than 30° off the nose, or an
  enemy is behind, the ship moves away (back-off direction or straight away from the target); otherwise it reverses.
  Note `relFlux` does this even when there is **no** enemy behind (only its effect on `backOff` needs one), so a
  cruiser or capital with a relative-flux disadvantage backs away at any range too.
- The flee branch's "in danger" (`ØÓ0000`, `:493-555`) is an armor-facing tweak (overload > 2 s left, venting > 2 s
  left, flux > 1.0, low hull with flux ≥ 0.8 or shield off, shield off vs a non-fighter threat without
  SAFE_FROM_DANGER_TIME, or no shield and flux > 0.95; and C says danger or threat > 0.05; only within the biggest
  threat's range). It is not what makes frigates/destroyers flee — **CAT §13.8 conflates the two**.

### 4.5 Vent stand-off (`StrafeTargetManeuverV2.java:974-1023`)

```
if (reckless|aggressive|steady (after recklessMode mapping) || HARASS_MOVE_IN) && ship combat && var1
   && SAFE_VENT flag && ship.flux > 0.1 && !badTarget && !AVOIDING_BORDER && shieldCovers:
    th = threat entry of tgt
    if th.timeToThreat > timeToVent + 1 && no dangerous missiles within timeToVent + 1:
        hold = max(th.range, th.beamRange) + r  (+300 steady)
        hold = max(hold, minWeaponRange + r)   (aggressive/reckless: shortestForward-based, ≥ 100)
        hold ≤ R + r if tgt overloaded/venting; hold ≤ max(th.range, th.beamRange) + r
        backOff = relFlux = false                       (ship parks just outside the target's reach to vent)
```

### 4.6 Personality, orders, CR and config summary

| Factor | Effect | Cite |
|---|---|---|
| reckless / aggressive | no harass; R clamped to shortest forward weapon (pressHard); no auto-escort; flux thresholds 0.8 base | §3.4, §4.4 |
| steady | defensive range branch; press-in ×0.25; thr 0.5; ahead-of-friends T=300; stand-off at threat range + 300 | |
| cautious / timid | harass when ord(ship) ≤ ord(tgt); thr 0.3; ahead-of-friends T = 100 / 10; CR offset ×0.5 | |
| recklessMode (full assault, intercept, strike non-carrier) | treated reckless for harass/escort/badTarget/back-off-on-relFlux/shieldCovers, **but not for the hard-flux threshold** (personality only) | N.java:3528; StrafeTargetManeuverV2.java:86-89, 778-842 |
| INTERCEPT on that target | thr + 0.2 (≤ 0.85) | :893-910 |
| automated ships (`Misc.isAutomated`), derelicts | personality reckless, `backingOffWhileNotVentingAllowed = false` (no flux back-off; still flee while overloaded/venting); carrier-only automated: aggressive and back-off allowed | api/impl/campaign/CoreLifecyclePluginImpl.java:3256-3282 |
| CR | raises thresholds once peak time is in its last ≤ 90 s (less backing off as CR fades) | N.java:3508-3526 |
| bravery | all five personalities have bravery 5 in `data/characters/personalities.csv`, so the threat-eval constants are fixed (§5.2) | D.java:65-81 |

---

## 5. Venting

### 5.1 Vent module (`A.o00000(dt, target)`, `A.java:41-520`) — this is CAT's "threat evaluator `A`"

Every frame, only if not overloaded/venting, no DO_NOT_VENT, no travel drive:
```
if flux > 0.7: highT += dt  else: highT = 0; T = U(4, 10)
```
Every 0.5–1.0 s:
```
ventT   = min(timeToVent, currFlux / max(1, dissipation))
canFire = some usable weapon with cooldown ≤ ventT and flux cost < fluxAvailable + ventT·dissipation
hasPD   = some usable weapon with the PD hint
firing  = some weapon firing with cooldown < 2;   inBurst = some weapon firing and in burst
sustainable = Σ weapon flux/s < dissipation·(1.5 − flux)
avoidBlock  = avoiding a collision && shield AI's eval sees incoming damage   (var50; partially decoded)
if eval(C, horizon ventT).incomingUnblockable && has shield: return            :83-89
if any enemy missile (dmg ≥ 5% armor, …) arrives within ventT + 2 + shieldUnfold(×0.5 omni): return   N.java:2761-2808
lowHull = hitpoints < 150·ord(ship)
tgt = target, else biggest threat
inFront = dot(unit(ship − tgt), tgt.facing) > 0.71
tgtCantReach = !(dist(tgt) < threatRange(tgt) + radii + 100 && tgtDisabledTime < ventT)

-- danger scan --
close = false
for each enemy e (wing leaders, not hulk/pod) NOT in the threat map (not currently threatening):   :166-230
    d = dist − burstMovementPotential (if its system is usable within ventT, not noncombat, disabledTime < 3)
    Rr = 1200 + 200·(ord(e) − 1)                           (fighter 1200 … capital 2000)
    if d ≤ Rr:
        v = max(currentClosingSpeed(e→ship), cruise(e)·(2 if phase & hardFlux<0.2) [− zero-flux boost unless active]
                 + activeSpeedIncrease(if system usable) − cruise(ship)[− zero-flux boost unless active])
        if d < 0.67·Rr: close = true; break
        if v > 0 and (d − 0.67·Rr)/v + e.disabledTime < ventT: close = true
noDanger = !close
safe = 1000; known = false
for each threat entry th (target's entry refreshed and appended last):                             :234-321
    armor = armor in a 15° window toward e
    dmg = th.maxShotDamage · armorMult(dmg, armor)       (maxShotDamage only from weapons in range now)
    if e's system usable (as above) and threatDamage > 0: dmg = max(dmg, threatDamage); th.eta = min(th.eta, (d−radii)/threatSpeed)
    big = ord(e) >= ord(ship) && e combat;  frac = 0.05 for frigate/destroyer else 0.1
    if dmg >= frac·armor && (big || C.hullDamageRate·mult·max(10·ventT, 3) >= hitpoints || dmg >= 0.2·armor):
        noDanger = false
        reach = d − (th.range + radii − 75);   v as above
        t = v > 0 ? max(0, reach/v + e.disabledTime) : 900 ;  t = min(t, th.eta − 1)
        if t < safe && reach > 0: safe = t  else: safe = 0         <- quirk: see note
        known = true
if noDanger: safe = ventT + 1; known = true
```
Note on the quirk (`A.java:313-319`): any dangerous threat that is already in reach, **or that is not a new minimum**,
sets `safe = 0`, and `safe` can never rise again. With two or more dangerous threats `safe` survives only if they are
visited in strictly decreasing arrival time (iteration order of a HashMap copy, target last). A simulation should treat
"two or more dangerous threats" as unsafe.

Decisions, first match wins:
```
V0 (no weapons usable):  !hasPD && !canFire && !inBurst && (no shield || !known || safe > ventT)
     && (no shield || !avoiding) && !avoidBlock && !sustainable && flux > 0.1 && ship combat
     && (no system || (system cooling ≥ ventT and inactive) || system threat ≤ 0)          -> VENT     :336-357
outOfRange = dist(tgt) − (radius + 0.75·tgt.radius) > 1.2·maxGunRange
killChance = tgt && canFire && !outOfRange && (tgt overloaded/venting || (tgt.flux > 0.8 && tgt hull < 150·ord(tgt)))
sysActive  = own system active && !OK_TO_CANCEL_SYSTEM_USE_TO_VENT
SAFE_FROM_DANGER_TIME := safe − 1 (1 s) if known && safe > 2 && !lowHull && !close && !avoidBlock   :387-391
SAFE_VENT := ventT if known && !noDanger && safe > ventT && !lowHull && !close && !avoidBlock        :393-397
V1 MAIN: known && safe > ventT && !lowHull && !inBurst && (!frigate || safe > 5)
         && (!killChance || (timeToVent < 3 && outOfRange)) && !close && !sysActive && !avoidBlock
         && (!firing || highT > T) && flux > 0.1                                         -> VENT     :399-417
         (also DO_NOT_BACK_OFF(+_EVEN_WHILE_VENTING) for ventT if noDanger && ventT < 3)
V2 QUICK: timeToVent < 3 && every threat entry is "safe" (D.Ö00000) && !killChance
          && ship.fluxAvailable <= tgt.fluxAvailable && tgt.flux <= 0.8 && no damage for 0.5 s && !sysActive
          && !inBurst && !HAS_INCOMING_DAMAGE && flux > 0.2 && !avoiding && !avoidBlock
          && (inFront || tgtCantReach)                                                   -> SAFE_VENT, VENT  :419-435
B  BACK OFF: highT > T && !lowHull && threat ≤ 3.5 && hardFlux > 0.5 && !avoidBlock && !avoiding
          -> BACK_OFF (0.5 s) + DO_NOT_AUTOFIRE_NON_ESSENTIAL_GROUPS; return                         :437-441
V3 MIRROR: tgt venting && flux > 0.65 && !hasPD && !avoidBlock && !EMPed && threat ≤ 3.5
          && (hardFlux > 0.5 || flux > 0.8) && !lowHull
          && tgt.timeToVent − 1 < timeToVent < tgt.timeToVent + 3 && U > 0.75 (per check)  -> VENT     :504-517
```
(`:443-503` compute an overload-risk vent that is disabled by a hard-coded `false`.)

Key consequences: there is **no flux threshold above 10%** for the main vent — vanilla vents whenever nothing
dangerous can reach it within the vent time and it is not firing (or has sat above 70% flux for 4–10 s). Frigates need
`safe > 5`, so on the main rule they vent only with nothing dangerous around *and* a vent time > 4 s; short vents go
through V2. A ship with a flux lead over its target (more flux capacity left) never takes the quick vent.

**CAT correction (§5.1):** the inputs CAT lists (burst movement potential, cruise speed minus zero-flux boost, phase
×2 below 0.2 hard flux, active speed increase, vent/overload time) are right, but they belong to the vent module `A`,
not to a threat evaluator; the ring is 0.67·(1200 + 200·(ord − 1)) and only for enemies not currently threatening; the
currently-threatening enemies use their threat range − 75 and a per-shot damage vs armor test. The general-purpose
"time to reach" helper with the same inputs is `N.o00000(Ship,Ship,float)` (`N.java:263-307`).

### 5.2 Threat evaluator (`D`, `D.java`)

Every 0.25–0.5 s (randomized). For each enemy within 10000 (fighters 3000, active modules only), entry `th`
(`D.java:486-816`):
```
range   = max over weapons (not guided-poor/DO_NOT_AIM missiles, not BOMB) of range + projectile fade (non-beam),
          fighters +150 (+250 vs a front shield); system threat range + e.radius if system ready within 3 s and we are
          in its arc; floor 300. If e is overloaded/venting > 7 s or controls locked: range 300, threat 0 (+explosion).
          If our line to e is blocked by hulks/untargetables: range = radii + 100.
threat  = Σ over weapons in range (dist ≤ range + radii) and roughly aimed at us of w:
          w = size 1/2/4, + 4·(ord(ship) − 1) if STRIKE/DANGEROUS, ×5 PD vs interceptors, ×0.25 non-strike missiles,
          ×0.25 if not firing (×0.5 more if firing off-target); + system threat; + 4·(ord(e)−1) if e is about to
          explode next to us; − 0.8·beam threat if our shield dissipation beats the beam damage
potential = same without the aim test ("return"); maxShotDamage = max per-shot damage (incl. burst, +0.25 EMP)
safe(th) = false once any in-range weapon is a gun, a large-ammo missile ≤ 2000, a facing bomber or an ETA < 1 s
level = Σ threat / ((2 − clamp(localEnemyShare)) · sizeMult(ship))
        localEnemyShare = enemy / (enemy + friendly) member strength within 1500 (enemy ×0.25·aimRatio, own ×0.25)
        sizeMult: fighter 0.5, frigate 0.5, destroyer 0.75, cruiser 1.25, capital 2.0  (switch order assumed natural)
underThreat (D.String)  = level > 0.5·(2 + bravery) = 3.5
lightThreat (D.Ó00000) = level > 0.7
biggestThreat = entry with max threat
```
Threat response (`D.Ó00000`, `:83-221`): returns a turn-to-face maneuver `G` (7 s + vent time) only for nearly
immobile ships (max speed ≤ 40 or turn rate ≤ 20) under specific conditions; otherwise sets NEEDS_HELP when
level > 7 (or > 21 when flux rose > 0.25/s with the shield hit) and the biggest threat is not a frigate/fighter and the
ship is not escorting. (`var26` starts at `Float.MAX_VALUE`, so the shield-capacity test never fires.)

---

## 6. Orders, retreat, disengage

`oooO.ö00000()` (`oooO.java:98-159`), called once per pick:
- IGNORES_ORDERS → null (free). ESCORT_OTHER_SHIP flag → escort (< 2000) or move to it, 2 s. CAMP_LOCATION flag →
  move there 3 s (set by the phase-cheese logic `oO0O.Object`, non-player side only).
- Order state (switch, order of cases not fully mapped): follow assignment; **retreat → RetreatManeuver 3 s and
  `setRetreating`**; others → empty (free pick).
- Assignment handling (`:199-457`): escort assignments → EscortTargetManeuverV3 (< 2000) or move; INTERCEPT > 2700 →
  move; INTERCEPT/AVOID/IGNORE/STRIKE(non-carrier) < 2700 → target = assignment ship (forceTarget); DEFEND/CONTROL/
  HARASS/ENGAGE with an enemy within 3000 while closer than 2000 → free (engaged); under threat (level > 3.5, or any
  non-safe threat, or level > 0.7 with enemies near the objective) and < 1500 from the objective → free; else move to
  the objective (3 s, or 1 s for point assignments); within 2000 of the objective with an enemy within 3000 → free with
  maxAttackRange 3000 for that pick.

**Ship-level retreat**: `BasicShipAI` never decides to retreat by itself. Retreat comes from the fleet AI
(`admiral.BaseBattleStrategy.java:925-955`, out of scope): a ship is ordered out (costs a command point unless the comm
channel is open) when local enemy share within 1500 < 0.33 and either hull < `maxHP·k` with hull level < half its
deployment level (k is a strategy parameter, not decoded) or it is past peak CR, losing CR, below half its deployment
CR and below the critical-malfunction threshold; also when out of ammo per `:963-988`. Then `RetreatManeuver`.
Low hull only changes the decision layer through `lowHull` (hitpoints < 150·ord): no vents, no
stand-off, back-off rules apply to aggressive/reckless too (§4.2), escorts flagged (hull < 0.25 → needsHelp).

---

## 7. Corrections to CAT's existing notes (summary)

1. **Class roles**: `A` is the vent module; the threat evaluator is `D`; `C` is the incoming-damage evaluator.
2. **Maneuver duration**: not 2–4 s. 2 s (±0.5) for the common multi-enemy "cautious advance" strafe, 8 s or 5 s when
   alone with the target, 3 s flux holds, 1.5/3 s pursuit (§3.5). And the strafe re-picks its target every 0.5–1 s.
3. **VanillaTarget.kt**: the `target` field is stale after in-strafe switches; MANEUVER_TARGET is refreshed
   continuously by a running strafe (one interval late). Prefer the flag, then the field.
4. **Engagement range (§5.2)**: add the PRESS-to-shortest-weapon rule, the cap at target threat range + 200, −100 for
   non-aggressive ships, the aggressive clamp, the harass range (target threat range + 50…200), and press-in ×0.25 for
   steady/cautious/timid.
5. **Relative-flux back-off decoded**: `relFlux` (flux > target + 0.1 and > 0.5, or hard flux > target + 0.25 against a
   same-size-or-larger target, or 5 s of backing off with distance growing) — all offsets + CR offset; it feeds the
   back-off state only when **an enemy is in our rear 150° arc within max(1500, dist + 500)** and the ship is not in
   reckless mode, but by itself it already blocks advancing and makes the ship move away.
6. **badTarget** (target not the exposed facing enemy) puts the strafe in back-off mode (frigates/destroyers flee,
   bigger ships hold at R + r); in clustered fights this is frequent and was not modelled. Literal reading — check in
   a trace before relying on it.
7. **"Full assault/intercept/strike make it reckless"**: true for recklessMode-gated rules, **false for the hard-flux
   threshold** (personality only); intercept on its own target adds +0.2.
8. **"In danger" → frigates/destroyers retreat / "flux back-off holds"**: the flee branch is taken by *any* back-off
   (flux threshold, BACK_OFF, badTarget, overload/vent) — at any range for frigates/destroyers, inside R + r for
   cruisers/capitals; the "> 2 s" danger flag is only an armor-facing tweak. CAT's hold model matches cruisers/capitals
   outside R + r only (see §4.4 for the Shrike trace conflict).
9. **Vent**: no 0.5/0.7 threshold; vents at flux > 0.1 when safe (§5.1); a flux lead blocks the quick vent; ≥ 2
   dangerous threats effectively block the main vent.
10. Other back-off sources CAT doesn't model: too-far-ahead-of-friends (steady/cautious/timid vs bigger targets),
    stalled-outside-range, battle-clearly-lost DO_NOT_BACK_OFF, auto-escort of capitals and needy allies.

## 8. Not decoded / not verified

- `attackingGroup.range` (`attack.super.while()`), so the starting `R` when a weapon group is "attacking".
- `maneuvers.V` (`turnOk`) semantics; maneuver `Y` (the one cancelled by the threat response) and `G` internals.
- `C.Õ00000()` exact test (incoming damage the shield can't cover is my reading of `C.java:220-372`).
- `var1`/`interface.new` beyond its use in the vent stand-off.
- Order-state switch mapping in `oooO.ö00000` (`int()` switch map missing from the decomp).
- Size-multiplier order in `D.super(Ship,float)` (switch map missing; natural order assumed).
- Retreat hull parameter `k` in `BaseBattleStrategy.new(float)`.
- The stalled-outside-range BACK_OFF purpose (§4.2) — literal reading, should be checked against a trace.
- Everything is RC4. Fragile across versions: obfuscated names, line numbers, the 2200/2950/3500 constants, the
  personality bravery values in `personalities.csv`, and `ALLOW_OLD_STRAFE`/attack-mode dead code (if RC7 re-enabled
  either, §3.5 would change).
