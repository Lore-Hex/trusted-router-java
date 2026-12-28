#!/usr/bin/env python3
"""Copy one new version from a freshly built Maven repository into the published one.

Everything that is already published must be in the new files unchanged, and the only addition
may be the files of the given version.
"""
import argparse
import hashlib
from pathlib import Path
import shutil
import xml.etree.ElementTree as ET

PACKAGE = 'com/trustedrouter/trusted-router'
CHECKSUMS = ('md5', 'sha1', 'sha256', 'sha512')
METADATA = f'{PACKAGE}/maven-metadata.xml'


def with_checksums(names):
    return {name + suffix for name in names for suffix in ('', *('.' + kind for kind in CHECKSUMS))}


def files(root):
    found = {}
    for path in sorted((root / 'com').rglob('*')):
        if path.is_symlink():
            raise SystemExit(f'A link is not allowed: {path}')
        if path.is_file():
            found[path.relative_to(root).as_posix()] = path.read_bytes()
    return found


def versions(metadata):
    return [version.text for version in ET.fromstring(metadata).findall('versioning/versions/version')]


def check(published, built, version):
    """Return the names to copy, or stop with the reason."""
    stem = f'{PACKAGE}/{version}/trusted-router-{version}'
    release = with_checksums(stem + suffix for suffix in
                             ('.jar', '-sources.jar', '-javadoc.jar', '.pom', '.module'))
    metadata = with_checksums([METADATA])
    if any(name.startswith(f'{PACKAGE}/{version}/') for name in published):
        raise SystemExit(f'{version} is already published')
    for name, content in published.items():
        if name not in metadata and built.get(name) != content:
            raise SystemExit(f'A published file would change or go: {name}')
    expected = (published.keys() - metadata) | release | metadata
    if built.keys() != expected:
        raise SystemExit(f'Not the expected files: {sorted(built.keys() ^ expected)}')
    for name in release | metadata:
        base, _, kind = name.rpartition('.')
        if kind in CHECKSUMS and hashlib.new(kind, built[base]).hexdigest().encode() != built[name].strip():
            raise SystemExit(f'Wrong checksum: {name}')
    before = versions(published[METADATA]) if METADATA in published else []
    if versions(built[METADATA]) != [*before, version]:
        raise SystemExit(f'Wrong list of versions: {versions(built[METADATA])}')
    return release | metadata


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--site', type=Path, required=True)
    parser.add_argument('--built', type=Path, required=True)
    parser.add_argument('--version', required=True)
    args = parser.parse_args()
    for name in sorted(check(files(args.site), files(args.built), args.version)):
        target = args.site / name
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(args.built / name, target)
    print(f'Added {args.version}')


if __name__ == '__main__':
    main()
