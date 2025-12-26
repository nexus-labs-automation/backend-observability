# Go Structured Logging

## slog with Trace Context

```go
import (
    "log/slog"
    "go.opentelemetry.io/otel/trace"
)

// TraceHandler adds trace_id and span_id to all logs
type TraceHandler struct {
    slog.Handler
}

func (h *TraceHandler) Handle(ctx context.Context, r slog.Record) error {
    span := trace.SpanFromContext(ctx)
    if span.SpanContext().IsValid() {
        r.AddAttrs(
            slog.String("trace_id", span.SpanContext().TraceID().String()),
            slog.String("span_id", span.SpanContext().SpanID().String()),
        )
    }
    return h.Handler.Handle(ctx, r)
}

func initLogger() *slog.Logger {
    handler := slog.NewJSONHandler(os.Stdout, &slog.HandlerOptions{
        Level: slog.LevelInfo,
    })
    return slog.New(&TraceHandler{Handler: handler})
}
```

## Usage

```go
func handleRequest(ctx context.Context) {
    slog.InfoContext(ctx, "Processing request",
        "user_id", "123",
        "action", "checkout",
    )
}
```

## Anti-Patterns

```go
// BAD: String formatting (allocation in hot path)
slog.Info(fmt.Sprintf("Processing order %s", orderID))

// GOOD: Structured logging
slog.Info("Processing order", "order_id", orderID)
```

## Error Logging

```go
func captureError(ctx context.Context, err error, job, step string) {
    span := trace.SpanFromContext(ctx)
    span.RecordError(err)
    span.SetStatus(codes.Error, err.Error())

    slog.ErrorContext(ctx, "Operation failed",
        "error", err,
        "job", job,
        "step", step,
    )
}
```
