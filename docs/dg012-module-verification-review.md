# DG-012: Module verification and contention baseline

Date: 2026-12-20

Status: Implementation verification recorded; owner acceptance pending.

Milestone: M05

Requirements: NFR-09 / T14.
Supporting evidence: NFR-01 and NFR-02.

## 1. Problem

The application needs enforceable module boundaries and a
measured resource contention baseline before independently
deployable workers or message brokers are introduced.

The existing asynchronous implementation also required
verification against realistic database timestamp behavior.

## 2. Architecture verification

ArchUnit 1.4.1 is used as a test-only dependency.

Initial architecture checks:

- Six rules passed and two failed.
- Eight prohibited dependency references were identified.
- A document-storage-document dependency cycle existed.

The result publication boundary was refactored so storage
owns its result-content representation rather than depending
on a document application type.

Final architecture checks:

- Eight of eight architecture rules passed.
- Zero prohibited references under the implemented rules.
- The identified dependency cycle was removed.

No broker, Redis dependency or independent service was added.

## 3. Experimental environment

- AMD Ryzen 5 8600G: 6 physical cores, 12 logical processors.
- Windows host with approximately 15.12 GiB RAM.
- Eclipse Temurin Java 21.0.10.
- Docker Linux engine with approximately 7.32 GiB RAM.
- PostgreSQL 17.12 in a dedicated benchmark container.
- Database resource limits: one CPU and 512 MiB memory.
- Synthetic native-text PDFs containing 1, 10 and 100 pages.
- Repeated jobs referencing the synthetic corpus.
- Authenticated loopback HTTP requests.
- Serial background job submission.

These are local development experiments, not production
capacity measurements.

## 4. Initial configuration matrix

| Run | Workers | Extraction slots | DB pool | Poll ms | Jobs/sec |
|---|---:|---:|---:|---:|---:|
| B01 | 1 | 1 | 5 | 500 | 1.938 |
| B02 | 2 | 2 | 5 | 500 | 3.871 |
| B03 | 4 | 4 | 5 | 500 | 7.388 |
| B04 | 6 | 6 | 5 | 500 | 10.642 |
| B05 | 6 | 2 | 5 | 500 | 3.849 |
| B06 | 6 | 6 | 2 | 500 | 10.532 |
| B07 | 6 | 6 | 10 | 500 | 10.599 |
| B08 | 1 | 1 | 5 | 50 | 3.697 |

Each configuration included one warmup and three measured
runs of 100 jobs.

Reported throughput excludes warmup and is calculated as
total successful measured jobs divided by aggregate measured
batch makespan.

All 3,200 jobs completed with verified results.
One unexpected retry occurred in B08.

B01 to B04:

- Throughput increased 5.49 times.
- Observed scaling efficiency relative to worker count: 91.5%.
- Median per-run queue P95 fell from 42.455 to 2.816 seconds.
- Queue latency reduction: approximately 93.4%.
- Attempt P95 increased from 28.308 to 33.478 milliseconds.

Polling and extraction admission limits materially influenced
throughput in this synthetic workload.

## 5. Discovered timestamp defect

Two benchmark campaigns observed unexpected lease expiry
and eventual successful retry.

PostgreSQL rejected heartbeat and completion updates under
processing_job_timestamp_check.

The attempted database timestamps were approximately 478
and 481 milliseconds earlier than the stored creation timestamps.

Observed lifecycle durations were approximately 63.496
and 64.212 seconds.

The database clock regression is established by the recorded
timestamps. The underlying cause of the clock step remains
unconfirmed.

### Remediation

Job lifecycle updates preserve nondecreasing persisted
timestamps using GREATEST with the existing timestamp.

Attempt start and end timestamps preserve chronology.

Existing database constraints remain intact.
Applied Flyway migrations were not modified.

Lease expiry and retry eligibility still use the database
wall clock. Timestamp clamping does not provide a monotonic
lease clock and may affect duration interpretation.

### Regression evidence

Nine deterministic PostgreSQL regression cases reproduced
the constraint defect before remediation and passed afterward.

- Lifecycle regression: 44 tests passed.
- Full working-tree regression: 274 tests across 31 classes.
- Failures, errors and skipped tests: zero.
- Clean build duration: approximately 190 seconds.

Further wall-clock discontinuity and recovery-policy
experiments remain future obligations.

## 6. Post-remediation benchmark

B08-fixed used one worker, one extraction slot, five
database connections and a 50 ms polling interval.

- 600 jobs verified, including 100 warmup jobs.
- Five measured runs of 100 jobs.
- Zero unexpected retries.
- Aggregate measured throughput: 15.297 jobs/sec.
- Median per-run lifecycle P95: 96.754 ms.

The result is a 7.89-fold throughput difference relative
to B01, across different configurations and application
artifact generations.

It is not an isolated measurement of the timestamp fix.

## 7. Connection-pool contention

Six workers and six extraction slots, 500 ms polling.

| Pool | Jobs/sec | Mean acquisition ms | Mean usage ms |
|---|---:|---:|---:|
| 2 | 10.216 | 2.365 | 4.118 |
| 5 | 10.752 | 0.053 | 4.384 |
| 10 | 10.693 | 0.059 | 4.461 |

All 1,200 jobs across these campaigns completed with
verified results and no retries.

The five-connection configuration reduced mean acquisition
time by approximately 97.8% relative to two connections.

Increasing the pool to ten did not produce a meaningful
throughput improvement in this experiment.

No pending pool acquisitions or database lock waiters were
observed at the sampling points. Inter-sample contention
cannot be excluded.

Five connections are preferred for this benchmark baseline,
not established as universally optimal.

## 8. JVM profiling

JDK Flight Recorder was used for bounded profiling runs.

Five-connection configuration:

- 119 garbage collections observed.
- Aggregate GC pause time: 130.746 milliseconds.
- Maximum per-GC pause sum: 6.049 milliseconds.
- Peak sampled working set: 387.25 MiB.
- First and last observed post-GC heap: 33.18 and 39.52 MiB.

Execution samples contained substantial cryptographic
password-verification activity.

Repeated HTTP Basic authentication is a candidate
submission bottleneck. This is a profiling observation,
not a causal isolation experiment.

PDFBox font-mapper contention was also observed.

Allocation samples are weighted allocation estimates,
not retained-heap measurements.

The experiments do not establish absence of memory leaks,
long-duration memory stability or native-memory bounds.

Authentication was not weakened to improve throughput.

## 9. Mixed foreground/background workload

Configuration:

- Two workers.
- Two extraction slots.
- Five database connections.
- 500 ms polling interval.
- Three foreground clients and fifteen cycles per client.
- Forty-five requests per operation per measured phase.

| Operation | Baseline P95 ms | Mixed P95 ms |
|---|---:|---:|
| Metadata | 68.092 | 76.777 |
| Download | 71.634 | 76.764 |
| Extraction | 80.767 | 81.918 |
| Upload | 101.986 | 105.800 |

- 360 measured foreground requests succeeded.
- Zero measured foreground failures or capacity rejections.
- Background backlog was established.
- All 200 background jobs completed and were verified.
- Zero background retries.
- Background makespan: 52.92 seconds.
- Background throughput: 3.779 jobs/sec.
- Background queue P95: 37.604 seconds.
- Background attempt P95: 49.160 milliseconds.
- Background lifecycle P95: 37.627 seconds.
- Peak sampled JVM working set: 405.36 MiB.
- Peak sampled JVM private memory: 445.43 MiB.

The largest observed foreground P95 increase was 12.75%
for metadata requests.

Forced API saturation was not observed. Existing bounded
admission tests provide separate deterministic coverage.

## 10. Consolidated benchmark evidence

| Campaign | Jobs verified | Unexpected extra attempts |
|---|---:|---:|
| Initial configuration matrix | 3200 | 1 |
| Pre-fix diagnostic campaign | 600 | 1 |
| Post-fix campaign | 600 | 0 |
| Connection-pool profiling | 1200 | 0 |
| Mixed background workload | 200 | 0 |
| Total | 5800 | 2 |

The totals include campaign warmups where applicable and
exclude smoke and harness-validation executions.

All 2,000 jobs in the listed post-fix campaigns completed
without unexpected extra attempts.

Pre-fix benchmark jar SHA-256:

7D6AD3C0346E658DC6FE2594A30792AD11839D83EF1D495A9A619E0FF7EF82C8

Post-fix benchmark jar SHA-256:

C77F090444DCD1556ABDEA48EA43C29B4F0F788A0762633314214D52C0DC88CE

## 11. Reproduction and evidence handling

Use the isolated benchmark database and synthetic storage
with the local benchmark manifest.

Scripts:

- scripts/benchmark-jobs.ps1
- scripts/start-benchmark-configuration.ps1
- scripts/benchmark-mixed-workload.ps1
- scripts/verify-backend.ps1

Relevant evidence includes corpus hashes, per-job metrics,
campaign summaries, resource samples and attempt histories.

Raw JFR files, environment files, credentials and local
application logs remain private and are not committed.

The mixed-workload harness accepts an explicit corpus
directory. Its portability amendment was made after the
recorded mixed-workload experiment.

## 12. Remaining limitations

- Synthetic, small native-text workload and serial producer.
- Polling delay influences queue latency.
- Admission limits remain process-local.
- No independent worker failure-domain verification.
- No cluster-wide concurrency guarantee.
- No long-duration memory or production-scale capacity test.
- No hard parser execution deadline.
- Clock discontinuities can still influence leases.
- Earlier intermittent row-lock failure has not been
  conclusively attributed to the timestamp defect.
- CI-01 remains deferred pending owner acceptance.
- FR-007, NFR-01 and NFR-02 remain partially verified.
- Production readiness is not established.

## 13. Review gate

NFR-09 has supporting local architecture evidence under
the implemented ArchUnit rules. T14 contention baseline
has been recorded.

Final committed-head verification and owner acceptance
remain pending.

Review question:

Is the enforced module boundary and measured contention
baseline sufficient to proceed to independent worker
execution under DG-013?


---

## Final owner acceptance and milestone closure

Date: 2026-12-20

- Owner acceptance: granted.
- Implementation PR: #37.
- Verified implementation: 04bde3e7010f1382312ee78796000338d5736837.
- Merge commit: 1b28dddba6e82d055606945eaa3b5297d6b38593.
- Merge timestamp: 2026-12-20T16:29:53Z.
- Two consecutive committed-head clean builds passed.
- Each build: 274 tests, 31 classes, zero failures,
  errors or skipped tests.
- Eight architecture rules passed.
- 5800 benchmark jobs verified.
- 2000 post-fix jobs with zero unexpected retries.
- CI-01 deferral explicitly accepted.
- DG-012: Done.
- M05: accepted.
- NFR-09: verified within current module-boundary scope.
- DG-013: authorized to commence.

Previously documented residual limitations remain applicable.
Independent worker verification remains FR-010/T07 scope.
Production readiness is not asserted.
