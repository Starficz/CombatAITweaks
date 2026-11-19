# Finds the build tools on any machine, for native-smoke/live/build-jar.ps1 and test/run-unit-tests.ps1 (dot-source
# it: `. tools\toolchain.ps1`). Nothing here holds a path of one machine.
#   Find-Mod ID              the mods-folder entry whose mod_info.json has this id, highest version first (as the
#                            smoke runner's find-mod.sh picks); $Mods must be set
#   Find-JdkBin              a JDK bin folder with jar.exe: JAVA_HOME, Program Files\Java\jdk-17, other jdk-*, javac
#   Find-KotlinHome          CAT_KOTLIN_HOME, else the newest kotlinc 2.3+ IntelliJ has (bundled, or the
#                            kotlin-dist-for-ide it downloads for a project's compiler version)
#   Invoke-Kotlinc JAVA HOME ARGFILE   runs K2JVMCompiler with an @argfile; returns its exit code

function Find-Mod([string]$id) {
    $found = foreach ($d in Get-ChildItem -LiteralPath $Mods -Directory) {
        $info = Join-Path $d.FullName 'mod_info.json'
        if (-not (Test-Path -LiteralPath $info)) { continue }
        $text = Get-Content -LiteralPath $info -Raw
        if ($text -notmatch '"id"\s*:\s*"([^"]+)"' -or $Matches[1] -ne $id) { continue }
        $v = if ($text -match '"version"\s*:\s*"([0-9][^"]*)"') { $Matches[1] }
             elseif ($text -match '"major"\s*:\s*"?(\d+)[\s\S]*?"minor"\s*:\s*"?(\d+)[\s\S]*?"patch"\s*:\s*"?(\d+)') {
                 "$($Matches[1]).$($Matches[2]).$($Matches[3])" } else { '0' }
        # numeric part only ("1.0.0-alpha.2" -> 1.0.0); [version] needs at least major.minor
        $num = if ($v -match '^(\d+(?:\.\d+){0,3})') { $Matches[1] } else { '0' }
        if ($num -notmatch '\.') { $num += '.0' }
        [pscustomobject]@{ Dir = $d.FullName; Version = [version]$num }
    }
    $best = $found | Sort-Object Version -Descending | Select-Object -First 1
    if (-not $best) { throw "No mod with id $id in $Mods" }
    $best.Dir
}

function Find-JdkBin {
    # javac on PATH is often Oracle's javapath shim, which has no jar.exe, so every candidate is checked the same way
    $javac = Get-Command javac -ErrorAction SilentlyContinue
    $bins = @()
    if ($env:JAVA_HOME) { $bins += Join-Path $env:JAVA_HOME 'bin' }
    $bins += 'C:\Program Files\Java\jdk-17\bin'
    $bins += Get-ChildItem 'C:\Program Files\Java' -Directory -Filter 'jdk-*' -ErrorAction SilentlyContinue |
        Sort-Object Name | ForEach-Object { Join-Path $_.FullName 'bin' }
    if ($javac) { $bins += Split-Path -Parent $javac.Source }
    $bin = $bins | Where-Object { Test-Path -LiteralPath (Join-Path $_ 'jar.exe') } | Select-Object -First 1
    if (-not $bin) { throw 'No JDK found (no jar.exe): pass -JdkBin' }
    $bin
}

# kotlinc's version: build.txt ("2.4.21-release-..."), else the kotlin-dist-for-ide folder name ("2.4.21")
function Get-KotlinVersion([string]$home_) {
    $b = Join-Path $home_ 'build.txt'
    $s = if (Test-Path -LiteralPath $b) { (Get-Content -LiteralPath $b -Raw).Trim() } else { Split-Path -Leaf $home_ }
    if ($s -match '^(\d+)\.(\d+)\.(\d+)') { [version]"$($Matches[1]).$($Matches[2]).$($Matches[3])" } else { [version]'0.0' }
}

function Find-KotlinHome {
    if ($env:CAT_KOTLIN_HOME) { return $env:CAT_KOTLIN_HOME }
    $candidates = @(Get-Item -Path "$env:LOCALAPPDATA\Programs\IntelliJ IDEA*\plugins\Kotlin\kotlinc",
        "$env:LOCALAPPDATA\JetBrains\*\kotlin-dist-for-ide\*" -ErrorAction SilentlyContinue) |
        Where-Object { Test-Path -LiteralPath (Join-Path $_.FullName 'lib\kotlin-compiler.jar') } |
        ForEach-Object { [pscustomobject]@{ Dir = $_.FullName; Version = Get-KotlinVersion $_.FullName } } |
        Sort-Object Version -Descending
    $home_ = ($candidates | Select-Object -First 1).Dir
    if (-not $home_) { throw 'No kotlinc found: pass -KotlinHome or set CAT_KOTLIN_HOME' }
    $home_
}

function Assert-Kotlin23([string]$home_) {
    $kv = Get-KotlinVersion $home_
    if ($kv -lt [version]'2.3') {
        throw "kotlinc $kv at $home_ is too old: LazyLib 3.1 and StarUILib need 2.3+ (Kotlin 2.4 metadata)"
    }
    $kv
}

function Invoke-Kotlinc([string]$java, [string]$home_, [string]$argFile, [string]$heap = '2g') {
    $lib = Join-Path $home_ 'lib'
    $preloader = Join-Path $lib 'kotlin-preloader.jar'
    if (Test-Path -LiteralPath $preloader) {
        # a full kotlinc distribution (IntelliJ's bundled one)
        & $java "-Xmx$heap" "-Dkotlin.home=$home_" -cp $preloader org.jetbrains.kotlin.preloading.Preloader `
            -cp (Join-Path $lib 'kotlin-compiler.jar') org.jetbrains.kotlin.cli.jvm.K2JVMCompiler "@$argFile" | Out-Host
    } else {
        # kotlin-dist-for-ide has no preloader: run the compiler with its runtime jars, without the scripting plugin
        # (its jars there are built for the IDE and fail to load in the command-line compiler)
        $cp = @('kotlin-compiler.jar', 'kotlin-stdlib.jar', 'kotlin-reflect.jar', 'kotlinx-coroutines-core-jvm.jar',
            'trove4j.jar', 'annotations-13.0.jar', 'kotlin-script-runtime.jar', 'kotlin-daemon.jar') |
            ForEach-Object { Join-Path $lib $_ } | Where-Object { Test-Path -LiteralPath $_ }
        & $java "-Xmx$heap" "-Dkotlin.home=$home_" -cp ($cp -join ';') org.jetbrains.kotlin.cli.jvm.K2JVMCompiler `
            -Xdisable-default-scripting-plugin "@$argFile" | Out-Host
    }
    # the compiler's output went to the host above, so this exit code is the function's only output
    $LASTEXITCODE
}
