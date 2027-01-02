//! Small helpers: time, hashing, random tokens, logging.

use std::fmt;
use std::sync::atomic::{AtomicI64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

use ring::rand::{SecureRandom, SystemRandom};
use serde::de::{Deserialize, Deserializer, Error as _, Visitor};

/// Set by tests only, in seconds. 0 means the real time.
static SET_CLOCK: AtomicI64 = AtomicI64::new(0);

#[cfg(feature = "test-hooks")]
pub fn set_clock(seconds: i64) {
    SET_CLOCK.store(seconds, Ordering::SeqCst);
}

pub fn now() -> i64 {
    match SET_CLOCK.load(Ordering::Relaxed) {
        0 => now_f64() as i64,
        set => set,
    }
}

pub fn now_f64() -> f64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map_or(0.0, |d| d.as_secs_f64())
}

pub fn local_time(seconds: i64) -> String {
    chrono::DateTime::from_timestamp(seconds, 0)
        .map_or_else(String::new, |t| t.with_timezone(&chrono::Local).format("%Y-%m-%d %H:%M:%S").to_string())
}

#[macro_export]
macro_rules! log {
    ($level:literal, $($arg:tt)*) => {
        eprintln!("{} {} {}", $crate::util::local_time($crate::util::now()), $level, format_args!($($arg)*))
    };
}

/// A sha256. Kept as bytes, because the server holds one for every object.
#[derive(Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
pub struct Hash(pub [u8; 32]);

impl Hash {
    pub fn of(bytes: &[u8]) -> Hash {
        let mut hasher = Hasher::new();
        hasher.update(bytes);
        hasher.finish()
    }

    /// Only the form that the mod writes: 64 lowercase hex digits.
    pub fn parse(text: &str) -> Option<Hash> {
        fn digit(c: u8) -> Option<u8> {
            match c {
                b'0'..=b'9' => Some(c - b'0'),
                b'a'..=b'f' => Some(c - b'a' + 10),
                _ => None,
            }
        }
        let text = text.as_bytes();
        if text.len() != 64 {
            return None;
        }
        let mut out = [0; 32];
        for (byte, pair) in out.iter_mut().zip(text.chunks_exact(2)) {
            *byte = digit(pair[0])? << 4 | digit(pair[1])?;
        }
        Some(Hash(out))
    }
}

impl fmt::Display for Hash {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&hex(&self.0))
    }
}

impl fmt::Debug for Hash {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        fmt::Display::fmt(self, f)
    }
}

/// The hash's own first bytes are already evenly spread, so a map doesn't need
/// to hash them again.
impl std::hash::Hash for Hash {
    fn hash<H: std::hash::Hasher>(&self, state: &mut H) {
        state.write_u64(u64::from_le_bytes(self.0[..8].try_into().unwrap()));
    }
}

impl<'de> Deserialize<'de> for Hash {
    fn deserialize<D: Deserializer<'de>>(deserializer: D) -> Result<Hash, D::Error> {
        struct V;
        impl Visitor<'_> for V {
            type Value = Hash;
            fn expecting(&self, f: &mut fmt::Formatter) -> fmt::Result {
                f.write_str("a sha256 in lowercase hex")
            }
            fn visit_str<E: serde::de::Error>(self, text: &str) -> Result<Hash, E> {
                Hash::parse(text).ok_or_else(|| E::custom("invalid hash"))
            }
        }
        deserializer.deserialize_str(V).map_err(D::Error::custom)
    }
}

pub struct Hasher(ring::digest::Context);

impl Hasher {
    pub fn new() -> Hasher {
        Hasher(ring::digest::Context::new(&ring::digest::SHA256))
    }
    pub fn update(&mut self, bytes: &[u8]) {
        self.0.update(bytes);
    }
    pub fn finish(self) -> Hash {
        Hash(self.0.finish().as_ref().try_into().unwrap())
    }
}

/// sha256 of a token, as the database stores it.
pub fn hash_token(token: &str) -> String {
    Hash::of(token.as_bytes()).to_string()
}

pub fn hex(bytes: &[u8]) -> String {
    const DIGITS: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for b in bytes {
        out.push(DIGITS[(b >> 4) as usize] as char);
        out.push(DIGITS[(b & 15) as usize] as char);
    }
    out
}

pub fn random_bytes<const N: usize>() -> [u8; N] {
    let mut out = [0; N];
    SystemRandom::new().fill(&mut out).expect("the system has no randomness");
    out
}

/// A 5-digit invite code, every one equally likely.
pub fn random_code() -> String {
    loop {
        let n = u32::from_le_bytes(random_bytes());
        if n < u32::MAX / 100_000 * 100_000 {
            return format!("{:05}", n % 100_000);
        }
    }
}

/// The same shape as Python's `secrets.token_urlsafe`.
pub fn random_token<const N: usize>() -> String {
    b64u(&random_bytes::<N>())
}

const B64U: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";

/// URL-safe base64 without padding.
pub fn b64u(bytes: &[u8]) -> String {
    let mut out = String::with_capacity(bytes.len().div_ceil(3) * 4);
    for group in bytes.chunks(3) {
        let n =
            (group[0] as u32) << 16 | (*group.get(1).unwrap_or(&0) as u32) << 8 | *group.get(2).unwrap_or(&0) as u32;
        for i in 0..=group.len() {
            out.push(B64U[(n >> (18 - 6 * i)) as usize & 63] as char);
        }
    }
    out
}

pub fn b64u_decode(text: &str) -> Option<Vec<u8>> {
    let mut out = Vec::with_capacity(text.len() * 3 / 4);
    let (mut bits, mut count) = (0u32, 0);
    for c in text.bytes() {
        bits = bits << 6 | B64U.iter().position(|&d| d == c)? as u32;
        count += 6;
        if count >= 8 {
            count -= 8;
            out.push((bits >> count) as u8);
            bits &= (1 << count) - 1;
        }
    }
    // Leftover bits must be zero, or several texts would mean the same bytes.
    (count < 6 && bits == 0).then_some(out)
}

/// Compares without giving away, by how long it takes, where they differ.
pub fn same_secret(a: &str, b: &str) -> bool {
    a.len() == b.len() && a.bytes().zip(b.bytes()).fold(0, |acc, (x, y)| acc | (x ^ y)) == 0
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn base64_matches_python() {
        for (raw, text) in [(&b""[..], ""), (b"a", "YQ"), (b"ab", "YWI"), (b"abc", "YWJj"), (b"\xfb\xff", "-_8")] {
            assert_eq!(b64u(raw), text);
            assert_eq!(b64u_decode(text).unwrap(), raw);
        }
        assert_eq!(b64u_decode("YR"), None);
        assert_eq!(b64u_decode("Y"), None);
        assert_eq!(b64u_decode("a b"), None);
    }

    #[test]
    fn hashes_parse_only_as_the_mod_writes_them() {
        let text = Hash::of(b"abc").to_string();
        assert_eq!(text, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
        assert_eq!(Hash::parse(&text), Some(Hash::of(b"abc")));
        assert_eq!(Hash::parse(&text.to_uppercase()), None);
        assert_eq!(Hash::parse(&text[1..]), None);
    }
}
