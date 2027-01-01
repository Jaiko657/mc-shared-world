### Changed

- Deploying to your own Pi no longer assumes one person's server. `deploy.ps1`
  reads the address from `.claude/deploy.psd1`, and `sw-update.sh` needs
  `SHARED_WORLD_HOSTNAME` in `/etc/default/caddy`. See `docs/deploy.md`.
- The mod and the server are now under the MIT licence.
