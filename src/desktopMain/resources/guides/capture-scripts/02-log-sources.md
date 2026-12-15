# Log sources: DLT and log scripts

## DLT over TCP (no script)

Choose **DLT** as the log source and enter the **Host** and **TCP port** of the target's DLT daemon (dlt-daemon listens on port 3490 by default). Indagium connects, shows the rows live and saves them as a `.dlt` file.

## Log scripts

Choose **Script** as the log source, then **Add configuration…**:

- **Script:** your script or program.
- **Log profile:** the format of the lines it prints (Plain text, Syslog, JSON Lines, CSV, logfmt, a regex profile of your own, and so on). Indagium parses the rows with it.
- **Script parameters:** values your script needs, such as a host name or a file path.

What the script must do:

- **Print log lines to stdout**, UTF-8, one record per line, and **flush** after each line, so rows appear live. A script that buffers its output shows rows in bursts.
- **Keep running** while the capture runs. When the script exits, capture stops even if a helper still has stdout open.
- **Write diagnostics to stderr.** They are shown if the script fails. A non-zero exit code is reported as a failure.
- **Stdin is closed.** The script cannot ask questions. Anything that needs a password must be set up beforehand, such as SSH keys.

On **Stop** or when the script exits, Indagium cleans up the capture's process group on macOS and Linux or its job on Windows.
Wait for any helper that produces log rows to finish before your script exits.

For the **DLT** and **Metadata JSON** profiles the script prints binary DLT data or a DLT Viewer export instead. Those rows load when the capture ends rather than live.

### Example: follow a log file on this computer

Log profile: Plain text (or the profile matching the file). Parameter: `file`, required.

```sh follow-file.sh
#!/bin/sh
# Prints every new line of a log file as it is written. Parameter: --file=<path>
for arg; do
  case $arg in
    --file=*) file=${arg#*=} ;;
  esac
done
[ -n "$file" ] || { echo "Missing --file" >&2; exit 2; }
exec tail -n 0 -F "$file"
```

The same on Windows:

```powershell follow-file.ps1
# Prints every new line of a log file as it is written. Parameter: --file=<path>
$file = ($args | Where-Object { $_ -like '--file=*' } | Select-Object -First 1) -replace '^--file=', ''
if (-not $file) { [Console]::Error.WriteLine('Missing --file'); exit 2 }
Get-Content -Path $file -Wait -Tail 0
```

### Example: the journal of a Linux target over SSH

Log profile: Plain text. Parameter: `target`, required, such as `root@10.0.0.5`. Needs SSH key login, because the script cannot type a password.

```sh journal-over-ssh.sh
#!/bin/sh
# Follows the systemd journal of a remote Linux system. Parameter: --target=<user@host>
for arg; do
  case $arg in
    --target=*) target=${arg#*=} ;;
  esac
done
[ -n "$target" ] || { echo "Missing --target" >&2; exit 2; }
exec ssh -o BatchMode=yes -o ConnectTimeout=5 "$target" journalctl -f -n 0 -o short-iso
```

### Example: a serial port

Log profile: Plain text. Parameters: `port` (such as `/dev/ttyUSB0` or `COM3`) and `baud` (such as `115200`). Needs pyserial: `pip install pyserial`.

```python serial-log.py
#!/usr/bin/env python3
"""Prints the text lines a device sends on a serial port. Parameters: --port=<device> --baud=<rate>."""
import sys

import serial  # pip install pyserial

options = dict(a[2:].split("=", 1) for a in sys.argv[1:] if a.startswith("--") and "=" in a)
port = options.get("port")
if not port:
    print("Missing --port", file=sys.stderr)
    sys.exit(2)
with serial.Serial(port, int(options.get("baud", "115200")), timeout=1) as device:
    while True:
        line = device.readline()
        if line:
            sys.stdout.write(line.decode("utf-8", "replace").rstrip("\r\n") + "\n")
            sys.stdout.flush()
```

## Reset scripts (optional)

A reset script brings the target back to a known state, for example by restarting a service or rebooting. When one is set, a **Reset target…** button appears for the capture. It runs once per press and its output is not recorded.

- For **DLT**, set it with **Configure reset…**. It receives `--host=<host>` and `--port=<port>`.
- For a **log script**, set **Target reset script (optional)** in the configuration. It receives the same parameters as the log script.

```sh restart-dlt-daemon.sh
#!/bin/sh
# Restarts the DLT daemon on the target over SSH. Indagium passes --host=<host> --port=<port>.
for arg; do
  case $arg in
    --host=*) host=${arg#*=} ;;
  esac
done
exec ssh -o BatchMode=yes -o ConnectTimeout=5 "root@$host" systemctl restart dlt-daemon
```
