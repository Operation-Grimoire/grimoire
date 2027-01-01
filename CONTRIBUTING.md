# Contributing to Grimoire

Thanks for helping out. This is the human-facing guide to building, testing, and
shipping changes. For the deep architecture map and the per-screen gotchas, read
[`CLAUDE.md`](./CLAUDE.md) — it's the orientation doc for the codebase (written
for AI agents, but just as useful to people). Treat the **code as the source of
truth**; if a doc drifts, fix the doc in the same PR.

## Prerequisites

- **JDK 17** (CI builds on Temurin 17)
- **Android SDK** — compileSdk API 36.1, minSdk 26, targetSdk 36
- Access to the **`io.grimoire:extensions-api`** Android wrapper and its transitive
  **`io.grimoire:extensions-core`** JVM dependency. API 1.5 also brings the
  `browser-sessions-android` and `browser-sessions-core` artifacts from the
  [Browser sessions repository](https://github.com/Operation-Grimoire/browser-sessions). They resolve from, in
  order, your local Maven cache then GitHub Packages:
  - **mavenLocal** — if you also work on `grimoire-extensions-api`, run
    `./gradlew :core:publishToMavenLocal :api:publishToMavenLocal` there. Select
    that version with `-PextensionsApiVersion=VERSION` if it differs from the
    app's stable pin. Both matching artifacts must be available.
  - **GitHub Packages** — otherwise export `GITHUB_ACTOR` (your username) and
    `GITHUB_TOKEN` (a PAT with `read:packages`) so Gradle can authenticate.
- Optional: a `GITHUB_OAUTH_CLIENT_ID` (gradle property or env) for your own
  OAuth app; not needed just to build.

## Build & test

```bash
./gradlew :app:compileDebugKotlin     # fast typecheck
./gradlew :app:testDebugUnitTest      # JVM unit tests
./gradlew :app:lintDebug              # Android lint
./gradlew :app:installDebug           # install on a connected device
APP_VERSION_TAG=v0.1.0 ./gradlew :app:assembleRelease
```

Run at least `compileDebugKotlin` and `testDebugUnitTest` before opening a PR.
The checks run on `master` after the merge, not on the PR, so nothing there will
catch a failure for you.
Pure projection/logic changes should come with a unit test (see
`LibraryFilterTest`, `ChapterProjectionTest` for the pattern).

Write new screen tests in `app/src/test/screens` using `ScreenTest` (Robolectric).
Assert semantics and actions as in `LibrarySelectionTest`. Move an existing case
when you touch it and the same assertions work on the JVM. Keep Android-dependent
checks in `app/src/androidTest` for process restarts and PIN locks (`LockedOfferTest`),
database upgrades (`ChapterCodecMigrationTest`), WebView pages (`ExtensionHostApiTest`),
APK installation (`PrivateExtensionInstallTest`), the system back gesture (swipe
from the edge) and real layout such as navigation bar insets (`WhatSyncsSheetTest`).

Use Roborazzi only for visual details such as the selected cover border.
Run `./gradlew :app:testDebugUnitTest --tests '*.LibrarySelectionTest'`.
If the picture changes, inspect `app/build/outputs/roborazzi/selected-cover_compare.png`.
Approve an intentional change by copying the adjacent `selected-cover_actual.png`
over `app/src/test/screenshots/selected-cover.png`, rerunning the test and
committing the reviewed image.

For local API development, pass `-PgrimoireApiDir=/path/to/grimoire-extensions-api`
and `-PextensionsApiVersion=VERSION` to use the composite instead of published
packages. Without either property, builds use the `extensionsApi` catalog pin;
`-PextensionsApiVersion=VERSION` also selects another published version. Release
builds must use a concrete release rather than a mutable `-SNAPSHOT` version.
The normal Android build resolves both GitHub Packages repositories with the same
package-read credentials.

### Extension API consumer regression

The `Extension host API` workflow builds the app with its configured published
API version and five extension APKs from a fixed revision of `grimoire-extensions`.
It installs them on a fresh API 35 emulator and runs `ExtensionHostApiTest`.
The APKs use the existing extension source directories; no source implementation
is copied into the app or rewritten for the test.

The tests check host ownership of the cookie/browser APIs, host-written
fixture login cookies followed by a signed-in assertion and logout on all four login sources,
and a controlled rendered page through the API resolved by GalaxyNovels.
They also verify API rejection before cached code or a missing APK can load.
These checks do not establish real-site authentication or challenge handling.
The workflow retains APK hashes and the instrumentation result.

For a local run, use a disposable emulator. Build the host and test APKs:

```sh
bash ./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
adb install -r -t app/build/outputs/apk/debug/app-debug.apk
adb install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
```

Build the five fixture APKs from the workflow's pinned extension revision.
Set `EXT` to that checkout and install its APKs:

```sh
bash "$EXT/gradlew" -p "$EXT" :en-webnovel:assembleDebug :en-azurechronicles:assembleDebug \
  :all-zlibrary:assembleDebug :en-caleredhair:assembleDebug :ar-galaxynovels:assembleDebug
for module in en/webnovel en/azurechronicles all/zlibrary en/caleredhair ar/galaxynovels; do
  artifact=${module//\//-}
  adb install -r -t "$EXT/src/$module/build/outputs/apk/debug/$artifact-debug.apk"
done
```

Then run the regression:

```sh
adb shell am instrument -w -r \
  -e class io.grimoire.app.extension.ExtensionHostApiTest \
  -e extensionApiFixtures true \
  io.grimoire.app.test/androidx.test.runner.AndroidJUnitRunner
```

The fixture sources are WebNovel, Azure Chronicles, Z-Library, Cale Red Hair,
and GalaxyNovels. Without the explicit fixture flag, these tests are skipped.
With the flag, missing fixture packages fail the run. Use the workflow's pinned
source revision to reproduce its APKs. A successful run reports `OK (4 tests)`.

The workflow separately runs `ChapterCodecMigrationTest`, `LibraryStorageTest`
and `DownloadCommitTest`, requiring four codec/loading, three library and eleven
guarded-download successes. Skipped/assumption-failure statuses cannot satisfy
these counts. It retains `codec-result.log`, `library-result.log` and
`download-result.log` alongside the host result. See [shared storage](docs/shared-storage.md) for the adapter contracts.

The same workflow requires 32 `ReadingStateTest` successes on real Room/ART
and retains `reading-state-result.log`. These exercise DB35-to-36 migration,
completion intent ordering, legacy invalidation, cancellation, rollback, replay
and exact writer retirement. It exercises the Android visual and TTS writers
with real Room, including stale callbacks and retained audio saves.
The separate [Android integration suite](docs/android-integration.md) exercises
production reader UI journeys on a fresh emulator.

### Extension API requirements

APKs declare `grimoire.extension.minApi` through the shared extension library's
string resource. An extension that uses a newer API overrides that requirement;
JARs declare the matching `Grimoire-Core-Api` value. The format is `major.minor`;
patch releases retain the same binary API contract. This selects compatibility
metadata, not a second source implementation or a per-platform parser.

The loader checks this declaration before creating a class loader or using a
cached source. It requires the same major version and a sufficient minor
version. Malformed declarations fail closed. APKs released before this metadata
existed keep their existing metadata compatibility probe.

Rejected APKs remain visible for updates and removal, with their package/source
identity preserved. They have no `Source` instance and never enter the usable
source list. A valid unsupported requirement shows the required and provided
API versions in the extension row.

## Optional diagnostics configuration

Set `APTABASE_APP_KEY` through a Gradle property, environment variable, or
gitignored `local.properties` entry. Release and nightly workflows use the
repository variable of the same name. Both diagnostics integrations are inert
when the key is missing. The crash adapter supports hosted US/EU keys.

Settings → Privacy has independent crash-reporting and usage-analytics toggles.
Existing choices are preserved. Crash capture starts after the stored preference
loads; it never assumes consent while that read is pending. Unreadable or corrupt
preferences disable diagnostics instead of falling back to default-on consent.

Uncaught crashes still produce the local report shown on the next launch.
Separately, the Aptabase adapter saves an anonymous report synchronously and
uploads it on the next launch through WorkManager when a network is available.
Automatic reports contain exception types, stack-frame identifiers and line
numbers, capture time, app version/commit, Android version, a temporary session
ID, and debug/release mode. They omit exception messages, source filenames,
URLs, novel identifiers, device identifiers, and local-report breadcrumbs.

The upload journal is excluded from Android backups, holds at most eight reports,
and expires reports after 14 days. Opting out clears it synchronously and cancels
upload work before the asynchronous preference write completes.
Transient network/server failures and rate limiting retry with backoff; invalid
payloads, invalid keys and exhausted quotas are discarded. Debug reports retain
their original build mode even when uploaded by a later build.

The adapter follows Aptabase's [error ingestion contract](https://github.com/aptabase/aptabase/blob/main/docs/error-api-openapi.yaml).
Local HTTP tests validate delivery behavior. Before claiming live acceptance,
verify Errors availability in the configured Aptabase account, send a deliberate
debug crash, relaunch, and confirm that report in the dashboard's debug view.
HTTP 202 means buffered acceptance, not confirmed dashboard storage.

## Conventions (the short version)

See [Platform builds and release notes](docs/releases.md) for CI impact, required
changelog fragments, independent Android/desktop streams, and beta-first validation.

The full rationale lives in [`CLAUDE.md`](./CLAUDE.md); the essentials:

- **MVI-lite per screen**: `XScreen` + `XViewModel`. ViewModels expose
  `StateFlow`; screens read via `collectAsState`.
- **Filter / sort / search projections belong in the ViewModel** — a pure
  top-level function backed by a debounced `combine(...).stateIn(...)`. Don't
  recompute projections in the composable body or in `derivedStateOf`.
- **Swipeable tabs everywhere**: use `ui/component/SwipeTabRow.kt`, not a
  hand-rolled `TabRow` that switches content via `when`. Updates and History have
  their two pages on a switch at the bottom instead (`SwitchPager.kt`), and global
  search changes tabs by tap only.
- **Theme, not literals**: reach for `MaterialTheme.colorScheme.*` /
  `MaterialTheme.shapes.*`; no raw `Color.Black` / hex for surfaces and scrims.
- **Depend on the extension API, not concrete extensions.** App-side code uses
  `io.grimoire:extensions-api` interfaces only.
- **Don't enable R8** in a one-off PR without adding the Hilt/Room/serialization
  keep rules in the same commit.
- Delete dead composables you notice; don't leave unused `private fun`s.

See the "Known pre-existing warnings" list in `CLAUDE.md` — don't fix those in
unrelated PRs.

## Branching, commits & PRs

- Branch off `master`; never push directly to it.
- Keep PRs focused; update any doc your change contradicts in the same PR.
- Write clear commit messages — a one-line summary, then *why* the change is
  needed when it isn't obvious from the diff.
### Beta validation and stable releases

Merging pending Android runtime, resource or build changes to `master` starts
`.github/workflows/nightly.yml`. It runs the checks on the merged commit and builds a
signed nightly beta only when they all pass. If one fails, fix it or revert the
merge. Desktop-only, test-only and CI/docs changes do not trigger Android publication.
Validate that exact beta before a stable release.
Record its version, commit and APK hash with the checks performed and any skipped
acceptance steps. Green build checks alone do not establish beta acceptance.

Create a stable `vX.Y.Z` tag or dispatch `.github/workflows/release.yml` only after
an explicit request to publish a stable release. Instructions to continue work,
merge a PR or validate the beta do not authorize a stable release. Do not promote
beta validation into a stable release automatically.

The stable workflow derives `versionCode` and `versionName` from the approved tag;
do not bump app versions by hand.

## License

By contributing, you agree your contributions are licensed under the project's
[Apache License 2.0](./LICENSE).
