//! Database observability utilities for Rust.
//!
//! # Usage with SQLx
//!
//! ```rust
//! use sqlx::PgPool;
//! use database::{TracedPool, instrument_pool};
//!
//! let pool = PgPool::connect("postgres://...").await?;
//! let traced_pool = TracedPool::new(pool, "my-service", "users-db");
//!
//! // Or use the extension trait
//! let rows = pool
//!     .traced_query("SELECT * FROM users WHERE id = $1", "users-db")
//!     .bind(user_id)
//!     .fetch_all()
//!     .await?;
//! ```

use metrics::{counter, gauge, histogram};
use opentelemetry::{
    global,
    trace::{Span, SpanKind, Status, TraceContextExt, Tracer},
    Context, KeyValue,
};
use sqlx::{Database, Executor, Pool};
use std::time::{Duration, Instant};
use tracing::{info, warn};

// -----------------------------------------------------------------------------
// Metrics
// -----------------------------------------------------------------------------

/// Record database query metrics
fn record_query_metrics(
    database: &str,
    operation: &str,
    duration: Duration,
    success: bool,
    slow_threshold: Duration,
) {
    let status = if success { "success" } else { "error" };

    histogram!(
        "db_query_duration_seconds",
        "database" => database.to_string(),
        "operation" => operation.to_string(),
        "status" => status.to_string()
    )
    .record(duration.as_secs_f64());

    counter!(
        "db_queries_total",
        "database" => database.to_string(),
        "operation" => operation.to_string(),
        "status" => status.to_string()
    )
    .increment(1);

    if duration > slow_threshold {
        counter!(
            "db_slow_queries_total",
            "database" => database.to_string()
        )
        .increment(1);
    }
}

/// Record connection pool metrics
pub fn record_pool_metrics<DB: Database>(pool: &Pool<DB>, database: &str) {
    let size = pool.size() as f64;
    let num_idle = pool.num_idle() as f64;

    gauge!(
        "db_pool_connections",
        "database" => database.to_string(),
        "state" => "total"
    )
    .set(size);

    gauge!(
        "db_pool_connections",
        "database" => database.to_string(),
        "state" => "idle"
    )
    .set(num_idle);

    gauge!(
        "db_pool_connections",
        "database" => database.to_string(),
        "state" => "in_use"
    )
    .set(size - num_idle);
}

// -----------------------------------------------------------------------------
// Traced Query Builder
// -----------------------------------------------------------------------------

/// Configuration for traced queries
pub struct TracedQueryConfig {
    pub service_name: String,
    pub database_name: String,
    pub database_system: String,
    pub slow_query_threshold: Duration,
    pub record_statement: bool,
}

impl Default for TracedQueryConfig {
    fn default() -> Self {
        Self {
            service_name: "database".to_string(),
            database_name: "default".to_string(),
            database_system: "postgresql".to_string(),
            slow_query_threshold: Duration::from_millis(100),
            record_statement: false,
        }
    }
}

impl TracedQueryConfig {
    pub fn new(service_name: impl Into<String>, database_name: impl Into<String>) -> Self {
        Self {
            service_name: service_name.into(),
            database_name: database_name.into(),
            ..Default::default()
        }
    }

    pub fn database_system(mut self, system: impl Into<String>) -> Self {
        self.database_system = system.into();
        self
    }

    pub fn slow_query_threshold(mut self, threshold: Duration) -> Self {
        self.slow_query_threshold = threshold;
        self
    }

    pub fn record_statement(mut self, record: bool) -> Self {
        self.record_statement = record;
        self
    }
}

// -----------------------------------------------------------------------------
// Traced Query Execution
// -----------------------------------------------------------------------------

/// Execute a traced query
pub async fn traced_query<F, T, E>(
    config: &TracedQueryConfig,
    operation: &str,
    sql: Option<&str>,
    query_fn: F,
) -> Result<T, E>
where
    F: std::future::Future<Output = Result<T, E>>,
    E: std::fmt::Display,
{
    let tracer = global::tracer(&config.service_name);
    let span_name = format!("db.{}", operation.to_lowercase());

    let mut span = tracer
        .span_builder(span_name)
        .with_kind(SpanKind::Client)
        .with_attributes(vec![
            KeyValue::new("db.system", config.database_system.clone()),
            KeyValue::new("db.name", config.database_name.clone()),
            KeyValue::new("db.operation", operation.to_string()),
        ])
        .start(&tracer);

    if config.record_statement {
        if let Some(statement) = sql {
            span.set_attribute(KeyValue::new("db.statement", sanitize_query(statement)));
        }
    }

    let cx = Context::current_with_span(span);
    let _guard = cx.attach();

    let start = Instant::now();
    let result = query_fn.await;
    let duration = start.elapsed();

    // Record metrics
    let success = result.is_ok();
    record_query_metrics(
        &config.database_name,
        operation,
        duration,
        success,
        config.slow_query_threshold,
    );

    // Update span
    cx.span()
        .set_attribute(KeyValue::new("db.duration_ms", duration.as_millis() as i64));

    if duration > config.slow_query_threshold {
        cx.span().set_attribute(KeyValue::new("db.slow_query", true));
        cx.span().add_event(
            "slow_query",
            vec![
                KeyValue::new("threshold_ms", config.slow_query_threshold.as_millis() as i64),
                KeyValue::new("duration_ms", duration.as_millis() as i64),
            ],
        );
        warn!(
            database = %config.database_name,
            operation = %operation,
            duration_ms = %duration.as_millis(),
            "Slow database query"
        );
    }

    match &result {
        Ok(_) => {}
        Err(e) => {
            cx.span().set_status(Status::Error {
                description: e.to_string().into(),
            });
        }
    }

    cx.span().end();

    result
}

// -----------------------------------------------------------------------------
// Traced Transaction
// -----------------------------------------------------------------------------

/// Execute operations within a traced transaction
pub async fn traced_transaction<F, T, E>(
    config: &TracedQueryConfig,
    transaction_fn: F,
) -> Result<T, E>
where
    F: std::future::Future<Output = Result<T, E>>,
    E: std::fmt::Display,
{
    let tracer = global::tracer(&config.service_name);

    let mut span = tracer
        .span_builder("db.transaction")
        .with_kind(SpanKind::Client)
        .with_attributes(vec![
            KeyValue::new("db.system", config.database_system.clone()),
            KeyValue::new("db.name", config.database_name.clone()),
        ])
        .start(&tracer);

    let cx = Context::current_with_span(span);
    let _guard = cx.attach();

    let start = Instant::now();
    let result = transaction_fn.await;
    let duration = start.elapsed();

    cx.span().set_attribute(KeyValue::new(
        "db.transaction_duration_ms",
        duration.as_millis() as i64,
    ));

    match &result {
        Ok(_) => {
            cx.span()
                .set_attribute(KeyValue::new("db.transaction_result", "commit"));
        }
        Err(e) => {
            cx.span()
                .set_attribute(KeyValue::new("db.transaction_result", "rollback"));
            cx.span().set_status(Status::Error {
                description: e.to_string().into(),
            });
        }
    }

    cx.span().end();

    result
}

// -----------------------------------------------------------------------------
// SQLx Pool Extension Trait
// -----------------------------------------------------------------------------

use async_trait::async_trait;
use sqlx::postgres::{PgPool, PgRow};
use sqlx::Error as SqlxError;

/// Extension trait for traced database operations
#[async_trait]
pub trait TracedPoolExt {
    /// Execute a traced query
    async fn traced_fetch_all(
        &self,
        query: &str,
        config: &TracedQueryConfig,
    ) -> Result<Vec<PgRow>, SqlxError>;

    /// Execute a traced query returning optional row
    async fn traced_fetch_optional(
        &self,
        query: &str,
        config: &TracedQueryConfig,
    ) -> Result<Option<PgRow>, SqlxError>;

    /// Execute a traced statement
    async fn traced_execute(
        &self,
        query: &str,
        config: &TracedQueryConfig,
    ) -> Result<u64, SqlxError>;
}

#[async_trait]
impl TracedPoolExt for PgPool {
    async fn traced_fetch_all(
        &self,
        query: &str,
        config: &TracedQueryConfig,
    ) -> Result<Vec<PgRow>, SqlxError> {
        let operation = detect_operation(query);

        traced_query(config, &operation, Some(query), async {
            sqlx::query(query).fetch_all(self).await
        })
        .await
    }

    async fn traced_fetch_optional(
        &self,
        query: &str,
        config: &TracedQueryConfig,
    ) -> Result<Option<PgRow>, SqlxError> {
        let operation = detect_operation(query);

        traced_query(config, &operation, Some(query), async {
            sqlx::query(query).fetch_optional(self).await
        })
        .await
    }

    async fn traced_execute(
        &self,
        query: &str,
        config: &TracedQueryConfig,
    ) -> Result<u64, SqlxError> {
        let operation = detect_operation(query);

        traced_query(config, &operation, Some(query), async {
            let result = sqlx::query(query).execute(self).await?;
            Ok(result.rows_affected())
        })
        .await
    }
}

// -----------------------------------------------------------------------------
// Health Check
// -----------------------------------------------------------------------------

use std::sync::Arc;

/// Database health checker
pub struct DatabaseHealthCheck {
    pool: Arc<PgPool>,
    name: String,
    timeout: Duration,
}

impl DatabaseHealthCheck {
    pub fn new(pool: PgPool, name: impl Into<String>) -> Self {
        Self {
            pool: Arc::new(pool),
            name: name.into(),
            timeout: Duration::from_secs(5),
        }
    }

    pub fn timeout(mut self, timeout: Duration) -> Self {
        self.timeout = timeout;
        self
    }

    pub async fn check(&self) -> HealthCheckResult {
        let start = Instant::now();

        match tokio::time::timeout(self.timeout, sqlx::query("SELECT 1").fetch_one(&*self.pool))
            .await
        {
            Ok(Ok(_)) => {
                let latency = start.elapsed();
                HealthCheckResult {
                    name: self.name.clone(),
                    status: "healthy".to_string(),
                    latency_ms: Some(latency.as_millis() as u64),
                    error: None,
                    pool_stats: Some(self.get_pool_stats()),
                }
            }
            Ok(Err(e)) => HealthCheckResult {
                name: self.name.clone(),
                status: "unhealthy".to_string(),
                latency_ms: None,
                error: Some(e.to_string()),
                pool_stats: Some(self.get_pool_stats()),
            },
            Err(_) => HealthCheckResult {
                name: self.name.clone(),
                status: "unhealthy".to_string(),
                latency_ms: None,
                error: Some("Health check timeout".to_string()),
                pool_stats: Some(self.get_pool_stats()),
            },
        }
    }

    fn get_pool_stats(&self) -> PoolStats {
        PoolStats {
            size: self.pool.size(),
            idle: self.pool.num_idle() as u32,
        }
    }
}

#[derive(Debug, serde::Serialize)]
pub struct HealthCheckResult {
    pub name: String,
    pub status: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub latency_ms: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub pool_stats: Option<PoolStats>,
}

#[derive(Debug, serde::Serialize)]
pub struct PoolStats {
    pub size: u32,
    pub idle: u32,
}

// -----------------------------------------------------------------------------
// Pool Metrics Collector
// -----------------------------------------------------------------------------

use tokio::time::interval;

/// Start a background task to collect pool metrics
pub fn start_pool_metrics_collector(pool: PgPool, database: String, interval_secs: u64) {
    tokio::spawn(async move {
        let mut ticker = interval(Duration::from_secs(interval_secs));

        loop {
            ticker.tick().await;
            record_pool_metrics(&pool, &database);
        }
    });
}

// -----------------------------------------------------------------------------
// Helper Functions
// -----------------------------------------------------------------------------

/// Detect SQL operation from query
fn detect_operation(query: &str) -> String {
    let query_upper = query.trim().to_uppercase();

    if query_upper.starts_with("SELECT") {
        "SELECT".to_string()
    } else if query_upper.starts_with("INSERT") {
        "INSERT".to_string()
    } else if query_upper.starts_with("UPDATE") {
        "UPDATE".to_string()
    } else if query_upper.starts_with("DELETE") {
        "DELETE".to_string()
    } else if query_upper.starts_with("CREATE") {
        "CREATE".to_string()
    } else if query_upper.starts_with("DROP") {
        "DROP".to_string()
    } else if query_upper.starts_with("ALTER") {
        "ALTER".to_string()
    } else {
        "UNKNOWN".to_string()
    }
}

/// Sanitize query for logging/tracing
fn sanitize_query(query: &str) -> String {
    // Remove excessive whitespace
    let query: String = query.split_whitespace().collect::<Vec<_>>().join(" ");

    // Truncate long queries
    if query.len() > 500 {
        format!("{}...", &query[..500])
    } else {
        query
    }
}

// -----------------------------------------------------------------------------
// Redis Client Wrapper (Optional)
// -----------------------------------------------------------------------------

#[cfg(feature = "redis")]
pub mod redis {
    use super::*;
    use redis::{aio::ConnectionManager, AsyncCommands, RedisError};

    /// Traced Redis client wrapper
    pub struct TracedRedis {
        conn: ConnectionManager,
        config: TracedQueryConfig,
    }

    impl TracedRedis {
        pub fn new(conn: ConnectionManager, service_name: &str, database_name: &str) -> Self {
            Self {
                conn,
                config: TracedQueryConfig::new(service_name, database_name)
                    .database_system("redis")
                    .slow_query_threshold(Duration::from_millis(10)),
            }
        }

        pub async fn get<K: ToString, V: redis::FromRedisValue>(
            &mut self,
            key: K,
        ) -> Result<V, RedisError> {
            let key_str = key.to_string();
            traced_query(&self.config, "GET", Some(&format!("GET {}", key_str)), async {
                self.conn.get(&key_str).await
            })
            .await
        }

        pub async fn set<K: ToString, V: redis::ToRedisArgs>(
            &mut self,
            key: K,
            value: V,
        ) -> Result<(), RedisError> {
            let key_str = key.to_string();
            traced_query(&self.config, "SET", Some(&format!("SET {}", key_str)), async {
                self.conn.set(&key_str, value).await
            })
            .await
        }

        pub async fn del<K: ToString>(&mut self, key: K) -> Result<(), RedisError> {
            let key_str = key.to_string();
            traced_query(&self.config, "DEL", Some(&format!("DEL {}", key_str)), async {
                self.conn.del(&key_str).await
            })
            .await
        }
    }
}
