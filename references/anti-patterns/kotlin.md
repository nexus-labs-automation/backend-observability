# Kotlin Observability Anti-Patterns

## Critical (Must Fix)

1. **High cardinality tags** - Never use user_id, request_id, UUIDs as Micrometer tag values
2. **Missing trace context** - Propagate through coroutine context: `withContext(context.asContextElement())`
3. **100% sampling** - Configure: `Sampler.traceIdRatioBased(0.1)`
4. **PII in spans** - Never log email, phone, sensitive data in span attributes

## Important

5. **Wrong http.route** - Use template `/api/orders/{id}` not actual path
6. **Blocking coroutines** - Never use `runBlocking` in instrumentation
7. **Unbounded tags** - Don't put full SQL queries in tags

## Performance

8. **Coroutine context loss** - Ensure trace context propagates across suspend functions
9. **String templates** - Use lazy logging: `logger.info { "msg $value" }`
10. **N+1 detection** - Instrument Exposed/jOOQ eager loading
