# New Relic Setup Guide

Full-stack observability platform with APM, infrastructure monitoring, and AI-powered insights.

## Quick Start

### Agent Installation

```bash
# Environment variables
export NEW_RELIC_LICENSE_KEY="<your-license-key>"
export NEW_RELIC_APP_NAME="my-service"
export NEW_RELIC_DISTRIBUTED_TRACING_ENABLED=true
export NEW_RELIC_LOG_FORWARDING_ENABLED=true
```

## Language Setup

### Go

```go
import (
    "github.com/newrelic/go-agent/v3/newrelic"
)

func main() {
    app, err := newrelic.NewApplication(
        newrelic.ConfigAppName("my-service"),
        newrelic.ConfigLicense(os.Getenv("NEW_RELIC_LICENSE_KEY")),
        newrelic.ConfigDistributedTracerEnabled(true),
        newrelic.ConfigAppLogForwardingEnabled(true),
    )
    if err != nil {
        log.Fatal(err)
    }

    // HTTP handler wrapping
    http.HandleFunc(newrelic.WrapHandleFunc(app, "/api/orders", ordersHandler))
}

func ordersHandler(w http.ResponseWriter, r *http.Request) {
    txn := newrelic.FromContext(r.Context())
    txn.AddAttribute("order.id", orderID)

    // Create custom segment
    segment := txn.StartSegment("process-payment")
    defer segment.End()

    // Process payment...
}
```

### Python

```python
import newrelic.agent
newrelic.agent.initialize('newrelic.ini')

# Or via environment
# NEW_RELIC_CONFIG_FILE=newrelic.ini python app.py

# FastAPI
from fastapi import FastAPI
app = FastAPI()

@app.middleware("http")
async def newrelic_middleware(request, call_next):
    with newrelic.agent.BackgroundTask(
        newrelic.agent.application(),
        name=f"{request.method} {request.url.path}"
    ):
        response = await call_next(request)
        return response
```

```ini
# newrelic.ini
[newrelic]
license_key = YOUR_LICENSE_KEY
app_name = my-service
distributed_tracing.enabled = true
application_logging.enabled = true
application_logging.forwarding.enabled = true
```

### Node.js

```javascript
// newrelic.js - Must be first require
'use strict';

exports.config = {
  app_name: ['my-service'],
  license_key: process.env.NEW_RELIC_LICENSE_KEY,
  distributed_tracing: {
    enabled: true,
  },
  application_logging: {
    enabled: true,
    forwarding: {
      enabled: true,
    },
  },
  logging: {
    level: 'info',
  },
};
```

```javascript
// app.js
require('newrelic');
const express = require('express');
const app = express();
```

### Java

```xml
<!-- pom.xml -->
<dependency>
    <groupId>com.newrelic.agent.java</groupId>
    <artifactId>newrelic-api</artifactId>
    <version>8.7.0</version>
</dependency>
```

```yaml
# newrelic.yml
common: &default_settings
  license_key: '<YOUR_LICENSE_KEY>'
  app_name: my-service
  distributed_tracing:
    enabled: true
  application_logging:
    enabled: true
    forwarding:
      enabled: true

production:
  <<: *default_settings
```

```bash
# JVM args
java -javaagent:/path/to/newrelic.jar -jar app.jar
```

## Custom Instrumentation

### Custom Transactions

```go
// Go
txn := app.StartTransaction("custom-operation")
defer txn.End()

txn.AddAttribute("user.id", userID)
txn.AddAttribute("order.total", total)
```

```python
# Python
@newrelic.agent.background_task()
def process_order(order_id):
    newrelic.agent.add_custom_parameter('order.id', order_id)
    # Process order
```

```javascript
// Node.js
newrelic.startBackgroundTransaction('process-order', function() {
  const transaction = newrelic.getTransaction();
  newrelic.addCustomAttribute('order.id', orderId);
  // Process order
  transaction.end();
});
```

### Custom Metrics

```go
// Go
app.RecordCustomMetric("Custom/OrderValue", orderValue)
```

```python
# Python
newrelic.agent.record_custom_metric('Custom/OrderValue', order_value)
```

```javascript
// Node.js
newrelic.recordMetric('Custom/OrderValue', orderValue);
```

### Custom Events

```go
// Go
app.RecordCustomEvent("OrderCompleted", map[string]interface{}{
    "orderId": orderID,
    "total":   total,
    "items":   len(items),
})
```

```python
# Python
newrelic.agent.record_custom_event('OrderCompleted', {
    'order_id': order_id,
    'total': total,
    'items': len(items),
})
```

## Log Correlation

### Go with slog

```go
import (
    "github.com/newrelic/go-agent/v3/integrations/logcontext-v2/nrslog"
)

handler := nrslog.TextHandler(app, os.Stdout, &slog.HandlerOptions{})
logger := slog.New(handler)

// Logs automatically include trace context
logger.Info("Processing order", "order_id", orderID)
```

### Python with structlog

```python
import structlog
from newrelic.agent import current_transaction

def add_newrelic_context(logger, method_name, event_dict):
    txn = current_transaction()
    if txn:
        linking_metadata = txn.get_linking_metadata()
        event_dict.update(linking_metadata)
    return event_dict

structlog.configure(processors=[add_newrelic_context, ...])
```

## NRQL Queries

### Service Health

```sql
-- Request rate
SELECT rate(count(*), 1 minute) as 'Requests/min'
FROM Transaction
WHERE appName = 'my-service'
TIMESERIES

-- Error rate
SELECT percentage(count(*), WHERE error IS true) as 'Error %'
FROM Transaction
WHERE appName = 'my-service'
TIMESERIES

-- Latency percentiles
SELECT percentile(duration, 50, 95, 99)
FROM Transaction
WHERE appName = 'my-service'
TIMESERIES
```

### Custom Analysis

```sql
-- Orders by value
SELECT histogram(order.total, 10, 20) as 'Order Distribution'
FROM Transaction
WHERE appName = 'my-service'
AND name = 'WebTransaction/api/orders'

-- Slow endpoints
SELECT average(duration) as 'Avg Duration', count(*)
FROM Transaction
WHERE appName = 'my-service'
FACET name
ORDER BY average(duration) DESC
LIMIT 10

-- Error breakdown
SELECT count(*)
FROM TransactionError
WHERE appName = 'my-service'
FACET error.class, error.message
```

## Alerts

### Alert Conditions (NRQL)

```sql
-- High error rate
SELECT percentage(count(*), WHERE error IS true)
FROM Transaction
WHERE appName = 'my-service'

-- Critical: > 5%
-- Warning: > 1%

-- High latency
SELECT percentile(duration, 95)
FROM Transaction
WHERE appName = 'my-service'

-- Critical: > 2 seconds
-- Warning: > 1 second

-- Throughput drop
SELECT rate(count(*), 1 minute)
FROM Transaction
WHERE appName = 'my-service'

-- Critical: < 50% of baseline
```

### Alert Policy

```json
{
  "policy": {
    "name": "my-service-alerts",
    "incident_preference": "PER_CONDITION_AND_TARGET"
  },
  "conditions": [
    {
      "name": "High Error Rate",
      "type": "NRQL",
      "nrql": {
        "query": "SELECT percentage(count(*), WHERE error IS true) FROM Transaction WHERE appName = 'my-service'"
      },
      "critical": {
        "threshold": 5,
        "duration": 5
      },
      "warning": {
        "threshold": 1,
        "duration": 5
      }
    }
  ]
}
```

## OpenTelemetry Integration

New Relic can receive OpenTelemetry data:

```yaml
# otel-collector-config.yaml
exporters:
  otlp:
    endpoint: otlp.nr-data.net:4317
    headers:
      api-key: ${NEW_RELIC_LICENSE_KEY}

service:
  pipelines:
    traces:
      receivers: [otlp]
      exporters: [otlp]
    metrics:
      receivers: [otlp]
      exporters: [otlp]
```

Or directly from OTel SDK:

```bash
export OTEL_EXPORTER_OTLP_ENDPOINT="https://otlp.nr-data.net:4317"
export OTEL_EXPORTER_OTLP_HEADERS="api-key=<YOUR_LICENSE_KEY>"
```

## Best Practices

### 1. Use Distributed Tracing
Enable across all services for end-to-end visibility.

### 2. Forward Logs
Use log-in-context for trace correlation.

### 3. Custom Attributes
Add business context to transactions.

### 4. Create Workloads
Group related services for unified monitoring.

### 5. Use Service Levels
Define SLIs/SLOs in New Relic.

## Related

- `../opentelemetry/README.md` - OTel integration
- `../../methodology/four-golden-signals.md` - What to monitor
- `../../platforms/go/README.md` - Go-specific setup
