"""Solar regressions. Run python -m unittest Solar.test_editor from repo root."""
import os
import sys
import time
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import Mock, patch

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")

from PyQt6 import sip
from PyQt6.QtCore import QEvent, Qt
from PyQt6.QtGui import QCloseEvent, QKeyEvent
from PyQt6.QtTest import QSignalSpy, QTest
from PyQt6.QtWidgets import QApplication, QMessageBox, QWidget

from Solar import bookmark_store, documents, session, themed_dialogs
from Solar.constants import DEFAULT_THEME
from Solar.detached_window import DetachedWindow
from Solar.lexer_manager import LexerManager
from Solar.lsp import get_lsp_manager
from Solar.lsp.protocol import canonical_uri, normalize_workspace_edit, path_to_uri
from Solar.lsp.server import LspServer
from Solar.main import MainWindow
from Solar.resources import solar_path
from Solar.tasks import TasksController
from Solar.theme_manager import ThemeManager
from Solar.tile_manager import TileManager, _restore_tab
from Solar.widgets.file_tree_ops import _move_to_recycle_bin
from Solar.widgets.find_bar import FindBar


class EditorTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.app = QApplication.instance() or QApplication([])
        cls.tm = ThemeManager(str(solar_path("themes")))
        cls.lm = LexerManager(cls.tm)

    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.path = self.root / "source.lm"
        self.path.write_bytes(b"abc")
        self.enterContext(patch.multiple(session, SESSION_DIR=self.root,
                                         SESSION_FILE=self.root / "session.json"))
        self.enterContext(patch.multiple(bookmark_store, _cache={},
                                         BOOKMARKS_FILE=self.root / "bookmarks.json"))
        self.manager = get_lsp_manager()
        self.available = self.enterContext(patch.object(self.manager, "server_available",
                                                        return_value=False))
        self.critical = self.enterContext(patch.object(QMessageBox, "critical"))
        self.enterContext(patch.object(QMessageBox, "question",
                                       return_value=QMessageBox.StandardButton.Cancel))
        self.ask = self.enterContext(patch.object(themed_dialogs, "question",
                                                 return_value=themed_dialogs.StandardButton.Cancel))
        self.window = w = QWidget()
        self.addCleanup(sip.delete, w)
        w.theme_manager = self.tm
        w.current_theme = DEFAULT_THEME
        w._update_tab_title = MainWindow._update_tab_title
        w.file_tree = Mock(root_path=str(self.root), isVisible=lambda: True)
        w._root_splitter = Mock(sizes=lambda: [100, 400])
        w.tile_manager = TileManager(w, self.lm, self.tm)
        self.pane = w.tile_manager.panes()[0]
        self.ed = self.pane.add_editor(file_path=str(self.path))

    def edit(self, editor=None):
        ed = editor or self.ed
        ed.setCursorPosition(0, 0)
        ed.insert("X")
        self.assertTrue(ed.isModified())

    def test_macro_completion_and_colors_without_server(self):
        from PyQt6.Qsci import QsciScintilla
        from Solar.completion import CompletionEngine
        from Solar.lexers.lumen.lumen_lang import LumenLangLexer

        source = ("#macro sum(a,b) { a+b }\nfn sum(a,b) : ret a-b;\n"
                  "echo #sum(3,2);\necho sum(3,2);\n#define N = 5;")
        words = CompletionEngine._collect_identifiers_from_text(source)
        self.assertEqual((words.get("#sum"), words.get("sum"), words.get("N")), (8, 10, 8))
        ed = QsciScintilla(self.window)
        lexer = LumenLangLexer(ed)
        ed.setLexer(lexer)
        ed.setText(source)
        lexer.styleText(0, len(source))
        for offset, style in [(source.index("sum"), lexer.STYLE_MACRO_FUNCTION),
                              (source.index("#sum"), lexer.STYLE_MACRO_FUNCTION),
                              (source.rindex("sum"), lexer.STYLE_FUNCTION)]:
            self.assertEqual(ed.SendScintilla(ed.SCI_GETSTYLEAT, offset), style)

    def test_comment_unicode_preserves_next_line_and_undo(self):
        for newline in ("\n", "\r\n"):
            for prefix in ("Привет", "😀", "abc"):
                first = f'echo "{prefix}";'
                original = first + newline + "echo 123;" + newline
                self.ed.setText(original)
                self.ed.setCursorPosition(0, 0)
                self.ed.keyPressEvent(QKeyEvent(QEvent.Type.KeyPress, Qt.Key.Key_Slash,
                                                Qt.KeyboardModifier.ControlModifier, "/"))
                self.assertEqual(self.ed.text(), "// " + original)
                self.ed.undo()
                self.assertEqual(self.ed.text(), original)
        self.ed.setText("я\r\n\r\nlast")
        self.ed.setSelection(0, 0, 2, 0)
        self.ed._toggle_line_comments()
        self.assertEqual(self.ed.text(), "// я\r\n//\r\nlast")
        self.ed._toggle_line_comments()
        self.assertEqual(self.ed.text(), "я\r\n\r\nlast")

    def test_read_failure_blocks_save(self):
        data = b"\xff\xfeA\x00"
        self.path.write_bytes(data)
        self.assertFalse(self.ed.load_file(str(self.path)))
        self.assertFalse(self.ed.save_file(str(self.path)))
        self.assertEqual(self.path.read_bytes(), data)
        self.assertTrue(self.ed.isReadOnly())

    def test_conflict_and_deleted_file(self):
        self.edit()
        self.path.write_bytes(b"other")
        self.ed._on_file_changed_externally(str(self.path))
        MainWindow._autosave_all(self.window)
        self.assertFalse(self.ed.save_file())
        self.assertEqual(self.path.read_bytes(), b"other")
        self.path.rename(self.root / "moved")
        MainWindow._autosave_all(self.window)
        self.assertFalse(self.path.exists())
        self.assertTrue(self.ed.isModified())

    def test_detached_cancel_and_autosave(self):
        child = DetachedWindow(self.tm, self.lm, DEFAULT_THEME)
        self.addCleanup(sip.delete, child)
        pane = child.tile_manager.panes()[0]
        path = self.root / "detached.txt"
        path.write_bytes(b"note")
        tab = pane.add_editor(file_path=str(path))
        self.edit(tab)
        event = QCloseEvent()
        child.closeEvent(event)
        self.assertFalse(event.isAccepted())
        MainWindow._autosave_all(self.window)
        self.assertEqual(path.read_bytes(), b"Xnote")
        self.assertIs(self.window.tile_manager.find_editor_by_path(str(path)), tab)
        child.closeEvent(QCloseEvent())

    def test_commit_failure_and_retry(self):
        self.edit()
        with patch.object(documents.QSaveFile, "commit", return_value=False):
            self.assertFalse(self.ed.save_file())
        self.assertEqual(self.path.read_bytes(), b"abc")
        self.assertTrue(self.ed.isModified())
        self.assertTrue(self.ed.save_file())
        self.assertEqual(self.path.read_bytes(), b"Xabc")
        self.edit()
        self.assertTrue(self.ed.save_file())
        self.assertEqual(self.path.read_bytes(), b"XXabc")

    def test_write_conflict_during_commit(self):
        version = documents.snapshot_id(self.path)
        self.path.write_bytes(b"other")
        with self.assertRaises(documents.DiskConflict):
            documents.atomic_write(self.path, b"replacement", version)
        self.assertEqual(self.path.read_bytes(), b"other")

    def test_rename_byte_columns(self):
        for prefix in ("Я ", "😀 ", "abc "):
            self.ed.setText(prefix + "foo = 12")
            n = len(prefix.encode("utf-16-le")) // 2
            edits = [({"line": 0, "character": n}, {"line": 0, "character": n + 3}, "bar")]
            self.ed._lsp_bridge._apply_edits_to_editor(self.ed, edits)
            self.assertEqual(self.ed.text(), prefix + "bar = 12")
            self.ed.undo()
            self.assertEqual(self.ed.text(), prefix + "foo = 12")

    def test_save_as_failure_and_duplicate(self):
        self.edit()
        self.assertFalse(self.ed.save_file(str(self.root / "absent" / "new.txt")))
        self.assertEqual(self.ed.file_path, str(self.path))
        other = self.root / "other.txt"
        other.write_bytes(b"other")
        second = self.pane.add_editor(file_path=str(other))
        self.edit(second)
        self.assertFalse(self.ed.save_file(str(other)))
        self.assertEqual(self.ed.file_path, str(self.path))
        self.assertEqual(other.read_bytes(), b"other")
        self.assertTrue(self.ed.save_file(str(self.root / "new.txt")))
        self.assertEqual(self.path.read_bytes(), b"abc")

    def test_session_backup_and_failure(self):
        self.edit()
        self.assertTrue(session.save_session(self.window))
        saved = session.load_session()
        self.assertIn("Xabc", str(saved))
        self.assertTrue(session.save_session(self.window))
        session.SESSION_FILE.write_bytes(b'{"x":"\xd0')
        self.assertEqual(session.load_session(), saved)
        with patch.object(session, "atomic_write", side_effect=OSError("full")):
            self.assertFalse(session.save_session(self.window))
        self.assertNotEqual(documents.path_key(bookmark_store.BOOKMARKS_FILE),
                            documents.path_key(solar_path("sessions", "bookmarks.json")))

    def test_main_window_recovery_and_saved_theme(self):
        from Solar import settings_store
        store = settings_store.SettingsStore(self.root / "settings.json")
        selected = next(name for name in self.tm.themes if name != DEFAULT_THEME)
        store.set("themes.current", selected)
        store.save()
        self.enterContext(patch.object(settings_store, "_app_settings", store))
        main = MainWindow()
        self.addCleanup(sip.delete, main)
        self.app.processEvents()
        self.assertEqual(main.current_theme, selected)
        self.assertEqual(store.get_str("themes.current"), selected)
        self.edit(main.tile_manager._panes[0].current_editor())
        with patch("Solar.session.atomic_write", side_effect=OSError("full")):
            self.assertFalse(main.close())
        self.assertTrue(main.close())
        recovered = MainWindow()
        self.addCleanup(sip.delete, recovered)
        self.app.processEvents()
        tab = recovered.tile_manager._panes[0].current_editor()
        self.assertEqual(tab.text(), "X")
        self.assertTrue(tab.isModified())
        self.assertTrue(recovered.close())

    def test_cpp_preview_tracks_buffer_and_source(self):
        def wait_for(predicate):
            deadline = time.monotonic() + 6
            while not predicate() and time.monotonic() < deadline:
                QTest.qWait(30)
            self.assertTrue(predicate(), tab.status.text())

        self.window.resize(1100, 620)
        self.window.show()
        self.ed.setText('let x=10;\necho x;\n// no statement\n')
        self.ed.setCursorPosition(0, 1)
        self.ed.setFocus()
        self.app.processEvents()
        tiles = self.window.tile_manager
        tab = tiles.open_cpp_preview(self.ed)
        self.assertIs(tiles.open_cpp_preview(self.ed), tab)
        self.assertEqual(len(tiles.panes()), 2)
        wait_for(lambda: bool(tab.ranges))
        self.assertTrue(tab.status.isHidden())
        self.assertTrue(self.ed.hasFocus())
        self.assertTrue(tab.view.isReadOnly())
        tab.apply_theme(self.pane.current_theme)
        self.assertEqual(tab.lexer.font(0).pointSize(), self.ed._font_size)
        self.assertIn('int main()', tab.view.text())
        first = tab.ranges[0][0]
        self.assertTrue(tab.view.markersAtLine(first))
        starts = QSignalSpy(tab._process.started)
        self.ed.setCursorPosition(1, 0)
        QTest.qWait(450)
        self.assertGreater(tab.ranges[0][0], first)
        self.assertEqual(len(starts), 0)
        tab.view.SCN_DOUBLECLICK.emit(tab.view.positionFromLineIndex(first, 0), first, 0)
        self.assertEqual(self.ed.getCursorPosition()[0], 0)
        self.ed.setSelection(0, 0, 2, 0)
        self.app.processEvents()
        tab.copy_fragment()
        self.assertIn('"x"', QApplication.clipboard().text())
        self.assertNotIn('int main()', QApplication.clipboard().text())
        self.ed.setCursorPosition(2, 0)
        self.assertFalse(tab.ranges)
        self.ed.setText("echo missing;")
        wait_for(lambda: 'missing' in tab.view.text() and not tab.ranges)
        self.assertFalse(tab.status.isHidden())
        self.ed.setText("echo 444;")
        self.ed.setText("echo 555;")
        wait_for(lambda: '555' in tab.view.text() and tab.ranges)
        self.assertTrue(tab.status.isHidden())
        self.assertEqual(len(starts), 2)
        other = self.pane.add_editor(content='echo 777;', language_id='lumenlang')
        wait_for(lambda: '777' in tab.view.text() and tab.ranges)
        self.assertTrue(other.hasFocus())
        self.assertEqual(self.path.read_bytes(), b'abc')
        self.assertEqual(len(tiles.serialize()["sizes"]), 1)
        other.setModified(False)
        self.pane._close_tab(self.pane.tabs.currentIndex())
        wait_for(lambda: '555' in tab.view.text() and tab.ranges)
        self.assertIs(tab._editor(), self.ed)
        notes = self.pane.add_editor(content='notes', language_id=None)
        self.assertIs(self.pane.current_editor(), notes)
        tab.jump_to_source(tab.ranges[0][0])
        self.assertIs(self.pane.current_editor(), self.ed)

    def test_cpp_preview_missing_compiler_and_close(self):
        self.ed.setText("echo 1;")
        with patch('Solar.cpp_preview._compiler', return_value=None):
            tab = self.window.tile_manager.open_cpp_preview(self.ed)
            QTest.qWait(50)
            self.assertIn('lumenc', tab.status.text())
            self.assertFalse(tab.copy_btn.isEnabled())
            self.ed.setText("echo 2;")
            pane = next(p for p in self.window.tile_manager.panes() if p.cpp_preview() is tab)
            pane._close_tab(pane.tabs.indexOf(tab))
            QTest.qWait(60)
            self.assertTrue(sip.isdeleted(tab))

    def test_codesnap_follows_other_tabs_and_keeps_editor_focus(self):
        self.window.resize(1000, 620)
        self.window.show()
        self.ed.setFocus()
        self.app.processEvents()
        tiles = self.window.tile_manager
        snap = tiles.open_codesnap(self.ed)
        self.assertFalse(snap.btn_save.isEnabled())
        self.assertFalse(snap.btn_save.icon().isNull())
        self.assertEqual(len(tiles.panes()), 2)
        self.assertIs(tiles.open_codesnap(self.ed), snap)
        self.ed.setSelection(0, 0, 0, 2)
        QTest.qWait(120)
        self.assertEqual(snap.data.text, "ab")
        self.assertTrue(self.ed.hasFocus())
        other = self.pane.add_editor(content='// hidden\r\n\techo "Привет 🌞";\r\necho 42;',
                                     language_id="lumenlang")
        other.setSelection(1, 0, 2, 8)
        QTest.qWait(120)
        data = snap.data
        self.assertEqual(data.text, '\techo "Привет 🌞";\necho 42;')
        self.assertEqual(data.line_numbers, [2, 3])
        self.assertEqual(len(data.styles), len(data.text))
        self.assertEqual(data.styles[-3], other.SendScintilla(
            other.SCI_GETSTYLEAT, other.positionFromLineIndex(2, 5)))
        self.assertNotEqual(data.styles[-3], data.styles[data.text.index("П")])
        self.assertTrue(snap.btn_save.isEnabled())
        self.assertIs(self.pane.current_editor(), other)
        other.setSelection(0, 0, 0, 0)
        QTest.qWait(120)
        self.assertFalse(snap.btn_save.isEnabled())
        self.assertIsNone(snap.data)
        self.assertEqual(len(tiles.serialize()["sizes"]), 1)
        other.selectAll()
        tiles.panes()[1]._close_tab(0)
        QTest.qWait(100)
        self.assertEqual(tiles.panes(), [self.pane])

    def test_codesnap_multiple_ranges_and_large_selection_recovery(self):
        self.ed.setText("fn hidden\nsecret\nret 42;")
        self.ed.setSelection(0, 0, 0, 2)
        a = self.ed.positionFromLineIndex(2, 0)
        self.ed.SendScintilla(self.ed.SCI_ADDSELECTION, a + 3, a)
        snap = self.window.tile_manager.open_codesnap(self.ed)
        self.assertEqual(snap.data.text, "fn\nret")
        self.assertEqual(snap.data.line_numbers, [1, 3])
        self.assertEqual(len(snap.data.styles), len(snap.data.text))
        self.assertEqual(len(snap.preview.renderer.lines), 2)
        self.ed.setText("echo 0;\n" * 2000)
        self.ed.selectAll()
        snap.follow(self.ed, immediate=True)
        self.assertFalse(snap.btn_save.isEnabled())
        self.ed.setSelection(0, 0, 3, 0)
        snap.follow(self.ed, immediate=True)
        self.assertTrue(snap.btn_save.isEnabled())

    def test_codesnap_exports_full_frame_and_handles_cancel_and_failure(self):
        from PyQt6.QtGui import QImage
        from Solar.codesnap.renderer import BACKDROPS
        self.ed.setText("echo 123;\n" * 36 + 'echo "end";')
        self.ed.selectAll()
        snap = self.window.tile_manager.open_codesnap(self.ed)
        snap.swatches.buttons()[1].click()
        renderer = snap.preview.renderer
        self.assertEqual(len(renderer.lines), 37)
        path = self.root / "code.png"
        with patch("Solar.codesnap.tab.QFileDialog") as dialog:
            dialog.return_value.selectedFiles.return_value = [str(path)]
            dialog.return_value.exec.return_value = 0
            snap.btn_save.click()
            self.assertFalse(path.exists())
            dialog.return_value.exec.return_value = 1
            snap.btn_save.click()
            image = QImage(str(path))
            self.assertFalse(image.isNull())
            self.assertEqual(image.size(), renderer.export_size)
            self.assertGreater(image.height(), snap.preview.height())
            expected = renderer.image(BACKDROPS[snap.preview.backdrop])
            self.assertEqual(image, expected)
            original = path.read_bytes()
            with patch("Solar.codesnap.tab.QSaveFile") as output, \
                    patch.object(themed_dialogs, "warning") as warn:
                output.return_value.open.return_value = False
                snap.btn_save.click()
                warn.assert_called_once()
            self.assertEqual(path.read_bytes(), original)

    def test_fold_markers_use_physical_pixels_and_restore_scale(self):
        from math import ceil
        from PyQt6.QtGui import QColor
        from Solar.theme_manager import FOLD_MARKERS

        for dpr in (1, 1.25, 1.5, 1.75, 2):
            with self.subTest(dpr=dpr):
                editor = Mock(SCI_RGBAIMAGESETSCALE=self.ed.SCI_RGBAIMAGESETSCALE)
                self.tm.apply_fold_icons(editor, QColor("black"), QColor("white"),
                                         line_height=33, dpr=dpr, width=14)
                calls = editor.SendScintilla.call_args_list
                self.assertEqual(calls[0].args, (editor.SCI_RGBAIMAGESETSCALE, dpr * 100))
                self.assertEqual(calls[-1].args, (editor.SCI_RGBAIMAGESETSCALE, 100))
                markers = {c.args[1]: c.args[0] for c in editor.markerDefine.call_args_list}
                self.assertEqual(set(markers), set(dict(FOLD_MARKERS)))
                for image in markers.values():
                    self.assertEqual(image.devicePixelRatio(), dpr)
                    self.assertEqual(image.width(), ceil(14 * dpr))
                    self.assertEqual(image.height(), ceil(33 * dpr))
                # Прямая линия должна занимать целые пиксели без полутонов.
                stem = markers[self.ed.SC_MARKNUM_FOLDERSUB]
                row = [stem.pixelColor(x, 0).red() for x in range(stem.width())]
                self.assertEqual(set(row), {0, 255})
                self.assertEqual(row.count(255), round(dpr))

    def test_line_spacing_settings(self):
        from Solar import settings_store
        from Solar.constants import MAX_LINE_SPACING
        from Solar.settings_dialog import SettingsTab
        path = self.root / "settings.json"
        store = settings_store.SettingsStore(path)
        self.enterContext(patch.object(settings_store, "_app_settings", store))
        main = MainWindow()
        self.addCleanup(sip.delete, main)
        pane = main.tile_manager.panes()[0]
        editor = pane.current_editor()
        child = DetachedWindow(main.theme_manager, main.lexer_manager, main.current_theme)
        self.addCleanup(sip.delete, child)
        detached = child.tile_manager.panes()[0].add_editor()
        detached.zoomIn()
        base, child_base = editor.textHeight(0), detached.textHeight(0)
        dialog = SettingsTab(main.theme_manager, main.current_theme, main)
        dialog._nav.setCurrentItem(dialog._nav_items["editor"])
        self.addCleanup(sip.delete, dialog)
        key = "editor.line_spacing"
        spin = next(c.spin for k, c in dialog._controls if k == key)
        self.assertEqual((spin.minimum(), spin.maximum(), spin.value()),
                         (0, MAX_LINE_SPACING, 0))
        spin.setValue(7)
        dialog._apply_btn.click()
        self.app.processEvents()
        self.assertEqual(editor.textHeight(0), base + 7)
        self.assertEqual(detached.textHeight(0), child_base + 7)
        self.assertEqual(settings_store.SettingsStore(path).get_int(key), 7)
        new = pane.add_editor()
        new.zoomIn()
        self.assertEqual(new.SendScintilla(new.SCI_GETEXTRAASCENT), 3)
        self.assertEqual(new.SendScintilla(new.SCI_GETEXTRADESCENT), 4)
        spin.setValue(0)
        dialog._apply_btn.click()
        self.assertEqual(editor.textHeight(0), base)
        self.assertEqual(detached.textHeight(0), child_base)
        dialog.hide()
        child.close()
        main.close()

    def test_title_menu_items_fit_with_tall_font(self):
        from Solar import settings_store
        store = settings_store.SettingsStore(self.root / "settings.json")
        self.enterContext(patch.object(settings_store, "_app_settings", store))
        main = MainWindow()
        self.addCleanup(sip.delete, main)
        main.show()
        self.app.processEvents()
        bar = main._menubar
        # Имитируем небольшой запас по высоте независимо от шрифтов в CI.
        main.titleBar.setFixedHeight(bar.fontMetrics().height() + 6)
        self.app.processEvents()
        self.assertTrue(bar.isVisible())
        self.assertEqual([a.text() for a in bar.actions()], ["File", "Editor", "Run", "Help"])
        for action in bar.actions():
            rect = bar.actionGeometry(action)
            self.assertTrue(bar.rect().contains(rect), action.text())
            self.assertIs(bar.actionAt(rect.center()), action)
        main.close()

    def test_theme_menu_previews_without_applying(self):
        from Solar import settings_store
        store = settings_store.SettingsStore(self.root / "settings.json")
        self.enterContext(patch.object(settings_store, "_app_settings", store))
        main = MainWindow()
        self.addCleanup(sip.delete, main)
        menu = main._menu_builder.theme_menu
        popup = main._menu_builder.theme_preview
        original = main.current_theme
        settings = store.as_dict().copy()
        menu.popup(main.screen().availableGeometry().topLeft())
        self.app.processEvents()
        action = next(a for a in menu.actions() if a.text() == "Apricot Paper")
        QTest.mouseMove(menu, menu.actionGeometry(action).center())
        self.app.processEvents()
        self.assertTrue(popup.isVisible())
        self.assertEqual(popup._name, action.text())
        self.assertTrue(popup.editor.isReadOnly())
        self.assertIn("fn hours", popup.editor.text())
        self.assertGreaterEqual(popup.editor.lines(), 14)
        available = menu.screen().availableGeometry().right() - menu.frameGeometry().right() - popup._GAP
        self.assertGreaterEqual(popup.width(), min(480, available))
        self.assertEqual(popup.editor.firstVisibleLine(), 0)
        self.assertGreaterEqual(popup.editor.height(), popup.editor.lines() *
                                popup.editor.SendScintilla(popup.editor.SCI_TEXTHEIGHT, 0))
        self.assertEqual(popup.editor.lexer().language(), "LumenLang")
        self.assertTrue(menu.screen().availableGeometry().contains(popup.geometry()))
        self.assertGreater(popup.x(), menu.frameGeometry().right())
        QTest.keyClick(menu, Qt.Key.Key_Down)
        self.assertEqual(popup._name, menu.activeAction().text())
        self.assertNotEqual(popup._name, action.text())
        QTest.keyClick(menu, Qt.Key.Key_Escape)
        self.assertFalse(popup.isVisible())
        self.assertEqual(main.current_theme, original)
        self.assertEqual(main.theme_manager.current_theme, original)
        self.assertEqual(store.as_dict(), settings)
        menu.popup(main.screen().availableGeometry().bottomRight())
        action = next(a for a in menu.actions() if a.text() == "Velvet Tide")
        menu.setActiveAction(action)
        self.app.processEvents()
        self.assertEqual(popup._name, action.text())
        self.assertLess(popup.frameGeometry().right(), menu.x())
        QTest.keyClick(menu, Qt.Key.Key_Return)
        self.assertFalse(popup.isVisible())
        self.assertEqual(main.current_theme, "Velvet Tide")
        self.assertEqual(store.get_str("themes.current"), "Velvet Tide")
        main.close()

    def test_settings_tab_reuse_move_and_close(self):
        from Solar import settings_store
        from Solar.settings_dialog import open_settings
        store = settings_store.SettingsStore(self.root / "settings.json")
        self.enterContext(patch.object(settings_store, "_app_settings", store))
        self.edit()
        self.ed.setCursorPosition(0, 2)
        with patch("Solar.python_env.list_installed_pythons") as discover:
            tab = open_settings(self.window)
            discover.assert_not_called()
        self.assertEqual(list(tab._pages), ["general"])
        self.assertIs(self.pane.tabs.currentWidget(), tab)
        self.assertFalse(tab.isWindow())
        self.assertIsNone(self.pane.current_editor())
        index = self.pane.tabs.indexOf(tab)
        self.assertEqual(self.pane.tabs.tabBar().tabData(index)["type"], "settings")
        self.pane.tabs.setCurrentIndex(0)
        self.assertIs(open_settings(self.window), tab)
        self.assertEqual(self.pane.tabs.count(), index + 1)
        tab._search.setText("line spacing")
        self.assertEqual(tab._title.text(), "Editor")
        self.assertEqual(tab._stack.currentWidget().verticalScrollBar().value(), 0)
        tab._search.setText("no such setting")
        self.assertIs(tab._stack.currentWidget(), tab._empty)
        tab._search.clear()
        spin = dict(tab._controls)["editor.line_spacing"].spin
        spin.setValue(6)
        other = self.window.tile_manager.split_pane(self.pane, "right")
        other._move_or_copy_tab(dict(type="settings", drag_index=index, widget_id=id(tab)),
                                self.pane.tabs.tabBar())
        self.assertIs(other.tabs.currentWidget(), tab)
        self.assertIs(open_settings(self.window), tab)
        self.assertEqual(spin.value(), 6)
        other._close_tab(other.tabs.indexOf(tab))
        self.assertIs(other.tabs.currentWidget(), tab)  # Cancel
        self.ask.return_value = themed_dialogs.StandardButton.Discard
        other._close_tab(other.tabs.indexOf(tab))
        self.assertEqual(store.get_int("editor.line_spacing"), 0)
        self.assertEqual(self.ed.getCursorPosition(), (0, 2))
        self.assertTrue(self.ed.isModified())

    def test_settings_tab_apply_and_external_theme(self):
        from Solar import settings_store
        store = settings_store.SettingsStore(self.root / "settings.json")
        self.enterContext(patch.object(settings_store, "_app_settings", store))
        main = MainWindow()
        self.addCleanup(sip.delete, main)
        main.show()
        self.app.processEvents()
        main._settings_btn.click()
        pane = main.tile_manager.get_active_pane()
        tab = pane.tabs.currentWidget()
        self.assertIsNone(main._get_current_editor())
        tab._show_themes()
        tab._nav.setCurrentItem(tab._nav_items["editor"])
        controls = dict(tab._controls)
        main.apply_theme_to_all("Apricot Paper")
        self.assertEqual(controls["themes.current"].get_value(), "Apricot Paper")
        self.assertFalse(tab.has_changes())
        controls["editor.line_spacing"].set_value(7)
        self.assertTrue(tab.has_changes())
        main._save_file()
        self.assertEqual(store.get_int("editor.line_spacing"), 7)
        self.assertEqual(store.get_str("themes.current"), "Apricot Paper")
        self.assertFalse(tab.has_changes())
        controls["editor.line_spacing"].set_value(2)
        tab._discard_btn.click()
        self.assertEqual(controls["editor.line_spacing"].get_value(), 7)
        main._close_current_pane()
        self.assertNotEqual(pane.tabs.currentWidget(), tab)
        main.close()

    def test_settings_tab_shortcuts_and_narrow_layout(self):
        from Solar import settings_store
        from Solar.settings_dialog import SettingsTab
        store = settings_store.SettingsStore(self.root / "settings.json")
        self.enterContext(patch.object(settings_store, "_app_settings", store))
        main = MainWindow()
        self.addCleanup(sip.delete, main)
        main.resize(720, 635)
        main.show()
        main.activateWindow()
        self.app.processEvents()
        pane = main.tile_manager.get_active_pane()
        ctrl = Qt.KeyboardModifier.ControlModifier
        QTest.keyClick(main, Qt.Key.Key_Comma, ctrl)
        self.app.processEvents()
        tab = pane.tabs.currentWidget()
        self.assertIsInstance(tab, SettingsTab)
        self.assertTrue(tab._picker.isVisible())
        self.assertFalse(tab._nav.isVisible())
        tab._picker.setCurrentIndex(tab._picker.findData("editor"))
        self.assertEqual(tab._title.text(), "Editor")
        before = tab._samples["editor"].height()
        tab._fields["editor.line_spacing"].set_value(4)
        self.assertEqual(tab._samples["editor"].height(), before + 8)
        QTest.keyClick(main, Qt.Key.Key_S, ctrl)
        self.assertEqual(store.get_int("editor.line_spacing"), 4)
        tab._picker.setCurrentIndex(tab._picker.findData("shortcuts"))
        field = tab._fields["shortcuts.file.new"]._edit
        field.setFocus()
        QTest.keyClick(field, Qt.Key.Key_S, ctrl)
        self.assertEqual(field.text(), "Ctrl+S")
        self.assertTrue(tab.has_changes())
        self.assertFalse(main.close())  # Decline to lose a settings draft.
        tab._discard_btn.click()
        QTest.keyClick(main, Qt.Key.Key_W, ctrl)
        self.assertIsNot(pane.tabs.currentWidget(), tab)
        main.close()

    def test_settings_theme_popup_and_cancel(self):
        from Solar import settings_store
        from Solar.settings_dialog import SettingsTab
        store = settings_store.SettingsStore(self.root / "settings.json")
        self.enterContext(patch.object(settings_store, "_app_settings", store))
        manager = ThemeManager(str(solar_path("themes")))
        original = manager.current_theme
        dialog = SettingsTab(manager, original)
        dialog._show_themes()
        self.addCleanup(sip.delete, dialog)
        combo = next(c.combo for key, c in dialog._controls if key == "themes.current")
        stack = dialog._stack
        stack.setCurrentIndex(next(i for i in range(stack.count())
                                   if stack.widget(i).isAncestorOf(combo)))
        dialog.show()
        self.app.processEvents()
        combo.showPopup()
        self.app.processEvents()
        popup = dialog._theme_popup
        view = combo.view()
        QTest.keyClick(view, Qt.Key.Key_Down)
        self.assertTrue(popup.isVisible())
        self.assertEqual(popup._name, view.currentIndex().data())
        self.assertGreaterEqual(popup.editor.lines(), 14)
        self.assertTrue(view.screen().availableGeometry().contains(popup.geometry()))
        self.assertEqual(combo.currentText(), original)
        QTest.keyClick(view, Qt.Key.Key_Escape)
        self.assertFalse(popup.isVisible())
        combo.setCurrentText("Apricot Paper")
        self.assertFalse(popup.isVisible())
        self.assertEqual(dialog._theme_preview._current_theme, "Apricot Paper")
        dialog._discard_btn.click()
        self.assertEqual(manager.current_theme, original)
        self.assertFalse(store.get_str("themes.current"))

    def test_user_storage_separate_from_project(self):
        from Solar.resources import state_directory
        self.assertFalse(state_directory().is_relative_to(solar_path()))
        with patch.object(session, "state_directory", return_value=self.root), \
                patch.object(session, "solar_path", return_value=self.root / "legacy.json"):
            (self.root / "legacy.json").write_text('{"theme":"old"}', encoding="utf-8")
            self.assertEqual(session.load_session()["theme"], "old")
            self.assertTrue(session.save_session(self.window))
            self.assertEqual(session.load_session()["theme"], DEFAULT_THEME)
            self.assertEqual((self.root / "legacy.json").read_text(), '{"theme":"old"}')

    def test_unversioned_draft_is_not_autosaved(self):
        p = self.root / "legacy.txt"
        p.write_bytes(b"disk")
        restored = _restore_tab(self.pane, {"file_path": str(p), "content": "draft"}, self.lm)
        MainWindow._autosave_all(self.window)
        self.assertEqual(p.read_bytes(), b"disk")
        self.assertTrue(restored.isModified())

    def test_watcher_bad_encoding_and_recovery(self):
        self.path.write_bytes(b"\xff")
        with patch.object(sys, "excepthook") as hook:
            self.ed._fs_watcher.fileChanged.emit(str(self.path))
            hook.assert_not_called()
        self.assertEqual(self.ed.text(), "abc")
        self.path.write_bytes(b"new")
        self.ed._fs_watcher.fileChanged.emit(str(self.path))
        self.assertEqual(self.ed.text(), "new")

    def test_move_path_and_send_changes_before_save(self):
        old = self.root / "a.py"
        new = self.root / "b.py"
        old.write_bytes(b"abc")
        self.available.return_value = True
        server = Mock()
        with patch.object(self.manager, "_session_for", return_value=server):
            tab = self.pane.add_editor(file_path=str(old))
            old.rename(new)
            MainWindow._on_file_renamed(self.window, str(old), str(new))
            self.assertEqual(self.manager._by_editor[id(tab)], new.as_uri())
            self.assertNotIn(old.as_uri(), self.manager._docs)
            self.edit(tab)
            self.assertTrue(tab.save_file())
            calls = [(call[0], call.args[0]) for call in server.method_calls
                     if call[0] in ("did_save", "did_change")]
            self.assertEqual(calls, [("did_change", new.as_uri()), ("did_save", new.as_uri())])
            self.assertFalse(tab._lsp_bridge._change_timer.isActive())
            tab._lsp_bridge.detach()

    def test_rename_rejects_stale_reply_and_versions(self):
        bridge = self.ed._lsp_bridge
        changes = normalize_workspace_edit({"documentChanges": [{
            "textDocument": {"uri": self.path.as_uri(), "version": 1},
            "edits": [{"range": {"start": {"line": 0, "character": 0},
                                 "end": {"line": 0, "character": 3}}, "newText": "def"}]}]})
        versions = {documents.path_key(self.path): (self.ed, self.ed._revision)}
        server = Mock()
        server.document_version.return_value = 2
        with patch.object(bridge, "_session", server):
            with self.assertRaises(ValueError):
                bridge._apply_workspace_edit(changes, versions, time.time_ns(), "abc")
            server.document_version.return_value = 1
            self.edit()
            with self.assertRaises(ValueError):
                bridge._apply_workspace_edit(changes, versions, time.time_ns(), "abc")
        self.assertEqual(self.ed.text(), "Xabc")

    def test_multi_file_rename_rollback(self):
        a, b = self.root / "one.txt", self.root / "two.txt"
        for path in (a, b):
            path.write_bytes(b"abc")
        items = [({"line": 0, "character": 0}, {"line": 0, "character": 3}, "new")]
        edits = [(p.as_uri(), items, None) for p in (a, b, self.path)]
        revisions = {documents.path_key(self.path): (self.ed, self.ed._revision)}

        def write(path, data, expected):
            if Path(path) == b:
                raise OSError("second file failed")
            documents.atomic_write(path, data, expected)

        apply = self.ed._lsp_bridge._apply_workspace_edit
        with patch("Solar.lsp.bridge.atomic_write", write), self.assertRaises(OSError):
            apply(edits, revisions, time.time_ns(), "abc")
        self.assertEqual(a.read_bytes(), b"abc")
        self.assertEqual(self.ed.text(), "abc")
        apply(edits, revisions, time.time_ns(), "abc")
        self.assertEqual(a.read_bytes(), b"new")
        self.assertEqual(b.read_bytes(), b"new")
        self.assertEqual(self.ed.text(), "new")

    def test_trash_error_never_deletes(self):
        with patch.dict(sys.modules, {"send2trash": None}), \
             patch("Solar.widgets.file_tree_ops.os.name", "posix"):
            with self.assertRaises(OSError):
                _move_to_recycle_bin(str(self.path))
        self.assertTrue(self.path.exists())

    def test_task_aborts_on_nonzero_or_timeout(self):
        for result in (1, None):
            c = TasksController(self.window)
            c._task_steps = [("open", "out.txt")]
            c._wait_check = lambda: result
            c._wait_started = time.monotonic() - 305
            with patch.object(c, "_open_in_new_tab") as op, \
                 patch("Solar.tasks.themed_warning") as warning:
                c._task_tick()
                op.assert_not_called()
                warning.assert_called_once()
            self.assertFalse(c._task_steps)

    def test_terminal_status(self):
        c = TasksController(self.window)
        shell = Mock(_is_powershell=False)
        c._needs_terminal = True
        c._task_terminal = shell
        c._task_shell = shell._pty
        c._task_steps = [("term", "echo test"), ("open", "out.txt")]
        with patch.object(c, "_open_in_new_tab", return_value=True) as op:
            c._task_tick()
            c._task_tick()
            op.assert_not_called()
            (Path(c._status_dir.name) / "exit").write_bytes(b"0 \r\n")
            c._task_tick()
            op.assert_called_once_with("out.txt")

    def test_untitled_save_on_close_and_cancel(self):
        self.edit(self.pane.get_editor(0))
        self.ask.return_value = themed_dialogs.StandardButton.Yes
        path = self.root / "untitled.txt"
        with patch.object(themed_dialogs, "save_file_name", side_effect=["", str(path)]):
            self.pane._close_tab(0)
            self.assertEqual(self.pane.tabs.count(), 2)
            self.pane._close_tab(0)
        self.assertEqual(path.read_bytes(), b"X")
        self.assertEqual(self.pane.tabs.count(), 1)

    def test_multiline_wrapping(self):
        for fn, marker in ((self.ed._insert_bracket_pair, "("), (self.ed._insert_quote_pair, '"')):
            self.ed.setText("ab\ncd")
            self.ed.setSelection(0, 0, 1, 1)
            fn(marker)
            self.assertEqual(self.ed.selectedText(), "ab\nc")

    def test_search_navigation_flushes_debounce(self):
        self.ed.setText("foo middle foo bar")
        self.ed.setCursorPosition(0, 0)
        bar = FindBar(self.ed)
        with patch.object(bar, "isVisible", return_value=True):
            bar._search.setText("foo")
            bar.find_next()
            self.assertEqual(self.ed.getSelection(), (0, 0, 0, 3))
            bar.find_next()
            self.assertEqual(self.ed.getSelection(), (0, 11, 0, 14))
            bar._search.setText("bar")
            bar.find_next()
            self.assertEqual(self.ed.selectedText(), "bar")

    def test_deferred_close_and_refresh(self):
        server = Mock(_opened=["a", "b"], ready=False, _doc_text={"a": "x"},
                      _deferred=[("textDocument/didOpen", {"textDocument": {"uri": "a"}})],
                      _deferred_reqs=[])
        LspServer.did_close(server, "a")
        LspServer._flush_deferred(server)
        server.notify.assert_not_called()
        LspServer._on_message(server, {"id": 7, "method": "workspace/diagnostic/refresh"})
        server.pull_diagnostics.assert_called_once_with("b")
        server._send.assert_called_once_with({"id": 7, "jsonrpc": "2.0", "result": None})

    @unittest.skipUnless(os.name == "nt", "Windows drive letters")
    def test_canonical_uri(self):
        for uri in ("file:///c:/foo.py", "file:///c%3A/foo.py", "file:///c%3a/foo.py"):
            self.assertEqual(path_to_uri("c:/foo.py"), canonical_uri(uri))


if __name__ == "__main__":
    unittest.main()
