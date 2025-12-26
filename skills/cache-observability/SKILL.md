---
name: cache-observability
description: "Track cache hit rates, latency, and detect cache-related issues"
triggers:
  - "cache metrics"
  - "Redis monitoring"
  - "cache hit rate"
  - "cache performance"
  - "Memcached metrics"
  - "cache evictions"
  - "cache miss debugging"
priority: 2
---

# Cache Observability

Track cache hit rates, latency, and detect cache-related issues.

## Core Principle

Cache is performance-critical. Track:
1. **Hit rate** - Is the cache effective?
2. **Latency** - Is the cache fast?
3. **Evictions** - Is the cache sized correctly?

## What to Capture

### Cache Operations

| Attribute | Example | Required |
|-----------|---------|----------|
| `cache.system` | redis, memcached | Yes |
| `cache.operation` | GET, SET, DEL | Yes |
| `cache.hit` | true, false | Yes |
| `cache.key_prefix` | user:*, order:* | Recommended (NOT full key!) |

### Key Metrics

| Metric | Type | Description |
|--------|------|-------------|
| `cache.hits` | Counter | Successful cache reads |
| `cache.misses` | Counter | Cache reads that missed |
| `cache.gets.duration` | Histogram | GET latency |
| `cache.sets.duration` | Histogram | SET latency |
| `cache.evictions` | Counter | Keys evicted (LRU/TTL) |
| `cache.memory.used` | Gauge | Memory consumption |
| `cache.connections.active` | Gauge | Active connections |

## Hit Rate Calculation

```
hit_rate = cache.hits / (cache.hits + cache.misses)
```

**Good hit rate:** >90% for frequently accessed data
**Concerning:** <80% - consider warming strategy or TTL tuning

## Implementation Pattern

### Cache Wrapper

```
Before GET:
  → Start timer

After GET:
  → Record duration
  → If found: increment cache.hits
  → If not found: increment cache.misses
  → Record cache.hit attribute on span
```

### Span Attributes

```go
span.SetAttributes(
    attribute.String("cache.system", "redis"),
    attribute.String("cache.operation", "GET"),
    attribute.Bool("cache.hit", found),
    attribute.String("cache.key_prefix", "user:profile:"),
)
```

## Platform Examples

### Go (go-redis + OTel)
```go
import "github.com/redis/go-redis/extra/redisotel/v9"

rdb := redis.NewClient(&redis.Options{Addr: "localhost:6379"})
rdb.AddHook(redisotel.NewTracingHook())

// Custom metrics wrapper
func Get(ctx context.Context, key string) (string, error) {
    start := time.Now()
    val, err := rdb.Get(ctx, key).Result()
    duration := time.Since(start).Seconds()

    cacheGetDuration.Observe(duration)

    if err == redis.Nil {
        cacheMisses.WithLabelValues(keyPrefix(key)).Inc()
        return "", nil
    }
    cacheHits.WithLabelValues(keyPrefix(key)).Inc()
    return val, err
}
```

### Python (redis-py + OTel)
```python
from opentelemetry.instrumentation.redis import RedisInstrumentor

RedisInstrumentor().instrument()

class CacheClient:
    def get(self, key: str) -> Optional[str]:
        start = time.time()
        value = self.redis.get(key)
        duration = time.time() - start

        cache_get_duration.observe(duration)

        if value is None:
            cache_misses.labels(prefix=key_prefix(key)).inc()
        else:
            cache_hits.labels(prefix=key_prefix(key)).inc()

        return value
```

### Node.js (ioredis + OTel)
```typescript
import { RedisInstrumentation } from '@opentelemetry/instrumentation-redis';

const sdk = new NodeSDK({
  instrumentations: [new RedisInstrumentation()],
});

// Metrics wrapper
class CacheClient {
  async get(key: string): Promise<string | null> {
    const start = Date.now();
    const value = await this.redis.get(key);
    const duration = (Date.now() - start) / 1000;

    cacheGetDuration.observe(duration);

    if (value === null) {
      cacheMisses.labels({ prefix: keyPrefix(key) }).inc();
    } else {
      cacheHits.labels({ prefix: keyPrefix(key) }).inc();
    }

    return value;
  }
}
```

## Common Issues to Detect

### 1. Low Hit Rate

**Symptom:** hit_rate < 80%

**Causes:**
- TTL too short
- Cache not warmed on startup
- Key space too large
- Wrong data being cached

**Detection:**
```yaml
- alert: LowCacheHitRate
  expr: cache_hits / (cache_hits + cache_misses) < 0.8
```

### 2. Cache Stampede

**Pattern:** Many cache misses for same key simultaneously

**Detection:**
```go
if concurrentMissesForKey > 5 {
    logger.Warn("Potential cache stampede", "key", key)
}
```

**Fix:** Use distributed locks or probabilistic early expiration

### 3. High Latency

**Pattern:** p99 latency > 10ms

**Causes:**
- Network issues
- Large values
- Connection pool exhaustion

**Detection:**
```yaml
- alert: SlowCacheOperations
  expr: histogram_quantile(0.99, rate(cache_get_duration_seconds_bucket[5m])) > 0.01
```

### 4. Memory Pressure

**Pattern:** Evictions increasing, memory near limit

**Detection:**
```yaml
- alert: CacheMemoryPressure
  expr: redis_memory_used_bytes / redis_memory_max_bytes > 0.9
```

## Anti-Patterns

### 1. Full keys in metrics
```go
// BAD: High cardinality
cacheHits.WithLabelValues(fullKey).Inc()  // user:12345, user:67890...

// GOOD: Key prefix only
cacheHits.WithLabelValues("user:*").Inc()
```

### 2. No eviction monitoring
```go
// Always track evictions
info := rdb.Info(ctx, "stats").Val()
// Parse evicted_keys from INFO output
```

### 3. Ignoring serialization time
```go
// Track total time including serialization
start := time.Now()
data, _ := json.Marshal(value)
rdb.Set(ctx, key, data, ttl)
totalDuration := time.Since(start)
```

## Related Skills

- `skills/database-observability` - Database layer
- `skills/request-tracing` - HTTP layer

## Reference Files

- `references/patterns/caching-strategies.md`
- `references/platforms/{platform}/cache.md`
