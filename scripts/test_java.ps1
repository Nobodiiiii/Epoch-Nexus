[CmdletBinding()]
param(
    [string]$Java17Home = $env:NEXUS_JAVA17_HOME,
    [string]$LocalMaven = $env:NEXUS_LOCAL_MAVEN,
    [switch]$Offline,
    [switch]$Stress
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$old = $env:JAVA_HOME
try {
    if ($Java17Home) { $env:JAVA_HOME = $Java17Home }
    $options = @('sharedAudit', '--daemon', '--console=plain', '--max-workers=2')
    if ($Offline) { $options += @('--offline', '-Dnet.minecraftforge.gradle.check.certs=false') }
    if ($Stress) { $options += '-PnexusStress=true' }
    if ($LocalMaven) { $options += "-PnexusLocalMaven=$LocalMaven" }
    & (Join-Path $root 'gradlew.bat') -p (Join-Path $root 'forge120') @options
    if ($LASTEXITCODE -ne 0) { throw "共享验证失败，Gradle 退出码 $LASTEXITCODE" }
} finally { $env:JAVA_HOME = $old }
