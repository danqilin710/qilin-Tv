# QilinTV Playback Optimization Plan

## Guardrails

- All P1 work stays on `test/vod-playback-stability-p1`, created from the frozen `stable/playback-baseline-2026-12-15`; never write to `main` or the stable baseline.
- Keep playback behavior frozen: no changes to `xv0`, `uk0`, `SharedSegmentStream` production read/write semantics, renderer/decoder behavior, track selection, player selection, LoadControl, buffering thresholds, or playback retry policy. Diagnostic-only instrumentation may be added to `WarmMediaDataSource`, Media3 callbacks, and the TS extractor, provided it does not change read/write results, ordering, ownership, or timing policy.
- Do not change OkHttp client identity, connection pools, cache configuration, timeouts, redirects, TLS, or protocol behavior.
- Do not change production `qilin.json`.
- Low-risk and medium-risk work may be implemented on this branch. High-risk work remains audit/design only until separately authorized.
- Each change must be isolated, buildable, and reversible.

## Priority and scope

### P0 — Preserve a reliable baseline

Use the existing branch baseline and existing playback logs first. Keep the point-of-view on VOD continuity: initial start, uninterrupted playback, seek recovery, and 20–30 minute stability. Live source freshness and channel switching follow after VOD is stable.

### P1 — Low-risk observability (implementation in progress on `test/vod-playback-stability-p1`)

- Record shared-drain executor backpressure when the bounded executor invokes `CallerRunsPolicy`.
- Record shared-drain first-byte latency, read-call count, total/max read duration, slow reads (>=250 ms), bytes delivered, termination reason, and Response close duration.
- Correlate each VOD request, player start, Media3 state/loading callback, video first frame, DataSource request, and TS extractor instance with an in-process opaque session ID.
- Record DataSource read-call count, total/max read duration, slow reads (>=250 ms), and first-byte latency from DataSource open.
- Record TS extractor input-position advancement and read-duration summaries every 1,000 read calls to limit log volume.
- Observe Media3 playback state, loading state, video first frame, and audio underruns through listeners only; do not change renderer or player behavior.
- Keep JVM unit tests independent of Android mock clock methods through the existing monotonic-clock fallback in `PlaybackPerfLog`.

These are diagnostic-only changes: they must not alter requests, bytes, read order, buffering, player behavior, or resource ownership.

### P2 — Medium-risk prefetch resource bound (already present; retain and test)

- Bound the warm-segment drain executor to 4 workers and 8 queued tasks.
- Use `CallerRunsPolicy` as explicit backpressure rather than allowing an unbounded queue of tasks holding open HTTP responses.
- Retain deterministic tests proving that closing a shared-stream reader wakes a blocked read and producer failure wakes a blocked reader.
- Do not change worker count, queue capacity, rejection policy, stream idle limits, or cache limits without a separate measurement-backed change.

This is outside Media3's consumer/read path, but it can affect the source-probe caller under saturation; therefore it is classified medium risk and must be validated with concurrent-source tests and real-device playback.

### P3 — Medium-risk tests only

- Extend tests around stream completion/failure/cancellation and cache eviction only when they can be exercised deterministically without changing production playback semantics.
- Verify response ownership at both handoff branches: caller closes when handoff does not occur; drain worker closes after successful handoff.
- Verify bounded-executor saturation does not leak a Response or leave a registered shared stream behind.

Do not implement speculative timeout, buffer-size, cache-size, connection-pool, or concurrency tuning.

## Explicitly excluded — high risk / frozen playback chain

- Any edits to `xv0` / `uk0` read, wait, wakeup, cancellation, or fallback behavior.
- Any edits to Media3 `LoadControl`, sample queues, renderer scheduling, audio/video decoder configuration, or player selection.
- Any OkHttp client consolidation, `newBuilder()` sharing changes, connection-pool changes, DNS changes, or timeout changes.
- Any HLS playlist rewrite, segment request semantics, protocol/Range behavior, or live-source switching policy.
- Any dependency upgrade or native decoder replacement.

These require a separate evidence review and explicit authorization.

## Acceptance gates

1. Git diff confirms `main` is unchanged and the test branch is based on the current `main` ancestor.
2. Unit tests pass, including stream close/failure wakeup and cache behavior tests.
3. Universal debug APK builds successfully.
4. Real-device VOD test: start, uninterrupted playback, seek forward/backward, recovery after temporary network stalls, and 20–30 minute run.
5. Compare logs by session/request ID: probe network cadence, DataSource read cadence, TS extractor input advancement, Media3 loading/state transitions, audio underruns, and first-frame timing.
6. Only after VOD acceptance, test live source freshness, channel switching, and first-segment recovery.
7. No merge to `main` without a separate explicit user instruction.
