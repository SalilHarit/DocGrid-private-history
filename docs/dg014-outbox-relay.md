# DG-014 E3: outbox relay

The dev relay is disabled by default. It uses a separate database identity
inside the API JVM. Claims are single autocommit statements and Kafka I/O
holds no DB lock. Publication is marked only after broker acknowledgement
and a live matching claim token. Retries back off up to 60 seconds; expired
claims recover. Replay preserves event ID, envelope and aggregate key.
A delayed stale send can still arrive: Kafka producer idempotence does not
provide exactly-once processing across PostgreSQL and Kafka.

Before V11 on an existing development database rerun the documented database
role bootstrap with the existing credentials. The role bootstrap creates
docgrid_relay NOLOGIN if no password supplied. To enable login, supply a
distinct DOCGRID_DB_RELAY_PASSWORD through the private local environment,
then rerun bootstrap; never print or commit credentials. The producer cannot
modify delivery state; the relay cannot change payload or read job tables.

Start the local broker using the E2 Compose configuration; explicitly create
docgrid.events.v1 (3 partitions, replication factor 1). Enable the relay with
DOCGRID_RELAY_ENABLED=true, dev profile, and DOCGRID_DB_RELAY_PASSWORD.
The development broker is plaintext loopback only, not production ready.

Tests exercise the actual restricted relay DB login, concurrent claims and
natural expiry, retry after simulated publication failure followed by real
broker delivery, and an acknowledged-but-unmarked replay on a real broker.
The simulated failure is not a real broker outage; the omitted database mark
simulates the crash window, not an actual process kill. T08 remains pending
until a true outage and idempotent consumer are verified. E5 will address
independent service ownership and deployment.

Local regression: 347/347 passed; zero failures, errors or skips (22 December 2026 IST). Four relay tests passed. Actual broker outage and process termination remain T08 work.
