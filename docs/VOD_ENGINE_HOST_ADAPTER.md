# QilinTV progressive VOD host adapter

## Boundary

This branch contains only the engine-neutral playback contract and the Media3-specific adapter.
It does not route playback from PlayFragment, replace MyVideoView, change player selection,
or alter the existing Doikki fallback. Production playback behavior remains unchanged.

## Exact engine artifact used by the API 21 smoke test

The API 21 smoke host exercised the compatibility POC AAR, not the modern stable AAR:

- Engine source commit: 818521ae91be224f1b1d6c6c1dab07cfca1f4db66118150d7e16a31b403552c0
- GitHub Actions Run: 50593140711
- Artifact ID: 17352253814
- Artifact name: qilin-playback-engine-api21-media3-1.3.1-okhttp-3.12.11-poc
- AAR SHA-256: 23f78ce71871196270002000f1d9607bf7dd6cd4878cbb916d445b9c93c561cf
- Compatibility line: API 21, Media3 1.3.1, OkHttp 3.12.11, Okio 1.15.0

The frozen modern stable AAR at d8590e46f1772f4a6f70f379dd2c272d59fc05a014ab170fc1f59272ba7fa2a3
is a separate artifact with minSdk 24. Do not substitute it into this minSdk 21 host.

## Local compile setup

Download the artifact ZIP from the engine repository's Run #28, extract
compat-poc/build/outputs/aar/compat-poc-release.aar, and copy it to:

app/libs/qilin-playback-engine-api21-compat.aar

The existing app/build.gradle already includes *.aar from app/libs; no Gradle dependency
declaration change is required for this local compatibility probe.

Then run the compile-only host check:

./gradlew :app:compileUniversalGenericNormalDebugJavaWithJavac --no-daemon

## Dependency caveat

The compatibility AAR POM declares Okio 1.15.0, while this QilinTV branch directly declares
Okio 3.3.0. A local AAR in app/libs does not import its Maven POM transitives automatically.
The host compile and resolved runtime dependency graph must therefore be checked explicitly.
Do not infer runtime compatibility from the API 21 Smoke Host result alone.

## Integration gate

Before any PlayFragment routing change:

1. Compile the host against the exact AAR above.
2. Inspect the resolved Media3, OkHttp, Okio, and stream-support dependency graph.
3. Run the adapter in an isolated host and verify initialization, playback, seek, pause,
   resume, stop, surface detach/reattach, and asynchronous release.
4. Only then design a narrow Progressive HTTP VOD route gate. HLS, DASH, live, DRM,
   external-player routes, local parser/proxy URLs, and unknown formats stay on the
   existing player unless separately validated.
