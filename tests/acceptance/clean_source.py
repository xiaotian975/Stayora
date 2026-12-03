"""Stage the delivered Git-visible source, including uncommitted new files.

Never edits the original target directories or includes local secrets/tools/evidence.
Run from the repository root; the destination must be new and inside .tools.
"""
import argparse
import hashlib
import json
import shutil
import subprocess
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile


def stage(destination, report, archive=None):
    root = Path.cwd()
    destination = root / destination
    # Reject parent traversal without relying on virtual filesystem resolve().
    relative = destination.relative_to(root)
    if relative.parts[0] != '.tools' or '..' in relative.parts:
        raise ValueError('Destination must be a new directory inside .tools')
    if destination.exists():
        raise ValueError('Refusing to overwrite an existing source snapshot')
    names = subprocess.check_output(
        ['git', 'ls-files', '-z', '--cached', '--others', '--exclude-standard'])
    records = []
    for raw in sorted(set(names.split(b'\0'))):
        if not raw:
            continue
        name = raw.decode('utf-8')
        path = Path(name)
        if path.is_absolute() or '..' in path.parts:
            raise ValueError('Unexpected source path')
        if any(p in {'.git', '.tools', '.aws', '.ssh', '.codex', '.agents',
                     'target', 'evidence', '__pycache__'} for p in path.parts):
            continue
        if path.name.startswith('.env') and not path.name.endswith('.example'):
            continue
        if path.suffix.lower() in {'.pem', '.key', '.p12', '.pfx'}:
            continue
        source = root / path
        if source.is_symlink():
            raise ValueError('Source snapshot does not accept symlinks: ' + name)
        if not source.is_file():
            continue  # Git-visible deletions are intentionally absent.
        data = source.read_bytes()
        target = destination / path
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(source, target)
        records.append({'path': path.as_posix(), 'sha256': hashlib.sha256(data).hexdigest()})
    report.parent.mkdir(parents=True, exist_ok=True)
    result = {'source': str(destination), 'files': records}
    if archive:
        archive.parent.mkdir(parents=True, exist_ok=True)
        if archive.exists():
            raise ValueError('Refusing to overwrite an existing source archive')
        with ZipFile(archive, 'w', compression=ZIP_DEFLATED) as zipped:
            for row in records:
                zipped.write(destination / row['path'], 'Stayora/' + row['path'])
        result['archive'] = str(archive)
        result['archiveSha256'] = hashlib.sha256(archive.read_bytes()).hexdigest()
    report.write_text(json.dumps(result, indent=2), encoding='utf-8')
    print('Staged %s source files in %s' % (len(records), destination))


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--destination', type=Path, required=True)
    parser.add_argument('--report', type=Path, required=True)
    parser.add_argument('--archive', type=Path)
    args = parser.parse_args()
    stage(args.destination, args.report, args.archive)
