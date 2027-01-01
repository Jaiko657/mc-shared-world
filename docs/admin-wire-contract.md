# Admin UI — HTTP wire contract v1

**Status:** frozen at v1 (as of server v1.1.12).
**Audience:** humans writing the Rust/axum reimplementation of this
server. The Python implementation in `server/sync_server.py` is the
reference; this document records the contract the rewrite must
preserve.

**Guiding principle:** no Flask-isms on the wire. Every endpoint here
can be implemented by a stateless handler reading cookies and request
headers. No server-side session store, no per-request flash queue.

Conformance: `server/tests/test_wire_contract.py`,
`server/tests/test_stateless_cookies.py`,
`server/tests/test_nav_shell.py`,
`server/tests/test_world_detail_htmx.py`,
`server/tests/test_admin_pages_htmx.py`,
`server/tests/test_admin_partials.py`. Same suite (over HTTP) will
exercise the Rust port to prove byte-shape parity.

---

## 1. Authentication: signed-cookie `admin_auth`

Cookie name: `admin_auth`.
Attributes: `HttpOnly; Secure; SameSite=Lax; Max-Age=86400`.

Value format:

    v1.<b64u(payload)>.<b64u(hmac_sha256(SECRET_KEY, "v1." + b64u(payload)))>

- `b64u` is URL-safe base64 with no padding.
- `payload` is JSON: `{"uid": "<user_id>", "iat": <unix>, "exp": <unix + 86400>}`.
- `SECRET_KEY` is the shared signing key (32 random bytes; persisted at
  `<data_dir>/secret_key.bin`, overridable via `SHARED_WORLD_SECRET_KEY`).

Verification (must match exactly to be portable):

1. Split on `.` from the right into `(prefix, body, mac)`.
2. Require `prefix == "v1"`.
3. Recompute `expected = hmac_sha256(SECRET_KEY, prefix + "." + body)`.
4. `hmac.compare_digest(b64u_decode(mac), expected)` — constant-time.
5. Decode `payload = json.loads(b64u_decode(body))`.
6. Require `payload.exp > now()`.
7. Return `payload.uid`.

Any other path returns "no auth," not an error.

The verifier is the only thing the Rust port needs to share with this
server. The signing key bytes are identical; the canonical JSON output
of `payload` is identical (no whitespace, `","` and `":"` separators in
that order); the MAC bytes are identical. As long as both sides agree
on `SECRET_KEY` they can validate each other's cookies.

After verification, `admin_required` does a single DB read against
`users` to check the row still exists and is still admin. This is the
*only* server-side state in the auth path and exists to make revocation
take effect within one request — without it, a deleted user could ride
their unexpired cookie until 24h passed.

## 2. CSRF: double-submit cookie `csrf`

Cookie name: `csrf`.
Attributes: `Secure; SameSite=Strict; Max-Age=86400`. **Not HttpOnly** —
JavaScript must read it so htmx can echo it.

Value: 32 random URL-safe bytes (`secrets.token_urlsafe(32)`).

Issued together with `admin_auth` on a successful `POST /admin/login`.
Cleared together on `POST /admin/logout`.

Verification on every state-changing admin POST (except `/admin/login`):

1. Look up the submitted token: either header `X-CSRF-Token`, or form
   field `csrf_token`.
2. Look up cookie `csrf`.
3. `hmac.compare_digest(cookie, submitted)`.
4. Pass → continue. Fail → `abort(403, "csrf token mismatch")`.

`<body hx-headers='{"X-CSRF-Token": "{{ csrf_token }}"}'>` in
`base.html` ensures every htmx fetch echoes the cookie value as the
header. Form-based POSTs continue to use the hidden `csrf_token` input.
Both paths verify against the same cookie.

## 3. Request headers we read

| Header | Meaning |
|---|---|
| `Cookie: admin_auth=…` | Signed admin session. See §1. |
| `Cookie: csrf=…` | CSRF token. See §2. |
| `X-CSRF-Token` | CSRF echo from htmx. See §2. |
| `X-Forwarded-Proto: https` | Trusted-proxy hint for cookie `Secure` flag. Caddy sets this. |
| `HX-Request: true` | Marks the request as htmx-originated (vs. direct browser nav). |
| `HX-Target` | The DOM id htmx is about to swap. Used for debugging only. |
| `HX-Boosted: true` | Set by `hx-boost`. Treated as direct GET, not a fragment swap. |

## 4. Response headers we set

| Header | Meaning |
|---|---|
| `Set-Cookie: admin_auth=…; HttpOnly; Secure; SameSite=Lax` | Set on login. |
| `Set-Cookie: csrf=…; Secure; SameSite=Strict` | Set on login. |
| `Cache-Control: no-store` | Every fragment response. Stops the browser caching stale HTML on auto-refresh ticks. |
| `HX-Redirect: <url>` | Tells htmx to full-window-navigate. Used on auth expiry (401), logout, and `admin_delete_world` (the world is gone, no fragment to swap). |
| `HX-Trigger: {"<event>": <payload>}` | JSON object whose keys become CustomEvent names fired on `document.body` after the swap. |

## 5. HX-Trigger events

| Event | Payload shape | Effect |
|---|---|---|
| `toast` | `{level: "ok"\|"warn"\|"error", msg: string, duration_ms?: number}` | Appends a styled toast to `#toast-zone`. Auto-dismisses. Stateless replacement for Flask flash(). |
| `setTitle` | `{value: string}` | Updates `document.title`. Used by every nav-shell fragment route. |
| `setActiveNav` | `{value: "dashboard"\|"users"\|"events"\|"config"}` | Sets the `.active` class on the matching `<a data-nav="...">` and clears the others. |

Multiple events on one response are encoded as one JSON object:
`HX-Trigger: {"toast":{"level":"ok","msg":"…"},"setTitle":{"value":"…"}}`.

## 6. Status codes

| Code | When |
|---|---|
| 200 | Fragment renders (HX-Request) and full-page renders both. Also used for action responses that swap content + emit HX-Trigger toast. |
| 204 | Action endpoints that have no body to swap (e.g. Run-GC). Toast lives in HX-Trigger. |
| 302 | Non-htmx redirects only. htmx responses NEVER 302 — they use HX-Redirect. |
| 401 | htmx requests without a valid session. Always paired with `HX-Redirect: /admin/login?next=…`. |
| 403 | Authenticated but not admin; or CSRF mismatch. No automatic redirect. |

## 7. Dual-mode rendering

Every admin page exists as a template pair:

- `templates/<name>.html` — full page, extends `base.html`, includes the content fragment.
- `templates/<name>_content.html` — the page content only, swappable into `#admin-content`.

| Page | Full | Content fragment |
|---|---|---|
| Dashboard | `dashboard.html` | `_dashboard_content.html` |
| World detail | `world_detail.html` | `_world_detail_content.html` |
| Users | `users.html` | `_users_content.html` |
| Events | `events.html` | `_events_content.html` |
| Config | `config.html` | `_config_content.html` |

`render_admin_page("users", **ctx)` picks the right one based on
`HX-Request`. Direct page loads serve the full template (with shell).
Fragment GETs serve just the content.

## 8. Fragment route naming

- `/admin/_partials/<page>` — read fragments for top-level pages (dashboard, users, events, config). GET only. Each returns one fragment, `Cache-Control: no-store`, plus `HX-Trigger` with `setTitle` and `setActiveNav`.
- `/admin/worlds/<id>/_partials/content` — the world-detail content fragment. Same shape as above; no `setActiveNav` (world detail isn't a top-nav page).
- Mutating endpoints keep their human-meaningful URLs (`/admin/gc`, `/admin/worlds/<id>/acl/grant`, `/admin/users/new`). Their response is either a content fragment (region swap) or 204 with an `HX-Trigger` toast.

## 9. OOB swap convention

(Not currently used — every action endpoint re-renders its page's
content fragment in full. If granular per-region swaps become useful
later, the convention is: primary swap target first, additional regions
as `<div id="..." hx-swap-oob="true">…</div>` blocks in the same
response, each id matching a slot in the shell.)

## 10. Nav-shell

`base.html` carries `<main id="admin-content">`. Each top-nav `<a>` has:

```
hx-get="<partial-url>"
hx-target="#admin-content"
hx-swap="innerHTML show:window:top"
hx-push-url="<full-page-url>"
href="<full-page-url>"            (no-JS fallback)
data-nav="dashboard|users|events|config"
```

After the swap, htmx fires the `setTitle` and `setActiveNav` events
from `HX-Trigger`; `base.html`'s tiny JS handler updates
`document.title` and the `.active` class.

Sign-out is an htmx form posting to `/admin/logout`; server clears
both cookies and responds with `HX-Redirect: /admin/login`.

## 11. Conformance tests

Each test file pins one slice of the contract:

| File | Surface |
|---|---|
| `tests/test_admin_partials.py` | Dashboard partial endpoints (top / worlds / GC progress). |
| `tests/test_wire_contract.py` | `_is_htmx`, `set_hx_trigger`, `trigger_toast`, `hx_redirect`, base-shell shape, htmx-redirect on unauthed admin requests. |
| `tests/test_world_detail_htmx.py` | World-detail full page, content fragment, action endpoints in both htmx and legacy mode, fresh-invite inline render, delete-world HX-Redirect. |
| `tests/test_admin_pages_htmx.py` | Users / events / config partial routes, htmx user actions, inline token reveal, self-delete guard, events page htmx-armed links. |
| `tests/test_nav_shell.py` | Single-document shell: swap target, htmx-armed nav links with href fallback, `setTitle` + `setActiveNav` triggers, htmx logout. |
| `tests/test_stateless_cookies.py` | Signed-cookie round trip, tamper / expiry / garbage rejection, login sets both cookies, logout clears, admin_auth-alone is enough, double-submit CSRF passes / fails. |

Total: 110 tests passing.

## 12. Things that are NOT part of the contract

Surface that the Rust port is free to do differently:

- Internal Python helper names (`_is_htmx`, `_dashboard_context`, etc.) — these are not part of the wire.
- The persistence format of the rate-limit zones (handled by Caddy upstream).
- The fragment template implementation language (Jinja here; askama or maud in Rust). Only the rendered HTML matters.
- The `flash()` fallback for non-htmx POSTs. The Rust port is free to drop this if it decides not to support no-JS legacy clients; htmx is required for the admin UI from v1 onwards.

## 13. Things that the Rust port MUST preserve

- Every URL listed above + its method + its status code matrix.
- Every header in §3 (read) and §4 (set).
- HX-Trigger event names + payload shapes in §5.
- Signed-cookie format in §1, byte-for-byte.
- CSRF double-submit logic in §2.
- DOM ids that fragments depend on (`admin-content`, `dashboard-content`,
  `world-detail-content`, `users-content`, `events-content`,
  `config-content`, `toast-zone`, `gc-progress`, `fresh-token-banner`).
- The dual-template pair contract in §7 (direct GET → full shell;
  htmx GET → content fragment).
