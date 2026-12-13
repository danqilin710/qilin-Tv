# QilinTV Playback Causal Observability

## Baseline
- Branch: `test/vod-playback-optimization-full-observability`
- Commit: `e5a16db9c66701c5ee29565d887879cf0b3dc9a3`
- Media3: `1.3.1`
- NextLib: `0.7.1`

## Source map

| Boundary | Class / method | Observation |
|---|---|---|
| Network supply | `WarmMediaDataSource.open/read/close`, `PlaybackHttpEventListener`, shared segment stream | DataSource `uriHash` and OkHttp `urlHash` now use the same SHA-256 prefix; both expose the same `PlaybackTraceLog.nowNs()` monotonic timebase. Pair `request` with HTTP `requestId` by fingerprint and the `openStartedNs` → `data_open_end` interval containing `callStartedNs`. |
| Extractor production | `MyBundledHlsMediaChunkExtractor.TracingTrackOutput.sampleMetadata` | Existing sample submission event; now also records latest produced media time by track type |
| Sample consumption | `SampleStream.readData/skipData` | Added transparent downstream stream decorator |
| Queue lead | latest produced timestamp minus latest consumed timestamp | Added `producerLeadUsEstimate`; not an exact SampleQueue depth |
| Renderer progress | `Renderer.render`, `getReadingPositionUs`, `getMediaClock` | Added one-second `renderer_window` summaries |
| Decoder/output symptoms | AnalyticsListener decoder lifecycle, video processing offsets/drops, audio underruns, first frame and player state | Existing events retained and correlated by session/time |

## Injection design

1. Keep DataSource and Extractor observation paths unchanged.
2. Decorate the renderer arrays returned by the currently selected factory: both Media3 default and NextLib 0.7.1 paths are covered.
3. Wrap each renderer's incoming SampleStream. Forward every method argument and return value unchanged.
4. Aggregate SampleStream read results and renderer-call timings on the playback thread; emit at most one summary per second per audio/video renderer.
5. Delegate renderer lifecycle, capabilities, stream state, messages and MediaClock unchanged.
6. Never log URLs, titles, source names, headers, payloads, or user/device identifiers.

## Request-to-HTTP correlation

- `WarmMediaDataSource` assigns a per-open `request` ID and logs `uriHash` using the same SHA-256 prefix as OkHttp's `urlHash`.
- `PlaybackHttpEventListener` records `callStartedNs` and absolute `elapsedNs` using `PlaybackTraceLog.nowNs()`, matching the `elapsedNs` timebase used by data-source events.
- For each data-source open, associate the HTTP `requestId` whose `urlHash` matches and whose `callStartedNs` falls between that request's `openStartedNs` and `data_open_end` timestamp. This closes the ordinary one-open/one-call mapping without logging URLs.
- If the same URL is opened concurrently or causes multiple HTTP calls (for example redirects/retries), retain all candidates and use call ordering plus `callEnd`/`callFailed`; do not force a false one-to-one match.

## Measurement limits

- Media3 1.3.1 exposes SampleQueue read/write indices inside its implementation. This patch does not fork SampleQueue, so it does not claim an exact queued-sample count.
- `producerLeadUsEstimate` compares the latest upstream and downstream media timestamps by track type. Timestamp discontinuities, multiple streams of one type, seeks and reordered samples can affect it.
- A SampleStream read means a sample was handed to the renderer, not proof that a decoder accepted or completed it.
- Exact per-buffer decoder input/output timing requires renderer-specific hooks or a maintained Media3/NextLib source fork. This observation-only patch deliberately avoids replacing decoder implementations or changing codec selection. Existing decoder lifecycle, video processing offsets, dropped-frame events, audio underruns, renderer progress and media clock are used for downstream correlation.

## Interpretation

- Network reads stall, then empty SampleStream reads rise and producer lead shrinks: upstream supply is the leading suspect.
- SampleStream reads continue while renderer reading position advances but audio clock/frame output stalls: investigate decoder and output scheduling.
- Producer lead grows while SampleStream reads remain empty: upstream production is ahead of downstream consumption; verify track mapping and timestamp continuity before attributing this to SampleQueue.
- Renderer windows or renderer states change: correlate with player state, loading, stream replacement, seek and release events.

## Safety

Observation only. No changes to network requests, connection pools, timeouts, LoadControl, prefetch, Extractor parsing, sample contents, codec preference, renderer ordering, or output scheduling.
