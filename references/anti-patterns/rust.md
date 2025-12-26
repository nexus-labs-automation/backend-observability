# Rust Observability Anti-Patterns

## Critical (Must Fix)

1. **High cardinality labels** - Never use user_id, request_id, UUIDs as metric labels
2. **Missing trace context** - Always: `propagator.inject_context(&context, &mut HeaderInjector(&mut headers))`
3. **100% sampling** - Configure: `Sampler::TraceIdRatioBased(0.1)`
4. **PII in spans** - Never log email, phone, sensitive data in span attributes

## Important

5. **Wrong http.route** - Use MatchedPath extractor in Axum, template not actual path
6. **Blocking tokio** - Use async exporters with `tokio::spawn`
7. **Unbounded labels** - Don't put full SQL queries in labels

## Performance

8. **Unnecessary allocations** - Use `&str` for span attributes, avoid `String::from()` in hot paths
9. **Span lifetime issues** - Use `#[instrument]` macro or proper guards
10. **Tower layer overhead** - Minimize allocations in Layer implementations
