# Instrument Command

Generate a comprehensive observability instrumentation plan for a backend service.

## Usage

```
/instrument [platform] [--vendor=<vendor>]
```

**Arguments:**
- `platform`: `go`, `python`, `nodejs`, `java`, `kotlin`, `rust`, `dotnet`, or `auto` (detect from codebase)
  - Invalid values: Error with "Invalid platform. Use: go|python|nodejs|java|kotlin|rust|dotnet|auto"
- `--vendor`: Optional. `datadog`, `prometheus`, `newrelic`, `honeycomb`, `cloudwatch`, `opentelemetry`, `jaeger`, `splunk`
  - Format: `--vendor=datadog` or `--vendor datadog`
  - Invalid values: Warning with "Unknown vendor, using OpenTelemetry patterns"

**Examples:**
```
/instrument go
/instrument python --vendor=datadog
/instrument nodejs --vendor=prometheus
/instrument auto
```

---

## Workflow

### Step 1: Detect Platform

If platform is `auto` or not specified:
1. Search for platform indicators:
   - Go: `go.mod`, `*.go` files
   - Python: `pyproject.toml`, `requirements.txt`, `*.py`
   - Node.js: `package.json` with node/ts, `tsconfig.json`
   - Java/Kotlin: `pom.xml`, `build.gradle`, `*.java`, `*.kt`
   - Rust: `Cargo.toml`, `*.rs`
   - .NET: `*.csproj`, `*.cs`, `*.sln`
2. If multiple platforms detected (monorepo):
   - List all detected services
   - Prompt: "Detected multi-service repo. Specify service: `/instrument [platform] --path=./services/api`"
3. If no platform detected:
   - Error: "Unable to detect platform. Please specify: `/instrument go|python|nodejs|java|kotlin|rust|dotnet`"
4. Confirm with user if ambiguous

### Step 2: Analyze Codebase

Launch the `codebase-analyzer` agent to identify:
- HTTP framework (Express, FastAPI, Spring Boot, Axum, etc.)
- Architecture patterns (Clean Architecture, Hexagonal, MVC)
- Database layer (ORM, query builder, raw SQL)
- External service calls (HTTP clients, gRPC)
- Message queues (Kafka, RabbitMQ, SQS)
- Background jobs (Celery, BullMQ, Quartz)
- Existing telemetry (if any)

### Step 3: Load Reference Context

Based on detected platform, read:

**Always:**
- `references/methodology/red-methodology.md`
- `references/methodology/use-methodology.md`
- `references/methodology/four-golden-signals.md`
- `references/methodology/jtbd-for-backend.md`

**Platform-specific:**
- `references/platforms/{platform}/fundamentals.md`
- `references/platforms/{platform}/http-server.md`
- `references/platforms/{platform}/database.md`

**Vendor-specific (if specified):**
- `references/vendors/{vendor}.md`

**Pattern-specific (based on detected patterns):**
- `references/patterns/circuit-breaker.md` (if resilience library detected)
- `references/patterns/retry-backoff.md`
- `references/patterns/caching-strategies.md` (if cache detected)

### Step 4: Apply RED + USE + 4 Golden Signals + JTBD

Map service endpoints and operations to observability framework:

| Endpoint/Operation | Rate | Errors | Duration | Saturation | JTBD |
|--------------------|------|--------|----------|------------|------|
| POST /api/orders | req/sec | 4xx/5xx % | p50/p95/p99 | Queue depth | "Place order" |
| GET /api/products | req/sec | error rate | latency | DB conn pool | "Browse products" |

Reference: `skills/instrumentation-planning/SKILL.md`

### Step 5: Generate Instrumentation Plan

Output format:
```markdown
## Backend Observability Plan: [Service Name]

### Overview
- **Platform:** [Go/Python/Node.js/Java/Kotlin/Rust/.NET]
- **Framework:** [Express/FastAPI/Spring Boot/etc.]
- **Architecture:** [Pattern detected]
- **Vendor:** [Datadog/Prometheus/OpenTelemetry/etc.]
- **Existing Telemetry:** [SDKs found or "None"]

### Service Endpoints to Instrument

| Endpoint | Method | JTBD | Rate Metric | Error Metric | Duration Metric | Priority |
|----------|--------|------|-------------|--------------|-----------------|----------|
| /api/orders | POST | Place order | http.requests.count | http.requests.errors | http.request.duration | P0 |

### RED Metrics (Rate, Errors, Duration)

**Rate:**
- `http.requests.count{method, path, status}`
- `grpc.requests.count{service, method, status}`

**Errors:**
- `http.requests.errors{method, path, error_type}`
- `job.failures.count{queue, job_type}`

**Duration:**
- `http.request.duration{method, path}` (histogram)
- `db.query.duration{operation, table}` (histogram)

### USE Metrics (Utilization, Saturation, Errors)

**Utilization:**
- `db.connections.active / db.connections.max`
- `thread_pool.threads.active / thread_pool.threads.max`

**Saturation:**
- `http.request_queue.depth`
- `job.queue.depth{queue}`

**Errors:**
- `db.connections.errors`
- `circuit_breaker.trips{service}`

### Implementation Tiers

#### Tier 1: Foundation (P0)
- [ ] SDK integration in main entry point
- [ ] HTTP middleware for request/response tracing
- [ ] Error tracking with stack traces
- [ ] Service name, version, environment tagging

#### Tier 2: Core Performance (P1)
- [ ] RED metrics for all HTTP endpoints
- [ ] Database query tracing
- [ ] External service call tracing (HTTP, gRPC)
- [ ] Distributed tracing context propagation

#### Tier 3: Resource Monitoring (P1)
- [ ] USE metrics for connection pools
- [ ] USE metrics for thread pools / goroutines
- [ ] Memory and GC metrics
- [ ] Queue depth monitoring

#### Tier 4: Business Context (P2)
- [ ] JTBD tagging on critical operations
- [ ] User/tenant context on requests
- [ ] Feature flag context
- [ ] Funnel/conversion tracking

#### Tier 5: Resilience Patterns (P2)
- [ ] Circuit breaker state + trip events
- [ ] Retry count + backoff duration
- [ ] Timeout tracking
- [ ] Bulkhead/isolation metrics

### Key Files to Modify

| File | Changes | Priority |
|------|---------|----------|
| [path] | [specific changes] | [P0/P1/P2] |

### Code Snippets

[Production-ready, platform-specific code for each tier]
```

### Step 6: Offer Implementation

After presenting plan:
```
Ready to implement? Options:
1. Start with Tier 1 (foundation)
2. Generate detailed code for a specific component
3. Export plan to file
```

---

## Error Handling

- **Platform detection fails**: Show directory structure and prompt for explicit platform
- **Agent timeout**: Retry with smaller scope, or suggest `/audit` for quick scan
- **Missing references**: Continue with available references, note gaps in output

## Skills Used

- `instrumentation-planning` - RED + USE + JTBD framework
- `request-tracing` - When implementing HTTP/gRPC tracing
- `database-observability` - When implementing DB tracing
- `cache-observability` - When implementing cache monitoring
- `queue-observability` - When implementing queue metrics
- `error-handling` - When implementing error tracking
- `health-checks` - When implementing health endpoints
- `slo-alerting` - When implementing SLOs

## Agents Used

- `codebase-analyzer` - Codebase exploration

## Reference Files

- `references/methodology/*.md`
- `references/platforms/{platform}/*.md`
- `references/vendors/{vendor}.md`
- `references/patterns/*.md`
