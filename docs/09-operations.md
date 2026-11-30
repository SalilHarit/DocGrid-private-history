# Operations runbook (design baseline)
## Startup and shutdown
Use documented local profile; verify DB connectivity, migrations and storage permissions; check readiness endpoint before accepting traffic. Shutdown stops admission, stops claims, lets bounded in-flight tasks complete or expire leases; never mark unfinished work success. In later stages use rolling deployment with termination grace and compatible schemas.

## Incidents
API errors: check correlation ID, readiness, DB pool, disk and logs; avoid blind retry of non-idempotent upload. Queue backlog: inspect oldest job age, active slots, CPU/RAM, failure rates; throttle admission before adding workers blindly. Worker crash: inspect lease/attempt and resource limits; allow expiry/reclaim; do not manually mutate terminal state. Broker outage: check outbox age and disk, restore broker, observe relay replay; verify deduplication. Storage failure: stop new writes if integrity uncertain, preserve evidence, reconcile metadata/object references; never bulk delete without review. Search lag: inspect consumer and index health; rebuild from authoritative data with controlled cutover. Security incident: isolate affected component, preserve logs, revoke credentials and review affected data.

## Backup and restore
For lab, stop writes/processing or use a documented consistent snapshot protocol; take PostgreSQL backup and object snapshot/manifest together, encrypt and store separately, record checksums and versions. Restore to isolated clean environment, verify migrations, metadata and object hashes, then run smoke tests; record actual RPO/RTO. Never restore over active data without explicit approval. Automated procedures deferred to M12; not yet tested.

## Incident/RCA template
Incident ID, start/end UTC, detection, impact, timeline, contributing factors, root cause supported by evidence, containment, recovery, corrective actions with owner/date, regression tests, remaining risk and follow-up verification. Distinguish simulated failure from real production incident.
