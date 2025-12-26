# Backend Observability Plugin

Comprehensive guidance for backend observability: tracing, metrics, logging, and alerting.

## When to Activate

Trigger on topics: monitoring, metrics, dashboards, tracing, spans, distributed tracing, alerting, SLOs, error budgets, health checks, performance debugging, latency.

## Skill Routing

| Topic | Skill | Priority |
|-------|-------|----------|
| What to measure | `instrumentation-planning` | P1 |
| HTTP/gRPC tracing | `request-tracing` | P1 |
| Database instrumentation | `database-observability` | P2 |
| Cache monitoring | `cache-observability` | P2 |
| Queue/job tracking | `queue-observability` | P2 |
| Error context | `error-handling` | P1 |
| Health endpoints | `health-checks` | P1 |
| SLI/SLO definition | `slo-alerting` | P2 |

## Commands

| Command | Purpose |
|---------|---------|
| `/instrument` | Generate instrumentation plan for a service |
| `/audit` | Scan for existing telemetry and gaps |

## Reference Loading

Load references **only when needed**:

| Context | Load |
|---------|------|
| Planning | `references/methodology/` |
| After platform detected | `references/platforms/{platform}/` |
| After SDK detected | `references/vendors/{vendor}/` |
| Resilience patterns | `references/patterns/` |

## Anti-Pattern Detection

Hooks auto-inject warnings when editing observability code. See `references/anti-patterns.md` for details.
