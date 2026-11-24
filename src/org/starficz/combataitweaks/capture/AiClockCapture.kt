package org.starficz.combataitweaks.capture

import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.combat.ShipwideAIFlags
import com.fs.starfarer.combat.ai.BasicShipAI
import org.starficz.combataitweaks.ReflectionUtils
import org.starficz.combataitweaks.ReflectionUtils.getFieldsMatching

/**
 * The clock of vanilla's current maneuver, which no API reads (BasicShipAI.java:67 `sequence`, the maneuver queue
 * combat/ai/movement/maneuvers/I.java, RC7): BasicShipAI.setManeuver (:618-627) queues a maneuver with a duration
 * (the caller's +-0.5 s at random, at least 0.5 s); the queue's entry (I.o, I.java:91-121) counts the time it has run
 * and ends the maneuver past its duration (:104-108), and the AI picks the next one. Its fields are obfuscated, so they
 * are found by shape, as [StrafeCapture] finds the strafe's: I holds exactly one instance field of its own inner entry
 * class (`Ò00000`, :10, the running entry); the entry holds the maneuver, exactly 2 floats, in declaration order
 * [0] the duration (`String`) and [1] the time run (`Õ00000`), and 1 boolean (done). A queue that doesn't match turns
 * the capture off, logged once: snapshots then carry no maneuver clock (-1), as before. Main thread only.
 */
internal object ManeuverClockCapture {
    private class Shape(val entry: ReflectionUtils.ReflectedField, val duration: ReflectionUtils.ReflectedField,
                        val elapsed: ReflectionUtils.ReflectedField)

    private var sequenceField: ReflectionUtils.ReflectedField? = null
    private var shape: Shape? = null
    private var broken = false

    private val FLOAT = Float::class.javaPrimitiveType
    private val BOOL = Boolean::class.javaPrimitiveType

    private fun switchOff(why: String) {
        broken = true
        com.fs.starfarer.api.Global.getLogger(ManeuverClockCapture::class.java).warn("CAT: maneuver clock capture off: $why")
    }

    private fun instanceOnly(fs: List<ReflectionUtils.ReflectedField>) = fs.filter { f -> runCatching { f.get(null) }.isFailure }

    private fun shapeOf(seq: Class<*>): Shape? {
        val entries = instanceOnly(seq.getFieldsMatching()).filter { it.type.enclosingClass === seq }
        if (entries.size != 1) return null
        val all = instanceOnly(entries[0].type.getFieldsMatching())
        val floats = all.filter { it.type == FLOAT }
        val bools = all.count { it.type == BOOL }
        if (floats.size != 2 || bools != 1) return null
        return Shape(entries[0], floats[0], floats[1])
    }

    /** The ship's AI's current maneuver's class name (simple; obfuscated for some), "" none or not vanilla's AI. */
    fun name(ship: ShipAPI): String =
        runCatching { (ship.shipAI as? BasicShipAI)?.currentManeuver?.javaClass?.simpleName }.getOrNull() ?: ""

    /**
     * [ship]'s current maneuver's (time run, duration), engine seconds by [timeMult] (the AI's clocks run on the ship's
     * time, as [AttackPlanCapture]'s); null: no maneuver, not vanilla's AI, or the capture is off.
     */
    fun of(ship: ShipAPI, timeMult: Float): FloatArray? {
        if (broken) return null
        val ai = ship.shipAI as? BasicShipAI ?: return null
        return runCatching {
            val f = sequenceField ?: BasicShipAI::class.java.getFieldsMatching(name = "sequence").single().also { sequenceField = it }
            val seq = f.get(ai) ?: return null
            val s = shape ?: shapeOf(seq.javaClass)?.also { shape = it }
                ?: run { switchOff("${seq.javaClass.name}'s fields don't match the shape"); return null }
            val entry = s.entry.get(seq) ?: return null
            val tm = if (timeMult > 0f) timeMult else 1f
            val duration = s.duration.get(entry) as Float
            val elapsed = s.elapsed.get(entry) as Float
            // a duration is at least 0.5 s (setManeuver) and the time run can't be negative: otherwise the floats are
            // in another order than this capture reads
            if (duration < 0.5f - 1e-4f || elapsed < 0f) { switchOff("duration $duration, elapsed $elapsed: unexpected"); return null }
            floatArrayOf(elapsed / tm, duration / tm)
        }.getOrElse { switchOff(it.toString()); null }
    }
}

/**
 * How long each set AI flag stays set (ShipwideAIFlags, API source, RC7): its private `flags` map holds per flag a
 * FlagData with `elapsed` and `durationOverride`; advance() drops a flag once elapsed passes its override, or
 * [ShipwideAIFlags.FLAG_DURATION] (0.5 s) without one, and setting a set flag again only resets elapsed (the override
 * stays the first set's). The fields are read by name (the class isn't obfuscated); a mismatch turns the capture off,
 * logged once. Main thread only.
 */
internal object FlagClockCapture {
    private var mapField: ReflectionUtils.ReflectedField? = null
    private var elapsedField: ReflectionUtils.ReflectedField? = null
    private var overrideField: ReflectionUtils.ReflectedField? = null
    private var broken = false

    private fun switchOff(why: String) {
        broken = true
        com.fs.starfarer.api.Global.getLogger(FlagClockCapture::class.java).warn("CAT: AI flag clock capture off: $why")
    }

    /**
     * Seconds each of [flags] has left, in that order (engine seconds by [timeMult]; -1 unknown); null: the capture is
     * off.
     */
    fun of(aiFlags: ShipwideAIFlags, flags: List<ShipwideAIFlags.AIFlags>, timeMult: Float): FloatArray? {
        if (broken || flags.isEmpty()) return null
        return runCatching {
            val mf = mapField ?: ShipwideAIFlags::class.java.getFieldsMatching(name = "flags").single().also { mapField = it }
            val map = mf.get(aiFlags) as? Map<*, *> ?: run { switchOff("no flags map"); return null }
            val tm = if (timeMult > 0f) timeMult else 1f
            FloatArray(flags.size) { k ->
                val data = map[flags[k]] ?: return@FloatArray -1f
                val ef = elapsedField ?: data.javaClass.getFieldsMatching(name = "elapsed").single().also { elapsedField = it }
                val of = overrideField ?: data.javaClass.getFieldsMatching(name = "durationOverride").single().also { overrideField = it }
                val elapsed = ef.get(data) as Float
                val override = of.get(data) as Float
                val limit = if (override > 0f) override else ShipwideAIFlags.FLAG_DURATION
                maxOf(0f, limit - elapsed) / tm
            }
        }.getOrElse { switchOff(it.toString()); null }
    }
}
