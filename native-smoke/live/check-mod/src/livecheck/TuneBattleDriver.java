package livecheck;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.combat.BaseEveryFrameCombatPlugin;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatEntityAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipVariantAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.impl.campaign.fleets.FleetFactoryV3;
import com.fs.starfarer.api.impl.campaign.fleets.FleetParamsV3;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.ids.FleetTypes;
import com.fs.starfarer.api.input.InputEventAPI;
import com.fs.starfarer.combat.CombatEngine;
import org.apache.log4j.Logger;
import org.lwjgl.util.vector.Vector2f;
import org.starficz.combataitweaks.CombatAIv2;
import org.starficz.combataitweaks.predictor.PredictorManager;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

// Runs inside the battle TuneBattle starts (group "tunebattle"). Each round spawns two seeded fleets, the player's
// with CAT ("cat") or without it ("vanilla"), lets them fight until one side has no ships left or the time cap, and
// writes one "TUNE" line with what each side lost; then clears the field for the next round. tools/tune_report.py
// pairs the rounds of each seed and sums CAT's effect.
//
// Settings (java_args in project.sh): cat.tune.seeds (comma separated, default 1,2,3), cat.tune.modes (default
// cat,vanilla), cat.tune.fp (fleet points per side, default 60), cat.tune.seconds (time cap per round in game seconds,
// default 240), cat.tune.speed (the combat time multiplier, default 1; the same engine time mult SpeedUp sets).
// Round times are game time (engine elapsed time, which the time mult scales), never frames.
//
// Server mode (group "tuneserver" or "tuneserverK"): the game stays in the battle and plays whatever rounds it is
// sent, until a stop job (tools/tune_queue.py sends them). It writes saves/common/cat_tune_ready.data when it can take
// work; between rounds it checks for cat_tune_job.data every 30 frames ("key=value" lines: id, seed, mode cat or
// vanilla, settings for CAT's Tuning (space separated name=value; empty = shipped defaults), fp and seconds optional;
// or a line "stop"), deletes it, plays the round and writes cat_tune_result_<id>.data with the TUNE settings, speed
// and round lines. The host writes a job only when no job file is waiting, renaming it into place so it is whole.
public class TuneBattleDriver extends BaseEveryFrameCombatPlugin {
    private static final Logger log = Global.getLogger(TuneBattleDriver.class);

    // test-only trace fields read from vanilla's AI internals (VanillaProbes: obfuscated names, smoke games only)
    static {
        org.starficz.combataitweaks.runtime.TraceRecorder.setExtraShipFields(VanillaProbes::probe);
    }

    static final String[] PLAYER_FACTIONS = {Factions.HEGEMONY, Factions.PERSEAN, Factions.INDEPENDENT, Factions.DIKTAT,
            Factions.LUDDIC_CHURCH};
    static final String[] ENEMY_FACTIONS = {Factions.TRITACHYON, Factions.PIRATES, Factions.HEGEMONY, Factions.PERSEAN,
            Factions.LUDDIC_CHURCH};
    /** Mirror matches (the line mix) draw from every faction above: high tech, low tech, pirates (the user, 2026-11-16). */
    static final String[] MIRROR_FACTIONS = {Factions.HEGEMONY, Factions.PERSEAN, Factions.INDEPENDENT, Factions.DIKTAT,
            Factions.LUDDIC_CHURCH, Factions.TRITACHYON, Factions.PIRATES};
    static final int CLEAR_FRAMES = 120;
    static final float PARK = 9000f;
    static final String SPEED_ID = "cat_tune_speed";
    /**
     * Dynamic speed (cat.tune.dynamic, default on): CAT rounds run at most at cat.tune.speed, slowed while CAT's
     * decisions fall behind (under DYN_LOW per game second over the last game second), sped up again above DYN_HIGH.
     * Physics steps don't need it (each frame is speed / fps game seconds, finer when slower); CAT's batches run in
     * real time, so this keeps a big battle measuring a CAT that decides as often as in play. Carried across rounds.
     *
     * v3 (a planner running): steered by the age of the orders in force instead (game seconds since their snapshot,
     * the worst over the last game second): slowed above DYN_AGE_HIGH, sped up under DYN_AGE_LOW. The decision rate
     * misread v3: a settled snapshot ends after a few sims and waits for the 0.1 s snapshot floor, so steady phases
     * read fast and sped the game up, and then a snapshot that needs all its sims ran 0.2-0.9 game s stale (n52, x3:
     * full-cycle p99 0.4-0.9 s against a 1-2 s retreat buffer). cat.tune.maxAge sets DYN_AGE_HIGH.
     */
    static final float DYN_LOW = 9f, DYN_HIGH = 9.5f, DYN_MIN = 0.5f;
    static float dynAgeHigh() {
        return Float.parseFloat(System.getProperty("cat.tune.maxAge", "0.3"));
    }
    private float dynAgeMax = 0f;
    private static float dynSpeed = -1f;
    private float dynGameAt = 0f;
    private int dynBatchesAt = 0;
    private long roundRealStart = 0L;

    /**
     * CAT's decisions so far: the old predictor's batches plus v3's planner snapshots (v3 doesn't use the predictor;
     * before 2026-11-17 its rounds read 0 here and dynamic speed pinned them at the floor).
     */
    private int decisions() {
        return PredictorManager.Companion.getInstance(engine).getBatchesCompleted()
            + org.starficz.combataitweaks.v3.plan.Planner.getSnapshotsTotal();
    }

    static boolean dynamic() {
        return !"false".equals(System.getProperty("cat.tune.dynamic", "true"));
    }

    static final String JOB = "cat_tune_job", READY = "cat_tune_ready", RESULT = "cat_tune_result_";

    private static final class Round {
        final int seed;
        /** "cat", "vanilla", or "clone": vanilla AI on variants cloned as a CAT round's are (the harness's control). */
        final String mode;
        final boolean cat;
        /** Server mode: the job's id, CAT settings ("" = defaults), fleet points and cap; null id in list mode. */
        final String jobId, settings;
        final float fp, seconds;
        /** Server mode: record this round's battle trace (cat.trace) into a fresh cat_trace folder. */
        final boolean trace;

        Round(int seed, boolean cat) {
            this(seed, cat ? "cat" : "vanilla", null, null, fpPerSide(), capSeconds(), false);
        }

        Round(int seed, String mode, String jobId, String settings, float fp, float seconds, boolean trace) {
            this.seed = seed;
            this.mode = mode;
            this.cat = mode.equals("cat");
            this.jobId = jobId;
            this.settings = settings;
            this.fp = fp;
            this.seconds = seconds;
            this.trace = trace;
        }
    }

    /** What [nextRound] returns when there are no more rounds (list mode) or a stop job came (server mode). */
    private static final Round STOP = new Round(-1, "vanilla", null, null, 0f, 0f, false);

    /** One spawned ship's starting numbers. */
    private static final class Entry {
        final ShipAPI ship;
        final int owner;
        final float fp, maxHull, armor, dp;

        Entry(ShipAPI ship, int owner, float fp, float maxHull, float armor, float dp) {
            this.ship = ship;
            this.owner = owner;
            this.fp = fp;
            this.dp = dp;
            this.maxHull = maxHull;
            this.armor = armor;
        }
    }

    private CombatEngineAPI engine;
    private boolean active, server;
    private Round current;
    private int frame = 0, clearUntil = -1, roundIndex = -1;
    private float roundStart = 0f;
    // CAT's predictor at the round's start: batches done and their worker time, for the round's throughput
    private int batchesAtStart = 0;
    private long batchMillisAtStart = 0L;
    private int planShipsAtStart = 0, planHoldsAtStart = 0, planMovesAtStart = 0, doomedAtStart = 0;
    private final List<Round> rounds = rounds();
    private final List<Entry> entries = new ArrayList<>();
    private final Map<String, Integer> catAttached = new HashMap<>();
    private ShipAPI parked0, parked1;
    private String enemyFaction, playerFaction, composition;

    static void note(String s) {
        log.info("LIVE_CHECK note: " + s);
    }

    static void expect(boolean ok, String id) {
        if (ok) Ctx.passed++;
        else Ctx.failed++;
        log.info("LIVE_CHECK " + (ok ? "ok" : "FAIL") + ": tunebattle / " + id);
    }

    /** This game's tunebattle group: "tunebattle" is slice 1, "tunebattleK" slice K; 0 when none runs. */
    static int slice() {
        for (String g : System.getProperty("live.check", "").split(",")) {
            g = g.trim();
            if (g.equals("tunebattle")) return 1;
            if (g.startsWith("tunebattle")) {
                try { return Integer.parseInt(g.substring("tunebattle".length())); } catch (NumberFormatException ignored) { }
            }
        }
        return 0;
    }

    /** This game's tuneserver group ("tuneserver" or "tuneserverK"), or null when it runs none. */
    /**
     * cat.tune.warroom: show each battle in the tactical view. Default on for the first server (group "tuneserver")
     * only, so the user can focus that game and watch; the others stay in the normal view.
     */
    static boolean warroom() {
        String v = System.getProperty("cat.tune.warroom");
        if (v != null) return "true".equals(v);
        return "tuneserver".equals(serverGroup());
    }

    private boolean warroomTried = false;

    /** CombatState.showWarroom() (what Tab does; no API for it, and mod scripts can't use java.lang.reflect). */
    private void openWarroom() {
        if (org.starficz.combataitweaks.runtime.HarnessHooks.showWarroom(engine)) note("TUNE tactical view opened (cat.tune.warroom)");
        else log.warn("TUNE could not open the tactical view");
    }

    static String serverGroup() {
        for (String g : System.getProperty("live.check", "").split(",")) {
            g = g.trim();
            if (g.startsWith("tuneserver")) return g;
        }
        return null;
    }

    /** The rounds of this game: its slice of the seeds (cat.tune.slices games share them), each in every mode. */
    static List<Round> rounds() {
        List<Round> list = new ArrayList<>();
        String[] modes = System.getProperty("cat.tune.modes", "cat,vanilla").split(",");
        int slices = Math.max(1, Integer.getInteger("cat.tune.slices", 1));
        int slice = Math.max(1, slice());
        int k = 0;
        for (String s : System.getProperty("cat.tune.seeds", "1,2,3").split(",")) {
            if (s.trim().isEmpty()) continue;
            int seed = Integer.parseInt(s.trim());
            if (k++ % slices != slice - 1) continue;
            for (String m : modes) list.add(new Round(seed, m.trim().equals("cat")));
        }
        return list;
    }

    static String describeRounds() {
        if (serverGroup() != null) return "sent by tools/tune_queue.py (server mode, " + serverGroup() + ")";
        StringBuilder b = new StringBuilder();
        for (Round r : rounds()) b.append(r.seed).append('/').append(r.mode).append(' ');
        return b.toString().trim();
    }

    private static float fpPerSide() {
        return Float.parseFloat(System.getProperty("cat.tune.fp", "60"));
    }

    private static float capSeconds() {
        return Float.parseFloat(System.getProperty("cat.tune.seconds", "240"));
    }

    static float speed() {
        return Math.max(0.1f, Float.parseFloat(System.getProperty("cat.tune.speed", "1")));
    }

    /** Game seconds since combat started: the engine's elapsed time, scaled by the time mult. */
    private float now() {
        return engine.getTotalElapsedTime(false);
    }

    @Override
    public void init(CombatEngineAPI engine) {
        this.engine = engine;
        server = serverGroup() != null;
        active = (slice() > 0 || server) && !engine.isSimulation() && engine.isInCampaign();
        if (!active) return;
        ((CombatEngine) engine).setShowDeploymentDialog(false);
        note("CAT tuning battle driver active: " + (server ? "server mode, " + serverGroup() : rounds.size() + " rounds"));
        note("TUNE settings " + org.starficz.combataitweaks.sim.Tuning.INSTANCE.describe());
        // the engine steps a fixed 1/fps x the time mult per frame, so speed / fps is the game time of one frame;
        // normal play is 1/60 s (fps 60, x1): at x4 the game's "fps" setting must be 240 to keep that
        float fps = Global.getSettings().getFloat("fps");
        float frame = speed() / Math.max(1f, fps);
        speedLine = String.format("TUNE speed x%s, fps setting %.0f: %.4f game seconds per frame (normal play 0.0167), cap %s game seconds per round",
                speed(), fps, frame, capSeconds());
        note(speedLine);
        if (Math.abs(frame - 1f / 60f) > 0.001f) {
            note(String.format("TUNE WARNING: frames are %.1fx normal play's (speed x%s at fps %.0f): set fps to %.0f in starsector-core/data/config/settings.json",
                    frame * 60f, speed(), fps, speed() * 60f));
        }
    }

    /**
     * Server mode: rounds per battle (cat.tune.roundsPerBattle, default 1). After that many the driver ends the battle
     * and TuneBattle starts a fresh one, so no engine state (CAT's predictor and caches, listeners, the fleet managers'
     * lists, the engine clock's float precision) carries from round to round: a long-lived engine drifted.
     */
    static int roundsPerBattle() {
        return Math.max(1, Integer.parseInt(System.getProperty("cat.tune.roundsPerBattle", "1")));
    }

    private int roundsThisBattle = 0;
    private String speedLine = "";
    /** cat.trace as launched (CAT_TRACE), restored for untraced server rounds. */
    private final String launchTrace = System.getProperty("cat.trace", "false");
    /** Static: the JVM stays warm across battles, so the warm-up round runs once per game, not once per battle. */
    private static boolean warmedUp = false;
    static final String WARMUP = "warmup";
    static final int WARMUP_SEED = 9999;

    /**
     * The next round to play: list mode, the next of [rounds] or [STOP] after the last; server mode, a waiting job
     * (checked every 30 frames), [STOP] for a stop job, or null while there is none.
     */
    private Round nextRound() {
        if (!server) return roundIndex + 1 < rounds.size() ? rounds.get(roundIndex + 1) : STOP;
        if (frame % 30 != 0) return null;
        if (!warmedUp) {
            // one unreported CAT round first: a fresh JVM runs CAT's predictor slowly until its code is compiled (the
            // first round of a game saw 2-4x the batch time), so every reported round runs on a warm game. 30 s of
            // game time since 2026-11-17 (the user; was 60 s)
            warmedUp = true;
            return new Round(WARMUP_SEED, "cat", WARMUP, "", fpPerSide(), 30f, false);
        }
        com.fs.starfarer.api.SettingsAPI s = Global.getSettings();
        if (!s.fileExistsInCommon(READY)) writeCommon(READY, "ready " + serverGroup() + "\n" + speedLine + "\n");
        if (!s.fileExistsInCommon(JOB)) return null;
        String text;
        try {
            text = s.readTextFileFromCommon(JOB);
        } catch (java.io.IOException e) {
            log.warn("TUNE could not read the job: " + e);
            return null;
        }
        s.deleteTextFileFromCommon(JOB);
        Map<String, String> job = new HashMap<>();
        for (String line : text.split("\n")) {
            line = line.trim();
            if (line.equals("stop")) return STOP;
            int eq = line.indexOf('=');
            if (eq > 0) job.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
        }
        try {
            String mode = job.getOrDefault("mode", "vanilla");
            if (!mode.equals("cat") && !mode.equals("clone")) mode = "vanilla";
            return new Round(Integer.parseInt(job.get("seed")), mode, job.getOrDefault("id", "?"),
                    job.getOrDefault("settings", ""),
                    job.containsKey("fp") ? Float.parseFloat(job.get("fp")) : fpPerSide(),
                    job.containsKey("seconds") ? Float.parseFloat(job.get("seconds")) : capSeconds(),
                    "1".equals(job.get("trace")) || "true".equals(job.get("trace")));
        } catch (RuntimeException e) {
            note("TUNE bad job, skipped: " + text.replace('\n', ' '));
            return null;
        }
    }

    private static void writeCommon(String name, String text) {
        try {
            Global.getSettings().writeTextFileToCommon(name, text);
        } catch (java.io.IOException | RuntimeException e) {
            // RuntimeException: the game's per-session write limit; the round is lost, the game keeps serving
            log.warn("TUNE could not write " + name + ": " + e);
        }
    }

    private static boolean isCombatShip(ShipAPI s) {
        return s.isAlive() && !s.isHulk() && !s.isFighter() && !s.isStationModule() && !s.isShuttlePod();
    }

    private static void pin(ShipAPI s, float x, float y) {
        if (s == null || !s.isAlive()) return;
        s.getLocation().set(x, y);
        s.getVelocity().set(0f, 0f);
    }

    @Override
    public void advance(float amount, List<InputEventAPI> events) {
        if (!active) return;
        frame++;
        if (frame == 2) {
            engine.setDoNotEndCombat(true);
            for (int owner = 0; owner < 2; owner++) {
                for (FleetMemberAPI m : engine.getFleetManager(owner).getReservesCopy()) {
                    ShipAPI s = engine.getFleetManager(owner).spawnFleetMember(m,
                            new Vector2f(owner == 0 ? -PARK : PARK, owner == 0 ? -PARK : PARK), 90f, 0f);
                    if (owner == 0) parked0 = s; else parked1 = s;
                }
            }
        }
        if (frame < 3) return;
        // the first game shows the battle in the tactical view (the war room, Tab) once per battle; closing it keeps
        // it closed until the next battle. Opening it can pause the game: the unpause just below clears that
        if (!warroomTried && warroom()) {
            warroomTried = true;
            openWarroom();
        }
        if (engine.isPaused()) engine.setPaused(false);
        engine.getTimeMult().modifyMult(SPEED_ID, currentSpeed());
        pin(parked0, -PARK, -PARK);
        pin(parked1, PARK, PARK);

        if (current == null || (clearUntil >= 0 && frame >= clearUntil)) {
            clearUntil = -1;
            current = null;
            if (server && roundsThisBattle >= roundsPerBattle()) {
                // a fresh engine for the next round(s): end this battle, TuneBattle starts the next one
                active = false;
                TuneBattle.restartPending = true;
                note("TUNE ending the battle after " + roundsThisBattle + " round(s) for a fresh engine");
                org.starficz.combataitweaks.runtime.TraceRecorder.Companion.flushNow(engine);
                engine.setDoNotEndCombat(false);
                engine.endCombat(0f);
                return;
            }
            Round next = nextRound();
            if (next == STOP) { finish(); return; }
            if (next == null) return;  // server mode: no job yet
            roundIndex++;
            roundsThisBattle++;
            current = next;
            startRound(next);
            return;
        }
        if (clearUntil >= 0) { clearField(); return; }

        Round r = current;
        if (r.cat && frame % 30 == 0) {
            for (Entry e : entries) {
                // v2 attaches a CombatAIv2 listener; v3 (ai=3) replaces the ship AI with V3ShipAI and adds no listener,
                // so before 2026-11-19 every v3 round logged a false "CAT ran on the player ships" FAIL (agents/frame63)
                if (e.owner == 0 && isCombatShip(e.ship) && (e.ship.hasListenerOfClass(CombatAIv2.class)
                        || e.ship.getShipAI() instanceof org.starficz.combataitweaks.v3.frame.V3ShipAI)) {
                    catAttached.merge(String.valueOf(roundIndex), 1, Integer::sum);
                    break;
                }
            }
        }
        if (frame % 30 != 0) return;
        int alive0 = 0, alive1 = 0;
        for (Entry e : entries) {
            if (!isCombatShip(e.ship) || e.ship.isRetreating()) continue;
            if (e.owner == 0) alive0++; else alive1++;
        }
        if (alive0 == 0 || alive1 == 0 || now() - roundStart >= r.seconds) {
            report(r, alive0, alive1);
            clearUntil = frame + CLEAR_FRAMES;
            clearField();
        }
    }

    /** This frame's time mult: the cap, or for a CAT round with dynamic speed, the speed CAT keeps up at. */
    private float currentSpeed() {
        float cap = speed();
        if (dynSpeed < 0f) dynSpeed = cap;
        if (current == null || !current.cat || !dynamic()) return cap;
        float g = now();
        org.starficz.combataitweaks.v3.plan.Planner planner = org.starficz.combataitweaks.v3.plan.Planner.Companion.existing(engine);
        org.starficz.combataitweaks.v3.plan.Orders orders = planner == null ? null : planner.orders();
        if (orders != null) dynAgeMax = Math.max(dynAgeMax, g - orders.getSnapTime());
        if (g - dynGameAt >= 1f) {
            int b = decisions();
            float rate = (b - dynBatchesAt) / (g - dynGameAt);
            if (dynGameAt > 0f) {
                boolean slow, fast;
                if (orders != null) {
                    float high = dynAgeHigh();
                    slow = dynAgeMax > high;
                    fast = dynAgeMax < 0.67f * high;
                } else {
                    slow = rate < DYN_LOW;
                    fast = rate > DYN_HIGH;
                }
                if (slow) dynSpeed = Math.max(DYN_MIN, dynSpeed * 0.85f);
                else if (fast) dynSpeed = Math.min(cap, dynSpeed * 1.08f);
            }
            dynGameAt = g;
            dynBatchesAt = b;
            dynAgeMax = 0f;
        }
        return Math.min(cap, dynSpeed);
    }

    private void startRound(Round r) {
        if (r.settings != null) {
            // server mode: this job's CAT settings on top of the launch values, before any CAT ship is spawned
            List<String> bad = org.starficz.combataitweaks.sim.Tuning.INSTANCE.apply(r.settings);
            if (!bad.isEmpty()) note("TUNE WARNING: unknown or unreadable settings ignored: " + bad);
            // the battle trace per round: write out the last recorder, drop it, and let CAT start a new one (a new
            // cat_trace/<time> folder) for this round when it's traced (cat.trace is read live)
            org.starficz.combataitweaks.runtime.TraceRecorder.Companion.flushNow(engine);
            engine.getCustomData().remove("CAT_TRACE_RECORDER");
            System.setProperty("cat.trace", r.trace ? "true" : launchTrace);
            // the flight recorder's dumps (cat_flight/TAG_..., written when something triggers) carry the job id
            System.setProperty("cat.flight.tag", r.jobId != null ? r.jobId : "seed" + r.seed + "-" + r.mode);
        }
        Random pick = new Random(r.seed * 7919L);
        playerFaction = PLAYER_FACTIONS[pick.nextInt(PLAYER_FACTIONS.length)];
        enemyFaction = ENEMY_FACTIONS[pick.nextInt(ENEMY_FACTIONS.length)];
        // mirror matches (cat.tune.mirror, default on with the line mix): the enemy is an exact copy of the player's
        // fleet, built from the same random, so vanilla against vanilla is even and the matchup's luck drops out
        boolean mirror = lineMix() && !"false".equals(System.getProperty("cat.tune.mirror", "true"));
        if (mirror) {
            playerFaction = MIRROR_FACTIONS[new Random(r.seed * 7919L).nextInt(MIRROR_FACTIONS.length)];
            enemyFaction = playerFaction;
        }
        entries.clear();
        List<FleetMemberAPI> own = fleet(playerFaction, new Random(r.seed * 2L + 1L), r.fp);
        List<FleetMemberAPI> foe = fleet(enemyFaction, new Random(r.seed * 2L + (mirror ? 1L : 2L)), r.fp);
        StringBuilder comp = new StringBuilder();
        for (FleetMemberAPI m : own) comp.append(m.getVariant().getHullVariantId()).append(' ');
        comp.append("vs ");
        for (FleetMemberAPI m : foe) comp.append(m.getVariant().getHullVariantId()).append(' ');
        composition = comp.toString().trim();
        // cat.tune.spawn: each side's distance from the centre (line mix default 5000, 10000 apart: frigates arrive
        // first, then destroyers, cruisers and capitals, with room to pull away; patrols 3000)
        float half = Float.parseFloat(System.getProperty("cat.tune.spawn", lineMix() ? "5000" : "3000"));
        spawn(own, 0, -half, 90f, r.mode);
        spawn(foe, 1, half, 270f, "vanilla");
        roundStart = now();
        roundRealStart = System.nanoTime();
        dynGameAt = 0f;
        PredictorManager pm = PredictorManager.Companion.getInstance(engine);
        batchesAtStart = decisions();
        batchMillisAtStart = pm.getBatchMillisTotal();
        planShipsAtStart = pm.getPlanShipBatches();
        planHoldsAtStart = pm.getPlanHoldShipBatches();
        doomedAtStart = pm.getCommitDoomedShipBatches();
        planMovesAtStart = pm.getPlanMovesTaken();
        note(String.format("round %d: seed %d %s, %s vs %s: %s%s", roundIndex + 1, r.seed, r.mode,
                playerFaction, enemyFaction, composition, r.jobId == null ? "" : " (job " + r.jobId + ")"));
    }

    /** cat.tune.mix: "line" (default, from 2026-11-16) or "patrol" (the earlier small-ship patrols, fp per side). */
    static boolean lineMix() {
        return !"patrol".equals(System.getProperty("cat.tune.mix", "line"));
    }

    /** cat.tune.dp: deployment points per side for the line mix (default 160). */
    static float dpPerSide() {
        return Float.parseFloat(System.getProperty("cat.tune.dp", "160"));
    }

    private List<FleetMemberAPI> fleet(String faction, Random random, float fp) {
        if (lineMix()) return lineFleet(faction, random, dpPerSide());
        FleetParamsV3 p = new FleetParamsV3(null, null, faction, 1f, FleetTypes.PATROL_LARGE, fp, 0f, 0f, 0f, 0f, 0f, 0f);
        p.ignoreMarketFleetSizeMult = true;
        p.random = random;
        CampaignFleetAPI made = FleetFactoryV3.createFleet(p);
        List<FleetMemberAPI> members = new ArrayList<>();
        for (FleetMemberAPI m : made.getFleetData().getMembersListCopy()) if (!m.isFighterWing()) members.add(m);
        return members;
    }

    /**
     * A battle line (the user's mix, 2026-11-16): 1 capital (a third cruiser when the faction's fleets bring none), 2
     * cruisers, then destroyers and frigates in turn up to about [dp] deployment points; no civilian hulls. Drawn from
     * big combat fleets of the faction at full quality, so the ships and variants are the faction's own, and from
     * [random] only, so a seed always gives the same fleet.
     */
    private List<FleetMemberAPI> lineFleet(String faction, Random random, float dp) {
        Map<ShipAPI.HullSize, List<FleetMemberAPI>> pool = new HashMap<>();
        for (ShipAPI.HullSize h : ShipAPI.HullSize.values()) pool.put(h, new ArrayList<>());
        for (int attempt = 0; attempt < 6; attempt++) {
            FleetParamsV3 p = new FleetParamsV3(null, null, faction, 1f, FleetTypes.TASK_FORCE, 300f, 0f, 0f, 0f, 0f, 0f, 0f);
            p.ignoreMarketFleetSizeMult = true;
            p.random = random;
            CampaignFleetAPI made = FleetFactoryV3.createFleet(p);
            for (FleetMemberAPI m : made.getFleetData().getMembersListCopy()) {
                if (m.isFighterWing() || m.isCivilian() || m.isMothballed()) continue;
                pool.get(m.getHullSpec().getHullSize()).add(m);
            }
            if (!pool.get(ShipAPI.HullSize.CAPITAL_SHIP).isEmpty() && pool.get(ShipAPI.HullSize.CRUISER).size() >= 3
                    && pool.get(ShipAPI.HullSize.DESTROYER).size() >= 4 && pool.get(ShipAPI.HullSize.FRIGATE).size() >= 4) {
                break;
            }
        }
        for (List<FleetMemberAPI> l : pool.values()) Collections.shuffle(l, random);
        List<FleetMemberAPI> out = new ArrayList<>();
        float[] used = {0f};
        java.util.function.Function<ShipAPI.HullSize, Boolean> take = h -> {
            List<FleetMemberAPI> l = pool.get(h);
            if (l.isEmpty()) return false;
            FleetMemberAPI m = l.remove(0);
            out.add(m);
            used[0] += m.getDeploymentPointsCost();
            return true;
        };
        if (!take.apply(ShipAPI.HullSize.CAPITAL_SHIP)) take.apply(ShipAPI.HullSize.CRUISER);
        take.apply(ShipAPI.HullSize.CRUISER);
        take.apply(ShipAPI.HullSize.CRUISER);
        // destroyers and frigates in turn while they fit (a little over the budget is fine, as the fleet factory does)
        ShipAPI.HullSize[] order = {ShipAPI.HullSize.DESTROYER, ShipAPI.HullSize.FRIGATE};
        int k = 0, misses = 0;
        while (used[0] < dp - 3f && misses < 2) {
            ShipAPI.HullSize h = order[k++ % 2];
            List<FleetMemberAPI> l = pool.get(h);
            if (l.isEmpty() || used[0] + l.get(0).getDeploymentPointsCost() > dp + 6f) { misses++; continue; }
            misses = 0;
            take.apply(h);
        }
        return out;
    }

    /**
     * cat.tune.vanillaDeploy (default on with the line mix; the user, 2026-11-16: "thats not how vanilla deploy works"):
     * each round's ships go into their side's reserves and vanilla deploys them, as at a battle's start without the
     * deployment dialog (CombatFleetManager.deployAll: its formation and the initial burn, the deploy line (map height -
     * standoff range) / 2 in from each edge). Off: the old row, spawned left to right at +-cat.tune.spawn.
     */
    static boolean vanillaDeploy() {
        return lineMix() && !"false".equals(System.getProperty("cat.tune.vanillaDeploy", "true"));
    }

    private void spawn(List<FleetMemberAPI> members, int owner, float y, float facing, String mode) {
        if (vanillaDeploy()) {
            deployVanilla(members, owner, mode);
            return;
        }
        int i = 0;
        for (FleetMemberAPI m : members) {
            // The player side always gets the same set-up, whatever the mode, and only "cat" adds CAT's tag: cloning
            // the variant and setting it (FleetMember.setVariant then recomputes the member's stats) measurably changed
            // the ships (2026-11-15: vanilla AI on clones lost ~0.11 more own hull share than on the originals), so
            // vanilla rounds that skipped it compared different ships. "clone" is now the same as "vanilla".
            // Both sides take it (2026-11-16): with only the player side cloned, vanilla-vs-vanilla mirrors went 15-0
            // to the player side (run 14), so the clone path itself changes the ships.
            ShipVariantAPI v = m.getVariant().clone();
            if (owner == 0 && mode.equals("cat")) v.addTag(AiBattle.ENABLE_TAG);
            m.setVariant(v, false, true);
            m.setOwner(owner);
            float row = (i / 20) * 600f;
            // the line mix brings capitals and cruisers: spaced wider so none spawn overlapping
            float spacing = lineMix() ? 800f : 450f;
            Vector2f at = new Vector2f(((i % 20) - members.size() / 2f) * spacing, y + (owner == 0 ? -row : row));
            ShipAPI s = engine.getFleetManager(owner).spawnFleetMember(m, at, facing, 0f);
            i++;
            if (s == null) continue;
            s.setCurrentCR(Math.max(s.getCurrentCR(), 0.7f));
            entries.add(new Entry(s, owner, m.getFleetPointCost(), s.getMaxHitpoints(), armor(s),
                    m.getDeploymentPointsCost()));
        }
    }

    private void deployVanilla(List<FleetMemberAPI> members, int owner, String mode) {
        com.fs.starfarer.api.combat.CombatFleetManagerAPI fm = engine.getFleetManager(owner);
        fm.setSuppressDeploymentMessages(true);
        for (FleetMemberAPI m : members) {
            // the same set-up as the row (see spawn): both sides cloned, only CAT rounds' own side tagged
            ShipVariantAPI v = m.getVariant().clone();
            if (owner == 0 && mode.equals("cat")) v.addTag(AiBattle.ENABLE_TAG);
            m.setVariant(v, false, true);
            m.setOwner(owner);
            fm.addToReserves(m);
        }
        float standoff = engine.getContext() != null ? engine.getContext().getStandoffRange() : 6000f;
        float offset = (engine.getMapHeight() - standoff) * 0.5f;
        // the burn: deployAll mid-battle is a reinforcement, which vanilla gives the NORMAL burn (6 s, +1), so both
        // fleets flew ~3000 su each and arrived nearly touching (n42: CAT's front ships 714-946 su from the enemy right
        // after the fly-in). A battle's start uses the INITIAL burn (1 s, +1; CombatFleetManager deploy,
        // BattleCreationContext defaults): set for this deployAll only, so the fleets end ~3600 apart as in vanilla.
        com.fs.starfarer.api.combat.BattleCreationContext ctx = engine.getContext();
        float normalBurn = ctx != null ? ctx.getNormalDeploymentBurnDuration() : 0f;
        if (ctx != null) ctx.setNormalDeploymentBurnDuration(ctx.getInitialDeploymentBurnDuration());
        boolean ok;
        try {
            ok = org.starficz.combataitweaks.runtime.HarnessHooks.deployAll(fm, offset);
        } finally {
            if (ctx != null) ctx.setNormalDeploymentBurnDuration(normalBurn);
        }
        int found = 0;
        for (FleetMemberAPI m : members) {
            ShipAPI s = fm.getShipFor(m);
            if (s == null) continue;
            found++;
            s.setCurrentCR(Math.max(s.getCurrentCR(), 0.7f));
            entries.add(new Entry(s, owner, m.getFleetPointCost(), s.getMaxHitpoints(), armor(s),
                    m.getDeploymentPointsCost()));
        }
        if (!ok || found < members.size()) {
            log.warn("TUNE vanilla deploy, side " + owner + ": deployAll " + (ok ? "ran" : "FAILED") + ", " + found + " of "
                    + members.size() + " ships found");
        }
        if (owner == 0 && roundIndex == 0) {
            note(String.format("TUNE vanilla deploy: map %.0f x %.0f, standoff %.0f, deploy line %.0f in from each edge, burn %.1f s (initial)",
                    engine.getMapWidth(), engine.getMapHeight(), standoff, offset, ctx != null ? ctx.getInitialDeploymentBurnDuration() : -1f));
        }
    }

    private static float armor(ShipAPI s) {
        if (s.getArmorGrid() == null) return 0f;
        float sum = 0f;
        for (float[] col : s.getArmorGrid().getGrid()) for (float c : col) sum += c;
        return sum;
    }

    /**
     * One line per round: per side, FP and ships fielded and lost, and the FP-weighted share of hull and armor lost
     * (a destroyed ship counts as all of it).
     */
    private void report(Round r, int alive0, int alive1) {
        float[] fp = new float[2], fpLost = new float[2], hullLost = new float[2], armorLost = new float[2];
        // the same pool shift on other bases: deployment points, and raw hull points (no weights)
        float[] dp = new float[2], dpLost = new float[2], hp = new float[2], hpLost = new float[2];
        int[] ships = new int[2], lost = new int[2], retreated = new int[2];
        for (Entry e : entries) {
            int o = e.owner;
            fp[o] += e.fp;
            dp[o] += e.dp;
            hp[o] += e.maxHull;
            ships[o]++;
            boolean dead = !e.ship.isAlive() || e.ship.isHulk() || !engine.isEntityInPlay(e.ship);
            float share = dead ? 1f : 1f - e.ship.getHitpoints() / Math.max(1f, e.maxHull);
            dpLost[o] += e.dp * share;
            hpLost[o] += e.maxHull * share;
            if (e.ship.isRetreating() && !dead) retreated[o]++;
            if (dead) {
                lost[o]++;
                fpLost[o] += e.fp;
                hullLost[o] += e.fp;
                armorLost[o] += e.fp;
            } else {
                hullLost[o] += e.fp * (1f - e.ship.getHitpoints() / Math.max(1f, e.maxHull));
                if (e.armor > 0f) armorLost[o] += e.fp * (1f - armor(e.ship) / e.armor);
            }
        }
        float seconds = now() - roundStart;
        // CAT's decision rate this round: batches per game second (it aims for 10; fewer means the worker fell
        // behind, so CAT decided less often than in a normal game) and worker ms per batch. 0 in vanilla rounds.
        PredictorManager pm = PredictorManager.Companion.getInstance(engine);
        int batches = decisions() - batchesAtStart;
        float batchRate = batches / Math.max(0.001f, seconds);
        float batchMs = batches == 0 ? 0f : (pm.getBatchMillisTotal() - batchMillisAtStart) / (float) batches;
        // the fleet plan search (fleetPlan=1): share of plan-following ship-batches told to hold, and moves taken
        int planShips = pm.getPlanShipBatches() - planShipsAtStart;
        float planHold = planShips == 0 ? 0f : (pm.getPlanHoldShipBatches() - planHoldsAtStart) / (float) planShips;
        int planMoves = pm.getPlanMovesTaken() - planMovesAtStart;
        // the commit plan's doom check: share of planned ship-batches found doomed
        float doomed = planShips == 0 ? 0f : (pm.getCommitDoomedShipBatches() - doomedAtStart) / (float) planShips;
        String winner = alive1 == 0 && alive0 > 0 ? "player" : alive0 == 0 && alive1 > 0 ? "enemy" : "none";
        String line = String.format("TUNE seed=%d mode=%s time=%.0f winner=%s own=%s/%d ships %.0f fp lost=%d ships %.0f fp hull=%.3f armor=%.3f retreated=%d"
                        + " enemy=%s/%d ships %.0f fp lost=%d ships %.0f fp hull=%.3f armor=%.3f retreated=%d fleets=%s speed=%s batches=%.1f batchms=%.0f planhold=%.2f planmoves=%d doomed=%.3f dp=%.3f/%.3f hp=%.3f/%.3f",
                r.seed, r.mode, seconds, winner,
                playerFaction, ships[0], fp[0], lost[0], fpLost[0], hullLost[0] / Math.max(1f, fp[0]), armorLost[0] / Math.max(1f, fp[0]), retreated[0],
                enemyFaction, ships[1], fp[1], lost[1], fpLost[1], hullLost[1] / Math.max(1f, fp[1]), armorLost[1] / Math.max(1f, fp[1]), retreated[1],
                composition.replace(' ', '+'), speed(), batchRate, batchMs, planHold, planMoves, doomed,
                dpLost[0] / Math.max(1f, dp[0]), dpLost[1] / Math.max(1f, dp[1]),
                hpLost[0] / Math.max(1f, hp[0]), hpLost[1] / Math.max(1f, hp[1]));
        // the speed the round really ran at (game seconds per real second): under the cap when dynamic speed slowed it
        float realSeconds = (System.nanoTime() - roundRealStart) / 1e9f;
        line += String.format(" realx=%.2f", seconds / Math.max(0.001f, realSeconds));
        // the flight recorder's audit: forecast against actual hull and overloads, back-offs that closed in, dumps
        org.starficz.combataitweaks.runtime.FlightRecorder fr = org.starficz.combataitweaks.runtime.FlightRecorder.Companion.get(engine);
        if (fr != null) line += " " + fr.summary();
        note(line);
        if (r.trace) org.starficz.combataitweaks.runtime.TraceRecorder.Companion.flushNow(engine);
        if (r.jobId != null && !r.jobId.equals(WARMUP)) {
            // server mode: the result the host collects, with the settings this round used (a run folder's results.txt
            // to tools/tune_report.py, which groups CAT rounds by their settings line)
            writeCommon(RESULT + r.jobId, "LIVE_CHECK note: TUNE settings "
                    + org.starficz.combataitweaks.sim.Tuning.INSTANCE.describe() + "\nLIVE_CHECK note: " + speedLine
                    + "\nLIVE_CHECK note: job=" + r.jobId + " " + line + "\n");
        }
        expect(ships[0] > 0 && ships[1] > 0, String.format("round %d (seed %d %s): both fleets fielded", roundIndex + 1, r.seed,
                r.mode));
        if (r.cat) {
            expect(catAttached.getOrDefault(String.valueOf(roundIndex), 0) > 0,
                    String.format("round %d (seed %d cat): CAT ran on the player ships", roundIndex + 1, r.seed));
        }
    }

    /** Removes every ship but the two parked ones, wrecks and fighters included, and everything in flight. */
    private void clearField() {
        for (ShipAPI s : new ArrayList<>(engine.getShips())) {
            if (s == parked0 || s == parked1) continue;
            engine.removeEntity(s);
        }
        for (CombatEntityAPI m : new ArrayList<>(engine.getMissiles())) engine.removeEntity(m);
        for (CombatEntityAPI p : new ArrayList<>(engine.getProjectiles())) engine.removeEntity(p);
    }

    private void finish() {
        active = false;
        org.starficz.combataitweaks.runtime.TraceRecorder.Companion.flushNow(engine);
        log.info("LIVE_CHECK COMPLETE passed=" + Ctx.passed + " failed=" + Ctx.failed);
        System.exit(Ctx.failed == 0 ? 0 : 3);
    }
}
