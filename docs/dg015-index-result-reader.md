# DG-015 S2a: internal verified result reader

Disabled unless both docgrid.jobs.remote.enabled and docgrid.index.results.enabled are true.
Dev only; loopback request required. Configure a distinct DOCGRID_INDEXER_USER
and DOCGRID_INDEXER_PASSWORD (minimum 32 characters, do not reuse worker or
operator credentials). Role INDEXER cannot invoke worker or user endpoints.
GET /internal/v1/index/results/{jobId}/{eventId}, X-DocGrid-Indexer: 1.
The server resolves only an authoritative SUCCEEDED job, matching durable
JobCompleted event, and canonical successful attempt. It reuses the same
bounded S3 envelope and digest verification as completion. Returns typed
owner/workspace/version/result metadata and text; no key, lease or credentials.
No storage read inside a SQL transaction; no new indexer DB/storage grants.
404 missing/invalid binding; 422 missing or invalid artifact; 503 transient I/O.
No-store responses. No public document search or cross-user result delivery yet.
This is a privileged internal service identity, not end-user authorization.
TLS/service authentication for non-loopback deployments remains future scope.
The next increment implements bounded client, claims/fencing and indexing.
Local verification 22 December 2026: 6/6 focused and 359/359 full regression passed; no failures, errors or skips.
