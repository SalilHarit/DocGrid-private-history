param(
    [ValidateRange(3, 1000)]
    [int]$JobsPerRun = 100,

    [ValidateRange(0, 10)]
    [int]$WarmupRuns = 1,

    [ValidateRange(1, 10)]
    [int]$MeasuredRuns = 3,

    [ValidatePattern('^[a-zA-Z0-9-]+$')]
    [string]$Label = 'B01',

    [int]$TimeoutSeconds = 600
)

$ErrorActionPreference = 'Stop'

Add-Type -AssemblyName System.Net.Http

$root = (
    Get-Content "$env:TEMP\DG012-active-benchmark.txt"
).Trim()

$manifest = Get-Content "$root\manifest.json" -Raw |
    ConvertFrom-Json

$settings = Get-Content $manifest.envFile -Raw |
    ConvertFrom-StringData

$appPid = [int]$manifest.applicationPid

$base = "http://127.0.0.1:$($manifest.applicationPort)"

$container = 'docgrid-dg012-benchmark-postgres-1'

$campaignId = [guid]::NewGuid().ToString('N')

$campaign = Join-Path $manifest.evidence `
    "$Label-$campaignId"

New-Item $campaign -ItemType Directory |
    Out-Null

$health = Invoke-RestMethod `
    "$base/actuator/health/readiness" `
    -TimeoutSec 10

if ($health.status -ne 'UP') {
    throw 'Application is not ready'
}

Get-Process -Id $appPid -ErrorAction Stop |
    Out-Null

$handler = [System.Net.Http.HttpClientHandler]::new()

$handler.CookieContainer = `
    [System.Net.CookieContainer]::new()

$http = [System.Net.Http.HttpClient]::new($handler)

$http.Timeout = [TimeSpan]::FromSeconds(30)

$basic = [Convert]::ToBase64String(
    [Text.Encoding]::ASCII.GetBytes(
        "user:$($settings.DOCGRID_DEV_PASSWORD)"
    )
)

$http.DefaultRequestHeaders.Authorization = `
    [System.Net.Http.Headers.AuthenticationHeaderValue]::new(
        'Basic', $basic
    )

function Read-JsonResponse($response, [int]$expected = 0) {

    try {
        $status = [int]$response.StatusCode

        if (-not $response.IsSuccessStatusCode) {
            throw "HTTP request failed: $status"
        }

        if ($expected -ne 0 -and $status -ne $expected) {
            throw "Unexpected HTTP status: $status"
        }

        $body = $response.Content.ReadAsStringAsync().GetAwaiter().GetResult()

        return ($body | ConvertFrom-Json)

    } finally {
        $response.Dispose()
    }
}

function New-BenchmarkPdf(
    [string]$path,
    [int]$pages
) {

    $encoding = [Text.Encoding]::ASCII

    $objects = New-Object `
        'System.Collections.Generic.List[string]'

    $kids = @(
        for ($i = 0; $i -lt $pages; $i++) {
            "$((4 + 2 * $i)) 0 R"
        }
    ) -join ' '

    $objects.Add(
        '<< /Type /Catalog /Pages 2 0 R >>'
    )

    $objects.Add(
        "<< /Type /Pages /Kids [$kids] /Count $pages >>"
    )

    $objects.Add(
        '<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>'
    )

    for ($i = 1; $i -le $pages; $i++) {

        $contentId = 5 + 2 * ($i - 1)

        $line = "DocGrid benchmark $pages pages page $i"

        $content = "BT /F1 12 Tf 72 720 Td ($line) Tj ET"

        $objects.Add(
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Resources << /Font << /F1 3 0 R >> >> /Contents $contentId 0 R >>"
        )

        $objects.Add(
            "<< /Length $($encoding.GetByteCount($content)) >>`nstream`n$content`nendstream"
        )
    }

    $builder = [Text.StringBuilder]::new()

    [void]$builder.Append("%PDF-1.4`n")

    $offsets = @(0)

    for ($i = 0; $i -lt $objects.Count; $i++) {

        $offsets += $builder.Length

        [void]$builder.Append(
            "$($i + 1) 0 obj`n$($objects[$i])`nendobj`n"
        )
    }

    $xref = $builder.Length

    [void]$builder.Append(
        "xref`n0 $($objects.Count + 1)`n"
    )

    [void]$builder.Append("0000000000 65535 f `n")

    foreach ($offset in ($offsets | Select-Object -Skip 1)) {

        [void]$builder.Append(
            ('{0:D10} 00000 n ' -f $offset) + "`n"
        )
    }

    [void]$builder.Append(
        "trailer`n<< /Size $($objects.Count + 1) /Root 1 0 R >>`n"
    )

    [void]$builder.Append(
        "startxref`n$xref`n%%EOF`n"
    )

    [IO.File]::WriteAllBytes(
        $path,
        $encoding.GetBytes($builder.ToString())
    )
}

function Upload-Fixture([int]$pages) {

    $file = Join-Path $campaign "fixture-$pages.pdf"

    New-BenchmarkPdf $file $pages

    $stream = [IO.File]::OpenRead($file)

    $multipart = `
        [System.Net.Http.MultipartFormDataContent]::new()

    try {

        $part = [System.Net.Http.StreamContent]::new($stream)

        $part.Headers.ContentType = `
            [System.Net.Http.Headers.MediaTypeHeaderValue]::new(
                'application/pdf'
            )

        $multipart.Add(
            $part,
            'file',
            "fixture-$pages.pdf"
        )

        $response = $http.PostAsync(
            "$base/api/v1/documents",
            $multipart
        ).GetAwaiter().GetResult()

        $document = Read-JsonResponse $response

        $hash = (Get-FileHash $file -Algorithm SHA256).Hash.ToLowerInvariant()

        if ($document.sha256 -ne $hash) {
            throw 'Fixture hash mismatch'
        }

        if ([long]$document.sizeBytes -ne (Get-Item $file).Length) {
            throw 'Fixture size mismatch'
        }

        return [pscustomobject]@{
            pages = $pages
            documentId = ([guid]$document.id).ToString()
            versionId = ([guid]$document.versionId).ToString()
            bytes = [long]$document.sizeBytes
            sha256 = $hash
        }

    } finally {
        $multipart.Dispose()
        $stream.Dispose()
    }
}

function Submit-Job($fixture, [string]$key) {

    $request = [System.Net.Http.HttpRequestMessage]::new(
        [System.Net.Http.HttpMethod]::Post,
        "$base/api/v1/jobs"
    )

    try {

        $request.Headers.Add('Idempotency-Key', $key)

        $body = @{
            versionId = $fixture.versionId
            type = 'EXTRACT_TEXT'
        } | ConvertTo-Json -Compress

        $request.Content = `
            [System.Net.Http.StringContent]::new(
                $body,
                [Text.Encoding]::UTF8,
                'application/json'
            )

        $timer = [Diagnostics.Stopwatch]::StartNew()

        $response = $http.SendAsync($request).GetAwaiter().GetResult()

        $job = Read-JsonResponse $response 202

        $timer.Stop()

        if ($job.versionId -ne $fixture.versionId) {
            throw 'Submitted job version mismatch'
        }

        return [pscustomobject]@{
            jobId = ([guid]$job.id).ToString()
            documentId = $fixture.documentId
            versionId = $fixture.versionId
            pages = $fixture.pages
            key = $key
            submissionMs = [math]::Round(
                $timer.Elapsed.TotalMilliseconds, 3
            )
        }

    } finally {
        $request.Dispose()
    }
}

function Read-DatabaseJobs($submitted) {

    $ids = (
        $submitted | ForEach-Object {
            "'$(([guid]$_.jobId).ToString())'"
        }
    ) -join ','

    $sql = @"
COPY (
    SELECT
        j.id AS job_id,
        j.document_id,
        j.version_id,
        j.state,
        j.attempt_count,
        j.error_code,
        j.lease_token,
        j.lease_until,
        j.result_key,
        COUNT(a.id) AS attempt_rows,
        COUNT(a.id) FILTER (
            WHERE a.outcome = 'RUNNING'
        ) AS active_attempts,
        COUNT(a.id) FILTER (
            WHERE a.outcome = 'SUCCEEDED'
        ) AS successful_attempts,
        ROUND(
            EXTRACT(EPOCH FROM (
                MIN(a.started_at) - j.created_at
            )) * 1000, 3
        ) AS queue_ms,
        ROUND(
            SUM(EXTRACT(EPOCH FROM (
                a.ended_at - a.started_at
            ))) * 1000, 3
        ) AS attempt_ms,
        ROUND(
            EXTRACT(EPOCH FROM (
                MAX(a.ended_at) - j.created_at
            )) * 1000, 3
        ) AS lifecycle_ms
    FROM docgrid.processing_job j
    LEFT JOIN docgrid.job_attempt a
        ON a.job_id = j.id
    WHERE j.id IN ($ids)
    GROUP BY j.id
    ORDER BY j.id
) TO STDOUT WITH CSV HEADER;
"@

    $output = docker exec $container psql `
        -X -q -U docgrid -d docgrid `
        -v ON_ERROR_STOP=1 -c $sql

    if ($LASTEXITCODE -ne 0) {
        throw 'Database observation failed'
    }

    return @($output | ConvertFrom-Csv)
}

function Get-Percentile($values, [double]$p) {

    $sorted = @(
        $values |
            ForEach-Object { [double]$_ } |
            Sort-Object
    )

    if ($sorted.Count -eq 0) {
        return $null
    }

    $index = [math]::Max(
        0,
        [math]::Ceiling($p * $sorted.Count) - 1
    )

    return [math]::Round($sorted[$index], 3)
}

function Test-JobResult($job, $submission) {

    if ($job.state -ne 'SUCCEEDED') {
        return "Terminal state: $($job.state)"
    }

    if ($job.document_id -ne $submission.documentId -or
        $job.version_id -ne $submission.versionId) {
        return 'Database identity mismatch'
    }

    if ($job.lease_token -or $job.lease_until -or
        [int]$job.active_attempts -ne 0) {
        return 'Terminal lease or attempt remains active'
    }

    if ([int]$job.successful_attempts -ne 1 -or
        [int]$job.attempt_rows -ne [int]$job.attempt_count) {
        return 'Attempt history mismatch'
    }

    if (-not $job.result_key.StartsWith(
        "job-results/$($job.job_id)/"
    )) {
        return 'Invalid result key'
    }

    $storageRoot = [IO.Path]::GetFullPath(
        $manifest.storage
    ).TrimEnd('\', '/') + '\'

    $resultPath = [IO.Path]::GetFullPath(
        (Join-Path $storageRoot $job.result_key)
    )

    if (-not $resultPath.StartsWith(
        $storageRoot,
        [StringComparison]::OrdinalIgnoreCase
    )) {
        return 'Result path escaped storage root'
    }

    if (-not (Test-Path $resultPath -PathType Leaf)) {
        return 'Result file missing'
    }

    $result = Get-Content $resultPath -Raw |
        ConvertFrom-Json

    if ($result.jobId -ne $submission.jobId -or
        $result.documentId -ne $submission.documentId -or
        $result.outcome -ne 'EXTRACTED') {
        return 'Result envelope mismatch'
    }

    $expected = @(
        for ($i = 1; $i -le $submission.pages; $i++) {
            "DocGrid benchmark $($submission.pages) pages page $i"
        }
    ) -join ' '

    $actual = ($result.text -replace '\s+', ' ').Trim()

    if ($actual -cne $expected) {
        return 'Extracted text mismatch'
    }

    return 'PASS'
}

function Invoke-BenchmarkRun(
    [string]$runName,
    [bool]$warmup,
    $fixtures
) {

    $directory = Join-Path $campaign $runName

    New-Item $directory -ItemType Directory |
        Out-Null

    $submitted = @()

    $processStart = Get-Process -Id $appPid

    $cpuStart = $processStart.CPU

    $peakWorkingSet = $processStart.WorkingSet64

    $peakPrivate = $processStart.PrivateMemorySize64

    $batch = [Diagnostics.Stopwatch]::StartNew()

    try {
        for ($i = 0; $i -lt $JobsPerRun; $i++) {

            $fixture = $fixtures[$i % $fixtures.Count]

            $key = "dg012-$campaignId-$runName-$i"

            $submitted += Submit-Job $fixture $key

            if (($i + 1) % 10 -eq 0) {

                Write-Host "SUBMITTED=$($i + 1)/$JobsPerRun"

                $sample = Get-Process -Id $appPid

                $peakWorkingSet = [math]::Max(
                    $peakWorkingSet, $sample.WorkingSet64
                )

                $peakPrivate = [math]::Max(
                    $peakPrivate, $sample.PrivateMemorySize64
                )
            }
        }
    } finally {

        $submitted | Export-Csv `
            "$directory/submissions.csv" `
            -NoTypeInformation
    }

    $submissionBatchMs = $batch.Elapsed.TotalMilliseconds

    if (@($submitted.jobId | Sort-Object -Unique).Count -ne
        $JobsPerRun) {
        throw 'Job identity collision'
    }

    do {

        $rows = @(Read-DatabaseJobs $submitted)

        $terminal = @(
            $rows | Where-Object {
                $_.state -in @(
                    'SUCCEEDED', 'FAILED', 'CANCELLED'
                )
            }
        ).Count

        $sample = Get-Process -Id $appPid

        $peakWorkingSet = [math]::Max(
            $peakWorkingSet, $sample.WorkingSet64
        )

        $peakPrivate = [math]::Max(
            $peakPrivate, $sample.PrivateMemorySize64
        )

        if ($terminal -eq $JobsPerRun) {
            break
        }

        if ($batch.Elapsed.TotalSeconds -ge $TimeoutSeconds) {

            $rows | Export-Csv `
                "$directory/timeout-jobs.csv" `
                -NoTypeInformation

            throw 'Benchmark completion timeout'
        }

        Write-Host "TERMINAL=$terminal/$JobsPerRun"

        Start-Sleep -Milliseconds 500

    } while ($true)

    $batch.Stop()

    $processEnd = Get-Process -Id $appPid

    $cpuSeconds = $processEnd.CPU - $cpuStart

    $rows | Export-Csv `
        "$directory/database-jobs.csv" `
        -NoTypeInformation

    $index = @{}

    foreach ($submission in $submitted) {
        $index[$submission.jobId] = $submission
    }

    $metrics = @(
        foreach ($job in $rows) {

            $submission = $index[$job.job_id]

            try {
                $correctness = Test-JobResult $job $submission
            } catch {
                $correctness = $_.Exception.Message
            }

            [pscustomobject]@{
                jobId = $job.job_id
                pages = $submission.pages
                state = $job.state
                attempts = [int]$job.attempt_count
                submissionMs = $submission.submissionMs
                queueMs = $job.queue_ms
                attemptMs = $job.attempt_ms
                lifecycleMs = $job.lifecycle_ms
                correctness = $correctness
            }
        }
    )

    $metrics | Export-Csv `
        "$directory/job-metrics.csv" `
        -NoTypeInformation

    $successful = @(
        $metrics | Where-Object state -eq 'SUCCEEDED'
    )

    $verified = @(
        $metrics | Where-Object correctness -eq 'PASS'
    ).Count

    $retryAttempts = (
        $metrics | ForEach-Object {
            [math]::Max(0, $_.attempts - 1)
        } | Measure-Object -Sum
    ).Sum

    $summary = [pscustomobject]@{
        label = $Label
        run = $runName
        warmup = $warmup
        workers = $manifest.workers
        extractionSlots = $manifest.extractionSlots
        hikariPool = $manifest.hikariPool
        dispatchIntervalMs = $manifest.dispatchIntervalMs
        submitted = $submitted.Count
        succeeded = $successful.Count
        failed = @(
            $metrics | Where-Object state -eq 'FAILED'
        ).Count
        cancelled = @(
            $metrics | Where-Object state -eq 'CANCELLED'
        ).Count
        verified = $verified
        retryAttempts = $retryAttempts
        submissionBatchMs = [math]::Round(
            $submissionBatchMs, 3
        )
        batchMakespanSeconds = [math]::Round(
            $batch.Elapsed.TotalSeconds, 3
        )
        jobsPerSecond = [math]::Round(
            $successful.Count / $batch.Elapsed.TotalSeconds,
            3
        )
        submissionP50Ms = Get-Percentile $metrics.submissionMs 0.50
        submissionP95Ms = Get-Percentile $metrics.submissionMs 0.95
        queueP50Ms = Get-Percentile $successful.queueMs 0.50
        queueP95Ms = Get-Percentile $successful.queueMs 0.95
        attemptP50Ms = Get-Percentile $successful.attemptMs 0.50
        attemptP95Ms = Get-Percentile $successful.attemptMs 0.95
        lifecycleP50Ms = Get-Percentile $successful.lifecycleMs 0.50
        lifecycleP95Ms = Get-Percentile $successful.lifecycleMs 0.95
        jvmCpuSeconds = [math]::Round($cpuSeconds, 3)
        sampledPeakWorkingSetMiB = [math]::Round(
            $peakWorkingSet / 1MB, 2
        )
        sampledPeakPrivateMiB = [math]::Round(
            $peakPrivate / 1MB, 2
        )
    }

    $summary | Export-Csv `
        "$directory/summary.csv" `
        -NoTypeInformation

    $summary | Format-List | Out-Host

    if ($verified -ne $JobsPerRun) {

        $metrics |
            Where-Object correctness -ne 'PASS' |
            Format-Table -AutoSize |
            Out-Host

        throw 'Benchmark result verification failed'
    }

    return $summary
}

try {

    $csrf = Read-JsonResponse (
        $http.GetAsync("$base/api/v1/csrf").GetAwaiter().GetResult()
    )

    $http.DefaultRequestHeaders.Add(
        $csrf.headerName, $csrf.token
    )

    Write-Host "`n===== GENERATING CORPUS ====="

    $fixtures = @(
        Upload-Fixture 1
        Upload-Fixture 10
        Upload-Fixture 100
    )

    $fixtures | Export-Csv `
        "$campaign/corpus.csv" `
        -NoTypeInformation

    $fixtures | Format-Table -AutoSize

    $summaries = @()

    for ($i = 1; $i -le $WarmupRuns; $i++) {

        Write-Host "`n===== WARMUP $i ====="

        $summaries += Invoke-BenchmarkRun `
            "warmup-$i" $true $fixtures
    }

    for ($i = 1; $i -le $MeasuredRuns; $i++) {

        Write-Host "`n===== MEASURED RUN $i ====="

        $summaries += Invoke-BenchmarkRun `
            "measured-$i" $false $fixtures
    }

    $summaries | Export-Csv `
        "$campaign/campaign-summary.csv" `
        -NoTypeInformation

    Write-Host "`n===== MEASURED RESULTS ====="

    $summaries |
        Where-Object { -not $_.warmup } |
        Format-Table `
            run, submitted, succeeded, verified,
            jobsPerSecond, queueP95Ms,
            attemptP95Ms, lifecycleP95Ms `
            -AutoSize

    Write-Host "`nEVIDENCE=$campaign"

    Write-Host 'RESULT=DG012_BENCHMARK_CAMPAIGN_VERIFIED' `
        -ForegroundColor Green

} finally {
    $http.Dispose()
}
