# Go HTTP Instrumentation

## OTel HTTP Handler

```go
import "go.opentelemetry.io/contrib/instrumentation/net/http/otelhttp"

r := chi.NewRouter()
r.Use(func(next http.Handler) http.Handler {
    return otelhttp.NewHandler(next, "server",
        otelhttp.WithMessageEvents(otelhttp.ReadEvents, otelhttp.WriteEvents),
    )
})
```

## Route-Based Span Naming

```go
r.Use(func(next http.Handler) http.Handler {
    return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
        rctx := chi.RouteContext(r.Context())
        if rctx != nil && rctx.RoutePattern() != "" {
            span := trace.SpanFromContext(r.Context())
            span.SetName(r.Method + " " + rctx.RoutePattern())
            span.SetAttributes(attribute.String("http.route", rctx.RoutePattern()))
        }
        next.ServeHTTP(w, r)
    })
})
```

## RED Metrics Middleware

```go
var (
    httpRequestsTotal = promauto.NewCounterVec(
        prometheus.CounterOpts{
            Name: "http_requests_total",
            Help: "Total HTTP requests",
        },
        []string{"method", "route", "status"},
    )
    httpRequestDuration = promauto.NewHistogramVec(
        prometheus.HistogramOpts{
            Name:    "http_request_duration_seconds",
            Help:    "HTTP request duration",
            Buckets: []float64{.005, .01, .025, .05, .1, .25, .5, 1, 2.5, 5, 10},
        },
        []string{"method", "route"},
    )
)

func metricsMiddleware(next http.Handler) http.Handler {
    return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
        start := time.Now()
        ww := middleware.NewWrapResponseWriter(w, r.ProtoMajor)

        defer func() {
            route := chi.RouteContext(r.Context()).RoutePattern()
            if route == "" {
                route = "unknown"
            }
            httpRequestsTotal.WithLabelValues(r.Method, route, strconv.Itoa(ww.Status())).Inc()
            httpRequestDuration.WithLabelValues(r.Method, route).Observe(time.Since(start).Seconds())
        }()

        next.ServeHTTP(ww, r)
    })
}
```

## Context Propagation

```go
// Outgoing HTTP requests
req, _ := http.NewRequestWithContext(ctx, "GET", url, nil)
otel.GetTextMapPropagator().Inject(ctx, propagation.HeaderCarrier(req.Header))
resp, _ := client.Do(req)
```

## Common Mistakes

```go
// BAD: Actual path (high cardinality)
span.SetName("GET /api/orders/12345")

// GOOD: Route template
span.SetName("GET /api/orders/:id")
```
