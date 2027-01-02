//! The admin dashboard. docs/admin-wire-contract.md describes what its pages
//! rely on.

use std::collections::{BTreeMap, HashSet};
use std::path::Path;
use std::sync::Mutex;

use minijinja::value::Serde;
use minijinja::{Value as Page, context};
use ring::hmac;
use rusqlite::Connection;
use serde_json::{Value, json};

use crate::db::{self, Json, audit, number, text};
use crate::http::{NOT_FOUND, Req, Resp};
use crate::index::IdSet;
use crate::util::{self, Hash, b64u, b64u_decode, hash_token};
use crate::worlds::{self, NO_CHECKPOINT, NO_LEASE, NO_RECOVERY, api_of, parse_object};
use crate::{App, Fail, Result, abort, gc, lock, log, pages, recovery};

pub const AUTH_COOKIE: &str = "admin_auth";
pub const CSRF_COOKIE: &str = "csrf";
/// Messages for the next page, for the few places that answer with a redirect.
pub const MESSAGE_COOKIE: &str = "messages";
const SESSION_SECONDS: i64 = 24 * 3600;

// ----------------------------------------------------- signing in and out --

impl App {
    /// The key that signs cookies, made on first use. Shared with the Python
    /// server, so admins stay signed in when one replaces the other.
    fn signing_key(&self) -> Result<hmac::Key> {
        if self.secret.get().is_none() {
            let from_env = std::env::var("SHARED_WORLD_SECRET_KEY").unwrap_or_default();
            let path = self.cfg.data.join("secret_key.bin");
            let secret = if !from_env.trim().is_empty() {
                from_env.trim().as_bytes().to_vec()
            } else if path.exists() {
                std::fs::read(&path)?
            } else {
                new_secret_file(&path)?
            };
            let _ = self.secret.set(secret);
        }
        Ok(hmac::Key::new(hmac::HMAC_SHA256, self.secret.get().unwrap()))
    }
}

fn new_secret_file(path: &Path) -> Result<Vec<u8>> {
    let mut options = std::fs::File::options();
    options.write(true).create_new(true);
    #[cfg(unix)]
    std::os::unix::fs::OpenOptionsExt::mode(&mut options, 0o600);
    let secret = util::random_bytes::<32>();
    std::io::Write::write_all(&mut options.open(path)?, &secret)?;
    Ok(secret.to_vec())
}

fn sign(app: &App, user: &str) -> Result<String> {
    let now = util::now();
    let payload = format!(r#"{{"uid":{},"iat":{now},"exp":{}}}"#, json!(user), now + SESSION_SECONDS);
    let signed = format!("v1.{}", b64u(payload.as_bytes()));
    let mac = hmac::sign(&app.signing_key()?, signed.as_bytes());
    Ok(format!("{signed}.{}", b64u(mac.as_ref())))
}

/// The user that a signed cookie is for, if it is real and hasn't expired.
pub fn verify(app: &App, cookie: &str) -> Option<String> {
    let (signed, mac) = cookie.rsplit_once('.')?;
    let body = signed.strip_prefix("v1.")?;
    hmac::verify(&app.signing_key().ok()?, signed.as_bytes(), &b64u_decode(mac)?).ok()?;
    let payload: Json = serde_json::from_slice(&b64u_decode(body)?).ok()?;
    (number(&payload, "exp")? > util::now()).then(|| text(&payload, "uid").map(str::to_owned))?
}

pub fn cookie_removal(name: &str) -> String {
    format!("{name}=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Max-Age=0; Path=/")
}

fn with_message(resp: Resp, level: &str, message: &str) -> Resp {
    let value = b64u(json!([[level, message]]).to_string().as_bytes());
    resp.with("set-cookie", format!("{MESSAGE_COOKIE}={value}; Max-Age=60; HttpOnly; Path=/; SameSite=Lax"))
}

/// [level, text] of each message that an earlier answer left for this page.
pub fn waiting_messages(req: &Req) -> Vec<Vec<String>> {
    let Some(raw) = req.cookie(MESSAGE_COOKIE).and_then(b64u_decode) else { return Vec::new() };
    let messages: Vec<Vec<String>> = serde_json::from_slice(&raw).unwrap_or_default();
    messages.into_iter().filter(|m| m.len() == 2).collect()
}

pub fn login(app: &App, req: &mut Req) -> Result<Resp> {
    if req.cookie(AUTH_COOKIE).and_then(|c| verify(app, c)).is_some() {
        return Ok(Resp::redirect("/admin/"));
    }
    pages::render(req, "login.html", context! { next_url => req.query("next").unwrap_or("") })
}

pub fn login_submit(app: &App, req: &mut Req) -> Result<Resp> {
    let (user, token, next) = (req.form("user_id")?, req.form("token")?, req.form("next")?);
    let refused = |message: &str| Ok(with_message(Resp::redirect("/admin/login"), "error", message));
    if user.is_empty() || token.is_empty() {
        return refused("Enter both a user id and your token.");
    }
    let db = app.db()?;
    let hash = hash_token(&token);
    if !db::exists(&db, "SELECT 1 FROM users WHERE user_id = ? AND auth_secret_hash = ?", (&user, hash))? {
        return refused("Invalid user id or token.");
    }
    if !worlds::is_admin(&db, &user)? {
        return refused(&format!(
            "That user is not an admin. Run `shared-world-server grant-admin {user}` on the server."
        ));
    }
    // Only pages of the dashboard, or a link could send an admin anywhere.
    let to = if next.starts_with("/admin") { &next } else { "/admin/" };
    let secure = if req.header("x-forwarded-proto") == Some("https") { "; Secure" } else { "" };
    let resp = Resp::redirect(to)
        .with(
            "set-cookie",
            format!(
                "{AUTH_COOKIE}={}; Max-Age={SESSION_SECONDS}{secure}; HttpOnly; Path=/; SameSite=Lax",
                sign(app, &user)?
            ),
        )
        .with(
            "set-cookie",
            format!(
                "{CSRF_COOKIE}={}; Max-Age={SESSION_SECONDS}{secure}; Path=/; SameSite=Strict",
                util::random_token::<32>()
            ),
        );
    Ok(with_message(resp, "ok", &format!("Signed in as {user}.")))
}

pub fn logout(_: &App, req: &mut Req) -> Result<Resp> {
    let resp = if req.is_htmx() {
        Resp::empty(200).with("hx-redirect", "/admin/login")
    } else {
        with_message(Resp::redirect("/admin/login"), "ok", "Signed out.")
    };
    Ok(resp.with("set-cookie", cookie_removal(AUTH_COOKIE)).with("set-cookie", cookie_removal(CSRF_COOKIE)))
}

pub fn static_file(_: &App, req: &mut Req) -> Result<Resp> {
    let (kind, body) = match &*req.args[0] {
        "style.css" => ("text/css; charset=utf-8", pages::STYLE),
        "htmx.min.js" => ("text/javascript; charset=utf-8", pages::HTMX),
        _ => return abort(404, NOT_FOUND),
    };
    let tag = format!("\"{}\"", crate::VERSION);
    let resp = if req.header("if-none-match") == Some(&tag) { Resp::empty(304) } else { Resp::new(200, kind, body) };
    Ok(resp.with("etag", tag).with("cache-control", "no-cache"))
}

// ----------------------------------------------------------- small helpers --

/// Events for the page's scripts, in the HX-Trigger header.
fn events_header(resp: Resp, events: Value) -> Resp {
    // Headers can't hold other letters as they are, but JSON can escape them.
    let mut ascii = String::new();
    for c in events.to_string().chars() {
        if c.is_ascii() {
            ascii.push(c);
        } else {
            let mut units = [0; 2];
            c.encode_utf16(&mut units).iter().for_each(|u| ascii.push_str(&format!("\\u{u:04x}")));
        }
    }
    resp.with("hx-trigger", ascii)
}

fn toast(resp: Resp, level: &str, message: &str) -> Resp {
    events_header(resp, json!({"toast": {"level": level, "msg": message, "duration_ms": 4000}}))
}

/// Part of a page, with the title and menu entry that go with it.
fn fragment(req: &Req, template: &str, context: Page, title: &str, menu: &str) -> Result<Resp> {
    let resp = pages::render(req, template, context)?;
    let title = format!("{title} — Shared World Admin");
    Ok(events_header(resp, json!({"setTitle": {"value": title}, "setActiveNav": {"value": menu}})))
}

fn page(value: impl serde::Serialize) -> Page {
    Page::from(Serde(value))
}

// --------------------------------------------------------------- dashboard --

fn dashboard_context(app: &App) -> Result<Page> {
    let db = app.db()?;
    worlds::transition_all(&db)?;
    let now = util::now();
    let count = |sql: &str| -> Result<i64> { Ok(db::value(&db, sql, ())?.unwrap_or(0)) };
    let worlds = db::rows(
        &db,
        "SELECT world_id, display_name, current_version, state, lease_owner_account, lease_owner_display_name, \
                lease_expires_at, recovery_owner_display, recovery_started_at, checkpoint_at \
           FROM worlds ORDER BY display_name",
        (),
    )?;
    let in_state = |states: &[&str]| -> Vec<&Json> {
        worlds.iter().filter(|w| states.contains(&text(w, "state").unwrap_or_default())).collect()
    };
    let mut live_now = in_state(&["LEASED", "UPLOADING", "COMMITTING"]);
    live_now.sort_by_key(|w| number(w, "lease_expires_at"));
    let pending: Option<i64> =
        db::value(&db, "SELECT COUNT(*) FROM world_invites WHERE redeemed_at IS NULL AND expires_at > ?", [now])?;
    let summary = json!({
        "world_count": worlds.len(),
        "version_count": count("SELECT COUNT(*) FROM world_versions")?,
        "user_count": count("SELECT COUNT(*) FROM users")?,
        "leased": in_state(&["LEASED"]).len(),
        "dirty": in_state(&["DIRTY"]).len(),
        "pending_invites": pending,
    });
    // What each world's versions would take up without sharing anything.
    let sizes: BTreeMap<String, i64> = db::rows(
        &db,
        "SELECT world_id, COALESCE(SUM(total_size_bytes), 0) AS total FROM world_versions GROUP BY world_id",
        (),
    )?
    .iter()
    .filter_map(|r| Some((text(r, "world_id")?.to_owned(), number(r, "total")?)))
    .collect();
    let mut top: Vec<_> = worlds
        .iter()
        .map(|w| {
            let id = text(w, "world_id").unwrap_or_default();
            (text(w, "display_name").unwrap_or_default(), id, sizes.get(id).copied().unwrap_or(0))
        })
        .collect();
    top.sort_by_key(|&(_, _, size)| -size);
    top.truncate(5);
    let mut storage = gc::storage_stats(app)?;
    storage["versions_bytes"] = sizes.values().sum::<i64>().into();
    Ok(context! {
        summary => page(summary),
        storage => page(storage),
        top_worlds => page(top),
        live_now => page(live_now),
        last_commit_at => db::value::<i64>(&db, "SELECT MAX(created_at) FROM world_versions", ())?,
        backup => page(backup_status(app)),
        perf_slowest => page(app.perf.slowest(8, 3600.0)),
        perf_routes => page(app.perf.routes(3600.0).into_iter().take(10).collect::<Vec<_>>()),
        perf_enabled => app.perf.enabled,
        server_now => now,
        gc => page(&*lock(&app.gc_status)),
        worlds => page(&worlds),
    })
}

/// The newest file in the folder `backups` beside the data, or null if there is
/// no such folder. Looks at most every 30 seconds, because there can be many.
fn backup_status(app: &App) -> Value {
    static LAST: Mutex<Option<(i64, Value)>> = Mutex::new(None);
    let mut last = lock(&LAST);
    let now = util::now();
    if let Some((at, found)) = &*last
        && (*at..at + 30).contains(&now)
    {
        return found.clone();
    }
    let root = app.cfg.data.parent().unwrap_or(&app.cfg.data).join("backups");
    let found = if root.is_dir() {
        let mut newest: Option<(std::time::SystemTime, u64, String)> = None;
        let _ = recovery::each_file(&root, &mut |path| {
            if let Ok(file) = path.metadata()
                && let Ok(at) = file.modified()
                && newest.as_ref().is_none_or(|(best, ..)| at > *best)
            {
                newest = Some((at, file.len(), path.strip_prefix(&root).unwrap_or(path).display().to_string()));
            }
        });
        match newest {
            None => json!({ "present": false }),
            Some((at, size, path)) => json!({
                "present": true,
                "path": path,
                "size_bytes": size,
                "modified_at": at.duration_since(std::time::UNIX_EPOCH).map_or(0, |d| d.as_secs()),
            }),
        }
    } else {
        Value::Null
    };
    *last = Some((now, found.clone()));
    found
}

pub fn dashboard(app: &App, req: &mut Req) -> Result<Resp> {
    pages::render(req, "dashboard.html", dashboard_context(app)?)
}

pub fn partial_dashboard(app: &App, req: &mut Req) -> Result<Resp> {
    fragment(req, "_dashboard_content.html", dashboard_context(app)?, "Dashboard", "dashboard")
}

pub fn partial_top(app: &App, req: &mut Req) -> Result<Resp> {
    pages::render(req, "_dashboard_top.html", dashboard_context(app)?)
}

pub fn partial_worlds(app: &App, req: &mut Req) -> Result<Resp> {
    let db = app.db()?;
    worlds::transition_all(&db)?;
    let worlds = db::rows(&db, "SELECT * FROM worlds ORDER BY display_name", ())?;
    pages::render(req, "_dashboard_worlds.html", context! { worlds => page(worlds) })
}

pub fn partial_gc(app: &App, req: &mut Req) -> Result<Resp> {
    let status = page(&*lock(&app.gc_status));
    pages::render(req, "_gc_progress.html", context! { gc => status })
}

pub fn gc(app: &App, req: &mut Req) -> Result<Resp> {
    let shared = app.me.upgrade().unwrap();
    let actor = req.admin().to_owned();
    std::thread::Builder::new().name("admin-gc".into()).stack_size(512 * 1024).spawn(move || {
        let result = shared.clean_up(shared.cfg.gc_safety_seconds).and_then(|removed| {
            if removed.skipped {
                Ok(())
            } else {
                audit(&*shared.db()?, None, Some(&actor), "object_gc", Some(json!(removed)))
            }
        });
        if let Err(e) = result {
            log!("WARNING", "admin gc failed: {e}");
        }
    })?;
    let message = "GC started — progress shown on the dashboard.";
    Ok(if req.is_htmx() {
        toast(Resp::empty(204), "ok", message)
    } else {
        with_message(Resp::redirect("/admin/"), "ok", message)
    })
}

pub fn gc_status(app: &App, _: &mut Req) -> Result<Resp> {
    Ok(Resp::json(&*lock(&app.gc_status)))
}

pub fn perf(app: &App, req: &mut Req) -> Result<Resp> {
    let float = |name: &str| req.query(name).and_then(|v| v.parse().ok()).unwrap_or(0.0);
    let limit = req.query("limit").and_then(|v| v.parse().ok()).unwrap_or(100).clamp(1, 1000);
    let before = req.query("before_id").and_then(|v| v.parse().ok());
    let route = req.query("route").filter(|r| !r.is_empty());
    let (entries, next) = app.perf.query(limit, before, route, float("min_ms"), float("since"));
    Ok(Resp::json(&json!({"entries": entries, "next_before_id": next, "enabled": app.perf.enabled})))
}

pub fn perf_routes(app: &App, req: &mut Req) -> Result<Resp> {
    let window = req.query("window").and_then(|v| v.parse().ok()).unwrap_or(3600.0);
    let routes = app.perf.routes(window);
    Ok(Resp::json(&json!({"window_seconds": window, "routes": routes, "enabled": app.perf.enabled})))
}

// ------------------------------------------------------- config and events --

fn config_context(app: &App) -> Result<Page> {
    let cfg = &app.cfg;
    let path = |p: &Path| p.display().to_string();
    let config = vec![
        ("DATA_DIR", Page::from(path(&cfg.data))),
        ("DB_PATH", path(&app.db_path()).into()),
        ("OBJECTS_DIR", path(&app.objects_dir()).into()),
        ("MANIFESTS_DIR", path(&app.manifests_dir()).into()),
        ("MAX_OBJECT_BYTES", cfg.max_object_bytes.into()),
        ("RETAIN_VERSIONS", cfg.retain_versions.into()),
        ("PROFILE", format!("{} ({})", cfg.profile, cfg.reason).into()),
        ("THREADS", (cfg.threads as u64).into()),
        ("PARALLEL_TRANSFERS", cfg.parallel_transfers.into()),
        ("SAFE_WRITES", cfg.safe_writes.into()),
    ];
    let config: Vec<Page> = config.into_iter().map(|(name, value)| Page::from(vec![Page::from(name), value])).collect();
    Ok(context! {
        config => config,
        server_time => util::now(),
        auth_required => db::exists(&*app.db()?, "SELECT 1 FROM users", ())?,
    })
}

pub fn config(app: &App, req: &mut Req) -> Result<Resp> {
    pages::render(req, "config.html", config_context(app)?)
}

pub fn partial_config(app: &App, req: &mut Req) -> Result<Resp> {
    fragment(req, "_config_content.html", config_context(app)?, "Config", "config")
}

fn events_context(app: &App, req: &Req) -> Result<Page> {
    const PER_PAGE: i64 = 50;
    let show_system = req.query("system") == Some("1");
    let number: i64 = req.query("page").and_then(|p| p.parse().ok()).unwrap_or(1).clamp(1, 1 << 40);
    let events = db::rows(
        &*app.db()?,
        "SELECT event_id, world_id, actor_user_id, event_type, detail_json, created_at FROM audit_events \
          WHERE ?1 OR event_type NOT IN ('lease_expired_to_dirty', 'dirty_expired_to_available', 'versions_pruned') \
          ORDER BY event_id DESC LIMIT ?2 OFFSET ?3",
        (show_system, PER_PAGE, (number - 1) * PER_PAGE),
    )?;
    Ok(context! {
        more => events.len() as i64 == PER_PAGE,
        events => page(events),
        show_system,
        page => number,
    })
}

pub fn events(app: &App, req: &mut Req) -> Result<Resp> {
    pages::render(req, "events.html", events_context(app, req)?)
}

pub fn partial_events(app: &App, req: &mut Req) -> Result<Resp> {
    fragment(req, "_events_content.html", events_context(app, req)?, "Events", "events")
}

// ------------------------------------------------------------- one world --

fn world_context(app: &App, id: &str, fresh_invite: Option<Value>) -> Result<Page> {
    let db = app.db()?;
    worlds::lazy_transition(&db, id)?;
    let Some(world) = db::row(&db, "SELECT * FROM worlds WHERE world_id = ?", [id])? else {
        return abort(404, NOT_FOUND);
    };
    let mut versions = db::rows(
        &db,
        "SELECT version, manifest_hash, created_by, created_at, total_size_bytes, pinned FROM world_versions \
          WHERE world_id = ? ORDER BY version",
        [id],
    )?;
    let hashes: Vec<Option<Hash>> = versions.iter().map(|v| text(v, "manifest_hash").and_then(Hash::parse)).collect();
    hashes.iter().flatten().for_each(|hash| app.index_for_display(hash));
    {
        // What each version has that no earlier one of this world had.
        let index = lock(&app.index);
        let mut seen = IdSet::default();
        for (version, hash) in versions.iter_mut().zip(&hashes) {
            let ids = hash.as_ref().and_then(|h| index.manifest(h)).unwrap_or_default();
            let (mut new, mut bytes) = (0, 0);
            for &id in ids {
                if seen.insert(id) {
                    new += 1;
                    bytes += index.size(id).unwrap_or(0);
                }
            }
            version.insert("object_count".into(), ids.len().into());
            version.insert("new_objects".into(), new.into());
            version.insert("new_bytes".into(), bytes.into());
        }
    }
    versions.reverse();

    let events = db::rows(
        &db,
        "SELECT event_id, actor_user_id, event_type, detail_json, created_at FROM audit_events \
          WHERE world_id = ? ORDER BY event_id",
        [id],
    )?;
    let acl = db::rows(
        &db,
        "SELECT a.user_id, a.role, a.granted_at, a.granted_by, u.display_name, u.mod_api \
           FROM world_acl a LEFT JOIN users u ON u.user_id = a.user_id WHERE a.world_id = ? \
          ORDER BY CASE a.role WHEN 'owner' THEN 0 ELSE 1 END, a.user_id",
        [id],
    )?;
    let granted: HashSet<_> = acl.iter().map(|a| text(a, "user_id")).collect();
    let mut grantable = db::rows(&db, "SELECT user_id, display_name FROM users ORDER BY user_id", ())?;
    grantable.retain(|u| !granted.contains(&text(u, "user_id")));
    let now = util::now();
    let pending = db::rows(
        &db,
        "SELECT i.code_hash, i.created_by, i.created_at, i.expires_at, u.display_name AS created_by_display \
           FROM world_invites i LEFT JOIN users u ON u.user_id = i.created_by \
          WHERE i.world_id = ? AND i.redeemed_at IS NULL AND i.expires_at > ? ORDER BY i.created_at DESC",
        (id, now),
    )?;
    let redeemed = db::rows(
        &db,
        "SELECT i.code_hash, i.created_by, i.redeemed_by, i.redeemed_at, uc.display_name AS created_by_display, \
                ur.display_name AS redeemed_by_display \
           FROM world_invites i LEFT JOIN users uc ON uc.user_id = i.created_by \
           LEFT JOIN users ur ON ur.user_id = i.redeemed_by \
          WHERE i.world_id = ? AND i.redeemed_at IS NOT NULL ORDER BY i.redeemed_at DESC LIMIT 10",
        [id],
    )?;
    let needs = parse_object(worlds::world_needs(&db, id)?.as_deref());
    let api = api_of(needs.as_ref());
    Ok(context! {
        sessions => page(sessions(&events)),
        world => page(world),
        versions => page(versions),
        needs => page(needs),
        world_api => api,
        api_mod => worlds::mod_for(api),
        can_update => api < worlds::NEWEST_WORLD_API,
        newest_world_api => worlds::NEWEST_WORLD_API,
        events => page(events),
        acl => page(&acl),
        grantable_users => page(grantable),
        pending_invites => page(pending),
        recent_redeemed => page(redeemed),
        fresh_invite => page(fresh_invite),
        server_now => now,
    })
}

/// Groups a world's events into play sessions, newest first. A session starts
/// with a lease and ends with whatever ended that.
fn sessions(events: &[Json]) -> Vec<Json> {
    fn start(event: &Json, base: Value, recovery: bool) -> Json {
        let mut session = Json::new();
        session.insert("actor".into(), event["actor_user_id"].as_str().unwrap_or("?").into());
        session.insert("started_at".into(), event["created_at"].clone());
        session.insert("started_base_version".into(), base);
        session.insert("recovery".into(), recovery.into());
        session.insert("inner".into(), json!([]));
        for name in ["ended_at", "end_type"] {
            session.insert(name.into(), Value::Null);
        }
        session
    }
    fn end(mut session: Json, event: &Json, how: &str, detail: Json) -> Json {
        session.insert("ended_at".into(), event["created_at"].clone());
        session.insert("end_type".into(), how.into());
        session.insert("end_detail".into(), detail.into());
        session
    }
    let mut out = Vec::new();
    let mut open: Option<Json> = None;
    for event in events {
        let kind = text(event, "event_type").unwrap_or_default();
        let detail = || parse_object(text(event, "detail_json")).unwrap_or_default();
        match kind {
            "lease_acquired" => {
                out.extend(open.take().map(|s| end(s, event, "orphaned", Json::new())));
                let detail = detail();
                let base = detail.get("base_version").cloned().unwrap_or(Value::Null);
                open = Some(start(event, base, detail.get("recovery") == Some(&Value::Bool(true))));
            }
            "checkpoint" => {
                if let Some(Value::Array(inner)) = open.as_mut().and_then(|s| s.get_mut("inner")) {
                    inner.push(json!({"type": kind, "at": event["created_at"], "detail": detail()}));
                }
            }
            "commit" | "lease_released_explicit" | "lease_expired_to_dirty" | "lease_force_released_by_admin" => {
                // One without a start is shown on its own.
                let session = open.take().unwrap_or_else(|| start(event, Value::Null, false));
                out.push(end(session, event, kind, detail()));
            }
            _ => {}
        }
    }
    out.extend(open);
    out.reverse();
    out
}

pub fn world(app: &App, req: &mut Req) -> Result<Resp> {
    let context = world_context(app, &req.args[0], None)?;
    pages::render(req, "world_detail.html", context)
}

pub fn partial_world(app: &App, req: &mut Req) -> Result<Resp> {
    let context = world_context(app, &req.args[0], None)?;
    pages::render(req, "_world_detail_content.html", context)
}

/// How every form on a world's page is answered: with the page as it is now, and
/// a message.
fn done(app: &App, req: &Req, level: &str, message: impl AsRef<str>) -> Result<Resp> {
    let (id, message) = (&req.args[0], message.as_ref());
    if req.is_htmx() {
        let resp = pages::render(req, "_world_detail_content.html", world_context(app, id, None)?)?;
        return Ok(if message.is_empty() { resp } else { toast(resp, level, message) });
    }
    let resp = Resp::redirect(&format!("/admin/worlds/{id}"));
    Ok(if message.is_empty() { resp } else { with_message(resp, level, message) })
}

/// Ends the transaction without changing anything, with a message for the admin.
fn refuse<T>(message: impl Into<String>) -> Result<T> {
    Err(Fail::Http(REFUSED, message.into()))
}

/// Not a real status. Only between [`refuse`] and [`change`].
const REFUSED: u16 = 0;

/// Runs a change to a world in one transaction. It returns the message to show.
fn change(app: &App, req: &Req, work: impl FnOnce(&Connection, &str, &str) -> Result<String>) -> Result<Resp> {
    match try_change(app, req, work)? {
        Ok(message) => done(app, req, "ok", message),
        Err(refusal) => done(app, req, "error", refusal),
    }
}

/// The inner result says whether anything changed.
fn try_change<T>(
    app: &App,
    req: &Req,
    work: impl FnOnce(&Connection, &str, &str) -> Result<T>,
) -> Result<std::result::Result<T, String>> {
    let db = app.db()?;
    match db::write(&db, || work(&db, &req.args[0], req.admin())) {
        Ok(value) => Ok(Ok(value)),
        Err(Fail::Http(REFUSED, message)) => Ok(Err(message)),
        Err(e) => Err(e),
    }
}

fn get_world(db: &Connection, id: &str) -> Result<Json> {
    db::row(db, "SELECT * FROM worlds WHERE world_id = ?", [id])?.ok_or_else(|| Fail::Http(404, NOT_FOUND.into()))
}

pub fn force_release(app: &App, req: &mut Req) -> Result<Resp> {
    change(app, req, |db, id, admin| {
        let world = get_world(db, id)?;
        let sql = format!(
            "UPDATE worlds SET state = 'AVAILABLE', {NO_LEASE}, updated_at = ? \
              WHERE world_id = ? AND state IN ('LEASED', 'UPLOADING')"
        );
        if db::run(db, &sql, (util::now(), id))? != 1 {
            let state = text(&world, "state").unwrap_or_default();
            return refuse(format!("World is not currently leased (state={state})."));
        }
        let detail = json!({"prior_owner": world["lease_owner_account"]});
        audit(db, Some(id), Some(admin), "lease_force_released_by_admin", Some(detail))?;
        Ok("Lease force-released. World is now AVAILABLE.".into())
    })
}

/// Publishes an existing manifest as a new version.
fn publish(
    db: &Connection,
    world: &Json,
    by: &str,
    manifest: &str,
    size: Option<i64>,
    notes: String,
    needs: Option<&str>,
) -> Result<i64> {
    let id = text(world, "world_id");
    let current = number(world, "current_version").unwrap_or(0);
    let now = util::now();
    db::run(
        db,
        "INSERT INTO world_versions (world_id, version, manifest_hash, created_by, created_at, total_size_bytes, \
                                     parent_version, notes, needs_json) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
        (id, current + 1, manifest, by, now, size, current, notes, needs),
    )?;
    db::run(
        db,
        "UPDATE worlds SET current_version = ?, current_manifest_hash = ?, updated_at = ? WHERE world_id = ?",
        (current + 1, manifest, now, id),
    )?;
    Ok(current + 1)
}

/// Publishes an earlier version's files as a new version. Nothing is lost, so a
/// wrong one can be undone in the same way.
pub fn rollback(app: &App, req: &mut Req) -> Result<Resp> {
    let target = req.form("target_version")?;
    let Ok(target) = (if target.is_empty() { Ok(0) } else { target.parse::<i64>() }) else {
        return done(app, req, "error", "Invalid target version.");
    };
    if target <= 0 {
        return done(app, req, "error", "Pick a version to roll back to.");
    }
    let resp = change(app, req, |db, id, admin| {
        let world = get_world(db, id)?;
        let state = text(&world, "state").unwrap_or_default();
        if state != "AVAILABLE" {
            return refuse(format!(
                "World must be AVAILABLE to roll back (currently {state}). Force-release first if you really mean to."
            ));
        }
        if number(&world, "current_version") == Some(target) {
            return refuse(format!("Already at v{target}."));
        }
        let Some(old) = db::row(
            db,
            "SELECT manifest_hash, total_size_bytes, needs_json FROM world_versions WHERE world_id = ? AND version = ?",
            (id, target),
        )?
        else {
            return refuse(format!("No such version: v{target}"));
        };
        let manifest = text(&old, "manifest_hash").unwrap_or_default();
        let (size, needs) = (number(&old, "total_size_bytes"), text(&old, "needs_json"));
        let new = publish(db, &world, admin, manifest, size, format!("rollback to v{target}"), needs)?;
        let detail = json!({"from_version": world["current_version"], "to_version": target, "as_version": new});
        audit(db, Some(id), Some(admin), "rollback", Some(detail))?;
        Ok(format!("Rolled back to v{target} — published as v{new}."))
    })?;
    worlds::prune(app, &*app.db()?, &req.args[0]);
    app.clean_up_later(format!("rollback of {}", req.args[0]));
    Ok(resp)
}

/// Publishes the last autosave of a session that never ended properly.
pub fn promote_checkpoint(app: &App, req: &mut Req) -> Result<Resp> {
    change(app, req, |db, id, admin| {
        let world = get_world(db, id)?;
        let state = text(&world, "state").unwrap_or_default();
        if state != "DIRTY" {
            return refuse(format!("World must be DIRTY to promote a checkpoint (currently {state})."));
        }
        let Some(manifest) = text(&world, "checkpoint_manifest_hash").filter(|m| !m.is_empty()) else {
            return refuse("No checkpoint to promote — the dirty owner never autosaved.");
        };
        let size: Option<i64> = db::value(db, "SELECT size_bytes FROM manifests WHERE hash = ?", [manifest])?;
        if size.is_none() {
            return refuse("Checkpoint manifest missing from storage (corrupted state).");
        }
        let notes = format!("promoted from autosave by {}", text(&world, "checkpoint_by").unwrap_or("?"));
        let current_needs = worlds::world_needs(db, id)?;
        let needs = text(&world, "lease_needs_json").filter(|n| !n.is_empty()).or(current_needs.as_deref());
        let new = publish(db, &world, admin, manifest, size, notes, needs)?;
        let sql = format!("UPDATE worlds SET state = 'AVAILABLE', {NO_RECOVERY}, {NO_CHECKPOINT} WHERE world_id = ?");
        db::run(db, &sql, [id])?;
        let detail = json!({"new_version": new, "manifest_hash": manifest, "from_owner": world["checkpoint_by"]});
        audit(db, Some(id), Some(admin), "checkpoint_promoted", Some(detail))?;
        Ok(format!("Promoted checkpoint to v{new}. The dirty owner's post-autosave local changes are lost."))
    })
}

pub fn clear_recovery(app: &App, req: &mut Req) -> Result<Resp> {
    change(app, req, |db, id, admin| {
        let sql = format!(
            "UPDATE worlds SET state = 'AVAILABLE', {NO_RECOVERY}, {NO_CHECKPOINT}, updated_at = ? \
              WHERE world_id = ? AND state = 'DIRTY'"
        );
        if db::run(db, &sql, (util::now(), id))? != 1 {
            return refuse("World is not in DIRTY state.");
        }
        audit(db, Some(id), Some(admin), "recovery_force_cleared_by_admin", None)?;
        Ok("Recovery cleared. World is now AVAILABLE.".into())
    })
}

/// Deletes a world and its versions. Cleanup removes their files later. What
/// happened to it stays in the log of events.
pub fn delete_world(app: &App, req: &mut Req) -> Result<Resp> {
    let confirmed = req.form("confirm_name")?;
    let deleted = try_change(app, req, |db, id, admin| {
        let world = get_world(db, id)?;
        let state = text(&world, "state").unwrap_or_default();
        if matches!(state, "LEASED" | "UPLOADING" | "COMMITTING") {
            return refuse(format!("World is {state}; force-release first."));
        }
        let name = text(&world, "display_name").unwrap_or_default();
        if confirmed != name {
            return refuse("Confirmation didn't match — type the world's exact display name.");
        }
        db::run(db, "DELETE FROM world_versions WHERE world_id = ?", [id])?;
        db::run(db, "DELETE FROM worlds WHERE world_id = ?", [id])?;
        let detail = json!({
            "world_id": id, "display_name": name, "deleted_version_count": world["current_version"],
        });
        audit(db, None, Some(admin), "world_deleted", Some(detail))?;
        Ok(name.to_owned())
    })?;
    let name = match deleted {
        Ok(name) => name,
        Err(refusal) => return done(app, req, "error", refusal),
    };
    app.clean_up_later(format!("deleting {}", req.args[0]));
    let resp = if req.is_htmx() { Resp::empty(200).with("hx-redirect", "/admin/") } else { Resp::redirect("/admin/") };
    Ok(with_message(resp, "ok", &format!("Deleted world '{name}' and all its versions.")))
}

pub fn acl_grant(app: &App, req: &mut Req) -> Result<Resp> {
    let user = req.form("user_id")?;
    if user.is_empty() {
        return done(app, req, "error", "Pick a user to grant access.");
    }
    change(app, req, |db, id, admin| {
        get_world(db, id)?;
        if !db::exists(db, "SELECT 1 FROM users WHERE user_id = ?", [&user])? {
            return refuse(format!("User '{user}' does not exist."));
        }
        // An owner stays one.
        db::run(
            db,
            "INSERT INTO world_acl (world_id, user_id, role, granted_at, granted_by) VALUES (?, ?, 'player', ?, ?) \
             ON CONFLICT(world_id, user_id) DO UPDATE SET granted_at = excluded.granted_at, \
                                                          granted_by = excluded.granted_by",
            (id, &user, util::now(), admin),
        )?;
        audit(db, Some(id), Some(admin), "acl_granted", Some(json!({"user_id": user, "role": "player"})))?;
        Ok(format!("Granted '{user}' access to this world."))
    })
}

pub fn acl_revoke(app: &App, req: &mut Req) -> Result<Resp> {
    let user = req.form("user_id")?;
    if user.is_empty() {
        return done(app, req, "", "");
    }
    change(app, req, |db, id, admin| {
        let role: Option<String> =
            db::value(db, "SELECT role FROM world_acl WHERE world_id = ? AND user_id = ?", (id, &user))?;
        let Some(role) = role else { return refuse(format!("User '{user}' had no access to revoke.")) };
        if role == "owner" {
            return refuse("Cannot revoke the world owner. Reassign ownership first.");
        }
        db::run(db, "DELETE FROM world_acl WHERE world_id = ? AND user_id = ?", (id, &user))?;
        audit(db, Some(id), Some(admin), "acl_revoked", Some(json!({"user_id": user, "role": role})))?;
        Ok(format!("Revoked '{user}'."))
    })
}

pub fn invite_create(app: &App, req: &mut Req) -> Result<Resp> {
    let id = &req.args[0];
    let db = app.db()?;
    get_world(&db, id)?;
    let (code, expires) =
        worlds::new_invite(&db, id, Some(req.admin()), worlds::INVITE_SECONDS, json!({"via": "dashboard"}))?;
    if !req.is_htmx() {
        return done(app, req, "ok", format!("Invite code {code}, valid for 5 minutes. It is shown only once."));
    }
    let fresh = json!({"code": code, "expires_at": expires});
    pages::render(req, "_world_detail_content.html", world_context(app, id, Some(fresh))?)
}

pub fn invite_revoke(app: &App, req: &mut Req) -> Result<Resp> {
    let code = req.form("code_hash")?;
    if code.is_empty() {
        return done(app, req, "", "");
    }
    change(app, req, |db, id, admin| {
        let sql = "DELETE FROM world_invites WHERE code_hash = ? AND world_id = ? AND redeemed_at IS NULL";
        if db::run(db, sql, (&code, id))? == 0 {
            return refuse("That invite is no longer pending.");
        }
        let start: String = code.chars().take(8).collect();
        audit(db, Some(id), Some(admin), "invite_revoked", Some(json!({ "code_hash_prefix": start })))?;
        Ok("Invite revoked.".into())
    })
}

/// Pinned versions stay however many newer ones there are.
fn set_pinned(app: &App, req: &Req, pinned: bool, event: &str, word: &str) -> Result<Resp> {
    let Ok(version) = req.args[1].parse::<i64>() else { return abort(404, NOT_FOUND) };
    change(app, req, |db, id, admin| {
        let sql = "UPDATE world_versions SET pinned = ? WHERE world_id = ? AND version = ?";
        if db::run(db, sql, (pinned, id, version))? == 0 {
            return refuse("Version not found.");
        }
        audit(db, Some(id), Some(admin), event, Some(json!({ "version": version })))?;
        Ok(format!("{word} v{version}."))
    })
}

pub fn pin(app: &App, req: &mut Req) -> Result<Resp> {
    set_pinned(app, req, true, "version_pinned", "Pinned")
}

pub fn unpin(app: &App, req: &mut Req) -> Result<Resp> {
    set_pinned(app, req, false, "version_unpinned", "Unpinned")
}

// ------------------------------------------------------------------- users --

fn users_context(app: &App, fresh_token: Option<&Value>) -> Result<Page> {
    let users = db::rows(
        &*app.db()?,
        "SELECT user_id, display_name, is_admin, last_used_at, created_at FROM users ORDER BY user_id",
        (),
    )?;
    Ok(context! { users => page(users), fresh_token => page(fresh_token) })
}

pub fn users(app: &App, req: &mut Req) -> Result<Resp> {
    pages::render(req, "users.html", users_context(app, None)?)
}

pub fn partial_users(app: &App, req: &mut Req) -> Result<Resp> {
    fragment(req, "_users_content.html", users_context(app, None)?, "Users", "users")
}

/// Like [`change`], for the page with all users. Returns None if there is no
/// message, because the caller has something else to show.
fn change_user(app: &App, req: &Req, work: impl FnOnce(&Connection) -> Result<Option<String>>) -> Result<Option<Resp>> {
    let db = app.db()?;
    let result = db::write(&db, || work(&db));
    drop(db);
    let (level, message) = match result {
        Ok(None) => return Ok(None),
        Ok(Some(message)) => ("ok", message),
        Err(Fail::Http(REFUSED, message)) => ("error", message),
        Err(e) => return Err(e),
    };
    if req.is_htmx() {
        let resp = pages::render(req, "_users_content.html", users_context(app, None)?)?;
        return Ok(Some(toast(resp, level, &message)));
    }
    Ok(Some(with_message(Resp::redirect("/admin/users"), level, &message)))
}

/// Shows a new token, this once.
fn show_token(app: &App, req: &Req, user: &str, display: &str, token: &str, action: &str) -> Result<Resp> {
    let fresh = json!({"user_id": user, "display": display, "token": token, "action": action});
    if req.is_htmx() {
        pages::render(req, "_users_content.html", users_context(app, Some(&fresh))?)
    } else {
        pages::render(req, "token_shown.html", page(fresh))
    }
}

pub fn user_create(app: &App, req: &mut Req) -> Result<Resp> {
    let (user, display) = (req.form("user_id")?, req.form("display_name")?);
    let is_admin = !req.form("is_admin")?.is_empty();
    let display = if display.is_empty() { &user } else { &display };
    let token = util::random_token::<32>();
    let refused = change_user(app, req, |db| {
        if user.is_empty() {
            return refuse("user_id required");
        }
        let added = db::run(
            db,
            "INSERT INTO users (user_id, display_name, auth_secret_hash, is_admin, created_at) VALUES (?, ?, ?, ?, ?) \
             ON CONFLICT(user_id) DO NOTHING",
            (&user, display, hash_token(&token), is_admin, util::now()),
        )?;
        if added == 0 {
            return refuse(format!("User '{user}' already exists."));
        }
        let detail = json!({"user_id": user, "is_admin": is_admin});
        audit(db, None, Some(req.admin()), "user_created", Some(detail))?;
        Ok(None)
    })?;
    refused.map_or_else(|| show_token(app, req, &user, display, &token, "created"), Ok)
}

pub fn user_rotate(app: &App, req: &mut Req) -> Result<Resp> {
    let user = &req.args[0];
    let token = util::random_token::<32>();
    let mut display = String::new();
    let refused = change_user(app, req, |db| {
        if db::run(db, "UPDATE users SET auth_secret_hash = ? WHERE user_id = ?", (hash_token(&token), user))? != 1 {
            return refuse(format!("No such user: {user}"));
        }
        audit(db, None, Some(req.admin()), "user_token_rotated", Some(json!({ "user_id": user })))?;
        display = db::value(db, "SELECT display_name FROM users WHERE user_id = ?", [user])?.unwrap_or_default();
        Ok(None)
    })?;
    refused.map_or_else(|| show_token(app, req, user, &display, &token, "rotated"), Ok)
}

pub fn user_delete(app: &App, req: &mut Req) -> Result<Resp> {
    let user = &req.args[0];
    let resp = change_user(app, req, |db| {
        if user == req.admin() {
            return refuse("You can't delete the user you're signed in as.");
        }
        if db::run(db, "DELETE FROM users WHERE user_id = ?", [user])? == 0 {
            return refuse(format!("No such user: {user}"));
        }
        audit(db, None, Some(req.admin()), "user_deleted", Some(json!({ "user_id": user })))?;
        Ok(Some(format!("Deleted user '{user}'.")))
    })?;
    Ok(resp.unwrap())
}

pub fn user_toggle_admin(app: &App, req: &mut Req) -> Result<Resp> {
    let grant = req.form("grant")? == "1";
    let user = &req.args[0];
    let resp = change_user(app, req, |db| {
        if user == req.admin() {
            return refuse("You can't change your own admin flag from here. Use the CLI on the server.");
        }
        if db::run(db, "UPDATE users SET is_admin = ? WHERE user_id = ?", (grant, user))? == 0 {
            return refuse(format!("No such user: {user}"));
        }
        let (event, word) = if grant { ("user_admin_granted", "Granted") } else { ("user_admin_revoked", "Revoked") };
        audit(db, None, Some(req.admin()), event, Some(json!({ "user_id": user })))?;
        Ok(Some(format!("{word} admin for '{user}'.")))
    })?;
    Ok(resp.unwrap())
}
