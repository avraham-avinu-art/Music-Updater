"""Catch inline Hebrew UI copy without treating catalog language rules as labels."""
from pathlib import Path
import re
import sys

# Skip comments and character literals. Language data in parsers, search,
# credits and calendars is deliberately outside the presentation layer.
TOKEN = re.compile(r"""//[^\n]*|/\*.*?\*/|'(?:\\.|[^'\\\n])'|"(?:\\.|[^"\\\n])*" """, re.S | re.X)
HEBREW = re.compile("[א-ת]")
UI_FILE = re.compile(r"(?:Ui|Activity|Fragment|View|Dialogs?|Service|Player|Adapter|Screen)\.java$")
DISPLAY = re.compile(
    r"(?:\b(?:setText|setTitle|setMessage|setHint|setContentDescription|setContentTitle|"
    r"setContentText|setError|setSubtitle|setSummary|UserMessage\.(?:Input|Io))\s*\("
    r"|Toast\.makeText\([^,]+,)\s*$"
)


def violations(path):
    source = path.read_text(encoding="utf-8")
    screen = UI_FILE.search(path.name) or path.name in {"App.java", "SyncSession.java", "QuotaPreviewSource.java"}
    for token in TOKEN.finditer(source):
        literal = token[0]
        if not literal.startswith('"') or not HEBREW.search(literal):
            continue
        if screen or DISPLAY.search(source[max(0, token.start()-160):token.start()]):
            yield f"{path}:{source.count(chr(10), 0, token.start()) + 1}: move UI text to res/values/strings.xml"


if __name__ == "__main__":
    errors = [message for root in sys.argv[1:] for path in sorted(Path(root).rglob("*.java")) for message in violations(path)]
    if errors:
        sys.exit("\n".join(errors))
