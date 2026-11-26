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
    /** The shooter's collision radius and aim accuracy fallback ([Gunnery]). */
    shipRadius: Float = 0f,
    aimFallback: Float = 0f,
    /** [targets]' positions per step, flat (shared by every volley on the same targets list; perf only). */
    private val pass: TargetPass = TargetPass(targets),
    /** When true, weapons with [SimWeapon.aitAutofire] use AI Tweaks' `SelectTarget` logic. */
    private val aitTargets: Boolean = false,
    /** When true, weapons with [SimWeapon.aitAutofire] use AI Tweaks' ballistic lead, hit-range and flux hold. */
    aitLead: Boolean = false,
    /** Whether the shooter has a shield (AI Tweaks' `holdFireIfOverfluxed`). */
    hasShield: Boolean = false,
    /** When true, weapons with [SimWeapon.aitAutofire] use AI Tweaks' `AttackRules`. */
    private val aitDamageRules: Boolean = false,
    private val aitNeedlerFix: Boolean = true,
    private val aitStrictLessVsShields: Boolean = true,
    private val aitFinisherBeams: Boolean = false,
    aitHef: Boolean = false,
    aitStagger: Boolean = false,
    staggerThreshold: Float = 4.5f,
) {
    private val gunnery = Gunnery(
        shooter, timeline, autoUseSystem, shipRadius, aimFallback,
        aitLead, hasShield, aitDamageRules, aitNeedlerFix, aitStrictLessVsShields, aitFinisherBeams, aitHef,
        aitStagger, staggerThreshold,
    )
    // a fighter's guided missiles fly at its target ([Gunnery.MissileTarget])
    init { gunnery.fighterGun = discipline?.fighter == true }
    /** The shooter's time mult this step (a phase ship's changes as it cloaks). */
    var timeMult: Float
        get() = gunnery.timeMult
        set(v) { gunnery.timeMult = v }
    private val weapons = shooter.weapons
    private val current = IntArray(weapons.size) { -1 }
    private val sinkOf: (Int) -> FireControl? = { k -> current[k].let { if (it < 0) null else targets[it] } }
    private val enabled = if (discipline != null) BooleanArray(weapons.size) { k ->
        val g = weapons[k].group
        shooter.autofireOn < 0 || g < 0 || g >= 31 || ((shooter.autofireOn ushr g) and 1) != 0
    } else null

    /** Weapon [k]'s target index in [targets], or -1. */
    fun targetOf(k: Int): Int = current[k]

    fun cycling(k: Int): Boolean = gunnery.cycling(k)

    /** Weapon [k]'s barrel angle now (ship-local). */
    fun angle(k: Int): Float = gunnery.angle(k)

    /** Every weapon back to a full magazine and ready (a relaunched fighter). */
    fun rearm() = gunnery.rearm()

    /** Point defense fires weapon [k] once ([Gunnery.pdShot]): the seconds of fire it stands for, 0 when it can't. */
    fun pdShot(k: Int): Float = gunnery.pdShot(k)
    /** The spread of the last [pdShot] ([Gunnery.pdSpread]). */
    val pdSpread: Float get() = gunnery.pdSpread

    /**
     * Weapons the damage model has disabled (index as the shooter's weapons; null: none): they don't fire, a burst under
     * way goes into its cooldown (O0oO.java:723-729).
     */
    var disabled: BooleanArray?
        get() = gunnery.disabled
        set(v) { gunnery.disabled = v }

    /** Weapon [k] disabled at [time] (sim seconds): by the damage model or captured disabled ([Gunnery.isDisabled]). */
    fun isDisabled(k: Int, time: Float): Boolean = gunnery.isDisabled(k, time)

    /** Seconds left in weapon [k]'s burst ([Gunnery.burstLeft]). */
    fun burstLeft(k: Int): Float = gunnery.burstLeft(k)

    /** A multiplier on every hit it lands ([Gunnery.damageMult]: a carrier's targeting feed). */
    var damageMult: Float
        get() = gunnery.damageMult
        set(v) { gunnery.damageMult = v }

    /** Its weapon-boost system (lidar array, accelerated ammo feeder, high energy focus): present, on in the last step, lidar. */
    val hasBoostSystem: Boolean get() = gunnery.hasBoostSystem
    val boostSystemOn: Boolean get() = gunnery.boostSystemOn
    val boostUses: Int get() = gunnery.boostUses
    val isLidar: Boolean get() = gunnery.isLidar

    /** Hulks and untargetable (phased) ships on the field this step (the vanilla sim fills it); null: none. */
    var hulks: HulkSet? = null
    /** Per weapon: a hulk lies in its line of fire (private.java:496-498), refreshed at its target pick. */
    private val hulkBlocked = BooleanArray(weapons.size)
    /** Per weapon: its group is ineligible for autofire (AutofireManagerV2.java:239-308), refreshed every 0.5 s. */
    private val ineligible = BooleanArray(weapons.size)
    private var manualSet: IntArray? = null
    private var eligibleAt = -1
    private val hasAmmoWeapon = weapons.any { it.ammo >= 0 }
    private var lastAmmoSig = Int.MIN_VALUE
    /** Weapon [k]'s cooldown left and ammo now (the attack module's candidate test). */
    fun cooldownLeft(k: Int): Float = gunnery.cooldownLeft(k)
    fun ammoLeft(k: Int): Int = gunnery.ammoLeft(k)
    /** Ship systems acting on the weapons ([Gunnery.inBurst], [Gunnery.reloadTo], [Gunnery.refill]). */
    fun inBurst(k: Int): Boolean = gunnery.inBurst(k)
    fun reloadTo(types: Int, to: Float): Int = gunnery.reloadTo(types, to)
    fun refill(types: Int, baseOnly: Boolean): Int = gunnery.refill(types, baseOnly)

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
     * The target autofire prefers (an index in [targets]; -1 none), when it isn't [shipTarget] (-2): for vanilla's AI
     * the ship target its attack module sets (AttackAIModule.java:294, :308, RC7), not the maneuver target.
     */
    var priority = -2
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
    /**
     * Weapons a CAT ship's goal holds this step (the goal controller's fire discipline, [org.starficz.combataitweaks.plan.FireHold];
     * the game's WeaponAPI.setForceNoFireOneFrame): no shot starts, whatever autofire, the attack module or a forced
     * volley says; null: none.
     */
    var catHold: BooleanArray? = null
    private var catHoldBuf: BooleanArray? = null
    /** [catHold]'s reusable mask (one per volley). */
    fun catHoldMask(): BooleanArray = catHoldBuf ?: BooleanArray(weapons.size).also { catHoldBuf = it }
    private val merged = BooleanArray(weapons.size)
    private val inBurst = BooleanArray(weapons.size)

    fun step(i: Int, gate: FluxGate, stepSpan: Int = 1) {
        retarget(i, aimPending); aimPending = false
        gunnery.shipSink = if (shipTarget >= 0) targets[shipTarget] else null
        if (discipline != null && i % FireDiscipline.EVERY_STEPS < stepSpan) {
            val t = if (shipTarget >= 0) targets[shipTarget].target.hullClass else null
            for (k in weapons.indices) inBurst[k] = if (discipline.fighter) gunnery.firing(k) else gunnery.inBurst(k)
            if (discipline.vanillaRule) eligibility(i)
            discipline.drain = fluxDrain; discipline.phased = phased; discipline.missileNear = missileNear
            discipline.nonEssential = nonEssential; discipline.slower = slowerTarget
            discipline.toggle(weapons, gate, t, enabled!!, noFlux, inBurst, if (discipline.vanillaRule) ineligible else null)
        }
        val h = hold
        val f = force
        val b = blocked
        val ch = catHold
        var anyHulk = false
        for (k in weapons.indices) if (hulkBlocked[k]) { anyHulk = true; break }
        if (h == null && f == null && b == null && ch == null && !anyHulk) gunnery.stepDirect(i, gate, current, targets, enabled, null, stepSpan)
        else {
            val aim = aimAt
            for (k in weapons.indices) {
                val w = weapons[k]
                if (f != null && f[k] && w.missile != null && aim != null) {
                    val ov = aim[k]
                    if (ov >= 0 && !targets[ov].gone) current[k] = ov
                }
                // every collision class but the *_NO_FF / fighter-only ones checks the line, beams (RAY) included
                // (private.java:500-529, RC7); the sim used to exempt beams
                val lineBlocked = (b != null && current[k] >= 0 && b[current[k]] && w.friendlyFire) || hulkBlocked[k]
                merged[k] = !(ch != null && ch[k]) &&
                    ((f != null && f[k] && !lineBlocked) || ((enabled?.get(k) ?: true) && !(h != null && h[k]) && !lineBlocked))
            }
            gunnery.stepDirect(i, gate, current, targets, merged, f, stepSpan)
        }
    }

    /** Per weapon: the step it next re-chooses its target (vanilla's per-weapon interval, private.java:112-129). */
    private val nextPick = IntArray(weapons.size)
    /** Per weapon: the slot's size class for the interval: 0.25 small or PD, 0.5 medium, 1 large (private.java:50-58). */
    private val pickMult = FloatArray(weapons.size) { k ->
        val w = weapons[k]
        if (w.pd || w.size <= 1) 0.5f else if (w.size == 2) 0.5f else 1f
    }
    private val seed = shooter.shipId.hashCode()
    // per target, this retarget pass: the effective radius from the shooter (stamped by step)
    private var fightersOnly = false
    private var mountCos = 1f
    private var mountSin = 0f
    /** Per weapon: never targets fighters in vanilla [fits] (STRIKE without PD/ANTI_FTR, or ammo missile without noAim/PD/ANTI_FTR). */
    private val skipFighters = BooleanArray(weapons.size) { k ->
        val w = weapons[k]
        !w.pd && !w.antiFighter && (w.strike || (w.missile != null && w.ammo >= 0 && !w.noAim))
    }
    /** Exact upper bound from ship centre to target centre (minus hitRadius) for any weapon on this ship in vanilla [fits]. */
    private val nearBound: Float
    init {
        var maxMount = 0f
        var maxRng = shooter.maxRange
        for (k in weapons.indices) {
            val w = weapons[k]
            val mr = sqrt(w.mountX * w.mountX + w.mountY * w.mountY)
            if (mr > maxMount) maxMount = mr
            val b = w.boost?.range ?: 1f
            val r = if (b > 1f) w.range * b else w.range
            if (r > maxRng) maxRng = r
        }
        nearBound = maxRng + maxMount + 11f
    }
    private var nearBuilt = false
    private var nearAll: IntArray? = null
    private var nearShips: IntArray? = null
    private var nearFighters: IntArray? = null
    private var nearAllN = 0
    private var nearShipsN = 0
    private var nearFightersN = 0

    private fun buildNear(sx: Float, sy: Float) {
        nearBuilt = true
        val n = targets.size
        var all = nearAll
        if (all == null) {
            all = IntArray(n)
            nearAll = all
            nearShips = IntArray(pass.shipTargets.size)
            nearFighters = IntArray(pass.fighterTargets.size)
        }
        val ships = nearShips!!
        val ftrs = nearFighters!!
        val isF = pass.isFighter
        val px = pass.x; val py = pass.y; val ph = pass.hit
        val live = pass.liveAll; val liveN = pass.liveAllN
        val bound = nearBound
        var na = 0; var ns = 0; var nf = 0
        for (li in 0 until liveN) {
            val t = live[li]
            val dx = px[t] - sx; val dy = py[t] - sy
            val r = bound + ph[t]
            if (dx * dx + dy * dy <= r * r) {
                all[na++] = t
                if (isF[t]) ftrs[nf++] = t else ships[ns++] = t
            }
        }
        nearAllN = na; nearShipsN = ns; nearFightersN = nf
    }

    /**
     * Vanilla's autofire target choice per weapon (private.java:112-129, 188-216, 235-358, RC7), each weapon on its own
     * clock: with a target, every (0.5 + 0.5 rand) x 0.25 s (small or PD), 0.5 (medium) or 1 (large); without one every
     * 0.05-0.1 s. A weapon keeps its target while it is in range, arc and aimed (the fire test), switching to the ship's
     * target when that one is in range and arc; otherwise it searches: the ship's target if in range and arc, else the
     * one needing the least turn from the barrel to its aim point. Before v3.5 4c every weapon re-chose every 0.4 s and
     * kept any target still in range and arc. [all]: every weapon now (a missile volley's aim override).
     */
    private fun retarget(i: Int, all: Boolean) {
        var due = all
        if (!due) for (k in weapons.indices) {
            if (i >= nextPick[k] || (aitTargets && weapons[k].aitAutofire && (current[k] < 0 || targets[current[k]].gone))) {
                due = true; break
            }
        }
        if (!due) return
        val sx = timeline.x[i]; val sy = timeline.y[i]; val sf = timeline.facing[i]
        mountCos = kotlin.math.cos(sf * DEG_TO_RAD); mountSin = kotlin.math.sin(sf * DEG_TO_RAD)
        // nothing within any weapon's reach: every pick comes out empty (exact cull: early break)
        var anyNear = false
        nearBuilt = false
        val reach = if (aitTargets) shooter.maxRange * 1.5f + 400f else shooter.maxRange + 200f
        pass.at(i)
        val px = pass.x; val py = pass.y; val ph = pass.hit
        val live = pass.liveAll; val liveN = pass.liveAllN
        for (li in 0 until liveN) {
            val t = live[li]
            val dx = px[t] - sx; val dy = py[t] - sy
            val r = reach + ph[t]
            if (dx * dx + dy * dy <= r * r) { anyNear = true; break }
        }
        val aim = aimAt
        for (k in weapons.indices) {
            val ait = aitTargets && weapons[k].aitAutofire
            val curInvalid = ait && (current[k] < 0 || targets[current[k]].gone || targets[current[k]].phasedNow ||
                !aitCanEngage(k, current[k], i, sx, sy, sf, 1.5f * aitEngRange(k)))
            if (ait) {
                if (!all && i < nextPick[k] && !curInvalid) continue
            } else if (!all && i < nextPick[k]) continue
            val h = (seed * 31 + k) * 1103515245 + i * 12345
            val r = ((h ushr 8) and 0xFFFF) / 65535f
            if (ait && !all && !curInvalid && gunnery.inSequence(k)) {
                nextPick[k] = i + max(1, kotlin.math.round((0.25f + 0.25f * r) / DT).toInt())
                continue
            }
            if (anyNear) pick(k, i, sx, sy, sf, aim) else current[k] = -1
            if (ait) {
                nextPick[k] = i + max(1, kotlin.math.round((0.25f + 0.25f * r) / DT).toInt())
            } else {
                val secs = if (current[k] >= 0) (0.5f + 0.5f * r) * pickMult[k] else 0.20f + 0.10f * r
                nextPick[k] = i + max(1, kotlin.math.round(secs / DT).toInt())
            }
        }
    }

    private fun pick(k: Int, i: Int, sx: Float, sy: Float, sf: Float, aim: IntArray?) {
        pickTarget(k, i, sx, sy, sf, aim)
        hulkBlocked[k] = current[k] >= 0 && hulkInLine(k, i, sx, sy)
    }

    /**
     * A hulk (or an untargetable, phased ship) in weapon [k]'s line to its target (OO0O.java:531-580, RC7): no farther
     * than the target + its radius, within 0.8 x its radius of the line (shields are down on both), and its near edge
     * ahead of the target's by the target's radius.
     */
    private fun hulkInLine(k: Int, i: Int, sx: Float, sy: Float): Boolean {
        val hs = hulks ?: return false
        if (hs.count == 0 && hs.extN == 0) return false
        val w = weapons[k]
        val t = targets[current[k]]
        val mx = sx + w.mountX * mountCos - w.mountY * mountSin
        val my = sy + w.mountX * mountSin + w.mountY * mountCos
        val tx = t.targetTimeline.x[i] - mx; val ty = t.targetTimeline.y[i] - my
        val dT = sqrt(tx * tx + ty * ty)
        if (dT < 1f) return false
        val t2r = dT - t.target.collisionRadius - t.target.collisionRadius
        val hsSinks = hs.sinks; val hsX = hs.x; val hsY = hs.y; val hsR = hs.r
        for (q in 0 until hs.count) {
            val hk = hsSinks[q] ?: continue
            if (hk === t) continue
            val hx = hsX[q] - mx; val hy = hsY[q] - my
            if (hx * tx + hy * ty <= 0f) continue
            val r = hsR[q]
            val lim = dT + r
            val dH2 = hx * hx + hy * hy
            if (dH2 > lim * lim) continue
            val r08 = 0.8f * r
            val cross = abs(hx * ty - hy * tx)
            if (cross > r08 * dT * 1.0001f) continue
            val dH = sqrt(dH2)
            if (dH > lim) continue
            if (cross / dT < r08 && dH - r08 < t2r) return true
        }
        // the hulks already on the field at the capture (where they are this step)
        val ex = hs.extX; val ey = hs.extY; val er = hs.extR
        for (q in 0 until hs.extN) {
            val hx = ex[q] - mx; val hy = ey[q] - my
            if (hx * tx + hy * ty <= 0f) continue
            val r = er[q]
            val lim = dT + r
            val dH2 = hx * hx + hy * hy
            if (dH2 > lim * lim) continue
            val r08 = 0.8f * r
            val cross = abs(hx * ty - hy * tx)
            if (cross > r08 * dT * 1.0001f) continue
            val dH = sqrt(dH2)
            if (dH > lim) continue
            if (cross / dT < r08 && dH - r08 < t2r) return true
        }
        return false
    }

    /**
     * AutofireManagerV2's eligibility vote per group (AutofireManagerV2.java:239-308, RC7), on live ammo: weapons with
     * ammo left vote by size (S1 M3 L7); PD, non-missile, or missile with > 20 rounds that isn't DO_NOT_AIM/GUIDED_POOR
     * (or NO_MANUAL_FIRE) are "ok"; a STRIKE weapon with ammo regenerating < 0.05/s makes the group ineligible; eligible
     * when ok >= the rest and ok > 0. Ineligible groups are off autofire and their missiles are the ship AI's to fire
     * ([manualNow]). Every 0.5 s (vanilla 0.4-0.7 s).
     */
    private fun eligibility(i: Int) {
        if (i < eligibleAt) return
        if (manualSet != null) {
            if (!hasAmmoWeapon) { eligibleAt = Int.MAX_VALUE; return }
            var sig = 1
            for (k in weapons.indices) {
                val a = gunnery.ammoLeft(k)
                val bucket = if (a < 0) 3 else if (a == 0) 0 else if (a <= 20) 1 else 2
                sig = sig * 31 + bucket
            }
            if (sig == lastAmmoSig) { eligibleAt = i + FireDiscipline.EVERY_STEPS; return }
            lastAmmoSig = sig
        } else if (hasAmmoWeapon) {
            var sig = 1
            for (k in weapons.indices) {
                val a = gunnery.ammoLeft(k)
                val bucket = if (a < 0) 3 else if (a == 0) 0 else if (a <= 20) 1 else 2
                sig = sig * 31 + bucket
            }
            lastAmmoSig = sig
        }
        eligibleAt = i + FireDiscipline.EVERY_STEPS
        var changed = manualSet == null
        for (g0 in weapons.indices) {
            // each group once, at its first weapon (weapons without a group alone)
            val grp = weapons[g0].group
            if (grp >= 0) { var seen = false; for (q in 0 until g0) if (weapons[q].group == grp) { seen = true; break }; if (seen) continue }
            var ok = 0; var rest = 0; var strike = false
            for (k in weapons.indices) {
                if (if (grp < 0) k != g0 else weapons[k].group != grp) continue
                val w = weapons[k]
                val ammo = gunnery.ammoLeft(k)
                if (w.strike && w.ammo >= 0 && w.ammoPerSecond < 0.05f) strike = true
                if (ammo == 0) continue
                val missile = w.missile != null || w.weaponClass == org.starficz.combataitweaks.sim.systems.WeaponClass.MISSILE
                val good = w.pd || !missile || ((ammo < 0 || ammo > 20) && w.aimHint != 1) || w.noManualFire
                val wt = when (w.size) { 2 -> 3; 3 -> 7; else -> 1 }
                if (good) ok += wt else rest += wt
            }
            val off = strike || !(ok >= rest && ok > 0)
            for (k in weapons.indices) {
                if (if (grp < 0) k != g0 else weapons[k].group != grp) continue
                if (ineligible[k] != off) { ineligible[k] = off; changed = true }
            }
        }
        if (changed) {
            var n = 0
            for (k in weapons.indices) if (ineligible[k] && weapons[k].missile != null) n++
            val out = IntArray(n); n = 0
            for (k in weapons.indices) if (ineligible[k] && weapons[k].missile != null) out[n++] = k
            manualSet = out
        }
    }

    /** The missiles the ship AI fires itself now (in groups ineligible for autofire); null before the first vote. */
    fun manualNow(i: Int): IntArray? {
        if (discipline?.vanillaRule == true) eligibility(i)
        else if (discipline?.aitGroups == true && manualSet == null) aitManualSet()
        return manualSet
    }

    private fun aitManualSet() {
        val groups = discipline!!.groupsFor(weapons)
        val off = BooleanArray(weapons.size)
        var n = 0
        for (gi in groups.indices) if (!FireDiscipline.aitShouldAutofire(weapons, groups[gi])) {
            for (k in groups[gi]) if (weapons[k].missile != null) { off[k] = true; n++ }
        }
        val out = IntArray(n); var j = 0
        for (k in weapons.indices) if (off[k]) out[j++] = k
        manualSet = out
    }

    private fun lessVsShieldsBlocked(k: Int, ti: Int, i: Int, sx: Float, sy: Float): Boolean {
        val w = weapons[k]
        if (!w.lessVsShields) return false
        val t = targets[ti]
        if (t.target.hullClass == HullClass.FIGHTER) return false
        val ammo = gunnery.ammoLeft(k)
        if (ammo >= 0 && w.ammoPerSecond > 0f && ammo > 0.8f * w.maxAmmo && ammo > 1) return false
        val mx = sx + w.mountX * mountCos - w.mountY * mountSin
        val my = sy + w.mountX * mountSin + w.mountY * mountCos
        return t.shieldCoversAt(mx - t.targetTimeline.x[i], my - t.targetTimeline.y[i], i)
    }

    private fun pickTarget(k: Int, i: Int, sx: Float, sy: Float, sf: Float, aim: IntArray?) {
        if (aitTargets && weapons[k].aitAutofire) { aitPickTarget(k, i, sx, sy, sf, aim); return }
        // the attack module's plan target when it sets one (AAM.java:308), else the ship's target
        val pri = if (priority == -2) shipTarget else priority
        val ov = aim?.get(k) ?: -1
        val w = weapons[k]
        if (ov >= 0 && !targets[ov].gone && (w.missile != null || fits(k, ov, i, sx, sy, sf) >= 0f)) {
            current[k] = ov; return
        }
        val cur = current[k]
        // a PD weapon low on regenerating single-shot ammo keeps it for missiles: no ships, fighters only with ANTI_FTR
        // (private.java:249-260)
        val ammo = gunnery.ammoLeft(k)
        fightersOnly = false
        if (w.pd && w.ammoPerSecond > 0f && ammo in 0..10 && w.reloadSize <= 1f && ammo < w.maxAmmo) {
            if (!w.antiFighter) { current[k] = -1; return }
            fightersOnly = true
        }        // keep a target it is on (PD weapons re-search: missiles first, private.java:189)
        if (cur >= 0 && !targets[cur].gone && !w.pd && gunnery.onTarget(k)) {
            if (pri >= 0 && pri != cur && fits(k, pri, i, sx, sy, sf) >= 0f &&
                !(lessVsShieldsBlocked(k, pri, i, sx, sy) && !lessVsShieldsBlocked(k, cur, i, sx, sy))) current[k] = pri
            return
        }
        val priFits = pri >= 0 && fits(k, pri, i, sx, sy, sf) >= 0f
        if (priFits && !lessVsShieldsBlocked(k, pri, i, sx, sy)) { current[k] = pri; return }
        var best = -1
        var bestUnblocked = false
        var bestTurn = Float.MAX_VALUE
        // fits' range cull (beyond range + hitRadius + 10 from the mount: -1) first, on the pass's flat copies: the same
        // arithmetic, so the same targets pass
        val mx = sx + w.mountX * mountCos - w.mountY * mountSin
        val my = sy + w.mountX * mountSin + w.mountY * mountCos
        val rng = gunnery.range(k)
        val px = pass.x; val py = pass.y; val ph = pass.hit
        if (!nearBuilt) buildNear(sx, sy)
        val list: IntArray
        val listN: Int
        if (fightersOnly) { list = nearFighters!!; listN = nearFightersN }
        else if (skipFighters[k]) { list = nearShips!!; listN = nearShipsN }
        else { list = nearAll!!; listN = nearAllN }
        for (li in 0 until listN) {
            val t = list[li]
            val cdx = px[t] - mx; val cdy = py[t] - my
            val far = rng + ph[t] + 10f
            val d2 = cdx * cdx + cdy * cdy
            if (d2 > far * far) continue
            val bearing = fitsDirect(k, t, i, sx, sy, sf, mx, my, rng, cdx, cdy, d2)
            if (bearing < 0f) continue
            val unblocked = !lessVsShieldsBlocked(k, t, i, sx, sy)
            val turn = abs(shortestRotation(gunnery.angle(k), bearing - 360f))
            if ((unblocked && !bestUnblocked) || (unblocked == bestUnblocked && turn < bestTurn)) {
                bestUnblocked = unblocked; bestTurn = turn; best = t
            }
        }
        current[k] = if (!bestUnblocked && priFits) pri else best
    }

    /**
     * Whether weapon [k] can engage target [ti] at step [i] (the search's test, private.java:286-330, RC7): the hint
     * rules for frigates and fighters; the mount within range + effR of its centre; its aim point ([Gunnery.leadFor])
     * inside the slot's arc + 0.875 x effR / distance (rad) each side (DO_NOT_AIM: any). Returns the ship-local bearing
     * from the mount to the aim point + 360 (so >= 0), or -1. Before v3.5 4c: from the ship's centre, the shield circle
     * as the target, its centre as the aim point.
     */
    private fun fits(k: Int, ti: Int, i: Int, sx: Float, sy: Float, sf: Float): Float {
        val w = weapons[k]
        val t = targets[ti]
        if (t.gone) return -1f
        val tx = t.targetTimeline.x[i]; val ty = t.targetTimeline.y[i]
        val mx = sx + w.mountX * mountCos - w.mountY * mountSin
        val my = sy + w.mountX * mountSin + w.mountY * mountCos
        val cdx = tx - mx; val cdy = ty - my
        val rng = gunnery.range(k)
        val far = rng + t.target.hitRadius + 10f
        val d2 = cdx * cdx + cdy * cdy
        if (d2 > far * far) return -1f
        return fitsDirect(k, ti, i, sx, sy, sf, mx, my, rng, cdx, cdy, d2)
    }

    private fun fitsDirect(k: Int, ti: Int, i: Int, sx: Float, sy: Float, sf: Float,
                           mx: Float, my: Float, rng: Float, cdx: Float, cdy: Float, d2: Float): Float {
        val w = weapons[k]
        val t = targets[ti]
        if (t.gone) return -1f
        if (w.strike && !w.vsFrigates && t.target.hullClass == HullClass.FRIGATE) return -1f
        // fighters (gunnery.md §5): not for STRIKE weapons (unless PD), nor ammo-limited missiles (unless they don't aim
        // or are PD)
        if (t.target.hullClass == HullClass.FIGHTER) {
            if (w.strike && !w.pd && !w.antiFighter) return -1f
            if (w.missile != null && w.ammo >= 0 && !w.noAim && !w.pd && !w.antiFighter) return -1f
        } else if (fightersOnly) return -1f
        // effR from the mount (private.java:312), reusing dist
        val dist = sqrt(d2)
        val r = t.effRadiusDelta(-cdx, -cdy, dist, i)
        if (dist > rng + r) return -1f
        gunnery.prepareSink(t, i, sx, sy)
        gunnery.leadFor(k, w, mx, my)
        val dx = gunnery.leadX - mx; val dy = gunnery.leadY - my
        val local = shortestRotation(sf, angleOf(dx, dy))
        if (!w.noAim) {
            val off = abs(shortestRotation(w.slotAngle, local))
            val d = max(1f, sqrt(dx * dx + dy * dy))
            if (off > w.arc / 2f + 0.875f * r / d * RAD_TO_DEG) return -1f
        }
        return local + 360f
    }

    private fun aitEngRange(k: Int): Float = gunnery.range(k) + max(0f, weapons[k].fadeRange) * 0.33f

    private fun aitIsAntiArmor(w: SimWeapon): Boolean =
        w.lessVsShields || w.weaponId == "voidblaster" ||
            (aitFinisherBeams && (w.weaponId == "tachyonlance" || w.weaponId == "hil" ||
                w.weaponId == "phasebeam" || w.weaponId == "riftlance"))

    private fun aitIsAntiFighter(w: SimWeapon): Boolean = w.antiFighter || w.weaponId == "irautolance"

    private fun aitBypassesShields(k: Int, ti: Int, i: Int, sx: Float, sy: Float): Boolean {
        val t = targets[ti]
        if (t.target.hullClass == HullClass.FIGHTER) return false
        val w = weapons[k]
        val mx = sx + w.mountX * mountCos - w.mountY * mountSin
        val my = sy + w.mountX * mountSin + w.mountY * mountCos
        gunnery.prepareSink(t, i, sx, sy)
        gunnery.leadFor(k, w, mx, my)
        return !t.shieldCoversAt(mx - gunnery.leadX, my - gunnery.leadY, i)
    }

    /** AI Tweaks `WeaponHandle.canEngage` + `canTrack` + `obstacleList.isOccluded` (`SelectTarget.kt`). */
    private fun aitCanEngage(k: Int, ti: Int, i: Int, sx: Float, sy: Float, sf: Float, maxRange: Float): Boolean {
        val t = targets[ti]
        if (t.gone || t.phasedNow) return false
        val w = weapons[k]
        val mx = sx + w.mountX * mountCos - w.mountY * mountSin
        val my = sy + w.mountX * mountSin + w.mountY * mountCos
        val tx = t.targetTimeline.x[i]; val ty = t.targetTimeline.y[i]
        val cdx = tx - mx; val cdy = ty - my
        val distNow = sqrt(cdx * cdx + cdy * cdy)
        if (distNow > maxRange) return false
        if (w.noAim || (w.hardpoint && ti == shipTarget)) return true
        gunnery.prepareSink(t, i, sx, sy)
        gunnery.leadFor(k, w, mx, my)
        val dx = gunnery.leadX - mx; val dy = gunnery.leadY - my
        val d = max(1f, sqrt(dx * dx + dy * dy))
        val cr = t.target.collisionRadius
        if (max(0f, d - cr) > maxRange) return false
        val local = shortestRotation(sf, angleOf(dx, dy))
        val off = abs(shortestRotation(w.slotAngle, local))
        val halfArc = if (d <= cr) 180f else asin((cr / d).coerceIn(0f, 1f)) * RAD_TO_DEG
        if (off > w.arc / 2f + halfArc) return false
        if (!w.hardpoint && ti != shipTarget) {
            if (blocked != null && blocked!![ti] && w.friendlyFire) return false
            val p2 = max(1f, cdx * cdx + cdy * cdy)
            val angVel = abs(cdx * gunnery.relVy() - cdy * gunnery.relVx()) / p2 * RAD_TO_DEG
            val fireTurn = if (w.idleTurnRate > w.turnRate * 1.5f) w.turnRate else w.turnRate / 5f
            if (angVel > max(1f, fireTurn)) return false
        }
        return true
    }

    /** AI Tweaks `SelectTarget.evaluateTarget`: intercept distance + barrel angle offset. */
    private fun aitEval(
        k: Int, ti: Int, i: Int, sx: Float, sy: Float, sf: Float, engRange: Float, leadReady: Boolean = false,
    ): Float {
        val w = weapons[k]
        val t = targets[ti]
        val mx = sx + w.mountX * mountCos - w.mountY * mountSin
        val my = sy + w.mountX * mountSin + w.mountY * mountCos
        if (!leadReady) {
            gunnery.prepareSink(t, i, sx, sy)
            gunnery.leadFor(k, w, mx, my)
        }
        val dx = gunnery.leadX - mx; val dy = gunnery.leadY - my
        val dist = max(1f, sqrt(dx * dx + dy * dy))
        val tx = t.targetTimeline.x[i] - mx; val ty = t.targetTimeline.y[i] - my
        val local = shortestRotation(sf, angleOf(tx, ty))
        val angleRad = abs(shortestRotation(gunnery.angle(k), local)) * DEG_TO_RAD
        val angleWeight = if (dist <= engRange) 0.75f else 0.25f
        return angleRad * angleWeight + dist / max(1f, engRange) + (if (dist > engRange) 1e4f else 0f)
    }

    private fun aitClosestHitInRange(k: Int, ti: Int, i: Int, sx: Float, sy: Float, engRange: Float): Boolean {
        val w = weapons[k]
        val t = targets[ti]
        val mx = sx + w.mountX * mountCos - w.mountY * mountSin
        val my = sy + w.mountX * mountSin + w.mountY * mountCos
        gunnery.prepareSink(t, i, sx, sy)
        gunnery.leadFor(k, w, mx, my)
        val dx = gunnery.leadX - mx; val dy = gunnery.leadY - my
        return max(0f, sqrt(dx * dx + dy * dy) - t.target.collisionRadius) <= engRange
    }

    private fun aitSelectTier(
        k: Int, i: Int, sx: Float, sy: Float, sf: Float, engRange: Float,
        allowShips: Boolean, allowFighters: Boolean, bypassShieldsOnly: Boolean = false,
    ): Int {
        if (!allowShips && !allowFighters) return -1
        val isFighter = pass.isFighter
        if (shipTarget >= 0 && (if (isFighter[shipTarget]) allowFighters else allowShips) &&
            aitCanEngage(k, shipTarget, i, sx, sy, sf, engRange) &&
            (!bypassShieldsOnly || (!isFighter[shipTarget] && aitBypassesShields(k, shipTarget, i, sx, sy)))) {
            return shipTarget
        }
        val cur = current[k]
        if (cur >= 0 && (if (isFighter[cur]) allowFighters else allowShips) &&
            aitCanEngage(k, cur, i, sx, sy, sf, engRange) &&
            (!bypassShieldsOnly || (!isFighter[cur] && aitBypassesShields(k, cur, i, sx, sy)))) {
            return cur
        }
        val arr = if (allowShips && allowFighters) pass.allTargets else if (allowShips) pass.shipTargets else pass.fighterTargets
        if (arr.isEmpty()) return -1
        val w = weapons[k]
        val mx = sx + w.mountX * mountCos - w.mountY * mountSin
        val my = sy + w.mountX * mountSin + w.mountY * mountCos
        val searchRange = 1.5f * engRange
        val searchRange2 = searchRange * searchRange
        val px = pass.x; val py = pass.y
        var best = -1
        var bestEval = Float.MAX_VALUE
        for (ni in arr.indices) {
            val ti = arr[ni]
            val cdx = px[ti] - mx; val cdy = py[ti] - my
            if (cdx * cdx + cdy * cdy > searchRange2) continue
            if (!aitCanEngage(k, ti, i, sx, sy, sf, searchRange)) continue
            if (bypassShieldsOnly && (isFighter[ti] || !aitBypassesShields(k, ti, i, sx, sy))) continue
            val leadReady = bypassShieldsOnly || !(w.noAim || (w.hardpoint && ti == shipTarget))
            val ev = aitEval(k, ti, i, sx, sy, sf, engRange, leadReady)
            if (ev < bestEval) { bestEval = ev; best = ti }
        }
        return best
    }

    private fun aitSelectShip(
        k: Int, i: Int, sx: Float, sy: Float, sf: Float, engRange: Float,
        allowShips: Boolean, allowFighters: Boolean,
    ): Int {
        val w = weapons[k]
        val prioAntiArmor = allowShips && !w.hardpoint && w.kind != DamageKind.FRAGMENTATION && aitIsAntiArmor(w)
        if (!prioAntiArmor) return aitSelectTier(k, i, sx, sy, sf, engRange, allowShips, allowFighters)
        val p = aitSelectTier(k, i, sx, sy, sf, engRange, allowShips = true, allowFighters = false, bypassShieldsOnly = true)
        if (p >= 0 && aitClosestHitInRange(k, p, i, sx, sy, engRange)) return p
        val f = aitSelectTier(k, i, sx, sy, sf, engRange, allowShips, allowFighters)
        if (f >= 0 && aitClosestHitInRange(k, f, i, sx, sy, engRange)) return f
        return if (p >= 0) p else f
    }

    /** AI Tweaks `SelectTarget`: attackTarget first, tiered ships/fighters (`combineSelectors`), anti-armor shield-bypass priority. */
    private fun aitPickTarget(k: Int, i: Int, sx: Float, sy: Float, sf: Float, aim: IntArray?) {
        val engRange = aitEngRange(k)
        val ov = aim?.get(k) ?: -1
        if (ov >= 0 && aitCanEngage(k, ov, i, sx, sy, sf, 1.5f * engRange)) { current[k] = ov; return }
        val w = weapons[k]
        val p: Int
        val f: Int
        when {
            w.pd -> {
                p = aitSelectShip(k, i, sx, sy, sf, engRange, allowShips = false, allowFighters = true)
                if (p >= 0 && aitClosestHitInRange(k, p, i, sx, sy, engRange)) { current[k] = p; return }
                f = aitSelectShip(k, i, sx, sy, sf, engRange, allowShips = true, allowFighters = false)
            }
            w.hint(WeaponHint.PD_ALSO) || aitIsAntiFighter(w) -> {
                p = aitSelectShip(k, i, sx, sy, sf, engRange, allowShips = true, allowFighters = true)
                f = -1
            }
            w.strike || (aitFinisherBeams && (w.weaponId == "tachyonlance" || w.weaponId == "hil" ||
                w.weaponId == "phasebeam" || w.weaponId == "riftlance")) -> {
                p = aitSelectShip(k, i, sx, sy, sf, engRange, allowShips = true, allowFighters = false)
                f = -1
            }
            else -> {
                p = aitSelectShip(k, i, sx, sy, sf, engRange, allowShips = true, allowFighters = false)
                if (p >= 0 && aitClosestHitInRange(k, p, i, sx, sy, engRange)) { current[k] = p; return }
                f = aitSelectShip(k, i, sx, sy, sf, engRange, allowShips = false, allowFighters = true)
            }
        }
        current[k] = when {
            f >= 0 && aitClosestHitInRange(k, f, i, sx, sy, engRange) -> f
            p >= 0 -> p
            else -> f
        }
    }

    companion object {
        /** Before v3.5 4c the sim re-chose every 0.4 s (still the fleet forecast's CAT retarget elsewhere). */
        const val RETARGET_STEPS = 8
    }
}

/**
 * A targets list's positions at one step and hit radii, flat ([Volley]'s target search reads them per weapon and target;
 * perf only). Refilled at the first read of each step: positions are written in the move step, before any volley steps.
 */
class TargetPass(private val targets: List<FireControl>) {
    val x = FloatArray(targets.size)
    val y = FloatArray(targets.size)
    val hit = FloatArray(targets.size) { targets[it].target.hitRadius }
    internal val isFighter = BooleanArray(targets.size) { targets[it].target.hullClass == HullClass.FIGHTER }
    internal val allTargets = IntArray(targets.size) { it }
    internal val shipTargets: IntArray
    internal val fighterTargets: IntArray
    internal val liveAll = IntArray(targets.size)
    internal var liveAllN = 0
    private var step = -1
    init {
        var nShip = 0
        for (t in targets.indices) if (!isFighter[t]) nShip++
        val ships = IntArray(nShip)
        val ftrs = IntArray(targets.size - nShip)
        var si = 0; var fi = 0
        for (t in targets.indices) if (isFighter[t]) ftrs[fi++] = t else ships[si++] = t
        shipTargets = ships
        fighterTargets = ftrs
    }

    fun at(i: Int) {
        if (step == i) return
        step = i
        var ln = 0
        for (t in targets.indices) {
            val fc = targets[t]
            val tl = fc.targetTimeline
            x[t] = tl.x[i]; y[t] = tl.y[i]
            if (!fc.gone) liveAll[ln++] = t
        }
        liveAllN = ln
    }
}

/** Fills [hs] with this step's hulks (dead ships) and untargetable (phased) ships among the sims' ships. */
internal fun VanillaSim.fillHulks(hs: HulkSet, sinks: Array<FireControl>, ships: Array<VanillaSim.Agent>) {
    var c = 0
    for (q in sinks.indices) {
        val a = ships[q]
        if (a.ship.isFighter || !(a.phased || !alive(a))) continue
        val sk = sinks[q]
        hs.sinks[c] = sk
        hs.x[c] = a.body.x
        hs.y[c] = a.body.y
        hs.r[c] = sk.target.collisionRadius
        c++
    }
    hs.count = c
}

/** Hulks and untargetable ships this step, as targets' [FireControl]s (their paths and radii): [Volley.hulks]. */
class HulkSet(n: Int) {
    val sinks = arrayOfNulls<FireControl>(n)
    val x = FloatArray(n)
    val y = FloatArray(n)
    val r = FloatArray(n)
    var count = 0
    /** The hulks on the field at the capture: positions now (the sim drifts them), radii, count. */
    var extX = FloatArray(0)
    var extY = FloatArray(0)
    var extR = FloatArray(0)
    var extN = 0
}

/**
 * [a]'s live shield for autofire's effective radius ([FireControl.effRadius]): its omni shield's aim or its front
 * shield's offset, NaN while down; null without a shield or a defence stepper.
 */
internal fun VanillaSim.shieldViewFor(a: VanillaSim.Agent): ShieldView? {
    val d = a.def ?: return null
    val st = a.stepper ?: return null
    if (d.shield == ShieldKind.NONE) return null
    return object : ShieldView {
        override fun facing(i: Int): Float {
            if (!st.shieldUp) return Float.NaN
            val f = a.tl.facing[i]
            return if (d.shield == ShieldKind.OMNI && !a.omniNow.isNaN()) a.omniNow else f + d.shieldOffset
        }
        override fun arc(): Float = d.shieldArc
    }
}

/**
 * Ship.getAimAccuracy for a snapshot that has none (older ones): its PD weapons' lead inaccuracy (2 - the aim stat - the
 * weapon's bonus, the largest is the closest to the ship's), else 0 (the default).
 */
internal fun VanillaSim.aimFallback(id: String): Float {
    val pd = inputs.pointDefense[id] ?: return 0f
    var k = 0f
    for (w in pd.weapons) if (w.inaccuracy > k) k = w.inaccuracy
    return if (k > 1f) k else 0f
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
 * `combat.ai.attack.AutofireManagerV2`, every 0.4–0.7 s per weapon group; the sim re-decides every 0.5 s;
 * docs/vanilla-ai/shields.md §5.2, AutofireManagerV2:36-231): the budget share is max(0.1, 0.5 - slope) of the net
 * dissipation (upkeep only while the shield is up), slope = the flux level's regression slope over the last 5 s;
 * hard-flux mode (flux < 0.9, all of it hard and the shield up, or no shield; net > 0) gives a share of 2 and fires a
 * weapon that still doesn't fit when one shot costs under 0.33 of the free flux; a weapon already firing stays on while
 * the slope is negative; the threshold (0.2, + 0.07 x (own size - target size + 1) when the target is at least the
 * ship's size) is lowered by 5 x slope and gets the +0.25 against a slower target ([toggleVanilla]). Fighters and drones
 * run their own manager ([fighter]). (n43 seed 8: the sim's Odyssey held its 1092-range energy gun off above 0.2 flux;
 * the real one, its flux all hard under fire, fired it at 0.59-0.70.) Before the v3.5 merge a simplified rule (and a
 * worst-case threshold bonus for enemies) remained for callers without `vanilla = true`; none were left.
 */
class FireDiscipline(
    private val ownClass: HullClass,
    private val dissipation: Float,
    private val upkeep: Float,
    /** No shield (and not a phase ship): hard-flux mode whenever flux < 0.9 and net > 0. */
    private val shieldless: Boolean = false,
    /** Fighters and drones: their own manager (attack/_c59.java, ooOO, RC7: AttackAIModule.java:85-88). */
    val fighter: Boolean = false,
    /** AI Tweaks `ExtendedShipAI` autofire manager (`AutofireManager.shouldAutofire`, v2.2.11). */
    val aitGroups: Boolean = false,
    initialHistory: FloatArray = FloatArray(0),
    knownAutofire: Boolean = false,
) {
    /** The vanilla ship rule (AutofireManagerV2) applies. */
    val vanillaRule: Boolean get() = !fighter && !aitGroups
    // the flux level at the last [SLOPE_SAMPLES] decisions (every 0.5 s: 5 s), for the slope
    private val history = FloatArray(SLOPE_SAMPLES)
    private var samples = 0

    init {
        val n = min(initialHistory.size, SLOPE_SAMPLES - 1)
        val start = initialHistory.size - n
        for (j in 0 until n) history[j] = initialHistory[start + j]
        samples = n
    }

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

    // each weapon's sustained flux/s: computed once per weapon list (it doesn't change)
    private var costsOf: List<SimWeapon>? = null
    /** Whether [toggle] has run: a conserve group starts off unless the ship is already over the threshold. */
    private var toggled = knownAutofire
    private var costs = FloatArray(0)

    private fun costsFor(weapons: List<SimWeapon>) {
        if (costsOf === weapons) return
        costs = FloatArray(weapons.size) { perSecond(weapons[it]) }
        costsOf = weapons
    }

    /** The ship's state for the vanilla rule this decision (set by [Volley]; see its fields of the same meaning). */
    var drain = 0f
    var phased = false
    var missileNear = false
    var nonEssential = false
    var slower = true

    fun toggle(weapons: List<SimWeapon>, gate: FluxGate, target: HullClass?, enabled: BooleanArray, noFlux: Boolean = false,
               inBurst: BooleanArray? = null, ineligible: BooleanArray? = null) {
        if (fighter) { toggleFighter(weapons, gate, target, enabled, noFlux, inBurst); return }
        if (aitGroups) { toggleAit(weapons, enabled); return }
        toggleVanilla(weapons, gate, target, enabled, noFlux, inBurst, ineligible)
    }

    /**
     * AI Tweaks' `AutofireManager` (AutofireManager.kt:52-80, v2.2.11): every group is autofired regardless of flux,
     * except limited-ammo missile groups that are not PD and not `NO_MANUAL_FIRE` (`DO_NOT_CONSERVE` stays on).
     */
    private fun toggleAit(weapons: List<SimWeapon>, enabled: BooleanArray) {
        val groups = groupsFor(weapons)
        for (gi in groups.indices) set(groups[gi], enabled, aitShouldAutofire(weapons, groups[gi]))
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
                              noFlux: Boolean, inBurst: BooleanArray?, ineligible: BooleanArray?) {
        val level = gate.level()
        history[samples % SLOPE_SAMPLES] = level
        samples++
        val slope = slope()
        costsFor(weapons)
        val costs = costs
        val shieldOn = gate.shieldUp()
        val net = dissipation - (if (shieldOn) upkeep else 0f) - drain
        val hardMode = level < 0.9f && net > 0f && (((shieldOn || phased) && level <= gate.hardLevel() + 0.01f) || shieldless)
        val share = if (hardMode) 2f else max(0.1f, 0.5f - slope)
        var threshold = BASE_THRESHOLD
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
                // vanilla's conserve (AttackAIModule.java:1792): limited ammo that never regenerates; the capture's flag
                // also takes regen under 0.2/s (audit row 25)
                if (w.conservative && w.ammoPerSecond <= 0f) conserve = true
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
            // not eligible for autofire (V2 :153): off (its missiles are the ship AI's to fire)
            if (ineligible != null && ineligible[members[0]]) { set(members, enabled, false); continue }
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

    /**
     * Fighters' and drones' autofire manager (attack/_c59.java:71-170, RC7), per group every 0.4-0.7 s: DO_NOT_USE_FLUX
     * turns flux users off; a group stays on while one of its weapons fires or a missile threatens its PD;
     * DO_NOT_AUTOFIRE_NON_ESSENTIAL_GROUPS turns flux users off; otherwise an on group goes off under 2 s of free flux
     * (+0.5 x (5 - size gap) vs a target at least its size) or above the threshold (0.2 + 0.07 x size gap, +0.25 vs a
     * slower target or a fighter), and an off one comes on when it uses no flux or flux is 0.1 under the threshold. Its
     * eligibility vote (STRIKE, few-round missiles) is left out: the fighter AI fires those on its attack runs, which the
     * sim stands in for with autofire. Before v3.5 4c fighters ran the old simplified rule.
     */
    private fun toggleFighter(weapons: List<SimWeapon>, gate: FluxGate, target: HullClass?, enabled: BooleanArray,
                              noFlux: Boolean, firing: BooleanArray?) {
        val level = gate.level()
        val free = gate.available()
        costsFor(weapons)
        var minSecs = 2f
        var threshold = BASE_THRESHOLD
        if (target != null && target.ordinal >= ownClass.ordinal) {
            val gap = max(0, ownClass.ordinal - target.ordinal + 1).toFloat()
            threshold += SIZE_STEP * gap
            minSecs += 0.5f * (5f - gap)
            if (slower || target == HullClass.FIGHTER) threshold += SLOWER_TARGET
        }
        val groups = groupsFor(weapons)
        for (gi in groups.indices) {
            val members = groups[gi]
            val cost = groupCost[gi]
            var usesFlux = false; var hasPd = false; var anyFiring = false
            for (k in members) {
                val w = weapons[k]
                if (costs[k] > 0f || w.fluxCost > 0f) usesFlux = true
                if (w.pd) hasPd = true
                if (firing != null && firing[k]) anyFiring = true
            }
            if (noFlux) { if (usesFlux) set(members, enabled, false); continue }
            if ((missileNear && hasPd) || anyFiring) { set(members, enabled, true); continue }
            if (nonEssential) { if (usesFlux) set(members, enabled, false); continue }
            val secs = if (cost > 0f) free / cost else 30f
            var on = enabled[members[0]]
            if (on && (secs < minSecs || level > threshold)) { set(members, enabled, false); on = false }
            if (!on && (!usesFlux || level < threshold - 0.1f)) set(members, enabled, true)
        }
    }

    private var groupsOf: List<SimWeapon>? = null
    private var groups: List<IntArray> = emptyList()
    /** Each group's flux/s as vanilla's group record has it (AttackAIModule.java:1814-1819, below). */
    private var groupCost = FloatArray(0)

    /**
     * The weapons by group, in group order; weapons with no group (older snapshots) each on their own, in order. A
     * group's flux/s sums its weapons' derived flux/s; a PD weapon's is the mean of its in-burst and sustained flux/s
     * (AttackAIModule.java:1814-1816, RC7).
     */
    internal fun groupsFor(weapons: List<SimWeapon>): List<IntArray> {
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
        const val MIN_SECONDS = 10f
        const val BASE_THRESHOLD = 0.2f
        const val SIZE_STEP = 0.07f
        const val SLOWER_TARGET = 0.25f

        /** AI Tweaks `AutofireManager.shouldAutofire` (v2.2.11): true unless group has a conserved missile. */
        fun aitShouldAutofire(weapons: List<SimWeapon>, members: IntArray): Boolean {
            var limitedMissile = false
            for (k in members) {
                val w = weapons[k]
                if (w.pd || w.noManualFire) return true
                val missile = w.missile != null || w.weaponClass == org.starficz.combataitweaks.sim.systems.WeaponClass.MISSILE
                if (missile && !w.doNotConserve) limitedMissile = true
            }
            return !limitedMissile
        }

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
