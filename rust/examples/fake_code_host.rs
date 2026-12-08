//! Test helper (tests/coderuntime.rs): opens a real code-runtime session, prints its
//! child's pid and blocks until it is killed, like a host that dies without closing.
//! Usage: FAKE_HOST_DIR=<state dir> FAKE_HOST_ENGINE=<node|bun> fake_code_host

use toolnexus::coderuntime::{CodeRuntime, Config, SessionOptions};

#[tokio::main]
async fn main() {
    let dir = std::env::var("FAKE_HOST_DIR").expect("FAKE_HOST_DIR");
    let engine = std::env::var("FAKE_HOST_ENGINE").unwrap_or_else(|_| "node".into());
    let rt = CodeRuntime::new(
        &engine,
        Config {
            state_dir: Some(dir.into()),
            ..Default::default()
        },
    )
    .unwrap_or_else(|e| {
        println!("ERR {e}");
        std::process::exit(3)
    });
    let s = rt
        .open(
            Vec::new(),
            SessionOptions {
                id: Some("fake-host-session".into()),
                ..Default::default()
            },
        )
        .await
        .unwrap_or_else(|e| {
            println!("ERR {e}");
            std::process::exit(3)
        });
    println!("{}", s.ledger_entry().pid);
    std::future::pending::<()>().await;
}
