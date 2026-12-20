param(
    [ValidatePattern('^[a-zA-Z0-9-]+$')]
    [string]$Label,

    [ValidateRange(1, 32)]
    [int]$Workers,

    [ValidateRange(1, 32)]
    [int]$ExtractionSlots,

    [ValidateRange(1, 32)]
    [int]$HikariPool = 5,

    [ValidateRange(10, 10000)]
    [int]$DispatchIntervalMs = 500,

    [switch]$DiagnosticLogging
)

$ErrorActionPreference = 'Stop'

$repo = (git rev-parse --show-toplevel).Trim()

$root = (
    Get-Content "$env:TEMP\DG012-active-benchmark.txt"
).Trim()

$manifestPath = Join-Path $root 'manifest.json'

$manifest = Get-Content $manifestPath -Raw |
    ConvertFrom-Json

$settings = Get-Content $manifest.envFile -Raw |
    ConvertFrom-StringData

$jar = Join-Path $repo `
    'apps/backend/build/libs/docgrid-0.0.1-SNAPSHOT.jar'

$actualHash = (Get-FileHash $jar -Algorithm SHA256).Hash

if ($actualHash -ne $manifest.jarSha256) {
    throw 'Application artifact changed since baseline'
}

$container = 'docgrid-dg012-benchmark-postgres-1'

$sql = @"
SELECT count(*)
FROM docgrid.processing_job
WHERE state IN (
    'QUEUED',
    'RUNNING',
    'RETRY_WAIT',
    'CANCEL_REQUESTED'
);
"@

$active = docker exec $container psql `
    -X -q -t -A -U docgrid -d docgrid `
    -v ON_ERROR_STOP=1 -c $sql

if ($LASTEXITCODE -ne 0 -or [int]$active -ne 0) {
    throw 'Benchmark jobs are not quiescent'
}

Write-Host 'ACTIVE_JOBS=0'

$oldPid = [int]$manifest.applicationPid

$oldProcess = Get-CimInstance Win32_Process `
    -Filter "ProcessId = $oldPid"

if ($oldProcess) {

    if ($oldProcess.Name -ne 'java.exe' -or
        $oldProcess.CommandLine -notlike "*$jar*" -or
        $oldProcess.CommandLine -notlike "*--server.port=$($manifest.applicationPort)*") {
        throw 'Existing PID does not match benchmark application'
    }

    Write-Host "STOPPING_BENCHMARK_PID=$oldPid"

    Stop-Process -Id $oldPid

    Wait-Process -Id $oldPid `
        -Timeout 30 `
        -ErrorAction SilentlyContinue
}

$listener = @(
    Get-NetTCPConnection `
        -LocalPort $manifest.applicationPort `
        -State Listen `
        -ErrorAction SilentlyContinue
)

if ($listener.Count -gt 0) {
    throw 'Benchmark application port remains occupied'
}

$logDirectory = Join-Path $manifest.evidence `
    "$Label-startup-$([guid]::NewGuid().ToString('N'))"

New-Item $logDirectory -ItemType Directory |
    Out-Null

$environment = @{
    DOCGRID_DB_PORT = "$($manifest.databasePort)"
    DOCGRID_STORAGE_ROOT = "$($manifest.storage)"
    DOCGRID_DEV_PASSWORD = $settings.DOCGRID_DEV_PASSWORD
    DOCGRID_DB_RUNTIME_PASSWORD = $settings.DOCGRID_DB_RUNTIME_PASSWORD
    DOCGRID_DB_MIGRATION_PASSWORD = $settings.DOCGRID_DB_MIGRATION_PASSWORD
}

$previous = @{}

foreach ($name in $environment.Keys) {

    $previous[$name] = [Environment]::GetEnvironmentVariable(
        $name, 'Process'
    )

    [Environment]::SetEnvironmentVariable(
        $name, $environment[$name], 'Process'
    )
}

try {

    $arguments = @(
        '-jar'
        ('"{0}"' -f $jar)
        '--spring.profiles.active=dev'
        "--server.port=$($manifest.applicationPort)"
        '--docgrid.jobs.enabled=true'
        "--docgrid.jobs.workers=$Workers"
        "--docgrid.extraction.slots=$ExtractionSlots"
        "--docgrid.jobs.dispatch-interval=${DispatchIntervalMs}ms"
        "--spring.datasource.hikari.maximum-pool-size=$HikariPool"
    )

    if ($DiagnosticLogging) {
        $arguments += '--logging.level.com.codeforgelabs.docgrid.job.application=DEBUG'
    }

    $application = Start-Process `
        -FilePath (Get-Command java).Source `
        -ArgumentList $arguments `
        -WorkingDirectory (Join-Path $repo 'apps/backend') `
        -RedirectStandardOutput "$logDirectory/app.stdout.log" `
        -RedirectStandardError "$logDirectory/app.stderr.log" `
        -PassThru

} finally {

    foreach ($name in $previous.Keys) {

        [Environment]::SetEnvironmentVariable(
            $name, $previous[$name], 'Process'
        )
    }
}

$ready = $false

$timer = [Diagnostics.Stopwatch]::StartNew()

do {

    $application.Refresh()

    if ($application.HasExited) {
        throw "Application exited. Inspect $logDirectory"
    }

    try {

        $health = Invoke-RestMethod `
            "http://127.0.0.1:$($manifest.applicationPort)/actuator/health/readiness" `
            -TimeoutSec 5

        if ($health.status -eq 'UP') {
            $ready = $true
        }

    } catch {
        Start-Sleep -Milliseconds 500
    }

} while (-not $ready -and $timer.Elapsed.TotalSeconds -lt 60)

if (-not $ready) {

    Stop-Process -Id $application.Id `
        -ErrorAction SilentlyContinue

    throw "Application readiness failed. Inspect $logDirectory"
}

$manifest.applicationPid = $application.Id
$manifest.workers = $Workers
$manifest.extractionSlots = $ExtractionSlots
$manifest.hikariPool = $HikariPool
$manifest.dispatchIntervalMs = $DispatchIntervalMs

$manifest | Add-Member `
    -NotePropertyName activeConfiguration `
    -NotePropertyValue $Label `
    -Force

Copy-Item $manifestPath `
    "$logDirectory/previous-manifest.json"

[IO.File]::WriteAllText(
    $manifestPath,
    ($manifest | ConvertTo-Json -Depth 20),
    [Text.UTF8Encoding]::new($false)
)

Write-Host "`n===== ACTIVE CONFIGURATION ====="

[pscustomobject]@{
    label = $Label
    applicationPid = $application.Id
    workers = $Workers
    extractionSlots = $ExtractionSlots
    hikariPool = $HikariPool
    dispatchIntervalMs = $DispatchIntervalMs
    readiness = 'UP'
    artifactSha256 = $actualHash
} | Format-List

Write-Host 'RESULT=DG012_BENCHMARK_CONFIGURATION_READY'
