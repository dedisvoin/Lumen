"""User macros are invoked with # and have a separate namespace from functions."""
import io
import os
import subprocess
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace

from semantic_tests.test_flow_analysis import ROOT, LSP, _send, _recv, analyze
from semantic_tests.test_lsp_builtin_types import classify


PAIR = """#macro sum(a,b) { ((a)+(b)) }
fn sum(a:i64,b:i64)->i64 : ret a - b;
echo #sum(10, 3);
echo sum(10, 3);
"""


class MacroCalls(unittest.TestCase):
    def cli(self, source, mode='-r'):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'call.lm'
            path.write_text(source, encoding='utf8')
            p = subprocess.run([os.environ.get('LUMENC', ROOT / 'lumenc.exe'), mode,
                                '-f', path], cwd=ROOT, capture_output=True, timeout=60)
            self.assertEqual(p.returncode, 0, p.stdout + p.stderr)
            return p.stdout.decode().splitlines()

    def test_types_and_nested_calls(self):
        source = """#macro ptr_to(T) { *T }
        #macro _id2(T) { T }
        strict let a: #ptr_to(i64) = new 10;
        strict let b: #_id2(#ptr_to(i64)) = new 20;
        echo *a + *b;"""
        self.assertEqual(analyze(source)[0], [])
        self.assertEqual(self.cli(source), ['30'])

    def test_function_and_macro(self):
        self.assertEqual(self.cli(PAIR), ['13', '7'])
        self.assertEqual(analyze(PAIR)[0], [])

    def test_bare_name_is_not_a_macro(self):
        src = '#macro twice(n) { n+n }\necho twice(3);'
        self.assertIn((92, 1, 1), analyze(src)[0])

    def test_empty_argument_and_undef(self):
        for src, code in [('#m(1,)', 18), ('#m(,2)', 18), ('#m(1,2,3)', 21),
                          ('#undef m\n#m(1,2)', 230)]:
            with self.subTest(src=src):
                diagnostics, _ = analyze('#macro m(a,b) { echo a+b; }\n' + src)
                self.assertEqual(diagnostics[0][0], code)

    def test_argument_with_generic_comma(self):
        src = '#macro first(a,b) { b }\necho #first(Array:[i64,3], 12);'
        self.assertEqual(analyze(src)[0], [])

    def test_incomplete_nested_call_stops_at_end_of_body(self):
        source = '#macro m(x) { x }\n#macro outer() { #m( }\n#outer()'
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'nested.lm'
            path.write_text(source, encoding='utf8')
            p = subprocess.run([os.environ.get('LUMENC', ROOT / 'lumenc.exe'), '-f', path],
                               cwd=ROOT, capture_output=True, timeout=1)
            self.assertIn(b'error[19]', p.stdout + p.stderr)

    def test_unknown_and_arity(self):
        for expr, code, message in [('#missing(1)', 230, '#missing'), ('#m()', 16, 'expects')]:
            raw = []
            analyze('#macro m(x) { x }\necho ' + expr + ';', raw_diagnostics=raw)
            self.assertEqual(raw[0]['code'], code)
            self.assertEqual(raw[0]['range']['start'], dict(line=1, character=5))
            self.assertIn(message, raw[0]['message'])

    def test_foreach_and_variadic(self):
        source = """#macro foreach(a,b) { echo a+b; }
        #macro emit(args...) { #foreach (x in args) { echo x; } }
        #foreach(1,2)
        #emit(4,5,6)"""
        self.assertEqual(self.cli(source), ['3', '4', '5', '6'])

    def test_highlight_and_hover(self):
        tokens = classify(PAIR, True)
        self.assertEqual(tokens.get('#sum'), 'macroFunction')
        self.assertEqual(tokens.get('sum'), 'function')
        _, hover = analyze(PAIR, hover_at={2: 6, 3: 6})
        self.assertIn('#macro sum', hover[2])
        self.assertNotIn('#macro', hover[3])

    def test_completion_and_definition(self):
        stream = SimpleNamespace(stdin=io.BytesIO())
        doc = dict(uri=(ROOT / 'macro_test.lm').as_uri())
        _send(stream, dict(jsonrpc='2.0', id=1, method='initialize', params=dict(capabilities={})))
        _send(stream, dict(jsonrpc='2.0', method='textDocument/didOpen',
                           params=dict(textDocument=dict(doc, languageId='lumen', version=1, text=PAIR))))
        for i, method, line in [(2, 'completion', 2), (3, 'definition', 2), (4, 'definition', 3)]:
            _send(stream, dict(jsonrpc='2.0', id=i, method='textDocument/' + method,
                               params=dict(textDocument=doc, position=dict(line=line, character=7))))
        result = subprocess.run([os.environ.get('LUMEN_LSP', LSP)], cwd=ROOT,
                                input=stream.stdin.getvalue(), capture_output=True, timeout=8, check=True)
        stream.stdout = io.BytesIO(result.stdout)
        replies = {}
        while (msg := _recv(stream)) is not None:
            if 'id' in msg:
                replies[msg['id']] = msg['result']
        self.assertIn('#sum', [item['label'] for item in replies[2]['items'] if item['kind'] == 1001])
        for i, line in [(3, 0), (4, 1)]:
            loc = replies[i][0] if isinstance(replies[i], list) else replies[i]
            self.assertEqual(loc['range']['start']['line'], line)
