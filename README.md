# Indagium

**A free, source-available desktop log viewer for Windows, macOS and Linux.**

Open Android logcat, adb bug reports, automotive DLT, JSON, CSV and other text logs. Filter and fold
away the noise, find crashes and ANRs, and play a screen recording in sync with the log.

[![Download for Windows](https://img.shields.io/badge/Windows-.msi-0078D4?style=for-the-badge)](https://github.com/indagium/indagium/releases/download/v1.10.2/Indagium-1.10.2.msi)
[![Download for macOS (Apple Silicon)](https://img.shields.io/badge/macOS-Apple_Silicon_.dmg-000000?style=for-the-badge&logo=apple&logoColor=white)](https://github.com/indagium/indagium/releases/download/v1.10.2/Indagium-1.10.2.dmg)
[![Download for Linux (x86-64 .deb)](https://img.shields.io/badge/Linux-x86--64_.deb-E95420?style=for-the-badge&logo=linux&logoColor=white)](https://github.com/indagium/indagium/releases/download/v1.10.2/indagium_1.10.2_amd64.deb)

More for Linux: [AppImage x86-64](https://github.com/indagium/indagium/releases/download/v1.10.2/Indagium-1.10.2-x86_64.AppImage) ·
[Flatpak x86-64](https://github.com/indagium/indagium/releases/download/v1.10.2/Indagium-1.10.2-x86_64.flatpak) ·
[.deb arm64](https://github.com/indagium/indagium/releases/download/v1.10.2/indagium_1.10.2_arm64.deb) ·
[AppImage arm64](https://github.com/indagium/indagium/releases/download/v1.10.2/Indagium-1.10.2-aarch64.AppImage) ·
[Flatpak arm64](https://github.com/indagium/indagium/releases/download/v1.10.2/Indagium-1.10.2-aarch64.flatpak)

macOS blocks the app on first launch because it isn't notarized: [how to open it](#macos-could-not-verify-free-of-malware).

![Version](https://img.shields.io/badge/version-1.10.2-blue)
![Platform](https://img.shields.io/badge/platform-macOS%20%7C%20Linux%20%7C%20Windows-lightgrey)

![Clicking log lines moves the screen recording to the same moment](docs/images/video-sync.webp)

*The real app. The log, the shop app and its recording are invented for the demo, here and in the pictures below.*

Bugs go to [Issues](https://github.com/indagium/indagium/issues), questions to
[Discussions](https://github.com/indagium/indagium/discussions). Report security problems
[privately](SECURITY.md).

[User guide](https://indagium.com/guide/) · [Installation help](#installation) · [All releases](https://github.com/indagium/indagium/releases) · [License](#license)

## Features

**Filtering and folding**

![48,210 log lines cut down by a tag and by hiding or keeping messages like one line](docs/images/filter.webp)

- **Multi-tab** — open multiple log files side by side
- **Log level filtering** — toggle V / D / I / W / E / A individually
- **Tag filters** — include or exclude tags with exact match or regex; package-level grouping
- **Message rules** — filter lines by message content or PID/TID (substring or regex), optionally scoped to a tag or package
- **Sequences** — collapse recurring regions into colored, nestable groups using start/end patterns; choose from the same palette and custom colors as highlighters
- **Manual collapse** — fold to start, to end, or an explicit range when there's no pattern to match
- **Highlighters** — style matched text or whole lines by text, tag, message or regex; choose independent text/background colors from 100 presets or saved custom colors, override fonts, bold and italic, and import klogg highlighter sets
- **Find bar** — in-view search across the fully expanded log
- **Filter presets** — save, organize into folders, favorite, export and import filter configurations

**Reading**

- **Crash, ANR and native-crash detection** — stack traces fold automatically; retrace release builds with their `mapping.txt`; custom issue rules add your own categories
- **Minimap** — compressed overview of the whole log in place of the scrollbar
- **Thread map** — color every thread in a process and see interleaved activity as a branch gutter
- **Time deltas** — per-row gaps, or offsets from a selected anchor row, to find stalls
- **[Compare view](docs/USER_GUIDE.md#14-comparing-two-logs)** — two logs side by side with one filter for both, and linked scrolling
- **Live tailing** — watch a file as it's written, with your filter already applied
- **Device capture** — stream Android logcat and record screen video over USB or Android 11+ wireless debugging, then reopen them synchronized from one ZIP
- **Large-file support** — multi-gigabyte logs, with an optional split-on-open for the biggest
- **Past analyses** — [search your earlier notes](docs/USER_GUIDE.md#past-analyses-the-case-library) for the same problem and its fix
- **Bug reports** — open `.zip` and `.7z` Android bug reports directly and pick what to load

![Five selected log lines become a sequence diagram](docs/images/diagram.webp)

**Producing output**

- **Annotations** — annotate log selections with notes, images, and video frames; copy for Microsoft Teams, Jira, Markdown, or HTML
- **[Shared notes](docs/USER_GUIDE.md#shared-notes)** — one note for several logs, such as a phone and its server
- **[Sequence diagrams](https://indagium.com/sequence-diagrams/)** — turn selected lines into an editable diagram, or draw your own; edit it as PlantUML or Mermaid, and attach the picture to a note
- **Export filtered log** — write the current filtered set to TXT or CSV
- **Merge and split** — interleave several logs by timestamp, or split one huge file into parts
- **Show in code** — register your project's source folder(s) in Settings → Source code, then right-click a log line to view the exact method that emitted it (Kotlin/Java, `Log.*` + Timber, plus custom wrappers); also exposed to AI assistants via the `resolve_log_source` MCP tool

**Extras**

- **[AI assistant](#in-app-ai-assistant)** — ask about the open log with a local model or your own provider; dictate the question if you like
- **[AI test suites](https://indagium.com/ai-tests/)** — describe Android tests in plain language; agents run them on real devices, a separate judge checks the evidence, and failed steps become issues
- **Video sync** — attach a screen recording, anchor it to a log line, and scrub either from the other
- **MCP control server** — drive Indagium from any MCP client over a local URL (off by default)
- **Your layout** — [move, resize and hide every panel](docs/USER_GUIDE.md#moving-panels), save layouts, and group tabs
- **Themes** — 20 built-in themes (light, dark, and paper variants), plus your own colours, corners and tab shapes
- **Autosave** — session is fully restored on next launch
- **Update checker** — optional in-app check against GitHub Releases

### Supported log formats

[Log format profiles](docs/USER_GUIDE.md#log-formats) cover structured and text logs, including guided
CSV/TSV setup, and [shared notes](docs/USER_GUIDE.md#shared-notes) can cite rows and individual fields across tabs.

Indagium also opens Diagnostic Log and Trace (DLT) captures (`.dlt`), raw DLT streams, and DLT Viewer
text/CSV exports. Logcat can be in `threadtime`, `time`, `brief` or `bare` format; unrecognised lines are
shown with the tag `RAW`.

### Live capture

![Starting a capture, watching the phone beside its live log, and saving a snapshot](docs/images/capture.webp)

Record logcat and the phone's screen together, over USB or Android 11+ wireless debugging. Open a new tab
and choose the device in the **Capture** tile. You need Android platform-tools (`adb`); the recorder for the
screen is included.

- Filter, search and take notes while the log is still running.
- **Mark issue** and **Screenshot** keep the important moments.
- If the phone restarts or the connection drops, the capture waits and carries on.
- **Save snapshot** exports a part without stopping. **Save ZIP** keeps the log, video and notes in one file that
  opens again with everything in sync.
- DLT devices and your own scripts can be [recorded too](docs/USER_GUIDE.md#dlt-and-script-captures).

Recordings saved by Indagium 1.8.12 or earlier can no longer be opened as captures: open them in Indagium
1.10.1 and save them again to convert them.

More: [Device capture in the user guide](docs/USER_GUIDE.md#29-device-capture) ·
[capture on the website](https://indagium.com/android-logcat-capture/).

## Documentation

| Document | What it covers |
|---|---|
| [User guide](docs/USER_GUIDE.md) | How to use every feature, keyboard shortcuts, and worked recipes. [On the website](https://indagium.com/guide/) it has a side panel and a search |
| [Architecture (SAAD)](docs/SAAD.md) | System design, module boundaries, data flow, threading, persistence, security |
| [MCP guide](docs/mcp/README.md) | Connecting an external MCP client |
| [MCP methods](docs/mcp/AVAILABLE_METHODS.md) | The automation tool reference |
| [Analysis playbook](docs/mcp/ANALYSIS_PLAYBOOK.md) | Prompt patterns for log analysis |
| [Release 1.10.2](docs/releases/1.10.2.md) | Shorter notes, saved DLT targets, Update note for diagrams, five Grand Trace themes, and reliability fixes |
| [Release 1.10.1](docs/releases/1.10.1.md) | DLT and script captures with video and remote control, AI tests on those targets, and security fixes |
| [Release 1.10.0](docs/releases/1.10.0.md) | Shared notes, more log formats, redesigned Settings, and new special themes |
| [Release 1.9.2](docs/releases/1.9.2.md) | Standalone diagrams, source editor improvements, and lower memory use |
| [Release 1.9.1](docs/releases/1.9.1.md) | Special themes, tab groups, saved layouts, workspace profiles and sequence diagram editing |
| [Release 1.9.0](docs/releases/1.9.0.md) | Tiles across the log view, compare, New tab, diagrams and Tests; dockable tabs and toolbar; binary EULA |
| [Release 1.8.15](docs/releases/1.8.15.md) | Compact capture archives, archive extraction, and capture reliability fixes |
| [Release 1.8.10](docs/releases/1.8.10.md) | AI test suites, configurable Find behavior, and Search onboarding |
| [Release 1.8.7](docs/releases/1.8.7.md) | Device capture, analysis improvements, onboarding, and other user-facing changes |

## Installation

Download the latest release for your platform from the [Releases](../../releases) page:

| Platform | File |
|---|---|
| Linux (x86-64) | `.deb` `indagium_x.y.z_amd64.deb` · AppImage `Indagium-x.y.z-x86_64.AppImage` · Flatpak `Indagium-x.y.z-x86_64.flatpak` |
| Linux (arm64) | `.deb` `indagium_x.y.z_arm64.deb` · AppImage `Indagium-x.y.z-aarch64.AppImage` · Flatpak `Indagium-x.y.z-aarch64.flatpak` |
| Windows | `Indagium-x.y.z.msi` |
| macOS (Apple Silicon) | `Indagium-x.y.z.dmg` |

### macOS: "could not verify... free of malware"

The macOS build isn't signed with an Apple Developer ID or notarized, so Gatekeeper blocks it
once the `.dmg` has been downloaded through a browser (locally built copies aren't affected —
they never get the quarantine flag a browser download adds). To open it anyway, either:

- Terminal: `xattr -cr /Applications/Indagium.app`, or
- System Settings → Privacy & Security → scroll to the "Indagium was blocked" notice → **Open Anyway**

### Linux

Choose one format that matches your architecture. The `.deb` is best for Debian-family systems;
AppImage runs without installing system files; the Flatpak bundle installs into your user account.

```bash
# Debian/Ubuntu and compatible distributions
sudo dpkg -i indagium_x.y.z_amd64.deb

# AppImage (replace x86_64 with aarch64 on ARM64)
chmod +x Indagium-x.y.z-x86_64.AppImage
./Indagium-x.y.z-x86_64.AppImage

# Flatpak bundle (replace x86_64 with aarch64 on ARM64)
flatpak remote-add --user --if-not-exists flathub https://dl.flathub.org/repo/flathub.flatpakrepo
flatpak install --user flathub org.freedesktop.Platform//24.08
flatpak install --user ./Indagium-x.y.z-x86_64.flatpak
flatpak run com.indagium.Indagium
```

The AppImage and `.deb` use bundled FFmpeg native libraries that require glibc 2.35 or newer
(Ubuntu 22.04+) for the in-app mirror, video recording, playback and export. On an older system
(e.g. Ubuntu 20.04, glibc 2.31) Indagium detects this at startup and adapts automatically: it still
captures and views logs, but video recording and in-app video features are unavailable. If the
selected display is the in-app mirror, Indagium uses the external host `scrcpy` window when host
scrcpy is installed; otherwise that capture has no device display. Installing host `scrcpy` is only
needed for that separate external mirror path. The Settings/New capture controls report the active
capabilities.

Flatpak is **not** a workaround on Ubuntu 20.04: its bundled flatpak 1.6 cannot read Flathub's
current summary ("summary exceeded maximum size of 10485760 bytes"), so
`org.freedesktop.Platform//24.08` cannot be installed there without first adding a newer flatpak,
e.g. from `ppa:alexlarsson/flatpak`.

All three Linux packages register Indagium as a candidate handler for
`.log`/`.txt`/`.logcat`/`.trace`/`.out` files, but do **not** make themselves the system default —
a package has no business silently rewriting another user's `mimeapps.list`. To open
`.log`/`.txt` files with Indagium by default, opt in yourself:

```bash
# Debian package
xdg-mime default indagium-Indagium.desktop text/plain text/x-log

# AppImage or Flatpak
xdg-mime default com.indagium.Indagium.desktop text/plain text/x-log
```

or right-click a file in your file manager → **Open With** → **Indagium** → set as default.

The Flatpak package allows access to your home directory for logs and source folders. Its sandbox
cannot use host-installed **Codex account** or **Claude Code account** CLI profiles; select an
API/network-backed provider there instead.

#### Flatpak: "No X11 DISPLAY variable was set"

Indagium's UI toolkit (Java/AWT) needs a real X11 or XWayland display; the Flatpak sandbox cannot
supply one on its own. On a remote/VNC/xrdp/x2go session (or any shell started outside your X
session), set `DISPLAY` on the **host** before launching — setting it via `flatpak run --env=`
does not work, since Flatpak picks the X11 socket to bind before the sandbox exists:

```bash
DISPLAY=:1.0 flatpak run com.indagium.Indagium
```

#### File picker troubleshooting

If opening or saving files hangs, fails to appear, or behaves incorrectly under your Linux desktop,
open **Settings → Appearance → File picker** (in Text and scale), choose **Compatibility X11**, and restart Indagium.
For an immediate one-launch workaround without changing Settings, run:

```bash
JAVA_TOOL_OPTIONS='-Dsun.awt.disableGtkFileDialogs=true' /opt/Indagium/bin/Indagium
```

**Automatic** is the default: it uses Compatibility X11 only when `/etc/os-release` has an exact
`ID` of `debian`, `arch`, `manjaro`, or `fedora`; it uses Native GTK for Ubuntu and unknown
distributions. A launch-time `-Dsun.awt.disableGtkFileDialogs=...` property overrides this setting.

## In-app AI assistant

![Asking why the payment crashed and getting an answer from the log](docs/images/ai.webp)

*The answer in this clip is scripted. A real one depends on the model you connect.*

The assistant is optional and runs only when you send a request. It works on the open log with the same tools
as you: filters, search, source code and notes.

- **Choose a model.** LM Studio or another OpenAI-compatible server, OpenAI, Anthropic, or your signed-in Codex or
  Claude Code account. API keys are kept only until you close the app.
- **Nothing leaves your computer by accident.** A provider outside your computer stays blocked until you confirm
  that it may receive log text.
- **You approve actions.** Opening, closing, exporting and saving files wait for **Allow** or **Deny**.
- **Check the answer.** Evidence cards link to the log lines that the assistant really read.
- **Dictate.** Speech is turned into text on your computer, after one model download.

More: [AI assistant](docs/USER_GUIDE.md#22-ai-assistant) · [voice dictation](docs/USER_GUIDE.md#21-voice-dictation) ·
[troubleshooting](docs/USER_GUIDE.md#27-troubleshooting) · [connecting your own AI client through MCP](docs/mcp/README.md).

## Building from source

**Requirements:** JDK 21+, CMake 3.20 or newer, and a C/C++17 host toolchain. On macOS,
install Xcode Command Line Tools; on Windows, install Visual Studio 2022 or 2026 with the Desktop
development with C++ workload and Windows SDK; on Linux, install `build-essential` and `cmake`.
The first build downloads the pinned whisper.cpp source archive (about 9 MB) into Gradle's build
cache and verifies its SHA-256; subsequent builds reuse that source. Packaged applications include
the native bridge, so users do not need CMake or a compiler installed.

```bash
# Run
./gradlew desktopRun

# Test
./gradlew desktopTest

# Package (run on the target OS)
./gradlew packageDmg   # macOS
./gradlew packageDeb   # Linux
./gradlew packageAppImage # Linux AppImage (host architecture)
./gradlew packageFlatpak  # Linux Flatpak bundle (host architecture; needs flatpak-builder + Flathub runtime/SDK)
./gradlew packageMsi   # Windows
```

## Releasing

Write `docs/releases/X.Y.Z.md` for each version before building: its introduction and `##` sections become the offline
“What's New in this version” pages shown once after installation or upgrade. Historical releases through the version in
`docs/releases/whats-new-start.txt` never show the walkthrough. When a release introduces special themes, add a
`version X.Y.Z PACK_ID...` entry to [special theme announcements](docs/releases/seasonal-themes.txt); releases without new
packs need no entry. An `after X.Y.Z` entry announces packs only in the first release after that version.
For a development-only preview of the bundled release notes (example pages when no notes are available), run `./gradlew desktopRun -Dindagium.previewRelease=true`; skipping the preview
does not acknowledge a release, and choosing a theme applies it. Add `-Dindagium.run.home=<temporary-home>` to use separate settings.

Push a version tag to trigger the GitHub Actions build, which produces Linux `.deb`, AppImage, and
Flatpak bundles for x86-64 and arm64, plus Windows and macOS packages, and creates a GitHub Release automatically:

```bash
git tag v1.10.2 && git push --tags
```

The macOS build is unsigned (no Apple Developer certificate in CI) — see the Installation section above for the Gatekeeper workaround.

### GitLab mirror

The repo is also mirrored to GitLab (`gitlab.com/rarnaut-dev-group/openlog2` — the mirror kept its
pre-rename project name; only the name differs, the contents are the same), which runs [.gitlab-ci.yml](.gitlab-ci.yml) on GitLab's shared runners — a separate compute/storage pool from GitHub Actions, useful if GitHub's Actions quota is exhausted. The mirror is manual, not automatic: after pushing to `origin`, run:

```bash
./scripts/push-gitlab-mirror.sh
```

Pushing a `v*.*.*` tag there builds the Linux `.deb` automatically; Windows `.msi` and macOS `.dmg` are optional manual jobs in the resulting pipeline (triggered with the "play" button), since GitLab's Windows/macOS SaaS runners are pricier and only worth running by request.

## License

**Official binaries:** New official releases that include the [Indagium EULA](EULA.md) are licensed under that EULA. Their free functionality is available for commercial and non-commercial use, including organizational deployment, internal copies and backups. Optional premium functionality may require a paid subscription; a subscription is not required to use the free functionality. Users of those official binaries do not have to accept PolyForm. Public redistribution of official binaries requires permission, subject to third-party and statutory rights. Older releases retain their original terms.

**Public source:** The source remains available under the [PolyForm Perimeter License 1.0.0](LICENSE). That licence permits commercial and non-commercial purposes subject to its terms, including its restriction on providing competing products or services to others. This includes a competing substitute made from the source that removes subscription restrictions to offer paid features for free.

Self-built copies use PolyForm by default. The EULA does not withdraw independently granted source-code rights. Source modifications and redistribution must comply with PolyForm, including its notice requirements. Official builds explicitly select `-Pindagium.license=eula`; ordinary source builds default to `-Pindagium.license=polyform`. Official packaging also requires the exact Temurin build pinned in the [application/JVM source lock](licenses/application/application-source-lock.json). See [binary licensing maintenance](docs/legal/binary-licensing.md).

**Third parties:** Dependencies keep their own licences and rights, including applicable LGPL replacement and debugging rights. See [NOTICE](NOTICE), [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md), the offline licence viewer and the [public licence index](https://indagium.com/licenses/). New releases must supply matching media and application/JVM source archives with checksums and manifests alongside the binaries. Assemble them with `./gradlew prepareMediaSources prepareApplicationSources`; see [media](licenses/third-party/SOURCE-BUNDLE.md) and [application/JVM](licenses/application/SOURCE-BUNDLE.md) instructions. These summaries do not replace any governing licence. Branding rights are described in [NOTICE](NOTICE).
