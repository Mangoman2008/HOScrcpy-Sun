# build.ps1 — 交叉编译设备端 hos_input_agent（验证版）
# 依次尝试:
#   1) aarch64-linux-gnu-gcc -static
#   2) $env:OHOS_NDK 下的 clang --target=aarch64-linux-ohos
# 都没有 -> 打印安装指引并 exit 1（本机无 C 编译器，预期走这条，属正常）
#
# 输出: <item1-input-agent>\build\hos_input_agent  (aarch64 ELF)

$ErrorActionPreference = "Continue"

$deviceDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$itemDir   = Split-Path -Parent $deviceDir
$buildDir  = Join-Path $itemDir "build"
$src       = Join-Path $deviceDir "hos_input_agent.c"
$out       = Join-Path $buildDir "hos_input_agent"

if (-not (Test-Path $src)) {
    Write-Host "[build] source not found: $src"
    exit 1
}
New-Item -ItemType Directory -Force -Path $buildDir | Out-Null

function Try-Run {
    param([string]$Exe, [string[]]$Args)
    Write-Host "[build] > $Exe $($Args -join ' ')"
    & $Exe @Args
    return ($LASTEXITCODE -eq 0)
}

# ---------- 方案 1: aarch64-linux-gnu-gcc -static ----------
$cross = Get-Command "aarch64-linux-gnu-gcc" -ErrorAction SilentlyContinue
if ($cross) {
    Write-Host "[build] found cross gcc: $($cross.Source)"
    if (Try-Run $cross.Source @("-static", "-O2", "-Wall", "-o", $out, $src)) {
        Write-Host "[build] OK: $out"
        exit 0
    }
    Write-Host "[build] aarch64-linux-gnu-gcc failed, falling through..."
} else {
    Write-Host "[build] aarch64-linux-gnu-gcc not found"
}

# ---------- 方案 2: OpenHarmony NDK clang ----------
$ndkRoot = $env:OHOS_NDK
if (-not $ndkRoot) { $ndkRoot = $env:OHOS_NATIVE_CLANG_ROOT }
$clangCandidates = @()
if ($ndkRoot) {
    $clangCandidates += (Join-Path $ndkRoot "llvm\bin\clang.exe")
    $clangCandidates += (Join-Path $ndkRoot "toolchains\llvm\prebuilt\windows-x86_64\bin\clang.exe")
    $clangCandidates += (Join-Path $ndkRoot "bin\clang.exe")
}
$clangOnPath = Get-Command "clang" -ErrorAction SilentlyContinue
if ($clangOnPath) { $clangCandidates += $clangOnPath.Source }

$clang = $null
foreach ($c in $clangCandidates) {
    if ($c -and (Test-Path $c)) { $clang = $c; break }
}

if ($clang) {
    Write-Host "[build] found clang: $clang"
    $clangArgs = @("--target=aarch64-linux-ohos", "-static", "-O2", "-Wall", "-o", $out, $src)
    $sysroot = $null
    if ($ndkRoot) {
        foreach ($sr in @((Join-Path $ndkRoot "sysroot"), (Join-Path $ndkRoot "llvm\sysroot"))) {
            if (Test-Path $sr) { $sysroot = $sr; break }
        }
    }
    if ($sysroot) { $clangArgs = @("--sysroot=$sysroot") + $clangArgs }
    if (Try-Run $clang $clangArgs) {
        Write-Host "[build] OK: $out"
        exit 0
    }
    Write-Host "[build] clang build failed"
} else {
    Write-Host "[build] clang not found (OHOS_NDK=$ndkRoot)"
}

# ---------- 都没有: 安装指引 ----------
Write-Host ""
Write-Host "[build] FAILED: no usable C toolchain found on this machine."
Write-Host ""
Write-Host "=================================================================="
Write-Host " 安装指引 (任选其一，装好后重新运行 device\build.ps1)"
Write-Host "=================================================================="
Write-Host " 方案 A: aarch64 交叉 GCC"
Write-Host "   - MSYS2:  pacman -S mingw-w64-clang-x86_64-gcc-aarch64-linux-gnu"
Write-Host "   - 或安装 Linaro/Arm GNU Toolchain，并把 aarch64-linux-gnu-gcc"
Write-Host "     所在目录加入 PATH"
Write-Host ""
Write-Host " 方案 B: OpenHarmony Native Toolchain (clang)"
Write-Host "   - 从 OpenHarmony SDK 的 native 子包解出 toolchain"
Write-Host "   - 设置环境变量 OHOS_NDK=<解压目录>，例如:"
Write-Host "       `$env:OHOS_NDK = 'D:\ohos-sdk\native'"
Write-Host "     目录下应存在 llvm\bin\clang.exe"
Write-Host "   - 本脚本会自动加 --target=aarch64-linux-ohos 和 --sysroot"
Write-Host ""
Write-Host " 本机当前没有 C 编译器，走到这里属于预期结果。"
Write-Host "=================================================================="
exit 1
