# DG-007 upload and private storage review

DG-007 starts M02 with authenticated upload and private storage. FR-001 covers PDF validation and size limits. FR-002 covers streaming, SHA-256, a generated storage key and persisted metadata. T01 and T03 cover the upload and its failure paths.

## First increment

Flyway V2 creates `document`, `document_version`, and `stored_object`. The database rejects wrong-length digests, zero-length objects and a second version pointing to the same stored object. The owner and workspace use UUID columns. The API derives a display title from the uploaded filename and generates the storage key independently.

The local dev profile limits a file to 50 MiB and allows 51 MiB for the multipart request, including its envelope. The servlet spools file contents to disk. The storage service must still count bytes while streaming, and PDF validation must distinguish unsupported content from a malformed PDF. Use private local storage with one immutable original per upload, as defined in the [detailed design](04-detailed-design.md).

## Upload contract and execution

The [upload response](../contracts/openapi.yaml) requires `duplicateDetected`. The service needs to save the workspace-scoped result with the version before returning 201. DG-008 verifies how that saved flag appears in owner-scoped reads and across workspaces.

The dev API authenticates with HTTP Basic and requires a session CSRF token for upload. It maps the authenticated username to a stable local owner UUID in one local workspace. PDFBox 3.0.8 validates the staged file in strict mode. The app admits two concurrent PDF validations and spools parser streams to disk. Run the local parser with synthetic or trusted files.

The storage adapter streams the request through a 64 KiB buffer, checks the size, and hashes the original bytes. It validates the staged file and atomically moves it to a generated object directory. A short transaction writes the object, document, and version metadata. The controller returns 201 after commit.

- A streaming or validation failure removes the staged file.
- A confirmed rollback removes the promoted original. An uncertain commit preserves the original and logs its generated object ID for review.
- A successful commit followed by a lost response leaves the original and metadata available. A retry creates another immutable original with the duplicate flag set if the first transaction committed.

For reconciliation, stop uploads and compare generated object directories against the `storage_key` in `docgrid.stored_object`. Confirm database availability and a successful lookup before quarantining an old unreferenced directory. Leave referenced originals in place. Review leftover staging files separately after confirming uploads have stopped.

## Verification

The local verifier exercises Flyway, table constraints, runtime grants, and multipart limits. The HTTP integration tests use real PostgreSQL and temporary private storage. They check byte-for-byte integrity, rejection paths, and cleanup after injected storage and database failures. A controlled test on Temurin compares heap allocations on the staging thread for 1 MiB and 32 MiB streams. End-to-end server and parser memory measurements remain part of workload benchmarking. See [verification cases T01 and T03](06-verification.md).

For the independent exercise, explain how you would tell whether a timed-out upload committed before deciding whether an original can be quarantined.

## End-to-end upload memory scaling

Date: 2026-12-20

Scope: DG-007 / M02 / FR-002 / T01.

Base revision: 117eefb.

UploadMemoryScalingTests starts an independent Spring Boot JVM
with a fixed 256 MiB heap and disposable PostgreSQL.
The HTTP client streams synthetic PDFs from disk.

The experiment controls page count and PDF structure while
varying the uncompressed content stream size. It performs one
warm-up upload followed by three measurements per size.
JMX samples application heap usage during each upload.

All uploads returned HTTP 201 with the expected SHA-256
and byte count.

| PDF size | Run 1 median heap delta | Run 2 median heap delta | Run 1 median latency | Run 2 median latency |
|---|---:|---:|---:|---:|
| 1 MiB | 15 MiB | 15 MiB | 84 ms | 81 ms |
| 10 MiB | 16 MiB | 15 MiB | 122 ms | 129 ms |
| 25 MiB | 16 MiB | 15 MiB | 191 ms | 203 ms |
| 49 MiB | 16 MiB | 16 MiB | 317 ms | 314 ms |

Across the two executions, measured non-warm-up heap deltas
ranged from 15 to 17 MiB. Post-GC heap remained approximately
27 to 29 MiB.

The observations support the FR-002 controlled memory-scaling
criterion. They do not establish an asymptotic memory guarantee.

### Reproduction

From apps/backend:

    .\gradlew.bat test --tests "*UploadMemoryScalingTests" --rerun-tasks

    .\gradlew.bat clean test --console=plain

### Verification results

- Targeted build: passed in 17 seconds.
- Full regression: passed in 76 seconds.
- Tests: 80; failures: 0; errors: 0; skipped: 0.
- Each experiment completed 12 measured uploads and one warm-up.
- Results were obtained before committing the experiment.

### Limitations

- Sequential uploads of fixed-complexity synthetic PDFs.
- Sampled heap peaks may miss short-lived allocations.
- Native memory, OS cache and disk usage are not measured.
- Parser-intensive documents and concurrent uploads remain open.
- Memory scaling is evaluated from recorded measurements;
  no automated heap threshold is asserted.
- These are local development results, not production benchmarks.
- Hosted CI remains deferred.

Review question: Does heap consumption remain bounded when
document complexity and concurrent upload count also increase?
