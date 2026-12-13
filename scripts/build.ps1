[CmdletBinding()]
param(
    [switch]$Offline,
    [switch]$WithTests,
    [switch]$WithGpuTests,
    [switch]$LowPower,
    [string]$Java17Home = $env:NEXUS_JAVA17_HOME,
    [string]$LocalMaven = $env:NEXUS_LOCAL_MAVEN,
    [string]$GradleUserHome = $env:GRADLE_USER_HOME,
    [string]$GradleExecutable
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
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
if (-not $Java17Home) { $Java17Home = $env:JAVA_HOME }
if (-not $Java17Home -or -not (Test-Path -LiteralPath (Join-Path $Java17Home 'bin/javac.exe')) -or
    -not (Select-String -LiteralPath (Join-Path $Java17Home 'release') -Pattern '^JAVA_VERSION="17[."]' -Quiet)) {
    throw '请通过 -Java17Home 或 NEXUS_JAVA17_HOME 指定 Java 17 JDK'
}
if (-not $LocalMaven) { $LocalMaven = Join-Path $root '.minecraft/libraries' }
if (-not $GradleExecutable) {
    if ($Offline) {
        $wrapperHome = if ($GradleUserHome) { $GradleUserHome } else { Join-Path $env:USERPROFILE '.gradle' }
        $GradleExecutable = Get-ChildItem -LiteralPath (Join-Path $wrapperHome 'wrapper/dists/gradle-8.14.3-bin') -Recurse -File -Filter 'gradle.bat' |
            Select-Object -First 1 -ExpandProperty FullName
        if (-not $GradleExecutable) { throw '离线构建需要 Gradle 8.14.3 Wrapper 缓存或 -GradleExecutable' }
    } else { $GradleExecutable = Join-Path $root 'gradlew.bat' }
}

$previousJavaHome = $env:JAVA_HOME
$previousGradle = $env:GRADLE_USER_HOME
$previousGradleOpts = $env:GRADLE_OPTS
$previousJavaTool = $env:JAVA_TOOL_OPTIONS
try {
    $env:JAVA_HOME = $Java17Home
    if ($GradleUserHome) { $env:GRADLE_USER_HOME = $GradleUserHome }
    if ($lowPowerEnabled) {
        $limitFlags = '-XX:ActiveProcessorCount=2 -XX:ParallelGCThreads=2 -XX:ConcGCThreads=1 -XX:CICompilerCount=2'
        $env:GRADLE_OPTS = ($env:GRADLE_OPTS, $limitFlags -join ' ').Trim()
        $env:JAVA_TOOL_OPTIONS = ($env:JAVA_TOOL_OPTIONS, $limitFlags -join ' ').Trim()
    }
    & (Join-Path $PSScriptRoot 'build_gpu_bridge.ps1') -Java17Home $Java17Home
    $bridge = (Resolve-Path -LiteralPath (Join-Path $root 'build/native/gpu-bridge/package')).Path
    $workers = if ($lowPowerEnabled) { 1 } else { 2 }
    $argsGradle = @('assemble', '--no-daemon', '--console=plain', "--max-workers=$workers", "-PnexusLocalMaven=$LocalMaven",
        "-PnexusGpuBridgeDir=$bridge")
    if ($lowPowerEnabled) { $argsGradle += '-Dorg.gradle.parallel=false' }
    if ($Offline) { $argsGradle += @('--offline', '-Dnet.minecraftforge.gradle.check.certs=false') }
    if ($WithTests) { $argsGradle += 'nexusAudit' }
    $dest = (New-Item -ItemType Directory -Force (Join-Path $root 'build/releases')).FullName
    foreach ($version in '1.18.2', '1.20.1') {
        $module = if ($version -eq '1.18.2') { 'forge118' } else { 'forge120' }
        & $GradleExecutable -p (Join-Path $root $module) @argsGradle
        if ($LASTEXITCODE -ne 0) { throw "$module Gradle 退出码 $LASTEXITCODE" }
    }
    $release = (Get-Content -LiteralPath (Join-Path $root 'VERSION') -Raw).Trim()
    foreach ($adapter in @("forge118/epoch_nexus-1.18.2-$release.jar", "forge120/epoch_nexus-1.20.1-$release.jar")) {
        $module, $jar = $adapter.Split('/')
        Copy-Item -LiteralPath (Join-Path $root "$module/build/libs/$jar") -Destination $dest -Force
        Get-FileHash -LiteralPath (Join-Path $dest $jar) -Algorithm SHA256
    }
    if ($WithTests) { & (Join-Path $PSScriptRoot 'test_java.ps1') -Java17Home $Java17Home -LocalMaven $LocalMaven }
    if ($WithGpuTests) {
        & (Join-Path $PSScriptRoot 'test_gpu_bridge.ps1') -Java17Home $Java17Home -LocalMaven $LocalMaven -BridgeDirectory $bridge
    }
} finally {
    $env:JAVA_HOME = $previousJavaHome
    $env:GRADLE_USER_HOME = $previousGradle
    $env:GRADLE_OPTS = $previousGradleOpts
    $env:JAVA_TOOL_OPTIONS = $previousJavaTool
}
