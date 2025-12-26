# Go Observability Guide

Platform-specific instrumentation for Go backend services.

## Quick Start

```bash
go get go.opentelemetry.io/otel
go get go.opentelemetry.io/otel/sdk
go get github.com/prometheus/client_golang/prometheus
```

## Topics

| Guide | Purpose |
|-------|---------|
| [http.md](http.md) | HTTP middleware, chi/gin/echo instrumentation |
| [database.md](database.md) | Query tracing, connection pool metrics |
| [logging.md](logging.md) | Structured logging with slog, trace correlation |
| [health-checks.md](health-checks.md) | Liveness/readiness endpoints |

## Key Libraries

| Need | Library |
|------|---------|
| Tracing | `go.opentelemetry.io/otel` |
| Metrics | `github.com/prometheus/client_golang` |
| Logging | `log/slog` (stdlib) |
| HTTP instrumentation | `go.opentelemetry.io/contrib/instrumentation/net/http/otelhttp` |

## Anti-Patterns

See `references/anti-patterns.md` for Go-specific issues:
- High cardinality labels
- Blocking metrics export
- Missing trace context propagation
- String formatting in hot paths
