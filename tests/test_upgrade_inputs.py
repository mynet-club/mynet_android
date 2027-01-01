import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))
from verify_upgrade_signer import EXPECTED, verify


class UpgradeInputs(unittest.TestCase):
    def test_installed_signer_only(self):
        line = f"Signer #1 certificate SHA-256 digest: {EXPECTED}\n"
        verify(line)
        for invalid in ("", line.replace(EXPECTED, "0" * 64), line + line.replace("#1", "#2")):
            with self.assertRaises(SystemExit):
                verify(invalid)

    def test_build_floor_and_override(self):
        lock = json.loads((ROOT / "release-inputs.json").read_text())
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            script = root / "scripts/release_inputs.py"
            script.parent.mkdir()
            for dest in (script, root / "gnb.revision"):
                dest.write_bytes((ROOT / dest.relative_to(root)).read_bytes())
            for code, override, valid in (
                (lock["build"], lock["build"], True),
                (10805, 10805, False),
                (lock["build"], 10779, False),
                (2100000001, 2100000001, False),
            ):
                (root / "release-inputs.json").write_text(json.dumps(dict(lock, build=code)))
                result = subprocess.run(
                    [sys.executable, script, lock["version"], "--metadata"],
                    env=dict(os.environ, MYNET_ANDROID_VERSION_CODE=str(override)),
                    capture_output=True, text=True,
                )
                self.assertEqual(result.returncode == 0, valid, result.stderr)
                if valid:
                    self.assertEqual(result.stdout.strip(), str(code))
                else:
                    self.assertIn("versionCode", result.stderr)


if __name__ == "__main__":
    unittest.main()
