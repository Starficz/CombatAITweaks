# CAT Mobility `t > 0` Rollout Plan (Handoff)

## 1. Problem Statement & Measured Baseline

Baseline run: `20261122-140417-p6-v35-guided-poor-fix` (6 seeds: `1, 2, 4, 5, 6, 8`, `1,077` snapshots, `11,022` CAT / `7,841` enemy ship-snapshots, replayed via `tools/replay.ps1` + `tools/ab_sum.py` **prior** to Bug #1 fix).

### `+10 s` Weighted Totals (`ab_sum.py`)
| Model | Group | `n` | Pos err | Near bias / abs | Flux bias / abs | Hull `f/r` (abs) | Armor `f/r` (abs) | Raw `f/r` (abs) | New-ovl wrong | Fire sim/real |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| `v3plan` | CAT all | 11,022 | 472 | `+14` / 319 | `-0.01` / 0.10 | 19/30 (41) | 13/37 (37) | 706/783 (575) | 1.2% | 1.03 |
| `v3plan` | vanilla (enemy) | 7,841 | 603 | `+9` / 324 | `-0.03` / 0.14 | 232/179 (190) | 72/137 (111) | 1956/1731 (1159) | 3.4% | — |
| `v3plan` | own-vanilla | 909 | 636 | `-52` / 395 | `-0.02` / 0.13 | 54/52 (51) | — (46) | — (388) | 0.4% | — |
| `v-oracle-all` | CAT all | 11,022 | 7 | `+0` / 5 | `+0.03` / 0.09 | 22/30 (37) | 12/37 (34) | 713/783 (416) | 2.0% | 0.93 |
| `v-oracle-all` | vanilla (enemy) | 7,841 | 8 | `+0` / 6 | `-0.06` / 0.10 | 163/179 (118) | 58/137 (106) | 1582/1731 (767) | 2.6% | — |

- `v3plan` dealt audit (`+10 s`, `n = 11,111`): `plan = 814` vs `real = 798` (`mean abs = 650`).

### System Uses Within 10 s (`v3plan`, Pre-Bug-#1 Fix)
Enemy (`own 1`) runs continuous reactive `mobilityAI` / `displacerAI` throughout the 10 s sim and matches live play well; CAT (`own 0 CAT`) is drastically under-predicted:

| System | CAT sim / real (`n`, abs err) | Enemy sim / real (`n`, abs err) |
|---|---|---|
| `maneuveringjets` | `0.10` / `0.84` (`n=1445`, abs `0.76`) | `0.63` / `0.70` (`n=890`, abs `0.34`) |
| `plasmajets` | `0.02` / `0.98` (`n=317`, abs `0.96`) | `0.82` / `0.87` (`n=223`, abs `0.16`) |
| `microburn` | `0.01` / `0.49` (`n=628`, abs `0.49`) | `0.48` / `0.40` (`n=526`, abs `0.29`) |
| `burndrive` | `0.01` / `0.20` (`n=1242`, abs `0.21`) | `0.13` / `0.10` (`n=880`, abs `0.14`) |
| `displacer` | `0.69` / `1.41` (`n=178`, abs `1.30`) | `1.46` / `1.62` (`n=99`, abs `0.59`) |
| `displacer_degraded` | `0.42` / `0.92` (`n=109`, abs `0.70`) | `1.50` / `1.83` (`n=6`, abs `0.33`) |

- Trace check (`seed5`): `FrameAI.mobilitySearch` **is** enforcing `SysSearch` (`sys=u` / `sys=t...` in trace `"v3"` strings).
- **Bug #1 already fixed & unit-tested:** `Search.planSim()` (`Search.kt:1432`) previously called `publishedPlan(snap, ...)` without `sysOverride = sysOrdersOut`, dropping all `t = 0` `SysAction.USE` / `STOP` orders (only `TURN_AND_BURN` in `carriedSys` survived). Passing `sysOverride = sysOrdersOut` fixes `planSim` scoring of `t = 0` decisions, but leaves the `t > 0` rollout silence untouched.

---

## 2. Root Cause of the Remaining `t > 0` Gap (`catMobility >= 2`)

Relevant code paths:
- `src/org/starficz/combataitweaks/sim/VanillaSim.kt` (~L1491-1522): under `catMobMode >= 2f`, `catMobilityOrder` / `catDisplacerOrder` execute a one-shot `t = 0` `SysOrder` (`sysOrderFired[a.index] = true`). After that, reactive `catMobility` / `catDisplacer` **only** runs when `futureRetreat` is true (`SystemTuning.sysFutureRetreat != 0f && retreating && retreatAtOf[a.index] >= Tuning.retreatNow && time >= retreatAtOf[a.index]`).
- `src/org/starficz/combataitweaks/sim/vanilla/SystemsAI.kt` (~L1475-1575): `catMobility`, `catMobilityOrder`, `catDisplacerOrder`.
- `src/org/starficz/combataitweaks/plan/CatMobility.kt`: reactive policy `decideJets`, `decideMicroburn`, `decideBurn`, `decideDisplacer`.
- `src/org/starficz/combataitweaks/plan/SysSearch.kt`, `src/org/starficz/combataitweaks/plan/Search.kt` (`sysPicks`, `sysPlansFor`, `keepSys`, `planSim`).
- `src/org/starficz/combataitweaks/config/SystemTuning.kt`: all mobility & active-search knobs.

Four structural causes make CAT ships under-use mobility in 10 s rollouts:
1. **Short cooldown at `t = 0`:** A ship with e.g. `0.2 s` cooldown left cannot fire at `t = 0`, receives no `SysOrder`, and is simulated with **0 activations** across all 10 s (except future-retreat escapes).
2. **Repeat cycles:** A ship approved for `USE` at `t = 0` (e.g. `plasmajets`, 4 s active + 4 s cooldown) fires once (`sysOrderFired = true`) and never activates its second cycle around `t = 8 s`.
3. **Budgeted allies (`sysSearchSims = 3`):** Allies not packed into this snapshot's 3 counterfactual sims are tested and approved ~0.1–0.5 s later in live play, yet the current snapshot models them as zero-mobility bricks for 10 s.
4. **Non-search replay models (`vanilla`, `v-oracle-all`):** Snapshots recorded with `catMobility = 2.0` still enter `catMobMode >= 2f` with `policy.sysOrder == null`, producing `0.00` CAT system uses in replay.

---

## 3. Core Invariant ("No Procrastination") & Design Options

### Core Invariant
In `SysSearch`'s counterfactual comparison (`base` plan with `HOLD` vs `cand` sim with `USE`/`TURN_AND_BURN` at `t = 0`), a tested ship on `HOLD` **must not immediately auto-fire reactively at `t = 0.05..freeze`**. Otherwise `base` and `cand` converge to nearly identical futures ("procrastination") and `SysSearch` stops approving `t = 0` `USE` orders.

Existing guard tests in `test/org/starficz/combataitweaks/sim/SysSearchTests.kt`:
- `testDisplacerSingleShot` (40 steps = 2.0 s)
- `testFutureRetreatMicroburnNoProcrastinate` (100 steps = 5.0 s; asserts `HOLD` at `t = 0` while already retreating never auto-fires Microburn later in that 5 s sim)
- `testFutureRetreatDisplacer` (retains single saved charge until `retreatAt = 1.5 s`)

### Recommended Design — Option A: Freeze Window + Per-Ship Override Lock + Reactive `t > 0` Rollout
1. **Add knob(s) in `SystemTuning.kt`** (NEVER `Tuning.kt`; see constraints below):
   - e.g. `sysRolloutAfter` (default e.g. `1.5f`–`2.0f` s; negative/disabled value restores `futureRetreat`-only behaviour for clean A/B).
2. **Prevent procrastination cleanly:**
   - Option A1 (global freeze): Only allow reactive `catMobility` / `catDisplacer` when `(futureRetreat || (sysRolloutAfter >= 0f && time >= sysRolloutAfter))`. Note: check whether `t = 1.5s` or `2.0s` still allows `HOLD` vs `USE` separation (e.g., `base` misses 1.5–2.0 s of speed/positioning/escape), and check interaction with `testDisplacerSingleShot` (2 s) and `testFutureRetreatMicroburnNoProcrastinate` (5 s).
   - Option A2 (explicit `HOLD` lock for tested ships — cleaner invariant): Carry `sysHoldFrozen: Set<String>` (or `sysRolloutAfter` + `sysOverride` keys) in `Policy` / `CatPolicy`. When `SysSearch` tests `base` vs `cand`, ships already retreating at `t = 0` or explicitly tested with `HOLD` stay frozen against reactive auto-fire (or frozen until `sysRolloutAfter`), while cooldown-gated ships, second cycles after firing at `t = 0`, and untested allies run reactive `CatMobility` once `time >= sysRolloutAfter` (or even earlier if cooldown-bound / second-cycle). Verify both advancing charge conservation and retreat escape behavior.
3. **Preserve charge reserves during reactive `t > 0` rollout:**
   - Inspect `CatMobility.kt` (`decideMicroburn`, `decideDisplacer`, `decideBurn`) to confirm reactive advancing (`retreating == false`) does not spend the final reserved charge needed for future retreat (`testFutureRetreatDisplacer`).
4. **Replay consistency (`v-oracle-all` / `vanilla`):**
   - If using `t >= sysRolloutAfter` in `VanillaSim`, `v-oracle-all` / `vanilla` automatically gain post-freeze `CatMobility` uses too; optionally decide whether zero-`sysOrders` policies should run `CatMobility` from `t = 0` or after `sysRolloutAfter`.

### Fallback Design — Option B: System-Class Split
If enabling reactive `t > 0` for all mobility systems causes over-spending of finite charges or destabilizes `SysSearch` verdicts for burst/hop systems:
- Allow reactive `t >= sysRolloutAfter` rollout for charge-free / rapid-cooldown steering systems (`JETS`, `PLASMA_JETS`) and unlimited-charge toggles (`BURN` when `regeneration > 0` / cooldown-only), while keeping charge-limited `MICROBURN` and `DISPLACER` either `futureRetreat`-only or `fullCharges`-only when advancing.

---

## 4. Step-by-Step Execution & Verification Plan

1. **Measure post-Bug-#1 baseline (do this first!):**
   Re-run 6-seed replay (`v3plan,vanilla,v-oracle-all`) on `C:\Users\starf\AppData\Local\starsector-smoke\work\combataitweaks\tune-runs\20261122-140417-p6-v35-guided-poor-fix\traces` + `tools/ab_sum.py` so `v3plan` reflects the `planSim` `sysOverride = sysOrdersOut` fix cleanly before designing/tuning #2.
2. **Inspect the relevant files:**
   - `src/org/starficz/combataitweaks/plan/CatMobility.kt` (`decideJets`, `decideMicroburn`, `decideBurn`, `decideDisplacer`)
   - `src/org/starficz/combataitweaks/plan/Policy.kt` (`CatPolicy`, `Plan`, `SysOrder`, `SysAction`)
   - `src/org/starficz/combataitweaks/plan/Search.kt` (`sysPicks`, `sysPlansFor`, `keepSys`, `planSim`)
   - `src/org/starficz/combataitweaks/plan/SysSearch.kt`
   - `src/org/starficz/combataitweaks/sim/VanillaSim.kt` (~L1485-1535)
   - `src/org/starficz/combataitweaks/sim/vanilla/SystemsAI.kt` (~L1475-1575)
3. **Implement Option A (with A/B knob in `SystemTuning.kt`)**:
   Ensure `t = 0` `SysSearch` counterfactual separation holds while modeling post-freeze / 2nd-cycle / ally mobility rollouts accurately.
4. **Update / add unit tests in `test/org/starficz/combataitweaks/sim/SysSearchTests.kt`:**
   - No procrastination within freeze / tested-HOLD invariant still passes.
   - Multi-cycle / post-cooldown / untested-ally systems fire at `t >= freeze`.
   - Retreat charge reserve still holds while advancing before `retreatAt`.
   - `SysSearch` end-to-end approval (`USE` / `TURN_AND_BURN` / `STOP`) still approves beneficial uses.
5. **Verify:**
   - Unit tests + constant check + JVM method size guard:
     ```powershell
     powershell -NoProfile -ExecutionPolicy Bypass -File CombatAITweaks\test\run-unit-tests.ps1
     ```
     Must exit `0` (`CONSTANTS: ok`, `METHOD SIZES: ok` <= 6000 bytes).
   - 6-seed offline replay (`REPLAY_MODELS=v3plan,v-oracle-all`) on `20261122-140417-p6-v35-guided-poor-fix\traces` + `ab_sum.py`: check that CAT system uses move substantially closer to real (`maneuveringjets`, `plasmajets`, `microburn`, `burndrive`, `displacer`), `pos err` / `nearest abs` / `flux abs` / `raw abs` hold or improve, and `SysSearch` stats stay healthy.
   - Full mod JAR build:
     ```powershell
     powershell -NoProfile -ExecutionPolicy Bypass -File CombatAITweaks\native-smoke\live\build-jar.ps1 -OutJar "C:\Users\starf\AppData\Local\Temp\cat-verify.jar"
     ```
   - 6-seed live tune (run from `CombatAITweaks`):
     ```bash
     python tools/tune_run.py run --seeds 1,2,4,5,6,8 --modes cat --seconds 600 --label p6-v35-mob-rollout --trace
     ```

---

## 5. Constraints & Pitfalls (`GEMINI.md`)

- **Method bytecode cap (`<= 6000` bytes):** `Tuning.<clinit>` is ~5575 bytes — **register all new knobs in `config/SystemTuning.kt`, never `Tuning.kt`**. Keep every method in `sim/`, `config/`, `plan/` `<= 6000` bytes.
- **Purity & isolation:** Zero Starsector API imports in `sim/`, `config/`, `plan/`; zero behaviour numeric literals in `plan/`, `frame/`, `planner/`.
- **Do not touch:** Never modify `ReflectionUtils.kt`, never run `javap`, never commit or push without explicit user approval.
- **Separate follow-ups observed in the same error report (out of scope here):** `fortressshield` is over-predicted on both sides (`2.00` vs `0.52` CAT / `0.18` enemy), and armor loss is under-predicted ~3× even on `v-oracle-all` (`12/37` CAT, `58/137` enemy).
