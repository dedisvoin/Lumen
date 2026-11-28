"""
LspServersWidget — вкладка со списком LSP-серверов и их логами.

Показывает все сконфигурированные/запущенные LSP-серверы, их состояние
и даёт возможность посмотреть логи stderr.
"""

from typing import Optional

from PyQt6.QtCore import Qt, QTimer, QRectF, QSize
from PyQt6.QtGui import QColor, QFont, QPainter, QTextOption
from PyQt6.QtWidgets import (
    QAbstractItemView, QHBoxLayout, QHeaderView, QSplitter,
    QTableWidget, QTableWidgetItem, QTextEdit, QToolButton, QVBoxLayout, QWidget,
)

from Solar.font_settings import code_font_family
from Solar.lsp.manager import get_lsp_manager
from Solar.scrollbar_qss import scrollbar_qss
from Solar.theme_utils import ThemeColors
from Solar.widgets.animated_hover import HoverFade


class _HoverButton(QToolButton):
    _HOVER_INSET = 0
    _HOVER_RADIUS = 8

    def __init__(self, parent=None):
        super().__init__(parent)
        self._hover_color = QColor(255, 255, 255, 20)
        self._fade = HoverFade(self)
        self.setAttribute(Qt.WidgetAttribute.WA_Hover)
        self.setStyleSheet("QToolButton { border: none; background: transparent; }")

    def set_hover_color(self, color: QColor):
        self._hover_color = QColor(color)
        self.update()

    def enterEvent(self, event):
        self._fade.fade_in()
        super().enterEvent(event)

    def leaveEvent(self, event):
        self._fade.fade_out()
        super().leaveEvent(event)

    def paintEvent(self, event):
        c = QColor(self._hover_color)
        c.setAlpha(round(c.alpha() * self._fade.progress()))
        if c.alpha() > 0:
            p = QPainter(self)
            p.setRenderHint(QPainter.RenderHint.Antialiasing)
            rect = QRectF(self.rect()).adjusted(
                self._HOVER_INSET, self._HOVER_INSET,
                -self._HOVER_INSET, -self._HOVER_INSET,
            )
            p.setPen(Qt.PenStyle.NoPen)
            p.setBrush(c)
            p.drawRoundedRect(rect, self._HOVER_RADIUS, self._HOVER_RADIUS)
            p.end()
        super().paintEvent(event)


class LspServersWidget(QWidget):
    def __init__(self, tile_manager=None, theme_manager=None):
        super().__init__()
        self.setAttribute(Qt.WidgetAttribute.WA_StyledBackground, True)
        self._tm = tile_manager
        self._theme_manager = theme_manager
        self._theme_name = ""
        self._fg = "#cdd6f4"
        self._muted = "#6c7086"
        self._accent = "#89b4fa"
        self._ok = "#a6e3a1"
        self._warn = "#f9e2af"
        self._err = "#f38ba8"
        self._selected_key = None

        self._refresh = _HoverButton(self)
        self._refresh.setText("Refresh")
        self._refresh.setToolTip("Refresh list")
        self._refresh.clicked.connect(self.refresh)

        header = QHBoxLayout()
        header.addStretch(1)
        header.addWidget(self._refresh)

        self._table = QTableWidget(0, 4)
        self._table.horizontalHeader().setVisible(False)
        self._table.verticalHeader().setVisible(False)
        self._table.setShowGrid(False)
        self._table.setAlternatingRowColors(False)
        self._table.setSelectionBehavior(QAbstractItemView.SelectionBehavior.SelectRows)
        self._table.setSelectionMode(QAbstractItemView.SelectionMode.SingleSelection)
        self._table.setEditTriggers(QAbstractItemView.EditTrigger.NoEditTriggers)
        self._table.setFont(QFont(code_font_family(), 9))
        self._table.horizontalHeader().setStretchLastSection(True)
        self._table.horizontalHeader().setSectionResizeMode(0, QHeaderView.ResizeMode.ResizeToContents)
        self._table.horizontalHeader().setSectionResizeMode(1, QHeaderView.ResizeMode.ResizeToContents)
        self._table.horizontalHeader().setSectionResizeMode(2, QHeaderView.ResizeMode.ResizeToContents)
        self._table.horizontalHeader().setSectionResizeMode(3, QHeaderView.ResizeMode.Stretch)
        self._table.itemSelectionChanged.connect(self._on_select)

        self._log = QTextEdit()
        self._log.setReadOnly(True)
        self._log.setFont(QFont(code_font_family(), 9))
        self._log.setLineWrapMode(QTextEdit.LineWrapMode.WidgetWidth)
        self._log.setWordWrapMode(QTextOption.WrapMode.WrapAnywhere)

        self._split = QSplitter(Qt.Orientation.Vertical)
        self._split.setHandleWidth(1)
        self._split.addWidget(self._table)
        self._split.addWidget(self._log)
        self._split.setSizes([200, 400])

        layout = QVBoxLayout(self)
        layout.setContentsMargins(8, 6, 8, 8)
        layout.setSpacing(6)
        layout.addLayout(header)
        layout.addWidget(self._split, 1)

        self._timer = QTimer(self)
        self._timer.setInterval(1000)
        self._timer.timeout.connect(self.refresh)
        self._timer.start()

        if self._theme_manager is not None:
            try:
                tn = getattr(self._theme_manager, 'current_theme_name', None)
                if callable(tn):
                    self.apply_theme(tn())
                else:
                    tn2 = getattr(self._theme_manager, 'theme_name', '')
                    if callable(tn2):
                        self.apply_theme(tn2())
                    elif isinstance(tn2, str):
                        self.apply_theme(tn2)
            except Exception:
                pass

        self.refresh()

    def apply_theme(self, theme_name: str):
        self._theme_name = theme_name
        tc = ThemeColors.from_theme_manager(self._theme_manager, theme_name)
        self._fg = tc.fg
        self._muted = tc.muted or tc.fg
        self._accent = tc.accent or tc.fg
        self._ok = getattr(tc, "success", None) or tc.accent or "#a6e3a1"
        self._warn = tc.warning or "#f9e2af"
        self._err = tc.error or "#f38ba8"
        bg = tc.editor_bg_color.name()
        hover = QColor(self._fg)
        hover.setAlpha(20)
        self._refresh.set_hover_color(hover)
        self._refresh.setStyleSheet(
            f"QToolButton {{ color: {self._fg}; border: none; background: transparent;"
            f" padding: 2px 8px; }}"
        )
        self.setStyleSheet(f"""
            LspServersWidget {{
                background: {bg};
                color: {self._fg};
            }}
            QLabel {{
                color: {self._fg};
                background: transparent;
            }}
            QTableWidget {{
                background: {bg};
                color: {self._fg};
                border: none;
                outline: none;
                gridline-color: transparent;
            }}
            QTableWidget::item {{
                padding: 2px 6px;
                border: none;
            }}
            QTableWidget::item:selected {{
                background: {tc.selection or tc.accent or self._muted};
                color: {self._fg};
            }}
            QHeaderView::section {{
                background: {bg};
                color: {self._muted};
                border: none;
                padding: 4px 6px;
            }}
            QTextEdit {{
                background: {bg};
                color: {self._fg};
                border: none;
            }}
            QSplitter::handle {{
                background: {tc.border};
            }}
            QSplitter::handle:vertical {{
                height: 1px;
            }}
        """ + scrollbar_qss(bg, QColor(self._fg)))
        pass
        self.refresh()

    def showEvent(self, event):
        super().showEvent(event)
        if not self._timer.isActive():
            self._timer.start()
        self.refresh()

    def hideEvent(self, event):
        super().hideEvent(event)
        self._timer.stop()

    def _status_key(self, st: dict) -> tuple:
        return (st.get("language_id") or "", st.get("root") or "")

    def _state_color(self, state: str) -> QColor:
        if state == "running":
            return QColor(self._ok)
        if state == "starting":
            return QColor(self._warn)
        if state == "error":
            return QColor(self._err)
        return QColor(self._muted)

    def refresh(self):
        try:
            manager = get_lsp_manager()
            statuses = manager.lsp_statuses()
        except Exception:
            statuses = []

        current_row = self._table.currentRow()
        if 0 <= current_row < self._table.rowCount():
            cur = self._table.item(current_row, 0)
            st = cur.data(Qt.ItemDataRole.UserRole) if cur else None
            if isinstance(st, dict):
                self._selected_key = self._status_key(st)

        self._table.blockSignals(True)
        self._table.setRowCount(0)
        if not statuses:
            self._table.setRowCount(1)
            msg = QTableWidgetItem("No LSP servers configured")
            msg.setForeground(QColor(self._muted))
            msg.setFlags(msg.flags() & ~Qt.ItemFlag.ItemIsEditable)
            self._table.setItem(0, 0, msg)
            for col in range(1, 4):
                empty = QTableWidgetItem("")
                empty.setFlags(empty.flags() & ~Qt.ItemFlag.ItemIsEditable)
                self._table.setItem(0, col, empty)
            self._table.setSpan(0, 0, 1, 4)
            self._table.blockSignals(False)
            self._selected_key = None
            self._log.setPlainText("No logs available")
            return

        self._table.clearSpans()
        self._table.setRowCount(len(statuses))
        select_row = 0
        for i, st in enumerate(statuses):
            server = st.get("server") or "?"
            lang = st.get("language_id") or "?"
            state = st.get("state") or "?"
            err = st.get("error") or ""
            root = st.get("root") or ""
            values = [server, lang, state, root]
            for col, value in enumerate(values):
                item = QTableWidgetItem(value)
                item.setFlags(item.flags() & ~Qt.ItemFlag.ItemIsEditable)
                if col == 2:
                    item.setForeground(self._state_color(state))
                else:
                    item.setForeground(QColor(self._fg))
                tip = err or " | ".join(values)
                item.setToolTip(tip)
                item.setData(Qt.ItemDataRole.UserRole, st)
                self._table.setItem(i, col, item)
            if self._selected_key and self._status_key(st) == self._selected_key:
                select_row = i

        self._table.selectRow(select_row)
        self._table.blockSignals(False)
        self._on_select()

    def _on_select(self):
        row = self._table.currentRow()
        item = self._table.item(row, 0) if row >= 0 else None
        if item is None:
            self._log.clear()
            return
        st = item.data(Qt.ItemDataRole.UserRole)
        if not isinstance(st, dict):
            self._log.clear()
            return
        self._selected_key = self._status_key(st)
        try:
            manager = get_lsp_manager()
            session = manager._sessions.get(
                (st.get("language_id") or "", st.get("root") or ""))
            parts = []
            server = st.get("server") or "?"
            lang = st.get("language_id") or "?"
            state = st.get("state") or "?"
            root = st.get("root") or ""
            parts.append(f"Server: {server}")
            parts.append(f"Language: {lang}")
            parts.append(f"State: {state}")
            if root:
                parts.append(f"Root: {root}")
            err = st.get("error") or ""
            if err:
                parts.append("")
                parts.append("Error:")
                parts.append(err)
            stderr = session.stderr_text().strip() if session is not None else ""
            trace = ""
            if session is not None:
                try:
                    trace = session.trace_text().strip()
                except Exception:
                    trace = ""
            if trace:
                parts.append("")
                parts.append("trace:")
                parts.append(trace)
            if stderr:
                parts.append("")
                parts.append("stderr:")
                parts.append(stderr)
            if not err and not trace and not stderr:
                parts.append("")
                if session is None:
                    parts.append("No active session / no logs available")
                else:
                    parts.append("No logs available")
            text = "\n".join(parts)
            sb = self._log.verticalScrollBar()
            at_bottom = sb.value() >= (sb.maximum() - 4)
            old_value = sb.value()
            if self._log.toPlainText() != text:
                self._log.setPlainText(text)
                if at_bottom:
                    sb.setValue(sb.maximum())
                else:
                    sb.setValue(min(old_value, sb.maximum()))
        except Exception as e:
            text = str(e)
            if self._log.toPlainText() != text:
                self._log.setPlainText(text)
