"""Stage precise, reviewable version edits across clean source trees."""

import re
from pathlib import Path

import yaml


class Edits:
    """Validate every substitution before writing and restore originals on failure."""

    def __init__(self):
        self.originals: dict[Path, str | None] = {}
        self.files: dict[Path, str] = {}

    def put(self, path: Path, text: str):
        if path.resolve() != path or (path.exists() and path.stat().st_nlink != 1):
            raise ValueError(f"Refusing linked path {path}")
        original = path.read_text() if path.exists() else None
        if original != text:
            self.originals[path] = original
            self.files[path] = text

    def replace(self, path: Path, old: str, new: str):
        text = path.read_text()
        updated, count = re.subn(rf"(?<![\d.]){re.escape(old)}(?![\d.])", lambda _: new, text)
        if count != 1:
            raise ValueError(f"Expected one occurrence of {old} in {path}")
        self.put(path, updated)

    def yaml(self, path: Path, changes: dict):
        """Replace only named scalar values, preserving layout, comments and quotes."""
        text = path.read_text()
        root = yaml.compose(text, Loader=yaml.SafeLoader)
        patches = []
        for keys, value in changes.items():
            node = root
            for key in keys:
                if isinstance(key, int):
                    node = node.value[key]
                else:
                    (node,) = [v for k, v in node.value if k.value == key]
            if not isinstance(node, yaml.ScalarNode) or node.style not in (None, "'", '"'):
                raise ValueError(f"Expected a simple scalar at {keys} in {path}")
            if node.value != value:
                quote = node.style or ""
                patches.append((node.start_mark.index, node.end_mark.index, quote + value + quote))
        for start, end, value in sorted(patches, reverse=True):
            text = text[:start] + value + text[end:]
        self.put(path, text)

    def apply(self):
        written = []
        try:
            for path, text in self.files.items():
                current = path.read_text() if path.exists() else None
                if current != self.originals[path]:
                    raise ValueError(f"Input changed during preparation: {path}")
                written.append(path)
                path.write_text(text)
        except (OSError, ValueError):
            for path in reversed(written):
                if self.originals[path] is None:
                    path.unlink(missing_ok=True)
                else:
                    path.write_text(self.originals[path])
            raise
