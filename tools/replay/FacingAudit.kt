package org.starficz.combataitweaks.replay

import org.starficz.combataitweaks.sim.VanillaSim
import org.starficz.combataitweaks.sim.model.DT
import org.starficz.combataitweaks.sim.model.Snapshot
import org.starficz.combataitweaks.sim.angleOf
import org.starficz.combataitweaks.sim.shortestRotation
import java.io.File
import java.io.PrintWriter
import kotlin.math.abs

/**
 * The facing audit (the 2026-11-20 facing work, Tuning.catFacing): per CAT ship-snapshot of the published plan's sim,
 * its turning (degrees turned per second, turn-direction reversals per second: thrash), how far its facing sat off the
 * bearing to its target, its shield's arc misses (raw landing while the shield was up, and what of it missed the
 * shield), raw it landed on its plan target and on every ship, and its armor + hull lost. REPLAY_FACINGDUMP=<file>: one
 * JSON line each.
 */
class FacingAudit {
    private val dump: PrintWriter? = System.getenv("REPLAY_FACINGDUMP")?.takeIf { it.isNotBlank() }
        ?.let { PrintWriter(java.io.FileWriter(File(it), true)) }

    fun add(model: String, s: Snapshot, r: Map<String, VanillaSim.Result>, targetOf: (String) -> String?) {
        val out = dump ?: return
        for (id in s.cat) {
            val x = r[id] ?: continue
            val o = x.outcome ?: continue
            val tl = x.timeline
            val n = tl.steps
            if (n < 2) continue
            var turned = 0f; var rev = 0; var lastSign = 0
            var off = 0f; var offN = 0
            val tgt = targetOf(id)
            val tt = tgt?.let { r[it]?.timeline }
            for (k in 1 until n) {
                val d = shortestRotation(tl.facing[k - 1], tl.facing[k])
                turned += abs(d)
                val sg = if (d > 0.05f) 1 else if (d < -0.05f) -1 else 0
                if (sg != 0) { if (lastSign != 0 && sg != lastSign) rev++; lastSign = sg }
                if (tt != null && k % 10 == 0) {
                    off += abs(shortestRotation(tl.facing[k], angleOf(tt.x[k] - tl.x[k], tt.y[k] - tl.y[k]))); offN++
                }
            }
            val secs = (n - 1) * DT
            val onT = tgt?.let { r[it]?.rawBy?.get(id) } ?: 0f
            val dealt = x.dealtAll?.sum() ?: 0f
            val fired = x.fired?.sum() ?: 0f
            val cls = s.ships.firstOrNull { it.id == id }?.hullClass?.name ?: "?"
            val raw = x.rawAll?.lastOrNull() ?: 0f
            out.println(("{\"m\":\"%s\",\"s\":%.2f,\"id\":\"%s\",\"cls\":\"%s\",\"raw\":%.0f,\"tg\":\"%s\",\"turn\":%.2f,\"rev\":%.3f,\"off\":%.1f," +
                "\"up\":%.0f,\"miss\":%.0f,\"missU\":%.0f,\"onT\":%.0f,\"dealt\":%.0f,\"fired\":%.0f,\"hl\":%.0f,\"al\":%.0f}").format(
                model, s.time, id, cls, raw, tgt ?: "", turned / secs, rev / secs, if (offN > 0) off / offN else -1f, o.rawShieldUp,
                o.rawArcMiss, o.rawArcMissUnfold, onT, dealt, fired, o.hullLost[n - 1], o.armorHpLost[n - 1]))
        }
        out.flush()
    }
}
