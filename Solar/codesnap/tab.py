"""
CodeSnap tab widget (preview only).
"""
from PyQt6.QtCore import Qt
from PyQt6.QtGui import QGuiApplication
from PyQt6.QtWidgets import QWidget, QVBoxLayout, QHBoxLayout, QPushButton, QFileDialog

from Solar.theme_utils import ThemeColors
from Solar.scrollbar_qss import scrollbar_qss
from Solar.codesnap.view import CodeSnapView


class CodeSnapTab(QWidget):
    def __init__(self, parent, data, theme_manager, theme_name=None):
        super().__init__(parent)
        self.setAttribute(Qt.WidgetAttribute.WA_StyledBackground, True)
        self.data = data
        self.theme_manager = theme_manager
        self.theme_name = theme_name or ""
        self.setObjectName('codesnapTab')

        layout = QVBoxLayout(self)
        layout.setContentsMargins(8, 8, 8, 8)
        layout.setSpacing(8)

        top = QHBoxLayout()
        top.setContentsMargins(0, 0, 0, 0)
        top.setSpacing(6)
        top.addStretch(1)
        self.btn_save = QPushButton('Сохранить')
        top.addWidget(self.btn_save)
        layout.addLayout(top)

        self.preview = CodeSnapView(data=data, theme_manager=theme_manager, theme_name=self.theme_name)
        layout.addWidget(self.preview, 1)

        self.btn_save.clicked.connect(self._save)

        if self.theme_name:
            self.apply_theme(self.theme_name)

    def set_data(self, data):
        self.data = data
        try:
            self.preview.data = data
            self.preview.update()
        except Exception:
            pass

    def apply_theme(self, theme_name: str):
        self.theme_name = theme_name or self.theme_name
        try:
            tc = ThemeColors.from_theme_manager(self.theme_manager, self.theme_name)
        except Exception:
            tc = None
        try:
            bg = tc.editor_bg_color.name() if tc and hasattr(tc, 'editor_bg_color') else "#1e1e1e"
        except Exception:
            bg = "#1e1e1e"
        try:
            fg = tc.fg if tc and hasattr(tc, 'fg') else "#d4d4d4"
        except Exception:
            fg = "#d4d4d4"
        try:
            border_c = getattr(tc, 'border', None)
            border = border_c.name() if hasattr(border_c, 'name') else "#2d2d2d"
        except Exception:
            border = "#2d2d2d"
        try:
            sel = getattr(tc, 'selection', None)
            hover = sel if isinstance(sel, str) else (sel.name() if hasattr(sel, 'name') else "#3a3d41")
        except Exception:
            hover = "#3a3d41"
        try:
            bgc = getattr(tc, 'bg', None)
            btn_bg = bgc.name() if hasattr(bgc, 'name') else bg
        except Exception:
            btn_bg = bg

        from PyQt6.QtGui import QColor
        try:
            fg_q = QColor(fg)
        except Exception:
            fg_q = QColor("#d4d4d4")

        qss = f"""
            #codesnapTab {{
                background-color: {bg};
            }}
            QPushButton {{
                background-color: {btn_bg};
                color: {fg};
                border: 1px solid {border};
                border-radius: 4px;
                padding: 5px 10px;
            }}
            QPushButton:hover {{
                background-color: {hover};
            }}
        """
        qss += scrollbar_qss(bg, fg_q)
        self.setStyleSheet(qss)

        try:
            if hasattr(self.preview, 'apply_theme'):
                self.preview.apply_theme(self.theme_name)
            else:
                self.preview.set_theme(self.theme_name)
            self.preview.update()
        except Exception:
            pass

    def _get_pixmap(self):
        return self.preview.grab()

    def _save(self):
        path, _ = QFileDialog.getSaveFileName(self, 'Сохранить как PNG', 'codesnap.png', 'PNG Image (*.png)')
        if not path:
            return
        pix = self._get_pixmap()
        pix.save(path, 'PNG')
