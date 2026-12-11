//! Runtime execution of the shared failure contracts: a warm result travels only in the
//! response, whatever callback URL the environment or the request carries.
use crate::test_support::{
    FakeCallbackServer, PendingBody, TestRuntime, body_json, invoke_request,
};
use crate::{BoxError, Context, HandlerResponse, RuntimeSettings};
use axum::body::Body;
use serde_json::{Value, json};
use std::collections::HashMap;
use std::sync::{
    Arc, Mutex,
    atomic::{AtomicUsize, Ordering},
};
use std::time::Duration;

struct Served {
    runtime: TestRuntime,
    behaviour: Arc<Mutex<String>>,
    starts: Arc<AtomicUsize>,
}

/// A runtime configured through its environment; `envelope` handlers answer with a
/// `HandlerResponse`, the only way a Rust handler reaches the envelope path.
async fn serve(corpus: &Value, source: &str, callback_url: &str, envelope: bool) -> Served {
    let config = &corpus["config"];
    let mut env = HashMap::from([
        (
            "NANOFAAS_HANDLER_TIMEOUT",
            config["handlerTimeoutMs"].to_string(),
        ),
        (
            "NANOFAAS_BODY_READ_TIMEOUT",
            config["bodyReadTimeoutMs"].to_string(),
        ),
        (
            "NANOFAAS_MAX_OUTPUT_BYTES",
            config["maxOutputBytes"].to_string(),
        ),
    ]);
    if source == "env" || source == "both" {
        env.insert("CALLBACK_URL", callback_url.to_owned());
    }
    let settings = RuntimeSettings::from_lookup(|name| env.get(name).cloned());
    let behaviour = Arc::new(Mutex::new(String::from("success")));
    let starts = Arc::new(AtomicUsize::new(0));
    let max_output = config["maxOutputBytes"].as_u64().unwrap() as usize;
    let success = corpus["successOutput"].clone();
    let (current, counter) = (behaviour.clone(), starts.clone());
    let output = move || -> Result<Option<Value>, BoxError> {
        counter.fetch_add(1, Ordering::SeqCst);
        match current.lock().unwrap().as_str() {
            "handler-error" => Err("contract failure".into()),
            "handler-timeout" => Ok(None),
            "output-too-large" => Ok(Some(json!("x".repeat(max_output + 1)))),
            _ => Ok(Some(success.clone())),
        }
    };
    let runtime = TestRuntime::start(settings, move |rt| {
        if envelope {
            rt.register("failure", move |_: Context, _: Value| {
                let produced = output();
                async move {
                    let Some(value) = produced? else {
                        std::future::pending().await
                    };
                    // Public Rust envelopes only hold JSON Value; an invalid status exercises the
                    // real envelope rejection without a production fault hook.
                    Ok::<_, BoxError>(HandlerResponse::new(value, 99))
                }
            })
        } else {
            rt.register("failure", move |_: Context, _: Value| {
                let produced = output();
                async move {
                    let Some(value) = produced? else {
                        std::future::pending().await
                    };
                    Ok::<_, BoxError>(value)
                }
            })
        }
    })
    .await;
    Served {
        runtime,
        behaviour,
        starts,
    }
}

async fn invoke(
    corpus: &Value,
    served: &Served,
    source: &str,
    callback_url: &str,
    name: &str,
    with_id: bool,
    malformed: &str,
) {
    let config = &corpus["config"];
    let mut expected = corpus["contractDefinitions"][name].clone();
    if let Some(Value::Object(difference)) = corpus["knownDifferences"]["rust"].get(name) {
        expected["errorCode"] = difference["errorCode"].clone();
    }
    *served.behaviour.lock().unwrap() = name.to_owned();
    let before = served.starts.load(Ordering::SeqCst);
    let body = match name {
        "ingress-io-timeout" => Body::new(PendingBody),
        "malformed-invocation-json" => Body::from(malformed.to_owned()),
        _ => Body::from(corpus["invocationEnvelope"]["valid"].to_string()),
    };
    let mut request = invoke_request(body);
    let headers = request.headers_mut();
    headers.remove("x-execution-id");
    if with_id {
        headers.insert(
            "x-execution-id",
            config["executionId"].as_str().unwrap().parse().unwrap(),
        );
    }
    headers.insert(
        "x-trace-id",
        config["traceId"].as_str().unwrap().parse().unwrap(),
    );
    headers.insert(
        "x-dispatch-attempt",
        config["dispatchAttempt"].to_string().parse().unwrap(),
    );
    if source == "header" || source == "both" {
        headers.insert("x-callback-url", callback_url.parse().unwrap());
    }
    let deadline = Duration::from_millis(config["deadlineMs"].as_u64().unwrap());
    let response = tokio::time::timeout(deadline, served.runtime.send(request))
        .await
        .unwrap();
    let status = response.status().as_u16() as u64;
    let marker = response
        .headers()
        .contains_key("x-nanofaas-function-status");
    let body = body_json(response).await;
    assert_eq!(
        status,
        expected["httpStatus"].as_u64().unwrap(),
        "{source}/{name}/{with_id} {malformed}: {body}"
    );
    assert_eq!(
        served.starts.load(Ordering::SeqCst) != before,
        expected["handlerStarted"].as_bool().unwrap(),
        "{source}/{name}: handler start"
    );
    if expected["errorCode"].is_null() {
        assert_eq!(body, corpus["successOutput"], "{source}/{name}");
    } else {
        assert_eq!(
            body["error"]["code"], expected["errorCode"],
            "{source}/{name}/{with_id} {malformed}"
        );
        assert!(
            body["error"]["message"]
                .as_str()
                .is_some_and(|m| !m.is_empty())
        );
        assert!(
            !marker,
            "{source}/{name}: a platform error carries no function marker"
        );
    }
}

#[tokio::test]
async fn executes_shared_failure_lifecycles_over_http_only() {
    crate::corpus_tests::run_shared_validator(
        &std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("../runtime-contract/failure-wire-corpus.json"),
        false,
    );
    let corpus: Value = serde_json::from_str(include_str!(
        "../../runtime-contract/failure-wire-corpus.json"
    ))
    .unwrap();
    let follow_up = corpus["followUpCase"].as_str().unwrap();
    for source in corpus["callbackSources"].as_array().unwrap() {
        let source = source.as_str().unwrap();
        let receiver = FakeCallbackServer::accepting().await;
        let base = corpus["config"]["legacyCallbackPath"].as_str().unwrap();
        let callback_url = format!(
            "{}{}",
            receiver.url,
            base.trim_end_matches("/seed:complete")
        );
        let plain = serve(&corpus, source, &callback_url, false).await;
        let envelope = serve(&corpus, source, &callback_url, true).await;
        for name in corpus["contractDefinitions"].as_object().unwrap().keys() {
            let served = if name == "envelope-serialization-failure" {
                &envelope
            } else {
                &plain
            };
            let envelope_cases = &corpus["invocationEnvelope"];
            let cases: Vec<(bool, &str)> = if name == "malformed-invocation-json" {
                let ids = envelope_cases["malformedExecutionIds"].as_array().unwrap();
                envelope_cases["malformedBodies"]
                    .as_array()
                    .unwrap()
                    .iter()
                    .flat_map(|body| {
                        ids.iter()
                            .map(|id| (id == "present", body.as_str().unwrap()))
                    })
                    .collect()
            } else {
                vec![(true, "")]
            };
            for (with_id, malformed) in cases {
                invoke(
                    &corpus,
                    served,
                    source,
                    &callback_url,
                    name,
                    with_id,
                    malformed,
                )
                .await;
                invoke(&corpus, &plain, source, &callback_url, follow_up, true, "").await;
            }
        }
        for served in [&plain, &envelope] {
            let shared = served.runtime.runtime.shared();
            tokio::time::timeout(Duration::from_secs(3), shared.limits.wait_until_idle())
                .await
                .expect("physical resources did not drain");
            let limits = shared.limits.snapshot();
            let counters = json!({
                "activeHandlers": limits.active_handlers,
                "inputBytes": limits.input_bytes,
                "outputBytes": limits.output_bytes,
            });
            assert_eq!(counters, corpus["finalCounters"], "{source}");
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
        assert_eq!(
            receiver.received(),
            Vec::<String>::new(),
            "{source}: warm invocations must not send callbacks"
        );
    }
}
