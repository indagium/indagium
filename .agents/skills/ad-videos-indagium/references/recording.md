# Recording scenes

The recorder (`scripts/promo/`) is compiled together with an export of the app and calls the app's own `App(state)` composable. It draws the window off screen, 60 frames per second of video time at 3 pixels per dp, and writes `rec/<name>/00000.jpg …` plus `meta.json` (frame count, cursor per frame).

| File | What it holds |
|---|---|
| `Promo.kt` | `main` and the `Rec` class: stepping, mouse, typing, finding things on screen |
| `Scenes.kt` | one branch per scene, plus the layout helpers |
| `Voice.kt` | replaces the microphone: dictation returns the line set in `VoiceInputControllerFactory.line` |
| `Clip.kt` | a clipboard in memory. Call `MemClip.install()` just before a copy action: the run is headless, so copying fails without it, and the user's clipboard is never touched |

**Isolation.** Each run gets its own empty app data folder and its own `user.home`, under the work folder. `Promo.kt` stops if the app would use any other data folder. Keep both.

## Contents
1. The invented data
2. Commands inside a scene
3. Layouts and themes
4. A new scene, step by step
5. Problems seen before

## 1. The invented data

| File | Made by | Story |
|---|---|---|
| `data/shop.log` | `genlog.mjs` | 212,480 Logcat lines; cart 7F3A is emptied by a sync, payment crashes 38 ms later at line 171301. Filter `7F3A` leaves 13 |
| `data/upload.log` | `genfold.mjs` | 481 lines, 40 upload batches; batch 27 fails because the disk is full |
| `data/tidecart.log` | `gendata.mjs` | 48,210 lines with packages, tags and process IDs, for the filter scenes; timeouts from about line 41000 |
| `data/server.jsonl` | `gendata.mjs` | the server's side of the cart story, for shared notes |
| `data/shop-ok.log` | `gendoc.mjs` | the same checkout three hours earlier, working: the server returns 3 items and the payment goes through. For Compare |
| `data/tidecart-app/` | `gendoc.mjs` | source files of the shop app; `PaymentService.charge` throws at line 88, like the stack trace says. For Show code |
| `data/release.log`, `data/mapping.txt` | `gendoc.mjs` | the crash with obfuscated names, for Retrace |
| `data/app.log`, `data/system.log` | `gendoc.mjs` | two logs of one phone: the Wi-Fi is lost 212 ms before the payment fails. For Merge |
| `data/kiosk.csv` | `gendoc.mjs` | 2,400 rows of a table the app does not know. For log format profiles |
| `data/slow.log` | `gendoc.mjs` | the cart takes 2.4 s to open, because a database clean-up holds a lock. For Δt and the pid filter |
| `data/bugreport-tidecart.zip` | `setup.sh` | logs, an ANR file and a screen recording |
| `data/cap/` | `setup.sh`, `cap/` | a live log script and the drawn demo phone (`phone.html`) for the capture scene |

The generators use fixed random seeds, so counts and line numbers stay the same. Keep the story consistent: the same cart, times and process IDs appear in several videos. Use invented names only; check that a new brand or package name is not a real product.

## 2. Commands inside a scene

Coordinates are dp in the recorded window (normally 1280×800), not pixels.

| Command | Does |
|---|---|
| `r.open(file, rows = n)` | opens files, waits until each has at least n lines, returns the tabs |
| `r.step(k, sleepMs)` | draws k frames; `sleepMs` gives background work real time to finish |
| `r.roll(x, y)` | places the cursor and starts writing frames. Everything before it is preparation and is not filmed |
| `r.until(s)` | runs to second s of the recording; prints `LATE` when that moment has passed |
| `r.tap("text")`, `r.tap("#test-tag")` | moves to an element and clicks |
| `r.move(x, y, frames)`, `r.click()`, `r.rclickRow("text")`, `r.wheel(k, amount)` | mouse |
| `r.type(field, "text", framesPerLetter)` | types into a field |
| `r.find`, `r.nodes()`, `r.dump("text")` | what is on screen: position, size, text. `dump` prints it to the log |
| `r.mark("name", node)` | prints frame, second and box: the numbers the cut list needs |
| `r.snap("label")` | saves a still for checking |
| `r.on = false` / `true` | pauses and resumes filming, for example while a theme loads |

`state` is the app's `AppState`. Use it to prepare. For what the viewer is meant to see being done, use the mouse and keyboard where you can, because a control that changes by itself does not explain the feature.

## 3. Layouts and themes

- `r.classic(left, right)` – the standard look; widths in dp. `r.deskVideo()` – video on the right at full height. `r.deskAi()` – AI on the right.
- Theme: `-Dp.theme=LIGHT` in the job line; the default is Tokyo Night. Any `ThemePreset` name works.
- `-Dp.w`, `-Dp.h` – window size; `-Dp.d=2` – fewer pixels, for real-time scenes only.
- The `special` scene takes `-Dp.packs=NAME:frames[:LIGHT],…` with `HolidayPack` names.

## 4. A new scene, step by step

1. Find the feature's real entry point in `src/desktopMain/kotlin/com/indagium/ui/`: its label or `testTag`, and the `AppState` or manager function behind it.
2. Add a branch to `scene()` in the work folder's `Scenes.kt`. Copy the closest existing one.
3. On the first run, add `r.snap()` and `r.dump()` at each step, run `./build.sh` and `./rec.sh "name T/name"`, and look at the stills.
4. Add `mark` where the cut needs a time or a box. Leave about 0.3 s before the first action and 1 s after the last.
5. Add the job line to `jobs.txt`.

A scene has 60 s of real time before the watchdog stops it. A 5 s recording takes 20 to 30 s.

## 5. Problems seen before

- **`Unresolved reference` when compiling**: the app's code moved, usually from `AppState` to a manager (`state.caseLibraryManager.…`).
- **`NoClassDefFoundError` at start**: something the app needs at run time was not built. `init.gradle` must depend on all of `main.runtimeDependencyFiles`.
- **The right number of frames, but the feature is not visible**: background work had not finished. Wait for the data (`while (…) r.step(1, 10)`), not for a fixed time.
- **`!! no 'text'`**: the element is folded away, scrolled out or renamed. `r.dump()` shows what is there.
- **The capture scene is real time.** It runs alone, first, at 2 px per dp; when the computer is busy its marks shift by a few frames. `open` needs the files it saves.
- **A saved analysis shows as unreadable letters in the Case Library**: a note is two files. `saveAnnotationsTo` writes the `.ann`; write the `.md` with `buildMd` (see `seedCases`).
- **ffmpeg inside a loop eats the loop's input.** Use `-nostdin`.

## 6. A phone that the app can talk to

`lab/adb` is a stand-in for adb. It plays an invented phone with the TideCart shop app, and the real app does the rest: capture, screen mirror, taps on the mirror, test recording and test runs. No device or emulator is needed. `promo/Lab.kt` has the scenes:

- `labcap` – a new tab, Start capture, using the phone inside the app, Mark issue, Save ZIP. `-Dp.open=1` uses Save + open instead.
- `labrec` – records four actions as a test, rewrites them with AI and applies them. The phone is drawn beside the app.
- `labrun` – an agent runs that test, the refresh empties the cart, and a judge agrees.
- `labissue` – the same run, then the failed step becomes an issue. The stand-in phone records no video, so keep the "Step video clip" lines of that window out of the cut.

Things to know:

- Run `./phones.sh` right before recording: it draws the phone's screens with the current time, like the log rows.
- The agent, the rewriter and the judge are `LabStub`, a local model with scripted answers. Say so on the page.
- Every scene gets its own copy of the phone (`data/<scene>-phone`), so scenes can run at the same time. `live/ok` there makes the refresh keep the cart; `live/novideo` makes the phone refuse its screen.
- Real-time scenes: the marks move by a few frames on every recording. Read `log/T-*.txt` and correct the `map` in `specs.js`.
- The save box shows the temporary folder; `labcap` shortens it to its last part.
- `-Dp.max=<ms>` raises the 60 s limit. `Rec.stage` draws around the app window; the cursor follows.
- Below about 1000 dp the Tests workspace stacks its tiles; hide those the scene does not need (`lab.layout`).
- Do not click a Copy entry: it writes to the user's clipboard.

## Scenes in `promo/More.kt`

Freezes, minimap, Wi-Fi pairing, five formats, saved filters, own issue rules, MCP calls and small features. They need the logs of `node genweb.mjs && node gendoc.mjs && node genmore.mjs`; then `JOBS=jobs-more.txt ./recall.sh` (run `./phones.sh` first for `labcap`).

- `rpc(state, tool, args)` calls a real MCP tool. A script sends it, so say that in the video.
- The Wi-Fi scene uses a copy of the stand-in `adb`. It lists the phone only after the code was shown. The pairing itself is simulated.
- The minimap scrolls with the log, so take the position of an error mark from a still, not from the line number.
- The split dialog shows the path of the work folder. Keep the camera above it.
