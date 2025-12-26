---
name: queue-observability
description: "Monitor message queues, job processing, and detect backpressure"
triggers:
  - "queue metrics"
  - "Kafka monitoring"
  - "RabbitMQ metrics"
  - "message queue observability"
  - "job queue monitoring"
  - "background job metrics"
  - "queue depth"
  - "consumer lag"
priority: 2
---

# Queue Observability

Monitor message queues, job processing, and detect backpressure.

## Core Principle

Queues decouple systems but hide problems. Track:
1. **Queue depth** - How much work is waiting?
2. **Processing time** - How long does each job take?
3. **Consumer lag** - Are consumers keeping up?
4. **Error rates** - Are jobs failing?

## What to Capture

### Producer Metrics

| Metric | Type | Description |
|--------|------|-------------|
| `queue.messages.published` | Counter | Messages sent |
| `queue.publish.duration` | Histogram | Time to publish |
| `queue.publish.errors` | Counter | Failed publishes |

### Consumer Metrics

| Metric | Type | Description |
|--------|------|-------------|
| `queue.messages.consumed` | Counter | Messages processed |
| `queue.process.duration` | Histogram | Processing time |
| `queue.process.errors` | Counter | Processing failures |
| `queue.depth` | Gauge | Pending messages |
| `queue.consumer.lag` | Gauge | Behind by N messages |

### Job-Specific Attributes

| Attribute | Example | Required |
|-----------|---------|----------|
| `messaging.system` | kafka, rabbitmq, sqs | Yes |
| `messaging.destination` | orders, notifications | Yes |
| `messaging.operation` | publish, receive, process | Yes |
| `job.type` | send_email, process_order | Recommended |

## Implementation Pattern

### Producer

```
Before publish:
  → Start span with messaging.operation=publish
  → Inject trace context into message headers
  → Start timer

After publish:
  → Record duration
  → Increment messages.published
  → If error: increment publish.errors
  → End span
```

### Consumer

```
On message receive:
  → Extract trace context from message headers
  → Start span with messaging.operation=process
  → Start timer

After processing:
  → Record duration
  → Increment messages.consumed
  → If error: increment process.errors
  → End span
```

### Lag Monitoring

```
Every 10 seconds:
  → Get consumer group offset
  → Get latest topic offset
  → lag = latest - consumer
  → Record queue.consumer.lag
```

## Platform Examples

### Go (Kafka + OTel)
```go
import "github.com/segmentio/kafka-go"

// Producer with tracing
func publish(ctx context.Context, topic string, msg []byte) error {
    ctx, span := tracer.Start(ctx, "kafka.publish",
        trace.WithSpanKind(trace.SpanKindProducer),
        trace.WithAttributes(
            semconv.MessagingSystemKafka,
            semconv.MessagingDestinationName(topic),
        ),
    )
    defer span.End()

    start := time.Now()
    headers := make([]kafka.Header, 0)
    propagator.Inject(ctx, &kafkaHeaderCarrier{headers: &headers})

    err := writer.WriteMessages(ctx, kafka.Message{
        Topic:   topic,
        Value:   msg,
        Headers: headers,
    })

    queuePublishDuration.WithLabelValues(topic).Observe(time.Since(start).Seconds())
    if err != nil {
        queuePublishErrors.WithLabelValues(topic).Inc()
        span.RecordError(err)
    }
    queueMessagesPublished.WithLabelValues(topic).Inc()

    return err
}

// Consumer with tracing
func consume(ctx context.Context, msg kafka.Message) error {
    ctx = propagator.Extract(ctx, &kafkaHeaderCarrier{headers: &msg.Headers})
    ctx, span := tracer.Start(ctx, "kafka.process",
        trace.WithSpanKind(trace.SpanKindConsumer),
        trace.WithAttributes(
            semconv.MessagingSystemKafka,
            semconv.MessagingDestinationName(msg.Topic),
        ),
    )
    defer span.End()

    start := time.Now()
    err := processMessage(ctx, msg)

    queueProcessDuration.WithLabelValues(msg.Topic).Observe(time.Since(start).Seconds())
    if err != nil {
        queueProcessErrors.WithLabelValues(msg.Topic).Inc()
        span.RecordError(err)
    }
    queueMessagesConsumed.WithLabelValues(msg.Topic).Inc()

    return err
}
```

### Python (Celery + OTel)
```python
from opentelemetry.instrumentation.celery import CeleryInstrumentor

CeleryInstrumentor().instrument()

# Additional metrics
@signals.before_task_publish.connect
def on_task_publish(sender, **kwargs):
    queue_messages_published.labels(queue=kwargs.get('queue')).inc()

@signals.task_prerun.connect
def on_task_start(sender, **kwargs):
    task_start_times[sender.request.id] = time.time()

@signals.task_postrun.connect
def on_task_complete(sender, **kwargs):
    duration = time.time() - task_start_times.pop(sender.request.id, time.time())
    queue_process_duration.labels(task=sender.name).observe(duration)
    queue_messages_consumed.labels(task=sender.name).inc()

@signals.task_failure.connect
def on_task_failure(sender, **kwargs):
    queue_process_errors.labels(task=sender.name).inc()
```

### Node.js (BullMQ + OTel)
```typescript
const worker = new Worker('orders', async job => {
  const parentContext = propagation.extract(context.active(), job.data.traceHeaders);

  return tracer.startActiveSpan('process.order', { kind: SpanKind.CONSUMER }, parentContext, async span => {
    const start = Date.now();
    try {
      await processOrder(job.data);
      queueMessagesConsumed.labels({ queue: 'orders' }).inc();
    } catch (error) {
      queueProcessErrors.labels({ queue: 'orders' }).inc();
      span.recordException(error);
      throw error;
    } finally {
      queueProcessDuration.labels({ queue: 'orders' }).observe((Date.now() - start) / 1000);
      span.end();
    }
  });
});
```

## Common Issues to Detect

### 1. Growing Queue Depth

**Symptom:** `queue.depth` increasing over time

**Causes:**
- Consumer too slow
- Not enough consumers
- Poison messages blocking queue

**Detection:**
```yaml
- alert: QueueBacklog
  expr: queue_depth > 1000
  for: 5m
```

### 2. Consumer Lag

**Symptom:** `queue.consumer.lag` > 0 and increasing

**Causes:**
- Consumer processing too slow
- Consumer crashed
- Partition rebalancing

**Detection:**
```yaml
- alert: KafkaConsumerLag
  expr: kafka_consumer_lag > 10000
  for: 5m
```

### 3. High Error Rate

**Symptom:** `queue.process.errors` / `queue.messages.consumed` > 5%

**Causes:**
- Malformed messages
- Downstream service issues
- Bug in processing logic

**Detection:**
```yaml
- alert: QueueProcessingErrors
  expr: rate(queue_process_errors[5m]) / rate(queue_messages_consumed[5m]) > 0.05
```

### 4. Processing Latency Spike

**Symptom:** p95 `queue.process.duration` > threshold

**Causes:**
- Slow downstream calls
- Resource contention
- GC pressure

**Detection:**
```yaml
- alert: SlowJobProcessing
  expr: histogram_quantile(0.95, rate(queue_process_duration_seconds_bucket[5m])) > 30
```

## Anti-Patterns

### 1. No trace context in messages
```python
# BAD: Trace breaks at queue boundary
producer.send(topic, message)

# GOOD: Propagate context
headers = {}
propagator.inject(headers)
producer.send(topic, message, headers=headers)
```

### 2. No dead letter queue monitoring
```yaml
# Always monitor DLQ depth
- alert: DeadLetterQueueGrowing
  expr: queue_depth{queue="dlq"} > 0
```

### 3. Missing queue depth alerts
```go
// Always expose queue depth
queueDepth.WithLabelValues(queueName).Set(float64(depth))
```

## Related Skills

- `skills/error-handling` - Error tracking for failed jobs
- `skills/request-tracing` - HTTP layer

## Reference Files

- `references/platforms/{platform}/worker.md`
- `references/patterns/retry-backoff.md`
