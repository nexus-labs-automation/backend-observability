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

## Reference Loading (Context Budget)

Load references **only when needed**. Most files are 10-17KB.

| Condition | Load | Size |
|-----------|------|------|
| Planning instrumentation | `references/methodology/instrumentation-checklist.md` | 8KB |
| SLI/SLO definition | `references/methodology/sli-slo-framework.md` | 12KB |
| After platform detected | `references/platforms/{go,python,nodejs,java,rust,dotnet}/README.md` | 10-17KB |
| Vendor SDK found | `references/vendors/{vendor}/README.md` | 10-12KB |
| Resilience patterns | `references/patterns/{circuit-breaker,retry-backoff,timeout,bulkhead}.md` | 10-13KB |
| Rate limiting | `references/patterns/rate-limiting.md` | 20KB ⚠️ |

**Largest file**: `rate-limiting.md` (20KB) - load only when specifically needed.

## Templates

Platform-specific code templates in `templates/{go,python,nodejs,java-kotlin,rust,dotnet}/`.

## Anti-Pattern Detection

Hooks auto-inject warnings when editing observability code. See `references/anti-patterns.md`.
