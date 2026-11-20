# Vanilla ship AI: ship systems (implementable spec)

Source: starsector-knowledge skill (`C:\Users\starf\.claude\skills\starsector-knowledge`), game **0.98.5a-RC4** (the user
runs RC7: relocate by grep if numbers drift). Everything that cites `obf/` is a **translation of obfuscated code**.
Obfuscated identifiers are given only so the citation can be found; never put them in mod code. Paths are skill paths
(`obf/...` = `com.fs.starfarer...` with the prefix stripped, `data/...` = real game data). Case-colliding class files are
stored as `_cNN.java` (`obf/_renames.csv`): `a` = `_c78.java`, `b` = `_c79.java`, `oooo` = `_c81.java`,
`O0oO` = `_c76.java`, the long-named mine-strike AI = `_c77.java`.

Legend: **[V]** verified by reading the code. **[I]** inferred (meaning of an obfuscated member, or a class-to-aiType
identification, deduced from use). **[?]** not decoded / not verified. Companion specs: `shields.md` (shield AIs, the
`C` incoming-damage evaluator §1.4, the threat evaluator `D` §1.2, `missileDir`/`collisionDir` §1.3), `decisions.md`
(flags table §5, engaged/orders §6, `gunRange`), `movement.md`.

Conventions (same as the other specs):
- `ord(size)`: DEFAULT 0, FIGHTER 1, FRIGATE 2, DESTROYER 3, CRUISER 4, CAPITAL_SHIP 5. `lowHull` = `hp < 150*ord(size)`.
- `withinArc(center, width, angle)`: |angle - center| <= width/2 (`Utils.o00000(center, width, ...)`, shields.md header).
- `weight(ship)` = size weight (fighter 1, frigate 1, destroyer 2, cruiser 4, capital 8; x0.25 non-combat; x0.1 drone)
  = `N.Ò00000(ship, true)` (`obf/combat/ai/N.java:2956-2990`, see decisions.md header).
- `closing(a, b)` = `N.Ò00000(a, b)` = `dot(unit(a - b), vel_b - vel_a)` (`N.java:393-402`): positive when the distance shrinks.
- `gunRange` = `AttackAIModule.õ00000()` (`AttackAIModule.java:2045`; decisions.md:263: range of the best-scoring non-missile
  group, 2000 if none).
- `threatTotal` = `D.ô00000()`, `highThreat` = `D.String()` = `threatTotal > 0.5*k`, `someThreat` = `D.Ó00000()` =
  `threatTotal > 0.1*k`, `allPassiveA` = `D.Ö00000()` (true when no entry), `allPassiveB` = `D.õ00000()` (false when no
  entry), `k = 2 + bravery` (default 7) (`obf/combat/ai/D.java:60-81`, `:223-236`, `:277-290`; shields.md §1.2).
- `IntervalTracker(min,max)` (`obf/util/IntervalTracker.java:6-60`): `intervalElapsed()` is true for exactly one frame,
  then the next interval is drawn uniformly in [min,max]; the first interval is drawn at construction (ship creation).
  Every "interval" below is such a tracker, advanced with the real frame dt.
- `flag(f)` default duration 0.5 s; `flag(f, d)` sets duration d (only when the flag is new; see decisions.md header).

---

## 0. Framework

### 0.1 Who runs the system AI, and with what inputs [V]

`BasicShipAI` constructor: `systemAI = ship.getSystem().getSpec().createSystemAI(ship, aiFlags, threatEvalAI, attackAI,
flockingAI, this)` (`obf/combat/ai/BasicShipAI.java:165-167`), i.e. `M.createSystemAI` switch on the spec's `aiType`
(`obf/loading/specs/M.java:922-1005`, enum `M.O0` at `:1054-1087`). Fighters (`FighterAI.java:136`) and drones
(`DroneAI.java:114`) build theirs the same way. A phase-cloak hull's cloak slot gets its own AI via the shield path
(shields.md §0); damper-on-the-cloak-slot is a special case, out of scope.

Each frame, after the shield AI and the ship's own `eval` (`BasicShipAI.java:395-431`):
```
target = this.target                                  // the ship's weapon/ship target
if target == null: target = N.<pickTarget>(ship); if still null: take the escorted/leader ship's target   [I: helper names]
if target == ship: target = null
unseen = target != null and !N.o00000(originalOwner, target)       // not visible (fog) and not in the side's seen-enemies set (N.java:3451-3474)
aiFlags.setFlag(TARGET_FOR_SHIP_SYSTEM, 1.0 s, unseen ? null : target)
systemAI.advance(dt, missileDir, collisionDir, unseen ? null : target)       // missileDir/collisionDir: shields.md §1.3
```
The AI acts through one command, `USE_SYSTEM` (obfuscated `Ship.oo.Õ00000`, mapping `Ship.java:1299-1300`; handled
`Ship.java:2185-2188` -> `system.fire(targetLoc)`). For every system below it is the same call for "activate" and
(toggle systems only) "deactivate".

### 0.2 System state machine (data from `ship_systems.csv`) [V]

Charge tracker `systems.A` (`obf/combat/systems/A.java:6-290`): `IDLE -> IN (charge up) -> ACTIVE -> OUT (charge down) ->
COOLDOWN -> IDLE`. `isOn()` = IN or ACTIVE; `isActive()` = IN, ACTIVE or OUT (`systems/F.java:525-533`, AIs test
`isActive()`); `getCooldownRemaining()` is non-zero only in COOLDOWN. Non-toggle: ACTIVE lasts exactly `active` s, OUT
`down`, then COOLDOWN `cooldown` s (`A.java:201-240`), so a use occupies `in + active + down + cooldown` of which the AI
sees "active" for `in + active + down`. A use consumes one charge (`deductOneAmmo`, `A.java:49-120`) when the system
has `max uses`; `regen` = charges per second (`ooOO(maxAmmo, regen, 1)`, `systems/F.java:93-95, 134-150`; so regen 0.1 = one
charge per 10 s) [I: regen continuous, one charge at a time]. Activation also fails if `raiseFlux(fluxPerUse)` fails (flux would
exceed max) (`A.java:60-67`). While IN/ACTIVE the tracker charges `fluxPerSecond*dt` (`A.java:187`); if that fails the system
drops to OUT (`:188-208`). Toggle systems (`toggle=TRUE`): a second `USE_SYSTEM` command (a new press) while IN/ACTIVE
sends it to OUT; `active = 0` means ACTIVE has no timeout (fortress shield), `active > 0` caps it (burn drive: 5 s).
Flux per use/second values are `flat + baseRate*baseDissipation + baseCap*baseCapacity` (AI constructors, e.g.
`_c81.java:48-52`; CSV columns `flux/use`, `f/u (base rate/cap)`, `flux/second`, `f/s (base ...)`). The `flux/second = 1`
entries are a flat 1 flux/s (negligible).

### 0.3 aiType to class map (how identified) [I]

The enum `M.O0` has 33 constants in the same order as the `createSystemAI` cases (`M.java:1054-1087` vs `:922-1005`),
but the constant names are obfuscated, so the class for each aiType was identified from content: the system class it
casts (`createSystem`, `M.java:884-912`: ENGINE_MOD -> `systems.L`, SHIELD_MOD -> `systems.C`, STAT_MOD -> `systems.oo0O`,
FAST_RELOAD -> `systems.class`, AMMO_RELOAD -> `systems.H`, DISPLACER/TELEPORTER -> `systems.int`, WEAPON -> `systems.S`,
EMP -> the long-named class), the stats-script/AI-info class it imports, and its behaviour. `M.java:302` confirms the
constant `for` = MANEUVERING_JETS. Confidence per row:

| aiType | AI class (real name) | skill path | basis | conf. |
|---|---|---|---|---|
| MANEUVERING_JETS | `system.classsuper` | `obf/combat/ai/system/classsuper.java:22-177` | enum constant `for` (`M.java:302`) | V |
| FORTRESS_SHIELD | `system.oooo` | `_c81.java:17-118` | casts `systems.C` (SHIELD_MOD), sets KEEP_SHIELDS_ON | V |
| DAMPER_FIELD | `system.O00O` | `O00O.java:18-215` | calls `DamperFieldStats.getDamper`, `_omega` id test | V |
| EMP | `system.L` | `L.java:15-59` | casts the EMP system class, `getPotentialTargets` | V |
| WEAPON_BOOST (ammofeed, highenergyfocus) | `system.R` | `R.java:19-114` | generic spec-`weaponTypes` offense AI | I |
| HIGH_ENERGY_FOCUS (legacy, unused) | `system.forsuper` | `forsuper.java:18-107` | reads ACTIVE-state `shieldDamageTakenMult` (HEF's commented-out drawback) | I |
| TARGETING_FEED / DYNAMIC_STABILIZER | `system.S` / `system.K` | `S.java`, `K.java:19-153` | `K` = weapon rule + jets-style turn rule, casts generic `F` (ENGINE_MOD) | I |
| LIDAR_ARRAY | `system.X` | `X.java:21-188` | imports `LidarArrayStats`, `tempLAS` | V |
| FAST_RELOAD | `system.return` | `return.java:14-128` | casts `systems.class`, MISSILE weapons | V |
| BURN_DRIVE (microburn, nova_burst) | `system.a` | `_c78.java:31-560` | burst-movement ctor flag, no toggle-off branch | I |
| BURN_DRIVE_TOGGLE (burndrive, combat_burn) | `system.A` | `A.java:36-985` | `isActive` branch + toggle-off rules | I |
| PHASE_DISPLACER | `system.Y` | `Y.java:25-272` | `getDisplacerDestination()`, drone/fighter AIs | I |
| FLARE | `system.class` (AI) | `class.java:17-130` | `getId().contains("active")`, missiles | I |
| CANISTER_FLAK | `system.H` (AI) | `H.java:16-108` | counts enemy fighters, flight time of the projectile | I |
| DRONE_STRIKE | `system.dosuper` | `dosuper.java:21-338` | imports `DroneStrikeStatsAIInfoProvider` | V |

`highenergyfocus.system` has `"aiType":"WEAPON_BOOST"` (the HEF aiType line is commented out, `data/shipsystems/highenergyfocus.system:4-5`),
so ammofeed and HEF run the same class.

### 0.4 Flags the system AIs set (all `flag(f)` = 0.5 s unless stated)

| Flag | Set by | Condition | Source |
|---|---|---|---|
| `DO_NOT_VENT` | EMP, WEAPON_BOOST, DYNAMIC_STABILIZER, LIDAR, damper (plus the unread TARGETING_FEED/TEMPORAL-type AIs `S`, `G`) | every AI interval while the system `isActive()` | `L.java:43-46`, `R.java:46-49`, `K.java:34-37`, `X.java:55-58`, `O00O.java:62-65` (damper: `isOn()`) |
| `DO_NOT_VENT` | PHASE_DISPLACER | every frame the system is ready (not active, no cooldown, has a charge) and `flux < 0.99` and `highThreat` | `Y.java:52-54` |
| `KEEP_SHIELDS_ON` | FORTRESS_SHIELD | system on and `fluxLevel < 0.95` (at its 0.25-0.5 s interval) | `_c81.java:83-85` |
| `DO_NOT_BACK_OFF` 5 s | BURN_DRIVE, BURN_DRIVE_TOGGLE | on the "long approach" dash rule (§8.3 R3, §9) | `_c78.java:509`, `A.java:570` |
| `BACK_OFF_MIN_RANGE` 1.0 s, value = min hardpoint range x0.8 + radii x0.75 - 50 | LIDAR_ARRAY | every interval with a target, whether or not it fires | `X.java:99-120` |
| `TARGET_FOR_SHIP_SYSTEM` 1.0 s | `BasicShipAI` | every frame (§0.1) | `BasicShipAI.java:417-421` |

Flags **read** by system AIs: `BACK_OFF`, `BACKING_OFF`, `RUN_QUICKLY`, `MOVEMENT_DEST`, `PURSUING`,
`MANEUVER_RANGE_FROM_TARGET`. Note `RUN_QUICKLY` is set only by the slow-ship threat-response maneuver `G`
(`obf/combat/ai/movement/maneuvers/G.java:69`; movement.md:474: ships with max speed <= 40 or turn <= 20), so for normal
ships every `RUN_QUICKLY` branch below is dead. The system AIs set no `DO_NOT_USE_FLUX`, `DO_NOT_USE_SHIELDS` or
`NEEDS_HELP` themselves (the shared `C` evaluator sets `NEEDS_HELP` and `HAS_INCOMING_DAMAGE`, shields.md §1.4).

### 0.5 Shared helper meanings used by the movement AIs (jets, burn drives, displacer)

| Name used below | Code | Meaning |
|---|---|---|
| `heading`, `desSpeed`, `desFacing` | `flockingAI.Ò00000()`, `.int()`, `.return()` (`obf/combat/ai/movement/oOOO.java:70, 87, 153`) | the current maneuver's commanded heading angle, speed and facing, set every frame (`BasicShipAI.java:360-390`); `Float.MAX_VALUE` = none. Which maneuver runs is movement.md/decisions.md. |
| `orderLoc` | `taskManager.getOrdersForFleetMember(...)` | location of the ship's current order target when the order is an assignment with a target; `null` otherwise (e.g. `_c78.java:167-199`) |
| `engaged` | `BasicShipAI.isEngaged()` -> `oooO.o00000()` (`BasicShipAI.java:624`, `oooO.java:165`) | the order module returned "free pick" because an enemy is within 3000 of the objective / the ship is near its objective under threat (decisions.md §6; `oooO.java:244-251, 310-335`) [I] |
| `fighterBlock` helpers | `N.o00000(...)` count overloads (`N.java:2528-2612, 2693-2760, 2858-2892`) | counts of enemy ships/bombers/missiles/hulks/asteroid mass in a cone of a given width and range ahead; exact filters listed where used |
| `allyDanger(path)` | `N.o00000(ship, target, from, to, speed, dur, range)` (`N.java:404-503`) | max over friendly non-fighter ships of `1 - dist(ally, segment)/(1.1*r_ally*(0.8 if its shield is off) + ...)`, 0 if none; `> 0.1` = blocked by a friend |
| `strength(point, arc, range)` | `N.o00000(ship, point, facing, arc, range, ...)` (`N.java:2897-3050`) | sum of `weight()` of enemy (or, 7-arg overload, allied) ships in the arc/range |

---

## 1. MANEUVERING_JETS (`maneuveringjets`, `plasmajets`) - class `system.classsuper` (`classsuper.java:22-177`) [V]

### 1.1 Effect and timing
`data/shipsystems/ship_systems.csv`: maneuveringjets IN 1, ACTIVE 5, OUT 1, cooldown 5, no charges (unlimited), no flux, no
restrictions (the ship fires, turns, strafes, shields normally). plasmajets: IN 1, ACTIVE 3, OUT 2, cooldown 5.
`ManeuveringJetsStats` (`data/shipsystems/scripts/ManeuveringJetsStats.java:10-32`), `effectLevel` ramps 0->1 over IN, 1 over ACTIVE, 1->0 over OUT:
```
IN/ACTIVE: maxSpeed += 50 (flat, NOT scaled by effectLevel); accel, decel += 200% * level; turnAccel += 30*level then +200%*level;
           maxTurnRate += 15 then +100%
OUT:       only maxSpeed and maxTurnRate are removed (immediately); accel/decel/turnAccel keep their last values until the
           script's unapply at the end of OUT [I: apply() does not touch them in OUT]
```
`clampTurnRateAfter: true`, `clampMaxSpeedAfter: false` (`maneuveringjets.system`): the turn rate is clamped to normal when it ends. The
AI computes the speed bonus once at construction as `maxSpeed(with ACTIVE script applied) - baseMax` (= 50 for maneuveringjets)
(`classsuper.java:41-47`).

### 1.2 Activation (interval 0.25-0.5 s, `classsuper.java:26, 66`)
```
skip entirely if: system.isActive() (IN/ACTIVE/OUT) or cooldownRemaining > 0 or outOfAmmo or engineDisabled      :53-56
fighter that is not wing leader: use iff the wing leader's system is on (copy)                                      :57-64
(else, on interval)
speedRule = (speedBonus > 50) or (fluxLevel == 0.0 and system.fluxPerSecond <= 0 and system.fluxPerUse <= 0)       :68-71
        // maneuveringjets (+50, no flux cost): true only while the ship's flux is exactly 0; plasmajets: bonus 125 (`api/impl/combat/PlasmaJetsStats.java:11`) > 50 -> always
orderLoc = order target location (assignment orders only) ; dOrder = dist(ship, orderLoc) or 0
engaged  = BasicShipAI.isEngaged()
quiet    = !engaged and dOrder > 1000 and (threatTotal <= 0 or allPassiveA)
quiet   |= target == null and !engaged and |vel| > 0.5*maxSpeed and (threatTotal <= 0 or allPassiveA)
if speedRule:
    if quiet: USE                                    // long approach to an order objective, or coasting with nothing around
    if retreating: USE
if system.fluxPerUse > 0 and fluxLevel + fluxPerUse/maxFlux > 0.75: return                                     :110-115
// "needs to turn": desFacing != MAX
a   = angleDiff(desFacing, facing); dir = closestTurnDirection(facing, desFacing)
t   = a / maxTurnRate;  if dir != sign(angularVelocity): t += (|angularVelocity| + maxTurnRate/2) / turnAcceleration
if a > 90 or t > 2 or t > 0.5*cooldown(5 -> 2.5): USE                                                           :117-133
// "needs to change velocity": heading != MAX and (orderLoc == null or dOrder > 500)
vDes = unit(heading) * desSpeed;   avgAcc = (accel + decel)/2
tV   = |vDes - vel| / avgAcc
ang  = angle(vDes, vel) if |vel| > 5 else angle(vDes, facingVector)
if ang > 90 or tV > 2 or tV > 2.5: USE                                                                          :135-153
// "backing off with hard flux not falling"
if mean(BACKING_OFF over last 5 s) > 0.8 and slope(hardFluxLevel, 5 s) > -0.02 and hardFluxLevel > 0.03
   and not slope(distance to nearest enemy >= frigate within 3000, 5 s) > 20: USE                               :155-165
```
(the three series are the per-ship statistics of shields.md §6 [I]). `USE` = `USE_SYSTEM`, one command, then the system is
active for `in+active+down` and cooldown 5.

### 1.3 Deactivation, flags, direction
None: not a toggle, no flags set. It is a pure stat buff; the direction is whatever the maneuvers command (`heading`,
`desFacing`). The AI fires it when the maneuver asks for a turn of more than 90 degrees or more than 2 s of turning
(from the current rate, counting spin-down), or a velocity change over 90 degrees or 2 s of acceleration. So in a fight it
is used mostly on flips/back-offs and strafe reversals; ~44% active time in the battle data fits a 7 s on / 5 s off ceiling
of 58%.
**Sim must capture:** per ship: facing, angularVelocity, maxTurnRate, turnAcceleration, accel, decel, velocity, the
maneuver's `desFacing`/`heading`/`desSpeed` (sampled at the AI's 0.25-0.5 s interval), BACKING_OFF history (5 s), hard flux
slope, distance-to-nearest-enemy slope, `engaged`, order distance, system state/cooldown. The buff must raise maxSpeed by 50
immediately at IN start, accel/turn per the level ramp, and drop maxSpeed/turn rate at OUT start.

---

## 2. FORTRESS_SHIELD (`fortressshield`) - class `system.oooo` (`_c81.java:17-118`) [V]

### 2.1 Effect and timing
CSV: toggle, IN 1.5, OUT 1.5, cooldown 0, `f/s (base cap)` 0.025 (**2.5% of base flux capacity per second**), flux is **hard**
flux (`hardFlux=TRUE`), `noFiring=TRUE` (no weapon fire while on), no charges. `FortressShieldStats`
(`data/shipsystems/scripts/FortressShieldStats.java:7-18`): `shieldDamageTakenMult *= 1 - 0.9*level` (so x0.1 at full level), `shieldUpkeepMult = 0`
(ship's own shield upkeep is zero while it runs). The system is an add-on to the ship's normal shield: the shield must be up
for the AI to act (below). The AI reads the multiplier at ACTIVE level once (`ÕÕO000 = 0.1`, `_c81.java:43-47`).

### 2.2 Activation and deactivation (interval 0.25-0.5 s)
```
if outOfAmmo: return
onTime = system.isOn() ? onTime + dt : 0
if 0 < onTime < 1.0 and fluxLevel < 0.99: return                  // hold the first second after switching on          :62-70
on interval:
  sh = ship.shield; if sh == null or sh.isOff(): return          // regular shield must be up; ALSO blocks switching the system OFF
  eval.update(full 360 scan, horizon 1e6)                        // C.if(), shields.md §1.4
  allHard = |fluxLevel - hardFluxLevel| <= 0.01
  if allHard and system.isOn(): USE (toggle off); return
  if system.isOn() and fluxLevel < 0.95: flag KEEP_SHIELDS_ON (0.5 s)
  cost    = sysFluxPerSec                                      // 0.025*baseCapacity
  if !spec.dissipationAllowed and !allHard: cost += max(0, dissipationRate - shieldUpkeep)   // dissipation lost while it runs (spec flag false for this system: CSV noDissipation blank -> allowed; branch dormant) [I]
  inc = eval.shieldFluxRate()                                  // C.super(): flux/s the shield would take from enemy weapon DPS + inbound projectiles within 2500 (shields.md 1.4.1-1.4.3), x fluxPerPointOfDamage x shieldDamageTakenMult
  if system.isOn():  cost += inc;        without = inc / 0.1
  else:              cost += inc * 0.1;  without = inc
  if system.isOn() and without*1.5 < cost: USE (off)
  elif !system.isOn() and cost < without:  USE (on)
```
Interpretation: switch on when running cost + (10% of incoming shield flux) is below the incoming shield flux; switch off
when the saved flux (x1.5 margin) no longer covers the running cost. With zero incoming fire the system is never on (cost =
0.025*cap/s > 0), it comes on as soon as sustained incoming shield flux exceeds ~2.8% of base capacity per second.

### 2.3 Flags / sim needs
Sets `KEEP_SHIELDS_ON` (blocks the omni shield AI's drop rules, shields.md §2 `keep`, and the front AI's equivalent) while
on and flux < 0.95. **Sim must capture:** the ship's shield-up state, soft/hard flux, base flux capacity and dissipation, the
incoming per-damage-type shield flux rate over the 2500 weapon scan (the same data the shield AI's `C` needs), system
state with the 1.5 s ramps (damage mult ramps linearly with `effectLevel`), hard-flux generation at `0.025*cap` per second,
`noFiring` while on, shield upkeep forced to 0. **CAT difference:** a captured fortress shield "only when already on"
misses the on/off economics above.

---

## 3. DAMPER_FIELD (`damper`, `damper_omega`) - class `system.O00O` (`O00O.java:18-215`) [V]

### 3.1 Effect and timing
CSV damper: IN 0.25, ACTIVE 3, OUT 0.25, cooldown 0, 2 charges, regen 0.05/s (20 s per charge), `noFiring`, `noShield`,
`noVent`. damper_omega: same but **no** `noFiring`. `DamperFieldStats` (`api/impl/combat/DamperFieldStats.java:14-39`): `effectLevel` is forced to 1 so the
effect is full from the first frame of IN to the end of OUT (3.5 s):
```
hullDamageTakenMult, armorDamageTakenMult, empDamageTakenMult *= m     m = 0.33 (fighter/frigate/destroyer), 0.5 (cruiser/capital)
```
Shield damage is unaffected (the shield cannot be raised while it runs: `noShield`). The ship cannot vent (`noVent`).

### 3.2 Activation (interval `IntervalTracker(0.0, 0.2)`, i.e. nearly every frame; `O00O.java:25, 61`)
Runs only if the damper has a charge (`getAmmo() > 0`, `O00O.java:58-60`; no cooldown test, cooldown is 0):
```
if overloaded or venting: return
if system.isOn(): flag DO_NOT_VENT; return
// geometry the shield covers
if shield on:  mCov = missileDir within [shield.facing, max(90, activeArc)] ; tCov = target within the same arc
elif omni:     mCov = tCov = true
else (front):  mCov = missileDir within 90 of ship facing ; tCov = target within 90 of ship facing
eval = C(ship, flags) with Ó00000(true) [drop eval also fills the damage totals], void(true) [meaning ?], String(!mCov)   // flux component counted only if the missile is not covered
eval.if()                                       // 360 scan, horizon 1e6
bigShot = missileDir != null and eval.bigShot360   // C.Õ00000(); non-strict danger: total > 0.5*armorRating or total > 0.25*hp  (shields.md 1.4.1)
minEta  = eval.minEta                           // C.ø00000()
dmg     = eval.armorDamage360                   // C.void()
eval.update(D, missileDir, collisionDir)        // drop eval: arc-limited totals overwrite dmg
if shield != null: dmg -= eval.armorDamageInArc  // = damage from OUTSIDE the shield arc
lowHull = hp < 150*ord
if shield != null:
    if bigShot and !lowHull and (eval.evalDrop or !mCov) and minEta < 1.0: USE
elif phaseCloak != null and damper is not the cloak:
    if bigShot and (eval.evalDrop or !mCov) and minEta < 1.0 and fluxLevel > 0.9: USE
elif bigShot and minEta < 1.0: USE
// sustained pressure
budget = armorRating + 0.1*hp
if D.primary != null: budget = armorEvaluator(arc 90 toward primary threat) + 0.1*hp
pressure = dmg > budget
if shield == null or !tCov:
    tgtLow = target != null and target.hp < 150*ord(target)
    if target != null and !target.isFighter: near = tgtLow and dist(ship, target) < radius + explosionRadius(target) + 50
        pressure |= near;  nearTgt = near
    if dmg > 0.25*budget and lowHull: pressure = true
if shield != null:
    if eval.evalDrop and !nearTgt: USE
    if pressure and (!nearTgt or !tCov): USE
elif phaseCloak != null and not the cloak:
    if pressure and !allPassiveB and fluxLevel > 0.9: USE
elif pressure and !allPassiveB: USE
if id endsWith "_omega":
    w = sum over non-decorative weapons of {S1, M2, L4} for disabled ones + engineDisabledFraction * (sum of all weights)
    if eval.evalDrop and w > 0.33: USE                      // effectively: any disabled weapon/engine share
```
(`eval.evalDrop` = "the shield would overload too soon", shields.md §1.4.2; `eval.armorDamage`/`minEta` as in `C.java:145-214`.)
So the damper is used when: a big inbound shot arrives within 1 s and the shield cannot or will not take it; or the damage
the armor/hull would take from outside the shield arc exceeds armor + 10% hp (in the primary threat's 90-degree arc); or the
shield is about to overload; or a nearly dead target is about to explode on the ship. No effect on flags beyond DO_NOT_VENT.

**Sim must capture:** per-type incoming damage (projectiles within 2500, ETAs), missileDir, whether it is inside the shield arc,
the drop-eval result, armor in the arc toward the primary threat, charges (2, 20 s regen), `noShield`/`noVent`/`noFiring` flags,
the hull/armor/emp multiplier by hull size applied for the full 3.5 s.
**CAT difference:** the task brief notes `DefenseSystem` is captured only when already on; vanilla's activation is predictive
(ETA < 1 s of a big hit, or an eval-drop) and the 3.5 s window starts immediately at full strength.

---

## 4. EMP (`emp`) - class `system.L` (`L.java:15-59`) [V]

### 4.1 Effect and timing
CSV: IN 0.5, ACTIVE 4, OUT 0.5, cooldown 3, `f/u (base cap)` 0.2 (**20% of base flux capacity per use**), `noFiring=TRUE`, no
charges. `data/shipsystems/emp.system`: range 500, `damage` 100 ENERGY, `empDamage` 500, AI hints `threatRange 600`, `threatAmount 4`, 360-degree arc.
Effect (`obf/combat/systems/_c91.java:70-122`, the long-named EMP system class): while `effectLevel == 1` (ACTIVE) it emits a
discrete arc each time the flicker timer wraps: period `0.25*(0.25 + 0.75*r)/(0.8*flickerRateMult)` s, `r` uniform
(`renderers/damage/C.java:16-70`; flickerRateMult default 1, `api/combat/EmpArcEntityAPI.java:35`), i.e. 0.078-0.31 s, mean
~0.2 s, about 20 arcs over the 4 s. Each arc picks one target from `getPotentialTargets(true)` weighted by closeness and
deals `damage` 100 (ENERGY, hits armor/hull, ship stats of the emitter) plus an EMP flux component of 500; missiles hit are
flamed out unless `empResistance` > 0 (`:77-93`). Targets: non-phased enemy ships' engines and damageable weapon/modules within
500 of the emitter slot (a shield blocks the arc only when the hit point is inside the shield arc; shielded parts are valid
targets only when the target's flux > 0.95 for the AI check, always for the arc pick), enemy non-flare missiles within 500
(`:187-277`). No target: a random point at 125 units (`:279-290`).

### 4.2 Activation (interval 0.25-0.5 s, `L.java:19-65`)
```
if system.isActive(): flag DO_NOT_VENT; return
if cooldownRemaining > 0 or outOfAmmo or overloaded/venting: return
if fluxLevel > 0.9: return
targets = system.getPotentialTargets(false)      // as above, but shielded engines/modules only if target.fluxLevel > 0.95
if !targets.isEmpty(): USE
```
`getPotentialTargets(false)` for ships: enemy (owner != mine), not hulk, not phased, not shuttle pod, with
`dist(emitter0, target) <= target.radius + ship.radius + 500`, and at least one engine slot or damageable module whose
position is within 500 of emitter 0 (every emitter slot for missiles); a shield-covered position counts only above 0.95 flux
(`_c91.java:218-273`). Missiles: owner != mine, not flare, within 500 of any emitter slot. No target-visibility test, no
distance-to-target rule, no per-use flux budget beyond `fluxLevel <= 0.9`. Hence it fires the moment any enemy engine or
missile is inside 500 units, and again as soon as the cooldown ends (cycle 0.5 + 4 + 0.5 + 3 = 8 s while enemies stay in range).

### 4.3 Flags / threat
Sets DO_NOT_VENT while active (all 5 s). EMP also feeds the **threat evaluator** of enemies (`threatAmount 4` when its
cooldown < 3, `D.java:549-563`; shields.md §1.2) and the `C` DPS scan (`C.java:731-757`), so enemies' shields raise against it.
**Sim must capture:** per ship emitter slot positions, enemy engine/module positions, shield state/arc/flux level of enemies,
missiles within 500, the 20%-cap flux per use, `noFiring` for 5 s (IN + ACTIVE + OUT = 5 s without weapons), and the arcs'
damage (100 + 500 EMP) at ~5 arcs/s on random valid parts.

---

## 5. WEAPON_BOOST (`ammofeed`, `highenergyfocus`) - class `system.R` (`R.java:19-114`) [I: class identity]

### 5.1 Effect and timing
- **ammofeed**: IN 1, ACTIVE 5, OUT 1, cooldown 10, no charges, no flux. `AmmoFeedStats`
  (`data/shipsystems/scripts/AmmoFeedStats.java:9-15`): `ballisticRoFMult *= 1 + 1.0*level` (x2 at full), `ballisticWeaponFluxCostMod *= 0.5` (immediately at
  IN start, not level-scaled). `weaponTypes [BALLISTIC]`.
- **highenergyfocus**: IN 0.25, ACTIVE 3, OUT 0.25, cooldown 0, 3 charges, regen 0.05/s (20 s per charge), 1 flux/s.
  `HighEnergyFocusStats` (`data/shipsystems/scripts/HighEnergyFocusStats.java:7-16`): `energyWeaponDamageMult += 50% * level`; the +100% damage-taken drawback is commented out
  (no downside in this build). `weaponTypes [ENERGY]`.

### 5.2 Activation (interval 0.25-0.5 s, `R.java:36-110`)
```
if system.isActive(): flag DO_NOT_VENT; return
if cooldownRemaining > 0 or outOfAmmo or overloaded/venting: return
target = target (null if fog-unseen)  ; if target == null: return
if fluxLevel > 0.9: return
for each weapon w of ship with w.type in spec.weaponTypes:            // regardless of w's own readiness
    any = true;  maxRange = max(maxRange, w.range)
    wt = {SMALL 1, MEDIUM 2, LARGE 7}; if STRIKE hint: wt *= 2; if beam and not burst-beam: wt *= 0.5
    total += wt
    if w.isFiring and (w.cooldown < 1 or w.cooldownRemaining <= 0): firing += wt
if !any: return
if maxRange <= 0: maxRange = 100000
d   = dist(ship, target);  rr = 0.75*(r_ship + r_target)
inR = maxRange >= d - rr ;  inHalf = 0.5*maxRange >= d - rr ;  clos = closing(ship, target) > 5
lastCharge = system.usesAmmo and maxAmmo > 1 and ammo <= 1              // keep the last charge
if (inR and clos and !lastCharge) or (inHalf and !lastCharge) or (firing > 0 and firing >= 0.5*total): USE
```
So it is **not** "whenever ready": it needs the target (visible) within the longest boosted-type weapon range while closing
(>5 u/s), or inside half range, or at least half of the boosted weapons (by weight) actually firing. `maxRange` is the weapon
`getRange()` of the spec's type (ballistic for ammofeed), already including passive bonuses at the time of the check.
Interval 0.25-0.5 s. It also never runs above 0.9 flux, with the target unseen, overloaded/venting, or on the last
charge (highenergyfocus) unless the firing-weight clause holds.

### 5.3 Legacy HIGH_ENERGY_FOCUS AI (`forsuper.java:51-113`), not reachable from current data [I]
Interval 0.25-0.5 s, not used by any shipped `.system`. For the record: needs the target visible and any weapon of the spec's
types firing; uses `incomingFlux = C.shieldFluxRate x (on ? 1 : mult)`, `timeBudget = freeFlux / (systemFluxPerSec + incomingFlux...)`
and fires when `target.fluxLevel > own fluxLevel` and the budget exceeds `in+active+out`.

### 5.4 Sim must capture / CAT difference
Per ship and system: weapon list with type, size, STRIKE hint, beam flag, `isFiring`, cooldown/cooldownRemaining, range;
the target (visibility), closing speed, flux level, charges, regen, cooldown timer. **CAT difference:** `sim/Systems.kt`
treats weapon-boost systems as auto-used whenever ready; vanilla also requires the range/closing/firing test and
flux <= 0.9, and waits `cooldown` (10 s for ammofeed) after OUT.

---

## 6. LIDAR_ARRAY (`lidararray`) - class `system.X` (`X.java:21-188`) [V]

### 6.1 Effect and timing
CSV: IN 3.25, ACTIVE 5, OUT 1, cooldown 10, no charges, 1 flux/s. `LidarArrayStats` (`api/impl/combat/LidarArrayStats.java`, `runScriptWhileIdle`):
- **Always (passive)**: ballistic and energy weapon range +35% (`PASSIVE_RANGE_BONUS`, `unmodify`, `:255-258`).
- **IN, ACTIVE, OUT** (`modify`, `:240-253`): ballistic/energy range +100% (replaces the passive 35), RoF `mult *= 1 + 2*level` (x3 at full), recoil -75% (max/per-shot/decay),
  ballistic/energy projectile speed +50%; beam range bonus flat `max(500, longest hardpoint ballistic/energy range) + 100` (`:196-205`).
- **During IN (3.25 s)**: every non-missile weapon except the decorative lidar dishes is forced idle and cannot fire
  (`forceIdle`, `setForceNoFireOneFrame`, `LidarArrayStats.java:177-184`). **During ACTIVE and OUT**: only *hardpoint, non-beam,
  ballistic/energy* weapons (and missiles, which are skipped) may fire; every other weapon type/mount is held (`:185-190`).
- The AI (below) overrides the ship's target with the one chosen at activation while the system is active (`X.java:37-41`).
Total weapon downtime for non-hardpoint-kinetic weapons: 3.25 + 5 + 1 = 9.25 s; hardpoint ballistic/energy is down for 3.25 s
then x3 RoF at +100% range for the ACTIVE+OUT 6 s.

### 6.2 Activation (interval 0.25-0.5 s, `X.java:26, 47-110`)
```
every frame while active: BasicShipAI.targetOverride = target chosen at activation; inactive: chosen = null
on interval:
  Ö00000(target):   // sets BACK_OFF_MIN_RANGE even when not using the system
     if target != null:
        minR = min over non-decorative hardpoint ballistic/energy weapons of (range*(1 + 0.65 when system idle)) * 0.8   (3000 if none), has = any
        personality = N.public(ship); reckless = (personality == "reckless")
        if has and !intercept-order and !reckless:
            minR += 0.75*(r_ship + r_target);  flag BACK_OFF_MIN_RANGE (1.0 s, value minR - 50)
  if system.isActive(): flag DO_NOT_VENT; return
  if cooldownRemaining > 0 or outOfAmmo: return
  AI is BasicShipAI(N.o): if missileDir != null and eval.bigShotInArc(): return ; other AI: if missileDir != null: return
  if overloaded/venting: return
  target = null if fog-unseen ; if target == null: return
  fl = fluxLevel; if fl > 0.9 or fl + fluxPerUse/maxFlux > 0.95: return
  bearing = angle(ship->target); edge = dist - 0.5*r_ship - targetingRadius(target from ship)         // N.o00000(loc, target, false)
  apply a temporary +65% range (RANGE_BONUS - PASSIVE) to ballistic+energy stats, then for each non-decorative hardpoint, non-beam
      ballistic/energy weapon w:  n++ ;  if |w.currAngle - bearing| <= 2.5 and edge < w.range: a++ ; if edge < 0.85*w.range: b++
  remove the temporary bonus
  closing = closing(ship, target) > 5
  if (a/n > 0.5 and closing) or (b/n > 0.5): USE ; chosen = target
```
(`Utils.o00000(angle, 5, bearing)` = a 5-degree-wide arc, so +/-2.5 degrees.) A ship with no hardpoint kinetic weapons
(n = 0) gets NaN and never fires it.

### 6.3 Flags / direction
DO_NOT_VENT while active; `BACK_OFF_MIN_RANGE` (the standoff distance for the maneuvers: movement.md/decisions.md consume it,
decisions.md:376 for its other setter) is kept at ~0.8 x boosted hardpoint range + radii x0.75 - 50, i.e. the ship wants to
hover just inside lidar range of its target. No movement command beyond that.
**Sim must capture:** per weapon: mount hardpoint flag, type, beam flag, current aim angle, range (with passive +35% and +100%
active), the target's bearing and edge distance, closing speed, flux level, missileDir/big-shot-in-arc, the 3.25 s no-fire
window, x3 RoF window, the BACK_OFF_MIN_RANGE behaviour, charges (none), cooldown 10 s.

---

## 7. FAST_RELOAD (`fastmissileracks`) - class `system.return` (`return.java:14-128`) [V]

### 7.1 Effect and timing
CSV: IN 1, ACTIVE 0, OUT 0, cooldown 0, 3 charges, regen 0.1/s (10 s per charge), `f/u (base cap)` 0.25 (**25% of base
flux capacity per use**, soft flux), `weaponTypes [MISSILE]`, `minFractionToReload 0.5`. Effect (`systems.class.useSystem`,
`obf/combat/systems/class.java:14-26`): at use, for every weapon of the spec's types with `cooldownRemaining > in (1 s)` and not
in burst: `setRemainingCooldownTo(in)` (the remaining weapon cooldown becomes 1 s). It does **not** reload ammo; it shortens
missile weapon cooldowns. Because ACTIVE and OUT are 0 and cooldown 0, the AI sees it as "active" only for the 1 s IN.

### 7.2 Activation (interval 0.5-1.0 s, `return.java:19-118`)
This is a rewrite of the sample `data/shipsystems/scripts/ai/FastMissileRacksAI.java` (which the data file does NOT use, `fastmissileracks.system:6-8`); the real one differs:
```
fpu = system.fluxPerUse / ship.fluxCapacity                       // 0.25 at base
sinceLast (unused as a gate)
on interval:
  if cooldownRemaining > 0 or outOfAmmo or isActive(): return
  if target == null: return
  for each weapon module w:
     c = w.ordnancePointCost; if PD hint: c *= 0.1; if STRIKE hint: c *= 2; if type MISSILE: c *= 1.5
     totalC += c
     if w.type in spec.weaponTypes and w.cooldown >= 2 + 5*fpu:         // >= 3.25 s for the base 0.25
         sumCooldown += w.cooldown
         if !(w.isFiring and w.isInBurst): sumRemaining += w.cooldownRemaining
         relC += c
  if sumCooldown <= 0 or sumRemaining <= 0 or totalC <= 0: return
  sig = relC / totalC                                              // reload significance
  if target is overloaded (>5 s left) or venting (>5 s left): sig *= 2
  fl = fluxLevel
  if fpu > 1 - fl: return
  if fl + fpu > sig or (fl + fpu > 0.9 and fpu > 0.025): return
  fraction = sumRemaining / sumCooldown
  if fraction >= minFractionToReload (0.5): USE
```
Weights are ordnance-point costs, not size weights (the sample used size weights). There is no "10 s since last use"
gate (the sample's `sinceLast < 10` check is gone; the counter at `:81`, `:116` is unused).
**Sim must capture:** per missile weapon: OP cost, PD/STRIKE hints, cooldown, cooldownRemaining, burst state; target
(vulnerability), flux level and capacity, charges (3, 10 s regen), the cooldown reset to 1 s. Flags: none.

---

## 8. BURN_DRIVE (`microburn`, `microburn_omega`, `nova_burst`, `orion_device`) - class `system.a` (`_c78.java:31-560`) [I: class identity]

### 8.1 Effect and timing
microburn CSV: IN 0.5, ACTIVE 0.5, OUT 0.5, cooldown 0, 2 charges (script also forces 2 for frigate..cruiser,
`MicroBurnStats.getUsesOverride`, `data/shipsystems/scripts/MicroBurnStats.java:136-146`), regen 0.1/s, `noStrafing`, `noAccel`, `alwaysAccelerate`, `clampMaxSpeedAfter`, 1 flux/s;
turning is allowed. `microburn.system` hints: `burstMovementPotential 400`, `activeSpeedIncrease 0`. `MicroBurnStats.apply`:
```
IN/ACTIVE: maxSpeed += 600*level (flat); acceleration += 1200*level (flat)
OUT:       maxSpeed unmodified at once; plus a listener "PBBoostPostSystemUse" for 3 s:
           accel/decel +200%, turnAccel +200%, maxTurnRate +100% (while dur >= 1; linear fade in the last second)
```
With `alwaysAccelerate`, the ship accelerates forward along its **facing** for the whole IN+ACTIVE (1 s); the burst moves it
~400 units (the AI's `burstMovementPotential` estimate). nova_burst hint: burst 850.

### 8.2 Setup (interval 0.25-0.5 s plus an extra evaluation when not turning)
Constructor (`_c78.java:46-69`): `burst = burstMovementPotential > 0 and activeSpeedIncrease <= 0 and active <= 1.0`
(true for microburn/nova_burst). `dist0 = burst ? burstMovementPotential : maxSpeed(ACTIVE-applied)`.
```
per frame: settled = |angularVelocity| < max(5, 0.5*turnAcceleration) ? settled + dt : 0
evalNow = interval.elapsed
if sinceExtra > 1.0: if settled > 0: evalNow = true; sinceExtra = 0   else sinceExtra += dt          // extra evaluation ~1x/s when not spinning
skip: system.isActive() or cooldownRemaining > 0 or outOfAmmo or engineDisabled; fighter non-leader copies leader's system on
if !evalNow: return
if BACK_OFF flag: if target == null: return; if angleDiff(angle ship->target, facing) < 100: return        // may only burn facing away
moveDestFar = MOVEMENT_DEST flag point > 500 away and not within 90-wide arc of facing
              or (retreating and not in RetreatManeuver and facing not within the 90-wide arc toward the retreat edge)
speed  = dist0 (burst) | maxSpeed(ACTIVE) (+ zero-flux boost when active)        // ACTIVE-applied: script at level 1
range  = burst ? speed : in*speed*0.5 + active*speed + r_ship ;  dur = burst ? 1 : max(in + active, 3)
end    = ship.loc + unit(facing)*(range + dur*50)
```
Path checks (all along the facing cone; `N` helpers of §0.5):
```
ffDanger   = allyDanger(ship->end) > 0.1
sz         = smaller(ord) ; if !armorFine: sz = smaller(sz) ; if lowHull: sz = smaller(sz)       // armorFine = (armor ahead 90deg / armorRating - 0.5)*2 > 0.5, i.e. armor >= 75% of rating; weaker ships count smaller enemies as blockers
enemyAhead = count(enemy ships with ord >= sz and not hulk/pod/ignored, within range+radii, within a 30-wide cone toward `end`)
           + max(count(enemy bombers/strike-fighters facing me within range+2000 in a 120-wide cone toward end), 0)
enemyAhead2= same count with `target` excluded
hulkAhead  = count(hulks in 30-wide cone ahead, range)                 ; hulkAhead2 = same to range+1000 only when threatTotal <= 0
asteroid   = (not fighter) and (lowHull or !armorFine) and asteroidMass(30-wide cone, range) >= mass*hullLevel
missile    = count(hostile missiles with damage >= 200 (x0.33 FRAG) within 60-wide cone ahead, range, and not receding) > 0
pathOK  = !ffDanger and (enemyAhead <= 0 or config.burnDriveIgnoreEnemies) and hulkAhead <= 0 and !asteroid and !missile
alliedStr = strength allies (7-arg) in 210-wide arc ahead of end within 1250 ; enemyStr = strength(enemy, end, 360, 1750, excluding target)
own = weight(ship); tg = weight(target)
ahead   = alliedStr + own >= 2*enemyStr + tg   (or recklessMode)           // "we outweigh what is at the end point"
ahead2  = alliedStr >= 2*enemyStr              (or recklessMode)
```
`recklessMode` as in decisions.md header (`N.ÔO0000`).

### 8.3 Activation rules (in this order; the first match USEs and returns)
```
settledFull = settled > 3 and |vel| >= 0.95*maxSpeed ; settledAny = settled > 0
aligned = (heading == MAX and !retreating) or angleDiff(heading, facing) < tol      // tol = 5, or 30 when `turnOk` (V helper: weapons not within 5/11 degrees of aiming at target) [I]
orderLoc present and not facing it (|facing - angle to orderLoc| > 5): if RUN_QUICKLY and pathOK and ahead: USE ; return            // :307-314
if an AVOID task is within 4000 and within 10 degrees of facing: return                                                          // :316-326
(0) orderFar = dist(orderLoc) > range + 750 ; facingOrder = orderLoc within 10 deg of facing and order type != case12
    if orderFar and facingOrder and !moveDestFar and !engaged and settledFull and pathOK and ahead: USE          // go to the objective, :328-331
(1) target == null and threatTotal <= 0 and aligned and (orderLoc == null or (facingOrder and orderFar)) and hulkAhead2 <= 0
    and pathOK and ahead and settledFull and !engaged: USE                                                       // coast out, :358-360
(2) RUN_QUICKLY and pathOK and ahead: USE        (dead for normal ships)                                          // :362-365
(3) retreating and settledFull and pathOK and ahead and aligned: USE                                              // :367-370
if target == null or hulk or (order type case6 and !highThreat): return
if the current maneuver is Escort/Retreat/the two move maneuvers and heading != MAX and angleDiff(facing, heading) > 20: return   // :376-388
nonCombatSelf = ship.isNonCombat(true); tgtNC = target variant non-combat
if nonCombatSelf or (!tgtNC and fluxLevel > 0.75): return ; if lowHull and !armorFine: return ; if !settledAny: return  // :390-402
// attack dashes, all under target != null, !hulk, !moveDestFar, !retreating:
selfLowFlux = flux <= 0.35 ; tgtHighFlux = tgtFlux >= 0.75 ; selfLower = (flux < 0.65 and flux < tgtFlux - 0.2) or flux <= 0
tgtBigger = ord(tgt) > ord(me) and !tgtNC ; tgtSmaller = ord(tgt) < ord(me) or tgtNC ; sameSize = equal and !tgtNC
d = dist ; rr = 0.75*(r_me + r_t)
facingTgt = target within (30 + tol) wide arc of facing  (tol 5/30 as above)
band      = d in (0.25*range, 0.7*range]
lead      = lateral miss distance m = dist(nearest point of segment loc->end to the aim point, aim point) with 1.3*rr < m < 0.75*gunRange + rr,
            and the aim point within a 160-wide arc of facing         // aim point = lead point at dash speed in `a`, the target's location in `A`
behind    = dot(unit(me - tgt), unit(tgt.facing)) < -0.35        // I am behind it
tgtDanger = N.oO0000(tgt, me) (target holds STRIKE/DANGEROUS weapon weight >= {frig 1, dest 2, cruiser 6, capital 7}) or tgt is non-combat capital;
            cleared for me capital+healthy vs frigate/fighter, capital+armorFine vs destroyer, cruiser+armorFine vs frigate, cruiser vs fighter;
            cleared if tgt overloaded/venting for longer than `dur`; forced true (behind=false) if tgt is a station
far      = d - rr > gunRange*1.2 ; faster = tgt.maxSpeed > my maxSpeed + 5 ; opening = closing(me,tgt) < -10 (`A`: < 0) ; carrierOrLong = D.reach(tgt) > gunRange*1.1 or tgt is carrier
far1 = d > range + rr ; far2 = d > 0.5*range + rr ; far3 = d > range + rr + 0.5*gunRange (+1500 if station)
pathOK2  = !ffDanger and (enemyAhead2 <= 0 or ignoreEnemies) and hulkAhead <= 0 and !(tgt within 20 deg and edge distance < range) and !asteroid and !missile
want = !lowHull and selfLower and (tgtSmaller or (armorRating > 1.2*tgt.armorRating and sameSize) or behind)
R1: (tgtBigger or rand > 0.95) and band and lead and pathOK and ahead2: USE        // a smaller ship's close-in flyby strike
R2: if tgtDanger and !behind and !far3: return
R3: (want or (far3 and selfLowFlux)) and far1 and facingTgt and pathOK and ahead: flag DO_NOT_BACK_OFF 5 s; USE
R4: want and ((sameSize and selfLowFlux and tgtHighFlux) or tgtStrictlySmaller) and (far1 or (far2 and tgtSmaller and armorFine and !lowHull)) and facingTgt and pathOK2 and ahead: USE
R5: sameSize and selfLowFlux and tgtHighFlux and band and lead and pathOK2 and ahead: USE
R6: want and far and carrierOrLong and (faster or opening) and !tgtBigger and facingTgt and far2 and (pathOK or tgtStrictlySmaller) and pathOK2 and ahead2: USE
// dodge: a dangerous inbound volume within 1000 units (eval scan(range 1000), non-strict: total > 0.5*armorRating or > 0.25*hp) while the shield cannot take it
if that scan is dangerous and missileDir != null
   and (hasNoDefenses or shield == null or shield.isOff or fluxLevel > 0.95 or missileDir not within the shield's active arc)
   and pathOK and ahead: USE
```
(`ahead` = `var40`, `ahead2` = `var41`, `_c78.java:303-306`.)
Direction: the ship accelerates along its current **facing**, so the AI only triggers when facing already points where it
wants to go (`aligned`, `facingTgt`, `facingOrder`, `lead`); there is no steering during the burst (microburn allows turning;
the maneuvers still run).

### 8.4 Deactivation, flags
Not a toggle; no deactivation logic. Flags: `DO_NOT_BACK_OFF` 5 s on R3 only. 
**Sim must capture:** facing/heading/orderLoc, angular velocity history (`settled`), the ally/enemy/hulk/asteroid/missile
positions for the cone counts, ahead/behind strength, target size/flux/armor/weapons, gunRange, `recklessMode`,
charges (2, 10 s regen), the 400 u/1 s burst plus 3 s of +200% maneuverability afterwards, clamp to max speed after.
**CAT difference:** a generic "wanted for a long approach or a flee" rule (`VanillaSim.mobility`) covers R3/R6/(0)/(1) at best;
vanilla also uses it as a tactical close-in dash (R1/R4/R5), to dodge a big shot (last rule), and forbids it when the path
cone has enemies/hulks/asteroids/friendly ships/missiles ahead, when the target is dangerous at close range, when flux > 0.75
vs a combat target, or when its own hull is low with weak armor.

---

## 9. BURN_DRIVE_TOGGLE (`burndrive`, `combat_burn`) - class `system.A` (`A.java:36-985`) [I: class identity]

### 9.1 Effect and timing
burndrive CSV: toggle, IN 2, ACTIVE 5 (cap), OUT 1, cooldown 10, 1 flux/s, `noTurning`, `noStrafing`, `noAccel`, `noShield`,
`alwaysAccelerate`, `clampMaxSpeedAfter`, no charges. `BurnDriveStats.apply`
(`data/shipsystems/scripts/BurnDriveStats.java:8-17`): IN/ACTIVE `maxSpeed += 200*level`, `acceleration += 200*level` (flat); OUT: maxSpeed unmodified at once
[I: accel stays until unapply]. So: the ship cannot turn, strafe or use its shield for the whole use and accelerates along its
facing; ~3 s to reach full level (2 s IN ramp), then 5 s at +200. `combat_burn`: IN 1, no active, cooldown 0, `noTurning`
not set. hints: `activeSpeedIncrease 100`, `averageSpeedIncrease 100`.

### 9.2 Activation (inactive branch, `A.java:84-612`)
Same skeleton as §8 with these differences:
- Extra evaluation trigger identical (`A.java:98-105`). BACK_OFF rule identical.
- Veto: `if target != null and targetAboutToExplode(target): return` (`A.java:132-135`, `:908-929`): target hull < 0.33 and within
  `r_me + explosionRadius(target) + (200, or 400 if the shield is unavailable or flux > 0.95)*(1 - hullLevel/0.33) (+100*(ord-2) if cooldown <= 1)`
  and within 60 degrees of facing.
- Distances: `speed = ACTIVE-applied maxSpeed (+ zero-flux boost)`, `range = in*speed*0.5 + active*speed + r_ship` (travel with the ramp),
  **look-ahead `L = 3*speed`**, `end = loc + facing*L`. FF danger with duration 2.5 (`N.o00000(..., speed, 2.5, L)`).
- `sz` (size filter for enemies in the cone) as in §8, plus: when the system cannot flame the ship out (`flameoutOnImpactChance == 0`; it is
  0.5 for burndrive, so this clause is off for it) and armor is fine and !lowHull, `sz = bigger(ord)` and for a capital the enemy/hulk
  cone checks are skipped entirely (`A.java:249-266`). With no target and no order, `sz = smaller(smaller(ord))`.
- Asteroid check as §8 (`lowHull or !armorFine`).
- Cones: enemies 30-wide to `L` (+ bomber count 120-wide to `L + r + 500`), hulks 30-wide to `L`, asteroid mass 30-wide to `L + r`,
  **missiles in a 210-wide arc** to `L + r` (`N.Ô00000(ship, facing, 210, L + r)`), `settled` rule changed: `turningAllowed` ->
  `settledFull = |vel| >= 0.75*maxSpeed; settledAny = true`.
- `allyAhead` (`A.super()`, `:755-795`): any friendly non-drone/non-fighter ship of >= my size within 1000 (edge), roughly ahead of me and
  facing me (angle sum test), whose approach along my facing within the next 3 steps lies inside its 60/45/30-degree cone: vetoes.
- `surrounded` (`A.super(end, target)`, `:803-906`): enemies of size >= mine-2 (or destroyers, or station children) within 2200 of `end`
  (fighters skipped near a frigate/destroyer: 750/1250) collect a size-weighted centroid `c`; if any enemy other than the target lies > 60
  degrees off the line centroid->me... returns true, unless `chasingFar` (the current Strafe/Pursue maneuver's target is further
  than `MANEUVER_RANGE_FROM_TARGET + 100 (or r+100 when closing > 10)`, `:939-984`). `notSurrounded = !surrounded or recklessMode`;
  stored as `wasSurrounded = !notSurrounded` for the toggle-off check. Moving away from `c` (`end` not closer to `c` by more than
  0.1*L) forces `notSurrounded = true` (`:345-349`). `aggressive` personality (non-reckless) makes `behind` true when `dot < 0.3`.
- `ahead`, `ahead2` of §8 are replaced by `notSurrounded`; `flux > 0.75` guard is skipped when moving away from `c`.
- Rules (0), (1), (2), (3), R1-R6 have the same shape (`A.java:351-605`) with: `pathOK` (`var35`) and `notSurrounded` (`var39`) in every rule instead of
  `pathOK2`/`ahead`/`ahead2`; `far1`/`far2` measured against `L = 3*speed` (not `range`), `far3 = d > range + rr + 0.5*gunRange`; `opening = closing < 0`; `want`
  cleared when the target is not far (`d - rr <= 1.2*gunRange`) and its reach is < 0.9*gunRange (and not a carrier); `tgtDanger` cleared when I am >= its size and its
  facing is > 30 degrees off me (or >= size - 1 and > 120 degrees off), and when reckless with size - 1 >= target size; the same final dodge rule.
- `DO_NOT_BACK_OFF` 5 s on R3 (`:570`).

### 9.3 Deactivation (active branch, `A.java:636-753`)
Evaluated on its own interval: `IntervalTracker(0.25,0.5)` advanced at **2x dt** (so 0.125-0.25 s), only after the system has been
active for **> 3 s** (`activeTime`, reset when not active):
```
USE (toggle off, only if state not OUT/IDLE/COOLDOWN) when any of:
  target != null and !turningAllowed and angleDiff(angleToTargetNow, angleToTargetAtActivation) > 45        // the target moved off the line
  target != null and !RUN_QUICKLY and !BACK_OFF and !retreating and turningAllowed and closing(me,target) < 0.2*|vel| and |vel| >= 0.9*maxSpeed
  target == null and activeTime > 10
  surround test: it was NOT surrounded at activation and `surrounded(point ahead, target)` is now true, unless the end point is not closer to
      the enemy centroid than now (+0.1*L2) or is 0.6*L2 farther away, or recklessMode                         // :685-693
  path (look-ahead L2): FF danger (1.5 s) / enemies in a 30-wide cone to 0.5*L2 / hulks to 0.75*L2 / asteroid mass to 0.5*L2 + r / missiles in
      a 210-wide arc to L2 + r: blocked; or allyAhead(); or the target-about-to-explode veto                    // :695-751
```
with `L2 = 2*speed`, `end2 = loc + facing*L2`, and, for the surround test point, `A.void()` (allied `weight` within 1000 in a 150-wide arc ahead >= half of mine [I]) decides whether the test
point is `-100` behind the ship instead of `r + 300` ahead (`A.java:677-685, 797-801`). The 5 s ACTIVE cap ends it anyway. `combat_burn` (no `noTurning`) uses the closing-speed rule.
**Direction:** along the facing at activation; cannot turn (`noTurning`).
**Sim must capture:** as §8 plus: target bearing at activation, active time, the 5 s cap, hard `noTurning/noStrafing/noAccel/noShield`
for IN+ACTIVE+OUT, speed ramp (+200 at level), cooldown 10 s after OUT.

---

## 10. PHASE_DISPLACER (`displacer`, `displacer_degraded`, `displacer_threat`, `energy_conversion`, `skimmer_drone`) - class `system.Y` (`Y.java:25-272`) [I: class identity]

### 10.1 Effect and timing
displacer CSV: IN 0.25, ACTIVE 0, OUT 0.25, cooldown 0, **3 charges**, regen 0.1/s, `noDissipation`, flux is **hard** (use cost blank
for the base displacer), range **300**, randomRange 0 (`data/shipsystems/displacer.system:36-40`). `systems.int` (`obf/combat/systems/int.java:98-260`):
`useSystem` turns the shield off, `dest = loc + unit(velocity heading if |vel| > 5 else facing) * range` (`getDisplacerDestination`, `:86-96`),
nudged to a free spot; at the end of IN (`systemActivated`) the ship's location is set to `dest` (velocity unchanged for
DISPLACER, x0.5 for TELEPORTER); the ship is phased/untargetable through the jump (system flags, `type DISPLACER`); afterwards it
turns toward the target (`:112-140`). So: a 300 u hop along the velocity direction after a 0.25 s delay, 3 charges, 10 s per charge, shield forced off.

### 10.2 Activation (per frame flag + interval 0.25-0.5 s, `Y.java:44-248`)
```
if system.isActive() or cooldownRemaining > 0 or outOfAmmo: return
if fluxLevel < 0.99 and highThreat: flag DO_NOT_VENT        // every frame, :52-54
on interval:
  hullDrop  = (prevHull - hull)/intervalDuration > 0.01        // losing > 1% hull per second
  orderLoc  = order target loc ; drones: DroneAI.desiredLocation if none ; dOrder
  moving    = heading != MAX: aligned20 = angleDiff(heading, velocityDir or facing) < 20 ; aligned60 = < 60
  engaged   = BasicShipAI/FighterAI/DroneAI.isEngaged()
  canJump   = range > randomRange + 200 (drone: > randomRange)
  far       = !engaged and dOrder > range + 500 (drone: range) and (threatTotal <= 0 or allPassiveA)
  far      |= ammo == maxUses and aligned20 and (threatTotal <= 0 or allPassiveA) and target == null and !engaged     // coast out with a full set of charges
  if !destinationOK(dest = displacerDestination, target): return                                    // :Ó00000, :248-272
  if far and (orderLoc == null or dOrder > range+500) and canJump and aligned20: USE
  if retreating and heading != MAX and canJump and aligned20: shipTarget = target; USE
  // defensive
  eval = C(ship); inc = eval.scan(1000 horizon, radius + 200 range)  ; shCov = shield on and missileDir within [shield.facing, activeArc]  (true if no shield/dir)
  if highThreat(D.String())  or (collisionDir != null and current blocker is not an asteroid)
     or ((threatTotal > 0 or collisionDir != null or missileDir != null) and hullDrop)
     or (inc and !shCov)  or (someThreat(D.Ó00000()) and fluxLevel > 0.8): USE
  // offensive: needs target
  if target == null or hulk or ship non-combat or retreating: return
  tgtVuln = target overloaded/venting with > 5 s left ; selfDown = overloaded/venting (any time left) ; if selfDown or fluxLevel > 0.5: return
  d = dist ; rr = 0.75*(r_me + r_tgt) ; far1 = d > gunRange + rr ; far2 = d > 0.5*gunRange + rr ; far3 = d > gunRange + rr + 300
  tgtOpening = N.o00000(me, tgt.loc, tgt.vel) < 0        // distance to the target would grow over the next second
  tgtBig = ord(me) < ord(tgt) and !tgtNC and !tgtVuln ; meBigger = ord(me) > ord(tgt)
  v = movement direction (velocity if |v| > 5 else facing) ; toward = angleDiff(angle(me->tgt), v) < 60 ; away = angleDiff(angle(me->tgt), v) > 130
  if away and tgtBig and fluxLevel - 0.3 > tgt.fluxLevel and fluxLevel > 0.8: USE                        // flee from a bigger ship
  if engineDisabled: return
  if aligned20 and toward and (far3 or (far1 and tgtOpening and !tgtBig)) and (tgtNC or tgtVuln or PURSUING flag): shipTarget = target; USE   // chase hop
  if aligned60 and toward and (meBigger or tgtNC) and far2: shipTarget = target; USE
(`Y.java:178-247`; `aligned20/60` compare the maneuver heading with the movement direction, `Y.java:77-88`.) `destinationOK` rejects spots off the map, within `r + 50` of any non-fighter ship or
`r + 500` of a friendly ship the ship points at, or where a hostile/own-FF missile would pass within `r + max(300, randomRange+100)`.
Direction: the velocity direction (or facing when slow); the jump is 300 u, so it is used as an escape from a big hit
(`inc and !shCov`), from collisions/threat when hull is dropping, a retreat or travel hop (>800 from orders with full charges)
and a chase hop toward a vulnerable/non-combat/pursued target.
**Sim must capture:** charges (3, 10 s regen), hard flux per use (0 for displacer, 0.05*cap for skimmer drone), the 0.25 s delay,
velocity direction, hull-loss rate, missileDir/shield coverage, `highThreat`/`someThreat`, collision direction, target flux/size,
destination validity (map border, ships, missiles), the shield forced off.

---

## 11. FLARE, CANISTER_FLAK, DRONE_STRIKE (brief; less verified)

- **FLARE** (`flarelauncher`: 5 uses, cooldown 5; `flarelauncher_active`: cooldown 5, `f/u (base cap)` 0.1) - class `system.class` (`class.java:17-130`) [I].
  Interval 0.15-0.3 [`:17-18`, constructor interval not shown, treat as ~0.25 s]. Skip if active/cooldown/out of ammo. Requires `missileDir != null`
  unless the ship is a bomber wing. If the ship has ammo-limited flares and no incoming damage (`eval.scan(1000)` empty) and ammo <= 3: skip. If the ship's shield is on and
  facing the incoming `missileDir` and flux < 0.9 and has flares for free: skip unless the biggest threat (`D.primary`) is outside the arc. Else look for a hostile
  non-flare, non-fizzling missile (renders target indicator) within `weaponRange + r (+500 if "active")` in a cone of 90 (180 if guided; 360 if active) around any flare
  slot's mid-arc: if found, USE. Effect: launches decoy flares that seduce guided missiles (weapon data `flarelauncher1.wpn`; not decoded).
- **CANISTER_FLAK** (`canister_flak`: 2 charges, regen 0.05/s, cooldown 3) - class `system.H` (`H.java:16-108`) [I]. Interval 0.25-0.5. Counts enemy fighters (targetable, not hulk): inside
  `0.75*r + weaponRange` count A; otherwise, fighters that out-speed their closing speed by 50% and arrive within `0.5 * maxFlightTime` count A, else B.
  USE if `A > B or A > 3`, or if `eval(1000)` sees a big inbound and `missileDir != null`.
- **DRONE_STRIKE** (`drone_strike`: flux/use 600, IN 0, ACTIVE 0.05, OUT 0.2) - class `system.dosuper` (`dosuper.java:21-338`) [V partial]. Interval 0.125-0.25;
  needs >= 1 drone; `fluxLevel + fpu >= 0.95` blocks; picks the enemy wing or ship with the best score in `maxRange(+200)`; wings: count of members within 300 (x2 bombers, +3 inside 500);
  ships: not decoded beyond the preamble. Not needed for the current battle data.

---

## 12. Where this differs from the simulator's current model (from the task brief; the Kotlin files were not re-read)

1. `VanillaSim.mobility()` "fire when wanted for a long approach or a flee": MANEUVERING_JETS is **not** about approach/flee; it is
   a manoeuvre-demand rule (turn > 90 degrees or > 2 s, velocity change > 90 degrees or > 2 s, or hard-flux back-off, §1.2).
   BURN_DRIVE/BURN_DRIVE_TOGGLE need the whole §8/§9 path/strength/target conditions; PHASE_DISPLACER is a threat/escape/hop rule (§10).
2. `Systems.kt` weapon-boost "auto-used whenever ready": vanilla requires target-in-range + closing, or half of the weapon weight firing,
   flux <= 0.9, no last charge (§5, §6 for lidar's geometry test, §7 for the cooldown-saved test).
3. `DamageModel.DefenseSystem` "only captured when already on": damper (§3) and fortress shield (§2) have predictive/economic activation;
   fortress shield needs the regular shield on and an incoming-flux economy test.
4. SystemThreat/EMP: vanilla fires EMP as soon as any enemy engine/module/missile is within 500 and flux <= 0.9 (§4).
5. Flags: DO_NOT_VENT during most system uses, KEEP_SHIELDS_ON for the fortress shield, DO_NOT_BACK_OFF (burn drive dashes),
   BACK_OFF_MIN_RANGE (lidar) change other AI layers and must be fed back into them.

---

## 13. Summary table

| aiType (systems) | Activation rule summary | Deactivate | Flags | What the step-wise sim must capture per ship |
|---|---|---|---|---|
| MANEUVERING_JETS (maneuveringjets, plasmajets) | every 0.25-0.5 s: needs turn > 90 deg or > 2 s to `desFacing`; velocity change > 90 deg or > 2 s to `heading`*`desSpeed`; or backing off (BACKING_OFF mean > 0.8 / 5 s) with hard flux not falling; idle travel only if flux == 0 | none (timed 1+5+1, cd 5) | none | facing, angular velocity, turn/accel stats, maneuver heading/speed/facing, BACKING_OFF history, hard-flux slope, distance slope, order distance, engaged |
| FORTRESS_SHIELD | shield must be up; on when 0.025*cap/s + 0.1*incoming < incoming shield flux; off when 1.5*saved < cost, or when all flux is hard; hold 1 s after on | toggle command | KEEP_SHIELDS_ON | shield state, incoming shield flux rate (500-2500 scan), hard/soft flux, base cap, hard flux generation, 1.5 s ramps, noFiring |
| DAMPER_FIELD | ~every frame; big shot ETA < 1 s with missileDir and not covered/eval-drop; or armor/hull damage outside shield arc > armor + 0.1hp; or eval-drop; or low-hp target about to explode; omega: eval-drop and disabled parts | timed 0.25+3+0.25 | DO_NOT_VENT while on | inbound damage by arc and ETA, armor in threat arc, eval-drop, charges 2/20 s, x0.33/x0.5 hull+armor+emp for 3.5 s, no shield/vent/fire |
| EMP | every 0.25-0.5 s: flux <= 0.9 and any enemy engine/module (500 + radii) or non-flare missile within 500 | timed 0.5+4+0.5, cd 3 | DO_NOT_VENT | enemy engine/module positions, shield state, missiles, 20% cap per use, ~20 arcs of 100 + 500 EMP, noFiring |
| WEAPON_BOOST (ammofeed, HEF) | target visible, flux <= 0.9, not on last charge; (longest type-range >= dist - rr and closing > 5) or (half range) or (firing weight >= 50%) | timed | DO_NOT_VENT | weapons (type, size, STRIKE, beam, firing, cooldown, range), target dist/closing, charges, cooldown 10 s |
| LIDAR_ARRAY | target visible, flux <= 0.9, no big shot in arc; > 50% of hardpoint ballistic/energy weapons aimed within 2.5 deg and in boosted range (and closing > 5), or > 50% within 85% range | timed 3.25+5+1, cd 10 | BACK_OFF_MIN_RANGE, DO_NOT_VENT | hardpoint weapon aim/range, target bearing/edge dist, closing, 3.25 s no-fire, x3 RoF/+100% range, standoff range |
| FAST_RELOAD (fastmissileracks) | target present; missile weapons (cd >= 3.25 s) saved-cooldown fraction >= 0.5; flux fit; weighted by OP | timed (1 s IN) | none | missile weapons OP/cd/remaining/burst, flux, 25% cap per use, 3 charges/10 s |
| BURN_DRIVE (microburn) | every 0.25-0.5 s + when not spinning: path cone clear, strength advantage, facing aligned, plus travel/attack/dodge rules R1-R6 | timed 0.5+0.5+0.5 | DO_NOT_BACK_OFF (R3) | facing/heading, cones (enemies, hulks, asteroids, missiles, allies), strengths, target size/flux/armor/weapons, gunRange, charges 2/10 s, 400 u burst + 3 s boost |
| BURN_DRIVE_TOGGLE (burndrive) | same skeleton, look-ahead 3 s, surround test, ally-ahead veto | after > 3 s: target off-line > 45 deg, closing < 0.2 v, path blocked, surrounded; cap 5 s | DO_NOT_BACK_OFF | as above plus target bearing at activation, active time, noTurning/noStrafing/noAccel/noShield for 8 s |
| PHASE_DISPLACER | hop 300 u along velocity: far travel, retreat, escape from big shot/collision/hull loss/threat, chase vulnerable target | timed 0.25+0.25 | DO_NOT_VENT when ready and flux < 0.99 and highThreat | velocity direction, hull-loss rate, missile/shield cover, threat flags, destination validity, charges 3/10 s |
| FLARE / CANISTER_FLAK / DRONE_STRIKE | see §11 | timed | none known | missiles by cone / fighters by distance / drone count |

---

## 14. Could not determine / unverified

- **aiType -> class identification is by behaviour, not by enum name** (the enum constants are obfuscated): MANEUVERING_JETS, FORTRESS_SHIELD,
  DAMPER_FIELD, EMP, LIDAR_ARRAY, FAST_RELOAD, DRONE_STRIKE are solid; WEAPON_BOOST = `R` (vs `forsuper`, `K`, `S`) and
  BURN_DRIVE = `a` / BURN_DRIVE_TOGGLE = `A` / PHASE_DISPLACER = `Y` (vs teleporter `C`, `oo0O`) / FLARE = `class` / CANISTER_FLAK = `H` are [I].
  Verify in game by logging system state transitions for one ship of each type.
- Semantics of the obfuscated `C`/`N`/`D` helper members used by name above: damper's `eval` accessors, `N.o00000(...)` count
  overloads (their exact ship filters are given where read), `V.Õ00000()` (aim-offset helper), `Utils.o00000(vec,vec)` as "angle between".
- The order-type `switch` maps in the burn drive AIs: `case 6` / `case 12` taken as CAPTURE / AVOID by ordinal order [I]; `engaged` is
  the order module's "free pick" flag [I].
- The maneuvers' `heading`/`desSpeed`/`desFacing` values (jets, burn drives, K) depend on the maneuver chosen (movement.md); how `desSpeed` is
  updated each frame (`oOOO.return(...)`) was not traced.
- Ammo/charge regeneration internals (`ooOO` tracker) and whether `regen` accrues while the system is active were not read.
- `FORTRESS_SHIELD` branch `!spec.dissipationAllowed`: spec flag value for this system not confirmed (CSV `noDissipation` is blank, so the branch is dormant).
- Burn-drive OUT-state accel/decel retention after the speed bonus drops, and the exact per-frame effect-level schedule (level ramps linearly in IN
  by `time/in`, `systems.A.o00000()` at `A.java:262-282`), were inferred from the stats scripts, not run.
- `LIDAR_ARRAY`: `N.o00000(Vector2f, C, boolean)` (targeting radius toward the viewer) read only by name.
- Flare AI interval, flare launcher weapon data, flak canister targeting, drone strike target scoring, TARGETING_FEED/DYNAMIC_STABILIZER/TEMPORAL_SHELL
  AIs, phase teleporter, acausal disruptor, interdictor, entropy amplifier, mote attractor, mine strike, drone launchers: not decoded.
- No in-game test was run; everything is a reading of the decompiled code (the game was running elsewhere).

---

## 15. RC7 additions (v3.5, the systems module's port)

Read in the RC7 decompile (`decomp-rc7/src/com/fs/starfarer/combat/ai/system/*`, RC7 class names), ported into
`sim/vanilla/SystemsAI.kt` and `sim/systems/`:
- **aiType -> class (RC7)**, from the `createSystemAI` switch (`loading/specs/M.java:934-1023`) and content: FLARE `E`,
  BURN_DRIVE `ifsuper`, BURN_DRIVE_TOGGLE `A`, MANEUVERING_JETS `W`, FAST_RELOAD `F`, FORTRESS_SHIELD `intsuper`,
  DAMPER_FIELD `P`, PHASE_DISPLACER `oOoo` (`_c71`), DRONE_LAUNCHER_PD / _STANDARD `int(.., true / false)`, WEAPON_BOOST
  `R`, LIDAR_ARRAY `X`, TEMPORAL_SHELL `G` (damper-style rules + an attack rule), ACAUSAL_DISRUPTOR `_c67`,
  MOTE_ATTRACTOR `floatsuper`, ENTROPY_AMPLIFIER `O0OO`, MINE_STRIKE `nullsuper`, DRONE_STRIKE `_c70`, EMP `for`,
  RESERVE_DEPLOYMENT `ooOo` (`_c73`), RECALL_DEVICE `if`, CUSTOM the spec's script. Teleporters: `O` and `B` both drive
  a teleporter-type system (`systems.I`); `B` (newer code, flank-behind-the-target attack) is taken as
  PHASE_TELEPORTER_2 (the only vanilla user: `phaseteleporter`) [I].
- **System restrictions** (noFiring / noShield / noVent / noTurning / noStrafing / noAccel) hold while the effect level
  is 1 or the system is charging up, and in OUT only with `blockActionsWhileChargingDown` (`systems/return.java:409-411`;
  no vanilla system sets it): the damper's and the EMP emitter's restrictions end at OUT, the burn drive's too.
- **Stats scripts in OUT** unmodify only the top speed (and the jets' turn rate): accel / decel / turn accel keep their
  last values to the end of OUT (jets, plasma jets, burn drive, microburn). Microburn's residual plasma
  (`MicroBurnStats.PBBoostPostSystemUse`) is set once at full strength and its 3 s is reset every OUT frame: full from
  OUT start to 3 s after OUT ends, no fade.
- **Burn drive early stop** (`A.java:636-760`): counts from IN start (the active branch runs while `isActive()`); the
  45-deg target-bearing rule is the no-turn drive's, the closing rule (< 0.2 x speed at 90 % top speed) the turning
  drive's (`combat_burn`); no target: 10 s; its own path test (2 x speed, enemies to L/2, missiles 210 deg, FF 1.5 s,
  surround at r + 300 ahead, the target about to explode: `A.java:898-920`).
- **EMP arcs** (`systems/D.java`): one per flicker-timer wrap while ACTIVE (~20 per use), each re-picking among
  `getPotentialTargets(true)` (weights: squared distance for the first pick, then distance from the last arc's point).
- **Quantum disruptor** (`_c67.java:112-131`): wanted when the target is phased now or has a `systems.I` system, or is
  shielded and its shield (on or off: active arc 0) covers the user within min(arc + 20, active arc + 40); the ally
  cone (120 deg, 2,000, fighters too) only for shielded targets; or IN_CRITICAL_DPS_DANGER with the target the primary
  threat.
- **Fortress shield** (`intsuper.java:62-118`) as §2. **Entropy amplifier** (`O0OO.java:50-127`): the target within
  the reach - 0.75 radii, flux + cost <= 0.75 (unless the cost alone is >= 0.75), wanted in gun range or with an ally
  within 1,500 + its radius of the target; x1.3 damage taken on it (EntropyAmplifierStats).
- Support systems are in §16.

## 16. Support systems and the hooks other modules fill (v3.5)

`sim/systems/SupportSystems.kt`, `sim/vanilla/SupportSystemsAI.kt` (RC7 classes): FLARE `E` (FlareAI decoys: each
guided missile within 300 of a flare rolls once per flare, `effectChance` 0.1 standard / 0.3 seeker / 0.2 fighter),
FLARE_JAMMER `_c72` (fighters), CANISTER_FLAK `_c68`, FAST_RELOAD `F` (effect `systems/E`: cooldowns to the charge-up),
AMMO_RELOAD `Q` (effect `systems/null`: launchers refilled), MINE_STRIKE `nullsuper` (MineStrikeStats' heavy mine,
fuse 3 s, live 5 s), INTERDICTOR `OoOo`, TARGETING_FEED `S`, RESERVE_DEPLOYMENT `_c73`, RECALL_DEVICE `if`,
DRONE_LAUNCHER_PD / _STANDARD `int`. `V` wraps the phase-cloak AI (`combat/ai/null`); `float` / `OO0o` are the
HIGH_ENERGY_FOCUS (legacy) / DYNAMIC_STABILIZER AIs, which no vanilla hull uses.

The cross-module inputs, connected at the v3.5 merge (the nullable hooks are gone): `threatLevel` (the threat
evaluator's total / norm over k = 2 + bravery = 7: highThreat > 0.5, someThreat > 0.1), `criticalThreat` (the
primary threat while the phase AI's IN_CRITICAL_DPS_DANGER lasts), the damper omega's disabled weight and the
interdictor's engine hit from the damage model's component health (`Stepper.weaponDisabled`, `engineDisabledShare`,
`interdict`), the carrier systems over the fighters model's wings (S.java, _c73.java, if.java ported on wings; effects:
the feed's damage x (1 + 0.5 x effect level), the reserve's fast relaunches and extra craft for 30 s, the recall's
phase-and-land; the drone launcher's orders dock / relaunch drones, simplified). `Agent.delayStrikeFireUntil` is
DELAY_STRIKE_FIRE for the attack module (a STRIKE plan skips its fire step). Weapon-boost systems set DO_NOT_VENT
while on, the lidar array BACK_OFF_MIN_RANGE (`boostFlags`), which the strafe's hold reads.

Not modelled: the mote attractor (`floatsuper`; the Ziggurat's motes are a continuous missile swarm the sim has no
generator for); the Threat / Dweller CUSTOM systems (construction swarm, energy lash, convulsive lunge, darkened gaze,
tenebrous expulsion: their own AI scripts and entities); systems with aiType NONE (chiral figment, cryoflux,
extraction protocol, fragment volley, incursion mode, infernium injector, shrouded vortex, travel drive: the vanilla
AI never uses them); the system AIs' order branches (the assignment's kind and location are captured since the v3.5
merge, VanillaInfo.assignment / assignmentX / assignmentY, and the maneuvers read them, but those branches aren't ported).
