# Circuit Breaker Pattern

Prevent cascading failures by failing fast when a dependency is unhealthy.

## Concept

```
┌─────────────────────────────────────────────────────────────────┐
│                    CIRCUIT BREAKER STATES                        │
│                                                                  │
│    CLOSED ──────────► OPEN ──────────► HALF-OPEN                │
│      │                  │                   │                    │
│      │ failures >       │ timeout           │ success:          │
│      │ threshold        │ expires           │ return to CLOSED  │
│      │                  │                   │                    │
│      └──────────────────┴───────────────────┘                   │
│                         │ failure:                               │
│                         │ return to OPEN                         │
└─────────────────────────────────────────────────────────────────┘
```

## States

| State | Behavior | Transitions |
|-------|----------|-------------|
| **CLOSED** | Requests flow through normally | → OPEN when failure threshold reached |
| **OPEN** | Requests fail immediately | → HALF-OPEN after timeout |
| **HALF-OPEN** | Limited requests allowed (probe) | → CLOSED on success, → OPEN on failure |

## Observability

### Metrics to Track

```go
var (
    circuitBreakerState = prometheus.NewGaugeVec(
        prometheus.GaugeOpts{
            Name: "circuit_breaker_state",
            Help: "Circuit breaker state (0=closed, 1=open, 2=half-open)",
        },
        []string{"service", "dependency"},
    )

    circuitBreakerTrips = prometheus.NewCounterVec(
        prometheus.CounterOpts{
            Name: "circuit_breaker_trips_total",
            Help: "Number of times circuit breaker tripped to open",
        },
        []string{"service", "dependency"},
    )

    circuitBreakerRequests = prometheus.NewCounterVec(
        prometheus.CounterOpts{
            Name: "circuit_breaker_requests_total",
            Help: "Requests through circuit breaker",
        },
        []string{"service", "dependency", "result"}, // result: success, failure, rejected
    )
)
```

### Dashboard

```
┌─────────────────────────────────────────────────────────────────┐
│              CIRCUIT BREAKER: payment-service                    │
├─────────────────────────────────────────────────────────────────┤
│  STATE: CLOSED ✓                                                │
│                                                                  │
│  ┌───────────────────────────────────────────────────────────┐  │
│  │ Trips Over Time                                           │  │
│  │    ╭╮                              ╭╮                     │  │
│  │ ───╯╰──────────────────────────────╯╰─────────────────    │  │
│  └───────────────────────────────────────────────────────────┘  │
│                                                                  │
│  Success Rate: 99.2%  │  Rejected: 0  │  Last Trip: 2h ago     │
└─────────────────────────────────────────────────────────────────┘
```

## Implementation

### Go (sony/gobreaker)

```go
import "github.com/sony/gobreaker"

func newCircuitBreaker(name string) *gobreaker.CircuitBreaker {
    settings := gobreaker.Settings{
        Name:        name,
        MaxRequests: 3,                // max requests in half-open
        Interval:    10 * time.Second, // interval to clear counts
        Timeout:     30 * time.Second, // time before half-open
        ReadyToTrip: func(counts gobreaker.Counts) bool {
            return counts.ConsecutiveFailures >= 5 ||
                   (counts.Requests >= 10 && counts.TotalFailures/counts.Requests >= 0.5)
        },
        OnStateChange: func(name string, from, to gobreaker.State) {
            stateValue := map[gobreaker.State]float64{
                gobreaker.StateClosed:   0,
                gobreaker.StateOpen:     1,
                gobreaker.StateHalfOpen: 2,
            }
            circuitBreakerState.WithLabelValues("my-service", name).Set(stateValue[to])

            if to == gobreaker.StateOpen {
                circuitBreakerTrips.WithLabelValues("my-service", name).Inc()
            }

            slog.Info("Circuit breaker state change",
                "name", name,
                "from", from.String(),
                "to", to.String(),
            )
        },
    }
    return gobreaker.NewCircuitBreaker(settings)
}

// Usage
cb := newCircuitBreaker("payment-service")

result, err := cb.Execute(func() (interface{}, error) {
    return paymentClient.Charge(ctx, amount)
})

if err != nil {
    if errors.Is(err, gobreaker.ErrOpenState) {
        circuitBreakerRequests.WithLabelValues("my-service", "payment-service", "rejected").Inc()
        return ErrServiceUnavailable
    }
    circuitBreakerRequests.WithLabelValues("my-service", "payment-service", "failure").Inc()
    return err
}
circuitBreakerRequests.WithLabelValues("my-service", "payment-service", "success").Inc()
```

### Python (pybreaker)

```python
import pybreaker
from prometheus_client import Gauge, Counter

circuit_breaker_state = Gauge(
    'circuit_breaker_state',
    'Circuit breaker state',
    ['service', 'dependency']
)

class MetricsListener(pybreaker.CircuitBreakerListener):
    def __init__(self, service, dependency):
        self.service = service
        self.dependency = dependency

    def state_change(self, cb, old_state, new_state):
        state_map = {'closed': 0, 'open': 1, 'half-open': 2}
        circuit_breaker_state.labels(
            service=self.service,
            dependency=self.dependency
        ).set(state_map.get(new_state.name, -1))

breaker = pybreaker.CircuitBreaker(
    fail_max=5,
    reset_timeout=30,
    listeners=[MetricsListener('my-service', 'payment-service')]
)

@breaker
def call_payment_service(amount):
    return payment_client.charge(amount)
```

### Node.js (opossum)

```typescript
import CircuitBreaker from 'opossum';
import { Gauge, Counter } from 'prom-client';

const circuitBreakerState = new Gauge({
  name: 'circuit_breaker_state',
  help: 'Circuit breaker state',
  labelNames: ['service', 'dependency'],
});

function createCircuitBreaker<T>(
  fn: (...args: any[]) => Promise<T>,
  name: string
): CircuitBreaker<any[], T> {
  const breaker = new CircuitBreaker(fn, {
    timeout: 3000,
    errorThresholdPercentage: 50,
    resetTimeout: 30000,
    volumeThreshold: 10,
  });

  breaker.on('open', () => {
    circuitBreakerState.labels({ service: 'my-service', dependency: name }).set(1);
  });

  breaker.on('halfOpen', () => {
    circuitBreakerState.labels({ service: 'my-service', dependency: name }).set(2);
  });

  breaker.on('close', () => {
    circuitBreakerState.labels({ service: 'my-service', dependency: name }).set(0);
  });

  return breaker;
}

const paymentBreaker = createCircuitBreaker(
  (amount: number) => paymentClient.charge(amount),
  'payment-service'
);

// Usage
try {
  const result = await paymentBreaker.fire(amount);
} catch (error) {
  if (error.message === 'Breaker is open') {
    // Handle circuit open
  }
}
```

### Java (resilience4j)

```java
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.MeterRegistry;

@Configuration
public class CircuitBreakerConfiguration {

    @Bean
    public CircuitBreakerRegistry circuitBreakerRegistry(MeterRegistry meterRegistry) {
        CircuitBreakerConfig config = CircuitBreakerConfig.custom()
            .failureRateThreshold(50)
            .waitDurationInOpenState(Duration.ofSeconds(30))
            .permittedNumberOfCallsInHalfOpenState(3)
            .slidingWindowSize(10)
            .build();

        CircuitBreakerRegistry registry = CircuitBreakerRegistry.of(config);

        // Register metrics
        TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(registry)
            .bindTo(meterRegistry);

        return registry;
    }
}

// Usage
@Service
public class PaymentService {
    private final CircuitBreaker circuitBreaker;

    public PaymentService(CircuitBreakerRegistry registry) {
        this.circuitBreaker = registry.circuitBreaker("payment-service");
    }

    public PaymentResult charge(Amount amount) {
        return circuitBreaker.executeSupplier(() ->
            paymentClient.charge(amount)
        );
    }
}
```

## Alerting

```yaml
groups:
- name: circuit_breaker_alerts
  rules:
  - alert: CircuitBreakerOpen
    expr: circuit_breaker_state == 1
    for: 1m
    labels:
      severity: warning
    annotations:
      summary: "Circuit breaker {{ $labels.dependency }} is open"
      description: "Service {{ $labels.service }} has circuit breaker open for {{ $labels.dependency }}"

  - alert: CircuitBreakerFlapping
    expr: increase(circuit_breaker_trips_total[5m]) > 3
    for: 5m
    labels:
      severity: warning
    annotations:
      summary: "Circuit breaker {{ $labels.dependency }} is flapping"
      description: "Circuit breaker tripped {{ $value }} times in 5 minutes"
```

## Best Practices

### 1. Set Appropriate Thresholds
```go
// Don't trip too easily
ReadyToTrip: func(counts gobreaker.Counts) bool {
    // Require minimum requests before calculating failure rate
    if counts.Requests < 10 {
        return counts.ConsecutiveFailures >= 5
    }
    return float64(counts.TotalFailures)/float64(counts.Requests) >= 0.5
}
```

### 2. Different Settings per Dependency
```go
criticalBreaker := newCircuitBreaker("payment", 3, 10*time.Second)
nonCriticalBreaker := newCircuitBreaker("analytics", 10, 60*time.Second)
```

### 3. Fallback Strategies
```go
result, err := cb.Execute(callDependency)
if errors.Is(err, gobreaker.ErrOpenState) {
    return cachedResult, nil  // Return cached data
    // OR
    return nil, ErrServiceDegraded  // Degrade gracefully
}
```

### 4. Include in Health Checks
```go
func readinessHandler(w http.ResponseWriter, r *http.Request) {
    checks["payment-circuit"] = circuitBreakerHealthy("payment")
}

func circuitBreakerHealthy(name string) string {
    if cb.State() == gobreaker.StateOpen {
        return "unhealthy: circuit open"
    }
    return "healthy"
}
```

## Related

- `retry-backoff.md` - Retry strategies
- `timeout.md` - Timeout patterns
- `bulkhead.md` - Bulkhead isolation
