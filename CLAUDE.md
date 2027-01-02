# CLAUDE.md — Agent guide for the Grimoire app

This file is the orientation a Claude agent should read before editing the Grimoire app. It complements [`README.md`](./README.md) (public-facing intro) with the gotchas, conventions, and "where do I find X" that aren't obvious from the source tree.

**Also read [`CONTRIBUTING.md`](./CONTRIBUTING.md)** — it covers environment setup, the build/test commands, and the contribution conventions (branching, PRs, the "don'ts") for both humans and agents. This file layers the deeper architecture map and per-screen gotchas on top; it does not repeat the basics there.

If something here drifts from the code, **trust the code and update this file**.

## Tech baseline

- **Kotlin 2.2.10** / KSP 2.2.10-2.0.2 / AGP 9.2.1
- **Compose BOM 2026.02.01**, Material 3
- **minSdk 26**, **targetSdk 36** (compileSdk API 36.1), Java 11 / jvmTarget 11
- Hilt 2.59.2, Room 2.7.1, Navigation-Compose 2.8.9, Coil 2.7, OkHttp 4.12, DataStore 1.1, WorkManager 2.10
- **Icons are Material Symbols (Outlined)**, not `material-icons-extended` (that dependency is removed). Every icon is an `AppIcons.<Name>` extension `val` in `shared-ui`'s `io.grimoire.ui.icon` package (shared with Desktop), fetched from Google's Material Symbols render endpoint. Reference `AppIcons.Search` etc.; never `Icons.Default.*`.
- `androidx.media` 1.7 is the legacy `MediaSessionCompat` — TTS still uses it; do **not** introduce media3 in a single screen without migrating the whole TTS playback service at once
- `biometric:1.2.0-alpha05` + `security-crypto:1.1.0-beta01` are intentionally alpha/beta; watch for breakage on bumps
- Release builds run **without R8** (`isMinifyEnabled = false`). Don't enable minify in a one-off PR without adding the Hilt / Room / serialization keep rules

## Package layout — io.grimoire.app

```
ui/                  Compose UI (Scaffold, NavHost, screens, ViewModels)
  AppNavigation.kt     Top-level Scaffold + bottom nav + NavHost
  AppNavGraphs.kt      Per-feature NavGraphBuilder extensions
  AppRoutes.kt         Route constants + TopLevelDestination
  component/           Shared composables
  screen/              browse / crash / downloads / extensions / history / library /
                       migrate / more / novelupdates / onboarding / reader / search /
                       settings (16 subscreens) / tours / updates / webview
  settings/            The list of all settings (SettingEntry), its rows, and the search button
  theme/               Android wrapper (dynamic color, system bars); palettes live in :shared-ui
  update/
data/
  local/               Room: AppDatabase, 13 DAOs, 16 entities
  preferences/         16 DataStore-backed pref classes + PreferenceStore
  source/              ChapterListFetcher + paginated-source helpers
  download/            DownloadManager / Service / ChapterImageStore
  libraryupdate/       Scheduler / Worker / Updater / Monitor (progress) / UpdateProblems
  backup/              BackupManager / Scheduler / Worker / Models
  tts/                 13 files — DeviceTts + ElevenLabs + PlaybackManager / Service / Notification
  novelupdates/        NU.com scraper (Client / Parser / Matcher / Endpoints / Models)
  update/              In-app GitHub release updater + Changelog parser
  book/                BookImporter / neutral parsed model, Local source, BookFileStore (original EPUBs: an import by its SHA-256, a source EPUB by the name in `novel_files.storedAs`)
  epub/                EpubParser / Exporter
  txt/                 TxtParser / encoding detection
  cache/               CoverPreloader
domain/                auth / migration / novelupdates info repositories
extension/             ExtensionLoader / Manager + repo browsing
auth/account/          Grimoire account: Cardea sign-in, SyncSessionProvider, AccountSync
auth/github/           OAuth device flow (5 files)
di/                    Hilt modules: Database, Preferences, GitHubAuth, Account
util/                  ContentLanguages, LanguageLabels
```

## Architecture conventions

- **MVI-lite per screen**: `XScreen` + `XViewModel` per feature. ViewModels expose `StateFlow`, screens read via `collectAsState`.
- **Filter / sort / search projections belong in the ViewModel.** Use a pure top-level function (`computeTabNovels` in `screen/library/LibraryFilter.kt`, `projectChapters` in `screen/browse/ChapterProjection.kt`) and back it with a derived `StateFlow` via `combine(...).flowOn(Dispatchers.Default).stateIn(...)`. Don't recompute the projection in the screen body on every recomposition.
- **Search input is debounced 120 ms at the VM** (`MutableStateFlow<String>.debounce(120L)`) so each keystroke doesn't refire the projection.
- **Pager pages read precomputed tabs** by index. Never run the per-page filter inside `HorizontalPager`'s page lambda — that triples the work on adjacent-page preload.
- **Tabs are always swipeable.** Any tabbed surface (screens *and* bottom sheets) uses `ui/component/SwipeTabRow.kt` — a `TabRow` + `HorizontalPager` so tabs change on swipe as well as tap. Don't hand-roll a `TabRow` whose content switches via `when`/`if`; reach for `SwipeTabRow` with the matching `SwipeTabStyle` (`Primary` / `PrimaryScrollable` / `Secondary`) and pass `fillHeight = false` inside a sheet. Pass your own `PagerState` when the selection must persist/restore (the library remembers its category). The exception is Updates and History, whose two short choices are a switch in the pill at the bottom: `ui/component/SwitchPager.kt`, which swipes too. Global search changes its tabs by tap only (`GlobalSearchScreen.kt`): a wider tab asks every source, and a swipe must not start that.
- **Hidden categories / locked chapters**: the *locked* visibility state hides hidden-category novels from the All tab regardless of `includeHiddenInAll`; the *unlocked* state honours the pref. Tests in `LibraryFilterTest` cover both.
- **Book import intent**: the `pendingBookUri: StateFlow<Uri?>` is plumbed through `AppNavigation` → `libraryDestination` → `LibraryScreen` so the EPUB/TXT import-preview dialog renders inside the Library tab.

### When to extract code from a screen

When `XScreen.kt` crosses ~800 LOC, lift each file-private composable into its own file in the same package and mark it `internal`. The convention used through `library/`, `browse/`, `reader/` is:

- One sheet per file (`FilterSortSheet.kt`, `RefreshSummaryDialog.kt`, `ReaderSettingsSheet.kt`)
- One row / card per file when they have non-trivial state (`NovelCard.kt`, `NovelRow.kt`, `NovelStatsRow.kt`)
- Pure projection functions go alongside as `internal fun ...` with their own `*Test` (see `LibraryFilterTest`, `ChapterProjectionTest`).

Keep the same package — the screen's main composable still calls the moved helpers without imports, and Hilt scopes don't change.

### Settings, menus and buttons

- **Every setting is a `SettingEntry`.** A page takes the row's name from the entry (`SettingsNavRow` / `SettingsSwitchRow` / `SettingsValueRow` in `ui/settings`, or `titleText` + `Modifier.settingAnchor`), so the settings search finds it and can point at it. The rows in `screen/settings/common` that take any title are only for names a user or a source gave. `SettingsListTest` checks both.
- **State is a short value, never a sentence**, and never reveals a hidden category while it is locked or anything read in Incognito.
- **An icon stands alone only when everybody knows it** (back, search, close, settings, overflow, refresh, filter, bookmark, the reader's mark-read check). Other actions get a label or go in `ActionsMenu`: the page's own actions first, then "Open website", then "Source settings". Keep labels out of a top bar whose title needs the room.
- **Common controls sit at the bottom**, in the `FloatingToolbar` pill or the labeled bar of `SelectionBars.kt`.

## Navigation

`AppNavigation.kt` collapses to the Scaffold + `NavHost` call. The graph body delegates to `NavGraphBuilder` extension functions in `AppNavGraphs.kt`:

| Extension | Routes covered |
|-----------|----------------|
| `libraryDestination` | Library tab (consumes EPUB/TXT import intents), Manage categories |
| `browseGraph` | Browse home, global search, NovelUpdates browser / search / series |
| `moreDestinations` | More, Downloads, Statistics, Updates, History, Update problems, Settings search, About, Tours, Crash report |
| `settingsGraph` | The settings menu and 16 sub-screens; those with plain preferences share the `SettingsViewModel` via `getBackStackEntry(SETTINGS_GRAPH_ROUTE)` |
| `sourceDestinations` | Extensions, Source browse, Source settings, Source languages, Source login |
| `novelDetailDestinations` | Novel detail + migrate |
| `readerDestinations` | Reader + in-app WebView |

All route constants live in `AppRoutes.kt`. The externally-visible `NAV_TARGET_UPDATES` is the entry-point a notification can pass through `pendingTarget` to land on the Updates screen.

## Build / test

The desktop application has moved to [`Operation-Grimoire/grimoire-desktop`](https://github.com/Operation-Grimoire/grimoire-desktop) (see [`docs/desktop.md`](docs/desktop.md)). This repository owns `:app`, `:shared-ui`, and `:reading-core` (published as `io.grimoire:reading-core` to GitHub Packages). Android delegates minimum-API decisions and
chapter serialization to `:reading-core`. New chapter writes use explicit content
version 2. DB34 retains legacy payloads unchanged and adds guarded download
attempt/receipt state in a separate table.
See [`docs/chapter-content.md`](docs/chapter-content.md) for migration and rollback.
Reader/TTS selection uses shared `ChapterLoader`: saved, then preloaded, then
platform source access, with cancellation checks and original-page provenance.
Saved chapter reads in the Android reader/TTS use the shared
`SavedChapterDao` contract and `SavedChapterRepository`. Room adapters
remain platform-owned; see [`docs/shared-storage.md`](docs/shared-storage.md).
Library metadata/membership use `LibraryDao`/`LibraryRepository` with Room
adapters. Android detail/quick-view toggles use this boundary; category/bulk
operations retain their existing platform paths.
Guarded `ReadingStateDao` commands share one protocol through Room (DB36).
Legacy completion writes invalidate old Android bindings; Android reader explicit
read/unread, Next, visual and TTS completion use the shared facade/command queue.
See [`docs/reading-state-storage.md`](docs/reading-state-storage.md) for
migration, receipt replay and rollback boundaries.
`reading-core` also holds the account sync engine (`io.grimoire.reading.sync`):
ids, stamps, the edit queue and the push/pull loop behind `SyncStore` and
`SyncRemote` ports. Android's `SyncRunner` (one Hilt singleton) drives it for a `SyncSession`,
and its `leave` is the sign-out. `auth/account/AccountSync` starts it for the account signed
in with Cardea (browser sign-in, Settings > Account & sync); a debug build can also steer
it over `adb`. See [`docs/sync.md`](docs/sync.md).

```bash
./gradlew :app:compileDebugKotlin            # fast typecheck
./gradlew :app:testDebugUnitTest             # JVM tests
./gradlew :app:installDebug                  # install on connected device
./gradlew :app:lintDebug                     # Android lint
APP_VERSION_TAG=v0.1.0 ./gradlew :app:assembleRelease
```

Checks do not run on pull requests, so there is nothing to wait for there. Merging to
`master` starts `.github/workflows/nightly.yml`, which checks the merged commit and, with
pending Android runtime changes, publishes a signed nightly beta once every check is green;
desktop-only, tests and CI/docs changes publish none.
Add an immutable platform-audience fragment for runtime changes; see
[`docs/releases.md`](docs/releases.md). Validate that exact beta before proposing a
stable release. Create stable tags or dispatch `.github/workflows/release.yml`
only when the user explicitly requests a stable release. A request to continue,
merge or validate does not authorize publishing stable. See CONTRIBUTING's
"Beta validation and stable releases" section for the evidence to record.

## Known pre-existing warnings (don't fix in unrelated PRs)

- `NovelDetailViewModel.kt` flatMapLatest needs `@OptIn(ExperimentalCoroutinesApi::class)` — pre-existing
- `AppUpdateChecker.kt` + `AppUpdateViewModel.kt` hit the Kotlin 2.2 annotation-target migration warning (KT-73255)
- `androidx.media` MediaSessionCompat deprecation in the TTS service (whole-service migration to media3 is its own PR)
- `FilterFormDialog.kt` and `SourceSettingsScreen.kt` use deprecated `MenuAnchorType` typealias (renamed to `ExposedDropdownMenuAnchorType`)
- ChapterEntity Room query mismatch warnings (`downloadedContent` not returned by some queries)

## Don'ts

- **Don't add new screen-local `derivedStateOf { recompute(...) }` blocks** for filter / sort / search. Move it to the VM with a debounced `combine`.
- **Don't use raw `Color.Black` / hex literals** for surfaces / scrims. Reach for `MaterialTheme.colorScheme.scrim` and `MaterialTheme.shapes.*` instead.
- **Don't keep dead composables**. If a `private fun` is never called, delete it as part of whatever PR notices.
- **Don't enable R8** in a refactor PR without adding the keep rules in the same commit.
- **Don't bypass the extension API**. App-side code should depend on `io.grimoire:extensions-api` interfaces, not concrete extension classes (the app never loads extension code into its own classloader).
- **Check API requirements before loading code.** `ExtensionLoader` rejects malformed or unsupported `grimoire.extension.minApi` declarations before class loading/cache reuse. `installedExtensions` retains these package records with a null `Source`; runtime consumers use the filtered `extensions` list. Legacy APKs without the declaration keep the metadata probe.
- **Don't use `Icons.*` or re-add `material-icons-extended`**. Add an icon by fetching its Material Symbol into `shared-ui/src/commonMain/kotlin/io/grimoire/ui/icon/<Name>.kt` (mirror an existing file), then reference `AppIcons.<Name>`.
- **Don't omit `androidResources.enable = true` in Android KMP library modules that use `composeResources`**. AGP 9's `com.android.kotlin.multiplatform.library` disables Android resources/assets by default, causing Compose Multiplatform to silently skip packaging `.cvr` files into APK `assets/` (`LocaleCoverageTest` guards `:shared-ui`'s merged assets, and `verifyNoTestDependenciesInRelease` keeps `androidx.test.*` / `junit` out of `releaseRuntimeClasspath`).

## Quick file map

| Looking for | File |
|-------------|------|
| Icons (Material Symbols registry) | `shared-ui/.../io/grimoire/ui/icon/<Name>.kt` (one per icon) |
| Shared UI components (theme, palettes, appearance controls, reader widgets) | `shared-ui/src/commonMain` (`io.grimoire.ui.*`); strings in `composeResources/values*/strings.xml` |
| Swipeable tabs (any screen/sheet) | `ui/component/SwipeTabRow.kt` |
| System file, folder and photo pickers (always open through `launchPicker`; some devices have none) | `ui/component/FilePicker.kt` |
| Guided tours | `ui/tour/TourSteps.kt` (the catalog) + `TourController.kt`; tag an anchor with `Modifier.tourTarget(TourKey.X)`. Tours for screens that need a novel (detail, reader) use `TourTrigger.FirstVisit` and never navigate. Rules in `TourRulesTest` |
| Rich synopsis rendering (HTML + auto-linked URLs) | `ui/component/RichSynopsis.kt` (+ `RichSynopsisTest`), consumed by `ExpandableText.kt`; link toggle via `LocalSynopsisRenderLinks` / `UiPreferences.renderSynopsisLinks` |
| Top-level navigation | `ui/AppNavigation.kt`, `ui/AppNavGraphs.kt`, `ui/AppRoutes.kt` |
| Library projection (pure) | `ui/screen/library/LibraryFilter.kt` + `LibraryFilterTest` |
| Chapter projection (pure) | `ui/screen/browse/ChapterProjection.kt` + `ChapterProjectionTest` |
| The current day (anything that says "today" or counts from it; a page left open moves on at midnight) | `util/CurrentDay.kt` |
| Incognito (stays on over a restart; read before anything can record) | `data/preferences/IncognitoManager.kt`, `data/sync/IncognitoWrites.kt` ([`docs/sync.md`](docs/sync.md)) |
| When hidden categories lock (screen off, or after the app was left) | `domain/auth/HiddenRelock.kt` + `HiddenRelockTest` |
| Which history entries are left out while hidden categories are locked (History, More) | `HISTORY_SHOWN` in `data/local/dao/ChapterObservationQueries.kt` |
| The one list of Updates, History and Downloads | `ui/component/NovelLog.kt` (grouping, chapter wording, what is open; pure, + `NovelLogTest`), `NovelLogRow.kt`, `NovelLogList.kt`. Each page only makes its rows (`UpdateGroups.kt`, `HistoryGroups.kt`, `DownloadsProjection.kt`) off the main thread and gives the end of a row its action |
| Day names ("Today", "Friday", "Dec 19") | `ui/component/DateBuckets.kt` (+ `DayNameTest`) |
| Switch at the bottom between two pages | `ui/component/SwitchPager.kt` |
| Why a download failed, and "3 of 12" | `data/download/DownloadProblem.kt` (kept in a preference that is no setting and in no backup), `data/download/DownloadRuns.kt` (in memory) |
| Why a library update failed (stored code → localized text) | `data/libraryupdate/UpdateFailure.kt`, `ui/screen/updates/UpdateProblemText.kt` |
| Which update problems need attention (More, Updates) | `data/libraryupdate/UpdateProblems.kt`; the list by source is `ui/screen/updates/UpdateIssueSources.kt` |
| Progress of a running library update | `data/libraryupdate/LibraryUpdateMonitor.kt`, `ui/screen/updates/UpdatesStatusLine.kt` |
| List of all settings, settings search | `ui/settings/SettingEntry.kt` + `SettingsListTest`, `ui/screen/search/*` |
| Reading place on several devices: the rule, what is kept, the reader's offer | `reading-core`'s `place/PlaceRule.kt` + `ContinueRule.kt`, `data/local/ReadingPlace*.kt`, `ui/screen/reader/ReaderOffers.kt` ([`docs/sync.md`](docs/sync.md)) |
| Overflow menu, floating pill, filter icon | `ui/component/ActionsMenu.kt`, `FloatingToolbar.kt`, `FiltersButton.kt` |
| Progress line and what a cover shows (count, line, check) | `shared-ui`'s `component/ReadProgressLine.kt`, `library/ReadingMarks.kt` |
| Novel page: read count, main button | `ui/screen/browse/NovelProgress.kt` |
| Chapters read per week | `data/reading/ReadingWeeks.kt`, `ui/screen/more/statistics/WeeklyChart.kt` |
| More tab dot and More's update counts (unread chapters found since Updates was last open) | `ui/screen/updates/UnseenUpdatesViewModel.kt`, `ui/screen/more/MoreViewModel.kt`, `LibraryPreferences.updatesLastSeenAt` |
| Selection bar (three labeled actions + overflow) | `SelectionActionBar` in `shared-ui`'s `component/SelectionBars.kt` |
| Room schema (version 46; exported to `app/schemas`) | `data/local/AppDatabase.kt`, `data/local/entity/*` |
| Preferences | `data/preferences/*.kt` (one class per logical group) |
| Background library refresh | `data/libraryupdate/*` |
| Replacing a novel's chapter list (every refresh goes through it; what follows a chapter to a new address, when a list is refused) | `data/libraryupdate/ChapterListRefresher.kt` |
| Chapter lists of library books that have none yet (a new phone) | `data/libraryupdate/FirstChapterLists.kt` + `FirstChapterListsTest` |
| Which fetched chapter is which saved one (pure) | `data/libraryupdate/ChapterMerge.kt`, `ChapterNumberMatch.kt` + `ChapterListReplacedTest`, `ChapterListMatchTest`, `ChapterListNewsTest` |
| Backup format | `data/backup/BackupModels.kt` |
| The text of an EPUB chapter: what counts, paragraphs, title (one rule for Android and Desktop, `docs/epub-text.md`) | `reading-core`'s `io.grimoire.reading.epub` + `EpubDocumentTest`; reading the file is `data/epub/EpubParser.kt` |
| The chapter list of an EPUB (one rule for both apps), and what the old numbers of source EPUBs mean (`docs/epub-chapters.md`) | `reading-core`'s `epub/EpubChapters.kt`, `EpubNumbers.kt` + tests; the test books for both apps are `epub-chapters.json` in its resources |
| Which chapter of another edition of a source EPUB is which saved one (pure) | `data/book/SourceChapterMatch.kt` + `SourceEditionTest` ([`docs/sync.md`](docs/sync.md)) |
| When source EPUBs of earlier versions leave their chapter numbers, and what the account and backups say by them | `data/book/SourceBookMover.kt`, `data/sync/NumberedChapters.kt` + `SourceBookMoverTest`, `NumberedBooksTest`, `BackupNumbersTest` ([`docs/sync.md`](docs/sync.md)) |
| What a source EPUB does to the rows when it comes in another edition, and which records are about a chapter here | `data/book/SourceEdition.kt`, `data/sync/SourceChapters.kt`, `source_chapter_identities` + `SourceEditionDevicesTest` |
| Storing a parsed book (rows stay, the saved place moves), and new text for books already in the library | `data/book/BookChapterWriter.kt`, `BookText.kt` + `BookTextTest`, `BookTextUpdater.kt` |
| The name to show for a category ("Uncategorized" for the built-in one until the user names it; never show `CategoryEntity.name`) | `ui/component/CategoryName.kt` + `CategoryNameTest` |
| Which imported books are in the Book Locker only | `data/library/CloudBooks.kt` |
| Books that download by themselves from the Book Locker: the rule for both apps, what is missing here, when it runs, and what was deleted or waits | `reading-core`'s `sync/BookFetchRule.kt` + `BookFetchRuleTest` (cases in `book-fetch-cases.json`), `data/sync/LockerShelf.kt` + `LockerShelfTest`, `LockerDownloads.kt`, `LockerMarks.kt` ([`docs/sync.md`](docs/sync.md)) |
| Importing a picked file, from the library or from the page of an import that is not here | `ui/screen/library/BookImportFlow.kt`; the card is `BookNotHereCard` in `ui/screen/browse/BookLockerCard.kt` |
| Why a book was not imported (typed failure → localized text) | `data/book/BookImportFailure.kt` |
| TTS playback | `data/tts/TtsPlaybackManager.kt` + `TtsPlaybackService.kt` |
| GitHub OAuth | `auth/github/*` and `di/GitHubAuthModule.kt` |
| Grimoire account sign-in + sync screen | `auth/account/*`, `di/AccountModule.kt`, `ui/screen/settings/account/*` (service settings: `GRIMOIRE_*` BuildConfig fields) |
| Extension discovery & private install | `extension/ExtensionLoader.kt`, `extension/ExtensionManager.kt`, `extension/privateext/*`, `extension/ExtensionTrust.kt`, `extension/ExtensionInstallCoordinator.kt` ([`docs/extensions-private-install.md`](docs/extensions-private-install.md)) |
| UI language + translations | `util/AppLocale.kt` (system per-app language on 13+), `res/xml/locales_config.xml`, `res/values-*/` (18 translations; Indonesian lives in `values-in`). A new string needs every translation or `LocaleCoverageTest` fails; it also fails when the locale lists drift. Strings used by `:shared-ui` composables live in its `composeResources` instead, with the same locales |
| Source identity (derived from package, not declared) | `LoadedExtension.id` (← `sourceIdFor()` in the API); legacy ids re-keyed by `data/local/SourceIdMigrator.kt` |
