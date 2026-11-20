package org.starficz.combataitweaks.sim.weapons

import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import org.starficz.combataitweaks.plan.*
import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.model.*

/**
 * One shooter's weapons on autofire over several targets (plan §13.1). Translation of obfuscated code: vanilla's
 * autofire AI (`com.fs.starfarer.combat.ai.P`, an AutofireAIPlugin) re-chooses each weapon's target every 0.25–0.5 s:
 * 1. the ship's own target, whenever it is in range and arc;
 * 2. else the current target while it stays in range and arc;
 * 3. else the enemy in range and arc that needs the least turn from the weapon's current angle.
 *
 * `STRIKE` weapons skip frigates unless they are also `USE_VS_FRIGATES`. Left out: PD against missiles, the friendly
 * line-of-fire check, and fighters as targets (only ships with captured defences are [targets]).
 *
 * @param targets one [FireControl] per enemy ship, collecting what this shooter's weapons do to it.
 * @param shipTarget index in [targets] of the ship's own target, or -1. Settable: the fleet forecast ([FleetSim]) moves
 * it to the ship's nearest enemy as that changes.
 */
class Volley(
    private val shooter: SimShooter,
    private val timeline: Timeline,
    private val targets: List<FireControl>,
    var shipTarget: Int,
    /** Vanilla's fire discipline for a ship its own AI fires (null: everything fires until the flux bar is full). */
    private val discipline: FireDiscipline? = null,
    /** Fire a weapon-boosting system whenever it is ready and a boosted weapon could fire (vanilla AI does). */
    autoUseSystem: Boolean = false,
) {
    private val gunnery = Gunnery(shooter, timeline, autoUseSystem)
    /** The shooter's time mult this step (a phase ship's changes as it cloaks). */
    var timeMult: Float
        get() = gunnery.timeMult
        set(v) { gunnery.timeMult = v }
    private val weapons = shooter.weapons
    private val current = IntArray(weapons.size) { -1 }
    private val sinkOf: (Int) -> FireControl? = { k -> current[k].let { if (it < 0) null else targets[it] } }
    private val enabled = if (discipline != null) BooleanArray(weapons.size) { true } else null

    /** Weapon [k]'s target index in [targets], or -1. */
    fun targetOf(k: Int): Int = current[k]

    fun cycling(k: Int): Boolean = gunnery.cycling(k)

    /** Weapon [k]'s cooldown left and ammo now (the attack module's candidate test). */
    fun cooldownLeft(k: Int): Float = gunnery.cooldownLeft(k)
    fun ammoLeft(k: Int): Int = gunnery.ammoLeft(k)

    /** [SimDebug]: weapon [k]'s barrel angle (ship-local) and gunnery state. */
    fun debugWeapon(k: Int): String = "ang %.0f %s".format(gunnery.angle(k), gunnery.debugState(k))

    /** Whether the fire discipline has weapon [k] on autofire (true without a discipline). */
    fun autofireOn(k: Int): Boolean = enabled?.get(k) ?: true

    /** Weapons held off ships this step (the vanilla sim: PD busy with missiles); null: none. */
    var hold: BooleanArray? = null
    /** Weapons fired this step whatever the discipline says (the vanilla sim: a ship-AI missile volley); null: none. */
    var force: BooleanArray? = null
    /**
     * Targets (indices into its targets) whose line of fire an ally blocks (vanilla's friendly-fire hold,
     * docs/vanilla-ai/gunnery.md §6): weapons whose shots can hit allies ([SimWeapon.friendlyFire]: projectiles and,
     * since n58, missiles; not beams) hold on them. Null: none.
     */
    var blocked: BooleanArray? = null
    /**
     * Per weapon, a target index it engages before the ship's own (the vanilla sim: a ship-AI missile volley at the
     * attack module's chosen target), -1 none; null: none. [aimPending] re-targets on the next step.
     */
    var aimAt: IntArray? = null
    var aimPending = false
    /**
     * Vanilla's DO_NOT_USE_FLUX on the ship this step (the vanilla sim sets it): autofire switches off every group
     * with a flux-using weapon (AutofireManagerV2.java:88, :231, RC7) and leaves the rest as they were.
     */
    var noFlux = false
    /**
     * Vanilla's DO_NOT_AUTOFIRE_NON_ESSENTIAL_GROUPS on the ship this step (the vanilla sim sets it from the vent
     * module's B back-off, new.java:446-448, RC7): a flux-using group that doesn't fit the budget goes off at once
     * (AutofireManagerV2.java:149-152). (AttackAIModule.java:195-198 also sets it, but its latch starts true and is never
     * cleared, so that site is dead code.)
     */
    var nonEssential = false
    /** The ship's own max speed + 20 is over its target's, or the target is a fighter (V2:203; true: unknown). */
    var slowerTarget = true
    /** Flux per second its phase cloak or system drinks this step (V2:57-63: out of the net dissipation). */
    var fluxDrain = 0f
    /** Phased this step (V2:69: hard-flux mode counts it as a shield). */
    var phased = false
    /** A hostile missile threatens the ship (V2 :89 `var3`, the collision module's missile danger): PD groups stay on. */
    var missileNear = false
    private val merged = BooleanArray(weapons.size)
    private val inBurst = BooleanArray(weapons.size)

    fun step(i: Int, gate: FluxGate) {
        if (i % RETARGET_STEPS == 0 || aimPending) { retarget(i); aimPending = false }
        if (discipline != null && i % FireDiscipline.EVERY_STEPS == 0) {
            val t = if (shipTarget >= 0) targets[shipTarget].target.hullClass else null
            for (k in weapons.indices) inBurst[k] = gunnery.inBurst(k)
            discipline.drain = fluxDrain; discipline.phased = phased; discipline.missileNear = missileNear
            discipline.nonEssential = nonEssential; discipline.slower = slowerTarget
            discipline.toggle(weapons, gate, t, enabled!!, noFlux, inBurst)
        }
        val h = hold
        val f = force
        val b = blocked
        if (h == null && f == null && b == null) gunnery.step(i, gate, sinkOf, enabled)
        else {
            for (k in weapons.indices) {
                val w = weapons[k]
                val lineBlocked = b != null && current[k] >= 0 && b[current[k]] && w.friendlyFire &&
                    (w.mode == FireMode.PROJECTILE || w.mode == FireMode.GUIDED_MISSILE)
                merged[k] = (f != null && f[k] && !lineBlocked) || ((enabled?.get(k) ?: true) && !(h != null && h[k]) && !lineBlocked)
            }
            gunnery.step(i, gate, sinkOf, merged)
        }
    }

    private fun retarget(i: Int) {
        val sx = timeline.x[i]; val sy = timeline.y[i]; val sf = timeline.facing[i]
        val aim = aimAt
        for (k in weapons.indices) {
            val ov = aim?.get(k) ?: -1
            if (ov >= 0 && fits(k, targets[ov], i, sx, sy, sf) >= 0f) { current[k] = ov; continue }
            if (shipTarget >= 0 && fits(k, targets[shipTarget], i, sx, sy, sf) >= 0f) { current[k] = shipTarget; continue }
            val cur = current[k]
            if (cur >= 0 && fits(k, targets[cur], i, sx, sy, sf) >= 0f) continue
            var best = -1
            var bestTurn = Float.MAX_VALUE
            for (t in targets.indices) {
                val bearing = fits(k, targets[t], i, sx, sy, sf)
                if (bearing < 0f) continue
                val turn = abs(shortestRotation(gunnery.angle(k), bearing - 360f))
                if (turn < bestTurn) { bestTurn = turn; best = t }
            }
            current[k] = best
        }
    }

    /**
     * Whether weapon [k] can engage [t] at step [i]: in range (its range now, + the target's radius) and arc. Returns the
     * ship-local bearing to it + 360 (so always >= 0), or -1 when it can't.
     */
    private fun fits(k: Int, t: FireControl, i: Int, sx: Float, sy: Float, sf: Float): Float {
        val w = weapons[k]
        if (t.gone) return -1f
        if (w.strike && !w.vsFrigates && t.target.hullClass == HullClass.FRIGATE) return -1f
        // fighters (gunnery.md §5): not for STRIKE weapons (unless PD), nor ammo-limited missiles (unless they don't aim
        // or are PD)
        if (t.target.hullClass == HullClass.FIGHTER) {
            if (w.strike && !w.pd) return -1f
            if (w.missile != null && w.ammo >= 0 && !w.noAim && !w.pd) return -1f
        }
        val dx = t.targetTimeline.x[i] - sx; val dy = t.targetTimeline.y[i] - sy
        val dist = sqrt(dx * dx + dy * dy)
        val r = t.target.hitRadius
        if (dist > gunnery.range(k) + r) return -1f
        val local = shortestRotation(sf, angleOf(dx, dy))
        if (!w.noAim) {
            val off = abs(shortestRotation(w.slotAngle, local))
            // inside the arc itself the target's angular radius (>= 0) can't put it out: asin only near the edges
            if (!(off <= w.arc / 2f && r >= 0f)) {
                // the angular radius is at most 90 (asin <= pi/2; 90.001 covers float rounding): a target further off
                // than that is out without the asin (perf: most targets of most weapons are out of arc)
                if (off > w.arc / 2f + 90.001f) return -1f
                val angularRadius = if (dist > r) asin(r / dist) * RAD_TO_DEG else 90f
                if (off > w.arc / 2f + angularRadius) return -1f
            }
        }
        return local + 360f
    }

    companion object {
        /** Vanilla re-chooses every 0.25–0.5 s; the sim every 0.4 s. */
        const val RETARGET_STEPS = 8
    }
}

/**
 * The vanilla sim's per-step inputs to [a]'s autofire discipline (AutofireManagerV2, RC7): its target's speed against
 * its own (+0.25 threshold), the flux its phase cloak and mobility system drink (net dissipation), phased (hard-flux
 * mode) and DO_NOT_AUTOFIRE_NON_ESSENTIAL_GROUPS. The missile threat is set with the PD hold.
 */
internal fun VanillaSim.autofireState(g: VanillaSim.Gun, a: VanillaSim.Agent, time: Float) {
    val v = g.volley
    val t = if (a.target >= 0) agents[a.target] else null
    v.slowerTarget = t == null || a.lim.maxSpeed + 20f > t.lim.maxSpeed
    val st = a.stepper
    val run = a.mob
    v.phased = a.phased
    v.fluxDrain = (if (a.phased && st != null) st.phaseUpkeep else 0f) +
        (if (run != null && run.on) run.info.fluxPerSecond else 0f)
    v.nonEssential = time < a.nonEssentialUntil
}

/**
 * Vanilla's autofire flux discipline for ships its AI fires (translation of obfuscated code:
 * `combat.ai.attack.AutofireManagerV2`, every 0.4–0.7 s per weapon group; the sim treats each weapon as a group
 * and re-decides every 0.5 s):
 * - weapons that cost no flux always fire (vanilla: while flux < 0.95);
 * - cheapest first, weapons whose sustained flux fits in half the net dissipation (dissipation - shield upkeep)
 *   always fire;
 * - the rest: off with less than 10 s of firing left in the free flux; else off above a flux level threshold and
 *   back on 0.1 below it. The threshold is 0.2, + 0.07 x (own size - target size + 1) when the target is at least
 *   the ship's size, + 0.25 against a slower target ([bonus]: the caller decides). Left out: - 5 x recent damage.
 *
 * With [vanilla] (the vanilla sim; docs/vanilla-ai/shields.md §5.2, AutofireManagerV2:36-231): weapons in index
 * order; the budget share is max(0.1, 0.5 - slope) of the net dissipation (upkeep only while the shield is up), slope
 * = the flux level's regression slope over the last 5 s; hard-flux mode (flux < 0.9, all of it hard and the shield up,
 * or no shield; net > 0) gives a share of 2 and fires a weapon that still doesn't fit when one shot costs under 0.33
 * of the free flux; a weapon already firing stays on while the slope is negative; the threshold is lowered by 5 x
 * slope and gets the +0.25 (own speed + 20 > the threat's, assumed) whenever the target is at least the ship's size.
 * (n43 seed 8: the sim's Odyssey held its 1092-range energy gun off above 0.2 flux; the real one, its flux all hard
 * under fire, fired it at 0.59-0.70.)
 */
class FireDiscipline(
    private val ownClass: HullClass,
    private val dissipation: Float,
    private val upkeep: Float,
    /** Added to the threshold: [SLOWER_TARGET] for enemies (conservative: they fire as long as vanilla ever does). */
    private val bonus: Float = 0f,
    /** Vanilla's full rule (see above); false: the older simplified one. */
    private val vanilla: Boolean = false,
    /** No shield (and not a phase ship): hard-flux mode whenever flux < 0.9 and net > 0. */
    private val shieldless: Boolean = false,
) {
    // the flux level at the last [SLOPE_SAMPLES] decisions (every 0.5 s: 5 s), for the slope
    private val history = FloatArray(SLOPE_SAMPLES)
    private var samples = 0

    /** Least-squares slope (per second) of the flux level over the recorded decisions. */
    private fun slope(): Float {
        val n = min(samples, SLOPE_SAMPLES)
        if (n < 2) return 0f
        val dt = EVERY_STEPS * DT
        var sx = 0f; var sy = 0f; var sxx = 0f; var sxy = 0f
        for (j in 0 until n) {
            val x = j * dt
            val y = history[(samples - n + j) % SLOPE_SAMPLES]
            sx += x; sy += y; sxx += x * x; sxy += x * y
        }
        val den = n * sxx - sx * sx
        return if (den <= 0f) 0f else (n * sxy - sx * sy) / den
    }

    // the weapons by sustained flux cost, cheapest first: sorted once per weapon list (it doesn't change)
    private var orderOf: List<SimWeapon>? = null
    /** Whether [toggle] has run: a missile starts off unless the ship is already over the threshold. */
    private var toggled = false
    private var order = IntArray(0)
    private var costs = FloatArray(0)

    private fun orderFor(weapons: List<SimWeapon>): IntArray {
        if (orderOf === weapons) return order
        val n = weapons.size
        val c = FloatArray(n) { perSecond(weapons[it]) }
        val o = IntArray(n) { it }
        // insertion sort: stable like sortedBy, and a ship has few weapons
        for (a in 1 until n) {
            val k = o[a]
            var b = a - 1
            while (b >= 0 && c[o[b]] > c[k]) { o[b + 1] = o[b]; b-- }
            o[b + 1] = k
        }
        orderOf = weapons; order = o; costs = c
        return o
    }

    /** The ship's state for the vanilla rule this decision (set by [Volley]; see its fields of the same meaning). */
    var drain = 0f
    var phased = false
    var missileNear = false
    var nonEssential = false
    var slower = true

    fun toggle(weapons: List<SimWeapon>, gate: FluxGate, target: HullClass?, enabled: BooleanArray, noFlux: Boolean = false,
               inBurst: BooleanArray? = null) {
        if (vanilla) { toggleVanilla(weapons, gate, target, enabled, noFlux, inBurst); return }
        val level = gate.level()
        var budget = max(0f, dissipation - upkeep) * NEUTRAL_SHARE
        val order = orderFor(weapons)
        val costs = costs
        var threshold = BASE_THRESHOLD + bonus
        if (target != null && target.ordinal >= ownClass.ordinal) {
            threshold += SIZE_STEP * max(0, ownClass.ordinal - target.ordinal + 1)
        }
        val firstToggle = !toggled
        toggled = true
        for (k in order) {
            val cost = costs[k]
            // limited-ammo, flux-free weapons (missiles) run vanilla's inverted threshold: on only above it, under
            // pressure (AutofireManagerV2, docs/vanilla-ai/shields.md §5.2). Before, they fired whenever flux < 0.95,
            // so every ready missile went at once (the fire gap report: ~95% of the forecast's excess damage)
            if (cost <= 0f && weapons[k].conservative) {
                if (level > threshold) enabled[k] = true
                else if (level < max(0.05f, threshold - 0.1f) || firstToggle) enabled[k] = false
                continue
            }
            if (cost <= 0f) { enabled[k] = level < 0.95f; continue }
            if (cost <= budget) { enabled[k] = true; budget -= cost; continue }
            if (gate.available() / cost < MIN_SECONDS) { enabled[k] = false; continue }
            if (level > threshold) enabled[k] = false
            else if (level < max(0.05f, threshold - 0.1f)) enabled[k] = true
        }
    }

    /**
     * AutofireManagerV2.o00000 (AutofireManagerV2.java:44-237, RC7) per group in group order:
     * - DO_NOT_USE_FLUX: a group that uses flux goes off, nothing else (:88, :231);
     * - a group with a PD weapon stays on while flux < 0.95 or a missile threatens (`must`, :89), and so does a group
     *   with half its weight (S1 M2 L4) mid-burst or firing a burst beam (:90-122); both spend their flux/s;
     * - fits = no flux used, or its flux/s < (net - spent) x share; hard-flux mode: or one volley < 0.33 x free flux
     *   below 0.9 (:131-147); not fitting under DO_NOT_AUTOFIRE_NON_ESSENTIAL_GROUPS: off at once (:149-152);
     * - fitting (not an inverted conserve group): on, spent (:157-162); else under 10 s of free flux (x1.5 with PD): off;
     *   on with a falling slope: stays on (inverted groups too, :178); else the threshold, inverted for conserve groups
     *   that use no flux (:181-227). The threshold's +0.25 needs a slower target or a fighter (:203).
     * Net dissipation = dissipation - shield upkeep (shield up) - the phase cloak's and the system's flux/s (:53-63).
     * Before v3.5 4c the sim kept flux-free groups on only below 0.95 (vanilla: always), had no `must` or burst guard,
     * always gave the +0.25 and never took cloak/system flux out of the budget.
     */
    private fun toggleVanilla(weapons: List<SimWeapon>, gate: FluxGate, target: HullClass?, enabled: BooleanArray,
                              noFlux: Boolean, inBurst: BooleanArray?) {
        val level = gate.level()
        history[samples % SLOPE_SAMPLES] = level
        samples++
        val slope = slope()
        orderFor(weapons)
        val costs = costs
        val shieldOn = gate.shieldUp()
        val net = dissipation - (if (shieldOn) upkeep else 0f) - drain
        val hardMode = level < 0.9f && net > 0f && (((shieldOn || phased) && level <= gate.hardLevel() + 0.01f) || shieldless)
        val share = if (hardMode) 2f else max(0.1f, 0.5f - slope)
        var threshold = BASE_THRESHOLD + bonus
        if (target != null && target.ordinal >= ownClass.ordinal) {
            threshold += SIZE_STEP * max(0, ownClass.ordinal - target.ordinal + 1)
            if (slower || target == HullClass.FIGHTER) threshold += SLOWER_TARGET
        }
        threshold = max(0f, threshold - 5f * slope)
        val firstToggle = !toggled
        toggled = true
        var spent = 0f
        val free = gate.available()
        // per weapon group in group-index order (AutofireManagerV2): the group's summed flux/s and per-shot cost, one
        // decision for all its weapons (the sim used to decide per weapon: n49 seed 6, an Executor's two 400 flux/s
        // HE beams each passed the 10 s free-flux test that the 800 flux/s group fails)
        val groups = groupsFor(weapons)
        for (gi in groups.indices) {
            val members = groups[gi]
            val cost = groupCost[gi]
            var shot = 0f; var conserve = false; var usesFlux = false; var hasPd = false
            var burstW = 0f; var totalW = 0f
            for (k in members) {
                val w = weapons[k]
                shot += w.fluxCost
                if (w.conservative) conserve = true
                if (costs[k] > 0f || w.fluxCost > 0f) usesFlux = true
                if (w.pd) hasPd = true
                val wt = when (w.size) { 2 -> 2f; 3 -> 4f; else -> 1f }
                totalW += wt
                if (inBurst != null && inBurst[k]) burstW += wt
            }
            val on = enabled[members[0]]
            // DO_NOT_USE_FLUX: a group with a flux-using weapon off, the others untouched
            if (noFlux) { if (usesFlux) set(members, enabled, false); continue }
            var must = hasPd && (missileNear || level < 0.95f)
            if (on && burstW / max(1f, totalW) >= 0.5f) must = true
            if (must) { set(members, enabled, true); spent += cost; continue }
            val inverted = conserve && !usesFlux
            var fits = !usesFlux || cost < (net - spent) * share
            if (hardMode && !fits) fits = level < 0.9f && shot < 0.33f * free
            if (!fits && nonEssential) { if (on && usesFlux) set(members, enabled, false); continue }
            if (fits && !inverted) { set(members, enabled, true); spent += cost; continue }
            val secs = if (cost > 0f) free / cost * (if (hasPd) 1.5f else 1f) else 30f
            if (secs < MIN_SECONDS) { set(members, enabled, false); continue }
            if (on && slope < 0f) { spent += cost; continue }
            if (level > threshold) set(members, enabled, inverted)
            else if (level < max(0.05f, threshold - 0.1f)) {
                set(members, enabled, !inverted)
                if (!inverted) spent += cost
            } else if (inverted && firstToggle) set(members, enabled, false)
        }
    }

    private fun set(members: IntArray, enabled: BooleanArray, on: Boolean) { for (k in members) enabled[k] = on }

    private var groupsOf: List<SimWeapon>? = null
    private var groups: List<IntArray> = emptyList()
    /** Each group's flux/s as vanilla's group record has it (AttackAIModule.java:1814-1819, below). */
    private var groupCost = FloatArray(0)

    /**
     * The weapons by group, in group order; weapons with no group (older snapshots) each on their own, in order. A
     * group's flux/s sums its weapons' derived flux/s; a PD weapon's is the mean of its in-burst and sustained flux/s
     * (AttackAIModule.java:1814-1816, RC7).
     */
    private fun groupsFor(weapons: List<SimWeapon>): List<IntArray> {
        if (groupsOf === weapons) return groups
        val byGroup = java.util.TreeMap<Int, MutableList<Int>>()
        val single = ArrayList<IntArray>()
        for (k in weapons.indices) {
            val g = weapons[k].group
            if (g >= 0) byGroup.getOrPut(g) { ArrayList() } += k else single += intArrayOf(k)
        }
        groups = byGroup.values.map { it.toIntArray() } + single
        groupCost = FloatArray(groups.size) { gi ->
            var c = 0f
            for (k in groups[gi]) { val w = weapons[k]; c += if (w.pd) 0.5f * (perSecond(w) + burstPerSecond(w)) else perSecond(w) }
            c
        }
        groupsOf = weapons
        return groups
    }

    companion object {
        const val SLOPE_SAMPLES = 10
        const val EVERY_STEPS = 10
        const val NEUTRAL_SHARE = 0.5f
        const val MIN_SECONDS = 10f
        const val BASE_THRESHOLD = 0.2f
        const val SIZE_STEP = 0.07f
        const val SLOWER_TARGET = 0.25f

        /** Sustained flux per second of firing (ship time). */
        fun perSecond(w: SimWeapon): Float = when (w.mode) {
            FireMode.BEAM -> w.fluxCost
            FireMode.BURST_BEAM -> w.fluxCost / max(0.1f, w.chargeUp + w.burstDuration + w.cooldown)
            else -> w.fluxCost / max(0.1f, w.chargeUp + w.burstDelay * (w.burstSize - 1) + w.cooldown)
        }

        /** Flux per second while a burst lasts (the spec's derived flux/s; the sustained one without bursts). */
        fun burstPerSecond(w: SimWeapon): Float = when {
            w.mode == FireMode.BURST_BEAM -> w.fluxCost / max(0.1f, w.burstDuration)
            w.mode != FireMode.BEAM && w.burstSize > 1 -> w.fluxCost / max(0.1f, w.burstDelay * (w.burstSize - 1))
            else -> perSecond(w)
        }
    }
}
