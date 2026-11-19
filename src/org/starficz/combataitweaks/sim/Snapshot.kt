package org.starficz.combataitweaks.sim

// Pure: no game API, compiled into the unit tests and the detached runner.

/**
 * One forecast batch's full input (docs/vanilla-sim-plan.md): what [World] and [FleetSim] were given, and CAT's commit
 * state, so the batch can be replayed outside the game and scored against the trace that followed it. Written in
 * traced games next to the trace (TraceRecorder), one JSON line per snapshot.
 *
 * @param time the game time of the capture (the plan records' `snap`).
 * @param cat CAT's ships (the commit plan's), [falling] those falling back (sticky), [schedules] each one's settled
 * commit schedule from the batch (absent when the snapshot is taken before it lands). [extraDefenses] and
 * [extraPointDefense] are the ships the batch didn't capture defences for (it only takes those near CAT's ships): the
 * vanilla sim needs every ship's ([fullInputs]); [inputs] stays the batch's own, so a replay matches the game's.
 */
class Snapshot(
    val time: Float,
    val ships: List<SimShip>,
    val params: SimParams,
    val targetingRadius: Map<String, Map<String, Float>>,
    val ownTargetRadius: Map<String, Map<String, Float>>,
    val inputs: DamageInputs,
    val cat: Set<String>,
    val falling: Set<String> = emptySet(),
    val schedules: Map<String, Schedule> = emptyMap(),
    val extraDefenses: Map<String, SimDefense> = emptyMap(),
    val extraPointDefense: Map<String, PointDefense> = emptyMap(),
    /** The game's tuning when captured ([Tuning.describe]); a replay runs under it ([Tuning.apply]). */
    val settings: String = "",
    /** Every ship's vanilla AI inputs ([VanillaInfo]), for the vanilla-mimic sim; empty in older snapshots. */
    val vanilla: Map<String, VanillaInfo> = emptyMap(),
    /** Half the map's width and height (the map spans -half..half); 0: unknown (older snapshots). */
    val mapHalfW: Float = 0f,
    val mapHalfH: Float = 0f,
) {
    fun world(): World = World(ships, params, targetingRadius, ownTargetRadius)

    /** This snapshot with other commit schedules (the commit plan's rounds). */
    fun withSchedules(s: Map<String, Schedule>): Snapshot = Snapshot(time, ships, params, targetingRadius,
        ownTargetRadius, inputs, cat, falling, s, extraDefenses, extraPointDefense, settings, vanilla, mapHalfW, mapHalfH)

    /** [inputs] with every ship's defences and point defense ([extraDefenses]). */
    fun fullInputs(): DamageInputs = DamageInputs(inputs.shooters, inputs.shots, inputs.missiles,
        inputs.defenses + extraDefenses, inputs.rules, inputs.pointDefense + extraPointDefense)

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
        w.key("falling").beginArr(); for (id in falling) w.str(id); w.endArr()
        w.key("schedules").beginObj()
        for ((id, s) in schedules) {
            w.key(id).beginObj()
            w.key("retreatAt").num(s.retreatAt); w.key("ventAt").num(s.ventAt); w.key("ventEnd").num(s.ventEnd)
            w.endObj()
        }
        w.endObj()
        w.key("extraDefenses").beginObj()
        for ((id, d) in extraDefenses) { w.key(id); SnapshotCodec.encSimDefense(w, d) }
        w.endObj()
        w.key("extraPointDefense").beginObj()
        for ((id, p) in extraPointDefense) { w.key(id); SnapshotCodec.encPointDefense(w, p) }
        w.endObj()
        w.key("vanilla").beginObj()
        for ((id, v) in vanilla) { w.key(id); SnapshotCodec.encVanillaInfo(w, v) }
        w.endObj()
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
                falling = o.arr("falling").map { it as String }.toSet(),
                schedules = o.obj("schedules").map.mapValues { (_, v) ->
                    @Suppress("UNCHECKED_CAST") val s = JObj(v as Map<String, Any?>)
                    Schedule(s.f("retreatAt"), s.f("ventAt"), s.f("ventEnd"))
                },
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
            )
        }
    }
}
