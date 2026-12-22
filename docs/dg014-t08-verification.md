# DG-014 E6 / T08 failure verification

Tests use disposable pinned Kafka and PostgreSQL, real job completion transaction
with a synthetic result descriptor, and packaged relay/indexer JVMs. No live
data, object-store artifact or production process is changed.

- Pause broker before committing job completion; assert durable job/outbox and
  observed failed relay attempt; resume broker and verify recovered projection.
- Test-only child runs the real relay repository and publisher. After actual
  broker acknowledgement, block before the database publication mark. Force-kill
  the child, leave its lease untouched, and start a packaged relay replacement.
  Assert two identical Kafka records, one inbox entry, one business projection,
  and committed consumer offset covering both records.

This is local single-broker availability and fail-stop process evidence, not
multi-broker failover, power-loss durability, cloud deployment or exactly-once
Kafka delivery. The output must be inspected before acceptance.

## Local verification - 22 December 2026

- Focused T08 recovery tests: 2/2 passed.
- Full backend regression: 356/356 passed.
- Failures, errors and skipped tests: 0.
- Broker outage and forced relay termination verified.
- M07 owner accepted on 22 December 2026. Remote integration pending.

Hosted CI and credential remediation remain deferred. Acceptance is limited to verified local functional scope.
