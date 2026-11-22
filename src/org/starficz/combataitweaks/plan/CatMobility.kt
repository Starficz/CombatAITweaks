package org.starficz.combataitweaks.plan

// Pure: no game API. Shared 1:1 between FrameAI (live game) and VanillaSim (planner sims) so CAT owns directional
// mobility ship systems (Maneuvering/Plasma Jets, Plasma Burn/Microburn, Burn Drive/Combat Burn, Phase Skimmer/Displacer)
// using CAT's actual steering, target, retreat state, and 1-charge retreat reserve instead of vanilla's shadow maneuver.

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import org.starficz.combataitweaks.config.SystemTuning
import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.sim.DEG_TO_RAD
import org.starficz.combataitweaks.sim.angleOf
import org.starficz.combataitweaks.sim.length
import org.starficz.combataitweaks.sim.shortestRotation

enum class CatMobilityKind { JETS, PLASMA_JETS, MICROBURN, BURN, DISPLACER }

enum class CatMobilityAction { HOLD, USE }

/** Mutable, caller-reused snapshot of the ship and system state read by [CatMobility.decide]. */
class CatMobilityInput {
    var mode: SteerMode = SteerMode.ADVANCE
    var range: Float = 0f
    var desVx: Float = 0f
    var desVy: Float = 0f

    var facing: Float = 0f
    var angVel: Float = 0f
    var curMaxSpeed: Float = 0f
    var maxTurnRate: Float = 0f

    var flux: Float = 0f
    var maxFlux: Float = 1f
    var hasShield: Boolean = false
    var shieldUp: Boolean = false
    var down: Boolean = false
    var threatened: Boolean = false
    var targetDown: Boolean = false

    var kind: CatMobilityKind = CatMobilityKind.JETS
    var on: Boolean = false
    var ready: Boolean = false
    var charges: Int = Int.MAX_VALUE
    var maxCharges: Int = Int.MAX_VALUE
    var fluxPerUse: Float = 0f
    var fluxPerSecond: Float = 0f

    var inTime: Float = 0f
    var activeDur: Float = 0f
    var outTime: Float = 0f
    var dashSpeed: Float = 0f
    var burstDist: Float = 0f
    var turnAllowed: Boolean = true
    var noShield: Boolean = false
}

object CatMobility {
    fun decide(view: SteerView, self: Int, target: Int, input: CatMobilityInput): CatMobilityAction = when (input.kind) {
        CatMobilityKind.JETS, CatMobilityKind.PLASMA_JETS -> decideJets(view, self, target, input)
        CatMobilityKind.MICROBURN -> decideMicroburn(view, self, target, input)
        CatMobilityKind.BURN -> decideBurn(view, self, target, input)
        CatMobilityKind.DISPLACER -> decideDisplacer(view, self, target, input)
    }

    private fun decideJets(view: SteerView, self: Int, target: Int, input: CatMobilityInput): CatMobilityAction {
        if (!input.ready || input.down) return CatMobilityAction.HOLD
        val fluxCost = input.fluxPerUse > 0f || input.fluxPerSecond > 0f
        if (fluxCost && input.flux + input.fluxPerUse / max(1f, input.maxFlux) > SystemTuning.mobJetsMaxFlux) {
            return CatMobilityAction.HOLD
        }
        val desSpeed = length(input.desVx, input.desVy)
        if (input.mode == SteerMode.RETREAT) {
            return if (desSpeed > 0.25f * input.curMaxSpeed) CatMobilityAction.USE else CatMobilityAction.HOLD
        }
        if (!fluxCost && desSpeed >= 0.5f * input.curMaxSpeed) return CatMobilityAction.USE
        if (target >= 0) {
            val dx = view.x[target] - view.x[self]
            val dy = view.y[target] - view.y[self]
            val dist = length(dx, dy)
            if (dist > input.range + SystemTuning.mobJetsClosePad && desSpeed > 0.5f * input.curMaxSpeed) {
                return CatMobilityAction.USE
            }
            if (abs(shortestRotation(input.facing, angleOf(dx, dy))) > SystemTuning.mobJetsTurnDeg) {
                return CatMobilityAction.USE
            }
        }
        if (desSpeed > 0.5f * input.curMaxSpeed) {
            val dv = length(input.desVx - view.vx[self], input.desVy - view.vy[self])
            val curSpeed = length(view.vx[self], view.vy[self])
            val refDir = if (curSpeed > 5f) angleOf(view.vx[self], view.vy[self]) else input.facing
            val velDiff = abs(shortestRotation(refDir, angleOf(input.desVx, input.desVy)))
            if (dv > SystemTuning.mobJetsDvFrac * input.curMaxSpeed || velDiff > SystemTuning.mobJetsTurnDeg) {
                return CatMobilityAction.USE
            }
        }
        return CatMobilityAction.HOLD
    }

    private fun decideMicroburn(view: SteerView, self: Int, target: Int, input: CatMobilityInput): CatMobilityAction {
        if (!input.ready || input.down || input.burstDist <= 1f) return CatMobilityAction.HOLD
        if (input.fluxPerUse > 0f && input.flux + input.fluxPerUse / max(1f, input.maxFlux) > SystemTuning.mobBurnMaxFlux) {
            return CatMobilityAction.HOLD
        }
        val desSpeed = length(input.desVx, input.desVy)
        if (desSpeed < 0.5f * input.curMaxSpeed) return CatMobilityAction.HOLD
        val alignLimit = if (input.mode == SteerMode.RETREAT) SystemTuning.mobMicroRetreatAlignDeg else SystemTuning.mobMicroAlignDeg
        if (abs(shortestRotation(input.facing, angleOf(input.desVx, input.desVy))) > alignLimit) return CatMobilityAction.HOLD
        val fr = input.facing * DEG_TO_RAD
        val fx = cos(fr); val fy = sin(fr)
        if (!dashClear(view, self, fx, fy, input.burstDist)) return CatMobilityAction.HOLD
        val sx = view.x[self]; val sy = view.y[self]
        val ex = sx + fx * input.burstDist; val ey = sy + fy * input.burstDist
        if (input.mode == SteerMode.RETREAT) {
            val dNow = retreatDanger(view, self, sx, sy)
            val dEnd = retreatDanger(view, self, ex, ey)
            val use = (dNow > 0f && dEnd < dNow) ||
                (dEnd <= 0f && (input.charges >= input.maxCharges || input.maxCharges <= 1))
            return if (use) CatMobilityAction.USE else CatMobilityAction.HOLD
        }
        if (target < 0) return CatMobilityAction.HOLD
        val tx = view.x[target]; val ty = view.y[target]
        val curDist = length(tx - sx, ty - sy)
        val endDist = length(tx - ex, ty - ey)
        val minDist = max(view.r[self] + view.r[target] + Tuning.steerMargin, input.range * SystemTuning.mobMicroMinRangeFrac)
        if (endDist < minDist && curDist <= input.range + input.burstDist * 0.5f) return CatMobilityAction.HOLD
        if (otherEnemyDanger(view, self, target, ex, ey) >
            otherEnemyDanger(view, self, target, sx, sy) + SystemTuning.mobMicroCrossfireSlack
        ) return CatMobilityAction.HOLD
        val reserveOk = input.charges >= 2 || input.maxCharges <= 1 || input.targetDown ||
            (input.flux < 0.35f && curDist > input.range + input.burstDist)
        return if (reserveOk) CatMobilityAction.USE else CatMobilityAction.HOLD
    }

    private fun decideBurn(view: SteerView, self: Int, target: Int, input: CatMobilityInput): CatMobilityAction =
        if (input.on) decideBurnStop(view, self, target, input) else decideBurnStart(view, self, target, input)

    internal fun alignLimit(kind: CatMobilityKind, turnAllowed: Boolean, retreating: Boolean): Float = when (kind) {
        CatMobilityKind.MICROBURN -> if (retreating) SystemTuning.mobMicroRetreatAlignDeg else SystemTuning.mobMicroAlignDeg
        CatMobilityKind.BURN -> if (turnAllowed) SystemTuning.mobCombatBurnAlignDeg else SystemTuning.mobBurnAlignDeg
        else -> 180f
    }

    internal fun burstLook(kind: CatMobilityKind, inTime: Float, activeDur: Float, dashSpeed: Float, burstDist: Float): Float =
        when (kind) {
            CatMobilityKind.BURN -> {
                val activeWin = if (activeDur > 0f) min(activeDur, 2f) else 2f
                max(burstDist, 0.5f * inTime * dashSpeed + activeWin * dashSpeed)
            }
            CatMobilityKind.MICROBURN -> burstDist
            else -> burstDist
        }

    internal fun decideBurnStop(view: SteerView, self: Int, target: Int, input: CatMobilityInput): CatMobilityAction {
        val desSpeed = length(input.desVx, input.desVy)
        if (desSpeed < 0.25f * input.curMaxSpeed) return CatMobilityAction.USE
        val stopDeg = SystemTuning.mobBurnStopDeg + (if (input.turnAllowed) 15f else 0f)
        if (abs(shortestRotation(input.facing, angleOf(input.desVx, input.desVy))) > stopDeg) return CatMobilityAction.USE
        val sx = view.x[self]; val sy = view.y[self]
        val curSpeed = length(view.vx[self], view.vy[self])
        val brakeDist = 0.5f * input.outTime * curSpeed
        if (input.mode == SteerMode.ADVANCE && target >= 0) {
            if (length(view.x[target] - sx, view.y[target] - sy) <= input.range + brakeDist) return CatMobilityAction.USE
        }
        val fr = input.facing * DEG_TO_RAD
        val fx = cos(fr); val fy = sin(fr)
        val stopLook = max(view.r[self] + 150f, curSpeed * (input.outTime + 0.5f))
        if (!dashClear(view, self, fx, fy, stopLook)) return CatMobilityAction.USE
        if (input.noShield && input.hasShield && input.threatened) {
            if (input.mode == SteerMode.ADVANCE) {
                val closeTarget = target >= 0 && length(view.x[target] - sx, view.y[target] - sy) <= input.range + 250f
                if (inAnyEnemyReach(view, self, sx, sy) || closeTarget) return CatMobilityAction.USE
            } else if (retreatDanger(view, self, sx, sy) <= 0f) {
                return CatMobilityAction.USE
            }
        }
        return CatMobilityAction.HOLD
    }

    private fun decideBurnStart(view: SteerView, self: Int, target: Int, input: CatMobilityInput): CatMobilityAction {
        if (!input.ready || input.down) return CatMobilityAction.HOLD
        if (input.fluxPerUse > 0f && input.flux + input.fluxPerUse / max(1f, input.maxFlux) > SystemTuning.mobBurnMaxFlux) {
            return CatMobilityAction.HOLD
        }
        val desSpeed = length(input.desVx, input.desVy)
        if (desSpeed < 0.6f * input.curMaxSpeed) return CatMobilityAction.HOLD
        val alignDeg = if (input.turnAllowed) SystemTuning.mobCombatBurnAlignDeg else SystemTuning.mobBurnAlignDeg
        if (abs(shortestRotation(input.facing, angleOf(input.desVx, input.desVy))) > alignDeg) return CatMobilityAction.HOLD
        if (!input.turnAllowed && abs(input.angVel) > max(10f, input.maxTurnRate * 0.5f)) return CatMobilityAction.HOLD
        val activeWindow = if (input.activeDur > 0f) min(input.activeDur, 2f) else 2f
        val look = max(input.burstDist, 0.5f * input.inTime * input.dashSpeed + activeWindow * input.dashSpeed)
        if (look <= 1f) return CatMobilityAction.HOLD
        val fr = input.facing * DEG_TO_RAD
        val fx = cos(fr); val fy = sin(fr)
        if (!dashClear(view, self, fx, fy, look)) return CatMobilityAction.HOLD
        val sx = view.x[self]; val sy = view.y[self]
        if (input.mode == SteerMode.ADVANCE) {
            if (target < 0) return CatMobilityAction.HOLD
            val dist = length(view.x[target] - sx, view.y[target] - sy)
            val minGap = max(SystemTuning.mobBurnMinGap, 0.5f * (input.inTime + input.outTime) * input.dashSpeed)
            if (dist <= input.range + minGap) return CatMobilityAction.HOLD
            if (input.noShield && input.hasShield && (input.threatened || inAnyEnemyReach(view, self, sx, sy))) {
                return CatMobilityAction.HOLD
            }
            return CatMobilityAction.USE
        }
        val ex = sx + fx * look; val ey = sy + fy * look
        if (retreatDanger(view, self, ex, ey) >= retreatDanger(view, self, sx, sy)) return CatMobilityAction.HOLD
        if (input.noShield && input.hasShield && input.threatened && input.flux < SystemTuning.mobBurnRetreatShieldFlux) {
            return CatMobilityAction.HOLD
        }
        return CatMobilityAction.USE
    }

    private fun decideDisplacer(view: SteerView, self: Int, target: Int, input: CatMobilityInput): CatMobilityAction {
        if (!input.ready || input.down || input.burstDist <= 1f) return CatMobilityAction.HOLD
        if (input.fluxPerUse > 0f && input.flux + input.fluxPerUse / max(1f, input.maxFlux) > SystemTuning.mobBurnMaxFlux) {
            return CatMobilityAction.HOLD
        }
        val vx = view.vx[self]; val vy = view.vy[self]
        val curSpeed = length(vx, vy)
        val moveDir = if (curSpeed > 5f) angleOf(vx, vy) else input.facing
        val mr = moveDir * DEG_TO_RAD
        val sx = view.x[self]; val sy = view.y[self]
        val ex = sx + cos(mr) * input.burstDist
        val ey = sy + sin(mr) * input.burstDist
        if (!displacerDestOk(view, self, ex, ey)) return CatMobilityAction.HOLD
        val dNow = retreatDanger(view, self, sx, sy)
        val dEnd = retreatDanger(view, self, ex, ey)
        if (input.threatened && (input.flux > SystemTuning.mobDispEmergencyFlux || (input.hasShield && !input.shieldUp)) && dEnd <= dNow) {
            return CatMobilityAction.USE
        }
        val desSpeed = length(input.desVx, input.desVy)
        if (input.mode == SteerMode.RETREAT) {
            if (desSpeed < 0.35f * input.curMaxSpeed) return CatMobilityAction.HOLD
            if (abs(shortestRotation(moveDir, angleOf(input.desVx, input.desVy))) > SystemTuning.mobDispRetreatAlignDeg) {
                return CatMobilityAction.HOLD
            }
            val use = (dNow > 0f && dEnd < dNow) ||
                (dEnd <= 0f && (input.charges >= input.maxCharges || input.maxCharges <= 1))
            return if (use) CatMobilityAction.USE else CatMobilityAction.HOLD
        }
        if (target < 0 || desSpeed < 0.5f * input.curMaxSpeed || input.flux > SystemTuning.mobDispAdvanceMaxFlux) {
            return CatMobilityAction.HOLD
        }
        if (abs(shortestRotation(moveDir, angleOf(input.desVx, input.desVy))) > SystemTuning.mobDispAlignDeg) {
            return CatMobilityAction.HOLD
        }
        val tx = view.x[target]; val ty = view.y[target]
        val curDist = length(tx - sx, ty - sy)
        val endDist = length(tx - ex, ty - ey)
        val minDist = max(view.r[self] + view.r[target] + Tuning.steerMargin, input.range * SystemTuning.mobMicroMinRangeFrac)
        if (endDist < minDist && curDist <= input.range + input.burstDist * 0.7f) return CatMobilityAction.HOLD
        if (otherEnemyDanger(view, self, target, ex, ey) >
            otherEnemyDanger(view, self, target, sx, sy) + SystemTuning.mobMicroCrossfireSlack
        ) return CatMobilityAction.HOLD
        return if (input.charges >= 2 || input.maxCharges <= 1 || input.targetDown) CatMobilityAction.USE else CatMobilityAction.HOLD
    }

    private fun pushesEdge(view: SteerView, self: Int, sx: Float, sy: Float, ex: Float, ey: Float): Boolean {
        if (view.halfW <= 0f || view.halfH <= 0f) return false
        if (Steer.edgePit(view, self, ex, ey) > max(0f, Steer.edgePit(view, self, sx, sy))) return true
        val pushX = abs(ex) > view.halfW - Tuning.edgeMargin && abs(ex) > abs(sx)
        val pushY = abs(ey) > view.halfH - Tuning.edgeMargin && abs(ey) > abs(sy)
        return pushX || pushY
    }

    internal fun dashClear(view: SteerView, self: Int, ux: Float, uy: Float, dist: Float): Boolean {
        val sx = view.x[self]; val sy = view.y[self]
        if (pushesEdge(view, self, sx, sy, sx + ux * dist, sy + uy * dist)) return false
        val myOwner = view.owner[self]
        val selfR = view.r[self]
        val myWeight = view.weight[self]
        val pad = SystemTuning.mobPad
        for (k in 0 until view.n) {
            if (k == self) continue
            val ox = view.x[k] - sx; val oy = view.y[k] - sy
            val oOwner = view.owner[k]
            val otherR = view.r[k]
            val along = ox * ux + oy * uy
            if (along > 0f && along <= dist + otherR) {
                val perp = abs(ox * uy - oy * ux)
                val block = when {
                    oOwner == SteerView.OBSTACLE -> true
                    oOwner == myOwner -> view.weight[k] >= myWeight || view.retreating[k]
                    oOwner in 0..1 -> true
                    else -> false
                }
                if (block && perp < selfR + otherR + pad) return false
            }
            if (oOwner != myOwner && oOwner in 0..1 && view.hullLevel[k] < 0.33f && view.explosion[k] > 0f) {
                val boomR = selfR + otherR + view.explosion[k]
                val ca = along.coerceIn(0f, dist)
                val dx = sx + ux * ca - view.x[k]
                val dy = sy + uy * ca - view.y[k]
                if (dx * dx + dy * dy < boomR * boomR) return false
            }
        }
        return true
    }

    internal fun displacerDestOk(view: SteerView, self: Int, ex: Float, ey: Float): Boolean {
        val sx = view.x[self]; val sy = view.y[self]
        if (pushesEdge(view, self, sx, sy, ex, ey)) return false
        val myOwner = view.owner[self]
        val selfR = view.r[self]
        val pad = SystemTuning.mobPad
        val allyLine = SystemTuning.mobDispAllyLineRange
        for (k in 0 until view.n) {
            if (k == self) continue
            val dx = ex - view.x[k]; val dy = ey - view.y[k]
            val d2 = dx * dx + dy * dy
            val clearR = selfR + view.r[k] + pad
            if (d2 < clearR * clearR) return false
            val oFacing = view.facing[k]
            if (view.owner[k] == myOwner && !oFacing.isNaN()) {
                val lineR = selfR + view.r[k] + allyLine
                if (d2 < lineR * lineR && abs(shortestRotation(oFacing, angleOf(dx, dy))) <= 15f) return false
            }
        }
        return true
    }

    private fun retreatDanger(view: SteerView, self: Int, px: Float, py: Float): Float =
        enemyDanger(view, self, -1, px, py)

    private fun otherEnemyDanger(view: SteerView, self: Int, target: Int, px: Float, py: Float): Float =
        enemyDanger(view, self, target, px, py) / max(1f, view.weight[self])

    private fun enemyDanger(view: SteerView, self: Int, skip: Int, px: Float, py: Float): Float {
        val myOwner = view.owner[self]
        val selfR = view.r[self]
        var sum = 0f
        for (k in 0 until view.n) {
            if (k == skip) continue
            val w = view.weight[k]
            if (w <= 0f || view.owner[k] == myOwner || view.owner[k] !in 0..1) continue
            val reach = view.reach[k] + view.closing[k] + selfR
            val d = length(px - view.x[k], py - view.y[k])
            if (d < reach) sum += ((reach - d) / max(1f, reach)) * w
        }
        return sum
    }

    private fun inAnyEnemyReach(view: SteerView, self: Int, px: Float, py: Float): Boolean {
        val myOwner = view.owner[self]
        val selfR = view.r[self]
        for (k in 0 until view.n) {
            if (view.weight[k] <= 0f || view.owner[k] == myOwner || view.owner[k] !in 0..1) continue
            val reach = view.reach[k] + selfR
            val dx = px - view.x[k]; val dy = py - view.y[k]
            if (dx * dx + dy * dy < reach * reach) return true
        }
        return false
    }
}
