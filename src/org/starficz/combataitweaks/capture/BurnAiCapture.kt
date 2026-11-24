package org.starficz.combataitweaks.capture

import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.combat.ai.BasicShipAI
import org.lwjgl.util.vector.Vector2f
import org.starficz.combataitweaks.ReflectionUtils
import org.starficz.combataitweaks.ReflectionUtils.getFieldsMatching
import org.starficz.combataitweaks.sim.model.BurnAiState

/**
 * Vanilla's burn drive AI between frames ([BurnAiState]; obf combat/ai/system/A.java, RC7, held in BasicShipAI's
 * `systemAI` field: BasicShipAI.java:74, :169). A is the BURN_DRIVE_TOGGLE aiType's AI (the burn drive itself and
 * combat_burn: ShipSystemSpec M.java:934-954 builds A for the enum's 5th constant, M$O0's <clinit> order FLARE,
 * FLARE_JAMMER, CANISTER_FLAK, BURN_DRIVE, BURN_DRIVE_TOGGLE, ...); plain BURN_DRIVE (microburn, nova burst, Orion
 * device) runs another AI (system/ifsuper.java) with no burn clock, so it carries no state. Until 2026-11-23 the
 * capture keyed on BURN_DRIVE: it never read a burn drive, and the first microburn ship failed the shape and
 * switched it off, silently (vv-capture4: burnAi null on all 26 burn ships). No API reads it, and its fields are
 * obfuscated, so they are found by shape, as [AttackPlanCapture] finds the attack plan (declaration order is what the
 * class file keeps; checked against starfarer_obf.jar RC7): the class's instance fields are exactly 5 floats, 2
 * booleans, 2 IntervalTrackers (non-API: matched by simple name) and 1 Vector2f, the floats in order [0] the dash speed
 * (`super`), [1] the forced-check clock (`ÓO0000`), [2] the steady time (`Ö00000`), [3] the time since the burn
 * started (`ô00000`), [4] the angle to the target at the last idle check (`private`); the booleans [0] the spec's
 * flameout-on-impact (`do`), [1] the path was blocked at that check (`ÒO0000`).
 *
 * A BURN_DRIVE_TOGGLE system whose AI doesn't match the shape (another game version) turns the capture off, logged
 * once: snapshots then carry no burn state, as before. Other aiTypes are read only if their AI is this same class.
 * Main thread only.
 */
internal object BurnAiCapture {
    private class Shape(val floats: List<ReflectionUtils.ReflectedField>, val bools: List<ReflectionUtils.ReflectedField>)

    private var systemAiField: ReflectionUtils.ReflectedField? = null
    /** The burn AI's class and shape, once found. */
    private var burnClass: Class<*>? = null
    private var shape: Shape? = null
    private var broken = false

    private fun switchOff(why: String) {
        broken = true
        com.fs.starfarer.api.Global.getLogger(BurnAiCapture::class.java).warn("CAT: burn drive AI capture off: $why")
    }

    private val FLOAT = Float::class.javaPrimitiveType
    private val BOOL = Boolean::class.javaPrimitiveType

    private fun instanceOnly(fs: List<ReflectionUtils.ReflectedField>) = fs.filter { f -> runCatching { f.get(null) }.isFailure }

    private fun shapeOf(c: Class<*>): Shape? {
        val all = instanceOnly(c.getFieldsMatching())
        val floats = all.filter { it.type == FLOAT }
        val bools = all.filter { it.type == BOOL }
        val trackers = all.count { it.type.simpleName == "IntervalTracker" }
        val vectors = all.count { it.type == Vector2f::class.java }
        if (floats.size != 5 || bools.size != 2 || trackers != 2 || vectors != 1) return null
        return Shape(floats, bools)
    }

    /** [ship]'s burn drive AI state now, times in engine seconds by [timeMult]; null: no such AI, or not found. */
    fun of(ship: ShipAPI, aiType: String, timeMult: Float): BurnAiState? {
        if (broken) return null
        val ai = ship.shipAI as? BasicShipAI ?: return null
        return runCatching {
            val f = systemAiField ?: BasicShipAI::class.java.getFieldsMatching(name = "systemAI").single().also { systemAiField = it }
            val sysAi = f.get(ai) ?: return null
            val c = sysAi.javaClass
            val s = when {
                c === burnClass -> shape!!
                burnClass == null && aiType == "BURN_DRIVE_TOGGLE" -> shapeOf(c)?.also { burnClass = c; shape = it }
                    ?: run { switchOff("${c.name} on ${ship.hullSpec.hullId} doesn't match the shape"); return null }
                else -> return null
            }
            val tm = if (timeMult > 0f) timeMult else 1f
            fun fl(k: Int) = s.floats[k].get(sysAi) as Float
            BurnAiState(
                sinceOn = fl(3) / tm, angleAtOn = fl(4), blockedAtOn = s.bools[1].get(sysAi) as Boolean,
                steady = fl(2) / tm, checkClock = fl(1) / tm, dashSpeed = fl(0),
            )
        }.getOrElse { switchOff(it.toString()); null }
    }
}
