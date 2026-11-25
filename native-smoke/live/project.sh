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
    bash "$LIVE_SCRIPTS/stage-mod.sh" "$PROJECT" "$STAGE" "$out" || return 1
    stage_devtools "${args[@]:2}"
}

# The local CAT dev mod (cat_devtools: the battle trace, the flight recorder, the tuning harness's hooks, the dev-only
# snapshot fields), never published: its source is .devtools/catdev of the main checkout (excluded from git), or
# CAT_DEVTOOLS. Built against the CAT jar just staged, staged next to it in $STAGE.devtools and enabled through DEPS
# (stage_mod runs in the runner's shell), so a test game loads both while the mod folder itself never holds it.
devtools_dir() {
    local d
    for d in "${CAT_DEVTOOLS:-}" "$PROJECT/.devtools/catdev" \
        "$(git -C "$PROJECT" rev-parse --path-format=absolute --git-common-dir 2>/dev/null)/../.devtools/catdev"; do
        [ -n "$d" ] && [ -f "$d/mod_info.json" ] && { (cd -- "$d" && pwd); return 0; }
    done
    return 1
}
stage_devtools() {
    local src dstage out key cache
    src=$(devtools_dir) || { echo "no CAT dev mod (.devtools/catdev or CAT_DEVTOOLS): the trace, the flight recorder and the tuning harness need it" >&2; return 1; }
    dstage="$STAGE.devtools"; out="$STAGE.build/CatDevTools.jar"
    key=$( { printf '%s\n' "$@"; sha1sum "$STAGE.build/CombatAITweaks.jar" | cut -c1-40
        find "$src" "$PROJECT/tools/codec" -name '*.kt' -printf '%p %s %T@\n' | sort; } | sha1sum | cut -c1-16)
    cache="$(dirname -- "$LIVE")/cat-jar-cache/dev"
    mkdir -p -- "$cache"
    if [ -f "$cache/$key.jar" ]; then
        cp -- "$cache/$key.jar" "$out" || return 1
        echo "reused the dev mod jar built from these sources ($key)"
    else
        powershell.exe -NoProfile -ExecutionPolicy Bypass -File "$(cygpath -w "$src/build-jar.ps1")" -OutJar "$(cygpath -w "$out")" \
            -CatJar "$(cygpath -w "$STAGE.build/CombatAITweaks.jar")" -Project "$(cygpath -w "$PROJECT")" "$@" || return 1
        rm -f -- "$cache"/*.jar
        cp -- "$out" "$cache/$key.jar"
    fi
    rm -rf -- "$dstage"
    mkdir -p -- "$dstage/jars"
    cp -- "$src/mod_info.json" "$dstage/"
    cp -- "$out" "$dstage/jars/CatDevTools.jar"
    DEPS+=("$dstage")
    echo "staged the dev mod $src in $dstage"
    stage_decisionlog "$(dirname -- "$src")/decisionlog" "$@"
}

# The local PatchLib decision logger (cat_decisionlog, .devtools/decisionlog next to catdev; never published), built
# against the CAT and dev mod jars just staged and staged next to them in $STAGE.decisionlog, with PatchLib enabled
# explicitly (CAT names it too). Inert unless the game gets -Dcat.decisionlog=true (CAT_DECISIONLOG=true, java_args).
stage_decisionlog() {
    local src=$1 dstage out key cache
    shift
    [ -f "$src/mod_info.json" ] || { echo "no decision logger in $src: not staged"; return 0; }
    dstage="$STAGE.decisionlog"; out="$STAGE.build/CatDecisionLog.jar"
    key=$( { printf '%s\n' "$@"; sha1sum "$STAGE.build/CombatAITweaks.jar" "$STAGE.build/CatDevTools.jar" | cut -c1-40
        find "$src/src" \( -name '*.kt' -o -name '*.java' \) -printf '%p %s %T@\n' | sort; } | sha1sum | cut -c1-16)
    cache="$(dirname -- "$LIVE")/cat-jar-cache/decisionlog"
    mkdir -p -- "$cache"
    if [ -f "$cache/$key.jar" ]; then
        cp -- "$cache/$key.jar" "$out" || return 1
        echo "reused the decision logger jar built from these sources ($key)"
    else
        powershell.exe -NoProfile -ExecutionPolicy Bypass -File "$(cygpath -w "$src/build-jar.ps1")" -OutJar "$(cygpath -w "$out")" \
            -CatJar "$(cygpath -w "$STAGE.build/CombatAITweaks.jar")" -DevJar "$(cygpath -w "$STAGE.build/CatDevTools.jar")" \
            -Project "$(cygpath -w "$PROJECT")" "$@" || return 1
        rm -f -- "$cache"/*.jar
        cp -- "$out" "$cache/$key.jar"
    fi
    rm -rf -- "$dstage"
    mkdir -p -- "$dstage/jars"
    cp -- "$src/mod_info.json" "$dstage/"
    cp -r -- "$src/data" "$dstage/"
    cp -- "$out" "$dstage/jars/CatDecisionLog.jar"
    DEPS+=(patchlib "$dstage")
    echo "staged the decision logger $src in $dstage (on with CAT_DECISIONLOG=true)"
}

# extra JVM arguments for the game, one per line. LAUNCH is base while the base save is made, checks for the run
# itself; GROUP holds the groups (an older check mod that reads its own property: -Dmymod.check=$GROUP on checks only)
# java_args() {
#     printf '%s\n' "-Dmymod.switch=${SWITCHES:-on}"
# }

# CAT_DECISIONLOG=true turns on the PatchLib decision logger (cat_decisionlog, see stage_decisionlog: dlog_*.jsonl.gz in
# the trace folder); CAT_DECISIONLOG_CATS picks its categories (-Dcat.decisionlog.cats, e.g. "-shot,-feat")
# CAT_TRACE=false turns off the battle trace (saves/common/cat_trace/ in the work folder; the dev mod's, see stage_devtools)
# CAT_FLIGHT=false turns off the flight recorder (the dev mod's too) (the battle summary, saves/common/cat_flight/<tag>_00_stats)
# tunebattle: CAT_TUNE_SEEDS (comma separated), CAT_TUNE_MODES (cat,vanilla), CAT_TUNE_FP (per side),
# CAT_TUNE_MIX (line: 1 capital, 2 cruisers, destroyers and frigates to CAT_TUNE_DP deployment points, default 160;
# patrol: the earlier small-ship patrols at CAT_TUNE_FP), CAT_TUNE_SECONDS (cap per round, game seconds), CAT_TUNE_SLICES (games sharing the seeds: groups
# tunebattle,tunebattle2,... with --shards), CAT_TUNE_SPEED (combat time multiplier, default 3; the engine steps
# speed/fps game seconds per frame, so it needs "fps":180 and "vsync":false in starsector-core/data/config/settings.json
# to keep normal 1/60 s frames: the run logs the frame and warns otherwise; the report only compares rounds of the
# same speed); CAT_TUNE_SET: extra -D settings for CAT's tunables, space separated
# (e.g. CAT_TUNE_SET="-Dcat.tune.horizon=8 -Dcat.tune.reactionTime=0.5")
java_args() {
    printf '%s\n' "-Dcat.trace=${CAT_TRACE:-true}" "-Dcat.flight=${CAT_FLIGHT:-true}" \
        "-Dcat.tune.seeds=${CAT_TUNE_SEEDS:-1,2,3}" "-Dcat.tune.modes=${CAT_TUNE_MODES:-cat,vanilla}" \
        "-Dcat.tune.fp=${CAT_TUNE_FP:-60}" "-Dcat.tune.seconds=${CAT_TUNE_SECONDS:-240}" \
        "-Dcat.tune.slices=${CAT_TUNE_SLICES:-1}" "-Dcat.tune.speed=${CAT_TUNE_SPEED:-3}" \
        "-Dcat.tune.mix=${CAT_TUNE_MIX:-line}" "-Dcat.tune.dp=${CAT_TUNE_DP:-160}" "-Dcat.tune.mirror=${CAT_TUNE_MIRROR:-true}" \
        ${CAT_TUNE_SPAWN:+"-Dcat.tune.spawn=$CAT_TUNE_SPAWN"} "-Dcat.decisionlog=${CAT_DECISIONLOG:-false}" \
        ${CAT_DECISIONLOG_CATS:+"-Dcat.decisionlog.cats=$CAT_DECISIONLOG_CATS"}
    local s
    for s in ${CAT_TUNE_SET:-}; do printf '%s\n' "$s"; done
}
