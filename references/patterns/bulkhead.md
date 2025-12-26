# Bulkhead Pattern

Isolate failures by partitioning resources to prevent one component from affecting others.

## Concept

```
┌─────────────────────────────────────────────────────────────────┐
│                         Service                                  │
│  ┌──────────────┐  ┌──────────────┐  ┌──────────────┐          │
│  │  Bulkhead A  │  │  Bulkhead B  │  │  Bulkhead C  │          │
│  │  (Payment)   │  │  (Search)    │  │  (Analytics) │          │
│  │              │  │              │  │              │          │
│  │  ████████    │  │  ████████    │  │  █████       │          │
│  │  ████████    │  │  ██████      │  │  █           │          │
│  │  10 workers  │  │  20 workers  │  │  5 workers   │          │
│  └──────────────┘  └──────────────┘  └──────────────┘          │
│                                                                  │
│  If Payment is slow, Search and Analytics continue working      │
└─────────────────────────────────────────────────────────────────┘
```

## Types

### Thread Pool Bulkhead
Fixed pool of threads per dependency.

### Semaphore Bulkhead
Limits concurrent calls without dedicated threads.

### Connection Pool Bulkhead
Separate connection pools per downstream service.

## Observability

### Metrics

```go
var (
    bulkheadUtilization = prometheus.NewGaugeVec(
        prometheus.GaugeOpts{
            Name: "bulkhead_utilization",
            Help: "Current bulkhead utilization (0-1)",
        },
        []string{"bulkhead"},
    )

    bulkheadRejections = prometheus.NewCounterVec(
        prometheus.CounterOpts{
            Name: "bulkhead_rejections_total",
            Help: "Requests rejected due to bulkhead full",
        },
        []string{"bulkhead"},
    )

    bulkheadQueueSize = prometheus.NewGaugeVec(
        prometheus.GaugeOpts{
            Name: "bulkhead_queue_size",
            Help: "Current queue size",
        },
        []string{"bulkhead"},
    )

    bulkheadWaitTime = prometheus.NewHistogramVec(
        prometheus.HistogramOpts{
            Name:    "bulkhead_wait_seconds",
            Help:    "Time waiting for bulkhead slot",
            Buckets: []float64{0.001, 0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1},
        },
        []string{"bulkhead"},
    )
)
```

## Implementation

### Go - Semaphore Bulkhead

```go
type Bulkhead struct {
    name      string
    semaphore chan struct{}
    timeout   time.Duration
}

func NewBulkhead(name string, maxConcurrent int, timeout time.Duration) *Bulkhead {
    return &Bulkhead{
        name:      name,
        semaphore: make(chan struct{}, maxConcurrent),
        timeout:   timeout,
    }
}

func (b *Bulkhead) Execute(ctx context.Context, fn func() error) error {
    span, ctx := tracer.Start(ctx, "bulkhead."+b.name)
    defer span.End()

    start := time.Now()

    select {
    case b.semaphore <- struct{}{}:
        // Got a slot
        waitTime := time.Since(start)
        bulkheadWaitTime.WithLabelValues(b.name).Observe(waitTime.Seconds())
        span.SetAttributes(attribute.Float64("bulkhead.wait_s", waitTime.Seconds()))

        defer func() {
            <-b.semaphore
            b.updateMetrics()
        }()

        b.updateMetrics()
        return fn()

    case <-time.After(b.timeout):
        bulkheadRejections.WithLabelValues(b.name).Inc()
        span.SetAttributes(
            attribute.Bool("bulkhead.rejected", true),
            attribute.String("bulkhead.reason", "timeout"),
        )
        span.SetStatus(codes.Error, "bulkhead timeout")
        return fmt.Errorf("bulkhead %s: timeout waiting for slot", b.name)

    case <-ctx.Done():
        bulkheadRejections.WithLabelValues(b.name).Inc()
        span.SetAttributes(
            attribute.Bool("bulkhead.rejected", true),
            attribute.String("bulkhead.reason", "context_cancelled"),
        )
        return ctx.Err()
    }
}

func (b *Bulkhead) updateMetrics() {
    utilization := float64(len(b.semaphore)) / float64(cap(b.semaphore))
    bulkheadUtilization.WithLabelValues(b.name).Set(utilization)
}

// Usage
paymentBulkhead := NewBulkhead("payment", 10, 5*time.Second)

err := paymentBulkhead.Execute(ctx, func() error {
    return paymentClient.Charge(ctx, amount)
})
```

### Go - Worker Pool Bulkhead

```go
type WorkerPoolBulkhead struct {
    name    string
    jobs    chan func()
    workers int
}

func NewWorkerPoolBulkhead(name string, workers, queueSize int) *WorkerPoolBulkhead {
    b := &WorkerPoolBulkhead{
        name:    name,
        jobs:    make(chan func(), queueSize),
        workers: workers,
    }

    for i := 0; i < workers; i++ {
        go b.worker(i)
    }

    // Metrics collector
    go func() {
        ticker := time.NewTicker(1 * time.Second)
        for range ticker.C {
            bulkheadQueueSize.WithLabelValues(name).Set(float64(len(b.jobs)))
        }
    }()

    return b
}

func (b *WorkerPoolBulkhead) worker(id int) {
    for job := range b.jobs {
        job()
    }
}

func (b *WorkerPoolBulkhead) Submit(ctx context.Context, fn func()) error {
    select {
    case b.jobs <- fn:
        return nil
    case <-ctx.Done():
        return ctx.Err()
    default:
        bulkheadRejections.WithLabelValues(b.name).Inc()
        return fmt.Errorf("bulkhead %s: queue full", b.name)
    }
}
```

### Python - asyncio Semaphore

```python
import asyncio
from prometheus_client import Gauge, Counter, Histogram

class Bulkhead:
    def __init__(self, name: str, max_concurrent: int, timeout: float = 5.0):
        self.name = name
        self.semaphore = asyncio.Semaphore(max_concurrent)
        self.max_concurrent = max_concurrent
        self.timeout = timeout
        self._active = 0

    async def execute(self, fn):
        try:
            start = time.time()
            await asyncio.wait_for(
                self.semaphore.acquire(),
                timeout=self.timeout
            )
            wait_time = time.time() - start
            bulkhead_wait_time.labels(bulkhead=self.name).observe(wait_time)

            self._active += 1
            self._update_metrics()

            try:
                return await fn()
            finally:
                self._active -= 1
                self.semaphore.release()
                self._update_metrics()

        except asyncio.TimeoutError:
            bulkhead_rejections.labels(bulkhead=self.name).inc()
            raise BulkheadFullError(f"Bulkhead {self.name} timeout")

    def _update_metrics(self):
        utilization = self._active / self.max_concurrent
        bulkhead_utilization.labels(bulkhead=self.name).set(utilization)

# Usage
payment_bulkhead = Bulkhead("payment", max_concurrent=10)

result = await payment_bulkhead.execute(
    lambda: payment_client.charge(amount)
)
```

### Java - Resilience4j

```java
import io.github.resilience4j.bulkhead.*;
import io.micrometer.core.instrument.MeterRegistry;

@Configuration
public class BulkheadConfiguration {

    @Bean
    public BulkheadRegistry bulkheadRegistry(MeterRegistry meterRegistry) {
        BulkheadConfig config = BulkheadConfig.custom()
            .maxConcurrentCalls(10)
            .maxWaitDuration(Duration.ofSeconds(5))
            .build();

        BulkheadRegistry registry = BulkheadRegistry.of(config);

        TaggedBulkheadMetrics.ofBulkheadRegistry(registry)
            .bindTo(meterRegistry);

        return registry;
    }
}

@Service
public class PaymentService {
    private final Bulkhead bulkhead;

    public PaymentService(BulkheadRegistry registry) {
        this.bulkhead = registry.bulkhead("payment");
    }

    public PaymentResult charge(Amount amount) {
        return bulkhead.executeSupplier(() ->
            paymentClient.charge(amount)
        );
    }
}
```

## Connection Pool Bulkhead

```go
// Separate connection pools per dependency
type Dependencies struct {
    PaymentDB   *sql.DB  // 10 connections
    AnalyticsDB *sql.DB  // 5 connections
    CachePool   *redis.Pool // 20 connections
}

func initDependencies() *Dependencies {
    paymentDB, _ := sql.Open("postgres", paymentDSN)
    paymentDB.SetMaxOpenConns(10)

    analyticsDB, _ := sql.Open("postgres", analyticsDSN)
    analyticsDB.SetMaxOpenConns(5)

    return &Dependencies{
        PaymentDB:   paymentDB,
        AnalyticsDB: analyticsDB,
    }
}
```

## Alerting

```yaml
groups:
- name: bulkhead_alerts
  rules:
  - alert: BulkheadHighUtilization
    expr: bulkhead_utilization > 0.9
    for: 5m
    labels:
      severity: warning
    annotations:
      summary: "Bulkhead {{ $labels.bulkhead }} is at {{ $value | humanizePercentage }} utilization"

  - alert: BulkheadRejections
    expr: rate(bulkhead_rejections_total[5m]) > 1
    for: 5m
    labels:
      severity: warning
    annotations:
      summary: "Bulkhead {{ $labels.bulkhead }} is rejecting requests"
      description: "{{ $value }} rejections per second"
```

## Dashboard

```
┌─────────────────────────────────────────────────────────────────┐
│                    BULKHEAD STATUS                               │
├───────────────────┬───────────────────┬─────────────────────────┤
│   Payment (10)    │   Search (20)     │   Analytics (5)         │
│   ████████████    │   █████████████   │   ████████              │
│   90% utilized    │   65% utilized    │   80% utilized          │
│   0 rejected/m    │   0 rejected/m    │   12 rejected/m ⚠️      │
├───────────────────┴───────────────────┴─────────────────────────┤
│  UTILIZATION OVER TIME                                          │
│  ┌───────────────────────────────────────────────────────────┐  │
│  │ Payment ── Search ── Analytics ──                         │  │
│  │         ╭────────────╮                                    │  │
│  │    ╭────╯            ╰────────────────────                │  │
│  │ ───╯                                                      │  │
│  └───────────────────────────────────────────────────────────┘  │
├─────────────────────────────────────────────────────────────────┤
│  WAIT TIME (p99)                                                │
│  Payment: 45ms │ Search: 12ms │ Analytics: 890ms                │
└─────────────────────────────────────────────────────────────────┘
```

## Best Practices

### 1. Size Based on Dependency Characteristics
```go
// Fast service - more concurrent calls OK
searchBulkhead := NewBulkhead("search", 50)

// Slow service - fewer concurrent calls
paymentBulkhead := NewBulkhead("payment", 10)
```

### 2. Set Appropriate Timeouts
Don't wait forever for a slot.

### 3. Monitor Utilization Trends
High utilization indicates need for scaling or optimization.

### 4. Include in Health Checks
```go
func readinessHandler(w http.ResponseWriter, r *http.Request) {
    if bulkhead.Utilization() > 0.95 {
        checks["payment-bulkhead"] = "degraded: 95% utilized"
    }
}
```

### 5. Combine with Circuit Breaker
```go
// First check circuit breaker, then bulkhead
if circuitBreaker.IsOpen() {
    return ErrServiceUnavailable
}
return bulkhead.Execute(ctx, fn)
```

## Related

- `circuit-breaker.md` - Stop calls when dependency unhealthy
- `timeout.md` - Limit time waiting in bulkhead
- `rate-limiting.md` - Limit overall request rate
