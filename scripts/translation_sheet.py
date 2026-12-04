#!/usr/bin/env python3
"""One sheet with every English text next to its translation, for a translator to review, and back.

    py scripts/translation_sheet.py export cs translations/MG4Link_cs.csv
    py scripts/translation_sheet.py import cs path/to/corrected.csv

Columns: file, key, english, translation. A string array has one row per item ("name[0]").
In the sheet, apostrophes and quotes appear plain; "\\n" marks a line break, and placeholders
such as %1$s or %1$d must stay. Import rewrites only the texts that changed, in place, in the
language's own files (a text the language did not have yet goes into the file of the same name),
then check with scripts/check_localization.py.
"""
import argparse
import csv
import io
import re
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
RES = ROOT / "app/src/main/res"
HEADER = ["file", "key", "english", "translation"]


def shown(raw):
    """The text as the translator reads it: Android's escaped quotes made plain."""
    return raw.replace("\\'", "'").replace('\\"', '"')


def stored(text):
    """The sheet's text back in Android's form: quotes escaped, XML characters as entities."""
    text = text.replace("\\'", "'").replace('\\"', '"')
    text = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    text = text.replace("'", "\\'").replace('"', '\\"')
    if text[:1] in ("@", "?"):
        text = "\\" + text
    return text


def entries(folder):
    """(file, key) -> text for every translatable string and string-array item of [folder]."""
    out = {}
    for path in sorted(folder.glob("*.xml")):
        for node in ET.parse(path).getroot():
            if node.get("translatable") == "false":
                continue
            name = node.get("name")
            if node.tag == "string":
                out[(path.name, name)] = "".join(node.itertext())
            elif node.tag == "string-array":
                for i, item in enumerate(node):
                    out[(path.name, f"{name}[{i}]")] = "".join(item.itertext())
    return out


def by_key(table):
    return {key: text for (_, key), text in table.items()}


def export(locale, target):
    english = entries(RES / "values")
    translated = by_key(entries(RES / f"values-{locale}"))
    target.parent.mkdir(parents=True, exist_ok=True)
    with io.open(target, "w", encoding="utf-8-sig", newline="") as out:
        writer = csv.writer(out, quoting=csv.QUOTE_ALL)
        writer.writerow(HEADER)
        count = 0
        for (file, key), text in english.items():
            if text.startswith("@"):
                continue  # a reference to another text, nothing to translate
            writer.writerow([file, key, shown(text), shown(translated.get(key, ""))])
            count += 1
    print(f"{count} texts -> {target}")


def replace_text(raw, key, value):
    """[raw] with the text of string or array item [key] set to [value]; None when it is not there."""
    match = re.fullmatch(r"(.+)\[(\d+)\]", key)
    if match:
        name, index = match.group(1), int(match.group(2))
        block = re.search(r'<string-array name="%s"[^>]*>(.*?)</string-array>' % re.escape(name), raw, re.S)
        if not block:
            return None
        items = list(re.finditer(r"(<item[^>]*>)(.*?)(</item>)", block.group(1), re.S))
        if index >= len(items):
            return None
        item = items[index]
        start = block.start(1) + item.start(2)
        end = block.start(1) + item.end(2)
        return raw[:start] + value + raw[end:]
    found = re.search(r'(<string name="%s"[^>]*>)(.*?)(</string>)' % re.escape(key), raw, re.S)
    if not found:
        return None
    return raw[:found.start(2)] + value + raw[found.end(2):]


def import_sheet(locale, source):
    folder = RES / f"values-{locale}"
    current = by_key(entries(folder))
    english_keys = {key for (_, key) in entries(RES / "values")}
    changed = added = 0
    with io.open(source, encoding="utf-8-sig", newline="") as sheet:
        rows = list(csv.DictReader(sheet))
    missing = [c for c in HEADER if c not in (rows[0].keys() if rows else [])]
    if missing:
        raise SystemExit(f"columns missing in {source}: {missing}")
    for row in rows:
        key, text = row["key"].strip(), row["translation"]
        if not text.strip() or key not in english_keys:
            continue
        if key in current and shown(current[key]) == text:
            continue
        value = stored(text)
        done = False
        for path in sorted(folder.glob("*.xml")):
            raw = io.open(path, encoding="utf-8", newline="").read()
            new = replace_text(raw, key, value)
            if new is not None:
                io.open(path, "w", encoding="utf-8", newline="").write(new)
                changed += 1
                done = True
                break
        if done:
            continue
        if "[" in key:
            print(f"skipped {key}: the array is not in values-{locale} yet")
            continue
        path = folder / row["file"]
        raw = (io.open(path, encoding="utf-8", newline="").read() if path.exists()
               else '<?xml version="1.0" encoding="utf-8"?>\n<resources>\n</resources>\n')
        nl = "\r\n" if "\r\n" in raw else "\n"
        at = raw.rindex("</resources>")
        line = f'    <string name="{key}">{value}</string>{nl}'
        io.open(path, "w", encoding="utf-8", newline="").write(raw[:at] + line + raw[at:])
        added += 1
    print(f"{changed} texts changed, {added} added in values-{locale}")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("action", choices=["export", "import"])
    parser.add_argument("locale", help="resource folder suffix, such as cs or zh-rCN")
    parser.add_argument("sheet", type=Path)
    args = parser.parse_args()
    if args.action == "export":
        export(args.locale, args.sheet)
    else:
        import_sheet(args.locale, args.sheet)


if __name__ == "__main__":
    main()
