#!/usr/bin/env python3
"""Tests for the semantic test runner's progress counter."""
from __future__ import annotations

import re
import subprocess
import sys
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
RUNNER = HERE / "run_semantic_tests.py"

ANSI_RE = re.compile(r"\x1b\[[0-9;]*m")
RESULT_RE = re.compile(r"^\[(\d+)/(\d+)\]\s+(?:PASS|FAIL|SKIP)\s")


def clean(line: str) -> str:
    return ANSI_RE.sub("", line).replace("\f", "")


class RunnerProgressTests(unittest.TestCase):
    def run_runner(self, *args: str) -> subprocess.CompletedProcess:
        return subprocess.run(
            [sys.executable, str(RUNNER), *args],
            cwd=str(HERE.parent),
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=120,
        )

    def test_counter_numbers_every_check(self) -> None:
        proc = self.run_runner("--filter", "13_generics", "-v")
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)

        matches = [RESULT_RE.match(clean(ln)) for ln in proc.stdout.splitlines()]
        counters = [(int(m.group(1)), int(m.group(2))) for m in matches if m]
        self.assertTrue(counters, "runner must print [i/N] before each result:\n" + proc.stdout)

        totals = {total for _, total in counters}
        self.assertEqual(len(totals), 1, f"inconsistent totals: {totals}")
        total = totals.pop()
        self.assertEqual([i for i, _ in counters], list(range(1, total + 1)))
        self.assertEqual(len(counters), total)
        self.assertIn(f"Total: {total}", proc.stdout)

    def test_build_reports_compile_and_exe_time(self) -> None:
        proc = self.run_runner("--filter", "13_generics")
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)

        build_lines = []
        interp_lines = []
        for raw in proc.stdout.splitlines():
            line = clean(raw)
            if not RESULT_RE.match(line):
                continue
            if "  -build " in line:
                build_lines.append(line)
            elif "  -r  " in line:
                interp_lines.append(line)

        self.assertTrue(build_lines, "expected -build checks:\n" + proc.stdout)
        for line in build_lines:
            self.assertRegex(line, r"cmp=\s*[0-9]+\.[0-9]ms  exe=\s*[0-9]+\.[0-9]ms")
        self.assertTrue(interp_lines, "expected -r checks:\n" + proc.stdout)
        for line in interp_lines:
            self.assertNotIn("cmp=", line)

    def test_list_mode_has_no_counter(self) -> None:
        proc = self.run_runner("--list", "--filter", "13_generics")
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        for line in proc.stdout.splitlines():
            self.assertFalse(clean(line).startswith("["), line)
        self.assertIn("Total: 2", proc.stdout)


if __name__ == "__main__":
    unittest.main()
