package org.starficz.combataitweaks

import com.fs.starfarer.api.combat.CombatEngineAPI
import com.fs.starfarer.api.combat.DamagingProjectileAPI
import com.fs.starfarer.api.combat.MissileAPI
import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.combat.WeaponAPI
import org.starficz.combataitweaks.sim.model.ShipFit
import com.fs.starfarer.api.loading.MissileSpecAPI
import org.starficz.combataitweaks.plan.Search
import org.starficz.combataitweaks.planner.Orders
import org.starficz.combataitweaks.sim.model.Snapshot

/**
 * The seam for local development tooling (battle traces, the flight recorder, the tuning harness, dev-only capture
 * fields). CAT itself does no dev work: everything here is null in play, so the runtime pays one null check per call
 * site. A dev mod sets these at load (its ModPlugin.onApplicationLoad).
 */
object CatDevHooks {
    /** Frame, snapshot, sim and orders callbacks; null: none (play). */
    @JvmStatic @Volatile var listener: CatDevListener? = null
    /** Dev-only snapshot fields; null: they stay at their defaults (play). */
    @JvmStatic @Volatile var capture: CatDevCapture? = null

    /** Whether the frame AI keeps its trace state ([org.starficz.combataitweaks.frame.FrameAI.traceMove] and the rest). */
    @JvmStatic val tracing: Boolean get() = listener != null
}

/**
 * Callbacks from CAT into a dev mod. Main thread unless noted. Defaults do nothing, so a listener overrides only what
 * it needs.
 */
interface CatDevListener {
    /** Every unpaused combat frame, after the planner (CatCombatPlugin.advance). */
    fun frame(engine: CombatEngineAPI) {}

    /**
     * A battle without CAT ships: whether a snapshot should be captured now anyway ([snapshot] then gets it), so the
     * same ships can be replayed under vanilla's AI. False: none (the capture history isn't kept either).
     */
    fun wantsVanillaSnapshot(now: Float): Boolean = false

    /** After each live snapshot capture, with the game time it was taken at. */
    fun snapshot(engine: CombatEngineAPI, snap: Snapshot, now: Float) {}

    /** Planner thread: one sim of [snap] ran ([step]: its kind, results, branches and rules). */
    fun sim(snap: Snapshot, step: Search.Step) {}

    /** Planner thread: the search of the snapshot taken at [snapTime] confirmed a branch switch or a target-rule move. */
    fun branchSwitch(snapTime: Float) {}

    /** New orders reached the main thread. */
    fun orders(engine: CombatEngineAPI, now: Float, orders: Orders) {}
}

/**
 * Dev-only snapshot fields: no sim or planner reader, kept in the model (older snapshots decode them) and filled only
 * when a dev mod sets [CatDevHooks.capture]. Main thread. Each returns the field's "unknown" default when it can't tell.
 */
interface CatDevCapture {
    /** [org.starficz.combataitweaks.sim.model.SimWeapon.barrelMode]. */
    fun barrelMode(w: WeaponAPI): String = ""
    /** [org.starficz.combataitweaks.sim.model.SimWeapon.barrelIndex]. */
    fun barrelIndex(w: WeaponAPI): Int = -1
    /** [org.starficz.combataitweaks.sim.model.SimWeapon.projWidth] / projLength, from its spec. */
    fun projWidth(w: WeaponAPI): Float = 0f
    fun projLength(w: WeaponAPI): Float = 0f
    /** [org.starficz.combataitweaks.sim.model.InFlightShot.width], length and weaponId. */
    fun shotWidth(p: DamagingProjectileAPI): Float = 0f
    fun shotLength(p: DamagingProjectileAPI): Float = 0f
    fun shotWeaponId(p: DamagingProjectileAPI): String = ""
    /** [org.starficz.combataitweaks.sim.model.InFlightMissile.weaponId]. */
    fun missileWeaponId(m: MissileAPI): String = ""
    /** [org.starficz.combataitweaks.sim.model.MissileInfo.hullId]. */
    fun missileHullId(spec: MissileSpecAPI): String = ""
    /** [org.starficz.combataitweaks.sim.model.SimDefense.fit]: hull, officer, skills, hullmods (null: none). */
    fun fit(ship: ShipAPI): ShipFit? = null
}
