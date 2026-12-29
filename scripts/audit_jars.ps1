[CmdletBinding()]
param([string]$Directory, [string]$BridgeDirectory, [string]$Python = $env:NEXUS_BUILD_PYTHON, [string[]]$Game)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
if (-not $Directory) { $Directory = Join-Path $root 'build/releases' }
if (-not $BridgeDirectory) { $BridgeDirectory = Join-Path $root 'build/native/gpu-bridge/package' }
. (Join-Path $PSScriptRoot 'targets.ps1')
$Python = Get-EpochPython $Python
$selection = @(foreach ($target in (Get-EpochTargets $Game)) { '--game'; $target.game })
& $Python -B -X utf8 (Join-Path $PSScriptRoot 'audit_jars.py') $Directory --bridge-dir $BridgeDirectory @selection
if ($LASTEXITCODE -ne 0) { throw 'Epoch Nexus 发行包审计失败' }
