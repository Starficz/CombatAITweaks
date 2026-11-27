package org.starficz.combataitweaks.frame

import org.starficz.combataitweaks.CatDevHooks
import com.fs.starfarer.api.combat.CombatEngineAPI
import com.fs.starfarer.api.combat.DamageType
import com.fs.starfarer.api.combat.ShieldAPI.ShieldType
import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.combat.ShipSystemAPI
import com.fs.starfarer.api.combat.ShipSystemAPI.SystemState
import com.fs.starfarer.api.combat.WeaponAPI
import com.fs.starfarer.api.combat.ShipCommand
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags
import com.fs.starfarer.api.combat.ShipAIConfig
import com.fs.starfarer.combat.ai.BasicShipAI
import com.fs.starfarer.combat.entities.Ship
import org.starficz.combataitweaks.capture.SystemAiType
import org.starficz.combataitweaks.capture.SystemEffects
import org.starficz.combataitweaks.capture.toKind
import org.starficz.combataitweaks.sim.model.NEVER
import org.starficz.combataitweaks.config.GoalTuning
import org.starficz.combataitweaks.config.SystemTuning
import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.plan.CatShield
import org.starficz.combataitweaks.plan.Judge
import org.starficz.combataitweaks.plan.Steer
import org.starficz.combataitweaks.plan.SteerMode
import org.starficz.combataitweaks.plan.SteerView
import org.starficz.combataitweaks.plan.VentThreat
import org.starficz.combataitweaks.planner.Orders
import org.starficz.combataitweaks.planner.Planner
import org.starficz.combataitweaks.plan.*
import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.motion.*

/**
 * Checks that what the frame AI commanded is what happened (docs/v3-design.md §9.4, principle 8). Each frame the frame
 * AI says what it wants; the next frame, before it acts again, [check] compares that with the ship's state.
 * Main thread only.
 */
class ControlAudit {
    /** Shield wanted on (true) or off (false) after this frame; null: the frame AI doesn't own the shield this frame. */
    var wantShield: Boolean? = null
    /** Frames the shield was owned, and of those, frames it was found otherwise (not overloaded or venting). */
    var shieldFrames = 0
        private set
    var shieldBad = 0
        private set

    fun check(ship: ShipAPI) {
        val want = wantShield ?: return
        wantShield = null
        val shield = ship.shield ?: return
        if (ship.fluxTracker.isOverloadedOrVenting) return
        shieldFrames++
        if (want != shield.isOn) shieldBad++
    }

    /** For the trace: `s<frames>/<bad>`. */
    fun trace(): String = "s$shieldFrames/$shieldBad"
}

/**
 * v3's ship AI: vanilla's own [BasicShipAI], extended. Each frame it runs all of vanilla ([BasicShipAI.advance]), then
 * the frame AI ([FrameAI.afterVanilla]) overrides the controls v3 owns. Commands are only dropped (blocked) and
 * processed later in the frame, in Ship.advance (0.98.5a-RC4 decompiled CombatEngine.advanceInner, Ship.advance), so
 * blocking vanilla's command here and giving ours makes v3 the last writer.
 *
 * A subclass, not a wrapper: BasicShipAI.advance does nothing but throw unless the ship's AI is the instance itself.
 */
class V3ShipAI(ship: ShipAPI, config: ShipAIConfig, val frame: FrameAI) : BasicShipAI(ship as Ship, config) {
    override fun advance(amount: Float) {
        frame.beforeVanilla()
        // vanilla's target pick takes the override (BasicShipAI.java:811, :917, RC4) and clears it after: set every frame
        if (Tuning.catTargetOverride != 0f) frame.catTarget()?.let { setTargetOverride(it) }
        super.advance(amount)
        frame.afterVanilla()
    }
}

/**
 * v3's frame AI (docs/v3-design.md §9), run by [V3ShipAI] after vanilla's AI each frame: the shield, the ship's
 * movement (the shared steering) and venting, by the planner's newest orders.
 */
/** [FrameAI.threatKind]: no fire seen. */
private const val NO_THREAT = '-'

class FrameAI(val ship: ShipAPI) {
    val audit = ControlAudit()
    private val out = FloatArray(3)
    /** For the trace: what it flew this frame (`A` advance on its target, `-` left to vanilla) and the desired velocity. */
    var traceMove: String = "-"
        private set

    /** Game time of its last run, to tell when the game replaced the AI (the planner's log counts those). */
    var lastRun = -1f
        private set

    /**
     * The planner's target for this ship, for vanilla's AI to face and fire on ([Tuning.catTargetOverride]); null: no
     * fresh orders, the player flies it, or the target is gone (vanilla keeps its own).
     */
    fun catTarget(): ShipAPI? {
        if (!ship.isAlive || ship.isHulk || ship.isRetreating) return null
        val engine = com.fs.starfarer.api.Global.getCombatEngine() ?: return null
        if (engine.isUIAutopilotOn && engine.playerShip === ship) return null
        val orders = Planner.existing(engine)?.orders() ?: return null
        val now = engine.getTotalElapsedTime(false)
        if (now - orders.snapTime > Tuning.maxOrderAge) return null
        val id = orders.target[ship.id] ?: return null
        val view = FrameView.of(engine, now)
        val t = view.index(id) ?: return null
        return view.ships[t].takeIf { it.isAlive && !it.isHulk && it.owner != ship.owner }
    }

    /** Before vanilla's AI: last frame's commands have been processed, so the audit compares now. */
    fun beforeVanilla() {
        if (CatDevHooks.tracing) audit.check(ship)
        traceMove = "-"
        facing.release()
    }

    /** CAT's facing ([Tuning.catFacing]): the turn while it advances on its target. */
    val facing = FacingControl(ship)

    fun afterVanilla() {
        if (!ship.isAlive || ship.isHulk) return
        if (ship.isRetreating) { retreatingNow = true; return }
        val engine = com.fs.starfarer.api.Global.getCombatEngine() ?: return
        // isUIAutopilotOn is true while the PLAYER flies (vanilla returns !autopilot): leave the player's ship alone
        if (engine.isUIAutopilotOn && engine.playerShip === ship) return
        lastRun = engine.getTotalElapsedTime(false)
        traceVent = ""
        goalNow = if (GoalTuning.goalController != 0f && lastRun >= GoalTuning.goalFrom) TacticalGoal.fromTuning() else null
        shields(engine)
        move(engine)
        vent(engine)
        goalNow?.let { fireHolds(it, lastRun) }
    }

    /**
     * The goal it flies this frame (the goal controller, #3, docs/oracle-design.md §4.10; GoalTuning.goalController:
     * the parity test's goal); null: CAT's steering, CAT's shield rule, everything fires.
     */
    private var goalNow: TacticalGoal? = null
    /** Game time the goal's facing is chosen again (between: held as an offset from the target's bearing). */
    private var goalFaceAt = -1f

    /**
     * The goal's fire discipline ([FireHold], §4.3): each held weapon starts no shot this frame. The flag is read and
     * cleared by the weapon's own advance, which runs after the ship AIs in the frame (CombatEngine: "Advancing entity
     * AI", then "Advancing entities", Ship.advance, WeaponGroup.advanceAuto, beam / projectile weapon advance; RC4
     * translation of obfuscated code), so setting it here holds this frame's fire whatever autofire or the ship AI
     * chose. Vanilla's own use: LidarArrayStats (api/impl/combat). PD weapons and those that use no flux keep firing.
     * The held set is judged every steering step (0.25 s, as the sim) and on a new stance, held between.
     */
    private fun fireHolds(goal: TacticalGoal, now: Float) {
        if (goal.fire == TacticalGoal.FIRE_ALL || !ship.isAlive || ship.isHulk) return
        val ws = ship.allWeapons
        if (now >= fireAt || fireMode != goal.fire || fireMask.size != ws.size) {
            fireAt = now + STEER_STEPS * DT; fireMode = goal.fire
            if (fireMask.size != ws.size) fireMask = BooleanArray(ws.size)
            for (k in ws.indices) {
                val w = ws[k]
                if (w.isDecorative || w.slot.isDecorative || w.slot.isSystemSlot || w.type == WeaponAPI.WeaponType.SYSTEM) { fireMask[k] = false; continue }
                // the capture's PD flag (DamageCapture: PD or PD_ONLY, not PD_ALSO or STRIKE)
                val pd = (w.hasAIHint(WeaponAPI.AIHints.PD) || w.hasAIHint(WeaponAPI.AIHints.PD_ONLY)) &&
                    !w.hasAIHint(WeaponAPI.AIHints.PD_ALSO) && !w.hasAIHint(WeaponAPI.AIHints.STRIKE)
                val flux = w.fluxCostToFire
                val eff = goal.fire != TacticalGoal.FIRE_EFFICIENT || pd || flux <= 0f || efficientNow(w)
                fireMask[k] = FireHold.held(goal.fire, pd, flux, eff)
            }
        }
        for (k in ws.indices) if (fireMask[k]) ws[k].setForceNoFireOneFrame(true)
    }
    /** [fireHolds]' held weapons (by [ShipAPI.getAllWeapons] index), the stance they were judged for, and when next. */
    private var fireMask = BooleanArray(0)
    private var fireMode = -1
    private var fireAt = -1f

    /**
     * [w] efficient on its current target (its autofire pick, AutofireAIPlugin.getTargetShip through
     * ShipAPI.getWeaponGroupFor / WeaponGroupAPI.getAutofirePlugin; else the ship's target), as the sim's
     * CatSteering.efficientNow judges it ([FireHold.efficient]):
     * - the shield takes it: on (ShieldAPI.isOn), the ship inside its arc (ShieldAPI.isWithinArc), the target not
     *   overloaded or venting (FluxTrackerAPI.isOverloadedOrVenting);
     * - the target's shield flux per point of [w]'s damage: DamageType.getShieldMult (KINETIC 2, HIGH_EXPLOSIVE 0.5,
     *   FRAGMENTATION 0.25, ENERGY 1: api/combat/DamageType.java) x its MutableShipStats kinetic / highExplosive /
     *   fragmentation / energy ShieldDamageTakenMult x projectile / beam / missile ShieldDamageTakenMult x
     *   shieldDamageTakenMult x ShieldAPI.getFluxPerPointOfDamage (the stats the capture reads, DamageCapture, and the
     *   sim applies, Defense.shieldFluxOf);
     * - [w]'s own cost: WeaponSpecAPI.getDerivedStats().getFluxPerDam() (the capture's specFluxPerDam);
     * - ShipAPI.isPhased.
     */
    private fun efficientNow(w: WeaponAPI): Boolean {
        val t = ship.getWeaponGroupFor(w)?.getAutofirePlugin(w)?.targetShip ?: ship.shipTarget ?: return true
        val fpd = runCatching { w.spec.derivedStats.fluxPerDam }.getOrNull() ?: -1f
        val sh = t.shield
        val takes = sh != null && sh.isOn && !t.fluxTracker.isOverloadedOrVenting && sh.isWithinArc(ship.location)
        val st = t.mutableStats
        val type = w.damageType ?: DamageType.ENERGY
        val kindMult = when (type) {
            DamageType.KINETIC -> st.kineticShieldDamageTakenMult.modifiedValue
            DamageType.HIGH_EXPLOSIVE -> st.highExplosiveShieldDamageTakenMult.modifiedValue
            DamageType.FRAGMENTATION -> st.fragmentationShieldDamageTakenMult.modifiedValue
            DamageType.ENERGY -> st.energyShieldDamageTakenMult.modifiedValue
            else -> 1f
        }
        val del = when {
            w.isBeam -> st.beamShieldDamageTakenMult.modifiedValue
            w.type == WeaponAPI.WeaponType.MISSILE -> st.missileShieldDamageTakenMult.modifiedValue
            else -> st.projectileShieldDamageTakenMult.modifiedValue
        }
        val sf = type.shieldMult * kindMult * del * st.shieldDamageTakenMult.modifiedValue * (sh?.fluxPerPointOfDamage ?: 1f)
        return FireHold.efficient(fpd, t.isPhased, takes, sf)
    }

    /**
     * For the trace: `V` vented this frame, `v` an approved vent vetoed by an instant threat, `G` a greedy vent, `g` a
     * greedy vent vetoed by missiles / fighters ([ventThreat]), `B` a bleed branch holding the shield down
     * ([bleeding]); else empty. The letters accumulate within a frame ("BG": a bleed, then a greedy vent): the vent
     * flags used to overwrite the shield pass's B, so a trace undercounted bleeds.
     */
    var traceVent: String = ""
        private set

    /** Appends to [traceVent] while a dev listener reads it ([CatDevHooks.tracing]). */
    private fun traceVent(code: String) { if (CatDevHooks.tracing) traceVent += code }

    /**
     * For the trace: the shield rule's toggles since the last ship record ([shields]), one letter each, the record
     * clears it ([takeTraceShield]): a raise by `p` predicted fire, `s` a shot passing, `b` a beam on it, `m` a hostile
     * missile near, `f` a hostile flare near; `d` a drop. Measurement only (the shield agent, 2026-11-20: real CAT
     * shields cycle ~2.7x the sim's; this says what raises them).
     */
    private val traceShield = StringBuilder()

    /** The shield toggles since the last call ([traceShield]), then cleared. */
    fun takeTraceShield(): String = traceShield.toString().also { traceShield.setLength(0) }

    /**
     * M3 (docs/v3-design.md §8, §9.3): v3 owns venting. Vanilla's vent command is always dropped; the ship vents only
     * on a vent the planner tested on a snapshot under [Tuning.maxVentAge] old, and only if nothing it can see now reaches
     * it during the vent plus the shield's raise ([threatened]). A greedy vent ([Orders.ventGreedy]) has its own,
     * narrower veto ([ventThreat]). [Tuning.ventVetoes] 0 drops both vetoes (an A/B switch).
     */
    private fun vent(engine: CombatEngineAPI) {
        if (shouldVent(engine)) {
            ship.giveCommand(ShipCommand.VENT_FLUX, null, 0)
            if (CatDevHooks.tracing && "G" !in traceVent) traceVent += "V"   // "G": a greedy vent
        } else {
            // a block drops every queued command of its type (ours too), so it's only set when not venting
            ship.blockCommandForOneFrame(ShipCommand.VENT_FLUX)
        }
    }

    private fun shouldVent(engine: CombatEngineAPI): Boolean {
        val ft = ship.fluxTracker
        // nothing worth venting: the planner's and the sim's gate too (Tuning.noFlux; n63: half the normal vents were
        // under 5 % flux, ~0.28 s of shield down and silent guns each)
        if (ft.isOverloadedOrVenting || ft.currFlux < Tuning.noFlux * ft.maxFlux) return false
        // a ship without a vent rate (Safety Overrides) can't vent: the engine would ignore the command
        // (FluxTracker.ventFlux returns while getVentRate() <= 0; the capture's ventRate, SimDefense.canVent)
        val stats = ship.mutableStats
        if (stats.fluxDissipation.modifiedValue * 2f * stats.ventRateMult.modifiedValue <= 0f) return false
        val orders = Planner.existing(engine)?.orders() ?: return false
        if (engine.getTotalElapsedTime(false) - orders.snapTime > Tuning.maxVentAge) return false
        // greedy vent: the sim found venting now loses less than holding the shield, fire and
        // all; the threat veto would block every one of them
        if (ship.id in orders.ventGreedy) {
            // greedy vents keep no full threat veto (in contact it would block them all), but not into missiles and
            // fighters that would put a sizeable hit on the armor during the vent (n59: hoplon annihilator rockets
            // landed on venting ships for 4k each, the sim having none of it; agents/greedy59). n60's veto (any
            // missile or fighter in reach) blocked all but one greedy vent; now only what heads for the ship counts
            if (Tuning.ventVetoes != 0f && ventThreat(engine, ft.timeToVent + (ship.shield?.unfoldTime ?: 0f) + Tuning.vetoMargin)) { traceVent("g"); return false }
            traceVent("G"); return true
        }
        if (ship.id !in orders.ventOk) return false
        val window = ft.timeToVent + (ship.shield?.unfoldTime ?: 0f) + Tuning.vetoMargin
        if (Tuning.ventVetoes != 0f && threatened(engine, window)) { traceVent("v"); return false }
        return true
    }

    /**
     * Instant threats to a vent (§9.3): a hostile beam on the ship; a hostile missile that could reach it within
     * [window] at its top speed; a hostile shot whose straight path passes within the ship's radius (+ margin) within
     * [window].
     */
    /**
     * Shots not fired yet (§9.3), from the planner: its sim of this snapshot has fire landing on this ship between now
     * and [window] seconds from now ([Orders.incoming], counted from the snapshot's age). No fresh orders: false.
     */
    private fun predictedFire(engine: CombatEngineAPI, window: Float): Boolean {
        val orders = Planner.existing(engine)?.orders() ?: return false
        val age = engine.getTotalElapsedTime(false) - orders.snapTime
        if (age > Tuning.maxOrderAge) return false
        val bins = orders.incoming[ship.id] ?: return false
        return CatShield.binsAny(bins, age, window, Orders.INCOMING_BIN)
    }

    /**
     * The greedy vent's veto ([VentThreat]): the armor-hit damage hostile missiles heading for the ship (guided at it,
     * or unguided on a path through it, within their remaining flight time) and fighters targeting it (loaded strike
     * payload + guns) would put on it within [window], over [VentThreat.threshold] of its armor rating / max hull.
     */
    private fun ventThreat(engine: CombatEngineAPI, window: Float): Boolean {
        val sx = ship.location.x; val sy = ship.location.y
        val svx = ship.velocity.x; val svy = ship.velocity.y
        val r = ship.collisionRadius + Tuning.threatPad
        val limit = VentThreat.threshold(ship.armorGrid?.armorRating ?: 0f, ship.maxHitpoints)
        var sum = 0f
        for (m in engine.missiles) {
            if (m.owner == ship.owner || m.owner !in 0..1 || m.isFading || m.isFlare || m.didDamage() || m.isExpired) continue
            val target = ((m.unwrappedMissileAI ?: m.missileAI) as? com.fs.starfarer.api.combat.GuidedMissileAI)?.target
            val horizon = VentThreat.horizon(window, m.flightTime, m.maxFlightTime)
            if (!VentThreat.missileLands(m.location.x - sx, m.location.y - sy, m.velocity.x - svx, m.velocity.y - svy,
                    m.maxSpeed, horizon, r, target === ship, target != null && target !== ship)) continue
            sum += VentThreat.missileDamage(m.damageAmount, (m.damageType ?: DamageType.ENERGY).toKind())
            if (sum > limit) return true
        }
        for (f in engine.ships) {
            if (!f.isFighter || f.owner == ship.owner || f.owner !in 0..1 || !f.isAlive || f.isHulk) continue
            // FighterAI sets a fighter's ship target to what it attacks (FighterAI.java:590, a formation's leader target :384)
            if (f.shipTarget !== ship || f.wing?.isReturning(f) == true) continue
            var range = 0f
            for (w in f.allWeapons) if (!w.isDecorative && w.range > range) range = w.range
            val dist = kotlin.math.hypot(f.location.x - sx, f.location.y - sy)
            if (!VentThreat.fighterInReach(dist, r, f.maxSpeed, window, range)) continue
            for (w in f.allWeapons) {
                if (w.isDecorative) continue
                val kind = (w.damage?.type ?: DamageType.ENERGY).toKind()
                if (w.usesAmmo()) {
                    // its strike payload; anti-fighter and PD munitions (talon swarmers, fragbombs) go elsewhere
                    if (w.hasAIHint(WeaponAPI.AIHints.ANTI_FTR) || w.hasAIHint(WeaponAPI.AIHints.PD) ||
                        w.hasAIHint(WeaponAPI.AIHints.PD_ONLY)) continue
                    sum += VentThreat.payloadDamage(w.ammo, w.damage?.damage ?: 0f, kind)
                } else {
                    sum += VentThreat.gunDamage(w.derivedStats?.dps ?: 0f, kind, window)
                }
            }
            if (sum > limit) return true
        }
        return false
    }

    private fun threatened(engine: CombatEngineAPI, window: Float): Boolean = threatKind(engine, window) != NO_THREAT

    /**
     * The fire [threatened] sees, by kind (the trace's letters, [traceShield]): `b` a hostile beam on the ship, `m` a
     * hostile missile near (`f` a flare), `s` a shot passing within its radius + [Tuning.threatPad]; [NO_THREAT] none.
     */
    private fun threatKind(engine: CombatEngineAPI, window: Float, pad: Float = Tuning.threatPad): Char {
        val sx = ship.location.x; val sy = ship.location.y
        val r = ship.collisionRadius + pad
        for (b in engine.beams) if (b.damageTarget === ship && (b.source?.owner ?: ship.owner) != ship.owner) return 'b'
        for (p in engine.projectiles) {
            if (p.owner == ship.owner || p.owner !in 0..1 || p.isFading || p.didDamage() || p.isExpired) continue
            val dx = p.location.x - sx; val dy = p.location.y - sy
            if (p is com.fs.starfarer.api.combat.MissileAPI) {
                if (CatShield.missileNear(dx, dy, p.maxSpeed, window, r)) return if (p.isFlare) 'f' else 'm'
                continue
            }
            if (CatShield.shotPasses(dx, dy, p.velocity.x - ship.velocity.x, p.velocity.y - ship.velocity.y, window, r)) return 's'
        }
        return NO_THREAT
    }

    /**
     * M1 (docs/v3-design.md §9.1): advance on the planner's target with the shared steering ([Steer]), on this frame's
     * positions. No orders yet, or older than [Tuning.maxOrderAge]: vanilla flies it.
     */
    private fun move(engine: CombatEngineAPI) {
        val now = engine.getTotalElapsedTime(false)
        val orders = Planner.existing(engine)?.orders()
        if (orders == null || now - orders.snapTime > Tuning.maxOrderAge) {
            blockMobilityOnStale(now, orders)
            sentUseLastFrame = false
            return
        }
        val view = FrameView.of(engine, now)
        val self = view.index(ship.id) ?: run { sentUseLastFrame = false; return }
        goalNow?.let { moveGoal(engine, orders, view, self, now, it); return }
        var t = orders.target[ship.id]?.let { view.index(it) } ?: -1
        if (t < 0) t = view.closestEnemy(self)
        if (t < 0) { sentUseLastFrame = false; return }
        val range = orders.range[ship.id] ?: run { sentUseLastFrame = false; return }
        // §8: retreat once the latest safe retreat time is within the buffer (or nothing saves it); nothing sticks
        val retreatIn = (orders.retreatAt[ship.id] ?: NEVER).let { if (it >= NEVER) NEVER else it - now }
        val retreat = ship.id in orders.unsaveable || retreatIn < Tuning.retreatBuffer
        val mode = if (retreat) SteerMode.RETREAT else SteerMode.ADVANCE
        retreatingNow = retreat
        view.view.retreating[self] = retreat
        view.view.target[self] = t
        control(view.view, self, retreat, t, range, now)
        val tgt = view.ships[t]
        ship.shipTarget = tgt
        Drive.toward(ship, out[0], out[1])
        val turningForBurn = when {
            SystemTuning.catMobility >= 2f -> mobilitySearch(engine, orders, view, self, t, tgt, mode, range, out[0], out[1])
            SystemTuning.catMobility >= 1f -> { mobility(engine, view, self, t, tgt, mode, range, out[0], out[1]); false }
            else -> { sentUseLastFrame = false; false }
        }
        // the facing: CAT's while it advances with catFacing on (unless turning for a burn), else vanilla's
        if (!turningForBurn && Tuning.catFacing != 0f && !retreat) facing.turn(now, tgt, view)
        // the steering's inputs and output, for the trace: target, its hold range and distance, the desired velocity
        val dist = kotlin.math.hypot(tgt.location.x - ship.location.x, tgt.location.y - ship.location.y)
        pursuitFlags(Steer.pursuing(!retreat, dist, view.view.reach[self], tgt.collisionRadius))
        if (!CatDevHooks.tracing) return
        val sysOrd = orders.sysOrder[ship.id]
        val sysTag = if (sysOrd != null && sysOrd.action != SysAction.HOLD) {
            if (sysOrd.action == SysAction.TURN_AND_BURN && !sysOrd.heading.isNaN()) " sys=t%.0f".format(sysOrd.heading)
            else " sys=" + sysOrd.action.code
        } else ""
        traceMove = (if (retreat) "R" else "A") + " " + (if (retreatIn >= NEVER) "inf" else "%.1f".format(retreatIn)) +
            " " + "@%s r%.0f d%.0f v%.0f,%.0f".format(tgt.id.take(8), range, dist, out[0], out[1]) +
            " " + (orders.search[ship.id] ?: "") + sysTag +
            // CAT's facing this frame (catFacing): the heading it turns to; absent while vanilla has the facing
            if (facing.heading.isNaN()) "" else " h%.0f".format(facing.heading)
    }

    // the controller seam (docs/v4-design.md §8.1): the same one the sim's CAT steering calls
    private val ctlIn = org.starficz.combataitweaks.plan.ControlInput()
    private val ctlOut = org.starficz.combataitweaks.plan.ControlCommands()
    private val controller = org.starficz.combataitweaks.plan.Controllers.inGame(org.starficz.combataitweaks.plan.CatSteerController)

    /** The desired velocity and facing into [out] by the controller (#1: CAT's [Steer] on the frame's view). */
    private fun control(v: SteerView, self: Int, retreat: Boolean, t: Int, range: Float, now: Float) {
        val ci = ctlIn
        ci.view = v; ci.self = self; ci.range = range; ci.maxSpeed = ship.maxSpeed; ci.time = now
        ci.intent.target = t
        ci.intent.stance = if (retreat) org.starficz.combataitweaks.plan.ControlIntent.BACK else org.starficz.combataitweaks.plan.ControlIntent.PRESS
        controller.control(ci, ctlOut)
        out[0] = ctlOut.vx; out[1] = ctlOut.vy; out[2] = ctlOut.heading
    }

    /**
     * [move] under a goal ([goalNow]): the goal controller flies it on the frame's view (the same call the sim's CAT
     * steering makes), at the goal's target (GoalTuning.goalTestTarget: the closest enemy, the sim's default pick, or
     * the planner's); the goal's band says whether it retreats; the mobility system and pursuit flags as [move] at its
     * approach range; the facing the goal's (a facing mode), else as [move].
     */
    private fun moveGoal(engine: CombatEngineAPI, orders: Orders, view: FrameView, self: Int, now: Float, goal: TacticalGoal) {
        var t = if (GoalTuning.goalTestTarget != 0f) view.closestEnemy(self) else orders.target[ship.id]?.let { view.index(it) } ?: -1
        if (t < 0) t = view.closestEnemy(self)
        if (t < 0) { sentUseLastFrame = false; return }
        val tgt = view.ships[t]
        val approach = orders.simShips[ship.id]?.let { org.starficz.combataitweaks.sim.motion.Pursuit.approachDistance(it, tgt.collisionRadius) }
            ?: orders.range[ship.id] ?: run { sentUseLastFrame = false; return }
        val retreat = GoalController.retreats(goal.band)
        val mode = if (retreat) SteerMode.RETREAT else SteerMode.ADVANCE
        retreatingNow = retreat
        view.view.retreating[self] = retreat
        view.view.target[self] = t
        val ci = ctlIn
        ci.view = view.view; ci.self = self; ci.range = approach; ci.maxSpeed = ship.maxSpeed; ci.time = now
        ci.intent.target = t
        ci.intent.stance = if (retreat) org.starficz.combataitweaks.plan.ControlIntent.BACK else org.starficz.combataitweaks.plan.ControlIntent.PRESS
        goal.applyTo(ci.intent)
        ci.approach = approach
        // the flank's ally when the goal names one (else the controller takes the nearest on the target, as the sim)
        ci.intent.ally = goal.ally?.let { view.index(it) } ?: -1
        ci.targetKey = tgt.hashCode()
        val choose = now >= goalFaceAt
        if (choose) goalFaceAt = now + STEER_STEPS * DT
        ci.chooseFacing = choose
        ci.facingShip = if (goal.face != TacticalGoal.FACE_HOST) facing.goalShip(view, choose) else null
        GoalController.control(ci, ctlOut)
        out[0] = ctlOut.vx; out[1] = ctlOut.vy; out[2] = ctlOut.heading
        ship.shipTarget = tgt
        Drive.toward(ship, out[0], out[1])
        val turningForBurn = when {
            SystemTuning.catMobility >= 2f -> mobilitySearch(engine, orders, view, self, t, tgt, mode, approach, out[0], out[1])
            SystemTuning.catMobility >= 1f -> { mobility(engine, view, self, t, tgt, mode, approach, out[0], out[1]); false }
            else -> { sentUseLastFrame = false; false }
        }
        if (!turningForBurn) {
            if (!ctlOut.facing.isNaN()) facing.turnTo(ctlOut.facing)
            else if (Tuning.catFacing != 0f && !retreat) facing.turn(now, tgt, view)
        }
        val dist = kotlin.math.hypot(tgt.location.x - ship.location.x, tgt.location.y - ship.location.y)
        pursuitFlags(Steer.pursuing(!retreat, dist, view.view.reach[self], tgt.collisionRadius))
        if (!CatDevHooks.tracing) return
        traceMove = (if (retreat) "R" else "A") + " goal " + goal.code + " " +
            "@%s r%.0f d%.0f v%.0f,%.0f".format(tgt.id.take(8), approach, dist, out[0], out[1]) +
            if (facing.heading.isNaN()) "" else " h%.0f".format(facing.heading)
    }

    private var mobKindInit = false
    private var mobKind: CatMobilityKind? = null
    private var sentUseLastFrame = false
    private var lastSysExecAt = -1f
    private val mobIn = CatMobilityInput()

    private fun blockMobilityOnStale(now: Float, orders: Orders?) {
        if (SystemTuning.catMobility < 2f) return
        val sys = ship.system ?: return
        cachedMobKind(sys) ?: return
        if (orders == null || now - orders.snapTime <= Tuning.maxOrderAge * SystemTuning.sysStaleBlockMult) {
            ship.blockCommandForOneFrame(ShipCommand.USE_SYSTEM)
        }
    }

    private fun cachedMobKind(sys: ShipSystemAPI): CatMobilityKind? {
        if (!mobKindInit) {
            mobKind = classifyMobility(sys)
            mobKindInit = true
        }
        return mobKind
    }

    private fun classifyMobility(sys: ShipSystemAPI): CatMobilityKind? {
        val spec = sys.specAPI ?: return null
        return when (SystemAiType.of(spec)) {
            "MANEUVERING_JETS" -> if (spec.id == "plasmajets" || spec.statsScriptClassName?.endsWith("PlasmaJetsStats") == true) {
                CatMobilityKind.PLASMA_JETS
            } else CatMobilityKind.JETS
            "BURN_DRIVE" -> CatMobilityKind.MICROBURN
            "BURN_DRIVE_TOGGLE" -> CatMobilityKind.BURN
            "PHASE_DISPLACER" -> CatMobilityKind.DISPLACER
            "" -> when (spec.id) {
                "maneuveringjets" -> CatMobilityKind.JETS
                "plasmajets" -> CatMobilityKind.PLASMA_JETS
                "microburn" -> CatMobilityKind.MICROBURN
                "burndrive", "combat_burn" -> CatMobilityKind.BURN
                "displacer", "displacer_degraded", "displacer_threat" -> CatMobilityKind.DISPLACER
                else -> null
            }
            else -> null
        }
    }

    private fun dashSpeedOf(sys: ShipSystemAPI, baseSpeed: Float): Float {
        SystemEffects.engineOf(sys.id)?.let { m ->
            return (baseSpeed * (1f + m[1] / 100f) + m[0]) * m[2]
        }
        val inc = sys.specAPI?.getAIHints2()?.activeSpeedIncrease ?: 0f
        return if (inc > 0f) baseSpeed + inc else baseSpeed
    }

    private fun burstDistOf(
        sys: ShipSystemAPI, spec: com.fs.starfarer.api.combat.ShipSystemSpecAPI, kind: CatMobilityKind, dashSpeed: Float,
    ): Float {
        val hints = spec.getAIHints2()
        val inTime = sys.chargeUpDur
        val activeDur = sys.chargeActiveDur
        val activeWin = minOf(if (activeDur > 0f) activeDur else 2f, 2f)
        return when (kind) {
            CatMobilityKind.DISPLACER -> runCatching { spec.getRange(ship.mutableStats) }.getOrDefault(0f)
                .takeIf { it > 0f } ?: (hints?.burstMovementPotential ?: 0f)
            CatMobilityKind.MICROBURN -> (hints?.burstMovementPotential ?: 0f).takeIf { it > 0f }
                ?: (0.5f * inTime * dashSpeed + maxOf(0.5f, activeDur) * dashSpeed)
            CatMobilityKind.BURN -> 0.5f * inTime * dashSpeed + activeWin * dashSpeed
            else -> hints?.burstMovementPotential ?: 0f
        }
    }

    private fun fillMobIn(
        engine: CombatEngineAPI, tgt: ShipAPI, mode: SteerMode, range: Float, dvx: Float, dvy: Float,
        sys: ShipSystemAPI, spec: com.fs.starfarer.api.combat.ShipSystemSpecAPI, kind: CatMobilityKind,
        on: Boolean, ready: Boolean,
    ) {
        val ft = ship.fluxTracker
        val maxFlux = maxOf(1f, ft.maxFlux)
        val baseSpeed = ship.maxSpeed
        val dashSpeed = dashSpeedOf(sys, baseSpeed)
        val usesCharges = spec.usesAmmo() && sys.maxAmmo in 1..1000
        mobIn.mode = mode
        mobIn.range = range
        mobIn.desVx = dvx; mobIn.desVy = dvy
        mobIn.facing = ship.facing; mobIn.angVel = ship.angularVelocity
        mobIn.curMaxSpeed = baseSpeed; mobIn.maxTurnRate = ship.maxTurnRate
        mobIn.flux = ft.currFlux / maxFlux; mobIn.maxFlux = maxFlux
        mobIn.hasShield = ship.shield != null && ship.shield.type != ShieldType.NONE
        mobIn.shieldUp = ship.shield?.isOn == true
        mobIn.down = ft.isOverloadedOrVenting
        mobIn.targetDown = tgt.fluxTracker.isOverloadedOrVenting
        mobIn.threatened = (kind == CatMobilityKind.BURN || kind == CatMobilityKind.DISPLACER) &&
            (threatKind(engine, SystemTuning.mobThreatWindow) != NO_THREAT || predictedFire(engine, SystemTuning.mobThreatWindow))
        mobIn.kind = kind
        mobIn.on = on
        mobIn.ready = ready
        mobIn.charges = if (usesCharges) sys.ammo else Int.MAX_VALUE
        mobIn.maxCharges = if (usesCharges) sys.maxAmmo else Int.MAX_VALUE
        mobIn.fluxPerUse = sys.fluxPerUse
        mobIn.fluxPerSecond = sys.fluxPerSecond
        mobIn.inTime = sys.chargeUpDur
        mobIn.activeDur = sys.chargeActiveDur
        mobIn.outTime = sys.chargeDownDur
        mobIn.dashSpeed = dashSpeed
        mobIn.burstDist = burstDistOf(sys, spec, kind, dashSpeed)
        mobIn.turnAllowed = spec.isTurningAllowed
        mobIn.noShield = !spec.isShieldAllowed
    }

    private fun mobilitySearch(
        engine: CombatEngineAPI, orders: Orders, view: FrameView, self: Int, t: Int, tgt: ShipAPI,
        mode: SteerMode, range: Float, dvx: Float, dvy: Float,
    ): Boolean {
        val sys = ship.system ?: run { sentUseLastFrame = false; return false }
        val kind = cachedMobKind(sys) ?: run { sentUseLastFrame = false; return false }
        val spec = sys.specAPI ?: run { sentUseLastFrame = false; return false }
        if (sentUseLastFrame && spec.isToggle) {
            ship.blockCommandForOneFrame(ShipCommand.USE_SYSTEM)
            sentUseLastFrame = false
            return false
        }
        val ft = ship.fluxTracker
        val down = ft.isOverloadedOrVenting
        val on = sys.isOn
        val ready = sys.state == SystemState.IDLE && !sys.isOutOfAmmo && sys.canBeActivated() && !down &&
            (sys.fluxPerUse <= 0f || ft.currFlux + sys.fluxPerUse <= ft.maxFlux)
        val ord = orders.sysOrder[ship.id]
        if (ord == null || ord.action == SysAction.HOLD) {
            if (kind == CatMobilityKind.BURN && on && sys.state != SystemState.OUT) {
                fillMobIn(engine, tgt, mode, range, dvx, dvy, sys, spec, kind, on, ready)
                if (CatMobility.decideBurnStop(view.view, self, t, mobIn) == CatMobilityAction.USE) {
                    ship.giveCommand(ShipCommand.USE_SYSTEM, null, 0)
                    sentUseLastFrame = true
                    return false
                }
            }
            ship.blockCommandForOneFrame(ShipCommand.USE_SYSTEM)
            sentUseLastFrame = false
            return false
        }
        if (ord.action == SysAction.STOP) {
            if (kind == CatMobilityKind.BURN && on && sys.state != SystemState.OUT && ord.issuedAt != lastSysExecAt) {
                ship.giveCommand(ShipCommand.USE_SYSTEM, null, 0)
                sentUseLastFrame = true
                lastSysExecAt = ord.issuedAt
            } else {
                ship.blockCommandForOneFrame(ShipCommand.USE_SYSTEM)
                sentUseLastFrame = false
            }
            return false
        }
        if (ord.action == SysAction.USE) {
            var ok = ready && ord.issuedAt != lastSysExecAt
            if (ok && kind == CatMobilityKind.DISPLACER) {
                val curSpeed = kotlin.math.hypot(ship.velocity.x, ship.velocity.y)
                val moveDir = if (curSpeed > 5f) angleOf(ship.velocity.x, ship.velocity.y) else ship.facing
                val mr = moveDir * DEG_TO_RAD
                val dist = burstDistOf(sys, spec, kind, ship.maxSpeed)
                ok = CatMobility.displacerDestOk(view.view, self, ship.location.x + kotlin.math.cos(mr) * dist,
                    ship.location.y + kotlin.math.sin(mr) * dist)
            }
            if (ok) {
                ship.giveCommand(ShipCommand.USE_SYSTEM, null, 0)
                sentUseLastFrame = true
                lastSysExecAt = ord.issuedAt
            } else {
                ship.blockCommandForOneFrame(ShipCommand.USE_SYSTEM)
                sentUseLastFrame = false
            }
            return false
        }
        if (ord.action == SysAction.TURN_AND_BURN && ready && ord.issuedAt != lastSysExecAt && !ord.heading.isNaN()) {
            facing.turnTo(ord.heading)
            val dashSpeed = dashSpeedOf(sys, ship.maxSpeed)
            val look = CatMobility.burstLook(kind, sys.chargeUpDur, sys.chargeActiveDur, dashSpeed, burstDistOf(sys, spec, kind, dashSpeed))
            val alignLim = CatMobility.alignLimit(kind, spec.isTurningAllowed, mode == SteerMode.RETREAT)
            val aligned = kotlin.math.abs(shortestRotation(ship.facing, ord.heading)) <= alignLim
            val turnSettled = spec.isTurningAllowed || kotlin.math.abs(ship.angularVelocity) <= maxOf(10f, ship.maxTurnRate * 0.5f)
            val fr = ship.facing * DEG_TO_RAD
            val clear = CatMobility.dashClear(view.view, self, kotlin.math.cos(fr), kotlin.math.sin(fr), look)
            if (aligned && turnSettled && clear) {
                ship.giveCommand(ShipCommand.USE_SYSTEM, null, 0)
                sentUseLastFrame = true
                lastSysExecAt = ord.issuedAt
            } else {
                ship.blockCommandForOneFrame(ShipCommand.USE_SYSTEM)
                sentUseLastFrame = false
            }
            return true
        }
        ship.blockCommandForOneFrame(ShipCommand.USE_SYSTEM)
        sentUseLastFrame = false
        return false
    }

    private fun mobility(
        engine: CombatEngineAPI, view: FrameView, self: Int, t: Int, tgt: ShipAPI,
        mode: SteerMode, range: Float, dvx: Float, dvy: Float,
    ) {
        if (SystemTuning.catMobility == 0f) { sentUseLastFrame = false; return }
        val sys = ship.system ?: run { sentUseLastFrame = false; return }
        val kind = cachedMobKind(sys) ?: run { sentUseLastFrame = false; return }
        val spec = sys.specAPI ?: run { sentUseLastFrame = false; return }
        // Toggle charge tracker ignores USE_SYSTEM until released for at least one frame (obf/combat/systems/A.java).
        if (sentUseLastFrame && spec.isToggle) {
            ship.blockCommandForOneFrame(ShipCommand.USE_SYSTEM)
            sentUseLastFrame = false
            return
        }
        val ft = ship.fluxTracker
        val down = ft.isOverloadedOrVenting
        val on = sys.isOn
        val ready = sys.state == SystemState.IDLE && !sys.isOutOfAmmo && sys.canBeActivated() && !down &&
            (sys.fluxPerUse <= 0f || ft.currFlux + sys.fluxPerUse <= ft.maxFlux)
        if (!on && !ready) {
            ship.blockCommandForOneFrame(ShipCommand.USE_SYSTEM)
            sentUseLastFrame = false
            return
        }
        fillMobIn(engine, tgt, mode, range, dvx, dvy, sys, spec, kind, on, ready)
        if (CatMobility.decide(view.view, self, t, mobIn) == CatMobilityAction.USE) {
            ship.giveCommand(ShipCommand.USE_SYSTEM, null, 0)
            sentUseLastFrame = true
        } else {
            ship.blockCommandForOneFrame(ShipCommand.USE_SYSTEM)
            sentUseLastFrame = false
        }
    }

    /** CAT pursued last frame ([pursuitFlags]). */
    private var pursuedLast = false
    /** CAT's pursuit ended and vanilla's pursuit maneuver may still be running: cancel it once if it shows. */
    private var cancelArmed = false

    /**
     * CAT owns the PURSUING flag (2026-11-20), the sim's assumption (VanillaSim.catPursuing). The flag's readers are
     * vanilla's chase-hop system AIs (system/B, O, _c71 in RC7); its only vanilla setter is the pursuit maneuver
     * (maneuvers/super.java:213), each frame before the system AI runs. CAT pursuing: PURSUING set, DO_NOT_PURSUE
     * cleared. Not: PURSUING cleared and DO_NOT_PURSUE set (refreshed each frame, the flags' default 0.5 s), which
     * BasicShipAI's maneuver choice checks (var70, :1321) on every pursuit pick but one: the pick for a target overloaded
     * or venting over 5 s (:1583), where the hop AIs take the target as pursued whatever the flag says. A pursuit
     * maneuver picked while CAT still pursued lasts 1-3 s; one that shows (the flag set again, by vanilla, after it was
     * cleared here) after CAT's pursuit ended is cancelled once (re-picked under DO_NOT_PURSUE).
     */
    private fun pursuitFlags(pursuing: Boolean) {
        val flags = ship.aiFlags ?: return
        if (pursuing) {
            flags.setFlag(AIFlags.PURSUING)
            flags.unsetFlag(AIFlags.DO_NOT_PURSUE)
            cancelArmed = false
        } else {
            if (pursuedLast) cancelArmed = true
            flags.setFlag(AIFlags.DO_NOT_PURSUE)
            if (!pursuedLast && cancelArmed && flags.hasFlag(AIFlags.PURSUING)) {
                cancelArmed = false
                ship.shipAI?.cancelCurrentManeuver()
            }
            flags.unsetFlag(AIFlags.PURSUING)
        }
        pursuedLast = pursuing
    }

    /** Its steering mode this frame (others' steering keeps out of a retreating ship's path). */
    var retreatingNow = false
        private set

    /** Game time the shield was last raised: it stays up at least [Tuning.minShieldUp] so it doesn't chatter. */
    private var raisedAt = -99f

    /**
     * M4 (docs/v3-design.md §9.3): the shield's on/off is v3's (facing stays vanilla's), by CAT's shield rule
     * ([CatShield]; the sim's CAT ships run the same, VanillaSim.catShield). Up when fire reaches the ship within the
     * shield's raise time + [Tuning.shieldMargin]: fire the planner's sim predicts ([predictedFire], shots not fired yet)
     * or fire it can see now ([threatened]); a raised shield stays up [Tuning.minShieldUp]; otherwise down, so hard flux
     * drains. A bleed branch holds it down for its duration from the orders' snapshot ([bleeding]). Vanilla's toggle
     * command is dropped every frame. (n39: seen fire alone dropped shields between volleys; armor took 3x the raw
     * damage.)
     */
    private fun shields(engine: CombatEngineAPI) {
        val shield = ship.shield ?: return
        if (ship.fluxTracker.isOverloadedOrVenting) return
        if (ship.system?.let { it.isOn && !it.specAPI.isShieldAllowed } == true) return
        ship.blockCommandForOneFrame(ShipCommand.TOGGLE_SHIELD_OR_PHASE_CLOAK)
        val now = engine.getTotalElapsedTime(false)
        // the goal's shield posture (the goal controller, §4.4); CAT's rule without one
        val posture = goalNow?.shield ?: TacticalGoal.SHIELD_DEFAULT
        val window = CatShield.window(shield.unfoldTime, posture)
        val bleed = bleeding(engine, now)
        // the same tests in the same order as before; the kind of fire only names the raise for the trace
        var why = NO_THREAT
        val up = !bleed && (CatShield.held(shield.isOn, now - raisedAt, posture) ||
            threatKind(engine, window, CatShield.pad(posture)).also { why = it } != NO_THREAT ||
            predictedFire(engine, window).also { if (it) why = 'p' })
        val tracing = CatDevHooks.tracing
        if (bleed && tracing) traceVent += "B"
        if (up && shield.isOff) { shield.toggleOn(); raisedAt = now; if (tracing) traceShield.append(why) }
        else if (!up && shield.isOn) { shield.toggleOff(); if (tracing) traceShield.append('d') }
        if (tracing) audit.wantShield = up
    }

    /**
     * A bleed branch ([Orders.bleed]): the shield held down for the branch's seconds from the orders' snapshot (the
     * plan is redone every snapshot, so a ship that stays on the branch keeps bleeding). Stale orders: none.
     */
    private fun bleeding(engine: CombatEngineAPI, now: Float): Boolean {
        val orders = Planner.existing(engine)?.orders() ?: return false
        if (now - orders.snapTime > Tuning.maxOrderAge) return false
        return CatShield.bleeding(now - orders.snapTime, orders.bleed[ship.id] ?: 0f)
    }
}

/**
 * This frame's ships as [Steer] reads them, built once per frame for every v3 ship. Each ship's line of fire is its
 * ship target (v3 ships set theirs to the planner's target).
 */
class FrameView private constructor() {
    val view = SteerView(MAX_VIEW)
    val ships = ArrayList<ShipAPI>()
    private val byId = HashMap<String, Int>()
    private var time = -1f

    fun index(id: String): Int? = byId[id]

    /** Ship [k]'s non-PD sustained dps (refreshed with the field's inputs): the fire it puts out ([FacingControl]). */
    fun dpsOf(k: Int): Float = if (k < dps.size) dps[k] else 0f
    private var dps = FloatArray(0)

    fun closestEnemy(self: Int): Int {
        var best = -1
        var bestD = Float.MAX_VALUE
        val me = ships[self]
        for (k in ships.indices) {
            val e = ships[k]
            if (e.owner == me.owner || e.owner !in 0..1) continue
            val dx = e.location.x - me.location.x; val dy = e.location.y - me.location.y
            val d = kotlin.math.sqrt(dx * dx + dy * dy) - e.collisionRadius
            if (d < bestD) { bestD = d; best = k }
        }
        return best
    }

    private fun rebuild(engine: CombatEngineAPI, now: Float) {
        time = now
        view.clear(); ships.clear(); byId.clear()
        view.halfW = engine.mapWidth / 2f; view.halfH = engine.mapHeight / 2f
        for (s in engine.ships) {
            if (s.isFighter || s.isHulk || !s.isAlive || s.isShuttlePod || ships.size >= 256) continue
            val k = view.add(s.location.x, s.location.y, s.velocity.x, s.velocity.y, s.collisionRadius, s.owner)
            view.facing[k] = s.facing
            byId[s.id] = k
            ships += s
        }
        for (k in ships.indices) view.target[k] = ships[k].shipTarget?.let { byId[it.id] } ?: -1
        // retreating ships: v3 ships by their last steering mode, vanilla ones by their back-off flag
        for (k in ships.indices) {
            val s = ships[k]
            view.retreating[k] = V3Ships.of(s)?.retreatingNow
                ?: (s.aiFlags?.hasFlag(com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags.BACKING_OFF) == true)
        }
        if (dps.size < ships.size) dps = FloatArray(maxOf(ships.size, 2 * dps.size))
        // the retreat field (Steer, RetreatField): gun reach + radius, size, closing within the buffer (kept a second),
        // cover (holding the line: not retreating, venting, overloaded or leaving the battle), hull, death explosion
        for (k in ships.indices) {
            val s = ships[k]
            val c = fieldCache.getOrPut(s.id) { FloatArray(4) { -1f } }
            if (c[2] < 0f || now - c[2] >= Tuning.fieldRefresh) {
                var reach = 0f
                for (w in s.allWeapons) {
                    if (w.isDecorative || w.slot.isDecorative ||
                        w.type == com.fs.starfarer.api.combat.WeaponAPI.WeaponType.MISSILE) continue
                    if (w.range > reach) reach = w.range
                }
                c[0] = reach + s.collisionRadius
                c[1] = org.starficz.combataitweaks.sim.motion.RetreatField.closing(s.maxSpeed,
                    s.system?.let { org.starficz.combataitweaks.capture.mobilityInfo(it) },
                    org.starficz.combataitweaks.config.Tuning.retreatBufferSeconds)
                c[2] = now
                var d = 0f
                for (w in s.allWeapons) {
                    if (w.isDecorative || w.slot.isDecorative || w.hasAIHint(com.fs.starfarer.api.combat.WeaponAPI.AIHints.PD) ||
                        w.hasAIHint(com.fs.starfarer.api.combat.WeaponAPI.AIHints.PD_ONLY)) continue
                    d += w.derivedStats?.sustainedDps ?: 0f
                }
                c[3] = d
            }
            dps[k] = c[3]
            val cover = !view.retreating[k] && !s.fluxTracker.isVenting && !s.fluxTracker.isOverloaded && !s.isRetreating
            view.field(k, c[0], org.starficz.combataitweaks.sim.motion.RetreatField.weight(hullClassOf(s)), c[1], cover,
                s.hullLevel, s.shipExplosionRadius)
        }
        if (fieldCache.size > 4 * ships.size + 64) fieldCache.keys.retainAll(byId.keys)
        // obstacles after the ships (indices past [ships]): wrecks, and asteroids near a v3 ship; Steer only avoids them
        for (s in engine.ships) {
            if (view.n >= MAX_VIEW) break
            if (!s.isHulk || s.isFighter || s.collisionRadius <= 0f) continue
            view.add(s.location.x, s.location.y, s.velocity.x, s.velocity.y, s.collisionRadius, SteerView.OBSTACLE)
        }
        val v3 = ships.filter { V3Ships.of(it) != null }
        for (a in engine.asteroids) {
            if (view.n >= MAX_VIEW) break
            val near = v3.any { val dx = it.location.x - a.location.x; val dy = it.location.y - a.location.y
                dx * dx + dy * dy < Tuning.asteroidRange * Tuning.asteroidRange }
            if (near) view.add(a.location.x, a.location.y, a.velocity.x, a.velocity.y, a.collisionRadius, SteerView.OBSTACLE)
        }
    }

    /** Per ship id: gun reach + radius, closing within the retreat buffer, and when they were worked out. */
    private val fieldCache = HashMap<String, FloatArray>()

    private fun hullClassOf(s: ShipAPI) = when (s.hullSize) {
        com.fs.starfarer.api.combat.ShipAPI.HullSize.FRIGATE -> org.starficz.combataitweaks.sim.model.HullClass.FRIGATE
        com.fs.starfarer.api.combat.ShipAPI.HullSize.DESTROYER -> org.starficz.combataitweaks.sim.model.HullClass.DESTROYER
        com.fs.starfarer.api.combat.ShipAPI.HullSize.CRUISER -> org.starficz.combataitweaks.sim.model.HullClass.CRUISER
        com.fs.starfarer.api.combat.ShipAPI.HullSize.CAPITAL_SHIP -> org.starficz.combataitweaks.sim.model.HullClass.CAPITAL
        else -> org.starficz.combataitweaks.sim.model.HullClass.OTHER
    }

    companion object {
        private const val KEY = "CAT_V3_FRAME_VIEW"
        /** Ships and obstacles the view holds, and how near a v3 ship an asteroid must be to count. */
        private const val MAX_VIEW = 1024

        fun of(engine: CombatEngineAPI, now: Float): FrameView {
            val v = engine.customData.getOrPut(KEY) { FrameView() } as FrameView
            if (v.time != now) v.rebuild(engine, now)
            return v
        }
    }
}

/**
 * Turns a desired world velocity into this frame's engine commands, giving the wanted one on each axis and
 * blocking the rest (vanilla's included: they were given in its AI pass this frame and are dropped before processing).
 */
object Drive {
    fun toward(ship: ShipAPI, vx: Float, vy: Float) {
        // the thrust controller (sim/v3/Thrust.kt): the engine commands whose next velocity is closest to the wanted
        // one at the current facing; every other thrust command (vanilla's too) is blocked this frame
        val dt = (com.fs.starfarer.api.Global.getCombatEngine()?.elapsedInLastFrame ?: (1f / 60f)) *
            ship.mutableStats.timeMult.modifiedValue
        val strafe = when (ship.hullSize) {
            ShipAPI.HullSize.FRIGATE -> 1f; ShipAPI.HullSize.DESTROYER -> 0.75f
            ShipAPI.HullSize.CRUISER -> 0.5f; ShipAPI.HullSize.CAPITAL_SHIP -> 0.25f; else -> 1f
        }
        val c = org.starficz.combataitweaks.plan.Thrust.choose(ship.velocity.x, ship.velocity.y, ship.facing, vx, vy,
            ship.acceleration, ship.deceleration, ship.maxSpeed, strafe, dt.coerceAtLeast(1e-3f), tmp)
        cmd(ship, c, org.starficz.combataitweaks.plan.Thrust.ACCELERATE, ShipCommand.ACCELERATE)
        cmd(ship, c, org.starficz.combataitweaks.plan.Thrust.BACKWARDS, ShipCommand.ACCELERATE_BACKWARDS)
        cmd(ship, c, org.starficz.combataitweaks.plan.Thrust.LEFT, ShipCommand.STRAFE_LEFT)
        cmd(ship, c, org.starficz.combataitweaks.plan.Thrust.RIGHT, ShipCommand.STRAFE_RIGHT)
        cmd(ship, c, org.starficz.combataitweaks.plan.Thrust.DECELERATE, ShipCommand.DECELERATE)
        // the facing is vanilla's unless CAT's facing is on ([FacingControl], Tuning.catFacing): the thrust above is
        // worked out from whatever the facing is (n37: v3's own facing at the target, then without the shield's or
        // the weapons' say, doubled arc misses)
    }

    private val tmp = FloatArray(2)

    /** Gives [command] when [bit] is in [chosen], else blocks it (a block drops vanilla's queued one too). */
    private fun cmd(ship: ShipAPI, chosen: Int, bit: Int, command: ShipCommand) {
        if (chosen and bit != 0) ship.giveCommand(command, null, 0) else ship.blockCommandForOneFrame(command)
    }


}

/** Which ships run v3, and attaching its frame AI to them. Main thread only. */
object V3Ships {
    /** Custom-data key on a v3 ship: its [FrameAI]. */
    const val MARK = "cat_v3"

    /**
     * [ship]'s frame AI while v3 flies it: null once its ship AI is no longer a [V3ShipAI] (the player took the
     * flagship off autopilot, which sets its AI to none), so the planner stops counting it as a CAT ship.
     */
    fun of(ship: ShipAPI): FrameAI? = if (ship.shipAI is V3ShipAI) ship.customData[MARK] as? FrameAI else null

    /**
     * Gives [ship] v3's AI when it isn't already running [V3ShipAI]: on its first frame, or again if the game
     * re-picked its ship AI. Keeps a fresh [V3ShipAI] with the config of the AI the game gave it (personality and
     * the rest), so vanilla's part behaves as it would have.
     */
    fun install(engine: CombatEngineAPI, ship: ShipAPI) {
        // the flagship too while on autopilot: the game gives it a ship AI when autopilot turns on and sets it to none
        // when it turns off (CombatState.setAutopilot), so a ship with no AI (piloted by the player) is never taken
        if (ship.shipAI is V3ShipAI) return
        val current = ship.shipAI ?: return
        val frame = ship.customData[MARK] as? FrameAI ?: FrameAI(ship)
        // a copy of the game's config without vanilla's turn to spread damage over undamaged armor (shield down /
        // venting): CAT sets the facing while it steers, and the sim never models that turn for CAT ships; this also
        // keeps it out of the frames vanilla flies the ship (no orders, stale orders, no target). The user, 2026-11-19.
        val config = (current.config?.clone() ?: ShipAIConfig()).apply {
            turnToFaceWithUndamagedArmor = false
            forceAllowTurnToUndamagedArmorIncapOnly = false
        }
        ship.shipAI = V3ShipAI(ship, config, frame)
        ship.setCustomData(MARK, frame)
    }
}

