[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Java17Home,
    [string]$LocalMaven = $env:NEXUS_LOCAL_MAVEN
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
if (-not $LocalMaven) { $LocalMaven = Join-Path $root '.minecraft/libraries' }
$gson = Join-Path $LocalMaven 'com/google/code/gson/gson/2.8.9/gson-2.8.9.jar'
$out = (New-Item -ItemType Directory -Force (Join-Path $root 'build/java-tests-beta')).FullName
$temp = (New-Item -ItemType Directory -Force (Join-Path $out 'temp')).FullName
$protocolOut = (New-Item -ItemType Directory -Force (Join-Path $out 'protocol')).FullName
$protocol = Get-ChildItem -Recurse -File -Filter '*.java' -LiteralPath (Join-Path $root 'src/protocol/java')
$protocolSources = Join-Path $out 'protocol-sources.txt'
$protocol | ForEach-Object { '"' + ($_.FullName -replace '\\', '/') + '"' } | Set-Content -Encoding Ascii $protocolSources
$javac = Join-Path $Java17Home 'bin/javac.exe'
$javacOptions = @("-J-Djava.io.tmpdir=$temp", '-J-Duser.language=en', '-encoding', 'UTF-8')
& $javac @javacOptions --release 8 -cp $protocolOut -d $protocolOut "@$protocolSources"
if ($LASTEXITCODE -ne 0) { throw "协议 javac 退出码 $LASTEXITCODE" }

$main = Get-ChildItem -Recurse -File -Filter '*.java' -LiteralPath (Join-Path $root 'src/shared/java')
$tests = Get-ChildItem -Recurse -File -Filter '*.java' -LiteralPath (Join-Path $root 'src/test/java')
$dependency = Join-Path $out "gson.jar"
Copy-Item -LiteralPath $gson -Destination $dependency -Force
$gson = $dependency
$sourceList = Join-Path $out 'sources.txt'
@($main) + @($tests) | ForEach-Object { '"' + ($_.FullName -replace '\\', '/') + '"' } | Set-Content -Encoding Ascii $sourceList
& $javac @javacOptions -source 17 -target 17 -cp "$protocolOut;$gson" -d $out "@$sourceList"
if ($LASTEXITCODE -ne 0) { throw "javac 退出码 $LASTEXITCODE" }
$failed = @()
$count = 0
Push-Location $root
try {
    foreach ($test in $tests) {
        if (-not (Select-String -LiteralPath $test.FullName -Pattern 'public static void main\(' -Quiet)) { continue }
        $name = $test.FullName.Substring((Join-Path $root 'src/test/java').Length + 1) -replace '\\', '.' -replace '\.java$', ''
        Write-Host "运行 $name"
        & (Join-Path $Java17Home 'bin/java.exe') "-Djava.io.tmpdir=$temp" -ea -cp "$out;$protocolOut;$gson;src/shared/resources" $name
        if ($LASTEXITCODE -ne 0) { $failed += $name }
        $count++
    }
} finally { Pop-Location }
Write-Host "$($count - $failed.Count)/$count 个 Java 测试入口通过"
if ($failed.Count) { throw ("失败入口 " + ($failed -join ', ')) }
