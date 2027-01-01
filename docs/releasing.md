# Releasing

The mod and the server share one version number and ship in one GitHub
release. Each release holds:

| File | What it is |
|---|---|
| `sharedworld-<version>-<loader>-<minecraft>.jar` | The mod. One file for each Minecraft version and mod loader. |
| `sharedworld-server-<version>.zip` | The sync server, its templates and the deployment guide. |
| `updates.json` | What the mod reads to tell players about an update. Nobody needs to download it. |

## Making a release

Merging into `main` publishes a release, so a release is a pull request.
`develop` stays open for other work the whole time.

1. Start a branch from `develop` and prepare the release on it:

   ```bash
   git fetch origin
   git switch -c release/1.2.0 origin/develop
   python scripts/release.py pending        # what will be in it
   python scripts/release.py bump 1.2.0 "One or two sentences for players."
   git commit -am "Release v1.2.0"
   git push -u origin release/1.2.0
   ```

   `bump` stamps the version everywhere and moves the files in
   [changes/](../changes/README.md) into `CHANGELOG.md`. Players see the
   sentences inside Minecraft when an update is available.
2. Open a pull request from that branch into **`main`**. GitHub runs every check
   on it and builds the files, which takes about 20 minutes. Each push does that
   again, so push once. Fix anything that turns up on the release branch.
3. Merge it with **Create a merge commit**, not squash. Squashing hides from
   git that `develop` already has these commits, which causes conflicts later.
4. GitHub then publishes the files that were tested, as a pre-release with its
   `v<version>` tag, and merges `main` back into `develop`.
5. To update the Pi, `git switch main`, `git pull` and run `.\deploy.ps1`
   (see [deploy.md](deploy.md)).

If publishing fails part way, use **Re-run failed jobs** on the run. If it says
that CI hasn't passed on exactly these files, `main` changed after the pull
request was tested. Run the **CI** workflow on `main`, then re-run it.

To try the files before a release, download them from the pull request's CI run.
For any other branch, run the **CI** workflow on it first, or build them with
`python3 scripts/signoff.py mod`, which puts them in `mod/build/jars`.

### Going public

Every release is published as a pre-release. To make one a full release, open
it under **Releases**, press the pencil, untick **Set as a pre-release** and
save. The files stay the ones that were already tried out.

### How players hear about updates

When the game starts, Forge and NeoForge read `updates.json` from the newest
full release on GitHub and badge the **Mods** button if it lists a newer
version. Fabric has no such check.

- Players hear about a version when you untick **Set as a pre-release**, not
  before. Pre-releases are never announced.
- While the repository is private, or has no full release, the check finds
  nothing. The loader writes a warning to the game's log and the player sees
  nothing.
- If the repository is renamed or moved, change `updateJSONURL` in both
  `mods.toml` files. Mods that are already installed keep asking the old
  address, which GitHub redirects as long as nothing new takes the old name.

## Keeping old mods working

People update at different times, so a new server must go on working with the
mods that are already out there.

- **The mod says which API version it speaks** in the `X-Shared-World-Api`
  header of every request. Mods up to 1.2.0 don't, and count as version 1.
  `/api/health` reports the range that the server speaks.
- **Adding** a path or field that older mods ignore needs no new version. The
  mod must carry on when an older server, or an older `Caddyfile`, doesn't know
  the path.
- **Anything an older mod would notice** needs a new version, next to the old
  one. "API versions" in `sync_server.py` says what to do.
- **Each world needs a version too**, because players share its files. Only its
  owner or a server admin raises that. Until they do, the mod has to go on
  saving the world in a way that older mods can read.
- The "old mods" check runs the releases kept in `scripts/old-mods` against the
  server. Before a release with a new API version, keep the last one with the old
  version: `python scripts/old_mods.py add v2.1.0`. Without `add`, the script runs
  the check.

## Choosing the number

- `1.1.12` to `1.1.13`: fixes only.
- `1.1.12` to `1.2.0`: something new, and old mods still work with the new
  server.
- `1.1.12` to `2.0.0`: players must update the mod and the server together.

Minecraft versions never affect this number. They appear in the file name.

## Supporting another Minecraft version

`mod/targets.json` lists what gets built. The checks and the release build one jar
for each entry. See [minecraft-versions.md](minecraft-versions.md) for how to add
one.
