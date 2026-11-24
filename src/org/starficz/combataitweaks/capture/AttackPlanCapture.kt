package org.starficz.combataitweaks.capture

import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.combat.ai.BasicShipAI
import org.starficz.combataitweaks.ReflectionUtils
import org.starficz.combataitweaks.ReflectionUtils.getFieldsMatching
import org.starficz.combataitweaks.sim.model.AttackPlan

/**
 * Vanilla's attack module mid-plan ([AttackPlan]): its state machine (SELECT / FIRE / WAIT, the timer and its limit),
 * the plan it fires (oOOO in RC7: group, target, fire duration and clock, ammo at the start, shot budget, aim time,
 * speed, flags) and its aim / time-on-target clocks. No API reads any of it, and the fields are obfuscated, so they are
 * found by shape, as [AttackLocks] finds its list (field names change between game versions; their declaration order
 * within a class is what the class file keeps):
 * - the state: the module's only field of an enum type;
 * - the plan: the module's field whose class has 10 float, 2 int and 7 boolean fields and a ship
 *   (AttackAIModule.java:60 `oOOO`; oOOO.java:8-28);
 * - the module's own clocks: its instance float fields in declaration order (AttackAIModule.java:47-79; 17 of them):
 *   [0] the timer, [1] its limit, [9] time firing at one target, [10] time since it last fired, [13] the aim clock,
 *   [14] the alternating trigger timer.
 * Any shape that doesn't match (another game version) turns the capture off: snapshots then carry no plan and the sim
 * starts a fresh one, as before. Main thread only.
 */
internal object AttackPlanCapture {
    private class Shape(
        val state: ReflectionUtils.ReflectedField,
        val plan: ReflectionUtils.ReflectedField,
        val clocks: List<ReflectionUtils.ReflectedField>,
        val others: List<ReflectionUtils.ReflectedField>,
        val pFloats: List<ReflectionUtils.ReflectedField>,
        val pInts: List<ReflectionUtils.ReflectedField>,
        val pBools: List<ReflectionUtils.ReflectedField>,
        val pShip: ReflectionUtils.ReflectedField,
    )

    private var shape: Shape? = null
    private var broken = false

    private val FLOAT = Float::class.javaPrimitiveType
    private val INT = Int::class.javaPrimitiveType
    private val BOOL = Boolean::class.javaPrimitiveType

    /** Non-static: reading it without an instance fails. */
    private fun instanceOnly(fs: List<ReflectionUtils.ReflectedField>) = fs.filter { f -> runCatching { f.get(null) }.isFailure }

    private fun shapeOf(module: Any): Shape? {
        val all = module.javaClass.getFieldsMatching()
        val state = module.javaClass.getFieldsMatching(fieldAssignableTo = Enum::class.java).singleOrNull() ?: return null
        val clocks = instanceOnly(all.filter { it.type == FLOAT })
        if (clocks.size != 17) return null
        for (f in all) {
            val c = f.type
            if (c.isPrimitive || c.isArray || Enum::class.java.isAssignableFrom(c)) continue
            val fs = c.getFieldsMatching()
            val floats = instanceOnly(fs.filter { it.type == FLOAT })
            val ints = instanceOnly(fs.filter { it.type == INT })
            val bools = instanceOnly(fs.filter { it.type == BOOL })
            val ships = c.getFieldsMatching(fieldAssignableTo = ShipAPI::class.java)
            if (floats.size == 10 && ints.size == 2 && bools.size == 7 && ships.size == 1)
                return Shape(state, f, clocks, all.filter { !it.type.isPrimitive && it !== f }, floats, ints, bools, ships[0])
        }
        return null
    }

    /** The ship's attack module now, times in engine seconds by [timeMult]; null: not vanilla's AI, or not found. */
    fun of(ship: ShipAPI, timeMult: Float): AttackPlan? {
        if (broken) return null
        val ai = ship.shipAI as? BasicShipAI ?: return null
        return runCatching {
            val module: Any = ai.attackAI ?: return null
            val s = shape ?: shapeOf(module)?.also { shape = it } ?: run { broken = true; return null }
            val tm = if (timeMult > 0f) timeMult else 1f
            fun clock(k: Int) = (s.clocks[k].get(module) as Float) / tm
            val state = (s.state.get(module) as Enum<*>).ordinal
            val onTargetId = s.others.firstNotNullOfOrNull { f -> (f.get(module) as? ShipAPI)?.takeIf { it !== ship } }?.id
            val plan = s.plan.get(module)
            if (plan == null) return AttackPlan(state, clock(0), clock(1), aimClock = clock(13), onTarget = clock(9),
                offTarget = clock(10), onTargetId = onTargetId, pullTimer = clock(14))
            fun pf(k: Int) = s.pFloats[k].get(plan) as Float
            fun pb(k: Int) = s.pBools[k].get(plan) as Boolean
            AttackPlan(
                state = state, timer = clock(0), limit = clock(1),
                group = s.pInts[0].get(plan) as Int, targetId = (s.pShip.get(plan) as? ShipAPI)?.id,
                duration = pf(4).let { if (it >= Float.MAX_VALUE) it else it / tm },
                elapsed = pf(5) / tm, ammoAtStart = pf(8), maxShots = pf(9),
                aimTime = pf(1) / tm, aimClock = clock(13), speed = pf(2), minRange = pf(3), burst = pf(7),
                altIndex = s.pInts[1].get(plan) as Int,
                strike = pb(0), allDoNotAim = pb(1), friendlyFire = pb(3), usesFlux = pb(5),
                onTarget = clock(9), offTarget = clock(10), onTargetId = onTargetId, pullTimer = clock(14),
            )
        }.getOrElse { broken = true; null }
    }
}
