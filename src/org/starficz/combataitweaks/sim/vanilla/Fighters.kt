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
import org.starficz.combataitweaks.sim.VanillaSim.Companion.FIGHTER_MISSILE_TAKEN
import org.starficz.combataitweaks.sim.VanillaSim.Companion.FIGHTER_REFILL
import org.starficz.combataitweaks.sim.VanillaSim.Companion.FIGHTER_TAKEN
import org.starficz.combataitweaks.sim.VanillaSim.Companion.FIGHTER_REFILL_FIRST
import org.starficz.combataitweaks.sim.VanillaSim.Fighter
import org.starficz.combataitweaks.sim.damage.*
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.motion.*
import org.starficz.combataitweaks.sim.systems.*
import org.starficz.combataitweaks.sim.weapons.*

// Fighters: flying, targets for guns, damage and refills (docs/vanilla-ai/gunnery.md fighters).
// Part of the vanilla-mimic sim ([VanillaSim]): extension functions on it, moved out of VanillaSim.kt in v3.5
// (pure code motion; the per-ship state is [VanillaSim.Agent]). Translation of obfuscated code: see the specs.

/**
 * Fighters as targets, each step: their hits land (by kind and delivery, [FIGHTER_TAKEN]; launched missiles after
 * their flight), a fighter at 0 dies (it stops flying, firing and being a target), and each carrier refills one
 * dead fighter of its wings every [FIGHTER_REFILL] s, the first [FIGHTER_REFILL_FIRST] s after a death, at its
 * own position (n57: one per ~5-8 s while short, median ~3 s after a death; agents/fighters57).
 */
internal fun VanillaSim.fighterDamage(fighters: Array<Fighter>, i: Int, time: Float, stepEnd: Float, refillAt: HashMap<String, Float>) {
    for (f in fighters) {
        val s = f.sink
        for (k in f.consumed until s.hits.size) f.queue += s.hits[k]
        f.consumed = s.hits.size
        for (k in f.launchedConsumed until s.launched.size) {
            val m = s.launched[k]
            val d = length(m.x - f.body.x, m.y - f.body.y)
            f.queue += Hit(time + d / max(50f, m.info.maxSpeed), m.damage, m.damage, m.emp, m.kind, Delivery.MISSILE,
                false, false, m.x, m.y, m.sourceId)
        }
        f.launchedConsumed = s.launched.size
        while (true) {
            val h = f.queue.peek() ?: break
            if (h.time > stepEnd) break
            f.queue.poll()
            if (f.dead) continue
            val taken = if (h.delivery == Delivery.MISSILE) FIGHTER_MISSILE_TAKEN else FIGHTER_TAKEN[h.kind.ordinal]
            f.hp -= h.damage * taken
            if (f.hp <= 0f) {
                f.dead = true; s.gone = true; f.queue.clear()
                val c = f.carrier?.id
                if (c != null && (refillAt[c] ?: -1f) < time) refillAt[c] = time + FIGHTER_REFILL_FIRST
            }
        }
    }
    // refills: one dead fighter per carrier when its time comes
    for (f in fighters) {
        if (!f.dead) continue
        val c = f.carrier ?: continue
        if (!alive(c)) continue
        val at = refillAt[c.id] ?: continue
        if (time < at) continue
        f.dead = false; f.sink.gone = false; f.hp = f.maxHp
        f.body.x = c.body.x; f.body.y = c.body.y; f.body.vx = c.body.vx; f.body.vy = c.body.vy
        refillAt[c.id] = time + FIGHTER_REFILL
    }
}

/** A fighter as a target: no shield, no armor grid (its armor is in [FIGHTER_TAKEN]), its hull. */
internal fun VanillaSim.fighterDefense(s: SimShip, hp: Float) = SimDefense(
    shipId = s.id, hullClass = HullClass.FIGHTER, isDrone = false, collisionRadius = s.collisionRadius,
    hitRadius = s.collisionRadius, timeMult = 1f, shield = ShieldKind.NONE, shieldArc = 0f, shieldOffset = 0f,
    shieldOn = false, shieldActiveArc = 0f, unfoldTime = 0f, upkeep = 0f, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
    shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f }, flux = 0f, hardFlux = 0f,
    maxFlux = 1f, dissipation = 0f, hardFluxDissipationFraction = 0f, ventRate = 1f, isVenting = false,
    overloadLeft = 0f, overloadTimeMod = Bonus.NONE, kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
    armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = hp, maxHull = hp, owner = s.owner,
)

/**
 * A fighter (World's wing rule, plan section 5.1): its carrier's target when that is within the wing's range of
 * the carrier, else the nearest enemy ship there, else back to the carrier; it flies at it at full speed.
 */
internal fun VanillaSim.flyFighter(f: Fighter) {
    val c = f.carrier
    val range = f.ship.wingRange
    fun inWing(e: Agent) = c == null || length(e.body.x - c.body.x, e.body.y - c.body.y) <= range + e.ship.collisionRadius
    f.target = when {
        c != null && c.target >= 0 && alive(agents[c.target]) && inWing(agents[c.target]) -> c.target
        else -> {
            // the nearest (first on ties, as minByOrNull) without a list per fighter per step
            var best = -1; var bestD = 0f; var bestGuard2 = 0f
            // (the distance first: one no nearer than the best so far can't win, so its wing test is skipped; one
            // clearly farther, its squared distance over the best's x 1.0001, skips the square root too: its
            // distance can't round to the best's or below)
            val own = f.ship.owner
            var foes = if (own == 0 || own == 1) fighterFoes[1 - own] else null
            var nf = if (foes != null) fighterFoeN[1 - own] else agents.size
            // with a carrier: its foes inside this wing's range, once per step for all its fighters (same agent
            // order, so the same nearest; carrier and foes don't move while fighters fly)
            var wingDone = false
            if (foes != null && c != null) {
                val key = c.index * 2 + (1 - own)
                var list = wingFoes[key]
                if (wingStamp[key] != fighterStamp || wingRange[key] != range) {
                    if (list == null) { list = IntArray(agents.size); wingFoes[key] = list }
                    var n = 0
                    for (q in 0 until nf) if (inWing(agents[foes[q]])) list[n++] = foes[q]
                    wingN[key] = n; wingStamp[key] = fighterStamp; wingRange[key] = range
                }
                foes = list; nf = wingN[key]; wingDone = true
            }
            for (q in 0 until nf) {
                val it = if (foes != null) agents[foes[q]] else agents[q]
                if (foes == null && !(it.owner != own && it.owner in 0..1 && alive(it))) continue
                val ex = it.body.x - f.body.x; val ey = it.body.y - f.body.y
                val d2 = ex * ex + ey * ey
                if (best >= 0 && d2 > bestGuard2) continue
                val d = sqrt(d2)
                if (best >= 0 && bestD.compareTo(d) <= 0) continue
                if (!wingDone && !inWing(it)) continue
                best = it.index; bestD = d; bestGuard2 = d * d * 1.0001f
            }
            best
        }
    }
    val tx: Float; val ty: Float
    when {
        f.target >= 0 -> { tx = agents[f.target].body.x; ty = agents[f.target].body.y }
        c != null -> { tx = c.body.x; ty = c.body.y }
        else -> { tx = f.body.x; ty = f.body.y }
    }
    val dx = tx - f.body.x; val dy = ty - f.body.y; val d = max(1e-3f, length(dx, dy))
    val v = if (d > 300f) f.lim.maxSpeed else f.lim.maxSpeed * 0.5f
    Motion.steerToVelocity(f.body, f.lim, dx / d * v, dy / d * v, DT)
    Motion.turnToward(f.body, f.lim, angleOf(dx, dy), DT)
}

internal fun VanillaSim.fillFighterFoes() {
    fighterStamp++
    fighterFoeN[0] = 0; fighterFoeN[1] = 0
    for (a in agents) {
        val o = a.owner
        if (o != 0 && o != 1 || !alive(a)) continue
        fighterFoes[o][fighterFoeN[o]++] = a.index
    }
}
