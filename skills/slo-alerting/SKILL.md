---
name: slo-alerting
description: "Define SLIs, SLOs, and implement burn-rate alerting"
triggers:
  - "SLO definition"
  - "SLI metrics"
  - "error budget"
  - "burn rate alerting"
  - "service level objectives"
  - "availability targets"
  - "latency SLO"
  - "reliability goals"
priority: 2
---

# SLO Alerting

Define Service Level Indicators (SLIs), Service Level Objectives (SLOs), and implement burn-rate alerting.

## Core Concepts

### SLI (Service Level Indicator)

A quantitative measure of service behavior:
- Availability: % of successful requests
- Latency: % of requests faster than threshold
- Throughput: Requests per second
- Error rate: % of failed requests

### SLO (Service Level Objective)

A target value for an SLI:
- "99.9% of requests should succeed"
- "95% of requests should complete in <200ms"

### Error Budget

How much failure is acceptable:
- 99.9% availability = 0.1% error budget = 8.76 hours/year
- 99.99% availability = 0.01% error budget = 52.6 minutes/year

## Common SLIs

### Availability SLI

```
availability = successful_requests / total_requests
```

**Prometheus:**
```promql
sum(rate(http_requests_total{status!~"5.."}[5m]))
/
sum(rate(http_requests_total[5m]))
```

### Latency SLI

```
latency_sli = requests_under_threshold / total_requests
```

**Prometheus:**
```promql
sum(rate(http_request_duration_seconds_bucket{le="0.2"}[5m]))
/
sum(rate(http_request_duration_seconds_count[5m]))
```

### Error Rate SLI

```
error_rate = error_requests / total_requests
```

**Prometheus:**
```promql
sum(rate(http_requests_total{status=~"5.."}[5m]))
/
sum(rate(http_requests_total[5m]))
```

## SLO Examples

| Service | SLI | SLO | Error Budget (30 days) |
|---------|-----|-----|------------------------|
| API Gateway | Availability | 99.9% | 43.2 minutes |
| API Gateway | Latency (p95 <200ms) | 95% | 36 hours |
| Payment Service | Availability | 99.99% | 4.32 minutes |
| Background Jobs | Success Rate | 99% | 7.2 hours |

## Burn Rate Alerting

Instead of alerting on raw error rates, alert on how fast you're consuming error budget.

### What is Burn Rate?

```
burn_rate = actual_error_rate / allowed_error_rate
```

- Burn rate = 1: Using budget exactly as allowed
- Burn rate = 2: Using budget 2x faster than allowed
- Burn rate = 10: Using budget 10x faster (emergency!)

### Multi-Window Alerting

Use multiple time windows to balance speed and noise:

| Alert | Burn Rate | Long Window | Short Window | Time to Exhaust Budget |
|-------|-----------|-------------|--------------|------------------------|
| Page (critical) | 14.4x | 1h | 5m | 2 days |
| Page (high) | 6x | 6h | 30m | 5 days |
| Ticket (medium) | 3x | 1d | 2h | 10 days |
| Ticket (low) | 1x | 3d | 6h | 30 days |

### Prometheus Alerting Rules

```yaml
groups:
- name: slo_alerts
  rules:
  # Fast burn - pages in 2 days if not addressed
  - alert: HighBurnRate_Critical
    expr: |
      (
        job:sli:errors:rate1h / job:slo:error_budget > 14.4
      ) and (
        job:sli:errors:rate5m / job:slo:error_budget > 14.4
      )
    for: 2m
    labels:
      severity: critical
    annotations:
      summary: "{{ $labels.job }} burning error budget 14x faster than allowed"

  # Slower burn - pages in 5 days if not addressed
  - alert: HighBurnRate_Warning
    expr: |
      (
        job:sli:errors:rate6h / job:slo:error_budget > 6
      ) and (
        job:sli:errors:rate30m / job:slo:error_budget > 6
      )
    for: 5m
    labels:
      severity: warning
    annotations:
      summary: "{{ $labels.job }} burning error budget 6x faster than allowed"
```

## Implementation Pattern

### 1. Define SLIs

```go
var (
    httpRequestsTotal = prometheus.NewCounterVec(
        prometheus.CounterOpts{
            Name: "http_requests_total",
            Help: "Total HTTP requests",
        },
        []string{"method", "route", "status"},
    )

    httpRequestDuration = prometheus.NewHistogramVec(
        prometheus.HistogramOpts{
            Name:    "http_request_duration_seconds",
            Help:    "HTTP request duration",
            Buckets: []float64{0.01, 0.05, 0.1, 0.2, 0.5, 1, 2, 5},
        },
        []string{"method", "route"},
    )
)
```

### 2. Recording Rules for SLIs

```yaml
groups:
- name: sli_recording_rules
  rules:
  # Error rate over different windows
  - record: job:sli:errors:rate5m
    expr: |
      sum(rate(http_requests_total{status=~"5.."}[5m])) by (job)
      /
      sum(rate(http_requests_total[5m])) by (job)

  - record: job:sli:errors:rate1h
    expr: |
      sum(rate(http_requests_total{status=~"5.."}[1h])) by (job)
      /
      sum(rate(http_requests_total[1h])) by (job)

  # Error budget (for 99.9% SLO)
  - record: job:slo:error_budget
    expr: 0.001  # 0.1% error budget
```

### 3. Dashboard Panels

**Error Budget Remaining:**
```promql
1 - (
  sum(increase(http_requests_total{status=~"5.."}[30d])) by (job)
  /
  sum(increase(http_requests_total[30d])) by (job)
  /
  (1 - job:slo:target)
)
```

**Burn Rate (Current):**
```promql
job:sli:errors:rate1h / job:slo:error_budget
```

## SLO Definitions File

Create a YAML file to track SLOs:

```yaml
# slos.yaml
services:
  api-gateway:
    slos:
      - name: availability
        description: "API requests succeed"
        sli:
          type: availability
          metric: http_requests_total
          good: 'status!~"5.."'
          total: 'status=~".*"'
        objective: 0.999  # 99.9%
        window: 30d

      - name: latency
        description: "API requests complete quickly"
        sli:
          type: latency
          metric: http_request_duration_seconds_bucket
          threshold: 0.2  # 200ms
        objective: 0.95  # 95%
        window: 30d

  payment-service:
    slos:
      - name: availability
        description: "Payment processing succeeds"
        sli:
          type: availability
          metric: payment_requests_total
          good: 'status="success"'
          total: 'status=~".*"'
        objective: 0.9999  # 99.99%
        window: 30d
```

## Common Mistakes

### 1. Too many SLOs
```
# BAD: SLO for every endpoint
/api/users: 99.9%
/api/orders: 99.9%
/api/products: 99.9%
...

# GOOD: SLO for user journeys
checkout-flow: 99.9%
search: 99%
```

### 2. SLOs without business context
```
# BAD: Pure technical metric
p99 latency < 500ms

# GOOD: User-focused
"95% of checkouts complete in <2s"
```

### 3. Alerting on raw error rate
```yaml
# BAD: Noisy, doesn't account for budget
- alert: HighErrorRate
  expr: error_rate > 0.01

# GOOD: Burn rate based
- alert: HighBurnRate
  expr: burn_rate > 10
```

### 4. No visualization of budget remaining
```
# Always show:
# - Current burn rate
# - Budget remaining (%)
# - Time until budget exhausted at current rate
```

## Alerting Philosophy

**Page (wake someone up) when:**
- Error budget will exhaust within 2-5 days at current rate
- Users are materially impacted

**Ticket (next business day) when:**
- Error budget will exhaust within 10-30 days
- Trend is concerning but not urgent

**Don't alert when:**
- Within normal error budget consumption
- Brief spikes that self-resolve

## Related Skills

- `skills/instrumentation-planning` - Overall strategy
- `skills/error-handling` - Error tracking

## Reference Files

- `references/methodology/sli-slo-framework.md`
- `references/patterns/alerting-strategies.md`
