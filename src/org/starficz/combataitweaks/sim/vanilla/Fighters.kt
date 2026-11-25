package org.starficz.combataitweaks.sim.vanilla

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.VanillaSim.Agent
import org.starficz.combataitweaks.sim.VanillaSim.Companion.FIGHTER_MISSILE_TAKEN
import org.starficz.combataitweaks.sim.VanillaSim.Companion.FIGHTER_MISSILE_HIT_FROM_FIGHTER
import org.starficz.combataitweaks.sim.VanillaSim.Companion.FIGHTER_MISSILE_HIT_FROM_SHIP
import org.starficz.combataitweaks.sim.VanillaSim.Companion.FIGHTER_REFILL
import org.starficz.combataitweaks.sim.VanillaSim.Companion.FIGHTER_TAKEN
import org.starficz.combataitweaks.sim.VanillaSim.Companion.FIGHTER_REFILL_FIRST
import org.starficz.combataitweaks.sim.VanillaSim.Fighter
import org.starficz.combataitweaks.sim.damage.*
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.motion.*
import org.starficz.combataitweaks.sim.systems.*
import org.starficz.combataitweaks.sim.weapons.*

// Fighters and carriers in the vanilla-mimic sim ([VanillaSim]): wings, their carriers' bays and fighter module, and
// the fighters as targets. Ported from the RC7 decompile (com.fs.starfarer.combat): FighterAI (pickManeuver, the
// wing leader's targets), ai/M (the wing: refit checks, replacement requests, leader hand-over), entities/ship/A/B
// (the launch bay: replacement clock, rate, fast relaunch), ai/E (the carrier's fighter module: engage or pull back,
// CARRIER_FIGHTER_TARGET), maneuvers/AttackRunManeuver (the run and the pass), maneuvers/M (wingmen in formation) and
// FighterWingFormation (V slots). What is left out is said where it would be.

/** Wing roles (WingRole). */
internal const val ROLE_FIGHTER = 0
internal const val ROLE_BOMBER = 1
internal const val ROLE_INTERCEPTOR = 2
internal const val ROLE_SUPPORT = 3
internal const val ROLE_ASSAULT = 4

/** What a wing's leader does: an attack run at the wing's target, escorting its carrier, or retreating. */
internal const val FLY_ATTACK = 0
internal const val FLY_ESCORT = 1
internal const val FLY_RETREAT = 2

internal fun roleOf(name: String) = when (name) {
    "BOMBER" -> ROLE_BOMBER; "INTERCEPTOR" -> ROLE_INTERCEPTOR; "SUPPORT" -> ROLE_SUPPORT; "ASSAULT" -> ROLE_ASSAULT
    else -> ROLE_FIGHTER
}

/**
 * One fighter wing: a carrier's launch bay ([BayInfo]) and its fighters, the captured ones and the slots the bay
 * rebuilds. [refit] <= 0: an older snapshot without bay data (one wing per carrier, the n57 refill fit).
 */
internal class Wing(
    val carrier: Agent?, val bay: Int, val role: Int, val size: Int, val refit: Float,
    /** The bay's replacement rate (B.getCurrRate), the replacement under way (interval units left; -1: none). */
    var rate: Float, var left: Float,
    /** Fast replacements banked (one per fighter that landed, B.java:499-503). */
    var fast: Int,
    val range: Float, val attackRunRange: Float, val seed: Int,
    /** Its carrier died before the snapshot (older snapshots: a fighter whose carrier isn't in the sim). */
    val lost: Boolean = false,
) {
    var members: Array<Fighter> = emptyArray()
    var leader: Fighter? = null
    /** Launched and not returning: vanilla's wing members (M.getMembers). */
    var flying = 0
    var mode = FLY_ATTACK
    var target = -1
    /** The leader is within the attack-run range of its target (AIFlags.IN_ATTACK_RUN; bomber wingmen engage then). */
    var inRun = false
    var nextPick = 0f
    /** The wing's 0.25-0.75 s tracker (M.java:45, 261): refit checks and replacement requests. */
    var nextCheck = 0.75f * fighterDraw(seed, -1)
    var retreatAt = Float.MAX_VALUE
    var draws = 0
    val bomber get() = role == ROLE_BOMBER
    fun draw() = fighterDraw(seed, draws++)
    /** Its formation (FORM_*) and attack position offset (the arrival matching's, AttackRunManeuver.java:86). */
    var formation = FORM_V
    var attackOffset = 0f
    /** Wing spec tags the fighter AI reads (AttackRunManeuver :47-49, maneuvers/M :44-48, FighterAI :361). */
    var atAngle = false; var keepAtRange = false; var leaderNoSwarm = false; var wingmenNoSwarm = false
    var rapidReform = false; var matchLeaderFacing = false; var targetEscortTarget = false
    var independent = false; var stayInFront = false
    /** The ship it escorts in [FLY_ESCORT] (its carrier or an ally; agent index). */
    var escort = -1
    /** The leader's spread (ai/R.java): on, its direction and weight, the next update, quiet (FINISHED_SPREADING) until. */
    var spreadOn = false; var spreadAngle = 0f; var spreadW = 0f; var spreadNext = 0f; var spreadQuietUntil = -1f
    /** Arrival matching with the carrier's other wings (AttackRunManeuver.super.new): on, its speed cap, next update. */
    var capOn = false; var cap = 1000f; var capNext = 0f
    /** leader_no_swarm's flags (WING_NEAR_ENEMY, WING_WAS_NEAR_ENEMY, WING_SHOULD_GET_SOME_DISTANCE) until. */
    var nearUntil = -1f; var wasNearUntil = -1f; var distUntil = -1f
    /**
     * The escort (EscortTargetManeuverV3): its next refresh, the enemy it sets its facing by, the threat it guards
     * against (a target code), its facing, its slot relative to the escorted ship, a random slot, and what it faces.
     */
    var escNext = 0f; var escRef = -1; var escThreat = -1; var escFacing = 0f
    var escSlotX = 0f; var escSlotY = 0f; var escRandom = -1; var escTarget = -1
    /** Scratch for a point (formation slots, ring points): no allocation per step. */
    var tmpX = 0f; var tmpY = 0f
    /**
     * A reserve deployment (ReserveWingStats): extra deployments left, the members' cap they launch up to (0: none), and
     * whether the replacement under way is one of them (B.java:241-249, :336-341, :358-360); whether the wing gets extra
     * craft at all (no rd_no_extra_craft tag).
     */
    var extraLeft = 0; var extraLimit = 0; var extraReq = false
    var extraCraft = true
}

/** Wing formations (FormationType). */
internal const val FORM_V = 0
internal const val FORM_CLAW = 1
internal const val FORM_BOX = 2
internal const val FORM_DIAMOND = 3

/** A carrier's fighter module (ai/E.java, RC7): engaged or pulled back, its fighter target, and its wings. */
internal class CarrierFighters(val carrier: Agent, val wings: Array<Wing>, var pullBack: Boolean, var target: Int, val seed: Int) {
    /** Seconds pulled back (E.do), its fighters when it pulled back (E.super). */
    var pulledFor = 0f
    var atPull = -1
    /** The module's 0.5-1 s tracker (E.java:27). */
    var nextCheck = fighterDraw(seed, -1)
    /** CARRIER_FIGHTER_TARGET's expiry. */
    var targetUntil = Float.MAX_VALUE
    var draws = 0
    /** Its INTERCEPT / STRIKE assignment's ship (agent index, -1: none); the ally-defence score ([allyUnderPressure]). */
    var assigned = -1
    var allyScore = 0f
    /** Older snapshots: when it next refills a dead fighter (the n57 fit); -1: not due. */
    var legacyAt = -1f
    val legacy = wings.isNotEmpty() && wings[0].refit <= 0f
    /** The fighter range it engages at (OO0O.java:163-187): 0.9 x its shortest non-support wing range, at least 1,500. */
    val range: Float
    /** Half or more of its wings are bombers or support (E.java:69-88, `void`): it skips frigates when bigger ships are near. */
    val bomberHeavy: Boolean
    init {
        var r = 100000f; var heavy = 0; var n = 0
        for (w in wings) {
            if (w.range <= 0f) continue
            n++
            if (w.role == ROLE_BOMBER || w.role == ROLE_SUPPORT) heavy++
            if (w.role != ROLE_SUPPORT) r = min(r, 0.9f * w.range)
        }
        range = max(1500f, r)
        bomberHeavy = n > 0 && heavy.toFloat() / n >= 0.5f
    }
    fun draw() = fighterDraw(seed, draws++)
}

/** A deterministic draw in [0, 1) from a seed and a counter (vanilla's Math.random, reproducible per run). */
internal fun fighterDraw(seed: Int, n: Int): Float {
    var h = seed xor (n * -0x61c88647)
    h = (h xor (h ushr 16)) * 0x45d9f3b
    h = (h xor (h ushr 16)) * 0x45d9f3b
    h = h xor (h ushr 16)
    return (h ushr 8) / 16777216f
}

/**
 * The run's fighters, wired into wings: per carrier bay ([VanillaInfo.bays]) its captured members plus a slot for
 * each fighter the wing is short (dead, returning or landing at the capture), which the bay rebuilds; fighters the
 * bays don't list (older snapshots) form one wing per carrier with the captured ones only. Sets [VanillaSim.carriers]
 * and [VanillaSim.wingList].
 */
internal fun VanillaSim.buildFighters(): Array<Fighter> {
    val captured = snap.ships.filter { it.isFighter }
    val byId = HashMap<String, SimShip>()
    for (s in captured) byId[s.id] = s
    val templates = HashMap<String, SimShip>()
    for (c in agents) c.info?.bays?.forEach { b ->
        if (b.wingId.isNotEmpty()) for (m in b.members) byId[m]?.let { templates.putIfAbsent(b.wingId, it) }
    }
    val out = ArrayList<Fighter>()
    val placed = HashSet<String>()
    val cs = arrayOfNulls<CarrierFighters>(agents.size)
    val all = ArrayList<Wing>()
    for (c in agents) {
        val info = c.info ?: continue
        val bays = info.bays
        if (bays.isEmpty()) continue
        val cw = ArrayList<Wing>()
        for ((k, b) in bays.withIndex()) {
            val mem = b.members.mapNotNull { byId[it] }.filter { it.id !in placed }
            val tpl = mem.firstOrNull() ?: templates[b.wingId]
            val w = Wing(c, k, roleOf(b.role), max(b.size, mem.size), max(0.1f, b.refit), b.rate,
                if (b.nextIn >= 0f) b.nextIn else -1f, b.fast, b.range, b.attackRunRange, hash(c.id + "#bay" + k).toInt())
            w.formation = when (b.formation) { "CLAW" -> FORM_CLAW; "BOX" -> FORM_BOX; "DIAMOND" -> FORM_DIAMOND; else -> FORM_V }
            w.attackOffset = b.attackPositionOffset
            for (tag in b.tags) when (tag) {
                "rd_no_extra_craft" -> w.extraCraft = false
                "attack_at_an_angle" -> w.atAngle = true; "keep_at_range" -> w.keepAtRange = true
                "leader_no_swarm" -> w.leaderNoSwarm = true; "wingmen_no_swarm" -> w.wingmenNoSwarm = true
                "rapid_reform" -> w.rapidReform = true; "match_leader_facing" -> w.matchLeaderFacing = true
                "target_escort_target" -> w.targetEscortTarget = true; "independent_of_carrier" -> w.independent = true
                "stay_in_front_of_ship" -> w.stayInFront = true
            }
            val fs = ArrayList<Fighter>()
            for (m in mem) { val f = Fighter(m); f.wing = w; fs += f; placed += m.id }
            // a reserve deployment's carrier: slots for the extra craft it can launch (up to twice the wing)
            val slots = if (c.support?.kind == SupportKind.RESERVE_DEPLOYMENT && w.extraCraft) 2 * w.size else w.size
            if (tpl != null) for (s in mem.size until slots) {
                val f = Fighter(tpl, tpl.id + "#" + c.index + "." + k + "." + s)
                f.wing = w; f.dead = true; f.sink.gone = true
                fs += f
            }
            // the members flying home at the capture land in the free slots when their time comes
            var r = 0
            for (f in fs) if (f.phantom && r < b.returning.size) f.landAt = b.returning[r++]
            w.members = fs.toTypedArray()
            out.addAll(fs); cw += w; all += w
        }
        if (cw.isEmpty()) continue
        val t = info.carrierTarget?.let { id -> agents.indexOfFirst { it.id == id } } ?: -1
        val cf = CarrierFighters(c, cw.toTypedArray(), info.pullBackFighters ?: false, t, hash(c.id + "#carrier").toInt())
        if (info.assignment == "INTERCEPT" || info.assignment == "STRIKE")
            cf.assigned = info.assignmentTargetId?.let { id -> agents.indexOfFirst { it.id == id } } ?: -1
        cs[c.index] = cf
    }
    // older snapshots (or fighters no bay lists): a wing per carrier of the captured fighters
    val groups = LinkedHashMap<String, ArrayList<SimShip>>()
    for (s in captured) if (s.id !in placed) groups.getOrPut(s.carrierId ?: ("#" + s.id)) { ArrayList() } += s
    for ((cid, list) in groups) {
        val c = agents.firstOrNull { it.id == cid }
        val lost = c == null && list[0].carrierId != null
        val bomber = list.any { s -> inputs.shooterById[s.id]?.weapons?.any { it.strike && it.ammo >= 0 } == true }
        val w = Wing(c, -1, if (bomber) ROLE_BOMBER else ROLE_FIGHTER, list.size, -1f, 1f, -1f, 0,
            list[0].wingRange, 500f, hash(cid + "#wing").toInt(), lost)
        w.members = Array(list.size) { Fighter(list[it]).also { f -> f.wing = w } }
        out.addAll(w.members); all += w
        if (c == null) continue
        val old = cs[c.index]
        cs[c.index] = if (old == null) CarrierFighters(c, arrayOf(w), c.info?.pullBackFighters ?: false, -1, hash(c.id + "#carrier").toInt())
            else CarrierFighters(c, old.wings + w, old.pullBack, old.target, old.seed).also { it.assigned = old.assigned }
    }
    carriers = cs
    wingList = all.toTypedArray()
    val arr = out.toTypedArray()
    for ((k, f) in arr.withIndex()) {
        f.index = k
        // the attack AI's ranges: optimal (the longest non-missile weapon) and the shortest weapon (capped 1,000)
        val ws = inputs.shooterById[f.ship.id]?.weapons
        if (!ws.isNullOrEmpty()) {
            var opt = 0f; var mn = Float.MAX_VALUE
            for (wp in ws) { if (wp.missile == null) opt = max(opt, wp.range); mn = min(mn, wp.range) }
            f.optRange = if (opt > 0f) opt else ws.maxOf { it.range }
            f.minRange = min(1000f, mn)
        }
    }
    fighterList = arr
    fighterLive = Array(2) { IntArray(arr.size) }
    return arr
}

/**
 * Fighters as targets, each step: their hits land (by kind and delivery, [FIGHTER_TAKEN]; launched missiles after
 * their flight), and a fighter at 0 dies (it stops flying, firing and being a target; its bay rebuilds it,
 * [bayStep]). Older snapshots (no bay data): each carrier refills one dead fighter every [FIGHTER_REFILL] s, the
 * first [FIGHTER_REFILL_FIRST] s after a death (n57: one per ~5-8 s while short, median ~3 s after a death).
 */
internal fun VanillaSim.fighterDamage(fighters: Array<Fighter>, time: Float, stepEnd: Float) {
    for (f in fighters) {
        val s = f.sink
        for (k in f.consumed until s.hits.size) {
            val h = s.hits[k]
            // a projectile lands only if the fighter is where it was aimed, as on ships (VanillaSim's landing): it
            // used to land every one (sim non-PD projectile damage on fighters 1.7-1.8x real; beams matched)
            val travel = h.time - stepEnd
            if (h.delivery == Delivery.PROJECTILE && travel > 0f)
                f.aim[h] = floatArrayOf(f.body.x + f.body.vx * travel, f.body.y + f.body.vy * travel)
            f.queue += h
        }
        f.consumed = s.hits.size
        for (k in f.launchedConsumed until s.launched.size) {
            val m = s.launched[k]
            // they don't fly: each lands with the real share of its fate (capture9 mends of missiles aimed at
            // fighters: from fighters hit 0.36 / pd 0.53 / out 0.11, from ships hit 0.29), else it is lost
            if (!fighterMissileHits(m.sourceId, f.ship.id, k)) continue
            val d = length(m.x - f.body.x, m.y - f.body.y)
            f.queue += Hit(time + d / max(50f, m.info.maxSpeed), m.damage, m.damage, m.emp, m.kind, Delivery.MISSILE,
                false, false, m.x, m.y, m.sourceId)
        }
        f.launchedConsumed = s.launched.size
        while (true) {
            val h = f.queue.peek() ?: break
            if (h.time > stepEnd) break
            f.queue.poll()
            // dead, or phased by a recall device (hits pass through)
            val pt = f.aim.remove(h)
            if (f.dead || f.recallAt >= 0f) continue
            if (pt != null && length(f.body.x - pt[0], f.body.y - pt[1]) > f.ship.collisionRadius) continue
            val taken = if (h.delivery == Delivery.MISSILE) FIGHTER_MISSILE_TAKEN else FIGHTER_TAKEN[h.kind.ordinal]
            f.hp -= h.damage * taken
            if (f.hp <= 0f) {
                f.dead = true; s.gone = true; f.queue.clear(); f.aim.clear(); f.returning = false
                val c = f.wing?.carrier ?: continue
                val cf = carriers[c.index] ?: continue
                if (cf.legacy && cf.legacyAt < time) cf.legacyAt = time + FIGHTER_REFILL_FIRST
            }
        }
    }
}

/**
 * Whether missile [k] of those aimed at fighter [fighterId] hits it (they don't fly): the real share of hits among
 * missiles aimed at fighters, by launcher ([FIGHTER_MISSILE_HIT_FROM_SHIP] for a ship's, else a fighter's), as a roll.
 */
internal fun VanillaSim.fighterMissileHits(sourceId: String, fighterId: String, k: Int): Boolean {
    val share = if (agents.any { it.id == sourceId }) FIGHTER_MISSILE_HIT_FROM_SHIP else FIGHTER_MISSILE_HIT_FROM_FIGHTER
    return hash(sourceId + "|" + fighterId + "|" + k) / 2147483647.0 < share
}

/** A fighter as a target: no shield, no armor grid (its armor is in [FIGHTER_TAKEN]), its hull. */
internal fun VanillaSim.fighterDefense(s: SimShip, hp: Float, id: String = s.id) = SimDefense(
    shipId = id, hullClass = HullClass.FIGHTER, isDrone = false, collisionRadius = s.collisionRadius,
    hitRadius = s.collisionRadius, timeMult = 1f, shield = ShieldKind.NONE, shieldArc = 0f, shieldOffset = 0f,
    shieldOn = false, shieldActiveArc = 0f, unfoldTime = 0f, upkeep = 0f, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
    shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f }, flux = 0f, hardFlux = 0f,
    maxFlux = 1f, dissipation = 0f, hardFluxDissipationFraction = 0f, ventRate = 1f, isVenting = false,
    overloadLeft = 0f, overloadTimeMod = Bonus.NONE, kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
    armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = hp, maxHull = hp, owner = s.owner,
)

/**
 * The fighters' step (before the guns): each carrier's fighter module and bays, each wing's leader and refit checks,
 * then every fighter flies: a wing's leader its attack run, escort or retreat, wingmen their formation slot, a
 * fighter out of ammo home to land.
 */
internal fun VanillaSim.flyFighters(fighters: Array<Fighter>, time: Float, dt: Float = DT) {
    fillFighterFoes()
    carrierTick(fighters, time)
    for (w in wingList) wingStep(w, time, dt)
    for (cf in carriers) if (cf != null) carrierStep(cf, time, dt)
    for (f in fighters) {
        if (f.dead) { Motion.step(f.body, f.lim, 0f, 0f, true, dt); f.holdFire = true; continue }
        // FighterAI.doNotFireDelay: no fire for 3 s after launch (FighterAI.java:59, 264)
        f.holdFire = time < f.noFireUntil || f.recallAt >= 0f
        val w = f.wing ?: continue
        when {
            f.returning -> flyHome(f, w, time, dt)
            f === w.leader -> flyLeader(f, w, time, dt)
            else -> flyWingman(f, w, w.leader, time, dt)
        }
    }
}

/** A carrier's step: time pulled back, the older snapshots' refill, and its fighter module every 0.5-1 s. */
internal fun VanillaSim.carrierStep(cf: CarrierFighters, time: Float, dt: Float = DT) {
    val c = cf.carrier
    if (!alive(c)) return
    if (cf.atPull < 0) cf.atPull = fightersOut(cf)
    if (cf.pullBack) cf.pulledFor += dt * c.tm() else cf.pulledFor = 0f
    if (cf.legacy && cf.legacyAt >= 0f && time >= cf.legacyAt) {
        var revived = false
        for (w in cf.wings) {
            for (f in w.members) if (f.dead && f.landAt < 0f && !f.docked) { launch(f, c, time); revived = true; break }
            if (revived) break
        }
        cf.legacyAt = if (revived) time + FIGHTER_REFILL else -1f
    }
    if (time < cf.nextCheck) return
    cf.nextCheck = time + 0.5f + 0.5f * cf.draw()
    carrierModule(cf, c, time)
}

/** Its fighters launched and not returning (E.Ò00000). */
internal fun fightersOut(cf: CarrierFighters): Int { var n = 0; for (w in cf.wings) n += w.flying; return n }

/** The carrier's shared replacement rate (Ship.getSharedFighterReplacementRate): its bays' mean, at least 0.3. */
internal fun sharedRate(cf: CarrierFighters): Float {
    if (cf.legacy) return 1f
    var s = 0f
    for (w in cf.wings) s += w.rate
    return max(MIN_REPLACEMENT_RATE, s / max(1, cf.wings.size))
}

/** settings.json minFighterReplacementRate (StarfarerSettings.oo0000). */
internal const val MIN_REPLACEMENT_RATE = 0.3f

/** Pull back or engage (the PULL_BACK_FIGHTERS toggle, E.Õ00000 / Ship.java:2154-2172): every leader re-picks. */
internal fun toggleFighters(cf: CarrierFighters, time: Float) {
    if (!cf.pullBack) { cf.atPull = fightersOut(cf); cf.target = -1 }
    cf.pullBack = !cf.pullBack
    for (w in cf.wings) w.nextPick = time
}

/**
 * The carrier's fighter module (ai/E.java:133-442, RC7), every 0.5-1 s: pull the fighters back to rebuild when the
 * wings are worn down (non-support strength, bombers x2, interceptors x0.5, at or under 35 %, no bomber on a run) or
 * nothing is in range; send them out again at 90 % strength with a target, or after 10 s pulled back while the bays
 * barely rebuild; defend the carrier when it is in trouble. The target: an INTERCEPT / STRIKE assignment's ship in
 * range (vanilla: its cluster pick around it), an ally under pressure (fighter-heavy carriers), [carrierPick], or a
 * friend's fight ([carrierPair]). Not modelled: the player's orders, an escort assignment's charge (OO0O.Oo0000).
 */
internal fun VanillaSim.carrierModule(cf: CarrierFighters, c: Agent, time: Float) {
    // every wing escort-only or rangeless: nothing to decide (E.java:145-154)
    var anyRanged = false
    for (w in cf.wings) if (w.range > 0f) anyRanged = true
    if (!anyRanged) return
    val pb = cf.pullBack
    val own = carrierOwnTarget(c)
    if (doNotUseFlux(c, time, if (own >= 0) agents[own] else null)) { if (!pb) toggleFighters(cf, time); return }
    var full = 0f; var now = 0f; var attack = 0f
    for (w in cf.wings) {
        val wt = if (w.role == ROLE_BOMBER) 2f else if (w.role == ROLE_INTERCEPTOR) 0.5f else 1f
        full += w.size * wt; now += w.flying * wt
        if (w.role != ROLE_SUPPORT) attack += w.flying * wt
    }
    full = max(1f, full)
    val strength = now / full
    var strike = attack / full
    if (pb) {
        // pulled back > 10 s while the bays barely rebuild: go anyway (E.java:204-211)
        val r = cf.pulledFor / avgReplacementTime(cf)
        val gained = fightersOut(cf) - cf.atPull
        if (cf.pulledFor > 10f && gained < r * 0.25f && r >= 1.25f && strike <= 0.67f) { toggleFighters(cf, time); return }
    }
    // the carrier in trouble: its fighters go for the threat (E.java:213-235)
    val threat = carrierThreat(c)
    val hullLow = (c.stepper?.hull ?: Float.MAX_VALUE) < 150f * c.ord()
    val trouble = (hullLow || c.flux() > 0.9f) && threat >= 0
    if (pb && threat >= 0 && (c.down() || trouble)) {
        cf.target = threat; cf.targetUntil = time + 3f
        toggleFighters(cf, time)
        return
    }
    if (trouble) return
    if (pb && sharedRate(cf) < 0.7f && cf.pulledFor < 10f) return
    // an INTERCEPT / STRIKE assignment's ship within the fighters' range (E.java:239-257)
    var ordered = false
    if (cf.assigned >= 0) {
        val t = agents[cf.assigned]
        if (alive(t) && dist(c, t) - t.ship.collisionRadius < cf.range) { cf.target = cf.assigned; cf.targetUntil = time + 3f; ordered = true }
    }
    // an ally under pressure, for fighter-heavy carriers (E.java:259-278)
    if (!ordered && defendsAllies(cf, c)) {
        val ally = allyUnderPressure(cf, c)
        if (ally >= 0 && cf.allyScore >= 3f * sizeWeight(agents[ally])) { cf.target = ally; cf.targetUntil = time + 5f; strike = strength }
    }
    if (!pb && strike <= 0.35f) {
        var bomberOnRun = false
        for (w in cf.wings) if (w.bomber && w.mode == FLY_ATTACK && w.target >= 0 && w.leader != null) bomberOnRun = true
        if (!bomberOnRun) { toggleFighters(cf, time); return }
    }
    // keep the target while it is valid (E.java:306-321), else pick one for 20 s, else a friend's fight
    if (cf.target >= 0) {
        val t = agents[cf.target]
        if (!alive(t) || time >= cf.targetUntil || dist(c, t) > cf.range || !coneClear(c, t)) cf.target = -1
    }
    var picked = false
    if (cf.target < 0) {
        val t = carrierPick(cf, c, own)
        if (t >= 0) { cf.target = t; cf.targetUntil = time + 20f; picked = true }
    }
    if (!picked && cf.target < 0 && carrierPair(cf, c, time) == 2) { if (!pb) toggleFighters(cf, time); return }
    if (!pb && cf.target < 0) toggleFighters(cf, time)
    else if (pb && strength >= 0.9f && strike > 0f && cf.target >= 0) toggleFighters(cf, time)
}

/** Vanilla's size weight (OO0O.Ò00000(Ship, boolean)): fighter and frigate 1, destroyer 2, cruiser 4, capital 8. */
internal fun sizeWeight(a: Agent): Float = when (a.ship.hullClass) {
    HullClass.DESTROYER -> 2f; HullClass.CRUISER -> 4f; HullClass.CAPITAL -> 8f; else -> 1f
}

/**
 * The module's ally-defence mode (E.return, E.java:53-131): wings with range, counting fighter, interceptor and
 * support wings; at least 75 % of them with half support / interceptor, or at least 66 % on a carrier that isn't
 * aggressive or reckless.
 */
internal fun defendsAllies(cf: CarrierFighters, c: Agent): Boolean {
    var fi = 0; var si = 0; var n = 0
    for (w in cf.wings) {
        if (w.range <= 0f) continue
        n++
        if (w.role == ROLE_SUPPORT || w.role == ROLE_INTERCEPTOR) { fi++; si++ } else if (w.role == ROLE_FIGHTER) fi++
    }
    val m = max(1, n).toFloat()
    if (fi / m < 0.66f) return false
    if (fi / m >= 0.75f && si / m >= 0.5f) return true
    return !c.aggressive
}

/**
 * The ally its fighters should defend (E.Ò00000, E.java:444-499): of its side's non-carriers within its fighter
 * range, the one with the most enemy weight within 3,000 over its own side's there (itself included), + 3 x the
 * fighter pressure on it (0.5 per enemy fighter within 1,000 + its radius, + the bays of enemy carriers sending
 * fighters at it), x1.5 while it is down 4 s or more; only above its own weight. Sets [CarrierFighters.allyScore].
 */
internal fun VanillaSim.allyUnderPressure(cf: CarrierFighters, c: Agent): Int {
    var best = -1; var bestS = 0f
    for (x in agents) {
        if (x === c || x.owner != c.owner || !alive(x) || carriers[x.index] != null) continue
        if (dist(x, c) - x.ship.collisionRadius > cf.range) continue
        var s = sideWeightNear(x.body.x, x.body.y, 1 - x.owner, 3000f, true, x) -
            (sideWeightNear(x.body.x, x.body.y, x.owner, 3000f, false, x) + sizeWeight(x))
        var p = 0f
        val o = 1 - x.owner
        if (o == 0 || o == 1) for (q in 0 until fighterLiveN[o]) {
            val f = fighterList[fighterLive[o][q]]
            if (length(f.body.x - x.body.x, f.body.y - x.body.y) < 1000f + x.ship.collisionRadius) p += 0.5f
        }
        for (cf2 in carriers) if (cf2 != null && cf2.carrier.owner != x.owner && alive(cf2.carrier) &&
            (if (cf2.target >= 0) cf2.target else carrierOwnTarget(cf2.carrier)) == x.index) p += cf2.wings.size
        s += 3f * p
        if (max(x.overloadLeft(), if (x.venting()) x.ventLeft() else 0f) >= 4f) s *= 1.5f
        if (s > sizeWeight(x) && s > bestS) { bestS = s; best = x.index }
    }
    cf.allyScore = bestS
    return best
}

/**
 * The size weight of side [side]'s ships within [r] of (x, y) (OO0O.super(Ship, ..., boolean) and
 * OO0O.Ò00000(Ship, ..., true, true)): [fighters] counts its fighter wings' leaders (1 each); [skip] is left out.
 */
internal fun VanillaSim.sideWeightNear(x: Float, y: Float, side: Int, r: Float, fighters: Boolean, skip: Agent?): Float {
    if (side != 0 && side != 1) return 0f
    var s = 0f
    for (q in 0 until fighterFoeN[side]) {
        val e = agents[fighterFoes[side][q]]
        if (e !== skip && length(e.body.x - x, e.body.y - y) <= r) s += sizeWeight(e)
    }
    if (fighters) for (w in wingList) {
        val l = w.leader ?: continue
        if (l.ship.owner == side && !l.dead && length(l.body.x - x, l.body.y - y) <= r) s += 1f
    }
    return s
}

/**
 * A friend's fight (E.o00000 pair, E.java:331-425 and 624-650): of its side's ships within 3,000 and its fighter
 * range (frigates skipped by a destroyer or bigger), the one whose target is biggest. Its fighters hold back (2) if
 * both are under 0.5 flux, the fighters are no nearer the target than the friend, the friend stands off beyond 0.9
 * of its gun range, the target isn't down over 3 s and the friend is within 120 degrees of the carrier as seen from
 * the target, or the target is out of the carrier's range; else they go for that target (1, for 20 s). 0: no pair.
 */
internal fun VanillaSim.carrierPair(cf: CarrierFighters, c: Agent, time: Float): Int {
    var friend: Agent? = null; var ft: Agent? = null; var bestOrd = 0
    val big = c.ord() >= 3
    for (x in agents) {
        if (x.owner != c.owner || !alive(x)) continue
        if (big && x.ship.hullClass == HullClass.FRIGATE) continue
        val d = dist(c, x)
        if (d > 3000f || d > cf.range) continue
        val ti = if (x === c) carrierOwnTarget(c) else x.target
        if (ti < 0) continue
        val t = agents[ti]
        if (t.owner == x.owner || !alive(t) || t.ord() <= bestOrd) continue
        bestOrd = t.ord(); friend = x; ft = t
    }
    if (friend == null || ft == null) return 0
    var stay = friend.flux() <= 0.5f && ft.flux() <= 0.5f
    val d25 = dist(friend, ft)
    var lead = 1e8f
    for (w in cf.wings) { val l = w.leader ?: continue; lead = min(lead, length(l.body.x - ft.body.x, l.body.y - ft.body.y)) }
    val gun = friend.ranges?.maxGun ?: friend.ship.gunReach
    val down = max(ft.overloadLeft(), if (ft.venting()) ft.ventLeft() else 0f)
    if (lead > d25 + friend.ship.collisionRadius || d25 < friend.ship.collisionRadius + ft.ship.collisionRadius + gun * 0.9f || down > 3f) stay = false
    val a1 = angleOf(c.body.x - ft.body.x, c.body.y - ft.body.y)
    val a2 = angleOf(friend.body.x - ft.body.x, friend.body.y - ft.body.y)
    if (abs(shortestRotation(a1, a2)) >= 120f) stay = false
    if (dist(c, ft) > cf.range) stay = true
    if (stay) return 2
    cf.target = ft.index; cf.targetUntil = time + 20f
    return 1
}

/**
 * Significant enemies near the carrier (Ship.java:2336-2397): the enemy size weight within 3,000 of it or of any of
 * its wings' leaders reaches its own.
 */
internal fun VanillaSim.significantEnemies(cf: CarrierFighters, c: Agent): Boolean {
    val o = 1 - c.owner
    var e = sideWeightNear(c.body.x, c.body.y, o, 3000f, true, null)
    for (w in cf.wings) { val l = w.leader ?: continue; e = max(e, sideWeightNear(l.body.x, l.body.y, o, 3000f, true, null)) }
    return e >= sizeWeight(c)
}

/** Mean seconds per replacement over its bays (E.Object: B.getReplacementTime = refit / shared rate). */
internal fun avgReplacementTime(cf: CarrierFighters): Float {
    if (cf.legacy) return FIGHTER_REFILL
    val rate = sharedRate(cf)
    var s = 0f
    for (w in cf.wings) s += w.refit / rate
    return max(0.1f, s / max(1, cf.wings.size))
}

/** The carrier's own target as its fighters read it (FighterAI.getCarrierTarget's MANEUVER_TARGET fallback). */
internal fun VanillaSim.carrierOwnTarget(c: Agent): Int {
    val st = steering
    val t = if (c.cat && st != null && st.steers(c)) st.targetIndex(c) else c.target
    return if (t >= 0 && alive(agents[t])) t else -1
}

/**
 * [carrierOwnTarget] as a target code: a fighter or drone its maneuver fights too (FighterAI.getCarrierTarget reads
 * MANEUVER_TARGET, any enemy Ship, FighterAI.java:641-646, RC7), -2 - its index.
 */
internal fun VanillaSim.carrierOwnCode(c: Agent): Int {
    val t = carrierOwnTarget(c)
    if (t >= 0 || c.cat || c.ftgt < 0) return t
    return if (fighterList[c.ftgt].dead) -1 else -2 - c.ftgt
}

/**
 * The nearest enemy that has the carrier in reach (its threat range to the carrier's surface): what the carrier's
 * threat evaluator reports as its threat (simplified: vanilla weighs threats, E.java:213-232).
 */
internal fun VanillaSim.carrierThreat(c: Agent): Int {
    val own = c.owner
    if (own != 0 && own != 1) return -1
    val foes = fighterFoes[1 - own]
    var best = -1; var bestD = Float.MAX_VALUE
    for (q in 0 until fighterFoeN[1 - own]) {
        val e = agents[foes[q]]
        val d = dist(c, e)
        if (d - c.ship.collisionRadius - e.ship.collisionRadius < e.threatRange() && d < bestD) { bestD = d; best = e.index }
    }
    return best
}

/**
 * No closer enemy destroyer or bigger (by distance to its surface) within 30 degrees of the line to [t]
 * (E.o00000(Ship, 60), E.java:602-622).
 */
internal fun VanillaSim.coneClear(c: Agent, t: Agent): Boolean {
    val own = c.owner
    if (own != 0 && own != 1) return true
    val td = dist(c, t) - t.ship.collisionRadius
    val ang = angleOf(t.body.x - c.body.x, t.body.y - c.body.y)
    val foes = fighterFoes[1 - own]
    for (q in 0 until fighterFoeN[1 - own]) {
        val e = agents[foes[q]]
        if (e === t || e.ord() < 3) continue
        if (dist(c, e) - e.ship.collisionRadius >= td) continue
        if (abs(shortestRotation(ang, angleOf(e.body.x - c.body.x, e.body.y - c.body.y))) <= 30f) return false
    }
    return true
}

/**
 * The carrier module's fighter target (E.Ø00000, E.java:501-600): a ship a wing of its is already making a run at
 * within 1,000; else, of the enemies within its fighter range (its own target within +2,000) with a clear line, the
 * ones down over 4 s, above 0.75 flux, under 0.1 hull, facing away (over 120 degrees) or its own target: its own target,
 * else the biggest (frigates skipped by bomber-heavy carriers when a destroyer or bigger is near).
 */
internal fun VanillaSim.carrierPick(cf: CarrierFighters, c: Agent, own: Int): Int {
    for (w in cf.wings) {
        if (w.role == ROLE_SUPPORT || w.mode != FLY_ATTACK || w.target < 0) continue
        val l = w.leader ?: continue
        val t = agents[w.target]
        if (length(t.body.x - l.body.x, t.body.y - l.body.y) - t.ship.collisionRadius < 1000f) return w.target
    }
    val side = c.owner
    if (side != 0 && side != 1) return -1
    val foes = fighterFoes[1 - side]
    val n = fighterFoeN[1 - side]
    val range = cf.range
    var big = 0
    for (q in 0 until n) {
        val e = agents[foes[q]]
        if (dist(c, e) - e.ship.collisionRadius < range + 2000f) big = max(big, e.ord())
    }
    val skipFrigates = cf.bomberHeavy && big >= 3
    var best = -1; var bestOrd = 0
    for (q in 0 until n) {
        val e = agents[foes[q]]
        val sd = dist(c, e) - e.ship.collisionRadius
        if ((sd > range && e.index != own) || sd > range + 2000f) continue
        val downFor = max(e.overloadLeft(), if (e.venting()) e.ventLeft() else 0f)
        val hull = e.stepper?.let { st -> st.hull / max(1f, e.def?.maxHull ?: st.hull) } ?: e.ship.hullLevel
        val away = abs(shortestRotation(e.body.facing, angleOf(c.body.x - e.body.x, c.body.y - e.body.y))) > 120f
        if (!(downFor > 4f || e.flux() > 0.75f || hull < 0.1f || e.index == own || away)) continue
        if (skipFrigates && e.ship.hullClass == HullClass.FRIGATE) continue
        if (!coneClear(c, e)) continue
        if (e.index == own) return own
        if (e.ord() > bestOrd) { bestOrd = e.ord(); best = e.index }
    }
    return best
}

/**
 * A wing's step: landings done, who flies (leader: the first launched member, M.java:276-305), the bay, and the
 * leader's re-pick (each second on an attack run, 2 s escorting, and at once when its target dies).
 */
internal fun VanillaSim.wingStep(w: Wing, time: Float, dt: Float = DT) {
    val c = w.carrier
    val cf = if (c != null) carriers[c.index] else null
    var flying = 0
    var lead: Fighter? = null
    for (f in w.members) {
        if (f.landAt >= 0f && time >= f.landAt) {
            // landed (B.land): the bay banks a fast relaunch; older snapshots: the refill timer starts
            f.landAt = -1f; f.returning = false
            if (w.refit > 0f) w.fast++ else if (cf != null && cf.legacyAt < time) cf.legacyAt = time + FIGHTER_REFILL_FIRST
        }
        if (!f.dead && !f.returning) { f.slot = flying++; if (lead == null) lead = f }
    }
    w.flying = flying
    if (lead !== w.leader) { w.leader = lead; w.nextPick = time }
    if (c != null && cf != null && alive(c)) bayStep(w, cf, c, time, dt)
    if (lead != null && (time >= w.nextPick || (w.target != -1 && !tAlive(w.target)) ||
            (w.mode == FLY_ESCORT && w.escort >= 0 && !alive(agents[w.escort])))) {
        pickWing(w, lead, time)
        w.nextPick = time + if (w.mode == FLY_ATTACK) 1f else 2f
    }
}

/**
 * The bay and the wing's refit checks (B.advance B.java:230-349, M.advance M.java:186-306, RC7). Every 0.25-0.75 s:
 * members needing a refit head home, and a short wing requests a replacement: refit time (a fast relaunch, 0.3-0.8 s,
 * for a fighter that landed); the clock runs at the carrier's shared rate while it isn't overloaded or venting; a bay
 * at work for a short wing loses 1 % rate a second (0.5 % pulled back), else gains it, within 0.3-1.
 */
internal fun VanillaSim.bayStep(w: Wing, cf: CarrierFighters, c: Agent, time: Float, dt: Float = DT) {
    if (time >= w.nextCheck) {
        w.nextCheck = time + 0.25f + 0.5f * w.draw()
        for (f in w.members) if (!f.dead && !f.returning && ((f.refitAt >= 0f && time >= f.refitAt) || needsRefit(f, w, cf, c))) {
            f.returning = true; f.target = -1
        }
        if (w.refit > 0f && w.left < 0f && w.size - w.flying > 0 && !c.down()) {
            w.left = replacementTime(w); w.extraReq = false
        }
    }
    if (w.refit <= 0f) return
    // an extra deployment is requested whenever no replacement is under way (B.java:336-341)
    if (w.left < 0f && w.extraLeft > 0) { w.left = replacementTime(w); w.extraReq = true; w.extraLeft-- }
    val working = w.left >= 0f
    w.rate += if (working && w.flying < w.size) -0.01f * dt * (if (cf.pullBack) 0.5f else 1f) else 0.01f * dt
    w.rate = w.rate.coerceIn(MIN_REPLACEMENT_RATE, 1f)
    w.fast = min(w.fast, max(0, max(w.size, w.extraLimit) - w.flying))
    if (!working) return
    if (w.fast > 0 && w.left > 1f) {
        val t = 0.3f + 0.5f * w.draw()
        if (t + 1f < w.left) { w.fast--; w.left = t }
    }
    if (!c.down()) w.left -= dt * c.tm() * sharedRate(cf)
    if (w.left > 0f) return
    w.left = -1f
    // launched only for a short wing, an extra only below its cap (B.java:358-360)
    val extra = w.extraReq
    w.extraReq = false
    if (!((w.flying < w.size || extra) && (w.flying < w.extraLimit || !extra))) return
    // the new fighter (B.for.public): a free slot, else one landing, else one still flying home (it is replaced)
    var pick: Fighter? = null
    for (f in w.members) if (f.dead && f.landAt < 0f && !f.docked) { pick = f; break }
    if (pick == null) for (f in w.members) if (f.dead && !f.docked) { pick = f; break }
    if (pick == null) for (f in w.members) if (f.returning) { pick = f; break }
    if (pick != null) {
        launch(pick, c, time)
        if (extra) pick.refitAt = time + RESERVE_EXTRA_DURATION
    }
}

/** The replacement's interval: the refit time, or a fast relaunch (0.3-0.8 s) while one is banked (B.java:161-176). */
private fun replacementTime(w: Wing): Float {
    var t = w.refit
    if (w.fast > 0) { t = min(t, 0.3f + 0.5f * w.draw()); w.fast-- }
    return t
}

/** ReserveWingStats.EXTRA_FIGHTER_DURATION: an extra fighter's time before it heads home for refit. */
internal const val RESERVE_EXTRA_DURATION = 30f

/**
 * A fighter launched from [c]: whole, at the carrier, holding fire 3 s (FighterAI.doNotFireDelay), its weapons on a
 * full magazine and ready ([Volley.rearm]: a new ship).
 */
internal fun VanillaSim.launch(f: Fighter, c: Agent, time: Float) {
    f.dead = false; f.sink.gone = false; f.hp = f.maxHp
    f.returning = false; f.landAt = -1f; f.postRunUntil = -1f; f.target = -1; f.recallAt = -1f; f.refitAt = -1f; f.docked = false
    (f.gun ?: gunOf[f.id]?.also { f.gun = it })?.volley?.rearm()
    f.queue.clear()
    f.body.x = c.body.x; f.body.y = c.body.y; f.body.vx = c.body.vx; f.body.vy = c.body.vy
    f.body.facing = c.body.facing; f.body.angularVelocity = 0f
    f.prevX = c.body.x; f.prevY = c.body.y; f.prevFacing = c.body.facing
    f.noFireUntil = time + 3f
}

/**
 * M.fighterNeedsRefit (M.java:458-539, RC7) on its weapons without ammo regeneration: every STRIKE weapon at 20 % ammo
 * or less (75 % near a carrier pulling its fighters back); a bomber with every limited-ammo weapon at 30 % or less;
 * while the carrier pulls its fighters back, any limited-ammo weapon at 30 % or less, or damage to repair when no
 * significant enemy is near the carrier, the wing is full, none of it returning, its bay idle and the rate >= 0.5.
 */
internal fun VanillaSim.needsRefit(f: Fighter, w: Wing, cf: CarrierFighters, c: Agent): Boolean {
    var g = f.gun
    if (g == null) { g = gunOf[f.id] ?: return false; f.gun = g }
    val ws = g.shooter.weapons
    val near = length(f.body.x - c.body.x, f.body.y - c.body.y) < c.ship.collisionRadius + max(c.ship.collisionRadius, 400f)
    val strikeMax = if (near && cf.pullBack) 0.75f else 0.2f
    var strike = 0; var strikeLow = 0; var lim = 0; var limLow = 0
    for (k in ws.indices) {
        val wp = ws[k]
        if (wp.ammoPerSecond > 0f) continue
        val ammo = g.volley.ammoLeft(k)
        if (wp.strike) { strike++; if (ammo >= 0 && ammo <= wp.maxAmmo * strikeMax) strikeLow++ }
        if (ammo >= 0) { lim++; if (ammo <= wp.maxAmmo * 0.3f) limLow++ }
    }
    if (strike > 0 && strikeLow == strike) return true
    if (w.bomber && lim > 0 && limLow == lim) return true
    if (!cf.pullBack) return false
    if (limLow > 0) return true
    if (f.hp >= f.maxHp || w.left >= 0f || w.flying < w.size || sharedRate(cf) < 0.5f) return false
    for (m in w.members) if (m.returning || m.landAt >= 0f) return false
    return !significantEnemies(cf, c)
}

/** A target code's body, radius and liveness: an agent index (>= 0) or a fighter (-2 - its index). */
internal fun VanillaSim.tBody(t: Int): Body = if (t >= 0) agents[t].body else fighterList[-2 - t].body
internal fun VanillaSim.tRadius(t: Int): Float = if (t >= 0) agents[t].ship.collisionRadius else fighterList[-2 - t].ship.collisionRadius
internal fun VanillaSim.tAlive(t: Int): Boolean = if (t >= 0) alive(agents[t]) else t <= -2 && !fighterList[-2 - t].dead

/**
 * FighterAI.pickManeuver for the wing's leader (FighterAI.java:344-629, RC7). Carrier lost: fight on 10-20 s (the
 * player's side: at once; independent_of_carrier wings stay), then retreat. Carrier pulling back: escort it. The
 * carrier's target a friend (an ally the module defends, or the carrier itself): escort it. Support wings escort the
 * carrier. Else by role, each candidate dropped when farther from the carrier than the wing's range + both radii
 * (+1,000 for the current target, isTooFar): bombers the carrier's target, the nearest cruiser or capital, destroyer
 * or bigger, any ship (with non-STRIKE weapons); interceptors the nearest fighter, overridden by the carrier's target
 * while they have a carrier; the others the carrier's target; then the nearest ship or fighter; none: escort the
 * carrier.
 */
internal fun VanillaSim.pickWing(w: Wing, lead: Fighter, time: Float) {
    val c = w.carrier
    val cf = if (c != null) carriers[c.index] else null
    val cAlive = c != null && alive(c)
    w.inRun = false
    if (!w.independent && (w.lost || (c != null && !cAlive))) {
        if (w.retreatAt == Float.MAX_VALUE) w.retreatAt = time + if (lead.ship.owner == 0) 0f else 10f + 10f * w.draw()
        if (time >= w.retreatAt || w.role == ROLE_SUPPORT || w.range <= 0f) { w.mode = FLY_RETREAT; w.target = -1; return }
    }
    if (c == null || !cAlive) { wingAttack(w, lead, -1, false); return }
    if (cf?.pullBack == true) { w.mode = FLY_ESCORT; w.escort = c.index; w.target = -1; return }
    var ct = if (cf != null && cf.target >= 0 && time < cf.targetUntil && alive(agents[cf.target])) cf.target else carrierOwnCode(c)
    if (ct >= 0 && agents[ct].owner == lead.ship.owner) {
        if (wingKeep(w, lead, ct) >= 0) { w.mode = FLY_ESCORT; w.escort = ct; w.target = -1; return }
        ct = -1
    }
    if (w.role == ROLE_SUPPORT) { w.mode = FLY_ESCORT; w.escort = c.index; w.target = -1; return }
    wingAttack(w, lead, ct, true)
}

/** The role's target pick ([pickWing]) given the carrier's enemy target [ct]; nothing: escort the carrier, if any. */
internal fun VanillaSim.wingAttack(w: Wing, lead: Fighter, ct: Int, hasCarrier: Boolean) {
    val x = lead.body.x; val y = lead.body.y
    val foe = 1 - lead.ship.owner
    var t = -1
    when (w.role) {
        ROLE_BOMBER -> {
            // all three scans skip the side's AVOID task targets (OO0O.ÒO0000, super(Ship, true), String(Ship, true)
            // apply Ó00000, OO0O.java:227-262, 624-686, RC7: a fighter has no orders, so no exemption)
            val skip = avoided(lead.ship.owner)
            t = wingKeep(w, lead, ct)
            if (t == -1) t = wingKeep(w, lead, nearestShipTo(x, y, foe, 4, skip))
            if (t == -1) t = wingKeep(w, lead, nearestShipTo(x, y, foe, 3, skip))
            if (t == -1 && hasNonStrike(lead)) t = wingKeep(w, lead, nearestShipTo(x, y, foe, 0, skip))
        }
        ROLE_INTERCEPTOR -> {
            t = wingKeep(w, lead, nearestFighterTo(x, y, foe, Float.MAX_VALUE))
            if (w.carrier != null) t = wingKeep(w, lead, ct)
        }
        else -> t = wingKeep(w, lead, ct)
    }
    if (t == -1) t = wingKeep(w, lead, nearestAny(x, y, foe))
    if (t == -1) {
        val c = w.carrier
        if (hasCarrier && c != null) { w.mode = FLY_ESCORT; w.escort = c.index; w.target = -1; return }
        t = nearestAny(x, y, foe)
    }
    w.mode = if (t != -1) FLY_ATTACK else FLY_ESCORT
    w.escort = -1
    w.target = t
}

/** [t], or -1 when it is too far from the wing's carrier (FighterAI.isTooFar, FighterAI.java:653-670). */
internal fun VanillaSim.wingKeep(w: Wing, lead: Fighter, t: Int): Int {
    if (t == -1 || w.range <= 0f) return t
    val b = tBody(t)
    val c = w.carrier
    val fx = c?.body?.x ?: lead.body.x; val fy = c?.body?.y ?: lead.body.y
    val fr = c?.ship?.collisionRadius ?: lead.ship.collisionRadius
    var reach = w.range + fr + tRadius(t)
    if (t == w.target) reach += 1000f
    return if (length(b.x - fx, b.y - fy) > reach) -1 else t
}

/** The nearest live ship of side [side] to (x, y), at least [minOrd] in size, not in [skip] (OO0O's target scans), -1: none. */
internal fun VanillaSim.nearestShipTo(x: Float, y: Float, side: Int, minOrd: Int, skip: BooleanArray? = null): Int {
    if (side != 0 && side != 1) return -1
    val foes = fighterFoes[side]
    var best = -1; var bestD2 = Float.MAX_VALUE
    for (q in 0 until fighterFoeN[side]) {
        val e = agents[foes[q]]
        if (minOrd > 0 && e.ord() < minOrd) continue
        if (skip != null && skip[e.index]) continue
        val dx = e.body.x - x; val dy = e.body.y - y
        val d2 = dx * dx + dy * dy
        if (d2 < bestD2) { bestD2 = d2; best = e.index }
    }
    return best
}

/** The nearest live fighter of side [side] to (x, y) within [r] (OO0O.super(Ship, Vector2f, float, boolean)), as a code. */
internal fun VanillaSim.nearestFighterTo(x: Float, y: Float, side: Int, r: Float): Int {
    if (side != 0 && side != 1) return -1
    val live = fighterLive[side]
    var best = -1; var bestD2 = if (r == Float.MAX_VALUE) Float.MAX_VALUE else r * r
    for (q in 0 until fighterLiveN[side]) {
        val f = fighterList[live[q]]
        val dx = f.body.x - x; val dy = f.body.y - y
        val d2 = dx * dx + dy * dy
        if (d2 < bestD2) { bestD2 = d2; best = -2 - f.index }
    }
    return best
}

/** The nearest live ship or fighter of side [side] to (x, y) (OO0O.Ó00000(Ship, boolean)), as a code; -1: none. */
internal fun VanillaSim.nearestAny(x: Float, y: Float, side: Int): Int {
    val s = nearestShipTo(x, y, side, 0)
    val f = nearestFighterTo(x, y, side, Float.MAX_VALUE)
    if (s < 0) return f
    if (f == -1) return s
    val sb = agents[s].body; val fb = tBody(f)
    val ds = (sb.x - x) * (sb.x - x) + (sb.y - y) * (sb.y - y)
    val df = (fb.x - x) * (fb.x - x) + (fb.y - y) * (fb.y - y)
    return if (df < ds) f else s
}

/** It has a weapon without the STRIKE hint (FighterAI.hasNonStrikeWeapons). */
internal fun VanillaSim.hasNonStrike(f: Fighter): Boolean {
    var g = f.gun
    if (g == null) { g = gunOf[f.id] ?: return false; f.gun = g }
    for (wp in g.shooter.weapons) if (!wp.strike) return true
    return false
}

internal fun VanillaSim.fillFighterFoes() {
    fighterFoeN[0] = 0; fighterFoeN[1] = 0
    for (a in agents) {
        val o = a.owner
        if (o != 0 && o != 1 || !alive(a)) continue
        fighterFoes[o][fighterFoeN[o]++] = a.index
    }
    fighterLiveN[0] = 0; fighterLiveN[1] = 0
    for (f in fighterList) {
        val o = f.ship.owner
        if (f.dead || o != 0 && o != 1) continue
        fighterLive[o][fighterLiveN[o]++] = f.index
    }
}

// ------------------------------------------------------------------------------------------------ carrier systems

/**
 * A carrier system's use (the AIs in SupportSystemsAI.kt): a targeting feed's x1.5 damage ([feedTick]); a reserve
 * deployment's extra craft at the end of its charge-up ([reserveDeploy]); a recall device phases the carrier's
 * fighters in space through its charge-up, then lands them (RecallDeviceStats: makeCurrentIntervalFast, land).
 */
internal fun VanillaSim.carrierSystemUsed(c: Agent, cf: CarrierFighters, s: SupportSystem, time: Float) {
    val tm = max(0.01f, c.tm())
    when (s.kind) {
        SupportKind.RESERVE_DEPLOYMENT -> s.effectFrom = time + s.inTime / tm
        SupportKind.RECALL_DEVICE -> {
            val at = time + s.inTime / tm
            for (w in cf.wings) for (f in w.members) if (!f.dead) { f.recallAt = at; f.sink.gone = true }
        }
        else -> {}
    }
}

/** A system's effect level now (ShipSystem: 0 -> 1 over the charge-up, 1 active, 1 -> 0 over the charge-down). */
internal fun effectLevel(s: SupportSystem, time: Float, tm: Float): Float {
    val e = (time - s.lastUse) * tm
    return when {
        e < 0f -> 0f
        e < s.inTime -> if (s.inTime > 0f) e / s.inTime else 1f
        e < s.inTime + s.activeDur -> 1f
        e < s.inTime + s.activeDur + s.outTime -> 1f - (e - s.inTime - s.activeDur) / max(1e-3f, s.outTime)
        else -> 0f
    }
}

/**
 * Each step before the fighters fly: a targeting feed's damage on every fighter of its carrier (TargetingFeedStats:
 * ballistic, energy and missile damage x (1 + 0.5 x effect level), the captured feed's own full effect first); a recall device's fighters land when it reaches
 * full effect (their bay banks a fast relaunch, B.land, and its interval under way turns fast).
 */
internal fun VanillaSim.carrierTick(fighters: Array<Fighter>, time: Float) {
    for (f in fighters) {
        val w = f.wing ?: continue
        val c = w.carrier ?: continue
        val s = c.support
        if (s != null && s.kind == SupportKind.TARGETING_FEED) {
            val g = f.gun ?: gunOf[f.id]?.also { f.gun = it }
            // the feed's fighter damage at full effect (TargetingFeedStats.DAMAGE_INCREASE_PERCENT, or learned)
            val full = if (s.info.targetMult > 0f) s.info.targetMult else 1.5f
            g?.volley?.damageMult = 1f + (full - 1f) * effectLevel(s, time, max(0.01f, c.tm()))
        }
        if (f.recallAt >= 0f && time >= f.recallAt) {
            f.recallAt = -1f
            if (f.dead) continue
            intervalFast(w)
            f.dead = true; f.sink.gone = true; f.queue.clear(); f.returning = false; f.landAt = -1f; f.holdFire = true
            if (w.refit > 0f) w.fast++
        }
    }
}

/** B.makeCurrentIntervalFast: the replacement under way done within 0.3-0.6 s. */
private fun intervalFast(w: Wing) {
    if (w.left < 0f) return
    val t = 0.3f + 0.3f * w.draw()
    if (!(w.left < t)) w.left = t
}

/**
 * ReserveWingStats.apply at full effect: each bay's interval under way turns fast; a wing that can add craft (no
 * rd_no_extra_craft) banks that many fast relaunches and as many extra deployments as it is short of twice its size.
 */
internal fun VanillaSim.reserveDeploy(c: Agent) {
    val cf = carriers[c.index] ?: return
    for (w in cf.wings) {
        intervalFast(w)
        val add = if (w.extraCraft) w.size else 0
        val max = w.size + add
        val actual = max - w.flying
        if (actual > 0) { w.fast += add; w.extraLeft = actual; w.extraLimit = max }
    }
}

/**
 * A drone launcher's order (DroneLauncherShipSystemAPI.DroneOrders). Simplified: the sim has no drone formation, so a
 * recall (1) docks its drones in space at once (no fire, not targets) and a deploy (0) launches the docked ones from it.
 */
internal fun VanillaSim.droneOrder(c: Agent, order: Int, time: Float) {
    for (f in fighterList) {
        if (f.wing?.carrier !== c) continue
        if (order == 1 && !f.dead) { f.dead = true; f.sink.gone = true; f.queue.clear(); f.returning = false; f.holdFire = true; f.docked = true }
        else if (order == 0 && f.dead && f.docked) { f.docked = false; launch(f, c, time) }
    }
}
