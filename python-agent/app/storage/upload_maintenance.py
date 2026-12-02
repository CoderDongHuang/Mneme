"""Offline collection of crash leftovers in the exclusively owned upload namespace."""
import argparse
import hashlib
import json
import math
import os
from pathlib import Path, PurePosixPath
import re
import stat
import shutil
import sys
import tempfile
import time


STAGING_NAME = ".mneme-staging"
MANAGED_NAME = re.compile(r"mneme-upload-[a-z0-9_]{8}\.[a-z0-9]{1,10}\Z")


def _linked(attributes):
    return (stat.S_ISLNK(attributes.st_mode)
            or getattr(attributes, "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT)


def _directory(path):
    for parent in (*reversed(path.parents), path):
        attributes = parent.lstat()
        if _linked(attributes) or not stat.S_ISDIR(attributes.st_mode):
            raise ValueError("unsafe_staging_directory")


def staging_directory(upload_dir: Path, *, create=False):
    root = upload_dir.absolute() / STAGING_NAME
    # Check existing ancestors before mkdir, including Windows junctions.
    for parent in (*reversed(root.parents), root):
        if parent.exists() or parent.is_symlink():
            attributes = parent.lstat()
            if _linked(attributes) or not stat.S_ISDIR(attributes.st_mode):
                raise ValueError("unsafe_staging_directory")
    if create:
        root.mkdir(parents=True, exist_ok=True, mode=0o700)
        _directory(root)
    return root


def collect(upload_dir: Path, *, hours=24, apply=False, now=None):
    if type(hours) is not int or hours < 1:
        raise ValueError("invalid_retention_hours")
    clock = time.time() if now is None else now
    if not math.isfinite(clock):
        raise ValueError("invalid_clock")
    root = staging_directory(upload_dir)
    candidates, retained, unknown = [], 0, 0
    if root.exists():
        _directory(root)
        for path in root.iterdir():
            attributes = path.lstat()
            if _linked(attributes):
                raise ValueError("unsafe_staging_entry")
            if not MANAGED_NAME.fullmatch(path.name) or not stat.S_ISREG(attributes.st_mode):
                unknown += 1
            elif attributes.st_nlink != 1:
                raise ValueError("unsafe_staging_entry")
            elif attributes.st_mtime < clock - hours * 3600:
                candidates.append((path, attributes))
            else:
                retained += 1
    if apply:
        # Validate the entire snapshot before unlinking anything. Writers must be
        # stopped by the host launcher; age alone never proves a file is unused.
        for path, attributes in candidates:
            if path.lstat() != attributes:
                raise ValueError("staging_changed_stop_writers")
        for path, attributes in candidates:
            _directory(root)
            if path.lstat() != attributes:
                raise ValueError("staging_changed_stop_writers")
            path.unlink()
    return {"status": "completed" if apply else "planned", "files": len(candidates),
            "bytes": sum(attributes.st_size for _, attributes in candidates),
            "retained": retained, "unknown": unknown}


def collect_legacy(upload_dir, manifest, recovery_dir, *, hours=24, apply=False, now=None):
    """Reviewed, exact-byte legacy files. Durable recovery precedes every unlink."""
    if type(hours) is not int or hours < 1 or not isinstance(manifest, list):
        raise ValueError("invalid_legacy_policy")
    clock = time.time() if now is None else now
    if not math.isfinite(clock):
        raise ValueError("invalid_clock")
    root, recovery = upload_dir.absolute(), recovery_dir.absolute()
    _directory(root)
    _directory(recovery)
    if root.is_relative_to(recovery) or recovery.is_relative_to(root):
        raise ValueError("recovery_must_be_separate")
    candidates, retained, seen = [], 0, set()
    for entry in manifest:
        if not isinstance(entry, dict) or set(entry) != {"path", "sha256"}:
            raise ValueError("invalid_legacy_manifest")
        if not isinstance(entry['path'], str):
            raise ValueError("invalid_legacy_manifest")
        relative = PurePosixPath(entry["path"])
        digest = entry["sha256"]
        if (not isinstance(digest, str) or not re.fullmatch(r"[a-f0-9]{64}", digest)
                or relative.is_absolute() or not relative.parts or ".." in relative.parts
                or "\\" in entry["path"] or ":" in entry["path"] or relative.as_posix() != entry["path"]
                or entry["path"] in seen):
            raise ValueError("invalid_legacy_manifest")
        seen.add(entry["path"])
        path = root.joinpath(*relative.parts)
        _directory(path.parent)
        saved = recovery / digest
        if saved.exists() or saved.is_symlink():
            attributes = saved.lstat()
            if (_linked(attributes) or not stat.S_ISREG(attributes.st_mode) or attributes.st_nlink != 1
                    or _file_digest(saved) != digest):
                raise ValueError("invalid_legacy_recovery")
        if not path.exists() and not path.is_symlink():
            if not saved.is_file():
                raise ValueError("legacy_file_missing_without_recovery")
            continue
        attributes = path.lstat()
        if (_linked(attributes) or not stat.S_ISREG(attributes.st_mode) or attributes.st_nlink != 1
                or _file_digest(path) != digest):
            raise ValueError("legacy_file_changed")
        if attributes.st_mtime >= clock - hours * 3600:
            retained += 1
        else:
            candidates.append((path, attributes, saved, digest))
    if apply:
        # Copy all reviewed originals before deleting any. Interrupted copies
        # are private temporary files, and reruns validate completed copies.
        for path, attributes, saved, digest in candidates:
            if not saved.exists():
                temporary = None
                try:
                    with tempfile.NamedTemporaryFile(dir=recovery, prefix=".legacy-", delete=False) as output:
                        temporary = Path(output.name)
                        with path.open("rb") as source:
                            shutil.copyfileobj(source, output)
                        output.flush()
                        os.fsync(output.fileno())
                    if _file_identity(path.lstat()) != _file_identity(attributes) or _file_digest(temporary) != digest:
                        raise ValueError("legacy_file_changed")
                    os.replace(temporary, saved)
                    if os.name != 'nt':
                        descriptor = os.open(recovery, os.O_RDONLY | os.O_DIRECTORY)
                        try:
                            os.fsync(descriptor)
                        finally:
                            os.close(descriptor)
                finally:
                    if temporary is not None:
                        temporary.unlink(missing_ok=True)
        for path, attributes, saved, digest in candidates:
            _directory(path.parent)
            _directory(recovery)
            if (_file_identity(path.lstat()) != _file_identity(attributes)
                    or _file_digest(path) != digest or _file_digest(saved) != digest):
                raise ValueError("legacy_file_changed")
            path.unlink()
    return {"status": "completed" if apply else "planned", "files": len(candidates),
            "bytes": sum(attributes.st_size for _, attributes, _, _ in candidates),
            "retained": retained, "unknown": 0}


def _file_identity(attributes):
    # Hashing can update atime. Preserve identity and all write-related metadata.
    return (attributes.st_dev, attributes.st_ino, attributes.st_mode, attributes.st_nlink,
            attributes.st_size, attributes.st_mtime_ns, attributes.st_ctime_ns)


def _file_digest(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--upload-dir", required=True)
    parser.add_argument("--hours", type=int, default=24)
    parser.add_argument("--apply", action="store_true")
    parser.add_argument("--offline", action="store_true")
    parser.add_argument("--legacy", action="store_true")
    args = parser.parse_args()
    try:
        if args.apply and not args.offline:
            raise ValueError("offline_required")
        if args.legacy:
            receipt = collect_legacy(Path(args.upload_dir), json.load(sys.stdin), Path('/recovery'),
                                     hours=args.hours, apply=args.apply)
        else:
            receipt = collect(Path(args.upload_dir), hours=args.hours, apply=args.apply)
        print(json.dumps(receipt))
        return 0
    except (OSError, ValueError):
        print(json.dumps({"status": "failed", "code": "upload_maintenance_failed"}))
        return 1


if __name__ == "__main__":
    sys.exit(main())
