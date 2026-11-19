package livecheck;

import java.util.ArrayList;
import java.util.List;

public final class Groups {
    private Groups() {
    }

    // comma separated groups run one after the other in one game, far faster than one boot per group.
    // the runner script reads the case labels below to check group names before it starts the game
    public static List<Step> get(String group) {
        List<Step> all = new ArrayList<>();
        for (String one : group.split(",")) {
            switch (one) {
                // tuning: rounds of seeded fleet battles, each with CAT and with vanilla AI; ends the run. With
                // cat.tune.slices N, "tunebattleK" plays every Nth seed from the K-th (one per --shards game)
                case "tunebattle":
                case "tunebattle2":
                case "tunebattle3":
                case "tunebattle4":
                case "tunebattle5":
                case "tunebattle6":
                // tuning server: the same battle, kept open and fed rounds by tools/tune_queue.py until it sends stop
                // (one per --shards game: tuneserver, tuneserver2 ...); see TuneBattleDriver
                case "tuneserver":
                case "tuneserver2":
                case "tuneserver3":
                case "tuneserver4":
                case "tuneserver5":
                case "tuneserver6":
                case "tuneserver7":
                case "tuneserver8":
                    all.addAll(TuneBattle.steps());
                    break;
                default:
                    throw new IllegalArgumentException("Unknown group " + one);
            }
        }
        return all;
    }
}
