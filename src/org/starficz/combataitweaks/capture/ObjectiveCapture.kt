package org.starficz.combataitweaks.capture

import com.fs.starfarer.api.combat.BattleObjectiveAPI
import org.starficz.combataitweaks.ReflectionUtils
import org.starficz.combataitweaks.ReflectionUtils.getFieldsMatching

/**
 * A battle objective's capture state, private in vanilla's BattleObjective (obf combat/entities/BattleObjective.java,
 * RC7; its field names aren't obfuscated, so they are read by name): `capProgress` (0 .. `capTime`, :38, :170-183),
 * `capTime` (10 s; 0.1 in dev mode, :37, :59-60), `capOwner` (the side the progress counts for, 100 none, :41,
 * :146-148), `capDir` (+1 toward capOwner's capture, -1 back, 0 still; set once a second, :145-167) and
 * `controllerCapRate` (the best `ship_objective_cap_rate_mult` among the side holding it alone, :117-142), plus the
 * 1 s check's IntervalTracker (`capIntervalTracker`, :42, :104-105). A missing field or another type (another game
 * version) turns the capture off, logged once: objectives then carry no capture state (the -1 defaults), as before.
 * Main thread only.
 */
internal object ObjectiveCapture {
    class State(val progress: Float, val capTime: Float, val capSide: Int, val capDir: Float, val capRate: Float, val checkIn: Float)

    private class Shape(
        val progress: ReflectionUtils.ReflectedField, val capTime: ReflectionUtils.ReflectedField,
        val owner: ReflectionUtils.ReflectedField, val dir: ReflectionUtils.ReflectedField,
        val rate: ReflectionUtils.ReflectedField, val tracker: ReflectionUtils.ReflectedField?,
    )

    private var objClass: Class<*>? = null
    private var shape: Shape? = null
    private var broken = false

    private val FLOAT = Float::class.javaPrimitiveType
    private val INT = Int::class.javaPrimitiveType

    private fun switchOff(why: String) {
        broken = true
        com.fs.starfarer.api.Global.getLogger(ObjectiveCapture::class.java).warn("CAT: objective capture state off: $why")
    }

    private fun shapeOf(c: Class<*>): Shape? {
        fun one(name: String, type: Class<*>?) = c.getFieldsMatching(name = name).singleOrNull()?.takeIf { it.type == type }
        return Shape(
            one("capProgress", FLOAT) ?: return null, one("capTime", FLOAT) ?: return null,
            one("capOwner", INT) ?: return null, one("capDir", FLOAT) ?: return null,
            one("controllerCapRate", FLOAT) ?: return null,
            c.getFieldsMatching(name = "capIntervalTracker").singleOrNull()?.takeIf { it.type.simpleName == "IntervalTracker" },
        )
    }

    /** [o]'s capture state now; null: not vanilla's objective class, or the capture is off. */
    fun of(o: BattleObjectiveAPI): State? {
        if (broken) return null
        return runCatching {
            val c = o.javaClass
            val s = when {
                c === objClass -> shape!!
                objClass == null -> shapeOf(c)?.also { objClass = c; shape = it }
                    ?: run { switchOff("${c.name} lacks capProgress / capTime / capOwner / capDir / controllerCapRate"); return null }
                else -> return null
            }
            val tracker = s.tracker?.get(o) as? com.fs.starfarer.util.IntervalTracker
            State(
                progress = s.progress.get(o) as Float, capTime = s.capTime.get(o) as Float, capSide = s.owner.get(o) as Int,
                capDir = s.dir.get(o) as Float, capRate = s.rate.get(o) as Float, checkIn = tracker?.remaining ?: -1f,
            )
        }.getOrElse { switchOff(it.toString()); null }
    }
}
