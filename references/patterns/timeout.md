# Timeout Pattern

Set appropriate timeouts to prevent resource exhaustion and improve failure detection.

## Timeout Types

| Type | Purpose | Example |
|------|---------|---------|
| **Connection timeout** | Time to establish connection | 1-5s |
| **Read/Write timeout** | Time for data transfer | 5-30s |
| **Request timeout** | Total request lifecycle | 10-60s |
| **Idle timeout** | Time before closing idle connection | 60-300s |

## Observability

### Metrics

```go
var (
    timeoutTotal = prometheus.NewCounterVec(
        prometheus.CounterOpts{
            Name: "request_timeout_total",
            Help: "Total request timeouts",
        },
        []string{"operation", "timeout_type"},
    )

    requestDuration = prometheus.NewHistogramVec(
        prometheus.HistogramOpts{
            Name:    "request_duration_seconds",
            Help:    "Request duration",
            Buckets: []float64{0.01, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10, 30},
        },
        []string{"operation", "result"},
    )
)
```

### Span Events

```go
span.AddEvent("timeout", trace.WithAttributes(
    attribute.String("timeout_type", "request"),
    attribute.Float64("timeout_value_s", timeout.Seconds()),
    attribute.Float64("elapsed_s", elapsed.Seconds()),
))
```

## Implementation

### Go - HTTP Client

```go
func newHTTPClient() *http.Client {
    return &http.Client{
        Timeout: 30 * time.Second, // Total request timeout
        Transport: &http.Transport{
            DialContext: (&net.Dialer{
                Timeout:   5 * time.Second, // Connection timeout
                KeepAlive: 30 * time.Second,
            }).DialContext,
            TLSHandshakeTimeout:   5 * time.Second,
            ResponseHeaderTimeout: 10 * time.Second,
            IdleConnTimeout:       90 * time.Second,
            MaxIdleConns:          100,
            MaxIdleConnsPerHost:   10,
        },
    }
}
```

### Go - Context Timeout

```go
func callWithTimeout(ctx context.Context, operation string) error {
    ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
    defer cancel()

    span, ctx := tracer.Start(ctx, operation)
    defer span.End()

    start := time.Now()

    err := doOperation(ctx)

    duration := time.Since(start)

    if err != nil {
        if errors.Is(err, context.DeadlineExceeded) {
            timeoutTotal.WithLabelValues(operation, "context").Inc()
            requestDuration.WithLabelValues(operation, "timeout").Observe(duration.Seconds())
            span.AddEvent("timeout", trace.WithAttributes(
                attribute.Float64("elapsed_s", duration.Seconds()),
            ))
            span.SetStatus(codes.Error, "timeout")
            return fmt.Errorf("operation timed out after %v: %w", duration, err)
        }
        requestDuration.WithLabelValues(operation, "error").Observe(duration.Seconds())
        return err
    }

    requestDuration.WithLabelValues(operation, "success").Observe(duration.Seconds())
    return nil
}
```

### Go - Database

```go
func newDBPool() (*sql.DB, error) {
    db, err := sql.Open("postgres", dsn)
    if err != nil {
        return nil, err
    }

    db.SetMaxOpenConns(25)
    db.SetMaxIdleConns(10)
    db.SetConnMaxLifetime(5 * time.Minute)
    db.SetConnMaxIdleTime(1 * time.Minute)

    return db, nil
}

func queryWithTimeout(ctx context.Context, query string, args ...any) (*sql.Rows, error) {
    ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
    defer cancel()

    return db.QueryContext(ctx, query, args...)
}
```

### Python - httpx

```python
import httpx

client = httpx.AsyncClient(
    timeout=httpx.Timeout(
        connect=5.0,      # Connection timeout
        read=10.0,        # Read timeout
        write=10.0,       # Write timeout
        pool=5.0,         # Pool timeout
    )
)

async def call_with_timeout(operation: str):
    try:
        response = await client.get(url, timeout=5.0)  # Override for this request
        return response.json()
    except httpx.TimeoutException as e:
        timeout_total.labels(operation=operation, timeout_type='request').inc()
        logger.error("Request timeout", operation=operation, error=str(e))
        raise
```

### Node.js - Axios

```typescript
import axios from 'axios';

const client = axios.create({
  timeout: 30000, // 30 seconds
  // For more granular control, use AbortController
});

async function callWithTimeout(operation: string): Promise<any> {
  const controller = new AbortController();
  const timeoutId = setTimeout(() => controller.abort(), 5000);

  try {
    const response = await client.get(url, {
      signal: controller.signal,
    });
    return response.data;
  } catch (error) {
    if (axios.isCancel(error)) {
      timeoutTotal.labels({ operation, timeout_type: 'request' }).inc();
      logger.error('Request timeout', { operation });
    }
    throw error;
  } finally {
    clearTimeout(timeoutId);
  }
}
```

### Java - OkHttp

```java
OkHttpClient client = new OkHttpClient.Builder()
    .connectTimeout(5, TimeUnit.SECONDS)
    .readTimeout(10, TimeUnit.SECONDS)
    .writeTimeout(10, TimeUnit.SECONDS)
    .callTimeout(30, TimeUnit.SECONDS)
    .build();
```

## Timeout Budget Pattern

Distribute timeout across operations in a request:

```go
func handleRequest(ctx context.Context) error {
    // Total budget: 10 seconds
    ctx, cancel := context.WithTimeout(ctx, 10*time.Second)
    defer cancel()

    // Database: 3 seconds
    dbCtx, dbCancel := context.WithTimeout(ctx, 3*time.Second)
    defer dbCancel()
    data, err := db.QueryContext(dbCtx, query)
    if err != nil {
        return err
    }

    // External API: 5 seconds
    apiCtx, apiCancel := context.WithTimeout(ctx, 5*time.Second)
    defer apiCancel()
    result, err := externalAPI.Call(apiCtx, data)
    if err != nil {
        return err
    }

    // Remaining time for response processing
    // Context will enforce overall budget
    return processResult(ctx, result)
}
```

## Dynamic Timeout (Adaptive)

```go
type AdaptiveTimeout struct {
    baseTimeout   time.Duration
    p99Latency    *RollingP99
    multiplier    float64
}

func (t *AdaptiveTimeout) Get() time.Duration {
    // Use 2x the p99 latency, but at least base timeout
    adaptive := time.Duration(float64(t.p99Latency.Get()) * t.multiplier)
    if adaptive < t.baseTimeout {
        return t.baseTimeout
    }
    if adaptive > t.baseTimeout*10 {
        return t.baseTimeout * 10 // Cap at 10x base
    }
    return adaptive
}
```

## Alerting

```yaml
groups:
- name: timeout_alerts
  rules:
  - alert: HighTimeoutRate
    expr: |
      sum(rate(request_timeout_total[5m])) by (operation)
      / sum(rate(request_duration_seconds_count[5m])) by (operation) > 0.05
    for: 5m
    labels:
      severity: warning
    annotations:
      summary: "High timeout rate for {{ $labels.operation }}"
      description: "{{ $value | humanizePercentage }} of requests are timing out"

  - alert: ApproachingTimeout
    expr: |
      histogram_quantile(0.99, rate(request_duration_seconds_bucket[5m]))
      > 0.8 * scalar(timeout_threshold_seconds)
    for: 10m
    labels:
      severity: warning
    annotations:
      summary: "p99 latency approaching timeout threshold"
```

## Best Practices

### 1. Set Timeouts at Every Layer
```go
// HTTP client
client.Timeout = 30 * time.Second

// Database
ctx, cancel := context.WithTimeout(ctx, 5*time.Second)

// Cache
ctx, cancel := context.WithTimeout(ctx, 100*time.Millisecond)
```

### 2. Use Context for Propagation
```go
// Don't do this - loses timeout
go processAsync(data)

// Do this - propagates timeout
go processAsync(ctx, data)
```

### 3. Set Timeout < Retry Budget
```go
// If you have 3 retries with 30s total:
// Each attempt should be < 10s
singleAttemptTimeout := totalBudget / maxRetries
```

### 4. Include Timeout in Logs
```go
slog.Error("Request timeout",
    "operation", operation,
    "timeout", timeout,
    "elapsed", elapsed,
    "remaining_budget", deadline.Sub(time.Now()),
)
```

### 5. Differentiate Timeout Types
Track connection vs read vs total timeouts separately.

## Dashboard

```
┌─────────────────────────────────────────────────────────────────┐
│                    TIMEOUT ANALYSIS                              │
├─────────────────────────────────────────────────────────────────┤
│  Timeout Rate: 0.3%                                              │
│                                                                  │
│  ┌───────────────────────────────────────────────────────────┐  │
│  │ Latency vs Timeout Threshold                              │  │
│  │                                                           │  │
│  │     ═══════════════════════════════════════ threshold     │  │
│  │         ╭╮    ╭─────╮                                     │  │
│  │    ╭────╯╰────╯     ╰─────────────────────── p99          │  │
│  │ ───╯                                         ─── p50      │  │
│  └───────────────────────────────────────────────────────────┘  │
│                                                                  │
│  By Timeout Type:                                                │
│  Connection: 12/hr │ Read: 45/hr │ Request: 23/hr               │
└─────────────────────────────────────────────────────────────────┘
```

## Related

- `circuit-breaker.md` - Trip circuit on repeated timeouts
- `retry-backoff.md` - Retry after timeout
- `bulkhead.md` - Prevent timeout storms
