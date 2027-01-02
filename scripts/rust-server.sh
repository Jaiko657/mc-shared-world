#!/usr/bin/env bash
# Stands in for Python in the mod's tests, so that they play against the Rust
# server. They start the server with "python sync_server.py --port ...".
#
#   cd server-rs && cargo build --features test-hooks && cd ..
#   SHAREDWORLD_TEST_PYTHON=$PWD/scripts/rust-server.sh python3 scripts/mod_checks.py library
set -euo pipefail
shift # the .py file
case "${1:-}" in
  -* | "") set -- serve "$@" ;;
esac
here=$(dirname "$(readlink -f "$0")")
exec "${SHARED_WORLD_SERVER_BIN:-$here/../server-rs/target/debug/shared-world-server}" "$@"
