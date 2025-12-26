# Go Observability Anti-Patterns

## Critical (Must Fix)

1. **High cardinality labels** - Never use user_id, request_id, UUIDs as Prometheus label values
2. **Missing trace context** - Always: `otel.GetTextMapPropagator().Inject(ctx, propagation.HeaderCarrier(req.Header))`
3. **100% sampling** - Configure: `trace.WithSampler(trace.ParentBased(trace.TraceIDRatioBased(0.1)))`
4. **PII in spans** - Never log email, phone, sensitive data in span attributes

## Important

5. **Wrong http.route** - Use template `/api/orders/:id` not actual path `/api/orders/12345`
6. **Blocking metrics export** - Use async/buffered exporters, never block request path
7. **Unbounded labels** - Don't put full SQL queries or URLs with query params in labels

## Performance

8. **fmt.Sprintf in hot paths** - Use slog/zap structured logging: `slog.Info("msg", "key", value)`
9. **Synchronous span creation** - Defer expensive attribute computation
10. **Missing db.operation** - Always include db.system, db.operation, db.sql.table on DB spans
