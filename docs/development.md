# Developing Recall

Recall lives in `tool/`; everything else in this repository is the [light-sdk](https://github.com/lightphone/light-sdk) fork it builds against.

## What you need

- **JDK 17.** The SDK's Gradle plugin pins a Java 17 toolchain (`jvmToolchain(17)` in `plugin/`). Android Studio's bundled JDK 21 can run Gradle but doesn't satisfy that toolchain, so install a JDK 17 where Gradle can find it, or run Gradle with `JAVA_HOME` pointing at one.
- **The Android SDK**, which Android Studio installs.
- **Android Studio Narwhal Feature Drop (2025.1.2) or newer**, if you want to open the project in the IDE: it uses AGP 8.12 and Gradle 9, which older versions refuse to sync ([compatibility table](https://developer.android.com/build/releases/about-agp)). The command line works regardless.
- **No GitHub token.** Since SDK 0.4.2 the keyboard library resolves from JitPack (`com.github.lightphone:light-keyboard`).

## Build and test

```
./gradlew :tool:testDebugUnitTest   # JVM unit tests
./gradlew :tool:installDebug        # build and install on the connected device or emulator
./gradlew :tool:assembleRelease     # minified (R8) release build
```

Without the release keystore (see the top of `tool/build.gradle.kts`), `assembleRelease` falls back to debug signing. That's fine for checking that R8 is happy; Light signs the builds it makes.

### What runs when

| When | What |
|---|---|
| A PR into `main` ([`pr-check.yml`](../.github/workflows/pr-check.yml)) | `./gradlew check` on the PR merged with `main`: every module's unit tests, debug and release, including the live sync tests below, and Android lint. Alongside it, the minified release build. |
| A push to `main` ([`ci.yml`](../.github/workflows/ci.yml)) | Recall's unit tests with coverage, and a debug build. Coverage goes to [Codecov](https://codecov.io/gh/ChopinDavid/recall-lightos) for information; it never fails a build. |
| By hand, before a release | [`scripts/recall-check.sh`](#end-to-end-check-and-sandbox-macos), which drives the app and runs the [device tests](#device-tests) on the emulator. |

Apart from stress marks, which the device tests cover, no automated check looks at how the screens are laid out, or runs on LightOS itself: its keyboard app, its font, push notifications and special permissions. After changing any of that, look at it on the emulator or a phone.

The emulator's fonts aren't the LP3's. There the main font is Akkurat, which has no Cyrillic, so Android draws Russian in the next font that has it: Noto Sans CJK, where the emulator uses Roboto. To see Russian as the LP3 draws it, put a font without Cyrillic in Roboto's place until the emulator restarts: `adb root`, `adb push` it to `/data/local/tmp/`, then in `adb shell`, `chcon u:object_r:system_file:s0` it, `mount --bind` it over `/system/fonts/Roboto-Regular.ttf`, and run `stop; start`.

### Device tests

`tool-device-tests` holds the tests that need Android's own fonts and drawing. `AccentsOnDevice` draws stressed Russian words in fonts that fall back the way the LP3's do, and checks from the pixels that each stress mark is over its letter. `scripts/recall-check.sh` runs it; the PR check only compiles it, as it has no emulator. To run it yourself:

```
./gradlew :tool:assembleDebug :tool-device-tests:assembleDebug
adb -s emulator-5554 install -r tool/build/outputs/apk/debug/tool-debug.apk
adb -s emulator-5554 install -r tool-device-tests/build/outputs/apk/debug/tool-device-tests-debug.apk
adb -s emulator-5554 shell am instrument -w com.dvdutch.recall.devicetests/.AccentsOnDevice
```

It's a module of its own because the Light SDK's plugin blocks `android.app` imports anywhere in `tool/`, and a plain `Instrumentation` because `androidx.test` isn't on the SDK's list of allowed dependencies. None of it is in Recall's APK.

### Live sync tests

`LocalEngineApiTest`, `PeriodicSyncTest` and `SyncControllerTest` include tests that drive rslib's real sync client against a throwaway Anki sync server (`ThrowawaySyncServer`). They skip unless `RECALL_SYNC_TEST_PYTHON` points at a Python with the `anki` package. The PR check sets that up, and fails if any of Recall's tests skip. To run them yourself:

```
python3 -m venv ~/.cache/recall-check/anki-25.9.2
~/.cache/recall-check/anki-25.9.2/bin/pip install anki==25.9.2
RECALL_SYNC_TEST_PYTHON=~/.cache/recall-check/anki-25.9.2/bin/python ./gradlew :tool:testDebugUnitTest --rerun
```

Keep the `anki` version in step with `anki-android-backend` in `tool/build.gradle.kts` (`0.1.64-anki25.09.2` means Anki 25.9.2). `--rerun` matters: the variable isn't a task input, so Gradle would otherwise reuse an earlier run in which these tests skipped. `scripts/recall-check.sh` sets all of this up for you.

## The Light Phone III emulator

Light's emulator spec ([light-sdk README](https://github.com/lightphone/light-sdk#quickstart)): a 1080 × 1240, 3.92" screen, API 34, no Google Play. In Android Studio's Device Manager:

1. Create a virtual device with a new hardware profile: 1080 × 1240 px, 3.92".
2. Pick the API 34 **Default Android System Image** (AOSP; under ARM Images on Apple silicon), not a Google APIs or Google Play image.
3. Name it `Light_Phone_III_API_34`, which is what `scripts/recall-check.sh` looks for (or set `RECALL_AVD`).

Things to know when running Recall there:

- **Sync endpoint.** The debug build pre-fills `http://10.0.2.2:8080/`, which is the host computer's `localhost:8080`.
- **Text entry.** There's no LightOS keyboard app, so `editText` falls back to the SDK's embedded keyboard, shown on a screen of its own.
- **LightOS features.** Push notifications and special permissions need Light's LightOS emulator app installed as a system app ([docs/system_app](system_app)). To bind Recall to it, follow the comment above `serverPackage` in `tool/lighttool.toml`: swap in `com.thelightphone.sdk.emulator` locally, build with `-DlightSdk.allowAltServerPackage=true`, and don't commit the swap, since Light's build service only accepts `com.lightos`.
- **Grey strips at the sides.** Recall is locked to portrait, and Android boxes in a portrait-only app when the space between the system bars is wider than it is tall. The emulator's bars leave 1080 × 1051 px; the phone has none, so Recall fills its screen. For the same on the emulator, switch it to gesture navigation: `adb -s emulator-5554 shell cmd overlay enable com.android.internal.systemui.navbar.gestural`.
- **Audio.** Card audio plays as speech through the SDK's player (`SdkMediaPlayback`), so it's at the media volume, whatever the ringer is set to. With LightOS's emulator app, the volume keys adjust it while it plays and for 5 seconds after; without it, they do nothing in Recall, so set the volume in Android's settings. If card audio is silent, check the media volume, then your computer's sound output, and cold-boot the emulator if you've switched outputs since it started. `adb logcat | grep AudioTrack` shows `frames delivered` when Recall did play the file.

## End-to-end check and sandbox (macOS)

```
bash scripts/recall-check.sh             # full check
bash scripts/recall-check.sh --sandbox   # explore against a local test server
```

The full check runs the unit tests (including the live sync tests), installs the debug build on the emulator, runs the device tests there, and then drives the app on it:

- types a username on the on-screen keyboard, submits, and checks that Back cancels
- starts a throwaway Anki sync server on port 8080 seeded with three cards, enters the password, and downloads the collection
- runs Settings > Test login
- studies every card, including a typed answer
- taps SYNC and checks that the reviews reached the server

It finishes with the minified release build. Results, screenshots and logs go to `build/recall-check/<timestamp>/`.

`--sandbox` starts the same kind of server with a richer collection (nested decks; new, learning and review cards; formatting, MathJax, an image and a sound), signs Recall in as `recalltest` / `recallpass`, and keeps the server running until you press Return.

Both modes clear Recall's data on the emulator, need port 8080 free, and set themselves up on first run: they offer to download a JDK 17 if there isn't one and install Python `anki` into `~/.cache/recall-check` (needs `python3` 3.9+).

## Notes on the code

- **Text entry** goes through `LightScreen.editText`. With LightOS's keyboard app it opens that; otherwise the SDK's editor appears on a screen of its own, which hides the calling screen. The study screen ends the session when it's hidden, so it marks its type-answer editor (`StudyViewModel.startTypeAnswer`) to keep the session open and skip the pause checkpoint while you type.
- **`autoCapitalize = false`** on every field: the 0.2.0 editor never capitalized, and URLs, credentials and typed answers are case-sensitive.
- **The card renderer** is parity-tested against a Python reference (`tool/src/test/resources/parity`). Underline (`<u>`, `<ins>`) is a Kotlin-only addition the reference doesn't emit.
- **No `@EntryPoint`.** Recall doesn't use push notifications, alerts or the Tool Manager, so it has none and the SDK uses its defaults. Keep Recall's code in `com.dvdutch.recall`: Light asks tools not to use its `com.thelightphone` package prefix (0.1.0 still carried the SDK sample's `com.thelightphone.sample.ToolEntryPoint`).

## Updating the Light SDK

Merge upstream rather than rebasing, so Recall's history and release tags stay intact:

```
git remote add upstream https://github.com/lightphone/light-sdk.git   # once
git fetch upstream && git merge upstream/main
```

Upstream's `tool/` is its sample tool. On conflicts, keep Recall's side of `tool/build.gradle.kts`, `tool/lighttool.toml` and `README.md` (the sample's build script, with its `uploadTool` task, doesn't belong in Recall's), and don't let sample files land under `tool/src/main`: anything there ships in Recall, and Light asks tools not to use its `com.thelightphone` package prefix. Upstream's release automation (`.github/workflows/release.yml`, `release-preview.yml`, `.github/scripts/`, `jitpack.yml`, and the "Release script tests" and "Verify JitPack publications" steps in `pr-check.yml`) releases the SDK itself, so if a merge brings it back, delete it again. The same goes for the "Releases" section of `CONTRIBUTING.md`, which describes it.

Light's build server reads `sdkVersion` in `gradle.properties` plus `tool/lighttool.toml`, `tool/build.gradle.kts` and `tool/src/main/` ([required files](repo/README.md#required-files)), so the merge is what moves Recall to the new SDK. Land it on `main` with a merge commit or a fast-forward: squash or rebase merging drops upstream's history, and the next SDK merge then conflicts everywhere.

## Releasing

1. Bump `versionCode` and `versionName` in `tool/lighttool.toml`. Light's dashboard only accepts a `versionCode` higher than the last version listed there.
2. Run `bash scripts/recall-check.sh`: nothing else checks the app on the emulator.
3. Merge to `main`, tag that commit `vX.Y.Z` and push the tag.
4. On [Light's dashboard](https://dashboard.thelightphone.com/), open the tool's page, choose **Submit build**, and enter the tag as the git ref with a short changelog. Light builds `:tool:assembleRelease` from that commit against its own copy of the SDK and signs the APK; `scripts/recall-check.sh` ends with the same build ([submitting your tool](https://github.com/lightphone/light-sdk#submitting-your-tool)).
