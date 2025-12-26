---
name: health-checks
description: "Implement liveness, readiness, and dependency health checks"
triggers:
  - "health check endpoints"
  - "liveness probe"
  - "readiness probe"
  - "kubernetes health checks"
  - "dependency health"
  - "service health monitoring"
  - "health endpoint"
priority: 1
---

# Health Checks

Implement liveness, readiness, and dependency health checks for Kubernetes and load balancers.

## Core Principle

Health checks serve different purposes:
1. **Liveness** - Is the process alive? (restart if dead)
2. **Readiness** - Can the service handle traffic? (route away if not ready)
3. **Startup** - Has the service finished initializing?

## Health Check Types

### Liveness (`/health/live`)

**Purpose:** Detect deadlocked or crashed processes

**Check:** Is the process responsive?

**On failure:** Kubernetes restarts the pod

**Should NOT check:**
- Database connectivity
- External service health
- Cache availability

```go
func livenessHandler(w http.ResponseWriter, r *http.Request) {
    // Simple check - can we respond?
    w.WriteHeader(http.StatusOK)
    w.Write([]byte(`{"status":"ok"}`))
}
```

### Readiness (`/health/ready`)

**Purpose:** Determine if service can handle traffic

**Check:** Are critical dependencies available?

**On failure:** Kubernetes removes pod from service endpoints

**Should check:**
- Database connection pool
- Required cache (if no fallback)
- Critical external services

```go
func readinessHandler(w http.ResponseWriter, r *http.Request) {
    ctx, cancel := context.WithTimeout(r.Context(), 2*time.Second)
    defer cancel()

    checks := map[string]error{
        "database": checkDatabase(ctx),
        "cache":    checkCache(ctx),
    }

    allHealthy := true
    results := make(map[string]string)

    for name, err := range checks {
        if err != nil {
            allHealthy = false
            results[name] = "unhealthy: " + err.Error()
        } else {
            results[name] = "healthy"
        }
    }

    status := http.StatusOK
    if !allHealthy {
        status = http.StatusServiceUnavailable
    }

    w.WriteHeader(status)
    json.NewEncoder(w).Encode(map[string]interface{}{
        "status":       statusString(allHealthy),
        "dependencies": results,
    })
}
```

### Startup (`/health/startup`)

**Purpose:** Give slow-starting services time to initialize

**Check:** Has initialization completed?

**On failure:** Kubernetes waits (doesn't restart yet)

```go
var startupComplete atomic.Bool

func startupHandler(w http.ResponseWriter, r *http.Request) {
    if !startupComplete.Load() {
        w.WriteHeader(http.StatusServiceUnavailable)
        w.Write([]byte(`{"status":"starting"}`))
        return
    }
    w.WriteHeader(http.StatusOK)
    w.Write([]byte(`{"status":"ok"}`))
}

func init() {
    go func() {
        // Wait for all initialization
        initDatabase()
        warmCache()
        startupComplete.Store(true)
    }()
}
```

## Dependency Checks

### Database

```go
func checkDatabase(ctx context.Context) error {
    return db.PingContext(ctx)
}
```

### Redis/Cache

```go
func checkCache(ctx context.Context) error {
    _, err := redis.Ping(ctx).Result()
    return err
}
```

### External HTTP Service

```go
func checkExternalService(ctx context.Context, url string) error {
    req, _ := http.NewRequestWithContext(ctx, "GET", url+"/health", nil)
    resp, err := http.DefaultClient.Do(req)
    if err != nil {
        return err
    }
    defer resp.Body.Close()
    if resp.StatusCode != http.StatusOK {
        return fmt.Errorf("unhealthy: status %d", resp.StatusCode)
    }
    return nil
}
```

## Response Format

### Healthy Response (200 OK)

```json
{
  "status": "healthy",
  "version": "1.2.3",
  "dependencies": {
    "database": "healthy",
    "cache": "healthy",
    "payment-service": "healthy"
  }
}
```

### Unhealthy Response (503 Service Unavailable)

```json
{
  "status": "unhealthy",
  "version": "1.2.3",
  "dependencies": {
    "database": "healthy",
    "cache": "unhealthy: connection refused",
    "payment-service": "healthy"
  }
}
```

## Kubernetes Configuration

```yaml
apiVersion: v1
kind: Pod
spec:
  containers:
  - name: api
    livenessProbe:
      httpGet:
        path: /health/live
        port: 8080
      initialDelaySeconds: 5
      periodSeconds: 10
      failureThreshold: 3

    readinessProbe:
      httpGet:
        path: /health/ready
        port: 8080
      initialDelaySeconds: 5
      periodSeconds: 5
      failureThreshold: 3

    startupProbe:
      httpGet:
        path: /health/startup
        port: 8080
      initialDelaySeconds: 0
      periodSeconds: 5
      failureThreshold: 30  # 30 * 5s = 150s max startup time
```

## Platform Examples

### Go (chi)
```go
r.Route("/health", func(r chi.Router) {
    r.Get("/live", livenessHandler)
    r.Get("/ready", readinessHandler)
    r.Get("/startup", startupHandler)
})
```

### Python (FastAPI)
```python
from fastapi import FastAPI, Response

app = FastAPI()

@app.get("/health/live")
async def liveness():
    return {"status": "ok"}

@app.get("/health/ready")
async def readiness(response: Response):
    checks = {
        "database": await check_database(),
        "cache": await check_cache(),
    }

    all_healthy = all(v is None for v in checks.values())

    if not all_healthy:
        response.status_code = 503

    return {
        "status": "healthy" if all_healthy else "unhealthy",
        "dependencies": {k: "healthy" if v is None else str(v) for k, v in checks.items()}
    }
```

### Node.js (Express)
```typescript
app.get('/health/live', (req, res) => {
  res.json({ status: 'ok' });
});

app.get('/health/ready', async (req, res) => {
  const checks = {
    database: await checkDatabase(),
    cache: await checkCache(),
  };

  const allHealthy = Object.values(checks).every(v => v === null);

  res.status(allHealthy ? 200 : 503).json({
    status: allHealthy ? 'healthy' : 'unhealthy',
    dependencies: Object.fromEntries(
      Object.entries(checks).map(([k, v]) => [k, v ? String(v) : 'healthy'])
    ),
  });
});
```

## Metrics

Track health check results:

```go
var (
    healthCheckDuration = prometheus.NewHistogramVec(
        prometheus.HistogramOpts{
            Name: "health_check_duration_seconds",
            Help: "Duration of health check",
        },
        []string{"check", "status"},
    )

    healthCheckStatus = prometheus.NewGaugeVec(
        prometheus.GaugeOpts{
            Name: "health_check_status",
            Help: "Status of health check (1=healthy, 0=unhealthy)",
        },
        []string{"check"},
    )
)
```

## Common Mistakes

### 1. Liveness checks dependencies
```go
// BAD: Liveness restarts pod if DB is down
func liveness(w http.ResponseWriter, r *http.Request) {
    if err := db.Ping(); err != nil {
        w.WriteHeader(503)  // Pod restarts!
    }
}

// GOOD: Liveness just checks process is alive
func liveness(w http.ResponseWriter, r *http.Request) {
    w.WriteHeader(200)  // Process is responsive
}
```

### 2. No timeout on dependency checks
```go
// BAD: Can hang forever
func checkDatabase() error {
    return db.Ping()
}

// GOOD: Timeout
func checkDatabase(ctx context.Context) error {
    ctx, cancel := context.WithTimeout(ctx, 1*time.Second)
    defer cancel()
    return db.PingContext(ctx)
}
```

### 3. Health checks not protected from load
```go
// Consider caching health check results for 1-5 seconds
// to prevent thundering herd on health endpoints
```

## Related Skills

- `skills/instrumentation-planning` - Overall strategy
- `skills/slo-alerting` - Alerting on health

## Reference Files

- `references/patterns/circuit-breaker.md`
