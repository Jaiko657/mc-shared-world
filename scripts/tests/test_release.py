"""Tests for scripts/release.py, run against a copy of the real repo files."""
from __future__ import annotations

import datetime
import json
import shutil
import sys
import zipfile
from pathlib import Path

import pytest

REPO = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO / "scripts"))

import release  # noqa: E402

DAY = datetime.date(2030, 1, 2)
NEW = "99.0.0"
SUMMARY = "Faster saves."


@pytest.fixture
def repo(tmp_path):
    for rel in ("mod/gradle.properties", "mod/targets.json",
                "server/sync_server.py", "deploy/mods/updates.json",
                "CHANGELOG.md"):
        (tmp_path / rel).parent.mkdir(parents=True, exist_ok=True)
        shutil.copy(REPO / rel, tmp_path / rel)
    write_change(tmp_path, "a-bug", "### Fixed\n\n- A bug.\n")
    return tmp_path


def write_change(root, name, text):
    (root / "changes").mkdir(exist_ok=True)
    release.write(root, f"changes/{name}.md", text)


def snapshot(root):
    return {p: p.read_bytes() for p in root.rglob("*") if p.is_file()}


def test_the_repos_own_pending_changes_are_well_formed():
    release.pending(REPO)


def test_bump_puts_every_file_on_the_new_version(repo):
    before = json.loads(release.read(repo, "deploy/mods/updates.json"))
    release.bump(repo, NEW, "Faster saves\nfor everyone.", DAY)
    assert release.check(repo) == NEW
    updates = json.loads(release.read(repo, "deploy/mods/updates.json"))
    for target in release.load_targets(repo):
        minecraft = target["minecraft"]
        assert updates["promos"][f"{minecraft}-recommended"] == NEW
        assert updates[minecraft][NEW] == "Faster saves for everyone."
        older = before.get(minecraft, {})
        assert older.items() <= updates[minecraft].items()


def test_a_minecraft_version_can_be_added_between_releases(repo):
    release.bump(repo, NEW, SUMMARY, DAY)
    targets = release.load_targets(repo)
    targets.append({"minecraft": "9.9", "loader": "fabric", "module": "x"})
    release.write(repo, "mod/targets.json", json.dumps(targets))
    assert release.check(repo) == NEW


def test_bump_moves_changes_above_the_last_release(repo):
    older = release.read(repo, "CHANGELOG.md")
    release.write(repo, "changes/README.md", "# How this works\n")
    release.bump(repo, NEW, SUMMARY, DAY)
    assert (f"## v{NEW} — 2030-01-02\n\n{SUMMARY}\n\n### Fixed\n\n- A bug.\n\n---\n\n## v"
            in release.read(repo, "CHANGELOG.md"))
    assert len(release.read(repo, "CHANGELOG.md")) > len(older)
    assert [p.name for p in (repo / "changes").iterdir()] == ["README.md"]


def test_changes_from_several_files_share_headings(repo):
    write_change(repo, "b", "### Added\n\n- New.\n\n### Fixed\n\n- Another.\n")
    assert release.pending(repo) == (
        "### Added\n\n- New.\n\n### Fixed\n\n- A bug.\n- Another.")


@pytest.mark.parametrize("text", [
    "- No heading.\n", "### Fxied\n\n- Typo.\n", "### Fixed\n", ""])
def test_malformed_changes_are_refused_by_name(repo, text):
    write_change(repo, "bad", text)
    with pytest.raises(release.ReleaseError, match="changes/bad.md"):
        release.pending(repo)


@pytest.mark.parametrize("version", ["1.0.0", "v99.0.0", "99.0", "99.0.0; ls", ""])
def test_bad_versions_are_refused_without_touching_files(repo, version):
    before = snapshot(repo)
    with pytest.raises(release.ReleaseError):
        release.bump(repo, version, SUMMARY, DAY)
    assert snapshot(repo) == before


def test_a_release_needs_changes_and_a_summary(repo):
    before = snapshot(repo)
    with pytest.raises(release.ReleaseError, match="summary"):
        release.bump(repo, NEW, " ", DAY)
    assert snapshot(repo) == before
    (repo / "changes/a-bug.md").unlink()
    with pytest.raises(release.ReleaseError, match="nothing to release"):
        release.bump(repo, NEW, SUMMARY, DAY)


def test_check_names_the_files_that_disagree(repo):
    release.bump(repo, NEW, SUMMARY, DAY)
    gradle = release.read(repo, "mod/gradle.properties")
    release.write(repo, "mod/gradle.properties", gradle.replace(NEW, "98.0.0"))
    with pytest.raises(release.ReleaseError, match="gradle.properties: 98.0.0"):
        release.check(repo)


def test_notes_hold_only_this_versions_changes(repo):
    release.bump(repo, NEW, SUMMARY, DAY)
    notes = release.notes(repo, NEW)
    assert "- A bug." in notes
    assert "## v" not in notes
    assert not notes.rstrip().endswith("---")
    for target in release.load_targets(repo):
        assert (f"sharedworld-{NEW}-{target['loader']}-{target['minecraft']}.jar"
                in notes)


def test_planned_sections_are_not_mistaken_for_releases(repo):
    text = release.read(repo, "CHANGELOG.md")
    release.write(repo, "CHANGELOG.md", text + f"\n## v{NEW} — Planned (later)\n\nIdeas.\n")
    assert release.section(repo, NEW) is None


def test_the_mod_looks_for_updates_where_releases_put_them():
    """Installed mods can't be told a new address, so this must stay in step."""
    latest = "https://github.com/Jaiko657/mc-shared-world/releases/latest"
    for name in ("mods.toml", "neoforge.mods.toml"):
        text = release.read(REPO, f"mod/shared-world/src/main/resources/META-INF/{name}")
        assert f'updateJSONURL="{latest}/download/updates.json"' in text
    workflow = release.read(REPO, ".github/workflows/release.yml")
    create = workflow.split("gh release create", 1)[1]
    assert "deploy/mods/updates.json" in create
    assert json.loads(release.read(REPO, "deploy/mods/updates.json"))["homepage"] == latest


def test_server_package_holds_what_the_server_needs(tmp_path):
    out = release.package_server(REPO, tmp_path)
    prefix = out.stem + "/"
    names = {n.removeprefix(prefix) for n in zipfile.ZipFile(out).namelist()}
    assert {"sync_server.py", "perf.py", "tuning.py", "requirements.txt",
            "templates/base.html", "static/htmx.min.js"} <= names
    assert not any("tests" in n or "dev-data" in n for n in names)
