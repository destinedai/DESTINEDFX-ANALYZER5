#!/usr/bin/env python3
"""Owner-controlled host identity enrolment. Must run as root, on the host (not inside the Bridge container).

  enrol_host.py enrol  --data-dir /var/lib/destinedfx/bridge [--enrolment-dir /etc/destinedfx/host-enrolment] [--bridge-gid GID]
  enrol_host.py replace --data-dir ... --confirm REPLACE-HOST-IDENTITY     (invalidates every phone pairing)
  enrol_host.py pairing-uri --https-url https://bridge.example.com          (public information; shown as text/QR)

The private key is never printed. The Bridge process only needs read access to the key through --bridge-gid.
"""
from __future__ import annotations

import argparse
import os
import shutil
import subprocess
import sys
from pathlib import Path

import host_identity as hi

DEFAULT_ENROLMENT_DIR = "/etc/destinedfx/host-enrolment"


def main(argv=None) -> int:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("command", choices=("enrol", "replace", "pairing-uri"))
    p.add_argument("--enrolment-dir", default=os.getenv("HOST_ENROLMENT_DIR", DEFAULT_ENROLMENT_DIR))
    p.add_argument("--data-dir")
    p.add_argument("--bridge-gid", type=int)
    p.add_argument("--confirm", default="")
    p.add_argument("--https-url")
    a = p.parse_args(argv)
    enrol_dir = Path(a.enrolment_dir)
    try:
        if a.command == "pairing-uri":
            if not a.https_url:
                p.error("--https-url is required")
            uri = hi.pairing_uri(enrol_dir, a.https_url)
            print(uri)
            if shutil.which("qrencode"):
                subprocess.run(["qrencode", "-t", "ANSIUTF8", uri], check=False)
            print("Verify on the phone that the displayed key fingerprint is:", hi.load_enrolment(enrol_dir).fingerprint, file=sys.stderr)
            return 0
        if os.geteuid() != 0:
            print("REFUSED: enrolment must run as root so the record is not writable by the Bridge service.", file=sys.stderr)
            return 2
        if not a.data_dir:
            p.error("--data-dir is required")
        e = hi.enrol(enrol_dir, Path(a.data_dir), replace=a.command == "replace", replace_confirm=a.confirm,
                     key_group_gid=a.bridge_gid)
        os.chmod(enrol_dir, 0o755)
        hi.check_enrolment_protection(enrol_dir, Path(a.data_dir))
        print(f"Enrolled host {e.host_id} storage {e.storage_id}\nKey fingerprint (SHA-256 SPKI): {e.fingerprint}")
        return 0
    except hi.IdentityError as exc:
        print("REFUSED:", exc.code, file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
