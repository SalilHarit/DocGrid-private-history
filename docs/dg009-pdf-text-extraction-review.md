# DG-009 native PDF text extraction review

Date: 2026-12-20

Scope: M03 / FR-005 / T04 / partial NFR-01.

Base revision: 26542a0.

Status: Implementation verified; owner acceptance pending.

## Design

The authenticated POST /api/v1/documents/{id}/extract-text
endpoint uses the existing document ownership and original
availability checks.

The service copies the authorized original to a temporary
file using a fixed-size buffer. This preserves the storage
adapter's validated stream-opening behavior and avoids
loading the original into a single byte array.

DocumentProcessor provides a replaceable processing contract.
PdfTextProcessor uses PDFBox strict parsing, a file-backed
random-access source and temporary-file stream caching.

PDFTextStripper writes to a bounded UTF-8 output stream.
EXTRACTED returns native text. OCR_REQUIRED returns empty
text when native extraction produces only blank content.
This is a heuristic and does not prove that a document
contains readable text suitable for OCR.

## Default policy

- Input PDF: 50 MiB.
- Maximum pages: 100.
- Maximum UTF-8 output: 1 MiB.
- Processor time budget: 30 seconds.
- Concurrent extraction slots: 2 per application JVM.
- No waiting extraction queue.
- Development profile only.

The time budget uses monotonic clock checkpoints.
It does not forcibly interrupt PDFBox.

The service releases its permit and deletes its temporary
input on normal completion and handled failures.

## Verification

- Native PDF extraction and image-only fixtures.
- Malformed PDF rejection.
- Page and UTF-8 output limits.
- Exact multibyte output boundary.
- Deterministic deadline rejection.
- Authenticated HTTP extraction.
- Foreign and unknown document denial.
- Authentication and CSRF enforcement.
- Original availability and malformed-original handling.
- Semaphore saturation and permit release.
- Temporary-file cleanup after successful and failed processing.

## Native extraction timing

One warm-up and three measured executions per fixture.

| Pages | Input bytes | Output bytes | Median ms |
|---|---:|---:|---:|
| 1 | 837 | 27 | 1.164 |
| 10 | 2389 | 271 | 2.712 |
| 100 | 18227 | 2792 | 13.766 |

Raw timing measurements in milliseconds:

- 1 page: 1.081, 1.164, 1.180.
- 10 pages: 2.955, 2.625, 2.712.
- 100 pages: 13.766, 14.581, 8.893.

Timing excludes fixture creation, HTTP, authorization,
database access and the service's temporary-file copy.

Environment: Windows, JDK 21, Gradle 9.9.3,
Spring Boot 4.2.0 and PDFBox 3.0.8.

## Regression

Command from apps/backend:

    .\gradlew.bat clean test --console=plain

- Total tests: 97.
- New M03 tests: 17.
- Failures: 0.
- Errors: 0.
- Skipped: 0.
- Build duration: 79 seconds.

These results precede committed-head verification.

## Limitations

- Cooperative deadlines cannot forcibly terminate a stalled parser.
- Processor time budget excludes the input copy.
- Bounded output does not bound all PDFBox internal allocations.
- OCR_REQUIRED is not an image-content or OCR suitability classifier.
- Temporary files can survive forced process termination.
- Extraction and upload validation use separate concurrency limits.
- Aggregate parser contention and resource use remain unmeasured.
- Generic parser I/O failures cannot always distinguish malformed
  input from underlying I/O problems.
- No production parser sandbox or external deployment approval.
- Hosted CI remains deferred.

No database migration, OCR engine, job queue or additional
dependency is introduced.

## Review question

Is the synchronous processor boundary sufficient for the local
M03 scope before moving to durable job orchestration in M04?
