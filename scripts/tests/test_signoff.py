import subprocess
import sys
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import signoff  # noqa: E402

REPO = Path(__file__).resolve().parents[2]


def names(changed):
    return [c["name"] for c in signoff.needed(signoff.load_config(REPO), changed)]


ALWAYS = ["scripts", "server package"]
RUST = ["Rust server", "mods with the Rust server"]
EVERYTHING = [*ALWAYS, "server", *RUST, "sync library", "old mods", "mod"]


@pytest.mark.parametrize("changed, expected", [
    (["README.md", "docs/deploy.md", "changes/a-bug.md"], ALWAYS),
    (["server/sync_server.py"], [*ALWAYS, "server", "Rust server", "sync library", "old mods"]),
    (["server-rs/src/gc.rs"], [*ALWAYS, *RUST]),
    (["mod/shared-world/src/main/java/X.java"], [*ALWAYS, "mod"]),
    (["mod/shared-world-core/src/main/java/X.java"], [*ALWAYS, "sync library", "mod"]),
    (["mod/gradle.properties"], [*ALWAYS, "sync library", "mod"]),
    (["README.md", "scripts/signoff.py"], EVERYTHING),
    ([".github/checks.toml"], EVERYTHING),
    (["something-new/file.txt"], EVERYTHING),
])
def test_what_each_change_needs(changed, expected):
    assert names(changed) == expected


@pytest.mark.parametrize("remote", [
    "https://github.com/me/thing.git", "git@github.com:me/thing.git",
    "http://local_proxy@127.0.0.1:1234/git/me/thing", "https://github.com/me/thing/"])
def test_repository_from_any_address(remote):
    assert signoff.repository(remote) == "me/thing"


def test_a_long_description_still_fits():
    assert len(signoff.describe(["check"] * 99, True)) == signoff.MAX_DESCRIPTION


@pytest.fixture
def repo(tmp_path, monkeypatch):
    """A pushed feature branch, whose one check passes while ok.txt exists."""
    origin, work = tmp_path / "me/thing.git", tmp_path / "work"
    git(tmp_path, "init", "-q", "--bare", str(origin))
    git(tmp_path, "init", "-q", "-b", "main", str(work))
    git(work, "config", "user.name", "Test")
    git(work, "config", "user.email", "test@example.com")
    git(work, "config", "commit.gpgsign", "false")
    git(work, "remote", "add", "origin", str(origin))
    (work / ".github").mkdir()
    (work / ".github/checks.toml").write_text(
        '[[check]]\nname = "ok"\nrun = ["{python} check.py"]\n')
    (work / "check.py").write_text("open('ok.txt')\n")
    (work / "ok.txt").write_text("")
    commit(work)
    git(work, "push", "-q", "origin", "main")
    git(work, "switch", "-q", "-c", "feature")
    (work / "new.txt").write_text("")
    commit(work)
    git(work, "push", "-q", "origin", "feature")
    posted = []
    monkeypatch.setattr(signoff, "post", lambda root, config, sha, text: posted.append(sha))
    return work, posted


def git(folder, *args):
    subprocess.run(["git", *args], cwd=folder, check=True)


def commit(folder):
    git(folder, "add", "-A")
    git(folder, "commit", "-q", "-m", "A change")


def test_signs_off_the_pushed_commit(repo):
    work, posted = repo
    assert signoff.main([], work) == 0
    assert posted == [signoff.git(work, "rev-parse", "HEAD")]


def test_no_sign_off_when_a_check_fails(repo):
    work, posted = repo
    (work / "ok.txt").unlink()
    commit(work)
    git(work, "push", "-q", "origin", "feature")
    assert signoff.main([], work) == 1
    assert posted == []


def test_no_sign_off_unless_everything_is_committed_and_pushed(repo, capsys):
    work, posted = repo
    (work / "new.txt").write_text("edited")
    assert signoff.main([], work) == 1
    assert "commit or remove" in capsys.readouterr().err
    commit(work)
    assert signoff.main([], work) == 1
    assert "push this commit" in capsys.readouterr().err
    assert posted == []


def test_no_sign_off_without_the_latest_base(repo, capsys):
    work, posted = repo
    git(work, "switch", "-q", "main")
    (work / "theirs.txt").write_text("")
    commit(work)
    git(work, "push", "-q", "origin", "main")
    git(work, "switch", "-q", "feature")
    assert signoff.main([], work) == 1
    assert "merge origin/main" in capsys.readouterr().err
    assert posted == []


def test_no_sign_off_if_a_check_changes_the_files(repo):
    work, posted = repo
    (work / "check.py").write_text("open('new.txt', 'w').write('x')\n")
    commit(work)
    git(work, "push", "-q", "origin", "feature")
    assert signoff.main([], work) == 1
    assert posted == []


def test_a_refused_status_gives_a_line_for_the_pull_request(repo, monkeypatch, capsys):
    work, _ = repo
    monkeypatch.undo()
    real = subprocess.run

    def refuse(args, **options):
        if args[0] == "gh":
            return subprocess.CompletedProcess(args, 1, "", "not permitted")
        return real(args, **options)

    monkeypatch.setattr(signoff.subprocess, "run", refuse)
    assert signoff.main([], work) == 0
    out = capsys.readouterr().out
    assert "no status was posted: not permitted" in out
    assert f"Signed off {signoff.git(work, 'rev-parse', 'HEAD')}: " in out


def test_running_some_checks_or_asking_not_to_never_signs_off(repo):
    work, posted = repo
    assert signoff.main(["ok"], work) == 0
    assert signoff.main(["--no-post"], work) == 0
    assert signoff.main(["missing"], work) == 1
    assert posted == []
