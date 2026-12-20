# ADR-0003: Durable upload lifecycle and fenced recovery

Status: Accepted | 2026-12-20 | DG-007 remediation | M02 | FR-002 | T03

## Context

PostgreSQL transactions cannot atomically commit or roll back
ordinary filesystem operations.

The 19 December engineering investigation demonstrated that
process termination between file promotion and metadata commit
can leave an unreferenced original. It also demonstrated that
a legitimate in-flight upload can temporarily satisfy a naive
orphan predicate.

Database fencing alone does not revoke filesystem write access.

See the historical engineering progress record and experiment
notebook dated 2026-12-19.

## Alternatives

1. Best-effort compensation and manual reconciliation:
   smallest implementation, but persistent orphan accumulation
   and substantial operator responsibility.

2. Durable upload lifecycle with fenced recovery:
   explicit ownership, recoverable state, bounded retry and
   guarded filesystem deletion. Selected for development.

3. Durable lifecycle with physical quarantine:
   preserves recoverable artifacts before eventual deletion,
   but requires additional storage, retention and recovery policy.
   Deferred pending separate design and approval.

## Decision

Introduce a durable upload_attempt record before creating staging bytes.

Use generated attempt and object identities, immutable final
storage keys, conditional PostgreSQL transitions, monotonically
increasing claim tokens and database-clock leases.

Lifecycle states:

- STAGING
- READY
- PUBLISHED
- ABANDONED
- RECLAIM_PENDING
- RECLAIMED
- RECOVERY_FAILED

Publication and metadata insertion share one database transaction.

The owner approved the registration-before-staging amendment
on 2026-12-20 after the unregistered staging gap was reproduced.

Staging, validation and promotion execute under the per-object
JVM and operating-system file locks.
The uploader validates its active claim before staging and
revalidates it inside the promotion transaction.

Staging uses the deterministic .upload-{objectId}.part path.
Existing staging artifacts must not be overwritten.

Database transactions remain short and do not span streaming
or PDF validation. Release the object lock before publication
to permit safe invocation of synchronous recovery.

Recovery checks authoritative stored-object metadata before
deleting registered staging artifacts or unpublished originals.
It derives both paths from the durable object identity.
Unregistered artifacts are not automatically scanned or deleted.

An ambiguous publication outcome must preserve the original
until authoritative database state can be established.

Recovery is bounded to five claims. Classified I/O failures
schedule retry delays of one, two, four and eight minutes.
The fifth failed claim becomes terminal.

Expired exhausted claims are terminalized without another
recovery claim.

Persisted metadata conflicts become terminal failures without
deleting the referenced original.

Spring scheduling is restricted to the dev profile and disabled
by default. When enabled, it invokes the existing recovery
worker using fixed-delay execution.

The scheduler defaults to a 30-second initial delay and a
30-second fixed delay. Each batch discovers at most 25 candidates.

## Approved scope and deviation

The owner approved restricted development-only automatic
reclamation of unpublished upload artifacts on 2026-12-20.

Guarded direct deletion is permitted within that scope.
Physical quarantine is deferred, not implemented.

Published documents and referenced originals must never be
automatically deleted by this recovery protocol.

Production reclamation, retention policy and physical quarantine
require separate review and approval.

## Consequences

The protocol introduces additional database writes, lifecycle
state, locks, migration dependencies and operational monitoring.

Filesystem operations under database coordination can increase
connection occupancy and lock contention.

The per-object JVM lock registry and persistent lock files
require future resource-lifecycle review.

The protocol assumes cooperating application writers and a
private storage root. It does not protect against arbitrary
external processes with filesystem write permission.

## Verification

A complete local backend regression on 2026-12-20 passed
70 tests across 13 classes, with zero failures, errors or skips.

The verification includes real PostgreSQL, temporary local
storage, conditional claim races, stale-worker rejection,
bounded retries, scheduled recovery and HTTP failure handling.

See ../m02-upload-recovery-review.md.

Clean committed-head verification remains a separate gate.

## Limitations

Selected JVM crash windows, isolated cross-process locking,
synthetic ambiguous transaction outcomes and registered
staging recovery have been verified.

Natural lease expiry, actual JDBC acknowledgement loss,
multi-host locking, integrated cross-JVM recovery contention,
power-loss durability and sustained-load performance remain open.

Historical unregistered staging artifacts require offline review.
Invalid uploads can leave durable abandoned-attempt records.
Slow uploads can outlive their lease and fail safely.
No lease heartbeat is implemented in this remediation.

No claim of production readiness, global exactly-once execution
or upload request idempotency is made.

## Reversal and rollback

Disable scheduled recovery by removing its enable property
and restarting the application.

This does not disable synchronous compensation.

Stop writes before changing the storage protocol. Preserve
the database, original files and lifecycle records together.

Flyway migrations remain forward-only. Do not drop lifecycle
tables or revert shared migrations as an operational shortcut.

A full rollback requires reviewed schema/application compatibility
and a consistent database/object recovery plan.

## Ticket attribution

This decision remediates DG-007 under M02, FR-002 and T03.

The experimental DG-011 storage-consistency identifier is
historical. Normative DG-011 remains the future M04 job claims,
leases and cancellation ticket.
