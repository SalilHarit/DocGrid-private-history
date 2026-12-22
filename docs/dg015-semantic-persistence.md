# DG-015 A2b: durable semantic embedding work

V18 uses the A2a bootstrap-owned extension. Only immutable EXTRACTED
indexed results admit work; OCR_REQUIRED does not. Trigger and initial
backfill share the migration transaction and parent table lock. Source
text is not duplicated: per-job 320 Unicode-character windows with stride
288 and 32-character overlap refer to immutable content_text. Each
non-whitespace window is <=1280 UTF-8 bytes, below the A1 prefixed input
cap. A 1 MiB source may admit up to 3641 windows; large historical backfill
requires maintenance planning and measured capacity. Windows can split
words; retrieval quality must be measured, not assumed.

Each job, full model manifest digest, chunk number is unique. No mutable
model alias is used for identity. New model versions require deliberate
admission/backfill. Same content under different jobs is not deduplicated.
The active digest is the A1 observed model lock. SKIP LOCKED claims one
window, 120s lease, random token, at most three attempts; stale completion
and failure rejected. Terminal expiry is reconciled in bounded batches.
Vectors have dimension 768, finite elements via pgvector and near-unit
norm enforced in Java and DB. SQL binds string representation as a parameter.
The indexer identity is trusted for its writes, not a hostile DB principal
proof; it cannot insert/delete work or change source/model/position.
No API or search reader privileges, ANN index or semantic cache introduced.

Executor calls inference after claim commits and before publication opens
a new transaction; forbids outer transactions. Runtime inference failures
retry boundedly, invalid inputs are terminal. DB errors propagate, not
misclassified as model errors. Lease expiry can duplicate inference but
cannot publish stale output. No heartbeat; slow inference may waste work.
No automatic process launch, actual model persistence smoke, operator
terminal requeue or public semantic endpoint yet. A2c packages and verifies
the worker. Test inference is synthetic; A1 verified real model separately.
No live database upgrade performed. Avoid applying V18 to the old image.

Local verification: 6/6 focused integration tests and 401/401 full regression tests passed on 22 December 2026. Zero failures, errors or skipped tests.
