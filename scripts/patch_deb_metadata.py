#!/usr/bin/env python3
"""Fix what jpackage gets wrong in an unpacked .deb (packageDeb in build.gradle.kts runs this before it rebuilds the package).

- StartupWMClass: jpackage never writes it, so docks and taskbars cannot match the window (WM_CLASS "Indagium", set in
  Main.kt) to this launcher entry and fall back to a generic icon and the raw class name.
- Exec: an entry with MimeType must take a field code, or "Open With Indagium" passes no file. %F, not %f: the app opens a
  list of files, and the single-instance handoff forwards all of one launch at once.
- MimeType: jpackage repeats text/plain once per fileAssociation() call.
- Categories: a list needs a trailing separator, or desktop-file-validate rejects it.
- MimeInfo XML: the generated one redefines text/plain, the system's own type; packaging/linux/indagium-mimeinfo.xml
  only declares the extensions the system does not know.
- postinst: "Open With" is resolved from mimeinfo.cache, which only update-desktop-database rebuilds, and
  xdg-desktop-menu does not do that on every distribution.
"""
import shutil
import sys
from pathlib import Path

MIME_INFO = Path(__file__).resolve().parents[1] / "packaging/linux/indagium-mimeinfo.xml"
REFRESH = "update-desktop-database -q /usr/share/applications 2>/dev/null || true"


def patch_desktop_entry(text: str) -> str:
    lines = []
    for line in text.splitlines():
        key, separator, value = line.partition("=")
        if key == "Exec" and separator and not value.endswith(" %F"):
            line += " %F"
        elif key == "MimeType" and separator:
            line = "MimeType=" + "".join(f"{mime};" for mime in dict.fromkeys(filter(None, value.split(";"))))
        elif key == "Categories" and value and not value.endswith(";"):
            line += ";"
        lines.append(line)
    if not any(line.startswith("StartupWMClass=") for line in lines):
        lines.append("StartupWMClass=Indagium")
    return "\n".join(lines) + "\n"


def patch_package(root: Path) -> None:
    # Files only: the bundled Java runtime has a folder named legal/java.desktop.
    desktop_files = sorted(path for path in (root / "opt").rglob("*.desktop") if path.is_file())
    if len(desktop_files) != 1:
        raise SystemExit(f"expected one .desktop file under {root / 'opt'}, found {len(desktop_files)}")
    desktop_file = desktop_files[0]
    desktop_file.write_text(patch_desktop_entry(desktop_file.read_text(encoding="utf-8")), encoding="utf-8")
    for mime_info in (root / "opt").rglob("*-MimeInfo.xml"):
        shutil.copyfile(MIME_INFO, mime_info)
    postinst = root / "DEBIAN/postinst"
    if postinst.is_file():
        script = postinst.read_text(encoding="utf-8")
        if "update-desktop-database" not in script:
            # jpackage's script ends with "exit 0", so the command goes before it. Written in place, which keeps the file executable.
            lines = script.rstrip().split("\n")
            position = len(lines) - 1 if lines[-1].strip() == "exit 0" else len(lines)
            lines.insert(position, REFRESH)
            postinst.write_text("\n".join(lines) + "\n", encoding="utf-8")


if __name__ == "__main__":
    if len(sys.argv) != 2:
        raise SystemExit("usage: patch_deb_metadata.py <unpacked .deb folder>")
    patch_package(Path(sys.argv[1]))
