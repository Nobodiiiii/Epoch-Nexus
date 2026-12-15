#requires -Version 7.0
[CmdletBinding()]
param(
    [string]$Java17Home = $env:JAVA_HOME,
    [string]$Python = 'python',
    [string]$Jar
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$tools = (New-Item -ItemType Directory -Force (Join-Path $root 'build/native-tools')).FullName
# Reference DLL in SECURITY.md for 0.1.0-beta.1 (source commit b48ad13).
$expected = 'b283ef200bea1f0aac9422cd6599020a1142fc7c84b4f705de58a0cb1a0eb5f4'

function Expand-VerifiedTool([string]$Url, [string]$Sha256) {
    $archive = Join-Path $tools ([IO.Path]::GetFileName($Url))
    if (-not (Test-Path -LiteralPath $archive)) {
        Write-Host "Downloading $Url"
        curl.exe --fail --location --silent --show-error --retry 3 --max-time 180 --output $archive $Url
        if ($LASTEXITCODE) { throw "Download failed for $Url" }
    }
    if ((Get-FileHash -LiteralPath $archive -Algorithm SHA256).Hash -ne $Sha256) {
        throw "SHA-256 mismatch for $archive. Discard the cached archive before retrying."
    }
    Write-Host "Verified $archive SHA-256 $Sha256"
    if ($archive.EndsWith('.zip')) {
        & $Python -m zipfile -e $archive $tools
    } else {
        & $Python -m tarfile -e $archive $tools --filter data
    }
    if ($LASTEXITCODE) { throw "Extraction failed for $archive" }
}

# Chromium's Windows toolchain and digest are listed in its DEPS at 94a87ff38c51fd1a71980a5051d3553978391608.
Expand-VerifiedTool 'https://commondatastorage.googleapis.com/chromium-browser-clang/Win/clang-llvmorg-21-init-16348-gbd809ffb-1.tar.xz' `
    '6ae063abb9365d9dbabb807f732f27bc80586fabb8d9ec0f1fe7e709c3a79f84'
Expand-VerifiedTool 'https://github.com/Kitware/CMake/releases/download/v3.31.6/cmake-3.31.6-windows-x86_64.zip' `
    'd163cd3ab4959b0a53fa8988f2ddbd2e6c501658201e6a154386bad9dbe4f836'
Expand-VerifiedTool 'https://github.com/ninja-build/ninja/releases/download/v1.13.2/ninja-win.zip' `
    '07fc8261b42b20e71d1720b39068c2e14ffcee6396b76fb7a795fb460b78dc65'

# LLVM selects its driver mode by executable name. Use the original build script's CLI.
$clang = Join-Path $tools 'bin/clang++.exe'
$lld = Join-Path $tools 'bin/ld.lld.exe'
Copy-Item -LiteralPath "$tools/bin/clang-cl.exe" -Destination $clang -Force
Copy-Item -LiteralPath "$tools/bin/lld-link.exe" -Destination $lld -Force
$originalPath = $env:PATH
try {
    $env:PATH = "$tools\cmake-3.31.6-windows-x86_64\bin;$tools;$originalPath"
    & "$PSScriptRoot/build_gpu_bridge.ps1" -Java17Home $Java17Home -Python $Python -Clang $clang -Lld $lld
} finally {
    $env:PATH = $originalPath
}

$entry = 'META-INF/nexus-native/windows-x86_64/nexus_gpu_bridge.dll'
$dll = Join-Path $root "build/native/gpu-bridge/package/$entry"
$actual = (Get-FileHash -LiteralPath $dll -Algorithm SHA256).Hash.ToLowerInvariant()
if ($actual -ne $expected) { throw "Release DLL mismatch. Expected $expected, got $actual" }
Write-Host "Verified release DLL SHA-256 $actual"

if ($Jar) {
    $zip = [IO.Compression.ZipFile]::OpenRead((Resolve-Path -LiteralPath $Jar).Path)
    try {
        $matchesInJar = @($zip.Entries | Where-Object FullName -CEQ $entry)
        if ($matchesInJar.Count -ne 1) { throw "Expected exactly one $entry in $Jar" }
        $stream = $matchesInJar[0].Open()
        try {
            $embedded = (Get-FileHash -InputStream $stream -Algorithm SHA256).Hash
        } finally {
            $stream.Dispose()
        }
        if ($embedded -ne $actual) { throw "Embedded DLL mismatch in $Jar. Got $embedded" }
        Write-Host "Verified embedded DLL in $Jar"
    } finally {
        $zip.Dispose()
    }
}
