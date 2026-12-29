[CmdletBinding()]
param(
    [string]$Java17Home = $env:NEXUS_JAVA17_HOME,
    [string]$Java21Home = $env:NEXUS_JAVA21_HOME,
    [string]$LocalMaven = $env:NEXUS_LOCAL_MAVEN,
    [string]$BridgeDirectory
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
if (-not $Java17Home) { $Java17Home = $env:JAVA_HOME }
if (-not $Java17Home -or -not (Test-Path -LiteralPath (Join-Path $Java17Home 'bin/javac.exe')) -or
    -not (Select-String -LiteralPath (Join-Path $Java17Home 'release') -Pattern '^JAVA_VERSION="17[."]' -Quiet)) {
    throw '请通过 -Java17Home 或 NEXUS_JAVA17_HOME 指定 Windows Java 17 JDK'
}
if (-not $LocalMaven) { $LocalMaven = Join-Path $root '.minecraft/libraries' }
if (-not $BridgeDirectory) { $BridgeDirectory = Join-Path $root 'build/native/gpu-bridge/package' }
$LocalMaven = (Resolve-Path -LiteralPath $LocalMaven).Path
$BridgeDirectory = (Resolve-Path -LiteralPath $BridgeDirectory).Path
if (-not (Test-Path -LiteralPath (Join-Path $BridgeDirectory 'META-INF/nexus-native/windows-x86_64/manifest.json'))) {
    throw '缺少 GPU bridge 包，请先运行 build_gpu_bridge.ps1'
}

$work = (New-Item -ItemType Directory -Force (Join-Path $root 'build/native/gpu-bridge/fixture')).FullName
$classes = (New-Item -ItemType Directory -Force (Join-Path $work 'classes')).FullName
$temp = (New-Item -ItemType Directory -Force (Join-Path $work 'temp')).FullName
$release = (Get-Content -LiteralPath (Join-Path $root VERSION) -Raw).Trim()
$production = Join-Path $root "build/releases/epoch_nexus-1.20.1-$release.jar"
$gson = Join-Path $LocalMaven 'com/google/code/gson/gson/2.10/gson-2.10.jar'
$dependencies = @($production, $gson)
foreach ($module in 'lwjgl', 'lwjgl-glfw', 'lwjgl-opengl') {
    $dependencies += Join-Path $LocalMaven "org/lwjgl/$module/3.3.1/$module-3.3.1.jar"
}
foreach ($jar in $dependencies) {
    if (-not (Test-Path -LiteralPath $jar)) { throw "缺少离线夹具库 $jar" }
}
$sources = Get-ChildItem -LiteralPath (Join-Path $root 'src/audit/gpu/java') -Recurse -File -Filter '*.java' |
    Select-Object -ExpandProperty FullName
function Write-SourceList($Path, [string[]]$Sources) {
    $Sources | ForEach-Object { '"' + $_.Replace('\','/') + '"' } | Set-Content -LiteralPath $Path -Encoding utf8
}
$list = Join-Path $work 'sources.txt'
Write-SourceList $list $sources
$javac = Join-Path $Java17Home 'bin/javac.exe'
$java = Join-Path $Java17Home 'bin/java.exe'
$javacOptions = @("-J-Djava.io.tmpdir=$temp", '-J-Duser.language=en', '-encoding', 'UTF-8')
& $javac @javacOptions -proc:none -d $classes -cp ($dependencies -join ';') "@$list"
if ($LASTEXITCODE -ne 0) { throw "GPU 夹具 javac 退出码 $LASTEXITCODE" }
$fixtureArgs = @("-Djava.io.tmpdir=$temp", "-Dnexus.fixture.java=$java")
if ($Java21Home) {
    $java21 = (Resolve-Path -LiteralPath (Join-Path $Java21Home 'bin/java.exe')).Path
    $fixtureArgs += "-Dnexus.fixture.java21=$java21"
}
& $java @fixtureArgs -cp (@($classes, $production, $BridgeDirectory, $gson) -join ';') com.nobodiiiii.nexus.gpu.GpuBridgeFixture $LocalMaven $work
if ($LASTEXITCODE -ne 0) { throw "双 JVM 实卡夹具退出码 $LASTEXITCODE" }
