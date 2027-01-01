#!/usr/bin/env python3
"""Run this repository's checks here, then sign off the commit on GitHub.

    python scripts/signoff.py              run what the changes need, and sign off
    python scripts/signoff.py --all        run every check, and sign off
    python scripts/signoff.py --no-post    run the checks only
    python scripts/signoff.py server mod   run only these checks, without signing off

A sign-off is a commit status, which uses no GitHub Actions minutes. It is
posted only if every check passed on exactly the commit that was pushed. Where
posting isn't allowed, as in Claude's cloud sessions, it prints a line to put in
the pull request instead.

Nothing here is specific to this repository. What to run is listed in
.github/checks.toml, and docs/signoff.md explains how to use this elsewhere.
Needs Python 3.11+, git, and the GitHub CLI (gh) signed in.
"""
from __future__ import annotations

import argparse
import fnmatch
import os
import platform
import shlex
import subprocess
import sys
import time
import tomllib
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
CONFIG = ".github/checks.toml"
MAX_DESCRIPTION = 140  # GitHub's limit


class SignoffError(Exception):
    pass


def git(root: Path, *args: str) -> str:
    done = subprocess.run(["git", *args], cwd=root, capture_output=True,
                          text=True, encoding="utf-8")
    if done.returncode:
        raise SignoffError(f"git {args[0]} failed: {done.stderr.strip()}")
    return done.stdout.strip()


def load_config(root: Path) -> dict:
    config = tomllib.loads((root / CONFIG).read_text(encoding="utf-8"))
    names = [check["name"] for check in config.get("check", [])]
    if not names or len(names) != len(set(names)):
        raise SignoffError(f"{CONFIG} needs at least one check, each with its own name")
    return config


def matches(file: str, patterns: list[str]) -> bool:
    """A * also matches slashes, so server/* is everything under server/."""
    return any(fnmatch.fnmatchcase(file, pattern) for pattern in patterns)


def needed(config: dict, changed: list[str]) -> list[dict]:
    """The checks for these files. A file nobody has listed needs them all."""
    checks = config["check"]
    for file in changed:
        listed = matches(file, config.get("ignore", [])) or any(
            matches(file, check.get("paths", [])) for check in checks)
        if not listed:
            print(f"Running every check, because {file} isn't listed in {CONFIG}")
            return checks
    return [check for check in checks if "paths" not in check
            or any(matches(file, check["paths"]) for file in changed)]


def changed_files(root: Path, base: str) -> list[str]:
    # Without rename detection, a moved file counts in both places.
    out = git(root, "diff", "--name-only", "--no-renames", "-z", f"{base}...HEAD")
    return [file for file in out.split("\0") if file]


def check_ready(root: Path, base: str) -> str:
    """The commit to sign off, if what's in this folder is exactly that."""
    if git(root, "status", "--porcelain"):
        raise SignoffError("commit or remove your changes first, so that what "
                           "is tested is what is signed off")
    head = git(root, "rev-parse", "HEAD")
    if not git(root, "branch", "--remotes", "--contains", head):
        raise SignoffError("push this commit first. GitHub can't record a "
                           "sign-off for a commit it doesn't have")
    if git(root, "merge-base", base, head) != git(root, "rev-parse", base):
        raise SignoffError(f"merge {base} into this branch first, so that the "
                           "two are tested together")
    return head


def prepare_python(root: Path, config: dict) -> str:
    """The Python to run checks with: the repository's own, if it lists one."""
    wanted = config.get("python")
    if not wanted:
        return sys.executable
    venv = root / wanted["venv"]
    python = venv / ("Scripts/python.exe" if os.name == "nt" else "bin/python")
    if not python.exists():
        subprocess.run([sys.executable, "-m", "venv", str(venv)], check=True)
    subprocess.run([str(python), "-m", "pip", "install", "-q",
                    "--disable-pip-version-check", "-r",
                    str(root / wanted["requirements"])], check=True)
    return str(python)


def run_check(root: Path, check: dict, python: str) -> bool:
    print(f"\n=== {check['name']}", flush=True)
    start = time.monotonic()
    ok = True
    for command in check["run"]:
        args = [python if arg == "{python}" else arg for arg in shlex.split(command)]
        print("$ " + command, flush=True)
        if subprocess.run(args, cwd=root / check.get("folder", ".")).returncode:
            ok = False
            break
    print(f"=== {check['name']} {'passed' if ok else 'FAILED'} "
          f"in {time.monotonic() - start:.0f} s", flush=True)
    return ok


def describe(ran: list[str], everything: bool) -> str:
    where = f"{platform.system()}, Python {platform.python_version()}"
    text = f"{'All checks' if everything else 'Needed checks'} passed on {where}: {', '.join(ran)}"
    return text if len(text) <= MAX_DESCRIPTION else text[:MAX_DESCRIPTION - 3] + "..."


def repository(remote: str) -> str:
    """owner/name from any form of remote address."""
    parts = remote.removesuffix("/").removesuffix(".git").replace(":", "/").split("/")
    return "/".join(parts[-2:])


def post(root: Path, config: dict, commit: str, description: str) -> None:
    repo = repository(git(root, "remote", "get-url", "origin"))
    context = config.get("context", "signoff")
    line = f"Signed off {commit}: {description}"
    try:
        done = subprocess.run(
            ["gh", "api", f"repos/{repo}/statuses/{commit}", "-f", "state=success",
             "-f", f"context={context}", "-f", f"description={description}"],
            capture_output=True, text=True, encoding="utf-8")
    except FileNotFoundError:
        refused = "the GitHub CLI isn't installed: https://cli.github.com"
    else:
        refused = (done.stderr or done.stdout).strip() if done.returncode else ""
    if refused:
        print(f"\nThe checks passed, but no status was posted: {refused}\n"
              f"Put this line in the pull request instead:\n\n{line}")
    else:
        print(f"\n{line}")


def main(argv: list[str] | None = None, root: Path = ROOT) -> int:
    parser = argparse.ArgumentParser(
        description="Run the checks and sign off the commit on GitHub")
    parser.add_argument("only", nargs="*", metavar="CHECK",
                        help="run only these, without signing off")
    parser.add_argument("--all", action="store_true", help="run every check")
    parser.add_argument("--no-post", action="store_true", help="don't sign off")
    args = parser.parse_args(argv)
    try:
        config = load_config(root)
        checks = config["check"]
        base = f"origin/{config.get('base', 'main')}"
        commit = None
        if args.only:
            unknown = set(args.only) - {check["name"] for check in checks}
            if unknown:
                raise SignoffError(f"no such check: {', '.join(sorted(unknown))}")
            checks = [check for check in checks if check["name"] in args.only]
        else:
            if not args.no_post:
                git(root, "fetch", "--quiet", "origin")
                commit = check_ready(root, base)
            if not args.all:
                checks = needed(config, changed_files(root, base))
        names = [check["name"] for check in checks]
        print("Checks to run: " + (", ".join(names) or "none"))
        python = prepare_python(root, config)
        failed = [check["name"] for check in checks if not run_check(root, check, python)]
        if failed:
            raise SignoffError(f"failed: {', '.join(failed)}")
        if commit:
            if git(root, "rev-parse", "HEAD") != commit or git(root, "status", "--porcelain"):
                raise SignoffError("the files changed while the checks ran, so "
                                   "this isn't signed off")
            post(root, config, commit,
                 describe(names, len(names) == len(config["check"])))
        return 0
    except (SignoffError, subprocess.CalledProcessError) as error:
        print(f"\nNot signed off: {error}" if not (args.no_post or args.only)
              else f"\n{error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
