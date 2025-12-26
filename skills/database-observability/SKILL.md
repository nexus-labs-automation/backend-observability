---
name: database-observability
description: "Instrument database queries, connection pools, and detect N+1 queries"
triggers:
  - "instrument database"
  - "trace queries"
  - "database metrics"
  - "connection pool monitoring"
  - "slow query detection"
  - "N+1 query detection"
  - "ORM tracing"
  - "SQL instrumentation"
priority: 2
---

# Database Observability

Instrument database queries, connection pools, and detect performance issues.

## Core Principle

Database is often the bottleneck. Track:
1. **Query duration** - Find slow queries
2. **Connection pool health** - Detect saturation
3. **Query patterns** - Spot N+1 queries

## What to Capture

### Query Spans

| Attribute | Example | Required |
|-----------|---------|----------|
| `db.system` | postgresql, mysql, mongodb | Yes |
| `db.operation` | SELECT, INSERT, UPDATE | Yes |
| `db.name` | orders_db | Yes |
| `db.sql.table` | users | Recommended |
| `db.rows_affected` | 42 | Recommended |
| `db.statement` | SELECT * FROM users WHERE id = ? | Optional (parameterized only!) |

### Connection Pool Metrics (USE)

| Metric | Type | Description |
|--------|------|-------------|
| `db.connections.active` | Gauge | Currently in use |
| `db.connections.idle` | Gauge | Available but unused |
| `db.connections.max` | Gauge | Pool size limit |
| `db.connections.wait_count` | Counter | Requests that had to wait |
| `db.connections.wait_duration` | Histogram | Time spent waiting |

## RED for Database

### Rate
```
db.queries.count{operation="SELECT", table="users"}
```

### Errors
```
db.queries.errors{operation="SELECT", table="users", error_type="timeout"}
db.connections.errors{error_type="max_connections"}
```

### Duration
```
db.query.duration{operation="SELECT", table="users"}
  p50: 5ms
  p95: 25ms
  p99: 100ms
```

## Common Issues to Detect

### 1. N+1 Queries

**Pattern:** Many identical queries in one request

```
SELECT * FROM orders WHERE id = 1
SELECT * FROM users WHERE id = 10  -- N+1
SELECT * FROM users WHERE id = 11  -- N+1
SELECT * FROM users WHERE id = 12  -- N+1
...
```

**Detection:**
```go
// Track query count per request
queriesInRequest := span.Attribute("db.queries.count")
if queriesInRequest > 10 {
    logger.Warn("Potential N+1", "count", queriesInRequest)
}
```

**Fix:** Use eager loading (JOIN, IN clause)

### 2. Slow Queries

**Pattern:** Queries exceeding p95 threshold

**Detection:**
```go
if duration > slowQueryThreshold {
    span.SetAttributes(attribute.Bool("db.slow_query", true))
    logger.Warn("Slow query", "duration_ms", duration, "operation", op)
}
```

### 3. Connection Pool Exhaustion

**Pattern:** `wait_count` increasing, `wait_duration` growing

**Detection:**
```go
stats := db.Stats()
if stats.WaitCount > lastWaitCount {
    logger.Warn("Connection pool saturation",
        "wait_count", stats.WaitCount,
        "wait_duration_avg", stats.WaitDuration/time.Duration(stats.WaitCount),
    )
}
```

## Implementation Pattern

### Query Wrapper

```
Before query:
  → Start span with db.system, db.operation, db.sql.table
  → Start timer

After query:
  → Record duration
  → Set db.rows_affected
  → If error: record error + type
  → End span
```

### Connection Pool Monitor

```
Every 10 seconds:
  → Get pool stats
  → Record db.connections.active
  → Record db.connections.idle
  → Record db.connections.wait_count (cumulative)
  → Record db.connections.wait_duration (cumulative)
```

## Platform Examples

### Go (database/sql + OTel)
```go
import "go.opentelemetry.io/contrib/instrumentation/database/sql/otelsql"

db, err := otelsql.Open("postgres", dsn,
    otelsql.WithAttributes(semconv.DBSystemPostgreSQL),
)

// Connection pool monitoring
go func() {
    for {
        stats := db.Stats()
        dbConnectionsActive.Set(float64(stats.InUse))
        dbConnectionsIdle.Set(float64(stats.Idle))
        dbConnectionsWaitCount.Add(float64(stats.WaitCount - lastWaitCount))
        lastWaitCount = stats.WaitCount
        time.Sleep(10 * time.Second)
    }
}()
```

### Python (SQLAlchemy + OTel)
```python
from opentelemetry.instrumentation.sqlalchemy import SQLAlchemyInstrumentor

SQLAlchemyInstrumentor().instrument(
    engine=engine,
    enable_commenter=True,
)

# Connection pool monitoring
@event.listens_for(engine, "checkout")
def on_checkout(dbapi_conn, connection_record, connection_proxy):
    pool_active.set(engine.pool.checkedout())
    pool_idle.set(engine.pool.checkedin())
```

### Node.js (Prisma + OTel)
```typescript
import { PrismaInstrumentation } from '@prisma/instrumentation';

const sdk = new NodeSDK({
  instrumentations: [new PrismaInstrumentation()],
});

// Add query duration logging
prisma.$use(async (params, next) => {
  const start = Date.now();
  const result = await next(params);
  const duration = Date.now() - start;

  dbQueryDuration.labels(params.model, params.action).observe(duration / 1000);

  if (duration > 100) {
    console.warn(`Slow query: ${params.model}.${params.action} took ${duration}ms`);
  }

  return result;
});
```

## Anti-Patterns

### 1. Logging full SQL with values
```go
// BAD: PII, high cardinality
span.SetAttribute("db.statement", "SELECT * FROM users WHERE email = 'john@example.com'")

// GOOD: Parameterized
span.SetAttribute("db.statement", "SELECT * FROM users WHERE email = ?")
```

### 2. No slow query alerting
```yaml
# Alert when p95 exceeds threshold
- alert: SlowDatabaseQueries
  expr: histogram_quantile(0.95, rate(db_query_duration_seconds_bucket[5m])) > 0.1
```

### 3. Ignoring connection pool metrics
```go
// Always monitor pool health
if stats.WaitCount > 0 {
    // Connection pool is saturated!
}
```

## Related Skills

- `skills/instrumentation-planning` - Overall strategy
- `skills/request-tracing` - HTTP layer
- `skills/cache-observability` - Cache layer

## Reference Files

- `references/methodology/use-methodology.md`
- `references/platforms/{platform}/database.md`
- `references/templates/{platform}/database-wrapper.template.md`
