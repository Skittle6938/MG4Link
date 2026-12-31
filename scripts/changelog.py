"""Keeps a product CHANGELOG.md in step with published versions (bundled in the APK).

    python3 scripts/changelog.py [--file CHANGELOG.md] [--product MG4Link] VERSION NOTES_FILE

Adds "# <PRODUCT> VERSION" and the notes at the top of the changelog. When that section is
already there (an official release whose notes were written and validated beforehand), it is
kept as it is and copied into NOTES_FILE, so the release page shows the same text.
"""
import argparse
import re
from pathlib import Path

DEFAULT_CHANGELOG = Path("CHANGELOG.md")
DEFAULT_PRODUCT = "MG4Link"


def section(text: str, version: str, product: str = DEFAULT_PRODUCT) -> str | None:
    header = re.escape(product)
    match = re.search(
        rf"^# {header} {re.escape(version)}[ \t]*\n(.*?)(?=^# {header} |\Z)",
        text,
        re.M | re.S,
    )
    return match.group(1).strip() if match else None


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--file", type=Path, default=DEFAULT_CHANGELOG,
                        help="Path to the changelog Markdown file")
    parser.add_argument("--product", default=DEFAULT_PRODUCT,
                        help="Heading product prefix (e.g. MG4Link or MG4Play)")
    parser.add_argument("version")
    parser.add_argument("notes_file", type=Path)
    args = parser.parse_args()

    changelog: Path = args.file
    product: str = args.product
    version: str = args.version
    notes_file: Path = args.notes_file

    text = changelog.read_text(encoding="utf-8")
    existing = section(text, version, product=product)
    if existing is not None:
        if not existing:
            raise SystemExit(f"The {changelog} section of {product} {version} is empty")
        notes_file.write_text(existing + "\n", encoding="utf-8")
        print(f"{changelog} already has {product} {version}: its notes are used")
        return
    notes = notes_file.read_text(encoding="utf-8").strip()
    if not notes:
        raise SystemExit("Release notes are required")
    changelog.write_text(
        f"# {product} {version}\n\n{notes}\n\n{text}",
        encoding="utf-8",
        newline="\n",
    )
    print(f"{changelog}: {product} {version} added")


if __name__ == "__main__":
    main()

