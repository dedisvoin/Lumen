"""Control-flow regression tests exercise the real CLI and the LSP protocol."""
import io
import os
import subprocess
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace

from semantic_tests.test_lsp_generic_alias import ROOT, LSP, _send, _recv


def analyze(source, *, hints=None, raw_diagnostics=None, hover_at=None):
    stream = SimpleNamespace(stdin=io.BytesIO())
    doc = dict(uri=(ROOT / "flow.lm").as_uri())
    _send(stream, dict(jsonrpc="2.0", id=1, method="initialize", params=dict(capabilities={})))
    _send(stream, dict(jsonrpc="2.0", method="textDocument/didOpen",
                       params=dict(textDocument=dict(doc, languageId="lumen", version=1, text=source))))
    if hints is not None:
        _send(stream, dict(jsonrpc="2.0", id=2, method="textDocument/inlayHint",
                           params=dict(textDocument=doc, range=dict(
                               start=dict(line=0, character=0),
                               end=dict(line=source.count("\n"), character=len(source.split("\n")[-1]))))))
    for line, text in enumerate(source.splitlines()):
        if hover_at and line in hover_at:
            _send(stream, dict(jsonrpc="2.0", id=10+line, method="textDocument/hover",
                               params=dict(textDocument=doc, position=dict(line=line, character=hover_at[line]))))
        elif "echo " in text:
            _send(stream, dict(jsonrpc="2.0", id=10+line, method="textDocument/hover",
                               params=dict(textDocument=doc, position=dict(line=line, character=text.index("echo ")+5))))
    proc = subprocess.run([os.environ.get("LUMEN_LSP", LSP)], cwd=ROOT, timeout=8, check=True,
                          input=stream.stdin.getvalue(), capture_output=True)
    stream.stdout = io.BytesIO(proc.stdout)
    diagnostics, hover = None, {}
    while (msg := _recv(stream)) is not None:
        if msg.get("method") == "textDocument/publishDiagnostics":
            diagnostics = msg["params"]["diagnostics"]
        elif msg.get("id") == 2 and hints is not None:
            hints.extend(msg["result"])
        elif msg.get("id", 0) >= 10:
            hover[msg["id"]-10] = str(msg["result"])
    assert diagnostics is not None
    if raw_diagnostics is not None:
        raw_diagnostics.extend(diagnostics)
    return [(d["code"], d["range"]["start"]["line"], d["severity"]) for d in diagnostics], hover


class FlowTests(unittest.TestCase):
    def test_local_address_escape(self):
        for src in (
            'fn leak(x:i64) -> *i64 : ret &x;',
            'fn leak() -> ref i64 : { let x=1; ref let y=x; ret y; }',
            'fn leak() -> ref i64 : { let x=1; let p=&x; ret *p; }',
            'struct S {let n:i64;} fn leak() -> *i64 : { let s=S{n:2}; let q=&s.n; ret q; }',
            'fn leak() -> *i64 : { let x=1; &x }',
            'fn leak(b:bool) -> *i64 : { let x=1; let y=2; let p=&x; if(b) p=&y; ret p; }',
            'fn leak() -> *i64 : { let x=1; let p=&x; let q=p; ret q; }',
        ):
            with self.subTest(src=src):
                self.assertEqual(analyze(src)[0].count((131, 0, 1)), 1)

    def test_conditional_escape_and_scope_end(self):
        src = ('fn maybe(b:bool) -> *i64 : { let p=new 1;\n'
               'if(b){let x=2; p=&x;}\nlet copy=p;\nret copy; }')
        self.assertIn((227, 3, 2), analyze(src)[0])
        for body in ('if(true){let x=1; p=&x;}', 'while(true){let x=1; p=&x; break;}',
                     'while(b){let x=1; p=&x; continue;}'):
            with self.subTest(body=body):
                source = 'fn use(b:bool) : { let p=new 1; ' + body + '\nlet q=p; echo *q; }'
                self.assertIn((226, 1, 2), analyze(source)[0])

    def test_safe_address_paths(self):
        for src in ('fn ok(ref x:i64) -> *i64 : ret &x;',
                    'fn ok(ref x:i64) -> ref i64 : ret x;',
                    'fn ok(p:*i64) -> *i64 : ret p;',
                    'fn ok() -> *i64 : { let x=1; let p=&x; ref let q=p; q=new 1; ret p; }',
                    'fn ok() -> *i64 : { let x=1; ret new 1; ret &x; }',
                    'fn ok() -> *i64 : { let p=new 1; if(false){let x=1; p=&x;} ret p; }',
                    'let x=1; let p=&x; if(true){let x=2;} echo *p;',
                    'let p=new 1; ref let q=p; if(true){let x=1; q=&x;} q=new 2; echo *p;'):
            with self.subTest(src=src):
                self.assertFalse([d for d in analyze(src)[0] if d[0] in (131,226,227)])

    def test_delete_requires_index(self):
        self.assertIn((124, 1, 1), analyze("let p=new 1;\ndel p;")[0])
        self.assertFalse(analyze("let a={1,2}; del a, 1;")[0])

    def codes(self, src):
        return [c for c, _, _ in analyze(src)[0] if 220 <= c <= 224]

    def test_return(self):
        src = "fn get(b: bool) -> i64 : { if (b) { ret 1; } }"
        self.assertIn((221, 0, 1), analyze(src)[0])
        for body in ("if (b) { ret 1; } else { ret 2; }", "while (true) { continue; }",
                     "if (b) { exit 1; } ret 0;", "42;"):
            self.assertEqual(self.codes("fn ok(b: bool) -> i64 : { " + body + " }"), [], body)

    def test_unreachable(self):
        src = "fn f(b: bool) -> i64 : { if (b) { ret 1; } else { ret 2; }\n echo 1; }"
        self.assertIn((220, 1, 2), analyze(src)[0])
        self.assertIn(220, self.codes("while (true) { break; echo 1; }"))
        self.assertIn(220, self.codes("exit 0; echo 1;"))

    def test_definite_assignment(self):
        src = "fn f(b: bool) : { let x: i64; if (b) { x = 1; }\n echo x; }"
        self.assertIn((222, 1, 2), analyze(src)[0])
        self.assertEqual(self.codes(src.replace("\n", " else { x = 2; }\n")), [])
        self.assertEqual(self.codes(src.replace("\n", " else { ret; }\n")), [])
        self.assertIn(222, self.codes(src.replace("x = 1", "let x = 1")))

    def test_loops(self):
        prefix = "fn f(b: bool) : { let x: i64; "
        self.assertIn(222, self.codes(prefix + "while (b) { x = 1; } echo x; }"))
        self.assertEqual(self.codes(prefix + "while (true) { x = 1; break; } echo x; }"), [])
        self.assertIn(222, self.codes(prefix + "for (let i=0; i<10; i++;) { continue; } echo x; }"))
        self.assertIn(221, self.codes("fn f(b: bool) -> i64 : { while (true) { if (b) { break; } } }"))

    def test_narrowing(self):
        src = 'fn f(x: i64 | str) : { if (typeof(x) == i64) {\n echo x;\n } else {\n echo x;\n } }'
        _, h = analyze(src)
        self.assertIn("i64", h[1])
        self.assertNotIn("str", h[1])
        self.assertIn("str", h[3])
        self.assertNotIn("i64", h[3])
        self.assertIn("str", analyze(src.replace("typeof", "typeis"))[1][1])

    def test_loop_fixed_point(self):
        src = 'fn f(b: bool) : { let x = 1; while (b) {\n echo x;\n x = "s"; }\n echo x; }'
        _, h = analyze(src)
        for line in (1, 3):
            self.assertIn("str", h[line])
            self.assertIn("i64", h[line])

    def test_null_and_short_circuit(self):
        src = 'fn f(b: bool) : { let p: *i64 = null; if (b) { p = new 1; } '
        self.assertIn(223, self.codes(src + 'echo *p; }'))
        self.assertIn(224, self.codes('fn f() : { let p: *i64 = null; echo *p; }'))
        for check in ('p != null && *p > 0', 'p == null || *p > 0'):
            self.assertEqual(self.codes(src + 'if (' + check + ') { echo 1; } }'), [])
        self.assertEqual(self.codes(src + 'if (p == null) { ret; } echo *p; }'), [])

    def test_assignment_after_guard(self):
        src = 'fn f(x: i64 | str) : { if (typeof(x) == str) { x = 3;\n echo x; } }'
        h = analyze(src)[1][1]
        self.assertIn('i64', h)
        self.assertNotIn('str', h)
        src = 'fn f(b: bool) : { let x = 1; if (b) { x = "s"; ret; }\n echo x; }'
        self.assertIn('i64', analyze(src)[1][1])

    def test_foreach_and_nested_break(self):
        self.assertIn(222, self.codes('fn f() : { let x: i64; for (let item; of {1,2};) { x = item; } echo x; }'))
        self.assertEqual(self.codes('fn f() -> i64 : { while (1) { while (true) { break; } } }'), [])
        self.assertIn(221, self.codes('fn f() -> i64 : { ret; }'))

    def test_unreachable_rhs(self):
        for condition in ("false && *p > 1", "true || *p > 1"):
            self.assertNotIn(224, self.codes('let p: *i64 = null; let b = ' + condition + ';'))

    def test_ref_write_invalidates_null(self):
        src = 'fn f() : { let p: *i64 = null; ref let r = p; p = null; r = new 3; echo *p; }'
        self.assertNotIn(224, self.codes(src))

    def test_cli(self):
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / 'flow.lm'
            for source, expected in (
                ("fn get(b: bool) -> i64 : { if (b) { ret 1; } }", b"Not all control paths return a value"),
                ("let p=new 1; del p;", b"[124]"),
                ("fn leak(x:i64) -> *i64 : ret &x;", b"[131]"),
                ("let p=new 1; while(true){let i=1; p=&i; break;} echo *p;", b"[226]"),
                ("fn f(b:bool) -> *i64 : { let p=new 1; if(b){let x=2; p=&x;} ret p; }", b"[227]"),
            ):
                with self.subTest(source=source):
                    src.write_text(source)
                    result = subprocess.run([os.getenv("LUMENC", ROOT / "lumenc.exe"), "-f", src],
                                            cwd=ROOT, capture_output=True, timeout=10)
                    self.assertIn(expected, result.stdout + result.stderr)
