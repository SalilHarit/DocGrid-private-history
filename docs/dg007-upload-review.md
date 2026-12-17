# DG-007 upload and private storage review

DG-007 starts M02 with authenticated upload and private storage. FR-001 covers PDF validation and size limits. FR-002 covers streaming, SHA-256, a generated storage key and persisted metadata. T01 and T03 cover the upload and its failure paths.

## First increment

Flyway V2 creates `document`, `document_version`, and `stored_object`. The database rejects wrong-length digests, empty objects and a second version pointing to the same stored object. Workspace and owner identifiers use UUID columns. The upload service will resolve both from the authenticated principal. The API can store the original filename as display metadata while the service generates the storage key independently.

The local dev profile limits a file to 50 MiB and allows 51 MiB for the multipart request, including its envelope. The servlet spools file contents to disk. The storage service must still count bytes while streaming, and PDF validation must distinguish unsupported content from a malformed PDF. Use private local storage with one immutable original per upload, as defined in the [detailed design](04-detailed-design.md).

## Upload contract and owner exercise

The [upload response](../contracts/openapi.yaml) requires `duplicateDetected`. The service needs to save the workspace-scoped result with the version before returning 201. DG-008 verifies how that saved flag appears in owner-scoped reads and across workspaces.

Implement the upload service using the staged file, a bounded stream and a short metadata transaction. Decide what the service should do in three cases.

1. The stream or PDF validation fails before the file is promoted.
2. The file is promoted and the metadata transaction fails.
3. The transaction succeeds but the client loses the response.

For review, trace where the digest is calculated, how the storage key is generated, and when the document becomes visible. Use only synthetic PDF fixtures.

## Verification

The local verifier exercises the Flyway migrations on PostgreSQL, the table constraints and runtime grants, and the effective dev multipart limits. The remaining T01 and T03 checks exercise the HTTP upload, original bytes, and injected filesystem and database failures. Review the [verification cases](06-verification.md) when wiring the endpoint.
