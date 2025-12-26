//! Observability middleware for Rust web frameworks (Axum/Tower).
//!
//! # Usage with Axum
//!
//! ```rust
//! use axum::{Router, routing::get};
//! use tower::ServiceBuilder;
//! use middleware::{
//!     RequestIdLayer,
//!     TracingLayer,
//!     MetricsLayer,
//!     LoggingLayer,
//! };
//!
//! let app = Router::new()
//!     .route("/", get(handler))
//!     .layer(
//!         ServiceBuilder::new()
//!             .layer(RequestIdLayer::new())
//!             .layer(TracingLayer::new("my-service"))
//!             .layer(MetricsLayer::new())
//!             .layer(LoggingLayer::new())
//!     );
//! ```

use axum::{
    body::Body,
    extract::Request,
    http::{HeaderMap, HeaderValue, StatusCode},
    response::Response,
};
use futures::future::BoxFuture;
use metrics::{counter, gauge, histogram};
use opentelemetry::{
    global,
    trace::{Span, SpanKind, Status, TraceContextExt, Tracer},
    Context, KeyValue,
};
use opentelemetry_http::HeaderExtractor;
use std::{
    collections::HashSet,
    future::Future,
    pin::Pin,
    sync::Arc,
    task::{Context as TaskContext, Poll},
    time::{Duration, Instant},
};
use tower::{Layer, Service};
use tracing::{error, info, warn, Instrument};
use uuid::Uuid;

// -----------------------------------------------------------------------------
// Constants
// -----------------------------------------------------------------------------

const REQUEST_ID_HEADER: &str = "x-request-id";
const TRACE_ID_HEADER: &str = "x-trace-id";

// -----------------------------------------------------------------------------
// Request ID Layer
// -----------------------------------------------------------------------------

#[derive(Clone)]
pub struct RequestIdLayer;

impl RequestIdLayer {
    pub fn new() -> Self {
        Self
    }
}

impl<S> Layer<S> for RequestIdLayer {
    type Service = RequestIdService<S>;

    fn layer(&self, inner: S) -> Self::Service {
        RequestIdService { inner }
    }
}

#[derive(Clone)]
pub struct RequestIdService<S> {
    inner: S,
}

impl<S> Service<Request<Body>> for RequestIdService<S>
where
    S: Service<Request<Body>, Response = Response<Body>> + Clone + Send + 'static,
    S::Future: Send + 'static,
{
    type Response = S::Response;
    type Error = S::Error;
    type Future = BoxFuture<'static, Result<Self::Response, Self::Error>>;

    fn poll_ready(&mut self, cx: &mut TaskContext<'_>) -> Poll<Result<(), Self::Error>> {
        self.inner.poll_ready(cx)
    }

    fn call(&mut self, mut request: Request<Body>) -> Self::Future {
        let mut inner = self.inner.clone();

        Box::pin(async move {
            // Extract or generate request ID
            let request_id = request
                .headers()
                .get(REQUEST_ID_HEADER)
                .and_then(|v| v.to_str().ok())
                .map(String::from)
                .unwrap_or_else(|| Uuid::new_v4().to_string());

            // Insert into request extensions
            request.extensions_mut().insert(RequestId(request_id.clone()));

            let mut response = inner.call(request).await?;

            // Add to response headers
            response.headers_mut().insert(
                REQUEST_ID_HEADER,
                HeaderValue::from_str(&request_id).unwrap(),
            );

            Ok(response)
        })
    }
}

#[derive(Clone)]
pub struct RequestId(pub String);

// -----------------------------------------------------------------------------
// Tracing Layer
// -----------------------------------------------------------------------------

#[derive(Clone)]
pub struct TracingLayer {
    service_name: String,
    skip_paths: Arc<HashSet<String>>,
}

impl TracingLayer {
    pub fn new(service_name: impl Into<String>) -> Self {
        Self {
            service_name: service_name.into(),
            skip_paths: Arc::new(
                ["/health", "/ready", "/metrics"]
                    .iter()
                    .map(|s| s.to_string())
                    .collect(),
            ),
        }
    }

    pub fn skip_paths(mut self, paths: Vec<String>) -> Self {
        self.skip_paths = Arc::new(paths.into_iter().collect());
        self
    }
}

impl<S> Layer<S> for TracingLayer {
    type Service = TracingService<S>;

    fn layer(&self, inner: S) -> Self::Service {
        TracingService {
            inner,
            service_name: self.service_name.clone(),
            skip_paths: self.skip_paths.clone(),
        }
    }
}

#[derive(Clone)]
pub struct TracingService<S> {
    inner: S,
    service_name: String,
    skip_paths: Arc<HashSet<String>>,
}

impl<S> Service<Request<Body>> for TracingService<S>
where
    S: Service<Request<Body>, Response = Response<Body>> + Clone + Send + 'static,
    S::Future: Send + 'static,
{
    type Response = S::Response;
    type Error = S::Error;
    type Future = BoxFuture<'static, Result<Self::Response, Self::Error>>;

    fn poll_ready(&mut self, cx: &mut TaskContext<'_>) -> Poll<Result<(), Self::Error>> {
        self.inner.poll_ready(cx)
    }

    fn call(&mut self, request: Request<Body>) -> Self::Future {
        let path = request.uri().path().to_string();
        let skip_paths = self.skip_paths.clone();
        let service_name = self.service_name.clone();

        // Skip configured paths
        if skip_paths.contains(&path) {
            let mut inner = self.inner.clone();
            return Box::pin(async move { inner.call(request).await });
        }

        let mut inner = self.inner.clone();
        let method = request.method().to_string();
        let uri = request.uri().to_string();

        Box::pin(async move {
            let tracer = global::tracer(&service_name);

            // Extract trace context from headers
            let parent_cx = global::get_text_map_propagator(|propagator| {
                propagator.extract(&HeaderExtractor(request.headers()))
            });

            let span_name = format!("{} {}", method, path);

            let mut span = tracer
                .span_builder(span_name)
                .with_kind(SpanKind::Server)
                .with_attributes(vec![
                    KeyValue::new("http.method", method.clone()),
                    KeyValue::new("http.url", uri.clone()),
                    KeyValue::new("http.route", path.clone()),
                ])
                .start_with_context(&tracer, &parent_cx);

            // Get trace ID for response header
            let trace_id = span.span_context().trace_id().to_string();

            // Add request ID if present
            if let Some(request_id) = request.extensions().get::<RequestId>() {
                span.set_attribute(KeyValue::new("request.id", request_id.0.clone()));
            }

            let cx = Context::current_with_span(span);
            let _guard = cx.clone().attach();

            let mut response = inner.call(request).await?;

            // Record response status
            let status = response.status().as_u16();
            cx.span().set_attribute(KeyValue::new("http.status_code", status as i64));

            if status >= 400 {
                cx.span().set_status(Status::Error {
                    description: format!("HTTP {}", status).into(),
                });
            }

            // Add trace ID to response
            response.headers_mut().insert(
                TRACE_ID_HEADER,
                HeaderValue::from_str(&trace_id).unwrap(),
            );

            cx.span().end();

            Ok(response)
        })
    }
}

// -----------------------------------------------------------------------------
// Metrics Layer
// -----------------------------------------------------------------------------

#[derive(Clone)]
pub struct MetricsLayer {
    skip_paths: Arc<HashSet<String>>,
}

impl MetricsLayer {
    pub fn new() -> Self {
        Self {
            skip_paths: Arc::new(
                ["/health", "/ready", "/metrics"]
                    .iter()
                    .map(|s| s.to_string())
                    .collect(),
            ),
        }
    }

    pub fn skip_paths(mut self, paths: Vec<String>) -> Self {
        self.skip_paths = Arc::new(paths.into_iter().collect());
        self
    }
}

impl<S> Layer<S> for MetricsLayer {
    type Service = MetricsService<S>;

    fn layer(&self, inner: S) -> Self::Service {
        MetricsService {
            inner,
            skip_paths: self.skip_paths.clone(),
        }
    }
}

#[derive(Clone)]
pub struct MetricsService<S> {
    inner: S,
    skip_paths: Arc<HashSet<String>>,
}

impl<S> Service<Request<Body>> for MetricsService<S>
where
    S: Service<Request<Body>, Response = Response<Body>> + Clone + Send + 'static,
    S::Future: Send + 'static,
{
    type Response = S::Response;
    type Error = S::Error;
    type Future = BoxFuture<'static, Result<Self::Response, Self::Error>>;

    fn poll_ready(&mut self, cx: &mut TaskContext<'_>) -> Poll<Result<(), Self::Error>> {
        self.inner.poll_ready(cx)
    }

    fn call(&mut self, request: Request<Body>) -> Self::Future {
        let path = request.uri().path().to_string();
        let skip_paths = self.skip_paths.clone();

        // Skip configured paths
        if skip_paths.contains(&path) {
            let mut inner = self.inner.clone();
            return Box::pin(async move { inner.call(request).await });
        }

        let method = request.method().to_string();
        let mut inner = self.inner.clone();

        // Increment in-flight gauge
        gauge!("http_requests_in_flight").increment(1.0);
        let start = Instant::now();

        Box::pin(async move {
            let response = inner.call(request).await?;

            let duration = start.elapsed();
            let status_code = status_code_label(response.status().as_u16());

            // Record metrics
            histogram!(
                "http_request_duration_seconds",
                "method" => method.clone(),
                "route" => path.clone(),
                "status_code" => status_code.clone()
            )
            .record(duration.as_secs_f64());

            counter!(
                "http_requests_total",
                "method" => method,
                "route" => path,
                "status_code" => status_code
            )
            .increment(1);

            gauge!("http_requests_in_flight").decrement(1.0);

            Ok(response)
        })
    }
}

fn status_code_label(status: u16) -> String {
    match status {
        200..=299 => "2xx".to_string(),
        300..=399 => "3xx".to_string(),
        400..=499 => "4xx".to_string(),
        500..=599 => "5xx".to_string(),
        _ => "unknown".to_string(),
    }
}

// -----------------------------------------------------------------------------
// Logging Layer
// -----------------------------------------------------------------------------

#[derive(Clone)]
pub struct LoggingLayer {
    skip_paths: Arc<HashSet<String>>,
    slow_request_threshold: Duration,
}

impl LoggingLayer {
    pub fn new() -> Self {
        Self {
            skip_paths: Arc::new(
                ["/health", "/ready"]
                    .iter()
                    .map(|s| s.to_string())
                    .collect(),
            ),
            slow_request_threshold: Duration::from_secs(1),
        }
    }

    pub fn skip_paths(mut self, paths: Vec<String>) -> Self {
        self.skip_paths = Arc::new(paths.into_iter().collect());
        self
    }

    pub fn slow_request_threshold(mut self, threshold: Duration) -> Self {
        self.slow_request_threshold = threshold;
        self
    }
}

impl<S> Layer<S> for LoggingLayer {
    type Service = LoggingService<S>;

    fn layer(&self, inner: S) -> Self::Service {
        LoggingService {
            inner,
            skip_paths: self.skip_paths.clone(),
            slow_request_threshold: self.slow_request_threshold,
        }
    }
}

#[derive(Clone)]
pub struct LoggingService<S> {
    inner: S,
    skip_paths: Arc<HashSet<String>>,
    slow_request_threshold: Duration,
}

impl<S> Service<Request<Body>> for LoggingService<S>
where
    S: Service<Request<Body>, Response = Response<Body>> + Clone + Send + 'static,
    S::Future: Send + 'static,
{
    type Response = S::Response;
    type Error = S::Error;
    type Future = BoxFuture<'static, Result<Self::Response, Self::Error>>;

    fn poll_ready(&mut self, cx: &mut TaskContext<'_>) -> Poll<Result<(), Self::Error>> {
        self.inner.poll_ready(cx)
    }

    fn call(&mut self, request: Request<Body>) -> Self::Future {
        let path = request.uri().path().to_string();
        let skip_paths = self.skip_paths.clone();
        let slow_threshold = self.slow_request_threshold;

        // Skip configured paths
        if skip_paths.contains(&path) {
            let mut inner = self.inner.clone();
            return Box::pin(async move { inner.call(request).await });
        }

        let method = request.method().to_string();
        let request_id = request
            .extensions()
            .get::<RequestId>()
            .map(|r| r.0.clone())
            .unwrap_or_default();

        let mut inner = self.inner.clone();
        let start = Instant::now();

        Box::pin(async move {
            let response = inner.call(request).await?;

            let duration = start.elapsed();
            let status = response.status().as_u16();
            let duration_ms = duration.as_millis();

            // Log based on status and duration
            if status >= 500 {
                error!(
                    method = %method,
                    path = %path,
                    status = %status,
                    duration_ms = %duration_ms,
                    request_id = %request_id,
                    "HTTP request completed with server error"
                );
            } else if status >= 400 {
                warn!(
                    method = %method,
                    path = %path,
                    status = %status,
                    duration_ms = %duration_ms,
                    request_id = %request_id,
                    "HTTP request completed with client error"
                );
            } else if duration > slow_threshold {
                warn!(
                    method = %method,
                    path = %path,
                    status = %status,
                    duration_ms = %duration_ms,
                    request_id = %request_id,
                    "HTTP request completed (slow)"
                );
            } else {
                info!(
                    method = %method,
                    path = %path,
                    status = %status,
                    duration_ms = %duration_ms,
                    request_id = %request_id,
                    "HTTP request completed"
                );
            }

            Ok(response)
        })
    }
}

// -----------------------------------------------------------------------------
// Timeout Layer
// -----------------------------------------------------------------------------

#[derive(Clone)]
pub struct TimeoutLayer {
    timeout: Duration,
}

impl TimeoutLayer {
    pub fn new(timeout: Duration) -> Self {
        Self { timeout }
    }
}

impl<S> Layer<S> for TimeoutLayer {
    type Service = TimeoutService<S>;

    fn layer(&self, inner: S) -> Self::Service {
        TimeoutService {
            inner,
            timeout: self.timeout,
        }
    }
}

#[derive(Clone)]
pub struct TimeoutService<S> {
    inner: S,
    timeout: Duration,
}

impl<S> Service<Request<Body>> for TimeoutService<S>
where
    S: Service<Request<Body>, Response = Response<Body>> + Clone + Send + 'static,
    S::Future: Send + 'static,
{
    type Response = S::Response;
    type Error = S::Error;
    type Future = BoxFuture<'static, Result<Self::Response, Self::Error>>;

    fn poll_ready(&mut self, cx: &mut TaskContext<'_>) -> Poll<Result<(), Self::Error>> {
        self.inner.poll_ready(cx)
    }

    fn call(&mut self, request: Request<Body>) -> Self::Future {
        let mut inner = self.inner.clone();
        let timeout = self.timeout;

        Box::pin(async move {
            match tokio::time::timeout(timeout, inner.call(request)).await {
                Ok(result) => result,
                Err(_) => {
                    // Record timeout in span
                    let cx = Context::current();
                    cx.span().set_status(Status::Error {
                        description: "Request timeout".into(),
                    });
                    cx.span()
                        .set_attribute(KeyValue::new("timeout_ms", timeout.as_millis() as i64));

                    Ok(Response::builder()
                        .status(StatusCode::GATEWAY_TIMEOUT)
                        .body(Body::from("Request Timeout"))
                        .unwrap())
                }
            }
        })
    }
}

// -----------------------------------------------------------------------------
// Health Check Handler
// -----------------------------------------------------------------------------

use axum::{extract::State, Json};
use serde::{Deserialize, Serialize};
use std::collections::HashMap;

#[derive(Debug, Serialize)]
pub struct HealthResponse {
    pub status: String,
    pub checks: HashMap<String, HealthCheck>,
    pub timestamp: String,
}

#[derive(Debug, Serialize)]
pub struct HealthCheck {
    pub status: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub latency_ms: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

pub type HealthChecker = Arc<dyn Fn() -> BoxFuture<'static, HealthCheck> + Send + Sync>;

pub async fn health_handler(
    State(checkers): State<HashMap<String, HealthChecker>>,
) -> (StatusCode, Json<HealthResponse>) {
    let mut checks = HashMap::new();
    let mut all_healthy = true;

    for (name, checker) in checkers.iter() {
        let check = checker().await;
        if check.status != "healthy" {
            all_healthy = false;
        }
        checks.insert(name.clone(), check);
    }

    let response = HealthResponse {
        status: if all_healthy { "healthy" } else { "unhealthy" }.to_string(),
        checks,
        timestamp: chrono::Utc::now().to_rfc3339(),
    };

    let status = if all_healthy {
        StatusCode::OK
    } else {
        StatusCode::SERVICE_UNAVAILABLE
    };

    (status, Json(response))
}

pub async fn readiness_handler() -> (StatusCode, &'static str) {
    (StatusCode::OK, "ready")
}

pub async fn liveness_handler() -> (StatusCode, &'static str) {
    (StatusCode::OK, "alive")
}

// -----------------------------------------------------------------------------
// Tracing Decorator for Functions
// -----------------------------------------------------------------------------

/// Macro to trace async functions
#[macro_export]
macro_rules! traced {
    ($name:expr, $block:expr) => {{
        use opentelemetry::trace::{Tracer, SpanKind};
        use opentelemetry::global;

        let tracer = global::tracer("default");
        let span = tracer
            .span_builder($name)
            .with_kind(SpanKind::Internal)
            .start(&tracer);

        let cx = opentelemetry::Context::current_with_span(span);
        let _guard = cx.attach();

        let result = $block;

        cx.span().end();
        result
    }};
}

/// Macro to measure function duration
#[macro_export]
macro_rules! metered {
    ($name:expr, $block:expr) => {{
        let start = std::time::Instant::now();
        let result = $block;
        let duration = start.elapsed();

        metrics::histogram!(concat!($name, "_duration_seconds"))
            .record(duration.as_secs_f64());
        metrics::counter!(concat!($name, "_total")).increment(1);

        result
    }};
}
