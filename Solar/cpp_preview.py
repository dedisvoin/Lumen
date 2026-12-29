"""Live, read-only lumenc output. Source and target ranges are zero-based, inclusive."""
import os
import re
import shutil
from pathlib import Path
from weakref import ref

from PyQt6 import sip
from PyQt6.Qsci import QsciLexerCPP, QsciScintilla
from PyQt6.QtCore import QProcess, QTemporaryDir, QTimer, Qt
from PyQt6.QtGui import QFont
from PyQt6.QtWidgets import QApplication, QHBoxLayout, QLabel, QPushButton, QVBoxLayout, QWidget

from Solar.constants import CODE_FONT_SIZE
from Solar.font_settings import code_font_family
from Solar.resources import solar_path
from Solar.scrollbar_qss import scrollbar_qss
from Solar.theme_utils import ThemeColors


def _compiler():
    if os.environ.get('LUMENC'):
        return shutil.which(os.environ['LUMENC'])
    for folder in (solar_path().parent, solar_path()):
        for name in ('lumenc.exe', 'lumenc'):
            if (folder / name).is_file():
                return str(folder / name)
    return shutil.which('lumenc')


def _working_dir(editor, compiler):
    # Lumen resolves #include paths relative to its working directory.
    tree = getattr(editor.window(), 'file_tree', None)
    root = getattr(tree, 'root_path', None)
    folder = Path(editor.file_path).parent if editor.file_path else None
    if root and Path(root).is_dir() and (not folder or folder.is_relative_to(root)):
        return root
    if folder:
        for parent in (folder, *folder.parents):
            if (parent / 'std').is_dir():
                return str(parent)
        if folder.is_dir():
            return str(folder)
    return str(Path(compiler).parent)


class CppPreviewTab(QWidget):
    def __init__(self, pane):
        super().__init__(pane)
        self.setObjectName('cppPreview')
        self.setAttribute(Qt.WidgetAttribute.WA_StyledBackground)
        self.theme_manager = pane.theme_manager
        self._source = None
        self.spans = []
        self.ranges = []
        self._lines = []
        self._valid = False
        self._tmp = None
        self._theme = pane.current_theme
        self._selection = None
        self._refresh = QTimer(self, singleShot=True, interval=350)
        self._refresh.timeout.connect(self._compile)
        self._process = QProcess(self)
        self._process.setProcessChannelMode(QProcess.ProcessChannelMode.MergedChannels)
        self._process.finished.connect(self._finished)
        self._process.errorOccurred.connect(self._process_error)
        self._timeout = QTimer(self, singleShot=True, interval=12000)
        self._timeout.timeout.connect(self._expired)

        layout = QVBoxLayout(self)
        layout.setContentsMargins(0, 0, 0, 0)
        layout.setSpacing(0)
        header = QHBoxLayout()
        header.setSpacing(7)
        header.setContentsMargins(12, 8, 10, 8)
        self.file = QLabel('Lumen')
        self.file.setTextFormat(Qt.TextFormat.PlainText)
        self.file.setMinimumWidth(0)
        header.addWidget(self.file, 1)
        reload_btn = QPushButton('Обновить')
        reload_btn.clicked.connect(self.refresh)
        self.copy_btn = QPushButton('Копировать')
        self.copy_btn.setToolTip('Скопировать подсвеченный фрагмент C++')
        self.copy_btn.clicked.connect(self.copy_fragment)
        for button in (reload_btn, self.copy_btn):
            button.setCursor(Qt.CursorShape.PointingHandCursor)
            header.addWidget(button)
        layout.addLayout(header)

        self.view = view = QsciScintilla(self)
        view.setUtf8(True)
        view.setReadOnly(True)
        view.setFont(QFont(code_font_family(), CODE_FONT_SIZE))
        self.lexer = QsciLexerCPP(view)
        view.setLexer(self.lexer)
        view.setMarginLineNumbers(0, True)
        view.setMarginSensitivity(0, True)
        view.setMarginWidth(1, 0)
        view.setWrapMode(QsciScintilla.WrapMode.WrapWord)
        view.setCaretLineVisible(False)
        view.marginClicked.connect(lambda _, line, mods: self.jump_to_source(line))
        view.SCN_DOUBLECLICK.connect(lambda pos, line, mods: self.jump_to_source(line))
        self.marker = view.markerDefine(QsciScintilla.MarkerSymbol.Background)
        layout.addWidget(view, 1)
        self.status = QLabel()
        self.status.setObjectName('sourceLocation')
        self.status.setContentsMargins(12, 8, 10, 8)
        self.status.setToolTip('Двойной щелчок по строке C++ открывает исходную строку Lumen')
        layout.addWidget(self.status)
        self._clear('Откройте файл Lumen')

    def apply_theme(self, name):
        self._theme = name
        tc = ThemeColors.from_theme_manager(self.theme_manager, name)
        self.theme_manager.apply_theme(self.view, name, self.lexer, preview=True)
        # With a lexer attached QScintilla ignores QWidget.setFont().
        size = getattr(self._editor(), '_font_size', CODE_FONT_SIZE)
        for style in range(128):
            if self.lexer.description(style):
                font = self.lexer.font(style)
                font.setPointSize(size)
                self.lexer.setFont(font, style)
        self.view.setMarginsFont(self.lexer.font(0))
        self.view.setMarginWidth(0, '00000')
        self.view.setFrameShape(self.view.Shape.NoFrame)
        self.view.setStyleSheet(scrollbar_qss(tc.editor_bg_color.name(), tc.fg_color))
        color = tc.accent_color
        color.setAlpha(50)
        self.view.setMarkerBackgroundColor(color, self.marker)
        self.view.SendScintilla(self.view.SCI_MARKERSETALPHA, self.marker, 52)
        self.setStyleSheet(f"""
            #cppPreview {{ background: {tc.bg}; }}
            #cppPreview QLabel {{ color: {tc.fg}; }}
            #cppPreview QLabel#sourceLocation {{ color: {tc.accent_color.name()}; }}
            #cppPreview QPushButton {{
                color: {tc.fg}; background: {tc.shade(108).name()};
                border: 1px solid {tc.border}; border-radius: 5px; padding: 5px 9px;
            }}
            #cppPreview QPushButton:hover {{ border-color: {tc.accent_color.name()}; }}
            #cppPreview QPushButton:disabled {{ color: {tc.muted}; }}
        """)

    def _editor(self):
        ed = self._source() if self._source else None
        return ed if ed is not None and not sip.isdeleted(ed) else None

    def follow(self, editor):
        if editor is None or editor.language_id != 'lumenlang' or editor is self._editor():
            return
        old = self._editor()
        if old is not None:
            old.cursorPositionChanged.disconnect(self._highlight)
            old.selectionChanged.disconnect(self._highlight)
            old.textChanged.disconnect(self._edited)
            old.destroyed.disconnect(self._closed)
        self._source = ref(editor)
        self.apply_theme(self._theme)
        for get, set_ in ((editor.SCI_GETEXTRAASCENT, editor.SCI_SETEXTRAASCENT),
                          (editor.SCI_GETEXTRADESCENT, editor.SCI_SETEXTRADESCENT)):
            self.view.SendScintilla(set_, editor.SendScintilla(get))
        editor.cursorPositionChanged.connect(self._highlight)
        editor.selectionChanged.connect(self._highlight)
        editor.textChanged.connect(self._edited)
        editor.destroyed.connect(self._closed)
        self.refresh()

    def _closed(self):
        self._source = None
        self.shutdown()
        self.file.setText('Lumen')
        self._clear('Откройте файл Lumen')

    def shutdown(self):
        self._refresh.stop()
        self._timeout.stop()
        self._valid = False
        if self._process.state() != QProcess.ProcessState.NotRunning:
            self._process.kill()

    def _edited(self):
        self.shutdown()
        if self.spans or self._lines:
            self._clear('Ожидание ввода…')
        self._refresh.start(350)

    def refresh(self):
        self.shutdown()
        if self._editor() is None:
            self._clear('Откройте файл Lumen')
            return
        self._clear('Генерация C++…')
        self._refresh.start(0)

    def _compile(self):
        editor = self._editor()
        if editor is None:
            return
        if self._process.state() != QProcess.ProcessState.NotRunning:
            self._refresh.start(40)
            return
        compiler = _compiler()
        if not compiler:
            self._clear('Не найден lumenc. Проверьте путь к компилятору.')
            return
        self.file.setText(Path(editor.file_path).name if editor.file_path else 'Untitled.lm')
        self.file.setToolTip(editor.file_path or '')
        self._tmp = QTemporaryDir()
        if not self._tmp.isValid():
            self._clear('Не удалось создать временный каталог')
            return
        folder = Path(self._tmp.path())
        source = folder / 'source.lm'
        try:
            source.write_bytes(editor.text().encode('utf-8'))
        except OSError as exc:
            self._clear(str(exc))
            self._tmp = None
            return
        self.status.setText('Генерация C++…')
        self._valid = True
        self._process.setWorkingDirectory(_working_dir(editor, compiler))
        self._timeout.start()
        self._process.start(compiler, ['-cpp-preview', '-f', str(source), '-o', str(folder / 'view.cpp')])

    def _expired(self):
        self.shutdown()
        self._clear('Компилятор не ответил за 12 секунд')

    def _process_error(self, error):
        if error == QProcess.ProcessError.FailedToStart:
            self._timeout.stop()
            self._tmp = None
            self._clear('Не удалось запустить lumenc', self._process.errorString())

    def _finished(self, code, exit_status):
        self._timeout.stop()
        tmp, self._tmp = self._tmp, None
        output = bytes(self._process.readAllStandardOutput()).decode('utf-8', 'replace')
        if not self._valid or not tmp or self._editor() is None:
            return
        folder = Path(tmp.path())
        cpp, mapping = folder / 'view.cpp', folder / 'view.cpp.map'
        output = re.sub(r'\x1b\[[0-9;]*m', '', output)
        if (code or not cpp.is_file() or not mapping.is_file()
                or re.search(r'^error\[\d+\] \(\w*Error\)', output, re.MULTILINE)):
            message = output.replace(str(folder / 'source.lm'), self.file.text())
            self._clear('C++ недоступен', message.strip() or 'Проверьте поддержку -cpp-preview в lumenc.')
            return
        try:
            text = cpp.read_text(encoding='utf8')
            self._lines = text.split('\n')
            self.spans = [tuple(map(int, row.split())) for row in mapping.read_text().splitlines()]
            if not all(0 <= a <= b and 0 <= c <= d < len(self._lines) for a,b,c,d in self.spans):
                raise ValueError('Некорректная карта строк')
        except (OSError, ValueError) as exc:
            self._clear('Не удалось прочитать C++', str(exc))
            return
        self.status.hide()
        self._set_text(text)
        self._highlight()

    def _set_text(self, text):
        self.view.setReadOnly(False)
        self.view.setText(text)
        self.view.setReadOnly(True)

    def _clear(self, status, message=''):
        self.spans = []
        self.ranges = []
        self._lines = []
        self._selection = None
        self.copy_btn.setEnabled(False)
        self._set_text(message)
        self.status.setText(status)
        self.status.show()

    def _highlight(self):
        ed = self._editor()
        if ed is None or not self._lines:
            return
        if ed.hasSelectedText():
            start, _, end, col = ed.getSelection()
            if end > start and col == 0:
                end -= 1
        else:
            start = end = ed.getCursorPosition()[0]
        if self._selection == (start, end):
            return
        self._selection = start, end
        # A nested statement is more precise than its enclosing function.
        matches = [(a,b,c,d) for a,b,c,d in self.spans if start <= a <= end]
        if not matches and ed.text(start).strip() and not ed.text(start).lstrip().startswith('//'):
            covering = [s for s in self.spans if s[0] <= start <= s[1]]
            if covering:
                matches = [min(covering, key=lambda s: (s[1]-s[0], s[3]-s[2]))]
        ranges = []
        for c, d in sorted((c,d) for _,_,c,d in matches):
            if ranges and c <= ranges[-1][1] + 1:
                ranges[-1] = ranges[-1][0], max(ranges[-1][1], d)
            else:
                ranges.append((c,d))
        if self.ranges == ranges:
            return
        self.ranges = ranges
        self.copy_btn.setEnabled(bool(ranges))
        self.view.markerDeleteAll(self.marker)
        for c, d in ranges:
            for line in range(c, d + 1):
                self.view.markerAdd(line, self.marker)
        if ranges:
            line = ranges[0][0]
            self.view.setCursorPosition(line, 0)
            visible = self.view.SendScintilla(self.view.SCI_VISIBLEFROMDOCLINE, line)
            self.view.setFirstVisibleLine(max(0, visible - 4))

    def copy_fragment(self):
        if self.ranges:
            QApplication.clipboard().setText('\n\n'.join(
                '\n'.join(self._lines[a:b+1]) for a,b in self.ranges))

    def jump_to_source(self, line):
        ed = self._editor()
        spans = [s for s in self.spans if s[2] <= line <= s[3]]
        if ed is None or not spans:
            return
        source = min(spans, key=lambda s: (s[3]-s[2], s[1]-s[0]))[0]
        tiles = getattr(ed.window(), 'tile_manager', None)
        if tiles:
            tiles.activate_editor(ed)
        ed.setCursorPosition(source, 0)
        ed.ensureLineVisible(source)
        ed.setFocus()
