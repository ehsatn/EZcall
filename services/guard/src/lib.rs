//! EZcall Guard: caller/spam reputation directory server.
//!
//! The crate is split so the HTTP API and storage can be exercised in tests
//! without binding a socket. See README.md for the API, snapshot format, and
//! security limitations.

pub mod api;
pub mod db;
pub mod normalize;
pub mod ratelimit;
pub mod scoring;
pub mod server;
pub mod snapshot;

pub use api::{
    build_app, build_app_with_state, router, unix_now, AppConfig, AppState, LogSink, RuntimeConfig,
    TrustedProxies,
};
pub use db::{Db, ImportEntry, LookupResult, ReportInput, ReportKind, ReportSubmit};
