package org.starficz.combataitweaks.sim

import org.starficz.combataitweaks.sim.damage.*
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.weapons.*

// Test drivers for live sim parts. Until v3.5 these were methods of the shipped classes (v2's per-branch damage runs
// called them); only the tests still do, so they live here and drive the same live code (Stepper, Gunnery,
// ShooterFlux, FireDiscipline) the vanilla sim steps.

/** Every step of [hits] (sorted by time) through a [DefenseResolver.Stepper] under [plan], then the outcome. */
internal fun DefenseResolver.resolve(
    hits: List<Hit>, plan: ShieldPlan, ownFire: ((Int, FluxGate) -> Unit)? = null, detail: Boolean = true,
): DefenseOutcome {
    val stepper = Stepper(plan, detail)
    var next = 0
    for (i in 0 until stepper.out.steps) {
        val stepEnd = (i + 1) * DT
        stepper.step(i, { if (next < hits.size && hits[next].time < stepEnd) hits[next++] else null }, ownFire)
    }
    return stepper.finish()
}

/**
 * Every weapon of [shooter] at this target whenever it can, on its own flux ([ShooterFlux]): under vanilla's fire
 * [discipline] when given, else until its flux is full.
 */
internal fun FireControl.fire(shooter: SimShooter, timeline: Timeline, discipline: FireDiscipline? = null) {
    if (shooter.owner == targetOwner || shooter.shipId == target.shipId || shooter.weapons.isEmpty()) return
    val steps = targetTimeline.steps
    val maxRange = shooter.maxRange + target.hitRadius + 150f
    val reaches = (0 until steps).any { i ->
        val dx = timeline.x[i] - targetTimeline.x[i]
        val dy = timeline.y[i] - targetTimeline.y[i]
        dx * dx + dy * dy <= maxRange * maxRange
    }
    if (!reaches) return
    val gunnery = Gunnery(shooter, timeline, autoUseSystem = true)
    // the one target is the ship's own target too (the weapon-boost and lidar AIs read it)
    gunnery.shipSink = this
    val gate = ShooterFlux(shooter)
    val enabled = if (discipline != null) BooleanArray(shooter.weapons.size) { true } else null
    val self: (Int) -> FireControl? = { this }
    for (i in 0 until steps) {
        gate.tick(i)
        if (discipline != null && i % FireDiscipline.EVERY_STEPS == 0) {
            discipline.toggle(shooter.weapons, gate, target.hullClass, enabled!!)
        }
        gunnery.step(i, gate, self, enabled)
    }
}

/**
 * The shooter's damage-dealing system ([SimShooter.systemThreat]), worst case: used at the first step it is ready
 * (and the ship can act) with the target inside its threat range and arc, one hit per use ([FireControl.systemHit]);
 * again after each cycle while uses last.
 */
internal fun FireControl.fireSystem(shooter: SimShooter, timeline: Timeline) {
    val sys = shooter.systemThreat ?: return
    if (shooter.owner == targetOwner || shooter.shipId == target.shipId) return
    var next = maxOf(sys.readyIn, shooter.silenceTime)
    var uses = sys.uses
    for (i in 0 until targetTimeline.steps) {
        if (uses <= 0) break
        val time = (i + 1) * DT
        if (time < next) continue
        if (!systemHit(shooter, timeline, i)) continue
        uses--
        next = time + sys.cycle
    }
}
