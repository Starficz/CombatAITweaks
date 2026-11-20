package org.starficz.combataitweaks.sim.vanilla

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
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
}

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
            val fs = ArrayList<Fighter>()
            for (m in mem) { val f = Fighter(m); f.wing = w; fs += f; placed += m.id }
            if (tpl != null) for (s in mem.size until w.size) {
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
        cs[c.index] = CarrierFighters(c, cw.toTypedArray(), info.pullBackFighters ?: false, t, hash(c.id + "#carrier").toInt())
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
            else CarrierFighters(c, old.wings + w, old.pullBack, old.target, old.seed)
    }
    carriers = cs
    wingList = all.toTypedArray()
    return out.toTypedArray()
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
                f.dead = true; s.gone = true; f.queue.clear(); f.returning = false
                val c = f.wing?.carrier ?: continue
                val cf = carriers[c.index] ?: continue
                if (cf.legacy && cf.legacyAt < time) cf.legacyAt = time + FIGHTER_REFILL_FIRST
            }
        }
    }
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
internal fun VanillaSim.flyFighters(fighters: Array<Fighter>, time: Float) {
    fillFighterFoes()
    for (w in wingList) wingStep(w, time)
    for (cf in carriers) if (cf != null) carrierStep(cf, time)
    for (f in fighters) {
        if (f.dead) { Motion.step(f.body, f.lim, 0f, 0f, true, DT); f.holdFire = true; continue }
        // FighterAI.doNotFireDelay: no fire for 3 s after launch (FighterAI.java:59, 264)
        f.holdFire = time < f.noFireUntil
        val w = f.wing ?: continue
        when {
            f.returning -> flyHome(f, w, time)
            f === w.leader -> flyLeader(f, w, time)
            else -> flyWingman(f, w, w.leader)
        }
    }
}

/** A carrier's step: time pulled back, the older snapshots' refill, and its fighter module every 0.5-1 s. */
internal fun VanillaSim.carrierStep(cf: CarrierFighters, time: Float) {
    val c = cf.carrier
    if (!alive(c)) return
    if (cf.atPull < 0) cf.atPull = fightersOut(cf)
    if (cf.pullBack) cf.pulledFor += DT * c.tm() else cf.pulledFor = 0f
    if (cf.legacy && cf.legacyAt >= 0f && time >= cf.legacyAt) {
        var revived = false
        for (w in cf.wings) {
            for (f in w.members) if (f.dead && f.landAt < 0f) { launch(f, c, time); revived = true; break }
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
 * barely rebuild; defend the carrier when it is in trouble. Not modelled: player and assignment orders (the sim has
 * none), the ally-defence target (E.Ò00000 / the escort pair, E.java:259-278 and 331-425).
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
    val strength = now / full; val strike = attack / full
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
    if (!pb && strike <= 0.35f) {
        var bomberOnRun = false
        for (w in cf.wings) if (w.bomber && w.mode == FLY_ATTACK && w.target >= 0 && w.leader != null) bomberOnRun = true
        if (!bomberOnRun) { toggleFighters(cf, time); return }
    }
    // keep the target while it is valid (E.java:306-321), else pick one for 20 s
    if (cf.target >= 0) {
        val t = agents[cf.target]
        if (!alive(t) || time >= cf.targetUntil || dist(c, t) > cf.range || !coneClear(c, t)) cf.target = -1
    }
    if (cf.target < 0) {
        val t = carrierPick(cf, c, own)
        if (t >= 0) { cf.target = t; cf.targetUntil = time + 20f }
    }
    if (!pb && cf.target < 0) toggleFighters(cf, time)
    else if (pb && strength >= 0.9f && strike > 0f && cf.target >= 0) toggleFighters(cf, time)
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
internal fun VanillaSim.wingStep(w: Wing, time: Float) {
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
    if (c != null && cf != null && alive(c)) bayStep(w, cf, c, time)
    if (lead != null && (time >= w.nextPick || (w.target >= 0 && !alive(agents[w.target])))) {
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
internal fun VanillaSim.bayStep(w: Wing, cf: CarrierFighters, c: Agent, time: Float) {
    if (time >= w.nextCheck) {
        w.nextCheck = time + 0.25f + 0.5f * w.draw()
        for (f in w.members) if (!f.dead && !f.returning && needsRefit(f, w, cf, c)) { f.returning = true; f.target = -1 }
        if (w.refit > 0f && w.left < 0f && w.size - w.flying > 0 && !c.down()) {
            var t = w.refit
            if (w.fast > 0) { t = min(t, 0.3f + 0.5f * w.draw()); w.fast-- }
            w.left = t
        }
    }
    if (w.refit <= 0f) return
    val working = w.left >= 0f
    w.rate += if (working && w.flying < w.size) -0.01f * DT * (if (cf.pullBack) 0.5f else 1f) else 0.01f * DT
    w.rate = w.rate.coerceIn(MIN_REPLACEMENT_RATE, 1f)
    w.fast = min(w.fast, max(0, w.size - w.flying))
    if (!working) return
    if (w.fast > 0 && w.left > 1f) {
        val t = 0.3f + 0.5f * w.draw()
        if (t + 1f < w.left) { w.fast--; w.left = t }
    }
    if (!c.down()) w.left -= DT * c.tm() * sharedRate(cf)
    if (w.left > 0f) return
    w.left = -1f
    // the new fighter (B.for.public): a free slot, else one landing, else one still flying home (it is replaced)
    var pick: Fighter? = null
    for (f in w.members) if (f.dead && f.landAt < 0f) { pick = f; break }
    if (pick == null) for (f in w.members) if (f.dead) { pick = f; break }
    if (pick == null) for (f in w.members) if (f.returning) { pick = f; break }
    if (pick != null) launch(pick, c, time)
}

/**
 * A fighter launched from [c]: whole, at the carrier, holding fire 3 s (FighterAI.doNotFireDelay). Its weapons keep
 * the state they had: a fresh fighter's full ammo needs the weapons module's rearm (not available yet).
 */
internal fun launch(f: Fighter, c: Agent, time: Float) {
    f.dead = false; f.sink.gone = false; f.hp = f.maxHp
    f.returning = false; f.landAt = -1f; f.postRunUntil = -1f; f.target = -1
    f.queue.clear()
    f.body.x = c.body.x; f.body.y = c.body.y; f.body.vx = c.body.vx; f.body.vy = c.body.vy
    f.body.facing = c.body.facing; f.body.angularVelocity = 0f
    f.noFireUntil = time + 3f
}

/**
 * M.fighterNeedsRefit (M.java:458-539, RC7) on its weapons without ammo regeneration: every STRIKE weapon at 20 % ammo
 * or less (75 % near a carrier pulling its fighters back); a bomber with every limited-ammo weapon at 30 % or less;
 * else any limited-ammo weapon at 30 % or less while the carrier pulls its fighters back. Not modelled: the repair
 * return of a damaged fighter while no enemy is near its carrier (Ship.areSignificantEnemiesInRange).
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
    return limLow > 0 && cf.pullBack
}

/**
 * FighterAI.pickManeuver for the wing's leader (FighterAI.java:344-629, RC7). Carrier lost: fight on 10-20 s (the
 * player's side: at once), then retreat. Carrier pulling back, or a support wing: escort it. Else by role, each
 * candidate dropped when farther from the carrier than the wing's range + both radii (+1,000 for the current target,
 * isTooFar): bombers the carrier's target, else the nearest cruiser or capital, destroyer or bigger, any ship (with
 * non-STRIKE weapons); the others the carrier's target; then the nearest ship; none: escort the carrier. Ships only
 * (the sim's fighters don't target fighters: interceptors' fighter hunt is not modelled).
 */
internal fun VanillaSim.pickWing(w: Wing, lead: Fighter, time: Float) {
    val c = w.carrier
    val cf = if (c != null) carriers[c.index] else null
    val cAlive = c != null && alive(c)
    w.inRun = false
    if (w.lost || (c != null && !cAlive)) {
        if (w.retreatAt == Float.MAX_VALUE) w.retreatAt = time + if (lead.ship.owner == 0) 0f else 10f + 10f * w.draw()
        if (time >= w.retreatAt || w.role == ROLE_SUPPORT || w.range <= 0f) { w.mode = FLY_RETREAT; w.target = -1; return }
    }
    if (cAlive && (cf?.pullBack == true || w.role == ROLE_SUPPORT)) { w.mode = FLY_ESCORT; w.target = -1; return }
    val ct = if (!cAlive || c == null) -1 else if (cf != null && cf.target >= 0 && time < cf.targetUntil && alive(agents[cf.target])) cf.target
        else carrierOwnTarget(c)
    var t = wingKeep(w, lead, ct)
    if (w.bomber) {
        if (t < 0) t = wingKeep(w, lead, nearestFoe(lead, 4))
        if (t < 0) t = wingKeep(w, lead, nearestFoe(lead, 3))
        if (t < 0 && hasNonStrike(lead)) t = wingKeep(w, lead, nearestFoe(lead, 0))
    }
    if (t < 0) t = wingKeep(w, lead, nearestFoe(lead, 0))
    if (t < 0) {
        // nothing in range: back to the carrier (pullBack: EscortTargetManeuverV3); without one, the nearest (Explore)
        if (cAlive) { w.mode = FLY_ESCORT; w.target = -1; return }
        t = nearestFoe(lead, 0)
    }
    w.mode = if (t >= 0) FLY_ATTACK else FLY_ESCORT
    w.target = t
}

/** [t], or -1 when it is too far from the wing's carrier (FighterAI.isTooFar, FighterAI.java:653-670). */
internal fun VanillaSim.wingKeep(w: Wing, lead: Fighter, t: Int): Int {
    if (t < 0 || w.range <= 0f) return t
    val e = agents[t]
    val c = w.carrier
    val fx = c?.body?.x ?: lead.body.x; val fy = c?.body?.y ?: lead.body.y
    val fr = c?.ship?.collisionRadius ?: lead.ship.collisionRadius
    var reach = w.range + fr + e.ship.collisionRadius
    if (t == w.target) reach += 1000f
    return if (length(e.body.x - fx, e.body.y - fy) > reach) -1 else t
}

/** The nearest live enemy ship to [f] at least [minOrd] in size (OO0O's nearest-target scans), -1: none. */
internal fun VanillaSim.nearestFoe(f: Fighter, minOrd: Int): Int {
    val own = f.ship.owner
    if (own != 0 && own != 1) return -1
    val foes = fighterFoes[1 - own]
    var best = -1; var bestD2 = Float.MAX_VALUE
    for (q in 0 until fighterFoeN[1 - own]) {
        val e = agents[foes[q]]
        if (minOrd > 0 && e.ord() < minOrd) continue
        val dx = e.body.x - f.body.x; val dy = e.body.y - f.body.y
        val d2 = dx * dx + dy * dy
        if (d2 < bestD2) { bestD2 = d2; best = e.index }
    }
    return best
}

/** It has a weapon without the STRIKE hint (FighterAI.hasNonStrikeWeapons). */
internal fun VanillaSim.hasNonStrike(f: Fighter): Boolean {
    var g = f.gun
    if (g == null) { g = gunOf[f.id] ?: return false; f.gun = g }
    for (wp in g.shooter.weapons) if (!wp.strike) return true
    return false
}

/** A wing's leader: retreat (to its side's edge), escort its carrier, or its attack run. */
internal fun VanillaSim.flyLeader(f: Fighter, w: Wing, time: Float) {
    val c = w.carrier
    when {
        w.mode == FLY_RETREAT || (w.mode == FLY_ESCORT && (c == null || !alive(c))) -> {
            f.target = -1
            val ang = if (f.ship.owner == 0) 270f else 90f
            val rad = Math.toRadians(ang.toDouble())
            Motion.steerToVelocity(f.body, f.lim, cos(rad).toFloat() * f.lim.maxSpeed, sin(rad).toFloat() * f.lim.maxSpeed, DT)
            Motion.turnToward(f.body, f.lim, ang, DT)
        }
        w.mode == FLY_ESCORT -> {
            // EscortTargetManeuverV3 around the carrier (its internals not ported): a slot beside it (its bay's side,
            // FighterWingFormation.getEscortLocation: the carrier's radius out, 4 fighter radii per rank)
            f.target = -1
            c!!
            val side = if (w.bay % 2 == 0) 90f else -90f
            val d = c.ship.collisionRadius + 4f * f.ship.collisionRadius * (1 + max(0, w.bay) / 2)
            val rad = Math.toRadians((c.body.facing + side).toDouble())
            steerTo(f, c.body.x + cos(rad).toFloat() * d, c.body.y + sin(rad).toFloat() * d, c.body.vx, c.body.vy, c.body.facing)
        }
        else -> attackRun(f, w, time)
    }
}

/**
 * AttackRunManeuver (AttackRunManeuver.java:174-414, RC7): at full speed for the target (its lead point when
 * closing: relative velocity within ~70 degrees of the line), facing it; within 50 + its radius the pass
 * (POST_ATTACK_RUN, 1-2 s): it flies on along its velocity while turning to face the target, then comes back round.
 * Not modelled: the spread between wingmates and wings, the arrival-speed matching of a carrier's wings, the
 * attack-at-an-angle / keep-at-range / leader-no-swarm wing tags.
 */
internal fun VanillaSim.attackRun(f: Fighter, w: Wing, time: Float) {
    val tgt = w.target
    if (tgt < 0) { Motion.step(f.body, f.lim, 0f, 0f, true, DT); f.target = -1; return }
    val t = agents[tgt]
    f.target = tgt
    val tx = t.body.x; val ty = t.body.y
    val dx = tx - f.body.x; val dy = ty - f.body.y
    val d = length(dx, dy)
    var ax = tx; var ay = ty
    val rvx = f.body.vx - t.body.vx; val rvy = f.body.vy - t.body.vy
    val rv = length(rvx, rvy)
    if (d > 1f && rv > 1f && (dx * rvx + dy * rvy) / (d * rv) > 0.33f) {
        // the lead point at 1,000/s (no attacking group: AttackRunManeuver.java:254-272), unless it strays over 0.75 d
        val tt = d / 1000f
        val lx = tx + t.body.vx * tt; val ly = ty + t.body.vy * tt
        if (length(lx - tx, ly - ty) <= 0.75f * d) { ax = lx; ay = ly }
    }
    val r = t.ship.collisionRadius
    w.inRun = d < w.attackRunRange + 0.75f * r
    if (time >= f.postRunUntil && d < 50f + r) f.postRunUntil = time + 1f + fighterDraw(f.seed, f.draws++)
    val face = angleOf(ax - f.body.x, ay - f.body.y)
    val move = if (time < f.postRunUntil && f.body.speed > 1f) angleOf(f.body.vx, f.body.vy) else face
    val rad = Math.toRadians(move.toDouble())
    val v = f.lim.maxSpeed
    Motion.steerToVelocity(f.body, f.lim, cos(rad).toFloat() * v, sin(rad).toFloat() * v, DT)
    Motion.turnToward(f.body, f.lim, face, DT)
}

/**
 * A wingman (maneuvers/M.java, FighterWingFormation V slots): its slot behind the leader, alternating sides at
 * +-130 degrees, 4 leader radii per rank; it faces the wing's target once the target is within its weapon range +
 * 150 (+500 bombers) + half its radius + the role's swarm distance of the slot (bombers: only while the leader is on
 * its run), else its slot or the leader's facing. The swarm's break from formation is not modelled.
 */
internal fun VanillaSim.flyWingman(f: Fighter, w: Wing, lead: Fighter?) {
    if (lead == null) { Motion.step(f.body, f.lim, 0f, 0f, true, DT); return }
    val k = f.slot
    val heading = if (lead.body.speed <= 1f || w.bomber) lead.body.facing else angleOf(lead.body.vx, lead.body.vy)
    val rank = (k + 1) / 2
    val dist = 4f * lead.ship.collisionRadius * rank
    val rad = Math.toRadians((heading + if (k % 2 == 1) 130f else -130f).toDouble())
    val px = lead.body.x + cos(rad).toFloat() * dist; val py = lead.body.y + sin(rad).toFloat() * dist
    val swarm = when (w.role) { ROLE_BOMBER -> 0f; ROLE_INTERCEPTOR -> 500f; ROLE_ASSAULT -> 75f; ROLE_SUPPORT -> 100f; else -> 200f }
    var face = lead.body.facing
    f.target = if (w.mode == FLY_ATTACK) w.target else -1
    val tgt = f.target
    if (tgt >= 0) {
        val t = agents[tgt]
        var g = f.gun
        if (g == null) { g = gunOf[f.id]; f.gun = g }
        val reach = (g?.shooter?.maxRange ?: 500f) + 150f + (if (w.bomber) 500f else 0f) + 0.5f * t.ship.collisionRadius + swarm
        if (length(t.body.x - px, t.body.y - py) <= reach && (!w.bomber || w.inRun)) {
            face = angleOf(t.body.x - f.body.x, t.body.y - f.body.y)
        } else if (length(px - f.body.x, py - f.body.y) > swarm + 300f) face = angleOf(px - f.body.x, py - f.body.y)
    } else if (length(px - f.body.x, py - f.body.y) > swarm + 300f) face = angleOf(px - f.body.x, py - f.body.y)
    steerTo(f, px, py, lead.body.vx, lead.body.vy, face)
}

/**
 * Home to land (HeadToTargetWhileAvoidingEnemiesManeuver, then the landing maneuver O.java: within 200 of its landing
 * spot it lands, 3 s): it is out of the fight from there ([Fighter.landAt]). Its carrier lost: it stops returning.
 */
internal fun VanillaSim.flyHome(f: Fighter, w: Wing, time: Float) {
    f.target = -1
    val c = w.carrier
    if (c == null || !alive(c)) { f.returning = false; return }
    val dx = c.body.x - f.body.x; val dy = c.body.y - f.body.y
    val d = length(dx, dy)
    if (d < 200f + 0.5f * c.ship.collisionRadius) {
        f.dead = true; f.sink.gone = true; f.queue.clear(); f.holdFire = true
        f.landAt = time + 3f
        return
    }
    steerTo(f, c.body.x, c.body.y, c.body.vx, c.body.vy, angleOf(dx, dy))
}

/** Toward ([px], [py]) moving with ([vx], [vy]) (closing at up to 2/s of the gap, top speed at most), facing [face]. */
internal fun steerTo(f: Fighter, px: Float, py: Float, vx: Float, vy: Float, face: Float) {
    var dvx = vx + (px - f.body.x) * 2f
    var dvy = vy + (py - f.body.y) * 2f
    val s = length(dvx, dvy)
    val v = f.lim.maxSpeed
    if (s > v) { dvx *= v / s; dvy *= v / s }
    Motion.steerToVelocity(f.body, f.lim, dvx, dvy, DT)
    Motion.turnToward(f.body, f.lim, face, DT)
}

internal fun VanillaSim.fillFighterFoes() {
    fighterFoeN[0] = 0; fighterFoeN[1] = 0
    for (a in agents) {
        val o = a.owner
        if (o != 0 && o != 1 || !alive(a)) continue
        fighterFoes[o][fighterFoeN[o]++] = a.index
    }
}
