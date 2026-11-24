package livecheck;

import com.fs.starfarer.api.EveryFrameScript;
import com.fs.starfarer.api.GameState;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.combat.BattleCreationContext;
import com.fs.starfarer.api.fleet.FleetGoal;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.fleet.FleetMemberType;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.combat.CombatEngine;

import java.util.List;

// Tuning battles (plan milestone 6): one battle holding rounds of seeded fleet fights, each seed fought once with CAT
// on the player side and once with vanilla AI, so a setting is judged by CAT's effect on the same fights.
// TuneBattleDriver stages the rounds. Both sides only bring an unarmed ox, parked far away, so the battle never ends
// between rounds; the round fleets are spawned by the driver.
public final class TuneBattle {
    private TuneBattle() {
    }

    static final String PARKED = "ox_Standard";

    public static List<Step> steps() {
        return List.of(TuneBattle::start);
    }

    /** Set by TuneBattleDriver when it ended the battle for a fresh one; the restarter below starts it. */
    static volatile boolean restartPending = false;
    private static CampaignFleetAPI enemyFleet;

    static void start(Ctx c) {
        c.note("tuning battle: rounds " + TuneBattleDriver.describeRounds());
        battle();
        c.note("battle started");
        // server mode: start a fresh battle whenever the driver ended one (back in the campaign, no dialog up)
        Global.getSector().addTransientScript(new EveryFrameScript() {
            private int wait = 0;

            @Override
            public boolean isDone() {
                return false;
            }

            @Override
            public boolean runWhilePaused() {
                return true;
            }

            @Override
            public void advance(float amount) {
                if (!restartPending || Global.getCurrentState() != GameState.CAMPAIGN) {
                    wait = 0;
                    return;
                }
                if (Global.getSector().getCampaignUI().getCurrentInteractionDialog() != null) return;
                if (++wait < 10) return;
                restartPending = false;
                wait = 0;
                battle();
            }
        });
        c.frames(10000000);
    }

    /** Fresh fleets (a parked ox each) and a fresh battle: a new combat engine, with a new TuneBattleDriver. */
    static void battle() {
        // The base save was started on Easy, where the player's side takes easyPlayerDamageTakenMult (0.75) damage:
        // mirrors went 0.20 own hull against 0.57 enemy for vanilla vs vanilla (run 15). Normal for every battle.
        Global.getSector().setDifficulty("normal");
        Global.getSettings().setFloat("easyPlayerDamageTakenMult", 1f);
        Global.getSettings().setFloat("easyPlayerDamageDealtMult", 1f);
        CampaignFleetAPI player = Global.getSector().getPlayerFleet();
        player.getCargo().addCrew(20000);
        player.getCargo().addSupplies(5000);
        player.getCargo().addFuel(2000);
        for (FleetMemberAPI m : player.getFleetData().getMembersListCopy()) player.getFleetData().removeFleetMember(m);
        FleetMemberAPI flag = Global.getFactory().createFleetMember(FleetMemberType.SHIP, PARKED);
        player.getFleetData().addFleetMember(flag);
        player.getFleetData().setFlagship(flag);

        CampaignFleetAPI enemy = Global.getFactory().createEmptyFleet(Factions.TRITACHYON, "Tuning enemy", true);
        enemy.getFleetData().addFleetMember(Global.getFactory().createFleetMember(FleetMemberType.SHIP, PARKED));
        for (CampaignFleetAPI f : new CampaignFleetAPI[]{player, enemy}) {
            f.getFleetData().setSyncNeeded();
            f.getFleetData().syncIfNeeded();
        }
        if (enemyFleet != null && enemyFleet.getContainingLocation() != null) {
            enemyFleet.getContainingLocation().removeEntity(enemyFleet);
        }
        enemyFleet = enemy;
        player.getContainingLocation().addEntity(enemy);
        enemy.setLocation(player.getLocation().x + 150f, player.getLocation().y);

        ((CombatEngine) CombatEngine.getInstance()).setShowDeploymentDialog(false);
        BattleCreationContext context = new BattleCreationContext(player, FleetGoal.ATTACK, enemy, FleetGoal.ATTACK);
        // Rounds share one battle, so nothing battle-wide may carry from round to round: the admirals' full retreat
        // (BaseBattleStrategy orders it from the side's losses so far, which pile up over rounds) and the map
        // objectives (nav buoys, sensor arrays, comm relays: their bonuses stay with whoever took them).
        context.aiRetreatAllowed = false;
        context.fightToTheLast = true;
        // cat.tune.objectives=true (CAT_TUNE_SET) spawns them anyway: safe with one round per battle (server mode's
        // default cat.tune.roundsPerBattle=1), where no bonus can carry to the next round
        context.objectivesAllowed = Boolean.getBoolean("cat.tune.objectives");
        // the battle is created with a parked ox a side (the round fleets spawn later), under vanilla's fleet-points
        // threshold for objectives (BattleCreationPluginImpl :100-108): force them
        context.forceObjectivesOnMap = context.objectivesAllowed;
        Global.getSector().getCampaignUI().startBattle(context);
    }
}
