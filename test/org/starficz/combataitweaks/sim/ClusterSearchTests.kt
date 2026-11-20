package org.starficz.combataitweaks.sim

// Unit tests for the branch search's deviations (the user's design, 2026-11-19; docs/v3-design.md §14 "Branch search:
// one deviation per cluster", then the coupling graph): sim/v3/Search.kt (run's rounds, deviation, record / recAt, the
// verification sims recorded, fight sets and couplings).

import org.starficz.combataitweaks.plan.Branch
import org.starficz.combataitweaks.plan.Search
import org.starficz.combataitweaks.sim.damage.*
import org.starficz.combataitweaks.sim.model.*

private fun clusterDefense(id: String, owner: Int, flux: Float = 0f) = SimDefense(
    shipId = id, hullClass = HullClass.FRIGATE, isDrone = false, collisionRadius = 50f, hitRadius = 50f, timeMult = 1f,
    shield = ShieldKind.FRONT, shieldArc = 90f, shieldOffset = 0f, shieldOn = true, shieldActiveArc = 90f,
    unfoldTime = 0.5f, upkeep = 0f, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
    shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
    flux = flux, hardFlux = flux, maxFlux = 1000f, dissipation = 100f, hardFluxDissipationFraction = 0f,
    ventRate = 500f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
    kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
    armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = 1000f, maxHull = 1000f,
    modules = emptyList(), owner = owner, system = null,
)

/** A 10 s result for [id] losing [hull] by the end. */
private fun clusterResult(id: String, hull: Float): VanillaSim.Result {
    val steps = 200
    val o = DefenseOutcome(steps)
    for (i in 0 until steps) o.hullLost[i] = hull * (i + 1) / steps
    return VanillaSim.Result(0, Timeline(steps), o, 1000f, emptyList(), defense = clusterDefense(id, 0),
        rawAll = FloatArray(steps), dealtAll = FloatArray(steps))
}

/**
 * Unarmed ships (nothing can hurt anyone, so every branch settles on its first try): CAT P1 and P2 300 apart (one
 * cluster), Q1 10,000 away (its own); each shielded with 30 % (hard) flux, so hold, both bleeds and vent; one enemy far off.
 */
private fun clusterSnap(time: Float): Snapshot {
    val ships = listOf(ship("P1", 0, x = 0f, y = 0f), ship("P2", 0, x = 0f, y = 300f), ship("Q1", 0, x = 0f, y = 10000f),
        ship("E", 1, x = 5000f, y = 5000f, facing = 180f))
    val defs = mapOf("P1" to clusterDefense("P1", 0, 300f), "P2" to clusterDefense("P2", 0, 300f),
        "Q1" to clusterDefense("Q1", 0, 300f), "E" to clusterDefense("E", 1))
    return Snapshot(time, ships, SimParams(200), emptyMap(), emptyMap(),
        DamageInputs(emptyList(), emptyList(), emptyList(), defs), setOf("P1", "P2", "Q1"))
}

internal fun clusterSearchTests() {
    // unarmed ships, the enemy far off: no ship shares an enemy with another, so every ship may deviate in any sim
    val s = Search(useMargin = false)
    val steps = ArrayList<Search.Step>()
    val n = s.run(clusterSnap(0f), 12) { steps += it }
    fun off(st: Search.Step) = st.branch.filter { (id, b) -> b != st.chosen[id] }.keys
    check(steps.all { off(it) == it.deviators }, "cluster search: the steps list the deviating ships")
    // rounds of 4 (four branches): the first of each flies the chosen branches
    check(steps.filter { (it.sim - 1) % 4 == 0 }.all { off(it).isEmpty() }, "cluster search: each round opens with the chosen branches") {
        steps.joinToString { "${it.sim}:${off(it)}" } }
    check(steps.any { st -> off(st).count { it in setOf("P1", "P2") } == 2 && "Q1" in off(st) },
        "cluster search: ships sharing no enemy deviate in the same sim")
    val tried = steps.flatMap { st -> off(st).map { it + st.branch[it]!!.code } }.toSet()
    check(tried.containsAll(listOf("P1b", "P1B", "P1v", "P2b", "P2B", "P2v", "Q1b", "Q1B", "Q1v")), "cluster search: every ship's other branches tried") { "$tried" }
    check(n == 4 && listOf("P1", "P2", "Q1").all { id -> Branch.entries.all { s.done(id, it) } },
        "cluster search: settles in one round when every branch settles on its first try") { "sims $n" }

    // clean evidence: a record from a sim with a coupled ship off its branch doesn't move the mean while a clean one exists
    val e = Search(useMargin = false)
    e.run(clusterSnap(0f), 12)
    val t = e.published()["P1"]!!
    val before = e.lossOf("P1", Branch.HOLD)!!
    e.record(Branch.HOLD, "P1", t, mapOf("P1" to clusterResult("P1", 900f)), clean = false)
    check(e.lossOf("P1", Branch.HOLD) == before, "cluster search: a contaminated record is ignored next to clean ones") {
        "${e.lossOf("P1", Branch.HOLD)} vs $before" }
    e.record(Branch.HOLD, "P1", t, mapOf("P1" to clusterResult("P1", 900f)), clean = true)
    check(e.lossOf("P1", Branch.HOLD)!! > before, "cluster search: a clean record counts")
    // the verification's sims are recorded: the plan's own sim (here with the rule tests) adds a clean result
    val v = Search(useMargin = false)
    v.run(clusterSnap(0f), 12)
    val c0 = v.recordAt("Q1", v.chosenOf("Q1"))!![1]
    val ran = v.verify(clusterSnap(0f), 100)
    check(ran > 0 && v.recordAt("Q1", v.chosenOf("Q1"))!![1] == c0 + 1f, "cluster search: the plan's own sim is recorded clean") {
        "sims $ran, clean count $c0 -> ${v.recordAt("Q1", v.chosenOf("Q1"))!![1]}" }

    fightClusterTests()
    couplingTests()
}

/**
 * A spread line: CAT P1 and P2 300 apart facing enemy E1 1,000 off, Q1 2,500 along the line facing E2 (E1 2,350 from
 * E2): one cluster by the ally radius (3,000), two fights. Reach 700, top speeds 150.
 */
private fun lineSnap(qTarget: String? = null): Snapshot {
    val ships = listOf(ship("P1", 0, x = 0f, y = 0f), ship("P2", 0, x = 0f, y = 300f),
        ship("Q1", 0, x = 0f, y = 2500f, maneuverTarget = qTarget),
        ship("E1", 1, x = 1000f, y = 150f, facing = 180f), ship("E2", 1, x = 1000f, y = 2500f, facing = 180f))
    val defs = mapOf("P1" to clusterDefense("P1", 0, 300f), "P2" to clusterDefense("P2", 0, 300f),
        "Q1" to clusterDefense("Q1", 0, 300f), "E1" to clusterDefense("E1", 1), "E2" to clusterDefense("E2", 1))
    return Snapshot(0f, ships, SimParams(200), emptyMap(), emptyMap(),
        DamageInputs(emptyList(), emptyList(), emptyList(), defs), setOf("P1", "P2", "Q1"))
}

private fun fightClusterTests() {
    val snap = lineSnap()
    val byId = snap.ships.associateBy { it.id }
    val s = Search(useMargin = false)
    val ally = s.clusters(snap, byId)
    check(ally["P1"] == ally["Q1"], "fight clusters: setup, the ally radius puts the whole line in one cluster")
    val f = s.fightClusters(snap, byId, 3f, emptyMap())
    check(f["P1"] == f["P2"] && f["P1"] != f["Q1"], "fight clusters: ships facing different enemies split") { "$f" }
    val far = s.fightClusters(snap, byId, 10f, emptyMap())
    check(far["P1"] == far["Q1"], "fight clusters: a longer closing time joins them (E2 within reach + 10 s of P2)")
    val t = s.fightClusters(lineSnap(qTarget = "E1"), lineSnap(qTarget = "E1").ships.associateBy { it.id }, 3f, emptyMap())
    check(t["P1"] == t["Q1"], "fight clusters: a shared target joins them (Q1's maneuver target E1)")
    check(s.fightClusters(snap, byId, 3f, mapOf("Q1" to "E1"))["Q1"] == f["P1"], "fight clusters: so does the previous plan's target")
}

/**
 * A chain: CAT A, B, C 1,200 apart along a line, reach 1,000; enemy E1 within reach of A and B, E2 of B and C. One fight
 * cluster by single linkage, but A and C share no enemy.
 */
private fun chainSnap(): Snapshot {
    val ships = listOf(ship("A", 0, x = 0f, y = 0f, reach = 1000f), ship("B", 0, x = 0f, y = 1200f, reach = 1000f),
        ship("C", 0, x = 0f, y = 2400f, reach = 1000f),
        ship("E1", 1, x = 700f, y = 600f, facing = 180f), ship("E2", 1, x = 700f, y = 1800f, facing = 180f))
    val defs = mapOf("A" to clusterDefense("A", 0, 300f), "B" to clusterDefense("B", 0, 300f), "C" to clusterDefense("C", 0, 300f),
        "E1" to clusterDefense("E1", 1), "E2" to clusterDefense("E2", 1))
    return Snapshot(0f, ships, SimParams(200), emptyMap(), emptyMap(),
        DamageInputs(emptyList(), emptyList(), emptyList(), defs), setOf("A", "B", "C"))
}

internal fun couplingTests() {
    val snap = chainSnap()
    val byId = snap.ships.associateBy { it.id }
    val s = Search(useMargin = false)
    val f = s.fightClusters(snap, byId, 0f, emptyMap(), false)
    check(f["A"] == f["C"], "coupling: setup, single linkage chains A - B - C into one cluster")
    val c = s.couplings(s.fightSets(snap, byId, 0f, emptyMap(), false))
    check(c["A"] == setOf("B") && c["B"] == setOf("A", "C") && c["C"] == setOf("B"), "coupling: A and C share no enemy") { "$c" }
    val steps = ArrayList<Search.Step>()
    s.run(snap, 12) { steps += it }
    check(steps.all { st -> !("B" in st.deviators && (st.deviators.size > 1)) }, "coupling: B never deviates with a ship it shares an enemy with")
    val ac = steps.firstOrNull { "A" in it.deviators && "C" in it.deviators }
    check(ac != null, "coupling: A and C deviate in the same sim") { steps.joinToString { "${it.sim}:${it.deviators}" } }
    if (ac != null) check(s.isClean("A", ac.deviators) && !s.isClean("B", ac.deviators), "coupling: A's result clean there, B's not")
}
