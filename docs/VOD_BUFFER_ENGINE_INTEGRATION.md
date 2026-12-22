# QilinTV VOD + Buffer integration

## Source lineage

- Host dependency baseline: `experiment/okhttp4-compat-minimal-2026-12-21` at `26bafb4812bd0935869378c2c55273ea4119f9d7`.
- Host adapter source: `integration/qilin-vod-host-adapter-2026-12-20` at `c41b5461b0332e2bb983afc7c3d4e14922c2cfd8`.
- Buffer P0 source: `experiment/independent-buffer-system-p0` at `2a87c1378c64b6f44b64a9fc0aa718f0f20369b2`.
- Engine source with the upstream injection API: `danqilin710/qilin-playback-engine` at `2130a95d2de7381c9f3e440d681ec9c079c6ed42f085ba37b21960ac79036f07`.

The API-21 Engine is compiled as a local Android library from the vendored Java sources. The local, previously untracked `app/libs/qilin-playback-engine-api21-compat.aar` is excluded to prevent duplicate Engine classes.

## Read path

```
Media3 Loadable / Extractor
    -> VodPlaybackReadCoordinator
    -> VodUpstreamFactory
       -> FOREGROUND / PREFETCH: shared producer namespace
       -> FOREGROUND_BYPASS: isolated producer namespace
    -> BufferRepository / BufferStream
    -> OkHttp 4.12.0
```

The Engine's existing `SimpleCache` remains responsible for persistent cache spans and validated-generation reuse. Buffer P0 supplies bounded in-memory producer/reader sharing below the Engine's upstream DataSource boundary.

Each Engine DataSource owns an independent `ReaderLease`. Closing one reader does not cancel a producer while another reader remains attached. When the last reader closes while production is still running, the producer is cancelled so an abandoned stream cannot hold memory indefinitely. Engine `TaskCallScope.cancel()` and `finish()` close the task-scoped DataSource wrapper; this releases only that task's reader, so another foreground or prefetch reader can continue using the producer.

The current producer registry deduplicates identical semantic requests with the same byte-range start and length. It does not yet coalesce partially overlapping ranges. A bypass request uses a distinct namespace and never enters the Engine SimpleCache path.

## HTTP behavior

- Request headers from `VodRequest` are forwarded without logging.
- `Accept-Encoding: identity` is used to preserve byte-range offsets.
- A 206 response must contain a valid `Content-Range` whose start matches the requested position.
- If a server ignores Range and returns 200 for a non-zero position, the adapter skips the leading bytes before publishing the requested range.
- Response URI, headers, content type and effective range length are exposed through Media3 DataSource metadata.
- Weak-validator and unvalidated representations are session-only Buffer identities. Only immutable revisions and validated strong ETags can use cross-session identity.

## Current integration gate

`PlayFragment` now has an explicit Debug-only route through the host adapter. The Release build integration still returns `false`, so Release playback continues through the existing Doikki path. The Debug route currently accepts only classified progressive MP4; unsupported formats and rejected requests fall back to Doikki. This keeps production behavior unchanged until the integrated Buffer/Engine chain passes compile, unit, and device runtime gates.

A source commit or successful compile is not proof of stable playback. Runtime validation must still cover progressive MP4 playback, seek/range behavior, prefetch-to-foreground handoff, cancellation with multiple readers, surface lifecycle, and asynchronous release.
