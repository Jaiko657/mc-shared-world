### Changed

- Saves upload much less. Mobs, dropped items and villager sites are now sent
  by chunk, as blocks already were, instead of as whole files.
- Saves no longer send the list of every chunk in the world each time, only
  what changed in it. This needs the new server as well, and the new
  `deploy/Caddyfile` if you use it. The first save after
  starting the game still sends the full list, unless the world was just
  downloaded.
