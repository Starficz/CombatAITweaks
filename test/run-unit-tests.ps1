# Unit tests for the pure `sim` package (and the v3 planner logic in it), outside the game.
# Compiles src/.../sim with ONLY the Kotlin stdlib on the classpath (so any Global/Misc/API use in sim fails to
# compile), plus the tests in test/, then runs them. Exit code 0 = all passed.
# Works on any machine: tools/toolchain.ps1 finds the JDK, a Kotlin 2.3+ kotlinc and LazyLib (whose Kotlin runtime the
# game uses); the parameters override them.
#
# Usage: powershell -NoProfile -ExecutionPolicy Bypass -File test\run-unit-tests.ps1 [-OutDir <dir>]
param(
    [string]$OutDir = "$env:TEMP\cat-unit-tests",
    [string]$JdkBin = '',
    [string]$KotlinHome = ''
)
$ErrorActionPreference = 'Stop'
$Project = Split-Path -Parent $PSScriptRoot
# CAT_MODS: the game's mods folder when the project isn't in it (a git worktree)
$Mods = if ($env:CAT_MODS) { $env:CAT_MODS } else { Split-Path -Parent $Project }
. (Join-Path $Project 'tools\toolchain.ps1')
if (-not $JdkBin) { $JdkBin = Find-JdkBin }
if (-not $KotlinHome) { $KotlinHome = Find-KotlinHome }
[void](Assert-Kotlin23 $KotlinHome)
$Stdlib = Join-Path (Find-Mod 'lw_lazylib') 'jars\internal\Kotlin-Runtime.jar'   # the Kotlin runtime the game uses
$Java = Join-Path $JdkBin 'java.exe'
foreach ($f in $Java, $Stdlib, (Join-Path $KotlinHome 'lib\kotlin-compiler.jar')) {
    if (-not (Test-Path -LiteralPath $f)) { throw "Missing prerequisite: $f" }
}

if (Test-Path -LiteralPath $OutDir) { Remove-Item -LiteralPath $OutDir -Recurse -Force }
New-Item -ItemType Directory -Force -Path "$OutDir\classes" | Out-Null

# pure code: the sim packages, the config and the planner's logic (plan), and the snapshot codec (tools/codec, not shipped)
$sources = @((Join-Path $Project 'src\org\starficz\combataitweaks\sim'),
    (Join-Path $Project 'src\org\starficz\combataitweaks\config'),
    (Join-Path $Project 'src\org\starficz\combataitweaks\plan'),
    (Join-Path $Project 'src\org\starficz\combataitweaks\plan2'),
    (Join-Path $Project 'tools\codec'),
    # the sim fork (offline: reflection)
    (Join-Path $Project 'tools\oracle'),
    (Join-Path $Project 'test')) | ForEach-Object {
    Get-ChildItem -LiteralPath $_ -Recurse -Filter *.kt -File } | ForEach-Object { $_.FullName }
$argFile = Join-Path $OutDir 'kotlinc.args'
$ktArgs = @('-no-stdlib', '-no-reflect', '-jvm-target', '17', '-api-version', '2.1', '-language-version', '2.2',
    '-cp', $Stdlib, '-d', "$OutDir\classes") + $sources
($ktArgs | ForEach-Object { '"' + ($_ -replace '\\', '/') + '"' }) | Set-Content -Encoding ASCII -LiteralPath $argFile
Write-Host "kotlinc sim + tests ($($sources.Count) files)"
if (Invoke-Kotlinc $Java $KotlinHome $argFile '1g') { throw 'kotlinc failed' }

# --add-opens: the sim fork's deep copy reads java.util's fields (tools/oracle/DeepCopy.kt)
& $Java --add-opens java.base/java.util=ALL-UNNAMED -cp "$OutDir\classes;$Stdlib" org.starficz.combataitweaks.sim.SimTestsKt
$testsExit = $LASTEXITCODE
# every CAT behaviour value in sim/Tuning.kt, none as a constant in the decision code (docs/v3.5-refactor-plan.md 4.4b)
python (Join-Path $Project 'tools\check_constants.py')
$constantsExit = $LASTEXITCODE
# no method of the pure code over the JIT's huge-method limit (docs/v3.5-refactor-plan.md section 3)
python (Join-Path $Project 'tools\check_method_sizes.py') "$OutDir\classes"
if ($testsExit -ne 0) { exit $testsExit }
if ($constantsExit -ne 0) { exit $constantsExit }
exit $LASTEXITCODE
