# DG-008 document access review

DG-008 adds owner-scoped listing, current-version metadata, and original PDF download. It covers FR-003, FR-004, and T02. The dev profile supports two independently authenticated users in the local workspace. Their owner IDs use the same mapping as DG-007 uploads, so existing metadata stays accessible to its original owner.

## Read and download paths

Every query starts with the authenticated workspace and owner. Listing orders their documents by creation time and ID, both descending. Its page and count use a single database snapshot. The current version is the highest version number for that document. Metadata returns the duplicate flag already stored on that version.

Download resolves the original after the ownership query succeeds. The private storage adapter checks that the stored key matches the generated object ID, verifies that the file is regular and has the recorded size, and streams the bytes as an attachment. The attachment uses the document ID for its filename. Foreign and unknown IDs both return HTTP 404. An unavailable original returns HTTP 503 to its owner.

The earlier local contract allows the saved duplicate flag to reflect a matching upload from another owner in the same workspace. A response includes only the requesting owner's document IDs, version IDs, and metadata.

## Verification and review

`DocumentUploadTests` signs in with two dev users, checks sorted pagination and owner-only counts, compares exact download bytes, and checks foreign and missing originals. Database fixtures check the highest version and a matching file confined to another workspace. The runtime uses the existing V2 table grants.

For an independent review exercise, trace what happens when one user requests the other user's document after its original has been moved aside. Identify where the API chooses its response and whether it reaches storage.


## Owner acceptance

Approved 2026-12-20 against implementation baseline 3dc9fd2.

FR-003 and FR-004 accepted. DG-008 is Done.
See [M02 closure](m02-owner-closure.md) for the milestone decision.
