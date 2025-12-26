# OpenTelemetry Setup Guide

OpenTelemetry is the vendor-neutral standard for observability. Use it to avoid lock-in and enable multi-vendor strategies.

## Overview

OpenTelemetry provides:
- **Traces** - Distributed request tracing
- **Metrics** - Counters, gauges, histograms
- **Logs** - Structured logging with trace correlation

## Architecture

```
┌─────────────────────────────────────────────────────────────────┐
│                         Your Application                         │
│  ┌─────────────┐  ┌─────────────┐  ┌─────────────────────────┐  │
│  │   Tracer    │  │   Meter     │  │   Logger                │  │
│  └──────┬──────┘  └──────┬──────┘  └───────────┬─────────────┘  │
│         │                │                      │                │
│         └────────────────┼──────────────────────┘                │
│                          ▼                                       │
│              ┌───────────────────────┐                          │
│              │    OTel SDK           │                          │
│              │  (Processors, etc.)   │                          │
│              └───────────┬───────────┘                          │
└──────────────────────────┼──────────────────────────────────────┘
                           ▼
               ┌───────────────────────┐
               │   OTel Collector      │
               │   (Optional)          │
               └───────────┬───────────┘
                           ▼
        ┌──────────────────┼──────────────────┐
        ▼                  ▼                  ▼
   ┌─────────┐       ┌─────────┐       ┌─────────┐
   │ Jaeger  │       │ Datadog │       │Prometheus│
   └─────────┘       └─────────┘       └─────────┘
```

## Collector Setup

### Docker Compose

```yaml
# docker-compose.yml
version: '3.8'
services:
  otel-collector:
    image: otel/opentelemetry-collector-contrib:0.91.0
    command: ["--config=/etc/otel-collector-config.yaml"]
    volumes:
      - ./otel-collector-config.yaml:/etc/otel-collector-config.yaml
    ports:
      - "4317:4317"   # OTLP gRPC
      - "4318:4318"   # OTLP HTTP
      - "8888:8888"   # Prometheus metrics (collector)
      - "8889:8889"   # Prometheus exporter
      - "13133:13133" # Health check
```

### Collector Configuration

```yaml
# otel-collector-config.yaml
receivers:
  otlp:
    protocols:
      grpc:
        endpoint: 0.0.0.0:4317
      http:
        endpoint: 0.0.0.0:4318

processors:
  batch:
    timeout: 1s
    send_batch_size: 1024

  memory_limiter:
    check_interval: 1s
    limit_mib: 1000
    spike_limit_mib: 200

  # Add resource attributes
  resource:
    attributes:
      - key: environment
        value: production
        action: upsert

  # Tail-based sampling (for traces)
  tail_sampling:
    decision_wait: 10s
    policies:
      - name: errors
        type: status_code
        status_code: {status_codes: [ERROR]}
      - name: slow
        type: latency
        latency: {threshold_ms: 1000}
      - name: probabilistic
        type: probabilistic
        probabilistic: {sampling_percentage: 10}

exporters:
  # Jaeger
  jaeger:
    endpoint: jaeger:14250
    tls:
      insecure: true

  # Prometheus
  prometheus:
    endpoint: "0.0.0.0:8889"
    namespace: app

  # OTLP (to another collector or backend)
  otlp:
    endpoint: "tempo:4317"
    tls:
      insecure: true

  # Logging (for debugging)
  logging:
    loglevel: debug

service:
  pipelines:
    traces:
      receivers: [otlp]
      processors: [memory_limiter, batch, tail_sampling]
      exporters: [jaeger, otlp]

    metrics:
      receivers: [otlp]
      processors: [memory_limiter, batch]
      exporters: [prometheus]

    logs:
      receivers: [otlp]
      processors: [memory_limiter, batch]
      exporters: [logging]

  extensions: [health_check]
  telemetry:
    logs:
      level: info
```

## SDK Configuration

### Environment Variables (Universal)

```bash
# Exporter endpoint
export OTEL_EXPORTER_OTLP_ENDPOINT="http://localhost:4317"
export OTEL_EXPORTER_OTLP_PROTOCOL="grpc"  # or "http/protobuf"

# Service identification
export OTEL_SERVICE_NAME="my-service"
export OTEL_RESOURCE_ATTRIBUTES="deployment.environment=production,service.version=1.0.0"

# Sampling
export OTEL_TRACES_SAMPLER="parentbased_traceidratio"
export OTEL_TRACES_SAMPLER_ARG="0.1"  # 10%

# Propagation
export OTEL_PROPAGATORS="tracecontext,baggage"

# Batch settings
export OTEL_BSP_MAX_QUEUE_SIZE="2048"
export OTEL_BSP_SCHEDULE_DELAY="5000"
export OTEL_BSP_MAX_EXPORT_BATCH_SIZE="512"
```

## Context Propagation

### W3C Trace Context (Default)

Headers propagated:
- `traceparent`: `00-{trace-id}-{span-id}-{flags}`
- `tracestate`: vendor-specific data

### Injecting Context (Outgoing Requests)

```go
// Go
import "go.opentelemetry.io/otel/propagation"

req, _ := http.NewRequestWithContext(ctx, "GET", url, nil)
otel.GetTextMapPropagator().Inject(ctx, propagation.HeaderCarrier(req.Header))
```

```python
# Python
from opentelemetry.propagate import inject
headers = {}
inject(headers)
requests.get(url, headers=headers)
```

```typescript
// Node.js
import { propagation, context } from '@opentelemetry/api';
const headers = {};
propagation.inject(context.active(), headers);
fetch(url, { headers });
```

### Extracting Context (Incoming Requests)

```go
// Go
ctx := otel.GetTextMapPropagator().Extract(r.Context(), propagation.HeaderCarrier(r.Header))
```

```python
# Python
from opentelemetry.propagate import extract
ctx = extract(request.headers)
```

```typescript
// Node.js
const ctx = propagation.extract(context.active(), req.headers);
```

## Semantic Conventions

Use standard attribute names for interoperability:

### HTTP
```
http.method = "GET"
http.route = "/api/orders/{id}"
http.status_code = 200
http.url = "https://example.com/api/orders/123"
http.request_content_length = 1024
```

### Database
```
db.system = "postgresql"
db.name = "orders"
db.operation = "SELECT"
db.statement = "SELECT * FROM orders WHERE id = ?"
db.sql.table = "orders"
```

### Messaging
```
messaging.system = "kafka"
messaging.destination = "orders"
messaging.operation = "publish"
messaging.message_id = "abc123"
```

### Errors
```
exception.type = "ValidationError"
exception.message = "Invalid email format"
exception.stacktrace = "..."
```

## Best Practices

### 1. Use Batch Processors

```go
// Go
tp := sdktrace.NewTracerProvider(
    sdktrace.WithBatcher(exporter,
        sdktrace.WithBatchTimeout(5*time.Second),
        sdktrace.WithMaxExportBatchSize(512),
        sdktrace.WithMaxQueueSize(2048),
    ),
)
```

### 2. Configure Sampling

```yaml
# Production: Sample 10% of traces, but keep all errors
processors:
  tail_sampling:
    policies:
      - name: errors-always
        type: status_code
        status_code: {status_codes: [ERROR]}
      - name: sample-rest
        type: probabilistic
        probabilistic: {sampling_percentage: 10}
```

### 3. Resource Detection

```go
// Go - Auto-detect environment
resource, _ := resource.New(ctx,
    resource.WithFromEnv(),
    resource.WithProcess(),
    resource.WithOS(),
    resource.WithContainer(),
    resource.WithHost(),
)
```

### 4. Graceful Shutdown

```go
// Go
ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
defer cancel()
if err := tp.Shutdown(ctx); err != nil {
    log.Printf("Error shutting down tracer provider: %v", err)
}
```

## Debugging

### Enable Debug Logging

```bash
export OTEL_LOG_LEVEL=debug
```

### Use Console Exporter

```go
// Go - For development
exporter, _ := stdouttrace.New(stdouttrace.WithPrettyPrint())
```

### Check Collector Health

```bash
curl http://localhost:13133/health
```

## Migration Path

1. **Start with auto-instrumentation** - Get immediate value
2. **Add custom spans** - For business-critical operations
3. **Configure sampling** - Reduce costs in production
4. **Add custom metrics** - For domain-specific monitoring
5. **Integrate logs** - Correlate with trace context

## Related

- `../datadog/README.md` - Datadog as OTel backend
- `../grafana/README.md` - Grafana stack with OTel
- `../../methodology/four-golden-signals.md` - What to instrument
