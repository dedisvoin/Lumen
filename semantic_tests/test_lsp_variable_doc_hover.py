"""
Doc-комментарии у переменных: hover (глобальные, локальные, поля структур)
и документация в completionItem/resolve.

Канон (строгий режим):
  * ``/*? ... ?*/`` — блочный doc;
  * ``//? ...`` — строчный doc (серия подряд идущих строк склеивается).

Обычный ``//``, ``//!`` и ``/* ... */`` документацией НЕ считаются.
"""

import json
import subprocess
import tempfile
import time
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
LSP = ROOT / "lumen-lsp.exe"

PROBE = """/*?
 * Глобальная переменная
 * вторая строка
 ?*/
let g = 10;

//? Первая строка
//? Вторая строка
let h = 20;

//! legacy doc
let old = 30;

/* обычный комментарий */
let plain = 40;

/*? Док с пустой строкой ?*/

let spaced = 50;

struct Point {
    /*? Поле x ?*/
    let x = 1;
}

let p = Point{};

fn use() -> i64 : {
    //? Локальная переменная
    let local = 5;
    ret g + h + old + plain + spaced + local + p.x;
}
"""

COMPLETION_SOURCE = """/*? Документация переменной value ?*/
let value = 10;

fn f() -> i64 : {
    ret value;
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


def _wait_result(proc, request_id):
    deadline = time.monotonic() + 30
    while True:
        msg = _recv(proc, deadline)
        if msg is None:
            raise AssertionError("LSP closed the connection before reply %s" % request_id)
        if msg.get("id") == request_id and ("result" in msg or "error" in msg):
            if "error" in msg:
                raise AssertionError("LSP error: %r" % (msg["error"],))
            return msg.get("result")


def _with_lsp(src, callback):
    """Открывает src в свежем lumen-lsp.exe и отдаёт proc в callback."""
    with tempfile.TemporaryDirectory(prefix="lumen_lsp_vardoc_") as tmp:
        path = Path(tmp) / "probe.lm"
        path.write_text(src, encoding="utf-8")
        uri = "file:///" + path.resolve().as_posix().lstrip("/")

        proc = subprocess.Popen(
            [str(LSP)], cwd=str(ROOT),
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        )
        try:
            _send(proc, {
                "jsonrpc": "2.0", "id": 1, "method": "initialize",
                "params": {
                    "processId": None, "rootUri": None, "capabilities": {},
                    "initializationOptions": {
                        "lumen": {"deepAnalysis": {"enable": True}},
                    },
                },
            })
            _wait_result(proc, 1)
            _send(proc, {"jsonrpc": "2.0", "method": "initialized", "params": {}})
            _send(proc, {
                "jsonrpc": "2.0", "method": "textDocument/didOpen",
                "params": {"textDocument": {
                    "uri": uri, "languageId": "lumen", "version": 1, "text": src,
                }},
            })
            return callback(proc, uri)
        finally:
            proc.stdin.close()
            try:
                proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait(timeout=5)
            proc.stdout.close()
            proc.stderr.close()


def _hover(src, line, character):
    def run(proc, uri):
        _send(proc, {
            "jsonrpc": "2.0", "id": 2,
            "method": "textDocument/hover",
            "params": {"textDocument": {"uri": uri},
                       "position": {"line": line, "character": character}},
        })
        return _wait_result(proc, 2) or {}
    return _with_lsp(src, run)


def _hover_text(result):
    contents = result.get("contents") or {}
    if isinstance(contents, dict):
        return contents.get("value") or ""
    return str(contents)


def _eol_col(word):
    lines = PROBE.split("\n")
    ret = next(i for i, l in enumerate(lines) if l.strip().startswith("ret g"))
    return ret, lines[ret].index(word)


class VariableDocHoverTests(unittest.TestCase):
    def test_block_doc_above_global_variable(self):
        line, col = _eol_col("g")
        text = _hover_text(_hover(PROBE, line, col))
        self.assertIn("Глобальная переменная", text)
        self.assertIn("вторая строка", text)
        self.assertNotIn("?", text, msg=text)

    def test_line_doc_run_above_global_variable(self):
        line, col = _eol_col("h")
        text = _hover_text(_hover(PROBE, line, col))
        self.assertIn("Первая строка", text)
        self.assertIn("Вторая строка", text)

    def test_legacy_bang_comment_is_not_doc(self):
        line, col = _eol_col("old")
        text = _hover_text(_hover(PROBE, line, col))
        self.assertIn("let old", text)
        self.assertNotIn("legacy doc", text)

    def test_plain_block_comment_is_not_doc(self):
        line, col = _eol_col("plain")
        text = _hover_text(_hover(PROBE, line, col))
        self.assertIn("let plain", text)
        self.assertNotIn("обычный комментарий", text)

    def test_doc_separated_by_blank_line_is_not_doc(self):
        line, col = _eol_col("spaced")
        text = _hover_text(_hover(PROBE, line, col))
        self.assertIn("let spaced", text)
        self.assertNotIn("Док с пустой строкой", text)

    def test_struct_field_doc(self):
        line, col = _eol_col("p.x")
        text = _hover_text(_hover(PROBE, line, col + 2))
        self.assertIn("Поле x", text)

    def test_local_variable_doc(self):
        line, col = _eol_col("local")
        text = _hover_text(_hover(PROBE, line, col))
        self.assertIn("Локальная переменная", text)


class VariableCompletionDocTests(unittest.TestCase):
    def test_global_variable_doc_through_resolve(self):
        src = COMPLETION_SOURCE
        line = next(i for i, l in enumerate(src.split("\n"))
                    if l.strip().startswith("ret value"))
        prefix_start = src.split("\n")[line].index("value")
        caret = prefix_start + len("value")

        def run(proc, uri):
            _send(proc, {
                "jsonrpc": "2.0", "id": 2,
                "method": "textDocument/completion",
                "params": {
                    "textDocument": {"uri": uri},
                    "position": {"line": line, "character": caret},
                    "context": {"triggerKind": 1},
                },
            })
            completion = _wait_result(proc, 2)
            items = (completion.get("items")
                     if isinstance(completion, dict) else completion) or []
            item = next((it for it in items if (it.get("label") or "") == "value"), None)
            self.assertIsNotNone(item, msg=json.dumps(items, ensure_ascii=False))

            enriched = dict(item)
            enriched["data"] = {
                "uri": uri,
                "repStart": {"line": line, "character": prefix_start},
                "prefixLen": len("value"),
            }
            _send(proc, {
                "jsonrpc": "2.0", "id": 3,
                "method": "completionItem/resolve", "params": enriched,
            })
            resolved = _wait_result(proc, 3) or {}
            documentation = resolved.get("documentation") or {}
            value = (documentation.get("value")
                     if isinstance(documentation, dict) else documentation)
            self.assertIn("Документация переменной value", value or "")

        _with_lsp(src, run)


if __name__ == "__main__":
    unittest.main()
