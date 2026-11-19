package org.starficz.combataitweaks.sim

// Pure: no game API, compiled into the unit tests and the detached runner.

import org.starficz.combataitweaks.sim.v3.CatPolicy
import org.starficz.combataitweaks.sim.v3.DropRule
import org.starficz.combataitweaks.sim.v3.Judge
import org.starficz.combataitweaks.sim.v3.RETARGET_STEPS
import org.starficz.combataitweaks.sim.v3.STEER_STEPS
import org.starficz.combataitweaks.sim.v3.Steer
import org.starficz.combataitweaks.sim.v3.SteerMode
import org.starficz.combataitweaks.sim.v3.SteerView
import org.starficz.combataitweaks.sim.v3.TargetRule
import org.starficz.combataitweaks.sim.v3.TargetScene
import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Switches for the vanilla sim's rules whose literal reading needs checking against traces (the runner A/Bs them). */
/** Steps of landed shield flux the overload-avoidance drop looks back over (1 s). */
private const val SHIELD_RATE_STEPS = 20

/** Steps between friendly-fire hold refreshes (vanilla: every 0.25-0.5 s). */
private const val LOF_STEPS = 8
/** [VanillaSimParams.catShieldRule]: the frame AI's SHIELD_MARGIN and MIN_SHIELD_UP (FrameAI.kt), and a beam's tick gap. */
private const val CAT_SHIELD_MARGIN = 0.3f
private const val CAT_SHIELD_MIN_UP = 0.5f
private const val CAT_SHIELD_BEAM = 0.15f

class VanillaSimParams(
    /** A target that isn't the exposed, facing enemy puts the strafe in back-off mode (decisions.md §2.1, §4.4). */
    var badTargetBackOff: Boolean = true,
    /** The vent module: ships vent when safe (decisions.md §5.1). */
    var ventModule: Boolean = true,
    /** Re-pick the target inside a strafe every 0.5-1 s (decisions.md §1.2). */
    var repickInStrafe: Boolean = true,
    /** Vanilla's shield AI: threat-gated, omni drop at high flux, front can't raise above 0.8 (shields.md). */
    var shieldAi: Boolean = true,
    /** The safe-vent hold just outside the target's reach (decisions.md §4.5). */
    var safeVentHold: Boolean = true,
    /** A second threat the shield can't cover blocks the approach and backs off (movement.md §4.3). */
    var shieldCovers: Boolean = true,
    /** Steady, cautious and timid ships back off when too far ahead of their friends (decisions.md §4.2). */
    var aheadOfFriends: Boolean = true,
    /**
     * Missiles that can't go on autofire (STRIKE, or 20 rounds or fewer) are fired by the ship AI's attack module:
     * one group at a time, held while the target's shield can soak them, etc. (docs/vanilla-ai/missile-fire.md).
     */
    var shipMissileAI: Boolean = true,
    /** Phase cloaks run vanilla's phase AI (shields.md §4, simplified): phased ships take no hits and can't fire. */
    var phaseAi: Boolean = true,
    /** Projectiles already in flight at the snapshot fly on and hit the first hostile ship in their path. */
    var shotsInFlight: Boolean = true,
    /**
     * Ships hold projectile fire when an ally is near the line to the target (gunnery.md §6, simplified: ship centres,
     * no burst term, shields assumed up). Off by default (the current AI's forecasts); v3 turns it on.
     */
    var friendlyFireHold: Boolean = false,
    /**
     * The ship AI's attack module fires one gun group by hand when the autofire discipline has switched it off
     * (missile-fire.md §0.2, §2, §5, §6): the switched-off guns keep firing at the ship target while the flux
     * efficiency vote passes and own flux is under 0.97 (n40: without it the sim's Eagle landed ~40% of the real
     * fire on a Sunder and the overload wasn't predicted).
     */
    var manualGuns: Boolean = true,
    /** The autofire discipline's full vanilla rule (hard-flux mode, flux slope; [FireDiscipline]). */
    var vanillaAutofire: Boolean = true,
    /** Ship-AI missiles pick their (group, target) pair among every enemy in range, as vanilla; false: own target only. */
    var missileAnyTarget: Boolean = true,
    /** A vanilla ship's first pick in a sim takes its captured live target (false: the old behaviour, never). */
    var firstPickLive: Boolean = true,
    /** The zero-flux boost comes and goes with each ship's flux (false: as captured, all horizon). */
    var modelZeroFluxBoost: Boolean = true,
    /** The strafe's sticky retreat, rule (c) of fluxDisadv (StrafeTargetManeuverV2:931-940). */
    var stickyRetreat: Boolean = true,
    /** The burn drive's enemy-cone, missile-arc and surrounded vetoes (systems.md §9.2). */
    var burnVetoes: Boolean = true,
    /** The phase displacer's own model (charges, delay, vanilla's use rules) instead of the hint model's hops. */
    var modelDisplacer: Boolean = true,
    /** Start backing off from the captured BACKING_OFF flag (false: the old start, never backing off). */
    var captureBackingOff: Boolean = true,
    /** A phase ship's time mult follows its cloak (false: the captured time mult all horizon). */
    var phaseDilation: Boolean = true,
    /** The burn drive's surround test skipped while chasing beyond MANEUVER_RANGE_FROM_TARGET + 100 (A.java:939-984). */
    var chasingFar: Boolean = true,
    /** The burn drive toggle's own activation rules (A.java:375-605) instead of the shared dash rule. */
    var burnRules: Boolean = true,
    /** The microburn's own activation rules (systems.md §8, _c78.java) instead of the shared dash rule. */
    var microburnRules: Boolean = true,
    /** The burn drives' friendly-fire danger veto (N.java:404-506: an ally near the dash path, by its speed). */
    var dashFfDanger: Boolean = true,
    /** No vent while a dangerous hostile missile arrives within the vent time (A.java:100-109). */
    var missileVentVeto: Boolean = true,
    /** The shield AI raises for a missile flying at the ship due within its raise time + 1 s. */
    var missileShieldRaise: Boolean = true,
    /** Venting / overloaded stops an active mobility system (straight to charge-down). */
    var downStopsSystem: Boolean = true,
    /** Older snapshots: divide a mobility system's effect out of the engine stats captured with it on. */
    var stripCapturedSystem: Boolean = true,
    /** The engine's corner-cheese stand-off, captured, kept all horizon. */
    var cornerCheese: Boolean = true,
    /** The damper field: vanilla's use rules and its effect (systems.md §3). */
    var modelDamper: Boolean = true,
    /** CAT ships' system AI reads vanilla's strafe's wished heading / facing (its shadow), not CAT's steering. */
    var catShadowHeading: Boolean = true,
    /** The EMP emitter on vanilla's EMP AI triggers, flux cost and no-firing (systems.md §4). */
    var empAI: Boolean = true,
    /** The displacer's chase hop takes vanilla's PURSUING (the pursuit maneuver), not a backing-off target. */
    var displacerPursuing: Boolean = true,
    /** The vent's danger scan also counts an enemy reaching the inner ring before the vent ends. */
    var ventCloseTime: Boolean = true,
    /** Omni shields aim like vanilla's (threat-weighted primary, lean, turn rate) instead of at this step's top shooter. */
    var vanillaOmniAim: Boolean = true,
    /** The quantum disruptor: vanilla's AI and its 1 s overload. */
    var modelDisruptor: Boolean = true,
    /** Point defense fleet-wide: every ship's PD engages the missiles aimed at its side, not only at itself. */
    var fleetPd: Boolean = true,
    /** The drone strike's missile term counts vanilla's dangerous missiles, not every missile within 1,500. */
    var droneStrikeMissileFilter: Boolean = true,
    /** The friendly-fire hold covers guided missiles that can hit allies, not only projectiles. */
    var missileFfHold: Boolean = true,
    /** Armor hits from one direction spread over lanes across the hull, not one cell per ray. */
    var spreadHits: Boolean = true,
    /** The attack module's candidates: live ammo and cooldown <= 3 s (vanilla), not the captured ammo alone. */
    var missileCandidateCooldown: Boolean = true,
    /**
     * Vanilla's threat evaluator for ready displacer ships: the high-threat hop and DO_NOT_VENT. Off (2026-11-19): on
     * n56's displacer seeds it raised CAT's degraded-displacer hops from 0.37 to 1.36 per 10 s against 0.77 real (the
     * sim's CAT ships sit closer to their enemies than the real ones, so highThreat fires more); the hull-drop clause
     * wasn't it (1.32 without). Re-test once positions are closer to the game.
     */
    var threatEval: Boolean = false,
    /** With [threatEval]: vanilla's "any threat and losing hull" hop clause too. */
    var threatHullDrop: Boolean = true,
    /** Fighters as targets (hit points, death, refill), their PD in the fleet-wide missile defense, and blocking. */
    var fighterTargets: Boolean = true,
    /** CAT ships retreat on the retreat field (cover behind allies, hold beyond the buffer) as the frame AI does. */
    var retreatField: Boolean = true,
    /**
     * A CAT ship that starts its retreat with (almost) no flux (under Judge.NO_FLUX) keeps retreating after its planned
     * vent (Search.ventTimes: at once, there being nothing to vent); false: the vent counts as over and it advances
     * again after the shield's raise time. The frame AI never ends a retreat on a vent (retreat = unsaveable or retreat time within the buffer), and a
     * zero-flux retreat is for armor or hull, which no vent fixes; the sim ship turned around ~1 s into its retreat
     * and flew into the fire, so retreating "failed" (n60: retreating CAT ships at zero flux, sim overloads within 10 s
     * 93 of 833 against 9 real).
     */
    var emptyVentKeepsRetreat: Boolean = true,
    /**
     * CAT ships' shields as the frame AI flies them (FrameAI.shields, docs/v3-design.md §9.3): up when fire reaches the
     * ship within its raise time + 0.3 s (queued shots, missiles, a beam on it, or an enemy with the ship in its gun
     * reach + closing), held at least 0.5 s, else down so hard flux drains and the zero-flux boost works. False: up
     * whenever it can be (real CAT shields are up ~45 % of the time, the sim's ~87 %). Off by default: replayed on n60 it
     * matched the real shield time and moved positions a little closer (CAT pos error 387 -> 375, flux 0.142 -> 0.138)
     * but hull error didn't improve (84 -> 85); see docs/v3-design.md §14 (sim CAT overloads).
     */
    var catShieldRule: Boolean = false,
    /** With [catShieldRule]: only an enemy targeting the ship counts (worse on n60: CAT hull error 90). */
    var catShieldTargetOnly: Boolean = false,
    /** The drone strike (drone_strike: Tempest, Apex; known by its hints, 1200 at 400) as the generic damaging system (false: never used; a measurement switch). */
    var genericDroneStrike: Boolean = true,
    /** The drone strike on vanilla's rules (drones, flux, the DRONE_STRIKE AI) instead of the generic damaging system. */
    var droneStrikeAI: Boolean = true,
    /**
     * Vanilla's overload-avoidance shield drop the sim's shield AI used to leave out (shields.md §1.4.2): take the fire
     * on armor when the shield would overload within 1-3 s and the armor is still good. Without it the sim's enemies
     * held their shields into overloads (n40: enemy overloads ~3x the real rate).
     */
    var shieldDrops: Boolean = true,
    /**
     * The escape heading's gap search (movement.md §4.7): a backing-off ship's sideways-away heading is clamped into the
     * widest gap between the threat arcs around it. Without it the sim's back-offs slid sideways, stayed in reach and
     * sat across their allies' lines of fire (n41, seed 1: an enemy Lasher closed 858 -> 443 su while the real one
     * backed straight off to 1320, and silenced its Enforcer through the friendly-fire hold).
     */
    var escapeGaps: Boolean = true,
    /** PD weapons are held off ships while a hostile missile is within their range (gunnery.md §5). */
    var pdMissilesFirst: Boolean = true,
    /**
     * A projectile is aimed at the target's lead point (its velocity at the shot) and hits only when the target is
     * within its hit radius of that point on arrival: maneuvering ships make shots miss.
     */
    var leadMiss: Boolean = true,
    /** Missile weapons fire at all (the runner's fire-gap experiments, docs/vanilla-ai/fire-gap-report.md). */
    var fireMissiles: Boolean = true,
    /** Vanilla's flux discipline over the weapons; off: every weapon fires until the flux bar is full (experiments). */
    var fireDiscipline: Boolean = true,
    /**
     * Salt for every pseudo-random roll of the run ([VanillaSim]'s hash: missile holds, re-pick staggers, system
     * evaluations); 0: the game's rolls. The replay's re-sims (model v3plan12-resim) run the published plan again
     * under other salts, an independent draw of the sim's own noise, to measure the winner's curse: the planner keeps
     * the option whose deterministic sim came out best (2026-11-19, docs/v3-design.md §14 "Damage dealt over-forecast").
     */
    var rollSalt: Int = 0,
    /**
     * Burst beams use one round of ammo per burst (vanilla's IR Autolance: 40 charges at 2/s, Burst PD Laser: 4 at 0.5/s).
     * The sim never took ammo from a burst beam, so a CAT Pegasus's four IR Autolances fired 500 dps each without a
     * pause (n63 seed 2 at 273.04: 26,232 beam raw on the enemy Pegasus in 10 s against 1,989 real; IR Autolance
     * ships were 63 % of n63's CAT beam over-landing, 2026-11-19).
     */
    var burstBeamAmmo: Boolean = true,
    /**
     * Vanilla's regenerating-ammo latches in autofire (P.java:131-175, :559-575): a USE_LESS_VS_SHIELDS weapon
     * ([SimWeapon.lessVsShields]) holds on a shield that covers its ship unless its ammo is over 75 %, and once held
     * waits for a full magazine; any other non-PD regenerating weapon that runs down to one round waits for a third of
     * its magazine (or 5 rounds).
     */
    var lessVsShields: Boolean = true,
    /**
     * CAT drop-branch ships drop their shield by the frame AI's rule ([org.starficz.combataitweaks.sim.v3.DropRule]:
     * the planner's incoming over the next 3 s must overload the shield, a drop lasts 0.5 s at least and re-arms after
     * 3 s), on the planner's forecast ([org.starficz.combataitweaks.sim.v3.CatPolicy.incoming]); false: vanilla's
     * looser evalDrop, which the frame AI never flew (before 2026-11-19: n63 and n64 drop-branch loss under-predicted
     * ~30 %, agents/ovl64).
     */
    var catDropRule: Boolean = true,
)

/**
 * The vanilla-mimic fleet sim (docs/vanilla-sim-plan.md, v1): one coupled loop where every AI ship decides, moves,
 * fires and takes hits each step, so flux, overloads and vents feed back into what it does next. Translation of
 * obfuscated code (game 0.98.5a-RC4); every rule cites its spec in docs/vanilla-ai/.
 *
 * - Vanilla ships (not in [Snapshot.cat]): BasicShipAI's target picker and maneuver choice, the strafe maneuver's
 *   hold, press, back-off and flee, its orbit strafing and broadside facing, vanilla's engine physics, the vent module.
 * - CAT ships fly the current fleet model's paths under their commit schedules ([World.fleet]) and vent on schedule.
 * - Everyone fires by autofire ([Volley]) on their live flux and takes hits through [DefenseResolver.Stepper].
 *
 * v1 leaves out: shield coverage of second threats, the safe-vent hold, the escape-heading gaps, collision avoidance,
 * point defense against missiles (a launched missile lands as one hit after its flight), shots in flight at the
 * snapshot, ship systems' damage, modules' own hits.
 */
class VanillaSim(
    private val snap: Snapshot, private val p: VanillaSimParams = VanillaSimParams(),
    /**
     * Paths for CAT ships in place of the current model's (the detached runner's oracle: their real paths from the
     * trace), to tell motion errors from damage-model errors. Null: the current model's paths.
     */
    private val catPaths: Map<String, Timeline>? = null,
    /** The batch's world when the caller has it (the commit plan): not rebuilt per run. */
    private val world: World? = null,
    /** Only these owners' ships fire (the commit plan's doom and vent checks: the enemies); null: everyone. */
    private val firing: Set<Int>? = null,
    /** The detached runner's per-shot fire audit ([FireAudit]); null everywhere else (no effect on the run). */
    private val audit: FireAudit? = null,
    /** CAT ships' shield-drop windows: id -> [a0, b0, a1, b1, ...] s, shield down from a to b ([ShieldWindows]). */
    private val shieldPolicy: Map<String, FloatArray> = emptyMap(),
    /**
     * v3 (docs/v3-design.md §5): CAT ships move inside the loop under this policy, steered by [Steer] on their
     * closest enemy, instead of flying [World.fleet]'s paths. Null: the old way.
     */
    private val catPolicy: CatPolicy? = null,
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
                 val rawByDel: Map<String, FloatArray> = emptyMap())

    /**
     * [run] as the commit plan reads a fleet forecast ([FleetResult]): every ship with defences ([resolve] only,
     * when given), the raw damage each shooter put on it, and everyone's paths and targets.
     */
    fun fleet(resolve: Set<String>? = null): FleetResult {
        val r = run()
        val ships = LinkedHashMap<String, FleetShip>()
        for ((id, x) in r) {
            if (resolve != null && id !in resolve) continue
            val d = x.defense ?: continue
            val o = x.outcome ?: continue
            ships[id] = FleetShip(d, o, x.rawBy)
        }
        val tls = HashMap<String, Timeline>()
        val targets = HashMap<String, Array<String?>>()
        for ((id, x) in r) { tls[id] = x.timeline; x.targets?.let { targets[id] = it } }
        for (a in agents) for ((mid, mt) in a.moduleTls) tls[mid] = mt
        return FleetResult(ships, FleetMotion(tls, targets))
    }

    private val steps = snap.params.steps
    private val inputs = snap.fullInputs()

    private inner class Agent(val ship: SimShip, val index: Int) {
        val id = ship.id
        /** 31^|id| (Int arithmetic): [rollHash]'s step over this id. */
        val idPow31 = id.fold(1) { acc, _ -> acc * 31 }
        val owner = ship.owner
        val cat = id in snap.cat
        val info = snap.vanilla[id]
        val def = inputs.defenses[id]
        val shooter = inputs.shooterById[id]
        val ranges = info?.let { VanillaRanges(it, ship.collisionRadius) }
        val body = Body(ship)
        /**
         * Engine limits without a system, this step: with or without the zero-flux boost ([boostTick]); [lim] is this
         * step's with its mobility system's effect.
         */
        val boostOnAtCapture = ship.maxSpeed > ship.cruiseSpeed + 1f
        val boostSpeed = if (ship.zeroFluxBoost >= 0f) ship.zeroFluxBoost else if (boostOnAtCapture) ship.maxSpeed - ship.cruiseSpeed else 0f
        /**
         * The boost's turn rate: vanilla adds a flat 10 (x zero_flux_boost_turn_rate_bonus_mult) before the turn-rate
         * multipliers (_c85.java:482), so a ship with its turning cut gains less; capped at half the captured rate (a
         * flat -10 sent a slowed ship's rate negative: n48 seed 4).
         */
        val boostTurn = if (boostOnAtCapture) min(BOOST_TURN, 0.5f * ship.maxTurnRate) else BOOST_TURN
        /** Older snapshots: a mobility system on at the capture is divided out of the engine stats ([SimShip.engineClean]). */
        val cruiseLim = EngineLimits(ship.cruiseSpeed, ship.acceleration, ship.deceleration, ship.hullClass.strafeFactor,
            ship.turnAcceleration, ship.maxTurnRate - if (boostOnAtCapture) boostTurn else 0f).let { raw ->
            if (ship.engineClean || !p.stripCapturedSystem || Tuning.fleetSystems < 0.5f) raw
            else ship.system?.let { s -> mobilityKind(s)?.let { k -> MobilityRun(s, k, 0f).unapply(raw) } } ?: raw
        }
        val boostedLim = EngineLimits(cruiseLim.maxSpeed + boostSpeed, cruiseLim.acceleration, cruiseLim.deceleration,
            ship.hullClass.strafeFactor, cruiseLim.turnAcceleration, cruiseLim.maxTurnRate + if (boostSpeed > 0f) boostTurn else 0f)
        /** Seconds at zero flux with no rise (vanilla: the boost comes on after 1 s); on at the capture: already past it. */
        var zeroFor = if (boostOnAtCapture) BOOST_DELAY else 0f
        var baseLim = if (boostOnAtCapture) boostedLim else cruiseLim
        var lim = baseLim
        val tl = Timeline(steps)
        /** Where an omni shield points per step, filled as the fire comes in ([FireControl.omniFacingAt]). */
        val omni = FloatArray(steps) { Float.NaN }
        /** Its omni shield's facing now (vanilla's aim, turned at the shield's rate); NaN: not set yet. */
        var omniNow = Float.NaN
        /** Its weapons as vanilla's threat evaluator weighs them: (range, size weight S1 M2 L4) pairs. */
        val threatWeapons: FloatArray = (shooter?.weapons ?: emptyList()).filter { !it.pd }.let { ws ->
            FloatArray(ws.size * 2) { k -> if (k % 2 == 0) ws[k / 2].range else when (ws[k / 2].size) { 3 -> 4f; 2 -> 2f; else -> 1f } }
        }
        /** [threatWeapons]' ranges x 1.05 (omniAim's reach test), longest first, and the running sums of their weights. */
        val threatReach: FloatArray
        val threatCum: FloatArray
        init {
            val order = (0 until threatWeapons.size / 2).sortedByDescending { threatWeapons[2 * it] * 1.05f }
            threatReach = FloatArray(order.size) { threatWeapons[2 * order[it]] * 1.05f }
            threatCum = FloatArray(order.size)
            var sum = 0f
            for (q in order.indices) { sum += threatWeapons[2 * order[q] + 1]; threatCum[q] = sum }
        }
        /** Its modules' paths, filled each step from its own ([SimShip.moduleOffsetDist] etc.). */
        val modules = snap.ships.filter { it.isModule && it.parentId == id }.toTypedArray()
        val moduleTls = modules.associate { it.id to Timeline(steps) }
        val stepper = def?.let {
            DefenseResolver(it, inputs.rules, tl, omni, moduleTls, spreadHits = p.spreadHits)
                .Stepper(ShieldPlan.NORMAL, null, id in snap.cat,
                    if (catPolicy != null) (if (id in snap.cat) catPolicy.ventAt(id) else NEVER) else snap.schedules[id]?.ventAt ?: NEVER,
                    // the game vents a CAT ship only from Judge.NO_FLUX (the vent test's gate)
                    if (catPolicy != null && p.emptyVentKeepsRetreat) Judge.NO_FLUX else 0f)
        }
        // its mobility system (the pursuer's rules, plan section 5.4): on until, ready at
        var sysActiveUntil = ship.system?.activeLeft ?: 0f
        var sysReadyAt = ship.system?.readyIn ?: Float.MAX_VALUE
        val personality = info?.personality ?: "steady"
        /** Its strafe's back-off thresholds ([BackOffTraits.forPersonality]), once (it boxed three floats per strafe step). */
        val backOffTraits = BackOffTraits.forPersonality(personality)
        val reckless = info?.recklessMode == true
        val aggressive = reckless || personality == "aggressive"
        val defensive = personality == "steady" || personality == "cautious" || personality == "timid"
        /** DO_NOT_BACK_OFF: captured (all horizon), or set for 5 s by its burn drive's long dash (A.java:570). */
        val doNotBackOffFlag = info?.flags?.contains("DO_NOT_BACK_OFF") == true
        var doNotBackOffUntil = -1f
        fun doNotBackOff(time: Float) = doNotBackOffFlag || time < doNotBackOffUntil
        val phase = (hash(id) % 1000) / 1000f
        /** Its quantum disruptor (AcausalDisruptorStats, ai/system/While.java); null: none. */
        val disruptor = if (Tuning.fleetSystems >= 0.5f && p.modelDisruptor) ship.system?.takeIf { isDisruptor(it) }?.let { Disruptor(it) } else null
        /** Its damper field (systems.md §3); null: none. */
        val damper = if (Tuning.fleetSystems >= 0.5f && p.modelDamper) ship.system?.takeIf { isDamper(it) }?.let { Damper(it) } else null
        /** Its phase displacer (systems.md §10); null: none (or the hint model when [VanillaSimParams.modelDisplacer] is off). */
        val disp = if (Tuning.fleetSystems >= 0.5f && p.modelDisplacer) ship.system?.takeIf { isDisplacer(it) }?.let { Displacer(it, phase) } else null
        /** Its mobility system under the per-system model ([MobilityRun]); null: none, or the older hint model. */
        val mob = if (Tuning.fleetSystems >= 0.5f) ship.system?.let { s -> mobilityKind(s)?.let { MobilityRun(s, it, phase) } } else null
        /** ~5 s averages for the jets AI: the share of time backing off, the hard flux level's slope (per second). */
        var backOffAvg = 0f
        var hardSlope = 0f
        var lastHardLvl = ship.hardFluxLevel
        /** Seconds its angular velocity has stayed under max(5, turn acceleration / 2) (the burn AI's `settled`). */
        var settledFor = 0f
        /** The burn drive is holding its shield down (noShield). */
        var mobShieldHeld = false

        // decisions
        var target = -1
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
        /** The escape heading (movement.md §4.7): its direction (NaN: none), when it's next due, the back-off it was for. */
        var escapeCentre = Float.NaN
        var escapeWidth = 0f
        var escapeNext = -1f
        var escapeFor = false
        var highT = 0f
        var nextVentCheck = 0.5f * phase
        /** DO_NOT_VENT set by its displacer AI's highThreat (sim time it lasts until). */
        var doNotVentUntil = -1f
        var backOffFlagUntil = if (info?.flags?.contains("BACK_OFF") == true) 0.5f else -1f
        /**
         * The engine's "corner cheese" stand-off (CombatEngine.checkCornerCheese, oO0O.java:303-322): its target sits in
         * a map corner, so it gets BACK_OFF + BACK_OFF_MIN_RANGE 3,700 every second; kept all horizon against that
         * target (the sim dropped BACK_OFF after 0.5 s and closed: n49 seed 1, 153 of 296 snapshots).
         */
        val cornerTarget = if (info?.flags?.contains("STANDING_OFF_VS_SHIP_ON_MAP_BORDER") == true) ship.maneuverTargetId else null
        var lastDamage = -99f
        /** Backing off this step (no ship-AI missile volleys then: DO_NOT_USE_FLUX). */
        /**
         * Backing off: the strafe's result each step; at the start, the captured BACKING_OFF flag (the "backing off
         * now" state; the sim used to read only BACK_OFF, the cause, so ships really retreating started advancing and
         * burned their drives at distant targets: n48 seed 1, the Mora's predicted death).
         */
        var backingOff = p.captureBackingOff && info?.flags?.contains("BACKING_OFF") == true
        /** Vanilla's ship statistics (obf combat/entities/oooO.java), sampled every ~1 s: BACKING_OFF, nearest-enemy edge distance. */
        val backingHist = StatHistory(20)
        val nearestHist = StatHistory(20)
        var nextStat = 0f
        /** Its maneuver is the pursuit (the PURSUING flag): set by the maneuver pick. */
        var pursuing = info?.flags?.contains("PURSUING") == true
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
        val baseTm: Float = info?.phase?.let { ph ->
            if (ph.baseTimeMult > 0f) ph.baseTimeMult else if (ph.phasedNow && ship.timeMult > 1.05f) ship.timeMult / 3f else ship.timeMult
        } ?: ship.timeMult
        val phasedTm: Float = info?.phase?.let { ph -> if (ph.phasedTimeMult > 0f) ph.phasedTimeMult else baseTm * 3f } ?: ship.timeMult
        fun tm(): Float = if (info?.phase == null || !p.phaseDilation) ship.timeMult else if (phased) phasedTm else baseTm
        /** The phased top-speed cut in the captured top speed (a snapshot taken phased), else 1. */
        val capturedPhaseSpeedMult = if (info?.phase?.phasedNow == true) phaseSpeedMult(ship.hardFluxLevel) else 1f
        /** Vanilla's attack uncloak waits rand(2-8) s since the last one (shields.md §4; unknown before: from the snapshot). */
        var attackUncloakRef = 0f
        var attackUncloakGap = 2f + 6f * ((hash(ship.id + "uncloak") % 1000) / 1000f)
        var phaseLatch = false
        var phaseToggleAt = -99f
        var uncloakedAt = -99f
        var nextPhaseCheck = 0f
        /** [VanillaSimParams.catShieldRule]: when its shield was last wanted up after being down, and the last hit's time. */
        var raisedAt = -99f
        var lastHitAt = -99f
        /** [VanillaSimParams.catDropRule]: the drop branch's latch, on the sim's clock. */
        val dropLatch = DropRule.Latch()
        /**
         * Raw landed per source, accumulated in place ([rawByAcc]: one float each; a boxed Float per hit before) and
         * copied out as [rawBy] when the run ends, in the accumulator's order (the same key set and insertion history,
         * so the same iteration order).
         */
        val rawByAcc = HashMap<String, FloatArray>()
        val rawBy = HashMap<String, Float>()
        /** [rawBy] split by delivery (projectile, missile, beam): the replay's dealt audit. */
        val rawByDel = HashMap<String, FloatArray>()
        val targets = arrayOfNulls<String>(steps)
        val raw = FloatArray(steps)
        var rawSum = 0f
        val rawAll = FloatArray(steps)
        var rawAllSum = 0f
        /** Shield AI: when flux went over 0.5 (for the omni high-flux drop), the last threat signal, held down. */
        var flux50Since = -1f
        /** Shield flux of the hits that landed in each of the last [SHIELD_RATE_STEPS] steps (a ring), and this step's. */
        val shieldIn = FloatArray(SHIELD_RATE_STEPS)
        var shieldInNow = 0f
        var lastThreat = -99f
        /** SAFE_VENT from the vent module, until; shield coverage of the biggest other threat. */
        var safeVentUntil = -1f
        var covers = true
        var lastHull = def?.hull ?: 0f
        val vents = ArrayList<Float>()
        var wasVenting = def?.isVenting == true

        fun flux() = stepper?.let { it.flux / max(1f, it.maxFlux) } ?: 0f
        fun hard() = stepper?.let { it.hardFlux / max(1f, it.maxFlux) } ?: ship.hardFluxLevel
        fun fluxAvailable() = stepper?.let { it.maxFlux - it.flux } ?: 0f
        fun overloadLeft() = stepper?.overloadLeft ?: 0f
        fun venting() = stepper?.venting == true
        fun ventLeft() = stepper?.ventLeft ?: 0f
        fun down() = overloadLeft() > 0f || venting()
        fun disabled(ovl: Float, vent: Float) = overloadLeft() > ovl || (venting() && ventLeft() > vent)
        fun threatRange() = info?.threatRange ?: max(300f, ship.weaponReach)
        fun ord() = when (ship.hullClass) {
            HullClass.FIGHTER -> 1; HullClass.FRIGATE -> 2; HullClass.DESTROYER -> 3; HullClass.CRUISER -> 4
            HullClass.CAPITAL -> 5; HullClass.OTHER -> 2
        }
        fun weight() = when (ship.hullClass) {
            HullClass.FIGHTER, HullClass.FRIGATE, HullClass.OTHER -> 1f; HullClass.DESTROYER -> 2f
            HullClass.CRUISER -> 4f; HullClass.CAPITAL -> 8f
        }
    }

    /**
     * The ships (no fighters, no modules), by index. An array, not a list (perf, 2026-11-19): the run loop walks it a
     * dozen times per step, and with run() too big for the JIT to inline every list iterator, each walk allocated an
     * ArrayList iterator (18 % of the planner's allocation in a game, n66 seed 1).
     */
    private val agents: Array<Agent> = snap.ships.filter { !it.isFighter && !it.isModule }
        .mapIndexed { k, s -> Agent(s, k) }.toTypedArray()

    private fun hash(s: String) = ((if (p.rollSalt == 0) s.hashCode() else (s + "#" + p.rollSalt).hashCode()).toLong() and 0x7fffffffL)

    /**
     * [hash] of `a.id + t.id + x + i` (the attack module's missile roll) without building the string: String.hashCode
     * composes (h(uv) = h(u) x 31^|v| + h(v), in Int arithmetic), so the same value (perf: the concatenation and its
     * hashing per target x missile type x evaluation were ~4 % of the sim's CPU).
     */
    private fun rollHash(a: Agent, t: Agent, x: Int, i: Int): Long {
        var h = a.id.hashCode() * t.idPow31 + t.id.hashCode()
        h = hashDigits(h, x)
        h = hashDigits(h, i)
        if (p.rollSalt != 0) h = hashDigits(31 * h + '#'.code, p.rollSalt)
        return h.toLong() and 0x7fffffffL
    }

    /** String hash [h] continued over the decimal digits of [v] (as `"" + v` appends them). */
    private fun hashDigits(h0: Int, v: Int): Int {
        var h = h0
        var x = v.toLong()
        if (x < 0) { h = 31 * h + '-'.code; x = -x }
        var div = 1L
        while (div * 10 <= x) div *= 10
        while (div > 0) { h = 31 * h + ('0'.code + (x / div).toInt()); x %= div; div /= 10 }
        return h
    }

    /** A fighter: it flies with its wing around its carrier's target (World's wing rule) and fires at it. */
    private inner class Fighter(val ship: SimShip) {
        val body = Body(ship)
        val lim = EngineLimits(ship)
        val tl = Timeline(steps)
        val carrier = agents.firstOrNull { it.id == ship.carrierId }
        var target = -1
        /**
         * Its hit points as a target ([VanillaSimParams.fighterTargets]): the captured hull (older snapshots: a
         * typical fighter's, 400, at its hull level); killed, it stops flying and firing until its carrier refills it.
         */
        val maxHp = if (ship.hitpoints > 0f) ship.hitpoints / ship.hullLevel.coerceIn(0.05f, 1f) else FIGHTER_HP
        var hp = if (ship.hitpoints > 0f) ship.hitpoints else FIGHTER_HP * ship.hullLevel.coerceIn(0.05f, 1f)
        var dead = false
        val sink = FireControl(fighterDefense(ship, maxHp), ship.owner, tl)
        val queue = PriorityQueue(compareBy<Hit> { it.time })
        var consumed = 0
        var launchedConsumed = 0
    }

    /**
     * Fighters as targets, each step: their hits land (by kind and delivery, [FIGHTER_TAKEN]; launched missiles after
     * their flight), a fighter at 0 dies (it stops flying, firing and being a target), and each carrier refills one
     * dead fighter of its wings every [FIGHTER_REFILL] s, the first [FIGHTER_REFILL_FIRST] s after a death, at its
     * own position (n57: one per ~5-8 s while short, median ~3 s after a death; agents/fighters57).
     */
    private fun fighterDamage(fighters: Array<Fighter>, i: Int, time: Float, stepEnd: Float, refillAt: HashMap<String, Float>) {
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
                    f.dead = true; s.gone = true; f.queue.clear()
                    val c = f.carrier?.id
                    if (c != null && (refillAt[c] ?: -1f) < time) refillAt[c] = time + FIGHTER_REFILL_FIRST
                }
            }
        }
        // refills: one dead fighter per carrier when its time comes
        for (f in fighters) {
            if (!f.dead) continue
            val c = f.carrier ?: continue
            if (!alive(c)) continue
            val at = refillAt[c.id] ?: continue
            if (time < at) continue
            f.dead = false; f.sink.gone = false; f.hp = f.maxHp
            f.body.x = c.body.x; f.body.y = c.body.y; f.body.vx = c.body.vx; f.body.vy = c.body.vy
            refillAt[c.id] = time + FIGHTER_REFILL
        }
    }

    /** A fighter as a target: no shield, no armor grid (its armor is in [FIGHTER_TAKEN]), its hull. */
    private fun fighterDefense(s: SimShip, hp: Float) = SimDefense(
        shipId = s.id, hullClass = HullClass.FIGHTER, isDrone = false, collisionRadius = s.collisionRadius,
        hitRadius = s.collisionRadius, timeMult = 1f, shield = ShieldKind.NONE, shieldArc = 0f, shieldOffset = 0f,
        shieldOn = false, shieldActiveArc = 0f, unfoldTime = 0f, upkeep = 0f, fluxPerDamage = 1f, shieldDamageTakenMult = 1f,
        shieldKindMult = FloatArray(5) { 1f }, shieldDeliveryMult = FloatArray(3) { 1f }, flux = 0f, hardFlux = 0f,
        maxFlux = 1f, dissipation = 0f, hardFluxDissipationFraction = 0f, ventRate = 1f, isVenting = false,
        overloadLeft = 0f, overloadTimeMod = Bonus.NONE, kindMult = FloatArray(5) { 1f }, deliveryMult = FloatArray(3) { 1f },
        armor = null, rayCells = IntArray(SimDefense.RAYS) { -1 }, hull = hp, maxHull = hp, owner = s.owner,
    )

    /** One shooter's guns: its volley, the hostile sinks it fires at, its flux gate and its damage system's uses. */
    private class Gun(val id: String, val shooter: SimShooter, val tl: Timeline, val volley: Volley,
                      val index: Map<String, Int>, val targets: List<FireControl>, val gate: FluxGate,
                      val ownFlux: ShooterFlux?) {
        var sysNext = max(shooter.systemThreat?.readyIn ?: 0f, shooter.silenceTime)
        /** Its PD weapons' indices, and which are held this step. */
        val pd = shooter.weapons.indices.filter { shooter.weapons[it].pd }.toIntArray()
        /** The least of its PD weapons' hold reaches (range + 50): a live missile within it holds every one. */
        val pdReach = pd.minOfOrNull { shooter.weapons[it].range + 50f } ?: 0f
        val hold = BooleanArray(shooter.weapons.size)
        /**
         * Missiles the ship AI fires itself, never on autofire: STRIKE, limited to 20 rounds or fewer, or not aimable
         * (DO_NOT_AIM / GUIDED_POOR, missile-fire.md §1 eligible(): n46 seed 6, an Executor's Locusts autofired 12k in
         * 10 s in the sim).
         */
        val manual = shooter.weapons.indices.filter { k -> shooter.weapons[k].let { w ->
            w.missile != null && (w.strike || w.ammo in 0..20 ||
                w.aimHint == 1 || (w.aimHint == 2 && w.mode == FireMode.GUIDED_MISSILE && w.ammo > 20)) } }.toIntArray()
        val force = BooleanArray(shooter.weapons.size)
        /**
         * The attack module's plan ([attackModule]): its weapons, until when, its target's agent index, whether it is a
         * gun group, and its missile type; the next selection; per missile type, locked out until.
         */
        var plan: List<Int> = emptyList()
        var planUntil = -1f
        var planAgent = -1
        var planGun = false
        var planType: MissileInfo? = null
        var nextEval = 0f
        val lockout = java.util.IdentityHashMap<MissileInfo, Float>()
        var sysUses = shooter.systemThreat?.uses ?: 0
        /** The drone strike's drones (fractional: the next one rebuilding), at most, its AI's next evaluation. */
        val dsMax = shooter.systemThreat?.takeIf { it.isDroneStrike() }?.let { if (it.maxDrones > 0) it.maxDrones else 2 } ?: 0
        var dsDrones = shooter.systemThreat?.takeIf { it.isDroneStrike() }?.let { if (it.drones >= 0) it.drones.toFloat() else dsMax.toFloat() } ?: 0f
        var dsNextEval = 0f
        /** The EMP AI's next evaluation. */
        var empNextEval = 0f
        /** Per target: an ally blocks the line (friendly-fire hold), and the target's agent index (-1: none). */
        val blocked = BooleanArray(targets.size)
        var targetAgent: IntArray? = null
        /** Regenerating-ammo weapons ([VanillaSimParams.lessVsShields]) and their latches (true: may start firing). */
        val regen = shooter.weapons.indices.filter { k -> shooter.weapons[k].let { w ->
            w.ammo >= 0 && w.maxAmmo in 1..100000 && w.ammoPerSecond > 0f && (w.lessVsShields || !w.pd) && w.missile == null } }.toIntArray()
        val regenOk = BooleanArray(shooter.weapons.size) { true }
    }

    fun run(): Map<String, Result> {
        // a snapshot replay runs under its game's tuning; in the game (no settings) the live tuning stands
        if (snap.settings.isNotEmpty()) Tuning.apply(snap.settings)
        SimDebug.firedByWeapon.clear()
        if (SimDebug.ship != null && catPolicy != null) SimDebug.out("  sim: CAT vents now " +
            snap.cat.filter { catPolicy.ventAt(it) <= 0f }.joinToString(",") { it.take(8) } + "; retreat " +
            snap.cat.joinToString(" ") { "${it.take(4)}@${catPolicy.retreatAt(it).let { r -> if (r >= NEVER) "-" else "%.1f".format(r) }}" })
        val catMotion = if (catPolicy == null && snap.cat.isNotEmpty()) (world ?: snap.world()).fleet(snap.cat, schedules = snap.schedules) else null
        val fighters = snap.ships.filter { it.isFighter }.map { Fighter(it) }.toTypedArray()
        val agentById = agents.associateBy { it.id }
        val fighterById = fighters.associateBy { it.ship.id }

        // fire: a sink per ship with defences, each shooter's volley over the hostile ones
        val sinkOf = LinkedHashMap<String, FireControl>()
        for (a in agents) if (a.def != null) sinkOf[a.id] = FireControl(a.def, a.owner, a.tl)
        // the fire audit: what each shooter fired (projectiles, missiles) and what of it landed, per step
        val firedBy = HashMap<String, FloatArray>()
        val landedBy = HashMap<String, FloatArray>()
        // every delivery, beams included (v3's trade rule and vent gaps)
        val dealtAllBy = HashMap<String, FloatArray>()
        for (sink in sinkOf.values) { sink.firedBy = firedBy; sink.audit = audit }
        val hostile = HashMap<Int, List<FireControl>>()
        // fighters are targets too ([VanillaSimParams.fighterTargets]): vanilla's autofire takes them by least turn
        // when the ship target is out of a weapon's range or arc (gunnery.md §5)
        if (p.fighterTargets) for (f in fighters) { f.sink.firedBy = firedBy; f.sink.audit = audit }
        fun hostileTo(owner: Int) = hostile.getOrPut(owner) {
            sinkOf.values.filter { it.target.owner != owner } +
                (if (p.fighterTargets) fighters.filter { it.ship.owner != owner && it.ship.owner in 0..1 }.map { it.sink } else emptyList())
        }
        // ship-aimed shots blocked by the target side's fighters on the line of fire (n57: one fighter within 70 of the
        // line took 10-16 %, two or three ~40 %, four or more ~60 %; agents/fighters57)
        if (p.fighterTargets && fighters.isNotEmpty()) for (sink in sinkOf.values) sink.blocking = { owner, fx, fy, i ->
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
        val guns = ArrayList<Gun>()
        fun gun(id: String, owner: Int, tl: Timeline, def: SimDefense?, gate: FluxGate?) {
            val sh = inputs.shooterById[id] ?: return
            if (firing != null && owner !in firing) return
            if (sh.weapons.isEmpty() && sh.systemThreat == null) return
            val targets = hostileTo(owner)
            if (targets.isEmpty()) return
            val v = Volley(sh, tl, targets, -1,
                if (!p.fireDiscipline) null else def?.let {
                    FireDiscipline(it.hullClass, it.dissipation, it.upkeep, vanilla = p.vanillaAutofire,
                        shieldless = it.shield == ShieldKind.NONE && snap.vanilla[id]?.phase == null)
                } ?: FireDiscipline(HullClass.OTHER, sh.dissipation, 0f), autoUseSystem = Tuning.fleetSystems >= 0.5f)
            val own = if (gate == null) ShooterFlux(sh, spent = FloatArray(steps)) else null
            v.burstBeamAmmo = p.burstBeamAmmo
            guns += Gun(id, sh, tl, v, targets.withIndex().associate { (k, f) -> f.target.shipId to k }, targets,
                gate ?: own!!, own)
        }
        for (a in agents) gun(a.id, a.owner, a.tl, a.def, a.stepper?.gate)
        for (f in fighters) gun(f.ship.id, f.ship.owner, f.tl, null, null)
        gunOf = guns.associateBy { it.id }
        fighterList = fighters

        // missiles: each target's flights, stepped as its path comes in (guidance, MIRVs, DEMs, its point defense)
        val missiles = HashMap<String, MissileSim>()
        // point defense fleet-wide ([VanillaSimParams.fleetPd]): one PdFire per ship with PD, on its own path, silent
        // while it is dead, venting, overloaded or phased, shared by every missile sim of its side
        val pdOfSide = HashMap<Int, ArrayList<PdFire>>()
        if (p.fleetPd) for (a in agents) {
            val pd = inputs.pointDefense[a.id]?.takeIf { it.weapons.isNotEmpty() } ?: continue
            pdOfSide.getOrPut(a.owner) { ArrayList() } += PdFire(pd, a.tl, null, silent = { !alive(a) || a.down() || a.phased })
        }
        // fighters' PD guns too (n57: ~5-9 % of missile damage taken in carrier fights)
        if (p.fleetPd && p.fighterTargets) for (f in fighters) {
            val sh = inputs.shooterById[f.ship.id] ?: continue
            val ws = sh.weapons.filter { it.pd }.map { w ->
                PdWeapon(w.mountX, w.mountY, w.slotAngle, w.arc, w.turnRate, w.range,
                    if (w.mode == FireMode.BEAM || w.mode == FireMode.BURST_BEAM) PdWeapon.BEAM_SPEED else w.speed,
                    w.spread, w.sustainedDps, 2f)
            }
            if (ws.isNotEmpty()) pdOfSide.getOrPut(f.ship.owner) { ArrayList() } += PdFire(PointDefense(ws, f.ship.collisionRadius), f.tl, null, silent = { f.dead })
        }
        for (a in agents) if (a.def != null) missiles[a.id] = MissileSim(a.def, a.owner, a.tl, pd = inputs.pointDefense[a.id],
            fleetPd = if (p.fleetPd) pdOfSide[a.owner] ?: emptyList() else null)
            .also { it.audit = audit }
        for (m in inputs.missiles) missiles[m.targetId ?: continue]?.launch(m)
        // projectiles already in flight at the snapshot: position, velocity and time left (shotsInFlight)
        val shots = if (p.shotsInFlight) inputs.shots.map { floatArrayOf(it.x, it.y, it.timeLeft) }.toMutableList() else ArrayList()
        val shotInfo = if (p.shotsInFlight) inputs.shots.toMutableList() else ArrayList()

        val queues = HashMap<String, PriorityQueue<Hit>>()
        // projectiles' aim points (leadMiss), by hit
        val aim = java.util.IdentityHashMap<Hit, FloatArray>()
        fun queue(id: String) = queues.getOrPut(id) { PriorityQueue(compareBy<Hit> { it.time }) }
        // looked up once per run (perf): each sink's ship, missiles, queue and how far its lists have been taken
        val sinkIds = sinkOf.keys.toTypedArray()
        val sinkList = sinkOf.values.toTypedArray()
        val sinkAgent = Array(sinkIds.size) { agentById[sinkIds[it]]!! }
        val sinkMissiles = Array(sinkIds.size) { missiles[sinkIds[it]]!! }
        val sinkQueue = Array(sinkIds.size) { queue(sinkIds[it]) }
        val consumed = IntArray(sinkIds.size)
        val launchedConsumed = IntArray(sinkIds.size)
        val missileConsumed = IntArray(sinkIds.size)
        val queueOf = Array(agents.size) { queues[agents[it].id] }
        // each gun's ship; the missile sims in the map's order with their target's owner (the PD hold)
        val gunAgent = Array(guns.size) { agentById[guns[it].id] }
        val gunFighter = Array(guns.size) { fighterById[guns[it].id] }
        // per gun, per agent index: that agent's index in the gun's targets, or -1
        val gunIndex = Array(guns.size) { gk -> IntArray(agents.size) { k -> guns[gk].index[agents[k].id] ?: -1 } }
        val missileEntries = missiles.entries.toList()
        val missileSims = Array(missileEntries.size) { missileEntries[it].value }
        val missileOwner = Array(missileEntries.size) { agentById[missileEntries[it].key]?.owner }
        // per step, per side: the live missiles flying at its ships (launches and flights only move after the guns)
        val liveByOwner = HashMap<Int, FloatList>()
        var liveAt = -1
        fun liveFor(own: Int, i: Int): FloatList {
            if (liveAt != i) { liveByOwner.clear(); liveAt = i }
            return liveByOwner.getOrPut(own) {
                FloatList().also { l -> for (mk in missileSims.indices) if (missileOwner[mk] == own) missileSims[mk].liveTo(l) }
            }
        }
        var stepNow = 0
        missileXY = { own -> liveFor(own, stepNow) }
        // vanilla's missile-threat count for a ship: every hostile live missile (those flying at its side's ships)
        missileThreats = { a, within ->
            var n = 0
            val armor = a.def?.armor?.rating ?: 0f
            val hull = a.stepper?.hull ?: 0f
            for (mk in missileSims.indices) if (missileOwner[mk] == a.owner)
                n += missileSims[mk].threatCount(a.body.x, a.body.y, a.body.vx, a.body.vy, armor, hull, within)
            n
        }
        val missileOfAgent = Array(agents.size) { missiles[agents[it].id] }
        missileEtaAt = { a -> missileOfAgent[a.index]?.minEta(a.body.x, a.body.y, a.body.vx, a.body.vy) ?: Float.MAX_VALUE }
        missileHeavy = { a, range ->
            var n = 0
            for (mk in missileSims.indices) if (missileOwner[mk] == a.owner) n += missileSims[mk].heavyCount(a.body.x, a.body.y, range)
            n
        }
        // CAT ships' paths and targets, the oracle's paths
        val catTl = Array(agents.size) { k -> agents[k].id.let { catPaths?.get(it) ?: catMotion?.timelines?.get(it) } }
        val catFlies = BooleanArray(agents.size) { k -> agents[k].cat && (catPaths?.get(agents[k].id) != null || catMotion != null) }
        val oraclePath = Array(agents.size) { k -> if (agents[k].cat) null else catPaths?.get(agents[k].id) }
        val catTargets = Array(agents.size) { k ->
            if (!agents[k].cat) null else if (catPolicy != null) arrayOfNulls<String>(steps) else catMotion?.targetOf?.get(agents[k].id)
        }
        val steer = catPolicy?.let { CatSteering(it, catPaths) }
        steering = steer
        // the drop branch's ships by agent index (the policy's set looked up once, not per ship per step)
        val steerDrops = BooleanArray(agents.size) { catPolicy?.drops(agents[it].id) == true }

        // each defended ship's landing callback for its stepper, built once (perf, 2026-11-19: a capturing lambda per
        // ship per step was ~7 % of the planner's allocation); landEnd / landStep are this step's end and index
        var landEnd = 0f
        var landStep = 0
        val landing = Array<(() -> Hit?)?>(agents.size) { k ->
            val a = agents[k]
            val st = a.stepper
            if (st == null) null else {
                val q = queueOf[k]
                val hr = a.def?.hitRadius ?: a.ship.collisionRadius
                val f: () -> Hit? = {
                    var next: Hit? = null
                    while (q != null && q.isNotEmpty() && q.peek().time < landEnd) {
                        val h = q.poll()
                        val pt = aim.remove(h)
                        // a projectile lands only if the target is where it was aimed (within its hit radius)
                        if (pt != null && length(a.body.x - pt[0], a.body.y - pt[1]) > hr) { audit?.leadMiss(h); continue }
                        a.lastHitAt = landEnd
                        a.rawByAcc.getOrPut(h.sourceId) { FloatArray(1) }[0] += h.damage
                        a.rawByDel.getOrPut(h.sourceId) { FloatArray(3) }[when (h.delivery) { Delivery.MISSILE -> 1; Delivery.BEAM -> 2; else -> 0 }] += h.damage
                        a.shieldInNow += st.shieldFluxOf(h)
                        a.rawAllSum += h.damage
                        dealtAllBy.getOrPut(h.sourceId) { FloatArray(steps) }[landStep] += h.damage
                        if (h.delivery != Delivery.BEAM) {
                            a.rawSum += h.damage
                            landedBy.getOrPut(h.sourceId) { FloatArray(steps) }[landStep] += h.damage
                            audit?.landed(h, landStep, steps, st.shieldUp, a.id)
                        }
                        next = h
                        break
                    }
                    next
                }
                f
            }
        }
        // per carrier: when it next refills a dead fighter ([fighterDamage])
        val refillAt = HashMap<String, Float>()
        // the step loop's phases as local functions (perf, 2026-11-19): written inline, run() was 11.3k bytes of
        // bytecode, over HotSpot's 8,000-byte HugeMethodLimit, so the JIT never compiled it and the whole step loop
        // ran in the interpreter (57 % of the planner's CPU was "self time" in run()). Pure code motion: same order.
        /** Mobility ticks, decisions and movement, fighters, and this step's paths. */
        fun moveStep(i: Int, time: Float) {
            for (a in agents) { boostTick(a); a.mob?.let { tickMobility(a, it) } ?: run { a.lim = a.baseLim } }
            for (a in agents) a.disp?.let { ds ->
                ds.regen(DT * a.tm())
                if (ds.jumpAt >= 0f && time >= ds.jumpAt) { a.body.x = ds.destX; a.body.y = ds.destY; ds.jumpAt = -1f }
            }
            // decisions and movement
            for (a in agents) {
                if (steer != null && steer.steers(a)) {
                    steer.move(a, i, time)
                    catTargets[a.index]!![i] = steer.targetId(a)
                } else if (catFlies[a.index]) {
                    val ctl = catTl[a.index] ?: continue
                    val px = a.body.x; val py = a.body.y
                    a.body.x = ctl.x[i]; a.body.y = ctl.y[i]; a.body.facing = ctl.facing[i]
                    a.body.vx = (a.body.x - px) / DT; a.body.vy = (a.body.y - py) / DT
                } else if (a.info != null) {
                    decide(a, time)
                } else {
                    Motion.step(a.body, a.lim, 0f, 0f, true, DT)
                }
                // the runner's oracle for vanilla ships too: it still decides (targets, vents), but flies its real path
                oraclePath[a.index]?.let { ctl ->
                    val px = a.body.x; val py = a.body.y
                    a.body.x = ctl.x[i]; a.body.y = ctl.y[i]; a.body.facing = ctl.facing[i]
                    a.body.vx = (a.body.x - px) / DT; a.body.vy = (a.body.y - py) / DT
                }
            }
            if (fighters.isNotEmpty()) fillFighterFoes()
            for (f in fighters) if (!f.dead) flyFighter(f) else Motion.step(f.body, f.lim, 0f, 0f, true, DT)
            for (a in agents) {
                a.targets[i] = if (a.cat) catTargets[a.index]?.get(i) else a.target.takeIf { it >= 0 }?.let { agents[it].id }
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
            for (f in fighters) {
                f.tl.x[i] = f.body.x; f.tl.y[i] = f.body.y; f.tl.facing[i] = f.body.facing
                if (i == 0 && steps > 1) { f.tl.x[1] = f.body.x + f.body.vx * DT; f.tl.y[1] = f.body.y + f.body.vy * DT }
            }
        }
        /** Every gun fires on live flux; damage systems. */
        fun fireStep(i: Int, time: Float) {
            // fire on live flux; a damage system on the ship's target when it is in its range and arc
            for (gk in guns.indices) {
                val g = guns[gk]
                val a = gunAgent[gk]
                val gf = gunFighter[gk]
                if (gf != null && gf.dead) continue
                // the ship's target as an index into the gun's targets (by agent index: no id lookup per step)
                g.volley.shipTarget = when {
                    a == null -> gf?.target?.takeIf { it >= 0 }?.let { gunIndex[gk][it] } ?: -1
                    // a steered ship's target by index (what catTargets holds as its id this step; no map lookup)
                    a.cat && steer != null && steer.steers(a) -> steer.targetIndex(a).let { if (it >= 0) gunIndex[gk][it] else -1 }
                    a.cat -> catTargets[a.index]?.get(i)?.let { g.index[it] } ?: -1
                    else -> a.target.takeIf { it >= 0 }?.let { gunIndex[gk][it] } ?: -1
                }
                // a phase ship's time mult follows its cloak: its guns, flux and defence run at it this step
                if (a != null && a.info?.phase != null) {
                    val tm = a.tm()
                    g.volley.timeMult = tm; g.ownFlux?.timeMult = tm; a.stepper?.tm = tm
                }
                g.ownFlux?.tick(i)
                if (p.pdMissilesFirst && g.pd.isNotEmpty()) {
                    val me = a?.body ?: gf?.body
                    val own = a?.owner ?: gf?.ship?.owner
                    if (me != null && own != null) {
                        // the nearest live hostile missile: flying at this side's ships (as MissileSim.nearestLive
                        // over each of them: the min squared distance, one sqrt)
                        val xy = liveFor(own, i)
                        var best2 = Float.POSITIVE_INFINITY
                        var xk = 0
                        // a missile already within every PD weapon's hold reach settles all of them (the nearest can
                        // only be nearer): stop there (exact: the same holds as the full scan; perf, a full scan per
                        // PD ship per step over every live missile was ~7 % of the planner's CPU, n66)
                        val allIn = g.pdReach
                        val allIn2 = allIn * allIn
                        val mx = me.x; val my = me.y
                        while (xk < xy.size) {
                            val dx = xy[xk] - mx; val dy = xy[xk + 1] - my
                            best2 = min(best2, dx * dx + dy * dy)
                            xk += 2
                            if (best2 <= allIn2 && sqrt(best2) <= allIn) break
                        }
                        val near = if (best2 == Float.POSITIVE_INFINITY) Float.MAX_VALUE else sqrt(best2)
                        val hold = g.hold
                        for (k in g.pd) hold[k] = near <= g.shooter.weapons[k].range + 50f
                        g.volley.hold = hold
                    }
                }
                // the attack module (one plan: a missile volley or switched-off guns), forced on for the plan it
                // chooses; missiles the ship AI fires itself are held off autofire otherwise
                val msl = p.shipMissileAI && a != null && g.manual.isNotEmpty()
                val gunsOn = p.manualGuns && a != null && a.info != null
                if (a != null && (msl || gunsOn)) {
                    attackModule(g, a, time, i, msl, gunsOn)
                    if (msl) { for (k in g.manual) { g.hold[k] = !g.force[k] }; g.volley.hold = g.hold }
                    g.volley.force = g.force
                }
                if (!p.fireMissiles) {
                    for (k in g.shooter.weapons.indices) if (g.shooter.weapons[k].missile != null) g.hold[k] = true
                    g.volley.hold = g.hold
                }
                if (p.lessVsShields && g.regen.isNotEmpty()) regenHolds(g, gf?.body ?: a?.body, i, agentById)
                if (p.friendlyFireHold && a != null) {
                    if ((i + gk) % LOF_STEPS == 0) lineOfFire(g, a, agentById)
                    g.volley.blocked = g.blocked
                    g.volley.holdMissiles = p.missileFfHold
                }
                g.volley.step(i, g.gate)
                SimDebug.ship?.let { pre -> if (a != null && a.id.startsWith(pre) && i % 10 == 0) debugGuns(g, a, time) }
                val threat = g.shooter.systemThreat
                if (Tuning.fleetSystems >= 0.5f && threat != null && a != null && p.droneStrikeAI && threat.isDroneStrike()) {
                    // vanilla's drone strike: one drone per use, rebuilt at the bay's rate; its AI picks the target
                    if (g.dsDrones < g.dsMax) g.dsDrones = min(g.dsMax.toFloat(), g.dsDrones + DT * a.tm() * threat.replacementRate / max(0.1f, threat.droneRefit))
                    if (!g.gate.silenced() && time + DT >= g.sysNext) {
                        val tgt = droneStrikeAI(g, a, time, i, fighters, threat)
                        val ti = if (tgt >= 0) gunIndex[gk][tgt] else -1
                        if (ti >= 0 && g.targets[ti].systemHit(g.shooter, g.tl, i)) {
                            g.dsDrones -= 1f
                            if (threat.fluxPerUse > 0f) a.stepper?.addFlux(threat.fluxPerUse)
                            g.sysNext = time + DT + 0.25f
                            a.sysStarts += time
                        }
                    }
                } else if (Tuning.fleetSystems >= 0.5f && threat != null && a != null && p.empAI && threat.aiType == "EMP") {
                    // vanilla's EMP AI (L.java): its trigger set, not "ready with the target in range"
                    if (!g.gate.silenced() && time + DT >= g.sysNext && time >= g.empNextEval) {
                        g.empNextEval = time + 0.25f + 0.25f * ((hash(a.id + i) % 1000) / 1000f)
                        val tgt = empTrigger(a, fighters)
                        if (tgt != -2) {
                            val st = a.stepper
                            if (threat.fluxPerUse > 0f) st?.addFlux(threat.fluxPerUse)
                            // its arcs (spread over everything in reach in vanilla); the sim lands one on a ship trigger
                            val ti = if (tgt >= 0) gunIndex[gk][tgt] else -1
                            if (ti >= 0) g.targets[ti].systemHit(g.shooter, g.tl, i)
                            // noFiring for IN + ACTIVE + OUT (0.5 + 4 + 0.5 s)
                            val d = a.def
                            if (st != null && d != null && !st.systemOn) st.useSystem(DefenseSystem(5f, 0.5f, d.shieldDamageTakenMult,
                                d.armor?.armorDamageTakenMult ?: 1f, d.armor?.hullDamageTakenMult ?: 1f, d.upkeep, noFiring = true), 5f)
                            g.sysNext = time + DT + threat.cycle
                            a.sysStarts += time
                        }
                    }
                } else if (Tuning.fleetSystems >= 0.5f && threat != null && g.sysUses > 0 && time + DT >= g.sysNext &&
                    (p.genericDroneStrike || !(threat.damage == 1200f && threat.speed == 400f)) &&
                    // systems with their own model (the quantum disruptor) don't also fire as a generic damage system
                    !(p.modelDisruptor && threat.aiType == "ACAUSAL_DISRUPTOR") &&
                    !g.gate.silenced() && g.volley.shipTarget >= 0 &&
                    g.targets[g.volley.shipTarget].systemHit(g.shooter, g.tl, i)) {
                    g.sysUses--
                    g.sysNext = time + DT + threat.cycle
                    a?.sysStarts?.add(time)
                }
            }
        }
        /** Shots in flight, each sink's new hits and missiles, fighters' damage. */
        fun hitStep(i: Int, time: Float, stepEnd: Float) {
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
                    if (qx * qx + qy * qy <= r * r && t < best) { best = t; hitBy = agents[shotCand[c]] }
                }
                st[2] -= DT
                if (hitBy != null) {
                    queue(hitBy.id) += Hit(max(time, info.delay) + best * DT, info.damage, info.hitStrength, info.emp, info.kind,
                        info.delivery, info.softFlux, false, x0, y0, "in flight")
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
                    if (p.leadMiss && h.delivery == Delivery.PROJECTILE && travel > 0f) {
                        aim[h] = floatArrayOf(tgt.body.x + tgt.body.vx * travel, tgt.body.y + tgt.body.vy * travel)
                    }
                    q += h
                }
                consumed[sk] = sink.hits.size
                val ms = sinkMissiles[sk]
                val lf = launchedConsumed[sk]
                for (k in lf until sink.launched.size) ms.launch(sink.launched[k])
                launchedConsumed[sk] = sink.launched.size
                ms.advanceTo(i)
                val mf = missileConsumed[sk]
                for (k in mf until ms.hits.size) q += ms.hits[k]
                missileConsumed[sk] = ms.hits.size
                // an omni shield turns to this step's strongest fire
                val a = tgt
                if (!p.vanillaOmniAim && a.def?.shield == ShieldKind.OMNI) a.omni[i] = sink.omniFacingAt(i, a.def.shieldArc)
            }
            if (p.fighterTargets && fighters.isNotEmpty()) fighterDamage(fighters, i, time, stepEnd, refillAt)
        }
        /** Shield aims, the phase, shield, disruptor and damper AIs, CAT shield rules, burn-drive shields. */
        fun defenceStep(i: Int, time: Float) {
            // omni shields: vanilla's aim (both sides: CAT ships keep vanilla's shield facing)
            if (p.vanillaOmniAim) for (a in agents) if (a.def?.shield == ShieldKind.OMNI && alive(a)) a.omni[i] = omniAim(a)
            // phase cloaks (both sides: vanilla's phase AI runs CAT's too)
            if (p.phaseAi) for (a in agents) if (a.info?.phase != null && a.stepper != null) phaseAi(a, time, queues[a.id])
            // CAT ships with shield-drop windows: down inside them
            if (shieldPolicy.isNotEmpty()) for (a in agents) {
                val pol = shieldPolicy[a.id] ?: continue
                val st = a.stepper ?: continue
                st.shieldDown = ShieldWindows.down(pol, time)
            }
            // vanilla ships' shield AI (shields.md), on this step's threats
            if (p.shieldAi) for (a in agents) if (!a.cat && a.info != null) shieldAi(a, time, queueOf[a.index])
            // the quantum disruptor's AI and hit (CAT ships' too)
            for (a in agents) a.disruptor?.let { dz -> disruptorAI(a, dz, time) }
            // the damper field's AI (CAT ships' too: vanilla's system AI runs under V3ShipAI)
            for (a in agents) a.damper?.let { dm -> damperAI(a, dm, time, queueOf[a.index]) }
            // CAT ships' shields as the frame AI flies them: up only when fire reaches them soon
            if (catPolicy != null && p.catShieldRule) for (a in agents) {
                if (!a.cat || shieldPolicy[a.id] != null) continue
                val st = a.stepper ?: continue
                val up = catShieldUp(a, time, queueOf[a.index])
                if (up && st.shieldDown) a.raisedAt = time
                st.shieldDown = !up
            }
            // v3's drop branch: a CAT ship's shield also comes down by the overload-avoidance rule (frame AI: the same)
            if (catPolicy != null) for (a in agents) {
                if (!a.cat || !steerDrops[a.index]) continue
                val st = a.stepper ?: continue
                if (shieldPolicy[a.id] != null) continue
                st.shieldDown = if (!p.catDropRule) (p.catShieldRule && st.shieldDown) || evalDrop(a, time, queueOf[a.index])
                    // the frame AI's rule: only while the shield would be up, never while overloaded or venting
                    else if ((p.catShieldRule && st.shieldDown) || a.down()) st.shieldDown
                    else a.dropLatch.down(time) { catDrop(a, time, i, queueOf[a.index]) }
            }
            // a burning burn drive has no shield (its spec's noShield); give a CAT ship without windows its shield back
            for (a in agents) {
                val st = a.stepper ?: continue
                val ds = a.disp
                if (ds != null) {
                    if (time < ds.shieldOffUntil) { st.shieldDown = true; a.mobShieldHeld = true }
                    else if (a.mobShieldHeld) { a.mobShieldHeld = false; if (a.cat && shieldPolicy[a.id] == null) st.shieldDown = false }
                    continue
                }
                val run = a.mob ?: continue
                if (run.noShield) { st.shieldDown = true; a.mobShieldHeld = true }
                else if (a.mobShieldHeld) { a.mobShieldHeld = false; if (a.cat && shieldPolicy[a.id] == null) st.shieldDown = false }
            }
        }
        /** Hits land, defences advance. */
        fun landHits(i: Int, time: Float, stepEnd: Float) {
            for (a in agents) {
                val st = a.stepper ?: continue
                st.step(i, landing[a.index]!!)
                if (st.hull < a.lastHull) { a.lastDamage = stepEnd; a.lastHull = st.hull }
                a.shieldIn[i % SHIELD_RATE_STEPS] = a.shieldInNow; a.shieldInNow = 0f
                if (audit != null) {
                    audit.flux.getOrPut(a.id) { FloatArray(steps) }[i] = a.flux()
                    audit.down.getOrPut(a.id) { BooleanArray(steps) }[i] = a.down()
                }
                a.raw[i] = a.rawSum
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
        for (i in 0 until steps) {
            val time = i * DT
            stepNow = i
            steer?.beginStep(i, time)
            moveStep(i, time)
            fireStep(i, time)
            val stepEnd = (i + 1) * DT
            hitStep(i, time, stepEnd)
            defenceStep(i, time)
            landEnd = stepEnd; landStep = i
            landHits(i, time, stepEnd)
        }
        if (SimDebug.ship != null && SimDebug.firedByWeapon.isNotEmpty()) SimDebug.out("  fired by weapon (10 s): " +
            SimDebug.firedByWeapon.entries.sortedByDescending { it.value[1] }.joinToString("; ") { (w, v) ->
                "${w.mode.name.take(6)} ${w.kind.name.take(4)} r%.0f d%.0f: %.0f shots %.0f dmg".format(w.range, w.damage, v[0], v[1]) })
        val out = HashMap<String, Result>()
        for (a in agents) for ((src, acc) in a.rawByAcc) a.rawBy[src] = acc[0]
        for (a in agents) out[a.id] = Result(a.owner, a.tl, a.stepper?.finish(), a.def?.maxFlux ?: 1f, a.vents, a.raw,
            firedBy[a.id], landedBy[a.id], a.rawBy, a.targets, a.def, a.rawAll, dealtAllBy[a.id], a.sysStarts, a.rawByDel)
        for (f in fighters) out[f.ship.id] = Result(f.ship.owner, f.tl, null, 1f, emptyList())
        return out
    }

    /**
     * A fighter (World's wing rule, plan section 5.1): its carrier's target when that is within the wing's range of
     * the carrier, else the nearest enemy ship there, else back to the carrier; it flies at it at full speed.
     */
    private fun flyFighter(f: Fighter) {
        val c = f.carrier
        val range = f.ship.wingRange
        fun inWing(e: Agent) = c == null || length(e.body.x - c.body.x, e.body.y - c.body.y) <= range + e.ship.collisionRadius
        f.target = when {
            c != null && c.target >= 0 && alive(agents[c.target]) && inWing(agents[c.target]) -> c.target
            else -> {
                // the nearest (first on ties, as minByOrNull) without a list per fighter per step
                var best = -1; var bestD = 0f; var bestGuard2 = 0f
                // (the distance first: one no nearer than the best so far can't win, so its wing test is skipped; one
                // clearly farther, its squared distance over the best's x 1.0001, skips the square root too: its
                // distance can't round to the best's or below)
                val own = f.ship.owner
                var foes = if (own == 0 || own == 1) fighterFoes[1 - own] else null
                var nf = if (foes != null) fighterFoeN[1 - own] else agents.size
                // with a carrier: its foes inside this wing's range, once per step for all its fighters (same agent
                // order, so the same nearest; carrier and foes don't move while fighters fly)
                var wingDone = false
                if (foes != null && c != null) {
                    val key = c.index * 2 + (1 - own)
                    var list = wingFoes[key]
                    if (wingStamp[key] != fighterStamp || wingRange[key] != range) {
                        if (list == null) { list = IntArray(agents.size); wingFoes[key] = list }
                        var n = 0
                        for (q in 0 until nf) if (inWing(agents[foes[q]])) list[n++] = foes[q]
                        wingN[key] = n; wingStamp[key] = fighterStamp; wingRange[key] = range
                    }
                    foes = list; nf = wingN[key]; wingDone = true
                }
                for (q in 0 until nf) {
                    val it = if (foes != null) agents[foes[q]] else agents[q]
                    if (foes == null && !(it.owner != own && it.owner in 0..1 && alive(it))) continue
                    val ex = it.body.x - f.body.x; val ey = it.body.y - f.body.y
                    val d2 = ex * ex + ey * ey
                    if (best >= 0 && d2 > bestGuard2) continue
                    val d = sqrt(d2)
                    if (best >= 0 && bestD.compareTo(d) <= 0) continue
                    if (!wingDone && !inWing(it)) continue
                    best = it.index; bestD = d; bestGuard2 = d * d * 1.0001f
                }
                best
            }
        }
        val tx: Float; val ty: Float
        when {
            f.target >= 0 -> { tx = agents[f.target].body.x; ty = agents[f.target].body.y }
            c != null -> { tx = c.body.x; ty = c.body.y }
            else -> { tx = f.body.x; ty = f.body.y }
        }
        val dx = tx - f.body.x; val dy = ty - f.body.y; val d = max(1e-3f, length(dx, dy))
        val v = if (d > 300f) f.lim.maxSpeed else f.lim.maxSpeed * 0.5f
        Motion.steerToVelocity(f.body, f.lim, dx / d * v, dy / d * v, DT)
        Motion.turnToward(f.body, f.lim, angleOf(dx, dy), DT)
    }

    /**
     * The live ships of each side (0, 1) in agent order, filled before the fighters fly each step: what flyFighter's
     * nearest-enemy scan keeps (owner the other side, alive), so it walks only those (perf: 38 fighters x every ship x
     * every step, n66 seed 1). Nothing changes hull while the fighters fly.
     */
    private val fighterFoes = Array(2) { IntArray(agents.size) }
    private val fighterFoeN = IntArray(2)
    /** Per (carrier, foe side): its foes in the wing's range this step ([flyFighter]), valid while stamp and range match. */
    private val wingFoes = arrayOfNulls<IntArray>(agents.size * 2)
    private val wingN = IntArray(agents.size * 2)
    private val wingStamp = IntArray(agents.size * 2) { -1 }
    private val wingRange = FloatArray(agents.size * 2)
    private var fighterStamp = 0

    private fun fillFighterFoes() {
        fighterStamp++
        fighterFoeN[0] = 0; fighterFoeN[1] = 0
        for (a in agents) {
            val o = a.owner
            if (o != 0 && o != 1 || !alive(a)) continue
            fighterFoes[o][fighterFoeN[o]++] = a.index
        }
    }

    /** Whether gun [w] can reach [t] (missile-fire.md §4.4: range + 0.75 x its radius, slot arc + angular margin). */
    private fun manualGunReach(a: Agent, t: Agent, w: SimWeapon): Boolean {
        val r = t.ship.collisionRadius
        val d = dist(a, t)
        if (d > w.range + 0.75f * r + a.ship.collisionRadius) return false
        if (w.arc >= 359f) return true
        val margin = min(180f, 2f * r / (2f * Math.PI.toFloat() * max(1f, d)) * 360f)
        val bearing = angleOf(t.body.x - a.body.x, t.body.y - a.body.y)
        return abs(shortestRotation(a.body.facing + w.slotAngle, bearing)) <= (w.arc + margin) / 2f
    }

    /**
     * The attack module's flux-efficiency vote (missile-fire.md §6): only for a shielded shooter against a target
     * that isn't down and whose shield is up and faces it; own free flux under 0.03 blocks.
     */
    private fun fluxEfficiencyOk(a: Agent, t: Agent, ks: List<Int>, ws: List<SimWeapon>): Boolean {
        val st = a.stepper ?: return true
        val def = a.def ?: return true
        val maxF = max(1f, st.maxFlux)
        val level = st.flux / maxF
        val free = 1f - level
        if (free < 0.03f) return false
        val tst = t.stepper ?: return true
        val tdef = t.def ?: return true
        if (def.shield == ShieldKind.NONE || t.down() || !tst.shieldUp || tdef.shield == ShieldKind.NONE) return true
        val dx = a.body.x - t.body.x; val dy = a.body.y - t.body.y
        val covers = tdef.shield == ShieldKind.OMNI ||
            abs(shortestRotation(t.body.facing + tdef.shieldOffset, angleOf(dx, dy))) <= tdef.shieldArc / 2f
        if (!covers) return true
        val pers = when (a.personality) { "reckless" -> -0.2f; "aggressive" -> -0.1f; "cautious" -> 0.1f; "timid" -> 0.2f; else -> 0f }
        val soft = max(0f, level - st.hardFlux / maxF)
        val targetFill = max(0f, 1f - (tst.maxFlux - tst.flux) / maxF)
        val f = if (soft <= 0f) max(0f, 1f - 10f * free) else 0.75f + level + (soft - free) - targetFill + pers
        var vote = 0f
        for (k in ks) {
            val w = ws[k]
            val eff = tdef.fluxPerDamage * tdef.shieldDamageTakenMult * tdef.shieldKindMult[w.kind.ordinal]
            val cost = (w.fluxCost / max(1f, w.damage)) * f
            vote += if (eff < cost) -w.sustainedDps else w.sustainedDps
        }
        return vote >= 0f
    }

    /**
     * Vanilla's attack module (docs/vanilla-ai/missile-fire.md §2-4, simplified): ONE plan at a time over the ship's
     * manual groups, guns and missiles alike. Every ~1 s while idle, not down and not backing off to vent
     * (DO_NOT_USE_FLUX), every (group, enemy ship in range) pair is scored and the single best fires:
     * - missile groups (one missile type; limited or STRIKE launchers): the holds and gates of §4.5-4.6, then a score of
     *   weight (wS + 2 per launcher) x the type's modifier vs the target's shield, + 2x weight vs a high-flux or
     *   long-defenceless shielded target in gun reach; fired for enough shots for the target's hull, then locked out
     *   4.5 s;
     * - gun groups (one weapon type the autofire discipline has switched off, non-PD, using flux): the weapons that
     *   reach the target, if the flux-efficiency vote passes ([fluxEfficiencyOk]); weight (wS, +1 ballistic) x the
     *   type's modifier, x2 hardpoint; held up to 3 s, aborted (0.5 s wait) when the vote fails, own flux reaches 0.97
     *   or the target goes.
     * Phased targets lose 2x weight; the best score wins, closer on a tie. The plan's weapons aim at its target
     * ([Volley.aimAt]). n46 seed 6: the sim fired missiles first and blocked manual guns for the whole volley, and
     * only at the shooter's own target, so an enemy Sunder's big energy gun never fired at a venting CAT Sunder that
     * really took 5.6k from it in 3 s.
     */
    /**
     * Vanilla autofire's regenerating-ammo latches ([VanillaSimParams.lessVsShields], P.java:131-175, :559-575), on
     * [g]'s hold flags this step: a USE_LESS_VS_SHIELDS weapon whose target's shield is up and covers [me] holds at
     * 75 % ammo or less and then until its magazine is full; other regenerating weapons hold from one round until a third
     * (or 5 rounds, or always when the magazine is under 12).
     */
    private fun regenHolds(g: Gun, me: Body?, i: Int, agentById: Map<String, Agent>) {
        me ?: return
        val ws = g.shooter.weapons
        val ta = targetAgents(g, agentById)
        for (k in g.regen) {
            val w = ws[k]
            val ammo = g.volley.ammoLeft(k)
            if (ammo < 0) continue
            var covers = false
            if (w.lessVsShields) {
                val t = g.volley.targetOf(k)
                val e = if (t >= 0) ta[t].let { if (it >= 0) agents[it] else null } else null
                val st = e?.stepper
                val d = e?.def
                if (e != null && st != null && d != null && st.shieldUp && !e.ship.isFighter) {
                    val face = if (d.shield == ShieldKind.OMNI && !e.omni[i].isNaN()) e.omni[i] else e.body.facing + d.shieldOffset
                    covers = abs(shortestRotation(face, angleOf(me.x - e.body.x, me.y - e.body.y))) <= d.shieldArc / 2f
                }
            }
            if (covers) {
                if (ammo <= 1 || ammo <= 0.75f * w.maxAmmo) g.regenOk[k] = false
                if (!g.regenOk[k] && ammo >= w.maxAmmo) g.regenOk[k] = true
            } else if (w.lessVsShields) {
                g.regenOk[k] = true
            } else {
                if (ammo <= 1) g.regenOk[k] = false
                if (!g.regenOk[k] && (ammo >= 0.34f * w.maxAmmo || ammo >= 5 || w.maxAmmo < 12)) g.regenOk[k] = true
            }
            if (!g.regenOk[k]) g.hold[k] = true
            else if (k !in g.pd && k !in g.manual) g.hold[k] = false
        }
        g.volley.hold = g.hold
    }

    private fun attackModule(g: Gun, a: Agent, time: Float, i: Int, missiles: Boolean, guns: Boolean) {
        java.util.Arrays.fill(g.force, false)
        val ws = g.shooter.weapons
        val dbg = SimDebug.ship?.let { a.id.startsWith(it) } == true
        if (g.plan.isNotEmpty()) {
            val t = agents[g.planAgent]
            val abort = !alive(t) || a.down() || doNotUseFlux(a, time, t) ||
                (g.planGun && (a.flux() >= 0.97f || !fluxEfficiencyOk(a, t, g.plan, ws)))
            if (time < g.planUntil && !abort) {
                for (k in g.plan) if (!g.planGun || !g.volley.autofireOn(k)) g.force[k] = true
                return
            }
            if (!g.planGun) g.planType?.let { g.lockout[it] = time + 4.5f }
            g.plan = emptyList(); g.planType = null
            g.volley.aimAt = null; g.volley.aimPending = true
            // a finished volley re-selects at once (vanilla: same frame); an aborted one waits
            g.nextEval = if (abort) time + 0.5f else time
        }
        if (time < g.nextEval) return
        g.nextEval = time + 1f
        if (a.down()) return
        val own = if (a.cat) agents.indexOfFirst { it.id == (g.volley.shipTarget.takeIf { it >= 0 }?.let { g.targets[it].target.shipId }) }
            else a.target
        if (own >= 0 && doNotUseFlux(a, time, agents[own])) {
            if (dbg) SimDebug.out("    atk t+%.1f %s -> %s: DO_NOT_USE_FLUX".format(time, a.id.take(8), agents[own].id.take(8)))
            return
        }
        // candidates (missile-fire.md §4.4, AttackAIModule: ammo > 0, not disabled, cooldownRemaining <= 3): before n58
        // the captured ammo and no cooldown test, so a launcher in a 15 s cooldown kept winning the pick and held the
        // module for its 3 s timeout every time (n56 seed 4: a venture's breach SRMs fired 119 vs 715 real)
        val byType = if (!missiles) emptyMap() else
            g.manual.filter { k ->
                (if (p.missileCandidateCooldown) g.volley.ammoLeft(k) != 0 && g.volley.cooldownLeft(k) <= 3f else ws[k].ammo != 0) &&
                    ws[k].disabledFor <= time && time >= (g.lockout[ws[k].missile!!] ?: -1f)
            }.groupBy { ws[it].missile!! }
        val gunGroups = if (!guns || a.flux() >= 0.97f) emptyMap() else ws.indices.filter { k ->
            val w = ws[k]
            w.missile == null && !w.pd && w.fluxCost > 0f && !g.volley.autofireOn(k) && w.disabledFor <= 0f
        }.groupBy { k -> val w = ws[k]; "${w.mode}/${w.kind}/${w.damage}/${w.range}" }
        if (byType.isEmpty() && gunGroups.isEmpty()) return
        val reach = (byType.values.map { ws[it[0]].range } + gunGroups.values.map { ks -> ks.maxOf { ws[it].range } })
            .maxOrNull()!! + a.ship.collisionRadius
        val ownHull = (a.stepper?.hull ?: 1f) / max(1f, a.def?.maxHull ?: 1f)
        val gunReach = a.ranges?.maxGun ?: 0f
        var best: List<Int>? = null; var bestScore = 0f; var bestD = Float.MAX_VALUE; var bestLen = 0f
        var bestT = -1; var bestAgent = -1; var bestGun = false; var bestType: MissileInfo? = null; var bestDmg = 0f
        val why = if (dbg) StringBuilder("    atk t+%.1f %s (own target %s):".format(time, a.id.take(8),
            if (own >= 0) agents[own].id.take(8) else "-")) else null
        for (t in agents) {
            if (t.owner == a.owner || t.owner !in 0..1 || !alive(t)) continue
            if (!p.missileAnyTarget && t.index != own) continue
            val ti = g.index[t.id] ?: continue
            val st = t.stepper ?: continue
            val tdef = t.def ?: continue
            val d = dist(a, t)
            val r = t.ship.collisionRadius
            if (d > reach + r) continue
            val dx = a.body.x - t.body.x; val dy = a.body.y - t.body.y; val dl = max(1e-3f, length(dx, dy))
            val tfx = cos(Math.toRadians(t.body.facing.toDouble())).toFloat(); val tfy = sin(Math.toRadians(t.body.facing.toDouble())).toFloat()
            val weInFront = (dx * tfx + dy * tfy) / dl > 0f
            val shieldOn = st.shieldUp
            val shieldNearUs = shieldOn && (tdef.shield == ShieldKind.OMNI ||
                abs(shortestRotation(t.body.facing + tdef.shieldOffset, angleOf(dx, dy))) <= tdef.shieldArc / 2f)
            val rvx = t.body.vx - a.body.vx; val rvy = t.body.vy - a.body.vy
            val crossing = abs((rvx * -dy + rvy * dx) / dl)
            val freeFlux = st.maxFlux - st.flux
            val defenceless = max(t.overloadLeft(), t.ventLeft())
            val near = gunReach <= 0f || d - a.ship.collisionRadius - r < max(gunReach * 0.8f, 300f)
            fun typeMod(kind: DamageKind): Float = when (kind) {
                DamageKind.HIGH_EXPLOSIVE -> if (shieldNearUs) 0.5f else 2f
                DamageKind.KINETIC -> if (shieldNearUs) 2f else 1f
                DamageKind.FRAGMENTATION -> if (shieldNearUs) 0.25f else 1f
                else -> 1f
            }
            fun consider(score: Float, ks: List<Int>, gun: Boolean, type: MissileInfo?, len: Float, dmg: Float, tag: String) {
                why?.append(" [${t.id.take(4)} $tag %.0f%s]".format(score, if (t.down()) " DOWN" else ""))
                if (score <= 0f) return
                if (score > bestScore || (score == bestScore && d < bestD)) {
                    bestScore = score; bestD = d; best = ks; bestT = ti; bestAgent = t.index; bestGun = gun
                    bestType = type; bestLen = len; bestDmg = dmg
                }
            }
            // missile groups
            for ((info, ks) in byType) {
                val w = ws[ks[0]]
                if (d > w.range + a.ship.collisionRadius + r) continue
                val travel = max(0f, d - r) / max(50f, info.maxSpeed)
                val limited = w.ammo in 0..20 && w.conservative
                val nonKin = w.kind == DamageKind.HIGH_EXPLOSIVE || w.kind == DamageKind.FRAGMENTATION || w.kind == DamageKind.ENERGY
                val useIt = ownHull < 0.667f && w.ammo == w.maxAmmo
                val ammo = ks.sumOf { max(0, ws[it].ammo) }
                var n = ceil(st.hull / max(1f, w.damage)).toInt().coerceIn(1, max(1, ammo))
                // keyed by the group's first launcher (its weapon index on the ship): stable across JVM runs, unlike
                // info.hashCode() (an identity hash, which made replays differ run to run until v3.5)
                val roll = ((rollHash(a, t, ks[0], i) % 1000) / 1000f)
                var hold = false
                // (a) the shield can soak 1.25x one shot from each launcher (vanilla's shieldDmg: per weapon with ammo,
                // not the kill volley: with that the sim almost never held and fired ~2x the real missiles), counting
                // what it dissipates while they fly (n46 seed 6: a CAT Sunder emptied Harpoons the real one held)
                val shieldDmg = ks.sumOf { k -> if (ws[k].ammo != 0) (ws[k].damage * tdef.shieldKindMult[ws[k].kind.ordinal] *
                    inputs.rules.shieldMult[ws[k].kind.ordinal]).toDouble() else 0.0 }.toFloat()
                val dissipGain = if (t.down()) 0f else tdef.dissipation * travel * 0.5f
                if (limited && nonKin && tdef.shield != ShieldKind.NONE &&
                    (freeFlux + dissipGain) / max(0.01f, tdef.fluxPerDamage) > 1.25f * shieldDmg &&
                    (shieldNearUs || weInFront || (d > 400f + r && (tdef.shield == ShieldKind.OMNI || d > 500f + r)))) hold = true
                // (b) shieldless: held 80% of the time; (d) shieldless frigates more
                if (tdef.shield == ShieldKind.NONE && !t.ship.isPhaseShip && !t.down() && roll < 0.8f && w.conservative) hold = true
                if (limited && nonKin && t.ord() <= 2 && tdef.shield == ShieldKind.NONE && !t.ship.isPhaseShip &&
                    ((roll * 7.13f) % 1f) > 0.05f + 0.15f * a.flux()) hold = true
                // (e) phase targets
                if (t.ship.isPhaseShip && t.flux() < 0.9f && limited) hold = true
                // (f) overloaded or venting: fire only if it lands before it recovers
                if (t.down()) hold = travel > max(1f, defenceless) - 1f
                // kinetic: held unless the shield faces us
                if (w.kind == DamageKind.KINETIC && limited && !useIt && !shieldNearUs) hold = true
                // (h) STRIKE isn't held unless the shield faces us and the target's flux is low
                if (w.strike && (t.flux() > 0.5f || !shieldNearUs) && !(t.ship.isPhaseShip && t.flux() < 0.9f)) hold = false
                if (useIt) hold = false
                if (hold) { why?.append(" [${t.id.take(4)} m${w.kind.name.take(4)} held]"); continue }
                if (w.mode != FireMode.GUIDED_MISSILE && crossing > 50f) { why?.append(" [${t.id.take(4)} m${w.kind.name.take(4)} crossing]"); continue }
                if (w.strike) {
                    val big = t.ord() >= 3
                    val lat = max(r * 0.5f - crossing * travel, 10f + when (t.ship.hullClass) {
                        HullClass.CRUISER -> 40f; HullClass.CAPITAL -> 30f; else -> 0f })
                    if (!big || crossing > lat || d < 125f + 0.5f * r) continue
                    if (w.ammo in 0..5 && defenceless < travel) n = 1
                }
                var wt = 0f
                for (k in ks) wt += (sizeWeight(ws[k]) + 2f) * (if (ws[k].hardpoint) 2f else 1f)
                wt *= typeMod(w.kind)
                var score = wt
                if (t.phased && t.flux() < 0.97f) score -= 2f * wt
                if (w.kind != DamageKind.KINETIC && tdef.shield != ShieldKind.NONE && near &&
                    (t.flux() > 0.75f || (t.down() && defenceless > travel + 1f))) score += 2f * wt
                // volley sizing (§4.3): limited launchers fire enough to kill only a target worth it; a kinetic
                // volley fires 1 s (0.5 s when the target's shield can't take it; one shot vs a low-flux target);
                // anything else until the plan's 3 s timeout. One shot per launcher = one step of trigger.
                val cycle = w.chargeUp + w.burstDelay * (w.burstSize - 1) + w.cooldown
                val rof = max(1, w.burstSize) / max(0.1f, cycle)
                val rating = tdef.armor?.rating ?: 0f
                val worth = st.hull < w.damage * 30f || st.hull < 0.5f * tdef.maxHull ||
                    w.damage * inputs.rules.armorMult[w.kind.ordinal] > 0.5f * rating ||
                    (tdef.shield != ShieldKind.NONE && !shieldNearUs)
                var shots = n
                var dur = PLAN_TIMEOUT
                if (ks.all { ws[it].ammo in 0..20 }) {
                    if (worth) {
                        shots = ceil(st.hull / max(1f, w.damage)).toInt().coerceAtLeast(1)
                        if (t.ord() <= 2 && tdef.shield == ShieldKind.NONE) shots = min(2, shots)
                        dur = if (shots <= 1) ONE_SHOT else shots / rof / ks.size + ONE_SHOT
                    } else if (w.kind == DamageKind.KINETIC) {
                        dur = if (t.flux() < 0.25f) ONE_SHOT else if (freeFlux * 4f < w.damage) 0.5f else 1f
                    }
                }
                consider(score, ks, false, info, min(PLAN_TIMEOUT, dur), min(shots, ammo) * w.damage, "m${w.kind.name.take(4)}")
            }
            // gun groups the autofire discipline has switched off
            for ((_, all) in gunGroups) {
                val ks = all.filter { manualGunReach(a, t, ws[it]) }
                if (ks.isEmpty()) continue
                if (!fluxEfficiencyOk(a, t, ks, ws)) { why?.append(" [${t.id.take(4)} g${ws[ks[0]].kind.name.take(4)} inefficient]"); continue }
                var wt = 0f
                for (k in ks) {
                    val w = ws[k]
                    wt += (sizeWeight(w) + if (w.weaponClass == WeaponClass.BALLISTIC) 1f else 0f) * (if (w.hardpoint) 2f else 1f)
                }
                wt *= typeMod(ws[ks[0]].kind)
                var score = wt
                if (t.phased) score -= 2f * wt
                consider(score, ks, true, null, PLAN_TIMEOUT, ks.sumOf { ws[it].sustainedDps.toDouble() }.toFloat() * 3f,
                    "g${ws[ks[0]].kind.name.take(4)}")
            }
        }
        why?.let { SimDebug.out(it.append(if (best == null) " -> none" else " -> %s %.0f at %s".format(
            if (bestGun) "GUNS" else "MISSILES", bestDmg, g.targets[bestT].target.shipId.take(8))).toString()) }
        val chosen = best ?: return
        g.plan = chosen; g.planGun = bestGun; g.planType = bestType; g.planAgent = bestAgent
        g.planUntil = time + bestLen
        val aim = IntArray(ws.size) { -1 }
        for (k in chosen) aim[k] = bestT
        g.volley.aimAt = aim; g.volley.aimPending = true
        for (k in chosen) if (!bestGun || !g.volley.autofireOn(k)) g.force[k] = true
    }

    private companion object {
        /** The zero-flux boost's turn rate (deg/s) and the time at zero flux before it comes on. */
        const val BOOST_TURN = 10f
        const val BOOST_DELAY = 1f
        /** The attack module's FIRE timeout (missile-fire.md §2: 3 s + the aim time, left out), and one trigger step. */
        const val CORNER_STANDOFF = 3700f
        const val PLAN_TIMEOUT = 3f
        /** The threat evaluator's 2 + bravery (bravery 5 for every vanilla personality: the probe reads k = 7). */
        const val THREAT_K = 7f
        /** A fighter's hull when the snapshot doesn't have it (talon 200, gladius 500, broadsword 750). */
        const val FIGHTER_HP = 400f
        /**
         * Hull a fighter loses per raw point of a projectile or beam, by [DamageKind] (its armor and the kind's armor
         * mult, fitted on n57's hits: kinetic 0.41, HE 0.70, fragmentation 0.27, energy 0.65), and of a missile.
         */
        val FIGHTER_TAKEN = floatArrayOf(0.41f, 0.70f, 0.27f, 0.65f, 0.5f)
        const val FIGHTER_MISSILE_TAKEN = 0.85f
        /** Seconds from a death to the carrier's first refill, and between refills. */
        const val FIGHTER_REFILL_FIRST = 3f
        const val FIGHTER_REFILL = 6.5f
        const val ONE_SHOT = 0.1f
    }

    /**
     * Vanilla's scoring weight by mount size (missile-fire.md: S 1 / M 3 / L 7). Older snapshots don't have the size:
     * then estimated from the weapon's damage (sustained DPS for guns, a launcher's salvo for missiles).
     */
    private fun sizeWeight(w: SimWeapon): Float = when (w.size) {
        1 -> 1f; 2 -> 3f; 3 -> 7f
        else -> {
            val x = if (w.missile != null) w.damage * max(1, w.burstSize) else w.sustainedDps
            val (m, l) = if (w.missile != null) 300f to 1000f else 120f to 350f
            if (x < m) 1f else if (x < l) 3f else 7f
        }
    }

    // ---------------------------------------------------------------------------------------------- decisions

    private fun decide(a: Agent, time: Float) {
        val dt = DT * a.tm()
        sampleStats(a, time)
        // the vent module (decisions.md §5.1): high-flux timer every step, the checks every 0.5-1 s
        if (a.flux() > 0.7f) a.highT += dt else a.highT = 0f
        if (p.ventModule && time >= a.nextVentCheck) {
            a.nextVentCheck = time + 0.75f
            ventModule(a, time)
        }
        // the maneuver: a new pick when it ends (decisions.md §1)
        a.maneuverLeft -= dt
        val tgtGone = a.target < 0 || agents[a.target].stepper?.let { it.hull <= 0f } == true
        if (a.maneuverLeft <= 0f || tgtGone) pickManeuver(a)
        if (a.target < 0) { Motion.step(a.body, a.lim, 0f, 0f, true, DT); return }
        // inside the strafe: re-pick every 0.5-1 s (§1.2), slow geometry every 0.5-1 s (movement.md §4.1)
        if (time >= a.nextRepick) {
            a.nextRepick = time + 0.75f
            if (p.repickInStrafe) cluster(a)?.let { (t, bad) -> if (t != a.target) a.target = t; a.badTarget = bad }
        }
        if (time >= a.nextSlow) {
            a.nextSlow = time + 0.75f
            slowGeometry(a, time)
        }
        strafe(a, time)
    }

    /** decisions.md §2.1: the cluster picker. Returns (target, badTarget) or null when it has no say. */
    private fun cluster(a: Agent): Pair<Int, Boolean>? {
        val cands = agents.filter { e ->
            e.owner != a.owner && e.owner in 0..1 && alive(e) &&
                (e.ord() >= a.ord() - 2 || e.ship.hullClass == HullClass.DESTROYER) && dist(a, e) < 2200f
        }
        if (cands.size < 2) return null
        var sx = 0f; var sy = 0f; var sw = 0f
        for (e in cands) { val w = sizeNum(e); sx += e.body.x * w; sy += e.body.y * w; sw += w }
        val cx = sx / sw; val cy = sy / sw
        var nearest = cands[0]
        for (e in cands) if (dist(a, e) < dist(a, nearest)) nearest = e
        var facing: Agent? = null; var bestDiff = Float.MAX_VALUE
        var nearestMinDot = 1f
        for (e in cands) {
            var exposed = true; var minDot = 1f
            val ux = cx - e.body.x; val uy = cy - e.body.y; val ul = max(1e-3f, length(ux, uy))
            for (e2 in cands) {
                if (e2 === e) continue
                val vx = e2.body.x - e.body.x; val vy = e2.body.y - e.body.y; val vl = max(1e-3f, length(vx, vy))
                val d = (ux * vx + uy * vy) / (ul * vl)
                minDot = min(minDot, d)
                if (d <= 0f) exposed = false
            }
            if (e === nearest) nearestMinDot = minDot
            if (exposed) {
                val diff = abs(shortestRotation(angleOf(e.body.x - cx, e.body.y - cy), angleOf(a.body.x - e.body.x, a.body.y - e.body.y)))
                if (diff < bestDiff) { bestDiff = diff; facing = e }
            }
        }
        var tgt = facing ?: nearest
        var bad = nearestMinDot < 0.5f
        if (facing != null && facing.index != a.target && nearest !== facing) { tgt = nearest; bad = true }
        if (a.reckless || !p.badTargetBackOff) bad = false
        return tgt.index to bad
    }

    /** The nearest-first fallbacks of pickManeuver (decisions.md §2.2). */
    private fun fallbackTarget(a: Agent): Int {
        val big = a.ship.hullClass == HullClass.CRUISER || a.ship.hullClass == HullClass.CAPITAL
        var best = -1; var bestD = Float.MAX_VALUE
        if (big) for (e in agents) {
            if (e.owner == a.owner || e.owner !in 0..1 || !alive(e)) continue
            if (e.ship.hullClass != HullClass.CRUISER && e.ship.hullClass != HullClass.CAPITAL) continue
            val d = dist(a, e); if (d < bestD) { bestD = d; best = e.index }
        }
        if (best >= 0) return best
        for (e in agents) {
            if (e.owner == a.owner || e.owner !in 0..1 || !alive(e)) continue
            val d = dist(a, e); if (d < bestD) { bestD = d; best = e.index }
        }
        return best
    }

    /** decisions.md §2.2-3.5: the target, the range R, the strafe's range argument and its duration. */
    private fun pickManeuver(a: Agent) {
        // the first pick of the run takes the live target the snapshot captured (maneuverLeft is already below 0 by
        // then: the step decrements it first, so "== 0" never held and every vanilla ship ignored its live target,
        // n46 seed 6: an Eagle fighting a Hammerhead 900 away switched to a cruiser 2,900 away and vented)
        val first = a.target < 0 && !a.picked && p.firstPickLive
        a.picked = true
        val live = if (first) a.ship.maneuverTargetId?.let { id -> agents.firstOrNull { it.id == id && it.owner != a.owner } } else null
        val pick = cluster(a)
        if (live != null) { a.target = live.index; a.badTarget = pick?.takeIf { it.first == live.index }?.second ?: false }
        else if (pick != null) { a.target = pick.first; a.badTarget = pick.second }
        else { a.target = fallbackTarget(a); a.badTarget = false }
        if (a.target < 0) return
        val t = agents[a.target]
        val r = a.ranges!!
        val d = dist(a, t)
        val radii = radii(a, t)
        val tThreat = t.threatRange()
        val selfDown = a.down()
        val selfHigh = a.flux() > 0.7f
        val fluxAdv = a.fluxAvailable() >= t.fluxAvailable()
        val tgtHigh = t.flux() > 0.8f
        val tgtDown = t.disabled(5f, 5f)
        val smaller = a.ord() < t.ord()
        // R (§3.4)
        var harass = (a.personality == "cautious" || a.personality == "timid") && !a.aggressive && a.ord() <= t.ord()
        val pressHard = a.aggressive
        if (pressHard || a.info?.automated == true) harass = false
        var range = r.base
        if (!selfDown && r.hasGuns && (tgtDown || (!selfHigh && (fluxAdv || tgtHigh)))) range = r.minWeapon
        range = min(range, tThreat + 200f)
        if (harass) range = tThreat + if (r.maxGun <= tThreat) 200f else (0.7f * (r.maxGun - tThreat)).coerceIn(50f, 200f)
        if (pressHard) range = max(100f, min(max(0.7f * r.shortestForward, r.shortestForward - 200f), range))
        if (!pressHard && !harass) range -= 100f
        // branches (§3.5); durations ±0.5 s by a stable per-ship roll
        val jitter = (hash(a.id + d.toInt() / 100) % 1000) / 1000f - 0.5f
        val enemyAhead = arcWeight(a, t, enemies = true, arc = 120f, within = d + 1000f)
        val friendAhead = arcWeight(a, t, enemies = false, arc = 150f, within = d + 1500f)
        val cautiousAdvance = !a.reckless && (
            (enemyAhead > friendAhead + max(5f, a.weight()) && d < max(tThreat, range) + radii + 750f) ||
                rearEnemy(a, d, 170f))
        val far = d > range + radii + min(range, 1000f)
        val (arg, dur) = when {
            selfDown -> max(range, d - 200f - radii) to 3f
            selfHigh && (!fluxAdv || smaller) && !tgtDown -> range to 3f
            tgtDown -> max(200f, 0.5f * range) to 2f
            cautiousAdvance -> max(range, d - 200f - radii) to 2f
            far -> max(range, min(tThreat + 500f, d - 300f - radii)) to 2f
            else -> range to 8f
        }
        a.range = arg
        a.maneuverLeft = max(0.5f, dur + jitter)
        // the far branch is vanilla's pursuit maneuver (_c71), which sets PURSUING every frame (0.5 s)
        a.pursuing = far && !selfDown && !(selfHigh && (!fluxAdv || smaller) && !tgtDown) && !tgtDown && !cautiousAdvance
    }

    /** Every 0.5-1 s: enemies behind, the enemy-centroid side, the orbit side (movement.md §4.2). */
    private fun slowGeometry(a: Agent, time: Float) {
        val t = agents[a.target]
        val d = dist(a, t)
        a.enemiesBehind = rearEnemy(a, d, 150f)
        // the enemy centroid (size >= own - 2) within 2200: which side of the bearing it lies
        var sx = 0f; var sy = 0f; var n = 0
        for (e in agents) {
            if (e.owner == a.owner || e.owner !in 0..1 || !alive(e) || e.ord() < a.ord() - 2 || dist(a, e) > 2200f) continue
            sx += e.body.x; sy += e.body.y; n++
        }
        a.sideCentroid = if (n < 2) 0 else {
            val turn = shortestRotation(angleOf(t.body.x - a.body.x, t.body.y - a.body.y), angleOf(sx / n - a.body.x, sy / n - a.body.y))
            if (turn > 1f) 1 else if (turn < -1f) -1 else 0
        }
        a.covers = !p.shieldCovers || shieldCovers(a, t)
        if (p.aheadOfFriends && aheadOfFriends(a, t)) a.backOffFlagUntil = max(a.backOffFlagUntil, time + 1f)
        val rvx = t.body.vx - a.body.vx; val rvy = t.body.vy - a.body.vy
        if (length(rvx, rvy) > 10f) {
            // +1 when the target drifts to our right
            val rightX = cos(Math.toRadians((a.body.facing - 90f).toDouble())).toFloat()
            val rightY = sin(Math.toRadians((a.body.facing - 90f).toDouble())).toFloat()
            a.orbitSide = if (rvx * rightX + rvy * rightY >= 0f) 1 else -1
        }
    }

    /** The strafe maneuver each step: hold, press, back-off, then the movement branch (movement.md §4.3-4.6). */
    private fun strafe(a: Agent, time: Float) {
        val t = agents[a.target]
        val dt = DT * a.tm()
        val d = dist(a, t)
        val radii = radii(a, t)
        val holdBase = a.range + radii
        val helplessT = t.disabled(3f, 4f)
        val cr = a.ship.backOff?.crOffset ?: 0f
        val (base, step, floor) = a.backOffTraits
        var thr = base
        val sizeDiff = t.ord() - a.ord()
        if (sizeDiff > 0) thr = max(floor, base - step * sizeDiff)
        if (a.ship.isPhaseShip) thr = min(thr + 0.1f, 0.8f)
        thr += cr
        val corner = p.cornerCheese && a.cornerTarget != null && t.id == a.cornerTarget
        var backOff = time < a.backOffFlagUntil || corner
        if ((a.flux() > 0.9f + 0.2f * cr || a.hard() > thr) && !helplessT) backOff = true
        if (a.badTarget) backOff = true
        var fluxDisadv = false
        if (!helplessT) {
            if (a.flux() > t.flux() + 0.1f + cr && a.flux() > 0.5f + cr) fluxDisadv = true
            val tSmaller = t.ord() < a.ord()
            if (a.hard() > t.hard() + 0.25f + cr && !tSmaller && a.flux() > t.flux() + 0.1f) fluxDisadv = true
            // (c) the sticky retreat (StrafeTargetManeuverV2:931-940): backing off over half of the last 5 s and the
            // nearest enemy's distance opening over 10 s or 2 s
            if (p.stickyRetreat && a.backingHist.mean(5f) > 0.5f &&
                (a.nearestHist.slope(10f) > 0f || a.nearestHist.slope(2f) > 0f) && !tSmaller && a.flux() > 0.015f &&
                (a.hard() > t.hard() || a.hard() < 0.2f)) fluxDisadv = true
        }
        val covers = a.covers || a.reckless
        if (a.enemiesBehind && !a.reckless && (fluxDisadv || !covers)) backOff = true
        if (a.info?.automated == true && !a.down()) backOff = false
        if (a.down() && !a.doNotBackOff(time)) backOff = true
        if (a.doNotBackOff(time)) { backOff = false; fluxDisadv = false }
        // the safe-vent hold: steady and bolder ships about to vent park just outside the target's reach (§4.5)
        var ventHold = false
        if (p.safeVentHold && (a.aggressive || a.personality == "steady") && time < a.safeVentUntil && a.flux() > 0.1f &&
            !a.badTarget && covers) {
            ventHold = true
            backOff = false; fluxDisadv = false
        }
        // the hold distance, pressing in when the target's flux is above ours (×0.25 for defensive personalities)
        var hold = holdBase
        if (ventHold) hold = max(t.threatRange() + radii, holdBase.coerceAtMost(t.threatRange() + radii))
        else if (!backOff) {
            val k = when { sizeDiff <= 0 -> 4f; sizeDiff == 1 -> 2f; else -> 1f }
            var press = 200f * min(1f, max(0f, t.flux() - a.flux()) * k)
            if (a.defensive) press *= 0.25f
            hold = max(200f + radii, holdBase - press)
        }
        // BACK_OFF_MIN_RANGE clamps the hold (movement.md:265)
        if (corner) hold = max(hold, CORNER_STANDOFF + max(0f, a.ship.wingRange - 1500f))
        // facing: the lead point, offset toward the broadside, capped (§4.8)
        val lead = leadBearing(a, t)
        val cap = if (d > holdBase) max(30f, 80f - 30f * (d - holdBase) / max(1f, a.ship.collisionRadius)) else 80f
        val desiredFacing = lead + a.ship.bestFacingOffset.coerceIn(-cap, cap)
        val bearing = angleOf(t.body.x - a.body.x, t.body.y - a.body.y)
        val big = a.ship.hullClass == HullClass.CRUISER || a.ship.hullClass == HullClass.CAPITAL
        val engage = ventHold || (!backOff && !a.down()) || (d >= hold && big)
        a.backingOff = !engage || backOff
        SimDebug.ship?.let { pre -> if (a.id.startsWith(pre) && ((time / DT).toInt() % 10 == 0)) SimDebug.out(
            "  strafe t+%.1f %s -> %s d %.0f hold %.0f backOff %s (flag %s, flux %.2f hard %.2f thr %.2f, badTarget %s, enemiesBehind %s covers %s fluxDisadv %s) engage %s ventHold %s".format(
            time, a.id.take(8), t.id.take(8), d, hold, backOff, time < a.backOffFlagUntil, a.flux(), a.hard(), thr, a.badTarget,
            a.enemiesBehind, covers, fluxDisadv, engage, ventHold)) }
        mobility(a, time, if (engage) d > hold + 500f else inEnemyReach(a))
        // one command per sim, cleared each use (nothing keeps it past applyAndTurn; perf: one allocation per strafe step)
        val cmd = strafeCmd
        cmd.fwd = false; cmd.back = false; cmd.left = false; cmd.right = false; cmd.decel = false
        if (engage) {
            var strafedToTurn = false
            val off = abs(shortestRotation(a.body.facing, bearing))
            val toBearingLeft = shortestRotation(a.body.facing, bearing) > 0f
            if (helplessT && d > 200f + radii && !a.badTarget && covers && !fluxDisadv) {
                cmd.fwd = true
                if (off > 60f) { if (toBearingLeft) cmd.left = true else cmd.right = true; strafedToTurn = true }
            } else if (d >= hold - 100f && !a.badTarget && covers && !fluxDisadv) {
                if (d > hold + 20f) {
                    if (off > 60f) { if (toBearingLeft) cmd.left = true else cmd.right = true; strafedToTurn = true }
                    if (off < 85f) cmd.fwd = true
                }
            } else if (!a.doNotBackOff(time) && (d < hold - 100f || a.badTarget || !covers || fluxDisadv)) {
                if (abs(shortestRotation(bearing, a.body.facing)) >= 30f || a.enemiesBehind) {
                    moveInDirection(a, bearing + 180f, cmd)
                    applyAndTurn(a, cmd, desiredFacing, dt, time)
                    return
                }
                cmd.back = true
            }
            if (abs(shortestRotation(desiredFacing, a.body.facing)) <= 45f && !strafedToTurn) {
                val side = strafeSide(a, t, helplessT)
                if (side >= 0) cmd.right = true else cmd.left = true
            }
        } else if (a.enemiesBehind || a.badTarget || !covers) {
            // the escape heading (§4.7, without the gap search): sideways-away, 110° off the target (150° while down)
            var side = a.sideCentroid
            if (side == 0) side = if (shortestRotation(lead, angleOf(a.body.vx - t.body.vx, a.body.vy - t.body.vy)) >= 0f) -1 else 1
            val want = if (p.escapeGaps) {
                val off = if (a.down()) 60f else if (a.sideCentroid == 0) 45f else 20f
                lead - side * (90f + off)
            } else lead - side * (90f + if (a.down()) 60f else 20f)
            moveInDirection(a, if (p.escapeGaps) escapeHeading(a, t, want, backOff, time) else want, cmd)
        } else {
            val skew = 15f
            val side = if (a.sideCentroid != 0) -a.sideCentroid else a.orbitSide
            moveInDirection(a, lead + 180f + side * skew, cmd)
        }
        applyAndTurn(a, cmd, desiredFacing, dt, time)
    }

    /**
     * The escape heading's gap search (movement.md §4.7), every 0.5-1 s or when the back-off changes: arcs blocked by
     * allies within 300 + radii (their angular size) and by enemies within 1800 + radii (radius + 200 + min(1000, threat
     * range + distance), no pad within radii + 100, capped at 210 deg), for ships at most two sizes smaller; [want] is
     * clamped into the widest free gap's centre +- a quarter of its width (half for a frigate target). No gap: retried
     * without the padding; still none: [want].
     */
    private fun escapeHeading(a: Agent, t: Agent, want: Float, backOff: Boolean, time: Float): Float {
        if (time >= a.escapeNext || backOff != a.escapeFor) {
            a.escapeNext = time + 0.5f + 0.5f * a.phase
            a.escapeFor = backOff
            val g = widestGap(a, true) ?: widestGap(a, false)
            a.escapeCentre = g?.first ?: Float.NaN
            a.escapeWidth = g?.second ?: 0f
        }
        val centre = a.escapeCentre
        if (centre.isNaN()) return want
        val width = a.escapeWidth
        val k = if (t.ship.hullClass == HullClass.FRIGATE) 0.5f else 0.25f
        val lim = k * width / 2f
        val diff = shortestRotation(centre, want)
        return centre + diff.coerceIn(-lim, lim)
    }

    /** The widest free gap around [a] (1-degree bins): its centre and width in degrees, or null when none. */
    private fun widestGap(a: Agent, padded: Boolean): Pair<Float, Float>? {
        val blocked = BooleanArray(360)
        val rs = a.ship.collisionRadius
        for (e in agents) {
            if (e === a || !alive(e) || e.ord() < a.ord() - 2) continue
            val r = e.ship.collisionRadius
            val d = dist(a, e)
            val ally = e.owner == a.owner
            if (ally && d > 300f + rs + r) continue
            if (!ally && (e.owner !in 0..1 || d > 1800f + rs + r)) continue
            val pad = if (ally || !padded || d < rs + r + 100f) 0f else 200f + min(1000f, e.threatRange() + d)
            val width = min(210f, 2f * (r + pad) / (2f * Math.PI.toFloat() * max(1f, d)) * 360f)
            val c = angleOf(e.body.x - a.body.x, e.body.y - a.body.y)
            val from = Math.floorMod((c - width / 2f).toInt(), 360)
            val n = ceil(width).toInt().coerceAtLeast(1)
            for (j in 0 until n) blocked[(from + j) % 360] = true
        }
        if (blocked.all { it }) return null
        if (blocked.none { it }) return null
        // the longest circular run of free bins
        val start = blocked.indexOfFirst { it }
        var best = 0; var bestFrom = 0; var run = 0; var runFrom = 0
        for (j in 1..360) {
            val b = (start + j) % 360
            if (!blocked[b]) { if (run == 0) runFrom = b; run++; if (run > best) { best = run; bestFrom = runFrom } } else run = 0
        }
        return normalizeAngle(bestFrom + best / 2f) to best.toFloat()
    }

    /** decisions.md §5.1, simplified: vents when nothing dangerous can reach it within the vent time. */
    private fun ventModule(a: Agent, time: Float) {
        val st = a.stepper ?: return
        if (a.down() || time < a.doNotVentUntil) return
        // the captured DO_NOT_VENT: the whole horizon, except for displacer ships whose own evaluator now sets it
        if (a.info?.flags?.contains("DO_NOT_VENT") == true && (a.disp == null || !p.threatEval || time < 0.5f)) return
        val def = a.def!!
        val flux = a.flux()
        if (flux <= 0.1f) return
        val ventT = st.flux / max(1f, def.ventRate)
        val lowHull = st.hull < 150f * a.ord()
        // time until each enemy can hit it: inside its threat range + radii now is 0
        var safe = Float.MAX_VALUE
        var close = false
        for (e in agents) {
            if (e.owner == a.owner || e.owner !in 0..1 || !alive(e)) continue
            val d = dist(a, e)
            val reach = e.threatRange() + a.ship.collisionRadius + e.ship.collisionRadius - 75f
            val rr = 1200f + 200f * (e.ord() - 1)
            val ring = 0.67f * rr
            if (d < ring && d > reach) close = true
            val gap = d - reach
            val v = max(e.ship.cruiseSpeed - a.ship.cruiseSpeed, closing(e, a))
            // vanilla's danger scan (decisions.md §5.1, A.java:166-230): also close when inside Rr it reaches the inner
            // ring before the vent ends (n50 seed 4: an Atlas vented with CAT ships closing at 1,250-1,520)
            if (p.ventCloseTime && d > reach && d <= rr && v > 0f && (d - ring) / v + max(e.overloadLeft(), e.ventLeft()) < ventT) close = true
            val tReach = if (gap <= 0f) 0f else if (v > 0f) gap / v else 900f
            val eDown = max(e.overloadLeft(), e.ventLeft())
            safe = min(safe, tReach + eDown)
        }
        // vanilla (A.java:100-109, N.java:2761-2808): no vent while a dangerous hostile missile arrives within the vent
        // + 2 s + the shield's unfold (x0.5 omni); the sim's vent only looked at ships (n49 seed 2: ships vented into
        // DEM payloads the real ones took on their shields)
        if (p.missileVentVeto) {
            val unfold = def.unfoldTime * (if (def.shield == ShieldKind.OMNI) 0.5f else 1f)
            if (missileThreats(a, ventT + 2f + unfold) > 0) return
        }
        val firing = a.target >= 0 && dist(a, agents[a.target]) < (a.ranges?.maxGun ?: 0f) + radii(a, agents[a.target])
        val frigate = a.ship.hullClass == HullClass.FRIGATE
        if (safe > ventT && !lowHull && !close) a.safeVentUntil = time + 0.75f
        val vent = when {
            // V1, the main vent
            safe > ventT && !lowHull && (!frigate || safe > 5f) && !close && (!firing || a.highT > 7f) -> true
            // V2, the quick vent (short vents, nothing in reach, no flux lead over its target)
            ventT < 3f && safe > ventT && flux > 0.2f && time - a.lastDamage > 0.5f && a.target >= 0 &&
                a.fluxAvailable() <= agents[a.target].fluxAvailable() && agents[a.target].flux() <= 0.8f -> true
            else -> false
        }
        if (vent) { st.vent(); return }
        // B: sat above 0.7 flux too long with hard flux over 0.5 -> BACK_OFF
        if (a.highT > 7f && !lowHull && a.hard() > 0.5f) a.backOffFlagUntil = time + 0.75f
    }

    /**
     * Vanilla's phase AI (shields.md §4, simplified), every 0.15 s, at most one toggle per 0.5 s:
     * - cloaks to travel (nothing to fight within 3000 and no hard flux), when in danger (hit in the last 0.5 s, a
     *   hit landing within 1 s, or an enemy targeting it with it in reach), to close on a far target, or to dump soft
     *   flux (flux >= 0.85 with > 0.1 soft);
     * - uncloaks to attack (no danger, target within reach and not far, 2 s since its last attack uncloak), on a
     *   helpless target, or when it can't afford the cloak (vanilla's latch: free flux < use + half a second's
     *   upkeep, until free flux >= 2 x (use + upkeep)).
     * Phased: hits pass through, no fire or shield, upkeep per second; speed doubled (vanilla's own approximation).
     */
    private fun phaseAi(a: Agent, time: Float, incoming: PriorityQueue<Hit>?) {
        val ph = a.info!!.phase!!
        val st = a.stepper!!
        a.phaseCd = max(0f, a.phaseCd - DT * a.tm())
        if (time >= a.nextPhaseCheck && time - a.phaseToggleAt >= 0.5f) {
            a.nextPhaseCheck = time + 0.15f
            val free = st.maxFlux - st.flux
            val cantAfford = if (a.phased) free < 0.5f * ph.fluxPerSecond else free < ph.fluxPerUse + 0.5f * ph.fluxPerSecond
            if (cantAfford) a.phaseLatch = true
            else if (a.phaseLatch && free >= 2f * (ph.fluxPerUse + ph.fluxPerSecond)) a.phaseLatch = false
            val t = a.target.takeIf { it >= 0 }?.let { agents[it] }
            var anyNear = false
            var danger = time - a.lastDamage < 0.5f ||
                (incoming != null && incoming.isNotEmpty() && incoming.peek().time < time + 1f)
            for (e in agents) {
                if (e.owner == a.owner || e.owner !in 0..1 || !alive(e)) continue
                val d = dist(a, e)
                if (d < 3000f) anyNear = true
                if (!e.down() && e.target == a.index && d < e.threatRange() + e.ship.collisionRadius + a.ship.collisionRadius) danger = true
            }
            val far = t != null && dist(a, t) - (a.ship.collisionRadius + 0.75f * t.ship.collisionRadius) >
                1.2f * (a.ranges?.base ?: a.ship.weaponReach)
            val inReach = t != null && dist(a, t) < (a.ranges?.maxGun ?: a.ship.weaponReach) + radii(a, t)
            val soft = (st.flux - st.hardFlux) / max(1f, st.maxFlux)
            var toggle = false
            if (!a.phased) {
                if (a.phaseCd <= 0f && !a.phaseLatch && !cantAfford) {
                    toggle = (!anyNear && st.hardFlux <= 0f) || danger || far || (a.flux() >= 0.85f && soft > 0.1f)
                }
            } else {
                // vanilla (shields.md §4): an attack uncloak needs rand(2-8) s since the last one and the target within
                // 30 deg of the aim; a helpless target too needs it within +-30 deg
                val aimed = t != null && abs(shortestRotation(a.body.facing, angleOf(t.body.x - a.body.x, t.body.y - a.body.y))) <= 30f
                val attack = !danger && !far && inReach && aimed && time - a.attackUncloakRef >= a.attackUncloakGap
                toggle = cantAfford || (anyNear && (attack || (t != null && t.disabled(3f, 4f) && !far && !danger && aimed)))
                if (toggle && attack) {
                    a.attackUncloakRef = time
                    a.attackUncloakGap = 2f + 6f * ((hash(a.id + time.toInt()) % 1000) / 1000f)
                }
            }
            if (toggle) {
                a.phaseToggleAt = time
                if (!a.phased) { a.phased = true; st.addFlux(ph.fluxPerUse) }
                else { a.phased = false; a.phaseCd = ph.cooldown; a.uncloakedAt = time }
            }
        }
        st.phased = a.phased
        st.phaseUpkeep = if (a.phased) ph.fluxPerSecond else 0f
    }

    /**
     * Vanilla's shield AI (shields.md, simplified): up on a threat signal (an enemy ship whose reach covers it, a
     * missile or a hit inbound, damage in the last 0.5 s); an omni shield drops the moment the signal goes, a front
     * shield 0.5 s later. Omni: down above 0.8 flux once flux has been over 0.5 for ord(size) s. Front: not raised
     * above 0.8 flux, but kept up once up.
     */
    private fun shieldAi(a: Agent, time: Float, incoming: PriorityQueue<Hit>?) {
        val st = a.stepper ?: return
        val def = a.def ?: return
        if (def.shield == ShieldKind.NONE) return
        val flux = a.flux()
        if (flux > 0.5f) { if (a.flux50Since < 0f) a.flux50Since = time } else a.flux50Since = -1f
        val threat = time - a.lastDamage < 0.5f ||
            (incoming != null && incoming.isNotEmpty() && incoming.peek().time < time + def.unfoldTime + 1f) ||
            // a missile flying at it due within the raise time + 1 s (vanilla's eval hasIncoming / minEta; the sim
            // saw a missile only when it landed: n49 seed 2, a Gryphon at zero flux left its shield off for a DEM)
            (p.missileShieldRaise && missileEtaAt(a) < def.unfoldTime + 1f) ||
            agents.any { e -> e.owner != a.owner && e.owner in 0..1 && alive(e) && !e.down() &&
                dist(a, e) < e.threatRange() + e.ship.collisionRadius + a.ship.collisionRadius }
        if (threat) a.lastThreat = time
        val omni = def.shield == ShieldKind.OMNI
        val wasDown = st.shieldDown
        var down = !(threat || (!omni && time - a.lastThreat < 0.5f))
        if (omni && flux > 0.8f && a.flux50Since >= 0f && time - a.flux50Since >= a.ord()) down = true
        if (!omni && wasDown && flux > 0.8f) down = true
        // (DO_NOT_USE_FLUX, which also drops it, comes only from the threat-flee maneuvers, shields.md §5.1, not the
        // strafe's back-off: n41 seed 1's Enforcer backed off with its shield up, taking hard flux)
        if (p.shieldDrops && evalDrop(a, time, incoming)) down = true
        if (p.shieldDrops && omni && a.target >= 0 && doNotUseFlux(a, time, agents[a.target])) down = true
        st.shieldDown = down
    }

    /**
     * [VanillaSimParams.catShieldRule]: FrameAI.shields' "up" for a CAT ship. The frame AI raises the shield when fire
     * reaches the ship within its raise time + 0.3 s (threatened: projectiles on an intercept course, missiles within
     * reach, a beam on it; predictedFire: the planner's sim landing fire in that window), keeps a raised one 0.5 s, and
     * otherwise holds it down so hard flux drains. Here: a queued hit or a missile due within the window, a hit in the
     * last 0.15 s (beam ticks), or an enemy with it in that enemy's gun reach (+ its closing in the window; with
     * [VanillaSimParams.catShieldTargetOnly], only one targeting it), the sim's stand-in for the planner's predicted fire.
     */
    private fun catShieldUp(a: Agent, time: Float, incoming: PriorityQueue<Hit>?): Boolean {
        val st = a.stepper ?: return true
        val def = a.def ?: return true
        if (def.shield == ShieldKind.NONE) return true
        val window = def.unfoldTime + CAT_SHIELD_MARGIN
        if (!st.shieldDown && time - a.raisedAt < CAT_SHIELD_MIN_UP) return true
        if (incoming != null && incoming.isNotEmpty() && incoming.peek().time < time + window) return true
        if (time - a.lastHitAt < CAT_SHIELD_BEAM) return true
        if (missileEtaAt(a) < window) return true
        for (e in agents) {
            if (e.owner == a.owner || e.owner !in 0..1 || !alive(e) || e.down() || e.shooter == null) continue
            if (p.catShieldTargetOnly && targetOf(e) != a.index) continue
            val reach = e.ship.gunReach + e.ship.collisionRadius + a.ship.collisionRadius + e.lim.maxSpeed * window
            if (dist(a, e) < reach) return true
        }
        return false
    }

    /**
     * Vanilla's overload-avoidance drop (shields.md §1.4.2, simplified): from 0.2 flux, the seconds the shield can still
     * tank ((free flux + soft flux x (1 - flux level)) / incoming shield flux per second) against the ship's limit
     * (frigate 1 s, capital 3 s, else 2 s). The incoming rate is the larger of the last second's landed hits and the
     * hits queued for the next second, as shield flux. Kept up when a dangerous volume is already inbound (bigShotInArc,
     * all queued hits), when low on hull with the armor gone (or a front shield), or when the armor isn't clearly better
     * than the free flux and the shield lasts over ord(size) s.
     */
    private fun evalDrop(a: Agent, time: Float, incoming: PriorityQueue<Hit>?): Boolean {
        val st = a.stepper ?: return false
        val def = a.def ?: return false
        val level = st.flux / max(1f, st.maxFlux)
        if (level < 0.2f) return false
        var past = 0f
        for (x in a.shieldIn) past += x
        var next = 0f
        // bigShotInArc: a dangerous volume already inbound keeps the shield up to block it (no drop): armor damage of
        // everything inbound > half the armor rating and a quarter of the hull, or > 4x the armor rating
        var inboundArmor = 0f
        if (incoming != null) for (h in incoming) {
            if (h.time < time + 1f) next += st.shieldFluxOf(h)
            inboundArmor += h.damage * inputs.rules.armorMult[h.kind.ordinal]
        }
        val rating0 = def.armor?.rating ?: 0f
        if ((inboundArmor > 0.5f * rating0 && inboundArmor > 0.25f * st.hull) || inboundArmor > 4f * rating0) return false
        val rate = max(past * (1f / (SHIELD_RATE_STEPS * DT)), next)
        if (rate <= 0f) return false
        val soft = max(0f, st.flux - st.hardFlux)
        val tank = (st.maxFlux - st.flux + soft * min(1f, 1f - level)) / rate
        val rating = def.armor?.rating ?: 0f
        val armor = if (rating > 0f) max(0f, (1f - st.armorLostMax / rating) - 0.5f) * 2f else 0f
        val lowHull = st.hull < 150f * a.ord()
        if (lowHull && (armor < 0.2f || def.shield == ShieldKind.FRONT)) return false
        if (armor - 0.2f < 1f - level && tank > a.ord()) return false
        val limit = when (a.ship.hullClass) { HullClass.FRIGATE -> 1f; HullClass.CAPITAL -> 3f; else -> 2f }
        return tank < limit
    }

    /**
     * [VanillaSimParams.catDropRule]: FrameAI.overloadDrop's test ([DropRule.wants]) on this sim's state at step
     * [step]: the shield flux landed over the last second, and the planner's forecast of the raw landing over the next
     * second and [DropRule.HORIZON] s ([CatPolicy.incoming], as shield flux: the frame AI's flux per damage x the shield
     * damage taken). With no forecast covering the moment (the first snapshot, past an earlier run's end): the hits
     * queued for those windows or the last second's landed raw going on, whichever is more.
     */
    private fun catDrop(a: Agent, time: Float, step: Int, incoming: PriorityQueue<Hit>?): Boolean {
        val st = a.stepper ?: return false
        val def = a.def ?: return false
        if (def.shield == ShieldKind.NONE) return false
        if (st.flux / max(1f, st.maxFlux) < DropRule.MIN_LEVEL) return false
        var past = 0f
        for (x in a.shieldIn) past += x
        past /= SHIELD_RATE_STEPS * DT
        val per = def.fluxPerDamage * def.shieldDamageTakenMult
        val fc = catPolicy?.incoming(a.id)
        var next = fc?.sum(time, 1f)
        var ahead = fc?.sum(time, DropRule.HORIZON)
        if (next == null || ahead == null) {
            var q1 = 0f; var q3 = 0f
            if (incoming != null) for (h in incoming) {
                if (h.time < time + 1f) q1 += h.damage
                if (h.time < time + DropRule.HORIZON) q3 += h.damage
            }
            val last = step - 1
            val recent = if (last < 0) 0f else a.rawAll[last] - (if (last - SHIELD_RATE_STEPS >= 0) a.rawAll[last - SHIELD_RATE_STEPS] else 0f)
            val perSec = recent / (SHIELD_RATE_STEPS * DT)
            next = max(q1, perSec); ahead = max(q3, perSec * DropRule.HORIZON)
        }
        val rating = def.armor?.rating ?: 0f
        val armor = if (rating > 0f) max(0f, (1f - st.armorLostMax / rating) - 0.5f) * 2f else 0f
        val limit = when (a.ship.hullClass) { HullClass.FRIGATE -> 1f; HullClass.CAPITAL -> 3f; else -> 2f }
        return DropRule.wants(st.flux, st.hardFlux, st.maxFlux, past, next * per, ahead * per, armor, st.hull, a.ord(),
            def.shield == ShieldKind.FRONT, limit)
    }

    /** movement.md §4.3 shieldCovers: the biggest other threat lies within the shield's cover arc of the target. */
    private fun shieldCovers(a: Agent, t: Agent): Boolean {
        val def = a.def ?: return true
        if (def.shield == ShieldKind.NONE || def.shieldArc >= 359f) return true
        val lead = leadBearing(a, t)
        val cover = 0.6f * (def.shieldArc - 20f)
        var best: Agent? = null; var bestD = Float.MAX_VALUE
        for (e in agents) {
            if (e === t || e.owner == a.owner || e.owner !in 0..1 || !alive(e) || e.down()) continue
            val d = dist(a, e)
            if (d > e.threatRange() + e.ship.collisionRadius + a.ship.collisionRadius) continue
            if (d < bestD) { bestD = d; best = e }
        }
        val b = best ?: return true
        return abs(shortestRotation(lead, angleOf(b.body.x - a.body.x, b.body.y - a.body.y))) <= cover
    }

    /** decisions.md §4.2: too far ahead of friends fighting the same target (steady, cautious, timid vs bigger ships). */
    private fun aheadOfFriends(a: Agent, t: Agent): Boolean {
        val lowHull = (a.stepper?.hull ?: Float.MAX_VALUE) < 150f * a.ord()
        if (a.aggressive && !lowHull) return false
        if (a.ship.isPhaseShip || t.ord() <= a.ord() || t.disabled(3f, 4f)) return false
        val behindT = run {
            val dx = a.body.x - t.body.x; val dy = a.body.y - t.body.y; val d = max(1e-3f, length(dx, dy))
            val fx = cos(Math.toRadians(t.body.facing.toDouble())).toFloat(); val fy = sin(Math.toRadians(t.body.facing.toDouble())).toFloat()
            (dx * fx + dy * fy) / d < -0.67f
        }
        if (behindT) return false
        var sw = 0f; var sd = 0f
        for (f in agents) {
            if (f === a || f.owner != a.owner || !alive(f)) continue
            if (f.target >= 0 && f.target != t.index) continue
            val df = dist(f, t)
            if (df > 4000f) continue
            val w = f.weight()
            sw += w; sd += w * (df - (f.ranges?.maxGun ?: f.ship.weaponReach))
        }
        if (sw <= 0f) return false
        val avg = sd / sw
        val mine = dist(a, t) - (a.ranges?.maxGun ?: a.ship.weaponReach)
        var thr = when (a.personality) { "cautious" -> 100f; "timid" -> 10f; else -> 300f }
        if (a.def?.shield == ShieldKind.NONE && !a.ship.isPhaseShip) thr *= 0.5f
        return avg - mine > thr && avg > thr
    }

    /** movement.md §4.6: which way to strafe (+1 right). */
    private fun strafeSide(a: Agent, t: Agent, helplessT: Boolean): Int {
        if (a.sideCentroid != 0) return a.sideCentroid
        val fromNose = abs(shortestRotation(angleOf(a.body.x - t.body.x, a.body.y - t.body.y), t.body.facing))
        val muchBigger = t.ord() - a.ord() >= 2
        if (fromNose <= 120f && !muchBigger) {
            val tSmaller = t.ord() < a.ord()
            val sameSize = t.ord() == a.ord()
            val shielded = a.def?.shield != ShieldKind.NONE || a.ship.isPhaseShip
            var offensive = tSmaller || (sameSize && a.flux() <= 0.65f && shielded) ||
                (t.ord() > a.ord() && a.flux() <= 0.35f && t.flux() >= 0.75f && shielded) ||
                (a.fluxAvailable() > t.fluxAvailable() && shielded)
            if (a.aggressive && (!(t.ord() > a.ord()) || helplessT)) offensive = true
            return if (offensive) a.orbitSide else -a.orbitSide
        }
        // behind it, or it is much bigger: strafe toward its rear
        val rel = shortestRotation(t.body.facing, angleOf(a.body.x - t.body.x, a.body.y - t.body.y))
        return if (rel > 0f) 1 else -1
    }

    // --------------------------------------------------------------------------------------- movement helpers

    private class Cmd { var fwd = false; var back = false; var left = false; var right = false; var decel = false }
    private val strafeCmd = Cmd()

    /** movement.md §3.1: greedy thruster choice toward [heading] at full speed. */
    private fun moveInDirection(a: Agent, heading: Float, cmd: Cmd) {
        val b = a.body; val l = a.lim
        val hx = cos(Math.toRadians(heading.toDouble())).toFloat(); val hy = sin(Math.toRadians(heading.toDouble())).toFloat()
        val cur = b.vx * hx + b.vy * hy
        fun gain(dirDeg: Float, acc: Float): Float {
            var vx = b.vx + cos(Math.toRadians(dirDeg.toDouble())).toFloat() * acc / 60f
            var vy = b.vy + sin(Math.toRadians(dirDeg.toDouble())).toFloat() * acc / 60f
            val s = length(vx, vy)
            if (s >= l.maxSpeed && s > 0f) { vx *= l.maxSpeed / s; vy *= l.maxSpeed / s }
            return vx * hx + vy * hy - cur
        }
        val f = b.facing
        val gF = gain(f, l.acceleration); val gB = gain(f + 180f, l.deceleration)
        val gL = gain(f + 90f, l.acceleration * l.strafeFactor); val gR = gain(f - 90f, l.acceleration * l.strafeFactor)
        val best = max(0f, max(max(gF, gB), max(gL, gR)))
        val sum = max(0f, gF) + max(0f, gB) + max(0f, gL) + max(0f, gR)
        fun ok(g: Float) = g > 0f && (g > 0.75f * best || g > 0.33f * sum)
        var n = 0
        if (ok(gF) && gF > gB) { cmd.fwd = true; n++ }
        if (ok(gB) && gB > gF) { cmd.back = true; n++ }
        if (ok(gL) && gL > gR) { cmd.left = true; n++ }
        if (ok(gR) && gR > gL) { cmd.right = true; n++ }
        val speed = b.speed
        if (n < 2 && speed > 1f && (b.vx * hx + b.vy * hy) / speed < 0f) cmd.decel = true
    }

    /** movement.md §2 (engine physics) and §3.2 (turning to a facing). */
    private fun applyAndTurn(a: Agent, cmd: Cmd, wantFacing: Float, dt: Float, time: Float) {
        val b = a.body
        var desiredFacing = wantFacing
        a.disp?.let { ds ->
            var fx = 0f; var sx = 0f
            if (cmd.fwd) fx += 1f; if (cmd.back) fx -= 1f; if (cmd.left) sx += 1f; if (cmd.right) sx -= 1f
            displacerAI(a, ds, time, if (fx != 0f || sx != 0f) b.facing + angleOf(fx, sx) else Float.NaN, false, a.target)
        }
        a.mob?.let { run ->
            // the maneuver's wished velocity, from its thrust commands, for the jets AI
            var fx = 0f; var sx = 0f
            if (cmd.fwd) fx += 1f; if (cmd.back) fx -= 1f; if (cmd.left) sx += 1f; if (cmd.right) sx -= 1f
            var dvx = Float.NaN; var dvy = Float.NaN
            if (fx != 0f || sx != 0f) {
                val f = Math.toRadians(b.facing.toDouble()); val sd = Math.toRadians(b.facing + 90.0)
                val x = (fx * cos(f) + sx * cos(sd)).toFloat(); val y = (fx * sin(f) + sx * sin(sd)).toFloat()
                val n = sqrt(x * x + y * y)
                dvx = x / n * a.baseLim.maxSpeed; dvy = y / n * a.baseLim.maxSpeed
            }
            val backOff = a.backingOff || time < a.backOffFlagUntil
            mobilityAI(a, time, a.target, wantFacing, dvx, dvy, !a.backingOff, backOff)
            // burn drive / microburn: forced forward, no strafing; burn drive: no turning
            if (run.forward) { cmd.fwd = true; cmd.back = false; cmd.decel = false }
            if (run.noStrafe) { cmd.left = false; cmd.right = false }
            if (run.noTurn) desiredFacing = b.facing
        }
        val sys = a.ship.system
        val active = a.mob == null && sys != null && time < a.sysActiveUntil
        val base = if (active && sys!!.activeSpeedIncrease > 0f) EngineLimits(a.lim.maxSpeed + sys.activeSpeedIncrease,
            a.lim.acceleration * 2f, a.lim.deceleration * 2f, a.lim.strafeFactor, a.lim.turnAcceleration, a.lim.maxTurnRate)
            else a.lim
        // phased: the ship's own clock runs at x3 (dt above), and PhaseCloakStats cuts its top speed with hard flux
        // (x 0.33 + 0.67 (1 - min(1, hard / 0.5))); a snapshot taken phased has that cut in its captured top speed.
        // The old stand-in (no dilation): x2 speeds and turning while phased.
        val l = if (!a.phased) base
            else if (p.phaseDilation) EngineLimits(base.maxSpeed * phaseSpeedMult(a.hard()) / a.capturedPhaseSpeedMult, base.acceleration,
                base.deceleration, base.strafeFactor, base.turnAcceleration, base.maxTurnRate)
            else EngineLimits(base.maxSpeed * 2f, base.acceleration * 2f, base.deceleration * 2f,
                base.strafeFactor, base.turnAcceleration * 2f, base.maxTurnRate * 2f)
        fun push(dirDeg: Float, acc: Float, bleed: Float) {
            b.vx += cos(Math.toRadians(dirDeg.toDouble())).toFloat() * acc * dt
            b.vy += sin(Math.toRadians(dirDeg.toDouble())).toFloat() * acc * dt
            val s = b.speed
            if (s > l.maxSpeed) { val ns = max(l.maxSpeed, s - bleed * dt); b.vx *= ns / s; b.vy *= ns / s }
        }
        val bleedFB = 2f * max(l.acceleration, l.deceleration)
        if (cmd.fwd) push(b.facing, l.acceleration, bleedFB)
        if (cmd.back) push(b.facing + 180f, l.deceleration, bleedFB)
        if (cmd.left) push(b.facing + 90f, l.acceleration * l.strafeFactor, 2f * l.acceleration)
        if (cmd.right) push(b.facing - 90f, l.acceleration * l.strafeFactor, 2f * l.acceleration)
        if (cmd.decel) {
            val s = b.speed
            if (s <= 1f || s <= l.deceleration * dt) { b.vx = 0f; b.vy = 0f } else { val ns = s - l.deceleration * dt; b.vx *= ns / s; b.vy *= ns / s }
        }
        if (!cmd.fwd && !cmd.back && !cmd.left && !cmd.right && !cmd.decel) {
            val s = b.speed
            if (s > l.maxSpeed) { val ns = max(l.maxSpeed, s - 2f * l.acceleration * dt); b.vx *= ns / s; b.vy *= ns / s }
        }
        // turning: thrust toward the desired facing unless coasting lands within 1°, brake when it would overshoot
        val turnDecel = 0.5f * l.turnAcceleration
        val w = b.angularVelocity
        val stop = w * w / (2f * turnDecel)
        val predicted = b.facing + Math.signum(w) * stop
        if (abs(shortestRotation(predicted, desiredFacing)) > 1f) {
            var dir = Math.signum(shortestRotation(b.facing, desiredFacing))
            if (Math.signum(w) == dir && stop > abs(shortestRotation(b.facing, desiredFacing))) dir = -dir
            var nw = w + dir * l.turnAcceleration * dt
            if (abs(nw) > l.maxTurnRate) nw = Math.signum(nw) * max(l.maxTurnRate, abs(w) - 2f * l.turnAcceleration * dt)
            b.angularVelocity = nw
        } else {
            val dec = turnDecel * dt
            b.angularVelocity = if (abs(w) <= dec) 0f else w - Math.signum(w) * dec
        }
        b.facing = normalizeAngle(b.facing + b.angularVelocity * dt)
        b.x += b.vx * dt; b.y += b.vy * dt
        // a burst system (burn drive and the like) jumps along the way it is going, spread over its active time
        if (active && sys!!.burstPotential > 0f) {
            val s = b.speed
            if (s > 1f) { val jump = sys.burstPotential / max(sys.activeTime, DT) * dt; b.x += b.vx / s * jump; b.y += b.vy / s * jump }
        }
    }

    /**
     * The mobility system (the pursuer's rule, plan section 5.4; vanilla's system AIs are per system and not
     * decoded): fired when ready and [want] (a long approach, or a flee inside an enemy's reach), not while it can't act.
     */
    private fun mobility(a: Agent, time: Float, want: Boolean) {
        val sys = a.ship.system ?: return
        if (a.mob != null || a.disp != null) return
        if (!want || Tuning.fleetSystems < 0.5f || time < a.sysActiveUntil || time < a.sysReadyAt || a.down()) return
        if (sys.burstPotential <= 0f && sys.activeSpeedIncrease <= 0f) return
        a.sysActiveUntil = time + sys.activeTime
        a.sysReadyAt = time + sys.activeTime + sys.cooldown
        a.sysStarts += time
    }

    /**
     * One step of [a]'s mobility system ([MobilityRun]): its clock, its flux per second (forced off when it can't be
     * paid), this step's engine limits, and the averages its AI reads.
     */
    /**
     * Vanilla's zero-flux boost (FluxTracker.isEngineBoostActive, engine controller): + its speed and 10 deg/s of turn
     * rate while the flux level is at or below the ship's zero-flux level, after 1 s there; off when venting or
     * overloaded. The sim used to keep a ship captured at zero flux boosted all horizon, firing or not (n46-n47: sim
     * frigates and destroyers ended 160-330 closer to their enemies than real at +10 s).
     */
    private fun boostTick(a: Agent) {
        if (a.boostSpeed <= 0f || !p.modelZeroFluxBoost) return
        val st = a.stepper
        val level = a.ship.zeroFluxLevel
        val maxF = max(1f, st?.maxFlux ?: 1f)
        // vanilla (String.java:250-283, 405-425): the timer runs while the flux level is at or below the minimum; any
        // increase that takes flux above it (shield upkeep, firing, hits) resets it; venting / overloaded reset it
        val rose = st != null && st.risePeak >= 0f && st.risePeak / maxF > level
        val zero = st != null && !a.down() && st.flux / maxF <= level + 1e-4f
        a.zeroFor = if (zero && !rose) a.zeroFor + DT else 0f
        a.baseLim = if (zero && a.zeroFor >= BOOST_DELAY) a.boostedLim else a.cruiseLim
    }

    private fun tickMobility(a: Agent, run: MobilityRun) {
        run.advance(DT)
        val st = a.stepper
        // venting or overloaded: the system goes to charge-down (n49: 99 of 115 short real jets phases coincide with a
        // vent or overload; the sim ran them the full 5 s)
        if (p.downStopsSystem && run.on && a.down()) run.stop()
        if (run.on && run.info.fluxPerSecond > 0f && st != null) {
            val f = run.info.fluxPerSecond * DT
            if (st.flux + f > st.maxFlux || a.down()) run.stop() else st.addFlux(f)
        }
        a.lim = run.limits(a.baseLim)
        if (abs(a.body.angularVelocity) < max(5f, a.baseLim.turnAcceleration * 0.5f)) a.settledFor += DT * a.tm() else a.settledFor = 0f
        val k = DT / 5f
        a.backOffAvg += ((if (a.backingOff) 1f else 0f) - a.backOffAvg) * k
        val h = a.hard()
        a.hardSlope += ((h - a.lastHardLvl) / DT - a.hardSlope) * k
        a.lastHardLvl = h
    }

    private val mobView = MobilityView()

    /**
     * Vanilla's AI for [a]'s mobility system ([MobilityRun.wantsUse], [MobilityRun.wantsStop]) at its evaluation
     * times, on the maneuver's wished facing and velocity (NaN: none) and its target agent ([target], -1: none).
     * Activation needs the system ready, the ship not venting or overloaded, and the flux to pay for it.
     */
    private fun mobilityAI(a: Agent, time: Float, target: Int, desiredFacing: Float, dvx: Float, dvy: Float,
                           engaged: Boolean, backOff: Boolean) {
        val run = a.mob ?: return
        if (!run.due(time)) return
        if (!run.on && (!run.ready() || a.down())) return
        val st = a.stepper
        if (!run.on && st != null && st.flux + run.info.fluxPerUse > st.maxFlux) return
        val v = mobView
        val b = a.body
        v.speed = b.speed; v.vx = b.vx; v.vy = b.vy; v.facing = b.facing; v.angularVelocity = b.angularVelocity
        v.maxSpeed = a.baseLim.maxSpeed; v.acceleration = a.baseLim.acceleration; v.deceleration = a.baseLim.deceleration
        v.maxTurnRate = a.baseLim.maxTurnRate; v.turnAcceleration = a.baseLim.turnAcceleration
        v.collisionRadius = a.ship.collisionRadius
        v.desiredFacing = desiredFacing; v.desiredVx = dvx; v.desiredVy = dvy
        v.flux = a.flux(); v.hardFlux = a.hard()
        v.engaged = engaged; v.backOff = backOff
        v.backingOffAvg = a.backOffAvg; v.hardSlope = a.hardSlope
        // the nearest enemy ship (frigate or bigger): moving away faster than 20 su/s?
        var near: Agent? = null; var nearD = Float.MAX_VALUE
        for (e in agents) {
            if (e.owner == a.owner || e.owner !in 0..1 || !alive(e)) continue
            val dd = dist(a, e)
            if (dd < nearD) { nearD = dd; near = e }
        }
        v.enemyReceding = near != null && nearD > 1f &&
            ((near.body.x - b.x) * (near.body.vx - b.vx) + (near.body.y - b.y) * (near.body.vy - b.vy)) / nearD > 20f
        val t = if (target >= 0 && alive(agents[target])) agents[target] else null
        if (t == null) v.targetDist = Float.NaN else {
            val dd = max(1f, dist(a, t))
            v.targetDist = dd
            v.targetOff = shortestRotation(b.facing, angleOf(t.body.x - b.x, t.body.y - b.y))
            v.closingSpeed = -((t.body.x - b.x) * (t.body.vx - b.vx) + (t.body.y - b.y) * (t.body.vy - b.vy)) / dd
            v.targetFlux = t.flux()
            v.targetBigger = t.ord() > a.ord(); v.targetSmaller = t.ord() < a.ord()
            v.behindTarget = abs(shortestRotation(t.body.facing, angleOf(b.x - t.body.x, b.y - t.body.y))) > 90f
        }
        v.pathSafe = dashPathSafe(a, run) && (!p.burnVetoes || burnPathClear(a, run, target, time))
        if (run.on) { if (run.wantsStop(v)) run.stop(); return }
        val want = if (run.kind == MobilityKind.BURN && p.burnRules) burnToggleWant(a, run, t, time, backOff)
            else if (run.kind == MobilityKind.MICROBURN && p.microburnRules) microburnWant(a, run, t, time, backOff)
            else run.wantsUse(v)
        if (want) { if (run.info.fluxPerUse > 0f) st?.addFlux(run.info.fluxPerUse); run.use(); a.sysStarts += time }
    }

    /**
     * The dash's safe-path test, simplified to vanilla's ally-in-path check: no live allied ship of [a]'s size or
     * bigger ahead (within its radius plus [a]'s of the line along its facing) over the dash's look-ahead.
     */
    private fun dashPathSafe(a: Agent, run: MobilityRun): Boolean {
        if (run.kind != MobilityKind.BURN && run.kind != MobilityKind.MICROBURN) return true
        val look = if (run.kind == MobilityKind.MICROBURN) 400f + a.ship.collisionRadius + 500f
            else 3f * (a.baseLim.maxSpeed + 200f)
        val f = Math.toRadians(a.body.facing.toDouble())
        val ux = cos(f).toFloat(); val uy = sin(f).toFloat()
        for (e in agents) {
            if (e === a || e.owner != a.owner || !alive(e) || e.ord() < a.ord()) continue
            val dx = e.body.x - a.body.x; val dy = e.body.y - a.body.y
            val along = dx * ux + dy * uy
            if (along <= 0f || along > look) continue
            if (abs(dx * uy - dy * ux) < e.ship.collisionRadius + a.ship.collisionRadius) return false
        }
        return true
    }

    /**
     * The burn drive's other path vetoes (systems.md §9.2, A.java:84-612): look-ahead L = 3 x the burning speed; an
     * enemy ship in a 30-degree cone to L, a hostile missile in a 210-degree arc to L + r, or `surrounded` (enemies of
     * size >= own - 2 within 2200 of the end point, one other than the target more than 60 deg off the line from
     * their centroid to the ship; not when reckless, nor when the end point isn't closer to that centroid by 0.1 L).
     */
    private fun burnPathClear(a: Agent, run: MobilityRun, target: Int, time: Float): Boolean {
        if (run.kind != MobilityKind.BURN) return true
        val speed = run.activeSpeed(a.baseLim.maxSpeed)
        val look = 3f * speed
        val f = Math.toRadians(a.body.facing.toDouble())
        val ux = cos(f).toFloat(); val uy = sin(f).toFloat()
        val ex = a.body.x + ux * look; val ey = a.body.y + uy * look
        // friendly-fire danger along the dash (A.java:238: speed, 2.5 s, the look-ahead)
        if (p.dashFfDanger && ffDanger(a, target, ex, ey, speed, 2.5f, look) > 0.1f) return false
        for (e in agents) {
            // ships of size >= smaller(mine), one size smaller again for weak armor and again for low hull; the target counts
            if (e.owner == a.owner || e.owner !in 0..1 || !alive(e) || e.ship.hullClass == HullClass.FIGHTER ||
                e.ord() < a.ord() - 1 - burnSizeDrop(a)) continue
            val dx = e.body.x - a.body.x; val dy = e.body.y - a.body.y
            val d = length(dx, dy)
            if (d > look + a.ship.collisionRadius + e.ship.collisionRadius || d < 1f) continue
            if (abs(shortestRotation(a.body.facing, angleOf(dx, dy))) <= 15f) return false
        }
        val xy = missileXY(a.owner)
        var k = 0
        while (k < xy.size) {
            val dx = xy[k] - a.body.x; val dy = xy[k + 1] - a.body.y
            if (length(dx, dy) <= look + a.ship.collisionRadius && abs(shortestRotation(a.body.facing, angleOf(dx, dy))) <= 105f) return false
            k += 2
        }
        if (a.reckless) return true
        // chasingFar (A.java:939-984): not backing off, the maneuver's target beyond MANEUVER_RANGE_FROM_TARGET + 100
        // (+ r when closing >= 10)
        val mr = a.ship.maneuverRange
        if (p.chasingFar && mr != null && target >= 0 && !a.backingOff && time >= a.backOffFlagUntil) {
            val t = agents[target]
            val extra = if (closing(t, a) >= 10f) a.ship.collisionRadius + 100f else 100f
            if (dist(a, t) > mr + extra) return true
        }
        var cx = 0f; var cy = 0f; var w = 0f
        // (not modelled: vanilla's fighters near frigates/destroyers; MANEUVER_RANGE_FROM_TARGET as captured, all horizon)
        val near = agents.filter { e -> e.owner != a.owner && e.owner in 0..1 && alive(e) && e.ship.hullClass != HullClass.FIGHTER &&
            (e.ord() >= a.ord() - 2 || e.ship.hullClass == HullClass.DESTROYER) && length(e.body.x - ex, e.body.y - ey) <= 2200f }
        for (e in near) { val s = sizeNum(e); cx += e.body.x * s; cy += e.body.y * s; w += s }
        if (w <= 0f) return true
        cx /= w; cy /= w
        // moving away from the centroid: not surrounded
        if (length(ex - cx, ey - cy) > length(a.body.x - cx, a.body.y - cy) - 0.1f * look) return true
        // vanilla (A.java:886-899): the angle between centroid->enemy and enemy->ship, for each enemy but the target
        for (e in near) {
            if (e.index == target) continue
            val ang = abs(shortestRotation(angleOf(e.body.x - cx, e.body.y - cy), angleOf(a.body.x - e.body.x, a.body.y - e.body.y)))
            if (ang > 60f) return false
        }
        return true
    }

    /**
     * Vanilla's DRONE_STRIKE AI (ai/system/dosuper.java) at its 0.125-0.25 s interval: with a drone and the flux for a
     * use (flux + use < 0.95), the best enemy ship in reach (its distance, and its distance after the missile's flight,
     * within range + r - 50) by score 1, +2 no shield (not phase), +2 PD under a third of its weapons, +4 overloaded or
     * venting past the flight, +3 high flux (>= 0.9 or under 1,200 free) with 20 % of its hull in raw damage over the
     * last 10 s, x2 for the ship's own target. Fires at it when the score is >= 5 and reaches the threshold 4 +
     * slow-replacement + flux terms + nearby missiles and fighter wings + 3 per missing drone; with every drone, low
     * flux and nothing around it also fires (score >= 5) unless the target isn't down and a roll above
     * (its flux - 0.75) fails (then a 1 s pause). Returns the target's agent index, or -1.
     */
    private fun droneStrikeAI(g: Gun, a: Agent, time: Float, i: Int, fighters: Array<Fighter>, threat: SystemThreat): Int {
        if (time < g.dsNextEval) return -1
        fun roll(salt: Int) = (hash(a.id + (i * 7 + salt)) % 1000) / 1000f
        g.dsNextEval = time + 0.125f + 0.125f * roll(1)
        if (a.down()) return -1
        val maxD = g.dsMax
        val dr = g.dsDrones.toInt()
        if (dr <= 0) return -1
        val st = a.stepper ?: return -1
        val use = threat.fluxPerUse / max(1f, st.maxFlux)
        val flux = a.flux()
        if (flux + use >= 0.95f) return -1
        val speed = max(1f, threat.speed)
        val win = (10f / DT).toInt()
        val ownTarget = targetOf(a)
        var best = -1; var bestScore = 0f
        for (e in agents) {
            if (e.owner == a.owner || e.owner !in 0..1 || !alive(e) || e.ship.hullClass == HullClass.FIGHTER) continue
            val d = dist(a, e)
            val lim = threat.range + e.ship.collisionRadius - 50f
            if (d > lim) continue
            val flight = d / speed
            // closing speed of the target alone (Misc.getClosingSpeed with the shooter still)
            val ux = (e.body.x - a.body.x) / max(1f, d); val uy = (e.body.y - a.body.y) / max(1f, d)
            val closingV = -(e.body.vx * ux + e.body.vy * uy)
            if (d - flight * closingV > lim) continue
            var pd = 0f; var tot = 1e-4f
            for (w in inputs.shooterById[e.id]?.weapons ?: emptyList()) {
                if (!w.pd) continue
                val wt = when (w.size) { 3 -> 4f; 2 -> 2f; else -> 1f }
                pd += wt; tot += wt
            }
            var s = 1f
            if ((e.def?.shield ?: ShieldKind.NONE) == ShieldKind.NONE && !e.ship.isPhaseShip) s += 2f
            if (pd / tot < 0.34f) s += 2f
            if (e.down() && max(e.overloadLeft(), e.ventLeft()) > flight) s += 4f
            val hiFlux = e.flux() >= 0.9f || e.fluxAvailable() < 1200f
            // damage over the last 10 s: the sim's own (raw, all deliveries) plus the captured history before the
            // snapshot, aging out as the window slides past it (it started at zero: n49 seed 5, first strikes missed)
            val before = (e.def?.recentDamage ?: -1f).coerceAtLeast(0f) * max(0f, 1f - time / 10f)
            val recent = before + if (i > 0) e.rawAll[i - 1] - (if (i - 1 - win >= 0) e.rawAll[i - 1 - win] else 0f) else 0f
            if (hiFlux && recent >= 0.2f * max(1f, e.def?.maxHull ?: 1f)) s += 3f
            // x2 for the ship's own target (vanilla: BasicShipAI's target; a CAT ship's is its steering target)
            if (e.index == ownTarget || e.index == g.planAgent) s *= 2f
            if (s > bestScore) { bestScore = s; best = e.index }
        }
        // the missile term: vanilla's threat count within 10 s plus its heavy-missile count within 1,500
        // (dosuper.java:227-234; N.Õ00000(ship, 10) + N.Ô00000(ship, 0, 360, 1500)). Before n58 every hostile missile
        // within 1,500 counted: a cloud of slow fragmentation missiles raised the threshold 5 -> 11 and the drone
        // strike never fired (n54b seed 5, agents/systems54); enemy fighter wings within 2,000 (4,000 when they go
        // for this ship)
        val missiles = if (p.droneStrikeMissileFilter) missileThreats(a, 10f) + missileHeavy(a, 1500f) else {
            val xy = missileXY(a.owner)
            var n = 0
            var k = 0
            while (k < xy.size) { if (length(xy[k] - a.body.x, xy[k + 1] - a.body.y) <= 1500f) n++; k += 2 }
            n
        }
        val wings = HashSet<String>()
        for (f in fighters) {
            if (f.ship.owner == a.owner || f.ship.owner !in 0..1) continue
            val reach = if (f.target == a.index) 4000f else 2000f
            if (length(f.body.x - a.body.x, f.body.y - a.body.y) < reach) wings += f.ship.carrierId ?: f.ship.id
        }
        val rate = threat.replacementRate
        val lowFlux = flux < 0.2f
        val fluxOk = flux + use < 0.8f
        var strike = missiles <= 0 && wings.isEmpty() && rate >= 1f && lowFlux && dr >= maxD
        if (best >= 0) {
            val t = agents[best]
            val down = t.down() && max(t.overloadLeft(), t.ventLeft()) > dist(a, t) / speed
            if (!down) {
                val chance = (t.flux() - 0.75f) * 4f * 0.25f
                if (roll(2) > chance) { strike = false; g.dsNextEval = time + 1f }
                if (dr < maxD && maxD > 1) strike = false
            }
        }
        val thr = 4f + Math.round((1f - rate) * 10f) + (if (lowFlux) -1f else 0f) + (if (fluxOk) 2f else 0f) +
            missiles + wings.size + (maxD - dr) * 3f
        if (bestScore >= thr) strike = true
        return if (strike && best >= 0 && bestScore >= 5f) best else -1
    }

    /**
     * Vanilla's DamperFieldAI (systems.md §3.2, O00O.java:18-215) every ~0.1 s, on the sim's view of incoming damage
     * (the hits queued for the ship, their source positions giving the direction):
     * USE on a big inbound hit (armor damage over half the armor rating or a quarter of the hull) arriving within 1 s
     * that the shield won't take (down, or the overload drop wants it down; not when low on hull with a shield), on
     * the shield's overload-avoidance drop, or on sustained pressure (armor damage queued against an unshielded hull
     * over armor + 10 % hull). Not modelled: the primary threat's armor arc, a dying target about to explode, the
     * omega's disabled-weapons rule.
     */
    private fun damperAI(a: Agent, dm: Damper, time: Float, incoming: PriorityQueue<Hit>?) {
        val st = a.stepper ?: return
        val def = a.def ?: return
        dm.regen(DT * a.tm())
        if (dm.onUntil >= 0f) {
            if (time < dm.onUntil) { if (!a.cat) st.shieldDown = true; return }
            dm.onUntil = -1f
        }
        if (time < dm.nextEval || dm.charges < 1f || a.down()) return
        dm.nextEval = time + 0.1f
        val rating = def.armor?.rating ?: 0f
        val maxHull = max(1f, def.maxHull)
        // the evaluated arc (C.java:101-130): the shield's when it is up, else toward the primary threat (its target)
        val shieldUp = def.shield != ShieldKind.NONE && st.shieldUp
        val arcCentre = if (shieldUp) a.body.facing + def.shieldOffset
            else if (a.target >= 0) angleOf(agents[a.target].body.x - a.body.x, agents[a.target].body.y - a.body.y) else a.body.facing
        val arcHalf = (if (def.shield != ShieldKind.NONE) def.shieldArc else 90f) / 2f
        var soon = 0f; var outside = 0f; var minEta = Float.MAX_VALUE
        if (incoming != null) for (h in incoming) {
            val armorDmg = h.damage * inputs.rules.armorMult[h.kind.ordinal]
            val eta = max(0f, h.time - time)
            if (h.time < time + 1f) { soon += armorDmg; minEta = min(minEta, eta) }
            // per second (C.java:578-585: damage / max(eta, 1 kinetic, else 3)), only shots over 5 % of max hull or
            // 25 % of the hull, and only from outside the evaluated arc
            if (armorDmg < 0.05f * maxHull && armorDmg < 0.25f * st.hull) continue
            val from = angleOf(h.fromX - a.body.x, h.fromY - a.body.y)
            if (abs(shortestRotation(arcCentre, from)) <= arcHalf) continue
            outside += armorDmg / max(eta, if (h.kind == DamageKind.KINETIC) 1f else 3f)
        }
        // bigShot needs an imminent hostile missile (O00O.java:97, missileDir); the sim fired on any 2-3 HE shots
        val missileSoon = missileEtaAt(a) < 2f
        val bigShot = missileSoon && minEta < 1f && (soon > 0.5f * rating || soon > 0.25f * st.hull)
        val lowHull = st.hull < 150f * a.ord()
        val shielded = def.shield != ShieldKind.NONE
        val covered = shielded && st.shieldUp
        val drop = shielded && evalDrop(a, time, incoming)
        val budget = rating + 0.1f * st.hull
        var pressure = outside > budget
        if (!covered && lowHull && outside > 0.25f * budget) pressure = true
        val use = if (shielded) (bigShot && !lowHull && (drop || !covered)) || drop || pressure
            else bigShot || pressure
        if (!use) return
        dm.charges -= 1f
        val m = if (a.ord() >= 4) 0.5f else 0.33f
        val armorMult = (def.armor?.armorDamageTakenMult ?: 1f) * m
        val hullMult = (def.armor?.hullDamageTakenMult ?: 1f) * m
        st.useSystem(DefenseSystem(dm.duration, 0f, def.shieldDamageTakenMult, armorMult, hullMult, def.upkeep,
            noShield = true, noVent = true, noFiring = !dm.omega), dm.duration)
        dm.onUntil = time + dm.duration / max(0.01f, a.tm())
        a.sysStarts += time
        if (!a.cat) st.shieldDown = true
    }

    /**
     * Vanilla's EMP AI trigger (L.java:15-59, _c91.getPotentialTargets(false)): with flux <= 0.9 (before the use's
     * cost) and not down, an enemy missile within 500, an enemy fighter within the radii + 500, or an enemy ship (not
     * phased) within the radii + 500 whose engines (its rear) lie within 500 + my radius and aren't behind its raised
     * shield (unless its flux > 0.95). The sim fired it whenever ready with its target within 600 (n50: CAT Omens 0.98
     * vs 0.67 real per 10 s; a real Omen facing a shielded Kite held it 13 s). Returns the ship trigger's agent index,
     * -1 for a missile / fighter trigger, -2 for none.
     */
    private fun empTrigger(a: Agent, fighters: Array<Fighter>): Int {
        if (a.down() || a.flux() > 0.9f) return -2
        val b = a.body
        var ship = -2
        var bestD = Float.MAX_VALUE
        for (e in agents) {
            if (e.owner == a.owner || e.owner !in 0..1 || !alive(e) || e.phased) continue
            val d = dist(a, e)
            if (d > a.ship.collisionRadius + e.ship.collisionRadius + 500f) continue
            val f = Math.toRadians(e.body.facing.toDouble())
            val rx = e.body.x - cos(f).toFloat() * e.ship.collisionRadius * 0.8f
            val ry = e.body.y - sin(f).toFloat() * e.ship.collisionRadius * 0.8f
            if (length(rx - b.x, ry - b.y) > 500f + a.ship.collisionRadius) continue
            val est = e.stepper
            val edef = e.def
            if (est != null && edef != null && est.shieldUp && e.flux() <= 0.95f) {
                val toMe = angleOf(b.x - e.body.x, b.y - e.body.y)
                val covers = edef.shield == ShieldKind.OMNI || abs(shortestRotation(e.body.facing + edef.shieldOffset, toMe)) <= edef.shieldArc / 2f
                if (covers) continue
            }
            if (d < bestD) { bestD = d; ship = e.index }
        }
        if (ship >= 0) return ship
        for (f in fighters) {
            if (f.ship.owner == a.owner || f.ship.owner !in 0..1) continue
            if (length(f.body.x - b.x, f.body.y - b.y) <= a.ship.collisionRadius + f.ship.collisionRadius + 500f) return -1
        }
        val xy = missileXY(a.owner)
        var k = 0
        while (k < xy.size) { if (length(xy[k] - b.x, xy[k + 1] - b.y) <= 500f + a.ship.collisionRadius) return -1; k += 2 }
        return -2
    }

    /**
     * Vanilla's acausal disruptor AI (ai/system/While.java, every 0.0625-0.125 s) and its effect: on the ship's
     * target (not down, not a fighter), with flux + the use's cost <= 0.85, wanted when the target is phased (or a
     * phase ship), or its shield covers this ship (within min(arc + 20, active arc + 40)), or allies are within a
     * 120-deg cone toward it out to 2,000; used when it is within the reach + 0.56 x the radii. At full effect (after
     * the charge-up) the target, if still not down, overloads for 1 s (base). Not modelled before n52: a Harbinger
     * overloaded a Fury at 0.15 flux and a Medusa at 0.06 (n51 seed 8, ~20 % of CAT's hull lost there).
     */
    private fun disruptorAI(a: Agent, dz: Disruptor, time: Float) {
        if (dz.hitAt >= 0f && time >= dz.hitAt) {
            val t = agents[dz.target]
            if (alive(t) && !t.down()) t.stepper?.forceOverload(1f)
            dz.hitAt = -1f
        }
        if (time < dz.nextEval || dz.hitAt >= 0f || time < dz.readyAt) return
        dz.nextEval = time + 0.0625f + 0.0625f * ((hash(a.id + (time * 16f).toInt()) % 1000) / 1000f)
        // a phased ship can't use its system (Harbingers are phased much of the time: n52 sim 1.2-1.3 uses per 10 s vs 0.1-0.3)
        if (a.down() || a.phased) return
        val ti = targetOf(a)
        if (ti < 0) return
        val t = agents[ti]
        if (!alive(t) || t.down() || t.ship.hullClass == HullClass.FIGHTER) return
        val st = a.stepper ?: return
        if (a.flux() + dz.info.fluxPerUse / max(1f, st.maxFlux) > 0.85f) return
        val d = dist(a, t)
        val reach = dz.range + 0.75f * 0.75f * (a.ship.collisionRadius + t.ship.collisionRadius)
        if (d > reach) return
        val tdef = t.def
        var want = t.phased || t.info?.phase != null
        if (!want && tdef != null && tdef.shield != ShieldKind.NONE && t.stepper?.shieldUp == true) {
            val toMe = angleOf(a.body.x - t.body.x, a.body.y - t.body.y)
            val facing = if (tdef.shield == ShieldKind.OMNI && !t.omniNow.isNaN()) t.omniNow else t.body.facing + tdef.shieldOffset
            want = abs(shortestRotation(facing, toMe)) <= tdef.shieldArc / 2f + 10f
        }
        if (!want) {
            val toT = angleOf(t.body.x - a.body.x, t.body.y - a.body.y)
            want = agents.any { f -> f !== a && f.owner == a.owner && alive(f) && f.ship.hullClass != HullClass.FIGHTER &&
                dist(a, f) <= 2000f && abs(shortestRotation(toT, angleOf(f.body.x - a.body.x, f.body.y - a.body.y))) <= 60f }
        }
        if (!want) return
        if (dz.info.fluxPerUse > 0f) st.addFlux(dz.info.fluxPerUse)
        dz.target = ti
        dz.hitAt = time + dz.inTime / max(0.01f, a.tm())
        dz.readyAt = time + dz.cycle / max(0.01f, a.tm())
        a.sysStarts += time
    }

    /**
     * The agent [e] is fighting: its own target, or a CAT ship's steering target (its agent index directly: this used
     * to go index -> id -> indexOfFirst, a string scan per call, and omniAim calls it per shield x enemy x step).
     */
    private fun targetOf(e: Agent): Int = if (!e.cat) e.target
        else steering?.takeIf { it.steers(e) }?.targetIndex(e) ?: -1

    /**
     * Vanilla's omni shield aim (shields.md §2.1, if.java:194-253): at the primary threat (the enemy with the highest
     * threat: weapon-size weights S1 M2 L4 of its weapons in range x 1.05 + radii, full when it is on this ship, a
     * quarter otherwise), leaning toward the second one by min((arc - 10) x 0.6, the angle between) / 2; the shield
     * turns there at 100 / radius rad/s. The sim used to snap it each step onto the shooter landing the most this step
     * (n51 seed 8: a real Odyssey's shield stayed on a close Omen while a Fury behind it landed 17k; the sim blocked
     * the Fury). Not modelled: facing an inbound missile.
     */
    private fun omniAim(a: Agent): Float {
        val def = a.def!!
        if (a.omniNow.isNaN()) a.omniNow = normalizeAngle(a.body.facing + def.shieldOffset)
        var best = -1; var bestT = 0f; var second = -1; var secondT = 0f
        for (e in agents) {
            if (e.owner == a.owner || e.owner !in 0..1 || !alive(e) || e.ship.hullClass == HullClass.FIGHTER) continue
            val d = dist(a, e) - a.ship.collisionRadius - e.ship.collisionRadius
            // the weights of its weapons whose range x 1.05 reaches d: by reach, longest first, summed until one falls
            // short (sums of 1, 2 and 4 are exact in any order, so the same t as the weapon-order loop)
            val thr = e.threatReach
            var t = 0f
            var k = 0
            while (k < thr.size && d <= thr[k]) { t = e.threatCum[k]; k++ }
            if (t <= 0f) continue
            if (targetOf(e) != a.index) t *= 0.25f
            if (t > bestT) { second = best; secondT = bestT; best = e.index; bestT = t }
            else if (t > secondT) { second = e.index; secondT = t }
        }
        if (best >= 0) {
            val p0 = agents[best]
            var aim = angleOf(p0.body.x - a.body.x, p0.body.y - a.body.y)
            if (second >= 0) {
                val s0 = agents[second]
                val b = angleOf(s0.body.x - a.body.x, s0.body.y - a.body.y)
                val diff = shortestRotation(aim, b)
                aim += min((def.shieldArc - 10f) * 0.6f, abs(diff)) * 0.5f * (if (diff >= 0f) 1f else -1f)
            }
            val rate = Math.toDegrees(100.0 / max(1f, def.hitRadius)).toFloat()
            val turn = shortestRotation(a.omniNow, aim)
            val step = rate * DT * a.tm()
            a.omniNow = normalizeAngle(a.omniNow + turn.coerceIn(-step, step))
        }
        return a.omniNow
    }

    private val shadowOut = FloatArray(3)

    /**
     * What vanilla's strafe would wish for a CAT ship (its shadow BasicShipAI, under CAT's engines): the core move rule
     * on vanilla's own hold range (the base engagement range + radii): close beyond hold + 20, open inside hold - 100,
     * else orbit, at full speed, facing the target. [vx, vy, facing] or null (no target).
     */
    private fun shadowStrafe(a: Agent, target: Int): FloatArray? {
        if (target < 0) return null
        val t = agents[target]
        if (!alive(t)) return null
        val d = dist(a, t)
        val hold = (a.ranges?.base ?: a.ship.weaponReach) + radii(a, t)
        val bearing = angleOf(t.body.x - a.body.x, t.body.y - a.body.y)
        val dir = when {
            d > hold + 20f -> bearing
            d < hold - 100f -> bearing + 180f
            else -> bearing + 90f * a.orbitSide
        }
        val r = Math.toRadians(dir.toDouble())
        shadowOut[0] = cos(r).toFloat() * a.baseLim.maxSpeed
        shadowOut[1] = sin(r).toFloat() * a.baseLim.maxSpeed
        shadowOut[2] = bearing + a.ship.bestFacingOffset.coerceIn(-80f, 80f)
        return shadowOut
    }

    /** Weak armor (armor ahead under 75% of its rating: the worst region's loss here) and low hull (< 150 x size): each one size down. */
    private fun armorFine(a: Agent): Boolean {
        val rating = a.def?.armor?.rating ?: return true
        if (rating <= 0f) return true
        return (rating - (a.stepper?.armorLostMax ?: 0f)) / rating >= 0.75f
    }
    private fun lowHull(a: Agent) = (a.stepper?.hull ?: Float.MAX_VALUE) < 150f * a.ord()
    private fun burnSizeDrop(a: Agent) = (if (armorFine(a)) 0 else 1) + (if (lowHull(a)) 1 else 0)

    /**
     * Vanilla's burn drive toggle activation (A.java:375-605, systems.md §9.2), for a ship with no orders, not
     * retreating: the coast-out rule with no target, then the attack dashes R1-R6 and the dodge (left out: its
     * dangerous-volume scan). Path safety and the surround test are [MobilityView.pathSafe] ([dashPathSafe],
     * [burnPathClear]). The shared dash rule ([MobilityRun.wantsUse]) fired at any faced target beyond reach: n48
     * seed 1, burn drives used 0.28-0.37 times per ship per 10 s in the sim, 0.05-0.10 really.
     */
    private fun burnToggleWant(a: Agent, run: MobilityRun, t: Agent?, time: Float, backOff: Boolean): Boolean {
        val b = a.body
        if (!mobView.pathSafe) return false
        val speed = run.activeSpeed(a.baseLim.maxSpeed)
        val range = run.info.inTime * speed * 0.5f + run.info.activeDur * speed + a.ship.collisionRadius
        val look = 3f * speed
        val dur = run.info.inTime + run.info.activeDur
        val settledFull = a.settledFor > 3f && b.speed >= 0.95f * a.baseLim.maxSpeed
        val settledAny = a.settledFor > 0f
        // BACK_OFF: only facing away (>= 100 deg) from the target
        if (backOff) { if (t == null) return false; if (abs(shortestRotation(angleOf(t.body.x - b.x, t.body.y - b.y), b.facing)) < 100f) return false }
        if (t == null) {
            // coast out: no threat, heading aligned (none wished counts), settled at full speed, not engaged
            val engaged = !a.backingOff && inEnemyReach(a)
            return !inEnemyReach(a) && settledFull && !engaged
        }
        val flux = a.flux(); val tf = t.flux()
        val tgtNC = false
        // moving well away from the enemy centroid lifts the flux guard (A.java:345, var41)
        if (!movingAwayFromEnemies(a, look) && flux > 0.75f) return false
        val armorOk = armorFine(a); val low = lowHull(a)
        if (low && !armorOk) return false
        if (!settledAny) return false
        val selfLowFlux = flux <= 0.35f
        val tgtHighFlux = tf >= 0.75f
        val selfLower = (flux < 0.65f && flux < tf - 0.2f) || flux <= 0f
        val tgtBigger = t.ord() > a.ord()
        val tgtSmaller = t.ord() < a.ord()
        val sameSize = t.ord() == a.ord()
        val d = dist(a, t)
        val rr = 0.75f * (a.ship.collisionRadius + t.ship.collisionRadius)
        val off = abs(shortestRotation(b.facing, angleOf(t.body.x - b.x, t.body.y - b.y)))
        val tol = 5f
        val facingTgt = off <= (30f + tol) / 2f
        val band = d > 0.25f * range && d <= 0.7f * range
        // lead: the target's miss distance from the dash segment, 1.3 rr .. 0.75 gun range + rr, within +-80 deg
        val gun = a.ranges?.maxGun ?: a.ship.weaponReach
        val f = Math.toRadians(b.facing.toDouble()); val ux = cos(f).toFloat(); val uy = sin(f).toFloat()
        val along = ((t.body.x - b.x) * ux + (t.body.y - b.y) * uy).coerceIn(0f, look)
        val miss = length(b.x + ux * along - t.body.x, b.y + uy * along - t.body.y)
        val lead = miss > 1.3f * rr && miss < 0.75f * gun + rr && off <= 80f
        // behind: dot(unit(me - target), target's facing) < -0.35; aggressive / reckless: < 0.3 (not a frigate at a capital)
        val dxm = b.x - t.body.x; val dym = b.y - t.body.y; val dm = max(1f, length(dxm, dym))
        val tfr = Math.toRadians(t.body.facing.toDouble())
        val dot = (dxm * cos(tfr).toFloat() + dym * sin(tfr).toFloat()) / dm
        var behind = dot < -0.35f
        if ((a.reckless || a.aggressive) && dot < 0.3f && !(t.ship.hullClass == HullClass.CAPITAL && a.ship.hullClass == HullClass.FRIGATE)) behind = true
        // the target's danger: STRIKE weapon weight (S1 M3 L7) at or over my size's threshold, or a capital; cleared
        // when it faces > 30 deg off me and I'm its size or bigger (> 120 deg and one size smaller), by size rules, and
        // while it is overloaded or venting longer than the dash
        var danger = strikeWeight(t) >= when (a.ship.hullClass) {
            HullClass.CAPITAL -> 7f; HullClass.CRUISER -> 6f; HullClass.DESTROYER -> 2f; else -> 1f
        } || t.ship.hullClass == HullClass.CAPITAL
        if (danger) {
            val tOff = abs(shortestRotation(t.body.facing, angleOf(b.x - t.body.x, b.y - t.body.y)))
            if (tOff > 30f && a.ord() >= t.ord()) danger = false
            else if (tOff > 120f && a.ord() >= t.ord() - 1) danger = false
        }
        val tc = t.ship.hullClass
        if (a.ship.hullClass == HullClass.CAPITAL && !low && (tc == HullClass.FRIGATE || tc == HullClass.FIGHTER)) danger = false
        if (a.ship.hullClass == HullClass.CAPITAL && armorOk && tc == HullClass.DESTROYER) danger = false
        if (a.ship.hullClass == HullClass.CRUISER && armorOk && tc == HullClass.FRIGATE) danger = false
        if (a.ship.hullClass == HullClass.CRUISER && tc == HullClass.FIGHTER) danger = false
        if (a.reckless && !low && a.ord() - 1 >= t.ord()) danger = false
        if (t.down() && max(t.overloadLeft(), t.ventLeft()) > dur) danger = false
        val tReach = t.threatRange()
        val carrierOrLong = tReach > gun * 1.1f
        val shortReach = tReach < gun * 0.9f
        val far = d - rr > gun * 1.2f
        val faster = t.baseLim.maxSpeed > a.baseLim.maxSpeed + 5f
        val opening = closing(a, t) < 0f
        var want = !low && selfLower && (tgtSmaller || ((a.def?.armor?.rating ?: 0f) > 1.2f * (t.def?.armor?.rating ?: 0f) && sameSize) || behind)
        if (!far && shortReach) want = false
        val far1 = d > look + rr
        val far2 = d > 0.5f * look + rr
        val far3 = d > range + rr + 0.5f * gun
        // R1: a flyby strike at a bigger target (or 5% of the time)
        if ((tgtBigger || hash(a.id + (time * 4f).toInt()) % 100 >= 95) && band && lead) return true
        // R2
        if (danger && !behind && !far3) return false
        // R3: a long dash at a faced target (DO_NOT_BACK_OFF 5 s)
        if ((want || (far3 && selfLowFlux)) && far1 && facingTgt) { a.doNotBackOffUntil = time + 5f; return true }
        // R4
        if (want && ((sameSize && selfLowFlux && tgtHighFlux) || tgtSmaller) && (far1 || (far2 && tgtSmaller && armorOk && !low)) && facingTgt) return true
        // R5
        if (sameSize && selfLowFlux && tgtHighFlux && band && lead) return true
        // R6: chasing a longer-reach or carrier target that runs or is faster
        if (want && far && carrierOrLong && (faster || opening) && !tgtBigger && facingTgt && far2) return true
        return false
    }

    /**
     * Vanilla's microburn AI (systems.md §8.2-8.3, system.a / _c78.java), for a ship with no orders, not retreating:
     * the burst reach (400) and its end point 450 ahead; path checks (enemies of size >= smaller(mine) in a 30-deg cone
     * to the reach + radii, the target counted, or not for pathOK2; hostile missiles in a 60-deg cone; allies:
     * [dashPathSafe]); `ahead` (allied weight in a 210-deg arc ahead of the end within 1,250 + mine >= 2 x the enemy
     * weight within 1,750 of the end, the target excluded, + the target's) and `ahead2` (allied >= 2 x enemy), reckless
     * passes both; then the coast-out rule with no target and the attack dashes R1-R6 (left out: hulks, asteroids,
     * friendly-fire danger, the dodge). The shared dash rule fired at any faced target beyond 400: n49, 1.1-1.4 uses
     * per ship per 10 s vs 0.35-0.47 real, ~98 % of them that rule.
     */
    private fun microburnWant(a: Agent, run: MobilityRun, t: Agent?, time: Float, backOff: Boolean): Boolean {
        val b = a.body
        if (!dashPathSafe(a, run)) return false
        // a burst (microburn): its hinted distance in 1 s; otherwise (vanilla's non-burst case, _c78.java:147-159) the
        // active top speed over the charge-up and active time, at least 3 s
        val burst = run.info.burstPotential > 0f || (run.info.aiType.isEmpty() && run.info.id.startsWith("microburn"))
        val dashSpeed = run.activeSpeed(a.baseLim.maxSpeed)
        val range = if (burst) run.info.burstPotential.takeIf { it > 0f } ?: 400f
            else run.info.inTime * dashSpeed * 0.5f + run.info.activeDur * dashSpeed + a.ship.collisionRadius
        val dur = if (burst) 1f else max(run.info.inTime + run.info.activeDur, 3f)
        val f = Math.toRadians(b.facing.toDouble()); val ux = cos(f).toFloat(); val uy = sin(f).toFloat()
        val reachEnd = range + dur * 50f
        val ex = b.x + ux * reachEnd; val ey = b.y + uy * reachEnd
        val settledFull = a.settledFor > 3f && b.speed >= 0.95f * a.baseLim.maxSpeed
        val settledAny = a.settledFor > 0f
        if (backOff) { if (t == null) return false; if (abs(shortestRotation(angleOf(t.body.x - b.x, t.body.y - b.y), b.facing)) < 100f) return false }
        // path: enemies in the 30-deg cone to the reach + radii (pathOK counts the target, pathOK2 doesn't), missiles in 60 deg
        val sizeMin = a.ord() - 1 - burnSizeDrop(a)
        var enemyAhead = 0; var enemyAhead2 = 0
        for (e in agents) {
            if (e.owner == a.owner || e.owner !in 0..1 || !alive(e) || e.ship.hullClass == HullClass.FIGHTER || e.ord() < sizeMin) continue
            val dx = e.body.x - b.x; val dy = e.body.y - b.y
            val d = length(dx, dy)
            if (d > range + a.ship.collisionRadius + e.ship.collisionRadius || d < 1f) continue
            if (abs(shortestRotation(b.facing, angleOf(dx, dy))) > 15f) continue
            enemyAhead++
            if (t == null || e.index != t.index) enemyAhead2++
        }
        var missile = false
        val xy = missileXY(a.owner)
        var k = 0
        while (k < xy.size) {
            val dx = xy[k] - b.x; val dy = xy[k + 1] - b.y
            if (length(dx, dy) <= range + a.ship.collisionRadius && abs(shortestRotation(b.facing, angleOf(dx, dy))) <= 30f) { missile = true; break }
            k += 2
        }
        // friendly-fire danger along the burst (_c78.java:228: speed = the burst, 1 s, the reach)
        val ff = p.dashFfDanger && ffDanger(a, t?.index ?: -1, ex, ey, if (burst) range else dashSpeed, dur, range) > 0.1f
        val pathOK = enemyAhead <= 0 && !missile && !ff
        // ahead / ahead2: the weights at the end point (N.o00000 7-arg, _c78.java:282-304)
        var allied = 0f; var enemy = 0f
        for (e in agents) {
            if (e === a || e.owner !in 0..1 || !alive(e)) continue
            val dx = e.body.x - ex; val dy = e.body.y - ey
            val d = length(dx, dy)
            if (e.owner == a.owner) {
                if (d <= 1250f && abs(shortestRotation(b.facing, angleOf(dx, dy))) <= 105f) allied += e.weight()
            } else if (d <= 1750f && (t == null || e.index != t.index)) enemy += e.weight()
        }
        val ahead = a.reckless || allied + a.weight() >= 2f * enemy + (t?.weight() ?: 0f)
        val ahead2 = a.reckless || allied >= 2f * enemy
        if (t == null) {
            // (1) coast out: no threat, settled at full speed, not engaged
            return !inEnemyReach(a) && pathOK && ahead && settledFull && !a.backingOff
        }
        val flux = a.flux(); val tf = t.flux()
        if (flux > 0.75f) return false
        val armorOk = armorFine(a); val low = lowHull(a)
        if (low && !armorOk) return false
        if (!settledAny) return false
        val selfLowFlux = flux <= 0.35f
        val tgtHighFlux = tf >= 0.75f
        val selfLower = (flux < 0.65f && flux < tf - 0.2f) || flux <= 0f
        val tgtBigger = t.ord() > a.ord(); val tgtSmaller = t.ord() < a.ord(); val sameSize = t.ord() == a.ord()
        val d = dist(a, t)
        val rr = 0.75f * (a.ship.collisionRadius + t.ship.collisionRadius)
        val off = abs(shortestRotation(b.facing, angleOf(t.body.x - b.x, t.body.y - b.y)))
        val facingTgt = off <= (30f + 5f) / 2f
        val band = d > 0.25f * range && d <= 0.7f * range
        val gun = a.ranges?.maxGun ?: a.ship.weaponReach
        val along = ((t.body.x - b.x) * ux + (t.body.y - b.y) * uy).coerceIn(0f, reachEnd)
        val miss = length(b.x + ux * along - t.body.x, b.y + uy * along - t.body.y)
        val lead = miss > 1.3f * rr && miss < 0.75f * gun + rr && off <= 80f
        val dxm = b.x - t.body.x; val dym = b.y - t.body.y; val dm = max(1f, length(dxm, dym))
        val tfr = Math.toRadians(t.body.facing.toDouble())
        val behind = (dxm * cos(tfr).toFloat() + dym * sin(tfr).toFloat()) / dm < -0.35f
        // the target's danger (N.oO0000), cleared by size rules and while it is down longer than the burst
        var danger = strikeWeight(t) >= when (a.ship.hullClass) {
            HullClass.CAPITAL -> 7f; HullClass.CRUISER -> 6f; HullClass.DESTROYER -> 2f; else -> 1f
        } || t.ship.hullClass == HullClass.CAPITAL
        val tc = t.ship.hullClass
        if (a.ship.hullClass == HullClass.CAPITAL && !low && (tc == HullClass.FRIGATE || tc == HullClass.FIGHTER)) danger = false
        if (a.ship.hullClass == HullClass.CAPITAL && armorOk && tc == HullClass.DESTROYER) danger = false
        if (a.ship.hullClass == HullClass.CRUISER && armorOk && tc == HullClass.FRIGATE) danger = false
        if (a.ship.hullClass == HullClass.CRUISER && tc == HullClass.FIGHTER) danger = false
        if (t.down() && max(t.overloadLeft(), t.ventLeft()) > dur) danger = false
        val far = d - rr > gun * 1.2f
        val faster = t.baseLim.maxSpeed > a.baseLim.maxSpeed + 5f
        val opening = closing(a, t) < -10f
        val carrierOrLong = t.threatRange() > gun * 1.1f
        val far1 = d > range + rr; val far2 = d > 0.5f * range + rr; val far3 = d > range + rr + 0.5f * gun
        val edge = d - a.ship.collisionRadius - t.ship.collisionRadius
        val pathOK2 = enemyAhead2 <= 0 && !missile && !ff && !(off <= 10f && edge < range)
        val want = !low && selfLower && (tgtSmaller || ((a.def?.armor?.rating ?: 0f) > 1.2f * (t.def?.armor?.rating ?: 0f) && sameSize) || behind)
        if ((tgtBigger || hash(a.id + (time * 4f).toInt()) % 100 >= 95) && band && lead && pathOK && ahead2) return true
        if (danger && !behind && !far3) return false
        if ((want || (far3 && selfLowFlux)) && far1 && facingTgt && pathOK && ahead) { a.doNotBackOffUntil = time + 5f; return true }
        if (want && ((sameSize && selfLowFlux && tgtHighFlux) || tgtSmaller) && (far1 || (far2 && tgtSmaller && armorOk && !low)) && facingTgt && pathOK2 && ahead) return true
        if (sameSize && selfLowFlux && tgtHighFlux && band && lead && pathOK2 && ahead) return true
        if (want && far && carrierOrLong && (faster || opening) && !tgtBigger && facingTgt && far2 && (pathOK || tgtSmaller) && pathOK2 && ahead2) return true
        return false
    }

    /** The target's STRIKE weapons with ammo, weighted S1 M3 L7 (N.oO0000; DANGEROUS hints are not captured). */
    private fun strikeWeight(t: Agent): Float {
        val w = inputs.shooterById[t.id]?.weapons ?: return 0f
        var sum = 0f
        for (x in w) if (x.strike && x.ammo != 0) sum += when (x.size) { 3 -> 7f; 2 -> 3f; else -> 1f }
        return sum
    }

    /** The end point 3 x the burning speed ahead is farther from the enemy centroid than the ship by 0.6 x that (A.java var41). */
    private fun movingAwayFromEnemies(a: Agent, look: Float): Boolean {
        val b = a.body
        val f = Math.toRadians(b.facing.toDouble())
        val ex = b.x + cos(f).toFloat() * look; val ey = b.y + sin(f).toFloat() * look
        var cx = 0f; var cy = 0f; var w = 0f
        for (e in agents) {
            if (e.owner == a.owner || e.owner !in 0..1 || !alive(e) || e.ship.hullClass == HullClass.FIGHTER) continue
            if (e.ord() < a.ord() - 2 && e.ship.hullClass != HullClass.DESTROYER) continue
            if (length(e.body.x - ex, e.body.y - ey) > 2200f) continue
            val s = sizeNum(e); cx += e.body.x * s; cy += e.body.y * s; w += s
        }
        if (w <= 0f) return false
        cx /= w; cy /= w
        return length(b.x - cx, b.y - cy) < length(ex - cx, ey - cy) - 0.6f * look
    }

    /**
     * Vanilla's friendly-fire danger of a dash (N.java:404-506): the worst 1 - d / R over allies (not fighters, not the
     * target) within the look-ahead + their radius + their speed x var10 of the ship and within 100 deg of the dash
     * (not beyond the target within 20 deg), d their distance to the dash segment, R = 1.1 r (x0.8 with their shield
     * off) + var10 x 0.75 v + dur x v, v = max(max speed, |vel| + 20), var10 = min(3, dash length / (closing on the
     * target + speed)). The sim's ally test was a 150 su corridor: n49 seed 1, CAT burns 0.30 vs 0.04 real per 10 s.
     */
    private fun ffDanger(a: Agent, target: Int, ex: Float, ey: Float, speed: Float, dur: Float, look: Float): Float {
        val b = a.body
        val t = if (target >= 0) agents[target] else null
        val len = length(ex - b.x, ey - b.y)
        var v7 = speed; var beyond = len
        if (t != null) { v7 = closing(a, t) + speed; beyond = dist(a, t) + t.ship.collisionRadius }
        val v10 = if (v7 > 0f) min(3f, len / v7) else 3f
        val dir = angleOf(ex - b.x, ey - b.y)
        val l2 = (ex - b.x) * (ex - b.x) + (ey - b.y) * (ey - b.y)
        var best = 0f
        for (e in agents) {
            if (e === a || e.owner != a.owner || !alive(e) || e.ship.hullClass == HullClass.FIGHTER || (t != null && e === t)) continue
            val d = dist(a, e)
            val v = max(e.baseLim.maxSpeed, e.body.speed + 20f)
            if (d > look + e.ship.collisionRadius + v * v10) continue
            val ang = abs(shortestRotation(dir, angleOf(e.body.x - b.x, e.body.y - b.y)))
            if (ang > 100f) continue
            if (d > beyond + e.ship.collisionRadius && ang < 20f) continue
            var r = e.ship.collisionRadius * 1.1f
            if (e.stepper?.shieldUp != true) r *= 0.8f
            r += v10 * v * 0.75f + dur * v
            val u = if (l2 > 0f) (((e.body.x - b.x) * (ex - b.x) + (e.body.y - b.y) * (ey - b.y)) / l2).coerceIn(0f, 1f) else 0f
            val sd = length(e.body.x - (b.x + u * (ex - b.x)), e.body.y - (b.y + u * (ey - b.y)))
            if (sd < r) best = max(best, 1f - sd / r)
        }
        return best
    }

    /** The ship statistics vanilla's strafe reads (oooO.java): sampled every ~1 s; the first call prefills them. */
    private fun sampleStats(a: Agent, time: Float) {
        if (time < a.nextStat) return
        val first = a.nextStat == 0f && a.backingHist.size == 0
        a.nextStat = time + 1f
        var near: Agent? = null; var nd = Float.MAX_VALUE
        for (e in agents) {
            if (e.owner == a.owner || e.owner !in 0..1 || !alive(e) || e.ship.hullClass == HullClass.FIGHTER) continue
            val d = dist(a, e)
            if (d < nd && d <= 3000f) { nd = d; near = e }
        }
        val edge = near?.let { max(0f, nd - 0.75f * (a.ship.collisionRadius + it.ship.collisionRadius)) } ?: 3000f
        val bo = if (a.backingOff) 1f else 0f
        if (first) {
            // unknown history: the captured state held for the last 10 s, the distance on its current trend
            val rate = near?.let { e -> ((a.body.x - e.body.x) * (a.body.vx - e.body.vx) + (a.body.y - e.body.y) * (a.body.vy - e.body.vy)) / max(1f, nd) } ?: 0f
            for (k in 10 downTo 1) { a.backingHist.add(bo, 1f); a.nearestHist.add(max(0f, edge - rate * k), 1f) }
        }
        a.backingHist.add(bo, 1f)
        a.nearestHist.add(edge, 1f)
    }

    /** Vanilla's missile-threat count for a ship within a time ([MissileSim.threatCount]); set by [run]. */
    private var missileThreats: (Agent, Float) -> Int = { _, _ -> 0 }
    /** The soonest ETA of a live missile flying at a ship; set by [run]. */
    private var missileEtaAt: (Agent) -> Float = { Float.MAX_VALUE }
    /** Vanilla's heavy-missile count for a ship within a range ([MissileSim.heavyCount] over its side's missiles). */
    private var missileHeavy: (Agent, Float) -> Int = { _, _ -> 0 }

    /** Each shooter's gun (its weapons and their live state), by ship id; set by [run]. */
    private var gunOf: Map<String, Gun> = emptyMap()
    /** The run's fighters; set by [run]. */
    private var fighterList: Array<Fighter> = emptyArray()

    /**
     * Vanilla's threat evaluator (BasicShipAI.threatEvalAI; RC7 com/fs/starfarer/combat/ai/_c1.java, decompiled) for
     * ship [a]: the threat total tt = sum over enemies of their aimed weapons' weights / (size factor x (2 - their
     * share of strength nearby)); highThreat = tt > 0.5 k, someThreat = tt > 0.1 k, k = 2 + bravery (7). Per enemy
     * (:519-849) within 10,000 (fighters 3,000), not venting or overloaded for > 7 s: each weapon in reach (range x 1.05,
     * + 2 x closing speed / range against a front shield; beams x 1; fighters + 150, + 250 vs a front shield) weighs by
     * size (1 / 2 / 4, + 4 x (my size - 1) if STRIKE, x 0.25 for other missiles), counts when its turret points within
     * (20 + my angular size + slack) / 2 of me (slack 30 front shield / 10, + (turret turn rate + ship turn rate) x
     * max(0, 2 - distance / shot speed)), x 1 firing and tightly aimed, x 0.125 firing loosely, x 0.25 not firing;
     * aimed beams' weight drops by 0.8 when my shield can dissipate their damage. Normalisation (:352-448): size factor
     * frigate 0.5, destroyer 0.75, cruiser 1.25, capital 2; share = enemy / (enemy + allied) strength within 1,500
     * (class weights; enemies x their aimed / in-range weight). Probe-checked: n56/n57 traces carry the game's own tt
     * (va.tt); a Python port of this rule matched it with correlation 0.92 (agents/threat57). Not modelled: system
     * threats, the about-to-explode term, hulks in the way, DANGEROUS / BOMB / ANTI_FTR hints (not captured), phased
     * enemies' +20 slack. Only ships whose decisions read it compute it (a ready displacer): ~5-10 us per call.
     */
    private fun threatTotal(a: Agent): Float {
        val front = a.def?.shield == ShieldKind.FRONT
        val myR = a.ship.collisionRadius
        val bigShield = a.def?.let { d -> d.shield != ShieldKind.NONE && Math.toRadians(d.shieldArc.toDouble()).toFloat() * d.hitRadius > 250f } == true
        var omegaSum = 0f
        var enemyStrength = 0f
        val sizeOrd = a.ord()
        fun strength(h: HullClass) = when (h) { HullClass.FRIGATE -> 1f; HullClass.DESTROYER -> 2f; HullClass.CRUISER -> 4f; HullClass.CAPITAL -> 8f; HullClass.FIGHTER -> 0.25f; else -> 1f }
        fun scan(id: String, owner: Int, ex: Float, ey: Float, evx: Float, evy: Float, facing: Float, turn: Float, fighter: Boolean,
                 down: Float, hull: HullClass) {
            if (owner == a.owner || owner !in 0..1) return
            val dx = a.body.x - ex; val dy = a.body.y - ey
            val d = max(1f, length(dx, dy))
            if (d > (if (fighter) 3000f else 10000f) || down > 7f) return
            val g = gunOf[id] ?: return
            val toMe = angleOf(dx, dy)
            val closingV = ((evx - a.body.vx) * dx + (evy - a.body.vy) * dy) / d
            val angsz = Math.toDegrees((myR / d).toDouble()).toFloat()
            val radii = myR + (if (fighter) 20f else 0f)
            var omega = 0f; var inRange = 0f; var beamW = 0f; var beamDmg = 0f
            val ws = g.shooter.weapons
            for (k in ws.indices) {
                val w = ws[k]
                var wt = when (w.size) { 2 -> 2f; 3 -> 4f; else -> 1f }
                if (w.strike) wt += 4f * (sizeOrd - 1)
                val beam = w.mode == FireMode.BEAM || w.mode == FireMode.BURST_BEAM
                val isMissile = w.missile != null
                val noAim = w.aimHint == 1
                var m = 1.05f
                var slack = if (front) 30f else 10f
                if (front && closingV > 0f) m += 2f * closingV / max(1f, w.range)
                val speed = w.missile?.maxSpeed ?: w.speed
                if (speed > 0f && !beam) {
                    val f = max(0f, 2f - d / speed)
                    if (!w.hardpoint && w.arc > 10f) slack += w.turnRate * f
                    slack += turn * f
                }
                var range = w.range + if (fighter) 150f + (if (front) 250f else 0f) else 0f
                if (beam) m = 1f
                range *= m
                if (isMissile && !w.strike) wt *= 0.25f
                if (d > range + myR + (if (fighter) 20f else 0f)) continue
                inRange += wt
                if (w.ammo == 0 && w.ammoPerSecond <= 0f) continue
                if (w.disabledFor > 0f) continue
                // frigate observers ignore most missiles and strike weapons
                if (sizeOrd <= 2 && (isMissile || (w.strike && !w.vsFrigates))) continue
                val turret = facing + g.volley.turretAngle(k)
                val mid = facing + w.slotAngle
                if (bigShield && !noAim && abs(shortestRotation(mid, toMe)) > (w.arc + 15f + slack) / 2f) continue
                if (!noAim && abs(shortestRotation(turret, toMe)) > (20f + angsz + slack) / 2f) continue
                var firing = g.volley.cycling(k)
                if (firing && !noAim && abs(shortestRotation(turret, toMe)) > (angsz * 2f + 10f) / 2f) { firing = false; wt *= 0.5f }
                if (!firing) wt *= 0.25f
                omega += wt
                if (beam) { beamW += wt; beamDmg += w.damage * inputs.rules.shieldMult[w.kind.ordinal] }
            }
            val def = a.def
            if (def != null && def.shield != ShieldKind.NONE && !a.down() && a.flux() < 0.5f) {
                val cap = (def.dissipation - def.upkeep) * def.fluxPerDamage
                if (cap > beamDmg) omega -= beamW * 0.8f
            }
            if (omega <= 0f) return
            omegaSum += omega
            if (d <= 1500f) enemyStrength += 0.25f * strength(hull) * (if (inRange > 0f) omega / inRange else 0f)
        }
        for (e in agents) if (alive(e)) scan(e.id, e.owner, e.body.x, e.body.y, e.body.vx, e.body.vy, e.body.facing,
            e.lim.maxTurnRate, false, max(e.overloadLeft(), e.ventLeft()), e.ship.hullClass)
        for (f in fighterList) scan(f.ship.id, f.ship.owner, f.body.x, f.body.y, f.body.vx, f.body.vy, f.body.facing,
            f.ship.maxTurnRate, true, 0f, HullClass.FIGHTER)
        if (omegaSum <= 0f) return 0f
        var allied = 0.25f * strength(a.ship.hullClass)
        for (o in agents) if (o !== a && o.owner == a.owner && alive(o) && dist(a, o) <= 1500f) allied += 0.25f * strength(o.ship.hullClass)
        val share = (enemyStrength / max(1e-3f, enemyStrength + allied)).coerceIn(0f, 1f)
        val size = when (a.ship.hullClass) { HullClass.DESTROYER -> 0.75f; HullClass.CRUISER -> 1.25f; HullClass.CAPITAL -> 2f; else -> 0.5f }
        return omegaSum / (size * (2f - share))
    }

    /** Hostile live missiles' positions (x, y pairs) flying at side [own]'s ships this step; set by [run]. */
    private var missileXY: (Int) -> FloatList = { FloatList() }

    /**
     * Vanilla's PhaseDisplacerAI (systems.md §10.2, Y.java:44-248) at its 0.25-0.5 s interval, on the maneuver's
     * thrust as the heading. Modelled: the retreat hop, the defensive hop (in an enemy's reach and losing > 1% hull per
     * second, or flux > 0.8), the flee from a bigger ship and the two chase hops, the destination check (ships within
     * r + 50, hostile missiles within r + 300). Not modelled: orders and the far/coast-out hop, highThreat and the
     * incoming-damage / shield-coverage test, collision directions, the PURSUING flag (a target backing off instead).
     */
    private fun displacerAI(a: Agent, ds: Displacer, time: Float, heading: Float, retreating: Boolean, target: Int) {
        if (time < ds.nextEval) return
        val interval = 0.25f + 0.25f * ((hash(a.id + (time * 4f).toInt()) % 1000) / 1000f)
        ds.nextEval = time + interval
        val hull = a.stepper?.hull ?: return
        val maxHull = max(1f, a.def?.maxHull ?: 1f)
        val hullDrop = ds.lastHull >= 0f && (ds.lastHull - hull) / maxHull / interval > 0.01f
        ds.lastHull = hull
        if (!ds.ready || !alive(a)) return
        val b = a.body
        // the heading: the maneuver's (NaN: none); the movement direction: the velocity (the facing when slow)
        val s = b.speed
        val moveDir = if (s > 5f) angleOf(b.vx, b.vy) else b.facing
        val aligned20 = !heading.isNaN() && abs(shortestRotation(heading, moveDir)) < 20f
        val aligned60 = !heading.isNaN() && abs(shortestRotation(heading, moveDir)) < 60f
        val ux = cos(Math.toRadians(moveDir.toDouble())).toFloat(); val uy = sin(Math.toRadians(moveDir.toDouble())).toFloat()
        fun use(): Boolean {
            if (!displacerDestOk(a, b.x + ux * ds.range, b.y + uy * ds.range)) return false
            ds.use(time, b.x, b.y, ux, uy)
            a.sysStarts += time
            return true
        }
        if (retreating && aligned20) { use(); return }
        if (p.threatEval) {
            // vanilla's defensive hop (RC7 _c15.java:156-160): highThreat, or any threat and losing hull, or someThreat
            // at flux > 0.8; the evaluator only runs here, on a ready displacer (n56/n57 probe: 43 % of real hops start
            // at highThreat, the sim's in-reach rule caught 2 %); the same highThreat sets DO_NOT_VENT while ready
            val tt = threatTotal(a)
            val k = THREAT_K
            if (tt > 0.5f * k && a.flux() < 0.99f) a.doNotVentUntil = ds.nextEval + 0.5f
            if (tt > 0.5f * k || (p.threatHullDrop && tt > 0f && hullDrop) || (tt > 0.1f * k && a.flux() > 0.8f)) { use(); return }
        } else {
            val threat = inEnemyReach(a)
            if ((threat && hullDrop) || (threat && a.flux() > 0.8f)) { use(); return }
        }
        if (target < 0 || retreating) return
        val t = agents[target]
        if (!alive(t)) return
        val tgtVuln = t.disabled(5f, 5f)
        if (a.down() || a.flux() > 0.5f) return
        val d = dist(a, t)
        val rr = 0.75f * (a.ship.collisionRadius + t.ship.collisionRadius)
        val gun = a.ranges?.maxGun ?: a.ship.weaponReach
        val far1 = d > gun + rr; val far2 = d > 0.5f * gun + rr; val far3 = d > gun + rr + 300f
        val tgtOpening = closing(t, a) < 0f
        val tgtBig = a.ord() < t.ord() && !tgtVuln
        val meBigger = a.ord() > t.ord()
        val off = abs(shortestRotation(angleOf(t.body.x - b.x, t.body.y - b.y), moveDir))
        val toward = off < 60f; val away = off > 130f
        if (away && tgtBig && a.flux() - 0.3f > t.flux() && a.flux() > 0.8f) { use(); return }
        // vanilla (Y.java:204): a vulnerable / non-combat target, or the ship pursuing (PURSUING: vanilla's pursuit
        // maneuver; a CAT ship's shadow AI pursues a target beyond its hold + radii + min(hold, 1000)); the sim took a
        // backing-off target instead (n50 seed 4: a vanilla Wolf hopped on every charge closing in, sim 0.14 vs 1.14)
        // (CAT ships: their shadow maneuver isn't modelled; a distance stand-in overshot, 1.26 vs 0.67 real per 10 s)
        val pursuing = if (!p.displacerPursuing || a.cat) t.backingOff else a.pursuing
        if (aligned20 && toward && (far3 || (far1 && tgtOpening && !tgtBig)) && (tgtVuln || pursuing)) { use(); return }
        if (aligned60 && toward && meBigger && far2) use()
    }

    /** The displacer's destination check (Y.java:248-272): no ship within r + 50 (+ its radius), no hostile missile within r + 300. */
    private fun displacerDestOk(a: Agent, x: Float, y: Float): Boolean {
        val r = a.ship.collisionRadius
        for (e in agents) {
            if (e === a || !alive(e) || e.ship.hullClass == HullClass.FIGHTER) continue
            if (length(e.body.x - x, e.body.y - y) < r + 50f + e.ship.collisionRadius) return false
        }
        val xy = missileXY(a.owner)
        var k = 0
        while (k < xy.size) { if (length(xy[k] - x, xy[k + 1] - y) < r + 300f) return false; k += 2 }
        return true
    }

    /** Inside some enemy ship's threat range (+ radii). */
    private fun inEnemyReach(a: Agent): Boolean = agents.any { e ->
        e.owner != a.owner && e.owner in 0..1 && alive(e) &&
            dist(a, e) < e.threatRange() + e.ship.collisionRadius + a.ship.collisionRadius
    }

    // ------------------------------------------------------------------------------------------------ geometry

    /**
     * v3's CAT ships in the loop (docs/v3-design.md §5-6): each re-picks its target by its rule ([CatPolicy.rule]:
     * closest live enemy by default, §14 "Net value and target rules") every [RETARGET_STEPS] steps and re-steers
     * every [STEER_STEPS] steps with [Steer] on everyone's positions at the start of that step; in between it keeps
     * thrusting toward the last desired velocity.
     */
    private inner class CatSteering(val policy: CatPolicy, val catPaths: Map<String, Timeline>?) {
        /** When its sim vent ended (-1: not yet); it advances again once its shield is back up. */
        val ventOver = FloatArray(agents.size) { -1f }
        val wasVenting = BooleanArray(agents.size)
        val vented = BooleanArray(agents.size)
        val view = SteerView(agents.size)
        val viewIdx = IntArray(agents.size) { -1 }
        val target = IntArray(agents.size) { -1 }
        val desired = Array(agents.size) { FloatArray(3) }
        val has = BooleanArray(agents.size)
        val out = FloatArray(3)
        var steerNow = false

        fun steers(a: Agent) = a.cat && catPaths?.get(a.id) == null

        /** Its flux level when its retreat began (-1: not retreating yet), for [VanillaSimParams.emptyVentKeepsRetreat]. */
        val retreatFlux = FloatArray(agents.size) { -1f }

        // how far each ship can close within the retreat buffer (its captured top speed and mobility system)
        private val closing = FloatArray(agents.size) { -1f }
        fun closingOf(a: Agent): Float {
            if (closing[a.index] < 0f) closing[a.index] = RetreatField.closing(a.lim.maxSpeed, a.ship.system, Tuning.retreatBufferSeconds)
            return closing[a.index]
        }

        fun targetId(a: Agent): String? = target[a.index].takeIf { it >= 0 }?.let { agents[it].id }
        /** [targetId] as an agent index (-1: none). */
        fun targetIndex(a: Agent): Int = target[a.index]

        /**
         * The policy's retreat and vent times and drop flags per agent index, read once: the policy's id-keyed maps were
         * looked up per steered ship per step (mode() alone several times), String hashing in the hot loop.
         */
        val retreatAtOf = FloatArray(agents.size) { policy.retreatAt(agents[it].id) }
        val ventAtOf = FloatArray(agents.size) { policy.ventAt(agents[it].id) }

        /** Each agent's target rule (non-CAT ships: closest, unused). */
        private val rules = Array(agents.size) { k -> if (agents[k].cat) policy.rule(agents[k].id) else TargetRule.CLOSEST }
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
                sc.cat[k] = steers(a)
            }
            sc.prepare()
        }

        /** [a]'s target by its rule at step [i] (the rule's pick in reach, else the closest). */
        private fun pickTarget(a: Agent, i: Int): Int {
            val sc = scene
            val rule = rules[a.index]
            if (sc == null || rule == TargetRule.CLOSEST) return closestEnemy(a)
            // the previous snapshot's target at t = 0, so the live ship keeps it unless another is clearly better
            val cur = if (i == 0) policy.previous(a.id)?.let { id -> agents.indexOfFirst { it.id == id } } ?: -1 else target[a.index]
            val t = sc.pick(rule, a.index, cur)
            return if (t >= 0) t else closestEnemy(a)
        }

        fun beginStep(i: Int, time: Float) {
            if (i % RETARGET_STEPS == 0) {
                scene?.let { fillScene(it) }
                for (a in agents) if (steers(a)) target[a.index] = pickTarget(a, i)
            }
            steerNow = i % STEER_STEPS == 0
            if (!steerNow) return
            view.clear()
            view.halfW = snap.mapHalfW; view.halfH = snap.mapHalfH
            for (a in agents) {
                viewIdx[a.index] = if (alive(a)) view.add(a.body.x, a.body.y, a.body.vx, a.body.vy,
                    a.ship.collisionRadius, a.owner) else -1
            }
            for (a in agents) {
                val v = viewIdx[a.index]
                if (v < 0) continue
                val t = if (steers(a)) target[a.index] else a.target
                view.target[v] = if (t >= 0) viewIdx[t] else -1
                // retreating: CAT ships by their mode, vanilla ones backing off (allies keep out of their path)
                view.retreating[v] = if (steers(a)) mode(a, time) == SteerMode.RETREAT else a.backingOff
                // the retreat field (Steer): reach, size, closing in the buffer, cover (holding the line), hull
                if (p.retreatField) view.field(v, a.ship.gunReach + a.ship.collisionRadius, RetreatField.weight(a.ship.hullClass),
                    closingOf(a), !view.retreating[v] && !a.down(),
                    (a.stepper?.hull ?: a.def?.maxHull ?: 1f) / max(1f, a.def?.maxHull ?: 1f), a.ship.explosionRadius)
            }
        }

        /** Retreating from its retreat time until its vent is over and the shield is back up, else advancing. */
        fun mode(a: Agent, time: Float): SteerMode {
            if (time < retreatAtOf[a.index]) return SteerMode.ADVANCE
            val over = ventOver[a.index]
            return if (over >= 0f && time >= over + (a.def?.unfoldTime ?: 0f)) SteerMode.ADVANCE else SteerMode.RETREAT
        }

        fun move(a: Agent, i: Int, time: Float) {
            if (!alive(a)) { Motion.step(a.body, a.lim, 0f, 0f, true, DT); return }
            val venting = a.venting()
            if (retreatFlux[a.index] < 0f && time >= retreatAtOf[a.index]) retreatFlux[a.index] = a.flux()
            // a retreat begun without flux isn't about flux: no vent ends it (the frame AI keeps it retreating)
            val fluxless = p.emptyVentKeepsRetreat && retreatFlux[a.index] >= 0f && retreatFlux[a.index] < Judge.NO_FLUX
            if (wasVenting[a.index] && !venting && ventOver[a.index] < 0f && !fluxless) ventOver[a.index] = time
            if (venting) vented[a.index] = true
            wasVenting[a.index] = venting
            // no vent started a couple of steps after its time (nothing to vent): it's over
            if (!vented[a.index] && ventOver[a.index] < 0f && time >= ventAtOf[a.index] + 2f * DT && !fluxless) ventOver[a.index] = time
            if (steerNow) {
                val self = viewIdx[a.index]
                val t = target[a.index]
                val mode = mode(a, time)
                val range = if (t >= 0) Pursuit.approachDistance(a.ship, agents[t].ship.collisionRadius) else 0f
                Steer.velocity(view, self, mode, if (t >= 0) viewIdx[t] else -1, range, a.lim.maxSpeed, out)
                out.copyInto(desired[a.index])
                has[a.index] = true
            }
            val retreating = mode(a, time) == SteerMode.RETREAT
            a.backingOff = retreating
            // overloaded: no engines, it drifts
            if (a.overloadLeft() > 0f || !has[a.index]) { Motion.step(a.body, a.lim, 0f, 0f, false, DT); Motion.damp(a.body, a.lim, DT); return }
            val d = desired[a.index]
            // its displacer: vanilla's system AI runs under V3ShipAI too, on CAT's wished velocity as the heading (CAT's
            // retreat isn't the game's: isRetreating() stays false)
            // (the heading vanilla's system AI reads is its own maneuver's: the strafe's shadow, as for the jets)
            a.disp?.let { ds ->
                val sh = if (p.catShadowHeading) shadowStrafe(a, target[a.index]) else null
                val hx = sh?.get(0) ?: d[0]; val hy = sh?.get(1) ?: d[1]
                displacerAI(a, ds, time, if (hx * hx + hy * hy > 1f) angleOf(hx, hy) else Float.NaN, false, target[a.index])
            }
            val run = a.mob
            if (run != null) {
                // vanilla's system AI runs under V3ShipAI: it reads the ship as CAT moves it, but its wished heading and
                // facing are vanilla's own maneuver's (BasicShipAI sets them before CAT overrides the engines); the sim
                // has CAT's steering there unless the strafe's shadow is on (n49: CAT jets 0.28 vs 0.76 real per 10 s)
                val sh = if (p.catShadowHeading) shadowStrafe(a, target[a.index]) else null
                if (sh != null) mobilityAI(a, time, target[a.index], sh[2], sh[0], sh[1], !retreating, retreating)
                else mobilityAI(a, time, target[a.index], d[2], d[0], d[1], !retreating, retreating)
                if (run.forward) {
                    val f = Math.toRadians(a.body.facing.toDouble())
                    Motion.steerToVelocity(a.body, a.lim, (cos(f) * a.lim.maxSpeed).toFloat(), (sin(f) * a.lim.maxSpeed).toFloat(), DT)
                    if (run.noTurn || d[2].isNaN()) Motion.damp(a.body, a.lim, DT) else Motion.turnToward(a.body, a.lim, d[2], DT)
                    return
                }
            }
            Motion.steerToVelocity(a.body, a.lim, d[0], d[1], DT)
            if (d[2].isNaN()) Motion.damp(a.body, a.lim, DT) else Motion.turnToward(a.body, a.lim, d[2], DT)
        }

        private fun closestEnemy(a: Agent): Int {
            var best = -1
            var bestD = Float.MAX_VALUE
            for (e in agents) {
                if (e.owner == a.owner || e.owner !in 0..1 || !alive(e)) continue
                val d = dist(a, e) - e.ship.collisionRadius
                if (d < bestD) { bestD = d; best = e.index }
            }
            return best
        }
    }

    /** [g]'s targets' agent indices (-1: a fighter), built once ([Gun.targetAgent]). */
    private fun targetAgents(g: Gun, agentById: Map<String, Agent>): IntArray =
        g.targetAgent ?: IntArray(g.targets.size) { agentById[g.targets[it].target.shipId]?.index ?: -1 }
            .also { g.targetAgent = it }

    /**
     * Vanilla's friendly-fire hold (gunnery.md §6), per target of [g]'s ship [a]: an allied non-fighter ship near the
     * line from [a] to the target, and not behind the target, blocks it. Danger radius: ally radius x 1.1 + flight time
     * x its speed x 0.75, flight = min(3, distance / projectile speed); blocked when 1 - distance to the line / that
     * radius > 0.1. Simplified: ship centres for mounts, no burst term, every ally counted as shielded.
     */
    private fun lineOfFire(g: Gun, a: Agent, agentById: Map<String, Agent>) {
        val ta = targetAgents(g, agentById)
        val speed = (a.info?.projectileSpeed ?: 1000f).coerceAtLeast(100f)
        for (t in g.targets.indices) {
            g.blocked[t] = false
            val tk = ta[t]
            if (tk < 0) continue
            val tg = agents[tk]
            val len = dist(a, tg)
            if (len < 1f) continue
            val flight = min(3f, len / speed)
            for (e in agents) {
                if (e.owner != a.owner || e === a || e === tg || !alive(e)) continue
                val eR = e.ship.collisionRadius
                // not behind the target
                if (dist(a, e) > len + tg.ship.collisionRadius + eR) continue
                val dangerR = eR * 1.1f + flight * e.ship.maxSpeed * 0.75f
                val d = sqrt(Steer.segmentDist2(e.body.x, e.body.y, a.body.x, a.body.y, tg.body.x, tg.body.y))
                if (1f - d / dangerR > 0.1f) {
                    g.blocked[t] = true
                    SimDebug.ship?.let { pre -> if (a.id.startsWith(pre)) SimDebug.out("    lof %s -> %s blocked by %s (%s): %.0f su off the line, danger radius %.0f".format(
                        a.id.take(8), tg.id.take(8), e.id.take(8), e.ship.hullClass, d, dangerR)) }
                    break
                }
            }
        }
    }

    /**
     * Vanilla's DO_NOT_USE_FLUX, approximated (shields.md §5.1: set by the threat-flee maneuver while the ship doesn't
     * face within 30 deg of the threat, not by the strafe's back-off): backing off (CAT ships: retreating) and facing
     * more than 30 deg away from [t] (or no target). It stops manual fire and drops an omni shield.
     */
    private fun doNotUseFlux(a: Agent, time: Float, t: Agent?): Boolean {
        val backing = if (a.cat && catPolicy != null) steering?.mode(a, time) == SteerMode.RETREAT
            else if (a.cat) snap.schedules[a.id]?.plan(time) == FleetPlan.BACK_OFF else a.backingOff
        if (!backing) return false
        if (t == null) return true
        return abs(shortestRotation(a.body.facing, angleOf(t.body.x - a.body.x, t.body.y - a.body.y))) > 30f
    }

    /** [SimDebug]: one line per weapon of [a]'s gun [g]: target, autofire, hold, line blocked, forced. */
    private fun debugGuns(g: Gun, a: Agent, time: Float) {
        val ws = g.shooter.weapons
        val sb = StringBuilder("  t+%.1f %s flux %.2f silenced %s backingOff %s shipTarget %s".format(time, a.id.take(8),
            a.flux(), g.gate.silenced(), a.backingOff,
            g.volley.shipTarget.takeIf { it >= 0 }?.let { g.targets[it].target.shipId.take(8) } ?: "-"))
        for (k in ws.indices) {
            val w = ws[k]
            val t = g.volley.targetOf(k)
            val tid = if (t >= 0) g.targets[t].target.shipId.take(8) else "-"
            val d = if (t >= 0) g.targetAgent?.getOrNull(t)?.let { if (it >= 0) "%.0f".format(dist(a, agents[it])) else "?" } ?: "?" else "-"
            val rel = if (t >= 0) g.targetAgent?.getOrNull(t)?.takeIf { it >= 0 }?.let { ti ->
                "%.0f".format(shortestRotation(a.body.facing + w.slotAngle, angleOf(agents[ti].body.x - a.body.x, agents[ti].body.y - a.body.y))) } ?: "?" else "-"
            sb.append("\n      w%d %s %s r%.0f -> %s @%s auto=%s hold=%s blocked=%s force=%s | slot %.0f arc %.0f, target off slot %s, %s".format(k, w.mode, w.kind, w.range, tid, d,
                g.volley.autofireOn(k), g.hold[k], t >= 0 && g.blocked[t], g.force[k], w.slotAngle, w.arc, rel, g.volley.debugWeapon(k)))
        }
        SimDebug.out(sb.toString())
    }

    /** [run]'s per-step packing of the ships shots in flight can hit: agent index, owner, position, hit radius. */
    private val shotCand = IntArray(agents.size)
    private val shotOwner = IntArray(agents.size)
    private val shotX = FloatArray(agents.size)
    private val shotY = FloatArray(agents.size)
    private val shotR = FloatArray(agents.size)

    /** The run's v3 steering, while [run] runs (null otherwise). */
    private var steering: CatSteering? = null

    /** PhaseCloakStats.getSpeedMult at full effect: hard flux over 0.5 cuts a phased ship's top speed to 0.33. */
    private fun phaseSpeedMult(hard: Float) = 0.33f + 0.67f * (1f - min(1f, hard / 0.5f))

    private fun alive(e: Agent) = e.stepper?.let { it.hull > 0f } ?: true
    private fun dist(a: Agent, b: Agent) = length(b.body.x - a.body.x, b.body.y - a.body.y)
    private fun sizeNum(e: Agent) = when (e.ship.hullClass) {
        HullClass.CAPITAL -> 4f; HullClass.CRUISER -> 3f; HullClass.DESTROYER -> 2f; else -> 1f
    }

    /** radii(a, t) = a's radius + t's targeting radius as seen from a (decisions.md conventions). */
    private fun radii(a: Agent, t: Agent): Float {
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
    private val radiiCache = FloatArray(agents.size * agents.size) { Float.NaN }

    /** Closing speed of [e] on [a] (positive: approaching). */
    private fun closing(e: Agent, a: Agent): Float {
        val dx = a.body.x - e.body.x; val dy = a.body.y - e.body.y; val d = max(1e-3f, length(dx, dy))
        return ((e.body.vx - a.body.vx) * dx + (e.body.vy - a.body.vy) * dy) / d
    }

    /** Size weight of ships (no fighters) of one side within [arc]° toward [t] and [within] of [a]. */
    private fun arcWeight(a: Agent, t: Agent, enemies: Boolean, arc: Float, within: Float): Float {
        val bearing = angleOf(t.body.x - a.body.x, t.body.y - a.body.y)
        var w = 0f
        for (e in agents) {
            if (e === a || !alive(e) || e.owner !in 0..1) continue
            if (enemies == (e.owner == a.owner)) continue
            val d = dist(a, e)
            if (d > within) continue
            if (abs(shortestRotation(bearing, angleOf(e.body.x - a.body.x, e.body.y - a.body.y))) <= arc / 2f) w += e.weight()
        }
        return w
    }

    /** An enemy (size >= own - 2 or a destroyer) in the [arc]° arc behind [a] within max(1500, d + 500). */
    private fun rearEnemy(a: Agent, d: Float, arc: Float): Boolean {
        val back = a.body.facing + 180f
        val within = max(1500f, d + 500f)
        for (e in agents) {
            if (e.owner == a.owner || e.owner !in 0..1 || !alive(e)) continue
            if (e.ord() < a.ord() - 2 && e.ship.hullClass != HullClass.DESTROYER) continue
            if (dist(a, e) > within) continue
            if (abs(shortestRotation(back, angleOf(e.body.x - a.body.x, e.body.y - a.body.y))) <= arc / 2f) return true
        }
        return false
    }

    /** Bearing to the weapon lead point (movement.md §3.4). */
    private fun leadBearing(a: Agent, t: Agent): Float {
        val d = dist(a, t)
        val dp = max(0f, d - 0.75f * (a.ship.collisionRadius + t.ship.collisionRadius))
        val rvx = t.body.vx - a.body.vx; val rvy = t.body.vy - a.body.vy
        val ux = (a.body.x - t.body.x) / max(1e-3f, d); val uy = (a.body.y - t.body.y) / max(1e-3f, d)
        val close = ux * rvx + uy * rvy
        var spd = close + (a.info?.projectileSpeed ?: 10000f)
        if (spd <= 10f) spd = 20f
        val lt = ((dp - close * (dp / spd)) / spd).coerceIn(0f, 10f)
        return angleOf(t.body.x + rvx * lt - a.body.x, t.body.y + rvy * lt - a.body.y)
    }
}
