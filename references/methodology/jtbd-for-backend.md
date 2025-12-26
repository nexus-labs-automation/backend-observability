# Jobs-to-be-Done for Backend Observability

Adapt the JTBD framework to prioritize backend instrumentation based on what users are trying to accomplish.

## Core Principle

**Don't instrument everything equally.** Instrument based on user impact.

A database timeout during checkout is critical. The same timeout during a background analytics job is informational.

---

## Backend User Jobs

### Critical Jobs (Page Immediately)
| Job | Examples | Impact |
|-----|----------|--------|
| **Complete Purchase** | Checkout, payment processing | Direct revenue loss |
| **Access Account** | Login, authentication, password reset | User locked out |
| **Core Transaction** | Transfer money, submit order, book appointment | Business-critical action |

### Important Jobs (Alert Within Minutes)
| Job | Examples | Impact |
|-----|----------|--------|
| **View Critical Data** | Account balance, order status, inventory | User frustration, support calls |
| **Real-time Communication** | Send message, notifications | Degraded experience |
| **Search/Discovery** | Product search, content search | Lost engagement |

### Standard Jobs (Alert Within Hours)
| Job | Examples | Impact |
|-----|----------|--------|
| **Update Preferences** | Settings, profile updates | Minor friction |
| **Browse Content** | Listings, catalogs, feeds | Reduced engagement |
| **Generate Reports** | Analytics, exports | Delayed insights |

### Background Jobs (Log Only)
| Job | Examples | Impact |
|-----|----------|--------|
| **Sync Operations** | Data sync, cache warming | No immediate user impact |
| **Batch Processing** | ETL, aggregations | Delayed impact |
| **Housekeeping** | Cleanup, archival | Operational only |

---

## Implementation Pattern

### 1. Tag Every Request with Job Context

```go
// Middleware to extract and set job context
func JobContextMiddleware(next http.Handler) http.Handler {
    return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
        job := classifyJob(r.URL.Path, r.Method)
        ctx := context.WithValue(r.Context(), "job.name", job.Name)
        ctx = context.WithValue(ctx, "job.criticality", job.Criticality)

        span := trace.SpanFromContext(ctx)
        span.SetAttributes(
            attribute.String("job.name", job.Name),
            attribute.String("job.criticality", job.Criticality),
        )

        next.ServeHTTP(w, r.WithContext(ctx))
    })
}

func classifyJob(path, method string) Job {
    switch {
    case strings.HasPrefix(path, "/api/checkout"):
        return Job{Name: "checkout", Criticality: "critical"}
    case strings.HasPrefix(path, "/api/auth"):
        return Job{Name: "authentication", Criticality: "critical"}
    case strings.HasPrefix(path, "/api/orders") && method == "POST":
        return Job{Name: "create_order", Criticality: "critical"}
    case strings.HasPrefix(path, "/api/search"):
        return Job{Name: "search", Criticality: "important"}
    case strings.HasPrefix(path, "/api/settings"):
        return Job{Name: "update_settings", Criticality: "standard"}
    default:
        return Job{Name: "general", Criticality: "standard"}
    }
}
```

### 2. Differentiate Error Severity by Job

```go
func captureError(ctx context.Context, err error) {
    job := ctx.Value("job.name").(string)
    criticality := ctx.Value("job.criticality").(string)

    span := trace.SpanFromContext(ctx)
    span.RecordError(err, trace.WithAttributes(
        attribute.String("job.name", job),
        attribute.String("job.criticality", criticality),
    ))

    // Same error, different severity based on job
    switch criticality {
    case "critical":
        alertCritical(ctx, err, job)
        errorsCritical.WithLabelValues(job).Inc()
    case "important":
        alertWarning(ctx, err, job)
        errorsImportant.WithLabelValues(job).Inc()
    default:
        logError(ctx, err, job)
        errorsStandard.WithLabelValues(job).Inc()
    }
}
```

### 3. Set SLOs by Job Criticality

```yaml
# slos.yaml
jobs:
  checkout:
    criticality: critical
    slos:
      availability: 99.99%  # 4.32 min/month downtime
      latency_p95: 2s
      latency_p99: 5s
    alerts:
      error_rate: page
      latency_breach: page

  search:
    criticality: important
    slos:
      availability: 99.9%   # 43.2 min/month downtime
      latency_p95: 500ms
      latency_p99: 2s
    alerts:
      error_rate: ticket
      latency_breach: warning

  update_settings:
    criticality: standard
    slos:
      availability: 99%    # 7.2 hours/month downtime
      latency_p95: 1s
    alerts:
      error_rate: log
      latency_breach: log
```

---

## Alerting by Job

### Critical Jobs (Page)
```yaml
- alert: CriticalJobFailure
  expr: |
    sum(rate(http_requests_total{status=~"5..", job_criticality="critical"}[5m])) by (job_name)
    / sum(rate(http_requests_total{job_criticality="critical"}[5m])) by (job_name)
    > 0.001  # 0.1% error rate
  for: 1m
  labels:
    severity: critical
    pager: "true"
  annotations:
    summary: "Critical job {{ $labels.job_name }} failing"
    runbook: "https://wiki/runbooks/critical-job-failure"

- alert: CriticalJobSlow
  expr: |
    histogram_quantile(0.95,
      sum(rate(http_request_duration_seconds_bucket{job_criticality="critical"}[5m])) by (le, job_name)
    ) > 2
  for: 2m
  labels:
    severity: critical
    pager: "true"
```

### Important Jobs (Warning/Ticket)
```yaml
- alert: ImportantJobDegraded
  expr: |
    sum(rate(http_requests_total{status=~"5..", job_criticality="important"}[5m])) by (job_name)
    / sum(rate(http_requests_total{job_criticality="important"}[5m])) by (job_name)
    > 0.01  # 1% error rate
  for: 5m
  labels:
    severity: warning
  annotations:
    summary: "Important job {{ $labels.job_name }} degraded"
```

### Standard Jobs (Log Only)
```yaml
# No alerts - just dashboards and logs
# Review weekly in operations review
```

---

## Dashboard Organization

```
┌─────────────────────────────────────────────────────────────────┐
│                    JOB HEALTH OVERVIEW                           │
├─────────────────────────────────────────────────────────────────┤
│  CRITICAL JOBS                                      ALL GREEN ✓ │
│  ┌─────────────┬─────────────┬─────────────┬─────────────────┐  │
│  │ Checkout    │ Login       │ Payment     │ Create Order    │  │
│  │ ✓ 99.99%    │ ✓ 99.98%    │ ✓ 100%      │ ✓ 99.95%        │  │
│  │ p95: 1.2s   │ p95: 0.3s   │ p95: 2.1s   │ p95: 0.8s       │  │
│  └─────────────┴─────────────┴─────────────┴─────────────────┘  │
├─────────────────────────────────────────────────────────────────┤
│  IMPORTANT JOBS                                     1 WARNING ⚠ │
│  ┌─────────────┬─────────────┬─────────────┬─────────────────┐  │
│  │ Search      │ Messaging   │ Inventory   │ Notifications   │  │
│  │ ⚠ 99.2%     │ ✓ 99.9%     │ ✓ 99.8%     │ ✓ 99.7%         │  │
│  │ p95: 0.8s   │ p95: 0.1s   │ p95: 0.2s   │ p95: 0.5s       │  │
│  └─────────────┴─────────────┴─────────────┴─────────────────┘  │
├─────────────────────────────────────────────────────────────────┤
│  STANDARD JOBS                                        NOMINAL   │
│  Settings: 99.5% | Profile: 99.3% | Reports: 98.9%              │
└─────────────────────────────────────────────────────────────────┘
```

---

## Job Classification Matrix

Use this matrix to classify new endpoints:

| Factor | Critical | Important | Standard | Background |
|--------|----------|-----------|----------|------------|
| Revenue impact | Direct | Indirect | None | None |
| User blocked | Yes | Partially | No | No |
| Time sensitive | Immediate | Minutes OK | Hours OK | Days OK |
| Recovery | Must retry | Can retry | Can abandon | Auto-retry |
| Example | Payment | Search | Settings | ETL |

---

## Anti-Patterns

### 1. Treating All Errors Equally
```go
// BAD: All errors page
if err != nil {
    alertCritical(err)
}

// GOOD: Severity based on job
if err != nil {
    alertBasedOnJob(ctx, err)
}
```

### 2. One SLO for Everything
```yaml
# BAD: Single SLO
slo:
  all_endpoints: 99.9%

# GOOD: Job-based SLOs
slos:
  checkout: 99.99%
  search: 99.9%
  settings: 99%
```

### 3. Missing Job Context in Spans
```go
// BAD: No job context
span.SetAttributes(
    attribute.String("http.route", route),
)

// GOOD: Include job context
span.SetAttributes(
    attribute.String("http.route", route),
    attribute.String("job.name", job),
    attribute.String("job.criticality", criticality),
)
```

---

## Related

- `sli-slo-framework.md` - Defining SLOs per job
- `four-golden-signals.md` - Metrics to track per job
- `../skills/error-handling/SKILL.md` - Error capture with job context
