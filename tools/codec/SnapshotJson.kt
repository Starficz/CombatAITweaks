package org.starficz.combataitweaks.sim.model

// Pure. A snapshot's JSON form (docs/vanilla-sim-plan.md): written by the dev mod's trace recorder, read by the replay
// and the unit tests. Not part of the shipped mod (build-jar compiles src/ only): CAT's AI never encodes or decodes one.

/** The snapshot format's version ([encode] writes it, [decode] requires it). */
const val SNAPSHOT_VERSION = 1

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

fun Snapshot.Companion.decode(json: String): Snapshot {
    val o = JsonR(json).parseObj()
    require(o.s("k") == "snapshot") { "not a snapshot" }
    require(o.i("v") == SNAPSHOT_VERSION) { "snapshot version ${o.i("v")}, expected $SNAPSHOT_VERSION" }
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

fun Snapshot.encode(): String {
    val w = JsonW()
    w.beginObj()
    w.key("k").str("snapshot")
    w.key("v").int(SNAPSHOT_VERSION)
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
