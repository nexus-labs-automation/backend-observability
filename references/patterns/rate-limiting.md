# Rate Limiting Pattern

Control request rates to protect services from overload and ensure fair resource allocation.

## Concept

```
┌─────────────────────────────────────────────────────────────────┐
│                      RATE LIMITER                                │
│                                                                  │
│  Incoming      ┌──────────────┐      Allowed                    │
│  Requests ────►│ Token Bucket │────► Requests ────► Service     │
│                │   or         │                                  │
│                │ Sliding Window│      Rejected                   │
│                └──────────────┘────► 429 Too Many Requests       │
│                                                                  │
└─────────────────────────────────────────────────────────────────┘
```

## Algorithms

### Token Bucket
Tokens added at fixed rate, requests consume tokens.

### Sliding Window
Count requests in a moving time window.

### Fixed Window
Count requests per fixed time period (can have boundary issues).

### Leaky Bucket
Requests queued and processed at fixed rate.

## Observability

### Metrics

```go
var (
    rateLimitRequests = prometheus.NewCounterVec(
        prometheus.CounterOpts{
            Name: "rate_limit_requests_total",
            Help: "Total requests processed by rate limiter",
        },
        []string{"key", "result"}, // result: allowed, rejected
    )

    rateLimitRemaining = prometheus.NewGaugeVec(
        prometheus.GaugeOpts{
            Name: "rate_limit_remaining",
            Help: "Remaining requests in current window",
        },
        []string{"key"},
    )

    rateLimitLatency = prometheus.NewHistogramVec(
        prometheus.HistogramOpts{
            Name:    "rate_limit_check_duration_seconds",
            Help:    "Time to check rate limit",
            Buckets: []float64{0.0001, 0.0005, 0.001, 0.005, 0.01},
        },
        []string{"key"},
    )
)
```

### Response Headers

```
X-RateLimit-Limit: 100
X-RateLimit-Remaining: 45
X-RateLimit-Reset: 1640000000
Retry-After: 30
```

## Implementation

### Go - Token Bucket

```go
import (
    "context"
    "sync"
    "time"

    "golang.org/x/time/rate"
)

type RateLimiter struct {
    limiters sync.Map
    limit    rate.Limit
    burst    int
}

func NewRateLimiter(requestsPerSecond float64, burst int) *RateLimiter {
    return &RateLimiter{
        limit: rate.Limit(requestsPerSecond),
        burst: burst,
    }
}

func (rl *RateLimiter) Allow(key string) bool {
    limiter, _ := rl.limiters.LoadOrStore(key, rate.NewLimiter(rl.limit, rl.burst))
    return limiter.(*rate.Limiter).Allow()
}

func (rl *RateLimiter) AllowN(key string, n int) bool {
    limiter, _ := rl.limiters.LoadOrStore(key, rate.NewLimiter(rl.limit, rl.burst))
    return limiter.(*rate.Limiter).AllowN(time.Now(), n)
}

// Middleware
func RateLimitMiddleware(rl *RateLimiter, keyFunc func(*http.Request) string) func(http.Handler) http.Handler {
    return func(next http.Handler) http.Handler {
        return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
            ctx, span := tracer.Start(r.Context(), "rate_limit.check")
            defer span.End()

            key := keyFunc(r)
            start := time.Now()

            allowed := rl.Allow(key)

            duration := time.Since(start)
            rateLimitLatency.WithLabelValues(key).Observe(duration.Seconds())

            if allowed {
                rateLimitRequests.WithLabelValues(key, "allowed").Inc()
                span.SetAttributes(attribute.Bool("rate_limit.allowed", true))
                next.ServeHTTP(w, r)
            } else {
                rateLimitRequests.WithLabelValues(key, "rejected").Inc()
                span.SetAttributes(
                    attribute.Bool("rate_limit.allowed", false),
                    attribute.String("rate_limit.key", key),
                )
                span.SetStatus(codes.Error, "rate limited")

                w.Header().Set("Retry-After", "1")
                http.Error(w, "Too Many Requests", http.StatusTooManyRequests)
            }
        })
    }
}

// Key extraction functions
func IPKey(r *http.Request) string {
    return r.RemoteAddr
}

func UserKey(r *http.Request) string {
    if userID := r.Context().Value("user_id"); userID != nil {
        return userID.(string)
    }
    return r.RemoteAddr
}

func APIKeyKey(r *http.Request) string {
    return r.Header.Get("X-API-Key")
}
```

### Go - Sliding Window (Redis)

```go
import (
    "context"
    "strconv"
    "time"

    "github.com/redis/go-redis/v9"
)

type SlidingWindowLimiter struct {
    client     *redis.Client
    limit      int64
    windowSize time.Duration
}

func NewSlidingWindowLimiter(client *redis.Client, limit int64, window time.Duration) *SlidingWindowLimiter {
    return &SlidingWindowLimiter{
        client:     client,
        limit:      limit,
        windowSize: window,
    }
}

func (l *SlidingWindowLimiter) Allow(ctx context.Context, key string) (bool, int64, error) {
    ctx, span := tracer.Start(ctx, "rate_limit.sliding_window")
    defer span.End()

    now := time.Now().UnixMicro()
    windowStart := now - l.windowSize.Microseconds()

    pipe := l.client.Pipeline()

    // Remove old entries
    pipe.ZRemRangeByScore(ctx, key, "0", strconv.FormatInt(windowStart, 10))

    // Count current entries
    countCmd := pipe.ZCard(ctx, key)

    // Add current request
    pipe.ZAdd(ctx, key, redis.Z{Score: float64(now), Member: now})

    // Set expiry
    pipe.Expire(ctx, key, l.windowSize)

    _, err := pipe.Exec(ctx)
    if err != nil {
        span.RecordError(err)
        return false, 0, err
    }

    count := countCmd.Val()
    remaining := l.limit - count

    span.SetAttributes(
        attribute.Int64("rate_limit.count", count),
        attribute.Int64("rate_limit.remaining", remaining),
        attribute.Int64("rate_limit.limit", l.limit),
    )

    if count >= l.limit {
        rateLimitRequests.WithLabelValues(key, "rejected").Inc()
        return false, 0, nil
    }

    rateLimitRequests.WithLabelValues(key, "allowed").Inc()
    rateLimitRemaining.WithLabelValues(key).Set(float64(remaining))

    return true, remaining, nil
}
```

### Python - Token Bucket

```python
import time
import asyncio
from dataclasses import dataclass
from typing import Dict, Optional
from prometheus_client import Counter, Gauge, Histogram
from opentelemetry import trace

tracer = trace.get_tracer(__name__)

rate_limit_requests = Counter(
    'rate_limit_requests_total',
    'Total requests processed by rate limiter',
    ['key', 'result']
)

rate_limit_remaining = Gauge(
    'rate_limit_remaining',
    'Remaining requests in current window',
    ['key']
)

@dataclass
class TokenBucket:
    tokens: float
    last_update: float
    rate: float
    capacity: int

class RateLimiter:
    def __init__(self, rate: float, capacity: int):
        self.rate = rate
        self.capacity = capacity
        self.buckets: Dict[str, TokenBucket] = {}
        self._lock = asyncio.Lock()

    async def allow(self, key: str) -> tuple[bool, int]:
        with tracer.start_as_current_span("rate_limit.check") as span:
            async with self._lock:
                now = time.time()

                if key not in self.buckets:
                    self.buckets[key] = TokenBucket(
                        tokens=self.capacity,
                        last_update=now,
                        rate=self.rate,
                        capacity=self.capacity
                    )

                bucket = self.buckets[key]

                # Refill tokens
                elapsed = now - bucket.last_update
                bucket.tokens = min(
                    bucket.capacity,
                    bucket.tokens + elapsed * bucket.rate
                )
                bucket.last_update = now

                remaining = int(bucket.tokens)
                span.set_attribute("rate_limit.remaining", remaining)
                span.set_attribute("rate_limit.key", key)

                if bucket.tokens >= 1:
                    bucket.tokens -= 1
                    rate_limit_requests.labels(key=key, result="allowed").inc()
                    rate_limit_remaining.labels(key=key).set(remaining - 1)
                    return True, remaining - 1

                rate_limit_requests.labels(key=key, result="rejected").inc()
                span.set_status(trace.Status(trace.StatusCode.ERROR, "rate limited"))
                return False, 0

# FastAPI middleware
from fastapi import Request, Response
from starlette.middleware.base import BaseHTTPMiddleware

class RateLimitMiddleware(BaseHTTPMiddleware):
    def __init__(self, app, limiter: RateLimiter, key_func=None):
        super().__init__(app)
        self.limiter = limiter
        self.key_func = key_func or (lambda r: r.client.host)

    async def dispatch(self, request: Request, call_next):
        key = self.key_func(request)
        allowed, remaining = await self.limiter.allow(key)

        if not allowed:
            return Response(
                content="Too Many Requests",
                status_code=429,
                headers={
                    "Retry-After": "1",
                    "X-RateLimit-Remaining": "0",
                }
            )

        response = await call_next(request)
        response.headers["X-RateLimit-Remaining"] = str(remaining)
        return response
```

### Node.js - Sliding Window

```typescript
import { Redis } from 'ioredis';
import { trace, SpanStatusCode } from '@opentelemetry/api';
import { Counter, Gauge, Histogram } from 'prom-client';

const tracer = trace.getTracer('rate-limiter');

const rateLimitRequests = new Counter({
  name: 'rate_limit_requests_total',
  help: 'Total requests processed by rate limiter',
  labelNames: ['key', 'result'],
});

const rateLimitRemaining = new Gauge({
  name: 'rate_limit_remaining',
  help: 'Remaining requests in current window',
  labelNames: ['key'],
});

interface RateLimitResult {
  allowed: boolean;
  remaining: number;
  resetAt: number;
}

export class SlidingWindowLimiter {
  constructor(
    private redis: Redis,
    private limit: number,
    private windowMs: number
  ) {}

  async check(key: string): Promise<RateLimitResult> {
    return tracer.startActiveSpan('rate_limit.check', async (span) => {
      const now = Date.now();
      const windowStart = now - this.windowMs;

      const pipeline = this.redis.pipeline();

      // Remove old entries
      pipeline.zremrangebyscore(key, 0, windowStart);

      // Count current entries
      pipeline.zcard(key);

      // Add current request
      pipeline.zadd(key, now, `${now}`);

      // Set expiry
      pipeline.pexpire(key, this.windowMs);

      const results = await pipeline.exec();
      const count = results?.[1]?.[1] as number || 0;
      const remaining = Math.max(0, this.limit - count);
      const resetAt = now + this.windowMs;

      span.setAttributes({
        'rate_limit.key': key,
        'rate_limit.count': count,
        'rate_limit.remaining': remaining,
        'rate_limit.limit': this.limit,
      });

      if (count >= this.limit) {
        rateLimitRequests.labels({ key, result: 'rejected' }).inc();
        span.setStatus({ code: SpanStatusCode.ERROR, message: 'rate limited' });
        span.end();
        return { allowed: false, remaining: 0, resetAt };
      }

      rateLimitRequests.labels({ key, result: 'allowed' }).inc();
      rateLimitRemaining.labels({ key }).set(remaining);
      span.end();

      return { allowed: true, remaining, resetAt };
    });
  }
}

// Express middleware
import { Request, Response, NextFunction } from 'express';

export function rateLimitMiddleware(
  limiter: SlidingWindowLimiter,
  keyFn: (req: Request) => string = (req) => req.ip || 'unknown'
) {
  return async (req: Request, res: Response, next: NextFunction) => {
    const key = keyFn(req);
    const result = await limiter.check(key);

    res.setHeader('X-RateLimit-Limit', limiter['limit']);
    res.setHeader('X-RateLimit-Remaining', result.remaining);
    res.setHeader('X-RateLimit-Reset', Math.ceil(result.resetAt / 1000));

    if (!result.allowed) {
      res.setHeader('Retry-After', Math.ceil((result.resetAt - Date.now()) / 1000));
      return res.status(429).json({ error: 'Too Many Requests' });
    }

    next();
  };
}
```

### Java - Token Bucket (Resilience4j)

```java
import io.github.resilience4j.ratelimiter.*;
import io.micrometer.core.instrument.*;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;

public class RateLimiterService {

    private final RateLimiterRegistry registry;
    private final MeterRegistry meterRegistry;
    private final ConcurrentHashMap<String, RateLimiter> limiters = new ConcurrentHashMap<>();

    public RateLimiterService(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;

        RateLimiterConfig config = RateLimiterConfig.custom()
            .limitRefreshPeriod(Duration.ofSeconds(1))
            .limitForPeriod(100)
            .timeoutDuration(Duration.ofMillis(100))
            .build();

        this.registry = RateLimiterRegistry.of(config);

        // Bind metrics
        TaggedRateLimiterMetrics.ofRateLimiterRegistry(registry)
            .bindTo(meterRegistry);
    }

    public RateLimiter getLimiter(String key) {
        return limiters.computeIfAbsent(key, k ->
            registry.rateLimiter(k)
        );
    }

    public boolean tryAcquire(String key) {
        RateLimiter limiter = getLimiter(key);
        boolean permitted = limiter.acquirePermission();

        Counter.builder("rate_limit_requests_total")
            .tag("key", key)
            .tag("result", permitted ? "allowed" : "rejected")
            .register(meterRegistry)
            .increment();

        return permitted;
    }
}

// Spring filter
@Component
public class RateLimitFilter extends OncePerRequestFilter {

    private final RateLimiterService rateLimiterService;

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain chain) throws ServletException, IOException {

        String key = extractKey(request);

        if (!rateLimiterService.tryAcquire(key)) {
            response.setStatus(429);
            response.setHeader("Retry-After", "1");
            response.getWriter().write("Too Many Requests");
            return;
        }

        chain.doFilter(request, response);
    }

    private String extractKey(HttpServletRequest request) {
        // By user ID if authenticated
        String userId = (String) request.getAttribute("userId");
        if (userId != null) {
            return "user:" + userId;
        }
        // Fall back to IP
        return "ip:" + request.getRemoteAddr();
    }
}
```

## Distributed Rate Limiting

### Redis Lua Script (Atomic Operations)

```lua
-- KEYS[1] = rate limit key
-- ARGV[1] = limit
-- ARGV[2] = window in seconds
-- ARGV[3] = current timestamp

local key = KEYS[1]
local limit = tonumber(ARGV[1])
local window = tonumber(ARGV[2])
local now = tonumber(ARGV[3])

local window_start = now - window

-- Remove old entries
redis.call('ZREMRANGEBYSCORE', key, 0, window_start)

-- Get current count
local count = redis.call('ZCARD', key)

if count >= limit then
    return {0, 0, window}  -- rejected, remaining, reset_after
end

-- Add current request
redis.call('ZADD', key, now, now)
redis.call('EXPIRE', key, window)

return {1, limit - count - 1, window}  -- allowed, remaining, reset_after
```

## Alerting

```yaml
groups:
- name: rate_limit_alerts
  rules:
  - alert: HighRateLimitRejections
    expr: |
      sum(rate(rate_limit_requests_total{result="rejected"}[5m])) by (key)
      / sum(rate(rate_limit_requests_total[5m])) by (key) > 0.1
    for: 5m
    labels:
      severity: warning
    annotations:
      summary: "High rate limit rejection rate for {{ $labels.key }}"
      description: "{{ $value | humanizePercentage }} of requests rejected"

  - alert: RateLimitNearCapacity
    expr: |
      rate_limit_remaining / rate_limit_limit < 0.1
    for: 5m
    labels:
      severity: warning
    annotations:
      summary: "Rate limit near capacity for {{ $labels.key }}"
```

## Best Practices

### 1. Choose Appropriate Limits

```go
// Different limits for different tiers
limits := map[string]rate.Limit{
    "free":       rate.Limit(10),   // 10 req/s
    "pro":        rate.Limit(100),  // 100 req/s
    "enterprise": rate.Limit(1000), // 1000 req/s
}
```

### 2. Return Informative Headers

```go
w.Header().Set("X-RateLimit-Limit", strconv.Itoa(limit))
w.Header().Set("X-RateLimit-Remaining", strconv.Itoa(remaining))
w.Header().Set("X-RateLimit-Reset", strconv.FormatInt(resetTime, 10))
w.Header().Set("Retry-After", strconv.Itoa(retryAfter))
```

### 3. Use Multiple Dimensions

```go
// Rate limit by multiple keys
if !rl.Allow("ip:"+ip) || !rl.Allow("user:"+userID) || !rl.Allow("api:"+apiKey) {
    return ErrRateLimited
}
```

### 4. Graceful Degradation

```go
// If rate limiter unavailable, allow requests but log
allowed, err := rl.Allow(ctx, key)
if err != nil {
    log.Warn("Rate limiter unavailable, allowing request", "error", err)
    allowed = true
}
```

### 5. Include in Health Checks

```go
func readinessHandler(w http.ResponseWriter, r *http.Request) {
    if !rateLimiterHealthy() {
        checks["rate_limiter"] = "degraded"
    }
}
```

## Dashboard

```
┌─────────────────────────────────────────────────────────────────┐
│                    RATE LIMITER STATUS                           │
├─────────────────────────────────────────────────────────────────┤
│  Total Requests: 1.2M/hr │ Rejected: 12K/hr (1%)                │
│                                                                  │
│  ┌───────────────────────────────────────────────────────────┐  │
│  │ Request Rate by Result                                    │  │
│  │                                                           │  │
│  │ ████████████████████████████████████████████████ allowed │  │
│  │ ██ rejected                                               │  │
│  └───────────────────────────────────────────────────────────┘  │
│                                                                  │
│  Top Rate Limited Keys:                                          │
│  1. ip:203.0.113.42    - 5,234 rejections                       │
│  2. user:spam_bot_123  - 3,122 rejections                       │
│  3. api:legacy_client  - 1,892 rejections                       │
└─────────────────────────────────────────────────────────────────┘
```

## Related

- `circuit-breaker.md` - Circuit breaker for downstream failures
- `bulkhead.md` - Isolation between clients
- `../methodology/use-methodology.md` - Saturation metrics
