//! Takes the version number from the Python server, so that a release only has
//! to change it in the places it already does.

fn main() {
    let source = "../server/sync_server.py";
    println!("cargo:rerun-if-changed={source}");
    let text = std::fs::read_to_string(source).expect("server/sync_server.py is missing");
    let version = text
        .lines()
        .find_map(|line| line.strip_prefix("SERVER_VERSION = \"")?.strip_suffix('"'))
        .expect("no SERVER_VERSION in server/sync_server.py");
    println!("cargo:rustc-env=SHARED_WORLD_VERSION={version}");
}
