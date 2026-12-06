"""Keeps CHANGELOG.md in step with the published versions (it is bundled in the APK).

    python3 scripts/changelog.py VERSION NOTES_FILE

Adds "# MG4Link VERSION" and the notes at the top of CHANGELOG.md. When that section is
already there (an official release whose notes were written and validated beforehand), it is
kept as it is and copied into NOTES_FILE, so the release page shows the same text.
"""
import re
import sys
from pathlib import Path

CHANGELOG = Path("CHANGELOG.md")


def section(text: str, version: str) -> str | None:
    match = re.search(rf"^# MG4Link {re.escape(version)}[ \t]*\n(.*?)(?=^# MG4Link |\Z)", text, re.M | re.S)
    return match.group(1).strip() if match else None


def main() -> None:
    version, notes_file = sys.argv[1], Path(sys.argv[2])
    text = CHANGELOG.read_text(encoding="utf-8")
    existing = section(text, version)
    if existing is not None:
        if not existing:
            raise SystemExit(f"The CHANGELOG.md section of {version} is empty")
        notes_file.write_text(existing + "\n", encoding="utf-8")
        print(f"CHANGELOG.md already has {version}: its notes are used")
        return
    notes = notes_file.read_text(encoding="utf-8").strip()
    if not notes:
        raise SystemExit("Release notes are required")
    CHANGELOG.write_text(f"# MG4Link {version}\n\n{notes}\n\n{text}", encoding="utf-8", newline="\n")
    print(f"CHANGELOG.md: {version} added")


if __name__ == "__main__":
    main()
