package org.starficz.combataitweaks.v3.frame

import com.fs.starfarer.api.combat.CombatEngineAPI
import com.fs.starfarer.api.combat.DamageType
import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.combat.WeaponAPI
import com.fs.starfarer.api.combat.ShipCommand
import com.fs.starfarer.api.combat.ShipAIConfig
import com.fs.starfarer.combat.ai.BasicShipAI
import com.fs.starfarer.combat.entities.Ship
import org.starficz.combataitweaks.capture.toKind
import org.starficz.combataitweaks.sim.NEVER
import org.starficz.combataitweaks.sim.Tuning
import org.starficz.combataitweaks.sim.v3.DropRule
import org.starficz.combataitweaks.sim.v3.FluxTrip
import org.starficz.combataitweaks.sim.v3.Judge
import org.starficz.combataitweaks.sim.v3.Steer
import org.starficz.combataitweaks.sim.v3.SteerMode
import org.starficz.combataitweaks.sim.v3.SteerView
import org.starficz.combataitweaks.sim.v3.VentThreat
import org.starficz.combataitweaks.v3.plan.Orders
import org.starficz.combataitweaks.v3.plan.Planner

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
        super.advance(amount)
        frame.afterVanilla()
    }
}

/**
 * v3's frame AI (docs/v3-design.md §9), run by [V3ShipAI] after vanilla's AI each frame.
 * M0: with [Tuning.v3ForceShields], holds the shield on (the control audit's test). M1 ([Tuning.v3Move]): flies the
 * ship with the shared steering.
 */
class FrameAI(val ship: ShipAPI) {
    val audit = ControlAudit()
    private val out = FloatArray(3)
    /** For the trace: what it flew this frame (`A` advance on its target, `-` left to vanilla) and the desired velocity. */
    var traceMove: String = "-"
        private set

    /** Game time of its last run, to tell when the game replaced the AI (the planner's log counts those). */
    var lastRun = -1f
        private set

    /** Before vanilla's AI: last frame's commands have been processed, so the audit compares now. */
    fun beforeVanilla() {
        audit.check(ship)
        traceMove = "-"
    }

    fun afterVanilla() {
        if (!ship.isAlive || ship.isHulk) return
        val engine = com.fs.starfarer.api.Global.getCombatEngine() ?: return
        // isUIAutopilotOn is true while the PLAYER flies (vanilla returns !autopilot): leave the player's ship alone
        if (engine.isUIAutopilotOn && engine.playerShip === ship) return
        lastRun = engine.getTotalElapsedTime(false)
        traceVent = ""
        sampleHardFlux(lastRun)
        if (Tuning.v3ForceShields >= 0.5f) holdShieldOn() else if (Tuning.v3Shields >= 0.5f) shields(engine)
        if (Tuning.v3Move >= 0.5f) move(engine)
        if (Tuning.v3Vent >= 0.5f) vent(engine)
    }

    /**
     * For the trace: `V` vented this frame, `v` an approved vent vetoed by an instant threat, `G` a greedy vent, `g` a
     * greedy vent vetoed by missiles / fighters ([ventThreat]), `D` the
     * drop branch's overload-avoidance drop holding the shield down; else empty.
     */
    var traceVent: String = ""
        private set

    /**
     * M3 (docs/v3-design.md §8, §9.3): v3 owns venting. Vanilla's vent command is always dropped; the ship vents only
     * on a vent the planner tested on a snapshot under [MAX_VENT_AGE] old, and only if nothing it can see now reaches
     * it during the vent plus the shield's raise ([threatened]). A greedy vent ([Orders.ventGreedy]) has its own,
     * narrower veto ([ventThreat]).
     */
    private fun vent(engine: CombatEngineAPI) {
        if (shouldVent(engine)) {
            ship.giveCommand(ShipCommand.VENT_FLUX, null, 0)
            if (traceVent.isEmpty()) traceVent = "V"   // "G": a greedy vent
        } else {
            // a block drops every queued command of its type (ours too), so it's only set when not venting
            ship.blockCommandForOneFrame(ShipCommand.VENT_FLUX)
        }
    }

    private fun shouldVent(engine: CombatEngineAPI): Boolean {
        val ft = ship.fluxTracker
        // nothing worth venting: the planner's and the sim's gate too (Judge.NO_FLUX; n63: half the normal vents were
        // under 5 % flux, ~0.28 s of shield down and silent guns each)
        if (ft.isOverloadedOrVenting || ft.currFlux < Judge.NO_FLUX * ft.maxFlux) return false
        val orders = Planner.existing(engine)?.orders() ?: return false
        if (engine.getTotalElapsedTime(false) - orders.snapTime > MAX_VENT_AGE) return false
        // greedy vent (Tuning.v3GreedyVent): the sim found venting now loses less than holding the shield, fire and
        // all; the threat veto would block every one of them
        if (ship.id in orders.ventGreedy) {
            // greedy vents keep no full threat veto (in contact it would block them all), but not into missiles and
            // fighters that would put a sizeable hit on the armor during the vent (n59: hoplon annihilator rockets
            // landed on venting ships for 4k each, the sim having none of it; agents/greedy59). n60's veto (any
            // missile or fighter in reach) blocked all but one greedy vent; now only what heads for the ship counts
            if (ventThreat(engine, ft.timeToVent + (ship.shield?.unfoldTime ?: 0f) + VETO_MARGIN)) { traceVent = "g"; return false }
            traceVent = "G"; return true
        }
        if (ship.id !in orders.ventOk) return false
        val window = ft.timeToVent + (ship.shield?.unfoldTime ?: 0f) + VETO_MARGIN
        if (threatened(engine, window)) { traceVent = "v"; return false }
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
        if (age > MAX_ORDER_AGE) return false
        val bins = orders.incoming[ship.id] ?: return false
        val from = (age / Orders.INCOMING_BIN).toInt().coerceAtLeast(0)
        val to = ((age + window) / Orders.INCOMING_BIN).toInt()
        for (k in from..minOf(to, bins.size - 1)) if (bins[k] > 0f) return true
        return false
    }

    /**
     * The greedy vent's veto ([VentThreat]): the armor-hit damage hostile missiles heading for the ship (guided at it,
     * or unguided on a path through it, within their remaining flight time) and fighters targeting it (loaded strike
     * payload + guns) would put on it within [window], over [VentThreat.threshold] of its armor rating / max hull.
     */
    private fun ventThreat(engine: CombatEngineAPI, window: Float): Boolean {
        val sx = ship.location.x; val sy = ship.location.y
        val svx = ship.velocity.x; val svy = ship.velocity.y
        val r = ship.collisionRadius + 30f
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

    private fun threatened(engine: CombatEngineAPI, window: Float): Boolean {
        val sx = ship.location.x; val sy = ship.location.y
        val r = ship.collisionRadius + 30f
        for (b in engine.beams) if (b.damageTarget === ship && (b.source?.owner ?: ship.owner) != ship.owner) return true
        for (p in engine.projectiles) {
            if (p.owner == ship.owner || p.owner !in 0..1 || p.isFading || p.didDamage() || p.isExpired) continue
            val dx = p.location.x - sx; val dy = p.location.y - sy
            if (p is com.fs.starfarer.api.combat.MissileAPI) {
                val reach = p.maxSpeed * window + r
                if (dx * dx + dy * dy <= reach * reach) return true
                continue
            }
            val vx = p.velocity.x - ship.velocity.x; val vy = p.velocity.y - ship.velocity.y
            val v2 = vx * vx + vy * vy
            val t = if (v2 < 1f) 0f else (-(dx * vx + dy * vy) / v2).coerceIn(0f, window)
            val cx = dx + vx * t; val cy = dy + vy * t
            if (cx * cx + cy * cy <= r * r) return true
        }
        return false
    }

    /**
     * M1 (docs/v3-design.md §9.1): advance on the planner's target with the shared steering ([Steer]), on this frame's
     * positions. No orders yet, or older than [MAX_ORDER_AGE]: vanilla flies it.
     */
    private fun move(engine: CombatEngineAPI) {
        val orders = Planner.existing(engine)?.orders() ?: return
        val now = engine.getTotalElapsedTime(false)
        if (now - orders.snapTime > MAX_ORDER_AGE) return
        val view = FrameView.of(engine, now)
        val self = view.index(ship.id) ?: return
        var t = orders.target[ship.id]?.let { view.index(it) } ?: -1
        if (t < 0) t = view.closestEnemy(self)
        if (t < 0) return
        val range = orders.range[ship.id] ?: return
        // §8: retreat once the latest safe retreat time is within the buffer (or nothing saves it); nothing sticks
        val retreatIn = (orders.retreatAt[ship.id] ?: NEVER).let { if (it >= NEVER) NEVER else it - now }
        // a venting ship backs off until the vent is over and its shield could be up again (the sim's forecasts assume
        // it: VanillaSim.CatSteering.mode); replans during a vent could say advance, and it used to stop and take the
        // closing enemy's fire unshielded (n51 seed 8: 39 of 58 CAT vents)
        val venting = ship.fluxTracker.isVenting
        if (venting) ventEndAt = now + (ship.shield?.unfoldTime ?: 0f)
        val ventRetreat = Tuning.v3VentRetreat >= 0.5f && (venting || now < ventEndAt)
        val retreat = ship.id in orders.unsaveable || retreatIn < Tuning.v3Buffer || ventRetreat
        val mode = if (retreat) SteerMode.RETREAT else SteerMode.ADVANCE
        retreatingNow = retreat
        view.view.retreating[self] = retreat
        view.view.target[self] = t
        Steer.velocity(view.view, self, mode, t, range, ship.maxSpeed, out)
        ship.shipTarget = view.ships[t]
        Drive.toward(ship, out[0], out[1], out[2])
        // the steering's inputs and output, for the trace: target, its hold range and distance, the desired velocity
        val tgt = view.ships[t]
        val dist = kotlin.math.hypot(tgt.location.x - ship.location.x, tgt.location.y - ship.location.y)
        traceMove = (if (retreat) "R" else "A") + " " + (if (retreatIn >= NEVER) "inf" else "%.1f".format(retreatIn)) +
            " " + "@%s r%.0f d%.0f v%.0f,%.0f".format(tgt.id.take(8), range, dist, out[0], out[1]) +
            " " + (orders.search[ship.id] ?: "")
    }

    /** Its steering mode this frame (others' steering keeps out of a retreating ship's path). */
    var retreatingNow = false
        private set

    /** While venting: the game time the vent plus the shield's unfold would end (it retreats until then). */
    private var ventEndAt = -99f

    /** Game time the shield was last raised: it stays up at least [MIN_SHIELD_UP] so it doesn't chatter. */
    private var raisedAt = -99f

    /**
     * M4 (docs/v3-design.md §9.3): the shield's on/off is v3's (facing stays vanilla's). Up when fire reaches the ship
     * within the shield's raise time + [SHIELD_MARGIN]: fire the planner's sim predicts ([predictedFire], shots not
     * fired yet) or fire it can see now ([threatened]); otherwise down, so hard flux drains. Vanilla's toggle command is
     * dropped every frame. (n39: seen fire alone dropped shields between volleys; armor took 3x the raw damage.)
     */
    private fun shields(engine: CombatEngineAPI) {
        val shield = ship.shield ?: return
        if (ship.fluxTracker.isOverloadedOrVenting) return
        ship.blockCommandForOneFrame(ShipCommand.TOGGLE_SHIELD_OR_PHASE_CLOAK)
        val now = engine.getTotalElapsedTime(false)
        val window = shield.unfoldTime + SHIELD_MARGIN
        var up = threatened(engine, window) || predictedFire(engine, window) ||
            (shield.isOn && now - raisedAt < MIN_SHIELD_UP)
        // the drop branch: down when it would overload too soon (and kept down a moment, against chatter): a drop goes
        // on while it holds; once over, no new one for DropRule.REARM s ([DropRule.Latch], the sim's too)
        if (up && dropLatch.down(now) { overloadDrop(engine, now) }) { up = false; traceVent += "D" }
        // the flux trip: flux rising well past the plan's forecast, high already: down for a moment (FluxTrip)
        fluxTrip.sample(now, ship.fluxTracker.fluxLevel)
        Planner.existing(engine)?.orders()?.let { o -> o.fluxPath[ship.id]?.let { fluxTrip.plan(o.snapTime, it) } }
        if (up && fluxTrip.down(now, ship.fluxTracker.fluxLevel)) { up = false; traceVent += "T" }
        if (up && shield.isOff) { shield.toggleOn(); raisedAt = now }
        else if (!up && shield.isOn) shield.toggleOff()
        audit.wantShield = up
    }

    /** The flux trip ([FluxTrip], [Tuning.v3FluxTrip]). */
    private val fluxTrip = FluxTrip(Orders.INCOMING_BIN)

    /** The drop branch's latch: when it last took the shield down ([DropRule.Latch], game time). */
    private val dropLatch = DropRule.Latch()
    // hard flux every 0.1 s over the last second: the drop rule's past-second shield intake (shield hits are hard flux,
    // and with the shield up it doesn't drain)
    private val hardRing = FloatArray(HARD_SAMPLES)
    private var hardAt = -99f
    private var hardIdx = 0

    private fun sampleHardFlux(now: Float) {
        if (now - hardAt < 0.1f) return
        if (hardAt < 0f) java.util.Arrays.fill(hardRing, ship.fluxTracker.hardFlux)
        hardAt = now
        hardRing[hardIdx] = ship.fluxTracker.hardFlux
        hardIdx = (hardIdx + 1) % HARD_SAMPLES
    }

    /**
     * The drop branch ([Orders.dropShield]): [DropRule.wants] on the ship's flux, the hard flux gained over the last
     * second (shield hits are hard flux, and with the shield up it doesn't drain), and the planner's predicted damage
     * over the next second and the next [DropRule.HORIZON] s ([Orders.incoming], as shield flux). The sim's CAT drop
     * ships run the same rule on its own forecast (VanillaSim, [VanillaSimParams.catDropRule]).
     */
    private fun overloadDrop(engine: CombatEngineAPI, now: Float): Boolean {
        val orders = Planner.existing(engine)?.orders() ?: return false
        if (ship.id !in orders.dropShield || now - orders.snapTime > MAX_ORDER_AGE) return false
        val shield = ship.shield ?: return false
        val ft = ship.fluxTracker
        if (ft.fluxLevel < DropRule.MIN_LEVEL) return false
        val past = (ft.hardFlux - hardRing[hardIdx]).coerceAtLeast(0f)
        val perDamage = shield.fluxPerPointOfDamage * ship.mutableStats.shieldDamageTakenMult.modifiedValue
        fun incoming(window: Float): Float {
            val bins = orders.incoming[ship.id] ?: return 0f
            val age = now - orders.snapTime
            val from = (age / Orders.INCOMING_BIN).toInt().coerceAtLeast(0)
            val to = ((age + window) / Orders.INCOMING_BIN).toInt()
            var sum = 0f
            for (k in from until minOf(to, bins.size)) sum += bins[k]
            return sum * perDamage
        }
        val ord = when (ship.hullSize) {
            com.fs.starfarer.api.combat.ShipAPI.HullSize.DESTROYER -> 3
            com.fs.starfarer.api.combat.ShipAPI.HullSize.CRUISER -> 4
            com.fs.starfarer.api.combat.ShipAPI.HullSize.CAPITAL_SHIP -> 5
            else -> 2
        }
        val limit = when (ship.hullSize) {
            com.fs.starfarer.api.combat.ShipAPI.HullSize.FRIGATE -> 1f
            com.fs.starfarer.api.combat.ShipAPI.HullSize.CAPITAL_SHIP -> 3f
            else -> 2f
        }
        return DropRule.wants(ft.currFlux, ft.hardFlux, ft.maxFlux, past, incoming(1f), incoming(DropRule.HORIZON),
            ((worstArmor() - 0.5f) * 2f).coerceAtLeast(0f), ship.hitpoints, ord,
            shield.type == com.fs.starfarer.api.combat.ShieldAPI.ShieldType.FRONT, limit)
    }

    /** The armor left at the ship's most damaged cell, as a fraction of a full cell (the sim's worst-region drop). */
    private fun worstArmor(): Float {
        val grid = ship.armorGrid ?: return 0f
        val full = grid.maxArmorInCell
        if (full <= 0f) return 0f
        var worst = 1f
        val cells = grid.grid
        for (col in cells) for (c in col) worst = minOf(worst, c / full)
        return worst
    }

    private fun holdShieldOn() {
        val shield = ship.shield ?: return
        if (ship.fluxTracker.isOverloadedOrVenting) return
        // vanilla's toggle, given this frame in its AI pass, is dropped before commands are processed
        ship.blockCommandForOneFrame(ShipCommand.TOGGLE_SHIELD_OR_PHASE_CLOAK)
        if (shield.isOff) shield.toggleOn()
        audit.wantShield = true
    }
}

/** Orders older than this (game seconds) aren't flown: vanilla takes the ship. */
private const val MAX_ORDER_AGE = 2f
/** A vent approval from a snapshot older than this (game seconds) isn't acted on. */
private const val MAX_VENT_AGE = 0.5f
/** Seconds added to the vent window for the veto. */
private const val VETO_MARGIN = 0.25f
/** Hard flux samples (every 0.1 s) the drop rule keeps: one second. */
private const val HARD_SAMPLES = 10
/** Seconds added to the shield's raise time when looking for threats. */
private const val SHIELD_MARGIN = 0.3f
/** Least time a raised shield stays up (against chatter). */
private const val MIN_SHIELD_UP = 0.5f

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
            byId[s.id] = view.add(s.location.x, s.location.y, s.velocity.x, s.velocity.y, s.collisionRadius, s.owner)
            ships += s
        }
        for (k in ships.indices) view.target[k] = ships[k].shipTarget?.let { byId[it.id] } ?: -1
        // retreating ships: v3 ships by their last steering mode, vanilla ones by their back-off flag
        for (k in ships.indices) {
            val s = ships[k]
            view.retreating[k] = V3Ships.of(s)?.retreatingNow
                ?: (s.aiFlags?.hasFlag(com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags.BACKING_OFF) == true)
        }
        // the retreat field (Steer, RetreatField): gun reach + radius, size, closing within the buffer (kept a second),
        // cover (holding the line: not retreating, venting, overloaded or leaving the battle), hull, death explosion
        for (k in ships.indices) {
            val s = ships[k]
            val c = fieldCache.getOrPut(s.id) { FloatArray(3) { -1f } }
            if (c[2] < 0f || now - c[2] >= FIELD_REFRESH) {
                var reach = 0f
                for (w in s.allWeapons) {
                    if (w.isDecorative || w.slot.isDecorative ||
                        w.type == com.fs.starfarer.api.combat.WeaponAPI.WeaponType.MISSILE) continue
                    if (w.range > reach) reach = w.range
                }
                c[0] = reach + s.collisionRadius
                c[1] = org.starficz.combataitweaks.sim.RetreatField.closing(s.maxSpeed,
                    s.system?.let { org.starficz.combataitweaks.capture.mobilityInfo(it) },
                    org.starficz.combataitweaks.sim.Tuning.retreatBufferSeconds)
                c[2] = now
            }
            val cover = !view.retreating[k] && !s.fluxTracker.isVenting && !s.fluxTracker.isOverloaded && !s.isRetreating
            view.field(k, c[0], org.starficz.combataitweaks.sim.RetreatField.weight(hullClassOf(s)), c[1], cover,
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
                dx * dx + dy * dy < ASTEROID_RANGE * ASTEROID_RANGE }
            if (near) view.add(a.location.x, a.location.y, a.velocity.x, a.velocity.y, a.collisionRadius, SteerView.OBSTACLE)
        }
    }

    /** Per ship id: gun reach + radius, closing within the retreat buffer, and when they were worked out. */
    private val fieldCache = HashMap<String, FloatArray>()

    private fun hullClassOf(s: ShipAPI) = when (s.hullSize) {
        com.fs.starfarer.api.combat.ShipAPI.HullSize.FRIGATE -> org.starficz.combataitweaks.sim.HullClass.FRIGATE
        com.fs.starfarer.api.combat.ShipAPI.HullSize.DESTROYER -> org.starficz.combataitweaks.sim.HullClass.DESTROYER
        com.fs.starfarer.api.combat.ShipAPI.HullSize.CRUISER -> org.starficz.combataitweaks.sim.HullClass.CRUISER
        com.fs.starfarer.api.combat.ShipAPI.HullSize.CAPITAL_SHIP -> org.starficz.combataitweaks.sim.HullClass.CAPITAL
        else -> org.starficz.combataitweaks.sim.HullClass.OTHER
    }

    companion object {
        private const val KEY = "CAT_V3_FRAME_VIEW"
        /** Game seconds a ship's reach and closing are kept before being worked out again. */
        private const val FIELD_REFRESH = 1f
        /** Ships and obstacles the view holds, and how near a v3 ship an asteroid must be to count. */
        private const val MAX_VIEW = 1024
        private const val ASTEROID_RANGE = 4000f

        fun of(engine: CombatEngineAPI, now: Float): FrameView {
            val v = engine.customData.getOrPut(KEY) { FrameView() } as FrameView
            if (v.time != now) v.rebuild(engine, now)
            return v
        }
    }
}

/**
 * Turns a desired world velocity and facing into this frame's engine commands, giving the wanted one on each axis and
 * blocking the rest (vanilla's included: they were given in its AI pass this frame and are dropped before processing).
 */
object Drive {
    fun toward(ship: ShipAPI, vx: Float, vy: Float, facing: Float) {
        // the thrust controller (sim/v3/Thrust.kt): the engine commands whose next velocity is closest to the wanted
        // one at the current facing; every other thrust command (vanilla's too) is blocked this frame
        val dt = (com.fs.starfarer.api.Global.getCombatEngine()?.elapsedInLastFrame ?: (1f / 60f)) *
            ship.mutableStats.timeMult.modifiedValue
        val strafe = when (ship.hullSize) {
            ShipAPI.HullSize.FRIGATE -> 1f; ShipAPI.HullSize.DESTROYER -> 0.75f
            ShipAPI.HullSize.CRUISER -> 0.5f; ShipAPI.HullSize.CAPITAL_SHIP -> 0.25f; else -> 1f
        }
        val c = org.starficz.combataitweaks.sim.v3.Thrust.choose(ship.velocity.x, ship.velocity.y, ship.facing, vx, vy,
            ship.acceleration, ship.deceleration, ship.maxSpeed, strafe, dt.coerceAtLeast(1e-3f), tmp)
        cmd(ship, c, org.starficz.combataitweaks.sim.v3.Thrust.ACCELERATE, ShipCommand.ACCELERATE)
        cmd(ship, c, org.starficz.combataitweaks.sim.v3.Thrust.BACKWARDS, ShipCommand.ACCELERATE_BACKWARDS)
        cmd(ship, c, org.starficz.combataitweaks.sim.v3.Thrust.LEFT, ShipCommand.STRAFE_LEFT)
        cmd(ship, c, org.starficz.combataitweaks.sim.v3.Thrust.RIGHT, ShipCommand.STRAFE_RIGHT)
        cmd(ship, c, org.starficz.combataitweaks.sim.v3.Thrust.DECELERATE, ShipCommand.DECELERATE)
        // facing stays vanilla's unless v3Facing: vanilla turns front shields and broadsides to the threats, and the
        // thrust above is worked out from whatever the facing is (n37: v3's facing at the target doubled arc misses)
        if (Tuning.v3Facing >= 0.5f) turn(ship, facing)
    }

    private val tmp = FloatArray(2)

    /** Gives [command] when [bit] is in [chosen], else blocks it (a block drops vanilla's queued one too). */
    private fun cmd(ship: ShipAPI, chosen: Int, bit: Int, command: ShipCommand) {
        if (chosen and bit != 0) ship.giveCommand(command, null, 0) else ship.blockCommandForOneFrame(command)
    }

    /** Turns toward [facing] (degrees; NaN: hold the rotation) without overshooting: brakes at the stopping angle. */
    private fun turn(ship: ShipAPI, facing: Float) {
        if (facing.isNaN()) {
            ship.blockCommandForOneFrame(ShipCommand.TURN_LEFT); ship.blockCommandForOneFrame(ShipCommand.TURN_RIGHT)
            return
        }
        var diff = (facing - ship.facing) % 360f
        if (diff > 180f) diff -= 360f
        if (diff < -180f) diff += 360f
        val acc = ship.turnAcceleration.coerceAtLeast(1f)
        val wanted = Math.signum(diff) * minOf(ship.maxTurnRate, kotlin.math.sqrt(2f * acc * kotlin.math.abs(diff)))
        val w = ship.angularVelocity
        when {
            w < wanted - 1f -> { ship.giveCommand(ShipCommand.TURN_LEFT, null, 0); ship.blockCommandForOneFrame(ShipCommand.TURN_RIGHT) }
            w > wanted + 1f -> { ship.giveCommand(ShipCommand.TURN_RIGHT, null, 0); ship.blockCommandForOneFrame(ShipCommand.TURN_LEFT) }
            else -> { ship.blockCommandForOneFrame(ShipCommand.TURN_LEFT); ship.blockCommandForOneFrame(ShipCommand.TURN_RIGHT) }
        }
    }
}

/** Which ships run v3, and attaching its frame AI to them. Main thread only. */
object V3Ships {
    /** Custom-data key on a v3 ship: its [FrameAI]. */
    const val MARK = "cat_v3"

    /** CAT ships get v3 rather than CombatAIv2 ([Tuning.ai]). */
    fun enabled(): Boolean = Tuning.ai >= 2.5f

    fun of(ship: ShipAPI): FrameAI? = ship.customData[MARK] as? FrameAI

    /**
     * Gives [ship] v3's AI once, on its first frame: a fresh [V3ShipAI] with the config of the AI the game gave it
     * (personality and the rest), so vanilla's part behaves as it would have.
     */
    fun install(engine: CombatEngineAPI, ship: ShipAPI) {
        if (of(ship) != null || engine.playerShip === ship) return
        val current = ship.shipAI ?: return
        val frame = FrameAI(ship)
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

