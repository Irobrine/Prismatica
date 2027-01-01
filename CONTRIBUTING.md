# Contributing to Prismatica

Prismatica is a fork of [Prism](https://github.com/Yigder/Prism).

Thanks for wanting to help. Bug reports, ideas and pull requests are all welcome.

## Reporting a bug

Open an [issue](../../issues/new/choose) and pick **Bug report**. The most useful things to include:

- Prismatica version (Settings → Backup & about) and your Android or Windows version and device
- Whether you're signed in
- What you did, what you expected, and what happened instead
- For playback or lyric problems: the song (a link is perfect)

Logs help a lot with playback problems. With USB debugging on, `adb logcat` while it happens and attach the part around the error. Please look through it first and remove anything personal.

## Building

### Android app (`:app` and `:core`)

You need JDK 21 (or JDK 17+) and the Android SDK (compile SDK 37). On Windows use `.\gradlew.bat`.

```bash
./gradlew :app:assembleDebug
```

To try your build without touching an installed Prismatica, build a side-by-side copy. It installs as `com.prism.music.dev` with its own data:

```bash
./gradlew :app:assembleDebug -PsideBySide
```

For a release build, the APK lands in `app/build/outputs/apk/release/`:

```bash
./gradlew :app:assembleRelease
```

Without a `keystore.properties` (and its keystore) in the project root, release builds are signed with the debug key so they install directly. Official releases use Prismatica's own key, so to install a self-built APK you first need to uninstall the official one. Release builds are deliberately unminified, because NewPipe Extractor and Rhino rely on reflection.

### Windows desktop app (`desktop/`)

The desktop app is a standalone Gradle project under `desktop/` that shares `:core` and uses JDK 17:

```bash
./gradlew -p desktop test
./gradlew -p desktop packageMsi
```

## Releasing

Every release carries two downloads, which belong together:

- `Prismatica.apk`, the Android app (built and signed by CI or attached to the release).
- `Prismatica-Setup-<version>.msi` (and its `.sha256` checksum), the Windows desktop app (`desktop/`). Publishing a release runs `.github/workflows/desktop-release.yml`, which tests and packages the MSI on Windows and attaches it to the release. You can also trigger it manually from the Actions tab with the release tag.

## Where things are

| Area | Where |
|---|---|
| Shared models, InnerTube, lyrics, DSP, sync protocol | `core/src/main/kotlin/com/prism/music/` |
| YouTube Music API, parsing and search ranking | `app/src/main/java/com/prism/music/data/innertube/` |
| Stream resolving | `app/src/main/java/com/prism/music/data/stream/` |
| Lyric providers, enhancement, and TTML / LRC / QRC / YRC / KRC parsers | `app/src/main/java/com/prism/music/data/lyrics/`, `data/enhance/` |
| Made for you, Blend and song recognition | `app/src/main/java/com/prism/music/data/foryou/`, `data/blend/`, `data/recognize/` |
| Playback service, audio effects, Sing, DJ mode, Android Auto | `app/src/main/java/com/prism/music/playback/` |
| Prism Connect (casting, browser remote, handoff) & Phone-Desktop Sync | `app/src/main/java/com/prism/music/connect/`, `sync/` |
| Downloads and Smart Downloads | `app/src/main/java/com/prism/music/download/` |
| Android Compose UI and design kit | `app/src/main/java/com/prism/music/ui/` |
| Windows Compose Desktop app (player, WASAPI, sync, GPU enhance) | `desktop/src/main/kotlin/desktop/` |

Stack: Kotlin, Jetpack Compose (Material 3) & Compose Multiplatform Desktop, Media3 ExoPlayer and MediaSession, Room, DataStore, OkHttp, kotlinx.serialization, Coil, WorkManager, NewPipe Extractor, ONNX Runtime.

## Tests

```bash
./gradlew :core:test :app:testDebugUnitTest
./gradlew -p desktop test
```

For a fast inner loop, run one class or method (add `--offline` when dependencies and Robolectric's SDK jars are
already cached, and `--rerun` only to force a test task Gradle considers up to date):

```bash
./gradlew :app:testDebugUnitTest --tests 'com.prism.music.FeedRulesTest' --offline
./gradlew :app:testDebugUnitTest --tests 'com.prism.music.FeedRulesTest.theListenersOwnBestPartWins' --rerun --offline
```

The test task prints failures only by default; `-PtestLog` restores per-test PASSED lines and standard streams.
`-PtestWorkers=N` overrides the default fork count (half the available processors).

Some tests call live YouTube Music and lyric endpoints, so they need a network connection and can occasionally fail when those services are slow or change their results. If one of those fails, run it again on its own before assuming your change broke it.

If you change a screen background, run `BackdropRenderTest` and look at the contact sheets it writes to `app/build/backdrop-previews/`.

## Pull requests

- Keep each pull request to one change, and say what it fixes or adds and how you checked it (which phone, PC, or emulator; light and dark mode for UI changes).
- Keep parity between the Android app and the Windows desktop app (`desktop/`): when a feature, setting, behavior, or fix changes on one platform, make the matching change on the other too (or say why it only applies to one).
- Match the surrounding code: Kotlin, Jetpack Compose, the same naming and comment style. Dependencies are wired by hand in `AppContainer.kt` (no Hilt/Dagger).
- Don't enable R8/minification. NewPipe Extractor and Rhino rely on reflection.
- New libraries need a license compatible with GPL-3.0, and an entry in `ui/screens/LicensesPage.kt` (plus its license text in `app/src/main/assets/licenses/` if it isn't one already there).

## Translations

Prismatica's text lives in `app/src/main/res/values/strings.xml` (English) and one `values-xx/strings.xml` per language. The translations were made by Claude, an AI, so some words will read oddly. Corrections are very welcome:

- Edit that language's `strings.xml` and open a pull request. Change only the text between the tags, never the `name="…"`.
- Keep every placeholder (`%1$s`, `%2$s`, `%s`, `%%`) in the translation. You can move them around in the sentence. Write an apostrophe as `\'`.
- `TranslationsTest` checks each language against the English (nothing missing, the same placeholders). Run it with `./gradlew :app:testDebugUnitTest --tests '*TranslationsTest*'`. It's also run before your pull request is merged.
- To ask for a new language, open an issue.

## Ground rules

- **Privacy.** Prismatica has no server and no telemetry, and that's not going to change. Listening history, Replay and settings stay on your devices. Pull requests that add analytics, crash reporting services or tracking won't be merged.
- **Your YouTube session stays in Prismatica.** Never send YouTube cookies or account details to any third-party service.
- Prismatica is unofficial and not affiliated with Google or YouTube. Keep it that way in names, icons and wording.

## License

Prismatica is licensed under the [GNU General Public License v3.0 or later](LICENSE). By sending a contribution you agree that it's licensed the same way.
