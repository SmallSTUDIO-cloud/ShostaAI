#!/usr/bin/env python3
"""Emit GitHub Actions ::error:: annotations for JUnit test failures.

CI runners upload logs to a CDN that is not always fetchable (e.g. from
restricted networks), so test failures can be invisible after the fact. This
script reads Gradle's XML test results (and optionally the Gradle console
log) and re-prints every failure as a workflow annotation, which IS visible
through the API.

Usage:
    ci-surface-test-failures.py <gradle-log-file> [results-glob ...]

Default results globs: app/build/test-results/testDebugUnitTest/TEST-*.xml

Note: GitHub truncates a step at 10 annotations - we cap the detail lines
accordingly so the FIRST failure always stays visible.
"""
import glob
import re
import sys
import xml.etree.ElementTree as ET

MAX_ANNOTATIONS = 10  # GitHub hard limit per step


def esc(s: str) -> str:
    """Escape a value for use inside a workflow command payload."""
    return s.replace('%', '%25').replace('\r', '%0D').replace('\n', ' ')


def main() -> int:
    log = sys.argv[1] if len(sys.argv) > 1 else ''
    globs = sys.argv[2:] or [
        'app/build/test-results/testDebugUnitTest/TEST-*.xml'
    ]
    emitted = 0

    def emit(level: str, title: str, msg: str) -> None:
        nonlocal emitted
        if emitted >= MAX_ANNOTATIONS:
            return
        emitted += 1
        print(f'::{level} title={title}::{msg}')

    # 1) Console-log lines: gradle "X > y FAILED" markers and compiler errors.
    seen_failed_tests = set()
    if log:
        try:
            with open(log, encoding='utf-8', errors='replace') as f:
                for line in f:
                    s = line.strip()
                    if not s:
                        continue
                    if s.startswith('e: ') or ' FAILED' in s:
                        emit('error', 'gradle', esc(s[:400]))
                    m = re.search(r'>(\S+)\s+FAILED', s)
                    if m:
                        seen_failed_tests.add(m.group(1))
        except OSError:
            pass

    # 2) JUnit XML: precise failure messages + a few stack lines.
    found_xml = False
    for pat in globs:
        for path in sorted(glob.glob(pat)):
            found_xml = True
            try:
                root = ET.parse(path).getroot()
            except (ET.ParseError, OSError):
                continue
            for tc in root.iter('testcase'):
                problems = list(tc.iter('failure')) + list(tc.iter('error'))
                if not problems:
                    continue
                name = f"{tc.get('classname')}.{tc.get('name')}"
                for p in problems:
                    msg = (p.get('message') or 'test failed')
                    emit('error', 'test-failure', esc(f'{name}: {msg}'[:600]))
                    detail_lines = [
                        ln.strip() for ln in (p.text or '').splitlines()
                        if ln.strip()
                        and not ln.strip().startswith('at ')
                        and not ln.strip().startswith('Caused by')
                        and not ln.strip().startswith('...')
                    ]
                    for ln in detail_lines[:3]:
                        emit('error', 'test-detail', esc(ln[:400]))
                    if emitted >= MAX_ANNOTATIONS:
                        break
                if emitted >= MAX_ANNOTATIONS:
                    break
            if emitted >= MAX_ANNOTATIONS:
                break
        if emitted >= MAX_ANNOTATIONS:
            break

    if emitted == 0 and not found_xml:
        emit('warning', 'test-annotation',
             'no JUnit XML results found - the build likely failed before '
             'tests ran; check the gradle log')
    return 0


if __name__ == '__main__':
    sys.exit(main())