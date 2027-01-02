//! How long recent requests took, for the dashboard. Kept in memory only: the
//! Python server also logs every request to a file, which costs SD card writes.

use std::cell::RefCell;
use std::collections::{BTreeMap, VecDeque};
use std::sync::Mutex;
use std::time::Instant;

use serde::Serialize;

use crate::http::Req;
use crate::{lock, util};

const KEPT: usize = 1000;

#[derive(Clone, Serialize)]
pub struct Entry {
    pub id: u64,
    pub ts: f64,
    pub method: String,
    pub path: String,
    pub route: &'static str,
    pub remote_ip: String,
    pub status: u16,
    pub duration_ms: f64,
    pub bytes_in: u64,
    pub bytes_out: u64,
    pub spans: Vec<Span>,
}

#[derive(Clone, Serialize)]
pub struct Span {
    n: &'static str,
    ms: f64,
}

#[derive(Serialize)]
pub struct Route {
    pub route: String,
    pub count: usize,
    pub p50: f64,
    pub p95: f64,
    pub p99: f64,
    pub max: f64,
}

pub struct Perf {
    pub enabled: bool,
    recent: Mutex<(u64, VecDeque<Entry>)>,
}

thread_local! {
    static SPANS: RefCell<Vec<Span>> = const { RefCell::new(Vec::new()) };
}

/// Starts a new request on this thread.
pub fn begin() {
    SPANS.with_borrow_mut(Vec::clear);
}

/// Times one step of the current request.
pub fn span<T>(name: &'static str, work: impl FnOnce() -> T) -> T {
    let start = Instant::now();
    let out = work();
    SPANS.with_borrow_mut(|s| s.push(Span { n: name, ms: ms(start) }));
    out
}

fn ms(start: Instant) -> f64 {
    start.elapsed().as_secs_f64() * 1000.0
}

impl Perf {
    pub fn new() -> Perf {
        let setting = std::env::var("SHARED_WORLD_PROFILER").unwrap_or_default().to_lowercase();
        Perf { enabled: !matches!(&*setting, "0" | "off" | "false" | "no"), recent: Mutex::default() }
    }

    pub fn record(&self, req: &Req, status: u16, bytes_out: u64, started: Instant) {
        if !self.enabled {
            return;
        }
        let forwarded = req.header("x-forwarded-for").and_then(|h| h.split(',').next()).unwrap_or("").trim();
        let mut entry = Entry {
            id: 0,
            ts: util::now_f64(),
            method: req.method.clone(),
            path: req.path.chars().take(200).collect(),
            route: req.endpoint,
            remote_ip: if forwarded.is_empty() {
                req.peer.ip().to_string()
            } else {
                forwarded.chars().take(64).collect()
            },
            status,
            duration_ms: ms(started),
            bytes_in: req.body.received,
            bytes_out,
            spans: SPANS.take(),
        };
        let (last, recent) = &mut *lock(&self.recent);
        *last += 1;
        entry.id = *last;
        if recent.len() == KEPT {
            recent.pop_front();
        }
        recent.push_back(entry);
    }

    /// The newest matching entries, and where the next page starts.
    pub fn query(
        &self,
        limit: usize,
        before: Option<u64>,
        route: Option<&str>,
        min_ms: f64,
        since: f64,
    ) -> (Vec<Entry>, Option<u64>) {
        let found: Vec<Entry> = lock(&self.recent)
            .1
            .iter()
            .rev()
            .filter(|e| {
                before.is_none_or(|id| e.id < id)
                    && route.is_none_or(|r| r == e.route || r == e.path)
                    && e.duration_ms >= min_ms
                    && e.ts >= since
            })
            .take(limit)
            .cloned()
            .collect();
        let next = if found.len() == limit { found.last().map(|e| e.id) } else { None };
        (found, next)
    }

    pub fn slowest(&self, limit: usize, seconds: f64) -> Vec<Entry> {
        let mut found = self.query(KEPT, None, None, 0.0, util::now_f64() - seconds).0;
        found.sort_by(|a, b| b.duration_ms.total_cmp(&a.duration_ms));
        found.truncate(limit);
        found
    }

    /// Times per route, slowest first.
    pub fn routes(&self, seconds: f64) -> Vec<Route> {
        let since = util::now_f64() - seconds;
        let mut times: BTreeMap<String, Vec<f64>> = BTreeMap::new();
        for e in lock(&self.recent).1.iter().filter(|e| e.ts >= since) {
            let name = if e.route.is_empty() { &e.path } else { e.route };
            times.entry(name.to_owned()).or_default().push(e.duration_ms);
        }
        let mut out: Vec<Route> = times
            .into_iter()
            .map(|(route, mut times)| {
                times.sort_by(f64::total_cmp);
                let at = |share: f64| times[((times.len() as f64 * share) as usize).min(times.len() - 1)];
                Route { route, count: times.len(), p50: at(0.5), p95: at(0.95), p99: at(0.99), max: at(1.0) }
            })
            .collect();
        out.sort_by(|a, b| b.p95.total_cmp(&a.p95));
        out
    }
}
