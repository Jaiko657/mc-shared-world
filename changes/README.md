# Pending changes

One file for each pull request that players or server owners would notice.
Separate files mean that parallel work never conflicts in `CHANGELOG.md`, and
a change can't end up under a version that was already released.

Name the file after the change, such as `faster-uploads.md`:

```markdown
### Fixed

- Uploads no longer stop after three minutes.
```

The headings are `### Added`, `### Changed`, `### Fixed` and `### Removed`.
Use as many as you need. Preparing a release moves everything here into
`CHANGELOG.md` and deletes the files.
