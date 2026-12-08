---
name: perf-review-indagium
description: Review Indagium's performance and resource usage against the last release. It benchmarks every log format (parse time, allocation, retained heap, analysis and filter time) on HEAD against the release tag, then reviews the code added since that tag for CPU, memory, thread and disk waste. Use it when asked for a performance or resource review, before a release, or when a change might cost speed or RAM.
---

# Performance and resource review

This review has two halves: a benchmark that compares HEAD with the last release, and a code review of what changed since that release. The result is a report. Do not change product code unless the user asks after reading it.

Read `CLAUDE.md` first. These project rules apply here too:
- Use `./gradlew --no-daemon`, and never mix it with the IDEA build.
- Use synthetic fixtures only. Never open real logs, captures or videos without the user's approval.
- Watch long Gradle runs for hangs.
- The RAM direction: never trade speed for memory, and fix only waste nobody needs. The real workload is a ZIP plus video at 500k–3M rows.

## 1. Scope

- **Baseline:** the last release tag, `git describe --tags --abbrev=0 --match 'v*'`. Use the tag the user names instead, if they name one.
- **What changed:** list the changed product files by size with `git diff --stat <tag> HEAD -- src/desktopMain`. The large new and changed files are the code-review list for step 3.
- **Engine changes:** check whether the engine changed at all. Run `git diff --stat <tag> HEAD -- src/desktopMain/kotlin/com/indagium/utils src/desktopMain/kotlin/com/indagium/model` and look at `LogEntry` in particular. If nothing changed there, the benchmark should show noise only; say so before you run it.

## 2. Benchmark: HEAD against the release

The harness is `references/ProfileFormatsPerfHarness.kt.txt` in this skill. It is a JUnit test that does nothing unless `INDAGIUM_PROFILE_BENCH` names an output folder.
- **Cases:** it writes synthetic fixtures for each format. The default is 200k rows, set by `INDAGIUM_PROFILE_BENCH_ROWS`; metadata-json uses half of that. `INDAGIUM_PROFILE_BENCH_ONLY=logcat,csv` limits the cases.
- **Output:** a CSV line per case with these columns: case, detected, rows, fileMB, parseMs, parseAllocMB, retainedMB, bytesPerRow, analysisMs, mkTabMs, tabRetainedMB, itemsMs, kwFilterMs, kwHits.

Steps:
1. **Make a baseline worktree.** Create a detached worktree of the tag in the scratchpad, never inside the repo: `git worktree add --detach <scratch>/base-wt <tag>`. It is a temporary scratch copy, not a branch, so no branch question is needed.
2. **Copy the harness in.** Copy it as `src/desktopTest/kotlin/com/indagium/ProfileFormatsPerfHarness.kt` into both the main checkout and the worktree. If it does not compile at the old tag because an API was renamed, adapt only the worktree's copy, keep the same cases, and say so in the report. Before v1.10, for example, the parser entry point was `parseLogFileResult`, not `parseLogFileResultWithProfiles`.
3. **Run four times, alternating:** base, HEAD, base, HEAD. Alternating spreads machine noise (thermal state, other load) over both sides. Run it as one background command and wait for its completion notification:
   ```bash
   S=<scratch>; for step in "base:$S/base-wt" "HEAD:$PWD" "base:$S/base-wt" "HEAD:$PWD"; do
     name=${step%%:*}; tree=${step#*:}; echo "== $name"
     (cd "$tree" && INDAGIUM_PROFILE_BENCH=$S/bench-$name ./gradlew desktopTest --rerun --no-daemon \
       --tests "com.indagium.ProfileFormatsPerfHarness" -i 2>&1 | grep -E "PROFILE_BENCH|BUILD F|^e: " | sed 's/^ *PROFILE_BENCH //')
   done > $S/bench-alternating.txt 2>&1
   ```
   - `--rerun` is required; otherwise Gradle skips the test as up to date.
   - Each run takes a few minutes, most of it compiling. Close the app or leave it idle during the runs, and start no other CPU-heavy work, including other Gradle builds, until the four runs end.
4. **Compare per case and per column.**
   - Times: count a difference only when both HEAD values fall outside the spread of both base values and differ by more than about 10%.
   - Allocation and retained heap are nearly deterministic: a difference over about 2% that repeats in both HEAD runs is real. A one-off jump in a single run is JIT variance.
   - Investigate any real regression down to the commit and code that caused it.
5. **Save the numbers.** Write the raw output to `temp_visuals_not_for_git/profile-bench/results-<date>-<tag>-vs-head-<rows>.txt`. Older results in that folder make useful baselines too.

## 3. Code review for resource waste

Read the code changed since the tag, with the largest new files first: capture, video, tailing, lanes, and anything that runs per row, batch, frame or poll. For each path, find what it costs per unit of work and how often it runs. Check these:

- **Per-batch work on live paths.** Tail and capture appends must cost O(batch), not O(rows):
  - no copy of `logData`;
  - no full rescan, regroup or re-sort per batch;
  - no derived map rebuilt from scratch.
- **The UI thread:**
  - no disk IO in composition;
  - no `remember(..., tab.logData)` that scans every row while rows keep arriving;
  - no blocking waits on the EDT (see the CLAUDE.md lifecycle rules).
- **Polling loops.** Note each loop's interval and what each poll does. A poll must read incrementally from a cursor, never re-read or re-parse the whole file. Each loop must stop when its owner stops.
- **Threads and processes.** Count how many are made per tab, capture, action or step. They must be bounded and closed or joined on stop. Watch for one process spawned per tiny action without a queue.
- **Per-frame and per-packet cost in video and audio paths:**
  - how many full-frame copies are made per frame;
  - arrays of 1 MB or more allocated per frame (G1 treats them as humongous);
  - native Skia or FFmpeg memory that waits for GC;
  - decoding and converting frames that nobody displays.
- **Whole-file reads.** `readBytes()`, `readText()` or a whole parse where a stream or a range would do. Size it at 3M rows and multi-GB video.
- **Small writes.** `flush()` or fsync after every tiny write on a hot path, and unbuffered streams.
- **Leaks.** Maps, caches, listeners and leases keyed by a tab or capture id that are never removed when the tab or capture closes. Previews or decoders left running after their last holder leaves.
- **FFmpeg.** Every new `org.bytedeco` entry point calls `awaitFfmpegNatives()`, and every grabber open goes through the decoder guard. `NativeLoadGuardTest` fails on a missing call, but the review should still mention one.

Record what checked out as well as what did not, so the report shows what the review covered.

## 4. Measure what looks costly

Back every finding you can with a number.
- **Allocation that follows from sizes:** compute it, for example `width × height × 4` bytes per copy × copies per frame × fps.
- **Anything else:** write a temporary harness test that does nothing unless an environment variable is set.
- **Fixtures:** synthetic only. Generate them in the test, or for video with `ffmpeg -f lavfi -i testsrc2=size=1280x720:rate=30 -t 300 -c:v libx264 -preset ultrafast -b:v 8M out.mkv` in the scratchpad.
- **Cleanup:** delete the temporary harness from `src/` when the measurement is done.

## 5. Report

- **Benchmark table:** each format with base and HEAD values for parse ms, parse allocation MB, retained MB and keyword-filter ms, both runs each. Then one sentence: a regression or noise.
- **Findings, most severe first.** For each finding give:
  - its severity: Medium, Low, or no action needed;
  - the path and file;
  - the cost, with its number;
  - when it happens;
  - the proposed fix.

  Name anything already there before the tag as already there, not as new.
- **What checked out:** one short list.
- **What was not measured or covered.**
- **Fixes:** ask whether to fix the findings. Make no product change until the user agrees.

## 6. Cleanup

- Delete `src/desktopTest/kotlin/com/indagium/ProfileFormatsPerfHarness.kt` and any other temporary harness from the main checkout.
- Remove the worktree with `git worktree remove --force <scratch>/base-wt`, then run `git worktree prune`.
- Confirm that `git status --short` shows only what was there before the review.
