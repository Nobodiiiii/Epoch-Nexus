[CmdletBinding()]
param([string]$MinecraftRoot, [string]$ReleaseDirectory, [string]$BridgeDirectory, [string]$Python = $env:NEXUS_BUILD_PYTHON)
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.IO.Compression.FileSystem

function Test-EpochNexusArchive([string]$Path) {
    # Check both class entries under the same package, independent of the author's group.
    $archive = [IO.Compression.ZipFile]::OpenRead($Path)
    try {
        if ($null -eq $archive.GetEntry('assets/epoch_nexus/lang/en_us.json')) { return $false }
        foreach ($entry in $archive.Entries) {
            if ($entry.FullName -cmatch '^(.+/nexus)/NexusMod\.class$' -and
                $null -ne $archive.GetEntry("$($Matches[1])/bridge/BridgeFiles.class")) { return $true }
        }
        return $false
    } finally {
        $archive.Dispose()
    }
}
$root = Split-Path -Parent $PSScriptRoot
if (-not $MinecraftRoot) { $MinecraftRoot = Join-Path $root '.minecraft' }
if (-not $ReleaseDirectory) { $ReleaseDirectory = Join-Path $root 'build/releases' }
$expected = @{}
$release = (Get-Content -LiteralPath (Join-Path $root 'VERSION') -Raw).Trim()
if ($release -notmatch '^\d+\.\d+\.\d+(-[a-z]+\.\d+)?$') { throw '非法 Epoch Nexus 发行版本号' }
foreach ($version in '1.18.2', '1.20.1') {
    $name = "epoch_nexus-$version-$release.jar"
    $jar = Join-Path $ReleaseDirectory $name
    if (-not (Test-Path -LiteralPath $jar -PathType Leaf)) {
        throw "缺少发行包 $jar。请先运行 scripts/build.ps1 构建两个版本。"
    }
    $expected[$name] = (Get-FileHash -LiteralPath $jar -Algorithm SHA256).Hash
}
& (Join-Path $PSScriptRoot 'audit_jars.ps1') -Directory $ReleaseDirectory -BridgeDirectory $BridgeDirectory -Python $Python
$MinecraftRoot = (Resolve-Path -LiteralPath $MinecraftRoot).Path
$backup = Join-Path $root ('build/instance-backups/' + (Get-Date -Format 'yyyyMMdd-HHmmss') + '-' + [Guid]::NewGuid().ToString('N').Substring(0, 8))
$failures = 0

foreach ($version in '1.18.2', '1.20.1') {
    $instance = "$version-Forge"
    $game = Join-Path $MinecraftRoot "versions/$instance"
    $mods = (Resolve-Path -LiteralPath (Join-Path $game 'mods')).Path
    if ($mods -ne [IO.Path]::GetFullPath((Join-Path $game 'mods'))) { throw "实例 mods 路径重定向，停止安装 $instance" }
    $name = "epoch_nexus-$version-$release.jar"
    $artifact = (Resolve-Path -LiteralPath (Join-Path $ReleaseDirectory $name)).Path
    $hash = $expected[$name]
    $target = Join-Path $mods $name
    $stage = Join-Path $mods ('.nexus-' + [Guid]::NewGuid().ToString('N') + '.tmp')
    $lock = $null
    $locked = $false
    $published = $false
    $moved = @()
    try {
        $lockDirectory = (New-Item -ItemType Directory -Force (Join-Path $game 'nexus')).FullName
        $lockPath = Join-Path $lockDirectory 'instance.lock'
        if (Test-Path -LiteralPath $lockPath) {
            $lockFile = Get-Item -Force -LiteralPath $lockPath
            if ($lockFile.Attributes -band [IO.FileAttributes]::ReparsePoint) { throw "实例锁路径重定向 $lockPath" }
        }
        $lock = [IO.File]::Open($lockPath, 'OpenOrCreate', 'ReadWrite', 'ReadWrite')
        $lock.Lock(0, 1)
        $locked = $true
        $checks = @(
            Get-ChildItem -LiteralPath $mods -Filter '*.jar' -File
            foreach ($log in 'logs/latest.log', 'logs/debug.log') {
                Get-Item -LiteralPath (Join-Path $game $log) -ErrorAction SilentlyContinue
            }
            if (Test-Path -LiteralPath (Join-Path $game 'saves')) {
                Get-ChildItem -LiteralPath (Join-Path $game 'saves') -Directory | ForEach-Object {
                    Get-Item -LiteralPath (Join-Path $_.FullName 'session.lock') -ErrorAction SilentlyContinue
                }
            }
        )
        foreach ($file in $checks) {
            $handle = [IO.File]::Open($file.FullName, 'Open', 'Read', 'None')
            $handle.Dispose()
        }
        $prior = @(Get-ChildItem -LiteralPath $mods -Filter "epoch_nexus-$version-*.jar" -File |
            Where-Object { $_.Name -match '^epoch_nexus-(1\.18\.2|1\.20\.1)-\d+\.\d+\.\d+(-[a-z]+\.\d+)?\.jar$' -and
                           (Test-EpochNexusArchive $_.FullName) })
        Copy-Item -LiteralPath $artifact -Destination $stage
        if ((Get-FileHash -LiteralPath $stage -Algorithm SHA256).Hash -ne $hash) { throw '暂存产物 SHA-256 不符' }
        if ($prior.Count) {
            $instanceBackup = (New-Item -ItemType Directory -Force (Join-Path $backup $instance)).FullName
            foreach ($file in $prior) {
                $saved = Join-Path $instanceBackup $file.Name
                Move-Item -LiteralPath $file.FullName -Destination $saved
                $moved += [pscustomobject]@{ Original = $file.FullName; Backup = $saved }
            }
        }
        Move-Item -LiteralPath $stage -Destination $target
        $published = $true
        if ((Get-FileHash -LiteralPath $target -Algorithm SHA256).Hash -ne $hash) { throw '安装产物 SHA-256 不符' }
        [pscustomobject]@{ Instance = $instance; Status = '已安装'; SHA256 = $hash; Path = $target; Backup = ($moved.Backup -join '; ') }
    } catch {
        $failures++
        if ($published -and (Test-Path -LiteralPath $target)) { Remove-Item -LiteralPath $target }
        foreach ($file in $moved) { Move-Item -LiteralPath $file.Backup -Destination $file.Original }
        if ($_.Exception -is [IO.IOException] -or $_.Exception.InnerException -is [IO.IOException]) {
            Write-Warning "$instance 未安装。实例锁或文件访问失败，请确认已退出游戏。$($_.Exception.Message)"
        } else {
            Write-Warning "$instance 未安装。$($_.Exception.Message)"
        }
    } finally {
        if (Test-Path -LiteralPath $stage) { Remove-Item -LiteralPath $stage }
        if ($lock) {
            if ($locked) { $lock.Unlock(0, 1) }
            $lock.Dispose()
        }
    }
}
if ($failures) { throw "$failures 个本地实例未安装" }
