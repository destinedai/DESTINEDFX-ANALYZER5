import base64, gzip, hashlib, pathlib
base = pathlib.Path('.tmp-e2e')
parts = sorted(base.glob('p*.txt'))
blob = ''.join(p.read_text() for p in parts).replace('\n', '').replace(' ', '')
patch = gzip.decompress(base64.b64decode(blob))
sha = hashlib.sha256(patch).hexdigest()
print('parts', len(parts), 'patch_bytes', len(patch), 'sha256', sha)
assert sha == '57039b35c3326da9ad22c2e2e482db354df607731736d9c24f7e53a796d21ef2', sha
(base / 'e2e.patch').write_bytes(patch)
print('e2e.patch written')
