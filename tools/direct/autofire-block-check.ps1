# Offline check of the executor's autofire block (tools/direct/AutofireBlockCheck.kt) against the game's own classes.
# Compiles src/ and the check against the game jars (as native-smoke/live/build-jar.ps1), then runs it. No game starts.
# Usage: pwsh -NoProfile -File tools/direct/autofire-block-check.ps1 [-OutDir <dir>]
param([string]$OutDir = "$env:TEMP\cat-autofire-check")
$ErrorActionPreference = 'Stop'
$Project = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$Mods = if ($env:CAT_MODS) { $env:CAT_MODS } else { Split-Path -Parent $Project }
$Core = Join-Path (Split-Path -Parent $Mods) 'starsector-core'
. (Join-Path $Project 'tools\toolchain.ps1')
$LazyLibDir = Find-Mod 'lw_lazylib'; $PatchLibDir = Find-Mod 'patchlib'
$StarUIJar = Join-Path (Find-Mod 'staruilib') 'jars\StarUILib.jar'
$JdkBin = Find-JdkBin; $KotlinHome = Find-KotlinHome; [void](Assert-Kotlin23 $KotlinHome)
$Java = Join-Path $JdkBin 'java.exe'
$GameJars = @('starfarer.api.jar', 'starfarer_obf.jar', 'fs.common_obf.jar', 'fs.sound_obf.jar', 'lwjgl.jar', 'lwjgl_util.jar',
    'log4j-1.2.9.jar', 'json.jar', 'xstream-1.4.10.jar') | ForEach-Object { Join-Path $Core $_ }
$LibJars = @("$LazyLibDir\jars\LazyLib.jar", "$LazyLibDir\jars\LazyLib-Kotlin.jar",
    "$LazyLibDir\jars\internal\Kotlin-Runtime.jar", $StarUIJar, "$PatchLibDir\jars\PatchLibAPI.jar")
if (Test-Path -LiteralPath $OutDir) { Remove-Item -LiteralPath $OutDir -Recurse -Force }
New-Item -ItemType Directory -Force -Path "$OutDir\classes" | Out-Null
$sources = @(Get-ChildItem -LiteralPath (Join-Path $Project 'src') -Recurse -Filter *.kt -File | ForEach-Object { $_.FullName }) +
    (Join-Path $PSScriptRoot 'AutofireBlockCheck.kt')
$argFile = Join-Path $OutDir 'kotlinc.args'
$cp = ($GameJars + $LibJars) -join ';'
$ktArgs = @('-no-stdlib', '-no-reflect', '-jvm-target', '17', '-api-version', '2.1', '-language-version', '2.2',
    '-module-name', 'Combat AI Tweaks', '-cp', $cp, '-d', "$OutDir\classes") + $sources
($ktArgs | ForEach-Object { '"' + ($_ -replace '\\', '/') + '"' }) | Set-Content -Encoding ASCII -LiteralPath $argFile
if (Invoke-Kotlinc $Java $KotlinHome $argFile) { throw 'kotlinc failed' }
# the game's own JRE with its verification flags (vmparams): the obfuscated classes carry names a verifying JVM refuses
$GameJava = Join-Path (Join-Path (Split-Path -Parent $Core) 'jre') 'bin/java.exe'
& $GameJava -noverify -XX:+UnlockDiagnosticVMOptions -XX:-BytecodeVerificationLocal -XX:-BytecodeVerificationRemote --add-opens java.base/java.lang=ALL-UNNAMED `
    --add-opens java.base/jdk.internal.misc=ALL-UNNAMED -cp "$OutDir\classes;$cp" org.starficz.combataitweaks.direct.AutofireBlockCheckKt
exit $LASTEXITCODE
