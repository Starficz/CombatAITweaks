package org.starficz.combataitweaks.trace

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.combat.BeamAPI
import com.fs.starfarer.api.combat.CombatEngineAPI
import com.fs.starfarer.api.combat.DamagingProjectileAPI
import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags
import com.fs.starfarer.api.combat.listeners.ApplyDamageResultAPI
import com.fs.starfarer.api.combat.listeners.DamageListener
import org.starficz.combataitweaks.sim.*

/**
 * The battle summary of a test game (`-Dcat.flight=true`), both sides, whole battle: written per round as
 * `cat_flight/<tag>_00_stats` (one JSON object) for `tools/battle_stats.py`.
 *
 * Until v3.5 this was also v2's flight recorder: a rolling buffer of ship states and forecasts, a forecast-vs-actual
 * audit and dumps on surprises. All of that hung off v2's fleet forecast and behaviour states and never ran under v3,
 * so it went; the summary is unchanged (v3 ships were never counted as CAT here, so the `st` keys are vanilla's
 * back-off flag for every ship).
 */
class FlightRecorder private constructor(private val engine: CombatEngineAPI) {
    private val attached = HashSet<String>()
    /**
     * Ships already killed: damage to them after the killing blow (their own death explosion, ~10 hits of ~1k raw at
     * once, then the wreck being shot) isn't counted; it was about half of "armor+hull taken" (run 34 analysis).
     */
    private val dead = HashSet<String>()

    /**
     * Keys: `s<side>.<what>` ship-seconds (all, in contact: an enemy within [CONTACT]; then, in contact, overloaded,
     * venting, hard flux bands, shield on, vanilla backing off), `d<side>.<what>` armor+hull taken (by the target's
     * mode, per [PERIOD] s period, backing off, and by source kind), `h<side>` hull taken, `sh<side>` shield damage taken.
     */
    private val stats = java.util.TreeMap<String, Double>()
    private fun add(key: String, v: Double) { stats[key] = (stats[key] ?: 0.0) + v }
    private var statsWritten = false
    private var lastStatsAt = 0f

    /** Writes the battle summary (once). */
    fun writeStats() {
        if (statsWritten) return
        statsWritten = true
        val tag = System.getProperty("cat.flight.tag") ?: "battle"
        val sb = StringBuilder("{")
        for ((k, v) in stats) { if (sb.length > 1) sb.append(','); sb.append('"').append(k).append("\":").append("%.2f".format(v)) }
        sb.append("}\n")
        write("cat_flight/${tag}_00_stats", sb)
    }

    private fun now() = engine.getTotalElapsedTime(false)

    private fun combat(s: ShipAPI) = s.isAlive && !s.isHulk && !s.isFighter && !s.isStationModule && s.owner in 0..1

    fun advance() {
        val t = now()
        for (s in engine.ships) {
            if (s.isFighter || s.owner !in 0..1) continue
            if (attached.add(s.id)) attach(s)
        }
        if (t - lastStatsAt >= STATE_EVERY) {
            val dt = (t - lastStatsAt).coerceIn(0f, 1f).toDouble()
            lastStatsAt = t
            for (s in engine.ships) if (combat(s)) accumulate(s, dt)
        }
    }

    /** One ship's share of the battle summary for the last [dt] seconds. */
    private fun accumulate(s: ShipAPI, dt: Double) {
        if (dt <= 0.0) return
        val side = s.owner
        add("s$side.all", dt)
        var best = Float.MAX_VALUE
        for (e in engine.ships) {
            if (!combat(e) || e.owner == side) continue
            val dx = e.location.x - s.location.x; val dy = e.location.y - s.location.y
            best = minOf(best, dx * dx + dy * dy)
        }
        if (best > CONTACT * CONTACT) return
        add("s$side.contact", dt)
        val f = s.fluxTracker
        when {
            f.isOverloaded -> add("s$side.overloaded", dt)
            f.isVenting -> add("s$side.venting", dt)
        }
        val hf = f.hardFlux / f.maxFlux.coerceAtLeast(1f)
        add("s$side.hf" + when { hf < 0.2f -> "0"; hf < 0.5f -> "2"; hf < 0.8f -> "5"; else -> "8" }, dt)
        if (s.shield != null && s.shield.isOn) add("s$side.shieldOn", dt)
        if (s.aiFlags?.hasFlag(AIFlags.BACKING_OFF) == true) add("s$side.st.vanillaBackingOff", dt)
    }

    private fun label(s: ShipAPI?): String? {
        if (s == null) return null
        if (s.isFighter || s.id.isNullOrEmpty()) {
            val carrier = s.wing?.sourceShip?.id ?: s.parentStation?.id
            return "f:" + (s.hullSpec?.hullId ?: "?") + (carrier?.let { "@$it" } ?: "")
        }
        if (s.isStationModule) return "m:" + (s.hullSpec?.hullId ?: "?") + (s.parentStation?.id?.let { "@$it" } ?: "")
        return s.id
    }

    private fun attach(ship: ShipAPI) {
        ship.addListener(DamageListener { source, target, r: ApplyDamageResultAPI ->
            if (target !== ship) return@DamageListener
            if (ship.isHulk || ship.id in dead) return@DamageListener
            // the killing blow still counts; anything after it doesn't
            if (ship.hitpoints <= 0f) dead += ship.id
            if (r.damageToShields <= 0f && r.totalDamageToArmor <= 0f && r.damageToHull <= 0f) return@DamageListener
            val t = now()
            // what each side takes, by the target's mode and period
            val side = ship.owner
            val ah = (r.totalDamageToArmor + r.damageToHull).toDouble()
            add("sh$side", r.damageToShields.toDouble())
            add("h$side", r.damageToHull.toDouble())
            if (ah > 0.0) {
                val f = ship.fluxTracker
                add("d$side." + when { f.isOverloaded -> "overloaded"; f.isVenting -> "venting"; else -> "other" }, ah)
                add("d$side.p" + (t / PERIOD).toInt(), ah)
                if (ship.aiFlags?.hasFlag(AIFlags.BACKING_OFF) == true) add("d$side.st.vanillaBackingOff", ah)
                val src = label(when (source) { is ShipAPI -> source; is DamagingProjectileAPI -> source.source; is BeamAPI -> source.source; else -> null })
                add("d$side.src." + when { src == null -> "none"; src.startsWith("f:dem_drone") -> "DEM"; src.startsWith("f:") -> "fighter"; src.startsWith("m:") -> "module"; else -> "ship" }, ah)
            }
        })
    }

    private fun write(name: String, text: StringBuilder) {
        try {
            Global.getSettings().writeTextFileToCommon(name, text.toString())
        } catch (e: Throwable) {
            Global.getLogger(FlightRecorder::class.java).warn("CAT flight recorder: write failed: $e")
        }
    }

    companion object {
        private const val KEY = "CAT_FLIGHT_RECORDER"
        const val STATE_EVERY = 0.1f
        /** The summary's contact range (an enemy ship this close) and damage periods. */
        const val CONTACT = 2000f
        const val PERIOD = 30f

        fun enabled(): Boolean = System.getProperty("cat.flight") == "true"

        /** This battle's recorder (created on first use when it's on), or null when off. */
        fun get(engine: CombatEngineAPI): FlightRecorder? {
            (engine.customData[KEY] as? FlightRecorder)?.let { return it }
            if (!enabled()) return null
            return FlightRecorder(engine).also { engine.customData[KEY] = it }
        }
    }
}
