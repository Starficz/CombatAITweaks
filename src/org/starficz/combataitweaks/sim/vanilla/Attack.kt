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
import org.starficz.combataitweaks.sim.VanillaSim.Companion.ONE_SHOT
import org.starficz.combataitweaks.sim.VanillaSim.Companion.PLAN_TIMEOUT
import org.starficz.combataitweaks.sim.VanillaSim.Gun
import org.starficz.combataitweaks.sim.damage.*
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.motion.*
import org.starficz.combataitweaks.sim.systems.*
import org.starficz.combataitweaks.sim.weapons.*

// The attack module and its missile holds, regenerating-ammo latches and friendly-fire lines (docs/vanilla-ai/missile-fire.md, gunnery.md).
// Part of the vanilla-mimic sim ([VanillaSim]): extension functions on it, moved out of VanillaSim.kt in v3.5
// (pure code motion; the per-ship state is [VanillaSim.Agent]). Translation of obfuscated code: see the specs.

/** Whether gun [w] can reach [t] (missile-fire.md §4.4: range + 0.75 x its radius, slot arc + angular margin). */
internal fun VanillaSim.manualGunReach(a: Agent, t: Agent, w: SimWeapon): Boolean {
    val r = t.ship.collisionRadius
    val d = dist(a, t)
    if (d > w.range + 0.75f * r + a.ship.collisionRadius) return false
    if (w.arc >= 359f) return true
    val margin = min(180f, 2f * r / (2f * Math.PI.toFloat() * max(1f, d)) * 360f)
    val bearing = angleOf(t.body.x - a.body.x, t.body.y - a.body.y)
    return abs(shortestRotation(a.body.facing + w.slotAngle, bearing)) <= (w.arc + margin) / 2f
}

/**
 * The attack module's flux-efficiency vote (missile-fire.md §6): only for a shielded shooter against a target
 * that isn't down and whose shield is up and faces it; own free flux under 0.03 blocks.
 */
internal fun VanillaSim.fluxEfficiencyOk(a: Agent, t: Agent, ks: List<Int>, ws: List<SimWeapon>): Boolean {
    val st = a.stepper ?: return true
    val def = a.def ?: return true
    val maxF = max(1f, st.maxFlux)
    val level = st.flux / maxF
    val free = 1f - level
    if (free < 0.03f) return false
    val tst = t.stepper ?: return true
    val tdef = t.def ?: return true
    if (def.shield == ShieldKind.NONE || t.down() || !tst.shieldUp || tdef.shield == ShieldKind.NONE) return true
    val dx = a.body.x - t.body.x; val dy = a.body.y - t.body.y
    val covers = tdef.shield == ShieldKind.OMNI ||
        abs(shortestRotation(t.body.facing + tdef.shieldOffset, angleOf(dx, dy))) <= tdef.shieldArc / 2f
    if (!covers) return true
    val pers = when (a.personality) { "reckless" -> -0.2f; "aggressive" -> -0.1f; "cautious" -> 0.1f; "timid" -> 0.2f; else -> 0f }
    val soft = max(0f, level - st.hardFlux / maxF)
    val targetFill = max(0f, 1f - (tst.maxFlux - tst.flux) / maxF)
    val f = if (soft <= 0f) max(0f, 1f - 10f * free) else 0.75f + level + (soft - free) - targetFill + pers
    var vote = 0f
    for (k in ks) {
        val w = ws[k]
        val eff = tdef.fluxPerDamage * tdef.shieldDamageTakenMult * tdef.shieldKindMult[w.kind.ordinal]
        val cost = (w.fluxCost / max(1f, w.damage)) * f
        vote += if (eff < cost) -w.sustainedDps else w.sustainedDps
    }
    return vote >= 0f
}

/**
 * Vanilla's attack module (docs/vanilla-ai/missile-fire.md §2-4, simplified): ONE plan at a time over the ship's
 * manual groups, guns and missiles alike. Every ~1 s while idle, not down and not backing off to vent
 * (DO_NOT_USE_FLUX), every (group, enemy ship in range) pair is scored and the single best fires:
 * - missile groups (one missile type; limited or STRIKE launchers): the holds and gates of §4.5-4.6, then a score of
 *   weight (wS + 2 per launcher) x the type's modifier vs the target's shield, + 2x weight vs a high-flux or
 *   long-defenceless shielded target in gun reach; fired for enough shots for the target's hull, then locked out
 *   4.5 s;
 * - gun groups (one weapon type the autofire discipline has switched off, non-PD, using flux): the weapons that
 *   reach the target, if the flux-efficiency vote passes ([fluxEfficiencyOk]); weight (wS, +1 ballistic) x the
 *   type's modifier, x2 hardpoint; held up to 3 s, aborted (0.5 s wait) when the vote fails, own flux reaches 0.97
 *   or the target goes.
 * Phased targets lose 2x weight; the best score wins, closer on a tie. The plan's weapons aim at its target
 * ([Volley.aimAt]). n46 seed 6: the sim fired missiles first and blocked manual guns for the whole volley, and
 * only at the shooter's own target, so an enemy Sunder's big energy gun never fired at a venting CAT Sunder that
 * really took 5.6k from it in 3 s.
 */
/**
 * Vanilla autofire's regenerating-ammo latches (P.java:131-175, :559-575), on
 * [g]'s hold flags this step: a USE_LESS_VS_SHIELDS weapon whose target's shield is up and covers [me] holds at
 * 75 % ammo or less and then until its magazine is full; other regenerating weapons hold from one round until a third
 * (or 5 rounds, or always when the magazine is under 12).
 */
internal fun VanillaSim.regenHolds(g: Gun, me: Body?, i: Int, agentById: Map<String, Agent>) {
    me ?: return
    val ws = g.shooter.weapons
    val ta = targetAgents(g, agentById)
    for (k in g.regen) {
        val w = ws[k]
        val ammo = g.volley.ammoLeft(k)
        if (ammo < 0) continue
        var covers = false
        if (w.lessVsShields) {
            val t = g.volley.targetOf(k)
            val e = if (t >= 0) ta[t].let { if (it >= 0) agents[it] else null } else null
            val st = e?.stepper
            val d = e?.def
            if (e != null && st != null && d != null && st.shieldUp && !e.ship.isFighter) {
                val face = if (d.shield == ShieldKind.OMNI && !e.omni[i].isNaN()) e.omni[i] else e.body.facing + d.shieldOffset
                // from the weapon's slot (private.java:142-150, :572-580), not the ship's centre (v3.5 4c)
                val c = kotlin.math.cos(me.facing * DEG_TO_RAD); val s = kotlin.math.sin(me.facing * DEG_TO_RAD)
                val sx = me.x + w.mountX * c - w.mountY * s; val sy = me.y + w.mountX * s + w.mountY * c
                covers = abs(shortestRotation(face, angleOf(sx - e.body.x, sy - e.body.y))) <= d.shieldArc / 2f
            }
        }
        if (covers) {
            // the latch at 80 % (private.java:152); shouldFire's own 75 % hold below (:581)
            if (ammo <= 1 || ammo <= 0.8f * w.maxAmmo) g.regenOk[k] = false
            if (!g.regenOk[k] && ammo >= w.maxAmmo) g.regenOk[k] = true
        } else if (w.lessVsShields) {
            g.regenOk[k] = true
        } else {
            if (ammo <= 1) g.regenOk[k] = false
            if (!g.regenOk[k] && (ammo >= 0.34f * w.maxAmmo || ammo >= 5 || w.maxAmmo < 12)) g.regenOk[k] = true
        }
        if (!g.regenOk[k] || (covers && (ammo <= 1 || ammo <= 0.75f * w.maxAmmo))) g.hold[k] = true
        else if (k !in g.pd && k !in g.manual) g.hold[k] = false
    }
    g.volley.hold = g.hold
}

internal fun VanillaSim.attackModule(g: Gun, a: Agent, time: Float, i: Int, missiles: Boolean, guns: Boolean) {
    java.util.Arrays.fill(g.force, false)
    val ws = g.shooter.weapons
    val dbg = SimDebug.ship?.let { a.id.startsWith(it) } == true
    if (g.plan.isNotEmpty()) {
        val t = agents[g.planAgent]
        val abort = !alive(t) || a.down() || doNotUseFlux(a, time, t) ||
            (g.planGun && (a.flux() >= 0.97f || !fluxEfficiencyOk(a, t, g.plan, ws)))
        // a kill volley also ends once it has fired its shots (vanilla's maxShots: ammo spent since the plan began)
        val spent = !g.planGun && g.planMaxShots < Float.MAX_VALUE && g.planAmmo0 - planAmmo(g) >= g.planMaxShots
        if (time < g.planUntil && !abort && !spent) {
            for (k in g.plan) if (!g.planGun || !g.volley.autofireOn(k)) g.force[k] = true
            return
        }
        if (!g.planGun) g.planType?.let { g.lockout[it] = time + 4.5f }
        g.plan = emptyList(); g.planType = null
        g.volley.aimAt = null; g.volley.aimPending = true
        // a finished volley re-selects at once (vanilla: same frame); an aborted one waits
        g.nextEval = if (abort) time + 0.5f else time
    }
    if (time < g.nextEval) return
    g.nextEval = time + 1f
    if (a.down()) return
    val own = if (a.cat) agents.indexOfFirst { it.id == (g.volley.shipTarget.takeIf { it >= 0 }?.let { g.targets[it].target.shipId }) }
        else a.target
    if (own >= 0 && doNotUseFlux(a, time, agents[own])) {
        if (dbg) SimDebug.out("    atk t+%.1f %s -> %s: DO_NOT_USE_FLUX".format(time, a.id.take(8), agents[own].id.take(8)))
        return
    }
    // candidates (missile-fire.md §4.4, AttackAIModule: ammo > 0, not disabled, cooldownRemaining <= 3): before n58
    // the captured ammo and no cooldown test, so a launcher in a 15 s cooldown kept winning the pick and held the
    // module for its 3 s timeout every time (n56 seed 4: a venture's breach SRMs fired 119 vs 715 real)
    val byType = if (!missiles) emptyMap() else
        g.manual.filter { k ->
            g.volley.ammoLeft(k) != 0 && g.volley.cooldownLeft(k) <= 3f &&
                ws[k].disabledFor <= time && time >= (g.lockout[ws[k].missile!!] ?: -1f)
        }.groupBy { ws[it].missile!! }
    val gunGroups = if (!guns || a.flux() >= 0.97f) emptyMap() else ws.indices.filter { k ->
        val w = ws[k]
        w.missile == null && !w.pd && w.fluxCost > 0f && !g.volley.autofireOn(k) && w.disabledFor <= 0f
    }.groupBy { k -> val w = ws[k]; "${w.mode}/${w.kind}/${w.damage}/${w.range}" }
    if (byType.isEmpty() && gunGroups.isEmpty()) return
    val reach = (byType.values.map { ws[it[0]].range } + gunGroups.values.map { ks -> ks.maxOf { ws[it].range } })
        .maxOrNull()!! + a.ship.collisionRadius
    val ownHull = (a.stepper?.hull ?: 1f) / max(1f, a.def?.maxHull ?: 1f)
    // vanilla's panic (var44) and use-it (var101) inputs: the shooter's hull, hard flux and defences
    val defended = (a.def?.shield ?: ShieldKind.NONE) != ShieldKind.NONE || a.ship.isPhaseShip
    val panic = missilePanic(a.stepper?.hull ?: 1f, a.def?.maxHull ?: 1f, defended, a.ship.isPhaseShip)
    val hardLevel = (a.stepper?.hardFlux ?: 0f) / max(1f, a.stepper?.maxFlux ?: 1f)
    val gunReach = a.ranges?.maxGun ?: 0f
    var best: List<Int>? = null; var bestScore = 0f; var bestD = Float.MAX_VALUE; var bestLen = 0f
    var bestT = -1; var bestAgent = -1; var bestGun = false; var bestType: MissileInfo? = null; var bestDmg = 0f
    var bestMax = Float.MAX_VALUE
    val why = if (dbg) StringBuilder("    atk t+%.1f %s (own target %s):".format(time, a.id.take(8),
        if (own >= 0) agents[own].id.take(8) else "-")) else null
    for (t in agents) {
        if (t.owner == a.owner || t.owner !in 0..1 || !alive(t)) continue
        val ti = g.index[t.id] ?: continue
        val st = t.stepper ?: continue
        val tdef = t.def ?: continue
        val d = dist(a, t)
        val r = t.ship.collisionRadius
        if (d > reach + r) continue
        val dx = a.body.x - t.body.x; val dy = a.body.y - t.body.y; val dl = max(1e-3f, length(dx, dy))
        val tfx = cos(Math.toRadians(t.body.facing.toDouble())).toFloat(); val tfy = sin(Math.toRadians(t.body.facing.toDouble())).toFloat()
        val weInFront = (dx * tfx + dy * tfy) / dl > 0f
        val shieldOn = st.shieldUp
        val shieldNearUs = shieldOn && (tdef.shield == ShieldKind.OMNI ||
            abs(shortestRotation(t.body.facing + tdef.shieldOffset, angleOf(dx, dy))) <= tdef.shieldArc / 2f)
        val rvx = t.body.vx - a.body.vx; val rvy = t.body.vy - a.body.vy
        val crossing = abs((rvx * -dy + rvy * dx) / dl)
        val freeFlux = st.maxFlux - st.flux
        val defenceless = max(t.overloadLeft(), t.ventLeft())
        val near = gunReach <= 0f || d - a.ship.collisionRadius - r < max(gunReach * 0.8f, 300f)
        fun typeMod(kind: DamageKind): Float = when (kind) {
            DamageKind.HIGH_EXPLOSIVE -> if (shieldNearUs) 0.5f else 2f
            DamageKind.KINETIC -> if (shieldNearUs) 2f else 1f
            DamageKind.FRAGMENTATION -> if (shieldNearUs) 0.25f else 1f
            else -> 1f
        }
        fun consider(score: Float, ks: List<Int>, gun: Boolean, type: MissileInfo?, len: Float, dmg: Float, tag: String,
                     maxShots: Float = Float.MAX_VALUE) {
            why?.append(" [${t.id.take(4)} $tag %.0f%s]".format(score, if (t.down()) " DOWN" else ""))
            if (score <= 0f) return
            if (score > bestScore || (score == bestScore && d < bestD)) {
                bestScore = score; bestD = d; best = ks; bestT = ti; bestAgent = t.index; bestGun = gun
                bestType = type; bestLen = len; bestDmg = dmg; bestMax = maxShots
            }
        }
        // missile groups
        for ((info, ks) in byType) {
            val w = ws[ks[0]]
            if (d > w.range + a.ship.collisionRadius + r) continue
            val travel = max(0f, d - r) / max(50f, info.maxSpeed)
            // the launchers' live ammo (what the sim has fired so far), not the snapshot's: vanilla reads getAmmo()
            val live = g.volley.ammoLeft(ks[0])
            val limited = live in 0..20 && w.conservative
            val nonKin = w.kind == DamageKind.HIGH_EXPLOSIVE || w.kind == DamageKind.FRAGMENTATION || w.kind == DamageKind.ENERGY
            val ammo = ks.sumOf { max(0, g.volley.ammoLeft(it)) }
            var n = ceil(st.hull / max(1f, w.damage)).toInt().coerceIn(1, max(1, ammo))
            // keyed by the group's first launcher (its weapon index on the ship): stable across JVM runs, unlike
            // info.hashCode() (an identity hash, which made replays differ run to run until v3.5)
            val roll = ((rollHash(a, t, ks[0], i) % 1000) / 1000f)
            val useIt = useMissilesUp(panic, live, w.maxAmmo, ownHull, hardLevel, defended, (roll * 3.71f) % 1f)
            var hold = false
            // (a) the shield can soak 1.25x one shot from each launcher (vanilla's shieldDmg: per weapon with ammo,
            // not the kill volley: with that the sim almost never held and fired ~2x the real missiles), counting
            // what it dissipates while they fly (n46 seed 6: a CAT Sunder emptied Harpoons the real one held)
            val shieldDmg = ks.sumOf { k -> if (g.volley.ammoLeft(k) != 0) (ws[k].damage * tdef.shieldKindMult[ws[k].kind.ordinal] *
                inputs.rules.shieldMult[ws[k].kind.ordinal]).toDouble() else 0.0 }.toFloat()
            val dissipGain = if (t.down()) 0f else tdef.dissipation * travel * 0.5f
            if (limited && nonKin && tdef.shield != ShieldKind.NONE &&
                (freeFlux + dissipGain) / max(0.01f, tdef.fluxPerDamage) > 1.25f * shieldDmg &&
                (shieldNearUs || weInFront || (d > 400f + r && (tdef.shield == ShieldKind.OMNI || d > 500f + r)))) hold = true
            // (b) shieldless: held 80% of the time; (d) shieldless frigates more
            if (tdef.shield == ShieldKind.NONE && !t.ship.isPhaseShip && !t.down() && roll < 0.8f && w.conservative) hold = true
            if (limited && nonKin && t.ord() <= 2 && tdef.shield == ShieldKind.NONE && !t.ship.isPhaseShip &&
                ((roll * 7.13f) % 1f) > 0.05f + 0.15f * a.flux()) hold = true
            // (e) phase targets
            if (t.ship.isPhaseShip && t.flux() < 0.9f && limited) hold = true
            // (f) overloaded or venting: fire only if it lands before it recovers
            if (t.down()) hold = travel > max(1f, defenceless) - 1f
            // kinetic: held unless the shield faces us
            if (w.kind == DamageKind.KINETIC && limited && !useIt && !shieldNearUs) hold = true
            // (h) STRIKE isn't held unless the shield faces us and the target's flux is low
            if (w.strike && (t.flux() > 0.5f || !shieldNearUs) && !(t.ship.isPhaseShip && t.flux() < 0.9f)) hold = false
            if (useIt) hold = false
            if (hold) { why?.append(" [${t.id.take(4)} m${w.kind.name.take(4)} held]"); continue }
            if (w.mode != FireMode.GUIDED_MISSILE && crossing > 50f) { why?.append(" [${t.id.take(4)} m${w.kind.name.take(4)} crossing]"); continue }
            if (w.strike) {
                val big = t.ord() >= 3
                val lat = max(r * 0.5f - crossing * travel, 10f + when (t.ship.hullClass) {
                    HullClass.CRUISER -> 40f; HullClass.CAPITAL -> 30f; else -> 0f })
                if (!big || crossing > lat || d < 125f + 0.5f * r) continue
                if (live in 0..5 && defenceless < travel) n = 1
            }
            val oneShot = w.strike && strikeOneShot(live, w.conservative, useIt, defenceless, travel)
            var wt = 0f
            for (k in ks) wt += (sizeWeight(ws[k]) + 2f) * (if (ws[k].hardpoint) 2f else 1f)
            wt *= typeMod(w.kind)
            var score = wt
            if (t.phased && t.flux() < 0.97f) score -= 2f * wt
            if (w.kind != DamageKind.KINETIC && tdef.shield != ShieldKind.NONE && near &&
                (t.flux() > 0.75f || (t.down() && defenceless > travel + 1f))) score += 2f * wt
            missileVolley(g, t, ks, n, shieldNearUs, oneShot, panic)
            val shots = volleyOut[0].toInt()
            val dur = volleyOut[1]
            // what is already flying at it kills it (vanilla: duration 0, no plan)
            if (dur <= 0f) { why?.append(" [${t.id.take(4)} m${w.kind.name.take(4)} covered]"); continue }
            consider(score, ks, false, info, min(PLAN_TIMEOUT, dur), min(shots, ammo) * w.damage, "m${w.kind.name.take(4)}",
                volleyOut[2])
        }
        // gun groups the autofire discipline has switched off
        for ((_, all) in gunGroups) {
            val ks = all.filter { manualGunReach(a, t, ws[it]) }
            if (ks.isEmpty()) continue
            if (!fluxEfficiencyOk(a, t, ks, ws)) { why?.append(" [${t.id.take(4)} g${ws[ks[0]].kind.name.take(4)} inefficient]"); continue }
            var wt = 0f
            for (k in ks) {
                val w = ws[k]
                wt += (sizeWeight(w) + if (w.weaponClass == WeaponClass.BALLISTIC) 1f else 0f) * (if (w.hardpoint) 2f else 1f)
            }
            wt *= typeMod(ws[ks[0]].kind)
            var score = wt
            if (t.phased) score -= 2f * wt
            consider(score, ks, true, null, PLAN_TIMEOUT, ks.sumOf { ws[it].sustainedDps.toDouble() }.toFloat() * 3f,
                "g${ws[ks[0]].kind.name.take(4)}")
        }
    }
    why?.let { SimDebug.out(it.append(if (best == null) " -> none" else " -> %s %.0f at %s".format(
        if (bestGun) "GUNS" else "MISSILES", bestDmg, g.targets[bestT].target.shipId.take(8))).toString()) }
    val chosen = best ?: return
    g.plan = chosen; g.planGun = bestGun; g.planType = bestType; g.planAgent = bestAgent
    g.planUntil = time + bestLen
    g.planMaxShots = bestMax; g.planAmmo0 = planAmmo(g)
    val aim = IntArray(ws.size) { -1 }
    for (k in chosen) aim[k] = bestT
    g.volley.aimAt = aim; g.volley.aimPending = true
    for (k in chosen) if (!bestGun || !g.volley.autofireOn(k)) g.force[k] = true
}

/**
 * Vanilla's volley size for [g]'s missile group [ks] (one missile type; live ammo) at [t] (missile-fire.md §4.3;
 * AttackAIModule.java:807-952, RC7), [n] the shots its holds left it: limited launchers fire enough to kill only a
 * target worth it; a kinetic volley fires 1 s (0.5 s when the target's shield can't take it; one shot vs a low-flux
 * target); anything else until the plan's 3 s timeout. A ship in [panic] ([missilePanic]) doesn't size its volleys
 * (vanilla: !var44). One shot per launcher = one step of trigger. [oneShot] ([strikeOneShot]) overrides all of it with
 * a single shot, as vanilla's one-shot flag sets the duration last (AttackAIModule.java:1666). Writes the shots, the
 * plan's duration and its maxShots to [VanillaSim.volleyOut] (0, 1, 2).
 */
internal fun VanillaSim.missileVolley(g: Gun, t: Agent, ks: List<Int>, n: Int, shieldNearUs: Boolean, oneShot: Boolean,
                                      panic: Boolean) {
    val ws = g.shooter.weapons
    val w = ws[ks[0]]
    val st = t.stepper!!
    val tdef = t.def!!
    val freeFlux = st.maxFlux - st.flux
    val cycle = w.chargeUp + w.burstDelay * (w.burstSize - 1) + w.cooldown
    val rof = max(1, w.burstSize) / max(0.1f, cycle)
    val rating = tdef.armor?.rating ?: 0f
    val worth = st.hull < w.damage * 30f || st.hull < 0.5f * tdef.maxHull ||
        w.damage * inputs.rules.armorMult[w.kind.ordinal] > 0.5f * rating ||
        (tdef.shield != ShieldKind.NONE && !shieldNearUs)
    var shots = n
    var dur = PLAN_TIMEOUT
    var maxShots = Float.MAX_VALUE
    if (!panic && ks.all { g.volley.ammoLeft(it) in 0..20 }) {
        if (worth) {
            shots = ceil(st.hull / max(1f, w.damage)).toInt().coerceAtLeast(1)
            shots = volleyLessInFlight(shots, missileHeavyAt(t, 3500f), max(t.overloadLeft(), t.ventLeft()),
                t.ord() <= 2 && tdef.shield == ShieldKind.NONE && !t.ship.isPhaseShip)
            dur = if (shots <= 0) 0f else if (shots <= 1) ONE_SHOT else shots / rof / ks.size + ONE_SHOT
            maxShots = shots.toFloat()
        } else if (w.kind == DamageKind.KINETIC) {
            dur = if (t.flux() < 0.25f) ONE_SHOT else if (freeFlux * 4f < w.damage) 0.5f else 1f
        }
    }
    if (oneShot) { shots = 1; dur = ONE_SHOT; maxShots = Float.MAX_VALUE }
    volleyOut[0] = shots.toFloat()
    volleyOut[1] = dur
    volleyOut[2] = maxShots
}

/**
 * Vanilla's kill volley less the heavy missiles already flying at the target (AttackAIModule.java:921-934, RC7):
 * [shots] to kill minus the [heavy] missiles in flight at it (x0.75, at least 1, when it stays defenceless more than
 * 2 s: [defenceless] its vent or overload time left), at most 2 at a frigate without shield or phase cloak
 * ([bareFrigate]). 0 or less: what is flying already kills it, so no volley.
 */
internal fun volleyLessInFlight(shots: Int, heavy: Int, defenceless: Float, bareFrigate: Boolean): Int {
    var inFlight = heavy
    if (inFlight > 0 && defenceless > 2f) inFlight = max(1, (inFlight * 0.75f).toInt())
    var s = shots - inFlight
    if (bareFrigate) s = min(2, s)
    return s
}

/**
 * Vanilla's one-shot torpedo (AttackAIModule.java:1477-1486, RC7): a STRIKE launcher that conserves ammo, with 5 or
 * fewer rounds, fires once at a target that won't still be defenceless when it lands ([defenceless] its vent or
 * overload time left, [travel] the missile's flight time), unless the ship is using its missiles up ([useIt]).
 * (The caller has already required a destroyer or larger target: vanilla's var100.)
 */
internal fun strikeOneShot(ammo: Int, conservative: Boolean, useIt: Boolean, defenceless: Float, travel: Float): Boolean =
    conservative && !useIt && ammo in 0..5 && defenceless < travel

/**
 * Vanilla's missile panic (AttackAIModule.java:776-805, var44, RC7): the shooter's hull under min(500, half its
 * max); or under half with neither shield nor phase cloak ([defended]); or a phase ship under 3/4. (Not ported:
 * the armor-at-the-target's-bearing test, missile ship systems, the missile_reload hullmod, ALWAYS_PANIC.)
 */
internal fun missilePanic(hull: Float, maxHull: Float, defended: Boolean, phase: Boolean): Boolean {
    val level = hull / max(1f, maxHull)
    return hull < min(500f, maxHull * 0.5f) || (!defended && level < 0.5f) || (phase && level < 0.75f)
}

/**
 * Vanilla's use-it (AttackAIModule.java:1353-1371, var101, RC7): fire the missiles freely (no holds, no one-shot) in
 * [panic], or when the launcher's ammo fraction is above 1.5x the shooter's [hullLevel] or, for a shielded or phase
 * ship ([defended]), above 0.75x the hull level + (1.5 - [hardFluxLevel]) / 2. The last round only on a 10 % [roll].
 */
internal fun useMissilesUp(panic: Boolean, ammo: Int, maxAmmo: Int, hullLevel: Float, hardFluxLevel: Float,
                           defended: Boolean, roll: Float): Boolean {
    if (panic) return true
    if (ammo < 0 || maxAmmo <= 0) return false
    if (ammo <= 1 && roll >= 0.1f) return false
    val frac = ammo.toFloat() / maxAmmo
    var bar = hullLevel * 1.5f
    if (defended) bar = min(bar, bar * 0.5f + (1.5f - hardFluxLevel) * 0.5f)
    return frac > bar
}

/** The ammo left in [g]'s plan launchers (the ones that use ammo): vanilla's count for a volley's maxShots. */
internal fun planAmmo(g: Gun): Int {
    var n = 0
    for (k in g.plan) { val a = g.volley.ammoLeft(k); if (a >= 0) n += a }
    return n
}

/**
 * Vanilla's scoring weight by mount size (missile-fire.md: S 1 / M 3 / L 7). Older snapshots don't have the size:
 * then estimated from the weapon's damage (sustained DPS for guns, a launcher's salvo for missiles).
 */
internal fun VanillaSim.sizeWeight(w: SimWeapon): Float = when (w.size) {
    1 -> 1f; 2 -> 3f; 3 -> 7f
    else -> {
        val x = if (w.missile != null) w.damage * max(1, w.burstSize) else w.sustainedDps
        val (m, l) = if (w.missile != null) 300f to 1000f else 120f to 350f
        if (x < m) 1f else if (x < l) 3f else 7f
    }
}

/** [g]'s targets' agent indices (-1: a fighter), built once ([Gun.targetAgent]). */
internal fun VanillaSim.targetAgents(g: Gun, agentById: Map<String, Agent>): IntArray =
    g.targetAgent ?: IntArray(g.targets.size) { agentById[g.targets[it].target.shipId]?.index ?: -1 }
        .also { g.targetAgent = it }

/**
 * Vanilla's friendly-fire hold (gunnery.md §6), per target of [g]'s ship [a]: an allied non-fighter ship near the
 * line from [a] to the target, and not behind the target, blocks it. Danger radius: ally radius x 1.1 + flight time
 * x its speed x 0.75, flight = min(3, distance / projectile speed); blocked when 1 - distance to the line / that
 * radius > 0.1. Simplified: ship centres for mounts, no burst term, every ally counted as shielded.
 */
internal fun VanillaSim.lineOfFire(g: Gun, a: Agent, agentById: Map<String, Agent>) {
    val ta = targetAgents(g, agentById)
    val speed = (a.info?.projectileSpeed ?: 1000f).coerceAtLeast(100f)
    for (t in g.targets.indices) {
        g.blocked[t] = false
        val tk = ta[t]
        if (tk < 0) continue
        val tg = agents[tk]
        val len = dist(a, tg)
        if (len < 1f) continue
        val flight = min(3f, len / speed)
        for (e in agents) {
            if (e.owner != a.owner || e === a || e === tg || !alive(e)) continue
            val eR = e.ship.collisionRadius
            // not behind the target
            if (dist(a, e) > len + tg.ship.collisionRadius + eR) continue
            val dangerR = eR * 1.1f + flight * e.ship.maxSpeed * 0.75f
            val d = sqrt(Steer.segmentDist2(e.body.x, e.body.y, a.body.x, a.body.y, tg.body.x, tg.body.y))
            if (1f - d / dangerR > 0.1f) {
                g.blocked[t] = true
                SimDebug.ship?.let { pre -> if (a.id.startsWith(pre)) SimDebug.out("    lof %s -> %s blocked by %s (%s): %.0f su off the line, danger radius %.0f".format(
                    a.id.take(8), tg.id.take(8), e.id.take(8), e.ship.hullClass, d, dangerR)) }
                break
            }
        }
    }
}

/** [SimDebug]: one line per weapon of [a]'s gun [g]: target, autofire, hold, line blocked, forced. */
internal fun VanillaSim.debugGuns(g: Gun, a: Agent, time: Float) {
    val ws = g.shooter.weapons
    val sb = StringBuilder("  t+%.1f %s flux %.2f silenced %s backingOff %s shipTarget %s".format(time, a.id.take(8),
        a.flux(), g.gate.silenced(), a.backingOff,
        g.volley.shipTarget.takeIf { it >= 0 }?.let { g.targets[it].target.shipId.take(8) } ?: "-"))
    for (k in ws.indices) {
        val w = ws[k]
        val t = g.volley.targetOf(k)
        val tid = if (t >= 0) g.targets[t].target.shipId.take(8) else "-"
        val d = if (t >= 0) g.targetAgent?.getOrNull(t)?.let { if (it >= 0) "%.0f".format(dist(a, agents[it])) else "?" } ?: "?" else "-"
        val rel = if (t >= 0) g.targetAgent?.getOrNull(t)?.takeIf { it >= 0 }?.let { ti ->
            "%.0f".format(shortestRotation(a.body.facing + w.slotAngle, angleOf(agents[ti].body.x - a.body.x, agents[ti].body.y - a.body.y))) } ?: "?" else "-"
        sb.append("\n      w%d %s %s r%.0f -> %s @%s auto=%s hold=%s blocked=%s force=%s | slot %.0f arc %.0f, target off slot %s, %s".format(k, w.mode, w.kind, w.range, tid, d,
            g.volley.autofireOn(k), g.hold[k], t >= 0 && g.blocked[t], g.force[k], w.slotAngle, w.arc, rel, g.volley.debugWeapon(k)))
    }
    SimDebug.out(sb.toString())
}
