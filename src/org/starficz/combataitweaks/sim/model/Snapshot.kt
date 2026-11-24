package org.starficz.combataitweaks.sim.model

import org.starficz.combataitweaks.config.*
import org.starficz.combataitweaks.sim.weapons.*

// Pure: no game API, compiled into the unit tests and the detached runner.

/**
 * The planner's full input at one moment (docs/vanilla-sim-plan.md): the ships, their weapons and defences, and the
 * vanilla AI inputs, so a planner cycle can be replayed outside the game and scored against the trace that followed
 * it. Written in traced games next to the trace (TraceRecorder), one JSON line per snapshot.
 *
 * @param time the game time of the capture.
 * @param cat CAT's ships. [extraDefenses] and [extraPointDefense] are the ships the capture didn't take defences for
 * (it only takes those near CAT's ships): the vanilla sim needs every ship's ([fullInputs]); [inputs] stays the
 * capture's own, so a replay matches the game's.
 *
 * Snapshots before v3.5 also carry `falling` and `schedules` (v2's commit state); [decode] ignores them.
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
            inputs.defenses + extraDefenses, inputs.rules, inputs.pointDefense + extraPointDefense)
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

    fun encode(): String {
        val w = JsonW()
        w.beginObj()
        w.key("k").str("snapshot")
        w.key("v").int(VERSION)
        w.key("time").num(time)
        w.key("settings").str(settings)
        w.key("mapW").num(mapHalfW); w.key("mapH").num(mapHalfH)
        w.key("ships").beginArr(); for (s in ships) SnapshotCodec.encSimShip(w, s); w.endArr()
        w.key("params"); SnapshotCodec.encSimParams(w, params)
        w.key("targetingRadius"); radii(w, targetingRadius)
        w.key("ownTargetRadius"); radii(w, ownTargetRadius)
        w.key("inputs"); SnapshotCodec.encDamageInputs(w, inputs)
        w.key("cat").beginArr(); for (id in cat) w.str(id); w.endArr()
        w.key("extraDefenses").beginObj()
        for ((id, d) in extraDefenses) { w.key(id); SnapshotCodec.encSimDefense(w, d) }
        w.endObj()
        w.key("extraPointDefense").beginObj()
        for ((id, p) in extraPointDefense) { w.key(id); SnapshotCodec.encPointDefense(w, p) }
        w.endObj()
        w.key("vanilla").beginObj()
        for ((id, v) in vanilla) { w.key(id); SnapshotCodec.encVanillaInfo(w, v) }
        w.endObj()
        if (obstacles.isNotEmpty()) { w.key("obstacles").beginArr(); for (o in obstacles) SnapshotCodec.encObstacle(w, o); w.endArr() }
        if (avoid0.isNotEmpty()) { w.key("avoid0").beginArr(); for (id in avoid0) w.str(id); w.endArr() }
        if (avoid1.isNotEmpty()) { w.key("avoid1").beginArr(); for (id in avoid1) w.str(id); w.endArr() }
        if (objectives.isNotEmpty()) { w.key("objectives").beginArr(); for (x in objectives) SnapshotCodec.encObjectiveInfo(w, x); w.endArr() }
        if (aitSettings.isNotEmpty()) {
            w.key("aitSettings").beginObj()
            for ((k, v) in aitSettings) w.key(k).str(v)
            w.endObj()
        }
        w.endObj()
        return w.toString()
    }

    companion object {
        const val VERSION = 1

        private fun radii(w: JsonW, m: Map<String, Map<String, Float>>) {
            w.beginObj()
            for ((a, inner) in m) {
                w.key(a).beginObj()
                for ((b, r) in inner) w.key(b).num(r)
                w.endObj()
            }
            w.endObj()
        }

        @Suppress("UNCHECKED_CAST")
        private fun radii(o: JObj): Map<String, Map<String, Float>> =
            o.map.mapValues { (_, inner) -> (inner as Map<String, Any?>).mapValues { (_, r) -> JObj.toFloat(r) } }

        fun decode(json: String): Snapshot {
            val o = JsonR(json).parseObj()
            require(o.s("k") == "snapshot") { "not a snapshot" }
            require(o.i("v") == VERSION) { "snapshot version ${o.i("v")}, expected $VERSION" }
            return Snapshot(
                time = o.f("time"),
                settings = o.s("settings"),
                ships = o.objs("ships").map { SnapshotCodec.decSimShip(it) },
                params = SnapshotCodec.decSimParams(o.obj("params")),
                targetingRadius = radii(o.obj("targetingRadius")),
                ownTargetRadius = radii(o.obj("ownTargetRadius")),
                inputs = SnapshotCodec.decDamageInputs(o.obj("inputs")),
                cat = o.arr("cat").map { it as String }.toSet(),
                extraDefenses = o.obj("extraDefenses").map.mapValues { (_, v) ->
                    @Suppress("UNCHECKED_CAST") SnapshotCodec.decSimDefense(JObj(v as Map<String, Any?>))
                },
                extraPointDefense = o.obj("extraPointDefense").map.mapValues { (_, v) ->
                    @Suppress("UNCHECKED_CAST") SnapshotCodec.decPointDefense(JObj(v as Map<String, Any?>))
                },
                vanilla = if (!o.has("vanilla")) emptyMap() else o.obj("vanilla").map.mapValues { (_, v) ->
                    @Suppress("UNCHECKED_CAST") SnapshotCodec.decVanillaInfo(JObj(v as Map<String, Any?>))
                },
                mapHalfW = if (o.has("mapW")) o.f("mapW") else 0f,
                mapHalfH = if (o.has("mapH")) o.f("mapH") else 0f,
                obstacles = if (o.has("obstacles")) o.objs("obstacles").map { SnapshotCodec.decObstacle(it) } else emptyList(),
                avoid0 = if (o.has("avoid0")) o.arr("avoid0").map { it as String } else emptyList(),
                avoid1 = if (o.has("avoid1")) o.arr("avoid1").map { it as String } else emptyList(),
                aitSettings = if (o.has("aitSettings")) o.obj("aitSettings").map.mapValues { (_, v) -> v as String } else emptyMap(),
                objectives = if (o.has("objectives")) o.objs("objectives").map { SnapshotCodec.decObjectiveInfo(it) } else emptyList(),
            )
        }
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
