# DG-015 S2b: durable fenced index execution

V14 evolves existing V13 admissions into bounded queue state: QUEUED,
RUNNING, INDEXED, NO_TEXT, FAILED. Atomic SKIP LOCKED claim, 60-second lease,
new token per attempt, three attempts maximum, bounded retry delay and
expired final lease recovery. Commit and failure require live matching token.
Terminal state and indexed result insert commit together. Published text is a
derived immutable result scoped to owner and completed-job metadata. No text
in Kafka. OCR_REQUIRED is explicit NO_TEXT. No FTS or public search yet.

Separate IndexWorkMain in the existing indexer distribution; no Kafka poll
blocked by storage or HTTP. The worker uses only indexer DB role and distinct
indexer API credentials; loopback URI, redirect/proxy disabled, bounded
8 MiB response, 20-second overall wait, strict JSON and complete metadata
binding. One work item per JVM at a time. 401/403 and 404/422 permanent
failure; unavailable endpoint retries within three attempts. No heartbeat
needed for this bounded fetch; expired claim cannot commit. No automatic
requeue of terminal failures in this increment.

Launch: java -cp "build/independent-indexer/classes;build/independent-indexer/lib/*" com.codeforgelabs.docgrid.index.IndexWorkMain
Required env: DOCGRID_EVENT_DB_URL, DOCGRID_DB_INDEXER_PASSWORD,
DOCGRID_INDEX_API_URL (http://127.0.0.1:port), DOCGRID_INDEXER_USER,
DOCGRID_INDEXER_PASSWORD. API S2a must be enabled separately.
Do not expose loopback protocol externally or log credentials/text.

Tests: isolated DB contention/fencing, exhaustion, rollback, binding/no-text
and packaged worker against real HTTP API and S3 artifact using a synthetic
consumer projection. DG-014 Kafka delivery tested separately. Actual kill
during indexing, terminal requeue/reconciliation and public search remain
future work. Local verification: 364/364 tests passed; two repeated focused runs passed. Intermittent fixture claim failure did not recur after bounded polling; underlying cause remains unconfirmed.
