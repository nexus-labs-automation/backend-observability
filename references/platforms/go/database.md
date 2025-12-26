# Go Database Instrumentation

## OTel SQL Wrapper

```go
import (
    "database/sql"
    "github.com/XSAM/otelsql"
    semconv "go.opentelemetry.io/otel/semconv/v1.21.0"
)

func initDB() (*sql.DB, error) {
    db, err := otelsql.Open("postgres", os.Getenv("DATABASE_URL"),
        otelsql.WithAttributes(semconv.DBSystemPostgreSQL),
        otelsql.WithDBName("mydb"),
    )
    if err != nil {
        return nil, err
    }

    // Register pool stats for metrics
    otelsql.RegisterDBStatsMetrics(db, otelsql.WithAttributes(
        semconv.DBSystemPostgreSQL,
    ))

    return db, nil
}
```

## Connection Pool Metrics

```go
var (
    dbConnectionsActive = promauto.NewGaugeVec(
        prometheus.GaugeOpts{Name: "db_connections_active", Help: "Active DB connections"},
        []string{"db"},
    )
    dbConnectionsIdle = promauto.NewGaugeVec(
        prometheus.GaugeOpts{Name: "db_connections_idle", Help: "Idle DB connections"},
        []string{"db"},
    )
    dbConnectionsWaitCount = promauto.NewCounterVec(
        prometheus.CounterOpts{Name: "db_connections_wait_count", Help: "Connections that waited"},
        []string{"db"},
    )
)

func collectDBMetrics(db *sql.DB, dbName string) {
    go func() {
        var lastWaitCount int64
        ticker := time.NewTicker(15 * time.Second)
        for range ticker.C {
            stats := db.Stats()
            dbConnectionsActive.WithLabelValues(dbName).Set(float64(stats.InUse))
            dbConnectionsIdle.WithLabelValues(dbName).Set(float64(stats.Idle))
            dbConnectionsWaitCount.WithLabelValues(dbName).Add(float64(stats.WaitCount - lastWaitCount))
            lastWaitCount = stats.WaitCount
        }
    }()
}
```

## GORM Instrumentation

```go
import "gorm.io/plugin/opentelemetry/tracing"

db, _ := gorm.Open(postgres.Open(dsn))
db.Use(tracing.NewPlugin())
```

## Span Attributes

Required attributes for database spans:
- `db.system` (postgresql, mysql)
- `db.operation` (SELECT, INSERT)
- `db.name` (database name)
- `db.sql.table` (table name)
- `db.statement` (parameterized query only!)
