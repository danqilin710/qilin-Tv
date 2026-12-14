# Qilin Playback Engine

An isolated Android Library module built on the native AndroidX Media3 ExoPlayer.

## Scope of the first milestone

- VOD-first playback facade for progressive media, HLS, and DASH.
- No Activity, UI, application database, source parser, or QilinTV business dependency.
- No FongMi kernel, NextLib, custom Extractor, or custom buffering policy.
- Existing Media3 1.3.1 dependency alignment is intentional for the first integration-safe baseline.
- Live playback is not migrated in this milestone; the current QilinTV live path remains untouched.

## Host usage

The host creates QilinPlaybackEngine, attaches engine.player to a Media3 PlayerView,
and calls release() when the playback session is finished.

The host application remains responsible for declaring android.permission.INTERNET.

## Validation boundary

Build and unit-test this module independently before connecting it to :app.
Do not change the host application's player selection or playback route as part of this milestone.

## Next milestones

1. Establish a repeatable VOD baseline on the target Android TV device.
2. Add structured load, read, queue, decoder, and dropped-frame diagnostics.
3. Evaluate HTTP connection reuse and custom DataSource behavior using evidence.
4. Tune buffering only after identifying the first causal supply deficit.
