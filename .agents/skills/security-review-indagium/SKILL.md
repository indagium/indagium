---
name: security-review-indagium
description: Check the latest security news and known vulnerabilities (CVEs and advisories for the bundled Java runtime, FFmpeg, whisper.cpp, scrcpy, Ktor, Jackson, Commons Compress and every other dependency) and judge whether each one affects Indagium. For each it decides whether the vulnerable code ships, whether its version is affected, and whether Indagium can reach it. Use it when asked for a security or vulnerability review, when the user mentions a vulnerability they read about, or before a release.
---

# Security review: known vulnerabilities

The question for every finding is: **does this affect Indagium as shipped, and how would an attacker reach it?** A CVE in a library is not yet a problem for the app. Most findings fail one of three tests:
- the code does not ship;
- the shipped version is not affected;
- Indagium never reaches the vulnerable code.

Answer each with evidence from the code, then fix only what is real, and only when the user agrees.

There are two modes:
- **One item:** the user names a vulnerability, advisory or news article. Assess that one (steps 3–5) and say whether a full sweep is worth running too.
- **Full sweep:** run every step below.

Read `CLAUDE.md` and `docs/SAAD.md` §18 (security considerations) first. Rules:
- **Data sent to services:** send only public component names and versions to vulnerability databases. Never project paths, code, log content or user data.
- **Synthetic data only.** Never open real logs or captures to test a finding; build a synthetic reproducer.
- **The repository is public.** Never write an unfixed, reachable finding into a commit message, issue, PR, release note or tracked file before its fix ships. Keep review notes in the gitignored `temp_visuals_not_for_git/security-review/`. After a fix ships, documenting it is fine: `docs/SAAD.md` names the CVEs that the FFmpeg decoder guard blocks.

## 1. Inventory: what ships

Read the versions from the build, never from memory:

| Component | Where the version is | Ships? |
|---|---|---|
| Java runtime (Eclipse Temurin, jlinked into every installer) | `.github/workflows/build.yml` `java-version`, `docs/legal/binary-licensing.md` | yes; modules listed in `build.gradle.kts` `modules(...)` |
| FFmpeg (JavaCPP/JavaCV natives) | `gradle.lockfile`: `org.bytedeco:ffmpeg:<ffmpeg>-<javacpp>` | yes, host OS only |
| Skia (skiko, Compose rendering) | `gradle.lockfile`: `org.jetbrains.skiko:*` | yes |
| whisper.cpp (dictation, statically linked into the app's JNI bridge) | `native/whisper/CMakeLists.txt` `WHISPER_CPP_URL` | yes |
| scrcpy server (pushed to the Android device by the embedded mirror) | `src/desktopMain/resources/scrcpy/scrcpy-server.properties` | yes, runs on the device |
| zstd (zstd-jni native), xz | `gradle.lockfile` | yes |
| Every Maven library, direct and transitive | `gradle.lockfile`; `desktopRuntimeClasspath` means it ships | see the lockfile |
| Build, lint and test tools (detekt, ktlint, kover, PlantUML in tests) | `build.gradle.kts`, `gradle.lockfile` | no; only a supply-chain risk to CI |
| adb, user capture scripts, Codex and Claude Code CLIs | installed by the user | no; Indagium only starts them |

Also note how each is built: the per-OS natives (SAAD §20.2), the macOS app being unsigned, and pinned checksums (scrcpy, whisper.cpp).

## 2. Collect advisories and news

Collect everything published since the last review, or the last 6 months on a first run. Earlier review notes live in `temp_visuals_not_for_git/security-review/`.

- **Maven dependencies:** run `python3 -I .agents/skills/security-review-indagium/scripts/osv_scan.py gradle.lockfile`.
  - It queries OSV.dev for every locked dependency and prints a table with ships or build/test only, advisory, CVE, severity, fixed versions and summary.
  - Show which direct dependency pulls in a transitive one with `./gradlew dependencies --configuration desktopRuntimeClasspath --no-daemon`.
- **FFmpeg:**
  - the NVD API: `curl -s "https://services.nvd.nist.gov/rest/json/cves/2.0?keywordSearch=FFmpeg&pubStartDate=<ISO>&pubEndDate=<ISO>"`. The date range is at most 120 days per query, so page through longer ranges.
  - `https://ffmpeg.org/security.html`.
  - which bytedeco/JavaCV release ships which FFmpeg: `https://github.com/bytedeco/javacpp-presets/releases`.
- **Java runtime:**
  - Oracle Critical Patch Updates, which come quarterly on the third Tuesday of January, April, July and October;
  - `https://openjdk.org/groups/vulnerability/advisories/`;
  - Adoptium release notes and security advisories for the latest Temurin 21 update, compared with the pinned one.
- **whisper.cpp, scrcpy, Ktor, the MCP Kotlin SDK, skiko/Skia:** each project's GitHub security advisories and releases, for example `gh api repos/ggml-org/whisper.cpp/security-advisories` and `gh api repos/ktorio/ktor/security-advisories`. Skia bugs usually show up as Chrome CVEs naming Skia.
- **News:** web-search each core component with the current month and year ("FFmpeg vulnerability", "Java vulnerability", "OpenJDK CVE", "whisper.cpp CVE", "Ktor CVE", "commons-compress CVE", "zstd CVE", "xz CVE"). This catches named vulnerabilities and write-ups before the databases list them.

Drop findings that are already recorded as handled in earlier notes, unless they have changed since.

## 3. Is it affected?

For each finding, in this order:
1. **Does the component ship?** A build-, lint- or test-only dependency is a CI supply-chain question, not an app vulnerability. Note it and move on.
2. **Is the version affected?** Compare the shipped version with the affected range.
   - Watch for vendor versions: Temurin `21.0.x.y+b`, and bytedeco `<ffmpeg>-<javacpp>`, where the FFmpeg part is what counts.
   - Watch for backported fixes.
   - "Fixed in 9.0 only" means every 8.x is affected.
3. **Is the vulnerable code reached?** Name the class, function, demuxer, decoder, protocol or JDK module the advisory names, then search for it in `src/desktopMain`:
   - **Libraries:** does Indagium call the vulnerable API, directly or through a dependency? Jackson databind polymorphic typing, for example, matters only if something deserializes untrusted JSON with default typing on.
   - **FFmpeg:** which demuxers, decoders and protocols a file can reach. `video/FfmpegDecoderGuard.kt` sets `codec_whitelist` (every decoder except the blocked ones); check whether a format or protocol whitelist exists too.
   - **The JDK:** is the affected module in the jlinked runtime, and is it used (TLS and HTTPS to LLM providers and GitHub, ImageIO for PNG screenshots, `jdk.httpserver`, and so on)?
4. **Who controls the input?** Rank the attack surfaces, most exposed first:
   - **Untrusted files the user opens:** log files of any format, bug-report archives (zip, 7z, tar, gz, xz, zstd), videos and anything inside archives, DLT binaries, `.ind` capture archives, JSON. These are the most exposed, because users open what other people send them.
   - **Network:**
     - the MCP/REST control server: Ktor CIO, loopback only, off by default;
     - DLT TCP to a host the user typed in;
     - LLM provider and GitHub update HTTPS;
     - the issue-tracker MCP client.
   - **Device output:** adb, the scrcpy stream, script output, screenshots.
   - **The user's own machine:** settings, scripts, the keychain. An attacker here already has the user's rights.
5. **Mitigations already in place:**
   - the decoder guard;
   - archive budgets (`BoundedInputStream`, entry limits);
   - regex budgets;
   - loopback-only, off by default;
   - pinned checksums.

   Say whether each one actually blocks this specific path.

When reachability is unclear, build a small synthetic reproducer in a temporary test, run it against the shipped component, then delete it. This works for, say, a crafted file that FFmpeg or commons-compress must parse.

## 4. Verdict and fix

Give each finding one verdict:
- **Affected and reachable:** a real exposure. Severity is in Indagium's context: what the attacker needs, for example "the user opens a crafted AVI", and what they get (crash, memory corruption, file read, code execution).
- **Affected, not reachable:** the vulnerable code ships, but no input reaches it. Upgrade when convenient, and say what would make it reachable.
- **Not affected:** wrong version, not shipped, or the feature is not built in.

Fix options, from best to worst:
1. Upgrade the component. Check that the upgrade exists for every platform build; bytedeco and Temurin publish per OS.
2. Turn the vulnerable feature off in configuration: a decoder, format or protocol whitelist, a parser option, or a dependency exclusion when nothing uses the module.
3. Add a code-level guard with a test that fails without it.

Changing the bundled runtime or natives affects licensing evidence (`docs/legal/`), packaging and the release notes. Say so in the proposal.

## 5. Report

- **Inventory:** each shipped component with its version, and where a newer patched release exists, that release.
- **Findings, most serious first,** one table with these columns:
  - component and version;
  - advisory or CVE, with a link;
  - verdict;
  - attack path in Indagium, with files;
  - existing mitigation;
  - proposed fix.
- **Not affected and build-only findings:** a short grouped list, so the user sees they were checked.
- **Sources checked,** with dates, and anything that could not be checked.
- **Notes:** save the review to `temp_visuals_not_for_git/security-review/<YYYY-MM-DD>.md` (gitignored). Record the verdicts there so the next review skips what is settled.
- **Fixes:** ask whether to fix the findings. Make no dependency or code change until the user agrees, and keep fixes on the current branch.
