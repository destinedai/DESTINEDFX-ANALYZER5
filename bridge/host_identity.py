"""Owner-enrolled host identity, storage identity and signed challenge-response.

Trust model (what this proves and what it does not):

* The *enrolment record* lives OUTSIDE the Bridge data volume, is written by an
  explicit owner action (enrol_host.py, run as root) and is not writable by the
  Bridge service user. It binds a host id, a P-256 public key and a storage id.
* The *private key* is stored beside the record, mode 0600, readable only by the
  identity group the Bridge runs under (read-only). The Bridge never logs it,
  returns it, or stores it in its database.
* The *storage marker* lives inside the data volume and carries the storage id.
  It must be a root-owned regular file. The Bridge service owns the surrounding
  directory, so it can delete or rename the marker (which fails closed) but it
  cannot create a root-owned replacement. On ext4 and btrfs the enrolment record
  also pins the filesystem id, so a marker copied to another filesystem fails.
* Verification proves: the root-owned marker is present on a local, writable,
  allow-listed filesystem and matches the enrolment record, and the signing key
  is protected and matches the enrolled public key, at check time.
  It does NOT prove physical durability (fsync and a filesystem allowlist cannot
  show that a disk survives power loss, is backed up, or is not a VM snapshot
  that will be rolled back). That remains the owner's hardware responsibility.
"""
from __future__ import annotations

import base64
import hashlib
import json
import os
import secrets
import stat
import threading
import time
from dataclasses import dataclass, replace as replace_fields
from pathlib import Path
from typing import Any

from cryptography.exceptions import InvalidSignature  # noqa: F401  (re-exported for callers)
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec

SCHEMA = 1
# Owner of the trust anchors. Only tests replace this; there is deliberately no
# environment setting or argument that turns the ownership checks off.
TRUSTED_OWNER_UID = 0
MARKER_NAME = ".destinedfx-storage-id"
# Filesystems whose statvfs f_fsid is derived from the on-disk UUID (stable across reboots).
STABLE_FSID_FILESYSTEMS = frozenset({"ext4", "btrfs"})
LOCAL_FILESYSTEMS = frozenset({"ext4", "xfs", "btrfs", "zfs", "f2fs"})
REFUSED_FILESYSTEMS = frozenset({
    "nfs", "nfs4", "cifs", "smb3", "smbfs", "fuse", "fuseblk", "fuse.sshfs", "9p",
    "overlay", "overlayfs", "tmpfs", "ramfs", "squashfs", "aufs", "ceph", "glusterfs",
})
CHALLENGE_TTL_SECONDS = 60
MAX_OUTSTANDING_CHALLENGES = 256
STATEMENT_VERSION = "destinedfx-host-attestation-v1"


class IdentityError(Exception):
    """Raised whenever host or storage identity cannot be established."""

    def __init__(self, code: str):
        super().__init__(code)
        self.code = code


def b64u(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def b64u_decode(text: str) -> bytes:
    return base64.urlsafe_b64decode(text + "=" * (-len(text) % 4))


def spki_der(public_key: ec.EllipticCurvePublicKey) -> bytes:
    return public_key.public_bytes(
        serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo
    )


def key_fingerprint(public_key: ec.EllipticCurvePublicKey) -> str:
    return hashlib.sha256(spki_der(public_key)).hexdigest()


def atomic_write(path: Path, data: bytes, mode: int) -> None:
    """Write via temp file + fsync + rename + directory fsync. Never overwrites in place."""
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + f".tmp.{os.getpid()}.{secrets.token_hex(4)}")
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_EXCL | getattr(os, "O_NOFOLLOW", 0), mode)
    try:
        with os.fdopen(fd, "wb") as stream:
            os.fchmod(stream.fileno(), mode)  # exact mode regardless of the caller's umask
            stream.write(data)
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(tmp, path)
    except BaseException:
        try:
            os.unlink(tmp)
        except OSError:
            pass
        raise
    dir_fd = os.open(path.parent, os.O_RDONLY)
    try:
        os.fsync(dir_fd)
    finally:
        os.close(dir_fd)


def filesystem_type(path: Path, mounts_file: str = "/proc/self/mountinfo") -> str:
    """Return the filesystem type of the longest mount point containing path, or '' if unknown."""
    try:
        target = os.path.realpath(path)
        best, best_type = "", ""
        with open(mounts_file, "r", encoding="utf-8") as stream:
            for line in stream:
                left, _, right = line.partition(" - ")
                fields = left.split()
                if len(fields) < 5 or not right:
                    continue
                mount_point = fields[4].replace("\\040", " ")
                fstype = right.split()[0]
                if (target == mount_point or target.startswith(mount_point.rstrip("/") + "/")) and len(mount_point) >= len(best):
                    best, best_type = mount_point, fstype
        return best_type
    except OSError:
        return ""


def _canonical(obj: dict[str, Any]) -> bytes:
    return json.dumps(obj, sort_keys=True, separators=(",", ":")).encode("utf-8")


@dataclass(frozen=True)
class Enrolment:
    host_id: str
    storage_id: str
    public_key_spki_b64u: str
    created_at: int
    filesystem_id: str = ""

    @property
    def fingerprint(self) -> str:
        return hashlib.sha256(b64u_decode(self.public_key_spki_b64u)).hexdigest()


def new_enrolment_material() -> tuple[ec.EllipticCurvePrivateKey, Enrolment]:
    key = ec.generate_private_key(ec.SECP256R1())
    enrolment = Enrolment(
        host_id=secrets.token_hex(16),
        storage_id=secrets.token_hex(16),
        public_key_spki_b64u=b64u(spki_der(key.public_key())),
        created_at=int(time.time()),
    )
    return key, enrolment


def _record_bytes(enrolment: Enrolment) -> bytes:
    return _canonical({
        "schema": SCHEMA, "host_id": enrolment.host_id, "storage_id": enrolment.storage_id,
        "public_key_spki": enrolment.public_key_spki_b64u, "created_at": enrolment.created_at,
        "filesystem_id": enrolment.filesystem_id,
    })


def stable_filesystem_id(data_dir: Path) -> str:
    """Filesystem id for filesystems where it survives reboot, otherwise ''."""
    fstype = filesystem_type(data_dir)
    if fstype not in STABLE_FSID_FILESYSTEMS:
        return ""
    value = os.statvfs(data_dir).f_fsid
    return f"{value:x}" if value else ""


def _marker_bytes(enrolment: Enrolment) -> bytes:
    return _canonical({"schema": SCHEMA, "host_id": enrolment.host_id, "storage_id": enrolment.storage_id})


def enrol(
    enrolment_dir: Path, data_dir: Path, *, replace: bool = False, replace_confirm: str = "",
    key_group_gid: int | None = None,
) -> Enrolment:
    """Explicit owner action. Refuses to replace an existing identity without confirmation."""
    record_path = enrolment_dir / "host-enrolment.json"
    key_path = enrolment_dir / "host-signing-key.pem"
    enrolment_dir.mkdir(parents=True, exist_ok=True)
    data_dir.mkdir(parents=True, exist_ok=True)
    lock_fd = os.open(enrolment_dir / ".enrol.lock", os.O_RDWR | os.O_CREAT, 0o600)
    try:
        import fcntl
        fcntl.flock(lock_fd, fcntl.LOCK_EX)  # concurrent enrolment serialises here
        exists = record_path.exists() or key_path.exists()
        if exists and not (replace and replace_confirm == "REPLACE-HOST-IDENTITY"):
            raise IdentityError("ENROLMENT_EXISTS_REPLACEMENT_NOT_AUTHORISED")
        os.chmod(enrolment_dir, 0o755)
        key, enrolment = new_enrolment_material()
        enrolment = replace_fields(enrolment, filesystem_id=stable_filesystem_id(data_dir))
        pem = key.private_bytes(
            serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()
        )
        # Marker first: a crash after this leaves a marker without a record, which fails closed.
        atomic_write(data_dir / MARKER_NAME, _marker_bytes(enrolment), 0o644)  # service must read it
        atomic_write(key_path, pem, 0o640 if key_group_gid is not None else 0o600)
        if key_group_gid is not None:
            os.chown(key_path, -1, key_group_gid)
        atomic_write(record_path, _record_bytes(enrolment), 0o644)
        return enrolment
    finally:
        os.close(lock_fd)


def load_enrolment(enrolment_dir: Path) -> Enrolment:
    try:
        data = json.loads((enrolment_dir / "host-enrolment.json").read_text("utf-8"))
        if data.get("schema") != SCHEMA:
            raise IdentityError("ENROLMENT_SCHEMA_UNSUPPORTED")
        result = Enrolment(
            str(data["host_id"]), str(data["storage_id"]), str(data["public_key_spki"]), int(data["created_at"]),
            str(data.get("filesystem_id", "")),
        )
        if len(result.host_id) != 32 or len(result.storage_id) != 32:
            raise IdentityError("ENROLMENT_MALFORMED")
        serialization.load_der_public_key(b64u_decode(result.public_key_spki_b64u))
        return result
    except IdentityError:
        raise
    except FileNotFoundError:
        raise IdentityError("ENROLMENT_MISSING")
    except Exception:
        raise IdentityError("ENROLMENT_MALFORMED")


def _require_owner_file(path: Path, missing: str, prefix: str, *, directory: bool = False) -> os.stat_result:
    """The path itself (not a symlink target) must be owner-owned and not group/other-writable."""
    try:
        info = path.lstat()
    except FileNotFoundError:
        raise IdentityError(missing)
    except OSError:
        raise IdentityError(prefix + "_UNREADABLE")
    if not (stat.S_ISDIR if directory else stat.S_ISREG)(info.st_mode):
        raise IdentityError(prefix + "_NOT_REGULAR")
    if info.st_uid != TRUSTED_OWNER_UID:
        raise IdentityError(prefix + "_NOT_ROOT_OWNED")
    if info.st_mode & 0o022:
        raise IdentityError(prefix + "_WRITABLE_BY_SERVICE")
    return info


def check_enrolment_protection(enrolment_dir: Path, data_dir: Path) -> None:
    """The enrolment record and key must be root-owned, not group/other-writable, and outside the data volume."""
    real_enrol, real_data = Path(os.path.realpath(enrolment_dir)), Path(os.path.realpath(data_dir))
    if real_enrol == real_data or real_data in real_enrol.parents or real_enrol in real_data.parents:
        raise IdentityError("ENROLMENT_INSIDE_DATA_VOLUME")
    _require_owner_file(real_enrol, "ENROLMENT_MISSING", "ENROLMENT", directory=True)
    _require_owner_file(real_enrol / "host-enrolment.json", "ENROLMENT_MISSING", "ENROLMENT")
    key = _require_owner_file(real_enrol / "host-signing-key.pem", "SIGNING_KEY_MISSING", "SIGNING_KEY")
    if key.st_mode & 0o007:
        raise IdentityError("SIGNING_KEY_WORLD_READABLE")


def verify_storage(
    enrolment_dir: Path, data_dir: Path, *, mounts_file: str = "/proc/self/mountinfo",
    codespaces: bool | None = None,
) -> Enrolment:
    """Fail closed. Returns the enrolment only if storage AND signing capability both verify."""
    if codespaces is None:
        codespaces = os.getenv("CODESPACES", "").lower() == "true" or bool(os.getenv("CODESPACE_NAME", "").strip())
    if codespaces:
        raise IdentityError("CODESPACES_IS_EPHEMERAL")
    enrolment = load_enrolment(enrolment_dir)
    check_enrolment_protection(enrolment_dir, data_dir)
    fstype = filesystem_type(data_dir, mounts_file)
    if not fstype:
        raise IdentityError("FILESYSTEM_UNKNOWN")
    if fstype in REFUSED_FILESYSTEMS or fstype not in LOCAL_FILESYSTEMS:
        raise IdentityError("FILESYSTEM_NOT_ALLOWED")
    if not os.access(data_dir, os.W_OK):
        raise IdentityError("STORAGE_READ_ONLY")
    marker_path = data_dir / MARKER_NAME
    _require_owner_file(marker_path, "STORAGE_MARKER_MISSING", "STORAGE_MARKER")
    try:
        marker = json.loads(marker_path.read_text("utf-8"))
    except Exception:
        raise IdentityError("STORAGE_MARKER_MALFORMED")
    if (
        not isinstance(marker, dict) or marker.get("schema") != SCHEMA
        or not secrets.compare_digest(str(marker.get("storage_id", "")).encode(), enrolment.storage_id.encode())
        or not secrets.compare_digest(str(marker.get("host_id", "")).encode(), enrolment.host_id.encode())
    ):
        raise IdentityError("STORAGE_IDENTITY_MISMATCH")
    if enrolment.filesystem_id:
        try:
            current = f"{os.statvfs(data_dir).f_fsid:x}"
        except OSError:
            raise IdentityError("FILESYSTEM_UNKNOWN")
        if current != enrolment.filesystem_id:
            raise IdentityError("STORAGE_FILESYSTEM_CHANGED")
    load_signing_key(enrolment_dir, enrolment)
    return enrolment


def load_signing_key(enrolment_dir: Path, enrolment: Enrolment) -> ec.EllipticCurvePrivateKey:
    try:
        key = serialization.load_pem_private_key((enrolment_dir / "host-signing-key.pem").read_bytes(), None)
    except Exception:
        raise IdentityError("SIGNING_KEY_UNAVAILABLE")
    if not isinstance(key, ec.EllipticCurvePrivateKey) or not isinstance(key.curve, ec.SECP256R1):
        raise IdentityError("SIGNING_KEY_WRONG_TYPE")
    if b64u(spki_der(key.public_key())) != enrolment.public_key_spki_b64u:
        raise IdentityError("SIGNING_KEY_ENROLMENT_MISMATCH")
    return key


class ChallengeBook:
    """Single-use, short-lived, bounded server challenges (replay protection)."""

    def __init__(self, ttl: int = CHALLENGE_TTL_SECONDS, clock=time.time):
        self._ttl, self._clock = ttl, clock
        self._issued: dict[str, float] = {}
        self._lock = threading.Lock()

    def issue(self) -> tuple[str, int]:
        now = self._clock()
        with self._lock:
            self._issued = {k: v for k, v in self._issued.items() if v > now}
            while len(self._issued) >= MAX_OUTSTANDING_CHALLENGES:
                # Bounded memory without letting an anonymous flood lock the owner out for a full TTL.
                del self._issued[next(iter(self._issued))]
            challenge = b64u(secrets.token_bytes(32))
            self._issued[challenge] = now + self._ttl
            return challenge, self._ttl

    def consume(self, challenge: str) -> None:
        now = self._clock()
        with self._lock:
            expires = self._issued.pop(challenge, None)
        if expires is None or expires <= now:
            raise IdentityError("CHALLENGE_UNKNOWN_EXPIRED_OR_REUSED")


def signed_statement(
    enrolment_dir: Path, data_dir: Path, challenges: ChallengeBook, challenge: str, *,
    mounts_file: str = "/proc/self/mountinfo", codespaces: bool | None = None, clock=time.time,
) -> dict[str, Any]:
    """Consume a challenge, re-verify storage NOW, and sign. Public information only."""
    challenges.consume(challenge)
    enrolment = verify_storage(enrolment_dir, data_dir, mounts_file=mounts_file, codespaces=codespaces)
    key = load_signing_key(enrolment_dir, enrolment)
    statement = {
        "version": STATEMENT_VERSION, "host_id": enrolment.host_id, "storage_id": enrolment.storage_id,
        "host_profile": "PERSISTENT", "key_fingerprint": enrolment.fingerprint,
        "challenge": challenge, "issued_at": int(clock()), "valid_for_seconds": CHALLENGE_TTL_SECONDS,
    }
    payload = _canonical(statement)
    signature = key.sign(payload, ec.ECDSA(hashes.SHA256()))  # ASN.1 DER, verifiable by java.security
    return {"statement": statement, "statement_b64u": b64u(payload), "signature_b64u": b64u(signature)}


def public_identity(enrolment_dir: Path) -> dict[str, str]:
    enrolment = load_enrolment(enrolment_dir)
    return {
        "host_id": enrolment.host_id, "storage_id": enrolment.storage_id,
        "public_key_spki_b64u": enrolment.public_key_spki_b64u, "key_fingerprint": enrolment.fingerprint,
    }


def verify_statement(response: dict[str, Any], pinned_spki_b64u: str, expected_challenge: str,
                     *, now: float | None = None) -> dict[str, Any]:
    """Reference verifier (mirrored by the Android HostAttestationVerifier)."""
    try:
        payload = b64u_decode(response["statement_b64u"])
        key = serialization.load_der_public_key(b64u_decode(pinned_spki_b64u))
        key.verify(b64u_decode(response["signature_b64u"]), payload, ec.ECDSA(hashes.SHA256()))
        statement = json.loads(payload)
    except Exception:
        raise IdentityError("SIGNATURE_INVALID")
    if statement.get("version") != STATEMENT_VERSION or statement.get("host_profile") != "PERSISTENT":
        raise IdentityError("STATEMENT_INVALID")
    if statement.get("challenge") != expected_challenge:
        raise IdentityError("CHALLENGE_MISMATCH")
    if hashlib.sha256(b64u_decode(pinned_spki_b64u)).hexdigest() != statement.get("key_fingerprint"):
        raise IdentityError("KEY_FINGERPRINT_MISMATCH")
    age = (time.time() if now is None else now) - int(statement.get("issued_at", 0))
    if age < -30 or age > int(statement.get("valid_for_seconds", 0)):
        raise IdentityError("STATEMENT_STALE")
    return statement


def pairing_uri(enrolment_dir: Path, https_url: str) -> str:
    """URI shown to the owner (text/QR). It is the out-of-band trust anchor the phone pins."""
    from urllib.parse import quote, urlparse
    parsed = urlparse(https_url)
    if parsed.scheme != "https" or not parsed.hostname or parsed.username or parsed.query or parsed.fragment:
        raise IdentityError("PAIRING_URL_MUST_BE_PLAIN_HTTPS")
    e = load_enrolment(enrolment_dir)
    origin = f"https://{parsed.netloc}"
    return ("destinedfx://pair?v=1&url=" + quote(origin, safe="") + "&host=" + e.host_id
            + "&storage=" + e.storage_id + "&key=" + e.public_key_spki_b64u)
