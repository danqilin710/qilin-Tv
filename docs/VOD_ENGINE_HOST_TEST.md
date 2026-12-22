# QilinTV isolated VOD engine host test

## Scope and safety boundary

This entry point exists only in the debug source set:

- Activity source: `app/src/debug/java/com/github/tvbox/osc/playback/test/VodEngineHostTestActivity.java`
- Debug manifest: `app/src/debug/AndroidManifest.xml`
- It is not declared in the production manifest and is absent from release source compilation.
- The Activity requires the Android `DUMP` permission for explicit external launch (ADB shell is the intended caller).
- It does not reference `PlayActivity`, `PlayFragment`, `MyVideoView`, or the production playback routing path.
- It does not change `app/build.gradle`, dependency versions, or production playback behavior.

The test page creates `Media3VodEngineAdapter` directly, accepts a Progressive HTTP(S) URL and optional request headers, and provides Prepare, Play, Pause, Seek +30s, Stop, Clear Surface, Attach Surface, Release, and Recreate Engine controls. URL and header values are deliberately excluded from diagnostic logs.

## Build and install

From the repository root in PowerShell:

```powershell
.\gradlew.bat :app:installUniversalGenericNormalDebug --no-daemon
```

## Launch

Supply a direct Progressive HTTP(S) media URL. Do not use HLS/DASH manifests, live streams, DRM URLs, local parser/proxy URLs, or unknown formats in this first pass.

```powershell
D:\platform-tools\adb.exe shell am start -n com.qilin.tv/com.github.tvbox.osc.playback.test.VodEngineHostTestActivity --es url "https://YOUR-PROGRESSIVE-VOD-URL"
```

The URL is passed as an Activity extra and is not written to Logcat. Optional headers can also be entered in the page, one per line as `Name: value`; header values are not logged.

## Test sequence

1. Activity opens and reports `ENGINE_CREATED`. This exercises host-side adapter construction and runtime class loading.
2. Wait for `SURFACE_CREATED` and `SURFACE_ATTACHED`.
3. Press Prepare, then Play. Confirm BUFFERING transitions to READY and playback position advances.
4. Press Seek +30s. Confirm position advances to the requested target and playback resumes.
5. Exercise Pause, Play, and Stop.
6. Press Clear Surface, then Attach Surface. Confirm no crash and video output can resume.
7. Press Release. Wait for `ENGINE_RELEASED cleanupComplete=true`; only then press Recreate Engine.
8. Close the Activity and inspect Logcat for crashes or linkage errors.

Useful Logcat filter:

```powershell
D:\platform-tools\adb.exe logcat -s QilinVodHostTest QilinVodEngineAdapter ExoPlayerImpl
```

## Stop conditions

Stop the run immediately on `NoClassDefFoundError`, `ClassNotFoundException`, `NoSuchMethodError`, `VerifyError`, or an OkHttp/Okio linkage failure. Preserve the complete exception and device API level. Do not change dependency versions as part of this test.

A successful Activity launch proves only construction/class loading. A successful Prepare/Play proves the tested URL can be read and decoded in this host. Seek and lifecycle operations must be recorded separately. No result from this debug host authorizes production routing changes.
