# DG-014 E5: independent event-service distributions

The previous opt-in API schedulers are removed. The backend still owns
business state and event insertion, but relay and indexer now run as separate
JVMs with independent classpaths and database credentials.

From apps/backend:
    .\gradlew.bat relayDistribution indexerDistribution

From separate private local shells, configure DOCGRID_EVENT_DB_URL,
DOCGRID_EVENT_KAFKA_BOOTSTRAP, DOCGRID_EVENT_TOPIC and only the applicable
DOCGRID_DB_RELAY_PASSWORD or DOCGRID_DB_INDEXER_PASSWORD. Use the updated
role bootstrap and V12 migration; create the Kafka topic before launch.
Do not put passwords on the command line or into Git.

Relay launch (Windows, from apps/backend):
    java -cp "build/independent-relay/classes;build/independent-relay/lib/*" com.codeforgelabs.docgrid.event.RelayMain
Indexer launch:
    java -cp "build/independent-indexer/classes;build/independent-indexer/lib/*" com.codeforgelabs.docgrid.index.IndexerMain

The topic normally is docgrid.events.v1. The index group is result-index-v1.
Start markers indicate successful DB role preflight, not Kafka readiness.
The processes retry broker errors. Indexer poison-message handling remains
manual: unsupported input does not commit an offset.

The packaged-runtime integration test uses disposable PostgreSQL and Kafka,
separate child JVMs, restricted login credentials and synthetic committed
outbox data. It verifies the exact projection and inbox identity. This does
not exercise API-to-event admission in the same experiment (E1 tests that
transaction separately), nor actual broker outage or relay kill (E6).

The consumer schema is logically owned and isolated on the same database
server. The document and job API modules still share an authoritative store;
full document/job service extraction and separate deployment infrastructure
are not claimed. M07/FR-011 still requires complete T08 failure verification.

Local regression: 354/354 tests passed, no failures, errors or skips (22 December 2026 IST). Separate relay/indexer JVM verification passed.
