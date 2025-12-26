# Node.js Observability Anti-Patterns

## Critical (Must Fix)

1. **High cardinality labels** - Never use user_id, request_id, UUIDs as metric labels
2. **Missing trace context** - Always: `propagation.inject(context.active(), headers)`
3. **100% sampling** - Configure: `new TraceIdRatioBasedSampler(0.1)`
4. **PII in spans** - Never log email, phone, sensitive data in span attributes

## Important

5. **Wrong http.route** - Use `req.route.path` template, not `req.url`
6. **Blocking event loop** - Use async exporters, never block
7. **Unbounded labels** - Don't put full SQL queries or URLs in labels

## Performance

8. **Template literals in logs** - Use pino/winston structured logging
9. **Memory leaks** - Clean up spans in finally blocks
10. **Batch middleware** - For bulk Prisma/TypeORM queries, avoid per-query spans
