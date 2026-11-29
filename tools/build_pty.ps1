# Cross-compiles the pvpty helper (static, no cgo) into the APK's jniLibs for every ABI.
$ErrorActionPreference = "Stop"
$root = Split-Path $PSScriptRoot -Parent
$targets = @(
    @{ abi = "arm64-v8a";   arch = "arm64"; arm = "" },
    @{ abi = "armeabi-v7a"; arch = "arm";   arm = "7" },
    @{ abi = "x86_64";      arch = "amd64"; arm = "" }
)
Push-Location (Join-Path $root "pty")
try {
    foreach ($t in $targets) {
        $env:CGO_ENABLED = "0"; $env:GOOS = "linux"; $env:GOARCH = $t.arch; $env:GOARM = $t.arm
        $out = Join-Path $root "app\src\main\jniLibs\$($t.abi)\libpvpty.so"
        go build -trimpath -ldflags "-s -w" -o $out .
        if ($LASTEXITCODE -ne 0) { throw "go build falhou para $($t.abi)" }
        "{0,-12} {1,8} bytes" -f $t.abi, (Get-Item $out).Length
    }
} finally {
    Remove-Item Env:GOOS, Env:GOARCH, Env:GOARM, Env:CGO_ENABLED -ErrorAction SilentlyContinue
    Pop-Location
}
