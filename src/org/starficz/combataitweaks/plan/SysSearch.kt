package org.starficz.combataitweaks.plan

// Pure: no game API. Active counterfactual search for CAT-controlled directional mobility systems (plan §14, Search.verify):
// generates candidate t = 0 actions, packs non-coupled candidates into a small batch of verify sims, and judges each
// candidate against the published base plan over its locally coupled cluster.

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import org.starficz.combataitweaks.config.SystemTuning
import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.sim.DEG_TO_RAD
import org.starficz.combataitweaks.sim.VanillaSim
import org.starficz.combataitweaks.sim.angleOf
import org.starficz.combataitweaks.sim.length
import org.starficz.combataitweaks.sim.model.HullClass
import org.starficz.combataitweaks.sim.model.SimShip
import org.starficz.combataitweaks.sim.model.Snapshot
import org.starficz.combataitweaks.sim.model.SysFlags
import org.starficz.combataitweaks.sim.model.SystemInfo
import org.starficz.combataitweaks.sim.motion.Pursuit
import org.starficz.combataitweaks.sim.motion.RetreatField
import org.starficz.combataitweaks.sim.shortestRotation
import org.starficz.combataitweaks.sim.systems.MobilityKind
import org.starficz.combataitweaks.sim.systems.isDisplacer
import org.starficz.combataitweaks.sim.systems.isTeleporter
import org.starficz.combataitweaks.sim.systems.mobilityDashSpeed
import org.starficz.combataitweaks.sim.systems.mobilityKind

/** One candidate `t = 0` mobility-system action packed into a `Search.verify` counterfactual sim. */
data class SysCand(
    val id: String,
    val order: SysOrder,
    val priority: Int,
    val kind: CatMobilityKind,
    val free: Boolean,
    val fullCharges: Boolean,
    val isAbort: Boolean = false,
)

/** Outcome of comparing a counterfactual mobility-system sim against `base`. */
enum class SysVerdict(val kept: Boolean) {
    TROUBLE(false),
    WORSE(false),
    MARGIN(false),
    KEPT_SURVIVE(true),
    KEPT_STOP(true),
    KEPT_NET(true),
    KEPT_TRADE(true),
    KEPT_TRANSIT(true),
    KEPT_ABORT(true),
}

object SysSearch {
    /** Maps a system spec to its CAT-controlled mobility kind, or null if not controlled by CAT mobility search. */
    fun controlledKind(info: SystemInfo?): CatMobilityKind? {
        if (info == null) return null
        val mob = mobilityKind(info)
        if (mob != null) return when (mob) {
            MobilityKind.JETS -> CatMobilityKind.JETS
            MobilityKind.PLASMA_JETS -> CatMobilityKind.PLASMA_JETS
            MobilityKind.MICROBURN -> CatMobilityKind.MICROBURN
            MobilityKind.BURN -> CatMobilityKind.BURN
        }
        return if (isDisplacer(info) && !isTeleporter(info)) CatMobilityKind.DISPLACER else null
    }

    /** Builds a `t = 0` [SteerView] mirroring `VanillaSim.CatSteering.beginStep` / `FrameView`. */
    fun buildSnapView(
        snap: Snapshot,
        byId: Map<String, SimShip>,
        retreating: Set<String>,
        targets: Map<String, String>,
    ): Pair<SteerView, Map<String, Int>> {
        val view = SteerView(max(16, snap.ships.size + snap.obstacles.size))
        view.halfW = snap.mapHalfW
        view.halfH = snap.mapHalfH
        val idx = HashMap<String, Int>(snap.ships.size)
        val live = ArrayList<SimShip>(snap.ships.size)
        for (s in snap.ships) {
            if (s.isFighter || s.isModule || s.owner !in 0..1) continue
            val k = view.add(s.x, s.y, s.vx, s.vy, s.collisionRadius, s.owner)
            view.facing[k] = s.facing
            idx[s.id] = k
            live += s
        }
        val defs = snap.fullInputs().defenses
        for (s in live) {
            val k = idx[s.id]!!
            val tgtId = if (s.id in snap.cat) targets[s.id] else (s.maneuverTargetId ?: s.shipTargetId)
            view.target[k] = tgtId?.let { idx[it] } ?: -1
            val isRet = s.id in retreating || (s.id !in snap.cat && snap.vanilla[s.id]?.flags?.contains("BACK_OFF") == true)
            view.retreating[k] = isRet
            val d = defs[s.id]
            val cover = !isRet && d?.isVenting != true && (d?.overloadLeft ?: 0f) <= 0f
            view.field(
                k,
                s.gunReach + s.collisionRadius,
                RetreatField.weight(s.hullClass),
                RetreatField.closing(s.maxSpeed, s.system, Tuning.retreatBufferSeconds),
                cover,
                s.hullLevel,
                s.explosionRadius,
            )
        }
        for (ob in snap.obstacles) view.add(ob.x, ob.y, ob.vx, ob.vy, ob.radius, SteerView.OBSTACLE)
        return view to idx
    }

    /** Generates prioritized mobility candidates and packs non-coupled ones into up to [maxSims] counterfactual sims. */
    fun picks(
        snap: Snapshot,
        byId: Map<String, SimShip>,
        chosen: Map<String, Branch>,
        retreating: Set<String>,
        unsaveable: Set<String>,
        lastPlanSim: Map<String, VanillaSim.Result>?,
        targets: Map<String, String>,
        carriedSys: Map<String, SysOrder>,
        coupled: Map<String, Set<String>>,
        lastTested: MutableMap<String, Long>,
        clock: () -> Long,
        maxSims: Int,
        margin: Margin? = null,
    ): List<List<SysCand>> {
        if (maxSims <= 0) return emptyList()
        if (snap.cat.none { controlledKind(byId[it]?.system) != null }) return emptyList()
        val defs = snap.fullInputs().defenses
        val (view, idx) = buildSnapView(snap, byId, retreating, targets)
        val out = FloatArray(3)
        val cands = ArrayList<SysCand>()
        for (id in snap.cat.sorted()) {
            val ship = byId[id] ?: continue
            val sys = ship.system ?: continue
            val kind = controlledKind(sys) ?: continue
            val d = defs[id] ?: continue
            if (d.isVenting || d.overloadLeft > 0f || chosen[id] == Branch.VENT) continue
            val selfV = idx[id] ?: continue
            val isRetreating = id in retreating
            val inTrouble = id in unsaveable ||
                (lastPlanSim != null && Judge.trouble(id, lastPlanSim, Tuning.tradeRatio, Tuning.tradeSlack, margin) >= 0f)
            if (id in carriedSys) {
                cands += SysCand(id, SysOrder(SysAction.HOLD, snap.time), priority = 0, kind, free = true, fullCharges = false, isAbort = true)
                continue
            }
            if (kind == CatMobilityKind.BURN && sys.state in 1..2) {
                cands += SysCand(id, SysOrder(SysAction.STOP, snap.time), priority = 0, kind, free = true, fullCharges = false)
                continue
            }
            if (sys.state != 0) continue
            val usesCharges = sys.maxCharges in 1..1000
            if (usesCharges && sys.charges <= 0) continue
            if (sys.fluxPerUse > 0f && d.flux + sys.fluxPerUse > d.maxFlux) continue
            val tgtV = (targets[id]?.let { idx[it] } ?: -1).let { if (it >= 0) it else closestEnemy(view, selfV) }
            val tgtShip = if (tgtV >= 0) liveTargetShip(snap, byId, idx, tgtV) else null
            val tgtDef = tgtShip?.let { defs[it.id] }
            val tgtDown = tgtDef != null && (tgtDef.isVenting || tgtDef.overloadLeft > 0f)
            if (usesCharges && sys.maxCharges > 1 && sys.charges <= 1 && !isRetreating && !inTrouble && !tgtDown) continue
            val range = Pursuit.approachDistance(ship, tgtShip?.collisionRadius ?: 0f)
            val mode = if (isRetreating) SteerMode.RETREAT else SteerMode.ADVANCE
            Steer.velocity(view, selfV, mode, tgtV, range, ship.maxSpeed, out)
            val fullCharges = !usesCharges || sys.charges >= sys.maxCharges
            val free = (kind == CatMobilityKind.JETS || kind == CatMobilityKind.PLASMA_JETS) &&
                sys.fluxPerUse <= 0f && sys.fluxPerSecond <= 0f && !usesCharges
            addCandidatesForShip(
                snap.time, ship, sys, kind, view, selfV, out[0], out[1],
                isRetreating, inTrouble, free, fullCharges, cands,
            )
        }
        return pack(cands, coupled, lastTested, clock, maxSims)
    }

    private fun addCandidatesForShip(
        time: Float,
        ship: SimShip,
        sys: SystemInfo,
        kind: CatMobilityKind,
        view: SteerView,
        selfV: Int,
        dvx: Float,
        dvy: Float,
        retreating: Boolean,
        inTrouble: Boolean,
        free: Boolean,
        fullCharges: Boolean,
        out: MutableList<SysCand>,
    ) {
        val prioUrgent = if (retreating || inTrouble) 1 else 2
        when (kind) {
            CatMobilityKind.DISPLACER -> {
                val dist = sys.range.takeIf { it > 0f } ?: sys.burstPotential
                if (dist <= 1f) return
                val curSpeed = length(ship.vx, ship.vy)
                val moveDir = if (curSpeed > 5f) angleOf(ship.vx, ship.vy) else ship.facing
                val mr = moveDir * DEG_TO_RAD
                val ex = ship.x + cos(mr) * dist
                val ey = ship.y + sin(mr) * dist
                if (CatMobility.displacerDestOk(view, selfV, ex, ey)) {
                    out += SysCand(ship.id, SysOrder(SysAction.USE, time), prioUrgent, kind, free = false, fullCharges = fullCharges)
                }
            }
            CatMobilityKind.MICROBURN, CatMobilityKind.BURN -> {
                val mobKind = if (kind == CatMobilityKind.BURN) MobilityKind.BURN else MobilityKind.MICROBURN
                val dashSpeed = mobilityDashSpeed(sys, mobKind, ship.maxSpeed)
                val baseBurst = if (kind == CatMobilityKind.MICROBURN) {
                    sys.burstPotential.takeIf { it > 0f } ?: (0.5f * sys.inTime * dashSpeed + max(0.5f, sys.activeDur) * dashSpeed)
                } else {
                    sys.burstPotential
                }
                val look = CatMobility.burstLook(kind, sys.inTime, sys.activeDur, dashSpeed, baseBurst)
                if (look <= 1f) return
                val desSpeed = length(dvx, dvy)
                if (desSpeed < 0.35f * ship.maxSpeed) return
                val desDir = angleOf(dvx, dvy)
                val turnAllowed = !sys.flag(SysFlags.NO_TURN, kind == CatMobilityKind.BURN && sys.id != "combat_burn")
                val alignLim = CatMobility.alignLimit(kind, turnAllowed, retreating)
                val off = abs(shortestRotation(ship.facing, desDir))
                if (off <= alignLim) {
                    val fr = ship.facing * DEG_TO_RAD
                    if (CatMobility.dashClear(view, selfV, cos(fr), sin(fr), look)) {
                        out += SysCand(ship.id, SysOrder(SysAction.USE, time), prioUrgent, kind, free = false, fullCharges = fullCharges)
                    }
                } else if (retreating || inTrouble || SystemTuning.sysAdvanceTurnBurn != 0f) {
                    val dr = desDir * DEG_TO_RAD
                    if (CatMobility.dashClear(view, selfV, cos(dr), sin(dr), look)) {
                        out += SysCand(ship.id, SysOrder(SysAction.TURN_AND_BURN, time, desDir), if (retreating || inTrouble) 1 else 3, kind, free = false, fullCharges = fullCharges)
                    }
                }
            }
            CatMobilityKind.JETS, CatMobilityKind.PLASMA_JETS -> {
                val prio = when {
                    retreating || inTrouble -> 2
                    !free -> 3
                    else -> 4
                }
                out += SysCand(ship.id, SysOrder(SysAction.USE, time), prio, kind, free = free, fullCharges = fullCharges)
            }
        }
    }

    private fun pack(
        cands: List<SysCand>,
        coupled: Map<String, Set<String>>,
        lastTested: MutableMap<String, Long>,
        clock: () -> Long,
        maxSims: Int,
    ): List<List<SysCand>> {
        if (cands.isEmpty()) return emptyList()
        val sorted = cands.sortedWith(
            compareBy<SysCand>({ it.priority }, { lastTested[it.id] ?: -1L }, { it.id }, { it.order.action.ordinal }),
        )
        val packs = ArrayList<ArrayList<SysCand>>(maxSims)
        for (c in sorted) {
            val nbr = coupled[c.id] ?: emptySet()
            val pack = packs.firstOrNull { p -> p.none { it.id == c.id || it.id in nbr } }
                ?: if (packs.size < maxSims) ArrayList<SysCand>().also { packs += it } else null
            if (pack != null) {
                pack += c
                lastTested[c.id] = clock()
            }
        }
        return packs
    }

    /** Judges counterfactual candidate [cand] vs the published `base` plan over its locally coupled cluster. */
    fun verdict(
        cand: SysCand,
        baseTrouble: Float,
        candTrouble: Float,
        baseDead: Boolean,
        candDead: Boolean,
        alliesOk: Boolean,
        baseNet: Double,
        candNet: Double,
        baseTrade: Double,
        candTrade: Double,
        scale: Float,
        transitDelta: Float,
    ): SysVerdict {
        if (cand.isAbort) {
            if (candTrouble < 0f && baseTrouble >= 0f && alliesOk) return SysVerdict.KEPT_ABORT
            if (candTrouble >= 0f && baseTrouble < 0f) return SysVerdict.TROUBLE
            return if (alliesOk && candNet > baseNet) SysVerdict.KEPT_ABORT else SysVerdict.WORSE
        }
        if (baseTrouble >= 0f) {
            if (!alliesOk) return SysVerdict.TROUBLE
            if (candTrouble < 0f && candNet >= baseNet - tieBand(scale)) return SysVerdict.KEPT_SURVIVE
            if (baseDead && !candDead) return SysVerdict.KEPT_SURVIVE
            if (candNet > baseNet + netMargin(scale)) return SysVerdict.KEPT_SURVIVE
            return SysVerdict.WORSE
        }
        if (cand.order.action == SysAction.STOP) {
            if (candTrouble >= 0f || !alliesOk) return SysVerdict.TROUBLE
            val band = tieBand(scale)
            if (candNet > baseNet + band) return SysVerdict.KEPT_STOP
            if (candNet >= baseNet - band && (fluxTie(baseNet, candNet, baseTrade, candTrade, scale, true) == true || candNet > baseNet)) {
                return SysVerdict.KEPT_STOP
            }
            return SysVerdict.WORSE
        }
        if (candTrouble >= 0f || !alliesOk) return SysVerdict.TROUBLE
        val req = if (cand.free) 0f else netMargin(scale) * SystemTuning.sysSpendMarginMult
        if (candNet > baseNet + req) return SysVerdict.KEPT_NET
        if (cand.free && fluxTie(baseNet, candNet, baseTrade, candTrade, scale, true) == true) return SysVerdict.KEPT_TRADE
        if ((cand.free || cand.kind == CatMobilityKind.BURN || cand.fullCharges) &&
            scale <= Tuning.switchMinGain && candNet >= baseNet - tieBand(scale) &&
            transitDelta >= SystemTuning.sysTransitGain
        ) {
            return SysVerdict.KEPT_TRANSIT
        }
        return SysVerdict.MARGIN
    }

    private fun closestEnemy(view: SteerView, self: Int): Int {
        val myOwner = view.owner[self]
        val sx = view.x[self]; val sy = view.y[self]
        var best = -1; var bestD = Float.MAX_VALUE
        for (k in 0 until view.n) {
            if (view.owner[k] == myOwner || view.owner[k] !in 0..1) continue
            val d = hypot(view.x[k] - sx, view.y[k] - sy) - view.r[k]
            if (d < bestD) { bestD = d; best = k }
        }
        return best
    }

    private fun liveTargetShip(snap: Snapshot, byId: Map<String, SimShip>, idx: Map<String, Int>, v: Int): SimShip? {
        for (s in snap.ships) if (idx[s.id] == v) return byId[s.id]
        return null
    }
}
