# Vanilla fleet-level combat AI (Admiral / task manager): implementable spec

Source: starsector-knowledge skill, built from **Starsector 0.98.5a-RC4** (user runs RC7: constants and line
numbers may have moved; re-grep if something looks off).
Everything below marked `obf/...` is a **translation of obfuscated code** (Vineflower decompile). Obfuscated
identifiers are mentioned only to make citations findable; never use them in mod code.
Paths are relative to `C:\Users\starf\.claude\skills\starsector-knowledge\`.

Real classes involved:
- `com.fs.starfarer.combat.ai.admiral.AdmiralAI` (`obf/combat/ai/admiral/AdmiralAI.java`)
- `com.fs.starfarer.combat.ai.admiral.BaseBattleStrategy` (`.../admiral/BaseBattleStrategy.java`)
- normal-battle strategy, obf class `admiral.B` (`.../admiral/B.java`), extends BaseBattleStrategy
- reinforcement/deployment manager, obf class `admiral.G` (`.../admiral/G.java`)
- `com.fs.starfarer.combat.tasks.CombatTaskManager`, `CombatTask`, order object obf `tasks.Object`
- assignment eligibility obf `tasks.oOOO.o0OO`; target-validity table obf `tasks.A`
- ship side: `com.fs.starfarer.combat.ai.BasicShipAI`; its order-response module obf `ai.oooO`;
  behaviour module obf `ai.oO0O`; utility obf `ai.N`
- `com.fs.starfarer.combat.ai.BattleGroupAI`: **dead code** (see 7.3)

Confidence legend: **[V]** verified by reading the code; **[I]** inferred (meaning of an obfuscated helper
guessed from its body or call sites); **[?]** not decoded.

---

## 0. Which admiral runs for the vanilla side

- Side 1 in a mission or campaign battle gets `new AdmiralAI(fm, allyMode=false)` (full admiral)
  when the side is initialised with `useDefaultAI=true`. [V] `obf/title/ooOO/K.java:105-109`
  (MissionDefinitionAPI impl), `api/impl/combat/BattleCreationPluginImpl.java:136-139` (enemy side passes `true`).
  The player side (0) gets `allyMode=true`: that admiral only commands *allied* ships and does nothing
  if there are no ally reserves (`noAllies`). [V] `AdmiralAI.java:62-65, 85-87`
- Strategy choice in the constructor [V] `AdmiralAI.java:38-55`:
  ```
  if (ownGoal == ESCAPE)        strategy = EscapeStrategy      (obf admiral.class)
  else if (enemyGoal == ESCAPE) strategy = PursuitStrategy     (obf admiral.String)
  else                          strategy = B(assaultFirst = random() > 0.25)   // normal battle
  ```
  `DefensiveBattleStrategy` exists but is never constructed (no references). [V] (grep)
  **Everything below is for strategy B (normal battle, neither side escaping).**
- `AdmiralAIPlugin.setNoOrders(true)` stops all orders (only Threat/Dweller strategies use it). [V]
  `api/impl/combat/threat/ThreatCombatStrategyAI.java:116`

## 1. Scheduling (when and how often)

Translation of obfuscated code, `AdmiralAI.java:45-55, 85-111`, `B.java:82-84`:
```
INTERVAL = 5.0                                  // B.o00000()
tracker1, tracker2, tracker3 = IntervalTracker(0.75*INTERVAL, 1.25*INTERVAL)   // 3.75..6.25 s each
each tracker.randomize()                        // first fire somewhere in 0..6.25 s

advance(dt):  (skipped while paused)
  strategy.perFrame(dt)                         // BaseBattleStrategy.o00000(float), see 2
  if (!noOrders):
    tracker1 -> B.tick()            // S&D/full assault, full-retreat check, objectives, escorts  (B.java:34-63)
    tracker2 -> B.class()           // empty
    tracker3 -> B.retreatTick()     // per-ship retreat orders                                  (B.java:70-79)
```
Other clocks:
- Deployment manager `G.update` every 0.25–0.75 s (inside perFrame). [V] `G.java:35, 116-121`
- Task manager reassigns ships to tasks every 0.5–1.0 s. [V] `CombatTaskManager.java:59, 543-549`
- A ship re-reads its order whenever its maneuver expires (maneuver durations are 1–3 s, ±0.5 s random,
  min 0.5) or when its assignment changes (forced `cancelCurrentManeuver`). [V] `BasicShipAI.java:613-621, 603-606`,
  `CombatTaskManager.java:823-826`

## 2. Per-battle random draws and timers

[V] `BaseBattleStrategy.java:60, 74-77`, `AdmiralAI.java:46`
```
assaultFirst      = random() > 0.25          // 75%: objective style "1 assault + captures"
preferDefendShip  = random() < 0.5           // field 'return': allows DEFEND-on-ship instead of FULL_ESCORT
retreatDelay      = 20 + 20*random()         // s, per-ship retreats impossible before it hits 0
fullRetreatDelay  = 30 + 30*random()         // s, full-retreat check impossible before 0
sndTimer          = 300 + 100*random()       // s, overwritten on first tick (see 4.1)
holdThreshold     = 30 + 30*random()         // s, objective-hold time before S&D
```
perFrame(dt) [V] `BaseBattleStrategy.java:113-170`:
```
if (context.aiRetreatAllowed) { retreatDelay -= dt; fullRetreatDelay -= dt } else taskMgr.preventFullRetreat = true
if (dt < 0.5) sndTimer -= dt
G.update(dt)                                                  // reinforcements, 4.6
noDeployedTime = own.deployed.isEmpty() ? noDeployedTime+dt : 0 ; if side0.deployed.isEmpty() noDeployedTime = 0
if (noDeployedTime > 30 && !fullRetreat && !noOrders) orderFullRetreat()
if (objectives exist): ownCount = #objectives owned by me
   holdTime = (ownCount >= total-1) ? holdTime+dt : 0
```
`aiRetreatAllowed` defaults to `true`, `fightToTheLast` to `false`. [V] `api/combat/BattleCreationContext.java:34,41`

## 3. Strength metric (used by every comparison)

[V] `obf/campaign/fleet/FleetMember.java:623-650`, `obf/combat/CombatFleetManager.java:458-509, 2005-2012`
```
memberStrength(m) = FP * (0.2 + 0.8*usedOP/hullOP)             // FP only if hullOP<=0 or >=1000 or wing
                    * (CR < malfThreshold ? 0.2 + 0.8*CR/malfThreshold : 1)   // campaign CR, cached
                    * (civilian ? 0.25 : 1)
deployedMemberStrength(dfm) = memberStrength * (0.5 + 0.5*hullLevel)          // ships only
deployedStrength(side) = Σ over deployed non-wing members (station modules skipped):
     k = (nonCombat && no wings) ? 0.25 : 1
     add deployedMemberStrength*k            if !controlsLocked && !retreating
     add deployedMemberStrength*k*0.25       otherwise (retreating ships count 25%)
reserveStrength(side) = Σ memberStrength(reserves)   (0 for members that can't deploy)
losses(side) = Σ deployedMemberStrength at the moment a member is disabled/destroyed/retreated (incl. wings)
```
Losses: `G.java:643-719` (`while.float()` = own losses, `interface.float()` = enemy losses).
For a fresh destroyed ship hullLevel≈0, so a loss counts ≈0.5×memberStrength [I].

## 4. Admiral decisions (strategy B, normal battle)

### 4.1 Search-and-destroy and FULL ASSAULT  (`BaseBattleStrategy.class(float)`, called by B.tick with margin=1.0)
Translation of obfuscated code, `BaseBattleStrategy.java:657-708`, `561-579`; caller `B.java:36-39`:
```
fun sndCheck(margin = 1.0):                      // skipped if own fleet defends a station or is in full retreat
  ownDep = deployedStrength(own); enDep = deployedStrength(enemy)
  if (!timerInitialised):
     if (no objectives):  sndTimer = 40 + 20*random(); timerInitialised = true        // overwrite
     else if (no objective is neutral, owner==100 count == 0):
          sndTimer = min(sndTimer, min(600, (ownDeployedDP + ownReserveDP) * (2 + random())))
          timerInitialised = true
  if (sndTimer <= 0):
      fleetwideSearchAndDestroy(fullAssault = ownDep >= 2*enDep + margin + 0.01*sndTimer)   // sndTimer<0 here
  else if (objectives exist):
      if (holdTime > holdThreshold): holdThreshold = 30 + 30*random()
                                     fleetwideSearchAndDestroy(ownDep >= 2*enDep + margin + 0.01*sndTimer); return
      if (holdTime <= 0 && taskMgr.orderedSND) taskMgr.orderedSND = false      // resume objective play

fun fleetwideSearchAndDestroy(fa):
  if (forcedFullAssault) fa = true                        // set by fightToTheLast, 4.5
  taskMgr.orderSearchAndDestroy()   // removes ALL tasks; fullAssault=true; orderedSND=true   (CombatTaskManager.java:250-261)
  taskMgr.fullAssault = fa
  if (enemy has a station): add INTERCEPT(task on biggest enemy station), fullAssault = true
```
Notes:
- No direct orders are given to ships: S&D just deletes all tasks, so every ship falls back to "no order"
  (free BasicShipAI). A ship-level `SEARCH_AND_DESTROY` direct order behaves like "no order" too (6.1).
- Because B.tick re-runs this every 3.75–6.25 s, `fullAssault` is **re-evaluated every tick** after the timer
  expires. Practical rule: **fullAssault ⇔ own deployed strength ≥ 2 × enemy deployed strength** (+1, the margin
  shrinks by 0.01/s after expiry and goes negative after ~100 s).
- Task manager clears fullAssault whenever any task other than INTERCEPT/STRIKE exists. [V]
  `CombatTaskManager.java:539-541, 488-496`
- Side-1 only: anti-phase-cheese logic turns fullAssault off (6.6). [V] `obf/combat/ai/oO0O.java:611-617`

### 4.2 Objectives (only if the map has BattleObjectives)
[V] `B.java:16-31` (preCombat), `B.java:44-62` (tick), helpers `BaseBattleStrategy.java:990-1044`
```
preCombat:
  if objectives:
    if assaultFirst: addAssault(upTo=1); addCapture(upTo=2); removeAllTasksOfType(DEFEND)
    else:            addCapture(upTo=3)
tick (after sndCheck/fullRetreatCheck), only if !fullAssault && !orderedSND && no own station:
  if objectives:
    if assaultFirst: addAssault(upTo=1); addCapture(upTo=1); removeAllTasksOfType(DEFEND)
    else:            addCapture(upTo=2)
  addEscorts(0.67)                                       // 4.3, also runs with no objectives

addCapture(upTo, from=ownHomePoint) / addAssault(upTo):
  if fullRetreat or CP<=0: return
  n = count of existing CAPTURE (resp. ASSAULT) tasks
  for obj in objectives sorted by distance to own home point (map centre-x, own deployment edge y):
     if n >= upTo: break
     if obj.owner != me && no task on obj:
        if (first candidate || random() > 0.3): add CAPTURE(obj) (resp. ASSAULT); n++
        first candidate consumed
```
Home point: x = map centre, y = bottom edge for side 0, top edge for side 1. [V] `BaseBattleStrategy.java:176-192`
Task conversions each reassign (0.5–1 s) [V] `CombatTaskManager.java:730-760`:
ASSAULT on an objective I now own → DEFEND; DEFEND on lost → ASSAULT; CAPTURE on owned → CONTROL;
CONTROL on lost → CAPTURE. With assaultFirst, the next tick deletes those DEFEND tasks and assaults the next
objective.

### 4.3 Escort assignments (`BaseBattleStrategy.Ô00000(float)`, threshold 0.67)
Translation of obfuscated code, `BaseBattleStrategy.java:1081-1165`:
```
fun addEscorts(t = 0.67):
  if escortsDisabled(flag never set in B) || fullRetreat || CP <= 0: return
  ownDep, enDep = deployedStrength(own), deployedStrength(enemy)
  if !(enDep > ownDep*t || (no objectives && random() > 0.95)): return
  haveBig = any own deployed member is cruiser or capital
  lightSupply = 0; destroyerSupply = 0; escortable = []
  for m in own.deployed (same ally flag):
     if m is fighterWing || frigate || (destroyer && haveBig):
        if m is not currently on an escort task:
           if destroyer: destroyerSupply++ else lightSupply++
     else if m not targeted by an escort task && !civilian && !carrier:  escortable += m
  // NB: carrier-launched fighter wings ARE deployed members (launch bay calls addWing) and count as lightSupply,
  //     although wings can never fill a task. [V] obf/combat/entities/ship/A/B.java:207-219
  nCap = #CAPTURE tasks; if lightSupply <= nCap: return; lightSupply -= nCap
  if lightSupply + destroyerSupply <= 0 || escortable.isEmpty(): return
  usedLight = 0; dEsc = 0
  forceHeavy = lightSupply > 3 + escortable.size
  for s in escortable (deployed-set iteration order):
     big = s is cruiser or capital
     if ((forceHeavy || random() > 0.75) && big && lightSupply - usedLight >= 3):
         forceHeavy = false
         if (random() < 0.5 && preferDefendShip) add DEFEND(s) else add FULL_ESCORT(s)
         if (destroyerSupply < dEsc && big) { dEsc++; usedLight += 2 } else usedLight += 3
     else if (big && dEsc < destroyerSupply): add DESTROYER_ESCORT(s); dEsc++
     else if (usedLight < lightSupply):         add LIGHT_ESCORT(s);    usedLight++
     if (dEsc > destroyerSupply && usedLight > lightSupply) break
```
Each `add*` fails silently if CP ≤ 0 (`BaseBattleStrategy.java:419-477`). Escort tasks live until S&D wipes all
tasks (4.1) or the escorted ship dies.
**DEFEND on a ship has capacity 100** (5.1), so it absorbs every otherwise unassigned combat ship
(fleet "deathball" around that cruiser/capital). Probability per battle: preferDefendShip (50%) × 50% per heavy
pick, and only if ≥3 "light" units (frigates + fighter wings) exist.

### 4.4 Per-ship retreat (`B.retreatTick` → `BaseBattleStrategy.new(float)`)
Translation of obfuscated code, `B.java:70-79`, `BaseBattleStrategy.java:900-988`, local threat `obf/combat/ai/D.java:329-385`:
```
B.retreatTick():
  own = dep+res strength (own), en = max(1, dep+res strength (enemy))
  hullFrac = 0.25 + 0.25*min(1, own/en)                  // 0.25 (losing) .. 0.5 (even or better)
  perShipRetreat(hullFrac)

perShipRetreat(hullFrac):
  if retreatDelay > 0: return
  enemyHasDestroyerPlus = any enemy deployed hull >= DESTROYER
  for s in own deployed, not retreating, same ally flag, not station/module, not wing:
     if outOfAmmo(s, enemyHasDestroyerPlus): orderRetreat(s); continue
     localThreat = Σ_enemy(0.25*str) / (Σ_enemy(0.25*str) + Σ_friendly incl. self(0.25*str))   // ships within 1500
     hurt   = s.hp < s.maxHp*hullFrac && s.hullLevel < 0.5*s.hullLevelAtDeployment
     crGone = s.peakCRTime < s.timeDeployedForCR && s.crLossPerSec > 0
              && s.CR < 0.5*s.CRAtDeployment && s.CR < criticalMalfunctionThreshold
     if ((hurt || crGone) && localThreat < 0.33): orderRetreat(s)

outOfAmmo(s, vsBig): over weapons in groups 0..6, skipping STRIKE weapons unless vsBig or USE_VS_FRIGATES:
   ammoW = #ammo weapons; emptyW = #ammo weapons with ammo <= min(0.05*maxAmmo, 15) and no regen; infW = #unlimited
   return emptyW == ammoW && ammoW > 0 && infW + 2 <= ammoW
orderRetreat(s): not station; needs CP > 0 or comm channel open; direct RETREAT order (BaseBattleStrategy.java:550-559)
```
- "localThreat < 0.33" means a damaged ship only retreats when friendlies within 1500 outweigh enemies about 2:1;
  a hurt ship in a losing local fight keeps fighting.
- A RETREAT direct order is free if the comm channel is open (10 s after any CP spend) or the ship is past peak
  CR time (`isRetreatFree`). Otherwise it costs 1 CP. With 0 CP the admiral cannot order retreats at all.
  [V] `CombatTaskManager.java:303-346, 400-408`
- Retreat is permanent (direct orders never time out: duration 1e7). [V] `obf/combat/tasks/Object.java:15-38, 76-78`

### 4.5 Full retreat (`BaseBattleStrategy.Ó00000(float)`, called from B.tick with t=0.5)
Translation of obfuscated code, `BaseBattleStrategy.java:710-898, 595-616`:
```
fun fullRetreatCheck(t = 0.5):
  allFightersOnly = no own deployed non-fighter ship
  if (fullRetreatDelay > 0 && !(allFightersOnly && losses(own) > 0)) return
  if alreadyRetreating return
  ownTot = dep+res strength (own); enDep = deployedStrength(enemy); L = losses(own)
  noFighters  = all own non-carrier/non-civ/controllable ships are outOfAmmo and no live-carrier wings   (var5)
  allDry      = every own ship outOfAmmo and no live-carrier wings                                     (var6)
  noWings     = no wing whose carrier is alive                                                         (var7)
  crSpent     = (not allyMode) && every own ship: deployed>=30s CR-time, CR<CRAtDeployment,
                (destroyer+ non-phase or cruiser+) ⇒ CR <= malfunctionThreshold,
                (non-phase ⇒ speed+systemSpeedHint >= fastestSide0Speed - 20),
                recent-stat(1000) <= 200 [?]                                   // also needs ownTot <= 1.5*enDep
  if own has a non-civ, non-carrier capital deployed & not retreating: ownTot *= 2
  if      (crSpent && ownTot <= 1.5*enDep && L > ownTot)               orderFullRetreat()
  else if (ownTot <= 2*enDep && L > 3*ownTot)                          orderFullRetreat()
  else if (noFighters && noWings && ownTot < 2*enDep && L > ownTot)     orderFullRetreat()
  else if (L > ownTot && L > 0 && (ownTot < enDep*t || noFighters && ownTot < 0.8*enDep)):
       if (enemyBiggestSizeNum > ownBiggestSizeNum || allDry):          // Misc.getSizeNum: frig1 dd2 cr3 cap5
           if allDry: orderFullRetreat()
           else if (owner != 0 && context.fightToTheLast): fleetwideSearchAndDestroy(true); forcedFullAssault = true
           else orderFullRetreat()
```
`orderFullRetreat()` is ignored if `preventFullRetreat` (when `!aiRetreatAllowed`); otherwise it gives every
non-wing ship a direct RETREAT order (direct/"no fighting" flag = ship is noncombat), clears all tasks and sets
CP to 0 for the rest of the battle. [V] `CombatTaskManager.java:215-240, 168-170`
Also full retreat if: nothing deployed for >30 s while side 0 has ships (2), or `G` finds every deployed ship
already retreating when it tries to reinforce (`G.java:189-213`).
In practice full retreat needs **losses greater than the remaining total strength** (≈ lost more than half the fleet)
and being outclassed/outnumbered ~2:1; it is an end-of-battle event, not a 10–20 s movement factor.

### 4.6 Reinforcement deployment (`G.update`, brief; affects who is on the field, not movement)
[V] `G.java:97-98, 102-220, 275-299`: every 0.25–0.75 s (not in simulation):
`target = 3*enemyDeployed + 50 + max(0, ownLosses - enemyLosses)` (100000 if `enemyDeployAll` on side 1 or the
enemy has a station). If own (ally-filtered) deployed strength < target, deploy reserves up to the deficit,
limited by deployment points (`maxStrength - currStrength`). It re-deploys only after own deployed strength drops
below 90% of the last post-deploy value or enemy deployed strength rises. Hull classes are picked by a cyclic
pattern (frigate, destroyer, carrier, frigate, destroyer, cruiser/capital, ...). [V] `G.java:45-79, 598-627`

### 4.7 Stations (not relevant to plain fleet battles)
If own fleet has a station: +10 CP, clear tasks, FULL_ESCORT (or LIGHT) on it, DEFEND waypoints at ±60° /
2500 su facing the enemy centroid. [V] `BaseBattleStrategy.java:1218-1301`

## 5. Task manager: grouping ships into tasks

### 5.1 Task table
[V] `obf/combat/tasks/CombatTask.java:41-150` (switch case k ↔ enum ordinal k-1, checked against the HullSize
switch elsewhere), enum `:274-294`; weights `CombatTaskManager.java:842-860`.
Ship weight: frigate/fighter 1, destroyer 2, cruiser 3, capital 4.

| Task (used by B?) | capacity (sum of weights) | eligible ships (`o0OO.java:121-315`) |
|---|---|---|
| CAPTURE (yes) | 1, grows with nearby enemy weight (5.3) | anyone, except: carriers when no unfilled CARRIER_GROUP task exists; capitals >2000 away when there is no unfilled ASSAULT task or no unfilled DEFEND task; civilians >2000 away when an unfilled CIVILIAN_CRAFT task exists |
| CONTROL (conversion) | 0 + nearby enemy weight | combat or carrier |
| ASSAULT (yes) | **100** | combat or carrier |
| DEFEND (yes: objective / ship) | **100** | combat or carrier |
| LIGHT_ESCORT (yes) | 1 | combat ship, size ≤ escortee (any non-capital may escort a capital), and (speed ≥ escortee speed − 25 or strictly smaller) |
| DESTROYER_ESCORT (yes) | 2 | same |
| FULL_ESCORT (yes) | 4 | same |
| INTERCEPT (station only) | 2/4/6/8 by target size | combat |
| ENGAGE, HARASS, AVOID, IGNORE, RECON, STRIKE, RALLY_* , CARRIER_GROUP, CIVILIAN_CRAFT, PATROL | not created by B | (RALLY_TASK_FORCE/AVOID/IGNORE are never auto-filled) |

"combat" = `variant.isCombat() || (!civilian && !carrier)`, not a bomber wing. A ship that is itself escorted cannot
become an escort. The task's own target ship is never assigned to it.

### 5.2 Reassignment (every 0.5–1.0 s)
Translation of obfuscated code, `CombatTaskManager.java:602-683, 685-716, 812-827`:
```
reassign():
  pool = own deployed with canBeGivenOrders (not station, not fighter) and same ally flag
  previous = current assignments; clear every task's assignee list
  validate tasks (drop invalid targets, apply 4.2 conversions); drop direct orders whose task vanished
  ships with a direct order keep it and leave the pool (re-added to their task's list)
  fillTasks(pool)

fillTasks(pool):          // greedy round-robin by ETA
  open = all tasks
  loop while pool not empty:
     best = argmin over tasks t in open with t.assigned < t.capacity of
              min over ships s in pool with eligible(s,t) && (t.assigned + w(s) <= t.capacity
                                                            || t.assigned == 0 && t.capacity >= w(s)/3)
              of eta(s, t.target)
     if none found and open == all tasks: break
     if none found: open = all tasks; continue
     assign best.s -> best.t; pool -= s; open -= t; if open empty: open = all tasks
     if s's previous task != t: s.ai.cancelCurrentManeuver()        // immediate re-pick

eta(s, target) = d/v + max(0, v - dot(dirToTarget, s.vel))/accel + angleToTarget/turnRate
                 (frigates & wings: d/v);  +30 if a wing is fully returning to its carrier
   v = cruiseSpeed (+ system AI-hint avg speed increase, × avg speed mult; −600 while travel drive on)
```
Ships not picked by any task have **no order** and run the free BasicShipAI. In a plain battle before S&D,
that is everyone except escorts (unless a DEFEND-on-ship or ASSAULT task exists, which takes everyone).

### 5.3 Dynamic capacity of CAPTURE/CONTROL
[V] `o0OO.java:28-82`: every reassign, for each CAPTURE/CONTROL task,
`extra = Σ weights of visible (or seen within 15 s) enemy ships within 3000 of the objective`;
capacity ≈ max(base, base + extra − …) (net effect: capacity grows to roughly match nearby enemy weight) [I on the exact algebra].

### 5.4 Command points (gate on admiral actions)
[V] `CombatTaskManager.java:52, 520-537, 1199-1227`, `data/config/settings.json:980-982`
- Start: `startingCommandPoints` = 5 (+ commander skills / mission `command_rating_mission_bonus`).
- Regen: +1 per `baseSecondsPerCommandPoint` (120 s) / commander `command_point_rate`.
- `addTask` and non-free direct orders cost 1 CP and open a 10 s comm channel during which further orders are free.
  So bursts of orders in one tick cost 1 CP. Full retreat sets CP to 0.

## 6. How orders reach BasicShipAI

### 6.1 Order lookup
[V] `CombatTaskManager.java:1085-1108`, enum `tasks/Object.java:92-98`
Order = direct order, else current assignment, else previous-round assignment, else NONE. `controlsLocked` ships →
RETREAT. Order kinds: TASK, RETREAT, REPAIR_AND_REFIT, SEARCH_AND_DESTROY, NONE.

### 6.2 Order-response module (`oooO.ö00000`), consulted in `BasicShipAI.pickManeuver`
Translation of obfuscated code, `obf/combat/ai/oooO.java:98-159, 180-457`; integration `BasicShipAI.java:707-859`.
Precedence inside pickManeuver: (1) AVOID tasks within 3500 (not used by B) → (2) responseModule result →
(3) map-border avoidance unless retreating (`BasicShipAI.java:769-803`) → (4) apply response → (5) free targeting.
```
respond(ship):
  if flag IGNORES_ORDERS: return null
  if flag ESCORT_OTHER_SHIP (set by 6.6): escort it (<2000: EscortTargetManeuverV3, else move-to), dur 2
  if flag CAMP_LOCATION (6.6): move-to camp point, dur 3
  when order:
    RETREAT            -> RetreatManeuver, dur 3, setRetreating(true)
    SEARCH_AND_DESTROY, NONE -> null  (free AI)
    REPAIR_AND_REFIT   -> empty result (free targeting)
    TASK               -> taskResponse(task)

taskResponse(task):   d = dist(ship, task.target)
  set flag MOVEMENT_DEST(3 s) = target location if d - radius >= 2000 else clear
       (MOVEMENT_DEST suppresses ship-level auto-escort and lets travel systems burn toward it)
  ESCORT (light/destroyer/full):  d < 2000 -> EscortTargetManeuverV3(escortee), dur 2
                                  else      -> move-to escortee location, dur 2
       (escorts skip every "engaged" check below: they always stay with the escortee)
  INTERCEPT && d > 2700 -> move-to target, dur 2
  DEFEND|CONTROL|HARASS|ENGAGE:
       if nearestEnemyToTargetDist > d + 300 && d < 2000 && enemy within 3000 of ship: ENGAGED -> null (free fight)
  INTERCEPT|AVOID|IGNORE|STRIKE(non-carrier) with d < 2700 and target is a ship -> forced target = that ship
  goToObjectiveDirectly = (CAPTURE|ASSAULT) && I'm the closest friendly to the objective && objective not mine
                          && !threatHigh && nearestEnemyToObjective > d + 500
  if !goToObjectiveDirectly (and not civilian/carrier/bomber special cases):
       threatened = threatHigh || hasLiveThreat || (threatSome && enemiesInArc(210 - min(0.5*maxSpeed,100) deg, 1500) > 0)  [I]
       if threatened:
           blockers = (DEFEND|ASSAULT|CAPTURE|CONTROL && d <= 4000)
                       ? #enemies (>= own size class, DESTROYER for non-frigates) within arc (90 + max(0,3000-d)*0.01)
                         toward the target and within d+1000 : 0
           if d >= 1500 && blockers == 0: move-to target, dur 3
           else: ENGAGED -> null; flag MOVEMENT_DEST_WHILE_SIDETRACKED(5 s) = target location
                 (StrafeTargetManeuverV2 then biases its strafe direction toward that point when >1000 away)
       else if d < 2000: maxTargetRange = 3000; if enemy within 3000: ENGAGED -> null
  DEFEND on a ship and d < 2000: stand point = defendedShip + unit(centroid(other defenders, weighted) -> me)
                                 * (1000 + both radii)
  move-to (dur 1) for CAPTURE, CONTROL, ASSAULT, DEFEND (target or stand point), PATROL, RALLY, HARASS ...
  ENGAGE/AVOID/INTERCEPT (not bombers) -> move-to target, dur 1
```
- "move-to" is obf maneuver `ooOo` (`obf/combat/ai/movement/maneuvers/_c74.java`): the ship flies to the point
  instead of picking a combat maneuver for 1–3 s; collision/threat responses still override (BasicShipAI.java:305-323).
- ENGAGED/null means the ship runs its normal target and maneuver choice (out of scope here).
- Threat-evaluator helpers (`D.String/Ó00000/Ö00000/Ò00000`, `obf/combat/ai/D.java:223-286`):
  threatHigh = threat level > 0.5×ref; threatSome = > 0.1×ref; hasLiveThreat = some non-ignored threat [I].

### 6.3 Target forcing
[V] `BasicShipAI.java:810-829`: if the response returns a ship (INTERCEPT/STRIKE within 2700), that ship becomes
`target` with `forceTarget=true` (modules picked via a child-module lookup). Otherwise the ship selects its own
target. **No fleet-level target is ever pushed in a plain battle** (B creates no ENGAGE/INTERCEPT on ships).

### 6.4 FULL ASSAULT and other "aggressive mode" effects
Predicate [V] `obf/combat/ai/N.java:3528-3537`:
```
aggressiveMode(ship) = (taskMgr.fullAssault || order is INTERCEPT || (order is STRIKE && !carrier)
                        || personality == "reckless") && !ship.isNonCombat(true)
```
(fullAssault is per side, the same for every ship of that side; no owner check here.)
Effects where it is read:
1. Personality treated as **reckless** (all other personality flags false) in the behaviour module
   (`oO0O.java:194-207`) and in StrafeTargetManeuverV2 (`movement/maneuvers/StrafeTargetManeuverV2.java:80-89, 112-120`).
2. BasicShipAI combat setup: aggressive = true, the "back off/harass" mode for cautious/timid ships = false
   (`BasicShipAI.java:970-989`).
3. **No ship-level auto-escort** of a bigger friendly (the free-AI behaviour of hanging next to a larger ally).
   That behaviour needs: !fullAssault, no INTERCEPT/STRIKE order, not retreating, no MOVEMENT_DEST flag, and
   either a carrier (≥66% bays) or a ship that is not noncombat, not reckless/aggressive (personality or mode)
   and not "in trouble" (`N.public(ship,null)`: after 20 s, overloaded/venting, engines out, flux > 0.9,
   hull < 0.25, NEEDS_HELP flag, or any capital) (`BasicShipAI.java:1011-1036`; `N.java:2349-2425, 2436-2455`).
4. **No "don't get ahead of the fleet" back-off**: the behaviour module normally sets BACK_OFF when the ship is
   >300 su (cautious 100, timid 10; halved without shields/phase) closer to its target than the
   strength-weighted mean distance of friendlies within 4000 of that target. Disabled for reckless/aggressive,
   i.e. under fullAssault (unless hull < 150×sizeOrdinal). Also disabled vs an escaping/fully retreating enemy.
   (`oO0O.java:254-298`)
5. StrafeTargetManeuverV2: does not back off when venting/overloaded vs stations; extra range/back-off
   adjustments skipped (`StrafeTargetManeuverV2.java:445-449, 657-660, 697-704, 962-965`) [I on exact meaning].
6. RetreatManeuver path tweak (`RetreatManeuver.java:618`), target-picking tweak (`N.java:1819`) [?].
7. Side ≠ 0 only: `isNonCombat(true)` returns false under fullAssault (timid ships count as combat ships)
   (`obf/combat/entities/Ship.java:6055-6135`).

### 6.5 Fleet state forcing ships NOT to back off (side 1, not simulation)
[V] `oO0O.java:158-192`, default `CombatFleetManager.java:148` (`canForceShipsToEngageWhenBattleClearlyLost` =
owner != 0). Checked every 0.25–0.75 s per ship:
```
own = deployedStrength(own); en = deployedStrength(enemy); n = #own non-wing deployed
if (en > 4*own && n <= 4) flag DO_NOT_BACK_OFF (1 s)
else if (en > 2*own) { vet = Σ strength of own ships with >= 60 s CR-time
                       if (vet > 0.75*own && own.deployed.size <= 4) flag DO_NOT_BACK_OFF }
else if (own.deployed.size == 1 && ship is frigate) flag DO_NOT_BACK_OFF
```
(`deployed.size` includes fighter wings.)

### 6.6 Anti-phase-cheese (side ≠ 0, rare)
[V] `oO0O.java:339-391, 600-748`: when the enemy's non-phase combat strength is < 4 and enemy phase frigates
(CR > 0.3, not on objective duty) are present, side 1 turns fullAssault off, ships get CAMP_LOCATION near the
fleet centroid and ESCORT_OTHER_SHIP flags (which override any assignment, 6.2). Skips omega/monster fleets.
Irrelevant unless CAT fields an all-phase-frigate fleet.

## 7. Coordination

1. **No fleet-level focus fire.** Strategy B never creates ENGAGE/INTERCEPT/HARASS on enemy ships (only
   INTERCEPT on an enemy station). Shared targets arise only from ship-level logic (out of scope).
2. Implicit grouping only: escorts stick to their escortee (EscortTargetManeuverV3), DEFEND-on-ship gathers
   everyone on a 1000-su ring around one cruiser/capital, ASSAULT/CAPTURE pull groups toward objectives, and the
   per-ship "don't get ahead of the fleet" back-off (6.4 item 4) keeps non-reckless ships level with friends.
3. `BattleGroupAI` is vestigial: `followOrders()` is empty and `BasicShipAI.notifyNewOrderGivenToBattleGroup` is a
   no-op. [V] `obf/combat/ai/BattleGroupAI.java:63`, `BasicShipAI.java:1644-1645`
4. No "rally" or "regroup" order exists in strategy B. RALLY_TASK_FORCE / CARRIER_GROUP / CIVILIAN_CRAFT are only
   used by the escape strategy.

## 8. Plain AI-vs-AI battle, no objectives: timeline and what to simulate

```
t=0          no tasks (preCombat does nothing without objectives)
t≈0–6 s      first B.tick: sndTimer := 40–60 s
every ~5 s   if enemyDep > 0.67*ownDep (or 5%): escort tasks on own cruisers/capitals (destroyers if none),
             needs >= 1 frigate or fighter wing; maybe one DEFEND-on-ship (capacity 100: everyone else joins)
             every 0.5–1 s: escorts reassigned by ETA; changes cancel the current maneuver
t>=20–40 s   per-ship retreat checks each ~5 s (hurt + locally safe, CR spent, or dry), need CP
t>=30–60 s   full-retreat checks (rarely fire before heavy losses)
t≈40–72 s    S&D: all tasks deleted for the rest of the battle; fullAssault re-evaluated every ~5 s:
             fullAssault ⇔ ownDeployed >= 2*enemyDeployed (+1)
```
Recommended model for a 10–20 s prediction of side-1 ships:
- Track per side: `fullAssault` (bool), set of escort/defend tasks (escortee → escorts), retreating set.
- Before S&D: treat assigned escorts as "stay with escortee" (inside 2000: escort maneuver, else fly to it),
  DEFEND-on-ship members as "go to 1000-su ring point, fight if an enemy is within 3000 and closer to me than to
  the defended ship"; everyone else is free.
- After S&D: everyone free; if `fullAssault`, run every side-1 ship with reckless personality, no auto-escort,
  no fleet-line back-off.
- Retreating ships: RetreatManeuver toward own edge; count 25% strength.
- Orders change at most every ~5 s (admiral) and are re-filled every 0.5–1 s; in a 10–20 s window, assume the
  current task set is stable and only re-run fillTasks.

## 9. Not decoded / not verified

- Exact effect of the aggressive predicate inside obf maneuver `movement.maneuvers.oOOO` (`_c71.java:53-195`),
  `N.java:1819` and `RetreatManeuver.java:618`. [?]
- `getStatistics().Ö00000().o00000(1000).Ô00000 > 200` in the CR-spent full-retreat test
  (`BaseBattleStrategy.java:829-832`): some 1000-s rolling statistic (likely damage taken); meaning not verified. [?]
- Threat-evaluator predicates in 6.2 (threatHigh/threatSome/hasLiveThreat) are inferred from `D.java:223-286`. [I]
- Exact capacity algebra of CAPTURE/CONTROL growth (5.3). [I]
- EscortTargetManeuverV3 internals (position/threat picking near the escortee) not read; covered by the movement spec.
- Whether the user's harness creates side 1 with `useDefaultAI=true` (strategy B, allyMode=false) was not checked;
  in simulation mode `G` (deployment) and 6.5 are disabled, the rest still runs.
- RC4 vs RC7 differences unknown.
