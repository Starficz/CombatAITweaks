package org.starficz.combataitweaks.sim

// Unit tests for the 2026-11-24 capture fields: objective capture state (ObjectiveInfo.progress..checkIn), ships'
// objective reach / rate and nav bonus (SimShip.objCapRange, objCapRate, navBonus), the strafe maneuver's hidden state
// (VanillaInfo.maneuver, avoidingCollision, strafe), projectile bounds and barrels (SimWeapon.projWidth..barrelIndex),
// the missile hull id (MissileInfo.hullId) and shots' / missiles' width, length and weapon id. Each round-trips through
// the snapshot codec, and an older snapshot (no key) decodes to the default.

import org.starficz.combataitweaks.sim.model.*

private fun <T> roundTrip(x: T, enc: (JsonW, T) -> Unit, dec: (JObj) -> T): Pair<T, String> {
    val json = JsonW().also { enc(it, x) }.sb.toString()
    return dec(JsonR(json).parseObj()) to json
}

/** [json] with the listed top-level keys removed (scalar, string, array-free object or null values). */
private fun drop(json: String, vararg keys: String): String {
    var s = json
    for (k in keys) s = s.replace(Regex(""",?"$k":(null|true|false|"[^"]*"|\{[^}]*\}|[-\dE.]+)"""), "")
    return s.replace("{,", "{")
}

internal fun captureFieldsTests() {
    // objectives
    val obj = ObjectiveInfo("obj1", 100f, -200f, 100, "nav_buoy", "NORMAL", progress = 4.5f, capTime = 10f, capSide = 1,
        capDir = -1f, capRate = 1.5f, checkIn = 0.25f)
    val (bo, oj) = roundTrip(obj, SnapshotCodec::encObjectiveInfo, SnapshotCodec::decObjectiveInfo)
    check(bo.progress == 4.5f && bo.capTime == 10f && bo.capSide == 1 && bo.capDir == -1f && bo.capRate == 1.5f &&
        bo.checkIn == 0.25f && bo.owner == 100 && bo.type == "nav_buoy", "capture fields: objective capture state round-trips")
    val lo = SnapshotCodec.decObjectiveInfo(JsonR(drop(oj, "progress", "capTime", "capSide", "capDir", "capRate", "checkIn")).parseObj())
    check(lo.progress == -1f && lo.capTime == -1f && lo.capSide == -1 && lo.capDir == 0f && lo.capRate == -1f &&
        lo.checkIn == -1f && lo.type == "nav_buoy", "capture fields: an older objective decodes to unknown capture state")

    // ships' objective reach / rate, nav bonus
    val base = ship("A", owner = 0, x = 10f)
    val s = SimShip(base.id, base.owner, base.hullClass, base.collisionRadius, base.x, base.y, base.vx, base.vy, base.facing,
        base.angularVelocity, base.maxSpeed, base.acceleration, base.deceleration, base.turnAcceleration, base.maxTurnRate,
        base.timeMult, base.cruiseSpeed, base.silenceTime, base.hardFluxLevel, base.isPhaseShip, base.system, base.weaponReach,
        base.engagementRange, base.bestFacingOffset, base.maneuverTargetId, base.maneuverRange, base.carrierId, base.wingRange,
        base.parentId, base.moduleOffsetDist, base.moduleOffsetAngle, base.moduleFacingOffset,
        objCapRange = 750f, objCapRate = 2f, navBonus = 15f)
    val (bs, sj) = roundTrip(s, SnapshotCodec::encSimShip, SnapshotCodec::decSimShip)
    check(bs.objCapRange == 750f && bs.objCapRate == 2f && bs.navBonus == 15f, "capture fields: objective reach, rate, nav bonus round-trip")
    val ls = SnapshotCodec.decSimShip(JsonR(drop(sj, "objCapRange", "objCapRate", "navBonus")).parseObj())
    check(ls.objCapRange == -1f && ls.objCapRate == -1f && ls.navBonus == -1f && ls.x == 10f,
        "capture fields: an older ship decodes to unknown objective reach, rate, nav bonus")

    // the strafe maneuver's state
    val strafe = StrafeState(targetId = "T", side = -1f, escapeHeading = 135f, turnDir = 1f, pickFlag = false,
        blockedBehind = true, armorCoin = true, turnToArmor = false, shieldCovers = false, slowLeft = 0.3f,
        slowInterval = 0.8f, orbitLeft = 0.1f, orbitInterval = 0.25f)
    fun vi(m: String, avc: Boolean, st: StrafeState?) = VanillaInfo(personality = "steady", recklessMode = false,
        weapons = emptyList(), threatRange = 1500f, projectileSpeed = 300f, automated = false, flags = emptyList(),
        maneuver = m, avoidingCollision = avc, strafe = st)
    val (bv, vj) = roundTrip(vi("StrafeTargetManeuverV2", true, strafe), SnapshotCodec::encVanillaInfo, SnapshotCodec::decVanillaInfo)
    val bst = bv.strafe
    check(bv.maneuver == "StrafeTargetManeuverV2" && bv.avoidingCollision && bst != null && bst.targetId == "T" &&
        bst.side == -1f && bst.escapeHeading == 135f && bst.turnDir == 1f && !bst.pickFlag && bst.blockedBehind &&
        bst.armorCoin && !bst.turnToArmor && !bst.shieldCovers && bst.slowLeft == 0.3f && bst.slowInterval == 0.8f &&
        bst.orbitLeft == 0.1f && bst.orbitInterval == 0.25f, "capture fields: the strafe state round-trips")
    val noEscape = StrafeState(null, 0f, Float.NaN, 0f, true, false, false, true, true)
    val (bn, _) = roundTrip(vi("", false, noEscape), SnapshotCodec::encVanillaInfo, SnapshotCodec::decVanillaInfo)
    check(bn.strafe?.escapeHeading?.isNaN() == true && bn.strafe?.targetId == null && bn.strafe?.slowLeft == -1f &&
        bn.strafe?.turnToArmor == true, "capture fields: a strafe without escape heading or target round-trips")
    val lv = SnapshotCodec.decVanillaInfo(JsonR(drop(vj, "maneuver", "avoidingCollision", "strafe")).parseObj())
    check(lv.maneuver == "" && !lv.avoidingCollision && lv.strafe == null && lv.personality == "steady",
        "capture fields: an older vanilla info decodes to no maneuver, no avoidance, no strafe")
    val (bnull, _) = roundTrip(vi("O0oO", false, null), SnapshotCodec::encVanillaInfo, SnapshotCodec::decVanillaInfo)
    check(bnull.strafe == null && bnull.maneuver == "O0oO", "capture fields: no strafe round-trips as none")

    // weapons: projectile bounds, barrels
    val w = SimWeapon(
        mountX = 0f, mountY = 0f, slotAngle = 0f, arc = 30f, turnRate = 90f, angle = 0f, range = 700f, mode = FireMode.PROJECTILE,
        damage = 100f, emp = 0f, kind = DamageKind.KINETIC, softFlux = false, chargeUp = 0f, burstSize = 1, burstDelay = 0f,
        burstDuration = 0f, cooldown = 1f, fluxCost = 0f, phase = WeaponPhase.READY, phaseTimeLeft = 0f, shotsLeftInBurst = 0,
        disabledFor = 0f, ammo = -1, maxAmmo = 0, ammoPerSecond = 0f, reloadSize = 0f, speed = 900f, spread = 0f,
        conservative = false, noAim = false, missile = null, sustainedDps = 100f,
        projWidth = 12f, projLength = 40f, barrelMode = "ALTERNATING", barrelIndex = 2,
    )
    val (bw, wj) = roundTrip(w, SnapshotCodec::encSimWeapon, SnapshotCodec::decSimWeapon)
    check(bw.projWidth == 12f && bw.projLength == 40f && bw.barrelMode == "ALTERNATING" && bw.barrelIndex == 2,
        "capture fields: projectile bounds and barrels round-trip")
    val lw = SnapshotCodec.decSimWeapon(JsonR(drop(wj, "projWidth", "projLength", "barrelMode", "barrelIndex")).parseObj())
    check(lw.projWidth == 0f && lw.projLength == 0f && lw.barrelMode == "" && lw.barrelIndex == -1 && lw.speed == 900f,
        "capture fields: an older weapon decodes to no bounds, unknown barrels")

    // missiles: the hull id survives the launcher's boosts; in-flight missiles and shots carry their weapon
    val mi = MissileInfo(maxSpeed = 100f, acceleration = 50f, maxTurnRate = 0f, turnAcceleration = 0f, launchSpeed = 0f,
        maxFlightTime = 20f, flameoutTime = 0f, fadeTime = 0.5f, armingTime = 0f, noCollisionWhileFading = false,
        reduceDamageWhileFading = false, isMine = true, spriteW = 20f, spriteH = 30f, hullId = "minelayer_mine_heavy")
    check(mi.withMaxSpeed(200f).hullId == "minelayer_mine_heavy" &&
        mi.withBoost(Bonus(percent = 10f), Bonus(percent = 10f)).hullId == "minelayer_mine_heavy",
        "capture fields: the missile hull id survives the launcher's boosts")
    val im = InFlightMissile(0f, 0f, 0f, 0f, 0f, 0f, 1, 500f, 0f, DamageKind.HIGH_EXPLOSIVE, false, mi, 1f, null, weaponId = "minelayer2")
    val (bm, mj) = roundTrip(im, SnapshotCodec::encInFlightMissile, SnapshotCodec::decInFlightMissile)
    check(bm.weaponId == "minelayer2" && bm.info.hullId == "minelayer_mine_heavy", "capture fields: in-flight missile weapon and hull ids round-trip")
    val lm = SnapshotCodec.decInFlightMissile(JsonR(drop(mj.replace(",\"hullId\":\"minelayer_mine_heavy\"", ""), "weaponId")).parseObj())
    check(lm.weaponId == "" && lm.info.hullId == "" && lm.info.spriteW == 20f, "capture fields: an older missile decodes to unknown ids")
    val shot = InFlightShot(0f, 0f, 900f, 0f, 1, 100f, 100f, 0f, DamageKind.KINETIC, Delivery.PROJECTILE, false, 1f,
        width = 12f, length = 40f, weaponId = "heavymg")
    val (bsh, shj) = roundTrip(shot, SnapshotCodec::encInFlightShot, SnapshotCodec::decInFlightShot)
    check(bsh.width == 12f && bsh.length == 40f && bsh.weaponId == "heavymg", "capture fields: shot bounds and weapon round-trip")
    val lsh = SnapshotCodec.decInFlightShot(JsonR(drop(shj, "width", "length", "weaponId")).parseObj())
    check(lsh.width == 0f && lsh.length == 0f && lsh.weaponId == "" && lsh.vx == 900f, "capture fields: an older shot decodes to unknown bounds")
}
