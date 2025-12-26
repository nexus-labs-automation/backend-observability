# RED Methodology

The RED method focuses on **request-driven services** (APIs, web services, microservices).

## The Three Signals

### Rate
**What:** Requests per second your service is handling

**Why:** Understand demand and capacity utilization

**Metrics:**
```promql
# Total request rate
rate(http_requests_total[5m])

# By endpoint
rate(http_requests_total{route="/api/orders"}[5m])

# By status class
sum by (status_class) (rate(http_requests_total[5m]))
```

**Key Questions:**
- Is traffic within expected bounds?
- Are there sudden spikes or drops?
- Which endpoints are busiest?

---

### Errors
**What:** Failed requests as a rate or percentage

**Why:** Direct indicator of user impact

**Metrics:**
```promql
# Error rate (5xx responses)
rate(http_requests_total{status=~"5.."}[5m])

# Error percentage
sum(rate(http_requests_total{status=~"5.."}[5m]))
/ sum(rate(http_requests_total[5m])) * 100

# By error type
sum by (error_type) (rate(errors_total[5m]))
```

**Key Questions:**
- What's our current error rate?
- Which errors are most frequent?
- Are errors correlated with specific endpoints?

---

### Duration
**What:** Time taken to process requests

**Why:** Directly impacts user experience

**Metrics:**
```promql
# p50 latency
histogram_quantile(0.50, rate(http_request_duration_seconds_bucket[5m]))

# p95 latency
histogram_quantile(0.95, rate(http_request_duration_seconds_bucket[5m]))

# p99 latency
histogram_quantile(0.99, rate(http_request_duration_seconds_bucket[5m]))
```

**Key Questions:**
- What's the typical request latency?
- What's the worst-case latency (p99)?
- Are there latency outliers affecting users?

---

## Implementation Checklist

### HTTP Services
- [ ] Request counter with labels: `method`, `route`, `status`
- [ ] Duration histogram with labels: `method`, `route`
- [ ] Error counter with labels: `error_type`, `route`

### gRPC Services
- [ ] Request counter with labels: `grpc_service`, `grpc_method`, `grpc_code`
- [ ] Duration histogram with labels: `grpc_service`, `grpc_method`
- [ ] Stream message counters (for streaming RPCs)

### GraphQL Services
- [ ] Operation counter with labels: `operation_name`, `operation_type`
- [ ] Duration histogram with labels: `operation_name`
- [ ] Error counter with labels: `error_code`, `operation_name`

---

## Dashboard Layout

```
┌─────────────────────────────────────────────────────────────┐
│                    SERVICE: api-gateway                      │
├─────────────────────┬─────────────────────┬─────────────────┤
│   RATE              │   ERRORS            │   DURATION      │
│   ═════             │   ══════            │   ════════      │
│   1,234 req/s       │   0.12%             │   p50: 45ms     │
│   ▲ 12% vs 1h ago   │   ▼ from 0.15%      │   p95: 120ms    │
│                     │                     │   p99: 450ms    │
├─────────────────────┴─────────────────────┴─────────────────┤
│   RATE OVER TIME                                            │
│   ┌───────────────────────────────────────────────────────┐ │
│   │     ╭──╮    ╭────╮                                    │ │
│   │  ╭──╯  ╰────╯    ╰──────────────────                  │ │
│   └───────────────────────────────────────────────────────┘ │
├─────────────────────────────────────────────────────────────┤
│   ERROR RATE BY ENDPOINT                                    │
│   /api/orders/create  ████████████ 0.8%                     │
│   /api/payments       ██████ 0.4%                           │
│   /api/users          ██ 0.1%                               │
├─────────────────────────────────────────────────────────────┤
│   LATENCY DISTRIBUTION                                      │
│   ┌───────────────────────────────────────────────────────┐ │
│   │ p50 ─── p95 ─── p99 ───                               │ │
│   └───────────────────────────────────────────────────────┘ │
└─────────────────────────────────────────────────────────────┘
```

---

## Alerting Rules

```yaml
groups:
- name: red_alerts
  rules:
  # High error rate
  - alert: HighErrorRate
    expr: |
      sum(rate(http_requests_total{status=~"5.."}[5m])) by (service)
      / sum(rate(http_requests_total[5m])) by (service) > 0.01
    for: 5m
    labels:
      severity: warning
    annotations:
      summary: "{{ $labels.service }} error rate above 1%"

  # High latency
  - alert: HighLatency
    expr: |
      histogram_quantile(0.95,
        sum(rate(http_request_duration_seconds_bucket[5m])) by (le, service)
      ) > 0.5
    for: 5m
    labels:
      severity: warning
    annotations:
      summary: "{{ $labels.service }} p95 latency above 500ms"

  # Traffic drop (potential outage indicator)
  - alert: TrafficDrop
    expr: |
      sum(rate(http_requests_total[5m])) by (service)
      < sum(rate(http_requests_total[5m] offset 1h)) by (service) * 0.5
    for: 10m
    labels:
      severity: critical
    annotations:
      summary: "{{ $labels.service }} traffic dropped 50% vs 1 hour ago"
```

---

## When to Use RED

**Best for:**
- Request-driven services (APIs, web backends)
- Microservices
- Any service where "requests" are the unit of work

**Not ideal for:**
- Batch processing systems (use USE instead)
- Infrastructure components (databases, caches)
- Long-running jobs

---

## Related

- `use-methodology.md` - For resource-focused services
- `four-golden-signals.md` - Google's SRE approach (includes Saturation)
- `sli-slo-framework.md` - Turning RED into actionable SLOs
