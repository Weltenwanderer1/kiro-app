#!/usr/bin/env python3
"""Writes `latest.json` for a release APK, in the format the in-app updater reads.

    make-latest-json.py <apk> --aapt2 <aapt2> --apksigner <apksigner> [--tag vX.Y.Z] [--notes-file FILE] [--out latest.json]

Fields: versionName, versionCode, apk (file name), size, sha256, certSha256 (signing certificate of the APK), notes.
Everything comes from the APK itself (aapt2 badging, apksigner), so the file cannot disagree with it. The app checks the SHA-256 and
the signing certificate against the installed app before it installs anything, whether `latest.json` came from GitHub or from
the owner's own server.
"""
import argparse
import hashlib
import json
import os
import re
import subprocess
import sys


def run(cmd):
    return subprocess.run(cmd, check=True, capture_output=True, text=True).stdout + ""


def build(apk, aapt2, apksigner, tag=None, notes=""):
    badging = run([aapt2, "dump", "badging", apk])
    m = re.search(r"package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", badging)
    if not m:
        raise SystemExit("no package/version in the APK badging")
    package, code, name = m.group(1), int(m.group(2)), m.group(3)
    if tag is not None and tag != "v" + name:
        raise SystemExit(f"tag {tag} does not match versionName {name}")
    certs = run([apksigner, "verify", "--print-certs", apk])
    found = sorted(set(re.findall(r"certificate SHA-256 digest: ([0-9a-f]{64})", certs)))
    if len(found) != 1:
        raise SystemExit(f"expected exactly one signing certificate, found {len(found)}")
    h = hashlib.sha256()
    size = 0
    with open(apk, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
            size += len(chunk)
    return {
        "versionName": name,
        "versionCode": code,
        "apk": os.path.basename(apk),
        "size": size,
        "sha256": h.hexdigest(),
        "certSha256": found[0],
        "notes": (notes.strip() or f"Kiro {name}")[:400],
    }


def main(argv):
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("apk")
    p.add_argument("--aapt2", required=True)
    p.add_argument("--apksigner", required=True)
    p.add_argument("--tag")
    p.add_argument("--notes-file")
    p.add_argument("--out", default="latest.json")
    a = p.parse_args(argv)
    notes = open(a.notes_file, encoding="utf-8").read() if a.notes_file and os.path.exists(a.notes_file) else ""
    data = build(a.apk, a.aapt2, a.apksigner, a.tag, notes)
    with open(a.out, "w", encoding="utf-8") as f:
        json.dump(data, f, indent=2, ensure_ascii=False)
        f.write("\n")
    print(json.dumps({k: v for k, v in data.items() if k != "notes"}))


if __name__ == "__main__":
    main(sys.argv[1:])
