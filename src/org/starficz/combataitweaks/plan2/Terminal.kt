package org.starficz.combataitweaks.plan2

// Pure: no game API. v4's terminal value (docs/v4-design.md §7): the value of a fleet state, learned from what really
// happened after real captured states (tools/v4/futures.py), added to the score at the forecast's end.

import java.io.File
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import org.starficz.combataitweaks.sim.VanillaSim
import org.starficz.combataitweaks.sim.model.JObj
import org.starficz.combataitweaks.sim.model.JsonR
import org.starficz.combataitweaks.sim.model.SimDefense
import org.starficz.combataitweaks.sim.model.Snapshot

/**
 * A fleet state's features, per side, the same at a real snapshot (training) and at a sim's end (scoring): sums over
 * live ships weighted by worth (hull x 3 + armor, in thousands) of hull level, armor level, flux, hard flux, down
 * (overloaded or venting), exposed (an enemy gun reaches it), and the side's dps (thousands) and worth.
 */
object TerminalFeatures {
    val SIDE = listOf("worth", "hull", "armor", "flux", "hard", "down", "exposed", "dps")
    /** Own side's features, then the other side's. */
    val NAMES = SIDE.map { "own_$it" } + SIDE.map { "en_$it" }

    /** One ship's state: owner, worth, levels, position, gun reach, radius, dps, alive. */
    class Ship(val owner: Int, val worth: Float, val hull: Float, val armor: Float, val flux: Float, val hard: Float,
               val down: Boolean, val x: Float, val y: Float, val reach: Float, val radius: Float, val dps: Float, val alive: Boolean)

    /** Armor level from the cells: their sum over the cells at the rating's per-cell maximum (rating / 15). */
    fun armorLevel(d: SimDefense, hpLost: Float = 0f): Float {
        val a = d.armor ?: return 0f
        val cap = a.cells.size * a.rating / 15f
        return if (cap <= 0f) 0f else ((a.cells.sum() - hpLost) / cap).coerceIn(0f, 1f)
    }

    private fun dps(snap: Snapshot): Map<String, Float> = snap.inputs.shooters.associate { sh ->
        sh.shipId to sh.weapons.filter { !it.pd }.sumOf { it.sustainedDps.toDouble() }.toFloat() }

    /** The ships at [snap] itself. */
    fun ships(snap: Snapshot): List<Ship> {
        val defs = snap.fullInputs().defenses; val dps = dps(snap)
        return snap.ships.filter { !it.isFighter && !it.isModule && it.owner in 0..1 }.mapNotNull { s ->
            val d = defs[s.id] ?: return@mapNotNull null
            val mf = max(1f, d.maxFlux)
            Ship(s.owner, d.worth / 1000f, d.hull / max(1f, d.maxHull), armorLevel(d), d.flux / mf, d.hardFlux / mf,
                d.isVenting || d.overloadLeft > 0f, s.x, s.y, s.gunReach, s.collisionRadius, dps[s.id] ?: 0f, d.hull > 0f)
        }
    }

    /** The ships at the end of a sim [r] of [snap]. */
    fun ships(snap: Snapshot, r: Map<String, VanillaSim.Result>): List<Ship> {
        val dps = dps(snap)
        return snap.ships.filter { !it.isFighter && !it.isModule && it.owner in 0..1 }.mapNotNull { s ->
            val x = r[s.id] ?: return@mapNotNull null
            val d = x.defense ?: return@mapNotNull null
            val o = x.outcome ?: return@mapNotNull null
            val e = o.steps - 1
            val horizon = o.steps * org.starficz.combataitweaks.sim.model.DT
            val mf = max(1f, d.maxFlux)
            val down = (o.overloadStart >= 0f && o.overloadStart + o.overloadDuration > horizon) ||
                (o.ventStart >= 0f && (o.ventEnd < 0f || o.ventEnd > horizon))
            Ship(s.owner, d.worth / 1000f, max(0f, d.hull - o.hullLost[e]) / max(1f, d.maxHull), armorLevel(d, o.armorHpLost[e]),
                o.flux[e] / mf, o.hardFlux[e] / mf, down, x.timeline.x[e], x.timeline.y[e], s.gunReach, s.collisionRadius,
                dps[s.id] ?: 0f, o.hullLost[e] < d.hull - 1f)
        }
    }

    /** [own]'s side features then the other's (see [NAMES]). */
    fun vector(ships: List<Ship>, own: Int): DoubleArray {
        val out = DoubleArray(NAMES.size)
        val live = ships.filter { it.alive }
        for (s in live) {
            val b = if (s.owner == own) 0 else SIDE.size
            val exposed = live.any { e -> e.owner != s.owner && hypot(e.x - s.x, e.y - s.y) - e.radius - s.radius <= e.reach }
            out[b] += s.worth.toDouble(); out[b + 1] += (s.worth * s.hull).toDouble(); out[b + 2] += (s.worth * s.armor).toDouble()
            out[b + 3] += (s.worth * s.flux).toDouble(); out[b + 4] += (s.worth * s.hard).toDouble()
            if (s.down) out[b + 5] += s.worth.toDouble()
            if (exposed) out[b + 6] += s.worth.toDouble()
            out[b + 7] += s.dps / 1000.0
        }
        return out
    }
}

/** The learned terminal value (tools/v4/futures.py): a linear model on standardized [TerminalFeatures], in Score units. */
class TerminalModel(val mean: DoubleArray, val std: DoubleArray, val w: DoubleArray, val b: Double, val scale: Double, val name: String = "") {
    fun value(x: DoubleArray): Double {
        var t = b
        for (i in w.indices) t += w[i] * (x[i] - mean[i]) / std[i]
        return t * scale
    }

    companion object {
        fun load(file: File): TerminalModel {
            val o = JsonR(file.readText()).parseObj()
            @Suppress("UNCHECKED_CAST")
            require((o.map["names"] as List<Any?>) == TerminalFeatures.NAMES) { "terminal model ${file.name}: feature names differ" }
            fun arr(k: String) = o.floats(k).map { it.toDouble() }.toDoubleArray()
            return TerminalModel(arr("mean"), arr("std"), arr("w"), JObj.toFloat(o.map["b"]).toDouble(),
                JObj.toFloat(o.map["scale"]).toDouble(), file.name)
        }
    }
}
