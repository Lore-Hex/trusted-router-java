#!/usr/bin/env python3
"""Copy one new version from a freshly built Maven repository into the published one.

Everything that is already published must be in the new files unchanged, and the only addition
may be the files of the given version. Without --built, only check what is published.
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
# Each file of a version, and what one of the jars' own files is called.
SUFFIXES = {'.jar': '.class', '-sources.jar': '.java', '-javadoc.jar': '.html', '.pom': None, '.module': None}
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


def check_version(contents, version):
    """The jars open and hold the SDK, and every description names this SDK and version."""
    stem = f'{PACKAGE}/{version}/trusted-router-{version}'
    for suffix, kind in SUFFIXES.items():
        if kind is None:
            continue
        try:
            with ZipFile(io.BytesIO(contents[stem + suffix])) as jar:
                usable = jar.testzip() is None and jar.getinfo(f'com/trustedrouter/TrustedRouterClient{kind}').file_size
        except (BadZipFile, KeyError):
            usable = False
        if not usable:
            raise SystemExit(f'Not a jar of this SDK: {stem + suffix}')
    coordinates = ('com.trustedrouter', 'trusted-router', version)
    try:
        pom = ET.fromstring(contents[stem + '.pom'])
        named = tuple(pom.findtext(POM + tag) for tag in ('groupId', 'artifactId', 'version'))
        component = json.loads(contents[stem + '.module'])['component']
        module = tuple(component[key] for key in ('group', 'module', 'version'))
    except (ET.ParseError, ValueError, KeyError, TypeError) as error:
        raise SystemExit(f'Unreadable description of {version}: {error!r}') from error
    if named != coordinates or module != coordinates:
        raise SystemExit(f'Wrong coordinates: {named}, {module}')


def check_repository(contents):
    """Return the versions of a complete repository, oldest first, or stop with what is wrong."""
    if METADATA not in contents:
        raise SystemExit('The list of versions is missing')
    root = ET.fromstring(contents[METADATA])
    versions = [version.text for version in root.findall('versioning/versions/version')]
    for version in versions:
        if not re.fullmatch(r'[0-9]+\.[0-9]+\.[0-9]+', version or ''):
            raise SystemExit(f'Not a version: {version}')
    found = (root.tag, root.findtext('groupId'), root.findtext('artifactId'),
             root.findtext('versioning/latest'), root.findtext('versioning/release'))
    if not versions or found != ('metadata', 'com.trustedrouter', 'trusted-router', versions[-1], versions[-1]):
        raise SystemExit(f'Wrong list of versions: {found}, {versions}')
    expected = with_checksums([METADATA, *(f'{PACKAGE}/{version}/trusted-router-{version}{suffix}'
                                           for version in versions for suffix in SUFFIXES)])
    if contents.keys() != expected or len(set(versions)) != len(versions):
        raise SystemExit(f'Not the files of {versions}: {sorted(contents.keys() ^ expected)}')
    for name, content in contents.items():
        base, _, kind = name.rpartition('.')
        if kind in CHECKSUMS and hashlib.new(kind, contents[base]).hexdigest().encode() != content.strip():
            raise SystemExit(f'Wrong checksum: {name}')
    for version in versions:
        check_version(contents, version)
    return versions


def check(published, built, version):
    """Return the names to copy, or stop with the reason."""
    before = check_repository(published) if published else []
    if version in before:
        raise SystemExit(f'{version} is already published')
    metadata = with_checksums([METADATA])
    for name, content in published.items():
        if name not in metadata and built.get(name) != content:
            raise SystemExit(f'A published file would change or go: {name}')
    after = check_repository(built)
    if after != [*before, version]:
        raise SystemExit(f'Expected {version} after {before}, not {after}')
    return built.keys() - published.keys() | metadata


def main(arguments=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--site', type=Path, required=True)
    parser.add_argument('--built', type=Path)
    parser.add_argument('--version')
    args = parser.parse_args(arguments)
    if (args.built is None) != (args.version is None):
        parser.error('--built and --version belong together')
    if args.built is None:
        print(f'Complete and correct: {check_repository(files(args.site))}')
        return
    for name in sorted(check(files(args.site), files(args.built), args.version)):
        target = args.site / name
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(args.built / name, target)
    print(f'Added {args.version}')


if __name__ == '__main__':
    main()
