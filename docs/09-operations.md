# Operations runbook (design baseline)
## Startup and shutdown
Use documented local profile; verify DB connectivity, migrations and storage permissions; check readiness endpoint before accepting traffic. Shutdown stops admission, stops claims, lets bounded in-flight tasks complete or expire leases; never mark unfinished work success. In later stages use rolling deployment with termination grace and compatible schemas.

## Incidents
API errors: check correlation ID, readiness, DB pool, disk and logs; avoid blind retry of non-idempotent upload. Queue backlog: inspect oldest job age, active slots, CPU/RAM, failure rates; throttle admission before adding workers blindly. Worker crash: inspect lease/attempt and resource limits; allow expiry/reclaim; do not manually mutate terminal state. Broker outage: check outbox age and disk, restore broker, observe relay replay; verify deduplication. Storage failure: stop new writes if integrity uncertain, preserve evidence, reconcile metadata/object references; never bulk delete without review. Search lag: inspect consumer and index health; rebuild from authoritative data with controlled cutover. Security incident: isolate affected component, preserve logs, revoke credentials and review affected data.

## Backup and restore
For lab, stop writes/processing or use a documented consistent snapshot protocol; take PostgreSQL backup and object snapshot/manifest together, encrypt and store separately, record checksums and versions. Restore to isolated clean environment, verify migrations, metadata and object hashes, then run smoke tests; record actual RPO/RTO. Never restore over active data without explicit approval. Automated procedures deferred to M12; not yet tested.

## Incident/RCA template
Incident ID, start/end UTC, detection, impact, timeline, contributing factors, root cause supported by evidence, containment, recovery, corrective actions with owner/date, regression tests, remaining risk and follow-up verification. Distinguish simulated failure from real production incident.

## M02 development upload recovery

See [ADR-0003](adr/0003-durable-upload-lifecycle.md).

Scheduled recovery is disabled by default and available
only in the dev profile.

To enable it for a synthetic development environment,
add these application arguments to the documented startup:

    --docgrid.recovery.scheduling.enabled=true
    --docgrid.recovery.scheduling.initial-delay-ms=30000
    --docgrid.recovery.scheduling.fixed-delay-ms=30000

The worker discovers at most 25 candidates per invocation.
It uses durable claims and revalidates ownership before
reclaiming registered staging files and unpublished originals.

Registered staging paths use .upload-{objectId}.part.
An expired uploader cannot promote after losing its claim.
Historical anonymous staging files require offline review.
Never remove a staging artifact based only on its age.

Do not enable this configuration against real client data.

### Inspect lifecycle state

Use an authorized read-only database session:

    SELECT state, count(*)
    FROM docgrid.upload_attempt
    GROUP BY state
    ORDER BY state;

Inspect individual unresolved attempts:

    SELECT id, object_id, state, claim_token,
           cleanup_attempts, lease_expires_at,
           next_recovery_at, recovery_failure_reason,
           updated_at
    FROM docgrid.upload_attempt
    WHERE state NOT IN ('PUBLISHED', 'RECLAIMED')
    ORDER BY updated_at, id;

RECOVERY_FAILED requires operator investigation.
Do not manually reset terminal state or claim tokens.

For PERSISTED_METADATA_CONFLICT, preserve the original
and investigate the authoritative stored-object reference.

For IO_RETRY_EXHAUSTED or RECOVERY_LEASE_EXHAUSTED,
inspect storage permissions, disk health, application logs,
database availability and possible lock contention.

Do not infer deletion success solely from readiness.

### Offline reconciliation of untracked artifacts

The recovery worker does not scan arbitrary staging files.

1. Stop all application instances and cooperating writers.
2. Confirm no process is still writing to the storage root.
3. Preserve a consistent database and filesystem snapshot.
4. Confirm database availability and inspect stored-object
   references and upload-attempt records.
5. Inventory generated object directories and .upload-*.part
   files without modifying them.
6. Preserve referenced originals and uncertain artifacts.
7. Move only individually reviewed unreferenced artifacts
   to a restricted quarantine location after owner approval.
8. Record original path, identity, size, checksum and reason.
9. Do not permanently delete quarantine contents without
   an approved retention and deletion decision.

Do not remove lock files while any writer or recovery
process may be active.

### Disable periodic recovery

Remove the scheduler enable argument and restart the app.

This disables periodic invocation, not synchronous
upload-failure compensation.

Never blindly retry a failed or timed-out upload:
the previous request may have committed successfully.
