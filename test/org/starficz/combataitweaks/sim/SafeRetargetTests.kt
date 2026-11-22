package org.starficz.combataitweaks.sim

// The safe retarget (docs/v3-design.md §14 "Safe retarget", 2026-11-20): TargetRule.SAFE's pick (TargetScene.safety,
// danger, safeReach), the test's verdict (safeVerdict), the rule moves leaving SAFE out, and the whole test in a search:
// a ship retreating from a deadly closest enemy advances on a quiet one instead, published advancing.

import org.starficz.combataitweaks.config.Tuning
import org.starficz.combataitweaks.plan.SafeVerdict
import org.starficz.combataitweaks.plan.Search
import org.starficz.combataitweaks.plan.TargetRule
import org.starficz.combataitweaks.plan.TargetScene
import org.starficz.combataitweaks.plan.safeVerdict
import org.starficz.combataitweaks.sim.model.*

private fun safeDefense(id: String, owner: Int, shieldOn: Boolean, hull: Float, maxFlux: Float) = SimDefense(
    shipId = id, hullClass = HullClass.FRIGATE, isDrone = false, collisionRadius = 50f, hitRadius = 50f, timeMult = 1f,
    shield = if (shieldOn) ShieldKind.OMNI else ShieldKind.NONE, shieldArc = 360f, shieldOffset = 0f, shieldOn = shieldOn,
    shieldActiveArc = if (shieldOn) 360f else 0f, unfoldTime = 0.5f, upkeep = 0f, fluxPerDamage = 1f,
    shieldDamageTakenMult = 1f, shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f },
    flux = 0f, hardFlux = 0f, maxFlux = maxFlux, dissipation = 0f, hardFluxDissipationFraction = 0f,
    ventRate = 500f, isVenting = false, overloadLeft = 0f, overloadTimeMod = Bonus.NONE,
    kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
    armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = hull, maxHull = hull,
    modules = emptyList(), owner = owner, system = null,
)

private fun safeGun(damage: Float, flux: Float) = SimWeapon(
    mountX = 0f, mountY = 0f, slotAngle = 0f, arc = 360f, turnRate = 360f, angle = 0f, range = 700f,
    mode = FireMode.PROJECTILE, damage = damage, emp = 0f, kind = DamageKind.ENERGY, softFlux = true,
    chargeUp = 0f, burstSize = 1, burstDelay = 0f, burstDuration = 0f, cooldown = 1f, fluxCost = flux,
    phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0, disabledFor = 0f, ammo = -1, maxAmmo = 0,
    ammoPerSecond = 0f, reloadSize = 0f, speed = 1_000_000f, spread = 0f, conservative = false, noAim = false,
    missile = null, sustainedDps = damage, lessVsShields = false,
)

internal fun safeRetargetTests() {
    // the pick: CAT shooter 0 at the origin (reach 600, dps 100, 150 su/s). Enemy 1 (900 east, 2,000 HP) has two
    // escorts (300 dps each) beside it; enemy 4 (900 west, 2,500 HP) is alone; enemy 5 (5,000 east, nearly dead) is
    // beyond a few seconds' closing. Quick kill takes 1; safe takes the quiet 4.
    val sc = TargetScene(6)
    fun put(k: Int, x: Float, y: Float, owner: Int, effHp: Float, dps: Float, reach: Float = 700f) {
        sc.x[k] = x; sc.y[k] = y; sc.radius[k] = 50f; sc.owner[k] = owner; sc.alive[k] = true; sc.hullLevel[k] = 1f
        sc.effHp[k] = effHp; sc.reach[k] = reach; sc.dps[k] = dps; sc.speed[k] = 150f; sc.shielded[k] = true
    }
    put(0, 0f, 0f, 0, 3000f, 100f, reach = 600f); sc.cat[0] = true
    put(1, 900f, 0f, 1, 2000f, 100f)
    put(2, 1100f, 200f, 1, 5000f, 300f)
    put(3, 1100f, -200f, 1, 5000f, 300f)
    put(4, -900f, 0f, 1, 2500f, 100f)
    put(5, 5000f, 0f, 1, 10f, 0f)
    sc.prepare()
    check(sc.pick(TargetRule.QUICK_KILL, 0, -1) == 1, "safe rule: quick kill takes the escorted enemy") { "${sc.pick(TargetRule.QUICK_KILL, 0, -1)}" }
    check(sc.danger(0, 1) > 3f * sc.danger(0, 4), "safe rule: the escorted target's surroundings are more dangerous") {
        "danger 1 ${sc.danger(0, 1)} 4 ${sc.danger(0, 4)}" }
    check(sc.pick(TargetRule.SAFE, 0, -1) == 4, "safe rule: safe takes the quiet target") { "${sc.pick(TargetRule.SAFE, 0, -1)}" }
    check(!sc.safeReach(0, 5) && sc.pick(TargetRule.SAFE, 0, -1) != 5, "safe rule: nothing beyond a few seconds' closing")
    // the target itself isn't its own danger: alone, the strong target 1 (no escorts) reads no danger
    sc.alive[2] = false; sc.alive[3] = false; sc.alive[4] = false
    check(sc.danger(0, 1) < 1f, "safe rule: only the other enemies count as danger") { "${sc.danger(0, 1)}" }
    // nothing within reach: the rule gives way to closest
    for (k in 1..5) sc.x[k] = 9000f + k
    check(sc.pick(TargetRule.SAFE, 0, -1) == -1, "safe rule: none in reach falls back to closest")

    // continuous flanking travel-time cap: shooter 0 at (0, 0), current target 1 at (1000, 0) (35,000 HP capital),
    // alternative enemy 2 at (-2200, 0) (10.3 s closing: past base 5 s safeReachTime, inside 25 s unflanked cap).
    // Ally 3 moves around enemy 1 at radius 750 (gap - r = 650 <= 600 * 1.2 = 720, inside flankReach):
    // 0 deg (same side as 0) -> 90 deg (15 s cap) -> 180 deg (opposite, 5 s cap).
    val fl = TargetScene(4)
    fun putFl(k: Int, x: Float, y: Float, owner: Int, effHp: Float, reach: Float = 600f, engage: Float = reach, combat: Boolean = true) {
        fl.x[k] = x; fl.y[k] = y; fl.radius[k] = 50f; fl.owner[k] = owner; fl.alive[k] = true; fl.hullLevel[k] = 1f
        fl.effHp[k] = effHp; fl.reach[k] = reach; fl.engage[k] = engage; fl.combat[k] = combat
        fl.dps[k] = 100f; fl.speed[k] = 150f; fl.shielded[k] = true
    }
    putFl(0, 0f, 0f, 0, 3000f); fl.cat[0] = true
    putFl(1, 1000f, 0f, 1, 35000f)
    putFl(2, -2200f, 0f, 1, 2500f)
    putFl(3, 250f, 0f, 0, 3000f); fl.alive[3] = false
    // no ally on target 1: unflanked = 1, reach time = 25 s, diverts to enemy 2 (10.3 s away)
    near(fl.unflanked(0, 1), 1f, 1e-3f, "safe flank: alone on the target is fully unflanked")
    near(fl.safeReachTime(0, 1), Tuning.safeReachTime + Tuning.safeUnflankedTime, 1e-3f, "safe flank: full extra reach when unflanked")
    check(fl.pick(TargetRule.SAFE, 0, 1) == 2, "safe flank: unflanked target raises the cap and diverts to the 10 s target")
    // ally 3 on the same bearing from 1 as 0 (0 deg): still unflanked = 1
    fl.alive[3] = true; fl.x[3] = 250f; fl.y[3] = 0f
    near(fl.unflanked(0, 1), 1f, 1e-3f, "safe flank: an ally on the same side (0 deg) doesn't flank")
    check(fl.pick(TargetRule.SAFE, 0, 1) == 2, "safe flank: side-by-side allies still divert off the wall")
    // ally 3 at 90 deg around target 1 (north of 1): unflanked = 0.5, reach time = 15 s (still reaches 10.3 s target)
    fl.x[3] = 1000f; fl.y[3] = 750f
    near(fl.unflanked(0, 1), 0.5f, 1e-2f, "safe flank: an ally at 90 deg around the target halves the extra reach")
    near(fl.safeReachTime(0, 1), Tuning.safeReachTime + 0.5f * Tuning.safeUnflankedTime, 0.1f, "safe flank: continuous reach time at 90 deg")
    check(fl.pick(TargetRule.SAFE, 0, 1) == 2, "safe flank: 90 deg reach (15 s) still reaches the 10.3 s target")
    // ally 3 on the far side of target 1 (180 deg, east of 1): unflanked = 0, reach time = 5 s -> keeps supporting the flank on 1
    fl.x[3] = 1750f; fl.y[3] = 0f
    near(fl.unflanked(0, 1), 0f, 1e-3f, "safe flank: an ally on the opposite side (180 deg) fully flanks")
    near(fl.safeReachTime(0, 1), Tuning.safeReachTime, 1e-3f, "safe flank: opposite-side flank keeps the base reach cap")
    check(fl.pick(TargetRule.SAFE, 0, 1) == 1, "safe flank: when flanking the target, the ship stays to support instead of chasing a 10 s target")
    // ally at 180 deg outside safeFlankRange x engage (gap - r = 800 > 720), even with long-range missiles inside safeReach, doesn't flank
    fl.x[3] = 1900f; fl.y[3] = 0f; fl.reach[3] = 2000f
    near(fl.unflanked(0, 1), 1f, 1e-3f, "safe flank: an ally beyond main dps range (even in missile safeReach) doesn't flank")
    check(fl.pick(TargetRule.SAFE, 0, 1) == 2, "safe flank: distant missile ally lets the ship divert off the wall")
    // pure carrier close at 180 deg doesn't count as flanking
    fl.x[3] = 1750f; fl.y[3] = 0f; fl.reach[3] = 600f; fl.engage[3] = 600f; fl.combat[3] = false
    near(fl.unflanked(0, 1), 1f, 1e-3f, "safe flank: a pure carrier close to the target doesn't flank")
    check(fl.pick(TargetRule.SAFE, 0, 1) == 2, "safe flank: pure carrier on far side still lets the ship divert")
    // battlecarrier (combat = true) counts when within main dps range, not when beyond it
    fl.combat[3] = true
    near(fl.unflanked(0, 1), 0f, 1e-3f, "safe flank: a battlecarrier close to its main dps range flanks")
    check(fl.pick(TargetRule.SAFE, 0, 1) == 1, "safe flank: battlecarrier in main dps range keeps support")
    fl.x[3] = 2200f
    near(fl.unflanked(0, 1), 1f, 1e-3f, "safe flank: a battlecarrier beyond its main dps range doesn't flank")
    fl.x[3] = 5000f; fl.y[3] = 0f
    near(fl.unflanked(0, 1), 1f, 1e-3f, "safe flank: a distant ally outside flankReach of the target doesn't flank it")

    // the verdict (scale 1,000: the tie band is 75)
    check(safeVerdict(false, true, 0.0, 500.0, 0.0, 500.0, 1000f) == SafeVerdict.TROUBLE, "safe verdict: the ship in trouble rejects")
    check(safeVerdict(true, false, 0.0, 500.0, 0.0, 500.0, 1000f) == SafeVerdict.TROUBLE, "safe verdict: new trouble for an ally rejects")
    check(safeVerdict(true, true, 0.0, -200.0, 0.0, 900.0, 1000f) == SafeVerdict.WORSE, "safe verdict: worse than the band rejects, whatever the trade")
    check(safeVerdict(true, true, 0.0, 200.0, 0.0, -100.0, 1000f) == SafeVerdict.KEPT, "safe verdict: better than the band keeps")
    check(safeVerdict(true, true, 0.0, -30.0, 0.0, 300.0, 1000f) == SafeVerdict.KEPT_TIED, "safe verdict: tied, pressure beats idling")
    check(safeVerdict(true, true, 0.0, 30.0, 0.0, 10.0, 1000f) == SafeVerdict.TIED_LOST, "safe verdict: tied, no better trade: the plan stays")
    check(safeVerdict(true, true, 0.0, 0.0, 0.0, 0.0, 1000f, divertedIdle = true) == SafeVerdict.KEPT_TIED,
        "safe verdict: an idle ship diverting to a different target in transit keeps the tie")
    Tuning.set("fluxTieBreak", 0f)
    check(safeVerdict(true, true, 0.0, 30.0, 0.0, 10.0, 1000f) == SafeVerdict.KEPT_TIED &&
        safeVerdict(true, true, 0.0, -30.0, 0.0, 300.0, 1000f) == SafeVerdict.TIED_LOST,
        "safe verdict: tie-break off, net value decides inside the band")
    Tuning.set("fluxTieBreak", 1f)

    // the rule moves never give the safe rule, and exclude SAFE ships from joint reset to CLOSEST
    val rmSearch = Search(useMargin = false)
    check(rmSearch.ruleMoves(listOf("A", "B")).none { m -> TargetRule.SAFE in m.values },
        "safe rule: not one of the rule moves")
    rmSearch.setRule("A", TargetRule.SAFE)
    rmSearch.setRule("B", TargetRule.FOCUS)
    rmSearch.setRule("C", TargetRule.FOCUS)
    val movesWithSafe = rmSearch.ruleMoves(listOf("A", "B", "C"))
    check(movesWithSafe.none { m -> m["A"] == TargetRule.CLOSEST && m.size > 1 },
        "safe rule: ruleMoves excludes SAFE ships from joint CLOSEST snapback") { "$movesWithSafe" }

    safeSearchTest()
    safeSearchAvoidWalledAndLocalScopeTests()
}

/**
 * The whole test in a search: shieldless CAT frigate P just outside the reach of a parked gunship E1 (300 a shot: the
 * trade rule's trouble as soon as P advances on it, its closest enemy), and a parked, unarmed, shielded E2 west of P.
 * P's plan retreats from E1; on the next snapshot (P now retreating, so the retreat is held) the safe test has P advance
 * on E2 instead: no trouble, net value 0 either way (E2's shield takes everything), but P presses E2's shield, so it is
 * kept: P flies the safe rule at E2, published advancing (its retreat time the test's, [Tuning.safeAdvance]).
 */
private fun safeSearchTest() {
    val ships = listOf(ship("P", 0, x = 0f, y = 0f, facing = 0f, gunReach = 700f),
        ship("E1", 1, x = 765f, y = 0f, facing = 180f, maxSpeed = 0f),
        ship("E2", 1, x = -850f, y = 0f, facing = 0f, maxSpeed = 0f))
    val defs = mapOf("P" to safeDefense("P", 0, false, 1000f, 100000f),
        "E1" to safeDefense("E1", 1, true, 100000f, 100000f), "E2" to safeDefense("E2", 1, true, 1000f, 3000f))
    val shooters = listOf(
        SimShooter("P", 0, 0f, 0f, 100000f, 0f, 1f, 0f, FloatArray(6) { 1f }, listOf(safeGun(100f, 10f))),
        SimShooter("E1", 1, 0f, 0f, 100000f, 0f, 1f, 0f, FloatArray(6) { 1f }, listOf(safeGun(300f, 0f))))
    fun snap(t: Float) = Snapshot(t, ships, SimParams(200), emptyMap(), emptyMap(),
        DamageInputs(shooters, emptyList(), emptyList(), defs), setOf("P"))
    fun go(on: Boolean): Triple<Search, Float, Float> {
        Tuning.set("safeRetarget", if (on) 1f else 0f)
        val s = Search(useMargin = false)
        s.run(snap(0f), 24); s.verify(snap(0f), 100)
        val p0 = s.published()["P"]!!
        s.run(snap(0.1f), 24); s.verify(snap(0.1f), 100)
        val p1 = s.published()["P"]!!
        Tuning.set("safeRetarget", 1f)
        return Triple(s, p0, p1)
    }
    val (off, o0, o1) = go(false)
    check(o0 < Tuning.retreatBuffer && o1 < Tuning.retreatBuffer && off.targetOf("P") == "E1",
        "safe search: without the test the ship retreats from its closest enemy") { "published $o0, $o1, target ${off.targetOf("P")}" }
    // the first snapshot's plan retreats (with the test on too: P isn't kept there);
    // on the second P is retreating, its retreat held "now" ([resumeHeld]), and the test releases it
    val (on, p0, p1) = go(true)
    check(p0 < Tuning.retreatBuffer, "safe search: the first snapshot retreats") { "published $p0 ${on.safeStats}" }
    check(on.ruleOf("P") == TargetRule.SAFE && on.targetOf("P") == "E2",
        "safe search: kept, the ship flies the safe rule at the quiet enemy") { "rule ${on.ruleOf("P")} target ${on.targetOf("P")} ${on.safeStats}" }
    check(p1 >= Tuning.retreatBuffer, "safe search: published advancing once kept (the held retreat released)") { "published $p1 ${on.describe("P")}" }
    check((on.safeStats["KEPT_TIED"] ?: 0) + (on.safeStats["KEPT"] ?: 0) >= 1 && (on.safeStats["candsIdle"] ?: 0) >= 1,
        "safe search: counted, an idle candidate kept") { "${on.safeStats}" }
}

/**
 * Verifies the two Persean League trace fixes:
 * 1) `safeTest` skips the walled current enemy even if its isolated `TargetScene.safety` score is lower than alternatives.
 * 2) `keepSafe` scores locally (`coupled[id]`), so an uncoupled noisy/troubled ally in the same 3000-su mega-cluster
 *    cannot veto a clean safe retarget.
 */
private fun safeSearchAvoidWalledAndLocalScopeTests() {
    // E1 is closer and has lower safety cost than E2 (E1 has 500 effHp vs E2 2000 effHp, no extra escorts around E1),
    // yet E1 is deadly to P (300/shot vs P's 100/shot). When P retreats from E1, safeTest must exclude E1 so SAFE picks E2.
    val ships = listOf(
        ship("P", 0, x = 0f, y = 0f, facing = 0f, gunReach = 700f),
        ship("E1", 1, x = 765f, y = 0f, facing = 180f, maxSpeed = 0f),
        ship("E2", 1, x = -900f, y = 0f, facing = 0f, maxSpeed = 0f),
        // Uncoupled far ally Z2 (2400 su north, inside clusterRange=3000) fighting E3 (3200 su north) -> loses/takes trouble
        ship("Z2", 0, x = 0f, y = 2400f, facing = 90f, gunReach = 700f),
        ship("E3", 1, x = 0f, y = 3165f, facing = -90f, maxSpeed = 0f),
    )
    val defs = mapOf(
        "P" to safeDefense("P", 0, false, 1000f, 100000f),
        "E1" to safeDefense("E1", 1, true, 500f, 500f),
        "E2" to safeDefense("E2", 1, true, 2000f, 3000f),
        "Z2" to safeDefense("Z2", 0, false, 1000f, 100000f),
        "E3" to safeDefense("E3", 1, true, 100000f, 100000f),
    )
    val shooters = listOf(
        SimShooter("P", 0, 0f, 0f, 100000f, 0f, 1f, 0f, FloatArray(6) { 1f }, listOf(safeGun(100f, 10f))),
        SimShooter("E1", 1, 0f, 0f, 100000f, 0f, 1f, 0f, FloatArray(6) { 1f }, listOf(safeGun(300f, 0f))),
        SimShooter("Z2", 0, 0f, 0f, 100000f, 0f, 1f, 0f, FloatArray(6) { 1f }, listOf(safeGun(50f, 10f))),
        SimShooter("E3", 1, 0f, 0f, 100000f, 0f, 1f, 0f, FloatArray(6) { 1f }, listOf(safeGun(300f, 0f))),
    )
    fun snap(t: Float) = Snapshot(t, ships, SimParams(200), emptyMap(), emptyMap(),
        DamageInputs(shooters, emptyList(), emptyList(), defs), setOf("P", "Z2"))
    val s = Search(useMargin = false)
    s.run(snap(0f), 24); s.verify(snap(0f), 100)
    s.run(snap(0.1f), 24); s.verify(snap(0.1f), 100)
    check(s.ruleOf("P") == TargetRule.SAFE && s.targetOf("P") == "E2",
        "safe avoid + local scope: skips walled E1 despite lower safety cost and ignores uncoupled Z2") {
        "rule=${s.ruleOf("P")} target=${s.targetOf("P")} stats=${s.safeStats}"
    }
    check(s.published()["P"]!! >= Tuning.retreatBuffer,
        "safe avoid + local scope: P is released to advance on E2") { "${s.describe("P")}" }
}
