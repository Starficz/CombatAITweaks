package org.starficz.combataitweaks.sim

// Pure: no game API, compiled into the unit tests and the detached runner.

import org.starficz.combataitweaks.plan.CatMobilityInput
import org.starficz.combataitweaks.plan.CatPolicy
import org.starficz.combataitweaks.plan.Judge
import org.starficz.combataitweaks.plan.RETARGET_STEPS
import org.starficz.combataitweaks.plan.ReplanDrops
import org.starficz.combataitweaks.plan.STEER_STEPS
import org.starficz.combataitweaks.plan.Steer
import org.starficz.combataitweaks.plan.SteerMode
import org.starficz.combataitweaks.plan.SteerView
import org.starficz.combataitweaks.plan.TargetRule
import org.starficz.combataitweaks.plan.TargetScene
import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import org.starficz.combataitweaks.config.*
import org.starficz.combataitweaks.sim.damage.*
import org.starficz.combataitweaks.sim.model.*
import org.starficz.combataitweaks.sim.motion.*
import org.starficz.combataitweaks.sim.systems.*
import org.starficz.combataitweaks.sim.vanilla.*
import org.starficz.combataitweaks.sim.weapons.*

/** Switches for the vanilla sim's rules whose literal reading needs checking against traces (the runner A/Bs them). */
/** Steps of landed shield flux the overload-avoidance drop looks back over (1 s). */
internal const val SHIELD_RATE_STEPS = 20

/** Steps between friendly-fire hold refreshes (vanilla: every 0.25-0.5 s). */
internal const val LOF_STEPS = 16

/**
 * Options of one vanilla-sim run. Until v3.5 about 60 A/B fidelity switches lived here; they are plain code now (each
 * one's evidence: docs/vanilla-ai/retired-switches.md).
 */
class VanillaSimParams(
    /**
     * Salt for every pseudo-random roll of the run ([VanillaSim]'s hash: missile holds, re-pick staggers, system
     * evaluations); 0: the game's rolls. The replay's re-sims (model v3plan12-resim) run the published plan again
     * under other salts, an independent draw of the sim's own noise, to measure the winner's curse: the planner keeps
     * the option whose deterministic sim came out best (2026-11-19, docs/v3-design.md §14 "Damage dealt over-forecast").
     */
    var rollSalt: Int = 0,
    /**
     * Combat rolls as real draws under [rollSalt] (2026-11-24, measuring): each projectile hits or misses its target
     * on a roll of its hit chance (and is stopped by a missile on its line on one), each point-defense shot hits or
     * misses its missile, and the point defense's picks and the missiles' own rolls are salted. False: expected
     * values (damage x chance), the PD and missile rolls seeded by ship id and launch state only.
     */
    var realRolls: Boolean = false,
    /**
     * v4's per-battle bias calibration (plan2 Calibration, docs/v4-design.md §6.5): a scale on the damage of every hit
     * landing on a side's ships, by owner (0, 1); null: none (1).
     */
    var takenScale: FloatArray? = null,
)

/**
 * The vanilla-mimic fleet sim (docs/vanilla-sim-plan.md, v1): one coupled loop where every AI ship decides, moves,
 * fires and takes hits each step, so flux, overloads and vents feed back into what it does next. Translation of
 * obfuscated code (game 0.98.5a-RC4); every rule cites its spec in docs/vanilla-ai/.
 *
 * - Vanilla ships (not in [Snapshot.cat]): BasicShipAI's target picker and maneuver choice, the strafe maneuver's
 *   hold, press, back-off and flee, its orbit strafing and broadside facing, vanilla's engine physics, the vent module.
 * - CAT ships move inside the loop under v3's [CatPolicy] (steered by [Steer]; docs/v3-design.md §5), or fly given
 *   paths (the replay runner's oracle).
 * - Everyone fires by autofire ([Volley]) on their live flux and takes hits through [DefenseResolver.Stepper].
 *
 * v1 leaves out: shield coverage of second threats, the safe-vent hold, the escape-heading gaps, collision avoidance,
 * point defense against missiles (a launched missile lands as one hit after its flight), shots in flight at the
 * snapshot, ship systems' damage, modules' own hits.
 */
class VanillaSim(
    internal val snap: Snapshot, private val p: VanillaSimParams = VanillaSimParams(),
    /**
     * Paths ships fly instead of deciding their own (the detached runner's oracle: their real paths from the trace),
     * to tell motion errors from damage-model errors. A CAT ship with a path doesn't steer; a vanilla ship with one
     * still decides (targets, vents) but flies the path. Null: none.
     */
    internal val catPaths: Map<String, Timeline>? = null,
    /** The detached runner's per-shot fire audit ([FireAudit]); null everywhere else (no effect on the run). */
    internal val audit: FireAudit? = null,
    /**
     * What CAT ships do (docs/v3-design.md §5): they move inside the loop under this policy, steered by [Steer]; the
     * default advances every CAT ship on its closest enemy all horizon.
     */
    internal var catPolicy: CatPolicy = CatPolicy(),
) {

    class Result(val owner: Int, val timeline: Timeline, val outcome: DefenseOutcome?, val maxFlux: Float,
                 /** Seconds from the snapshot of each vent it started. */
                 val vents: List<Float>,
                 /** Raw damage that landed on it by each step (before shields and armor). */
                 val raw: FloatArray? = null,
                 /** As a shooter: projectile and missile damage it fired per step, and what of it landed on ships. */
                 val fired: FloatArray? = null, val landed: FloatArray? = null,
                 /** Raw damage each shooter landed on it, all deliveries (the trade rule's credit). */
                 val rawBy: Map<String, Float> = emptyMap(),
                 /** Whom it flew at per step. */
                 val targets: Array<String?>? = null,
                 val defense: SimDefense? = null,
                 /** Raw damage that landed on it by each step, every delivery (beams too; [raw] leaves them out). */
                 val rawAll: FloatArray? = null,
                 /** As a shooter: raw damage it landed on ships per step, every delivery (beams too). */
                 val dealtAll: FloatArray? = null,
                 /** Seconds from the snapshot of each use of its ship system (mobility systems and the displacer). */
                 val sysStarts: List<Float> = emptyList(),
                 /** [rawBy] split by delivery: projectile, missile, beam. */
                 val rawByDel: Map<String, FloatArray> = emptyMap(),
                 /**
                  * As a shooter: the flux its hits put on enemy shields over the run (the hits the shields took;
                  * [DefenseOutcome.shieldBy]), the flux trade's credit ([org.starficz.combataitweaks.plan.Judge.fluxTrade]).
                  */
                 val shieldFluxDealt: Float = 0f)

    internal val steps = snap.params.steps
    /** This run's options (the offline fork sets a new roll salt on its copy). */
    internal val params: VanillaSimParams get() = p
    internal val inputs = snap.fullInputs()
    /** Shooters whose stats or listeners act on their hits at the target ([SourceMods]); null: none. */
    internal val sourceMods = SourceMods.map(inputs.shooters)
    internal val aitActiveSetting = snap.aitSettings["aitweaks_use_vanilla_ai"] != "true"
    internal val aitBeamsThroughShieldsSetting = snap.aitSettings["aitweaks_allow_beams_through_shields"] != "false"
    internal val diag = SimDebug.diagnostics || audit != null
    private val hasModules = snap.ships.any { it.isModule }

    internal inner class Agent(val ship: SimShip, val index: Int) {
        val id = ship.id
        /** 31^|id| (Int arithmetic): [rollHash]'s step over this id. */
        val idPow31 = id.fold(1) { acc, _ -> acc * 31 }
        val owner = ship.owner
        /** Flown by CAT's controller; a CAT ship under a host-flown controller ([CatPolicy.controller]: the mimic) is vanilla's. */
        val cat = id in snap.cat && !catPolicy.controller.hostFlown
        val info = snap.vanilla[id]
        /**
         * Its ship AI runs ([VanillaInfo.aiRunning]): false for the AI-less player flagship, which vanilla gives no
         * commands at all (decision log, capture13: no BasicShipAI.advance, no maneuver, shield or vent command), so the
         * sim holds it as it holds a ship without vanilla info: no decisions, its engines idle.
         */
        val aiOn = info != null && info.aiRunning
        val def = inputs.defenses[id]
        val shooter = inputs.shooterById[id]
        val ranges = snap.vanillaRangesCache[id] ?: info?.let { VanillaRanges(it, ship.collisionRadius) }
        val body = Body(ship).also { if (SimDebug.perturbSu != 0f && ship.parentId == null) SimDebug.perturb(id, it) }
        /**
         * Engine limits without a system, this step: with or without the zero-flux boost ([boostTick]); [lim] is this
         * step's with its mobility system's effect.
         */
        val boostOnAtCapture = ship.maxSpeed > ship.cruiseSpeed + 1f
        /** Hidden from the other side by the fog of war now (captured; refreshed by [updateFog]). */
        var hidden = ship.fogHidden
        val boostSpeed = if (ship.zeroFluxBoost >= 0f) ship.zeroFluxBoost else if (boostOnAtCapture) ship.maxSpeed - ship.cruiseSpeed else 0f
        /**
         * The boost's turn rate: vanilla adds a flat 10 (x zero_flux_boost_turn_rate_bonus_mult) before the turn-rate
         * multipliers (_c85.java:482), so a ship with its turning cut gains less; capped at half the captured rate (a
         * flat -10 sent a slowed ship's rate negative: n48 seed 4).
         */
        val boostTurn = if (boostOnAtCapture) min(BOOST_TURN, 0.5f * ship.maxTurnRate) else BOOST_TURN
        /** Older snapshots: a mobility system on at the capture is divided out of the engine stats ([SimShip.engineClean]). */
        var cruiseLim = EngineLimits(ship.cruiseSpeed, ship.acceleration, ship.deceleration, ship.hullClass.strafeFactor,
            ship.turnAcceleration, ship.maxTurnRate - if (boostOnAtCapture) boostTurn else 0f).let { raw ->
            if (ship.engineClean) raw
            else ship.system?.let { s -> mobilityKind(s)?.let { k -> MobilityRun(s, k, 0f).unapply(raw) } } ?: raw
        }
        var boostedLim = EngineLimits(cruiseLim.maxSpeed + boostSpeed, cruiseLim.acceleration, cruiseLim.deceleration,
            ship.hullClass.strafeFactor, cruiseLim.turnAcceleration, cruiseLim.maxTurnRate + if (boostSpeed > 0f) boostTurn else 0f)
        /** The side's top speed bonus from nav buoys (and Coordinated Maneuvers) now, percent (-1 unknown): [navBuoyFlip]. */
        var navBonus = ship.navBonus
        /** Seconds at zero flux with no rise (vanilla: the boost comes on after 1 s); on at the capture: already past it. */
        var zeroFor = if (boostOnAtCapture) BOOST_DELAY else 0f
        var baseLim = if (boostOnAtCapture) boostedLim else cruiseLim
        var lim = baseLim
        val tl = Timeline(steps)
        /** Where an omni shield points per step (vanilla's aim, [omniAim]); empty for non-omni ships. */
        val omni = if (def?.shield == ShieldKind.OMNI) FloatArray(steps) { Float.NaN } else EMPTY_FLOATS
        /** Its omni shield's facing now (vanilla's aim, turned at the shield's rate); NaN: not set yet. */
        var omniNow = Float.NaN
        /** Reusable maneuver target view for [tgtOf] (zero per-call allocation). */
        internal val tgtView = Tgt(null, null, this, this@VanillaSim)
        /** Its weapons as vanilla's threat evaluator weighs them (cached per snapshot). */
        private val threatTable = snap.threatWeaponCache[id] ?: ThreatWeaponTable.EMPTY
        val threatWeapons: FloatArray = threatTable.weapons
        /** [threatWeapons]' ranges x 1.05 (omniAim's reach test), longest first, and the running sums of their weights. */
        val threatReach: FloatArray = threatTable.reach
        val threatCum: FloatArray = threatTable.cum
        /** Its modules' paths, filled each step from its own ([SimShip.moduleOffsetDist] etc.). */
        val modules = if (hasModules) snap.ships.filter { it.isModule && it.parentId == id }.toTypedArray() else EMPTY_SHIPS
        val moduleTls = if (modules.isEmpty()) emptyMap() else modules.associate { it.id to Timeline(steps) }
        val stepper = def?.let {
            DefenseResolver(it, inputs.rules, tl, omni, moduleTls, spreadHits = true, sources = sourceMods)
                // the detail arrays and the shield audit are diagnostics: the replay and the tests only, not the game
                .Stepper(ShieldPlan.NORMAL, (SimDebug.diagnostics && id in snap.cat) || SimDebug.detailAll,
                    if (id in snap.cat) catPolicy.ventAt(id) else NEVER,
                    // the game vents a CAT ship only from Tuning.noFlux (the vent test's gate)
                    Tuning.noFlux,
                    ventNow = id in snap.cat && catPolicy.ventsNow(id))
                // its weapons' health (damage disables them: weaponDamage); its live flux for its own hits' mods
                .also { st -> shooter?.let { sh -> st.bindWeapons(sh.weapons); sourceMods?.get(id)?.gate = st.gate } }
        }
        // its mobility system (the pursuer's rules, plan section 5.4): on until, ready at
        var sysActiveUntil = ship.system?.activeLeft ?: 0f
        var sysReadyAt = ship.system?.readyIn ?: Float.MAX_VALUE
        val personality = info?.personality ?: "steady"
        /** Its strafe's back-off thresholds ([BackOffTraits.forPersonality]), once (it boxed three floats per strafe step). */
        val backOffTraits = BackOffTraits.forPersonality(personality)
        val reckless = info?.recklessMode == true
        val aggressive = reckless || personality == "aggressive" || personality == "reckless"
        val defensive = personality == "steady" || personality == "cautious" || personality == "timid"
        /** Precomputed once per ship for [threatWeapons]. */
        val bigShield = def?.let { it.shield != ShieldKind.NONE && Math.toRadians(it.shieldArc.toDouble()) * it.hitRadius > 250.0 } == true
        val ownSmall = ship.hullClass == HullClass.FRIGATE || ship.hullClass == HullClass.FIGHTER
        /**
         * How long a captured AI flag stays set (sim time it lasts until): the snapshot's time left ([VanillaInfo.flagLeft],
         * ShipwideAIFlags' elapsed against its duration), else [dflt]; -1: not set. (The sim took 0.5 s for all, so a
         * multi-second BACK_OFF from the behaviour module lapsed early.)
         */
        fun capturedFlagLeft(name: String, dflt: Float): Float {
            val k = info?.flags?.indexOf(name) ?: -1
            if (k < 0) return -1f
            val left = info!!.flagLeft.getOrNull(k) ?: -1f
            return if (left >= 0f) left else dflt
        }
        /** DO_NOT_BACK_OFF: captured (all horizon), or set for 5 s by its burn drive's long dash (A.java:570). */
        val doNotBackOffFlag = info?.flags?.contains("DO_NOT_BACK_OFF") == true
        val doNotAvoidBorder = info?.flags?.contains("DO_NOT_AVOID_BORDER") == true
        var doNotBackOffUntil = -1f
        /** (with the side's strengths captured, [battleLost] re-evaluates the flag: the captured one holds 1 s) */
        fun doNotBackOff(time: Float) = (doNotBackOffFlag && (time < 1f || (info?.strength ?: -1f) < 0f)) || time < doNotBackOffUntil
        val phase = (hash(id) % 1000) / 1000f
        /** Its quantum disruptor (AcausalDisruptorStats, ai/system/While.java); null: none. */
        val disruptor = ship.system?.takeIf { isDisruptor(it) }?.let { Disruptor(it) }
        /** Its entropy amplifier (EntropyAmplifierStats); null: none. */
        val entropy = ship.system?.takeIf { isEntropy(it) }?.let { Entropy(it, phase) }
        /** Its support system (flares, flak, missile reloads, mine strike, interdictor, carrier systems); null: none. */
        val support = ship.system?.let { s -> supportKind(s)?.let { SupportSystem(s, it, phase) } }
        /** DELAY_STRIKE_FIRE set by its disruptor / entropy amplifier AI (sim time; the attack module may read it). */
        var delayStrikeFireUntil = -1f
        /** Its damper field (systems.md §3); null: none. */
        // (or its phase slot's: the Vanguard's damper beside its burn drive, SimShip.slotSystem)
        val damper = (ship.system?.takeIf { isDamper(it) } ?: ship.slotSystem?.takeIf { isDamper(it) })?.let { Damper(it, slot = it !== ship.system) }
        /** Its fortress shield (FortressShield.kt); null: none. KEEP_SHIELDS_ON from its AI until (sim time). */
        val fortress = ship.system?.takeIf { isFortress(it) }?.let { Fortress(it, phase) }
        var keepShieldsUntil = -1f
        /** Its phase displacer (systems.md §10) or phase teleporter; null: none. */
        val disp = ship.system?.takeIf { isDisplacer(it) || isTeleporter(it) }?.let { Displacer(it, phase) }
        /** Its mobility system under the per-system model ([MobilityRun]); null: none. */
        /** A 0..1 roll per ship and snapshot: where its system AI's interval tracker stands ([trackerFirstEval]). */
        val sysRoll = rnd(id + "#sys1st" + snap.time)
        val mob = ship.system?.let { s -> mobilityKind(s)?.let { MobilityRun(s, it, phase, trackerFirstEval(sysRoll, 0.25f, 0.5f), rnd(id + "#sysForced" + snap.time)).also { r -> r.resume(info?.burnAi) } } }
        /** Seconds its angular velocity has stayed under max(5, turn acceleration / 2) (the burn AI's `settled`). */
        var settledFor = info?.burnAi?.steady ?: 0f
        /** The burn drive is holding its shield down (noShield). */
        var mobShieldHeld = false

        // decisions
        var target = -1
        /**
         * A fighter or drone it targets instead of a ship (index into [fighterList], -1 none; [target] is -1 meanwhile):
         * vanilla's target picks take them (OO0O.java:1666-1720, BasicShipAI.java:885-920, RC7).
         */
        var ftgt = -1
        /**
         * BasicShipAI.target as a target code ([tgtCode]; -9: not read yet): set only by the maneuver pick (decision log
         * capture13: every `tg` change is `by: pick`), while the strafe's own re-pick moves [target] / [ftgt] (its
         * Öo0000 and MANEUVER_TARGET, StrafeTargetManeuverV2.java:380-400, RC7).
         */
        var aiTarget = -9
        /** The last pick set an order response's maneuver: BasicShipAI.target null ([org.starficz.combataitweaks.sim.vanilla.pickOrders]). */
        var orderNoTarget = false
        /** BasicShipAI.maxAttackRange: set by an order near its location (_c66.java:340-342), cleared by the next pick. */
        var maxAttack = Float.MAX_VALUE
        var badTarget = false
        var maneuverLeft = 0f
        /** Whether [pickManeuver] has run in this sim (its first pick takes the captured live target). */
        var picked = false
        var range = 0f
        var nextRepick = 0.5f + 0.5f * phase
        var nextSlow = 0f
        var enemiesBehind = false
        var sideCentroid = 0
        var orbitSide = if (phase < 0.5f) 1 else -1
        /** Its last frame's thrust commands as the decision log's `c` mask (bits 2 strafe left, 3 right, 4 forward, 5 back, 6 decelerate); diagnostics only. */
        var cmdMask = 0
        /** Cached steering from last full [decide] for 6.7 Hz decision / 20 Hz physics stepping. */
        var decideSkipCount = 0
        var decideReady = false
        var decideFacing = Float.NaN
        var decideRate = 0f
        /** The escape heading (movement.md §4.7): its direction (NaN: none), when it's next due, the back-off it was for. */
        var escapeCentre = Float.NaN
        var escapeWidth = 0f
        var escapeNext = -1f
        var escapeFor = false
        var highT = 0f
        var nextVentCheck = 0.5f * phase
        /**
         * DO_NOT_VENT set by its displacer AI's highThreat (sim time it lasts until); a captured flag lasts its default
         * 0.5 s (ShipwideAIFlags.FLAG_DURATION) unless something sets it again (the phase AI while cloaked).
         */
        var doNotVentUntil = capturedFlagLeft("DO_NOT_VENT", 0.5f)
        var backOffFlagUntil = capturedFlagLeft("BACK_OFF", 0.5f)
        /**
         * DO_NOT_AUTOFIRE_NON_ESSENTIAL_GROUPS until (sim time): the vent module's B back-off sets it with BACK_OFF
         * (new.java:446-448, RC7; the flag's default 0.5 s); autofire reads it ([Volley.nonEssential]).
         */
        var nonEssentialUntil = capturedFlagLeft("DO_NOT_AUTOFIRE_NON_ESSENTIAL_GROUPS", 0.5f)
        /** BACK_OFF_MIN_RANGE (its value, until): a lidar array's AI sets it for 1 s each interval with a target ([lidarFlags]). */
        var backOffMinRange = 0f
        var backOffMinUntil = -1f
        /**
         * The engine's "corner cheese" stand-off (CombatEngine.checkCornerCheese, oO0O.java:303-322): its target sits in
         * a map corner, so it gets BACK_OFF + BACK_OFF_MIN_RANGE 3,700 every second; kept all horizon against that
         * target (the sim dropped BACK_OFF after 0.5 s and closed: n49 seed 1, 153 of 296 snapshots).
         */
        val cornerTarget = if (info?.flags?.contains("STANDING_OFF_VS_SHIP_ON_MAP_BORDER") == true) ship.maneuverTargetId else null
        // the captured time since its last damage (the shield and vent AIs' 0.5 s signal); -99: none captured
        var lastDamage = info?.sinceLastDamage?.takeIf { it >= 0f }?.let { -it } ?: -99f
        /** Backing off this step (no ship-AI missile volleys then: DO_NOT_USE_FLUX). */
        /**
         * Backing off: the strafe's result each step; at the start, the captured BACKING_OFF flag (the "backing off
         * now" state; the sim used to read only BACK_OFF, the cause, so ships really retreating started advancing and
         * burned their drives at distant targets: n48 seed 1, the Mora's predicted death).
         */
        var backingOff = info?.flags?.contains("BACKING_OFF") == true
        /**
         * BACKING_OFF lasts ShipwideAIFlags' default 0.5 s past its last set (StrafeTargetManeuverV2.java:1040, O0oO.java:44,
         * RC7): [backingOff] holds until then after the strafe stops backing off; captured with its time left.
         */
        var backingOffUntil = capturedFlagLeft("BACKING_OFF", 0.5f)
        /** Vanilla's ship statistics (obf combat/entities/oooO.java), sampled every ~1 s: BACKING_OFF, nearest-enemy edge distance. */
        val backingHist = StatHistory(20)
        val nearestHist = StatHistory(20)
        var nextStat = 0f
        /**
         * The same statistics' hard-flux level and damage taken per sample, in vanilla's units: shield + armor + hull
         * damage after reductions (I.java:65-70, RC7; [takenSum], its value at the last sample).
         */
        val hardHist = StatHistory(20)
        val takenHist = StatHistory(20)
        var takenAtSample = 0f
        var takenSum = 0f
        /** Its statistics resumed from the capture ([VanillaInfo.stats]) or prefilled, at its first sample. */
        var statsSeeded = false
        /**
         * The behaviour module's DO_NOT_USE_SHIELDS (hard-flux bleed): the shield stays down until then; its next
         * evaluation (N.java, RC7: every 0.25-0.75 s); whether the real ship had it at the snapshot (the start).
         */
        /** The strafe's in-danger flag (StrafeTargetManeuverV2:462-543), set by [slowGeometry]. */
        var inDanger = false
        /** The behaviour module's stalled-outside-range check: its next evaluation (N.java:227-235, every 0.25-0.75 s). */
        var nextStall = 0f
        var noShieldAtSnapshot = info?.flags?.contains("DO_NOT_USE_SHIELDS") == true
        var noShieldUntil = capturedFlagLeft("DO_NOT_USE_SHIELDS", 1f)
        var nextBehave = 0f
        /**
         * The PURSUING flag: the pursuit sets it every frame for ShipwideAIFlags' default 0.5 s (maneuvers/super.java:213,
         * RC7), so it lapses 0.5 s after the pursuit ends, until [pursuingUntil]; captured with its time left.
         */
        var pursuing = info?.flags?.contains("PURSUING") == true
        var pursuingUntil = capturedFlagLeft("PURSUING", 0.5f)
        /** The maneuver is vanilla's pursuit (maneuvers/super.java, RC7), not the strafe: set by [pickManeuver]. */
        var inPursuit = false
        /**
         * The pursuit's state ([pursue]): its speed cap (fraction of top speed; 1 none), its slow update's next time,
         * its hold distance hold0, its strafe bias toward the enemy centroid's far side (0 none) and its retreat flag.
         */
        var pursueFrac = 1f
        var pursueNext = 0f
        var pursueHold0 = 0f
        var pursueSide = 0
        var pursueRetreat = false
        /** The threat evaluator's threat level (_c57.java, RC7; [threatLevel]) and its next evaluation (every 0.25-0.5 s). */
        var threat = 0f
        var threatNext = 0f
        /** The vent module's high-flux limit T: U(4, 10) s, re-rolled while flux is at or under 0.7 (new.java:28, 50-54, RC7). */
        var highTLimit = 4f + 6f * phase
        /** HARASS_MOVE_IN (BasicShipAI.java:1095-1102, RC7): a harassing ship moves in to its guns' range until then. */
        var harassMoveInUntil = capturedFlagLeft("HARASS_MOVE_IN", 1f)
        /** The strafe's orbit-side flip latch and its 25 % roll (StrafeTargetManeuverV2.java:430-447, RC7), the approach timer. */
        var orbitFlipped = false
        var strafeRoll = false
        /** The strafe's offensive coin (`ÔÒ0000`, random > 0.5 once per strafe, StrafeTargetManeuverV2.java:152, RC7). */
        var offenseCoin = false
        var approachT = 0f
        /**
         * The maneuver beside the strafe and the pursuit ([pickManeuver]): 0 none, [MV_ESCORT] (the escortee [escortee],
         * its slot offset, next slot pick), [MV_MOVE] (to [moveX], [moveY]), [MV_RETREAT] (retreat ordered / captured,
         * [travel]: its travel drive is on).
         */
        var mv = 0
        /** Its assignment's target ship and ordered escortee as agent indices (-2: not resolved yet, -1: none). */
        var orderTarget = -2
        var orderEscort = -2
        var escortee = -1
        var slotX = 0f
        var slotY = 0f
        var slotNext = 0f
        /** Its escort threat (EscortTargetManeuverV3.Óô0000; agent index, -1 none), refreshed with the slot. */
        var escThreat = -1
        /** The widest gap in its threats' arc around the escortee (EscortTargetManeuverV3.ÖØ0000): centre, width; NaN none. */
        var escGapC = Float.NaN
        var escGapW = 0f
        var moveX = 0f
        var moveY = 0f
        /** The move-to maneuver's picture of the enemy ([org.starficz.combataitweaks.sim.vanilla.MoveSteer]), made on first use. */
        internal var moveSteer: org.starficz.combataitweaks.sim.vanilla.MoveSteer? = null
        /** Its task after an objective's ownership change ([org.starficz.combataitweaks.sim.vanilla.objectiveTasks]); null: the snapshot's assignment. */
        internal var task: String? = null
        var retreatOrder = info?.retreating == true
        var travel = false
        /** AVOIDING_BORDER until; collision avoidance active until, its heading (NaN none), its next check. */
        var borderUntil = capturedFlagLeft("AVOIDING_BORDER", 1f)
        var avoidUntil = -1f
        var avoidHeading = Float.NaN
        var avoidNext = 0f
        /** The live broadside offset (maneuvers/V.java, re-scored every 0.5-1 s) and its preferred side's roll until. */
        var broadside = ship.bestFacingOffset
        /** [armorArc]'s sector sums of its live grid, and the grid and version they were made at (perf). */
        internal val armorSum = FloatArray(18)
        internal val armorSumN = IntArray(18)
        internal var armorSumGrid: org.starficz.combataitweaks.sim.damage.ArmorGrid? = null
        internal var armorSumVer = -1
        /** The captured armor cells' total (avgArmorFraction; fixed per run), once summed. */
        internal var capturedArmorSum = 0f
        internal var capturedArmorSet = false
        /** [broadsideOffset]'s sweep, scored once (it reads only fixed per-run data). */
        internal var broadsideScan: FloatArray? = null
        /** The threat evaluator's flee ([VentShields.kt] fleeing): running until, the threat, the 22 s clock's ready time, next check. */
        internal var fleeUntil = -1f
        internal var fleeFrom = -1
        internal var fleeReadyAt = -1f
        internal var fleeNext = 0f
        /** [dashFacingTol]'s value, once worked out (it reads only fixed per-run data); NaN: not yet. */
        internal var dashFacingTol = Float.NaN
        var broadsideNext = 0f
        /** AI Tweaks `WeaponGroups.findGroups` cache ([aitAttackFacing]). */
        internal var aitGroupsCache: List<AitWeaponGroup>? = null
        /** The strafe's crowd flag (StrafeTargetManeuverV2.java:418-452): crowded, back away through the escape gap. */
        var crowded = false
        /**
         * The strafe's back-off direction flags (StrafeTargetManeuverV2.java:426-452, RC7; set on a crowded slow update,
         * kept otherwise): [backDir] backs away (the escape wish 20 deg further back), [pressDir] presses on (30 deg less).
         */
        var backDir = false
        var pressDir = false
        /** The incoming-ordnance assessor's danger test (C.java:179-190, every 0.05-0.1 s), and when it is next due. */
        var evalDanger = false
        var evalNext = 0f
        /** A front shield's facing shift toward the biggest other threat (StrafeTargetManeuverV2.java:647-660). */
        var coverShift = 0f
        /**
         * The cover's missile part, every step ([missileCover]): the shift toward the missile threat replacing
         * [coverShift] (NaN: none), the facing base on the missile instead of the lead (NaN: none), its cover verdict.
         */
        var mslShift = Float.NaN
        var mslBase = Float.NaN
        var mslCovers = true
        /** The strafe may take the safe-vent stand-off (pickManeuver's last strafe argument: not when harassing). */
        var ventStandoff = true
        /** The orbit update's next time (every 0.2-0.4 s), and the side out of an ally's line of fire (+1: it crosses on the left). */
        var orbitNext = 0f
        var allySide = 0
        /** Damage it dealt in the statistics' units ([takenSum]'s, all deliveries), and the behaviour module's dealt series (N.java:94, RC7). */
        var dealtAllSum = 0f
        var dealtAtSample = 0f
        val dealtHist = StatHistory(20)
        /** Seconds of each use of its system in this run (the replay's system tally). */
        val sysStarts = ArrayList<Float>()
        // the phase cloak (phaseAi): phased, cooldown left, the can't-afford latch, last toggle, last attack uncloak
        var phased = info?.phase?.phasedNow == true
        var phaseCd = info?.phase?.cooldownLeft ?: 0f
        /**
         * Its time mult unphased and fully phased: a snapshot taken phased has the cloak's x3 in the ship's, shooter's
         * and defence's time mult, and the sim used to keep it all horizon, uncloaked or not (n48 seed 1: a Grendel
         * captured phased dissipated at x3 after uncloaking, left back-off and fired 13k it never fired really).
         */
        // snapshots up to 2026-11-20 (the capture's cloak key bug) recorded a phased ship's base with the cloak still in
        // it: base > 1 while phased. The ship's own time mult is 1 then, and phased / base is the cloak's max mult
        val polluted = info?.phase?.let { ph -> ph.phasedNow && ph.baseTimeMult > 1.05f && ph.phasedTimeMult > 0f } == true
        val baseTm: Float = info?.phase?.let { ph ->
            if (polluted) 1f
            else if (ph.baseTimeMult > 0f) ph.baseTimeMult else if (ph.phasedNow && ship.timeMult > 1.05f) ship.timeMult / 3f else ship.timeMult
        } ?: ship.timeMult
        val phasedTm: Float = info?.phase?.let { ph ->
            if (polluted) ph.phasedTimeMult / ph.baseTimeMult else if (ph.phasedTimeMult > 0f) ph.phasedTimeMult else baseTm * 3f
        } ?: ship.timeMult
        fun tm(): Float = (if (info?.phase == null) ship.timeMult else if (phased) phasedTm else baseTm) * sysTm
        /** Its temporal shell (TemporalShellStats); null: none. [sysTm]: the shell's factor on its time mult now. */
        val temporal = ship.system?.takeIf { isTemporalShell(it) }?.let { TemporalShell(it, phase) }
        var sysTm = 1f
        /** The phased top-speed cut in the captured top speed (a snapshot taken phased), else 1. */
        val capturedPhaseSpeedMult = if (info?.phase?.phasedNow == true) phaseSpeedMult(info.phase, ship.hardFluxLevel) else 1f
        /** Vanilla's attack uncloak waits rand(2-8) s since the last one (shields.md §4; unknown before: from the snapshot). */
        var attackUncloakGap = 2f + 6f * ((hash(ship.id + "uncloak") % 1000) / 1000f)
        var phaseLatch = false
        var phaseToggleAt = -99f
        var uncloakedAt = -99f
        /** CAT ships: when CAT's shield rule last raised the shield ([catShield], the frame AI's raisedAt; sim time). */
        var catRaisedAt = -99f
        /** When a beam hit last landed on it (sim time; CAT's shield rule: a beam on the ship). */
        var beamAt = -99f
        /**
         * Raw landed per source, accumulated in place ([rawByAcc]: one float each; a boxed Float per hit before) and
         * copied out as [rawBy] when the run ends, in the accumulator's order (the same key set and insertion history,
         * so the same iteration order).
         */
        val rawByAcc = HashMap<String, FloatArray>()
        val rawBy = HashMap<String, Float>()
        /** [rawBy] split by delivery (projectile, missile, beam): the replay's dealt audit. */
        val rawByDel = if (diag) HashMap<String, FloatArray>() else null
        val targets = arrayOfNulls<String>(steps)
        val raw = if (diag) FloatArray(steps) else null
        var rawSum = 0f
        val rawAll = FloatArray(steps)
        var rawAllSum = 0f
        /** Shield flux of the hits that landed in each of the last [SHIELD_RATE_STEPS] steps (a ring), and this step's. */
        val shieldIn = FloatArray(SHIELD_RATE_STEPS)
        var shieldInNow = 0f
        /** The vent / shield / phase modules' state (threat evaluator, scans, timers; sim/vanilla/ThreatEval.kt). */
        var vs: VsState? = null
        /**
         * SAFE_VENT from the vent module, until (captured with its time left: a ship venting at the snapshot keeps the
         * strafe's safe-vent hold, StrafeTargetManeuverV2.java:976-1023, RC7); shield coverage of the biggest other threat.
         */
        var safeVentUntil = capturedFlagLeft("SAFE_VENT", 1f)
        var covers = true
        var lastHull = def?.hull ?: 0f
        var lastRawAll = 0f
        val vents = ArrayList<Float>()
        var wasVenting = def?.isVenting == true

        fun flux(): Float { val st = stepper ?: return 0f; return st.flux / max(1f, st.maxFlux) }
        fun hard(): Float { val st = stepper ?: return ship.hardFluxLevel; return st.hardFlux / max(1f, st.maxFlux) }
        fun fluxAvailable(): Float { val st = stepper ?: return 0f; return st.maxFlux - st.flux }
        fun overloadLeft(): Float { val st = stepper ?: return 0f; return st.overloadLeft }
        fun venting(): Boolean { val st = stepper ?: return false; return st.venting }
        fun ventLeft(): Float { val st = stepper ?: return 0f; return st.ventLeft }
        fun down() = overloadLeft() > 0f || venting()
        fun disabled(ovl: Float, vent: Float) = overloadLeft() > ovl || (venting() && ventLeft() > vent)
        fun threatRange() = info?.threatRange ?: max(300f, ship.weaponReach)
        // the hull size's order and weight, fixed per ship (read in many per-pair scans: kept, not re-switched)
        private val ordV = when (ship.hullClass) {
            HullClass.FIGHTER -> 1; HullClass.FRIGATE -> 2; HullClass.DESTROYER -> 3; HullClass.CRUISER -> 4
            HullClass.CAPITAL -> 5; HullClass.OTHER -> 2
        }
        private val weightV = when (ship.hullClass) {
            HullClass.FIGHTER, HullClass.FRIGATE, HullClass.OTHER -> 1f; HullClass.DESTROYER -> 2f
            HullClass.CRUISER -> 4f; HullClass.CAPITAL -> 8f
        }
        fun ord() = ordV
        fun weight() = weightV
    }

    /**
     * The ships (no fighters, no modules), by index. An array, not a list (perf, 2026-11-19): the run loop walks it a
     * dozen times per step, and with run() too big for the JIT to inline every list iterator, each walk allocated an
     * ArrayList iterator (18 % of the planner's allocation in a game, n66 seed 1).
     */
    internal val agents: Array<Agent> = snap.ships.filter { !it.isFighter && !it.isModule }
        .mapIndexed { k, s -> Agent(s, k) }.toTypedArray()

    internal fun hash(s: String): Long {
        val h = if (p.rollSalt == 0) s.hashCode() else hashDigits(31 * s.hashCode() + '#'.code, p.rollSalt)
        return h.toLong() and 0x7fffffffL
    }

    /**
     * [hash] of `a.id + t.id + x + i` (the attack module's missile roll) without building the string: String.hashCode
     * composes (h(uv) = h(u) x 31^|v| + h(v), in Int arithmetic), so the same value (perf: the concatenation and its
     * hashing per target x missile type x evaluation were ~4 % of the sim's CPU).
     */
    internal fun rollHash(a: Agent, t: Agent, x: Int, i: Int): Long {
        var h = a.id.hashCode() * t.idPow31 + t.id.hashCode()
        h = hashDigits(h, x)
        h = hashDigits(h, i)
        if (p.rollSalt != 0) h = hashDigits(31 * h + '#'.code, p.rollSalt)
        return h.toLong() and 0x7fffffffL
    }

    /** String hash [h] continued over the decimal digits of [v] (as `"" + v` appends them). */
    internal fun hashDigits(h0: Int, v: Int): Int {
        var h = h0
        var x = v.toLong()
        if (x < 0) { h = 31 * h + '-'.code; x = -x }
        var div = 1L
        while (div * 10 <= x) div *= 10
        while (div > 0) { h = 31 * h + ('0'.code + (x / div).toInt()); x %= div; div /= 10 }
        return h
    }

    /**
     * A fighter (sim/vanilla/Fighters.kt): it flies with its [wing] (attack runs at the wing's target, escorting its
     * carrier, home to rearm) and fires at its target. [id]: its own; a slot its bay rebuilds that the snapshot had
     * no fighter for ([phantom]) takes a wingmate's [ship] as its template and its own id.
     */
    internal inner class Fighter(val ship: SimShip, val id: String = ship.id) {
        val phantom = id != ship.id
        val body = Body(ship)
        val lim = EngineLimits(ship)
        val tl = Timeline(steps)
        var target = -1
        /**
         * Its hit points as a target: the captured hull (older snapshots: a
         * typical fighter's, 400, at its hull level); killed, it stops flying and firing until its bay rebuilds it.
         */
        val maxHp = if (ship.hitpoints > 0f) ship.hitpoints / ship.hullLevel.coerceIn(0.05f, 1f) else FIGHTER_HP
        var hp = if (ship.hitpoints > 0f) ship.hitpoints else FIGHTER_HP * ship.hullLevel.coerceIn(0.05f, 1f)
        /** Not in space: killed, landed (or landing) or waiting in its bay. */
        var dead = false
        val sink = FireControl(fighterDefense(ship, maxHp, id), ship.owner, tl)
        val queue = PriorityQueue(compareBy<Hit> { it.time })
        /** Each queued projectile's aim point: where the fighter would be when it lands ([fighterDamage]). */
        val aim = java.util.IdentityHashMap<Hit, FloatArray>()
        var consumed = 0
        var launchedConsumed = 0
        /** Its wing; its place among the wing's flying members (0: the leader). */
        var wing: Wing? = null
        var slot = 0
        /** Flying home to rearm (M.orderReturn); landing until [landAt] (-1: not landing). */
        var returning = false
        var landAt = -1f
        /** The attack run's pass (POST_ATTACK_RUN) lasts until; no fire until (FighterAI.doNotFireDelay). */
        var postRunUntil = -1f
        var noFireUntil = -1f
        /** Silent this step (dead, landing, or before [noFireUntil]); set by [flyFighters]. */
        var holdFire = false
        val seed = hash(id).toInt()
        var draws = 0
        var gun: Gun? = null
        /** Its index in the run's fighters ([fighterList]): fighter targets are coded -2 - index. */
        var index = 0
        /** A wingman's swarm target (maneuvers/M: a target code, -1: none) and when it next re-picks. */
        var swarm = -1
        var swarmNext = 0f
        /** Its guns' optimal (longest non-missile) and shortest ranges (the attack AI's, AttackRunManeuver :52-60). */
        var optRange = 500f
        var minRange = 500f
        /**
         * A recall device lands it at this time (phased until then: no fire, no hits; RecallDeviceStats), -1 none; a
         * reserve deployment's extra fighter heads home for refit at [refitAt] (Ship.setFighterTimeBeforeRefit), -1 none.
         */
        var recallAt = -1f
        var refitAt = -1f
        /** Docked by its drone launcher's recall ([droneOrder]); a deploy launches it again. */
        var docked = false
        /** Hidden from the other side by the fog of war now (captured; refreshed by [updateFog]). */
        var hidden = ship.fogHidden
        /** Previous-step position for 10 Hz fighter stepping midpoint interpolation. */
        var prevX = body.x
        var prevY = body.y
        var prevFacing = body.facing
    }

    /** One shooter's guns: its volley, the hostile sinks it fires at, its flux gate and its damage system's uses. */
    internal class Gun(val id: String, val shooter: SimShooter, val tl: Timeline, val volley: Volley,
                      val index: Map<String, Int>, val targets: List<FireControl>, val gate: FluxGate,
                      val ownFlux: ShooterFlux?) {
        var sysNext = max(shooter.systemThreat?.readyIn ?: 0f, shooter.silenceTime)
        /** Per weapon: disabled by damage this step ([weaponDamage]; the volley's [Volley.disabled]); null: none yet. */
        var dis: BooleanArray? = null
        /** Per weapon its threat hit strength ([shotStrength]: fixed per run), made on first use. */
        var shotStr: FloatArray? = null
        /** [index] by agent index and by [fighterList] index of the fighter's ship id (-1: none), made on first use. */
        var indexByAgent: IntArray? = null
        var indexByFighterShip: IntArray? = null
        /** Its PD weapons' indices, and which are held this step. */
        val pd: IntArray
        /** The least of its PD weapons' hold reaches (range + 50): a live missile within it holds every one. */
        val pdReach: Float
        val hold = BooleanArray(shooter.weapons.size)
        var pdHeldAny = false
        /** Its point defense against missiles, and per weapon its twin there (-1: none): a PD gun busy with a missile. */
        var pdFire: PdFire? = null
        var pdTwin: IntArray? = null
        /**
         * Missiles the ship AI fires itself, never on autofire: STRIKE, limited to 20 rounds or fewer, or not aimable
         * (DO_NOT_AIM / GUIDED_POOR, missile-fire.md §1 eligible(): n46 seed 6, an Executor's Locusts autofired 12k in
         * 10 s in the sim).
         */
        var manual: IntArray
        val force = BooleanArray(shooter.weapons.size)
        /** The attack module's plan target's agent index (-1: none yet), and its state ([attackModule], [AttackState]). */
        var planAgent = -1
        val atk = AttackState(shooter)
        var sysUses = shooter.systemThreat?.uses ?: 0
        /** The drone strike's drones (fractional: the next one rebuilding), at most, its AI's next evaluation. */
        val dsMax = shooter.systemThreat?.takeIf { it.isDroneStrike() }?.let { if (it.maxDrones > 0) it.maxDrones else 2 } ?: 0
        var dsDrones = shooter.systemThreat?.takeIf { it.isDroneStrike() }?.let { if (it.drones >= 0) it.drones.toFloat() else dsMax.toFloat() } ?: 0f
        /** Weapon-boost system uses already added to the agent's sysStarts. */
        var boostUsesSeen = 0
        var dsNextEval = 0f
        /** The EMP AI's next evaluation; the emitter's ACTIVE window (its arcs) and its next arc. */
        var empNextEval = 0f
        var empArcFrom = -1f
        var empArcUntil = -1f
        var empNextArc = 0f
        /** Per target: its agent index (-1: none); lazily populated from [sharedTargetAgent] to preserve init order. */
        var targetAgent: IntArray? = null
        var sharedTargetAgent: IntArray? = null
        /**
         * Autofire's ammo latches (private.java:134-181, RC7): USE_LESS_VS_SHIELDS weapons, and regenerating-ammo
         * weapons that aren't PD or DO_NOT_CONSERVE (missiles too); their latches (true: may start firing).
         */
        val regen: IntArray
        val regenOk = BooleanArray(shooter.weapons.size) { true }
        /** Precomputed static reach bounds for [weaponScan] and [threatWeapons] early exits. */
        val maxScanReach: Float
        val threatMaxR: Float
        val threatMinNonBeamRange: Float
        val threatBaseReach: Float
        val threatHasReach: Boolean
        init {
            val ws = shooter.weapons
            var nPd = 0; var minPdR = Float.MAX_VALUE
            var nMan = 0; var nReg = 0
            var scanR = 0f; var tMaxR = 0f; var tMinNb = 1e9f; var tBaseR = 0f; var tHas = false
            for (k in ws.indices) {
                val wp = ws[k]
                if (wp.pd) { nPd++; val pr = wp.range + 50f; if (pr < minPdR) minPdR = pr }
                if (wp.missile != null && (wp.strike || wp.ammo in 0..20 ||
                    wp.aimHint == 1 || (wp.aimHint == 2 && wp.mode == FireMode.GUIDED_MISSILE && wp.ammo > 20))) nMan++
                if (wp.lessVsShields || (wp.ammo >= 0 && wp.maxAmmo in 1..100000 && wp.ammoPerSecond > 0f && !wp.pd && !wp.doNotConserve &&
                    !wp.hint(WeaponHint.DO_NOT_CONSERVE))) nReg++
                val beam = wp.mode == FireMode.BEAM || wp.mode == FireMode.BURST_BEAM
                val sr = wp.range + if (beam) 0f else 150f
                if (sr > scanR) scanR = sr
                val poor = wp.missile != null && (wp.noAim || wp.aimHint == 1)
                val r = wp.range + if (!beam && !poor && wp.fadeRange > 0f) wp.fadeRange else 0f
                if (r > tMaxR) tMaxR = r
                if (!beam) { val mr = max(1f, wp.range); if (mr < tMinNb) tMinNb = mr }
                if (!poor && !wp.bomb) { tHas = true; if (r > tBaseR) tBaseR = r }
            }
            val pdArr = if (nPd == 0) EMPTY_INTS else IntArray(nPd)
            val manArr = if (nMan == 0) EMPTY_INTS else IntArray(nMan)
            val regArr = if (nReg == 0) EMPTY_INTS else IntArray(nReg)
            if (nPd > 0 || nMan > 0 || nReg > 0) {
                var pi = 0; var mi = 0; var ri = 0
                for (k in ws.indices) {
                    val wp = ws[k]
                    if (wp.pd) pdArr[pi++] = k
                    if (wp.missile != null && (wp.strike || wp.ammo in 0..20 ||
                        wp.aimHint == 1 || (wp.aimHint == 2 && wp.mode == FireMode.GUIDED_MISSILE && wp.ammo > 20))) manArr[mi++] = k
                    if (wp.lessVsShields || (wp.ammo >= 0 && wp.maxAmmo in 1..100000 && wp.ammoPerSecond > 0f && !wp.pd && !wp.doNotConserve &&
                        !wp.hint(WeaponHint.DO_NOT_CONSERVE))) regArr[ri++] = k
                }
            }
            pd = pdArr; pdReach = if (nPd == 0) 0f else minPdR
            manual = manArr; regen = regArr
            maxScanReach = scanR; threatMaxR = tMaxR; threatMinNonBeamRange = tMinNb
            threatBaseReach = tBaseR; threatHasReach = tHas
        }
    }

    fun run(): Map<String, Result> {
        val r = Run()
        r.stepTo(steps)
        return r.results()
    }

    /**
     * One run in progress: [run] in pieces (setup at construction, [step] per step, [results] at the end), so the
     * offline tools can step a run, fork it (tools/oracle SimFork: a deep copy of the sim and this) and change the CAT
     * ships' policy between steps. Pure code motion from run(): the same statements in the same order.
     */
    internal inner class Run {
        /** The sim this run belongs to (a fork's: the copied sim). */
        internal val sim: VanillaSim get() = this@VanillaSim
        init {
            SimDebug.firedByWeapon.clear()
            if (SimDebug.ship != null) SimDebug.out("  sim: CAT vents now " +
                snap.cat.filter { catPolicy.ventsNow(it) || catPolicy.ventAt(it) <= 0f }.joinToString(",") { it.take(8) } + "; retreat " +
                snap.cat.joinToString(" ") { "${it.take(4)}@${catPolicy.retreatAt(it).let { r -> if (r >= NEVER) "-" else "%.1f".format(r) }}" })
        }
        internal val fighters = buildFighters()
        internal val agentById = agents.associateBy { it.id }

        // fire: a sink per ship with defences, each shooter's volley over the hostile ones
        private val sinkOf = LinkedHashMap<String, FireControl>()
        init {
            for (a in agents) if (a.def != null) sinkOf[a.id] = FireControl(a.def, a.owner, a.tl).also { s ->
                shieldViewFor(a)?.let { s.shield = it }
                s.targetGate = a.stepper?.gate
                s.shieldCacheOn = true
            }
        }
        // the fire audit: what each shooter fired (projectiles, missiles) and what of it landed, per step (diagnostics only)
        internal val firedBy = if (diag) HashMap<String, FloatArray>() else null
        internal val landedBy = if (diag) HashMap<String, FloatArray>() else null
        // every delivery, beams included (v3's trade rule and vent gaps)
        internal val dealtAllBy = HashMap<String, FloatArray>()
        init {
            if (diag) {
                for (sink in sinkOf.values) { sink.firedBy = firedBy; sink.audit = audit }
                for (f in fighters) { f.sink.firedBy = firedBy; f.sink.audit = audit }
            }
        }
        // per-side shared hostile target lists, TargetPass, id->idx map, agentIdx & targetAgent arrays (built once per side)
        private val sideCache = SideTargetsCache(sinkOf, fighters, agents, agentById)
        init {
            // ship-aimed shots blocked by the target side's fighters on the line of fire (n57: one fighter within 70 of the
            // line took 10-16 %, two or three ~40 %, four or more ~60 %; agents/fighters57)
            if (fighters.isNotEmpty()) for (sink in sinkOf.values) sink.blocking = { owner, fx, fy, i ->
                val tl = sink.targetTimeline
                val tx = tl.x[i]; val ty = tl.y[i]
                var n = 0
                for (f in fighters) {
                    if (f.dead || f.ship.owner == owner || f.ship.owner !in 0..1) continue
                    val px = f.body.x; val py = f.body.y
                    if (Steer.segmentDist2(px, py, fx, fy, tx, ty) < 70f * 70f) n++
                }
                when { n == 0 -> 1f; n == 1 -> 0.88f; n <= 3 -> 0.6f; else -> 0.4f }
            }
        }
        // hulks and phased ships, refilled each step (autofire's hulk-in-line hold)
        private val hulkSet = HulkSet(agents.size)
        init {
            hulkSet.extX = field.x; hulkSet.extY = field.y; hulkSet.extR = field.r; hulkSet.extN = field.n
        }
        private val built = buildGuns(fighters, sideCache, hulkSet)
        private val guns = built.guns
        private val gunAgent = built.gunAgent
        private val gunFighter = built.gunFighter
        private val gunIndex = built.gunIndex
        init {
            gunOf = built.gunOf
            fighterList = fighters
            gunByAgent = built.gunByAgent
            gunByFighterShip = Array(fighters.size) { gunOf[fighters[it].ship.id] }
            fighterSupport = Array(fighters.size) { k -> fighters[k].ship.system?.let { s -> supportKind(s)?.let { SupportSystem(s, it, 0.5f) } } }

        }
        // missiles: each target's flights, stepped as its path comes in (guidance, MIRVs, DEMs, its point defense)
        private val missiles = HashMap<String, MissileSim>()
        // point defense fleet-wide: one PdFire per ship with PD, on its own path, silent
        // while it is dead, venting, overloaded or phased, shared by every missile sim of its side
        private val pdOfSide = HashMap<Int, ArrayList<PdFire>>()
        init {
            for (a in agents) {
                val pd = inputs.pointDefense[a.id]?.takeIf { it.weapons.isNotEmpty() } ?: continue
                pdOfSide.getOrPut(a.owner) { ArrayList() } += pdFireFor(a, pd, firedBy, if (p.realRolls) p.rollSalt else null)
            }
            // fighters' PD guns too (n57: ~5-9 % of missile damage taken in carrier fights)
            for (f in fighters) {
                val sh = inputs.shooterById[f.ship.id] ?: continue
                val ws = sh.weapons.filter { it.pd }.map { w ->
                    PdWeapon(w.mountX, w.mountY, w.slotAngle, w.arc, w.turnRate, w.range,
                        if (w.mode == FireMode.BEAM || w.mode == FireMode.BURST_BEAM) PdWeapon.BEAM_SPEED else w.speed,
                        w.spread, w.sustainedDps, 2f, idleTurnRate = w.idleTurnRate)
                }
                if (ws.isNotEmpty()) pdOfSide.getOrPut(f.ship.owner) { ArrayList() } += PdFire(PointDefense(ws, f.ship.collisionRadius), f.tl, null, silent = { f.holdFire },
                    seed = if (p.realRolls) hash(f.id).toInt() else 0, rollSalt = if (p.realRolls) p.rollSalt else null)
            }
        }
        private val pdFleetBySide = arrayOf(pdOfSide[0]?.let { PdFleet(it) }, pdOfSide[1]?.let { PdFleet(it) })
        private val sinkAt = arrayOfNulls<FireControl>(agents.size)
        private val missileOfAgent = arrayOfNulls<MissileSim>(agents.size)
        private val queueOf = arrayOfNulls<PriorityQueue<Hit>>(agents.size)
        private val sinkAgentList = ArrayList<Agent>(agents.size)
        private val sinkCtrlList = ArrayList<FireControl>(agents.size)
        private val sinkMsList = ArrayList<MissileSim>(agents.size)
        private val sinkQList = ArrayList<PriorityQueue<Hit>>(agents.size)
        init {
            for (a in agents) if (a.def != null) {
                val fleet = if (a.owner in 0..1) pdFleetBySide[a.owner] else null
                val sk = sinkOf[a.id]!!
                val ms = MissileSim(a.def, a.owner, a.tl, pd = inputs.pointDefense[a.id],
                    fleetPd = if (fleet == null) pdOfSide[a.owner] ?: emptyList() else null)
                    .also { it.pdFleet = fleet; it.audit = audit; it.firedBy = firedBy
                        it.hitShape = HitShape { x, y, i -> sk.collisionRadius(x, y, i) }
                        it.aimShape = HitShape { x, y, i -> sk.effRadius(x, y, i, withShield = false) } }
                val q = PriorityQueue(compareBy<Hit> { it.time })
                missiles[a.id] = ms
                sinkAt[a.index] = sk
                missileOfAgent[a.index] = ms
                queueOf[a.index] = q
                sinkAgentList += a; sinkCtrlList += sk; sinkMsList += ms; sinkQList += q
            }
            // missiles without a target (rockets, unguided second stages) and two-stage missiles past their aiming fly on
            // straight: see unguidedSink
            for (m in inputs.missiles) (if (m.fliesStraight()) unguidedSink(missiles, m) else missiles[m.targetId!!])?.launch(m)
        }
        // projectiles already in flight at the snapshot: position, velocity and time left (the field's: [startShots])
        private val shots = shotField.capXY
        private val shotInfo = shotField.capInfo

        // projectiles' aim points (where they miss a moving target), by hit
        private val aim = java.util.IdentityHashMap<Hit, FloatArray>()
        // looked up once per run (perf): each sink's ship, missiles, queue and how far its lists have been taken
        private val sinkList = sinkCtrlList.toTypedArray()
        private val sinkAgent = sinkAgentList.toTypedArray()
        private val sinkMissiles = sinkMsList.toTypedArray()
        private val sinkQueue = sinkQList.toTypedArray()
        private val consumed = IntArray(sinkList.size)
        private val launchedConsumed = IntArray(sinkList.size)
        private val missileConsumed = IntArray(sinkList.size)
        private val shipBlockerGrid = SpatialGrid(512f, agents.size)
        private val fighterBlockerGrid = SpatialGrid(512f, fighters.size.coerceAtLeast(8))
        init {
            // missiles run into other hostile ships on the way (engine collisions; v3.5 4c): those ships take the hit
            missileBlockers(sinkAt, shipBlockerGrid, fighterBlockerGrid) { k, h -> queueOf[k]?.add(h) }.let { blk ->
                for (ms in sinkMissiles) ms.blockers = blk
            }
        }
        // missiles whose target died re-acquire the nearest hostile ship (MissileAI.acquireAndPrepare)
        private val missileRepick = nearestMissileSim(missiles)
        private val missileSims = sinkMissiles
        private val missileOwner = Array<Int?>(sinkAgent.size) { sinkAgent[it].owner }
        init {
            catMissileSims = missileSims
            catMissileOwner = IntArray(missileSims.size) { missileOwner[it] ?: -1 }
        }
        private val activeMs = ActiveMissileSims(missileSims, catMissileOwner).also { it.refresh() }
        init {
            activeMissiles = activeMs
            // gunfire meets the hostile missiles on its line of fire; real rolls under the roll salt
            wireMissileFire(missileSims, sinkOf.values + fighters.map { it.sink }, if (p.realRolls) p.rollSalt else null,
                { id -> inputs.shooterById[id]?.missileGuidance ?: -1f })
            // every projectile in flight on the field, for vanilla's incoming-damage scan (IncomingScan.kt)
            startShots(missileSims, sinkOf.values, fighters)
        }
        // per step, per side: the live missiles flying at its ships (reused buffers: zero per-step allocation)
        private val liveCache = LiveMissileCache(activeMs)
        internal var stepNow = 0
        init {
            missileXY = { own -> liveCache.xy(own, stepNow) }
            missileGuided = { own -> liveCache.guided(own, stepNow) }
            missileZap = { own, x, y, reach ->
                var best: MissileSim? = null; var bestD = reach
                if (own in 0..1) {
                    val list = activeMs.bySide[own]; val n = activeMs.bySideN[own]
                    for (mk in 0 until n) {
                        val ms = list[mk]!!
                        val d = ms.nearestLive(x, y)
                        if (d <= bestD) { bestD = d; best = ms }
                    }
                } else {
                    for (mk in missileSims.indices) if (missileOwner[mk] == own) {
                        val d = missileSims[mk].nearestLive(x, y)
                        if (d <= bestD) { bestD = d; best = missileSims[mk] }
                    }
                }
                best != null && best.zapNearest(x, y, reach).also { if (it) { activeMs.refresh(); liveCache.invalidate() } }
            }
            forEachHostileMissile = { a, v ->
                val own = a.owner
                if (own in 0..1) {
                    val list = activeMs.bySide[own]; val n = activeMs.bySideN[own]
                    for (mk in 0 until n) list[mk]!!.forEachLive(v)
                } else {
                    for (mk in missileSims.indices) if (missileOwner[mk] == own) missileSims[mk].forEachLive(v)
                }
            }
            forEachHostileDem = { a, v ->
                val own = a.owner
                if (own in 0..1) {
                    val list = activeMs.bySide[own]; val n = activeMs.bySideN[own]
                    for (mk in 0 until n) list[mk]!!.demFlights(v)
                } else {
                    for (mk in missileSims.indices) if (missileOwner[mk] == own) missileSims[mk].demFlights(v)
                }
            }
            missileImminent = { a, tLook, out ->
                out[0] = Float.NaN; out[1] = 0f
                val front = a.def?.shield == ShieldKind.FRONT
                val own = a.owner
                if (own in 0..1) {
                    val list = activeMs.bySide[own]; val n = activeMs.bySideN[own]
                    for (mk in 0 until n)
                        list[mk]!!.imminent(a.body.x, a.body.y, a.body.vx, a.body.vy, a.ship.collisionRadius, tLook, front, out)
                } else {
                    for (mk in missileSims.indices) if (missileOwner[mk] == own)
                        missileSims[mk].imminent(a.body.x, a.body.y, a.body.vx, a.body.vy, a.ship.collisionRadius, tLook, front, out)
                }
            }
            missileDamageNear = { a, range ->
                var sum = 0f
                val own = a.owner
                if (own in 0..1) {
                    val list = activeMs.bySide[own]; val n = activeMs.bySideN[own]
                    for (mk in 0 until n) sum += list[mk]!!.damageWithin(a.body.x, a.body.y, range)
                } else {
                    for (mk in missileSims.indices) if (missileOwner[mk] == own) sum += missileSims[mk].damageWithin(a.body.x, a.body.y, range)
                }
                sum
            }
            missileDecoy = { own, x, y, reach, p, cloud ->
                var n = 0
                if (own in 0..1) {
                    val list = activeMs.bySide[own]; val an = activeMs.bySideN[own]
                    for (mk in 0 until an) n += list[mk]!!.decoy(x, y, reach, p, cloud)
                } else {
                    for (mk in missileSims.indices) if (missileOwner[mk] == own) n += missileSims[mk].decoy(x, y, reach, p, cloud)
                }
                if (n > 0) { activeMs.refresh(); liveCache.invalidate() }
                n
            }
            missileLure = { own, x, y, range, chance, fid, i ->
                if (own in 0..1) {
                    val list = activeMs.bySide[own]; val an = activeMs.bySideN[own]
                    for (mk in 0 until an) list[mk]!!.lure(x, y, range, chance, fid, own, i) { id -> inputs.shooterById[id] }
                } else {
                    for (mk in missileSims.indices) if (missileOwner[mk] == own)
                        missileSims[mk].lure(x, y, range, chance, fid, own, i) { id -> inputs.shooterById[id] }
                }
            }
            launchMine = { t, m -> missileOfAgent[t.index]?.launch(m); activeMs.refresh(); liveCache.invalidate() }
            incomingOf = { a -> queueOf[a.index] }
            // vanilla's missile-threat count for a ship: every hostile live missile (those flying at its side's ships)
            missileThreats = { a, within ->
                var n = 0
                val armor = a.def?.armor?.rating ?: 0f
                val hull = a.stepper?.hull ?: 0f
                val own = a.owner
                if (own in 0..1) {
                    val list = activeMs.bySide[own]; val an = activeMs.bySideN[own]
                    for (mk in 0 until an)
                        n += list[mk]!!.threatCount(a.body.x, a.body.y, a.body.vx, a.body.vy, armor, hull, within)
                } else {
                    for (mk in missileSims.indices) if (missileOwner[mk] == own)
                        n += missileSims[mk].threatCount(a.body.x, a.body.y, a.body.vx, a.body.vy, armor, hull, within)
                }
                n
            }
            missileEtaAt = { a -> missileOfAgent[a.index]?.minEta(a.body.x, a.body.y, a.body.vx, a.body.vy) ?: Float.MAX_VALUE }
            missilesInbound = { a, within, buf -> missileOfAgent[a.index]?.inbound(a.body.x, a.body.y, a.body.vx, a.body.vy, within, buf) ?: 0 }
            missileHeavy = { a, range ->
                var n = 0
                val own = a.owner
                if (own in 0..1) {
                    val list = activeMs.bySide[own]; val an = activeMs.bySideN[own]
                    for (mk in 0 until an) n += list[mk]!!.heavyCount(a.body.x, a.body.y, range, a.body.vx, a.body.vy)
                } else {
                    for (mk in missileSims.indices) if (missileOwner[mk] == own) n += missileSims[mk].heavyCount(a.body.x, a.body.y, range, a.body.vx, a.body.vy)
                }
                n
            }
            missileHeavyAt = { a, range ->
                var n = 0
                val list = activeMs.all; val an = activeMs.allN
                for (mk in 0 until an) n += list[mk]!!.heavyCountFor(a.id, a.owner, a.body.x, a.body.y, range, a.body.vx, a.body.vy)
                n
            }
        }
        // CAT ships' targets; the oracle's paths (CAT ships on one fly it instead of steering)
        private val catTl = Array(agents.size) { k -> if (agents[k].cat) catPaths?.get(agents[k].id) else null }
        private val oraclePath = Array(agents.size) { k -> if (agents[k].cat) null else catPaths?.get(agents[k].id) }
        private val catTargets = Array(agents.size) { k -> if (!agents[k].cat) null else arrayOfNulls<String>(steps) }
        internal var steer = CatSteering(catPolicy, catPaths)
        init {
            steering = steer
        }
        // CAT ships' bleeds by agent index (until when the shield is held down, from t = 0; the policy looked up once;
        // the later re-plans renew it, [catReplan])
        internal val catBleed = FloatArray(agents.size) { if (agents[it].cat) catPolicy.bleed(agents[it].id) else 0f }
        // steps between re-plan checks (0: none; ReplanDrops)
        private val checkEvery = if (snap.cat.isNotEmpty()) ReplanDrops.every() else 0

        // each defended ship's landing callback for its stepper, built once (perf, 2026-11-19: a capturing lambda per
        // ship per step was ~7 % of the planner's allocation); landEnd / landStep are this step's end and index
        internal var landEnd = 0f
        internal var landStep = 0
        private val landing = Array<(() -> Hit?)?>(agents.size) { k ->
            val a = agents[k]
            val st = a.stepper
            if (st == null) null else {
                val q = queueOf[k]
                val hr = a.def?.hitRadius ?: a.ship.collisionRadius
                val sk = sinkAt[k]
                // the last hit handed to the stepper, and the ship's damage after reductions before it: the stepper
                // applies each hit before asking for the next, so the next call measures it (the statistics' units)
                var applied: Hit? = null
                var appliedAgent: Agent? = null
                var takenBefore = 0f
                // 1-entry cache by sourceId (most hits arrive in bursts from the same shooter: skips 6-7 HashMap lookups/hit)
                var cSrcId: String? = null
                var cAgent: Agent? = null
                var cShooter: SimShooter? = null
                var cMod: SourceMods? = null
                var cRawAcc: FloatArray? = null
                var cRawDel: FloatArray? = null
                var cDealt: FloatArray? = null
                var cLanded: FloatArray? = null
                val f: () -> Hit? = {
                    applied?.let {
                        val d = st.damageTaken - takenBefore
                        a.takenSum += d
                        appliedAgent?.let { it.dealtAllSum += d }
                        applied = null
                    }
                    var next: Hit? = null
                    while (q != null && q.isNotEmpty() && q.peek().time < landEnd) {
                        val h = q.poll()
                        val pt = aim.remove(h)
                        // a projectile lands only if the target is where it was aimed (within its hit radius)
                        if (pt != null && length(a.body.x - pt[0], a.body.y - pt[1]) > hr) { audit?.leadMiss(h); continue }
                        // a phased ship takes no hits: shots and missiles pass through it (the stepper drops them too,
                        // Defense.applyHit), so none count as raw on it or as the shooter's landed
                        if (st.phased) continue
                        // the per-battle calibration's scale on what lands on this side (null in every default run)
                        p.takenScale?.let { sc -> if (a.owner in sc.indices) h.damage *= sc[a.owner] }
                        val sid = h.sourceId
                        if (sid != cSrcId) {
                            cSrcId = sid
                            cAgent = agentById[sid]
                            cShooter = inputs.shooterById[sid]
                            cMod = sourceMods?.get(sid)
                            cRawAcc = a.rawByAcc.getOrPut(sid) { FloatArray(1) }
                            cRawDel = a.rawByDel?.getOrPut(sid) { FloatArray(3) }
                            cDealt = dealtAllBy.getOrPut(sid) { FloatArray(steps) }
                            cLanded = null
                        }
                        cRawAcc!![0] += h.damage
                        cRawDel?.let { it[when (h.delivery) { Delivery.MISSILE -> 1; Delivery.BEAM -> 2; else -> 0 }] += h.damage }
                        a.shieldInNow += st.shieldFluxOf(h)
                        a.rawAllSum += h.damage
                        if (h.delivery == Delivery.BEAM) a.beamAt = landEnd
                        cDealt!![landStep] += h.damage
                        if (diag && h.delivery != Delivery.BEAM) {
                            // the audit's raw / landed (Result.raw / landed: the replay alone reads them) as the trace counts it
                            val tr = SourceMods.traceRaw(h, cShooter, a.def?.hullClass,
                                cMod, a.body.x, a.body.y, hr, st.shieldUp)
                            a.rawSum += tr
                            // the trace credits no shooter for EMP arcs ([FireControl.untraced]): no one's landed
                            if (sk?.untraced(h) != true) {
                                val lr = cLanded ?: landedBy!!.getOrPut(sid) { FloatArray(steps) }.also { cLanded = it }
                                lr[landStep] += tr
                            }
                            audit?.landed(h, landStep, steps, st.shieldUp, a.id)
                        }
                        next = h
                        applied = h; appliedAgent = cAgent; takenBefore = st.damageTaken
                        break
                    }
                    next
                }
                f
            }
        }
        private val fireStride = if (DecisionLog.out != null || SimDebug.attackLog != null || SimDebug.ship != null) 1 else 2
        private val lofStride = max(1, LOF_STEPS / fireStride)
        private val fighterStride = fireStride
        // the step loop's phases as local functions (perf, 2026-11-19): written inline, run() was 11.3k bytes of
        // bytecode, over HotSpot's 8,000-byte HugeMethodLimit, so the JIT never compiled it and the whole step loop
        // ran in the interpreter (57 % of the planner's CPU was "self time" in run()). Pure code motion: same order.
        /** Mobility ticks, decisions and movement, fighters, and this step's paths. */
        private fun moveStep(i: Int, time: Float) {
            field.drift()
            for (a in agents) { boostTick(a, time); a.mob?.let { tickMobility(a, it) } ?: run { a.lim = a.baseLim } }
            // the deployment travel drive's share of the engines while it runs down (Motion.travelLimits)
            for (a in agents) a.ship.travel?.let { tr -> a.lim = Motion.travelLimits(tr, time, a.lim) }
            for (a in agents) engineDamage(a)
            for (a in agents) a.disp?.let { ds -> displacerTick(a, ds, time) }
            // decisions and movement
            steer.ctlLog?.before(i)
            for (a in agents) {
                if (steer.steers(a)) {
                    steer.move(a, i, time)
                    catTargets[a.index]!![i] = steer.targetId(a)
                } else if (catTl[a.index] != null) {
                    val ctl = catTl[a.index]!!
                    val px = a.body.x; val py = a.body.y
                    a.body.x = ctl.x[i]; a.body.y = ctl.y[i]; a.body.facing = ctl.facing[i]
                    a.body.vx = (a.body.x - px) / DT; a.body.vy = (a.body.y - py) / DT
                } else if (a.aiOn) {
                    if (alive(a)) decide(a, time) else Motion.step(a.body, a.lim, 0f, 0f, true, DT)
                } else {
                    // (no AI: no DECELERATE either, so an AI-less vanilla ship coasts; a ship without info brakes as before)
                    Motion.step(a.body, a.lim, 0f, 0f, a.info == null, DT)
                }
                // the runner's oracle for vanilla ships too: it still decides (targets, vents), but flies its real path
                oraclePath[a.index]?.takeIf { i < SimDebug.oracleSteps }?.let { ctl ->
                    // its velocity from the path alone: differenced against where its own decision moved it, a phased
                    // ship's (moving at its time flow) grew geometrically, x(-mult) a step (2026-11-25: 1e7 su/s on
                    // Harbingers and Shades by 1 s, read by aim and guidance, and a runaway after REPLAY_ORACLE_UNTIL)
                    val px = if (i > 0) ctl.x[i - 1] else a.ship.x; val py = if (i > 0) ctl.y[i - 1] else a.ship.y
                    a.body.x = ctl.x[i]; a.body.y = ctl.y[i]; a.body.facing = ctl.facing[i]
                    a.body.vx = (a.body.x - px) / DT; a.body.vy = (a.body.y - py) / DT
                }
            }
            // the map's push-back at its edges (Motion.mapPush; not on given paths, not leaving on the travel drive)
            for (a in agents) if (catTl[a.index] == null && (oraclePath[a.index] == null || i >= SimDebug.oracleSteps) && !a.travel && alive(a))
                Motion.mapPush(a.body, a.lim, snap.mapHalfW, snap.mapHalfH, DT, (a.stepper?.engineMult ?: 1f) <= 0f)
            steer.ctlLog?.after(i, time, steer)
            if (fighters.isNotEmpty()) {
                if (fighterStride == 1) flyFighters(fighters, time, DT)
                else if ((i and 1) == 0) {
                    val fSpan = min(2, steps - i)
                    if (fSpan == 2) for (f in fighters) { f.prevX = f.body.x; f.prevY = f.body.y; f.prevFacing = f.body.facing }
                    flyFighters(fighters, time, DT * fSpan)
                }
            }
            if (field.fogOn && i % FieldState.FOG_STEPS == 0) updateFog(time)
            for (a in agents) {
                a.targets[i] = if (a.cat) catTargets[a.index]?.get(i) else a.target.takeIf { it >= 0 }?.let { agents[it].id }
                    ?: a.ftgt.takeIf { it >= 0 }?.let { fighterList[it].id }
                a.tl.x[i] = a.body.x; a.tl.y[i] = a.body.y; a.tl.facing[i] = a.body.facing
                if (i == 0 && steps > 1) { a.tl.x[1] = a.body.x + a.body.vx * DT; a.tl.y[1] = a.body.y + a.body.vy * DT }
                for (m in a.modules) {
                    val mt = a.moduleTls[m.id]!!
                    val ang = Math.toRadians((a.body.facing + m.moduleOffsetAngle).toDouble())
                    mt.x[i] = a.body.x + cos(ang).toFloat() * m.moduleOffsetDist
                    mt.y[i] = a.body.y + sin(ang).toFloat() * m.moduleOffsetDist
                    mt.facing[i] = normalizeAngle(a.body.facing + m.moduleFacingOffset)
                }
            }
            val interpFighters = fighterStride == 2 && (i and 1) == 0 && i + 1 < steps
            for (f in fighters) {
                if (interpFighters && !f.dead) {
                    f.tl.x[i] = 0.5f * (f.prevX + f.body.x); f.tl.y[i] = 0.5f * (f.prevY + f.body.y); f.tl.facing[i] = f.body.facing
                    if (i == 0) { f.tl.x[1] = f.body.x; f.tl.y[1] = f.body.y }
                } else {
                    f.tl.x[i] = f.body.x; f.tl.y[i] = f.body.y; f.tl.facing[i] = f.body.facing
                    if (i == 0 && steps > 1) { f.tl.x[1] = f.body.x + f.body.vx * DT; f.tl.y[1] = f.body.y + f.body.vy * DT }
                }
            }
        }
        /** Every gun fires on live flux; damage systems. */
        private fun fireStep(i: Int, time: Float, stepSpan: Int) {
            // fire on live flux; a damage system on the ship's target when it is in its range and arc
            for (sk in sinkList.indices) sinkList[sk].phasedNow = sinkAgent[sk].phased
            fillHulks(hulkSet, sinkList, sinkAgent)
            val fireDt = DT * stepSpan
            val fireTick = i / fireStride
            for (gk in guns.indices) {
                val g = guns[gk]
                val a = gunAgent[gk]
                if (a != null && !alive(a)) continue
                val gf = gunFighter[gk]
                if (gf != null && gf.holdFire) continue
                // the ship's target as an index into the gun's targets (by agent index: no id lookup or boxing per step)
                g.volley.shipTarget = if (a == null) {
                    val t = gf?.target ?: -1
                    if (t >= 0) gunIndex[gk][t] else if (t <= -2) g.index[fighterList[-2 - t].id] ?: -1 else -1
                } else if (a.cat) {
                    if (steer.steers(a)) { val stgt = steer.gunTarget(a, time); if (stgt >= 0) gunIndex[gk][stgt] else -1 }
                    else { val cid = catTargets[a.index]?.get(i); if (cid != null) g.index[cid] ?: -1 else -1 }
                } else {
                    val at = a.target
                    if (at >= 0) gunIndex[gk][at]
                    else { val ft = a.ftgt; if (ft >= 0) g.index[fighterList[ft].id] ?: -1 else -1 }
                }
                // a phase ship's time mult follows its cloak (a temporal shell's, its shell): its guns, flux and
                // defence run at it this step
                if (a != null && (a.info?.phase != null || a.temporal != null)) {
                    val tm = a.tm()
                    g.volley.timeMult = tm; g.ownFlux?.timeMult = tm; a.stepper?.tm = tm
                }
                g.ownFlux?.tick(i, stepSpan)
                if (g.pd.isNotEmpty()) {
                    val me = a?.body ?: gf?.body
                    val own = a?.owner ?: gf?.ship?.owner
                    if (me != null && own != null) {
                        if (own in 0..1 && activeMs.bySideN[own] == 0) {
                            if (g.pdHeldAny) {
                                val hold = g.hold
                                for (k in g.pd) hold[k] = false
                                g.pdHeldAny = false
                                g.volley.missileNear = false
                            }
                        } else {
                            // the nearest live hostile missile: flying at this side's ships (as MissileSim.nearestLive
                            // over each of them: the min squared distance, one sqrt)
                            val xy = liveCache.xy(own, i)
                            val xn = xy.size
                            var best2 = Float.POSITIVE_INFINITY
                            val allIn = g.pdReach
                            if (xn > 0) {
                                val allIn2 = allIn * allIn
                                val mx = me.x; val my = me.y
                                var xk = 0
                                while (xk < xn) {
                                    val dx = xy[xk] - mx; val dy = xy[xk + 1] - my
                                    val d2 = dx * dx + dy * dy
                                    if (d2 < best2) {
                                        best2 = d2
                                        if (best2 <= allIn2 && sqrt(best2) <= allIn) break
                                    }
                                    xk += 2
                                }
                            }
                            val near = if (best2 == Float.POSITIVE_INFINITY) Float.MAX_VALUE else sqrt(best2)
                            val hold = g.hold
                            // a PD gun with a twin in the ship's PD holds off ships while that twin has a missile target
                            // (private.java:235-247: missiles first); others by the nearest missile's distance
                            val tw = g.pdTwin; val pf = g.pdFire
                            var anyHeld = false
                            for (k in g.pd) {
                                val h = if (tw != null && pf != null && tw[k] >= 0) pf.engaged(tw[k], i)
                                    else near <= g.shooter.weapons[k].range + 50f
                                hold[k] = h
                                if (h) anyHeld = true
                            }
                            g.pdHeldAny = anyHeld
                            g.volley.hold = hold
                            g.volley.missileNear = near <= g.pdReach
                        }
                    }
                }
                // the attack module (one plan: a missile volley or switched-off guns), forced on for the plan it
                // chooses; missiles the ship AI fires itself are held off autofire otherwise
                // the missiles the ship AI fires itself: AutofireManagerV2's live group vote (Volley.manualNow)
                if (a != null && a.aiOn) g.volley.manualNow(i)?.let { g.manual = it }
                val msl = a != null && g.manual.isNotEmpty()
                val gunsOn = a != null && a.aiOn
                if (a != null && (msl || gunsOn)) {
                    attackModule(g, a, time, i, msl, gunsOn, fireDt)
                    if (msl) { for (k in g.manual) { g.hold[k] = !g.force[k] }; g.volley.hold = g.hold }
                    g.volley.force = if (g.atk.forceDirty) g.force else null
                }
                if (g.regen.isNotEmpty() && (fireStride > 1 || i == 0 || ((i + gk) and 1) == 0)) regenHolds(g, gf?.body ?: a?.body, i, agentById)
                if (a != null) {
                    // per weapon: allies and hulks in its line of fire hold it (AttackState.lof)
                    if ((fireTick + gk) % lofStride == 0) lineOfFire(g, a, agentById, i)
                    ffHolds(g)
                }
                // vanilla's DO_NOT_USE_FLUX reaches autofire too (vanilla ships; CAT ships fly their own AI)
                if (a != null && !a.cat) g.volley.noFlux = doNotUseFlux(a, time, if (a.target >= 0) agents[a.target] else null)
                a?.stepper?.let { st -> if (st.weaponsHit) weaponDamage(g, st) }
                if (a != null) autofireState(g, a, time)
                if (a != null && a.cat) steer.fireHold(a, g, i, agentById)
                g.volley.step(i, g.gate, stepSpan)
                if (a != null && g.volley.hasBoostSystem) {
                    boostFlags(g, a, time, i)
                    // a weapon-boost system's uses (ammo feeder, high energy focus, lidar) for the replay's system
                    // table: the clock starts them inside the volley and never recorded them (sim uses read 0)
                    val u = g.volley.boostUses
                    if (u > g.boostUsesSeen) { g.boostUsesSeen = u; a.sysStarts += time }
                }
                SimDebug.ship?.let { pre -> if (a != null && a.id.startsWith(pre) && i % 10 == 0) debugGuns(g, a, time) }
                val threat = g.shooter.systemThreat
                if (threat != null && a != null && threat.isDroneStrike()) {
                    // vanilla's drone strike: one drone per use, rebuilt at the bay's rate; its AI picks the target
                    if (g.dsDrones < g.dsMax) g.dsDrones = min(g.dsMax.toFloat(), g.dsDrones + fireDt * a.tm() * threat.replacementRate / max(0.1f, threat.droneRefit))
                    if (!g.gate.silenced() && time + fireDt >= g.sysNext) {
                        val tgt = droneStrikeAI(g, a, time, i, fighters, threat)
                        val ti = if (tgt >= 0) gunIndex[gk][tgt] else -1
                        if (ti >= 0 && g.targets[ti].systemHit(g.shooter, g.tl, i)) {
                            g.dsDrones -= 1f
                            if (threat.fluxPerUse > 0f) a.stepper?.addFlux(threat.fluxPerUse)
                            // the next use after the system's own cycle (in + active + out + cooldown; drone_strike
                            // 0 + 0.05 + 0.2 + 0); older snapshots: drone_strike's 0.25 s
                            g.sysNext = time + fireDt + if (threat.inTime >= 0f) (threat.inTime + threat.activeDur +
                                threat.outTime + max(0f, threat.cooldownDur)) / max(0.01f, a.tm()) else 0.25f
                            a.sysStarts += time
                        }
                    }
                } else if (threat != null && a != null && threat.aiType == "EMP") {
                    // vanilla's EMP AI (L.java) and its arcs (systems.D)
                    empSystem(g, a, gunIndex[gk], i, time, fighters, threat)
                } else if (threat != null && g.sysUses > 0 && time + fireDt >= g.sysNext &&
                    // systems with their own model (the quantum disruptor) don't also fire as a generic damage system
                    threat.aiType != "ACAUSAL_DISRUPTOR" && a?.support?.kind != SupportKind.MINE_STRIKE &&
                    !g.gate.silenced() && g.volley.shipTarget >= 0 &&
                    g.targets[g.volley.shipTarget].systemHit(g.shooter, g.tl, i)) {
                    g.sysUses--
                    g.sysNext = time + fireDt + threat.cycle
                    a?.sysStarts?.add(time)
                }
            }
        }
        private var pdMayHavePending = activeMs.allN > 0 || shotField.pd.flares.n > 0
        /** Shots in flight, each sink's new hits and missiles, fighters' damage. */
        private fun hitStep(i: Int, time: Float, stepEnd: Float) {
            var anyMissile = activeMs.allN > 0
            if (!anyMissile) {
                for (sk in sinkList.indices) if (launchedConsumed[sk] < sinkList[sk].launched.size) { anyMissile = true; break }
            }
            val anyFlare = shotField.pd.flares.n > 0
            if (anyMissile || anyFlare) {
                pdFleetBySide[0]?.prepare(i)
                pdFleetBySide[1]?.prepare(i)
            }
            shotField.compact(time)
            if (anyMissile) fillBlockerGrids(sinkAt, shipBlockerGrid, fighterBlockerGrid)
            // shots in flight: one step along their path, onto the first hostile ship whose hit circle they cross
            var si = 0
            // the ships a shot can hit this step (defences, alive), packed once per step: nothing in the shot loop
            // moves them or changes who is alive (hits only queue), and the per-shot scan over the agents' objects was
            // ~6 % of the planner's CPU (n66); agent order kept, so ties go to the same ship
            var nc = 0
            if (shots.isNotEmpty()) for (a in agents) {
                if (a.def == null || !alive(a)) continue
                shotCand[nc] = a.index; shotOwner[nc] = a.owner
                shotX[nc] = a.body.x; shotY[nc] = a.body.y; shotR[nc] = a.def.hitRadius
                nc++
            }
            while (si < shots.size) {
                val st = shots[si]; val info = shotInfo[si]
                // a delayed shot (a DEM drone's later beam ticks) waits where it is until its delay is up
                if (stepEnd <= info.delay) { si++; continue }
                val x0 = st[0]; val y0 = st[1]
                val x1 = x0 + info.vx * DT; val y1 = y0 + info.vy * DT
                var hitBy: Agent? = null; var best = Float.MAX_VALUE
                val dx = x1 - x0; val dy = y1 - y0
                val len2 = dx * dx + dy * dy
                val owner = info.owner
                for (c in 0 until nc) {
                    if (shotOwner[c] == owner) continue
                    val r = shotR[c]
                    val ax = shotX[c]; val ay = shotY[c]
                    val t = if (len2 <= 1e-6f) 0f else (((ax - x0) * dx + (ay - y0) * dy) / len2).coerceIn(0f, 1f)
                    val qx = x0 + dx * t - ax; val qy = y0 + dy * t - ay
                    if (qx * qx + qy * qy <= r * r && t < best) {
                        // the hull, not its shield circle, unless the shield is up and covers that side (effRadius
                        // less its +10 aim margin): the weapons lane's hit shape for shots already in flight
                        val sk = sinkAt[shotCand[c]]
                        if (sk != null) { val er = sk.effRadius(ax + qx, ay + qy, i, true) - 10f; if (qx * qx + qy * qy > er * er) continue }
                        best = t; hitBy = agents[shotCand[c]]
                    }
                }
                st[2] -= DT
                if (hitBy != null) {
                    queueOf[hitBy.index]?.add(Hit(max(time, info.delay) + best * DT, info.damage, info.hitStrength, info.emp, info.kind,
                        info.delivery, info.softFlux, false, x0, y0, info.sourceId))
                }
                if (hitBy != null || st[2] <= 0f) {
                    shots[si] = shots[shots.size - 1]; shots.removeAt(shots.size - 1)
                    shotInfo[si] = shotInfo[shotInfo.size - 1]; shotInfo.removeAt(shotInfo.size - 1)
                } else { st[0] = x1; st[1] = y1; si++ }
            }
            for (sk in sinkList.indices) {
                val sink = sinkList[sk]
                val q = sinkQueue[sk]
                val from = consumed[sk]
                val tgt = sinkAgent[sk]
                for (k in from until sink.hits.size) {
                    val h = sink.hits[k]
                    val travel = h.time - stepEnd
                    if (h.delivery == Delivery.PROJECTILE && travel > 0f) {
                        aim[h] = floatArrayOf(tgt.body.x + tgt.body.vx * travel, tgt.body.y + tgt.body.vy * travel)
                    }
                    q += h
                }
                consumed[sk] = sink.hits.size
                val ms = sinkMissiles[sk]
                val lf = launchedConsumed[sk]
                val hasNew = lf < sink.launched.size
                if (ms.hasLive || hasNew) {
                    if (hasNew) {
                        for (k in lf until sink.launched.size) ms.launch(sink.launched[k])
                        launchedConsumed[sk] = sink.launched.size
                    }
                    ms.targetPhased = tgt.phased
                    if (!alive(tgt)) ms.retargetLive(missileRepick)
                    ms.advanceTo(i)
                    val mf = missileConsumed[sk]
                    for (k in mf until ms.hits.size) q += ms.hits[k]
                    missileConsumed[sk] = ms.hits.size
                }
            }
            // flares fly and offer themselves to the hostile PD ([stepFlares])
            if (anyFlare) stepFlares(i, pdFleetBySide)
            // point defense's shots and beam ticks meet the missiles (lost from their next step)
            if (pdSweep != null && (anyMissile || anyFlare || pdMayHavePending || shotField.pd.n > 0 || shotField.pd.nb > 0)) {
                pdSweep!!.step(i)
            }
            pdMayHavePending = anyMissile || anyFlare
            activeMs.refresh()
            // hostile missiles that meet destroy each other (lost from their next step)
            if (activeMs.bySideN[0] > 0 && activeMs.bySideN[1] > 0) {
                missileClash(missileSims)
                activeMs.refresh()
            }
            if (fighters.isNotEmpty()) fighterDamage(fighters, time, stepEnd)
        }
        private val shieldStride = if (DecisionLog.out != null || SimDebug.downRaw != null || SimDebug.realShieldVanilla != null) 1 else 2
        private val active = ActiveAgents(agents, steer)
        /** Shield aims, the phase, shield, disruptor and damper AIs, burn-drive shields, CAT's shield rule. */
        private fun defenceStep(i: Int, time: Float) {
            // omni shields: vanilla's aim (both sides: CAT ships keep vanilla's shield facing)
            for (a in active.omni) if (alive(a)) a.omni[i] = omniAim(a, time, i)
            // phase cloaks (both sides: vanilla's phase AI runs CAT's too)
            for (a in active.phase) if (alive(a)) phaseAi(a, time, queueOf[a.index])
            SimDebug.phaseLog?.let { log -> for (a in active.phaseAll) log.getOrPut(a.id) { BooleanArray(steps) }.let { if (i < it.size) it[i] = a.phased } }
            // vanilla ships' shield AI (shields.md), on this step's threats (10 Hz cadence; CAT ships remain 20 Hz)
            if (shieldStride == 1 || (i and 1) == 0) {
                val shSpan = if (shieldStride == 1) 1 else min(2, steps - i)
                for (a in active.vanillaAi) if (alive(a)) shieldAi(a, time, queueOf[a.index], shSpan)
            }
            steer.mimicShields(time)
            // the quantum disruptor's AI and hit (CAT ships' too)
            for (a in active.disruptor) if (alive(a)) disruptorAI(a, a.disruptor!!, time)
            // the entropy amplifier's AI and its effect on its target (CAT ships' too)
            for (a in active.entropy) if (alive(a)) entropyAI(a, a.entropy!!, time)
            // the temporal shell's AI and its time mult (CAT ships' too)
            for (a in active.temporal) if (alive(a)) temporalShellAI(a, a.temporal!!, time, queueOf[a.index])
            // support systems (flares, flak, reloads, mine strike, interdictor, carrier systems) and fighters' flares
            for (a in active.support) if (alive(a)) supportAI(a, a.support!!, time, queueOf[a.index])
            for (k in fighterSupport.indices) fighterSupport[k]?.let { s -> fighterFlares(fighters[k], s, time) }
            // the damper field's AI (CAT ships' too: vanilla's system AI runs under V3ShipAI)
            for (a in active.damper) if (alive(a)) damperAI(a, a.damper!!, time, queueOf[a.index])
            // the fortress shield's AI and stages (CAT ships' too)
            for (a in active.fortress) if (alive(a)) fortressAI(a, a.fortress!!, time, queueOf[a.index])
            // a burning burn drive has no shield (its spec's noShield); a CAT ship's comes back by its shield rule after
            for (a in active.dispMob) {
                val st = a.stepper!!
                val ds = a.disp
                if (ds != null) {
                    if (time < ds.shieldOffUntil) { st.shieldDown = true; a.mobShieldHeld = true }
                    else if (a.mobShieldHeld) a.mobShieldHeld = false
                    continue
                }
                val run = a.mob!!
                if (run.noShield) { st.shieldDown = true; a.mobShieldHeld = true }
                else if (a.mobShieldHeld) a.mobShieldHeld = false
            }
            // CAT ships: a later plan's vent or renewed bleed at a re-plan point (ReplanDrops), a safe further vent
            // when a ship already vented or is retreating out of reach, then the frame AI's shield rule and bleed
            if (checkEvery > 0 && ReplanDrops.isReplan(i, checkEvery)) {
                if (catPolicy.replan) for (a in active.cat) if (alive(a)) catReplan(a, time, catBleed, queueOf[a.index], shots, shotInfo)
                for (a in active.steered) if (alive(a)) catFurtherVent(a, time, steer.mode(a, time) == SteerMode.RETREAT,
                    queueOf[a.index], shots, shotInfo)
            }
            for (a in active.cat) if (alive(a)) catShield(a, time, queueOf[a.index], max(catBleed[a.index], steer.rolloutBleed[a.index]), shots, shotInfo)
        }
        /** Hits land, defences advance. */
        private fun landHits(i: Int, time: Float, stepEnd: Float) {
            for (a in agents) {
                val st = a.stepper ?: continue
                st.step(i, landing[a.index]!!)
                // vanilla's sinceLastDamageTaken resets on any damage, shield hits included (Ship.java:4525, RC7)
                if (st.hull < a.lastHull || a.rawAllSum > a.lastRawAll) { a.lastDamage = stepEnd; a.lastHull = st.hull; a.lastRawAll = a.rawAllSum }
                a.shieldIn[i % SHIELD_RATE_STEPS] = a.shieldInNow; a.shieldInNow = 0f
                if (audit != null) {
                    audit.flux.getOrPut(a.id) { FloatArray(steps) }[i] = a.flux()
                    audit.down.getOrPut(a.id) { BooleanArray(steps) }[i] = a.down()
                }
                a.raw?.set(i, a.rawSum)
                a.rawAll[i] = a.rawAllSum
                // the debug ship's state each second
                SimDebug.ship?.let { pre -> if (a.id.startsWith(pre) && i % 60 == 59) SimDebug.out(
                    "  state t+%.0f %s flux %.2f hard %.2f shield %s down %s hull %.0f raw so far %.0f by %s".format(time + DT, a.id.take(8),
                        a.flux(), a.hard(), st.shieldUp, a.down(), st.hull, a.rawAllSum,
                        a.rawByAcc.entries.sortedByDescending { it.value[0] }.take(5).joinToString(" ") { "${it.key.take(8)}=%.0f".format(it.value[0]) })) }
                if (st.venting && !a.wasVenting) a.vents += time
                a.wasVenting = st.venting
            }
        }
        /**
         * The offline battle loop's decision (tools/oracle): [p] (times in sim time, [CatPolicy.shifted]) is the CAT
         * ships' policy from the next step on, flown by the same steering (its state carries on).
         */
        internal fun repolicy(p: CatPolicy) { catPolicy = p; steer.repolicy(p, next) }

        /**
         * A planning fork's policy (tools/oracle): [p] (times in sim time) flown from the next step on by a new steering,
         * as a sim from a snapshot taken now starts one; its bleeds as the run's start reads them.
         */
        internal fun newSteering(p: CatPolicy) {
            catPolicy = p
            steer = CatSteering(p, catPaths, next)
            steering = steer
            for (k in agents.indices) catBleed[k] = if (agents[k].cat) p.bleed(agents[k].id) else 0f
        }
        /** The next step [stepTo] runs. */
        internal var next = 0
        /** Runs the steps up to (not including) [n]. */
        internal fun stepTo(n: Int) { while (next < n) { step(next); next++ } }
        private fun step(i: Int) {
            val time = i * DT
            stepNow = i
            now = time
            steer?.beginStep(i, time)
            objectivesStep(time)
            moveStep(i, time)
            if (fireStride == 1 || (i and 1) == 0) fireStep(i, time, if (fireStride == 1) 1 else min(2, steps - i))
            val stepEnd = (i + 1) * DT
            hitStep(i, time, stepEnd)
            defenceStep(i, time)
            DecisionLog.out?.let { decisionSample(i, time, guns) }
            landEnd = stepEnd; landStep = i
            landHits(i, time, stepEnd)
        }
        /** The results of the steps run so far (every step of the horizon: [run]). */
        internal fun results(): Map<String, Result> {
            if (SimDebug.ship != null && SimDebug.firedByWeapon.isNotEmpty()) SimDebug.out("  fired by weapon (10 s): " +
                SimDebug.firedByWeapon.entries.sortedByDescending { it.value[1] }.joinToString("; ") { (w, v) ->
                    "${w.mode.name.take(6)} ${w.kind.name.take(4)} r%.0f d%.0f: %.0f shots %.0f dmg".format(w.range, w.damage, v[0], v[1]) })
            val out = HashMap<String, Result>()
            for (a in agents) for ((src, acc) in a.rawByAcc) a.rawBy[src] = acc[0]
            val shieldFluxBy = shieldFluxBy(agentById)
            for (a in agents) out[a.id] = Result(a.owner, a.tl, a.stepper?.finish(), a.def?.maxFlux ?: 1f, a.vents, a.raw,
                firedBy?.get(a.id), landedBy?.get(a.id), a.rawBy, a.targets, a.def, a.rawAll, dealtAllBy[a.id], a.sysStarts, a.rawByDel ?: emptyMap(),
                shieldFluxBy[a.id] ?: 0f)
            for (f in fighters) if (!f.phantom) out[f.id] = Result(f.ship.owner, f.tl, null, 1f, emptyList())
            return out
        }
    }

    /**
     * The live ships of each side (0, 1) in agent order, filled before the fighters fly each step: what the fighter
     * and carrier scans walk ([flyFighters]). Nothing changes hull while the fighters fly.
     */
    internal val fighterFoes = Array(2) { IntArray(agents.size) }
    internal val fighterFoeN = IntArray(2)
    /** Each carrier's fighter module by agent index (null: no wings), and every wing; set by [buildFighters]. */
    internal var carriers: Array<CarrierFighters?> = emptyArray()
    internal var wingList: Array<Wing> = emptyArray()
    /** The live fighters of each side (indices into [fighterList]), filled with [fighterFoes] each step. */
    internal var fighterLive: Array<IntArray> = Array(2) { IntArray(0) }
    internal val fighterLiveN = IntArray(2)

    internal companion object {
        /** The zero-flux boost's turn rate (deg/s) and the time at zero flux before it comes on. */
        const val BOOST_TURN = 10f
        const val BOOST_DELAY = 1f
        const val CORNER_STANDOFF = 3700f
        /** A fighter's hull when the snapshot doesn't have it (talon 200, gladius 500, broadsword 750). */
        const val FIGHTER_HP = 400f
        /**
         * Hull a fighter loses per raw point of a projectile or beam, by [DamageKind] (its armor and the kind's armor
         * mult, fitted on n57's hits: kinetic 0.41, HE 0.70, fragmentation 0.27, energy 0.65), and of a missile.
         */
        val FIGHTER_TAKEN = floatArrayOf(0.41f, 0.70f, 0.27f, 0.65f, 0.5f)
        const val FIGHTER_MISSILE_TAKEN = 0.85f
        /** The share of missiles aimed at a fighter that hit it, by launcher (capture9 mends, all seeds: Swarmers). */
        const val FIGHTER_MISSILE_HIT_FROM_FIGHTER = 0.36f
        const val FIGHTER_MISSILE_HIT_FROM_SHIP = 0.29f
        /** Seconds from a death to the carrier's first refill, and between refills. */
        const val FIGHTER_REFILL_FIRST = 3f
        const val FIGHTER_REFILL = 6.5f
    }

    // --------------------------------------------------------------------------------------- movement helpers

    internal class Cmd {
        var fwd = false; var back = false; var left = false; var right = false; var decel = false
        /** The heading the maneuver reports to the ship system AI (the strafe's, Maneuvers.strafeJetHeading); NaN: its thrust. */
        var jetHeading = Float.NaN
    }
    internal val strafeCmd = Cmd()

    internal val mobView = MobilityView()

    internal val shadowOut = FloatArray(3)

    /** Vanilla's missile-threat count for a ship within a time ([MissileSim.threatCount]); set by [run]. */
    internal var missileThreats: (Agent, Float) -> Int = { _, _ -> 0 }
    /** The soonest ETA of a live missile flying at a ship; set by [run]. */
    internal var missileEtaAt: (Agent) -> Float = { Float.MAX_VALUE }
    /** Vanilla's heavy-missile count for a ship within a range ([MissileSim.heavyCount] over its side's missiles). */
    internal var missileHeavy: (Agent, Float) -> Int = { _, _ -> 0 }
    /** Vanilla's heavy-missile count for a ship as a kill volley's target ([MissileSim.heavyCountFor] over every sim). */
    internal var missileHeavyAt: (Agent, Float) -> Int = { _, _ -> 0 }

    /**
     * Guided missiles in flight toward a ship due within the time ([MissileSim.inbound]): (damage, DamageKind ordinal,
     * eta, from x, from y) per missile into the buffer, returns the count; set by [run].
     */
    internal var missilesInbound: (Agent, Float, FloatArray) -> Int = { _, _, _ -> 0 }

    /** Vanilla's armor evaluator's sectors per armor grid and its scratch ([armorArc]; one sim runs on one thread). */
    internal val armorSectors = java.util.IdentityHashMap<ArmorInfo, IntArray>()
    internal val armorSectorSum = FloatArray(18)
    internal val armorSectorN = IntArray(18)

    /** Each shooter's gun (its weapons and their live state), by ship id; set by [run]. */
    internal var gunOf: Map<String, Gun> = emptyMap()
    /** [gunOf] by agent index and, for [fighterList]'s fighters, by their ship's id (perf: no string lookups per step). */
    internal var gunByAgent: Array<Gun?> = emptyArray()
    internal var gunByFighterShip: Array<Gun?> = emptyArray()
    /** [gunOf]`[a.id]` (null before [run] sets the guns). */
    internal fun gunFor(a: Agent): Gun? = if (gunByAgent.isEmpty()) null else gunByAgent[a.index]
    /** The run's fighters; set by [run]. */
    internal var fighterList: Array<Fighter> = emptyArray()
    /** Each fighter's support system (flares), by its index in [fighterList] (null: none); set by [run]. */
    internal var fighterSupport: Array<SupportSystem?> = emptyArray()
    /** Scratch for the system AIs (missileDir and its score; one sim runs on one thread). */
    internal val sysScratch = FloatArray(2)

    /** Hostile live missiles' positions (x, y pairs) flying at side [own]'s ships this step; set by [run]. */
    internal var missileXY: (Int) -> FloatList = { FloatList() }
    /** For each of [missileXY]'s missiles, in its order: 1 when vanilla counts it guided ([isGuidedMissile]), else 0; set by [run]. */
    internal var missileGuided: (Int) -> FloatList = { FloatList() }
    /** An EMP arc on the nearest hostile live missile (flying at side own's ships) within reach of (x, y); set by [run]. */
    internal var missileZap: (own: Int, x: Float, y: Float, reach: Float) -> Boolean = { _, _, _, _ -> false }
    /** Hostile live missiles: missileDir's candidate for a ship ([MissileSim.imminent]: out[0] bearing, out[1] score); set by [run]. */
    internal var missileImminent: (Agent, Float, FloatArray) -> Unit = { _, _, _ -> }
    /** Every live hostile missile flying at the agent's side ([MissileSim.forEachLive]); set by [run]. */
    internal var forEachHostileMissile: (Agent, LiveMissileVisitor) -> Unit = { _, _ -> }
    /** Every live hostile DEM past its wait flying at the agent's side ([MissileSim.demFlights]); set by [run]. */
    internal var forEachHostileDem: (Agent, (org.starficz.combataitweaks.sim.weapons.MissileSim.DemView) -> Unit) -> Unit = { _, _ -> }
    /** Hostile live missiles' damage within a range of a ship; set by [run]. */
    internal var missileDamageNear: (Agent, Float) -> Float = { _, _ -> 0f }
    /** A flare cloud at (x, y) for side own ([MissileSim.decoy]); set by [run]. */
    internal var missileDecoy: (own: Int, x: Float, y: Float, reach: Float, p: Float, cloud: Int) -> Int = { _, _, _, _, _, _ -> 0 }
    /** A flare's lure scan ([stepFlares]): owner, position, range, chance, flare id, step. */
    internal var missileLure: (own: Int, x: Float, y: Float, range: Float, chance: Float, fid: Int, i: Int) -> Unit = { _, _, _, _, _, _, _ -> }
    /** The run's missile sims and the side each one's missiles fly at (CAT's shield rule, [catShield]); set by [run]. */
    internal var catMissileSims: Array<MissileSim> = emptyArray()
    /** The field's projectiles in flight ([ShotField], wired by [startShots]) and the incoming-damage scan's state. */
    internal val shotField = ShotField()
    /** Per-shot point defense's sweep ([PdSweep], made by [startShots]) and its spread rolls' salt. */
    internal var pdSweep: org.starficz.combataitweaks.sim.weapons.PdSweep? = null
    internal val pdShotSalt: Int get() = p.rollSalt
    internal var incomingScanner: org.starficz.combataitweaks.sim.vanilla.IncomingScanner? = null
    internal var missileAvoidScanner: org.starficz.combataitweaks.sim.vanilla.MissileAvoidScanner? = null
    internal var catMissileOwner: IntArray = IntArray(0)
    internal var activeMissiles: ActiveMissileSims? = null

    /** The hits queued for a ship (its landing queue); set by [run]. */
    internal var incomingOf: (Agent) -> PriorityQueue<Hit>? = { null }
    /** A mine laid by a ship's system ([MissileSim.launch] into its target's missiles); set by [run]. */
    internal var launchMine: (target: Agent, mine: InFlightMissile) -> Unit = { _, _ -> }

    // ------------------------------------------------------------------------------------------------ geometry

    /**
     * v3's CAT ships in the loop (docs/v3-design.md §5-6): each re-picks its target by its rule ([CatPolicy.rule]:
     * closest live enemy by default, §14 "Net value and target rules") every [RETARGET_STEPS] steps and re-steers
     * every [STEER_STEPS] steps with [Steer] on everyone's positions at the start of that step; in between it keeps
     * thrusting toward the last desired velocity.
     */
    /** Per shooter, the flux its hits put on enemy shields over the run ([DefenseOutcome.shieldBy], hostile targets only). */
    private fun shieldFluxBy(agentById: Map<String, Agent>): Map<String, Float> {
        val out = HashMap<String, Float>()
        for (a in agents) {
            val o = a.stepper?.out ?: continue
            for ((src, acc) in o.shieldBy) {
                if (agentById[src]?.owner == a.owner) continue
                out[src] = (out[src] ?: 0f) + acc[0]
            }
        }
        return out
    }

    internal inner class CatSteering(policy0: CatPolicy, val catPaths: Map<String, Timeline>?,
                                     /**
                                      * The step its policy starts at (0: the snapshot; tools/oracle's planning fork: the
                                      * fork's step, its policy's times shifted to sim time, [CatPolicy.shifted]).
                                      */
                                     private val i0: Int = 0) {
        /** The policy it flies ([repolicy] replaces it: the offline battle loop's decisions). */
        var policy: CatPolicy = policy0
            private set
        /** [i0] in sim time: the policy's own t = 0. */
        private var t0 = i0 * DT
        /** When its post-retreat vent ended (-1: not yet); it advances again once its shield is back up. */
        val ventOver = FloatArray(agents.size) { -1f }
        val wasVenting = BooleanArray(agents.size)
        val vented = BooleanArray(agents.size)
        val view = SteerView(agents.size)
        val viewIdx = IntArray(agents.size) { -1 }
        val target = IntArray(agents.size) { -1 }
        val desired = Array(agents.size) { FloatArray(3) }
        val has = BooleanArray(agents.size)
        val out = FloatArray(3)
        private val lastRange = FloatArray(agents.size)
        private val mobIn = CatMobilityInput()
        private val sysOrderFired = BooleanArray(agents.size)
        var steerNow = false

        fun steers(a: Agent) = a.cat && catPaths?.get(a.id) == null

        /** Its flux level when its retreat began (-1: not retreating yet), for the empty-vent rule. */
        val retreatFlux = FloatArray(agents.size) { -1f }

        // how far each ship can close within the retreat buffer (its captured top speed and mobility system)
        private val closing = FloatArray(agents.size) { -1f }
        fun closingOf(a: Agent): Float {
            if (closing[a.index] < 0f) closing[a.index] = RetreatField.closing(a.lim.maxSpeed, a.ship.system, Tuning.retreatBufferSeconds)
            return closing[a.index]
        }

        /** Vanilla's own target per CAT ship ([ShadowTarget]): what its body faces and its guns prefer while vanilla faces it. */
        val shadow = ShadowTarget(this@VanillaSim)
        /** CAT's own facing ([Tuning.catFacing], [CatFacingSim]); null: vanilla faces. */
        val facing = if (Tuning.catFacing != 0f) CatFacingSim(this@VanillaSim) else null
        /**
         * The goal controller's goal per agent ([CatPolicy.goal]; null: none, or a controller that flies no goals,
         * [org.starficz.combataitweaks.plan.ShipController.flyGoals]), its last chosen facing (NaN: the host's) and the
         * facing inputs of the goal's facing modes (made on first use).
         */
        private val goalOf = arrayOfNulls<org.starficz.combataitweaks.plan.TacticalGoal>(agents.size)
        /** Each goal's flank ally as an agent index (-1: none named). */
        private val goalAlly = IntArray(agents.size) { -1 }
        private val goalFace = FloatArray(agents.size) { Float.NaN }
        private var goalFacing: CatFacingSim? = null
        init { fillGoals(policy0) }
        private fun fillGoals(p: CatPolicy) {
            for (a in agents) {
                val g = if (a.cat && p.controller.flyGoals) p.goal(a.id) else null
                goalOf[a.index] = g
                goalAlly[a.index] = g?.ally?.let { id -> agents.indexOfFirst { it.id == id } } ?: -1
            }
        }
        /**
         * [a]'s goal from the next step on (the offline oracle's in-tree decisions; null: none, it flies its stance),
         * as a policy with that goal would set it; its fire discipline is judged again at its next step.
         */
        fun setGoal(a: Agent, g: org.starficz.combataitweaks.plan.TacticalGoal?) {
            goalOf[a.index] = if (a.cat && policy.controller.flyGoals) g else null
            goalAlly[a.index] = goalOf[a.index]?.ally?.let { id -> agents.indexOfFirst { it.id == id } } ?: -1
            fireDirty[a.index] = true
        }
        /**
         * [a]'s target held from its next re-pick on ([t]: an agent index; -1: its rule's pick again), as v4's pinned
         * target (the offline oracle's target channel for goal-flown ships).
         */
        fun pinTarget(a: Agent, t: Int) { pinIdx[a.index] = t }
        /** Its fire discipline is to be judged at its next step (a new goal), not only at the next steering step. */
        private val fireDirty = BooleanArray(agents.size)
        /** [a]'s goal (null: none). */
        fun goal(a: Agent): org.starficz.combataitweaks.plan.TacticalGoal? = goalOf[a.index]
        /** CAT has [a]'s facing: [facing] on, advancing on a target (retreats keep vanilla's). */
        fun catFaces(a: Agent, time: Float) = facing != null && target[a.index] >= 0 && mode(a, time) == SteerMode.ADVANCE
        /**
         * The target [a]'s guns prefer at [time]: CAT's when CAT faces it, else vanilla's own ([ShadowTarget]: vanilla
         * faces that one, and the guns follow the facing).
         */
        fun gunTarget(a: Agent, time: Float): Int = if (catFaces(a, time)) target[a.index] else shadow.of(a, time, target[a.index])

        fun targetId(a: Agent): String? = target[a.index].takeIf { it >= 0 }?.let { agents[it].id }
        /** [targetId] as an agent index (-1: none). */
        fun targetIndex(a: Agent): Int = target[a.index]

        /**
         * The policy's retreat and vent times and drop flags per agent index, read once: the policy's id-keyed maps were
         * looked up per steered ship per step (mode() alone several times), String hashing in the hot loop.
         */
        val retreatAtOf = FloatArray(agents.size) { policy.retreatAt(agents[it].id) }
        val ventAtOf = FloatArray(agents.size) { policy.ventAt(agents[it].id) }

        /**
         * The offline battle loop's decision at step [i] (tools/oracle): [p] (times in sim time) replaces the policy
         * from now on: retreat and vent times, avoids, rules, pins, stand-offs, hull floors and system orders (a changed
         * one fires once more); the steering's own state (vents, retreats, targets, desired velocities) carries on.
         */
        fun repolicy(p: CatPolicy, i: Int) {
            val old = policy
            policy = p
            t0 = i * DT
            fillGoals(p)
            for (k in agents.indices) fireDirty[k] = true
            for (k in agents.indices) {
                val a = agents[k]
                retreatAtOf[k] = p.retreatAt(a.id); ventAtOf[k] = p.ventAt(a.id)
                avoidIdx[k] = if (!a.cat) -1 else p.avoid(a.id)?.let { e -> agents.indexOfFirst { it.id == e } } ?: -1
                rules[k] = if (a.cat) p.rule(a.id) else TargetRule.CLOSEST
                pinIdx[k] = p.intents?.takeIf { a.cat }?.pinned(a.id)?.let { e -> agents.indexOfFirst { it.id == e } } ?: -1
                standoffOf[k] = if (a.cat) p.intents?.standoff(a.id) ?: 0f else 0f
                floorOf[k] = if (a.cat) p.intents?.hullFloor(a.id) ?: Float.NaN else Float.NaN
                if (p.sysOrder(a.id) != old.sysOrder(a.id)) sysOrderFired[k] = false
            }
        }

        /**
         * Holds [a]'s stance as given (0 press, 1 hold, 2 back off; -1: the policy's retreat time again), as v4's held
         * intents fly in the game (the frame AI retreats exactly while the intent backs off; the offline battle loop).
         */
        fun holdStance(a: Agent, stance: Int) { rStance[a.index] = stance }

        /** [a]'s bleed held until [until] (sim time; the offline battle loop's bleed intent). */
        fun bleedUntil(a: Agent, until: Float) { rolloutBleed[a.index] = until }

        /** [a]'s stance as flown now (0 press, 1 hold, 2 back off: the contingency and the stand-in included; the offline plan record). */
        fun flownStance(a: Agent, time: Float): Int = when { mode(a, time) == SteerMode.RETREAT -> 2; standoffOf[a.index] > 0f -> 1; else -> 0 }
        /** [a]'s stand-off now (su beyond its approach range). */
        fun standoffNow(a: Agent): Float = standoffOf[a.index]
        /** Until when [a]'s bleed holds its shield down (sim time; the run's bleed or the stand-in's). */
        fun bleedUntilNow(a: Agent, runBleed: Float): Float = max(runBleed, rolloutBleed[a.index])

        /** Each CAT agent's diverted-off enemy ([CatPolicy.avoid]) as an agent index (-1: none). */
        private val avoidIdx = IntArray(agents.size) { k ->
            if (!agents[k].cat) -1 else policy.avoid(agents[k].id)?.let { e -> agents.indexOfFirst { it.id == e } } ?: -1
        }
        /** Each agent's target rule (non-CAT ships: closest, unused). */
        private val rules = Array(agents.size) { k -> if (agents[k].cat) policy.rule(agents[k].id) else TargetRule.CLOSEST }
        /**
         * v4's intents ([CatPolicy.intents], plan2): the pinned target (agent index, -1 none), the stand-off (su) and
         * the contingency's hull floor (NaN: none); [backedOff]: the contingency fired, it retreats for the rest of the run.
         */
        private val pinIdx = IntArray(agents.size) { k -> policy.intents?.takeIf { agents[k].cat }?.pinned(agents[k].id)
            ?.let { e -> agents.indexOfFirst { it.id == e } } ?: -1 }
        private val standoffOf = FloatArray(agents.size) { k -> if (agents[k].cat) policy.intents?.standoff(agents[k].id) ?: 0f else 0f }
        private val floorOf = FloatArray(agents.size) { k -> if (agents[k].cat) policy.intents?.hullFloor(agents[k].id) ?: Float.NaN else Float.NaN }
        val backedOff = BooleanArray(agents.size)
        private val wasOvl = BooleanArray(agents.size)
        /** The contingency rule: an overload begun in the run, or hull under the floor, latches [backedOff]. */
        private fun contingency(a: Agent, i: Int) {
            val k = a.index
            if (floorOf[k].isNaN()) return
            val ovl = a.overloadLeft() > 0f
            val hull = (a.stepper?.hull ?: a.def?.hull ?: 1f) / max(1f, a.def?.maxHull ?: 1f)
            if ((ovl && !wasOvl[k] && i > i0) || hull < floorOf[k]) backedOff[k] = true
            wasOvl[k] = ovl
        }
        // v4's rollout continuation ([CatIntents.rollout], sim/CatRollout.kt): each CAT ship's stance as the rollout set it
        // (-1: the policy's own; 0 press, 1 hold, 2 back), since when (sim time), its rollout bleed (until), its raw at the
        // decision points ([ROLL_HIST] kept, a ring) and the run's dps per agent
        private val roll = policy.intents
        private val rState = org.starficz.combataitweaks.plan.RolloutState()
        private val rChoice = org.starficz.combataitweaks.plan.RolloutChoice()
        private val rStance = IntArray(agents.size) { -1 }
        private val rSince = FloatArray(agents.size) { k -> if (agents[k].cat) -(roll?.since(agents[k].id) ?: 0f) else 0f }
        val rolloutBleed = FloatArray(agents.size)
        private val rRaw = Array(agents.size) { FloatArray(ROLL_HIST) }
        // a planning fork's steering (i0 > 0): the ring as if it had run all along (each earlier decision point's
        // cumulative raw, from the run's own record)
        init {
            if (i0 > 0) for (a in agents) {
                val d0 = i0 / RETARGET_STEPS
                for (d in max(0, d0 - ROLL_HIST + 1) until d0) {
                    val at = d * RETARGET_STEPS - 1
                    rRaw[a.index][d % ROLL_HIST] = if (at >= 0) a.rawAll[at] else 0f
                }
            }
        }
        private var rDps: FloatArray? = null
        /** The rollout's decision point at step [i] (every [RETARGET_STEPS] steps). */
        private fun rollout(i: Int, time: Float) {
            val p = roll ?: return
            val dps = rDps ?: agentDps().also { rDps = it }
            val slot = (i / RETARGET_STEPS) % ROLL_HIST
            val back = (i / RETARGET_STEPS) - ROLL_HIST + 1
            for (a in agents) {
                if (!steers(a) || !alive(a)) continue
                val k = a.index
                val now = when { mode(a, time) == SteerMode.RETREAT -> 2; standoffOf[k] > 0f -> 1; else -> 0 }
                val from = max(0f, back * RETARGET_STEPS * DT)
                fillRollout(a, time, target[k], now, time - rSince[k], if (back > 0) rRaw[k][(slot + 1) % ROLL_HIST] else 0f,
                    from, dps, rState)
                rRaw[k][slot] = a.rawAllSum
                if (!p.rollout(a.id, rState, rChoice)) continue
                applyRollout(a, time, now, rChoice)
            }
        }
        /** Applies a rollout decision to [a] ([now]: its stance as flown before it). */
        private fun applyRollout(a: Agent, time: Float, now: Int, c: org.starficz.combataitweaks.plan.RolloutChoice) {
            val k = a.index
            if (c.stance != now) { rSince[k] = time; rStance[k] = c.stance }
            else if (rStance[k] < 0) rStance[k] = c.stance
            if (c.target >= 0 && c.target < rState.nCands) { pinIdx[k] = rState.cIdx[c.target]; target[k] = pinIdx[k] }
            val t = target[k]
            standoffOf[k] = if (c.stance == 1 && t >= 0) {
                val approach = Pursuit.approachDistance(a.ship, agents[t].ship.collisionRadius)
                val maxGun = a.ship.gunReach + a.ship.collisionRadius + agents[t].ship.collisionRadius
                max(0f, min(dist(a, agents[t]), maxGun) - approach)
            } else 0f
            val st = a.stepper
            if (c.flux == 2 && st != null && a.def?.canVent == true && !a.down()) st.vent()
            if (c.flux == 1) rolloutBleed[k] = time + V4Tuning.v4Bleed
            if (c.sys) useSystem(a, time)
        }
        /** [a]'s mobility system on now when ready, up, not down and its flux allows (the rollout's and the mimic's use). */
        private fun useSystem(a: Agent, time: Float) {
            val st = a.stepper
            val run = a.mob
            if (run != null && run.ready() && !run.on && !a.down() &&
                (run.info.fluxPerUse <= 0f || st == null || st.flux + run.info.fluxPerUse <= st.maxFlux)) {
                if (run.info.fluxPerUse > 0f) st?.addFlux(run.info.fluxPerUse)
                run.use(); a.sysStarts += time
            }
        }

        // the controller seam ([ShipController], docs/v4-design.md §8.1): its input and output (one sim, one thread)
        private val ctlIn = org.starficz.combataitweaks.plan.ControlInput()
        private val ctlOut = org.starficz.combataitweaks.plan.ControlCommands()
        /** [a]'s desired velocity and facing into [out] by the policy's controller (#1: CAT's [Steer] on [view]). */
        private fun control(a: Agent, self: Int, mode: SteerMode, t: Int, range: Float, time: Float) {
            val ci = ctlIn
            ci.view = view; ci.self = self; ci.range = range; ci.maxSpeed = a.lim.maxSpeed; ci.time = time
            ci.intent.target = t
            ci.intent.stance = when {
                mode == SteerMode.RETREAT -> org.starficz.combataitweaks.plan.ControlIntent.BACK
                standoffOf[a.index] > 0f -> org.starficz.combataitweaks.plan.ControlIntent.HOLD
                else -> org.starficz.combataitweaks.plan.ControlIntent.PRESS
            }
            if (policy.controller.flyGoals) goalInputs(a, ci)
            policy.controller.control(ci, ctlOut)
            out[0] = ctlOut.vx; out[1] = ctlOut.vy; out[2] = ctlOut.heading
            if (policy.controller.flyGoals) goalFace[a.index] = ctlOut.facing
        }

        /** The goal controller's inputs for [a]: its goal, approach range on its target, facing inputs (#3). */
        private fun goalInputs(a: Agent, ci: org.starficz.combataitweaks.plan.ControlInput) {
            val g = goalOf[a.index]
            if (g == null) ci.intent.clearGoal() else g.applyTo(ci.intent)
            val al = goalAlly[a.index]
            ci.intent.ally = if (al >= 0 && alive(agents[al])) viewIdx[al] else -1
            val ti = target[a.index]
            ci.approach = if (ti >= 0) Pursuit.approachDistance(a.ship, agents[ti].ship.collisionRadius) else 0f
            ci.targetKey = ti
            ci.chooseFacing = true
            ci.facingShip = if (g != null && g.face != org.starficz.combataitweaks.plan.TacticalGoal.FACE_HOST && ti >= 0)
                (goalFacing ?: CatFacingSim(this@VanillaSim).also { goalFacing = it }).prepared(a) else null
        }

        /**
         * [a]'s goal facing this step (NaN: none, the host's): the controller's choice on a steering step, else that
         * choice held as an offset from the target's bearing ([Facing.held]), as the frame AI holds it between choices.
         */
        private fun goalHeading(a: Agent): Float {
            val g = goalOf[a.index] ?: return Float.NaN
            val ti = target[a.index]
            if (g.face == org.starficz.combataitweaks.plan.TacticalGoal.FACE_HOST || ti < 0) return Float.NaN
            if (steerNow) return goalFace[a.index]
            if (goalFace[a.index].isNaN()) return Float.NaN
            val s = goalFacing?.of(a) ?: return Float.NaN
            if (s.forTarget != ti || s.offset.isNaN()) return goalFace[a.index]
            return org.starficz.combataitweaks.plan.Facing.held(s, a.body.x, a.body.y, agents[ti].body.x, agents[ti].body.y)
        }

        /**
         * The goal's fire discipline on [a]'s guns ([org.starficz.combataitweaks.plan.FireHold], the frame AI's
         * setForceNoFireOneFrame): the volley's held weapons, judged at each steering step (step [i]) and on a new goal,
         * held between, as the frame AI judges them every 0.25 s; nothing without a goal. [byId]: the run's agents by id
         * (each weapon's current target).
         */
        internal fun fireHold(a: Agent, g: Gun, i: Int, byId: Map<String, Agent>) {
            val goal = goalOf[a.index]
            val v = g.volley
            if (goal == null || goal.fire == org.starficz.combataitweaks.plan.TacticalGoal.FIRE_ALL) { v.catHold = null; return }
            if (v.catHold != null && !fireDirty[a.index] && i % STEER_STEPS != 0) return
            fireDirty[a.index] = false
            val h = v.catHoldMask()
            val ws = g.shooter.weapons
            for (k in ws.indices) {
                val w = ws[k]
                val eff = goal.fire != org.starficz.combataitweaks.plan.TacticalGoal.FIRE_EFFICIENT || w.pd || w.fluxCost <= 0f || efficientNow(a, g, k, w, byId)
                h[k] = org.starficz.combataitweaks.plan.FireHold.held(goal.fire, w.pd, w.fluxCost, eff)
            }
            v.catHold = h
        }

        /**
         * Weapon [k] of [a]'s gun [g] efficient on its current target (its autofire pick, else the ship's;
         * [org.starficz.combataitweaks.plan.FireHold.efficient]): the target's shield up over [a]'s bearing (not
         * overloaded or venting) and its shield flux per point of this weapon's damage (the damage type's shield
         * multiplier, DamageRules.shieldMult; the target's type, delivery and shield damage-taken stats; its shield's
         * flux per damage, as Defense.shieldFluxOf), its phase. No target: efficient (it fires at nothing anyway).
         */
        private fun efficientNow(a: Agent, g: Gun, k: Int, w: SimWeapon, byId: Map<String, Agent>): Boolean {
            val ci = g.volley.targetOf(k)
            val t = (if (ci >= 0) byId[g.targets[ci].target.shipId] else null)
                ?: target[a.index].takeIf { it >= 0 }?.let { agents[it] } ?: return true
            val d = t.def ?: return true
            val takes = !t.down() && shieldCovers(t, angleOf(a.body.x - t.body.x, a.body.y - t.body.y))
            val del = when {
                w.mode == FireMode.BEAM || w.mode == FireMode.BURST_BEAM -> Delivery.BEAM
                w.missile != null -> Delivery.MISSILE
                else -> Delivery.PROJECTILE
            }
            val kind = w.kind.ordinal
            val sf = inputs.rules.shieldMult[kind] * d.shieldKindMult[kind] * d.shieldDeliveryMult[del.ordinal] *
                d.shieldDamageTakenMult * d.fluxPerDamage
            return org.starficz.combataitweaks.plan.FireHold.efficient(w.specFluxPerDam, t.phased, takes, sf)
        }

        /** [a]'s shield posture ([org.starficz.combataitweaks.plan.TacticalGoal.shield]; CAT's rule without a goal). */
        fun shieldPosture(a: Agent): Int = goalOf[a.index]?.shield ?: org.starficz.combataitweaks.plan.TacticalGoal.SHIELD_DEFAULT

        // the offline stand-in ([org.starficz.combataitweaks.plan.MimicController]): CAT ships flown by the vanilla
        // mimic (Agent.cat false), the intent applied at t = 0 and held for the policy's window; then vanilla decides
        /** The learner's record ([ControlLogger]); null: off. */
        val ctlLog = policy.controlLog?.let { ControlLogger(this@VanillaSim, policy, it) }
        private val hostFlown = policy.controller.hostFlown
        private val mimic = BooleanArray(agents.size) { k -> hostFlown && agents[k].id in snap.cat }
        private val mimicBleed = FloatArray(agents.size)
        private val mimicEnd = (policy.window / DT + 0.5f).toInt()
        init { if (hostFlown) for (a in agents) if (mimic[a.index]) mimicStart(a) }
        private fun mimicStart(a: Agent) {
            val id = a.id
            policy.intents?.pinned(id)?.let { e -> agents.indexOfFirst { it.id == e && alive(it) } }?.takeIf { it >= 0 }?.let {
                a.orderTarget = it; org.starficz.combataitweaks.sim.vanilla.setTgtCode(a, it) }
            if (policy.retreatAt(id) <= 0f) a.backOffFlagUntil = max(a.backOffFlagUntil, policy.window)
            mimicBleed[a.index] = policy.bleed(id)
            if (policy.sysOrder(id)?.action == org.starficz.combataitweaks.plan.SysAction.USE) useSystem(a, 0f)
        }
        /** After vanilla's shield AI: a mimic-flown ship's shield held down over its bleed. */
        fun mimicShields(time: Float) {
            if (hostFlown) for (a in agents) if (mimic[a.index] && time < mimicBleed[a.index]) a.stepper?.shieldDown = true
        }
        /**
         * Each agent's hold end (step): when its ordered target stops being an order ([mimicWindow]); the policy's window
         * by default, the offline oracle's tree end when it holds a target ([mimicHold], tools/oracle).
         */
        private val mimicHoldEnd = IntArray(agents.size) { mimicEnd }
        /** Ships whose held target, dying before the hold end, is replaced by the nearest enemy at once (the oracle's tree). */
        private val mimicNearest = BooleanArray(agents.size)
        /** At the hold's end the pinned target is no longer an order: the ship's own orders again. */
        private fun mimicWindow(i: Int) {
            if (!hostFlown) return
            for (a in agents) {
                val k = a.index
                if (!mimic[k]) continue
                if (i == mimicHoldEnd[k]) { a.orderTarget = -2; mimicNearest[k] = false }
                else if (mimicNearest[k] && i < mimicHoldEnd[k] && a.orderTarget >= 0 && !alive(agents[a.orderTarget])) {
                    val e = closestEnemy(a)
                    if (e >= 0) { a.orderTarget = e; org.starficz.combataitweaks.sim.vanilla.setTgtCode(a, e) }
                }
            }
        }
        /** [a] is flown by the vanilla mimic as a CAT ship ([org.starficz.combataitweaks.plan.MimicController]). */
        fun mimicFlown(a: Agent): Boolean = mimic[a.index]
        /**
         * The offline oracle's held target (tools/oracle, docs/oracle-design.md §6.2): [a] (mimic-flown) fires on and
         * flies at [target] (agent index; -1: its own pick) as an ordered target until step [endStep], then its own
         * orders again; [nearest]: a held target that is dead (now or before then) is replaced by the nearest enemy at once.
         */
        fun mimicHold(a: Agent, target: Int, endStep: Int, nearest: Boolean) {
            val k = a.index
            val t = if (nearest && target >= 0 && !alive(agents[target])) closestEnemy(a) else target
            mimicHoldEnd[k] = endStep
            mimicNearest[k] = nearest && t >= 0
            a.orderTarget = if (t >= 0) t else -2
            if (t >= 0) org.starficz.combataitweaks.sim.vanilla.setTgtCode(a, t)
        }
        /** [a]'s shield held down until [until] (sim time) by its bleed ([mimicShields]; the offline oracle's bleed). */
        fun mimicBleedUntil(a: Agent, until: Float) { mimicBleed[a.index] = until }
        /** [a]'s mobility system on now when it can be ([useSystem]; the offline oracle's system use). */
        fun mimicUseSystem(a: Agent, time: Float) = useSystem(a, time)
        /** The rules' view of the ships, only when some steered ship flies a rule other than closest. */
        private val scene = if (agents.any { steers(it) && rules[it.index] != TargetRule.CLOSEST }) TargetScene(agents.size) else null
        /** Sustained dps of each agent's non-PD weapons (the rules' damage rate; constant over the run). */
        private val dps = if (scene == null) null else FloatArray(agents.size) { k ->
            agents[k].shooter?.weapons?.filter { !it.pd }?.sumOf { it.sustainedDps.toDouble() }?.toFloat() ?: 0f
        }

        /** Fills [scene] with everyone's state at this step and the shared focus score ([TargetScene.prepare]). */
        private fun fillScene(sc: TargetScene) {
            for (a in agents) {
                val k = a.index
                sc.x[k] = a.body.x; sc.y[k] = a.body.y; sc.radius[k] = a.ship.collisionRadius
                sc.owner[k] = a.owner; sc.alive[k] = alive(a); sc.down[k] = a.down()
                val d = a.def
                sc.shielded[k] = d != null && d.shield != ShieldKind.NONE
                sc.flux[k] = a.flux()
                val hull = a.stepper?.hull ?: d?.hull ?: 0f
                sc.hullLevel[k] = if (d != null) hull / max(1f, d.maxHull) else a.ship.hullLevel
                // armor left: the rating less the worst region's loss so far (pessimistic: the region shots land on)
                val armorLeft = (d?.armor?.rating ?: 0f) - (a.stepper?.armorLostMax ?: 0f)
                sc.effHp[k] = TargetScene.effectiveHp(hull, armorLeft, sc.shielded[k], sc.down[k], a.fluxAvailable(),
                    (d?.fluxPerDamage ?: 1f) * (d?.shieldDamageTakenMult ?: 1f))
                sc.reach[k] = a.ship.weaponReach; sc.dps[k] = dps!![k]; sc.speed[k] = a.lim.maxSpeed
                sc.engage[k] = if (a.ship.weaponReach > 0f) a.ship.engagementRange else 0f
                sc.combat[k] = a.info?.nonCombat != true
                sc.cat[k] = steers(a)
            }
            sc.prepare()
        }

        /** [a]'s target by its rule at step [i] (the rule's pick in reach, else the closest). */
        private fun pickTarget(a: Agent, i: Int): Int {
            pinIdx[a.index].let { if (it >= 0 && alive(agents[it])) return it }
            val sc = scene
            val rule = rules[a.index]
            val skip = avoidIdx[a.index]
            if (sc == null || rule == TargetRule.CLOSEST) return closestEnemy(a, skip).let { if (it >= 0) it else closestEnemy(a, -1) }
            // the previous snapshot's target at t = 0, so the live ship keeps it unless another is clearly better
            val cur = if (i == i0) policy.previous(a.id)?.let { id -> agents.indexOfFirst { it.id == id } } ?: -1 else target[a.index]
            val t = sc.pick(rule, a.index, cur, skip)
            return if (t >= 0) t else closestEnemy(a, skip).let { if (it >= 0) it else closestEnemy(a, -1) }
        }

        fun beginStep(i: Int, time: Float) {
            mimicWindow(i)
            if (i % RETARGET_STEPS == 0) {
                scene?.let { fillScene(it) }
                for (a in agents) if (steers(a)) target[a.index] = pickTarget(a, i)
                rollout(i, time)
            }
            steerNow = i % STEER_STEPS == 0
            if (!steerNow) return
            view.clear()
            view.halfW = snap.mapHalfW; view.halfH = snap.mapHalfH
            for (a in agents) {
                val vk = if (alive(a)) view.add(a.body.x, a.body.y, a.body.vx, a.body.vy,
                    a.ship.collisionRadius, a.owner) else -1
                if (vk >= 0) view.facing[vk] = a.body.facing
                viewIdx[a.index] = vk
            }
            for (a in agents) {
                val v = viewIdx[a.index]
                if (v < 0) continue
                val t = if (steers(a)) target[a.index] else a.target
                view.target[v] = if (t >= 0) viewIdx[t] else -1
                // retreating: CAT ships by their mode, vanilla ones backing off (allies keep out of their path)
                view.retreating[v] = if (steers(a)) mode(a, time) == SteerMode.RETREAT else a.backingOff
                // the retreat field (Steer): reach, size, closing in the buffer, cover (holding the line), hull
                view.field(v, a.ship.gunReach + a.ship.collisionRadius, RetreatField.weight(a.ship.hullClass),
                    closingOf(a), !view.retreating[v] && !a.down(),
                    (a.stepper?.hull ?: a.def?.maxHull ?: 1f) / max(1f, a.def?.maxHull ?: 1f), a.ship.explosionRadius)
            }
        }

        /** Retreating from its retreat time until its post-retreat vent is over and the shield is back up, else advancing. */
        fun mode(a: Agent, time: Float): SteerMode {
            if (backedOff[a.index]) return SteerMode.RETREAT
            goalOf[a.index]?.let { g -> if (g.band != org.starficz.combataitweaks.plan.TacticalGoal.NONE)
                return if (org.starficz.combataitweaks.plan.GoalController.retreats(g.band)) SteerMode.RETREAT else SteerMode.ADVANCE }
            when (rStance[a.index]) { 2 -> return SteerMode.RETREAT; 0, 1 -> return SteerMode.ADVANCE }
            if (time < retreatAtOf[a.index]) return SteerMode.ADVANCE
            val over = ventOver[a.index]
            return if (over >= 0f && time >= over + (a.def?.unfoldTime ?: 0f)) SteerMode.ADVANCE else SteerMode.RETREAT
        }

        fun move(a: Agent, i: Int, time: Float) {
            if (!alive(a)) { Motion.step(a.body, a.lim, 0f, 0f, true, DT); return }
            contingency(a, i)
            val venting = a.venting()
            val pastRetreat = time >= retreatAtOf[a.index]
            if (retreatFlux[a.index] < 0f && pastRetreat) retreatFlux[a.index] = if (venting) 1f else a.flux()
            // a retreat begun without flux isn't about flux: no vent ends it (the frame AI keeps it retreating)
            val fluxless = retreatFlux[a.index] >= 0f && retreatFlux[a.index] < Tuning.noFlux
            if (pastRetreat && wasVenting[a.index] && !venting && ventOver[a.index] < 0f && !fluxless) ventOver[a.index] = time
            if (pastRetreat && venting) vented[a.index] = true
            wasVenting[a.index] = venting
            // no vent started a couple of steps after its time (nothing to vent): it's over
            if (pastRetreat && !vented[a.index] && ventOver[a.index] < 0f && ventAtOf[a.index] >= retreatAtOf[a.index] &&
                time >= ventAtOf[a.index] + 2f * DT && !fluxless) ventOver[a.index] = time
            if (steerNow) {
                val self = viewIdx[a.index]
                val t = target[a.index]
                val mode = mode(a, time)
                val range = if (t >= 0) Pursuit.approachDistance(a.ship, agents[t].ship.collisionRadius) + standoffOf[a.index] else 0f
                lastRange[a.index] = range
                control(a, self, mode, if (t >= 0) viewIdx[t] else -1, range, time)
                out.copyInto(desired[a.index])
                has[a.index] = true
            }
            val retreating = mode(a, time) == SteerMode.RETREAT
            a.backingOff = retreating
            // overloaded: no engines, it drifts
            if (a.overloadLeft() > 0f || !has[a.index]) { Motion.step(a.body, a.lim, 0f, 0f, false, DT); Motion.damp(a.body, a.lim, DT); return }
            val d = desired[a.index]
            // vanilla's maneuver under CAT's engines: its wished heading and facing ([shadowStrafe]). The frame AI keeps
            // vanilla's facing, so the body turns to the shadow's facing (2026-11-20; it turned to the steering's facing,
            // at the target, before); without a target, to the steering's
            val sh = shadowStrafe(a, target[a.index], time)
            val shx = sh?.get(0) ?: d[0]; val shy = sh?.get(1) ?: d[1]
            var face = sh?.get(2) ?: d[2]
            // the facing is vanilla's maneuver's on vanilla's own target ([ShadowTarget]) when that isn't CAT's
            val vt = shadow.of(a, time, target[a.index])
            if (vt != target[a.index]) shadowStrafe(a, vt, time)?.let { face = it[2] }
            // CAT's facing (the frame AI's: [CatFacingSim]) turns the body instead when on; vanilla's system AIs still
            // read their own maneuver's facing ([face])
            // a goal's facing mode first (the goal controller; NaN without one), as the frame AI turns to it
            val gh = goalHeading(a)
            val body = if (!gh.isNaN()) gh else if (catFaces(a, time)) facing!!.heading(a, agents[target[a.index]], steerNow) else Float.NaN
            val tIdx = target[a.index]
            val selfV = viewIdx[a.index]
            val tgtV = if (tIdx >= 0) viewIdx[tIdx] else -1
            val catMobMode = SystemTuning.catMobility
            // Advancing at t = 0 (effective retreat >= retreatNow): allow reactive escape mobility once t >= retreatAt
            // (never fires when already retreating at t = 0, so active-search HOLD never procrastinates by auto-firing later)
            val futureRetreat = SystemTuning.sysFutureRetreat != 0f && retreating &&
                retreatAtOf[a.index] - t0 >= Tuning.retreatNow && time >= retreatAtOf[a.index]
            var turnForBurn = Float.NaN
            a.disp?.let { ds ->
                if (!ds.teleporter && catMobMode >= 2f) {
                    catDisplacerOrder(a, ds, time, view, selfV, policy, sysOrderFired)
                    if (futureRetreat && steerNow) {
                        catDisplacer(a, ds, time, view, selfV, tIdx, tgtV, retreating, lastRange[a.index], d[0], d[1], policy, mobIn)
                    }
                } else if (!ds.teleporter && catMobMode >= 1f) {
                    if (steerNow) catDisplacer(a, ds, time, view, selfV, tIdx, tgtV, retreating, lastRange[a.index], d[0], d[1], policy, mobIn)
                } else {
                    val hx = if (sh != null) shx else d[0]; val hy = if (sh != null) shy else d[1]
                    displacerAI(a, ds, time, if (hx * hx + hy * hy > 1f) angleOf(hx, hy) else Float.NaN, false, tIdx)
                }
            }
            val run = a.mob
            if (run != null) {
                if (catMobMode >= 2f) {
                    turnForBurn = catMobilityOrder(a, run, time, view, selfV, tIdx, tgtV, retreating, lastRange[a.index], d[0], d[1], policy, mobIn, steerNow, sysOrderFired)
                    if (futureRetreat && steerNow && !run.on && turnForBurn.isNaN()) {
                        catMobility(a, run, time, view, selfV, tIdx, tgtV, retreating, lastRange[a.index], d[0], d[1], policy, mobIn)
                    }
                } else if (catMobMode >= 1f) {
                    if (steerNow) catMobility(a, run, time, view, selfV, tIdx, tgtV, retreating, lastRange[a.index], d[0], d[1], policy, mobIn)
                } else {
                    mobilityAI(a, time, tIdx, face, shx, shy, !retreating, retreating)
                }
                if (run.forward) {
                    val f = Math.toRadians(a.body.facing.toDouble())
                    Motion.steerToVelocity(a.body, a.lim, (cos(f) * a.lim.maxSpeed).toFloat(), (sin(f) * a.lim.maxSpeed).toFloat(), DT)
                    if (!turnForBurn.isNaN()) face = turnForBurn else if (!body.isNaN()) face = body
                    if (run.noTurn || face.isNaN()) Motion.damp(a.body, a.lim, DT) else Motion.turnToward(a.body, a.lim, face, DT)
                    return
                }
            }
            Motion.steerToVelocity(a.body, a.lim, d[0], d[1], DT)
            if (!turnForBurn.isNaN()) face = turnForBurn else if (!body.isNaN()) face = body
            if (face.isNaN()) Motion.damp(a.body, a.lim, DT) else Motion.turnToward(a.body, a.lim, face, DT)
        }

        /** [a]'s closest live enemy, not [skip] (an agent index; -1: none skipped). */
        private fun closestEnemy(a: Agent, skip: Int = -1): Int {
            var best = -1
            var bestD = Float.MAX_VALUE
            for (e in agents) {
                if (e.owner == a.owner || e.owner !in 0..1 || !alive(e) || e.index == skip) continue
                val d = dist(a, e) - e.ship.collisionRadius
                if (d < bestD) { bestD = d; best = e.index }
            }
            return best
        }
    }

    /** [run]'s per-step packing of the ships shots in flight can hit: agent index, owner, position, hit radius. */
    internal val shotCand = IntArray(agents.size)
    internal val shotOwner = IntArray(agents.size)
    internal val shotX = FloatArray(agents.size)
    internal val shotY = FloatArray(agents.size)
    internal val shotR = FloatArray(agents.size)

    /** The hulks on the field at the capture and the fog of war (sim/vanilla/FieldState.kt). */
    internal val field = FieldState(snap)
    /** Each side's AVOID task targets by agent index ([avoided]), resolved on first use. */
    internal val avoidSets = arrayOfNulls<BooleanArray>(2)
    /** The engine's corner-cheese marks by agent index (until; [cornerCheese]), its next check. */
    internal var cornerUntil: FloatArray? = null
    internal var cornerNext = 0f

    /** This step's sim time (set by [run] at each step's start): what the hooks without a time argument read. */
    internal var now = 0f
    /** The map objectives' capture states (Objectives.kt), and the ownership changes forecast in this run. */
    internal val objStates: Array<org.starficz.combataitweaks.sim.vanilla.ObjState> by lazy { objectiveStates() }
    val objectiveFlips = ArrayList<org.starficz.combataitweaks.sim.vanilla.ObjectiveFlip>()

    /** The run's v3 steering, while [run] runs (null otherwise). */
    internal var steering: CatSteering? = null

    /**
     * Weapons disabled by damage (the defence's component health, Ship.java:4649-4684) into the volley's [Volley.disabled]:
     * the gunnery ends a burst under way into its cooldown and fires nothing (O0oO.java:723-729), its PD twin stays
     * silent, and every AI that asks WeaponAPI.isDisabled ([Volley.isDisabled]) leaves it out.
     */
    internal fun weaponDamage(g: Gun, st: DefenseResolver.Stepper) {
        val n = g.shooter.weapons.size
        val dis = g.dis ?: BooleanArray(n).also { g.dis = it; g.volley.disabled = it }
        for (k in 0 until n) dis[k] = st.weaponDisabled(k)
    }

    /** Engine damage cuts speed, acceleration and turning (1 - disabled share; 0 flamed out: H.java:373-440, RC7). */
    internal fun engineDamage(a: Agent) {
        val m = a.stepper?.engineMult ?: return
        if (m >= 1f) return
        val l = a.lim
        a.lim = EngineLimits(l.maxSpeed * m, l.acceleration * m, l.deceleration * m, l.strafeFactor,
            l.turnAcceleration * m, l.maxTurnRate * m)
    }

    internal fun alive(e: Agent): Boolean { val st = e.stepper ?: return true; return st.hull > 0f }
    internal fun dist(a: Agent, b: Agent) = length(b.body.x - a.body.x, b.body.y - a.body.y)

    /** radii(a, t) = a's radius + t's targeting radius as seen from a (decisions.md conventions). */
    internal fun radii(a: Agent, t: Agent): Float {
        val k = a.index * agents.size + t.index
        var r = radiiCache[k]
        if (r.isNaN()) {
            r = a.ship.collisionRadius + min(snap.targetingRadius[t.id]?.get(a.id) ?: t.ship.collisionRadius, t.ship.collisionRadius)
            radiiCache[k] = r
        }
        return r
    }

    /**
     * [radii] per (a, t) agent pair, filled on first use (NaN: not yet): the snapshot's nested id-keyed maps were two
     * String hash lookups per call, and strafe and the phase AI call it per ship per step (perf, 2026-11-19).
     */
    internal val radiiCache = FloatArray(agents.size * agents.size) { Float.NaN }

    /** Per-side shared hostile target list, [TargetPass], id->target index map, agentIndex->target index & target->agentIndex. */
    private class SideTargets(
        val targets: List<FireControl>,
        val pass: TargetPass,
        val index: Map<String, Int>,
        val agentIdx: IntArray,
        val targetAgent: IntArray,
    )

    private class SideTargetsCache(
        private val sinkOf: Map<String, FireControl>,
        private val fighters: Array<Fighter>,
        private val agents: Array<Agent>,
        private val agentById: Map<String, Agent>,
    ) {
        private val byOwner = HashMap<Int, SideTargets>(4)

        fun forOwner(owner: Int): SideTargets = byOwner.getOrPut(owner) {
            val list = ArrayList<FireControl>(sinkOf.size + fighters.size)
            for (s in sinkOf.values) if (s.target.owner != owner) list += s
            for (f in fighters) if (f.ship.owner != owner && f.ship.owner in 0..1) list += f.sink
            val idxMap = HashMap<String, Int>(list.size * 2 + 1)
            val tAgent = IntArray(list.size) { k ->
                val sid = list[k].target.shipId
                idxMap[sid] = k
                agentById[sid]?.index ?: -1
            }
            val aIdx = IntArray(agents.size) { k -> idxMap[agents[k].id] ?: -1 }
            SideTargets(list, TargetPass(list), idxMap, aIdx, tAgent)
        }
    }

    private class BuiltGuns(
        val guns: ArrayList<Gun>,
        val gunAgent: Array<Agent?>,
        val gunFighter: Array<Fighter?>,
        val gunIndex: Array<IntArray>,
        val gunOf: HashMap<String, Gun>,
        val gunByAgent: Array<Gun?>,
    )

    private fun buildGuns(fighters: Array<Fighter>, sideCache: SideTargetsCache, hulkSet: HulkSet): BuiltGuns {
        val cap = agents.size + fighters.size
        val guns = ArrayList<Gun>(cap)
        val gAgent = ArrayList<Agent?>(cap)
        val gFighter = ArrayList<Fighter?>(cap)
        val gIdx = ArrayList<IntArray>(cap)
        val gMap = HashMap<String, Gun>(cap * 2 + 1)
        val gByAgent = arrayOfNulls<Gun>(agents.size)
        val aitActive = aitActiveSetting
        val aitNeedlerFix = snap.aitSettings["aitweaks_enable_needler_fix"] != "false"
        val aitStrictLessVsShields = snap.aitSettings["aitweaks_strict_use_less_vs_shields"] != "false"
        val staggerThreshold = snap.aitSettings["aitweaks_staggered_fire_threshold"]?.toFloatOrNull() ?: 4.5f

        fun addGun(id: String, owner: Int, tl: Timeline, def: SimDefense?, gate: FluxGate?, radius: Float,
                   key: String, a: Agent?, f: Fighter?) {
            val sh = inputs.shooterById[key] ?: return
            if (sh.weapons.isEmpty() && sh.systemThreat == null) return
            val st = sideCache.forOwner(owner)
            if (st.targets.isEmpty()) return
            val vi = if (a != null) a.info else snap.vanilla[id]
            val aitShip = aitActive && vi?.aitShipAi == "ext"
            val finisher = vi?.aitHullmods?.contains("aitweaks_finisher_beam_protocol") == true
            val v = Volley(sh, tl, st.targets, -1,
                def?.let {
                    FireDiscipline(it.hullClass, it.dissipation, it.upkeep,
                        shieldless = it.shield == ShieldKind.NONE && vi?.phase == null,
                        aitGroups = Tuning.aitGroups != 0f && aitShip,
                        initialHistory = sh.fluxHistory,
                        knownAutofire = sh.autofireOn >= 0)
                } ?: FireDiscipline(HullClass.FIGHTER, sh.dissipation, 0f, fighter = true), autoUseSystem = true,
                shipRadius = radius, aimFallback = aimFallback(id),
                pass = st.pass, aitTargets = Tuning.aitTargets != 0f && aitActive,
                aitLead = Tuning.aitLead != 0f && aitActive,
                hasShield = def != null && def.shield != ShieldKind.NONE,
                aitDamageRules = Tuning.aitDamageRules != 0f && aitActive,
                aitNeedlerFix = aitNeedlerFix,
                aitStrictLessVsShields = aitStrictLessVsShields,
                aitFinisherBeams = finisher,
                aitHef = Tuning.aitHef != 0f && aitActive && vi?.aitHef == true,
                aitStagger = Tuning.aitStagger != 0f && aitActive && vi?.phase == null,
                staggerThreshold = staggerThreshold)
            val own = if (gate == null) ShooterFlux(sh, spent = FloatArray(steps)) else null
            v.hulks = hulkSet
            val g = Gun(id, sh, tl, v, st.index, st.targets, gate ?: own!!, own)
            g.sharedTargetAgent = st.targetAgent
            guns += g
            gAgent += a
            gFighter += f
            gIdx += st.agentIdx
            gMap[id] = g
            if (a != null) gByAgent[a.index] = g
        }
        for (a in agents) addGun(a.id, a.owner, a.tl, a.def, a.stepper?.gate, a.ship.collisionRadius, a.id, a, null)
        for (f in fighters) addGun(f.id, f.ship.owner, f.tl, null, null, if (f.phantom) 0f else f.ship.collisionRadius, f.ship.id, null, f)
        return BuiltGuns(guns, gAgent.toTypedArray(), gFighter.toTypedArray(), gIdx.toTypedArray(), gMap, gByAgent)
    }

    private class ActiveAgents(agents: Array<Agent>, steer: CatSteering) {
        val omni = agents.filter { it.def?.shield == ShieldKind.OMNI }.toTypedArray()
        val phase = agents.filter { it.info?.phase != null && it.stepper != null }.toTypedArray()
        val phaseAll = agents.filter { it.info?.phase != null }.toTypedArray()
        val vanillaAi = agents.filter { !it.cat && it.aiOn }.toTypedArray()
        val disruptor = agents.filter { it.disruptor != null }.toTypedArray()
        val entropy = agents.filter { it.entropy != null }.toTypedArray()
        val temporal = agents.filter { it.temporal != null }.toTypedArray()
        val support = agents.filter { it.support != null }.toTypedArray()
        val damper = agents.filter { it.damper != null }.toTypedArray()
        val fortress = agents.filter { it.fortress != null }.toTypedArray()
        val dispMob = agents.filter { it.stepper != null && (it.disp != null || it.mob != null) }.toTypedArray()
        val cat = agents.filter { it.cat }.toTypedArray()
        val steered = agents.filter { steer.steers(it) }.toTypedArray()
    }

}
internal class ActiveMissileSims(private val sims: Array<MissileSim>, private val owners: IntArray) {
    val all = arrayOfNulls<MissileSim>(sims.size)
    var allN = 0
    val bySide = Array(2) { arrayOfNulls<MissileSim>(sims.size) }
    val bySideN = IntArray(2)

    fun refresh() {
        var an = 0; var n0 = 0; var n1 = 0
        val b0 = bySide[0]; val b1 = bySide[1]
        for (k in sims.indices) {
            val ms = sims[k]
            if (!ms.hasLive) continue
            all[an++] = ms
            when (owners[k]) {
                0 -> b0[n0++] = ms
                1 -> b1[n1++] = ms
            }
        }
        allN = an; bySideN[0] = n0; bySideN[1] = n1
    }
}

private class LiveMissileCache(private val active: ActiveMissileSims) {
    private val xyBuf = Array(2) { FloatList(64) }
    private val gBuf = Array(2) { FloatList(32) }
    private val stepAt = IntArray(2) { -1 }
    private val empty = FloatList(0)

    fun invalidate() { stepAt[0] = -1; stepAt[1] = -1 }

    private fun ensure(own: Int, step: Int) {
        if (stepAt[own] == step) return
        val l = xyBuf[own]; val g = gBuf[own]
        l.clear(); g.clear()
        val list = active.bySide[own]; val n = active.bySideN[own]
        for (mk in 0 until n) list[mk]!!.liveTo(l, g)
        stepAt[own] = step
    }

    fun xy(own: Int, step: Int): FloatList {
        if (own !in 0..1) return empty
        ensure(own, step)
        return xyBuf[own]
    }

    fun guided(own: Int, step: Int): FloatList {
        if (own !in 0..1) return empty
        ensure(own, step)
        return gBuf[own]
    }
}

private val EMPTY_INTS = IntArray(0)
private val EMPTY_FLOATS = FloatArray(0)
private val EMPTY_SHIPS = emptyArray<SimShip>()
