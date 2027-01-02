//! The dashboard's pages. They are the Python server's own templates, built into
//! this program, so there is one copy of them to change.

use std::fmt::Write;
use std::sync::OnceLock;

use minijinja::value::{Kwargs, ValueKind};
use minijinja::{AutoEscape, Environment, Error, ErrorKind, Value};

use crate::http::{Req, Resp};
use crate::{Result, admin, routes, util};

macro_rules! templates {
    ($($name:literal)*) => {
        &[$(($name, include_str!(concat!("../../server/templates/", $name)))),*]
    };
}

static TEMPLATES: &[(&str, &str)] = templates! {
    "_config_content.html" "_dashboard_content.html" "_dashboard_top.html" "_dashboard_worlds.html"
    "_events_content.html" "_gc_progress.html" "_users_content.html" "_world_detail_content.html"
    "base.html" "config.html" "dashboard.html" "events.html" "login.html" "token_shown.html" "users.html"
    "world_detail.html"
};

pub const STYLE: &str = include_str!("../../server/static/style.css");
pub const HTMX: &str = include_str!("../../server/static/htmx.min.js");

pub fn escape(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    for c in text.chars() {
        match c {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&#34;"),
            '\'' => out.push_str("&#39;"),
            c => out.push(c),
        }
    }
    out
}

/// Seconds since 1970, or None for nothing and 0.
fn seconds(value: &Value) -> Option<i64> {
    f64::try_from(value.clone()).ok().map(|s| s as i64).filter(|&s| s != 0)
}

fn relative_time(value: Value) -> String {
    let Some(at) = seconds(&value) else { return "never".into() };
    match util::now() - at {
        ..0 => "in the future".into(),
        d @ 0..60 => format!("{d}s ago"),
        d @ 60..3600 => format!("{}m ago", d / 60),
        d @ 3600..86400 => format!("{}h ago", d / 3600),
        d => format!("{}d ago", d / 86400),
    }
}

fn absolute_time(value: Value) -> String {
    seconds(&value).map_or("—".into(), util::local_time)
}

/// Flask's `url_for`: fills in the path, and puts what is left in the query.
fn url_for(name: &str, kwargs: Kwargs) -> std::result::Result<String, Error> {
    let Some(pattern) = routes::path_of(name) else {
        return Err(Error::new(ErrorKind::InvalidOperation, format!("no page called {name}")));
    };
    let encode = |text: &str| form_urlencoded::byte_serialize(text.as_bytes()).collect::<String>().replace('+', "%20");
    let mut url = String::new();
    let mut in_path = ["world_id", "user_id", "filename", "version"].into_iter().filter(|n| kwargs.has(n));
    for (i, part) in pattern.split("{}").enumerate() {
        if i > 0 {
            let missing = || Error::new(ErrorKind::MissingArgument, format!("{name} needs another part"));
            let value: Value = kwargs.get(in_path.next().ok_or_else(missing)?)?;
            url.push_str(&encode(&value.to_string()));
        }
        url.push_str(part);
    }
    let mut separator = '?';
    for name in ["page", "system"] {
        let value: Option<Value> = kwargs.get(name)?;
        if let Some(value) = value.filter(|v| !v.is_none() && !v.is_undefined()) {
            write!(url, "{separator}{name}={}", encode(&value.to_string())).unwrap();
            separator = '&';
        }
    }
    kwargs.assert_all_used()?;
    Ok(url)
}

fn thousands(n: i64) -> String {
    let digits = n.unsigned_abs().to_string();
    let mut out = String::new();
    for (i, c) in digits.chars().enumerate() {
        if i > 0 && (digits.len() - i).is_multiple_of(3) {
            out.push(',');
        }
        out.push(c);
    }
    if n < 0 { format!("-{out}") } else { out }
}

fn environment() -> Environment<'static> {
    let mut env = Environment::new();
    for (name, source) in TEMPLATES {
        // The pages tell admins which commands to run.
        let source = source.replace("python sync_server.py", "shared-world-server");
        env.add_template_owned(*name, source).expect("a template is broken");
    }
    env.add_filter("relative_time", relative_time);
    env.add_filter("absolute_time", absolute_time);
    env.add_function("url_for", url_for);
    // Write values like Python does.
    env.set_formatter(|out, state, value| {
        let escaped = !matches!(state.auto_escape(), AutoEscape::None) && !value.is_safe();
        match value.kind() {
            ValueKind::None => out.write_str("None")?,
            ValueKind::Bool => out.write_str(if value.is_true() { "True" } else { "False" })?,
            ValueKind::String if escaped => out.write_str(&escape(value.as_str().unwrap_or_default()))?,
            _ => write!(out, "{value}")?,
        }
        Ok(())
    });
    // The methods of Python's dict and str that the templates call.
    env.set_unknown_method_callback(|_, value, method, args| match (value.kind(), method, args) {
        (ValueKind::Map, "get", [key]) => {
            Ok(Some(value.get_item(key)?).filter(|v| !v.is_undefined()).unwrap_or(().into()))
        }
        // A list of pairs, so that it keeps its order.
        (ValueKind::Seq, "items", []) => Ok(value.clone()),
        (ValueKind::String, "startswith", [start]) => {
            Ok(value.as_str().unwrap_or_default().starts_with(start.as_str().unwrap_or_default()).into())
        }
        (ValueKind::String, "format", [n]) if value.as_str() == Some("{:,}") => {
            Ok(thousands(i64::try_from(n.clone())?).into())
        }
        _ => Err(Error::new(ErrorKind::UnknownMethod, format!("no method {method}"))),
    });
    env
}

/// Renders a page or a part of one. Messages waiting for the admin are shown on
/// whole pages, and cleared.
pub fn render(req: &Req, template: &str, context: Value) -> Result<Resp> {
    // Only made once someone opens the dashboard.
    static ENVIRONMENT: OnceLock<Environment> = OnceLock::new();
    let env = ENVIRONMENT.get_or_init(environment);
    let whole = !template.starts_with('_');
    let messages = if whole { admin::waiting_messages(req) } else { Vec::new() };
    let cleared = !messages.is_empty();
    let user = req.admin.as_ref().map(|user| minijinja::context! { user_id => user });
    let html = env.get_template(template)?.render(minijinja::context! {
        g => minijinja::context! { admin_user => user },
        request => minijinja::context! { endpoint => req.endpoint },
        csrf_token => req.cookie(admin::CSRF_COOKIE).unwrap_or(""),
        server_version => crate::VERSION,
        get_flashed_messages => Value::from_function(move |_: Kwargs| messages.clone()),
        ..context
    })?;
    let resp = Resp::html(200, html);
    Ok(if cleared {
        resp.with("set-cookie", admin::cookie_removal(admin::MESSAGE_COOKIE))
    } else if whole {
        resp
    } else {
        resp.with("cache-control", "no-store")
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn python_style_helpers() {
        assert_eq!(thousands(1234567), "1,234,567");
        assert_eq!(thousands(-123), "-123");
        assert_eq!(escape("<a href='x'>\"&"), "&lt;a href=&#39;x&#39;&gt;&#34;&amp;");
        let env = environment();
        let html = |source: &str| env.render_str(source, minijinja::context! { t => true, n => (), f => 2.0 }).unwrap();
        assert_eq!(html("{{ t }} {{ n }} {{ f }}"), "True None 2.0");
        assert_eq!(
            html("{{ url_for('admin_pin_version', world_id='a b', version=3) }}"),
            "/admin/worlds/a%20b/versions/3/pin"
        );
        assert_eq!(html("{{ url_for('admin_events', page=2, system=none) }}"), "/admin/events?page=2");
        assert_eq!(html("{{ url_for('admin_dashboard') }}"), "/admin/");
    }
}
