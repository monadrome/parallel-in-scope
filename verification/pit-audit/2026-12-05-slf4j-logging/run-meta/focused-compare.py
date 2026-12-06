#!/usr/bin/env python3
"""Compare two PIT mutations.xml runs for PR #127 without changing either report.

usage: python3 -I pr127-pit-compare.py REPO BROAD_XML FOCUSED_XML BASE HEAD

Mutants match on (class, method, descriptor, line, mutator, indexes, blocks, description).
A line counts as PR-changed when it is on the new side of `git diff -U0 BASE HEAD` for the
root production package; core/src/main is identical at d70afc3b and 1f303463.
"""
import collections
import re
import subprocess
import sys
import xml.etree.ElementTree as ET

repo, broad_xml, focus_xml, base, head = sys.argv[1:6]
PKG = 'core/src/main/java/io/github/monadrome/parallelinscope/'


def key(m):
    return (m.findtext('mutatedClass'), m.findtext('mutatedMethod'),
            m.findtext('methodDescription'), m.findtext('lineNumber'),
            m.findtext('mutator'),
            tuple(i.text for i in m.find('indexes')),
            tuple(b.text for b in m.find('blocks')),
            m.findtext('description'))


def load(path):
    run = {}
    for m in ET.parse(path).getroot().iter('mutation'):
        k = key(m)
        if k in run:
            raise SystemExit(f'duplicate mutant key in {path}: {k}')
        run[k] = m
    return run


def changed_lines():
    out = subprocess.run(['git', '-C', repo, 'diff', '-U0', base, head, '--', PKG],
                         check=True, capture_output=True, text=True).stdout
    lines, current = collections.defaultdict(set), None
    for row in out.splitlines():
        if row.startswith('+++ '):
            current = row[6:].rsplit('/', 1)[-1] if row.startswith('+++ b/') else None
        elif row.startswith('@@') and current:
            hunk = re.match(r'@@ -\S+ \+(\d+)(?:,(\d+))? @@', row)
            start, count = int(hunk.group(1)), int(hunk.group(2) or '1')
            lines[current].update(range(start, start + count))
    return lines


broad, focus = load(broad_xml), load(focus_xml)
changed = changed_lines()


def is_changed(k, m):
    return int(k[3]) in changed.get(m.findtext('sourceFile'), ())


def label(k, m):
    cls = k[0].rsplit('.', 1)[-1]
    mutator = k[4].rsplit('.', 1)[-1]
    flag = 'PR-changed' if is_changed(k, m) else 'unchanged'
    return f'{cls}#{k[1]} L{k[3]} {mutator} idx{",".join(k[5])} [{flag}] {k[7]}'


def killing_test(m):
    found = re.search(r'\[method:([^(\]]+)', m.findtext('killingTest') or '')
    return found.group(1) if found else '-'


def counts(run):
    return dict(sorted(collections.Counter(m.get('status') for m in run.values()).items()))


print('broad raw:', counts(broad), 'total', len(broad))
print('focused raw:', counts(focus), 'total', len(focus))
common = set(broad) & set(focus)
only_focus = set(focus) - set(broad)
only_classes = collections.Counter(k[0].rsplit('.', 1)[-1] for k in only_focus)
print(f'common {len(common)}; focused-only {len(only_focus)} {dict(only_classes)}')

print('\ntransitions on common mutants (broad -> focused):')
transitions = collections.Counter((broad[k].get('status'), focus[k].get('status')) for k in common)
for (before, after), n in sorted(transitions.items()):
    print(f'  {before:12s} -> {after:12s} {n}')

print('\nbroad TIMED_OUT -> focused status:')
for k in sorted(k for k in common if broad[k].get('status') == 'TIMED_OUT'):
    print(f'  {focus[k].get("status"):10s} {label(k, focus[k])}')

print('\nfocused non-KILLED whose broad status differs:')
for k in sorted(common):
    before, after = broad[k].get('status'), focus[k].get('status')
    if after != 'KILLED' and before != after:
        print(f'  broad {before} -> focused {after}: {label(k, focus[k])}; '
              f'broad killing test {killing_test(broad[k])}; '
              f'tests run broad {broad[k].get("numberOfTestsRun")} focused {focus[k].get("numberOfTestsRun")}')

print('\nfocused-only non-KILLED (classes outside the broad change scope):')
for k in sorted(only_focus):
    if focus[k].get('status') != 'KILLED':
        print(f'  {focus[k].get("status")}: {label(k, focus[k])}')

print('\nfocused non-KILLED on PR-changed lines:')
hits = [k for k in sorted(focus) if focus[k].get('status') != 'KILLED' and is_changed(k, focus[k])]
for k in hits:
    print(f'  {focus[k].get("status")}: {label(k, focus[k])}')
if not hits:
    print('  none')
