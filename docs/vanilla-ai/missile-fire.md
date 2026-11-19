# Vanilla ship AI: when missiles are fired (implementable spec)

Source: starsector-knowledge skill (`C:\Users\starf\.claude\skills\starsector-knowledge`), game **0.98.5a-RC4**
(the user runs RC7: relocate by grep if line numbers drift). Everything below that cites `obf/` is a **translation of
obfuscated code**. Obfuscated identifiers appear only so a citation can be found; never put them in mod code. Paths
are skill paths (`obf/...` = `com.fs.starfarer...` with the prefix stripped). `path:line` = this build.

Legend: **[V]** verified by reading the code. **[I]** inferred (meaning of an obfuscated member deduced from use).
**[?]** not decoded / not verified.

Classes involved (real names):
- `com.fs.starfarer.combat.ai.attack.AttackAIModule`: `obf/combat/ai/attack/AttackAIModule.java` ("AAM").
- Attack plan (one group vs one target): `com.fs.starfarer.combat.ai.attack.super`: `obf/combat/ai/attack/super.java`.
- Per-group static stats: `com.fs.starfarer.combat.ai.attack.OoOO`: `obf/combat/ai/attack/OoOO.java`.
- `com.fs.starfarer.combat.ai.attack.AutofireManagerV2`: `obf/combat/ai/attack/AutofireManagerV2.java`.
- AI helpers `com.fs.starfarer.combat.ai.N`: `obf/combat/ai/N.java`.
- Called every AI frame from `BasicShipAI` (`obf/combat/ai/BasicShipAI.java:397`) [V].

Conventions (same as `shields.md`): `ord(HullSize)` DEFAULT 0, FIGHTER 1, FRIGATE 2, DESTROYER 3, CRUISER 4,
CAPITAL 5. `withinArc(center, width, from, to)` = the direction from->to is within width/2 of center
(`obf/prototype/Utils.java:237-295`) [V]. Damage-type mults (shield/armor): KINETIC 2/0.5, HE 0.5/2, FRAG 0.25/0.25,
ENERGY 1/1. `rand` = a fresh `Math.random()` at each use. **Every random roll is re-rolled at every evaluation**:
there is no stored per-target or per-weapon decision.

Size weights differ by place, copy them exactly:
- `wS` = S 1 / M 3 / L 7 (scoring). `wA` = S 1 / M 2 / L 3 (`size.ordinal()+1`, in-arc vote).
- Mapping of the obfuscated switch tables (`øO0000()`, `OO0000()`) to enum constants is **[I]**: the code uses the
  Eclipse-compiler `$SWITCH_TABLE$` pattern (1-based, declaration order); the maps themselves are not in the decomp.

---

## 0. Summary for the sim

1. **Path.** A missile group is on autofire only if `AutofireManagerV2` turns it on. Missiles with
   `DO_NOT_AIM`, `GUIDED_POOR`, `STRIKE` (non-regenerating) or ammo <= 20 make their group ineligible, so almost every
   vanilla missile is fired **manually** by `AttackAIModule` (§1, table §9). "Autofire OFF" does not mean "never
   fires": an OFF group becomes a manual candidate.
2. **One group at a time.** The attack module picks **one** (group, target) plan per ship, fires it, and waits. Only
   groups **not** on autofire compete, guns that the autofire manager switched off included (§2, §3).
3. **Cadence.** Re-pick about every 1 s when idle, 0.25-0.75 s after an abort, immediately after a finished volley.
   A finished volley puts **that group on a 3-6 s lockout** (§2). A plan that never lines up blocks the module for
   `3 + aimTime` s. No manual fire at all while the ship has `DO_NOT_USE_FLUX` (backing off) (§2).
4. **Volley size.** Small-ammo (<= 20) single-type missile groups fire `shotsToKill = ceil(targetHull / dmg)` minus
   big missiles already flying at the target (from anyone), often just **one** missile (§4.3, §4.6).
5. **Holds (the big limiter).** Limited-ammo HE/FRAG/ENERGY missiles are **held vs any shielded target whose shield
   can absorb 1.25x the volley**, unless we are behind it, close, and its shield doesn't cover us. They are also held
   80% of the time vs shieldless targets, 96-99% vs shieldless frigates (each re-rolled per evaluation), always vs phase ships under 90% flux, and vs
   an overloaded/venting target when the missile would arrive after it recovers (§4.5). STRIKE missiles need a
   destroyer+ target, crossing speed <= 50, at least 125 + R/2 away, and only one is fired per volley unless the target
   stays defenceless for the whole flight (§4.6).
6. **Fire windows** that unlock holds: target flux > 0.75 (bonus), target overloaded/venting long enough, shield off
   and we are behind it and close, own hull < ~2/3 with ammo still full ("use it or lose it", §4.4), "panic" (§4.2).

---

## 1. Which path fires a missile group [V]

`AutofireManagerV2` (full pass in `shields.md` §5.2) toggles each group every 0.4-0.7 s. Eligibility
(`AutofireManagerV2.java:233-302`):

```
eligible(group):
  for w in group: if w.STRIKE and w.usesAmmo and w.ammoPerSecond < 0.05: return false
  ok = 0; bad = 0
  for w in group with (!usesAmmo or ammo > 0):
      good = true
      if !w.PD:
          aimable = (w.ammo > 20 and !GUIDED_POOR and !DO_NOT_AIM) or NO_MANUAL_FIRE
          if w.type == MISSILE and !aimable: good = false
      (good ? ok : bad) += wS(w)
  return ok >= bad and ok > 0
```

- Ineligible -> OFF -> **manual** (AttackAIModule).
- Eligible limited-ammo flux-free groups ("inverted", e.g. Annihilator with ammo > 20) are ON only while
  `fluxLevel > thr` (threshold in `shields.md` §5.2) and OFF (= manual) below `max(0.05, thr - 0.1)`; in between they
  keep their state. Under pressure they are fired by the per-weapon autofire AI (`P`, `shields.md` §5.3); relaxed, by
  the rules below.
- `ammo` is the live value: an Annihilator becomes ineligible (manual only) once it drops to <= 20.

Manual candidates (`AttackAIModule.java:713-719`): group exists and `!(group.isFiringAtWill() && !group.isOverrideActive())`.

---

## 2. Attack module state machine and cadence [V]

`AttackAIModule.java:152-274`, `:280-288`, `:290-422`, `:559-648`.

```
state ∈ {SELECT, FIRE, WAIT}; start SELECT, timerLimit = 2
groupLockout: list of (group, timeLeft)

advance(dt):                                                     // every AI frame
  groupLockout: timeLeft -= dt; drop entries <= 0                 // :197-205
  if plan.target overloaded or venting with remaining > 4 s:       // :207-221
      groupLockout.clear()
  autofireManager.advance(...)                                    // :223
  if state == SELECT: select(); recomputeGroupStats()              // :224-226
  elif state == FIRE and !flag DO_NOT_USE_FLUX: fireStep(dt)        // :227-229  (no manual fire while backing off)
  point plan group's weapons at lockedAim (or current lead point)  // :231-255
  timer += dt
  if timer > timerLimit:                                          // :257-273
      timer = 0; timerLimit = 1
      SELECT -> WAIT, timerLimit = 0.1
      WAIT   -> SELECT
      FIRE   -> plan = null, SELECT                                // FIRE timeout, no lockout added

wait(x):  x *= 0.5; plan = null; lockedAim = null; state = WAIT; timerLimit = x; timer = 0; ship target = null  // :280-288
```

Resulting cadence:
- no candidate: WAIT 1 s (`:586-591`), then re-select; meanwhile `selectDefaultGroup()` keeps a non-autofire group
  selected (`:650-699`, prefers non-autofire groups, then most weight S1/M4/L8).
- abort in `fireStep` (`wait(0.5 + rand)`): 0.25-0.75 s.
- plan chosen: FIRE for at most `3 + plan.aimTime` s (`:646`).
- volley finished: group locked out `3 + 3*rand` s, **re-select in the same frame** (`:403-409`).
- group with no ammo left: locked out `3 + 3*rand` s (`:1654-1656`, `:1933-1935`).

Dead code in this build [V]: the "flux ok" gate `Öo0000` is initialised `true` and never set false (`:73`, `:188-195`),
so the `DO_NOT_AUTOFIRE_NON_ESSENTIAL_GROUPS` set at `:190` and the flux-group filter at `:578` never act. The fleet
standing-order filter (`com.fs.starfarer.combat.do`, `obf/combat/do.java:9-11`: block STRIKE / range > 4000) has both
flags default `true` and no setter call in the decomp, so it never blocks.

---

## 3. Selecting the plan [V]

`AttackAIModule.java:559-648`.

```
select():
  maxRange = longest range of any non-NO_MANUAL_FIRE weapon (+fighter bonus)        // ø00000(), :1720-1737
  cands = []
  for S in all ships, visible through fog (or we are a drone), not shuttle pod:
      edge = dist(me, S) - me.R - S.R
      if edge > maxRange or S.hulk or S.owner == 100 or !S.targetable or S.owner == me.owner: continue
      for g in 0..6 not in groupLockout:
          p = evaluate(g, S)                                           // §4
          if p: cands.add(p)
  if cands empty: state = WAIT; timerLimit = 1; plan = null; selectDefaultGroup(); return
  sort cands: non-fighter targets first; then higher score first; tie: closer first  (int cast of distance diff)
  // an INTERCEPT order target gets weight 100 computed at :619-629 but it is NEVER used in the comparison
  plan = cands[0]; state = FIRE; timer = 0; aimClock = 0; timerLimit = 3 + plan.aimTime
  command SELECT_GROUP(plan.group)
```

So the missile group fires only when it is the **single best-scoring** (group, target) pair among all manual groups
and all enemies in range.

---

## 4. Evaluating one (group, target) pair

`evaluate(g, S)` = `AttackAIModule.java:713-1690`. Returns a plan or null. Fighter-only branches (attack runs, BOMB,
`EXTRA_RANGE_ON_FIGHTER`, wing logic) are left out; we are a non-fighter ship throughout.

### 4.1 Geometry and target state [V]

```
R        = S.collisionRadius
dirTo    = normalize(S.loc - me.loc)
relDir   = normalize(S.vel - me.vel)
crossing = (1 - |dot(dirTo, relDir)|) * |S.vel|                 // var37 :751-757 (target speed off the line of sight)
closing  = dist(me,S) - dist(me + me.vel*1s, S + S.vel*1s)       // var130 :902, N.java:1043-1058
shieldFacingUs = S.shield on and withinArc(S.shield.facing, max(30, activeArc), S.loc, me.loc)       // :894-896
shieldForward  = S.shield on and |S.shield.facing - S.facing| <= 60                                   // :897
shieldNearUs   = S.shield on and withinArc(S.shield.facing, activeArc + 130, S.loc, me.loc)           // :898-900
weInFront      = withinArc(S.facing, 120, S.loc, me.loc)                                              // :901
defenceless(S) = S venting ? timeToVent : S overloaded ? overloadRemaining : 0                        // N.java:148-157

faster   = me.cruiseSpeed > S.cruiseSpeed                                                            // :964
edge     = dist(me,S) - me.R - R;  if faster: edge *= 0.7                                             // :965-968
nearGun  = edge < bestGroupRange * 0.7;   veryNear = edge < bestGroupRange * 0.4                     // :970-971
if gunGroupRange > 0 and ship has guns:                                                               // :972-975
    nearGun = edge < gunGroupRange * 0.8;  veryNear = edge < gunGroupRange * 0.5
notClosing = (faster ? closing + 10 : closing - 10) < rand*30                                         // :977-984
```

`bestGroupRange` = range of the highest-weight group, `gunGroupRange` = range of the highest-weight group that is not
all-missile (`:1954-1964`; same values as `decisions.md` "gunRange").

### 4.2 Panic flag (`panic`, var44) [V]

`AttackAIModule.java:759-792`.

```
armorTowardS = me.armorEvaluator(angle to S, 90)          // [I] armor over a 90 deg sector facing S
panic = me.hp < min(500, me.maxHP * 0.5)
if me has no shield and no cloak and (armorTowardS <= 0.6 * me.armorRating or me.hullLevel < 0.5): panic = true
if me.isPhaseShip and me.hullLevel < 0.75: panic = true
if panic and S.isFighter: panic = false
if me.system is a weapon-system listing MISSILE and !S.isFighter
   and (!sys.usesAmmo or sys.ammo > 3 or (sys.ammo > 1 and sys.regen > 0)):
    if me.fluxLevel + sys.fluxPerUse/me.fluxCapacity + 0.75*rand < 0.75: panic = true   // [I] e.g. missile-reload systems
panic |= me has hullmod "missile_reload"           // Missile Autoforge hullmod
panic |= me hull hint ALWAYS_PANIC
```

`panic` skips volley sizing (§4.3), makes every target "big" (§4.6) and forces `useItOrLoseIt` (§4.4).

### 4.3 Group pass and volley sizing [V]

`AttackAIModule.java:793-958`. Over weapons of g without `NO_MANUAL_FIRE`:

```
allDoNotAim = every weapon is DO_NOT_AIM or a sideGP missile         // var15; sideGP = MISSILE and |slot.angle| > 5 and GUIDED_POOR
sameId      = all weapons share one weapon id                         // var17
smallAmmo   = all weapons are MISSILE with ammo <= 20                 // var118
heatseeker  = any HEATSEEKER
worth (missiles only): S.hp < dmg*30 or S.hp < 0.5*S.maxHP or dmg*armorMult > 0.5*S.armorRating or S.hasNoDefenses
worth |= (S.shield != null and !shieldNearUs)                          // :903-905
kinFlux = KINETIC missile and S.freeFlux*4 < dmg ;  kin = KINETIC missile
shotsToKill = max(1, ceil(min over weapons of S.hp / max(dmg,1)))       // hull only, armor/shield ignored
minRoF      = min derived RoF   // RoF = burst / (burstDelay*(burst-1) + chargeup + chargedown(refire))
ammoAtStart = Σ ammo (plan snapshot)                                    // super.java:66-77

fireDuration = +INF; maxShots = +INF
if !panic and smallAmmo:
  if (heatseeker or worth) and sameId:
      inFlight = N.countIncoming(S, 0, 360, 3500)                     // N.java:2721-2756, see below
      if inFlight > 0 and defenceless(S) > 2: inFlight = max(1, floor(inFlight*0.75))
      shots = shotsToKill - inFlight
      if S.isFrigate and S.shield == null and S.cloak == null: shots = min(2, shots)
      if worth and !heatseeker and shots > 0:
          fireDuration = shots / minRoF / nWeapons + 0.01 ;  if alternating: fireDuration = min(fireDuration, 1)
          if shots <= 1: fireDuration = 0.01
      elif shots > 0: fireDuration = 0.01
      else: fireDuration = 0                  // => plan rejected (enough already in flight)
      maxShots = shots
  elif kinFlux and sameId: fireDuration = (S.isFighter or S.fluxLevel < 0.25) ? 0.01 : 0.5
  elif kin and sameId:     fireDuration = (S.isFighter or S.fluxLevel < 0.25) ? 0.01 : 1.0
```

`N.countIncoming(S, …, 3500)`: missiles hostile to S (any ship, any side) within 3500 of S with
`damage * (FRAG ? 0.33 : 1) >= 200`; guided ones only if their target is S; excludes ones already past (ETA test,
`N.Ò00000(missile, S)` [?]). This is the only "fleet pooling" in missile fire.

`fireDuration` 0.01 = one frame of trigger = **one shot per launcher** (linked) or one launcher (alternating).
`maxShots` stops the volley once `ammoAtStart - Σammo >= maxShots` (`super.java:53-64`).

### 4.4 Per-weapon loop: gates and base weight [V]

`AttackAIModule.java:986-1146`. For each weapon `w` in g. Skipped (adds nothing) unless
`ammo > 0 and !disabled and !NO_MANUAL_FIRE and cooldownRemaining <= 3`.

```
if w.STRIKE: plan.hasStrike = true
conserveAt = burst * (CONSERVE_1..5 ? 1..5 : CONSERVE_ALL ? 10000 : 9)      // :995-1013 (0 if no ammo)
from = mount (ship centre for RANGE_FROM_TARGETING_OVAL / RANGE_FROM_SHIP_RADIUS); d = dist(from, S.loc) (- oval / own R)
sideGP = MISSILE and |slot.angle| > 5 and GUIDED_POOR
doNotAimLike = (DO_NOT_AIM or sideGP) and (alternating or allDoNotAim)    // var74
rangeK = 1
if sideGP and d > R + me.R + 400: doNotAimLike = alternating or allDoNotAim; rangeK = 0.9
margin = clamp(2R / (2π d) * 360, 0, 180); if slot.arc <= 10: margin *= 0.5
inRange = (doNotAimLike or withinArc(slot.midArc, slot.arc + margin, from, S.loc)) and d <= range*rangeK + 0.75R
if !inRange: continue                                    // the weapon contributes nothing
nInRange++

wt = wS(w); if IMPORTANT: wt += 7; if hardpoint: wt *= 2; if BALLISTIC: wt += 1; if MISSILE: wt += 2
if S.isFighter: wt *= 0.2
HE:   wt *= shieldFacingUs ? 0.5 : 2
KIN:  if shieldFacingUs: wt *= 2
FRAG: if shieldFacingUs: wt *= 0.25
score += wt
if S.isPhased and (!S.unphasing or rand < 0.8) and S.fluxLevel < 0.97: score -= 2*wt
if w.usesAmmo and ammoPerSec*100 >= maxAmmo and ammo <= 0.1*maxAmmo and ammo < 5: score -= wt
travel = (d - R) / max(1, missileMaxSpeed*statBonus + closing)                  // MISSILE only, var91
dissipGain = S overloaded/venting ? 0 : S.dissipation * travel * 0.5             // var90
overkill = MISSILE and S.hp*2 < dmg                                               // var140
```

Use-it-or-lose-it (`useIt`, var101, `:1336-1352`):

```
useIt = panic
if !panic and w.usesAmmo and maxAmmo > 0:
    frac = ammo / maxAmmo
    if frac > me.hullLevel*1.5 and (ammo > 1 or rand < 0.1): useIt = true
    lim = me.hullLevel*1.5
    if me.shield or me.isPhaseShip: lim = 0.5*lim + 0.5*(1.5 - me.hardFluxLevel)
    if frac > lim and (ammo > 1 or rand < 0.1): useIt = true
```
With full ammo this fires below ~67% hull. `useIt` cancels every hold and fire-once flag below and passes the gate.

Big target (`big`, var100, `:1331-1366`):

```
big = ord(S) >= DESTROYER or panic or S is a station module
      or (USE_VS_FRIGATES and S is FRIGATE) or (ANTI_FTR and S is FIGHTER)
if S is FRIGATE:
    thr = max(0.75*me.maxHP, 1000)
    if me.hp < thr: big |= rand < 1 - me.hp/thr;  big |= rand < 0.05 + 0.15*me.fluxLevel
    if me.CR < 0.2: big |= rand < 0.05 + (0.2 - me.CR)
```

### 4.5 Hold ("conserve") decision `hold` (var147) [V]

`AttackAIModule.java:1168-1328`, evaluated **in this order** (later lines overwrite):

```
shieldDmg = Σ over g's weapons with ammo of dmg * shieldMult(w)                  // var145
limited   = MISSILE and ammo <= conserveAt and !DO_NOT_CONSERVE and usesAmmo
nonKin    = damage type HE, FRAG or ENERGY

// (a) shield can soak it
hold = limited and nonKin and S.shield != null
       and (S.freeFlux + dissipGain) / S.shield.fluxPerDamage > 1.25 * shieldDmg
       and ( (S.shield on and shieldNearUs) or weInFront
             or (d > 400 + R and (S.shield.isOmni or d > 500 + R)) )
// (b) shieldless target: 80% hold, ANY ammo count (not anti-armor / DO_NOT_CONSERVE)
if S.shield == null and S.cloak == null and !S.overloadedOrVenting and rand < 0.8
   and !CONSERVE_FOR_ANTI_ARMOR and !DO_NOT_CONSERVE: hold = true
// (c) anti-armor (Breach): armorExcess = mean(S armor at its facing, at our bearing+180) - {FTR 0, FF 75, DD 150, CA 200, CAP 300}[me]
if CONSERVE_FOR_ANTI_ARMOR and S not fighter:
    r = clamp(armorExcess / S.armorRating, 0, 1)
    if rand < 0.9 - r*r: hold = true; score -= 2*wt
    overkill |= dmg * min(3, ammo) >= armorExcess
// (d) shieldless frigate (or smaller)
if MISSILE and !CONSERVE_FOR_ANTI_ARMOR and limited and nonKin and ord(S) <= FRIGATE
   and S.shield == null and S.cloak == null and rand > 0.05 + 0.15*me.fluxLevel (+0.25 if S is a module): hold = true
// (e) phase target
if S.cloak != null and S.fluxLevel < 0.9 and limited: hold = true
// (f) overload / vent timing (overrides a-e), any MISSILE incl. DO_NOT_CONSERVE
if S.overloadedOrVenting and !S.isFighter and MISSILE:
    T = max(1, defenceless(S))
    if travel > T - 1: hold = true
    else: hold = false; if travel > T - 2.5: fireDuration = fireDurationFromSizing*0.25 + 0.75*rand
// (g) heat seekers
if HEATSEEKER:
    exposed = S.shield == null or S.EMPed or (S.venting and timeToVent > 4)
              or (S.shield.isOmni and shieldForward)
              or (S.shield.isFront and (S.shield.arc < 270 or S.shield.activeArc < 45))
    hold = !(exposed and rand > 0.33)
// (h) STRIKE missiles are never held by (a)-(g) unless the shield faces us and S.fluxLevel <= 0.5
if MISSILE and STRIKE and (S.fluxLevel > 0.5 or !shieldFacingUs): hold = false
if useIt: hold = false
```

Note (b)/(d) roll per evaluation (about once a second while idle), so a held missile vs a shieldless target typically
fires within a few seconds anyway (20%/eval for (b); a shieldless frigate must pass (b) and (d): 0.2 x
(0.05 + 0.15*ownFlux) = 1-4%/eval).

### 4.6 Fire-once, frigate reserve, kinetic hold, STRIKE rules [V]

`AttackAIModule.java:1368-1490`.

```
latLimit = USE_VS_FRIGATES ? 100 : 10
if !USE_VS_FRIGATES: latLimit += {CRUISER: 30, CAPITAL: 20}[S]                 // switch fall-through: CA 40, CAP 30
if MISSILE: latLimit = max(R*0.5 - crossing*travel, latLimit)
latLimitSlow = 125
if GUIDED_POOR or doNotAimLike: latLimit = latLimitSlow = 10000
if S is a station module: latLimit = latLimitSlow = 100

frigReserve = S.isFrigate and MISSILE and ammo <= 10 and regen <= 0 and !DO_NOT_CONSERVE
              and !doNotAimLike and S not a module                                 // var159
if useIt: hold = false; frigReserve = false

kinHold = KIN and !useIt and limited and (!nearGun or (notClosing and !veryNear) or !shieldNearUs)   // var106
if ord(me) < ord(S) and (rand < 0.1 + 0.9*me.fluxLevel or me.fluxLevel - 0.15 > S.fluxLevel): kinHold = true
if DO_NOT_CONSERVE or !usesAmmo: kinHold = false

// frigate opportunity: 50% per evaluation
if !kinHold and frigReserve and rand > 0.5
   and ((|S.vel| < 150 and crossing < latLimitSlow) or (S.engineDisabled and |S.vel| < 150))
   and (big or !STRIKE) and ((nearGun and !notClosing) or veryNear):
    frigReserve = false; fireOnce = true; score += wt

if USE_LESS_VS_SHIELDS and !shieldFacingUs and (big or !STRIKE): score += 2*wt (+wt if defenceless(S) > 1)

if STRIKE and !DO_NOT_CONSERVE and big and MISSILE and ammo <= 5 and defenceless(S) < travel:
    fireOnce = true                     // one torpedo per volley unless S stays down for the whole flight
if limited and !hold and S.cloak != null and S.hardFluxLevel < 0.9: fireOnce = true
if useIt: fireOnce = false
```

Gate and STRIKE scoring (`:1494-1527`):

```
if useIt or !MISSILE
   or (fireOnce and S.isFrigate and !frigReserve and !hold)
   or (!hold and (crossing <= 50 or doNotAimLike) and (!S.isFighter or ANTI_FTR)):
    if !FIRE_WHEN_INEFFICIENT and shieldFacingUs and <shield-efficiency test>:   // never true for missiles (fluxPerDam 0)
        score -= 2*wt
    elif HEATSEEKER and S.engineDisabled and !useIt: score -= 2*wt
    elif frigReserve: score -= 2*wt
    elif !STRIKE or (big and crossing <= latLimit and d >= 125 + 0.5R):
        if STRIKE: score += wt + 4
        elif overkill and rand < 0.93: score -= wt
    else: score -= 2*wt
else:
    score -= 2*wt                      // held, too fast across, or fighter target without ANTI_FTR
```

Bonuses (`:1529-1565`):

```
// flux / overload bonus for non-kinetic, non-heatseeker missiles vs shielded targets
if MISSILE and (big or !STRIKE) and !KIN and !HEATSEEKER and (!S.isFighter or ANTI_FTR) and S.shield != null
   and (S.fluxLevel > 0.75 or (S.overloadedOrVenting and defenceless(S) > travel + 1))
   and ((nearGun and !notClosing) or veryNear):
    score += 2*wt;  if CONSERVE_FOR_ANTI_ARMOR: score += 4*wt
// kinetic vs a shield facing us
if KIN and shieldFacingUs and (big or !STRIKE) and !S.isFighter and MISSILE and !ANTI_FTR
   and ((S.isFrigate and !frigReserve) or !kinHold):
    score += 2*wt
elif KIN and !useIt and limited: score -= wt
```

### 4.7 Aim time, alternating groups, final checks [V]

`AttackAIModule.java:1567-1690`.

```
// per in-range weapon
err = angleDiff(w.barrel, angle(from, S.loc)) - margin; err = max(0, err)
if LAUNCH_BAY or allDoNotAim: err = 0
turn = w.turnRate > 0 ? err / w.turnRate : (err > 0 ? 3 : 0)
if w.cooldownRemaining > 2: turn += cooldownRemaining
aimTime = max(aimTime, turn)
fluxCost += w.fluxCostToFire; avgProjSpeed over non-hitscan; plan.minRange = min(range*rangeK)
alternating: remember the weapon with the largest marginal score (its fireOnce, doNotAimLike)

// after the loop
if alternating and bestIdx != -1 and !sameId:            // mixed alternating group: fire only the best weapon
    plan.allDoNotAim = best.doNotAimLike; plan.altIndex = bestIdx; fluxCost = best.cost
    if best.HEATSEEKER and !panic: fireDuration = 0.01
    if best.fireOnce: fireDuration = 0.01
    score = best marginal score
else:
    if fireOnce: fireDuration = 0.01                     // any weapon in the group set it
if no weapon had ammo: groupLockout.add(g, 3 + 3*rand)
reject if score <= 0 or fireDuration <= 0
reject if fluxCost > 0 and fluxCost + margin > freeFlux (margin 200, or (maxFlux-cost)/2 if cost+200 > maxFlux)
reject if nInRange == 0
score -= 2 * aimTime
reject if !fluxEfficiencyOK(plan) (§6) or score <= 0
```

---

## 5. Firing the chosen plan (every frame in FIRE) [V]

`AttackAIModule.java:290-422`, in-arc vote `:437-553`.

```
fireStep(dt):
  if plan.target gone / hulk / not visible: wait(0.5 + rand); return
  g = plan.group
  if g == null or (g.firingAtWill and !g.overrideActive): wait(0.5 + rand); return
  me.shipTarget = S
  if S.isPhased and me.fluxLevel > 0.3 and plan.usesFlux: return                 // skip frame
  if flag DELAY_STRIKE_FIRE and plan.hasStrike: return                            // set for chargeUp*0.5 s by two
                                                                                  // system AIs (system/O0OO.java:107,
                                                                                  // system/while.java:135); which systems [?]
  if !fluxEfficiencyOK(plan): wait(0.5 + rand); return
  lockedAim = leadPoint(S, plan.avgProjSpeed)                                     // N lead, see gunnery.md §3
  if aimClock < plan.aimTime: aimClock += dt; return                              // turn first
  if hulk in the line of fire: return                                             // N.java:520-… [?] details
  if plan.ffCapable:                                                              // any MISSILE_FF / PROJECTILE_FF etc.
      if ffDanger(group) > 0.1 or (plan.hasStrike and ffDanger > 0):
          if any weapon's own ffDanger(range + 150 non-beam) > 0.1: return        // N.java:404-510
  if alternating and plan.altIndex != -1: make altIndex the active weapon
  if !groupReady(): return                                                        // in-arc vote below
  if alternating and sameId and rand > 0.97: return
  altTimer -= dt
  if alternating and sameId: if altTimer > 0: return else altTimer = 0.2 + 0.1*rand   // one trigger pull per 0.2-0.3 s
  if plan.fireDuration > 0 and plan.maxShots > 0: command USE_SELECTED_GROUP at mouse target
  plan.fireElapsed += dt                                                          // only counts frames that got here
  if plan.fireElapsed >= plan.fireDuration or ammoAtStart - Σammo >= plan.maxShots:
      groupLockout.add(g, 3 + 3*rand); select()
```

```
groupReady():                                   // String.super(), selected group, weapons with ammo, active one if alternating
  aim = leadPoint(S); ready = 0; notReady = 0
  k = plan.hasStrike ? 0.25 : 1                 // STRIKE groups need tighter aim
  for w:
     from, d as in §4.4 but to the LEAD point
     hp = (hardpoint MISSILE) ? min(0.5R, |slot.loc.y*0.6|) : 0;  arcMul = (hardpoint MISSILE) ? 2 : 1
     m = (k*R + hp) / (2π d) * 360 + extraArcForAI/2
     inArc = withinArc(slot.midArc, slot.arc + m*arcMul, from, aim)
     rng = range; if projectileFadeRange <= 0 and rng > 300: rng -= 0.4R
     if !inArc and plan.allDoNotAim: rng *= 0.9; inArc = true
     if inArc and d <= rng + 0.75R:
        e = max(0, angleDiff(w.barrel, angle(from, aim)) - m); if plan.allDoNotAim: e = 0
        (e > 0 ? notReady : ready) += wA(w)
  return ready > notReady
```

What is **not** re-checked while in FIRE: the hold/conserve decision, the score, target flux/shield state. Once a plan
is chosen the volley goes as soon as the group is aimed (only target validity, autofire toggle, flux-efficiency,
phase, line of fire and aim are re-checked).

Volley length in practice: `fireDuration` 0.01 -> one frame -> one shot per launcher. Unsized groups
(`fireDuration = +INF`: ammo > 20, mixed ids, panic, or no sizing branch matched) hold the trigger until the FIRE
timeout (`3 + aimTime` s) and then re-select **without** a lockout, so they can be picked again at once.

---

## 6. Flux-efficiency gate `fluxEfficiencyOK(plan)` [V]

`AttackAIModule.java:2170-2296`. Applies only to a ship with a shield, not a module, vs a non-fighter target that is
not overloaded/venting and whose shield is on and covers us (`withinArc(S.shield.facing, activeArc, S.loc, me.loc)`);
otherwise true.

```
pers = {reckless -0.2, aggressive -0.1, steady 0, cautious 0.1, timid 0.2}
soft = max(0, me.fluxLevel - me.hardFluxLevel); free = 1 - me.fluxLevel
free -= (Σ fluxCostToFire of energy-using weapons with ammo) / me.maxFlux (/n if alternating)
if free < 0.03: return false                                 // own flux > 0.97 blocks missiles too
targetFill = max(0, 1 - S.freeFlux / max(me.maxFlux, 1))
f = 0.75 + me.fluxLevel + (soft - free) - targetFill + pers;  if soft <= 0: f = max(0, 1 - 10*free)
vote = 0
for w with ammo, !NO_MANUAL_FIRE:
   eff = S.shield.fluxPerDamage * S.shieldDamageTakenMult * shieldMult(w)
   cost = w.fluxPerDam * f;  if USE_LESS_VS_SHIELDS and (ammo < maxAmmo or ammo <= 1): cost = 100
   vote += (!FIRE_WHEN_INEFFICIENT and eff < cost) ? -wS(w) : +wS(w)
return vote >= 0
```

Missiles have `fluxPerDam = 0` (derived stats, `obf/loading/WeaponSpreadsheetLoader.java:404`), so pure missile groups
pass unless own flux > 0.97 or the weapon is `USE_LESS_VS_SHIELDS`.

---

## 7. Answers to the specific questions

| Question | Answer (all [V] unless marked) |
|---|---|
| Range | Candidate if edge distance <= longest manual weapon range; each weapon counts if `dist(mount, S.center) <= range*rangeK + 0.75R` (§4.4); fires when the weighted in-arc vote passes with range `range - 0.4R + 0.75R` to the lead point (§5) |
| Arc | Slot arc + `2R/(2πd)*360` (halved for arc <= 10) for selection; for firing `k*R` (k 0.25 for STRIKE groups) plus hardpoint missile offset; DO_NOT_AIM groups ignore arc (range x0.9) |
| Target flux | > 0.75 gives +2wt (non-kinetic, non-heatseeker); > 0.5 cancels STRIKE holds; flux headroom vs 1.25x volley drives hold (a); `S.freeFlux*4 < dmg` sets kinetic burst 0.5 s |
| Shield down / facing away | Hold (a) needs shield on and within arc+130 of us, or we in its front 120°, or range > 400/500 + R; HE weight x2 when shield not facing; heat seekers need an exposed rear |
| Overloaded / venting | Fire if the missile arrives with >= 1 s of the window left (hold f); bonus if window > travel + 1 s; lockouts cleared when the current target has > 4 s left; in-flight count x0.75 if > 2 s |
| Hull size | STRIKE needs destroyer+ (or panic / USE_VS_FRIGATES / low own HP or CR rolls vs frigates); frigate reserve for ammo <= 10 aimed missiles (50% opportunity); shieldless frigates ~95% hold for non-kinetic |
| Own flux | Only via hold (d) roll, kinHold roll (smaller ship), > 0.97 blocks (§6), `DO_NOT_USE_FLUX` stops all manual fire; autofire-eligible missiles switch path at the autofire threshold |
| Ammo left | `ammo <= conserveAt` (9 x burst default) enables holds; ammo <= 20 enables volley sizing; ammo <= 10 frigate reserve; STRIKE ammo <= 5 fire-once; ammo fraction > hull-based limit -> useIt |
| Time since last volley | Per-group 3-6 s lockout after a finished volley; plus the weapon's own refire; weapons with cooldown > 3 s are not candidates, cooldown > 2 s adds to aimTime (-2 score/s) |
| Salvo / linked | Linked: all launchers fire each trigger frame; duration `shots/RoF/n + 0.01`. Alternating same-id: one pull per 0.2-0.3 s, 3% skip/frame, duration capped 1 s. Mixed alternating: best weapon only |
| Hints | STRIKE (§4.6), USE_VS_FRIGATES (big vs frigates, latLimit 100), DO_NOT_CONSERVE (no holds except overload timing f), GUIDED_POOR (latLimit 10000; side mounts act like DO_NOT_AIM), DO_NOT_AIM (ignores arc and crossing-speed gate, no frigate reserve), CONSERVE_n/ALL (conserveAt), CONSERVE_FOR_ANTI_ARMOR (§4.5 c), HEATSEEKER (§4.5 g), ANTI_FTR, IMPORTANT (+7 wt), USE_LESS_VS_SHIELDS, FIRE_WHEN_INEFFICIENT |

---

## 8. Ammo conservation, in one place [V]

- There is **no "keep the last N" reserve** that is spent only on overloads. Conservation is a per-evaluation hold
  that applies while `ammo <= conserveAt` (default 9 x burst, i.e. from the first shot for every <= 9-ammo launcher),
  plus the ammo-independent 80% shieldless hold (b) and the overload-timing hold (f).
- What releases it: target flux headroom below 1.25x the volley's shield damage, flanking a shield that is down or
  pointed away while within 400-500 + R, target overloaded/venting long enough, STRIKE vs a target whose shield is
  not facing us or whose flux > 0.5, `useIt` (own hull below ~2/3 with full ammo, or panic).
- STRIKE missiles are timed by: target big, crossing speed <= 50 and <= latLimit, not closer than 125 + R/2, tight aim
  (k = 0.25), one torpedo per volley (ammo <= 5) unless the target stays down for the whole flight, 3-6 s lockout.

---

## 9. Per-missile table

Hints, ammo, burst, refire from `data/weapons/weapon_data.csv` (base values; hullmods/skills that add ammo shift the
<= 20 / <= conserveAt / <= 10 / <= 5 thresholds). RoF = `burst / (burstDelay*(burst-1) + chargeup + chargedown)`.
"Path" assumes a pure single-weapon-type group. "Sized" = volley sizing of §4.3 at full ammo. "DNA-like" = arc and
crossing-speed gates ignored (§4.4) for a pure group.

| Weapon (id) | Hints | Ammo | Dmg type, dmg | Burst, RoF/s | conserveAt | Path | Sized | DNA-like | Main gates |
|---|---|---|---|---|---|---|---|---|---|
| Harpoon (`harpoon`) | DO_NOT_AIM | 3 | HE 750 | 1, 1.0 | 9 | manual | yes | yes | holds a,b,d,e,f; +2wt bonus at S flux > 0.75 / long overload |
| Harpoon Double (`harpoon_single`) | DO_NOT_AIM | 2 | HE 750 | 1, 0.1 | 9 | manual | yes | yes | as Harpoon |
| Harpoon Pod (`harpoonpod`) | DO_NOT_AIM | 12 | HE 750 | 4, 0.44 | 36 | manual | yes | yes | as Harpoon |
| Hammer (`hammer`) | STRIKE | 2 | HE 1500 | 1, 1.0 | 9 | manual (STRIKE) | yes | no | STRIKE rules; crossing <= 50; frigate reserve; fire-once |
| Hammer Single (`hammer_single`) | STRIKE | 1 | HE 1500 | 1, 1.0 | 9 | manual | yes | no | as Hammer |
| Hammer Barrage (`hammerrack`) | STRIKE | 20 | HE 1500 | 4, 0.73 | 36 | manual | yes (<= 20) | no | as Hammer, fire-once only at ammo <= 5 |
| Jackhammer (`jackhammer`) | STRIKE | 6 | HE 1500 | 3, 0.30 | 27 | manual | yes | no | as Hammer, fire-once at ammo <= 5 |
| Reaper (`reaper`) | STRIKE | 1 | HE 4000 | 1, 0.2 | 9 | manual | yes | no | as Hammer |
| Typhoon (`typhoon`) | STRIKE | 6 | HE 4000 | 1, 0.067 | 9 | manual | yes | no | as Hammer |
| Cyclone (`cyclone`) | STRIKE | 14 | HE 4000 | 2, 0.13 | 18 | manual | yes | no | as Hammer |
| Atropos (`atropos`, `atropos_single`) | GUIDED_POOR | 2 / 1 | HE 1000 | 1, 1.0 | 9 | manual | yes | only if side-mounted | Harpoon holds + crossing <= 50 + frigate reserve (not STRIKE in this build) |
| Sabot (`sabot`) | GUIDED_POOR | 3 | KIN 100 | 1, 1.0 | 9 | manual | yes | only if side-mounted | needs shield facing us (+2wt) else -wt; kinHold; hold b,e,f; frigate reserve |
| Sabot Double / Pod | GUIDED_POOR | 2 / 12 | KIN 100 | 1, 0.1 / 2, 0.22 | 9 / 18 | manual | yes | side only | as Sabot |
| Locust (`locust`) | ANTI_FTR, DO_NOT_AIM, DO_NOT_CONSERVE | 600 | FRAG 200 | 30, 3.8 | — | manual | no (until <= 20) | yes | only hold f (overload timing); FRAG x0.25 vs facing shield; holds trigger until FIRE timeout |
| Swarmer (`swarmer`) | ANTI_FTR, DO_NOT_AIM, DO_NOT_CONSERVE | 80 | HE 100 | 4, 0.71 | — | manual | no | yes | only hold f |
| Salamander (`heatseeker`, `salamanderpod`) | DO_NOT_AIM, HEATSEEKER | unlimited | FRAG 100 | 1, 0.04 / 2, 0.08 | — | manual | no | yes | hold g: fires (67%/eval) only vs exposed rear; -2wt vs engine-disabled |
| Pilum (`pilum`) | DO_NOT_AIM, CONSERVE_1 | 30 (+0.1/s) | FRAG 500 | 3, 0.19 | 3 | manual | no (until <= 20) | yes | hold b (80% vs shieldless) any ammo; a,d,e only at ammo <= 3 |
| Pilum Catapult (`pilum_large`) | DO_NOT_AIM, DO_NOT_CONSERVE | 30 (+0.33/s) | FRAG 500 | 6, 0.6 | — | manual | no | yes | only hold f |
| Annihilator (`annihilator`) | CONSERVE_1 | 50 | HE 200 | 5, 0.86 | 5 | **autofire-eligible** (ammo > 20): autofire when own flux > thr, manual otherwise; manual only at <= 20 | no (until <= 20) | no | manual: hold b any ammo; a,d,e at ammo <= 5; crossing <= 50 |
| Annihilator Pod (`annihilatorpod`) | (none) | 100 | HE 200 | 1, 2.0 | 9 | autofire-eligible (as above) | no | no | as Annihilator, holds at ammo <= 9 |
| Breach (`breach`, `breachpod`) | DO_NOT_AIM, CONSERVE_ALL, CONSERVE_FOR_ANTI_ARMOR, … | 15 / 50 | HE 150 | 3, 0.3 / 5, 0.5 | all | manual | yes / no | yes | anti-armor hold c plus a,e,f (CONSERVE_ALL: always limited); no b/d; +6wt at S flux > 0.75 |
| Gorgon (`gorgon`, `gorgonpod`) | DO_NOT_AIM | 4 / 16 | ENERGY 800 | 1, 0.25 / 2, 0.2 | 9 / 18 | manual | yes | yes | as Harpoon |
| Hydra (`hydra`) | DO_NOT_AIM, CONSERVE_5 | 15 | ENERGY 1500 | 1, 0.1 | 5 | manual | yes | yes | hold b any ammo; a,d,e only at ammo <= 5 |
| Hurricane (`hurricane`) | DO_NOT_AIM, CONSERVE_ALL | 10 | HE 500 | 1, 0.067 | all | manual | yes | yes | as Harpoon |
| Squall (`squall`) | DO_NOT_AIM, CONSERVE_3, STRIKE, USE_VS_FRIGATES, MISSILE_SPREAD | 160 | KIN 100 | 20, 1.03 | 60 | manual | no | yes | STRIKE vs frigates allowed (latLimit 10000 as DNA-like); kinetic rules at ammo <= 60 |
| Dragonfire (`dragon`, `dragonpod`) | DO_NOT_AIM, STRIKE | 2 / 5 | ENERGY 4000 | 1, 0.1 / 1, 0.067 | 9 | manual | yes | yes | STRIKE rules (crossing gate skipped by DNA) |

Holds key: a = shield can soak 1.25x volley, b = shieldless 80%, c = anti-armor, d = shieldless frigate ~95%,
e = phase target, f = overload/vent timing, g = heat seeker rear exposure (§4.5).

---

## 10. Likely causes of the sim's over-fire (inferred, for checking in traces) [I]

- **Harpoon 10-20x, Atropos, Gorgon**: hold (a) blocks them vs every shielded target that still has flux headroom
  unless the shooter flanks a lowered shield within ~400-500 + R. Our sim likely fires them on range alone.
- **Hammer 17x / Reaper 2.5x**: STRIKE needs destroyer+, crossing speed <= 50 su/s (target nearly stationary or
  moving straight at/away from us), >= 125 + R/2 away, a 0.25R aim cone, and fires **one** torpedo per volley,
  then a 3-6 s group lockout.
- **Locust 9x**: this code has almost no hold for Locust; its rate in vanilla is set by being the single selected
  group, the ~1 s re-pick cadence, the FIRE timeout (3 s + aimTime with a 3 s burst), weapons with cooldown > 3 s not
  being candidates, and target range checked from the mount to the target centre (`range - 0.4R + 0.75R`). Check
  how long Locust ships actually sit within 1400 of a target and whether another manual group outranks it.
- No manual missile fire while `DO_NOT_USE_FLUX` is set (backing off to vent).

---

## 11. Not decoded / not verified [?]

- `N.Ò00000(Missile, Ship)` (ETA used to exclude passing missiles from the in-flight count).
- Hulk line-of-fire test `N.java:520-…` beyond its profiler label ("ship hulks in the way").
- Which ship systems set `DELAY_STRIKE_FIRE` (`system/O0OO.java:107`, `system/while.java:135`).
- Exact weapon-group fire mechanics for `USE_SELECTED_GROUP` (linked vs alternating sequencing inside
  `WeaponGroup`); whether a selected group also autofires.
- Armor evaluator `getArmorEvaluator().o00000(angle, 90)` meaning (assumed: armor over a 90° sector).
- Switch-table maps (`øO0000()`, `OO0000()`) assumed Eclipse declaration order; consistent with every use.
- Lead point / aim smoothing timers (`Oo0000`, `õo0000`, `interface.super` at `:163-185`): see `gunnery.md` §3.
