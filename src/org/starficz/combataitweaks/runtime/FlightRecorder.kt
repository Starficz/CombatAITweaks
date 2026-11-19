package org.starficz.combataitweaks.runtime

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.combat.BeamAPI
import com.fs.starfarer.api.combat.CombatEngineAPI
import com.fs.starfarer.api.combat.DamagingProjectileAPI
import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.combat.listeners.ApplyDamageResultAPI
import com.fs.starfarer.api.combat.listeners.DamageListener
import org.starficz.combataitweaks.CombatAIv2
import org.starficz.combataitweaks.decide.VentController
import org.starficz.combataitweaks.predictor.FleetOutlook
import org.starficz.combataitweaks.sim.DT
import org.starficz.combataitweaks.sim.NEVER

/**
 * The flight recorder (2026-11-16): always on in test games (`-Dcat.flight=true`), cheap, and written to disk only
 * when something worth a look happens. Rounds can't be replayed (same seed, different fight), so the record has to
 * be running when it happens.
 *
 * - Kept in memory, the last [KEEP] seconds: the landed fleet forecasts' schedules (every [PLAN_EVERY] s) and per-ship forecasts (hull,
 *   armor, flux, overload; from the lean sims, no detail mode), every ship's state [STATE_EVERY] (position, velocity,
 *   hull, armor, flux, venting, overload, CAT's state and commit order) with CAT's decision lines when they change,
 *   and every hit's result (shield, armor, hull, from whom).
 * - The audit, always: every [AUDIT_EVERY] s per CAT ship, the forecast hull loss and overload over the next
 *   [WINDOW] s against what happened; and every ship backing off, whether it actually got further from its nearest
 *   enemy over 1 s. Summed per battle ([summary], on the tuning round's TUNE line).
 * - Triggers write the buffer ("cat_flight/TAG_N" in saves/common): hull lost beyond the forecast (more than
 *   [UNFORECAST_HULL] of max hull), an overload not forecast, a CAT ship's death, a back-off that closed in. At most
 *   one per ship and kind every [COOLDOWN] s and [MAX_DUMPS] per battle.
 */
class FlightRecorder private constructor(private val engine: CombatEngineAPI) {
    private class Entry(val t: Float, val line: String)

    private val buffer = ArrayDeque<Entry>()
    private val attached = HashSet<String>()
    /**
     * Ships already killed: damage to them after the killing blow (their own death explosion, ~10 hits of ~1k raw at
     * once, then the wreck being shot) isn't counted; it was about half of "armor+hull taken" (run 34 analysis).
     */
    private val dead = HashSet<String>()
    private val lastReason = HashMap<String, String>()
    private var lastState = -99f
    private var lastForecast: FleetOutlook? = null
    private var lastPlanKept = -99f

    /** An audit window: what the forecast said for [shipId] from [from] to [from] + [WINDOW]. */
    private class Window(val shipId: String, val from: Float, val hullAt: Float, val maxHull: Float,
                         val forecastHull: Float, val forecastOverload: Boolean, var overloaded: Boolean = false)
    private val windows = ArrayList<Window>()
    private val lastWindow = HashMap<String, Float>()
    /** Back-offs being checked: ship, when, distance to its nearest enemy then. */
    private class Retreat(val shipId: String, val at: Float, val dist: Float)
    private val retreats = ArrayList<Retreat>()
    private val lastRetreat = HashMap<String, Float>()
    private val lastDump = HashMap<String, Float>()
    private val dumpsByKind = HashMap<String, Int>()

    /**
     * The battle summary, both sides, whole battle (2026-11-16: the dumps cover mostly the approach). Keys:
     * `s<side>.<what>` ship-seconds (all, in contact: an enemy within [CONTACT]; then, in contact, overloaded, venting,
     * hard flux bands, CAT states), `d<side>.<what>` armor+hull taken (by the target's mode and CAT state, and per
     * [PERIOD] s period), `h<side>` hull taken, `sh<side>` shield damage taken. Written per round as
     * cat_flight/<tag>_00_stats (one JSON object).
     */
    private val stats = java.util.TreeMap<String, Double>()
    private fun add(key: String, v: Double) { stats[key] = (stats[key] ?: 0.0) + v }
    private var statsWritten = false

    // the audit, summed over the battle (hull as shares of max hull)
    var auditWindows = 0; private set
    var forecastHull = 0f; private set
    var actualHull = 0f; private set
    var unforecastHull = 0f; private set
    var overloadsForecast = 0; private set
    var overloadsActual = 0; private set
    var overloadsUnforecast = 0; private set
    var retreatChecks = 0; private set
    var retreatsClosing = 0; private set
    var dumps = 0; private set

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

    /** One line for the TUNE round line (and the battle summary written alongside). */
    fun summary(): String = writeStats().let { "" } + "audit=%d:%.3f:%.3f:%.3f ov=%d/%d/%d ret=%d/%d dumps=%d".format(auditWindows,
        forecastHull, actualHull, unforecastHull, overloadsForecast, overloadsActual, overloadsUnforecast,
        retreatsClosing, retreatChecks, dumps)

    private fun now() = engine.getTotalElapsedTime(false)

    private fun keep(t: Float, line: String) {
        buffer.addLast(Entry(t, line))
        while (buffer.isNotEmpty() && buffer.first().t < t - KEEP) buffer.removeFirst()
    }

    private fun isCat(s: ShipAPI) = s.hasListenerOfClass(CombatAIv2::class.java)
    private fun combat(s: ShipAPI) = s.isAlive && !s.isHulk && !s.isFighter && !s.isStationModule && s.owner in 0..1

    // ------------------------------------------------------------------------------------------------ each frame

    fun advance() {
        val t = now()
        var catPresent = false
        for (s in engine.ships) {
            if (s.isFighter || s.owner !in 0..1) continue
            if (attached.add(s.id)) attach(s)
            if (isCat(s)) catPresent = true
        }
        // the battle summary, in every battle (vanilla rounds give the baseline)
        if (t - lastStatsAt >= STATE_EVERY) {
            val dt = (t - lastStatsAt).coerceIn(0f, 1f).toDouble()
            lastStatsAt = t
            for (s in engine.ships) if (combat(s)) accumulate(s, dt)
        }
        if (!catPresent) return
        if (t - lastState >= STATE_EVERY) {
            lastState = t
            recordStates(t)
        }
        audit(t)
    }

    private fun recordStates(t: Float) {
        for (s in engine.ships) {
            if (!combat(s)) continue
            val cat = isCat(s)
            val f = s.fluxTracker
            val sb = StringBuilder(200)
            sb.append("{\"k\":\"s\",\"t\":").f(t, 2).append(",\"id\":\"").append(s.id).append("\",\"own\":").append(s.owner)
                .append(",\"x\":").f(s.location.x, 0).append(",\"y\":").f(s.location.y, 0)
                .append(",\"vx\":").f(s.velocity.x, 0).append(",\"vy\":").f(s.velocity.y, 0)
                .append(",\"f\":").f(s.facing, 0).append(",\"hp\":").f(s.hitpoints, 0)
                .append(",\"ar\":").f(armorShare(s), 3).append(",\"fx\":").f(f.fluxLevel, 3)
                .append(",\"hf\":").f(f.hardFlux / f.maxFlux.coerceAtLeast(1f), 3)
                .append(",\"v\":").append(f.isVenting).append(",\"o\":").append(f.isOverloaded)
            if (cat) {
                sb.append(",\"st\":\"").append(s.customData[CombatAIv2.BEHAVIOR_STATE] ?: "").append('"')
            }
            sb.append('}')
            keep(t, sb.toString())
            if (cat) {
                // the decision lines, only when they change
                for ((key, k) in listOf(org.starficz.combataitweaks.decide.MoveController.TRACE to "mv",
                        VentController.TRACE to "vt")) {
                    val r = s.customData[key]?.toString() ?: continue
                    val id = s.id + k
                    if (lastReason[id] == r) continue
                    lastReason[id] = r
                    keep(t, "{\"k\":\"r\",\"t\":%.2f,\"id\":\"%s\",\"%s\":\"%s\"}".format(t, s.id, k, esc(r)))
                }
            }
        }
    }

    private var lastStatsAt = 0f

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
        if (isCat(s)) add("s$side.st.${s.customData[CombatAIv2.BEHAVIOR_STATE] ?: "?"}", dt)
        else if (s.aiFlags?.hasFlag(com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags.BACKING_OFF) == true) add("s$side.st.vanillaBackingOff", dt)
    }

    /**
     * Who fired: a ship by its id; a fighter or drone (no fleet member, so no id of its own) as
     * "f:HULL@CARRIER_ID"; a module as "m:HULL@PARENT_ID".
     */
    private fun label(s: ShipAPI?): String? {
        if (s == null) return null
        if (s.isFighter || s.id.isNullOrEmpty()) {
            val carrier = s.wing?.sourceShip?.id ?: s.parentStation?.id
            return "f:" + (s.hullSpec?.hullId ?: "?") + (carrier?.let { "@$it" } ?: "")
        }
        if (s.isStationModule) return "m:" + (s.hullSpec?.hullId ?: "?") + (s.parentStation?.id?.let { "@$it" } ?: "")
        return s.id
    }

    private fun armorShare(s: ShipAPI): Float {
        val g = s.armorGrid ?: return 0f
        val cells = g.grid
        var sum = 0f
        for (col in cells) for (c in col) sum += c
        val full = g.maxArmorInCell * cells.size * (cells.firstOrNull()?.size ?: 0)
        return if (full > 0f) sum / full else 0f
    }

    private fun attach(ship: ShipAPI) {
        ship.addListener(DamageListener { source, target, r: ApplyDamageResultAPI ->
            if (target !== ship) return@DamageListener
            if (ship.isHulk || ship.id in dead) return@DamageListener
            // the killing blow still counts; anything after it doesn't
            if (ship.hitpoints <= 0f) dead += ship.id
            if (r.damageToShields <= 0f && r.totalDamageToArmor <= 0f && r.damageToHull <= 0f) return@DamageListener
            val shooter = when (source) {
                is ShipAPI -> source
                is DamagingProjectileAPI -> source.source
                is BeamAPI -> source.source
                else -> null
            }
            val weapon = when (source) {
                is DamagingProjectileAPI -> source.weapon?.id ?: source.projectileSpecId
                is BeamAPI -> source.weapon?.id
                else -> null
            }
            val t = now()
            // the battle summary: what each side takes, by the target's mode, CAT state and period
            val side = ship.owner
            val ah = (r.totalDamageToArmor + r.damageToHull).toDouble()
            add("sh$side", r.damageToShields.toDouble())
            add("h$side", r.damageToHull.toDouble())
            if (ah > 0.0) {
                val f = ship.fluxTracker
                add("d$side." + when { f.isOverloaded -> "overloaded"; f.isVenting -> "venting"; else -> "other" }, ah)
                add("d$side.p" + (t / PERIOD).toInt(), ah)
                if (isCat(ship)) add("d$side.st.${ship.customData[CombatAIv2.BEHAVIOR_STATE] ?: "?"}", ah)
                else if (ship.aiFlags?.hasFlag(com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags.BACKING_OFF) == true) add("d$side.st.vanillaBackingOff", ah)
                val src = label(when (source) { is ShipAPI -> source; is DamagingProjectileAPI -> source.source; is BeamAPI -> source.source; else -> null })
                add("d$side.src." + when { src == null -> "none"; src.startsWith("f:dem_drone") -> "DEM"; src.startsWith("f:") -> "fighter"; src.startsWith("m:") -> "module"; else -> "ship" }, ah)
            }
            keep(t, "{\"k\":\"hit\",\"t\":%.2f,\"tgt\":\"%s\",\"src\":%s,\"wpn\":%s,\"sh\":%.0f,\"ar\":%.0f,\"hl\":%.0f}".format(
                t, ship.id, label(shooter)?.let { "\"${esc(it)}\"" } ?: "null", weapon?.let { "\"${esc(it)}\"" } ?: "null",
                r.damageToShields, r.totalDamageToArmor, r.damageToHull))
        })
    }

    // ----------------------------------------------------------------------------------------------- forecasts

    /** A fleet forecast landed ([PredictorManager]): kept, and the start of audit windows for the CAT ships. */
    fun onForecast(f: FleetOutlook, latency: Float) {
        val t = now()
        lastForecast = f
        val age = t - f.startTime
        if (t - lastPlanKept >= PLAN_EVERY) {
            lastPlanKept = t
            keepPlan(f, t, latency)
        }
        audits(f, t, age)
    }

    private fun keepPlan(f: FleetOutlook, t: Float, latency: Float) = keep(t, planJson(f, t, latency))


    private fun audits(f: FleetOutlook, t: Float, age: Float) {
        // audit windows: the forecast over the next WINDOW seconds from now, per CAT ship, at most every AUDIT_EVERY
        for (s in engine.ships) {
            if (!combat(s) || !isCat(s)) continue
            if (t - (lastWindow[s.id] ?: -99f) < AUDIT_EVERY) continue
            val o = f.result.ships[s.id]?.outcome ?: continue
            lastWindow[s.id] = t
            val a = o.at(age.coerceAtLeast(DT)); val b = o.at(age + WINDOW)
            val fcHull = (o.hullLost[b] - o.hullLost[a]).coerceAtLeast(0f)
            val fcOv = o.overloadStart >= 0f && o.overloadStart >= age && o.overloadStart <= age + WINDOW
            windows += Window(s.id, t, s.hitpoints, s.maxHitpoints, fcHull, fcOv, s.fluxTracker.isOverloaded)
        }
    }


    // ------------------------------------------------------------------------------------------------- audit

    private fun audit(t: Float) {
        val byId = HashMap<String, ShipAPI>()
        for (s in engine.ships) byId[s.id] = s
        // windows: overloads as they start, the hull at the end
        val it = windows.iterator()
        while (it.hasNext()) {
            val w = it.next()
            val s = byId[w.shipId]
            val alive = s != null && s.isAlive && !s.isHulk
            if (alive && s!!.fluxTracker.isOverloaded && !w.overloaded) {
                w.overloaded = true
                overloadsActual++
                if (!w.forecastOverload) {
                    overloadsUnforecast++
                    trigger(t, "overload_unforecast", w.shipId, "window from %.2f".format(w.from))
                }
            }
            if (t - w.from < WINDOW && alive) continue
            it.remove()
            val hullNow = if (alive) s!!.hitpoints else 0f
            val actual = ((w.hullAt - hullNow) / w.maxHull.coerceAtLeast(1f)).coerceAtLeast(0f)
            val fc = w.forecastHull / w.maxHull.coerceAtLeast(1f)
            auditWindows++
            forecastHull += fc
            actualHull += actual
            unforecastHull += (actual - fc).coerceAtLeast(0f)
            if (w.forecastOverload) overloadsForecast++
            if (!alive && s != null) trigger(t, "death", w.shipId, "window from %.2f".format(w.from))
            else if (actual - fc > UNFORECAST_HULL) {
                trigger(t, "hull_unforecast", w.shipId, "window from %.2f: forecast %.3f, actual %.3f".format(w.from, fc, actual))
            }
        }
        // back-offs: did it get further from its nearest enemy over 1 s?
        val rt = retreats.iterator()
        while (rt.hasNext()) {
            val r = rt.next()
            if (t - r.at < 1f) continue
            rt.remove()
            val s = byId[r.shipId] ?: continue
            if (!s.isAlive || s.isHulk) continue
            val d = nearestEnemy(s) ?: continue
            retreatChecks++
            if (d < r.dist - RETREAT_SLACK) {
                retreatsClosing++
                trigger(t, "retreat_closing", r.shipId, "nearest enemy %.0f -> %.0f".format(r.dist, d))
            }
        }
        for (s in engine.ships) {
            if (!combat(s) || !isCat(s)) continue
            val st = s.customData[CombatAIv2.BEHAVIOR_STATE]?.toString()
            if (st != "BACK_OFF" && st != "VENTING") continue
            if (t - (lastRetreat[s.id] ?: -99f) < 1f) continue
            lastRetreat[s.id] = t
            nearestEnemy(s)?.let { retreats += Retreat(s.id, t, it) }
        }
    }

    private fun nearestEnemy(s: ShipAPI): Float? {
        var best = Float.MAX_VALUE
        for (e in engine.ships) {
            if (!combat(e) || e.owner == s.owner) continue
            val dx = e.location.x - s.location.x; val dy = e.location.y - s.location.y
            best = minOf(best, dx * dx + dy * dy)
        }
        return if (best == Float.MAX_VALUE) null else kotlin.math.sqrt(best)
    }

    // -------------------------------------------------------------------------------------------------- dumps

    private fun trigger(t: Float, kind: String, shipId: String, detail: String) {
        val key = "$shipId/$kind"
        if (t - (lastDump[key] ?: -99f) < COOLDOWN || dumps >= MAX_DUMPS) return
        // per kind: back-offs closing in are common early and would use up the round's dumps
        if ((dumpsByKind[kind] ?: 0) >= (KIND_CAP[kind] ?: MAX_DUMPS)) return
        dumpsByKind[kind] = (dumpsByKind[kind] ?: 0) + 1
        lastDump[key] = t
        dumps++
        val tag = System.getProperty("cat.flight.tag") ?: "battle"
        val head = "{\"k\":\"trigger\",\"t\":%.2f,\"kind\":\"%s\",\"ship\":\"%s\",\"detail\":\"%s\",\"settings\":\"%s\"}".format(
            t, kind, shipId, esc(detail), esc(org.starficz.combataitweaks.sim.Tuning.describe()))
        val sb = StringBuilder(head.length + buffer.size * 120)
        sb.append(head).append('\n')
        // ship states every STATE_EVERY s only in the last DETAIL s before the trigger; before that every
        // THIN_STATE_EVERY s (the decision and forecast lines are all kept)
        var lastThin = -99f
        for (e in buffer) {
            if (e.t < t - DETAIL && e.line.startsWith(STATE_PREFIX)) {
                if (e.t != lastThin && e.t - lastThin < THIN_STATE_EVERY - 0.01f) continue
                lastThin = e.t
            }
            sb.append(e.line).append('\n')
        }
        write("cat_flight/${tag}_%02d_$kind".format(dumps), sb)
    }

    private fun write(name: String, text: StringBuilder) {
        // the game allows each session WRITE_LIMIT characters of writes in all (2026-11-16: run 14's dumps used it
        // up after ~4 h and the harness's next result write crashed every game); the recorder stops below that
        if (written + text.length > BUDGET) {
            if (!budgetSpent) Global.getLogger(FlightRecorder::class.java).warn("CAT flight recorder: write budget spent, no more dumps this session")
            budgetSpent = true
            return
        }
        written += text.length
        try {
            if (text.length <= CHUNK) Global.getSettings().writeTextFileToCommon(name, text.toString())
            else {
                var part = 0
                var from = 0
                while (from < text.length) {
                    val end = minOf(text.length, from + CHUNK).let { e -> text.lastIndexOf("\n", e).takeIf { it > from } ?: e }
                    Global.getSettings().writeTextFileToCommon("${name}_p$part", text.substring(from, end))
                    from = end
                    part++
                }
            }
        } catch (e: Throwable) {
            Global.getLogger(FlightRecorder::class.java).warn("CAT flight recorder: write failed: $e")
        }
    }

    companion object {
        private const val KEY = "CAT_FLIGHT_RECORDER"
        const val KEEP = 15f
        const val STATE_EVERY = 0.1f
        /** Forecasts kept in the buffer at most this often (the audit still reads every one). */
        const val PLAN_EVERY = 0.25f
        const val AUDIT_EVERY = 1f
        const val WINDOW = 3f
        const val UNFORECAST_HULL = 0.02f
        const val RETREAT_SLACK = 50f
        const val COOLDOWN = 10f
        const val MAX_DUMPS = 5
        private val KIND_CAP = mapOf("retreat_closing" to 1)
        /** The battle summary's contact range (an enemy ship this close) and damage periods. */
        const val CONTACT = 2000f
        const val PERIOD = 30f
        /** Dumps carry every ship state only in the last DETAIL s before the trigger, every THIN_STATE_EVERY s before. */
        const val DETAIL = 3f
        const val THIN_STATE_EVERY = 0.2f
        private const val STATE_PREFIX = "{\"k\":\"s\","
        /** Characters the recorder may write per game session (the game's own limit is 524288000 for everything). */
        const val BUDGET = 300_000_000L
        @Volatile private var written = 0L
        @Volatile private var budgetSpent = false
        /** Forecast series kept every SAMPLE steps (0.25 s). */
        const val SAMPLE = 5
        private const val CHUNK = 900_000

        fun enabled(): Boolean = System.getProperty("cat.flight") == "true"

        /** This battle's recorder (created on first use when it's on), or null when off. */
        fun get(engine: CombatEngineAPI): FlightRecorder? {
            (engine.customData[KEY] as? FlightRecorder)?.let { return it }
            if (!enabled()) return null
            return FlightRecorder(engine).also { engine.customData[KEY] = it }
        }

        /**
         * A landed fleet forecast as one JSON line (`"k":"plan"`): each ship's commit schedule (retreat, vent, vent end;
         * -1 never), overload time, and hull lost, armor lost and flux every [SAMPLE] steps. Also written to the battle
         * trace ([TraceRecorder.recordFleet]), there with [positions]: each ship's forecast position (`px`, `py`) at the
         * same samples, from the forecast's motion (the user: fleet position predictions against reality).
         */
        fun planJson(f: FleetOutlook, t: Float, latency: Float, positions: Boolean = false): String {
            val sb = StringBuilder(4000)
            sb.append("{\"k\":\"plan\",\"t\":").f(t, 2).append(",\"snap\":").f(f.startTime, 2).append(",\"lat\":")
                .f(latency, 3).append(",\"ships\":[")
            var first = true
            for ((id, fs) in f.result.ships) {
                val o = fs.outcome
                if (!first) sb.append(',')
                first = false
                val sch = f.commit[id]
                sb.append("{\"id\":\"").append(id).append("\",\"own\":").append(fs.defense.owner)
                f.why[id]?.let { sb.append(",\"why\":\"").append(it).append('"') }
                if (sch != null) {
                    sb.append(",\"r\":").f(sch.retreatAt.never(), 2).append(",\"vent\":").f(sch.ventAt.never(), 2)
                        .append(",\"ve\":").f(sch.ventEnd.never(), 2)
                }
                sb.append(",\"ov\":").f(o.overloadStart, 2).append(",\"hl\":").series(o.hullLost)
                    .append(",\"al\":").series(o.armorLost).append(",\"fx\":").series(o.flux)
                if (positions) f.result.motion.timelines[id]?.let { tl ->
                    sb.append(",\"px\":").series(tl.x).append(",\"py\":").series(tl.y)
                }
                // the trace: who the forecast has shooting it, raw damage over the horizon (top six shooters)
                if (positions && fs.rawBySource.isNotEmpty()) {
                    sb.append(",\"src\":{")
                    var firstSrc = true
                    for ((sid, v) in fs.rawBySource.entries.sortedByDescending { it.value }.take(6)) {
                        if (!firstSrc) sb.append(',')
                        firstSrc = false
                        sb.append('"').append(esc(sid)).append("\":").f(v, 0)
                    }
                    sb.append('}')
                }
                sb.append('}')
            }
            sb.append("]}")
            return sb.toString()
        }

        private fun Float.never() = if (this >= NEVER) -1f else this

        private fun StringBuilder.series(a: FloatArray): StringBuilder {
            append('[')
            var i = SAMPLE - 1
            var first = true
            while (i < a.size) {
                if (!first) append(',')
                first = false
                f(a[i], 0)
                i += SAMPLE
            }
            return append(']')
        }

        private fun esc(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ")

        private fun StringBuilder.f(v: Float, digits: Int): StringBuilder {
            if (v.isNaN() || v.isInfinite()) return append("null")
            if (digits == 0) return append(Math.round(v))
            var scale = 1.0
            repeat(digits) { scale *= 10.0 }
            return append(Math.round(v * scale) / scale)
        }
    }
}
