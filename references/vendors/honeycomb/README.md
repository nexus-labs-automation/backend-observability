# Honeycomb Setup Guide

Event-driven observability platform optimized for high-cardinality data and complex distributed systems.

## Philosophy

Honeycomb differs from traditional APM:
- **High cardinality is encouraged** - Use user IDs, request IDs, build IDs
- **Events, not metrics** - Store individual events, query later
- **BubbleUp** - AI-powered anomaly detection
- **SLOs built-in** - First-class SLO support

## Quick Start

### Environment Variables

```bash
export HONEYCOMB_API_KEY="<your-api-key>"
export HONEYCOMB_DATASET="my-service"  # or use OTEL_SERVICE_NAME
export OTEL_EXPORTER_OTLP_ENDPOINT="https://api.honeycomb.io"
export OTEL_EXPORTER_OTLP_HEADERS="x-honeycomb-team=${HONEYCOMB_API_KEY}"
```

## OpenTelemetry Setup (Recommended)

Honeycomb natively supports OpenTelemetry:

### Go

```go
import (
    "go.opentelemetry.io/otel"
    "go.opentelemetry.io/otel/exporters/otlp/otlptrace/otlptracegrpc"
    "go.opentelemetry.io/otel/sdk/resource"
    sdktrace "go.opentelemetry.io/otel/sdk/trace"
    semconv "go.opentelemetry.io/otel/semconv/v1.21.0"
    "google.golang.org/grpc/credentials"
)

func initTracer() (*sdktrace.TracerProvider, error) {
    ctx := context.Background()

    exporter, err := otlptracegrpc.New(ctx,
        otlptracegrpc.WithEndpoint("api.honeycomb.io:443"),
        otlptracegrpc.WithHeaders(map[string]string{
            "x-honeycomb-team": os.Getenv("HONEYCOMB_API_KEY"),
        }),
        otlptracegrpc.WithTLSCredentials(credentials.NewClientTLSFromCert(nil, "")),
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

    // Note: Honeycomb recommends 100% sampling and using their sampling
    tp := sdktrace.NewTracerProvider(
        sdktrace.WithBatcher(exporter),
        sdktrace.WithResource(res),
        // Don't sample client-side for Honeycomb - let them handle it
        sdktrace.WithSampler(sdktrace.AlwaysSample()),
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

resource = Resource(attributes={SERVICE_NAME: "my-service"})

provider = TracerProvider(resource=resource)

exporter = OTLPSpanExporter(
    endpoint="https://api.honeycomb.io:443",
    headers={"x-honeycomb-team": os.environ["HONEYCOMB_API_KEY"]},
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
    url: 'https://api.honeycomb.io:443',
    headers: {
      'x-honeycomb-team': process.env.HONEYCOMB_API_KEY,
    },
  }),
});

sdk.start();
```

## Native SDK (Beelines)

### Go Beeline

```go
import "github.com/honeycombio/beeline-go"

func main() {
    beeline.Init(beeline.Config{
        WriteKey:    os.Getenv("HONEYCOMB_API_KEY"),
        Dataset:     "my-service",
        ServiceName: "my-service",
    })
    defer beeline.Close()
}
```

### Python Beeline

```python
import beeline

beeline.init(
    writekey=os.environ['HONEYCOMB_API_KEY'],
    dataset='my-service',
    service_name='my-service',
)
```

## Wide Events

Honeycomb's power comes from wide events. Add as much context as possible:

```go
func handleOrder(ctx context.Context, order Order) {
    span := trace.SpanFromContext(ctx)

    // Add ALL relevant context - high cardinality is fine!
    span.SetAttributes(
        // User context
        attribute.String("user.id", order.UserID),
        attribute.String("user.email_domain", emailDomain(order.Email)),
        attribute.String("user.tier", order.UserTier),
        attribute.Int("user.order_count", order.UserOrderCount),

        // Order context
        attribute.String("order.id", order.ID),
        attribute.Float64("order.total", order.Total),
        attribute.Int("order.items_count", len(order.Items)),
        attribute.String("order.currency", order.Currency),
        attribute.String("order.payment_method", order.PaymentMethod),

        // Product context
        attribute.StringSlice("order.categories", order.Categories),
        attribute.String("order.highest_value_item", order.HighestValueItem),

        // Technical context
        attribute.String("build.id", buildID),
        attribute.String("feature.flags", strings.Join(featureFlags, ",")),
        attribute.String("request.id", requestID),

        // Business context
        attribute.Bool("order.is_first_purchase", order.IsFirstPurchase),
        attribute.Bool("order.used_promo", order.UsedPromo),
        attribute.String("order.promo_code", order.PromoCode),
    )
}
```

## Derived Columns

Create derived columns in Honeycomb UI for analysis:

```
# Duration in milliseconds
duration_ms = duration_ms

# Error indicator
is_error = IF(status_code >= 500, 1, 0)

# Latency bucket
latency_bucket = IF(duration_ms < 100, "fast",
                 IF(duration_ms < 500, "normal",
                 IF(duration_ms < 1000, "slow", "very_slow")))

# User segment
user_segment = IF(user.tier == "enterprise", "enterprise",
               IF(user.order_count > 10, "power_user", "standard"))
```

## Queries

### Service Health

```
# Error rate by endpoint
VISUALIZE COUNT
WHERE status_code >= 500
GROUP BY http.route
```

### Latency Analysis

```
# p95 latency by endpoint
VISUALIZE P95(duration_ms)
GROUP BY http.route
ORDER BY P95(duration_ms) DESC
```

### User Impact

```
# Affected users by error
VISUALIZE COUNT_DISTINCT(user.id)
WHERE status_code >= 500
GROUP BY error.type
```

### Build Comparison

```
# Compare latency between builds
VISUALIZE HEATMAP(duration_ms)
GROUP BY build.id
WHERE service.name = "checkout"
```

## BubbleUp

Use BubbleUp to find what's different about slow/failing requests:

1. Query for problematic traces (e.g., `duration_ms > 1000`)
2. Click "BubbleUp"
3. Honeycomb shows which attributes differ from baseline

Example findings:
- "87% of slow requests have `user.tier = free`"
- "92% of errors have `feature.flags CONTAINS new-checkout`"

## SLOs

### Define SLO

```yaml
# Honeycomb SLO definition
name: "Checkout Availability"
description: "99.9% of checkout requests succeed"
sli:
  alias: "checkout_success"
  type: "count"
  events:
    dataset: "my-service"
    where: "name = 'checkout'"
  good:
    where: "status_code < 500"
target_percentage: 99.9
time_period_days: 30
```

### SLO-Based Alerts

```yaml
alerts:
  - name: "Checkout SLO Burn Rate"
    threshold:
      op: ">"
      value: 10  # 10x burn rate
    frequency: 300  # Check every 5 minutes
    recipients:
      - type: "pagerduty"
        target: "checkout-team"
```

## Markers

Mark deploys and events for correlation:

```bash
# CLI
honeycomb-marker create \
  --api-key $HONEYCOMB_API_KEY \
  --dataset my-service \
  --type deploy \
  --message "Deploy v1.2.3" \
  --url "https://github.com/org/repo/releases/v1.2.3"

# API
curl -X POST https://api.honeycomb.io/1/markers/my-service \
  -H "X-Honeycomb-Team: $HONEYCOMB_API_KEY" \
  -d '{
    "type": "deploy",
    "message": "Deploy v1.2.3",
    "url": "https://github.com/org/repo/releases/v1.2.3"
  }'
```

## Best Practices

### 1. Send Everything
Don't sample on the client side. Honeycomb handles sampling.

### 2. Wide Events
Add 50+ attributes per span. More context = better debugging.

### 3. Use BubbleUp
Let AI find the correlations.

### 4. Define SLOs Early
Built-in SLOs are a key feature.

### 5. Mark Deploys
Correlate issues with changes.

### 6. Use Derived Columns
Pre-compute useful categorizations.

## Honeycomb vs Traditional APM

| Aspect | Traditional APM | Honeycomb |
|--------|-----------------|-----------|
| Cardinality | Avoid high cardinality | Embrace it |
| Sampling | Pre-aggregate | Store events |
| Queries | Pre-defined dashboards | Ad-hoc exploration |
| Cost model | Per host | Per event |
| Best for | Known unknowns | Unknown unknowns |

## Related

- `../opentelemetry/README.md` - OTel setup
- `../../methodology/jtbd-for-backend.md` - What context to add
- `../../patterns/wide-events.md` - Wide event patterns
