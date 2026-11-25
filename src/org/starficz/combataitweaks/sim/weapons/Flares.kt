package org.starficz.combataitweaks.sim.weapons

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.vanilla.rnd

// Flares as point-defense targets (2026-11-25). Vanilla's PD takes flares as candidates like any missile
// (private.java:412-433, RC7: every hostile Missile with a collision class, flares skipped only under
// pd_ignores_flares, Integrated Point Defense AI), so a fighter's flares orbiting a ship soak its PD: capture15's
// vulcans aimed a third of their missile-defence shots at flares. The sim's flares were only a decoy roll
// ([missileDecoy]); here they also fly, and PD picks them, shoots them and wastes its time on them.

/**
 * A flare type's flight (data/shipsystems/proj/flare_*.proj, wpn/flarelauncher*.wpn, weapon_data.csv rows, RC7):
 * collision radius, hitpoints (flare_fighter 500, the others 1: capture15's `pm` records), max speed, launch speed,
 * engine acceleration, the burst's delay between flares, the launch spread (deg), and whether it is FLARE_JAMMER
 * (it orbits a ship) or FLARE / FLARE_SEEKER (it spins about where it was let go: the sim holds it there).
 */
internal class FlareKind(val radius: Float, val hp: Float, val maxSpeed: Float, val launchSpeed: Float, val accel: Float,
                         val burstDelay: Float, val spread: Float, val jammer: Boolean, val lureChance: Float = 0f,
                         val lureRange: Float = 0f) {
    companion object {
        /** flarelauncher_fighter / _single: flarelauncher2 / 21 -> flare_fighter (FlareJammerAI: it lures nothing). */
        val FIGHTER = FlareKind(5f, 500f, 200f, 100f, 750f, 0.4f, 30f, true)
        /** flarelauncher: flarelauncher1 -> flare_standard (FlareAI: effectChance 0.1 within effectRange 300). */
        val STANDARD = FlareKind(7f, 1f, 150f, 300f, 150f, 0.1f, 60f, false, 0.1f, 300f)
        /** flarelauncher_active: flarelauncher3 -> flare_seeker (SeekerFlareAI: 0.3 within 300). */
        val SEEKER = FlareKind(11f, 1f, 400f, 200f, 650f, 0.1f, 90f, false, 0.3f, 300f)
        /** FlareAI's IntervalTracker(0.05, 0.1): its lure scans' interval (FlareAI.java:20, RC7). */
        const val SCAN_MIN = 0.05f
        const val SCAN_MAX = 0.1f
        /** Every flare .proj's flameoutTime: still a PD target through it (capture15: picks up to 6 s of age). */
        const val FLAMEOUT = 1f
        /** FlareJammerAI: its orbit ring, the target's shield (or hull) radius + 75, and the band it turns in (100). */
        const val RING_PAD = 75f
        const val RING_BAND = 100f

        /** By projectile spec id (flare_fighter, flare_seeker, flare_standard / others). */
        fun ofSpec(specId: String): FlareKind = when (specId) {
            "flare_fighter" -> FIGHTER
            "flare_seeker" -> SEEKER
            else -> STANDARD
        }

        fun of(systemId: String): FlareKind = when (systemId) {
            "flarelauncher_fighter", "flarelauncher_single" -> FIGHTER
            "flarelauncher_active" -> SEEKER
            else -> STANDARD
        }
    }
}

/**
 * The live flares of a run (structure of arrays). A flare is launched at [t0] (a burst's later flares wait their
 * turn), powered until [tPow] and a target until [tEnd] (its flameout). FLARE_JAMMER flares steer each step as
 * FlareJammerAI.advance does (RC7 ai/missile/FlareJammerAI.java:54-91): toward the target's centre (away inside the
 * ring), turned by up to 90 deg to one side (its own roll) as it nears the ring, at max speed (the engine's heading
 * helper OO0O.Ó00000 with speed 1000, capped); others slow to a hover where they were let go. Each step every
 * hostile PD in reach takes it as a candidate ([PdFleet.engage], flare = true) and its shots can hit it ([PdSweep]).
 */
class FlareField internal constructor() {
    var n = 0
    private var cap = 0
    var x = FloatArray(0); var y = FloatArray(0); var vx = FloatArray(0); var vy = FloatArray(0)
    var t0 = FloatArray(0); var tPow = FloatArray(0); var tEnd = FloatArray(0)
    var hp = FloatArray(0); var radius = FloatArray(0); var maxV = FloatArray(0); var acc = FloatArray(0)
    var ring = FloatArray(0); var side = FloatArray(0)
    var owner = IntArray(0); var target = IntArray(0)
    var jammer = BooleanArray(0)
    /** A stable id per flare (indices move in [compact]): what a lured missile chases ([MissileSim.lure]). */
    var id = IntArray(0)
    /** FlareAI's lure: its chance and range (0: it lures nothing, FlareJammerAI), and its next scan's time. */
    var lureChance = FloatArray(0); var lureRange = FloatArray(0); var nextScan = FloatArray(0)
    private var nextId = 0
    internal var tracks = arrayOfNulls<ArrayList<PdFire.Track>>(0)

    fun clear() { n = 0; nextId = 0; java.util.Arrays.fill(tracks, null) }

    /** The index of the flare with id [fid], or -1 (gone). */
    fun indexOf(fid: Int): Int {
        for (k in 0 until n) if (id[k] == fid) return k
        return -1
    }

    private fun grow() {
        val c = max(16, cap * 2)
        x = x.copyOf(c); y = y.copyOf(c); vx = vx.copyOf(c); vy = vy.copyOf(c); t0 = t0.copyOf(c); tPow = tPow.copyOf(c)
        tEnd = tEnd.copyOf(c); hp = hp.copyOf(c); radius = radius.copyOf(c); maxV = maxV.copyOf(c); acc = acc.copyOf(c)
        ring = ring.copyOf(c); side = side.copyOf(c); owner = owner.copyOf(c); target = target.copyOf(c)
        jammer = jammer.copyOf(c); tracks = tracks.copyOf(c)
        id = id.copyOf(c); lureChance = lureChance.copyOf(c); lureRange = lureRange.copyOf(c); nextScan = nextScan.copyOf(c)
        cap = c
    }

    /**
     * One flare of [kind] launched at [time] from ([px], [py]) heading [angle] (deg) with the launcher's velocity
     * ([ux], [uy]) + its launch speed; [life] its flight time + flameout; [tgt] its FLARE_JAMMER target's agent index
     * (-1 none) and [ringR] that target's ring radius; [roll] in [0, 1) its turn side.
     */
    internal fun launch(kind: FlareKind, own: Int, px: Float, py: Float, ux: Float, uy: Float, angle: Float, time: Float,
                        life: Float, tgt: Int, ringR: Float, roll: Float, chance: Float = kind.lureChance,
                        range: Float = kind.lureRange) {
        if (life <= 0f) return
        if (n == cap) grow()
        val k = n++
        val a = angle * DEG_TO_RAD
        x[k] = px; y[k] = py; vx[k] = ux + cos(a) * kind.launchSpeed; vy[k] = uy + sin(a) * kind.launchSpeed
        t0[k] = time; tEnd[k] = time + life; tPow[k] = time + max(0f, life - FlareKind.FLAMEOUT)
        hp[k] = kind.hp; radius[k] = kind.radius; maxV[k] = kind.maxSpeed; acc[k] = kind.accel
        ring[k] = ringR; side[k] = if (roll < 0.5f) -1f else 1f
        owner[k] = own; target[k] = tgt; jammer[k] = kind.jammer; tracks[k] = null
        lure(k, if (kind.jammer) 0f else chance, range, time + FlareKind.SCAN_MIN + (FlareKind.SCAN_MAX - FlareKind.SCAN_MIN) * roll)
    }

    private fun lure(k: Int, chance: Float, range: Float, scan: Float) {
        id[k] = nextId++; lureChance[k] = chance; lureRange[k] = range; nextScan[k] = scan
    }

    /**
     * A flare already in flight at the snapshot ([InFlightFlare]): out from t = 0, powered for the rest of its flight
     * time and a target until its flameout ends (Missile.java:685, RC7: timeSinceFizzling >= fizzleTime), with its
     * captured hitpoints, radius and engine (the [FlareKind] of its spec where a value is missing); [tgt] its
     * FLARE_JAMMER target's agent index (-1 none), [ringR] that target's ring radius, [roll] its turn side in [0, 1).
     */
    internal fun seed(f: InFlightFlare, tgt: Int, ringR: Float, roll: Float) {
        val powered = if (f.sinceFizzle > 0f) 0f else max(0f, f.maxFlightTime - f.flightTime)
        val life = powered + max(0f, f.flameout - f.sinceFizzle)
        if (life <= 0f || f.hitpoints <= 0f) return
        val kind = FlareKind.ofSpec(f.specId)
        if (n == cap) grow()
        val k = n++
        x[k] = f.x; y[k] = f.y; vx[k] = f.vx; vy[k] = f.vy
        t0[k] = min(-1e-4f, -f.flightTime); tPow[k] = powered; tEnd[k] = life
        hp[k] = f.hitpoints; radius[k] = if (f.radius > 0f) f.radius else kind.radius
        maxV[k] = if (f.maxSpeed > 0f) f.maxSpeed else kind.maxSpeed; acc[k] = if (f.accel > 0f) f.accel else kind.accel
        ring[k] = ringR; side[k] = if (roll < 0.5f) -1f else 1f
        owner[k] = f.owner; target[k] = tgt; jammer[k] = f.jammer; tracks[k] = null
        lure(k, if (f.jammer) 0f else kind.lureChance, kind.lureRange,
            FlareKind.SCAN_MIN + (FlareKind.SCAN_MAX - FlareKind.SCAN_MIN) * roll)
    }

    /** Whether flare [k] is out at [time] (launched, not burnt out, not shot down). */
    fun live(k: Int, time: Float): Boolean = time > t0[k] && time <= tEnd[k] && hp[k] > 0f

    /** [d] of PD damage on flare [k] ([PdSweep]). */
    fun hit(k: Int, d: Float) { hp[k] -= d }

    /** Drops the flares gone by [now] (order not kept). */
    fun compact(now: Float) {
        var k = 0
        while (k < n) {
            if (now <= tEnd[k] && hp[k] > 0f) { k++; continue }
            val l = n - 1
            if (k != l) {
                x[k] = x[l]; y[k] = y[l]; vx[k] = vx[l]; vy[k] = vy[l]; t0[k] = t0[l]; tPow[k] = tPow[l]; tEnd[k] = tEnd[l]
                hp[k] = hp[l]; radius[k] = radius[l]; maxV[k] = maxV[l]; acc[k] = acc[l]; ring[k] = ring[l]; side[k] = side[l]
                owner[k] = owner[l]; target[k] = target[l]; jammer[k] = jammer[l]; tracks[k] = tracks[l]
                id[k] = id[l]; lureChance[k] = lureChance[l]; lureRange[k] = lureRange[l]; nextScan[k] = nextScan[l]
            }
            tracks[l] = null
            n = l
        }
    }

    /** Adds the flares PD can meet at [time] to [out] (a circle each: [PdTargets.flares]). */
    internal fun pdTargets(out: PdTargets, time: Float) {
        for (k in 0 until n) {
            if (!live(k, time)) continue
            out.addFlare(x[k], y[k], vx[k], vy[k], radius[k], owner[k], hp[k], k)
        }
    }

    /**
     * Flare [k]'s step: its velocity toward ([dvx], [dvy]) by at most its acceleration (the jammer's steering), or
     * slowing to a hover; then it moves.
     */
    internal fun fly(k: Int, desiredX: Float, desiredY: Float, steer: Boolean) {
        val tx = if (steer) desiredX else 0f; val ty = if (steer) desiredY else 0f
        var ddx = tx - vx[k]; var ddy = ty - vy[k]
        val d = sqrt(ddx * ddx + ddy * ddy); val lim = acc[k] * DT
        if (d > lim) { ddx *= lim / d; ddy *= lim / d }
        vx[k] += ddx; vy[k] += ddy
        x[k] += vx[k] * DT; y[k] += vy[k] * DT
    }
}

/**
 * Flies the run's flares through step [i] and offers each live one to the hostile side's point defense ([fleets] by
 * side; a defender with pd_ignores_flares, read as Integrated Point Defense AI's [SimShooter.pdBestLeading], skips it).
 * Expected-model PD (no shot list) lands its damage here.
 */
internal fun VanillaSim.stepFlares(i: Int, fleets: Array<PdFleet?>) {
    val fl = shotField.pd.flares
    if (fl.n == 0) return
    val time = (i + 1) * DT
    fl.compact(i * DT)
    for (k in 0 until fl.n) {
        if (time <= fl.t0[k]) continue
        // its steering while powered (a jammer with a target alive); else it drifts to a hover (fizzling: no commands)
        val tg = fl.target[k]
        val e = if (tg >= 0 && tg < agents.size) agents[tg] else null
        val pvx = fl.vx[k]; val pvy = fl.vy[k]
        if (fl.jammer[k] && time <= fl.tPow[k] && e != null && alive(e)) {
            val dx = e.body.x - fl.x[k]; val dy = e.body.y - fl.y[k]
            val dist = sqrt(dx * dx + dy * dy)
            var head = angleOf(dx, dy)
            if (dist < fl.ring[k]) head += 180f
            val near = (1f - abs(dist - fl.ring[k]) / FlareKind.RING_BAND).coerceIn(0f, 1f)
            head += near * 90f * fl.side[k]
            val a = head * DEG_TO_RAD
            fl.fly(k, cos(a) * fl.maxV[k], sin(a) * fl.maxV[k], true)
        } else if (fl.jammer[k]) {
            fl.x[k] += fl.vx[k] * DT; fl.y[k] += fl.vy[k] * DT
        } else fl.fly(k, 0f, 0f, false)
        if (fl.hp[k] <= 0f || time > fl.tEnd[k]) continue
        // FlareAI / SeekerFlareAI while powered: every 0.05-0.1 s it lures the hostile guided missiles near it
        if (fl.lureChance[k] > 0f && time <= fl.tPow[k] && time >= fl.nextScan[k]) {
            fl.nextScan[k] = time + FlareKind.SCAN_MIN + (FlareKind.SCAN_MAX - FlareKind.SCAN_MIN) * rnd("fs${fl.id[k]}#$i")
            missileLure(fl.owner[k], fl.x[k], fl.y[k], fl.lureRange[k], fl.lureChance[k], fl.id[k], i)
        }
        val fleet = fleets.getOrNull(1 - fl.owner[k]) ?: continue
        val ax = (fl.vx[k] - pvx) / DT; val ay = (fl.vy[k] - pvy) / DT
        val act = fleet.engage(fl.tracks[k], i, fl.x[k], fl.y[k], fl.vx[k], fl.vy[k], ax, ay, fl.hp[k], fl.radius[k], flare = true)
        fl.tracks[k] = act
        if (act != null) {
            var d = 0f
            for (q in 0 until act.size) d += act[q].landingRaw(i)
            if (d > 0f) fl.hit(k, d)
        }
    }
}

/**
 * A flare launcher's burst at [time]: [count] flares of [kind] from ([px], [py]) at the launcher's velocity, [delay]
 * apart (each from where the launcher will be then, at its current velocity), spread across [angle] +- kind.spread / 2
 * (alternating over [angles] when the launcher has several slots).
 */
internal fun VanillaSim.launchFlares(kind: FlareKind, own: Int, px: Float, py: Float, ux: Float, uy: Float, angle: Float,
                                     angles: FloatArray, count: Int, time: Float, life: Float, tgt: Int, ringR: Float,
                                     seed: String, chance: Float = kind.lureChance, range: Float = kind.lureRange) {
    if (org.starficz.combataitweaks.config.Tuning.pdFlares == 0f) return
    val fl = shotField.pd.flares
    for (q in 0 until count) {
        val dt = q * kind.burstDelay
        val u = rnd("$seed#f$q")
        val base = if (angles.isEmpty()) angle else angle + angles[q % angles.size]
        fl.launch(kind, own, px + ux * dt, py + uy * dt, ux, uy, base + (u - 0.5f) * kind.spread, time + dt, life, tgt,
            ringR, rnd("$seed#s$q"), chance, range)
    }
}

/**
 * The snapshot's flares in flight ([DamageInputs.flares]) into the run's [FlareField] (after [ShotField.capture]
 * cleared it): a FLARE_JAMMER flare keeps orbiting its captured target (the ring as [fighterFlares] sets it at launch)
 * and turns to its captured side (its `r`; unread: a roll). Off with [Tuning.pdFlares] = 0, as sim-launched flares.
 */
internal fun VanillaSim.seedFlares(captured: List<InFlightFlare>) {
    if (org.starficz.combataitweaks.config.Tuning.pdFlares == 0f || captured.isEmpty()) return
    val fl = shotField.pd.flares
    val byId = HashMap<String, VanillaSim.Agent>()
    for (a in agents) byId[a.id] = a
    for ((q, c) in captured.withIndex()) {
        val e = c.targetId?.let { byId[it] }
        val ringR = if (e != null) (e.def?.hitRadius ?: e.ship.collisionRadius) + FlareKind.RING_PAD else 0f
        val roll = if (c.roll in 0f..1f) c.roll else rnd("${c.sourceId}#flare$q")
        fl.seed(c, e?.index ?: -1, ringR, roll)
    }
}
