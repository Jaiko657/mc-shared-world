//! Worlds, who may play them, leases, saves and invites.

use std::collections::{BTreeSet, HashMap};

use rusqlite::{Connection, params};
use serde_json::{Value, json};

use crate::db::{self, Json, audit, number, text};
use crate::http::{NOT_FOUND, Req, Resp};
use crate::perf::span;
use crate::util::{self, Hash, hash_token};
use crate::{App, Fail, Result, abort, lock, log};

// ------------------------------------------------------------ API versions --
//
// The mod names the API version it was built for in the X-Shared-World-Api
// header of every request, and the server answers in that version. Mods up to
// 1.2.0 don't send it: they speak version 1. See "API versions" in
// server/sync_server.py for when a change needs a new one, and change both.

/// Each version that the server speaks, with the first mod release that did.
const API_VERSIONS: [(i64, &str); 2] = [(1, "1.0.0"), (2, "2.0.0")];
pub const OLDEST_API: i64 = API_VERSIONS[0].0;
pub const NEWEST_API: i64 = API_VERSIONS[API_VERSIONS.len() - 1].0;
/// The versions that a world can need. 2: everyone has to say what their game
/// has, so nobody can open the world without the mods it needs.
const WORLD_APIS: [i64; 2] = [1, 2];
pub const NEWEST_WORLD_API: i64 = WORLD_APIS[WORLD_APIS.len() - 1];

pub fn said_api(req: &Req) -> Option<i64> {
    req.header("x-shared-world-api")?.trim().parse::<i64>().ok().map(|v| v.max(1))
}

/// The API version that the mod making this request speaks. The first release
/// with version 2 didn't name it, but did send its game.
fn caller_api(req: &Req, game: Option<&Json>) -> i64 {
    said_api(req).unwrap_or(if game.is_some() { 2 } else { 1 })
}

pub fn api_of(needs: Option<&Json>) -> i64 {
    needs.and_then(|n| number(n, "api")).filter(|&v| v != 0).unwrap_or(1)
}

/// The newest version a world can need that both sides know.
fn latest_world_api(caller: i64) -> i64 {
    WORLD_APIS.into_iter().filter(|&v| v <= caller.max(1)).max().unwrap()
}

/// The mod release a player needs to play a world that needs `api`.
pub fn mod_for(api: i64) -> Option<&'static str> {
    API_VERSIONS.iter().find(|(v, _)| *v == api).map(|(_, name)| *name)
}

fn refuse_if_too_old(api: i64, caller: i64) -> Result<()> {
    if api > NEWEST_API {
        return abort(412, "This world was saved with a newer server. Its server needs updating.");
    }
    if caller < api {
        // Mods up to 1.2.0 show this on a single line, and cut off more than
        // about 40 letters.
        return abort(412, format!("Install Shared World {} or newer", mod_for(api).unwrap_or("?")));
    }
    Ok(())
}

/// So that an owner can see who would have to update.
pub fn remember_api(db: &Connection, user: Option<&str>, api: i64) -> Result<()> {
    if let Some(user) = user {
        db::run(db, "UPDATE users SET mod_api = ?1 WHERE user_id = ?2 AND mod_api IS NOT ?1", (api, user))?;
    }
    Ok(())
}

// ------------------------------------------------------------ small helpers --

fn world_row(db: &Connection, world: &str) -> Result<Json> {
    db::row(db, "SELECT * FROM worlds WHERE world_id = ?", [world])?.ok_or_else(|| Fail::Http(404, NOT_FOUND.into()))
}

/// A whole number out of JSON, as forgiving as Python's `int()`. Nothing, 0
/// and empty values give None.
fn whole_number(body: &Json, name: &str) -> Result<Option<i64>> {
    let n = match body.get(name) {
        None | Some(Value::Null | Value::Bool(false)) => return Ok(None),
        Some(Value::Bool(true)) => Some(1),
        Some(Value::Number(n)) => n.as_i64().or_else(|| n.as_f64().map(|f| f as i64)),
        Some(Value::String(s)) if s.is_empty() => return Ok(None),
        Some(Value::String(s)) => s.trim().parse().ok(),
        Some(_) => None,
    };
    match n {
        Some(n) => Ok(Some(n).filter(|&n| n != 0)),
        None => abort(400, format!("{name} must be an integer")),
    }
}

fn truthy(body: &Json, name: &str) -> bool {
    match body.get(name) {
        None | Some(Value::Null) => false,
        Some(Value::Bool(b)) => *b,
        Some(Value::Number(n)) => n.as_f64() != Some(0.0),
        Some(Value::String(s)) => !s.is_empty(),
        Some(Value::Array(a)) => !a.is_empty(),
        Some(Value::Object(o)) => !o.is_empty(),
    }
}

fn nonempty<'a>(body: &'a Json, name: &str) -> Option<&'a str> {
    text(body, name).filter(|s| !s.is_empty())
}

pub fn parse_object(json: Option<&str>) -> Option<Json> {
    serde_json::from_str(json?).ok()
}

pub fn is_admin(db: &Connection, user: &str) -> Result<bool> {
    db::exists(db, "SELECT 1 FROM users WHERE user_id = ? AND is_admin <> 0", [user])
}

fn role(db: &Connection, world: &str, user: &str) -> Result<Option<String>> {
    db::value(db, "SELECT role FROM world_acl WHERE world_id = ? AND user_id = ?", (world, user))
}

/// Refuses callers without any role on the world, except admins. While no users
/// are registered, everyone may do everything.
fn require_access(db: &Connection, req: &Req, world: &str) -> Result<()> {
    match req.user_id() {
        Some(user) if !is_admin(db, user)? && role(db, world, user)?.is_none() => abort(403, "no access to this world"),
        _ => Ok(()),
    }
}

/// True for the world's owner, admins, and everyone if there are no users.
fn owns(db: &Connection, req: &Req, world: &str) -> Result<bool> {
    Ok(match req.user_id() {
        Some(user) => is_admin(db, user)? || role(db, world, user)?.as_deref() == Some("owner"),
        None => true,
    })
}

pub fn require_admin(app: &App, req: &Req) -> Result<()> {
    match req.user_id() {
        Some(user) if !is_admin(&*app.db()?, user)? => abort(403, "admin access required"),
        _ => Ok(()),
    }
}

/// Who is asking. With users registered that is whoever the token belongs to,
/// whatever the body says.
fn actor(req: &Req, body: &Json) -> Result<(String, String)> {
    if let Some(user) = &req.user {
        return Ok(user.clone());
    }
    let Some(account) = nonempty(body, "account") else { return abort(400, "account required") };
    Ok((account.into(), nonempty(body, "display_name").unwrap_or(account).into()))
}

/// What a cleared lease looks like, for an UPDATE.
pub const NO_LEASE: &str = "lease_owner_account = NULL, lease_owner_display_name = NULL, lease_token_hash = NULL, \
                            lease_expires_at = NULL, agreed_heartbeat_seconds = NULL, agreed_lease_seconds = NULL";
pub const NO_RECOVERY: &str = "recovery_owner_account = NULL, recovery_owner_display = NULL, \
                               recovery_started_at = NULL, dirty_expires_at = NULL";
pub const NO_CHECKPOINT: &str = "checkpoint_manifest_hash = NULL, checkpoint_at = NULL, checkpoint_by = NULL";

/// Moves a world on when its time is up:
///
/// - LEASED to DIRTY: the lease ran out before a save. Its holder has unsaved
///   changes, and only they can take the world until those are dealt with.
/// - LEASED to AVAILABLE: the same, but the holder never checked in, so they
///   never opened the world.
/// - DIRTY to AVAILABLE: the time limit for that passed, if the world has one.
pub fn lazy_transition(db: &Connection, world: &str) -> Result<()> {
    let now = util::now();
    let Some(row) = db::row(
        db,
        "SELECT state, lease_unconfirmed, lease_owner_account, lease_owner_display_name FROM worlds \
          WHERE world_id = ?1 AND ((state IN ('LEASED', 'UPLOADING') AND COALESCE(lease_expires_at, 0) < ?2) \
                                   OR (state = 'DIRTY' AND dirty_expires_at < ?2))",
        (world, now),
    )?
    else {
        return Ok(());
    };
    let owner = text(&row, "lease_owner_account");
    let state = text(&row, "state").unwrap_or_default();
    // Each UPDATE checks the time again: another request may have renewed the
    // lease since.
    db::write(db, || {
        if state == "LEASED" && number(&row, "lease_unconfirmed") != Some(0) {
            let sql = format!(
                "UPDATE worlds SET state = 'AVAILABLE', {NO_LEASE}, lease_unconfirmed = 0, updated_at = ?1 \
                  WHERE world_id = ?2 AND state = 'LEASED' AND lease_unconfirmed = 1 \
                    AND COALESCE(lease_expires_at, 0) < ?1"
            );
            if db::run(db, &sql, (now, world))? == 1 {
                audit(db, Some(world), owner, "unused_lease_expired", None)?;
            }
        } else if state != "DIRTY" {
            let sql = format!(
                "UPDATE worlds SET state = 'DIRTY', recovery_owner_account = lease_owner_account, \
                        recovery_owner_display = lease_owner_display_name, recovery_started_at = ?1, \
                        dirty_expires_at = CASE WHEN dirty_max_seconds > 0 THEN ?1 + dirty_max_seconds END, \
                        {NO_LEASE}, updated_at = ?1 \
                  WHERE world_id = ?2 AND state IN ('LEASED', 'UPLOADING') AND COALESCE(lease_expires_at, 0) < ?1"
            );
            if db::run(db, &sql, (now, world))? == 1 {
                let detail = json!({"owner_display": row["lease_owner_display_name"]});
                audit(db, Some(world), owner, "lease_expired_to_dirty", Some(detail))?;
                log!("INFO", "world {world}: lease expired -> DIRTY (owner={})", owner.unwrap_or("?"));
            }
        } else {
            let sql = format!(
                "UPDATE worlds SET state = 'AVAILABLE', {NO_RECOVERY}, updated_at = ?1 \
                  WHERE world_id = ?2 AND state = 'DIRTY' AND dirty_expires_at < ?1"
            );
            if db::run(db, &sql, (now, world))? == 1 {
                audit(db, Some(world), None, "dirty_expired_to_available", None)?;
                log!("INFO", "world {world}: dirty window elapsed -> AVAILABLE");
            }
        }
        Ok(())
    })
}

pub fn transition_all(db: &Connection) -> Result<()> {
    for row in db::rows(
        db,
        "SELECT world_id FROM worlds WHERE (state IN ('LEASED', 'UPLOADING') AND COALESCE(lease_expires_at, 0) < ?1) \
                                        OR (state = 'DIRTY' AND dirty_expires_at < ?1)",
        [util::now()],
    )? {
        lazy_transition(db, text(&row, "world_id").unwrap_or_default())?;
    }
    Ok(())
}

// ---------------------------------------------------- keeping worlds intact --
//
// Minecraft deletes everything it doesn't know when it opens a world, and
// upgrades a world from an older version for good. Either would then reach
// everyone at the next save. So a player only gets the lease if their game has
// the mods the world needs, in the same Minecraft version. The world's owner
// and server admins may play it with anything, and that is how the needs change.

fn normalise_game(raw: Option<&Value>) -> Option<Json> {
    let raw = raw?.as_object()?;
    let data_version = number(raw, "data_version")?;
    let mods: BTreeSet<String> = lowercase_names(raw.get("mods")?.as_array()?);
    let version = text(raw, "version").unwrap_or("");
    json!({"mods": mods, "data_version": data_version, "version": version}).as_object().cloned()
}

fn lowercase_names(names: &[Value]) -> BTreeSet<String> {
    names.iter().filter_map(Value::as_str).filter(|s| !s.is_empty()).map(str::to_lowercase).collect()
}

/// A list of mods as (JSON, hash), or nothing if there are none, so that what
/// was known before stays. The hash matches ModSet.current() in the mod.
fn normalise_mod_set(raw: Option<&Value>) -> Option<(String, String)> {
    let ids = lowercase_names(raw?.as_array()?);
    if ids.is_empty() {
        return None;
    }
    let joined = ids.iter().map(String::as_str).collect::<Vec<_>>().join("\n");
    Some((json!(ids).to_string(), hash_token(&joined)))
}

pub fn world_needs(db: &Connection, world: &str) -> Result<Option<String>> {
    db::value(
        db,
        "SELECT v.needs_json FROM worlds w JOIN world_versions v \
             ON v.world_id = w.world_id AND v.version = w.current_version WHERE w.world_id = ?",
        [world],
    )
}

/// What the world will need once this session is saved, as JSON. Refuses if the
/// session would damage the world.
///
/// `resumes` means that the client only uploads what an earlier session left
/// behind. That never gets refused, or the changes would be stuck. `wanted_api`
/// is the API version that the player wants the world to need from now on. It
/// only counts if they may change what the world needs.
fn needs_after_session(
    db: &Connection,
    req: &Req,
    world: &Json,
    game: Option<&Json>,
    resumes: bool,
    wanted_api: i64,
) -> Result<Option<String>> {
    let id = text(world, "world_id").unwrap_or_default();
    let current = world_needs(db, id)?;
    // An earlier session of the same player that wasn't saved.
    let unfinished = matches!(text(world, "state"), Some("DIRTY" | "LEASED"));
    let from_lease = text(world, "lease_needs_json").filter(|n| unfinished && !n.is_empty()).map(str::to_owned);
    let before = from_lease.or_else(|| current.clone());
    if resumes && unfinished {
        return Ok(before);
    }
    let before_api = api_of(parse_object(before.as_deref()).as_ref());
    if !resumes && !(unfinished && game.is_none()) {
        refuse_if_too_old(before_api, caller_api(req, game))?;
    }
    if owns(db, req, id)? {
        let Some(game) = game else { return Ok(before) };
        let mut needs = game.clone();
        needs.insert("api".into(), before_api.max(wanted_api).into());
        return Ok(Some(Value::Object(needs).to_string()));
    }
    let Some(mut needs) = parse_object(current.as_deref()) else { return Ok(current) };
    if resumes {
        return Ok(current);
    }
    let Some(game) = game else { return Ok(before) };
    if number(game, "data_version") != number(&needs, "data_version") {
        return abort(
            412,
            format!(
                "This world needs Minecraft {}. Only its owner or a server admin can change that.",
                nonempty(&needs, "version").unwrap_or("in another version")
            ),
        );
    }
    let names = |of: &Json| lowercase_names(of.get("mods").and_then(Value::as_array).map_or(&[], Vec::as_slice));
    let (has, wanted) = (names(game), names(&needs));
    let missing: Vec<&str> = wanted.difference(&has).map(String::as_str).collect();
    if !missing.is_empty() {
        return abort(
            412,
            format!(
                "This world needs mods you don't have: {}. Only its owner or a server admin can play without them.",
                missing.join(", ")
            ),
        );
    }
    let extra: Vec<&String> = has.difference(&wanted).collect();
    needs.remove("extra");
    if !extra.is_empty() {
        needs.insert("extra".into(), json!(extra));
    }
    Ok(Some(Value::Object(needs).to_string()))
}

// ------------------------------------------------- list, create and status --

pub fn health(app: &App, req: &mut Req) -> Result<Resp> {
    let db = app.db()?;
    let auth_required = db::exists(&db, "SELECT 1 FROM users", ())?;
    // Say who the caller is if they sent a token, but don't insist on one.
    let user = if auth_required { crate::routes::bearer_user(&db, req)? } else { None };
    let count =
        |states: &str| db::value::<i64>(&db, &format!("SELECT COUNT(*) FROM worlds WHERE state IN ({states})"), ());
    let live_bytes = lock(&app.index).bytes;
    Ok(Resp::json(&json!({
        "ok": true,
        "version": crate::VERSION,
        "oldest_api": OLDEST_API,
        "newest_api": NEWEST_API,
        "data_dir": app.cfg.data.to_string_lossy(),
        "auth_required": auth_required,
        "user_id": user.as_ref().and_then(|u| text(u, "user_id")),
        "user_display": user.as_ref().and_then(|u| text(u, "display_name")),
        "leased_count": count("'LEASED', 'UPLOADING', 'COMMITTING'")?,
        "dirty_count": count("'DIRTY'")?,
        "live_bytes": live_bytes,
        "last_commit_at": db::value::<i64>(&db, "SELECT MAX(created_at) FROM world_versions", ())?,
        // How many uploads or downloads the mod should run at once.
        "parallel_transfers": app.cfg.parallel_transfers,
    })))
}

pub fn list(app: &App, req: &mut Req) -> Result<Resp> {
    let db = app.db()?;
    transition_all(&db)?;
    let user = req.user_id();
    let sees_all = match user {
        Some(user) => is_admin(&db, user)?,
        None => true,
    };
    let mut worlds = db::rows(
        &db,
        "SELECT w.world_id, w.display_name, w.current_version, w.current_manifest_hash, w.state, \
                w.lease_owner_display_name, w.lease_expires_at, w.recovery_owner_display, w.recovery_started_at, \
                w.dirty_expires_at, a.role AS role, v.needs_json \
           FROM worlds w \
           LEFT JOIN world_versions v ON v.world_id = w.world_id AND v.version = w.current_version \
           LEFT JOIN world_acl a ON a.world_id = w.world_id AND a.user_id = ?1 \
          WHERE ?2 OR a.role IS NOT NULL \
          ORDER BY w.display_name",
        (user.unwrap_or(""), sees_all),
    )?;
    for world in &mut worlds {
        let needs = world.remove("needs_json");
        let api = api_of(parse_object(needs.as_ref().and_then(Value::as_str)).as_ref());
        // Whether the mod shows the "Invite…" button.
        let can_invite = sees_all || text(world, "role") == Some("owner");
        world.insert("api".into(), api.into());
        world.insert("api_mod".into(), mod_for(api).into());
        world.insert("can_invite".into(), can_invite.into());
    }
    Ok(Resp::json(&json!({ "worlds": worlds })))
}

pub fn create(app: &App, req: &mut Req) -> Result<Resp> {
    let body = req.json(false)?;
    let Some(name) = nonempty(&body, "display_name") else { return abort(400, "display_name required") };
    // How long unsaved changes keep others out. 0 means until they are dealt with.
    let dirty_max = whole_number(&body, "dirty_max_seconds")?.unwrap_or(0);
    if dirty_max < 0 {
        return abort(400, "dirty_max_seconds must be >= 0");
    }
    let world = util::random_token::<12>();
    let now = util::now();
    let creator = req.user_id();
    let db = app.db()?;
    db::write(&db, || {
        db::run(
            &db,
            "INSERT INTO worlds (world_id, display_name, current_version, current_manifest_hash, state, \
                                 lease_sequence, dirty_max_seconds, created_at, updated_at) \
             VALUES (?1, ?2, 0, '', 'AVAILABLE', 0, ?3, ?4, ?4)",
            (&world, name, dirty_max, now),
        )?;
        if let Some(creator) = creator {
            db::run(
                &db,
                "INSERT INTO world_acl (world_id, user_id, role, granted_at, granted_by) \
                 VALUES (?1, ?2, 'owner', ?3, ?2) ON CONFLICT(world_id, user_id) DO NOTHING",
                (&world, creator, now),
            )?;
        }
        let detail = json!({"display_name": name, "dirty_max_seconds": dirty_max, "owner": creator});
        audit(&db, Some(&world), creator, "world_created", Some(detail))
    })?;
    Ok(Resp::json(&json!({"world_id": world, "display_name": name, "dirty_max_seconds": dirty_max})))
}

pub fn status(app: &App, req: &mut Req) -> Result<Resp> {
    let id = &req.args[0];
    let db = app.db()?;
    require_access(&db, req, id)?;
    lazy_transition(&db, id)?;
    let mut out = world_row(&db, id)?;
    let mod_set = out.remove("mod_set_json");
    let mod_set = mod_set.as_ref().and_then(Value::as_str).and_then(|s| serde_json::from_str(s).ok());
    out.insert("mod_set".into(), mod_set.unwrap_or(Value::Null));
    out.remove("lease_needs_json");

    let mut needs = parse_object(world_needs(&db, id)?.as_deref());
    let api = api_of(needs.as_ref());
    if let Some(needs) = &mut needs {
        needs.remove("api");
    }
    out.insert("needs".into(), needs.map_or(Value::Null, Value::Object));
    let can_change = owns(&db, req, id)?;
    out.insert("can_change_needs".into(), can_change.into());
    let said = said_api(req);
    if said.is_none() && api > 2 {
        // A mod that can't tell its player why it can't open the world. With
        // version 2 it may still be one that can, so acquiring decides.
        refuse_if_too_old(api, 1)?;
    }
    out.insert("api".into(), api.into());
    out.insert("api_mod".into(), mod_for(api).into());
    let latest = latest_world_api(said.unwrap_or(1));
    if latest > api && can_change {
        out.insert("api_update".into(), latest.into());
        // Players who weren't seen with a mod that speaks it.
        let players = db::rows(
            &db,
            "SELECT COALESCE(u.display_name, u.user_id) AS name FROM world_acl a JOIN users u ON u.user_id = a.user_id \
              WHERE a.world_id = ? AND u.user_id IS NOT ? AND COALESCE(u.mod_api, 0) < ? ORDER BY name",
            (id, req.user_id(), latest),
        )?;
        let names: Vec<Value> = players.into_iter().filter_map(|mut p| p.remove("name")).collect();
        out.insert("players_to_update".into(), names.into());
    }
    // Pinned versions outlive older ones, so they don't count.
    let oldest: Option<i64> =
        db::value(&db, "SELECT MIN(version) FROM world_versions WHERE world_id = ? AND pinned = 0", [id])?;
    out.insert("oldest_version".into(), oldest.into());
    Ok(Resp::json(&out))
}

pub fn manifest(app: &App, req: &mut Req) -> Result<Resp> {
    let id = &req.args[0];
    let db = app.db()?;
    require_access(&db, req, id)?;
    let found: Option<String> = db::value(
        &db,
        "SELECT manifest_hash FROM world_versions WHERE world_id = ? ORDER BY version DESC LIMIT 1",
        [id],
    )?;
    match found {
        Some(hash) => Ok(Resp::json(&json!({ "manifest_hash": hash }))),
        None => abort(404, "no versions yet"),
    }
}

pub fn versions(app: &App, req: &mut Req) -> Result<Resp> {
    let id = &req.args[0];
    let db = app.db()?;
    require_access(&db, req, id)?;
    let versions = db::rows(
        &db,
        "SELECT version, manifest_hash, created_by, created_at, total_size_bytes FROM world_versions \
          WHERE world_id = ? ORDER BY version DESC",
        [id],
    )?;
    Ok(Resp::json(&json!({ "versions": versions })))
}

// ------------------------------------------------------------------ leases --

pub fn acquire(app: &App, req: &mut Req) -> Result<Resp> {
    let body = req.json(false)?;
    let id = &req.args[0];
    let db = app.db()?;
    require_access(&db, req, id)?;
    let (account, display) = actor(req, &body)?;
    let base = body.get("base_version").filter(|v| !v.is_null());
    let confirms = truthy(&body, "confirms");
    let requested_at = number(&body, "requested_at_ms");
    let game = normalise_game(body.get("game"));
    let resumes = truthy(&body, "resumes");
    let wanted_api = number(&body, "world_api").map_or(1, latest_world_api);

    // The client says how often it will check in, within reason. The lease then
    // lasts long enough to survive a few missed ones.
    let heartbeat = whole_number(&body, "heartbeat_interval_seconds")?.unwrap_or(45).clamp(10, 600);
    let lease_seconds = whole_number(&body, "lease_seconds")?.unwrap_or(heartbeat * 4).clamp(heartbeat, heartbeat * 10);

    let token = util::random_token::<32>();
    lazy_transition(&db, id)?;
    db::write(&db, || {
        let now = util::now();
        let expires = now + lease_seconds;
        let world = world_row(&db, id)?;
        let state = text(&world, "state").unwrap_or_default();
        let holder = text(&world, "lease_owner_account");
        let current = number(&world, "current_version").unwrap_or(0);

        if state == "DIRTY" && text(&world, "recovery_owner_account") != Some(&account) {
            return Err(Fail::Done(Box::new(Resp::json_status(
                423,
                &json!({
                    "reason": "recovery_pending",
                    "owner_display": world["recovery_owner_display"],
                    "recovery_started_at": world["recovery_started_at"],
                }),
            ))));
        }
        // Somebody saved a version after this client last looked. Anything
        // played on top of the older one could never be saved, so say so now.
        if let Some(base) = base
            && base.as_i64() != Some(current)
        {
            return abort(409, format!("base_version {base} != current {current}"));
        }
        // A request that was overtaken by a later one from the same player.
        // Granting it would end the session they have open.
        let same_holder = state == "LEASED" && holder == Some(&account);
        if same_holder && requested_at.is_some_and(|at| at < number(&world, "lease_requested_at").unwrap_or(0)) {
            return abort(409, "a later request already has the lease");
        }
        let mut needs = None;
        // Otherwise the UPDATE below refuses, for a better reason.
        if state != "LEASED" || same_holder {
            needs = needs_after_session(&db, req, &world, game.as_ref(), resumes, wanted_api)?;
            remember_api(&db, req.user_id(), caller_api(req, game.as_ref()))?;
        }
        // Allowed if the world is available, if it is this player's own unsaved
        // work, or if they already hold the lease and reconnect.
        //
        // An autosave still there when the world is available is from an earlier
        // session that was released or discarded. Drop it, or it could later be
        // promoted as this player's unsaved work.
        //
        // lease_unconfirmed is only set then, too. Otherwise there may be unsaved
        // changes from before, whether or not this session ever starts.
        let granted = db::run(
            &db,
            "UPDATE worlds \
                SET state = 'LEASED', lease_owner_account = ?1, lease_owner_display_name = ?2, \
                    lease_token_hash = ?3, lease_sequence = lease_sequence + 1, lease_expires_at = ?4, \
                    agreed_heartbeat_seconds = ?5, agreed_lease_seconds = ?6, lease_requested_at = ?7, \
                    lease_needs_json = ?8, \
                    lease_unconfirmed = CASE WHEN state = 'AVAILABLE' THEN ?9 ELSE lease_unconfirmed END, \
                    recovery_owner_account = NULL, recovery_owner_display = NULL, recovery_started_at = NULL, \
                    dirty_expires_at = NULL, \
                    checkpoint_manifest_hash = CASE WHEN state <> 'AVAILABLE' THEN checkpoint_manifest_hash END, \
                    checkpoint_at = CASE WHEN state <> 'AVAILABLE' THEN checkpoint_at END, \
                    checkpoint_by = CASE WHEN state <> 'AVAILABLE' THEN checkpoint_by END, \
                    updated_at = ?10 \
              WHERE world_id = ?11 \
                AND (state = 'AVAILABLE' OR (state = 'DIRTY' AND recovery_owner_account = ?1) \
                     OR (state = 'LEASED' AND lease_owner_account = ?1))",
            params![
                account,
                display,
                hash_token(&token),
                expires,
                heartbeat,
                lease_seconds,
                requested_at,
                needs,
                confirms,
                now,
                id
            ],
        )?;
        if granted != 1 {
            return abort(409, "world is not available");
        }
        let recovery = state == "DIRTY";
        let detail = json!({
            "expires_at": expires, "base_version": base, "heartbeat": heartbeat,
            "lease_seconds": lease_seconds, "recovery": recovery,
        });
        audit(&db, Some(id), Some(&account), "lease_acquired", Some(detail))?;
        Ok(Resp::json(&json!({
            "world_id": id,
            "lease_token": token,
            "lease_expires_at": expires,
            "heartbeat_interval_seconds": heartbeat,
            "lease_seconds": lease_seconds,
            "recovery": recovery,
            // What the client compares its copy to. Nothing before the first save.
            "base_manifest_hash": nonempty(&world, "current_manifest_hash"),
        })))
    })
}

fn lease_token(req: &Req, body: &Json) -> Option<String> {
    let token = nonempty(body, "lease_token").or_else(|| req.header("x-lease-token"))?;
    Some(token.to_owned()).filter(|t| !t.is_empty())
}

fn required_token(req: &Req, body: &Json) -> Result<String> {
    lease_token(req, body).ok_or_else(|| Fail::Http(400, "lease_token required".into()))
}

pub fn renew(app: &App, req: &mut Req) -> Result<Resp> {
    let body = req.json(false)?;
    let token = required_token(req, &body)?;
    let id = &req.args[0];
    let db = app.db()?;
    lazy_transition(&db, id)?;
    let now = util::now();
    let seconds: Option<i64> = db::value(&db, "SELECT agreed_lease_seconds FROM worlds WHERE world_id = ?", [id])?;
    if let Some(seconds) = seconds.filter(|&s| s != 0) {
        let expires = now + seconds;
        let renewed = db::run(
            &db,
            "UPDATE worlds SET lease_expires_at = ?1, lease_unconfirmed = 0, updated_at = ?2 \
              WHERE world_id = ?3 AND lease_token_hash = ?4 AND lease_expires_at > ?2",
            (expires, now, id, hash_token(&token)),
        )?;
        if renewed == 1 {
            return Ok(Resp::json(&json!({ "lease_expires_at": expires })));
        }
    }
    abort(409, "lease no longer valid")
}

/// Gives the lease back without a save. With `delete_if_empty`, a world that
/// never got a first version is deleted instead, so that a failed first share
/// doesn't leave one behind each time.
pub fn release(app: &App, req: &mut Req) -> Result<Resp> {
    let body = req.json(false)?;
    let token = hash_token(&required_token(req, &body)?);
    let id = &req.args[0];
    let db = app.db()?;
    if truthy(&body, "delete_if_empty")
        && delete_empty_worlds(&db, "world_id = ? AND lease_token_hash = ?", (id, &token))? > 0
    {
        return Ok(Resp::json(&json!({"ok": true, "deleted": true})));
    }
    db::write(&db, || {
        let sql = format!(
            "UPDATE worlds SET state = 'AVAILABLE', {NO_LEASE}, updated_at = ? WHERE world_id = ? AND lease_token_hash = ?"
        );
        if db::run(&db, &sql, (util::now(), id, &token))? != 1 {
            return abort(409, "lease no longer valid");
        }
        audit(&db, Some(id), None, "lease_released_explicit", None)
    })?;
    Ok(Resp::json(&json!({ "ok": true })))
}

/// Deletes the matching worlds that never got a version or an autosave.
fn delete_empty_worlds(db: &Connection, which: &str, params: impl rusqlite::Params) -> Result<usize> {
    db::write(db, || {
        let sql = format!(
            "SELECT world_id, display_name FROM worlds WHERE {which} AND current_version = 0 \
                AND checkpoint_manifest_hash IS NULL \
                AND NOT EXISTS (SELECT 1 FROM world_versions v WHERE v.world_id = worlds.world_id)"
        );
        let empty = db::rows(db, &sql, params)?;
        for world in &empty {
            for table in ["world_acl", "world_invites", "worlds"] {
                db::run(db, &format!("DELETE FROM {table} WHERE world_id = ?"), [text(world, "world_id")])?;
            }
            audit(db, None, None, "empty_world_deleted", Some(Value::Object(world.clone())))?;
        }
        Ok(empty.len())
    })
}

/// An empty world this old was left behind by a share that never finished.
const EMPTY_WORLD_MAX_AGE: i64 = 7 * 24 * 3600;

pub fn delete_abandoned_shares(db: &Connection) -> Result<()> {
    let now = util::now();
    let removed = delete_empty_worlds(
        db,
        "COALESCE(lease_expires_at, 0) < ? AND updated_at < ?",
        (now, now - EMPTY_WORLD_MAX_AGE),
    )?;
    if removed > 0 {
        log!("INFO", "deleted {removed} empty world(s) left by unfinished shares");
    }
    Ok(())
}

/// The player gave up on their unsaved changes, so anyone may play again.
pub fn discard(app: &App, req: &mut Req) -> Result<Resp> {
    let body = req.json(false)?;
    let (account, _) = actor(req, &body)?;
    let id = &req.args[0];
    let db = app.db()?;
    lazy_transition(&db, id)?;
    db::write(&db, || {
        let sql = format!(
            "UPDATE worlds SET state = 'AVAILABLE', {NO_RECOVERY}, {NO_CHECKPOINT}, updated_at = ? \
              WHERE world_id = ? AND state = 'DIRTY' AND recovery_owner_account = ?"
        );
        if db::run(&db, &sql, (util::now(), id, &account))? != 1 {
            return abort(409, "no dirty recovery owned by this account");
        }
        audit(&db, Some(id), Some(&account), "recovery_discarded", None)
    })?;
    Ok(Resp::json(&json!({ "ok": true })))
}

// ------------------------------------------------------- saves and autosaves --

/// What a save and an autosave have in common.
struct Save {
    token_hash: String,
    base: Value,
    manifest: String,
    mod_set: Option<(String, String)>,
}

impl Save {
    fn read(req: &mut Req) -> Result<Save> {
        let body = req.json(false)?;
        let base = body.get("base_version").filter(|v| !v.is_null()).cloned();
        let (Some(token), Some(base), Some(manifest)) =
            (lease_token(req, &body), base, nonempty(&body, "manifest_hash"))
        else {
            return abort(400, "lease_token, base_version, manifest_hash required");
        };
        if Hash::parse(manifest).is_none() {
            return abort(400, "invalid manifest_hash");
        }
        let (token_hash, manifest) = (hash_token(&token), manifest.to_owned());
        Ok(Save { token_hash, base, manifest, mod_set: normalise_mod_set(body.get("mod_set")) })
    }

    /// Checks the lease and the version again, inside the transaction that
    /// saves. Returns the world and the manifest.
    fn check(&self, db: &Connection, world: &str) -> Result<(Json, Json)> {
        let world = world_row(db, world)?;
        let current = number(&world, "current_version").unwrap_or(0);
        if text(&world, "lease_token_hash") != Some(&self.token_hash) {
            return abort(409, "lease token does not match");
        }
        if number(&world, "lease_expires_at").unwrap_or(0) <= util::now() {
            return abort(409, "lease expired");
        }
        if self.base.as_i64() != Some(current) {
            return abort(409, format!("base_version {} != current {current}", self.base));
        }
        match db::row(db, "SELECT size_bytes, entry_count FROM manifests WHERE hash = ?", [&self.manifest])? {
            Some(manifest) => Ok((world, manifest)),
            None => abort(409, "manifest_hash not stored; POST /api/manifests first"),
        }
    }

    /// (JSON, hash) of the mods. Older mods don't send any, so keep what is known.
    fn mods<'a>(&'a self, world: &'a Json) -> (Option<&'a str>, Option<&'a str>) {
        match &self.mod_set {
            Some((json, hash)) => (Some(json), Some(hash)),
            None => (text(world, "mod_set_json"), text(world, "mod_set_hash")),
        }
    }
}

/// Publishes a new version. The lease ends in the same transaction. The manifest
/// has to be stored already, and with it every object it needs, so there are no
/// half-finished versions.
pub fn commit(app: &App, req: &mut Req) -> Result<Resp> {
    let save = Save::read(req)?;
    let id = &req.args[0];
    let db = app.db()?;
    let version = span("commit.tx", || {
        db::write(&db, || {
            let (world, manifest) = save.check(&db, id)?;
            let base = number(&world, "current_version").unwrap_or(0);
            let version = base + 1;
            let now = util::now();
            let owner = text(&world, "lease_owner_account");
            let needs = match nonempty(&world, "lease_needs_json") {
                Some(needs) => Some(needs.to_owned()),
                None => world_needs(&db, id)?,
            };
            let size = number(&manifest, "size_bytes");
            db::run(
                &db,
                "INSERT INTO world_versions (world_id, version, manifest_hash, created_by, created_at, \
                                             total_size_bytes, parent_version, needs_json) \
                 VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                (id, version, &save.manifest, owner.filter(|o| !o.is_empty()).unwrap_or("?"), now, size, base, needs),
            )?;
            let (mods, mods_hash) = save.mods(&world);
            let sql = format!(
                "UPDATE worlds SET current_version = ?, current_manifest_hash = ?, state = 'AVAILABLE', {NO_LEASE}, \
                        {NO_CHECKPOINT}, mod_set_hash = ?, mod_set_json = ?, updated_at = ? WHERE world_id = ?"
            );
            db::run(&db, &sql, (version, &save.manifest, mods_hash, mods, now, id))?;
            let detail = json!({
                "version": version, "manifest_hash": save.manifest, "size": size, "entries": manifest["entry_count"],
            });
            audit(&db, Some(id), owner, "commit", Some(detail))?;
            Ok(version)
        })
    })?;
    span("commit.prune", || prune(app, &db, id));
    app.clean_up_later(format!("commit {id} v{version}"));
    Ok(Resp::json(&json!({"new_version": version, "manifest_hash": save.manifest})))
}

/// Remembers the newest autosave while someone plays, and counts as a check-in.
/// It doesn't publish anything. If they never save properly, they or an admin
/// can fall back to it.
pub fn checkpoint(app: &App, req: &mut Req) -> Result<Resp> {
    let save = Save::read(req)?;
    let id = &req.args[0];
    let db = app.db()?;
    let expires = db::write(&db, || {
        let (world, _) = save.check(&db, id)?;
        let state = text(&world, "state").unwrap_or_default();
        if state != "LEASED" {
            return abort(409, format!("checkpoint requires LEASED state, world is {state}"));
        }
        let now = util::now();
        let expires = now + number(&world, "agreed_lease_seconds").filter(|&s| s != 0).unwrap_or(180);
        let (mods, mods_hash) = save.mods(&world);
        let owner = text(&world, "lease_owner_account");
        db::run(
            &db,
            "UPDATE worlds SET checkpoint_manifest_hash = ?, checkpoint_at = ?, checkpoint_by = ?, \
                    lease_expires_at = ?, lease_unconfirmed = 0, mod_set_hash = ?, mod_set_json = ?, updated_at = ? \
              WHERE world_id = ?",
            (&save.manifest, now, owner, expires, mods_hash, mods, now, id),
        )?;
        audit(&db, Some(id), owner, "checkpoint", Some(json!({"manifest_hash": save.manifest})))?;
        Ok(expires)
    })?;
    Ok(Resp::json(&json!({"manifest_hash": save.manifest, "lease_expires_at": expires})))
}

/// Deletes versions beyond the number to keep. Pinned ones stay, and don't
/// count. Cleanup removes their files later.
pub fn prune(app: &App, db: &Connection, world: &str) {
    let keep = app.cfg.retain_versions;
    if keep <= 0 {
        return;
    }
    let pruned = db::write(db, || {
        let pruned = db::run(
            db,
            "DELETE FROM world_versions WHERE world_id = ?1 AND pinned = 0 AND version IN \
                (SELECT version FROM world_versions WHERE world_id = ?1 AND pinned = 0 \
                  ORDER BY version DESC LIMIT -1 OFFSET ?2)",
            (world, keep),
        )?;
        if pruned > 0 {
            audit(db, Some(world), None, "versions_pruned", Some(json!({"pruned": pruned, "kept": keep})))?;
        }
        Ok(pruned)
    });
    match pruned {
        Ok(0) => {}
        Ok(n) => log!("INFO", "retention: pruned {n} old versions for {world} (kept latest {keep})"),
        Err(e) => log!("WARNING", "retention pruning failed for {world}: {e}"),
    }
}

// ----------------------------------------------------------------- invites --

pub const INVITE_SECONDS: i64 = 300;
const INVITE_MAX_SECONDS: i64 = 600;
const FAILURE_WINDOW: i64 = 900;
const MAX_FAILURES: usize = 5;

/// When each caller last tried a wrong code, against guessing. Forgotten by a
/// restart.
#[derive(Default)]
pub struct Failures(HashMap<String, Vec<i64>>);

impl Failures {
    /// The caller's recent failures.
    fn recent(&mut self, who: &str) -> usize {
        let since = util::now() - FAILURE_WINDOW;
        self.0.retain(|_, times| {
            times.retain(|&t| t > since);
            !times.is_empty()
        });
        self.0.get(who).map_or(0, Vec::len)
    }
}

/// Makes a code that replaces the world's previous one.
pub fn new_invite(db: &Connection, world: &str, by: Option<&str>, seconds: i64, via: Value) -> Result<(String, i64)> {
    db::write(db, || {
        let now = util::now();
        let expires = now + seconds;
        for _ in 0..50 {
            let code = util::random_code();
            let taken = db::exists(
                db,
                "SELECT 1 FROM world_invites WHERE code_hash = ? AND redeemed_at IS NULL AND expires_at > ?",
                (hash_token(&code), now),
            )?;
            if taken {
                continue;
            }
            db::run(db, "DELETE FROM world_invites WHERE world_id = ? AND redeemed_at IS NULL", [world])?;
            // The code may have been used long ago.
            db::run(
                db,
                "INSERT OR REPLACE INTO world_invites (code_hash, world_id, created_by, created_at, expires_at) \
                 VALUES (?, ?, ?, ?, ?)",
                (hash_token(&code), world, by.unwrap_or("(dev)"), now, expires),
            )?;
            let mut detail = json!({ "expires_at": expires });
            detail.as_object_mut().unwrap().extend(via.as_object().cloned().unwrap_or_default());
            audit(db, Some(world), by, "invite_created", Some(detail))?;
            return Ok((code, expires));
        }
        abort(503, "couldn't allocate an invite code; try again")
    })
}

pub fn invite(app: &App, req: &mut Req) -> Result<Resp> {
    let body = req.json(true)?;
    let id = &req.args[0];
    let db = app.db()?;
    world_row(&db, id)?;
    if !owns(&db, req, id)? {
        return abort(403, "only the owner or an admin can create invites for this world");
    }
    let seconds = whole_number(&body, "ttl_seconds")?.unwrap_or(INVITE_SECONDS).clamp(30, INVITE_MAX_SECONDS);
    let (code, expires) = new_invite(&db, id, req.user_id(), seconds, json!({ "ttl_seconds": seconds }))?;
    Ok(Resp::json(&json!({"code": code, "expires_at": expires})))
}

/// Adds the caller as a player of the world that the code is for.
pub fn redeem(app: &App, req: &mut Req) -> Result<Resp> {
    let who = match req.user_id() {
        Some(user) => format!("u:{user}"),
        None => format!("ip:{}", req.peer.ip()),
    };
    if lock(&app.invite_failures).recent(&who) >= MAX_FAILURES {
        return abort(429, "too many failed redeem attempts; try again later");
    }
    let body = req.json(false)?;
    let code = text(&body, "code").unwrap_or("").trim();
    let wrong = |status, message: &str| {
        lock(&app.invite_failures).0.entry(who.clone()).or_default().push(util::now());
        abort(status, message)
    };
    if code.len() != 5 || !code.bytes().all(|c| c.is_ascii_digit()) {
        return wrong(400, "code must be a 5-digit number");
    }
    let db = app.db()?;
    db::write(&db, || {
        let now = util::now();
        let hash = hash_token(code);
        let Some(found) = db::row(
            &db,
            "SELECT i.world_id, i.created_by, w.display_name FROM world_invites i \
               JOIN worlds w ON w.world_id = i.world_id \
              WHERE i.code_hash = ? AND i.redeemed_at IS NULL AND i.expires_at > ?",
            (&hash, now),
        )?
        else {
            return wrong(404, "code not valid");
        };
        let world = text(&found, "world_id").unwrap_or_default();
        if let Some((user, _)) = &req.user {
            match role(&db, world, user)?.as_deref() {
                Some("owner") => return abort(409, "you already own this world"),
                Some(_) => {}
                None => {
                    db::run(
                        &db,
                        "INSERT INTO world_acl (world_id, user_id, role, granted_at, granted_by) \
                         VALUES (?, ?, 'player', ?, ?)",
                        (world, user, now, text(&found, "created_by")),
                    )?;
                }
            }
        }
        db::run(
            &db,
            "UPDATE world_invites SET redeemed_at = ?, redeemed_by = ? WHERE code_hash = ?",
            (now, req.user_id().unwrap_or("(dev)"), &hash),
        )?;
        let detail = json!({"redeemed_by_display": req.user.as_ref().map(|(_, display)| display)});
        audit(&db, Some(world), req.user_id(), "invite_redeemed", Some(detail))?;
        Ok(Resp::json(&json!({"world_id": world, "display_name": found["display_name"]})))
    })
}

// ------------------------------------------------------------- for scripts --

pub fn audit_events(app: &App, req: &mut Req) -> Result<Resp> {
    require_admin(app, req)?;
    let events = db::rows(
        &*app.db()?,
        "SELECT event_id, world_id, actor_user_id, event_type, detail_json, created_at FROM audit_events \
          ORDER BY event_id DESC LIMIT 200",
        (),
    )?;
    Ok(Resp::json(&json!({ "events": events })))
}

pub fn storage(app: &App, req: &mut Req) -> Result<Resp> {
    require_admin(app, req)?;
    Ok(Resp::json(&crate::gc::storage_stats(app)?))
}
