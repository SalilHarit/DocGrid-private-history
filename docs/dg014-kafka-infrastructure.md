# DG-014 E2: local Kafka infrastructure

Broker: official Apache Kafka JVM image 4.1.2, resolved and pinned by digest:
apache/kafka@sha256:5cc2a2fd93fa2687b44015eee04fb2c3edd9e526bd64bf8bec5ff1e268772e0e

Spring Kafka and Testcontainers Kafka versions are managed by the project's
Spring Boot dependency management. No Kafka dependency enters the independent
worker distribution. No application relay or listener is activated yet.

The Compose definition is for local development only. A single KRaft node is
both broker and controller, with plaintext host access limited to loopback;
the named volume preserves logs across Compose container replacement.
There is no high availability, authentication, or TLS in this development
configuration. Do not deploy it externally.

From the repository root, start the optional local broker:
    docker compose -p docgrid-kafka -f infrastructure/docker/compose.kafka.yml up -d --wait

Stop without deleting the volume:
    docker compose -p docgrid-kafka -f infrastructure/docker/compose.kafka.yml down

The integration test uses a separate disposable broker on a dynamically
mapped port. It creates a three-partition topic, sends two records with the
same aggregate key through Spring Kafka, awaits broker acknowledgements,
and consumes the exact values and consecutive offsets from that partition.
This proves a broker/client round trip and per-partition ordering only;
outbox relay recovery, consumer inbox, service-owned persistence and T08
remain pending. The Compose configuration is syntax-checked but not started
by the patch script.

Local regression: 343/343 passed, zero failures/errors/skips (22 December 2026 IST). Real broker round trip verified.
