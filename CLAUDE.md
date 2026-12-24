# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Git rules

- **Never `git push` without asking the user first.**
- Exception: after a branch has been merged into main, you may ask the user if they want to push main.

## Planning files

When the user asks to create a plan and save it as Markdown without specifying an exact folder,
save it in `temp_visuals_not_for_git/`. This directory is intentionally ignored by Git. Use a
user-specified location instead when one is provided.

## Versioning

The single source of truth for the app version is `app.version` in `gradle.properties`. Whenever that value changes, update in the same commit:
- The version badge at the top of `README.md`.
- The installer links at the top of `README.md` (`releases/download/vX.Y.Z/…`): both the tag and the version in each file name. They return 404 until that release is published.
- The example `git tag vX.Y.Z` command in both `README.md` (Releasing section) and this file's Commands section — bump it to the next version.

The homepage, `site/index.html`, changes with every release too, but in its own commit after the release is published: `softwareVersion`, the version in the text, and the version and sizes in the Download section's installer links. The site deploys as soon as `site/**` reaches `master`, and its download buttons return 404 until the installers exist. `site/llms.txt` names the latest release as well.

Skipping this leaves the README showing a stale version after a release ships, which is confusing to anyone landing on the repo page.

## Commands

```bash
# Run the app
./gradlew desktopRun

# Run all tests
./gradlew desktopTest

# Run a single test class
./gradlew desktopTest --tests "com.indagium.LogParserTest"

# Run a single test method
./gradlew desktopTest --tests "com.indagium.AppStateBehaviorTest.startsWithNoOpenTabs"

# Build (compile + test)
./gradlew build

# Package distributable
./gradlew packageDmg        # macOS .dmg (local)
./gradlew packageDeb        # Linux .deb (run on Linux)
./gradlew packageMsi        # Windows .msi (run on Windows)

# Release (triggers GitHub Actions → builds Linux x86-64 + Linux arm64 + Windows + macOS → creates GitHub Release)
git tag v1.10.1 && git push --tags
```

Source sets are `desktopMain` and `desktopTest` (Kotlin Multiplatform with a single `jvm("desktop")` target).

### Watch long test runs for hangs

The full `desktopTest` suite has about 10,750 tests. It takes about 10 minutes on a developer Mac, and
CI's whole `verify` job (compile included, on a slow shared runner) takes about 35 minutes. A
run can hang forever instead of failing: there is no per-test timeout, and a JVM deadlock never ends
on its own. One full run once sat at 0% CPU for 2.5 hours before anyone noticed.

When a full run goes in the background, check on it rather than just waiting for the notification:
- **Progress is not visible on disk.** `build/test-results/desktopTest/TEST-*.xml` files appear only
  when the whole task ends, so a missing file says nothing. Read progress from the test JVM instead:
  `pgrep -f "worker.tmpdir=<checkout>/build"` finds it.
- **Sample it every few minutes:**
  - its CPU time: `ps -o time= -p <pid>`;
  - the test it is in: the first `com.indagium.…Test` frame of the `Test worker` thread in `jstack <pid>`.
- **Treat the run as hung** if any of these holds:
  - CPU time barely grows between samples (a deadlock);
  - the same test frame stays on top for about **8 minutes** (a busy hang);
  - a local run passes **30 minutes**.
- **Diagnose before killing:** save that `jstack` to a file. Look at `waiting on the Class
  initialization monitor` / `waiting to lock` lines for a deadlock. Then stop the task and kill the
  test JVM.
- **Report** the stuck test and the cycle to the user. Don't silently rerun and hope.
- **Don't wait with a `pgrep -f` loop.** `until ! pgrep -f watched-test.sh; do sleep 5; done` matches
  its own shell, whose command line contains the pattern, so it never ends (three such loops ran for
  hours). Run the test command itself as the background task and wait for its completion
  notification. On macOS, use `ps -ww` when looking for processes: plain `ps` truncates long command
  lines and hides them.

Past hang: the test JVM ran on Gradle's default 512 MB heap. An `OutOfMemoryError` that landed in
kotlinx.coroutines' `DefaultExecutor` thread killed it, after which no `delay`/`withTimeout` fired,
and a test sat parked forever. In the dump, the sign is that no `kotlinx.coroutines.DefaultExecutor`
thread exists while a coroutine waits on a timeout. `desktopTest` now gets `maxHeapSize = "2g"`; any
`OutOfMemoryError` in the log is a real problem, not flakiness.

Past hang: a JavaCPP class-init deadlock. The FFmpeg load thread held the `Loader` lock while
another thread was inside `Pointer.<clinit>` waiting for that lock. It is fixed by
`video/FfmpegNatives.kt`: every production `org.bytedeco` entry point calls `awaitFfmpegNatives()`
first, and `NativeLoadGuardTest` fails on a new one that doesn't. `CaptureSnapshotExportLifecycleTest`
can still hang. A temporary Gradle init script that calls `filter.excludeTestsMatching(...)` on
`desktopTest` skips it locally.

## Architecture

Indagium is a Compose Multiplatform Desktop log viewer for Android logcat files. All code lives under `src/desktopMain/kotlin/com/indagium/` — ~305k lines across 19 packages.

> **`docs/SAAD.md` is the authoritative architecture document.** It covers module boundaries, the
> threading model, persistence formats, security posture, and known risks, citing file + symbol (never line numbers: they drift).
> This section is a short index; when the two disagree, SAAD is newer.

### Data flow

```
File → LogParser.parseLogcat()  ──→  List<LogEntry>          (sequential by design; fast path + regex chain)
                                          ↓
                                   LogTab (in AppState.tabs)  ── analysis filled in a second phase
                                          ↓
              Filter.computeItems(tab, applyFilter, cancellationCheck)
                    ├─ memo cache: ConcurrentHashMap keyed "$tabId#$applyFilter"
                    ├─ spliceStackToggle fast path for a single group expand/collapse
                    └─ computeSeqGroups → manual ranges → renderRange (BitSet id sets)
                                          ↓
                                   List<LogItem>
                                          ↓
                             LogViewer (LazyColumn)
```

### Packages

| Package | Role |
|---------|------|
| `model` | All domain types (`Model.kt`, one file): `LogEntry`, `LogTab`, `Filter`, `Annotations`/`AnnBlock`, `LogAnalysis`, `LogItem`, `AppSettings`, `ThemePreset`. No behaviour. `LogColors.kt` holds the row colours the log engine assigns (`SEQ_COLORS`, `DANGER_RED`). |
| `utils` | The log engine, UI-free: `LogParser`, `Filter` (`passesFilter`/`computeItems`/`buildMd`), `SeqComputer`, `StackTraceComputer`, `TextMatch` (regex cache + backtracking budget), `EntryIdMap`, `LogTime`, `LogMerge`, `LogSplitter`, `FileTailer`, `BugReportZip`, `AtomicFileWrite`, export helpers, the hand-rolled `Json`, `AppLogger`, secret redaction, citation-source remapping. |
| `codec` | The persisted token formats of notes, filters and token fields, byte-frozen (see the versioning note below). Depends on `model` and `utils` only. |
| `process` | Child processes: the bounded, cancellable command runner and the process-tree stop, shared by capture scripts, test scripts and the keychain. Depends on nothing else in the app. |
| `ui` | Compose UI **and** `AppState` + coordinators + persistence codecs (note and filter tokens are in `codec`). The biggest package by far. |
| `source` | Source indexing and bounded source-first log→execution-trace resolution. Pure text/regex/brace-matching, no compiler dep. Own store at `appDataDir()/source-index` (`indagium-source-index-v1`, schema v18; also accepts the legacy `openLog2-source-index-v1` magic). |
| `cases` | Similarity index over previously written analysis notes; backs `search_similar_cases`. Store at `appDataDir()/case-index` (`indagium-case-index-v1`; also accepts the legacy `openLog2-case-index-v1` magic). |
| `diagram3` | UML sequence-diagram generation (v3), UI-free: `Seq3Generator` (log range -> `Seq3Document`: ranks tag activity into lifelines, infers a message's target only from adjacent-entry thread-handoff/correlation-token evidence — no source-index enrichment), `Seq3Layout` (the one geometry source shared by the Compose canvas and the raster), `Seq3Raster` (Graphics2D -> `BufferedImage`, headless PNG export), `Seq3Emitters` (Mermaid/PlantUML text), `Seq3EmissionPlan` (the one row plan both the layout and the text draw from), `Seq3Codec` (the `<!-- indagium:diagram3 v1 ... -->` note header). Stored as an ordinary `AnnBlock.Note` — no `.ann` format change. |
| `debug` | `ControlServer` (Ktor CIO, loopback-only, MCP over Streamable HTTP + REST, off by default), the **167-tool** catalogue + handlers joined by `IndagiumToolGateway`, and `ManagedMcpServerLease` (the per-run loopback endpoint for AI agents). |
| `ai` | `LlmProvider` (Anthropic + OpenAI-compatible over HTTP) and the subprocess account agents (Codex stdio JSON-RPC, Claude Code stream-json), `AiAgentRunner` loop, `AiToolExecutionCoordinator` (the single policy point: budget, tab pinning, confirmation gate). |
| `testing` | AI test suites (suites → cases → steps run by AI agents on Android devices): UI-free model, disk stores in the configurable Test suites / Test runs / Issues folders (Settings › Test runs; default `<save root>/test-suites`, `test-runs`, `test-issues`), edition limits, script runner, device lanes that record through real captures (`LaneCapture`, §26.5.5), the run engine, the blind judge, issue drafts and the issue-tracker MCP client. Never imports `ui`; see SAAD §26. |
| `edition` | `Edition`/`EditionLimits`/`EditionService`: Free = 1 suite × 5 cases, others unlimited; builds default to Unlimited (`-Dindagium.edition=free` to test Free). |
| `security` | `SecretStore`: OS-keychain secret storage (macOS `security`, Linux `secret-tool`, Windows Credential Manager) with a session-only fallback; secrets go on stdin, never argv. |
| `capture` | Live device capture: adb logcat + embedded scrcpy recorder, session files, the versioned capture descriptor/ZIP codec. Also DLT TCP and script capture: the `.capture.json` recording manifest, `.line-timing` receipts, the record index and scanners, and the v6 "stream" archive that Save ZIP, Save Compact and snapshots write (SAAD §6.2.1). |
| `video` | JavaCV/FFmpeg playback on a dedicated decode thread; per-tab controllers owned by `AppState`. |
| `voice` | Dictation: Whisper JNI, Apple Speech (build-time-compiled JNI bridge), Windows Speech helper. |
| `update` | GitHub Releases check and asset download. |
| `singleinstance` | File lock + loopback socket; forwards file args to a running instance. Skipped on macOS. |

### Files you'll touch most

| File | Role |
|------|------|
| `ui/AppState.kt` | ~18.5k lines. The tab list, most mutable state and most behaviour. Mutate via `upTab`/`upFlt`/`upAnn` — see below. Don't grow it: new state goes in a manager |
| `ui/*Manager.kt` | State and behaviour that left `AppState`, reached as fields with no forwarders (`state.testLibraryManager.testLibrary`): `TestLibraryManager`, `TestRecordingManager`, `TestRunManager`, `SourceIndexManager`, `CaseLibraryManager`, `UpdateManager`, `SupportPromptManager`, `ReleaseAnnouncementManager`, `SetupAssistantManager`. Code that only reads and writes settings is `AppState` extensions instead (`WorkspaceProfileActions.kt`, `CaptureScriptSettings.kt`, `LogViewLayoutState.kt`) |
| `build.gradle.kts` + `gradle/*.gradle.kts` | Versions, dependencies, the Compose packaging and `check` wiring in the main script; `licensing`, `native` and `linux-packages` are applied scripts that read their inputs with `by extra` |
| `ui/App.kt` | Root composable: layout routing, dialog call sites, drag-and-drop, global keys, the 400 ms autosave debounce |
| `ui/App{Note,Filter,SavedFilter,File,System}Dialogs.kt` + `ui/AppDialogParts.kt` | The dialogs `App.kt` shows, grouped by subject, and the building blocks they share |
| `ui/LogViewer.kt` + `ui/LogHeaderRows.kt` | The row list; the only production caller that passes a `cancellationCheck`. `LogHeaderRows.kt` has the one group header row (sequence, manual collapse, stack trace) |
| `ui/FilterPanel.kt` | Left sidebar; bound to `AppState` by `BoundFilterPanel` in `ui/FileView.kt` |
| `ui/AnnotationPanel.kt` + `ui/AnnotationManager.kt` + `ui/NotesHeaderActions.kt` + `ui/NotesHeaderLayout.kt` | Notes UI and its block-model mutations; the Notes action buttons live in the tile's one header row and degrade by width (summary and title text first, then compact and icon buttons, then Open, New and Save fold into a "⋯" menu) |
| `ui/HomeTiling.kt` + `ui/HomeLayout.kt` | New tab tiling: split tree in `AppSettings.homeLayout` (JSON-only, codec in `HomeLayoutSettingsJson.kt`), pure geometry/drop/sanitize logic, manual pointer drag (not DnD), splitter commits on release |
| `ui/TilingHost.kt` + `ui/TileLayout.kt` + `ui/TileScrolling.kt` + `ui/TileContentSizing.kt` + `ui/TileFlexRegion.kt` | The generic tiling behind the New tab, the log view and compare: `TileLayout.kt` is the pure `TileNode<K>` engine (geometry, resize, drop, projection) incl. scrolling columns (`TileScrollRegion`: a COLUMN split of only `TileChromeSpec.scrolls` tiles keeps its tiles' heights and scrolls; a resize there changes only the tile above the gap, a splitter under the last tile resizes that one; a column's scrollbar is drawn in the gap beside it, never narrowing the cards, and only its thumb takes the pointer (`TileScrollbar.kt`), the rest of the strip stays the width splitter's, and a row nested in a column is sized like a tile), `TileContentSizing.kt` the pure plan that sizes such a column (a tile as tall as its content asks by default, `TileSizing` min/max/default/fit: a flex tile resizes up to `max` whatever its list holds, stored `sizeDp` clamped at layout), `TileFlexRegion.kt` how a body reports it (`TileSlot.sizing` FILL/CONTENT/FLEX, `FlexRegion` / `FlexScrollBox` / `EmptyFlexRegion` mark the one scrollable list, which is present even when empty so the fixed parts after it sit at the bottom of a taller tile, `TileBodyColumn`), `ThinScrollbar.kt` the one thin side-section scrollbar every list and column uses, `NestedLists.kt` (`NestedScrollableItems`: lists inside a flex region show all rows, one scrollbar per list), `TilingHost.kt` the `TilingSurface` (flat fixed-order `Layout`, cards, headers, invisible splitters, drop overlay), `TileScrolling.kt` the offsets, wheel scrollables and viewport clip, `TileScrollbar.kt` the column scrollbar. No size readout; splitters are never drawn |
| `ui/LogViewTiling.kt` + `ui/LogViewLayout.kt` | The single log view on tiles: `LogViewTilingHost` (size via `onSizeChanged`, fixed emission order filters → Original/Log → Notes → Diagrams → AI → Video, maximize, parked video, capture video pin), the pure layout model (presets, visibility, sanitizer, mutators), `LogViewLayoutState.kt` (AppState extensions), `TiledSectionHost.kt` (filter sections as tiles), `LayoutMenu.kt` (tab-strip Layout menu). Layout edits write on release; group flags stay the source of truth for tile visibility |
| `ui/CompareView.kt` + `ui/CompareTiling.kt` + `ui/CompareFilters.kt` | Compare on the same tiles (A/B × Original/Log, one app-wide `compareLayout`): a strip above the tiles with "Filters apply to A \| B \| Both" (`AppState.compareFilterTarget`; `compareFilterRight` is its legacy on/off view; the compare token's last field) and the sync-scroll link. `compareDisplayedFilters` is the one place that says what each pane shows and what its Find searches |
| `ui/ChromeScaffold.kt` + `ui/ChromeLayout.kt` + `ui/ChromeDock.kt` + `ui/ChromeGrips.kt` + `ui/ToolbarTile.kt` + `ui/TabBar.kt` + `ui/MainToolbar.kt` + `ui/TabStyles.kt` + `ui/TabAppearance.kt` | The window chrome. `ChromeScaffold` is the root layout in `App.kt`: a fixed-order `Layout` (emission order never changes, only rects, so the content is never re-parented) that places `TabStrip(orientation)` and `MainToolbar` on any edge (or, with `ToolbarPlacement.IN_LAYOUT`, hands the toolbar to the log view's `TOOLBAR` tile and draws a fallback bar wherever there are no tiles), with `ChromeGrip`s, drop strips and the vertical tab bar's `ChromeSplitter` (manual pointer drag, settings written on release, grips hidden by `chromeLocked`). Pure maths: `ChromeLayout.kt` (arrangement incl. the BESIDE_TABS legacy mapping, metrics, frames: toolbar before/after the tabs via `toolbarOuter`, `toolbarAlign`, card bars for everything but the default joined top bar) and `ChromeDock.kt` (toolbar halves per edge, "before/after tabs", join; dragging the tabs leaves the toolbar on the old edge). `ToolbarTile.kt`: the toolbar tile, `ToolbarDockBridge` (lets a drag cross between chrome and tiles) and the IN_LAYOUT settings mutators. `MainToolbar` has BAR / COLUMN / wrapping FLOW shapes (`ToolbarGroupFlow.kt`: the FLOW chunks wrap whole and form the bar's joined group while it fits a line; the toolbar tile is content-sized in a scrolling column). `TabBar.kt`: `TabStrip`, `TabOverflowRow` (drag reorder, overflow, FIXED or FIT width, vertical mode) and `TabBar` (the one-piece horizontal bar, kept for tests); per-style drawing in `TabStyles.kt` (`TabShell(appearance)`; `tabShape` is the one shape a tab's fill, hover and click highlights follow; the default style is pixel-identical to the old shell; `TabAppearance.position` turns accent marks toward the content), pure kind/label/width maths in `TabAppearance.kt`, settings in `TabsAppearanceSettings.kt` + `ChromePlacementSettings.kt`, codec in `ChromeSettingsJson.kt` |
| `ui/holiday/` | Seasonal themes. `HolidayTheme` is the contract (palette, chrome colours, optional ornament, icons, tab scene, picture, companion, effects); the tab scene is the background of the tab bar's row, behind the tabs and clipped to the tab strip's span so it never reaches the toolbar (`HolidayTabSceneHost.kt`; shown only for a horizontal top strip with the scene switch on, never taking tab or toolbar width, no extra row); the framework (resolver, overlay, clock, chrome, Layout menu and Settings sections, codec) knows no pack; `HOLIDAY_THEMES` is the registry; its picture and companion are placed at the window content's bottom corners by two passes in `App.kt` (behind and as a wash over everything); `holiday/pumpkin/` is the first theme. Adding a theme is one object + its art + one registry line, see `docs/SAAD.md` §27 |
| `ui/SettingsDialog.kt` + `ui/SettingsPages.kt` + `ui/SettingsWidgets.kt` + `ui/Settings*Page(s).kt` | The Settings dialog: 19 pages in 7 groups (`SettingsPage` enum; four Capture sub-pages). Shell, search, footer and the unsaved-AI-provider guard in `SettingsDialog.kt`, the page model and nav in `SettingsPages.kt`, the row widgets (`SettingsSwitch` for every on/off, `SettingsRow`, `SettingsGroup`, `SettingsDropdown`) in `SettingsWidgets.kt`, one file per page area. Every `SettingsSearchIndex` entry's anchor must render on its page (`SettingsPagesUiTest`); text that points users to a setting uses the page names (grep before renaming one) |
| `model/LogFormatProfile.kt` + `utils/LogFormatProfiles.kt` + `utils/AdditionalLogFormatEngines.kt` + `utils/LogFormatProfileCodec.kt` + `ui/SettingsLogFormats.kt` + `ui/LogFormatDialogs.kt` | Log format profiles (SAAD §28): a data-only profile picks a parser engine (Logcat, DLT, plain text, regex, JSON Lines, CSV, syslog, logfmt, CRI) and maps fields. `parseLogContent` in `utils/DltParser.kt` is the one entry point and `selectTextProfile` the selection order; unrecognised text still falls back to the Logcat parser (RAW rows), and Logcat tabs are never gated by `LogCapability`. Profile rows keep their extra data in `LogEntry.recordMetadata` (null for Logcat). A tab pins its profile snapshot; changing format reparses into a new tab |
| `ui/AutosaveCodec.kt` + `codec/` | The on-disk format (the note, filter and token-field codecs are in `codec`). **Append new token fields last** — see the versioning note below |
| `debug/ControlServer.kt` + `debug/IndagiumToolOperations.kt` | Tool catalogue and handlers. Names must match or `IndagiumToolGateway`'s `init` throws |
| `testing/run/TestRunCoordinator.kt` + `StepSequence.kt` | AI test runs: the coordinator (own IO scope, devices, cancel/close) and the per-step `finish_step` protocol. The tool catalogues are `debug/TestSuiteToolCatalog.kt`, `TestRunToolCatalog.kt`, `IssueToolCatalog.kt` (appended to `MCP_TOOLS`) |
| `ui/Components.kt` / `ui/Theme.kt` | Shared widgets; `ThemeColors`, `themeColors()`, `HL_COLORS` (`SEQ_COLORS` is in `model/LogColors.kt`) |

### Two invariants worth knowing before editing

- **`stateLock`.** Every read-modify-write of `AppState.tabs` goes through `synchronized(stateLock)`. `upTab`/`upFlt`/`upAnn` already do this; new mutators must too. `AppState.settings` follows the same rule: change it with `updateSettings`/`editSettings`, never `settings = settings.copy(...)`, and build the new value inside the transform. `AutosaveScheduler`'s locks must never be held together with it.
- **Append-last token versioning.** Autosave token records are positional, `|`-joined, decoded with `getOrNull`. A new field goes at the **end** of the token; inserting one in the middle breaks every existing autosave. The legacy positional *settings* decoder is frozen by `AutosaveGoldenV1Test` — new settings go into the JSON form only.

### AppState

`AppState` is a plain class (not a ViewModel). All fields are `mutableStateOf`. Pattern for mutation:

```kotlin
fun upTab(tabId: String, fn: (LogTab) -> LogTab) { tabs = tabs.map { if (it.id == tabId) fn(it) else it } }
fun upFlt(tabId: String, fn: (Filter) -> Filter) = upTab(tabId) { it.copy(filter = fn(it.filter)) }
```

File loading uses `ioScope` (`Dispatchers.IO`). Compose `mutableStateOf` is snapshot-safe to write from any thread — **no `withContext(Dispatchers.Main)` needed or used**.

Autosave triggers via `LaunchedEffect` with a 400ms debounce on tab/filter/settings changes, writing to `<appDataDir>/autosave.cache` in a line-oriented token format (`indagium-cache-v1`; a load also accepts the legacy `openLog2-cache-v1` magic). `appDataDir()` is platform-specific — see `ui/DesktopStorage.kt` — e.g. `~/Library/Application Support/Indagium` on macOS, `%APPDATA%\Indagium` on Windows, `$XDG_STATE_HOME/Indagium` (fallback `~/.local/state/Indagium`) on Linux.

### LogItem sealed class

`computeItems()` maps filtered `List<LogEntry>` → `List<LogItem>`:
- `LogItem.Row` — plain log line (with optional indent and group color)
- `LogItem.SeqHeader` — collapsible sequence group header
- `LogItem.ManualHeader` — manually-created collapse block header

### Compose Desktop gotchas in this codebase

- **`DialogActionButton` enabled vs active**: `active` controls highlight style; `enabled` controls interactivity. They differ for secondary buttons — "Cancel" uses `active=false` for grey styling but stays enabled; "Update existing" uses `enabled=current!=null` to truly block clicks when no preset is loaded.
- **Drag-and-drop**: use `Modifier.dragAndDropTarget` (not AWT `DropTarget`, which conflicts with Compose's DnD on macOS).
- **Retina/HiDPI**: pointer deltas from `pointerInput` are in pixels; divide by `LocalDensity.current.density` to get dp before updating layout state.
- **HDivider/VDivider**: track `dragging` with a separate `MutableState<Boolean>` to suppress the hover-highlight flicker that occurs when the cursor leaves the hit target during a drag.
- **ID collisions across tabs**: `LogParser` starts IDs from 1 per file. `pointerInput` keys and `rowBoundsAbs` maps must include `tab.id` to avoid cross-tab collisions.
- **LazyColumn horizontal scroll**: wrap `LazyColumn` in a `Box` with `horizontalScroll`, and give items `widthIn(min = 2000.dp)` so all columns stay aligned.
- **`Dialog(onDismissRequest = ...)` width clamp**: defaults to `usePlatformDefaultWidth = true`, which silently caps content to a ported-from-Android "preferred dialog width" (580dp on a window this size — see `RootMeasurePolicy.skiko.kt`'s `preferredDialogWidth`) no matter how wide the composable inside requests. Any `Dialog` meant to be wider than ~580dp needs `properties = DialogProperties(usePlatformDefaultWidth = false)` (see `SettingsDialog`'s call site in `ui/AppSystemDialogs.kt`) — otherwise every width tweak on the inner content is silently a no-op.
- **A dismissed `Popup`/clicked `Modifier.clickable` steals keyboard focus and never gives it back**: `Modifier.clickable` (checkboxes, dropdown pills, action-bar buttons) is focusable by default, so clicking one moves keyboard focus onto it; dismissing a `Popup` (e.g. a dropdown built on `Modifier.clickable` + `Popup`) doesn't return focus to whatever `Modifier.focusRequester(...)` owned it before. A screen with its own root-level key handler (`onPreviewKeyEvent`/`onKeyEvent`) then silently stops receiving keys — Esc included — after the very first click on any clickable child. Fix: after handling the click (or the `Popup`'s `onDismissRequest`), call that root's `FocusRequester.requestFocus()` again (wrap in `runCatching` — it throws if the requester isn't attached yet). See `ui/Seq3Workspace.kt`'s `LocalSeq3FocusRequester`/`Seq3ViewState.focusRequester` for the pattern: the requester lives on the shared view-state object so every composable that already receives it (row click handlers, a shared dropdown button) can reclaim focus without a new parameter threaded through every call site.
- **The EDT/UI thread must never wait on a mirror lifecycle lock, and no mirror lifecycle lock may be held while waiting for the EDT**: native mirror surface teardown (`EmbeddedMirrorMacSurface.close`) needs the EDT, so a Disconnect on an IO thread holding `SharedRecordingSession.lifecycleLock` across it plus a Connect on the EDT waiting for that lock is a permanent app freeze (it happened: no video packet arrived, so the decoder join kept the window open for seconds). Every lifecycle transition (start/stop/close/live-audio toggle) runs on `EmbeddedMirrorHandle`'s own single-thread lane; UI-reachable code (click handlers, `closeTabsById`, `ensureEmbeddedMirror`, `AppState.close`) uses the non-blocking `requestStart/requestStop/requestClose/requestSetLiveAudioEnabled`, never the blocking `start/stop/close` (those are `request*` + a wait, for IO threads/tests only). `requestClose` tears the native surfaces down FIRST, inline when called on the EDT (EDT-safe, lock-free `MirrorBackend.closeNativeSurfaces`), so the lane's remaining close work never needs the EDT and an EDT caller may then wait a bounded time on the returned future (quit does, for adb cleanup) without the old ~3 s freeze; a recorder stop that shares the device session is chained AFTER that future (`closeTabsById` does it on `ioScope`). Waiting on the EDT from another thread goes through the bounded `runOnEdtBounded`, never `EventQueue.invokeAndWait`. Pinned by `EmbeddedMirrorLifecycleTest`.

## IDEA MCP

The JetBrains IDEA MCP is available for this project (`mcp__idea__*` tools). Use it for:
- Building the project: `mcp__idea__build_project`
- Running the app or tests via run configurations: `mcp__idea__execute_run_configuration`
- Finding files and symbols: `mcp__idea__find_files_by_glob`, `mcp__idea__search_symbol`
- Checking compilation errors: `mcp__idea__get_file_problems`
