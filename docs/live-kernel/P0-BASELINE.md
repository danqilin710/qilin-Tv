# Qilin Live Kernel — P0 Isolation Baseline

## Scope

P0 establishes an API boundary and records the legacy baseline. It does not
instantiate a new player, route UI events to a new engine, change player
selection, or alter any network/playback behavior.

## Source baseline

- Repository: `danqilin710/qilin-Tv`
- Base branch: `test/playback-causal-observability`
- Base commit: `6a89705625f83558c2c2a549f2ecfd672431fe59`
- New branch: `experiment/fongmi-live-kernel`
- Android application namespace: `com.github.tvbox.osc`
- Java source/target compatibility: Java 8
- minSdk: 21
- Media3 baseline: 1.3.1
- OkHttp baseline: 3.12.11

## Existing playback paths to preserve

### Legacy live

`LivePlayActivity` owns the existing live UI and currently delegates player
selection/settings to `LivePlayerManager`. The activity releases its current
video view in its existing lifecycle and switching paths. P0 does not change
these call sites.

### VOD

`PlayActivity` and its Doikki/ExoPlayer path remain outside this migration.
No VOD source, player factory, media source, DataSource, renderer, dependency,
or lifecycle code is to be modified by the live-kernel work.

## P0 API boundary

The new API lives under `com.qilin.tv.livekernel.api`:

- `LiveKernel`: creates a session from an immutable request.
- `LiveKernelSession`: owns one session and exposes surface/playback/release operations.
- `LiveKernelListener`: reports session-scoped state and errors.
- `LivePlaybackRequest`: immutable URL, request headers, and user-agent input.
- `LivePlaybackState`: implementation-neutral state vocabulary.

There is intentionally no concrete implementation, default factory, service
registration, feature flag, or call site from `LivePlayActivity` in P0.
The legacy player remains the only active playback route.

## Resource ownership contract

1. One `LiveKernelSession` owns one player instance and its media pipeline.
2. A session must release idempotently.
3. The session must detach its output surface before releasing the player.
4. All session callbacks carry a session ID; callers must ignore stale IDs.
5. A session owns/cancels its own network calls, DataSources, readers, and
   producer flows. A reader must never release a producer owned by another
   session.
6. Request headers and URLs may contain credentials. They must not be emitted
   in logs, crash breadcrumbs, or persistent diagnostics.

## P0 acceptance gate

- [ ] New API compiles with Java 8 and minSdk 21.
- [ ] No new Media3, OkHttp, FFmpeg, or other dependency is introduced.
- [ ] No existing live or VOD playback call site is changed.
- [ ] No player is created and no new network request is issued by the API.
- [ ] Existing live playback remains on `LivePlayActivity` + `LivePlayerManager`.
- [ ] VOD remains on its existing `PlayActivity` path.
- [ ] Existing warm-cache/shared-stream tests remain unchanged and pass.
- [ ] Build and device smoke test show no regression in legacy live and VOD.

## Rollback

P0 can be rolled back by reverting its single commit or deleting only the
`com/qilin/tv/livekernel/api` package and this document on this branch.
No legacy source or runtime configuration needs to be restored because P0
does not wire the new API into the application.
