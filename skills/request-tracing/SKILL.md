---
name: request-tracing
description: "Instrument HTTP/gRPC endpoints with distributed tracing and RED metrics"
triggers:
  - "trace HTTP requests"
  - "instrument endpoints"
  - "add tracing to API"
  - "distributed tracing"
  - "trace context propagation"
  - "request latency tracking"
  - "gRPC tracing"
  - "REST API metrics"
priority: 1
---

# Request Tracing

Instrument HTTP/gRPC endpoints with distributed tracing and RED metrics.

## Core Principle

Every request should have:
1. **A span** with method, route, status
2. **RED metrics** (Rate, Errors, Duration)
3. **Trace context** propagated to downstream services

## What to Capture

### HTTP Requests

| Attribute | Example | Required |
|-----------|---------|----------|
| `http.method` | GET, POST | Yes |
| `http.route` | /api/orders/:id | Yes (template, not actual path!) |
| `http.status_code` | 200, 404, 500 | Yes |
| `http.url` | /api/orders/123 | Optional |
| `http.request.body.size` | 1024 | Optional |
| `http.response.body.size` | 4096 | Optional |
| `user.tier` | premium, free | Recommended (not user_id!) |

### gRPC Requests

| Attribute | Example | Required |
|-----------|---------|----------|
| `rpc.system` | grpc | Yes |
| `rpc.service` | orders.OrderService | Yes |
| `rpc.method` | CreateOrder | Yes |
| `rpc.grpc.status_code` | 0, 2, 13 | Yes |

## Implementation Pattern

### HTTP Middleware Flow

```
Request arrives
  → Extract trace context from headers (W3C traceparent)
  → Start span with http.method, http.route
  → Start timer
  → Call handler
  → On response:
    - Set http.status_code
    - Record duration histogram
    - If 4xx/5xx: increment error counter
    - End span
  → Inject trace context into response (for debugging)
```

### Trace Context Propagation

**Incoming request:**
```
traceparent: 00-{trace_id}-{parent_span_id}-01
tracestate: dd=s:1
```

**Outgoing request:**
```
// Inject context before calling downstream service
propagator.inject(context, headers)
```

## RED Metrics

### Rate
```
http.requests.count{method="POST", route="/api/orders", status="201"}
```

### Errors
```
http.requests.errors{method="POST", route="/api/orders", error_type="validation"}
http.requests.errors{method="POST", route="/api/orders", error_type="internal"}
```

### Duration
```
http.request.duration{method="POST", route="/api/orders"}
  p50: 45ms
  p95: 120ms
  p99: 350ms
```

## Common Mistakes

### 1. Using actual path instead of route template
```
// BAD: High cardinality
route = "/api/orders/12345"  // Millions of unique values!

// GOOD: Route template
route = "/api/orders/:id"    // Bounded set
```

### 2. Missing trace context propagation
```go
// BAD: Trace breaks here
resp, _ := http.Get(url)

// GOOD: Context flows through
req, _ := http.NewRequestWithContext(ctx, "GET", url, nil)
propagator.Inject(ctx, propagation.HeaderCarrier(req.Header))
resp, _ := client.Do(req)
```

### 3. Not recording errors
```go
// BAD: Only happy path
requestCounter.Inc()

// GOOD: Track success AND failure
if err != nil {
    errorCounter.WithLabelValues(route, errorType(err)).Inc()
}
requestCounter.WithLabelValues(route, status).Inc()
```

## Platform Examples

### Go (chi + OTel)
```go
r.Use(otelchi.Middleware("api-server"))
r.Use(func(next http.Handler) http.Handler {
    return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
        start := time.Now()
        rec := &statusRecorder{ResponseWriter: w, statusCode: 200}

        next.ServeHTTP(rec, r)

        route := chi.RouteContext(r.Context()).RoutePattern()
        httpRequests.WithLabelValues(r.Method, route, strconv.Itoa(rec.statusCode)).Inc()
        httpDuration.WithLabelValues(r.Method, route).Observe(time.Since(start).Seconds())
    })
})
```

### Python (FastAPI + OTel)
```python
from opentelemetry.instrumentation.fastapi import FastAPIInstrumentor

FastAPIInstrumentor.instrument_app(app)

@app.middleware("http")
async def metrics_middleware(request: Request, call_next):
    start = time.time()
    response = await call_next(request)
    duration = time.time() - start

    http_requests.labels(
        method=request.method,
        route=request.url.path,
        status=response.status_code
    ).inc()
    http_duration.labels(
        method=request.method,
        route=request.url.path
    ).observe(duration)

    return response
```

### Node.js (Express + OTel)
```typescript
import { getNodeAutoInstrumentations } from '@opentelemetry/auto-instrumentations-node';

const sdk = new NodeSDK({
  instrumentations: [getNodeAutoInstrumentations()],
});

app.use((req, res, next) => {
  const start = Date.now();
  res.on('finish', () => {
    const duration = (Date.now() - start) / 1000;
    httpRequests.labels(req.method, req.route?.path || req.path, res.statusCode).inc();
    httpDuration.labels(req.method, req.route?.path || req.path).observe(duration);
  });
  next();
});
```

## Related Skills

- `skills/instrumentation-planning` - Overall strategy
- `skills/database-observability` - Database layer
- `skills/error-handling` - Error context

## Reference Files

- `references/methodology/red-methodology.md`
- `references/platforms/{platform}/http-server.md`
- `references/templates/{platform}/http-middleware.template.md`
