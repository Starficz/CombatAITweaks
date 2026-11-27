package org.starficz.combataitweaks.sim

import org.starficz.combataitweaks.sim.model.*

// Pure. A debugging aid for the detached runner: one ship's weapon states printed during a sim run. Off (null) in
// the game; the runner sets it from REPLAY_DEBUG_SHIP for the snapshot it wants (REPLAY_DEBUG_SNAP).

object SimDebug {
    /**
     * Diagnostics on (the replay and the unit tests set it before any sim; false in the game): CAT ships' defence
     * outcomes keep their per-step detail arrays (DefenseOutcome.shieldUp, shieldFlux, ...) and every ship's the
     * shield-raise audit tallies. Neither feeds a decision. Not volatile: set once, before the sims' threads start.
     */
    @JvmField var diagnostics = false
    /**
     * The executor's sim log ([org.starficz.combataitweaks.sim.vanilla.DirectSim]): one line per missile launch fired
     * (late ones with their delay), dropped, and per emergency override; null: off. Tools and tests set it.
     */
    @Volatile @JvmField var directLog: ((String) -> Unit)? = null
    /**
     * The executor's per-step record for the offline checks (tools/replay/DirectCheck.kt): ship id, sim time, facing,
     * the commanded heading (NaN: none), the direction flown (degrees off the facing), velocity, this step's top speed;
     * null: off.
     */
    @Volatile @JvmField var directStep: ((String, Float, Float, Float, Float, Float, Float, Float) -> Unit)? = null
    /** Id prefix of the ship whose weapons are printed, or null (off). */
    @Volatile @JvmField var ship: String? = null
    /** Per weapon of the debug ship: [shots, damage] fired in the current sim run (thread-confined: one replay thread). */
    @JvmField val firedByWeapon = java.util.IdentityHashMap<SimWeapon, FloatArray>()
    /** Every ship's defence outcome with detail (shield up, shield flux: REPLAY_SHIPDUMP), not CAT ships' only. */
    @Volatile @JvmField var detailAll = false
    /**
     * REPLAY_SHIPDUMP: raw that landed past the shield, by "shipId|reason" (vent, ovl, phase, arc: up but missed, or the
     * shield AI's reason it is down: [downWhy]); null: off. Thread-confined (one replay thread).
     */
    @JvmField var downRaw: HashMap<String, FloatArray>? = null
    /** Each ship's shield AI reason its shield is down this step (with [downRaw] only). */
    @JvmField val downWhy = HashMap<String, String>()
    /**
     * The runner's REPLAY_SHIPDUMP diagnostics: per ship id, whether it was phased in each sim step (thread-confined;
     * null: off, the game and every other run).
     */
    @JvmField var phaseLog: HashMap<String, BooleanArray>? = null
    /**
     * The runner's REPLAY_SHIPDUMP diagnostics: per ship id, its attack module's plan every 0.5 s ("group:target id
     * prefix", "-" none; null: not run that step). Thread-confined; null: off.
     */
    @JvmField var attackLog: HashMap<String, Array<String?>>? = null
    /**
     * The runner's REPLAY_SHIPDUMP diagnostics: per ship id, its maneuver every 0.5 s (b backing off, P pursuit, s strafe,
     * e escort, m move, r retreat, - none; null: not run that step). Thread-confined; null: off.
     */
    @JvmField var mvLog: HashMap<String, CharArray>? = null
    /** Where the lines go. */
    @JvmField var out: (String) -> Unit = { println(it) }
    /**
     * The detached runner's shield oracle (REPLAY_REALSHIELD): per CAT ship id, its shield wanted up per sim step (the
     * trace's own shield state from the snapshot on); the sim's CAT shield rule follows it instead of deciding. Null in
     * the game and in every other run.
     */
    @Volatile @JvmField var realShield: Map<String, BooleanArray>? = null
    /**
     * The same oracle for vanilla ships (REPLAY_REALSHIELD_VANILLA, the Vanilla models): per vanilla ship id, its trace
     * shield state per sim step; the vanilla shield AIs follow it instead of deciding (raised only when not overloaded,
     * venting or phased). Null in the game and in every other run.
     */
    @Volatile @JvmField var realShieldVanilla: Map<String, BooleanArray>? = null
    /**
     * The runner's chaos test REPLAY_PERTURB=<su> (+ REPLAY_PERTURB_SEED=<k>): every ship but modules starts that far
     * from its captured position, in a direction drawn from its id and the seed; 0: off (the game, every other run).
     */
    @Volatile @JvmField var perturbSu = 0f
    @Volatile @JvmField var perturbSeed = 0
    /**
     * The runner's REPLAY_ORACLE_UNTIL=<s>: vanilla ships' oracle paths (v-oracle-all) hold only for the steps before
     * this one, then they fly their own rules from where the path left them.
     */
    @Volatile @JvmField var oracleSteps = Int.MAX_VALUE

    /** [perturbSu]'s nudge of [body] (the ship [id]'s). */
    fun perturb(id: String, body: org.starficz.combataitweaks.sim.motion.Body) {
        val a = java.util.Random(id.hashCode().toLong() xor perturbSeed.toLong()).nextDouble() * Math.PI * 2.0
        body.x += perturbSu * kotlin.math.cos(a).toFloat(); body.y += perturbSu * kotlin.math.sin(a).toFloat()
    }
    /** The runner's ablation REPLAY_NOFORECAST=1: the sim's CAT shield rule ignores the planner's forecast (seen fire only). */
    @Volatile @JvmField var noForecast = false
    /** The runner's REPLAY_SHIELDWHY=1: the sim's CAT shield rule tallies its reason per step ([DefenseOutcome.upWhy]). */
    @Volatile @JvmField var shieldWhy = false
    /** The runner's ablation REPLAY_FORECASTCAP=<s>: the sim's CAT shield rule reads the forecast at most that far ahead (0: off). */
    @Volatile @JvmField var forecastCap = 0f
    /**
     * The runner's ablation REPLAY_STRAYSHOTS=1: the sim's CAT shield rule also sees hostile projectiles queued for its
     * allies whose path (shooter to the ally) passes within its radius + pad, as the frame AI's FrameAI.threatened sees
     * every hostile projectile near its path whatever it was fired at.
     */
    @Volatile @JvmField var strayShots = false
    /** The runner's ablation REPLAY_REALVENTS=<shift>: per CAT ship id, the steps its real vents started (the sim vents then too). */
    @Volatile @JvmField var realVents: Map<String, BooleanArray>? = null
    /**
     * The runner's ablation REPLAY_REALFORECAST=1: per CAT ship id, the raw that really landed on it from the snapshot
     * on (cumulative per sim step, as [VanillaSim.Result.rawAll]); the sim's CAT shield rule reads it as its predicted
     * fire instead of the planner's forecast (which in a replay is the sim's own run of the same snapshot).
     */
    @Volatile @JvmField var realForecast: Map<String, FloatArray>? = null
    /**
     * The runner's ablation REPLAY_FORECASTSEQ=<fdump of an earlier run>: the forecast the frame AI would hold at each
     * moment, (ship id, seconds from the snapshot, window) -> fire predicted in the window, or null (no data: the
     * planner's forecast as usual). The runner answers from the published plans of this snapshot and the later ones,
     * each from its own snapshot time on (the game re-plans from the real state, so a later plan's forecast needn't
     * match this run's fire).
     */
    @Volatile @JvmField var seqForecast: ((String, Float, Float) -> Boolean?)? = null
}
