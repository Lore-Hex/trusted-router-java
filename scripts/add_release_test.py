#!/usr/bin/env python3
"""Tests of add_release.py and unchanged_files.sh: a published version never changes."""
import contextlib
import hashlib
import io
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from zipfile import ZipFile, ZipInfo

from add_release import check, files, main

PACKAGE = 'com/trustedrouter/trusted-router'
METADATA = f'{PACKAGE}/maven-metadata.xml'
SUFFIXES = ('.jar', '-sources.jar', '-javadoc.jar', '.pom', '.module')


def summed(name, content):
    """The file and its four checksums, written out so that a missing kind is noticed."""
    return {
        name: content,
        name + '.md5': hashlib.md5(content).hexdigest().encode(),
        name + '.sha1': hashlib.sha1(content).hexdigest().encode(),
        name + '.sha256': hashlib.sha256(content).hexdigest().encode(),
        name + '.sha512': hashlib.sha512(content).hexdigest().encode(),
    }


def jar(suffix, text, name='com/trustedrouter/TrustedRouterClient'):
    out = io.BytesIO()
    kind = {'.jar': '.class', '-sources.jar': '.java', '-javadoc.jar': '.html'}[suffix]
    with ZipFile(out, 'w') as archive:
        # A fixed time, so that the same text always gives the same bytes.
        archive.writestr(ZipInfo(name + kind, (2026, 1, 1, 0, 0, 0)), text)
    return out.getvalue()


def pom(version, artifact='trusted-router'):
    return (f'<project xmlns="http://maven.apache.org/POM/4.0.0"><groupId>com.trustedrouter</groupId>'
            f'<artifactId>{artifact}</artifactId><version>{version}</version></project>').encode()


def listing(*versions, release=None, root='metadata', artifact='trusted-router'):
    listed = ''.join(f'<version>{version}</version>' for version in versions)
    return (f'<{root}><groupId>com.trustedrouter</groupId><artifactId>{artifact}</artifactId><versioning>'
            f'<latest>{versions[-1]}</latest><release>{release or versions[-1]}</release>'
            f'<versions>{listed}</versions></versioning></{root}>').encode()


def repository(*versions):
    found = summed(METADATA, listing(*versions))
    for version in versions:
        module = {'component': {'group': 'com.trustedrouter', 'module': 'trusted-router', 'version': version}}
        for suffix in SUFFIXES:
            content = {'.pom': pom(version), '.module': json.dumps(module).encode()}.get(suffix)
            content = content or jar(suffix, version)
            found |= summed(f'{PACKAGE}/{version}/trusted-router-{version}{suffix}', content)
    return found


def write(root, contents):
    for name, content in contents.items():
        (root / name).parent.mkdir(parents=True, exist_ok=True)
        (root / name).write_bytes(content)


class AddReleaseTests(unittest.TestCase):
    def setUp(self):
        self.old = repository('0.1.0')
        self.new = repository('0.1.0', '0.2.0')
        self.stem = f'{PACKAGE}/0.2.0/trusted-router-0.2.0'

    def refuses(self, reason, built, published=None, version='0.2.0'):
        with self.assertRaises(SystemExit) as stopped:
            check(self.old if published is None else published, built, version)
        self.assertIn(reason, str(stopped.exception))

    def test_the_first_version_and_a_later_one(self):
        self.assertEqual(check({}, self.old, '0.1.0'), self.old.keys())
        added = check(self.old, self.new, '0.2.0')
        self.assertEqual(len(added), 30)
        self.assertFalse([name for name in added if '/0.1.0/' in name])

    def test_a_published_version_is_refused(self):
        self.refuses('already published', self.new, published=self.new)

    def test_only_a_plain_version_is_accepted(self):
        for version in ('0.2.0/x', '../0.2.0', '0.2', '0.2.0-SNAPSHOT', ''):
            with self.subTest(version=version):
                self.refuses('Not a version', repository('0.1.0', version), version=version)
        self.refuses("Expected 0.3.0 after ['0.1.0'], not ['0.1.0', '0.2.0']", self.new, version='0.3.0')

    def test_a_published_file_cannot_change_or_go(self):
        name = f'{PACKAGE}/0.1.0/trusted-router-0.1.0.jar'
        self.refuses(f'would change or go: {name}', self.new | summed(name, jar('.jar', 'other')))
        self.refuses('would change or go', repository('0.2.0'))

    def test_files_beyond_the_version_are_refused(self):
        self.refuses('Not the files of', self.new | {'com/other/x.jar': b''})
        for name in (self.stem + '.pom', self.stem + '.jar.sha512'):
            with self.subTest(name=name):
                self.refuses('Not the files of', {key: self.new[key] for key in self.new if key != name})

    def test_what_is_published_must_be_complete_too(self):
        name = f'{PACKAGE}/0.1.0/trusted-router-0.1.0'
        for case, reason, published in (
                ('one file only', 'Not the files of', summed(METADATA, listing('0.1.0')) | {name + '.jar': b'x'}),
                ('an extra file', 'Not the files of', self.old | {f'{PACKAGE}/0.1.0/extra.txt': b'x'}),
                ('no list', 'list of versions is missing', {name + '.jar': b'x'}),
                ('an unlisted version', 'Not the files of', self.new | summed(METADATA, listing('0.1.0'))),
                ('a listed version without files', 'Not the files of',
                 self.old | summed(METADATA, listing('0.0.9', '0.1.0'))),
                ('a listed version twice', 'Not the files of',
                 self.old | summed(METADATA, listing('0.1.0', '0.1.0'))),
                ('a wrong jar', 'Not a jar', self.old | summed(name + '.jar', b'x'))):
            with self.subTest(case=case):
                self.refuses(reason, self.new, published=published)

    def test_every_kind_of_checksum_is_checked(self):
        for name in (self.stem + '.jar', METADATA):
            for kind in ('md5', 'sha1', 'sha256', 'sha512'):
                with self.subTest(name=name, kind=kind):
                    self.refuses(f'Wrong checksum: {name}.{kind}', self.new | {f'{name}.{kind}': b'0'})

    def test_unusable_files_are_refused_even_with_right_checksums(self):
        folder = io.BytesIO()
        with ZipFile(folder, 'w') as archive:
            archive.writestr('com/trustedrouter/', b'')
        for suffix in ('.jar', '-sources.jar', '-javadoc.jar'):
            for case, content in (('no zip', b''), ('a folder only', folder.getvalue()),
                                  ('an empty file', jar(suffix, '')),
                                  ('another file', jar(suffix, 'x', name='com/trustedrouter/Other'))):
                with self.subTest(suffix=suffix, case=case):
                    self.refuses('Not a jar', self.new | summed(self.stem + suffix, content))
        for suffix in ('.pom', '.module'):
            with self.subTest(suffix=suffix):
                self.refuses('Unreadable description', self.new | summed(self.stem + suffix, b''))
        self.refuses('Wrong coordinates', self.new | summed(self.stem + '.pom', pom('0.2.0', 'other')))
        self.refuses('Wrong coordinates', self.new | summed(self.stem + '.pom', pom('0.3.0')))

    def test_the_list_of_versions_must_be_right(self):
        for case, content in {
            'another release': listing('0.1.0', '0.2.0', release='0.1.0'),
            'another root': listing('0.1.0', '0.2.0', root='other'),
            'another artifact': listing('0.1.0', '0.2.0', artifact='other'),
        }.items():
            with self.subTest(case=case):
                self.refuses('Wrong list of versions', self.new | summed(METADATA, content))
        self.refuses('Expected 0.2.0 after', self.new | summed(METADATA, listing('0.2.0', '0.1.0')))

    def test_the_program_checks_what_is_published(self):
        with tempfile.TemporaryDirectory() as temporary, contextlib.redirect_stdout(io.StringIO()) as printed:
            write(Path(temporary), self.new)
            main(['--site', temporary])
            self.assertIn("['0.1.0', '0.2.0']", printed.getvalue())
            (Path(temporary) / PACKAGE / 'extra').write_bytes(b'')
            with self.assertRaises(SystemExit):
                main(['--site', temporary])

    def test_the_program_copies_the_new_version(self):
        with tempfile.TemporaryDirectory() as temporary:
            site, built = Path(temporary, 'site'), Path(temporary, 'built')
            write(site, self.old)
            write(built, self.new)
            with contextlib.redirect_stdout(io.StringIO()):
                main(['--site', str(site), '--built', str(built), '--version', '0.2.0'])
            self.assertEqual(files(site), self.new)

    def test_links_are_refused(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            write(root / 'real', self.old)
            write(root / 'inside', self.old)
            (root / 'whole').mkdir()
            (root / 'whole/com').symlink_to(root / 'real/com')
            (root / 'inside/com/other').symlink_to(root / 'real/com')
            for name in ('whole', 'inside'):
                with self.subTest(name=name), self.assertRaises(SystemExit) as stopped:
                    files(root / name)
                self.assertIn('A link is not allowed', str(stopped.exception))


class UnchangedFilesTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.git('init', '-q')
        self.commit({'README.md': b'1'})
        self.commit(repository('0.1.0'))
        self.commit(repository('0.1.0', '0.2.0') | {'README.md': b'2'})
        self.jar = f'{PACKAGE}/0.1.0/trusted-router-0.1.0.jar'

    def git(self, *arguments):
        subprocess.run(['git', '-c', 'user.name=t', '-c', 'user.email=t@example.com', '-c', 'commit.gpgsign=false',
                        *arguments], cwd=self.root, check=True, capture_output=True)

    def commit(self, contents):
        write(self.root, contents)
        self.git('add', '-A')
        self.git('commit', '-q', '-m', 'x')

    def result(self):
        script = Path(__file__).with_name('unchanged_files.sh')
        return subprocess.run([str(script), str(self.root)], capture_output=True, text=True)

    def test_added_versions_are_fine(self):
        self.assertEqual(self.result().returncode, 0, self.result())

    def test_a_changed_file_is_found_even_if_it_was_changed_back(self):
        original = (self.root / self.jar).read_bytes()
        self.commit({self.jar: b'other'})
        self.commit({self.jar: original})
        self.assertEqual(self.result().returncode, 1)
        self.assertIn(self.jar, self.result().stdout)

    def test_a_removed_file_is_found(self):
        self.git('rm', '-q', self.jar)
        self.git('commit', '-q', '-m', 'x')
        self.assertEqual(self.result().returncode, 1)
        self.assertIn(self.jar, self.result().stdout)


if __name__ == '__main__':
    unittest.main()
