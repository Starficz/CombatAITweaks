package org.starficz.combataitweaks.sim.model

import org.starficz.combataitweaks.config.*
import org.starficz.combataitweaks.sim.weapons.*

// Pure: no game API, compiled into the unit tests and the detached runner.

/**
 * The planner's full input at one moment (docs/vanilla-sim-plan.md): the ships, their weapons and defences, and the
 * vanilla AI inputs, so a planner cycle can be replayed outside the game and scored against the trace that followed
 * it. Written in traced games next to the trace (the dev mod's TraceRecorder), one JSON line per snapshot
 * (tools/codec/SnapshotJson.kt).
 *
 * @param time the game time of the capture.
 * @param cat CAT's ships. [extraDefenses] and [extraPointDefense] are the ships the capture didn't take defences for
 * (it only takes those near CAT's ships): the vanilla sim needs every ship's ([fullInputs]); [inputs] stays the
 * capture's own, so a replay matches the game's.
 *
 * Snapshots before v3.5 also carry `falling` and `schedules` (v2's commit state); decode ignores them.
 */
class Snapshot(
    val time: Float,
    val ships: List<SimShip>,
    val params: SimParams,
    val targetingRadius: Map<String, Map<String, Float>>,
    val ownTargetRadius: Map<String, Map<String, Float>>,
    val inputs: DamageInputs,
    val cat: Set<String>,
    val extraDefenses: Map<String, SimDefense> = emptyMap(),
    val extraPointDefense: Map<String, PointDefense> = emptyMap(),
    /** The game's tuning when captured ([Tuning.describe]); a replay runs under it ([Tuning.apply]). */
    val settings: String = "",
    /** Every ship's vanilla AI inputs ([VanillaInfo]), for the vanilla-mimic sim; empty in older snapshots. */
    val vanilla: Map<String, VanillaInfo> = emptyMap(),
    /** Half the map's width and height (the map spans -half..half); 0: unknown (older snapshots). */
    val mapHalfW: Float = 0f,
    val mapHalfH: Float = 0f,
    /** Hulks on the field at the capture ([Obstacle]); empty in older snapshots. */
    val obstacles: List<Obstacle> = emptyList(),
    /**
     * Each side's AVOID task targets (CombatTaskManagerAPI.getAllAssignments, type AVOID: the enemy ships it orders
     * its ships to keep away from), by owner 0 / 1; empty in older snapshots.
     */
    val avoid0: List<String> = emptyList(),
    val avoid1: List<String> = emptyList(),
    /** AI Tweaks LunaLib settings when `aitweaks` is enabled; empty when disabled or older snapshots. */
    val aitSettings: Map<String, String> = emptyMap(),
    /** The battle's objectives (CombatEngineAPI.getObjectives); empty in older snapshots and battles without any. */
    val objectives: List<ObjectiveInfo> = emptyList(),
) {
    /** [inputs] with every ship's defences and point defense ([extraDefenses]). */
    @delegate:Transient
    private val fullInputsCache: DamageInputs by lazy(LazyThreadSafetyMode.PUBLICATION) {
        DamageInputs(inputs.shooters, inputs.shots, inputs.missiles,
            inputs.defenses + extraDefenses, inputs.rules, inputs.pointDefense + extraPointDefense, inputs.flares)
    }

    fun fullInputs(): DamageInputs = fullInputsCache

    /** Per-ship [VanillaRanges] (pure function of `vanilla[id]` and collision radius), built once per snapshot. */
    @delegate:Transient
    internal val vanillaRangesCache: Map<String, VanillaRanges> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        if (vanilla.isEmpty()) emptyMap()
        else HashMap<String, VanillaRanges>(vanilla.size * 2).also { out ->
            for (s in ships) vanilla[s.id]?.let { out[s.id] = VanillaRanges(it, s.collisionRadius) }
        }
    }

    /** Per-ship AI Tweaks weapon groups ([org.starficz.combataitweaks.sim.vanilla.findAitGroups]), shared across sims. */
    @Transient
    internal val aitGroupsByShip = java.util.concurrent.ConcurrentHashMap<String, List<org.starficz.combataitweaks.sim.vanilla.AitWeaponGroup>>()

    /** Per-ship threat weapon tables (immutable function of [inputs.shooterById]), built once per snapshot. */
    @delegate:Transient
    internal val threatWeaponCache: Map<String, ThreatWeaponTable> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val m = HashMap<String, ThreatWeaponTable>(inputs.shooters.size * 2)
        for (sh in inputs.shooters) {
            var n = 0
            for (w in sh.weapons) if (!w.pd) n++
            if (n == 0) {
                m[sh.shipId] = ThreatWeaponTable.EMPTY
                continue
            }
            val tw = FloatArray(n * 2)
            var wi = 0
            for (w in sh.weapons) if (!w.pd) {
                tw[wi++] = w.range
                tw[wi++] = when (w.size) { 3 -> 4f; 2 -> 2f; else -> 1f }
            }
            val order = (0 until n).sortedByDescending { tw[2 * it] * 1.05f }
            val reach = FloatArray(n) { tw[2 * order[it]] * 1.05f }
            val cum = FloatArray(n)
            var sum = 0f
            for (q in 0 until n) { sum += tw[2 * order[q] + 1]; cum[q] = sum }
            m[sh.shipId] = ThreatWeaponTable(tw, reach, cum)
        }
        m
    }

    /** Its JSON form: [encode] and [decode] in tools/codec (not shipped: the trace and the replay need them). */
    companion object
}

/** Precomputed per-shooter non-PD weapon ranges/weights for VanillaSim's threat evaluator & omniAim. */
internal class ThreatWeaponTable(
    @JvmField val weapons: FloatArray,
    @JvmField val reach: FloatArray,
    @JvmField val cum: FloatArray,
) {
    companion object {
        private val EMPTY_F = FloatArray(0)
        val EMPTY = ThreatWeaponTable(EMPTY_F, EMPTY_F, EMPTY_F)
    }
}

/**
 * One battle objective at the snapshot (BattleObjectiveAPI): where it is, who holds it (owner 0 / 1; 100 neutral, as
 * the API reports it), its type (nav_buoy, sensor_array, comm_relay...) and importance. Capture progress isn't in the
 * API (read by reflection: [progress] and on); the trace's `obj` records give when the owner changes.
 */
class ObjectiveInfo(
    val id: String,
    val x: Float,
    val y: Float,
    val owner: Int,
    val type: String,
    /** No sim reader: no longer captured (""), kept so older snapshots decode. */
    val importance: String = "",
    /**
     * Its capture state, private in vanilla (entities/BattleObjective.java, RC7; [ObjectiveCapture]): [progress] seconds
     * of [capTime] (10) toward [capSide]'s capture (`capProgress`, :38, :170-183; `capOwner`, 100 none, :41, :146-148),
     * moving by [capDir] (+1 toward capSide, -1 back, 0 still; `capDir`, re-decided once a second, :145-167) x [capRate]
     * per second (`controllerCapRate`: the best ship_objective_cap_rate_mult on the side holding it alone, :117-142);
     * [checkIn]: seconds to that next once-a-second check (`capIntervalTracker`, :104-105). progress, capTime, capRate,
     * checkIn -1 and capSide -1: unknown (older snapshots, or the capture is off).
     */
    val progress: Float = -1f,
    val capTime: Float = -1f,
    val capSide: Int = -1,
    val capDir: Float = 0f,
    val capRate: Float = -1f,
    val checkIn: Float = -1f,
)
