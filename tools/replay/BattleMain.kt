package org.starficz.combataitweaks.replay

import java.io.File
import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.oracle.Battle
import org.starficz.combataitweaks.plan2.ModelJson

/**
 * REPLAY_MODELS=battle: the closed-loop battle harness (tools/oracle Battle.kt, docs/oracle-design.md §9.2) on each
 * trace folder's battle-start snapshot (its earliest). Switches:
 * - REPLAY_BATTLE_ARM: mimic (default) or v4;
 * - REPLAY_BATTLE_EVERY (s, 0.5), REPLAY_BATTLE_LATENCY (s, 0), REPLAY_BATTLE_MAXT (game s, 600), REPLAY_SALT;
 * - REPLAY_BATTLE_SIDE: the side the decision maker flies (owner; default CAT's, else 0);
 * - REPLAY_BATTLE_LOG: the per-decision log file (default none);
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
            System.getenv("REPLAY_SALT")?.toIntOrNull() ?: 0, System.getenv("REPLAY_BATTLE_SIDE")?.toIntOrNull() ?: -1,
            if (arm == "v4") ModelJson.rollout(mFile.readText(), mFile.name) else null,
            if (arm == "v4") ModelJson.terminal(tFile.readText(), tFile.name) else null, v4Pool)
        System.err.println("battle %s: start %.2f, %d ships, cat %d, arm %s, every %.2f, latency %.2f, salt %d, models %s".format(folder.name,
            s0.time, s0.ships.count { !it.isFighter && !it.isModule }, s0.cat.size, arm, cfg.every, cfg.latency, cfg.salt,
            if (arm == "v4") mFile.name + "+" + tFile.name else "-"))
        val sum = Battle.run(s0, cfg, log)
        log?.flush()
        println(sum.line(folder.name))
        println("BACKBINS " + folder.name + " " + sum.backBins.joinToString(" ") { (t, b) -> "%d:%.2f".format(t, b) })
    }
    log?.close()
}
