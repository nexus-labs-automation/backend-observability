# Four Golden Signals

Google SRE's four signals for monitoring distributed systems. Combines aspects of RED and USE into a unified framework.

## The Four Signals

### 1. Latency
**What:** Time to service a request

**Why:** Directly impacts user experience

**Key Insight:** Track successful and failed request latency separately - a fast error is still a bad experience.

```promql
# Successful request latency (p95)
histogram_quantile(0.95,
  sum(rate(http_request_duration_seconds_bucket{status!~"5.."}[5m])) by (le)
)

# Failed request latency (often fast because they fail quickly)
histogram_quantile(0.95,
  sum(rate(http_request_duration_seconds_bucket{status=~"5.."}[5m])) by (le)
)

# Latency by endpoint
histogram_quantile(0.95,
  sum(rate(http_request_duration_seconds_bucket[5m])) by (le, route)
)
```

**What to track:**
- p50 (median user experience)
- p95 (most users' worst experience)
- p99 (tail latency, SLO boundary)
- Distribution shape changes

---

### 2. Traffic
**What:** Demand on your system

**Why:** Understand load patterns and capacity needs

```promql
# HTTP requests per second
sum(rate(http_requests_total[5m]))

# By service
sum(rate(http_requests_total[5m])) by (service)

# Database queries per second
sum(rate(db_queries_total[5m]))

# Messages processed per second
sum(rate(queue_messages_processed_total[5m]))
```

**What to track:**
- Requests per second (HTTP, gRPC)
- Queries per second (database)
- Messages per second (queues)
- Network I/O (bytes in/out)

---

### 3. Errors
**What:** Rate of failed requests

**Why:** Direct measure of user impact

```promql
# Error rate percentage
sum(rate(http_requests_total{status=~"5.."}[5m]))
/ sum(rate(http_requests_total[5m])) * 100

# By error type
sum(rate(http_requests_total{status=~"5.."}[5m])) by (status)

# Application errors (not just HTTP)
sum(rate(errors_total[5m])) by (error_type)

# Implicit errors (wrong content, slow responses treated as errors)
sum(rate(http_requests_total{status="200"}[5m]))
- sum(rate(successful_responses_total[5m]))
```

**What to track:**
- HTTP 5xx errors
- HTTP 4xx errors (separately - client errors)
- Application exceptions
- Implicit failures (timeouts counted as success, wrong data returned)

---

### 4. Saturation
**What:** How "full" your service is

**Why:** Predicts imminent problems before they cause errors

```promql
# CPU saturation (approaching limits)
sum(rate(container_cpu_usage_seconds_total[5m]))
/ sum(container_spec_cpu_quota / container_spec_cpu_period) * 100

# Memory saturation
container_memory_working_set_bytes / container_spec_memory_limit_bytes * 100

# Connection pool saturation
active_connections / max_connections * 100

# Queue depth (work waiting)
queue_depth

# Thread pool saturation
active_threads / max_threads * 100
```

**What to track:**
- CPU utilization (>80% concerning)
- Memory utilization and pressure
- Connection pool usage
- Queue depths (request queues, work queues)
- Thread pool utilization

---

## Implementation Matrix

| Signal | HTTP Service | Database | Cache | Queue |
|--------|--------------|----------|-------|-------|
| **Latency** | Request duration histogram | Query duration | Get/Set latency | Processing time |
| **Traffic** | Requests/sec | Queries/sec | Operations/sec | Messages/sec |
| **Errors** | 5xx rate, exceptions | Query failures | Connection errors | Failed messages |
| **Saturation** | Thread pool, memory | Connection pool | Memory, connections | Depth, consumer lag |

---

## Dashboard Layout

```
┌─────────────────────────────────────────────────────────────────┐
│                    FOUR GOLDEN SIGNALS                           │
│                    Service: checkout-api                         │
├────────────────────────────┬────────────────────────────────────┤
│        LATENCY             │           TRAFFIC                   │
│        ═══════             │           ═══════                   │
│   p50:  45ms               │   Current: 1,234 req/s             │
│   p95: 120ms               │   vs 1h ago: +12%                  │
│   p99: 450ms               │   vs 1d ago: +5%                   │
│                            │                                     │
│   ┌──────────────────────┐ │   ┌──────────────────────────────┐ │
│   │    ╭──────╮          │ │   │     ╭──╮    ╭────╮          │ │
│   │ ───╯      ╰──────────│ │   │  ╭──╯  ╰────╯    ╰────────  │ │
│   └──────────────────────┘ │   └──────────────────────────────┘ │
├────────────────────────────┼────────────────────────────────────┤
│        ERRORS              │           SATURATION                │
│        ══════              │           ══════════                │
│   Error Rate: 0.12%        │   CPU:     45% ████████░░░░░░░     │
│   5xx: 12/min              │   Memory:  68% ████████████░░░     │
│   4xx: 145/min             │   DB Pool: 72% █████████████░░     │
│                            │   Queue:   230 msgs                 │
│   ┌──────────────────────┐ │                                     │
│   │ ─────╭╮──────────────│ │   ⚠️ DB Pool approaching limit     │
│   │      ╰╯              │ │                                     │
│   └──────────────────────┘ │                                     │
└────────────────────────────┴────────────────────────────────────┘
```

---

## Alerting Strategy

### Latency Alerts
```yaml
# SLO-based: 95% of requests under 200ms
- alert: LatencySLOBreach
  expr: |
    histogram_quantile(0.95,
      sum(rate(http_request_duration_seconds_bucket[5m])) by (le, service)
    ) > 0.2
  for: 5m
  labels:
    severity: warning
```

### Traffic Alerts
```yaml
# Sudden drop (potential outage)
- alert: TrafficAnomaly
  expr: |
    sum(rate(http_requests_total[5m])) by (service)
    < sum(rate(http_requests_total[5m] offset 1h)) by (service) * 0.5
  for: 5m
  labels:
    severity: critical
```

### Error Alerts
```yaml
# Error budget burn rate
- alert: ErrorBudgetBurn
  expr: |
    sum(rate(http_requests_total{status=~"5.."}[1h])) by (service)
    / sum(rate(http_requests_total[1h])) by (service)
    > 14.4 * 0.001  # 14.4x burn rate on 99.9% SLO
  for: 2m
  labels:
    severity: critical
```

### Saturation Alerts
```yaml
# Predict exhaustion
- alert: SaturationWarning
  expr: |
    predict_linear(
      node_filesystem_avail_bytes{mountpoint="/"}[6h], 24*60*60
    ) < 0
  for: 1h
  labels:
    severity: warning
  annotations:
    summary: "Disk will be full within 24 hours"
```

---

## Signal Correlation

When investigating issues, check signals in order:

```
1. ERRORS high?
   └─→ Yes: Check LATENCY (timeouts?) and SATURATION (overloaded?)
   └─→ No: Continue

2. LATENCY high?
   └─→ Yes: Check SATURATION (resource bottleneck?)
   └─→ No: Continue

3. SATURATION high?
   └─→ Yes: Scale resources or optimize
   └─→ No: Continue

4. TRAFFIC unusual?
   └─→ Yes: Expected (marketing campaign?) or unexpected (attack?)
```

---

## vs RED and USE

| Aspect | RED | USE | Four Golden Signals |
|--------|-----|-----|---------------------|
| Focus | Requests | Resources | Both |
| Best for | APIs, services | Infrastructure | Everything |
| Missing | Saturation | Latency/Traffic | Nothing |
| Complexity | Simple | Simple | Moderate |

**Recommendation:** Use Four Golden Signals as your primary framework, with RED for request-focused views and USE for resource-focused views.

---

## Related

- `red-methodology.md` - Request-focused subset
- `use-methodology.md` - Resource-focused subset
- `sli-slo-framework.md` - Turning signals into objectives
- `jtbd-for-backend.md` - Prioritizing based on user impact
