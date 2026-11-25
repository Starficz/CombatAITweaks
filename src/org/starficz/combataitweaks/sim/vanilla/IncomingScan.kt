package org.starficz.combataitweaks.sim.vanilla

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.VanillaSim.Agent
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.weapons.*

// Vanilla's incoming-damage estimator's projectile and missile scan (combat/ai/C.java:420-684, RC7) on the field's
// shots in flight ([ShotField]), the snapshot's projectiles and every missile sim's live missiles. Translation of
// obfuscated code; no game code is copied.

/**
 * Which readers of the scan run the sim's older path (its queued hits and the missiles at the ship), by bit
 * ([SCAN_OWN] ...): a debugging aid for per-reader A/B in the detached runner (env REPLAY_SHOTSCAN_LEGACY); 0 in the game.
 */
internal object ShotScanMode {
    @JvmField var legacy = System.getenv("REPLAY_SHOTSCAN_LEGACY")?.toIntOrNull() ?: 0
}

/** The scan's readers ([ShotScanMode.legacy] bits): the ship's own eval, the shield AI's, phase, damper, fortress, danger. */
internal const val SCAN_OWN = 1
internal const val SCAN_SHIELD = 2
internal const val SCAN_PHASE = 4
internal const val SCAN_DAMPER = 8
internal const val SCAN_FORTRESS = 16
internal const val SCAN_DANGER = 32

/**
 * Whether a shot or missile counts for a ship (C.java:452-467): another side's always; its own side's when its
 * collision class can hit friends ([ff]: not *_NO_FF, not *_FIGHTER); never the ship's own ([ownShot]) unless it is a
 * fizzling missile; a mine that minds friendly fire ([mineFf]: isMine and not isNoMineFFConcerns) always.
 */
internal fun incomingCounts(shipOwner: Int, shotOwner: Int, ff: Boolean, ownShot: Boolean, fizzlingMissile: Boolean,
                            mineFf: Boolean): Boolean {
    var counts = shotOwner != shipOwner || ff
    if (ownShot && !fizzlingMissile) counts = false
    if (mineFf) counts = true
    return counts
}

/**
 * C.java:557-617 for one shot ([dx], [dy]: from it to the ship, ([rvx], [rvy]): its velocity minus the ship's, [speed]
 * its own) against a ship of collision radius [r]: closing speed c along the line to the ship (a guided agile missile
 * at this ship, [homing]: at least half its speed); a primed mine within [mineReach] (> 0: the radius + its blast range
 * + max(50, a quarter of it)) going off within [maxEta] closes as max(100, d - reach) / max(0.1, [untilBlast]). Skipped
 * (false) when not closing (c <= 1) outside the radius, when its ETA (max(0, d - r) / c + [etaMod], inside the radius
 * c = r) is over [maxEta], or (not homing, no negative [etaMod]) when the line of its relative motion passes more than
 * 1.25 r from the ship's centre (com.fs.util line distance: the infinite line). Else [out] = (ETA, t = d / c + etaMod at
 * least 1).
 */
internal fun incomingGeometry(dx: Float, dy: Float, rvx: Float, rvy: Float, speed: Float, r: Float, etaMod: Float,
                              homing: Boolean, mineReach: Float, untilBlast: Float, maxEta: Float, out: FloatArray): Boolean {
    val d2 = dx * dx + dy * dy
    val dot = dx * rvx + dy * rvy
    if (!homing && mineReach <= 0f && dot <= 0f && d2 > (r + 1e-3f) * (r + 1e-3f)) return false
    val d = sqrt(d2)
    var c = if (d > 1e-6f) dot / d else 0f
    if (homing) c = max(c, speed * 0.5f)
    if (mineReach > 0f && d < mineReach && untilBlast <= maxEta) c = max(100f, d - mineReach) / max(0.1f, untilBlast)
    if (c <= 1f && d > r) return false
    if (d < r) c = r
    val eta = max(0f, d - r) / c + etaMod
    if (eta > maxEta) return false
    if (!homing && etaMod >= 0f) {
        val v2 = rvx * rvx + rvy * rvy
        // (a shot at rest relative to the ship: vanilla's line is undefined, its NaN distance passes)
        if (v2 > 1e-8f && abs(dx * rvy - dy * rvx) / sqrt(v2) > r * 1.25f) return false
    }
    out[0] = eta
    out[1] = max(1f, d / c + etaMod)
    return true
}

/**
 * C.java:619-660: one counted shot's figures at t ([incomingGeometry]'s out[1]): its proximity weight
 * w = 1 - min(1, t / 5) (a negative [etaMod], a waiting DEM: 0.5 + w / 2); returns its armor damage damage x w x
 * [armorMult] after [armor] (B.computeDamageMultiplier) plus its flux component (EMP x w); [out] = (damage per second
 * damage / max(t, 1 kinetic, 3 other), the flux component).
 */
internal fun incomingDamage(damage: Float, emp: Float, armorMult: Float, kinetic: Boolean, t: Float, etaMod: Float,
                            armor: Float, out: FloatArray): Float {
    var w = 1f - min(1f, t / 5f)
    if (etaMod < 0f) w = 0.5f + 0.5f * w
    var ad = damage * w * armorMult
    ad *= armorReduction(ad, armor)
    val flux = emp * w
    out[0] = damage / max(t, if (kinetic) 1f else 3f)
    out[1] = flux
    return ad + flux
}

/**
 * One ship's scan ([scan]), reused per sim: what C.java:420-517 walks (the AI grid within [range]: projectiles, missiles),
 * each through [incomingCounts], the size test, the arc, [incomingGeometry] and [incomingDamage].
 */
internal class IncomingScanner(private val sim: VanillaSim) : IncomingMissileVisitor {
    private var a: Agent? = null
    private var vs: VsState? = null
    private var facing = 0f
    private var arc = 360f
    private var halfArc = 180f
    private var faceCos = 1f
    private var faceSin = 0f
    private var arcSignedCosHi = 2f
    private var arcSignedCosLo = -2f
    private var range = 2500f
    private var range2 = 2500f * 2500f
    private var maxEta = 1e6f
    private var shipX = 0f; private var shipY = 0f; private var shipVx = 0f; private var shipVy = 0f; private var shipR = 0f
    private var total = 0f
    private var flux = 0f
    private val geo = FloatArray(2)
    private val dmg = FloatArray(2)

    /**
     * Scans for [a] (C.o00000(range, C.o, facing, arc, maxEta), RC7): returns the summed armor damage of what counts
     * (with the flux components counted twice, as C.java:510-513 adds them to the types' sums and on their own); with
     * [vs], its damage per second by type goes into [VsState.dps] (kinetic, HE, fragmentation, energy) and the
     * soonest ETA into [VsState.scanEta].
     */
    fun scan(a: Agent, vs: VsState?, time: Float, facing: Float, arc: Float, range: Float, maxEta: Float): Float {
        val st = a.stepper ?: return 0f
        this.a = a; this.vs = vs; this.facing = facing; this.arc = arc
        val ha = arc * 0.5f
        this.halfArc = ha
        if (arc < 360f) {
            val fr = facing * DEG_TO_RAD
            faceCos = kotlin.math.cos(fr); faceSin = kotlin.math.sin(fr)
            if (ha > 0.2f) {
                val cHi = kotlin.math.cos((ha - 0.2f) * DEG_TO_RAD)
                arcSignedCosHi = cHi * abs(cHi)
            } else arcSignedCosHi = 2f
            if (ha < 179.8f) {
                val cLo = kotlin.math.cos((ha + 0.2f) * DEG_TO_RAD)
                arcSignedCosLo = cLo * abs(cLo)
            } else arcSignedCosLo = -2f
        }
        this.range = range; this.range2 = range * range; this.maxEta = maxEta
        val b0 = a.body
        val bx = b0.x; val by = b0.y
        shipX = bx; shipY = by; shipVx = b0.vx; shipVy = b0.vy; shipR = a.ship.collisionRadius
        total = 0f; flux = 0f
        val maxHull = a.def?.maxHull ?: st.hull
        // a projectile counts only over a quarter of the hull or 5 % of the max (C.java:503-507), or from a missile
        val threshold = min(0.25f * st.hull, 0.05f * maxHull)
        val field = sim.shotField
        val am = sim.inputs.rules.armorMult
        val aOwn = a.owner; val aIdx = a.index
        for (b in 0..ShotField.ALWAYS) {
            val band = field.bands[b]
            val bn = band.n
            if (bn == 0) continue
            val always = b == ShotField.ALWAYS
            if (!always && !ShotField.bandAbove(b, threshold)) continue
            val armorDmg = band.armorDmg; val owners = band.owner; val srcs = band.src; val flags = band.flags
            val t0s = band.t0; val xs = band.x; val ys = band.y; val vxs = band.vx; val vys = band.vy
            val dmgs = band.damage; val emps = band.emp; val kinds = band.kind
            for (k in 0 until bn) {
                if (!always && armorDmg[k] <= threshold) continue
                val own = owners[k]
                if (own == aOwn) {
                    val src = srcs[k]
                    if (!incomingCounts(aOwn, own, flags[k] and ShotField.NO_FF == 0, src == aIdx, false, false)) continue
                }
                val dt = time - t0s[k]
                val vx = vxs[k]; val sx = xs[k] + vx * dt
                if (abs(bx - sx) > range) continue
                val vy = vys[k]; val sy = ys[k] + vy * dt
                if (abs(by - sy) > range) continue
                val kind = kinds[k]
                one(sx, sy, vx, vy, dmgs[k], emps[k], kind, am[kind], 0f, false, -1f, 0f)
            }
        }
        // point defense's projectiles (shots at missiles: the scan reads every projectile on the grid)
        val pd = field.pd
        val pn = pd.n
        for (k in 0 until pn) {
            if (pd.armorDmg[k] <= threshold) continue
            val own = pd.owner[k]
            if (own == aOwn && !incomingCounts(aOwn, own, true, pd.src[k] == aIdx, false, false)) continue
            val dt = time - pd.t0[k]
            if (dt < 0f) continue
            val vx = pd.vx[k]; val sx = pd.x[k] + vx * dt
            if (abs(bx - sx) > range) continue
            val vy = pd.vy[k]; val sy = pd.y[k] + vy * dt
            if (abs(by - sy) > range) continue
            val kind = pd.kind[k]
            one(sx, sy, vx, vy, pd.damage[k], 0f, kind, am[kind], 0f, false, -1f, 0f)
        }
        // the snapshot's projectiles (DEM beam ticks are beams: vanilla's scan has no beams)
        val cap = field.capInfo
        val capXY = field.capXY
        for (j in cap.indices) {
            val s = cap[j]
            if (s.delivery == Delivery.BEAM) continue
            val ma = am[s.kind.ordinal]
            if (s.damage * ma <= threshold) continue
            if (s.owner == aOwn) {
                val src = field.srcOf(s.sourceId)
                if (!incomingCounts(aOwn, s.owner, src != ShotField.FIGHTER_SRC, src == aIdx, false, false)) continue
            }
            val xy = capXY[j]
            if (abs(bx - xy[0]) > range || abs(by - xy[1]) > range) continue
            one(xy[0], xy[1], s.vx, s.vy, s.damage, s.emp, s.kind.ordinal, ma, 0f, false, -1f, 0f)
        }
        val ams = sim.activeMissiles
        if (ams != null) {
            val all = ams.all; val an = ams.allN
            for (k in 0 until an) all[k]!!.forEachIncomingNear(bx, by, range, this, aOwn, range2)
        } else {
            for (ms in sim.catMissileSims) ms.forEachIncomingNear(bx, by, range, this, aOwn, range2)
        }
        val out = total + flux
        if (vs != null) vs.scanAny = out > 0f
        return out
    }

    override fun visit(m: IncomingMissile) {
        val a = a ?: return
        if (!incomingCounts(a.owner, m.owner, m.friendlyFire, m.sourceId == a.id, m.fizzling, m.isMine)) return
        val homing = m.guided && m.agile && m.targetId == a.id
        // a primed mine's reach: the radius + its blast + max(50, a quarter of it) (C.java:569-585; a phased ship's
        // and HAS_POTENTIAL_MINE_TRIGGER_NEARBY's early trigger aren't modelled)
        val reach = if (m.isMine && m.minePrimed) shipR + m.mineRange + max(50f, m.mineRange * 0.25f) else -1f
        one(m.x, m.y, m.vx, m.vy, m.damage, m.emp, m.kind.ordinal, sim.inputs.rules.armorMult[m.kind.ordinal],
            m.etaModifier, homing, reach, m.untilBlast)
    }

    /** One projectile or missile at ([x], [y]) moving ([vx], [vy]): C.java:532-680. */
    private fun one(x: Float, y: Float, vx: Float, vy: Float, damage: Float, emp: Float, kind: Int, armorMult: Float,
                    etaMod: Float, homing: Boolean, mineReach: Float, untilBlast: Float) {
        val a = a ?: return
        val dx = shipX - x; val dy = shipY - y
        if (abs(dx) > range || abs(dy) > range) return
        val d2 = dx * dx + dy * dy
        if (d2 > range2) return
        var brg = Float.NaN
        if (arc < 360f) {
            if (d2 > 1e-6f) {
                val dot = -dx * faceCos - dy * faceSin
                val dot2 = dot * abs(dot)
                if (dot2 <= d2 * arcSignedCosLo) return
                if (dot2 < d2 * arcSignedCosHi) {
                    brg = angleOf(-dx, -dy)
                    if (abs(shortestRotation(facing, brg)) > halfArc) return
                }
            } else {
                brg = angleOf(-dx, -dy)
                if (abs(shortestRotation(facing, brg)) > halfArc) return
            }
        }
        val speed = if (homing) sqrt(vx * vx + vy * vy) else 0f
        if (!incomingGeometry(dx, dy, vx - shipVx, vy - shipVy, speed, shipR, etaMod,
                homing, mineReach, untilBlast, maxEta, geo)) return
        val vs = vs
        if (vs != null) vs.scanEta = min(vs.scanEta, geo[0])
        if (brg.isNaN()) brg = angleOf(-dx, -dy)
        // the armor over 30 deg toward it (the armor evaluator, C.java:587)
        val armor = sim.armorToward(a, brg, 30f)
        val ad = incomingDamage(damage, emp, armorMult, kind == DamageKind.KINETIC.ordinal, geo[1], etaMod, armor, dmg)
        // the per-type sums (C.java:661-679: kinetic, HE, fragmentation, energy; another type's only its flux
        // component, which every type also adds on its own)
        flux += dmg[1]
        if (kind > DamageKind.ENERGY.ordinal) return
        total += ad
        if (vs != null) vs.dps[kind] += dmg[0]
    }
}

/**
 * The incoming-ordnance scan ([IncomingScanner]) for [a] over [range] (2,500: BasicShipAI's, the shield AIs' and the
 * vent module's C; 5,000 the phase AI's, null.java:47), the [arc] around [facing], ETAs within [maxEta]; with [vs] its
 * damage per second and soonest ETA go there and [VsState.scanAny] is HAS_INCOMING_DAMAGE (C.java:510-525: the sum
 * over 0). Returns the summed armor damage (the danger tests' figure).
 */
internal fun VanillaSim.incomingScan(a: Agent, vs: VsState?, time: Float, facing: Float, arc: Float, range: Float,
                                     maxEta: Float): Float =
    (incomingScanner ?: IncomingScanner(this).also { incomingScanner = it }).scan(a, vs, time, facing, arc, range, maxEta)

/**
 * Wires the field's projectiles in flight ([ShotField]) for this run: who fired them (agents by index, fighters), the
 * snapshot's projectiles, and every sink and missile sim recording its shots into it.
 */
internal fun VanillaSim.startShots(missileSims: Array<MissileSim>, sinks: Collection<FireControl>, fighters: Array<VanillaSim.Fighter>) {
    val f = shotField
    f.armorMult = inputs.rules.armorMult
    f.capture(inputs.shots)
    // the snapshot's flares in flight (off with pdFlares = 0)
    seedFlares(inputs.flares)
    for (a in agents) f.srcIndex[a.id] = a.index
    for (fg in fighters) { f.srcIndex[fg.id] = ShotField.FIGHTER_SRC; f.srcIndex.putIfAbsent(fg.ship.id, ShotField.FIGHTER_SRC) }
    for (s in sinks) s.shots = f
    for (fg in fighters) fg.sink.shots = f
    for (ms in missileSims) ms.shots = f
    // the PD weapons registered for this run (pdFireFor) resolve before each sweep; the list is the run's alone
    pdSweep = if (f.pd.fires.isEmpty()) null else org.starficz.combataitweaks.sim.weapons.PdSweep(missileSims, f.pd, f.pd.fires.toTypedArray())
    f.pd.fires.clear()
}
