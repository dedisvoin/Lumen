#!/usr/bin/env python3
"""Run Lumen semantic tests.

Test file format (.lm): directives in leading // comments.
  // @name: optional name
  // @run: -r | -c | both          (default: -r)
  // @exit: <int>                  (expected process exit code, default: 0)
  // @out: <text>                  (exact stdout after normalization; use \n for newlines)
  // @out_lines:                    followed by lines `// | ...` (exact lines)
  // @contains: <text>              (stdout contains)
  // @not_contains: <text>
  // @error: <text/code>            (stderr/stdout contains, for diagnostics)
  // @no_error                      (no error diagnostics)
  // @skip: <reason>

Normalization: strips \r, strips trailing whitespace per line, strips trailing blank lines.
Lumen interpreter prefixes output lines with "-> " in -r mode; runner normalizes by removing
leading "-> " from output lines for comparison convenience, while also keeping raw output.

Use --clean-cpp to delete generated `.__sem_*.cpp` files under --root after the run.
"""
from __future__ import annotations

import argparse
import concurrent.futures
import dataclasses
import os
import re
import subprocess
import sys
import time
import uuid
from pathlib import Path
from typing import List, Optional


@dataclasses.dataclass
class Expectation:
    name: Optional[str] = None
    run: str = "-r"  # -r, -c, both
    exit_code: int = 0
    out_exact: Optional[str] = None
    out_lines: Optional[List[str]] = None
    contains: List[str] = dataclasses.field(default_factory=list)
    not_contains: List[str] = dataclasses.field(default_factory=list)
    errors: List[str] = dataclasses.field(default_factory=list)
    no_error: bool = False
    skip: Optional[str] = None


@dataclasses.dataclass
class CaseResult:
    file: Path
    mode: str
    name: str
    passed: bool
    skipped: bool
    duration_ms: float
    exit_code: int
    stdout: str
    stderr: str
    failures: List[str]
    reason: str = ""
    run_ms: float = 0.0  # -build: время работы сгенерированного exe (отдельно от сборки)


def normalize_text(s: str) -> str:
    s = s.replace("\r\n", "\n").replace("\r", "\n")
    lines = [ln.rstrip() for ln in s.split("\n")]
    # remove trailing empty lines
    while lines and lines[-1] == "":
        lines.pop()
    return "\n".join(lines)


def normalize_interp_output(s: str) -> str:
    s = normalize_text(s)
    # remove form feed / ANSI? keep ansi for error matching but also provide cleaned
    # strip ANSI for comparisons
    ansi = re.compile(r"\x1b\[[0-9;]*m")
    s = ansi.sub("", s)
    s = s.replace("\f", "")
    lines = [ln.rstrip() for ln in s.split("\n")]
    out = []
    for ln in lines:
        if ln.startswith("-> "):
            out.append(ln[3:])
        else:
            out.append(ln)
    while out and out[-1] == "":
        out.pop()
    return "\n".join(out)


def strip_ansi(s: str) -> str:
    ansi = re.compile(r"\x1b\[[0-9;]*m")
    return ansi.sub("", s.replace("\f", ""))


def parse_test_file(path: Path) -> Expectation:
    exp = Expectation()
    lines = path.read_text(encoding="utf-8", errors="replace").splitlines()
    i = 0
    while i < len(lines):
        raw = lines[i]
        line = raw.strip()
        if not line.startswith("//"):
            # allow blank lines before directives? stop at first code/non-comment
            if line == "":
                i += 1
                continue
            break
        content = line[2:].strip()
        low = content.lower()
        if low.startswith("@name:"):
            exp.name = content.split(":", 1)[1].strip()
        elif low.startswith("@run:"):
            exp.run = content.split(":", 1)[1].strip()
        elif low.startswith("@exit:"):
            try:
                exp.exit_code = int(content.split(":", 1)[1].strip())
            except ValueError:
                pass
        elif low.startswith("@out:"):
            exp.out_exact = content.split(":", 1)[1].strip().replace("\\n", "\n")
        elif low.startswith("@out_lines:"):
            i += 1
            out_lines = []
            while i < len(lines):
                l2 = lines[i].rstrip("\n")
                s2 = l2.strip()
                if s2.startswith("// |"):
                    # preserve content after " |" exactly except leading marker
                    marker = s2.find("|")
                    # original after marker
                    orig = l2
                    pos = orig.find("|", orig.find("//"))
                    val = orig[pos + 1:] if pos != -1 else ""
                    if val.startswith(" "):
                        val = val[1:]
                    out_lines.append(val.rstrip("\r"))
                    i += 1
                    continue
                break
            exp.out_lines = out_lines
            continue
        elif low.startswith("@contains:"):
            exp.contains.append(content.split(":", 1)[1].strip())
        elif low.startswith("@not_contains:"):
            exp.not_contains.append(content.split(":", 1)[1].strip())
        elif low.startswith("@error:"):
            exp.errors.append(content.split(":", 1)[1].strip())
        elif low == "@no_error":
            exp.no_error = True
        elif low.startswith("@skip:"):
            exp.skip = content.split(":", 1)[1].strip()
        i += 1
    return exp


def run_unit_case(path: Path, workspace: Path, timeout: float) -> CaseResult:
    """Compile and run a self-contained C++ case (compiler-internal invariants)."""
    exp = parse_test_file(path)
    name = exp.name or path.stem
    mode = "-r"
    if exp.skip:
        return CaseResult(path, mode, name, True, True, 0.0, 0, "", "", [], exp.skip)

    tmp_exe = path.parent / f".__sem_unit_{path.stem}_{os.getpid()}_{uuid.uuid4().hex[:8]}.exe"
    t0 = time.perf_counter()
    try:
        compile_cmd = [
            "g++", "-std=c++17", "-O0", "-I", str(workspace),
            str(path.resolve()), "-o", str(tmp_exe.resolve()),
        ]
        try:
            comp = subprocess.run(
                compile_cmd, cwd=str(workspace), capture_output=True, text=True,
                encoding="utf-8", errors="replace", timeout=timeout,
            )
        except subprocess.TimeoutExpired as e:
            duration = (time.perf_counter() - t0) * 1000
            return CaseResult(path, mode, name, False, False, duration, -1, "", str(e), ["TIMEOUT while compiling unit case"])
        if comp.returncode != 0:
            duration = (time.perf_counter() - t0) * 1000
            return CaseResult(path, mode, name, False, False, duration, comp.returncode,
                              comp.stdout or "", comp.stderr or "", ["unit case failed to compile"])
        try:
            proc = subprocess.run(
                [str(tmp_exe)], cwd=str(path.parent), capture_output=True, text=True,
                encoding="utf-8", errors="replace", timeout=timeout,
            )
        except subprocess.TimeoutExpired as e:
            duration = (time.perf_counter() - t0) * 1000
            return CaseResult(path, mode, name, False, False, duration, -1, "", str(e), ["TIMEOUT while running unit case"])
        duration = (time.perf_counter() - t0) * 1000
        failures: List[str] = []
        stdout = proc.stdout or ""
        stderr = proc.stderr or ""
        if proc.returncode != exp.exit_code:
            failures.append(f"exit code: expected {exp.exit_code}, got {proc.returncode}")
        clean_out = normalize_interp_output(stdout)
        clean_all_norm = normalize_text(strip_ansi(stdout + "\n" + stderr))
        if exp.out_exact is not None and clean_out != normalize_text(exp.out_exact.replace("\\n", "\n")):
            failures.append(f"stdout exact mismatch\n  expected: {exp.out_exact!r}\n  actual:   {clean_out!r}")
        for c in exp.contains:
            if c not in clean_out and c not in clean_all_norm:
                failures.append(f"missing contains: {c!r}")
        for e in exp.errors:
            if e not in clean_all_norm:
                failures.append(f"missing error: {e!r}")
        return CaseResult(path, mode, name, len(failures) == 0, False, duration,
                          proc.returncode, stdout, stderr, failures)
    finally:
        try:
            tmp_exe.unlink(missing_ok=True)
        except Exception:
            pass


def run_case(path: Path, lumenc: Path, mode: str, timeout: float) -> CaseResult:
    exp = parse_test_file(path)
    name = exp.name or path.stem
    if exp.skip:
        return CaseResult(path, mode, name, True, True, 0.0, 0, "", "", [], exp.skip)

    workspace = Path(__file__).resolve().parent.parent
    if path.suffix == ".cpp":
        return run_unit_case(path, workspace, timeout)
    unique = uuid.uuid4().hex[:8]
    cmd = [str(lumenc), mode, "-f", str(path.resolve())]
    tmp_out = None
    tmp_exe = None
    if mode == "-c":
        tmp_out = path.parent / f".__sem_{path.stem}_{os.getpid()}_{unique}.cpp"
        cmd += ["-o", str(tmp_out.resolve())]
    elif mode == "-build":
        tmp_exe = path.parent / f".__sem_{path.stem}_{os.getpid()}_{unique}.exe"
        cmd += ["-o", str(tmp_exe.resolve())]
    t0 = time.perf_counter()
    try:
        proc = subprocess.run(
            cmd,
            cwd=str(workspace),
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=timeout,
        )
        duration = (time.perf_counter() - t0) * 1000
        stdout = proc.stdout or ""
        stderr = proc.stderr or ""
        exit_code = proc.returncode
    except subprocess.TimeoutExpired as e:
        duration = (time.perf_counter() - t0) * 1000
        stdout = (e.stdout or "") if isinstance(e.stdout, str) else (e.stdout.decode("utf-8", "replace") if e.stdout else "")
        stderr = (e.stderr or "") if isinstance(e.stderr, str) else (e.stderr.decode("utf-8", "replace") if e.stderr else "")
        return CaseResult(path, mode, name, False, False, duration, -1, stdout, stderr, [f"TIMEOUT after {timeout}s"])

    failures: List[str] = []
    clean_out = normalize_interp_output(stdout)
    clean_all = strip_ansi(stdout + "\n" + stderr)
    clean_all_norm = normalize_text(clean_all)

    if exit_code != exp.exit_code:
        failures.append(f"exit code: expected {exp.exit_code}, got {exit_code}")

    if exp.out_exact is not None:
        expected = normalize_text(exp.out_exact.replace("\\n", "\n"))
        if clean_out != expected:
            failures.append(f"stdout exact mismatch\n  expected: {expected!r}\n  actual:   {clean_out!r}")

    if exp.out_lines is not None:
        expected_lines = "\n".join([ln.rstrip() for ln in exp.out_lines])
        if clean_out != expected_lines:
            failures.append(f"stdout lines mismatch\n  expected: {expected_lines!r}\n  actual:   {clean_out!r}")

    for c in exp.contains:
        if c not in clean_out and c not in clean_all_norm:
            failures.append(f"missing contains: {c!r}")
    for c in exp.not_contains:
        if c in clean_out or c in clean_all_norm:
            failures.append(f"unexpected contains: {c!r}")
    for e in exp.errors:
        if e not in clean_all_norm:
            failures.append(f"missing error: {e!r}")
    if exp.no_error:
        if re.search(r"\berror\[", clean_all_norm) or "SyntaxError" in clean_all_norm or "ExecutableError" in clean_all_norm:
            failures.append("expected no errors, but diagnostics found")

    # For -build mode, if build produced an exe, run it and evaluate expectations against exe output.
    # This covers both normal output and runtime-error cases (e.g. bounds/div0).
    exe_ms = 0.0
    if mode == "-build" and tmp_exe and tmp_exe.exists():
        t_exe = time.perf_counter()
        try:
            p2 = subprocess.run([str(tmp_exe)], cwd=str(path.parent), capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=timeout)
            exe_ms = (time.perf_counter() - t_exe) * 1000
            stdout = p2.stdout or ""
            stderr = (stderr + "\n" + (p2.stderr or "")).strip()
            exit_code = p2.returncode
            clean_out = normalize_interp_output(stdout)
            clean_all = strip_ansi(stdout + "\n" + stderr)
            clean_all_norm = normalize_text(clean_all)
            failures = []
            # If errors are expected, allow nonzero runtime exit when expected error text is present.
            if exit_code != exp.exit_code:
                if not (exp.errors and exp.exit_code == 0 and exit_code != 0 and all(e in clean_all_norm for e in exp.errors)):
                    failures.append(f"exit code: expected {exp.exit_code}, got {exit_code}")
            if exp.out_exact is not None:
                expected = normalize_text(exp.out_exact.replace("\\n", "\n"))
                if clean_out != expected:
                    failures.append(f"stdout exact mismatch\n  expected: {expected!r}\n  actual:   {clean_out!r}")
            if exp.out_lines is not None:
                expected_lines = "\n".join([ln.rstrip() for ln in exp.out_lines])
                if clean_out != expected_lines:
                    failures.append(f"stdout lines mismatch\n  expected: {expected_lines!r}\n  actual:   {clean_out!r}")
            for c in exp.contains:
                if c not in clean_out and c not in clean_all_norm:
                    failures.append(f"missing contains: {c!r}")
            for c in exp.not_contains:
                if c in clean_out or c in clean_all_norm:
                    failures.append(f"unexpected contains: {c!r}")
            for e in exp.errors:
                if e not in clean_all_norm:
                    failures.append(f"missing error: {e!r}")
            if exp.no_error:
                if re.search(r"\berror\[", clean_all_norm) or "SyntaxError" in clean_all_norm or "ExecutableError" in clean_all_norm:
                    failures.append("expected no errors, but diagnostics found")
        except Exception as e:
            exe_ms = (time.perf_counter() - t_exe) * 1000
            failures.append(f"failed to run built exe: {e}")

    if tmp_out:
        try:
            tmp_out.unlink(missing_ok=True)
        except Exception:
            pass
    if tmp_exe:
        try:
            tmp_exe.unlink(missing_ok=True)
        except Exception:
            pass
    return CaseResult(path, mode, name, len(failures) == 0, False, duration, exit_code, stdout, stderr, failures,
                      run_ms=exe_ms)


def discover_cases(root: Path) -> List[Path]:
    return sorted([p for p in root.rglob("*")
                   if p.is_file() and p.suffix in (".lm", ".cpp")
                   and not p.name.startswith(".__sem_")])


def clean_generated_cpp(root: Path) -> int:
    """Remove lumenc-generated C++ artifacts (including stale ones) under root."""
    removed = 0
    for p in root.rglob(".__sem_*.cpp"):
        try:
            if p.is_file():
                p.unlink()
                removed += 1
        except OSError:
            pass
    return removed


def main() -> int:
    ap = argparse.ArgumentParser(description="Run Lumen semantic tests")
    ap.add_argument("--root", default=str(Path(__file__).resolve().parent / "cases"), help="test cases root")
    ap.add_argument("--lumenc", default=None, help="path to lumenc executable")
    ap.add_argument("--filter", default="", help="substring filter on relative path/name")
    ap.add_argument("--mode", choices=["-r", "-c", "-build", "both", "auto"], default="auto", help="run mode override")
    ap.add_argument("--timeout", type=float, default=20.0, help="per-test timeout seconds")
    ap.add_argument("--jobs", "-j", type=int, default=1, help="number of tests to run in parallel (default: 1)")
    ap.add_argument("--fail-fast", action="store_true")
    ap.add_argument("--clean-cpp", action="store_true",
                    help="delete generated .__sem_*.cpp files under --root after the run")
    ap.add_argument("--verbose", "-v", action="store_true")
    ap.add_argument("--list", action="store_true", help="list tests only")
    args = ap.parse_args()

    root = Path(args.root).resolve()
    if not root.exists():
        print(f"No test root: {root}", file=sys.stderr)
        return 2

    workspace = Path(__file__).resolve().parent.parent
    lumenc = Path(args.lumenc) if args.lumenc else workspace / ("lumenc.exe" if os.name == "nt" else "lumenc")
    if not lumenc.exists():
        # try local lumenc_test
        cand = workspace / ("lumenc_test.exe" if os.name == "nt" else "lumenc_test")
        if cand.exists():
            lumenc = cand
    if not lumenc.exists():
        print(f"lumenc not found: {lumenc}", file=sys.stderr)
        return 2

    cases = discover_cases(root)
    if args.filter:
        f = args.filter.lower()
        cases = [p for p in cases if f in str(p.relative_to(root)).lower() or f in p.stem.lower()]

    if args.list:
        for p in cases:
            exp = parse_test_file(p)
            print(f"{p.relative_to(root)}  [{exp.run}]  {exp.name or ''}")
        print(f"Total: {len(cases)}")
        return 0

    def modes_for(p: Path, exp: Expectation) -> List[str]:
        if args.mode != "auto":
            modes = ["-r", "-build"] if args.mode == "both" else [args.mode]
        else:
            modes = ["-r", "-build"] if exp.run == "both" else [exp.run]
        if p.suffix == ".cpp":
            modes = [modes[0]]  # C++ unit cases run once, not per Lumen engine
        return modes

    # Плоский список всех проверок заранее: знаем знаменатель для счётчика
    # [i/N] ещё до первого прогона. Один файл может дать две проверки
    # (`@run: both`), .cpp — всегда одну.
    runs: List[tuple] = []
    for p in cases:
        exp = parse_test_file(p)
        for mode in modes_for(p, exp):
            runs.append((p, exp, mode))

    total = len(runs)
    line_width = 80
    idx_width = len(f"[{total}/{total}]")

    def category_of(p: Path) -> str:
        parts = p.relative_to(root).parts
        return parts[0] if len(parts) > 1 else "(root)"

    cat_counts: dict = {}
    for p, _exp, _mode in runs:
        cat = category_of(p)
        cat_counts[cat] = cat_counts.get(cat, 0) + 1

    print("\x1b[36mLumen semantic tests\x1b[0m")
    print(f"\x1b[2mConfig: filter={args.filter or '-'}  jobs={max(1, int(args.jobs))}  "
          f"mode={args.mode}  timeout={args.timeout:g}s  "
          f"timing: cmp=compile, exe=run\x1b[0m")
    print("\x1b[2m" + "=" * line_width + "\x1b[0m")

    current_cat: Optional[str] = None
    cat_ms = 0.0
    cat_passed = cat_failed = cat_skipped = 0

    def print_category(cat: str) -> None:
        title = f"== {cat} ({cat_counts[cat]} checks) "
        print()
        print("\x1b[36m" + title + "\x1b[0m"
              + "\x1b[2m" + "=" * max(0, line_width - len(title)) + "\x1b[0m")

    def finish_category() -> None:
        print(f"\x1b[2m   {cat_passed} passed, {cat_failed} failed, "
              f"{cat_skipped} skipped  work={cat_ms:.0f}ms\x1b[0m")

    def report_result(index: int, res: CaseResult) -> bool:
        nonlocal current_cat, cat_ms, cat_passed, cat_failed, cat_skipped
        cat = category_of(res.file)
        if cat != current_cat:
            if current_cat is not None:
                finish_category()
            current_cat = cat
            cat_ms = 0.0
            cat_passed = cat_failed = cat_skipped = 0
            print_category(cat)
        # work = полное время проверки: у -build это сборка + запуск exe.
        cat_ms += res.duration_ms + res.run_ms

        rel = res.file.relative_to(root)
        status = "SKIP" if res.skipped else ("PASS" if res.passed else "FAIL")
        color = "\x1b[33m" if res.skipped else ("\x1b[32m" if res.passed else "\x1b[31m")
        reset = "\x1b[0m"
        if res.skipped:
            cat_skipped += 1
        elif res.passed:
            cat_passed += 1
        else:
            cat_failed += 1
        idx = f"[{index}/{total}]"
        if res.mode == "-build":
            # duration_ms = lumenc + clang, run_ms = время работы самого exe.
            timing = f"cmp={res.duration_ms:6.1f}ms  exe={res.run_ms:5.1f}ms"
        else:
            timing = f"{res.duration_ms:8.1f}ms"
        msg = (f"{idx:<{idx_width}}  {color}{status:<4}{reset}  {res.mode:<6} "
               f"{timing}  {rel}")
        if res.skipped:
            msg += f"  ({res.reason})"
        print(msg)
        if not res.passed and not res.skipped:
            for fail in res.failures:
                for line in fail.splitlines():
                    print(f"       - {line}")
            if args.verbose:
                print("       --- stdout ---")
                for line in normalize_text(strip_ansi(res.stdout)).splitlines()[:40]:
                    print(f"       | {line}")
                print("       --- stderr ---")
                for line in normalize_text(strip_ansi(res.stderr)).splitlines()[:40]:
                    print(f"       | {line}")
            return True
        return False

    results: List[CaseResult] = []
    t_all = time.perf_counter()
    total = len(runs)
    jobs = max(1, int(args.jobs))
    if jobs == 1:
        for index, (p, _exp, mode) in enumerate(runs, 1):
            res = run_case(p, lumenc, mode, args.timeout)
            results.append(res)
            failed_now = report_result(index, res)
            if failed_now and args.fail_fast:
                break
    else:
        with concurrent.futures.ThreadPoolExecutor(max_workers=jobs) as pool:
            future_map = {
                pool.submit(run_case, p, lumenc, mode, args.timeout): i
                for i, (p, _exp, mode) in enumerate(runs, 1)
            }
            pending = dict(future_map)
            completed: dict[int, CaseResult] = {}
            next_index = 1
            stop = False
            while pending and not stop:
                done, _ = concurrent.futures.wait(pending, return_when=concurrent.futures.FIRST_COMPLETED)
                for fut in done:
                    idx = pending.pop(fut)
                    completed[idx] = fut.result()
                while next_index in completed:
                    res = completed.pop(next_index)
                    results.append(res)
                    failed_now = report_result(next_index, res)
                    next_index += 1
                    if failed_now and args.fail_fast:
                        stop = True
                        for f in pending:
                            f.cancel()
                        break

    if current_cat is not None:
        finish_category()

    total_ms = (time.perf_counter() - t_all) * 1000
    passed = sum(1 for r in results if r.passed and not r.skipped)
    failed = sum(1 for r in results if not r.passed and not r.skipped)
    skipped = sum(1 for r in results if r.skipped)
    print()
    print("\x1b[2m" + "=" * line_width + "\x1b[0m")
    print(f"Total: {len(results)}  Passed: {passed}  Failed: {failed}  Skipped: {skipped}  Time: {total_ms:.1f}ms")
    print("\x1b[2m" + "=" * line_width + "\x1b[0m")
    if args.clean_cpp:
        removed = clean_generated_cpp(root)
        print(f"Cleaned generated C++ files: {removed}")
    return 1 if failed else 0


if __name__ == "__main__":
    raise SystemExit(main())
