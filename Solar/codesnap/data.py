"""
CodeSnap data structures
"""
from dataclasses import dataclass
from typing import Optional, List, Dict


@dataclass
class CodeSnapData:
    text: str
    file_path: Optional[str] = None
    language_id: Optional[str] = None
    line_from: int = 0
    line_to: int = 0
    start_col: int = 0
    end_col: int = 0
    styles: Optional[List[int]] = None
    # style_id -> {fg: "#rrggbb", bold: bool, italic: bool}
    style_meta: Optional[Dict[int, Dict]] = None
    font_family: Optional[str] = None
    font_size: Optional[int] = None
    lexer_name: Optional[str] = None
    start_pos: int = -1
    tab_width: int = 4
    line_numbers: Optional[List[int]] = None

    @classmethod
    def from_editor(cls, ed):
        """Scintilla индексирует байты UTF-8. Сохраняем один стиль на символ."""
        send = ed.SendScintilla
        ranges = sorted((send(ed.SCI_GETSELECTIONNSTART, i),
                         send(ed.SCI_GETSELECTIONNEND, i))
                        for i in range(send(ed.SCI_GETSELECTIONS)))
        ranges = [(a, b) for a, b in ranges if b > a]
        if not ranges:
            return None
        if len(ranges) > 1200 or sum(b - a for a, b in ranges) > 500_000:
            raise ValueError("Для снимка выделите фрагмент поменьше")

        start, end = ranges[0][0], ranges[-1][1]
        if ed.lexer() and send(ed.SCI_GETENDSTYLED) < end:
            send(ed.SCI_COLOURISE, send(ed.SCI_GETENDSTYLED), end)
        parts, styles, numbers = [], [], []
        for a, b in ranges:
            text = ed.text(a, b)
            if parts:
                # Разделитель между диапазонами добавит join в конце.
                styles.append(0)
            if text.count("\n") > 1200 or any(len(row) > 10000 for row in text.split("\n")):
                raise ValueError("Для снимка выделите фрагмент поменьше")
            pos = a
            for i, ch in enumerate(text):
                if ch != "\r" or not text.startswith("\r\n", i):
                    styles.append(send(ed.SCI_GETSTYLEAT, pos) & 255)
                pos += len(ch.encode("utf-8"))
            text = text.replace("\r\n", "\n").replace("\r", "\n")
            if text.endswith("\n"):
                text = text[:-1]
                styles.pop()
            parts.append(text)
            line = send(ed.SCI_LINEFROMPOSITION, a) + 1
            numbers.extend(range(line, line + text.count("\n") + 1))

        meta = {}
        for style in set(styles):
            rgb = send(ed.SCI_STYLEGETFORE, style)
            meta[style] = {
                "fg": f"#{rgb & 255:02x}{rgb >> 8 & 255:02x}{rgb >> 16 & 255:02x}",
                "bold": bool(send(ed.SCI_STYLEGETBOLD, style)),
                "italic": bool(send(ed.SCI_STYLEGETITALIC, style)),
            }
        font = ed.lexer().font(0) if ed.lexer() else ed.font()
        return cls(text="\n".join(parts), file_path=ed.file_path,
                   language_id=ed.language_id, start_pos=start,
                   line_from=numbers[0] - 1, line_to=numbers[-1] - 1,
                   start_col=ed.lineIndexFromPosition(start)[1],
                   end_col=ed.lineIndexFromPosition(end)[1],
                   styles=styles, style_meta=meta, line_numbers=numbers,
                   tab_width=ed.tabWidth(), font_family=font.family(),
                   font_size=font.pointSize())
