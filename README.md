# DocGrid | Engineering handoff v0.1
Baseline: 2026-11-30 • Status: owner approved the design baseline and M01 kickoff

Self-hosted PDF ingestion, processing and search platform; a deliberate learning vehicle for Java backend engineering and distributed systems. This pack is repository-ready Markdown, CSV and YAML, not an implemented application.

## Reading order
1. `docs/01-charter.md` — business scope and stakeholders.
2. `docs/02-SRS.md` — normative requirements and acceptance criteria.
3. `docs/03-architecture.md` — staged HLD and boundaries.
4. `docs/04-detailed-design.md` — first vertical slice and durable jobs.
5. `contracts/openapi.yaml` — proposed stage-1 interface.
6. `docs/05-security.md` and `docs/06-verification.md` — controls and release evidence.
7. `docs/07-development.md`, `AGENTS.md`, `CONTRIBUTING.md` — implementation rules.
8. `planning/backlog.csv`, `planning/traceability.csv`, `docs/08-roadmap.md` — execution.
9. `docs/adr/0001-baseline.md`, `docs/09-operations.md`, `docs/10-learning.md` — decisions, runbooks and learning.

M01 starts with repository setup (DG-001), then toolchain verification (DG-002). No Kafka, Kubernetes, distributed services or frontend polish until explicitly authorized by milestone. All thresholds are proposed lab targets; no production readiness claim. SRS controls scope; contracts must match SRS; resolve conflicts via reviewed change, never by silent assumption.

## M01 toolchain

Use JDK 21 (verified with Temurin 21.0.10+7), Spring Boot 4.2.0 and Gradle 9.9.3. DG-003 will add the Gradle Wrapper and configure its distribution checksum. See [ADR-0002](docs/adr/0002-m01-toolchain.md) for the pin, compatibility sources and local environment checks.

## Copyright
Copyright © 2026 SalilHarit. All rights reserved.
