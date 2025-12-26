---
name: instrumentation-planning
description: "Apply RED + USE + 4 Golden Signals + JTBD framework to plan backend observability"
triggers:
  - "what should I measure"
  - "what metrics do I need"
  - "how do I instrument this service"
  - "observability plan"
  - "instrumentation strategy"
  - "what to monitor"
  - "prioritize instrumentation"
  - "which metrics matter"
  - "where to start with observability"
priority: 1
---

# Instrumentation Planning

Apply RED + USE + 4 Golden Signals + JTBD framework to create comprehensive backend observability plans.

## Core Question

> "What job is this telemetry helping someone accomplish?"

Every piece of instrumentation should answer a job. If you can't name the job, don't add the telemetry.

## Frameworks

### RED Methodology (Request-Driven Services)

For synchronous request/response services (HTTP, gRPC, GraphQL):

| Signal | Metric | Description |
|--------|--------|-------------|
| **Rate** | Requests per second | Volume of traffic per endpoint |
| **Errors** | Error rate (count or %) | Failed requests (4xx, 5xx, exceptions) |
| **Duration** | Latency distribution | p50, p95, p99 response time |

### USE Methodology (Resource-Oriented)

For resources (CPU, memory, disk, network, pools):

| Signal | Metric | Description |
|--------|--------|-------------|
| **Utilization** | % of resource used | Active vs. capacity |
| **Saturation** | Queue depth, wait time | Overload indicators |
| **Errors** | Error count/rate | Resource failures |

### 4 Golden Signals (Google SRE)

| Signal | Metric | When to Use |
|--------|--------|-------------|
| **Latency** | Request duration | All request-driven services |
| **Traffic** | Requests per second | All services |
| **Errors** | Error rate | All services |
| **Saturation** | Resource utilization | All services with resource constraints |

### JTBD Context

Link observability to user/business value:

| Job | Success Signal | Failure Signal | Friction Signal |
|-----|----------------|----------------|-----------------|
| "Place an order" | Order created, duration <2s | Order creation error | Retry count >0, duration >5s |
| "Process payment" | Payment success | Payment declined | Retry count >1, gateway timeout |
| "Send notification" | Delivered event | Delivery failure | Queue depth growing |

## Prioritization Framework

### Tier 0: Foundation (Must Have)
- Service name, version, environment tags
- HTTP middleware for all requests (RED)
- Error tracking with stack traces
- Health check endpoints (/health, /ready)

### Tier 1: Core Performance (Should Have)
- RED metrics for all endpoints
- Database query tracing
- External service call tracing
- Distributed trace context propagation

### Tier 2: Resource Monitoring (Should Have)
- USE metrics for connection pools
- USE metrics for thread pools / goroutines
- Memory and GC metrics
- Queue depth metrics

### Tier 3: Business Context (Nice to Have)
- JTBD tags on operations
- User/tenant context
- Feature flag context
- Conversion funnel tracking

### Tier 4: Resilience (Nice to Have)
- Circuit breaker state + trip events
- Retry count + backoff duration
- Timeout tracking
- Bulkhead/isolation metrics

## Implementation Checklist

### HTTP/gRPC Services

- [ ] **Rate**: `http.requests.count{method, route, status}`
- [ ] **Errors**: `http.requests.errors{method, route, error_type}`
- [ ] **Duration**: `http.request.duration{method, route}` (histogram)
- [ ] **Trace context**: W3C traceparent/tracestate headers
- [ ] **Sampling**: Head-based or tail-based sampling configured

### Database Layer

- [ ] **Query spans**: Start/end span for each query
- [ ] **Duration**: Query latency histogram
- [ ] **Errors**: Connection errors, query errors
- [ ] **Pool utilization**: `db.connections.active / db.connections.max`
- [ ] **Pool saturation**: `db.connections.wait_time`

### External Service Calls

- [ ] **Client spans**: HTTP client, gRPC client instrumented
- [ ] **Duration**: Call latency per service
- [ ] **Errors**: Error rate per service
- [ ] **Circuit breaker**: State + trip events
- [ ] **Retry count**: Attempts before success/failure

### Background Jobs/Workers

- [ ] **Job duration**: Processing time per job type
- [ ] **Job errors**: Failure rate per job type
- [ ] **Queue depth**: Pending jobs per queue
- [ ] **Job lag**: Time between enqueue and processing

### Cache Layer

- [ ] **Hit rate**: `cache.hits / (cache.hits + cache.misses)`
- [ ] **Latency**: Get/set duration
- [ ] **Evictions**: Count of evicted keys

## Anti-Patterns

- **Measure everything**: Noise, cost, no signal
- **High-cardinality labels**: User IDs, request IDs explode storage
- **100% sampling**: Unnecessary overhead and cost
- **Missing context**: Can't debug without job/step info
- **Blocking export**: Metrics shouldn't slow requests

## Future-Proofing

Use OTel-compatible span/attribute names (zero cost, easier migration):
- `http.request.method` not `method`
- `http.request.duration` not `requestTime`
- `db.query.duration` not `queryTime`

## Related Skills

- `skills/request-tracing` - HTTP/gRPC instrumentation
- `skills/database-observability` - Database instrumentation
- `skills/cache-observability` - Cache instrumentation
- `skills/queue-observability` - Queue instrumentation
- `skills/error-handling` - Error tracking
- `skills/health-checks` - Health endpoints
- `skills/slo-alerting` - SLI/SLO definition

## Reference Files

- `references/methodology/red-methodology.md`
- `references/methodology/use-methodology.md`
- `references/methodology/four-golden-signals.md`
- `references/methodology/jtbd-for-backend.md`
