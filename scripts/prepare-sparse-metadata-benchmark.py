#!/usr/bin/env python3
"""Generate ignored, deterministic million-row metadata fixtures (requires local ffmpeg)."""

import datetime
import json
import pathlib
import subprocess
import time


def main():
    root = pathlib.Path(__file__).resolve().parents[1]
    target = root / "build/verification/sparse-metadata/baseline"
    target.mkdir(parents=True, exist_ok=True)
    (target.parent / "benchmark.init.gradle.kts").write_text(
        'allprojects { tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach { maxHeapSize = "4g" } }\n'
    )
    started = time.perf_counter()
    rows = 1_000_000
    clock = datetime.datetime(2026, 10, 21, 12)
    log_path = target / "logcat.log"
    with log_path.open("wb") as log:
        for ordinal in range(1, rows + 1):
            elapsed = ordinal - 1
            timestamp = clock + datetime.timedelta(milliseconds=elapsed)
            prefix = timestamp.strftime("%m-%d %H:%M:%S.") + f"{timestamp.microsecond // 1000:03}"
            line = (
                f"{prefix}  1234  5678 I CaptureBench: row={ordinal:07} view={ordinal % 173:03} status=ready "
                "text=Representative scrolling application log message with stable capture timestamps\n"
            ).encode()
            log.write(line)
    generation_seconds = time.perf_counter() - started
    video_path = target / "screen.mkv"
    subprocess.run(
        ["ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "color=c=gray:s=64x64:r=1",
         "-t", "1000", "-c:v", "libx264", "-preset", "ultrafast", "-crf", "28", "-g", "2", str(video_path)],
        check=True,
    )
    metrics = {
        "rows": rows, "duration_ms": rows, "log_bytes": log_path.stat().st_size,
        "video_bytes": video_path.stat().st_size,
        "fixture_generation_seconds": round(generation_seconds, 3),
        "note": "Synthetic stable-clock logs and tiny video: metadata benchmark only.",
    }
    (target / "metrics.json").write_text(json.dumps(metrics, indent=2) + "\n")
    print(json.dumps(metrics, indent=2))


if __name__ == "__main__":
    main()
