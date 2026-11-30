# Milestone plan and gates
12 weeks indicative, 18 h/week; scope or timing can be revised. Security, tests and basic metrics begin early; later milestones deepen them.

| Milestone | Deliverable / exit gate |
|---|---|
| M01 | Repository, pinned toolchain, clean build, PostgreSQL migration smoke test, CI, documented setup |
| M02 | Authenticated upload/list/download; checksum and failure/ownership tests T01–03 |
| M03 | Synchronous bounded text extraction; T04; baseline timing |
| M04 | Durable SQL jobs, idempotency, leasing, cancellation; T05–06 |
| M05 | Verified modular boundaries; baseline concurrency and resource contention report |
| M06 | Separate worker with object storage and isolated OCR; T07 |
| M07 | Kafka, service-owned stores, outbox/inbox, event contracts; T08 |
| M08 | Search, comparison, basic pipeline; T09 |
| M09 | OIDC, security review, retries and reconciliation; T10 |
| M10 | Metrics, logs, tracing, CI image and deployment workflow; T11 partial |
| M11 | Local Kubernetes deployment and rollout; T11 complete |
| M12 | Benchmarks, failure experiments, restore drill, runbooks and portfolio evidence; T12–14 |

## Sprint 1 (M01 only)
Goal: repeatable foundation, no business feature. DG-001 create repository with docs, branch rules and README; DG-002 verify and pin environment; DG-003 initialize Spring Boot and dev/test profiles; DG-004 Compose PostgreSQL, Flyway baseline and health; DG-005 Testcontainers smoke and CI; DG-006 owner walkthrough and gate review. Proposed 12–18 hours. Do not create document tables until M02 design review. Definition of ready: acceptance criteria clear, dependencies available, owner understands exercise. Definition of done: reviewed code, applicable tests passing, documentation and traceability updated, no undisclosed blockers. Record remaining issues and obtain owner approval before next milestone.
