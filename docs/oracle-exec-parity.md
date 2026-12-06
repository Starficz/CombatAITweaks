# The executor (controller #4): parity test plan, sim vs live game

Status: prepared, not run. Branch vv-exec. The coordinator runs the games after the user's OK; everything after them
is offline. Scripts: the exec lane's scratch `exec/parity/` (actions.txt, parity_games.sh, replay_parity.sh,
parity.py).

## What is compared

The same draft-3 action (docs/oracle-design.md §4) flown from the same state in the sim and in a live game:
- **Game:** a traced CAT round in which every CAT ship except the player's flagship flies one test action
  (DirectTuning `directController=1`, the `directTest*` knobs) from `directFrom` = 100 s (the fleets have met) to the
  240 s cap. Its weapons are regrouped into fire-role groups when it is installed (frame 1). Vanilla's autofire
  manager is blocked on its AI, and the log names the way (`CAT direct autofire block <id>: TIMER|MAP|NONE`).
  The frame AI then flies the action by `DirectController` (frame/DirectFrame.kt). The target is the closest enemy.
- **Sim:** every snapshot of that round from 101 s, replayed by the model `vanilla-direct`. The snapshot's captured
  tuning carries the action and its schedule, so its CAT ships fly the same action by the same controller
  (sim/vanilla/DirectSim.kt). Direction turns and launch ticks are anchored at `directFrom` in both hosts. The model
  `vanilla` (CAT's steering from the same state) runs alongside as a control.

## Rounds (`actions.txt`, seeds 2 and 6: 26 rounds of 240 s)

| label | action | channel |
|---|---|---|
| exp-fwd, exp-left, exp-back, exp-right | forward / left / back / right, efficient fire | the 4 single-command directions |
| exp-fl, exp-br | forward-left, back-right | modulated diagonals (PWM) |
| exp-turns | forward, then +135 deg every 5 s | every direction, direction changes |
| exp-covl, exp-covr | cover left (moving left), cover right (moving right) | the facing rule's cover choice |
| exp-all, exp-hold | all fire / hold, moving left | fire stances (efficient is in every other round) |
| exp-bleed | bleed, moving left | shield down for the step |
| exp-salvo | every 10 s every missile weapon at the focus target | launches on command, the late window |

## Steps

1. Games (coordinator): `bash <scratch>/exec/parity/parity_games.sh 2,6`. It runs one
   `tools/tune_run.py run --modes cat --seconds 240 --trace` per action with the decision log on.
2. Replays (offline):
   - build the replay (`tools/replay.ps1 -BuildOnly -OutDir <dir>`);
   - run `bash <scratch>/exec/parity/replay_parity.sh <dir>`. It runs `REPLAY_MODELS=vanilla-direct,vanilla
     REPLAY_FROM=101` per trace folder with the position dump, ship dump and the sim's launch log (`REPLAY_DIRECTLOG`),
     at most 8 processes at once;
   - `parity.py` then writes `parity/out/parity.txt`.
3. The game's own lines in starsector.log, per CAT ship:
   - `CAT direct regroup` (roles, groups before/after, groups added, best-dps offset and width, shielded enemies);
   - `CAT direct autofire block`;
   - `CAT direct reapply` (a group switched outside the executor: should be absent with TIMER or MAP);
   - `CAT direct fire` / `drop` (launches with their delay);
   - `CAT direct override` (the emergency collision override).

## What parity.py reports (CAT ships, snapshots from 101 s)

- Position error |sim - real| at +1, +2.5 and +5 s (median and mean), for `vanilla-direct` and the `vanilla` control.
- Facing error at +2.5 s.
- Motion direction off the facing, per second over 0-5 s:
  - |sim - real| (median);
  - real against the commanded angle (median), counted only for seconds in which the ship moved more than 20 su.
- Fired and shield-up share, sim vs real.
- Launches (exp-salvo), per tick:
  - real: the first CAT missile spawn per ship within 0.6 s after the tick (decision log `ms`), its delay, and the
    ships with none;
  - sim: the fires and drops from the snapshot just before the tick, with their delays.

## Pass criteria (proposed)

The reference is exp-fwd, the simplest flight.
- Position: each round's median error at +2.5 s within 1.5x the exp-fwd round's, and the same at +5 s.
- `vanilla-direct` is closer to the real path than the `vanilla` control in every round (else one host isn't flying
  the action).
- Direction: the real motion's median angle against the commanded one under 15 deg (diagonals included), and the
  sim-vs-real median under 15 deg.
- Facing: median facing error at +2.5 s under 15 deg (cover rounds included).
- Fire:
  - exp-hold's real fired is only PD and flux-free guns (well under exp-all's);
  - efficient lies between hold and all;
  - sim and real agree within exp-fwd's fired error;
  - no `CAT direct reapply` lines (the autofire block holds).
- Bleed: real shield-up share near 0 while flying (overload, venting and system aside), sim as well.
- Launches:
  - real median delay under 0.1 s;
  - a launch-ready weapon with no spawn within 0.6 s should be rare and logged as a drop;
  - sim and real delays agree.

## Known differences between the hosts (expected, small)

- Thrust:
  - the game modulates the engine commands frame by frame (`ThrustPwm.frame`, a sigma-delta on frame time);
  - the sim applies the duty-weighted acceleration per 0.05 s step (`ThrustPwm.accel`): the same average;
  - offline, the frame modulation through vanilla's engine reaches the commanded angle within 0.06-0.16 deg mean
    (1.3 max) per hull size (direct-check `thrust.frames`).
- Turning: the game uses vanilla's facing-controller rule (`Facing.turnCommand`), the sim `Motion.turnToward`, as for
  CAT's own facing.
- Facing rule inputs: the in-range test uses collision radii in both hosts, not the targeting ellipses (the sim can't
  re-measure the ellipse along its forecast). The weapon range is the longest non-PD, non-missile weapon's.
- Collision override: straight lines against ships only (no hulks or asteroids) in both hosts.
- Missiles:
  - the sim fires a forced missile wherever the launcher points (as vanilla's manual fire in the sim);
  - the game swings turrets to the launch's aim point from 1 s before (`directAimLead`), so an unguided round can
    still leave unaimed when a turret turns slowly.
- Fire roles:
  - the game computes them from the capture's own conversion of the live ships at install;
  - the sim from the snapshot's ships;
  - the enemy fleet differs only when ships arrive or die between the two.
- The planner keeps running in the game, so CAT's shield rule (the SHIELD flux mode) also reads its predicted fire; the
  replay has no forecast (seen fire only), as for every CAT replay.
