# Datadog Setup Guide

Comprehensive observability platform with APM, metrics, logs, and more.

## Quick Start

### Agent Installation

```bash
# Docker
docker run -d --name datadog-agent \
  -e DD_API_KEY=<YOUR_API_KEY> \
  -e DD_SITE="datadoghq.com" \
  -e DD_APM_ENABLED=true \
  -e DD_APM_NON_LOCAL_TRAFFIC=true \
  -e DD_LOGS_ENABLED=true \
  -e DD_LOGS_CONFIG_CONTAINER_COLLECT_ALL=true \
  -v /var/run/docker.sock:/var/run/docker.sock:ro \
  -v /proc/:/host/proc/:ro \
  -v /sys/fs/cgroup/:/host/sys/fs/cgroup:ro \
  -p 8126:8126 \
  -p 8125:8125/udp \
  gcr.io/datadoghq/agent:7

# Kubernetes via Helm
helm repo add datadog https://helm.datadoghq.com
helm install datadog-agent datadog/datadog \
  --set datadog.apiKey=<YOUR_API_KEY> \
  --set datadog.apm.enabled=true \
  --set datadog.logs.enabled=true
```

### Environment Variables

```bash
# Required
export DD_API_KEY="<your-api-key>"
export DD_SITE="datadoghq.com"  # or datadoghq.eu, etc.

# Service identification
export DD_SERVICE="my-service"
export DD_ENV="production"
export DD_VERSION="1.0.0"

# Tracing
export DD_TRACE_ENABLED=true
export DD_TRACE_AGENT_URL="http://localhost:8126"
export DD_TRACE_SAMPLE_RATE=0.1  # 10%

# Logs
export DD_LOGS_INJECTION=true

# Profiling
export DD_PROFILING_ENABLED=true
```

## Language Setup

### Go

```go
import (
    "gopkg.in/DataDog/dd-trace-go.v1/ddtrace/tracer"
    "gopkg.in/DataDog/dd-trace-go.v1/profiler"
)

func main() {
    // Start tracer
    tracer.Start(
        tracer.WithService("my-service"),
        tracer.WithEnv("production"),
        tracer.WithServiceVersion("1.0.0"),
        tracer.WithAgentAddr("localhost:8126"),
        tracer.WithGlobalTag("team", "platform"),
        tracer.WithSamplingRules([]tracer.SamplingRule{
            // Sample all errors
            {Service: "*", Name: "*", Rate: 1.0, Tags: map[string]string{"error": "true"}},
            // Sample 10% of everything else
            {Service: "*", Name: "*", Rate: 0.1},
        }),
    )
    defer tracer.Stop()

    // Start profiler
    err := profiler.Start(
        profiler.WithService("my-service"),
        profiler.WithEnv("production"),
        profiler.WithVersion("1.0.0"),
        profiler.WithProfileTypes(
            profiler.CPUProfile,
            profiler.HeapProfile,
            profiler.BlockProfile,
            profiler.MutexProfile,
            profiler.GoroutineProfile,
        ),
    )
    if err != nil {
        log.Fatal(err)
    }
    defer profiler.Stop()
}
```

#### HTTP Middleware

```go
import (
    "github.com/go-chi/chi/v5"
    chitrace "gopkg.in/DataDog/dd-trace-go.v1/contrib/go-chi/chi.v5"
)

func main() {
    r := chi.NewRouter()
    r.Use(chitrace.Middleware(
        chitrace.WithServiceName("my-service"),
    ))
}
```

### Python

```python
from ddtrace import tracer, patch_all
from ddtrace.profiling import Profiler

# Auto-instrument common libraries
patch_all()

# Configure tracer
tracer.configure(
    hostname='localhost',
    port=8126,
    service='my-service',
    env='production',
    version='1.0.0',
)

# Start profiler
profiler = Profiler()
profiler.start()
```

#### FastAPI

```python
from ddtrace.contrib.fastapi import TraceMiddleware

app = FastAPI()
app.add_middleware(TraceMiddleware, service="my-service")
```

### Node.js

```typescript
// tracing.ts - Import first!
import tracer from 'dd-trace';

tracer.init({
  service: 'my-service',
  env: process.env.NODE_ENV || 'development',
  version: '1.0.0',
  hostname: 'localhost',
  port: 8126,
  sampleRate: 0.1,
  logInjection: true,
  profiling: true,
  runtimeMetrics: true,
});

export default tracer;
```

### Java

```java
// Add JVM args
// -javaagent:/path/to/dd-java-agent.jar
// -Ddd.service=my-service
// -Ddd.env=production
// -Ddd.version=1.0.0
// -Ddd.profiling.enabled=true

// Or programmatically
import datadog.trace.api.GlobalTracer;
import datadog.trace.api.Tracer;

Tracer tracer = GlobalTracer.get();
```

## Custom Instrumentation

### Custom Spans

```go
// Go
span, ctx := tracer.StartSpanFromContext(ctx, "process.order",
    tracer.Tag("order.id", orderID),
    tracer.Tag("order.total", total),
)
defer span.Finish()

if err != nil {
    span.SetTag("error", true)
    span.SetTag("error.message", err.Error())
}
```

```python
# Python
with tracer.trace("process.order") as span:
    span.set_tag("order.id", order_id)
    span.set_tag("order.total", total)
    # Process order
```

```typescript
// Node.js
const span = tracer.startSpan('process.order');
span.setTag('order.id', orderId);
span.setTag('order.total', total);
try {
  // Process order
} finally {
  span.finish();
}
```

### Custom Metrics

```go
// Go - DogStatsD
import "github.com/DataDog/datadog-go/v5/statsd"

client, _ := statsd.New("127.0.0.1:8125")

// Counter
client.Incr("orders.created", []string{"region:us-east"}, 1)

// Gauge
client.Gauge("queue.depth", float64(depth), []string{"queue:orders"}, 1)

// Histogram
client.Histogram("order.processing_time", duration.Seconds(), nil, 1)
```

```python
# Python
from datadog import statsd

statsd.increment('orders.created', tags=['region:us-east'])
statsd.gauge('queue.depth', depth, tags=['queue:orders'])
statsd.histogram('order.processing_time', duration)
```

## Log Correlation

### Go with Logrus

```go
import (
    log "github.com/sirupsen/logrus"
    "gopkg.in/DataDog/dd-trace-go.v1/ddtrace/tracer"
)

func init() {
    log.SetFormatter(&log.JSONFormatter{})
}

func handler(ctx context.Context) {
    span, _ := tracer.SpanFromContext(ctx)

    log.WithFields(log.Fields{
        "dd.trace_id": span.Context().TraceID(),
        "dd.span_id":  span.Context().SpanID(),
        "dd.service":  "my-service",
        "dd.env":      "production",
        "dd.version":  "1.0.0",
    }).Info("Processing request")
}
```

### Python with structlog

```python
import structlog
from ddtrace import tracer

def add_datadog_context(logger, method_name, event_dict):
    span = tracer.current_span()
    if span:
        event_dict['dd.trace_id'] = span.trace_id
        event_dict['dd.span_id'] = span.span_id
    event_dict['dd.service'] = 'my-service'
    return event_dict

structlog.configure(processors=[add_datadog_context, ...])
```

## Unified Service Tagging

Always use these three tags consistently:

```yaml
# All services, metrics, and logs should have:
env: production      # Environment
service: my-service  # Service name
version: 1.0.0       # Service version
```

This enables:
- Service Catalog
- Deployment Tracking
- Error Tracking correlation
- Log to trace correlation

## Dashboards

### Service Dashboard Template

```json
{
  "widgets": [
    {
      "definition": {
        "title": "Request Rate",
        "type": "timeseries",
        "requests": [{
          "q": "sum:trace.http.request.hits{service:my-service}.as_rate()"
        }]
      }
    },
    {
      "definition": {
        "title": "Error Rate",
        "type": "timeseries",
        "requests": [{
          "q": "sum:trace.http.request.errors{service:my-service}.as_rate() / sum:trace.http.request.hits{service:my-service}.as_rate() * 100"
        }]
      }
    },
    {
      "definition": {
        "title": "Latency (p95)",
        "type": "timeseries",
        "requests": [{
          "q": "p95:trace.http.request{service:my-service}"
        }]
      }
    }
  ]
}
```

## Monitors

### Error Rate Monitor

```yaml
name: "[Service] High Error Rate"
type: metric alert
query: |
  sum(last_5m):sum:trace.http.request.errors{service:my-service}.as_rate()
  / sum:trace.http.request.hits{service:my-service}.as_rate() * 100 > 1
message: |
  Error rate for my-service is {{value}}%

  Current error rate is above 1% threshold.

  View traces: https://app.datadoghq.com/apm/traces?query=service:my-service%20status:error
tags:
  - service:my-service
  - team:platform
options:
  thresholds:
    critical: 1
    warning: 0.5
```

### Latency Monitor

```yaml
name: "[Service] High Latency"
type: metric alert
query: |
  avg(last_5m):p95:trace.http.request{service:my-service} > 500000000
message: |
  p95 latency for my-service is {{value}}ms

  View slow traces: https://app.datadoghq.com/apm/traces?query=service:my-service%20duration:>500ms
options:
  thresholds:
    critical: 500000000  # 500ms in nanoseconds
    warning: 200000000   # 200ms
```

## OpenTelemetry Integration

Datadog can receive OpenTelemetry data:

```yaml
# otel-collector-config.yaml
exporters:
  datadog:
    api:
      key: ${DD_API_KEY}
      site: datadoghq.com

service:
  pipelines:
    traces:
      receivers: [otlp]
      processors: [batch]
      exporters: [datadog]
```

Or send directly from OTel SDK:

```bash
export OTEL_EXPORTER_OTLP_ENDPOINT="http://localhost:4317"
# Datadog Agent listens on 4317 when DD_OTLP_CONFIG_RECEIVER_PROTOCOLS_GRPC_ENDPOINT is set
```

## Best Practices

### 1. Use Unified Service Tagging
Always set `env`, `service`, and `version` tags.

### 2. Enable Log Injection
Automatically correlate logs with traces.

### 3. Configure Sampling
Use rules to keep important traces while sampling the rest.

### 4. Use Service Catalog
Document services with ownership and dependencies.

### 5. Set Up SLOs
Use Datadog SLOs based on APM metrics.

## Related

- `../opentelemetry/README.md` - OTel integration
- `../../methodology/four-golden-signals.md` - What to monitor
- `../../platforms/go/README.md` - Go-specific setup
