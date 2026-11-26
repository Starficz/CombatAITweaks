package org.starficz.combataitweaks.sim.vanilla

import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import org.starficz.combataitweaks.config.*
import org.starficz.combataitweaks.plan.CatShield
import org.starficz.combataitweaks.plan.Judge
import org.starficz.combataitweaks.plan.ReplanDrops
import org.starficz.combataitweaks.plan.SteerMode
import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.VanillaSim.Agent
import org.starficz.combataitweaks.sim.damage.*
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.weapons.LiveMissileVisitor

// The vent module, the shield AIs and their drops, omni aim, the behaviour module's shield flags, the phase cloak AI;
// CAT drop-branch ships' drop rule (docs/vanilla-ai/decisions.md §5, shields.md). Part of the vanilla-mimic sim
// ([VanillaSim]): extension functions on it; the per-ship state is [VsState] (ThreatEval.kt). Translation of
// obfuscated code (game 0.98.5a-RC7, combat/ai/new.java, J.java, Q.java, N.java, null.java, C.java): see the specs.

// --------------------------------------------------------------------------------------------- vent module

/** Own-weapon facts the vent module reads (new.java:73-88): bits of [ventOwnWeapons]. */
private const val W_PD = 1
private const val W_CAN_FIRE = 2
private const val W_FIRING = 4
private const val W_BURST = 8
private const val W_LOW_USE = 16

/**
 * Vanilla's vent module (new.java:48-529, RC7), every 0.5-1 s while not down, not DO_NOT_VENT (phased included) and
 * not vetoed (a dangerous missile due within the vent + 2 s + the unfold, a dangerous volume inbound on a shielded
 * ship). Threats from the threat evaluator ([threatEval]); the target always counts. V0 (nothing it can fire), V1
 * (safe for the vent; not on a helpless target it can kill), V2 (quick vent, everything passive), BACK_OFF after
 * T = U(4, 10) s above 0.7 flux, V3 (mirror a venting target).
 */
internal fun VanillaSim.ventModule(a: Agent, time: Float) {
    val st = a.stepper ?: return
    val def = a.def ?: return
    val vs = vsOf(a)
    // the cadence: 0.5-1 s (new.java:25; decide() schedules 0.75 s, this overrides it); T re-rolled under 0.7 flux
    a.nextVentCheck = time + 0.5f + 0.5f * roll01(a, time, 3)
    if (vs.highLimit < 0f || a.highT <= 0f) vs.highLimit = 4f + 6f * roll01(a, time, 4)
    if (a.down() || time < a.doNotVentUntil) return
    threatEval(a, time)
    capturedFlags(a, vs)
    val flux = a.flux()
    val ventT = min(st.flux / max(1f, def.ventRate), st.flux / max(1f, def.dissipation))
    val own = ventOwnWeapons(a, time, ventT)
    val shield = def.shield != ShieldKind.NONE
    val missileDir = !shieldMissileDir(a, time).isNaN()
    // var50: a missile coming with a dangerous volume in the shield's arc; then the unblockable-volley veto
    var avoid = missileDir && vs.bigInArc
    if (vs.evalBig && shield) return
    if (!shield && a.info?.phase == null) avoid = false
    val unfold = if (shield) def.unfoldTime * (if (def.shield == ShieldKind.OMNI) 0.5f else 1f) else 0f
    if (missileThreats(a, ventT + 2f + unfold) > 0) return
    val lowHull = st.hull < 150f * a.ord()
    // the target as a code ([tgtCode]): BasicShipAI.target, a ship or a fighter / drone (BasicShipAI.java:353, RC7); none:
    // the threat evaluator's primary threat (new.java:123-126). The sim took the primary threat for a fighter target
    val t = if (a.target >= 0) a.target else if (a.ftgt >= 0 && !fighterList[a.ftgt].dead) -2 - a.ftgt else vs.primary
    val close = ventClose(a, vs, ventT, time)
    // the danger fold over the listed threats and the target (-2: none dangerous); nothing close or dangerous: safe
    // for the vent and a second (new.java:332-335); close with nothing dangerous: not known. A fighter target's own
    // entry (new.java:146-149) isn't folded: the fold is over ships
    val safe0 = ventSafe(a, vs, ventT, time, max(-1, t))
    val any = safe0 > -1.5f
    val noDanger = !close && !any
    val known = any || noDanger
    val safe = if (noDanger) ventT + 1f else if (any) safe0 else 1000f
    // its system on blocks V1 / V2 unless OK_TO_CANCEL_SYSTEM_USE_TO_VENT (new.java:384-387)
    val sysOn = time < a.sysActiveUntil && time >= vs.okCancelUntil
    // V0: nothing it can fire within the vent, not a civilian (new.java:345-366)
    if ((own and (W_PD or W_CAN_FIRE or W_BURST or W_LOW_USE)) == 0 && (!shield || !known || safe > ventT) &&
        (!shield || !missileDir) && !avoid && flux > 0.1f && a.info?.nonCombatOrders != true && ventSystemOk(a, time, ventT)) {
        DecisionLog.out?.let { decisionEvent(a, time, "vstart-V0|safe=" + safe + "|ventT=" + ventT + "|own=" + own) }
        ventNow(a, st, time, ventT, noDanger); return
    }
    val kill = ventKillChance(a, t, own)
    // SAFE_VENT for the vent time, else unset (new.java:402-406)
    a.safeVentUntil = if (known && !noDanger && safe > ventT && !lowHull && !close && !avoid) time + ventT else -1f
    // V1, the main vent (new.java:408-426)
    if (known && safe > ventT && !lowHull && (own and W_BURST) == 0 && (a.ship.hullClass != HullClass.FRIGATE || safe > 5f) &&
        !kill && !close && !sysOn && !avoid && ((own and W_FIRING) == 0 || a.highT > vs.highLimit) && flux > 0.1f) {
        DecisionLog.out?.let { decisionEvent(a, time, "vstart-V1|safe=" + safe + "|ventT=" + ventT + "|own=" + own + "|known=" + known + "|noD=" + noDanger + "|t=" + t) }
        ventNow(a, st, time, ventT, noDanger); return
    }
    if (ventQuick(a, vs, time, ventT, t, own, kill, missileDir, avoid, sysOn)) {
        a.safeVentUntil = time + ventT
        DecisionLog.out?.let { decisionEvent(a, time, "vstart-V2|ventT=" + ventT + "|own=" + own) }
        st.vent(); return
    }
    // B: above 0.7 flux longer than T with hard flux over 0.5, not under heavy threat -> BACK_OFF (0.5 s)
    if (a.highT > vs.highLimit && !lowHull && !vs.underThreat() && a.hard() > 0.5f && !avoid && !missileDir) {
        // BACK_OFF and DO_NOT_AUTOFIRE_NON_ESSENTIAL_GROUPS, both the flags' default 0.5 s (new.java:446-448)
        a.backOffFlagUntil = max(a.backOffFlagUntil, time + 0.5f)
        a.nonEssentialUntil = max(a.nonEssentialUntil, time + 0.5f)
        return
    }
    if (avoid) return
    ventMirror(a, vs, time, t, own, lowHull)
}

private fun VanillaSim.ventNow(a: Agent, st: DefenseResolver.Stepper, time: Float,
                               ventT: Float, noDanger: Boolean) {
    st.vent()
    // DO_NOT_BACK_OFF (and _EVEN_WHILE_VENTING) for a short vent with nothing around (new.java:359-362, :420-423)
    if (noDanger && ventT < 3f) a.doNotBackOffUntil = max(a.doNotBackOffUntil, time + ventT)
}

/**
 * Its own weapons as the vent module reads them (new.java:73-88): a PD weapon, one it can fire within the vent
 * (cooled down by then, its shot affordable with the flux the vent frees), one firing with under 2 s of cooldown,
 * one mid-burst, and whether its weapons' flux per second is under its dissipation x (1.5 - flux level).
 */
private fun VanillaSim.ventOwnWeapons(a: Agent, time: Float, ventT: Float): Int {
    val g = gunFor(a) ?: return W_LOW_USE
    val def = a.def ?: return W_LOW_USE
    val afford = a.fluxAvailable() + ventT * def.dissipation
    var bits = 0
    var fps = 0f
    val ws = g.shooter.weapons
    for (k in ws.indices) {
        val w = ws[k]
        if (g.volley.isDisabled(k, time) || (g.volley.ammoLeft(k) == 0 && w.ammoPerSecond <= 0f)) continue
        if (w.pd) bits = bits or W_PD
        val cd = g.volley.cooldownLeft(k)
        if (cd <= ventT && w.fluxCost < afford) bits = bits or W_CAN_FIRE
        val firing = g.volley.cycling(k)
        if (firing && cd < 2f) bits = bits or W_FIRING
        if (firing && cd <= 0f && (w.burstSize > 1 || w.mode == FireMode.BURST_BEAM)) bits = bits or W_BURST
        fps += when (w.mode) {
            FireMode.BEAM -> w.fluxCost
            FireMode.BURST_BEAM -> w.fluxCost / max(0.05f, w.chargeUp + w.burstDuration + w.cooldown)
            else -> w.fluxCost / max(0.05f, w.chargeUp + (w.burstSize - 1) * w.burstDelay + w.cooldown)
        }
    }
    if (fps < def.dissipation * (1.5f - a.flux())) bits = bits or W_LOW_USE
    return bits
}

/** V0's system gate (new.java:354-358): no system, or cooling down past the vent and off, or not a threat system. */
private fun VanillaSim.ventSystemOk(a: Agent, time: Float, ventT: Float): Boolean {
    if (a.ship.system == null) return true
    if (a.sysReadyAt - time >= ventT && time >= a.sysActiveUntil) return true
    val amount = a.info?.sysThreatAmount ?: -1f
    return if (amount >= 0f) amount <= 0f else gunFor(a)?.shooter?.systemThreat == null
}

/** Speed for the vent's arrival tests: cruise without the zero-flux boost, x2 phased-capable at low hard flux, + the system's. */
private fun ventSpeed(e: Agent, sysReady: Boolean): Float {
    var v = e.cruiseLim.maxSpeed
    if (e.info?.phase != null && e.hard() < 0.2f) v *= 2f
    if (sysReady) v += e.ship.system?.activeSpeedIncrease ?: 0f
    return v
}

/**
 * An enemy's system usable within the vent (cooldown, charges, not down 3 s; a civilian's only for a civilian [a]):
 * its burst movement counts (new.java:190-198).
 */
private fun ventSysReady(a: Agent, e: Agent, time: Float, ventT: Float): Boolean {
    val s = e.ship.system ?: return false
    if (e.info?.nonCombat == true && a.info?.nonCombatOrders != true) return false
    return e.sysReadyAt - time < ventT && s.charges > 0 && max(e.overloadLeft(), e.ventLeft()) < 3f
}

/**
 * KEEP_SHIELDS_ON and OK_TO_CANCEL_SYSTEM_USE_TO_VENT captured at the snapshot: system AIs set them while their system
 * runs, so they last its active time left (at least the flags' 0.5 s default).
 */
internal fun VanillaSim.capturedFlags(a: Agent, vs: VsState) {
    if (vs.keepShieldsUntil > -2f) return
    val flags = a.info?.flags ?: emptyList()
    val sysLeft = max(0.5f, a.sysActiveUntil)
    vs.keepShieldsUntil = if ("KEEP_SHIELDS_ON" in flags) sysLeft else -1f
    vs.okCancelUntil = if ("OK_TO_CANCEL_SYSTEM_USE_TO_VENT" in flags) sysLeft else -1f
}

/**
 * The danger ring (new.java:170-241): hostile ships (fighters: wings) not in its threat list within
 * Rr = 1,200 + 200 (ord - 1) (less the burst movement of a ready system): close when inside 0.67 Rr, or reaching it
 * before the vent ends.
 */
private fun VanillaSim.ventClose(a: Agent, vs: VsState, ventT: Float, time: Float): Boolean {
    val ownSpeed = a.cruiseLim.maxSpeed
    for (e in agents) {
        if (e.owner == a.owner || e.owner !in 0..1 || !alive(e) || vs.listed[e.index]) continue
        val sysReady = ventSysReady(a, e, time, ventT)
        var d = dist(a, e)
        if (sysReady) d -= e.ship.system?.burstPotential ?: 0f
        val rr = 1200f + 200f * (e.ord() - 1)
        if (d > rr) continue
        val gap = d - 0.67f * rr
        if (gap < 0f) return true
        val v = max(closing(e, a), ventSpeed(e, sysReady) - ownSpeed)
        if (v > 0f && gap / v + max(e.overloadLeft(), e.ventLeft()) < ventT) return true
    }
    for (f in fighterList) {
        if (f.dead || f.ship.owner == a.owner || f.ship.owner !in 0..1) continue
        val dx = a.body.x - f.body.x; val dy = a.body.y - f.body.y
        val d = length(dx, dy)
        if (d > 1200f) continue
        val gap = d - 0.67f * 1200f
        if (gap < 0f) return true
        val cl = ((f.body.vx - a.body.vx) * dx + (f.body.vy - a.body.vy) * dy) / max(1e-3f, d)
        val v = max(cl, f.lim.maxSpeed - ownSpeed)
        if (v > 0f && gap / v < ventT) return true
    }
    return false
}

/**
 * The danger fold (new.java:243-335): each listed threat and the target whose hit passes [ventDangerous] gives the time
 * it needs to reach its range (900 s if it can't close; capped at its poorly guided missiles' arrival - 1); one already
 * in range, or not a new minimum, zeroes it. Returns the fold, -2 when no threat was dangerous.
 */
private fun VanillaSim.ventSafe(a: Agent, vs: VsState, ventT: Float, time: Float, t: Int): Float {
    val st = a.stepper ?: return -2f
    val ownSpeed = a.cruiseLim.maxSpeed
    var safe = 1000f
    var any = false
    for (e in agents) {
        val k = e.index
        if (!vs.listed[k] && k != t) continue
        if (e.owner == a.owner || e.owner !in 0..1 || !alive(e)) continue
        val sysReady = ventSysReady(a, e, time, ventT)
        var d = dist(a, e)
        if (sysReady) d -= e.ship.system?.burstPotential ?: 0f
        val radii = a.ship.collisionRadius + e.ship.collisionRadius
        val down = max(e.overloadLeft(), e.ventLeft())
        var mEta = vs.mEta[k]
        var floor = 0f
        val sth = gunFor(e)?.shooter?.systemThreat
        if (sysReady && sth != null && sth.damage > 0f) {
            floor = sth.damage
            if (sth.speed < 10000f) mEta = min(mEta, max(0f, (d - radii) / sth.speed))
        }
        // the armor toward it (15 deg); as big = its size or more and not a civilian (new.java:244, :280)
        val armor = armorToward(a, angleOf(e.body.x - a.body.x, e.body.y - a.body.y), 15f)
        val big = if (e.info?.nonCombat == true) 0 else e.ord()
        if (!ventDangerous(vs.hit[k], armor, a.ord(), big, vs.evalHullDps, ventT, st.hull, floor)) continue
        any = true
        val v = max(closing(e, a), ventSpeed(e, sysReady) - ownSpeed)
        val gap = d - (vs.reach[k] + radii - 75f)
        var tt = 900f
        if (v > 0f) tt = max(0f, gap / v + down)
        if (mEta - 1f < tt) tt = mEta - 1f
        safe = if (tt < safe && gap > 0f) tt else 0f
    }
    return if (any) safe else -2f
}

/**
 * killChance (new.java:368-382): its target is overloaded or venting, or above 0.8 flux with low hull, and it can
 * fire within the vent, and the target isn't beyond 1.2 x its engagement range.
 */
private fun VanillaSim.ventKillChance(a: Agent, t: Int, own: Int): Boolean {
    if ((own and W_CAN_FIRE) == 0) return false
    // a fighter target: never overloaded or venting in the sim, its flux level ~0 (no shields): no kill chance
    val e = sysTgt(a, t)?.agent ?: return false
    val lowHull = (e.stepper?.hull ?: Float.MAX_VALUE) < 150f * e.ord()
    if (!(e.down() || (e.flux() > 0.8f && lowHull))) return false
    val far = dist(a, e) - (a.ship.collisionRadius + 0.75f * e.ship.collisionRadius) > 1.2f * (a.ranges?.base ?: a.ship.weaponReach)
    return !far
}

/**
 * V2, the quick vent (new.java:428-444): a vent under 3 s, every threat passive, no kill chance, no flux lead over its
 * target, the target under 0.8 flux, no damage for 0.5 s, its system off, not mid-burst, nothing inbound
 * (HAS_INCOMING_DAMAGE), over 0.2 flux, no missile coming, and in front of its target or out of its reach.
 */
private fun VanillaSim.ventQuick(a: Agent, vs: VsState, time: Float, ventT: Float, t: Int, own: Int, kill: Boolean,
                                 missileDir: Boolean, avoid: Boolean, sysOn: Boolean): Boolean {
    val st = a.stepper ?: return false
    val def = a.def ?: return false
    if (st.flux / max(1f, def.ventRate) >= 3f || !vs.allPassiveA || kill || sysOn || (own and W_BURST) != 0) return false
    if (time - a.lastDamage <= 0.5f || vs.hasIncoming || a.flux() <= 0.2f || missileDir || avoid) return false
    // a ship or a fighter / drone target (a fighter's free flux: [Tgt.fluxAvailable])
    val e = sysTgt(a, t) ?: return true
    if (a.fluxAvailable() > e.fluxAvailable() || e.flux() > 0.8f) return false
    // in front of its target (within 45 deg of its facing), or the target can't reach it within the vent
    val dx = a.body.x - e.body.x; val dy = a.body.y - e.body.y
    val d = max(1e-3f, length(dx, dy))
    val fr = Math.toRadians(e.body.facing.toDouble())
    val inFront = (dx * Math.cos(fr).toFloat() + dy * Math.sin(fr).toFloat()) / d > 0.71f
    val reach = if (t >= 0) vs.reach[t] else e.threatRange()
    val reaches = d < reach + a.ship.collisionRadius + e.ship.collisionRadius + 100f && max(e.overloadLeft(), e.ventLeft()) < ventT
    return inFront || !reaches
}

/**
 * V3 (new.java:513-526): its target venting, it over 0.65 flux (hard over 0.5 or flux over 0.8), no PD weapon, not
 * under heavy threat, its vent ending with the target's (-1 to +3 s): one in four checks.
 */
private fun VanillaSim.ventMirror(a: Agent, vs: VsState, time: Float, t: Int, own: Int, lowHull: Boolean) {
    if (lowHull || (own and W_PD) != 0 || vs.underThreat()) return
    // a fighter target never vents
    val e = sysTgt(a, t)?.agent ?: return
    val st = a.stepper ?: return
    if (!e.venting() || a.flux() <= 0.65f || !(a.hard() > 0.5f || a.flux() > 0.8f)) return
    val mine = st.flux / max(1f, a.def?.ventRate ?: 1f)
    val theirs = e.ventLeft()
    if (mine < theirs + 3f && mine > theirs - 1f && roll01(a, time, 5) > 0.75f) { DecisionLog.out?.let { decisionEvent(a, time, "vstart-V3") }; st.vent() }
}

/**
 * Vanilla's vent danger test (new.java:280-287, RC7) on the numbers: [shot] the enemy's biggest hit, after the armor
 * (damage x (1 - min(armor / (armor + hit), 0.85))), at least [floor] (a ready damage system's threat damage), must be
 * 5 % of the armor (10 % for cruisers and capitals), and the enemy as big, or that hit 20 % of the armor, or the hull
 * DPS aimed at it ([taken]) x that reduction able to take the hull within 10 x the vent time (at least 3 s).
 */
internal fun ventDangerous(shot: Float, armor: Float, ownOrd: Int, enemyOrd: Int, taken: Float, ventT: Float, hull: Float,
                           floor: Float = 0f): Boolean {
    val mult = 1f - min(armor / max(1e-3f, armor + shot), 0.85f)
    val dmg = max(floor, shot * mult)
    val frac = if (ownOrd <= 3) 0.05f else 0.1f
    if (dmg < armor * frac) return false
    return enemyOrd >= ownOrd || taken * mult * max(ventT * 10f, 3f) >= hull || dmg >= 0.2f * armor
}

/**
 * Vanilla's threat hit strength (_c57.java:610-732, RC7): the largest per-shot hit of [e]'s weapons that reach [a] at
 * [d] (range x 1.05 + both radii; with ammo or regenerating it), as [shotStrength] rates it.
 */
internal fun VanillaSim.maxShotOn(e: Agent, a: Agent, d: Float): Float {
    val ws = gunFor(e)?.shooter?.weapons ?: return 0f
    val radii = a.ship.collisionRadius + e.ship.collisionRadius
    var best = 0f
    for (w in ws) {
        if (d > w.range * 1.05f + radii) continue
        if (w.ammo == 0 && w.ammoPerSecond <= 0f) continue
        best = max(best, shotStrength(w))
    }
    return best
}

// ------------------------------------------------------------------------------------------- phase cloak AI

/**
 * Vanilla's phase AI (null.java:73-669, RC7), for both sides. Every step: a cloaked ship sets DO_NOT_VENT (0.5 s) and
 * stays put while STAY_PHASED lasts; DO_NOT_USE_FLUX uncloaks it; venting or overloaded drops the cloak. Decisions
 * every 0.1-0.2 s ([phaseDecide]); a toggle at most once per 0.5 s.
 */
internal fun VanillaSim.phaseAi(a: Agent, time: Float, incoming: PriorityQueue<Hit>?) {
    val ph = a.info!!.phase!!
    val st = a.stepper!!
    val vs = vsOf(a)
    val dt = DT * a.tm()
    a.phaseCd = max(0f, a.phaseCd - dt)
    vs.sinceToggle += dt
    vs.sinceAttack += dt
    if (vs.attackGap < 0f) {
        // the last attack uncloak before the snapshot is unknown: a random point of its 2-8 s cycle
        vs.attackGap = a.attackUncloakGap
        vs.sinceAttack = vs.attackGap * roll01(a, 0f, 6)
    }
    if (a.down() && a.phased) { a.phased = false; a.phaseCd = ph.cooldown; a.uncloakedAt = time }
    if (!a.down() && !(a.phased && time < vs.stayUntil)) {
        if (a.phased) { a.doNotVentUntil = max(a.doNotVentUntil, time + 0.5f); vs.cloakedFor += dt } else vs.cloakedFor = 0f
        if (!a.phased || vs.cloakedFor >= 0.01f) {
            val t = targetOf(a).takeIf { it >= 0 }?.let { agents[it] }
            if (a.phased && doNotUseFlux(a, time, t)) phaseToggle(a, vs, ph, st, time)
            else if (time >= vs.phaseNext) {
                vs.phaseNext = time + 0.1f + 0.1f * roll01(a, time, 7)
                phaseDecide(a, vs, ph, st, time, incoming, t)
            }
        }
    }
    st.phased = a.phased
    st.phaseUpkeep = if (a.phased) ph.fluxPerSecond else 0f
    st.phaseHardFlux = ph.hardFlux
    st.phaseNoHardDissipation = ph.noHardDissipation
}

/** The cloak toggle (null.java:652-669): at most once per 0.5 s; cloaking needs the cooldown done and the flux. */
private fun VanillaSim.phaseToggle(a: Agent, vs: VsState, ph: PhaseInfo, st: DefenseResolver.Stepper, time: Float) {
    if (vs.sinceToggle < 0.5f) return
    if (!a.phased && (a.phaseCd > 0f || st.maxFlux - st.flux < ph.fluxPerUse)) return
    vs.sinceToggle = 0f
    a.phaseToggleAt = time
    if (!a.phased) { a.phased = true; st.addFlux(ph.fluxPerUse, ph.hardFlux); a.doNotVentUntil = max(a.doNotVentUntil, time + 0.5f) }
    else { a.phased = false; a.phaseCd = ph.cooldown; a.uncloakedAt = time }
}

/**
 * One decision (null.java:104-640): cloak to travel (no target, nothing within 3,000 aimed at it) or uncloak to dump
 * hard flux then; the brawler's flux-dump cloak ([phaseBrawler]); then the eval (every hostile weapon assumed to fire
 * while cloaked, burst DPS over the cooldown): danger (a dangerous volume inbound, armor DPS over half the armor, low
 * hull under 1/8 of it, a dying target close), critical DPS, far from the target, the can't-afford latch; cloak on
 * danger or to close a far target, uncloak to attack (target within 15 deg of the aim, the attack gap passed), on a
 * helpless target, when safe, or with no target.
 */
private fun VanillaSim.phaseDecide(a: Agent, vs: VsState, ph: PhaseInfo, st: DefenseResolver.Stepper,
                                   time: Float, incoming: PriorityQueue<Hit>?, t: Agent?) {
    threatEval(a, time)
    val phased = a.phased
    val hard = a.hard()
    val missileDir = !shieldMissileDir(a, time).isNaN()
    var engaged = false
    for (e in agents) if (e.owner != a.owner && e.owner in 0..1 && alive(e) && dist(a, e) < 3000f) { engaged = true; break }
    val quiet = vs.total <= 0f || vs.allPassiveA
    val travel = t == null && !engaged && (phased || a.body.speed > a.ship.maxSpeed * 0.5f) && quiet
    if (travel) {
        if (!phased && hard <= 0f) { phaseToggle(a, vs, ph, st, time); return }
        if (phased && hard > 0.25f && !missileDir) { phaseToggle(a, vs, ph, st, time); return }
        if (phased) return
    }
    if (phaseBrawler(a, vs, ph, st, time, t)) return
    // the eval: 360 deg, 5,000, cooldown + 1 s of projectiles; weapons over the cooldown (half when uncloaked)
    val rating = a.def?.armor?.rating ?: 0f
    // the armor toward the primary threat (90 deg), else the rating (null.java:262-265)
    val p = vs.primary
    val armor = if (p >= 0) armorToward(a, angleOf(agents[p].body.x - a.body.x, agents[p].body.y - a.body.y), 90f) else rating
    vs.clearScan()
    val bigTotal = projScan(a, vs, incoming, time, 0f, 360f, ph.cooldown + 1f, SCAN_PHASE, 5000f)
    weaponScan(a, vs, time, 0f, 360f, 5000f, ph.cooldown * (if (phased) 1f else 0.5f), assumeFiring = phased, burst = true, missiles = false)
    val bigShot = bigTotal > rating * 0.5f || bigTotal > st.hull * 0.25f
    var danger = bigShot
    var armorDps = armorDpsOf(a, vs)
    var hullDps = hullDpsOf(a, vs)
    if (vs.scanEta > a.phaseCd + 0.2f && !phased) { danger = false; armorDps = 0f; hullDps = 0f }
    phaseRest(a, vs, ph, st, time, t, bigShot, danger, armorDps, hullDps, armor, missileDir)
}

/**
 * The brawler rules (null.java:150-235): a phase_brawler, a non-frigate facing a target its size or bigger, or a
 * cruiser or capital cloaks to bleed soft flux (>= 0.95 flux, or >= 0.85 while not firing, with > 0.1 soft) or to
 * reload (not firing, half its weapon weight reloading), and stays cloaked while dumping or reloading.
 */
private fun VanillaSim.phaseBrawler(a: Agent, vs: VsState, ph: PhaseInfo, st: DefenseResolver.Stepper,
                                    time: Float, t: Agent?): Boolean {
    val frig = a.ship.hullClass == HullClass.FRIGATE
    val brawler = a.info?.phaseBrawler == true || (!frig && t != null && t.ord() >= a.ord()) || a.ord() >= 4
    if (!brawler) return false
    val g = gunFor(a) ?: return false
    var total = 0f; var reloading = 0f; var firing = false; var burstFlux = 0f
    val ws = g.shooter.weapons
    for (k in ws.indices) {
        val w = ws[k]
        val wt = when (w.size) { 3 -> 8f; 2 -> 4f; else -> 1f }
        total += wt
        val cd = g.volley.cooldownLeft(k)
        val ammo = g.volley.ammoLeft(k)
        if (cd >= 0.7f || (w.ammoPerSecond > 0.1f && ammo in 0 until w.maxAmmo)) reloading += wt
        val cyc = g.volley.cycling(k)
        if (cyc && cd <= 0f && !w.pd) firing = true
        burstFlux += w.fluxCost
    }
    val reload = reloading / max(1f, total)
    val soft = a.flux() - a.hard()
    val free = st.maxFlux - st.flux
    if (!a.phased && a.phaseCd <= 0f) {
        if ((a.flux() >= 0.95f && soft > 0.1f) || (a.flux() >= 0.85f && soft > 0.1f && !firing) || (!firing && reload > 0.49f)) {
            vs.stayUntil = time + 0.25f; vs.dumpingUntil = time + 0.5f
            phaseToggle(a, vs, ph, st, time)
            return true
        }
    } else if (a.phased && ((time < vs.dumpingUntil && soft > 0.03f && free < burstFlux * 1.25f) ||
            (reload > 0f && a.hard() < 0.8f && soft > 0.03f))) {
        vs.stayUntil = time + 0.25f; vs.dumpingUntil = time + 0.5f
        return true
    }
    return false
}

/** The rest of [phaseDecide] (null.java:273-640): far, behind, critical, the latch, and the cloak / uncloak rules. */
private fun VanillaSim.phaseRest(a: Agent, vs: VsState, ph: PhaseInfo, st: DefenseResolver.Stepper,
                                 time: Float, t: Agent?, bigShot: Boolean, danger0: Boolean, armorDps: Float, hullDps: Float,
                                 armor0: Float, missileDir: Boolean) {
    var danger = danger0
    val phased = a.phased
    val hp = st.hull
    val hullLevel = hp / max(1f, a.def?.maxHull ?: hp)
    val d = if (t == null) Float.MAX_VALUE else dist(a, t)
    val rr = a.ship.collisionRadius + (t?.ship?.collisionRadius ?: 0f) * 0.75f
    val far = t != null && d - rr > 1.2f * (a.ranges?.base ?: a.ship.weaponReach)
    // behind the target: outside its front arc (wider vs a front shield's gap; widening after 3 s cloaked)
    var behindWide = false
    if (t != null) {
        var arc2 = 90f
        val sd = t.def
        if (sd != null && sd.shield == ShieldKind.FRONT) arc2 = (360f - sd.shieldArc + 30f).coerceIn(25f, 120f)
        arc2 = min(arc2 + max(0f, vs.cloakedFor - 3f) * 15f, 300f)
        if (t.ship.hullClass == HullClass.FRIGATE || t.ship.hullClass == HullClass.FIGHTER) arc2 = max(arc2, 235f)
        val off = abs(shortestRotation(angleOf(a.body.x - t.body.x, a.body.y - t.body.y), t.body.facing))
        behindWide = off >= 180f - arc2 / 2f
    }
    var critical = armorDps > armor0 * 3f ||
        ((hullDps > hp * 0.2f && hullLevel < 0.75f) || hullDps > hp * 0.33f) && (!behindWide || hullLevel < 0.25f)
    val deadly = hullDps > hp * 0.5f
    if (t != null && !far && vs.cloakedFor > 3f && phased && !bigShot && !deadly && criticalLapses(a, vs, t)) critical = false
    // IN_CRITICAL_DPS_DANGER: 0.2 s while critical, else unset (null.java:359-363; the disruptor's and entropy AIs read it)
    vs.criticalUntil = if (critical) time + 0.2f else -1f
    val armor = armor0 * 0.5f
    danger = danger || armorDps > armor
    // a dying target close by (it can explode), or one volley kills it; overlapping it
    val tLow = t != null && ((t.stepper?.hull ?: Float.MAX_VALUE) < 150f * t.ord() || (t.stepper?.hull ?: Float.MAX_VALUE) < volleyOn(a, t))
    var explode = false; var overlap = false; var deepOverlap = false
    if (t != null) {
        val radii = a.ship.collisionRadius + t.ship.collisionRadius
        val explR = if (t.ship.explosionRadius > 0f) t.ship.explosionRadius else t.ship.collisionRadius + min(200f, t.ship.collisionRadius)
        explode = tLow && d < a.ship.collisionRadius + explR + 50f
        danger = danger || explode
        overlap = d < radii || explode
        deepOverlap = d < radii * 0.7f
    }
    val lowHull = hp < 150f * a.ord()
    val armorHit = armorDps > armor * 0.25f
    if (armorHit && lowHull) danger = true
    // the phased BACK_OFF: in danger, hard flux at 80 % of the speed floor's level, a bigger target facing it (2-4 s)
    // (not during an attack run, its 1 s timeout or in a good spot: null.java:385-395)
    if (danger && a.hard() > 0.8f * phaseFloorFlux(ph) && t != null && t.ord() > a.ord() && phased && time >= a.backOffFlagUntil &&
        !vs.attackRun && time >= vs.attackRunTimeout && !vs.goodSpot &&
        abs(shortestRotation(t.body.facing, angleOf(a.body.x - t.body.x, a.body.y - t.body.y))) <= 15f)
        a.backOffFlagUntil = max(a.backOffFlagUntil, time + 2f + 2f * roll01(a, time, 8))
    phaseAttackRun(a, vs, ph, st, time, t, critical, d, rr)
    // PHASE_ATTACK_RUN_IN_GOOD_SPOT: behind the target (the wide arc), not critical, hard flux under 0.75 (null.java:529-533)
    vs.goodSpot = behindWide && !critical && a.hard() < 0.75f
    // the can't-afford latch: free flux under the use + half a second's upkeep (cloaked: half a second's), until 2x
    val half = ph.fluxPerSecond * 0.5f
    val free = st.maxFlux - st.flux
    val cantAfford = free < ph.fluxPerUse + half || (phased && free < half)
    if (free >= ph.fluxPerUse * 2f + half * 4f) a.phaseLatch = false
    if (cantAfford || (a.phaseLatch && !bigShot && !lowHull)) {
        if (cantAfford) a.phaseLatch = true
        if (phased) phaseToggle(a, vs, ph, st, time)
        return
    }
    phaseChoose(a, vs, ph, st, time, t, bigShot, danger, critical, deadly, far, armorHit, lowHull, explode, overlap,
        deepOverlap, missileDir)
}

/**
 * The cruise speed the phase AI's approach compares (null.java:560-568, RC7): the engine's getCruiseSpeed less the
 * zero-flux boost unless the boost is active. getCruiseSpeed always includes the boost (entities/ship/H.java:573-579:
 * the max-speed stat, + the boost when it is off), so a ship whose boost is on counts its boosted speed. The sim used
 * the unboosted cruise on both sides: a zero-flux phase ship chasing a fleeing target saw itself no faster than it
 * and cloaked to approach, which vanilla doesn't (vv-capture4 seed 8, a Harbinger: phased 0.65 vs 0).
 */
internal fun VanillaSim.phaseCruise(e: Agent): Float = phaseCruiseSpeed(e.cruiseLim.maxSpeed, e.boostSpeed, e.baseLim === e.boostedLim)

/** [phaseCruise]'s rule: getCruiseSpeed (cruise + the boost) less the boost unless it is active. */
internal fun phaseCruiseSpeed(cruise: Float, boost: Float, boostOn: Boolean): Float = (cruise + boost) - if (boostOn) 0f else boost

/**
 * Whether 3 s cloaked near its target lets the critical danger lapse (null.java:318-357, RC7): only when no other ship
 * of its side (not a fighter) is within 3,000 + the target's radius of the target, or the nearest such one is engaging
 * it: the target's own target, or within 30 deg of the target's facing, and closer to it (edge to edge) than both their
 * reaches. (Vanilla also lets it lapse when the ship's CR rose above its deployment CR, which doesn't happen in a
 * fight.) The sim used to let it lapse always, so a phase ship under fire uncloaked to attack after 3 s where vanilla
 * stays cloaked up to its flux limit (vv-capture3 seed 1, a Grendel at 418-423: cloaked 5 s really, 0.3 of it in the sim).
 */
private fun VanillaSim.criticalLapses(a: Agent, vs: VsState, t: Agent): Boolean {
    var ally: Agent? = null; var best = 3000f + t.ship.collisionRadius
    for (e in agents) {
        if (e === a || e.owner != a.owner || !alive(e) || e.ship.isFighter || e.ship.isModule) continue
        val d = dist(t, e)
        if (d < best) { best = d; ally = e }
    }
    if (ally == null) return criticalLapseRule(false, false, 0f, 0f, 0f)
    val engaged = (t.target >= 0 && agents[t.target] === ally) ||
        abs(shortestRotation(t.body.facing, angleOf(ally.body.x - t.body.x, ally.body.y - t.body.y))) <= 15f
    return criticalLapseRule(true, engaged, best - ally.ship.collisionRadius - t.ship.collisionRadius, reachOf(ally), vs.reach[t.index])
}

/** [criticalLapses]' rule (null.java:349-353): no ally near the target, or the nearest one engaging it within both reaches. */
internal fun criticalLapseRule(hasAlly: Boolean, engaged: Boolean, edge: Float, allyReach: Float, targetReach: Float): Boolean =
    !hasAlly || (engaged && edge < allyReach && edge < targetReach)

/** A ship's threat reach as the evaluator's entry holds it: its longest aimed (not poorly guided, not bomb) weapon, >= 300. */
private fun VanillaSim.reachOf(e: Agent): Float {
    var r = 300f
    val g = gunFor(e) ?: return r
    for (w in g.shooter.weapons) {
        val poor = w.missile != null && (w.noAim || w.aimHint == 1)
        if (!poor && !w.bomb) r = max(r, w.range)
    }
    return r
}

/**
 * The phase AI's PHASE_ATTACK_RUN (null.java:366-481, RC7): kept while cloaked and critical (or already on), out of the
 * target's narrow rear arc or deep inside it, the target not helpless; else, once a second (PHASE_ATTACK_RUN_TIMEOUT),
 * rolled at the chance the flux left after reaching the point behind the target allows. Only a frigate attacking a
 * frigate or bigger with nothing hostile beyond it (60 deg, + 1,000) and the flux for the run keeps it; a frigate's run
 * on a frigate or a smaller target ends behind it within the attack range.
 */
private fun VanillaSim.phaseAttackRun(a: Agent, vs: VsState, ph: PhaseInfo, st: DefenseResolver.Stepper, time: Float,
                                      t: Agent?, critical: Boolean, d: Float, rr: Float) {
    val was = vs.attackRun
    val helpless = t != null && (t.overloadLeft() > 3f || (t.venting() && t.ventLeft() > 4f))
    // behind the target, the narrow arc (var31)
    var behind = false
    if (t != null) {
        var arc = 90f
        val sd = t.def
        if (sd != null && sd.shield == ShieldKind.FRONT) arc = (360f - min(360f, sd.shieldArc + 40f)).coerceIn(25f, 120f)
        arc = min(arc + max(0f, vs.cloakedFor - 3f) * 15f, 300f)
        if (t.ship.hullClass == HullClass.FRIGATE || t.ship.hullClass == HullClass.FIGHTER) arc = max(arc, 270f)
        behind = abs(shortestRotation(angleOf(a.body.x - t.body.x, a.body.y - t.body.y), t.body.facing)) >= 180f - arc / 2f
    }
    var run = (!behind || d < rr * 0.75f) && a.phased && (critical || was) && !helpless
    // the run's flux: to the point behind the target at the phased speed, the cloak's upkeep less dissipation (var88/var89)
    var feasible = false; var chance = 0f
    if (t != null) {
        val back = Math.toRadians((t.body.facing + 180f).toDouble())
        val bx = t.body.x + cos(back).toFloat() * (rr + 50f); val by = t.body.y + sin(back).toFloat() * (rr + 50f)
        val toGo = length(bx - a.body.x, by - a.body.y)
        val hard = a.hard()
        var speed = a.cruiseLim.maxSpeed + closing(a, t) / max(0.01f, a.tm())
        val floorAt = phaseFloorFlux(ph)
        if (floorAt > 0f) {
            val mult = phaseFloor(ph) + phaseSpan(ph) * (1f - hard / floorAt)
            speed *= (phaseFloor(ph) + mult) / 2f / mult
        }
        if (speed > 10f && (hard < 0.25f || was)) {
            val tt = toGo / speed
            val maxF = max(1f, st.maxFlux)
            val cost = tt * ph.fluxPerSecond / maxF
            val diss = min((a.def!!.dissipation - ph.fluxPerSecond) * tt / maxF, a.flux() - hard)
            val after = a.flux() + cost - diss
            if (after <= 0.75f) { feasible = true; chance = 1f - after / 0.75f * 0.75f }
        }
    }
    if (time >= vs.attackRunTimeout) {
        if (!run && !behind && !was && !critical && !helpless) run = roll01(a, time, 21) < chance
        vs.attackRunTimeout = time + 1f
    }
    if (t != null && (t.ship.hullClass == HullClass.FIGHTER || t.ord() < a.ord())) run = false
    if (!feasible) run = false
    val frigate = a.ship.hullClass == HullClass.FRIGATE
    if (a.ord() >= 4 || (a.info?.phaseBrawler == true && !frigate) || (!frigate && t != null && t.ord() >= a.ord())) run = false
    if (t != null) {
        if (hostilesBeyond(a, t, d + 1000f) > 0) run = false
        val tFrig = t.ship.hullClass == HullClass.FRIGATE
        if (d < (a.ranges?.base ?: a.ship.weaponReach) * 0.9f + rr && !critical && behind && ((frigate && tFrig) || t.ord() < a.ord())) run = false
    }
    vs.attackRun = run
}

/** Hostile ships (fighters: wing leaders) other than [t] within 60 deg of [a]'s bearing to it, beyond it and within [maxD] (OO0O.java:2098-2125). */
private fun VanillaSim.hostilesBeyond(a: Agent, t: Agent, maxD: Float): Int {
    val d = dist(a, t)
    val brg = angleOf(t.body.x - a.body.x, t.body.y - a.body.y)
    var n = 0
    for (e in agents) {
        if (e === t || e.owner == a.owner || e.owner !in 0..1 || !alive(e) || e.phased) continue
        val de = dist(a, e)
        if (abs(shortestRotation(brg, angleOf(e.body.x - a.body.x, e.body.y - a.body.y))) < 60f &&
            de > d + t.ship.collisionRadius + e.ship.collisionRadius && de < maxD) n++
    }
    for (f in fighterList) {
        if (f.dead || f.ship.owner == a.owner || f.ship.owner !in 0..1 || f.wing?.leader !== f) continue
        val de = length(f.body.x - a.body.x, f.body.y - a.body.y)
        if (abs(shortestRotation(brg, angleOf(f.body.x - a.body.x, f.body.y - a.body.y))) < 60f &&
            de > d + t.ship.collisionRadius + f.ship.collisionRadius && de < maxD) n++
    }
    return n
}

/**
 * The best weapon group's burst damage on [t] (null.java:485-511, RC7): per group, its weapons pointing within 45 deg of
 * [t], each its derived burst damage, else max(damage per shot, DPS); the largest group, x the target's hull damage
 * taken. The sim summed every weapon and took a burst beam's DPS for its burst. Weapons of an unknown group (-1, older
 * snapshots) count as one group.
 */
private fun VanillaSim.volleyOn(a: Agent, t: Agent): Float {
    val g = gunFor(a) ?: return 0f
    val brg = angleOf(t.body.x - a.body.x, t.body.y - a.body.y)
    val ws = g.shooter.weapons
    val sums = FloatArray(8)
    for (k in ws.indices) {
        if (!weaponPointsAt(g, k, a.body.facing, brg, 45f)) continue
        val w = ws[k]
        sums[(w.group + 1).coerceIn(0, 7)] += volleyDamage(w)
    }
    return (sums.maxOrNull() ?: 0f) * (t.def?.armor?.hullDamageTakenMult ?: 1f)
}

/** One weapon's part of [volleyOn]: its derived burst damage ([derivedBurstDamage]), else max(damage per shot, DPS). */
internal fun volleyDamage(w: SimWeapon): Float {
    val bd = derivedBurstDamage(w)
    return if (bd > 0f) bd else max(w.damage, w.sustainedDps)
}

/**
 * A weapon's derived burst damage (WeaponSpreadsheetLoader.java:337-405, RC7), -1 none: a burst beam's DPS over its
 * burst with a third of its ramps; a projectile burst of 2-100 shots whose burst delay is under the refire delay, its
 * shots; anything else (continuous beams, single shots) none.
 */
internal fun derivedBurstDamage(w: SimWeapon): Float = when {
    w.mode == FireMode.BEAM -> -1f
    w.mode == FireMode.BURST_BEAM -> w.damage * w.burstDuration
    w.burstSize in 2..100 && w.burstDelay < w.cooldown -> w.damage * w.burstSize
    else -> -1f
}

/**
 * The phase AI's weapon-scan DPS in burst mode (C.java:867-889, RC7, the spec's derived stats): the burst damage over
 * its duration (a burst beam: charge-up + charge-down + burst; a projectile burst: the charge + the delays), else one
 * shot over min(1 / rate of fire, [look]) (at least 0.05 s); the duration capped at twice [look]. A continuous beam has
 * no burst damage and no damage per shot, so it keeps its sustained DPS. The sim gave it its DPS over 0.05 s (20x: a
 * Shrike's tactical lasers read 1,500 each, so a 900-hp Shade stayed critical and cloaked a whole forecast;
 * vv-capture10 seed 8, 1199.7).
 */
internal fun scanBurstDps(wp: SimWeapon, look: Float): Float {
    if (wp.mode == FireMode.BEAM) return wp.sustainedDps
    var bDmg = derivedBurstDamage(wp)
    var bDur: Float
    if (bDmg > 0f) {
        bDur = if (wp.mode == FireMode.BURST_BEAM) (if (wp.beamBurst > 0f) wp.rampUp + wp.rampDown + wp.beamBurst else wp.burstDuration)
        else wp.chargeUp + wp.burstDelay * (wp.burstSize - 1)
    } else {
        val n = max(1, wp.burstSize)
        bDmg = wp.damage
        bDur = max(0.05f, min((wp.burstDelay * (n - 1) + wp.chargeUp + wp.cooldown) / n, look))
    }
    if (bDur > look * 2f) bDur = look * 2f
    return if (bDmg > 0f && bDur > 0f) bDmg / bDur else wp.sustainedDps
}

/** The cloak / uncloak choice (null.java:549-630). */
private fun VanillaSim.phaseChoose(a: Agent, vs: VsState, ph: PhaseInfo, st: DefenseResolver.Stepper,
                                   time: Float, t: Agent?, bigShot: Boolean, danger: Boolean, critical: Boolean, deadly: Boolean,
                                   far: Boolean, armorHit: Boolean, lowHull: Boolean, explode: Boolean, overlap: Boolean,
                                   deepOverlap: Boolean, missileDir: Boolean) {
    val phased = a.phased
    val hard = a.hard()
    // the attack run's approach (far, the target not closing, low hard flux: 25 % / 50 % of the speed floor's level,
    // the ship's phase_cloak_flux_level_for_min_speed_mod on 0.5: null.java:372-378, 570-577)
    var approach = false; var approachSoft = false
    if (t != null && far) {
        val cl = closing(t, a)
        val rel = max(cl, phaseCruise(a) - phaseCruise(t))
        val floor = phaseFloorFlux(ph)
        if (cl < 20f && !a.backingOff && rel < 20f) { approach = hard < floor * 0.25f; approachSoft = hard < floor * 0.5f }
    }
    if (!(phased || bigShot || far || vs.sinceAttack >= 2f || deadly)) return
    if (!phased && danger) { phaseToggle(a, vs, ph, st, time); return }
    val sysBusy = a.ship.system != null && time < a.sysActiveUntil
    if (!phased && !danger && sysBusy) return
    if (!phased && armorHit && far && phaseSpeedMult(ph, hard) > 0.7f) { phaseToggle(a, vs, ph, st, time); return }
    if (!phased && approach) { phaseToggle(a, vs, ph, st, time); return }
    if (!phased) return
    val facing = a.body.facing
    val aimed = t != null && abs(shortestRotation(facing, angleOf(t.body.x - a.body.x, t.body.y - a.body.y))) <= 15f
    val inView = t == null || abs(shortestRotation(facing, angleOf(t.body.x - a.body.x, t.body.y - a.body.y))) <= 30f
    val helpless = t != null && (t.overloadLeft() > 3f || (t.venting() && t.ventLeft() > 4f))
    val attackRun = vs.attackRun
    if (!bigShot && !far && aimed && !explode && !deepOverlap && vs.sinceAttack > vs.attackGap && !critical && !attackRun && !overlap) {
        vs.attackGap = 2f + 6f * roll01(a, time, 9)
        vs.sinceAttack = roll01(a, time, 10)
        phaseToggle(a, vs, ph, st, time)
    } else if (helpless && !danger && !far && inView && !deepOverlap) phaseToggle(a, vs, ph, st, time)
    else if (!danger && !armorHit && !approachSoft && inView && !missileDir && !deepOverlap) phaseToggle(a, vs, ph, st, time)
    else if (vs.cloakedFor > 0.01f && t == null && !danger && inView && !deepOverlap) phaseToggle(a, vs, ph, st, time)
}

// ------------------------------------------------------------------------------------------------ shield AIs

/**
 * Vanilla's shield AIs for vanilla ships, every step (omni J.java:50-313, front Q.java:37-144, RC7): first the
 * threat evaluator and the ship's own eval (every ship, the vent module reads them), the behaviour module's shield flag
 * ([shieldBleed]); then, unless overloaded or venting: DO_NOT_USE_SHIELDS drops it, the overload-avoidance drop
 * ([evalDrop]), DO_NOT_USE_FLUX, and the omni / front rules. A dropped shield can't come back for 0.35 s (its OUT
 * state; the AI raises only an idle shield).
 */
internal fun VanillaSim.shieldAi(a: Agent, time: Float, incoming: PriorityQueue<Hit>?, stepSpan: Int = 1) {
    val st = a.stepper ?: return
    val def = a.def ?: return
    threatEval(a, time)
    ownEval(a, time, incoming)
    shieldBleed(a, time, incoming)
    if (def.shield == ShieldKind.NONE) return
    val vs = vsOf(a)
    if (!vs.aiOnInit) { vs.aiOnInit = true; if (!def.shieldOn && !a.down()) st.shieldDown = true }
    if (a.down()) {
        // the shield is off through an overload or vent; the AI raises it again after
        st.shieldDown = true
        vs.fluxHoldT = 0f; vs.onT = 0f; vs.frontFluxT = 0f
        return
    }
    // REPLAY_REALSHIELD_VANILLA: the trace's shield state instead of the rules below (a replay oracle; off in the game)
    SimDebug.realShieldVanilla?.get(a.id)?.let { real ->
        val k = (time / DT).toInt()
        if (k in real.indices) { dbgWhy(a, "oracle"); st.shieldDown = !real[k]; return }
    }
    val on = !st.shieldDown
    capturedFlags(a, vs)
    dbgWhy(a, "ai")
    if (time < a.noShieldUntil) { dbgWhy(a, "bleed"); if (on) shieldOff(a, vs, time, "bleed"); return }
    if (evalDrop(a, time, incoming) && on) {
        dbgWhy(a, "evalDrop")
        shieldOff(a, vs, time, "evalDrop")
        if (def.shield == ShieldKind.OMNI) vs.fluxHoldT = 0f else vs.frontFluxT = 0f
        return
    }
    if (def.shield == ShieldKind.OMNI) omniShieldAi(a, vs, time, on, stepSpan) else frontShieldAi(a, vs, time, on, stepSpan)
}

/**
 * Vanilla's missileDir as the shield AIs read it (CollisionAnalysisModule.java, RC7; shields.md §1.3), a world angle
 * (NaN: none): every hostile live missile goes through the module's filter ([missileDirScore]); the one scored highest
 * this pass sets it, and it is held for T_look / 4 after the last pass that set one (:505-533; T_look = min(5, top
 * speed / mean of acceleration and deceleration), :687-695). A DEM waiting to fire (or a MIRV carrying DEMs) counts
 * from far off through its negative ETA modifier, as vanilla's does, so a ship keeps its shield up while Hydra or
 * Dragonfire warheads close in and through the frame between a bomb-pumped DEM vanishing and its payload landing
 * (capture3 seed 2 Monitor 132.89: the old ETA test lost the Hydra warheads after the split; 2,800 raw past the shield
 * and 1,500 hull lost, vs none real).
 * [prevAny]: whether the previous pass had a missile through the module's gate (its "stale" flag, :485-487, 516).
 */
internal class MissileDirScan : LiveMissileVisitor {
    var step = -1
    var dir = Float.NaN
    var setAt = -1e9f
    var prevAny = false
    // the pass in progress
    private var x = 0f; private var y = 0f; private var vx = 0f; private var vy = 0f; private var r = 0f
    private var front = false; private var tLook = 5f
    private var best = 0f; private var bestDir = Float.NaN; private var any = false
    private val out = FloatArray(2)

    fun scan(sim: VanillaSim, a: Agent, time: Float, step: Int): Float {
        if (this.step >= 0 && step - this.step < 2) return dir
        this.step = step
        val acc = 0.5f * (a.baseLim.acceleration + a.baseLim.deceleration)
        tLook = if (acc > 0f) min(5f, a.baseLim.maxSpeed / acc) else 5f
        x = a.body.x; y = a.body.y; vx = a.body.vx; vy = a.body.vy; r = a.ship.collisionRadius
        front = a.def?.shield == ShieldKind.FRONT
        best = 0f; bestDir = Float.NaN
        val wasAny = any
        any = false
        val ams = sim.activeMissiles
        val aOwn = a.owner
        if (ams != null && aOwn in 0..1) {
            val n = ams.bySideN[aOwn]
            if (n > 0) {
                val list = ams.bySide[aOwn]
                val pad = r + 1251f
                for (k in 0 until n) list[k]!!.forEachLiveNear(x, y, pad, this, includeMines = false)
            }
        } else {
            val sims = sim.catMissileSims
            if (sims.isNotEmpty()) {
                val owners = sim.catMissileOwner
                val pad = r + 1251f
                for (mk in sims.indices) if (owners[mk] == aOwn) sims[mk].forEachLiveNear(x, y, pad, this, includeMines = false)
            } else {
                sim.forEachHostileMissile(a, this)
            }
        }
        prevAny = wasAny
        if (best > 0f) { dir = bestDir; setAt = time } else if (time - setAt > tLook * 0.25f) dir = Float.NaN
        return dir
    }

    override fun visit(x: Float, y: Float, vx: Float, vy: Float, radius: Float, owner: Int, damage: Float, maxSpeed: Float,
                       etaModifier: Float, targetId: String?, isMine: Boolean, mineRange: Float, untilBlast: Float,
                       isGuided: Boolean, kind: DamageKind) {
        // an unguided missile (no turn rate) gets 5 s more in the gate (CollisionAnalysisModule.java:298-301, RC7)
        missileDirScore(this.x - x, this.y - y, vx - this.vx, vy - this.vy, r, radius, damage, maxSpeed, etaModifier,
            front, if (!isGuided && !isMine) tLook + 5f else tLook, out)
        if (out[0] >= 0f) any = true
        if (out[1] > best) { best = out[1]; bestDir = angleOf(x - this.x, y - this.y) }
    }
}

/**
 * One missile through the collision module's missile filter (CollisionAnalysisModule.java:167-185, 264-433, RC7), seen
 * from the ship: [dx], [dy] ship minus missile, [rvx], [rvy] missile velocity minus the ship's. Writes out[0] its time
 * to contact (-1: not through the gate, the closing / ETA test) and out[1] its score max(0, 5 - eta) x damage when it
 * is imminent (else 0). Considered only within damage of the ship's edge (a waiting DEM's ETA modifier x speed x 1.5
 * nearer; a front shield sees 4x as far, under 2,000) and within the radii + 1,250. A negative ETA modifier makes the
 * ETA (distance - radius) / speed + modifier - 3 and the contact radius (3 - modifier) x speed x 2; a front shield
 * widens the contact radius 10x. Imminent: (ETA < T_look or within contact + 50) and (within contact or ETA < 2).
 */
internal fun missileDirScore(dx: Float, dy: Float, rvx: Float, rvy: Float, shipR: Float, missileR: Float, damage: Float,
                             maxSpeed: Float, etaMod: Float, front: Boolean, tLook: Float, out: FloatArray) {
    out[0] = -1f; out[1] = 0f
    var contact = shipR + missileR
    val maxD = contact + 1250f
    if (abs(dx) > maxD + 1f || abs(dy) > maxD + 1f) return
    val d = kotlin.math.sqrt(dx * dx + dy * dy)
    if (d > maxD) return
    val sp = max(maxSpeed, 50f)
    var edge = d - shipR
    if (etaMod < 0f) edge += etaMod * sp * 1.5f
    if (front && edge < 2000f) edge *= 0.25f
    if (edge > damage) return
    val closing = if (d > 1e-3f) (rvx * dx + rvy * dy) / d else 0f
    val dem = etaMod < 0f
    var eta = if (closing > 0f) max(0f, d - shipR) / closing else Float.MAX_VALUE
    if (dem) { eta = (d - shipR) / sp + etaMod - 3f; contact = (3f - etaMod) * sp * 2f }
    if (front) contact *= 10f
    if (closing < -10f && !dem) return
    val t = if (dem) eta else if (closing > 0f) max(0f, d - contact) / closing else Float.MAX_VALUE
    out[0] = t
    if (!(t < tLook || d < contact + 50f)) return
    if (d < contact || t < 2f) out[1] = max(0f, 5f - t) * damage
}

/** The omni AI's missileDir: a held one is dropped under a threat when the last pass saw no missile (J.java:84-86). */
private fun VanillaSim.omniMissileDir(a: Agent, vs: VsState, time: Float): Float {
    val md = shieldMissileDir(a, time)
    return if (!md.isNaN() && vs.total > 0f && vs.missileScan?.prevAny == false) Float.NaN else md
}

/** [MissileDirScan] for [a] at [time] (cached per step). */
internal fun VanillaSim.shieldMissileDir(a: Agent, time: Float): Float {
    val vs = vsOf(a)
    val scan = vs.missileScan ?: MissileDirScan().also { vs.missileScan = it }
    return scan.scan(this, a, time, (time / DT + 0.5f).toInt())
}

/** REPLAY_SHIPDUMP's tally ([SimDebug.downRaw]): the shield AI's reason the shield is down this step. */
private fun dbgWhy(a: Agent, why: String) { if (SimDebug.downRaw != null) SimDebug.downWhy[a.id] = why }

private fun VanillaSim.shieldOff(a: Agent, vs: VsState, time: Float, why: String = "?") {
    if (a.stepper?.shieldDown == false) DecisionLog.out?.let {
        decisionEvent(a, time, "shoff-" + why + "|tot=" + Math.round(vs.total * 100f) / 100f + "|pa=" + (if (vs.allPassiveA) 1 else 0) +
            "|pb=" + (if (vs.allPassiveB) 1 else 0) + "|dmg=" + Math.round((time - a.lastDamage) * 100f) / 100f + "|eta=" + vs.minEta +
            "|inc=" + (if (vs.hasIncomingShield) 1 else 0) + "|onT=" + vs.onT +
            "|des=" + (if (vs.desired.isNaN()) "nan" else Math.round(shortestRotation(a.body.facing, vs.desired)).toString()) +
            "|rel=" + (if (vs.rel.isNaN()) "nan" else Math.round(vs.rel).toString()) + "|arc=" + Math.round(activeArc(a)) +
            "|pr=" + (if (vs.primary >= 0) agents[vs.primary].id.take(8) else "-"))
    }
    a.stepper?.shieldDown = true
    vs.offAt = time
}

/** Idle: off, and out of its OUT state (the defence's shield tracker, [DefenseResolver.Stepper.shieldIdle]). */
@Suppress("UNUSED_PARAMETER")
private fun idle(a: Agent, vs: VsState, time: Float): Boolean = a.stepper?.shieldIdle ?: (time - vs.offAt >= 0.35f)

/** The shield's active arc now (arc x unfold, [DefenseResolver.Stepper.activeArc]; 0 down). */
private fun activeArc(a: Agent): Float = a.stepper?.activeArc ?: 0f

/**
 * The omni AI's rules (J.java:78-308): DO_NOT_USE_FLUX drops it; a threat signal (an active listed threat, a missile
 * coming, damage in the last 0.5 s, a hit due within the raise time + 1 s) raises it, its absence drops it at once.
 * After ord(size) s above 0.5 flux (counted from its last raise) it drops and stays down above 0.8 flux (0.9 with a
 * missile coming); low hull (< 150 x ord) with a signal keeps it up; a shield more than (arc + 120) / 2 off the aim
 * point drops and comes back snapped to it.
 */
private fun VanillaSim.omniShieldAi(a: Agent, vs: VsState, time: Float, on: Boolean, stepSpan: Int) {
    val st = a.stepper ?: return
    val def = a.def ?: return
    // KEEP_SHIELDS_ON: an up shield stays up through these rules (J.java:73-76, :97, :284)
    val keep = on && time < vs.keepShieldsUntil
    if (doNotUseFlux(a, time, if (a.target >= 0) agents[a.target] else null)) { dbgWhy(a, "dnuf"); if (on && !keep) shieldOff(a, vs, time, "dnuf"); return }
    val md = omniMissileDir(a, vs, time)
    val signal = (vs.total > 0f && !vs.allPassiveA) || !md.isNaN() || time - a.lastDamage <= 0.5f ||
        (vs.hasIncomingShield && vs.minEta < def.unfoldTime + 1f)
    if (!signal) dbgWhy(a, "nosignal")
    if (!signal && on && !keep) { shieldOff(a, vs, time, "Onosig"); vs.fluxHoldT = 0f; return }
    val aim = aimShipOf(a, vs)
    var wantUp = signal && !vs.drop
    var conserve = false
    if (a.flux() > 0.5f) {
        vs.fluxHoldT += DT * stepSpan * a.tm()
        val lim = if (md.isNaN()) 0.2f else 0.1f
        if (aim >= 0 && st.maxFlux - st.flux < st.maxFlux * lim && vs.fluxHoldT > a.ord()) { wantUp = false; conserve = true }
    } else vs.fluxHoldT = 0f
    val lowHull = st.hull < 150f * a.ord()
    if (conserve) dbgWhy(a, "conserve") else if (signal && vs.drop) dbgWhy(a, "drop")
    else if (signal && !on && !idle(a, vs, time)) dbgWhy(a, "out")
    if (on && !(lowHull && signal) && !keep) {
        if (wantUp) { if (omniMisaligned(a, vs, aim)) { dbgWhy(a, "misaligned"); shieldOff(a, vs, time, "Omis") } }
        else if (conserve) shieldOff(a, vs, time, "Ocons")
    } else if (!on && idle(a, vs, time) && (wantUp || (lowHull && signal))) {
        st.shieldDown = false
        vs.fluxHoldT = 0f
    }
}

/** The aim point more than (active arc + 120) / 2 off the shield (vs a phased ship: + 10, a close phaser's arc >= 30). */
private fun VanillaSim.omniMisaligned(a: Agent, vs: VsState, aim: Int): Boolean {
    val def = a.def ?: return false
    if (vs.desired.isNaN() || vs.rel.isNaN()) return false
    var tol = 120f
    var arc = activeArc(a)
    if (aim >= 0 && agents[aim].phased) {
        tol = 10f
        if (closePhaser(a, agents[aim])) arc = max(arc, 30f)
    }
    val facing = normalizeAngle(a.body.facing + vs.rel)
    return abs(shortestRotation(facing, vs.desired)) > (arc + tol) / 2f
}

/** A phased frigate within 700, or destroyer within 400, of the edge (0.75 x radii) (J.java:136-144). */
private fun VanillaSim.closePhaser(a: Agent, e: Agent): Boolean {
    val edge = dist(a, e) - 0.75f * (a.ship.collisionRadius + e.ship.collisionRadius)
    return (e.ship.hullClass == HullClass.FRIGATE && edge < 700f) || (e.ship.hullClass == HullClass.DESTROYER && edge < 400f)
}

/**
 * The ship the omni shield faces (J.java:102-132): the primary threat; when that is out of its reach (+ radii + 100),
 * the heaviest active listed threat within its own reach, if any.
 */
private fun VanillaSim.aimShipOf(a: Agent, vs: VsState): Int {
    val p = vs.primary
    if (p < 0) return -1
    val pe = agents[p]
    if (vs.reach[p] + a.ship.collisionRadius + pe.ship.collisionRadius + 100f >= dist(a, pe)) return p
    var best = -1; var bw = 0f
    for (e in agents) {
        val k = e.index
        if (!vs.listed[k] || vs.passive[k]) continue
        if (vs.reach[k] + a.ship.collisionRadius + e.ship.collisionRadius + 100f < dist(a, e)) continue
        if (vs.w[k] > bw) { bw = vs.w[k]; best = k }
    }
    return if (best >= 0) best else p
}

/**
 * The front AI's rules (Q.java:61-139): DO_NOT_USE_FLUX drops it; up on an active threat, a hit due within the raise
 * time + 1 s, damage in the last 0.5 s or a missile coming (seen from 10 x its radius), down 0.5 s after the last;
 * not raised under 20 % free flux unless the hull is under 50 x ord; above 0.5 flux 3 s with nothing active it drops.
 */
private fun VanillaSim.frontShieldAi(a: Agent, vs: VsState, time: Float, on: Boolean, stepSpan: Int) {
    val st = a.stepper ?: return
    val def = a.def ?: return
    val dt = DT * stepSpan * a.tm()
    if (on && time < vs.keepShieldsUntil) return
    if (on) vs.onT += dt else vs.onT = 0f
    if (doNotUseFlux(a, time, if (a.target >= 0) agents[a.target] else null)) { dbgWhy(a, "dnuf"); if (on) shieldOff(a, vs, time, "dnuf"); return }
    val imminent = (vs.hasIncomingShield && vs.minEta < def.unfoldTime + 1f) || time - a.lastDamage <= 0.5f
    val active = vs.total > 0f && !vs.allPassiveB
    val missile = !shieldMissileDir(a, time).isNaN()
    if (!active && !imminent && !missile) dbgWhy(a, "nosignal")
    if (on && !active && !imminent && !missile && vs.onT > 0.5f) { shieldOff(a, vs, time, "Fnosig"); return }
    if (!on || active || missile || imminent) vs.onT = 0f
    val lowHull = st.hull < 50f * a.ord()
    val free = st.maxFlux - st.flux
    if (!on && (active || imminent || missile)) dbgWhy(a, if (free < 0.2f * st.maxFlux && !lowHull) "flux" else if (!idle(a, vs, time)) "out" else "ai")
    if ((free >= 0.2f * st.maxFlux || lowHull) && !on && idle(a, vs, time)) {
        if (active || imminent || missile) st.shieldDown = false
    } else if (free / max(1f, st.maxFlux) < 0.5f) {
        vs.frontFluxT += dt
        if ((free < 0.2f * st.maxFlux || lowHull) && vs.frontFluxT > 3f && !active && !missile && !imminent && on) {
            shieldOff(a, vs, time, "Fflux"); vs.frontFluxT = 0f
        }
    } else if (on && vs.allPassiveB && !missile && !imminent) shieldOff(a, vs, time, "Fpass")
}

/**
 * The behaviour module's DO_NOT_USE_SHIELDS (N.java:61-163, RC7; held 1 s and renewed), for vanilla ships. Cleared every
 * frame by low hull under any threat, a missile coming, a dangerous volume inbound (the ship's own eval), or hull DPS
 * aimed at it over a sliver of the hull (1-2 %: hp x (0.1 + mean armor x 0.1) x 0.1). Every 0.25-0.75 s: a shielded
 * ship (no phase cloak) backing off (5 s mean of BACKING_OFF > 0.95) or opening the range to its nearest enemy (> 5 per
 * s), with hard flux not falling (or the shield off with flux), and safe (no dangerous missile within the raise time,
 * the 5 s damage taken under the sliver, none of the above) drops its shield to bleed hard flux. A cloaked phase ship
 * with hard flux > 0.3, backing off and not getting out of range before half its hard-flux headroom, vents when the
 * allies around it weigh under half of itself.
 */
internal fun VanillaSim.shieldBleed(a: Agent, time: Float, incoming: PriorityQueue<Hit>?) {
    val st = a.stepper ?: return
    val def = a.def ?: return
    val vs = vsOf(a)
    val sliver = st.hull * (0.1f + avgArmorFraction(a, time) * 0.1f) * 0.1f
    val md = !shieldMissileDir(a, time).isNaN()
    val cleared = (st.hull < 150f * a.ord() && vs.total > 0f) || md || vs.evalBig
    val hullDanger = vs.evalHullDps > sliver
    if (cleared || hullDanger) { a.noShieldUntil = -1f; a.noShieldAtSnapshot = false }
    if (time < a.nextBehave) return
    a.nextBehave = time + 0.25f + 0.5f * roll01(a, time, 11)
    if (cleared) return
    // Ship.isPhaseShip (the hull spec's phase flag, Ship.java:5473, RC7): not the Vanguard's damper slot
    if (specPhase(a.ship.isPhaseShip, a.ship.reallyPhaseShip)) { phaseVent(a, vs, time); return }
    if (def.shield == ShieldKind.NONE) return
    val raise = def.unfoldTime * (if (def.shield == ShieldKind.OMNI) 0.25f else 1f)
    val safe = !hullDanger && a.takenHist.mean(5f) <= sliver && missileThreats(a, raise) <= 0
    val fluxUp = (a.hardHist.slope(5f) > -0.02f && a.hard() > 0.03f) || (!st.shieldUp && a.flux() > 0.01f)
    when (bleedDecision(safe, fluxUp, a.backingHist.mean(5f), a.nearestHist.slope(5f))) {
        // until the 5 s windows hold real samples (the first 5 s: prefilled, damage taken unknown), only renew the
        // flag the real ship had at the snapshot (n65-n67 fix 3: with the prefill alone, ships backing off under fire
        // dropped their shields at the start; vanilla flux abs +4 %)
        1 -> if (time >= BLEED_WARMUP || a.noShieldAtSnapshot) a.noShieldUntil = time + 1f
        -1 -> { a.noShieldUntil = -1f; a.noShieldAtSnapshot = false }
    }
}

/** The phased vent (N.java:117-153). */
private fun VanillaSim.phaseVent(a: Agent, vs: VsState, time: Float) {
    val st = a.stepper ?: return
    if (!a.phased || a.down() || a.hard() <= 0.3f) return
    var outFirst = true
    var toward = a.body.facing
    val p = vs.primary
    if (p >= 0) {
        val e = agents[p]
        val inside = vs.reach[p] - dist(a, e)
        val hs = a.hardHist.slope(5f)
        val full = if (hs > 0f) (1f - a.hard()) / hs else 10000f
        val rs = a.nearestHist.slope(5f)
        outFirst = rs > 0f && inside / rs < full * 0.5f
        toward = angleOf(e.body.x - a.body.x, e.body.y - a.body.y)
    }
    if (a.backingHist.mean(5f) <= 0.95f || outFirst) return
    val arc = 360f - max(0f, a.hard() - 0.25f) * 180f
    val range = a.ship.collisionRadius + 750f
    var allies = 0f
    for (e in agents) {
        if (e === a || e.owner != a.owner || !alive(e) || e.ship.isModule) continue
        if (dist(a, e) > range) continue
        if (arc < 360f && abs(shortestRotation(toward, angleOf(e.body.x - a.body.x, e.body.y - a.body.y))) > arc / 2f) continue
        allies += e.weight()
    }
    if (allies < a.weight() / 2f) { a.phased = false; a.phaseCd = a.info?.phase?.cooldown ?: 0f; st.phased = false; st.vent() }
}

/** The armor grid's mean fraction left (getAverageArmorFraction): its captured cells less the armor lost so far. */
private fun VanillaSim.avgArmorFraction(a: Agent, time: Float): Float {
    val ai = a.def?.armor ?: return 0f
    val st = a.stepper ?: return 0f
    val n = ai.width * ai.height
    if (n <= 0 || ai.rating <= 0f) return 0f
    // the captured cells' total (they are never written: the stepper's grid is a copy), summed once per ship
    if (!a.capturedArmorSet) { var s = 0f; for (c in ai.cells) s += c; a.capturedArmorSum = s; a.capturedArmorSet = true }
    val sum = a.capturedArmorSum
    val i = (time / DT).toInt() - 1
    val lost = if (i >= 0 && i < st.out.armorHpLost.size) st.out.armorHpLost[i] else 0f
    return ((sum - lost) / (n * ai.rating / 15f)).coerceIn(0f, 1f)
}

/** The behaviour module's statistics window (5 s): before it passes, the bleed rule's histories are the prefill. */
private const val BLEED_WARMUP = 5f

/**
 * The behaviour module's set / unset of DO_NOT_USE_SHIELDS (N.java:154-162, RC7): 1 set (backing off or opening the
 * range, hard flux not falling, safe), -1 unset (not safe), 0 leave it. [backing] the 5 s mean of BACKING_OFF,
 * [rangeSlope] the nearest enemy's edge distance's slope per second. (Vanilla's two set branches, backing off with the
 * range opening at most 20 per s or opening over 5 per s, reduce to backing off or opening over 5 per s.)
 */
internal fun bleedDecision(safe: Boolean, fluxUp: Boolean, backing: Float, rangeSlope: Float): Int = when {
    safe && fluxUp && (backing > 0.95f || rangeSlope > 5f) -> 1
    !safe -> -1
    else -> 0
}

/**
 * Vanilla's overload-avoidance drop (C.java:234-390, RC7), every 0.05-0.1 s from 0.2 flux: over the shield's active
 * arc around its facing (down: 20 deg toward a missile coming or the primary threat; the front's facing), a dangerous
 * volume inbound (the strict test: armor damage over half the rating and a quarter of the hull, or over 4 x the
 * rating) keeps it up; else the seconds the shield can still tank ((free + soft x (1 - level)) / incoming shield flux
 * per second, from the hits inbound and the firing weapons pointed at it) against the limit (frigate 1 s, capital 3 s,
 * else 2 s; shortened when the hull would last under 3 s). Kept up when low on hull with the armor gone (or a front
 * shield), or when the armor isn't clearly better than the free flux and the shield lasts over ord(size) s.
 */
internal fun VanillaSim.evalDrop(a: Agent, time: Float, incoming: PriorityQueue<Hit>?): Boolean {
    val vs = vsOf(a)
    if (time < vs.nextDropEval) return vs.drop
    vs.nextDropEval = time + 0.25f + 0.10f * roll01(a, time, 12)
    vs.drop = false
    val st = a.stepper ?: return false
    val def = a.def ?: return false
    if (def.shield == ShieldKind.NONE) return false
    vs.hasIncomingShield = vs.hasIncoming
    val level = st.flux / max(1f, st.maxFlux)
    if (level < 0.2f) return false
    val up = st.shieldUp
    val omni = def.shield == ShieldKind.OMNI
    val facing = when {
        up && omni -> normalizeAngle(a.body.facing + (if (vs.rel.isNaN()) def.shieldOffset else vs.rel))
        up -> normalizeAngle(a.body.facing + def.shieldOffset)
        else -> {
            val md = shieldMissileDir(a, time)
            val p = vs.primary
            if (!md.isNaN()) (if (omni) md else a.body.facing)
            else if (p >= 0) (if (omni) angleOf(agents[p].body.x - a.body.x, agents[p].body.y - a.body.y) else a.body.facing)
            else return false
        }
    }
    val arc = max(20f, activeArc(a))
    val rating = def.armor?.rating ?: 0f
    val armor = armorToward(a, facing, arc)
    vs.clearScan()
    // Exact fast path: ownEval just ran a 360-deg scan at this exact timestamp and found zero incoming ordnance
    val big = if (vs.evalTime == time && !vs.hasIncoming) { vs.scanAny = false; 0f }
        else projScan(a, vs, incoming, time, facing, arc, 1e5f, SCAN_SHIELD)
    vs.hasIncomingShield = vs.scanAny
    if ((big > rating * 0.5f && big > st.hull * 0.25f) || big > rating * 4f) { vs.bigInArc = true; return false }
    vs.bigInArc = false
    vs.minEta = vs.scanEta
    weaponScan(a, vs, time, facing, arc, 2500f, 1f, assumeFiring = false, burst = false, missiles = false)
    vs.drop = dropWanted(a, st, level, shieldFluxDpsOf(a, vs), hullDpsOf(a, vs) - vs.dps[5], armor, rating, vs.oneBurst)
    return vs.drop
}

/** [evalDrop]'s tank test (C.java:322-383). */
private fun dropWanted(a: Agent, st: DefenseResolver.Stepper, level: Float, rate: Float,
                       hullDps0: Float, armor: Float, rating: Float, oneBurst: Float): Boolean {
    val def = a.def ?: return false
    val soft = max(0f, st.flux - st.hardFlux) * min(1f, 1f - level)
    val tank = if (rate > 0f) (st.maxFlux - st.flux + soft) / rate else 10000f
    val armorFrac = if (rating > 0f) max(0f, armor / rating - 0.5f) * 2f else 0f
    val lowHull = st.hull < 150f * a.ord()
    if (lowHull && (armorFrac < 0.2f || def.shield == ShieldKind.FRONT)) return false
    if (armorFrac - 0.2f < 1f - level && tank > a.ord()) return false
    val armorPts = armorFrac * rating
    var hullDps = hullDps0 - armorPts
    hullDps *= hullDps / max(1f, hullDps + armorPts)
    if (hullDps < 0f) hullDps = 0f
    val ttd = st.hull / max(hullDps, 1f)
    var limit = when (a.ship.hullClass) { HullClass.FRIGATE -> 1f; HullClass.CAPITAL -> 3f; else -> 2f }
    // a civilian (isNonCombat(true): timid, or no combat role) halves it (C.java:366-368)
    if (a.info?.nonCombatOrders == true) limit *= 0.5f
    if (ttd < 3f) limit = max(limit * 0.25f, limit - (3f - ttd))
    // a fires_one_burst weapon mid-burst ends sooner: wait for it (C.java:374-376)
    if (oneBurst > 0f && oneBurst < limit) limit = oneBurst + 0.25f
    return tank < limit
}

/**
 * CAT ships' shield (the user, 2026-11-20: "a faithful CAT shield model in the sim"): the frame AI's rule
 * (FrameAI.shields, [CatShield]) on this sim's state at [time]. Left alone while overloaded or venting (the frame AI
 * returns there too) or while a burning burn drive holds it down. A bleed branch ([bleed] s from t = 0,
 * [CatShield.bleeding]) holds it down; otherwise up when [catThreat] sees fire reaching it within the shield's raise
 * time + [Tuning.shieldMargin], or when raised less than [Tuning.minShieldUp] ago; else down, so hard flux drains.
 * Before 2026-11-20 CAT ships here kept the shield up whenever they could (n60: up 87 % of the time in the sim, 45 %
 * really). Per step, no allocation.
 */
internal fun VanillaSim.catShield(a: Agent, time: Float, incoming: PriorityQueue<Hit>?, bleed: Float,
                                  shots: List<FloatArray>, shotInfo: List<InFlightShot>) {
    val st = a.stepper ?: return
    val def = a.def ?: return
    if (def.shield == ShieldKind.NONE) return
    org.starficz.combataitweaks.sim.SimDebug.realVents?.get(a.id)?.let { v ->
        val k = (time / DT).toInt()
        if (k in v.indices && v[k]) st.vent()
    }
    if (a.down() || a.mobShieldHeld) return
    org.starficz.combataitweaks.sim.SimDebug.realShield?.get(a.id)?.let { real ->
        val k = (time / DT).toInt()
        if (k in real.indices) { st.shieldDown = !real[k]; return }
    }
    val on = !st.shieldDown
    // the goal's shield posture (the goal controller, docs/oracle-design.md §4.4): CAT's rule without a goal
    val posture = steering?.shieldPosture(a) ?: org.starficz.combataitweaks.plan.TacticalGoal.SHIELD_DEFAULT
    val up = !CatShield.bleeding(time, bleed) && (CatShield.held(on, time - a.catRaisedAt, posture) ||
        catThreat(a, time, CatShield.window(def.unfoldTime, posture), incoming, shots, shotInfo, CatShield.pad(posture)))
    if (up && !on) a.catRaisedAt = time
    st.shieldDown = !up
    if (org.starficz.combataitweaks.sim.SimDebug.shieldWhy) catWhy(a, time, bleed, on, incoming, shots, shotInfo)
}

/** The diagnostic tally of [catShield]'s reason this step ([DefenseOutcome.upWhy]; SimDebug.shieldWhy runs only). */
private fun VanillaSim.catWhy(a: Agent, time: Float, bleed: Float, on: Boolean, incoming: PriorityQueue<Hit>?,
                              shots: List<FloatArray>, shotInfo: List<InFlightShot>) {
    val st = a.stepper ?: return
    val window = CatShield.window(a.def!!.unfoldTime)
    val b = a.body
    val r = a.ship.collisionRadius + Tuning.threatPad
    val head = incoming?.peek()
    val why = when {
        CatShield.bleeding(time, bleed) -> 0
        CatShield.held(on, time - a.catRaisedAt) -> 1
        catPolicy.incoming(a.id)?.fireIn(time, window) == true -> 2
        time - a.beamAt <= org.starficz.combataitweaks.sim.weapons.FireControl.BEAM_TICK + DT -> 3
        head != null && head.time < time + window -> 4
        catMissileSims.indices.any { k -> catMissileOwner[k] == a.owner && catMissileSims[k].anyNear(b.x, b.y, window, r) } -> 5
        shots.indices.any { k -> val info = shotInfo[k]; val sh = shots[k]
            info.owner != a.owner && info.owner in 0..1 && time + DT > info.delay &&
                CatShield.shotPasses(sh[0] - b.x, sh[1] - b.y, info.vx - b.vx, info.vy - b.vy, window, r) } -> 6
        else -> 7
    }
    st.out.upWhy[why]++
}

/**
 * A later plan's drops for CAT ship [a] at a re-plan point [time] ([ReplanDrops], [Tuning.replanDrops]): a vent when
 * its vent test passes on its hold forecast ([CatPolicy.holdForecast][org.starficz.combataitweaks.plan.CatPolicy.holdForecast]),
 * unless (with [Tuning.ventVetoes] on) fire it can see now reaches it during the vent + the raise + [Tuning.vetoMargin]
 * (the frame AI's veto, FrameAI.threatened); otherwise, on a bleed branch, the drop renewed for the branch's seconds
 * from now ([bleedUntil], by agent index) when the flown branch's forecast is no busier over it than over the
 * branch's own drop ([ReplanDrops.bleed]).
 */
internal fun VanillaSim.catReplan(a: Agent, time: Float, bleedUntil: FloatArray, incoming: PriorityQueue<Hit>?,
                                  shots: List<FloatArray>, shotInfo: List<InFlightShot>) {
    val st = a.stepper ?: return
    val def = a.def ?: return
    if (!alive(a)) return
    val free = !a.down()
    val length = st.flux / max(1f, def.ventRate)
    val window = length + def.unfoldTime
    if (ReplanDrops.vent(st.flux, st.maxFlux, free, def.canVent, length,
            catPolicy.holdForecast(a.id)?.rawIn(time, window)) { catInRange(a) } &&
        !(Tuning.ventVetoes != 0f && catSeenFire(a, time, window + Tuning.vetoMargin, incoming, shots, shotInfo))) {
        st.vent()
        return
    }
    val bleed = catPolicy.bleed(a.id)
    if (bleed <= 0f) return
    val fc = catPolicy.incoming(a.id) ?: return
    val w = bleed + def.unfoldTime
    if (ReplanDrops.bleed(bleed, st.hardFlux, st.maxFlux, free && !a.mobShieldHeld, def.shield != ShieldKind.NONE,
            fc.rawIn(time, w), fc.rawFromStart(w))) bleedUntil[a.index] = time + bleed
}

/** Whether any weapon of CAT ship [a] reaches a live enemy ship now (its weapon reach + their radius; [Judge.ventGap]'s test). */
private fun VanillaSim.catInRange(a: Agent): Boolean {
    val b = a.body
    for (e in agents) {
        if (e.owner == a.owner || e.owner !in 0..1 || e.ship.isFighter || e.ship.isModule || !alive(e)) continue
        val reach = a.ship.weaponReach + e.ship.collisionRadius
        val dx = e.body.x - b.x; val dy = e.body.y - b.y
        if (dx * dx + dy * dy <= reach * reach) return true
    }
    return false
}

/**
 * Simulates further safe vents for a CAT ship [a] that already vented once (or was venting at t = 0) when flux builds
 * back to [Tuning.noFlux] and no seen fire or closing enemy can hit it over [window].
 */
internal fun VanillaSim.catFurtherVent(a: Agent, time: Float, retreating: Boolean,
                                       incoming: PriorityQueue<Hit>?, shots: List<FloatArray>,
                                       shotInfo: List<InFlightShot>) {
    val st = a.stepper ?: return
    val def = a.def ?: return
    if (!alive(a) || a.down() || !def.canVent) return
    if (a.vents.isEmpty() && !def.isVenting) return
    if (st.flux < Tuning.noFlux * st.maxFlux) return
    val length = st.flux / max(1f, def.ventRate)
    val window = length + def.unfoldTime
    if (Judge.tooShort(length) && catInRange(a)) return
    if (catSeenFire(a, time, window + Tuning.vetoMargin, incoming, shots, shotInfo)) return
    if (catInEnemyReach(a, window)) return
    st.vent(record = retreating)
}

/** Whether any live hostile ship or active fighter can close to gun reach of [a] before [window] s elapses. */
private fun VanillaSim.catInEnemyReach(a: Agent, window: Float): Boolean {
    val b = a.body
    for (e in agents) {
        if (e.owner == a.owner || e.owner !in 0..1 || e.ship.isModule || !alive(e)) continue
        val downLeft = max(e.overloadLeft(), e.stepper?.ventLeft ?: 0f)
        if (downLeft >= window) continue
        val reach = e.ship.gunReach + a.ship.collisionRadius + e.lim.maxSpeed * window
        val dx = e.body.x - b.x; val dy = e.body.y - b.y
        if (dx * dx + dy * dy <= reach * reach) return true
    }
    for (f in fighterList) {
        if (f.dead || f.ship.owner == a.owner || f.ship.owner !in 0..1 || f.returning || f.docked || f.landAt >= 0f ||
            f.gun == null) continue
        val reach = f.optRange + a.ship.collisionRadius + f.ship.maxSpeed * window
        val dx = f.body.x - b.x; val dy = f.body.y - b.y
        if (dx * dx + dy * dy <= reach * reach) return true
    }
    return false
}

/**
 * Fire reaching CAT ship [a] within [window] s of [time], as the frame AI's shield rule sees it (FrameAI.shields):
 * - predicted fire (FrameAI.predictedFire, the published orders' forecast): the planner's forecast for this sim
 *   ([CatPolicy.incoming][org.starficz.combataitweaks.plan.CatPolicy.incoming], an earlier sim's raw on it binned as
 *   the orders bin it, [CatShield.Forecast.fireIn]);
 * - seen fire (FrameAI.threatened): a beam on it (a beam hit within the last tick), a hit queued to land within the
 *   window (shots fired: in flight or about to land), a hostile missile that could reach it at its top speed
 *   ([CatShield.missileNear]), a snapshot shot still in flight whose straight path passes within its radius +
 *   [Tuning.threatPad] ([CatShield.shotPasses]).
 */
private fun VanillaSim.catThreat(a: Agent, time: Float, window: Float, incoming: PriorityQueue<Hit>?,
                                 shots: List<FloatArray>, shotInfo: List<InFlightShot>, pad: Float = Tuning.threatPad): Boolean {
    val sq = org.starficz.combataitweaks.sim.SimDebug.seqForecast?.invoke(a.id, time, window)
    val rf = org.starficz.combataitweaks.sim.SimDebug.realForecast?.get(a.id)
    if (sq != null) { if (sq) return true }
    else if (rf != null) { if (CatShield.Forecast(rf, 0f).fireIn(time, window) == true) return true }
    else if (!org.starficz.combataitweaks.sim.SimDebug.noForecast && catPolicy.incoming(a.id)?.fireIn(time,
            org.starficz.combataitweaks.sim.SimDebug.forecastCap.let { c -> if (c > 0f) min(window, c) else window }) == true) return true
    return catSeenFire(a, time, window, incoming, shots, shotInfo, pad)
}

/**
 * Fire CAT ship [a] can see reaching it within [window] s of [time] ([catThreat] without the forecast; the frame AI's
 * FrameAI.threatened, its vent veto too).
 */
private fun VanillaSim.catSeenFire(a: Agent, time: Float, window: Float, incoming: PriorityQueue<Hit>?,
                                   shots: List<FloatArray>, shotInfo: List<InFlightShot>, pad: Float = Tuning.threatPad): Boolean {
    if (time - a.beamAt <= org.starficz.combataitweaks.sim.weapons.FireControl.BEAM_TICK + DT) return true
    val head = incoming?.peek()
    if (head != null && head.time < time + window) return true
    val r = a.ship.collisionRadius + pad
    if (org.starficz.combataitweaks.sim.SimDebug.strayShots && strayShot(a, time, window, r)) return true
    val ams = activeMissiles
    if (ams != null && a.owner in 0..1) {
        val list = ams.bySide[a.owner]; val n = ams.bySideN[a.owner]
        for (k in 0 until n) if (list[k]!!.anyNear(a.body.x, a.body.y, window, r)) return true
    } else {
        val ms = catMissileSims
        val mo = catMissileOwner
        for (k in ms.indices) if (mo[k] == a.owner && ms[k].anyNear(a.body.x, a.body.y, window, r)) return true
    }
    val b = a.body
    for (k in shots.indices) {
        val info = shotInfo[k]
        if (info.owner == a.owner || info.owner !in 0..1 || time + DT <= info.delay) continue
        val sh = shots[k]
        if (CatShield.shotPasses(sh[0] - b.x, sh[1] - b.y, info.vx - b.vx, info.vy - b.vy, window, r)) return true
    }
    return false
}

/** [org.starficz.combataitweaks.sim.SimDebug.strayShots]: a projectile queued for an ally passing within [r] of [a]. */
private fun VanillaSim.strayShot(a: Agent, time: Float, window: Float, r: Float): Boolean {
    val ax = a.body.x; val ay = a.body.y
    for (e in agents) {
        if (e === a || e.owner != a.owner || e.ship.isFighter || !alive(e)) continue
        val q = incomingOf(e) ?: continue
        for (h in q) {
            if (h.delivery != Delivery.PROJECTILE || h.time <= time || h.time > time + window) continue
            val dx = e.body.x - h.fromX; val dy = e.body.y - h.fromY
            val l2 = dx * dx + dy * dy
            if (l2 < 1f) continue
            val t = (((ax - h.fromX) * dx + (ay - h.fromY) * dy) / l2).coerceIn(0f, 1f)
            val qx = h.fromX + dx * t - ax; val qy = h.fromY + dy * t - ay
            if (qx * qx + qy * qy <= r * r) return true
        }
    }
    return false
}

// ------------------------------------------------------------------------------------------------ omni aim

/**
 * Vanilla's omni shield facing (J.java:199-259 for the aim point, the facing tracker _c78.java for the turn), both
 * sides: the aim is the ship it faces ([aimShipOf]), leaned toward the heaviest other listed threat by
 * min((active arc - 10) x 0.6, the angle between) / 2; a missile coming instead, unless the threat is high and no
 * dangerous volume is in the arc; with no ship, the missile, else (up) the nearest enemy within 1,000 or ahead. The
 * facing is held relative to the hull and turns at 100 / radius rad/s (or the hull's counter-rotation - 5 deg/s); a
 * shield that is down snaps to the aim when raised (forceFacing), so here it follows the aim while down.
 */
internal fun VanillaSim.omniAim(a: Agent, time: Float, step: Int): Float {
    val def = a.def!!
    val st = a.stepper
    val vs = vsOf(a)
    if (vs.rel.isNaN()) vs.rel = if (a.omniNow.isNaN()) def.shieldOffset else shortestRotation(a.body.facing, a.omniNow)
    val on = st?.shieldUp == true
    val desired: Float
    if (step > 0 && vs.omniAimed && ((step + a.index) and 1) != 0) {
        desired = vs.desired
    } else {
        threatEval(a, time)
        val md = omniMissileDir(a, vs, time)
        val aim = aimShipOf(a, vs)
        var d = Float.NaN
        if (md.isNaN() || (!vs.bigInArc && vs.underThreat())) {
            if (aim >= 0) d = leanedAim(a, vs, aim, activeArc(a))
            else if (!md.isNaN()) d = md
            else if (on) d = nearestWithin(a, 1000f)
        } else d = md
        vs.desired = d
        vs.omniAimed = true
        desired = d
    }
    val facing = a.body.facing
    if (desired.isNaN()) {
        vs.noAimFor += DT * a.tm()
        if (vs.noAimFor > 15f) vs.rel = def.shieldOffset
    } else {
        vs.noAimFor = 0f
        if (!on) vs.rel = shortestRotation(facing, desired)
        else {
            val world = normalizeAngle(facing + vs.rel)
            val need = shortestRotation(world, desired)
            val av = a.body.angularVelocity
            var rate = Math.toDegrees(100.0 * def.shieldTurnRateMult / max(1f, def.hitRadius)).toFloat()
            if (av != 0f && need != 0f && (av > 0f) != (need > 0f)) rate = max(rate, abs(av) - 5f)
            val stepA = rate * DT * a.tm()
            vs.rel = shortestRotation(facing, normalizeAngle(world + need.coerceIn(-stepA, stepA)))
        }
    }
    a.omniNow = normalizeAngle(facing + vs.rel)
    return a.omniNow
}

/** The aim at [aim] leaned toward the heaviest other listed threat (J.java:203-225). */
private fun VanillaSim.leanedAim(a: Agent, vs: VsState, aim: Int, activeArc: Float): Float {
    val p = agents[aim]
    var ang = angleOf(p.body.x - a.body.x, p.body.y - a.body.y)
    var second = -1; var sw = 0f
    for (e in agents) {
        val k = e.index
        if (k == aim || !vs.listed[k]) continue
        if (vs.w[k] > sw) { sw = vs.w[k]; second = k }
    }
    if (second >= 0) {
        val s = agents[second]
        val b = angleOf(s.body.x - a.body.x, s.body.y - a.body.y)
        val diff = shortestRotation(ang, b)
        ang += min((activeArc - 10f) * 0.6f, abs(diff)) * 0.5f * (if (diff >= 0f) 1f else -1f)
    }
    return normalizeAngle(ang)
}

/** Toward the nearest enemy ship within [r] (OO0O.Ö00000(ship, r)), else straight ahead. */
private fun VanillaSim.nearestWithin(a: Agent, r: Float): Float {
    var best: Agent? = null; var bd = r
    for (e in agents) {
        if (e.owner == a.owner || e.owner !in 0..1 || !alive(e)) continue
        val d = dist(a, e)
        if (d < bd) { bd = d; best = e }
    }
    return best?.let { angleOf(it.body.x - a.body.x, it.body.y - a.body.y) } ?: a.body.facing
}

/**
 * Vanilla's DO_NOT_USE_FLUX (shields.md §5.1): in RC7 only the threat-flee maneuver sets it, every frame it runs while
 * the ship doesn't face within 15 deg of the threat (maneuvers/G.java:75-81: a 30-deg arc); the back-off maneuver's set
 * is dead code (O0oO.java:29-31: its flag is never true). A vanilla ship: while its flee runs ([fleeing]). CAT ships:
 * retreating and facing more than 30 deg away from [t]. It stops manual fire and drops a shield.
 */
internal fun VanillaSim.doNotUseFlux(a: Agent, time: Float, t: Agent?): Boolean {
    if (!a.cat) {
        val from = fleeing(a, time)
        if (from < 0) return false
        val e = agents[from]
        return abs(shortestRotation(a.body.facing, angleOf(e.body.x - a.body.x, e.body.y - a.body.y))) > 15f
    }
    if (steering?.mode(a, time) != SteerMode.RETREAT) return false
    if (t == null) return true
    return abs(shortestRotation(a.body.facing, angleOf(t.body.x - a.body.x, t.body.y - a.body.y))) > 30f
}

/**
 * The threat evaluator's flee (_c57.java:93-224, RC7), checked on its 0.25-0.5 s interval: the index of the threat a
 * vanilla ship flees from, or -1. It starts when the ship has a threat (total > 0), its primary threat is its ship
 * target and passes [fleeEligible] (no frigate threat among several), the ship faces within 30 deg of the middle of
 * the widest gap between its listed threats' bearings (away from them: Utils.o00000(List)), a raised front shield
 * doesn't cover the threat, and 22 s have passed on the evaluator's clock (since the AI started: ready at the
 * capture; after a flee, re-rolled to 0-10 s). It runs 7 s + the time to vent (the maneuver's length, :224). The sim
 * took any backing-off slow ship facing away from its target for a flee: a Pegasus dropped its shield for 30 % of the
 * raw past it (capture9), while no slow ship ever held DO_NOT_USE_FLUX in reality.
 */
internal fun VanillaSim.fleeing(a: Agent, time: Float): Int {
    if (time < a.fleeUntil) return a.fleeFrom
    if (time < a.fleeNext) return -1
    a.fleeNext = time + 0.25f + 0.25f * roll01(a, time, 21)
    if (time < a.fleeReadyAt) return -1
    val vs = vsOf(a)
    val p = vs.primary
    if (vs.total <= 0f || p < 0 || a.target != p) return -1
    val e = agents[p]
    if (!alive(e) || !fleeEligible(a.ship.cruiseSpeed, a.ship.maxTurnRate, a.def?.shield, a.ship.hullClass, e.ship.hullClass,
            (a.stepper?.engineMult ?: 1f) <= 0f)) return -1
    var n = 0
    val bearings = FloatArray(agents.size)
    for (o in agents) if (vs.listed[o.index]) bearings[n++] = normalizeAngle(angleOf(o.body.x - a.body.x, o.body.y - a.body.y))
    if (e.ship.hullClass == HullClass.FRIGATE && n > 1) return -1
    val away = widestGapMiddle(bearings, n)
    if (abs(shortestRotation(a.body.facing, away)) >= 30f) return -1
    val st = a.stepper
    if (st != null && st.shieldUp && a.def?.shield == ShieldKind.FRONT &&
        abs(shortestRotation(a.body.facing, angleOf(e.body.x - a.body.x, e.body.y - a.body.y))) <= st.activeArc / 2f) return -1
    val def = a.def
    val ventT = if (st == null || def == null) 0f else min(st.flux / max(1f, def.ventRate), st.flux / max(1f, def.dissipation))
    a.fleeUntil = time + 7f + ventT; a.fleeFrom = p
    a.fleeReadyAt = time + 22f - 10f * roll01(a, time, 22)
    return p
}

/**
 * Utils.o00000(List) (RC7): the middle of the widest gap between the sorted bearings [b] (first [n], 0..360), the last
 * gap wrapping round; one bearing: its opposite. 0 for none.
 */
internal fun widestGapMiddle(b: FloatArray, n: Int): Float {
    if (n == 0) return 0f
    java.util.Arrays.sort(b, 0, n)
    var best = 0f; var mid = -1f
    for (i in 1..n) {
        val prev = b[i - 1]
        val gap = if (i == n) b[0] + 360f - prev else b[i] - prev
        if (gap > best) { best = gap; mid = prev + gap / 2f }
    }
    return normalizeAngle(mid)
}

/**
 * The threat evaluator's static gates on the flee maneuver (_c57.java:140-178, RC7; 2026-11-23, vv-damage): only a
 * slow ship (top speed <= 40 or turn rate <= 20), not an omni shield, engines working, its threat not a capital or a
 * fighter, and not a capital fleeing a frigate. (The rest, a threat within 30 deg of its facing, the threat its
 * target, its 12-22 s timer, aren't modelled.) The strafe's back-off alone never sets DO_NOT_USE_FLUX: the sim used to
 * drop every backing-off ship's shield facing away (vv-capture3: 10 % of the raw past the shields at matched raw,
 * a Monitor's whole loss).
 */
internal fun fleeEligible(topSpeed: Float, turnRate: Float, shield: ShieldKind?, own: HullClass, threat: HullClass,
                          enginesOut: Boolean): Boolean {
    if (topSpeed > FLEE_MAX_SPEED && turnRate > FLEE_MAX_TURN) return false
    if (shield == ShieldKind.OMNI || enginesOut) return false
    if (threat == HullClass.CAPITAL || threat == HullClass.FIGHTER) return false
    return !(own == HullClass.CAPITAL && threat == HullClass.FRIGATE)
}

/** _c57.java:141: getMaxSpeed() > 40 and getMaxTurnRate() > 20 rule the flee out. */
private const val FLEE_MAX_SPEED = 40f
private const val FLEE_MAX_TURN = 20f

/**
 * PhaseCloakStats.getSpeedMult at full effect: hard flux at the ship's floor level ([PhaseInfo.minSpeedFlux], 0.5 base)
 * cuts a phased ship's top speed to MIN_SPEED_MULT ([PhaseInfo.minSpeedMult], 0.33). The phase AI reads the same
 * statics (null.java:372-412, RC7). Older snapshots without them: 0.33 at 0.5.
 */
internal fun phaseSpeedMult(ph: PhaseInfo?, hard: Float): Float {
    val at = phaseFloorFlux(ph)
    if (at <= 0f) return phaseFloor(ph)
    return phaseFloor(ph) + phaseSpan(ph) * (1f - min(1f, hard / at))
}

/** The phased top speed's floor (MIN_SPEED_MULT), its span to 1, and the hard flux level it is reached at. */
internal fun phaseFloor(ph: PhaseInfo?) = if (ph != null && ph.minSpeedMult >= 0f) ph.minSpeedMult else 0.33f
internal fun phaseSpan(ph: PhaseInfo?) = if (ph != null && ph.minSpeedMult >= 0f) 1f - ph.minSpeedMult else 0.67f
internal fun phaseFloorFlux(ph: PhaseInfo?) = if (ph != null && ph.minSpeedFlux >= 0f) ph.minSpeedFlux else 0.5f
