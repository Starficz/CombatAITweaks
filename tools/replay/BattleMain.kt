package org.starficz.combataitweaks.replay

import java.io.File
import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.oracle.Battle
import org.starficz.combataitweaks.plan2.ModelJson

/**
 * REPLAY_MODELS=battle: the closed-loop battle harness (tools/oracle Battle.kt, docs/oracle-design.md §9.2) on each
 * trace folder's battle-start snapshot (its earliest). Switches:
 * - REPLAY_BATTLE_ARM: mimic (default), v4 or oracle (the tactical oracle, OracleMain.kt's REPLAY_ORACLE_* knobs; its
 *   decisions every REPLAY_BATTLE_EVERY s, planned on forks of the world, flown by the mimic held until the next);
 * - REPLAY_BATTLE_EVERY (s, 0.5), REPLAY_BATTLE_LATENCY (s, 0), REPLAY_BATTLE_MAXT (game s, 600), REPLAY_SALT;
 * - REPLAY_BATTLE_SIDE: the side the decision maker flies (owner; default CAT's, else 0);
 * - REPLAY_BATTLE_LOG: the per-decision log file (default none);
 * - REPLAY_BATTLE_TIMELINE=1 (v4): fly each decision's own timeline from its age (tools/oracle PlanTimeline.kt);
 * - REPLAY_BATTLE_NOISE="pos=..,vel=..,face=..,side=..,timer=.." and REPLAY_BATTLE_BIAS="damage=..,engine=..": the
 *   planner's forecast error (tools/oracle ForecastError.kt); none by default;
 * - REPLAY_BATTLE_CALIB=1: no battle; the forecast's divergence from a mimic world (every REPLAY_CALIB_EVERY steps, 200)
 *   per field and horizon, as the decay study measures the sim against the game ("DIVERGENCE" line);
 * - v4: REPLAY_V4_MODEL / REPLAY_V4_TERMINAL (default the shipped data/config/combataitweaks/v4/ models, read by the
 *   game's reader), REPLAY_WORKERS (the planner's threads).
 * One "BATTLE" line per folder to stdout, the back-off share per 30 s after it.
 */
fun battleMain(args: Array<String>) {
    org.starficz.combataitweaks.sim.SimDebug.diagnostics = false
    val arm = System.getenv("REPLAY_BATTLE_ARM") ?: "mimic"
    fun f(k: String, d: Float) = System.getenv(k)?.toFloatOrNull() ?: d
    val v4dir = File(System.getProperty("user.dir"), "data/config/combataitweaks/v4")
    val mFile = System.getenv("REPLAY_V4_MODEL")?.takeIf { it.isNotBlank() }?.let { File(it) } ?: File(v4dir, "rollout-r1.json")
    val tFile = System.getenv("REPLAY_V4_TERMINAL")?.takeIf { it.isNotBlank() }?.let { File(it) } ?: File(v4dir, "terminal.json")
    val log = System.getenv("REPLAY_BATTLE_LOG")?.takeIf { it.isNotBlank() }?.let { java.io.PrintWriter(java.io.FileWriter(it)) }
    for (arg in args) {
        val folder = File(arg)
        val snaps = loadSnapshots(folder)
        val s0 = snaps.minByOrNull { it.time } ?: run { System.err.println("no snapshots in $arg"); continue }
        if (s0.settings.isNotEmpty()) Tuning.apply(s0.settings)
        val cfg = Battle.Config(arm, f("REPLAY_BATTLE_EVERY", 0.5f), f("REPLAY_BATTLE_LATENCY", 0f), f("REPLAY_BATTLE_MAXT", 600f),
            worldSalt(System.getenv("REPLAY_SALT")?.toIntOrNull() ?: 0), System.getenv("REPLAY_BATTLE_SIDE")?.toIntOrNull() ?: -1,
            if (arm == "v4") ModelJson.rollout(mFile.readText(), mFile.name) else null,
            if (arm == "v4") ModelJson.terminal(tFile.readText(), tFile.name) else null, v4Pool,
            timeline = System.getenv("REPLAY_BATTLE_TIMELINE") == "1",
            noise = org.starficz.combataitweaks.oracle.FcNoise.parse(System.getenv("REPLAY_BATTLE_NOISE")),
            bias = org.starficz.combataitweaks.oracle.FcBias.parse(System.getenv("REPLAY_BATTLE_BIAS")),
            oracle = if (arm == "oracle") org.starficz.combataitweaks.oracle.Oracle(oracleConfig(), v4Pool, oracleTerminal()) else null)
        if (System.getenv("REPLAY_BATTLE_CALIB") == "1") { calib(folder, s0, cfg); continue }
        System.err.println("battle %s: start %.2f, %d ships, cat %d, arm %s, every %.2f, latency %.2f, salt %d, timeline %s, models %s".format(folder.name,
            s0.time, s0.ships.count { !it.isFighter && !it.isModule }, s0.cat.size, arm, cfg.every, cfg.latency, cfg.salt, cfg.timeline,
            if (arm == "v4") mFile.name + "+" + tFile.name else "-"))
        val sum = Battle.run(s0, cfg, log)
        log?.flush()
        println(sum.line(folder.name))
        println("BACKBINS " + folder.name + " " + sum.backBins.joinToString(" ") { (t, b) -> "%d:%.2f".format(t, b) })
    }
    log?.close()
}

/**
 * The world's roll salt for REPLAY_SALT [k]: 0 stays the game's rolls; k >= 1 is 1000 + k, disjoint from every
 * planning salt (v4's 1..K, adaptive K's next ones): a planning fork under the world's own salt from the fork step on
 * would draw the world's future rolls exactly (one draw of perfect foresight; before 2026-11-25 REPLAY_SALT=1 did).
 */
fun worldSalt(k: Int): Int = if (k == 0) 0 else 1000 + k

/** REPLAY_BATTLE_CALIB: the forecast's divergence from the mimic world of [s0] under [cfg]'s noise and bias. */
private fun calib(folder: File, s0: org.starficz.combataitweaks.sim.model.Snapshot, cfg: Battle.Config) {
    org.starficz.combataitweaks.sim.SimDebug.diagnostics = true
    val steps = (cfg.maxTime / org.starficz.combataitweaks.sim.model.DT).toInt()
    val world = org.starficz.combataitweaks.oracle.SimFork.start(Battle.worldSnapshot(s0, steps, emptySet(), dropParked = true),
        org.starficz.combataitweaks.sim.VanillaSimParams(rollSalt = cfg.salt))
    cfg.bias.toWorld(world)
    val d = org.starficz.combataitweaks.oracle.Divergence.measure(world, cfg.noise, cfg.bias, cfg.salt, 1,
        System.getenv("REPLAY_CALIB_EVERY")?.toIntOrNull() ?: 200, s0.params.steps, steps, cfg.salt.toLong() + 17L)
    println(d.line(folder.name + " noise[" + cfg.noise + "] bias[" + cfg.bias + "]"))
}
