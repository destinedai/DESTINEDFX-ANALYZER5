import base64, glob, gzip, pathlib
b = "".join(pathlib.Path(p).read_text() for p in sorted(glob.glob(".tmp2/c*")))
pathlib.Path("/tmp/p.patch").write_bytes(gzip.decompress(base64.b64decode(b)))
print("patch bytes:", pathlib.Path("/tmp/p.patch").stat().st_size)
