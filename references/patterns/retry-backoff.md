# Retry with Backoff Pattern

Automatically retry failed operations with increasing delays to handle transient failures.

## Backoff Strategies

### Exponential Backoff

```
Attempt 1: 100ms
Attempt 2: 200ms
Attempt 3: 400ms
Attempt 4: 800ms
Attempt 5: 1600ms
```

### Exponential with Jitter (Recommended)

```
Attempt 1: 100ms + random(0, 50ms)
Attempt 2: 200ms + random(0, 100ms)
Attempt 3: 400ms + random(0, 200ms)
...
```

Jitter prevents thundering herd when many clients retry simultaneously.

## Observability

### Metrics

```go
var (
    retryAttempts = prometheus.NewCounterVec(
        prometheus.CounterOpts{
            Name: "retry_attempts_total",
            Help: "Total retry attempts",
        },
        []string{"operation", "attempt", "result"},
    )

    retryExhausted = prometheus.NewCounterVec(
        prometheus.CounterOpts{
            Name: "retry_exhausted_total",
            Help: "Times all retries were exhausted",
        },
        []string{"operation"},
    )

    operationDuration = prometheus.NewHistogramVec(
        prometheus.HistogramOpts{
            Name:    "operation_duration_seconds",
            Help:    "Total operation duration including retries",
            Buckets: []float64{0.1, 0.5, 1, 2, 5, 10, 30},
        },
        []string{"operation", "result"},
    )
)
```

### Span Attributes

```go
span.SetAttributes(
    attribute.Int("retry.attempt", attempt),
    attribute.Int("retry.max_attempts", maxAttempts),
    attribute.String("retry.last_error", lastErr.Error()),
    attribute.Float64("retry.total_duration_s", totalDuration.Seconds()),
)
```

## Implementation

### Go

```go
import (
    "math"
    "math/rand"
    "time"
)

type RetryConfig struct {
    MaxAttempts   int
    InitialDelay  time.Duration
    MaxDelay      time.Duration
    Multiplier    float64
    JitterFactor  float64
    RetryableFunc func(error) bool
}

func DefaultRetryConfig() RetryConfig {
    return RetryConfig{
        MaxAttempts:   5,
        InitialDelay:  100 * time.Millisecond,
        MaxDelay:      10 * time.Second,
        Multiplier:    2.0,
        JitterFactor:  0.5,
        RetryableFunc: IsRetryable,
    }
}

func WithRetry[T any](
    ctx context.Context,
    operation string,
    cfg RetryConfig,
    fn func(ctx context.Context) (T, error),
) (T, error) {
    span, ctx := tracer.Start(ctx, "retry."+operation)
    defer span.End()

    var lastErr error
    var zero T
    start := time.Now()

    for attempt := 1; attempt <= cfg.MaxAttempts; attempt++ {
        span.SetAttributes(attribute.Int("retry.attempt", attempt))

        result, err := fn(ctx)
        if err == nil {
            retryAttempts.WithLabelValues(operation, fmt.Sprintf("%d", attempt), "success").Inc()
            operationDuration.WithLabelValues(operation, "success").Observe(time.Since(start).Seconds())
            span.SetAttributes(
                attribute.Int("retry.total_attempts", attempt),
                attribute.String("retry.result", "success"),
            )
            return result, nil
        }

        lastErr = err
        retryAttempts.WithLabelValues(operation, fmt.Sprintf("%d", attempt), "failure").Inc()

        // Check if error is retryable
        if !cfg.RetryableFunc(err) {
            span.RecordError(err, trace.WithAttributes(
                attribute.Bool("retry.retryable", false),
            ))
            operationDuration.WithLabelValues(operation, "non_retryable").Observe(time.Since(start).Seconds())
            return zero, fmt.Errorf("non-retryable error: %w", err)
        }

        // Last attempt - don't wait
        if attempt == cfg.MaxAttempts {
            break
        }

        // Calculate delay with jitter
        delay := calculateDelay(attempt, cfg)
        span.AddEvent("retry_scheduled", trace.WithAttributes(
            attribute.Float64("delay_ms", float64(delay.Milliseconds())),
            attribute.String("error", err.Error()),
        ))

        slog.WarnContext(ctx, "Retrying operation",
            "operation", operation,
            "attempt", attempt,
            "delay", delay,
            "error", err,
        )

        select {
        case <-ctx.Done():
            return zero, ctx.Err()
        case <-time.After(delay):
        }
    }

    retryExhausted.WithLabelValues(operation).Inc()
    operationDuration.WithLabelValues(operation, "exhausted").Observe(time.Since(start).Seconds())
    span.SetAttributes(attribute.String("retry.result", "exhausted"))
    span.RecordError(lastErr)

    return zero, fmt.Errorf("all %d retries exhausted: %w", cfg.MaxAttempts, lastErr)
}

func calculateDelay(attempt int, cfg RetryConfig) time.Duration {
    // Exponential backoff
    delay := float64(cfg.InitialDelay) * math.Pow(cfg.Multiplier, float64(attempt-1))

    // Cap at max delay
    if delay > float64(cfg.MaxDelay) {
        delay = float64(cfg.MaxDelay)
    }

    // Add jitter
    jitter := delay * cfg.JitterFactor * rand.Float64()
    delay = delay + jitter

    return time.Duration(delay)
}

func IsRetryable(err error) bool {
    // Network errors
    var netErr net.Error
    if errors.As(err, &netErr) && netErr.Timeout() {
        return true
    }

    // HTTP status codes
    var httpErr *HTTPError
    if errors.As(err, &httpErr) {
        switch httpErr.StatusCode {
        case 429, 502, 503, 504:
            return true
        }
    }

    // Database errors (deadlock, connection reset)
    // Add your specific error types

    return false
}

// Usage
result, err := WithRetry(ctx, "payment.charge", DefaultRetryConfig(), func(ctx context.Context) (*Payment, error) {
    return paymentClient.Charge(ctx, amount)
})
```

### Python

```python
import random
import time
from functools import wraps
from prometheus_client import Counter, Histogram

retry_attempts = Counter(
    'retry_attempts_total',
    'Total retry attempts',
    ['operation', 'attempt', 'result']
)

def with_retry(
    operation: str,
    max_attempts: int = 5,
    initial_delay: float = 0.1,
    max_delay: float = 10.0,
    multiplier: float = 2.0,
    jitter_factor: float = 0.5,
    retryable: callable = None
):
    def decorator(fn):
        @wraps(fn)
        async def wrapper(*args, **kwargs):
            last_error = None

            for attempt in range(1, max_attempts + 1):
                try:
                    result = await fn(*args, **kwargs)
                    retry_attempts.labels(
                        operation=operation,
                        attempt=str(attempt),
                        result='success'
                    ).inc()
                    return result

                except Exception as e:
                    last_error = e
                    retry_attempts.labels(
                        operation=operation,
                        attempt=str(attempt),
                        result='failure'
                    ).inc()

                    if retryable and not retryable(e):
                        raise

                    if attempt == max_attempts:
                        break

                    delay = min(
                        initial_delay * (multiplier ** (attempt - 1)),
                        max_delay
                    )
                    jitter = delay * jitter_factor * random.random()
                    delay += jitter

                    logger.warning(
                        "Retrying operation",
                        operation=operation,
                        attempt=attempt,
                        delay=delay,
                        error=str(e)
                    )

                    await asyncio.sleep(delay)

            raise Exception(f"All {max_attempts} retries exhausted") from last_error

        return wrapper
    return decorator

# Usage
@with_retry(operation="payment.charge", max_attempts=3)
async def charge_payment(amount: float) -> Payment:
    return await payment_client.charge(amount)
```

### Node.js

```typescript
import { Counter, Histogram } from 'prom-client';

const retryAttempts = new Counter({
  name: 'retry_attempts_total',
  help: 'Total retry attempts',
  labelNames: ['operation', 'attempt', 'result'],
});

interface RetryConfig {
  maxAttempts: number;
  initialDelay: number;
  maxDelay: number;
  multiplier: number;
  jitterFactor: number;
  isRetryable?: (error: Error) => boolean;
}

const defaultConfig: RetryConfig = {
  maxAttempts: 5,
  initialDelay: 100,
  maxDelay: 10000,
  multiplier: 2,
  jitterFactor: 0.5,
};

async function withRetry<T>(
  operation: string,
  fn: () => Promise<T>,
  config: Partial<RetryConfig> = {}
): Promise<T> {
  const cfg = { ...defaultConfig, ...config };
  let lastError: Error | undefined;

  for (let attempt = 1; attempt <= cfg.maxAttempts; attempt++) {
    try {
      const result = await fn();
      retryAttempts.labels({ operation, attempt: String(attempt), result: 'success' }).inc();
      return result;
    } catch (error) {
      lastError = error as Error;
      retryAttempts.labels({ operation, attempt: String(attempt), result: 'failure' }).inc();

      if (cfg.isRetryable && !cfg.isRetryable(lastError)) {
        throw lastError;
      }

      if (attempt === cfg.maxAttempts) {
        break;
      }

      const delay = Math.min(
        cfg.initialDelay * Math.pow(cfg.multiplier, attempt - 1),
        cfg.maxDelay
      );
      const jitter = delay * cfg.jitterFactor * Math.random();

      logger.warn('Retrying operation', {
        operation,
        attempt,
        delay: delay + jitter,
        error: lastError.message,
      });

      await new Promise((resolve) => setTimeout(resolve, delay + jitter));
    }
  }

  throw new Error(`All ${cfg.maxAttempts} retries exhausted: ${lastError?.message}`);
}

// Usage
const result = await withRetry('payment.charge', () => paymentClient.charge(amount), {
  maxAttempts: 3,
  isRetryable: (error) => error.message.includes('timeout'),
});
```

## Alerting

```yaml
groups:
- name: retry_alerts
  rules:
  - alert: HighRetryRate
    expr: |
      sum(rate(retry_attempts_total{result="failure"}[5m])) by (operation)
      / sum(rate(retry_attempts_total[5m])) by (operation) > 0.3
    for: 5m
    labels:
      severity: warning
    annotations:
      summary: "High retry rate for {{ $labels.operation }}"
      description: "{{ $value | humanizePercentage }} of operations are retrying"

  - alert: RetryExhaustion
    expr: increase(retry_exhausted_total[5m]) > 10
    for: 5m
    labels:
      severity: critical
    annotations:
      summary: "Retries exhausted for {{ $labels.operation }}"
      description: "{{ $value }} operations exhausted all retries"
```

## Best Practices

### 1. Always Use Jitter
Prevents thundering herd after outages.

### 2. Cap Maximum Delay
Don't let delays grow indefinitely.

### 3. Make Retryability Explicit
Not all errors should be retried (e.g., 400 Bad Request).

### 4. Set Reasonable Limits
Too many retries can make things worse.

### 5. Include Context in Logs
Log attempt number, delay, and error for debugging.

### 6. Consider Idempotency
Ensure operations are safe to retry.

## Related

- `circuit-breaker.md` - Stop retrying when dependency is unhealthy
- `timeout.md` - Set timeouts before retrying
- `idempotency.md` - Make operations safe to retry
