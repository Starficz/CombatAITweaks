# Ship systems: where each number comes from (audit, 2026-11-19)

Why: many modded systems reuse a vanilla AI type (so they get vanilla's system AI) with their own stats, cooldown,
ranges and stats script. Every number the sim uses for a system must come from that ship's actual system: its spec
(ShipSystemSpecAPI / ShipSystemAPI, including `getSpecJson()` for the `.system` file), its stats script, or its live
stat changes, except thresholds that are part of the shared vanilla AI class (those stay constants).

## Already right
The clocks are captured live through ShipSystemAPI (MotionCapture.kt:236-297, SystemCapture.kt:225-257,
DamageCapture.kt:248-301): in / active / out / cooldown, charges, regen, flux per use and per second. Vanilla values in
DisplacerSystem.kt, SupportSystems.kt:105-116 and FortressShield.kt are fallbacks for older snapshots only. AI-internal
thresholds (flux 0.75 / 0.85 / 0.95, look-ahead 3x, 2,200, 1,500, the damper's `_omega` test, the flare AI's
`id.contains("active")`, the interdictor's 1,000 in OoOo.java:84) are part of the AI classes: fine.

## To fix (effect magnitudes, ranges, restrictions), most common modded patterns first
1. **Restriction flags from the spec** (damper, fortress, EMP, burn drive): `isShieldAllowed`, `isVentingAllowed`,
   `isFiringAllowed`, `isTurningAllowed`, `isStrafeAllowed`, `isAccelerateAllowed`, `generatesHardFlux`,
   `isVulnerableChargeup` / `isVulnerableChargedown` (displacer / teleporter phasing). Now hard-coded:
   MobilitySystems.kt:118, :124-126 (also an `id == "combat_burn"` test), SystemsAI.kt damper `true, true, !omega`,
   FortressShield no-firing / hard flux, EMP no-firing, DisplacerSystem.kt:184 `if (teleporter)`.
2. **EMP emitter**: range 500 hard-coded (SystemsAI.kt:607, 624, 668, 682) -> `spec.getRange(stats)` (already captured
   as SystemInfo.range); IN 0.5 / ACTIVE 4 / DO_NOT_VENT 5 s (:647-651) -> the captured charge-up / active /
   charge-down (SystemThreat keeps only `cycle`: carry the three).
3. **Reload systems**: fast missile racks (SupportSystemsAI.kt:296, 307, 309) and forge vats (:335, 341) ->
   `spec.getMinFractionToReload()`, `spec.getWeaponTypes()`, `spec.isReloadBaseAmmoAmountOnly()`; the weapon-boost AI's
   weapon set -> `spec.getWeaponTypes()` (R.java:85). Fast racks' AI interval is 0.5-1 s (F.java), the sim uses
   0.25-0.5 s.
4. **One learner for defence and time effects at full effect** (generalise EngineEffects / SystemProfiles.learn):
   MutableShipStats modifiers under "<id> effect" at effect level 1: hull / armor / shield damage taken (damper x0.33 /
   x0.5 by size, SystemsAI.kt:446, 458, 464 — today damper_omega frigates get 0.33, real 0.5; fortress shield 0.9 cut,
   FortressShield.kt:53), shield upkeep (fortress x0, :249), time mult (temporal shell x3 and its ramp factors,
   DisplacerSystem.kt:77-94; phase cloaks with custom scripts). `captureDefenseSystem` already reads these live when the
   system is on at the snapshot; the damper's CSV profile is loaded but unused.
5. **Flares and canister flak** from `spec.weaponId` -> weapon spec (`burstSize`, `maxRange`) and its projectile /
   missile spec (`maxFlightTime`, `behaviorJSON` effectChance / effectRange, bomblet damage). Now: `FlareSpec.of(id)`
   with flarelauncher's 10 / 0.1 / 400 / 4 for modded systems; flak 200 / 1 s / 5 / 200 HE / 40 hard-coded
   (SupportSystemsAI.kt:240-271).
6. **Mine strike** range via its AI info provider (`MineStrikeStatsAIInfoProvider.getMineRange(ship)`, `getFuseTime()`;
   now 1,000 at MotionCapture.kt:294); its mine (2,000 HE, radius 175, hp 500, :393, 424) is inside the script: learn
   from the first live mine the ship lays. **Drone strike** reuse after 0.25 s (VanillaSim.kt:930) -> in + active + out
   + cooldown; its damage = the threatDamage hint -> the script's weapon (DroneStrikeStats weapon id).
7. **Disruptor / entropy amplifier**: call the vanilla statics the AIs call (`AcausalDisruptorStats.getMaxRange(ship)`,
   `EntropyAmplifierStats.getMaxRange(ship)`) instead of 500 / 1,500 copies; overload 1 s (SystemsAI.kt:718) ->
   `AcausalDisruptorStats.DISRUPTION_DUR`; damage x1.3 (DisplacerSystem.kt:50) -> `EntropyAmplifierStats.DAM_MULT`;
   custom scripts: measure the target's overload / damage-taken modifier, reflection last.
8. **Recognition**: lidar by `aiType == "LIDAR_ARRAY"`, not `id == "lidararray"` (FireControl.kt:420: a real bug for
   modded lidars); microburn's post-boost (MobilitySystems.kt:166, 225) and the burn-drive fallbacks by
   `statsScriptClassName`, or learn the OUT effect. Displacer `getRandomRange()` (fixed 750 at SystemsAI.kt:1343; the AI
   uses max(750, randomRange + 250), B.java:101-155). Targeting feed +50 % (Fighters.kt:954) -> learn the fighters'
   weapon-damage modifier or `TargetingFeedStats.DAMAGE_INCREASE_PERCENT`. Phase speed 0.33 + 0.67 x (1 - hard / 0.5)
   (VentShields.kt:554, 1091) -> the dynamic stat PHASE_CLOAK_FLUX_LEVEL_FOR_MIN_SPEED_MOD on base 0.5 and
   `PhaseCloakStats.MIN_SPEED_MULT`. Mobility dash speed: the burn AI applies the stats script to fresh hull-spec stats
   (A.java:75-80, ifsuper.java:70-75): use the learned mods on `hullSpec.engineSpec.maxSpeed`.

## API
ShipSystemSpecAPI has `getSpecJson()` (the parsed `.system` JSON, custom keys included), timing / charges / flux
getters, `getRange(stats)`, `getRandomRange`, `getWeaponId`, `getWeaponTypes`, `getMinFractionToReload`,
`isReloadBaseAmmoAmountOnly`, EMP `getDamage` / `getEmpDamage` / `getDamageType`, drone getters, every restriction flag,
vulnerable charge-up / down, `getStatsScript`, `getStatsScriptClassName`, `getAIHints2`. ShipSystemAPI: live durations,
ammo, regen, progress, `getScript()`; AI info providers for drone strike and mine strike. Not in the API: `aiType` (read
via obf `getAiType()` or the JSON) and stats-script magnitudes (vanilla keeps them as public statics; a mod reusing the
vanilla AI type often reuses the vanilla stats script: check `statsScriptClassName`; for custom scripts measure the
MutableShipStats modifiers under "<id> effect" at level 1, reflection on statics last). Applying a stats script to
throwaway stats (the burn AI's trick) needs the obf `create(hullSpec)` via reflection or PatchLib.
