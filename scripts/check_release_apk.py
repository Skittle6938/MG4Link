"""Checks on the shrunk (R8) car release APK, the one the car runs.

- Every activity, service, receiver and provider the manifest declares is still in the dex:
  Android starts them by name, so R8 removing or renaming one only shows on the car.
- Size against the latest published release: a jump of more than SIZE_LIMIT is flagged
  (a warning in the run, not a failure).

Usage: python3 scripts/check_release_apk.py APK --build-tools DIR [--repo OWNER/NAME]
"""
import argparse
import json
import os
import re
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

SIZE_LIMIT = 0.05


def tool(tools: Path, name: str) -> str:
    for candidate in (name, name + ".exe", name + ".bat"):
        if (tools / candidate).is_file():
            return str(tools / candidate)
    raise SystemExit(f"{name} not found in {tools}")


def manifest_components(aapt: str, apk: str) -> list[str]:
    tree = subprocess.check_output([aapt, "dump", "xmltree", "--file", "AndroidManifest.xml", apk], encoding="utf-8")
    package = re.search(r'A: package="([^"]+)"', tree).group(1)
    names, element = [], None
    for line in tree.splitlines():
        found = re.match(r"\s*E: (\S+)", line)
        if found:
            element = found.group(1)
            continue
        found = re.match(r'\s*A: http://schemas.android.com/apk/res/android:name\(0x[0-9a-f]+\)="([^"]+)"', line)
        if found and element in ("activity", "service", "receiver", "provider", "application"):
            name = found.group(1)
            names.append(package + name if name.startswith(".") else name)
            element = None
    return names


def dex_classes(dexdump: str, apk: str) -> set[str]:
    classes = set()
    with tempfile.TemporaryDirectory() as work, zipfile.ZipFile(apk) as archive:
        for entry in archive.namelist():
            if not re.fullmatch(r"classes\d*\.dex", entry):
                continue
            dex = archive.extract(entry, work)
            out = subprocess.run([dexdump, dex], capture_output=True, encoding="utf-8", errors="replace").stdout
            classes |= {m.replace("/", ".") for m in re.findall(r"Class descriptor\s*: 'L([^;]+);'", out)}
    return classes


def latest_release_size(repo: str, tag_prefix: str | None = None) -> tuple[str, int] | None:
    if not tag_prefix:
        try:
            out = subprocess.check_output(["gh", "release", "view", "-R", repo, "--json", "tagName,assets"], encoding="utf-8")
        except (OSError, subprocess.CalledProcessError):
            return None
        release = json.loads(out)
        sizes = [a["size"] for a in release["assets"] if a["name"].endswith(".apk")]
        return (release["tagName"], sizes[0]) if sizes else None
    try:
        out = subprocess.check_output(
            ["gh", "api", "--paginate", "--slurp", f"repos/{repo}/releases?per_page=100"],
            encoding="utf-8",
        )
    except (OSError, subprocess.CalledProcessError):
        return None
    for page in json.loads(out):
        for release in page:
            if release.get("draft"):
                continue
            tag = release.get("tag_name", "")
            if not tag.startswith(tag_prefix):
                continue
            sizes = [a["size"] for a in release.get("assets", []) if a.get("name", "").endswith(".apk")]
            if sizes:
                return (tag, sizes[0])
    return None


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk")
    parser.add_argument("--build-tools", type=Path, required=True)
    parser.add_argument("--repo", default=os.environ.get("GITHUB_REPOSITORY", "Skittle6938/MG4Link"))
    parser.add_argument("--tag-prefix", default=None,
                        help="Compare size against the latest release matching this tag prefix")
    args = parser.parse_args()
    aapt, dexdump = tool(args.build_tools, "aapt2"), tool(args.build_tools, "dexdump")
    summary = []

    # Framework classes (androidx entries from libraries are in the dex too) are not ours to check.
    components = manifest_components(aapt, args.apk)
    classes = dex_classes(dexdump, args.apk)
    missing = [c for c in components if not c.startswith("android.") and c not in classes]
    summary.append(f"Manifest components found in the shrunk dex: {len(components) - len(missing)}/{len(components)}")
    for name in missing:
        print(f"::error::{name} is declared in the manifest but R8 left it out of the APK")

    size = Path(args.apk).stat().st_size
    line = f"Release APK: {size / 1e6:.2f} MB"
    previous = latest_release_size(args.repo, tag_prefix=args.tag_prefix)
    if previous:
        tag, before = previous
        change = (size - before) / before
        line += f" ({change:+.1%} against {tag}, {before / 1e6:.2f} MB)"
        if change > SIZE_LIMIT:
            print(f"::warning::The release APK grew {change:.1%} against {tag}")
    summary.append(line)

    print("\n".join(summary))
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as out:
            out.write("## Release APK checks\n\n" + "\n".join(f"- {s}" for s in summary) + "\n")
    return 1 if missing else 0


if __name__ == "__main__":
    sys.exit(main())
