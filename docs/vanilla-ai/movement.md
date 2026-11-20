# Vanilla ship movement once a target and maneuver are chosen (spec for a pure-Kotlin forecast)

Everything below is a **translation of obfuscated code** from the starsector-knowledge skill (decompile of game
**0.98.5a-RC4**; the user runs RC7, so constants may have moved). Citations are `path:line` relative to the skill root
`C:\Users\starf\.claude\skills\starsector-knowledge\`. Obfuscated class names (`N`, `oOOO`, `if`, `_c71.java`...) are
this build's names only; never put them in mod code. The real fully-qualified name is given at first use.

Confidence tags: **[V]** read line by line and verified; **[P]** read, but an input's meaning is inferred (named in the
text); **[U]** not decoded / not verified.

Shorthand used throughout:
- `S` = the AI ship, `T` = its maneuver target. `d` = centre distance S→T. `bearing` = angle S→T (degrees, CCW,
  y-up; "left" = facing + 90).
- `R_S`, `R_T` = collision radii. `size` = hull-size ordinal (fighter 1, frigate 2, destroyer 3, cruiser 4, capital 5;
  only differences matter).
- `radii` = `R_S + R_T · k`, `k = min(1, targetingRadius(S.loc, T) / R_T)` (the sprite-ellipse "targeting radius",
  `obf/combat/ai/N.java:3238-3246`, ellipse at `:3265-3351`). **[V]**

---

## 1. Who drives the ship each frame (`com.fs.starfarer.combat.ai.BasicShipAI.advance`)

`obf/combat/ai/BasicShipAI.java:253-438` **[V]**

```
every frame:
  sequence.advance(dt)                                   // maneuver timers (I.java:35-56)
  every 0.0501–0.0835 s (or every frame while avoiding):  // collisionCheckTracker, BasicShipAI.java:78, 326-346
      feed ships / missiles / asteroids to collision analysis (section 7)
  avoiding = collisionAnalysis.needsAvoidance()           // :354
  if (!avoiding && maneuver.isDirectControl()):           // :359  (N.class() == true)
      maneuver.giveCommands()                             // :362 -> e.g. StrafeTargetManeuverV2.Ô00000(true)
      flocking.desiredHeading = maneuver.heading()        // :366 (Strafe: Ó00000(true))
      flocking.desiredFacing  = maneuver.facing()         // :367
      // NOTE: the BasicEngineAI is NOT advanced on these frames: the maneuver's own commands are the only thrust.
  else:
      flocking.desiredHeading = maneuver.heading(); flocking.desiredFacing = maneuver.facing()   // :380-381
      flocking.computeAvoidance(dt)  -> engineAI.setDesiredHeading(h, speedFrac), setDesiredFacing(f)  // :383
      engineAI.advance(dt)                                 // BasicEngineAI, section 3.3
  if sequence empty: pickManeuver()                        // :433-435
```

- A maneuver runs for the duration given to `setManeuver(m, t)`, randomised `t + U(-0.5, +0.5)`, floor 0.5 s
  (`BasicShipAI.java:613-621`). Typical Strafe durations 2, 3, 5 or 8 s (section 5). It also ends early if its target
  becomes a hulk (`maneuvers/I.java:108-117`). **[V]**
- Direct-control maneuvers (return `true` from `class()`): `StrafeTargetManeuverV2`, the pursuit maneuver `oOOO`, the
  back-away maneuver `if`, and most small ones (list in section 6). Engine-AI maneuvers (`false`): `RetreatManeuver`,
  `AttackRunManeuver`, `ExploreManeuver`, `ProceedToTargetWhileAvoidingDanger`, `H`, `Y`. **[V]** (grep of
  `public boolean class()` in `obf/combat/ai/movement/maneuvers/`)

---

## 2. Engine physics (`com.fs.starfarer.combat.entities.ship.OooO`, on disk `obf/combat/entities/ship/_c85.java`)

All **[V]**. Commands are on/off per frame; any number may be given together and each is applied in turn
(`_c85.java:640-736`). Enum mapping (`obf/combat/entities/Ship.java:1250-1275, 5845-5870`): `OO0000`=TURN_LEFT,
`Ö00000`=TURN_RIGHT, `ÕO0000`=STRAFE_LEFT, `super`=STRAFE_RIGHT, `ÖO0000`=ACCELERATE, `if`=ACCELERATE_BACKWARDS,
`Ò00000`=DECELERATE.

```
ACCELERATE:            v += unit(facing)       * acc * dt;   if |v| ≥ max: |v| -= 2·max(acc,dec)·dt (not below max)  :777-807
ACCELERATE_BACKWARDS:  v += unit(facing+180)   * dec * dt;   same bleed 2·max(acc,dec)                              :777-807
STRAFE_LEFT/RIGHT:     v += unit(facing ± 90)  * acc*strafeMult*dt; bleed 2·acc                                     :758-775
DECELERATE:            v -= unit(v) * dec * dt; bleed 2·acc; if |v| ≤ 1 or the step overshoots zero: v = 0          :809-833
no move command and |v| > max: Ship gives an implicit "maintain" command: bleed 2·acc·dt                Ship.java:2056-2064, _c85.java:835-851
no command at all and |v| ≤ max: velocity is unchanged (no drag).
strafeMult: fighter 0.75, frigate 1, destroyer 0.75, cruiser 0.5, capital 0.25                          _c85.java:901-919
TURN: w += dir·turnAcc·dt, clamped to ±maxTurnRate (if already above: w -= sign(w)·2·turnAcc·dt)          :738-756
no turn command: w decays by turnDecel·dt, turnDecel = 0.5·turnAcc                                        :521, :702-718
```

---

## 3. Low-level helpers the maneuvers call (`com.fs.starfarer.combat.ai.N`, `obf/combat/ai/N.java`)

### 3.1 Move in a direction at full speed — `N.Ò00000(ship, heading, speed)` → `N.Object(...)` (`N.java:1301-1404`) [V]

Greedy one-frame thruster choice. The `speed` argument is clamped to max speed but **never used** for non-drones, so
this always drives the velocity component along `heading` toward max speed.

```
h = unit(heading); cur = dot(v, h)
for each candidate thrust c in {FWD(acc along facing), BACK(dec along -facing), LEFT/RIGHT(strafeAcc), DECEL(dec along -unit(v))}:
    v' = v + dir_c * a_c / 60;  if |v'| ≥ max: v' scaled to max          // N.java:1406-1417 (fixed 1/60 s probe)
    gain_c = dot(v', h) - cur
best = max(0, gFWD, gBACK, gLEFT, gRIGHT);  sum = Σ positive of those four
give FWD   if gFWD  > 0 && (gFWD  > 0.75·best || gFWD  > 0.33·sum) && gFWD  > gBACK
give BACK  if gBACK > 0 && (... same ...) && gBACK > gFWD
give LEFT  if gLEFT > 0 && (... same ...) && gLEFT > gRIGHT
give RIGHT if gRIGHT> 0 && (... same ...) && gRIGHT> gLEFT
give DECEL if gDECEL> 0 && fewer than 2 commands were given so far       // the 0.75 test on DECEL compares it with itself: always true
```
Consequence: perpendicular velocity is not actively cancelled; it only shrinks through the max-speed renormalisation
and through DECEL when `v` points away from `heading`.

### 3.2 Turn to a facing — `N.o00000(o0oO ship, float unused, float facing, float targetRate)` (`N.java:1268-1299`) [V]

```
wRel = w - targetRate                         // targetRate: bearing rate to the target in deg/s (Utils, see below), 0 if none
stop = wRel² / (2·turnDecel)                  // turnDecel = 0.5·turnAcc  -> stop = wRel²/turnAcc
predicted = facing_now + sign(wRel)·stop
if angleDiff(predicted, desired) > 1°:
    dir = closest turn direction(facing_now -> desired)
    if sign(wRel) == dir && stop > angleDiff(facing_now, desired): dir = -dir   // actively brake at full turnAcc
    TURN_LEFT if dir > 0 else TURN_RIGHT
// else: no turn command -> coast-decelerate at 0.5·turnAcc
```
`targetRate` = `Utils.o00000(C,C)` = change of the S→T bearing over 1 s of straight-line motion, signed
(`obf/prototype/Utils.java:623-637`).

### 3.3 `com.fs.starfarer.combat.ai.movement.BasicEngineAI` (engine-AI path only) — `obf/combat/ai/movement/BasicEngineAI.java` [V]

```
advance:                                                            // :58-70
  if desiredFacing set:  moveInDirection(desiredHeading) (3.1)  +  turnToFacing(desiredFacing, 0) (3.2)
  elif desiredHeading set: establishHeading                         // nose-first travel
establishHeading(h, frac):                                          // :72-136
  speedDir = sign(|v|/max - frac) with ±0.01 dead band              // :138-145
  if velocity already within 1° of h and no speed change: just turn to h
  facingOff = angleDiff(facing, h)
  if facingOff ≤ 30: ACCELERATE (or DECELERATE if too fast)
  elif facingOff ≥ 125: ACCELERATE_BACKWARDS (or DECELERATE if too fast)
  if |h - (facing+90)| ≤ 55: STRAFE_LEFT ; elif |h - (facing-90)| ≤ 55: STRAFE_RIGHT
  while avoiding collisions with facingOff in (45,135): no forward/back thrust, turn to h ∓ 90 (keep strafing)
  while avoiding with facingOff > 135: turn to h + 180 (fly it backwards)
  turn toward the (possibly shifted) heading
```
The `ACCEPTABLE_*` constants at `:8-12` are unused.

### 3.4 Weapon lead point — `N.o00000(Ship S, C T, float projSpeed, boolean)` (`N.java:3054-3150`) [V], inputs [P]

Every target-facing in the maneuvers uses this point, not the target centre.
```
acc   = S.getAimAccuracy()  (1.5 if S null)        // :3054-3061; larger value -> less lead [P: meaning of the stat]
d'    = max(0, d - 0.75·(R_S + R_T))
relV  = vT - vS
close = dot(unit(S - T), vT - vS)                   // N.java:397-402 (positive = target approaching S)
spd   = (close + projSpeed)·acc ;  c = close·acc ;  if spd ≤ 10: spd = 20
t     = clamp((d' - c·(d'/spd)) / spd, 0, 10)
lead  = T.loc + relV · t
```
`projSpeed` = the attacking weapon group's projectile speed (`getAttackingGroup().ö00000()`), else an attack-AI value
(`getAttackAI().void.super()`) [P: both are "a projectile speed"; not decoded further]. With no attack AI it is
`Float.MAX_VALUE` → `t ≈ 0` → plain bearing.

---

## 4. `com.fs.starfarer.combat.ai.movement.maneuvers.StrafeTargetManeuverV2`

File `obf/combat/ai/movement/maneuvers/StrafeTargetManeuverV2.java` (cited below as `STM:line`). This is the
maneuver a normal combat ship uses against its target almost all the time (section 5). Direct control.

### 4.1 Construction and state

`STM:76-105` (5-arg variant `:107-141`) **[V]**
```
baseRange      = constructor range argument (from pickManeuver, section 5)
radii          = R_S + R_T·k                                     // STM:96
holdBase       = baseRange + radii                               // "null.Object", STM:98
personality    = config.personalityOverride ?: ship personality  // N.public, N.java:3475-3486
                 (officer-less ships: faction-picked, fallback "steady": Ship.java:217, CombatFleetManager.java:941-949)
recklessOverride (N.ÔO0000, N.java:3528-3537) = (full assault || INTERCEPT order || STRIKE order && !carrier || reckless) && !nonCombat
                 -> treated as reckless, all other personality flags cleared   // STM:86-89
sideCentroid   ("ÔÓ0000") = N.o00000(S,T,badTarget) (5-arg ctor: explicit side argument; note the ctor bug at :132-136
                 leaves it 0 when the argument is 0)
coinFlip       ("ÔÒ0000") = random > 0.5                          // STM:152
```
Timers (`STM:371-476`) **[V]**:
- **every 0.2–0.4 s** (`IntervalTracker(1,2)` advanced at 5·dt, `STM:48, 373-376`): recompute the orbit side `OÒ0000`,
  the ally-fire-lane side `while.Object`, and `rand25 = random > 0.75` (`STM:311-368`).
- **every 0.5–1 s** (`STM:47, 378-470`): recompute `sideCentroid`, `radii`/`holdBase`, `enemiesBehind`, the broadside
  offset (`V`, section 8), the escape heading `escapeDir` (4.7) and the crowd check (4.6).

### 4.2 Helper values

| name in this spec | field | meaning | where |
|---|---|---|---|
| `enemiesBehind` | `class.Object` | ≥1 enemy ship (size ≥ own−2, or bomber/destroyer/module) in the 150° arc centred on facing+180, within `max(1500, d+500)` | `STM:157-158, 408-410`; counter `N.java:2663-2687` [V] |
| `allySide` | `while.Object` | ±1 when an ally of ≥ own size, within 4000, has its line of fire (toward its `MANEUVER_TARGET`) crossing S's lateral axis within `R_ally+R_S+min(150, 0.33·maxSpeed)` of S and within the ally's max weapon range + radii; +1 = crossing on S's left. Skipped vs bad targets and while T is venting/overloaded > 3 s | `STM:164-294` [V]; the far end of the ally's fire segment is built from S's location (`:243-245`), likely a bug, reproduce as is |
| `sideCentroid` | `ÔÓ0000` | sign of turn from bearing(S→T) to bearing(S→enemy centroid); centroid = size-weighted enemies (size ≥ own−2) within 2200, `null` (→0) if fewer than 2. Every 0.5–1 s: if it is 0, it is set instead from **allies**: +1 if more allies (any size, no fighters) in the half-plane left of bearing within `2·R_S+1250`, −1 if more on the right, else 0; if nonzero it is recomputed from the centroid | `N.java:1938-1995`, `STM:454-468` [V] |
| `orbitSide` | `OÒ0000` | relVel = vT − vS. If `|relVel| > 100`, or `|relVel| > 10` and `orbitSide == 0`: +1 when relVel points more to S's right than its left, else −1. Otherwise (slow relative motion): the first time flip the sign (`flipped = true`), afterwards a random ±1. Overridden by `MOVEMENT_DEST_WHILE_SIDETRACKED` (dest > 1000 away) toward that destination | `STM:311-368` [V] |
| `projBearing` | `öÒ0000` | bearing to the weapon lead point (3.4) | `STM:483-484, 1412-1423` [V] |
| `aimFacing` | `öÔ0000` | `projBearing`, for front-shield ships rotated toward a second threat (4.8) | `STM:485-491, 849-868` [P] |
| `threatOfT` | `var85` | threat evaluator rates T as currently threatening S (`D.Ò00000(T) != 0`) | `STM:1173-1175`, `obf/combat/ai/D.java:239-246` [P] |
| `heavyThreat` | `var90` | total threat > 0.5 × the evaluator's capacity (`D.String()`) | `STM:1177-1179`, `D.java:231-233` [P] |
| `explosionSafe` | `var73` | if T hull < 0.35: `R_S + (explosionRadius(T) + X·(1−hull/0.35))·m`, `X` = 400 if S has `bearing-rate > 20°/s` and (no shield, flux > 0.95 or shield off) else 200; `m = 0.5+0.5·flux` if S's shield is on, else 1. Else 0 | `STM:1059-1086` [V] |

### 4.3 Back-off and related flags (computed every frame) — `STM:882-1035` [V] unless marked

```
helplessT (var50) = T overloaded/venting with (overload > 3 s || vent time > 4 s)  ||  (T phased && T.flux > 0.8)
backOff   (var52) = S has AIFlag BACK_OFF                                   // set e.g. by the vent module (A.java:436-439) [P]
cr = N.ô00000(S): 0 until peak CR time is within 90 s of running out, then up to 0.4 + 0.4·max(0, 0.6-CR); ×0.5 cautious/timid; ×0.25 for phase ships   // N.java:3508-3526, STM:887-890
thr = personalityThreshold(S,T) + cr                                          // STM:778-842
      personalityThreshold: base/perSize/floor = reckless .8/.05/.5, aggressive .8/.15/.3, steady .5/.15/.2, cautious|timid .3/.15/.1
      minus perSize × (size_T - size_S) if T is bigger (ignored vs a non-combat T when S is combat), not below floor;
      phase cloak +0.1, PHASE_ATTACK_RUN(_IN_GOOD_SPOT) +0.25 each, capped 0.8
if S has an INTERCEPT order on T: thr = min(0.85, thr + 0.2)                 // STM:893-910
if ((S.flux > 0.9 + 0.2·cr || S.hardFlux > thr) && !helplessT): backOff = true          // STM:912-914
backOff |= badTarget                                                                       // STM:916

fluxDisadv (var58) = false; if !helplessT:                                                  // STM:917-949
   a) S.flux > T.flux + 0.1 + cr  &&  S.flux > 0.5 + cr
   b) S.hard > T.hard + 0.25 + cr && !Tsmaller && S.flux > T.flux + 0.1 && (!PHASE_ATTACK_RUN || S.hard > 0.5)
   c) recentA && recentB && !Tsmaller && S.flux > 0.015 (0.05 carriers with fighters out) && (S.hard > T.hard || S.hard < 0.2)
      [U: recentA = S.getStatistics()…(5 s) > 0.5, recentB = S.getStatistics()…(10 s or 2 s) > 0; look like recent-damage stats]
   Tsmaller = (size_T < size_S || T non-combat) && S combat
   false if PHASE_ATTACK_RUN_IN_GOOD_SPOT

if enemiesBehind && !reckless(personality incl. override):  backOff |= !shieldCovers;  backOff |= fluxDisadv   // STM:951-954
if !config.backingOffWhileNotVentingAllowed && !S.overloadedOrVenting: backOff = false                          // STM:956-958 (automated ships)
backOff |= S.overloadedOrVenting && !DO_NOT_BACK_OFF                                                               // STM:961
if T is a station && recklessOverride: backOff = fluxDisadv = false                                               // STM:962-965
if DO_NOT_BACK_OFF: backOff = fluxDisadv = false                                                                   // STM:969-972
```
**Safe-vent hold** (`safeVentHold`, var66, `STM:975-1023`) [V], inputs [P]:
```
if (reckless|aggressive|steady|HARASS_MOVE_IN) && S combat && allowSafeVentHold(ctor flag) && SAFE_VENT flag
   && S.flux > 0.1 && !badTarget && !AVOIDING_BORDER && shieldCovers:
   e = threat entry for T
   if e.missileETA > S.timeToVent + 1 && no missiles arriving within S.timeToVent + 1:   // N.java:2761-2808
      outRange = max(e.threatRange, e.beamRange) + radii
      floor    = attackRange (aggr./reckless: min(max(0.7·r, r-200), attackRange), ≥ 100) + radii
      hold     = steady ? outRange + 300 : outRange;   hold = max(hold, floor)
      if hold > holdBase && T overloaded/venting: hold = holdBase
      hold = min(hold, outRange)          // net: just outside T's weapon reach (steady's +300 is undone by this min)
      backOff = fluxDisadv = false; safeVentHold = true
if S is a non-capital phase ship, not overloaded/venting, and d > 0.5·hold: safeVentHold = true                  // STM:1025-1027
```
`threatRange` = max over T's non-guided, non-bomb weapons of `range + projectileFadeRange` (beams: range), without
radii (`D.java:602-681`); floor 300 or `R_S+R_T+100` (`D.java:798-810`). [V]

```
stationTarget (var67) = T is a station (or module of one) && S not overloaded/venting   // STM:1029-1031, may be cleared by S's orders :1145-1156 [P]
if (backOff || fluxDisadv) && !safeVentHold && !stationTarget: set DO_NOT_PURSUE, BACKING_OFF   // STM:1032-1035
```
**In danger** (`inDanger`, ØÓ0000, `STM:493-543`) [V], inputs [P]: true if (overload > 2 s, or venting with > 2 s left,
or flux > 1.0 (never)), or (hull < 150·size_S and (flux ≥ 0.8 or shield down)), or (biggest threat is not a fighter and
S's shield is off without `SAFE_FROM_DANGER_TIME`), or (no shield and flux > 0.95); AND incoming-damage evaluator says so
(`getEval().String()` = "has incoming damage" `obf/combat/ai/C.java:216, 495-516`, or evaluator threat > 0.05 with some
threat active) AND a biggest threat exists; front-shield ships also need armor > 50·size; not phased; real phase ships
need flux ≥ 0.85; shieldless non-phase ships also need `rand25`; false if `dist + radii > threatRange` of the biggest
threat; false unless `config.turnToFaceWithUndamagedArmor` (or the incapacitated-only override). Effect: turn the best
armor quadrant toward the threat (4.8) and block approach (4.5).

**Shield covers** (`shieldCovers`, õÔ0000, `STM:558-665`) [P]: false when S has a shield and its strongest *other*
threat (not T; real threat; armor-weighted) lies more than `coverArc = 0.6·(activeArc − 20)` (360 if omni-360) away from
`projBearing`; also driven by the missile-avoidance direction (`getFlockingAI().Õ00000()`), which can set `BACK_OFF` for
0.1 s (`STM:623-642`). Always true for shieldless ships and for `recklessOverride`.

### 4.4 Hold distance `hold` (published as `MANEUVER_RANGE_FROM_TARGET`, 0.5 s)

`STM:968, 1050-1057, 1059-1086, 1088-1138, 1158-1163` [V]
```
hold = holdBase                                           // :968 (also the value while backing off)
(safe-vent hold above may replace it)
if !backOff && !safeVentHold:
    press = N.o00000(S, S.nonCombat, T, T.nonCombat)      // N.java:112-141
          = 0 if T.flux ≤ S.flux, else 200·min(1, (T.flux - S.flux)·k),
            k = 4 if size_T ≤ size_S, 2 if one size bigger, 1 if ≥2 bigger;  k=4 vs a non-combat T, 0 if S is non-combat
    if personality ∈ {timid, cautious, steady}: press *= 0.25          // :1052-1054  (max 50!)
    hold = max(200 + radii, holdBase - press)
hold = max(hold, explosionSafe)
PHASE_ATTACK_RUN / _IN_GOOD_SPOT: phase-specific overrides (:1088-1128)  [V, not expanded here]
hold = max(hold, AIFlag BACK_OFF_MIN_RANGE); hold = min(hold, AIFlag BACK_OFF_MAX_RANGE)    // :1130-1138
if stationTarget: hold = min(holdBase, max(300 + radii, 0.75·holdBase)); backOff = false   // :1158-1161
```

### 4.5 Movement decision (every frame, `STM:1164-1405`) [V]

```
engage = safeVentHold
      || (!backOff && (!S.overloadedOrVenting || (DO_NOT_BACK_OFF_EVEN_WHILE_VENTING && d ≥ explosionSafe + 100)))
      || (d ≥ hold && S is cruiser or capital)                  // java precedence: && before ||
if engage:
    (PHASE_ATTACK_RUN close-in special case :1184-1195 omitted)
    approached = false; strafedToTurn = false
    # Branch 1: rush a helpless target
    if helplessT && d > explosionSafe && d > 200 + radii && !badTarget && shieldCovers && !fluxDisadv:      // :1197
        ACCELERATE; approached = true
        if angleDiff(facing, bearing) > 60: strafe toward the bearing side (LEFT if bearing is CCW of facing); strafedToTurn = true
    # Branch 2: close in
    elif d ≥ hold - 100 && !badTarget && shieldCovers && !fluxDisadv && !inDanger:                         // :1217
        if d > hold + 20:
            if AVOIDING_BORDER: moveInDirection(bearing to map centre); return                             // :1219-1225
            if dot(unit(projBearing), v) < 1.05·maxSpeed:                                                  // :1227-1229
                off = angleDiff(facing, bearing)
                if off > 60: strafe toward bearing side; strafedToTurn = true
                if off < 85: ACCELERATE                                                                    // thrust is along FACING
            approached = true
        // inside [hold-100, hold+20]: no radial command at all (no braking, no velocity matching)
    # Branch 3: back off
    elif !DO_NOT_BACK_OFF && (d < hold - 100 || threatOfT || badTarget || !shieldCovers || fluxDisadv):    // :1256
        if angleDiff(bearing, facing) ≥ 30 || enemiesBehind:
            moveInDirection(enemiesBehind && escapeDir valid ? escapeDir : bearing + 180)   // full speed, 3.1
            return                                                                          // no strafing this frame
        ACCELERATE_BACKWARDS                                                                // backpedal at `dec`, keep strafing below
    # Strafe (orbit), only when roughly facing as desired
    if angleDiff(facingDesired, facing) ≤ 45 && !strafedToTurn:                              // :1301
        side = strafeSide()                                                                 // 4.6
        side ≥ 0 ? STRAFE_RIGHT : STRAFE_LEFT
else:   # backing off, not engaging (all frigates/destroyers with backOff; cruisers/capitals only when d < hold)
    if escapeDir valid && (enemiesBehind || badTarget || !shieldCovers): moveInDirection(escapeDir)       // :1383-1386
    else:
        skew = AVOIDING_BORDER ? 45 : 15
        if allySide != 0:          moveInDirection(projBearing + 180 - allySide·skew)
        elif sideCentroid != 0:    moveInDirection(projBearing + 180 - sideCentroid·skew)
        else:                      moveInDirection(projBearing + 180 + orbitSide·skew)
turnToFacing(facingDesired, bearingRate)          // :878-880, 3.2 (given every frame, both branches)
```
Notes:
- Branch 2's forward thrust is along the ship's **facing** (aimed at the lead point ± broadside offset, section 8), not
  along the line to a hold point. With an 80° broadside offset most of it is tangential.
- The approach test `dot(...) < 1.05·max` is practically always true: the ship goes to max forward speed.
- Strafing happens in the approach and in the band, every frame, so lateral velocity keeps growing until the max-speed
  renormalisation (2) limits it: in the band the ship **orbits** at up to max speed. Nothing brakes the radial
  velocity in the band; overshoot inward is corrected only below `hold − 100`.

### 4.6 Strafe side (`STM:1301-1380`) [V], some inputs [P]

```
if allySide != 0:          side = allySide                    // step out of an ally's line of fire
elif sideCentroid != 0:    side = sideCentroid                // +1 (other enemies / more allies on the left) -> strafe right
elif angleFromTnose ≤ 120 && !Tmuch_bigger:                   // angleFromTnose = angleDiff(bearing+180, T.facing)
    offensive = Tsmaller
             || (same size && S.flux ≤ 0.65 && (S has shield/phase || behindT))
             || (T bigger && S.flux ≤ 0.35 && T.flux ≥ 0.75 && (shield/phase || behindT))
             || (S combat && S.fluxAvailable > T.fluxAvailable && (shield/phase || behindT))
    offensive &= !(S.hull < 150·size_S) || T.isFighter
    offensive &= closing < 0.67·|relVel|                       // closing = dot(unit(S-T), vT - vS)
    if !T.isFighter: offensive &= |relVel| > 20
    if threat entry for T exists: if d > threatRange + radii + 100 && coinFlip: offensive = true
    elif !threatOfT && coinFlip: offensive = true
    if (aggressive||reckless) && !heavyThreat && (!(T bigger) || behindT || helplessT): offensive = true
    approachTimer = approached ? 1 : max(0, approachTimer - dt); if approachTimer > 0 && closing < 0 && !heavyThreat: offensive = true
    if config.alwaysStrafeOffensively: offensive = true
    side = offensive ? (flipped ? -orbitSide : orbitSide) : -orbitSide
else:                                                          // S behind T (>120° off its nose) or T ≥2 sizes bigger
    side = +1 if S is left of T's facing else -1               // = strafe toward T's rear
behindT = dot(unit(S - T), unit(T.facing)) < -0.5
Tmuch_bigger = size_T - size_S ≥ 2 (phase ships: ≥1, or ≥0 if T has no phase cloak)        // :1040-1048
```
Meaning of `orbitSide`: +1 = T drifts to S's right relative to S; "offensive" follows the drift (keeps T in front),
"defensive" moves the other way.

### 4.7 Escape heading `escapeDir` (`ØÒ0000`, `STM:1429-1560`) [V]

Recomputed every 0.5–1 s, when `backOff` changes (`STM:1140-1143`), and on demand.
```
blockers = []
for ships (not hulk/shuttle/retreating; fighters only wing leaders; size ≥ own-2, bombers, destroyers, modules):
   ally within 300 + R_S + R:   arc width = angularSize(R, dist)                 // 2R/(2π·dist)·360, Utils.java:156-158
   enemy within 1800 + R_S + R: arc width = angularSize(R + pad, dist), pad = 200 + min(1000, threatRange + dist)
                                (pad = 0 if dist < R_S + R + 100), capped 210°
gaps = free angular intervals between the arcs (sweep, STM:1562-1621); widest gap G
off  = backOff ? 20 : (approachFlag ? -30 : 0);  side = sideCentroid
if side == 0: if backOff: off = 45;  side = -sign(turn from projBearing to dir(vS - vT)) (or -orbitSide if |vS-vT| < 1)
if S overloaded/venting: off = 60; if S non-combat: off = 60 (or G.centre if side == 0)
want = projBearing - side·(90 + off)                // 110° from the target when backing off, i.e. sideways-away
escapeDir = clamp(want into G.centre ± 0.25·G.width/2)   (0.5·width for frigate/fighter targets)
AVOIDING_BORDER: clamp(dir to map centre into G.centre ± 0.75·G.width/2)
no gap at all: retry without the threat padding; still none: MAX (invalid) or map centre if AVOIDING_BORDER
```
The crowd check (`STM:418-452`, every 0.5–1 s) sets `oÔ0000` ("use escapeDir as heading") when enemies in the 180° arc
toward/away from `projBearing` within `holdBase + 250·(size_S+1)` outnumber allies there by > 1, or total ≥ 2, or S is
overloaded/venting. It only changes the heading reported to collision avoidance and the facing rule in 4.8; the
`while.new` value it writes is overwritten from `backOff` on the next frame (`STM:1140-1143`).

### 4.8 Facing (`new()`, `STM:744-776`; inputs `STM:483-555, 849-877`) [V], shield part [P]

```
aimFacing = projBearing
front-shield ships: aimFacing = shieldBlend()  (STM:558-665: rotate toward the second threat by
             min(diff - coverArc/2, coverArc/2), ≥0) ; if the current weapon group's evaluation is good and the
             blend is within 45° of projBearing, use projBearing (:855-864)
if inDanger && !SAFE_FROM_DANGER_TIME && !phased: aimFacing -= (bestArmorFacing - facing)  (armor evaluator, 150° arc with front shield else 210°)
if oÔ0000 && escapeDir valid && T lies on the broadside side of escapeDir+180: return escapeDir + 180
cap = 80; if d > holdBase: cap = max(30, 80 - 30·(d - holdBase)/R_S)
off = min(|broadsideOffset|, cap)                 // section 8
if broadside prefers left && !inDanger:  return aimFacing - off
if broadside prefers right && !inDanger: return aimFacing + off
return aimFacing
```

### 4.9 Heading reported to collision avoidance (`Ó00000(true)`, `STM:682-741`) [V]

`escapeDir` if (backOff or crowded) and valid; else `escapeDir` if S is not reckless-override, not overloaded/venting
and the incoming-damage evaluator flag `getEval().Õ00000()` is set [P]; else facing ∓ 90 if `allySide` = ±1; else
away from T if `d < holdBase` (escapeDir if valid) else `projBearing`. Only used while collision avoidance is active.

### 4.10 Target exemption from collision avoidance

Each frame the target is added to S's avoidance ignore set when `d > min(1.5·(R_S+R_T), R_S+R_T+150)` (not when closing
> 250 with < 2 s to contact) and T has > 500 hitpoints, or S is phased (`STM:478-481`, `N.java:3162-3175`). [V]

---

## 5. Where the range argument comes from (`BasicShipAI.pickManeuver`, partial — maneuver choice is out of scope)

Read but not fully decoded (`BasicShipAI.java:628-1596`). These modify what CAT §5.2 calls the engagement range. [P]
```
r = attackAI attacking-group range (or primary range)                     // :1053-1057
if r > gunRange && !longRangeKiter: r = gunRange                          // :1069-1073 [P: var47]
r = min(r, threatRange(T) + 200)                                          // :1090-1091  [V]
cautious/timid (and non-combat) vs a target of ≥ own size = "harass":     // :977-984, 1092-1121 [V]
     r = threatRange(T) + clamp(0.7·(myOutRange - threatRange(T)), 50, 200)   (HARASS_MOVE_IN: r = max(r, myOutRange))
aggressive/reckless/override: r = min(max(0.7·x, x-200), r), ≥100          // :1123-1128 [P: x = attackAI.super.super()]
if !aggressiveLike && !harass: r -= 100                                   // :1148-1150 [V]  (steady ships hold 100 closer)
```
Then the range actually passed to `StrafeTargetManeuverV2` varies by branch [V for the formulas, P for the conditions]:
- allies between S and T (90° cone) with a side bias → `r` with an explicit strafe side, 2 s (`:1168-1201`);
- S overloaded/venting → `max(r, d − 200 − radii)`, 3 s (`:1226-1231`);
- enemy size-weight in the 120° arc toward T (within d+1000) exceeds allied weight in the 150° arc (within d+1500) by
  more than max(4, own weight), with `d < max(reachT, r) + radii + 750`; or enemies in the
  170° arc behind S, or other enemies within `max(1500, d+500)` of T on S's side (190° arc), or the incoming-damage
  flag → `max(r, d − 200 − radii)`, 2 s (`:1271-1304`; counters `N.java:2897-2922, 2995-3019`);
- facing within 60° of T and an allied side imbalance → `max(r, d − 200 − radii)`, 2 s (`:1329-1346`);
- **far** (`d > r + radii + min(r, 1000)`): pursuit maneuver (6.1) for some, otherwise
  `max(r, min(threatRange(T) + 500, d − 300 − radii))`, 2 s (`:1351-1411`) — the ship closes to **500 outside T's
  reach** and holds there while T's reach is long enough to keep it "far";
- **Correction (checked 2026-11-17 against `BasicShipAI.java:238-240`):** the attack-mode lines below are dead code. `pickAttackModeIfNeeded` forces modes `new` and `Ó00000` back to the default `Ô00000` every frame, so mode B and the back-away maneuver (6.2) are never picked; see decisions.md §3.5.
- otherwise by attack mode (`pickAttackModeIfNeeded`, `:192-235`, re-rolled every 10–20 s: ships with max speed >
  100 + U(0,50) get mode A with 75%, else the size rule; size rule: frigates A; destroyers 70% A / 30% B; cruisers
  and capitals 60% A / 40% B):
  - kiting (S outranges T: `r > threatRange(T)`) in mode B: 50% Strafe(r) 5 s, 50% **back-away maneuver** (6.2) 3 s
    (`:1464-1476`);
  - mode A: Strafe(r) 5 s or 8 s (`:1479-1508`);
  - mode B: 50% Strafe(r) 5 s, else back-away 3 s (or pursuit vs fighters) (`:1518-1544`).
  - "var178" (capital vs frigate/fighter, or automated ships) always picks Strafe.
- Map border within `max(500, range/2 + 300)`: Strafe(1200) with `AVOIDING_BORDER` (`:782-799`).

---

## 6. The other maneuvers

### 6.1 Pursuit — `com.fs.starfarer.combat.ai.movement.maneuvers.oOOO` (`obf/.../maneuvers/_c71.java`) [V]

RC7 (2026-11-19): the class is `maneuvers.super` (`decomp-rc7/.../maneuvers/super.java`). Corrections from RC7: the
strafe bias is the sign from the target's bearing to the **enemy centroid** (`OO0O.Ò00000(Ship, OoOO)`, the cast picks
that overload), not the allied side; the "much bigger" back-off needs the target to be a threat in the evaluator
(`OO0O.java:3185`); "bearing rate > 30" is the target's **closing speed** > 30 (`OO0O.java:400`); the lateral match
compares the target's relative velocity with our facing ± 90 and weighs it by the target's own speed. Ported in
`sim/vanilla/Maneuvers.kt` `pursue` / `pursueSlow`.
Chosen when T is far and `DO_NOT_PURSUE`/`BACK_OFF` are not set, mostly for ships whose guns point forward (if the
broadside check says "not aligned", Strafe(0.5·r or 0.15·r) is used instead) (`BasicShipAI.java:1364-1386, 1483-1493,
1525-1535, 1555-1559, 1572-1582`). Sets `PURSUING`. Direct control.
```
holdP0 = 0.5·(attackAI.private()·1.5 [cautious/timid: attackAI.String()] [override: attackAI.super.super()]) + 0.75·(R_S+R_T)   // :36-57, 133-145 [P: which ranges]
projSpeed = group speed; if none and d > 3000: max(50, maxSpeed·(1 - 0.5·min(1,(d-3000)/3000)))   // intercept lead when far
heading = bearing to lead point (3.4)                                          // :111-123
every 0.5-1 s: sideBias = enemies in 300° arc behind (within max(1500,d+500)) ? alliedSideSign(S,T) : 0      // N.java:1997-2008
               retreatFlag = (other enemies within max(1500,d+500) of T, in the 190° arc on S's side
                              && d < max(1500, 2·optimal + R_S + R_T)) || S.hard > thr (4.3)   // :158-197
               (cleared for automated ships not venting and for the reckless override)
facing = heading (always); turnToFacing
if retreatFlag || S overloaded/venting: ACCELERATE_BACKWARDS
elif speedFrac < 1 && |v|/max > speedFrac: DECELERATE                       // speedFrac 0.25 when kiting and close, else 1
else:
   holdP = min(max(0.75·optimalNonMissile + 0.75·(R_S+R_T), holdP0), 1000 + 0.75·(R_S+R_T))   // published as MANEUVER_RANGE_FROM_TARGET
   if d < holdP && !T.fighter: ACCELERATE_BACKWARDS if d < explosion margin, or T ≥2 sizes bigger and threatening, or bearing rate > 30°/s
   elif (d > 1.5·holdP0 && !(T much bigger)) || (d > optimal + 0.75 radii && d > holdP0):
        ACCELERATE if dot(unit(heading), v) < 1.05·max
strafe: sideBias ≠ 0 ? (sideBias ≥ 0 ? RIGHT : LEFT)
        : when close and T moves laterally (> 5 su/s): strafe the way T's relative velocity points (match it)   // :269-302
```

### 6.2 Back away — `com.fs.starfarer.combat.ai.movement.maneuvers.if` (`obf/.../maneuvers/if.java`) [V]
3 s (±0.5). Sets `BACKING_OFF`. `moveInDirection(bearingToLead + 180)` at full speed, facing the lead point with the
**uncapped** broadside offset (or the armor turn when in danger) (`if.java:30-127`). It does not stop at any range.

### 6.3 Others (identified; movement-relevant summary)
| class (file) | what it does | used by | conf. |
|---|---|---|---|
| `AttackRunManeuver` | fighter/bomber attack runs | `FighterAI` only (`FighterAI.java:574-614`) | [V] use |
| `RetreatManeuver` | retreat order: heading toward own map edge, bent into the widest gap among enemies (size ≥ own) within 2000 and away from other edges within 2500; travel drive near the edge; engine-AI driven | order response `oooO.java:140`, fighters | [V] skim |
| `EscortTargetManeuverV3` | escort a bigger ally / carrier escort | `BasicShipAI.java:1028-1035` etc. | [U] |
| `ExploreManeuver` | no target | `BasicShipAI.java:931` | [U] |
| `ooOO` (`_c73.java`) | move to a point (no target / assignment) | `BasicShipAI.java:762` | [U] |
| `ooOo` (`_c74.java`) | move to a point while facing the nearest enemy (orders, border) | `oooO.java`, `BasicShipAI.java:798` | [P] skim |
| `private` / `OOOo` | hold a fixed location / station: no movement | `BasicShipAI.java:631-633` | [V] |
| `G` | threat response for very slow ships (max speed ≤ 40 or turn ≤ 20): run or back off and vent | `D.java:171-215` | [V] (rare) |
| `oOOo` (`_c72.java`) | face and hold range with DECELERATE in band | only via attack mode `Ó00000`, which is always overwritten (`BasicShipAI.java:209-215`) → dead | [V] |
| `return` | old strafe | only with `ALLOW_OLD_STRAFE = true`, default false (`BasicShipAI.java:57`) → dead | [V] |
| `H` | | needs `var78`, forced false (`BasicShipAI.java:1444`) → dead | [V] |
| `ProceedToTargetWhileAvoidingDanger`, `X`, `Y`, `K`, `classsuper`, `for`, `O0OO`, `OoOO`, `OoOo`, `E`, `M`, `O`, `_c70` | not traced; `M`, `O`, `HeadToTargetWhileAvoidingEnemiesManeuver` are fighter maneuvers | | [U] |

---

## 7. Collision avoidance ("flocking") — `com.fs.starfarer.combat.ai.collisions.CollisionAnalysisModule` via `com.fs.starfarer.combat.ai.movement.oOOO`

There is **no separation force or spacing rule**. Avoidance is a velocity-obstacle check that takes control away from
the maneuver only when a collision is imminent. [V] (`CollisionAnalysisModule.java`, cited `CAM:line`)

Which ships count (`BasicShipAI.java:492-539`, `CAM:70-139`):
- non-fighter ships within `2·R_S + 2000`; allies and enemies alike;
- the other ship must be of ≥ own size, or an ally with disabled engines, a SHIP-class drone, or a hulk; a frigate
  ignores lighter frigates (except the player ship);
- in the module: smaller ships are added only if S is much lighter (`mass_S ≤ 0.75·mass` or `hull_S < 2·mass`) or the
  other is a station/locked/drone (`CAM:151-163`), and even then a smaller (non-drone, unlocked) ship neither triggers
  avoidance nor adds a cone (`CAM:324-329, 405-410, 444-480`); cruisers/capitals with an intercept order skip ships
  without one (`CAM:125-131`);
- ships in an escort chain are ignored (`N.java:2191-2217`), and so is the maneuver target (4.10).

Trigger (`CAM:263-442`):
```
tau  = min(5, maxSpeed / ((acc + dec)/2))                              // CAM:687-695  (time to reach max speed)
reach = R_S + R (+700 vs stations; ×1.25 if listed again)
skip if dist > reach + 750
closing = dot(unit(S - O), vO - vS)                                    // both velocities scaled by time mult
skip if closing < -10 (-100 vs weak hulks)
ttc = max(0, dist - reach) / closing
avoid if (ttc < tau || dist < reach + 50) && not in ignore set
the "avoiding" state lasts 0.25·tau after the last trigger                // CAM:505-547
```
Heading while avoiding (`CAM:553-665`): each object becomes an angular cone (from where it is now to where it will be
after `min(tau, ttc)`, widened by its angular size, ≤ 170°); free gaps between cones are listed; the chosen heading is
the point of a gap nearest to a preferred direction = `3·unit(desiredHeading) + unit(v)` (if `|v| > 10`; else the
desired heading; with no desired heading: velocity direction if `|v| > 30`, else facing), with special cases for
imminent hits and missiles. The engine AI then flies that heading at full speed (`speedFrac` = 1,
`movement/oOOO.java:95-131`) while turning to the maneuver's facing (3.3).

For a 10–20 s fleet forecast this matters only for ships of similar or larger size closing on each other within a
few hundred units; it does not keep allies apart otherwise. Allies do get out of each other's line of fire through
`allySide` (4.2) and spread through `sideCentroid` / the ally-count side choices.

---

## 8. Facing preference (broadside) — `com.fs.starfarer.combat.ai.movement.maneuvers.V`

`obf/.../maneuvers/V.java` [V]. Recomputed at construction and every 0.5–1 s (`STM:102, 416`).
```
r  = attackAI.õ00000() - 100            // gun range (primary if negative) minus 100   (V.java:33-35, 82-84)
for dir = facing .. facing+360 step 10:
    rel = dir - facing (0..360)
    skip rear: 100 < rel < 260   (front-shield ships: skip outside ±(shieldArc-20)/2); rel = 0 never skipped
    p = S.loc + unit(dir)·max(0.8·r, r - 0.75·R_S)
    score(dir) = Σ weapons (enabled, ammo > 0, cooldown ≤ 5 s; guided-poor/DO_NOT_AIM missiles skipped)
        that can hit p: within slot arc + angularSize(30, dist) (+20° hardpoints) and range + 22.5 + R_S
        (+300 if the slot points within 15° of the nose):
        weight small 1 / medium 3 / large 7; PD turret 0, PD hardpoint ×0.5; PD_ONLY 0;
        ×1.5 if EMP/s > 10·weight and T has no defences or is helpless; hardpoint ×1.25
best left (rel < 180) and best right; nose score = score(rel 0)
offset = 0 if nose ≥ best - 0.5 on both sides, or nothing scores;
       else the better side's rel (ties: the side in PREFER_LEFT/RIGHT_BROADSIDE, set randomly for 30-60 s)
signed offset in (-180,180]; "aligned" if |offset| ≤ 5 (frigates) / 11 (others)
```
How it limits movement: forward thrust is along the facing, so a ship holding a broadside offset `off` near `T`
approaches at roughly `acc·cos(off)` plus strafe toward the bearing (only once `off > 60°`), and builds tangential
speed. Far from range the cap falls to 30° (4.8), so broadside ships close nose-first and swing broadside near range.
Strafing is suppressed whenever the desired facing is more than 45° from the current one (4.5), i.e. while turning.

---

## 9. CAT's model compared with vanilla

CAT sources read: `docs/v2-plan.md` §4, §5.2, §5.3, §5.5, §13.8; `src/org/starficz/combataitweaks/sim/Pursuit.kt`,
`sim/Motion.kt`.

### 9.1 Differences that make CAT chase harder or close faster (most likely contributors first)

1. **Press-in always −200** (`Pursuit.kt:62-67, 92-95`, plan §5.2 step 7). Vanilla presses only when T's flux is above
   S's: `200·min(1, Δflux·k)`, and **×0.25 for steady, cautious and timid** (max 50) (`STM:1050-1057`,
   `N.java:112-141`). Officer-less ships default to the faction's pick, fallback steady. Against a P with flux ≤ the
   enemy's, vanilla presses 0. Typical gap: 150–200 units for steady ships, 0–200 for aggressive ones.
2. **Intercept lead and velocity feed-forward** (`Pursuit.kt:207-236`, plan §5.3). CAT aims at a hold point led by P's
   velocity × up to 3 s and adds P's velocity to the desired velocity, i.e. it plans an intercept and matches P.
   Vanilla has no positional aim point and never matches velocity: it faces the *weapon* lead point (lead time
   `≈ d/(closing + projectile speed)`, section 3.4) and thrusts along its facing only while `d > hold + 20`
   (`STM:1217-1255`). Against a P that flees or turns, vanilla flies a pursuit curve and lags; CAT cuts the corner.
3. **No back-off besides the flux threshold.** Vanilla stops closing, or backs away, whenever any of these hold
   (`STM:1197-1271, 1382-1404`), at any distance:
   - `fluxDisadv` (S's flux > T's + 0.1 and > 0.5, or hard flux > T's + 0.25 with flux > T's + 0.1): blocks the
     approach and backpedals. **Correction to plan §13.8** ("checks it only under a condition not decoded yet"): the
     condition `enemiesBehind && !reckless` only decides whether it *also* sets `backOff` (`STM:951-954`); the movement
     effect of `fluxDisadv` applies always (branch 2 requires `!fluxDisadv`, branch 3 fires on it). It is not disabled
     by `backingOffWhileNotVentingAllowed`;
   - `!shieldCovers`: a second threat outside S's shield coverage (fleet fights: P's allies flanking the enemy);
   - `inDanger`, `badTarget`, `threatOfT` combined with the above;
   - the **back-away maneuver** (6.2): 3 s straight away. In attack mode B (about 30% of destroyer and 40% of
     cruiser/capital mode periods; fast ships mostly mode A) it is picked about half the time `pickManeuver` gets to
     the attack-mode stage, whether or not S outranges P [P: how often the earlier branches return first];
   - `DO_NOT_PURSUE` set by any back-off, which keeps the pursuit maneuver from being picked.
4. **Staged approach from far away** (section 5): vanilla's range argument when far is
   `max(r, min(threatRange(P) + 500, d − 300 − radii))`, and `max(r, d − 200 − radii)` in several crowded cases. A
   short-ranged enemy facing a long-reach P can sit 500 outside P's reach instead of closing to its own range. CAT
   drives straight to the hold distance. [P: branch conditions]
5. **Base range not capped by P's reach**: vanilla uses `min(r, threatRange(P) + 200)` and cautious/timid ships hold
   at `threatRange(P) + 50..200` (`BasicShipAI.java:1090-1121`). Mixed sign: the −100 for non-aggressive ships
   (`:1148-1150`) puts steady ships 100 *closer* than CAT's formula before the press. Net for a steady enemy:
   vanilla `min(r, reachP+200) − 100 − (0..50) + radii` vs CAT `r − 200 + radii` → CAT 50–100 closer; more when P's
   flux is low (press 0).
6. **Orbit**: in the band vanilla strafes every frame and orbits at up to max speed (4.5); tangential motion pushes the
   ship outward until it re-thrusts at `hold + 20`. CAT parks at the hold point with P's velocity. Effect on mean range
   is outward for vanilla [P: magnitude not measured].
7. **Broadside ships**: forward thrust along a facing up to 80° off the bearing (30–80° when far) makes their radial
   approach slower and curved; CAT accelerates straight along the radial with the best combined thrust
   (`Motion.maxAccelToward`). Strafe toward the bearing is added only once the facing is > 60° off.

### 9.2 Differences in the other direction (vanilla closer or more aggressive than CAT)

- **Helpless P**: when P is overloaded > 3 s or venting > 4 s, every enemy with `shieldCovers && !fluxDisadv &&
  !badTarget` rushes at full speed to `max(200 + radii, explosionSafe)` regardless of `hold` (`STM:1197-1216`).
  Model this for P's vent/overload branches.
- **No arrival braking**: vanilla coasts through the band and only backpedals below `hold − 100`, so transient
  overshoot inward of up to ~100 + momentum. CAT brakes to the point (`sqrt(2·dec·dist)`) with a ±50 band.
- The band is asymmetric: approach above `hold + 20`, back off below `hold − 100` (CAT: ±50).

### 9.3 Corrections to CAT's existing translations

- **Plan §13.8, "how it backs off"**: with `backOff` true, *frigates and destroyers* are outside the `engage` test
  at every distance and **retreat at full speed** (`moveInDirection(escapeDir or bearing+180±15°)`) — not only when
  "in danger". Cruisers/capitals retreat the same way when `d < hold` (not `hold − 100`) and close back to `hold`
  when beyond it (`STM:1164-1170, 1382-1404`). The steady Shrike in the trace that held 550–600 at hard flux 0.54–0.86
  fits the **safe-vent hold** instead (`STM:975-1023`): with `SAFE_VENT` set (vent module), steady/aggressive/
  reckless ships drop `backOff` and hold just outside P's weapon reach (`max(threatRange, beamRange) + radii`), then
  vent. [P: SAFE_VENT timing belongs to the vent module]
- **Plan §13.8, threshold**: matches the code (`STM:778-842`), including the CR term and the intercept +0.2.
- **Plan §5.3** "steers to arrive and stop... match P's velocity": not vanilla (9.1 items 2, 6; 9.2).
- **Plan §5.5 facing**: vanilla scores by weapon size weight (1/3/7), not DPS; PD turrets 0, PD hardpoints ×0.5,
  hardpoints ×1.25; rear 100°–260° excluded (front shield: outside the shield arc − 20); keeps the current facing if it
  is within 0.5 of the best; offset capped at 80° (30° far out); dead zone ±5°/±11°; target point at
  `max(0.8·(gun range − 100), gun range − 100 − 0.75·R_S)`. Front-shield ships also bias facing toward a second
  threat (4.8).
- **Plan §4 / `Motion.kt:95-101`**: over-max bleed is `2·max(acc,dec)` only under forward/backward thrust; under
  strafe, DECELERATE or no thrust it is `2·acc` (section 2). Turning: vanilla stops thrusting when the *coasting*
  stop (`w²/turnAcc`, coast rate 0.5·turnAcc) lands within 1°, and brakes actively at full `turnAcc` only if the
  coast would overshoot; idle rotation decays at 0.5·turnAcc (CAT's `damp` uses the full rate). Small effects.
- **Movement primitive**: vanilla's `moveInDirection` (3.1) picks discrete thrusters greedily and doesn't cancel
  sideways drift; CAT's `steerToVelocity` does. Small effect, but retreat/approach paths keep their initial drift
  longer in vanilla.

---

## 10. Minimal faithful model for the forecast (suggested, derived from the above)

Per enemy whose maneuver target is known, at ~60 Hz or a coarser step with the same rules:
```
state: pos, vel, facing, w, holdBase (live MANEUVER_RANGE_FROM_TARGET minus the press if you can't see flux,
       else recompute r per section 5), orbit side (start from the observed lateral velocity), maneuver timer
each step:
   compute press (4.4) from both flux levels and personality -> hold
   flags: helplessT, backOff (threshold), fluxDisadv, shieldCovers (if fleet geometry is simulated), safeVentHold
   apply the decision tree of 4.5 with thrust along FACING, strafe side per 4.6 (sideCentroid first)
   facing = lead bearing ∓ min(|broadsideOffset|, cap(d))  (4.8), turn per 3.2
   engine per section 2 (discrete commands, no drag)
   every 2-5 s (±0.5): re-roll the maneuver: with probability per section 5, a 3 s back-away (6.2) for mode-B ships
```
Leave out collision avoidance unless ships of similar size are within a few hundred units on collision courses.

---

## 11. Not decoded / not verified

- Meaning of several inputs from other modules: the threat evaluator `com.fs.starfarer.combat.ai.D` (per-ship threat,
  `heavyThreat`), the incoming-damage evaluator `com.fs.starfarer.combat.ai.C` (`getEval().Õ00000()`), the recent-
  damage statistics in `fluxDisadv` c), `SAFE_VENT` / `BACK_OFF` timing (vent module `com.fs.starfarer.combat.ai.A`).
- The attack module's range getters (`AttackAIModule.Ó00000/õ00000/private/String/Oo0000/super.super`,
  `obf/combat/ai/attack/AttackAIModule.java:95-101, 2021-2047`): left to CAT §5.2; their exact mapping to "primary",
  "gun", "optimal", "max" range was not re-verified here.
- `pickManeuver` branch conditions (section 5): formulas read, several booleans (`var44`, `var47`, `var64`, `var75`,
  `var139`, `var158`, `var161`) only partly interpreted. This is maneuver choice and belongs to another agent.
- Phase-ship attack-run behaviour (`PHASE_ATTACK_RUN*`) in Strafe: read, not written up.
- `EscortTargetManeuverV3`, `ExploreManeuver`, `ooOO`, and the small maneuvers marked [U] in 6.3.
- Exact semantics of `getAimAccuracy()` in the lead formula (larger → less lead is what the code does).
- RC4 vs RC7: constants not checked against the user's build.
