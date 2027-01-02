# Changelog

## Known bugs — to fix in a future patch

(Nothing pending — the failed-download cleanup bug was fixed
in-place; see v1.1.1's "Fixed" section.)

## Planned — volatile-key DSL + auto-discovery proposer

Older notes call this plan "v1.2.0". That number went to the release that added
Fabric and Forge.

The full implementation of the stable+volatile chunk split. Builds on
the architecture landed in v1.1.10 by introducing a **per-world list
of volatile NBT keys** — paths through chunk NBT whose values mutate
without the world logically changing (Create's cogwheel `Speed`,
scheduled tick queues, mob `Air` countdowns, …). Keys on the list go
to the chunk's volatile sidecar; everything else stays in the stable
part. Result: aggressive cross-save dedup on the stable content of
modded chunks even when block-entity state is churning.

### Why this is the lever for modded worlds

After v1.1.10 the splitter only knows about two vanilla fields
(`LastUpdate`, `InhabitedTime`). That captures vanilla idle drift but
misses everything modded. With Create / Mekanism / Refined Storage /
etc. running, those mods' block-entity NBT mutates every tick,
dragging the stable hash with it and defeating cross-save dedup.

The fix isn't per-mod code — it's a per-world list of volatile keys
that the splitter consults. The list is admin-managed (server stores
it); the mod helps the admin discover entries via a save-tick-save
*proposer* that never modifies the live list on its own.

Failure mode is **"less dedup, never data loss"** — the volatile
bytes are always preserved verbatim; mis-classification just means a
chunk reuses the stable hash less often than it could.

### Components

#### Volatile-key DSL (interim)
- Keys are strings stored per-world on the server. Initial grammar:
  - **Root key**: `LastUpdate`
  - **Indexed by block-entity Id**: `block_entities[Id=create:cogwheel].Speed`
  - **Nested paths**: `block_entities[Id=create:depot].HeldItem.ItemPickupCooldown`
  - **Wildcards (TBD during impl)**: `block_entities[Id=create:*].Speed`
- The DSL is deliberately flexible in v1.2; hardened with a formal
  grammar once we've observed which patterns actually get used.
- Unknown DSL entries are silently ignored by the splitter ("this
  key stays in stable") — old clients stay valid against newer
  grammar.

#### Per-world volatile-key list (server-side)
- New table `world_volatile_keys (world_id, key_dsl, added_at,
  added_by, list_version)`.
- `GET /api/worlds/<id>/volatile-keys` — fetched by the mod at lease
  acquire so both ends use the same set.
- `POST /admin/worlds/<id>/volatile-keys` (admin session only) —
  add or remove entries via the admin dashboard.
- List `version` increments on every change; mod can detect drift
  and refresh if needed.

#### Save-tick-save proposer (mod-side, opt-in, proposer-only)
- **Never modifies the live list** — produces candidates only;
  admin approves via the dashboard.
- Mechanism: at lease acquire (before any player input), `srv.saveEverything()`
  → snapshot loaded-chunk NBT → advance exactly one server tick →
  `saveEverything()` again → diff chunk NBT.
- Any key whose value changed under "zero player input" is a
  candidate. Reported via `POST /api/worlds/<id>/volatile-key-proposals`
  with sample old/new values + chunk count.
- Admin dashboard shows pending proposals; one-click "accept into
  whitelist" or "reject."
- Cost: ~1 tick + ~1 save cycle (~500 ms) at lease acquire. Config-gated
  per world, off by default. Turned on when growing the list, turned
  off once it's settled.

#### Mod-side `ChunkSplitter` uses the list
- `ChunkSplitter.split(rawPayload, volatileKeys)` interprets each DSL
  entry against the parsed NBT, moves matching subtrees into the
  sidecar, encodes both halves.
- Unrecognised modded NBT (anything not specifically called out by a
  DSL entry) stays in the stable part — preserved exactly.
- The v1.1.10 hard-coded vanilla keys become the *default seed* for
  every new world's list, applied automatically when a world is
  shared for the first time.

#### Drift detector dev tool (post-1.2)
- Separate offline utility — not shipped in the jar. Reads two `.mca`
  snapshots, diffs chunk NBT, surfaces candidates for a human to
  whitelist. Used for tuning beyond what the in-mod proposer reaches
  (longer-cycle drift, batch testing against a corpus of saved
  worlds). Lands after v1.2 once the in-mod proposer has been
  validated against real modpacks.

### Out of scope for v1.2.0

- **Locking down the DSL grammar.** Liberal in v1.2; formalised once
  real usage informs it.
- **Server-side correctness checks on proposed DSL entries.** Admin
  discretion.
- **Cross-world key sharing** ("apply this Create whitelist to all
  my worlds"). Manual copy via the admin UI.
- **Removing keys mid-session.** Changes take effect on next lease
  acquire.

### Expected impact

| Scenario | After v1.1.10 (vanilla keys only) | After v1.2.0 (Create keys whitelisted) |
|---|---|---|
| Stable chunk byte-stability across saves | only when truly idle | aggressive — Create state moves to sidecar |
| Storage for a busy Create chunk × 100 saves | ~3 MiB | ~330 KiB (~9× saving) |
| Commit cycle on busy Create world | ~1 s (v1.1.4 cache) | <500 ms (deeper dedup + smaller upload) |
| Cold download of busy Create world | ~90 s | ~30 s (region bytes finally dedup-able cross-save) |

### Risk

- Misclassifying a stable key as volatile. **Recoverable** — sidecar
  preserves bytes exactly; suboptimality, not corruption.
- DSL grammar evolution. **Mitigated** — unknown entries ignored.
- Proposer false positives (e.g. natural mob movement during the
  one-tick window). **Mitigated** — proposer is candidates-only;
  admin filters them.

---

## v1.1.10 — Planned (ChunkSplitter plumbing, no behaviour change)

Mechanism-only release. Refactors `ChunkNormalizer` (which *destroys*
the volatile NBT longs it zeroes) into a `ChunkSplitter` that
*preserves* them in a sidecar object. **Zero change in dedup** — the
stable hash this release produces is byte-identical to the chunk-aware
normalised hash shipped since v1.1.0. Sets up the architecture so
v1.2.0 can grow the volatile-key list without further plumbing work.

### Components

#### `ChunkSplitter` class
- Replaces `ChunkNormalizer`. Same input (`rawPayload`), output now
  `SplitChunk(stable_bytes, volatile_bytes_or_null)`.
- Built-in volatile keys for this release (hard-coded, no DSL yet):
  `LastUpdate`, `InhabitedTime` — same set `ChunkNormalizer` zeros
  today.
- `stable_bytes` is the chunk with those keys stripped — bit-for-bit
  identical to today's `ChunkNormalizer.normalize()` output.
- `volatile_bytes` is a tiny NBT compound holding the captured
  values. Null when both are absent / zero (vast majority of
  vanilla chunks).

#### Manifest chunk-ref extension
- Each `ChunkRef` grows from `{x, z, h, s, t}` to `{x, z, stable,
  volatile?, s, t}`. The `volatile` field is omitted entirely when
  the sidecar is empty.
- Bumps the manifest format version (`format: 3` on top of v1.1.9's
  format=2 sub-manifests).
- Backward-compatible: server reads any earlier format; mod produces
  current format and downgrades if the server refuses it.

#### Upload + download paths
- Stable and volatile bytes are each uploaded as ordinary
  content-addressed objects through the existing `_batch` / `_fetch`
  pipeline. **No new endpoints.**
- Download fetches stable, fetches volatile (if present), concatenates
  back into chunk NBT, writes to the `.mca` slot.

### Out of scope for v1.1.10

- Volatile-key discovery / proposer — that's v1.2.0.
- DSL parsing — v1.1.10 splitter has its two keys hard-coded.
- Per-world configuration — no server table yet.

### Expected impact

- **No measurable change in dedup or commit time.** Stable hash matches
  the chunk-aware encoding shipped since v1.1.0 exactly.
- Storage grows by ~10 bytes per chunk on average (the volatile
  sidecar object, heavily deduped because most sidecars are
  byte-identical — two zero longs).
- Validates the architecture end-to-end before v1.2.0 leans on it.

### Risk

- Very low. Lossless reshape of a code path that already worked.
- One edge case: a chunk whose NBT has no `LastUpdate` /
  `InhabitedTime` keys at all should produce `volatile_bytes = null`,
  not an empty NBT compound. Test for it.

---

## v1.1.9 — Planned (sub-manifests)

Restructure the manifest into a two-level form: a small **top-level
manifest** that lists files + per-region sub-manifest references, and
**content-addressed sub-manifests** that list each region's chunks.
Most regions don't change between commits — their sub-manifest hash
stays identical, so most of the per-commit manifest-validate /
manifest-insert work disappears.

### Components

#### New manifest format (`format: 2`)
- Top-level shape:
  ```
  { "format": 2,
    "files":   [ { "path", "hash", "size" }, … ],
    "regions": [ { "path", "submanifest_hash", "size" }, … ] }
  ```
- Per-region sub-manifest (content-addressed JSON, stored like any
  other object):
  ```
  { "format": 1,
    "chunks": [ { "x", "z", "hash", "size" }, … ] }
  ```
- GC reachability traverses top-level → sub-manifests → chunks
  through the same edge-walking it already does for chunks.

#### Server endpoints
- `POST /api/submanifests` — accept canonical-JSON sub-manifest body,
  verify referenced chunks exist, persist + index. Direct mirror of
  the existing `POST /api/manifests`.
- `GET /api/submanifests/<hash>` — return the stored JSON.
- `POST /api/manifests` accepts both `format: 1` (legacy flat) and
  `format: 2` (new two-level) bodies. Validates accordingly.

#### Mod-side builder
- `ManifestBuilder.forWorldFolder` produces a top-level manifest plus
  one sub-manifest per region. Sub-manifests are hashed independently.
- Upload flow: ask server which sub-manifests are missing → upload
  those (and their referenced chunks) → upload the top-level
  manifest.
- Download flow: fetch top-level → fetch any missing sub-manifests
  in one batched `_fetch` call → fetch missing chunks.

### Backward compatibility

- Server accepts both `format: 1` and `format: 2` indefinitely.
- Old mod (≤ v1.1.4) against new server: keeps using format=1.
- New mod against old server: tries format=2, falls back to format=1
  if rejected.

### Expected impact

| Scenario | Today (v1.1.6) | After v1.1.9 |
|---|---|---|
| Manifest body per commit | ~120 KiB gzipped | ~3 KiB top-level (sub-manifests only sent if changed) |
| Server-side manifest validate | ~600 ms (25k entries) | ~20 ms (25 region rows) |
| `manifests` table inserts per commit | 1 | 1 + only the changed sub-manifests |
| Idle commit, no regions changed | full pipeline runs | top-level matches base → server short-circuits |
| Cold first download | ~90 s | ~70 s (manifest + sub-manifests parallel-batched) |

### Out of scope for v1.1.9

- Any chunk-byte interpretation change — chunks still hash as they
  do today.
- Volatile-key handling. Sub-manifest chunks still have one hash
  each.
- MRI canonical region encoding. **Not happening** — superseded by
  the stable+volatile design landing in v1.1.10 / v1.2.0.

### Risk

- Low. No new chunk-byte interpretation. Change is structural only.
- Sub-manifest GC needs the same reachability logic as manifests —
  one extra layer of traversal in `_gc_objects_and_manifests`.

---

## v2.1.0 — 2027-01-02

Saving uploads much less, above all in worlds with many machines or mobs. The
server can now be updated without locking out friends who have an older mod: a
world's owner decides when everyone needs the new one.

### Added

- You can update the server without locking anyone out. Friends with an older
  mod keep playing a world until its owner chooses to update it.
- When a world can be updated, its owner is asked before playing, and sees who
  would have to update their mod. Choosing **Not now, just play** changes
  nothing. Restoring an older save on the dashboard undoes an update.
- A player whose mod is too old for a world is told which version to install.
- The dashboard shows which mod a world needs and who still has to update.

### Changed

- Deploying to your own Pi no longer assumes one person's server. `deploy.ps1`
  reads the address from `.claude/deploy.psd1`, and `sw-update.sh` needs
  `SHARED_WORLD_HOSTNAME` in `/etc/default/caddy`. See `docs/deploy.md`.
- The mod and the server are now under the MIT licence.
- Saves upload much less. Mobs, dropped items and villager sites are now sent
  by chunk, as blocks already were, instead of as whole files.
- Saves no longer send the list of every chunk in the world each time, only
  what changed in it. This needs the new server as well, and the new
  `deploy/Caddyfile` if you use it. The first save after
  starting the game still sends the full list, unless the world was just
  downloaded.
- Saving a world with a new mod no longer stops friends with mod 1.2.0 from
  playing it. Worlds that version 2.0.0 had closed to them open again. Until
  the owner updates the world, those friends aren't checked for missing mods.

---

## v2.0.0 — 2027-01-01

Shared worlds are now protected from being opened without the mods they need,
and saving and downloading cope with bad connections. The mod also runs on
Minecraft 1.21.11 and 26.4.1. Everyone who shares a world needs this version.

**Before you update:**

- Update the server before anyone uses the new mod. On a Pi, keep
  `SHARED_WORLD_ADMIN_FROM` set, as in 1.2.0.
- As soon as a world's owner saves it with the new mod, friends on 1.2.0 or
  older are locked out of that world until they update.
- Tell your friends about this version yourself. From now on the mod doesn't
  announce pre-releases.
- Worlds you already share are protected from wrong mods from the next time
  their owner or a server admin plays and saves them.

**Not tested:**

- Windows, a normal Minecraft launcher, and a real Microsoft account.
- Playing through Caddy, the web server on the Pi, was only tried on Fabric
  1.21.1.
- NeoForge for 26.4.1 is itself a beta.

### Added

- The mod now also runs on Minecraft 1.21.11 and 26.4.1, each on Fabric and
  NeoForge. NeoForge for 26.4.1 is still a beta.
- Players can no longer damage a shared world by opening it without a mod it
  needs, or by upgrading it to a newer Minecraft. The mod tells them what to
  install instead, and the server refuses them too. Only the world's owner and
  server admins can go ahead, for when the world is being updated. Mods that
  add nothing to a world, such as minimaps, don't count.

### Changed

- If the server's owner frees a world that holds your unsaved changes and someone
  else saves it, an update keeps your version as a separate "(recovered)" world
  instead of overwriting it.
- Updating a world only rewrites the parts that changed.
- Update the server first, then the mod. Once the owner has played a world with
  this version, everyone else needs this version of the mod to play it.
- The warning about different mods no longer appears over mods that add nothing
  to a world.
- Worlds shared with an earlier version are protected from the next time their
  owner or a server admin plays and saves them.
- Only one server can use a data folder at a time. A second one waits for the
  first to stop.
- The mod now checks GitHub for updates instead of one person's home server,
  and only tells players about full releases, not pre-releases.

### Fixed

- If someone saved a world while you were opening it, you could play a whole
  session on the older version, which could then never be saved. The mod now
  notices and updates the world before it opens.
- Opening a world no longer fails because of one dropped connection.
- A failed or cancelled launch no longer locks the other players out because of
  "unsaved changes" that don't exist.
- Reopening a world after a crash and then backing out could free it while your
  changes were still unsaved, so the next update overwrote them.
- A delayed request can no longer end the session you have open.
- If Save & Quit can't upload, a screen now says so, why, and that your build is
  safe on your computer. Before, only a brief pop-up did.
- You are told when autosaves stop reaching the server while you play.
- Error messages say what to do next and no longer run off the screen.
  "Can't reach the sync server" appears only when that is the problem.
- A wrong or used invite code says that it's the code.
- A rejected token no longer looks like a missing invite.
- If you were removed from a shared world, you can keep your copy as a normal
  world.
- The mod warning says that playing without a world's mods removes their blocks
  for everyone.
- When the sync server's disk is full, players are told so. They can keep
  playing and downloading, and nobody loses their session over it.
- If Minecraft can't open a shared world you picked, your friends can play it
  straight away. Before, they had to wait until you left the title screen.
- Discarding your changes to a shared world can no longer publish them later.
  The world now can't be opened until the server's version has replaced them,
  even if the connection drops or the game closes halfway.
- One missed check-in with the server no longer ends your session. The mod
  retries every 5 seconds and tells you, and you only have to quit if the
  server can't be reached until your claim on the world runs out (3 minutes
  by default).
- Distant Horizons' cache of far-away terrain is no longer uploaded with a
  shared world. It could grow past the server's limit for one file and stop the
  world from being shared. Each player keeps their own copy.
- Save & Quit, sharing, recovering and downloading no longer fail because of
  one dropped connection. They keep trying for about a minute.
- A save is no longer reported as failed when the server stored it but the
  connection dropped before it could say so.
- A download that stalls now gives up and tries again, instead of leaving the
  world on "Downloading" with Play greyed out until the game is restarted.
- A failed first share no longer leaves an empty world on the server. Empty
  worlds that earlier failures left behind are deleted after a week.
- If the server can't be reached at the start of a share, the world is no
  longer left marked as shared.
- A file larger than the server accepts (64 MB by default) is now refused with
  a message that names the file, instead of a server error.
- "Locked" and other long labels in the world list no longer cover the world's
  name.
- Objects from an upload that was cut off are now cleaned up later, instead of
  using disk space on the server forever.
- Text and buttons no longer overlap on the "Lease lost" screen in small
  windows.
- Sharing, saving and downloading a world no longer need enough memory for the
  whole world. The world's size is now limited only by disk space.
- A failed download leaves your copy of the world as it was, instead of partly
  updated.
- A world no longer disappears from the world list after you share it.
- If you claim a world and then back out before it opens, others can play it
  straight away instead of waiting for you to close the game.
- Builds you discarded can no longer come back through an old autosave. If the
  next player crashed, the admin page offered that autosave as their work.
- A world can no longer be claimed or saved while an admin is deleting it.
- Backups no longer fail, or miss files, when the server cleans up during one.
- A badly damaged chunk no longer stops the whole world from being saved.
- A private copy saved from the recovery screen now has "(recovered)" after its
  name, so you can tell it apart from the shared world in the world list.
- After the server's owner restores an older backup, players whose copy is newer
  can open the world again. Their copy is kept as a separate "(recovered)" world
  and the server's version is downloaded.
- Cleanup on the server no longer deletes files a save still needs when it
  fails to read that save's file list. It stops, deletes nothing, and says why
  on the dashboard.
- `gc-objects` now refuses to run while the server is running. Before, the
  server could accept a save whose files the command had just deleted.
- Saving again after a power cut now repairs a file list that the power cut
  left empty, so the save can be downloaded.
- The mod only says that a world was deleted when the server really doesn't have
  it. Any other "not found" answer used to look the same.

---

## v1.2.0 — 2026-12-27

The mod now also runs on Fabric for Minecraft 1.21.1, and on Fabric and Forge
for Minecraft 1.20.1. There is a new Settings button on the Shared Worlds
screen.

**Tried in the game:** playing and saving a shared world on all four builds,
sharing a new one from Forge and NeoForge, moving a world between loaders, and
the Minecraft version check. This used development launches, not the finished
mod files.

**Not tried yet:**

- The finished mod files in a normal Minecraft launcher.
- Invites and crash recovery on the three new builds.
- Worlds with other mods installed.
- The updated deploy scripts, and the new admin address on a real Pi.
- The 1.1.13 fix for older chunks overwriting a friend's builds. Automated
  tests cover it.

**Before updating a Pi:** set `SHARED_WORLD_ADMIN_FROM` first (see
`docs/deploy.md`). Without it, only the Pi itself can open the admin dashboard.

### Added

- The mod now also runs on Fabric for Minecraft 1.21.1, and on Fabric and Forge
  for Minecraft 1.20.1. The Fabric versions need Fabric API.
- A Settings button on the Shared Worlds screen. It works on every mod loader,
  and a new server address or token takes effect without a restart.

### Changed

- The warning about different mods ignores the mod loader itself, so friends can
  share a world between Fabric and Forge or NeoForge.
- Changes made to the settings file while the game runs are now picked up at the
  next start. Use the Settings screen to change them right away.
- The public address now serves players only: the API paths the mod uses and
  the `/mod/` downloads. The admin dashboard moves to
  `http://<Pi's address>:8090/`, for the VPN and devices you name in
  `SHARED_WORLD_ADMIN_FROM`. Don't forward that port on the router. See
  `docs/deploy.md`.

---

## v1.1.14 — 2026-12-27

Sharing a large world no longer fails after three minutes, and server cleanup
no longer deletes autosaves. The mod now checks a shared world's Minecraft
version before opening it, so nobody upgrades it for everyone by accident.

**Not yet tried in the game:** automated tests cover much of this, but nobody
has played with it in Minecraft or run it on a real Pi Zero W. The same goes
for the 1.1.13 fix for older chunks overwriting a friend's builds.

### Added

- Hardware profiles: `small` keeps the Pi Zero W behaviour, and `standard`
  handles several requests at once, runs four transfers per player and waits
  for the disk before confirming a save. The server picks one by itself, and
  each setting can be overridden. `python sync_server.py tune` explains the
  choice. See `docs/tuning.md`.
- `parallel_transfers` in the mod config, for players who want to override
  what the server suggests.
- `python sync_server.py serve` runs the production server. Unlike
  `waitress-serve`, it creates and upgrades the database and repairs the
  store after a crash. To use it on an existing server, change `ExecStart`
  in the systemd unit (see `docs/deploy.md`). The old command still works.
- Opening a world in a newer Minecraft upgrades it for good. Launching a
  shared world now refuses one that a newer Minecraft last saved, and asks
  before upgrading one from an older Minecraft.

### Changed

- Work now merges into `develop`, and `main` holds only what has been
  released. Merging a release into `main` publishes it as a pre-release.

### Fixed

- Any player's token could read the server's storage totals, its event log
  and the version history of other people's worlds. The first two now need
  an admin account, and the third needs access to that world.
- The first share of a world, and resuming unsaved changes, failed at the last
  step if the upload took longer than about three minutes.
- Cleanup deleted mid-play checkpoints, and parts of any upload that had been
  running for more than two minutes. It now keeps checkpoints and leaves
  recent uploads alone for six hours.
- Files left empty or cut short by a power cut are found at startup and
  uploaded again, instead of being treated as good copies.
- Re-uploading a world whose chunk hashes were already cached read each region
  file once per chunk (over a minute for 16 regions). It now reads each once.

---

## v1.1.13 — 2026-12-27

Fixes joining a shared world as a new player, and the Play button staying
greyed out after an automatic update. Also fixes a bug where saving after
downloading a friend's changes could put an older copy of their builds back,
so everyone who plays should update. The mod and the server now share one
version number.

### Fixed

- Saving after downloading a friend's changes no longer puts older chunks
  back over their builds. Downloads now clear the mod's chunk hash cache,
  and caches written by earlier versions are ignored. The first save after
  a download re-hashes every chunk, so it takes longer. Automated tests
  cover this fix, but it hasn't been tried in a real Minecraft world yet.
- A player with no worlds of their own can now redeem an invite code. The
  Shared Worlds button also appears on the Create New World screen.
- **Play** no longer stays greyed out after an automatic update.

### Added

- GitHub Actions builds the mod and runs the server and sync-library
  tests on every pull request.
- A **Release** button in GitHub Actions that stamps the version, builds
  the mod and a server zip, and creates a GitHub release with these notes.
  Releases are marked as pre-releases until the project goes public. See `docs/releasing.md`.

### Minecraft version check

Opening a world in a newer Minecraft upgrades it for good. Launching a shared
world now refuses one that a newer Minecraft last saved, and asks before
upgrading one from an older Minecraft.

---

## v1.1.12 — 2026-05-19

Phase 5 (final) of the htmx admin series: **stateless cookies + wire
contract frozen at v1**. After this release the Python admin surface
is "done"; the Rust/axum rewrite has a complete, test-pinned spec to
implement against.

### Stateless cookies (no Flask session on the admin auth path)

Two HMAC-signed cookies replace the Flask session for admin auth and
CSRF. The signing key is the same `SECRET_KEY` Flask sessions used to
ride on, so rotating it invalidates both layers atomically.

- **`admin_auth`** (HttpOnly, Secure, SameSite=Lax, 24h TTL)
  Value format: `v1.<b64u(payload)>.<b64u(hmac_sha256(SECRET, ...))>`
  with `payload = {"uid", "iat", "exp"}`. Verifier reads only the
  cookie + the signing key — no DB, no session store. A single DB
  read in `admin_required` then checks the user row still exists and
  is still admin (so revocation takes effect within one request).
- **`csrf`** (Secure, SameSite=Strict, **not** HttpOnly, 24h TTL)
  32 random bytes, paired with `admin_auth`. Double-submit verification:
  cookie value must match `X-CSRF-Token` (htmx) or `csrf_token`
  (form). `_csrf_check` is now stateless too.

`_sign_admin_auth(user_id)`, `_verify_admin_auth(cookie_value)`,
`_issue_admin_session(resp, user_id)`, `_clear_admin_session(resp)` —
four functions, all stdlib (`hmac`, `hashlib`, `base64`, `json`).
Port to axum is mechanical.

**Transition:** the legacy Flask-session path stays in place this
release. `admin_required` prefers the signed cookie and falls back to
session; `_csrf_check` prefers cookie+header and falls back to
session-stored token. Mid-upgrade sessions keep working until they
expire naturally; new logins use the cookie path exclusively. A later
release can drop the session fallback entirely.

### Wire contract v1 frozen

`docs/admin-wire-contract.md` rewritten and tagged as v1. Documents:
auth + CSRF cookie formats byte-for-byte (§§1–2), request / response
header tables (§§3–4), HX-Trigger event shapes (§5), status code
matrix (§6), dual-template pair contract (§7), fragment route naming
(§8), nav-shell shape (§10), the conformance test inventory (§11),
and explicitly: what the Rust port MAY change vs. what it MUST
preserve (§§12–13).

The Rust port treats `tests/test_*.py` as its spec. Same suite — over
HTTP via the Flask test client today, over HTTP via reqwest against
the axum server tomorrow — must pass byte-for-byte against the
rewrite. No translation layer.

### Tests

`tests/test_stateless_cookies.py` — 10 tests covering the signed-
cookie round trip, tamper / expiry / garbage rejection, login setting
both cookies, logout clearing both, the admin_auth-alone-is-enough
property, and double-submit CSRF pass / fail.

Suite: 110/110.

### Risk

- Medium. The auth cutover is the only nontrivial behavioural change
  in this whole htmx series. Legacy session path retained as a
  belt-and-braces fallback. If the cookie verifier ever returns the
  wrong uid we have a P0 — the test suite enumerates every adversarial
  shape we could think of.
- Existing in-flight admin sessions: keep working (legacy fallback).
- New logins: cookie path only, session set in parallel for safety.

### Series wrap-up

| Phase | Version | Highlight |
|---|---|---|
| 0 | v1.1.7 | Dashboard live widgets (htmx partials, GC poller). |
| 1 | v1.1.8 | Plumbing foundations: helpers + GC-button canary. |
| 2 | v1.1.9 | World-detail page fully htmx-ified. |
| 3 | v1.1.10 | Users + events + config converted. |
| 4 | v1.1.11 | Single-document nav shell. |
| 5 | v1.1.12 | Stateless cookies + wire contract v1 frozen. |

The Python admin server is the reference implementation of admin wire
contract v1. The Rust/axum port is now a well-defined project: same
URLs, same headers, same body shapes, no Flask underneath.

---

## v1.1.11 — 2026-05-19

Phase 4 of the htmx admin series: **single-document shell**. Clicking
between Dashboard / Users / Events / Config no longer reloads the page.
Each nav link does a fragment swap into `<main id="admin-content">`;
the address bar, document title, and active-nav highlight all update.
Refresh / share / open-in-new-tab still produce the same view —
`hx-push-url` keeps the URL truthful, and direct GETs land on the
full-page render (the dual-template pattern from v1.1.10).

### How it works

- **`<main id="admin-content">`** in `base.html` is the swap target.
- **Each nav `<a>`** carries `hx-get="<partial>"`, `hx-target="#admin-content"`,
  `hx-swap="innerHTML show:window:top"`, and `hx-push-url="<full-page>"`.
  Plain `href` retained as the no-JS fallback (same URL, full-page nav).
- **Each partial route** emits `HX-Trigger: {"setTitle": …, "setActiveNav": …}`.
  base.html's listeners update `document.title` and toggle the `.active`
  class on the matching `<a data-nav="...">`.
- **Sign-out** is now `hx-post` returning `HX-Redirect: /admin/login`
  for htmx callers; falls back to `302 + flash` on no-JS.
- **`set_page_meta(resp, title, active_nav)`** helper in `sync_server.py`
  is the canonical way to stamp page meta on any fragment response.
  Ports straight to axum (`resp.headers().insert("HX-Trigger", …)`).

### What you'll notice

- Clicking nav: instant swap, no white flash, scroll resets to top.
- Refreshing on `/admin/users`: same view, no nav-shell teardown.
- Right-click "open in new tab": works (the href is the real page URL).
- Back / forward buttons: work, thanks to htmx's history cache.

### New templates / routes

- `_dashboard_content.html` (dashboard body extracted as a partial;
  the existing self-refreshing sub-fragments still tick from inside it).
- `GET /admin/_partials/dashboard` — the missing fourth partial route
  to round out the nav-shell set.

### Tests

`tests/test_nav_shell.py` — 4 tests covering the swap target's
presence, all four nav links being htmx-armed with hrefs preserved,
every partial route emitting the documented setTitle + setActiveNav
triggers, and sign-out returning HX-Redirect on htmx.

Suite: 100/100.

### Risk

- Low. The `href` fallback means every link still works the old way
  if anything goes sideways. Direct page loads (refresh / new tab)
  hit the full-page route, which renders the same content via the
  dual-template pattern.

---

## v1.1.10 — 2026-05-19

Phase 3 of the htmx admin series: **users, events and config pages**
converted. Now every admin page has a `(<page>.html, _<page>_content.html)`
template pair and a `GET /admin/_partials/<page>` route. Phase 4 will use
these to flip the nav into a single-document shell — every internal nav
becomes a swap, no full-page reloads anywhere in `/admin`.

### Users page

- All four action endpoints (create / rotate / delete / toggle-admin)
  return the freshly-rendered users content fragment + HX-Trigger
  toast on htmx, keep the legacy 302+flash on non-htmx.
- **token_shown standalone page eliminated for htmx callers.** Create
  and rotate now surface the one-time token inline at the top of the
  swapped fragment as a dismissable banner. Old `templates/token_shown.html`
  retained only for the legacy non-htmx fallback (Flask's
  `render_template("token_shown.html", ...)`).
- "You can't delete yourself" / "You can't change your own admin flag
  from here" guards return error toasts instead of redirects+flashes.
- All `onsubmit="return confirm(...)"` migrated to `hx-confirm`.

### Events page

- Pagination links and the show-system toggle are now `hx-get` with
  `hx-target="#events-content"` and `hx-push-url` so the address bar
  stays correct. Refresh / share / open-in-new-tab keep working.
- Links keep their `href` for graceful no-JS / right-click behaviour.

### Config page

- Trivial dual-template split. Read-only; no forms to migrate.

### New routes

- `GET /admin/_partials/users`
- `GET /admin/_partials/events`
- `GET /admin/_partials/config`

All gated by `@admin_required`; return `Cache-Control: no-store`.

### Tests

`tests/test_admin_pages_htmx.py` — 9 new tests covering the three
partial routes, the four htmx user actions (with inline token reveal
and the self-delete guard), and the events page's htmx-armed
pagination / filter links.

### Risk

- Low. Same patterns as v1.1.9. Legacy paths preserved on every
  endpoint; existing test suite (87 tests) plus the 9 new ones = 96 / 96
  passing.

---

## v1.1.9 — 2026-05-19

Phase 2 of the htmx admin series: the **world detail page** is now
fully htmx. Every form on the page submits in place; every successful
action toast-confirms; the lease state strip live-polls itself so the
countdown ticks in front of you instead of going stale. No more full
page reloads on this page. Nav, footer, and the dashboard's auto-
refresh widgets are untouched.

### What changed for the operator

- **All 12 forms on `/admin/worlds/<id>` are htmx-driven.** Force-release,
  promote-checkpoint, clear-recovery, ACL grant/revoke, invite
  create/revoke, pin/unpin version, rollback, delete-world. Every one
  now `hx-post`s and swaps the freshly-rendered content fragment back
  in place — no page flash, scroll position preserved between actions
  that affect adjacent regions.
- **Lease countdown lives.** The state strip refreshes itself every 5s
  when the world is `LEASED`/`UPLOADING`/`COMMITTING`, every 30s when
  `DIRTY`, every 60s otherwise. Adaptive cadence so the Pi stays quiet
  on idle worlds. The countdown literally ticks down on screen instead
  of being a screenshot of "30s ago" until you refresh.
- **Confirm dialogs migrated** from inline `onsubmit="return confirm()"`
  to `hx-confirm`. Same UX, idiomatic htmx.
- **Toast feedback everywhere.** "Lease force-released. World is now
  AVAILABLE." / "Rolled back to v3 — published as v8." / etc. Replaces
  the flash-message banner; the page no longer scrolls to top to show
  you a banner.
- **Fresh invite codes no longer round-trip through the session.** htmx
  invite-create renders the code directly into the swapped fragment.
  Session-backed path retained for the legacy non-htmx form post
  (back-compat with anything posting via curl).
- **Delete-world** uses `HX-Redirect` to navigate to the dashboard after
  the world is gone (can't swap a fragment for a world that no longer
  exists).

### Architecture

- **`_world_detail_context(world_id, fresh_invite=None)`** — single
  source of truth for the template context. The full-page GET, every
  action's htmx response, and the auto-refresh fragment all go through
  here. No SQL drift between rendering paths.
- **`_world_detail_swap(world_id, level, msg, fresh_invite=None)`** —
  builds the htmx response: re-rendered content fragment + toast
  HX-Trigger. Cache-Control: no-store.
- **`_action_response(world_id, level, msg)`** — universal post-action
  helper. htmx callers get the swap; legacy form posts get the old
  302+flash flow. Per-action handlers shrink to one-liner returns.
- **New template** `_world_detail_content.html` — the entire page body
  as a partial wrapped in `<div id="world-detail-content">`. The
  full-page `world_detail.html` is now a 6-line shell that
  `{% include %}`s the partial. Action endpoints return the partial
  directly; full refresh and htmx swap produce byte-identical markup.
- **New route** `GET /admin/worlds/<id>/_partials/content` — fragment
  endpoint used by the live state strip's auto-refresh.

### Deferred (will land in v1.1.10–v1.1.12)

- Granular per-region OOB swaps. We re-render the whole content block
  on every action; cheap enough on a Pi LAN and keeps the code
  obvious. If swap sizes ever bother anyone we can split later.
- Other admin pages (users, events, config) — phase 3.
- Nav-shell single-document flow — phase 4.
- Stateless cookies (auth + CSRF) and frozen wire-contract v1 — phase 5.

### Tests

`tests/test_world_detail_htmx.py` — 8 tests covering full-page render,
partial route, 4 action endpoints in both htmx and legacy mode, the
fresh-invite inline-render path, and the delete-world HX-Redirect
shape.

### Risk

- Low-to-medium. Twelve action endpoints touched; toast/error paths
  exercised by the new test suite. Legacy non-htmx fallback preserved
  on every endpoint so external scripts hitting these URLs don't
  regress. Old `flash()` calls now only fire on the non-htmx branch.

---

## v1.1.8 — 2026-05-19

Plumbing release in the "full htmx admin" series (kicked off in v1.1.7).
No visible UX change beyond the Run-GC button: clicking it now pops a
slide-in toast instead of full-page-reloading. Everything else for the
operator looks identical. The point of this release is to lock the
cross-cutting patterns once, so the per-page conversions in v1.1.9 and
v1.1.10 are mechanical.

Designed against the eventual Rust/axum port. The wire contract this
release introduces (`docs/admin-wire-contract.md`) is what the rewrite
will implement byte-for-byte. No Flask-isms on the wire.

### What's new (mostly invisible)

- **`_is_htmx()` / `set_hx_trigger()` / `trigger_toast()` / `hx_redirect()`
  helpers** in `sync_server.py`. The whole admin codebase will move onto
  these in v1.1.9+; the canary conversion is the Run-GC button.
- **`render_admin_page(name, **ctx)` dual-mode helper.** Direct browser
  GET renders `<name>.html` (full shell). htmx GET renders
  `<name>_content.html` (fragment only). Not yet used by existing pages;
  phase 2/3 migrate them.
- **`@admin_required` now htmx-aware.** Unauth'd htmx requests get 401 +
  `HX-Redirect: /admin/login?next=…` instead of a 302 — htmx then
  full-window-navigates to login, rather than swapping the login form
  into whatever target the original swap was aimed at.
- **Toast infrastructure in `base.html`.** New `<div id="toast-zone">`,
  a 30-line vanilla-JS listener for the `toast` / `setTitle` /
  `htmx:responseError` events, plus styles in `style.css`. Replaces
  the Flask `flash()` queue for htmx-aware paths; the existing
  `flash()` flow stays in place for legacy form posts.
- **CSRF token auto-stamped on htmx requests.** `<body hx-headers='{"X-CSRF-Token":"…"}'>`
  in `base.html` — every htmx fetch echoes the token. No code changes
  needed in handlers; `_csrf_check` already accepts the header.
- **Run-GC button is the canary conversion.** `hx-post` with
  `hx-swap="none"` and `hx-confirm`. Server returns 204 + HX-Trigger
  toast for htmx callers, 302 + flash for legacy non-htmx callers.
- **`docs/admin-wire-contract.md`** stub. Documents request/response
  headers, status codes, HX-Trigger event shapes, OOB swap convention,
  dual-mode rendering rules. Grows through v1.1.9–v1.1.12 and freezes
  as "wire contract v1" at v1.1.12.
- **`tests/test_wire_contract.py`** with the first five conformance
  tests. Same suite will be pointed at the Rust port during cutover to
  prove byte-shape parity.

### What's deliberately deferred to phase 5 (v1.1.12)

- Stateless signed-cookie auth (replacing the Flask session).
- CSRF double-submit cookie (replacing the session-stored token).

Both are independently shippable and have nothing to do with the
per-page htmx conversions. Doing them late keeps phase 1 low-risk and
lets us prove the htmx UX before touching auth.

### Roadmap renumbering

Planned items shift down by one to make room for the htmx series:

| Was | Is now |
|---|---|
| v1.1.8 (sub-manifests) | v1.1.9 |
| v1.1.9 (ChunkSplitter plumbing) | v1.1.10 |

(But see ahead: the htmx series will likely consume v1.1.9–v1.1.12 as
well — sub-manifests will end up further out. Renumbering will be
clearer once the htmx work lands; for now treat planned version
labels as advisory, not contractual.)

### Risk

- Very low. Only one user-facing behaviour change (Run-GC button now
  toasts instead of full-page-reloading); legacy path preserved for
  back-compat with anything that posts to `/admin/gc` outside the
  browser.

---

## v1.1.7 — 2026-05-19

Admin dashboard: htmx partial refreshes instead of a full-page reload.
Server-side only — no mod change; mod stays at 1.1.5. First in a series
of low-overhead wins ahead of the planned sub-manifest work (now v1.1.9).

### Why

`dashboard.html` used `<meta http-equiv="refresh" content="15">` to keep
the headline strip and worlds table live, plus a hand-rolled JS poller
hitting `/admin/api/gc/status` every 2s. On every tick the Pi
re-rendered the entire page — nav, footer, perf tables, top-worlds —
even though only a few cells actually change. Browser fully re-parsed
the document each time, flashing the page. Cheap to fix.

### What changed

- **htmx vendored locally** at `server/static/htmx.min.js` (~14 KB gz).
  Loaded with `defer` from `base.html`. No CDN — the admin UI must
  work on a Pi LAN with no outbound internet.
- **Dashboard split into fragments.** `dashboard.html` now `{% include %}`s
  three small partials: `_dashboard_top.html` (headline strip + "right
  now" + card grid), `_dashboard_worlds.html` (worlds table), and
  `_gc_progress.html` (GC sweep bar).
- **Each fragment refreshes itself.** Outer wrapper carries
  `hx-get=… hx-trigger="every 15s" hx-swap="outerHTML"`. The 15s tick
  re-renders only the changing block; nav, footer, and the perf tables
  stay put. `<meta http-equiv="refresh">` removed.
- **GC poller migrated.** The inline JS that polled
  `/admin/api/gc/status` every 2s is gone. `_gc_progress.html` polls
  its own server-rendered fragment every 2s; idle returns an empty
  htmx-armed shell so the bar appears within ~2s of a sweep starting.
- **Three new admin partial routes** under `/admin/_partials/…`,
  guarded by the same `@admin_required` decorator as the parent page,
  returning `Cache-Control: no-store` so each tick fetches fresh HTML.
- `admin_dashboard` refactored to share its template context with the
  partial endpoints via a `_dashboard_context()` helper — no SQL drift
  between the initial render and the auto-refresh.
- Forms (CSRF-protected POSTs for GC, ACL, invites, etc.) **unchanged**.
  Mutations still go through full-page POST → redirect → flashed
  message; htmx is purely additive for the live read-only widgets.

### Expected impact

- Dashboard idle CPU on the Pi drops noticeably — no full-page
  re-render every 15s, no Jinja work on the static perf tables or
  footer per tick.
- Per tick goes from ~15 KB of page HTML to ~2–4 KB of fragment.
- Page no longer flashes on auto-refresh; scroll position preserved.
- ~30 lines of inline JS deleted (the GC poller).

### Risk

- Low. Same URLs, same look, same forms. With JS disabled the page
  still renders correctly — it just stops auto-refreshing.
- Partial endpoints share the same `@admin_required` gate as the
  parent page; covered by `server/tests/test_admin_partials.py`.

---

## v1.1.6 — 2026-05-19

Server-side dashboard responsiveness pass. No mod change; mod stays at
1.1.5. Triggered by a delete-world request on a 35k-object world that
froze the admin dashboard for several minutes — the synchronous GC sweep
after delete blocked the single Waitress worker.

### Fixed

#### Post-delete GC ran on the request thread
- `admin_delete_world` was the last caller still invoking
  `_gc_objects_and_manifests` inline; every other path (post-commit GC,
  admin GC button) already threaded it. On a chunk-aware save with tens
  of thousands of orphaned objects, the redirect couldn't return until
  every unlink + per-row autocommit `DELETE` finished — ~10–30 min wall
  clock on the Pi SD card, during which the dashboard was unreachable.
- Now spawns the same `_gc_in_background` daemon thread the commit path
  uses. Delete returns immediately; "Live on disk" lags by one refresh
  while GC drains in the background.

#### GC sweep was autocommit-per-row
- Each `DELETE FROM storage_objects WHERE sha256 = ?` was its own
  transaction, so every orphan paid one SQLite fsync. Same bug class as
  v1.1.1's `/_batch` perf fix that gave that path ~8× speedup — never
  applied here.
- Sweep now chunks orphans in batches of `_GC_SWEEP_BATCH=1000` rows,
  each wrapped in `BEGIN IMMEDIATE` / `COMMIT`. One fsync per batch
  instead of per row. Expect ~5–8× faster GC on large dead sets.
- Drops the per-orphan `p.exists()` pre-check (3 SD syscalls
  → 2 with try-unlink).

#### GC starved contending writers
- Even with backgrounded GC, two batched-tx commits back-to-back can
  hold the SQLite write lock for the duration of the sweep, queuing a
  player's commit request for minutes.
- Each batch is now followed by a `_GC_YIELD_MS=25` cooperative sleep.
  A contending writer waits at most one batch's worth of SD I/O
  (~1–2 s) for the lock instead of the whole sweep. This is what
  makes GC "pauseable" in practice — there's no OS pause, but
  contending writers get fair turns.

#### Concurrent GC runs were wasted work
- Commit-GC + admin GC button + delete-GC could all fire and overlap.
  The sweep is idempotent so this never broke anything, but ran the
  mark phase N times.
- New `_GC_RUNNING_LOCK` guard: second concurrent attempt sets state
  to `skipped` and returns immediately.

#### `_backup_status()` did unbounded `rglob` per dashboard render
- Auto-refresh every 15 s meant four full walks of `data/../backups/`
  per minute. With the daily-snapshot cron filling that directory
  over time, walks got slow on SD.
- Now cached for 30 s. Same code path, just gated.

### Added

#### Background admin GC button + live progress
- `POST /admin/gc` no longer blocks until the sweep finishes. Spawns
  a daemon thread, flashes "GC started", redirects. The dashboard
  shows live progress instead of the click hanging.
- New `GET /admin/api/gc/status` returns
  `{state, phase, done, total, removed_*, freed_bytes, started_at,
  finished_at, error}`. States: `idle | running | done | error |
  skipped`. Phases: `mark | sweep_manifests | sweep_objects`.
- Dashboard polls this every 2 s. A progress strip with phase, count,
  freed-MiB, and bar appears only while a sweep is in-flight.

### Operational notes

- Server: 1.1.6. Mod: stays at 1.1.5.
- No DB schema change. No new env vars. Deploy is server-only.
- Rolling forward and back is safe: the new `_GC_RUNNING_LOCK` and
  `_GC_STATUS` are process-local; old DB / disk state is untouched.

---

## v1.1.5 — 2026-05-18

Mod-only release: hardens the initial-share workflow against
large-world failure modes that left the world in a stuck "managed"
state. Server unchanged.

### Fixed

#### Large worlds can be shared again — `/api/objects/missing` 413
- Sharing a world with more than ~100k distinct content-addressed
  objects failed at the very first round-trip with
  `HTTP 413 too many hashes in one batch` from
  `POST /api/objects/missing` — before a single object was uploaded.
  The server caps that endpoint at 100,000 hashes per request as a
  DoS guard; the client was sending every distinct hash from the
  manifest in one POST.
- `SyncClient.objectsMissing` now slices oversized inputs into
  50,000-hash POSTs and concatenates the `missing` responses. Small
  inputs (the common case) still go in a single request, so this is
  zero-cost for normal-sized worlds.

#### Batch upload count cap latent bug
- The client packs uploads into `/api/objects/_batch` requests by
  size only (4 MiB cap). The server caps that endpoint at 1000
  hashes per request. Chunk-aware encoding produces lots of tiny
  objects (empty / sparse chunks, repeated NBT compounds) — 4 MiB
  worth of those can pack >1000 entries, which would have caused a
  mid-upload 413 on the same large-world that hit the
  `/missing` failure above.
- `WorldSync` now also caps batches at 900 entries, well under the
  server limit, alongside the existing 4 MiB size cap.

#### Failed initial share no longer leaves the world stuck as "shared"
- Previously a caught failure anywhere after `createWorld` (network
  blip, 413, lease lost, etc.) left `sharedworld.json` and the
  external index entry on disk with `managed: true`. Re-running the
  share refused with "world is already shared (id …)" — the user
  had to manually delete the JSON files to retry.
- `ShareWorkflow` now tracks whether the commit succeeded. On any
  caught failure before commit, the in-save marker
  (`sharedworld.json`) and the external index entry under
  `<gameDir>/sharedworld/worlds/<world_id>/meta.json` are deleted,
  so the world reverts cleanly to its pre-share state.
- The lease is still best-effort released; if release fails, the
  server-side lease times out as before.
- A JVM crash mid-share can still leave the marker — that's by
  design, since the share may have partially landed server-side.
  The pre-share backup (below) is the durable safety net there.

### Added

#### Pre-share backup
- Before the share workflow stages or uploads anything, the entire
  save folder is zipped to
  `<gameDir>/backups/<worldName>_<UTC>_pre-share.zip`. Same folder
  Minecraft's own "Make Backup" button writes to — the file appears
  in the vanilla world-edit backup picker alongside any manual
  backups.
- If the backup zip fails to write (out of disk, permissions, etc.)
  the share is aborted before any server-side or marker state is
  touched. No partial share, no need for rollback.
- `session.lock` is skipped (Minecraft holds it exclusively when the
  world is open; nothing useful to back up).
- Costs an upload-equivalent amount of disk for the lifetime of the
  zip. Users who archive every share can prune old
  `_pre-share.zip` files from `backups/` whenever they like.

### Versions

- Mod: 1.1.5. Server: stays at 1.1.4 (no code change). Existing
  servers (1.1.0–1.1.4) get all fixes simply by clients updating.

---

## v1.1.4 — 2026-05-15

Cherry-picked mod-side wins from the larger v1.2.0 plan, plus a small
HUD fix. Server tags along at the same version (no server code change)
so the two stay aligned for the in-game update notification.

### Added — mod

#### Persistent chunk hash cache
- New file `<worldDir>/.sharedworld-cache/chunk-hashes.bin`. Keyed by
  `(region_path, slot_x, slot_z, slot_timestamp)`; values are
  `(normalised_size, normalised_sha256)`.
- `ManifestBuilder.forWorldFolder` loads the cache up front. For each
  chunk slot it looks up `(path, x, z, slot.timestamp())`:
  - **Hit** → reuse the cached hash, skip `ChunkNormalizer.normalize()
    + sha256()` entirely. Bytes are NOT kept in `chunkPayloads` (the
    server already has them from the last commit).
  - **Miss** → normalise, hash, store bytes for upload, record the
    new entry.
- After the manifest is built the cache file is atomically rewritten
  from the entries we just touched — implicitly prunes stale entries
  for chunks that no longer exist.
- File added to `ExcludeRules` (`.sharedworld-cache` prefix) so it
  never appears in a manifest or gets uploaded.
- Validity: Minecraft re-stamps each chunk's slot timestamp on every
  save of that chunk, so a matching timestamp is a reliable proof
  that the bytes haven't changed.

#### Lazy re-normalize for cache-hit-missing-on-server
- `WorldSync.uploadFromDir` no longer throws if a manifest-referenced
  chunk's bytes aren't in `chunkPayloads`. Instead it re-opens the
  .mca, finds the slot at the manifest's `(x, z)`, re-normalises that
  one chunk, verifies the resulting hash matches what the manifest
  claims, and uploads. The defensive hash check catches cache key
  collisions or .mca corruption rather than silently uploading wrong
  bytes.
- Only fires when the server's `/api/objects/missing` returns a hash
  that ManifestBuilder skipped because of a cache hit — i.e. the rare
  scenario where the server's GC reaped an object that's still live
  in our last-committed manifest. Normal commits: never executes.

### Changed — mod (UX)

#### Checkpoint overlay: flash at start + finish only
- Previously `CheckpointOverlay` rendered "Uploading checkpoint…" with
  a sine-pulse for the full duration of the upload (~3 s). That's
  visual noise during gameplay without information value.
- Now: ~1.5 s of "Checkpointing…" at the start, ~1.5 s of
  "Checkpoint saved" at the end (or "Checkpoint failed" in red on
  error), hidden in between. Triangular fade-in/out on each flash.
- `CheckpointScheduler` exposes `lastStartAtMillis()`,
  `lastFinishAtMillis()`, and `lastFailureAtMillis()` for the overlay
  to compare against the current time.

### Changed — server

#### Version alignment only
- `SERVER_VERSION` bumped to 1.1.4 to match the mod's released version.
  No code change.

### Compatibility

- 1.1.4 mod against 1.1.3 server: works — cache is purely client-side.
- 1.1.3 mod against 1.1.4 server: works — server is unchanged in
  behaviour.

### Expected performance

| Cycle | v1.1.3 | v1.1.4 |
|---|---|---|
| Quick save+quit (50 chunks of 1500 changed) | ~1.4 s | **~1.0 s** (cache 1450, hash 50) |
| Idle save+quit on Create modpack | ~3 s | ~2.5 s (Create dirties many chunks anyway) |
| Heavy save (place a few blocks + cogs) | ~3-7 s | ~3-7 s (unchanged — those chunks really changed) |
| First save after install (cold cache) | ~1.4 s | ~1.4 s (cache is empty; same as v1.1.3) |
| Checkpoint overlay during 3 s upload | continuous pulse | 2 × 1.5 s flashes |

---

## v1.1.3 — 2026-05-15

Cold-download speedup + edge hygiene. The download path was paying
per-request Flask/auth/middleware overhead (~38 ms p50) for every one
of ~15,000 object GETs in a fresh world checkout, capping effective
throughput at ~65 KiB/s regardless of network or disk speed. v1.1.3
mirrors the existing batched-upload endpoint with a batched-download
one; cold first checkouts drop from ~20 min to ~2 min on LAN.

### Added — server

#### `POST /api/objects/_fetch`
- Body: `{"hashes": ["abc…", …]}` (max 1000 entries per request,
  client-side cap currently ~500 / ~4 MiB).
- Response: streaming binary, repeated frames of `{32 B sha256 raw |
  8 B big-endian length | N bytes payload}` — same wire shape as the
  upload `_batch` endpoint, just in the other direction.
- Missing-hash signal: zero-length frame for that hash. Client falls
  back to per-object `GET` for those (and surfaces a real `404` if
  the object is genuinely gone).
- Adds `fetch.stream` span; the bookkeeping marker
  `fetch.served=N_missing=M_bytes=B` documents what each call did.

### Changed — mod

#### `SyncClient.fetchObjects(List<String>) → Map<String, byte[]>`
- New method paired with the server endpoint above. Reuses the same
  long-lived `HttpClient` (HTTP/2, keep-alive) that the upload path
  already uses, so connection cost amortises across the session.
- A server older than v1.1.3 returns HTTP 404 to this endpoint; the
  client surfaces that as `SyncException(statusCode=404)` so callers
  can downgrade.

#### `WorldSync.downloadToDir` — batched fetch with graceful fallback
- Collects every hash the download needs (file entries + region
  chunks), batches at **500 hashes or 4 MiB per batch**, calls
  `fetchObjects` once per batch.
- For any hash the server returns a zero-length frame for OR if the
  endpoint is unsupported (404 on the first batch), falls back to
  the original per-object `getObject` loop. Sticky after a 404: a
  pre-v1.1.3 server won't gain the endpoint mid-download, so we
  stop trying it.
- Reuses the existing local-file-and-chunk routing logic; the only
  change is *how* the bytes arrive, not where they end up.

### Changed — edge

#### HTTP/3 disabled in Caddy
- Java's stdlib `HttpClient` doesn't speak HTTP/3 (would need a
  third-party dep). The advertised `Alt-Svc: h3=":443"` was a no-op
  on the mod's traffic, and Caddy was binding UDP/443 for clients
  that don't exist. Added `servers { protocols h1 h2 }` to the
  global Caddy config to stop both listening and advertising.

### Performance impact (projected)

| Scenario | v1.1.2 | v1.1.3 (expected) |
|---|---|---|
| Cold full download (73 MiB, ~14k objects, LAN) | ~20 min | ~2 min |
| Cold full download (mobile hotspot) | ~22 min | ~4 min |
| Incremental download (few hundred objects) | ~30 s | ~5 s |
| Upload, commit, manifest paths | unchanged | unchanged |

### Compatibility

- v1.1.3 mod against v1.1.2 server: works — the mod's first
  `fetchObjects` call gets a 404, sticks to per-object `GET` for the
  rest of that download.
- v1.1.2 mod against v1.1.3 server: works — old mod never calls the
  new endpoint, server's `GET /api/objects/<hash>` is unchanged.

---

## v1.1.2 — 2026-05-15

Server-only patch. Two-thirds of a commit's wall-clock time on the Pi
was being spent maintaining the `manifest_objects` denormalisation
table. v1.1.2 deletes that table and serves the same queries from a
process-wide cache of per-manifest object-hash sets, populated eagerly
on upload and falling back to JSON parsing on miss. Same on-the-wire
behaviour; no migration on the client; the dropped table is removed
automatically on startup if it existed.

### Changed — server

#### Removed the `manifest_objects` table
- `POST /api/manifests` previously ran `executemany INSERT OR IGNORE
  INTO manifest_objects(manifest_hash, object_hash)` for every
  referenced hash. On a chunk-aware manifest that meant ~11k indexed
  inserts per commit. With a manifest_objects table that had grown to
  ~48k rows, this cost ~2.4 s — about 65 % of the entire commit cycle.
- The denormalisation only existed so the GC, dashboard storage
  stats, and per-version world-detail page could `JOIN
  manifest_objects mo JOIN world_versions wv ON wv.manifest_hash =
  mo.manifest_hash` to derive live-object sets. v1.1.2 replaces that
  with a process-wide `dict[str, frozenset[str]]` keyed by manifest
  hash. Lazy-loaded on miss (parse the manifest JSON file from disk
  with orjson), eagerly populated by `POST /api/manifests` so freshly
  written manifests never hit the disk path.
- Memory footprint: ~700 KB per cached manifest (~11k 64-char
  hashes), bounded by live-manifest count per world. Worst case
  ~15 MiB. Safely under the Pi's RAM budget.

#### Schema migration
- `_migrate()` runs `DROP TABLE IF EXISTS manifest_objects` (and its
  index) on startup. Existing rows are abandoned with no data loss
  consequences — the JSON files on disk are the authoritative source
  for which objects each manifest references.
- Fresh installs never create the table at all (removed from the
  SCHEMA string).

#### Tests
- `test_manifest_objects_populated_on_upload` rewritten as
  `test_manifest_hashes_cached_on_upload`, asserting both the
  eager-cache path and the JSON-parse fallback.

### Performance impact (measured)

Same Create-modpack save-and-commit cycle as the v1.1.1 measurements,
on the same Pi Zero W with the same world state:

| Span | v1.1.1 (post-fix) | v1.1.2 (expected) |
|---|---|---|
| `manifest.db_insert` | ~2,400 ms | **~10 ms** (just the manifests row) |
| `missing.lookup` (warm) | 9 ms | unchanged |
| `manifest.objects_check` | 8 ms | unchanged |
| Whole commit cycle | ~3.5 s | **~1.1 s** |

GC pays a bit more wall-clock — it parses N live-manifest JSON files
(~80 ms each with orjson) rather than running a single SQL join. But
GC runs on a background daemon thread now, so the cost doesn't show
up on the user-visible commit path.

### Changed — mod-distribution

#### Update-checker homepage URL fix
- `updates.json`'s `homepage` field was pointing at
  `https://<host>/admin`, so when a player clicked
  the in-game update notification it opened the admin dashboard
  instead of somewhere they could grab the jar. Repointed at
  `https://<host>/mod/` and added an
  auto-generated `index.html` to that path (built by `sw-update.sh`
  from whatever jars are present under `/srv/sharedworld-mods/`), so
  the file lists current + historical downloads and stays in sync
  with releases automatically. Same jar binary; nothing on the
  client needs to change beyond their next NeoForge update-check
  poll picking up the fixed JSON.

### Changed — mod

#### Parallel chunk hashing in `ManifestBuilder`
- `forWorldFolder` previously walked every file single-threaded and
  hashed each chunk slot serially. On a Create modpack world (~1,500
  chunks of normalised NBT) this measured ~10 s of wall time on a
  gaming laptop — almost all of it CPU-bound `ChunkNormalizer.normalize`
  (NBT decompress → tree walk → re-encode) and SHA-256.
- The per-chunk pipeline is fully independent — different .mca slots,
  no shared state. Switched the top-level `Files.walk(...).forEach` to
  `parallel()` and the inner per-slot loop to a `parallelStream()`
  with thread-safe accumulators (`ConcurrentHashMap`,
  `Collections.synchronizedList`). Each region's chunks now spread
  across cores; regions themselves also process in parallel.
- Measured ~5× speedup on an 8-core laptop (10 s → ~2 s for the same
  Create-world save preparation). No protocol change.

### Out of scope for 1.1.2
- Persistent per-chunk hash cache (keyed by slot timestamp). Larger
  win — typical "loaded but few chunks changed" cycles would drop to
  ~200 ms — but the implementation needs a clean lazy-re-fetch path
  for the rare case where the server's GC has reaped a cached chunk.
  Pushed to v1.2.0 alongside the no-op commit detection work it
  naturally pairs with.
- The remaining unattributed ~750 ms on a manifest POST is body
  decode (gzip + orjson parse + waitress body reads). Not
  meaningfully shrinkable without sub-manifests / manifest deltas
  (v1.2.3).
- Idle-save floor reduction stays in v1.2.0.

---

## v1.1.1 — 2026-05-15

Server perf + two mod UX bugs from the first round of real-world
profiling on the Pi. The single biggest server cost — batch object
uploads — drops by roughly 8× because each batch now writes inside
one DB transaction instead of one transaction per object. Commit
latency drops by another ~5 s because GC moves off the request
thread, and several smaller wins compound.

### Changed — server (perf)

#### Batch upload in a single transaction
- `POST /api/objects/_batch` now runs the entire stream of frames
  under a single `BEGIN IMMEDIATE` / `COMMIT`. Previously each
  per-object `INSERT INTO storage_objects` was its own autocommit,
  which meant one SD-card fsync per object — the dominant cost on
  the Pi (we measured ~15 s for a ~500-frame, 4 MiB batch). One
  transaction means one fsync at the end.
- A rollback on error is safe: the object files themselves are
  content-addressed and idempotent, so a re-uploaded frame either
  overwrites identical bytes (no-op) or the next commit's GC reaps
  the orphan. Spans (`batch.read_and_store`, `batch.db_commit`)
  added so future profiles attribute time clearly.

#### Defer commit-time GC to a background thread
- `_gc_objects_and_manifests` no longer blocks the response to
  `POST /api/worlds/<id>/commit`. The commit's DB transaction runs
  on the foreground request, then a daemon thread on its own
  connection runs GC. Observable commit duration drops by ~5 s on
  typical loads (the GC still runs, just out of band).
- A 120-second safety window guards items younger than that from
  the GC sweep: a freshly-uploaded but not-yet-committed manifest
  can otherwise look orphaned to the background thread and get
  swept from under the next commit. Configurable via the new
  `safety_window_seconds` argument to `_gc_objects_and_manifests`
  (tests pass `-1` to disable).

#### SQLite tuning for SD cards
- New per-connection PRAGMAs:
  `synchronous=NORMAL` (fsync only on commit, not every WAL frame;
  safe with WAL), and `temp_store=MEMORY` (the new join-based
  existence checks below need a temp table). `journal_mode=WAL`
  was already on. Combined effect: the 25k-row
  `manifest.db_insert` for a region-aware manifest drops from
  ~4 s to ~1.5 s on the Pi.

#### Temp-table join instead of chunked IN-lists
- Both `POST /api/objects/missing` and the object-existence check
  inside `POST /api/manifests` previously chunked their input into
  500-hash IN-clauses and issued one query per chunk (50+ queries
  for a 25k-hash manifest). Replaced with a single `INSERT INTO
  _wanted` + `JOIN storage_objects` against an in-memory temp
  table. Single query, single plan, ~10× faster. Adds a
  `missing.lookup` span.

#### Cache dashboard storage stats
- `/admin` was running the live-set join twice on every page load
  (it does ~1000-row scans on a populated Pi). Cached for 15 s
  with explicit invalidation on commit and on GC. Dashboard
  open drops from ~5 s to <50 ms when cache is warm.

### Changed — mod (UX)

#### Always re-scan the saves folder when SelectWorldScreen mounts
- Vanilla scans saves once at construction. After a share or
  auto-download, a still-held `session.lock` could cause the just-
  shared world to be silently filtered out of the list, and the
  user had to restart the game to see it. Fix: call
  `WorldSelectionList.reloadWorldList()` every time the screen
  initialises (and invalidate the badge cache so states re-poll).
  Required a new line in `accesstransformer.cfg` to make the
  package-private method callable.

#### Shorten the download-progress row label; move detail to tooltip
- During an auto-update, the badge previously read e.g.
  `Downloading… · v1 → v2 · object 412/1381 (12.1 MiB)`, which
  blew out the world-list row width on smaller screens. The inline
  label now stays at `Downloading… · v1 → v2` and the per-step
  progress detail moves into the hover tooltip as a separate line.
  `WorldStateCache.Status` got a new optional `progressDetail`
  field for this.

### Performance impact (measured)

On the Pi during a real session (commit at v3 after ~5 min of
play, plus the v1→v2 first download):

| Endpoint | v1.1.0 | v1.1.1 (expected) |
|---|---|---|
| `POST /api/objects/_batch` (4 MiB, ~500 objs) | ~15 s | ~2 s |
| `POST /api/manifests` (25k refs) | ~6 s | ~2 s |
| `POST /api/objects/missing` (25k hashes) | ~7 s | ~700 ms |
| `POST /api/worlds/<id>/commit` (with GC) | ~5 s | ~50 ms (GC off-thread) |
| `GET /admin/` (warm cache) | ~5 s | <50 ms |

A "save & commit" cycle that took ~30 s on the Pi should now sit
under 5 s.

### Fixed — bugs called out separately by user

- World list not refreshing after share/return-to-title — see
  "always re-scan on mount" above.
- Download progress UI making rows too wide — see "shorten label,
  detail in tooltip" above.
- **Failed downloads no longer leave a half-formed world dir behind.**
  `LocalUpdater.checkoutFresh` now stages the download in a sibling
  `<name>.partial/` directory and atomic-renames on success. A
  network drop / mod crash / cancel leaves nothing under the final
  name and the staging dir is cleaned up. Stops the
  "Bench A (2), Bench A (3), Bench A (5)" pile-up after retries.
  Marker file is written into the staging dir before the rename, so
  the world is fully self-describing the instant it appears at its
  final path.

### Out of scope for 1.1.1
- Partial-download cleanup (failed downloads leaving a half-formed
  world dir) — kept in Known bugs for the next patch.
- Idle-save floor reduction (v1.1.2 plan).

---

## v1.1.0 — 2026-05-14

The "finished mod" release. Single headline: **chunk-aware saving** so
incremental commits and auto-checkpoints on the Pi ship only the chunks
that actually changed, not whole 5 MiB region files. Governed end-to-end
by one rule — *reduce Pi work on incremental commits/checkpoints;
initial share is accepted as-is*.

### Added

#### Chunk-aware (region-aware) saving
- New `RegionFile` parser/writer in `shared-world-core`: reads
  `region/r.X.Z.mca` (and `DIM<N>/region/...`) into per-chunk
  `ChunkSlot` records, then rebuilds a valid `.mca` from a slot list.
  Pure Java, no NBT or third-party deps; oversized externalised
  (`.mcc`) chunks fall back to whole-file upload so they don't break
  a commit.
- Manifest gains a second entry shape: `{path, kind:"region", size,
  chunks:[{x,z,h,s,t}, ...]}` alongside the existing
  `{path, hash, size}` file entry. Chunk fields use short keys
  (`h`/`s`/`t`) to keep wire size down; the Pi parses one of these
  per commit. Canonical sort and round-trip parse are exercised by
  unit tests.
- `ManifestBuilder.forWorldFolder` now returns a `Result` with the
  manifest plus a map of chunk hash → raw payload bytes. `WorldSync`
  stages chunk payloads as small temp files for upload so the
  existing missing-list / batch-PUT flow handles them unchanged.
- `WorldSync.downloadToDir` reconstructs `.mca` files chunk-by-chunk
  from the manifest: chunks whose payload already exists in the
  local region file are reused; only the genuine misses are fetched.
  A returning player who synced yesterday gets a tiny incremental
  download.
- **Manifest gzip on the wire.** `SyncClient.postManifest` gzips
  bodies above 4 KiB and sets `Content-Encoding: gzip`. The server
  decodes (capped at 64 MiB decompressed). Defends the Pi against the
  one place chunk-awareness adds bytes — manifests carrying many
  chunk entries — and is a free win on every commit.

#### Server-side
- `_validate_manifest` (in `sync_server.py`) walks `chunks[]`
  recursively: validates (x,z) ranges, slot-index ordering, per-chunk
  hash/size/timestamp, and folds every chunk hash into the existence
  check + `manifest_objects` index. No new endpoints, no new tables,
  no schema migration — chunk blobs are just smaller objects flowing
  through the existing store.
- Accepts `Content-Encoding: gzip` on `POST /api/manifests`.

#### Tests
- New `RegionFileTest` (5 cases): empty region, round-trip preserves
  chunk bytes + timestamps, writer produces a readable file, writer
  is deterministic across runs, region-path recognition for overworld
  and dimensions.
- `ManifestTest` gains 7 region-entry cases covering canonical JSON
  shape, round trip, merged file+region path ordering, distinct-hash
  enumeration across both kinds, total counts, duplicate-path
  rejection across kinds, and chunk-coord validation.
- New `ChunkAwareIT` integration test (3 scenarios) against a real
  Python server: proves that a one-chunk edit between commits puts
  exactly one hash in `/api/objects/missing`, that region files
  round-trip end-to-end, and that the gzip manifest path works.
- Server `test_manifests.py` gains 6 cases: region-manifest happy
  path, missing-chunk rejection, duplicate-slot rejection, unsorted-
  chunk rejection, unknown-kind rejection, and a gzip round trip.

### Changed
- `Manifest` is now a two-list record (`entries` files, `regions`
  regions) with a files-only convenience constructor preserving the
  v1.0 public API. `totalEntryCount()` added so log lines reflect the
  full entry count, not just files.
- `mod_version` → `1.1.0`; `SERVER_VERSION` → `1.1.0`.

### Out of scope for 1.1.0
Per the roadmap lock-in: launch toast, hardware upgrades, spectate
mode, branching, and headless-MC E2E test all remain dropped.
EditWorldScreen owner controls were considered "maybe" and ultimately
not included; the dashboard remains the path for routine admin actions.

### Post-release patches (still 1.1.0)
The following landed after the original 1.1.0 commit during manual
testing on the Pi. Version string stayed at 1.1.0 because the wire
protocol didn't change and these are bug-fix / hot-path tuning.

- **`ChunkNormalizer`** (`shared-world-core`): walks each chunk's NBT
  and zeros `LastUpdate` + `InhabitedTime` before hashing, then
  re-deflates at a fixed level. Without it, a do-nothing
  "load + Save & Quit" cycle re-uploaded every loaded chunk because
  Minecraft bumps those longs on every save and the resulting zlib
  output is byte-different. With it, idle saves dedup completely at
  the chunk-content layer.
- **Manifest slot-timestamp normalisation.** `ManifestBuilder` now
  always emits `t:0` in each `ChunkRef`. The .mca per-slot timestamp
  also bumps every save; freezing it in the manifest keeps unchanged
  regions byte-stable inside the manifest body.
- **Skip-POST-when-match.** `WorldSync.uploadFromDir` takes an optional
  `baseManifestHash`. If the freshly-built manifest hashes to the same
  value, it short-circuits both the `/api/objects/missing` call and
  the manifest POST entirely — every byte is already on the server.
  Wired into Save & Quit and auto-checkpoint via
  `active.metadata().last_manifest_hash()`. (Note: in practice this
  rarely fires until `level.dat` is also normalised — see v1.1.1.)
- **Server hot-path speedups.** `_valid_hash` now uses a precompiled
  regex (~10× faster on a 20k-chunk manifest), and the manifest +
  `manifest_objects` inserts are wrapped in a single
  `BEGIN IMMEDIATE`/`COMMIT` so a chunk-heavy commit doesn't fsync
  the SD card thousands of times. Cut typical manifest POST from
  ~10 s to ~2-3 s on Pi Zero W.
- **`LeaseManager` race fix.** `markDegraded` is now synchronized on
  the same monitor as `clear()` and short-circuits when `CURRENT` is
  null. Removes the "Lease: ⚠ recently lost" debug-overlay text that
  appeared after some clean commits when the heartbeat thread raced
  with the post-commit `clear()`.

---

## v1.0.0 — 2026-05-14

First named release after the MVP. The system gains real
multi-player onboarding, drift detection, post-mortem polish for the
state machine, and meaningful UX feedback for every long-running
operation. No protocol breaks vs. MVP — every change is additive on
the wire and lazily migrates state on first read.

### Added

#### Mod-set drift detection
- `ModSet` snapshot helper: sorted loaded mod IDs + canonical sha256.
- New `mod_set_hash` / `mod_set_json` columns on the server's `worlds`
  table, populated by every commit + checkpoint.
- `PreLaunchScreen` gates `joinWorld()` behind a new
  `ModSetWarningScreen` when the playing client's mods don't match the
  world's recorded set. The warning resolves mod IDs to display names
  via `ModList.get().getModContainerById(id)`.
- New `Protocol.CommitRequest.mod_set` / `Protocol.CheckpointRequest.mod_set` /
  `Protocol.WorldStatus.mod_set_hash` + `mod_set` fields.

#### Invite system
- New `world_invites` table, sha256-hashed 5-digit codes, 5-minute
  TTL, single-use, one active invite per world.
- `POST /api/worlds/<id>/invites` (owner/admin only) — generates the code.
- `POST /api/invites/redeem` (any authenticated user) — consumes the
  code and grants `player` role. 5-failure / 15-minute lockout.
- `WorldsListItem.role` + `can_invite` so the in-game browser can
  render the Invite button only on rows the caller owns.
- New `GenerateInviteScreen` (owner side, large code + countdown +
  Copy button) and `RedeemInviteScreen` (recipient side, 5-digit input,
  Enter submits).
- Dashboard world-detail page grows an Invites section with
  pending-invite table + Generate / Revoke buttons + recent-redemptions
  collapsible. Pending invite count surfaced on the dashboard headline
  strip.

#### Version pinning
- `world_versions.pinned` column + idempotent migration.
- Pin / Unpin buttons on each row in the world-detail Versions table.
  Pinned rows get a gold left border + "pinned" badge.
- `_prune_old_versions` excludes pinned rows entirely — they don't
  count toward the retention window and are never deleted.

#### External metadata directory
- New side index at `<gameDirectory>/sharedworld/worlds/<world_id>/meta.json`,
  keyed by world id rather than save-folder name.
- Survives save-folder copies (only the canonical folder surfaces in
  the Shared Worlds browser), detects orphans when a folder is deleted
  while the entry persists, gives an O(1) reverse lookup instead of
  walking `saves/*/sharedworld.json`.
- Lazy migrates from existing markers on first scan if the index is
  empty.
- All marker-write sites (`ShareWorkflow`, `SharedWorldEvents.onServerStopped`,
  `LocalUpdater.applyVersion` / `.checkoutFresh`, `RecoveryScreen`,
  `SharedWorldCommands`) now route through `ExternalMetadata.writeBoth`
  so the index stays in sync.

#### Multi-object batch PUT
- New `POST /api/objects/_batch` endpoint accepting framed binary uploads
  (32 B raw sha256 + 8 B big-endian uint64 length + N bytes payload,
  repeated). Server processes frames sequentially with the same
  hash-on-receive validation as the per-object endpoint.
- `WorldSync.uploadFromDir` batches small objects into 4 MiB chunks
  (chosen so progress callbacks fire several times per first-share
  instead of once after the whole upload completes). Files larger than
  the chunk size still ship via single PUT so they don't stall a batch.

#### Live byte progress
- Upload and download progress messages now include byte counts:
  `Uploading 7/13 · 12.3 MiB / 24.1 MiB`.
- New `ShareProgressScreen` for closed-world Share-to-Sync-Server:
  takes over from `EditWorldScreen` immediately (so vanilla's
  `LevelStorageAccess` releases cleanly), shows pulsing live status,
  and presents a manual *Continue to world list* button when done.
  Avoids the previous race where the freshly-shared world was hidden
  from `SelectWorldScreen` until the client restarted.
- New `SaveQuitOverlay` renders live upload status on top of vanilla's
  static "Saving world…" screen during Save & Quit. Implemented as a
  screen-render hook (not a screen replacement) because the client
  main thread is blocked inside `mc.clearLevel()` during the upload and
  can't accept a `setScreen` swap.

#### Lease-loss force-disconnect flow
- New `LeaseLostScreen` modal with two terminal actions:
  - *Quit — recover on next launch*: normal disconnect, server-side
    lease has already expired into DIRTY, recovery flow takes over
    on the next launch.
  - *Quit — discard local changes since drop*: also disconnects, plus
    a fire-and-forget `POST /api/worlds/<id>/recovery/discard` so the
    world returns to AVAILABLE without the user navigating the
    recovery screen on next launch.
- `LeaseStatusOverlay` grew a `ClientTickEvent` handler that fires
  `LeaseLostScreen` after a 30-second grace window (transient wifi
  blips get a chance to clear).
- `LeaseManager` records `degradedAtMillis` on the false→true edge
  and clears it on `setActive` / `clear`.

#### World-gone detach flow
- New `WorldGoneScreen`: surfaces when `PreLaunchScreen` gets a 404
  from `getWorldStatus` (admin deleted the world from the dashboard
  while a client still had it). One action — *Detach from sync* —
  removes the in-save marker + external-index entry, leaving the
  world data intact as a normal singleplayer save.

#### Server-side observability
- `/api/health` now includes `version`, `leased_count`, `dirty_count`,
  `live_bytes`, `last_commit_at`. Drives the dashboard headline strip
  and gives external uptime monitors real liveness signal.
- New dashboard backup widget on `/admin` showing newest file under
  `<data_dir>/../backups/`: relative age, size, file path. Turns
  orange at 25 hours since last backup, red at 48 hours.
- New JOIN against `users` for invite tables so the dashboard shows
  display names (`Client A clienta`) rather than bare user IDs.
- Footer shows `Shared World server v1.0.0` so "what's running?" is
  one click away from any admin page.

#### Friendlier error messages
- `SharedWorldMod.friendlyErrorMessage` classifies common `SyncException`
  status codes into human sentences (0 / 401 / 403 / 404 / 409 / 423 /
  429 / 5xx). Wired into every user-facing toast / error display that
  wasn't already going through `PreLaunchScreen.friendlyError`.

#### Integration test rig
- New `shared-world-core/src/test/java/com/sharedworld/core/integration/`
  with 23 scenarios driving a real `sync_server.py` subprocess against
  a tmpdir data directory. Covers share, commit, checkpoint, dedup,
  recovery (LEASED → DIRTY → resume), foreign-account 423,
  heartbeat-keeps-alive, recovery-discard, mod-set drift, invite mint
  + redeem + rate-limit + one-active-per-world, multi-object batch PUT
  + mixed-batch, retention pruning + GC orphan cleanup, /api/health
  enrichment, upload/download round-trip + preserve / prune semantics,
  §15 invariants (hash mismatch / stale base_version / bogus lease
  token / manifest with missing object).
- Auto-skips when Python is unavailable on PATH (CI safe).

#### Server CLI / runtime
- `sync_server.py main()` now accepts `--host` / `--port` for the
  dev launcher (defaults preserved for prod waitress).
- Flask debug mode no longer forks an auto-reloader child (clean PID
  management for the test harness).

#### UI polish
- "Redeem code" button moved to top-right of the Shared Worlds browser
  (was clipping off the left edge at narrower GUI scales).
- Per-row Invite button in the browser (visible when `can_invite`).
- Per-row download subtitle shows live byte progress while a download
  is in flight (was just "Downloading…").
- Toast quieting: the routine "Shared World — connected" success
  toast on every game launch is gone. Failure toasts (setup needed,
  auth required, token rejected, server unreachable) stay.
- Mod-name humanisation in `ModSetWarningScreen`: resolves IDs to
  display names where the mod is installed locally, falls back to the
  bare ID for entries we don't have.
- New top-of-screen red pill (`LeaseStatusOverlay`) appears only while
  the lease is degraded — quiet by default.

### Changed
- HTTP/2 already shipped in the MVP — no change here. Documented in
  handoff for the avoidance of doubt.
- `BATCH_MAX` in `WorldSync` shrunk from 32 MiB → 4 MiB so progress
  callbacks fire several times per typical first-share.
- Server `users` query and world-list now also expose role + display
  name so the dashboard and the in-game browser render attributable
  text instead of bare IDs.

### Known gaps not closed in v1
- **V4 region-aware chunking** (the big bandwidth lever for incremental
  edits) is the next major work and the headline of v2. Untouched here.
- Owner controls on `EditWorldScreen` (manage ACL / invite inline /
  checkpoint-interval slider) explicitly deferred.
- Read-only spectate mode and branching: features, not v1.
