# Milestone plan and gates
12 weeks indicative, 18 h/week; scope or timing can be revised. Security, tests and basic metrics begin early; later milestones deepen them.

| Milestone | Deliverable / exit gate |
|---|---|
| M01 | Repository, pinned toolchain, clean local build, PostgreSQL migration smoke test, documented setup |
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
Goal: repeatable foundation, no business feature. DG-001 creates the repository and branch workflow. DG-002 verifies and pins the toolchain. DG-003 scaffolds Spring Boot and the dev and test profiles. DG-004 adds Compose PostgreSQL, Flyway and health checks. DG-005 adds the Testcontainers smoke test and verifies the build from a clean local checkout. DG-006 is the owner walkthrough and M02 approval. The proposed effort is 12–18 hours. Document tables follow the M02 design review. A ticket is ready when acceptance criteria are clear, dependencies are available and the owner understands the exercise. Completion requires reviewed code, passing applicable tests, updated documentation and traceability, and recorded blockers.
