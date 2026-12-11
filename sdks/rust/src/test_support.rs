//! Shared test fixtures: an HTTP endpoint that records whatever is posted to it, to prove that
//! no callback is ever sent.

use std::sync::{Arc, Mutex};
use std::time::Duration;

use axum::Router;
use axum::body::Bytes;
use axum::extract::{Request, State};
use axum::http::StatusCode;
use axum::routing::any;
use http_body_util::BodyExt;
use tokio::net::TcpListener;
use tokio::sync::Notify;

pub(crate) struct FakeCallbackServer {
    pub url: String,
    received: Arc<Mutex<Vec<String>>>,
}

impl FakeCallbackServer {
    /// Records the path of every request and answers 204.
    pub async fn accepting() -> Self {
        let received = Arc::new(Mutex::new(Vec::new()));
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let url = format!("http://{}", listener.local_addr().unwrap());
        let app = Router::new()
            .fallback(any(receive))
            .with_state(Arc::clone(&received));
        tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
        Self { url, received }
    }

    pub fn received(&self) -> Vec<String> {
        self.received.lock().unwrap().clone()
    }
}

async fn receive(State(received): State<Arc<Mutex<Vec<String>>>>, request: Request) -> StatusCode {
    let (parts, body) = request.into_parts();
    let _ = body.collect().await;
    received.lock().unwrap().push(parts.uri.path().to_owned());
    StatusCode::NO_CONTENT
}
/// A runtime serving on an ephemeral port (so admission is open).
/// Requests go straight to the router, as the Go tests call `Handler().ServeHTTP`.
pub(crate) struct TestRuntime {
    pub runtime: Arc<crate::Runtime>,
    /// Where the runtime listens, for tests that need a real TCP client.
    pub addr: std::net::SocketAddr,
    stop: Option<tokio::sync::oneshot::Sender<()>>,
    served: Option<tokio::task::JoinHandle<Result<(), crate::Error>>>,
}

impl TestRuntime {
    pub async fn start(
        settings: crate::RuntimeSettings,
        register: impl FnOnce(crate::Runtime) -> crate::Runtime,
    ) -> Self {
        let runtime = register(crate::Runtime::with_settings(settings));
        let mut started = Self {
            runtime: Arc::new(runtime),
            addr: ([127, 0, 0, 1], 0).into(),
            stop: None,
            served: None,
        };
        started.restart().await;
        started
    }

    /// Serves again; the previous run must have been stopped.
    pub async fn restart(&mut self) {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        self.addr = listener.local_addr().unwrap();
        let (stop, stopped) = tokio::sync::oneshot::channel::<()>();
        let runtime = Arc::clone(&self.runtime);
        self.served = Some(tokio::spawn(async move {
            runtime
                .serve(listener, async move {
                    let _ = stopped.await;
                })
                .await
        }));
        self.stop = Some(stop);
        self.runtime
            .state()
            .wait_for(|state| *state == crate::runtime::RunState::Running)
            .await
            .unwrap();
    }

    pub async fn stop(&mut self) -> Result<(), crate::Error> {
        let _ = self.stop.take().expect("serving").send(());
        self.served.take().expect("serving").await.unwrap()
    }

    pub async fn send(
        &self,
        request: axum::http::Request<axum::body::Body>,
    ) -> axum::response::Response {
        use tower::ServiceExt;
        self.runtime.router().oneshot(request).await.unwrap()
    }
}

pub(crate) fn get(path: &str) -> axum::http::Request<axum::body::Body> {
    axum::http::Request::get(path)
        .body(axum::body::Body::empty())
        .unwrap()
}

/// `POST /invoke` with execution id `exec-1`, trace `trace-1`, dispatch attempt `1`.
pub(crate) fn invoke_request(
    body: impl Into<axum::body::Body>,
) -> axum::http::Request<axum::body::Body> {
    axum::http::Request::post("/invoke")
        .header("x-execution-id", "exec-1")
        .header("x-trace-id", "trace-1")
        .header("x-dispatch-attempt", "1")
        .body(body.into())
        .unwrap()
}

pub(crate) async fn body_bytes(response: axum::response::Response) -> Bytes {
    response.into_body().collect().await.unwrap().to_bytes()
}

pub(crate) async fn body_text(response: axum::response::Response) -> String {
    String::from_utf8(body_bytes(response).await.to_vec()).unwrap()
}

pub(crate) async fn body_json(response: axum::response::Response) -> serde_json::Value {
    serde_json::from_slice(&body_bytes(response).await).unwrap()
}

/// A request body that never yields a byte.
pub(crate) struct PendingBody;

impl http_body::Body for PendingBody {
    type Data = Bytes;
    type Error = std::convert::Infallible;

    fn poll_frame(
        self: std::pin::Pin<&mut Self>,
        _cx: &mut std::task::Context<'_>,
    ) -> std::task::Poll<Option<Result<http_body::Frame<Bytes>, Self::Error>>> {
        std::task::Poll::Pending
    }
}

/// Waits for a handler to signal that it started, failing instead of hanging if it never does.
pub(crate) async fn handler_started(signal: &Notify) {
    tokio::time::timeout(Duration::from_secs(5), signal.notified())
        .await
        .expect("the handler never started");
}
