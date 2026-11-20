package org.starficz.combataitweaks.sim.vanilla

import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import org.starficz.combataitweaks.config.*
import org.starficz.combataitweaks.plan.CatPolicy
import org.starficz.combataitweaks.plan.DropRule
import org.starficz.combataitweaks.plan.Judge
import org.starficz.combataitweaks.plan.RETARGET_STEPS
import org.starficz.combataitweaks.plan.STEER_STEPS
import org.starficz.combataitweaks.plan.Steer
import org.starficz.combataitweaks.plan.SteerMode
import org.starficz.combataitweaks.plan.SteerView
import org.starficz.combataitweaks.plan.TargetRule
import org.starficz.combataitweaks.plan.TargetScene
import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.VanillaSim.Agent
import org.starficz.combataitweaks.sim.damage.*
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.motion.*
import org.starficz.combataitweaks.sim.systems.*
import org.starficz.combataitweaks.sim.weapons.*

// The vent module, the shield AI and its drops, omni aim, the phase cloak AI; CAT drop-branch ships' drop rule (docs/vanilla-ai/decisions.md §5, shields.md).
// Part of the vanilla-mimic sim ([VanillaSim]): extension functions on it, moved out of VanillaSim.kt in v3.5
// (pure code motion; the per-ship state is [VanillaSim.Agent]). Translation of obfuscated code: see the specs.

/** decisions.md §5.1, simplified: vents when nothing dangerous can reach it within the vent time. */
internal fun VanillaSim.ventModule(a: Agent, time: Float) {
    val st = a.stepper ?: return
    if (a.down() || time < a.doNotVentUntil) return
    // the captured DO_NOT_VENT: the whole horizon
    if (a.info?.flags?.contains("DO_NOT_VENT") == true) return
    val def = a.def!!
    val flux = a.flux()
    if (flux <= 0.1f) return
    val ventT = st.flux / max(1f, def.ventRate)
    val lowHull = st.hull < 150f * a.ord()
    // time until each dangerous enemy can hit it: inside its threat range + radii now is 0
    var safe = Float.MAX_VALUE
    var close = false
    var anyDanger = false
    for (e in agents) {
        if (e.owner == a.owner || e.owner !in 0..1 || !alive(e)) continue
        val d = dist(a, e)
        val reach = e.threatRange() + a.ship.collisionRadius + e.ship.collisionRadius - 75f
        val rr = 1200f + 200f * (e.ord() - 1)
        val ring = 0.67f * rr
        if (d < ring && d > reach) close = true
        val gap = d - reach
        val v = max(e.ship.cruiseSpeed - a.ship.cruiseSpeed, closing(e, a))
        // vanilla's danger scan (decisions.md §5.1, A.java:166-230): also close when inside Rr it reaches the inner
        // ring before the vent ends (n50 seed 4: an Atlas vented with CAT ships closing at 1,250-1,520)
        if (d > reach && d <= rr && v > 0f && (d - ring) / v + max(e.overloadLeft(), e.ventLeft()) < ventT) close = true
        if (!ventDanger(a, e, d, ventT)) continue
        anyDanger = true
        val tReach = if (gap <= 0f) 0f else if (v > 0f) gap / v else 900f
        val eDown = max(e.overloadLeft(), e.ventLeft())
        // as the decompile reads (new.java:318-326, RC7): a dangerous threat that isn't a new minimum, or is already
        // in reach, zeroes it for good (so two dangerous threats in arrival order block the vent)
        safe = if (tReach + eDown < safe && gap > 0f) tReach + eDown else 0f
    }
    // no dangerous enemy: safe for the vent and a second (new.java:331-334)
    if (!anyDanger) safe = ventT + 1f
    // vanilla (A.java:100-109, N.java:2761-2808): no vent while a dangerous hostile missile arrives within the vent
    // + 2 s + the shield's unfold (x0.5 omni); the sim's vent only looked at ships (n49 seed 2: ships vented into
    // DEM payloads the real ones took on their shields)
    val unfold = def.unfoldTime * (if (def.shield == ShieldKind.OMNI) 0.5f else 1f)
    if (missileThreats(a, ventT + 2f + unfold) > 0) return
    val firing = a.target >= 0 && dist(a, agents[a.target]) < (a.ranges?.maxGun ?: 0f) + radii(a, agents[a.target])
    val frigate = a.ship.hullClass == HullClass.FRIGATE
    if (safe > ventT && !lowHull && !close) a.safeVentUntil = time + 0.75f
    val vent = when {
        // V1, the main vent
        safe > ventT && !lowHull && (!frigate || safe > 5f) && !close && (!firing || a.highT > 7f) -> true
        // V2, the quick vent (short vents, nothing in reach, no flux lead over its target)
        ventT < 3f && safe > ventT && flux > 0.2f && time - a.lastDamage > 0.5f && a.target >= 0 &&
            a.fluxAvailable() <= agents[a.target].fluxAvailable() && agents[a.target].flux() <= 0.8f -> true
        else -> false
    }
    if (vent) { st.vent(); return }
    // B: sat above 0.7 flux too long with hard flux over 0.5 -> BACK_OFF
    if (a.highT > 7f && !lowHull && a.hard() > 0.5f) a.backOffFlagUntil = time + 0.75f
}

/**
 * Vanilla's vent danger filter (new.java:240-290, RC7): enemy [e] at [d] counts for the vent only when its biggest
 * per-shot hit on [a] ([maxShotOn]), after [a]'s armor (damage x (1 - min(armor / (armor + hit), 0.85))), is at least
 * 5 % of that armor (10 % for cruisers and capitals), and it is as big as [a], or hits for 20 % of the armor, or the
 * damage [a] takes per second (the 5 s mean, a proxy for the ordnance assessor's inbound hull damage) could take its
 * hull within 10 x the vent time (at least 3 s). Armor: the rating less the worst cell's loss (vanilla: the sector's
 * mean, so this is pessimistic).
 */
internal fun VanillaSim.ventDanger(a: Agent, e: Agent, d: Float, ventT: Float): Boolean {
    val st = a.stepper ?: return true
    val def = a.def ?: return true
    val armor = max(0f, (def.armor?.rating ?: 0f) - st.armorLostMax)
    return ventDangerous(maxShotOn(e, a, d), armor, a.ord(), e.ord(), a.takenHist.mean(5f), ventT, st.hull)
}

/** [ventDanger]'s test on the numbers: [shot] the enemy's biggest hit, [taken] the damage taken per second. */
internal fun ventDangerous(shot: Float, armor: Float, ownOrd: Int, enemyOrd: Int, taken: Float, ventT: Float, hull: Float): Boolean {
    val mult = 1f - min(armor / max(1e-3f, armor + shot), 0.85f)
    val dmg = shot * mult
    val frac = if (ownOrd <= 3) 0.05f else 0.1f
    if (dmg < armor * frac) return false
    return enemyOrd >= ownOrd || taken * mult * max(ventT * 10f, 3f) >= hull || dmg >= 0.2f * armor
}

/**
 * Vanilla's threat hit strength (_c57.java:610-732, RC7): the largest per-shot hit of [e]'s weapons that reach [a] at
 * [d] (range x 1.05 + both radii; with ammo or regenerating it): damage x the type's armor mult (a beam: its DPS, no
 * mult), + a quarter of its EMP.
 */
internal fun VanillaSim.maxShotOn(e: Agent, a: Agent, d: Float): Float {
    val ws = gunOf[e.id]?.shooter?.weapons ?: return 0f
    val radii = a.ship.collisionRadius + e.ship.collisionRadius
    var best = 0f
    for (w in ws) {
        if (d > w.range * 1.05f + radii) continue
        if (w.ammo == 0 && w.ammoPerSecond <= 0f) continue
        val hit = if (w.mode == FireMode.BEAM || w.mode == FireMode.BURST_BEAM) w.sustainedDps
            else w.damage * inputs.rules.armorMult[w.kind.ordinal]
        best = max(best, hit + 0.25f * w.emp)
    }
    return best
}

/**
 * Vanilla's phase AI (shields.md §4, simplified), every 0.15 s, at most one toggle per 0.5 s:
 * - cloaks to travel (nothing to fight within 3000 and no hard flux), when in danger (hit in the last 0.5 s, a
 *   hit landing within 1 s, or an enemy targeting it with it in reach), to close on a far target, or to dump soft
 *   flux (flux >= 0.85 with > 0.1 soft);
 * - uncloaks to attack (no danger, target within reach and not far, 2 s since its last attack uncloak), on a
 *   helpless target, or when it can't afford the cloak (vanilla's latch: free flux < use + half a second's
 *   upkeep, until free flux >= 2 x (use + upkeep)).
 * Phased: hits pass through, no fire or shield, upkeep per second; speed doubled (vanilla's own approximation).
 */
internal fun VanillaSim.phaseAi(a: Agent, time: Float, incoming: PriorityQueue<Hit>?) {
    val ph = a.info!!.phase!!
    val st = a.stepper!!
    a.phaseCd = max(0f, a.phaseCd - DT * a.tm())
    if (time >= a.nextPhaseCheck && time - a.phaseToggleAt >= 0.5f) {
        a.nextPhaseCheck = time + 0.15f
        val free = st.maxFlux - st.flux
        val cantAfford = if (a.phased) free < 0.5f * ph.fluxPerSecond else free < ph.fluxPerUse + 0.5f * ph.fluxPerSecond
        if (cantAfford) a.phaseLatch = true
        else if (a.phaseLatch && free >= 2f * (ph.fluxPerUse + ph.fluxPerSecond)) a.phaseLatch = false
        val t = a.target.takeIf { it >= 0 }?.let { agents[it] }
        var anyNear = false
        var danger = time - a.lastDamage < 0.5f ||
            (incoming != null && incoming.isNotEmpty() && incoming.peek().time < time + 1f)
        for (e in agents) {
            if (e.owner == a.owner || e.owner !in 0..1 || !alive(e)) continue
            val d = dist(a, e)
            if (d < 3000f) anyNear = true
            if (!e.down() && e.target == a.index && d < e.threatRange() + e.ship.collisionRadius + a.ship.collisionRadius) danger = true
        }
        val far = t != null && dist(a, t) - (a.ship.collisionRadius + 0.75f * t.ship.collisionRadius) >
            1.2f * (a.ranges?.base ?: a.ship.weaponReach)
        val inReach = t != null && dist(a, t) < (a.ranges?.maxGun ?: a.ship.weaponReach) + radii(a, t)
        val soft = (st.flux - st.hardFlux) / max(1f, st.maxFlux)
        var toggle = false
        if (!a.phased) {
            if (a.phaseCd <= 0f && !a.phaseLatch && !cantAfford) {
                toggle = (!anyNear && st.hardFlux <= 0f) || danger || far || (a.flux() >= 0.85f && soft > 0.1f)
            }
        } else {
            // vanilla (shields.md §4): an attack uncloak needs rand(2-8) s since the last one and the target within
            // 30 deg of the aim; a helpless target too needs it within +-30 deg
            val aimed = t != null && abs(shortestRotation(a.body.facing, angleOf(t.body.x - a.body.x, t.body.y - a.body.y))) <= 30f
            val attack = !danger && !far && inReach && aimed && time - a.attackUncloakRef >= a.attackUncloakGap
            toggle = cantAfford || (anyNear && (attack || (t != null && t.disabled(3f, 4f) && !far && !danger && aimed)))
            if (toggle && attack) {
                a.attackUncloakRef = time
                a.attackUncloakGap = 2f + 6f * ((hash(a.id + time.toInt()) % 1000) / 1000f)
            }
        }
        if (toggle) {
            a.phaseToggleAt = time
            if (!a.phased) { a.phased = true; st.addFlux(ph.fluxPerUse) }
            else { a.phased = false; a.phaseCd = ph.cooldown; a.uncloakedAt = time }
        }
    }
    st.phased = a.phased
    st.phaseUpkeep = if (a.phased) ph.fluxPerSecond else 0f
}

/**
 * Vanilla's shield AI (shields.md, simplified): up on a threat signal (an enemy ship whose reach covers it, a
 * missile or a hit inbound, damage in the last 0.5 s); an omni shield drops the moment the signal goes, a front
 * shield 0.5 s later. Omni: down above 0.8 flux once flux has been over 0.5 for ord(size) s. Front: not raised
 * above 0.8 flux, but kept up once up.
 */
internal fun VanillaSim.shieldAi(a: Agent, time: Float, incoming: PriorityQueue<Hit>?) {
    val st = a.stepper ?: return
    val def = a.def ?: return
    if (def.shield == ShieldKind.NONE) return
    shieldBleed(a, time, incoming)
    val flux = a.flux()
    if (flux > 0.5f) { if (a.flux50Since < 0f) a.flux50Since = time } else a.flux50Since = -1f
    val threat = time - a.lastDamage < 0.5f ||
        (incoming != null && incoming.isNotEmpty() && incoming.peek().time < time + def.unfoldTime + 1f) ||
        // a missile flying at it due within the raise time + 1 s (vanilla's eval hasIncoming / minEta; the sim
        // saw a missile only when it landed: n49 seed 2, a Gryphon at zero flux left its shield off for a DEM)
        missileEtaAt(a) < def.unfoldTime + 1f ||
        agents.any { e -> e.owner != a.owner && e.owner in 0..1 && alive(e) && !e.down() &&
            dist(a, e) < e.threatRange() + e.ship.collisionRadius + a.ship.collisionRadius }
    if (threat) a.lastThreat = time
    val omni = def.shield == ShieldKind.OMNI
    val wasDown = st.shieldDown
    var down = !(threat || (!omni && time - a.lastThreat < 0.5f))
    // ...except for a dying ship under threat: hull under 150 x size keeps it up (J.java:261, :284, RC7; only the
    // drops below still apply)
    val dying = st.hull < 150f * a.ord() && threat
    if (omni && !dying && flux > 0.8f && a.flux50Since >= 0f && time - a.flux50Since >= a.ord()) down = true
    if (!omni && wasDown && flux > 0.8f) down = true
    // KEEP_SHIELDS_ON (a fortress shield on, flux < 0.95: intsuper.java:83-85, RC7) keeps a raised shield up against
    // every drop but the overload-avoidance one and the hard-flux bleed below (shields.md §2, §3)
    val keep = st.shieldUp && time < a.keepShieldsUntil
    if (keep) down = false
    // (DO_NOT_USE_FLUX, which also drops it, comes only from the threat-flee maneuvers, shields.md §5.1, not the
    // strafe's back-off: n41 seed 1's Enforcer backed off with its shield up, taking hard flux)
    if (evalDrop(a, time, incoming)) down = true
    if (omni && !keep && a.target >= 0 && doNotUseFlux(a, time, agents[a.target])) down = true
    // the behaviour module's hard-flux bleed holds it down outright (J.java:61, Q.java:49: before any danger check)
    if (time < a.noShieldUntil) down = true
    st.shieldDown = down
}

/**
 * Vanilla's behaviour-module hard-flux bleed (N.java:60-165, RC7; AIFlags.DO_NOT_USE_SHIELDS, held 1 s and renewed):
 * a shielded ship (no phase cloak) that backs off (5 s mean of BACKING_OFF > 0.95) or opens the range to its nearest
 * enemy (> 5 per s over 5 s), with hard flux not falling (or the shield already off with flux), and safe (no missile
 * due within the raise time, damage taken over the last 5 s under a sliver of the hull per s, no big hull damage
 * inbound), drops its shield to bleed hard flux. Every frame, a missile about to hit (ETA < 2 s), a dangerous volume
 * inbound (missiles and big shots: armor damage over half the rating or a quarter of the hull), low hull with an
 * enemy in reach, or inbound hull damage over the sliver clears it. Evaluated every 0.25-0.75 s.
 */
internal fun VanillaSim.shieldBleed(a: Agent, time: Float, incoming: PriorityQueue<Hit>?) {
    val st = a.stepper ?: return
    val def = a.def ?: return
    val rating = def.armor?.rating ?: 0f
    val armorFrac = if (rating > 0f) max(0f, 1f - st.armorLostMax / rating) else 0f
    // var5: a sliver of the hull (1-2 %), as damage per second or inbound hull damage
    val sliver = st.hull * (0.1f + armorFrac * 0.1f) * 0.1f
    // the incoming-ordnance assessor (C.java:405-520): missiles and shots big for the hull, as armor and hull damage
    var bigArmor = 0f; var bigHull = 0f
    if (incoming != null) for (h in incoming) {
        val armorDmg = h.damage * inputs.rules.armorMult[h.kind.ordinal]
        if (h.delivery != Delivery.MISSILE && armorDmg <= 0.25f * st.hull && armorDmg <= 0.05f * def.maxHull) continue
        bigArmor += armorDmg
        bigHull += h.damage * inputs.rules.hullMult[h.kind.ordinal]
    }
    val eta = missileEtaAt(a)
    val danger = eta < 2f || bigArmor > 0.5f * rating || bigArmor > 0.25f * st.hull
    val hullDanger = bigHull > sliver
    val cleared = danger || (st.hull < 150f * a.ord() && inEnemyReach(a))
    if (cleared || hullDanger) { a.noShieldUntil = -1f; a.noShieldAtSnapshot = false }
    if (time < a.nextBehave) return
    a.nextBehave = time + 0.25f + 0.5f * (((a.index * 73856093) xor ((time * 1000f).toInt() * 19349663)) and 0xFFFF) / 65535f
    if (cleared || a.ship.isPhaseShip) return
    val raise = def.unfoldTime * (if (def.shield == ShieldKind.OMNI) 0.25f else 1f)
    val safe = !hullDanger && a.takenHist.mean(5f) <= sliver && eta > raise
    val fluxUp = (a.hardHist.slope(5f) > -0.02f && a.hard() > 0.03f) || (!st.shieldUp && a.flux() > 0.01f)
    when (bleedDecision(safe, fluxUp, a.backingHist.mean(5f), a.nearestHist.slope(5f))) {
        // until the 5 s windows hold real samples (the first 5 s: prefilled, damage taken unknown), only renew the
        // flag the real ship had at the snapshot (n65-n67 fix 3: with the prefill alone, ships backing off under fire
        // dropped their shields at the start; vanilla flux abs +4 %)
        1 -> if (time >= BLEED_WARMUP || a.noShieldAtSnapshot) a.noShieldUntil = time + 1f
        -1 -> { a.noShieldUntil = -1f; a.noShieldAtSnapshot = false }
    }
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
 * Vanilla's overload-avoidance drop (shields.md §1.4.2, simplified): from 0.2 flux, the seconds the shield can still
 * tank ((free flux + soft flux x (1 - flux level)) / incoming shield flux per second) against the ship's limit
 * (frigate 1 s, capital 3 s, else 2 s). The incoming rate is the larger of the last second's landed hits and the
 * hits queued for the next second, as shield flux. Kept up when a dangerous volume is already inbound (bigShotInArc,
 * all queued hits), when low on hull with the armor gone (or a front shield), or when the armor isn't clearly better
 * than the free flux and the shield lasts over ord(size) s.
 */
internal fun VanillaSim.evalDrop(a: Agent, time: Float, incoming: PriorityQueue<Hit>?): Boolean {
    val st = a.stepper ?: return false
    val def = a.def ?: return false
    val level = st.flux / max(1f, st.maxFlux)
    if (level < 0.2f) return false
    var past = 0f
    for (x in a.shieldIn) past += x
    var next = 0f
    // bigShotInArc: a dangerous volume already inbound keeps the shield up to block it (no drop): armor damage of
    // everything inbound > half the armor rating and a quarter of the hull, or > 4x the armor rating
    var inboundArmor = 0f
    if (incoming != null) for (h in incoming) {
        if (h.time < time + 1f) next += st.shieldFluxOf(h)
        inboundArmor += h.damage * inputs.rules.armorMult[h.kind.ordinal]
    }
    val rating0 = def.armor?.rating ?: 0f
    if ((inboundArmor > 0.5f * rating0 && inboundArmor > 0.25f * st.hull) || inboundArmor > 4f * rating0) return false
    val rate = max(past * (1f / (SHIELD_RATE_STEPS * DT)), next)
    if (rate <= 0f) return false
    val soft = max(0f, st.flux - st.hardFlux)
    val tank = (st.maxFlux - st.flux + soft * min(1f, 1f - level)) / rate
    val rating = def.armor?.rating ?: 0f
    val armor = if (rating > 0f) max(0f, (1f - st.armorLostMax / rating) - 0.5f) * 2f else 0f
    val lowHull = st.hull < 150f * a.ord()
    if (lowHull && (armor < 0.2f || def.shield == ShieldKind.FRONT)) return false
    if (armor - 0.2f < 1f - level && tank > a.ord()) return false
    val limit = when (a.ship.hullClass) { HullClass.FRIGATE -> 1f; HullClass.CAPITAL -> 3f; else -> 2f }
    return tank < limit
}

/**
 * CAT drop-branch ships' shield rule: FrameAI.overloadDrop's test ([DropRule.wants]) on this sim's state at step
 * [step]: the shield flux landed over the last second, and the planner's forecast of the raw landing over the next
 * second and [Tuning.dropHorizon] s ([CatPolicy.incoming], as shield flux: the frame AI's flux per damage x the shield
 * damage taken). With no forecast covering the moment (the first snapshot, past an earlier run's end): the hits
 * queued for those windows or the last second's landed raw going on, whichever is more.
 */
internal fun VanillaSim.catDrop(a: Agent, time: Float, step: Int, incoming: PriorityQueue<Hit>?): Boolean {
    val st = a.stepper ?: return false
    val def = a.def ?: return false
    if (def.shield == ShieldKind.NONE) return false
    if (st.flux / max(1f, st.maxFlux) < Tuning.dropMinLevel) return false
    var past = 0f
    for (x in a.shieldIn) past += x
    past /= SHIELD_RATE_STEPS * DT
    val per = def.fluxPerDamage * def.shieldDamageTakenMult
    val fc = catPolicy.incoming(a.id)
    var next = fc?.sum(time, 1f)
    var ahead = fc?.sum(time, Tuning.dropHorizon)
    if (next == null || ahead == null) {
        var q1 = 0f; var q3 = 0f
        if (incoming != null) for (h in incoming) {
            if (h.time < time + 1f) q1 += h.damage
            if (h.time < time + Tuning.dropHorizon) q3 += h.damage
        }
        val last = step - 1
        val recent = if (last < 0) 0f else a.rawAll[last] - (if (last - SHIELD_RATE_STEPS >= 0) a.rawAll[last - SHIELD_RATE_STEPS] else 0f)
        val perSec = recent / (SHIELD_RATE_STEPS * DT)
        next = max(q1, perSec); ahead = max(q3, perSec * Tuning.dropHorizon)
    }
    val rating = def.armor?.rating ?: 0f
    val armor = if (rating > 0f) max(0f, (1f - st.armorLostMax / rating) - 0.5f) * 2f else 0f
    val limit = when (a.ship.hullClass) { HullClass.FRIGATE -> 1f; HullClass.CAPITAL -> 3f; else -> 2f }
    return DropRule.wants(st.flux, st.hardFlux, st.maxFlux, past, next * per, ahead * per, armor, st.hull, a.ord(),
        def.shield == ShieldKind.FRONT, limit)
}

/**
 * Vanilla's omni shield aim (shields.md §2.1, if.java:194-253): at the primary threat (the enemy with the highest
 * threat: weapon-size weights S1 M2 L4 of its weapons in range x 1.05 + radii, full when it is on this ship, a
 * quarter otherwise), leaning toward the second one by min((arc - 10) x 0.6, the angle between) / 2; the shield
 * turns there at 100 / radius rad/s. The sim used to snap it each step onto the shooter landing the most this step
 * (n51 seed 8: a real Odyssey's shield stayed on a close Omen while a Fury behind it landed 17k; the sim blocked
 * the Fury). Not modelled: facing an inbound missile.
 */
internal fun VanillaSim.omniAim(a: Agent): Float {
    val def = a.def!!
    if (a.omniNow.isNaN()) a.omniNow = normalizeAngle(a.body.facing + def.shieldOffset)
    var best = -1; var bestT = 0f; var second = -1; var secondT = 0f
    for (e in agents) {
        if (e.owner == a.owner || e.owner !in 0..1 || !alive(e) || e.ship.hullClass == HullClass.FIGHTER) continue
        val d = dist(a, e) - a.ship.collisionRadius - e.ship.collisionRadius
        // the weights of its weapons whose range x 1.05 reaches d: by reach, longest first, summed until one falls
        // short (sums of 1, 2 and 4 are exact in any order, so the same t as the weapon-order loop)
        val thr = e.threatReach
        var t = 0f
        var k = 0
        while (k < thr.size && d <= thr[k]) { t = e.threatCum[k]; k++ }
        if (t <= 0f) continue
        if (targetOf(e) != a.index) t *= 0.25f
        if (t > bestT) { second = best; secondT = bestT; best = e.index; bestT = t }
        else if (t > secondT) { second = e.index; secondT = t }
    }
    if (best >= 0) {
        val p0 = agents[best]
        var aim = angleOf(p0.body.x - a.body.x, p0.body.y - a.body.y)
        if (second >= 0) {
            val s0 = agents[second]
            val b = angleOf(s0.body.x - a.body.x, s0.body.y - a.body.y)
            val diff = shortestRotation(aim, b)
            aim += min((def.shieldArc - 10f) * 0.6f, abs(diff)) * 0.5f * (if (diff >= 0f) 1f else -1f)
        }
        val rate = Math.toDegrees(100.0 / max(1f, def.hitRadius)).toFloat()
        val turn = shortestRotation(a.omniNow, aim)
        val step = rate * DT * a.tm()
        a.omniNow = normalizeAngle(a.omniNow + turn.coerceIn(-step, step))
    }
    return a.omniNow
}

/**
 * Vanilla's DO_NOT_USE_FLUX, approximated (shields.md §5.1: set by the threat-flee maneuver while the ship doesn't
 * face within 30 deg of the threat, not by the strafe's back-off): backing off (CAT ships: retreating) and facing
 * more than 30 deg away from [t] (or no target). It stops manual fire and drops an omni shield.
 */
internal fun VanillaSim.doNotUseFlux(a: Agent, time: Float, t: Agent?): Boolean {
    val backing = if (a.cat) steering?.mode(a, time) == SteerMode.RETREAT else a.backingOff
    if (!backing) return false
    if (t == null) return true
    return abs(shortestRotation(a.body.facing, angleOf(t.body.x - a.body.x, t.body.y - a.body.y))) > 30f
}

/** PhaseCloakStats.getSpeedMult at full effect: hard flux over 0.5 cuts a phased ship's top speed to 0.33. */
internal fun VanillaSim.phaseSpeedMult(hard: Float) = 0.33f + 0.67f * (1f - min(1f, hard / 0.5f))
