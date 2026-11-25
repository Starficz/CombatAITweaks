package org.starficz.combataitweaks.sim.vanilla

import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.VanillaSim.Agent
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.motion.*
import org.starficz.combataitweaks.sim.weapons.TurretRate

// The inputs vanilla's vent, shield and phase AIs share: the threat evaluator (obf combat/ai/_c57.java, RC7) and the
// incoming-ordnance assessor's scans (combat/ai/C.java), on the sim's state. Translation of obfuscated code
// (docs/vanilla-ai/shields.md §1.2-1.4); no game code is copied.

/**
 * Per-ship state of the vent, shield and phase modules ([VentShields.kt]); one per agent, made on first use
 * ([vsOf]), sized by the agent count. Arrays by enemy agent index hold the threat evaluator's entries.
 */
internal class VsState(n: Int) {
    // the threat evaluator (_c57), refreshed every 0.25-0.5 s
    var nextThreat = 0f
    /** Per enemy: threat weight of its weapons aimed at this ship (an entry is listed when > 0). */
    val w = FloatArray(n)
    /** Per enemy: weight of its weapons in reach, aimed or not (the entry's "return"). */
    val inReach = FloatArray(n)
    /** Per enemy: its biggest per-shot hit on this ship ([maxShotOn]'s rule, _c57.java:720-733). */
    val hit = FloatArray(n)
    /** Per enemy: its reach (max weapon range with fade, at least 300; the entry's class()). */
    val reach = FloatArray(n)
    /** Per enemy: the soonest arrival of a poorly guided missile from it (1000: none). */
    val mEta = FloatArray(n)
    /** Per enemy: passive (only missiles that don't count as active threats). */
    val passive = BooleanArray(n)
    val listed = BooleanArray(n)
    /** Per enemy: an entry was computed this evaluation (within 10,000; the evaluator's ÓO0000 map, listed or not). */
    val computed = BooleanArray(n)
    /** Per fighter (fighter list index): its entry this evaluation (computed: within 3,000), weight and passive. */
    var fComputed = BooleanArray(0)
    var fw = FloatArray(0)
    var fPassive = BooleanArray(0)
    /** Per fighter: its entry's reach (the entry's class(), as [reach]). */
    var fReach = FloatArray(0)
    /** The hostile DEM drones' entries this evaluation ([demEntry]): their summed weight, and whether one is active. */
    var demW = 0f
    var demActive = false
    /**
     * The heaviest listed entry, fighters included (_c57.Ò00000(), _c57.java:277-288, RC7): a target code (agent index,
     * -2 - fighter index), -1 none. [primary] stays the heaviest ship entry for the readers that take a ship.
     */
    var primaryCode = -1
    /** [threatWeapons]' sums for the entry being built. */
    internal val acc = ThreatAcc()
    /** Σ weight (_c57's Ö00000), and the size / local-strength norm (ÔO0000). */
    var total = 0f
    var norm = 1f
    /** Every listed entry passive: true with none (Ö00000(), the omni AI's); false with none (Ó00000, the front's). */
    var allPassiveA = true
    var allPassiveB = false
    /** The listed ship entry with the highest weight (agent index, -1: none); with fighters: [primaryCode]. */
    var primary = -1

    // C.java's scans: damage per second by DamageKind ordinal, and EMP per second (index 5)
    val dps = FloatArray(6)
    var scanEta = 1000f
    /** The longest burst left of a firing fires_one_burst weapon in the last weapon scan (C.java:931-934). */
    var oneBurst = 0f
    /** Debug (decision log): the last fortress estimate's projectile and missile part. */
    var dbgProj = 0f
    /** [VanillaSim.missilesInbound]'s buffer. */
    val inbound = FloatArray(5 * 48)
    /** Captured KEEP_SHIELDS_ON / OK_TO_CANCEL_SYSTEM_USE_TO_VENT, until (-1: not set). */
    var keepShieldsUntil = -2f
    var okCancelUntil = -2f

    // the ship's own eval (BasicShipAI's C, 360°, every 0.05-0.1 s): what the behaviour and vent modules read
    var nextEval = 0f
    var evalTime = -1f
    var evalBig = false
    var evalHullDps = 0f
    var evalArmorDps = 0f
    var evalShieldFlux = 0f
    /** HAS_INCOMING_DAMAGE: a qualifying projectile or missile is inbound (the 360 deg scan); the last scan's. */
    var hasIncoming = false
    var scanAny = false

    // the shield AI's eval (C with the strict danger test): drop wanted, dangerous volume in the arc, min ETA
    var nextDropEval = 0f
    var drop = false
    var bigInArc = false
    var minEta = 1000f
    /** The shield eval's hasIncoming: its arc scan's when it got there, else the 360 deg one's. */
    var hasIncomingShield = false
    /** The omni aim point this step (world angle, NaN: none). */
    var desired = Float.NaN
    var omniAimed = false

    // shield AI state
    var fluxHoldT = 0f
    var onT = 0f
    var frontFluxT = 3f
    var offAt = -99f
    /** The AI's own shield command (on: IN/ACTIVE); the shield may still be down for other reasons. */
    var aiOn = false
    var aiOnInit = false
    /** Omni shield facing relative to the hull (NaN: from the snapshot), seconds without an aim point. */
    var rel = Float.NaN
    var noAimFor = 0f
    /**
     * Missile collision avoidance ([missileAvoidScan]): avoiding missiles since the last check, and the missile cones
     * its evasion heading keeps out of (centre, width pairs; [avoidN] of them).
     */
    var avoidMissiles = false
    var avoidN = 0
    var avoidCones = FloatArray(32)

    /** The shield AIs' missileDir with its hold ([shieldMissileDir], VentShields.kt); made on first use. */
    var missileScan: MissileDirScan? = null

    // vent module
    var highLimit = -1f

    // phase AI (null.java)
    var phaseNext = 0f
    var sinceToggle = 1f
    var sinceAttack = 100f
    var attackGap = -1f
    var cloakedFor = 0f
    var stayUntil = -1f
    var dumpingUntil = -1f
    var attackRunTimeout = -1f
    /** The phase AI's PHASE_ATTACK_RUN and PHASE_ATTACK_RUN_IN_GOOD_SPOT flags (null.java:479-481, :529-533). */
    var attackRun = false
    var goodSpot = false
    /** IN_CRITICAL_DPS_DANGER until (null.java:359-363: 0.2 s while critical, unset otherwise). */
    var criticalUntil = -1f
}

internal fun VanillaSim.vsOf(a: Agent): VsState = a.vs ?: VsState(agents.size).also { a.vs = it }

/** A deterministic 0..1 roll per ship, time and purpose (the vanilla randoms the sim can't draw). */
internal fun VanillaSim.roll01(a: Agent, time: Float, salt: Int): Float =
    (((a.index * 73856093) xor ((time * 1000f).toInt() * 19349663) xor (salt * 83492791)) and 0xFFFF) / 65535f

/** [g]'s targets as agent indices (Attack.kt's cache), built without the run's id map. */
internal fun VanillaSim.gunTargets(g: VanillaSim.Gun): IntArray = g.targetAgent ?: (g.sharedTargetAgent ?: IntArray(g.targets.size) { t ->
    val id = g.targets[t].target.shipId
    var k = -1
    for (x in agents) if (x.id == id) { k = x.index; break }
    k
}).also { g.targetAgent = it }

/**
 * Whether weapon [k] of [e]'s gun [g] points at [a] (bearing [brg] from [e], within [half] degrees): its barrel's live
 * angle (WeaponAPI.getCurrAngle: the gunnery's turret angle, ship-local, + the shooter's facing [eFacing]).
 */
internal fun weaponPointsAt(g: VanillaSim.Gun, k: Int, eFacing: Float, brg: Float, half: Float): Boolean =
    abs(shortestRotation(normalizeAngle(eFacing + g.volley.angle(k)), brg)) <= half

/** Vanilla's threat weight of a mount size: S1 M2 L4 (_c57.java:611-620). */
private fun sizeWeight(size: Int) = when (size) { 3 -> 4f; 2 -> 2f; else -> 1f }

/**
 * The threat evaluator (_c57.java:449-488, RC7): every 0.25-0.5 s an entry per hostile ship within 10,000 (fighters
 * within 3,000 count in the total and the passive test only), listed when its aimed weight is over 0; a hulk on the line
 * leaves an entry its blast danger only ([threatEntry]).
 */
internal fun VanillaSim.threatEval(a: Agent, time: Float) {
    val vs = vsOf(a)
    if (time < vs.nextThreat) return
    vs.nextThreat = time + 0.45f + 0.30f * roll01(a, time, 1)
    var total = 0f; var any = false; var allPassive = true; var primary = -1; var best = 0f
    // (perf) no dead ship anywhere: [hulkBlocks] can only find the captured hulks
    var hulks = false
    for (e in agents) if (!alive(e) && !e.ship.isFighter) { hulks = true; break }
    val ax = a.body.x; val ay = a.body.y
    for (e in agents) {
        val k = e.index
        vs.listed[k] = false; vs.w[k] = 0f; vs.computed[k] = false
        if (e.owner == a.owner || e.owner !in 0..1 || !alive(e)) continue
        val dx = e.body.x - ax; val dy = e.body.y - ay
        if (abs(dx) > 10001f || abs(dy) > 10001f) continue
        val d = length(dx, dy)
        if (d > 10000f) continue
        vs.computed[k] = true
        threatEntry(a, e, d, vs, time, hulks)
        if (vs.w[k] > 0f) {
            vs.listed[k] = true; any = true; total += vs.w[k]
            if (!vs.passive[k]) allPassive = false
            if (primary < 0 || vs.w[k] > best) { primary = k; best = vs.w[k] }
        }
    }
    // fighters within 3,000 are entries as the ships are (the same map: the total, the all-passive test, the primary)
    var code = primary
    fighterEntries(a, vs, time)
    for (fk in vs.fComputed.indices) {
        if (!vs.fComputed[fk] || vs.fw[fk] <= 0f) continue
        any = true; total += vs.fw[fk]
        if (!vs.fPassive[fk]) allPassive = false
        if (code == -1 || vs.fw[fk] > best) { code = -2 - fk; best = vs.fw[fk] }
    }
    // DEM drones within 3,000: fighter-class ships in the same map (no target code: never the primary)
    vs.demW = 0f; vs.demActive = false
    forEachHostileDem(a) { v -> demEntry(a, vs, v) }
    if (vs.demW > 0f) { any = true; total += vs.demW; if (vs.demActive) allPassive = false }
    vs.total = total; vs.primary = primary; vs.primaryCode = code
    vs.allPassiveA = allPassive; vs.allPassiveB = any && allPassive
    vs.norm = threatNorm(a, vs)
    DecisionLog.out?.let { decisionThreats(a, time, vs) }
}

/** Total threat over its norm (_c57.java:233-235). */
internal fun VsState.threatLevel() = total / max(1e-3f, norm)

/** _c57's highThreat (String()): over half of 2 + bravery (5 for every personality in personalities.csv). */
internal fun VsState.underThreat() = threatLevel() > 3.5f

/**
 * _c57.java:414-447: the own size factor (DEFAULT 1, FIGHTER 0.5, FRIGATE 0.5, DESTROYER 0.75, CRUISER 1.25, CAPITAL 2)
 * x (2 - the enemy share of strength within 1,500, _c57.java:350-411): the others' deployed member strength
 * ([deployedStrength]; the hull's weight without a captured one), enemies x a quarter of their aimed / in-reach ratio,
 * its own side x a quarter; itself its hull's fleet strength x a quarter (the captured member strength; its weight
 * without one). Fighter wings (their fleet points x the share flying) are left out.
 */
private fun VanillaSim.threatNorm(a: Agent, vs: VsState): Float {
    val self = a.info?.strength ?: -1f
    var own = (if (self >= 0f) self else a.weight()) * 0.25f; var foe = 0f
    val ax = a.body.x; val ay = a.body.y
    for (e in agents) {
        if (e === a || !alive(e) || e.owner !in 0..1) continue
        val dx = e.body.x - ax; val dy = e.body.y - ay
        if (abs(dx) > 1501f || abs(dy) > 1501f || length(dx, dy) > 1500f) continue
        if (e.owner == a.owner) own += deployedStrength(e) * 0.25f
        else {
            val r = if (vs.inReach[e.index] > 0f) vs.w[e.index] / vs.inReach[e.index] else 0f
            foe += deployedStrength(e) * 0.25f * r
        }
    }
    val share = if (foe + own > 0f) foe / (foe + own) else 0f
    val size = when (a.ship.hullClass) {
        HullClass.FIGHTER -> 0.5f; HullClass.FRIGATE -> 0.5f; HullClass.DESTROYER -> 0.75f
        HullClass.CRUISER -> 1.25f; HullClass.CAPITAL -> 2f; HullClass.OTHER -> 1f
    }
    return (2f - share.coerceIn(0f, 1f)) * size
}

/**
 * One entry (_c57.java:518-848): explosion danger of a dying ship close by, nothing more while it is down for over 7 s;
 * its damage system in range; each weapon in reach ((range + its projectile's fade) x 1.05, beams range x 1; a front shield adds twice the closing speed
 * over the range) weighs S1 M2 L4 (+4 (ord - 1) STRIKE, x 0.25 non-STRIKE missiles), counted when its mount can cover
 * this ship and its barrel points here (slack 10, front shields 30, +20 phased, + turn rates x max(0, 2 - flight time)),
 * x 0.25 when not firing; a non-missile, an ammo-heavy missile within 2,000 or one arriving within 1 s makes the entry
 * active. Beams a free shield could dissipate weigh 80 % less.
 */
private fun VanillaSim.threatEntry(a: Agent, e: Agent, d: Float, vs: VsState, time: Float, hulks: Boolean) {
    val k = e.index
    var w = 0f; var ret = 0f; var hitS = 0f; var reach = 0f; var mEta = 1000f; var passive = true
    val aR = a.ship.collisionRadius; val eR = e.ship.collisionRadius
    val radii = aR + eR
    val st = e.stepper
    // a dying ship close by can explode on it (var10: twice its own eval's armor DPS + shield flux)
    val eHp = st?.hull ?: Float.MAX_VALUE
    val eEval = e.vs?.let { (it.evalArmorDps + it.evalShieldFlux) * 2f } ?: 0f
    val explR = if (e.ship.explosionRadius > 0f) e.ship.explosionRadius else eR + min(200f, eR)
    if (eHp <= 300f + 250f * (e.ord() - 1) + eEval && d < aR + explR + 100f) { w = 4f * (e.ord() - 1); passive = false }
    val eDown = max(e.overloadLeft(), e.ventLeft())
    val g = gunFor(e)
    if (eDown > 7f || g == null) {
        vs.w[k] = w; vs.inReach[k] = w; vs.hit[k] = if (g == null) 0f else 100f; vs.reach[k] = 300f
        vs.mEta[k] = 1000f; vs.passive[k] = if (eDown > 7f) false else passive
        return
    }
    // a hulk on the line between them leaves only the blast danger (_c57.java:580: the hulk check, OO0O.super(..., true))
    if (if (hulks) hulkBlocks(e, a.index, e.body.x, e.body.y, a.body.x, a.body.y, a.body.x, a.body.y, a.ship.collisionRadius)
        else capturedHulkBlocks(e.body.x, e.body.y, a.body.x, a.body.y, a.body.x, a.body.y, a.ship.collisionRadius)) {
        vs.w[k] = w; vs.inReach[k] = w; vs.hit[k] = 0f; vs.reach[k] = 300f; vs.mEta[k] = 1000f; vs.passive[k] = passive
        return
    }
    val front = a.def?.shield == ShieldKind.FRONT
    val closing = closing(e, a)
    val acc = vs.acc
    acc.w = w; acc.ret = 0f; acc.reach = 0f; acc.passive = passive
    sysThreat(a, e, d, front, time)?.let { amt -> acc.w += amt; acc.ret += amt; acc.passive = false; acc.reach = max(acc.reach, sysThreatRange(e) + eR) }
    threatWeapons(a, g, e.body, eR, e.ship.maxTurnRate, e.phased, false, false, d, closing, time)
    vs.w[k] = acc.w; vs.inReach[k] = acc.ret; vs.hit[k] = acc.hit; vs.reach[k] = max(acc.reach, 300f); vs.mEta[k] = acc.mEta
    vs.passive[k] = acc.passive
}

/** [threatWeapons]' running sums: one entry's weight, in-reach weight, hit, reach, poor missiles' ETA, passive. */
internal class ThreatAcc {
    var w = 0f; var ret = 0f; var hit = 0f; var reach = 0f; var mEta = 1000f; var passive = true
}

/**
 * The weapons part of an entry (_c57.java:600-830, RC7), a ship's or a fighter's ([fighter]: range + 150, + 250 vs a
 * front shield; a bomber facing [a] within 45 deg ([bomberAim]) makes an aimed entry active until a BOMB weapon):
 * each weapon in reach ((range + its projectile's fade) x 1.05, beams x 1; a front shield adds twice the closing speed
 * over the range) weighs S1 M2 L4 (+4 (ord - 1) STRIKE, x 0.25 non-STRIKE missiles); it counts when its mount can
 * cover [a] and its barrel points there (slack 10, front shields 30, +20 phased, + turn rates x max(0, 2 - flight
 * time)): x 0.25 when not firing, and firing off [a] (the barrel outside 2 x its angular radius + 10) as not firing
 * x 0.5 (_c57.java:780-786). A non-missile, an ammo-heavy missile within 2,000 or one arriving within 1 s makes the
 * entry active. Beams a free shield could dissipate weigh 80 % less. Sums into [VsState.acc] (w and passive as set).
 */
private fun VanillaSim.threatWeapons(a: Agent, g: VanillaSim.Gun, eb: Body, eR: Float, eTurn: Float, ePhased: Boolean,
                                     fighter: Boolean, bomberAim: Boolean, d: Float, closing: Float, time: Float) {
    val acc = vsOf(a).acc
    val aR = a.ship.collisionRadius
    val radii = aR + eR
    val front = a.def?.shield == ShieldKind.FRONT
    val fExtra = if (fighter) 150f + (if (front) 250f else 0f) else 0f
    // Fast cull: if distance exceeds every weapon's maximum reach, only update acc.reach from precomputed base reach
    val maxKk = 1.05f + if (front && closing > 0f) 2f * closing / g.threatMinNonBeamRange else 0f
    if (d > (g.threatMaxR + fExtra) * maxKk + radii + 1f) {
        if (g.threatHasReach) acc.reach = max(acc.reach, g.threatBaseReach + fExtra)
        acc.hit = 0f; acc.mEta = 1000f
        return
    }
    var w = acc.w; var ret = acc.ret; var hitS = 0f; var reach = acc.reach; var mEta = 1000f; var passive = acc.passive
    var bomber = bomberAim
    val ws = g.shooter.weapons
    val shotStr = shotStrengths(g)
    var brg = Float.NaN
    var angR = Float.NaN
    val bigShield = a.bigShield
    val ownSmall = a.ownSmall
    var beamW = 0f; var beamShield = 0f
    val v = g.volley
    for (q in ws.indices) {
        val wp = ws[q]
        val beam = wp.mode == FireMode.BEAM || wp.mode == FireMode.BURST_BEAM
        val missile = wp.missile != null
        val poor = missile && (wp.noAim || wp.aimHint == 1)
        // its reach: range (+ a fighter's 150 / 400) + the projectile's fade (not beams, not poorly guided missiles)
        val r = wp.range + fExtra + if (!beam && !poor && wp.fadeRange > 0f) wp.fadeRange else 0f
        if (!poor && !wp.bomb) reach = max(reach, r)
        var kk = if (beam) 1f else 1.05f
        if (front && !beam && closing > 0f) kk += 2f * closing / max(1f, wp.range)
        // (perf) out of reach first: the rest is only read past this test
        if (d > r * kk + radii) continue
        var sw = sizeWeight(wp.size)
        val strikeLike = wp.strike || wp.dangerous
        if (strikeLike) sw += 4f * (a.ord() - 1)
        if (missile && !strikeLike) sw *= 0.25f
        ret += sw
        val ammo = v.ammoLeft(q)
        if (ammo == 0 && wp.ammoPerSecond <= 0f) continue
        hitS = max(hitS, shotStr[q])
        if (v.isDisabled(q, time)) continue
        val speed = if (missile) wp.missile!!.maxSpeed else wp.speed
        if (poor && speed > 0f) mEta = min(mEta, max(0f, (d - eR) / max(1f, speed + closing) + v.cooldownLeft(q)))
        if (ownSmall && !((!missile || wp.antiFighter) && (!strikeLike || (a.ship.hullClass != HullClass.FIGHTER && wp.vsFrigates)))) continue
        var slack = if (front) 30f else 10f
        if (ePhased) slack += 20f
        if (speed > 0f) {
            val f = max(0f, 2f - d / speed)
            // the aim tracker's current rate (D.java:643: the idle 5x while not cycling, TurretRate)
            if (!wp.hardpoint && wp.arc > 10f) slack += TurretRate.now(wp.turnRate, wp.idleTurnRate, v.cycling(q)) * f
            slack += abs(eTurn) * f
        }
        if (brg.isNaN()) {
            brg = angleOf(a.body.x - eb.x, a.body.y - eb.y)
            angR = Math.toDegrees((aR / max(1f, d)).toDouble()).toFloat()
        }
        val slotOk = !bigShield || wp.noAim ||
            abs(shortestRotation(normalizeAngle(eb.facing + wp.slotAngle), brg)) <= (wp.arc + 15f + slack) / 2f
        if (!slotOk) continue
        if (!wp.noAim && !weaponPointsAt(g, q, eb.facing, brg, (20f + angR + slack) / 2f)) continue
        // firing, but its barrel off this ship: half, then as not firing (_c57.java:780-790)
        var firing = v.cycling(q)
        if (firing && !wp.noAim && !wp.hint(WeaponHint.GUIDED_POOR) && !weaponPointsAt(g, q, eb.facing, brg, (angR * 2f + 10f) / 2f)) {
            firing = false; sw *= 0.5f
        }
        if (!firing) sw *= 0.25f
        w += sw
        val flight = (d - eR) / max(1f, speed + closing)
        val heavyMissile = missile && !wp.bomb && wp.maxAmmo >= wp.size * 10 && r * kk <= 2000f
        if (wp.bomb) bomber = false
        if ((!missile && !wp.bomb) || heavyMissile || bomber || flight < 1f) passive = false
        if (beam) { beamW += sw; beamShield += wp.damage * inputs.rules.shieldMult[wp.kind.ordinal] }
    }
    val ad = a.def; val ast = a.stepper
    if (ad != null && ast != null && ad.shield != ShieldKind.NONE && !a.down() && a.flux() < 0.5f &&
        (ad.dissipation - ad.upkeep) * ad.fluxPerDamage > beamShield) w -= beamW * 0.8f
    acc.w = w; acc.ret = ret; acc.hit = hitS; acc.reach = reach; acc.mEta = mEta; acc.passive = passive
}

/**
 * [e]'s system as a threat to [a] at [d] (_c57.java:584-598): cooling down under 3 s (or on), its threatAmount over 0,
 * [a] within its threat range + radii (+400 vs a front shield) and its threat arc; returns the amount, null when not.
 * Older snapshots (amount unknown): a captured damage system counts 1 in its range and arc.
 */
private fun VanillaSim.sysThreat(a: Agent, e: Agent, d: Float, front: Boolean, time: Float): Float? {
    val g = gunFor(e)
    val sth = g?.shooter?.systemThreat
    // a damage system captured only as the shooter's systemThreat (drone strike: no ship.system) is ready by its gun's clock
    if (e.ship.system == null) { if (sth == null || g.sysNext - time >= 3f) return null }
    else if (e.sysReadyAt - time >= 3f && time >= e.sysActiveUntil) return null
    val info = e.info
    val amount: Float; val arc: Float; val angle: Float
    if (info != null && info.sysThreatAmount >= 0f) {
        amount = info.sysThreatAmount; arc = info.sysThreatArc; angle = info.sysThreatAngle
    } else {
        if (sth == null) return null
        amount = 1f; arc = sth.arc; angle = sth.angle
    }
    if (amount <= 0f) return null
    val radii = a.ship.collisionRadius + e.ship.collisionRadius
    if (d >= sysThreatRange(e) + radii + (if (front) 400f else 0f)) return null
    if (arc < 360f && abs(shortestRotation(normalizeAngle(e.body.facing + angle), angleOf(a.body.x - e.body.x, a.body.y - e.body.y))) > arc / 2f) return null
    return amount
}

private fun VanillaSim.sysThreatRange(e: Agent): Float {
    val info = e.info
    return if (info != null && info.sysThreatAmount >= 0f) info.sysThreatRange else gunFor(e)?.shooter?.systemThreat?.range ?: 0f
}

/** [shotStrength] of each of [g]'s weapons (cached on the gun: it depends on the weapon and the rules only). */
internal fun VanillaSim.shotStrengths(g: VanillaSim.Gun): FloatArray =
    g.shotStr ?: FloatArray(g.shooter.weapons.size) { shotStrength(g.shooter.weapons[it]) }.also { g.shotStr = it }

/**
 * A weapon's threat hit strength (_c57.java:622-626, :720-733): damage per shot x its armor mult (beams: their DPS),
 * bursts over 1 s (not kinetic) as the burst's DPS x min(duration, 5), plus a quarter of its EMP.
 */
internal fun VanillaSim.shotStrength(w: SimWeapon): Float {
    val beam = w.mode == FireMode.BEAM || w.mode == FireMode.BURST_BEAM
    var s = if (beam) w.sustainedDps else w.damage * inputs.rules.armorMult[w.kind.ordinal]
    val burstDur = if (w.mode == FireMode.BURST_BEAM) w.burstDuration else (w.burstSize - 1) * w.burstDelay
    if (burstDur > 1f && burstDur < 20f && w.kind != DamageKind.KINETIC) {
        val burstDmg = if (w.mode == FireMode.BURST_BEAM) w.damage * burstDur else w.damage * w.burstSize
        s = max(s, burstDmg / burstDur * min(burstDur, 5f))
    }
    return s + 0.25f * w.emp
}

/**
 * Hostile fighters within 3,000: each an entry in [a]'s evaluator as a ship is ([fighterEntry]) into
 * [VsState.fComputed] / [VsState.fw] / [VsState.fPassive] / [VsState.fReach].
 */
private fun VanillaSim.fighterEntries(a: Agent, vs: VsState, time: Float) {
    val fs = fighterList
    if (vs.fComputed.size != fs.size) {
        vs.fComputed = BooleanArray(fs.size); vs.fw = FloatArray(fs.size); vs.fPassive = BooleanArray(fs.size); vs.fReach = FloatArray(fs.size)
    }
    val ax = a.body.x; val ay = a.body.y
    for (fk in fs.indices) {
        vs.fComputed[fk] = false; vs.fw[fk] = 0f
        val f = fs[fk]
        if (f.dead || f.ship.owner == a.owner || f.ship.owner !in 0..1) continue
        val dx = ax - f.body.x; val dy = ay - f.body.y
        if (abs(dx) > 3001f || abs(dy) > 3001f || length(dx, dy) > 3000f) continue
        val w = fighterEntry(a, fk, time)
        vs.fComputed[fk] = true; vs.fw[fk] = abs(w); vs.fPassive[fk] = w >= 0f; vs.fReach[fk] = max(vs.acc.reach, 300f)
    }
}

/**
 * A hostile DEM's drone ([v]) in [a]'s threat evaluator, added to [VsState.demW] / [VsState.demActive]. From its
 * TURN_TO_TARGET on, a DEM flies a `dem_drone` (DEMScript.java:262-289, RC7): a fighter-class ship (_c57.java:462-464:
 * listed within 3,000) with two 360-degree turrets, its targeting laser and its payload, the payload beam's range
 * raised by the laser's range bonus. Each weapon whose reach (range + 150, + 250 vs a front shield; beams x 1) covers
 * [a] weighs its size; its turrets' aim (360 deg arcs, a fighter's turn rates over twice the 20 deg + slack it needs)
 * points at [a]; not firing x 0.25, firing off [a] (beyond 2 x its angular radius + 10 of the drone's facing) x 0.5 then
 * as not firing (_c57.java:600-830); an energy weapon makes the entry active. A free shield's dissipation over its beam
 * damage takes 80 % off (as [threatWeapons]). The laser fires in SIGNAL, the payload in FIRE.
 * Each weighs its mount size (small 1, medium 2, large 4) + 4 x ([a]'s hull size - 1) with a STRIKE or DANGEROUS hint
 * (_c57.java:608-630), from the captured specs ([DemInfo.laserSize] etc.); older snapshots (size unknown): a small
 * laser, a medium payload, no hint.
 */
internal fun VanillaSim.demEntry(a: Agent, vs: VsState, v: org.starficz.combataitweaks.sim.weapons.MissileSim.DemView) {
    val dx = a.body.x - v.x; val dy = a.body.y - v.y
    val d = length(dx, dy)
    if (d > 3000f) return
    val extra = 150f + if (a.def?.shield == ShieldKind.FRONT) 250f else 0f
    val radii = a.ship.collisionRadius + DEM_DRONE_RADIUS
    val angR = Math.toDegrees((a.ship.collisionRadius / max(1f, d)).toDouble()).toFloat()
    val onA = abs(shortestRotation(v.facing, angleOf(dx, dy))) <= (angR * 2f + 10f) / 2f
    var w = 0f; var beamShield = 0f
    fun weapon(range: Float, mount: Int, strike: Boolean, firing: Boolean, damage: Float) {
        if (d > range + extra + radii) return
        val size = demMountWeight(mount) + if (strike) 4f * (a.ord() - 1) else 0f
        w += size * (if (!firing) 0.25f else if (onA) 1f else 0.125f)
        beamShield += damage * inputs.rules.shieldMult[DamageKind.ENERGY.ordinal]
    }
    weapon(v.laserRange, if (v.laserSize > 0) v.laserSize else 1, v.laserStrike, v.state == DemState.SIGNAL, 0f)
    if (v.payloadRange < Float.MAX_VALUE)
        weapon(v.payloadRange, if (v.payloadSize > 0) v.payloadSize else 2, v.payloadStrike, v.state == DemState.FIRE, v.payloadDamage)
    if (w <= 0f) return
    val ad = a.def
    if (ad != null && a.stepper != null && ad.shield != ShieldKind.NONE && !a.down() && a.flux() < 0.5f &&
        (ad.dissipation - ad.upkeep) * ad.fluxPerDamage > beamShield) w *= 0.2f
    vs.demW += w; vs.demActive = true
}

/** A threat entry's weapon weight by mount size (_c57.java:608-617, RC7): small 1, medium 2, large 4. */
internal fun demMountWeight(mount: Int): Float = when (mount) { 3 -> 4f; 2 -> 2f; else -> 1f }

/** The `dem_drone` hull's collision radius (data/hulls/dem_drone.ship). */
private const val DEM_DRONE_RADIUS = 2f

/**
 * Fighter [fk]'s entry in [a]'s threat evaluator, by the ships' rule ([threatWeapons] with a fighter's reach and a
 * bomber's facing; no blast danger, _c57.java:536): its weight, negative when active. Also the threat its maneuvers
 * read when they fight that fighter (_c57.Õ00000(Ship), RC7).
 */
internal fun VanillaSim.fighterEntry(a: Agent, fk: Int, time: Float): Float {
    val f = fighterList[fk]
    val g = gunByFighterShip[fk] ?: return 0f
    val d = length(a.body.x - f.body.x, a.body.y - f.body.y)
    val acc = vsOf(a).acc
    acc.w = 0f; acc.ret = 0f; acc.reach = 0f; acc.passive = true
    // a bomber facing it within 45 deg (_c57.java:546-552)
    val bomberAim = f.wing?.bomber == true &&
        abs(shortestRotation(f.body.facing, angleOf(a.body.x - f.body.x, a.body.y - f.body.y))) <= 22.5f
    threatWeapons(a, g, f.body, f.ship.collisionRadius, f.ship.maxTurnRate, false, true, bomberAim, d, closingOn(f.body, a), time)
    return if (acc.passive) acc.w else -acc.w
}

/**
 * Fighter [fk]'s reach in [a]'s threat evaluator (the entry's class(), _c57.java:683-716, RC7): its longest weapon's
 * range + 150 (+250 vs a front shield) + the projectile's fade (not beams, poorly guided missiles or bombs), at least
 * 300 as for ships ([threatEntry]).
 */
internal fun VanillaSim.fighterReach(a: Agent, fk: Int): Float {
    val ws = gunByFighterShip[fk]?.shooter?.weapons ?: return 300f
    val extra = 150f + if (a.def?.shield == ShieldKind.FRONT) 250f else 0f
    var reach = 0f
    for (wp in ws) {
        val beam = wp.mode == FireMode.BEAM || wp.mode == FireMode.BURST_BEAM
        val poor = wp.missile != null && (wp.noAim || wp.aimHint == 1)
        if (poor || wp.bomb) continue
        reach = max(reach, wp.range + extra + if (!beam && wp.fadeRange > 0f) wp.fadeRange else 0f)
    }
    return max(reach, 300f)
}

/**
 * Fighter [fk]'s biggest hit on [a] (its threat entry's Ó00000, _c57.java:617-626, :684-734, RC7): the [shotStrength]
 * of its weapons with ammo whose reach covers [a]: (range + 150, + 250 vs a front shield, + the projectile's fade but
 * not for beams or poorly guided missiles) x 1.05 (beams 1; a front shield + twice the closing speed over the range),
 * + radii.
 */
internal fun VanillaSim.fighterHit(a: Agent, fk: Int): Float {
    val f = fighterList[fk]
    val g = gunByFighterShip[fk] ?: return 0f
    val d = length(a.body.x - f.body.x, a.body.y - f.body.y)
    val radii = a.ship.collisionRadius + f.ship.collisionRadius
    val front = a.def?.shield == ShieldKind.FRONT
    val closing = if (front) closingOn(f.body, a) else 0f
    val ws = g.shooter.weapons
    val str = shotStrengths(g)
    var hit = 0f
    for (q in ws.indices) {
        val wp = ws[q]
        val beam = wp.mode == FireMode.BEAM || wp.mode == FireMode.BURST_BEAM
        val poor = wp.missile != null && (wp.noAim || wp.aimHint == 1)
        var r = wp.range + 150f + (if (front) 250f else 0f)
        if (!beam && !poor && wp.fadeRange > 0f) r += wp.fadeRange
        var kk = if (beam) 1f else 1.05f
        if (!beam && front && closing > 0f) kk += 2f * closing / max(1f, wp.range)
        if (d > r * kk + radii) continue
        if (g.volley.ammoLeft(q) == 0 && wp.ammoPerSecond <= 0f) continue
        hit = max(hit, str[q])
    }
    return hit
}

/** Closing speed of [b] on [a] (positive: approaching). */
private fun closingOn(b: Body, a: Agent): Float {
    val dx = a.body.x - b.x; val dy = a.body.y - b.y
    val d = max(1e-3f, length(dx, dy))
    return ((b.vx - a.body.vx) * dx + (b.vy - a.body.vy) * dy) / d
}

/** C.java's armor reduction (B.computeDamageMultiplier): hit / (hit + armor), at least 15 %. */
internal fun armorReduction(hit: Float, armor: Float): Float = 1f - min(armor / max(1e-3f, armor + hit), 0.85f)

/**
 * C.java's weapon scan (C.java:706-947, RC7): hostile ships and fighters within [range], not down longer than [look], their
 * weapons (firing ones, or all when [assumeFiring]; missiles only with [missiles]) in range (+150 non-beam) + radii
 * that point at [a] and lie in the [arc] around [facing] seen from [a]: their sustained DPS by damage type into
 * [VsState.dps] (in [burst] mode a shot's damage over min(refire, [look]), x the share of [look] left after the
 * flight for a weapon assumed to fire), EMP per second at index 5; the soonest hit into [VsState.scanEta].
 */
internal fun VanillaSim.weaponScan(a: Agent, vs: VsState, time: Float, facing: Float, arc: Float, range: Float, look: Float,
                                   assumeFiring: Boolean, burst: Boolean, missiles: Boolean) {
    val ax = a.body.x; val ay = a.body.y; val aOwn = a.owner; val aR = a.ship.collisionRadius
    for (e in agents) {
        if (e.owner == aOwn || e.owner !in 0..1 || !alive(e)) continue
        val g = gunFor(e) ?: continue
        val eR = e.ship.collisionRadius
        val maxD = min(range, g.maxScanReach + aR + eR + 1f)
        val dx = ax - e.body.x; val dy = ay - e.body.y
        if (abs(dx) > maxD || abs(dy) > maxD) continue
        val d2 = dx * dx + dy * dy
        if (d2 > maxD * maxD) continue
        val eDown = max(e.overloadLeft(), e.ventLeft())
        if (eDown > look) continue
        val d = kotlin.math.sqrt(d2)
        if (d > range || d > g.maxScanReach + aR + eR + 1f) continue
        val brg = angleOf(dx, dy)
        if (arc < 360f && abs(shortestRotation(facing, normalizeAngle(brg + 180f))) > (arc + 2f * angDeg(a, d) + e.ship.maxTurnRate * look) / 2f) continue
        scanWeapons(a, g, eR, eDown, e.ship.maxTurnRate, e.body.facing,
            d, brg, vs, time, look, assumeFiring, burst, missiles)
    }
    // fighters too: vanilla's scan walks every Ship object not a hulk and not its own side (C.java:726-735, RC7)
    val fs = fighterList
    for (fk in fs.indices) {
        val f = fs[fk]
        if (f.dead || f.ship.owner == aOwn || f.ship.owner !in 0..1) continue
        val g = gunByFighterShip[fk] ?: continue
        val fR = f.ship.collisionRadius
        val maxD = min(range, g.maxScanReach + aR + fR + 1f)
        val dx = ax - f.body.x; val dy = ay - f.body.y
        if (abs(dx) > maxD || abs(dy) > maxD) continue
        val d2 = dx * dx + dy * dy
        if (d2 > maxD * maxD) continue
        val d = kotlin.math.sqrt(d2)
        if (d > range || d > g.maxScanReach + aR + fR + 1f) continue
        val brg = angleOf(dx, dy)
        if (arc < 360f && abs(shortestRotation(facing, normalizeAngle(brg + 180f))) > (arc + 2f * angDeg(a, d) + f.ship.maxTurnRate * look) / 2f) continue
        scanWeapons(a, g, fR, 0f, f.ship.maxTurnRate, f.body.facing, d, brg, vs, time, look, assumeFiring, burst, missiles)
    }
}

private fun angDeg(a: Agent, d: Float) = Math.toDegrees((a.ship.collisionRadius / max(1f, d)).toDouble()).toFloat()

/** One shooter's weapons for [weaponScan]: its radius [eR], seconds down [eDown], turn rate [eTurn] and facing [eFacing]. */
private fun VanillaSim.scanWeapons(a: Agent, g: VanillaSim.Gun, eR: Float, eDown: Float, eTurn: Float, eFacing: Float,
                                   d: Float, brg: Float, vs: VsState,
                                   time: Float, look: Float, assumeFiring: Boolean, burst: Boolean, missiles: Boolean) {
    val ws = g.shooter.weapons
    val v = g.volley
    val radii = a.ship.collisionRadius + eR
    var angD = Float.NaN
    for (q in ws.indices) {
        val wp = ws[q]
        val firing = v.cycling(q)
        if (!firing && !assumeFiring) continue
        if (wp.missile != null && !missiles) continue
        if (!missiles && wp.bomb && (wp.strike || wp.dangerous)) continue
        val beam = wp.mode == FireMode.BEAM || wp.mode == FireMode.BURST_BEAM
        if (d > wp.range + (if (beam) 0f else 150f) + radii) continue
        if (v.ammoLeft(q) == 0 && wp.ammoPerSecond <= 0f) continue
        if (v.isDisabled(q, time)) continue
        var speed = if (wp.missile != null) wp.missile.maxSpeed * 0.75f else wp.speed
        if (speed <= 0f) speed = 1e4f
        val flight = d / speed
        var share = 1f; var t = look
        if (look > 0f && !firing) { share = max(0f, 1f - flight / look); t = max(0f, look - flight) }
        val poor = wp.missile != null && (wp.noAim || wp.aimHint == 1)
        if (!poor) {
            if (angD.isNaN()) angD = 2f * angDeg(a, d)
            val turn = 0.5f * (eTurn * t + wp.turnRate * t)
            if (!weaponPointsAt(g, q, eFacing, brg, (angD + turn) / 2f)) continue
            if (abs(shortestRotation(normalizeAngle(eFacing + wp.slotAngle), brg)) > (wp.arc + angD + eTurn * t) / 2f) continue
        }
        val cdLeft = v.cooldownLeft(q)
        val since = wp.cooldown - cdLeft
        if (cdLeft > t && since > flight * 1.25f) continue
        val hitIn = when {
            since > flight -> flight + max(eDown, cdLeft)
            poor -> max(0f, flight - since)
            firing -> 0f
            cdLeft < flight -> flight - cdLeft
            else -> flight + eDown
        }
        if (beam) vs.scanEta = 0f else vs.scanEta = min(vs.scanEta, hitIn)
        var dps = wp.sustainedDps
        var emp = if (wp.damage > 0f) wp.emp * wp.sustainedDps / wp.damage else 0f
        if (burst) dps = scanBurstDps(wp, look)
        // the share scales only a DPS above one shot's damage (a beam's derived damagePerShot is 0: C.java:897-900)
        if (dps * share > (if (beam) 0f else wp.damage)) { dps *= share; emp *= share }
        vs.dps[wp.kind.ordinal] += dps
        vs.dps[5] += emp
        if (wp.firesOneBurst && firing) vs.oneBurst = max(vs.oneBurst, burstLeft(g, q))
    }
}

/**
 * C.java's projectile and missile scan (C.java:420-684, RC7) for reader [who] ([SCAN_OWN] ...): every projectile and
 * missile on the field within [range] ([incomingScan]), from within the [arc] around [facing], due within [maxEta].
 * Returns their summed armor damage weighted by proximity; their damage per second goes into [VsState.dps], the
 * soonest ETA into [VsState.scanEta], HAS_INCOMING_DAMAGE into [VsState.scanAny]. A reader set in
 * [ShotScanMode.legacy] runs the older [projScanQueued] (the hits queued on the ship and its inbound missiles).
 */
internal fun VanillaSim.projScan(a: Agent, vs: VsState, incoming: PriorityQueue<Hit>?, time: Float, facing: Float,
                                 arc: Float, maxEta: Float, who: Int, range: Float = 2500f): Float =
    if (ShotScanMode.legacy and who != 0) projScanQueued(a, vs, incoming, time, facing, arc, maxEta)
    else incomingScan(a, vs, time, facing, arc, range, maxEta)

/**
 * The sim's older stand-in for C.java's scan (before the field's shots, [incomingScan]): the hits queued for [a]
 * ([incoming]; guided missiles still flying are not in it): non-beam hits that are missiles or big for the hull (armor
 * damage over 25 % of the hull or 5 % of the max), from within the [arc] around [facing], due within [maxEta]. Returns
 * their armor damage weighted by proximity (1 - min(1, eta / 5), eta at least 1); adds damage / max(eta, 1 kinetic,
 * 3 others) to [VsState.dps]; the soonest into [VsState.scanEta]. [VsState.scanAny]: any counted (or a guided missile
 * due). Kept for the per-reader A/B ([ShotScanMode]).
 */
private fun VanillaSim.projScanQueued(a: Agent, vs: VsState, incoming: PriorityQueue<Hit>?, time: Float, facing: Float,
                                      arc: Float, maxEta: Float): Float {
    var total = 0f
    var any = false
    val st = a.stepper ?: return 0f
    val maxHull = a.def?.maxHull ?: st.hull
    if (incoming != null) for (h in incoming) {
        if (h.delivery == Delivery.BEAM) continue
        val am = inputs.rules.armorMult[h.kind.ordinal]
        if (h.delivery != Delivery.MISSILE && h.damage * am <= 0.25f * st.hull && h.damage * am <= 0.05f * maxHull) continue
        val eta = max(0f, h.time - time)
        val add = projHit(a, vs, h.damage, h.kind, eta, h.fromX, h.fromY, facing, arc, maxEta)
        if (add >= 0f) { any = true; total += add }
    }
    // guided missiles still flying at it (their hits aren't queued yet)
    val buf = vs.inbound
    val n = min(missilesInbound(a, maxEta, buf), buf.size / 5)
    for (k in 0 until n) {
        val o = k * 5
        val add = projHit(a, vs, buf[o], DamageKind.entries[buf[o + 1].toInt()], buf[o + 2], buf[o + 3], buf[o + 4],
            facing, arc, maxEta)
        if (add >= 0f) { any = true; total += add }
    }
    vs.scanAny = any
    return total
}

/**
 * One inbound hit for [projScan] (C.java:557-680): -1 when outside the arc or later than [maxEta]; else its armor
 * damage weighted by proximity after the armor toward it (vanilla's armor evaluator over 30 deg, [armorToward]), and its
 * damage / max(eta, 1 kinetic, 3 others) into [VsState.dps].
 */
private fun VanillaSim.projHit(a: Agent, vs: VsState, damage: Float, kind: DamageKind, eta: Float, fx: Float, fy: Float,
                               facing: Float, arc: Float, maxEta: Float): Float {
    val brg = angleOf(fx - a.body.x, fy - a.body.y)
    if (arc < 360f && abs(shortestRotation(facing, brg)) > arc / 2f) return -1f
    if (eta > maxEta) return -1f
    vs.scanEta = min(vs.scanEta, eta)
    val t = max(1f, eta)
    val prox = 1f - min(1f, t / 5f)
    val ad = damage * prox * inputs.rules.armorMult[kind.ordinal]
    val armor = armorToward(a, brg, 30f)
    vs.dps[kind.ordinal] += damage / max(t, if (kind == DamageKind.KINETIC) 1f else 3f)
    return ad * armorReduction(ad, armor)
}

/** [VsState.dps] as armor damage, hull damage and shield flux per second (C.java:195-223). */
internal fun VanillaSim.armorDpsOf(a: Agent, vs: VsState): Float {
    val r = inputs.rules
    var s = 0f
    for (k in 0..4) s += vs.dps[k] * r.armorMult[k]
    return s * (a.def?.armor?.armorDamageTakenMult ?: 1f) + vs.dps[5]
}

internal fun VanillaSim.hullDpsOf(a: Agent, vs: VsState): Float {
    val r = inputs.rules
    var s = 0f
    for (k in 0..4) s += vs.dps[k] * r.hullMult[k]
    return s * (a.def?.armor?.hullDamageTakenMult ?: 1f) + vs.dps[5]
}

internal fun VanillaSim.shieldFluxDpsOf(a: Agent, vs: VsState): Float {
    val d = a.def ?: return 0f
    val r = inputs.rules
    var s = 0f
    for (k in 0..4) s += vs.dps[k] * r.shieldMult[k]
    return s * d.fluxPerDamage * d.shieldDamageTakenMult
}

internal fun VsState.clearScan() { for (k in dps.indices) dps[k] = 0f; scanEta = 1000f; oneBurst = 0f }

/** Seconds left in weapon [k]'s burst (WeaponAPI.getBurstFireTimeRemaining: [Volley.burstLeft]). */
internal fun burstLeft(g: VanillaSim.Gun, k: Int): Float = g.volley.burstLeft(k)

/**
 * Mean armor over [arc] around the world angle [facing] (vanilla's armor evaluator, ship/A.java: [armorArc] on its live
 * grid); no grid: its rating.
 */
internal fun VanillaSim.armorToward(a: Agent, facing: Float, arc: Float): Float {
    val info = a.def?.armor ?: return 0f
    val cells = a.stepper?.armorCells ?: return info.rating
    return armorArc(info, cells, facing - a.body.facing, arc, a)
}

/**
 * The ship's own eval (BasicShipAI's C, C.java:124-157, RC7: 360°, range 2,500, the non-strict danger test, firing
 * non-missile weapons over 1 s), every 0.05-0.1 s: a dangerous volume inbound (armor damage over half the rating or a
 * quarter of the hull), the hull and armor DPS aimed at it, HAS_INCOMING_DAMAGE.
 */
internal fun VanillaSim.ownEval(a: Agent, time: Float, incoming: PriorityQueue<Hit>?) {
    val vs = vsOf(a)
    if (time < vs.nextEval) return
    vs.nextEval = time + 0.25f + 0.10f * roll01(a, time, 2)
    vs.evalTime = time
    val st = a.stepper ?: return
    val rating = a.def?.armor?.rating ?: 0f
    vs.clearScan()
    val big = projScan(a, vs, incoming, time, 0f, 360f, 1e6f, SCAN_OWN)
    vs.hasIncoming = vs.scanAny
    vs.evalBig = big > rating * 0.5f || big > st.hull * 0.25f
    weaponScan(a, vs, time, 0f, 360f, 2500f, 1f, assumeFiring = false, burst = false, missiles = false)
    vs.evalHullDps = hullDpsOf(a, vs)
    vs.evalArmorDps = armorDpsOf(a, vs)
    vs.evalShieldFlux = shieldFluxDpsOf(a, vs)
}
