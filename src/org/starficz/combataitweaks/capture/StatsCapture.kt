package org.starficz.combataitweaks.capture

import com.fs.starfarer.api.combat.listeners.ApplyDamageResultAPI
import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.combat.WeaponAPI
import com.fs.starfarer.combat.entities.Ship
import com.fs.starfarer.util.IntervalTracker
import org.starficz.combataitweaks.ReflectionUtils
import org.starficz.combataitweaks.ReflectionUtils.getFieldsMatching
import org.starficz.combataitweaks.sim.model.CaptureMath
import org.starficz.combataitweaks.sim.model.StatHistoryState

private typealias Field = ReflectionUtils.ReflectedField

private val INT = Int::class.javaPrimitiveType
private val FLOAT = Float::class.javaPrimitiveType
private val BOOL = Boolean::class.javaPrimitiveType

private fun instanceOnly(fs: List<Field>) = fs.filter { f -> runCatching { f.get(null) }.isFailure }

/**
 * Vanilla's ship statistics ([StatHistoryState]; Ship's `statistics`, obf combat/entities/I.java, each series an
 * obf combat/entities/A.java, RC7). Ship's field keeps its name (read directly: Ship.getStatistics() would create the
 * statistics, Ship.java:4269-4274, and start sampling for a ship vanilla hasn't); the statistics' fields are
 * obfuscated, so they are found by shape (declaration order is what the class file keeps; I.java:16-28): exactly 9
 * fields of one history class (1 int cap + 1 List of samples, A.java:8-9), 1 IntervalTracker and 2 Lists, in order
 * - histories: [0] hull level, [1] armor fraction, [2] flux level, [3] hard-flux level, [4] nearest-enemy edge
 *   distance, [5] BACKING_OFF, [6] damage taken, [7] damage dealt, [8] dealt to armor and hull (cap 60, the rest 20);
 * - lists: [0] damage results taken since the last sample, [1] dealt;
 * - a sample (A.o) holds 2 floats: [0] the value, [1] the duration.
 * Checked on the first statistics (the caps) and on every read (durations 0.75-1.25, BACKING_OFF 0 or 1): a mismatch
 * turns the capture off, logged once; snapshots then carry no statistics (null), as before. Main thread only.
 */
internal object ShipStatsCapture {
    private class Shape(val hist: List<Field>, val samples: Field, val tracker: Field, val pending: List<Field>)

    private var statsField: Field? = null
    private var shape: Shape? = null
    private var shapeChecked = false
    private var sampleValue: Field? = null
    private var sampleDur: Field? = null
    private var broken = false

    private const val FLUX = 2
    private const val HARD = 3
    private const val NEAREST = 4
    private const val BACKING = 5
    private const val TAKEN = 6
    private const val DEALT = 7

    private fun switchOff(why: String) {
        broken = true
        com.fs.starfarer.api.Global.getLogger(ShipStatsCapture::class.java).warn("CAT: ship statistics capture off: $why")
    }

    private fun shapeOf(c: Class<*>): Shape? {
        val all = instanceOnly(c.getFieldsMatching())
        fun isHistory(t: Class<*>): Boolean {
            if (t.isPrimitive || t.isArray || t.name.startsWith("java.")) return false
            val fs = instanceOnly(t.getFieldsMatching())
            return fs.size == 2 && fs.count { it.type == INT } == 1 && fs.count { List::class.java.isAssignableFrom(it.type) } == 1
        }
        val hist = all.filter { isHistory(it.type) }
        val trackers = all.filter { it.type == IntervalTracker::class.java }
        val lists = all.filter { List::class.java.isAssignableFrom(it.type) }
        if (hist.size != 9 || hist.any { it.type != hist[0].type } || trackers.size != 1 || lists.size != 2) return null
        val samples = instanceOnly(hist[0].type.getFieldsMatching()).single { List::class.java.isAssignableFrom(it.type) }
        return Shape(hist, samples, trackers[0], lists)
    }

    /** The caps (20 x 8, then 60: I.java:25) on the first statistics read; false: another class than expected. */
    private fun capsMatch(s: Shape, stats: Any): Boolean {
        val capField = instanceOnly(s.hist[0].type.getFieldsMatching()).single { it.type == INT }
        val caps = s.hist.map { capField.get(it.get(stats) ?: return false) as Int }
        return caps.dropLast(1).all { it == 20 } && caps.last() == 60
    }

    private fun series(s: Shape, stats: Any, k: Int): Pair<FloatArray, FloatArray?> {
        val list = s.samples.get(s.hist[k].get(stats) ?: return Pair(FloatArray(0), null)) as List<*>
        val n = list.size
        val v = FloatArray(n)
        val d = if (k == BACKING) FloatArray(n) else null
        for (i in 0 until n) {
            val e = list[i] ?: continue
            val vf = sampleValue ?: run {
                val fl = instanceOnly(e.javaClass.getFieldsMatching()).filter { it.type == FLOAT }
                if (fl.size != 2) { switchOff("${e.javaClass.name}: ${fl.size} floats, expected 2"); return Pair(FloatArray(0), null) }
                sampleDur = fl[1]
                fl[0].also { sampleValue = it }
            }
            v[i] = vf.get(e) as Float
            if (d != null) d[i] = sampleDur!!.get(e) as Float
        }
        return Pair(v, d)
    }

    private fun pendingSum(s: Shape, stats: Any, k: Int): Float {
        var sum = 0f
        for (r in s.pending[k].get(stats) as? List<*> ?: return 0f) {
            val a = r as? ApplyDamageResultAPI ?: continue
            sum += a.damageToHull + a.damageToShields + a.totalDamageToArmor
        }
        return sum
    }

    /** [ship]'s statistics now, the next sample's time in engine seconds by [timeMult]; null: a fighter, or the capture is off. */
    fun of(ship: ShipAPI, timeMult: Float): StatHistoryState? {
        if (broken || ship.isFighter || ship !is Ship) return null
        return runCatching {
            val sf = statsField ?: Ship::class.java.getFieldsMatching(name = "statistics").single().also { statsField = it }
            val stats = sf.get(ship) ?: return StatHistoryState()
            val s = shape ?: shapeOf(stats.javaClass)?.also { shape = it }
                ?: run { switchOff("${stats.javaClass.name}'s fields don't match the shape"); return null }
            if (!shapeChecked) {
                if (!capsMatch(s, stats)) { switchOff("the history caps aren't 20 x 8 then 60"); return null }
                shapeChecked = true
            }
            val (backing, dur) = series(s, stats, BACKING)
            if (broken) return null
            val raw = listOf(dur ?: FloatArray(0), backing, series(s, stats, NEAREST).first, series(s, stats, FLUX).first,
                series(s, stats, HARD).first, series(s, stats, TAKEN).first, series(s, stats, DEALT).first)
            val a = CaptureMath.newestAligned(raw)
            if (!CaptureMath.statsPlausible(a[0], a[1])) { switchOff("durations or BACKING_OFF samples out of range"); return null }
            val tm = if (timeMult > 0f) timeMult else 1f
            val tracker = s.tracker.get(stats) as? IntervalTracker
            StatHistoryState(
                dur = a[0], backing = a[1], nearest = a[2], flux = a[3], hard = a[4], taken = a[5], dealt = a[6],
                // a sample taken this frame: the next interval is drawn on the next advance (0.75-1.25 s), its mean
                nextIn = tracker?.let { (if (it.intervalElapsed()) 1f else it.remaining) / tm } ?: -1f,
                takenPending = pendingSum(s, stats, 0), dealtPending = pendingSum(s, stats, 1),
            )
        }.getOrElse { switchOff(it.toString()); null }
    }
}

/**
 * The time to the next shot of a projectile burst under way ([CaptureMath.burstNextShot]): getCooldownRemaining reads
 * 0 mid-burst (ship/A/O0oO.java:1005-1014, RC7), so it comes from the weapon's fire tracker (trackers/B.java) and its
 * timer (trackers/D.java). Both are obfuscated, found by shape: the weapon class holds exactly one field whose class
 * holds exactly one timer, a class of exactly 4 floats, 2 booleans and 1 field of a 4-constant enum (D.java:4-10), in
 * order [0] charge time, [1] cooldown, [2] elapsed, [3] carry-over; the enum's ordinals are the states
 * (trackers/OOoO.java). In a burst the tracker sets the charge time to 0 and the cooldown to the burst delay
 * (B.java:148-151; a script's setRefireDelay can change the cooldown, so the progress is read against the timer's own):
 * a non-zero charge time or an elapsed time past the cooldown turns the capture off, logged once, as does a weapon in
 * a burst without the shape. Shapes are cached
 * per weapon class; only weapons in a burst are read. Main thread only.
 */
internal object BurstTimerCapture {
    private class Shape(val tracker: Field, val timer: Field, val floats: List<Field>, val state: Field)

    private val shapes = HashMap<Class<*>, Shape?>()
    private var broken = false

    private fun switchOff(why: String) {
        broken = true
        com.fs.starfarer.api.Global.getLogger(BurstTimerCapture::class.java).warn("CAT: burst timer capture off: $why")
    }

    private fun timerShape(t: Class<*>): Pair<List<Field>, Field>? {
        if (t.isPrimitive || t.isArray || t.isEnum || t.name.startsWith("java.")) return null
        val fs = instanceOnly(t.getFieldsMatching())
        val floats = fs.filter { it.type == FLOAT }
        val enums = fs.filter { it.type.isEnum && it.type.enumConstants?.size == 4 }
        if (floats.size != 4 || fs.count { it.type == BOOL } != 2 || enums.size != 1) return null
        return Pair(floats, enums[0])
    }

    private fun shapeOf(c: Class<*>): Shape? {
        val found = ArrayList<Shape>()
        for (f in instanceOnly(c.getFieldsMatching(searchSuperclass = true))) {
            val t = f.type
            if (t.isPrimitive || t.isArray || t.isEnum || t.name.startsWith("java.")) continue
            val timers = instanceOnly(t.getFieldsMatching()).mapNotNull { g -> timerShape(g.type)?.let { g to it } }
            if (timers.size == 1) found += timers[0].let { (g, s) -> Shape(f, g, s.first, s.second) }
        }
        return found.singleOrNull()
    }

    /**
     * [w]'s seconds to its next burst shot, by [burstDelay] (the burst delay now, in the time [SimWeapon.phaseTimeLeft]
     * counts); -1: not in a burst, a beam, or the capture is off.
     */
    fun of(w: WeaponAPI, burstDelay: Float): Float {
        if (broken || w.isBeam || !w.isInBurst) return -1f
        return runCatching {
            val s = shapes.getOrPut(w.javaClass) { shapeOf(w.javaClass) }
                ?: run { switchOff("${w.javaClass.name} has no fire tracker of the expected shape"); return -1f }
            val timer = s.timer.get(s.tracker.get(w) ?: return -1f) ?: return -1f
            val state = (s.state.get(timer) as Enum<*>).ordinal
            val charge = s.floats[0].get(timer) as Float
            val cooldown = s.floats[1].get(timer) as Float
            val elapsed = s.floats[2].get(timer) as Float
            // in a burst the tracker zeroes the timer's charge time (B.java:149), and a cooling-down timer's elapsed time
            // stays under its cooldown (D.java:63-67): otherwise the floats are in another order than this reads
            if (charge != 0f || (state == CaptureMath.TIMER_COOLDOWN && elapsed > cooldown + 1e-3f)) {
                switchOff("${w.spec?.weaponId}: in a burst, timer charge $charge, cooldown $cooldown, elapsed $elapsed"); return -1f
            }
            CaptureMath.burstNextShot(state, if (cooldown > 0f) elapsed / cooldown else 1f, burstDelay)
        }.getOrElse { switchOff(it.toString()); -1f }
    }
}
