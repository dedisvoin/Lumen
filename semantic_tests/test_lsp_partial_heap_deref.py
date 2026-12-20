import json
import subprocess
import tempfile
import time
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
LSP = ROOT / "lumen-lsp.exe"

# LSP (symbols_only) intentionally does not execute loops outside `eval`, so the
# virtual heap is incomplete. Pointer arithmetic into the skipped region must not
# be reported as a null dereference.
LOOP_ALLOC_PROBE = """fn alloc(size: i64) -> *auto : {
    let start = new 0;
    for (let i = 0; i < size; i++;) {
        let p = new 0;
    }
    ret start;
}

let p = alloc(4);

eval {
    echo *p;
    echo *(p+1);
}
"""

# A genuine null dereference must still be diagnosed.
REAL_NULL_PROBE = """let p: *i64 = null;

eval {
    echo *p;
}
"""

# Without any skipped loops the heap is complete, so an out-of-range address is
# still a real error and must not be silenced.
OUT_OF_RANGE_PROBE = """let p = new 0;

eval {
    echo *(p+5);
}
"""


def _send(proc, message):
    body = json.dumps(message, ensure_ascii=False).encode("utf-8")
    proc.stdin.write(b"Content-Length: " + str(len(body)).encode() + b"\r\n\r\n" + body)
    proc.stdin.flush()


def _recv(proc):
    headers = {}
    while True:
        line = proc.stdout.readline()
        if not line:
            return None
        line = line.rstrip(b"\r\n")
        if not line:
            break
        if b":" in line:
            key, value = line.split(b":", 1)
            headers[key.decode().strip().lower()] = value.decode().strip()
    length = int(headers.get("content-length", "0"))
    if not length:
        return None
    return json.loads(proc.stdout.read(length).decode("utf-8"))


def _lsp_diagnostics(probe):
    with tempfile.TemporaryDirectory(prefix="lumen_lsp_partial_heap_") as tmp:
        src = Path(tmp) / "probe.lm"
        src.write_text(probe, encoding="utf-8")
        uri = "file:///" + src.resolve().as_posix().lstrip("/")

        proc = subprocess.Popen(
            [str(LSP)], cwd=str(ROOT),
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        )
        try:
            _send(proc, {
                "jsonrpc": "2.0",
                "id": 1,
                "method": "initialize",
                "params": {
                    "processId": None,
                    "rootUri": None,
                    "capabilities": {},
                    "initializationOptions": {
                        "lumen": {"deepAnalysis": {"enable": True}},
                    },
                },
            })
            _send(proc, {"jsonrpc": "2.0", "method": "initialized", "params": {}})
            _send(proc, {
                "jsonrpc": "2.0",
                "method": "textDocument/didOpen",
                "params": {"textDocument": {
                    "uri": uri, "languageId": "lumen", "version": 1, "text": probe,
                }},
            })

            deadline = time.monotonic() + 30
            while time.monotonic() < deadline:
                msg = _recv(proc)
                if msg is None:
                    break
                if msg.get("method") == "textDocument/publishDiagnostics":
                    return msg["params"]["diagnostics"]
            raise AssertionError("LSP did not publish diagnostics")
        finally:
            proc.stdin.close()
            try:
                proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait(timeout=5)
            proc.stdout.close()
            proc.stderr.close()


class LspPartialHeapDerefTests(unittest.TestCase):
    def test_loop_allocated_pointer_deref_has_no_diagnostics(self):
        diags = _lsp_diagnostics(LOOP_ALLOC_PROBE)
        self.assertEqual(diags, [], msg=json.dumps(diags, ensure_ascii=False))

    def test_real_null_deref_still_diagnosed(self):
        diags = _lsp_diagnostics(REAL_NULL_PROBE)
        self.assertTrue(diags, msg="genuine null dereference must stay diagnosed")

    def test_out_of_range_deref_without_skipped_loops_still_diagnosed(self):
        diags = _lsp_diagnostics(OUT_OF_RANGE_PROBE)
        codes = [d.get("code") for d in diags]
        self.assertIn(164, codes, msg=json.dumps(diags, ensure_ascii=False))


if __name__ == "__main__":
    unittest.main()
