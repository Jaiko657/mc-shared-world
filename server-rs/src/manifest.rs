//! Reading manifests: the list of files in a world, down to single chunks.

use std::borrow::Cow;
use std::collections::BTreeMap;
use std::fmt::Write;

use serde::Deserialize;
use serde_json::value::RawValue;

use crate::util::Hash;

type Checked<T> = std::result::Result<T, String>;

#[derive(Deserialize)]
struct Doc<'a> {
    format: i64,
    #[serde(borrow)]
    entries: Vec<Entry<'a>>,
}

#[derive(Deserialize)]
struct Entry<'a> {
    #[serde(borrow)]
    path: Cow<'a, str>,
    kind: Option<String>,
    hash: Option<Hash>,
    size: i64,
    chunks: Option<Vec<Chunk>>,
}

#[derive(Deserialize, Clone, Copy)]
struct Chunk {
    x: i64,
    z: i64,
    h: Hash,
    s: i64,
    t: i64,
}

impl Chunk {
    fn slot(&self) -> Checked<i64> {
        if (0..32).contains(&self.x) && (0..32).contains(&self.z) {
            Ok(self.z * 32 + self.x)
        } else {
            Err(format!("invalid chunk x={} z={}", self.x, self.z))
        }
    }
}

/// What the server needs to know about a valid manifest.
pub struct Manifest {
    pub total_size: i64,
    pub entry_count: usize,
    /// Each object once, sorted.
    pub objects: Vec<Hash>,
}

/// Must match ManifestPaths.validate in the mod.
fn valid_path(path: &str) -> bool {
    !path.is_empty()
        && path.chars().count() <= 1024
        && !path.contains(['\\', '\0'])
        && path.chars().nth(1) != Some(':')
        && path.split('/').all(|part| !matches!(part, "" | "." | ".."))
}

fn parse(raw: &[u8]) -> Checked<Doc<'_>> {
    serde_json::from_slice(raw).map_err(|e| e.to_string())
}

fn distinct(mut objects: Vec<Hash>) -> Vec<Hash> {
    objects.sort_unstable();
    objects.dedup();
    objects.shrink_to_fit();
    objects
}

impl Manifest {
    /// Checks everything except whether the objects are stored.
    pub fn check(raw: &[u8]) -> Checked<Manifest> {
        let doc = parse(raw)?;
        if doc.format != 1 {
            return Err("manifest format must be 1".into());
        }
        let mut objects = Vec::new();
        let mut total_size = 0i64;
        let mut last: Option<&str> = None;
        for e in &doc.entries {
            let path = &*e.path;
            if !valid_path(path) {
                return Err(format!("invalid manifest path: {path:?}"));
            }
            if last.is_some_and(|last| path <= last) {
                return Err(format!("entries not in canonical sort order at {path}"));
            }
            last = Some(path);
            total_size = Some(e.size)
                .filter(|&size| size >= 0)
                .and_then(|size| total_size.checked_add(size))
                .ok_or_else(|| format!("invalid entry size for {path}"))?;
            match (e.kind.as_deref(), e.hash, &e.chunks) {
                (None, Some(hash), _) => objects.push(hash),
                (None, None, _) => return Err(format!("invalid entry hash for {path}")),
                (Some("region"), _, Some(chunks)) => {
                    let mut last = -1;
                    for c in chunks {
                        let slot = c.slot()?;
                        if slot <= last {
                            return Err(format!("chunks not sorted by (z,x) at ({},{}) in {path}", c.x, c.z));
                        }
                        last = slot;
                        if c.s < 0 {
                            return Err(format!("invalid chunk size in {path}"));
                        }
                        objects.push(c.h);
                    }
                }
                (Some("region"), _, None) => return Err(format!("chunks must be an array for {path}")),
                (Some(kind), ..) => return Err(format!("unknown entry kind {kind:?} for {path}")),
            }
        }
        Ok(Manifest { total_size, entry_count: doc.entries.len(), objects: distinct(objects) })
    }

    /// The objects that an already stored manifest needs.
    pub fn objects(raw: &[u8]) -> Checked<Vec<Hash>> {
        let mut objects = Vec::new();
        for e in parse(raw)?.entries {
            if e.kind.as_deref() == Some("region") {
                objects.extend(e.chunks.ok_or("a region without chunks")?.iter().map(|c| c.h));
            } else {
                objects.push(e.hash.ok_or("a file without a hash")?);
            }
        }
        Ok(distinct(objects))
    }
}

/// How a manifest differs from one that is already stored. An entry replaces the
/// one with its path, except that a region lists only new or changed chunks, and
/// in `gone` the slots that are now empty.
#[derive(Deserialize)]
pub struct Changes<'a> {
    pub base: Hash,
    pub hash: Hash,
    #[serde(borrow)]
    entries: Vec<Change<'a>>,
    #[serde(borrow)]
    removed: Vec<Cow<'a, str>>,
}

#[derive(Deserialize)]
struct Change<'a> {
    #[serde(borrow)]
    path: Cow<'a, str>,
    kind: Option<String>,
    hash: Option<Hash>,
    size: i64,
    chunks: Option<Vec<Chunk>>,
    gone: Option<Vec<i64>>,
}

impl<'a> Changes<'a> {
    pub fn parse(raw: &'a [u8]) -> Checked<Changes<'a>> {
        serde_json::from_slice(raw).map_err(|e| e.to_string())
    }

    /// The canonical JSON that these changes turn `base` into. Entries that
    /// didn't change are copied as they are.
    pub fn apply(&self, base: &[u8]) -> Checked<Vec<u8>> {
        #[derive(Deserialize)]
        struct Base<'a> {
            #[serde(borrow)]
            entries: Vec<&'a RawValue>,
        }
        #[derive(Deserialize)]
        struct Named<'a> {
            #[serde(borrow)]
            path: Cow<'a, str>,
        }
        let doc: Base = serde_json::from_slice(base).map_err(|e| e.to_string())?;
        let mut entries: BTreeMap<Cow<str>, Cow<str>> = BTreeMap::new();
        for raw in doc.entries {
            let named: Named = serde_json::from_str(raw.get()).map_err(|e| e.to_string())?;
            entries.insert(named.path, Cow::Borrowed(raw.get()));
        }
        for path in &self.removed {
            entries.remove(path);
        }
        for change in &self.entries {
            let path = serde_json::to_string(&change.path).map_err(|e| e.to_string())?;
            let new = if change.kind.as_deref() == Some("region") {
                let mut chunks = BTreeMap::new();
                if let Some(old) = entries.get(&change.path) {
                    let old: Entry = serde_json::from_str(old).map_err(|e| e.to_string())?;
                    for c in old.chunks.unwrap_or_default() {
                        chunks.insert(c.slot()?, c);
                    }
                }
                for slot in change.gone.as_ref().ok_or("a region without gone")? {
                    chunks.remove(slot);
                }
                for c in change.chunks.as_ref().ok_or("a region without chunks")? {
                    chunks.insert(c.slot()?, *c);
                }
                let mut out = format!(r#"{{"path":{path},"kind":"region","size":{},"chunks":["#, change.size);
                for (i, c) in chunks.values().enumerate() {
                    let comma = if i > 0 { "," } else { "" };
                    let Chunk { x, z, h, s, t } = c;
                    write!(out, r#"{comma}{{"x":{x},"z":{z},"h":"{h}","s":{s},"t":{t}}}"#).unwrap();
                }
                out + "]}"
            } else {
                let hash = change.hash.ok_or("a file without a hash")?;
                format!(r#"{{"path":{path},"hash":"{hash}","size":{}}}"#, change.size)
            };
            entries.insert(Cow::Borrowed(&*change.path), new.into());
        }
        let length: usize = entries.values().map(|e| e.len() + 1).sum();
        let mut out = Vec::with_capacity(length + 32);
        out.extend_from_slice(br#"{"format":1,"entries":["#);
        for (i, entry) in entries.values().enumerate() {
            if i > 0 {
                out.push(b',');
            }
            out.extend_from_slice(entry.as_bytes());
        }
        out.extend_from_slice(b"]}");
        Ok(out)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn file(path: &str, body: &str) -> String {
        format!(r#"{{"path":"{path}","hash":"{}","size":{}}}"#, Hash::of(body.as_bytes()), body.len())
    }

    fn chunk(x: i64, z: i64, body: &str) -> String {
        format!(r#"{{"x":{x},"z":{z},"h":"{}","s":{},"t":7}}"#, Hash::of(body.as_bytes()), body.len())
    }

    fn region(path: &str, chunks: &[String]) -> String {
        format!(r#"{{"path":"{path}","kind":"region","size":9,"chunks":[{}]}}"#, chunks.join(","))
    }

    fn doc(entries: &[String]) -> Vec<u8> {
        format!(r#"{{"format":1,"entries":[{}]}}"#, entries.join(",")).into_bytes()
    }

    #[test]
    fn counts_each_object_once() {
        let m = Manifest::check(&doc(&[
            file("a", "same"),
            region("r", &[chunk(0, 0, "same"), chunk(1, 0, "b"), chunk(0, 1, "c")]),
        ]))
        .unwrap();
        assert_eq!((m.total_size, m.entry_count, m.objects.len()), (13, 2, 3));
    }

    #[test]
    fn refuses_bad_manifests() {
        for bad in [
            doc(&[file("b", "1"), file("a", "1")]),
            doc(&[file("a", "1"), file("a", "1")]),
            doc(&[file("../a", "1")]),
            doc(&[file("/a", "1")]),
            doc(&[file("a/", "1")]),
            doc(&[file("a//b", "1")]),
            doc(&[file("C:x", "1")]),
            doc(&[file(r"a\\b", "1")]),
            doc(&[file("", "1")]),
            doc(&[region("r", &[chunk(1, 0, "1"), chunk(0, 0, "1")])]),
            doc(&[region("r", &[chunk(32, 0, "1")])]),
            doc(&[region("r", &[chunk(0, -1, "1")])]),
            doc(&[r#"{"path":"a","size":1}"#.into()]),
            doc(&[r#"{"path":"a","kind":"x","size":1}"#.into()]),
            doc(&[file("a", "1").replace(r#""size":1"#, r#""size":-1"#)]),
            br#"{"format":2,"entries":[]}"#.to_vec(),
            br#"[]"#.to_vec(),
            b"nonsense".to_vec(),
        ] {
            assert!(Manifest::check(&bad).is_err(), "{}", String::from_utf8_lossy(&bad));
        }
        assert!(Manifest::check(&doc(&[file("a", "1"), file("é/ü", "1"), file("\u{10000}", "1")])).is_ok());
    }

    #[test]
    fn changes_give_the_same_bytes_as_the_whole() {
        let base = doc(&[
            file("a", "1"),
            file("gone", "1"),
            file("level.dat", "old"),
            region("r", &[chunk(0, 0, "a"), chunk(1, 0, "b"), chunk(5, 1, "c")]),
        ]);
        let want = doc(&[
            file("a", "1"),
            file("level.dat", "new"),
            region("new", &[chunk(3, 3, "z")]),
            region("r", &[chunk(0, 0, "A"), chunk(5, 1, "c"), chunk(6, 1, "d")]),
        ]);
        let gone =
            |region: String, slots: &str| region.replace(r#""size":9"#, &format!(r#""size":9,"gone":[{slots}]"#));
        let changes = format!(
            r#"{{"base":"{}","hash":"{}","entries":[{},{},{}],"removed":["gone"]}}"#,
            Hash::of(&base),
            Hash::of(&want),
            file("level.dat", "new"),
            gone(region("new", &[chunk(3, 3, "z")]), ""),
            gone(region("r", &[chunk(0, 0, "A"), chunk(6, 1, "d")]), "1"),
        );
        let changes = Changes::parse(changes.as_bytes()).unwrap();
        let got = changes.apply(&base).unwrap();
        assert_eq!(String::from_utf8(got).unwrap(), String::from_utf8(want).unwrap());
    }
}
