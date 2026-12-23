"""
Сохранение/восстановление сессии: окно, тема, дерево панелей, вкладки.

Пользовательские данные хранятся отдельно от проекта. Старые файлы
доступны для чтения до первого успешного сохранения.
"""

import json
from typing import Optional

from Solar.documents import atomic_write, snapshot_id
from Solar.resources import solar_path, state_directory

SESSION_DIR = state_directory()
SESSION_FILE = SESSION_DIR / "session.json"


def save_session(window) -> bool:
    try:
        return _save_snapshot(window)
    except (OSError, ValueError, TypeError, RuntimeError):
        return False


def _save_snapshot(window):
    """Снимок состояния окна в файл сессии (вызывается при закрытии)."""
    data = {
        "geometry": _geometry(window),
        "theme": window.current_theme,
        "root_sizes": [int(s) for s in window._root_splitter.sizes()],
        "tree_visible": window.file_tree.isVisible(),
        "folder": window.file_tree.root_path,
        "active": _active_tab(window),
        "tree": window.tile_manager.serialize(),
    }
    SESSION_DIR.mkdir(parents=True, exist_ok=True)
    backup = SESSION_FILE.with_suffix(".bak")
    version = snapshot_id(SESSION_FILE)
    if version and _read_session(SESSION_FILE) is not None:
        atomic_write(backup, SESSION_FILE.read_bytes(), snapshot_id(backup))
    atomic_write(SESSION_FILE, json.dumps(data, ensure_ascii=False).encode(), version)
    return True


def _valid_tree(tree):
    if not isinstance(tree, dict):
        return False
    if tree.get("type") == "split":
        children = tree.get("children")
        return (isinstance(children, list) and all(map(_valid_tree, children))
                and _int_list(tree.get("sizes", [])))
    tabs = tree.get("tabs")
    if tree.get("type") != "pane" or not isinstance(tabs, list):
        return False
    for tab in tabs:
        if not isinstance(tab, dict) or not isinstance(tab.get("bookmarks", []), list):
            return False
        for key in ("file_path", "content", "type", "cwd", "disk_version"):
            if tab.get(key) is not None and not isinstance(tab[key], str):
                return False
        if any(not isinstance(tab.get(k, 0), int) for k in ("scroll", "font", "zoom")):
            return False
        cursor = tab.get("cursor", [0, 0])
        if not _int_list(cursor) or len(cursor) != 2:
            return False
    return True


def _int_list(values):
    return isinstance(values, list) and all(isinstance(v, int) for v in values)


def _read_session(path):
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
        if not isinstance(data, dict):
            return None
        if data.get("tree") is not None and not _valid_tree(data["tree"]):
            return None
        if not _int_list(data.get("root_sizes", [])):
            return None
        for key in ("active", "geometry"):
            values = data.get(key) or {}
            if not isinstance(values, dict) or not _int_list(list(values.values())):
                return None
        if data.get("active") and "pane" not in data["active"]:
            return None
        for key in ("theme", "folder"):
            if data.get(key) is not None and not isinstance(data[key], str):
                return None
        return data
    except (OSError, ValueError, TypeError, RecursionError):
        return None


def load_session() -> Optional[dict]:
    backup = SESSION_FILE.with_suffix(".bak")
    if SESSION_FILE.exists() or backup.exists():
        return _read_session(SESSION_FILE) or _read_session(backup)
    if SESSION_FILE.parent == state_directory():
        return _read_session(solar_path("sessions", "session.json"))
    return None


def _geometry(window) -> dict:
    return {
        "x": window.x(), "y": window.y(),
        "w": window.width(), "h": window.height(),
        "maximized": window.isMaximized(),
    }


def _active_tab(window) -> Optional[dict]:
    """Активная вкладка: номер панели (в порядке дерева) и номер вкладки."""
    tile = window.tile_manager
    editor = tile.active_editor
    pane = None
    if editor is not None:
        for p in tile._panes:
            if p._host_of(editor) is not None:
                pane = p
                break
    if pane is None:
        pane = tile.get_active_pane()
    if pane is None:
        return None
    return {"pane": tile._panes.index(pane), "tab": pane.tabs.currentIndex()}
