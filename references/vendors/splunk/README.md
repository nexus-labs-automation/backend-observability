# Splunk Observability Setup Guide

Enterprise observability platform with APM, infrastructure monitoring, and log analytics.

## Components

- **Splunk APM** - Distributed tracing and application performance
- **Splunk Infrastructure Monitoring** - Metrics and infrastructure
- **Splunk Log Observer** - Log analytics
- **Splunk RUM** - Real user monitoring
- **Splunk Synthetic Monitoring** - Synthetic tests

## Quick Start

### OpenTelemetry Collector (Recommended)

```yaml
# docker-compose.yml
services:
  otel-collector:
    image: quay.io/signalfx/splunk-otel-collector:latest
    environment:
      - SPLUNK_ACCESS_TOKEN=${SPLUNK_ACCESS_TOKEN}
      - SPLUNK_REALM=${SPLUNK_REALM}
      - SPLUNK_CONFIG=/etc/otel/collector/gateway_config.yaml
    volumes:
      - ./otel-config.yaml:/etc/otel/collector/gateway_config.yaml
    ports:
      - "4317:4317"   # OTLP gRPC
      - "4318:4318"   # OTLP HTTP
      - "9943:9943"   # SignalFx
```

### Collector Configuration

```yaml
# otel-config.yaml
receivers:
  otlp:
    protocols:
      grpc:
        endpoint: 0.0.0.0:4317
      http:
        endpoint: 0.0.0.0:4318

  signalfx:
    endpoint: 0.0.0.0:9943

processors:
  batch:
  memory_limiter:
    check_interval: 1s
    limit_mib: 500

  resourcedetection:
    detectors: [system, env, docker]
    override: false

exporters:
  signalfx:
    access_token: "${SPLUNK_ACCESS_TOKEN}"
    realm: "${SPLUNK_REALM}"

  sapm:
    access_token: "${SPLUNK_ACCESS_TOKEN}"
    endpoint: "https://ingest.${SPLUNK_REALM}.signalfx.com/v2/trace"

  splunk_hec:
    token: "${SPLUNK_HEC_TOKEN}"
    endpoint: "https://http-inputs.${SPLUNK_REALM}.signalfx.com/services/collector"
    source: "otel"
    sourcetype: "otel"

service:
  pipelines:
    traces:
      receivers: [otlp]
      processors: [memory_limiter, batch, resourcedetection]
      exporters: [sapm]

    metrics:
      receivers: [otlp, signalfx]
      processors: [memory_limiter, batch]
      exporters: [signalfx]

    logs:
      receivers: [otlp]
      processors: [memory_limiter, batch]
      exporters: [splunk_hec]
```

## Language Instrumentation

### Go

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
            semconv.DeploymentEnvironment("production"),
        ),
    )

    tp := sdktrace.NewTracerProvider(
        sdktrace.WithBatcher(exporter),
        sdktrace.WithResource(res),
        sdktrace.WithSampler(sdktrace.AlwaysSample()), // Splunk handles sampling
    )

    otel.SetTracerProvider(tp)
    return tp, nil
}
```

### Python

```python
from opentelemetry import trace
from opentelemetry.sdk.trace import TracerProvider
from opentelemetry.sdk.trace.export import BatchSpanProcessor
from opentelemetry.exporter.otlp.proto.grpc.trace_exporter import OTLPSpanExporter
from opentelemetry.sdk.resources import Resource, SERVICE_NAME

resource = Resource(attributes={
    SERVICE_NAME: "my-service",
    "deployment.environment": "production",
})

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
    [SemanticResourceAttributes.DEPLOYMENT_ENVIRONMENT]: 'production',
  }),
  traceExporter: new OTLPTraceExporter({
    url: 'http://localhost:4317',
  }),
});

sdk.start();
```

### Java Auto-Instrumentation

```bash
# Download the agent
curl -L https://github.com/signalfx/splunk-otel-java/releases/latest/download/splunk-otel-javaagent.jar -o splunk-otel-javaagent.jar

# Run with agent
java -javaagent:splunk-otel-javaagent.jar \
  -Dotel.service.name=my-service \
  -Dotel.exporter.otlp.endpoint=http://localhost:4317 \
  -jar app.jar
```

## Custom Metrics (SignalFx)

### Go

```go
import (
    "github.com/signalfx/golib/v3/datapoint"
    "github.com/signalfx/golib/v3/sfxclient"
)

func main() {
    client := sfxclient.NewHTTPSink()
    client.AuthToken = os.Getenv("SPLUNK_ACCESS_TOKEN")

    // Send counter
    client.AddDatapoints(context.Background(), []*datapoint.Datapoint{
        sfxclient.Counter("orders.created", map[string]string{
            "service": "my-service",
            "region":  "us-east",
        }, 1),
    })

    // Send gauge
    client.AddDatapoints(context.Background(), []*datapoint.Datapoint{
        sfxclient.Gauge("queue.depth", map[string]string{
            "queue": "orders",
        }, float64(depth)),
    })
}
```

### Python

```python
import signalfx

with signalfx.SignalFx().ingest(os.environ['SPLUNK_ACCESS_TOKEN']) as sfx:
    sfx.send(
        counters=[
            {'metric': 'orders.created', 'value': 1,
             'dimensions': {'service': 'my-service'}}
        ],
        gauges=[
            {'metric': 'queue.depth', 'value': depth,
             'dimensions': {'queue': 'orders'}}
        ]
    )
```

## Log Observer Integration

### Structured Logging Format

```go
type LogEntry struct {
    Timestamp   string            `json:"timestamp"`
    Level       string            `json:"level"`
    Message     string            `json:"message"`
    Service     string            `json:"service"`
    Environment string            `json:"environment"`
    TraceID     string            `json:"trace_id,omitempty"`
    SpanID      string            `json:"span_id,omitempty"`
    Attributes  map[string]string `json:"attributes,omitempty"`
}
```

### HEC (HTTP Event Collector)

```bash
curl -X POST "https://http-inputs.${SPLUNK_REALM}.signalfx.com/services/collector/raw" \
  -H "Authorization: Splunk ${SPLUNK_HEC_TOKEN}" \
  -d '{"event": {"message": "Order created", "service": "my-service"}}'
```

## Detectors (Alerts)

### SignalFlow Alert

```python
# High error rate detector
detect(
    when(
        data('http.server.request.count', filter=filter('sf_error', 'true'))
        / data('http.server.request.count') > 0.05,
        lasting='5m'
    )
).publish('High Error Rate')
```

### Terraform

```hcl
resource "signalfx_detector" "high_error_rate" {
  name = "High Error Rate"

  program_text = <<-EOF
    error_requests = data('http.server.request.count', filter=filter('sf_error', 'true')).sum()
    total_requests = data('http.server.request.count').sum()
    error_rate = error_requests / total_requests

    detect(when(error_rate > 0.05, lasting='5m')).publish('High Error Rate')
  EOF

  rule {
    description   = "Error rate above 5%"
    severity      = "Critical"
    detect_label  = "High Error Rate"
    notifications = ["Email,ops@company.com"]
  }
}
```

## Dashboard Charts

### SignalFlow Queries

```python
# Request rate by endpoint
data('http.server.request.count')
    .sum(by=['http.route'])
    .publish()

# p95 latency
data('http.server.request.duration')
    .percentile(pct=95)
    .publish()

# Error rate
(data('http.server.request.count', filter=filter('sf_error', 'true')).sum()
 / data('http.server.request.count').sum() * 100)
    .publish(label='Error Rate %')
```

## Kubernetes Integration

### Helm Chart

```bash
helm repo add splunk-otel-collector-chart https://signalfx.github.io/splunk-otel-collector-chart

helm install splunk-otel-collector \
  --set="splunkObservability.accessToken=${SPLUNK_ACCESS_TOKEN}" \
  --set="splunkObservability.realm=${SPLUNK_REALM}" \
  --set="clusterName=my-cluster" \
  --set="splunkObservability.logsEnabled=true" \
  splunk-otel-collector-chart/splunk-otel-collector
```

### Values Override

```yaml
# values.yaml
splunkObservability:
  accessToken: ${SPLUNK_ACCESS_TOKEN}
  realm: ${SPLUNK_REALM}
  logsEnabled: true
  profilingEnabled: true

clusterName: my-cluster

agent:
  config:
    processors:
      resource/add_cluster:
        attributes:
          - key: k8s.cluster.name
            value: my-cluster
            action: upsert
```

## APM Features

### Service Map
Automatic service dependency visualization.

### Tag Spotlight
Analyze tag distributions for troubleshooting.

### Trace Analyzer
Query and filter traces with custom dimensions.

### AlwaysOn Profiling
CPU and memory profiling without sampling.

## Best Practices

### 1. Use Resource Attributes
```go
resource.WithAttributes(
    semconv.ServiceName("my-service"),
    semconv.ServiceVersion("1.0.0"),
    semconv.DeploymentEnvironment("production"),
    attribute.String("team", "platform"),
)
```

### 2. Add Business Dimensions
```go
span.SetAttributes(
    attribute.String("customer.tier", "enterprise"),
    attribute.Float64("order.value", orderValue),
    attribute.String("region", region),
)
```

### 3. Enable Profiling
Use AlwaysOn Profiling for production debugging.

### 4. Set Up Service Ownership
Tag services with team ownership for routing.

### 5. Use Tag Spotlight
Leverage automatic tag analysis for troubleshooting.

## Related

- `../opentelemetry/README.md` - OTel integration
- `../../methodology/four-golden-signals.md` - What to monitor
- `../../platforms/go/README.md` - Go-specific setup
