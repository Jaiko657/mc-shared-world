#requires -Version 5.1
<#
.SYNOPSIS
    One-shot Windows-side deploy for the Shared World mod + sync server.

.DESCRIPTION
    Builds the mod jar, ships it to the Pi alongside the latest
    sw-update.sh, runs the Pi-side updater as root using the password
    in .claude/pass (piped via stdin), and curls /api/health to
    verify. Everything in a single Run.

    Steps in order:
      1. Sanity-check (repo root, password file, ssh key, optional
         git-clean warning).
      2. Rebuild the mod (skippable with -SkipBuild).
      3. scp the jar + sw-update.sh to /tmp on the Pi.
      4. ssh into the Pi; pipe the sudo password to stdin so
         sw-update.sh can call `sudo -S -p ''` non-interactively.
      5. curl https://<host>/api/health to confirm the server is up.

.PARAMETER SkipBuild
    Skip the gradle build step. Useful when iterating on Pi-side
    things and the jar hasn't changed.

.PARAMETER SkipPush
    Skip `git push`. By default the script reminds you (without
    blocking) if HEAD isn't yet on origin/main — the Pi pulls from
    GitHub, so an unpushed commit won't deploy.

.PARAMETER PiHost
    SSH user@host. Defaults to PiHost in .claude/deploy.psd1.

.PARAMETER KeyFile
    SSH private key path. Defaults to ~/.ssh/sharedworld_deploy.

.PARAMETER PassFile
    File containing the sudo password (single line). Defaults to
    .claude/pass under the repo root. Ignored by git (.gitignore
    covers .claude/).

.PARAMETER Hostname
    Public DNS name to curl for the post-deploy health check.
    Defaults to Hostname in .claude/deploy.psd1.

.EXAMPLE
    .\deploy.ps1
    Full build + ship + verify.

.EXAMPLE
    .\deploy.ps1 -SkipBuild
    Reuse the existing jar, just ship + run the updater.
#>
[CmdletBinding()]
param(
    [switch]$SkipBuild,
    [switch]$SkipPush,
    [string]$PiHost,
    [string]$KeyFile  = "$env:USERPROFILE\.ssh\sharedworld_deploy",
    [string]$PassFile = "$PSScriptRoot\.claude\pass",
    [string]$Hostname
)

# Stop on the first uncaught error rather than ploughing on.
$ErrorActionPreference = "Stop"

# --- helpers ---------------------------------------------------------------
function Step ($n, $msg)  { Write-Host "`n== $n. $msg ==" -ForegroundColor Cyan }
function Ok    ($msg)     { Write-Host "  $msg"          -ForegroundColor Green }
function Warn  ($msg)     { Write-Host "  $msg"          -ForegroundColor Yellow }
function Fail  ($msg)     { Write-Host "  $msg"          -ForegroundColor Red; exit 1 }

# Run an external command, fail if its exit code is non-zero. PowerShell's
# default behaviour is to keep going after a native command failure; this
# wrapper makes the script halt on real failures.
function Invoke-OrDie {
    param([string]$Description, [scriptblock]$Block)
    & $Block
    if ($LASTEXITCODE -ne 0) {
        Fail "$Description failed (exit $LASTEXITCODE)"
    }
}

# --- 1. sanity --------------------------------------------------------------
Step 1 "Sanity checks"

Set-Location $PSScriptRoot
if (-not (Test-Path "$PSScriptRoot\.git")) {
    Fail "$PSScriptRoot does not look like the repo root (.git missing)"
}
# Your own addresses stay out of git. See docs/deploy.md.
$SettingsFile = "$PSScriptRoot\.claude\deploy.psd1"
if (Test-Path $SettingsFile) {
    $Settings = Import-PowerShellDataFile $SettingsFile
    if (-not $PiHost)   { $PiHost   = $Settings.PiHost }
    if (-not $Hostname) { $Hostname = $Settings.Hostname }
}
if (-not $PiHost -or -not $Hostname) {
    Fail "set PiHost and Hostname in $SettingsFile (see docs/deploy.md)"
}
if (-not (Test-Path $PassFile))  { Fail "password file missing: $PassFile" }
if (-not (Test-Path $KeyFile))   { Fail "ssh key missing: $KeyFile" }
Ok "repo root, key file, password file all present"

# The Pi runs origin/main, so a mod built from another branch wouldn't match it.
$branch = & git rev-parse --abbrev-ref HEAD
if ($branch -ne "main") {
    Fail "on branch '$branch', but the Pi runs main: git switch main, git pull, then try again"
}

$dirty = (& git status --porcelain) -join "`n"
if ($dirty) {
    Warn "working tree has uncommitted changes — the Pi pulls from origin/main, so any unpushed work WON'T be deployed:"
    Write-Host $dirty -ForegroundColor DarkYellow
}

if (-not $SkipPush) {
    $ahead = (& git rev-list --count "@{u}..HEAD") 2>$null
    if ($LASTEXITCODE -ne 0) {
        Warn "no upstream tracking branch — skipping push check"
    } elseif ([int]$ahead -gt 0) {
        Warn "$ahead local commit(s) ahead of origin — pushing first"
        Invoke-OrDie "git push" { & git push }
        Ok "pushed"
    } else {
        Ok "origin/main is up to date"
    }
}

# --- 2. build ---------------------------------------------------------------
$JarDir = "$PSScriptRoot\mod\build\jars"

if ($SkipBuild) {
    Step 2 "Build (skipped)"
} else {
    Step 2 "Build mod jars"
    # Old versions would otherwise be shipped again.
    if (Test-Path $JarDir) { Remove-Item "$JarDir\*.jar" }
    Push-Location "$PSScriptRoot\mod"
    try {
        Invoke-OrDie "gradle build" {
            & ".\gradlew.bat" ":shared-world:buildAll" "-x" "test" "--console=plain"
        }
    } finally {
        Pop-Location
    }
}

# One jar for each Minecraft version and mod loader.
$Jars = @(Get-ChildItem -Path $JarDir -Filter "sharedworld-*.jar" -ErrorAction SilentlyContinue)
if (-not $Jars) { Fail "no sharedworld-*.jar found in $JarDir" }
foreach ($Jar in $Jars) {
    Ok "jar: $($Jar.Name) ($([math]::Round($Jar.Length / 1KB)) KB, $($Jar.LastWriteTime))"
}

# --- 3. scp -----------------------------------------------------------------
Step 3 "scp artefacts to Pi /tmp"
foreach ($Jar in $Jars) {
    Invoke-OrDie "scp jar" {
        & scp -i $KeyFile -o IdentitiesOnly=yes -q $Jar.FullName "${PiHost}:/tmp/$($Jar.Name)"
    }
    Ok "  $($Jar.Name)"
}
Invoke-OrDie "scp sw-update.sh" {
    & scp -i $KeyFile -o IdentitiesOnly=yes -q "$PSScriptRoot\deploy\sw-update.sh" "${PiHost}:/tmp/sw-update.sh"
}
Ok "  sw-update.sh"

# --- 4. remote update ------------------------------------------------------
Step 4 "Run sw-update.sh on Pi (sudo via piped password)"
# Read password as a single trimmed line; pipe to ssh's stdin so sudo -S
# reads it. Native pipelines in PowerShell 7 forward bytes faithfully;
# for PowerShell 5 ASCII passwords also forward fine.
$pw = (Get-Content -Raw -Encoding UTF8 $PassFile).Trim()
$pw | & ssh -i $KeyFile -o IdentitiesOnly=yes $PiHost "sudo -S -p '' bash /tmp/sw-update.sh"
if ($LASTEXITCODE -ne 0) { Fail "remote sw-update.sh failed (exit $LASTEXITCODE)" }

# --- 5. verify --------------------------------------------------------------
Step 5 "External health check"
# Pi takes a few seconds to bind 5000 after restart; retry briefly.
$health = $null
for ($i = 0; $i -lt 6; $i++) {
    try {
        $health = Invoke-RestMethod -Uri "https://$Hostname/api/health" -TimeoutSec 5
        break
    } catch {
        Start-Sleep -Seconds 2
    }
}
if (-not $health) { Fail "health check did not return 200 after 12s" }
Ok ("server v{0} · live_bytes={1:N0} · last_commit_at={2}" -f `
    $health.version, $health.live_bytes, $health.last_commit_at)

Step 6 "Mod-update endpoint"
try {
    $updates = Invoke-RestMethod -Uri "https://$Hostname/mod/updates.json" -TimeoutSec 5
    $latest = $updates.promos.'1.21.1-latest'
    Ok "updates.json reachable; latest = $latest"
} catch {
    Warn "updates.json fetch failed: $($_.Exception.Message)"
}

Write-Host "`nDeploy complete." -ForegroundColor Green
