//! Health Check utilities for Rust backend applications.
//!
//! Supports Axum, Actix-web, and standalone usage with proper liveness,
//! readiness, and startup probe patterns.
//!
//! # Example
//!
//! ```rust
//! use axum::{Router, routing::get};
//! use healthcheck::{HealthRegistry, DatabaseHealthChecker};
//!
//! let health = HealthRegistry::new("1.0.0");
//! health.register_readiness("database", DatabaseHealthChecker::new(pool));
//!
//! let app = Router::new()
//!     .route("/healthz", get(health.liveness_handler()))
//!     .route("/readyz", get(health.readiness_handler()));
//! ```

use std::collections::HashMap;
use std::future::Future;
use std::pin::Pin;
use std::sync::Arc;
use std::time::{Duration, Instant};

use chrono::Utc;
use serde::{Deserialize, Serialize};
use tokio::sync::RwLock;
use tokio::time::timeout;

// -----------------------------------------------------------------------------
// Types
// -----------------------------------------------------------------------------

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum HealthStatus {
    Healthy,
    Unhealthy,
    Degraded,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ComponentHealth {
    pub name: String,
    pub status: HealthStatus,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub message: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub latency_ms: Option<u64>,
    #[serde(skip_serializing_if = "HashMap::is_empty")]
    pub details: HashMap<String, serde_json::Value>,
}

impl ComponentHealth {
    pub fn healthy() -> Self {
        Self {
            name: String::new(),
            status: HealthStatus::Healthy,
            message: None,
            latency_ms: None,
            details: HashMap::new(),
        }
    }

    pub fn unhealthy(message: impl Into<String>) -> Self {
        Self {
            name: String::new(),
            status: HealthStatus::Unhealthy,
            message: Some(message.into()),
            latency_ms: None,
            details: HashMap::new(),
        }
    }

    pub fn with_detail(mut self, key: impl Into<String>, value: impl Serialize) -> Self {
        if let Ok(v) = serde_json::to_value(value) {
            self.details.insert(key.into(), v);
        }
        self
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct HealthResponse {
    pub status: HealthStatus,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub version: Option<String>,
    pub components: Vec<ComponentHealth>,
    pub timestamp: String,
}

/// Health checker function type
pub type HealthCheckerFn = Box<
    dyn Fn() -> Pin<Box<dyn Future<Output = ComponentHealth> + Send>> + Send + Sync,
>;

// -----------------------------------------------------------------------------
// Health Registry
// -----------------------------------------------------------------------------

/// Manages health checks for different probes.
///
/// - Liveness: Process is alive (DO NOT check external dependencies)
/// - Readiness: Service can handle requests (check dependencies)
/// - Startup: Initial setup complete (migrations, warmup)
pub struct HealthRegistry {
    version: String,
    timeout: Duration,
    liveness_checks: RwLock<HashMap<String, Arc<HealthCheckerFn>>>,
    readiness_checks: RwLock<HashMap<String, Arc<HealthCheckerFn>>>,
    startup_checks: RwLock<HashMap<String, Arc<HealthCheckerFn>>>,
}

impl HealthRegistry {
    pub fn new(version: impl Into<String>) -> Arc<Self> {
        Arc::new(Self {
            version: version.into(),
            timeout: Duration::from_secs(5),
            liveness_checks: RwLock::new(HashMap::new()),
            readiness_checks: RwLock::new(HashMap::new()),
            startup_checks: RwLock::new(HashMap::new()),
        })
    }

    pub fn with_timeout(version: impl Into<String>, timeout: Duration) -> Arc<Self> {
        Arc::new(Self {
            version: version.into(),
            timeout,
            liveness_checks: RwLock::new(HashMap::new()),
            readiness_checks: RwLock::new(HashMap::new()),
            startup_checks: RwLock::new(HashMap::new()),
        })
    }

    /// Register a liveness check.
    ///
    /// WARNING: Liveness checks should ONLY verify the process is alive.
    /// DO NOT check external dependencies - it causes unnecessary pod restarts.
    pub async fn register_liveness<F, Fut>(&self, name: impl Into<String>, checker: F)
    where
        F: Fn() -> Fut + Send + Sync + 'static,
        Fut: Future<Output = ComponentHealth> + Send + 'static,
    {
        let boxed: HealthCheckerFn = Box::new(move || Box::pin(checker()));
        self.liveness_checks
            .write()
            .await
            .insert(name.into(), Arc::new(boxed));
    }

    /// Register a readiness check.
    ///
    /// Include database, cache, and critical dependency checks here.
    /// Failure removes the pod from the service load balancer.
    pub async fn register_readiness<F, Fut>(&self, name: impl Into<String>, checker: F)
    where
        F: Fn() -> Fut + Send + Sync + 'static,
        Fut: Future<Output = ComponentHealth> + Send + 'static,
    {
        let boxed: HealthCheckerFn = Box::new(move || Box::pin(checker()));
        self.readiness_checks
            .write()
            .await
            .insert(name.into(), Arc::new(boxed));
    }

    /// Register a startup check.
    ///
    /// Check that initialization is complete (migrations, cache warmup).
    /// Prevents liveness/readiness from running until startup passes.
    pub async fn register_startup<F, Fut>(&self, name: impl Into<String>, checker: F)
    where
        F: Fn() -> Fut + Send + Sync + 'static,
        Fut: Future<Output = ComponentHealth> + Send + 'static,
    {
        let boxed: HealthCheckerFn = Box::new(move || Box::pin(checker()));
        self.startup_checks
            .write()
            .await
            .insert(name.into(), Arc::new(boxed));
    }

    async fn run_check(&self, name: &str, checker: &HealthCheckerFn) -> ComponentHealth {
        let start = Instant::now();

        let result = match timeout(self.timeout, checker()).await {
            Ok(mut health) => {
                health.name = name.to_string();
                health.latency_ms = Some(start.elapsed().as_millis() as u64);
                health
            }
            Err(_) => ComponentHealth {
                name: name.to_string(),
                status: HealthStatus::Unhealthy,
                message: Some("Health check timeout".to_string()),
                latency_ms: Some(self.timeout.as_millis() as u64),
                details: HashMap::new(),
            },
        };

        result
    }

    async fn run_checks(
        &self,
        checks: &RwLock<HashMap<String, Arc<HealthCheckerFn>>>,
    ) -> HealthResponse {
        let checks = checks.read().await;

        if checks.is_empty() {
            return HealthResponse {
                status: HealthStatus::Healthy,
                version: Some(self.version.clone()),
                components: vec![],
                timestamp: Utc::now().to_rfc3339(),
            };
        }

        let futures: Vec<_> = checks
            .iter()
            .map(|(name, checker)| {
                let name = name.clone();
                let checker = Arc::clone(checker);
                async move { self.run_check(&name, &checker).await }
            })
            .collect();

        let components: Vec<ComponentHealth> = futures::future::join_all(futures).await;

        let mut overall_status = HealthStatus::Healthy;
        for component in &components {
            match component.status {
                HealthStatus::Unhealthy => {
                    overall_status = HealthStatus::Unhealthy;
                }
                HealthStatus::Degraded if overall_status == HealthStatus::Healthy => {
                    overall_status = HealthStatus::Degraded;
                }
                _ => {}
            }
        }

        HealthResponse {
            status: overall_status,
            version: Some(self.version.clone()),
            components,
            timestamp: Utc::now().to_rfc3339(),
        }
    }

    pub async fn check_liveness(&self) -> HealthResponse {
        self.run_checks(&self.liveness_checks).await
    }

    pub async fn check_readiness(&self) -> HealthResponse {
        self.run_checks(&self.readiness_checks).await
    }

    pub async fn check_startup(&self) -> HealthResponse {
        self.run_checks(&self.startup_checks).await
    }
}

// -----------------------------------------------------------------------------
// Common Health Checkers
// -----------------------------------------------------------------------------

/// Create a basic liveness check.
///
/// This should ALWAYS return healthy unless the process is deadlocked.
/// DO NOT add external dependency checks to liveness.
pub fn process_health_checker() -> impl Fn() -> std::future::Ready<ComponentHealth> + Clone {
    || std::future::ready(ComponentHealth::healthy())
}

/// Create a health checker for SQLx pool.
#[cfg(feature = "sqlx")]
pub fn sqlx_health_checker<DB: sqlx::Database>(
    pool: sqlx::Pool<DB>,
) -> impl Fn() -> Pin<Box<dyn Future<Output = ComponentHealth> + Send>> + Clone + Send + Sync {
    move || {
        let pool = pool.clone();
        Box::pin(async move {
            match sqlx::query("SELECT 1").execute(&pool).await {
                Ok(_) => ComponentHealth::healthy(),
                Err(e) => ComponentHealth::unhealthy(e.to_string()),
            }
        })
    }
}

/// Create a health checker for Redis.
#[cfg(feature = "redis")]
pub fn redis_health_checker(
    client: redis::Client,
) -> impl Fn() -> Pin<Box<dyn Future<Output = ComponentHealth> + Send>> + Clone + Send + Sync {
    move || {
        let client = client.clone();
        Box::pin(async move {
            match client.get_async_connection().await {
                Ok(mut conn) => {
                    match redis::cmd("PING")
                        .query_async::<_, String>(&mut conn)
                        .await
                    {
                        Ok(response) if response == "PONG" => ComponentHealth::healthy(),
                        Ok(response) => {
                            ComponentHealth::unhealthy(format!("Unexpected response: {}", response))
                        }
                        Err(e) => ComponentHealth::unhealthy(e.to_string()),
                    }
                }
                Err(e) => ComponentHealth::unhealthy(e.to_string()),
            }
        })
    }
}

/// Create a health checker for an HTTP endpoint.
pub fn http_health_checker(
    url: String,
    timeout_duration: Duration,
) -> impl Fn() -> Pin<Box<dyn Future<Output = ComponentHealth> + Send>> + Clone + Send + Sync {
    move || {
        let url = url.clone();
        let timeout_duration = timeout_duration;
        Box::pin(async move {
            let client = reqwest::Client::builder()
                .timeout(timeout_duration)
                .build()
                .unwrap();

            match client.get(&url).send().await {
                Ok(response) => {
                    let status = response.status();
                    if status.is_success() {
                        ComponentHealth::healthy()
                            .with_detail("status_code", status.as_u16())
                    } else {
                        ComponentHealth::unhealthy(format!("Unhealthy status: {}", status))
                            .with_detail("status_code", status.as_u16())
                    }
                }
                Err(e) => ComponentHealth::unhealthy(e.to_string()),
            }
        })
    }
}

/// Create a health checker from a boolean function.
pub fn from_fn<F>(f: F, unhealthy_msg: &'static str) -> impl Fn() -> std::future::Ready<ComponentHealth> + Clone
where
    F: Fn() -> bool + Clone,
{
    move || {
        if f() {
            std::future::ready(ComponentHealth::healthy())
        } else {
            std::future::ready(ComponentHealth::unhealthy(unhealthy_msg))
        }
    }
}

// -----------------------------------------------------------------------------
// Axum Integration
// -----------------------------------------------------------------------------

#[cfg(feature = "axum")]
pub mod axum_integration {
    use super::*;
    use axum::{
        extract::State,
        http::StatusCode,
        response::{IntoResponse, Json},
    };

    pub async fn liveness_handler(State(health): State<Arc<HealthRegistry>>) -> impl IntoResponse {
        let response = health.check_liveness().await;
        let status = if response.status == HealthStatus::Unhealthy {
            StatusCode::SERVICE_UNAVAILABLE
        } else {
            StatusCode::OK
        };
        (status, Json(response))
    }

    pub async fn readiness_handler(State(health): State<Arc<HealthRegistry>>) -> impl IntoResponse {
        let response = health.check_readiness().await;
        let status = if response.status == HealthStatus::Unhealthy {
            StatusCode::SERVICE_UNAVAILABLE
        } else {
            StatusCode::OK
        };
        (status, Json(response))
    }

    pub async fn startup_handler(State(health): State<Arc<HealthRegistry>>) -> impl IntoResponse {
        let response = health.check_startup().await;
        let status = if response.status == HealthStatus::Unhealthy {
            StatusCode::SERVICE_UNAVAILABLE
        } else {
            StatusCode::OK
        };
        (status, Json(response))
    }
}

// -----------------------------------------------------------------------------
// Usage Example
// -----------------------------------------------------------------------------

/*
use axum::{Router, routing::get};
use std::sync::Arc;

#[tokio::main]
async fn main() {
    // Create health registry
    let health = HealthRegistry::new("1.0.0");

    // Liveness: Only process health - DO NOT check external deps
    health.register_liveness("process", process_health_checker()).await;

    // Readiness: All dependencies required for traffic
    health.register_readiness("database", sqlx_health_checker(pool.clone())).await;
    health.register_readiness("redis", redis_health_checker(redis_client)).await;
    health.register_readiness("payment-api", http_health_checker(
        "https://api.stripe.com/health".to_string(),
        Duration::from_secs(5),
    )).await;

    // Startup: One-time initialization
    let migrations_complete = Arc::new(std::sync::atomic::AtomicBool::new(false));
    let mc = migrations_complete.clone();
    health.register_startup("migrations", from_fn(
        move || mc.load(std::sync::atomic::Ordering::SeqCst),
        "Migrations pending",
    )).await;

    // Build router with health endpoints
    let app = Router::new()
        .route("/healthz", get(axum_integration::liveness_handler))
        .route("/readyz", get(axum_integration::readiness_handler))
        .route("/startupz", get(axum_integration::startup_handler))
        .with_state(health);

    // Endpoints created:
    // GET /healthz  - Kubernetes liveness probe
    // GET /readyz   - Kubernetes readiness probe
    // GET /startupz - Kubernetes startup probe

    axum::Server::bind(&"0.0.0.0:8080".parse().unwrap())
        .serve(app.into_make_service())
        .await
        .unwrap();
}
*/
