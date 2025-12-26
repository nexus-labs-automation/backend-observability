# Go Observability Guide

Comprehensive guide for instrumenting Go backend services with OpenTelemetry.

## Quick Start

### Dependencies

```bash
go get go.opentelemetry.io/otel
go get go.opentelemetry.io/otel/sdk
go get go.opentelemetry.io/otel/exporters/otlp/otlptrace/otlptracegrpc
go get go.opentelemetry.io/otel/exporters/prometheus
go get go.opentelemetry.io/contrib/instrumentation/net/http/otelhttp
go get github.com/prometheus/client_golang/prometheus
```

### Basic Setup

```go
package main

import (
    "context"
    "log/slog"
    "net/http"
    "os"

    "go.opentelemetry.io/otel"
    "go.opentelemetry.io/otel/exporters/otlp/otlptrace/otlptracegrpc"
    "go.opentelemetry.io/otel/propagation"
    "go.opentelemetry.io/otel/sdk/resource"
    sdktrace "go.opentelemetry.io/otel/sdk/trace"
    semconv "go.opentelemetry.io/otel/semconv/v1.21.0"
)

func initTracer(ctx context.Context) (*sdktrace.TracerProvider, error) {
    exporter, err := otlptracegrpc.New(ctx,
        otlptracegrpc.WithEndpoint(os.Getenv("OTEL_EXPORTER_OTLP_ENDPOINT")),
        otlptracegrpc.WithInsecure(),
    )
    if err != nil {
        return nil, err
    }

    res, err := resource.New(ctx,
        resource.WithAttributes(
            semconv.ServiceName("my-service"),
            semconv.ServiceVersion("1.0.0"),
            semconv.DeploymentEnvironment(os.Getenv("ENV")),
        ),
    )
    if err != nil {
        return nil, err
    }

    tp := sdktrace.NewTracerProvider(
        sdktrace.WithBatcher(exporter),
        sdktrace.WithResource(res),
        sdktrace.WithSampler(sdktrace.ParentBased(
            sdktrace.TraceIDRatioBased(0.1), // 10% sampling in prod
        )),
    )

    otel.SetTracerProvider(tp)
    otel.SetTextMapPropagator(propagation.NewCompositeTextMapPropagator(
        propagation.TraceContext{},
        propagation.Baggage{},
    ))

    return tp, nil
}
```

---

## HTTP Instrumentation

### Using chi router

```go
import (
    "github.com/go-chi/chi/v5"
    "go.opentelemetry.io/contrib/instrumentation/net/http/otelhttp"
)

func main() {
    r := chi.NewRouter()

    // Middleware for tracing
    r.Use(func(next http.Handler) http.Handler {
        return otelhttp.NewHandler(next, "server",
            otelhttp.WithMessageEvents(otelhttp.ReadEvents, otelhttp.WriteEvents),
        )
    })

    // Custom middleware for route-based span naming
    r.Use(func(next http.Handler) http.Handler {
        return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
            rctx := chi.RouteContext(r.Context())
            if rctx != nil && rctx.RoutePattern() != "" {
                span := trace.SpanFromContext(r.Context())
                span.SetName(r.Method + " " + rctx.RoutePattern())
                span.SetAttributes(
                    attribute.String("http.route", rctx.RoutePattern()),
                )
            }
            next.ServeHTTP(w, r)
        })
    })

    r.Get("/api/orders/{id}", getOrder)
    r.Post("/api/orders", createOrder)
}
```

### Metrics Middleware

```go
import (
    "github.com/prometheus/client_golang/prometheus"
    "github.com/prometheus/client_golang/prometheus/promauto"
)

var (
    httpRequestsTotal = promauto.NewCounterVec(
        prometheus.CounterOpts{
            Name: "http_requests_total",
            Help: "Total HTTP requests",
        },
        []string{"method", "route", "status"},
    )

    httpRequestDuration = promauto.NewHistogramVec(
        prometheus.HistogramOpts{
            Name:    "http_request_duration_seconds",
            Help:    "HTTP request duration",
            Buckets: []float64{.005, .01, .025, .05, .1, .25, .5, 1, 2.5, 5, 10},
        },
        []string{"method", "route"},
    )
)

func metricsMiddleware(next http.Handler) http.Handler {
    return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
        start := time.Now()
        ww := middleware.NewWrapResponseWriter(w, r.ProtoMajor)

        defer func() {
            route := chi.RouteContext(r.Context()).RoutePattern()
            if route == "" {
                route = "unknown"
            }

            httpRequestsTotal.WithLabelValues(
                r.Method,
                route,
                strconv.Itoa(ww.Status()),
            ).Inc()

            httpRequestDuration.WithLabelValues(
                r.Method,
                route,
            ).Observe(time.Since(start).Seconds())
        }()

        next.ServeHTTP(ww, r)
    })
}
```

---

## Database Instrumentation

### database/sql with otelsql

```go
import (
    "database/sql"
    "github.com/XSAM/otelsql"
    semconv "go.opentelemetry.io/otel/semconv/v1.21.0"
)

func initDB() (*sql.DB, error) {
    db, err := otelsql.Open("postgres", os.Getenv("DATABASE_URL"),
        otelsql.WithAttributes(
            semconv.DBSystemPostgreSQL,
        ),
        otelsql.WithDBName("mydb"),
    )
    if err != nil {
        return nil, err
    }

    // Register stats for metrics
    otelsql.RegisterDBStatsMetrics(db, otelsql.WithAttributes(
        semconv.DBSystemPostgreSQL,
    ))

    return db, nil
}
```

### Connection Pool Metrics

```go
var (
    dbConnectionsActive = promauto.NewGaugeVec(
        prometheus.GaugeOpts{
            Name: "db_connections_active",
            Help: "Number of active database connections",
        },
        []string{"db"},
    )

    dbConnectionsIdle = promauto.NewGaugeVec(
        prometheus.GaugeOpts{
            Name: "db_connections_idle",
            Help: "Number of idle database connections",
        },
        []string{"db"},
    )

    dbQueryDuration = promauto.NewHistogramVec(
        prometheus.HistogramOpts{
            Name:    "db_query_duration_seconds",
            Help:    "Database query duration",
            Buckets: []float64{.001, .005, .01, .025, .05, .1, .25, .5, 1, 2.5},
        },
        []string{"db", "operation"},
    )
)

func collectDBMetrics(db *sql.DB, dbName string) {
    go func() {
        ticker := time.NewTicker(15 * time.Second)
        for range ticker.C {
            stats := db.Stats()
            dbConnectionsActive.WithLabelValues(dbName).Set(float64(stats.InUse))
            dbConnectionsIdle.WithLabelValues(dbName).Set(float64(stats.Idle))
        }
    }()
}
```

---

## Structured Logging

### Using slog with trace context

```go
import (
    "log/slog"
    "go.opentelemetry.io/otel/trace"
)

// TraceHandler wraps slog to add trace context
type TraceHandler struct {
    slog.Handler
}

func (h *TraceHandler) Handle(ctx context.Context, r slog.Record) error {
    span := trace.SpanFromContext(ctx)
    if span.SpanContext().IsValid() {
        r.AddAttrs(
            slog.String("trace_id", span.SpanContext().TraceID().String()),
            slog.String("span_id", span.SpanContext().SpanID().String()),
        )
    }
    return h.Handler.Handle(ctx, r)
}

func initLogger() *slog.Logger {
    handler := slog.NewJSONHandler(os.Stdout, &slog.HandlerOptions{
        Level: slog.LevelInfo,
    })
    return slog.New(&TraceHandler{Handler: handler})
}

// Usage
func handleRequest(ctx context.Context) {
    logger := slog.Default()
    logger.InfoContext(ctx, "Processing request",
        "user_id", "123",
        "action", "checkout",
    )
}
```

---

## Error Handling

```go
import (
    "go.opentelemetry.io/otel/codes"
    "go.opentelemetry.io/otel/trace"
)

type AppError struct {
    Type      string
    Message   string
    Code      string
    Cause     error
    Retryable bool
}

func (e *AppError) Error() string {
    return e.Message
}

func captureError(ctx context.Context, err error, job, step string) {
    span := trace.SpanFromContext(ctx)

    var appErr *AppError
    if errors.As(err, &appErr) {
        span.RecordError(err, trace.WithAttributes(
            attribute.String("error.type", appErr.Type),
            attribute.String("error.code", appErr.Code),
            attribute.String("job.name", job),
            attribute.String("job.step", step),
            attribute.Bool("error.retryable", appErr.Retryable),
        ))
        span.SetStatus(codes.Error, appErr.Message)
    } else {
        span.RecordError(err)
        span.SetStatus(codes.Error, err.Error())
    }

    slog.ErrorContext(ctx, "Operation failed",
        "error", err,
        "job", job,
        "step", step,
    )

    errorsTotal.WithLabelValues(errorType(err), job, step).Inc()
}
```

---

## Health Checks

```go
import (
    "encoding/json"
    "net/http"
    "sync/atomic"
)

var startupComplete atomic.Bool

func registerHealthEndpoints(r chi.Router) {
    r.Get("/health/live", livenessHandler)
    r.Get("/health/ready", readinessHandler)
    r.Get("/health/startup", startupHandler)
}

func livenessHandler(w http.ResponseWriter, r *http.Request) {
    w.WriteHeader(http.StatusOK)
    json.NewEncoder(w).Encode(map[string]string{"status": "ok"})
}

func readinessHandler(w http.ResponseWriter, r *http.Request) {
    ctx, cancel := context.WithTimeout(r.Context(), 2*time.Second)
    defer cancel()

    checks := map[string]error{
        "database": db.PingContext(ctx),
        "cache":    redis.Ping(ctx).Err(),
    }

    allHealthy := true
    results := make(map[string]string)
    for name, err := range checks {
        if err != nil {
            allHealthy = false
            results[name] = "unhealthy: " + err.Error()
        } else {
            results[name] = "healthy"
        }
    }

    status := http.StatusOK
    if !allHealthy {
        status = http.StatusServiceUnavailable
    }

    w.WriteHeader(status)
    json.NewEncoder(w).Encode(map[string]interface{}{
        "status":       boolToStatus(allHealthy),
        "dependencies": results,
    })
}

func startupHandler(w http.ResponseWriter, r *http.Request) {
    if !startupComplete.Load() {
        w.WriteHeader(http.StatusServiceUnavailable)
        json.NewEncoder(w).Encode(map[string]string{"status": "starting"})
        return
    }
    w.WriteHeader(http.StatusOK)
    json.NewEncoder(w).Encode(map[string]string{"status": "ok"})
}
```

---

## Anti-Patterns to Avoid

### 1. High Cardinality Labels
```go
// BAD: User ID as label
httpRequestsTotal.WithLabelValues(method, route, status, userID).Inc()

// GOOD: Use attributes on spans, not metric labels
span.SetAttributes(attribute.String("user.id", userID))
httpRequestsTotal.WithLabelValues(method, route, status).Inc()
```

### 2. Blocking Metrics Export
```go
// BAD: Synchronous push
prometheus.DefaultGatherer.Gather() // In request path

// GOOD: Async scrape endpoint
http.Handle("/metrics", promhttp.Handler())
```

### 3. Missing Trace Context
```go
// BAD: No context propagation
client.Do(req)

// GOOD: Inject context
otel.GetTextMapPropagator().Inject(ctx, propagation.HeaderCarrier(req.Header))
client.Do(req)
```

### 4. String Formatting in Hot Paths
```go
// BAD: String allocation
slog.Info(fmt.Sprintf("Processing order %s", orderID))

// GOOD: Structured logging
slog.Info("Processing order", "order_id", orderID)
```

---

## Full Example

See `templates/go/middleware.go` for a complete middleware implementation.

## Related

- `../vendors/datadog/go.md` - Datadog-specific setup
- `../vendors/grafana/go.md` - Prometheus/Grafana setup
- `../../patterns/circuit-breaker.md` - Resilience patterns
