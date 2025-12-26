# Telemetry SDK Detection

## SDK Import Patterns

| Vendor | Go | Python | Node.js | Java/Kotlin | Rust | .NET |
|--------|-----|--------|---------|-------------|------|------|
| OpenTelemetry | `go.opentelemetry.io/otel` | `opentelemetry-api` | `@opentelemetry/api` | `io.opentelemetry` | `opentelemetry` | `OpenTelemetry` |
| Datadog | `gopkg.in/DataDog/dd-trace-go` | `ddtrace` | `dd-trace` | `com.datadoghq` | - | `Datadog.Trace` |
| New Relic | `github.com/newrelic/go-agent` | `newrelic` | `newrelic` | `com.newrelic` | - | `NewRelic.Agent` |
| Prometheus | `github.com/prometheus/client_golang` | `prometheus_client` | `prom-client` | `io.prometheus` | `prometheus` | `prometheus-net` |
| Jaeger | `github.com/jaegertracing/jaeger-client-go` | `jaeger-client` | `jaeger-client` | `io.jaegertracing` | `jaeger` | - |
| Honeycomb | `github.com/honeycombio/beeline-go` | `honeycomb-beeline` | `honeycomb-beeline` | `io.honeycomb` | - | - |
| Sentry | `github.com/getsentry/sentry-go` | `sentry-sdk` | `@sentry/node` | `io.sentry` | `sentry` | `Sentry` |

## Search Patterns

### Tracing
```
StartSpan|startSpan|start_span|Tracer|tracer|@Trace|WithSpan
```

### Metrics
```
Counter|Histogram|Gauge|RecordMetric|prometheus|metrics
```

### Logging
```
logger\.(info|error|warn)|log\.(Info|Error|Warn)|slog\.|structlog|pino
```

### Context Propagation
```
propagation|context\.Context|WithContext|traceparent|TraceContext
```

## Initialization Patterns

### Go
```go
// OTel
otel.SetTracerProvider(tp)
otel.SetTextMapPropagator(propagation.TraceContext{})

// Datadog
tracer.Start(tracer.WithAgentAddr(...))
```

### Python
```python
# OTel
TracerProvider().add_span_processor(...)
trace.set_tracer_provider(provider)

# Datadog
from ddtrace import patch_all
patch_all()
```

### Node.js
```typescript
// OTel
const sdk = new NodeSDK({ instrumentations: [...] });
sdk.start();

// Datadog
const tracer = require('dd-trace').init();
```
