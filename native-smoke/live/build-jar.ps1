# Builds Combat AI Tweaks with a Kotlin 2.3+ compiler into $OutJar (does not touch the mod's jars/ folder).
# Works on any machine (tools/toolchain.ps1 finds kotlinc, the JDK and the mods by id): the project is this script's
# ../.., the game its parent's parent. project.sh's stage_mod passes the dependency folders the smoke runner will load
# (find-mod.sh: highest version of each id) and the JDK from the smoke setup.
param(
    [Parameter(Mandatory)][string]$OutJar,
    [string]$StarUIJar = '',
    [string]$LazyLibDir = '',
    [string]$PatchLibDir = '',
    [string]$JdkBin = '',
    [string]$KotlinHome = ''
)
$ErrorActionPreference = 'Stop'
$Project = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
# CAT_MODS: the game's mods folder when the project isn't in it (a git worktree)
$Mods = if ($env:CAT_MODS) { $env:CAT_MODS } else { Split-Path -Parent $Project }
$Core = Join-Path (Split-Path -Parent $Mods) 'starsector-core'
. (Join-Path $Project 'tools\toolchain.ps1')

if (-not $LazyLibDir) { $LazyLibDir = Find-Mod 'lw_lazylib' }
if (-not $PatchLibDir) { $PatchLibDir = Find-Mod 'patchlib' }
if (-not $StarUIJar) { $StarUIJar = Join-Path (Find-Mod 'staruilib') 'jars\StarUILib.jar' }
if (-not $JdkBin) { $JdkBin = Find-JdkBin }
if (-not $KotlinHome) { $KotlinHome = Find-KotlinHome }
$kv = Assert-Kotlin23 $KotlinHome

$Java = Join-Path $JdkBin 'java.exe'
$JarExe = Join-Path $JdkBin 'jar.exe'

$GameJars = @('starfarer.api.jar', 'starfarer_obf.jar', 'fs.common_obf.jar', 'fs.sound_obf.jar', 'lwjgl.jar', 'lwjgl_util.jar',
    'log4j-1.2.9.jar', 'json.jar', 'xstream-1.4.10.jar') | ForEach-Object { Join-Path $Core $_ }
$LibJars = @("$LazyLibDir\jars\LazyLib.jar", "$LazyLibDir\jars\LazyLib-Kotlin.jar",
    "$LazyLibDir\jars\internal\Kotlin-Runtime.jar", $StarUIJar, "$PatchLibDir\jars\PatchLibAPI.jar")
foreach ($f in $GameJars + $LibJars + @($Java, $JarExe)) { if (-not (Test-Path -LiteralPath $f)) { throw "Missing: $f" } }

$OutJar = [IO.Path]::GetFullPath($OutJar)
$Work = Join-Path (Split-Path -Parent $OutJar) 'cat-build'
if (Test-Path -LiteralPath $Work) { Remove-Item -LiteralPath $Work -Recurse -Force }
New-Item -ItemType Directory -Force -Path "$Work\classes" | Out-Null

$sources = Get-ChildItem -LiteralPath (Join-Path $Project 'src') -Recurse -Filter *.kt -File | ForEach-Object { $_.FullName }
$argFile = Join-Path $Work 'kotlinc.args'
$ktArgs = @('-no-stdlib', '-no-reflect', '-jvm-target', '17', '-api-version', '2.1', '-language-version', '2.2',
    '-module-name', 'Combat AI Tweaks', '-cp', (($GameJars + $LibJars) -join ';'), '-d', "$Work\classes") + $sources
($ktArgs | ForEach-Object { '"' + ($_ -replace '\\', '/') + '"' }) | Set-Content -Encoding ASCII -LiteralPath $argFile
Write-Host "kotlinc $kv ($KotlinHome): Combat AI Tweaks, $($sources.Count) files"
Write-Host "against $LazyLibDir, $PatchLibDir, $StarUIJar; JDK $JdkBin"
if (Invoke-Kotlinc $Java $KotlinHome $argFile) { throw 'kotlinc failed' }
if (Test-Path -LiteralPath $OutJar) { Remove-Item -LiteralPath $OutJar -Force }
& $JarExe --create --file $OutJar -C "$Work\classes" .
if ($LASTEXITCODE) { throw 'jar failed' }
Write-Host "built $OutJar"
