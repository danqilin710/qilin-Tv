# Qilin Playback Lab

Standalone Android host app for validating `Qilin Playback Engine`.

## Scope

- Depends only on `:qilin-playback-engine` and Media3 UI.
- Does not depend on the QilinTV `:app` module.
- Does not modify or replace QilinTV playback code.
- No analytics, telemetry, account integration, or URL persistence.
- Enter a media URL locally to test MP4, HLS, or DASH. MIME type is optional.

## Initial validation

1. Load a known-good MP4, HLS, and DASH VOD URL.
2. Confirm prepare, first frame, pause/resume, seek, and end-of-stream.
3. Switch between different media URLs repeatedly.
4. Run a long-duration playback session and record stalls/errors.
5. Compare the same URL/device/network against the current QilinTV player only after the Lab baseline is stable.

The event panel reports player state, first-frame events, and player errors. It is not yet a network/decoder deep-diagnostics system.
