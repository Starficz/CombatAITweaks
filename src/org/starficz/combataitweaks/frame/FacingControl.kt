package org.starficz.combataitweaks.frame

import com.fs.starfarer.api.combat.ShieldAPI
import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.combat.ShipCommand
import com.fs.starfarer.api.combat.WeaponAPI
import org.starficz.combataitweaks.capture.turretRates
import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.plan.Facing
import org.starficz.combataitweaks.plan.FacingShip
import org.starficz.combataitweaks.plan.STEER_STEPS
import org.starficz.combataitweaks.sim.model.DT

/**
 * CAT's facing for one live ship ([Tuning.catFacing], [Facing]: the scorer the sim's CAT ships run too). Re-chosen at
 * the steering's cadence ([STEER_STEPS], as the sim), held as an offset from the target's bearing in between. It owns
 * the turn the way [Drive] owns the thrust: vanilla's maneuver gave its turn commands in its AI pass this frame; the
 * one we want is given and the other blocked (a block drops vanilla's queued one; the engine keeps one command of each
 * type), so CAT's controller, vanilla's own facing controller rule ([Facing.turnCommand]), is the last writer.
 * Main thread only.
 */
class FacingControl(private val ship: ShipAPI) {
    private var s = FacingShip(0, 0)
    private var nextChoice = -1f
    /** For the trace: the heading it turned to this frame (NaN: vanilla's facing). */
    var heading = Float.NaN
        private set

    /** Turns [ship] toward its CAT facing on [target] this frame; [view] gives the enemies whose fire reaches it. */
    fun turn(now: Float, target: ShipAPI, view: FrameView) {
        val choose = now >= nextChoice || s.forTarget != target.hashCode()
        val h = if (!choose) Facing.held(s, ship.location.x, ship.location.y, target.location.x, target.location.y)
        else {
            nextChoice = now + STEER_STEPS * DT
            fill(view)
            Facing.choose(s, ship.location.x, ship.location.y, ship.velocity.x, ship.velocity.y, ship.facing,
                target.hashCode(), target.location.x, target.location.y, target.velocity.x, target.velocity.y,
                target.collisionRadius)
        }
        heading = h
        if (h.isNaN() || s.n == 0) { heading = Float.NaN; return }
        turnTo(h)
    }

    /** Commands this frame's turn toward [h] (degrees) and records [heading] for the trace. */
    fun turnTo(h: Float) {
        heading = h
        if (h.isNaN()) return
        when (Facing.turnCommand(ship.facing, ship.angularVelocity, ship.turnDeceleration, h)) {
            1 -> { ship.giveCommand(ShipCommand.TURN_LEFT, null, 0); ship.blockCommandForOneFrame(ShipCommand.TURN_RIGHT) }
            -1 -> { ship.giveCommand(ShipCommand.TURN_RIGHT, null, 0); ship.blockCommandForOneFrame(ShipCommand.TURN_LEFT) }
            else -> { ship.blockCommandForOneFrame(ShipCommand.TURN_LEFT); ship.blockCommandForOneFrame(ShipCommand.TURN_RIGHT) }
        }
    }

    /** Vanilla has the facing this frame: no CAT heading. */
    fun release() { heading = Float.NaN }

    /**
     * The goal controller's facing inputs ([org.starficz.combataitweaks.plan.GoalFacing]): refreshed from [view] when
     * [refresh] (its choice's cadence), else as they are (the held choice reads only its offset).
     */
    fun goalShip(view: FrameView, refresh: Boolean): FacingShip {
        if (refresh) fill(view)
        return s
    }

    /** The ship's aimable non-PD weapons (as the capture reads them), shield, turning, and the fire reaching it. */
    private fun fill(view: FrameView) {
        val ws = ship.allWeapons
        if (s.slot.size < ws.size || s.threatBearing.size < view.ships.size) {
            val keep = s
            s = FacingShip(ws.size, maxOf(16, view.ships.size))
            s.offset = keep.offset; s.forTarget = keep.forTarget; s.mode = keep.mode
        }
        s.clearWeapons()
        for (w in ws) {
            if (w.isDecorative || w.slot.isDecorative || w.slot.isSystemSlot || w.isPermanentlyDisabled) continue
            if ((w.hasAIHint(WeaponAPI.AIHints.PD) || w.hasAIHint(WeaponAPI.AIHints.PD_ONLY)) &&
                !w.hasAIHint(WeaponAPI.AIHints.PD_ALSO) && !w.hasAIHint(WeaponAPI.AIHints.STRIKE)) continue
            // guided missiles fly to the target whatever the facing (the capture's noAim)
            if (w.type == WeaponAPI.WeaponType.MISSILE && w.hasAIHint(WeaponAPI.AIHints.DO_NOT_AIM)) continue
            if (w.usesAmmo() && w.ammo <= 0 && w.ammoPerSecond <= 0f) continue
            val dps = w.derivedStats?.sustainedDps ?: 0f
            s.addWeapon(w.arcFacing, w.arc, dps, if (w.isBeam) 0f else w.projectileSpeed, ship.turretRates(w).first, w.range)
        }
        val sh: ShieldAPI? = ship.shield
        s.frontShield = sh != null && sh.type == ShieldAPI.ShieldType.FRONT
        s.shieldArc = sh?.arc ?: 0f
        s.shieldOffset = 0f
        s.radius = ship.collisionRadius
        s.maxTurnRate = ship.maxTurnRate
        s.turnAccel = ship.turnAcceleration
        s.clearThreats()
        if (!s.frontShield) return
        val x = ship.location.x; val y = ship.location.y
        for (k in view.ships.indices) {
            val e = view.ships[k]
            if (e.owner == ship.owner || e.owner !in 0..1) continue
            val dps = view.dpsOf(k)
            if (dps <= 0f) continue
            // the retreat field's reach: gun reach + its radius; + ours
            val reach = view.view.reach[k] + ship.collisionRadius
            val dx = e.location.x - x; val dy = e.location.y - y
            if (dx * dx + dy * dy > reach * reach) continue
            s.addThreat(Math.toDegrees(kotlin.math.atan2(dy, dx).toDouble()).toFloat(), dps)
        }
    }
}
