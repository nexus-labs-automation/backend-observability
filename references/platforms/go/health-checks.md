# Go Health Check Endpoints

## Endpoint Setup (chi)

```go
r.Route("/health", func(r chi.Router) {
    r.Get("/live", livenessHandler)
    r.Get("/ready", readinessHandler)
    r.Get("/startup", startupHandler)
})
```

## Liveness (Simple)

```go
func livenessHandler(w http.ResponseWriter, r *http.Request) {
    w.WriteHeader(http.StatusOK)
    json.NewEncoder(w).Encode(map[string]string{"status": "ok"})
}
```

## Readiness (Dependency Checks)

```go
func readinessHandler(w http.ResponseWriter, r *http.Request) {
    ctx, cancel := context.WithTimeout(r.Context(), 2*time.Second)
    defer cancel()

    checks := map[string]error{
        "database": db.PingContext(ctx),
        "cache":    redis.Ping(ctx).Err(),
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
        "status":       boolToStatus(allHealthy),
        "dependencies": results,
    })
}
```

## Startup Probe

```go
var startupComplete atomic.Bool

func startupHandler(w http.ResponseWriter, r *http.Request) {
    if !startupComplete.Load() {
        w.WriteHeader(http.StatusServiceUnavailable)
        json.NewEncoder(w).Encode(map[string]string{"status": "starting"})
        return
    }
    w.WriteHeader(http.StatusOK)
    json.NewEncoder(w).Encode(map[string]string{"status": "ok"})
}

func init() {
    go func() {
        initDatabase()
        warmCache()
        startupComplete.Store(true)
    }()
}
```

## Health Check Metrics

```go
var healthCheckDuration = promauto.NewHistogramVec(
    prometheus.HistogramOpts{
        Name: "health_check_duration_seconds",
        Help: "Duration of health check",
    },
    []string{"check", "status"},
)
```
