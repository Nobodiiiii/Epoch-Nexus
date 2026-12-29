# Offscreen only. Reuses the three Gradle outputs and native samples of this build.
[CmdletBinding()]
param(
    [ValidateSet('Full','Stress')][string]$Mode = 'Full',
    [string]$Java8Home = $env:NEXUS_JAVA8_HOME,
    [string]$Java17Home = $env:NEXUS_JAVA17_HOME,
    [string]$Java21Home = $env:NEXUS_JAVA21_HOME,
    [string]$LocalMaven = $env:NEXUS_LOCAL_MAVEN,
    [string]$Python = $env:NEXUS_BUILD_PYTHON
)
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'targets.ps1')
$root = Split-Path -Parent $PSScriptRoot
$Python = Get-EpochPython $Python
if (-not $LocalMaven) { $LocalMaven = Join-Path $root '.minecraft/libraries' }
$targets = @(Get-EpochTargets)
$terrain = Join-Path $root 'build/terrain-audit'
$jdks = @{8 = $Java8Home; 17 = $Java17Home; 21 = $Java21Home}

function Invoke-EpochCheck([string]$File, [string[]]$Options) {
    & $Python -B -X utf8 (Join-Path $PSScriptRoot $File) @Options
    if ($LASTEXITCODE -ne 0) { throw "$File 未通过，退出码 $LASTEXITCODE" }
}
# The Forge peer first returns the split 1.21.1 component item for NeoForge to read.
foreach ($adapter in ($targets | Sort-Object java)) {
    $java = Join-Path $jdks[[int]$adapter.java] 'bin/java.exe'
    $check = if ($adapter.java -eq 8) { 'LegacyNativeAudit' } else { 'BlockBoxProxyBridgeTest' }
    $classpath = (Get-Content -LiteralPath (Join-Path $terrain "$($adapter.game).classpath") -Raw -Encoding utf8).Trim()
    $inputs = @($targets | Where-Object game -ne $adapter.game | ForEach-Object {
        (Resolve-Path -LiteralPath (Join-Path $terrain "$($_.game).nbt")).Path
    })
    $fixture = "-Dnexus.audit.readTerrain=$($inputs -join [IO.Path]::PathSeparator)"
    Push-Location -LiteralPath (Join-Path $root "$($adapter.module)/build")
    try {
        & $java -ea '-Dfile.encoding=UTF-8' $fixture -cp $classpath "com.nobodiiiii.nexus.$check"
        if ($LASTEXITCODE -ne 0) { throw "$($adapter.game) 跨版本地形读回失败" }
        if ($adapter.java -eq 17) {
            $peer = Join-Path $terrain '1.21.1.classpath'
            & $java -ea '-Dfile.encoding=UTF-8' '-Djava.awt.headless=true' -cp $classpath com.nobodiiiii.nexus.box.HopperClient $peer (Join-Path $Java21Home 'bin/java.exe')
            if ($LASTEXITCODE -ne 0) { throw 'Forge 漏斗与 NeoForge 原生物品处理器互通失败' }
        }
    } finally { Pop-Location }
}
$modern = @('--java17', $Java17Home, '--java21', $Java21Home)
$matrix = $modern + @('--java8', $Java8Home, '--libraries', $LocalMaven)
Invoke-EpochCheck 'test_release_pairs.py' $matrix
& (Join-Path $PSScriptRoot 'test_gpu_bridge.ps1') -Java17Home $Java17Home -Java21Home $Java21Home -LocalMaven $LocalMaven
Invoke-EpochCheck 'test_legacy_gpu.py' $matrix
Invoke-EpochCheck 'test_paired_render.py' $modern
if ($Mode -eq 'Stress') {
    Invoke-EpochCheck 'test_release_pairs.py' ($matrix + '--stress-all')
    Invoke-EpochCheck 'test_paired_render.py' ($modern + @('--pace', '--width', '1920'))
}
