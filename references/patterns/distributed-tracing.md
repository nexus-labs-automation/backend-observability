# Distributed Tracing Patterns

Best practices for implementing distributed tracing across services.

## Context Propagation

### W3C Trace Context (Standard)

```
traceparent: 00-{trace-id}-{span-id}-{flags}
tracestate: vendor=value,other=data
```

### Propagation Across Boundaries

```go
// HTTP - Outgoing request
func callService(ctx context.Context, url string) (*http.Response, error) {
    req, _ := http.NewRequestWithContext(ctx, "GET", url, nil)

    // Inject trace context
    otel.GetTextMapPropagator().Inject(ctx, propagation.HeaderCarrier(req.Header))

    return client.Do(req)
}

// HTTP - Incoming request (middleware)
func tracingMiddleware(next http.Handler) http.Handler {
    return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
        // Extract trace context
        ctx := otel.GetTextMapPropagator().Extract(
            r.Context(),
            propagation.HeaderCarrier(r.Header),
        )

        // Start span as child
        ctx, span := tracer.Start(ctx, r.Method+" "+r.URL.Path)
        defer span.End()

        next.ServeHTTP(w, r.WithContext(ctx))
    })
}
```

### Message Queue Propagation

```go
// Producer - Inject into message headers
func publishMessage(ctx context.Context, topic string, payload []byte) error {
    headers := make(map[string]string)
    otel.GetTextMapPropagator().Inject(ctx, propagation.MapCarrier(headers))

    msg := Message{
        Payload: payload,
        Headers: headers,
    }
    return producer.Send(topic, msg)
}

// Consumer - Extract from message headers
func processMessage(msg Message) error {
    ctx := otel.GetTextMapPropagator().Extract(
        context.Background(),
        propagation.MapCarrier(msg.Headers),
    )

    ctx, span := tracer.Start(ctx, "process.message",
        trace.WithSpanKind(trace.SpanKindConsumer),
    )
    defer span.End()

    return handleMessage(ctx, msg.Payload)
}
```

### Database Context (Follow Links)

```go
// Database operations should link to parent, not create child spans
// for batch operations to avoid trace explosion

func bulkInsert(ctx context.Context, items []Item) error {
    parentSpan := trace.SpanFromContext(ctx)

    ctx, span := tracer.Start(ctx, "db.bulk_insert",
        trace.WithLinks(trace.Link{SpanContext: parentSpan.SpanContext()}),
    )
    defer span.End()

    span.SetAttributes(
        attribute.Int("db.items_count", len(items)),
        attribute.String("db.operation", "INSERT"),
    )

    return db.BulkInsert(ctx, items)
}
```

## Span Naming

### Good Names

```
GET /api/orders/{id}          # HTTP with route template
POST /api/orders              # HTTP verb + route
db.query orders               # Database operation
redis.get user:*              # Cache operation
kafka.publish orders          # Message queue
grpc.service.Method           # gRPC
```

### Bad Names

```
span1                         # Not descriptive
GET /api/orders/12345         # Contains ID (high cardinality)
doSomething                   # Too vague
database call                 # Missing details
```

## Span Attributes

### Standard Attributes (Semantic Conventions)

```go
// HTTP
span.SetAttributes(
    semconv.HTTPMethodKey.String("GET"),
    semconv.HTTPRouteKey.String("/api/orders/{id}"),
    semconv.HTTPStatusCodeKey.Int(200),
    semconv.HTTPURLKey.String(url),
)

// Database
span.SetAttributes(
    semconv.DBSystemKey.String("postgresql"),
    semconv.DBNameKey.String("orders"),
    semconv.DBOperationKey.String("SELECT"),
    semconv.DBStatementKey.String("SELECT * FROM orders WHERE id = ?"),
)

// Messaging
span.SetAttributes(
    semconv.MessagingSystemKey.String("kafka"),
    semconv.MessagingDestinationKey.String("orders"),
    semconv.MessagingOperationKey.String("publish"),
)
```

### Business Context

```go
// Add domain-specific attributes
span.SetAttributes(
    attribute.String("order.id", orderID),
    attribute.Float64("order.total", total),
    attribute.String("user.tier", "premium"),
    attribute.String("feature.experiment", "checkout-v2"),
)
```

## Span Events

```go
// Mark significant points within a span
span.AddEvent("cache_miss", trace.WithAttributes(
    attribute.String("cache.key", key),
))

span.AddEvent("retry_attempt", trace.WithAttributes(
    attribute.Int("attempt", 2),
    attribute.String("error", lastErr.Error()),
))

span.AddEvent("fallback_used", trace.WithAttributes(
    attribute.String("fallback.type", "cached_response"),
))
```

## Error Recording

```go
// Record error with full context
if err != nil {
    span.RecordError(err, trace.WithAttributes(
        attribute.String("error.type", errorType(err)),
        attribute.Bool("error.retryable", isRetryable(err)),
    ))
    span.SetStatus(codes.Error, err.Error())
}

// Don't record error for expected failures
if errors.Is(err, ErrNotFound) {
    // Not an error from tracing perspective
    span.SetAttributes(attribute.Bool("found", false))
    return nil, err
}
```

## Sampling Strategies

### Head-Based Sampling

```go
// Decision made at trace start, propagated to all spans
sampler := sdktrace.ParentBased(
    sdktrace.TraceIDRatioBased(0.1), // 10% of new traces
)
```

### Tail-Based Sampling (Collector)

```yaml
# Sample after seeing complete trace
processors:
  tail_sampling:
    policies:
      - name: errors
        type: status_code
        status_code: {status_codes: [ERROR]}
      - name: slow
        type: latency
        latency: {threshold_ms: 1000}
      - name: sample
        type: probabilistic
        probabilistic: {sampling_percentage: 10}
```

### Priority Sampling

```go
// Sample based on business importance
func getSamplingRate(ctx context.Context) float64 {
    if isCheckout(ctx) {
        return 1.0 // 100% for checkout
    }
    if isPremiumUser(ctx) {
        return 0.5 // 50% for premium
    }
    return 0.1 // 10% default
}
```

## Span Batching

### Avoid Trace Explosion

```go
// BAD: One span per item
for _, item := range items {
    _, span := tracer.Start(ctx, "process.item")
    processItem(item)
    span.End()
}

// GOOD: One span for batch
_, span := tracer.Start(ctx, "process.batch")
span.SetAttributes(attribute.Int("items.count", len(items)))
for _, item := range items {
    processItem(item)
}
span.End()
```

### Links for Batch Processing

```go
// Link multiple parent traces to a batch span
func processBatch(ctx context.Context, messages []Message) error {
    // Collect parent contexts
    var links []trace.Link
    for _, msg := range messages {
        parentCtx := extractContext(msg)
        parentSpan := trace.SpanFromContext(parentCtx)
        links = append(links, trace.Link{
            SpanContext: parentSpan.SpanContext(),
        })
    }

    // Create batch span with links
    _, span := tracer.Start(ctx, "process.batch",
        trace.WithLinks(links...),
    )
    defer span.End()

    span.SetAttributes(attribute.Int("batch.size", len(messages)))

    // Process...
    return nil
}
```

## Cross-Service Debugging

### Trace ID in Logs

```go
// Include trace_id in all logs for correlation
func logWithTrace(ctx context.Context, msg string, args ...any) {
    span := trace.SpanFromContext(ctx)
    slog.InfoContext(ctx, msg,
        append(args,
            "trace_id", span.SpanContext().TraceID().String(),
            "span_id", span.SpanContext().SpanID().String(),
        )...,
    )
}
```

### Error Response with Trace ID

```go
func errorResponse(ctx context.Context, w http.ResponseWriter, err error, status int) {
    span := trace.SpanFromContext(ctx)
    traceID := span.SpanContext().TraceID().String()

    w.WriteHeader(status)
    json.NewEncoder(w).Encode(map[string]any{
        "error":    err.Error(),
        "trace_id": traceID, // Include in response for debugging
    })
}
```

## Dashboard Metrics from Traces

### RED Metrics from Spans

```yaml
# Derive metrics from traces (Tempo/Grafana example)
metrics_generator:
  processor:
    span_metrics:
      dimensions:
        - service.name
        - http.route
        - http.status_code
      histogram_buckets: [0.01, 0.05, 0.1, 0.5, 1, 5]
```

## Best Practices Summary

1. **Always propagate context** - Don't break the trace chain
2. **Use semantic conventions** - Standard attribute names
3. **Name spans meaningfully** - Route templates, not IDs
4. **Add business context** - User tier, order value, experiment
5. **Sample appropriately** - 100% for errors, sample normal
6. **Batch span creation** - Avoid one span per item
7. **Include trace ID in logs** - Enable correlation
8. **Record errors correctly** - With attributes and status

## Related

- `../vendors/opentelemetry/README.md` - OTel setup
- `../vendors/jaeger/README.md` - Jaeger specifics
- `../methodology/four-golden-signals.md` - Metrics from traces
