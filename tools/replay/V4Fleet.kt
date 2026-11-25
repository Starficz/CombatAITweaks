package org.starficz.combataitweaks.replay

import java.io.PrintWriter
import kotlin.math.abs
import kotlin.math.ln
import org.starficz.combataitweaks.plan2.Calibration
import org.starficz.combataitweaks.plan2.Decision
import org.starficz.combataitweaks.plan2.Feedback
import org.starficz.combataitweaks.plan2.Fleet
import org.starficz.combataitweaks.plan2.FleetCycle
import org.starficz.combataitweaks.plan2.Options
import org.starficz.combataitweaks.plan2.Wall
import org.starficz.combataitweaks.sim.VanillaSim
import org.starficz.combataitweaks.sim.VanillaSimParams
import org.starficz.combataitweaks.sim.model.DT
import org.starficz.combataitweaks.sim.model.Snapshot

/**
 * v4's M2 structure in the replay (docs/v4-design.md §5.4, §5.7, §6.5), on [V4Measure]'s decisions:
 * - [fleetOn] (REPLAY_V4_FLEET=1): each decision's feedback into the fleet layer's history, its cycles (walls, freed
 *   ships, goals), and the goals' targets as candidates of the next decisions ([Options.goalTarget]);
 * - [calibOn] (REPLAY_V4_CALIB=1): the per-battle calibration's scale on the damage landing on each side, in every v4 sim;
 * - [ctlLog] (REPLAY_V4_CTRLLOG=<file>): the learner's records ([org.starficz.combataitweaks.plan.ControlRecord]) of
 *   the published intents' sim under the game's rolls, one JSON line per ship every 0.25 s.
 * Per measured snapshot a "m2" object in the dump; totals on stderr at the end.
 */
class V4Fleet(private val fleetOn: Boolean, private val calibOn: Boolean, private val ctlLog: PrintWriter?) {
    private val fleet = Fleet()
    private val cal = Calibration()
    private var scale: FloatArray? = null
    private var last: FleetCycle? = null
    private var lastUnwin = 0
    private var given: Map<String, String> = emptyMap()
    private var takenNow = 0
    // totals: cycles, walled, won, freed, goals given, goals the next decision took, unwinnable fights, feedback cycles
    private val tot = IntArray(8)

    fun reset() { fleet.reset(); cal.reset(); scale = null; last = null; given = emptyMap() }

    /** Into each snapshot's options before a search: the goals' targets, and the calibration's scale ([mature]: update it first). */
    fun prepare(o: Options, mature: Boolean) {
        if (fleetOn) o.goalTarget = fleet.goals.values.mapNotNull { g -> g.target?.let { g.id to it } }.toMap()
        if (calibOn) {
            if (mature) scale = cal.before(o.snap, o.snap.params.steps * DT)
            o.takenScale = scale
        }
    }

    /** After the published decision [d] on [s]. */
    fun after(s: Snapshot, d: Decision) {
        if (calibOn) cal.after(s, d)
        if (fleetOn) {
            takenNow = given.count { (id, t) -> d.intents[id]?.target == t }
            tot[5] += takenNow
            val (fbs, ships) = Feedback.of(d, s.params.steps * DT)
            lastUnwin = fbs.count { it.unwinnable }
            tot[6] += lastUnwin; tot[7]++
            val c = fleet.cycle(d, fbs, ships)
            last = c
            if (c != null) {
                tot[0]++; tot[1] += c.walls.values.count { it == Wall.WALLED }; tot[2] += c.walls.values.count { it == Wall.WON }
                tot[3] += c.freed.size; tot[4] += c.goals.size
            }
            given = fleet.goals.values.mapNotNull { g -> g.target?.let { g.id to it } }.toMap()
        }
        val w = ctlLog ?: return
        val sb = StringBuilder()
        VanillaSim(s, VanillaSimParams(takenScale = d.options.takenScale),
            catPolicy = d.options.policy(d.intents, ctlLog = { r -> sb.append(r.json()).append('\n') })).run()
        synchronized(w) { w.print(sb); w.flush() }
    }

    /** The dump's "m2" fragment for the last decision (empty when nothing is on). */
    fun json(): String {
        if (!fleetOn && !calibOn) return ""
        val sb = StringBuilder(",\"m2\":{")
        val c = last
        sb.append("\"cyc\":").append(if (c != null) 1 else 0).append(",\"unwin\":").append(lastUnwin).append(",\"taken\":").append(takenNow)
        if (c != null) {
            sb.append(",\"walls\":\"").append(c.walls.entries.sortedBy { it.key }.joinToString(" ") { "${it.key}:${it.value.name.take(1)}" })
                .append("\",\"freed\":").append(c.freed.size).append(",\"goals\":\"")
                .append(c.goals.values.joinToString(" ") { "${it.id.take(6)}>${it.target?.take(6)}" }).append("\",\"bal\":[")
                .append(c.balance.entries.sortedBy { it.key }.joinToString(",") { "%.2f".format(it.value.ratio.coerceAtMost(99.0)) }).append(']')
        }
        if (calibOn) sb.append(",\"cal\":[%.3f,%.3f]".format(scale?.get(0) ?: 1f, scale?.get(1) ?: 1f))
        return sb.append('}').toString()
    }

    fun report() {
        if (fleetOn) System.err.println(("  m2 fleet: %d feedback cycles, %d fleet cycles; walls %d, won %d; freed %d; goals %d, taken by the next " +
            "decision %d; unwinnable fights %d").format(tot[7], tot[0], tot[1], tot[2], tot[3], tot[4], tot[5], tot[6]))
        if (calibOn) {
            val x = cal.samples
            fun err(f: (FloatArray) -> Double) = if (x.isEmpty()) 0.0 else x.sumOf(f) / x.size
            // the forecast's error in log units: the unscaled sim, and the sim under the scale it was run with
            val raw = err { abs(ln((it[2] + 1.0) / (it[3] + 1.0))) }
            val scaled = err { abs(ln((it[2] + 1.0) / (it[3] * it[4] + 1.0))) }
            System.err.println("  m2 calibration: %d ship samples; |ln real/sim| unscaled %.3f, as run (scaled) %.3f; scale now %.2f / %.2f".format(
                x.size, raw, scaled, cal.scale[0], cal.scale[1]))
            for (side in 0..1) {
                val xs = x.filter { it[1].toInt() == side }
                if (xs.isNotEmpty()) System.err.println("    side %d: real %.0f sim %.0f (sums over %d samples)".format(side,
                    xs.sumOf { it[2].toDouble() }, xs.sumOf { it[3].toDouble() }, xs.size))
            }
        }
    }
}
