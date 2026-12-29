[CmdletBinding()]
param(
    [string]$Java17Home = $env:NEXUS_JAVA17_HOME,
    [string]$Python = $env:NEXUS_BUILD_PYTHON,
    [string]$Clang,
    [string]$Lld
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
if (-not $Java17Home) { $Java17Home = $env:JAVA_HOME }
if (-not $Java17Home -or -not (Test-Path -LiteralPath (Join-Path $Java17Home 'include/jni.h')) -or
    -not (Select-String -LiteralPath (Join-Path $Java17Home 'release') -Pattern '^JAVA_VERSION="17[."]' -Quiet)) {
    throw '请通过 -Java17Home 或 NEXUS_JAVA17_HOME 指定 Windows Java 17 JDK'
}
if (-not $Python) {
    $standard = Join-Path $env:APPDATA 'uv/python/cpython-3.12-windows-x86_64-none/python.exe'
    $Python = if (Test-Path -LiteralPath $standard) { $standard } else { 'python' }
}
function Invoke-Checked($Executable, [string[]]$Arguments) {
    & $Executable @Arguments
    if ($LASTEXITCODE -ne 0) { throw "$Executable 退出码 $LASTEXITCODE" }
}

$source = Join-Path $root 'native/gpu_bridge'
$output = (New-Item -ItemType Directory -Force (Join-Path $root 'build/native/gpu-bridge')).FullName
$cmake = (Get-Command cmake.exe -ErrorAction Stop).Source
$ctest = Join-Path (Split-Path -Parent $cmake) 'ctest.exe'
$ninja = (Get-Command ninja.exe -ErrorAction Stop).Source
$cl = Get-Command cl.exe -ErrorAction SilentlyContinue
$link = Get-Command link.exe -ErrorAction SilentlyContinue
$msvcLib = Get-Command lib.exe -ErrorAction SilentlyContinue
$sdk = if ($env:WindowsSdkDir -and $env:WindowsSDKVersion) {
    Join-Path $env:WindowsSdkDir ('Include/' + $env:WindowsSDKVersion.TrimEnd('\','/'))
}
$msvc = $cl -and $link -and $msvcLib -and $sdk -and $env:INCLUDE -and $env:LIB -and
    (Test-Path -LiteralPath (Join-Path $sdk 'um/d3d11_4.h')) -and
    (Test-Path -LiteralPath (Join-Path $sdk 'shared/dxgi1_2.h'))
$options = @('-S', $source, '-G', 'Ninja', "-DCMAKE_MAKE_PROGRAM=$ninja", '-DCMAKE_BUILD_TYPE=Release',
    "-DNEXUS_JAVA17_HOME=$Java17Home")
$useMsvc = $msvc -and -not $Clang -and -not $Lld
if ($useMsvc) {
    $build = Join-Path $output 'msvc'
    $options += "-DCMAKE_CXX_COMPILER=$($cl.Source)"
    Write-Host 'GPU bridge 工具链为 MSVC x64 与 Windows SDK'
} else {
    $build = Join-Path $output 'clang'
    $iree = Join-Path $env:ProgramFiles 'Epic Games/UE_5.7/Engine/Plugins/Experimental/NNERuntimeIREE/Binaries/ThirdParty/IREE/Windows'
    if (-not $Clang) {
        $clangCandidate = Join-Path $iree 'clang++.exe'
        $Clang = if (Test-Path -LiteralPath $clangCandidate) { $clangCandidate } else { (Get-Command clang++.exe -ErrorAction Stop).Source }
    }
    if (-not $Lld) {
        $lldCandidate = Join-Path (Split-Path -Parent $Clang) 'ld.lld.exe'
        $Lld = if (Test-Path -LiteralPath $lldCandidate) { $lldCandidate } else { (Get-Command ld.lld.exe -ErrorAction Stop).Source }
    }
    Write-Host 'GPU bridge 工具链为 Clang、LLD 与 System32 导入库'
    Invoke-Checked $Clang @('--version')
    $options += @("-DNEXUS_CLANG=$Clang", "-DNEXUS_LLD=$Lld")
}

$importDirectory = if ($useMsvc) { 'imports-msvc' } else { 'imports' }
$imports = (New-Item -ItemType Directory -Force (Join-Path $output $importDirectory)).FullName
$libraries = @{
    kernel32 = @('LoadLibraryExW', 'GetProcAddress', 'QueryPerformanceCounter', 'QueryPerformanceFrequency',
        'GetCurrentProcess', 'GetCurrentProcessId', 'GetCurrentThreadId', 'OpenProcess', 'GetProcessTimes', 'DuplicateHandle', 'CloseHandle',
        'WaitForSingleObject', 'WaitForMultipleObjects', 'CreateFileMappingW', 'MapViewOfFile', 'UnmapViewOfFile', 'CreateEventW', 'SetEvent',
        'TryAcquireSRWLockExclusive', 'AcquireSRWLockExclusive', 'ReleaseSRWLockExclusive',
        'ExitProcess', 'GetStdHandle', 'WriteFile')
    msvcrt = @('memcpy', 'memset', 'memmove', 'memcmp')
    advapi32 = @('OpenProcessToken', 'GetTokenInformation', 'EqualSid')
    opengl32 = @('wglGetCurrentDC')
    user32 = @('WindowFromDC', 'GetWindowThreadProcessId', 'GetWindowRect', 'GetForegroundWindow',
        'GetClientRect', 'ClientToScreen', 'IsZoomed',
        'MonitorFromWindow', 'GetMonitorInfoW', 'GetWindowLongW', 'SetWindowLongW',
        'IsWindowVisible', 'IsIconic', 'ShowWindow', 'SetWindowPos', 'AllowSetForegroundWindow',
        'SetForegroundWindow', 'MapVirtualKeyW', 'GetKeyState')
}
foreach ($name in ($libraries.Keys | Sort-Object)) {
    $dll = Join-Path $env:WINDIR "System32/$name.dll"
    $definition = Join-Path $imports "$name.def"
    $lib = Join-Path $imports "$name.lib"
    $generatorArgs = @((Join-Path $source 'tools/pe.py'), 'import-def', $dll, $definition) + $libraries[$name]
    Invoke-Checked $Python $generatorArgs
    if (-not (Test-Path -LiteralPath $lib) -or (Get-Item -LiteralPath $definition).LastWriteTimeUtc -gt (Get-Item -LiteralPath $lib).LastWriteTimeUtc) {
        $libArgs = @('/machine:x64', "/def:$definition", "/out:$lib")
        if ($useMsvc) {
            Invoke-Checked $msvcLib.Source (@('/nologo') + $libArgs)
        } else {
            Invoke-Checked $Lld (@('-flavor', 'link', '/lib') + $libArgs)
        }
    }
}
$options += "-DNEXUS_IMPORT_LIBS=$imports"
Invoke-Checked $cmake ($options + @('-B', $build))
Invoke-Checked $cmake @('--build', $build, '--parallel', '2')
Invoke-Checked $ctest @('--test-dir', $build, '--output-on-failure')
Invoke-Checked $Python @((Join-Path $source 'tools/pe.py'), 'package', (Join-Path $build 'nexus_gpu_bridge.dll'), (Join-Path $output 'package'))
