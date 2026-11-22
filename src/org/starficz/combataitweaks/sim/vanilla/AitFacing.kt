package org.starficz.combataitweaks.sim.vanilla

import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.VanillaSim.Agent
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.systems.WeaponClass

// Port of AI Tweaks v2.2.11 ship facing override (`ExtendedShipAI.controlFacing`, `ShipStats`, `WeaponGroups`,
// `WeaponGroup.shipAttackFacing`): chooses the weapon group facing the target and turns to maximize peak DPS on arc.

internal class AitWeaponGroup(
    val weapons: List<SimWeapon>,
    val defaultFacing: Float,
    val maxRange: Float,
    val peakDps: FloatArray = FloatArray(weapons.size) { effectivePeakDps(weapons[it]) },
)

private class AitFacingScratch {
    var arcFacing = FloatArray(32)
    var arcAngle = FloatArray(32)
    var arcHalfMinus = FloatArray(32)
    var arcDps = FloatArray(32)
    var boundFacing = FloatArray(64)
    var boundSrc = IntArray(64)
    var iFacing = 0f
    var iAngle = 0f

    fun ensureArcs(nArcs: Int) {
        if (arcFacing.size < nArcs) {
            arcFacing = FloatArray(nArcs)
            arcAngle = FloatArray(nArcs)
            arcHalfMinus = FloatArray(nArcs)
            arcDps = FloatArray(nArcs)
        }
        val nBounds = nArcs * 2
        if (boundFacing.size < nBounds) {
            boundFacing = FloatArray(nBounds)
            boundSrc = IntArray(nBounds)
        }
    }
}

private val aitFacingScratch = ThreadLocal.withInitial { AitFacingScratch() }

/** Overrides vanilla's [current] facing with AI Tweaks' `ExtendedShipAI.controlFacing` when enabled for [a]. */
internal fun VanillaSim.aitOverrideFacing(a: Agent, t: Agent, current: Float): Float {
    if (Tuning.aitFacing == 0f || a.down() || a.info?.aitShipAi != "ext" ||
        snap.aitSettings["aitweaks_use_vanilla_ai"] == "true") return current
    val f = aitAttackFacing(a, t)
    return if (f.isNaN()) current else f
}

/**
 * Computes AI Tweaks' desired attack facing for [a] against [t], or `Float.NaN` when [t] is beyond
 * `weaponGroup.maxRange * 1.75f * 1.75f` (matching `ExtendedShipAI.controlFacing` v2.2.11).
 */
internal fun VanillaSim.aitAttackFacing(a: Agent, t: Agent): Float {
    val groups = a.aitGroupsCache ?: snap.aitGroupsByShip.computeIfAbsent(a.id) { findAitGroups(a) }.also { a.aitGroupsCache = it }
    val dx = t.body.x - a.body.x
    val dy = t.body.y - a.body.y
    val directBearing = angleOf(dx, dy)
    val targetLocal = shortestRotation(a.body.facing, directBearing)
    val group = groups.minByOrNull { abs(shortestRotation(targetLocal, it.defaultFacing)) } ?: return Float.NaN
    if (group.maxRange * 1.75f * 1.75f < length(dx, dy)) return Float.NaN
    val accBase = a.shooter?.aimAccuracy?.takeIf { it > 0f } ?: 1.5f
    return computeAitGroupFacing(
        a.body.x, a.body.y, a.body.vx, a.body.vy, accBase,
        t.body.x, t.body.y, t.body.vx, t.body.vy, t.ship.collisionRadius, group,
    )
}

internal fun findAitGroups(a: Agent): List<AitWeaponGroup> {
    val all = (a.shooter?.weapons ?: emptyList()).filter { w ->
        w.group >= 0 && w.missile == null && w.weaponClass != WeaponClass.MISSILE && w.damage > 0f && w.sustainedDps > 0f
    }
    val attack = all.filter { it.hardpoint || !it.pd }.ifEmpty { all }
    if (attack.isEmpty()) return listOf(AitWeaponGroup(emptyList(), 0f, 0f))

    val cand = LinkedHashSet<Float>()
    for (w in attack) {
        val f = shortestRotation(0f, w.slotAngle)
        val half = min(360f, abs(w.arc)) * 0.5f
        when {
            w.hardpoint -> cand += f
            abs(f) < half -> cand += 0f
            180f - abs(f) < half -> {
                cand += shortestRotation(0f, f - half)
                cand += shortestRotation(0f, f + half)
            }
            else -> cand += shortestRotation(0f, f - half * (if (f >= 0f) 1f else -1f))
        }
    }

    val frontShield = a.def?.shield == ShieldKind.FRONT
    val frontLim = if (frontShield) max(20f, (a.def?.shieldArc ?: 0f) / 3f) else 360f
    val valid = ArrayList<Pair<Float, Float>>()
    var bestDps = -1f
    for (ang in cand) {
        if (frontShield && abs(ang) >= frontLim) continue
        var dps = 0f
        for (w in attack) if (inWeaponArc(w, ang)) {
            var d = w.sustainedDps
            if (w.kind == DamageKind.FRAGMENTATION) d *= 0.25f
            if (w.pd && !w.hardpoint) d *= 0.33f
            dps += d
        }
        val weighted = dps * (if (abs(ang) <= 80f) 1f else 0.66f)
        valid += ang to weighted
        if (weighted > bestDps) bestDps = weighted
    }
    if (valid.isEmpty() || bestDps < 0f) return listOf(AitWeaponGroup(emptyList(), 0f, 0f))

    val out = ArrayList<AitWeaponGroup>()
    for ((ang, wDps) in valid) {
        if (wDps < bestDps * 0.93f) continue
        val ws = attack.filter { inWeaponArc(it, ang) }
        val maxR = ws.maxOfOrNull { rangeFromShipCenter(it, ang) } ?: 0f
        out += AitWeaponGroup(ws, ang, maxR)
    }
    return out.ifEmpty { listOf(AitWeaponGroup(emptyList(), 0f, 0f)) }
}

private fun inWeaponArc(w: SimWeapon, localAngle: Float): Boolean =
    abs(shortestRotation(w.slotAngle, localAngle)) <= min(360f, abs(w.arc)) * 0.5f + 0.01f

private fun rangeFromShipCenter(w: SimWeapon, attackLocal: Float): Float {
    val rad = attackLocal * DEG_TO_RAD
    val vx = cos(rad); val vy = sin(rad)
    val px = -w.mountX; val py = -w.mountY
    val b = px * vx + py * vy
    val c = px * px + py * py - w.range * w.range
    val disc = b * b - c
    if (disc < 0f) return 0f
    val s = sqrt(disc)
    val x1 = -b + s
    val x2 = -b - s
    return when {
        x1 >= 0f && x2 >= 0f -> min(x1, x2)
        x1 >= 0f -> x1
        x2 >= 0f -> x2
        else -> 0f
    }
}

internal fun computeAitGroupFacing(
    sx: Float, sy: Float, svx: Float, svy: Float, accBase: Float,
    tx: Float, ty: Float, tvx: Float, tvy: Float, targetRadius: Float, group: AitWeaponGroup,
): Float {
    val direct = angleOf(tx - sx, ty - sy)
    val defaultFacing = normalizeAngle(direct - group.defaultFacing)
    val nw = group.weapons.size
    if (nw == 0) return defaultFacing

    val sc = aitFacingScratch.get()
    val nArcs = nw * 2 + 1
    sc.ensureArcs(nArcs)
    val aFacing = sc.arcFacing; val aAngle = sc.arcAngle; val aHalfMinus = sc.arcHalfMinus; val aDps = sc.arcDps
    val cosF = cos(defaultFacing * DEG_TO_RAD)
    val sinF = sin(defaultFacing * DEG_TO_RAD)
    val r = targetRadius * 0.7f
    val peaks = group.peakDps

    var ai = 0
    for (wi in 0 until nw) {
        val w = group.weapons[wi]
        val mx = sx + w.mountX * cosF - w.mountY * sinF
        val my = sy + w.mountX * sinF + w.mountY * cosF
        interceptArc(mx, my, svx, svy, tx, ty, tvx, tvy, r, w, accBase, sc)
        val wArcFacing = normalizeAngle(defaultFacing + w.slotAngle)
        val offsetFacing = normalizeAngle(sc.iFacing - wArcFacing)
        val wArc = min(360f, abs(w.arc))
        aFacing[ai] = offsetFacing; aAngle[ai] = wArc; aHalfMinus[ai] = wArc * 0.5f - 0.1f; aDps[ai] = 1f; ai++
        val ang2 = min(360f, sc.iAngle + wArc)
        aFacing[ai] = offsetFacing; aAngle[ai] = ang2; aHalfMinus[ai] = ang2 * 0.5f - 0.1f; aDps[ai] = peaks[wi]; ai++
    }
    val lastArc = ai
    aFacing[ai] = 180f; aAngle[ai] = 200f; aHalfMinus[ai] = 99.9f; aDps[ai] = -1e9f

    val nBounds = nArcs * 2
    val bFacing = sc.boundFacing; val bSrc = sc.boundSrc
    var bi = 0
    for (a in 0 until nArcs) {
        val h = aAngle[a] * 0.5f
        bFacing[bi] = normalizeAngle(aFacing[a] - h); bSrc[bi] = a; bi++
        bFacing[bi] = normalizeAngle(aFacing[a] + h); bSrc[bi] = -1; bi++
    }
    // Stable insertion sort preserves exact TimSort tie order with zero boxing
    for (p in 1 until nBounds) {
        val kf = bFacing[p]; val ks = bSrc[p]
        var q = p - 1
        while (q >= 0 && bFacing[q] > kf) {
            bFacing[q + 1] = bFacing[q]; bSrc[q + 1] = bSrc[q]; q--
        }
        bFacing[q + 1] = kf; bSrc[q + 1] = ks
    }

    var bestDps = -Float.MAX_VALUE
    var bestOffset = 0f
    for (i in 0 until nBounds) {
        val nextIdx = if (i + 1 < nBounds) i + 1 else 0
        var angle = bFacing[nextIdx] - bFacing[i]
        if (i + 1 >= nBounds) angle += 360f
        val facing = normalizeAngle(bFacing[i] + angle * 0.5f)
        val half = angle * 0.5f
        val sSrc = bSrc[i]
        var dSent = facing - 180f
        if (dSent < 0f) dSent = -dSent
        if (dSent > 180f) dSent = 360f - dSent
        if (sSrc == lastArc || dSent <= 99.9f + half) continue
        var dps = 0f
        for (a in 0 until lastArc) {
            var d = facing - aFacing[a]
            if (d < 0f) d = -d
            if (d > 180f) d = 360f - d
            if (a == sSrc || d <= aHalfMinus[a] + half) dps += aDps[a]
        }
        if (dps <= 0f) continue
        val subHalf = max(0f, angle - 2.5f) * 0.5f
        val worldFacing = normalizeAngle(defaultFacing + facing)
        val offset = arcDistanceTo(worldFacing, subHalf, defaultFacing)
        if (dps > bestDps || (dps == bestDps && abs(offset) < abs(bestOffset))) {
            bestDps = dps
            bestOffset = offset
        }
    }
    return if (bestDps > -Float.MAX_VALUE) normalizeAngle(defaultFacing - bestOffset) else defaultFacing
}

private fun interceptArc(
    mx: Float, my: Float, svx: Float, svy: Float,
    tx: Float, ty: Float, tvx: Float, tvy: Float, r: Float, w: SimWeapon, accBase: Float,
    sc: AitFacingScratch,
) {
    val px = tx - mx; val py = ty - my
    if (w.mode == FireMode.BEAM || w.mode == FireMode.BURST_BEAM) {
        val d2 = px * px + py * py
        val ang = if (r * r >= d2) 360f else 2f * atan(r / sqrt(d2 - r * r)) * RAD_TO_DEG
        sc.iFacing = angleOf(px, py); sc.iAngle = ang
        return
    }
    val acc = (accBase - w.accBonus).coerceAtLeast(1f)
    val speed = max(1f, w.speed * acc)
    val rvx = (tvx - svx) / speed
    val rvy = (tvy - svy) / speed
    val d = sqrt(px * px + py * py)
    if (d <= r || r <= 0f) {
        sc.iFacing = angleOf(px, py); sc.iAngle = 360f
        return
    }

    // Points of tangency to circle (px, py) with radius r from origin
    val r2 = r * r
    val hx = d - r2 / d
    val rad = max(0f, d * d - hx * hx - r2)
    val hy = sqrt(rad)
    val ux = px / d; val uy = py / d
    val a1 = projectileInterceptAngle(hx * ux - hy * uy, hx * uy + hy * ux, rvx, rvy)
    val a2 = projectileInterceptAngle(hx * ux + hy * uy, hx * uy - hy * ux, rvx, rvy)
    val span = shortestRotation(a1, a2)
    sc.iFacing = normalizeAngle(a1 + span * 0.5f); sc.iAngle = abs(span)
}

private fun projectileInterceptAngle(px: Float, py: Float, rvx: Float, rvy: Float): Float {
    val a = rvx * rvx + rvy * rvy - 1f
    val b = 2f * (px * rvx + py * rvy)
    val c = px * px + py * py
    var t = Float.NaN
    if (abs(a) < 1e-7f) {
        if (abs(b) > 1e-7f) {
            val x = -c / b
            if (x >= 0f) t = x
        }
    } else {
        val disc = b * b - 4f * a * c
        if (disc >= 0f) {
            val sd = sqrt(disc)
            val x1 = (-b + sd) / (2f * a)
            val x2 = (-b - sd) / (2f * a)
            t = when {
                x1 >= 0f && x2 >= 0f -> min(x1, x2)
                x1 >= 0f -> x1
                x2 >= 0f -> x2
                else -> Float.NaN
            }
        }
    }
    if (t.isNaN()) t = 1e7f
    return angleOf(px + rvx * t, py + rvy * t)
}

private fun arcDistanceTo(arcFacing: Float, halfAngle: Float, dir: Float): Float {
    if (abs(shortestRotation(arcFacing, dir)) <= halfAngle) return 0f
    val d1 = shortestRotation(arcFacing - halfAngle, dir)
    val d2 = shortestRotation(arcFacing + halfAngle, dir)
    return if (abs(d1) < abs(d2)) d1 else d2
}

private fun effectivePeakDps(w: SimWeapon): Float {
    val duration = 2f
    val burstDur: Float
    val cycleDur: Float
    val cycleDmg: Float
    var isBurst = false
    when (w.mode) {
        FireMode.BEAM -> {
            burstDur = 0f; cycleDur = 1f; cycleDmg = w.damage
        }
        FireMode.BURST_BEAM -> {
            isBurst = true
            val ramp = w.rampUp + w.rampDown
            val core = if (w.beamBurst > 0f) w.beamBurst else w.burstDuration
            burstDur = core + ramp
            cycleDur = core + max(0f, w.cooldown - w.rampDown)
            cycleDmg = w.damage * (core + ramp / 3f)
        }
        else -> {
            isBurst = w.burstSize > 1
            burstDur = max(0, w.burstSize - 1) * w.burstDelay
            cycleDur = w.chargeUp + burstDur + w.cooldown
            cycleDmg = w.damage * max(1, w.burstSize)
        }
    }
    val bursts = if (!isBurst || cycleDur <= duration) floor(duration / max(0.01f, cycleDur)).coerceAtLeast(1f)
        else (duration / max(0.01f, burstDur)).coerceAtMost(1f)
    var base = bursts * cycleDmg
    if (w.ammo >= 0) base *= 0.5f
    if (w.kind == DamageKind.FRAGMENTATION) base *= 0.25f
    if (w.mode == FireMode.BEAM || w.mode == FireMode.BURST_BEAM) base *= 2f
    return base
}
