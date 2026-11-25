package org.starficz.combataitweaks.capture

import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.combat.ai.BasicShipAI
import com.fs.starfarer.combat.ai.movement.maneuvers.StrafeTargetManeuverV2
import org.lwjgl.util.vector.Vector2f
import org.starficz.combataitweaks.ReflectionUtils
import org.starficz.combataitweaks.ReflectionUtils.getFieldsMatching
import org.starficz.combataitweaks.sim.model.StrafeState

/**
 * Vanilla's strafe maneuver's hidden state ([StrafeState]; obf combat/ai/movement/maneuvers/StrafeTargetManeuverV2.java,
 * RC7), for a ship whose BasicShipAI runs it now (BasicShipAI.getCurrentManeuver, BasicShipAI.java:191-193). The class
 * name isn't obfuscated, its fields are, so they are found by shape as [AttackPlanCapture] finds the attack plan
 * (declaration order is what the class file keeps; StrafeTargetManeuverV2.java:34-73): its instance fields hold exactly
 * 13 floats, 20 booleans, 2 IntervalTrackers (non-API: matched by simple name), 2 ships and 1 Vector2f, in order
 * - floats: [3] the side (`ÔÓ0000`), [4] the escape heading (`ØÒ0000`, Float.MAX_VALUE none), [5] the turn direction
 *   override (`while.Object`), [6] the orbit side (`OÒ0000`, -1 / 0 / +1);
 * - booleans: [6] the re-pick's flag (`while.super`), [7] something behind it (`class.Object`), [8] the offensive coin
 *   (`ÔÒ0000`), [15] the orbit side's flip latch (`ÓÓ0000`), [16] the shieldless ship's coin (`ÔÔ0000`), [18] turn
 *   the armor to the threat (`ØÓ0000`), [19] the shield covers the threat (`õÔ0000`);
 * - trackers: [0] the slow update (`interface.super`, 0.5-1 s), [1] the orbit update (`new.new`, 1-2 at 5x: 0.2-0.4 s);
 * - ships: [0] its own, [1] its target (`Öo0000`).
 * A strafe that doesn't match turns the capture off, logged once: snapshots then carry no strafe state, as before.
 * Main thread only.
 */
internal object StrafeCapture {
    /** The maneuver's fields by type, in declaration order (read by dev tooling for the trace's extra fields too). */
    internal class Shape(
        val floats: List<ReflectionUtils.ReflectedField>,
        val bools: List<ReflectionUtils.ReflectedField>,
        val trackers: List<ReflectionUtils.ReflectedField>,
        val ships: List<ReflectionUtils.ReflectedField>,
    )

    private var shape: Shape? = null
    private var broken = false

    private val FLOAT = Float::class.javaPrimitiveType
    private val BOOL = Boolean::class.javaPrimitiveType

    private fun switchOff(why: String) {
        broken = true
        com.fs.starfarer.api.Global.getLogger(StrafeCapture::class.java).warn("CAT: strafe maneuver capture off: $why")
    }

    private fun instanceOnly(fs: List<ReflectionUtils.ReflectedField>) = fs.filter { f -> runCatching { f.get(null) }.isFailure }

    private fun shapeOf(c: Class<*>): Shape? {
        val all = instanceOnly(c.getFieldsMatching())
        val floats = all.filter { it.type == FLOAT }
        val bools = all.filter { it.type == BOOL }
        val trackers = all.filter { it.type.simpleName == "IntervalTracker" }
        val ships = all.filter { ShipAPI::class.java.isAssignableFrom(it.type) }
        val vectors = all.count { it.type == Vector2f::class.java }
        if (floats.size != 13 || bools.size != 20 || trackers.size != 2 || ships.size != 2 || vectors != 1) return null
        return Shape(floats, bools, trackers, ships)
    }

    /**
     * [ship]'s strafe maneuver and its [Shape] now; null: not strafing, or the capture is off. The dev tooling's seam for
     * the fields no sim reads (the trace's `td`, `ta`, `si`, `oi`).
     */
    internal fun current(ship: ShipAPI): Pair<Any, Shape>? {
        if (broken) return null
        val ai = ship.shipAI as? BasicShipAI ?: return null
        return runCatching {
            val m = ai.currentManeuver as? StrafeTargetManeuverV2 ?: return null
            val s = shape ?: shapeOf(m.javaClass)?.also { shape = it }
                ?: run { switchOff("${m.javaClass.name}'s fields don't match the shape"); return null }
            Pair<Any, Shape>(m, s)
        }.getOrElse { switchOff(it.toString()); null }
    }

    /**
     * [ship]'s strafe state now, times in engine seconds by [timeMult]; null: not strafing, or the capture is off. Only
     * the fields the sim reads: the turn override, turn-to-armor and the trackers' intervals stay at their defaults.
     * Cost: three more cached field reads per strafing ship.
     */
    fun of(ship: ShipAPI, timeMult: Float): StrafeState? {
        val (m, s) = current(ship) ?: return null
        return runCatching {
            val tm = if (timeMult > 0f) timeMult else 1f
            fun fl(k: Int) = s.floats[k].get(m) as Float
            fun b(k: Int) = s.bools[k].get(m) as Boolean
            val slow = s.trackers[0].get(m) as? com.fs.starfarer.util.IntervalTracker
            val orbit = s.trackers[1].get(m) as? com.fs.starfarer.util.IntervalTracker
            val escape = fl(4)
            val orbitSide = fl(6)
            // the orbit side is only ever 0 or +-1 (:333-366): anything else means the floats moved
            if (orbitSide != 0f && orbitSide != 1f && orbitSide != -1f) { switchOff("orbit side $orbitSide isn't -1, 0 or 1"); return null }
            StrafeState(
                targetId = (s.ships[1].get(m) as? ShipAPI)?.id,
                side = fl(3),
                escapeHeading = if (escape >= Float.MAX_VALUE) Float.NaN else escape,
                pickFlag = b(6), blockedBehind = b(7), armorCoin = b(16), shieldCovers = b(19),
                slowLeft = slow?.let { it.remaining / tm } ?: -1f,
                // the orbit tracker runs at 5x the frame's time (StrafeTargetManeuverV2.java:375)
                orbitLeft = orbit?.let { it.remaining / 5f / tm } ?: -1f,
                orbitSide = orbitSide, orbitFlipped = b(15), offenseCoin = if (b(8)) 1 else 0,
            )
        }.getOrElse { switchOff(it.toString()); null }
    }
}
