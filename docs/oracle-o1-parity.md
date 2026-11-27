# Oracle O1: the goal controller's parity test (E4), plan

Status: prepared, not run. Branch vv-goal. The coordinator runs the games; everything after them is offline.

## What is compared

The same goal flown from the same state in the sim and in a live game (docs/oracle-design.md §4.10, E4):
- **Game:** a traced CAT round where every CAT ship flies one test goal (GoalTuning `goalController=1`, the `goalTest*`
  knobs) from `goalFrom` = 100 s (the fleets have met; CAT traces snapshot from about 110 s) to the 240 s cap. The frame AI flies it by `GoalController`
  (FrameAI.moveGoal), target = the closest enemy (`goalTestTarget=1`, the sim's own pick).
- **Sim:** every snapshot of that round from 101 s replayed by the model `vanilla-goal`: the snapshot's captured tuning
  carries the goal, so its CAT ships fly the same goal by the same controller (VanillaSim.CatSteering). The model
  `vanilla` (CAT's steering from the same state) runs alongside as a control: how far the goal moves the path.

## Goals (scratch `oracle-O1/parity/goals.txt`, 15 rounds per seed, seeds 2 and 6)

| label | goal | channel |
|---|---|---|
| o1p-press | approach, CAT's own strafe rule | baseline: today's press |
| o1p-edge | gun-reach edge | range band |
| o1p-still, o1p-strl, o1p-strr | no lateral motion; strafe left at approach; strafe right at edge | lateral motion (§4.1) |
| o1p-flankl, o1p-flankr | flank left at approach, right at edge, with the nearest CAT ship on the same target | flank (§4.1) |
| o1p-away, o1p-allies | out of reach away / toward allies | disengage |
| o1p-broadl, o1p-nose | broadside left at edge, nose at mid | facing |
| o1p-hold, o1p-eff | hold fire, efficient only | fire (§4.3) |
| o1p-aggr, o1p-cons | aggressive / conservative shield | shield posture |

## Steps

1. Games (coordinator): `bash <scratch>/oracle-O1/parity/parity_games.sh 2,6` (one `tools/tune_run.py run --modes cat
   --seconds 240 --trace` per goal, decision log on). About 26 rounds of 240 s.
2. Replays (offline): build the replay (`tools/replay.ps1 -BuildOnly -OutDir <dir>`), then
   `bash <scratch>/oracle-O1/parity/replay_parity.sh <dir>`: per trace folder `REPLAY_MODELS=vanilla-goal,vanilla
   REPLAY_FROM=101` with `REPLAY_POSDUMP` and `REPLAY_SHIPDUMP`, then `parity.py` writes `parity/out/parity.txt`.
3. Hot-reload alternative for a single goal: in a running game with CAT on, a Console runcode
   `org.starficz.combataitweaks.config.Tuning.INSTANCE.set("goalController", 1f)` plus the `goalTest*` knobs and
   `goalFrom` = now; snapshots taken after that replay the same way. The tune harness is preferred: it records
   everything in one go.

## Per goal, what parity.py reports (CAT ships, snapshots from 101 s)

- Position error |sim - real| at +1, +2.5, +5 s (median and mean), for `vanilla-goal` and the `vanilla` control.
- Facing error at +2.5 s.
- Geometry against the sim's target: the real path's range at +5 s vs the sim's (relative), and the lateral speed
  round it over 0-5 s (real vs sim).
- Fired (sim vs real, ship dump `fF` / `fR`) and shield-up share (`upF` / `upR`).

## Pass criteria (proposed)

The reference is the press round: the goal controller flying today's press, i.e. CAT's own steering's parity.
- Position: each goal's median error at +2.5 s within 1.5x the press round's, and at +5 s within 1.5x. (For scale:
  the v3 M1 path check had CAT-flown ships at 46 / 126 su at +2.5 / +5 s, a third to a half of it from the enemies'
  motion error; capture16obj vanilla ships are at 70.7 su at +2.5 s.)
- `vanilla-goal` closer to the real path than the `vanilla` control for every goal but press (else the game isn't
  flying the goal, or the sim isn't).
- Geometry: median range difference at +5 s under 10 %; strafes: the lateral speed the same sign in both, its median
  difference no wider than the press round's.
- Facing goals: median facing error at +2.5 s under 15 deg.
- Fire: hold fire's real fired (flux-using weapons) near nothing; efficient between hold and all; sim and real agree
  within the press round's fired error.
- Shield posture: up share ordered aggressive < press < conservative in both; sim - real gap no wider than press's.

## Lateral motion and flanks: what to compare

Strafes are a direction, not a position (§4.1, 2026-11-27): compare the lateral speed round the target (sim vs game),
not a bearing. Flanks are relative to the ally's line: compare the angle target-to-ship against target-to-ally (sim vs
game), mainly where the ally roughly holds position. In the parity rounds every CAT ship flies the same goal, so
allies flank each other; the offline check (GoalCheck) pairs a flanker with a pressing anchor instead.

## Known differences between the hosts (expected, small)

- The frame AI re-steers every frame, the sim every 0.25 s (as for CAT's steering); the goal's facing is re-chosen
  every 0.25 s in both and held between as an offset from the target's bearing.
- The target is re-picked every frame in game, every 0.5 s in the sim.
- In game the planner's sims still fly CAT's steering, so the shield rule's predicted-fire bins come from a press;
  the replay has no forecast (seen fire only), as for every CAT replay.
- The frame AI flies a goal only with fresh orders (as CAT's steering); stale orders hand the ship to vanilla.
- The mobility system and pursuit flags are decided at the approach range in both hosts, not the band's range.
