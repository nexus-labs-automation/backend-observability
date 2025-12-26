# Backend Observability Anti-Patterns

Common mistakes that degrade observability quality, increase costs, or create operational issues.

## High Cardinality Anti-Patterns

### 1. User IDs in Metric Labels

**Problem**: Creates one time series per user, exploding storage costs and query times.

```go
// BAD
requestCounter.WithLabelValues(userID, endpoint).Inc()

// GOOD - Use trace attributes instead
span.SetAttributes(attribute.String("user.id", userID))
requestCounter.WithLabelValues(endpoint).Inc()
```

**Impact**: 1M users × 100 endpoints = 100M time series

### 2. Full URLs as Labels

**Problem**: Query parameters and IDs create unbounded cardinality.

```python
# BAD
histogram.labels(path=request.url).observe(duration)
# Creates: /api/users/123, /api/users/456, /api/users/789...

# GOOD - Use route patterns
histogram.labels(route="/api/users/{id}").observe(duration)
```

### 3. Request IDs in Metrics

**Problem**: Every request creates a new time series.

```typescript
// BAD
counter.labels({ request_id: req.id }).inc();

// GOOD - Request IDs belong in traces/logs
span.setAttribute('request.id', req.id);
counter.labels({ endpoint: req.route }).inc();
```

### 4. Timestamps as Labels

**Problem**: Creates new time series every second/minute.

```java
// BAD
gauge.labels(LocalDateTime.now().toString()).set(value);

// GOOD - Time is already the X-axis in time series
gauge.set(value);
```

### 5. Error Messages as Labels

**Problem**: Stack traces and dynamic messages create infinite cardinality.

```go
// BAD
errorCounter.WithLabelValues(err.Error()).Inc()

// GOOD - Classify errors
errorCounter.WithLabelValues(classifyError(err)).Inc()
span.RecordError(err) // Full error in trace
```

## Context Propagation Anti-Patterns

### 6. Breaking Trace Context

**Problem**: Losing trace context breaks distributed tracing correlation.

```python
# BAD - Context lost in background task
executor.submit(process_item, item)

# GOOD - Propagate context
ctx = context.get_current()
executor.submit(process_item, ctx, item)
```

### 7. Missing Outbound Propagation

**Problem**: Downstream services can't correlate requests.

```javascript
// BAD
await fetch(url);

// GOOD
const headers = {};
propagation.inject(context.active(), headers);
await fetch(url, { headers });
```

### 8. Not Extracting Incoming Context

**Problem**: Trace starts fresh instead of continuing parent.

```go
// BAD
ctx, span := tracer.Start(context.Background(), "handler")

// GOOD
ctx := propagator.Extract(r.Context(), propagation.HeaderCarrier(r.Header))
ctx, span := tracer.Start(ctx, "handler")
```

## Error Handling Anti-Patterns

### 9. Log and Throw

**Problem**: Same error logged multiple times at different layers.

```java
// BAD
try {
    doSomething();
} catch (Exception e) {
    logger.error("Error in doSomething", e);
    throw e; // Will be logged again by caller
}

// GOOD - Log OR throw, not both
try {
    doSomething();
} catch (Exception e) {
    throw new ServiceException("Operation failed", e);
}
// Let top-level handler log once
```

### 10. Swallowed Errors

**Problem**: Errors disappear silently, making debugging impossible.

```python
# BAD
try:
    result = risky_operation()
except Exception:
    pass  # Silent failure

# GOOD
try:
    result = risky_operation()
except Exception as e:
    logger.warning("Operation failed, using fallback", error=str(e))
    span.record_exception(e)
    result = fallback_value
```

### 11. Missing Error Context

**Problem**: Error logged without enough context to debug.

```go
// BAD
log.Error("failed")

// GOOD
log.Error("failed to process order",
    "order_id", orderID,
    "user_id", userID,
    "error", err,
    "trace_id", span.SpanContext().TraceID().String(),
)
```

### 12. Treating Expected Failures as Errors

**Problem**: 404s and validation failures inflate error metrics.

```typescript
// BAD - 404 counted as error
if (!user) {
    span.setStatus({ code: SpanStatusCode.ERROR });
    errorCounter.inc();
    return res.status(404).json({ error: 'Not found' });
}

// GOOD - Expected case, not an error
if (!user) {
    span.setAttribute('user.found', false);
    return res.status(404).json({ error: 'Not found' });
}
```

## Span Anti-Patterns

### 13. One Span Per Item in Loop

**Problem**: Processing 10K items creates 10K spans, exploding trace size.

```python
# BAD
for item in items:
    with tracer.start_span("process.item") as span:
        process(item)

# GOOD - One span for batch
with tracer.start_span("process.batch") as span:
    span.set_attribute("items.count", len(items))
    for item in items:
        process(item)
```

### 14. IDs in Span Names

**Problem**: High cardinality span names break aggregation.

```go
// BAD
span := tracer.Start(ctx, "GET /users/"+userID)

// GOOD
span := tracer.Start(ctx, "GET /users/{id}")
span.SetAttributes(attribute.String("user.id", userID))
```

### 15. Missing Span Kind

**Problem**: Trace visualization doesn't show client/server relationship.

```java
// BAD
Span span = tracer.spanBuilder("call-service").startSpan();

// GOOD
Span span = tracer.spanBuilder("call-service")
    .setSpanKind(SpanKind.CLIENT)
    .startSpan();
```

## Logging Anti-Patterns

### 16. Unstructured Logs

**Problem**: Can't query, filter, or aggregate effectively.

```python
# BAD
logger.info(f"User {user_id} logged in from {ip}")

# GOOD
logger.info("User logged in",
    user_id=user_id,
    ip_address=ip,
    event="user.login"
)
```

### 17. Logging Sensitive Data

**Problem**: PII/secrets in logs create compliance and security issues.

```javascript
// BAD
logger.info('User authenticated', { password, creditCard, ssn });

// GOOD
logger.info('User authenticated', {
    userId: user.id,
    // Sensitive data redacted
});
```

### 18. Missing Trace Correlation

**Problem**: Can't jump from log to trace.

```go
// BAD
slog.Info("Processing request", "path", r.URL.Path)

// GOOD
span := trace.SpanFromContext(ctx)
slog.InfoContext(ctx, "Processing request",
    "path", r.URL.Path,
    "trace_id", span.SpanContext().TraceID().String(),
    "span_id", span.SpanContext().SpanID().String(),
)
```

## Health Check Anti-Patterns

### 19. Liveness Checks External Dependencies

**Problem**: Database outage causes pod restarts, making things worse.

```go
// BAD - Liveness check
func livenessHandler(w http.ResponseWriter, r *http.Request) {
    if err := db.Ping(); err != nil {  // Don't do this!
        w.WriteHeader(503)
        return
    }
    w.WriteHeader(200)
}

// GOOD - Liveness checks process health only
func livenessHandler(w http.ResponseWriter, r *http.Request) {
    w.WriteHeader(200) // Process is alive
}

// Readiness checks dependencies
func readinessHandler(w http.ResponseWriter, r *http.Request) {
    if err := db.Ping(); err != nil {
        w.WriteHeader(503)
        return
    }
    w.WriteHeader(200)
}
```

### 20. Health Checks Without Timeouts

**Problem**: Slow dependency hangs health check, cascading failures.

```python
# BAD
def health_check():
    db.execute("SELECT 1")  # Could hang forever
    return {"status": "healthy"}

# GOOD
async def health_check():
    try:
        await asyncio.wait_for(
            db.execute("SELECT 1"),
            timeout=5.0
        )
        return {"status": "healthy"}
    except asyncio.TimeoutError:
        return {"status": "unhealthy", "reason": "db_timeout"}
```

## Alerting Anti-Patterns

### 21. Alert on Single Failure

**Problem**: Transient failures trigger pages, causing alert fatigue.

```yaml
# BAD
alert: ErrorOccurred
expr: errors_total > 0

# GOOD - Alert on sustained error rate
alert: HighErrorRate
expr: |
  sum(rate(errors_total[5m]))
  / sum(rate(requests_total[5m])) > 0.01
for: 5m
```

### 22. No Error Budget Awareness

**Problem**: Alerting on symptoms, not SLO impact.

```yaml
# BAD - Raw metric threshold
alert: HighLatency
expr: histogram_quantile(0.99, request_duration) > 1

# GOOD - Burn rate alerting
alert: SLOBurnRateHigh
expr: |
  (
    sum(rate(request_duration_bucket{le="0.5"}[1h]))
    / sum(rate(request_duration_count[1h]))
  ) < 0.99 * 14.4
for: 5m
```

## Sampling Anti-Patterns

### 23. No Head-Based Sampling

**Problem**: 100% trace collection costs explode at scale.

```go
// BAD - Sample everything
sampler := sdktrace.AlwaysSample()

// GOOD - Sample by importance
sampler := sdktrace.ParentBased(
    sdktrace.TraceIDRatioBased(0.1), // 10% baseline
)
```

### 24. Sampling Errors

**Problem**: Missing error traces when you need them most.

```yaml
# BAD - Same sample rate for everything
processors:
  probabilistic_sampler:
    sampling_percentage: 10

# GOOD - Keep all errors
processors:
  tail_sampling:
    policies:
      - name: errors
        type: status_code
        status_code: {status_codes: [ERROR]}
      - name: baseline
        type: probabilistic
        probabilistic: {sampling_percentage: 10}
```

## Summary Table

| Category | Anti-Pattern | Impact | Fix |
|----------|-------------|--------|-----|
| Cardinality | User IDs in labels | Cost explosion | Use trace attributes |
| Cardinality | Full URLs as labels | Unbounded series | Use route patterns |
| Context | Breaking trace context | Lost correlation | Propagate context |
| Context | Missing propagation | Incomplete traces | Inject/extract headers |
| Errors | Log and throw | Duplicate logs | Log OR throw |
| Errors | Swallowed errors | Silent failures | Log + record exception |
| Spans | Span per loop item | Trace explosion | Batch spans |
| Spans | IDs in span names | Broken aggregation | Use attributes |
| Logging | Unstructured logs | Can't query | Use structured logging |
| Logging | Missing trace ID | No correlation | Include trace_id |
| Health | Liveness checks deps | Cascade restarts | Separate liveness/readiness |
| Alerting | Alert on single error | Alert fatigue | Use error rates |

## Related

- `../methodology/red-methodology.md` - Proper metrics design
- `../methodology/sli-slo-framework.md` - Burn-rate alerting
- `../patterns/distributed-tracing.md` - Context propagation
