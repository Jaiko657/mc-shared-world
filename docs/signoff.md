# Checks and sign-offs

GitHub checks every pull request for free while a repository is public. A
private one gets a limited number of Actions minutes each month, so its checks
run somewhere else, usually in the Claude cloud session that made the change.
The result is recorded as a *sign-off*, which uses no minutes. CI sees which of
the two applies, so nothing has to be changed when the repository goes public.

```bash
git push
python3 scripts/signoff.py
```

It runs the checks that the changed files need, then signs off the commit with
a GitHub commit status called `signoff`. Claude's cloud sessions aren't allowed
to post one, so there it prints a line to put in the pull request instead. It
refuses if anything is uncommitted or unpushed, if the branch doesn't have the
latest `develop`, or if any check fails. A new commit needs a new sign-off.

| To | Run |
|---|---|
| Run every check, whatever changed | `python3 scripts/signoff.py --all` |
| Try one check, without signing off | `python3 scripts/signoff.py server` |
| Run what's needed, without signing off | `python3 scripts/signoff.py --no-post` |

Everything together takes 5 to 12 minutes, the longest being the first build of
the mod on a new machine. In a Claude session, run it in the background.

## What the machine needs

- Python 3.11 or newer, git, and the [GitHub CLI](https://cli.github.com)
  signed in with `gh auth login`. Claude's cloud sessions have all three.
- To build the mod, Java 17, 21 and 25. Gradle downloads the ones that are
  missing, except in a cloud session, where its download site is blocked. There,
  and on a new Ubuntu machine, run `bash scripts/cloud-setup.sh` first.

## What a sign-off is worth

It is a claim by whoever ran the script, not proof. Anyone who can push here
could write one without running anything. So even while the repository is
private, GitHub still runs the checks itself for:

- **a release**, before its files are published
- **a pull request from someone else's copy of the repository**, who can't sign
  off here
- **any branch you choose**: **Actions > CI > Run workflow**

GitHub can also refuse to merge a pull request without a sign-off, but for a
private repository that needs a
[paid plan](https://docs.github.com/en/repositories/configuring-branches-and-merges-in-your-repository/managing-protected-branches/about-protected-branches).
Until then it is a rule that people and Claude sessions follow. Once the
repository is public this is free: require the `Checks` status on `develop` and
`main`, because GitHub then runs it on every pull request.

## Using this in another repository

1. Copy `scripts/signoff.py` as it is. Nothing in it is about this mod.
2. Write `.github/checks.toml`. This is a whole one:

   ```toml
   base = "main"                 # the branch that pull requests go into
   ignore = ["*.md", "docs/*"]   # files that no check needs to look at

   [[check]]
   name = "tests"
   paths = ["src/*", "tests/*", "package*.json"]
   run = ["npm ci", "npm test"]
   ```

   - Leave out `paths` for a check that should always run. A `*` also matches
     everything in folders below.
   - A changed file that isn't listed anywhere makes every check run, so
     forgetting one is safe.
   - Each command runs without a shell, so `&&` and `|` don't work. Put anything
     longer in a script. `folder = "..."` runs a check in that folder.
   - For a Python project, add a `[python]` section like the one in this
     repository, and write `{python}` for its Python.
3. Stop its workflow from running on everyday pull requests. Copy the `on:` and
   `if:` parts of `.github/workflows/ci.yml`, and have it run
   `python3 scripts/signoff.py --all --no-post`, so that the list of checks is
   only written down once. Remove any `push:` trigger that repeats them.
4. Add the rule to the repository's `CLAUDE.md` or `CONTRIBUTING.md`: push, run
   the script, put the line it prints in the pull request, and merge only with a
   sign-off for the last commit.
5. Claude sessions need access to the repository, and network access to wherever
   its tools and packages come from.

## Using a machine of your own

A spare machine can do GitHub's share as well. GitHub calls this a
[self-hosted runner](https://docs.github.com/en/actions/concepts/runners/self-hosted-runners).
It uses none of the free minutes. GitHub has announced a small charge per minute
for private repositories and then postponed it, so check before relying on that.

- **Needs:** 64-bit Ubuntu, 8 GB of memory, 30 GB of free disk, and a connection
  that is on whenever checks should run. It doesn't need an address that can be
  reached from the internet. Install git, Python 3.11 and 3.13 and the GitHub
  CLI. A Raspberry Pi Zero is far too small.
- **Turn it on:** add the machine under **Settings > Actions > Runners**, then
  add a repository variable called `CI_RUNNER` with the runner's label, such as
  `self-hosted`, under **Settings > Secrets and variables > Actions >
  Variables**. Delete the variable to go back to GitHub's machines. Publishing a
  release stays on GitHub's machines and takes a minute.
- **Never leave it connected to a public repository.** A stranger's pull request
  can change the workflow and run anything on your machine and network. No
  setting in the workflow prevents that, because the pull request can edit it.
  Remove the runner before this repository becomes public. By then GitHub's own
  machines are free anyway.
- Give it its own user account, with no passwords, keys or personal files.
