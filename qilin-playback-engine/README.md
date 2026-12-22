# Vendored API-21 Qilin Playback Engine

This source snapshot is vendored from `danqilin710/qilin-playback-engine`
at commit `2130a95d2de7381c9f3e440d681ec9c079c6ed42f085ba37b21960ac79036f07`,
which is based on the frozen API-21 / Media3 1.3.1 compatibility source
`818521ae91be224f1b1d6c6c1dab07cfca1f4db66118150d7e16a31b403552c0`.

The Engine API additions in that source snapshot are the request-aware
`VodUpstreamFactory` seam and task-scoped DataSource cancellation binding. The
Engine's `TaskCallScope.cancel()` and `finish()` close only their own wrapped
DataSource; the Buffer adapter cancels a shared producer only after its last
reader releases it. QilinTV compiles it as a local Android library so
the app does not depend on a locally untracked AAR file. The previous local
`qilin-playback-engine-api21-compat.aar` is excluded from the app file tree
to prevent duplicate classes.

Compatibility target:
- minSdk 21 / compileSdk 34
- Java 8 bytecode
- Media3 1.3.1
- OkHttp 4.12.0 (host-selected)
- API-21 stream-support backports

The host owns the injected Buffer adapter. Engine freshness probes and its
SimpleCache policy remain Engine-owned. Do not copy the modern minSdk-24
Engine baseline into this module.
