//! nanofaas function SDK for Rust: a warm HTTP runtime serving `/invoke`, `/health` and
//! `/metrics` under the admission and byte-limit rules of `sdks/runtime-contract/README.md`.
//! A warm invocation's result travels only in its HTTP response: the runtime sends no callback.

mod bounded;
mod context;
mod handler;
mod invoke;
mod limits;
pub mod logging;
mod metrics;
mod occupancy;

mod runtime;
mod server;
mod settings;
mod types;

#[cfg(test)]
mod corpus_tests;
#[cfg(test)]
mod test_support;

pub use context::Context;
pub use handler::BoxError;
pub use runtime::{Error, Runtime};
pub use settings::RuntimeSettings;
pub use types::HandlerResponse;

#[cfg(test)]
mod failure_corpus_tests;
