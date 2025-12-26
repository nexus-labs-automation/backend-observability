# SLI/SLO Framework

Define Service Level Indicators (SLIs), set Service Level Objectives (SLOs), and implement error budget-based alerting.

## Definitions

| Term | Definition | Example |
|------|------------|---------|
| **SLI** | A quantitative measure of service behavior | "Proportion of requests faster than 200ms" |
| **SLO** | A target value for an SLI | "95% of requests should be faster than 200ms" |
| **SLA** | A contract with consequences for missing SLO | "99.9% uptime or service credits" |
| **Error Budget** | Allowed failures (100% - SLO) | "0.1% of requests can fail" |

---

## Common SLIs

### Availability SLI
```
availability = successful_requests / total_requests
```

**Prometheus:**
```promql
sum(rate(http_requests_total{status!~"5.."}[30d]))
/
sum(rate(http_requests_total[30d]))
```

**What counts as "successful":**
- HTTP 2xx, 3xx, 4xx (client errors aren't service failures)
- NOT: 5xx, timeouts, connection failures

### Latency SLI
```
latency_sli = requests_under_threshold / total_requests
```

**Prometheus:**
```promql
sum(rate(http_request_duration_seconds_bucket{le="0.2"}[30d]))
/
sum(rate(http_request_duration_seconds_count[30d]))
```

**Thresholds by service type:**
| Service Type | Good | Acceptable | Poor |
|--------------|------|------------|------|
| Real-time API | <100ms | <500ms | >500ms |
| Web page | <200ms | <1s | >1s |
| Background job | <5s | <30s | >30s |

### Throughput SLI
```
throughput_sli = processed_items / expected_items
```

For batch processing and pipelines where completion rate matters.

### Correctness SLI
```
correctness = valid_responses / total_responses
```

For services where data accuracy matters (financial, analytics).

---

## Setting SLOs

### SLO Decision Matrix

| Criticality | Availability | Latency p95 | Error Budget/Month |
|-------------|--------------|-------------|-------------------|
| **Critical** (checkout, auth) | 99.99% | <500ms | 4.32 minutes |
| **High** (core features) | 99.9% | <1s | 43.2 minutes |
| **Medium** (secondary features) | 99.5% | <2s | 3.6 hours |
| **Low** (nice-to-have) | 99% | <5s | 7.2 hours |

### Error Budget Calculation

```
Error Budget = (1 - SLO) × Time Window

For 99.9% SLO over 30 days:
Error Budget = 0.001 × 30 days = 0.03 days = 43.2 minutes
```

---

## Implementation

### 1. Define SLIs as Recording Rules

```yaml
# prometheus/recording_rules.yaml
groups:
- name: sli_recording_rules
  interval: 30s
  rules:
  # Availability SLI - 5 minute window
  - record: sli:availability:rate5m
    expr: |
      sum(rate(http_requests_total{status!~"5.."}[5m])) by (service)
      /
      sum(rate(http_requests_total[5m])) by (service)

  # Availability SLI - 30 day window
  - record: sli:availability:rate30d
    expr: |
      sum(increase(http_requests_total{status!~"5.."}[30d])) by (service)
      /
      sum(increase(http_requests_total[30d])) by (service)

  # Latency SLI - % under 200ms
  - record: sli:latency_200ms:rate5m
    expr: |
      sum(rate(http_request_duration_seconds_bucket{le="0.2"}[5m])) by (service)
      /
      sum(rate(http_request_duration_seconds_count[5m])) by (service)

  # Error rate (inverse of availability)
  - record: sli:error_rate:rate5m
    expr: |
      sum(rate(http_requests_total{status=~"5.."}[5m])) by (service)
      /
      sum(rate(http_requests_total[5m])) by (service)
```

### 2. Define SLO Thresholds

```yaml
# prometheus/slo_thresholds.yaml
groups:
- name: slo_thresholds
  rules:
  # SLO targets as metrics (for visualization and calculations)
  - record: slo:availability:target
    expr: |
      vector(0.999)  # 99.9% availability target
    labels:
      service: api-gateway

  - record: slo:availability:target
    expr: |
      vector(0.9999)  # 99.99% for critical services
    labels:
      service: payment-service

  - record: slo:latency_200ms:target
    expr: |
      vector(0.95)  # 95% under 200ms
    labels:
      service: api-gateway

  # Error budget (derived from target)
  - record: slo:error_budget:total
    expr: 1 - slo:availability:target
```

### 3. Calculate Error Budget Consumption

```yaml
groups:
- name: error_budget_calculations
  rules:
  # Error budget consumed (percentage)
  - record: slo:error_budget:consumed
    expr: |
      1 - (
        sli:availability:rate30d / slo:availability:target
      ) / (1 - slo:availability:target)

  # Error budget remaining (percentage)
  - record: slo:error_budget:remaining
    expr: |
      1 - slo:error_budget:consumed

  # Burn rate (how fast we're consuming budget)
  - record: slo:burn_rate:1h
    expr: |
      sli:error_rate:rate1h / (1 - slo:availability:target)

  - record: slo:burn_rate:6h
    expr: |
      sli:error_rate:rate6h / (1 - slo:availability:target)
```

---

## Burn Rate Alerting

### Why Burn Rate?

Raw error rate alerts are noisy. Burn rate answers: "At this rate, when will we exhaust our error budget?"

| Burn Rate | Budget Exhaustion | Alert Action |
|-----------|-------------------|--------------|
| 1x | 30 days | Normal |
| 2x | 15 days | Monitor |
| 6x | 5 days | Warning |
| 14.4x | 2 days | Page |
| 36x | 20 hours | Critical |

### Multi-Window Alerting

Use two windows to reduce noise while catching real incidents:

```yaml
groups:
- name: slo_burn_rate_alerts
  rules:
  # Fast burn - pages in 2 days
  - alert: SLOBurnRateCritical
    expr: |
      (
        slo:burn_rate:1h > 14.4
        and
        slo:burn_rate:5m > 14.4
      )
    for: 2m
    labels:
      severity: critical
      pager: "true"
    annotations:
      summary: "{{ $labels.service }} burning error budget 14x faster than allowed"
      description: "At current rate, error budget exhausts in 2 days"
      runbook: "https://wiki/runbooks/slo-burn-rate"

  # Medium burn - pages in 5 days
  - alert: SLOBurnRateHigh
    expr: |
      (
        slo:burn_rate:6h > 6
        and
        slo:burn_rate:30m > 6
      )
    for: 5m
    labels:
      severity: warning
    annotations:
      summary: "{{ $labels.service }} burning error budget 6x faster than allowed"

  # Slow burn - ticket
  - alert: SLOBurnRateElevated
    expr: |
      (
        slo:burn_rate:1d > 3
        and
        slo:burn_rate:2h > 3
      )
    for: 30m
    labels:
      severity: info
    annotations:
      summary: "{{ $labels.service }} error budget consumption elevated"
```

---

## Dashboard

```
┌─────────────────────────────────────────────────────────────────┐
│                    SLO STATUS: api-gateway                       │
├─────────────────────────────────────────────────────────────────┤
│  AVAILABILITY                                                    │
│  ┌─────────────────────────────────────────────────────────────┐│
│  │ Target: 99.9%  │  Current: 99.94%  │  Status: ✓ MEETING     ││
│  └─────────────────────────────────────────────────────────────┘│
│                                                                  │
│  ERROR BUDGET (30 day window)                                    │
│  ┌─────────────────────────────────────────────────────────────┐│
│  │ ████████████████████████████░░░░░░░░░░  72% remaining       ││
│  │ Budget: 43.2 min │ Used: 12.1 min │ Remaining: 31.1 min     ││
│  └─────────────────────────────────────────────────────────────┘│
│                                                                  │
│  BURN RATE                                                       │
│  Current: 0.8x (healthy)                                         │
│  ┌─────────────────────────────────────────────────────────────┐│
│  │        ╭╮                                                   ││
│  │ ───────╯╰───────────────────────────── 1x baseline          ││
│  └─────────────────────────────────────────────────────────────┘│
│                                                                  │
│  LATENCY SLO (95% < 200ms)                                      │
│  ┌─────────────────────────────────────────────────────────────┐│
│  │ Target: 95%  │  Current: 96.2%  │  Status: ✓ MEETING        ││
│  └─────────────────────────────────────────────────────────────┘│
└─────────────────────────────────────────────────────────────────┘
```

---

## SLO Document Template

```yaml
# slos/api-gateway.yaml
service: api-gateway
owner: platform-team
last_review: 2024-01-15

slos:
  - name: availability
    description: "API requests complete successfully"
    sli:
      type: availability
      good_events: 'http_requests_total{status!~"5.."}'
      total_events: 'http_requests_total'
    objective: 99.9%
    window: 30d
    consequences:
      - "Page on-call if burn rate > 14.4x"
      - "Freeze deployments if budget < 20%"

  - name: latency
    description: "API requests complete quickly"
    sli:
      type: latency
      good_events: 'http_request_duration_seconds_bucket{le="0.2"}'
      total_events: 'http_request_duration_seconds_count'
    objective: 95%
    window: 30d

error_budget_policy:
  healthy: "> 50% remaining"
  caution: "20-50% remaining"
  critical: "< 20% remaining"

  actions:
    caution:
      - "Halt non-critical deployments"
      - "Prioritize reliability work"
    critical:
      - "Freeze all deployments"
      - "All hands on reliability"
```

---

## Common Mistakes

### 1. SLO Too Aggressive
```yaml
# BAD: Unrealistic target
availability: 99.999%  # 5.26 min/year - one bad deploy and you're done

# GOOD: Achievable target
availability: 99.9%    # 8.76 hours/year - room for incidents
```

### 2. Alerting on Raw Error Rate
```yaml
# BAD: Noisy, doesn't account for budget
- alert: HighErrorRate
  expr: error_rate > 0.01

# GOOD: Burn rate based
- alert: SLOBurnRateHigh
  expr: burn_rate > 6
```

### 3. No Error Budget Policy
```
# BAD: SLO without teeth
"We have a 99.9% SLO" (but nothing happens when violated)

# GOOD: Clear consequences
"When error budget < 20%, we freeze deployments"
```

### 4. Too Many SLOs
```
# BAD: SLO for every endpoint
/api/users: 99.9%
/api/orders: 99.9%
/api/products: 99.9%
... 50 more

# GOOD: SLO per user journey
checkout-flow: 99.9%
search: 99%
```

---

## Related

- `four-golden-signals.md` - Metrics that feed SLIs
- `jtbd-for-backend.md` - Prioritizing which journeys get SLOs
- `../skills/slo-alerting/SKILL.md` - Implementation details
