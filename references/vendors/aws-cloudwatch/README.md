# AWS CloudWatch Setup Guide

Native AWS observability with metrics, logs, traces, and dashboards.

## Components

- **CloudWatch Metrics** - Time-series metrics
- **CloudWatch Logs** - Log aggregation
- **X-Ray** - Distributed tracing
- **CloudWatch Alarms** - Alerting
- **CloudWatch Dashboards** - Visualization
- **Container Insights** - ECS/EKS monitoring
- **Application Signals** - APM (preview)

## X-Ray Setup

### Go

```go
import (
    "github.com/aws/aws-xray-sdk-go/xray"
    "github.com/aws/aws-xray-sdk-go/xraylog"
)

func init() {
    xray.Configure(xray.Config{
        ServiceVersion: "1.0.0",
    })
    xray.SetLogger(xraylog.NewDefaultLogger(os.Stdout, xraylog.LogLevelInfo))
}

// HTTP client with tracing
client := xray.Client(http.DefaultClient)

// HTTP handler wrapping
http.Handle("/api/orders", xray.Handler(
    xray.NewFixedSegmentNamer("my-service"),
    http.HandlerFunc(ordersHandler),
))

// Custom subsegment
func processOrder(ctx context.Context, order Order) error {
    _, subseg := xray.BeginSubsegment(ctx, "process-order")
    defer subseg.Close(nil)

    subseg.AddAnnotation("order_id", order.ID)
    subseg.AddMetadata("order", order)

    // Process...
    return nil
}
```

### Python

```python
from aws_xray_sdk.core import xray_recorder, patch_all
from aws_xray_sdk.ext.flask.middleware import XRayMiddleware

# Patch all supported libraries
patch_all()

# Flask
app = Flask(__name__)
XRayMiddleware(app, xray_recorder)

# FastAPI
from aws_xray_sdk.ext.fastapi.middleware import XRayMiddleware as FastAPIXRayMiddleware

app = FastAPI()
app.add_middleware(FastAPIXRayMiddleware, recorder=xray_recorder)

# Custom subsegment
@xray_recorder.capture('process_order')
def process_order(order_id):
    xray_recorder.current_subsegment().put_annotation('order_id', order_id)
    # Process...
```

### Node.js

```javascript
const AWSXRay = require('aws-xray-sdk');
const AWS = AWSXRay.captureAWS(require('aws-sdk'));
const http = AWSXRay.captureHTTPs(require('http'));

// Express middleware
const express = require('express');
const app = express();

app.use(AWSXRay.express.openSegment('my-service'));
// ... routes
app.use(AWSXRay.express.closeSegment());

// Custom subsegment
AWSXRay.captureAsyncFunc('process-order', async (subsegment) => {
    subsegment.addAnnotation('order_id', orderId);
    // Process...
    subsegment.close();
});
```

## CloudWatch Metrics

### Custom Metrics (EMF - Embedded Metric Format)

```go
import (
    "github.com/aws/aws-sdk-go-v2/service/cloudwatch/types"
)

// EMF log format
type EMFLog struct {
    Timestamp       int64                  `json:"_aws.Timestamp"`
    CloudWatchMetrics []EMFMetricDirective `json:"_aws.CloudWatchMetrics"`
    // Custom fields become dimensions/metrics
    Service    string  `json:"service"`
    Operation  string  `json:"operation"`
    Duration   float64 `json:"duration"`
    StatusCode int     `json:"status_code"`
}

type EMFMetricDirective struct {
    Namespace  string     `json:"Namespace"`
    Dimensions [][]string `json:"Dimensions"`
    Metrics    []EMFMetric `json:"Metrics"`
}

type EMFMetric struct {
    Name string `json:"Name"`
    Unit string `json:"Unit"`
}

func emitMetric(service, operation string, duration float64, statusCode int) {
    log := EMFLog{
        Timestamp: time.Now().UnixMilli(),
        CloudWatchMetrics: []EMFMetricDirective{{
            Namespace:  "MyService",
            Dimensions: [][]string{{"service", "operation"}},
            Metrics: []EMFMetric{
                {Name: "duration", Unit: "Milliseconds"},
                {Name: "status_code", Unit: "None"},
            },
        }},
        Service:    service,
        Operation:  operation,
        Duration:   duration,
        StatusCode: statusCode,
    }

    // Print to stdout - CloudWatch Logs agent picks it up
    json.NewEncoder(os.Stdout).Encode(log)
}
```

### Using AWS SDK

```go
import (
    "github.com/aws/aws-sdk-go-v2/service/cloudwatch"
    "github.com/aws/aws-sdk-go-v2/service/cloudwatch/types"
)

func publishMetrics(ctx context.Context, client *cloudwatch.Client) error {
    _, err := client.PutMetricData(ctx, &cloudwatch.PutMetricDataInput{
        Namespace: aws.String("MyService"),
        MetricData: []types.MetricDatum{
            {
                MetricName: aws.String("RequestCount"),
                Value:      aws.Float64(1),
                Unit:       types.StandardUnitCount,
                Dimensions: []types.Dimension{
                    {Name: aws.String("Service"), Value: aws.String("my-service")},
                    {Name: aws.String("Operation"), Value: aws.String("GetOrder")},
                },
            },
            {
                MetricName: aws.String("Latency"),
                Value:      aws.Float64(125.5),
                Unit:       types.StandardUnitMilliseconds,
                Dimensions: []types.Dimension{
                    {Name: aws.String("Service"), Value: aws.String("my-service")},
                },
            },
        },
    })
    return err
}
```

## CloudWatch Logs

### Structured Logging

```go
// Log in JSON format for CloudWatch Logs Insights
type LogEntry struct {
    Timestamp   string `json:"timestamp"`
    Level       string `json:"level"`
    Message     string `json:"message"`
    Service     string `json:"service"`
    TraceID     string `json:"trace_id,omitempty"`
    SpanID      string `json:"span_id,omitempty"`
    RequestID   string `json:"request_id,omitempty"`
    UserID      string `json:"user_id,omitempty"`
    Duration    int64  `json:"duration_ms,omitempty"`
    StatusCode  int    `json:"status_code,omitempty"`
    Error       string `json:"error,omitempty"`
}

func logRequest(ctx context.Context, statusCode int, duration time.Duration) {
    seg := xray.GetSegment(ctx)
    entry := LogEntry{
        Timestamp:  time.Now().UTC().Format(time.RFC3339),
        Level:      "INFO",
        Message:    "Request completed",
        Service:    "my-service",
        TraceID:    seg.TraceID,
        Duration:   duration.Milliseconds(),
        StatusCode: statusCode,
    }
    json.NewEncoder(os.Stdout).Encode(entry)
}
```

### CloudWatch Logs Insights Queries

```sql
-- Request rate over time
fields @timestamp, @message
| filter service = "my-service"
| stats count() as requests by bin(1m)

-- Error rate
fields @timestamp, level, message
| filter level = "ERROR"
| stats count() as errors by bin(5m)

-- Latency percentiles
fields duration_ms
| filter service = "my-service"
| stats avg(duration_ms) as avg_latency,
        pct(duration_ms, 50) as p50,
        pct(duration_ms, 95) as p95,
        pct(duration_ms, 99) as p99
  by bin(5m)

-- Slow requests
fields @timestamp, request_id, user_id, duration_ms, @message
| filter duration_ms > 1000
| sort @timestamp desc
| limit 100

-- Errors by type
fields @timestamp, error, @message
| filter level = "ERROR"
| stats count() by error
| sort count desc
```

## CloudWatch Alarms

### Terraform Example

```hcl
resource "aws_cloudwatch_metric_alarm" "high_error_rate" {
  alarm_name          = "my-service-high-error-rate"
  comparison_operator = "GreaterThanThreshold"
  evaluation_periods  = 2
  metric_name         = "5XXError"
  namespace           = "AWS/ApiGateway"
  period              = 300
  statistic           = "Sum"
  threshold           = 10
  alarm_description   = "High 5XX error rate"

  dimensions = {
    ApiName = "my-api"
    Stage   = "prod"
  }

  alarm_actions = [aws_sns_topic.alerts.arn]
}

resource "aws_cloudwatch_metric_alarm" "high_latency" {
  alarm_name          = "my-service-high-latency"
  comparison_operator = "GreaterThanThreshold"
  evaluation_periods  = 3
  metric_name         = "Latency"
  namespace           = "AWS/ApiGateway"
  period              = 60
  extended_statistic  = "p95"
  threshold           = 2000

  dimensions = {
    ApiName = "my-api"
    Stage   = "prod"
  }

  alarm_actions = [aws_sns_topic.alerts.arn]
}
```

### CloudFormation

```yaml
Resources:
  HighErrorRateAlarm:
    Type: AWS::CloudWatch::Alarm
    Properties:
      AlarmName: my-service-high-error-rate
      MetricName: 5XXError
      Namespace: AWS/ApiGateway
      Statistic: Sum
      Period: 300
      EvaluationPeriods: 2
      Threshold: 10
      ComparisonOperator: GreaterThanThreshold
      Dimensions:
        - Name: ApiName
          Value: my-api
      AlarmActions:
        - !Ref AlertsTopic
```

## Container Insights

### ECS Task Definition

```json
{
  "containerDefinitions": [
    {
      "name": "my-service",
      "image": "my-service:latest",
      "logConfiguration": {
        "logDriver": "awslogs",
        "options": {
          "awslogs-group": "/ecs/my-service",
          "awslogs-region": "us-east-1",
          "awslogs-stream-prefix": "ecs"
        }
      }
    },
    {
      "name": "xray-daemon",
      "image": "amazon/aws-xray-daemon",
      "portMappings": [
        {
          "containerPort": 2000,
          "protocol": "udp"
        }
      ]
    },
    {
      "name": "cwagent",
      "image": "amazon/cloudwatch-agent:latest",
      "secrets": [
        {
          "name": "CW_CONFIG_CONTENT",
          "valueFrom": "arn:aws:ssm:us-east-1:123456789:parameter/cw-agent-config"
        }
      ]
    }
  ]
}
```

### CloudWatch Agent Config

```json
{
  "logs": {
    "metrics_collected": {
      "emf": {}
    }
  },
  "traces": {
    "traces_collected": {
      "xray": {
        "bind_address": "0.0.0.0:2000"
      }
    }
  }
}
```

## OpenTelemetry with AWS

### ADOT (AWS Distro for OpenTelemetry)

```yaml
# docker-compose.yml
services:
  adot-collector:
    image: amazon/aws-otel-collector:latest
    command: ["--config=/etc/otel-config.yaml"]
    volumes:
      - ./otel-config.yaml:/etc/otel-config.yaml
    environment:
      - AWS_REGION=us-east-1
```

```yaml
# otel-config.yaml
receivers:
  otlp:
    protocols:
      grpc:
        endpoint: 0.0.0.0:4317

processors:
  batch:

exporters:
  awsxray:
    region: us-east-1
  awsemf:
    region: us-east-1
    namespace: MyService
    log_group_name: /aws/otel/metrics

service:
  pipelines:
    traces:
      receivers: [otlp]
      processors: [batch]
      exporters: [awsxray]
    metrics:
      receivers: [otlp]
      processors: [batch]
      exporters: [awsemf]
```

## Best Practices

### 1. Use EMF for Custom Metrics
Cheaper than PutMetricData API calls.

### 2. Structure Logs as JSON
Enables CloudWatch Logs Insights queries.

### 3. Use X-Ray Annotations
Annotations are indexed and searchable.

### 4. Set Alarm Thresholds Carefully
Use percentiles for latency, not averages.

### 5. Use Composite Alarms
Combine multiple conditions to reduce noise.

## Cost Optimization

- Use metric filters instead of custom metrics when possible
- Set appropriate log retention periods
- Use sampling for X-Ray in high-traffic services
- Batch metric submissions

## Related

- `../opentelemetry/README.md` - ADOT integration
- `../../methodology/four-golden-signals.md` - What to monitor
- `../../platforms/go/README.md` - Go-specific setup
