"""
Регрессия: плашка документации справа от списка автодополнения.

lumen-lsp не кладёт `data` (uri/repStart/prefixLen) в элементы completion.
Стандартный `completionItem/resolve` с таким «сырым» элементом возвращает
его без `documentation`; документацию даёт только resolve, которому клиент
сам передал диапазон префикса (как делает LspManager.request_resolve).

Тесты фиксируют обе стороны контракта:
  * сервер: сырой resolve без `data` доку не отдаёт, resolve с `data` — отдаёт;
  * клиент: для lumenlang обязан уходить request_resolve, а не сырой resolve.
"""

import json
import os
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

LSP = ROOT / "lumen-lsp.exe"

SOURCE = """struct Person {
    let a = 10;

    fn get(ref self: Person, ref other: i64) -> i64 : {
        ret self.a * other;
    }
}

let p1 = Person{};
let num = 10;
eval echo p1.get(num);
"""

# Строка 10: "eval echo p1.get(num);" — "get" начинается с 13-го символа.
CALL_LINE = 10
CALL_CARET = 16          # сразу после "get"
PREFIX_START = 13
PREFIX_LEN = 3

SIGNATURE = "fn get(ref self: Person, ref other: i64) -> i64"


def _send(proc, message):
    body = json.dumps(message, ensure_ascii=False).encode("utf-8")
    proc.stdin.write(b"Content-Length: " + str(len(body)).encode() + b"\r\n\r\n" + body)
    proc.stdin.flush()


def _recv(proc, deadline):
    """Читает одно сообщение; None, если поток закрылся."""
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


class CompletionResolveContractTests(unittest.TestCase):
    """Сервер: документацию даёт только resolve с диапазоном префикса."""

    def test_raw_resolve_has_no_documentation_but_enriched_does(self):
        with tempfile.TemporaryDirectory(prefix="lumen_lsp_doc_") as tmp:
            path = Path(tmp) / "probe.lm"
            path.write_text(SOURCE, encoding="utf-8")
            uri = "file:///" + path.resolve().as_posix().lstrip("/")

            proc = subprocess.Popen(
                [str(LSP)], cwd=str(ROOT),
                stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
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
                        "uri": uri, "languageId": "lumen", "version": 1,
                        "text": SOURCE,
                    }},
                })

                _send(proc, {
                    "jsonrpc": "2.0", "id": 2, "method": "textDocument/completion",
                    "params": {
                        "textDocument": {"uri": uri},
                        "position": {"line": CALL_LINE, "character": CALL_CARET},
                        "context": {"triggerKind": 2, "triggerCharacter": "."},
                    },
                })
                completion = _wait_result(proc, 2)
                items = completion.get("items") if isinstance(completion, dict) else completion
                item = next(
                    (it for it in (items or []) if (it.get("label") or "") == "get"),
                    None,
                )
                self.assertIsNotNone(item, msg=json.dumps(items, ensure_ascii=False))

                _send(proc, {
                    "jsonrpc": "2.0", "id": 3,
                    "method": "completionItem/resolve", "params": item,
                })
                raw = _wait_result(proc, 3)
                self.assertNotIn("documentation", raw or {},
                                 msg="сырой resolve неожиданно вернул документацию")

                enriched = dict(item)
                enriched["data"] = {
                    "uri": uri,
                    "repStart": {"line": CALL_LINE, "character": PREFIX_START},
                    "prefixLen": PREFIX_LEN,
                }
                _send(proc, {
                    "jsonrpc": "2.0", "id": 4,
                    "method": "completionItem/resolve", "params": enriched,
                })
                resolved = _wait_result(proc, 4)
                documentation = (resolved or {}).get("documentation") or {}
                value = (documentation.get("value")
                         if isinstance(documentation, dict) else documentation)
                self.assertIn(SIGNATURE, value or "")
            finally:
                proc.stdin.close()
                try:
                    proc.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait(timeout=5)
                proc.stdout.close()
                proc.stderr.close()


class _Item:
    def __init__(self, label, detail="", doc=""):
        self._values = [label, "", 0, doc]

    def data(self, role):
        from PyQt6.QtCore import Qt
        index = int(role) - int(Qt.ItemDataRole.UserRole)
        return self._values[index] if 0 <= index < len(self._values) else None


class _Popup:
    def __init__(self, item):
        self._item = item

    def isVisible(self):
        return True

    def currentItem(self):
        return self._item

    def row(self, _item):
        return 0


class _Timer:
    def stop(self):
        pass

    def start(self, _ms):
        pass

    def isActive(self):
        return False


class _Manager:
    def __init__(self):
        self.calls = []

    def request_resolve(self, editor, lsp_pos, prefix_len, label, callback):
        self.calls.append(("request_resolve", lsp_pos, prefix_len, label))

    def request_completion_item_resolve(self, editor, item, callback):
        self.calls.append(("request_completion_item_resolve", item))

    def request_hover(self, editor, lsp_pos, callback):
        self.calls.append(("request_hover", lsp_pos))


class CompletionDocRequestTests(unittest.TestCase):
    """Клиент: lumenlang идёт через resolve с диапазоном префикса."""

    @classmethod
    def setUpClass(cls):
        os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
        from PyQt6.QtWidgets import QApplication
        cls.app = QApplication.instance() or QApplication([])

    def _engine(self, language_id):
        from PyQt6.QtWidgets import QWidget
        from Solar.scintilla_constants import (
            SCI_LINEFROMPOSITION, SCI_POSITIONFROMLINE,
        )
        import Solar.completion as completion

        class Editor(QWidget):
            def __init__(self):
                super().__init__()
                self.language_id = language_id
                self.caret = CALL_CARET

            def SendScintilla(self, command, *args):
                if command == SCI_LINEFROMPOSITION:
                    return CALL_LINE
                if command == SCI_POSITIONFROMLINE:
                    return 0
                return self.caret

            def text(self, _line):
                return "eval echo p1.get(num);"

        engine = object.__new__(completion.CompletionEngine)
        editor = Editor()
        engine.editor = editor
        engine.popup = _Popup(_Item("get", SIGNATURE))
        engine.enabled = False
        engine._doc_hover_seq = 0
        engine._doc_req_ctx = (CALL_CARET, PREFIX_LEN)
        engine._lsp_items = {0: {"label": "get", "detail": SIGNATURE}}
        engine._doc_cache = {}
        engine._lsp_usable = lambda: True
        engine._include_context = lambda: None
        engine._doc_hover_timer = _Timer()
        return completion, editor, engine

    def test_lumenlang_resolves_with_explicit_prefix_range(self):
        from unittest.mock import patch
        completion, _editor, engine = self._engine("lumenlang")
        manager = _Manager()
        with patch.object(completion, "get_lsp_manager", lambda: manager):
            engine._doc_request_hover()

        self.assertEqual(len(manager.calls), 1,
                         msg="ожидался ровно один LSP-запрос: %r" % (manager.calls,))
        call = manager.calls[0]
        self.assertEqual(call[0], "request_resolve",
                         msg="lumenlang должен слать resolve с data: %r" % (call,))
        _name, lsp_pos, prefix_len, label = call
        self.assertEqual(lsp_pos, {"line": CALL_LINE, "character": PREFIX_START})
        self.assertEqual(prefix_len, PREFIX_LEN)
        self.assertEqual(label, "get")

    def test_other_servers_still_use_raw_completion_resolve(self):
        from unittest.mock import patch
        completion, _editor, engine = self._engine("cpp")
        manager = _Manager()
        with patch.object(completion, "get_lsp_manager", lambda: manager):
            engine._doc_request_hover()

        self.assertEqual(len(manager.calls), 1,
                         msg="ожидался ровно один LSP-запрос: %r" % (manager.calls,))
        self.assertEqual(manager.calls[0][0], "request_completion_item_resolve")
        self.assertEqual(manager.calls[0][1].get("label"), "get")


if __name__ == "__main__":
    unittest.main()
