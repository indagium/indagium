# Control scripts

A control script lets Indagium operate the target: tap and swipe on its screen, press its hard keys, type text and take screenshots. You can use it yourself in the **Video** tile, and the AI assistant can use it to test the target, just as it does with an Android device. Indagium doesn't need to know how your target is reached. The script does that: adb, VNC, a serial console, a test bench API, a remote-control port.

Set it up under **Control script** in the capture launcher with **Add control script…**. The dialog has a **Test** button that runs `describe` and shows what the script answered.

While the capture runs, in the **Video** tile:

- **click** the picture to tap;
- **drag** to swipe;
- use the **key bar** for the keys the script offers;
- type into the **text row** and send it.

The AI uses the same actions after you approve device control for the recording.

## The contract

Indagium runs the script **once per action**, with `--action=<name>`, the action's values and your configuration's own parameters. Actions run one at a time, in order. Up to 8 can wait in line; more are refused with "The control script is still busy."

| Action | Arguments | What the script does |
|---|---|---|
| `describe` | none | Prints what it can do as JSON (see below) |
| `tap` | `--x=` `--y=` | Taps the point |
| `swipe` | `--x1=` `--y1=` `--x2=` `--y2=` `--duration-ms=` | Swipes from the first point to the second in that time |
| `key` | `--key=` | Presses the key: one of the names `describe` listed |
| `text` | `--text=` | Types the text: 1 to 500 characters, without line breaks, tabs or other control characters |
| `screenshot` | `--output=` | Writes a PNG or JPEG of the screen to that file |

Coordinates are whole numbers in the **screen size `describe` reports**, with 0,0 at the top left. Indagium converts a click on the video picture to that size, so the video and the screen may have different resolutions. They must show the same area, though.

- **Exit 0** means the action was done. Any other exit code is a failure, and Indagium shows what the script wrote to stderr (or, if stderr is empty, stdout).
- **Timeout per action (seconds)** (default 10, at most 120): a run that takes longer is ended along with every process it started.
- Your own parameters can't use the reserved names `action`, `x`, `y`, `x1`, `y1`, `x2`, `y2`, `duration-ms`, `key`, `text` and `output`.

### What `describe` prints

One JSON object on stdout:

```json
{"screen": [1280, 720], "keys": ["HOME", "BACK", "VOLUME_UP", "VOLUME_DOWN"], "actions": ["tap", "swipe", "key", "text", "screenshot"]}
```

- `actions`: the actions the script supports. List only those that work.
- `screen`: `[width, height]` of the coordinate space. Required when `tap` or `swipe` is listed.
- `keys`: the key names, written with `A-Z`, `0-9` and `_` (up to 32 characters, at most 64 keys). Required when `key` is listed, and may be empty. Use the names your target knows. `HOME`, `BACK`, `MENU`, `POWER`, `VOLUME_UP` and `VOLUME_DOWN` are the usual ones.
- `screenshot` is optional. Without it, Indagium and the AI use the newest frame of the live video.

`describe` runs when the capture starts, so it may ask the target for its screen size.

## Example: a template for any transport (sh)

Copy it and fill in the `send` function and the commands for your target. As written, it sends text commands to a TCP port with `nc`.

```sh control-template.sh
#!/bin/sh
# Indagium control script template. Parameters: --host=<target address> --port=<remote-control port>.
for arg; do
  case $arg in
    --action=*) action=${arg#*=} ;;
    --host=*) host=${arg#*=} ;;
    --port=*) port=${arg#*=} ;;
    --x=*) x=${arg#*=} ;;
    --y=*) y=${arg#*=} ;;
    --x1=*) x1=${arg#*=} ;;
    --y1=*) y1=${arg#*=} ;;
    --x2=*) x2=${arg#*=} ;;
    --y2=*) y2=${arg#*=} ;;
    --duration-ms=*) ms=${arg#*=} ;;
    --key=*) key=${arg#*=} ;;
    --text=*) text=${arg#*=} ;;
    --output=*) output=${arg#*=} ;;
  esac
done

# Sends one command to the target. Replace this with whatever your target understands.
send() {
  printf '%s\n' "$1" | nc -w 3 "$host" "$port" >/dev/null || { echo "Target $host:$port is not reachable" >&2; exit 1; }
}

case $action in
  describe)
    echo '{"screen":[1280,720],"keys":["HOME","BACK"],"actions":["tap","swipe","key","text"]}' ;;
  tap) send "tap $x $y" ;;
  swipe) send "swipe $x1 $y1 $x2 $y2 $ms" ;;
  key) send "key $key" ;;
  text) send "text $text" ;;
  *) echo "Unsupported action: $action" >&2; exit 2 ;;
esac
```

## Example: a target with adb (Android-based head units and boards)

Useful when the logs come from DLT or a script but the target also has adb. Parameter: `serial`, optional, to choose a device when several are connected.

```sh control-adb.sh
#!/bin/sh
# Indagium control script over adb. Parameter: --serial=<device serial> (optional).
for arg; do
  case $arg in
    --action=*) action=${arg#*=} ;;
    --serial=*) serial=${arg#*=} ;;
    --x=*) x=${arg#*=} ;;
    --y=*) y=${arg#*=} ;;
    --x1=*) x1=${arg#*=} ;;
    --y1=*) y1=${arg#*=} ;;
    --x2=*) x2=${arg#*=} ;;
    --y2=*) y2=${arg#*=} ;;
    --duration-ms=*) ms=${arg#*=} ;;
    --key=*) key=${arg#*=} ;;
    --text=*) text=${arg#*=} ;;
    --output=*) output=${arg#*=} ;;
  esac
done
adb() { if [ -n "$serial" ]; then command adb -s "$serial" "$@"; else command adb "$@"; fi; }

case $action in
  describe)
    # "Physical size: 1080x2400", then "Override size: …" when one is set; the last one is what input uses.
    size=$(adb shell wm size | sed -n 's/.*: *\([0-9]*\)x\([0-9]*\).*/\1,\2/p' | tail -n 1)
    [ -n "$size" ] || { echo "No device answered adb" >&2; exit 1; }
    echo "{\"screen\":[$size],\"keys\":[\"HOME\",\"BACK\",\"MENU\",\"POWER\",\"VOLUME_UP\",\"VOLUME_DOWN\",\"ENTER\"],\"actions\":[\"tap\",\"swipe\",\"key\",\"text\",\"screenshot\"]}"
    ;;
  tap) adb shell input tap "$x" "$y" ;;
  swipe) adb shell input swipe "$x1" "$y1" "$x2" "$y2" "$ms" ;;
  key) adb shell input keyevent "KEYCODE_$key" ;;
  text)
    # input text needs %s for spaces, and the device shell needs the text quoted.
    quoted=$(printf '%s' "$text" | sed "s/'/'\\\\''/g; s/ /%s/g")
    adb shell "input text '$quoted'"
    ;;
  screenshot) adb exec-out screencap -p > "$output" ;;
  *) echo "Unsupported action: $action" >&2; exit 2 ;;
esac
```

## Example: a template in Python

The same contract in Python, for targets with an API or a socket protocol. As written, it sends one text line per action to a TCP port and expects a reply that starts with `ok`.

```python control-template.py
#!/usr/bin/env python3
"""Indagium control script template. Parameters: --host=<target address> --port=<remote-control port>."""
import json
import socket
import sys

options = dict(a[2:].split("=", 1) for a in sys.argv[1:] if a.startswith("--") and "=" in a)
action = options.get("action")


def send(command):
    """Sends one command line to the target. Replace this with whatever your target understands."""
    try:
        with socket.create_connection((options.get("host", "127.0.0.1"), int(options.get("port", "5601"))), timeout=3) as conn:
            conn.sendall((command + "\n").encode())
            reply = conn.makefile().readline().strip()
    except OSError as error:
        sys.exit(f"The target is not reachable: {error}")  # sys.exit with a message writes it to stderr and exits with 1
    if not reply.startswith("ok"):
        sys.exit(reply or "The target gave no answer")
    return reply


if action == "describe":
    print(json.dumps({
        "screen": [640, 360],
        "keys": ["HOME", "BACK", "VOLUME_UP", "VOLUME_DOWN"],
        "actions": ["tap", "swipe", "key", "text"],
    }))
elif action == "tap":
    send(f"tap {options['x']} {options['y']}")
elif action == "swipe":
    send(f"swipe {options['x1']} {options['y1']} {options['x2']} {options['y2']} {options['duration-ms']}")
elif action == "key":
    send(f"key {options['key']}")
elif action == "text":
    send(f"text {options['text']}")
else:
    sys.exit(f"Unsupported action: {action}")
```

## Example: PowerShell on Windows

```powershell control-template.ps1
# Indagium control script template. Parameters: --host=<target address> --port=<remote-control port>.
$options = @{}
foreach ($a in $args) { if ($a -match '^--([^=]+)=(.*)$') { $options[$Matches[1]] = $Matches[2] } }

function Send-Command([string]$command) {
    try {
        $client = [System.Net.Sockets.TcpClient]::new($options['host'], [int]$options['port'])
        $writer = [System.IO.StreamWriter]::new($client.GetStream())
        $writer.WriteLine($command); $writer.Flush(); $client.Close()
    } catch {
        [Console]::Error.WriteLine("The target is not reachable: $($_.Exception.Message)"); exit 1
    }
}

switch ($options['action']) {
    'describe' { '{"screen":[1280,720],"keys":["HOME","BACK"],"actions":["tap","swipe","key","text"]}' }
    'tap'      { Send-Command "tap $($options['x']) $($options['y'])" }
    'swipe'    { Send-Command "swipe $($options['x1']) $($options['y1']) $($options['x2']) $($options['y2']) $($options['duration-ms'])" }
    'key'      { Send-Command "key $($options['key'])" }
    'text'     { Send-Command "text $($options['text'])" }
    default    { [Console]::Error.WriteLine("Unsupported action: $($options['action'])"); exit 2 }
}
exit 0
```

## Try it in a terminal

```sh
./control-adb.sh --action=describe
./control-adb.sh --action=tap --x=100 --y=200
./control-adb.sh --action=screenshot --output=/tmp/screen.png
```
