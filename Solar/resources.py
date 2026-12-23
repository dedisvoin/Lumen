"""Пути к данным редактора (темы, иконки, tasks.json, сессии).

Модуль лежит в editor/, поэтому его каталог — каталог данных в любом
окружении: в исходниках (editor/), в standalone-сборке (dist/editor/)
и в onefile (распакованный temp). __file__ нормализуем через resolve():
в скомпилированном приложении путь может быть неабсолютным.
"""

from pathlib import Path

_BASE = Path(__file__).resolve().parent


def solar_path(*parts: str) -> Path:
    """Путь к данным редактора: <Solar>/<parts...>."""
    return _BASE.joinpath(*parts)


def state_directory() -> Path:
    """Stable user storage, independent of the Python launcher name."""
    from PyQt6.QtCore import QStandardPaths
    import hashlib
    import sys
    root = QStandardPaths.writableLocation(QStandardPaths.StandardLocation.GenericDataLocation)
    base = Path(root) if root else Path.home() / ".local" / "share"
    install = Path(sys.executable).parent if getattr(sys, "frozen", False) else _BASE
    key = hashlib.sha256(str(install).encode()).hexdigest()[:16]
    return base / "SolarIDE" / key


# Алиасы для совместимости после переименования
editor_path = solar_path
solar_path = solar_path
solar_path = solar_path
solar_path = solar_path
