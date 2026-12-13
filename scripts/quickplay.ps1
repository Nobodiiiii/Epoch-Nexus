[CmdletBinding()]
param(
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$PassThruArgs
)

$ErrorActionPreference = 'Stop'
$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$pyScript = Join-Path $scriptDir 'quickplay.py'

$candidates = @(
    $env:NEXUS_BUILD_PYTHON,
    (Join-Path $env:APPDATA 'uv\python\cpython-3.12-windows-x86_64-none\python.exe'),
    (Get-Command python -ErrorAction SilentlyContinue | Select-Object -ExpandProperty Source),
    (Get-Command py -ErrorAction SilentlyContinue | Select-Object -ExpandProperty Source)
) | Where-Object { $_ -and (Test-Path -LiteralPath $_) }

$python = $candidates | Select-Object -First 1
if (-not $python) {
    throw '未找到可用的 Python 解释器。'
}

& $python -X utf8 $pyScript @PassThruArgs
exit $LASTEXITCODE
