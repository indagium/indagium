#!/usr/bin/env python3
"""Tests for patch_deb_metadata.py on the kind of files jpackage puts in a .deb."""
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name("patch_deb_metadata.py")
DESKTOP = """[Desktop Entry]
Name=Indagium
Exec=/opt/indagium/bin/Indagium
Icon=/opt/indagium/lib/Indagium.png
Categories=Development
MimeType=text/plain;text/plain;application/vnd.dlt;text/plain
"""
POSTINST = """#!/bin/sh
set -e
case "$1" in
    configure)
xdg-desktop-menu install /opt/indagium/lib/indagium-Indagium.desktop
    ;;
esac

exit 0
"""


class PatchDebMetadataTest(unittest.TestCase):
    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.addCleanup(self.folder.cleanup)
        self.root = Path(self.folder.name)
        library = self.root / "opt/indagium/lib"
        library.mkdir(parents=True)
        # The bundled Java runtime has a licence folder per module, and this module's name ends like a launcher entry.
        (library / "runtime/legal/java.desktop").mkdir(parents=True)
        (self.root / "DEBIAN").mkdir()
        self.desktop = library / "indagium-Indagium.desktop"
        self.desktop.write_text(DESKTOP)
        self.mime = library / "indagium-Indagium-MimeInfo.xml"
        self.mime.write_text("<generated/>")
        self.postinst = self.root / "DEBIAN/postinst"
        self.postinst.write_text(POSTINST)
        self.postinst.chmod(0o755)

    def patch(self):
        return subprocess.run([sys.executable, str(SCRIPT), str(self.root)], capture_output=True, text=True)

    def test_fixes_the_entry_the_mime_types_and_the_install_script(self):
        self.assertEqual(self.patch().returncode, 0)
        lines = self.desktop.read_text().splitlines()
        self.assertIn("Exec=/opt/indagium/bin/Indagium %F", lines)
        self.assertIn("MimeType=text/plain;application/vnd.dlt;", lines)
        self.assertIn("Categories=Development;", lines)
        self.assertIn("StartupWMClass=Indagium", lines)
        self.assertIn("Icon=/opt/indagium/lib/Indagium.png", lines)
        self.assertEqual(self.mime.read_bytes(), (SCRIPT.parents[1] / "packaging/linux/indagium-mimeinfo.xml").read_bytes())
        script = self.postinst.read_text().rstrip().splitlines()
        self.assertTrue(script[-2].startswith("update-desktop-database"), "it must run before the script exits")
        self.assertEqual(script[-1], "exit 0")
        self.assertTrue(os.access(self.postinst, os.X_OK))

    def test_a_second_run_changes_nothing(self):
        self.patch()
        before = (self.desktop.read_text(), self.postinst.read_text())
        self.assertEqual(self.patch().returncode, 0)
        self.assertEqual((self.desktop.read_text(), self.postinst.read_text()), before)

    def test_a_package_without_a_desktop_entry_fails(self):
        self.desktop.unlink()
        self.assertNotEqual(self.patch().returncode, 0)


if __name__ == "__main__":
    unittest.main()
