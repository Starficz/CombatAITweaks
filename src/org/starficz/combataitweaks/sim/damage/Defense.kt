package org.starficz.combataitweaks.sim.damage

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import org.starficz.combataitweaks.sim.*
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.weapons.*

/** How the protected ship uses its shield in one resolution. */
enum class ShieldPlan {
    /** Vanilla-like: the shield is up whenever it can be (not venting, not overloaded). */
    NORMAL,
    /**
     * Vent at t = 0 and keep the shield down for the whole horizon. The vent decision reads this only over its own
     * vent window W (time to vent + shield raise + buffer, from the live flux), so how long the vent would last at
     * the snapshot's flux doesn't matter; that flux can be out of date (a ship at 0 flux in the snapshot would
     * otherwise not "vent" at all and its shield would block everything).
     */
    VENT_NOW,
}

/** What the hits did to the protected ship, per simulation step (index i = state at (i + 1) * DT). */
class DefenseOutcome(val steps: Int, detail: Boolean = true) {
    val flux = FloatArray(steps)
    val hardFlux = FloatArray(steps)
    /**
     * With [detail] only (the trace, the overlay and the tests read these; the decisions don't): [shieldUp],
     * [moduleHullLost], [shieldFlux] and [potentialFlux] are empty otherwise. [potentialFluxEnd] is always kept.
     */
    val shieldUp = BooleanArray(if (detail) steps else 0)
    /** Cumulative hull lost by the ship itself (modules excluded). */
    val hullLost = FloatArray(steps)
    /** Cumulative hull lost by its modules. */
    val moduleHullLost = FloatArray(if (detail) steps else 0)
    /**
     * Largest drop of regional armor (vanilla's 21-cell armor value at a hit point) so far, in armor-rating units:
     * 0 = untouched, the armor rating = stripped bare somewhere.
     */
    val armorLost = FloatArray(steps)
    /**
     * Cumulative armor points the grid lost (the cells' sum, modules excluded): the game's
     * ApplyDamageResultAPI.totalDamageToArmor, the trace's `ar`, so the replay compares armor in the same unit (n63:
     * [armorLost]'s worst-region drop read as half the real armor loss on both sides; a unit difference, not a miss).
     */
    val armorHpLost = FloatArray(steps)
    /** Cumulative flux the shield actually took. */
    val shieldFlux = FloatArray(if (detail) steps else 0)
    /**
     * Cumulative flux every hit (except conservative ones) would put on the shield if it blocked it, whatever the
     * shield really did. v1's thresholds read this until milestone 3 replaces them.
     */
    val potentialFlux = FloatArray(if (detail) steps else 0)
    /** With [detail]: cumulative flux its own weapons spent, and its shield upkeep (the flux accounting's audit). */
    val fireFlux = FloatArray(if (detail) steps else 0)
    val upkeepFlux = FloatArray(if (detail) steps else 0)
    /** [potentialFlux] at the end of the horizon. */
    var potentialFluxEnd = 0f
    /** [shieldFlux] at the end of the horizon (always kept: the fleet plan's score reads it). */
    var shieldFluxEnd = 0f
    /**
     * The flux each shooter's hits put on this ship's shield over the run (source id -> one float, summed in place),
     * hits the shield took only (not the hits on armor or hull, which the net value's dealt already credits): the
     * flux trade's credit ([org.starficz.combataitweaks.plan.Judge.fluxTrade]).
     */
    val shieldBy = HashMap<String, FloatArray>()
    /** First overload: start time and duration (-1 = none). */
    var overloadStart = -1f
    var overloadDuration = 0f
    /** Raw damage that landed while its shield was up, and of that what missed the shield (outside the arc). */
    var rawShieldUp = 0f
    var rawArcMiss = 0f
    /** Of [rawArcMiss], what came from inside the full arc (the shield still unfolding). */
    var rawArcMissUnfold = 0f
    /**
     * The shield-raise audit (diagnostic, the facing audit's REPLAY_FACINGDUMP; [org.starficz.combataitweaks.sim.SimDebug.diagnostics]
     * runs only, zero in the game): raises in the run by kind
     * ([RAISE_PRE] nothing landed in the second before, [RAISE_REACTIVE] something did, [RAISE_VENT] within 0.25 s of
     * a vent, [RAISE_OVERLOAD] of an overload, [RAISE_INITIAL] the snapshot's own shield still unfolding), steps with
     * the shield up, and the
     * raw landing during each raise's unfold (raise to raise + unfold time, while up), all of it and what missed.
     */
    val raises = if (detail || SimDebug.diagnostics) IntArray(5) else EMPTY_INTS
    var upSteps = 0
    val rawUnfold = if (detail || SimDebug.diagnostics) FloatArray(5) else EMPTY_FLOATS
    val missUnfold = if (detail || SimDebug.diagnostics) FloatArray(5) else EMPTY_FLOATS
    /**
     * Up episodes that started and ended in the run, by length in 0.5 s bins (the last bin 6 s and over); and the CAT
     * shield rule's reason per step ([org.starficz.combataitweaks.sim.SimDebug.shieldWhy] runs only: down by a bleed,
     * held, forecast, beam, queued hit, missile, snapshot shot, nothing: down).
     */
    val upEpisodes = if (detail || SimDebug.diagnostics) IntArray(13) else EMPTY_INTS
    val upWhy = if (detail || SimDebug.diagnostics || SimDebug.shieldWhy) IntArray(8) else EMPTY_INTS
    /** A vent within the run (a scheduled one, [DefenseResolver.resolve]'s ventAt): when it started and ended, or -1. */
    var ventStart = -1f
    var ventEnd = -1f
    /** When a pre-existing vent at t = 0 ended, or -1 if none or still venting at horizon. */
    var initVentEnd = -1f
    /** First time hull (not armor) took damage, or -1. */
    var firstHullDamage = -1f
    /**
     * Times (in order) of the hits the shield covered: taken on it, or held back by a conservative shooter until it
     * drops. With the shield down they would land on armor (plan §13.9). Only up to the first one after
     * [SHIELD_HIT_HORIZON]: the shield decision asks for the next one within half a second of the snapshot.
     */
    val shieldHitTimes = FloatList()

    fun at(time: Float): Int = ((time / DT).toInt() - 1).coerceIn(0, steps - 1)

    companion object {
        const val SHIELD_HIT_HORIZON = 3f
        const val RAISE_PRE = 0
        const val RAISE_REACTIVE = 1
        const val RAISE_VENT = 2
        const val RAISE_INITIAL = 3
        const val RAISE_OVERLOAD = 4
        private val EMPTY_INTS = IntArray(0)
        private val EMPTY_FLOATS = FloatArray(0)
    }
}

/**
 * Applies a branch's [hits] to the protected ship's defences in time order (plan §6.3 to §6.5a).
 *
 * @param facing the protected ship's facing per step (its branch timeline).
 * @param omniFacing where an omni shield points per step (NaN = keep its current offset from the ship's facing).
 * @param moduleTimelines positions of the ship's modules per step, by module id.
 */
class DefenseResolver(
    private val defense: SimDefense,
    private val rules: DamageRules,
    private val timeline: Timeline,
    private val omniFacing: FloatArray,
    private val moduleTimelines: Map<String, Timeline>,
    /** Armor grid copies come from here when given (a lean run). */
    private val scratch: Scratch? = null,
    /** The branch's own system for this ship, in place of the captured one (null: as captured). */
    private val ownSystem: SystemPlan? = null,
    /** Spread hits from one direction over lanes across the hull ([SimDefense.laneCells]); false: one cell per ray. */
    private val spreadHits: Boolean = false,
    /** The shooters whose stats or listeners act on their hits here, by ship id ([SourceMods.map]); null: none. */
    private val sources: Map<String, SourceMods>? = null,
) {
    /**
     * The ship's defences one step at a time, for simulations that decide as they go (the vanilla sim, VanillaSim.kt):
     * each [step] takes the hits landing in it, runs the ship's own fire on its flux, and advances its defences. The
     * ship's state between steps is readable ([flux], [overloadLeft], ...) and it is the ship's [FluxGate].
     */
    inner class Stepper(
        plan: ShieldPlan, private val detail: Boolean = true,
        private val ventAt: Float = NEVER,
        /** The scheduled vent ([ventAt]) is skipped when the flux is under this share of the max then (nothing to vent). */
        private val ventMinFlux: Float = 0f,
        private val ventNow: Boolean = false,
    ) {
        val out = DefenseOutcome(timeline.steps, detail)
        private val state = State(defense, rules, scratch,
            if (ownSystem != null) ownSystem.system else defense.system, spreadHits)
        private val modules = defense.modules.map { State(it, rules, scratch, spreadHits = spreadHits) }
        private val held = ArrayList<Hit>()
        private var scheduledVent = false
        private var startedScheduledVent = false
        private var inInitVent = defense.isVenting
        private var triggeredVentNow = false
        private var startedVentNow = false
        /** The ship's time mult this step (a phase ship's changes as it cloaks; [VanillaSim] sets it). */
        var tm = defense.timeMult

        init { if (plan == ShieldPlan.VENT_NOW) state.startVent() }

        val gate: FluxGate get() = state
        val flux get() = state.flux
        val hardFlux get() = state.hardFlux
        val maxFlux get() = defense.maxFlux
        val hull get() = state.hull
        val venting get() = state.venting
        val overloadLeft get() = state.overloadLeft
        val shieldUp get() = state.shieldUpNow()
        /** Largest regional armor drop so far, in armor-rating units ([DefenseOutcome.armorLost]). */
        val armorLostMax get() = state.armorLostMax
        /** The live armor grid's cells (layout of [SimDefense.armor]); null without armor. Read-only for callers. */
        val armorCells: FloatArray? get() = state.grid?.cells
        /** The live armor grid itself (its [ArmorGrid.version] counts its changes); null without armor. */
        val armorGrid: ArmorGrid? get() = state.grid
        /**
         * Damage it took after reductions so far, vanilla's ship-statistics units: shield damage (flux) + armor points
         * + hull (ApplyDamageResult totals, combat/entities/I.java:65-70, Ship.java:4345, RC7); modules excluded.
         */
        val damageTaken get() = state.shieldFluxTaken + state.armorHpLost + (defense.hull - state.hull)
        /** The flux [hit] would put on the shield if the shield took it. */
        fun shieldFluxOf(hit: Hit): Float = state.shieldFluxOf(hit)
        /** Seconds the vent still needs (flux / vent rate) while venting, else 0. */
        val ventLeft get() = if (state.venting) state.flux / defense.ventRate.coerceAtLeast(1f) else 0f

        /** Phased (the vanilla sim's phase AI): hits pass through, no fire or shield, [phaseUpkeep] flux/s. */
        var phased: Boolean
            get() = state.phased
            set(v) { state.phased = v }
        var phaseUpkeep: Float
            get() = state.phaseUpkeep
            set(v) { state.phaseUpkeep = v }
        /** The cloak's flux is hard flux; hard flux doesn't dissipate while phased ([PhaseInfo.hardFlux], ...). */
        var phaseHardFlux: Boolean
            get() = state.phaseHardFlux
            set(v) { state.phaseHardFlux = v }
        var phaseNoHardDissipation: Boolean
            get() = state.phaseNoHardDissipation
            set(v) { state.phaseNoHardDissipation = v }

        /** A multiplier on all damage it takes (shield, armor, hull) from an enemy's system: an entropy amplifier's x1.3. */
        var takenMult: Float
            get() = state.takenMult
            set(v) { state.takenMult = v }

        /** Adds flux now (a phase cloak's cost per use), up to the max; [hard]: as hard flux. */
        fun addFlux(f: Float, hard: Boolean = false) {
            val added = min(f, max(0f, defense.maxFlux - state.flux))
            state.flux += added
            if (hard) state.hardFlux = min(state.hardFlux + added, state.flux)
            if (f > 0f) state.noteRise()
        }

        /** The highest flux right after an increase in the last step, or -1 (the zero-flux boost's reset). */
        val risePeak: Float get() = state.risePeak

        /** The ship's AI holds its shield down (the vanilla sim's shield AI, docs/vanilla-ai/shields.md). */
        var shieldDown: Boolean
            get() = state.aiDown
            set(v) { state.aiDown = v }

        /** Ties the shooter's weapon k ([SimWeapon.slotId]) to its component health ([weaponDisabled]). */
        fun bindWeapons(weapons: List<SimWeapon>) = state.bindWeapons(weapons)
        /** Whether weapon k of its shooter is disabled by damage now (Ship.java:4649-4684, ship/A.java). */
        fun weaponDisabled(k: Int): Boolean = state.weaponDisabled(k)
        /** Some weapon has been disabled at some point (at the snapshot or since): [weaponDisabled] is worth asking. */
        val weaponsHit: Boolean get() = state.weaponsHit
        /** Engine damage's cut to its speed, acceleration and turning (1 - disabled share, H.java:419-440), 0 flamed out. */
        val engineMult: Float get() = state.engineMult
        /** The share of its engines' thrust disabled now (ShipEngineController.computeDisabledFraction; 0 without engines). */
        val engineDisabledShare: Float get() = state.engineDisabledShare()
        /**
         * An interdictor array's hit (InterdictorArrayStats.apply at full effect): its working engines, in an order rolled
         * from [seed] (vanilla shuffles them), disabled while their contributions sum to at most [limit] (the engine
         * controller's flameout fraction, 0.5; 1 for a fighter or drone); none fitting, one engine. They repair as damage.
         */
        fun interdict(limit: Float, seed: Int) = state.interdict(limit, seed)
        /** The shield's active arc now (arc x unfold; 0 down). */
        val activeArc: Float get() = if (state.shieldUpNow()) defense.shieldArc * state.unfold else 0f
        /** The shield is idle: not up and out of its OUT state (the shield tracker, I.java:22: 0.35 s after a drop). */
        val shieldIdle: Boolean get() = !state.shieldUpNow() && state.time >= state.outUntil

        /** Starts a vent now (the vanilla sim's vent decision): the shield comes back once the flux has drained. */
        fun vent(record: Boolean = false) {
            if (!state.venting && state.overloadLeft <= 0f) {
                if (record && out.ventStart < 0f) startedScheduledVent = true
                state.startVent(hold = false)
            }
        }

        /** The ship switches [system] on now for [engineSeconds] (a damper used during the run). */
        fun useSystem(system: DefenseSystem, engineSeconds: Float) {
            state.used = system
            state.usedUntil = state.time / state.def.timeMult + engineSeconds
        }

        /**
         * Ends the system captured on at the snapshot now (the vanilla sim's own model of that system takes over
         * through [useSystem]: a fortress shield's AI toggling it off, its stages).
         */
        fun endCapturedSystem() { state.cutCaptured() }

        /** Overloads it now for [base] s of base duration (a quantum disruptor's hit). */
        fun forceOverload(base: Float) = state.forceOverload(base, state.time)

        /** A defensive system in force now (captured or used). */
        val systemOn: Boolean get() = state.sysOn()

        /** Step [i]: hits from [landing] (each call the next hit landing in this step, or null), then own fire. */
        fun step(i: Int, landing: () -> Hit?, ownFire: ((Int, FluxGate) -> Unit)? = null) {
            val stepEnd = (i + 1) * DT
            state.risePeak = -1f
            // a vent the system held back starts as soon as the system ends
            if (state.ventPending && !state.ventBlocked()) state.startVent(state.pendingHold)
            if (ventNow && !triggeredVentNow) {
                triggeredVentNow = true
                if (!state.venting && state.overloadLeft <= 0f && state.flux >= ventMinFlux * defense.maxFlux) {
                    startedVentNow = true
                    state.startVent(hold = false)
                }
            }
            if (!scheduledVent && stepEnd > ventAt) {
                scheduledVent = true
                if (!state.venting && state.overloadLeft <= 0f && state.flux >= ventMinFlux * defense.maxFlux) {
                    startedScheduledVent = true
                    state.startVent(hold = false)
                }
            }
            val ventingBefore = state.venting
            val wasUp = state.shieldUpNow()
            while (true) {
                val hit = landing() ?: break
                applyHit(hit, i, state, modules, held, out)
            }
            if (ownFire != null) ownFire(i, state)
            state.advance(DT * tm)
            if (org.starficz.combataitweaks.sim.SimDebug.diagnostics) state.auditStep(out)
            if (inInitVent && !state.venting) {
                inInitVent = false
                out.initVentEnd = stepEnd
            }
            if (startedVentNow || startedScheduledVent) {
                if (state.venting && out.ventStart < 0f) out.ventStart = stepEnd - DT
                if (ventingBefore && !state.venting && out.ventStart >= 0f && out.ventEnd < 0f) out.ventEnd = stepEnd
            }
            out.flux[i] = state.flux
            out.hardFlux[i] = state.hardFlux
            if (detail) out.shieldUp[i] = state.shieldUpNow()
            out.hullLost[i] = defense.hull - state.hull
            if (detail) {
                var moduleLost = 0f
                for (k in modules.indices) moduleLost += modules[k].def.hull - modules[k].hull
                out.moduleHullLost[i] = moduleLost
                out.shieldFlux[i] = state.shieldFluxTaken
                out.potentialFlux[i] = state.potentialFlux
                out.fireFlux[i] = state.fireSpent
                out.upkeepFlux[i] = state.upkeepSpent
            }
            out.armorLost[i] = state.armorLostMax
            out.armorHpLost[i] = state.armorHpLost
            if (state.overloadedAt >= 0f && out.overloadStart < 0f) {
                out.overloadStart = state.overloadedAt
                out.overloadDuration = state.overloadTotal / tm
            }
            // the shield just dropped (overload, vent): conservative shots held for this moment now fire
            if (wasUp && !state.shieldUpNow() && held.isNotEmpty()) {
                val release = ArrayList(held)
                held.clear()
                for (h in release) applyHit(h, i, state, modules, held, out, forceUnheld = true)
            }
        }

        fun finish(): DefenseOutcome {
            out.potentialFluxEnd = state.potentialFlux
            out.shieldFluxEnd = state.shieldFluxTaken
            return out
        }
    }

    private fun applyHit(
        hit: Hit, i: Int, state: State, modules: List<State>, held: MutableList<Hit>, out: DefenseOutcome,
        forceUnheld: Boolean = false,
    ) {
        if (state.phased) return
        val px = timeline.x[i]; val py = timeline.y[i]
        val facing = timeline.facing[i]
        val bearing = angleOf(hit.fromX - px, hit.fromY - py)

        state.shieldFacing = when (defense.shield) {
            ShieldKind.OMNI -> if (omniFacing[i].isNaN()) normalizeAngle(facing + defense.shieldOffset) else omniFacing[i]
            else -> normalizeAngle(facing + defense.shieldOffset)
        }

        val shieldFlux = state.shieldFluxOf(hit)
        if (!hit.conservative) {
            state.potentialFlux += shieldFlux
        }
        val covers = state.shieldCovers(bearing, 0f)
        if (org.starficz.combataitweaks.sim.SimDebug.diagnostics) state.auditHit(hit, covers, out)

        if (covers) {
            val times = out.shieldHitTimes
            if (!forceUnheld && (times.size == 0 || times[times.size - 1] <= DefenseOutcome.SHIELD_HIT_HORIZON)) {
                times += hit.time
            }
            if (hit.conservative && !forceUnheld) {
                held += hit
                return
            }
            out.rawShieldUp += hit.damage
            org.starficz.combataitweaks.sim.SimDebug.downRaw?.let { m ->
                if (state.sysEffect()) m.getOrPut(defense.shipId + "|blkSys") { FloatArray(1) }[0] += hit.damage }
            // the shooter's damage to shields (Ship.java:4552-4557) and its dealt listeners
            val src = sources?.get(hit.sourceId)
            val amount = if (src == null) shieldFlux else shieldFlux * src.toShields * src.dealt(hit, px, py, defense.hitRadius)
            state.takeOnShield(hit, amount, hit.time)
            if (amount > 0f) out.shieldBy.getOrPut(hit.sourceId) { FloatArray(1) }[0] += amount
            return
        }
        org.starficz.combataitweaks.sim.SimDebug.downRaw?.let { m ->
            val why = when {
                defense.shield == ShieldKind.NONE -> "none"
                state.venting -> "vent"
                state.overloadLeft > 0f -> "ovl"
                state.phased -> "phase"
                state.shieldUpNow() -> "arc"
                else -> org.starficz.combataitweaks.sim.SimDebug.downWhy[defense.shipId] ?: "?"
            }
            m.getOrPut(defense.shipId + "|" + why) { FloatArray(1) }[0] += hit.damage
        }
        // raised but missed: outside the arc (or not unfolded that far yet); the facing study's measure
        if (state.shieldUpNow()) {
            out.rawShieldUp += hit.damage; out.rawArcMiss += hit.damage
            if (abs(shortestRotation(state.shieldFacing, bearing)) <= defense.shieldArc / 2f) out.rawArcMissUnfold += hit.damage
        }
        val src = sources?.get(hit.sourceId)
        val dealt = src?.dealt(hit, px, py, defense.hitRadius) ?: 1f

        // modules in the way take it first
        for (module in modules) {
            if (module.hull <= 0f) continue
            val mt = moduleTimelines[module.def.shipId] ?: continue
            val mx = mt.x[i]; val my = mt.y[i]
            if (!segmentHitsCircle(hit.fromX, hit.fromY, px, py, mx, my, module.def.collisionRadius * 0.8f)) continue
            module.takeOnArmor(hit, angleOf(hit.fromX - mx, hit.fromY - my) - mt.facing[i], src, dealt)
            return
        }

        val before = state.hull
        state.takeOnArmor(hit, bearing - facing, src, dealt)
        if (state.hull < before && out.firstHullDamage < 0f) out.firstHullDamage = hit.time
    }

    /** Whether the segment from (ax, ay) to (bx, by) passes within [r] of (cx, cy) before reaching (bx, by). */
    private fun segmentHitsCircle(ax: Float, ay: Float, bx: Float, by: Float, cx: Float, cy: Float, r: Float): Boolean {
        val dx = bx - ax; val dy = by - ay
        val len2 = dx * dx + dy * dy
        if (len2 <= 1e-6f) return false
        val t = (((cx - ax) * dx + (cy - ay) * dy) / len2).coerceIn(0f, 1f)
        val qx = ax + dx * t - cx; val qy = ay + dy * t - cy
        return qx * qx + qy * qy <= r * r
    }

    /** One ship's (or module's) mutable defences. */
    private class State(
        val def: SimDefense, val rules: DamageRules, scratch: Scratch?,
        val sys: DefenseSystem? = def.system,
        val spreadHits: Boolean = false,
    ) : FluxGate {
        var flux = def.flux
        var hardFlux = def.hardFlux
        var hull = def.hull
        var shieldFacing = 0f
        var venting = def.isVenting
        var overloadLeft = def.overloadLeft
        var overloadedAt = -1f
        var overloadTotal = 0f
        /** 0..1 unfold progress of the shield; the active arc is arc x progress. */
        var unfold = when {
            def.shield == ShieldKind.NONE -> 0f
            def.shieldOn && def.shieldArc > 0f -> (def.shieldActiveArc / def.shieldArc).coerceIn(0f, 1f)
            else -> 0f
        }
        var time = 0f
        var shieldFluxTaken = 0f
        var potentialFlux = 0f
        /** Flux spent by its own weapons, and on shield upkeep, so far (the audit's [DefenseOutcome.fireFlux]). */
        var fireSpent = 0f
        var upkeepSpent = 0f
        /**
         * The game frames (1/60 s) this step whose shield took a hit, and the last one: vanilla charges no shield upkeep
         * on a frame following a shield hit (G.java:613-615 deductEnergy, wasHit set :245, cleared :205, RC7).
         */
        var hitFrames = 0
        var lastHitFrame = Int.MIN_VALUE
        var armorLostMax = 0f
        /** Armor points the grid lost so far ([DefenseOutcome.armorHpLost]). */
        var armorHpLost = 0f
        val grid = def.armor?.let { ArmorGrid(it, rules, scratch) }

        /**
         * The shield tracker's OUT state (systems/return, built (0, 0.35), I.java:22, RC7): a shield toggled off can't
         * come back before this ship time.
         */
        var outUntil = -1f

        /** Shield held down for the whole resolution (venting from t = 0, or as soon as the system allows it). */
        var ventHeld = false
        /** A vent ordered while the system forbids venting: it starts when the system ends. */
        var ventPending = false

        // a system on at the snapshot (or the branch's planned use): its effect, then its restrictions, until these
        // engine times; the effect ends before its charge-down (the ship doesn't count on more), the restrictions last
        // the whole on-time
        private val sysEffectFrom = sys?.effectFrom ?: 0f
        private val sysEffectUntil = when {
            sys == null -> 0f
            sys.onLeft == Float.MAX_VALUE -> sys.onLeft
            else -> sys.onLeft - sys.chargeDown
        }
        private val sysOnUntil = sys?.onLeft ?: 0f
        /** Engine time the captured system was ended early ([Stepper.endCapturedSystem]); MAX_VALUE: not. */
        var capturedCut = Float.MAX_VALUE
        private var sysOnEnd = sysOnUntil
        private var sysEffEnd = sysEffectUntil
        private val hasShield = def.shield != ShieldKind.NONE
        private val sysNoShield = sys?.noShield == true
        private val sysNoFiring = sys?.noFiring == true
        fun cutCaptured() {
            capturedCut = time / def.timeMult
            sysOnEnd = min(sysOnUntil, capturedCut)
            sysEffEnd = min(sysEffectUntil, capturedCut)
        }
        private fun engineTime() = time / def.timeMult
        /** A system the sim's ship AI switches on during the run (the damper), its engine-time window. */
        var used: DefenseSystem? = null
        var usedUntil = 0f
        private fun usedOn() = used != null && engineTime() < usedUntil
        private fun capturedEffect() = sys != null && engineTime().let { it < sysEffEnd && it >= sysEffectFrom }
        private fun capturedOn() = sys != null && engineTime() < sysOnEnd
        /** The system in force now: the captured one while it lasts, else one used during the run. */
        fun cur(): DefenseSystem? = if (capturedOn()) sys else if (usedOn()) used else null
        fun sysEffect() = capturedEffect() || (!capturedOn() && usedOn())
        fun sysOn() = capturedOn() || usedOn()

        fun ventBlocked() = cur()?.noVent == true

        /** Whether a vent the system holds back keeps the shield down for the whole run once it starts. */
        var pendingHold = true

        /** [hold]: the shield stays down for the whole run (VENT_NOW); else it comes back once the flux is gone. */
        fun startVent(hold: Boolean = true) {
            // the engine ignores a vent without a vent rate (Safety Overrides: FluxTracker.ventFlux, String.java:160)
            if (!def.canVent) return
            ventHeld = hold
            unfold = 0f
            if (ventBlocked()) { ventPending = true; pendingHold = hold; return }
            ventPending = false
            venting = true
        }

        // the shield-raise audit ([DefenseOutcome.raises]): ship time of the last raise and its kind, the last hit,
        // the last vent or overload; diagnostic only
        var raiseAt = if (unfold in 0.0001f..0.9999f && def.unfoldTime > 0f) -unfold * def.unfoldTime else -1e9f
        var raiseKind = DefenseOutcome.RAISE_INITIAL
        var lastHitAt = -1e9f
        var lastVentAt = if (def.isVenting) 0f else -1e9f
        var lastOverloadAt = if (def.overloadLeft > 0f) 0f else -1e9f
        var upBefore = unfold > 0f
        var upFrom = -1f

        fun auditHit(hit: Hit, covers: Boolean, out: DefenseOutcome) {
            if (shieldUpNow() && time - raiseAt < def.unfoldTime) {
                out.rawUnfold[raiseKind] += hit.damage
                if (!covers) out.missUnfold[raiseKind] += hit.damage
            }
            lastHitAt = time
        }

        fun auditStep(out: DefenseOutcome) {
            if (venting) lastVentAt = time
            if (overloadLeft > 0f) lastOverloadAt = time
            val up = shieldUpNow()
            if (up) out.upSteps++
            if (up && !upBefore) {
                raiseAt = time
                raiseKind = when {
                    time - lastOverloadAt <= 0.25f -> DefenseOutcome.RAISE_OVERLOAD
                    time - lastVentAt <= 0.25f -> DefenseOutcome.RAISE_VENT
                    time - lastHitAt <= 1f -> DefenseOutcome.RAISE_REACTIVE
                    else -> DefenseOutcome.RAISE_PRE
                }
                out.raises[raiseKind]++
                upFrom = time
            }
            if (!up && upBefore && upFrom >= 0f) out.upEpisodes[min(12, ((time - upFrom) / 0.5f).toInt())]++
            upBefore = up
        }

        /** The ship's AI holds the shield down (the vanilla sim's shield AI); false in every other run. */
        var aiDown = false
        /** [Stepper.takenMult]: 1 in every other run. */
        var takenMult = 1f
        /** Phased (the vanilla sim's phase AI): hits pass through, no fire, no shield, [phaseUpkeep] flux per second. */
        var phased = false
        var phaseUpkeep = 0f
        var phaseHardFlux = false
        var phaseNoHardDissipation = false
        /**
         * The highest flux reached right after an increase in the current step (-1: no increase). Vanilla's
         * FluxTracker.increaseFlux resets the zero-flux boost timer whenever flux rises above the ship's minimum level
         * (obf String.java:405-425); shield upkeep raises it every frame, so a shielded ship never gets the boost.
         */
        var risePeak = -1f
        fun noteRise() { if (flux > risePeak) risePeak = flux }

        fun canShield(): Boolean {
            if (!hasShield || venting || ventHeld || overloadLeft > 0f || aiDown || phased) return false
            if (!sysNoShield && used == null) return true
            val c = cur()
            return c == null || !c.noShield
        }

        // the ship's own weapons: they can't fire while venting, overloaded or under a no-firing system; firing costs
        // soft flux
        override fun silenced(): Boolean {
            if (venting || overloadLeft > 0f || phased) return true
            if (!sysNoFiring && used == null) return false
            val c = cur()
            return c != null && c.noFiring
        }
        override fun affords(cost: Float) = flux + cost <= def.maxFlux
        override fun spend(cost: Float) { flux += cost; fireSpent += cost; if (cost > 0f) noteRise() }
        override fun level() = flux / def.maxFlux.coerceAtLeast(1f)
        override fun available() = def.maxFlux - flux
        override fun hardLevel() = hardFlux / def.maxFlux.coerceAtLeast(1f)
        override fun shieldUp() = shieldUpNow()
        // (perf) the unfold first: a folded shield skips the state and system checks (both pure)
        fun shieldUpNow() = unfold > 0f && canShield()

        fun shieldCovers(bearing: Float, pad: Float, ignoreArc: Boolean = false): Boolean {
            if (!shieldUpNow()) return false
            if (ignoreArc) return true
            // G.isWithinArc: max(1, arc x unfold) (G.java:200, RC7)
            val active = max(1f, def.shieldArc * unfold)
            return abs(shortestRotation(shieldFacing, bearing)) <= active / 2f + pad
        }

        fun shieldFluxOf(hit: Hit): Float {
            if (def.shield == ShieldKind.NONE) return 0f
            val d = (hit.damage + hit.shieldBonus) * def.shieldKindMult[hit.kind.ordinal] * def.shieldDeliveryMult[hit.delivery.ordinal]
            val taken = if (sysEffect()) cur()!!.shieldDamageTakenMult else def.shieldDamageTakenMult
            return d * rules.shieldMult[hit.kind.ordinal] * taken * def.fluxPerDamage * takenMult
        }

        fun takeOnShield(hit: Hit, amount: Float, at: Float) {
            if (amount <= 0f) return
            shieldFluxTaken += amount
            val frame = (at * FRAMES_PER_SECOND).toInt()
            if (frame != lastHitFrame) { hitFrames++; lastHitFrame = frame }
            val total = flux + amount
            if (total > def.maxFlux) {
                val overflow = total - def.maxFlux
                flux = def.maxFlux
                if (!hit.softFlux) hardFlux = def.maxFlux
                overload(overflow, at)
            } else {
                flux = total
                if (!hit.softFlux) hardFlux = min(hardFlux + amount, def.maxFlux)
            }
            noteRise()
        }

        /** Vanilla's FluxTracker.beginOverloadWithTotalBaseDuration: [base] s through the stat mod (not while venting or overloaded). */
        fun forceOverload(base: Float, at: Float) {
            if (venting || overloadLeft > 0f) return
            overloadLeft = def.overloadTimeMod.apply(base)
            overloadTotal = overloadLeft
            if (overloadedAt < 0f) overloadedAt = at
            unfold = 0f
        }

        /** Vanilla's FluxTracker.beginOverload: hull-size base, plus overflow / 25, capped at 15, then the stat mod. */
        private fun overload(overflow: Float, at: Float) {
            if (venting || overloadLeft > 0f) return
            var base = when (def.hullClass) {
                HullClass.FIGHTER -> 10f
                HullClass.FRIGATE -> 4f
                HullClass.DESTROYER -> 6f
                HullClass.CRUISER -> 8f
                HullClass.CAPITAL -> 10f
                HullClass.OTHER -> 5f
            }
            if (def.isDrone) base = 3f
            if (overflow > 0f) base = min(base + overflow / 25f, 15f)
            overloadLeft = def.overloadTimeMod.apply(base)
            overloadTotal = overloadLeft
            if (overloadedAt < 0f) overloadedAt = at
            unfold = 0f
        }

        /** Round-robin over the lanes (or neighbouring rays) a hit from one direction lands on. */
        private var lane = 0

        /**
         * The armor cell the next hit from ray [ray] lands on: the lanes across the hull in turn ([SimDefense.laneCells]),
         * else the neighbouring rays (older snapshots), else the ray's own cell; with [spreadHits] off, the ray's cell.
         */
        private fun cellFor(ray: Int): Int {
            if (!spreadHits) return def.rayCells[ray]
            val lanes = def.laneCells
            val n = SimDefense.LANES
            for (tries in 0 until n) {
                val l = lane; lane = (lane + 1) % n
                val c = if (lanes.isNotEmpty()) lanes[ray * n + l]
                    else def.rayCells[((ray + SimDefense.RAY_SPREAD[l]) % SimDefense.RAYS + SimDefense.RAYS) % SimDefense.RAYS]
                if (c >= 0) return c
            }
            return def.rayCells[ray]
        }

        /**
         * [localAngle]: where the hit comes from, relative to the ship's facing; [src] the shooter's mods, [dealt] its
         * damage-dealt listeners' multiplier (on damage, hit strength and EMP alike).
         */
        fun takeOnArmor(hit: Hit, localAngle: Float, src: SourceMods? = null, dealt: Float = 1f) {
            val ratio = def.kindMult[hit.kind.ordinal] * def.deliveryMult[hit.delivery.ordinal] * dealt
            val damage = hit.damage * ratio * takenMult
            val strength = hit.hitStrength * ratio
            val beam = hit.delivery == Delivery.BEAM
            val g = grid
            val cell = if (g != null) cellFor(rayIndex(localAngle)) else -1
            val on = sysEffect()
            val hullTaken = if (on) cur()!!.hullDamageTakenMult else def.armor?.hullDamageTakenMult ?: 1f
            var armorDamage = 0f
            var hullDamage = if (g != null && cell >= 0) {
                val i = cell / g.height; val j = cell % g.height
                val armorTaken = if (on) cur()!!.armorDamageTakenMult else g.info.armorDamageTakenMult
                val hullHit = g.hit(i, j, damage, strength, hit.kind, beam, armorTaken, hullTaken, src?.strength)
                val lost = g.armorAround(i, j, g.info.cells) - g.armorAround(i, j)
                if (lost > armorLostMax) armorLostMax = lost
                armorDamage = g.lastArmorDamage
                armorHpLost += armorDamage
                hullHit
            } else {
                damage * rules.hullMult[hit.kind.ordinal] * hullTaken
            }
            // the shooter's damage to hull (elite Damage Control: Ship.java:4613-4617, RC7)
            if (src != null) hullDamage *= src.toHull
            // weapons and engines around the hit's cell (Ship.java:4649-4684): EMP + hull + armor damage
            if (nComp > 0 && g != null && cell >= 0) {
                damageComponents(cell / g.height, cell % g.height, hit.emp * dealt * empTaken() + hullDamage + armorDamage, src)
            }
            // elite Damage Control: the first hull/armor hit 2 s after the last proc has the hull damage over 500 cut
            // by 60 % (DamageControlDamageTakenMod sets Ship.setNextHitHullDamageThresholdMult; Ship.java:4624-4630)
            if (def.dcThreshold >= 0f && dcSince > def.dcCooldown) {
                dcSince = 0f
                if (hullDamage > def.dcThreshold) hullDamage = def.dcThreshold + (hullDamage - def.dcThreshold) * def.dcMult
            }
            hull = max(0f, hull - hullDamage)
        }

        // ---------------------------------------------------------------- skills and components (ship time)

        /** Seconds since elite Damage Control's last proc; hull Combat Endurance can still regen. */
        var dcSince = def.dcSince
        var regenLeft = def.regenLeft

        /**
         * EMP damage taken mult now: Polarized Armor's part follows the hard flux (PolarizedArmorEffectMod.advance), the
         * defence system's factor while its effect is on.
         */
        fun empTaken(): Float {
            val base = if (sysEffect()) def.empTakenMult * (cur()?.empDamageTakenFactor ?: 1f) else def.empTakenMult
            if (def.empFluxCut <= 0f) return base
            val level = if (def.empFixedLevel >= 0f) def.empFixedLevel else hardFlux / def.maxFlux.coerceAtLeast(1f)
            return base * (1f - def.empFluxCut * level)
        }

        private val nComp = def.compHp.size
        private val compHp = def.compHp.copyOf()
        private val compState = def.compState.copyOf()
        /** Seconds since each component last took damage (a working one repairs only after 5 s: ship/A.java:151-158). */
        private val compSince = FloatArray(nComp) { if (def.compHp[it] < def.compMaxHp[it]) 0f else 99f }
        /** When a component at 0 hp gets disabled (its health tracker checks every 0.5-1.5 s: the mean wait). */
        private val compDisableAt = FloatArray(nComp) { if (def.compState[it] == 0 && def.compHp[it] <= 0f) DISABLE_DELAY else Float.MAX_VALUE }
        private var boundWeapons: List<SimWeapon>? = null
        private var weaponComp: IntArray? = null
        var weaponsHit = def.compState.any { it == 1 }
        private val engineTotal = def.compContribution.sumOf { max(0f, it).toDouble() }.toFloat()
        private var flamedOut = false
        var engineMult = 1f
        init { if (nComp > 0) updateEngines() }

        fun bindWeapons(weapons: List<SimWeapon>) {
            if (nComp == 0) return
            boundWeapons = weapons
            weaponComp = null
        }

        fun weaponDisabled(k: Int): Boolean {
            var map = weaponComp
            if (map == null) {
                val ws = boundWeapons ?: return false
                map = IntArray(ws.size) { idx ->
                    val slot = ws[idx].slotId
                    if (slot.isEmpty()) -1 else def.compSlot.indexOf(slot)
                }
                weaponComp = map
            }
            val c = if (k < map.size) map[k] else -1
            return c >= 0 && compState[c] != 0
        }

        /**
         * Damages the components whose cell is within the 5x5 (no corners) around the hit's centre cell (i, j):
         * [base] x 0.5 at the centre and inner ring, x 0.25 in the outer one, x the ship's weapon / engine damage-taken
         * and the shooter's damage to weapons / engines. A disabled component takes none (ship/A.java:250-258).
         */
        private fun damageComponents(i: Int, j: Int, base: Float, src: SourceMods?) {
            if (base <= 0f) return
            for (c in 0 until nComp) {
                if (compState[c] != 0) continue
                val di = abs(i - def.compI[c]); val dj = abs(j - def.compJ[c])
                if (di > 2 || dj > 2 || (di == 2 && dj == 2)) continue
                var amount = base * (if (di <= 1 && dj <= 1) 0.5f else 0.25f)
                amount *= if (def.compContribution[c] >= 0f) def.engineTakenMult * (src?.toEngines ?: 1f)
                    else def.weaponTakenMult * (src?.toWeapons ?: 1f)
                compHp[c] = max(0f, compHp[c] - amount)
                compSince[c] = 0f
                if (compHp[c] <= 0f && compDisableAt[c] == Float.MAX_VALUE) compDisableAt[c] = time + DISABLE_DELAY
            }
        }

        /** Disabling and repairs over [dt] (the health tracker's advance, ship/A.java:110-170, RC7). */
        private fun advanceComponents(dt: Float) {
            var changed = false
            for (c in 0 until nComp) {
                val st = compState[c]
                if (st == 2) continue
                compSince[c] += dt
                val max = def.compMaxHp[c]
                if (st == 0) {
                    if (compHp[c] <= 0f) {
                        if (time >= compDisableAt[c]) {
                            compState[c] = 1; compHp[c] = 0f; compDisableAt[c] = Float.MAX_VALUE; changed = true
                            if (def.compContribution[c] < 0f) weaponsHit = true
                        }
                    } else if (compHp[c] < max && (compSince[c] > 5f || def.repairUnderFire)) {
                        compHp[c] = min(max, compHp[c] + def.compRate[c] * dt)
                    }
                } else {
                    compHp[c] += def.compRate[c] * dt
                    if (compHp[c] >= max) { compHp[c] = max; compState[c] = 0; changed = true }
                }
            }
            if (changed) updateEngines()
        }

        /**
         * Engine damage (ShipEngineController, H.java:373-440, RC7): speed, acceleration and turning x (1 - the disabled
         * share of thrust); over half disabled the engines flame out until at most half are.
         */
        fun engineDisabledShare(): Float {
            if (engineTotal <= 0f) return 0f
            var down = 0f
            for (c in 0 until nComp) if (def.compContribution[c] > 0f && compState[c] != 0) down += def.compContribution[c]
            return down / engineTotal
        }

        fun interdict(limit: Float, seed: Int) {
            if (engineTotal <= 0f) return
            var so = 0f; var any = false
            var first = -1
            for (q in 0 until nComp) {
                // a rolled order over the components (a deterministic stand-in for Collections.shuffle)
                val c = ((q + (seed and 0x7fffffff)) % nComp)
                if (def.compContribution[c] <= 0f || compState[c] != 0) continue
                if (first < 0) first = c
                val share = def.compContribution[c] / engineTotal
                if (so + share <= limit) { disableComp(c); so += share; any = true }
            }
            if (!any && first >= 0) disableComp(first)
            updateEngines()
        }

        /** A component disabled at once (its health to 0; it repairs at its rate from now). */
        private fun disableComp(c: Int) {
            compState[c] = 1; compHp[c] = 0f; compSince[c] = 0f; compDisableAt[c] = Float.MAX_VALUE
            if (def.compContribution[c] < 0f) weaponsHit = true
        }

        private fun updateEngines() {
            if (engineTotal <= 0f) return
            val f = engineDisabledShare()
            flamedOut = if (flamedOut) f > 0.5f else f > 0.5f || f >= 1f
            engineMult = if (flamedOut) 0f else (1f - f).coerceIn(0f, 1f)
        }

        /** Combat Endurance's regen and the hull repair stats (CombatEnduranceRegen.advance; Ship.java:2559-2576). */
        private fun regen(dt: Float) {
            val maxHull = def.maxHull
            if (regenLeft > 0f && hull < maxHull * def.regenMaxLevel) {
                val r = minOf(regenLeft, def.regenRate * dt, maxHull * def.regenMaxLevel - hull)
                if (r > 0f) { hull += r; regenLeft -= r }
            }
            if (def.repairMaxLevel > 0f && hull < maxHull * def.repairMaxLevel) {
                hull = min(maxHull * def.repairMaxLevel, hull + def.repairRate * dt)
            }
        }

        /** Flux, vent, overload and shield unfolding over [dt] seconds of this ship's time. */
        fun advance(dt: Float) {
            time += dt
            // listeners and components run whatever the flux state (alive only)
            if (hull > 0f) {
                if (def.dcThreshold >= 0f) dcSince += dt
                if (def.regenLeft > 0f || def.repairMaxLevel > 0f) regen(dt)
                if (nComp > 0) advanceComponents(dt)
            }
            val hitFramesNow = hitFrames
            hitFrames = 0
            if (overloadLeft > 0f) {
                overloadLeft -= dt
                // vanilla: half dissipation while overloaded, hard flux included (the shield is down)
                flux = max(0f, flux - def.dissipation * 0.5f * dt)
                hardFlux = min(hardFlux, flux)
                if (overloadLeft <= 0f) overloadLeft = 0f
                return
            }
            if (venting) {
                flux = max(0f, flux - def.ventRate * dt)
                hardFlux = min(hardFlux, flux)
                if (flux <= 0f && !ventHeld) venting = false
                return
            }
            val cs = cur()
            if (cs != null && cs.fluxPerSecond > 0f && sysOn()) {
                val added = min(cs.fluxPerSecond * dt, max(0f, def.maxFlux - flux))
                flux += added
                if (cs.hardFlux) hardFlux = min(hardFlux + added, flux)
                if (added > 0f) noteRise()
            }
            if (phased) {
                val added = min(phaseUpkeep * dt, max(0f, def.maxFlux - flux))
                flux += added
                if (phaseHardFlux) hardFlux = min(hardFlux + added, flux)
                if (phaseUpkeep > 0f) noteRise()
            }
            if (canShield() && time - dt < outUntil) {
                // OUT: a shield toggled off blocks nothing and can't be raised again for 0.35 s (shields.md §1.1)
                unfold = 0f
            } else if (canShield()) {
                unfold = if (def.unfoldTime > 0f) min(1f, unfold + dt / def.unfoldTime) else 1f
                val upkeep = if (sysEffect()) cur()!!.upkeep else def.upkeep
                // no upkeep on the frames after a shield hit
                val charged = max(0f, dt - hitFramesNow / FRAMES_PER_SECOND)
                if (upkeep > 0f && flux + upkeep * charged > def.maxFlux) {
                    // upkeep that would pass the max turns the shield off, no flux and no overload
                    // (increaseFlux(failIfOver = true) fails: int.java:36-40, RC7); the shield AI raises it again
                    unfold = 0f
                    outUntil = time - dt + SHIELD_OUT
                } else {
                    upkeepSpent += upkeep * charged
                    flux += upkeep * charged
                    if (upkeep > 0f) noteRise()
                }
            } else {
                // a raised shield the AI (or a system) takes down goes through OUT
                if (unfold > 0f) outUntil = time - dt + SHIELD_OUT
                unfold = 0f
            }
            // a system that forbids dissipation, or hard-flux dissipation, while on (ship/D.java:197-204, 300-325)
            val sysNow = cs != null && sysOn()
            if (sysNow && cs!!.noDissipation) return
            // dissipation drains soft flux first; hard flux only with the shield down or by the dissipation stat
            val drained = max(0f, flux - def.dissipation * dt)
            if (drained < hardFlux) {
                if ((sysNow && cs!!.noHardDissipation) || (phased && phaseNoHardDissipation)) Unit
                else if (!shieldUpNow()) hardFlux = drained
                else {
                    val fraction = def.hardFluxDissipationFraction.coerceIn(0f, 1f)
                    hardFlux -= (hardFlux - drained) * fraction
                }
                flux = hardFlux
            } else {
                flux = drained
            }
        }
    }

    companion object {
        fun rayIndex(localAngle: Float): Int {
            val a = normalizeAngle(localAngle)
            val idx = ((a + SimDefense.RAY_STEP / 2f) / SimDefense.RAY_STEP).toInt()
            return ((idx % SimDefense.RAYS) + SimDefense.RAYS) % SimDefense.RAYS
        }

        /**
         * For each ray direction, the cell a hit from far away along that direction lands on: the outermost point of
         * the ship's bounds on that ray. [segments] are ship-local (x1, y1, x2, y2) quads, facing +x.
         */
        fun rayCells(armor: ArmorInfo?, segments: FloatArray, fallbackRadius: Float): IntArray {
            val result = IntArray(SimDefense.RAYS) { -1 }
            if (armor == null) return result
            for (k in 0 until SimDefense.RAYS) {
                val a = k * SimDefense.RAY_STEP * DEG_TO_RAD
                val ux = cos(a); val uy = sin(a)
                var best = -1f
                var s = 0
                while (s + 3 < segments.size) {
                    val t = rayHitsSegment(ux, uy, segments[s], segments[s + 1], segments[s + 2], segments[s + 3])
                    if (t > best) best = t
                    s += 4
                }
                if (best < 0f) best = fallbackRadius
                // step slightly inside so the point is on the ship's own cells, not the padding
                var r = best - 1f
                var cell: Int? = null
                while (r > 0f && cell == null) {
                    cell = ArmorGrid.cellAt(armor, ux * r, uy * r)
                    r -= 5f
                }
                result[k] = cell ?: -1
            }
            return result
        }

        /**
         * [rayCells] for lanes ([SimDefense.laneCells]): for each ray and each of [SimDefense.LANE_OFFSETS], the cell
         * where a line parallel to the ray, offset sideways by that fraction of the hull's half-width (seen from the
         * ray), first meets the bounds coming in from far away; -1 where it misses.
         */
        fun laneCells(armor: ArmorInfo?, segments: FloatArray): IntArray {
            val n = SimDefense.LANES
            val result = IntArray(SimDefense.RAYS * n) { -1 }
            if (armor == null || segments.size < 4) return result
            for (k in 0 until SimDefense.RAYS) {
                val a = k * SimDefense.RAY_STEP * DEG_TO_RAD
                val ux = cos(a); val uy = sin(a)
                val px = -uy; val py = ux
                var half = 0f
                var s = 0
                while (s + 3 < segments.size) {
                    half = maxOf(half, abs(segments[s] * px + segments[s + 1] * py), abs(segments[s + 2] * px + segments[s + 3] * py))
                    s += 4
                }
                for (l in 0 until n) {
                    val o = SimDefense.LANE_OFFSETS[l] * half
                    val ox = px * o; val oy = py * o
                    var best = Float.NEGATIVE_INFINITY
                    s = 0
                    while (s + 3 < segments.size) {
                        val t = lineHitsSegment(ox, oy, ux, uy, segments[s], segments[s + 1], segments[s + 2], segments[s + 3])
                        if (!t.isNaN() && t > best) best = t
                        s += 4
                    }
                    if (best == Float.NEGATIVE_INFINITY) continue
                    // step slightly inside so the point is on the ship's own cells, not the padding
                    var r = best - 1f
                    var cell: Int? = null
                    var steps = 0
                    while (cell == null && steps < 40) {
                        cell = ArmorGrid.cellAt(armor, ox + ux * r, oy + uy * r)
                        r -= 5f; steps++
                    }
                    result[k * n + l] = cell ?: -1
                }
            }
            return result
        }

        /** Where along the line (ox, oy) + t * (ux, uy) it crosses segment (x1, y1)-(x2, y2); NaN when it doesn't. */
        private fun lineHitsSegment(ox: Float, oy: Float, ux: Float, uy: Float, x1: Float, y1: Float, x2: Float, y2: Float): Float {
            val ex = x2 - x1; val ey = y2 - y1
            val det = ux * (-ey) - uy * (-ex)
            if (abs(det) < 1e-6f) return Float.NaN
            val qx = x1 - ox; val qy = y1 - oy
            val t = (qx * (-ey) - qy * (-ex)) / det
            val s = (ux * qy - uy * qx) / det
            if (s < 0f || s > 1f) return Float.NaN
            return t
        }

        /** Distance along the unit ray from the origin at which it crosses segment (x1, y1)-(x2, y2), or -1. */
        private fun rayHitsSegment(ux: Float, uy: Float, x1: Float, y1: Float, x2: Float, y2: Float): Float {
            val ex = x2 - x1; val ey = y2 - y1
            val det = ux * (-ey) - uy * (-ex)
            if (abs(det) < 1e-6f) return -1f
            // origin + t*u = p1 + s*e  ->  t*u - s*e = p1
            val t = (x1 * (-ey) - y1 * (-ex)) / det
            val s = (ux * y1 - uy * x1) / det
            if (t < 0f || s < 0f || s > 1f) return -1f
            return t
        }
    }
}

/** The game frame rate the engine steps at: vanilla waives shield upkeep per frame ([DefenseResolver.State.hitFrames]). */
private const val FRAMES_PER_SECOND = 60f

/**
 * Seconds from a component's hit points reaching 0 to its disabling: its health tracker checks on an
 * IntervalTracker(0.5, 1.5) (ship/A.java:22, :110-117, RC7), so the mean wait from a random moment is
 * E[X^2] / 2E[X] = 0.54 s.
 */
private const val DISABLE_DELAY = 0.54f

/** The shield's OUT duration: toggled off, it blocks nothing and can't be raised for this long (I.java:22, RC7). */
private const val SHIELD_OUT = 0.35f
