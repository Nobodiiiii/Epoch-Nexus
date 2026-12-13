[CmdletBinding()]
param(
    [string]$Java17Home = $env:NEXUS_JAVA17_HOME,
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
$protocol = (New-Item -ItemType Directory -Force (Join-Path $work 'protocol')).FullName
$gson = Join-Path $LocalMaven 'com/google/code/gson/gson/2.8.9/gson-2.8.9.jar'
$dependencies = @($gson)
foreach ($module in 'lwjgl', 'lwjgl-glfw', 'lwjgl-opengl') {
    $dependencies += Join-Path $LocalMaven "org/lwjgl/$module/3.3.1/$module-3.3.1.jar"
}
foreach ($jar in $dependencies) {
    if (-not (Test-Path -LiteralPath $jar)) { throw "缺少离线夹具库 $jar" }
}
$sources = @(
    foreach ($source in 'src/shared/java', 'src/modern/java/com/nobodiiiii/nexus/gpu', 'src/audit/gpu/java') {
        Get-ChildItem -LiteralPath (Join-Path $root $source) -Recurse -File -Filter '*.java' | Select-Object -ExpandProperty FullName
    }
)
function Write-SourceList($Path, [string[]]$Sources) {
    $Sources | ForEach-Object { '"' + $_.Replace('\','/') + '"' } | Set-Content -LiteralPath $Path -Encoding utf8
}
$protocolList = Join-Path $work 'protocol.txt'
Write-SourceList $protocolList @(Get-ChildItem -LiteralPath (Join-Path $root 'src/protocol/java') -Recurse -File -Filter '*.java' |
    Select-Object -ExpandProperty FullName)
$list = Join-Path $work 'sources.txt'
Write-SourceList $list $sources
$javac = Join-Path $Java17Home 'bin/javac.exe'
$java = Join-Path $Java17Home 'bin/java.exe'
$javacOptions = @("-J-Djava.io.tmpdir=$temp", '-J-Duser.language=en', '-encoding', 'UTF-8')
& $javac @javacOptions --release 8 -cp $protocol -d $protocol "@$protocolList"
if ($LASTEXITCODE -ne 0) { throw "GPU 夹具 Java 8 协议编译退出码 $LASTEXITCODE" }
& $javac @javacOptions -d $classes -cp ((@($protocol) + $dependencies) -join ';') "@$list"
if ($LASTEXITCODE -ne 0) { throw "GPU 夹具 javac 退出码 $LASTEXITCODE" }
& $java "-Djava.io.tmpdir=$temp" "-Dnexus.fixture.java=$java" -cp (@($protocol, $classes, $BridgeDirectory, $gson) -join ';') com.nobodiiiii.nexus.gpu.GpuBridgeFixture $LocalMaven $work
if ($LASTEXITCODE -ne 0) { throw "双 JVM 实卡夹具退出码 $LASTEXITCODE" }
