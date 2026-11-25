package org.starficz.combataitweaks.ml

import java.lang.reflect.Field
import java.lang.reflect.Modifier
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.VanillaSim.Agent
import org.starficz.combataitweaks.sim.damage.DefenseResolver
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.systems.MobilityRun
import org.starficz.combataitweaks.sim.vanilla.*

// Pure: no game API. The learned micro-controller's state features (docs/v4-design.md §8.1), read from the sim's own
// state (VanillaSim and its Agent), which the game builds from the same snapshot CAT already captures for the planner:
// one extractor for the sim and the game by construction.
//
// Wide on purpose (the user, 2026-11-25: "let LightGBM choose"): the own ship's live records are flattened nearly
// wholesale by reflection (fixed column order: the declared fields sorted by name), the neighbours get a fixed
// ship-relative subset, the variable lists (shots, missiles) are summarised by direction sector and time bucket.
// Only live state is read: a snapshot record the sim copies into live state at t = 0 (flags, maneuver clock, strafe,
// the statistics) is read from the live copy, so a decision at t = 0 and one mid-rollout see the same columns.

/**
 * One class flattened by reflection: its primitive, boolean and enum fields (sorted by name), minus [exclude]. Time
 * stamps (names next*, *Until, *At, *Next, lastDamage) are written as seconds from now, clamped to ±100.
 */
class FlatGroup(val prefix: String, cls: Class<*>, exclude: Set<String> = emptySet()) {
    private val fields: Array<Field>
    private val kind: IntArray
    private val stamp: BooleanArray
    val names: List<String>

    init {
        val fs = ArrayList<Field>()
        var c: Class<*>? = cls
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                if (Modifier.isStatic(f.modifiers) || f.isSynthetic || f.name.contains('$') || f.name in exclude) continue
                val t = f.type
                if (t == java.lang.Float.TYPE || t == Integer.TYPE || t == java.lang.Boolean.TYPE || t == java.lang.Double.TYPE ||
                    t == java.lang.Long.TYPE || t.isEnum) fs += f
            }
            c = c.superclass
        }
        fs.sortBy { it.name }
        for (f in fs) f.isAccessible = true
        fields = fs.toTypedArray()
        kind = IntArray(fields.size) { k ->
            val t = fields[k].type
            when { t == java.lang.Float.TYPE -> 0; t == Integer.TYPE -> 1; t == java.lang.Boolean.TYPE -> 2
                t == java.lang.Double.TYPE -> 3; t == java.lang.Long.TYPE -> 4; else -> 5 }
        }
        stamp = BooleanArray(fields.size) { k ->
            val n = fields[k].name
            n.startsWith("next") || n.endsWith("Until") || n.endsWith("At") || n.endsWith("Next") || n == "lastDamage"
        }
        names = fields.map { "$prefix.${it.name}" }
    }

    val size get() = fields.size

    /** Writes [obj]'s fields at [off] ([obj] null: NaN, missing); [time]: now, for the stamps. */
    fun write(obj: Any?, time: Float, out: FloatArray, off: Int) {
        if (obj == null) { for (k in fields.indices) out[off + k] = Float.NaN; return }
        for (k in fields.indices) {
            val f = fields[k]
            var v = when (kind[k]) {
                0 -> f.getFloat(obj)
                1 -> f.getInt(obj).toFloat()
                2 -> if (f.getBoolean(obj)) 1f else 0f
                3 -> f.getDouble(obj).toFloat()
                4 -> f.getLong(obj).toFloat()
                else -> (f.get(obj) as? Enum<*>)?.ordinal?.toFloat() ?: -1f
            }
            if (stamp[k] && !v.isNaN()) v = (v - time).coerceIn(-100f, 100f)
            if (v.isInfinite() || abs(v) > 1e7f) v = if (v > 0f) 1e7f else -1e7f
            out[off + k] = v
        }
    }
}

/** The controller's own memory, supplied by it (the last action per channel and how long each has held). */
class ControlMemory {
    var move = -1; var shield = -1; var vent = -1; var system = -1
    var moveSince = 0f; var shieldSince = 0f; var ventSince = 0f; var systemSince = 0f
    var decisions = 0
}

/**
 * The feature vector: [NAMES] in order, [GROUPS] the column ranges by group (for importances and the ablation).
 * Not thread-safe per instance: one extractor per thread.
 */
class MlFeatures {
    companion object {
        /** Enemies and allies listed by distance. */
        const val ENEMIES = 3
        const val ALLIES = 2
        private val agentEx = setOf("index", "idPow31", "phase", "sysRoll", "attackUncloakGap", "owner", "slotX", "slotY",
            "moveX", "moveY", "escapeCentre", "avoidHeading", "escGapC", "mslBase", "mslShift", "omniNow", "target", "ftgt",
            "aiTarget", "orderTarget", "orderEscort", "escortee", "escThreat", "fleeFrom", "takenSum", "dealtAllSum",
            "rawSum", "rawAllSum", "takenAtSample", "dealtAtSample", "lastHull", "lastRawAll", "capturedArmorSum",
            "armorSumVer", "capturedArmorSet", "statsSeeded", "cat", "aiOn", "boostOnAtCapture", "polluted", "steps")
        private val shipEx = setOf("owner", "x", "y", "vx", "vy", "facing", "angularVelocity", "moduleOffsetDist",
            "moduleOffsetAngle", "moduleFacingOffset", "hardFluxLevel", "hullLevel", "fogHidden", "zeroFluxLevel")
        private val defEx = setOf("owner", "flux", "hardFlux", "isVenting", "overloadLeft", "hull", "shieldOn",
            "shieldActiveArc", "recentDamage", "dcSince", "regenLeft")

        val agentG = FlatGroup("own.agent", Agent::class.java, agentEx)
        val shipG = FlatGroup("own.ship", SimShip::class.java, shipEx)
        val defG = FlatGroup("own.def", SimDefense::class.java, defEx)
        private val stateField: Field = DefenseResolver.Stepper::class.java.getDeclaredField("state").also { it.isAccessible = true }
        val stateG = FlatGroup("own.state", stateField.type)
        val mobG = FlatGroup("own.mob", MobilityRun::class.java, setOf("phase"))
        val sysG = FlatGroup("own.sysinfo", SystemInfo::class.java)
        val vsG = FlatGroup("own.vs", VsState::class.java, setOf("primary", "primaryCode", "dbgProj"))

        private val hists = listOf("backingHist", "nearestHist", "hardHist", "takenHist", "dealtHist")
        private val histFields = hists.map { n -> Agent::class.java.getDeclaredField(n).also { it.isAccessible = true } }

        val OWN = listOf("speed", "vFwd", "vSide", "angVel", "flux", "hard", "hull", "armor", "armorF", "armorL", "armorB",
            "armorR", "shieldUp", "shieldNone", "shieldRelCos", "shieldRelSin", "overload", "ventLeft", "venting", "phased",
            "sysReady", "sysOn", "sysCharges", "sysMobility", "dps500", "dps800", "dps1200", "dpsFar", "dpsMissile",
            "ammoFrac", "reach", "radius", "ord", "maxSpeed", "turnRate", "dissipation", "maxFlux", "worth", "time",
            "mapEdge")
        val OTHER = listOf("exists", "dist", "edge", "cos", "sin", "closing", "lateral", "aspectCos", "aspectSin", "flux",
            "hard", "hull", "armor", "ord", "shieldUp", "shieldNone", "overload", "venting", "phased", "reach",
            "inTheirReach", "inMyReach", "targetsMe", "isMyTarget", "speedRatio", "worth", "dps")
        val INC = (listOf("F", "L", "B", "R").flatMap { s -> listOf("dmg1$s", "dmg3$s") } +
            listOf("dmgAll1", "dmgAll3", "missiles2", "missiles5", "missileDmg5", "missileEta", "threats3", "heavy",
                "enemies1000", "enemies2000", "allies1000", "allies2000", "enemyDpsReach", "beamRecent", "lastDamage"))
        /**
         * The mimic's own command this step ([ShipOverride.mimicFx] ...), read before the override: its thrust direction
         * and wanted facing relative to the bearing to the target (the move actions' frame), brake, read now or not.
         */
        val MIMIC = listOf("valid", "moveCos", "moveSin", "thrust", "decel", "faceCos", "faceSin", "faceVsNow")
        val MEM = listOf("move", "shield", "vent", "system", "moveSince", "shieldSince", "ventSince", "systemSince", "decisions")
        val HIST = hists.flatMap { listOf("$it.mean1", "$it.mean5", "$it.slope5") }

        /** Group name -> column names, in order. */
        val GROUP_NAMES: List<Pair<String, List<String>>> = listOf(
            "own.geo" to OWN.map { "own.$it" },
            "own.agent" to agentG.names, "own.ship" to shipG.names, "own.def" to defG.names, "own.state" to stateG.names,
            "own.mob" to mobG.names, "own.sysinfo" to sysG.names, "own.vs" to vsG.names,
            "own.hist" to HIST.map { "own.$it" },
            "tgt" to OTHER.map { "tgt.$it" }) +
            (0 until ENEMIES).map { k -> "enemy" to OTHER.map { "e$k.$it" } } +
            (0 until ALLIES).map { k -> "ally" to OTHER.map { "a$k.$it" } } +
            listOf("inc" to INC.map { "inc.$it" }, "mem" to MEM.map { "mem.$it" }, "mimic" to MIMIC.map { "mim.$it" })
        val NAMES: List<String> = GROUP_NAMES.flatMap { it.second }
        /** Each column's group name. */
        val GROUP_OF: List<String> = GROUP_NAMES.flatMap { (g, ns) -> ns.map { g } }
        val SIZE = NAMES.size
    }

    private val out = FloatArray(SIZE)
    private val buf = FloatArray(5 * 64)
    private val near = IntArray(ENEMIES + ALLIES)

    /** Fills and returns the vector for [a] at [time] (the array is reused). */
    internal fun extract(sim: VanillaSim, a: Agent, time: Float, mem: ControlMemory): FloatArray {
        val o = out
        var p = 0
        p = own(sim, a, time, o, p)
        agentG.write(a, time, o, p); p += agentG.size
        shipG.write(a.ship, time, o, p); p += shipG.size
        defG.write(a.def, time, o, p); p += defG.size
        stateG.write(a.stepper?.let { stateField.get(it) }, time, o, p); p += stateG.size
        mobG.write(a.mob, time, o, p); p += mobG.size
        sysG.write(a.ship.system, time, o, p); p += sysG.size
        vsG.write(a.vs, time, o, p); p += vsG.size
        for (f in histFields) {
            val h = f.get(a) as StatHistory
            o[p++] = h.mean(1f); o[p++] = h.mean(5f); o[p++] = h.slope(5f)
        }
        val t = sim.overrideTarget(a)
        p = other(sim, a, t, o, p)
        // nearest enemies, then allies
        nearest(sim, a, true, ENEMIES, 0)
        for (k in 0 until ENEMIES) p = other(sim, a, near[k].takeIf { it >= 0 }?.let { sim.agents[it] }, o, p)
        nearest(sim, a, false, ALLIES, ENEMIES)
        for (k in 0 until ALLIES) p = other(sim, a, near[ENEMIES + k].takeIf { it >= 0 }?.let { sim.agents[it] }, o, p)
        p = incoming(sim, a, time, o, p)
        o[p++] = mem.move.toFloat(); o[p++] = mem.shield.toFloat(); o[p++] = mem.vent.toFloat(); o[p++] = mem.system.toFloat()
        o[p++] = min(mem.moveSince, 30f); o[p++] = min(mem.shieldSince, 30f); o[p++] = min(mem.ventSince, 30f)
        o[p++] = min(mem.systemSince, 30f); o[p++] = mem.decisions.toFloat()
        p = mimic(sim, a, time, o, p)
        check(p == SIZE) { "features: wrote $p of $SIZE" }
        return o
    }

    private fun mimic(sim: VanillaSim, a: Agent, time: Float, o: FloatArray, p0: Int): Int {
        var p = p0
        val ov = sim.shipOverride?.takeIf { it.shipId == a.id }
        if (ov == null || ov.mimicAt.isNaN() || abs(ov.mimicAt - time) > 1e-3f) {
            o[p++] = 0f; for (k in 1 until MIMIC.size) o[p++] = Float.NaN; return p
        }
        val brg = sim.overrideBearing(a)
        o[p++] = 1f
        val thrust = ov.mimicFx != 0f || ov.mimicSx != 0f
        if (thrust) {
            val r = Math.toRadians((a.body.facing + angleOf(ov.mimicFx, ov.mimicSx) - brg).toDouble())
            o[p++] = cos(r).toFloat(); o[p++] = sin(r).toFloat()
        } else { o[p++] = 0f; o[p++] = 0f }
        o[p++] = if (thrust) 1f else 0f
        o[p++] = if (ov.mimicDecel) 1f else 0f
        if (ov.mimicFacing.isNaN()) { o[p++] = Float.NaN; o[p++] = Float.NaN; o[p++] = Float.NaN } else {
            val r = Math.toRadians((ov.mimicFacing - brg).toDouble())
            o[p++] = cos(r).toFloat(); o[p++] = sin(r).toFloat()
            o[p++] = cos(Math.toRadians((ov.mimicFacing - a.body.facing).toDouble())).toFloat()
        }
        return p
    }

    private fun own(sim: VanillaSim, a: Agent, time: Float, o: FloatArray, p0: Int): Int {
        var p = p0
        val b = a.body
        val ms = max(1f, a.baseLim.maxSpeed)
        val fr = Math.toRadians(b.facing.toDouble())
        val fx = cos(fr).toFloat(); val fy = sin(fr).toFloat()
        o[p++] = b.speed / ms
        o[p++] = (b.vx * fx + b.vy * fy) / ms
        o[p++] = (-b.vx * fy + b.vy * fx) / ms
        o[p++] = b.angularVelocity / max(1f, a.baseLim.maxTurnRate)
        val st = a.stepper
        val def = a.def
        o[p++] = a.flux(); o[p++] = a.hard()
        o[p++] = if (st != null && def != null) st.hull / max(1f, def.maxHull) else Float.NaN
        val rating = def?.armor?.rating ?: 0f
        if (rating > 0f && st != null) {
            o[p++] = sim.armorToward(a, b.facing, 360f) / rating
            for (q in 0 until 4) o[p++] = sim.armorToward(a, b.facing + 90f * q, 90f) / rating
        } else { for (q in 0 until 5) o[p++] = Float.NaN }
        o[p++] = if (st?.shieldUp == true) 1f else 0f
        o[p++] = if (def == null || def.shield == ShieldKind.NONE) 1f else 0f
        val sf = if (def?.shield == ShieldKind.OMNI && !a.omniNow.isNaN()) a.omniNow else b.facing + (def?.shieldOffset ?: 0f)
        val rel = Math.toRadians((sf - b.facing).toDouble())
        o[p++] = cos(rel).toFloat(); o[p++] = sin(rel).toFloat()
        o[p++] = a.overloadLeft(); o[p++] = a.ventLeft(); o[p++] = if (a.venting()) 1f else 0f
        o[p++] = if (a.phased) 1f else 0f
        val mob = a.mob
        o[p++] = if (mob != null) (if (mob.ready()) 1f else 0f) else if (a.ship.system != null && time >= a.sysReadyAt) 1f else 0f
        o[p++] = if (mob?.on == true || time < a.sysActiveUntil) 1f else 0f
        o[p++] = mob?.charges?.let { if (it == Int.MAX_VALUE) 99f else it.toFloat() } ?: Float.NaN
        o[p++] = if (mob != null) 1f else 0f
        // ready (not disabled) non-PD weapon dps by range band, missiles apart; ammo left as a share
        var d5 = 0f; var d8 = 0f; var d12 = 0f; var dF = 0f; var dM = 0f; var am = 0f; var amMax = 0f
        val g = sim.gunFor(a)
        val sh = a.shooter
        if (sh != null) for ((k, w) in sh.weapons.withIndex()) {
            if (w.pd) continue
            if (g?.dis?.let { k < it.size && it[k] } == true) continue
            val left = g?.volley?.ammoLeft(k) ?: w.ammo
            if (w.maxAmmo in 1 until Int.MAX_VALUE) { am += max(0, left); amMax += w.maxAmmo; if (left == 0) continue }
            val dps = w.sustainedDps
            if (w.mode == FireMode.GUIDED_MISSILE) dM += dps
            else if (w.range < 500f) d5 += dps else if (w.range < 800f) d8 += dps else if (w.range < 1200f) d12 += dps else dF += dps
        }
        o[p++] = d5 / 1000f; o[p++] = d8 / 1000f; o[p++] = d12 / 1000f; o[p++] = dF / 1000f; o[p++] = dM / 1000f
        o[p++] = if (amMax > 0f) am / amMax else Float.NaN
        o[p++] = a.ship.weaponReach / 1000f; o[p++] = a.ship.collisionRadius / 100f; o[p++] = a.ord().toFloat()
        o[p++] = ms / 100f; o[p++] = a.baseLim.maxTurnRate / 10f
        o[p++] = (def?.dissipation ?: 0f) / 1000f; o[p++] = (def?.maxFlux ?: 0f) / 10000f; o[p++] = (def?.worth ?: 0f) / 1000f
        o[p++] = time
        o[p++] = if (sim.snap.mapHalfW > 0f) min(sim.snap.mapHalfW - abs(b.x), sim.snap.mapHalfH - abs(b.y)) / 1000f else Float.NaN
        return p
    }

    /** One other ship, in [a]'s frame; null: absent (exists 0, the rest NaN). */
    private fun other(sim: VanillaSim, a: Agent, e: Agent?, o: FloatArray, p0: Int): Int {
        var p = p0
        if (e == null) { o[p++] = 0f; for (k in 1 until OTHER.size) o[p++] = Float.NaN; return p }
        val b = a.body; val eb = e.body
        val dx = eb.x - b.x; val dy = eb.y - b.y
        val d = max(1f, sqrt(dx * dx + dy * dy))
        val ux = dx / d; val uy = dy / d
        val edge = d - a.ship.collisionRadius - e.ship.collisionRadius
        val rel = Math.toRadians((angleOf(dx, dy) - b.facing).toDouble())
        val rvx = eb.vx - b.vx; val rvy = eb.vy - b.vy
        val ms = max(1f, a.baseLim.maxSpeed)
        val asp = Math.toRadians((angleOf(-dx, -dy) - eb.facing).toDouble())
        o[p++] = 1f
        o[p++] = d / 1000f; o[p++] = edge / 1000f
        o[p++] = cos(rel).toFloat(); o[p++] = sin(rel).toFloat()
        o[p++] = -(rvx * ux + rvy * uy) / ms
        o[p++] = (-rvx * uy + rvy * ux) / ms
        o[p++] = cos(asp).toFloat(); o[p++] = sin(asp).toFloat()
        o[p++] = e.flux(); o[p++] = e.hard()
        val est = e.stepper; val edf = e.def
        o[p++] = if (est != null && edf != null) est.hull / max(1f, edf.maxHull) else Float.NaN
        val r = edf?.armor?.rating ?: 0f
        o[p++] = if (r > 0f && est != null) sim.armorToward(e, angleOf(-dx, -dy), 90f) / r else Float.NaN
        o[p++] = e.ord().toFloat()
        o[p++] = if (est?.shieldUp == true) 1f else 0f
        o[p++] = if (edf == null || edf.shield == ShieldKind.NONE) 1f else 0f
        o[p++] = e.overloadLeft(); o[p++] = if (e.venting()) 1f else 0f; o[p++] = if (e.phased) 1f else 0f
        o[p++] = e.ship.weaponReach / 1000f
        o[p++] = if (edge <= e.ship.weaponReach) 1f else 0f
        o[p++] = if (edge <= a.ship.weaponReach) 1f else 0f
        o[p++] = if (sim.targetOf(e) == a.index) 1f else 0f
        o[p++] = if (a.target == e.index) 1f else 0f
        o[p++] = e.baseLim.maxSpeed / ms
        o[p++] = (edf?.worth ?: 0f) / 1000f
        o[p++] = (e.shooter?.weapons?.let { ws -> var s = 0f; for (w in ws) if (!w.pd) s += w.sustainedDps; s } ?: 0f) / 1000f
        return p
    }

    private fun nearest(sim: VanillaSim, a: Agent, enemies: Boolean, n: Int, at: Int) {
        val bd = FloatArray(n) { Float.MAX_VALUE }
        for (k in 0 until n) near[at + k] = -1
        for (e in sim.agents) {
            if (e === a || e.owner !in 0..1 || !sim.alive(e) || e.ship.parentId != null) continue
            if ((e.owner != a.owner) != enemies) continue
            val d = sim.dist(a, e)
            var k = n - 1
            if (d >= bd[k]) continue
            while (k > 0 && d < bd[k - 1]) { bd[k] = bd[k - 1]; near[at + k] = near[at + k - 1]; k-- }
            bd[k] = d; near[at + k] = e.index
        }
    }

    private fun incoming(sim: VanillaSim, a: Agent, time: Float, o: FloatArray, p0: Int): Int {
        var p = p0
        val f = a.body.facing
        val scale = 1f / 1000f
        // vanilla's incoming-damage scan by 90° sector around the facing (front, left, back, right), ETA <= 1 s and 3 s
        for (q in 0 until 4) {
            o[p++] = sim.incomingScan(a, null, time, f + 90f * q, 90f, 2500f, 1f) * scale
            o[p++] = sim.incomingScan(a, null, time, f + 90f * q, 90f, 2500f, 3f) * scale
        }
        o[p++] = sim.incomingScan(a, null, time, f, 360f, 2500f, 1f) * scale
        o[p++] = sim.incomingScan(a, null, time, f, 360f, 2500f, 3f) * scale
        val n2 = sim.missilesInbound(a, 2f, buf)
        val n5 = sim.missilesInbound(a, 5f, buf)
        var md = 0f
        for (k in 0 until min(n5, buf.size / 5)) md += buf[5 * k]
        o[p++] = n2.toFloat(); o[p++] = n5.toFloat(); o[p++] = md * scale
        o[p++] = min(sim.missileEtaAt(a), 30f)
        o[p++] = sim.missileThreats(a, 3f).toFloat()
        o[p++] = sim.missileHeavy(a, 1500f).toFloat()
        var e1 = 0f; var e2 = 0f; var a1 = 0f; var a2 = 0f; var reachDps = 0f
        for (e in sim.agents) {
            if (e === a || e.owner !in 0..1 || !sim.alive(e) || e.ship.parentId != null) continue
            val d = sim.dist(a, e)
            val w = e.weight()
            if (e.owner != a.owner) {
                if (d < 1000f) e1 += w; if (d < 2000f) e2 += w
                if (d - a.ship.collisionRadius - e.ship.collisionRadius <= e.ship.weaponReach)
                    e.shooter?.weapons?.let { ws -> for (wp in ws) if (!wp.pd) reachDps += wp.sustainedDps }
            } else { if (d < 1000f) a1 += w; if (d < 2000f) a2 += w }
        }
        o[p++] = e1; o[p++] = e2; o[p++] = a1; o[p++] = a2; o[p++] = reachDps * scale
        o[p++] = min(time - a.beamAt, 30f)
        o[p++] = min(time - a.lastDamage, 30f)
        return p
    }
}
