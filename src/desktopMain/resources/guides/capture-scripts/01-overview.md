# Capturing from any target

Besides Android devices (Logcat), Indagium can record logs, video and input from any system you can reach from this computer: a car head unit, a Linux board, a test bench, a desktop app. You connect it with small scripts. Indagium runs them, records what they produce and keeps everything in sync.

A capture can combine up to three parts. Only the log part is required.

| Part | What it does | How it is set up |
|---|---|---|
| **Log** | The rows you read and filter | **DLT** over TCP (built in, no script) or a **log script** that prints log lines |
| **Video** | A picture of the target, synced with the rows | A **video script** that records to a file |
| **Control** | Taps, swipes, keys and text sent to the target, by you or the AI | A **control script** that performs one action per run |

All three are chosen in the capture launcher on the **New tab**: pick the log source, then **Video capture** and **Control script** under it. Each script is saved as a named configuration that you can reuse.

## How Indagium runs a script

The rules are the same for every kind of script:

- **The interpreter comes from the file extension.** `.sh` runs with `/bin/sh` (`bash` on Windows), `.py` with `python3` (`python` on Windows), `.ps1` with PowerShell (`pwsh` on macOS and Linux). Any other file is run directly, so it must be executable (`chmod +x`). For another runtime, fill in **Interpreter (optional)** in the configuration.
- **Parameters arrive as arguments.** Each parameter you add to a configuration is passed as `--name=value`, one argument each. Empty values are left out. Indagium never builds a shell command line, so spaces and quotes in values arrive as they are.
- **The working directory** is the folder the script is in.
- **stdout and stderr:** what each script prints is described on its own page. Whatever a script writes to **stderr** is shown when it fails, so write your error messages there.
- **A required parameter** must have a value before **Start** is enabled.

Reading the arguments takes a few lines in any language:

```sh
# sh: one case per parameter
for arg; do
  case $arg in
    --host=*) host=${arg#*=} ;;
    --port=*) port=${arg#*=} ;;
  esac
done
```

```python
# Python: all parameters in a dict
import sys
options = dict(a[2:].split("=", 1) for a in sys.argv[1:] if a.startswith("--") and "=" in a)
host = options.get("host", "127.0.0.1")
```

```powershell
# PowerShell: all parameters in a hashtable
$options = @{}
foreach ($a in $args) { if ($a -match '^--([^=]+)=(.*)$') { $options[$Matches[1]] = $Matches[2] } }
```

## Where recordings go

Recordings are kept in the **Capture folder** (Settings → Storage & files), in the `dlt` and `scripts` folders. Each recording has a small `.capture.json` file next to it, and the video file sits beside it with `-video` in its name. A recording you stopped without saving is listed under **Unfinished sessions** on the New tab, where you can open, save or discard it.

## Try your script first

Run the script yourself in a terminal with the same arguments before you add it. What you see there is what Indagium gets:

```sh
./my-log-script.sh --host=10.0.0.5
```

The control script dialog also has a **Test** button that runs `describe` and shows what the script answered.
