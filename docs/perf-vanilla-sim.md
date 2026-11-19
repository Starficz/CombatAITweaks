# Vanilla sim forecast: performance pass (2026-11-17)

The commit plan with `fleetVanilla=1` runs `VanillaSim` several times per batch (search rounds, doom checks, the
final run, vent checks) on worker threads. This pass made each run about 1.5-2x cheaper. Results are unchanged:
replay outputs are byte-identical and the unit tests pass.

## How it was measured

- **Benchmark.** A scratch harness (not committed) loads the snapshots of 3 trace folders (seed1, seed2 and seed6 of
  `tune-runs/20261117-103403-n31-pd-firecount`, 303 snapshots). Per snapshot it runs:
  - `VanillaSim(s).run()`, the replay way, which builds a `World` per run;
  - `VanillaSim(s, world = w).fleet()`, the commit plan's way, with one `World` per batch;
  - a one-ship, enemies-only `fleet(setOf(cat))`, like a doom or vent check.

  It records thread CPU time. Six game instances were running on the machine at the same time, so the first rep is
  noisy; the averages below come from reps 1 to 3.
- **Profiles.** JFR (`jdk.ExecutionSample` at 2 ms), aggregated per method.
- **Replay timing.** `tools/replay/Replay.kt` now prints one line per model to **stderr** (stdout stays comparable):
  `timing <model>: N ms cpu, N ms wall in run, N ms cpu per snapshot`.

## What was slow (baseline profile, share of samples)

| Where | Share |
|---|---|
| `VanillaSim.run` in total | 91% |
| `World.fleet` (CAT ships' paths, rebuilt every run) | 42% (46% of the sim) |
| `RetreatField.heading` (backing-off ships, every step) | 35% |
| `RetreatField.value`, self time | 29% |
| `Volley` / `Gunnery` | 9% |
| `MissileSim` (step-wise) | 5% |
| VanillaSim's per-step `HashMap` lookups (`agentById`, `missiles`, `g.index`, `consumed`…) | about 5% |
| `asin` in `Volley.fits` and `Gunnery` | 3% |

The main cost was `RetreatField.value`. It recomputed each enemy's nearest covering ally (an O(enemies x allies)
loop) for every one of the 16 headings tried. That inner loop doesn't depend on the heading.

## What changed (all exact: same float operations in the same order, or provably the same result)

1. **`sim/Field.kt` (`RetreatField`).** This is the same function the live retreat uses (`MoveController`), so the
   game's own retreat steering gets faster too.
   - **Cover distances once per call.** `heading` works out each enemy's nearest-covering-ally distance once
     (`coverDistances`), not once per heading. The public `value()` keeps its signature and result.
   - **No `value()` for blocked headings.** A blocked direction is ranked by its overlap alone, so its value is
     computed only when it becomes the best so far (the only case where the code stores it).
   - **No sqrt for far enemies.** `value` skips the sqrt for an enemy beyond 1.01 x max(its reach + radii, 4000,
     cover distance + 300). Every term is then at its limit: out of reach, fully covered, tie pull capped. The sums
     are added in the same order. The 1% margin covers float rounding.
   - **`overlap` skips the sqrt** when the squared distance is at least 1.01 x keep².
   - **Headings precomputed.** The 16 heading unit vectors are a static table (the same `cos`/`sin` values).
2. **`sim/World.kt` (`World.fleet`).** Each mover's schedule, plan, target array and nearest array are looked up once
   per run, not by id every step.
3. **`sim/VanillaSim.kt` (`run`).**
   - **Per-run lookup tables.** Per-step `HashMap` lookups became arrays built once per run: each sink's agent,
     missile sim, queue and consumed counters (`IntArray`, no boxing), each gun's agent and fighter, CAT ships'
     paths and targets, and the oracle paths.
   - **Target index without a map.** A gun's target index is looked up by agent index, not through the `g.index`
     map (CAT targets still use the map).
   - **PD missile hold.** It gathers the live missiles flying at each side once per step, then takes one min over
     squared distances and one sqrt per PD gun. This replaces looping over every `MissileSim` with an `agentById`
     lookup and a sqrt per flight.
   - **Fighters' nearest enemy.** `flyFighter` finds it with a loop instead of `filter{}.minByOrNull{}`. Ties keep
     the first, like `minByOrNull`.
4. **`sim/Missiles.kt`.** `nearestLive` takes one sqrt of the minimum squared distance. New `liveTo` hands out the
   live flight positions.
5. **`sim/Autofire.kt` (`Volley.fits`).** No `asin` when the bearing is already inside the weapon's arc. The target's
   angular radius is >= 0 then, so it can't change the answer.
6. **`predictor/PredictorManager.kt`.** On batches that also take a trace snapshot, the snapshot reuses the vanilla
   input's `captureMissingDefenses` and `captureVanilla` results from the same frame. They used to be captured twice
   on the main thread. This only affects traced games.

## Before / after (thread CPU, 303 snapshots)

Six games and another agent's replays were sharing the CPU, and SMT contention inflates CPU time. The fair
comparison is an interleaved A/B run (base, new, base, new; 2 reps each, averaged):

| Run | Before | After | Speedup |
|---|---|---|---|
| Replay-style run (World per run), per snapshot | 18.9 ms | 12.8 ms | 1.5x |
| Commit-plan run, shared World (303 runs) | 5.52 s | 3.73 s | 1.5x |
| One-ship enemies-only check (303 runs) | 4.51 s | 2.82 s | 1.6x |
| Wall time of the whole benchmark rep | 16.4 s | 11.1 s | 1.5x |

Earlier sequential runs at a different load measured 26.5 ms against 11.9 ms per run (2.2x). Expect 1.5-2x
depending on how many ships back off; the retreat field is where most of the gain is.

In the profile, `World.fleet` went from 46% of the sim to about 30%, and `RetreatField.heading` from 39% to about 22%.

## Verification

- **Replay.** `REPLAY_MODELS=vanilla,current` over all 7 seed folders, before and after: stdout is byte-identical
  (`fc`: no differences). The benchmark checksum (sum of final positions, hull and flux) is identical across every
  build.
  The verified build came before another agent's concurrent `FireDiscipline` change in `Autofire.kt` (missiles on an
  inverted threshold), which deliberately changes results. Builds after it won't match the old baseline.
- **Unit tests.** `test\run-unit-tests.ps1`: 472 ok, 0 failed.
- **Mod build.** `native-smoke\live\build-jar.ps1 -OutJar $env:TEMP\perf.jar` builds.

## Further gains not made (estimates against the new total)

- **`World.fleet` per run (~30%).** It is rebuilt for every forecast in a batch even though only schedules differ.
  It is a coupled sim (the retreat field reads everyone's positions), so it can't simply be reused. Two options:
  - Cache it by schedule map: exact; it helps only when a batch repeats a schedule set (for example the final run
    against the last round), so a few percent.
  - Skip non-CAT movers whose paths VanillaSim ignores: not exact, because CAT ships' paths depend on them.
- **`RetreatField.heading` (~22%).** Still about 16 x (enemies + all ships) work per backing-off ship per step. Two
  options:
  - Prune ships far from `self` once per call in `overlap` (exact with a margin): about 5%.
  - Re-pick the heading every 2 steps: behaviour change, not done.
- **`Volley.retarget` / `fits` (~3%).** `angleOf` and the distance to a target are recomputed for every weapon. They
  could be cached per target per retarget (exact): about 1-2%.
- **`Gunnery.step` `asin` (~2%).** It is per weapon per step; it could be cached per (target, step) for weapons
  sharing a mount distance. Small.
- **Per-hit allocation.** `aim` (an `IdentityHashMap` with a `FloatArray` per projectile hit), the `rawBy` boxing,
  `landedBy.getOrPut`, and the per-agent lambda in `Stepper.step`. About 2-3% combined, plus less GC.
- **Per-run setup.** `snap.fullInputs()` map merge, `Agent`/`MissileSim`/`PdFire` construction, `Tuning.apply`
  (replay only). Under 2%.
- **Main thread.** `captureMissingDefenses` builds `toDefense(withModules = true)` (armor grids, ray cells) for every
  ship CAT's own capture left out, on every vanilla batch. Its frame cost wasn't measured offline. Caching the static
  parts per ship (ray cells, armor info) across batches could save most of it.
