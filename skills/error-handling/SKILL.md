---
name: error-handling
description: "Capture errors with rich context for debugging and alerting"
triggers:
  - "error tracking"
  - "exception monitoring"
  - "error context"
  - "stack traces"
  - "structured errors"
  - "error handling best practices"
  - "error grouping"
  - "error alerting"
priority: 1
---

# Error Handling

Capture errors with rich context for debugging and alerting.

## Core Principle

An error without context is useless. Every error should answer:
1. **What** - Error type and message
2. **Where** - Service, endpoint, code location
3. **Who** - User tier, tenant (not PII!)
4. **When** - Timestamp, request ID
5. **Why** - What was the user trying to do?

## What to Capture

### Error Attributes

| Attribute | Example | Required |
|-----------|---------|----------|
| `error.type` | ValidationError, TimeoutError | Yes |
| `error.message` | "Invalid email format" | Yes |
| `exception.stacktrace` | Full stack trace | Yes |
| `http.route` | /api/orders | If HTTP context |
| `http.status_code` | 400, 500 | If HTTP context |
| `job.name` | "checkout", "signup" | Recommended |
| `job.step` | "payment", "validation" | Recommended |

### Error Classification

| Level | Status Code | Action | Example |
|-------|-------------|--------|---------|
| **Critical** | 500 | Page immediately | Database down, unhandled exception |
| **Error** | 500 | Alert, investigate | Business logic failure |
| **Warning** | 4xx | Track, batch review | Validation errors, auth failures |
| **Info** | - | Log only | Expected failures (rate limit) |

## Implementation Pattern

### Error Capturing

```
On error:
  → Get current span (if exists)
  → Record error on span
  → Add context attributes:
    - error.type
    - error.message
    - job.name (what was user doing?)
    - job.step (where in the flow?)
    - user.tier (not user_id!)
  → Log structured error
  → If critical: trigger alert
```

### Structured Error Type

```go
type AppError struct {
    Type       string            // "validation", "timeout", "internal"
    Message    string            // Human-readable message
    Code       string            // Error code for grouping
    Cause      error             // Original error
    Context    map[string]string // Additional context
    Retryable  bool              // Can this be retried?
}
```

## Platform Examples

### Go (OTel + slog)
```go
func captureError(ctx context.Context, err error, job string, step string) {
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
        "error.type", errorType(err),
        "error.message", err.Error(),
        "job.name", job,
        "job.step", step,
        "trace_id", span.SpanContext().TraceID().String(),
    )

    // Metrics
    errorCounter.WithLabelValues(errorType(err), job, step).Inc()
}
```

### Python (OTel + structlog)
```python
def capture_error(ctx: context.Context, error: Exception, job: str, step: str):
    span = trace.get_current_span()

    span.record_exception(error, attributes={
        "error.type": type(error).__name__,
        "job.name": job,
        "job.step": step,
        "error.retryable": getattr(error, "retryable", False),
    })
    span.set_status(Status(StatusCode.ERROR, str(error)))

    structlog.get_logger().error(
        "Operation failed",
        error_type=type(error).__name__,
        error_message=str(error),
        job_name=job,
        job_step=step,
        trace_id=span.get_span_context().trace_id,
    )

    error_counter.labels(
        error_type=type(error).__name__,
        job=job,
        step=step,
    ).inc()
```

### Node.js (OTel + Pino)
```typescript
function captureError(error: Error, job: string, step: string) {
  const span = trace.getActiveSpan();

  if (span) {
    span.recordException(error, {
      'error.type': error.name,
      'job.name': job,
      'job.step': step,
      'error.retryable': (error as any).retryable ?? false,
    });
    span.setStatus({ code: SpanStatusCode.ERROR, message: error.message });
  }

  logger.error({
    err: error,
    errorType: error.name,
    job,
    step,
    traceId: span?.spanContext().traceId,
  }, 'Operation failed');

  errorCounter.labels({ errorType: error.name, job, step }).inc();
}
```

## Error Fingerprinting

Good fingerprinting groups same root cause together:

```
GOOD: "PaymentError: Card declined" → 1 issue, 500 events
BAD:  500 separate issues for same error with different user IDs
```

### Fingerprint by:
- Error type + message (without dynamic data)
- Stack trace (top 3-5 frames)
- Endpoint where it occurred

### Strip from fingerprints:
- User IDs, request IDs
- Timestamps
- Dynamic URLs, tokens
- Random/incremented values

## JTBD Error Context

Same error has different severity based on user intent:

| Error | During Checkout | During Background Sync |
|-------|-----------------|------------------------|
| Network timeout | CRITICAL | INFO |
| Auth expired | CRITICAL | WARNING |
| Cache miss | WARNING | DEBUG |

```go
func severityForJob(err error, job string) string {
    if job == "checkout" || job == "payment" {
        return "critical"
    }
    if job == "background_sync" {
        return "info"
    }
    return "error"
}
```

## Common Mistakes

### 1. Swallowing errors
```go
// BAD: Error lost
result, err := doSomething()
if err != nil {
    return defaultValue
}

// GOOD: Log and continue
result, err := doSomething()
if err != nil {
    captureError(ctx, err, "feature", "step")
    return defaultValue
}
```

### 2. Missing context
```go
// BAD: No context
span.RecordError(err)

// GOOD: Rich context
span.RecordError(err, trace.WithAttributes(
    attribute.String("job.name", "checkout"),
    attribute.String("job.step", "payment"),
    attribute.Int("retry.count", retryCount),
))
```

### 3. PII in error messages
```go
// BAD: PII in error
return fmt.Errorf("user %s has invalid email %s", userId, email)

// GOOD: Structured attributes
span.SetAttributes(attribute.String("user.id", userId))
return fmt.Errorf("user has invalid email format")
```

### 4. No retry context
```go
// BAD: No retry info
if err != nil {
    captureError(ctx, err)
}

// GOOD: Include retry count
span.SetAttributes(
    attribute.Int("retry.count", attempt),
    attribute.Bool("retry.will_retry", attempt < maxRetries),
)
```

## Alerting

```yaml
# Alert on error rate spike
- alert: HighErrorRate
  expr: rate(errors_total[5m]) / rate(requests_total[5m]) > 0.05
  for: 2m

# Alert on critical errors
- alert: CriticalError
  expr: increase(errors_total{severity="critical"}[1m]) > 0

# Alert on new error type
- alert: NewErrorType
  expr: count by (error_type) (errors_total) unless count by (error_type) (errors_total offset 1d)
```

## Related Skills

- `skills/instrumentation-planning` - Overall strategy
- `skills/request-tracing` - HTTP context
- `skills/slo-alerting` - Error budgets

## Reference Files

- `references/methodology/jtbd-for-backend.md`
- `references/anti-patterns.md`
