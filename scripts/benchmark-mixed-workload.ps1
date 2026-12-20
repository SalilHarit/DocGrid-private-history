param(
    [int]$Clients = 3,
    [int]$Cycles = 15,
    [int]$BackgroundJobs = 200,
    [string]$CorpusDirectory = ''
)

$ErrorActionPreference = 'Stop'

$repo = (git rev-parse --show-toplevel).Trim()

$root = (
    Get-Content "$env:TEMP\DG012-active-benchmark.txt"
).Trim()

$manifest = Get-Content "$root\manifest.json" -Raw |
    ConvertFrom-Json

$container = 'docgrid-dg012-benchmark-postgres-1'

if ([string]::IsNullOrWhiteSpace($CorpusDirectory)) {

    $candidate = Get-ChildItem $manifest.evidence `
        -Directory -Filter 'B08-fixed-*' |
        Where-Object {
            (Test-Path (Join-Path $_.FullName 'corpus.csv')) -and
            (Test-Path (Join-Path $_.FullName 'fixture-100.pdf'))
        } |
        Sort-Object LastWriteTime -Descending |
        Select-Object -First 1

    if (-not $candidate) {
        throw 'No validated corpus directory found'
    }

    $CorpusDirectory = $candidate.FullName
}

$corpusDirectory = (Resolve-Path $CorpusDirectory).Path

$fixture = Import-Csv "$corpusDirectory/corpus.csv" |
    Where-Object { [int]$_.pages -eq 100 }

$pdf = Join-Path $corpusDirectory 'fixture-100.pdf'

if (-not $fixture -or -not (Test-Path $pdf)) {
    throw 'Validated corpus fixture missing'
}

if ((Get-FileHash $pdf -Algorithm SHA256).Hash -ne
    $fixture.sha256) {
    throw 'Corpus hash mismatch'
}

$evidence = Join-Path $manifest.evidence `
    "mixed-workload-$([guid]::NewGuid().ToString('N'))"

New-Item $evidence -ItemType Directory |
    Out-Null

function Get-ActiveJobs {

    $sql = "SELECT count(*) FROM docgrid.processing_job WHERE state IN ('QUEUED','RUNNING','RETRY_WAIT','CANCEL_REQUESTED');"

    $count = docker exec $container psql `
        -X -q -t -A -U docgrid -d docgrid `
        -v ON_ERROR_STOP=1 -c $sql

    if ($LASTEXITCODE -ne 0) {
        throw 'Active job query failed'
    }

    return [int]$count
}

$foregroundClient = {

    param(
        $manifestPath,
        $fixture,
        $pdf,
        $phase,
        $clientNumber,
        $cycles,
        $output
    )

    $ErrorActionPreference = 'Stop'

    Add-Type -AssemblyName System.Net.Http

    $manifest = Get-Content $manifestPath -Raw |
        ConvertFrom-Json

    $settings = Get-Content $manifest.envFile -Raw |
        ConvertFrom-StringData

    $base = "http://127.0.0.1:$($manifest.applicationPort)"

    $basic = [Convert]::ToBase64String(
        [Text.Encoding]::ASCII.GetBytes(
            "user:$($settings.DOCGRID_DEV_PASSWORD)"
        )
    )

    $handler = [System.Net.Http.HttpClientHandler]::new()

    $handler.CookieContainer = [Net.CookieContainer]::new()

    $http = [System.Net.Http.HttpClient]::new($handler)

    $http.Timeout = [TimeSpan]::FromSeconds(30)

    $http.DefaultRequestHeaders.Authorization = `
        [System.Net.Http.Headers.AuthenticationHeaderValue]::new(
            'Basic', $basic
        )

    $sha = [Security.Cryptography.SHA256]::Create()

    $pdfBytes = [IO.File]::ReadAllBytes($pdf)

    $documentId = ([guid]$fixture.documentId).ToString()

    $expectedText = @(
        for ($i = 1; $i -le 100; $i++) {
            "DocGrid benchmark 100 pages page $i"
        }
    ) -join ' '

    try {

        $csrfResponse = $http.GetAsync(
            "$base/api/v1/csrf"
        ).GetAwaiter().GetResult()

        try {

            $csrfResponse.EnsureSuccessStatusCode() |
                Out-Null

            $csrf = $csrfResponse.Content.ReadAsStringAsync().GetAwaiter().GetResult() |
                ConvertFrom-Json

            $http.DefaultRequestHeaders.Add(
                $csrf.headerName,
                $csrf.token
            )

        } finally {
            $csrfResponse.Dispose()
        }

        for ($cycle = 1; $cycle -le $cycles; $cycle++) {

            foreach ($operation in @(
                'METADATA', 'DOWNLOAD', 'EXTRACT', 'UPLOAD'
            )) {

                $response = $null
                $body = $null
                $status = 0
                $verdict = 'ERROR'
                $message = ''

                $started = [DateTime]::UtcNow

                $timer = [Diagnostics.Stopwatch]::StartNew()

                try {

                    switch ($operation) {

                        'METADATA' {

                            $response = $http.GetAsync(
                                "$base/api/v1/documents/$documentId"
                            ).GetAwaiter().GetResult()
                        }

                        'DOWNLOAD' {

                            $response = $http.GetAsync(
                                "$base/api/v1/documents/$documentId/content"
                            ).GetAwaiter().GetResult()
                        }

                        'EXTRACT' {

                            $body = [System.Net.Http.StringContent]::new('')

                            $response = $http.PostAsync(
                                "$base/api/v1/documents/$documentId/extract-text",
                                $body
                            ).GetAwaiter().GetResult()
                        }

                        'UPLOAD' {

                            $body = [System.Net.Http.MultipartFormDataContent]::new()

                            $part = [System.Net.Http.ByteArrayContent]::new(
                                $pdfBytes
                            )

                            $part.Headers.ContentType = `
                                [System.Net.Http.Headers.MediaTypeHeaderValue]::new(
                                    'application/pdf'
                                )

                            $body.Add(
                                $part,
                                'file',
                                "mixed-$phase-$clientNumber-$cycle.pdf"
                            )

                            $response = $http.PostAsync(
                                "$base/api/v1/documents",
                                $body
                            ).GetAwaiter().GetResult()
                        }
                    }

                    $status = [int]$response.StatusCode

                    $bytes = $response.Content.ReadAsByteArrayAsync().GetAwaiter().GetResult()

                    $timer.Stop()

                    if ($operation -eq 'EXTRACT' -and
                        $status -eq 503) {

                        $problem = [Text.Encoding]::UTF8.GetString($bytes) |
                            ConvertFrom-Json

                        if ($problem.detail -notlike
                            '*Extraction capacity is temporarily unavailable*') {

                            throw 'Unexpected extraction service failure'
                        }

                        $verdict = 'CAPACITY_REJECTED'

                    } elseif (-not $response.IsSuccessStatusCode) {

                        throw "Unexpected HTTP status $status"

                    } elseif ($operation -eq 'DOWNLOAD') {

                        $hash = [BitConverter]::ToString(
                            $sha.ComputeHash($bytes)
                        ).Replace('-', '').ToLowerInvariant()

                        if ($hash -ne $fixture.sha256) {
                            throw 'Downloaded content hash mismatch'
                        }

                        $verdict = 'PASS'

                    } else {

                        $json = [Text.Encoding]::UTF8.GetString($bytes) |
                            ConvertFrom-Json

                        switch ($operation) {

                            'METADATA' {

                                if ($json.id -ne $documentId -or
                                    $json.sha256 -ne $fixture.sha256) {

                                    throw 'Metadata mismatch'
                                }
                            }

                            'EXTRACT' {

                                if ($json.documentId -ne $documentId -or
                                    $json.outcome -ne 'EXTRACTED' -or
                                    ($json.text -replace '\s+', ' ').Trim() -cne $expectedText) {

                                    throw 'Extracted content mismatch'
                                }
                            }

                            'UPLOAD' {

                                if (-not $json.id -or
                                    -not $json.versionId -or
                                    $json.sha256 -ne $fixture.sha256 -or
                                    [long]$json.sizeBytes -ne $pdfBytes.Length) {

                                    throw 'Upload result mismatch'
                                }
                            }
                        }

                        $verdict = 'PASS'
                    }

                } catch {

                    $message = $_.Exception.Message

                } finally {

                    $timer.Stop()

                    if ($response) {
                        $response.Dispose()
                    }

                    if ($body) {
                        $body.Dispose()
                    }

                    [pscustomobject]@{
                        phase = $phase
                        client = $clientNumber
                        cycle = $cycle
                        operation = $operation
                        startedUtc = $started.ToString('o')
                        elapsedMs = [math]::Round(
                            $timer.Elapsed.TotalMilliseconds, 3
                        )
                        status = $status
                        verdict = $verdict
                        message = $message
                    } | Export-Csv $output `
                        -Append -NoTypeInformation
                }
            }
        }

    } finally {

        $sha.Dispose()
        $http.Dispose()
    }
}

function Invoke-ForegroundPhase([string]$phase, [int]$count) {

    $directory = Join-Path $evidence $phase

    New-Item $directory -ItemType Directory |
        Out-Null

    $before = Get-ActiveJobs

    Write-Host "PHASE=$phase ACTIVE_JOBS_BEFORE=$before"

    $jobs = @(
        foreach ($i in 1..$Clients) {

            $output = Join-Path $directory "client-$i.csv"

            Start-Job `
                -ScriptBlock $foregroundClient `
                -ArgumentList @(
                    "$root/manifest.json",
                    $fixture,
                    $pdf,
                    $phase,
                    $i,
                    $count,
                    $output
                )
        }
    )

    Wait-Job -Job $jobs -Timeout 300 |
        Out-Null

    foreach ($job in $jobs) {

        if ($job.State -ne 'Completed') {

            Receive-Job $job -ErrorAction Continue

            throw "Foreground client did not complete"
        }

        Receive-Job $job -ErrorAction Stop

        Remove-Job $job
    }

    $after = Get-ActiveJobs

    Write-Host "PHASE=$phase ACTIVE_JOBS_AFTER=$after"

    $rows = @(
        Get-ChildItem $directory -Filter 'client-*.csv' |
            ForEach-Object {
                Import-Csv $_.FullName
            }
    )

    if ($rows.Count -ne ($Clients * $count * 4)) {
        throw 'Unexpected foreground request count'
    }

    $rows | Export-Csv `
        "$directory/requests.csv" -NoTypeInformation

    if (@($rows | Where-Object verdict -eq 'ERROR').Count -gt 0) {

        $rows |
            Where-Object verdict -eq 'ERROR' |
            Format-Table operation, status, message -AutoSize |
            Out-Host

        throw 'Unexpected foreground errors'
    }

    if ($phase -eq 'mixed' -and
        ($before -le 0 -or $after -le 0)) {

        throw 'Sustained background overlap was not established'
    }

    return $rows
}

function Summarize-Phase($rows) {

    foreach ($group in ($rows | Group-Object operation)) {

        $passed = @(
            $group.Group |
                Where-Object verdict -eq 'PASS'
        )

        $times = @(
            $passed |
                ForEach-Object { [double]$_.elapsedMs } |
                Sort-Object
        )

        $p95 = $null

        if ($times.Count -gt 0) {

            $index = [math]::Ceiling(
                0.95 * $times.Count
            ) - 1

            $p95 = $times[$index]
        }

        [pscustomobject]@{
            phase = $group.Group[0].phase
            operation = $group.Name
            requests = $group.Count
            succeeded = $passed.Count
            capacityRejected = @(
                $group.Group |
                    Where-Object verdict -eq 'CAPACITY_REJECTED'
            ).Count
            successP95Ms = $p95
            successMaxMs = if ($times.Count -gt 0) {
                $times[-1]
            } else {
                $null
            }
        }
    }
}

if ((Get-ActiveJobs) -ne 0) {
    throw 'Benchmark queue is not empty'
}

Write-Host "`n===== FOREGROUND WARMUP ====="

Invoke-ForegroundPhase 'warmup' 2 |
    Out-Null

Write-Host "`n===== FOREGROUND-ONLY BASELINE ====="

$baseline = @(
    Invoke-ForegroundPhase 'baseline' $Cycles
)

Write-Host "`n===== STARTING BACKGROUND WORKLOAD ====="

$background = Start-Job `
    -ArgumentList $repo, $BackgroundJobs `
    -ScriptBlock {

        param($repo, $count)

        $ErrorActionPreference = 'Stop'

        Set-Location $repo

        & "$repo/scripts/benchmark-jobs.ps1" `
            -JobsPerRun $count `
            -WarmupRuns 0 `
            -MeasuredRuns 1 `
            -Label MIXED-background `
            -TimeoutSeconds 600
    }

try {

    $timer = [Diagnostics.Stopwatch]::StartNew()

    do {

        $active = Get-ActiveJobs

        if ($active -ge 15) {
            break
        }

        if ($background.State -ne 'Running' -or
            $timer.Elapsed.TotalSeconds -gt 180) {

            throw 'Background workload did not establish backlog'
        }

        Start-Sleep -Milliseconds 500

    } while ($true)

    Write-Host "BACKGROUND_BACKLOG=$active"

    Write-Host "`n===== MIXED FOREGROUND WORKLOAD ====="

    $mixed = @(
        Invoke-ForegroundPhase 'mixed' $Cycles
    )

} finally {

    Wait-Job $background -Timeout 650 |
        Out-Null

    Receive-Job $background -ErrorAction Stop |
        Out-Host

    if ($background.State -ne 'Completed') {
        throw 'Background benchmark failed'
    }

    Remove-Job $background
}

if ((Get-ActiveJobs) -ne 0) {
    throw 'Background queue has not drained'
}

$summary = @(
    Summarize-Phase $baseline
    Summarize-Phase $mixed
)

$summary | Export-Csv `
    "$evidence/mixed-summary.csv" `
    -NoTypeInformation

Write-Host "`n===== MIXED WORKLOAD RESULTS ====="

$summary | Format-Table -AutoSize

Write-Host "EVIDENCE=$evidence"

Write-Host 'RESULT=DG012_MIXED_WORKLOAD_VERIFIED' `
    -ForegroundColor Green
