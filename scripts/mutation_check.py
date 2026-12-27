#!/usr/bin/env python3
"""Run recorded boundary mutants in an isolated copy; Python 3 stdlib only."""
import argparse
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
# cmd.exe, which runs gradlew.bat, takes a command line of 8,191 characters at most.
MAX_NAMES = 6000
# The groups that a run can ask for.
GROUPS = ('boundary', 'batches')


def _newline_native(pattern: str, source: bytes) -> bytes:
    """Encode a recorded pattern using the newline convention of the checkout (CRLF on Windows)."""
    encoded = pattern.encode()
    return encoded.replace(b'\n', b'\r\n') if b'\r\n' in source else encoded

def run(work, tests, log, task='test', seconds=240):
    wrapper = 'gradlew.bat' if os.name == 'nt' else './gradlew'
    command = [wrapper, task, '--offline', '--no-build-cache', '--console=plain', '-PmutationRuntime',
               '-x', 'boundaryCheck', '-x', 'jacocoTestReport']
    for test in sorted(set(tests)):
        command.extend(['--tests', test])
    # No old XML may count as a killed mutation.
    shutil.rmtree(work / 'build/test-results', ignore_errors=True)
    with log.open('w') as output:
        return subprocess.run(command, cwd=work, stdout=output, stderr=subprocess.STDOUT,
                              timeout=seconds).returncode


def reported(work, test):
    """What the last run reports of this test, whichever task it belongs to."""
    class_name, method = test.rsplit('.', 1)
    reports = (work / 'build/test-results').glob('*/TEST-' + class_name + '.xml')
    return [case for report in reports for case in ET.parse(report).findall('.//testcase')
            if case.get('name') in (method, method + '()')]


def failed_test(work, test):
    return any(case.find('failure') is not None for case in reported(work, test))


def passed_test(work, test):
    cases = reported(work, test)
    return bool(cases) and all(case.find(word) is None for case in cases for word in ('failure', 'error', 'skipped'))


def group_of(item):
    return item.get('group', 'boundary')


def misnamed(mutations):
    """What is wrong with the names in the complete list, or None. No run would have a row of any other group in it."""
    ids = [item['id'] for item in mutations]
    twice = sorted({name for name in ids if ids.count(name) > 1})
    if twice:
        return f'more than one mutation has this id: {", ".join(twice)}'
    others = [f"{item['id']} ({group_of(item)})" for item in mutations if group_of(item) not in GROUPS]
    return f'no run asks for the group of these mutations: {", ".join(others)}' if others else None


def task_of(item):
    """The Gradle task that runs a mutation's test: sigstoreTest for those that need the Sigstore library."""
    return item.get('task', 'test')


def parts(mutations):
    """Each task with its tests, in lists whose names fit into one command line."""
    for task in sorted({task_of(item) for item in mutations}):
        part, length = [], 0
        for test in sorted({item['test'] for item in mutations if task_of(item) == task}):
            if part and length + len(test) > MAX_NAMES:
                yield task, part
                part, length = [], 0
            part.append(test)
            length += len(' --tests ' + test)
        yield task, part


def unchanged(work, mutations, log):
    """What goes wrong when the named tests run on the sources as they are, or None."""
    for task, tests in parts(mutations):
        if run(work, tests, log, task, seconds=900):
            return f'baseline failed; see {log}'
        missing = [test for test in tests if not passed_test(work, test)]
        if missing:
            return f'no such test, or it did not run here: {", ".join(missing)}'
    return None


def side_by_side(args, number, of):
    """Runs this script once for each job, on that job's part of the mutations, in a copy of its own."""
    command = [sys.executable, str(Path(__file__).resolve())] + (['--group', args.group] if args.group else [])
    jobs = [subprocess.Popen(command + ['--shard', f'{number + of * job}/{of * args.jobs}'])
            for job in range(args.jobs)]
    return max([job.wait() for job in jobs], key=abs)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--only', help='Run one mutation id (baseline still required)')
    parser.add_argument('--group', choices=GROUPS, help='Run the mutations of one group only')
    parser.add_argument('--shard', default='1/1', help='Run the Kth of N parts of the list, given as K/N')
    parser.add_argument('--jobs', type=int, default=1, help='Run in this many isolated copies side by side')
    args = parser.parse_args()
    shard = re.fullmatch('([0-9]{1,4})/([0-9]{1,4})', args.shard)
    number, of = (int(part) for part in shard.groups()) if shard else (0, 0)
    if not 1 <= number <= of or args.jobs < 1 or (args.only and args.jobs > 1):
        parser.error('--shard takes K/N with K from 1 to N, and --jobs a number from 1, without --only')
    mutations = json.loads((ROOT / 'scripts/mutations.json').read_text())
    # Before any is chosen: a row whose group is misspelled would be left out of every run, and nobody would see it.
    wrong = misnamed(mutations)
    if wrong:
        print(f'ERROR: {wrong}', flush=True)
        return 1
    if args.jobs > 1:
        return side_by_side(args, number, of)
    if args.group:
        mutations = [item for item in mutations if group_of(item) == args.group]
    if args.only:
        mutations = [item for item in mutations if item['id'] == args.only]
        if not mutations:
            parser.error('unknown mutation id')
    mutations = mutations[number - 1::of]
    if not mutations:
        parser.error('no mutation is in this group or part')
    start = time.monotonic()
    output = ROOT / 'build/mutation-results'
    if of > 1:
        output = output / f'part-{number}-of-{of}'
    output.mkdir(parents=True, exist_ok=True)
    results = []
    success = True
    with tempfile.TemporaryDirectory(prefix='tr-java-mutations-') as temporary:
        work = Path(temporary) / 'java'
        shutil.copytree(ROOT, work, ignore=shutil.ignore_patterns(
            '.git', '.gradle', 'build', '__pycache__', '.idea'))
        # Check all patterns before spending time on Gradle; never silently skip stale records.
        for item in mutations:
            source = (work / item['file']).read_bytes()
            count = source.count(_newline_native(item['before'], source))
            if count != 1:
                print(f"STALE {item['id']}: expected exactly one before pattern, found {count}", flush=True)
                return 1
        wrong = unchanged(work, mutations, output / 'baseline.log')
        if wrong:
            print(f'ERROR: {wrong}', flush=True)
            return 1
        for item in mutations:
            path = work / item['file']
            original = path.read_bytes()
            began = time.monotonic()
            status = 'ERROR'
            try:
                before = _newline_native(item['before'], original)
                if original.count(before) != 1:
                    raise ValueError(f"stale mutation {item['id']}")
                path.write_bytes(original.replace(before, _newline_native(item['after'], original), 1))
                code = run(work, [item['test']], output / (item['id'] + '.log'), task_of(item))
                status = 'KILLED' if code and failed_test(work, item['test']) else ('SURVIVED' if code == 0 else 'ERROR')
            finally:
                # Restore exact bytes from memory even on timeout, error or Ctrl-C.
                path.write_bytes(original)
                if path.read_bytes() != original:
                    raise RuntimeError(f'failed to restore {path}')
            elapsed = time.monotonic() - began
            results.append({'id': item['id'], 'test': item['test'], 'status': status, 'seconds': round(elapsed, 3)})
            print(f'{status} {item["id"]}: {elapsed:.2f}s', flush=True)
            success &= status == 'KILLED'
        # A test that fails by itself, as one does when a file that it reads is gone, notices any change.
        wrong = unchanged(work, mutations, output / 'restored.log')
        if wrong:
            print(f'ERROR: with the sources restored after the last mutation: {wrong}', flush=True)
            success = False
    elapsed = time.monotonic() - start
    (output / 'results.json').write_text(json.dumps({'seconds': round(elapsed, 3), 'passes_again': not wrong, 'results': results}, indent=2) + '\n')
    print(f'Mutation wall time: {elapsed:.2f}s; {sum(r["status"] == "KILLED" for r in results)}/{len(results)} killed.', flush=True)
    if elapsed > 300 and of == 1:
        print('Wall time exceeded five minutes; see audit notes before expanding the mutation set.', flush=True)
    return 0 if success else 1


if __name__ == '__main__':
    sys.exit(main())
