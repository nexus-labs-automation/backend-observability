# Jaeger Setup Guide

Open-source distributed tracing system, originally developed by Uber.

## Quick Start

### Docker Compose (All-in-One)

```yaml
# docker-compose.yml
version: '3.8'
services:
  jaeger:
    image: jaegertracing/all-in-one:1.52
    environment:
      - COLLECTOR_OTLP_ENABLED=true
    ports:
      - "16686:16686"  # UI
      - "4317:4317"    # OTLP gRPC
      - "4318:4318"    # OTLP HTTP
      - "14250:14250"  # gRPC
      - "14268:14268"  # HTTP thrift
      - "6831:6831/udp" # UDP thrift compact
```

### Production Setup (Elasticsearch Backend)

```yaml
version: '3.8'
services:
  jaeger-collector:
    image: jaegertracing/jaeger-collector:1.52
    environment:
      - SPAN_STORAGE_TYPE=elasticsearch
      - ES_SERVER_URLS=http://elasticsearch:9200
      - COLLECTOR_OTLP_ENABLED=true
    ports:
      - "14250:14250"
      - "4317:4317"
      - "4318:4318"

  jaeger-query:
    image: jaegertracing/jaeger-query:1.52
    environment:
      - SPAN_STORAGE_TYPE=elasticsearch
      - ES_SERVER_URLS=http://elasticsearch:9200
    ports:
      - "16686:16686"

  elasticsearch:
    image: elasticsearch:8.11.1
    environment:
      - discovery.type=single-node
      - xpack.security.enabled=false
    volumes:
      - es_data:/usr/share/elasticsearch/data

volumes:
  es_data:
```

## SDK Integration

### Go with OpenTelemetry

```go
import (
    "go.opentelemetry.io/otel"
    "go.opentelemetry.io/otel/exporters/otlp/otlptrace/otlptracegrpc"
    "go.opentelemetry.io/otel/sdk/resource"
    sdktrace "go.opentelemetry.io/otel/sdk/trace"
    semconv "go.opentelemetry.io/otel/semconv/v1.21.0"
)

func initTracer() (*sdktrace.TracerProvider, error) {
    ctx := context.Background()

    exporter, err := otlptracegrpc.New(ctx,
        otlptracegrpc.WithEndpoint("localhost:4317"),
        otlptracegrpc.WithInsecure(),
    )
    if err != nil {
        return nil, err
    }

    res, _ := resource.New(ctx,
        resource.WithAttributes(
            semconv.ServiceName("my-service"),
            semconv.ServiceVersion("1.0.0"),
        ),
    )

    tp := sdktrace.NewTracerProvider(
        sdktrace.WithBatcher(exporter),
        sdktrace.WithResource(res),
        sdktrace.WithSampler(sdktrace.ParentBased(
            sdktrace.TraceIDRatioBased(0.1),
        )),
    )

    otel.SetTracerProvider(tp)
    return tp, nil
}
```

### Go with Native Jaeger Client

```go
import (
    "github.com/uber/jaeger-client-go"
    jaegercfg "github.com/uber/jaeger-client-go/config"
)

func initJaeger(service string) (opentracing.Tracer, io.Closer, error) {
    cfg := jaegercfg.Configuration{
        ServiceName: service,
        Sampler: &jaegercfg.SamplerConfig{
            Type:  jaeger.SamplerTypeConst,
            Param: 1,
        },
        Reporter: &jaegercfg.ReporterConfig{
            LogSpans:           true,
            LocalAgentHostPort: "localhost:6831",
        },
    }

    tracer, closer, err := cfg.NewTracer(
        jaegercfg.Logger(jaeger.StdLogger),
    )

    opentracing.SetGlobalTracer(tracer)
    return tracer, closer, err
}
```

### Python

```python
from opentelemetry import trace
from opentelemetry.sdk.trace import TracerProvider
from opentelemetry.sdk.trace.export import BatchSpanProcessor
from opentelemetry.exporter.otlp.proto.grpc.trace_exporter import OTLPSpanExporter
from opentelemetry.sdk.resources import Resource, SERVICE_NAME

resource = Resource(attributes={SERVICE_NAME: "my-service"})
provider = TracerProvider(resource=resource)

exporter = OTLPSpanExporter(
    endpoint="localhost:4317",
    insecure=True,
)

provider.add_span_processor(BatchSpanProcessor(exporter))
trace.set_tracer_provider(provider)
```

### Node.js

```typescript
import { NodeSDK } from '@opentelemetry/sdk-node';
import { OTLPTraceExporter } from '@opentelemetry/exporter-trace-otlp-grpc';
import { Resource } from '@opentelemetry/resources';
import { SemanticResourceAttributes } from '@opentelemetry/semantic-conventions';

const sdk = new NodeSDK({
  resource: new Resource({
    [SemanticResourceAttributes.SERVICE_NAME]: 'my-service',
  }),
  traceExporter: new OTLPTraceExporter({
    url: 'http://localhost:4317',
  }),
});

sdk.start();
```

## Sampling Strategies

### Head-Based Sampling

```yaml
# jaeger-agent config
sampling:
  strategies:
    - type: service
      service: my-service
      param: 0.1  # 10%

    - type: service
      service: payment-service
      param: 1.0  # 100% for critical services
```

### Adaptive Sampling

```yaml
# jaeger-collector config
sampling:
  default_strategy:
    type: probabilistic
    param: 0.1

  per_operation_strategies:
    - service: my-service
      default:
        type: probabilistic
        param: 0.1
      operation_strategies:
        - operation: "POST /api/checkout"
          type: probabilistic
          param: 1.0  # 100% for checkout
```

### Remote Sampling

```go
// Configure client to fetch sampling config from Jaeger
cfg := jaegercfg.Configuration{
    Sampler: &jaegercfg.SamplerConfig{
        Type:                    jaeger.SamplerTypeRemote,
        Param:                   0.1,
        SamplingServerURL:       "http://jaeger-agent:5778/sampling",
        SamplingRefreshInterval: 60 * time.Second,
    },
}
```

## Span Tags and Logs

### Standard Tags

```go
span.SetTag("http.method", "POST")
span.SetTag("http.url", "/api/orders")
span.SetTag("http.status_code", 200)
span.SetTag("error", true)
span.SetTag("user.id", userID)
span.SetTag("order.id", orderID)
```

### Span Logs

```go
span.LogFields(
    log.String("event", "order_created"),
    log.String("order_id", orderID),
    log.Int("items_count", len(items)),
)

// Error logging
span.LogFields(
    log.String("event", "error"),
    log.String("error.kind", "database"),
    log.String("message", err.Error()),
)
```

## Jaeger UI Features

### Search

Query traces by:
- Service name
- Operation name
- Tags (e.g., `http.status_code=500`)
- Duration (min/max)
- Time range

### Compare

Compare two traces side-by-side to identify differences.

### Dependencies

View service dependency graph generated from traces.

### Deep Dependency Graph

Analyze transitive dependencies between services.

## Kubernetes Deployment

### Jaeger Operator

```yaml
# Install operator
kubectl create namespace observability
kubectl create -f https://github.com/jaegertracing/jaeger-operator/releases/download/v1.52.0/jaeger-operator.yaml -n observability

# Create Jaeger instance
apiVersion: jaegertracing.io/v1
kind: Jaeger
metadata:
  name: jaeger
  namespace: observability
spec:
  strategy: production
  storage:
    type: elasticsearch
    options:
      es:
        server-urls: http://elasticsearch:9200
  collector:
    maxReplicas: 5
    resources:
      limits:
        cpu: 500m
        memory: 512Mi
  query:
    replicas: 2
```

### Sidecar Injection

```yaml
apiVersion: apps/v1
kind: Deployment
metadata:
  annotations:
    sidecar.jaegertracing.io/inject: "true"
spec:
  template:
    metadata:
      annotations:
        sidecar.jaegertracing.io/inject: "true"
```

## Query Examples

### API Queries

```bash
# Get services
curl http://localhost:16686/api/services

# Get operations for a service
curl http://localhost:16686/api/services/my-service/operations

# Search traces
curl "http://localhost:16686/api/traces?service=my-service&limit=20"

# Get trace by ID
curl http://localhost:16686/api/traces/{traceID}

# Get dependencies
curl http://localhost:16686/api/dependencies?endTs=$(date +%s)000
```

## Integration with Grafana

```yaml
# Grafana data source
apiVersion: 1
datasources:
  - name: Jaeger
    type: jaeger
    access: proxy
    url: http://jaeger-query:16686
    jsonData:
      tracesToLogs:
        datasourceUid: loki
        tags: ['job', 'instance']
```

## Best Practices

### 1. Use Meaningful Operation Names
```go
// BAD
span := tracer.StartSpan("span1")

// GOOD
span := tracer.StartSpan("POST /api/orders")
```

### 2. Add Business Context
```go
span.SetTag("user.tier", "premium")
span.SetTag("order.total", total)
span.SetTag("experiment.variant", variant)
```

### 3. Configure Appropriate Sampling
- 100% for low-traffic critical paths
- 1-10% for high-traffic services
- Use adaptive sampling for dynamic adjustment

### 4. Set Span Kind
```go
span, ctx := tracer.Start(ctx, "kafka.consume",
    trace.WithSpanKind(trace.SpanKindConsumer),
)
```

### 5. Propagate Context
Always propagate trace context across service boundaries.

## Related

- `../opentelemetry/README.md` - OTel integration
- `../grafana/README.md` - Grafana integration
- `../../patterns/distributed-tracing.md` - Tracing patterns
