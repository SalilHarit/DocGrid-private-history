# Project charter and business requirements
Owner: project founder | Version 0.1 | Proposed

## Problem and outcomes
Individuals and small organizations accumulate PDFs across devices and folders. Scanned files are not searchable, similarly named files are hard to distinguish, and lengthy operations require repeated manual effort. DocGrid provides a self-hosted processing workspace: submit documents once, inspect status, retrieve results, locate content, and recover interrupted operations. Commercial demand is not validated.

| ID | Business outcome | Validation |
|---|---|---|
| BR-01 | Reduce manual document ingestion work | Demonstrate batch upload with per-file results |
| BR-02 | Find content across PDFs | Search native text and OCR results with authorization |
| BR-03 | Avoid confusion over duplicate files | Show exact matches separately from suggested similarity |
| BR-04 | Avoid repeating interrupted work | Restart client/server and inspect recoverable jobs |
| BR-05 | Operate without mandatory external cloud | Run locally with documented setup and recovery |
| BR-06 | Develop transferable engineering skills | Evidence across five architecture stages and independent explanation |

## Actors and workflows
Operator uploads and processes owned documents; administrator configures limits and reviews operational state; maintainer deploys and investigates incidents. Organization boundaries become explicit before multi-tenant release. Initial authenticated single-workspace deployment still checks ownership. No public upload endpoint.

UC-01 ingest: select file(s), validate, persist, report ID or rejection per file; batch UI optional until M08. UC-02 duplicates: checksum match identifies identical bytes; similarity is advisory, never deletes automatically. UC-03 search: query indexed text, filter by access, return snippets; indexing lag visible. UC-04 background: submit operation, close client, reopen status, cancel if eligible. UC-05 pipeline: define ordered/dependent operations, reject cycles, execute ready steps, report partial failures. UC-06 centralized workers: multiple clients share bounded resources. UC-07 recovery: interrupt worker and recover eligible jobs without conflicting committed results.

## Scope gates
MVP-A (M01–M03): authenticated single workspace, PDF only, upload/download/list/metadata, checksum, synchronous native extraction for bounded files. MVP-B (M04–M06): durable jobs, cancel/retry/recovery, separated workers, object storage, OCR. M07–M09: messaging, search, comparison and basic DAG pipelines. M10–M12: delivery, observability, Kubernetes and benchmark/recovery evidence. Later: monitored folders, retention automation, organizational quotas, webhooks, advanced version management and multi-tenancy. Excluded: collaboration, RAG, e-signatures, own OCR engine, billing, native clients for every OS.

## Constraints and decisions
Prefer Java 21, Spring Boot, Gradle, PostgreSQL, Flyway, PDFBox, existing Flutter skills if UI needed. Linux containers on Windows/WSL2 are a proposed local setup. Work on 16 GB RAM machine using staged profiles; no mandatory paid infrastructure. Timebox approximately 12 weeks/216 hours, revise based on progress.

## Governance
Owner approves scope, thresholds and milestone gates; implementer owns code and evidence; reviewer may be AI but owner performs final review. Change request records motivation, affected IDs, migration/contract/security impacts, tests, estimate and decision. No claim of compliance or customer acceptance without independent validation.
