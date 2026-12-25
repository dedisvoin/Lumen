"""Regression tests for the editor/runtime boundary."""
import io
from types import SimpleNamespace
import os
import subprocess
import tempfile
import time
import unittest
from pathlib import Path

from semantic_tests.test_lsp_generic_alias import _send, _recv, ROOT


def query(source, changes=()):
    uri = (ROOT / 'static_probe.lm').as_uri()
    doc = dict(uri=uri)
    end = dict(line=(changes[-1] if changes else source).count('\n'), character=0)
    buf = io.BytesIO()
    for i, (method, params) in enumerate([
        ('initialize', dict(capabilities={})),
        ('textDocument/didOpen', dict(textDocument=dict(doc, languageId='lumen', version=1, text=source))),
        ('textDocument/completion', dict(textDocument=doc, position=end)),
        ('textDocument/inlayHint', dict(textDocument=doc, range=dict(start=dict(line=0, character=0), end=end))),
    ]):
        msg = dict(jsonrpc='2.0', method=method, params=params)
        if i == 2:
            for version, change in enumerate(changes, 2):
                _send(SimpleNamespace(stdin=buf), dict(jsonrpc='2.0', method='textDocument/didChange',
                    params=dict(textDocument=dict(doc, version=version), contentChanges=[dict(text=change)])))
        if i != 1:
            msg['id'] = i
        _send(SimpleNamespace(stdin=buf), msg)
    start = time.monotonic()
    p = subprocess.run([os.getenv('LUMEN_LSP', ROOT / 'lumen-lsp.exe')], cwd=ROOT,
                       input=buf.getvalue(), capture_output=True, timeout=6, check=True)
    elapsed = time.monotonic() - start
    p.stdout = io.BytesIO(p.stdout)
    responses = {}
    while (msg := _recv(p)) is not None:
        if msg.get('method') == 'textDocument/publishDiagnostics':
            responses['diag'] = msg['params']['diagnostics']
        elif 'id' in msg:
            responses[msg['id']] = msg['result']
    return responses['diag'], responses[2]['items'], responses[3], elapsed


class StaticAnalysis(unittest.TestCase):
    def test_no_execution(self):
        diagnostics, items, hints, _ = query('let counter = 0;\nwhile (true) { counter++; }\neval echo counter;\n')
        self.assertFalse([d for d in diagnostics if d['severity'] == 1])
        self.assertIn('counter', [i['label'] for i in items])
        self.assertFalse([h for h in hints if h['position']['line'] == 2], hints)

    def test_nested_and_recursive(self):
        for limit in (10, 1000000000):
            diagnostics, items, _, elapsed = query(
                'fn again() -> i64 : { ret again(); }\n'
                f'for (let i = 0; i < {limit}; i++;) {{ while (true) {{ again(); }} }}\n')
            print(limit, round(elapsed, 3))
            self.assertFalse([d for d in diagnostics if d['severity'] == 1])
            self.assertIn('again', [i['label'] for i in items])

    def test_invalid_body(self):
        diagnostics, *_ = query('while (false) {\n while ("bad") { break; }\n}\n')
        self.assertIn(1, [d['range']['start']['line'] for d in diagnostics])

    def test_loop_control(self):
        diagnostics, *_ = query('break;\ncontinue;\n')
        self.assertEqual({0, 1}, {d['range']['start']['line'] for d in diagnostics})

    def test_nested_function_loop_control(self):
        diagnostics, *_ = query('while (true) {\n fn invalid() : { break; continue; }\n break; }\n')
        self.assertEqual(len([d for d in diagnostics if d['severity'] == 1]), 2, diagnostics)

    def test_method_and_namespace_loops(self):
        for wrapper in ('struct S { fn check(self) : { %s } }', 'namespace M { fn check() : { %s } }'):
            diagnostics, *_ = query(wrapper % 'while ("bad") { break; }' + '\n')
            self.assertTrue([d for d in diagnostics if d['severity'] == 1], diagnostics)

    def test_updated_symbols(self):
        old = 'let obsolete = 10;\n'
        new = 'let visible = 42;\n'
        diagnostics, items, *_ = query(old, [new, old] * 25 + [new])
        labels = [i['label'] for i in items]
        self.assertIn('visible', labels)
        self.assertNotIn('obsolete', labels)
        self.assertEqual(diagnostics, [])

    def test_pointer_diagnostics(self):
        diagnostics, *_ = query('struct S { const let x: i64 = 1; fn get(ref self) -> *i64 : ret &self.x; }\n'
                                 'let s = S{x: 1}; let ptr1 = s.get();\n*ptr1 = 2;\n')
        self.assertIn(91, [d['code'] for d in diagnostics], diagnostics)

    def test_function_and_loop_scopes(self):
        for body in ('fn never() : { n = "s"; }', 'for (let n = "s"; false; n = "b";) {}'):
            diagnostics, *_ = query('let n = 1; ' + body + ' while (n) { break; }\n')
            self.assertFalse([d for d in diagnostics if d['severity'] == 1], diagnostics)

    def test_method_loop_body(self):
        diagnostics, *_ = query('struct S { fn f(self) : { while (false) {\n let x = 1 / 0;\n} } }\n')
        self.assertIn(1, [d['range']['start']['line'] for d in diagnostics if d['severity'] == 1])

    def test_run(self):
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / 'run.lm'
            src.write_text('let n = 0; for (let i = 0; i < 100000; i++;) { n++; } echo n;')
            p = subprocess.run([os.getenv('LUMENC', ROOT / 'lumenc.exe'), '-r', '-f', src],
                               cwd=ROOT, capture_output=True, timeout=30, check=True)
            self.assertTrue(p.stdout.strip().endswith(b'100000'), p.stdout[-100:])
