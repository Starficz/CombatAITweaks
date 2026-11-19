package org.starficz.combataitweaks.runtime

import org.starficz.combataitweaks.v3.frame.V3Ships
import com.fs.starfarer.api.Global
import com.fs.starfarer.api.combat.BeamAPI
import com.fs.starfarer.api.combat.CombatEngineAPI
import com.fs.starfarer.api.combat.CombatEntityAPI
import com.fs.starfarer.api.combat.DamageAPI
import com.fs.starfarer.api.combat.DamagingProjectileAPI
import com.fs.starfarer.api.combat.MissileAPI
import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags
import com.fs.starfarer.api.combat.listeners.ApplyDamageResultAPI
import com.fs.starfarer.api.combat.listeners.DamageListener
import com.fs.starfarer.api.combat.listeners.DamageTakenModifier
import org.lwjgl.util.vector.Vector2f
import org.starficz.combataitweaks.CombatAIv2
import org.starficz.combataitweaks.decide.VentController
import org.starficz.combataitweaks.predictor.PredictorManager
import org.starficz.combataitweaks.predictor.RequestResult
import org.starficz.combataitweaks.sim.DT
import org.starficz.combataitweaks.sim.DamageInputs
import org.starficz.combataitweaks.sim.DefenseOutcome
import org.starficz.combataitweaks.sim.Timeline
import java.text.SimpleDateFormat
import java.util.Date
import java.util.IdentityHashMap

/**
 * Records a battle for offline analysis: what really happened (ships, hits, missiles) next to what CAT predicted.
 * JSON lines, one record per line, written to `saves/common/cat_trace/<battle time>/part_NNN.data` (the game allows
 * text writes there only, 1 MB per write). Analyse with `tools/trace_report.py`.
 *
 * On in dev mode, or with the JVM option -Dcat.trace=true.
 *
 * Records (field `k`):
 * - `meta`: once.
 * - `ship`: every ship and fighter, every [SHIP_EVERY] s: position, velocity, facing, flux, hull, shield, system,
 *   vent/overload; for CAT ships also the behaviour state and the vent decision's reason line.
 * - `hit`: every hit on a ship (either side, not fighters) before defences (raw damage, shooter, delivery P, M, B,
 *   D for a DEM drone's payload beam, E, O; shield hit; `w` the firing weapon's id when known); `dmg`: what it did.
 * - `fhit`: every hit on a fighter (same fields as `hit`; a kind of its own so ship-damage sums stay ship-only): the
 *   fire diverted to fighters (the user, 2026-11-18: real ships pour fire into fighters the sim sends at ships). Beam damage per frame is DPS x frame
 *   time (since 2026-11-17; earlier traces logged DPS x a 0.1 s tick, about 10x too much, and DEM beams sourceless). Battles without CAT ships are recorded too (ships and hits only).
 * - `msl`: every missile within [MISSILE_RANGE] of a CAT ship, every [SHIP_EVERY] s.
 * - `in`: the missiles and shots the predictor was given for a batch (what the capture saw).
 * - `pred`: a CAT ship's newest hold-branch prediction, at most every [PRED_EVERY] s: its path, the committed
 *   enemies and their paths, the predicted hits binned by shooter, and the defence outcome with and without venting.
 * - `fire`: damage each ship put out, every [FIRE_EVERY] s: `proj` (projectiles and missiles at launch, their damage),
 *   `beam` (beams while firing, DPS x time x brightness). Against the `hit` records: what landed (the user,
 *   2026-11-16: the fleet forecast lands ~3x the gunfire that really lands).
 * - `predo`: the same for the batch's other vent option (`BACK_OFF`, field `opt`), when it was predicted.
 * - `plan`: the landed fleet forecast, at most every [PRED_EVERY] s (FlightRecorder.planJson): each ship's commit
 *   schedule, overload time, and hull lost, armor lost and flux every 0.25 s, from `snap` (the commit plan's view).
 */
class TraceRecorder private constructor() {

    private val tag = SimpleDateFormat("yyyyMMdd-HHmmss").format(Date())
    private val buffer = StringBuilder(CHUNK + 4096)
    private var part = 0
    private var lastFlush = 0f
    private var lastShips = -1f
    private var failed = false
    private val listened = HashSet<String>()
    /** Game time of the last [recordFire] call (beams accrue fired damage over game time). */
    private var lastFireT = -1f
    private val lastPred = HashMap<String, Float>()
    private val lastPredStart = HashMap<String, Float>()
    private var lastInputs: DamageInputs? = null
    private var lastInputsTime = -1f
    private val missileIds = IdentityHashMap<Any, Int>()
    /** Ships already killed: no `hit`/`dmg` lines after the killing blow (death explosion, wreck), see [FlightRecorder]. */
    private val dead = HashSet<String>()
    // fired damage: projectiles already counted, and each ship's sums since the last `fire` record
    private val counted = java.util.Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
    private val firedProj = HashMap<String, Float>()
    private val firedBeam = HashMap<String, Float>()
    private var lastFire = 0f
    private val line = JsonLine()
    private var lastSnapshot = -99f
    private var snapshotIndex = 0

    /** Whether a forecast batch launched now should be kept as a snapshot ([recordSnapshot]). */
    fun snapshotDue(now: Float): Boolean = now - lastSnapshot >= SNAPSHOT_EVERY

    /**
     * A batch's full input (docs/vanilla-sim-plan.md), written at once as `snap_NNN_K` (K: chunks of [CHUNK]
     * characters, joined back by the reader; the game refuses writes over 1 MiB).
     */
    fun recordSnapshot(snapshot: org.starficz.combataitweaks.sim.Snapshot) {
        if (failed) return
        lastSnapshot = snapshot.time
        val text = snapshot.encode()
        try {
            var k = 0
            var from = 0
            while (from < text.length) {
                val to = minOf(text.length, from + CHUNK)
                Global.getSettings().writeTextFileToCommon("cat_trace/$tag/snap_%03d_%d".format(snapshotIndex, k), text.substring(from, to))
                from = to
                k++
            }
            snapshotIndex++
        } catch (e: Throwable) {
            Global.getLogger(TraceRecorder::class.java).error("CAT trace: snapshot write failed", e)
        }
    }

    /**
     * One v3 planner cycle (main thread, when its orders land): snapshot time, ships, capture and sim ms, overloads;
     * `rul`: CAT ships flying a target rule other than closest (docs/v3-design.md §14).
     */
    fun recordV3Cycle(now: Float, snap: Float, ships: Int, captureMs: Float, simMs: Float, overloads: Int, sims: Int,
                      retreating: Int, unsaveable: Int, ventOk: Int, ventGreedy: Int = 0, rules: Int = 0) {
        if (failed) return
        emit(line.begin("v3p", now).num("snap", snap, 2).int("n", ships).num("cap", captureMs, 2).num("sim", simMs, 1)
            .int("ovl", overloads).int("sims", sims).int("ret", retreating).int("uns", unsaveable).int("vok", ventOk).int("vgr", ventGreedy).int("rul", rules).end())
    }

    fun advance(engine: CombatEngineAPI) {
        val now = engine.getTotalElapsedTime(false)
        if (buffer.isEmpty() && part == 0) {
            emit(line.begin("meta", now).num("dt", DT, 2).str("tag", tag).end())
        }
        val catShips = engine.ships.filter {
            (it.hasListenerOfClass(CombatAIv2::class.java) || it.customData.containsKey(V3Ships.MARK)) && it.isAlive && !it.isHulk
        }
        // hits on every ship, either side: damage dealt and taken for CAT and vanilla ships alike
        for (s in engine.ships) if (s.isAlive && !s.isHulk && listened.add(s.id)) attach(engine, s)

        recordFire(engine, now)
        if (now - lastShips >= SHIP_EVERY) {
            lastShips = now
            for (s in engine.ships) if (!s.isHulk && s.isAlive && !s.isShuttlePod) recordShip(now, s)
            recordMissiles(engine, now, catShips)
        }
        if (catShips.isEmpty()) {
            if (now - lastFlush >= FLUSH_EVERY || engine.isCombatOver) { lastFlush = now; flush() }
            return
        }
        val predictor = PredictorManager.getInstance(engine)
        recordInputs(now, predictor.latestDamageInputs)
        for (s in catShips) {
            if (now - (lastPred[s.id] ?: -99f) < PRED_EVERY) continue
            val hold = predictor.latestHoldResult(s.id) ?: continue
            if (hold.outlook.startTime == lastPredStart[s.id]) continue
            lastPred[s.id] = now
            lastPredStart[s.id] = hold.outlook.startTime
            recordPrediction(now, s, hold)
            predictor.latestResult(s.id, PredictorManager.BACK_OFF)
                ?.takeIf { it.outlook.startTime == hold.outlook.startTime }
                ?.let { recordPrediction(now, s, it, "predo") }
        }
        if (now - lastFlush >= FLUSH_EVERY || engine.isCombatOver) {
            lastFlush = now
            flush()
        }
    }

    /** Fired damage (see `fire` in the class comment): every frame, written every [FIRE_EVERY] s. */
    private fun recordFire(engine: CombatEngineAPI, now: Float) {
        // beams accrue over game time since the last call (2026-11-19: elapsedInLastFrame read ~10x short of the game
        // time the beams' 0.1 s damage ticks cover; the hits' shield flux and the ships' hull confirmed it)
        val nowT = engine.getTotalElapsedTime(false)
        val dt = if (lastFireT < 0f) 0f else (nowT - lastFireT).coerceIn(0f, 0.5f)
        lastFireT = nowT
        for (p in engine.projectiles) {
            if (!counted.add(p)) continue
            if (p is MissileAPI && p.isFlare) continue
            // count each shot once (2026-11-17, docs/vanilla-ai/gunnery.md §9): a proximity-fused shell's explosion
            // is a second projectile with the same damage, and a MIRV's parent never lands (its warheads are counted
            // as they spawn)
            if (p !is MissileAPI && p.spawnType == com.fs.starfarer.api.loading.ProjectileSpawnType.OTHER &&
                p.javaClass.simpleName.contains("Explosion")) continue
            if (p is MissileAPI && p.isMirv) continue
            val src = p.source ?: continue
            if (src.isFighter) continue
            firedProj[src.id] = (firedProj[src.id] ?: 0f) + p.damageAmount
        }
        for (b in engine.beams) {
            val src = b.source ?: b.weapon?.ship ?: continue
            // fighters aside, but DEM drones' payload beams count (the hits are recorded as "D")
            if ((src.isFighter && src.hullSpec?.hullId != "dem_drone") || b.brightness <= 0f) continue
            firedBeam[src.id] = (firedBeam[src.id] ?: 0f) + b.damage.damage * dt * b.brightness
        }
        if (now - lastFire < FIRE_EVERY) return
        lastFire = now
        for (id in firedProj.keys + firedBeam.keys) {
            emit(line.begin("fire", now).str("id", id).num("proj", firedProj[id] ?: 0f, 0).num("beam", firedBeam[id] ?: 0f, 0).end())
        }
        firedProj.clear(); firedBeam.clear()
        // projectiles gone from the battle needn't be remembered
        val live = java.util.Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        live.addAll(engine.projectiles)
        counted.retainAll(live)
    }

    // ---------------------------------------------------------------------------------------------------- actual

    private fun recordShip(now: Float, s: ShipAPI) {
        val l = line.begin("ship", now).str("id", s.id).str("hull", s.hullSpec.hullId).int("own", s.owner)
            .num("x", s.location.x).num("y", s.location.y).num("vx", s.velocity.x).num("vy", s.velocity.y)
            .num("f", s.facing)
        if (s.isFighter) {
            // its hit points, for the fire it soaks up (fhit): hull, max hull, mean armor left, shield
            l.bool("ftr", true).num("hp", s.hitpoints, 0).num("mhp", s.maxHitpoints, 0)
                .num("ar", s.armorGrid?.let { g -> meanArmor(g) } ?: 0f, 0).bool("sh", s.shield?.isOn == true)
            emit(l.end()); return
        }
        val ft = s.fluxTracker
        l.num("flux", ft.currFlux, 0).num("hard", ft.hardFlux, 0).num("maxFlux", ft.maxFlux, 0)
            .num("hp", s.hitpoints, 0).bool("vent", ft.isVenting).bool("ovl", ft.isOverloaded)
            .bool("sh", s.shield?.isOn == true).num("shf", s.shield?.facing ?: Float.NaN, 0)
            .bool("sys", s.system?.isActive == true)
        // gun use: non-missile weapons (nw), how many are firing (fw), how many are waiting out a cooldown (wcd)
        var nw = 0; var fw = 0; var wcd = 0
        for (w in s.allWeapons) {
            if (w.isDecorative || w.slot.isDecorative || w.type == com.fs.starfarer.api.combat.WeaponAPI.WeaponType.MISSILE) continue
            nw++
            if (w.isFiring) fw++ else if (w.cooldownRemaining > 0f) wcd++
        }
        l.int("nw", nw).int("fw", fw).int("wcd", wcd)
        // the system as the motion capture reads it: state, charges (max > 1 only), cooldown left
        s.system?.let { sys ->
            l.str("sst", sys.state.name)
            if (sys.maxAmmo in 2 until Int.MAX_VALUE) l.int("sam", sys.ammo)
            if (sys.cooldownRemaining > 0f) l.num("scd", sys.cooldownRemaining, 2)
        }
        s.shipAI?.aiFlags?.let { flags ->
            VanillaTarget.of(s)?.let { l.str("mt", it.id) }
            // the target of the maneuver vanilla's sequence switched to in the last second, if any
            (flags.getCustom(AIFlags.MANEUVER_TARGET) as? ShipAPI)?.let { l.str("mft", it.id) }
            val override = runCatching { s.shipAI?.config?.personalityOverride }.getOrNull()
            l.str("pers", override ?: s.captain?.personalityAPI?.id)
            (flags.getCustom(AIFlags.MANEUVER_RANGE_FROM_TARGET) as? Float)?.let { l.num("mr", it, 0) }
            // vanilla's AI flags set now, one letter each (FLAG_CODES): back-off starts and ends at the record rate
            // (snapshots only had them every 5 s; n54b's back-off analysis needed them)
            val sb = StringBuilder()
            for ((f, c) in FLAG_CODES) if (flags.hasFlag(f)) sb.append(c)
            if (sb.isNotEmpty()) l.str("fl", sb.toString())
        }
        // v3: the control audit (frames the shield was wanted on / found otherwise)
        V3Ships.of(s)?.let { l.str("v3", it.audit.trace() + " " + it.traceMove + if (it.traceVent.isEmpty()) "" else " " + it.traceVent) }
        // test-only fields from outside the mod (the smoke check mod's vanilla-AI probes): never set in play
        extraShipFields?.let { f -> runCatching { f.apply(s) }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { l.raw("va", it) } }
        if (s.hasListenerOfClass(CombatAIv2::class.java)) {
            l.str("st", s.customData[CombatAIv2.BEHAVIOR_STATE]?.toString())
            l.str("vt", s.customData[VentController.TRACE]?.toString())
            l.str("mv", s.customData[org.starficz.combataitweaks.decide.MoveController.TRACE]?.toString())
            (s.customData[org.starficz.combataitweaks.decide.MoveController.SPACING_TRACE] as? String)?.let { l.str("sp", it) }
            (s.customData[org.starficz.combataitweaks.decide.ShieldController.HIGH_FLUX_TRACE] as? String)?.let { l.str("hf", it) }
            (s.customData[org.starficz.combataitweaks.decide.MoveController.TARGET] as? ShipAPI)?.let { l.str("ct", it.id) }
            if (s.customData[org.starficz.combataitweaks.decide.ShieldController.DROPPING] == true) l.bool("shd", true)
            // why the shield stays up while there is hard flux to drain (plan §13.9)
            if (s.shield?.isOn == true && ft.hardFlux > 0.1f * ft.maxFlux) {
                l.str("shr", s.customData[org.starficz.combataitweaks.decide.ShieldController.TRACE]?.toString())
            }
        }
        emit(l.end())
    }

    private fun missileId(m: Any): Int = missileIds.getOrPut(m) { missileIds.size + 1 }

    private fun recordMissiles(engine: CombatEngineAPI, now: Float, catShips: List<ShipAPI>) {
        if (catShips.isEmpty()) return
        for (m in engine.missiles) {
            if (m.isFading || m.isExpired) continue
            val near = catShips.any { Vector2f.sub(it.location, m.location, null).lengthSquared() < MISSILE_RANGE * MISSILE_RANGE }
            if (!near) continue
            val target = ((m.unwrappedMissileAI ?: m.missileAI) as? com.fs.starfarer.api.combat.GuidedMissileAI)?.target as? ShipAPI
            emit(line.begin("msl", now).int("id", missileId(m)).str("spec", m.projectileSpecId).int("own", m.owner)
                .num("x", m.location.x).num("y", m.location.y).num("vx", m.velocity.x).num("vy", m.velocity.y)
                .num("f", m.facing).str("tgt", target?.id).num("ft", m.flightTime, 2).num("mft", m.maxFlightTime, 2)
                .num("turn", m.maxTurnRate, 0).str("src", m.source?.id).num("hp", m.hitpoints, 0).end())
        }
    }

    /** The mean armor left per cell of [g]. */
    private fun meanArmor(g: com.fs.starfarer.api.combat.ArmorGridAPI): Float {
        val a = g.grid
        var sum = 0f; var n = 0
        for (col in a) for (v in col) { sum += v; n++ }
        return if (n == 0) 0f else sum / n
    }

    private fun attach(engine: CombatEngineAPI, ship: ShipAPI) {
        val fighter = ship.isFighter
        ship.addListener(object : DamageTakenModifier {
            override fun modifyDamageTaken(param: Any?, target: CombatEntityAPI?, damage: DamageAPI, point: Vector2f?, shieldHit: Boolean): String? {
                if (target !== ship) return null
                // before application: the killing blow comes in on a live ship, its explosion on a dead one
                if (ship.isHulk || ship.hitpoints <= 0f || ship.id in dead) return null
                // per-second damage (beams) arrives in ticks: one call delivers its DPS x the tick, dpsDuration (the
                // game's beam ticks are 0.1 s apart: trace gaps). 2026-11-17 to -19 used the frame time and logged beam
                // hits ~10-12x too small (n57: shield flux / raw 9-25 for beams vs 0.2-1.7 for projectiles; the damage
                // records match the ships' hull loss exactly), checked against beam fire records with the same error
                val dpsTime = if (damage.dpsDuration > 0f) damage.dpsDuration else engine.elapsedInLastFrame
                val raw = if (damage.isDps) damage.damage * dpsTime else damage.damage
                if (raw <= 0f) return null
                val (src, del) = when (param) {
                    is MissileAPI -> param.source?.id to "M"
                    is DamagingProjectileAPI -> param.source?.id to "P"
                    // a DEM's payload beam comes from its drone, which the beam often doesn't name as its source:
                    // tagged "D", credited to the drone
                    is BeamAPI -> {
                        val ship = param.source ?: param.weapon?.ship
                        if (ship?.hullSpec?.hullId == "dem_drone") ship.id to "D" else ship?.id to "B"
                    }
                    // EMP arcs (systems like the EMP emitter): the API doesn't expose their source ship
                    is com.fs.starfarer.api.combat.EmpArcEntityAPI -> null to "E"
                    else -> null to "O"
                }
                val weapon = when (param) {
                    is DamagingProjectileAPI -> param.weapon
                    is BeamAPI -> param.weapon
                    else -> null
                }
                val l = line.begin(if (fighter) "fhit" else "hit", engine.getTotalElapsedTime(false)).str("tgt", ship.id)
                    .str("src", src).str("del", del).num("raw", raw).str("type", damage.type.name).bool("shield", shieldHit)
                if (!fighter) l.num("x", point?.x ?: Float.NaN).num("y", point?.y ?: Float.NaN)
                    .int("mid", if (param is MissileAPI) missileId(param) else 0)
                weapon?.let { l.str("w", it.id) }
                emit(l.end())
                return null
            }
        })
        if (fighter) return   // a fighter's hits are enough (fhit); its hit points ride on its ship records
        ship.addListener(DamageListener { _, target, r: ApplyDamageResultAPI ->
            if (target !== ship) return@DamageListener
            // the killing blow (inferred: it comes in on a ship already a hulk): record it (the first call at zero hull), then nothing
            // more (2026-11-19: `isHulk` skipped it, so 9 of seed 1's 22 n63 enemy deaths showed no hull damage after
            // their last record and the trade audits counted them alive)
            if (ship.id in dead) return@DamageListener
            if (ship.isHulk || ship.hitpoints <= 0f) dead += ship.id
            // the game reports many empty applications; only the ones that did something are worth a line
            if (r.damageToShields <= 0f && r.totalDamageToArmor <= 0f && r.damageToHull <= 0f && r.empDamage <= 0f) {
                return@DamageListener
            }
            emit(line.begin("dmg", engine.getTotalElapsedTime(false)).str("tgt", ship.id).num("sh", r.damageToShields)
                .num("ar", r.totalDamageToArmor).num("hl", r.damageToHull).num("emp", r.empDamage).end())
        })
    }

    // ----------------------------------------------------------------------------------------------- predicted

    private fun recordInputs(now: Float, inputs: DamageInputs?) {
        if (inputs == null || inputs === lastInputs || now - lastInputsTime < PRED_EVERY) return
        lastInputs = inputs
        lastInputsTime = now
        val l = line.begin("in", now).int("shooters", inputs.shooters.size).int("shots", inputs.shots.size)
        l.raw("missiles") { sb ->
            sb.append('[')
            for ((k, m) in inputs.missiles.withIndex()) {
                if (k > 0) sb.append(',')
                sb.append('[').num(m.x).append(',').num(m.y).append(',').num(m.vx).append(',').num(m.vy).append(',')
                    .num(m.facing).append(',').append(m.owner).append(',')
                if (m.targetId == null) sb.append("null") else sb.append('"').append(m.targetId).append('"')
                sb.append(',').num(m.info.maxTurnRate).append(',').num(m.flightTime).append(',')
                    .num(m.info.maxFlightTime).append(',').num(m.damage).append(']')
            }
            sb.append(']')
        }
        emit(l.end())
    }

    private fun recordPrediction(now: Float, ship: ShipAPI, hold: RequestResult, kind: String = "pred") {
        val result = hold.outlook.result
        val l = line.begin(kind, now).str("id", ship.id).num("start", hold.outlook.startTime, 2)
        if (kind != "pred") l.str("opt", hold.name)
        l.path("path", hold.shipTimeline)
        l.raw("committed") { sb ->
            sb.append('{')
            var first = true
            for ((id, range) in hold.committed) {
                if (!first) sb.append(',')
                first = false
                sb.append('"').append(id).append("\":{\"hold\":").num(range).append(",\"path\":")
                hold.pursuitTimelines[id]?.let { pathInto(sb, it) } ?: sb.append("null")
                hold.reactions[id]?.let { r ->
                    sb.append(",\"react\":{\"cause\":\"").append(r.cause.name).append("\",\"from\":").num(r.from)
                        .append(",\"t\":").num(if (r.threshold.isNaN()) -1f else r.threshold, 2)
                        .append('}')
                }
                sb.append('}')
            }
            sb.append('}')
        }
        if (result != null) {
            // point defense (plan §14): missiles at the ship shot down, and missiles that hit
            l.int("pdk", result.intercepted).int("pdn", result.arrived)
            // predicted hits, binned per 0.5 s per shooter and delivery
            val bins = HashMap<String, FloatArray>()
            val nBins = (result.normal.steps * DT / BIN).toInt() + 1
            for (h in result.hits) {
                val b = (h.time / BIN).toInt()
                if (b < 0 || b >= nBins) continue
                bins.getOrPut(h.sourceId + "|" + h.delivery.name.first()) { FloatArray(nBins) }[b] += h.damage
            }
            l.raw("hits") { sb ->
                sb.append('{')
                var first = true
                for ((k, v) in bins) {
                    if (!first) sb.append(',')
                    first = false
                    sb.append('"').append(k).append("\":")
                    floats(sb, v)
                }
                sb.append('}')
            }
            l.outcome("normal", result.normal)
            result.ventNow?.let { l.outcome("vent", it) }
        }
        emit(l.end())
    }

    private fun JsonLine.path(key: String, t: Timeline): JsonLine = raw(key) { sb -> pathInto(sb, t) }

    private fun pathInto(sb: StringBuilder, t: Timeline) {
        sb.append('[')
        var first = true
        var i = SAMPLE - 1
        while (i < t.steps) {
            if (!first) sb.append(',')
            first = false
            sb.append('[').num(t.x[i]).append(',').num(t.y[i]).append(',').num(t.facing[i]).append(']')
            i += SAMPLE
        }
        sb.append(']')
    }

    private fun JsonLine.outcome(key: String, o: DefenseOutcome): JsonLine = raw(key) { sb ->
        sb.append("{\"flux\":"); sampled(sb, o.flux, o.steps)
        sb.append(",\"hard\":"); sampled(sb, o.hardFlux, o.steps)
        sb.append(",\"hull\":"); sampled(sb, o.hullLost, o.steps)
        sb.append(",\"armor\":"); sampled(sb, o.armorLost, o.steps)
        // a lean outcome (the trace was switched on mid-batch) has no detail arrays
        if (o.moduleHullLost.isNotEmpty()) {
            sb.append(",\"modules\":"); sampled(sb, o.moduleHullLost, o.steps)
            sb.append(",\"shieldFlux\":"); sampled(sb, o.shieldFlux, o.steps)
        }
        sb.append(",\"overload\":").num(o.overloadStart).append(",\"overloadDur\":").num(o.overloadDuration)
        sb.append('}')
    }

    private fun sampled(sb: StringBuilder, v: FloatArray, steps: Int) {
        sb.append('[')
        var i = SAMPLE - 1
        var first = true
        while (i < steps) {
            if (!first) sb.append(',')
            first = false
            sb.num(v[i])
            i += SAMPLE
        }
        sb.append(']')
    }

    private fun floats(sb: StringBuilder, v: FloatArray) {
        sb.append('[')
        for (i in v.indices) { if (i > 0) sb.append(','); sb.num(v[i]) }
        sb.append(']')
    }

    // ------------------------------------------------------------------------------------------------- writing

    private var lastFleet = -99f

    /** A landed fleet forecast ([FleetOutlook]; the commit plan's), at most every [PRED_EVERY] s. */
    fun recordFleet(now: Float, f: org.starficz.combataitweaks.predictor.FleetOutlook, latency: Float) {
        if (now - lastFleet < PRED_EVERY) return
        lastFleet = now
        emit(FlightRecorder.planJson(f, now, latency, positions = true))
    }

    /** A record built elsewhere, as one JSON line (v3's planner predictions, `v3s`). Main thread only. */
    fun recordLine(record: String) = emit(record)

    private fun emit(record: String) {
        if (failed) return
        buffer.append(record).append('\n')
        if (buffer.length >= CHUNK) flush()
    }

    /**
     * Writes the buffer as its own part and starts the next: every character is written once. Before 2026-11-19 the
     * timed flush ([FLUSH_EVERY]) rewrote the same unfinished part until it filled, so the game's write limit (524,288,000
     * characters per game process, counted on every write) was charged about twice the trace's size, and a game
     * server's second traced round hit it (n64 seed 5: trace cut at 226 s, result file never written, the queue hung;
     * agents/frame64). Parts are now smaller (one per timed flush at least), each still whole JSON lines.
     */
    private fun flush() {
        if (failed || buffer.isEmpty()) return
        try {
            Global.getSettings().writeTextFileToCommon("cat_trace/$tag/part_%03d".format(part), buffer.toString())
            buffer.setLength(0)
            part++
        } catch (e: Throwable) {
            failed = true
            Global.getLogger(TraceRecorder::class.java).error("CAT trace: write failed, recording stopped", e)
        }
    }

    companion object {
        private const val KEY = "CAT_TRACE_RECORDER"
        const val SHIP_EVERY = 0.25f
        const val FIRE_EVERY = 1f
        const val PRED_EVERY = 0.5f
        const val FLUSH_EVERY = 5f
        /** A forecast batch's full input is kept as a snapshot at most this often (game seconds). */
        const val SNAPSHOT_EVERY = 5f
        const val MISSILE_RANGE = 3000f
        /** Prediction samples every SAMPLE steps (0.5 s); hit bins are BIN seconds wide. */
        const val SAMPLE = 10
        const val BIN = 0.5f
        /** Characters per part file; the game refuses writes over 1 MiB. */
        private const val CHUNK = 900_000

        fun enabled(): Boolean = System.getProperty("cat.trace") == "true" || Global.getSettings().isDevMode

        /**
         * Extra per-ship trace fields from code outside CAT: a JSON value (object) written as "va" on each ship record,
         * or null / empty for none. Set only by the smoke check mod (its vanilla-AI probes, which read obfuscated
         * internals and so stay out of the release mod); null in play, when this costs one null check per record.
         */
        /**
         * The AI flags a ship record lists in "fl": B BACK_OFF, b BACKING_OFF, N DO_NOT_BACK_OFF, n
         * DO_NOT_BACK_OFF_EVEN_WHILE_VENTING, P PURSUING, p DO_NOT_PURSUE, V DO_NOT_VENT, S SAFE_VENT, R RUN_QUICKLY,
         * C STANDING_OFF_VS_SHIP_ON_MAP_BORDER, D IN_CRITICAL_DPS_DANGER, I HAS_INCOMING_DAMAGE, K KEEP_SHIELDS_ON,
         * U DO_NOT_USE_SHIELDS, F DO_NOT_USE_FLUX, H NEEDS_HELP, A PHASE_ATTACK_RUN.
         */
        private val FLAG_CODES = listOf(
            AIFlags.BACK_OFF to 'B', AIFlags.BACKING_OFF to 'b', AIFlags.DO_NOT_BACK_OFF to 'N',
            AIFlags.DO_NOT_BACK_OFF_EVEN_WHILE_VENTING to 'n', AIFlags.PURSUING to 'P', AIFlags.DO_NOT_PURSUE to 'p',
            AIFlags.DO_NOT_VENT to 'V', AIFlags.SAFE_VENT to 'S', AIFlags.RUN_QUICKLY to 'R',
            AIFlags.STANDING_OFF_VS_SHIP_ON_MAP_BORDER to 'C', AIFlags.IN_CRITICAL_DPS_DANGER to 'D',
            AIFlags.HAS_INCOMING_DAMAGE to 'I', AIFlags.KEEP_SHIELDS_ON to 'K', AIFlags.DO_NOT_USE_SHIELDS to 'U',
            AIFlags.DO_NOT_USE_FLUX to 'F', AIFlags.NEEDS_HELP to 'H', AIFlags.PHASE_ATTACK_RUN to 'A',
        )

        @JvmStatic @Volatile var extraShipFields: java.util.function.Function<ShipAPI, String?>? = null

        /** Writes what's buffered now (for scripts that end the game without the next periodic flush). */
        fun flushNow(engine: CombatEngineAPI) {
            (engine.customData[KEY] as? TraceRecorder)?.flush()
        }

        /** The recorder for this battle, created on first use when tracing is on; null when off. */
        fun get(engine: CombatEngineAPI): TraceRecorder? {
            (engine.customData[KEY] as? TraceRecorder)?.let { return it }
            if (!enabled()) return null
            return TraceRecorder().also { engine.customData[KEY] = it }
        }
    }
}

/** Appends a float rounded to [digits] decimals; NaN and infinities as null. */
private fun StringBuilder.num(v: Float, digits: Int = 1): StringBuilder {
    if (v.isNaN() || v.isInfinite()) return append("null")
    return when (digits) {
        0 -> append(Math.round(v))
        else -> {
            var scale = 1.0
            repeat(digits) { scale *= 10.0 }
            append(Math.round(v * scale) / scale)
        }
    }
}

/** A minimal JSON object writer for one trace line. Not thread-safe: main thread only. */
private class JsonLine {
    private val sb = StringBuilder(512)
    private var first = true

    fun begin(kind: String, t: Float): JsonLine {
        sb.setLength(0)
        sb.append('{')
        first = true
        return str("k", kind).num("t", t, 2)
    }

    private fun key(k: String) {
        if (!first) sb.append(',')
        first = false
        sb.append('"').append(k).append("\":")
    }

    fun num(k: String, v: Float, digits: Int = 1): JsonLine { key(k); sb.num(v, digits); return this }
    fun int(k: String, v: Int): JsonLine { key(k); sb.append(v); return this }
    fun bool(k: String, v: Boolean): JsonLine { key(k); sb.append(v); return this }
    /** A value already in JSON (an object or array), written as is. */
    fun raw(k: String, json: String): JsonLine { key(k); sb.append(json); return this }

    fun str(k: String, v: String?): JsonLine {
        key(k)
        if (v == null) { sb.append("null"); return this }
        sb.append('"')
        for (c in v) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                else -> if (c < ' ') sb.append(' ') else sb.append(c)
            }
        }
        sb.append('"')
        return this
    }

    fun raw(k: String, write: (StringBuilder) -> Unit): JsonLine { key(k); write(sb); return this }

    fun end(): String { sb.append('}'); return sb.toString() }
}
