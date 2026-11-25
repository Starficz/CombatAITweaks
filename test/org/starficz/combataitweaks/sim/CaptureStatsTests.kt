package org.starficz.combataitweaks.sim

// Unit tests for the 2026-11-25 capture additions: the ship statistics' sample buffers (VanillaInfo.stats,
// StatHistoryState) and the in-burst next-shot timer (SimWeapon.burstNextShot), with their pure helpers
// (CaptureMath). Each round-trips through the snapshot codec, and an older snapshot (no key) decodes to the default.

import org.starficz.combataitweaks.sim.model.*

private fun withoutKeys(json: String, vararg keys: String): String {
    var s = json
    for (k in keys) s = s.replace(Regex(""",?"$k":(null|true|false|"[^"]*"|\{[^}]*\}|\[[^\]]*\]|[-\dE.]+)"""), "")
    return s.replace("{,", "{")
}

internal fun captureStatsTests() {
    // the burst timer: cooling down at 40% of a 0.2 s delay -> 0.12 s left; just fired -> the whole delay; else the next frame
    near(CaptureMath.burstNextShot(CaptureMath.TIMER_COOLDOWN, 0.4f, 0.2f), 0.12f, 1e-5f, "capture stats: burst cooling down -> rest of the delay")
    check(CaptureMath.burstNextShot(CaptureMath.TIMER_FIRED, 0f, 0.2f) == 0.2f, "capture stats: burst shot this frame -> the whole delay")
    check(CaptureMath.burstNextShot(CaptureMath.TIMER_IDLE, 0f, 0.2f) == 0f &&
        CaptureMath.burstNextShot(CaptureMath.TIMER_CHARGING, 0.5f, 0.2f) == 0f, "capture stats: burst idle or charging -> fires next frame")
    check(CaptureMath.burstNextShot(CaptureMath.TIMER_COOLDOWN, 1.5f, 0.2f) == 0f, "capture stats: progress past 1 clamps to 0 left")

    // aligned series: cut to the shortest from the newest end
    val al = CaptureMath.newestAligned(listOf(floatArrayOf(1f, 2f, 3f), floatArrayOf(5f, 6f)))
    check(al[0].contentEquals(floatArrayOf(2f, 3f)) && al[1].contentEquals(floatArrayOf(5f, 6f)), "capture stats: series aligned to the newest common samples")
    check(CaptureMath.newestAligned(emptyList()).isEmpty(), "capture stats: no series -> none")
    check(CaptureMath.statsPlausible(floatArrayOf(0.8f, 1.2f), floatArrayOf(0f, 1f)), "capture stats: tracker intervals and 0/1 backing are plausible")
    check(!CaptureMath.statsPlausible(floatArrayOf(0.8f, 0.3f), floatArrayOf(0f, 1f)), "capture stats: a duration outside 0.75-1.25 is not")
    check(!CaptureMath.statsPlausible(floatArrayOf(1f), floatArrayOf(0.4f)), "capture stats: a backing sample of 0.4 is not")

    // the statistics round-trip on VanillaInfo; an older vanilla info has none
    val st = StatHistoryState(dur = floatArrayOf(0.9f, 1.1f, 1.25f), backing = floatArrayOf(0f, 1f, 1f),
        nearest = floatArrayOf(800f, 760f, 3000f), flux = floatArrayOf(0.1f, 0.2f, 0.3f), hard = floatArrayOf(0f, 0.05f, 0.1f),
        taken = floatArrayOf(0f, 120.5f, 0f), dealt = floatArrayOf(300f, 0f, 45f), nextIn = 0.35f, takenPending = 12f, dealtPending = 7.5f)
    val v = VanillaInfo(personality = "steady", recklessMode = false, weapons = emptyList(), threatRange = 1500f,
        projectileSpeed = 300f, automated = false, flags = emptyList(), stats = st)
    val vj = JsonW().also { SnapshotCodec.encVanillaInfo(it, v) }.sb.toString()
    val b = SnapshotCodec.decVanillaInfo(JsonR(vj).parseObj()).stats
    check(b != null && b.size == 3 && b.dur.contentEquals(st.dur) && b.backing.contentEquals(st.backing) &&
        b.nearest.contentEquals(st.nearest) && b.flux.contentEquals(st.flux) && b.hard.contentEquals(st.hard) &&
        b.taken.contentEquals(st.taken) && b.dealt.contentEquals(st.dealt) && b.nextIn == 0.35f &&
        b.takenPending == 12f && b.dealtPending == 7.5f, "capture stats: the statistics round-trip")
    val e = VanillaInfo(personality = "steady", recklessMode = false, weapons = emptyList(), threatRange = 1500f,
        projectileSpeed = 300f, automated = false, flags = emptyList(), stats = StatHistoryState())
    val be = SnapshotCodec.decVanillaInfo(JsonR(JsonW().also { SnapshotCodec.encVanillaInfo(it, e) }.sb.toString()).parseObj()).stats
    check(be != null && be.size == 0 && be.nextIn == -1f, "capture stats: statistics without samples round-trip as empty")
    val old = SnapshotCodec.decVanillaInfo(JsonR(withoutKeys(vj, "stats")).parseObj())
    check(old.stats == null && old.personality == "steady", "capture stats: an older vanilla info decodes to no statistics")
    val oldInner = SnapshotCodec.decStatHistoryState(JsonR("{}").parseObj())
    check(oldInner.size == 0 && oldInner.nextIn == -1f && oldInner.takenPending == 0f, "capture stats: an empty statistics object decodes to the defaults")

    // the burst timer on SimWeapon
    val w = SimWeapon(
        mountX = 0f, mountY = 0f, slotAngle = 0f, arc = 30f, turnRate = 90f, angle = 0f, range = 700f, mode = FireMode.PROJECTILE,
        damage = 100f, emp = 0f, kind = DamageKind.KINETIC, softFlux = false, chargeUp = 0f, burstSize = 4, burstDelay = 0.2f,
        burstDuration = 0f, cooldown = 1f, fluxCost = 0f, phase = WeaponPhase.FIRING, phaseTimeLeft = 0f, shotsLeftInBurst = 3,
        disabledFor = 0f, ammo = -1, maxAmmo = 0, ammoPerSecond = 0f, reloadSize = 0f, speed = 900f, spread = 0f,
        conservative = false, noAim = false, missile = null, sustainedDps = 100f, burstNextShot = 0.12f,
    )
    val wj = JsonW().also { SnapshotCodec.encSimWeapon(it, w) }.sb.toString()
    check(SnapshotCodec.decSimWeapon(JsonR(wj).parseObj()).burstNextShot == 0.12f, "capture stats: the burst timer round-trips")
    val ow = SnapshotCodec.decSimWeapon(JsonR(withoutKeys(wj, "burstNextShot")).parseObj())
    check(ow.burstNextShot == -1f && ow.burstSize == 4, "capture stats: an older weapon decodes to no burst timer")
}
