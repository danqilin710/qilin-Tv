# Qilin Buffer System — P0

This is an isolated pure-Java Gradle build. It is not included in QilinTV's application settings and is not wired into any player or P1 code.

## Modules

- `buffer-core`: bounded segmented stream, independent reader cursors, producer completion/failure/cancellation, chunk reclamation, and `MemoryBudget`.
- `buffer-repository`: representation-aware registry, TTL, ReaderLease, ProducerHandle ownership, idle-entry eviction, and one shared hard memory budget for every stream it creates.

## Global memory accounting

Every allocated chunk reserves exactly `chunkBytes` from the repository's `MemoryBudget` before allocation. Reclamation and `dispose()` return the same reservation. The budget's `usedBytes` is the authoritative retained-chunk accounting; it cannot exceed `maxRetainedBytes`.

When the budget is full, the repository evicts least-recently-used entries only when they have no active reader, no running producer, and are terminal (not OPEN). Explicit `trim()` targets 75% of the cap; `trimTo(bytes)` allows a caller to select a lower target. If no entry can be evicted, the producer blocks until a reader releases chunks, a stream is disposed, or cancellation wakes the reservation. A reader lease protects its entry from TTL and memory-pressure eviction.

Per-stream `Limits.maxRetainedBytes` remains an additional cap. It is not a substitute for the repository-wide budget.

## Ownership and cancellation

- One producer owns one writer and is represented by a `ProducerHandle` attached by the task that launched it.
- Each reader owns an independent cursor and a `ReaderLease`.
- Closing/cancelling one reader never cancels another reader or the producer.
- Producer cancellation transitions the stream and wakes blocked readers/writers; producer task cancellation remains owned by the task's handle.
- Repository close detaches entries, invokes producer cancellation outside the repository monitor, disposes streams, and closes the budget.
- Producer completion/failure is explicit: the producer must call `complete()` or `fail(cause)`, then call `detachProducer(key, handle)` in its task's `finally` block to release the repository's handle reference. Terminal streams retain unread data until consumed or evicted.

## Build and stress validation

Run from repository root:

```powershell
.\gradlew.bat -p buffer-system clean test --no-daemon
```

CI runs a clean test build followed by three forced test reruns, including concurrent readers, failure propagation, repeated cancellation, TTL cleanup, memory-pressure eviction, and global-budget backpressure.

## Explicit exclusions

P0 contains no Media3 adapter, no P1/QilinTV playback integration, no HTTP/network producer, no disk cache, and no Ping-Pong double-buffer controller. P1 integration must remain below `CacheDataSource` and above the HTTP upstream; P1 freshness validation and `TaskCallScope` continue to own network identity and cancellation.
