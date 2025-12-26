# Java Observability Anti-Patterns

## Critical (Must Fix)

1. **High cardinality tags** - Never use user_id, request_id, UUIDs as Micrometer tag values
2. **Missing trace context** - Always: `propagator.inject(Context.current(), carrier, setter)`
3. **100% sampling** - Configure: `Sampler.traceIdRatioBased(0.1)`
4. **PII in spans** - Never log email, phone, sensitive data in span attributes

## Important

5. **Wrong http.route** - Use template `/api/orders/{id}` not actual path
6. **Blocking export** - Configure async exporters with appropriate step duration
7. **Unbounded tags** - Don't put full SQL queries in tags

## Performance

8. **String concatenation** - Use parameterized logging: `log.info("msg {}", value)`
9. **Thread pool exhaustion** - Use ScheduledExecutorService for metrics
10. **N+1 detection** - Instrument JOIN FETCH, use Hibernate statistics
