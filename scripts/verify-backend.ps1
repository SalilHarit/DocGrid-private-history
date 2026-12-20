$ErrorActionPreference = 'Stop'
$repoRoot = Split-Path -Parent $PSScriptRoot
$backend = Join-Path $repoRoot 'apps/backend'

$changes = @(git -C $repoRoot status --porcelain)
if ($LASTEXITCODE -ne 0) {
    throw 'Could not inspect the DocGrid checkout.'
}
if ($changes.Count -ne 0) {
    throw 'Use a clean checkout so the verification applies to a specific commit.'
}

$commit = git -C $repoRoot rev-parse HEAD
if ($LASTEXITCODE -ne 0) {
    throw 'Could not identify the checkout commit.'
}

$wrapper = Join-Path $backend 'gradle/wrapper/gradle-wrapper.jar'
# Published checksum for the Gradle 9.9.3 Wrapper JAR.
$expectedHash = '621008afc4f5d59357fcf06ffa644dd5aade5e091bdc363742710445f73cdaf8'
$actualHash = (Get-FileHash -LiteralPath $wrapper -Algorithm SHA256).Hash
if ($actualHash -ne $expectedHash) {
    throw 'Gradle Wrapper JAR checksum does not match the project pin.'
}

$engine = docker version --format '{{.Server.Os}}'
if ($LASTEXITCODE -ne 0 -or $engine -ne 'linux') {
    throw 'Start Docker with a reachable Linux container engine for the PostgreSQL test.'
}

Write-Host "Verifying commit $commit"
Push-Location $backend
try {
    $isWindowsHost = (
        [Environment]::OSVersion.Platform -eq
        [PlatformID]::Win32NT
    )

    if ($isWindowsHost) {
        $wrapperCommand = Join-Path $backend 'gradlew.bat'
    } else {
        $wrapperCommand = Join-Path $backend 'gradlew'
    }

    Write-Host "Platform: $([Environment]::OSVersion.Platform)"
    Write-Host "Gradle wrapper: $wrapperCommand"

    & $wrapperCommand --no-daemon --no-build-cache --rerun-tasks clean build
    if ($LASTEXITCODE -ne 0) {
        throw 'Backend build failed. See apps/backend/build/reports/tests if Gradle generated a test report.'
    }
} finally {
    Pop-Location
}
Write-Host "Local backend verification passed for $commit"
