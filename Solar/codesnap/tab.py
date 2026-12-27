"""Вкладка живого предпросмотра выделенного кода."""
from pathlib import Path
from weakref import ref

from PyQt6 import sip
from PyQt6.QtCore import QIODevice, QSaveFile, QSize, Qt, QTimer
from PyQt6.QtGui import QColor
from PyQt6.QtWidgets import (
    QButtonGroup, QFileDialog, QHBoxLayout, QLabel, QPushButton, QVBoxLayout, QWidget,
)

from Solar import themed_dialogs
from Solar.codesnap.renderer import BACKDROPS
from Solar.codesnap.view import CodeSnapView
from Solar.theme_utils import ThemeColors, _wcag_contrast


class CodeSnapTab(QWidget):
    def __init__(self, parent, data, theme_manager, theme_name=None):
        super().__init__(parent)
        self.setAttribute(Qt.WidgetAttribute.WA_StyledBackground)
        self.setObjectName("codesnapTab")
        self.theme_manager = theme_manager
        self.theme_name = theme_name or theme_manager.current_theme
        self._source = None
        self._refresh = QTimer(self)
        self._refresh.setSingleShot(True)
        self._refresh.setInterval(40)
        self._refresh.timeout.connect(self._capture)

        layout = QVBoxLayout(self)
        layout.setContentsMargins(0, 0, 0, 0)
        layout.setSpacing(0)
        self.preview = CodeSnapView(None, theme_manager, self.theme_name, self)
        layout.addWidget(self.preview, 1)
        footer = QHBoxLayout()
        footer.setContentsMargins(12, 12, 12, 14)
        footer.setSpacing(7)
        footer.addStretch()
        self.swatches = QButtonGroup(self)
        for name in BACKDROPS:
            button = QPushButton()
            button.setCheckable(True)
            button.setFixedSize(24, 24)
            button.setAccessibleName(name)
            button.setToolTip(name)
            button.setCursor(Qt.CursorShape.PointingHandCursor)
            button.clicked.connect(lambda _, key=name: self.preview.set_backdrop(key))
            self.swatches.addButton(button)
            button.setChecked(name == self.preview.backdrop)
            footer.addWidget(button)
        footer.addSpacing(9)
        self.btn_save = QPushButton("Сохранить PNG")
        self.btn_save.setObjectName("capture")
        self.btn_save.setIconSize(QSize(20, 20))
        self.btn_save.setCursor(Qt.CursorShape.PointingHandCursor)
        self.btn_save.clicked.connect(self._save)
        self._confirmation = QTimer(self)
        self._confirmation.setSingleShot(True)
        self._confirmation.timeout.connect(self._reset_label)
        footer.addWidget(self.btn_save)
        self.dimensions = QLabel()
        self.dimensions.setContentsMargins(8, 0, 0, 0)
        footer.addWidget(self.dimensions)
        footer.addStretch()
        layout.addLayout(footer)
        self.apply_theme(self.theme_name)
        self.set_data(data)

    def resizeEvent(self, event):
        super().resizeEvent(event)
        self.dimensions.setVisible(self.width() >= 460)

    def follow(self, editor, immediate=False):
        if not editor.hasSelectedText() and (not self._source or self._source() is not editor):
            return
        self._source = ref(editor)
        # Не перезапускаем таймер при движении мыши — обновляем и во время выделения.
        if immediate:
            self._capture()
        elif not self._refresh.isActive():
            self._refresh.start()

    def _capture(self):
        self._refresh.stop()
        editor = self._source() if self._source else None
        if editor is None or sip.isdeleted(editor):
            return
        try:
            self.set_data(editor._build_codesnap_data())
        except ValueError as exc:
            self.set_data(None, str(exc))

    def _reset_label(self):
        self._confirmation.stop()
        self.btn_save.setText("Сохранить PNG")

    def set_data(self, data, error=""):
        self._reset_label()
        self.data = data
        self.preview.set_data(data, error)
        renderer = self.preview.renderer
        self.btn_save.setEnabled(renderer is not None)
        if renderer:
            size = renderer.export_size
            self.dimensions.setText(f"{size.width()} × {size.height()}")
        else:
            self.dimensions.clear()

    def apply_theme(self, theme_name: str):
        from Solar.widgets.file_icons import load_ui_icon
        self.theme_name = theme_name
        tc = ThemeColors.from_theme_manager(self.theme_manager, theme_name)
        self.preview.theme = tc
        self.preview.update()
        if self._source:
            # Все редакторы получат новую палитру к следующему циклу событий.
            self._refresh.start()
        accent = tc.accent_color
        ink = max((QColor("#101419"), QColor("#ffffff")),
                  key=lambda c: _wcag_contrast(c, accent))
        self.btn_save.setIcon(load_ui_icon("camera", ink))
        self.setStyleSheet(f"""
            #codesnapTab {{ background: {tc.bg}; }}
            #codesnapTab QLabel {{ color: {tc.fg}; font-size: 12px; }}
            QPushButton#capture {{
                background: {accent.name()}; color: {ink.name()};
                border: 2px solid transparent; border-radius: 10px;
                font-size: 13px; font-weight: 600; padding: 8px 14px;
            }}
            QPushButton#capture:hover {{ background: {accent.lighter(110).name()}; }}
            QPushButton#capture:pressed {{ background: {accent.darker(110).name()}; }}
            QPushButton#capture:focus {{ border-color: {tc.fg}; }}
            QPushButton#capture:disabled {{ background: {tc.border}; color: {tc.fg}; }}
        """)
        for button, colors in zip(self.swatches.buttons(), BACKDROPS.values()):
            button.setStyleSheet(f"""
                QPushButton {{
                    background: qlineargradient(x1:0,y1:0,x2:1,y2:1,
                        stop:0 {colors[0]}, stop:0.5 {colors[1]}, stop:1 {colors[2]});
                    border-radius: 12px; border: 2px solid {tc.bg};
                }}
                QPushButton:hover, QPushButton:focus {{ border-color: {accent.name()}; }}
                QPushButton:checked {{ border-color: {tc.fg}; }}
            """)

    def _save(self):
        if self._refresh.isActive():
            self._capture()
        renderer = self.preview.renderer
        if renderer is None:
            return
        colors = BACKDROPS[self.preview.backdrop]
        name = Path(self.data.file_path).stem if self.data.file_path else "CodeSnap"
        dialog = QFileDialog(self, "Сохранить снимок", name + ".png", "PNG (*.png)")
        dialog.setAcceptMode(QFileDialog.AcceptMode.AcceptSave)
        dialog.setDefaultSuffix("png")
        try:
            if not dialog.exec():
                return
            path = dialog.selectedFiles()[0]
        finally:
            dialog.deleteLater()
        try:
            if not path.lower().endswith(".png"):
                raise ValueError("Укажите расширение .png")
            image = renderer.image(colors)
            file = QSaveFile(path)
            if not file.open(QIODevice.OpenModeFlag.WriteOnly):
                raise OSError(file.errorString())
            if not image.save(file, "PNG"):
                file.cancelWriting()
                raise OSError("Не удалось записать изображение PNG")
            if not file.commit():
                raise OSError(file.errorString())
            self.btn_save.setText("Сохранено")
            self._confirmation.start(1600)
        except (OSError, ValueError, MemoryError) as exc:
            themed_dialogs.warning(self, "CodeSnap", str(exc), self.theme_manager, self.theme_name)
