package org.starficz.combataitweaks.sim

// Unit tests for v3's net value and target rules (docs/v3-design.md §14 "Net value and target rules"):
// sim/v3/Judge.kt (ownCost, net), sim/v3/Targeting.kt (TargetScene), VanillaSim.CatSteering (the rules in a sim),
// sim/v3/Search.kt (ruleAccepted, ruleMoves, the rule test keeping closest).

import org.starficz.combataitweaks.sim.v3.CatPolicy
import org.starficz.combataitweaks.sim.v3.Judge
import org.starficz.combataitweaks.sim.v3.Search
import org.starficz.combataitweaks.sim.v3.TargetRule
import org.starficz.combataitweaks.sim.v3.TargetScene
import org.starficz.combataitweaks.sim.v3.netMargin
import org.starficz.combataitweaks.sim.v3.ruleAccepted

private fun netDefense(id: String, owner: Int, hull: Float = 1000f, maxHull: Float = 1000f, flux: Float = 0f,
                       overload: Float = 0f, venting: Boolean = false, shield: ShieldKind = ShieldKind.FRONT) = SimDefense(
    shipId = id, hullClass = HullClass.FRIGATE, isDrone = false, collisionRadius = 50f, hitRadius = 50f, timeMult = 1f,
    shield = shield, shieldArc = 90f, shieldOffset = 0f, shieldOn = shield != ShieldKind.NONE, shieldActiveArc = 90f,
    unfoldTime = 0.5f, upkeep = 0f, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
    shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
    flux = flux, hardFlux = flux, maxFlux = 1000f, dissipation = 100f, hardFluxDissipationFraction = 0f,
    ventRate = 500f, isVenting = venting, overloadLeft = overload, overloadTimeMod = Bonus.NONE,
    kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
    armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = hull, maxHull = maxHull,
    modules = emptyList(), owner = owner, system = null,
)

/** One ship's 10 s result losing [armor] and [hull] by the end (and [rawBy] landed on it by shooter). */
private fun netResult(id: String, owner: Int, armor: Float, hull: Float, def: SimDefense = netDefense(id, owner),
                      rawBy: Map<String, Float> = emptyMap()): VanillaSim.Result {
    val steps = 200
    val o = DefenseOutcome(steps)
    for (i in 0 until steps) { o.armorLost[i] = armor * (i + 1) / steps; o.hullLost[i] = hull * (i + 1) / steps }
    return VanillaSim.Result(owner, Timeline(steps), o, 1000f, emptyList(), rawBy = rawBy, defense = def,
        rawAll = FloatArray(steps), dealtAll = FloatArray(steps))
}

internal fun netValueTests() {
    // own cost: armor 0.5, hull 4 (flat), death 3 x worth (worth = 1000 x 3 + 0 armor = 3000)
    fun cost(armor: Float, hull: Float, def: SimDefense = netDefense("P", 0), ramp: Float = 0f) =
        Judge.ownCost("P", mapOf("P" to netResult("P", 0, armor, hull, def)), 0.5f, 4f, ramp, 3f)
    near(cost(100f, 0f), 50f, 1e-3f, "net value: armor costs 0.5 a point (a resource)")
    near(cost(0f, 100f), 400f, 1e-3f, "net value: hull costs 4 a point (a buffer)")
    check(cost(0f, 100f) > 7f * cost(100f, 0f), "net value: hull costs far more than armor") { "${cost(0f, 100f)} vs ${cost(100f, 0f)}" }
    near(cost(0f, 1000f), 4000f + 9000f, 1e-2f, "net value: dying adds 3 x its worth")
    check(cost(0f, 1000f) > 3f * cost(0f, 900f), "net value: death outweighs the hull it costs") { "${cost(0f, 1000f)} vs ${cost(0f, 900f)}" }
    // the ramp: the same 100 hull costs more from a ship at 30 % hull than from a full one
    val full = cost(0f, 100f, ramp = 1f)
    val low = cost(0f, 100f, netDefense("P", 0, hull = 300f), ramp = 1f)
    near(full, 4f * (100f + 1000f * (0.1f * 0.1f) / 2f), 1e-2f, "net value: ramp 1, the first 10 % of hull")
    check(low > 1.5f * full, "net value: hull costs more as the buffer runs out") { "$low vs $full" }
    near(Judge.hullCost(1000f, 1000f, 1000f, 4f, 1f), 6000f, 1e-2f, "net value: all the hull with ramp 1 costs 1.5 x flat")
    // net = dealt - own cost: P landed all the raw on E, which lost 200 armor + 300 hull (not dead)
    val e = netResult("E", 1, 200f, 300f, rawBy = mapOf("P" to 1000f))
    val r = mapOf("P" to netResult("P", 0, 100f, 50f), "E" to e)
    near(Judge.dealtAtEnd("P", r), 500f, 1e-2f, "net value: dealt is its share of the enemy's armor + hull")
    near(Judge.net("P", r), 500f - Judge.ownCost("P", r), 1e-2f, "net value: net is dealt less own cost")
    check(Judge.net("Q", r) == Float.NEGATIVE_INFINITY, "net value: a ship not simmed is worth nothing")
    near(netMargin(10000f), 1500f, 1e-2f, "net value: the margin scales with the numbers (15 %)")
    near(netMargin(100f), 150f, 1e-2f, "net value: the margin's floor")

    targetRuleTests()
    targetRuleSimTests()
    ruleSearchTests()
}

/**
 * A hand-made scene: CAT shooter 0 at the origin (reach 700, dps 100); enemies 1 (300 away, full, 2,000 effective
 * HP), 2 (900, overloaded), 3 (1,000, 20 % hull), 4 (1,500: beyond reach + 500, nearly dead).
 */
private fun scene(): TargetScene {
    val sc = TargetScene(5)
    fun put(k: Int, x: Float, owner: Int, hull: Float, effHp: Float, down: Boolean = false, flux: Float = 0f) {
        sc.x[k] = x; sc.y[k] = 0f; sc.radius[k] = 50f; sc.owner[k] = owner; sc.alive[k] = true
        sc.down[k] = down; sc.shielded[k] = true; sc.flux[k] = flux; sc.hullLevel[k] = hull; sc.effHp[k] = effHp
        sc.reach[k] = 700f; sc.dps[k] = 100f; sc.speed[k] = 150f
    }
    put(0, 0f, 0, 1f, 3000f); sc.cat[0] = true
    put(1, 350f, 1, 1f, 2000f)
    put(2, 950f, 1, 1f, 1500f, down = true)
    put(3, 1050f, 1, 0.2f, 300f, flux = 0.5f)
    put(4, 1550f, 1, 0.05f, 50f)
    sc.prepare()
    return sc
}

private fun targetRuleTests() {
    val sc = scene()
    check(sc.pick(TargetRule.CLOSEST, 0, -1) == -1, "target rules: closest leaves the pick to the sim's closest")
    check(sc.pick(TargetRule.VULNERABLE, 0, -1) == 2, "target rules: vulnerable takes the overloaded enemy") { "${sc.pick(TargetRule.VULNERABLE, 0, -1)}" }
    check(sc.pick(TargetRule.QUICK_KILL, 0, -1) == 3, "target rules: quick kill takes the least effective HP in reach") { "${sc.pick(TargetRule.QUICK_KILL, 0, -1)}" }
    check(!sc.inReach(0, 4) && sc.pick(TargetRule.QUICK_KILL, 0, -1) != 4, "target rules: nothing beyond reach + 500")
    // nothing in reach: the rule gives way to closest
    sc.x[1] = 5000f; sc.x[2] = 5000f; sc.x[3] = 5000f; sc.x[4] = 5000f
    check(sc.pick(TargetRule.VULNERABLE, 0, -1) == -1, "target rules: none in reach falls back to closest")
    // stickiness: two equal enemies, the current one is kept
    val st = scene()
    st.down[2] = false; st.hullLevel[3] = 1f; st.flux[3] = 0f; st.effHp[3] = 1500f; st.x[3] = 950f
    check(st.pick(TargetRule.QUICK_KILL, 0, 3) == 3 && st.pick(TargetRule.QUICK_KILL, 0, 2) == 2,
        "target rules: of two equal targets the current one is kept")

    // FOCUS: shooters A (0) and B (1) 400 apart; enemy 2 (2,000 HP) reached by A only, 3 (2,600) by both, 4
    // (2,000) by B only. Alone, each takes its own 2,000; focus: 2,600 over both ships' dps beats 2,000 over one.
    val f = TargetScene(5)
    fun put(k: Int, x: Float, y: Float, owner: Int, effHp: Float) {
        f.x[k] = x; f.y[k] = y; f.radius[k] = 50f; f.owner[k] = owner; f.alive[k] = true; f.hullLevel[k] = 1f
        f.effHp[k] = effHp; f.reach[k] = 600f; f.dps[k] = 100f; f.speed[k] = 150f; f.shielded[k] = true
    }
    put(0, 0f, 0f, 0, 3000f); f.cat[0] = true
    put(1, 0f, 400f, 0, 3000f); f.cat[1] = true
    put(2, 900f, -500f, 1, 2000f)
    put(3, 900f, 200f, 1, 2600f)
    put(4, 900f, 900f, 1, 2000f)
    f.prepare()
    val qa = f.pick(TargetRule.QUICK_KILL, 0, -1); val qb = f.pick(TargetRule.QUICK_KILL, 1, -1)
    check(qa == 2 && qb == 4, "target rules: quick kill alone splits the two ships") { "A $qa B $qb" }
    val fa = f.pick(TargetRule.FOCUS, 0, -1); val fb = f.pick(TargetRule.FOCUS, 1, -1)
    check(fa == 3 && fb == 3, "target rules: focus gives two nearby ships the same target") { "A $fa B $fb" }
}

/** The rules inside a sim: two CAT frigates P1, P2 side by side; enemies near (full) and farther (low hull). */
private fun targetRuleSimTests() {
    fun t0(rule: TargetRule): Pair<String?, String?> {
        val ships = listOf(ship("P1", 0, x = 0f, y = 0f), ship("P2", 0, x = 0f, y = 300f),
            ship("N", 1, x = 400f, y = 150f, facing = 180f), ship("L", 1, x = 900f, y = 150f, facing = 180f))
        val defs = mapOf("P1" to netDefense("P1", 0), "P2" to netDefense("P2", 0),
            "N" to netDefense("N", 1), "L" to netDefense("L", 1, hull = 150f, flux = 900f))
        val snap = Snapshot(0f, ships, SimParams(40), emptyMap(), emptyMap(),
            DamageInputs(emptyList(), emptyList(), emptyList(), defs), setOf("P1", "P2"))
        val r = VanillaSim(snap, VanillaSimParams(friendlyFireHold = true),
            catPolicy = CatPolicy(rule = mapOf("P1" to rule, "P2" to rule))).run()
        return r["P1"]?.targets?.getOrNull(0) to r["P2"]?.targets?.getOrNull(0)
    }
    val c = t0(TargetRule.CLOSEST)
    check(c.first == "N" && c.second == "N", "target rules sim: closest flies at the nearest enemy") { "$c" }
    val q = t0(TargetRule.QUICK_KILL)
    check(q.first == "L" && q.second == "L", "target rules sim: quick kill flies at the low-hull enemy in reach") { "$q" }
    val v = t0(TargetRule.VULNERABLE)
    check(v.first == "L", "target rules sim: vulnerable flies at the high-flux, low-hull enemy") { "$v" }
    val f = t0(TargetRule.FOCUS)
    check(f.first != null && f.first == f.second, "target rules sim: focus gives both ships one target") { "$f" }
}

private fun ruleSearchTests() {
    // the margin: a gain under 15 % of the incumbent's numbers (floor 150) isn't kept; back to closest needs any gain
    check(!ruleAccepted(1000.0, 1100.0, 1000f, false), "rule search: a gain under the margin keeps the incumbent")
    check(ruleAccepted(1000.0, 1200.0, 1000f, false), "rule search: a gain over the margin is kept")
    check(!ruleAccepted(0.0, 1400.0, 10000f, false), "rule search: the margin grows with the numbers")
    check(ruleAccepted(1000.0, 1001.0, 1000f, true), "rule search: back to closest needs any gain")
    check(!ruleAccepted(1000.0, 1000.0, 1000f, true), "rule search: a tie keeps the incumbent")

    // the moves: the whole cluster to focus first, each ship to each other rule, no joint move back from closest
    val s = Search(useMargin = false)
    val moves = s.ruleMoves(listOf("A", "B"))
    check(moves.size == 1 + 2 * 3, "rule search: a two-ship cluster has 7 moves") { "${moves.size}" }
    check(moves[0] == mapOf("A" to TargetRule.FOCUS, "B" to TargetRule.FOCUS), "rule search: focus together comes first")
    s.setRule("A", TargetRule.FOCUS); s.setRule("B", TargetRule.QUICK_KILL)
    val back = s.ruleMoves(listOf("A", "B"))
    // A already focuses: "all to focus" would change B alone, the same as B's own move, so it isn't listed twice
    check(back.none { it.size >= 2 && it.values.all { r -> r == TargetRule.FOCUS } } && back.count { it == mapOf("B" to TargetRule.FOCUS) } == 1,
        "rule search: a joint move changing one ship isn't listed twice")
    check(back.last() == mapOf("A" to TargetRule.CLOSEST, "B" to TargetRule.CLOSEST), "rule search: all back to closest comes last")

    // the whole search on a scene where nothing can hurt anyone (no weapons): every plan's net value is 0, so no move
    // beats the margin and every ship keeps closest; rule sims stay within v3RuleSims a snapshot
    val ships = listOf(ship("P1", 0, x = 0f, y = 0f), ship("P2", 0, x = 0f, y = 300f),
        ship("N", 1, x = 1200f, y = 150f, facing = 180f), ship("L", 1, x = 1500f, y = 150f, facing = 180f))
    val defs = mapOf("P1" to netDefense("P1", 0), "P2" to netDefense("P2", 0),
        "N" to netDefense("N", 1), "L" to netDefense("L", 1, hull = 150f))
    val search = Search(useMargin = false)
    var ruleSims = 0; var maxRule = 0; var snaps = 0; var total = 0
    val started = System.nanoTime()
    for (k in 0 until 6) {
        val snap = Snapshot(k.toFloat(), ships, SimParams(200), emptyMap(), emptyMap(),
            DamageInputs(emptyList(), emptyList(), emptyList(), defs), setOf("P1", "P2"))
        var rs = 0
        total += search.run(snap, 12)
        total += search.verify(snap, 100) { st -> if (st.kind == "rule") rs++ }
        ruleSims += rs; maxRule = maxOf(maxRule, rs); snaps++
    }
    val ms = (System.nanoTime() - started) / 1e6 / snaps
    check(search.rules().isEmpty(), "rule search: no gain over the margin, every ship keeps closest") { "${search.rules()}" }
    check(maxRule in 1..Tuning.v3RuleSims.toInt(), "rule search: at most v3RuleSims rule sims a snapshot") { "max $maxRule" }
    check(search.targetOf("P1") == "N", "rule search: the published target is the flown rule's t = 0 pick") { "${search.targetOf("P1")}" }
    println("      (rule search: %d sims / %d snapshots, %d of them rule tests, %.1f ms a snapshot, 4 unarmed ships)"
        .format(total, snaps, ruleSims, ms))
    // switched off: no rule sims, and verify has nothing to do without branch candidates
    Tuning.set("v3TargetRules", 0f)
    try {
        val snap = Snapshot(10f, ships, SimParams(200), emptyMap(), emptyMap(),
            DamageInputs(emptyList(), emptyList(), emptyList(), defs), setOf("P1", "P2"))
        search.run(snap, 12)
        check(search.verify(snap, 100) == 0, "rule search: off, no rule sims")
    } finally { Tuning.reset() }
}
