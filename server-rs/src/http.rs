//! The HTTP side: hyper reads and writes on one thread, and each request is
//! answered by ordinary blocking code on a thread of its own. Those threads only
//! exist while there is work, so an idle server never wakes the processor.

use std::convert::Infallible;
use std::io::{self, BufRead, Read, Write};
use std::net::SocketAddr;
use std::pin::Pin;
use std::sync::Arc;
use std::task::{Context, Poll};
use std::time::{Duration, Instant};

use http_body_util::BodyExt;
use hyper::body::{Body as HttpBody, Bytes, Frame, Incoming, SizeHint};
use hyper::header::{HeaderMap, HeaderName, HeaderValue};
use hyper::{Request, Response, StatusCode};
use hyper_util::rt::{TokioIo, TokioTimer};
use serde::Serialize;
use serde_json::Value;
use tokio::net::TcpListener;
use tokio::runtime::Handle;
use tokio::sync::{Semaphore, mpsc, oneshot};
use tokio::time::timeout;

use crate::routes::{self, Found};
use crate::{App, Fail, Result, abort, log, perf};

/// How long a connection may say nothing in the middle of a request, or between
/// two. Caddy keeps idle connections for 2 minutes, so this has to be longer.
const SILENCE: Duration = Duration::from_secs(180);
/// The largest request body. Caddy allows the same.
const MAX_BODY: u64 = 1024 * 1024 * 1024;
const MAX_CONNECTIONS: usize = 256;
/// Reading and writing happens in pieces of this size.
const PIECE: usize = 64 * 1024;

// ---------------------------------------------------------------- requests --

pub struct Req {
    pub method: String,
    /// Decoded, for messages and the login redirect.
    pub path: String,
    /// The parts of the path that stand for something, such as the world's id.
    pub args: Vec<String>,
    pub endpoint: &'static str,
    pub query: Vec<(String, String)>,
    pub headers: HeaderMap,
    pub peer: SocketAddr,
    pub body: Body,
    form: Option<Vec<(String, String)>>,
    /// (id, display name) of whoever the bearer token belongs to.
    pub user: Option<(String, String)>,
    pub admin: Option<String>,
}

impl Req {
    pub fn header(&self, name: &str) -> Option<&str> {
        self.headers.get(name)?.to_str().ok()
    }

    pub fn query(&self, name: &str) -> Option<&str> {
        find(&self.query, name)
    }

    pub fn cookie(&self, name: &str) -> Option<&str> {
        self.headers.get_all("cookie").iter().filter_map(|h| h.to_str().ok()).flat_map(|h| h.split(';')).find_map(
            |pair| {
                let (key, value) = pair.trim().split_once('=')?;
                (key == name).then(|| value.trim_matches('"'))
            },
        )
    }

    pub fn user_id(&self) -> Option<&str> {
        self.user.as_ref().map(|(id, _)| &**id)
    }

    /// The signed-in admin, on routes that need one.
    pub fn admin(&self) -> &str {
        self.admin.as_deref().unwrap_or_default()
    }

    pub fn is_htmx(&self) -> bool {
        self.header("hx-request") == Some("true")
    }

    /// The body as a JSON object. Nothing, null and other empty values count as
    /// an empty one, and so does anything unreadable if `lenient`.
    pub fn json(&mut self, lenient: bool) -> Result<serde_json::Map<String, Value>> {
        let raw = self.body.read_all(16 * 1024 * 1024)?;
        match serde_json::from_slice(&raw) {
            Ok(Value::Object(map)) => Ok(map),
            Ok(Value::Null | Value::Bool(false)) => Ok(Default::default()),
            _ if lenient => Ok(Default::default()),
            Ok(_) => abort(400, "the body must be a JSON object"),
            Err(_) => abort(400, "The browser (or proxy) sent a request that this server could not understand."),
        }
    }

    /// A field of the submitted form, without spaces around it.
    pub fn form(&mut self, name: &str) -> Result<String> {
        if self.form.is_none() {
            let is_form =
                self.header("content-type").is_some_and(|t| t.starts_with("application/x-www-form-urlencoded"));
            let raw = if is_form { self.body.read_all(1024 * 1024)? } else { Vec::new() };
            self.form = Some(pairs(&raw));
        }
        Ok(find(self.form.as_ref().unwrap(), name).unwrap_or("").trim().to_owned())
    }
}

fn pairs(raw: &[u8]) -> Vec<(String, String)> {
    form_urlencoded::parse(raw).map(|(k, v)| (k.into_owned(), v.into_owned())).collect()
}

fn find<'a>(pairs: &'a [(String, String)], name: &str) -> Option<&'a str> {
    pairs.iter().find(|(k, _)| k == name).map(|(_, v)| &**v)
}

/// The request body, read as it arrives.
pub struct Body {
    incoming: Option<Incoming>,
    piece: Bytes,
    pub received: u64,
    failed: bool,
    runtime: Handle,
}

impl Body {
    pub fn read_all(&mut self, limit: u64) -> Result<Vec<u8>> {
        let mut out = Vec::new();
        self.take(limit + 1).read_to_end(&mut out)?;
        if out.len() as u64 > limit {
            return abort(413, "request too large");
        }
        Ok(out)
    }

    /// Reads and drops the rest. A client that is still sending would see a
    /// dropped connection instead of the answer.
    pub fn drain(&mut self) {
        while let Ok(piece) = self.fill_buf().map(<[u8]>::len) {
            if piece == 0 {
                break;
            }
            self.consume(piece);
        }
    }
}

impl BufRead for Body {
    fn fill_buf(&mut self) -> io::Result<&[u8]> {
        while self.piece.is_empty() && !self.failed {
            let Some(incoming) = self.incoming.as_mut() else { break };
            match self.runtime.block_on(async { timeout(SILENCE, incoming.frame()).await }) {
                Ok(Some(Ok(frame))) => {
                    if let Ok(data) = frame.into_data() {
                        self.received += data.len() as u64;
                        self.failed = self.received > MAX_BODY;
                        self.piece = data;
                    }
                }
                Ok(None) => self.incoming = None,
                Ok(Some(Err(_))) | Err(_) => self.failed = true,
            }
        }
        if self.failed {
            return Err(io::Error::new(io::ErrorKind::ConnectionAborted, "the request body was cut off"));
        }
        Ok(&self.piece)
    }

    fn consume(&mut self, amount: usize) {
        let _ = self.piece.split_to(amount);
    }
}

impl Read for Body {
    fn read(&mut self, out: &mut [u8]) -> io::Result<usize> {
        let piece = self.fill_buf()?;
        let n = piece.len().min(out.len());
        out[..n].copy_from_slice(&piece[..n]);
        self.consume(n);
        Ok(n)
    }
}

// --------------------------------------------------------------- responses --

type Producer = Box<dyn FnOnce(&mut Sender) -> io::Result<()> + Send>;

pub struct Resp {
    pub status: u16,
    pub headers: Vec<(&'static str, String)>,
    body: RespBody,
}

enum RespBody {
    Whole(Bytes),
    /// Written while it is being sent, with its length if that is known.
    Stream(Producer, Option<u64>),
}

impl Resp {
    pub fn new(status: u16, kind: &str, body: impl Into<Bytes>) -> Resp {
        Resp { status, headers: vec![("content-type", kind.into())], body: RespBody::Whole(body.into()) }
    }

    pub fn empty(status: u16) -> Resp {
        Resp { status, headers: Vec::new(), body: RespBody::Whole(Bytes::new()) }
    }

    pub fn json(body: &impl Serialize) -> Resp {
        Resp::json_status(200, body)
    }

    pub fn json_status(status: u16, body: &impl Serialize) -> Resp {
        Resp::new(status, "application/json", serde_json::to_vec(body).unwrap_or_default())
    }

    pub fn html(status: u16, body: String) -> Resp {
        Resp::new(status, "text/html; charset=utf-8", body)
    }

    pub fn stream(
        kind: &str,
        length: Option<u64>,
        write: impl FnOnce(&mut Sender) -> io::Result<()> + Send + 'static,
    ) -> Resp {
        Resp {
            status: 200,
            headers: vec![("content-type", kind.into())],
            body: RespBody::Stream(Box::new(write), length),
        }
    }

    pub fn redirect(to: &str) -> Resp {
        Resp::empty(302).with("location", to)
    }

    pub fn with(mut self, name: &'static str, value: impl Into<String>) -> Resp {
        self.headers.push((name, value.into()));
        self
    }
}

/// Where a streamed response is written to.
pub struct Sender {
    buffer: Vec<u8>,
    to: mpsc::Sender<io::Result<Bytes>>,
    runtime: Handle,
    sent: u64,
}

impl Write for Sender {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        if self.buffer.len() + bytes.len() > PIECE {
            self.flush()?;
        }
        let n = bytes.len().min(PIECE);
        self.buffer.extend_from_slice(&bytes[..n]);
        Ok(n)
    }

    fn flush(&mut self) -> io::Result<()> {
        if self.buffer.is_empty() {
            return Ok(());
        }
        let piece = Bytes::from(std::mem::replace(&mut self.buffer, Vec::with_capacity(PIECE)));
        self.sent += piece.len() as u64;
        match self.runtime.block_on(async { timeout(SILENCE, self.to.send(Ok(piece))).await }) {
            Ok(Ok(())) => Ok(()),
            _ => Err(io::Error::new(io::ErrorKind::BrokenPipe, "the client went away")),
        }
    }
}

/// What hyper sends.
enum Outgoing {
    Whole(Option<Bytes>),
    Stream(mpsc::Receiver<io::Result<Bytes>>, Option<u64>),
}

impl HttpBody for Outgoing {
    type Data = Bytes;
    type Error = io::Error;

    fn poll_frame(mut self: Pin<&mut Self>, cx: &mut Context) -> Poll<Option<io::Result<Frame<Bytes>>>> {
        match &mut *self {
            Outgoing::Whole(body) => Poll::Ready(body.take().map(|b| Ok(Frame::data(b)))),
            Outgoing::Stream(pieces, _) => pieces.poll_recv(cx).map(|p| p.map(|p| p.map(Frame::data))),
        }
    }

    fn is_end_stream(&self) -> bool {
        matches!(self, Outgoing::Whole(None))
    }

    fn size_hint(&self) -> SizeHint {
        match self {
            Outgoing::Whole(body) => SizeHint::with_exact(body.as_ref().map_or(0, |b| b.len() as u64)),
            Outgoing::Stream(_, Some(length)) => SizeHint::with_exact(*length),
            Outgoing::Stream(_, None) => SizeHint::default(),
        }
    }
}

pub fn reason(status: u16) -> &'static str {
    match status {
        // The names that the Python server uses, where they differ.
        413 => "Request Entity Too Large",
        _ => StatusCode::from_u16(status).ok().and_then(|s| s.canonical_reason()).unwrap_or("Error"),
    }
}

// ------------------------------------------------------------------ server --

pub fn serve(app: Arc<App>, host: &str, port: u16) -> io::Result<()> {
    let runtime = tokio::runtime::Builder::new_current_thread()
        .enable_io()
        .enable_time()
        .max_blocking_threads(app.cfg.threads)
        .thread_keep_alive(Duration::from_secs(5))
        .thread_stack_size(1024 * 1024)
        .build()?;
    runtime.block_on(async {
        let listener = TcpListener::bind((host, port)).await?;
        log!("INFO", "Serving on http://{}", listener.local_addr()?);
        let free = Arc::new(Semaphore::new(MAX_CONNECTIONS));
        loop {
            let permit = free.clone().acquire_owned().await.unwrap();
            let (stream, peer) = match listener.accept().await {
                Ok(accepted) => accepted,
                Err(e) => {
                    log!("WARNING", "could not accept a connection: {e}");
                    tokio::time::sleep(Duration::from_millis(200)).await;
                    continue;
                }
            };
            let _ = stream.set_nodelay(true);
            let app = app.clone();
            tokio::spawn(async move {
                let service = hyper::service::service_fn(|request| answer(app.clone(), peer, request));
                // An error here means that the client went away.
                let _ = hyper::server::conn::http1::Builder::new()
                    .timer(TokioTimer::new())
                    .header_read_timeout(SILENCE)
                    .max_buf_size(PIECE)
                    .serve_connection(TokioIo::new(stream), service)
                    .await;
                drop(permit);
            });
        }
    })
}

type Answer = Response<Outgoing>;

async fn answer(
    app: Arc<App>,
    peer: SocketAddr,
    request: Request<Incoming>,
) -> std::result::Result<Answer, Infallible> {
    let (to_client, head) = oneshot::channel();
    let runtime = Handle::current();
    // It runs to the end even if the client goes away, like a save that was
    // received whole should.
    tokio::task::spawn_blocking(move || handle(&app, peer, request, runtime, to_client));
    // Nothing arrives if the code above panicked.
    Ok(head.await.unwrap_or_else(|_| {
        let body = Bytes::from_static(br#"{"error":"Internal Server Error","message":"the server hit a bug"}"#);
        let mut response = Response::new(Outgoing::Whole(Some(body)));
        *response.status_mut() = StatusCode::INTERNAL_SERVER_ERROR;
        response
    }))
}

fn handle(
    app: &App,
    peer: SocketAddr,
    request: Request<Incoming>,
    runtime: Handle,
    to_client: oneshot::Sender<Answer>,
) {
    let started = Instant::now();
    let (parts, incoming) = request.into_parts();
    let raw_path = parts.uri.path();
    let segments: Vec<String> = raw_path.split('/').skip(1).map(decode).collect();
    let mut req = Req {
        method: if parts.method == "HEAD" { "GET".into() } else { parts.method.as_str().into() },
        path: format!("/{}", segments.join("/")),
        args: Vec::new(),
        endpoint: "",
        query: pairs(parts.uri.query().unwrap_or("").as_bytes()),
        headers: parts.headers,
        peer,
        body: Body {
            incoming: Some(incoming),
            piece: Bytes::new(),
            received: 0,
            failed: false,
            runtime: runtime.clone(),
        },
        form: None,
        user: None,
        admin: None,
    };
    perf::begin();
    let resp = routes::respond(app, &mut req, &segments);
    req.body.drain();

    let status = resp.status;
    let sent = send(resp, runtime, to_client);
    app.perf.record(&req, status, sent, started);
}

/// Returns the number of bytes sent.
fn send(resp: Resp, runtime: Handle, to_client: oneshot::Sender<Answer>) -> u64 {
    let (body, producer) = match resp.body {
        RespBody::Whole(bytes) => (Outgoing::Whole(Some(bytes)), None),
        RespBody::Stream(write, length) => {
            let (to, pieces) = mpsc::channel(1);
            (Outgoing::Stream(pieces, length), Some((write, to)))
        }
    };
    let mut sent = body.size_hint().exact().unwrap_or(0);
    let mut response = Response::new(body);
    *response.status_mut() = StatusCode::from_u16(resp.status).unwrap_or(StatusCode::INTERNAL_SERVER_ERROR);
    for (name, value) in &resp.headers {
        if let Ok(value) = HeaderValue::from_bytes(value.as_bytes()) {
            response.headers_mut().append(HeaderName::from_static(name), value);
        }
    }
    let _ = to_client.send(response);
    if let Some((write, to)) = producer {
        let mut sender = Sender { buffer: Vec::with_capacity(PIECE), to, runtime, sent: 0 };
        let result = write(&mut sender).and_then(|()| sender.flush());
        sent = sender.sent;
        if let Err(e) = result
            && e.kind() != io::ErrorKind::BrokenPipe
        {
            log!("WARNING", "a download stopped early: {e}");
            // Makes hyper drop the connection, so the client can't mistake
            // what it has for the whole.
            let _ = sender.runtime.block_on(async { timeout(SILENCE, sender.to.send(Err(e))).await });
        }
    }
    sent
}

fn decode(segment: &str) -> String {
    let bytes = segment.as_bytes();
    let digit = |i: usize| bytes.get(i).and_then(|&b| (b as char).to_digit(16));
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%'
            && let (Some(high), Some(low)) = (digit(i + 1), digit(i + 2))
        {
            out.push((high << 4 | low) as u8);
            i += 3;
        } else {
            out.push(bytes[i]);
            i += 1;
        }
    }
    String::from_utf8_lossy(&out).into_owned()
}

/// Turns an error into the answer that the mod expects, or a page for a browser.
pub fn failure(app: &App, req: &Req, fail: Fail) -> Resp {
    let (status, message) = match fail {
        Fail::Done(resp) => return *resp,
        Fail::Http(status, message) => (status, message),
        other if other.is_disk_full(app) => {
            log!("ERROR", "disk full while serving {}: {other}", req.path);
            // Empty SQLite's log, so that the space it already has can take the
            // next small writes, such as keeping a player's lease alive.
            let emptied = app.db().and_then(|db| Ok(db.query_row("PRAGMA wal_checkpoint(RESTART)", [], |_| Ok(()))?));
            if let Err(e) = emptied {
                log!("WARNING", "could not empty the database log: {e}");
            }
            (507, "the sync server's disk is full".into())
        }
        // Nobody is there to read the answer.
        Fail::Io(e) if e.kind() == io::ErrorKind::ConnectionAborted => (400, e.to_string()),
        other => {
            log!("ERROR", "{} {} failed: {other}", req.method, req.path);
            // The mod shows the message. A browser only needs to know that it failed.
            let message =
                if req.path.starts_with("/api/") { other.to_string() } else { "See the server's log.".into() };
            (500, message)
        }
    };
    if req.path.starts_with("/api/") {
        Resp::json_status(status, &serde_json::json!({"error": reason(status), "message": message}))
    } else {
        let name = reason(status);
        let message = crate::pages::escape(&message);
        Resp::html(
            status,
            format!(
                "<!doctype html>\n<html lang=en>\n<title>{status} {name}</title>\n<h1>{name}</h1>\n<p>{message}</p>\n"
            ),
        )
    }
}

pub fn not_found(found: Found) -> Fail {
    match found {
        Found::OtherMethod => Fail::Http(405, "The method is not allowed for the requested URL.".into()),
        _ => Fail::Http(404, NOT_FOUND.into()),
    }
}

pub const NOT_FOUND: &str = "The requested URL was not found on the server. If you entered the URL manually please \
                             check your spelling and try again.";

#[cfg(test)]
mod tests {
    use super::decode;

    #[test]
    fn decodes_paths() {
        assert_eq!(decode("a%20b%C3%A9"), "a bé");
        assert_eq!(decode("100%"), "100%");
        assert_eq!(decode("%zz%2F"), "%zz/");
    }
}
