"""Check apksigner verify --print-certs output against installed Android builds."""
import re
import sys
from pathlib import Path

# Public signing certificate used by club.mynet.gnb through private build 10805.
EXPECTED = "14b8d542cdb65bdddfc56b9a929504792d6248b521ac85ac7a2355016a1dded3"


def verify(report):
    signers = re.findall(r"^Signer #\d+ certificate SHA-256 digest: (\S+)$", report, re.M)
    if signers != [EXPECTED]:
        raise SystemExit("Android signing certificate differs from installed builds")


if __name__ == "__main__":
    verify(Path(sys.argv[1]).read_text())
