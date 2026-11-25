package org.starficz.combataitweaks.sim

// Unit tests for the vanilla sim's motion-side rules fixed from the vanilla-vs-vanilla captures (vv2, 2026-11-23):
// pickManeuver's fallback target, the behaviour module's stalled back-off range, the map border's first pick and
// escape heading, the map's push-back at its edges.

import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.vanilla.MV_ESCORT
import org.starficz.combataitweaks.sim.vanilla.MV_MOVE
import org.starficz.combataitweaks.sim.vanilla.autoEscort
import org.starficz.combataitweaks.sim.vanilla.avoids
import org.starficz.combataitweaks.sim.vanilla.avgSpeedIncrease
import org.starficz.combataitweaks.sim.vanilla.cornerCheese
import org.starficz.combataitweaks.sim.vanilla.pickSlot
import org.starficz.combataitweaks.sim.vanilla.slotBlocked
import org.starficz.combataitweaks.sim.vanilla.widestFreeGap
import org.starficz.combataitweaks.sim.vanilla.escortRoute
import org.starficz.combataitweaks.sim.vanilla.escapeHeading
import org.starficz.combataitweaks.sim.vanilla.fallbackTarget
import org.starficz.combataitweaks.sim.vanilla.friendTarget
import org.starficz.combataitweaks.sim.vanilla.clusterFighter
import org.starficz.combataitweaks.sim.vanilla.closing
import org.starficz.combataitweaks.sim.vanilla.tgtOf
import org.starficz.combataitweaks.sim.vanilla.tgt
import org.starficz.combataitweaks.sim.vanilla.missileAvoidScan
import org.starficz.combataitweaks.sim.vanilla.missileEvasionHeading
import org.starficz.combataitweaks.sim.vanilla.pickManeuver
import org.starficz.combataitweaks.sim.vanilla.updateFog
import org.starficz.combataitweaks.sim.vanilla.sampleStats
import org.starficz.combataitweaks.sim.vanilla.stalledBackOff
import org.starficz.combataitweaks.sim.vanilla.fighterMissileHits
import org.starficz.combataitweaks.sim.vanilla.clearScan
import org.starficz.combataitweaks.sim.vanilla.threatEval
import org.starficz.combataitweaks.sim.vanilla.weaponScan
import org.starficz.combataitweaks.sim.vanilla.vsOf
import org.starficz.combataitweaks.sim.vanilla.shieldCovers
import org.starficz.combataitweaks.sim.vanilla.fighterHit
import org.starficz.combataitweaks.sim.vanilla.sizeNum

internal fun vanillaMotionTests() {
    fallbackAnySizeTests()
    stalledReachTests()
    fighterMissileFateTests()
    borderFirstPickTests()
    borderEscapeTests()
    mapPushTests()
    exploreTests()
    missileAvoidTests()
    seenListTests()
    travelDriveTests()
    threatFadeTests()
    fighterScanTests()
    autoEscortTests()
    escortSlotTests()
    nonCombatStandoffTests()
    cornerCheeseTests()
    avgSpeedTests()
    collisionMassTests()
    fighterTargetTests()
    friendTargetTests()
}

private fun motionDef(id: String, own: Int, hc: HullClass, r: Float, frontArc: Float = 0f, hull: Float = 6000f) = SimDefense(
    shipId = id, hullClass = hc, isDrone = false, collisionRadius = r, hitRadius = r, timeMult = 1f,
    shield = if (frontArc > 0f) ShieldKind.FRONT else ShieldKind.NONE, shieldArc = frontArc, shieldOffset = 0f,
    shieldOn = false, shieldActiveArc = frontArc,
    unfoldTime = 0f, upkeep = 0f, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
    shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
    flux = 0f, hardFlux = 0f, maxFlux = 5000f, dissipation = 200f, hardFluxDissipationFraction = 0f,
    ventRate = 500f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
    kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
    armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = hull, maxHull = 6000f,
    modules = emptyList(), owner = own, system = null,
)

private fun gun(range: Float, kind: WeaponKind = WeaponKind.BALLISTIC, usable: Boolean = true) =
    WeaponInfo(0, WeaponSize.MEDIUM, kind, false, 0f, 120f, range, 50f, usable, false, false, false, 100f)

/**
 * A destroyer (owner 1, vanilla) at (0, [y]), an enemy frigate 1,300 east of it ([fdx], [fdy]: elsewhere) and an enemy
 * cruiser 3,400 west; [live]: the destroyer's captured target; the map is 18,000 square.
 */
private fun destroyerVsFrigate(weapons: List<WeaponInfo>, y: Float = 0f, live: String? = null,
                               fdx: Float = 1300f, fdy: Float = 0f, deployedFor: Float = 300f, shipTgt: String? = null,
                               escaping: Boolean = false): VanillaSim {
    val d = ship("D", owner = 1, y = y, hull = HullClass.DESTROYER, radius = 50f, maxSpeed = 60f, maneuverTarget = live,
        shipTarget = shipTgt)
    val f = ship("F", owner = 0, x = fdx, y = y + fdy, hull = HullClass.FRIGATE, radius = 50f)
    val c = ship("C", owner = 0, x = -3400f, y = y, hull = HullClass.CRUISER, radius = 150f)
    val vi = VanillaInfo(personality = "steady", recklessMode = false, weapons = weapons, threatRange = 900f,
        projectileSpeed = 800f, automated = false, flags = emptyList(), strength = 10f, deployedFor = deployedFor,
        enemyEscaping = escaping)
    val snap = Snapshot(
        time = 100f, ships = listOf(d, f, c), params = SimParams(20),
        targetingRadius = emptyMap(), ownTargetRadius = emptyMap(),
        inputs = DamageInputs(emptyList(), emptyList(), emptyList(),
            mapOf("D" to motionDef("D", 1, HullClass.DESTROYER, 50f), "F" to motionDef("F", 0, HullClass.FRIGATE, 50f),
                "C" to motionDef("C", 0, HullClass.CRUISER, 150f)), DamageRules()),
        cat = emptySet(), vanilla = mapOf("D" to vi), mapHalfW = 9000f, mapHalfH = 9000f,
    )
    return VanillaSim(snap)
}

private fun fallbackAnySizeTests() {
    val sim = destroyerVsFrigate(listOf(gun(700f)))
    val d = sim.agents.first { it.id == "D" }
    val t = with(sim) { fallbackTarget(d) }
    // OO0O.String(ship, true) (OO0O.java:624-653, RC7): the nearest non-fighter enemy of any size
    check(t >= 0 && sim.agents[t].id == "F", "fallback target: a destroyer takes the nearest enemy of any size (the frigate)") {
        "got ${if (t >= 0) sim.agents[t].id else "none"}"
    }
}

private fun friendTargetTests() {
    // the ahead-of-friends check reads a friend's target as vanilla does (N.java:760-767, RC7): before the friend's
    // first pick its captured target, with none its nearest enemy ship (never "no target", which counted every friend)
    val none = destroyerVsFrigate(listOf(gun(700f)))
    val d = none.agents.first { it.id == "D" }
    val nt = with(none) { friendTarget(d) }
    check(nt >= 0 && none.agents[nt].id == "F", "friend target: none captured -> its nearest enemy ship") { "got $nt" }
    val live = destroyerVsFrigate(listOf(gun(700f)), live = "C")
    val d2 = live.agents.first { it.id == "D" }
    val lt = with(live) { friendTarget(d2) }
    check(lt >= 0 && live.agents[lt].id == "C", "friend target: before its first pick, the captured target") { "got $lt" }
    // the ship target comes first (N.o00000, N.java:760-767): an attack plan on the frigate while maneuvering vs the cruiser
    val st = destroyerVsFrigate(listOf(gun(700f)), live = "C", shipTgt = "F")
    val d3 = st.agents.first { it.id == "D" }
    val sk = with(st) { friendTarget(d3) }
    check(sk >= 0 && st.agents[sk].id == "F", "friend target: the ship target before the maneuver target") { "got $sk" }
}

private fun fighterMissileFateTests() {
    // missiles aimed at fighters land with the real hit share by launcher (capture9: fighters' 0.36, ships' 0.29)
    val sim = destroyerVsFrigate(listOf(gun(700f)))
    for ((src, want) in listOf("D" to 0.29, "talon_x" to 0.36)) {
        val n = 4000
        val hits = (0 until n).count { with(sim) { fighterMissileHits(src, "ftr$it", it) } }
        val share = hits.toDouble() / n
        check(kotlin.math.abs(share - want) < 0.03, "fighter-aimed missiles from $src hit about $want") { "got $share" }
    }
}

private fun stalledReachTests() {
    // the attack module's range is its longest weapon with ammo, missiles included (AttackAIModule.java:1767-1812):
    // a frigate 1,300 away is inside a 2,400 missile's reach, so a ship stalled there doesn't back off
    for ((name, missileUsable, expectBackOff) in listOf(Triple("a usable 2400 missile", true, false), Triple("no missile ammo", false, true))) {
        val sim = destroyerVsFrigate(listOf(gun(700f), gun(2400f, WeaponKind.MISSILE, missileUsable)))
        val d = sim.agents.first { it.id == "D" }
        d.target = sim.agents.indexOfFirst { it.id == "F" }
        // (past the first 5 s, when the stall check reads only the prefill: [stalled]'s warmup)
        with(sim) { sampleStats(d, 0f); stalledBackOff(d, 6f) }
        check((d.backOffFlagUntil > 6f) == expectBackOff, "stalled back-off at 1300 with a 700 gun and $name: " +
            if (expectBackOff) "backs off" else "holds") { "backOffFlagUntil ${d.backOffFlagUntil}" }
    }
    // its statistics need ~20 s from deployment (20 samples, ship/I.java, entities/A.java): a ship deployed 5 s ago
    // doesn't stall-back-off yet
    val fresh = destroyerVsFrigate(listOf(gun(700f)), deployedFor = 5f)
    val d2 = fresh.agents.first { it.id == "D" }
    d2.target = fresh.agents.indexOfFirst { it.id == "F" }
    with(fresh) { sampleStats(d2, 0f); stalledBackOff(d2, 6f) }
    check(d2.backOffFlagUntil <= 6f, "stalled back-off: not before its statistics fill, 20 s after deployment") { "backOffFlagUntil ${d2.backOffFlagUntil}" }
    // neither check runs while the enemy fleet escapes or is in full retreat (var81, N.java:220-224, RC7)
    val esc = destroyerVsFrigate(listOf(gun(700f)), escaping = true)
    val d3 = esc.agents.first { it.id == "D" }
    d3.target = esc.agents.indexOfFirst { it.id == "F" }
    with(esc) { sampleStats(d3, 0f); stalledBackOff(d3, 6f) }
    check(d3.backOffFlagUntil <= 6f, "stalled back-off: none while the enemy fleet escapes") { "backOffFlagUntil ${d3.backOffFlagUntil}" }
}

private fun borderFirstPickTests() {
    // by the map edge, the run's first pick strafes the target vanilla's AI already holds (the captured one) at 1200
    // (BasicShipAI.java:772-803, RC7), not a move to the map centre (that is only for a ship without a target)
    val sim = destroyerVsFrigate(listOf(gun(700f)), y = 8800f, live = "F")
    val d = sim.agents.first { it.id == "D" }
    with(sim) { pickManeuver(d, 0f) }
    check(d.mv != MV_MOVE && d.target >= 0 && sim.agents[d.target].id == "F" && d.range == 1200f,
        "map border, first pick: strafes the captured target at 1200") { "mv ${d.mv} target ${d.target} range ${d.range}" }
    val none = destroyerVsFrigate(listOf(gun(700f)), y = 8800f, live = null)
    val d2 = none.agents.first { it.id == "D" }
    with(none) { pickManeuver(d2, 0f) }
    check(d2.mv == MV_MOVE, "map border, first pick without a captured target: moves to the map centre") { "mv ${d2.mv}" }
}

private fun borderEscapeTests() {
    // the frigate 1,300 south of a destroyer at the top edge blocks the south; the wish is due north (90). With
    // AVOIDING_BORDER the wish is the map centre's bearing (270), kept within 0.75 of the free gap's half-width
    // (StrafeTargetManeuverV2.java:1548-1564, RC7): the heading turns from north toward the centre
    val sim = destroyerVsFrigate(listOf(gun(700f)), y = 8800f, fdx = 0f, fdy = -1300f)
    val d = sim.agents.first { it.id == "D" }
    val f = sim.agents.first { it.id == "F" }
    val plain = with(sim) { escapeHeading(d, tgt(d, f), 90f, true, 0f) }
    d.borderUntil = 5f
    d.escapeNext = 0f
    val border = with(sim) { escapeHeading(d, tgt(d, f), 90f, true, 0f) }
    fun off(h: Float) = kotlin.math.abs(shortestRotation(h, 270f))
    check(off(border) < off(plain) - 30f, "escape heading, AVOIDING_BORDER: turned toward the map centre") {
        "plain $plain border $border"
    }
}

private fun mapPushTests() {
    val lim = org.starficz.combataitweaks.sim.motion.EngineLimits(60f, 40f, 20f, 0.75f, 20f, 30f)
    // inside the band (8,850 of 9,000): 1 s of frames gains max(60, 80, 25) = 80 toward the centre, the bleed holding it
    // at max speed once it is over (CombatMap.advance, _c91.java:127-176, RC7)
    val b = org.starficz.combataitweaks.sim.motion.Body(0f, 8850f, 0f, 0f, 90f, 0f)
    repeat(20) { org.starficz.combataitweaks.sim.motion.Motion.mapPush(b, lim, 9000f, 9000f, 0.05f, false) }
    check(b.vy < -55f && b.vy > -61f && kotlin.math.abs(b.vx) < 1e-3f, "map push: toward the centre, capped near max speed") {
        "v ${b.vx}, ${b.vy}"
    }
    // outside the band: nothing
    val c = org.starficz.combataitweaks.sim.motion.Body(0f, 8700f, 30f, 40f, 90f, 0f)
    org.starficz.combataitweaks.sim.motion.Motion.mapPush(c, lim, 9000f, 9000f, 0.05f, false)
    check(c.vx == 30f && c.vy == 40f, "map push: none 300 inside the edge")
    // unknown map (older snapshots): nothing
    val e = org.starficz.combataitweaks.sim.motion.Body(0f, 8900f, 0f, 0f, 90f, 0f)
    org.starficz.combataitweaks.sim.motion.Motion.mapPush(e, lim, 0f, 0f, 0.05f, false)
    check(e.vy == 0f, "map push: none without map bounds")
}

/**
 * A destroyer at the origin with a 3,000 sight; an enemy frigate 6,000 east, [hidden] from it at the capture, with
 * [seenLeft] s left on the destroyer side's seen list.
 */
private fun fogged(hidden: Boolean, seenLeft: Float = 0f): VanillaSim {
    fun sh(id: String, own: Int, x: Float, hc: HullClass, fog: Boolean) = SimShip(
        id, own, hc, 50f, x, 0f, 0f, 0f, 0f, 0f, 60f, 40f, 20f, 20f, 30f, 1f, 60f, 0f, 0f, false, null,
        700f, 700f, 0f, if (id == "D") "F" else null, null, null, 0f, null, 0f, 0f, 0f,
        gunReach = 700f, fogHidden = fog, sightRadius = 3000f, seenLeft = if (id == "F") seenLeft else 0f)
    val vi = VanillaInfo(personality = "steady", recklessMode = false, weapons = listOf(gun(700f)), threatRange = 900f,
        projectileSpeed = 800f, automated = false, flags = emptyList(), strength = 10f, deployedFor = 300f)
    val snap = Snapshot(
        time = 400f, ships = listOf(sh("D", 1, 0f, HullClass.DESTROYER, false), sh("F", 0, 6000f, HullClass.FRIGATE, hidden)),
        params = SimParams(20), targetingRadius = emptyMap(), ownTargetRadius = emptyMap(),
        inputs = DamageInputs(emptyList(), emptyList(), emptyList(),
            mapOf("D" to motionDef("D", 1, HullClass.DESTROYER, 50f), "F" to motionDef("F", 0, HullClass.FRIGATE, 50f)), DamageRules()),
        cat = emptySet(), vanilla = mapOf("D" to vi), mapHalfW = 9000f, mapHalfH = 9000f,
    )
    return VanillaSim(snap)
}

private fun exploreTests() {
    // a target the side has never seen, hidden in the fog: the explore maneuver (BasicShipAI.java:936-941, RC7)
    val a = fogged(hidden = true)
    with(a) { updateFog() }
    val d = a.agents.first { it.id == "D" }
    with(a) { pickManeuver(d, 0f) }
    check(d.mv == MV_MOVE, "explore: a never-seen target in the fog sends the ship exploring") { "mv ${d.mv}" }
    // seen at the capture, then lost in the fog: it stays a valid target (the seen-enemies list, OO0O.java:3483-3505)
    val b = fogged(hidden = false)
    with(b) { updateFog() }
    val d2 = b.agents.first { it.id == "D" }
    check(b.agents.first { it.id == "F" }.hidden, "explore: the frigate 6,000 away is out of the 3,000 sight")
    with(b) { pickManeuver(d2, 0f) }
    check(d2.mv != MV_MOVE, "explore: a target seen at the capture is not explored for") { "mv ${d2.mv}" }
}

private fun missileAvoidTests() {
    // the evasion heading (CollisionAnalysisModule.java:555-667): per free gap its centre turned 45 toward the wish
    val blocked = BooleanArray(72)
    for (k in 0 until 10) blocked[k] = true          // 0-50 deg
    for (k in 36 until 46) blocked[k] = true         // 180-230 deg
    near(missileEvasionHeading(blocked, 60f, 45f), 70f, 0.01f, "missile evasion: the nearer gap's centre (115) turned 45 toward the wish (60)")
    // the scan: a missile 300 away closing at 500 with 800 damage triggers; one with 200 damage (under its distance) or
    // opening away doesn't
    fun scan(dmg: Float, vx: Float): Boolean {
        val sim = destroyerVsFrigate(listOf(gun(700f)))
        val d = sim.agents.first { it.id == "D" }
        sim.forEachHostileMissile = { _, v -> v.visit(300f, 0f, vx, 0f, 10f, 0, dmg, 600f, 0f, "D", false, 0f, Float.NaN, true, DamageKind.HIGH_EXPLOSIVE) }
        return with(sim) { missileAvoidScan(d, 2f) }
    }
    check(scan(800f, -500f), "missile avoidance: a closing missile due within tau triggers it")
    check(!scan(200f, -500f), "missile avoidance: not one farther than its damage")
    check(!scan(800f, 500f), "missile avoidance: not one flying away")
}

private fun seenListTests() {
    // hidden at the capture but still on the seen list (SimShip.seenLeft): a valid target, no exploring
    val a = fogged(hidden = true, seenLeft = 5f)
    with(a) { updateFog(0f) }
    val d = a.agents.first { it.id == "D" }
    with(a) { pickManeuver(d, 0f) }
    check(d.mv != MV_MOVE, "seen list: a target hidden at the capture but still on the list is not explored for") { "mv ${d.mv}" }
    // the list runs out after seenLeft s unseen: then it is explored for (CombatFleetManager.java:430-457)
    check(a.field.seen("F", 4.9f) && !a.field.seen("F", 5.1f), "seen list: it expires after seenLeft hidden")
    // older snapshots (no seenLeft anywhere): seen at the capture stays seen
    val old = fogged(hidden = false)
    check(old.field.seen("F", 1000f), "seen list: older snapshots keep a ship seen at the capture")
    check(!fogged(hidden = true).field.seen("F", 0f), "seen list: older snapshots: hidden at the capture is unseen")
}

private fun travelDriveTests() {
    val lim = org.starficz.combataitweaks.sim.motion.EngineLimits(60f, 40f, 20f, 0.75f, 20f, 30f)
    val m = org.starficz.combataitweaks.sim.motion.Motion
    // captured in OUT at level 0.5 with 1 s left of a 2 s charge-down: +300 acceleration now, no speed share
    val out = TravelDriveInfo(3, 0.5f, 1f, 2f, 10f, 2f, 0f, 300f, 0f, 0f, 0f)
    near(m.travelLimits(out, 0f, lim).acceleration, 340f, 0.5f, "travel drive OUT: its acceleration share now")
    near(m.travelLimits(out, 0.5f, lim).acceleration, 190f, 0.5f, "travel drive OUT: the share runs down with the level")
    near(m.travelLimits(out, 0.5f, lim).maxSpeed, 60f, 0.01f, "travel drive OUT: the top speed is back to normal")
    near(m.travelLimits(out, 1.5f, lim).acceleration, 40f, 0.01f, "travel drive OUT: nothing once it has ended")
    // captured ACTIVE with 1 s left: +600 speed and acceleration until then, then OUT's ramp without the speed
    val act = TravelDriveInfo(2, 1f, 1f, 2f, 10f, 2f, 600f, 600f, 0f, 0f, 0f)
    near(m.travelLimits(act, 0.5f, lim).maxSpeed, 660f, 0.5f, "travel drive ACTIVE: its top-speed share")
    near(m.travelLimits(act, 2f, lim).maxSpeed, 60f, 0.5f, "travel drive: OUT drops the top speed")
    near(m.travelLimits(act, 2f, lim).acceleration, 340f, 0.5f, "travel drive: OUT halfway, half the acceleration share")
}

private fun threatFadeTests() {
    // an enemy gun of range 700 aimed at the destroyer 900 away: out of its range x 1.05 + radii (835), inside it with
    // its projectile's 300 fade (_c57.java:688-701): then an active threat entry (the omni AI's signal)
    fun allPassive(fade: Float): Boolean {
        val gunW = SimWeapon(
            0f, 0f, 0f, 120f, 360f, 0f, 700f, FireMode.PROJECTILE, 100f, 0f, DamageKind.KINETIC,
            softFlux = false, chargeUp = 0f, burstSize = 1, burstDelay = 0f, burstDuration = 0f, cooldown = 1f,
            fluxCost = 50f, phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0, disabledFor = 0f,
            ammo = -1, maxAmmo = -1, ammoPerSecond = 0f, reloadSize = 0f, speed = 1000f, spread = 2f,
            conservative = false, noAim = false, missile = null, sustainedDps = 100f, group = 0, aitAutofire = false,
            fadeRange = fade,
        )
        val d = ship("D", owner = 1, hull = HullClass.DESTROYER, radius = 50f, maxSpeed = 0f, accel = 0f, decel = 0f)
        val e = ship("E", owner = 0, x = 900f, facing = 180f, hull = HullClass.FRIGATE, radius = 50f, maxSpeed = 0f, accel = 0f, decel = 0f)
        val vi = VanillaInfo(personality = "steady", recklessMode = false, weapons = listOf(gun(700f)), threatRange = 900f,
            projectileSpeed = 800f, automated = false, flags = emptyList(), strength = 10f)
        val snap = Snapshot(
            time = 100f, ships = listOf(d, e), params = SimParams(2),
            targetingRadius = emptyMap(), ownTargetRadius = emptyMap(),
            inputs = DamageInputs(listOf(SimShooter("E", 0, 0f, 0f, 5000f, 200f, 1f, 0f, FloatArray(6) { 1f }, listOf(gunW))),
                emptyList(), emptyList(),
                mapOf("D" to motionDef("D", 1, HullClass.DESTROYER, 50f), "E" to motionDef("E", 0, HullClass.FRIGATE, 50f)), DamageRules()),
            cat = emptySet(), vanilla = mapOf("D" to vi),
        )
        val sim = VanillaSim(snap)
        sim.run()
        val a = sim.agents.first { it.id == "D" }
        with(sim) { vsOf(a).nextThreat = 0f; threatEval(a, 50f) }
        return with(sim) { vsOf(a).allPassiveA }
    }
    check(!allPassive(300f), "threat entry: a gun reaching with its projectile's fade is an active threat")
    check(allPassive(0f), "threat entry: without the fade the same gun is out of reach")
    droneStrikeThreatTests()
}

private fun droneStrikeThreatTests() {
    // a Tempest-like enemy 2,000 away: its gun (700) can't reach, its drone strike (threat 8, range 2,250 + radii) can.
    // Captured only as the shooter's systemThreat (no ship.system), ready in [readyIn] s: an active entry when it's
    // under 3 s from ready (_c57.java:584-598), else passive
    fun allPassive(readyIn: Float): Boolean {
        val gunW = SimWeapon(
            0f, 0f, 0f, 120f, 360f, 0f, 700f, FireMode.PROJECTILE, 100f, 0f, DamageKind.KINETIC,
            softFlux = false, chargeUp = 0f, burstSize = 1, burstDelay = 0f, burstDuration = 0f, cooldown = 1f,
            fluxCost = 50f, phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0, disabledFor = 0f,
            ammo = -1, maxAmmo = -1, ammoPerSecond = 0f, reloadSize = 0f, speed = 1000f, spread = 2f,
            conservative = false, noAim = false, missile = null, sustainedDps = 100f, group = 0, aitAutofire = false,
        )
        val strike = SystemThreat(readyIn = readyIn, cycle = 1f, uses = Int.MAX_VALUE, damage = 1200f, emp = 0f,
            kind = DamageKind.ENERGY, range = 2205f, arc = 360f, angle = 0f, speed = 400f, id = "drone_strike")
        val d = ship("D", owner = 1, hull = HullClass.DESTROYER, radius = 50f, maxSpeed = 0f, accel = 0f, decel = 0f)
        val e = ship("E", owner = 0, x = 2000f, facing = 180f, hull = HullClass.FRIGATE, radius = 50f, maxSpeed = 0f, accel = 0f, decel = 0f)
        val vi = VanillaInfo(personality = "steady", recklessMode = false, weapons = listOf(gun(700f)), threatRange = 900f,
            projectileSpeed = 800f, automated = false, flags = emptyList(), strength = 10f)
        val ve = VanillaInfo(personality = "steady", recklessMode = false, weapons = listOf(gun(700f)), threatRange = 900f,
            projectileSpeed = 800f, automated = false, flags = emptyList(), strength = 10f,
            sysThreatAmount = 8f, sysThreatRange = 2250f, sysThreatArc = 360f, sysThreatAngle = 0f)
        val snap = Snapshot(
            time = 100f, ships = listOf(d, e), params = SimParams(2),
            targetingRadius = emptyMap(), ownTargetRadius = emptyMap(),
            inputs = DamageInputs(listOf(SimShooter("E", 0, 0f, 0f, 5000f, 200f, 1f, 0f, FloatArray(6) { 1f }, listOf(gunW),
                systemThreat = strike)),
                emptyList(), emptyList(),
                mapOf("D" to motionDef("D", 1, HullClass.DESTROYER, 50f), "E" to motionDef("E", 0, HullClass.FRIGATE, 50f)), DamageRules()),
            cat = emptySet(), vanilla = mapOf("D" to vi, "E" to ve),
        )
        val sim = VanillaSim(snap)
        sim.run()
        val a = sim.agents.first { it.id == "D" }
        with(sim) { vsOf(a).nextThreat = 0f; threatEval(a, 0f) }
        return with(sim) { vsOf(a).allPassiveA }
    }
    check(!allPassive(0f), "threat entry: a ready drone strike (systemThreat only) in its range is an active threat")
    check(allPassive(5f), "threat entry: a drone strike 5 s from ready isn't")
}

private fun fighterScanTests() {
    // a hostile fighter's gun aimed at the destroyer 800 away counts in the weapon scan (C.java:726-735: every Ship
    // object, fighters included); 6,000 away it doesn't
    fun scanned(fx: Float): Float {
        val gunW = SimWeapon(
            0f, 0f, 0f, 120f, 360f, 0f, 900f, FireMode.PROJECTILE, 100f, 0f, DamageKind.KINETIC,
            softFlux = false, chargeUp = 0f, burstSize = 1, burstDelay = 0f, burstDuration = 0f, cooldown = 1f,
            fluxCost = 50f, phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0, disabledFor = 0f,
            ammo = -1, maxAmmo = -1, ammoPerSecond = 0f, reloadSize = 0f, speed = 1000f, spread = 2f,
            conservative = false, noAim = false, missile = null, sustainedDps = 100f, group = 0, aitAutofire = false,
        )
        val d = ship("D", owner = 1, hull = HullClass.DESTROYER, radius = 50f, maxSpeed = 0f, accel = 0f, decel = 0f)
        val c = ship("C", owner = 0, x = fx + 400f, hull = HullClass.DESTROYER, radius = 80f, maxSpeed = 0f, accel = 0f, decel = 0f)
        val w = ship("W", owner = 0, x = fx, facing = 180f, hull = HullClass.FIGHTER, radius = 15f, maxSpeed = 0f, accel = 0f,
            decel = 0f, carrier = "C")
        val bay = BayInfo("FIGHTER", 1, listOf("W"), 10f, 1f, -1f, 0, 4000f, 1000f)
        fun vi(bays: List<BayInfo>) = VanillaInfo(personality = "steady", recklessMode = false, weapons = listOf(gun(700f)),
            threatRange = 900f, projectileSpeed = 800f, automated = false, flags = emptyList(), strength = 10f, bays = bays)
        val snap = Snapshot(
            time = 100f, ships = listOf(d, c, w), params = SimParams(2),
            targetingRadius = emptyMap(), ownTargetRadius = emptyMap(),
            inputs = DamageInputs(listOf(SimShooter("W", 0, 0f, 0f, 1000f, 100f, 1f, 0f, FloatArray(6) { 1f }, listOf(gunW))),
                emptyList(), emptyList(),
                mapOf("D" to motionDef("D", 1, HullClass.DESTROYER, 50f), "C" to motionDef("C", 0, HullClass.DESTROYER, 80f)),
                DamageRules()),
            cat = emptySet(), vanilla = mapOf("D" to vi(emptyList()), "C" to vi(listOf(bay))),
        )
        val sim = VanillaSim(snap)
        sim.run()
        val a = sim.agents.first { it.id == "D" }
        return with(sim) {
            val vs = vsOf(a)
            vs.clearScan()
            weaponScan(a, vs, 0f, 0f, 360f, 5000f, 1f, assumeFiring = true, burst = false, missiles = false)
            vs.dps.sum()
        }
    }
    check(scanned(800f) > 0f, "weapon scan: a hostile fighter's gun in reach counts")
    check(scanned(6000f) == 0f, "weapon scan: one beyond the scan range doesn't")
}

/**
 * Three friendly destroyers ([cHull] for C) and an enemy destroyer 3,000 north of the first: "A" (vanilla [aInfo]) at the origin,
 * "B" 500 east of the origin and "C" 1,200 south of it ([bInfo], [cInfo]); A at ([ax], [ay]); 100 s into the battle.
 */
private fun escortScene(aInfo: VanillaInfo, bInfo: VanillaInfo, cInfo: VanillaInfo, ax: Float = 0f, ay: Float = 0f,
                        cHull: HullClass = HullClass.DESTROYER): VanillaSim {
    val ships = listOf(
        ship("A", owner = 0, x = ax, y = ay, hull = HullClass.DESTROYER, radius = 60f, maxSpeed = 60f),
        ship("B", owner = 0, x = 500f, hull = HullClass.DESTROYER, radius = 60f, maxSpeed = 60f),
        ship("C", owner = 0, y = -1200f, facing = 90f, hull = cHull, radius = 60f, maxSpeed = 60f),
        ship("E", owner = 1, y = 3000f, hull = HullClass.DESTROYER, radius = 60f, maxSpeed = 60f),
    )
    val snap = Snapshot(
        time = 100f, ships = ships, params = SimParams(20), targetingRadius = emptyMap(), ownTargetRadius = emptyMap(),
        inputs = DamageInputs(emptyList(), emptyList(), emptyList(),
            ships.associate { it.id to motionDef(it.id, it.owner, HullClass.DESTROYER, 60f) }, DamageRules()),
        cat = emptySet(), vanilla = mapOf("A" to aInfo, "B" to bInfo, "C" to cInfo), mapHalfW = 9000f, mapHalfH = 9000f,
    )
    return VanillaSim(snap)
}

private fun escortInfo(carrier: Boolean, nonCombat: Boolean, personality: String = "steady") = VanillaInfo(
    personality = personality, recklessMode = false, weapons = listOf(gun(500f)), threatRange = 600f,
    projectileSpeed = 800f, automated = false, flags = emptyList(), strength = 10f,
    carrier = carrier, nonCombat = nonCombat, nonCombatOrders = nonCombat)

private fun autoEscortTests() {
    // a carrier escorts the nearest combat friendly its size or bigger, not a non-combat one (a Condor) nearer to it
    // (OO0O.java:2423-2434, RC7)
    val condor = escortInfo(carrier = true, nonCombat = true)
    val s = escortScene(condor, condor, escortInfo(carrier = false, nonCombat = false))
    val a = s.agents.first { it.id == "A" }
    check(with(s) { autoEscort(a, 0f) } && s.agents[a.escortee].id == "C", "auto-escort: a carrier skips a non-combat ally for a combat one") {
        "mv ${a.mv} escortee ${if (a.escortee >= 0) s.agents[a.escortee].id else "-"}"
    }
    // nor a carrier that is itself escorting (N.oo0000 in the skill's decompile)
    val s2 = escortScene(condor, condor, escortInfo(carrier = true, nonCombat = false))
    val c2 = s2.agents.first { it.id == "C" }
    c2.mv = MV_ESCORT; c2.escortee = s2.agents.first { it.id == "B" }.index
    val a2 = s2.agents.first { it.id == "A" }
    check(!with(s2) { autoEscort(a2, 0f) }, "auto-escort: a carrier doesn't escort a carrier that is escorting") { "escortee ${a2.escortee}" }
    // a reckless officer (personality, not only reckless mode) never escorts on its own initiative (BasicShipAI.java:1013-1017),
    // a steady one does: C as a capital always needs help
    for (pers in listOf("steady", "reckless")) {
        val s3 = escortScene(escortInfo(false, false, pers), escortInfo(false, false), escortInfo(false, false), ay = -600f,
            cHull = HullClass.CAPITAL)
        val a3 = s3.agents.first { it.id == "A" }
        val big = s3.agents.first { it.id == "C" }
        val ok = with(s3) { autoEscort(a3, 0f) }
        check(ok == (pers == "steady") && (!ok || a3.escortee == big.index), "auto-escort: $pers officer ${if (pers == "steady") "escorts" else "doesn't escort"} a capital") { "ok $ok" }
    }
}

private fun escortSlotTests() {
    // the threats' widest gap (EscortTargetManeuverV3.Ò00000(List), RC7): one cone leaves the rest of the circle; two
    // cones at 0 and 90 (20 wide) leave the 250 deg arc centred on 225; a full circle leaves none
    val g1 = widestFreeGap(floatArrayOf(0f, 20f))!!
    check(kotlin.math.abs(g1[1] - 340f) < 0.1f && kotlin.math.abs(shortestRotation(g1[0], 180f)) < 0.1f, "escort gap: one cone") { "${g1.toList()}" }
    val g2 = widestFreeGap(floatArrayOf(0f, 20f, 90f, 20f))!!
    check(kotlin.math.abs(g2[1] - 250f) < 0.1f && kotlin.math.abs(shortestRotation(g2[0], 225f)) < 0.1f, "escort gap: two cones") { "${g2.toList()}" }
    check(widestFreeGap(floatArrayOf(0f, 400f)) == null, "escort gap: a covered circle has none")
    // the way to a slot past the escortee goes around it (EscortTargetManeuverV3.Ò00000(float)): A at the origin, C
    // 1,200 south facing east: C and its forward line block 267-363 deg from A; a wish of 300 is turned to the edge
    run {
        val s = escortScene(escortInfo(false, false), escortInfo(false, false), escortInfo(false, false))
        val a = s.agents.first { it.id == "A" }
        val c = s.agents.first { it.id == "C" }
        c.body.facing = 0f
        val h = with(s) { escortRoute(a, c, 300f) }
        check(kotlin.math.abs(shortestRotation(h, 267.1f)) < 0.5f, "escort route: around the escortee, not through it") { "heading $h" }
        val h2 = with(s) { escortRoute(a, c, 90f) }
        check(kotlin.math.abs(shortestRotation(h2, 90f)) < 0.1f, "escort route: a clear way is kept") { "heading $h2" }
    }
    // the slot test: ship at the origin, a point 500 east with a 200 radius
    check(slotBlocked(0f, 0f, 1000f, 0f, 500f, 0f, 200f), "escort slot: a point on the way blocks the slot past it")
    check(!slotBlocked(0f, 0f, 0f, 1000f, 500f, 0f, 200f), "escort slot: a point off the way doesn't")
    check(slotBlocked(0f, 0f, 550f, 0f, 500f, 0f, 200f), "escort slot: a slot within the radius is blocked")
    // a carrier escorting C (facing north, the enemy 4,200 north of it) takes the free slot farthest from the threat
    // (behind C); a steady non-carrier one near the threat direction +-60 (EscortTargetManeuverV3.Óo0000, RC7)
    for (carrier in listOf(true, false)) {
        val s = escortScene(escortInfo(carrier = carrier, nonCombat = carrier), escortInfo(false, false), escortInfo(false, false),
            ax = 2000f, ay = -1200f)
        val a = s.agents.first { it.id == "A" }
        val c = s.agents.first { it.id == "C" }
        a.escortee = c.index; a.escThreat = s.agents.first { it.id == "E" }.index
        with(s) { pickSlot(a, c, 0f) }
        if (carrier) check(a.slotY < -0.5f * kotlin.math.hypot(a.slotX, a.slotY), "escort slot: a carrier hides behind the escortee") { "slot ${a.slotX} ${a.slotY}" }
        else check(a.slotY > 0f, "escort slot: a combat escort takes a slot toward the threat") { "slot ${a.slotX} ${a.slotY}" }
    }
}

private fun nonCombatStandoffTests() {
    // a non-combat ship (a Condor) vs a combat target holds 1,200 outside its reach (BasicShipAI.java:1184-1258, RC7)
    val s = escortScene(escortInfo(carrier = false, nonCombat = true), escortInfo(false, false), escortInfo(false, false))
    val a = s.agents.first { it.id == "A" }
    with(s) { pickManeuver(a, 0f) }
    check(a.mv == 0 && a.range > 1800f, "non-combat standoff: the strafe range is the target's reach + radii + 1,200") { "mv ${a.mv} range ${a.range}" }
}

/** A player-side cruiser at ([x], [y]) and five enemy destroyers 2,000 north-east of it, on an 18,000 square map. */
private fun cornerScene(x: Float, y: Float): VanillaSim {
    val ships = listOf(ship("P", owner = 0, x = x, y = y, hull = HullClass.CRUISER, radius = 120f)) +
        (0 until 5).map { k -> ship("E$k", owner = 1, x = x + 1400f + 60f * k, y = y + 1400f - 60f * k, hull = HullClass.DESTROYER, radius = 60f) }
    val snap = Snapshot(
        time = 300f, ships = ships, params = SimParams(20), targetingRadius = emptyMap(), ownTargetRadius = emptyMap(),
        inputs = DamageInputs(emptyList(), emptyList(), emptyList(),
            ships.associate { it.id to motionDef(it.id, it.owner, it.hullClass, it.collisionRadius) }, DamageRules()),
        cat = emptySet(), vanilla = emptyMap(), mapHalfW = 9000f, mapHalfH = 9000f,
    )
    return VanillaSim(snap)
}

private fun cornerCheeseTests() {
    // CombatEngine.checkCornerCheese (RC7): a player cruiser in a corner, outnumbered and not surrounded, is marked for
    // 1-2 s; one in mid-map isn't; the mark runs out once it leaves the corner
    val s = cornerScene(-8500f, -8500f)
    val p = s.agents.first { it.id == "P" }
    check(with(s) { cornerCheese(p, 1f) }, "corner cheese: an outnumbered cruiser in a corner is marked")
    p.body.x = 0f; p.body.y = 0f
    for (e in s.agents) if (e.owner == 1) { e.body.x += 8500f; e.body.y += 8500f }
    check(!with(s) { cornerCheese(p, 4f) }, "corner cheese: the mark runs out 1-2 s after it leaves the corner")
    val m = cornerScene(0f, 0f)
    check(!with(m) { cornerCheese(m.agents.first { it.id == "P" }, 1f) }, "corner cheese: a cruiser mid-map isn't marked")
}

private fun avgSpeedTests() {
    // the behaviour module's "target faster than us + 30" reads the target's cruise speed plus its system's
    // averageSpeedIncrease AI hint (OO0O.java:3571-3582, data/shipsystems/plasmajets.system)
    near(avgSpeedIncrease("plasmajets"), 80f, 0.01f, "avg speed: an Aurora's plasma jets add 80")
    near(avgSpeedIncrease("fortressshield"), 0f, 0.01f, "avg speed: a system without the hint adds none")
    near(avgSpeedIncrease(null), 0f, 0.01f, "avg speed: no system adds none")
}

private fun collisionMassTests() {
    // CollisionAnalysisModule.java:153-165 (RC7): a smaller ship counts when it "matters": our mass at most 0.75 x its
    fun pair(own: Float, other: Float): Boolean {
        val ships = listOf(ship("A", hull = HullClass.CRUISER, radius = 120f, mass = own),
            ship("B", x = 400f, hull = HullClass.FRIGATE, radius = 40f, mass = other))
        val snap = Snapshot(time = 100f, ships = ships, params = SimParams(20), targetingRadius = emptyMap(), ownTargetRadius = emptyMap(),
            inputs = DamageInputs(emptyList(), emptyList(), emptyList(),
                ships.associate { it.id to motionDef(it.id, it.owner, it.hullClass, it.collisionRadius) }, DamageRules()),
            cat = emptySet(), vanilla = emptyMap(), mapHalfW = 9000f, mapHalfH = 9000f)
        val sim = VanillaSim(snap)
        return with(sim) { avoids(sim.agents[0], sim.agents[1]) }
    }
    check(!pair(8000f, 300f), "collision: a cruiser ignores a light frigate")
    check(pair(8000f, 11000f), "collision: a cruiser avoids a smaller ship much heavier than itself")
    check(!pair(0f, 0f), "collision: without masses a cruiser ignores a frigate")
}

/**
 * A destroyer "D" (owner 1, or [hull]) at the origin; an enemy destroyer "E" at ([ex], 0); an enemy carrier "C" at
 * (0, 4000) ([pullBack]) whose one-fighter wing "W" flies at ([wx], [wy]) facing [wf] ([drone]: a drone, sight radius 0);
 * [shieldArc] > 0: "D" has a front shield of that arc and 100 hull left; run 2 steps.
 */
private fun fighterScene(wx: Float, wy: Float = 0f, ex: Float = 3400f, hull: HullClass = HullClass.DESTROYER,
                         drone: Boolean = false, pullBack: Boolean = false, wf: Float = 180f, shieldArc: Float = 0f): VanillaSim {
    val gunW = SimWeapon(
        0f, 0f, 0f, 120f, 360f, 0f, 600f, FireMode.PROJECTILE, 50f, 0f, DamageKind.KINETIC,
        softFlux = false, chargeUp = 0f, burstSize = 1, burstDelay = 0f, burstDuration = 0f, cooldown = 1f,
        fluxCost = 10f, phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0, disabledFor = 0f,
        ammo = -1, maxAmmo = -1, ammoPerSecond = 0f, reloadSize = 0f, speed = 1000f, spread = 2f,
        conservative = false, noAim = false, missile = null, sustainedDps = 50f, group = 0, aitAutofire = false,
    )
    val d = ship("D", owner = 1, hull = hull, radius = 50f, maxSpeed = 0f, accel = 0f, decel = 0f)
    val e = ship("E", owner = 0, x = ex, hull = HullClass.DESTROYER, radius = 80f, maxSpeed = 0f, accel = 0f, decel = 0f)
    val c = ship("C", owner = 0, y = 4000f, hull = HullClass.DESTROYER, radius = 80f, maxSpeed = 0f, accel = 0f, decel = 0f)
    val w = SimShip("W", 0, HullClass.FIGHTER, 15f, wx, wy, 0f, 0f, wf, 0f, 0f, 0f, 0f, 60f, 30f, 1f, 0f,
        0f, 0f, false, null, 600f, 600f, 0f, null, null, "C", 0f, null, 0f, 0f, 0f,
        sightRadius = if (drone) 0f else 3000f)
    val bay = BayInfo("FIGHTER", 1, listOf("W"), 10f, 1f, -1f, 0, 6000f, 1000f)
    fun vi(bays: List<BayInfo>) = VanillaInfo(personality = "steady", recklessMode = false, weapons = listOf(gun(700f)),
        threatRange = 900f, projectileSpeed = 800f, automated = false, flags = emptyList(), strength = 10f, bays = bays,
        pullBackFighters = pullBack)
    val snap = Snapshot(
        time = 100f, ships = listOf(d, e, c, w), params = SimParams(2),
        targetingRadius = emptyMap(), ownTargetRadius = emptyMap(),
        inputs = DamageInputs(listOf(SimShooter("W", 0, 0f, 0f, 1000f, 100f, 1f, 0f, FloatArray(6) { 1f }, listOf(gunW))),
            emptyList(), emptyList(),
            mapOf("D" to motionDef("D", 1, hull, 50f, shieldArc, if (shieldArc > 0f) 100f else 6000f),
                "E" to motionDef("E", 0, HullClass.DESTROYER, 80f),
                "C" to motionDef("C", 0, HullClass.DESTROYER, 80f)), DamageRules()),
        cat = emptySet(), vanilla = mapOf("D" to vi(emptyList()), "E" to vi(emptyList()), "C" to vi(listOf(bay))),
        mapHalfW = 9000f, mapHalfH = 9000f,
    )
    return VanillaSim(snap).also { it.run() }
}

private fun fighterTargetTests() {
    fun cand(sim: VanillaSim) = with(sim) { clusterFighter(agents.first { it.id == "D" }, fighterList.indexOfFirst { it.id == "W" }) }
    // the cluster picker takes enemy wing leaders for frigates and destroyers (OO0O.java:1666-1720, RC7): not within
    // 1250 of a destroyer's edge, not drones, not for cruisers, not by a carrier pulling its fighters back
    check(cand(fighterScene(1500f)), "cluster: a fighter 1500 from a destroyer is a candidate")
    check(!cand(fighterScene(1100f)), "cluster: one within 1250 of its edge isn't")
    check(!cand(fighterScene(1500f, hull = HullClass.CRUISER)), "cluster: a cruiser never takes fighters")
    check(!cand(fighterScene(1500f, drone = true)), "cluster: a drone is never a candidate")
    check(!cand(fighterScene(300f, 3800f, pullBack = true)), "cluster: a fighter by its carrier pulling back isn't")
    // the fallbacks (BasicShipAI.java:885-920): with the order's 3000 cap, no ship in reach -> the nearest fighter
    val sim = fighterScene(2000f)
    val d = sim.agents.first { it.id == "D" }
    val fk = sim.fighterList.indexOfFirst { it.id == "W" }
    d.maxAttack = 3000f
    check(with(sim) { fallbackTarget(d) } == -2 - fk, "fallback: beyond the order's cap, the nearest fighter")
    d.maxAttack = Float.MAX_VALUE
    check(with(sim) { fallbackTarget(d) }.let { it >= 0 && sim.agents[it].id == "E" }, "fallback: uncapped, the nearest ship")
    // the strafe reads a fighter target as a ship: its place, size FIGHTER, no flux state
    d.target = -1; d.ftgt = fk
    val t = with(sim) { tgtOf(d) }
    check(t != null && t.isFighter && t.ord() == 1 && !t.down() && with(sim) { closing(t, d) } == 0f, "a fighter target view")
    shieldCoverFighterTests()
    fighterEntryTests()
}

private fun fighterEntryTests() {
    // fighters are ordinary entries of the threat evaluator (_c57.java:449-488, RC7): a gun fighter 400 east aiming at
    // the destroyer is a listed active entry, so not every entry is passive, and it is the heaviest (the primary)
    val sim = fighterScene(400f)
    val d = sim.agents.first { it.id == "D" }
    val fk = sim.fighterList.indexOfFirst { it.id == "W" }
    with(sim) { vsOf(d).nextThreat = 0f; threatEval(d, 50f) }
    val vs = with(sim) { vsOf(d) }
    check(vs.fComputed[fk] && vs.fw[fk] > 0f && !vs.fPassive[fk], "threat entry: an aiming gun fighter is an active entry")
    check(!vs.allPassiveA && vs.primaryCode == -2 - fk, "threat entry: the fighter is the primary, not all passive")
    check(vs.total >= vs.fw[fk], "threat entry: its weight is in the total")
    // beyond 3,000 it has no entry
    val far = fighterScene(3600f)
    val df = far.agents.first { it.id == "D" }
    with(far) { vsOf(df).nextThreat = 0f; threatEval(df, 50f) }
    check(with(far) { vsOf(df) }.let { v -> v.fComputed.none { it } && v.primaryCode == -1 }, "threat entry: no fighter entry beyond 3,000")
    // Misc.getSizeNum: capital 5 (Misc.java:1333-1349)
    check(with(sim) { sizeNum(d) } == 2f, "sizeNum: destroyer 2")
    val cap = fighterScene(400f, hull = HullClass.CAPITAL)
    check(with(cap) { sizeNum(cap.agents.first { it.id == "D" }) } == 5f, "sizeNum: capital 5")
}

private fun shieldCoverFighterTests() {
    // the shield's cover of the biggest other threat loops every threat entry, fighters included
    // (StrafeTargetManeuverV2.java:589-620, RC7): an active fighter 700 north, aiming at a low-hull destroyer whose
    // front shield (90 deg: cover 42) leads east at its target 1000 away, isn't covered; the shield turns toward it
    fun covers(wy: Float): Pair<Boolean, Float> {
        val sim = fighterScene(0f, wy, ex = 1000f, wf = 270f, shieldArc = 90f)
        val d = sim.agents.first { it.id == "D" }
        val e = sim.agents.first { it.id == "E" }
        val c = with(sim) { shieldCovers(d, tgt(d, e), 200f) }
        return c to d.coverShift
    }
    val (near, shift) = covers(700f)
    check(!near && shift > 0f, "covers: an active fighter 90 deg off the lead isn't covered (shift ${'$'}shift)")
    check(covers(3500f).first, "covers: a fighter beyond 3,000 isn't a threat entry")
    val sim = fighterScene(700f, shieldArc = 90f)
    val d = sim.agents.first { it.id == "D" }
    val fk = sim.fighterList.indexOfFirst { it.id == "W" }
    check(with(sim) { fighterHit(d, fk) } > 0f, "fighterHit: a gun within its reach (+150, +250 front shield) hits")
    val far = fighterScene(1400f, shieldArc = 90f)
    check(with(far) { fighterHit(far.agents.first { it.id == "D" }, far.fighterList.indexOfFirst { it.id == "W" }) } == 0f,
        "fighterHit: none beyond its reach")
}
