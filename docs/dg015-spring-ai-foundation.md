# DG-015 A1: Spring AI foundation and local embedding adapter

Explicit Spring Boot patch upgrade 4.2.0 -> 4.2.1 to align with Spring AI
2.1.1 GA (December 18, 2026); Java 21 unchanged. Import the exact Spring AI
BOM and direct spring-ai-ollama model dependency (not the auto-config starter).
Maven Central only. No automatic model bean, background pulls, network model
calls during application startup, external API credentials, chat or agents.

BoundedEmbeddingAdapter uses Spring AI EmbeddingModel abstraction with
Nomic document/query prefixes. Max four texts per batch, 1536 UTF-8 bytes
per prefixed input, 768 dimensions, finite nonzero vectors, normalized for
cosine similarity. Single active batch per adapter; reject rather than
queue; fail explicitly on incorrect outputs. Reject calls inside active
Spring transactions. Document chunking and durable admission follow later.

Explicit Ollama transport HTTP 127.0.0.1 only, no proxies/redirects, 3s
connect and 30s read timeout, model management NEVER pull, truncate=false,
2048 context, two CPU threads, 30s keep-alive. The configured model manifest
SHA-256 is checked before and after a batch. Model tag is mutable; a local
trusted server and pinned artifact operationally required; checks cannot
exclude an adversarial change and revert between inventory reads. Response
body cap is post-decoding; local trusted runtime only. No public endpoint
or actual document ingestion in A1.

Model chosen: nomic-embed-text:v1.5 (768 dimensions, ~274 MB). Real smoke
runs separately with synthetic text only, on an existing local Ollama
server at 127.0.0.1:11434. The script checks the published manifest digest
prefix 0a109f422b47 and records the observed full digest only after successful
Java smoke. If server/model missing, install/start local Ollama and run
ollama pull nomic-embed-text:v1.5, then rerun this script with -SmokeOnly.
No install or download of model weights is executed automatically.
Do not expose Ollama to external network or configure cloud models.
Native server/version is not image-pinned in this initial lab smoke;
deployment pinning, network isolation and resource profiling remain pending.

Unit tests use mock EmbeddingModel for validation, capacity, identity drift,
failure recovery, transaction boundary and local-only URL restrictions.
Full regression does not require Ollama (separate JavaExec smoke).
No quality improvement asserted. pgvector, persistence, durable indexing,
authorized semantic discovery and comparative retrieval evaluation follow.
Status: locally verified on 22 December 2026.

## Verification evidence

- Focused adapter tests: 5/5 passed.
- Full regression: 394/394 passed, zero failures, errors or skips.
- Initial upload-recovery assertion failed once; three focused
  reruns and subsequent full regression passed without changes.
  Root cause remains unconfirmed.
- Real Spring AI/Ollama embedding smoke passed.
- Model: nomic-embed-text:v1.5.
- Dimensions: 768.
- Related cosine similarity: 0.80040.
- Unrelated cosine similarity: 0.34232.
- Smoke elapsed time: 1843 ms.
- Full model manifest digest recorded in the model lock file.
- Synthetic evidence only; corpus-level retrieval evaluation pending.
