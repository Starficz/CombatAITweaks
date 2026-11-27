package org.starficz.combataitweaks.sim

// The tactical oracle's search pieces (tools/oracle, docs/oracle-design.md §5): a bandit's widening, its balanced
// selection within a salt, paired values over salts, the race, channel groups and their prior order; the tree on a
// known value function (it finds the root choice, the later decision point's choice under it, decoupled ships); the
// mimic's held target (kept to the hold's end, a dead one replaced by the nearest) and the actuator's flags.

import org.starficz.combataitweaks.oracle.BanditConfig
import org.starficz.combataitweaks.oracle.Fields
import org.starficz.combataitweaks.oracle.Lanchester
import org.starficz.combataitweaks.oracle.MIMIC_POLICY
import org.starficz.combataitweaks.oracle.MimicActuator
import org.starficz.combataitweaks.oracle.OBandit
import org.starficz.combataitweaks.oracle.OChannel
import org.starficz.combataitweaks.oracle.OCode
import org.starficz.combataitweaks.oracle.OGroup
import org.starficz.combataitweaks.oracle.Oracle
import org.starficz.combataitweaks.oracle.OracleConfig
import org.starficz.combataitweaks.oracle.OracleRoot
import org.starficz.combataitweaks.oracle.OracleState
import org.starficz.combataitweaks.oracle.RootRun
import org.starficz.combataitweaks.oracle.ShipSpace
import org.starficz.combataitweaks.sim.model.*

private fun arms(n: Int) = List(n) { intArrayOf(it) }

private fun banditTests() {
    val c = BanditConfig(k0 = 2, widen = 0.5f, minSalts = 4, z = 2f)
    val b = OBandit(arms(6), 0)
    b.widen(c)
    check(b.liveCount() == 2, "oracle bandit: k0 arms live at first") { "${b.liveCount()}" }
    for (k in 0 until 16) b.record(k % 2, 1, 0.0, 0.0)
    b.widen(c)
    check(b.liveCount() == 4, "oracle bandit: widened to k0 + 0.5 sqrt(visits) after 16 visits, in prior order") {
        "${b.liveCount()} ${b.alive.toList()}" }
    check(b.alive[2] && b.alive[3] && !b.alive[4], "oracle bandit: the widened arms are the next in prior order")

    // within one salt the live arms are sampled about equally
    val e = OBandit(arms(3), 0)
    val cnt = IntArray(3)
    val ce = BanditConfig(k0 = 3)
    repeat(9) { cnt[e.select(7, ce)]++ }
    check(cnt.all { it == 3 }, "oracle bandit: a salt's visits balanced over the live arms") { cnt.toList().toString() }

    // paired over salts: a large salt effect cancels; arm 1 is 5 below arm 0 on every salt
    val p = OBandit(arms(2), 0)
    for (s in 0 until 6) { p.record(0, s, 1000.0 * s, 0.0); p.record(1, s, 1000.0 * s - 5.0, 0.0) }
    val g = p.gain(1, 0)
    check(g.n == 6 && kotlin.math.abs(g.mean + 5.0) < 1e-9 && g.se < 1e-9, "oracle bandit: paired gain cancels the salt effect") {
        "mean ${g.mean} se ${g.se} n ${g.n}" }
    check(p.advantage(0).mean > p.advantage(1).mean, "oracle bandit: the paired advantage ranks the arms")

    // the race: a clearly worse arm is dropped once it shares minSalts salts with the best; a tie is kept
    val r = OBandit(arms(3), 0)
    r.widen(BanditConfig(k0 = 3))
    for (s in 0 until 3) { r.record(0, s, 100.0 + s, 0.0); r.record(1, s, 60.0 + 2 * s, 0.0); r.record(2, s, 100.0 + s, 0.0) }
    r.race(c)
    check(r.alive.all { it }, "oracle race: nothing dropped before minSalts shared salts")
    for (s in 3 until 6) { r.record(0, s, 100.0 + s, 0.0); r.record(1, s, 60.0 + 2 * s, 0.0); r.record(2, s, 100.0 + s, 0.0) }
    r.race(c)
    check(!r.alive[1] && r.alive[0] && r.alive[2], "oracle race: the clearly worse arm dropped, the tie kept") { r.alive.toList().toString() }
    check(r.droppedAt[1] == r.visits, "oracle race: the drop's visit count recorded")
    // best needs minSalts salts
    val q = OBandit(arms(2), 0)
    q.widen(BanditConfig(k0 = 2))
    for (s in 0 until 3) q.record(1, s, 50.0, 0.0)
    for (s in 0 until 4) q.record(0, s, 10.0, 0.0)
    check(q.best(c) == 0, "oracle bandit: the best needs minSalts salts")
    // the bonus's scale: the node's spread, at least 1 by default; relative (no floor) when asked (the Lanchester value)
    val sc = OBandit(arms(2), 0)
    for (s in 0 until 4) { sc.record(0, s, 0.01 * s, 0.0); sc.record(1, s, 0.02 * s, 0.0) }
    check(sc.scale() == 1.0 && sc.scale(0.0) > 0.0 && sc.scale(0.0) < 0.05, "oracle bandit: scale floored at 1 by default, relative without the floor") {
        "${sc.scale()} ${sc.scale(0.0)}" }
}

private fun groupTests() {
    val all = OGroup.parse(null)
    check(all.size == 4 && all.map { it.key } == listOf("st", "tg", "fx", "sy"), "oracle groups: each channel alone by default")
    val cp = OGroup.parse("st+fx,tg,sy")
    check(cp.size == 3 && cp[0].channels.toList() == listOf(0, 2), "oracle groups: coupled channels as one group")
    check(runCatching { OGroup.parse("st,tg") }.isFailure, "oracle groups: a missing channel is refused")
    val values = arrayOf(intArrayOf(0, 1, 2), intArrayOf(5), intArrayOf(0, 2), intArrayOf(0))
    val arms = cp[0].arms(values)
    check(arms.size == 6 && arms[0].toList() == listOf(0, 0), "oracle groups: the default combination first") { arms.map { it.toList() }.toString() }
    val changes = arms.map { a -> (if (a[0] != 0) 1 else 0) + (if (a[1] != 0) 1 else 0) }
    check(changes == changes.sorted(), "oracle groups: one-channel changes before pairs") { changes.toString() }
}

/** A root that never runs a sim (the tree on a known value function). */
private object NoRoot : OracleRoot {
    override val snap: Snapshot get() = error("unused")
    override val cat: Set<String> = emptySet()
    override fun start(salt: Int): RootRun = error("unused")
    override fun probe() = error("unused")
}

private fun treeTests() {
    val nCh = OChannel.entries.size
    fun space(agent: Int, id: String) = ShipSpace(agent, id, 0,
        arrayOf(intArrayOf(OCode.OWN, OCode.PRESS, OCode.BACK), intArrayOf(2, 3), intArrayOf(OCode.NORMAL), intArrayOf(OCode.OWN)),
        arrayOf(intArrayOf(OCode.OWN, OCode.PRESS, OCode.BACK), intArrayOf(2, 3), intArrayOf(OCode.NORMAL), intArrayOf(OCode.OWN)),
        mapOf(2 to "E1", 3 to "E2"))
    val st = OracleState(listOf(space(0, "P"), space(1, "Q")), 1, listOf(intArrayOf(0, 1)), listOf(intArrayOf(2, 3)), listOf("P", "Q", "E1", "E2"), 0f)
    // value: a big salt effect, ship P backing off at the root +50, Q on E2 at the root +30, P pressing at the second
    // decision point +20 (only under its root back-off), Q's later choices nothing; plus a small per-sample wobble
    var calls = 0
    val sampler = { _: OracleRoot, _: OracleState, salt: Int, plan: Array<IntArray> ->
        calls++
        val p = plan[0]; val q = plan[1]
        var v = 1000.0 * (salt % 7)
        if (p[0] == OCode.BACK) v += 50.0
        if (q[1] == 3) v += 30.0
        if (p[0] == OCode.BACK && p[nCh] == OCode.PRESS) v += 20.0
        v += ((p.sum() * 31 + q.sum() * 17 + salt) % 5) * 0.5
        doubleArrayOf(v, -v)
    }
    val cfg = OracleConfig(depth = 2, sims = 960, wave = 16, bandit = BanditConfig(k0 = 2, widen = 0.5f, minSalts = 4, z = 2f))
    val oracle = Oracle(cfg, null, null, sampler = sampler)
    val ds = oracle.decide(NoRoot, 100, intArrayOf(480, 960), st)
    check(ds.size == 2 && ds[0].sims == 480 && ds[1].sims == 960 && calls == 960, "oracle tree: a decision at each budget, the budget's samples run") {
        "${ds.map { it.sims }} calls $calls" }
    val d = ds.last()
    val p = d.ships[0]; val q = d.ships[1]
    check(p.action[0] == OCode.BACK, "oracle tree: ship P's root stance is the best (back)") { p.action.toList().toString() }
    check(q.action[1] == 3, "oracle tree: ship Q's root target is the best (E2), decoupled from P's") { q.action.toList().toString() }
    check(p.plan[0][0] == OCode.PRESS, "oracle tree: P's planned stance at the second decision point under its root choice (press)") {
        p.plan[0].toList().toString() }
    val root = p.groups[0].nodes[0]
    check(root.arms.size == 3 && root.arms[root.best].codes[0] == OCode.BACK, "oracle tree: every stance explored at the root, back best")
    val own = root.arms.first { it.codes[0] == OCode.OWN }
    check(kotlin.math.abs(own.gain + 50.0) < 10.0 && own.salts >= 4, "oracle tree: the paired gain of own on back near -50") {
        "gain ${own.gain} se ${own.gainSe} salts ${own.salts}" }
    check(p.groups[0].nodes.size == 2 && p.groups[0].nodes[1].depth == 1, "oracle tree: the label holds the chosen branch's later node")

    // the team-value objective (REPLAY_ORACLE_VALUE=team): the search runs on the second value; off, on the first
    val split = { _: OracleRoot, _: OracleState, salt: Int, plan: Array<IntArray> ->
        val base = 1000.0 * (salt % 5)
        doubleArrayOf(base + if (plan[0][0] == OCode.PRESS) 40.0 else 0.0, base + if (plan[0][0] == OCode.BACK) 40.0 else 0.0) }
    val c1 = OracleConfig(depth = 1, sims = 480, wave = 16, bandit = BanditConfig(k0 = 3, minSalts = 4, z = 2f))
    val net = Oracle(c1, null, null, sampler = split).decide(NoRoot, 7, intArrayOf(480), st).last()
    val c2 = OracleConfig(depth = 1, sims = 480, wave = 16, bandit = BanditConfig(k0 = 3, minSalts = 4, z = 2f), team = true)
    val team = Oracle(c2, null, null, sampler = split).decide(NoRoot, 7, intArrayOf(480), st).last()
    check(net.ships[0].action[0] == OCode.PRESS && team.ships[0].action[0] == OCode.BACK,
        "oracle objective: the loss-weighted value by default, the team value under the switch") {
        "net ${net.ships[0].action.toList()} team ${team.ships[0].action.toList()}" }
    // the Lanchester objective (REPLAY_ORACLE_VALUE=lanchester): the search on the third value block, the team value
    // second and the loss-weighted value third in the labels
    val split3 = { _: OracleRoot, _: OracleState, salt: Int, plan: Array<IntArray> ->
        val base = 1000.0 * (salt % 5)
        doubleArrayOf(base + if (plan[0][0] == OCode.PRESS) 40.0 else 0.0, base + if (plan[0][0] == OCode.BACK) 40.0 else 0.0,
            0.1 * (salt % 5) + if (plan[0][0] == OCode.OWN) 0.04 else 0.0) }
    val c3 = OracleConfig(depth = 1, sims = 480, wave = 16, bandit = BanditConfig(k0 = 3, minSalts = 4, z = 2f), lanchester = true)
    val lan = Oracle(c3, null, null, sampler = split3).decide(NoRoot, 7, intArrayOf(480), st).last()
    check(lan.ships[0].action[0] == OCode.OWN, "oracle objective: the Lanchester value under its switch") { lan.ships[0].action.toList().toString() }
    val la = lan.ships[0].groups[0].nodes[0].arms
    val laBack = la.first { it.codes[0] == OCode.BACK }; val laPress = la.first { it.codes[0] == OCode.PRESS }
    check(la.all { it.third } && kotlin.math.abs(laBack.teamGain - 40.0) < 1e-6 && kotlin.math.abs(laPress.netGain - 40.0) < 1e-6 &&
        laPress.net.isFinite(), "oracle objective: under Lanchester the team value second, the loss-weighted value third (paired gains on the best)") {
        "teamGain back ${laBack.teamGain} netGain press ${laPress.netGain}" }
}

/** The Lanchester strength-ratio value (Lanchester.kt, docs/oracle-design.md section 5.6 draft 3; armor left, full shield). */
private fun lanchesterTests() {
    val eps = 1e-9
    fun armor(cell: Float) = ArmorInfo(2, 2, FloatArray(4) { cell }, 60f, 0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f, Bonus.NONE, 0.05f, 0.85f, 1f)
    fun def(id: String, owner: Int, shield: ShieldKind = ShieldKind.OMNI, armorCell: Float = -1f) = SimDefense(shipId = id,
        hullClass = HullClass.FRIGATE, isDrone = false,
        collisionRadius = 50f, hitRadius = 50f, timeMult = 1f, shield = shield, shieldArc = 360f, shieldOffset = 0f, shieldOn = false,
        shieldActiveArc = 0f, unfoldTime = 0.5f, upkeep = 0f, fluxPerDamage = 0.8f, shieldDamageTakenMult = 0.5f,
        shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f }, flux = 0f, hardFlux = 0f, maxFlux = 1000f,
        dissipation = 50f, hardFluxDissipationFraction = 0f, ventRate = 500f, isVenting = false, overloadLeft = 0f,
        overloadTimeMod = Bonus.NONE, kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
        armor = if (armorCell >= 0f) armor(armorCell) else null,
        rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = 1000f, maxHull = 1000f, modules = emptyList(), owner = owner, system = null)
    // effective HP: hull + armor left (the cells' sum) + the shield's full capacity (max flux / (flux per damage x the
    // shield damage-taken mult)); no shield term when down or unshielded
    val d = def("A", 0)
    val cap = 1000f / 0.4f
    near(Lanchester.effHp(d, 1000f, 0f, 0f, 500f), 1000f + cap, 1e-2f, "lanchester: effective HP = hull + the shield's full capacity (not down: no charge)")
    near(Lanchester.effHp(d, 1000f, 300f, 0f, 0f), 1300f + cap, 1e-2f, "lanchester: armor left adds to effective HP")
    near(Lanchester.capacity(d), cap, 1e-2f, "lanchester: full capacity = max flux / (flux per damage x shield damage-taken mult)")
    near(Lanchester.effHp(d, 1000f, 0f, 4f, 200f), 1000f + cap - 800f, 1e-2f, "lanchester: down 4 s at 200 raw/s, the shield term less 800")
    near(Lanchester.effHp(d, 1000f, 0f, 12f, 300f), 1000f, 1e-2f, "lanchester: the expected damage past the capacity, no shield term (not negative)")
    near(Lanchester.effHp(d, 1000f, 0f, 4f, 0f), 1000f + cap, 1e-2f, "lanchester: down but nothing incoming, the full shield")
    near(Lanchester.effHp(def("B", 0, ShieldKind.NONE), 700f, 0f, 3f, 100f), 700f, 1e-3f, "lanchester: no shield term without a shield")
    near(Lanchester.shieldTerm(1000f, 2f, 100f), 800f, 1e-4f, "lanchester: shield term = capacity - down time x incoming rate")
    // a snapshot's incoming rate: vanilla's taken samples over the 2 s window (newest back until past it, crossing included)
    near(Lanchester.snapRate(StatHistoryState(dur = floatArrayOf(1f, 1f, 1f, 1f), taken = floatArrayOf(900f, 100f, 200f, 300f))), 200f, 1e-3f,
        "lanchester: a snapshot's incoming rate from its damage-taken samples over 2 s")
    near(Lanchester.snapRate(null), 0f, 1e-6f, "lanchester: no samples, no incoming rate")
    near(Lanchester.downLeft(d, 3f, false, 0f), 3f, 1e-6f, "lanchester: overloaded, down for the overload's time left")
    near(Lanchester.downLeft(d, 0f, true, 2f), 2.5f, 1e-6f, "lanchester: venting, down for the vent's time left plus the raise time")
    near(Lanchester.downLeft(d, 0f, false, 0f), 0f, 1e-6f, "lanchester: not down, 0")
    near(Lanchester.cellSum(floatArrayOf(10f, 20f, 5f)), 35f, 1e-4f, "lanchester: armor left is the cells' sum")

    // pure sides: equal sides V = 0; a kill on the enemy raises V; lower own effective HP lowers own S; S = sum dps x sum HP
    val alive = booleanArrayOf(true, true, true, true)
    val dps = floatArrayOf(100f, 50f, 100f, 50f)
    val hp = floatArrayOf(2000f, 1000f, 2000f, 1000f)
    val own = intArrayOf(0, 1); val enemy = intArrayOf(2, 3)
    val so = Lanchester.strength(alive, dps, hp, own); val se = Lanchester.strength(alive, dps, hp, enemy)
    check(kotlin.math.abs(so - 150.0 * 3000.0) < eps, "lanchester: S = sum dps x sum effective HP") { "$so" }
    check(kotlin.math.abs(Lanchester.v(so, se)) < eps, "lanchester: equal sides, V = 0")
    check(kotlin.math.abs(Lanchester.delta(so, se, so, se)) < eps, "lanchester: nothing changed, a run's value 0")
    val killed = booleanArrayOf(true, true, true, false)
    val se1 = Lanchester.strength(killed, dps, hp, enemy)
    check(Lanchester.v(so, se1) > 0.0 && Lanchester.delta(so, se, so, se1) > 0.0, "lanchester: a kill on the enemy raises V") { "${Lanchester.v(so, se1)}" }
    check(kotlin.math.abs(Lanchester.delta(so, se, so, se1) - kotlin.math.ln(2.25)) < 1e-9, "lanchester: the kill value ln(150 x 3000 / (100 x 2000))")
    val hurt = floatArrayOf(1200f, 1000f, 2000f, 1000f)
    val so1 = Lanchester.strength(alive, dps, hurt, own)
    check(so1 < so && Lanchester.delta(so, se, so1, se) < 0.0, "lanchester: lower own effective HP lowers own S and V")
    // the floor: a wiped-out side's drop is ln(1e-3), large but finite; a side without strength at the start adds 0
    val wiped = Lanchester.delta(so, se, 0.0, se)
    check(kotlin.math.abs(wiped - kotlin.math.ln(Lanchester.FLOOR_SHARE)) < 1e-9 && wiped.isFinite(), "lanchester: the floor bounds a wipe-out at ln(1e-3)") { "$wiped" }
    check(kotlin.math.abs(Lanchester.delta(so, se, so, 0.0) + kotlin.math.ln(Lanchester.FLOOR_SHARE)) < 1e-9, "lanchester: the enemy wiped out, +ln(1000)")
    check(Lanchester.v(0.0, se, so, se).isFinite(), "lanchester: V floored at 1e-3 x the start, finite")
    check(Lanchester.term(0.0, 0.0) == 0.0, "lanchester: a side without strength at the start adds nothing")

    // the live reader: a run's clusters; a kill, armor lost and an overload move V, flux build-up doesn't
    val ships = listOf(ship("P", 0, x = 0f, y = 0f), ship("E1", 1, x = 3000f, y = 0f), ship("E2", 1, x = 3500f, y = 0f))
    val defs = mapOf("P" to def("P", 0, armorCell = 50f), "E1" to def("E1", 1), "E2" to def("E2", 1))
    val snap = Snapshot(0f, ships, SimParams(100), emptyMap(), emptyMap(), DamageInputs(emptyList(), emptyList(), emptyList(), defs), setOf("P"))
    val run = VanillaSim(snap, VanillaSimParams(), catPolicy = MIMIC_POLICY).Run()
    val sim = run.sim
    val ids = sim.agents.map { it.id }
    val p = ids.indexOf("P"); val e1 = ids.indexOf("E1"); val e2 = ids.indexOf("E2")
    check(Lanchester.dpsOf(snap, ids).all { it == 0f }, "lanchester: no shooters, no dps")
    val st = OracleState(emptyList(), 1, listOf(intArrayOf(p)), listOf(intArrayOf(e1, e2)), ids, 0f)
    val dp = FloatArray(ids.size) { 100f }
    val s0 = Lanchester.clusters(run, st, dp)
    val hpE = 1000.0 + 1000.0 / 0.4; val hpP = hpE + 200.0
    check(kotlin.math.abs(s0[0] - 100.0 * hpP) < 1e-3 && kotlin.math.abs(s0[1] - 200.0 * 2 * hpE) < 1e-3,
        "lanchester: a cluster's sides read off the run (own with its armor cells, then its enemies)") { s0.toList().toString() }
    val stP = Fields.get(sim.agents[p].stepper!!, "state")!!
    Fields.setFloat(stP, "flux", 600f)
    check(kotlin.math.abs(Lanchester.clusters(run, st, dp)[0] - s0[0]) < 1e-6, "lanchester: own flux build-up doesn't change own S")
    Fields.setFloat(Fields.get(sim.agents[e1].stepper!!, "state")!!, "hull", 0f)
    Fields.set(sim.agents[p].stepper!!.armorGrid!!, "cells", floatArrayOf(50f, 0f, 20f, 50f))
    val s1 = Lanchester.clusters(run, st, dp)
    val dv = Lanchester.deltas(s0, s1)[0]
    val want = kotlin.math.ln((hpP - 80.0) / hpP) - kotlin.math.ln(100.0 * hpE / (200.0 * 2 * hpE))
    check(kotlin.math.abs(dv - want) < 1e-6, "lanchester: the run's value from a dead enemy and own armor lost on the live state") { "$dv vs $want" }
    val ap = sim.agents[p]
    Fields.setFloat(stP, "overloadLeft", 2f)
    near(Lanchester.agentHp(run, ap), 1120f + 2500f, 1e-1f, "lanchester: at the run's first step the captured statistics' rate (none here: 0), the full shield")
    // 2 s on: 400 raw landed over the last 2 s (rawAll cumulative), 200 a second
    Fields.setFloat(stP, "overloadLeft", 0f)
    run.stepTo(40)
    ap.rawAll[39] = 400f
    near(Lanchester.liveRate(run, ap), 200f, 1e-3f, "lanchester: incoming raw rate over the run's last 2 s")
    Fields.setFloat(stP, "overloadLeft", 2f)
    near(Lanchester.agentHp(run, ap), 1120f + 2500f - 400f, 1e-1f, "lanchester: overloaded 2 s more at 200 raw/s, the shield term less 400 (live timer and raw)")
    Fields.setFloat(stP, "overloadLeft", 12f)
    near(Lanchester.agentHp(run, ap), 1120f + 100f, 1e-1f, "lanchester: overloaded 12 s more at 200 raw/s, 2400 of the 2500 charged")
    ap.rawAll[39] = 4000f
    near(Lanchester.agentHp(run, ap), 1120f, 1e-1f, "lanchester: the expected damage past the capacity, no shield term")
    ap.rawAll[39] = 400f
    Fields.setFloat(stP, "overloadLeft", 0f)
    Fields.setBool(stP, "venting", true)
    Fields.setFloat(stP, "flux", 600f)
    // flux 600 at vent rate 500: 1.2 s of venting + 0.5 s raise time, x 200 raw/s
    near(Lanchester.agentHp(run, ap), 1120f + 2500f - 340f, 1e-1f, "lanchester: venting, the vent's time left plus the raise time x the incoming rate charged")
}

private fun mimicHoldTests() {
    val ships = listOf(ship("P", 0, x = 0f, y = 0f), ship("E1", 1, x = 1000f, y = 0f), ship("E2", 1, x = 1500f, y = 0f))
    fun def(id: String, owner: Int) = SimDefense(shipId = id, hullClass = HullClass.FRIGATE, isDrone = false, collisionRadius = 50f,
        hitRadius = 50f, timeMult = 1f, shield = ShieldKind.OMNI, shieldArc = 360f, shieldOffset = 0f, shieldOn = false, shieldActiveArc = 0f,
        unfoldTime = 0.5f, upkeep = 0f, fluxPerDamage = 1f, shieldDamageTakenMult = 1f, shieldKindMult = FloatArray(5) { 1f },
        shieldDeliveryMult = FloatArray(3) { 1f }, flux = 0f, hardFlux = 0f, maxFlux = 1000f, dissipation = 50f,
        hardFluxDissipationFraction = 0f, ventRate = 500f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
        kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f }, armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 },
        hull = 1000f, maxHull = 1000f, modules = emptyList(), owner = owner, system = null)
    val defs = mapOf("P" to def("P", 0), "E1" to def("E1", 1), "E2" to def("E2", 1))
    val snap = Snapshot(0f, ships, SimParams(100), emptyMap(), emptyMap(), DamageInputs(emptyList(), emptyList(), emptyList(), defs), setOf("P"))
    val run = VanillaSim(snap, VanillaSimParams(), catPolicy = MIMIC_POLICY).Run()
    val sim = run.sim
    val p = sim.agents.first { it.id == "P" }; val e1 = sim.agents.first { it.id == "E1" }; val e2 = sim.agents.first { it.id == "E2" }
    check(run.steer.mimicFlown(p) && !p.cat, "oracle mimic: a CAT ship under the mimic is vanilla-flown")
    MimicActuator.apply(run, p, intArrayOf(OCode.BACK, e1.index, OCode.BLEED, OCode.OWN), 0, 30)
    check(p.orderTarget == e1.index && p.target == e1.index, "oracle mimic: the chosen target held as the ordered target")
    near(p.backOffFlagUntil, 1.5f, 1e-4f, "oracle mimic: back holds vanilla's BACK_OFF flag to the hold's end")
    run.stepTo(10)
    check(p.orderTarget == e1.index, "oracle mimic: the held target kept before the hold's end (not the policy's window)")
    // the held target dies: the nearest enemy at once
    Fields.setFloat(Fields.get(e1.stepper!!, "state")!!, "hull", 0f)
    run.stepTo(12)
    check(p.orderTarget == e2.index, "oracle mimic: a dead held target replaced by the nearest at once") { "${p.orderTarget}" }
    run.stepTo(31)
    check(p.orderTarget == -2 || p.orderTarget == -1, "oracle mimic: released to its own orders at the hold's end") { "${p.orderTarget}" }
    MimicActuator.apply(run, p, intArrayOf(OCode.PRESS, e2.index, OCode.NORMAL, OCode.OWN), 31, 61)
    near(p.doNotBackOffUntil, 61 * DT, 1e-4f, "oracle mimic: press holds vanilla's DO_NOT_BACK_OFF to the hold's end")
    // default: without a hold the window releases at once (the stand-in's old behaviour)
    val run2 = VanillaSim(snap, VanillaSimParams(), catPolicy = MIMIC_POLICY).Run()
    val p2 = run2.sim.agents.first { it.id == "P" }
    p2.orderTarget = 1
    run2.stepTo(2)
    check(p2.orderTarget == -2 || p2.orderTarget == -1, "oracle mimic: no hold, the window's release as before")
}

internal fun oracleTests() {
    banditTests()
    groupTests()
    treeTests()
    mimicHoldTests()
    lanchesterTests()
    searchTests()
}
