# DG-014 E1: transactional job completion outbox

Baseline: a37d3a6 (M06 accepted and merged).

The first event is JobCompleted, schema version 1, produced by docgrid-job.
The aggregate ID is the job ID. Aggregate version 1 is the first emitted
event sequence for this job, NOT the document version or processing attempt.
Until tracing is introduced, correlation ID is the job ID.
The future relay maps created_at to envelope occurredAt and uses the stored
event ID unchanged on every publication attempt.

The event is inserted after the fenced result update and attempt closure,
inside JobLifecycleRepository.complete()'s existing REQUIRES_NEW transaction.
An insertion failure rolls back both result and attempt state. A stale lease,
cancelled attempt or successful completion replay emits no second event.

The payload contains references (job/document/version/workspace),
processor version and authoritative result digest/size. It carries no PDF,
extracted text, credentials, result key or lease token. A future indexing
consumer must use an authorized result retrieval interface.

Only new successful completions generate events; historical backfill and
retention are separate decisions. No relay is started and no Kafka dependency
is added in E1. SQL job claiming remains the authoritative execution mechanism.
The ordinary runtime role can insert/read events but cannot modify or delete
them, nor can it supply publication or creation timestamps. A dedicated relay role and delivery semantics will be designed in E3.

Verification gates: successful completion + stable event identity on replay,
stale and expired ownership rejected, forced event insertion failure rolls
back result and attempt state, runtime privileges and fresh migration.
FR-011/T08 remains incomplete until real broker outage and relay replay
have been exercised against a transactional idempotent consumer.

## E1 verification

Local full regression: 342 tests passed, zero failures, errors or skips (22 December 2026 IST). S3 and real OCR integration enabled; T08 remains pending.
