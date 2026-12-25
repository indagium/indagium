# Indagium — User Guide

Indagium turns a logcat capture into an answer. You open a log — or a whole Android bug report —
filter it down, fold away the noise, mark what matters, and export a write-up you can paste straight
into a ticket.

This guide follows the current source. For the published 1.10.2 installer, see the
[1.10.2 User Guide](https://github.com/indagium/indagium/blob/v1.10.2/docs/USER_GUIDE.md).
For the architecture, see [SAAD.md](SAAD.md).

<!-- github-only -->
**Easier to read on the website:** [indagium.com/guide](https://indagium.com/guide/) has this guide with a side panel and a
search. On GitHub, the list icon at the top right of this file opens an outline.

<!-- /github-only -->
The pictures show the real app with invented logs and an invented shop app called TideCart.

---

## Contents

**New here?** [Install](#1-install) · [Quick start](#2-quick-start) · [The window](#3-the-window)

**Have a job to do?** The [recipes](#28-recipes) go through it step by step: [find a cause](#find-the-cause) ·
[record a problem](#record-it) · [write it up](#write-it-up) ·
[set it up for you or your team](#set-it-up-for-you-or-your-team) · [use AI](#use-ai) · [test with AI](#test-with-ai)

**Looking for a feature?**

| Topic | Sections |
|---|---|
| **Read and filter** | [4. Opening logs](#4-opening-logs) · [5. Reading the log](#5-reading-the-log) · [6. Filtering](#6-filtering) · [7. Highlighters](#7-highlighters) · [8. Sequences](#8-sequences) · [9. Collapsing by hand](#9-collapsing-ranges-by-hand) · [10. Finding text](#10-finding-text) · [11. Minimap and thread map](#11-minimap-and-thread-map) · [12. Crashes and ANRs](#12-crashes-anrs-and-custom-issues) · [13. Saved filters](#13-saved-filters) · [14. Comparing](#14-comparing-two-logs) |
| **Write and share** | [15. Notes](#15-notes-and-analysis-export) · [Shared notes](#shared-notes) · [Past analyses](#past-analyses-the-case-library) · [Sequence diagrams](#sequence-diagram-workspaces) · [16. Show in code](#16-show-in-code) · [18. Merging and splitting](#18-merging-and-splitting) · [19. Exporting](#19-exporting-the-filtered-log) |
| **Record** | [29. Device capture](#29-device-capture) · [DLT and scripts](#dlt-and-script-captures) · [17. Live tailing](#17-live-tailing) · [20. Video sync](#20-video-sync) |
| **AI** | [22. AI assistant](#22-ai-assistant) · [21. Voice dictation](#21-voice-dictation) · [23. External MCP clients](#23-external-mcp-clients) · [30. AI test suites](#30-ai-test-suites) |
| **Reference** | [24. Settings](#24-settings) · [25. Keyboard shortcuts](#25-keyboard-shortcuts) · [26. Where your data lives](#26-where-your-data-lives) · [27. Troubleshooting](#27-troubleshooting) |

Lines with a small triangle hold details. Click one to open it.

---

## 1. Install

Download the build for your platform from the [Releases](https://github.com/indagium/indagium/releases) page.

| Platform | File |
|---|---|
| Linux (x86-64) | `.deb` `indagium_x.y.z-1_amd64.deb` · AppImage `Indagium-x.y.z-x86_64.AppImage` · Flatpak `Indagium-x.y.z-x86_64.flatpak` |
| Linux (arm64) | `.deb` `indagium_x.y.z-1_arm64.deb` · AppImage `Indagium-x.y.z-aarch64.AppImage` · Flatpak `Indagium-x.y.z-aarch64.flatpak` |
| Windows | `Indagium-x.y.z.msi` |
| macOS (Apple Silicon) | `Indagium-x.y.z.dmg` |

### macOS: "could not verify… free of malware"

The macOS build is not signed with an Apple Developer ID, so Gatekeeper blocks a `.dmg` downloaded
through a browser. Either:

```bash
xattr -cr /Applications/Indagium.app
```

or open **System Settings → Privacy & Security**, scroll to the "Indagium was blocked" notice, and
click **Open Anyway**.

### Linux

```bash
# Debian/Ubuntu and compatible distributions
sudo dpkg -i indagium_x.y.z-1_amd64.deb

# AppImage (replace x86_64 with aarch64 on ARM64)
chmod +x Indagium-x.y.z-x86_64.AppImage
./Indagium-x.y.z-x86_64.AppImage

# Flatpak bundle (replace x86_64 with aarch64 on ARM64)
flatpak remote-add --user --if-not-exists flathub https://dl.flathub.org/repo/flathub.flatpakrepo
flatpak install --user flathub org.freedesktop.Platform//24.08
flatpak install --user ./Indagium-x.y.z-x86_64.flatpak
flatpak run com.indagium.Indagium
```

<details>
<summary><b>Older Linux systems and Flatpak limits</b></summary>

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

</details>

<details>
<summary><b>Open log files with Indagium by default</b></summary>

Choose the format that fits your system: `.deb` is best for Debian-family systems, AppImage runs
without installing system files, and Flatpak installs into your user account. All three packages
register Indagium as a *candidate* handler for `.log`, `.txt`, `.logcat`, `.trace`, and `.out` —
they do not make themselves the default. To opt in:

```bash
# Debian package
xdg-mime default indagium-Indagium.desktop text/plain text/x-log

# AppImage or Flatpak
xdg-mime default com.indagium.Indagium.desktop text/plain text/x-log
```

</details>

The Flatpak sandbox permits access to your home directory for logs and source folders, but it
cannot use host-installed **Codex account** or **Claude Code account** CLI profiles. Use an
API/network-backed provider in Flatpak instead.

### Flatpak: "No X11 DISPLAY variable was set"

Indagium's UI toolkit (Java/AWT) needs a real X11 or XWayland display. On a remote/VNC/xrdp/x2go
session, set `DISPLAY` on the **host** before launching — `flatpak run --env=DISPLAY=…` does not
work, because Flatpak decides which X11 socket to bind before the sandbox exists:

```bash
DISPLAY=:1.0 flatpak run com.indagium.Indagium
```

---

## 2. Quick start

Five minutes, start to finished ticket.

1. **Open a log.** Drag a `.log` file onto the window, or click **Open** in the toolbar.
2. **Look for a crash.** The **Issues** panel already lists crashes and ANRs. Click one to jump to it.
3. **Cut it down.** In the filter panels, click the tag you care about. The row count in the log
   toolbar tells you how much survived.
4. **Hide the noise.** Right-click a repeating line → **Hide messages like this**. Repeat twice. Most
   logs collapse by an order of magnitude with three rules.
5. **Mark what matters.** Select the interesting rows, right-click → **Add annotation**. Write one
   sentence about what they show.
6. **Export.** In the Notes panel, click **Copy** for the clipboard, or **Save** to keep the note as a file.

![A crash found in 212,480 lines: the Issues panel, the stack trace, then a filter that leaves the 13 lines of one cart](images/start.webp)

---

## 3. The window

![The Indagium window with its parts named: tabs, toolbar, Layout menu, filter panels, log, minimap and notes](images/window.webp)

**Toolbar**, in its default order. Hover over a button to see its name:

| Button | Does |
|---|---|
| **+** | New tab: open a log, start a capture, run tests, or make a diagram |
| **Filter** | Show/hide the filter panels (`⌘⇧F` / `Ctrl+Shift+F`) |
| **Notes** | Show/hide the notes (`⌘⇧A` / `Ctrl+Shift+A`) |
| **AI** | Show/hide the AI assistant |
| **Video** | Show/hide the video. Appears only when the active tab has a video attached |
| **Compare** | Two tabs side by side (`⌘⇧D` / `Ctrl+Shift+D`) |
| **Search past analyses** | Find an earlier investigation ([§15](#past-analyses-the-case-library)) |
| **Open** and **▾** | Open a log file, or pick a recent one |
| **Layout** | Choose, change, lock and save the arrangement of the panels |
| **⚙** | Settings |

### Moving panels

Every part of the window is a tile: each filter section, the log, the notes, the diagram library, the AI
assistant and the video.

- **Move** a tile by the dotted grip in its header. A highlight shows where it will land.
- **Resize** by dragging the gap between two tiles.
- **Collapse**, **maximize** or **hide** a tile with the buttons in its header. Bring a hidden one back from
  the **Layout** menu.

![Choosing the Analysis layout, then dragging the notes under the log](images/layout.webp)

The **Layout** menu has five presets: **Classic**, **Log focus**, **Filter bar**, **Filtering** and
**Analysis**. **Save current…** keeps your own arrangement under a name; you can rename, update, export and
import saved layouts. A small dot on the button means that the current layout differs from the saved one.
**Lock tiles** prevents accidental moves, and **Revert** or **Reset** puts things back.

The tabs and the toolbar can move too. Drag either one by its grip to another edge of the window, and lock
them there. Themes, corners and tab shapes are in [Settings](#24-settings) › Appearance.

### Tabs and tab groups

Drag a tab to reorder it. When there are more tabs than fit, the rest move into a **▾ N** menu. Right-click a
tab to close, split, merge or watch it.

Logs that belong together can form a **tab group**: right-click a tab → **Add to group** and choose **New
group…**. A group has a name, a colour and an optional icon, and you can collapse it or drag it as one. A
log's open diagrams follow it into the group. Groups are restored on the next launch.

---

## 4. Opening logs

| Method | How |
|---|---|
| Toolbar | **Open** → file dialog |
| Drag and drop | Drop one or more files anywhere on the window |
| Recent files | **▾** beside Open — the last 30 files |
| Command line | `indagium path/to/file.log` |
| OS integration | "Open with" from your file manager; on macOS also via the Dock |

Opening a file while Indagium is already running reuses the running instance rather than starting a
second one (except on macOS, where the system handles it).

The **New** tab is a home screen for opening files and returning to work. It has four tiles, **Open a
log**, **Capture**, **Run tests** and **Diagrams**, which you can move and resize like any other. Its **Recent
files** section can be filtered and switched between a grid and list layout; quick filters help narrow the
list. The layout preference is saved. The toolbar's **▾** menu remains a compact list of the last 30 files.

### Log formats

Indagium reads Android logcat and automotive DLT, and also these text formats: JSON Lines (including Pino, Docker
json-file and systemd journal exports), syslog (RFC 5424 and RFC 3164), logfmt / Go slog text, Kubernetes CRI
container logs, Apache/Nginx access logs, `dmesg`, CSV/TSV and plain text. The format is detected from the content.
Text that matches none of them opens as before, one row per line.

<details>
<summary><b>Details of Logcat, DLT and JSON with metadata</b></summary>

- **Logcat** is read as `threadtime`, `time`, `brief` or `bare`. A line that fits none of them is still shown, with
  the tag `RAW`.
- **DLT** opens `.dlt` captures, raw DLT streams, and the text and CSV exports of DLT Viewer. Non-verbose payloads are
  shown as text and hex, without FIBEX or ARXML definitions. A large capture is split between frames, so every part
  is a valid file. DLT protocol v2 is not supported.
- **JSON with metadata** opens arrays of records and documents containing nested groups of record arrays.
  Rows use metadata timestamps, source and identity fields together with decoded summary fields.
  A combined document offers a **Sections** tile for switching logs; separate JSON files open as individual logs.
  The tile appears only when there is useful section navigation. Empty sections are hidden initially;
  **Show empty** reveals them with a count of zero. Each section keeps its own filters, selection and folds,
  and the selected section is remembered when reopening the session. Nested arrays and linked objects inside
  a message stay in that message's expandable details. Metadata objects in an envelope remain inspectable
  without invented timestamps; standalone metadata objects open through the ordinary JSON reader.
  The TAG column starts hidden for this format. Right-click the log toolbar and choose **Show TAG** or
  **Hide TAG**; the choice is remembered for that tab across section changes and session restore.
  Tags remain available for filtering and in record details. Other formats keep their column defaults.
  This format imports JSON only. Status codes do not create a Log level filter, and sectioned documents
  cannot be tailed or split.

</details>

- **Message details** is a tile on the right of logs with expandable records. Click a message to inspect its fields, initially expanded,
  and collapse individual objects or arrays as needed. Selecting another message replaces the inspector contents.
  Double-click a message row to expand or collapse its inline details. Both inline messages and folded log groups use
  the same disclosure button. The inspector can be moved, resized, collapsed or hidden like the other log-view tiles.
- **Format details**, available by right-clicking a log tab, shows which format was used, how many records parsed, and which features work for
  this file (for example, a log with no process ids has no thread map). Pick another format there and
  **Reparse as new tab**; your original tab, its notes and folds stay as they are.
- If a file matches several formats, a strip above the log asks which one to use.
<details>
<summary><b>JSON Lines and records of several lines</b></summary>

- The **JSON Lines** profile also reads pretty-printed JSON objects, arrays of events, and streams of
  complete JSON objects. A multiline object is one log record; a top-level array gives one record per
  element. Nested objects and arrays within an event stay inside that event.
- Structured JSON and multiline records have a disclosure arrow in the log view. Each starts with a
  compact summary; expand it to inspect nested fields, array elements, or the message's original
  lines. A multiline JSON string can be expanded into its decoded lines too. These child rows keep
  the parent log record's identity; they do not become separate search results or note references.

</details>

<details>
<summary><b>Make or change a format</b></summary>

- **Settings › Reading logs › Log formats** is where you make your own. Choose **New profile** or select a built-in
  format and choose **Duplicate to edit**. For delimited text, start with **New profile** and choose **Set up CSV / TSV**. Select **Current tab**
  to read the original file, or **Paste source** to enter its original text. Pick the delimiter and indicate whether
  the first row contains field names. Choose **Read columns**, assign roles and extra fields, and use **Preview mapping**
  to check the parsed rows and any records kept as raw text. Use the original file text when copying a sample.
- For a custom regex-based text log, paste a representative line in the sample-line builder and assign roles to its
  pieces. **Use these columns** writes an editable record regex. For JSON Lines, enter the source keys alongside
  their roles. Use **Severity mapping** for custom level names and **Timestamp pattern** for custom time formats.
- **Save profile** keeps the draft. Leaving Settings or switching away from a draft offers **Save**, **Discard**
  and **Cancel**. Use **Revert** to restore an edited profile, or **Profile actions › Delete profile…** to remove a
  saved custom profile. Turn on **Always open these extensions with this format** to associate a file extension.
  **Import…**, **Export current…** and **Export bundle…** are in the menu next to **New profile**.

</details>

<details>
<summary><b>How columns, times and levels are shown</b></summary>

- Each column sits under its header. A field the format adds (an access log's status and bytes, a CSV's
  duration) shows its value alone under its name; when you copy, export or add rows to a note, where there
  is no header, it keeps its label (`Status=200`). A column no row has a value for is left out.
- Times written as epoch numbers (Pino, systemd journal) show as ISO date and time with the clock named:
  `Z` for UTC, or the format's own time zone if it sets one, so the same moment reads the same in every
  tab. Seconds since boot (dmesg) carry their unit, `1.500000 s`. The number as written stays in the record.
- Levels show by the format's own names: Pino's 10 … 60 as TRACE … FATAL, journald priorities as
  EMERG … DEBUG, so CRIT and ERROR stay apart.
- A record of several lines (a stack trace under a log line) shows its first line and how many follow,
  `(+2 lines)`; expand it to read them.
- When the message is the last column, wrapped lines align under it. In a narrow pane, the header and rows
  scroll horizontally together, keeping columns such as PID and TID accessible. Original and Filtered panes
  each keep their own horizontal position.
- **Message details** for a format read from text (syslog, logfmt, CSV, access logs, CRI) lists the fields
  the parser found, each once and named as in the source line, with the source line under them. Its copy
  button says what it copies: **Copy JSON**, **Copy line** or **Copy record**. The tile appears when a log has
  expandable records with information beyond the row. A compact dmesg row can already show the whole record.
- **DLT** rows show the session ID under **SID** when present and put the context in **ECU/APID/CTID** by default.
  Right-click the log toolbar and choose **Separate DLT identifiers** to show **ECU**, **APID** and **CTID**
  in separate columns. The choice is saved for that tab. Hover a row's time or inspect its record for the
  available storage time and ECU uptime.

In syslog, dmesg and your own text formats, a line that does not fit the format belongs to the record
above it, so a stack trace printed under a log line is one record with a disclosure arrow, not twenty
rows. Turn this off per format with **Lines that do not match** in Settings › Log formats. Logcat
lines carry their own headers and stay separate records; quoted CSV cells, CRI partial fragments and
binary DLT frames keep the boundaries their formats define.

</details>

Some features depend on what the format contains: level filtering needs a level, time deltas and merging need
comparable timestamps, crash and ANR detection is for Android logs. A feature that cannot work for a file is hidden
or shown disabled with the reason. Format details lists the Android crash checks only for formats they apply
to, and gives one reason when the process filter, process map and process names are all off for want of
process IDs.

### Bug-report archives

Drop a `.zip` or `.7z` Android bug report and Indagium scans it for log candidates — logcat dumps, ANR
traces — and offers a picker. You can open several at once, each in its own tab. If the archive also
contains a screen recording, you can attach it to the tab in the same step (see
[§20](#20-video-sync)).

![Choosing the logs and the screen recording inside a bug report ZIP, then the log opens with its video](images/zip.webp)

### Very large files

Above a size threshold Indagium offers to **split** the file into parts before opening
([§18](#18-merging-and-splitting)). You can decline and open it whole — the log view switches into
*large file mode*, shown in the row-count label, which computes the visible rows in the background
and stays responsive while you filter.

### Memory

All open tabs share half of your computer's RAM. A computer with 16 GB holds about 15 million rows. When it gets
tight, a banner tells you, and closing tabs helps. A running recording is never affected.

<details>
<summary><b>How much memory a log needs</b></summary>

Indagium keeps every parsed row of every open tab in memory, about 550 bytes per row in practice
(the row itself plus the indexes built on top of it). The app's memory cap is half of your computer's
RAM, and all open tabs share it. Roughly, at that rate:

| Computer RAM | Memory cap | Rows that fit across all tabs |
|---|---|---|
| 8 GB | about 4 GB | about 7 million |
| 16 GB | about 8 GB | about 15 million |
| 24 GB | about 12 GB | about 22 million |

These are estimates; real figures vary with line length and with how many filters, notes and
sequences you have. A live device capture adds roughly 2.4 million rows an hour, so a long recording on
a small machine can reach the cap.

</details>

<details>
<summary><b>What the memory warnings mean</b></summary>

When the memory in use (measured after the JVM has cleaned up unused objects) gets close to the cap,
a banner appears under the tab bar:

- **Warning** (about 70% full): "Memory is running low". Close tabs you don't need. You can dismiss
  the banner; it returns if memory use rises further.
- **Critical** (about 85% full, confirmed after a full cleanup): "Memory is almost full". Indagium
  **pauses the log view of live captures** so it cannot run out of memory. Recording is not affected;
  the log and video keep being written to disk.

A paused capture's strip says "Log view paused at row N to save memory". Close other tabs, then press
**Resume** once memory is no longer critical (the button is disabled, with a tooltip, until then). The
view catches up with everything recorded meanwhile.

If you press **Stop** while the view is paused, the recording is finalized normally and the saved
capture and **Save ZIP** contain the **full** log. The tab itself keeps showing only the first N rows,
and the strip says so. Reopen the saved capture to see every row.

</details>

When you open a file that probably will not fit in the memory that is currently free, the split
prompt ([§18](#18-merging-and-splitting)) adds a line such as "Needs about 3.1 GB of memory; about
2.0 GB is free." Split it, close other tabs, or choose **Open as is** to try anyway.

Closing a tab frees its rows; the app hands the freed memory back to the operating system shortly
after, so the memory use shown by your system monitor drops too.

---

## 5. Reading the log

Columns: timestamp, PID, TID, level, tag, message. Row numbers can be turned on in the log toolbar's
right-click options popup.

| Feature | Where |
|---|---|
| **Select a row** | Click. Shift-click or `⇧↑`/`⇧↓` extends. Drag to select a range |
| **Copy** | `⌘C` / `Ctrl+C` copies the selected rows |
| **Select all visible** | `⌘A` / `Ctrl+A` |
| **Add annotation** | `⌘⇧N` / `Ctrl+Shift+N` annotates the selected rows (or the cursor row), like the context menu's first item |
| **Time delta (Δt)** | Toggle in the log toolbar. Shows the gap between adjacent rows, or the offset from the first selected row when you have a selection — the fastest way to spot a stall |
| **Wrapping** | Long messages wrap above a configurable character count; automatic wrapping can be turned off in Settings → Log view |
| **Original / Filtered split** | The **Unfiltered** toolbar button splits the view vertically so you can see the same log with and without your filter |

**Copy masking.** Indagium can replace customer names and IDs when you copy a note. See
[Hide customer data in a note](#hide-customer-data-in-a-note).

---

## 6. Filtering

Filtering is where most of the work happens. Everything below lives in the filter
panels, and most of it also has a right-click shortcut on a log row.

### Log levels

Toggle **V / D / I / W / E / A** individually. (`A` is Assert — Android's highest level.)

A log read through another format names the pills after that format's levels: **T D I W E F** for
TRACE … FATAL (including Pino's numeric levels), **T D I W E C** for syslog and journald, where C covers
CRIT, ALERT and EMERG. Hover a pill to see which levels it covers.

### Tags and packages

Click a tag to include it; there is a separate exclude list. In a log read through another format the
same filter is called **Components** (a logger, a systemd unit, an app; **Comp.** in a narrow column),
and in a DLT log **Contexts** (ECU/APP/CTX; **Ctx** when narrow). There a dotted name such as
`checkout.service` is matched exactly, never as a package prefix. Indagium also groups tags by package
prefix, so you can include or exclude `com.example.network.*` in one action. The panel shows the most
frequent tags first; the count is configurable in Settings → Search & filters.

The log row menu uses **Tag**, **Component** or **Context** as appropriate. It offers identity-based
actions for rows with a usable identifier.

In either Tags search dropdown (the sidebar or filter bar), hover a tag or package result and click
**pid** to choose its processes. A package lists processes that logged any tag under that package
prefix. **Add pid filter** shows every log line from the selected PIDs, including other tags.
Package picks use the current PIDs; choose an individual tag to use **Keep following if the app
restarts**.

### Keyword and regex

The panel has two modes:

- **Tags mode** — the tag lists, message rules, and everything else are active.
- **Regex mode** — a single keyword/regex box filters the whole log.

To narrow the log to one process or thread, type only its number into **Message rules**. That makes a PID/TID rule.

### Message rules

The workhorse. A rule is: include or exclude, a substring or regex, optionally scoped to a tag or a
package prefix, and targeted at either the **message** or the **PID/TID**.

The fastest way to build them is from the log itself: right-click a row → **Hide messages like this**
(or **Show messages like this**), and pick the variant you want from the submenu. Each click adds a
rule you can then edit in the panel.

![48,210 lines cut down by a tag and by hiding or keeping messages like one line](images/filter.webp)

### Log composition

Expand **Log composition** to see repeated messages in the current filtered view. The scan can
take time on large logs, so the tile starts closed when Indagium reopens. To restore it as you left
it, choose **Last state** under **Settings › Reading logs › Log view › Log composition on startup**.

### Clearing

**Clear filter** resets everything for the tab, with a confirmation so you cannot lose a
carefully-built filter by mis-clicking.

---

## 7. Highlighters

A highlighter colours matching rows **without** removing anything else. Use them for the lines you
need to spot while still seeing their surroundings.

![Typing a tag and a cart number, then highlighting the whole line for one and only the match for the other](images/highlight.webp)

Add one from the filter panel, or right-click a row → **Highlight**. Each highlighter has a pattern
(substring or regex), a colour, and an on/off toggle.

In the filter panel, type into the search field to get suggestions grouped as **TEXT** (what you
typed), **TAGS** and **MESSAGES** (repeated messages from Log composition), each with its match count.
Every suggestion has a **Match** and a **Line** button: *Match* colours just the matching text (the
default), *Line* tints the whole row. Use ↑↓ to pick, ←→ to switch Match / Line, Enter to add. Press
Tab on a tag suggestion, or type `tag:Name text`, to limit the highlighter to that tag. A row's
**Match / Line** chip flips an existing highlighter, and clicking its pattern opens an editor for the
pattern, case, where to match (tag, message or anywhere), tag limit and text style. Right-click a row →
**Highlight lines with this tag** tints every line of that tag.

<details>
<summary><b>Styles, colours and your own palette</b></summary>

The Highlighters section lets you choose background and text colours independently, including
text without a coloured background. You can also override the log font for a rule and set bold or
italic text, with a preview before applying it. The compact **Bg** and **Fg** controls enable
background and foreground colours. Click the full text side of a chip, including its padding,
to toggle it; the swatch side opens the colour picker. Hover for a tip explaining both actions.
The **B** and **I** buttons
cycle through **Default**, **On** and **Off**, with their current states shown below: Default keeps
the rule's original formatting, On forces the style, and Off forces normal
weight or non-italic text. These styles apply to the matched text or the whole
line according to the rule's **Match / Line** setting. Right-click highlighting keeps its usual
background-colour behaviour; edit the rule in the filter panel to apply additional text styles.

Both colour pickers offer the same 100 preset colours and up to **256 custom colours**. The section
and context pickers use pages of **10 × 10** swatches. Page sizes stay fixed, including the last page, and each
popup opens on the page containing its selected colour. Create a colour visually, including its transparency, or enter
`#RRGGBB` / `#AARRGGBB` in the expandable **Custom color** editor. The editor starts open; its button
lets you collapse it, and Indagium remembers your choice. Save a colour for reuse in either picker,
or right-click a custom swatch and choose **Delete color** to remove it from your palette. Custom
swatches share the main paged grid; there is no separate Saved colors strip. Built-in presets remain
available. Click the **Highlighters** header to collapse the whole section, including its add
form; Indagium remembers that choice. Click the active-count chip to toggle the rule list. If the
whole section is collapsed, clicking that chip expands the section and shows the rules.
Saved filters, their JSON export/import and the restored session retain each rule's colours and
text styles. The JSON filter library also carries your saved custom palette; importing it merges
those colours with your existing palette.

</details>

<details>
<summary><b>The red rows for errors</b></summary>

The **Error level** row is a built-in whole-row highlight for entries parsed as level **E**. It is
enabled by default with a red background. Edit its background, text colour, font, bold and italic
style in the Highlighters section. Settings → Log view sets the global style; each tab follows
that style until you edit its Error row, then **Use global** clears the tab override. Compare tabs
keep their own Error style while you change which filter the other side displays.

</details>

<details>
<summary><b>Import highlighters from klogg</b></summary>

Highlighters from **klogg** can be imported: drop the klogg `.conf` on the filter panel, or use
**Import** in Saved filters. Each klogg highlighter set arrives as a saved filter that keeps klogg's
own behaviour (first whole-line match wins, capture groups, colours); the review dialog lists any
patterns that could not be carried over.

The review dialog has a switch at the top. **Save as saved filters** adds the sets to your library.
**Add to current filter (tab name)** instead appends the ticked sets' highlighters to the filter of the
tab you are looking at, leaving its tags, levels and rules alone and skipping highlighters it already
has. A klogg import opens in the second mode when a log tab is open; the two modes keep separate ticks.

</details>

Keyword-search matches can also be highlighted in their own colour — a separate toggle in the panel.

---

## 8. Sequences

A sequence folds a recurring region of the log into a single collapsible header.

Define a **start** pattern and optionally an **end** pattern. Every occurrence of the start begins a
group; it closes at the matching end pattern, or at the next start of any sequence if no end matches.
Each sequence has a colour and a **priority** — when two sequences could claim the same line, the
lower priority number wins.

The colour swatches for new and existing sequences use the same preset palette and saved custom
colours as highlighters. Existing sequence colours are preserved, and automatic colour assignment
continues to choose from the usual sequence colours.

Sequences nest one level deep, so a "network request" sequence containing a "retry" sequence renders
as a group inside a group.

The quickest way to create one is from a row: right-click → **Add as sequence**, or use **Set
sequence start** and **Complete sequence end** on two different rows to define both ends at once.

Click a header to expand or collapse it. **Expand all** / **Collapse all** are in the log toolbar.

![Forty uploads folded into one row each, and the failed one opened](images/sequences.webp)

---

## 9. Collapsing ranges by hand

When there is no pattern to match, fold by position instead. Right-click a row:

- **Collapse: To start** — everything from the top of the log to this row.
- **Collapse: To End** — this row to the bottom.
- **Collapse selected** — the currently selected range.

Manual blocks appear in the filter panel's *Collapsed ranges* section, where each has a colour and an
on/off toggle. They survive a restart.

---

## 10. Finding text

`⌘F` / `Ctrl+F` opens Find using **Settings → Search & filters → Find searches** (Search scope behavior). Pressing it
again while Find is open only puts the cursor back in the field you were using; it never changes the
mode. The toolbar Find button opens Find, or closes it when it is already open. The Find bar's
dropdown offers **Filtered**, **Unfiltered**, and **Two searches**:

- **Filtered** searches rows admitted by the current filters. Matches inside collapsed groups are
  included.
- **Unfiltered** searches every line and opens the Original panel.
- **Two searches** shows one field in each panel. Each field keeps its own query, case setting,
  result count, current match, focus, and Next/Previous navigation. For example, Filtered can search
  `timeout` while Original searches `socket closed`; neither field replaces the other's draft.

![Two searches at once: timeout in the whole log, cancelled in the filtered one](images/find.webp)

Use `Enter` and `⇧Enter` in a field to move to its next or previous match; pressed while a new query
is still being searched, the move is applied as soon as the results arrive. `Escape` closes only that
field; closing Find does not hide Original. The `Aa` button toggles case sensitivity, and queries can
use regular expressions. While you type, the previous matches stay highlighted until the new ones
are ready.

When a Filtered search finds nothing, a **Search all lines** button appears next to the `0/0`
counter. It copies the query into the Unfiltered field and switches to Unfiltered, opening Original.

<details>
<summary><b>Choose what ⌘F / Ctrl+F searches</b></summary>

The Search scope behavior setting has five choices. **Filtered**, **Unfiltered**, and **Two searches**
always use that mode for a normal Find open. Two searches opens both independent fields and reveals
Original. **Last search mode** restores the last mode you chose manually,
including Two searches; `⌘⌥F` counts as choosing Unfiltered. **Auto-switch by open view** follows
Original visibility: Unfiltered when Original is open, Filtered when it is hidden, switching as you
show or hide Original. A changed setting applies the next time Find opens. The Find dropdown tooltip
summarizes the active policy and the remembered manual mode.

</details>

`⌘⌥F` / `Ctrl+Alt+F` always opens or focuses Unfiltered. In Two searches it opens that field without
closing Filtered. Compare mode searches each displayed log with its Filtered field only; entering
Compare does not hide or show any Original panel.

<details>
<summary><b>Move both panels together, and other options</b></summary>

**Link split selection and Find** is On by default. The saved preference applies in every
Filtered/Original split view, including single-field modes and Two searches. On mirrors a
Filtered row selection into Original when that row exists, and Find navigation can mirror a match
in either direction. Original row clicks and free scrolling stay local, and the two queries remain
separate. Off keeps each panel's selection and Find navigation local. Explicit annotation,
crash, and video jumps still go to their requested row.

Settings → Search & filters groups the Ctrl+F settings in one card. **Ctrl+F opens** can retarget
`⌘F` to the tag filter or the keyword/regex filter box instead of Find. **Ctrl+F also shows
Original** reveals the Original panel whenever `⌘F` opens; it does not pick the Find field, so with
Auto-switch Find then opens Unfiltered.

</details>

---

## 11. Minimap and thread map

**Minimap.** Replaces the vertical scrollbar with a compressed overview of the whole log, marking
levels, highlighted rows, and issue sites so you can see where the interesting parts are before
scrolling to them. Right-click the minimap (or the log toolbar) to hide it.

**Thread map.** Right-click a row → **Process › Show map**. Indagium colours every thread inside that
row's process and draws a branch gutter beside the log, so interleaved thread activity becomes
readable. Colours are assigned once from the tab's full data, so they do not shift as you filter.
Hide it from the same menu.

![The thread map: one coloured branch per thread beside the log lines](images/thread-map.webp)

---

## 12. Crashes, ANRs and custom issues

Stack traces are folded **automatically** — no configuration. Indagium recognises exception headers,
`at …` frames, `… N more`, and the process lines around them, and tracks one open trace per process
so interleaved crashes do not corrupt each other.

It also detects:

- **Exceptions** — from the folded stack traces, marked fatal or not.
- **ANRs** — from `ActivityManager` messages.
- **Native crashes** — from `Fatal signal N` on the `DEBUG` tag.

These are grouped into categories (All / Crashes / ANRs / Fatal exceptions / Exceptions / Others) you
can jump between.

![A stack trace unfolded, then the Retrace button turns the obfuscated names of a release build into real ones](images/crash.webp)

**Retrace a release build.** A minified app logs names such as `c4.a.b`. In the **Issues** panel, click
**Choose…** beside **Mapping** and pick the `mapping.txt` of that build. A crash then has a **Retrace** button
that shows the stack trace with the original class and method names, ready to copy.

**ANRs.** For the traces file of an "app not responding" report, see the recipe
[Find what blocked the app in an ANR](#find-what-blocked-the-app-in-an-anr).

**Custom issue rules.** Settings → Issue categories lets you add your own named regex rules. Each one becomes
its own navigable category — useful for a project-specific error marker that is not an exception.

---

## 13. Saved filters

A filter you built is worth keeping.

| Action | How |
|---|---|
| Save | Filter panel → *Saved filters* → save, name it, optionally put it in a folder |
| Load | Click a saved filter to apply it to the active tab |
| Favourite | Star it to pin it to the top |
| Organise | Create folders; drag to reorder; folders do not nest |
| Rename / delete | Right-click the entry |
| Export | Export selected filters to a `.json` library file |
| Import | Import a library — a review dialog shows each incoming filter and lets you skip, rename, add, or replace |

Editing a loaded preset turns it into a **draft** for that tab rather than silently modifying the
saved copy. Indagium also writes automatic backups of your filter library, so a bad import is
recoverable.

---

## 14. Comparing two logs

Two different features share the word "compare":

**Compare view** (`⌘⇧D` / `Ctrl+Shift+D`) puts **two tabs side by side**, called A and B. A strip above them
has the controls:

- **Filters apply to A | B | Both.** With **Both**, one filter shows the same thing in both logs. That is what
  you want when you compare a working run with a failing one.
- **B:** the tab to compare with. Click another name to switch.
- **Link scroll** keeps both logs at the same time of day while you scroll.

Each log can also show its unfiltered original, so there are up to four tiles. The **Layout** menu has two
presets for them, **Compare grid** and **Compare rows**.

Note this is a side-by-side view, not a textual diff: Indagium does not compute line-level
differences.

**Original / Filtered split** (the **Unfiltered** button in the log toolbar) splits **one tab**
vertically, showing the same log filtered on one side and complete on the other. Use it to check
what your filter is hiding.

![A failing and a working checkout compared: the same cart filter shows 0 items on the left and 3 items on the right](images/compare.webp)

---

## 15. Notes and analysis export

The Notes panel is where an investigation becomes a document.

### Block types

| Block | Created by |
|---|---|
| **Text** | The panel's add-text action, or `Ctrl+Enter` to add one below the selected block |
| **Log reference** | Select rows → right-click → **Add annotation**. Stores the rows themselves, so the note stays readable after you change the filter — and clicking it jumps back to those lines |
| **Image** | Paste from the clipboard anywhere in the app |
| **Video frame** | Grab the current frame from an attached video ([§20](#20-video-sync)) |

Blocks can be reordered with `Alt+↑` / `Alt+↓`, edited in place, and deleted.

### Shared notes

When one investigation spans several logs (a phone's logcat and a watch's JSON log, say), keep one note for
all of them.

![One note collects lines from the phone log and from the server log](images/shared.webp)

- **New ▾ › New shared note…** starts an empty note and asks which open tabs write into it; **Share this
  note…** turns the current tab's note into a shared one. Lines you add from any member tab go into that
  one note.
- A shared note shows **Shared · N tabs** in its header. Click it to see the member tabs, **Add tab…**,
  **Rename…**, **Stop sharing…** (the note goes back to being one tab's private note) or **Delete shared note…**.
  A tab can switch between its private note and the shared notes it belongs to from **Open ▾ › Shared notes**.
- A log reference from another tab names its file (and section) in a badge. Its **log ↗** chip takes you
  to those rows in their tab and section. For a closed standalone log file, the note offers **Reopen** and uses
  the saved format profile. This also works for a cited Compare tab outside the note's membership.
<details>
<summary><b>Fields, source lines and closed tabs</b></summary>

- In a structured log, right-click a field in the record tree or Message details for **Add field to
  notes**, **Copy value** and **Copy path**. Click, Shift-click, Cmd/Ctrl-click or drag across field lines to
  select several, then **Add selected fields to notes**: the note keeps those fields as a small tree under
  the row, and going back to the rows marks them again.
- To note only the headers of messages that hold JSON or run over several lines, turn off **Details** next to
  **Show** in the note editor, when you add the lines or later with **Edit**. The note, its preview and its exports
  then leave out the nested part. Turn it on again to bring it back.
- Notes in a row from the same file share one "From <file>" line, above the first of them; a note from another
  file starts a new one, and text notes between them do not. Files with the same name are shown with their folder,
  such as "From device-A/logcat.txt". To give one note its own line anyway, turn on
  **Source** next to **Show** in its editor. To have the line on every note again, turn off **One source line per
  run** in Settings › Copy & export.
- Closing a member tab keeps the note; reopening the file brings the tab back into it. Shared notes are
  saved with the session and auto-exported like any note, each to its own file.

</details>

### Document structure

Beyond blocks, a note has:

- **Issue description** — your private working context. It is stored with the note and used for
  similarity search, but is **never** included in the exported Markdown.
- **Prefix** and **suffix** — text before and after the blocks, for a summary and a conclusion.

### Spelling and personal vocabulary

Indagium can check English spelling and grammar in notes. Everything stays on your computer.

<details>
<summary><b>How spelling and the vocabulary work</b></summary>

Notes editors can show local English spelling and grammar suggestions. Put the caret on a marked
word and press **Alt+Enter** (Option+Return on macOS) to open its choices. **Add to vocabulary**
accepts a single spelling word across all existing editors; Settings → Notes & writing → **Personal
vocabulary** lets you search, add or remove saved words. Vocabulary suppresses spelling suggestions
for that complete word in both English variants, while grammar and style suggestions remain. **Import**
merges words from a UTF-8 text file up to 1 MiB, one word per line. **Export** saves the vocabulary
as UTF-8 text. Larger vocabularies are split into numbered files in a folder beside the chosen path.
Import each file to restore the complete vocabulary. **Ignore** dismisses a suggestion for the current
app session only.

</details>

### Getting it out

| Action | Result |
|---|---|
| **Copy** (`⌘C` / `Ctrl+C`) | Copies using the selected default format; its menu offers a one-time format choice |
| **Copy rich preview** | HTML with inline images — paste into a rich-text ticket field |
| **Save** (`⌘S` / `Ctrl+S`) | Asks where, then writes `<logname>_analysis.md` plus a `.ann` sidecar. The usual place is the analysis folder in Settings › Storage & files |
| **Open Note** (`⌘O` / `Ctrl+O`) | Reopens a saved note, restoring every block exactly |
| **Preview** | Rendered Markdown in the panel |

The `.ann` sidecar is what makes a saved note fully reversible — it preserves block structure, image
bytes, and log references that plain Markdown cannot carry. Keep the two files together.

![A finished note in the preview, copied in the format for Jira](images/notes.webp)

<details>
<summary><b>Copy formats, masking and formatting options</b></summary>

**Copy** uses the selected default format; its menu offers Microsoft
Teams, Jira Cloud, Jira wiki, Markdown, or HTML. Teams copy preserves formatted notes and log code
blocks, with a plain-text fallback. Images and diagrams are represented by captions and export
filenames; use **Export frames** to attach those files separately. Choosing a format for one copy
does not change the default selected in the **Copy default** dropdown under Settings → Copy &
export. **Copy rich preview** copies HTML with inline
images so one paste can reproduce the note and its pictures in a rich-text editor. Ordered
text-replacement rules in Settings
→ Copy & export apply to copied notes (including rich preview), so you can mask identifiers
before sharing. The rules affect copied output; they do not rewrite the stored note. The optional
block-numbering setting is reflected in the rendered note and its copied/exported representation.
`Ctrl+Enter` adds a text block below the selected block, `Alt+↑` / `Alt+↓` reorders blocks, and
`⌘C` / `Ctrl+C` copies the annotation in its chosen format.

**Formatting options** (Settings → Notes & writing, Copy & export and Storage & files): Markdown indented style or **Jira**
style (log blocks wrapped in `{code:java}`, images as `!frame-01.jpg!` wiki anchors), automatic block
numbering, a custom prefix label, and auto-export on every edit.

**New** starts a fresh notes document and restores **From** using the current log source and your
configured prefix label. It clears the previous analysis content and selects a fresh save filename;
the previously saved document remains available through Open Note.

</details>

### Past analyses: the case library

Every saved note can help with the next bug. **Search past analyses** in the toolbar opens the **Case Library**,
a search over the saved notes in your analysis folder (Settings › Storage & files). The first time, click **Index my notes**.

Type what you see, for example `empty cart sync`. A result shows the title, the issue and how well it fits;
notes that share tags with your open log rank higher. Click one to read it. From there you can copy or export
it, **Open notes only**, or **Reopen investigation** to get the log and its filter back. If the log has moved,
use **Locate log…** first.

![Searching earlier analyses for an empty cart and opening the note with its fix](images/cases.webp)

### Sequence-diagram workspaces

A sequence diagram shows who called whom, in order. Select the rows of the event, right-click → **Sequence
diagram…**, and Indagium drafts one from them. You can also draw one [without a log](#draw-a-sequence-diagram-without-a-log), by hand or as text.

![Five selected rows become a diagram; the missing targets are set one by one and the result is copied](images/diagram.webp)

A diagram opens in its own tab with four tiles that you can move and hide: **Messages**, **Lifelines**,
**Artifacts** (fragments, notes and delays) and **Diagram preview**. The preview can be panned, zoomed and
fitted. The website has a [walkthrough page](https://indagium.com/sequence-diagrams/).

The draft is a starting point. Indagium takes a target only from evidence in the log: neighbouring lines on
the same thread within 250 ms, or lines that share a request or trace ID. It does not guess the others.

#### Choose and organise lifelines

Each lifeline is one tag, or several tags merged into one. In the **Lifelines** tile you can add, rename,
merge, hide, remove and reorder them. **+ lifeline** adds one that has no tag, for a person, a server or a
device. A lifeline that still has messages can be removed only after its messages have another one.

#### Edit interactions

**Two views of the messages.** The **Messages** tile switches between:

- **Templates**: one row per kind of message, however often it occurs. Edit the text, From, To and arrow type
  here, and every occurrence changes.
- **Sequence**: one row per arrow, in the order of the picture.

**Change the order.** Drag a row in the **Sequence** view, or drag the arrow in the preview. The arrow's
right-click menu has **Move**, and `Alt+↑` / `Alt+↓` move the selected arrow. **Reset** goes back to the order
of the log. Moving an arrow never changes the timestamps of the log lines behind it.

**Fill in missing targets.** A message without a target is marked **needs target** and drawn as a dashed stub.
**Fix these** goes through them one by one: it shows the surrounding log lines, and you pick a lifeline, make it a
self-call, mark it as lost, or skip it.

**Group and annotate.** Select several messages to change their From or To together, merge them, hide them, or
group them as a fragment such as **alt**, **opt**, **loop** or **par**. You can also add notes, delays and
activation bars, and right-click a line of the diagram for most of these actions.

**Edit as text.** Click **Edit** in the diagram's toolbar to open the source beside the picture, as PlantUML or
Mermaid. The **Editor + diagram** layout puts both side by side. The editor completes names, lists problems with
their line, and has find and replace (`⌘F` / `Ctrl+F`) and commenting (`⌘/` / `Ctrl+/`). The picture follows while
you type, and the diagram keeps each valid change. With **Live preview** turned off, **Apply** does that when you
are ready. If an edit would remove lines that are linked to the log, Indagium asks first.

**Regenerate** builds a new draft for a scope you choose: the selection, the visible rows or a time range. A
review lists what would change, and you accept or reject each row. Messages you have edited stay as they are.
With an indexed [source folder](#16-show-in-code), the source code can supply more targets.

**Back to the evidence.** Every message keeps the log rows it came from. Expand it to see them, and click one to
jump to that line. If the log is closed, the diagram still opens and can still be edited.

#### Drafts, notes, and export

Diagrams are kept in the diagram library. Open them again from **New tab › Diagrams** or from the **Diagram
library** panel beside the log. You can search them and show all, only those of a log (**Ticket**), or only those
without one (**No ticket**).

**Attach** puts a diagram into the notes, either as a **Snapshot** that stays as it is, or as a **Live link** that
follows your later edits. **Copy ▾** offers the PNG image, the PlantUML source and the Mermaid source.

Image is the default attachment/export representation, so a saved Markdown or Jira analysis contains
the diagram PNG (for example, `!diagram-01.png!`) as well as the image file. Choose source export
when Mermaid or PlantUML text is the useful review artifact. Changing a title, caption, or export
format updates metadata only; it does not rebuild the diagram.

---

## 16. Show in code

Register your project's source folders and Indagium will tell you which line of code printed a given
log line.

**Setup.** Settings → Source code → add one or more folders. Indagium scans `.kt` and `.java` files
for `Log.*` and `Timber.*` calls, extracts the message template, resolves the `TAG` constant, and
records the enclosing method. Indexing is incremental — only changed files are re-read.

**Use.** Right-click a log row → **Show code** opens a popup with the resolved method's source, its
path, and its line range. **Open file** launches your editor instead (auto-detected, or configure the
command in Settings → Source code).

**Custom log wrappers.** If your project logs through its own helper rather than `Log.d` directly,
Settings → Source code lets you define wrapper rules: the owner type, the method name, and which
argument positions hold the tag, the message, and the throwable. There is also an auto-discovery
option that infers wrappers from the code.

When a message is too generic to identify uniquely (a bare `"done"`), Indagium says so rather than
guessing — matches below a specificity threshold are suppressed when any specific match exists, and
capped in confidence when none does.

![Right-clicking an error line and opening the method that logged it](images/code.webp)

---

## 17. Live tailing

Right-click a tab → **Start Live Watching**. Indagium polls the file and appends new lines as they
arrive, with your filter still applied. Crash re-detection re-runs periodically rather than on every
line, so a fast-writing log stays smooth.

Available only for real files on disk — not for tabs backed by an archive entry or produced by a
merge. Autosave pauses while any tab is tailing so a session write cannot collide with an append.

Stop from the same menu.

---

## 18. Merging and splitting

**Merge** (tab right-click → **Merge…**). Combines several open tabs into one, ordered by timestamp,
with each row badged by the file it came from. Use it to interleave a main log with a system log.

> Merge orders rows by **time of day**, so date-less timestamps spanning midnight or multiple days
> cannot be reliably ordered. For formats that include a calendar date, Indagium retains the month/day
> alongside the displayed time and uses it for timeline deltas and log/video timing. Date-less rows
> still use an estimated day rollover.

**Split** (tab right-click → **Split…**, or accept the prompt when opening a very large file).
Divides the file into parts and opens them as tabs. Plain-text and Logcat splits retain the
original bytes. Record-aware splits can repeat CSV headers or reformat JSON so each part can be
read on its own. Sectioned metadata JSON and Kubernetes CRI logs need to be opened whole.

---

## 19. Exporting the filtered log

Log toolbar → **Export ▾** → **TXT** or **CSV**.

Exports the **complete filtered set** — every row your filter admits, regardless of what is currently
collapsed or scrolled into view. CSV columns are `ts,level,tag,pid,tid,msg`.

---

## 20. Video sync

Attach a screen recording to an existing log and scrub one from the other. This manual workflow is
useful when the video already exists separately. For a new reproduction, [device capture](#29-device-capture)
records logcat and screen video together and writes the synchronization details into a ZIP that links
automatically when reopened.

**Attach.** Drop a video file (`.mp4`, `.mkv`, `.webm`, `.mov`, `.m4v`, `.avi`) onto the tab, or pick
it from a bug-report archive when opening one. The **Video** toolbar button appears once a tab has
an attachment.

**Anchor.** Play to the moment you care about, then right-click the log row that corresponds to it →
**Video › Link to \<time\>**. That single anchor defines the offset between video time and log time
for the whole recording. A device capture can contain separate clock segments after
reconnection, reboot, or a clock change. Linking a row in such a capture corrects its segment
without shifting other segments. Rows with missing or unreliable timestamps remain visible but
have no automatic video position.

**Then:**

- Right-click any row → **Video › Show** to do the same from the menu.
- Double-click a row, and the video jumps to it.
- Turn on **Follow**, and the log moves along while the video plays. **Logs** jumps once to the line of the current picture.
- Grab the current frame straight into your notes as a video-frame block, complete with a provenance
  line naming the source and timestamp.

The player has play/pause, seek, a rate stepper, volume and mute, rotation (for recordings captured
sideways), and a detach-to-window option.

![Clicking log lines moves the screen recording to the same moment](images/video-sync.webp)

---

## 21. Voice dictation

The microphone button beside **Send** in the AI composer records your default microphone, transcribes
locally, and appends the text to the composer for you to edit. Nothing is sent anywhere and no
request starts until you press **Send** yourself.

**First use** asks before downloading a Whisper model. After that one download, dictation works offline on
macOS, Windows, and Linux.

| Model | Download | Good for |
|---|---|---|
| **Base** | about 142 MiB | Speed |
| **Small** | about 465 MiB | Short dictation in other languages |
| **Large v3** | about 2.9 GiB | Best accuracy; needs more memory and time |
| **Large v3 Turbo** | about 1.5 GiB | Accuracy with faster decoding; no translation |

![Dictating a question to the AI assistant](images/dictate.webp)

The **EN** control beside the microphone toggles local English translation.

**Native engines** (Settings → AI → Voice input) are an opt-in alternative: on-device Apple Speech on
macOS, or an installed offline Windows Speech language pack on Windows. Neither ever falls back to a
cloud service. They transcribe in the spoken language; only Whisper offers translation.

Whisper runs on your computer through whisper.cpp, on macOS with Metal. Recordings and transcripts are never
written to disk.

---

## 22. AI assistant

The AI panel can investigate the active tab using the same tools you use — filters, selection,
folding, source resolution, notes.

### Choosing a provider

Settings → AI → Providers. Five kinds:

| Kind | Auth | Notes |
|---|---|---|
| **LM Studio / OpenAI-compatible** | API key (often none for local) | Default profile points at `http://127.0.0.1:1234/v1` |
| **OpenAI API** | API key | |
| **Anthropic API** | API key | Supports extended thinking on capable models |
| **Codex account** | Your signed-in Codex CLI | No API key — Indagium drives the CLI. On macOS, the `codex` inside ChatGPT works too |
| **Claude Code account** | Your signed-in Claude Code CLI | No API key |

API keys are held **in memory for the current launch only**. They are never written to the autosave,
settings, notes, or exports, and must be re-entered after a restart.

A non-loopback endpoint is blocked until you acknowledge, in Settings, that requests will disclose
log text, source paths and snippets, and tool results to that provider. **Test connection** probes an
endpoint without saving anything.

### Asking

Right-click a log row → **Ask AI** to attach it to your question. Then type the question, or open **Commands** and choose
**Log line**, **Check error**, **Find root cause**, **Build timeline**, **Sequence diagram** or **Investigate issue**. Type `/` in
the message box for the same commands.

**Custom commands.** Settings → AI → Commands lets you save your own prompts as named `/commands` —
your team's standard triage questions, one keystroke away.

### What you see back

Each reply shows when it was sent, how long the first token and the full answer took, and token usage
if the provider reports it. Tool activity appears in a collapsible **Investigation** section between
your message and the answer.

**Evidence cards** are clickable links back into the log, the source, or your notes. They are built
only from actual tool results — never from line numbers the model wrote in prose — so a card always
points at something real.

### Staying in control

| Control | Behaviour |
|---|---|
| **Confirmation cards** | Anything touching files or tabs — opening, splitting, closing, merging, tailing, exporting, saving or loading notes — pauses for **Allow** or **Deny** |
| **Tool budget** | One request is capped at a configurable number of analysis/operational tool calls (default 100). Notes and annotation operations are **unlimited**, so the agent can always write up what it found |
| **Stop** | Cancels the active run — or press `Escape` |
| **Retry** | Resends the last request after an error or cancellation |
| **Tab scope** | A conversation belongs to one tab and one launch. Switching tabs shows that tab's session; restarting clears all of them |

Account-based agents (Codex, Claude Code) get a fresh empty temporary workspace and a private,
short-lived tool endpoint that is revoked when the run ends. They receive no source-folder or
application-workspace access — all evidence reaches them through Indagium's tools.

![Asking why the payment crashed: the assistant searches the log, filters it and answers with the cause](images/ai.webp)

*The answer in this clip is scripted. A real one depends on the model you connect.*

---

## 23. External MCP clients

Indagium has a Model Context Protocol server **built into the app**. Any MCP client — LM Studio,
Claude Code, Codex, or your own tooling — can drive it over a URL, with nothing to install.

It is **off by default**. Turn it on in Settings → Integrations, then click **Connection info…** for
the URL, the bearer token, and a copyable client configuration.

Full instructions: [mcp/README.md](mcp/README.md).
Tool reference: [mcp/AVAILABLE_METHODS.md](mcp/AVAILABLE_METHODS.md).
Prompt patterns: [mcp/ANALYSIS_PLAYBOOK.md](mcp/ANALYSIS_PLAYBOOK.md).

---

## 24. Settings

Settings has **19 main pages in 7 groups**, plus four Capture & video sub-pages. The left list shows the
groups and the right side shows the selected page. The footer keeps **Keyboard shortcuts**, **Setup assistant…**,
the version and author (a link to About) and **Done** in view on every page. Each setting has its name and
a short description on the left and its control on the right. Related settings share a card. Every
on/off setting is a switch; settings that depend on another one (for example Pid copy as name, which needs
PID and TID copying) sit indented under it and dim while it is off.

| Group | Page | Covers |
|---|---|---|
| **Workspace** | **General** | Workspace profile cards (import, export and **Save current setup as profile…** are in the group's **⋯** menu), the Customized banner, the profile's layout, memory for inactive tabs (a switch plus minutes), and automatic update checks with **Check now** |
| | **Appearance** | Theme (20 built in, plus Special themes), interface and log fonts, log font size, interface scale, the Linux file picker, and **Corners**: Tiles (five shapes) and Toolbar (**Same as tiles** or its own shape) |
| | **Tabs & toolbar** | Tab style and what a tab shows, tab position, width, label and close button, visible tabs, toolbar placement (edge, alignment, order), button labels, and locking the layout |
| **Reading logs** | **Log view** | Row numbers, row wrapping, process names in new tabs, the colour of field names and where values start (after the name or in a column) in expanded JSON records and Message details, Crash and Error row highlights, opening files with Original, Log composition on startup, the minimap, following live logs |
| | **Search & filters** | Search scope behavior, what `⌘F` opens, whether it also shows Original, split selection/Find linking, most-used tags, filter list height, the regex summary, navigation scroll margin |
| | **Issue categories** | Custom issue rules (name + regex) |
| | **Log formats** | Built-in format profiles, custom field mapping, guided CSV/TSV setup, previews, import and export |
| | **Source code** | Source folders, the editor that opens code, log wrapper rules, auto-discovery, index status and reindex |
| **Notes** | **Notes & writing** | Block numbering, Markdown vs Jira log blocks, inline Markdown, the diagram note action, English proofreading and the personal vocabulary |
| | **Copy & export** | Copy default, PID and TID, row number and time delta, copy-masking rules, diagram export format, the annotation file prefix |
| **Devices** | **Capture & video** | The New tab's *Before start* defaults (recording, quality, sound, device display, logcat buffers), device availability, and four sub-pages: **Tools** (adb, scrcpy, hardware mirror), **Limits and snapshots**, **Mark issue**, **Video playback** |
| **AI** | **Providers** | Provider profiles, models, reasoning effort, API keys, remote-disclosure acknowledgement, max tool calls per request, connection test |
| | **Commands** | Custom `/command` prompt library |
| | **Voice input** | Engine, languages, translation, Whisper model download and removal |
| **Testing** | **Test runs** | What a new AI test run starts from (judge, evidence, how long an unanswered confirmation waits), recorded-case evidence and the three test folders; see [30. AI test suites](#30-ai-test-suites) |
| | **Issue tracker** | The tracker an AI test issue can be filed in: MCP URL, authentication header, access token, filing profile and prompt, connection test |
| **System** | **Storage & files** | The default parent plus separate analysis, capture-session, snapshot and saved-ZIP folders, auto-save and filter backups, disk use, clear temporary data and reset app data |
| | **Integrations** | MCP control server on/off, port, allow browser clients, regenerate token, connection info, diagnostic logging |
| | **About** | Version, author, update check, edition, the GitHub repository, support and the license |

<details>
<summary><b>Fonts, corners and special themes</b></summary>

**Interface font** and **Log font** are separate searchable dropdowns in Appearance. Opening a
dropdown shows available installed families with the current choice marked; use its search field
to narrow the list. The Log font dropdown starts with **Monospace (default)** and **Proportional
(default)**: picking one uses the app's own fallback family of that kind instead of a named font,
which replaces the former separate "Fallback log family" setting. A highlighter inherits the log font
unless you override it for that rule. If a selected family is unavailable on another computer,
Indagium uses the corresponding default while retaining the selected name.

**Same as tiles** (Appearance › Corners › Toolbar) makes the toolbar's button groups follow the Tiles
shape; choosing one of the five shapes there gives the toolbar its own. An existing setup whose toolbar
already differed from its tiles keeps that look.

Under **Appearance › Theme › Special themes**, you can choose **Ready prompt**, **Tulips**, **Coffee bear**, **Retro** or
one of the five **Grand Trace Analyzer** looks at any time. Those are the sunset coast, **Bayside**, **Keys**, **State park**
and **Violet dusk**, under the **Grand Trace** filter; the Free edition has the sunset coast only.
**Día de Muertos**, **Thanksgiving**, **Classic Christmas**, **Cozy Christmas** (both December 10 to 27),
**First snow** (December 1 to January 7), **New Year's Eve** (December 28 to January 2) and **Programmers' Day**
(September 12 to 14) also have automatic dates; when two are open, the one you selected wins, else the first in the list
(Classic Christmas before Cozy Christmas, New Year's Eve before First snow). Retro and the Grand Trace Analyzer looks never switch on by themselves. Two of those
looks, the sunset coast and Violet dusk, can also pulse a siren glow on the window edges; it stays off until you switch it on
under the theme's effects. Use **My tab style** in a pack's tab settings to keep your usual tabs while its other effects are active.

**Interactive** themes are little toy boxes. There are 33 of them, under the **Interactive** filter, on seven subjects, which a second row of filter buttons
picks: sports, animals, adventure, worlds, hearth, music and stories. The Free edition has the first theme of each subject. The scene in the two bottom corners and in the tab bar changes
with the time of day, visitors walk in now and then, and the toys can be clicked, dragged and thrown. Work comes first: where a
toy lies under a tile, it stays faint behind it and every click goes to the tile. To play, click the game controller in the
toolbar or press `⌘⇧Y` / `Ctrl+Shift+Y`. That brings the toys to the front; the same button or `Esc` puts them back. Beside the
toys, the app keeps working as usual even while you play. The last button of the group shows the next scene. **Sounds when
you play** is off until you switch it on in the Layout menu, and nothing moves by itself when the theme's animations are off.

In **Football** a match has ten balls, and what you press decides your side. Throw the ball at the goal to shoot; press the goal
or its keeper to defend it: a striker runs up and shoots, the keeper steps and jumps to the pointer and stops the ball with any part
of its body, a click makes a dive, and the shots wait whenever the pointer leaves the goal. Goals and saves are your points; a goal let in, a saved shot or a missed one is the rival's. Shots count only from
further out than the edge of the right corner. From the third ball on, some of the rival's shots swerve.
The other sports have matches of ten rounds too:

| Theme | Play it | Or press this to change sides |
|---|---|---|
| Basketball | Throw the ball high, over the giraffe and into the hoop | The giraffe: jump at a lion's shots, some of which are feints |
| Ice hockey | Flick the puck past the walrus | The walrus or the goal: stop a penguin's slap shots |
| American football | Kick the ball between the posts, over the bulldog; the ribbons and the zebra tell the wind | The bulldog: block a bull's kicks |
| Baseball, Cricket | Press the batter for a ball and press again to hit it; timing decides how far it goes | The bowler or pitcher: throw the ball at the marked box, fast and near its edge |
| Tennis, Badminton | Press the ball to serve, then hold the racket at the ring where the ball arrives; a racket that moves fast smashes | |
| Boxing | Pull the glove back and aim over or under the kangaroo's guard | The kangaroo: hold its guard where the next punch lands |
| Bowling | Roll the ball level and at a good pace; two rolls a frame | |

The board of a sport, above the right corner, shows the score, a lamp for every ball and your best match. Press it, or the cup button in the toolbar, for
the table of the five best matches, **New match** and **Reset records…**, which asks before it deletes them.

The other interactive themes have no matches. A small sign above the right corner counts what you did or gives a hint. The first theme of each
subject is the one in the Free edition:

| Theme | Things to try |
|---|---|
| *Animals:* **Alley cats** | Pet the cats, switch the laser pointer on, throw the yarn, hold a concert under the moon |
| **Dog park** | Throw the ball for the dogs, blow the whistle, open the treat jar |
| **Night raccoons** | Offer a cookie, point the torch at the thieves, look into the bins |
| *Adventure:* **Lantern Wood** | Drag the lantern over the log: it finds eight glow marks. Read about them on the trail map |
| **Dino mini golf** | Pull the golf ball back and let go; a flying dinosaur gives it a lift |
| *Worlds:* **School of spells** | Hold the wand and draw a circle, a zigzag, a line up or a line down; pour bottles into the cauldron |
| **Old road legend** | Shoot arrows at the target, pull the sword up, toss the dragon a coin |
| **Starlit tides** | Launch comets into orbit, move the planets, click the seven stars to wake a whale |
| **Atomic tomorrow** | Zap saucers, play the theremin, switch channels, take the robot's head off |
| *Hearth:* **Fireside** | Roast a marshmallow until it is golden, feed and pump the fire, wipe the window |
| **Pirate cove** | Pull the cannon back and fire at the ship, turn the wheel, open the chest |
| *Music:* **Six strings** | Strum the guitar, pick a chord, open the songbook |
| **Piano and the cat** | Play the keys, let the cat walk over them, choose a tune and its tempo |
| **Orchestra pit** | Bring the players in one by one and lead them with the baton |
| **Jazz cellar** | Bring the band in and move the golden horn for a solo |
| **Porch blues** | Click the hound for twelve bars, slide along the string, play the harmonica |
| **Rock stage** | Play the drums and the guitar, turn the amplifier up |
| *Stories:* **Critter City** | Drag each parcel to the door that fits it, stop the traffic, knock at windows |
| **The Toy Shelf** | The toys move only while the pointer is away from them. Open the dolls, turn the handle of the box, wind up the mouse |
| **Coral Court** | Ring the jellyfish, bring pearls to the chest, play the harp and hear the otter answer |
| **Frost Palace** | Draw on the mirror to make a snowflake, play the icicles, pull the sledge up the hill |
| **Lamp Bazaar** | Rub the lamp for a wish, pour tea from high up, let the carpet follow the pointer |
| **Savanna Drums** | Click the elephant and play its phrase back on the drums; drag the sun to change the hour |

</details>

<details>
<summary><b>Search, workspace profiles and the setup assistant</b></summary>

Use the Settings search field to find a setting by name or task; results are grouped by page and show
"Group › Page", and activating one jumps to its page and control. `⌘F` / `Ctrl+F` focuses the Settings
search while Settings is open and `Esc` clears the query first. Workspace
profiles can be applied, customized and saved under a new name, renamed, updated from the current
layout, or exported/imported as JSON. The setup assistant offers five steps—Workspace, Look, Folders,
Search, and Capture. Its Search step contains five preferences: **Search scope behavior**, **Ctrl+F opens**,
**Ctrl+F also shows Original**, **Original panel for new files**, and **Link split selection and Find**;
the last three are switches. They are prefilled with current values and take effect as you edit them.
Users who completed the earlier wizard are shown the new Search step once, with their current workspace
profile kept. Finish, Skip, Escape, or closing the window acknowledges the current wizard revision; use
**Setup assistant…** in the Settings footer to start from Workspace.

</details>

<details>
<summary><b>Folders, temporary data and reset</b></summary>

On **Storage & files** the save folders are independent: the default parent folder, analysis artifacts, retained capture sessions,
live snapshots, and portable ZIP exports. Changing the capture-session folder affects new sessions;
existing session data stays in its original location.

Also on that page: **clear temporary data** (archive cache and similar) and **reset all app data**, which
returns Indagium to a first-run state.

</details>

---

## 25. Keyboard shortcuts

Press `⌘/` / `Ctrl+/` in the app for this list. `⌘` on macOS, `Ctrl` elsewhere.

### Global

| Shortcut | Action |
|---|---|
| `⌘⇧F` / `Ctrl+Shift+F` | Toggle filter panel |
| `⌘⇧A` / `Ctrl+Shift+A` | Toggle notes panel |
| `⌘⇧D` / `Ctrl+Shift+D` | Toggle compare mode |
| `⌘⇧Y` / `Ctrl+Shift+Y` | Play with an interactive theme, or stop (`Esc` also stops) |
| `⌘F` / `Ctrl+F` | Open Find using Search scope behavior (or focus Settings search when Settings is open) |
| `⌘⌥F` / `Ctrl+Alt+F` | Open or focus Find in Unfiltered / Original |
| `⌘1` / `⌘2` / `⌘3` | Focus Filters / Log / Notes |
| `⌘]` / `Ctrl+]` | Next tab |
| `⌘[` / `Ctrl+[` | Previous tab |
| `Ctrl+Tab` / `Ctrl+⇧+Tab` | Next / previous tab |
| `⌘W` / `Ctrl+W` | Close current tab |
| `⌘/` / `Ctrl+/` | Show keyboard shortcuts |

### Panel navigation

| Shortcut | Action |
|---|---|
| `F6` | Move focus to next panel |
| `⇧F6` | Move focus to previous panel |
| `↑` / `↓` | Move through the focused panel |
| `Enter` / `Space` | Activate the focused item |
| `Escape` | Close popup or leave edit mode |

### Log view

| Shortcut | Action |
|---|---|
| `↑` / `↓` | Move selected log row |
| `Page Up` / `Page Down` | Move by page |
| `Home` / `End` | Jump to first / last row |
| `⇧↑` / `⇧↓` | Extend row selection |
| `⌘A` / `⌘C` | Select all visible rows / copy selected rows |
| `⌘⇧N` | Add annotation for selected rows |
| `Enter` / `⇧F10` | Open context menu for selected row |
| `Space` | Toggle current row selection |
| `Enter` / `⇧Enter` in Find | Jump to next / previous match in that field |
| `Escape` in Find | Close that field |

### Filters

| Shortcut | Action |
|---|---|
| `↑` / `↓` | Move through filter controls |
| `←` / `→` | Change option or row action |
| `Enter` / `Space` | Apply focused filter control |
| `Alt+↑` / `Alt+↓` | Move selected sequence |
| `Delete` | Remove selected filter item |

### Notes

| Shortcut | Action |
|---|---|
| `⌘S` / `⌘O` | Save note / open note |
| `⌘C` | Copy note markdown |
| `Alt+↑` / `Alt+↓` | Move selected note block |
| `Ctrl+Enter` | Add text block below |
| `Delete` | Remove selected note block |

### Popups

| Shortcut | Action |
|---|---|
| `↑` / `↓` | Move highlight |
| `Enter` | Activate highlighted item |
| `Escape` | Close menu or popup |

---

## 26. Where your data lives

One directory holds everything Indagium stores:

| OS | Directory |
|---|---|
| macOS | `~/Library/Application Support/Indagium` |
| Windows | `%APPDATA%\Indagium` |
| Linux | `$XDG_STATE_HOME/Indagium`, or `~/.local/state/Indagium` |

| File or folder | What it is |
|---|---|
| `autosave.cache` | Your session: open tabs, filters, notes, settings, recents |
| `notes/` | Saved analyses (`*_analysis.md` + `.ann` sidecars) |
| `source-index` | The indexed source call sites |
| `case-index` | Similarity index over your past notes |
| `filter-backups/` | Automatic saved-filter backups |
| `custom-ai-commands/` | Your custom `/commands`, one `.md` each |
| `voice-models/` | Downloaded Whisper models |
| `archive-cache/` | Videos extracted from bug-report archives |
| `control-token` | Bearer token for the MCP control server |
| `indagium-debug.log` | Diagnostic log — only when you turn it on |

AI test suites, test runs and issues are **not** here: they live in your save folders (*Settings → Test runs*), by
default `<Default save folder>/test-suites`, `/test-runs` and `/test-issues` (`~/Documents/Indagium` unless you chose
another Default save folder). Each can be moved to a folder of your choice; see [30. AI test suites](#30-ai-test-suites).
Older versions kept the suites and issues in a `testing/` folder here; the first start of a newer version moves them.

**What is never stored:** AI API keys (memory only, for one launch), AI conversations (cleared on
restart), voice recordings and transcripts. The one secret Indagium does keep is the issue tracker's access
token, and only in your operating system's keychain (see [30. AI test suites](#30-ai-test-suites)).

<details>
<summary><b>Upgrading from openLog</b></summary>

The first launch after upgrading copies your session, notes, custom AI
commands, filter backups, and source/case indexes across from the old `openLog2`-named directory
into the new `Indagium` one, once. Your old directory is left untouched — nothing is deleted or
moved — so it is always safe to remove by hand later if you no longer need it.

</details>

Your session is saved automatically, a fraction of a second after each change, and restored on next
launch. Restoring shows the window immediately and streams the log bodies in behind it, so a session
with several huge files still opens fast.

---

## 27. Troubleshooting

**A file is taking forever to open.** After a while Indagium offers a dialog with *Cancel loading*,
*Close all tabs*, *Clear cache*, and *Keep waiting*. For genuinely huge files, accept the split
prompt when opening instead.

**"Port already in use" when enabling the MCP server.** Change the port in Settings → Integrations.
If the server fails to start from a saved setting, Indagium turns the toggle back off rather than
retrying on every launch.

**AI provider unreachable.** Use **Test connection** in Settings → AI → Providers. Check the endpoint
includes its version path (most end in `/v1`), and that a local server such as LM Studio is running.

**"Choose or enter a model".** Model discovery is optional — type the exact model id your provider
exposes.

**"Remote provider blocked".** Acknowledge the remote data-disclosure notice in Settings, then save
the profile. HTTP and HTTPS are both allowed once acknowledged.

**"MCP … budget exhausted".** The analysis allowance for that request is spent.
Notes and annotation reads/writes are unlimited and do not consume it, so the AI can still save what
it found. Raise **Max MCP tool calls per request** (100 by default) in Settings → AI → Providers.

**Codex or Claude Code will not start.** Use **Detect** or **Browse** in the account profile to
select the CLI executable, then sign in to that CLI itself. Account profiles never accept API keys.

**Video will not play.** The panel shows the decoder's error. Some recordings use codecs the bundled
FFmpeg build does not support; re-encoding to H.264 MP4 is the reliable workaround.

**Show in code finds nothing.** Confirm the folder is registered and indexed (Settings → Source code
shows status), and that your project logs through `Log.*`/`Timber.*` or a configured wrapper rule.
Very generic messages are deliberately not matched.

**"Autosave failed".** An inline hint appears in Settings rather than a dialog, so it cannot
interrupt you. Check the app-data directory is writable and has space.

---

## 28. Recipes

Whole jobs from start to finish. Button names are in **bold**.

- **Find the cause:** [a crash from a bug report](#triage-a-crash-from-a-bug-report-in-under-a-minute) ·
  [a crash in a release build](#read-a-crash-from-a-release-build) ·
  [an ANR](#find-what-blocked-the-app-in-an-anr) ·
  [a slow app](#find-out-why-the-app-is-slow) ·
  [the one run that failed](#find-the-one-run-that-failed) ·
  [a rare message](#find-a-rare-message-in-a-noisy-log) ·
  [a working and a failing run](#compare-a-working-run-against-a-failing-one) ·
  [a bug across two devices](#follow-one-bug-across-two-devices) ·
  [several logs on one timeline](#put-several-logs-on-one-timeline) ·
  [have you solved it before?](#check-whether-you-solved-this-before)
- **Record it:** [a phone bug in one file](#record-a-bug-on-a-phone-and-send-one-file) ·
  [without a cable](#capture-over-wi-fi) ·
  [a bug that happens once a day](#catch-a-bug-that-happens-once-a-day) ·
  [a log that is still being written](#watch-a-live-repro-while-it-happens) ·
  [a video made separately](#scrub-a-log-by-video-position) ·
  [a car or your own script](#record-a-dlt-target-or-your-own-script)
- **Write it up:** [a ticket timeline](#turn-a-noisy-2-gb-log-into-a-40-line-ticket-timeline) ·
  [a sequence diagram from a log](#draw-a-sequence-diagram-for-a-ticket) ·
  [a diagram from scratch](#draw-a-sequence-diagram-without-a-log) ·
  [the code behind a line](#jump-from-a-log-line-to-the-code-that-printed-it) ·
  [hide customer data](#hide-customer-data-in-a-note)
- **Set it up for you or your team:** [server and car logs](#read-a-server-or-car-log) ·
  [your own log format](#teach-indagium-your-own-log-format) ·
  [the same filters for everyone](#give-your-team-the-same-filters-and-setup)
- **Use AI:** [ask the assistant](#hand-the-investigation-to-the-ai-and-keep-the-receipts) ·
  [connect your own AI client](#let-your-own-ai-client-work-in-indagium)
- **Test with AI:** [a repeatable test](#turn-a-recording-into-a-repeatable-ai-test) ·
  [several phones at once](#run-one-test-on-several-phones) ·
  [an issue from a failed test](#turn-a-failed-test-into-an-issue)

### Find the cause

#### Triage a crash from a bug report in under a minute

▶ **Watch:** [opening the ZIP](#bug-report-archives), then [finding the crash](#2-quick-start).

1. Drop the `.zip` or `.7z` on the window. In the list, tick the logcat. If the archive also has a screen recording,
   choose it under **Attach a video**. Click **Open selected**.
2. Open the **Issues** panel. Indagium has already looked for crashes. Click the crash, and the log jumps to it.
3. Click the arrow of the red line to unfold the stack trace. Read the message of the exception, then find the first
   line that belongs to your app. If there are `Caused by` lines, the last one is usually the real cause.
4. Read what the app did just before. To see only this app, type one of its tags in the **Tags** search, point at
   the tag, click **pid** and choose **Add pid filter**. That shows every line of the app, whatever its tag.
5. Select the lines that explain the crash, right-click → **Add annotation**, and write one sentence.
6. Click **Copy** in the notes and paste into the ticket. The small arrow beside it has formats for Jira and Teams.

**No crash in the list?** It may be in another log of the archive, or Android had already overwritten that part of the
log. Open the other logcat entries, and look for an ANR too.

#### Read a crash from a release build

▶ **Watch:** [a release crash gets its real names back](#12-crashes-anrs-and-custom-issues).

A release build often has short names such as `c4.a.b` in its stack traces.

1. Get the `mapping.txt` of **exactly that build**. Gradle writes it to `app/build/outputs/mapping/<variant>/`.
2. Open the log and the **Issues** panel. Beside **Mapping**, click **Choose…** and pick the file.
3. Click **Retrace** beside the crash. The stack trace opens with the real class and method names.
4. Click **Copy** and paste it into a text note.

**Names are still short or make no sense?** The mapping is from another build. Click **Replace…** and pick the right one.

#### Find what blocked the app in an ANR

1. Drop the bug report ZIP on the window. Tick the logcat **and** the file from `data/anr`, then **Open selected**.
2. In the logcat, open the **Issues** panel and choose **ANRs**. Click the entry. The line names the reason, for example
   that input was not handled within 5 seconds.
3. Read the lines just before it. Android often logs `Long monitor contention` there, with the thread that held
   the lock and the method it was in.
4. In the traces file, press `⌘F` / `Ctrl+F` and find the thread `"main"`. If its state is `Blocked`, the next lines say
   which lock it waits for and which thread holds it (`held by thread 14`).
5. Find that thread (`tid=14`). Its stack shows what it was doing while the app stood still.
6. Select these lines in both logs and choose **Add annotation**. To keep them in one note, make it a
   [shared note](#shared-notes) first.

![An ANR in logcat: the line before it names the sync thread that held the cart lock for five seconds](../site/assets/media/posters/anr.webp)

**The main thread is not blocked?** Then it was busy. Its own stack in the traces file shows the work that took too long.
The website has a longer guide: [How to read an ANR](https://indagium.com/guides/read-android-anr/).

#### Find out why the app is slow

![Showing only the app's process, turning on Δt, finding a gap of 2.4 seconds and measuring from the line before it](images/slow.webp)

1. Show only your app: type one of its tags in the **Tags** search, point at the tag, click **pid**, then **Add pid filter**.
2. Turn on **Δt** in the log toolbar. Each row now shows the time since the row above it. Look for a large number;
   a second or more is orange.
3. Click the last line before the gap. **Δt** now counts from that line, so you can read how long each later step took.
4. Click **Unfiltered** to see the whole log as well as the filtered one. What did the system do during the gap? Typical
   signs are `Skipped … frames`, `Long monitor contention` and garbage collection.
5. Right-click a row → **Process › Show map** to see which threads worked during the gap and which one waited.
6. Select the lines around the gap and choose **Add annotation**. In the note, turn on **Δt** beside **Show**, so the
   times stay visible.

#### Find the one run that failed

▶ **Watch:** [forty uploads folded, and the failed one opened](#8-sequences).

For uploads, syncs or retries that repeat many times in one log.

1. Right-click the line that starts a run and choose **Sequence: Start**.
2. Right-click the line that ends it and choose **End**. Every run folds into one row.
3. Compare the rows. The failed run usually has more or fewer lines than the others, or takes longer.
4. Click its row to unfold it and read what is different.

**Do runs overlap?** Choose **Async start** in step 1. Indagium then follows each run on its own thread.

#### Find a rare message in a noisy log

▶ **Watch:** [hiding and keeping messages like one line](#message-rules).

1. Open **Log composition** in the filter panels. It groups messages that differ only in numbers and IDs, and counts
   them. On a large log the scan takes a moment.
2. Click **Hide** on the messages at the top that you do not need. Each click adds a rule under **Message rules**.
3. Type a word in the search field of the list, or go to its last pages, where the rare messages are.
4. Click **First** to jump to a message in the log, or **Show only** to see nothing else.
5. Hid too much? Delete the rule under **Message rules**, or click **Unfiltered** to see the whole log as well.

#### Compare a working run against a failing one

▶ **Watch:** [the same cart in both runs](#14-comparing-two-logs).

1. Record or collect both logs with the same steps, and open them as tabs.
2. Show the failing one, then click **Compare** (`⌘⇧D` / `Ctrl+Shift+D`). In the strip above the logs, choose the working
   one beside **B:**.
3. Set **Filters apply to** to **Both**, then filter by something that both runs contain, such as a tag. IDs usually
   differ between two runs.
4. **Link scroll** matches the time of day. For runs from different times, turn it off and scroll both logs to the
   same first step.
5. Read down until the runs differ. A line that is missing on one side, or comes in another order, is your lead.
6. Add the lines from both sides to a [shared note](#shared-notes).

#### Follow one bug across two devices

▶ **Watch:** [one note for the phone and the server](#shared-notes).

For a phone and a watch, or an app and its server.

1. Open both logs. If you want, put their tabs into one [tab group](#tabs-and-tab-groups).
2. In the notes, choose **New ▾ › New shared note…**, tick both tabs and click **Create shared note**.
3. Filter each log by something that both contain, such as an order or cart number.
4. Add the important lines from each log. They all go into the same note, each with the name of its file.
5. Compare the times. If the clocks of the two devices differ, find one event that both logged and write the
   difference into the note.
6. Read the note from top to bottom: it now tells the story across both devices. **Copy** it into the ticket.

#### Put several logs on one timeline

For the main log and the system log of one phone, or for logs of several services.

![Merging an app log and a system log: the Wi-Fi was lost just before the payment failed](images/merge.webp)

1. Open the logs as tabs.
2. Right-click one of the tabs → **Merge…**, tick the others, give the new tab a name and click **Merge**.
3. A new tab opens with all lines in order of time. Each line shows the file it came from. The original tabs stay.
4. Filter and annotate as usual.

Merging Android logs uses the time of day only. Logs from different days, or that pass midnight, can come out in the
wrong order. All files need the same kind of time, and DLT logs merge only with DLT logs.

#### Check whether you solved this before

▶ **Watch:** [searching earlier notes](#past-analyses-the-case-library).

1. Click **Search past analyses** in the toolbar. The first time, click **Index my notes**.
2. Type the symptom in your own words, or a tag and part of the message.
3. Click the best match and read its cause and fix. **Copy** takes the text with you.
4. **Reopen investigation** brings back the old log and its filter, so you can put it beside the new one. If the log has
   moved, click **Locate log…** first.
5. **Save** the notes of the new case too, with a clear **Issue description**. The search uses it, but it is never exported.

### Record it

#### Record a bug on a phone and send one file

▶ **Watch:** [a capture from start to snapshot](#start-and-investigate-live).

For testers and support: the person who gets the file sees what you saw.

1. On the phone, turn on **Developer options › USB debugging**. Connect the cable and allow debugging when the phone asks.
2. In Indagium, open a new tab (**+**). Choose the phone in the **Capture** tile. If `adb` is missing, **Install
   guidance** says how to get it.
3. The line above the button shows what will be recorded. **Change…** has video quality, sound and microphone.
4. Click **Start capture**. The log opens as a tab, with the phone's screen beside it.
5. Make the bug happen. Press **Mark issue** at the moment it goes wrong. **Screenshot** adds a picture.
6. Press **Stop**. In the notes, write what you did, what you expected and what happened.
7. Click **Save ZIP**. The file holds the log, the screen recording and your notes. **Open folder** shows the recording's files.
8. Send the ZIP. The receiver drops it on Indagium and clicks through log and video together. Without Indagium, they can
   unpack it and open the video and the log.

The log and the video can contain personal data. Look through them before you send them outside your team.

#### Capture over Wi-Fi

Needs Android 11 or later, and the phone and the computer in the same network.

1. On the phone, turn on **Developer options › Wireless debugging**.
2. In Indagium, open a new tab (**+**) and click **Pair over Wi-Fi…** in the **Capture** tile.
3. On the phone, open **Wireless debugging**, choose **Pair device with QR code** and scan the code on your computer.
4. The phone appears in the list. Choose it and click **Start capture**.

**The phone does not appear?** Guest and office networks often block this. Use **Use a code** with the address and the pairing code
that the phone shows, or connect the cable.

#### Catch a bug that happens once a day

1. Decide how long you can record. A recording stops at 10 GiB, which is about 8 hours of video in the **Balanced** quality.
   Raise **Session limit** under **Settings › Limits & snapshots**, or choose the **Compact** quality,
   which lasts about three times as long.
2. Connect the phone to power, keep the computer awake, and click **Start capture**.
3. When the bug happens, press **Mark issue**. Then choose **Save snapshot ▾ › Last N minutes** and **Save ZIP**. You have
   the evidence, and the recording goes on.
4. If the phone restarts or the connection drops, leave the capture alone. It waits and continues.
5. In the morning, use the markers in the notes to go to each moment.

**The computer or Indagium stopped in the night?** Open a new tab (**+**). The recording is in the **Capture** tile under
**Unfinished sessions**, where you can **Open** it or **Save ZIP**.

#### Watch a live repro while it happens

For a log file that another program is still writing. To record a phone directly, use
[Record a bug on a phone](#record-a-bug-on-a-phone-and-send-one-file).

1. Open the log file.
2. Right-click the tab → **Start Live Watching**.
3. Build your filter *before* you reproduce. New lines arrive already filtered.
4. Reproduce the bug and annotate as it appears.
5. Right-click the tab → **Stop Live Watching** when you have what you need.

This works for files on your disk, not for a log inside a ZIP or a merged tab.

#### Scrub a log by video position

▶ **Watch:** [the log moves the video](#20-video-sync).

For a log and a screen recording that were made separately.

1. Drop the log and the video on the window together. If the log is already open, drop only the video.
2. In the **Video** tile, play to a moment that you can also find in the log, such as a tap that opens a screen. Pause.
3. Right-click the log row of that moment → **Video › Link to \<time\>**. Log and video now belong together.
4. Double-click any row, and the video jumps to it.
5. For the other direction, click **Logs** to jump to the line of the current picture. Or turn on **Follow** and press
   play: the log moves along with the video.
6. Click **Add frame to notes** to keep a picture.

**Slightly off?** Pause the video exactly at the event and link the row again.

#### Record a DLT target or your own script

1. Open a new tab (**+**). In the **Capture** tile, open the **Capture source** list.
2. For a car, choose **DLT**, enter **Host** and **TCP port**, and click **Start capture**. **Save connection** keeps the address.
3. For anything else, choose **Add configuration…**. Give it a name, pick your script and the log profile that fits its output,
   and click **Save configuration**. The **Capture scripts guide** has examples to copy.
4. If you want a video too, add a video script under **Video capture**.
5. Press **Mark issue** when something happens, **Stop** at the end, then **Save ZIP**.

Details are in [DLT and script captures](#dlt-and-script-captures).

### Write it up

#### Turn a noisy 2 GB log into a 40-line ticket timeline

▶ **Watch:** [cutting the log down](#message-rules), then [the finished note](#getting-it-out).

1. Open the file. If Indagium offers to split it, accept, unless you need the whole file at once.
2. Under **Log level**, turn off **V** and **D**.
3. In the **Tags** search, add the two or three tags that matter.
4. Right-click the noisiest line that is left → **Hide messages like this**. Repeat until you can read the log.
5. Turn on **Δt** and look for gaps. A stall shows up as a large number.
6. Select each group of lines that matters → **Add annotation**, with one sentence each.
7. Put the conclusion into **Prefix**, at the top of the note, and what happens next into **Next steps**.
8. Click **Preview** to read it as your team will, then **Copy** for the ticket and **Save** for later.
9. Will you need this filter again? Click **Save current filter…** under **Saved filters**.

#### Draw a sequence diagram for a ticket

▶ **Watch:** [from five rows to a diagram](#sequence-diagram-workspaces).

1. Filter until only the lines of the event are left. Five to twenty lines make a readable diagram.
2. Select them, right-click → **Sequence diagram…**. The diagram opens in its own tab.
3. If some messages have no target, click **Fix these**. For each one, choose the lifeline that received it and
   **Set target & next**, or choose **Make it a self-call**, **Mark as lost** or **Skip**.
4. In **Lifelines**, rename the tags to names that your readers know, and merge tags that belong to one part.
5. Hide the messages that do not help the story. Drag a message if the order is wrong.
6. Click **Attach snapshot** to put the diagram into the notes, or **Copy ▾ › PNG image** for a chat.

You find the diagram again in the **Diagrams** tile of a new tab. More is in
[Sequence-diagram workspaces](#sequence-diagram-workspaces).

#### Draw a sequence diagram without a log

For a design, a protocol or documentation. Open a new tab (**+**) and click **+ New diagram** in the **Diagrams** tile. An empty
diagram opens. Draw it by hand, write it as text, or switch between the two at any time: both change the same diagram.

![Typing a diagram as text while the picture follows, then dragging a participant in the picture, which changes the text too](images/diagram-draw.webp)

**By hand:**

1. In the **Lifelines** tile, click **+ lifeline** for each part, such as *User*, *App* and *Server*. Drag them into order.
2. In the **Messages** tile, click **+ message**, then **Custom message…**. Choose **From**, **To** and the **Kind**, for
   example **call**, **return** or **async**. Type the text and click **Add message**.
3. Drag messages to change their order, in the list or in the picture.
4. For a loop or an alternative, select several messages, right-click → **Group as** and choose its kind, such as **loop** or
   **alt**. The right-click menu also adds notes, delays and activation bars.

**As text:**

1. Click **Edit** in the diagram's toolbar. In the **Layout** menu, **Editor + diagram** gives the text and the picture the whole window.
2. Choose **PlantUML** or **Mermaid**, then type, or paste a diagram that you already have. For example, in PlantUML:

   ```text
   @startuml
   actor User
   participant App
   participant Server
   User -> App: tap Pay
   App -> Server: POST /pay
   alt card accepted
     Server --> App: 200 OK
   else card declined
     Server --> App: 402
   end
   @enduml
   ```

3. New to the syntax? **+ Participant**, **+ Actor**, **+ Message ▾**, **+ Note**, **+ Block ▾** and **+ Activation ▾** write the
   lines for you.
4. The picture follows while you type. If it stops changing, a line has a mistake: the editor names the line and the problem.
5. There is nothing to save: the diagram keeps every valid change. Only when **Live preview** is off, in the editor's
   **Settings ▾** menu, do you click **Apply** yourself.

**To use the result:** click the pencil beside the title to give it a name. Then choose **Copy ▾** for a PNG image, the PlantUML source or the
Mermaid source, or **Download PNG** for a file. The diagram stays in the **Diagrams** tile under **No ticket**.

**Attach snapshot** needs a log, so it is off here. For a hand-drawn diagram that belongs in a log's notes, open that log and choose
**+ diagram › Empty diagram** in its **Diagram library** panel.

#### Jump from a log line to the code that printed it

▶ **Watch:** [from an error to its method](#16-show-in-code).

1. Open **Settings › Source code**, click **Register source code** and choose your project's folder. Wait until it is indexed.
2. Right-click a log row → **Show code** to read the method, or **Open file** to go there in your editor.
3. **No match?** If your project logs through a class of its own, click **Add configuration**, describe that method under
   **Wrapper rules**, assign it to the folder and click **Reindex**.

Use the code of the version that wrote the log. Otherwise the lines can be shifted.

#### Hide customer data in a note

1. Open **Settings › Copy & export** and turn on **Mask words when copying a note**.
2. Click **Add pair**. Enter the word to hide and its replacement, for example a host name and `HOST-1`. It matches whole
   words, with the same capital letters.
3. **Copy** the note and read the pasted text before you send it.

This changes copied notes only. Files from **Save**, **Export** and **Save ZIP** keep the original log lines.

### Set it up for you or your team

#### Read a server or car log

1. Drop the file on the window. Indagium recognises JSON Lines, syslog, Kubernetes, web server logs, DLT and
   [more](#log-formats). If a file fits several formats, a strip above the log asks which one to use.
2. Check the columns. If they are wrong, right-click the tab → **Format details**, choose another profile and click
   **Reparse as new tab**.
3. Filter by one request, order or session ID. That works in every format.
4. Click a row to read its fields in **Message details**. Right-click a field to add it to the notes.
5. For a car log, filter by the ECU, application or context.

| One order in a JSON Lines log | Missed heartbeats in a DLT log |
|---|---|
| ![A JSON Lines log filtered to one order](../site/assets/media/posters/json.webp) | ![A DLT log filtered to three missed heartbeats](../site/assets/media/posters/dlt.webp) |

#### Teach Indagium your own log format

![A CSV file shown as plain text gets a profile and opens again with real columns](images/format-csv.webp)

1. Open the file. If Indagium does not know the format, each line shows as plain text.
2. Open **Settings › Log formats** and click **New profile**.
   - **A table (CSV or TSV):** click **Set up CSV / TSV** and scroll down to the part with that name. Choose **Current tab**,
     then **Read columns**. **Use suggested mappings** fits when the columns have names such as `time`, `level` and `message`;
     otherwise say what each column is. Check it with **Preview mapping**.
   - **Text lines:** paste one typical line. Mark its parts as time, level, tag and message,
     and click **Use these columns**. Check it with **Preview current tab**.
3. Give it a name and click **Save profile**.
4. Go back to the log, right-click its tab → **Format details**, choose your profile and click **Reparse as new tab**.
5. To use it for every such file, enter the extension and turn on **Always open these extensions with this format**.
6. To share it, open the **⋯** menu beside **New profile** and choose **Export current…**.

#### Give your team the same filters and setup

1. **Filters.** Under **Saved filters**, click **Save current filter…**. Then click **Export**, tick the filters and save the `.json` file.
2. Your colleague drops the file on the filter panels. A window shows each filter before it is imported.
3. **Layout and look.** In **Settings › General**, open the **⋯** menu of the workspace profile, choose **Save current setup as profile…**,
   then **Export current setup…**. Your colleague uses **Import profile…** in the same menu.
4. **Only the arrangement of the panels.** Use **Layout › Saved layouts**, which has its own **Export…** and **Import…**.

### Use AI

#### Hand the investigation to the AI and keep the receipts

▶ **Watch:** [a question and its answer](#staying-in-control).

1. The first time, open **Settings › Providers** and click **Add profile**. Choose a local model, an API provider, or your Codex or
   Claude Code account. Click **Test connection** (or **Check local CLI**), then **Save profile**.
2. Write what went wrong into the **Issue description** at the top of the notes.
3. Right-click the failing line → **Ask AI**. The assistant opens with that line attached.
4. Open **Commands** and choose **Find root cause**, or type your own question and click **Send**.
5. Watch the **Investigation** section. If the assistant wants to open, save or export something, it asks you to
   **Allow** or **Deny**.
6. Click the evidence cards and check that the log lines really say what the answer claims.
7. Ask it to write the findings into your notes, correct them, then **Save**.

A provider outside your computer receives log text. Indagium blocks it until you confirm that in its profile.

#### Let your own AI client work in Indagium

For Claude Code, Codex, LM Studio and other clients that support MCP.

1. Open **Settings › Integrations** and turn on **MCP control server**.
2. Click **Copy config for Claude Code** or **Copy config for Codex**. For other clients, use **Connection info…**.
3. Paste it into the client as that window describes, and restart the client if it asks.
4. Open a log in Indagium, then ask your client: "Find out why the payment crashed in the open log."
5. Turn the server off when you no longer need it. **Regenerate token** in **Connection info…** locks out all earlier clients.

More is in the [MCP guide](mcp/README.md).

### Test with AI

#### Turn a recording into a repeatable AI test

▶ **Watch:** [recording the steps](#readable-steps-from-a-recording), then [the agent at work](#running).

You need an AI provider (step 1 of [the assistant recipe](#hand-the-investigation-to-the-ai-and-keep-the-receipts)) and a
connected phone or emulator.

1. Open a new tab (**+**) and click **Open Tests →**. Create a suite, enter your app's package under **Target package**, and add
   a case. In **Goal**, write what the case should prove.
2. Click **Record from device…**, choose the phone and click **Start recording**.
3. Do the steps on the phone, without hurry. Click **Stop & review**.
4. **Remove** what does not belong to the test. Under **Rewrite with AI**, click **Rewrite** to turn taps into readable steps.
5. Read every step. Its expected result must be true on every run, so "the cart shows 1 item" is good, and "the first
   product is Tide mug" is not.
6. Click **Apply to original case**, then **▶ Run case**.
7. Under **Where**, choose the AI profile and the phone. Under **Judge**, choose **Every step**. Click **Start**.
8. Read the report. A failed step shows the screenshot, the log lines and the judge's reason.
9. Run the case again after the fix, and before each release.

#### Run one test on several phones

1. Connect the phones. All of them must appear in the **Capture** tile of a new tab.
2. Open the suite and click **▶ Run suite**.
3. Under **Where**, click **+ Add lane** for each phone, and choose what drives it and which phone it uses. Up to four phones run at
   the same time.
4. Under **Judge**, choose **Every step**, then click **Start**.
5. In the report, each phone has its own column. The **Disagreements** filter shows the steps where the results differ.
6. Later, **Compare with…** in the report's **⋯** menu shows what changed since an earlier run.

The same works for two AI models on one phone. They then run one after the other.

#### Turn a failed test into an issue

![A failed step of a test report becomes an issue: the text and the evidence are already filled in](images/test-issue.webp)

*The phone is a drawn stand-in; the agent and the judge are scripted.*

1. Open the run and select the failed step.
2. First check who is wrong. If the judge says that the step is badly worded, use **Apply fix…**. If the agent made a mistake, use
   **Mark as agent error…**.
3. If the app is wrong, click **Create issue…**. The title, the steps, the expected and the actual result are already filled in.
4. Correct the text and tick the evidence to send. The capture archive holds the whole log and video.
5. Choose where it goes under **Send to**: **Local** (it stays in Indagium), **Notes**, **Markdown** (the clipboard), or
   [your tracker](#filing-issues-in-your-tracker).
6. Tick **Link to case and re-check on next run**. The next run marks the issue as still failing or passing now.

---

## 29. Device capture

Device capture records live Android logcat and screen video in the same session. Use it when you can
reproduce the problem on a connected device; for a log and recording that already exist separately,
use [manual video sync](#20-video-sync). For the website walkthrough, see
[Capture Android Logcat and Screen Video Together](https://indagium.com/android-logcat-capture/).

### Before you start

Install Android **platform-tools** so `adb` is available on the computer. Indagium does not bundle
host adb. Connect the phone by USB and accept Android's debugging authorization prompt. For wireless
logcat capture, turn on **Wireless debugging** in Developer options (Android 11 or later), then use
**Pair over Wi-Fi…** in the **Capture** tile: scan its QR code or enter the pairing code and address shown by Android
([step by step](#capture-over-wi-fi)).
The phone and computer must be able to reach one another on the local network; some guest Wi-Fi or
access-point isolation settings block discovery. If the device was paired but does not connect, use
the displayed address or connect it over USB.

<details>
<summary><b>When the in-app mirror is not available</b></summary>

The default embedded mirror and recorder use Indagium's bundled device-side scrcpy server over adb.
Installing the host `scrcpy` app is only necessary for its separate external mirror window. On older
Linux systems where the bundled FFmpeg native libraries cannot load (glibc older than 2.35), video
recording and the in-app mirror are unavailable. If the in-app mirror was selected, Indagium uses the
external host `scrcpy` window when it is installed; otherwise the capture continues without a device
display. Log capture remains available, and the Capture screen reports active capabilities.

</details>

### Start and investigate live

![Starting a capture, watching the phone beside its live log, and saving a snapshot](images/capture.webp)

*The phone here is a drawn stand-in.*

1. Open a new tab (**+**) and choose your device in the **Capture** tile. It shows the connection status and
   helps with the setup.
2. Start capture. A normal log tab opens and new logcat rows stream into the viewer while the device
   screen appears in the capture card when embedded mirroring is enabled.
3. Use the same filters, Find, highlighters, folding, selection, Notes and AI investigation tools as
   with a saved log. Mark an issue when it happens; Indagium records a bounded log window and, when
   supported, a screenshot. Add explanatory text in Notes. You can also save a screenshot directly to
   Notes.
4. Use **Save snapshot** to export evidence so far without ending capture. Choose all history, the
   last N minutes, rows since the last successful save, or the range between the first and last
   selected capture rows. The selected rows must belong to the live capture. Video is optional.
5. Reopen the exported ZIP. Indagium verifies the archive, opens the included log and automatically
   attaches its video using the saved timing anchor. The log and screen video are ready to investigate
   together.

**Defaults.** Video uses the **Balanced** preset: 1280 pixels on the longer side, 30 frames per second and 3 Mbps. Sound from the phone (Android 11 or later)
and from your microphone is off until you turn it on. Recording stops at 10 GiB, or when only 1 GiB of disk space is
left. Only one capture of your own can run at a time. All of this is in Settings › Capture & video.

**Flatpak.** The Flatpak version runs the `adb` of your computer through `flatpak-spawn --host`.

### Reboots and temporary disconnects

If the phone restarts or the connection drops, leave the capture running. It shows **Waiting for device** and goes on by
itself when the same phone is back. **Device events** in the capture bar lists each interruption.

<details>
<summary><b>How recovery works</b></summary>

Capture remains active when the original device becomes unavailable. The capture strip shows
**Waiting for device**, and Indagium retries logcat and screen recording until the device returns or
you press Stop. Disk limits and storage failures still end capture. Recovery follows the selected
ADB serial. If wireless debugging returns under a different serial or address, restore the original
connection or start a new capture for that address. Capture keeps waiting rather than guessing a
replacement from its model or name. Existing session metadata does not carry a verified hardware
identity for automatically following changed endpoints.

At the bottom of Settings → Capture & video, **Device availability** offers **Write device availability
markers to the log** and **Show unavailable device periods in playback and exported video**, both
enabled by default for new captures. The marker wording is fixed. Transition rows describe the loss and return
without adding a row for every retry. Playback and exported video retain the full offline duration
with a **Device unavailable** card. Disabling either presentation option does not discard the timing
metadata. A reboot is confirmed only when boot identity is available before and after the outage.

You can seek into an unavailable period before saving a snapshot. The playhead stays at the
selected time and the card remains visible until playback reaches reconnection. Static periods
between recorded video frames retain the preceding image instead of jumping ahead.

</details>

<details>
<summary><b>Find a restart in the log</b></summary>

After a disconnect, **Device events** in the capture bar shows the recorded events. Open it to see
each interval's elapsed time, downtime, and reboot evidence, or select its matching log transition.
**Issues → Device events** in the existing category dropdown provides the same evidence when
reviewing a saved archive. Device events appear only in that category, with a short tip identifying
them as events detected by Indagium during capture. **All** and the Android issue categories do not
include device-event rows. Selecting an event preserves your
filters and does not automatically open the Unfiltered panel; if a filter hides the marker, the
event explains how to find it. To search manually, use
the tag **IndagiumCapture** and the message **reboot=true** for confirmed reboots; **Device
unavailable** and **Device reconnected** locate the other transitions. If log markers were disabled,
the event list still retains timing and reboot evidence, but a marker-row jump is unavailable.

</details>

<details>
<summary><b>Logging settings after a restart, and AI tests</b></summary>

Reconnection continues the same capture with the recording options chosen when it started.
At Start, Indagium reads the device's actual logging buffer sizes, global log level, and per-tag
overrides. It restores the saved values after a verified reboot or emulator restart when Android
permits the changes. Log capture resumes immediately; settings restoration waits for Android boot
completion and verifies the values through a bounded settling period, including the emulator’s own
boot-time buffer reset. Successful logging changes made through Indagium during the capture update
the values to restore. An ordinary connection loss does not overwrite device logging settings.
If the startup values cannot be read or a restore is denied, capture continues and reports the
problem in diagnostics; Indagium does not automatically restart ADB as root. **Refresh** in the
Device logging panel reads back the device's current values. The panel also refreshes after
restoration completes. **Unknown** means a value could not be read; **Default (device)** means
Android confirmed that no global log level is set.

When **Include earlier device logs** is enabled, recovery avoids appending replayed buffer rows
again. A confirmed new boot starts a new device-log cursor so genuine early-boot messages remain
available, even when their text also appeared before the reboot.

For AI tests, call `wait_for_device_ready` after an expected reboot. It waits for authorized ADB,
a responsive shell, and completed Android boot. Its default allowance is two minutes, with a maximum
of ten minutes, but the current step's timeout and cancellation still apply. Configure reboot steps
with enough time for the device to restart. The lane's capture continues recovering while it waits.

</details>

### Cut snapshots after Stop or reopening

You can still cut out a part later. On a stopped capture, use **Save snapshot ▾**. In a reopened ZIP or `.ind`, choose
**Export ▾ › Export capture range…** above the log. The original file never changes.

<details>
<summary><b>Ranges, saving in the background and Since last save</b></summary>

Use **Save snapshot** on a stopped capture to export the same range types as during recording.
A reopened capture directory, ZIP, or Compact `.ind` (or a legacy `.ind.zip` from an earlier build) opens for analysis without recording controls; to cut a new
archive from it, choose **Export → Export capture range…** above the log. Relative ranges use the
current video playhead; when there is no playhead, they use session end. **Around playhead** starts
with five minutes before and five minutes
after. You can also export from session start through the playhead plus an offset, or enter exact
start/end times. Ranges are bounded by the capture duration.

Closing the export popup with its close button, Escape, or a click outside it leaves an active
export running. Progress moves to the capture or archive status area, and the editor can be reopened.
Only **Cancel export** cancels the export. **Save + open** still opens the completed archive if you close
the popup while it is saving. Cutting a range never rewrites the source archive.

**Since last save** starts at the previous successful export's endpoint. On a stopped capture,
its end follows the video playhead, so move the playhead beyond that saved endpoint to select new
content. The popup explains when the playhead is too early or there is nothing new to save. An
included video tail can still be saved when its earlier export lagged the logs; log and video save
boundaries are tracked separately. To cut an earlier part again, choose **Around playhead** or
**Start and end**. Reopening a ZIP stores later save boundaries locally; the original ZIP is not
rewritten. Cancelled or failed exports do not advance the boundary, and exporting an earlier
interval never moves it backward.

</details>

### Extract an opened archive

To get the contents of a `.zip` or `.ind` out as plain files, choose **Export → Export capture range…** and pick an option under
**Extract from this archive**: **All files** (the whole archive as a folder that Indagium can open again), **Log only** (a
`.log` text file) or **Video only** (the video, as stored; disabled when the archive has none). Extract always copies the whole
archive, so the range controls are off. The name defaults to the archive's file name. An existing file is replaced only after you
confirm; an existing folder is never replaced, so choose another name. The notes in the folder are the archive's own, not edits
made in your tab; use **Save ZIP** to share edited notes. A `.ind` stores its video as AV1, which plays in VLC and browsers but
may not in QuickTime.

### What is saved

**Save ZIP** writes one file with the log, the video, your notes, markers and screenshots, and everything needed to play log
and video together. Other tools can open it too. **Save Compact** writes a smaller `.ind` file that only Indagium opens.

<details>
<summary><b>What is inside the ZIP</b></summary>

The portable capture ZIP uses archive version 5: `capture.indagium.json`,
`logcat.log`, optional `screen.mp4` (or `screen.mkv` when needed to preserve audio), and optional
marker/note data and screenshots, plus a small `captured_with_indagium.txt` file. The descriptor
contains checksums, capture/timing metadata, and availability intervals. `timeline/sync.json`
stores one synchronization anchor per continuous clock segment. A row's timestamp and its segment's
anchor determine its position; the archive does not store a JSON timing record for every row.
`mapping/blocks.jsonl` provides small checkpoints for locating ranges in the log. New retained
sessions use the same small timing/index files alongside their raw log, video, and session metadata.

</details>

Recordings saved by Indagium 1.8.12 or earlier (archive versions 1–4) can no longer be opened as captures. To convert one,
open it in Indagium 1.10.1 and save it again. Indagium tells you this when you open such a file, then opens it as an
ordinary ZIP so you can still read the log; a tab you already had keeps its log and notes. Recording sessions those
releases left in the capture folder are no longer listed, and Indagium never changes or deletes their files.
This format applies to both ZIP and Compact exports.

<details>
<summary><b>When the times in a log are not reliable</b></summary>

When reliable timing is unavailable, the log remains available for analysis and explicit row
selection. A time-range export includes overlapping capture-time blocks and reports that boundary
logs may extend beyond the requested range. The requested video interval stays unchanged, and
uncertain rows do not receive a guessed video position. **Since last save** tracks saved byte/row
boundaries so uncertain timing does not cause rows to repeat or disappear.

</details>

<details>
<summary><b>Indagium Compact (.ind) in detail, experimental</b></summary>

In the snapshot popup, choose **Indagium Compact
(.ind) · zstd log + AV1** instead of the default **ZIP**. Stopped captures and retained sessions
also offer **Save Compact** beside **Save ZIP**. Compact uses the same version-5 ZIP structure but
is an Indagium format, so the file is named `<name>.ind` (a `.zip` name would suggest that ordinary
unzip tools can open it). Use the ZIP export when you need a file for other tools. Logs, notes, markers, screenshots, and synchronization data
remain part of the archive. This export option is separate from the **Compact** recording-quality
preset below.

Compact makes the archive smaller in two ways. The log is compressed with zstd, which is typically
about three times smaller than the ordinary ZIP compression on logcat text. The video is converted to
AV1 only when that makes it smaller. Video compression is lossy and conversion takes longer, but
dimensions and frame timing are preserved and audio is copied. The status line shows the encoding
percentage while it runs. Video is optional; you can also save a Compact archive without it.

If AV1 would not make the video smaller, or the AV1 encoder is unavailable in this build, Indagium
keeps the original video and the completed export says so. Video that is already AV1 is copied
without another lossy conversion. If the zstd library cannot be loaded on your system, the log is
stored with ordinary ZIP compression instead and the result message says so. Cancel or failure
removes temporary export files without advancing the save boundary. Conversion and the compressed log
need additional free disk space and never rewrite the recording or source archive.

Open `.ind` through the normal Open action, drag-and-drop, Recent files, or **Save + open**.
Once Indagium is installed, double-clicking an `.ind` file opens it in Indagium (Open With on Linux).
On macOS, launch the installed app once so Launch Services learns the file type; on Windows, the
system may ask once which app to use if another program already claims `.ind`; on Linux, an AppImage
needs desktop integration (for example AppImageLauncher) before the file manager offers it.
Compact files named `.ind.zip` by an earlier build still open. Because the log uses zstd, standard
unzip tools (macOS Archive Utility, Windows Explorer, and `unzip`) cannot extract it, and the AV1
video does not play in standard players; open the archive in Indagium, or use a zstd-aware tool such
as 7-Zip-zstd. Issue trackers such as GitHub do not accept `.ind` attachments: use the ZIP export, or
zip the `.ind` file first. Cutting a new archive from an imported Compact capture that has
audio can start up to about ten seconds before the requested start. Indagium uses bundled software
AV1 encoding and decoding; a GPU with AV1 hardware support is not required. Conversion speed depends
on the CPU and recording content. It was checked on macOS; Windows and Linux
have not been checked.

</details>

<details>
<summary><b>Earlier logs, sound and microphone</b></summary>

By default video recording is on and the log stream begins at capture start, so earlier Android
ring-buffer messages are excluded. **Include earlier device logs** opts into those buffered messages.
Device audio and computer microphone are separate options and both are off by default. **Capture
audio** requires Android 11+ and records supported device playback; apps can block it. During audio
capture the phone speaker is muted by default. The optional **Keep sound on the device** setting
requests speaker playback as well and requires Android 13+; if a device cannot honor it, Indagium
reports that limitation. Audio is exported in MKV. Playing captured audio through the embedded mirror
on the computer is separate and starts muted; it can be enabled from the live mirror's speaker
control. The microphone records the computer's selected input, not device audio.

</details>

**Video quality** picks a preset for the screen recording; new captures use **Balanced**. The size
limit applies to the longest side of the screen, so 1280 px on a portrait phone is roughly 590 x 1280.

| Preset | Longest side / fps / bitrate | Typical size | 30 min |
|---|---|---|---|
| Compact | 1080 px / 15 fps / 1 Mbps | about 4 MB/min | about 110 MB |
| Balanced | 1280 px / 30 fps / 3 Mbps | about 11 MB/min | about 340 MB |
| Detailed | 1600 px / 30 fps / 6 Mbps | about 23 MB/min | about 680 MB |
| Smooth | 1920 px / 60 fps / 12 Mbps | about 45 MB/min | about 1.4 GB |

These are estimates: the real size depends on screen activity (a static screen records smaller, a
scrolling or video-heavy one approaches the bitrate ceiling of twice the typical figure), and audio
adds about 1 MB/min. Settings shows **Custom** when the Max size, Max FPS and Bitrate fields under
Settings → Capture & video → Limits and snapshots match no preset; a value saved before presets existed stays as it was.

<details>
<summary><b>H.265 and AV1 recording (experimental)</b></summary>

**Recording codec (experimental).** H.264 remains the default. H.265 and AV1 request encoding on
the Android device while recording, so a supported device can produce compact video before export.
The capture launcher checks the selected device's encoders using Indagium's bundled scrcpy server
and distinguishes hardware, software, and unconfirmed acceleration. These advanced choices require
an explicitly reported hardware encoder. A software-only or unavailable encoder uses H.264 with an
explanation; advertising a codec does not prove it can start at the selected resolution and frame rate.
If advanced encoding fails to start, Indagium falls back to H.264 rather than reducing the requested
resolution. Capability checks run again for a new recording and do not change an active capture.

The codec choice retains the configured size, FPS limit, and bitrate. A different codec at the same
bitrate does not guarantee a smaller recording; actual size depends on device encoder behavior and
screen activity. Lowering bitrate can reduce size, with a readability tradeoff. Direct AV1 avoids
desktop AV1 conversion for exports whose selected clip remains AV1; exact-start cuts or generated
device-unavailable cards may still require conversion. The embedded preview uses bundled software
decoding for these advanced codecs, which may increase computer CPU use. Validation is currently
limited to macOS and an Android emulator; physical hardware encoders need device-specific testing.

</details>

<details>
<summary><b>Stop, snapshots, limits and crashed sessions</b></summary>

A snapshot does not stop or restart the capture. **Stop** ends the current recording and finalizes the
retained session. **Save ZIP** exports a portable archive from a stopped or recovered session. A
snapshot or archive can cover less video than log time when recording began late, stalled, or has not
yet flushed a readable keyframe. The saved metadata describes actual coverage, and the viewer may
show that recording begins later than the log. Capture starts with an estimated log/video offset. After reopening the archive, play the video to a
known moment, then right-click the corresponding log row and choose **Video › Link to \<time\>** to set
or correct the synchronization anchor (see [§20](#20-video-sync)).

Settings changed under Capture & video configure the next recording: video, buffers, device audio, microphone,
encoding limits and saved-video format are read when a capture starts. They persist as
you edit them, but changing them does not reconfigure an active recorder. Use the running mirror's
display interaction and playback controls while the session is live.

The storage guard stops capture before disk use exceeds its configured limit or reserved free space.
Capture sessions, live snapshots, and Save ZIP exports can each use their own folder in Settings →
Storage & files. Live capture itself is not resumed after restart. If Indagium closes unexpectedly,
the New capture launcher lists the interrupted session so you can recover or export its files. A
stopped capture tab remains a normal tab and can be restored from its descriptor.

</details>

### DLT and script captures

Besides an Android device, the **New capture** launcher can record a **DLT** daemon over TCP or the output of a **script** you
write. They open as a normal log tab that fills while the capture runs, and they have no device: no screenshot, no mirror, no
device logging settings. Only one capture (of any kind) runs at a time.

**Capture scripts guide.** The app has its own guide for writing these scripts: choose **Capture scripts guide** in the launcher, or
the **How to write a … script…** link next to a log, video or control script (and in its Add or Edit dialog). Its pages are the
reference for log, video and control scripts: how Indagium runs a script, what each kind must print or write, and examples you can copy
or save as a file (**Copy**, **Save as…**), with a Troubleshooting page. This section does not repeat them.

**Choose the source.** In the launcher, open the **Capture source** list. It holds **Logcat**, **DLT** and one entry for every script
configuration you added.

- **DLT.** Enter the daemon's **Host** and **TCP port**, then **Start capture**. With several devices, **Save connection** adds each host and
  port to the **Saved target** list, where you pick the one to connect to. **Edit…** names, changes or deletes the target you picked.
  Saved targets are also offered as test-run lanes. Indagium connects to a DLT v1 daemon, shows the frames live and saves them as a `.dlt` file. The time of each frame is the moment Indagium received it.
- **A script.** Choose **Add configuration…**. Give it a **Configuration name**, pick the **Capture script** (a `.sh`, `.py` or `.ps1`
  file, or any executable; for another runtime enter its executable in **Interpreter (optional)**), pick a **Log profile**, and
  add **Script parameters** if the script takes any. Each parameter with a value is passed as `--name=value`; an empty optional one is
  left out, and a parameter marked required must have a value before Start. The script must write the log to stdout and its
  diagnostics to stderr, and flush stdout so rows appear live. Keep the script running for the whole capture.
  When it exits, Indagium stops the capture and cleans up its helpers even if they still have stdout open.
  With a text profile (Android logcat, plain text, regex, CSV, JSON Lines,
  syslog, logfmt and so on) the rows appear while the script runs. With a **DLT** or **JSON metadata** profile the rows load when the
  capture ends. A **Target reset script (optional)** adds a **Reset target…** button to the launcher and to the running capture; for
  DLT, **Configure reset…** does the same and its script receives `--host` and `--port`.
<details>
<summary><b>Add a video script</b></summary>

- **A video script (optional).** Under **Video capture**, choose **Add video configuration…** to record a screen or camera beside the
  log. Indagium starts the script with `--output=<file>` (the recording path; do not name your own parameter `output`) and the
  file is saved next to the log. Choose the **Video format** (MKV or MP4). On Stop Indagium writes the **Stop input** line (default `q`,
  which FFmpeg understands) to the script and closes its input. Leave Stop input empty if your script stops when its input closes.
  On Windows, the script and all processes it started must exit within the 5-second Stop window for Indagium to confirm and attach
  the video. If Stop times out, Indagium terminates the remaining capture processes and leaves any partial video in the capture folder.
  Start shared helpers such as the adb server before launching the capture so they can keep running. On macOS and Linux, Indagium
  cleans up the script's process group when the recording finishes or reaches a storage limit. A process that starts a separate session
  with `setsid` can be found while it writes the video file. For an accurate sync, let the
  script write the UTC Unix time in milliseconds of its first frame to the file named by the environment variable
  `INDAGIUM_VIDEO_START_TIME_FILE`. Without it, Indagium uses the moment the script was launched. While the capture runs, the
  Video tile shows a live picture of an **MKV** recording, usually less than a second behind it; for that, flush the file often (with FFmpeg:
  `-flush_packets 1 -cluster_time_limit 200`). On Stop the tile switches to the normal player. An MP4 recording has no live picture.
  If the preview stops while recording continues, the last frame stays visible. You and the AI can no longer tap or swipe on it.
  The AI can still use screenshots if your control script provides them.

</details>

<details>
<summary><b>Where the recordings are kept</b></summary>

The recordings are kept in the **Capture folder** (Settings → Storage & files), in `dlt` and `scripts` folders, together with a small
`.capture.json` file that describes the recording and, for text output, a `.line-timing` file with the arrival time of each line. The
**Recording limits** (Settings → Capture & video → Limits and snapshots) stop a capture that reaches the session size limit or the free-space reserve.
Nothing in these files, or in the archives saved from them, contains your script's path, its interpreter, its parameters or its environment.

</details>

<details>
<summary><b>While it records</b></summary>

The strip above the log looks like the Logcat capture strip. On the left it shows the source (**DLT** with its
`host:port`, or your configuration's name with **Script**), a timer while it records, the size of the recording and its video against the session
limit, a **Video REC** / **Video failed** / **Video saved** label when a video script is used, and the **↓ Filtered** / **↓ Unfiltered** follow
badges. A line under it appears only when the capture has something to tell you (an error, a limit, a reset). The buttons are:

- **Mark issue** adds a marker Note with the log rows received just before and just after the click, like a Logcat capture, and an Undo
  for a short time. The rows are found by when they arrived. There is no screenshot. For a script with a DLT or JSON metadata profile the
  rows are not in the tab yet, so the Note has no log rows until the capture ends.
- **Save snapshot ▾** opens **Capture snapshot** with the same **Range** choices as for a Logcat capture: **All**, **Last N minutes**,
  **Since last save**, **Current selection**, and, for a recording with a video (after Stop, with the video open), **Around playhead**, **Start to playhead + offset** and **Start and end**.
  Choose **ZIP** or **Indagium Compact (.ind)**, whether to **Include video** (a recording without video shows no video choices), and **Save ZIP** (or **Save Compact**) or **Save + open**. A snapshot
  never splits a log record: a stack trace or other multi-line record is kept whole, and a CSV header line is repeated in every cut.
  The archive reopens as a normal log tab with its log format profile, video and notes.
- **Stop** ends the capture and keeps the recording.

</details>

<details>
<summary><b>After Stop, a restart or a crash</b></summary>

The strip shows **Save snapshot ▾**, **Save ZIP**, **Save Compact** and **Open folder** (it shows the recording in
its folder). **Save ZIP** and **Save Compact** save the whole recording. This also works after you restart Indagium, because the
`.capture.json` file stays beside the recording. A recording that was still running when Indagium quit or crashed can be saved as it stands.
A result line appears under the strip, like Logcat: where the file went, **Already saved**, or why it failed.

**Unfinished sessions.** Stopped DLT and script recordings, and ones that were still running when Indagium quit or crashed
(**INTERRUPTED**), are also listed under **Unfinished sessions** in the launcher, after the Logcat sessions, so you can find them without
opening a tab. Each row has **Open** (opens the recording with its log format profile and video; a tab that already shows it is
activated instead), **Save ZIP**, **Save Compact** (the whole recording, no tab needed), **Open folder** and **Discard**. Discard removes the
recording, its `.capture.json`, its line timing and its video; it asks first and refuses while a tab shows the recording ("Close its tab
first"). **Delete selected** works on these rows too.

</details>

<details>
<summary><b>How this differs from a Logcat capture</b></summary>

- **No screenshot.** Mark issue and Save snapshot never include one.
- **Video in a live snapshot.** An MKV video that is still being recorded is cut into the snapshot. An MP4 cannot be cut until it is
  finished, so a live snapshot of an MP4 recording is log only and says **Video is included after Stop**. A snapshot of a part of the
  recording that lies before the video starts also has no video.
- **Selection needs source lines.** **Current selection** works for DLT, and for text profiles that record the source line of each row. A script that uses the Android
  logcat profile has none, so Selection is off and the popover says so.
- **Formats that save whole.** A JSON metadata recording and a JSON file that is one array (rather than one object per line) can only be
  saved with **All**, and only after Stop.
- **Script DLT output.** Snapshot ranges use the computer's clock. If the script uses a device clock, Indagium aligns the first frame
  to the time the script first produced output and checks that the other frames fit within the capture. If the timestamps cannot be
  aligned, use **All** after Stop to save the whole recording.
- **Archive version.** These archives use version 6. An older Indagium that opens one reports an unsupported archive version; Logcat archives
  are still written in a form older versions open.
- One save runs at a time, shared with Logcat saves. **Cancel export** stops it and leaves no partial file.

</details>

The assistant and other MCP clients can do the same through `export_capture_snapshot`, `mark_device_issue` and `stop_device_capture` (see
[MCP methods](mcp/AVAILABLE_METHODS.md)); they use the tab of the DLT or script capture.

---

## 30. AI test suites

An AI test suite describes how to check an Android app in plain language. **AI agents then carry it out on
real devices** — tapping, typing, reading the screen and the logcat — while a separate **judge** decides,
from the evidence alone, whether each step did what you expected. Anything that fails can become an
issue, kept locally or filed in your issue tracker.

Open a new tab (**+**) and choose **Open Tests →** in the **Run tests** tile. The workspace links **Suites**, **Shared steps**, **Examples for agents**,
**Agent profiles**, **Scripts**, **Runs** and **Issues**. Examples for agents is an index of examples already
attached to steps and shared sequences; selecting one opens its owner. Agent profiles opens provider settings.

### Feature map

You can write steps yourself, let AI draft them, or record them on a phone. Runs work on several devices at once, and
each result keeps its evidence.

<details>
<summary><b>Everything AI tests can do, and where it is described</b></summary>

| Area | What it covers | Guide |
|---|---|---|
| Suite design | Target package, suite and case instructions, goals, preconditions, shared sequences, named values, and setup/teardown hooks | [Suites, cases, and steps](#suites-cases-and-steps) · [Shared sequences, variables, and hooks](#shared-sequences-suite-variables-and-hooks) |
| Authoring | Manual steps, AI drafts, device recording and rewrite, pasted log checks, saved recording rewrites, and step improvement | [Checks and examples](#checks-and-examples) · [Readable recording steps](#readable-steps-from-a-recording) · [Improving saved steps](#improving-the-steps-of-a-saved-case) |
| Step execution | AI, manual, script, and eligible recorded-input replay steps; optional conditions and failure policies | [Manual, script, and replay](#manual-script-and-replay-steps) |
| Verification | Log, script-result and device-state checks; AI-based screen and question checks; golden screenshots and reference logs | [Checks and examples](#checks-and-examples) · [Scripts](#scripts-your-own-tools-for-the-agent) |
| Runs | Agent or external MCP lanes, device parallelism, repeat and retry controls, call budgets, and judge mode/timing | [Running](#running) |
| Evidence and reports | Live capture, saved evidence, result matrix, disagreements, flaky attempts, comparison, reruns, and exports | [Keeping recording evidence](#keeping-a-recordings-evidence) · [Reading the report](#reading-the-report) |
| Issues and automation | Local, Notes, Markdown, and configured tracker destinations; MCP authoring, runs, reports, and evidence | [Issues](#issues) · [Tracker delivery](#filing-issues-in-your-tracker) · [MCP client](#from-an-mcp-client) |
| Storage and limits | Separate library, run, and issue folders; Free-edition entry limits | [Editions and limits](#editions-and-limits) |

</details>

See also the [AI tests page](https://indagium.com/ai-tests/) on the website.

### Quick start

For AI drafting or agent-driven steps, configure an AI provider profile in *Settings → AI → Providers*. Connect an authorized
Android device or emulator that Indagium can see through `adb`; choose a judge profile only if you want judged results or
use a *Screen judge* or *Ask the judge* check.

1. In **Tests → Suites**, create a suite with a name, target package, and any context shared by its cases.
2. Add a case with its goal, preconditions, and agent instructions. Add steps yourself, choose **Draft steps with AI…**,
   or choose **Record from device…** and perform the workflow.
3. For a recording, stop and review the draft. Edit or rewrite its steps, verify actions and expected results, then **Apply**;
   the recording does not change the case until you apply it.
4. Choose **Run case** or **Run suite**, select the cases, device lane, and agent profile. Set repeat, retries, evidence,
   and judge options for the run, then press **Start**.
5. Follow the live lane view, then inspect the saved result matrix and evidence. Compare or rerun work, export a report,
   or create an issue for follow-up.

<details>
<summary><b>Where the test data is kept</b></summary>

Three folders in *Settings → Test runs*, each with *Browse* (and *Reset* once you chose
your own), by default subfolders of your *Default save folder* (for example `…/Documents/Indagium/test-suites  (default)`):

| Setting | Default | Holds |
|---|---|---|
| **Test suites folder** | `<Default save folder>/test-suites` | `library.json`, `suites/` and the golden-screenshot `assets/` |
| **Test runs folder** | `<Default save folder>/test-runs` | one folder per run |
| **Issues folder** | `<Default save folder>/test-issues` | one folder per issue, with its evidence |

Changing a folder takes effect at once, without a restart: the Tests tab shows the suites, runs and issues found in the
new folder. Nothing is moved or deleted in the old folder, so copy it over yourself if you want to bring the data along.
While a test run is going the three buttons (and the *Default save folder* buttons, which move these defaults) are
disabled; change them after the run has finished. Data an earlier build kept in the `testing/` folder of the app data
directory is moved into these folders the first time the new version starts, without overwriting anything that is already
there; anything that cannot be moved stays where it was and Indagium tells you once.

</details>

### Suites, cases and steps

A **suite** groups the cases of one app. Its compact header is followed by **Cases**, **Runs**, **Setup & teardown**,
**Agent instructions** and **Variables** tabs. The side summary shows the latest terminal run's outcome counts,
lane/profile results and disagreements, the five most recent runs, and issues linked to any case in the suite.
The Runs tab lists the suite's saved history. Each case row shows the latest terminal result for each lane/profile,
duration, repeat context and linked issues. If that run did not include a case or lane, it says **Not run**; a partial
or cancelled run does not borrow an older result. These results reload from saved runs after restart.

The suite header has **+ New case** next to **▶ Run suite**.

A **case** is one thing to verify and holds ordered **steps**; a step is one instruction. Above its steps the case
shows buttons for everything that adds or improves steps: **+ Add step**, **Draft steps with AI…**, **Record from
device…**, **Paste log lines as checks…**, **Improve steps with AI…**, **Insert shared sequence…** (when you have shared steps)
and **Rewrite with AI from saved recording** (when a recording's evidence was kept). A greyed-out button says why when you point at it. While editing, use the
left case navigator to move between cases without returning to the suite table. On a wide window the editor keeps
steps in the center and allowed tools, examples and contextual guidance in a side panel; on a narrow window that
panel stacks below the editor.

1. **New suite.** Give it a name, a description, *Instructions for the agent* (context every case shares), the
   **Target package** (for example `com.example.app`) and optional tags. **Setup** and **Teardown** hooks run
   a script or a shared step before and after the whole suite.
2. **New case.** Fill in the **Goal** (what the case verifies), **Preconditions**, and *Instructions for the
   agent*. A case can have its own setup/teardown hooks and, if you want to narrow it, a list of allowed tools.
3. **Add steps.** Each required step has an **Action** ("Open Settings and tap Wi-Fi") and an **Expected result**
   ("The Wi-Fi list is shown"). Mark a step **Optional** and describe its **Condition** when it only applies in
   some runs, such as "A Skip ad button is visible". The agent skips it when the condition is absent; this is a
   non-failing `SKIPPED` result. Optional steps may omit an expected result; when applying a recording rewrite,
   required steps need an expected result before they can be applied. Saved step metadata supports `ensure_state`
   and `perform_action` intents plus an optional precondition. Ordinary playback or screen goals should use
   `ensure_state`: if the expected state already holds, the agent verifies and passes without toggling. Use
   `perform_action` when a control or transition test must cause a change, and set a precondition when its known
   starting state matters. The agent must verify the specified transition, not just the destination state. MCP/API
   step authoring can set these fields.
   Under *Settings*: **When it fails**, **Timeout** (default 60 s), **Retries** (default 1, so a failing step is
   tried twice) and **Max tool calls** (default 15).
4. **When it fails** decides what happens once the retries are used up: *Stop the case*, *Continue*,
   *Create issue, continue* (a draft issue is made for you) or *Pause for me* (the run waits and you choose
   retry, continue or stop).
5. **Who performs a step.** Open a step and choose **AI step** (the default), **Manual**, **Script** or
   **Replay** under *Performed by*. Replay is available when the step has supported recorded input.
   A suite that uses these newer step kinds is saved in a newer file version:
   an older Indagium opens it read-only instead of giving "plug in the USB device" to an AI agent.

#### Shared sequences, suite variables, and hooks

Create a named sequence in **Shared steps** when the same ordered actions are useful in more than one case. **Insert shared
sequence…** copies its steps into the case with fresh IDs; changing that inserted copy does not edit the library sequence.
Hooks can instead refer to a shared sequence directly, so it runs as setup or teardown without copying it into the case.

Suite and case hooks can run a shared sequence or a library script. Suite setup runs once for the suite run, followed by
the selected cases; case setup and teardown wrap each case attempt, including an eligible automatic retry. Teardown still
runs its scripts when a run is cancelled; shared-sequence teardown is skipped. Keep device preparation or cleanup in
these hooks when it should happen outside the case's ordinary action steps.

**Variables** are named values shown to the agent as plain suite context, for example `account = test-user`. They are not
template substitutions into action text or script parameters; mention the value by name in the instructions where the agent
needs to use it.

### Manual, script and replay steps

Some things in a test are not for an AI agent: plugging a USB device into the phone, switching a hub on or off,
pairing a headset. Manual and script steps cover them; replay steps reproduce input recorded from a device.
No AI agent is started for these steps.

- **Script.** The run itself runs a library script on this step. Pick it from the list, fill in a field for each of
  the script's parameters, and say what you expect: an exit code (default `0`, empty for any) and, optionally, text
  the output must contain. A non-zero exit, a timeout or an unmet expectation fails the step; then the step's other
  checks run. **+ New script** creates a script with a placeholder command, adds it to the step and opens the script
  editor; **Back to the step** returns you. A script that needs permission asks first (**Allow once** or **Deny**
  on the lane's card); a refusal blocks the step and nothing runs. A script that is limited to *Setup and teardown*
  cannot be used in a step.
- **Manual.** The action holds the **instructions** for the tester. While a lane reaches the step it waits and the live
  view shows **Waiting for you: ⟨instructions⟩ on ⟨device⟩** with **Done**, **Failed** and **Skip** and the time left
  (a manual step waits up to 10 minutes by default; set **Wait up to**). *Completed by* says how the step ends:
  **The tester confirms** (only **Done**; every check is still verified afterwards), **Its checks detect it** (the step
  is done as soon as its *Log appears* and *Device state* checks are true; there is no **Done**), or **The tester or
  its checks** (whichever comes first). A manual step an automation script can do instead has an optional
  **Automation script**. If nobody answers in time the step fails as *not confirmed* and the report blames the step or
  the run, never the app. A manual step is not retried.
<details>
<summary><b>The list of checked properties and how replay works</b></summary>

- **Replay recorded input.** The run injects the step's recorded taps, timed gesture paths, keys and system-panel actions
  in order, then runs its checks and the configured judge. A gesture keeps its hold before release, so a swipe-and-hold
  remains distinct from a quick swipe. Coordinates scale to the current screenshot; a different screen shape is refused
  because it can move the target. Start from the same app and layout as the recording. Recorded pauses are bounded to
  five seconds between inputs and three seconds for settling. Android versions without motion-event input use a plain
  swipe approximation and report that limitation. Shell input timing can differ from the recording. Replay steps default
  to no retries; enable retries only when repeating the input is appropriate. Typed text, withheld password input,
  rotation, conditions and ensure-state steps remain AI steps when applying a recording as replay.
- **Device state** is a check for any step: a property of the device must match your regular expression within a time:
  `usb.devices` (one `vvvv:pppp name` line for every USB device attached to the phone, for example `0781:5581`),
  `bt.enabled`, `wifi.enabled`, `airplane` and `mobile_data` (`true` or `false`), `bt.connected` (the connected Bluetooth
  devices, one name per line), `power.source` (`ac`, `usb`, `wireless`, `dock` or `none` on battery), `battery.status`
  (`charging`, `discharging`, `not_charging`, `full`), `audio.devices` (a wired or USB headset in use: `headset`,
  `headphone`, `usb_headset`, `usb_device`), `screen.awake` (`true` while the screen is on) and `rotation` (0 to 3 quarter
  turns). The Bluetooth and audio readings are best effort and depend on the Android version. Indagium asks the device
  with one short `adb` command per reading. An unknown property fails the check and the message lists the supported ones.

</details>

<details>
<summary><b>Mixed cases, waiting and reordering</b></summary>

In a case that mixes kinds the lane's AI agent does its own steps; when the next step is a manual, script or replay step the
run does it, and the agent is started again at the following AI step with a summary of what happened. In the
**Run suite** dialog a suite with manual steps shows *Manual steps*: **use the script when there is one, otherwise wait
for the tester** (the default), **always wait for the tester**, or **skip manual steps** (they are reported as skipped
and the case goes on). Each lane waits on its own device. Over MCP the lane's wait is `waitingLanes` in
`get_test_run_status` and `resolve_manual_step` answers it. The report names each step's kind and how it ended (*Manual
step · confirmed by the tester · completion: tester or checks*, *detected by its checks*, *done by a script*, *skipped*,
*not confirmed*), and so does the Markdown export.

Every list — suites, cases, steps, checks, examples, scripts — can be reordered by dragging its **⠿** handle (always
visible; dimmed while reordering is off, for example in a read-only library or while the search box filters the
tree), with `Alt+↑` / `Alt+↓`, or with the up/down buttons. In the left tree you can drag a suite to reorder suites and a
case to reorder the cases of its suite; `Alt+↑` / `Alt+↓` on a focused case moves the case, not its suite. Duplicate, export and import work on whole suites
(**Duplicate**, **Export…**, **Import…** on the suite page).

</details>

### Checks and examples

A step with examples shows its **Examples** section open and, under its title, a strip of screenshot thumbnails
(click one to jump to it). **Screen** in the step list indicates attached screen references. Closing Examples affects only that step. A step made by a recording with
*Keep recording evidence* on also shows **Recorded screens**, the stored before / after image.

A step can carry **checks** that are verified without trusting the agent:

| Check | Passes when |
|---|---|
| **Log appears** | a log line matching your regex (optionally for one tag) shows up within the time you give it |
| **Log absent** | no matching line appears during the window (a match fails it at once) |
| **Script result** | a library script finishes with the exit code (and, optionally, output text) you expect |
| **Screen judge** | the judge says the screen matches your description, optionally compared with an example |
| **Ask the judge** | the judge answers your free-form question about the evidence with a pass |
| **Device state** | a property of the device (`usb.devices`, `bt.enabled`, `power.source`, `screen.awake`, …) matches your regex within the time you give it |

**Examples** give agents and the judge reference material: a **Golden screenshot** (a png, jpg or webp copied into
Indagium, at most 10 MB) or a **Reference log**. The agent receives the current step's examples and can retrieve
them with lane-scoped example tools; screenshots are decoded and bounded before delivery, and log references are
returned as fenced text.

<details>
<summary><b>Drafting with AI and recording from a device, in detail</b></summary>

The case editor has four authoring helpers. **Draft with AI** remembers its own provider, model and reasoning effort
(initially the selected profile) and returns a validated, editable preview; it does not edit the library or operate a
device until you choose **Apply**. The preview shows the latest attempt's tool/token usage and the authoring-session
total; after Apply, the case keeps accumulated creation usage in its editor. Older and manually authored cases show usage
as unavailable. **Record from device** discovers connected devices each time you start. Choose one
when several are available; Indagium starts or reuses its capture, tries to connect the embedded mirror, and keeps the Tests
workspace in front while it prepares. The capture remains live after recording stops so you can reuse it for a run.
Use the device or emulator window directly, or the Indagium mirror: Indagium watches the device's own input over adb
(`getevent`), so taps, swipes, the Power, volume, Back, Home and Recents buttons, a hardware or emulator-host keyboard and
the on-screen keyboard are recorded whether or not the mirror is used, and the mirror's own input is recorded too.
Opening the notification shade or quick settings, rotating the device and turning the screen on from the mirror's toolbar
become steps as well. The mirror is optional: if it cannot connect, the recording continues with adb screenshots, has no
video timeline, and a warning says so. If the device does not let adb read its input events, a warning says that only the
mirror's input is recorded; recording is refused only when neither source works. Everything is converted into a
reviewable ordered draft; the recorder never injects input. Unsupported gestures are called out.

</details>

<details>
<summary><b>What the recorder notices: typing, USB, Wi-Fi, Bluetooth</b></summary>

Typing on the **on-screen keyboard** is never recorded as taps. While the keyboard is up, touches on it are folded into one
**Enter text** step, written after you stop typing, hide the keyboard or do something else: Indagium reads the text of the
focused field to know what you typed. In a password field the step reads "Enter text: ••••" and neither the text nor the
position of any key is kept in the steps, the screen readings or the AI rewrite. If the field cannot be read, the step
only says that text was typed. When the recording stops right after typing, the review waits a moment for the last text.
While you record, Indagium also watches the device's surroundings every two seconds with one short `adb` command: USB
devices attached to the phone, Bluetooth on or off and connected devices, Wi-Fi, airplane mode, mobile data, the charger,
a wired or USB headset, the screen being on and its rotation. The first reading is only the starting point. A change that
follows one of your inputs within about three seconds is shown on that step ("On the device after this step: Wi-Fi turned
off"), with **Use as the expected result** to copy it. Any other change - you plug a USB stick into the phone, or Bluetooth
goes off by itself - becomes its own step marked **DETECTED ON THE DEVICE**, proposed as a **Manual** step such as
"Connect the USB device 'Ultra' (0781:5581) to the phone", with a *Device state* check that lets a run notice it is done.
For such a step choose **Wait for tester**, or have a library script do it with **Run script ▾** (the script's
arguments appear below it) or **+ New script**, which creates a script named and described after the event with a command
that fails until you write the real one - Indagium never invents a command. A script step runs the script and then checks
the result; **Keep manual fallback** makes it a manual step with the script as its automation alternative, so a run that
cannot use the script waits for a tester. A detected step is never an AI step. A change that is quickly undone, or that a
device does not report (some phones do not list Bluetooth devices or headsets), is not recorded; a warning says which
readings the device could not give. A change that happens in the last second or two before you press Stop may be missing.
A test run replays these steps with the lane tools `press_key` (which now also presses POWER, the volume keys, mute and
media play/pause), `open_system_panel` (notification shade, quick settings, close) and `rotate_device`; a rotation done by a
run is undone when the lane ends. Screenshots with a clean capture interval are labeled as verified
before/after evidence; a mirror preview with uncertain timing is still available as a raw
preview but is not treated as either side automatically. An AI rewrite can leave a step for review when it cannot identify
a tap target or expected result; fill the expected result before applying. Eligible before/after images are attached as
recorded screen references when you apply, even when full recording retention is off. They help the agent identify the
specific control and the judge understand the transition; they do not assert that the recorded result was correct.
A settled after image becomes an expected screenshot only if you explicitly opt in while reviewing. Add explicit judge checks separately when you want the judge to
evaluate a screen. **Insert shared steps** copies a selected sequence at the chosen
position with fresh IDs, so later edits are independent; missing referenced images are reported. **Paste log lines**
parses tag/message pairs into literal, regex-escaped log checks with the default wait duration. Edit the checks and
choose the insertion position before adding them to the selected step.

</details>

#### Readable steps from a recording

Indagium writes down each tap, swipe and key with a screenshot. AI can then turn them into steps that a person can read,
such as "Open YouTube" or "Search for 'lofi'".

1. **Record from device…**, do the test, then **Stop & review**.
2. **Remove** inputs that do not belong to the test. You can also reorder steps and add your own.
3. Under **Rewrite with AI**, say what the test was about, if you like, and click **Rewrite**. The provider receives the
   recorded inputs, the screen text and screenshots. Recognised passwords are hidden.
4. Read each action and expected result. Steps that need your eyes are marked. **Undo rewrite** brings the recorded inputs back.
5. **Apply to original case** adds them to the case. To repeat your exact taps without AI, turn on **Replay all eligible steps** first.

![Performing a test on the phone while Indagium writes down each input, then rewriting it into readable steps](images/ai-tests-recording.webp)

*The phone is a drawn stand-in and the rewritten steps are scripted.*

<details>
<summary><b>How screenshots and times are recorded</b></summary>

While you record, Indagium captures a screenshot before slower app and UI reads. It keeps the screenshot's acquisition
interval separate from the full UI/activity probe: a fast image can still be useful if the later screen read overlaps an
input, but it will not be labeled with that later app or activity. The app/activity before and after an input are reported
separately and may be unavailable. A slow swipe keeps its duration.

</details>

<details>
<summary><b>The recording review in detail</b></summary>

1. **Record from device**, perform the test on the device, the emulator window or the mirror, then **Stop & review**. Wait for the bounded screen snapshots
   to finish before removing inputs. Use **Remove** to exclude an unnecessary raw row or rewritten step; removing a
   rewritten step excludes every input it represents. The source history and evidence stay in the session, and **Restore
   removed inputs** returns to the full raw review. If all rows are removed, restore inputs or keep a row before rewriting
   or applying. The video still covers the full original timeline and can show removed actions; the rewrite is told not to
   recreate them or fold them into a retained step.
   You can also reorder and add steps before applying: drag the **⠿** grip, press Alt+Up/Down on a focused step, or use the
   arrow buttons, and use **+ Add step below** (or **+ Add step at start**) to type a step of your own. A moved step keeps
   its screenshots and video evidence. If you rewrite with AI afterwards, the steps are numbered in your order and a step
   you added is kept exactly as written and where you put it. **Undo rewrite** and **Restore removed inputs** put steps back
   in your order; removing a step you added deletes it. A step you added can be an **AI step**, a **Manual** step (for
   something a person does, such as plugging in a USB device; add *Device state* checks so a run can notice it is done)
   or a **Script** step: choose how with *Performed by* on the step, and pick or create the script the same way as in the
   step editor. Manual and script steps need no expected result, and a rewrite keeps them as written.
2. Under **Rewrite with AI**, the last provider, model and reasoning effort used for a rewrite are preselected
   (initially the selected profile). The rewrite panel shows the latest attempt and session usage; known usage from a
   failed or cancelled attempt remains visible. Optionally say what the test was about, and press **Rewrite**. While it runs, a moving
   line shows which provider and model work, how long they have been at it and the stage ("Preparing evidence…", "Waiting for the
   model…", "Applying N steps…"); **Draft steps with AI** and **Improve steps with AI** show the same line with the elapsed time.
   **Cancel** stops it. The chosen provider receives the
   recorded inputs, the screen text, the text you typed and screenshots from the device. Known password text is
   masked in action descriptions and hidden from the AI; password-edit video windows are withheld when they can be
   identified. The video timeline is copied from the mirror's existing stream
   and can be inspected as a timestamped contact sheet around an input or within a short time range. Its frame-to-input
   alignment is approximate; held static frames show their actual age, and gaps or missing video are reported. Video
   frames from a known password-edit screen are withheld through a trusted screen transition or the end of the recording.
   The rewrite brief marks available screenshots and UI readings; the AI reads only evidence needed to resolve an
   uncertainty and reuses a capture shared by adjacent inputs.
   A detected external event is kept as a step of its own: the AI may keep it as a manual step or, when a library script
   clearly does the same thing, as a script step (or a manual step with that script as its automation alternative). It sees
   your library scripts' names, descriptions and parameters, can only name a script that exists and takes the arguments it
   gives, and never turns a recorded tap or key into a manual or script step.
3. The raw taps and swipes are replaced by a few steps such as "Open YouTube", "Pause playback", or "Search for 'lofi'".
   Every input you made is inside exactly one step; **From N recorded inputs** shows which. A launcher-to-app video
   transition can support a broad action like opening that app without identifying a specific control. Exact video
   titles are included only when the case goal, preconditions or your note explicitly make the title part of the requested test.
   Revealing playback controls and then tapping Pause can become one **Pause playback** step. Incidental actions such as
   skipping an ad stay separate and conditional. If evidence still leaves a required action or result uncertain, the row
   keeps its original gesture and explains what needs review. A row whose action quotes a long title or text with emoji
   ("Tap on the video "…") or whose result relies on controls and messages that hide by themselves is flagged "Check this action"
   or "Check this expected result"; the flag never blocks applying, so generalize the wording unless the test needs that exact item.
   Incidental actions such as dismissing a skippable ad may be optional when their condition says when to perform them;
   they can have no expected result and are skipped without failing the case when absent. The AI's notes (for example an
   input it thought was accidental) are shown above the steps. Edit any action, expected result or condition. The review
   shows separate before and after evidence, preferring eligible captured screenshots and then a suitable
   recorded-video frame. A raw input image is preview-only, and a settled after image becomes an expected screenshot only
   after you review and tick it. UI/activity context and image availability have separate explanations; evidence can be shown
   even when the touched target is unresolved.
   The AI is told to write expected results that stay true on every run, not what happened to be on screen while you
   recorded (an ad, a video title, a view count, a timestamp, a notification, picture-in-picture). When an expected result
   still mentions something like that, the step shows "Check this expected result: it may depend on content that changes
   between runs." - a warning only; reword the result, or ignore it if you are sure.
4. **Undo rewrite** brings back the recorded rows exactly. In a partial rewrite, human-reviewed and author-added rows stay
   fixed, supported model-written rows remain available as context, and unresolved rows plus adjacent autogenerated helper
   rows can be regrouped. **Rewrite all again** starts over from the retained recorded inputs. Only images actually delivered
   with the request or successfully fetched from the timeline can support a rewrite; a text-only fallback does not credit
   images that were never sent. Withheld, missing or unreadable evidence cannot establish a tap target. When the recording
   has a video, the AI looks at
   the video frames just before each input and the settled screen after it, so a loading screen right after a tap is
   not taken for the result. Nothing is
   added to the case until you press **Apply to original case**. It stays disabled until every required step has an expected
   result and every optional step has a condition.

</details>

![The steps of a test case with their actions and expected results](../site/assets/media/posters/ai-tests-authoring.webp)

<details>
<summary><b>What an applied step contains</b></summary>

Rewritten actions name the supported goal, such as "Open YouTube". Recorded coordinates belong in the reference hint;
they do not replace that action. A model-generated coordinate-only action requires review, even when it includes an expected result.
Applied steps carry a reference note, "Recorded input (hint; prefer what is on screen)", and structured input with
gesture timing. The agent uses the recorded screens and coordinates to distinguish controls such as a Wi-Fi toggle icon
from its label or tile, then checks the current layout before acting. Rewritten actions preserve that distinction and
describe a swipe-and-hold separately from a quick swipe when the evidence supports it. **Replay all eligible steps** converts
eligible rows to replay steps; the review explains how many can be converted. An MCP client does the same with
`rewrite_test_recording` and `restore_test_recording_raw`, and can reorder rows with `update_test_recording` (send every
row id in the new order) or add one with `insert_test_recording_row`. `get_test_recording` shows each step's `stateChanges`
and the detected external events (`inputKind` EXTERNAL); `update_test_recording` and `insert_test_recording_row` can set a
step's `kind` (manual or script), `script`, `manualCompletion` and `checks`.

For AI steps, an ordinary straight scroll uses a swipe when that fulfills the action. Timed gesture input is used when the path,
speed changes or hold matter. Explicit Replay steps continue to replay the recorded input.

For steps applied by an older version, reopen a retained recording and apply it again to attach the available screen
references and structured input. Older recordings without per-point timestamps use estimated timing; record again to
capture the original end hold. Screens that were not retained cannot be recovered from those older steps.

Recorded target hints distinguish the specific element under the touch from its clickable ancestors and preserve normalized
coordinates, path, duration, screen orientation and target geometry. They are device observations; the agent must match the
specific control against the current screen because a later layout can move it.

</details>

### Improving the steps of a saved case

To improve the wording, click **Improve steps with AI…** in the case, or **Improve these steps with AI…** in a report. You see each
step before and after, tick the changes you want, and click **Apply … selected steps**. Nothing changes before that.

<details>
<summary><b>What is sent, and what the AI may change</b></summary>

When retained recording evidence exists, reopen that recording to repair its input-to-step structure; see **Keeping a recording's
evidence** below. For wording-only changes to a saved case, press **Improve steps with AI** (next to *Draft steps with AI*);
on a finished run's report a case with failed,
blocked, timed-out or unjudged steps also has **Improve these steps with AI**, which uses that run as the evidence.
Choose the provider, model and reasoning effort, optionally say what should be improved, and read the line that says what
will be sent, for example "Latest run 2026-10-10 18:20 · 4 screenshots · 2 judge suggestions": the steps and the suite and case
text, the golden screenshots, and from the run each step's screenshots and the judge's reasoning and suggested fixes (never what
the agent itself claimed). **Generate preview** changes nothing. The review shows each step as it is now and as it would
become, the reason, and a warning when an expected result may depend on content that changes between runs. Tick the steps to
apply (the changed ones start ticked), edit the new text if you want, and press **Apply … selected steps**. Steps are never added,
removed or reordered, and a manual or script step only gets new wording. If you edit the case meanwhile, the preview is refused
and you generate a new one. An MCP client does the same with `improve_test_case` and `apply_test_case_improvement`.

</details>

### Scripts: your own tools for the agent

A **script** is a shell command that agents can call as a tool, such as "reset the app's database" or "fetch
a build". On **Scripts**, set the **Tool name** (lowercase letters, digits and `_`), a description the agent
reads, the **parameters** (text, whole number or true/false), and **Runs on** *this computer* or *the device
(adb shell)*. The command receives its parameters **as environment variables** — `$name` in a shell script on
macOS and Linux — never pasted into the command text, so a value can never change what the command does.
The command also sees `DEVICE`, `PACKAGE`, `RUN_DIR`, `CASE_ID` and `STEP_ID`. On Windows a computer script runs in
PowerShell. Every script has a time limit and an output limit. When it times out or the run is cancelled,
Indagium stops the script and the processes it started (politely first, then by force). A script must not start
background processes: one that is still running after the script ended is reported as a warning in the result,
and a process that detaches itself from the script may keep running.

**Who may start it** is the important setting:

| Permission | Meaning |
|---|---|
| **Ask me first** (default) | The agent can call it, but a card asks you to **Allow once** or **Deny** every time |
| **Agent may run it** | The agent runs it without asking. Use only for scripts you are happy for any test agent to run |
| **Setup and teardown only** | Never offered to an agent; only your setup/teardown hooks and *Script result* checks use it |

**Try it** (below the command) runs a script once with the arguments you type, exactly as an agent's call
would, and shows its exit code and output. Script output and device text are always shown to the agent as
**data to read, never as instructions**.

Scripts can also be duplicated with a unique tool name, imported or exported in the versioned script JSON
format, and previewed as the actual lane tool schema. The usage count opens each current-library hook,
script-result check or allowed-tool reference.

### Running

Click **▶ Run suite** on a suite, or **▶ Run case** on a case. The window has five parts, and **Change ▸** opens more options:

| Part | What you choose |
|---|---|
| **What** | The cases to run |
| **Where** | The lanes. A lane is one device driven by one AI profile. Up to four devices run at the same time |
| **Judge** | **No judge**, **Failed steps only** or **Every step**. The judge sees the evidence, never what the agent claimed |
| **Record** | Video, sound and log settings for this run only |
| **More** | How often to repeat and retry, and what to do with manual steps |

<details>
<summary><b>Every option of a run</b></summary>

- **Cases** — tick the cases to run.
- **Lanes** — a lane is one device driven by one agent. Choose what drives it (a Claude Code, Codex or API
  profile from *Settings → AI → Providers*, or *External (MCP)* if a developer's AI client will drive it) and
  which connected device it uses, or a DLT or script capture target instead (see *DLT and script targets* below). Add several lanes: lanes on **different devices run at the same time** (up to
  four devices at once; the others wait), lanes that share a device run one after another. A device with an active
  step-authoring recording cannot be used until you stop and review it. A matching manual live capture is offered as a
  shared source: the lane reuses its encoder and mirror, then leaves that source recording when the lane ends. Source
  capture settings apply to a shared recording; the dialog's **Recording** overrides only apply when the run starts its
  own capture. Each run keeps a bounded lane-local evidence copy that survives later source deletion. Provider, model
  and reasoning-effort choices are remembered separately for test lanes. Next to the profile, each agent lane has a **model** picker (the profile's own
  model until you pick another; *Find models* lists what the provider offers, and you can always type a model id)
  and, for models that have reasoning levels, a **reasoning effort** picker. Leave them alone to use the profile's
  values. The report and the live view name each lane as *profile · model · effort*.
- **Judge** — *No judge*, *Failed steps only* or *Every step*, and the AI profile that judges. The judge's last
  provider, model and reasoning effort are remembered separately from lane and authoring choices. Any reachable
  **Screen judge** or **Ask the judge** check requires a usable judge and a mode other than *No judge*; validation
  happens before the run starts. If such a judge errors or is inconclusive, the check is unresolved and the step is
  **Blocked** (then retries and the selected failure policy apply). A deterministic check failure remains **Fail**.
  Ordinary judged steps use `judgeInconclusivePolicy=block` by default; run configuration through MCP can set
  `keep_agent_pass` to retain an agent pass as advisory while labeling unresolved verification. Deterministic check failures remain **Fail**
  under either policy. Older saved runs retain their previous advisory behavior. The judge sees the
  step's expected result, the screen the step started from, the screenshot taken when the step ended, the log lines
  written during it and the automatic check results — **never what the agent claimed**. A step whose expected result
  depends on chance (an ad, a particular video, picture-in-picture) is reported as a problem with the step, with a more
  stable wording suggested, rather than as an app defect. It can turn a pass into a fail but never a fail
  into a pass. Where lanes ended a step differently, it also compares their evidence and explains why. The judge
  has its own model and reasoning-effort pickers. **Judgment timing** is *Inline* (the default), *After case* or
  *Background*. After case judges ordinary steps after the case's actions and teardown; background judges them as steps
  finish while later actions proceed. Both finalize before deciding a case retry. Setup/teardown hooks, explicit Screen
  judge/Ask judge checks and *Pause for me* steps stay inline.
- **Recording** — what every lane records, with the same controls as *Before start* on a new live capture
  (*Record video to file*, *Capture audio*, *Include earlier device logs*, *Keep sound on the device*, microphone,
  device display, buffers, video quality). They start from your saved capture settings and change **this run only**.
  **Open a live tab per lane** (on by default) gives each lane a real capture tab, titled *Test lane — agent ·
  device*, without taking focus from the Tests workspace; click it (or **Open capture tab** in the live view) to
  watch the mirror, read the log, add notes or use **Save ZIP**. When the lane ends the capture stops and the tab
  stays as an ordinary stopped capture. With the box off, lanes record the same way without a tab.
- **Settings** — repeat each case 1×, 3× or 5×, **automatic case retries** (0, 1 or 2 extra attempts; default 0),
  **step retries** (inherit the saved per-step count, disable, or choose a count up to 10), a **tool-call budget per case** (default 60), and the **evidence
  to keep**: screenshots and the agent transcript (the log and the screen recording are part of the lane's
  recording above).

</details>

![An agent working through a test case beside the live screen and log](images/ai-tests-running.webp)

*The agent and the judge are scripted here.*

Click **Start** and watch the **Live** view: the latest screenshot, the log, the current step and the judge. **Pause all** waits at the
next step, **Stop** ends the run. If a card appears, the run needs you: a script asks for permission, or a manual step is
waiting.

<details>
<summary><b>Budgets, screenshots, waiting and cards in detail</b></summary>

Press **Start**. The **Runs** screen opens on the new run with a **Live** view: each lane's latest screenshot,
bounded recent logcat, current step and progress, persisted tool activity, the judge feed, **Pause all** (lanes stop
at the next step boundary) and **Stop**. Screenshot capture and deterministic checks share the step execution
deadline; the blind judge has a separate 60-second allowance. Each lane and case repeat has its own paid-call budget shared across the case's steps, retries and agent
restarts. It counts agent and external-lane dispatch attempts, including failed executions. Reading saved step
examples and protocol calls do not spend the case or step allowance; example reads still obey tool permissions and the step deadline.
Exhaustion ends that case with an actionable error. When screenshots are kept or a judge is
enabled, each attempt captures a fresh start screen immediately before its first device mutation, and retries capture again. Playback-related
steps attempt to capture up to three end samples about 500 ms apart within the execution allowance, because a single frame cannot prove
playback is paused or resumed; successful earlier samples remain available if time runs out. Screenshot files are saved only when
screenshot retention is enabled; a judge receives the samples when judging is enabled, and timestamps appear in the transcript when it is
kept. Agents can use `wait_for_ui` for a bounded wait on an exact text, content-description or resource-id selector;
it reports `found`, `absent` or `unavailable` separately. `perform_input_sequence` groups one to eight known taps, swipes
or keys under one input lock, then returns action results and a final screenshot without intermediate screen reads.
For playback controls, if the control's position is already known in the same stable layout, the agent can reveal the controls and press it in
one sequence so it cannot hide between model turns; unknown targets and layout changes require a fresh inspection.
The agent is instructed to use no more than two recovery attempts per step, such as waiting for content or checking a visible skip control;
the lane caps `wait_for_ui` at two calls. Skip only a visible skippable ad, then do the required action. If an
environmental prerequisite remains unavailable, the agent reports **Blocked**; it cannot replace the content or weaken the expected result.
A manual step shows a **Waiting for you** card with **Done**, **Failed** and **Skip** and a bar for the time left.
A script that needs permission appears as a card — **Allow once** or **Deny** — and an unanswered card is
denied after the confirmation timeout (5 minutes by default, *Settings → Test runs*). A step set to *Pause for
me* shows **Retry**, **Continue** and **Stop**. Cancelling still runs teardown scripts.

</details>

<details>
<summary><b>Automatic retries and flaky results</b></summary>

Automatic case retries repeat only a failed case, after its teardown and with its setup and steps run again; suite setup
stays once per run. They skip cases that need a tester to complete a manual step, user rejection, tool-budget exhaustion,
permanent setup/configuration failures, or a result blocked only because the judge was unavailable. Earlier failures remain
in attempt history. A recovered pass is marked **flaky**; it remains a pass, with the prior failure visible in the report.
A deferred judge result is provisional while pending and cannot make a case pass until it settles.

</details>

#### DLT and script targets

A lane can also drive a target you capture over DLT or with capture scripts (see the **Capture scripts guide** in the
capture launcher) instead of an Android device. The lane's target picker lists the connected devices first, then
your saved DLT endpoint (*DLT · host:port*), then each script capture by name. A DLT or script target has two more
choices, both defaulting to what the capture launcher uses: the **Video** script (recording and optional live picture) and the
**Control** script (taps, swipes, keys and the screenshot). Either can be *None*.

What the agent can do depends on what the target has:

- **With a control script** it can use the actions the script declares, including screenshots, taps, swipes and keys.
  If the script has no screenshot action, a live MKV preview can supply the image.
- **With only an MKV video script** it sees the newest live frame (about a second behind) but cannot give input.
- **With only an MP4 video script or with neither script** it can only read the log. MP4 records video for playback
  after capture. The dialog warns before the run starts. Steps that need input end
  **Blocked**, and screen checks and golden screenshots cannot be judged.
- **Log checks and `wait_for_log`** read the capture's rows while it records. A DLT row's tag is
  `ECU/APID/CTID`; a check may name the whole tag or its trailing `APID/CTID` or `CTID`. A script capture whose log is
  a complete file (not live DLT frames) delivers its rows only when the capture ends, so log checks there report
  **Error**. The dialog warns about this too.

Android-only features (device-state checks, replay steps, and scripts that run through adb shell in steps, hooks or checks) cannot run on
these targets. The run is refused before it starts, with one line per use naming the case and step.

<details>
<summary><b>How such lanes run</b></summary>

- **One DLT or script lane at a time.** Several of them in one run wait for each other; Android lanes still run in
  parallel beside them.
- **The lane starts its own capture.** It does not borrow a DLT, script or Logcat capture you started by hand: stop
  that one first. While a lane records, a manual DLT or script capture cannot start.
- The lane always opens a quiet **Test lane** tab, which stays as a stopped capture when the lane ends. The MCP tools
  that control a DLT or script capture refuse this tab while the lane owns it.
- **Reset target.** If the target has a reset script, a case may allow the agent the **Reset target (DLT/script lanes)**
  tool. Every reset asks you first (an external MCP client gets a **Reset once** approval). The recording keeps running.
  A DLT lane reconnects for up to two minutes after the reset; if the connection does not come back, the lane ends with
  an error. On a script capture, a log script that exits during the reset ends the lane. A **Log absent** check cannot
  pass in a step whose DLT connection dropped, because lines sent meanwhile are lost: it reports an error. Put that
  check in a later step than the reset.
- **Issues** from a DLT or script lane carry the target's name. There is no Android bug report and no step clip. The
  lane's capture archive (the stream ZIP) is made when you attach it.
- A saved run keeps the target's id and name, never script paths or parameters. On **Re-run**, a target or a video or
  control script that you have deleted since is not replaced; the dialog says which one is gone and asks you to choose.

</details>

An MCP client can do the same: `list_test_targets` lists the devices, the DLT endpoint and the script captures with
their video and control scripts. Each video entry has a `liveScreen` flag that is true for MKV and false for MP4.
`run_test_suite` takes `target` instead of `deviceSerial`
for such a lane.

### Reading the report

**Runs** lists every saved run. Open one to see a table: one row per step, one column per lane, and the judge's opinion. Select a
step to see what was expected, the screenshot, the log and the judge's reason. A case that passed only after a retry is
marked **flaky**.

![A test report with the result of each step](../site/assets/media/posters/ai-tests-results.webp)

<details>
<summary><b>The list of runs, deleting, and all numbers in the report</b></summary>

**Runs** lists every saved run by day, each with a pass bar and its "passed/total" steps; the header says how many runs
there are and how much disk they use ("14 runs · 1.2 GB"). Hover a run for its **⋯ → Delete run…**, open the report's **⋯ →
Delete run…**, or use the Runs header **⋯ → Delete N shown runs…** to delete the runs the suite filter and status pill show
(never a run that is queued or running). The confirmation states the count and the size; deleting removes the run's whole folder
(reports, logs, screenshots and the lane recordings) and cannot be undone. Issues made from a deleted run stay.

When a run ends, **Runs → (the run)** shows total tool calls and reported tokens, with a partial marker when a provider
or cancellation leaves usage incomplete. The report also shows per-lane and per-case agent/inline-judge breakdowns;
external MCP cases show their uncapped tool count with token usage unavailable. Comparison-judge usage is included in the
run total and on each comparison. Older runs show usage as unavailable. The screen also has metric cards and filters for failures, blocked/errors, lane
disagreements and unresolved judge checks. The matrix has one row per case and step, one column per lane, and a
judge/consensus column. Step detail shows the action and expected result, the agent's claim and observation, each check's result, the final
screenshot, log excerpt, and judge verdict and reasoning when one ran. Its note distinguishes a conclusive independent judge pass from
an agent/check-only pass or an advisory pass with unresolved verification. The saved run's JSON includes its suite snapshot and the
start/playback evidence paths; the Markdown report lists those paths, while capture timestamps are in the evidence and transcript records.
Deferred results show execution and verification separately, including queue wait and judge duration. Recovered runs, cases
and steps are marked **flaky**, while their earlier attempt details remain available.

</details>

Useful actions on a step:

- **Apply fix…** — when the judge suggests that your step's wording is wrong, applies its new action or
  expected text to the suite in your library (the run's own copy is not changed).
- **Mark as agent error…** — records that the agent, not the app, got it wrong.
- **Run again up to this step** — starts a new run of the case from its first step through this one.
- **Re-run failed** — preselects the union of cases whose final result is failed, blocked or errored, and carries
  over the original lanes, repeat, judge and evidence settings. It runs the current library after validation. A run you
  cancelled is not a failed run: a step that was running when you stopped it shows **Cancelled** (not an error), and the button
  reads **Re-run interrupted (N)** for the cases the cancel stopped, or **Re-run failed and interrupted (N)** when both exist.
<details>
<summary><b>Retried, timed-out and disagreeing steps</b></summary>

- **Attempt switcher** — a case that was retried automatically shows **Attempt 2 of 2 ▾** on its row; pick another attempt to see
  that attempt's steps, judge chips and details (the report opens on the latest attempt). A cancelled run's headline says where it
  stopped and what the earlier attempts got wrong.
- **Timeout · judge: expected result met** — a step that ran out of time is still looked at by the judge (when your judge setting
  would have judged it). The judgement is advice only: the step stays a timeout and the case outcome does not change, but you can see
  that the action actually worked. The note lists the agent's last tool calls.
- **≠ and Disagreements** — when the agent said a step failed but the judge found it met (or the reverse), the step's note says so,
  its row shows **≠** and the **Disagreements** filter counts it. With the judge set to run after the case or in the background,
  the header says so ("judge: every step, after the case").

</details>

- **Compare runs** — defaults to the preceding terminal run of the same suite; choose another saved run to compare
  stable case/step identities, outcome transitions, changed definitions, and added or removed content.
- **Export report…** — writes JSON or Markdown, or a ZIP of selected saved evidence. Export runs off the UI thread,
  shows progress, can be cancelled, and only accepts safe paths inside the run's artifact folder.
- **Create issue…** / **Open issue…** — see below.
- **Open transcript** — the agent's tool calls and replies, with any secret removed.

<details>
<summary><b>Files, judge times and capture tabs</b></summary>

Everything is kept under `<Test runs folder>/<run>/` (by default `<save folder>/test-runs/<run>/`): `run.json`, each lane's capture session
(`lanes/<lane>/capture/…`, with its `logcat.log` and video), `screens/`, `transcript.jsonl`, `judge.jsonl` and lane tool
activity. A lane's capture lives with its run, so deleting the run deletes the recordings.

**Where the judge's time went.** A judged step's detail shows "Judge: 4.2 s (2 model turns)", the time the lane waited for
the judge. `judge.jsonl` has every line stamped with when it really happened and ends each judge with a `judge_finished`
line: how long the agent took to start, to answer first, how many model turns and tool calls it needed, when it gave its
verdict and the total. With a Codex account as the judge, one Codex process is kept for all the judged steps of a lane, so only
the first judge of a lane waits for it to start (`hostReused` says which ones took it over); every judge still gets a fresh
conversation and sees only its own step's evidence. The lane's `transcript.jsonl` has a `finish_step_timing` line per finished
step that splits the wait into taking the screenshot, the automatic checks and the judge.

**Lane capture tabs and your own captures.** A lane tab is not "your" live capture: it never stops you from starting
a capture of your own, and the **Capture** tile and the device AI tools ignore it. What cannot happen is two
recordings of the same phone: a lane refuses a device you are capturing, and Start capture refuses a device a lane
is recording (with a message saying so). Stopping or closing a lane's tab during a run ends only that lane, with an
error that says why; the other lanes carry on. When a step **fails, times out, is blocked or errors**, the lane puts
an **AI marker** into its capture, exactly like pressing *Mark issue* yourself: a note with the action, the expected
result, the failed checks and the judge's verdict, the step's screenshot and the log around it. Live views keep a bounded recent window; saved
activity and evidence remain available to reports and export.

</details>

### Issues

A step set to *Create issue, continue* gets a **draft issue** as soon as it fails; any failing step can also
**Create issue…**. A draft is built only from what the run recorded — a title, the steps to reproduce (setup
plus the case's steps up to the failing one), expected and actual, the judge's notes, a severity and labels,
the environment, and selectable evidence. The first item is the **capture archive**, ticked by default: the whole
recording of the lane (all of the log, the whole video, audio and the notes with every AI marker) as the same ZIP
*Save ZIP* writes, exported when you create or send the issue (with progress; it needs free disk space, and you can
untick it). Open it later with *Bug report / archive* on the home screen to see the log, the video and the markers at
the failure. The single files (screenshot, golden screenshot, log range, judge verdict, transcript) stay available;
only the screenshot and the judge verdict are ticked by default. A tracker agent is told where the archive is, but
never sent its contents. Review and edit it, tick the
evidence you want, then **Send to**:

| Destination | What happens |
|---|---|
| **Local** | The issue stays in Indagium under **Tests → Issues** |
| **Notes** | A note with the issue and the step's screenshot is added to the log tab of that lane |
| **Markdown** | The issue is copied to the clipboard as Markdown |
| **Tracker** | An AI agent files it in your issue tracker (below) |

<details>
<summary><b>Delete issues, cut a clip, or collect a bug report</b></summary>

**Tests → Issues** has a **Delete…** button next to **Edit…**, a **⋯ → Delete…** on every row, and a header **⋯ → Delete N shown
issues…** that deletes everything the search box shows (it asks first and states the count).

Tick **Link to case and re-check on next run** and a later run of that case marks the issue **still failing** or **passing now**.

From an issue created by a run, **Export step clip** starts with the failed-step interval plus five seconds on
each side, clamped to actual video coverage. Review or adjust the exported bounds; the original recording stays
available. **Collect Android bugreport** is a separate, explicit action for the source device. It shows progress,
can be cancelled, and stops after five minutes. A successful archive is added to the attachment checklist without
being sent automatically. The configured tracker name and endpoint are shown before delivery.

</details>

### Filing issues in your tracker

Indagium does not know any tracker's API. Instead you point it at **your tracker's MCP server** and tell an
AI profile how to file an issue:

1. **Settings → Issue tracker.** Turn it on, give it a name, and enter the tracker's **MCP URL** (`https://…`).
2. Set the **Authentication header** (default `Authorization` with a `Bearer ` prefix; leave blank for none) and
   paste the **Access token**, then **Save token**. The token goes into your **operating-system keychain**
   (macOS Keychain, Windows Credential Manager, Linux Secret Service via `secret-tool`) and nowhere else — not
   settings, notes, runs, issues or transcripts. If the keychain cannot be used, Settings says the token is
   **kept for this session only**.
3. Choose the **issue agent profile** (any AI profile, including Claude Code or Codex) and write the **prompt**:
   the project, issue type, labels and how to map the fields.
4. **Test connection** lists the tracker's tools.

When you press **Create in <tracker>**, the profile calls the tracker's tools to create exactly one issue
and Indagium records its URL and key. The agent talks to the tracker **through Indagium**, so the token never
reaches the AI model or its process. The issue text and the evidence it uploads are visible to that AI profile
and are sent to the tracker, so the dialog says so first. An issue that was already created is not sent again
unless you ask for another one.

### Keeping a recording's evidence

By default a recording's screenshots, screen readings and video are temporary: applying the steps deletes them. Turn on
**Settings → Test runs → Keep recording evidence with recorded cases** and applying a recording also saves that evidence in
the **Test suites folder** (under `assets/<suite>/recordings/`), so the full **Rewrite with AI** can be run again later.

<details>
<summary><b>Reopening, privacy, size and copies</b></summary>

- **Reopen:** on a case with saved evidence, press **Rewrite with AI from saved recording** (several saved recordings are
  numbered). It opens the normal review, with no device needed: rewrite, edit, reorder and apply work as for a new recording.
  **Discard** leaves the saved files untouched.
- **Apply replaces:** applying a reopened recording replaces the steps it made before, in place. If you deleted or moved those
  steps, Indagium says why it cannot tell which to replace and offers **Insert as new steps** (the old steps stay).
- **Privacy:** if a password was typed while recording, **no video is saved** and the screenshots and screen text from the time
  a password could be on screen are left out (the file says so, and the review shows a note). The typed text itself is always hidden.
- **Size:** one recording takes at most 200 MB. Over that, the video is left out first (with a warning), then the screenshots.
- **Copies and exports:** duplicating a case or suite, and exporting or importing a suite, never carry the evidence; deleting a
  case or suite deletes its saved recordings. Settings → Test runs shows the disk the saved recordings use and **Delete stored recording
  evidence** (after a confirmation) removes them all.

</details>

### Editions and limits

The **Free** edition allows **1 suite with 5 cases**. Everything past the limit (in the order you keep them) is
**locked**: you can still read, export, delete and reorder it — reordering is how you choose which entries are
active — but not edit, run or duplicate it, and nothing is ever deleted. Importing a suite with more than 5
cases works; the extra cases arrive locked. Of the **Grand Trace Analyzer** special themes, Free has the first one,
and of the **Interactive** ones **Football**; the others are shown with a lock. Premium and Friends & Family have no limits, and so does a
default build. To try the Free limits on your own build, start it with `-Dindagium.edition=free` (or the
environment variable `INDAGIUM_EDITION=free`); *Settings → About* can switch the edition at runtime in an
unpackaged build or with `-Dindagium.dev=true`.

### From an MCP client

Everything above — authoring previews, script import/schema/usage, runs and comparisons, report export, and issue
evidence — is also available through shared MCP services; see [mcp/AVAILABLE_METHODS.md](mcp/AVAILABLE_METHODS.md#ai-test-suites).
An external client asks for approval for each MCP operation whose catalog marks it as confirmation-required or
per-call gated, including script execution, test runs, recording start and reopening a saved recording, report/evidence export and tracker delivery.
Drafting with a remote provider also discloses the selected profile and bounded suite/case context before approval.

---

## Related documents

- [SAAD.md](SAAD.md) — architecture and design.
- [mcp/README.md](mcp/README.md) — connecting an external MCP client.
- [mcp/AVAILABLE_METHODS.md](mcp/AVAILABLE_METHODS.md) — automation tool reference.
- [mcp/ANALYSIS_PLAYBOOK.md](mcp/ANALYSIS_PLAYBOOK.md) — prompt patterns.
