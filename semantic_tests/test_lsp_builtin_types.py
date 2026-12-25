"""Semantic token classifications should not depend on running the interpreter."""
import io
import os
import subprocess
import unittest
from types import SimpleNamespace

from semantic_tests.test_lsp_generic_alias import ROOT, LSP, _send, _recv


def classify(source, enabled):
    uri = (ROOT / 'highlight_probe.lm').as_uri()
    buf = io.BytesIO()
    for message in [
        dict(id=1, method='initialize', params=dict(capabilities={},
             initializationOptions=dict(lumen=dict(deepAnalysis=dict(enable=enabled))))),
        dict(method='textDocument/didOpen', params=dict(textDocument=dict(
             uri=uri, languageId='lumen', version=1, text=source))),
        dict(id=2, method='textDocument/semanticTokens/full', params=dict(textDocument=dict(uri=uri))),
    ]:
        _send(SimpleNamespace(stdin=buf), dict(jsonrpc='2.0', **message))
    result = subprocess.run([os.getenv('LUMEN_LSP', LSP)], cwd=ROOT, input=buf.getvalue(),
                            capture_output=True, timeout=8, check=True)
    stream = SimpleNamespace(stdout=io.BytesIO(result.stdout))
    answers = {}
    while (msg := _recv(stream)) is not None:
        if 'id' in msg:
            answers[msg['id']] = msg['result']
    legend = answers[1]['capabilities']['semanticTokensProvider']['legend']['tokenTypes']
    data = answers[2]['data']
    lines = source.splitlines()
    line = col = 0
    tokens = {}
    for i in range(0, len(data), 5):
        dl, dc, size, kind, _ = data[i:i+5]
        line += dl
        col = dc if dl else col + dc
        tokens[lines[line][col:col+size]] = legend[kind]
    return tokens


class BuiltinHighlighting(unittest.TestCase):
    def test_types(self):
        names = 'i8 i16 i32 i64 f16 f32 f64 bool char str Type Namespace Func Lambda auto Null any Array Tuple StructType TypeStruct'.split()
        source = ''.join(f'let value{i}: {name};\n' for i, name in enumerate(names))
        for enabled in (True, False):
            with self.subTest(enabled=enabled):
                tokens = classify(source, enabled)
                self.assertEqual([name for name in names if tokens.get(name) != 'type'], [])
                self.assertEqual(tokens['value0'], 'variable')

    def test_signature(self):
        tokens = classify('fn read(x: *i64) -> bool : ret true;\n', True)
        self.assertEqual(tokens['read'], 'function')
        self.assertEqual(tokens['x'], 'parameter')
        self.assertEqual(tokens['i64'], 'type')
        self.assertEqual(tokens['bool'], 'type')
