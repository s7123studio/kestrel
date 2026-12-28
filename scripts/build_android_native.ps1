# Build 16KB-aligned ARM64 Android native library (libkestrel_hostd.so) using Android NDK clang directly
$ErrorActionPreference = "Stop"

$Root = Resolve-Path (Join-Path $PSScriptRoot "..")
$RustManifest = Join-Path $Root "rust\Cargo.toml"
$OutDir = Join-Path $Root "android\app\src\main\jniLibs\arm64-v8a"
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null

$SdkRoot = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$NdkVersions = Get-ChildItem (Join-Path $SdkRoot "ndk") -Directory | Sort-Object Name -Descending
if (-not $NdkVersions) {
    throw "Android NDK not found under $SdkRoot\ndk"
}
$NdkDir = $NdkVersions[0].FullName
$Linker = Join-Path $NdkDir "toolchains\llvm\prebuilt\windows-x86_64\bin\aarch64-linux-android35-clang.cmd"
if (-not (Test-Path $Linker)) {
    throw "NDK API 35 clang linker not found at $Linker"
}

Write-Host "[kestrel] Using NDK: $NdkDir"
Write-Host "[kestrel] Linker: $Linker"
$env:CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER = $Linker

Write-Host "[kestrel] Building kestrel-hostd (aarch64-linux-android, release, 16KB page-aligned)..."
cargo build --manifest-path $RustManifest -p kestrel-hostd --lib --target aarch64-linux-android --release

$BuiltSo = Join-Path $Root "rust\target\aarch64-linux-android\release\libkestrel_hostd.so"
Copy-Item -Force $BuiltSo (Join-Path $OutDir "libkestrel_hostd.so")

Write-Host "[kestrel] Verifying 16KB ELF PT_LOAD alignment..."
python (Join-Path $Root "scripts\verify_16kb_alignment.py") $OutDir
Write-Host "[kestrel] Success! 16KB-aligned libkestrel_hostd.so installed to $OutDir"
