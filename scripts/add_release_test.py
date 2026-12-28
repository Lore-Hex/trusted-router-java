#!/usr/bin/env python3
"""Tests of add_release.py: a published version never changes."""
import hashlib
import unittest

from add_release import CHECKSUMS, METADATA, PACKAGE, check


def with_sums(files):
    return files | {f'{name}.{kind}': hashlib.new(kind, content).hexdigest().encode()
                    for name, content in files.items() for kind in CHECKSUMS}


def repository(*versions):
    files = {f'{PACKAGE}/{version}/trusted-router-{version}{suffix}': (version + suffix).encode()
             for version in versions
             for suffix in ('.jar', '-sources.jar', '-javadoc.jar', '.pom', '.module')}
    listed = ''.join(f'<version>{version}</version>' for version in versions)
    files[METADATA] = f'<metadata><versioning><versions>{listed}</versions></versioning></metadata>'.encode()
    return with_sums(files)


class AddReleaseTests(unittest.TestCase):
    def refuses(self, reason, published, built, version='0.2.0'):
        with self.assertRaises(SystemExit) as stopped:
            check(published, built, version)
        self.assertIn(reason, str(stopped.exception))

    def test_the_first_version_and_a_later_one(self):
        self.assertEqual(check({}, repository('0.1.0'), '0.1.0'), repository('0.1.0').keys())
        added = check(repository('0.1.0'), repository('0.1.0', '0.2.0'), '0.2.0')
        self.assertEqual(len(added), 30)
        self.assertFalse([name for name in added if '/0.1.0/' in name])

    def test_a_published_version_is_refused(self):
        self.refuses('already published', repository('0.2.0'), repository('0.2.0'))

    def test_a_published_file_cannot_change_or_go(self):
        jar = f'{PACKAGE}/0.1.0/trusted-router-0.1.0.jar'
        built = repository('0.1.0', '0.2.0')
        self.refuses('would change or go', repository('0.1.0'), built | with_sums({jar: b'other'}))
        self.refuses('would change or go', repository('0.1.0'), repository('0.2.0'))

    def test_files_beyond_the_version_are_refused(self):
        built = repository('0.1.0', '0.2.0')
        self.refuses('Not the expected files', repository('0.1.0'), built | {'com/other/x.jar': b''})
        del built[f'{PACKAGE}/0.2.0/trusted-router-0.2.0.pom']
        self.refuses('Not the expected files', repository('0.1.0'), built)

    def test_a_wrong_checksum_is_refused(self):
        built = repository('0.1.0', '0.2.0')
        built[f'{PACKAGE}/0.2.0/trusted-router-0.2.0.jar'] = b'other'
        self.refuses('Wrong checksum', repository('0.1.0'), built)

    def test_the_list_must_keep_the_older_versions(self):
        built = repository('0.1.0', '0.2.0')
        built |= {name: content for name, content in repository('0.2.0').items() if name.startswith(METADATA)}
        self.refuses('Wrong list of versions', repository('0.1.0'), built)


if __name__ == '__main__':
    unittest.main()
