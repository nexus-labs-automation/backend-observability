# Audit Command

Scan a backend service for existing observability instrumentation and identify gaps.

## Usage

```
/audit [path]
```

**Arguments:**
- `path`: Optional. Directory to scan (defaults to current directory)
  - Non-existent path: Error with "Path not found: [path]"
  - Non-directory: Error with "Path must be a directory: [path]"

**Examples:**
```
/audit
/audit ./services/api
/audit ~/projects/backend
```

---

## Workflow

### Step 1: Launch Codebase Analyzer

Invoke the `codebase-analyzer` agent to:
1. Detect platform (Go/Python/Node.js/Java/Kotlin/Rust/.NET)
2. Identify framework and architecture
3. Find existing telemetry SDKs
4. Map instrumentation coverage

### Step 2: Load Reference Context

Read:
- `references/methodology/red-methodology.md`
- `references/methodology/use-methodology.md`
- `references/platforms/{platform}/*.md`
- `references/vendors/*.md` (if SDKs found)

### Step 3: Evaluate Coverage

Check each instrumentation area against the service:

| Area | What to Find | Priority |
|------|--------------|----------|
| **SDK Init** | Tracer/metrics provider setup | P0 |
| **HTTP Tracing** | Middleware/interceptors on all routes | P0 |
| **Error Tracking** | Error capture with context | P0 |
| **Database Tracing** | Query instrumentation | P1 |
| **External Services** | HTTP client/gRPC interceptors | P1 |
| **RED Metrics** | Rate, Errors, Duration for endpoints | P1 |
| **USE Metrics** | Connection pool, thread pool, memory | P2 |
| **Queue Metrics** | Job queue depth, processing time | P2 |
| **Circuit Breakers** | Resilience pattern metrics | P2 |
| **Health Checks** | Liveness/readiness endpoints | P1 |

### Step 4: Identify Anti-Patterns

Flag issues like:
- High-cardinality labels (user IDs in metric tags)
- Missing distributed trace context propagation
- Synchronous metric export blocking requests
- No sampling strategy (100% traces in production)
- Unbounded labels (full SQL queries in spans)
- PII in logs/spans
- Missing correlation IDs

Reference: `references/anti-patterns.md`

### Step 5: Generate Report

Output format:

```markdown
## Backend Observability Audit Report

### Service
- **Platform:** [Go/Python/Node.js/etc.]
- **Framework:** [Express/FastAPI/Spring Boot/etc.]
- **Language Version:** [Go 1.21/Python 3.11/Node 20/etc.]

### Existing SDKs

| SDK | Version | Location | Status |
|-----|---------|----------|--------|
| OpenTelemetry SDK | 1.24.0 | main.go:15 | Active |
| Datadog tracer | 5.0.0 | Never used | Dead code |

### Coverage Assessment

| Area | Status | Details |
|------|--------|---------|
| HTTP Tracing | ✅ Covered | Middleware on all routes |
| Error Tracking | ⚠️ Partial | No structured context |
| Database Tracing | ❌ Missing | No query spans |
| External Services | ⚠️ Partial | 2/5 clients instrumented |
| RED Metrics | ✅ Covered | All endpoints tracked |
| USE Metrics | ❌ Missing | No connection pool metrics |
| Queue Metrics | ✅ Covered | Kafka consumer instrumented |
| Circuit Breakers | ❌ Missing | No resilience tracking |
| Health Checks | ✅ Covered | /health and /ready endpoints |

### Coverage Score: 58%

```
Foundation:    ████████░░ 80%
Performance:   ██████░░░░ 60%
Resilience:    ██░░░░░░░░ 20%
Business:      ████░░░░░░ 40%
```

### RED Metrics Coverage

| Endpoint | Rate | Errors | Duration | Status |
|----------|------|--------|----------|--------|
| POST /api/orders | ✅ | ✅ | ✅ | Complete |
| GET /api/products | ✅ | ❌ | ✅ | Missing error tracking |
| POST /api/payments | ❌ | ❌ | ❌ | Not instrumented |

### USE Metrics Coverage

| Resource | Utilization | Saturation | Errors | Status |
|----------|-------------|------------|--------|--------|
| DB Connection Pool | ❌ | ❌ | ❌ | Not tracked |
| Goroutine Pool | ✅ | ✅ | N/A | Complete |
| Memory Heap | ✅ | ✅ | N/A | Complete |

### Gaps Identified

| Gap | Priority | Impact | Effort |
|-----|----------|--------|--------|
| No DB query tracing | P1 | Can't identify slow queries | Medium |
| Missing circuit breaker metrics | P1 | Can't track external service health | Medium |
| No sampling strategy | P1 | High cost at scale | Low |
| Partial error context | P1 | Difficult to debug failures | Low |
| Missing queue depth metrics | P2 | Can't detect backpressure | Low |

### Anti-Patterns Found

1. **High-cardinality label** - `user_id` tag on http.requests metric (line: middleware.go:45)
   - **Impact:** Explodes metric storage, high costs
   - **Fix:** Use `user_tier` or remove user dimension

2. **Synchronous metrics export** - StatsD client blocks on send (line: metrics.go:23)
   - **Impact:** Request latency increase under network issues
   - **Fix:** Use buffered/async exporter

3. **No trace context propagation** - HTTP client missing W3C headers (line: client.go:67)
   - **Impact:** Broken distributed traces
   - **Fix:** Add OpenTelemetry transport wrapper

4. **100% trace sampling in production** - (line: tracer.go:12)
   - **Impact:** High costs, unnecessary overhead
   - **Fix:** Sample 5-20% with head-based sampling

### Recommendations

#### Quick Wins (This Week)
1. Add database query tracing with ORM wrapper (2h)
2. Implement trace sampling strategy (1h)
3. Add circuit breaker metrics (3h)

#### Medium Term (This Month)
1. Add USE metrics for DB connection pool (4h)
2. Instrument remaining HTTP clients (4h)
3. Add structured error context (6h)

#### Nice to Have
1. Add queue depth metrics for background jobs (4h)
2. Implement distributed tracing for gRPC services (8h)
```

### Step 6: Offer Next Steps

```
Would you like me to:
1. Fix the highest-priority gap
2. Generate full instrumentation plan (/instrument)
3. Deep-dive on a specific area
```

---

## Error Handling

- **Path not found**: Error with suggested paths based on common project structures
- **No platform detected**: Show directory listing and suggest running with explicit path
- **Agent timeout**: Report partial findings and suggest narrowing scope
- **No telemetry found**: Report as "greenfield" service and suggest `/instrument` command

### Zero-State Example

When no telemetry is found:

```markdown
## Backend Observability Audit Report

### Service
- **Platform:** Go
- **Framework:** chi (net/http)
- **Language Version:** Go 1.21

### Existing SDKs
No observability SDKs detected.

### Coverage Score: 0%
```
Foundation:    ░░░░░░░░░░ 0%
Performance:   ░░░░░░░░░░ 0%
Resilience:    ░░░░░░░░░░ 0%
Business:      ░░░░░░░░░░ 0%
```

### Recommendations
Start with foundation tier. See `/instrument go` for complete setup plan.
```

## Skills Used

- `instrumentation-planning` - Coverage checklist and gap analysis
- `request-tracing` - Evaluating HTTP tracing
- `database-observability` - Checking DB instrumentation
- `error-handling` - Reviewing error context
- `health-checks` - Validating health endpoints

## Agents Used

- `codebase-analyzer` - Codebase exploration and telemetry detection

## Reference Files

- `references/methodology/*.md`
- `references/platforms/{platform}/*.md`
- `references/vendors/*.md`
- `references/anti-patterns.md`
