package org.starficz.combataitweaks.sim.vanilla

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.sqrt
import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.VanillaSim.Agent
import org.starficz.combataitweaks.sim.model.*

// The field around the ships in the vanilla-mimic sim: the hulks already on the field at the capture ([Obstacle]) and
// the fog of war (CombatEngine's FogOfWar, obf combat/new/_c80.java, RC7). Translation of obfuscated code; no game code
// is copied.

/**
 * The captured hulks' positions now (they drift at their captured velocity) and their radii and size ordinals, and
 * each side's fog grid (500-unit cells, offset by the map's half size: _c80.java:38-45).
 */
internal class FieldState(snap: Snapshot) {
    val n = snap.obstacles.size
    val x = FloatArray(n) { snap.obstacles[it].x }
    val y = FloatArray(n) { snap.obstacles[it].y }
    val vx = FloatArray(n) { snap.obstacles[it].vx }
    val vy = FloatArray(n) { snap.obstacles[it].vy }
    val r = FloatArray(n) { snap.obstacles[it].radius }
    val ord = IntArray(n) { snap.obstacles[it].ord }

    /** The fog: on with a known map and captured sight radii (older snapshots: the captured visibility holds). */
    val fogOn = snap.mapHalfW > 0f && snap.mapHalfH > 0f && snap.ships.any { it.sightRadius >= 0f }
    val ox = if (fogOn) ceil(snap.mapHalfW / CELL).toInt() else 0
    val oy = if (fogOn) ceil(snap.mapHalfH / CELL).toInt() else 0
    val gw = 2 * ox
    val gh = 2 * oy
    val grid = Array(2) { BooleanArray(if (fogOn) gw * gh else 0) }

    /**
     * Per ship (by id): on the other side's seen-enemies list (CombatFleetManager.getSeenEnemies: a target on it stays
     * valid in the fog, OO0O.java:3483-3505, RC7), until (sim seconds). At the capture: [SimShip.seenAtCapture] for
     * [SimShip.seenLeft] more (visible: the full top-up); each fog update that sees it tops it up again to 10 s
     * (frigates, fighters), 20 (destroyers), 30 (cruisers) or 120 (capitals) (CombatFleetManager.java:430-457, RC4).
     * Older snapshots (no seenLeft anywhere): a ship seen at the capture or since stays on it.
     */
    val seenTimed = snap.ships.any { it.seenLeft > 0f }
    val seenUntil = HashMap<String, Float>().also { m ->
        for (sh in snap.ships) m[sh.id] = when {
            !sh.seenAtCapture -> -1f
            !seenTimed -> Float.MAX_VALUE
            !sh.fogHidden -> max(sh.seenLeft, seenTopUp(sh.hullClass))
            else -> sh.seenLeft
        }
    }

    /** On the seen-enemies list at sim time [time]. */
    fun seen(id: String, time: Float) = (seenUntil[id] ?: -1f) > time

    /** The seen list's top-up for a ship seen now (CombatFleetManager.java:430-457, RC4). */
    fun seenTopUp(c: HullClass) = when (c) {
        HullClass.DESTROYER -> SEEN_DESTROYER; HullClass.CRUISER -> SEEN_CRUISER; HullClass.CAPITAL -> SEEN_CAPITAL
        else -> SEEN_SMALL
    }

    /** A step's drift of the hulks. */
    fun drift() { for (k in 0 until n) { x[k] += vx[k] * DT; y[k] += vy[k] * DT } }

    /** FogOfWarAPI.isVisible(x, y) for side [side]'s grid (_c80.java:214-235): the cell at the point, clamped. */
    fun visible(side: Int, px: Float, py: Float): Boolean {
        var i = (ox + px / CELL).toInt(); var j = (oy + py / CELL).toInt()
        if (i < 0) i = 0; if (i >= gw) i = gw - 1
        if (j < 0) j = 0; if (j >= gh) j = gh - 1
        return grid[side][i * gh + j]
    }

    /**
     * revealAroundPoint (_c80.java:182-207): every grid point of a 500 lattice from (rx, ry) out to radius r rounded up
     * to 500, within r of it, marks the cell it falls in.
     */
    fun reveal(side: Int, rx: Float, ry: Float, rad: Float) {
        val g = grid[side]
        val big = ceil(rad / CELL) * CELL
        var gx = rx - big
        while (gx <= rx + big) {
            var gy = ry - big
            while (gy <= ry + big) {
                val i = ox + (gx / CELL).toInt(); val j = oy + (gy / CELL).toInt()
                if (i in 0 until gw && j in 0 until gh && !g[i * gh + j]) {
                    val dx = gx - rx; val dy = gy - ry
                    if (sqrt(dx * dx + dy * dy) <= rad) g[i * gh + j] = true
                }
                gy += CELL
            }
            gx += CELL
        }
    }

    companion object {
        const val CELL = 500f
        /** Steps between fog updates (vanilla: every frame; the sim's visibility changes are refreshed every 0.25 s). */
        const val FOG_STEPS = 5
        /** The seen list's top-ups by size (CombatFleetManager.java:430-457, RC4). */
        const val SEEN_SMALL = 10f
        const val SEEN_DESTROYER = 20f
        const val SEEN_CRUISER = 30f
        const val SEEN_CAPITAL = 120f
    }
}

/**
 * The fog's update (updateVisibility, _c80.java:149-167): each side's grid cleared, then revealed around its live
 * ships that aren't drones or modules and its wing leaders, at their sight radius; every ship and fighter's
 * visibility to the other side refreshed ([Agent.hidden], [VanillaSim.Fighter.hidden]). Not modelled: objectives'
 * reveals (sensor arrays) and the corner-cheese targets' forced visibility.
 */
internal fun VanillaSim.updateFog(time: Float = 0f) {
    val fs = field
    if (!fs.fogOn) return
    for (side in 0..1) {
        java.util.Arrays.fill(fs.grid[side], false)
        for (a in agents) {
            if (a.owner != side || !alive(a) || a.ship.sightRadius <= 0f) continue
            fs.reveal(side, a.body.x, a.body.y, a.ship.sightRadius)
        }
        for (f in fighterList) {
            if (f.dead || f.ship.owner != side || f.ship.sightRadius <= 0f || f.wing?.leader !== f) continue
            fs.reveal(side, f.body.x, f.body.y, f.ship.sightRadius)
        }
    }
    for (a in agents) if (a.owner in 0..1) {
        a.hidden = !fs.visible(1 - a.owner, a.body.x, a.body.y)
        if (!a.hidden) fs.seenUntil[a.id] = if (fs.seenTimed) max(fs.seenUntil[a.id] ?: -1f, time + fs.seenTopUp(a.ship.hullClass)) else Float.MAX_VALUE
    }
    for (f in fighterList) if (f.ship.owner in 0..1) f.hidden = !fs.visible(1 - f.ship.owner, f.body.x, f.body.y)
}

/**
 * The captured hulks on the line (fx, fy) -> (tx, ty) toward a target at (cx, cy), radius [cr] (OO0O.java:527-600, as
 * [hulkBlocks] for the sim's own dead ships).
 */
internal fun VanillaSim.capturedHulkBlocks(fx: Float, fy: Float, tx: Float, ty: Float, cx: Float, cy: Float, cr: Float): Boolean {
    val fs = field
    if (fs.n == 0) return false
    val toT = length(cx - fx, cy - fy)
    for (k in 0 until fs.n) {
        val eR = fs.r[k]
        val de = length(fs.x[k] - fx, fs.y[k] - fy)
        if (de > toT + eR) continue
        val hr = eR * 0.8f
        val d = sqrt(org.starficz.combataitweaks.plan.Steer.segmentDist2(fs.x[k], fs.y[k], fx, fy, tx, ty))
        if (d >= hr) continue
        if (de - eR < toT - cr - cr) return true
        if (de <= toT && 1f - d / hr > 0.1f) return true
    }
    return false
}

/** Captured hulks of size ordinal >= [minOrd] within [maxD] of (x, y) and 15 deg of [facing] (the burn drives' hulk cones). */
internal fun VanillaSim.capturedHulksAhead(x: Float, y: Float, facing: Float, maxD: Float, minOrd: Int): Int {
    val fs = field
    var n = 0
    for (k in 0 until fs.n) {
        if (fs.ord[k] < minOrd) continue
        val dx = fs.x[k] - x; val dy = fs.y[k] - y
        val d = length(dx, dy)
        if (d > maxD || d < 1f) continue
        if (abs(shortestRotation(facing, angleOf(dx, dy))) <= 15f) n++
    }
    return n
}
