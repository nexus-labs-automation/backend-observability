# .NET Observability Anti-Patterns

## Critical (Must Fix)

1. **High cardinality tags** - Never use user_id, request_id, UUIDs as metric tag values
2. **Missing trace context** - Always: `Propagators.DefaultTextMapPropagator.Inject(...)`
3. **100% sampling** - Configure: `new TraceIdRatioBasedSampler(0.1)`
4. **PII in spans** - Never log email, phone, sensitive data in Activity tags

## Important

5. **Wrong http.route** - Use template `/api/orders/{id}`, use `HttpContext.GetRouteData()`
6. **Blocking async** - Never use `.Result` or `.Wait()`, always await
7. **Unbounded tags** - Don't put full SQL queries in tags

## Performance

8. **Synchronous logging** - Use async sinks: `Serilog.Sinks.Async`
9. **IDisposable leaks** - Always dispose Activity/ActivitySource, use `using`
10. **N+1 detection** - Instrument EF Core Include()/ThenInclude()
