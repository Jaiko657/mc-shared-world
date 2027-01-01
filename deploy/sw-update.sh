#!/usr/bin/env bash
# Pull latest main, install Python code, stage mod-distribution files
# (jar + updates.json), reload Caddy + restart shared-world if their
# inputs changed. Idempotent — re-running is cheap.

set -euo pipefail

REPO=/srv/shared-world/repo
INSTALL=/srv/shared-world
# Outside /srv/shared-world so Caddy can read it without us punching a
# hole in the data dir's 0700 mode. World-readable; only ever holds
# public jars + update manifest.
MODDIST=/srv/sharedworld-mods
CADDYFILE=/etc/caddy/Caddyfile

red()   { printf '\033[31m%s\033[0m\n' "$*"; }
green() { printf '\033[32m%s\033[0m\n' "$*"; }
yellow(){ printf '\033[33m%s\033[0m\n' "$*"; }
step()  { printf '\n\033[1;36m== %s ==\033[0m\n' "$*"; }

if [[ $EUID -ne 0 ]]; then
    red "must be run as root (sudo bash $0)"
    exit 1
fi

# The public name is set where Caddy reads it. See docs/deploy.md.
if [[ -z ${SHARED_WORLD_HOSTNAME:-} && -r /etc/default/caddy ]]; then
    SHARED_WORLD_HOSTNAME=$(sed -nE 's/^(export )?SHARED_WORLD_HOSTNAME=["'\'']?([^"'\'' ]+).*/\2/p' /etc/default/caddy | tail -n 1)
fi
if [[ -z ${SHARED_WORLD_HOSTNAME:-} ]]; then
    red "set SHARED_WORLD_HOSTNAME in /etc/default/caddy first (see docs/deploy.md)"
    exit 1
fi

step "1. Pull repo"
sudo -u sharedworld git -C "$REPO" fetch --quiet origin
sudo -u sharedworld git -C "$REPO" reset --hard --quiet origin/main
HEAD=$(sudo -u sharedworld git -C "$REPO" rev-parse --short HEAD)
green "repo at $HEAD"

step "2. Install Python files"
install -o sharedworld -g sharedworld -m 0644 \
    "$REPO/server/sync_server.py" "$INSTALL/sync_server.py"
install -o sharedworld -g sharedworld -m 0644 \
    "$REPO/server/perf.py" "$INSTALL/perf.py"
install -o sharedworld -g sharedworld -m 0644 \
    "$REPO/server/tuning.py" "$INSTALL/tuning.py"
mkdir -p "$INSTALL/templates"
cp -f "$REPO/server/templates/"*.html "$INSTALL/templates/"
chown -R sharedworld:sharedworld "$INSTALL/templates"
chmod 0644 "$INSTALL/templates/"*.html

# Static assets (CSS + vendored htmx.min.js). Flask serves these directly
# from $INSTALL/static at /static/*. Without this copy step the dashboard
# would 404 on htmx.min.js and the live partial refreshes would silently
# stop working.
mkdir -p "$INSTALL/static"
cp -f "$REPO/server/static/"* "$INSTALL/static/"
chown -R sharedworld:sharedworld "$INSTALL/static"
chmod 0644 "$INSTALL/static/"*

step "2b. Update venv dependencies"
sudo -u sharedworld "$INSTALL/.venv/bin/pip" install --quiet --upgrade \
    -r "$REPO/server/requirements.txt"

step "3. Stage mod distribution files"
# updates.json is checked in; the jar is scp'd in by the laptop-side
# deploy step BEFORE this script runs (lives under /tmp/sharedworld-*.jar).
# Both end up under $MODDIST, served by Caddy at /mod/* (public, no auth).
install -d -o sharedworld -g sharedworld -m 0755 "$MODDIST"
# Only mods up to 1.2.0 read this copy; newer ones ask GitHub. Those players
# get their jars from here, so the notification has to open this server's page.
UPDATES_TMP=$(mktemp)
sed -E "s|^(  \"homepage\": )\".*\"|\1\"https://$SHARED_WORLD_HOSTNAME/mod/\"|" \
    "$REPO/deploy/mods/updates.json" > "$UPDATES_TMP"
install -o sharedworld -g sharedworld -m 0644 "$UPDATES_TMP" "$MODDIST/updates.json"
rm -f "$UPDATES_TMP"
# Pick up any newly-staged jar from /tmp. install -m 0644 overwrites
# atomically, which matters since Caddy may be serving a download
# concurrently.
shopt -s nullglob
JAR_COUNT=0
for jar in /tmp/sharedworld-*.jar; do
    install -o sharedworld -g sharedworld -m 0644 "$jar" "$MODDIST/$(basename "$jar")"
    JAR_COUNT=$((JAR_COUNT + 1))
    green "  staged $(basename "$jar")"
done
shopt -u nullglob
if [[ $JAR_COUNT -eq 0 ]]; then
    yellow "  no new jar in /tmp/ — existing $MODDIST untouched"
fi

# Prune legacy-naming jars (pre-1.1.2-renaming the build artefact was
# sharedworld-<ver>.jar; current convention is
# sharedworld-<ver>-<loader>-<mc>.jar so the file dropped into mods/
# carries its loader + MC version on the tin). Anything matching the
# old short form gets pulled out of the public download list so the
# index page only advertises the canonical names.
shopt -s nullglob
for legacy in "$MODDIST"/sharedworld-*.jar; do
    legacy_name=$(basename "$legacy")
    if [[ $legacy_name =~ ^sharedworld-[0-9]+\.[0-9]+\.[0-9]+\.jar$ ]]; then
        rm -f "$legacy"
        yellow "  pruned legacy-named jar $legacy_name"
    fi
done
shopt -u nullglob

ls -1 "$MODDIST" | sed 's/^/  /'

step "3b. Regenerate /mod/ index.html"
# The update notification in mods up to 1.2.0 opens https://…/mod/ (see
# step 3), so we need a real document at that path. Regenerate from the jars
# actually present in $MODDIST so the file can't drift out of sync.
INDEX_TMP=$(mktemp)
{
    echo '<!doctype html>'
    echo '<html lang="en"><head>'
    echo '<meta charset="utf-8">'
    echo '<title>Shared World — Mod Downloads</title>'
    echo '<style>'
    echo 'body{font-family:system-ui,-apple-system,sans-serif;max-width:640px;margin:3em auto;padding:0 1.2em;color:#222;line-height:1.5}'
    echo 'h1{margin-bottom:.2em}'
    echo '.subtitle{color:#666;margin-top:0}'
    echo 'ul{padding-left:1.2em}li{margin:.4em 0}'
    echo 'a{color:#0a7}a:hover{text-decoration:underline}'
    echo '.latest{font-weight:bold}'
    echo '.muted{color:#888;font-size:.9em}'
    echo '</style></head><body>'
    echo '<h1>Shared World</h1>'
    echo '<p class="subtitle">Mod jar downloads.</p>'
    echo '<p>Drop the latest jar for your mod loader and Minecraft version into your Minecraft instance'\''s <code>mods/</code> folder. The Fabric version also needs Fabric API.</p>'
    echo '<ul>'
    latest=""
    for jar in $(cd "$MODDIST" && ls -1 sharedworld-*.jar 2>/dev/null | sort -V -r); do
        # sharedworld-<version>-<loader>-<minecraft>.jar, newest version first.
        version=$(cut -d- -f2 <<< "$jar")
        latest=${latest:-$version}
        if [[ $version == "$latest" ]]; then
            echo "<li class=\"latest\"><a href=\"$jar\">$jar</a> &mdash; latest</li>"
        else
            echo "<li><a href=\"$jar\">$jar</a></li>"
        fi
    done
    echo '</ul>'
    echo '</body></html>'
} > "$INDEX_TMP"
install -o sharedworld -g sharedworld -m 0644 "$INDEX_TMP" "$MODDIST/index.html"
rm -f "$INDEX_TMP"
green "  index.html regenerated"

step "4. Reconcile Caddyfile"
CADDY_CHANGED=0
if ! diff -q "$REPO/deploy/Caddyfile" "$CADDYFILE" >/dev/null 2>&1; then
    cp -a "$CADDYFILE" "${CADDYFILE}.bak.$(date +%s)" || true
    install -m 0644 "$REPO/deploy/Caddyfile" "$CADDYFILE"
    CADDY_CHANGED=1
    green "  Caddyfile updated"
else
    green "  Caddyfile unchanged"
fi

if (( CADDY_CHANGED )); then
    SHARED_WORLD_HOSTNAME="$SHARED_WORLD_HOSTNAME" \
        /usr/bin/caddy validate --config "$CADDYFILE" --adapter caddyfile 2>&1 | tail -2
    systemctl reload caddy && green "  caddy reloaded" || {
        red "  caddy reload failed — check journalctl -u caddy"
        exit 1
    }
fi

step "5. Restart shared-world"
systemctl restart shared-world
sleep 3
if ! systemctl is-active --quiet shared-world; then
    red "shared-world failed to start; journal tail:"
    journalctl -u shared-world -n 30 --no-pager
    exit 1
fi
green "shared-world running"

step "6. Smoke check (Waitress bind has up to ~10s of slack on Pi Zero)"
ok=0
for attempt in 1 2 3 4 5 6; do
    if out=$(curl -fsS -m 3 http://127.0.0.1:5000/api/health 2>/dev/null); then
        echo "$out" | head -c 300
        echo
        ok=1
        break
    fi
    sleep 2
done
if [[ $ok -eq 0 ]]; then
    yellow "internal smoke-check did not respond within ~12s; the external"
    yellow "  https://… check from the laptop side is more reliable here."
fi

green ""
green "update complete. repo HEAD: $HEAD"
