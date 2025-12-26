# Python Observability Anti-Patterns

## Critical (Must Fix)

1. **High cardinality labels** - Never use user_id, request_id, UUIDs as metric labels
2. **Missing trace context** - Always: `propagate.inject(headers, context=context.get_current())`
3. **100% sampling** - Configure: `TraceIdRatioBased(0.1)`
4. **PII in spans** - Never log email, phone, sensitive data in span attributes

## Important

5. **Wrong http.route** - Use template `/api/orders/<id>` not actual path
6. **Blocking async** - Use async exporters, never block event loop
7. **Unbounded labels** - Don't put full SQL queries in labels

## Performance

8. **f-strings in logs** - Use structlog/logging with % formatting for lazy eval
9. **GIL contention** - Don't do heavy computation in instrumentation callbacks
10. **N+1 detection** - Instrument select_related/prefetch_related separately
