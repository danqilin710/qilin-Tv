# Qilin Buffer System — P0

This is an isolated pure-Java Gradle build. It is not included in the QilinTV application settings and is not wired into any player or P1 code.

- `buffer-core`: bounded segmented in-memory stream, independent reader positions, cancellation wake-up and chunk reclamation.
- `buffer-repository`: representation-aware registry, reader leases, producer-handle ownership and TTL/entry eviction. It performs no network I/O.

Run from repository root: `./gradlew -p buffer-system test` (Windows: `gradlew.bat -p buffer-system test`). Uses the repository Gradle 7.5 wrapper and Java 8 source compatibility.

Ownership: one producer owns one writer; every reader owns its own position and lease; closing one reader never cancels another; repository does not create network calls or silently cancel a producer when a reader exits; producer task owner controls its handle. A representation identity is mandatory; URL-only matching is unsupported.

P0 excludes Media3 adapters, P1/QilinTV playback integration, HTTP, disk cache and Ping-Pong double buffering.
