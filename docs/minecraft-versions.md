# Minecraft versions and mod loaders

The mod is one source tree, `mod/shared-world`, built once for each target:

| Minecraft | Fabric | Forge | NeoForge |
|---|---|---|---|
| 1.20.1 | yes | yes | |
| 1.21.1 | yes | | yes |
| 1.21.11 | yes | | yes |
| 26.4.1 | yes | | yes, on a NeoForge beta |

Each jar loads only on its own Minecraft version. The sync library
(`mod/shared-world-core`) and the server don't depend on Minecraft.

People sharing a world can use different loaders, but must use the same
Minecraft version. The mod refuses a world that a newer Minecraft last saved.
Only the world's owner or a server admin can upgrade an older one, and the mod
asks them first.

## How it works

- [Stonecutter](https://stonecutter.kikugie.dev) keeps the differences between
  versions in special comments, much like `#ifdef`:

  ```java
  //? if >=1.20.3 {
  return NbtIo.readCompressed(file, NbtAccounter.unlimitedHeap());
  //?} else
  /*return NbtIo.readCompressed(file.toFile());*/
  ```

  The checked-in source is the 1.21.1 NeoForge version. Run Gradle's
  `Set active project to 1.20.1-fabric` task to edit as another target, and
  `Reset active project` before you commit.
- [Architectury Loom](https://docs.architectury.dev/loom/introduction) compiles
  for all three loaders. The separate Architectury API mod isn't used, because
  players would have to install it too, and it has no Forge version after
  1.20.4.
- From 26.1, Minecraft is no longer obfuscated. Those targets use Loom's
  `loom-no-remap` plugin, with no mappings and no remapping step.
- Where newer Minecraft only renamed something, such as `GuiGraphics` to
  `GuiGraphicsExtractor`, `mod/shared-world/stonecutter.gradle.kts` replaces the
  name for those targets, so the source needs no version comment.
- Code that differs by loader is in `platform/`: one entry class per loader,
  which passes its events to ordinary methods, and `Platform` for questions
  such as "which mods are installed".
- `mixin/` reaches private parts of vanilla screens the same way on every loader.
- The settings file and settings screen are the mod's own, since Fabric has none.

## Adding a target

1. Add it to `mod/settings.gradle.kts`.
2. Create `mod/shared-world/versions/<minecraft>-<loader>/gradle.properties`.
   Copy the closest one and change the versions.
3. Add it to `mod/targets.json`, so that the checks and releases build it, and to the
   table above.
4. Run `./gradlew :shared-world:<minecraft>-<loader>:build` and fix what no
   longer compiles, with version comments.
5. Run `./gradlew :shared-world:<minecraft>-<loader>:runClient` against a local
   server. Share a world, play it, Save & Quit, and open it from a second client.

## Where inventories are kept

A shared world must never carry the last host's inventory to the next one.
`WorldStripper` handles this, and a mistake there loses inventories.

| Minecraft | Players' files | What marks the host in `level.dat` |
|---|---|---|
| 1.20.1 to 1.21.11 | `playerdata/` | `Player`, a full copy of the host's data |
| 26.4.1 | `players/data/` | `singleplayer_uuid`, which names the host's file |

Before an upload the host's data is saved under their own ID and the mark is
removed, for both layouts. After changing this, pass a world between two
players in the real game and check both inventories.

Minecraft moves an older world to the new layout when 26.x first opens it, then
asks whether to join. If the player says no, `LeaseManager.releaseUnused` gives
the world back so that others can play.

## Running 26.x without a graphics card

Minecraft 26.4 refuses software graphics unless the game is started with
`-Drenderpearl.vulkan.allowcpudevice=true`. NeoForge also needs
`earlyWindowControl = false` in the run folder's `config/fml.toml`.

## What comes next

Nothing below has been built or tried.

| Minecraft | What would have to change |
|---|---|
| 1.21.4 to 1.21.10 | Probably little, as the code already handles the versions on either side. Worth doing only if someone asks. |
| 26.1 to 26.3 | Probably little, for the same reason. |
| 1.12 | A rewrite: Java 8, and a very different modding API. |

Sources: NeoForge's notes for
[1.21.5](https://docs.neoforged.net/primer/docs/1.21.5),
[1.21.6](https://docs.neoforged.net/primer/docs/1.21.6),
[1.21.9](https://neoforged.net/news/21.9release/) and
[26.1](https://neoforged.net/news/26.1release/), Fabric's
[26.1 porting guide](https://docs.fabricmc.net/develop/porting/), and Mojang's
[26.1 storage changes](https://www.minecraft.net/en-us/article/minecraft-26-1-snapshot-6).
