import json
import subprocess
import tempfile
import time
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
LSP = ROOT / "lumen-lsp.exe"

PROBE = """struct[T, SIZE: i64 = -1] Vector {
    strict let _array: Array:[T, SIZE];
}

let VectorI = Vector:[i64, 3];
let VectorF = Vector:[f64, 3];

let v1 = VectorI{_array:{1, 2, 4}};

eval echo v1._array;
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


class LspGenericAliasTests(unittest.TestCase):
    def test_alias_struct_literal_has_no_diagnostics(self):
        with tempfile.TemporaryDirectory(prefix="lumen_lsp_alias_") as tmp:
            src = Path(tmp) / "probe.lm"
            src.write_text(PROBE, encoding="utf-8")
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
                        "uri": uri, "languageId": "lumen", "version": 1, "text": PROBE,
                    }},
                })

                deadline = time.monotonic() + 30
                while time.monotonic() < deadline:
                    msg = _recv(proc)
                    if msg is None:
                        break
                    if msg.get("method") == "textDocument/publishDiagnostics":
                        diags = msg["params"]["diagnostics"]
                        self.assertEqual(diags, [], msg=json.dumps(diags, ensure_ascii=False))
                        break
                else:
                    self.fail("LSP did not publish diagnostics")
            finally:
                proc.stdin.close()
                try:
                    proc.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait(timeout=5)
                proc.stdout.close()
                proc.stderr.close()


if __name__ == "__main__":
    unittest.main()
