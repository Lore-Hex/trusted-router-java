#!/usr/bin/env python3
"""Copy one new version from a freshly built Maven repository into the published one.

Everything that is already published must be in the new files unchanged, and the only addition
may be the files of the given version.
"""
import argparse
import hashlib
import io
import json
from pathlib import Path
import re
import shutil
import xml.etree.ElementTree as ET
from zipfile import BadZipFile, ZipFile

PACKAGE = 'com/trustedrouter/trusted-router'
CHECKSUMS = ('md5', 'sha1', 'sha256', 'sha512')
METADATA = f'{PACKAGE}/maven-metadata.xml'
POM = '{http://maven.apache.org/POM/4.0.0}'


def with_checksums(names):
    return {name + suffix for name in names for suffix in ('', *('.' + kind for kind in CHECKSUMS))}


def files(root):
    found = {}
    for path in [root / 'com', *sorted((root / 'com').rglob('*'))]:
        if path.is_symlink():
            raise SystemExit(f'A link is not allowed: {path}')
        if path.is_file():
            found[path.relative_to(root).as_posix()] = path.read_bytes()
    return found


def check_contents(built, stem, version):
    """The jars open and hold files, and every description names this SDK and version."""
    for suffix in ('.jar', '-sources.jar', '-javadoc.jar'):
        try:
            with ZipFile(io.BytesIO(built[stem + suffix])) as jar:
                usable = jar.testzip() is None and any('com/trustedrouter/' in name for name in jar.namelist())
        except BadZipFile:
            usable = False
        if not usable:
            raise SystemExit(f'Not a jar of this SDK: {stem + suffix}')
    coordinates = ('com.trustedrouter', 'trusted-router', version)
    try:
        pom = ET.fromstring(built[stem + '.pom'])
        named = tuple(pom.findtext(POM + tag) for tag in ('groupId', 'artifactId', 'version'))
        component = json.loads(built[stem + '.module'])['component']
        module = tuple(component[key] for key in ('group', 'module', 'version'))
    except (ET.ParseError, ValueError, KeyError, TypeError) as error:
        raise SystemExit(f'Unreadable description of {version}: {error!r}') from error
    if named != coordinates or module != coordinates:
        raise SystemExit(f'Wrong coordinates: {named}, {module}')


def check_metadata(content, versions):
    root = ET.fromstring(content)
    found = (root.tag, root.findtext('groupId'), root.findtext('artifactId'),
             root.findtext('versioning/latest'), root.findtext('versioning/release'),
             [version.text for version in root.findall('versioning/versions/version')])
    if found != ('metadata', 'com.trustedrouter', 'trusted-router', versions[-1], versions[-1], versions):
        raise SystemExit(f'Wrong list of versions: {found}')


def check(published, built, version):
    """Return the names to copy, or stop with the reason."""
    if not re.fullmatch(r'[0-9]+\.[0-9]+\.[0-9]+', version):
        raise SystemExit(f'Not a version: {version}')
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
    check_contents(built, stem, version)
    before = []
    if published:
        if METADATA not in published:
            raise SystemExit('The published list of versions is missing')
        before = [found.text for found in
                  ET.fromstring(published[METADATA]).findall('versioning/versions/version')]
        if set(before) != {name.split('/')[3] for name in published.keys() - metadata}:
            raise SystemExit(f'The published list does not match the published files: {before}')
    check_metadata(built[METADATA], [*before, version])
    return release | metadata


def main(arguments=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--site', type=Path, required=True)
    parser.add_argument('--built', type=Path, required=True)
    parser.add_argument('--version', required=True)
    args = parser.parse_args(arguments)
    for name in sorted(check(files(args.site), files(args.built), args.version)):
        target = args.site / name
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(args.built / name, target)
    print(f'Added {args.version}')


if __name__ == '__main__':
    main()
