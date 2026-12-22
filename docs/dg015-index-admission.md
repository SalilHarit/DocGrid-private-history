# DG-015 S1: durable index admission

M07 already commits the result-availability projection with its inbox row
before committing the Kafka offset. V13 records one pending admission per
completed job in the same transaction using an invoker-rights trigger.
The same-schema FK binds admission to the immutable result metadata.
Backfill covers V12 rows already acknowledged before M08; reinstalling or
replaying events is not required. The trigger is compatible with the existing
consumer distribution and does not fetch text or call another service.
No new read permissions for the API or relay. No queue mutation permissions
for the indexer until a later fenced execution protocol is designed.

S1 gates: concurrent duplicate and Kafka replay leave one admission;
failed admission rolls back inbox and projection; V12-to-V13 migration
backfills without duplicate rows; role boundary checks and full regression.
All tests use disposable infrastructure. No live database is migrated here.
Local verification 22 December 2026: 7/7 focused and 358/358 regression passed; no skips, failures or errors. Result retrieval, leases, lexical
search, Redis and Spring AI are subsequent increments.
