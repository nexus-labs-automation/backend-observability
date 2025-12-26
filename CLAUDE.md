# Backend Observability Plugin Instructions

This plugin provides comprehensive backend observability guidance. Follow these instructions when helping users instrument their services.

## Core Philosophy

**Observability enables understanding system behavior from external outputs.** The three pillars are:

1. **Metrics** - Aggregated measurements over time (RED: Rate, Errors, Duration)
2. **Traces** - Request flows across services (distributed tracing)
3. **Logs** - Discrete events with context (structured logging)

## When to Use This Plugin

Activate this plugin when users ask about:
- Monitoring, metrics, or dashboards
- Tracing, spans, or distributed tracing
- Logging, log aggregation, or structured logs
- Alerting, SLOs, or error budgets
- Health checks or readiness probes
- Performance debugging or latency issues

## Methodology Selection

### Use RED Method For:
- HTTP/gRPC services
- API endpoints
- Request-driven workloads

### Use USE Method For:
- Database connection pools
- Cache memory utilization
- Queue depth/saturation
- Thread pools
- System resources

### Use Four Golden Signals For:
- Comprehensive service health
- SRE-style monitoring
- When both RED and USE apply

## Implementation Workflow

### 1. Discovery Phase

First, understand the existing setup:
```
1. What language/framework? (Go, Python, Node.js, Java, Rust, .NET)
2. What observability vendor? (Datadog, Grafana, New Relic, etc.)
3. Existing instrumentation? (OTel, vendor SDK, custom)
4. Key user journeys? (checkout, login, search)
```

### 2. Planning Phase

Use JTBD framework to prioritize:
- **Critical Jobs**: Payment, authentication, core workflows (100% tracing)
- **Important Jobs**: User-facing features (50% tracing)
- **Supporting Jobs**: Analytics, background tasks (10% tracing)

### 3. Implementation Order

1. **Request tracing** - Context propagation first
2. **RED metrics** - Rate, errors, duration for endpoints
3. **Database observability** - Query timing, pool stats
4. **Error handling** - Classification and context
5. **Health checks** - Liveness and readiness
6. **SLO alerting** - Burn rate alerts last

## Key Patterns

### Context Propagation

ALWAYS propagate trace context:
```
Incoming Request → Extract Context → Create Child Span → Inject into Outgoing Calls
```

### Semantic Conventions

Use OpenTelemetry semantic conventions:
- `http.method`, `http.route`, `http.status_code`
- `db.system`, `db.name`, `db.operation`
- `messaging.system`, `messaging.destination`

### Cardinality Management

**NEVER** use high-cardinality values as metric labels:
- User IDs → Use trace attributes instead
- Request IDs → Use trace attributes instead
- Full URLs → Use route patterns instead
- Timestamps → Use histogram buckets instead

### Error Classification

Distinguish error types:
- **Retryable**: Network timeouts, 503s, deadlocks
- **Non-retryable**: 400 Bad Request, validation failures
- **Expected**: 404 Not Found (often not an error)

## Anti-Patterns to Avoid

### 1. Log and Throw
```
// BAD
log.Error(err)
return err  // Error logged twice at different levels
```

### 2. Swallowed Errors
```
// BAD
if err != nil {
    return nil  // Error disappears silently
}
```

### 3. Missing Trace Context
```
// BAD
go processAsync(data)  // Loses trace context

// GOOD
go processAsync(ctx, data)  // Propagates context
```

### 4. Unbounded Labels
```
// BAD
metric.WithLabelValues(userID).Inc()  // High cardinality

// GOOD
span.SetAttributes(attribute.String("user.id", userID))
```

## Platform-Specific Guidance

### Go
- Use `slog` for structured logging
- Use OpenTelemetry SDK for tracing
- Use Prometheus client for metrics
- Middleware pattern for HTTP instrumentation

### Python
- Use `structlog` for structured logging
- Use OpenTelemetry SDK for tracing
- Use FastAPI middleware for automatic instrumentation
- Use prometheus_client for metrics

### Node.js
- Use `pino` for structured logging
- Use OpenTelemetry SDK for tracing
- Use Express middleware for instrumentation
- Use prom-client for metrics

### Java/Kotlin
- Use SLF4J + Logback for logging
- Use Micrometer for metrics
- Use Spring Boot Actuator for health checks
- Use OpenTelemetry or Micrometer tracing

### Rust
- Use `tracing` crate for logs and spans
- Use `metrics` crate for metrics
- Use Tower middleware for HTTP
- Use SQLx instrumentation for database

### .NET
- Use Serilog for structured logging
- Use System.Diagnostics.Metrics
- Use ASP.NET Core middleware
- Use EF Core interceptors for database

## Vendor Considerations

### OpenTelemetry (Recommended)
- Vendor-neutral, standard API
- Works with all major backends
- Use Collector for production

### Datadog
- Strong APM integration
- Automatic instrumentation available
- Custom metrics via DogStatsD

### Grafana Stack
- Prometheus for metrics
- Loki for logs
- Tempo for traces
- Mimir for long-term metrics

### AWS CloudWatch
- X-Ray for tracing
- EMF for custom metrics
- Logs Insights for querying

## Reference Files

When implementing observability, reference:

- `references/methodology/` - When to use RED vs USE vs 4GS
- `references/platforms/{language}/` - Language-specific patterns
- `references/vendors/{vendor}/` - Vendor integration guides
- `references/patterns/` - Resilience patterns
- `references/templates/{language}/` - Copy-paste code templates

## Quality Checklist

Before considering instrumentation complete:

- [ ] Trace context propagates across all service boundaries
- [ ] RED metrics on all HTTP/gRPC endpoints
- [ ] Database queries have timing and pool metrics
- [ ] Errors are recorded with classification and context
- [ ] Health checks distinguish liveness from readiness
- [ ] Logs are structured with trace_id correlation
- [ ] No high-cardinality metric labels
- [ ] Sampling strategy defined for traces
- [ ] SLOs defined with burn-rate alerts
- [ ] Dashboard shows golden signals
