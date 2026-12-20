import json
import subprocess
import tempfile
import time
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
LSP = ROOT / "lumen-lsp.exe"

PROBE = """struct Person {
    let a = 10;

    fn get(ref self: Person, ref other: i64) -> i64 : {
        ret self.a * other;
    }

    fn inc(self) : {
        self.a = self.a + 1;
    }
}

let p1 = Person{};
let num = 10;
echo p1.get(num);

struct[T] Vector {
    strict let _ptr: *?T;
    strict let _size: i64;

    fn print(ref self: Vector:[T]) :{
    }

    fn make(ref self: Vector:[T]) -> Vector:[T] :{
    }
}
"""


def _send(proc, message):
    body = json.dumps(message, ensure_ascii=False).encode("utf-8")
    proc.stdin.write(b"Content-Length: " + str(len(body)).encode() + b"\r\n\r\n" + body)
    proc.stdin.flush()


def _recv(proc, deadline):
    while time.monotonic() < deadline:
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
    raise TimeoutError("LSP did not answer in time")


def _hover(src, line, character):
    with tempfile.TemporaryDirectory(prefix="lumen_lsp_sig_") as tmp:
        path = Path(tmp) / "probe.lm"
        path.write_text(src, encoding="utf-8")
        uri = "file:///" + path.resolve().as_posix().lstrip("/")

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
            _recv(proc, time.monotonic() + 30)
            _send(proc, {"jsonrpc": "2.0", "method": "initialized", "params": {}})
            _send(proc, {
                "jsonrpc": "2.0",
                "method": "textDocument/didOpen",
                "params": {"textDocument": {
                    "uri": uri, "languageId": "lumen", "version": 1, "text": src,
                }},
            })
            _send(proc, {
                "jsonrpc": "2.0",
                "id": 2,
                "method": "textDocument/hover",
                "params": {"textDocument": {"uri": uri},
                           "position": {"line": line, "character": character}},
            })

            deadline = time.monotonic() + 30
            while True:
                msg = _recv(proc, deadline)
                if msg is None:
                    raise AssertionError("LSP closed the connection before hover reply")
                if msg.get("id") == 2:
                    return msg.get("result") or {}
        finally:
            proc.stdin.close()
            try:
                proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait(timeout=5)
            proc.stdout.close()
            proc.stderr.close()


def _hover_text(result):
    contents = result.get("contents") or {}
    if isinstance(contents, dict):
        return contents.get("value") or ""
    return str(contents)


class LspMethodSignatureTests(unittest.TestCase):
    def test_explicit_ref_self_keeps_modifier_and_type(self):
        result = _hover(PROBE, 3, 8)
        text = _hover_text(result)
        self.assertIn(
            "fn get(ref self: Person, ref other: i64) -> i64",
            text,
            msg=json.dumps(result, ensure_ascii=False),
        )

    def test_implicit_self_stays_without_invented_type(self):
        result = _hover(PROBE, 7, 8)
        text = _hover_text(result)
        self.assertIn("fn inc(self)", text, msg=json.dumps(result, ensure_ascii=False))
        self.assertNotIn("fn inc(self:", text, msg=json.dumps(result, ensure_ascii=False))

    def test_generic_self_keeps_instantiated_type(self):
        result = _hover(PROBE, 20, 7)
        text = _hover_text(result)
        self.assertIn(
            "fn print(ref self: Vector:[T])",
            text,
            msg=json.dumps(result, ensure_ascii=False),
        )

    def test_generic_return_type_is_rendered(self):
        result = _hover(PROBE, 23, 7)
        text = _hover_text(result)
        self.assertIn(
            "fn make(ref self: Vector:[T]) -> Vector:[T]",
            text,
            msg=json.dumps(result, ensure_ascii=False),
        )

    def test_pointer_optional_field_type_is_rendered(self):
        result = _hover(PROBE, 17, 15)
        text = _hover_text(result)
        self.assertIn(
            "strict let _ptr: *?T",
            text,
            msg=json.dumps(result, ensure_ascii=False),
        )


if __name__ == "__main__":
    unittest.main()
