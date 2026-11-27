"""Guard for v3.5's "every behaviour value in one place" (docs/v3.5-refactor-plan.md 4.4b): CAT's decision code
(src/.../plan, frame, planner) declares no numeric constants of its own. A behaviour value belongs in
config/Tuning.kt (a knob with its doc and range); a vanilla-fidelity number lives next to the vanilla code it ports
(not in these folders); only the structural constants below are allowed here.

    python tools/check_constants.py        exit 0: clean; 1: a new numeric constant (listed)

Run by test/run-unit-tests.ps1 after the unit tests.
"""
import os
import re
import sys

ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "src", "org", "starficz", "combataitweaks")
FOLDERS = [os.path.join(ROOT, d) for d in ("plan", "plan2", "frame", "planner")]

# file name -> constant -> why it isn't a behaviour value
ALLOWED = {
    "Bracket.kt": {"NONE": "the 'no try' sentinel"},
    "Margin.kt": {"EVERY": "refresh cadence of a per-step table (performance)"},
    "Policy.kt": {"RETARGET_STEPS": "the frame AI's re-target cadence the sim mirrors",
                  "STEER_STEPS": "the frame AI's re-steer cadence the sim mirrors",
                  "ROLLOUT_CANDS": "array size (v4 rollout target candidates)"},
    "Steer.kt": {"OBSTACLE": "owner id for obstacles", "HEADINGS": "sampled headings (resolution)",
                 "COLLIDE_COST": "a rank, not a weight: below every clear candidate"},
    "Thrust.kt": {"ACCELERATE": "bit flag", "BACKWARDS": "bit flag", "LEFT": "bit flag", "RIGHT": "bit flag",
                  "DECELERATE": "bit flag"},
    "FrameAI.kt": {"MAX_VIEW": "array size"},
    "Controller.kt": {"PRESS": "stance code", "HOLD": "stance code", "BACK": "stance code",
                      "LEAVE": "the 'host decides' sentinel"},
    "Fleet.kt": {"ENGAGE": "goal code", "HUNT": "goal code"},
    "Goal.kt": {n: "goal channel code (the oracle's action space, docs/oracle-design.md 4.1-4.4)" for n in (
        "NONE", "APPROACH", "MID", "EDGE", "OUT", "AUTO", "STILL", "STRAFE_L", "STRAFE_R", "FLANK_L", "FLANK_R", "ALLIES",
        "AWAY", "FACE_HOST", "NOSE", "SHIELD", "BROAD_L", "BROAD_R", "FIRE_ALL", "FIRE_EFFICIENT", "FIRE_HOLD", "SHIELD_DEFAULT", "SHIELD_AGGRESSIVE", "SHIELD_CONSERVATIVE")},
    "CatShield.kt": {"INCOMING_BIN": "the orders' forecast bin (data layout) the sim mirrors"},
    "Planner.kt": {"INCOMING_BIN": "the orders' forecast bin (data layout)",
                   "INCOMING_SECONDS": "the orders' forecast length (data layout)",
                   "IDLE_SECONDS": "thread idle timeout", "LOG_EVERY": "log cadence",
                   "RECENT_SNAPSHOTS": "trace buffer size", "SWITCH_SNAPSHOT_EVERY": "trace cadence"},
}

DECL = re.compile(r"^\s*(?:private\s+|internal\s+)?(?:const\s+)?val\s+([A-Z][A-Z0-9_]*)\s*(?::\s*\w+\s*)?=\s*-?[0-9]")

bad = []
for folder in FOLDERS:
    for dp, _, fs in os.walk(folder):
        for f in fs:
            if not f.endswith(".kt"):
                continue
            for n, line in enumerate(open(os.path.join(dp, f), encoding="utf-8"), 1):
                m = DECL.match(line)
                if m and m.group(1) not in ALLOWED.get(f, {}):
                    bad.append(f"{os.path.relpath(os.path.join(dp, f), ROOT)}:{n}: {line.strip()}")
if bad:
    print("CONSTANTS: numeric constants in CAT's decision code (move them to config/Tuning.kt, or allow them in "
          "tools/check_constants.py if structural):")
    for b in bad:
        print("  " + b)
    sys.exit(1)
print("CONSTANTS: ok (no behaviour constants outside config/Tuning.kt)")
