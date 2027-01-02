# Contributing

These rules apply to people and to Claude sessions alike.

## Branches

| Branch | Holds | How it changes |
|---|---|---|
| `develop` | Finished work for the next release | Pull requests |
| `main` | Only what has been released, pre-releases included | Release pull requests |

- **Start from `develop` and open pull requests into `develop`.** GitHub may
  suggest `main` as the base, so check it.
- **Never merge everyday work into `main`.** Every merge there publishes a
  release. "Checks" fails on a pull request into `main`
  that isn't a prepared release.
- **Merge only when the checks have passed on the pull request's last commit.**
  While the repository is private, GitHub shows them as skipped for everyday
  work, so you need a sign-off instead. See "Tests" below. Squashing is fine for
  `develop`.
- A release is prepared on its own `release/<version>` branch, so `develop`
  never has to wait for it. See [docs/releasing.md](docs/releasing.md).

## Describing your change

If players or server owners would notice your change, add a file to
[changes/](changes/README.md) in the same pull request. Don't edit
`CHANGELOG.md` or any version number: preparing a release does both.

## Tests

GitHub checks every pull request while the repository is public. While it is
private, run the checks yourself and sign off the commit, once your branch is
pushed and has the latest `develop`:

```bash
bash scripts/cloud-setup.sh     # once in each new Claude cloud session
python3 scripts/signoff.py
```

It runs what your changes need and, if all of it passes, marks the commit
`signoff`, or prints a line to put in the pull request's description. Never sign
off any other way. If you can't run the checks, run
the CI workflow on your branch instead, which uses about 17 of the month's 2,000
free minutes. [docs/signoff.md](docs/signoff.md) has the details.

To run the tests on their own:

```bash
cd server && python -m pytest tests -q
python -m pytest scripts/tests -q
cd mod && ./gradlew :shared-world-core:test
```

There are two servers, in `server/` and `server-rs/`, and either can be used
with the same data. So a change to what the server does goes into both, and the
Python server's tests run against both. See
[server-rs/README.md](server-rs/README.md):

```bash
python scripts/rust_checks.py server
```

CI also runs older releases of the mod against the server, so that an update
of the server never locks players out. See "Keeping old mods working" in
[docs/releasing.md](docs/releasing.md).

One of them, `TwoPlayersIT`, plays random two-player games over a bad
connection for a minute, different ones each time. If it fails, the report
gives a seed. Set `TWO_PLAYERS_SEED` to it and run the test again to repeat
exactly what happened. Before a release, and after a large change to syncing,
play for half an hour:

```bash
cd mod && TWO_PLAYERS_MINUTES=30 ./gradlew :shared-world-core:test --tests '*TwoPlayersIT'
```
