//! Which code answers which address, and who may ask.

use rusqlite::Connection;

use crate::db::{self, Json, number, text};
use crate::http::{self, Req, Resp};
#[cfg(feature = "test-hooks")]
use serde_json::json;

use crate::util::{self, hash_token, same_secret};
use crate::{App, Result, abort, admin, log, store, worlds};

type Handler = fn(&App, &mut Req) -> Result<Resp>;

struct Route {
    method: &'static str,
    /// `{}` stands for one part of the path.
    path: &'static str,
    /// The name in the Python server, which the dashboard shows.
    name: &'static str,
    handler: Handler,
}

const fn route(method: &'static str, path: &'static str, name: &'static str, handler: Handler) -> Route {
    Route { method, path, name, handler }
}

/// Everything under /admin needs an admin, except signing in and out.
const OPEN: [&str; 3] = ["admin_login", "admin_login_submit", "admin_logout"];

#[rustfmt::skip]
static ROUTES: &[Route] = &[
    route("GET",  "/api/health", "health", worlds::health),
    route("GET",  "/api/worlds", "list_worlds", worlds::list),
    route("POST", "/api/worlds", "create_world", worlds::create),
    route("GET",  "/api/worlds/{}/status", "world_status", worlds::status),
    route("GET",  "/api/worlds/{}/manifest", "world_manifest", worlds::manifest),
    route("GET",  "/api/worlds/{}/versions", "world_versions", worlds::versions),
    route("POST", "/api/worlds/{}/invites", "create_invite", worlds::invite),
    route("POST", "/api/worlds/{}/lease/acquire", "lease_acquire", worlds::acquire),
    route("POST", "/api/worlds/{}/lease/renew", "lease_renew", worlds::renew),
    route("POST", "/api/worlds/{}/lease/release", "lease_release", worlds::release),
    route("POST", "/api/worlds/{}/recovery/discard", "recovery_discard", worlds::discard),
    route("POST", "/api/worlds/{}/commit", "commit_world", worlds::commit),
    route("POST", "/api/worlds/{}/checkpoint", "checkpoint_world", worlds::checkpoint),
    route("POST", "/api/invites/redeem", "redeem_invite", worlds::redeem),
    route("POST", "/api/objects/missing", "objects_missing", store::missing),
    route("POST", "/api/objects/_batch", "put_objects_batch", store::put_batch),
    route("POST", "/api/objects/_fetch", "fetch_objects_batch", store::fetch_batch),
    route("PUT",  "/api/objects/{}", "put_object", store::put_object),
    route("GET",  "/api/objects/{}", "get_object", store::get_object),
    route("POST", "/api/manifests", "post_manifest", store::post_manifest),
    route("POST", "/api/manifests/_changes", "post_manifest_changes", store::post_manifest_changes),
    route("GET",  "/api/manifests/{}", "get_manifest", store::get_manifest),
    route("GET",  "/api/admin/storage", "admin_storage", worlds::storage),
    route("GET",  "/api/admin/audit-events", "admin_audit", worlds::audit_events),

    route("GET",  "/static/{}", "static", admin::static_file),
    route("GET",  "/admin/login", "admin_login", admin::login),
    route("POST", "/admin/login", "admin_login_submit", admin::login_submit),
    route("POST", "/admin/logout", "admin_logout", admin::logout),
    route("GET",  "/admin", "admin_dashboard", admin::dashboard),
    route("GET",  "/admin/", "admin_dashboard", admin::dashboard),
    route("GET",  "/admin/_partials/dashboard", "admin_partial_dashboard", admin::partial_dashboard),
    route("GET",  "/admin/_partials/dashboard/top", "admin_partial_dashboard_top", admin::partial_top),
    route("GET",  "/admin/_partials/dashboard/worlds", "admin_partial_dashboard_worlds", admin::partial_worlds),
    route("GET",  "/admin/_partials/gc/progress", "admin_partial_gc_progress", admin::partial_gc),
    route("POST", "/admin/gc", "admin_gc", admin::gc),
    route("GET",  "/admin/api/gc/status", "admin_gc_status", admin::gc_status),
    route("GET",  "/admin/api/perf", "admin_api_perf", admin::perf),
    route("GET",  "/admin/api/perf/aggregates", "admin_api_perf_aggregates", admin::perf_routes),
    route("GET",  "/admin/config", "admin_config", admin::config),
    route("GET",  "/admin/_partials/config", "admin_partial_config", admin::partial_config),
    route("GET",  "/admin/events", "admin_events", admin::events),
    route("GET",  "/admin/_partials/events", "admin_partial_events", admin::partial_events),
    route("GET",  "/admin/users", "admin_users", admin::users),
    route("GET",  "/admin/_partials/users", "admin_partial_users", admin::partial_users),
    route("POST", "/admin/users/new", "admin_users_create", admin::user_create),
    route("POST", "/admin/users/{}/rotate", "admin_users_rotate", admin::user_rotate),
    route("POST", "/admin/users/{}/delete", "admin_users_delete", admin::user_delete),
    route("POST", "/admin/users/{}/admin", "admin_users_toggle_admin", admin::user_toggle_admin),
    route("GET",  "/admin/worlds/{}", "admin_world_detail", admin::world),
    route("GET",  "/admin/worlds/{}/_partials/content", "admin_partial_world_detail_content", admin::partial_world),
    route("POST", "/admin/worlds/{}/release-lease", "admin_force_release", admin::force_release),
    route("POST", "/admin/worlds/{}/rollback", "admin_rollback", admin::rollback),
    route("POST", "/admin/worlds/{}/delete", "admin_delete_world", admin::delete_world),
    route("POST", "/admin/worlds/{}/promote-checkpoint", "admin_promote_checkpoint", admin::promote_checkpoint),
    route("POST", "/admin/worlds/{}/clear-recovery", "admin_clear_recovery", admin::clear_recovery),
    route("POST", "/admin/worlds/{}/acl/grant", "admin_acl_grant", admin::acl_grant),
    route("POST", "/admin/worlds/{}/acl/revoke", "admin_acl_revoke", admin::acl_revoke),
    route("POST", "/admin/worlds/{}/invites/create", "admin_invite_create", admin::invite_create),
    route("POST", "/admin/worlds/{}/invites/revoke", "admin_invite_revoke", admin::invite_revoke),
    route("POST", "/admin/worlds/{}/versions/{}/pin", "admin_pin_version", admin::pin),
    route("POST", "/admin/worlds/{}/versions/{}/unpin", "admin_unpin_version", admin::unpin),
];

/// "METHOD path name" of every route, for a test that compares the two servers.
pub fn list() -> String {
    ROUTES.iter().map(|r| format!("{} {} {}\n", r.method, r.path, r.name)).collect()
}

pub fn path_of(name: &str) -> Option<&'static str> {
    ROUTES.iter().find(|r| r.name == name).map(|r| r.path)
}

pub enum Found {
    Route(Handler),
    OtherMethod,
    Nothing,
}

fn find(req: &mut Req, segments: &[String]) -> Found {
    let mut found = Found::Nothing;
    for route in ROUTES {
        let mut args = Vec::new();
        let mut parts = route.path.split('/').skip(1);
        let matches = segments.iter().all(|segment| match parts.next() {
            Some("{}") if !segment.is_empty() => {
                args.push(segment.clone());
                true
            }
            part => part == Some(segment),
        }) && parts.next().is_none();
        if matches && route.method == req.method {
            req.endpoint = route.name;
            req.args = args;
            return Found::Route(route.handler);
        } else if matches {
            found = Found::OtherMethod;
        }
    }
    found
}

pub fn respond(app: &App, req: &mut Req, segments: &[String]) -> Resp {
    let result = answer(app, req, segments);
    match result {
        Ok(resp) => resp,
        Err(fail) => http::failure(app, req, fail),
    }
}

fn answer(app: &App, req: &mut Req, segments: &[String]) -> Result<Resp> {
    #[cfg(feature = "test-hooks")]
    if segments[0] == "_test" {
        return test_hook(app, req, &segments[1..].join("/"));
    }
    let found = find(req, segments);
    let handler = match found {
        Found::Route(handler) => Some(handler),
        _ => None,
    };
    match &*segments[0] {
        "admin" | "static" => {
            if req.method == "POST" && req.path != "/admin/login" {
                check_csrf(req)?;
            }
            let needs_admin = segments[0] == "admin" && handler.is_some() && !OPEN.contains(&req.endpoint);
            if needs_admin && let Some(refusal) = check_admin(app, req)? {
                return Ok(refusal);
            }
        }
        _ if req.path == "/api/health" => {}
        _ => check_bearer(app, req)?,
    }
    match handler {
        Some(handler) => handler(app, req),
        None => Err(http::not_found(found)),
    }
}

/// Whoever the request's token belongs to.
pub fn bearer_user(db: &Connection, req: &Req) -> Result<Option<Json>> {
    let Some(token) = req.header("authorization").and_then(|h| h.strip_prefix("Bearer ")) else { return Ok(None) };
    db::row(
        db,
        "SELECT user_id, display_name, last_used_at FROM users WHERE auth_secret_hash = ?",
        [hash_token(token.trim())],
    )
}

/// While no users are registered, everyone may do everything, and the server
/// believes the account that a request names.
fn check_bearer(app: &App, req: &mut Req) -> Result<()> {
    let said = worlds::said_api(req);
    if said.unwrap_or(1) < worlds::OLDEST_API {
        return abort(412, "This server needs a newer Shared World mod");
    }
    let db = app.db()?;
    if !db::exists(&db, "SELECT 1 FROM users", ())? {
        return Ok(());
    }
    if !req.header("authorization").is_some_and(|h| h.starts_with("Bearer ")) {
        return abort(401, "bearer token required");
    }
    let Some(user) = bearer_user(&db, req)? else { return abort(401, "invalid bearer token") };
    let id = text(&user, "user_id").unwrap_or_default().to_owned();
    // For the dashboard. Once a minute is enough, and keeps requests that only
    // read from waiting for their turn to write.
    let now = util::now();
    if number(&user, "last_used_at").unwrap_or(0) < now - 60 {
        let noted = said
            .map_or(Ok(()), |api| worlds::remember_api(&db, Some(&id), api))
            .and_then(|()| db::run(&db, "UPDATE users SET last_used_at = ? WHERE user_id = ?", (now, &id)));
        if let Err(e) = noted {
            // A full disk must not stop people from downloading their worlds.
            log!("WARNING", "could not note when {id} was last seen: {e}");
        }
    }
    req.user = Some((id, text(&user, "display_name").unwrap_or_default().to_owned()));
    Ok(())
}

/// The token in the `csrf` cookie has to come back in a header or form field,
/// which other sites can't do. See docs/admin-wire-contract.md.
fn check_csrf(req: &mut Req) -> Result<()> {
    let mut sent = req.form("csrf_token")?;
    if sent.is_empty() {
        sent = req.header("x-csrf-token").unwrap_or("").to_owned();
    }
    match req.cookie(admin::CSRF_COOKIE) {
        Some(cookie) if !sent.is_empty() && same_secret(cookie, &sent) => Ok(()),
        _ => abort(403, "csrf token mismatch"),
    }
}

/// Returns the answer for someone who isn't signed in.
fn check_admin(app: &App, req: &mut Req) -> Result<Option<Resp>> {
    let Some(user) = req.cookie(admin::AUTH_COOKIE).and_then(|c| admin::verify(app, c)) else {
        let to =
            format!("/admin/login?next={}", form_urlencoded::byte_serialize(req.path.as_bytes()).collect::<String>());
        return Ok(Some(if req.is_htmx() { Resp::empty(401).with("hx-redirect", to) } else { Resp::redirect(&to) }));
    };
    // So that removing an admin works at once, and not when the cookie expires.
    if !worlds::is_admin(&*app.db()?, &user)? {
        return abort(403, "admin access revoked — sign in again");
    }
    req.admin = Some(user);
    Ok(None)
}

/// What tests need to do that nobody else may.
#[cfg(feature = "test-hooks")]
fn test_hook(app: &App, req: &mut Req, what: &str) -> Result<Resp> {
    match what {
        "clock" => {
            let text = String::from_utf8_lossy(&req.body.read_all(100)?).into_owned();
            util::set_clock(text.trim().parse::<f64>().unwrap_or(0.0) as i64);
            Ok(Resp::json(&json!("ok")))
        }
        "gc" => {
            let window = req.query("window").and_then(|w| w.parse().ok());
            if req.query("shares").is_some() {
                worlds::delete_abandoned_shares(&*app.db()?)?;
            }
            Ok(Resp::json(&app.clean_up(window.unwrap_or(app.cfg.gc_safety_seconds))?))
        }
        "recover" => {
            crate::recovery::run(app)?;
            Ok(Resp::json(&json!("ok")))
        }
        // Forgets what is in memory, like a restart.
        "forget" => {
            app.load_index()?;
            Ok(Resp::json(&json!("ok")))
        }
        _ => abort(404, "no such hook"),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn names_are_unique_per_method_and_path() {
        let mut seen = std::collections::HashSet::new();
        for r in ROUTES {
            assert!(seen.insert((r.method, r.path)), "{} {}", r.method, r.path);
            assert!(r.path.starts_with("/api/") || r.path.starts_with("/admin") || r.path.starts_with("/static/"));
        }
    }
}
