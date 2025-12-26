# Rust Observability Guide

Comprehensive guide for instrumenting Rust backend services with OpenTelemetry and tracing.

## Quick Start

### Dependencies

```toml
# Cargo.toml
[dependencies]
# Tracing
tracing = "0.1"
tracing-subscriber = { version = "0.3", features = ["env-filter", "json"] }
tracing-opentelemetry = "0.22"

# OpenTelemetry
opentelemetry = { version = "0.21", features = ["rt-tokio"] }
opentelemetry-otlp = { version = "0.14", features = ["tonic"] }
opentelemetry_sdk = { version = "0.21", features = ["rt-tokio"] }

# Metrics
metrics = "0.22"
metrics-exporter-prometheus = "0.13"

# Web framework
axum = "0.7"
tower-http = { version = "0.5", features = ["trace"] }
```

### Basic Setup

```rust
// tracing.rs
use opentelemetry::sdk::{
    trace::{self, RandomIdGenerator, Sampler},
    Resource,
};
use opentelemetry::KeyValue;
use opentelemetry_otlp::WithExportConfig;
use tracing_subscriber::{layer::SubscriberExt, util::SubscriberInitExt, EnvFilter};

pub fn init_tracing() -> Result<(), Box<dyn std::error::Error>> {
    // OpenTelemetry tracer
    let tracer = opentelemetry_otlp::new_pipeline()
        .tracing()
        .with_exporter(
            opentelemetry_otlp::new_exporter()
                .tonic()
                .with_endpoint(
                    std::env::var("OTEL_EXPORTER_OTLP_ENDPOINT")
                        .unwrap_or_else(|_| "http://localhost:4317".to_string()),
                ),
        )
        .with_trace_config(
            trace::config()
                .with_sampler(Sampler::ParentBased(Box::new(
                    Sampler::TraceIdRatioBased(0.1), // 10% sampling
                )))
                .with_id_generator(RandomIdGenerator::default())
                .with_resource(Resource::new(vec![
                    KeyValue::new("service.name", "my-service"),
                    KeyValue::new("service.version", env!("CARGO_PKG_VERSION")),
                    KeyValue::new(
                        "deployment.environment",
                        std::env::var("ENV").unwrap_or_else(|_| "development".to_string()),
                    ),
                ])),
        )
        .install_batch(opentelemetry::runtime::Tokio)?;

    // Tracing subscriber with OpenTelemetry layer
    let otel_layer = tracing_opentelemetry::layer().with_tracer(tracer);

    // JSON logging layer
    let fmt_layer = tracing_subscriber::fmt::layer()
        .json()
        .with_current_span(true)
        .with_span_list(true);

    tracing_subscriber::registry()
        .with(EnvFilter::from_default_env())
        .with(otel_layer)
        .with(fmt_layer)
        .init();

    Ok(())
}

pub fn shutdown_tracing() {
    opentelemetry::global::shutdown_tracer_provider();
}
```

---

## Axum Instrumentation

### Router Setup

```rust
use axum::{routing::get, Router};
use tower_http::trace::TraceLayer;

pub fn create_router() -> Router {
    Router::new()
        .route("/api/orders", get(list_orders).post(create_order))
        .route("/api/orders/:id", get(get_order))
        .route("/health/live", get(liveness))
        .route("/health/ready", get(readiness))
        .route("/metrics", get(metrics))
        .layer(TraceLayer::new_for_http())
}
```

### Custom Middleware with Metrics

```rust
use axum::{
    body::Body,
    extract::{MatchedPath, Request},
    middleware::Next,
    response::Response,
};
use metrics::{counter, histogram};
use std::time::Instant;

pub async fn metrics_middleware(request: Request, next: Next) -> Response {
    let start = Instant::now();
    let method = request.method().clone();
    let path = request
        .extensions()
        .get::<MatchedPath>()
        .map(|p| p.as_str().to_string())
        .unwrap_or_else(|| request.uri().path().to_string());

    let response = next.run(request).await;

    let duration = start.elapsed().as_secs_f64();
    let status = response.status().as_u16().to_string();

    counter!(
        "http_requests_total",
        "method" => method.to_string(),
        "route" => path.clone(),
        "status" => status
    )
    .increment(1);

    histogram!(
        "http_request_duration_seconds",
        "method" => method.to_string(),
        "route" => path
    )
    .record(duration);

    response
}
```

### Handler with Tracing

```rust
use axum::{extract::Path, Json};
use tracing::{instrument, info, error, Span};

#[instrument(skip(db), fields(order_id = %id))]
pub async fn get_order(
    Path(id): Path<String>,
    db: axum::Extension<Database>,
) -> Result<Json<Order>, AppError> {
    info!("Fetching order");

    let order = db
        .get_order(&id)
        .await
        .map_err(|e| {
            error!(error = %e, "Failed to fetch order");
            AppError::Internal(e.to_string())
        })?
        .ok_or_else(|| {
            info!("Order not found");
            AppError::NotFound
        })?;

    Ok(Json(order))
}
```

---

## Database Instrumentation

### SQLx with Tracing

```rust
use sqlx::{postgres::PgPoolOptions, PgPool};
use tracing::instrument;

pub async fn init_database() -> Result<PgPool, sqlx::Error> {
    let pool = PgPoolOptions::new()
        .max_connections(10)
        .connect(&std::env::var("DATABASE_URL").expect("DATABASE_URL required"))
        .await?;

    Ok(pool)
}

#[instrument(skip(pool))]
pub async fn get_order(pool: &PgPool, id: &str) -> Result<Option<Order>, sqlx::Error> {
    sqlx::query_as!(
        Order,
        r#"SELECT id, user_id, status, created_at FROM orders WHERE id = $1"#,
        id
    )
    .fetch_optional(pool)
    .await
}
```

### Connection Pool Metrics

```rust
use metrics::gauge;
use sqlx::PgPool;
use tokio::time::{interval, Duration};

pub fn spawn_pool_metrics(pool: PgPool) {
    tokio::spawn(async move {
        let mut interval = interval(Duration::from_secs(15));
        loop {
            interval.tick().await;

            let size = pool.size() as f64;
            let idle = pool.num_idle() as f64;

            gauge!("db_connections_active").set(size - idle);
            gauge!("db_connections_idle").set(idle);
        }
    });
}
```

---

## Structured Logging

### JSON Logging with Trace Context

```rust
use tracing::{info, error, warn, Span};
use tracing_subscriber::fmt::format::JsonFields;

// Logs automatically include trace_id and span_id with JSON formatter

#[instrument]
pub async fn process_order(order: &Order) {
    info!(
        order_id = %order.id,
        user_id = %order.user_id,
        "Processing order"
    );

    // Structured fields
    info!(
        target: "orders",
        order_id = %order.id,
        total = order.total,
        items_count = order.items.len(),
        "Order details"
    );
}
```

### Custom Fields on Current Span

```rust
use tracing::Span;

pub async fn handle_request(user_id: &str) {
    // Add fields to current span
    Span::current().record("user.id", user_id);
    Span::current().record("user.tier", "premium");

    // These will appear in all child spans and logs
}
```

---

## Error Handling

```rust
use axum::{
    http::StatusCode,
    response::{IntoResponse, Response},
    Json,
};
use metrics::counter;
use serde_json::json;
use tracing::{error, Span};

#[derive(Debug, thiserror::Error)]
pub enum AppError {
    #[error("Not found")]
    NotFound,

    #[error("Validation error: {0}")]
    Validation(String),

    #[error("Internal error: {0}")]
    Internal(String),

    #[error("Database error: {0}")]
    Database(#[from] sqlx::Error),
}

impl AppError {
    fn error_type(&self) -> &'static str {
        match self {
            AppError::NotFound => "not_found",
            AppError::Validation(_) => "validation",
            AppError::Internal(_) => "internal",
            AppError::Database(_) => "database",
        }
    }

    fn status_code(&self) -> StatusCode {
        match self {
            AppError::NotFound => StatusCode::NOT_FOUND,
            AppError::Validation(_) => StatusCode::BAD_REQUEST,
            AppError::Internal(_) | AppError::Database(_) => StatusCode::INTERNAL_SERVER_ERROR,
        }
    }
}

impl IntoResponse for AppError {
    fn into_response(self) -> Response {
        let error_type = self.error_type();
        let status = self.status_code();

        // Record error on span
        Span::current().record("error.type", error_type);
        Span::current().record("error", true);

        // Log error
        error!(
            error_type = error_type,
            error_message = %self,
            "Request failed"
        );

        // Increment metric
        counter!("errors_total", "error_type" => error_type).increment(1);

        let body = Json(json!({
            "error": {
                "type": error_type,
                "message": self.to_string(),
            }
        }));

        (status, body).into_response()
    }
}
```

---

## Health Checks

```rust
use axum::{http::StatusCode, response::IntoResponse, Json};
use serde::Serialize;
use sqlx::PgPool;
use std::sync::atomic::{AtomicBool, Ordering};

static STARTUP_COMPLETE: AtomicBool = AtomicBool::new(false);

#[derive(Serialize)]
struct HealthResponse {
    status: &'static str,
    #[serde(skip_serializing_if = "Option::is_none")]
    dependencies: Option<std::collections::HashMap<String, String>>,
}

pub async fn liveness() -> impl IntoResponse {
    Json(HealthResponse {
        status: "ok",
        dependencies: None,
    })
}

pub async fn readiness(
    axum::Extension(pool): axum::Extension<PgPool>,
    axum::Extension(redis): axum::Extension<redis::Client>,
) -> impl IntoResponse {
    let mut checks = std::collections::HashMap::new();

    // Check database
    match tokio::time::timeout(
        std::time::Duration::from_secs(2),
        sqlx::query("SELECT 1").execute(&pool),
    )
    .await
    {
        Ok(Ok(_)) => checks.insert("database".to_string(), "healthy".to_string()),
        Ok(Err(e)) => checks.insert("database".to_string(), format!("unhealthy: {}", e)),
        Err(_) => checks.insert("database".to_string(), "unhealthy: timeout".to_string()),
    };

    // Check Redis
    match tokio::time::timeout(
        std::time::Duration::from_secs(2),
        redis::cmd("PING").query_async::<_, String>(&mut redis.get_async_connection().await.unwrap()),
    )
    .await
    {
        Ok(Ok(_)) => checks.insert("cache".to_string(), "healthy".to_string()),
        Ok(Err(e)) => checks.insert("cache".to_string(), format!("unhealthy: {}", e)),
        Err(_) => checks.insert("cache".to_string(), "unhealthy: timeout".to_string()),
    };

    let all_healthy = checks.values().all(|v| v == "healthy");
    let status = if all_healthy {
        StatusCode::OK
    } else {
        StatusCode::SERVICE_UNAVAILABLE
    };

    (
        status,
        Json(HealthResponse {
            status: if all_healthy { "healthy" } else { "unhealthy" },
            dependencies: Some(checks),
        }),
    )
}

pub async fn startup() -> impl IntoResponse {
    if STARTUP_COMPLETE.load(Ordering::Relaxed) {
        (StatusCode::OK, Json(HealthResponse { status: "ok", dependencies: None }))
    } else {
        (
            StatusCode::SERVICE_UNAVAILABLE,
            Json(HealthResponse { status: "starting", dependencies: None }),
        )
    }
}

pub fn mark_startup_complete() {
    STARTUP_COMPLETE.store(true, Ordering::Relaxed);
}
```

---

## Metrics Endpoint

```rust
use axum::response::IntoResponse;
use metrics_exporter_prometheus::{PrometheusBuilder, PrometheusHandle};

pub fn init_metrics() -> PrometheusHandle {
    PrometheusBuilder::new()
        .install_recorder()
        .expect("Failed to install Prometheus recorder")
}

pub async fn metrics(handle: axum::Extension<PrometheusHandle>) -> impl IntoResponse {
    handle.render()
}
```

---

## Tokio Task Tracing

```rust
use tracing::{instrument, Instrument};

#[instrument(skip(pool))]
pub async fn process_batch(pool: &PgPool, batch: Vec<Order>) -> Result<(), AppError> {
    let handles: Vec<_> = batch
        .into_iter()
        .map(|order| {
            let pool = pool.clone();
            // Preserve span context in spawned task
            tokio::spawn(
                async move {
                    process_single_order(&pool, order).await
                }
                .instrument(tracing::info_span!("process_order")),
            )
        })
        .collect();

    for handle in handles {
        handle.await??;
    }

    Ok(())
}
```

---

## Anti-Patterns to Avoid

### 1. Blocking the Tokio Runtime
```rust
// BAD: Blocking in async context
async fn bad_function() {
    std::thread::sleep(Duration::from_secs(1)); // Blocks runtime!
}

// GOOD: Use tokio's async sleep
async fn good_function() {
    tokio::time::sleep(Duration::from_secs(1)).await;
}
```

### 2. Unnecessary Allocations in Hot Paths
```rust
// BAD: Allocating String for each metric
counter!(
    "requests_total",
    "method" => method.to_string(),  // Allocation!
)

// GOOD: Use &'static str when possible
counter!(
    "requests_total",
    "method" => method.as_str(),  // No allocation
)
```

### 3. Missing Span Guards
```rust
// BAD: Span not properly entered
let span = info_span!("operation");
// Work happens outside span context

// GOOD: Use guard or instrument macro
let _guard = span.enter();
// or
#[instrument]
async fn operation() { }
```

### 4. Not Propagating Context
```rust
// BAD: Context lost across spawn
tokio::spawn(async { do_work().await });

// GOOD: Use Instrument
tokio::spawn(do_work().instrument(info_span!("background_task")));
```

---

## Full Example

See `templates/rust/middleware.rs` for a complete implementation.

## Related

- `../vendors/datadog/rust.md` - Datadog-specific setup
- `../vendors/grafana/rust.md` - Prometheus/Grafana setup
- `../../patterns/async-patterns.md` - Async best practices
