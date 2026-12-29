[CmdletBinding()]
param([string]$MinecraftRoot, [string]$ReleaseDirectory, [string]$BridgeDirectory, [string]$Python = $env:NEXUS_BUILD_PYTHON,
      [string[]]$Game, [ValidateNotNullOrEmpty()][string]$ProfileName, [switch]$IncludeCleanroom)
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.IO.Compression.FileSystem

function Test-EpochNexusArchive([string]$Path, [string]$GameVersion) {
    # Check both class entries under the same package, independent of the author's group.
    $archive = [IO.Compression.ZipFile]::OpenRead($Path)
    try {
        # Only retire the historical Nexus prototype when its exact file, mod identity and game all match.
        if ($GameVersion -eq '1.12.2' -and [IO.Path]::GetFileName($Path) -ceq "nexus-$GameVersion-0.1.0.jar" -and
                $null -ne $archive.GetEntry('dev/nexus/Nexus.class')) {
            $info = $archive.GetEntry('mcmod.info')
            if ($null -eq $info -or $info.Length -gt 65536) { return $false }
            $reader = [IO.StreamReader]::new($info.Open())
            try { $metadata = @($reader.ReadToEnd() | ConvertFrom-Json) } finally { $reader.Dispose() }
            return $metadata.Count -eq 1 -and $metadata[0].modid -ceq 'nexus' -and $metadata[0].name -ceq 'Nexus' -and
                $metadata[0].version -ceq '0.1.0' -and $metadata[0].mcversion -ceq $GameVersion
        }
        if ($null -eq $archive.GetEntry('assets/epoch_nexus/lang/en_us.json')) { return $false }
        foreach ($entry in $archive.Entries) {
            if ($entry.FullName -cmatch '^(.+/nexus)/(?:NexusMod|LegacyNexus)\.class$' -and
                $null -ne $archive.GetEntry("$($Matches[1])/bridge/BridgeFiles.class")) { return $true }
        }
        return $false
    } finally {
        $archive.Dispose()
    }
}
. (Join-Path $PSScriptRoot 'targets.ps1')

$root = Split-Path -Parent $PSScriptRoot
if (-not $MinecraftRoot) { $MinecraftRoot = Get-EpochLocalPath $root '.minecraft' }
if (-not $ReleaseDirectory) { $ReleaseDirectory = Join-Path $root 'build/releases' }
if (-not $BridgeDirectory) { $BridgeDirectory = Join-Path $root 'build/native/gpu-bridge/package' }
$targets = @(Get-EpochTargets $Game $ProfileName -Install -IncludeCleanroom:$IncludeCleanroom)
$release = (Get-Content -LiteralPath (Join-Path $root 'VERSION') -Raw).Trim()
if ($release -notmatch '^\d+\.\d+\.\d+(-[a-z]+\.\d+)?$') { throw '非法 Epoch Nexus 发行版本号' }
$selection = @(foreach ($adapter in $targets) { '--game'; $adapter.game })
$Python = Get-EpochPython $Python
$verified = & $Python -B -X utf8 (Join-Path $PSScriptRoot 'release_state.py') verify --releases $ReleaseDirectory --bridge $BridgeDirectory --libraries (Join-Path $MinecraftRoot libraries) @selection
if ($LASTEXITCODE -ne 0) { throw '发行包尚未通过当前源码与 SHA-256 核验' }
$expected = @{}
foreach ($record in ($verified | ConvertFrom-Json)) { $expected[$record.jar] = $record.sha256 }
$MinecraftRoot = (Resolve-Path -LiteralPath $MinecraftRoot).Path
$failures = 0

$profiles = foreach ($adapter in $targets) {
    foreach ($name in $adapter.profiles) {
        if ($ProfileName -and $name -ne $ProfileName) { continue }
        if ($name -cnotmatch '^[0-9.]+-(Forge|NeoForge)$' -and $name -cnotin 'GT New Horizons', 'RLCraft', '1.12.2-Cleanroom') {
            throw "实例名无效 $name"
        }
        if (-not (Test-Path -LiteralPath (Join-Path $MinecraftRoot "versions/$name") -PathType Container)) {
            throw "未找到目标实例 $name ($MinecraftRoot)"
        }
        [pscustomobject]@{ Game = $adapter.game; Profile = $name }
    }
}
if (-not $profiles) { throw "未找到目标实例 $ProfileName ($MinecraftRoot)" }
# Keep every selected instance locked while checking and staging the whole group.
# In particular a busy peer must not leave the first profile on a new wire format.
$locks = [Collections.Generic.List[IO.FileStream]]::new()
$plans = [Collections.Generic.List[object]]::new()
try {
    foreach ($installation in $profiles) {
        $version = $installation.Game
        $instance = $installation.Profile
        $instanceRoot = Join-Path $MinecraftRoot "versions/$instance"
        $mods = Join-Path $instanceRoot 'mods'
        foreach ($folder in $instanceRoot, $mods, (Join-Path $instanceRoot 'nexus')) {
            if ((Test-Path -LiteralPath $folder) -and ((Get-Item -LiteralPath $folder -Force).Attributes -band [IO.FileAttributes]::ReparsePoint)) {
                throw "实例路径重定向，停止安装 $instance $folder"
            }
        }
        if (-not (Test-Path -LiteralPath $mods -PathType Container)) {
            $mods = (New-Item -ItemType Directory -Path $mods).FullName
        }
        $name = "epoch_nexus-$version-$release.jar"
        $artifact = (Resolve-Path -LiteralPath (Join-Path $ReleaseDirectory $name)).Path
        $hash = $expected[$name]
        $target = Join-Path $mods $name
        $stage = Join-Path $mods ('.nexus-' + [Guid]::NewGuid().ToString('N') + '.tmp')
        try {
            $lockDirectory = (New-Item -ItemType Directory -Force (Join-Path $instanceRoot 'nexus')).FullName
            $lockPath = Join-Path $lockDirectory 'instance.lock'
            if (Test-Path -LiteralPath $lockPath) {
                $lockFile = Get-Item -Force -LiteralPath $lockPath
                if ($lockFile.Attributes -band [IO.FileAttributes]::ReparsePoint) { throw "实例锁路径重定向 $lockPath" }
            }
            $lock = [IO.File]::Open($lockPath, 'OpenOrCreate', 'ReadWrite', 'ReadWrite')
            $locks.Add($lock)
            $lock.Lock(0, 1)
            $checks = @(
                Get-ChildItem -LiteralPath $mods -Filter '*.jar' -File
                foreach ($log in 'logs/latest.log', 'logs/debug.log') {
                    Get-Item -LiteralPath (Join-Path $instanceRoot $log) -ErrorAction SilentlyContinue
                }
                if (Test-Path -LiteralPath (Join-Path $instanceRoot 'saves')) {
                    Get-ChildItem -LiteralPath (Join-Path $instanceRoot 'saves') -Directory | ForEach-Object {
                        Get-Item -LiteralPath (Join-Path $_.FullName 'session.lock') -ErrorAction SilentlyContinue
                    }
                }
            )
            foreach ($file in $checks) {
                $handle = [IO.File]::Open($file.FullName, 'Open', 'Read', 'None')
                $handle.Dispose()
            }
            $known = '^epoch_nexus-' + [regex]::Escape($version) + '-\d+\.\d+\.\d+(-[a-z]+\.\d+)?\.jar$'
            $prior = @(foreach ($file in Get-ChildItem -LiteralPath $mods -Filter '*.jar' -File) {
                if ($file.Name -cnotmatch $known -and $file.Name -cne "nexus-$version-0.1.0.jar") { continue }
                if ($file.Attributes -band [IO.FileAttributes]::ReparsePoint) { throw "模组路径重定向 $($file.FullName)" }
                if (Test-EpochNexusArchive $file.FullName $version) { $file }
            })
            if ((Test-Path -LiteralPath $target) -and $prior.FullName -notcontains $target) {
                throw "目标文件不属于本模组，未覆盖 $target"
            }
            $current = $prior.Count -eq 1 -and $prior[0].FullName -eq $target -and
                (Get-FileHash -LiteralPath $target -Algorithm SHA256).Hash -eq $hash
            $plans.Add([pscustomobject]@{
                Profile = $instance; Game = $version; Target = $target; Stage = $stage
                Prior = $prior; Hash = $hash; Current = $current
            })
            if (-not $current) {
                Copy-Item -LiteralPath $artifact -Destination $stage
                if ((Get-FileHash -LiteralPath $stage -Algorithm SHA256).Hash -ne $hash) { throw '暂存产物 SHA-256 不符' }
            }
        } catch {
            $failures++
            if ($_.Exception -is [IO.IOException] -or $_.Exception.InnerException -is [IO.IOException]) {
                Write-Warning "$version $instance 未安装。请保存退出游戏或解除文件占用。$($_.Exception.Message)"
            } else {
                Write-Warning "$version $instance 未安装。$($_.Exception.Message)"
            }
        }
    }
    if ($failures) { throw "$failures 个实例预检失败，所选实例均未更新" }

    foreach ($plan in $plans) {
        $target = $plan.Target
        if (-not $plan.Current) {
            try {
                if ($plan.Prior.FullName -contains $target) {
                    [IO.File]::Replace($plan.Stage, $target, [NullString]::Value)
                } else {
                    [IO.File]::Move($plan.Stage, $target)
                }
                if ((Get-FileHash -LiteralPath $target -Algorithm SHA256).Hash -ne $plan.Hash) { throw '安装产物 SHA-256 不符' }
                foreach ($file in $plan.Prior) {
                    if ($file.FullName -ne $target) { Remove-Item -LiteralPath $file.FullName }
                }
            } catch {
                throw "$($plan.Game) $($plan.Profile) 更新未完成。请保存退出游戏或解除占用，重新核对整组实例。$($_.Exception.Message)"
            }
        }
        $status = if ($plan.Current) { '已核验' } else { '已安装' }
        [pscustomobject]@{ Instance = $plan.Profile; Status = $status; SHA256 = $plan.Hash; Path = $target }
    }
} finally {
    try {
        foreach ($plan in $plans) {
            if (Test-Path -LiteralPath $plan.Stage) { Remove-Item -LiteralPath $plan.Stage }
        }
    } finally {
        foreach ($lock in $locks) { $lock.Dispose() }
    }
}
