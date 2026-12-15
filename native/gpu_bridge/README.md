# Verifying the Epoch Nexus Win64 DLL

Both Forge JARs for `0.1.0-beta.1` bundle the same GPU bridge at
`META-INF/nexus-native/windows-x86_64/nexus_gpu_bridge.dll`.
The [release source](https://github.com/Nobodiiiii/Epoch-Nexus/tree/b48ad13bdf12427aed1c56c1299ac11330802da2/native/gpu_bridge)
and [security disclosure](../../SECURITY.md) describe the code under review.

## GitHub Actions

Open [Verify Win64 GPU bridge](https://github.com/Nobodiiiii/Epoch-Nexus/actions/workflows/native-bridge.yml)
and select the run for the commit you are reviewing. The summary shows the DLL's SHA-256.
The artifact contains the DLL and its manifest in the same directory layout as the JAR.
Compare the **extracted DLL** with the JAR entry. GitHub's artifact digest covers the archive.

To rebuild independently, fork this revision, enable Actions in your fork, then select
**Verify Win64 GPU bridge → Run workflow**. The [workflow](../../.github/workflows/native-bridge.yml)
needs only read access and uses no repository secrets. It runs the existing
[build script](../../scripts/build_gpu_bridge.ps1), the headless ABI test and PE audit.
A digest mismatch stops the job before upload.

## Local verification

Use a clean checkout on Windows x64 with PowerShell 7, a Windows JDK 17 and Python 3.12.
CI uses Temurin 17.0.17+10 and Python 3.12.10. Run from the repository root, with
`JAVA_HOME` set to your JDK and `python` on PATH.

```powershell
./scripts/reproduce_gpu_bridge.ps1 -Jar 'C:\Downloads\epoch_nexus-1.20.1-0.1.0-beta.1.jar'
```

Omit `-Jar` to verify the build alone. The optional check reads the JAR as a ZIP
without running Minecraft or any code from the JAR. It checks the native DLL only.
Find the resulting files under `build/native/gpu-bridge/package/`.

The [verification script](../../scripts/reproduce_gpu_bridge.ps1) downloads and checks
the SHA-256 of each tool archive before extraction under `build/native-tools/`.

| Tool | Pinned source |
| --- | --- |
| Clang and LLD | [Chromium Windows build llvmorg-21-init-16348-gbd809ffb-1](https://github.com/chromium/chromium/blob/94a87ff38c51fd1a71980a5051d3553978391608/DEPS#L937-L943) |
| CMake | [Kitware 3.31.6](https://github.com/Kitware/CMake/releases/tag/v3.31.6) |
| Ninja | [Ninja 1.13.2](https://github.com/ninja-build/ninja/releases/tag/v1.13.2) |

The original build used the Clang 21.0.0git and LLD 21.0.0 binaries bundled with
Unreal Engine 5.7. The public Chromium toolchain reproduces the same 29,696-byte DLL
from the unchanged C++ sources. The expected SHA-256 is
`b283ef200bea1f0aac9422cd6599020a1142fc7c84b4f705de58a0cb1a0eb5f4`.

## 中文说明

在 GitHub Actions 中打开 **Verify Win64 GPU bridge**，可查看对应提交的 DLL 校验值并下载构建产物。
也可以在自己的 Fork 中启用 Actions，手动运行同一工作流。核对时请比较 JAR 和构建产物里各自解压出的 DLL。

本地复现请在干净的 Windows x64 检出目录中使用 PowerShell 7、JDK 17 和 Python 3.12，按上面的命令传入待核验的 JAR。
省略 `-Jar` 时仅核验编译产物。脚本会下载并校验指定版本的工具，无需安装虚幻引擎、Minecraft 或 Gradle。
此流程只验证原生库，不构建或安装模组。
