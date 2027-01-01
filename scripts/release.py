#!/usr/bin/env python3
"""Release helper for the Shared World mod + server.

The mod and the server share one version number. It is written in several
files, and this script is what keeps them in step:

    mod/gradle.properties       mod_version
    server/sync_server.py       SERVER_VERSION
    deploy/mods/updates.json    promos + changelog, per Minecraft version
    CHANGELOG.md                a new "## vX.Y.Z — date" section

Commands:
    check                 fail if the files disagree about the version
    pending               print the changes waiting in changes/
    bump X.Y.Z SUMMARY    stamp a new version and move changes/ into it
    notes X.Y.Z           print that version's changelog section
    package-server DIR    write sharedworld-server-X.Y.Z.zip into DIR

Standard library only, so it runs on a bare Python 3.11+.
"""
from __future__ import annotations

import argparse
import datetime
import json
import re
import sys
import textwrap
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent

VERSION_RE = re.compile(r"(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)")
MOD_VERSION_RE = re.compile(r"^mod_version=(.+)$", re.M)
SERVER_VERSION_RE = re.compile(r'^SERVER_VERSION = "(.+)"$', re.M)
RELEASED_RE = re.compile(r"^## v\d+\.\d+\.\d+ — \d{4}-\d{2}-\d{2}[ \t]*$", re.M)

CHANGES_DIR = "changes"
CHANGE_HEADINGS = ("Added", "Changed", "Fixed", "Removed")

# What someone needs to run the server: (path in repo, path in zip).
SERVER_FILES = [
    ("server/sync_server.py", "sync_server.py"),
    ("server/perf.py", "perf.py"),
    ("server/tuning.py", "tuning.py"),
    ("server/requirements.txt", "requirements.txt"),
    ("server/templates", "templates"),
    ("server/static", "static"),
    ("docs/deploy.md", "docs/deploy.md"),
    ("docs/tuning.md", "docs/tuning.md"),
    ("deploy/Caddyfile", "deploy/Caddyfile"),
]


class ReleaseError(Exception):
    pass


def read(root: Path, rel: str) -> str:
    return (root / rel).read_bytes().decode("utf-8")


def write(root: Path, rel: str, text: str) -> None:
    # Bytes, so Windows doesn't rewrite every line ending.
    (root / rel).write_bytes(text.encode("utf-8"))


def parse_version(text: str) -> tuple[int, ...]:
    match = VERSION_RE.fullmatch(text)
    if not match:
        raise ReleaseError(f"'{text}' is not a version like 1.2.0")
    return tuple(int(part) for part in match.groups())


def find_version(root: Path, rel: str, pattern: re.Pattern[str]) -> str:
    match = pattern.search(read(root, rel))
    if not match:
        raise ReleaseError(f"no version found in {rel}")
    return match.group(1).strip()


def load_targets(root: Path) -> list[dict]:
    return json.loads(read(root, "mod/targets.json"))


def versions(root: Path) -> dict[str, str]:
    """Every place the version is written, mapped to what it says."""
    found = {
        "mod/gradle.properties": find_version(
            root, "mod/gradle.properties", MOD_VERSION_RE),
        "server/sync_server.py": find_version(
            root, "server/sync_server.py", SERVER_VERSION_RE),
    }
    promos = json.loads(read(root, "deploy/mods/updates.json"))["promos"]
    for target in load_targets(root):
        key = f"{target['minecraft']}-latest"
        # A Minecraft version that hasn't been in a release yet has no entry.
        if key in promos:
            found[f"deploy/mods/updates.json ({key})"] = promos[key]
    return found


def trim(body: str) -> str:
    """Drop the horizontal rule that separates changelog sections."""
    return re.sub(r"(\A|\n)---\Z", "", body.strip()).strip()


def section(root: Path, version: str) -> str | None:
    """Body of a released version's changelog section, or None.

    Planned sections share the "## vX.Y.Z — ..." heading shape, so only a
    heading that carries a date counts as a release.
    """
    text = read(root, "CHANGELOG.md").replace("\r\n", "\n")
    match = re.search(
        rf"^## v{re.escape(version)} — \d{{4}}-\d{{2}}-\d{{2}}[ \t]*\n(.*?)(?=^## |\Z)",
        text, re.M | re.S)
    if not match:
        return None
    return trim(match.group(1))


def check(root: Path) -> str:
    found = versions(root)
    if len(set(found.values())) != 1:
        lines = "\n".join(f"  {where}: {what}" for where, what in found.items())
        raise ReleaseError(f"version numbers disagree:\n{lines}")
    version = next(iter(found.values()))
    if not section(root, version):
        raise ReleaseError(f"CHANGELOG.md has no released section for v{version}")
    return version


def change_files(root: Path) -> list[Path]:
    return sorted(p for p in (root / CHANGES_DIR).glob("*.md")
                  if p.name != "README.md")


def pending(root: Path) -> str:
    """The files in changes/ merged into one changelog body."""
    merged: dict[str, list[str]] = {heading: [] for heading in CHANGE_HEADINGS}
    for path in change_files(root):
        where = f"{CHANGES_DIR}/{path.name}"
        text = path.read_bytes().decode("utf-8").replace("\r\n", "\n")
        # Splitting on a captured group gives [before, heading, body, ...].
        before, *parts = re.split(r"^#+[ \t]+(.+?)[ \t]*$", text, flags=re.M)
        if before.strip() or not parts:
            raise ReleaseError(f"{where} must start with a heading like '### Fixed'")
        for heading, body in zip(parts[::2], parts[1::2]):
            if heading not in merged:
                raise ReleaseError(
                    f"{where}: unknown heading '{heading}', "
                    f"use one of {', '.join(CHANGE_HEADINGS)}")
            if not body.strip():
                raise ReleaseError(f"{where}: nothing under '{heading}'")
            merged[heading].append(body.strip("\n").rstrip())
    return "\n\n".join(f"### {heading}\n\n" + "\n".join(bodies)
                       for heading, bodies in merged.items() if bodies)


def bump(root: Path, version: str, summary: str, today: datetime.date) -> None:
    """Stamp ``version`` everywhere and move changes/ into the changelog.

    ``summary`` opens the release notes, and is the note that players see in
    game when Forge or NeoForge tells them about the update.
    """
    wanted = parse_version(version)
    summary = " ".join(summary.split())
    if not summary:
        raise ReleaseError("the summary is empty")
    newest = max(parse_version(v) for v in versions(root).values())
    if wanted <= newest:
        raise ReleaseError(
            f"{version} is not newer than {'.'.join(map(str, newest))}")
    body = pending(root)
    if not body:
        raise ReleaseError(f"{CHANGES_DIR}/ is empty, so there is nothing to release")

    # Work everything out before writing, so a failure leaves no half-bump.
    changelog = read(root, "CHANGELOG.md")
    latest = RELEASED_RE.search(changelog)
    if not latest:
        raise ReleaseError("CHANGELOG.md has no released section to go above")
    changelog = (changelog[:latest.start()]
                 + f"## v{version} — {today.isoformat()}\n\n"
                 + f"{textwrap.fill(summary, 78)}\n\n{body}\n\n---\n\n"
                 + changelog[latest.start():])
    gradle = MOD_VERSION_RE.sub(
        f"mod_version={version}", read(root, "mod/gradle.properties"))
    server = SERVER_VERSION_RE.sub(
        f'SERVER_VERSION = "{version}"', read(root, "server/sync_server.py"))
    updates = json.loads(read(root, "deploy/mods/updates.json"))
    for target in load_targets(root):
        minecraft = target["minecraft"]
        updates["promos"][f"{minecraft}-recommended"] = version
        updates["promos"][f"{minecraft}-latest"] = version
        updates.setdefault(minecraft, {})[version] = summary

    write(root, "CHANGELOG.md", changelog)
    write(root, "mod/gradle.properties", gradle)
    write(root, "server/sync_server.py", server)
    write(root, "deploy/mods/updates.json",
          json.dumps(updates, indent=2, ensure_ascii=False) + "\n")
    for path in change_files(root):
        path.unlink()


def notes(root: Path, version: str) -> str:
    body = section(root, version)
    if not body:
        raise ReleaseError(f"CHANGELOG.md has no released section for v{version}")
    rows = "\n".join(
        f"| Minecraft {t['minecraft']} ({t['loader']}) "
        f"| `sharedworld-{version}-{t['loader']}-{t['minecraft']}.jar` |"
        for t in load_targets(root))
    return (
        "## Which file do I need?\n\n"
        "| For | File |\n|---|---|\n"
        f"{rows}\n"
        f"| The sync server | `sharedworld-server-{version}.zip` |\n\n"
        "Everyone sharing a world should play it on the same Minecraft version.\n\n"
        f"## What changed\n\n{body}\n")


def package_server(root: Path, out_dir: Path) -> Path:
    version = find_version(root, "server/sync_server.py", SERVER_VERSION_RE)
    name = f"sharedworld-server-{version}"
    out_dir.mkdir(parents=True, exist_ok=True)
    out = out_dir / f"{name}.zip"
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as archive:
        for source, dest in SERVER_FILES:
            path = root / source
            if path.is_file():
                archive.write(path, f"{name}/{dest}")
                continue
            files = sorted(p for p in path.rglob("*") if p.is_file())
            if not files:
                raise ReleaseError(f"nothing to package at {source}")
            for file in files:
                archive.write(
                    file, f"{name}/{dest}/{file.relative_to(path).as_posix()}")
    return out


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Shared World release helper")
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("check", help="fail if version numbers disagree")
    commands.add_parser("pending", help="print the changes in changes/")
    bump_args = commands.add_parser("bump", help="stamp a new version")
    bump_args.add_argument("version")
    bump_args.add_argument("summary")
    commands.add_parser("notes").add_argument("version")
    commands.add_parser("package-server").add_argument("out_dir", type=Path)
    args = parser.parse_args(argv)

    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8")
    try:
        if args.command == "check":
            print(check(ROOT))
        elif args.command == "bump":
            bump(ROOT, args.version, args.summary, datetime.date.today())
            print(f"now at {args.version}")
        elif args.command == "pending":
            print(pending(ROOT) or "nothing pending")
        elif args.command == "notes":
            print(notes(ROOT, args.version))
        else:
            print(package_server(ROOT, args.out_dir))
    except ReleaseError as error:
        print(f"error: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
