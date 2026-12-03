"""Reject stale executable jars before deploying a performance environment."""
import argparse
import hashlib
import io
import json
import sys
from pathlib import Path
from zipfile import ZipFile


SERVICES = ("user-service", "hotel-service", "reserve-service", "pay-service",
            "marketing-service", "task-service")


def digest(data):
    return hashlib.sha256(data).hexdigest()


def content_digest(archive, nested_digests=None):
    """Hash entry names/bytes, excluding ZIP timestamps; normalize rebuilt common jars."""
    nested_digests = nested_digests or {}
    entries = [(name, nested_digests[name] if name in nested_digests else digest(archive.read(name)))
               for name in sorted(archive.namelist()) if not name.endswith("/")]
    return digest(json.dumps(entries, separators=(",", ":")).encode("utf-8"))


def verify(root):
    common = list((root / "stayora-common/target").glob("stayora-common-*.jar"))
    if len(common) != 1:
        raise ValueError("Expected one current stayora-common jar; run clean verify")
    expected = common[0].read_bytes()
    common_classes = root / "stayora-common/target/classes"
    if not common_classes.is_dir() or not any(common_classes.rglob("*.class")):
        raise ValueError("Missing compiled common classes")
    with ZipFile(io.BytesIO(expected)) as archive:
        common_content_sha256 = content_digest(archive)
        for path in common_classes.rglob("*"):
            if path.is_file():
                entry = path.relative_to(common_classes).as_posix()
                if entry not in archive.namelist() or archive.read(entry) != path.read_bytes():
                    raise ValueError("Stale common jar entry: " + entry)
    results = []
    for service in SERVICES:
        jar = root / service / "target/app.jar"
        classes = root / service / "target/classes"
        if not classes.is_dir() or not any(classes.rglob("*.class")):
            raise ValueError("Missing compiled application classes: " + service)
        with ZipFile(jar) as archive:
            nested = [name for name in archive.namelist()
                      if name.startswith("BOOT-INF/lib/stayora-common-") and name.endswith(".jar")]
            if len(nested) != 1 or archive.read(nested[0]) != expected:
                raise ValueError("Stale or missing packaged common dependency: " + service)
            checked = 0
            entries = set(archive.namelist())
            for path in classes.rglob("*"):
                if path.is_file():
                    entry = "BOOT-INF/classes/" + path.relative_to(classes).as_posix()
                    if entry not in entries or archive.read(entry) != path.read_bytes():
                        raise ValueError("Stale application entry: " + service + "/" + entry)
                    checked += 1
            content_sha256 = content_digest(archive, {nested[0]: common_content_sha256})
        results.append(dict(service=service, jar=str(jar.relative_to(root)),
                            sha256=digest(jar.read_bytes()), common_sha256=digest(expected),
                            content_sha256=content_sha256, common_content_sha256=common_content_sha256,
                            checked_application_entries=checked))
    return dict(verified=True, common_jar=str(common[0].relative_to(root)), artifacts=results)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[2])
    parser.add_argument("--report", type=Path, required=True)
    args = parser.parse_args()
    try:
        report = verify(args.root.resolve())
    except Exception as failure:
        report = dict(verified=False, error=str(failure))
        args.report.write_text(json.dumps(report, indent=2), encoding="utf-8")
        print("Artifact verification failed: " + str(failure), file=sys.stderr)
        return 1
    args.report.write_text(json.dumps(report, indent=2), encoding="utf-8")
    print("PASS six executable jars match current application classes and common dependency")
    return 0


if __name__ == "__main__":
    sys.exit(main())
