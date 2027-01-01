"""Export exact native dependencies on the workstation and verify them on the builder."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
LOCK = json.loads((ROOT / 'release-inputs.json').read_text())
PINS = {'gnb': (ROOT / 'gnb.revision').read_text().strip(),
        'agent': LOCK['agent'], 'utc': LOCK['utc'], 'xfer': LOCK['xfer']}


if not re.fullmatch(r"[0-9a-f]{8}", LOCK.get("release_build", "")):
    raise SystemExit("Invalid MyNet release build")

# Admission binds this public beta to the audited source and release table.
if (LOCK.get("gnb_scope") != "public-beta" or
        LOCK.get("gnb_checkout") != "45b3607510540cc704ef288d38c0e8452133ccc0" or
        PINS['gnb'] != "c92422874fac6d0087640e836042dbce90ed516d" or
        LOCK["components"]["gnb"] != "1.7.0-beta-rc.4" or
        LOCK["components"]["gnb_protocol"] != "1.7.0"):
    raise SystemExit("Unapproved GNB public beta inputs")


def digest(tree):
    h = hashlib.sha256()
    for path in sorted(tree.rglob('*')):
        if path.is_symlink():
            data = b'link:' + os.fsencode(os.readlink(path))
        elif path.is_file():
            data = b'file:' + path.read_bytes()
        else:
            continue
        h.update(os.fsencode(path.relative_to(tree)) + b'\0' + hashlib.sha256(data).digest())
    return h.hexdigest()


def stage(dest):
    manifest = {}
    with tempfile.TemporaryDirectory() as temp:
        archive = Path(temp) / 'export.tar'
        for key, rev in PINS.items():
            repo = ROOT.parent / ('mynet_gnb_main' if key == 'gnb' else 'mynet_' + key)
            tree = dest / ('mynet_' + key)
            tree.mkdir()
            paths = ['src', 'libs', 'mynet', 'version'] if key == 'gnb' else []
            subprocess.run(['git', '-C', repo, 'archive', '-o', archive, rev, *paths], check=True)
            subprocess.run(['tar', '-xf', archive, '-C', tree], check=True)
            manifest[key] = {'revision': rev, 'digest': digest(tree)}
    (dest / 'native-sources.json').write_text(json.dumps(manifest, indent=2) + '\n')


def verify(workspace):
    manifest = json.loads((workspace / 'native-sources.json').read_text())
    for key, rev in PINS.items():
        tree = workspace / ('mynet_' + key)
        if not tree.is_dir() or manifest[key] != {'revision': rev, 'digest': digest(tree)}:
            raise SystemExit(f'Native source mismatch: {key}')


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('version')
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument('--stage', type=Path)
    group.add_argument('--verify', action='store_true')
    group.add_argument('--metadata', action='store_true')
    args = parser.parse_args()
    if not all(re.fullmatch(r'[a-f0-9]{40}', rev) for rev in PINS.values()):
        parser.error('Expected full native revisions')
    if args.version != LOCK['version'] or not re.fullmatch(r'\d+\.\d+\.\d+(?:-[A-Za-z0-9.-]+)?', args.version):
        parser.error('Version differs from release-inputs.json')
    build = LOCK['build']
    if type(build) is not int or not 10807 < build <= 2100000000 or os.getenv('MYNET_ANDROID_VERSION_CODE', str(build)) != str(build):
        parser.error('Expected locked versionCode above private build 10807 and within the Android distribution limit')
    if args.stage:
        stage(args.stage)
    elif args.verify:
        verify(ROOT.parent)
    print(build)
