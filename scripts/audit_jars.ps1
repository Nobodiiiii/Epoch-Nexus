[CmdletBinding()]
param([string]$Directory, [string]$BridgeDirectory, [string]$Python = $env:NEXUS_BUILD_PYTHON)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
if (-not $Directory) { $Directory = Join-Path $root 'build/releases' }
if (-not $BridgeDirectory) { $BridgeDirectory = Join-Path $root 'build/native/gpu-bridge/package' }
if (-not $Python) {
    $standard = Join-Path $env:APPDATA 'uv/python/cpython-3.12-windows-x86_64-none/python.exe'
    $Python = if (Test-Path -LiteralPath $standard) { $standard } else { 'python' }
}
& $Python -B (Join-Path $PSScriptRoot 'audit_jars.py') $Directory --bridge-dir $BridgeDirectory
if ($LASTEXITCODE -ne 0) { throw 'Epoch Nexus 发行包审计失败' }
