from pathlib import Path
path = Path('semantic_tests/run_semantic_tests.py')
text = path.read_text(encoding='utf-8')
old = '''    cmd = [str(lumenc), mode, "-f", str(path)]
    t0 = time.perf_counter()
    try:
        proc = subprocess.run(
            cmd,
            cwd=str(path.parent),
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=timeout,
        )'''
new = '''    cmd = [str(lumenc), mode, "-f", str(path)]
    tmp_out = None
    if mode == "-c":
        tmp_out = path.parent / f".__sem_{path.stem}_{os.getpid()}.cpp"
        cmd += ["-o", str(tmp_out)]
    t0 = time.perf_counter()
    try:
        proc = subprocess.run(
            cmd,
            cwd=str(path.parent),
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=timeout,
        )'''
if old not in text:
    raise SystemExit('old not found')
text = text.replace(old, new)
old2 = '''    return CaseResult(path, mode, name, len(failures) == 0, False, duration, exit_code, stdout, stderr, failures)'''
new2 = '''    if tmp_out:
        try:
            tmp_out.unlink(missing_ok=True)
        except Exception:
            pass
    return CaseResult(path, mode, name, len(failures) == 0, False, duration, exit_code, stdout, stderr, failures)'''
if old2 not in text:
    raise SystemExit('old2 not found')
path.write_text(text.replace(old2, new2), encoding='utf-8')
print('ok')
