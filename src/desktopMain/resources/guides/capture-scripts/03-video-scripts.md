# Video scripts

A video script records a picture of the target while the log is captured: a camera, a capture card, a network stream from the target, or this computer's screen. Indagium keeps the video in sync with the rows, shows it live in the **Video** tile while the capture runs and saves it with the recording.

Set it up under **Video capture** in the capture launcher with **Add video configuration…**:

- **Video script:** your script, plus any **Script parameters** it needs (such as a stream URL).
- **Video format:** **MKV** or **MP4**. Choose MKV: it can be shown live while it is being written, and a recording that is cut off stays readable. An MP4 is only readable after the recorder finishes cleanly.
- **Stop input:** the line written to the script when the capture stops. The default `q` stops FFmpeg.

## The contract

- Indagium passes **`--output=<file>`**. Record to exactly that file. The name `output` is reserved, so don't use it for your own parameters.
- **Keep running** until the recording is finished. When the script ends, the video ends.
- **On Stop**, Indagium writes the **Stop input** line to the script's stdin, closes stdin, and allows up to 5 seconds to finish. If your recorder stops when stdin closes, leave Stop input empty.
- **On Windows**, the script and every process it started must exit within that time for Indagium to confirm and attach the video. If Stop times out, Indagium terminates the remaining capture processes and leaves any partial video in the capture folder. Start shared helpers such as the adb server before launching the capture so they can keep running.
- **stdout is ignored.** Write errors to stderr. A non-zero exit code is reported with what the script wrote there.
- **Sync (optional, recommended):** the environment variable `INDAGIUM_VIDEO_START_TIME_FILE` names a file. Write the UTC Unix time in milliseconds of the first recorded frame to it, for example `1764670000123`. Without it, Indagium assumes that the video starts when the script starts, which is usually a little early. You can still fix it by hand: right-click a row and choose **Video → Link to …** at the matching video moment.
- **When you record a stream,** let FFmpeg read long enough at the start to see a keyframe: `-analyzeduration` (in microseconds) must be longer than the stream's keyframe interval. The examples use 2 seconds. With a shorter value FFmpeg can start without knowing the picture size and then never write the file.
- **For a live picture,** write MKV and flush it often. With FFmpeg: `-flush_packets 1 -cluster_time_limit 200 -cluster_size_limit 262144`. Also make sure there is a keyframe at least every few seconds (`-g` when you encode).

Sound in the recording is kept: copy or record an audio track into the same file and it plays with the video.

## Example: record a network stream (sh)

The simplest video script records a stream the target already sends, such as RTSP, UDP or HTTP, without re-encoding it. Video format: MKV. Parameter: `url`, required, such as `rtsp://10.0.0.5:8554/screen`. Needs `ffmpeg`.

```sh record-stream.sh
#!/bin/sh
# Records a network stream into Indagium's --output file, video and audio as they are.
for arg; do
  case $arg in
    --output=*) output=${arg#*=} ;;
    --url=*) url=${arg#*=} ;;
  esac
done
[ -n "$url" ] || { echo "Missing --url" >&2; exit 2; }
# exec: ffmpeg takes over this process, so the "q" Indagium writes on Stop reaches it.
exec ffmpeg -hide_banner -loglevel warning -fflags nobuffer -probesize 2000000 -analyzeduration 2000000 -i "$url" \
  -map 0:v -map '0:a?' -c copy \
  -flush_packets 1 -cluster_time_limit 200 -cluster_size_limit 262144 \
  -y "$output"
```

This one doesn't report the first frame's time, so sync starts from the launch time. The next example does.

## Example: screen or stream, with exact sync (Python, any platform)

This script records either this computer's screen or a stream URL, and writes the time of the first recorded frame. It works on macOS, Windows and Linux.

Video format: MKV. Parameters, all optional:

- `source`: `screen` (the default) or an FFmpeg input such as a stream URL.
- `fps`: frames per second (default 30).
- `screen`: on macOS, the screen's device number (default 1). List the devices with `ffmpeg -f avfoundation -list_devices true -i ""`.

On macOS, the first screen recording asks for permission for **Indagium** in System Settings → Privacy & Security → Screen Recording.

```python record-video.py
#!/usr/bin/env python3
"""Indagium video script: records the screen or a stream with ffmpeg and reports the first frame's time.

Parameters: --source=screen|<ffmpeg input>, --fps=<frames per second>, --screen=<macOS screen device number>.
"""
import os
import platform
import subprocess
import sys
import time

options = dict(a[2:].split("=", 1) for a in sys.argv[1:] if a.startswith("--") and "=" in a)
output = options["output"]  # always passed by Indagium
source = options.get("source", "screen")
fps = options.get("fps", "30")

if source == "screen":
    system = platform.system()
    if system == "Darwin":
        grab = ["-f", "avfoundation", "-capture_cursor", "1", "-framerate", fps, "-i", options.get("screen", "1") + ":none"]
    elif system == "Windows":
        grab = ["-f", "gdigrab", "-framerate", fps, "-i", "desktop"]
    else:
        grab = ["-f", "x11grab", "-framerate", fps, "-i", os.environ.get("DISPLAY", ":0")]
    # Encode quickly, with a keyframe every second so the live picture can start at once.
    encode = ["-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency", "-pix_fmt", "yuv420p", "-g", fps]
else:
    # Join a live stream quickly: no input buffering, and a probe that covers at least one keyframe interval.
    grab = ["-fflags", "nobuffer", "-probesize", "2000000", "-analyzeduration", "2000000", "-i", source]
    encode = ["-map", "0:v", "-map", "0:a?", "-c", "copy"]
live = ["-flush_packets", "1", "-cluster_time_limit", "200", "-cluster_size_limit", "262144"] if output.endswith(".mkv") else []

# stdin is inherited, so the "q" Indagium writes on Stop reaches ffmpeg. Progress comes on stdout.
ffmpeg = subprocess.Popen(
    ["ffmpeg", "-hide_banner", "-loglevel", "warning", "-nostats", "-progress", "pipe:1", "-stats_period", "0.1",
     *grab, *encode, *live, "-y", output],
    stdout=subprocess.PIPE, text=True,
)
start_file = os.environ.get("INDAGIUM_VIDEO_START_TIME_FILE")
reported = False
for line in ffmpeg.stdout:
    key, _, value = line.strip().partition("=")
    if reported or key != "frame" or not value.isdigit() or int(value) == 0:
        continue
    reported = True
    # The newest frame was recorded about now, and the first one (frames - 1) frame intervals earlier.
    first_frame_ms = int(time.time() * 1000 - (int(value) - 1) * 1000 / float(fps))
    if start_file:
        with open(start_file, "w") as handle:
            handle.write(str(first_frame_ms))
sys.exit(ffmpeg.wait())
```

Want the screen with sound? On macOS, give the audio device after the colon, for example `1:0` instead of `1:none`, and add `-c:a aac` to `encode`.

## Example: a USB camera or capture card

Replace the `grab` list in the Python script with your device:

| System | Input |
|---|---|
| macOS | `-f avfoundation -framerate 30 -i "0:none"` (device numbers from `-list_devices true`) |
| Linux | `-f v4l2 -framerate 30 -i /dev/video0` |
| Windows | `-f dshow -i video="USB Video Device"` (names from `ffmpeg -list_devices true -f dshow -i dummy`) |
