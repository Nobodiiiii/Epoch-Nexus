# One selection rule for PowerShell callers, including pwsh -File (comma-separated).
function Get-EpochTargets([string[]]$Game, [string]$ProfileName, [switch]$Install, [switch]$IncludeCleanroom) {
    $rows = Get-Content -LiteralPath (Join-Path $PSScriptRoot 'release-targets.json') -Raw | ConvertFrom-Json
    if ($Game -or $ProfileName) {
        $rows += Get-Content -LiteralPath (Join-Path $PSScriptRoot 'manual-targets.json') -Raw | ConvertFrom-Json
    }
    if ($Install) {
        $companions = @{ '1.7.10-Forge' = 'GT New Horizons'; '1.12.2-Forge' = 'RLCraft' }
        if ($IncludeCleanroom -or $ProfileName -ceq '1.12.2-Cleanroom') {
            $companions['1.12.2-Forge'] = @('RLCraft', '1.12.2-Cleanroom')
        }
        foreach ($row in $rows) {
            foreach ($profile in $row.profiles) {
                if ($companions.ContainsKey($profile)) { $row.profiles += $companions[$profile] }
            }
        }
    }
    $ids = @(foreach ($item in $Game) {
        foreach ($id in $item.Split(',')) {
            $value = $id.Trim()
            if ($value -notin $rows.game) { throw "未知或冻结版本 $value。可指定版本为 $($rows.game -join ', ')" }
            $value
        }
    })
    $selected = @($rows | Where-Object {
        (-not $ids -or $_.game -in $ids) -and (-not $ProfileName -or $ProfileName -cin $_.profiles)
    })
    if (-not $selected) { throw "未找到匹配的目标实例 $ProfileName" }
    $selected
}

function Get-EpochPython([string]$Python) {
    if ($Python) { return $Python }
    $standard = Join-Path $env:APPDATA 'uv/python/cpython-3.12-windows-x86_64-none/python.exe'
    if (Test-Path -LiteralPath $standard) { return $standard }
    return 'python'
}

# A linked worktree owns its outputs. Reuse the main checkout's installed inputs if absent locally.
function Get-EpochLocalPath([string]$Root, [string]$Child) {
    $path = Join-Path $Root $Child
    if ((Test-Path -LiteralPath $path) -or -not (Test-Path -LiteralPath (Join-Path $Root '.git') -PathType Leaf)) {
        return $path
    }
    $common = git -C $Root rev-parse --path-format=absolute --git-common-dir
    if ($LASTEXITCODE -ne 0) { throw '无法定位 Git 工作树的共享依赖目录' }
    $shared = Join-Path (Split-Path -Parent $common) $Child
    if (Test-Path -LiteralPath $shared) { return $shared }
    return $path
}
