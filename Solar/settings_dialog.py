"""Solar settings, hosted in an ordinary editor pane."""

from PyQt6.QtCore import QSignalBlocker, QSize, Qt
from PyQt6.QtGui import QColor
from PyQt6.QtWidgets import (
    QAbstractButton, QAbstractItemView, QBoxLayout, QComboBox, QFrame, QHBoxLayout,
    QLabel, QLineEdit, QListWidget, QListWidgetItem, QPlainTextEdit, QPushButton,
    QScrollArea, QSizePolicy, QSpinBox, QStackedWidget, QVBoxLayout, QWidget,
)

from Solar import themed_dialogs
from Solar.constants import UI_FONT_SIZE
from Solar.font_settings import ui_font_family
from Solar.scrollbar_qss import scrollbar_qss
from Solar.settings_apply import apply_settings, restart_lsp
from Solar.settings_schema import ACTION_RESET_ALL, ACTION_RESTART_LSP, iter_leaf_pages
from Solar.settings_store import app_settings
from Solar.settings_visuals import ThemeLink, TypeSample, icon, mix, readable
from Solar.settings_widgets import (
    ArrowComboBox, ComboControl, PathControl, SettingsControl, ShortcutControl,
    SpinControl, ToggleControl, build_control,
)
from Solar.theme_preview import ThemePreview, ThemePreviewPopup
from Solar.theme_utils import ThemeColors


# Short names in navigation. The full server names remain in the page heading.
_LANGUAGES = {
    "lsp.general": "Overview", "lsp.lumen": "Lumen", "lsp.clangd": "C / C++",
    "lsp.python": "Python", "lsp.rust": "Rust", "lsp.cl_lsp": "Common Lisp",
}


def _box(parent, direction=QVBoxLayout, margin=0, spacing=0):
    layout = direction(parent)
    layout.setContentsMargins(margin, margin, margin, margin)
    layout.setSpacing(spacing)
    return layout


class SettingsTab(QWidget):
    """One editable draft per main window, even when moved between panes."""

    def __init__(self, theme_manager, theme_name: str, window=None):
        super().__init__(window)
        self._theme_manager = theme_manager
        self._theme_name = self._current_theme = theme_name
        self._window = window
        self._controls = []
        self._baseline = {}
        self._pages = {}
        self._rows = {}
        self._nav_items = {}
        self._sections = []
        self._row_layouts = []
        self._samples = {}
        self._loading = True
        self.setObjectName("settingsTab")
        self.setAttribute(Qt.WidgetAttribute.WA_StyledBackground)
        self.setSizePolicy(QSizePolicy.Policy.Ignored, QSizePolicy.Policy.Ignored)
        self.resize(1000, 680)
        self._root = _box(self, QHBoxLayout)
        self._build_navigation()
        self._body = QWidget()
        self._body.setMaximumWidth(960)
        canvas = QWidget()
        canvas.setSizePolicy(QSizePolicy.Policy.Ignored, QSizePolicy.Policy.Ignored)
        _box(canvas, QHBoxLayout).addWidget(self._body)
        self._root.addWidget(canvas, 1)
        self._layout = _box(self._body)
        self._title = QLabel()
        self._title.setObjectName("pageTitle")
        self._title.setSizePolicy(QSizePolicy.Policy.Ignored, QSizePolicy.Policy.Preferred)
        self._layout.addWidget(self._title)
        self._stack = QStackedWidget()
        self._stack.setSizePolicy(QSizePolicy.Policy.Ignored, QSizePolicy.Policy.Ignored)
        self._layout.addWidget(self._stack, 1)
        # Search the schema, not the widget tree. Only instantiate visited pages.
        self._schema = {}
        self._targets = {}
        for key, title, items in iter_leaf_pages():
            items = [item for item in items if item.get("action") != ACTION_RESET_ALL]
            self._schema[key] = (title, items)
            self._targets[key] = [
                " ".join((item["key"], item.get("label", ""), title, _LANGUAGES.get(key, ""),
                          item.get("text", ""), item.get("help", ""))).casefold()
                for item in items
            ]
        self._build_page("general", *self._schema["general"])
        self._empty = QLabel("No settings found. Try a different keyword.")
        self._empty.setWordWrap(True)
        self._empty.setAlignment(Qt.AlignmentFlag.AlignCenter)
        self._stack.addWidget(self._empty)
        self._build_footer()
        self._fields = dict(self._controls)
        self._baseline = self._values()
        self._loading = False
        self._nav.currentItemChanged.connect(self._select_page)
        self._picker.currentIndexChanged.connect(self._pick_page)
        self._search.textChanged.connect(self._filter)
        self._filter("")
        self.setFocusProxy(self._search)
        self._adapt()
        self.apply_theme(theme_name)
        self._changed()

    def _build_navigation(self):
        self._rail = QFrame()
        self._rail.setObjectName("settingsRail")
        self._root.addWidget(self._rail)
        self._rail_layout = _box(self._rail, spacing=12)
        self._heading = QLabel("Settings")
        self._heading.setObjectName("settingsHeading")
        self._rail_layout.addWidget(self._heading)
        self._search = QLineEdit()
        self._search.setObjectName("settingsSearch")
        self._search.setAccessibleName("Search settings")
        self._search.setPlaceholderText("Search settings")
        self._find_icon = self._search.addAction(
            icon("search", "#888888"), QLineEdit.ActionPosition.LeadingPosition)
        self._clear_action = self._search.addAction(
            icon("clear", "#888888"), QLineEdit.ActionPosition.TrailingPosition)
        self._clear_action.setToolTip("Clear search")
        self._clear_action.triggered.connect(self._search.clear)
        self._rail_layout.addWidget(self._search, 0)
        self._picker = ArrowComboBox()
        self._picker.setAccessibleName("Category")
        self._picker.setSizePolicy(QSizePolicy.Policy.Ignored, QSizePolicy.Policy.Fixed)
        self._rail_layout.addWidget(self._picker)
        self._nav = QListWidget()
        self._nav.setObjectName("settingsNav")
        self._nav.setAccessibleName("Settings categories")
        self._nav.setHorizontalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAlwaysOff)
        self._nav.setVerticalScrollMode(QAbstractItemView.ScrollMode.ScrollPerPixel)
        self._nav.setIconSize(QSize(16, 16))
        self._nav.setMouseTracking(True)
        self._rail_layout.addWidget(self._nav, 1)
        titles = {k: t for k, t, _ in iter_leaf_pages()}
        for heading, keys in (
            ("Workspace", ("general", "editor", "themes", "view", "autosave", "terminal", "shortcuts")),
            ("Language servers", tuple(_LANGUAGES)), ("Solar", ("about",)),
        ):
            header = QListWidgetItem(self._nav)
            header.setFlags(Qt.ItemFlag.NoItemFlags)
            header.setSizeHint(QSize(1, 33))
            label = QLabel(heading.upper())
            label.setObjectName("sectionTitle")
            self._nav.setItemWidget(header, label)
            self._sections.append((header, keys))
            for key in keys:
                name = _LANGUAGES.get(key, titles[key])
                item = QListWidgetItem(name, self._nav)
                item.setData(Qt.ItemDataRole.UserRole, key)
                item.setToolTip(titles[key] if key != "lsp.general" else "Language servers")
                self._nav_items[key] = item

    def _build_footer(self):
        footer = QFrame()
        footer.setObjectName("settingsFooter")
        bottom = _box(footer, QHBoxLayout, spacing=8)
        bottom.setContentsMargins(0, 14, 0, 0)
        self._reset_btn = QPushButton("Reset defaults")
        self._reset_btn.setToolTip("Reset all settings to defaults")
        self._reset_btn.setObjectName("resetSettings")
        self._reset_btn.clicked.connect(self._reset_all)
        bottom.addWidget(self._reset_btn)
        bottom.addStretch(1)
        self._status = QLabel()
        bottom.addWidget(self._status)
        self._discard_btn = QPushButton("Discard")
        self._discard_btn.clicked.connect(self._discard)
        bottom.addWidget(self._discard_btn)
        self._apply_btn = QPushButton("Apply changes")
        self._apply_btn.setObjectName("applySettings")
        self._apply_btn.clicked.connect(self.save_and_apply)
        bottom.addWidget(self._apply_btn)
        self._layout.addWidget(footer)

    def _build_page(self, page_key, title, items):
        scroll = QScrollArea()
        scroll.setWidgetResizable(True)
        scroll.setFrameShape(QFrame.Shape.NoFrame)
        scroll.setHorizontalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAlwaysOff)
        page = QWidget()
        page.setObjectName("settingsPage")
        layout = _box(page, spacing=0)
        layout.setContentsMargins(0, 0, 8, 14)
        if page_key in ("general", "editor"):
            sample = TypeSample(code=page_key == "editor")
            self._samples[page_key] = sample
            layout.addWidget(sample)
        self._rows[page_key] = []
        for item in items:
            key, kind = item["key"], item["type"]
            control = build_control(item)
            if kind != "info":
                self._configure_control(item, control)
                self._watch(control)
            row = QFrame()
            row.setObjectName("settingRow")
            line = _box(row, QHBoxLayout, spacing=18)
            line.setContentsMargins(0, 15, 0, 15)
            label = item.get("label", "")
            if kind not in ("info", "button"):
                desc = QVBoxLayout()
                desc.setSpacing(4)
                name = QLabel(label)
                name.setObjectName("settingsName")
                name.setWordWrap(True)
                desc.addWidget(name)
                if item.get("help"):
                    help_label = QLabel(item["help"])
                    help_label.setWordWrap(True)
                    desc.addWidget(help_label)
                line.addLayout(desc, 1)
                self._row_layouts.append((line, kind, control))
                if kind == "combo":
                    control.combo.setMinimumContentsLength(6)
                    control.combo.setSizeAdjustPolicy(
                        QComboBox.SizeAdjustPolicy.AdjustToMinimumContentsLengthWithIcon)
                    control.combo.setToolTip(control.combo.currentText())
                    control.combo.currentTextChanged.connect(control.combo.setToolTip)
                if kind == "spin":
                    control.spin.setMinimumWidth(112)
                for field in control.findChildren((QComboBox, QLineEdit, QAbstractButton, QPlainTextEdit, QSpinBox)):
                    if not field.accessibleName():
                        field.setAccessibleName(label)
            line.addWidget(control)
            if kind == "button":
                line.addStretch(1)
            layout.addWidget(row)
            self._rows[page_key].append((row, key))
            if key == "themes.current":
                self._theme_preview = ThemePreview(self._theme_manager)
                layout.addWidget(self._theme_preview)
                control.combo.currentTextChanged.connect(self._refresh_theme_preview)
                self._refresh_theme_preview()
        if page_key == "general":
            self._theme_link = ThemeLink()
            self._theme_link.clicked.connect(self._show_themes)
            layout.addSpacing(18)
            layout.addWidget(self._theme_link)
        layout.addStretch(1)
        scroll.setWidget(page)
        self._stack.addWidget(scroll)
        self._pages[page_key] = ("Language servers" if page_key == "lsp.general" else title, scroll)

    def _watch(self, control):
        # Connect the public value signals, not the ephemeral editor of a spin box.
        if isinstance(control, ToggleControl):
            control.switch.toggled.connect(self._changed)
        elif isinstance(control, ComboControl):
            control.combo.currentIndexChanged.connect(self._changed)
        elif isinstance(control, SpinControl):
            control.spin.valueChanged.connect(self._changed)
        elif isinstance(control, ShortcutControl):
            control._edit.textChanged.connect(self._changed)
        elif hasattr(control, "edit"):
            control.edit.textChanged.connect(self._changed)
        else:
            for button in control.findChildren(QAbstractButton):
                button.toggled.connect(self._changed)

    def _configure_control(self, item: dict, control: SettingsControl):
        """Загружает значение, настраивает динамику и действие кнопки."""
        store = app_settings()
        key = item.get("key", "")
        ctype = item.get("type")

        if ctype == "combo" and key == "themes.current":
            options = self._theme_manager.get_theme_names()
            current = store.get_str(key) or self._current_theme
            control.set_options(options, current)
            self._theme_popup = ThemePreviewPopup(self._theme_manager, control.combo)
        elif ctype == "combo" and key == "lsp.python_path":
            from Solar.python_env import (
                list_installed_pythons, python_version, selected_python,
            )
            entries = list_installed_pythons()
            current = store.get_str(key, "") or selected_python()["path"]
            values = [e["path"] for e in entries]
            if current and current not in values:
                entries.insert(0, {
                    "path": current,
                    "version": python_version(current) or "",
                })
            options = [
                f"Python {e['version']}  ({e['path']})" for e in entries
            ]
            values = [e["path"] for e in entries]
            control.set_data(options, values, current)
            # длинные пути: ширина ограничена, текст обрезается многоточием
            control.set_max_width(430)
        elif ctype == "combo" and key == "general.ui_font_family":
            from Solar.font_settings import ui_font_families, ui_font_family
            families = ui_font_families()
            current = store.get_str(key, "") or ui_font_family()
            if current not in families:
                families.insert(0, current)
            control.set_data(families, families, current)
            control.set_max_width(430)
        elif ctype == "combo" and key == "editor.code_font_family":
            from Solar.font_settings import mono_font_families, code_font_family
            families = mono_font_families()
            current = store.get_str(key, "") or code_font_family()
            if current not in families:
                families.insert(0, current)
            control.set_data(families, families, current)
            control.set_max_width(430)
        elif ctype == "combo" and key == "lsp.clangd.standard":
            from Solar.lsp.config import cpp_standard_options
            options = [label for label, _ in cpp_standard_options()]
            values = [value for _, value in cpp_standard_options()]
            control.set_data(options, values, store.get_str(key, ""))
            control.set_max_width(160)
        elif ctype == "path":
            if isinstance(control, PathControl):
                control.set_theme(self._theme_manager, self._theme_name)
            control.set_value(store.get(key, ""))
        elif ctype == "shortcut":
            if isinstance(control, ShortcutControl):
                control.set_default(item.get("default", ""))
            control.set_value(store.get(key))
        elif ctype == "button":
            action = item.get("action")
            if action == ACTION_RESTART_LSP:
                control.set_click_handler(self._restart_lsp)
        else:
            control.set_value(store.get(key))

        self._controls.append((key, control))

    def _values(self):
        return {key: value for key, c in self._controls if (value := c.get_value()) is not None}

    def _changes(self):
        return {k: v for k, v in self._values().items() if v != self._baseline.get(k)}

    def has_changes(self):
        return bool(self._changes())

    def _changed(self):
        if self._loading:
            return
        changes = self._changes()
        self._apply_btn.setEnabled(bool(changes))
        self._discard_btn.setVisible(bool(changes))
        self._status.setText(f"{len(changes)} unsaved change" + ("s" if len(changes) != 1 else "")
                             if changes else "")
        self._refresh_samples()
        theme = self._fields.get("themes.current")
        name = theme.get_value() if theme else self._current_theme
        self._theme_link.set_theme(name, self._theme_manager.themes.get(name, {}))

    def _refresh_samples(self):
        for key, sample in self._samples.items():
            code = key == "editor"
            prefix = "editor.code_font_" if code else "general.ui_font_"
            sample.refresh(self._fields[prefix + "family"].get_value(),
                           self._fields[prefix + "size"].get_value(),
                           self._fields["editor.line_spacing"].get_value() if code else 0,
                           *self._sample_colors)

    def _discard(self):
        self._loading = True
        for key, value in self._baseline.items():
            self._fields[key].set_value(value)
        self._loading = False
        self._changed()

    def save_and_apply(self):
        changes = self._changes()
        if not changes:
            return
        store = app_settings()
        store.set_many(changes)
        store.save()
        self._baseline = self._values()
        if self._window is not None:
            apply_settings(self._window)
            self.apply_theme(self._window.current_theme)
        self._changed()

    def confirm_close(self):
        if not self.has_changes():
            return True
        buttons = themed_dialogs.StandardButton
        reply = themed_dialogs.question(
            self, "Settings", "Save changes to settings?",
            buttons.Save | buttons.Discard | buttons.Cancel, buttons.Cancel,
            self._theme_manager, self._theme_name)
        if reply == buttons.Save:
            self.save_and_apply()
        return reply in (buttons.Discard, buttons.Save)

    def _reset_all(self):
        buttons = themed_dialogs.StandardButton
        reply = themed_dialogs.question(
            self, "Reset Settings", "Reset all settings to defaults?",
            buttons.Yes | buttons.Cancel, buttons.Cancel, self._theme_manager, self._theme_name)
        if reply != buttons.Yes:
            return
        store = app_settings()
        store.reset()
        store.save()
        self._loading = True
        from Solar.font_settings import code_font_family
        from Solar.python_env import selected_python
        fallback = {"general.ui_font_family": ui_font_family(),
                    "editor.code_font_family": code_font_family(),
                    "themes.current": self._current_theme,
                    "lsp.python_path": selected_python()["path"]}
        for key, control in self._controls:
            control.set_value(fallback.get(key, store.get(key)))
        self._baseline = self._values()
        self._loading = False
        if self._window is not None:
            apply_settings(self._window)
        self.apply_theme(self._current_theme)
        self._changed()

    def _restart_lsp(self):
        if self._window is None:
            return
        # A server restart should never commit unrelated drafts.
        changes = {k: v for k, v in self._changes().items() if k.startswith("lsp.")}
        if changes:
            from Solar.settings_apply import apply_lsp_overrides
            store = app_settings()
            store.set_many(changes)
            store.save()
            self._baseline.update(changes)
            apply_lsp_overrides()
            self._changed()
        restart_lsp(self._window)

    def _refresh_theme_preview(self):
        name = next(c.get_value() for k, c in self._controls if k == "themes.current")
        if name in self._theme_manager.themes:
            self._theme_preview.set_theme(name)

    def _show_themes(self):
        self._search.clear()
        self._nav.setCurrentItem(self._nav_items["themes"])

    def focus_search(self):
        self._search.setFocus()
        self._search.selectAll()

    def _select_page(self, item, previous=None):
        if not item:
            return
        key = item.data(Qt.ItemDataRole.UserRole)
        if key not in self._schema:
            return
        if key not in self._pages:
            start = len(self._controls)
            self._build_page(key, *self._schema[key])
            added = self._controls[start:]
            self._fields.update(added)
            for name, control in added:
                value = control.get_value()
                if value is not None:
                    self._baseline[name] = value
            self._style_controls(added)
            self._adapt()
            self._refresh_samples()
        title, scroll = self._pages[key]
        for (row, _), visible in zip(self._rows[key], self._matches[key]):
            row.setVisible(visible)
        if key in self._samples:
            self._samples[key].setVisible(any(not row.isHidden() for row, name in self._rows[key]
                                              if "_font_" in name or "line_spacing" in name))
        if key == "themes":
            self._theme_preview.setVisible(self._matches[key][0])
        self._title.setText(title)
        self._stack.setCurrentWidget(scroll)
        with QSignalBlocker(self._picker):
            self._picker.setCurrentIndex(self._picker.findData(key))

    def _pick_page(self, index):
        key = self._picker.itemData(index)
        if key in self._nav_items:
            self._nav.setCurrentItem(self._nav_items[key])

    def _filter(self, text):
        self._clear_action.setVisible(bool(text))
        terms = text.casefold().split()
        current = self._nav.currentItem()
        matches = []
        self._matches = {}
        with QSignalBlocker(self._picker), QSignalBlocker(self._nav):
            self._picker.clear()
            for key, item in self._nav_items.items():
                self._matches[key] = [all(term in target for term in terms)
                                      for target in self._targets[key]]
                found = any(self._matches[key])
                item.setHidden(not found)
                if found:
                    matches.append(item)
                    name = ("LSP · " if key.startswith("lsp.") else "") + item.text()
                    self._picker.addItem(name, key)
                if key in self._pages:
                    self._pages[key][1].verticalScrollBar().setValue(0)
            for header, keys in self._sections:
                header.setHidden(all(self._nav_items[k].isHidden() for k in keys))
        self._theme_link.setVisible(not terms)
        if matches:
            item = current if current in matches else matches[0]
            with QSignalBlocker(self._nav):
                self._nav.setCurrentItem(item)
            self._select_page(item)
        else:
            self._stack.setCurrentWidget(self._empty)
            self._title.setText("Search")

    def resizeEvent(self, event):
        super().resizeEvent(event)
        self._adapt()

    def _adapt(self):
        compact = self.width() < 770
        width = self.width() if compact else self.width() - 218
        gap = 14 if width < 550 else 30
        self._root.setDirection(QBoxLayout.Direction.TopToBottom if compact
                                else QBoxLayout.Direction.LeftToRight)
        self._rail_layout.setDirection(QBoxLayout.Direction.LeftToRight if compact
                                       else QBoxLayout.Direction.TopToBottom)
        self._heading.setVisible(not compact)
        self._nav.setVisible(not compact)
        self._picker.setVisible(compact)
        self._rail_layout.setContentsMargins(12, 12 if compact else 23, 12, 10)
        self._rail.setMinimumWidth(0 if compact else 218)
        self._rail.setMaximumWidth(16777215 if compact else 218)
        self._rail_layout.setStretch(1, 1 if compact else 0)
        self._rail_layout.setStretch(2, 1 if compact else 0)
        self._layout.setContentsMargins(gap, 10 if compact else 22, gap, gap)
        self._title.setVisible(not compact)
        self._status.setVisible(width > 590)
        self._reset_btn.setText("Reset" if width < 455 else "Reset defaults")
        self._apply_btn.setText("Apply" if width < 455 else "Apply changes")
        for line, kind, control in self._row_layouts:
            vertical = (kind in ("path", "multiline") or
                        (width < 560 and kind not in ("toggle", "spin")))
            line.setDirection(QBoxLayout.Direction.TopToBottom if vertical
                              else QBoxLayout.Direction.LeftToRight)
            line.setSpacing(9 if vertical else 18)
            if kind in ("combo", "shortcut"):
                control.setMinimumWidth(0 if vertical else 210)
                control.setMaximumWidth(16777215 if vertical else 210)
            if kind == "radio":
                layout = control.layout().itemAt(0).layout()
                layout.setDirection(QBoxLayout.Direction.TopToBottom if width < 340
                                    else QBoxLayout.Direction.LeftToRight)

    def apply_theme(self, theme_name):
        # The menu can change the active theme while this tab is in the background.
        if theme_name != self._current_theme:
            key = "themes.current"
            control = self._fields.get(key)
            if control:
                if control.get_value() == self._baseline[key]:
                    control.set_value(theme_name)
                self._baseline[key] = theme_name
            self._current_theme = theme_name
            self._changed()
        signature = (theme_name, ui_font_family())
        if getattr(self, "_styled", None) == signature:
            return
        self._styled = signature
        self._theme_name = theme_name
        tc = ThemeColors.from_theme_manager(self._theme_manager, theme_name)
        bg = tc.editor_bg_color.name()
        fg = tc.fg_color.name()
        panel = mix(bg, "#000000", .13 if tc.dark else .035)
        field = mix(bg, fg, .055)
        border = mix(bg, fg, .17)
        line = mix(bg, fg, .11)
        muted = readable(mix(bg, fg, .70), bg)
        selected = mix(panel, tc.accent_color, .14)
        accent = readable(tc.accent_color, selected)
        on_accent = readable(bg, accent)
        hover = mix(bg, fg, .10)
        self._sample_colors = bg, fg, accent, readable(muted, mix(bg, accent, .05))
        self._refresh_samples()
        for key, item in self._nav_items.items():
            item.setIcon(icon(key, muted, accent))
        for button in self.findChildren(QAbstractButton):
            button.setCursor(Qt.CursorShape.PointingHandCursor)
        self._find_icon.setIcon(icon("search", muted))
        self._clear_action.setIcon(icon("clear", muted))
        self._reset_btn.setIcon(icon("reset", muted))
        self._theme_link.setIcon(icon("themes", accent))
        self._apply_btn.setIcon(icon("apply", on_accent))
        self._picker.set_arrow_color(QColor(fg))
        self._style_controls(self._controls)
        self.setStyleSheet(f"""
            #settingsTab, #settingsPage {{ background: {bg}; }}
            #settingsTab QWidget {{
                font-family: "{ui_font_family()}";
                font-size: {UI_FONT_SIZE}pt;
            }}
            QFrame#settingsRail {{ background: {panel}; border-right: 1px solid {line}; }}
            QLabel {{ color: {muted}; background: transparent; }}
            #settingsTab QLabel#settingsHeading {{
                color: {fg}; font-size: 15pt; font-weight: 600; padding-left: 8px;
            }}
            #settingsTab QLabel#pageTitle {{
                color: {fg}; font-size: 17pt; font-weight: 600; padding-bottom: 18px;
            }}
            #settingsTab QLabel#sectionTitle {{
                color: {muted}; font-weight: 600; font-size: 8pt;
                letter-spacing: 1px; padding: 8px 0 0 10px;
            }}
            #settingsTab QLabel#settingsName {{ color: {fg}; font-weight: 600; font-size: 11pt; }}
            #settingsTab QLabel#shortcutDefault {{ font-size: 9pt; }}
            QFrame#settingRow {{ border: none; border-bottom: 1px solid {line}; }}
            QFrame#settingsFooter {{ border: none; border-top: 1px solid {line}; }}
            QListWidget#settingsNav {{
                background: transparent; color: {fg}; border: 0; outline: 0;
            }}
            QListWidget#settingsNav::item {{
                height: 30px; padding: 0 9px; border: 1px solid transparent;
                border-radius: 6px; margin: 1px 0;
            }}
            QListWidget#settingsNav::item:enabled:hover {{ background: {hover}; }}
            QListWidget#settingsNav::item:selected {{
                color: {accent}; background: {selected}; font-weight: 600;
            }}
            QListWidget#settingsNav:focus::item:selected {{ border-color: {accent}; }}
            QLineEdit, QPlainTextEdit, QSpinBox, QComboBox {{
                background: {field}; color: {fg}; border: 1px solid {border};
                border-radius: 6px; padding: 6px 9px;
                selection-background-color: {accent}; selection-color: {on_accent};
                placeholder-text-color: {muted};
            }}
            QLineEdit#settingsSearch {{ padding: 7px 4px; background: {bg}; }}
            QSpinBox {{ padding-right: 40px; }}
            QLineEdit:focus, QPlainTextEdit:focus, QSpinBox:focus, QComboBox:focus,
            QComboBox:hover {{ border-color: {accent}; }}
            QComboBox {{ padding-right: 24px; }}
            QComboBox::drop-down {{ width: 20px; border: 0; }}
            QComboBox::down-arrow {{ width: 0; height: 0; }}
            QComboBox QAbstractItemView {{
                background: {bg}; color: {fg}; border: 1px solid {border};
                selection-background-color: {selected}; selection-color: {accent}; outline: 0;
            }}
            QComboBox QAbstractItemView::item {{ padding: 3px 8px; }}
            QComboBox QAbstractItemView::item:hover {{ background: {hover}; }}
            QComboBox QAbstractItemView::item:selected {{ background: {selected}; color: {accent}; }}
            QRadioButton {{ color: {fg}; spacing: 6px; background: transparent; }}
            QRadioButton::indicator {{
                width: 14px; height: 14px; border-radius: 8px;
                border: 1px solid {muted}; background: {field};
            }}
            QRadioButton::indicator:checked {{
                border-color: {accent};
                background: qradialgradient(cx:.5,cy:.5,radius:.5,fx:.5,fy:.5,
                    stop:0 {accent},stop:.55 {accent},stop:.62 {bg},stop:1 {bg});
            }}
            QPushButton, QToolButton {{
                color: {fg}; background: {field}; border: 1px solid {border};
                border-radius: 6px; padding: 7px 12px;
            }}
            QPushButton#themeLink {{
                text-align: left; padding: 16px; border-radius: 8px;
            }}
            QPushButton#resetSettings {{
                color: {muted}; padding: 7px 4px; background: transparent;
                border-color: transparent;
            }}
            QPushButton:hover, QToolButton:hover, QPushButton#resetSettings:hover,
            QPushButton#themeLink:hover {{ background: {hover}; color: {fg}; }}
            QPushButton#applySettings {{
                background: {accent}; color: {on_accent}; border-color: transparent; font-weight: 600;
            }}
            QPushButton#applySettings:hover {{ background: {mix(accent, fg, .16)}; }}
            QPushButton#applySettings:disabled {{
                background: {selected}; color: {muted}; border-color: {line};
            }}
            QPushButton:focus, QToolButton:focus, QPushButton#resetSettings:focus,
            QPushButton#applySettings:focus {{ border-color: {accent}; }}
            QScrollArea, QScrollArea > QWidget {{ background: transparent; border: none; }}
        """ + scrollbar_qss(bg, QColor(fg)))

    def _style_controls(self, controls):
        bg, fg, accent, _ = self._sample_colors
        for _key, control in controls:
            if isinstance(control, ToggleControl):
                control.set_colors(QColor(mix(bg, fg, .38)), QColor(accent), QColor(readable(bg, accent)))
            elif isinstance(control, SpinControl):
                control.spin.set_plus_minus_colors(QColor(fg), QColor(mix(bg, fg, .17)))
            elif isinstance(control, ComboControl):
                control.combo.set_arrow_color(QColor(fg))
            elif isinstance(control, PathControl):
                control.set_theme(self._theme_manager, self._theme_name)


def confirm_settings_close(panes):
    """Include background drafts when their pane or window is closing."""
    for pane in panes:
        for i in range(pane.tabs.count()):
            tab = pane.tabs.widget(i)
            if isinstance(tab, SettingsTab) and not tab.confirm_close():
                return False
    return True


def open_settings(window) -> SettingsTab:
    """Focus the existing draft or add it to the active editor pane."""
    from Solar.detached_window import all_detached_windows
    for host in (window, *all_detached_windows()):
        for pane in host.tile_manager.panes():
            for i in range(pane.tabs.count()):
                tab = pane.tabs.widget(i)
                if isinstance(tab, SettingsTab) and tab._window is window:
                    pane.tabs.setCurrentWidget(tab)
                    if host is not window:
                        host.raise_()
                        host.activateWindow()
                    tab.focus_search()
                    return tab
    pane = window.tile_manager.get_active_pane()
    tab = SettingsTab(window.theme_manager, window.current_theme, window)
    pane._add_tab_widget(tab, "Settings", {"type": "settings"})
    tab.focus_search()
    return tab
