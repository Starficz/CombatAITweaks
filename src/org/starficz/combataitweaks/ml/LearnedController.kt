package org.starficz.combataitweaks.ml

import kotlin.math.cos
import kotlin.math.sin
import org.starficz.combataitweaks.sim.ShipOverride
import org.starficz.combataitweaks.sim.VanillaSim
import org.starficz.combataitweaks.sim.VanillaSim.Agent
import org.starficz.combataitweaks.sim.model.ShieldKind

// Pure: no game API. The learned micro-controller's joint action and the controller that picks it (docs/v4-design.md
// §8.1): fitted Q iteration with boosted trees over a joint per-ship action, decided every [ShipOverride.period].

/**
 * One joint action: movement 0..7 (toward the bearing to its target + k x 45°) or 8 hold (brake); shield 0 the mimic's
 * shield AI, 1 down, 2 up; system 0 hold, 1 use (mobility systems; the other systems stay the mimic's); vent 0 never,
 * 1 vent now. Encoded as one int, [id].
 */
object MlActions {
    const val MOVES = 9
    const val COUNT = MOVES * 3 * 2 * 2
    fun id(move: Int, shield: Int, sys: Int, vent: Int) = ((move * 3 + shield) * 2 + sys) * 2 + vent
    fun move(id: Int) = id / 12
    fun shield(id: Int) = (id / 4) % 3
    fun sys(id: Int) = (id / 2) % 2
    fun vent(id: Int) = id % 2

    /** The action's columns appended to the state's (the Q model's input). */
    val NAMES = listOf("act.move", "act.moveCos", "act.moveSin", "act.hold", "act.shield", "act.sys", "act.vent")

    fun encode(id: Int, out: FloatArray, off: Int) {
        val m = move(id)
        out[off] = m.toFloat()
        if (m == ShipOverride.HOLD) { out[off + 1] = 0f; out[off + 2] = 0f; out[off + 3] = 1f }
        else {
            val r = Math.toRadians(45.0 * m)
            out[off + 1] = cos(r).toFloat(); out[off + 2] = sin(r).toFloat(); out[off + 3] = 0f
        }
        out[off + 4] = shield(id).toFloat(); out[off + 5] = sys(id).toFloat(); out[off + 6] = vent(id).toFloat()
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
        return n
    }

    /** Sets [ov]'s channels for [id] (system: LEAVE for ships without a mobility system). */
    internal fun apply(id: Int, a: Agent, ov: ShipOverride) {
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

/** Greedy on a Q model: the valid action with the highest predicted value (the model's input: state then action). */
class GreedyQ(val model: Gbm) : MlPolicy {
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
    var decisions = 0

    init { override.decide = { sim, a, t -> decide(sim, a, t) } }

    fun attach(sim: VanillaSim) { sim.shipOverride = override }

    private fun decide(sim: VanillaSim, a: Agent, time: Float) {
        val t0 = System.nanoTime()
        val x = fx.extract(sim, a, time, mem)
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
