# Offline oracle and distilled policy: design (draft 2 for review, 2026-11-25)

Status: proposal. No code yet. Draft 2 adds four things:
- a pruned tree search as the oracle;
- target-relative movement goals and new channels instead of stances;
- targets held through the continuation;
- a fleet layer.

It builds on the vanilla-mimic sim (vv-sim), v4's plan2 machinery (vv-v4) and the ML lane's tooling (vv-ml).

## 1. Goal

Find out, offline and with as much compute as it takes, what each CAT ship (and the fleet) should do at each point
of real battles. Then train cheap policies that reproduce those choices in game.

- The vanilla-mimic sim is the ground truth for "what happens next".
- The oracle (a pruned tree search on it) is the ground truth for "what is best", at every level: the tactical intents, the fleet's assignments, and the tuning of the rules underneath.
- The learned policies are compressions of the oracle.

## 2. Why: what v4 and the ML lane taught us

1. **v4's continuation was a copy of itself.**
   - The rollout stand-in imitated v4's own noisy 48-sim, 3-salt decisions (about 42 % of stances flip under other salts) and learned "keep the stance".
   - Every candidate was valued as a 10 s commitment. The only exit was a late, permanent hull-floor or overload contingency.
   - The stand-in also re-picked the target after 1 s, so target choices were judged on 1 s of a 10 s run.
2. **Warm start, a tiny per-ship budget and trouble-first ordering made a ratchet.**
   - About 14 candidates per decision for 12-16 ships.
   - Back-offs were rarely re-tested: offline, cold 9.6 % back-off, warm 36-40 %; in game 40 %.
3. **Every v4 measurement was open-loop and self-referential.**
   - Decisions on captured v3.5 states, scored against v4's own reference search.
   - Nothing played v4 forward into the states it creates.
4. **The ML lane:**
   - reliable rollout labels (0.995 correlation under fresh salts);
   - a weak learned Q model (held-out R² 0.13-0.19, no better than the mimic);
   - a plain short rollout search over random candidates beat the mimic (+790 at +10 s, deaths 0.03 → 0.01-0.02).
5. **Stances were v3's shortcut,** sized for a small search. Strafing, flanking, kiting and facing were fixed rules, never choices.

**Design rules taken from these:**
- the oracle is strong by construction;
- later decisions are searched, not guessed;
- targets and other choices are held for as long as they would really be held;
- the action space comes from what the oracle finds valuable, not from v3's vocabulary;
- everything is evaluated closed-loop over whole battles;
- labels keep values, not only argmaxes.

## 3. Two levels

| Level | Decides | Cadence | Scored over |
|---|---|---|---|
| Tactical (§4-§7) | Each ship's movement goal, facing, fire, shield posture, flux, system, target | 1-1.5 s | A tree of 2-3 decision points (~3-5 s), then a continuation to 10 s, plus terminal value |
| Fleet (§8) | Which fight, group or goal each ship is assigned to; concentrate, regroup, disengage | ~5 s | Long paired rollouts (30-60 s) or the rest of the battle, flown by the tactical policy |

Tactical comes first: a fleet choice is only as good as the fighting under it, and the fleet's rollouts need a cheap tactical flier.

## 4. Tactical actions

**Draft 3 (user, 2026-11-27): the action set is reduced to what matters, and pruned before searching.**

**4.1 Movement: 8 pure thrust directions relative to the ship's facing.**
- Forward, back, left, right and the 4 diagonals.
- No "no thrust" option (user, 2026-11-27): movement is a resource, and a ship should always be moving, even side to side or front to back, rather than sitting still.
- No range bands, orbits or flank goals: positioning emerges from direction choices over the tree's decision points.
- Draft 2's bands, strafes and ally flank are dropped; O1 built them on vv-goal and that code is now superseded for the oracle.

**4.2 Facing: not a free choice.** Each ship's best-dps angle (the offset from its nose that puts the most weapon dps on a target, from its weapon arcs) is precomputed. The only choice is which enemies to cover:
- 1 enemy in range: face it at the best-dps angle (no choice).
- 2 or more, with their angular spread smaller than the shield arc: face the middle, covering all of them (no choice).
- 2 or more, with a wider spread: one of 3 directions:
  - cover the left end (exposes the right);
  - the middle;
  - cover the right end (exposes the left).

**4.3 Fire discipline: three stances.**
- **All fire.**
- **Efficient only:** a flux-using weapon fires only while it raises more enemy flux than it costs. Against shields: damage × type modifier × the target's shield flux per damage, over the weapon's flux per shot. Against hull or armor: damage per own flux spent, at a threshold.
- **Hold fire:** no flux-using weapon fires.
- **Implementation (user):** missiles are kept off autofire always. The stances are done by switching autofire groups on and off, not by per-frame weapon blocks.
- Open question: who fires the missiles.

**4.3b Missiles: a schedule, debt, and coordinated time-on-target salvos (user, 2026-11-27).**
All missile weapons are off autofire (4.3) and fired only by this logic. Regenerating weapons are folded into the same schedule.

- **Budget per ship and weapon:**
  - Usable ammo = ammo left + regeneration rate × the expected rest of the battle.
  - Fire time = how long it could fire every time its cooldown is ready before running dry (usable ammo × refire interval, bursts counted).
  - Schedule: usable ammo spread over the expected rest of the battle, giving how often this weapon "should" fire a salvo.
  - Debt = salvos fired ahead of schedule. Banked = salvos behind schedule.
  - A regenerating weapon at full ammo counts as banked, because regeneration it can't store is wasted.
- **The salvo test, every 5 s:**
  - Who fires: every CAT ship with missiles that reach a candidate target (from any fight), as long as firing keeps it within 1 salvo of debt per weapon.
  - Timing: launches are offset so that all missiles arrive together (time on target).
  - The next sim runs with and without the salvo under shared salts, and the gain is measured on the Lanchester value.
  - Candidate targets: the current focus assignment's targets, at most 3, each tested.
  - Arrival timing: flight times from distance and missile speed, then checked in the sim; offsets are corrected from the sim's own flight times if arrivals spread by more than about 0.5 s.
- **Fire when** either:
  - the gain is a spike: above the mean + 2 SD of the last 10 tests' gains;
  - or banked missiles pile up (at least 3 ships, or ships holding a third of the fleet's missile damage, each with at least 1 salvo banked) and the gain is positive.
- **Expected rest of the battle:** the slowest kill time of the current focus assignment, capped at 600 s minus the elapsed time.
- **Logging for tuning** (user: "track actual spikes with logs so we can tune it"). Every salvo test is logged, fired or not:
  - time, fight, target, participating ships with their debt and bank, and the planned launch offsets;
  - the forecast gain ± SE, the running baseline (mean and SD of the last 10 tests), and the decision with its reason (spike / bank / no);
  - for fired salvos, the actual arrival spread and the realised Lanchester change over the next 10 s (closed-loop harness, later the game), against the forecast;
  - for tests that didn't fire, the same forecast fields, so missed spikes can be found.
  The spike rule's parameters (2 SD, the window of 10 tests, the 5 s interval, the debt limit, the bank threshold) are tuning knobs, set from these logs.

**4.4 Shield posture:** dropped (it barely changed anything in O1's checks).

**4.5 Flux:** normal, bleed, vent (as now).

**4.6 System:** use or hold (CAT-controlled mobility systems; others stay with their AI).

**4.7 Target:**
- Candidates are every enemy within reach plus a short travel window, capped at about 6: nearest first, then by threat and vulnerability.
- No longer the 4 rule picks.
- **Targets are held** (§6.2).

**4.8 What stays a rule:** anything faster than a decision:
- per-shot shield raises;
- dodging and collision avoidance;
- aiming;
- point defense;
- the low-level engine commands.

The oracle chooses their parameters (4.3, 4.4), not their frames.

**4.9 Channel ablation decides the final action set.**
- On a sample of states, run the oracle with each channel fixed (CAT's or vanilla's current rule) and with it free; compare the value.
- Channels that add nothing are dropped.
- Pairs that couple (movement × facing, flux × shield posture) are searched jointly if the ablation shows their joint choice beats the separate ones.

**4.10 The controller has to fly all of it, identically in sim and game.**
- A new controller (#3 `GoalController`) behind the existing seam (`plan/Controller.kt`).
- In: target, range band, bearing or side, disengage direction, facing mode, fire discipline, shield posture.
- Out: the same commands as today.
- New abilities:
  - flying to a bearing and range relative to the target (today: range only);
  - facing modes;
  - weapon holds;
  - a shield-rule parameter.
- **Parity test:** the same goal flown in the sim and in a hot-reload game from the same state gives matching paths, as the CAT-steering parity check did.
- Whether the game side can hold individual weapon groups cleanly has to be checked before 4.3 is in.

## 5. The tactical oracle (search)

**5.1 Not minimax.** The enemy is a fixed, known policy (the vanilla mimic), so this is planning in a stochastic simulator, not adversarial search. Alpha-beta doesn't apply.

The oracle will also exploit quirks of the mimic. That's fine where the mimic matches vanilla, and the reason for the E6 spot check against real outcomes.

**5.2 A forked tree over decision points.**
- From a state, the search branches at decision points with step lengths that grow with depth: t = 0, 1.5, 3, 5, 7.5 s (draft 3).
- Five levels cover the 10 s horizon, so the tree plays out the whole horizon itself and needs little or no continuation.
- The budget study confirms the depth is affordable after pruning (5.3a).
- Sims share their common prefix: a running sim is forked at each decision point rather than re-run from the snapshot. This needs the sim fork / state export (§9).
- After the last decision point the ships hold their last choices to 10 s, and the value (5.6) scores the end state.
- So "press now, then pull out at 1.5 or 3 s" is a pair of real decisions inside the tree.
- **Search:**
  - MCTS with progressive widening: the action set at each node widens in prior order (§5.5) as visits grow;
  - nodes are open-loop over the salts: each visit samples a salt;
  - sibling comparisons use the same salts (common random numbers).

**5.3a Pruning before the search (draft 3, user): impossible options, then danger probes.**
1. **Impossible options are filtered for free:** nothing to vent, system not ready, dead or unreachable target, a direction straight into a collision. These are facts, not judgement calls.
2. **Danger probes:**
   - Every channel is fixed at a default (current target, efficient fire, normal flux, the facing rule); only the flight direction varies.
   - Each direction is flown for most of the horizon (5-10 s) on a few salts, and what each path costs is measured: damage taken against damage dealt, overloads, deaths, exposure.
   - Directions that are catastrophic by a wide margin against the best direction are dropped. Probes never pick the winner: a direction that is fine for 1.5 s and then reverses must still reach the tree.
   - In one probe sim every CAT ship flies a different direction, and each ship's outcome is read off separately; the assignment rotates over ~9 sims per salt. So a probe round costs about 9 × salts sims, not 9 × ships × salts.
3. **Racing at every node** (5.3) on what survives. Only the survivors are expanded deeper.

**5.3 Racing over salts at every node.**
- Every candidate first runs on 2-4 salts.
- Candidates whose paired gain over the node's best is clearly negative (a one-sided bound) are dropped.
- Survivors get more salts, repeated (successive halving).
- Most alternatives are clear losers after a few salts; only near-ties get 16-32.
- This replaces v4's fixed 3-salt acceptance rule.

**5.4 Coordination: attack by default, release one ship at a time (draft 3, user 2026-11-27).**
Fights (v4's cluster rule: shared enemies within gun reach plus 2 s of closing) are recomputed at each decision, fixed within one tree, and searched independently.

At every tree node:
1. **Focus assignment (the default plan).** A subset of the fight's enemies, with every CAT ship assigned to one enemy in it.
   - **Reachability:** ship i reaches enemy j if it can get j within its gun reach in T = 3 s at top speed.
   - **Valid subsets:** every enemy in the subset is reachable by at least one CAT ship, and every CAT ship reaches at least one enemy in it.
   - **Split within a subset,** greedy: give the next ship to the reachable target with the longest remaining kill time (effective HP ÷ dps already assigned); ties go to the nearest.
   - **Candidates:** subsets from size 1 up to the number of CAT ships, enumerated fully up to about 14 enemies, else capped at size 4. They're scored by the slowest kill time, and the best K = 8 enter the search.
2. **Every assigned ship attacks:** its target is the assigned enemy, and its movement is limited to the 5 closing or sideways directions.
3. **Release pass:** one ship at a time, most endangered first. "Most endangered" = damage taken in the all-attack rollout ÷ its effective HP.
   - A released ship gets all 8 directions at every remaining node; the others stay attacking.
   - It keeps its assigned target. The others aren't reassigned until the next decision.
   - The release is kept only if its best line beats "keep attacking" on the fleet's Lanchester value by more than about 3 SE on at least 8 shared salts.
   - One at a time, because releasing everyone at once brings back the "nobody presses" coordination failure.
   - Releases last one decision: the next decision starts everyone constrained again.
4. **Movement search, for attacking and released ships alike: aggressive-first depth-first.**
   - **Order** at each node, by how directly the direction closes on the assigned target: straight at it, the forward diagonals, sideways; then, for released ships only, the back diagonals and straight back.
   - **Vetoes** before any sim: a direction is dropped at a node if, within that step, it collides with a ship or asteroid (straight-line prediction) or flies into an ally's line of fire (user: allies' only).
   - **First line:** the most aggressive allowed direction at every node, to 10 s.
   - **Backtracking:** from the earliest node (0 s) first. Try the next direction there, race it against the incumbent line (paired, shared salts), and replace the incumbent only by a clear margin (about 3 SE), so ties go to attacking. Stop when the ship's budget is spent.
5. **Fire, flux and system** stay per-ship bandits per node (§5.3).
6. **Leaving a bad fight: back away toward other enemies** (user, 2026-11-27; replaces a separate fleet level for moving between fights).
   - A released ship's back-off directions are ordered toward the nearest enemies outside its current fight, not merely away from the threat. The aggressive-first search tries those first among its back-off options.
   - Backing out of a bad fight therefore moves the ship toward other targets. Once they come within the normal 3 s reach, ordinary focus assignment picks them, and the bad fight's enemies fall out of reach on their own.
   - With no enemies outside the fight, back-off directions are ordered away from the dps-weighted centre of the threat.
   - The danger probes and the collision and ally-firing-line vetoes still apply.
   - Deliberately not built: avoid lists, transit holds, graded reach extension, engagement-weighted dps.
7. **Every ship always has a target.** A ship with no enemy within the 3 s reach gets its reach extended step by step until it has at least one, usually the nearest fight, so it is never outside every fight.

**5.5 Priors and ordering.**
- Round 0: a hand order (current target and nearest first; movement goals near the ship's current motion first).
- From round 1: the distilled policy ranks the candidates (AlphaZero loop), so each round's oracle gets cheaper and stronger.

**5.6 Value of one run (draft 3, user 2026-11-27): the Lanchester strength ratio.**
- **V = ln(own strength) − ln(enemy strength).**
  - A side's strength = its live ships' total dps × their total effective hit points.
  - dps: sustained dps of non-PD weapons.
  - Effective hit points: hull + armor + remaining shield capacity (flux headroom ÷ flux per point of damage; 0 while overloaded or venting), as `TargetScene.effectiveHp`.
  - Dead ships count 0. A small floor stands in for a wiped-out side.
- **A run's value** = V at the end (10 s) minus V at the start.
- **What it replaces:** the gut-feel loss weights (`Judge.net`) and the old linear terminal value (fitted on v3.5-era captures). E6 showed the loss weighting cost ships (1.9 vs 0.6 lost, twice the back-off).
- **Known gap:** carriers' fighter damage isn't in dps yet.
- **Later:**
  - a learned state value from many whole sim battles (Monte Carlo value of the final outcome), starting from this ratio;
  - the final objective (DP balance, win then DP, any loss aversion for campaign reasons) is the user's call when that's built.
- The team value and `Judge.net` stay as logged second labels for comparison.

**5.7 Output per (state, ship):**
- the oracle's final joint action;
- per explored action: its paired mean value, standard error, visit count and depth.

**5.8 Cost (to be measured in O0/O1).**
- A 10 s sim with CAT steering is roughly 20 ms of CPU on Java 28. Forked tree sims are shorter because prefixes are shared.
- Assumed budget: 5,000-10,000 sims per fleet decision with racing, about 2-4 CPU-min.
- A battle at one decision per 2 s over ~400 s: 200 decisions ≈ 7-13 CPU-h ≈ 30-50 min on 16 cores. Six seeds: about 3-5 h per data round.
- The budget study sets the real number.

## 6. Continuation and targets

**6.1 Beyond the tree's last decision point** (to the 10 s horizon), by policy iteration:
- **Iteration 0: the vanilla mimic flies every CAT ship** (`MimicController`, #2, offline), with its exits (vanilla's own back-off, flux and vent logic) and its own target picks (6.2).
  - The labels answer "the best decisions for the next 3-5 s, given competent vanilla-like flying afterwards".
  - bd5 showed vanilla-flown ships did far better than CAT's frozen press: dFleet −1,235 vs −9,170.
- **Iteration k ≥ 1: the distilled policy k−1 flies every CAT ship,** re-deciding at each decision point.
- Stop when the policy's closed-loop result (E8) stops improving.

**6.2 Targets: held inside the tree, vanilla's re-pick beyond it.**
- Measured 2026-11-25 (scratchpad/target-persist/REPORT.md; capture16 / capture16obj decision logs, g1-v4 traces).
  - Real vanilla ships do not hold a target until it dies or is out of reach.
  - They re-pick about every 2 s (median 2.03 s, IQR 1.6-2.5) and take the nearest enemy (97 % of picks).
  - They keep the current target when it's still the nearest (it changes in 1.1 % of those picks).
  - When a nearer enemy exists, they switch in 43 % of picks.
  - When the target dies, they re-pick at once.
  - Holds: median 5.4 s without objectives and 6.7 s with them (p90 28-35 s); frigates 4-6 s, cruisers and capitals 8-10 s.
  - Change reasons: nearer or more vulnerable enemy 45-58 %, target died 11-21 %, order or maneuver 4-15 %, out of reach only 5-7 %.
  - No hard reach limit fits (best rule: 30-42 % of drops at 6-24 % precision).
  - CAT v4 switched about as often, but flip-flopped more (34 % back to the previous target within 10 s, vs 22-24 %).
- **Inside the tree** (the first 3-5 s): the chosen target is held between decision points and re-chosen at each node. That is how non-nearest choices (focus fire, a vulnerable target) are valued. A target that dies is replaced by the nearest at once, until the next node.
- **Beyond the tree** (continuation):
  - Iteration 0: the mimic's own targeting, i.e. the ~2 s nearest re-pick.
  - Iteration k: the policy's own target choice at each of its decision points.
  - Holding a target "until dead" there would be far more stubborn than any real ship.
- `MimicController` keeps the tree's target as an ordered target until the tree's last decision point, then releases it to vanilla. Today it releases after the 1 s window.
- **Check (part of E5):** the continuation's targeting in sims matches the measured pattern: re-pick interval, nearest share, switch probability and hold durations by size.

**6.3** Every other channel (movement goal, facing, fire, shield posture) is held between decision points inside the tree. Beyond it, the continuation decides them.

## 7. Training the tactical policy

**7.1 States.**
- Round 0: captured states from past battles: the 6 mirror seeds of the vanilla-vs-vanilla captures (capture16obj, all new fields) with the player side treated as CAT, plus g1-v4.
- Later rounds: states visited by the learned policy in closed-loop battles (DAgger, §9).

**7.2 Targets.**
- Per ship, per explored action: the oracle's paired value relative to the ship's best action (an advantage, ≤ 0), weighted by its confidence (visits, standard error).
- Trained as advantage regression (LightGBM as in the ML lane: wide state features, action × state crosses).
- The policy is the argmax, so near-ties stay near-ties and large gaps dominate the loss.
- One head per channel; the coupled pairs (4.9) are one head.

**7.3 Features.**
- The ML lane's wide extractor (`ml/Features.kt`: own ship, target and nearest enemies and allies, incoming-damage scan by sector and time, missiles), adapted to intent level.
- Plus: the cluster's balance (own vs enemy worth, dps and flux in reach), time in current goal, target persistence.

**7.4 Metrics on held-out seeds** (group CV by seed):
- regret against the oracle (the oracle's value of its best action minus its value of the policy's choice);
- gap-weighted agreement;
- R².
- Regret is what counts.

**7.5 Fallback if regret stays high:** the policy proposes the top 3-4 actions per channel, and a small in-game search (racing over a few salts, no tree) picks among them, with the policy as continuation. That's the AlphaZero shape: a learned prior plus a small search.

## 8. Fleet level (superseded 2026-11-27: moving between fights is handled by §5.4.6-7; regrouping and objectives are not covered yet)

**8.1 Actions per ship:**
- stay in its current cluster;
- join cluster j (reinforce);
- engage enemy group g;
- regroup toward allies or a point;
- disengage to the map edge;
- an objective o, if objectives are on.

Candidate generation can reuse plan2 `Fleet.kt`'s structure (clusters, walls, freeing and reassigning ships). Decided every ~5 s.

**8.2 Value:**
- the user's pooling design: allies' dealt damage pooled per cluster and returned once;
- fleet value = enemy cost minus own cost with that attribution, under the agreed loss weighting.

**8.3 Search:**
- racing over assignments (few, slow actions), coordinate ascent over ships and groups, CRN;
- scored by long paired rollouts (30-60 s) or the rest of the battle, with the distilled tactical policy flying every ship and the mimic the enemies.
- Paired comparisons cancel most long-run sim drift.

**8.4 Distillation:** same as 7.2, a fleet policy over assignments.

**8.5 Order:** after the tactical policy exists (it's the cheap flier the fleet rollouts need). Until then, CAT's current safe-retarget and divert rules stay.

## 9. The closed-loop battle harness and the sim fork (needed before anything else)

**9.1 Sim fork / state export.**
- A running VanillaSim must be forkable at any step (a deep copy), or exportable to a `Snapshot`, including the mimic's hidden state (maneuver, strafe, statistics histories, flags, collision avoidance and the rest) in the capture's fields.
- **Proof test:** fork (or export + reload) and continue gives bit-identical results to running on.
- The fork serves both the oracle's tree (5.2) and the battle loop.

**9.2 Battle loop in `tools/replay`.**
- Start from a captured battle-start snapshot.
- Every decision interval, a decision maker (mimic, v4, oracle, policy, policy + small search; fleet policy on top) sets the CAT ships' intents from the current sim state.
- Run on with vanilla-mimic enemies, up to 600 s or until one side is gone.
- Per-decision logs; an end-of-battle summary in the same format as the real games (`results.txt` / battle_stats).

**9.3 Arms on the 6 mirror seeds:**
- mimic vs mimic (the sim's mirror balance);
- v4 (cd71cb0 config) vs mimic;
- later the oracle and the policies.

**First check:** does v4 vs mimic in the sim reproduce the real g1-v4 result (about 40 % back-off, losses on seeds 1/5/8)?

## 10. Evaluation ladder

| Step | Question | Pass when |
|---|---|---|
| E1 | Fork sound | Fork / export round-trip bit-identical |
| E2 | Harness balanced | Mimic vs mimic mirrors near even (win rate, hull lost per side) |
| E3 | Harness predicts reality | v4 vs mimic in sim shows the g1-v4 failure (back-off near 40 %, the same seeds lost) |
| E4 | Controller parity | `GoalController` goals flown in sim and in a hot-reload game from the same state match |
| E5 | Oracle labels stable and self-consistent | (a) Two disjoint salt sets agree (rank correlation, gap-weighted best-action agreement) at the chosen budget. (b) Self-consistency: the oracle's planned choice at its later tree nodes (t + 1.5, t + 3 s, along the branch taken) matches its fresh decision when the world reaches that time, beyond its noise floor (the same state re-run on other salts). v4 failed this badly: about 1 % planned stance change, 22 % actual 2 s later. (c) Channel ablation done |
| E6 | Oracle good, and real | Oracle vs mimic in closed-loop sim battles wins clearly; on real captured states its preferences agree in sign with real outcomes more often than v4's |
| E7 | Policy learns the oracle | Held-out regret vs oracle well below the mimic's and v4's |
| E8 | Policy plays well | Policy (or policy + small search) vs mimic in closed-loop sim battles close to the oracle's result |
| E9 | Fleet layer helps | Fleet policy + tactical policy beats the tactical policy alone in closed-loop sim battles |
| E10 | Real games | Only after E8 (E9 for the fleet layer): CAT vs vanilla, mirror seeds |

## 11. In the game

- The tactical policy runs per ship on the planner thread from each snapshot: features plus LightGBM, about 0.4 ms per ship-decision (ML lane). The whole fleet re-decides every snapshot, without v4's 1-4.5 s decision latency.
- The fleet policy runs every ~5 s.
- The optional small search uses the plan2 machinery with the policy as continuation and prior.
- v3.5's in-game safety nets are restored for the new path: the vent test (`ventOk`), unsaveable and overload times. v4 published them empty.

## 12. Milestones

| Step | Content |
|---|---|
| O0 | Sim fork / export + round-trip test; battle loop; summaries; sim cost measured. E1-E3. |
| O1 | `GoalController` (#3) in sim and game; parity test. E4. |
| O2 | Target persistence (measured 2026-11-25, §6.2); `MimicController` holds the tree's target until the tree's last decision point; tactical oracle (forked tree, racing, decoupled bandits, clusters); budget study; channel ablation. E5. |
| O3 | Oracle closed-loop battles at reduced budget; spot check against real outcomes. E6. |
| O4 | Round-0 dataset, first fit, offline regret. E7. |
| O5 | DAgger rounds: the policy plays closed-loop battles; the oracle labels its states (continuation = the policy from iteration 1); retrain. E8 each round. |
| O6 | Optional small-search hybrid. |
| F1 | Fleet oracle (assignments, pooled value, long paired rollouts flown by the tactical policy). |
| F2 | Fleet policy distilled. E9. |
| G | In-game path, then E10. |

## 13. Open questions for the user

1. **Value:** keep `Judge.net`'s loss weighting (own hull 4-8×, death 3× + 0.5× risk) for the tactical oracle, with the symmetric team value logged alongside? (Recommended.) The fleet level uses the pooling design.
2. **Tree depth and horizon:** decision points at 0 / 1.5 / 3 s, continuation to 10 s, plus terminal value as the starting point, with a study of depth 2-4 and horizon 5 / 10 / 20 s in O2?
3. **Captures:** the vanilla-vs-vanilla mirrors (capture16obj) as round-0 states, objectives on as in the default capture? Objective actions then belong in the fleet level (8.1).
4. **Compute:** whole-machine overnight runs are fine? A data round is about 3-5 h; oracle closed-loop battles are longer.
5. **Iteration-0 continuation:** the vanilla mimic with held targets? (Recommended.)
6. **Fire discipline:** include it, if the game side can hold weapon groups cleanly (to check in O1)?
