package org.starficz.combataitweaks.predictor

import org.starficz.combataitweaks.decide.MoveKind
import org.starficz.combataitweaks.decide.MoveOption
import org.starficz.combataitweaks.decide.Trade
import org.starficz.combataitweaks.predictor.DamageOutlook.Companion.cumulative
import org.starficz.combataitweaks.predictor.DamageOutlook.Companion.damageShare
import org.starficz.combataitweaks.predictor.DamageOutlook.Companion.fluxShare
import org.starficz.combataitweaks.predictor.DamageOutlook.Companion.troubleIn
import org.starficz.combataitweaks.sim.FleetPlan
import org.starficz.combataitweaks.sim.FleetResult

/**
 * The fleet forecast ([org.starficz.combataitweaks.sim.FleetSim]) as each ship reads it: its own outcome when the whole
 * fleet advances on its nearest enemies, as a movement option next to its worst-case ones. [startTime] is the snapshot.
 */
class FleetOutlook(
    val startTime: Float,
    val result: FleetResult,
    /**
     * Per CAT ship, its escape forecast (the danger call): it backs off, its friends hold, and every enemy keeps
     * firing at its nearest ship. Only that ship is resolved.
     */
    val escapes: Map<String, FleetResult> = emptyMap(),
    /** The fleet plan [result] was forecast with (CAT ships by id), when the plan search ran ([FleetPlanner]). */
    val plan: Map<String, FleetPlan> = emptyMap(),
    /** The move the search took this batch (with the score it gained), or null. */
    val move: Pair<org.starficz.combataitweaks.sim.PlanMove, Float>? = null,
    /** The commit plan ([org.starficz.combataitweaks.sim.CommitPlanner]): each CAT ship's schedule [result] used. */
    val commit: Map<String, org.starficz.combataitweaks.sim.Schedule> = emptyMap(),
    /** Each planned ship's settled retreat time and vent offset (from [startTime]), next batch's first guesses. */
    val commitGuesses: Map<String, Pair<Float, Float>> = emptyMap(),
    /** Fleet forecasts the commit search ran (bisection rounds, the final one included). */
    val commitRounds: Int = 0,
    /** Ships the doom check found doomed this batch (they retreat now). */
    val commitDoomed: Int = 0,
    /**
     * Each CAT ship's approach range on each enemy (centre to centre), for ADVANCE in game while the commit plan
     * decides: no ADVANCE branch is predicted then, only the vent branches.
     */
    val approach: Map<String, Map<String, Float>> = emptyMap(),
    /**
     * The commit plan's reason per CAT ship, from its all-advance round: "ok", "falling" (already falling back),
     * "overload@t", "hull@t", "armor@t" (the trade rule), "doomed:<that>" (the doom check sent it back), "venting".
     */
    val why: Map<String, String> = emptyMap(),
    /**
     * The fleet vent check per CAT ship with a vent worth doing (Tuning.ventCheckFleet): hull lost, armor lost (worst
     * region) and the window's end (s from [startTime]) if it retreats and vents now, on vanilla's default targeting.
     */
    val ventChecks: Map<String, FloatArray> = emptyMap(),
    /**
     * The high-flux choice per CAT ship (Tuning.highFluxDefense): "ON", "DROP" or "VENT", then the three costs, e.g.
     * "DROP on 900 drop 400 vent 1200".
     */
    val defenseChoice: Map<String, String> = emptyMap(),
    /** The shield-drop windows behind a DROP choice: id -> [a0, b0, ...] s from [startTime] ([ShieldWindows]). */
    val shieldWindows: Map<String, FloatArray> = emptyMap(),
) {
    fun approachRange(shipId: String, targetId: String): Float? = approach[shipId]?.get(targetId)


    /**
     * [shipId]'s danger call as a `BACK_OFF` option ([ESCAPE_NAME]): what it loses backing off now while its friends
     * hold and each enemy fires at its nearest ship. Null without an escape forecast for it.
     */
    fun escapeOption(shipId: String, currentTime: Float, maxFlux: Float): MoveOption? {
        val me = escapes[shipId]?.ships?.get(shipId) ?: return null
        val o = me.outcome
        val from = currentTime - startTime
        val end = o.steps - 1
        val flux = maxFlux.coerceAtLeast(1f)
        return MoveOption(
            name = ESCAPE_NAME,
            kind = MoveKind.BACK_OFF,
            system = false,
            hullLost = o.hullLost[end] - cumulative(o.hullLost, o, from),
            armorLost = o.armorLost[end],
            overloadsIn = if (o.overloadStart >= 0f) (o.overloadStart - from).coerceAtLeast(0f) else -1f,
            endFlux = o.flux[end] / flux,
            endHardFlux = o.hardFlux[end] / flux,
            troubleIn = troubleIn(o, from),
        )
    }

    /**
     * [shipId]'s forecast when everyone advances on their nearest enemy, as an `ADVANCE` option ([NAME]): what it
     * loses from now to the end of the horizon, and its trade, with what it deals credited by its share of the raw
     * damage each target took (each enemy's fire lands once, on whoever it shoots). Null when the ship isn't resolved.
     */
    fun advanceOption(shipId: String, currentTime: Float, maxFlux: Float): MoveOption? {
        val me = result.ships[shipId] ?: return null
        val o = me.outcome
        val from = currentTime - startTime
        val end = o.steps - 1
        val flux = maxFlux.coerceAtLeast(1f)
        return MoveOption(
            name = NAME,
            kind = MoveKind.ADVANCE,
            system = false,
            hullLost = o.hullLost[end] - cumulative(o.hullLost, o, from),
            armorLost = o.armorLost[end],
            overloadsIn = if (o.overloadStart >= 0f) (o.overloadStart - from).coerceAtLeast(0f) else -1f,
            endFlux = o.flux[end] / flux,
            endHardFlux = o.hardFlux[end] / flux,
            trade = trade(shipId, from),
            troubleIn = troubleIn(o, from),
        )
    }

    /** [shipId]'s trade in the fleet forecast: its credited part of each enemy's loss against its own loss. */
    fun trade(shipId: String, from: Float): Trade? {
        val me = result.ships[shipId] ?: return null
        var dealtDamage = 0f
        var dealtFlux = 0f
        for (other in result.ships.values) {
            if (other.defense.owner == me.defense.owner) continue
            val credit = other.creditOf(shipId)
            if (credit <= 0f) continue
            dealtDamage += credit * damageShare(other.defense, other.outcome, from)
            dealtFlux += credit * fluxShare(other.defense, other.outcome, from)
        }
        return Trade(dealtDamage, damageShare(me.defense, me.outcome, from), dealtFlux, fluxShare(me.defense, me.outcome, from))
    }

    companion object {
        /** The fleet forecast's option name in a ship's options and the decision trace. */
        const val NAME = "ADVANCE(fleet)"
        /** The escape forecast's (danger call's) option name. */
        const val ESCAPE_NAME = "BACK_OFF(fleet)"
    }
}
