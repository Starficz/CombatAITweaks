# Settings of this mod project for the starsector-native-smoke skill (smoke.sh checks, run-live-checks.sh --project).
# The runner sources this file in bash: plain assignments and the two functions, nothing else.

# slot owner, shown in smoke.sh status: letters, digits, '.', '_' and '-'
OWNER=combataitweaks

# ids (mod_info.json "id") of mods to enable besides this one. Dependencies named in mod_info.json files are added
# by the runner, so list only extra mods the checks want, such as lw_console
# CAT_EXTRA_DEPS: more mod ids for one run (2026-11-19: division_ai, the Divisions mod, for a vanilla vs Divisions test)
DEPS=(${CAT_EXTRA_DEPS:-})

# the mod's own Java package, so the profile report covers and warns about its code
PROFILE_PKG=org.starficz.combataitweaks

# the check mod: a copy of the skill's templates/live-check-mod with this project's groups
CHECK_DIR="$PROJECT/native-smoke/live/check-mod"

# How the mod under test gets built and staged. Without stage_mod the runner links the project's folders and copies
# its built jars (it stops with STALE_JAR when a jar is older than the sources).
# With a compile gate, build with it and stage its jar, so the game runs what the gate checked. The function runs in
# the runner's shell: PROJECT is this project, STAGE the folder to fill, LIVE_SCRIPTS the skill's scripts/live.
# CAT is Kotlin: build it with a Kotlin 2.3+ kotlinc (build-jar.ps1 finds IntelliJ's; CAT_KOTLIN_HOME picks one) into
# the work folder, never into jars/. It compiles against the dependency folders this run loads (find-mod.sh, the
# highest version of each id) with the JDK of the smoke setup.
# CAT_STARUI_JAR: compile against a StarUILib jar built from source when the installed one lags behind it.
stage_mod() {
    local out="$STAGE.build/CombatAITweaks.jar" dir id flag
    local args=(-OutJar "$(cygpath -w "$out")")
    for id in lw_lazylib:-LazyLibDir patchlib:-PatchLibDir; do
        dir=$(bash "$LIVE_SCRIPTS/find-mod.sh" "$GAME" "${id%%:*}") || return 1
        args+=("${id#*:}" "$(cygpath -w "$dir")")
    done
    if [ -n "${CAT_STARUI_JAR:-}" ]; then
        args+=(-StarUIJar "$(cygpath -w "$CAT_STARUI_JAR")")
    else
        dir=$(bash "$LIVE_SCRIPTS/find-mod.sh" "$GAME" staruilib) || return 1
        args+=(-StarUIJar "$(cygpath -w "$dir/jars/StarUILib.jar")")
    fi
    dir=$(bash "$LIVE_SCRIPTS/smoke-slot.sh" get javac_dir 2>/dev/null) && [ -n "$dir" ] && args+=(-JdkBin "$(cygpath -w "$dir")")
    # one build per source state: slots staged together (--shards, the tuning servers) reuse the jar the first one
    # built instead of each compiling the same sources again (~20 s each, one after another under the staging lock).
    # The key is every source file's path, size and time plus the dependency arguments (not the slot's own -OutJar)
    local key cache
    key=$( { printf '%s
' "${args[@]:2}"; find "$PROJECT/src" -name '*.kt' -printf '%P %s %T@
' | sort; } | sha1sum | cut -c1-16)
    cache="$(dirname -- "$LIVE")/cat-jar-cache"
    mkdir -p -- "$STAGE.build" "$cache"
    if [ -f "$cache/$key.jar" ]; then
        cp -- "$cache/$key.jar" "$out" || return 1
        echo "reused the jar built from these sources ($key)"
    else
        powershell.exe -NoProfile -ExecutionPolicy Bypass -File "$(cygpath -w "$PROJECT/native-smoke/live/build-jar.ps1")" "${args[@]}" || return 1
        rm -f -- "$cache"/*.jar
        cp -- "$out" "$cache/$key.jar"
    fi
    bash "$LIVE_SCRIPTS/stage-mod.sh" "$PROJECT" "$STAGE" "$out"
}

# extra JVM arguments for the game, one per line. LAUNCH is base while the base save is made, checks for the run
# itself; GROUP holds the groups (an older check mod that reads its own property: -Dmymod.check=$GROUP on checks only)
# java_args() {
#     printf '%s\n' "-Dmymod.switch=${SWITCHES:-on}"
# }

# aibattle size per side: small by default (laptop); CAT_BATTLE_FLEETS=2 CAT_BATTLE_FP=250 for a big stress battle
# CAT_TRACE=false turns off the battle trace (saves/common/cat_trace/ in the work folder; tools/trace_report.py)
# CAT_FLIGHT=false turns off the flight recorder (always-on audit; dumps to saves/common/cat_flight/ on triggers)
# CAT_PD=false leaves point defense out of the predictions (plan §14), for A/B runs
# tunebattle: CAT_TUNE_SEEDS (comma separated), CAT_TUNE_MODES (cat,vanilla), CAT_TUNE_FP (per side),
# CAT_TUNE_MIX (line: 1 capital, 2 cruisers, destroyers and frigates to CAT_TUNE_DP deployment points, default 160;
# patrol: the earlier small-ship patrols at CAT_TUNE_FP), CAT_TUNE_SECONDS (cap per round, game seconds), CAT_TUNE_SLICES (games sharing the seeds: groups
# tunebattle,tunebattle2,... with --shards), CAT_TUNE_SPEED (combat time multiplier, default 3; the engine steps
# speed/fps game seconds per frame, so it needs "fps":180 and "vsync":false in starsector-core/data/config/settings.json
# to keep normal 1/60 s frames: the run logs the frame and warns otherwise; the report only compares rounds of the
# same speed); CAT_TUNE_SET: extra -D settings for CAT's tunables, space separated
# (e.g. CAT_TUNE_SET="-Dcat.tune.horizon=8 -Dcat.tune.reactionTime=0.5")
# CAT_THREADS: CAT's predictor worker threads (default: CPU threads - 2). The tuning groups default to 4, since 6-8
# games share the machine's 16 threads (user, 2026-11-16); CAT_THREADS= with a number overrides it
java_args() {
    local threads=${CAT_THREADS:-}
    [[ -z $threads && $GROUP == *tune* ]] && threads=4
    [[ -n $threads ]] && printf '%s
' "-Dcat.threads=$threads"
    printf '%s\n' "-Dcat.battle.fleets=${CAT_BATTLE_FLEETS:-1}" "-Dcat.battle.fp=${CAT_BATTLE_FP:-60}" \
        "-Dcat.trace=${CAT_TRACE:-true}" "-Dcat.pd=${CAT_PD:-true}" "-Dcat.flight=${CAT_FLIGHT:-true}" \
        "-Dcat.tune.seeds=${CAT_TUNE_SEEDS:-1,2,3}" "-Dcat.tune.modes=${CAT_TUNE_MODES:-cat,vanilla}" \
        "-Dcat.tune.fp=${CAT_TUNE_FP:-60}" "-Dcat.tune.seconds=${CAT_TUNE_SECONDS:-240}" \
        "-Dcat.tune.slices=${CAT_TUNE_SLICES:-1}" "-Dcat.tune.speed=${CAT_TUNE_SPEED:-3}" \
        "-Dcat.tune.mix=${CAT_TUNE_MIX:-line}" "-Dcat.tune.dp=${CAT_TUNE_DP:-160}" "-Dcat.tune.mirror=${CAT_TUNE_MIRROR:-true}"         ${CAT_TUNE_SPAWN:+"-Dcat.tune.spawn=$CAT_TUNE_SPAWN"}
    local s
    for s in ${CAT_TUNE_SET:-}; do printf '%s\n' "$s"; done
}
