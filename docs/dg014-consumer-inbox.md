# DG-014 E4: transactional inbox and result-availability projection

The consumer has its own schema docgrid_index and distinct restricted DB
identity docgrid_indexer. This is logical ownership on the same PostgreSQL
server, not an independently deployed search service yet. There are no
cross-schema foreign keys or reads of authoritative document/job tables.
The projection records only JobCompleted result references/metadata. It is not
a text index or an authorization service; actual search is M08.

The consumer validates the envelope, aggregate key, schema and result
metadata. A PostgreSQL transaction inserts the inbox identity and result
projection together. Identical retries commit no second effect. A conflicting
identity or duplicate job with a distinct event ID is rejected; rollback leaves
no new inbox row. The stored SHA-256 binds the exact incoming JSON bytes
(not canonical semantic JSON). Kafka offset commit occurs only after DB commit.
A failed or ambiguous offset commit can replay safely; Kafka remains at-least-once.
Malformed/unsupported events are not acknowledged; automatic quarantine and
poison-message operations remain follow-up work. The opt-in worker stops and
retries on failure, so a poison record can block progress until remediation.

Before V12 on an existing DB rerun the updated role bootstrap with existing
private credentials. Provide a distinct DOCGRID_DB_INDEXER_PASSWORD if
enabling login. Do not commit or print secrets. Enable consumer in the dev
profile with docgrid.index-consumer.enabled=true (command-line property
--docgrid.index-consumer.enabled=true or environment DOCGRID_INDEXCONSUMER_ENABLED).
Its default group is result-index-v1 and topic docgrid.events.v1.

Tests prove concurrent duplicate delivery, inbox rollback on projection
failure, envelope rejection/conflicting identity, actual Kafka redelivery
with manual offset commit after DB commit, and restricted DB privileges.
The stopped-before-offset window is simulated by closing a consumer without
commit, not killing a process. Actual broker outage/relay crash with complete
business effect verification remain T08. E5 independent service deployment
and network ownership remain pending.

Local regression: 352/352 passed; no failures, errors or skips (22 December 2026 IST). Consumer duplicate, rollback, replay and role checks verified. E5 replaces the in-API scheduler.
