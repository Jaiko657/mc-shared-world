//! What is stored, held in memory so that checking a save doesn't read the SD
//! card thousands of times.
//!
//! Every object gets a small number. An object costs about 50 bytes here, and
//! each stored version 4 bytes per chunk, however many versions share it.

use std::collections::HashMap;
use std::hash::{BuildHasherDefault, Hasher};

use crate::db::{self};
use crate::manifest::Manifest;
use crate::util::Hash;
use crate::{App, Fail, Result, lock, log};

/// [`Hash`] already is evenly spread, so its first bytes do as they are.
#[derive(Default)]
pub struct AsIs(u64);

impl Hasher for AsIs {
    fn finish(&self) -> u64 {
        self.0
    }
    fn write(&mut self, _: &[u8]) {
        unreachable!("only for Hash")
    }
    fn write_u64(&mut self, n: u64) {
        self.0 = n;
    }
}

pub type HashMapOf<T> = HashMap<Hash, T, BuildHasherDefault<AsIs>>;

/// Size of an object that a manifest names but that isn't stored.
const ABSENT: u64 = u64::MAX;

#[derive(Default)]
pub struct Index {
    ids: HashMapOf<u32>,
    sizes: Vec<u64>,
    manifests: HashMapOf<Box<[u32]>>,
    pub count: u64,
    pub bytes: u64,
}

/// A set of object numbers.
#[derive(Default)]
pub struct IdSet(Vec<u64>);

impl IdSet {
    /// False if it was there already.
    pub fn insert(&mut self, id: u32) -> bool {
        let (word, bit) = (id as usize / 64, 1 << (id % 64));
        if word >= self.0.len() {
            self.0.resize(word + 1, 0);
        }
        let new = self.0[word] & bit == 0;
        self.0[word] |= bit;
        new
    }
    pub fn contains(&self, id: u32) -> bool {
        self.0.get(id as usize / 64).is_some_and(|w| w & (1 << (id % 64)) != 0)
    }
}

impl Index {
    fn id(&mut self, hash: Hash) -> u32 {
        let next = self.sizes.len() as u32;
        let id = *self.ids.entry(hash).or_insert(next);
        if id == next {
            self.sizes.push(ABSENT);
        }
        id
    }

    pub fn lookup(&self, hash: &Hash) -> Option<u32> {
        self.ids.get(hash).copied()
    }

    /// The size of a stored object.
    pub fn stored(&self, hash: &Hash) -> Option<u64> {
        self.ids.get(hash).and_then(|&id| self.size(id))
    }

    pub fn size(&self, id: u32) -> Option<u64> {
        Some(self.sizes[id as usize]).filter(|&s| s != ABSENT)
    }

    pub fn add(&mut self, hash: Hash, size: u64) {
        let id = self.id(hash) as usize;
        if self.sizes[id] == ABSENT {
            self.sizes[id] = size;
            self.count += 1;
            self.bytes += size;
        }
    }

    pub fn remove(&mut self, hash: &Hash) {
        if let Some(&id) = self.ids.get(hash) {
            let size = std::mem::replace(&mut self.sizes[id as usize], ABSENT);
            if size != ABSENT {
                self.count -= 1;
                self.bytes -= size;
            }
        }
    }

    pub fn add_manifest(&mut self, manifest: Hash, objects: &[Hash]) {
        let ids = objects.iter().map(|&h| self.id(h)).collect();
        self.manifests.insert(manifest, ids);
    }

    pub fn forget_manifest(&mut self, manifest: &Hash) {
        self.manifests.remove(manifest);
    }

    pub fn manifest(&self, manifest: &Hash) -> Option<&[u32]> {
        self.manifests.get(manifest).map(|ids| &**ids)
    }

    /// Drops the numbers of objects that are gone, once that is worth it.
    /// Nobody may hold on to a number across this.
    pub fn compact(&mut self) {
        if self.sizes.len() as u64 <= self.count + self.count / 4 + 1024 {
            return;
        }
        let mut used = IdSet::default();
        for &id in self.manifests.values().flatten() {
            used.insert(id);
        }
        let mut renumbered = vec![u32::MAX; self.sizes.len()];
        let mut sizes = Vec::new();
        for (old, &size) in self.sizes.iter().enumerate() {
            if size != ABSENT || used.contains(old as u32) {
                renumbered[old] = sizes.len() as u32;
                sizes.push(size);
            }
        }
        self.ids.retain(|_, id| {
            *id = renumbered[*id as usize];
            *id != u32::MAX
        });
        self.ids.shrink_to_fit();
        for id in self.manifests.values_mut().flatten() {
            *id = renumbered[*id as usize];
        }
        self.manifests.shrink_to_fit();
        sizes.shrink_to_fit();
        self.sizes = sizes;
    }
}

impl App {
    /// Reads the list of stored objects. Replaces what was known before.
    pub fn load_index(&self) -> Result<()> {
        let db = self.db()?;
        let count: i64 = db::value(&db, "SELECT COUNT(*) FROM storage_objects", ())?.unwrap_or(0);
        let mut index = Index::default();
        index.ids.reserve(count as usize);
        index.sizes.reserve(count as usize);
        let mut statement = db.prepare("SELECT sha256, size_bytes FROM storage_objects")?;
        let mut rows = statement.query([])?;
        while let Some(row) = rows.next()? {
            if let Some(hash) = Hash::parse(row.get_ref(0)?.as_str().unwrap_or("")) {
                index.add(hash, row.get::<_, i64>(1)?.max(0) as u64);
            }
        }
        *lock(&self.index) = index;
        Ok(())
    }

    /// Makes sure that the index knows which objects a stored manifest needs.
    ///
    /// Fails if the manifest can't be read. Cleanup deletes whatever no manifest
    /// needs, so "could not read it" must never look like "it needs nothing".
    pub fn index_manifest(&self, hash: &Hash) -> Result<()> {
        if lock(&self.index).manifest(hash).is_some() {
            return Ok(());
        }
        let raw = std::fs::read(self.manifest_path(hash))
            .map_err(|e| Fail::Unreadable(format!("could not read manifest {hash}: {e}")))?;
        if Hash::of(&raw) != *hash {
            return Err(Fail::Unreadable(format!("manifest {hash} is damaged on disk")));
        }
        let objects =
            Manifest::objects(&raw).map_err(|e| Fail::Unreadable(format!("manifest {hash} is not valid: {e}")))?;
        drop(raw);
        lock(&self.index).add_manifest(*hash, &objects);
        Ok(())
    }

    /// Like [`Self::index_manifest`], for pages that only show totals: one that
    /// can't be read counts as empty.
    pub fn index_for_display(&self, hash: &Hash) {
        if let Err(e) = self.index_manifest(hash) {
            log!("WARNING", "{e}");
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn h(n: u32) -> Hash {
        Hash::of(&n.to_le_bytes())
    }

    #[test]
    fn compacting_keeps_what_is_stored_or_needed() {
        let mut index = Index::default();
        for n in 0..5000 {
            index.add(h(n), n as u64);
        }
        index.add_manifest(h(9001), &[h(10), h(4000), h(7777)]);
        for n in 100..4999 {
            index.remove(&h(n));
        }
        index.compact();
        assert_eq!((index.sizes.len(), index.count), (103, 101));
        assert_eq!(index.bytes, (0..100).sum::<u64>() + 4999);
        assert_eq!(index.stored(&h(99)), Some(99));
        assert_eq!(index.stored(&h(4999)), Some(4999));
        assert_eq!(index.stored(&h(4000)), None);
        let ids = index.manifest(&h(9001)).unwrap().to_vec();
        assert_eq!(ids, [h(10), h(4000), h(7777)].map(|x| index.lookup(&x).unwrap()));
        index.add(h(4000), 7);
        assert_eq!(index.size(ids[1]), Some(7));
    }
}
