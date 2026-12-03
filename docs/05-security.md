# Threat model and security baseline
Assets: originals, extracted text, credentials, metadata, job state, audit records and backups. Trust boundaries: client/API, API/storage/DB, worker/parser, broker and operator. Attacker may be unauthenticated, authenticated but unauthorized, or submit hostile file content.

| Threat | Required control | Verification |
|---|---|---|
| IDOR / cross-workspace access | Ownership predicates on every read/write, deny by default; search authorization before snippets | Two-user negative tests |
| Parser exploit / resource bomb | Local-only trusted fixtures until sandbox; later non-root isolated process, no outbound network, memory/CPU/time/page limits, patched parser | Malformed, oversized and timeout fixtures |
| Path traversal | Generated keys, private storage root, no symlink traversal, original name display only | Traversal and symlink tests |
| Injection | Parameterized SQL, argument arrays not shell commands, validated job types | Malicious filename and query tests |
| Secrets/data exposure | Env/secret store, TLS before exposure, redacted logs, no real client docs | Secret scan, log inspection |
| Replay / forged worker result | Service identity, scoped credentials, lease fencing, idempotency | Stale-token and duplicate tests |
| DoS | Request/body limits, bounded queues, quotas, rate limits, cancellation | Saturation experiment |
| Supply chain | Lock versions, scan dependencies/images, document remediation | CI report |
| Data loss | Paired DB/object backups, restore verification, restricted deletion | Restore drill |

FR-004 permits a boolean that can reveal that another owner in the same workspace previously uploaded identical bytes. The lookup stays within the authenticated workspace, and the API never returns the matching owner, document ID or version ID. Ownership checks still apply to every document response and download.

Stage 1 local authentication may use a Spring Security dev-only in-memory adapter with two test users and externally supplied passwords; bind to loopback, disable in non-dev profile. Never deploy with development credentials. Stage 4/9 use OIDC provider and validate issuer, audience, expiry; enforce authorization within services even behind gateway. Worker credentials must not allow cross-workspace arbitrary reads. Record audit actor, action, resource, time, outcome, correlation ID; do not record PDF text, credentials or bearer tokens. No public internet exposure until review of authentication, TLS, isolated parsing, abuse limits, backup and incident readiness. This is a preliminary threat model, not a compliance certification.
