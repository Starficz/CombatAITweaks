package org.starficz.combataitweaks.oracle

// Offline only. The draft-3 search's knobs (docs/oracle-design.md §4, §5.2-5.6; brief B). Every parameter of the
// search is here and logged with each decision ([describe]); the defaults are the brief's values. None is tuned.

import org.starficz.combataitweaks.config.V4Tuning

internal class SearchConfig(
    /** Decision points, seconds from the root (§5.2 draft 3): choices held between them. */
    val nodes: FloatArray = floatArrayOf(0f, 1.5f, 3f, 5f, 7.5f),
    /** The tree's end, seconds; scored there by the Lanchester value. */
    val horizon: Float = 10f,
    /** Fleet decision budget, sims (brief B assumption 3; not tuned without the user). */
    val sims: Int = 2000,

    // focus assignment (§5.4.1)
    /** The assignment value's horizon, seconds: useful damage = dps x max(0, this - start). */
    val assignHorizon: Double = 10.0,
    /** Most assignment candidates. */
    val k: Int = 8,
    /** The restricted greedies: to the n enemies the whole fleet could kill fastest, for each n here. */
    val fastest: IntArray = intArrayOf(1, 2, 3),
    /** Fights (§5.4, v4's cluster rule): seconds of closing at both top speeds added to the gun reach. */
    val clusterTime: Float = V4Tuning.v4ClusterTime,

    // movement (§4.1, §5.4.2-4)
    /** Directions open to an attacking (not released) ship: the most closing ones. */
    val attackDirs: Int = 5,
    /** The vetoes' path prediction: sample spacing, seconds. */
    val vetoDt: Float = 0.25f,
    /** The vetoes' padding, su (decision M2). */
    val vetoPad: Float = 50f,

    // races (§5.3, §5.4.3-4)
    /** A challenger line (or a release) replaces the incumbent only by more than [replaceZ] SE ... */
    val replaceZ: Double = 3.0,
    /** ... on at least this many shared salts. */
    val replaceMinSalts: Int = 8,
    /** A challenger clearly worse (gain + [dropZ] SE < 0 on [replaceMinSalts] salts) is dropped early. */
    val dropZ: Double = 3.0,
    /** A race still undecided at this many salts keeps the incumbent (a tie goes to attacking). */
    val raceMaxSalts: Int = 32,
    /** Most passes over a fight's plan (a guard; converging or the budget normally stops them first). */
    val maxPasses: Int = 20,

    // danger probes (§5.3a.2)
    /** Probe sims per salt (each ship's directions rotated over them). */
    val probeSims: Int = 9,
    /** Probe salts. */
    val probeSalts: Int = 4,
    /** How long each probe direction is flown, seconds (the design's 5-10 s). */
    val probeSeconds: Float = 10f,
    /** Catastrophic: a probe value more than this many SE below the ship's best probe direction ... */
    val probeZ: Double = 5.0,
    /** ... or a death in more than this share of the probe salts, where the best direction has none. */
    val probeDeathShare: Double = 0.5,

    // missiles (§4.3b)
    /** Seconds between salvo tests. */
    val salvoEvery: Float = 5f,
    /** Most focus targets tested per salvo test (the ones with the most assigned gun dps, decision S4). */
    val salvoTargets: Int = 3,
    /** Salts of each salvo test's paired with / without comparison. */
    val salvoSalts: Int = 8,
    /** The spike rule: the gain above the mean + [spikeSd] SD of the last [spikeWindow] tests' gains. */
    val spikeWindow: Int = 10,
    val spikeSd: Double = 2.0,
    /** The bank rule: at least this many ships with a banked salvo ... */
    val bankShips: Int = 3,
    /** ... or ships holding this share of the fleet's missile damage. */
    val bankShare: Double = 1.0 / 3.0,
    /** Salvos of debt a weapon may run per weapon. */
    val debtLimit: Double = 1.0,
    /** Arrival spread, seconds, above which the launch offsets are corrected from the sim's own flight times. */
    val totSpread: Float = 0.5f,
    /** The battle's cap, seconds (the expected rest of the battle is capped at this minus the time elapsed). */
    val battleCap: Float = 600f,
) {
    /** Each decision point's step length, seconds (the last one to the horizon). */
    fun stepLength(node: Int): Float = (if (node + 1 < nodes.size) nodes[node + 1] else horizon) - nodes[node]

    fun describe(): String = "nodes=${nodes.joinToString("/")} horizon=$horizon sims=$sims assignH=$assignHorizon k=$k " +
        "fastest=${fastest.joinToString("/")} clusterTime=$clusterTime attackDirs=$attackDirs vetoDt=$vetoDt vetoPad=$vetoPad " +
        "replaceZ=$replaceZ replaceMinSalts=$replaceMinSalts dropZ=$dropZ raceMaxSalts=$raceMaxSalts maxPasses=$maxPasses " +
        "probeSims=$probeSims probeSalts=$probeSalts probeSeconds=$probeSeconds probeZ=$probeZ probeDeathShare=$probeDeathShare " +
        "salvoEvery=$salvoEvery salvoTargets=$salvoTargets salvoSalts=$salvoSalts spikeWindow=$spikeWindow spikeSd=$spikeSd bankShips=$bankShips " +
        "bankShare=$bankShare debtLimit=$debtLimit totSpread=$totSpread battleCap=$battleCap"
}
