package org.starficz.combataitweaks.frame

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.combat.CombatEngineAPI
import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.combat.ShipCommand
import com.fs.starfarer.api.combat.WeaponAPI
import com.fs.starfarer.api.combat.WeaponGroupAPI
import com.fs.starfarer.api.loading.MissileSpecAPI
import com.fs.starfarer.combat.ai.attack.AutofireManagerV2
import com.fs.starfarer.combat.entities.Ship
import com.fs.starfarer.combat.systems.WeaponGroup
import com.fs.starfarer.util.IntervalTracker
import org.starficz.combataitweaks.ReflectionUtils.getFieldsMatching
import org.starficz.combataitweaks.capture.captureDamage
import org.starficz.combataitweaks.capture.toKind
import org.starficz.combataitweaks.config.DirectTuning
import org.starficz.combataitweaks.plan.CollisionGuard
import org.starficz.combataitweaks.plan.ControlCommands
import org.starficz.combataitweaks.plan.ControlInput
import org.starficz.combataitweaks.plan.DirectAction
import org.starficz.combataitweaks.plan.DirectController
import org.starficz.combataitweaks.plan.DirectFacing
import org.starficz.combataitweaks.plan.DirectShip
import org.starficz.combataitweaks.plan.FireRole
import org.starficz.combataitweaks.plan.FireRoles
import org.starficz.combataitweaks.plan.FleetShield
import org.starficz.combataitweaks.plan.FluxMode
import org.starficz.combataitweaks.plan.Launches
import org.starficz.combataitweaks.plan.Thrust
import org.starficz.combataitweaks.sim.vanilla.DirectSetup

/**
 * Vanilla's group autofire manager (AutofireManagerV2, inside BasicShipAI's attack module: it switches groups on and
 * off every 0.4-0.7 s, AutofireManagerV2.java:34, 44-237, RC7) blocked on a CAT ship's AI, so the executor's group
 * switching isn't fought (the user's Q1 decision, 2026-11-27): no obfuscated names, the fields found by type.
 * - [Way.TIMER] (option A): the manager's one IntervalTracker replaced by one that never elapses; its method returns at
 *   its interval test (:44-45) before it touches a group.
 * - [Way.MAP] (option B, only when A doesn't find exactly one tracker): its one group map replaced by an empty one; the
 *   group loop does nothing (the attack module keeps its own reference to the original map).
 * - [Way.NONE]: neither; the executor's per-frame re-apply of the stance is the safety net (logged).
 */
object AutofireBlock {
    enum class Way { TIMER, MAP, NONE }

    /** Blocks the manager in [attackModule] (BasicShipAI.getAttackAI()). */
    fun apply(attackModule: Any?): Way {
        if (attackModule == null) return Way.NONE
        val mgr = runCatching {
            attackModule.javaClass.getFieldsMatching().firstNotNullOfOrNull { f -> f.get(attackModule) as? AutofireManagerV2 }
        }.getOrNull() ?: return Way.NONE
        return block(mgr)
    }

    /** Blocks [manager] (an AutofireManagerV2). */
    fun block(manager: Any): Way {
        val c = manager.javaClass
        val timers = runCatching { c.getFieldsMatching(type = IntervalTracker::class.java) }.getOrDefault(emptyList())
        if (timers.size == 1 && runCatching { timers[0].set(manager, IntervalTracker(Float.MAX_VALUE, Float.MAX_VALUE)) }.isSuccess) return Way.TIMER
        val maps = runCatching { c.getFieldsMatching(type = Map::class.java) }.getOrDefault(emptyList())
        if (maps.size == 1 && runCatching { maps[0].set(manager, LinkedHashMap<Any, Any>()) }.isSuccess) return Way.MAP
        return Way.NONE
    }
}

/**
 * The executor's game host for one CAT ship (controller #4, [DirectController], docs/oracle-design.md §4 draft 3):
 * its weapons regrouped once into [FireRole] groups (at install, before its V3ShipAI is built: vanilla's attack module
 * caches per-group info then, AttackAIModule.java:81-86, :1740, RC7), and each frame the action flown: facing, the
 * modulated thrust, the shield (CAT's rule or a bleed), vent, mobility system, the stance by switching groups, the
 * launches by force-fire, vanilla's manual FIRE blocked. Main thread only.
 */
class DirectFrame private constructor(private val ship: ShipAPI, val d: DirectShip, private val weapons: List<WeaponAPI>,
                                      private val roleGroups: Array<WeaponGroupAPI?>) {
    private val log = Global.getLogger(DirectFrame::class.java)
    private val ci = ControlInput()
    private val co = ControlCommands()
    /** The autofire state the executor last set per role (to tell when something else switched a group). */
    private val applied = arrayOfNulls<Boolean>(FireRole.entries.size)
    var blocked = AutofireBlock.Way.NONE
    var reapplied = 0
        private set
    /** The test action's start (combat time) and its base direction. */
    private var start = Float.NaN
    private var base = d.action.move
    /** Focus target this frame. */
    var focus: ShipAPI? = null
        private set
    // a launch's frames: the ship target swapped for a guided missile's spawn, restored before vanilla's next pass
    private var savedTarget: ShipAPI? = null
    private var swapped = false
    /** Weapons still in a launched burst, held on their launch's target and aim point. */
    private val bursting = HashMap<WeaponAPI, Int>()

    fun active(now: Float): Boolean = DirectTuning.directController != 0f && now >= DirectTuning.directFrom

    /** Before vanilla's AI: the ship target as vanilla left it before a launch's swap. */
    fun before() {
        if (swapped) { ship.shipTarget = savedTarget; swapped = false }
    }

    /** One frame of the action (after vanilla's AI). [frame]: the ship's frame AI (its shield rule, facing, mobility test). */
    fun frame(engine: CombatEngineAPI, frame: FrameAI) {
        val now = engine.getTotalElapsedTime(false)
        // the parity test's schedule from directFrom (the sim replays it from the same anchor)
        if (start.isNaN()) { start = DirectTuning.directFrom; d.set(d.action, now); d.action.testFrom = start; d.action.testBase = base }
        d.action.move = DirectAction.testMove(base, now - start)
        val tick = DirectAction.testLaunchTick(start, lastNow, now)
        lastNow = now
        val view = FrameView.of(engine, now)
        val self = view.index(ship.id) ?: return
        val act = d.action
        var t = act.target?.let { view.index(it) } ?: -1
        if (t < 0) t = view.closestEnemy(self)
        val tgt = if (t >= 0) view.ships[t] else null
        focus = tgt
        if (tgt != null) ship.shipTarget = tgt
        fill(view, self, tgt, engine)
        DirectController.control(ci, co)
        // thrust: this frame's modulated commands, every other thrust command blocked (vanilla's too)
        cmd(co.thrust, Thrust.ACCELERATE, ShipCommand.ACCELERATE)
        cmd(co.thrust, Thrust.BACKWARDS, ShipCommand.ACCELERATE_BACKWARDS)
        cmd(co.thrust, Thrust.LEFT, ShipCommand.STRAFE_LEFT)
        cmd(co.thrust, Thrust.RIGHT, ShipCommand.STRAFE_RIGHT)
        ship.blockCommandForOneFrame(ShipCommand.DECELERATE)
        frame.facing.turnTo(co.heading)
        // flux: CAT's shield rule, or a bleed's shield down; vent only at the action's start
        if (act.flux == FluxMode.BLEED) shieldDown() else frame.catShields(engine)
        if (co.vent == 1) ship.giveCommand(ShipCommand.VENT_FLUX, null, 0) else ship.blockCommandForOneFrame(ShipCommand.VENT_FLUX)
        // the mobility system: only on the action (vanilla's system AI held); other systems stay with their AI
        if (frame.mobilitySystem()) {
            if (co.system == 1) ship.giveCommand(ShipCommand.USE_SYSTEM, null, 0) else ship.blockCommandForOneFrame(ShipCommand.USE_SYSTEM)
        }
        if (d.overrides != lastOverrides) {
            lastOverrides = d.overrides
            log.info("CAT direct override t %.2f %s contact %.2f s -> %s".format(now, ship.id, ci.contact, d.flown))
        }
        if (!tick.isNaN() && tgt != null) for (w in weapons) if (w.spec?.projectileSpec is MissileSpecAPI)
            d.addLaunch(org.starficz.combataitweaks.plan.MissileLaunch(w.slot.id, tick, tgt.id))
        fire(engine, now, view)
    }
    private var lastOverrides = 0
    private var lastNow = Float.NEGATIVE_INFINITY

    private fun cmd(chosen: Int, bit: Int, command: ShipCommand) {
        if (chosen and bit != 0) ship.giveCommand(command, null, 0) else ship.blockCommandForOneFrame(command)
    }

    private fun shieldDown() {
        val sh = ship.shield ?: return
        if (ship.fluxTracker.isOverloadedOrVenting) return
        ship.blockCommandForOneFrame(ShipCommand.TOGGLE_SHIELD_OR_PHASE_CLOAK)
        if (sh.isOn) sh.toggleOff()
    }

    /** The controller's inputs from this frame's view: enemies in range, the nearest straight-line collision. */
    private fun fill(view: FrameView, self: Int, tgt: ShipAPI?, engine: CombatEngineAPI) {
        val n = view.ships.size
        d.ensure(n)
        var m = 0
        var cMin = Float.POSITIVE_INFINITY; var cx = 0f; var cy = 0f
        val x = ship.location.x; val y = ship.location.y; val r = ship.collisionRadius
        for (k in 0 until n) {
            if (k == self) continue
            val e = view.ships[k]
            val tc = CollisionGuard.contact(x, y, ship.velocity.x, ship.velocity.y, r, e.location.x, e.location.y, e.velocity.x, e.velocity.y, e.collisionRadius)
            if (tc < cMin) { cMin = tc; cx = e.location.x; cy = e.location.y }
            if (e.owner == ship.owner || e.owner !in 0..1) continue
            d.ex[m] = e.location.x; d.ey[m] = e.location.y
            val dist = kotlin.math.hypot(e.location.x - x, e.location.y - y)
            d.inRange[m] = DirectFacing.inRange(dist, d.gunRange, r, e.collisionRadius)
            m++
        }
        d.n = m
        ci.direct = d
        ci.selfX = x; ci.selfY = y; ci.facing = ship.facing
        ci.focusX = tgt?.location?.x ?: Float.NaN; ci.focusY = tgt?.location?.y ?: Float.NaN
        val sh = ship.shield
        ci.spreadArc = if (sh != null && sh.type == com.fs.starfarer.api.combat.ShieldAPI.ShieldType.FRONT) sh.arc else d.dpsWidth
        ci.accel = ship.acceleration; ci.decel = ship.deceleration
        ci.strafe = when (ship.hullSize) {
            ShipAPI.HullSize.FRIGATE -> 1f; ShipAPI.HullSize.DESTROYER -> 0.75f
            ShipAPI.HullSize.CRUISER -> 0.5f; ShipAPI.HullSize.CAPITAL_SHIP -> 0.25f; else -> 0.75f
        }
        ci.dt = (engine.elapsedInLastFrame * ship.mutableStats.timeMult.modifiedValue).coerceAtLeast(1e-3f)
        ci.contact = cMin; ci.contactX = cx; ci.contactY = cy
    }

    /** The stance by switching the role groups, vanilla's manual fire blocked, the launches. */
    private fun fire(engine: CombatEngineAPI, now: Float, view: FrameView) {
        ship.blockCommandForOneFrame(ShipCommand.FIRE)
        for (r in FireRole.entries) {
            val g = roleGroups[r.ordinal] ?: continue
            val want = r.on(d.action.fire)
            val was = applied[r.ordinal]
            if (was != null && g.isAutofiring != was) {
                reapplied++
                log.info("CAT direct reapply t %.2f %s role %s (switched outside the executor; autofire block %s)".format(now, ship.id, r, blocked))
            }
            if (g.isAutofiring != want) { if (want) g.toggleOn() else g.toggleOff() }
            applied[r.ordinal] = want
        }
        launches(now, view)
    }

    private val aim = FloatArray(2)

    /**
     * Missile launches: from the aim lead before its time the ship's mouse target (the point non-autofired turrets aim
     * at, WeaponGroup.java:315-327) is the launch's lead point, the shield's aim kept by a shield target override (vanilla's
     * omni shield AI aims through the mouse target too, J.java:230-257); at its time, the first frame the weapon is ready
     * it is force-fired with the ship target swapped to the launch's for that frame (a guided missile takes the ship
     * target at spawn, MissileAI.java:47), and again on each frame of its burst; not ready within the late window:
     * dropped. Fires (with their delay) and drops are logged.
     */
    private fun launches(now: Float, view: FrameView) {
        val ls = d.action.launches
        val st = d.launchState
        var aimSet = false
        val mt = ship.mouseTarget
        // a launched burst still firing: its target and aim held
        val it = bursting.entries.iterator()
        while (it.hasNext()) {
            val (w, j) = it.next()
            val tg = view.index(ls[j].target)?.let { view.ships[it] }
            if (!w.isInBurst || tg == null) { it.remove(); continue }
            hold(w, tg, mt, true); aimSet = true
        }
        for (j in ls.indices) {
            if (st[j] != 0) continue
            val l = ls[j]
            val w = weapons.firstOrNull { it.slot.id == l.slotId }
            val tg = view.index(l.target)?.let { view.ships[it] }
            if (w == null || tg == null) { st[j] = 2; log.info("CAT direct drop t %.2f %s %s: %s".format(now, ship.id, l.slotId, if (w == null) "no weapon" else "no target")); continue }
            val ready = !w.isDisabled && !w.isFiring && (!w.usesAmmo() || w.ammo > 0)
            when (Launches.decide(now, l.time, ready)) {
                Launches.AIM -> if (!aimSet) { hold(w, tg, mt, false); aimSet = true }
                Launches.FIRE -> {
                    hold(w, tg, mt, true); aimSet = true
                    w.setForceFireOneFrame(true)
                    st[j] = 1; d.launchFiredAt[j] = now
                    bursting[w] = j
                    log.info("CAT direct fire t %.2f %s %s at %s planned %.2f late %.2f".format(now, ship.id, l.slotId, l.target, l.time, now - l.time))
                }
                Launches.DROP -> { st[j] = 2; log.info("CAT direct drop t %.2f %s %s: not ready %.2f s after its time".format(now, ship.id, l.slotId, now - l.time)) }
                else -> {}
            }
        }
    }

    /**
     * The launch's aim point on [tg] as the mouse target (the shield's aim kept); [swap]: a fire or burst frame, the ship
     * target swapped to [tg] for it (restored before vanilla's next pass).
     */
    private fun hold(w: WeaponAPI, tg: ShipAPI, mt: org.lwjgl.util.vector.Vector2f, swap: Boolean) {
        ship.setShieldTargetOverride(mt.x, mt.y)
        Launches.lead(w.location.x, w.location.y, tg.location.x, tg.location.y, tg.velocity.x, tg.velocity.y, w.projectileSpeed, aim)
        mt.set(aim[0], aim[1])
        if (swap && ship.shipTarget !== tg) {
            if (!swapped) { savedTarget = ship.shipTarget; swapped = true }
            ship.shipTarget = tg
        }
    }

    companion object {
        /**
         * The executor for [ship] (not the player's flagship): its best-dps angle and fire roles from the capture's own
         * conversion ([captureDamage]: the very weapons and defences the sim reads; [DirectSetup] the shared rule), the
         * enemy fleet the live, shielded enemy ships on the field; its weapons regrouped into role groups (new groups
         * added when it has fewer, Ship.addGroup); null when it has no weapon groups.
         */
        fun setup(engine: CombatEngineAPI, ship: ShipAPI): DirectFrame? {
            val log = Global.getLogger(DirectFrame::class.java)
            val enemies = engine.ships.filter { it.owner != ship.owner && it.owner in 0..1 && !it.isFighter && !it.isStationModule && it.isAlive && !it.isHulk }
            val inputs = engine.captureDamage((enemies.map { it.id } + ship.id).toSet())
            val shooter = inputs.shooterById[ship.id]
            val defs = enemies.mapNotNull { inputs.defenses[it.id] }
            val setup = DirectSetup.of(shooter?.weapons ?: emptyList(), defs, inputs.rules.shieldMult)
            val d = DirectShip(ship.id)
            d.offset = setup.best.offset; d.dpsWidth = setup.best.width; d.gunRange = setup.gunRange
            d.set(DirectAction.fromTuning(), 0f)
            // every grouped weapon's role: the capture's when it has the weapon (by slot), else the same rule on the spot
            val groups = ship.weaponGroupsCopy
            if (groups.isEmpty()) return null
            val ws = groups.flatMap { it.weaponsCopy }
            val bySlot = HashMap<String, FireRole>()
            shooter?.weapons?.forEachIndexed { k, w -> bySlot[w.slotId] = setup.roles[k] }
            val roles = Array(ws.size) { k -> bySlot[ws[k].slot.id] ?: roleOnTheSpot(ws[k], setup.fleet) }
            d.roles = roles
            val layout = FireRoles.layout(roles)
            val need = layout.count { it >= 0 }
            var added = 0
            while (ship.weaponGroupsCopy.size < need) { (ship as Ship).addGroup(WeaponGroup()); added++ }
            val all = ship.weaponGroupsCopy
            for (k in ws.indices) {
                val w = ws[k]
                val to = all[layout[roles[k].ordinal]]
                val from = ship.getWeaponGroupFor(w) ?: continue
                if (from === to) continue
                from.removeWeapon(from.weaponsCopy.indexOf(w))
                to.addWeaponAPI(w)
            }
            val roleGroups = Array(FireRole.entries.size) { r -> layout[r].takeIf { it >= 0 }?.let { all[it] } }
            log.info("CAT direct regroup %s: %d weapons, roles %s, groups %d -> %d (added %d), offset %.0f width %.0f, shielded enemies %d".format(
                ship.id, ws.size, FireRole.entries.joinToString(",") { r -> "${r.name}=${roles.count { it == r }}" },
                groups.size, all.size, added, d.offset, d.dpsWidth, setup.fleet.shielded))
            return DirectFrame(ship, d, ws, roleGroups)
        }

        /** A grouped weapon the capture leaves out (PD_ONLY, empty magazines): the rule on its live values. */
        private fun roleOnTheSpot(w: WeaponAPI, fleet: FleetShield): FireRole {
            val pd = (w.hasAIHint(WeaponAPI.AIHints.PD) || w.hasAIHint(WeaponAPI.AIHints.PD_ONLY)) &&
                !w.hasAIHint(WeaponAPI.AIHints.PD_ALSO) && !w.hasAIHint(WeaponAPI.AIHints.STRIKE)
            val missile = w.spec?.projectileSpec is MissileSpecAPI
            val del = when { w.isBeam -> FleetShield.BEAM; missile -> FleetShield.MISSILE; else -> FleetShield.PROJECTILE }
            val fpd = runCatching { w.spec.derivedStats.fluxPerDam }.getOrNull() ?: -1f
            return FireRoles.of(pd, missile, w.fluxCostToFire, fpd, w.damageType.toKind().ordinal, del, fleet)
        }
    }
}
