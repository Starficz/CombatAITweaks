# The detached runner (docs/vanilla-sim-plan.md): compiles the pure sim package with tools/replay/*.kt, then replays
# the forecast snapshots in the given trace folders and scores each model against what happened.
#
# Usage: powershell -NoProfile -ExecutionPolicy Bypass -File tools\replay.ps1 <trace folder> [<trace folder> ...]
#        (-NoBuild to reuse the last build; -BuildOnly to compile and stop: the build folder then holds java.txt and
#        stdlib.txt, the java and the Kotlin stdlib to run it with, as tools/golden/golden.py does)
[CmdletBinding(PositionalBinding = $false)]
param(
    [switch]$NoBuild,
    [switch]$BuildOnly,
    [string]$OutDir = "$env:TEMP\cat-replay",
    [Parameter(ValueFromRemainingArguments = $true)][string[]]$Folders
)
$ErrorActionPreference = 'Stop'
# the build wipes OutDir: never let it be anything but a previous build (a trace folder was once taken for it)
if ((Test-Path -LiteralPath $OutDir) -and -not (Test-Path -LiteralPath (Join-Path $OutDir 'kotlinc.args')) -and
        (Get-ChildItem -LiteralPath $OutDir -Force | Select-Object -First 1)) {
    throw "OutDir $OutDir is not empty and not a replay build; refusing to wipe it"
}
$Project = Split-Path -Parent $PSScriptRoot
# CAT_MODS: the game's mods folder when the project isn't in it (a git worktree)
$Mods = if ($env:CAT_MODS) { $env:CAT_MODS } else { Split-Path -Parent $Project }
. (Join-Path $Project 'tools\toolchain.ps1')
$JdkBin = Find-JdkBin
$KotlinHome = Find-KotlinHome
[void](Assert-Kotlin23 $KotlinHome)
$Stdlib = Join-Path (Find-Mod 'lw_lazylib') 'jars\internal\Kotlin-Runtime.jar'
$Java = Join-Path $JdkBin 'java.exe'

if (-not $NoBuild) {
    if (Test-Path -LiteralPath $OutDir) { Remove-Item -LiteralPath $OutDir -Recurse -Force }
    New-Item -ItemType Directory -Force -Path "$OutDir\classes" | Out-Null
    # the pure code (sim packages, config, the planner's logic in plan), the snapshot codec (tools/codec: not shipped)
    # and the runner
    $sources = @((Join-Path $Project 'src\org\starficz\combataitweaks\sim'), (Join-Path $Project 'src\org\starficz\combataitweaks\config'),
        (Join-Path $Project 'src\org\starficz\combataitweaks\plan'), (Join-Path $Project 'src\org\starficz\combataitweaks\plan2'), (Join-Path $Project 'tools\codec'), (Join-Path $Project 'tools\oracle'), (Join-Path $Project 'tools\replay')) |
        ForEach-Object { Get-ChildItem -LiteralPath $_ -Recurse -Filter *.kt -File } | ForEach-Object { $_.FullName }
    $argFile = Join-Path $OutDir 'kotlinc.args'
    $ktArgs = @('-no-stdlib', '-no-reflect', '-jvm-target', '17', '-api-version', '2.1', '-language-version', '2.2',
        '-cp', $Stdlib, '-d', "$OutDir\classes") + $sources
    ($ktArgs | ForEach-Object { '"' + ($_ -replace '\\', '/') + '"' }) | Set-Content -Encoding ASCII -LiteralPath $argFile
    Write-Host "kotlinc sim + replay ($($sources.Count) files)"
    if (Invoke-Kotlinc $Java $KotlinHome $argFile '1g') { throw 'kotlinc failed' }
    $Java | Set-Content -Encoding ASCII -LiteralPath (Join-Path $OutDir 'java.txt')
    $Stdlib | Set-Content -Encoding ASCII -LiteralPath (Join-Path $OutDir 'stdlib.txt')
}
if ($BuildOnly) { exit 0 }
& $Java -Xmx4g --add-opens java.base/java.util=ALL-UNNAMED -cp "$OutDir\classes;$Stdlib" org.starficz.combataitweaks.replay.ReplayKt @Folders
exit $LASTEXITCODE
