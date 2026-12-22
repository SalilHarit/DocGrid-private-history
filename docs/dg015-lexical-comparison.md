# DG-015 C1: deterministic authorized pairwise comparison

GET /api/v1/compare?left=<document UUID>&right=<document UUID> (dev profile,
search enabled, USER role; no-store). Both documents must be distinct and
owned by the authenticated principal in the current workspace; missing and
foreign documents both return 404. Exact SHA-256 and original size match
reported separately as EXACT_BYTES, independent of indexed text. No merge,
write, deletion, duplicate classification mutation or user confirmation workflow.

Use current versions and latest successful integrity-version-1 job with
matching successful attempt; order by updated_at then ID. If either result
is absent or not exactly bound in the index projection, INDEX_PENDING.
NO_TEXT and INSUFFICIENT_TEXT (<5 unique lexemes) produce no score. For
text comparison use distinct terms from the existing bounded chunk tsvectors,
deduplicated across windows. Jaccard = intersection / union. Fixed heuristic
0.75 for advisory suggestion only. Same-scope exact job descriptor and
reader role binding; no direct raw-text access and no new migration.
Return IDs, status, score and advisory flag only (no text, object keys or
credentials). Recheck authoritative current versions and descriptors after
index query, return 409 on change; absence/ownership loss returns 404.
Queries use the existing bounded restricted search pool and timeout.

Limitations: term-set similarity ignores order, repeated terms, negation,
layout and semantics. It can miss reworded versions and generate false
positives from shared vocabulary. The labeled API fixture includes an
intentional same-vocabulary negative example to demonstrate this limitation.
Fixture labels and threshold are synthetic engineering examples, not
calibrated product quality. Precision/recall printed by the test; larger
labeled PDF/semantic evaluation and automated candidate discovery remain.
Pairwise only: never scans an entire corpus. The exact detection remains
separate from suggestions. Latest succeeded but not yet indexed result
does not silently fall back to earlier version or processor. Comparison
is not cached; authority and index dependency failures return 503.

Local verification: 12/12 focused and 389/389 regression tests passed on 22 December 2026. Synthetic comparison metrics: TP=2, FP=1, FN=0, TN=1; precision=0.6667, recall=1.0000, F1=0.8000. No failures, errors or skipped tests.
