package org.starficz.combataitweaks.ml

import kotlin.math.cos
import kotlin.math.sin
import org.starficz.combataitweaks.sim.ShipOverride
import org.starficz.combataitweaks.sim.VanillaSim
import org.starficz.combataitweaks.sim.VanillaSim.Agent
import org.starficz.combataitweaks.sim.model.ShieldKind

// Pure: no game API. The learned micro-controller's joint action and the controller that picks it (docs/v4-design.md
// Â§8.1): fitted Q iteration with boosted trees over a joint per-ship action, decided every [ShipOverride.period].

/**
 * One joint action: movement 0..7 (toward the bearing to its target + k x 45Â°) or 8 hold (brake); shield 0 the mimic's
 * shield AI, 1 down, 2 up; system 0 hold, 1 use (mobility systems; the other systems stay the mimic's); vent 0 never,
 * 1 vent now. Encoded as one int, [id].
 */
object MlActions {
    const val MOVES = 9
    /** The joint actions, then [LEAVE]. */
    const val JOINT = MOVES * 3 * 2 * 2
    /** Every channel left to the mimic's own rules (the seam's LEAVE on all channels); offered only with [allowLeave]. */
    const val LEAVE = JOINT
    const val COUNT = JOINT + 1
    /** Offer [LEAVE] among the valid actions (off: the controller always flies a joint action of its own). */
    @JvmField var allowLeave = false
    fun id(move: Int, shield: Int, sys: Int, vent: Int) = ((move * 3 + shield) * 2 + sys) * 2 + vent
    fun move(id: Int) = if (id == LEAVE) -1 else id / 12
    fun shield(id: Int) = if (id == LEAVE) -1 else (id / 4) % 3
    fun sys(id: Int) = if (id == LEAVE) -1 else (id / 2) % 2
    fun vent(id: Int) = if (id == LEAVE) -1 else id % 2

    private val PEERS = listOf("tgt", "e0", "e1", "e2", "a0", "a1")
    /**
     * The action's columns appended to the state's (the Q model's input): the action itself, then action x state
     * crosses trees can't build from products (the move direction against each neighbour's bearing, the current
     * velocity and the incoming fire by sector). .devtools/ml/fqi.py computes the same from the state columns.
     */
    val NAMES = listOf("act.move", "act.moveCos", "act.moveSin", "act.hold", "act.shield", "act.sys", "act.vent",
        "mv.relCos", "mv.relSin", "mv.vAlong") + PEERS.map { "mv.$it" } +
        listOf("mv.inc1Toward", "mv.inc3Toward", "mv.inc3Away", "sh.inc1", "sh.inc3", "vent.inc3", "vent.enemies1000",
            "mv.mimAgree", "mv.mimHold")

    private fun col(n: String) = MlFeatures.NAMES.indexOf(n).also { require(it >= 0) { "no feature $n" } }
    private val cTgtCos = col("tgt.cos"); private val cTgtSin = col("tgt.sin"); private val cTgtExists = col("tgt.exists")
    private val cVF = col("own.vFwd"); private val cVS = col("own.vSide")
    private val cPeer = PEERS.map { intArrayOf(col("$it.exists"), col("$it.cos"), col("$it.sin")) }
    private val cInc1 = listOf("F", "L", "B", "R").map { col("inc.dmg1$it") }
    private val cInc3 = listOf("F", "L", "B", "R").map { col("inc.dmg3$it") }
    private val cMimV = col("mim.valid"); private val cMimC = col("mim.moveCos"); private val cMimS = col("mim.moveSin")
    private val cMimT = col("mim.thrust")
    private val cAll1 = col("inc.dmgAll1"); private val cAll3 = col("inc.dmgAll3"); private val cE1000 = col("inc.enemies1000")

    /** Writes [id]'s columns at [off]; the state is [row]'s first [off] values. */
    fun encode(id: Int, row: FloatArray, off: Int) {
        val m = move(id)
        row[off] = m.toFloat()
        val hold = m == ShipOverride.HOLD || id == LEAVE
        if (id == LEAVE) { row[off + 1] = 0f; row[off + 2] = 0f; row[off + 3] = 0f }
        else if (hold) { row[off + 1] = 0f; row[off + 2] = 0f; row[off + 3] = 1f }
        else {
            val r = Math.toRadians(45.0 * m)
            row[off + 1] = cos(r).toFloat(); row[off + 2] = sin(r).toFloat(); row[off + 3] = 0f
        }
        row[off + 4] = shield(id).toFloat(); row[off + 5] = sys(id).toFloat(); row[off + 6] = vent(id).toFloat()
        // the move direction in the ship's frame: the target's bearing turned by k x 45° (the facing without a target)
        var dc = 0f; var ds = 0f
        if (!hold) {
            val tc = if (row[cTgtExists] > 0.5f) row[cTgtCos] else 1f; val ts = if (row[cTgtExists] > 0.5f) row[cTgtSin] else 0f
            dc = tc * row[off + 1] - ts * row[off + 2]; ds = ts * row[off + 1] + tc * row[off + 2]
        }
        var p = off + 7
        row[p++] = dc; row[p++] = ds
        row[p++] = if (hold) 0f else row[cVF] * dc + row[cVS] * ds
        for (c in cPeer) row[p++] = if (row[c[0]] > 0.5f) dc * row[c[1]] + ds * row[c[2]] else Float.NaN
        var t1 = 0f; var t3 = 0f; var a3 = 0f
        if (!hold) for (q in 0 until 4) {
            // the sectors' centres: front 0°, left 90°, back 180°, right 270° in the ship's frame
            val qc = when (q) { 0 -> 1f; 2 -> -1f; else -> 0f }; val qs = when (q) { 1 -> 1f; 3 -> -1f; else -> 0f }
            val along = dc * qc + ds * qs
            if (along > 0f) { t1 += along * row[cInc1[q]]; t3 += along * row[cInc3[q]] } else a3 -= along * row[cInc3[q]]
        }
        row[p++] = t1; row[p++] = t3; row[p++] = a3
        val sh = shield(id).toFloat(); val v = vent(id).toFloat()
        row[p++] = sh * 10f + row[cAll1]; row[p++] = sh * 10f + row[cAll3]
        row[p++] = v * 10f + row[cAll3]; row[p++] = v * 10f + row[cE1000]
        // agreement with the mimic's own thrust this step: cos of the angle between the two directions (the action's
        // move k is 45k off the target bearing, the mimic's is in the same frame); hold against no thrust
        val mimOk = row[cMimV] > 0.5f
        row[p++] = if (!mimOk || hold || row[cMimT] < 0.5f) Float.NaN else row[off + 1] * row[cMimC] + row[off + 2] * row[cMimS]
        row[p++] = if (!mimOk) Float.NaN else if (m == ShipOverride.HOLD && row[cMimT] < 0.5f) 1f else 0f
    }

    /**
     * The valid actions for [a] now, into [out] (returns the count): no shield choice without a shield or while down; no
     * system choice without a mobility system or while it can't fire; venting only when it can (and it drops the shield,
     * so a vent goes with the shield AI's code 0).
     */
    internal fun valid(sim: VanillaSim, a: Agent, out: IntArray): Int {
        val def = a.def
        val shields = if (def == null || def.shield == ShieldKind.NONE || a.down()) 1 else 3
        val mob = a.mob
        val sysOk = mob != null && mob.ready() && !a.down()
        val canVent = def != null && def.canVent && !a.down() && a.flux() > 0.05f
        var n = 0
        for (m in 0 until MOVES) for (s in 0 until shields) for (y in 0..(if (sysOk) 1 else 0)) {
            out[n++] = id(m, s, y, 0)
            if (canVent && s == 0) out[n++] = id(m, s, y, 1)
        }
        if (allowLeave) out[n++] = LEAVE
        return n
    }

    /** Sets [ov]'s channels for [id] (system: LEAVE for ships without a mobility system). */
    internal fun apply(id: Int, a: Agent, ov: ShipOverride) {
        if (id == LEAVE) { ov.move = ShipOverride.LEAVE; ov.shield = ShipOverride.LEAVE; ov.system = ShipOverride.LEAVE; ov.vent = ShipOverride.LEAVE; return }
        ov.move = move(id)
        ov.shield = when (shield(id)) { 0 -> ShipOverride.LEAVE; 1 -> 0; else -> 1 }
        ov.system = if (a.mob == null) ShipOverride.LEAVE else sys(id)
        ov.vent = vent(id)
    }
}

/** The policy a [LearnedController] follows at a decision: an action id for the ship now (-1: none valid). */
fun interface MlPolicy {
    fun pick(sim: VanillaSim, a: Any, time: Float, x: FloatArray, valid: IntArray, n: Int, mem: ControlMemory): Int
}

/**
 * Greedy on a Q model: the valid action with the highest predicted value (the model's input: state then action). With
 * [MlActions.LEAVE] valid, a joint action must beat LEAVE's prediction by [margin] (model units) to be flown: the max
 * over ~40 noisy predictions is biased up (the model's own winner's curse).
 */
class GreedyQ(val model: Gbm, val margin: Double = 0.0) : MlPolicy {
    private val row = FloatArray(MlFeatures.SIZE + MlActions.NAMES.size)
    /** The last decision's predicted values per valid action (diagnostics). */
    val lastQ = DoubleArray(MlActions.COUNT)
    override fun pick(sim: VanillaSim, a: Any, time: Float, x: FloatArray, valid: IntArray, n: Int, mem: ControlMemory): Int {
        System.arraycopy(x, 0, row, 0, MlFeatures.SIZE)
        var best = -1; var bv = Double.NEGATIVE_INFINITY
        for (k in 0 until n) {
            MlActions.encode(valid[k], row, MlFeatures.SIZE)
            val q = model.predict(row)
            lastQ[k] = q
            if (q > bv) { bv = q; best = valid[k] }
        }
        if (margin > 0.0 && best != MlActions.LEAVE) {
            val k = (0 until n).firstOrNull { valid[it] == MlActions.LEAVE }
            if (k != null && bv - lastQ[k] <= margin) return MlActions.LEAVE
        }
        return best
    }
}

/**
 * The learned controller on one sim ship through [ShipOverride]: every decision it extracts the features, asks
 * [policy] (or holds [first] for the first decision, a rollout's branch action), applies the action and keeps its
 * memory. [hold]: after the first decision keep the last action (fitted Q iteration's iteration 0 continuation).
 * [onDecision] sees every decision (the data logger).
 */
class LearnedController(val shipId: String, val policy: MlPolicy?, val first: Int = -1, val hold: Boolean = false,
                        period: Float = 0.5f,
                        val onDecision: ((time: Float, x: FloatArray, action: Int, valid: IntArray, n: Int) -> Unit)? = null) {
    val override = ShipOverride(shipId, period)
    val mem = ControlMemory()
    private val fx = MlFeatures()
    private val valid = IntArray(MlActions.COUNT)
    private var last = -1
    /** Microseconds spent in features and policy (cost measurement), and decisions taken. */
    var nanos = 0L
    /** Of [nanos]: the feature extraction alone. */
    var featNanos = 0L
    var decisions = 0

    init { override.decide = { sim, a, t -> decide(sim, a, t) } }

    fun attach(sim: VanillaSim) { sim.shipOverride = override }

    private fun decide(sim: VanillaSim, a: Agent, time: Float) {
        val t0 = System.nanoTime()
        val x = fx.extract(sim, a, time, mem)
        featNanos += System.nanoTime() - t0
        val n = MlActions.valid(sim, a, valid)
        var act = when {
            mem.decisions == 0 && first >= 0 -> first
            hold && last >= 0 -> last
            policy != null -> policy.pick(sim, a, time, x, valid, n, mem)
            else -> -1
        }
        // an action that is no longer valid (a vent while venting, the system on cooldown): its nearest valid one
        if (act >= 0 && (0 until n).none { valid[it] == act }) act = nearestValid(act, n)
        nanos += System.nanoTime() - t0
        decisions++
        onDecision?.invoke(time, x, act, valid, n)
        if (act < 0) {
            // no action: every channel back to the mimic's own rules
            override.move = ShipOverride.LEAVE; override.shield = ShipOverride.LEAVE
            override.vent = ShipOverride.LEAVE; override.system = ShipOverride.LEAVE
            last = -1
            return
        }
        MlActions.apply(act, a, override)
        val dt = override.period
        val m = MlActions.move(act); val s = MlActions.shield(act); val y = MlActions.sys(act); val v = MlActions.vent(act)
        if (m == mem.move) mem.moveSince += dt else { mem.move = m; mem.moveSince = 0f }
        if (s == mem.shield) mem.shieldSince += dt else { mem.shield = s; mem.shieldSince = 0f }
        if (y == mem.system) mem.systemSince += dt else { mem.system = y; mem.systemSince = 0f }
        if (v == mem.vent) mem.ventSince += dt else { mem.vent = v; mem.ventSince = 0f }
        mem.decisions++
        last = act
    }

    /** The same movement with the closest still-valid other channels (system, then vent, then shield dropped). */
    private fun nearestValid(act: Int, n: Int): Int {
        val m = MlActions.move(act)
        val cands = intArrayOf(
            MlActions.id(m, MlActions.shield(act), 0, MlActions.vent(act)), MlActions.id(m, MlActions.shield(act), 0, 0),
            MlActions.id(m, MlActions.shield(act), MlActions.sys(act), 0), MlActions.id(m, 0, 0, 0))
        for (c in cands) if ((0 until n).any { valid[it] == c }) return c
        return if (n > 0) valid[0] else -1
    }
}

/**
 * Deviate or LEAVE: the Q model's best joint action is flown only when a classifier (LightGBM binary, raw score a
 * logit) puts its chance of beating the mimic above [p]; otherwise every channel stays the mimic's ([MlActions.LEAVE]).
 * The floor is vanilla by construction.
 */
class GatedQ(val q: Gbm, val gate: Gbm, val p: Double) : MlPolicy {
    private val row = FloatArray(MlFeatures.SIZE + MlActions.NAMES.size)
    private val logit = Math.log(p / (1 - p))
    override fun pick(sim: VanillaSim, a: Any, time: Float, x: FloatArray, valid: IntArray, n: Int, mem: ControlMemory): Int {
        System.arraycopy(x, 0, row, 0, MlFeatures.SIZE)
        var best = -1; var bv = Double.NEGATIVE_INFINITY
        for (k in 0 until n) {
            if (valid[k] == MlActions.LEAVE) continue
            MlActions.encode(valid[k], row, MlFeatures.SIZE)
            val v = q.predict(row)
            if (v > bv) { bv = v; best = valid[k] }
        }
        if (best < 0) return MlActions.LEAVE
        MlActions.encode(best, row, MlFeatures.SIZE)
        return if (gate.predict(row) > logit) best else MlActions.LEAVE
    }
}
