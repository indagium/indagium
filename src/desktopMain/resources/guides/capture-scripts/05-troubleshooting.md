# Troubleshooting

## The script is not found, or a command inside it is not found

Indagium starts scripts with its own environment. On macOS, an app opened from the Dock or Finder gets a short `PATH` without `/opt/homebrew/bin` or `/usr/local/bin`. A script that works in your terminal can then fail with `ffmpeg: not found` or `adb: command not found`.

Fix it at the top of the script:

```sh
export PATH="/opt/homebrew/bin:/usr/local/bin:$PATH"
```

Or call the tool by its full path, such as `/opt/homebrew/bin/ffmpeg`. `command -v ffmpeg` in a terminal shows where it is.

## "Permission denied"

A file without a known extension (`.sh`, `.py`, `.ps1`) is run directly and must be executable:

```sh
chmod +x my-script
```

It also needs a first line naming its interpreter, such as `#!/bin/sh` or `#!/usr/bin/env python3`.

## Rows appear in bursts, or only when the capture stops

The script buffers its output. Make it write each line at once:

| Language | Fix |
|---|---|
| Python | `print(..., flush=True)`, or start it with `python3 -u` in **Interpreter (optional)** |
| sh with `grep` | `grep --line-buffered` |
| sh with `sed` | `sed -u` (GNU) or `sed -l` (macOS) |
| Any command | `stdbuf -oL command` (Linux) |

With the **DLT** and **Metadata JSON** log profiles, rows always load when the capture ends.

## "Capture script exited with code N"

The log script ended with an error. The text after it is what the script wrote to stderr. Run the script in a terminal with the same parameters to see the whole output.

## The script needs a password

Scripts can't answer prompts: stdin is closed for log and control scripts. Set up key-based login beforehand (`ssh-copy-id user@target`), and use `ssh -o BatchMode=yes` so that a missing key fails at once instead of waiting.

## "No video yet" or "Video script stopped"

The Video tile says so when the video script has written nothing for 10 seconds, or when it ended before Stop. The tile shows the end of what the script wrote to stderr, and the app log keeps it.

- **Recording a stream with FFmpeg:** if the probe at the start is shorter than the stream's keyframe interval, FFmpeg can start without knowing the picture size and never write anything. Use `-analyzeduration 2000000 -probesize 2000000` or more (see **Video scripts**).
- **Anything else:** run the script in a terminal with the same parameters and an `--output=` file, and watch what it prints.

## The video is not shown live

- Choose **MKV** as the **Video format**.
- Flush the file often: `-flush_packets 1 -cluster_time_limit 200 -cluster_size_limit 262144` with FFmpeg.
- Make sure keyframes come often. When encoding, `-g` set to the frame rate gives one per second.

The recording is still saved when the live picture is missing.

## The video is a few seconds off

Write the first frame's time to `INDAGIUM_VIDEO_START_TIME_FILE` (see **Video scripts**). Without it, Indagium uses the time the script started, and joining a stream can take a second or more. To fix a recording you already have, pause the video where a row's event is visible, right-click that row and choose **Video → Link to …**.

## The MP4 file is broken

An MP4 is only complete when the recorder finishes cleanly. Keep **Stop input** as `q` for FFmpeg, and make sure `q` reaches FFmpeg: use `exec ffmpeg …` in sh, or let FFmpeg inherit stdin in Python. Or switch to **MKV**.

## Taps land in the wrong place

The `screen` size in `describe` must be the coordinate space your target expects for touches. The video must show the same area of the screen, without black bars or cropping.

## "The control script is still busy."

Actions run one at a time, and each one waits for the previous one. A slow action, such as a screenshot over a slow link, holds up the rest. Make actions return as soon as the target has accepted them. Raise **Timeout per action (seconds)** only for actions that really take long.

## The AI cannot control the target

The capture needs a control script, and its `describe` must list the actions. The first time, the AI asks you to approve device control for the recording.
