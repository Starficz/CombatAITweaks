package org.starficz.combataitweaks.decide

import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.combat.ShipCommand
import com.fs.starfarer.api.combat.ShipSystemAPI
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags
import org.starficz.combataitweaks.CombatAIConfig
import org.starficz.combataitweaks.predictor.DamageOutlook

/**
 * Owns the ship's vent decision (plan §8.1, §8.4). Main thread, every decision tick.
 *
 * With fresh predictions CAT decides: it vents when [VentRule] says so, and otherwise sets DO_NOT_VENT, which
 * switches off vanilla's own vent logic (threat evaluator, retreat and flux-dump maneuvers). Without fresh
 * predictions it sets nothing and vanilla vents as usual.
 */
class VentController(private val ship: ShipAPI, private val config: CombatAIConfig) {

    /** The latest decision (vent or not), for the trace. */
    var latest: VentChoice? = null
        private set

    /** The vent CAT ordered, while it lasts; null for vents vanilla started or when not venting. */
    var activeVent: VentChoice? = null
        private set

    private var ventOrderedAt = -1f

    /** While venting: hold position (safe vent chosen in place) instead of backing off. */
    val holdWhileVenting: Boolean
        get() = activeVent?.let { it.safe && it.option?.name == HOLD } == true

    /**
     * @param hold the hold-position branch; [backOff] the branch moving the way v1 backs off (may be null).
     */
    fun execute(now: Float, hold: DamageOutlook?, backOff: DamageOutlook?) {
        val tracker = ship.fluxTracker
        if (tracker.isVenting) {
            publish()
            return
        }
        if (activeVent != null && now - ventOrderedAt > ORDER_GRACE) activeVent = null

        // the commit plan: its VENT order only says the planned vent is due. Every vent, advancing, retreating or
        // planned, is the vent rule's below: safe on the single-ship branches (the user, 2026-11-16). The old direct
        // vent (commitVentDirect) vents on the order alone
        val order = com.fs.starfarer.api.Global.getCombatEngine()?.let {
            org.starficz.combataitweaks.predictor.PredictorManager.getInstance(it).commitOrderOf(ship, now)
        }
        // the same floor as the plan's: a stale VENT order on a ship that has dissipated below it doesn't vent
        if (org.starficz.combataitweaks.sim.Tuning.commitVentDirect >= 0.5f &&
            order == org.starficz.combataitweaks.sim.CommitOrder.VENT && ventBlocker() == null && tracker.fluxLevel > 0.02f &&
            tracker.timeToVent >= org.starficz.combataitweaks.sim.Tuning.commitMinVentSeconds - 1e-4f) {
            val choice = VentChoice(true, false, VentOption(BACK_OFF, 0f, 0f, 0f, 0f), "VENT commit plan")
            latest = choice
            ship.giveCommand(ShipCommand.VENT_FLUX, null, 0)
            activeVent = choice
            ventOrderedAt = now
            publish()
            return
        }
        if (order == org.starficz.combataitweaks.sim.CommitOrder.ADVANCE &&
            org.starficz.combataitweaks.sim.Tuning.commitVentAdvance < 0.5f) {
            latest = VentChoice(false, false, null, "no vent: commit plan advances")
            ship.aiFlags.setFlag(AIFlags.DO_NOT_VENT, FLAG_DURATION)
            publish()
            return
        }

        val window = ventWindow()
        val single = listOfNotNull(
            hold?.takeIf { now - it.startTime <= MAX_AGE }?.ventOption(HOLD, now, window),
            backOff?.takeIf { now - it.startTime <= MAX_AGE }?.ventOption(BACK_OFF, now, window),
        )
        // the fleet vent check (ventCheckFleet): retreating and venting now on vanilla's default targeting instead of
        // the single-ship worst case, when the newest plan has one for this ship. Same rule, same limits
        val fleetCheck = if (org.starficz.combataitweaks.sim.Tuning.ventCheckFleet >= 0.5f) {
            com.fs.starfarer.api.Global.getCombatEngine()?.let {
                org.starficz.combataitweaks.predictor.PredictorManager.getInstance(it).fleetOutlook(now)?.ventChecks?.get(ship.id)
            }
        } else null
        // blended with the single-ship worst case (ventCheckBlend); both are kept in the trace line so the blend can
        // be calibrated against what the vents really lost
        val worst = single.firstOrNull { it.name == BACK_OFF }
        val blend = org.starficz.combataitweaks.sim.Tuning.ventCheckBlend.coerceIn(0f, 1f)
        checks = if (fleetCheck == null) null else "fleet h/a %.0f/%.0f worst h/a %s".format(fleetCheck[0], fleetCheck[1],
            worst?.let { "%.0f/%.0f".format(it.ventHull, it.ventArmor) } ?: "-")
        val options = if (fleetCheck == null) single else {
            val w = if (worst == null) 0f else blend
            listOf(VentOption(BACK_OFF, fleetCheck[1] * (1f - w) + (worst?.ventArmor ?: 0f) * w,
                fleetCheck[0] * (1f - w) + (worst?.ventHull ?: 0f) * w,
                worst?.stayArmor ?: 0f, worst?.stayHull ?: 0f, worst?.stayOverloadsIn ?: -1f))
        }
        if (options.isEmpty()) {
            // no fresh prediction: vanilla keeps its own vent logic
            latest = null
            publish()
            return
        }

        var choice = VentRule.decide(VentInputs(
            fluxLevel = tracker.fluxLevel,
            hullLevel = ship.hullLevel,
            armorRating = ship.armorGrid.armorRating,
            maxHull = ship.maxHitpoints,
            blockedBy = ventBlocker(),
            window = window,
            minVentLevel = config.minVentLevel,
            maxArmorDamageLevelToVent = config.maxArmorDamageLevelToVent,
            maxHullDamageLevelToVent = config.maxHullDamageLevelToVent,
            stopVentingBelowHullLevel = config.stopVentingBelowHullLevel,
            options = options,
            inContact = inContact(),
            ventSeconds = tracker.timeToVent,
            inFight = org.starficz.combataitweaks.sim.Tuning.ventLevelOutOfFight <= 0f || inFight(),
        ))
        // greedy vents (ventGreedy): vent when venting now loses less over the horizon than flying the plan, past the
        // safety limits; not past a blocker or the minimum vent length in a fight
        if (!choice.vent && org.starficz.combataitweaks.sim.Tuning.ventGreedy >= 0.5f && fleetCheck != null &&
            fleetCheck.size >= 7 && ventBlocker() == null && tracker.fluxLevel > 0.05f) {
            val w = org.starficz.combataitweaks.sim.Tuning.hullWeight
            val ventCost = fleetCheck[3] * w + fleetCheck[4]
            val planCost = fleetCheck[5] * w + fleetCheck[6]
            val longEnough = tracker.timeToVent >= org.starficz.combataitweaks.sim.Tuning.minVentSeconds ||
                (org.starficz.combataitweaks.sim.Tuning.ventLevelOutOfFight > 0f && !inFight())
            // only a healthy ship, and only when venting now isn't forecast to cost half its hull
            val healthy = ship.hullLevel >= org.starficz.combataitweaks.sim.Tuning.ventGreedyMinHull
            val survives = fleetCheck[0] < org.starficz.combataitweaks.sim.Tuning.ventGreedyMaxLoss * ship.hitpoints
            // the commit plan's high-flux choice (highFluxDefense) may pick the vent over shield on and a drop cycle
            val hfVent = org.starficz.combataitweaks.sim.Tuning.highFluxDefense >= 0.5f &&
                (ship.customData[ShieldController.HIGH_FLUX_TRACE] as? String)?.startsWith("VENT") == true
            if ((planCost > 1f && ventCost < planCost || hfVent) && longEnough && healthy && survives) {
                choice = VentChoice(true, false, options.firstOrNull { it.name == BACK_OFF } ?: options.first(),
                    "VENT greedy: vent %.0f < plan %.0f".format(ventCost, planCost))
            }
        }
        latest = choice
        if (choice.vent) {
            ship.giveCommand(ShipCommand.VENT_FLUX, null, 0)
            activeVent = choice
            ventOrderedAt = now
        } else {
            ship.aiFlags.setFlag(AIFlags.DO_NOT_VENT, FLAG_DURATION)
        }
        publish()
    }

    /**
     * Every frame: keeps vanilla's own vent logic off while the latest decision is "no vent". Decisions run every
     * 0.05-0.1 s and the flag lasts 0.1 s, so without this it can lapse for a frame and let vanilla vent.
     */
    fun holdOff() {
        if (latest?.vent == false && !ship.fluxTracker.isVenting) ship.aiFlags.setFlag(AIFlags.DO_NOT_VENT, FLAG_DURATION)
    }

    /** An enemy ship (not a fighter) is within the longest non-missile weapon's range, to its edge. */
    private fun inContact(): Boolean {
        if (org.starficz.combataitweaks.sim.Tuning.ventLevelInContact <= 0f) return false
        var reach = 0f
        for (w in ship.allWeapons) {
            if (w.isDecorative || w.slot.isDecorative || w.type == com.fs.starfarer.api.combat.WeaponAPI.WeaponType.MISSILE) continue
            if (w.range > reach) reach = w.range
        }
        val engine = com.fs.starfarer.api.Global.getCombatEngine() ?: return false
        for (e in engine.ships) {
            if (e.owner == ship.owner || e.owner > 1 || e.isFighter || e.isHulk || !e.isAlive) continue
            val r = reach + e.collisionRadius
            val dx = e.location.x - ship.location.x; val dy = e.location.y - ship.location.y
            if (dx * dx + dy * dy <= r * r) return true
        }
        return false
    }

    /**
     * An enemy ship (not a fighter) is within either side's longest non-missile gun range, edge to edge: one of them
     * can fire on the other now, so a vent costs firing time.
     */
    private fun inFight(): Boolean {
        val own = gunReach(ship)
        val engine = com.fs.starfarer.api.Global.getCombatEngine() ?: return true
        for (e in engine.ships) {
            if (e.owner == ship.owner || e.owner > 1 || e.isFighter || e.isHulk || !e.isAlive) continue
            val r = maxOf(own, gunReach(e)) + e.collisionRadius + ship.collisionRadius
            val dx = e.location.x - ship.location.x; val dy = e.location.y - ship.location.y
            if (dx * dx + dy * dy <= r * r) return true
        }
        return false
    }

    private fun gunReach(s: com.fs.starfarer.api.combat.ShipAPI): Float {
        var reach = 0f
        for (w in s.allWeapons) {
            if (w.isDecorative || w.slot.isDecorative || w.type == com.fs.starfarer.api.combat.WeaponAPI.WeaponType.MISSILE) continue
            if (w.range > reach) reach = w.range
        }
        return reach
    }

    /** Vent window W = time to vent + shield raise time + buffer (plan §8.1). */
    private fun ventWindow(): Float {
        val raise = ship.shield?.let {
            if (it.arc > 0f) it.unfoldTime * (config.safeShieldArc / it.arc).coerceIn(0f, 1f) else 0f
        } ?: 0f
        return ship.fluxTracker.timeToVent + raise + maxOf(config.bufferTime, org.starficz.combataitweaks.sim.Tuning.ventBuffer)
    }

    /** Why the ship can't vent now: mid-burst, during a non-toggle system, overloaded or phased; null if it can. */
    private fun ventBlocker(): String? {
        if (ship.fluxTracker.isOverloadedOrVenting) return "overloaded or venting"
        if (ship.isPhased) return "phased"
        ship.usableWeapons.firstOrNull { it.isInBurst }?.let { return "${it.id} mid-burst" }
        val system = ship.system
        if (system != null && !system.specAPI.isToggle &&
            (system.isOn || system.isChargeup || system.state == ShipSystemAPI.SystemState.ACTIVE)) {
            return "system ${system.id} active"
        }
        // a damper in the right-click slot (Vanguard) forbids venting while it is on
        val right = ship.phaseCloak
        if (right != null && right.specAPI?.isPhaseCloak != true && right.isOn && right.specAPI?.isVentingAllowed == false) {
            return "system ${right.id} active"
        }
        return null
    }

    /** The fleet and worst-case vent checks behind the latest decision, for the trace (ventCheckFleet). */
    private var checks: String? = null

    private fun publish() {
        ship.setCustomData(TRACE, latest?.reason?.let { r -> checks?.let { "$r [$it]" } ?: r })
        ship.setCustomData(ACTIVE_VENT, activeVent)
    }

    companion object {
        const val HOLD = "HOLD"
        const val BACK_OFF = "BACK_OFF"
        /** Custom-data keys: the latest decision's reason line, and the vent CAT ordered (a [VentChoice]). */
        const val TRACE = "CAT_VENT_TRACE"
        const val ACTIVE_VENT = "CAT_ACTIVE_VENT"
        /** Predictions older than this count as missing (plan §9). */
        const val MAX_AGE = 0.5f
        private const val FLAG_DURATION = 0.1f
        /** How long a vent order may take to show up as venting before it counts as refused. */
        private const val ORDER_GRACE = 0.3f
    }
}
