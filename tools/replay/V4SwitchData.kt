package org.starficz.combataitweaks.replay

import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import org.starficz.combataitweaks.plan.RolloutChoice
import org.starficz.combataitweaks.plan.RolloutState
import org.starficz.combataitweaks.plan2.Decision
import org.starficz.combataitweaks.plan2.Draw
import org.starficz.combataitweaks.plan2.Options
import org.starficz.combataitweaks.plan2.Rollout
import org.starficz.combataitweaks.plan2.RolloutFeatures
import org.starficz.combataitweaks.plan2.RolloutLog
import org.starficz.combataitweaks.plan2.SwitchModel
import org.starficz.combataitweaks.sim.model.JObj
import org.starficz.combataitweaks.sim.model.JsonR
import org.starficz.combataitweaks.sim.model.Snapshot

/**
 * The in-rollout re-decision's training rows (REPLAY_V4_SWITCHDATA=<file>, label-only runs; plan2 [SwitchModel]): per
 * snapshot, v4's published intents under fresh salts, and for a few CAT ships (rotating) the same sims with that
 * ship's stance switched at a decision point T (pressing or holding: back off; backing: press). Each row: the ship's
 * state at T in the unswitched sim ([RolloutFeatures.base]), its stance there, and the fleet value gained by the switch
 * (same salt, so the sims agree until T).
 */
class V4SwitchData(private val pool: ExecutorService?, private val out: java.io.PrintWriter, private val salts: List<Int>,
                   private val times: FloatArray = floatArrayOf(2f, 4f, 6f), private val perSnap: Int = 3) {
    private var n = 0
    private val ro = Rollout(null)

    private fun run(tasks: List<() -> Draw>): List<Draw> {
        val p = pool ?: return tasks.map { it() }
        val f = tasks.drop(1).map { t -> p.submit(Callable { t() }) }
        return listOf(tasks[0]()) + f.map { it.get() }
    }

    fun run(s: Snapshot, opts: Options, d: Decision) {
        val ids = opts.ships.keys.sorted()
        if (ids.isEmpty()) return
        val picks = (0 until minOf(perSnap, ids.size)).map { ids[(n * perSnap + it) % ids.size] }.distinct()
        n++
        val m = opts.model
        val logs = HashMap<Pair<Float, Int>, RolloutLog>()
        val tasks = ArrayList<() -> Draw>()
        for (t in times) for (salt in salts) {
            val log = RolloutLog(atTime = t).also { logs[t to salt] = it }
            tasks += { ro.draw(opts, d.intents, salt) { i -> opts.policy(i, log) } }
        }
        for (id in picks) for (t in times) for (salt in salts) {
            val ov = { sid: String, st: RolloutState, c: RolloutChoice ->
                if (sid == id && kotlin.math.abs(st.time - t) < 0.01f) {
                    if (m != null) m.decide(st, c) else { c.target = -1; c.flux = 0; c.sys = false }
                    c.stance = if (st.stance == 2) 0 else 2
                    true
                } else false
            }
            tasks += { ro.draw(opts, d.intents, salt) { i -> opts.policy(i, null, null, ov) } }
        }
        val r = run(tasks)
        val nb = times.size * salts.size
        val all = opts.ships.keys
        var j = nb
        for (id in picks) for ((ti, t) in times.withIndex()) for ((si, salt) in salts.withIndex()) {
            val base = r[ti * salts.size + si]; val sw = r[j++]
            val st = logs[t to salt]!!.at[id] ?: continue
            val x = RolloutFeatures.base(st)
            out.println("{\"s\":%.2f,\"id\":\"%s\",\"T\":%.1f,\"salt\":%d,\"st\":%d,\"x\":[%s],\"d\":%.1f,\"ds\":%.1f}".format(s.time, id.take(8), t, salt,
                st.stance, x.joinToString(",") { "%.4f".format(it) }, sw.value(all) - base.value(all),
                (sw.ships[id]?.value ?: 0f) - (base.ships[id]?.value ?: 0f)))
        }
    }
}

/** A fitted switch model (fit_switch.py's JSON); its feature list must match [RolloutFeatures.BASE]. */
fun loadSwitchModel(file: File): SwitchModel {
    val o = JsonR(file.readText()).parseObj()
    @Suppress("UNCHECKED_CAST")
    require((o.map["base"] as List<Any?>) == RolloutFeatures.BASE) { "switch model ${file.name}: feature list differs" }
    fun arr(k: String) = o.floats(k).map { it.toDouble() }.toDoubleArray()
    return SwitchModel(arr("mean"), arr("std"), arr("backW"), JObj.toFloat(o.map["backB"]).toDouble(), arr("pressW"),
        JObj.toFloat(o.map["pressB"]).toDouble(), file.name)
}

/** REPLAY_V4_SWITCH=<json>: the switch model every v4 search of the replay uses (null: none). */
internal val replaySwitchModel: SwitchModel? by lazy {
    System.getenv("REPLAY_V4_SWITCH")?.takeIf { it.isNotBlank() }?.let { loadSwitchModel(File(it)) }
}
