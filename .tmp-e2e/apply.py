import base64
import gzip
import hashlib
import pathlib
import subprocess
import sys

EXPECTED = "37c90d5884715f22bf84d3d604f079b467aafc30b24dfc98863e8479ff9a9196"
root = pathlib.Path(__file__).resolve().parents[1]
tmp = root / ".tmp-e2e"
parts = "".join((tmp / f"p{i:02d}.txt").read_text(encoding="ascii").strip() for i in range(17))
digest = hashlib.sha256(parts.encode("ascii")).hexdigest()
print("b64 sha256:", digest, "expected:", EXPECTED)
if digest != EXPECTED:
    print("UPLOAD CORRUPTED", file=sys.stderr)
    raise SystemExit(2)
patch = gzip.decompress(base64.b64decode(parts))
(tmp / "e2e.patch").write_bytes(patch)
print("patch bytes:", len(patch))
res = subprocess.run(["git", "apply", "--index", "--whitespace=nowarn", ".tmp-e2e/e2e.patch"], cwd=root)
if res.returncode != 0:
    print("git apply failed", file=sys.stderr)
    raise SystemExit(res.returncode)
print("APPLY_OK")
