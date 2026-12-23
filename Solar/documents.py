"""Shared file identity, conflict checks and all-or-nothing writes for Solar."""
import hashlib
import os

from PyQt6.QtCore import QIODevice, QSaveFile
from PyQt6.QtWidgets import QApplication

from Solar import themed_dialogs


class DiskConflict(OSError):
    pass


def path_key(path):
    return os.path.normcase(os.path.realpath(os.path.abspath(path)))


def fingerprint(stream, data):
    st = os.fstat(stream.fileno())
    return f"{st.st_dev}:{st.st_ino}:{hashlib.sha256(data).hexdigest()}"


def read_snapshot(path):
    with open(path, 'rb') as stream:
        data = stream.read()
        return data, fingerprint(stream, data)


def snapshot_id(path):
    try:
        return read_snapshot(path)[1]
    except FileNotFoundError:
        return None


def atomic_write(path, data, expected):
    """Reject concurrent changes just before commit. Never truncate in place."""
    target = os.path.realpath(path)
    output = QSaveFile(target)
    output.setDirectWriteFallback(False)
    if not output.open(QIODevice.OpenModeFlag.WriteOnly):
        raise OSError(output.errorString())
    try:
        if output.write(data) != len(data):
            raise OSError(output.errorString())
        if snapshot_id(target) != expected:
            raise DiskConflict(f"File changed on disk: {path}")
        if not output.commit():
            raise OSError(output.errorString())
    finally:
        if output.isOpen():
            output.cancelWriting()


def windows():
    for window in QApplication.topLevelWidgets():
        if getattr(window, 'tile_manager', None) and not getattr(window, '_closed', False):
            yield window


def open_editors():
    for window in windows():
        for pane in window.tile_manager.panes():
            yield from pane.get_all_editors()


def owner_of(path, exclude=None):
    key = path_key(path)
    for editor in open_editors():
        if editor is not exclude and editor.file_path and path_key(editor.file_path) == key:
            return editor
    return None


def confirm_close(parent, editors):
    """Do not close anything until every modified document is accounted for."""
    buttons = themed_dialogs.StandardButton
    for editor in editors:
        if not editor.isModified():
            continue
        reply = themed_dialogs.question(
            parent, 'Save Changes', f"Save changes to '{editor.file_path or 'Untitled'}'?",
            buttons.Yes | buttons.No | buttons.Cancel, buttons.Cancel,
            parent.theme_manager, parent.current_theme)
        if reply == buttons.No:
            continue
        if reply != buttons.Yes:
            return False
        path = None
        if not editor.file_path:
            path = themed_dialogs.save_file_name(
                parent, 'Save As', '', parent.theme_manager, parent.current_theme)
            if not path:
                return False
        if not editor.save_file(path):
            return False
        if path:
            editor.window()._update_tab_title(editor)
    return True
