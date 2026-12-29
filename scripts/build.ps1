[CmdletBinding()]
param(
    [string[]]$Game,
    [ValidateSet('Quick','Full','Stress')][string]$Mode = 'Quick',
    [switch]$Force,
    [switch]$Offline,
    [switch]$WithTests,
    [switch]$WithGpuTests,
    [switch]$LowPower,
    [string]$Java8Home = $env:NEXUS_JAVA8_HOME,
    [string]$Java17Home = $env:NEXUS_JAVA17_HOME,
    [string]$Java21Home = $env:NEXUS_JAVA21_HOME,
    [string]$RendererPatch = $env:NEXUS_RENDERER_PATCH,
    [string]$Python = $env:NEXUS_BUILD_PYTHON,
    [string]$LocalMaven = $env:NEXUS_LOCAL_MAVEN,
    [string]$GradleUserHome = $env:GRADLE_USER_HOME,
    [string]$GradleExecutable
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
. (Join-Path $PSScriptRoot 'targets.ps1')
$timer = [Diagnostics.Stopwatch]::StartNew()
$Mode = [Globalization.CultureInfo]::InvariantCulture.TextInfo.ToTitleCase($Mode.ToLowerInvariant())
$targets = @(Get-EpochTargets $Game)
$Python = Get-EpochPython $Python
if ($WithTests -or $WithGpuTests) { if ($Mode -eq 'Quick') { $Mode = 'Full' } }
if ($Mode -ne 'Quick' -and ($targets.game -join ',') -ne ((Get-EpochTargets).game -join ',')) {
    throw 'Full 和 Stress 使用完整活跃矩阵。单版本交付请用默认 Quick。'
}
if (-not $LocalMaven) { $LocalMaven = Get-EpochLocalPath $root '.minecraft/libraries' }
$LocalMaven = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($LocalMaven)
$dest = (New-Item -ItemType Directory -Force (Join-Path $root 'build/releases')).FullName
$bridge = Join-Path $root 'build/native/gpu-bridge/package'
$state = Join-Path $PSScriptRoot 'release_state.py'
$selection = @(foreach ($target in $targets) { '--game'; $target.game })
function Get-EpochPlan {
    $plan = & $Python -B -X utf8 $state plan --libraries $LocalMaven @selection
    if ($LASTEXITCODE -ne 0) { throw '无法检查发行包输入' }
    $plan | ConvertFrom-Json
}
$plan = @(Get-EpochPlan)
$pending = @($plan | Where-Object { $Force -or $Mode -ne 'Quick' -or $RendererPatch -or -not $_.cached })
foreach ($item in $plan) {
    if ($item -notin $pending) { Write-Host "[CACHED] $($item.game) verified SHA-256 $($item.sha256)" }
}
function Write-EpochBuildResult([string]$Status, [string]$Detail = '') {
    $event = [ordered]@{
        at = [datetime]::UtcNow.ToString('o')
        mode = $Mode
        selected = @($targets.game)
        planned = @($pending | ForEach-Object { $_.game })
        checked = @(if ($Status -eq 'passed') { $pending | ForEach-Object { $_.game } })
        reused = @($plan | Where-Object { $_.game -notin $pending.game } | ForEach-Object { $_.game })
        status = $Status
        seconds = [Math]::Round($timer.Elapsed.TotalSeconds, 2)
        detail = $Detail
    }
    try { $event | ConvertTo-Json -Compress | Add-Content -LiteralPath (Join-Path $root 'build/validation.jsonl') -Encoding utf8 }
    catch { Write-Warning "验证历史写入失败 $($_.Exception.Message)" }
}
if (-not $pending) { Write-EpochBuildResult 'cached'; return }

function Get-EpochJdk([int]$Major, [string]$Requested) {
    $candidates = if ($Requested) { $Requested } else {
        [Environment]::GetEnvironmentVariable("JAVA$($Major)_HOME")
        $env:JAVA_HOME
        Get-ChildItem -Directory -LiteralPath (Join-Path $HOME '.jdks') -ErrorAction SilentlyContinue |
            Sort-Object Name -Descending | Select-Object -ExpandProperty FullName
        if ($Major -eq 8) {
            Get-ChildItem -Directory -LiteralPath (Get-EpochLocalPath $root 'build/feedback-jdk8') -ErrorAction SilentlyContinue |
                Select-Object -ExpandProperty FullName
        }
    }
    $version = if ($Major -eq 8) { '1\.8' } else { "$Major" }
    foreach ($path in $candidates) {
        if ($path -and (Test-Path -LiteralPath (Join-Path $path 'bin/javac.exe')) -and
            (Test-Path -LiteralPath (Join-Path $path 'bin/java.exe')) -and
            (Test-Path -LiteralPath (Join-Path $path 'release')) -and
            ($Major -ne 17 -or (Test-Path -LiteralPath (Join-Path $path 'include/jni.h'))) -and
            (Select-String -LiteralPath (Join-Path $path 'release') -Pattern ('^JAVA_VERSION="' + $version + '[."]') -Quiet) -and
            ($Major -ne 8 -or (Test-Path -LiteralPath (Join-Path $path 'jre/lib/rt.jar')))) {
            return (Resolve-Path -LiteralPath $path).Path
        }
    }
    throw "请设置 NEXUS_JAVA$($Major)_HOME 指向完整 JDK $Major"
}
$Java17Home = Get-EpochJdk 17 $Java17Home
if ($targets | Where-Object { $_.java -eq 8 -and $_.game -in $pending.game }) { $Java8Home = Get-EpochJdk 8 $Java8Home }
if ('1.21.1' -in $pending.game) { $Java21Home = Get-EpochJdk 21 $Java21Home }
if (-not $GradleUserHome) {
    $candidate = Get-EpochLocalPath $root 'build/gradle-home'
    $GradleUserHome = if (Test-Path -LiteralPath "$candidate/caches") { $candidate } else { Join-Path $HOME '.gradle' }
}
$lowPowerEnabled = $LowPower -or ($env:NEXUS_LOW_POWER -eq '1') -or (Test-Path -LiteralPath (Join-Path $root 'build/.low-power'))
if ($lowPowerEnabled) {
    $current = [System.Diagnostics.Process]::GetCurrentProcess()
    try { $current.PriorityClass = [System.Diagnostics.ProcessPriorityClass]::Idle } catch {}
    $cores = [Environment]::ProcessorCount
    if ($cores -ge 8) {
        $useCores = [Math]::Min(4, [Math]::Max(2, [int]($cores / 4)))
        $mask = ([int64]1 -shl $useCores) - 1
        $mask = $mask -shl ($cores - $useCores)
        try { $current.ProcessorAffinity = [IntPtr]$mask } catch {}
    }
}
if (-not $GradleExecutable) {
    if ($Offline) {
        $wrapperHome = if ($GradleUserHome) { $GradleUserHome } else { Join-Path $env:USERPROFILE '.gradle' }
        $GradleExecutable = Get-ChildItem -LiteralPath (Join-Path $wrapperHome 'wrapper/dists/gradle-8.14.3-bin') -Recurse -File -Filter 'gradle.bat' |
            Select-Object -First 1 -ExpandProperty FullName
        if (-not $GradleExecutable) { throw '离线构建需要 Gradle 8.14.3 Wrapper 缓存或 -GradleExecutable' }
    } else { $GradleExecutable = Join-Path $root 'gradlew.bat' }
}

$previousJavaHome = $env:JAVA_HOME
$previousJdk8 = $env:NEXUS_JAVA8_HOME
$previousJdk17 = $env:NEXUS_JAVA17_HOME
$previousJdk21 = $env:NEXUS_JAVA21_HOME
$previousGradle = $env:GRADLE_USER_HOME
$previousGradleOpts = $env:GRADLE_OPTS
$previousJavaTool = $env:JAVA_TOOL_OPTIONS
try {
    $env:JAVA_HOME = $Java17Home
    $env:NEXUS_JAVA8_HOME = $Java8Home
    $env:NEXUS_JAVA17_HOME = $Java17Home
    $env:NEXUS_JAVA21_HOME = $Java21Home
    if ($GradleUserHome) { $env:GRADLE_USER_HOME = $GradleUserHome }
    if ($lowPowerEnabled) {
        $limitFlags = '-XX:ActiveProcessorCount=2 -XX:ParallelGCThreads=2 -XX:ConcGCThreads=1 -XX:CICompilerCount=2'
        $env:GRADLE_OPTS = ($env:GRADLE_OPTS, $limitFlags -join ' ').Trim()
        $env:JAVA_TOOL_OPTIONS = ($env:JAVA_TOOL_OPTIONS, $limitFlags -join ' ').Trim()
    }
    # A failed rerun invalidates its old verification, even if Gradle leaves the JAR unchanged.
    foreach ($item in $pending) {
        $receipt = Join-Path $dest ([IO.Path]::ChangeExtension($item.jar, 'verified.json'))
        if (Test-Path -LiteralPath $receipt) { Remove-Item -LiteralPath $receipt }
    }
    & (Join-Path $PSScriptRoot 'build_gpu_bridge.ps1') -Java17Home $Java17Home -Python $Python
    $current = @(Get-EpochPlan)
    if ($pending.Count -lt $plan.Count -and ($current | Where-Object { $_.game -notin $pending.game -and -not $_.cached })) {
        throw '复用的目标输入已变化，请重新构建'
    }
    $pending = @($current | Where-Object { $_.game -in $pending.game })
    $workers = if ($lowPowerEnabled) { 1 } else { 2 }
    $argsGradle = @('assemble', '--daemon', '--console=plain', "--max-workers=$workers",
        '-Dorg.gradle.daemon.idletimeout=1200000', "-PnexusLocalMaven=$LocalMaven", "-PnexusGpuBridgeDir=$bridge")
    if ($lowPowerEnabled) { $argsGradle += '-Dorg.gradle.parallel=false' }
    if ($Offline) { $argsGradle += @('--offline', '-Dnet.minecraftforge.gradle.check.certs=false') }
    $terrain = Join-Path $root 'build/terrain-audit'
    if ($Mode -eq 'Quick') { $argsGradle += 'nexusQuick' }
    else { $argsGradle += @('nexusAudit', "-PnexusTerrainSamples=$terrain") }
    if ($Mode -eq 'Stress') { $argsGradle += '-PnexusStress=true' }
    if ($Mode -ne 'Quick' -and (Test-Path -LiteralPath $terrain)) {
        foreach ($adapter in $targets) {
            foreach ($file in Get-ChildItem -File -LiteralPath $terrain -Filter "$($adapter.game).*") {
                if ($file.Name -match '\.(classpath|nbt(\.\w+)?)$') { Remove-Item -LiteralPath $file.FullName }
            }
        }
    }
    $seal = @()
    foreach ($item in $pending) {
        $adapter = $targets | Where-Object game -eq $item.game
        $module = $adapter.module
        $env:JAVA_HOME = if ($adapter.java -eq 21) { $Java21Home } else { $Java17Home }
        $options = @("-PnexusSource=$($item.source)", "-PnexusRevision=$($item.revision)")
        if ($adapter.java -eq 21) {
            if ($item.sable) { $options += "-PnexusSable=$($item.sable)" }
            else { Write-Host '[SKIP] Optional Sable API audit (no installed Sable)' }
            if ($item.runtime) { $options += "-PnexusNeoRuntime=$($item.runtime -join [IO.Path]::PathSeparator)" }
            else { Write-Host '[SKIP] Installed NeoForge hooks (no local descriptor). Checking development runtime.' }
        }
        if ($adapter.java -eq 8 -and $RendererPatch) {
            $options += "-PnexusRendererPatch=$((Resolve-Path -LiteralPath $RendererPatch).Path)"
        }
        Write-Host "[$Mode] $module $($item.source)"
        & $GradleExecutable -p (Join-Path $root $module) @argsGradle @options
        if ($LASTEXITCODE -ne 0) { throw "$module Gradle 退出码 $LASTEXITCODE" }
        $file = Join-Path $dest $item.jar
        Copy-Item -LiteralPath (Join-Path $root "$module/build/libs/$($item.jar)") -Destination $file -Force
        $sha = (Get-FileHash -LiteralPath $file -Algorithm SHA256).Hash.ToLowerInvariant()
        $seal += @('--game', $item.game, '--checked', "$($item.game):$($item.inputs):$sha")
    }
    $env:JAVA_HOME = $Java17Home
    & (Join-Path $PSScriptRoot 'audit_jars.ps1') -Directory $dest -BridgeDirectory $bridge -Python $Python -Game $pending.game
    if ('1.12.2' -in $pending.game) {
        & $Python -B -X utf8 (Join-Path $PSScriptRoot 'audit_legacy_loaders.py') --releases $dest --libraries $LocalMaven --gradle-home $GradleUserHome
        if ($LASTEXITCODE -ne 0) { throw '1.12.2 Forge 运行环境接口审计失败' }
    }
    if ($Mode -ne 'Quick') {
        & (Join-Path $PSScriptRoot 'regression.ps1') -Mode $Mode -Java8Home $Java8Home -Java17Home $Java17Home -Java21Home $Java21Home -LocalMaven $LocalMaven -Python $Python
    }
    & $Python -B -X utf8 $state seal --mode $Mode --libraries $LocalMaven @seal
    if ($LASTEXITCODE -ne 0) { throw '验证期间输入或产物发生变化，禁止安装' }
    @($plan | ForEach-Object {
        $hash = (Get-FileHash -LiteralPath (Join-Path $dest $_.jar) -Algorithm SHA256).Hash.ToLowerInvariant()
        "$hash  $($_.jar)"
    }) | Set-Content -LiteralPath (Join-Path $dest 'SHA256SUMS') -Encoding ascii
    Write-Host ("[PASS] {0} {1} ({2:n1}s)" -f $Mode, ($pending.game -join ', '), $timer.Elapsed.TotalSeconds)
    Write-EpochBuildResult 'passed'
} catch {
    Write-EpochBuildResult 'failed' $_.Exception.Message
    throw
} finally {
    $env:JAVA_HOME = $previousJavaHome
    $env:NEXUS_JAVA8_HOME = $previousJdk8
    $env:NEXUS_JAVA17_HOME = $previousJdk17
    $env:NEXUS_JAVA21_HOME = $previousJdk21
    $env:GRADLE_USER_HOME = $previousGradle
    $env:GRADLE_OPTS = $previousGradleOpts
    $env:JAVA_TOOL_OPTIONS = $previousJavaTool
}
